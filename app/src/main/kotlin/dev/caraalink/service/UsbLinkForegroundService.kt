package dev.caraalink.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import dev.caraalink.link.CarSession
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.caraalink.MainActivity
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.R
import dev.caraalink.settings.AppSettings
import dev.caraalink.connection.CarLink
import dev.caraalink.connection.WirelessPhase
import dev.caraalink.diagnostics.AdbHandshakeProbe
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.link.QdTransport
import dev.caraalink.link.SocketTransport
import dev.caraalink.wireless.CarHello
import dev.caraalink.wireless.CarWifi
import dev.caraalink.wireless.CarMatch
import dev.caraalink.wireless.NearbyDevice
import dev.caraalink.wireless.RememberedCar
import dev.caraalink.wireless.WirelessLink
import dev.caraalink.wireless.findCar
import java.net.InetAddress
import dev.caraalink.diagnostics.UsbSnifferDiagnostic

/**
 * Keeps the USB link alive while the app is backgrounded (screen off is
 * expected and fine — see claude/roadmap.md; this does NOT force the screen
 * on, only holds a partial wake lock so the CPU doesn't doze mid-read).
 * Currently only drives [UsbSnifferDiagnostic]; swap in the real protocol
 * once Phase 3 lands.
 */
class UsbLinkForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var sniffer: UsbSnifferDiagnostic? = null
    private var adbProbe: AdbHandshakeProbe? = null
    private var session: CarSession? = null
    private var pendingAccessory: UsbAccessory? = null
    private var resumeActiveMode: ((UsbAccessory) -> Unit)? = null
    private var detachStopRunnable: Runnable? = null
    // Confirmed from real logs (chatgpt-status.md "EIO" findings): the
    // Mirror transport dies with "read failed: EIO" after sustained use,
    // at a different request count every time -- not a fixed timeout or
    // counter, looks like CarbitLink itself dropping the link. Previously
    // this always fell straight to stopSelfCleanly(), which is the actual
    // mechanism behind the long-standing "have to manually toggle head
    // unit server" complaint. The accessory is usually still physically
    // attached when this happens (unlike a real unplug, which the
    // detachReceiver below already handles separately with its own grace
    // period) -- reusing the already-granted [pendingAccessory] avoids
    // re-triggering Android's accessory chooser (see maybeScheduleReconnect's
    // comment for why a *fresh* openAccessory() retry loop was avoided
    // before). Capped and backed off so a permanently-dead link still gives
    // up instead of retrying forever.
    private var transportReconnectAttempts = 0
    private var transportReconnectRunnable: Runnable? = null
    private var stopping = false

    private val wirelessLog by lazy { DiagnosticLogger(this, "wireless") }
    private var wirelessLink: WirelessLink? = null
    private var wirelessTarget: RememberedCar? = null
    private var connectingTo: String? = null
    private var carHost: Pair<String, InetAddress?>? = null
    private var wirelessStreamed = false
    /** The search was started by the car's Bluetooth connecting, not by the driver. */
    private var autoSearch = false
    /** True once this service has gone foreground for a car link. */
    private var foregroundStarted = false
    /** Registered only while a search is held waiting for Wi-Fi to come back. */
    private var wifiWatch: BroadcastReceiver? = null
    /** Quick retries used in the current hold chain, so a P2P fault can't spin forever. */
    private var quickRetries = 0
    /** Hello rounds sent to a car that is on Wi-Fi but not answering yet. */
    private var helloRounds = 0
    /** True once the car has connected back and named itself, so there is nothing left to find. */
    private var carAttached = false
    private var wirelessStartedAt = 0L
    private var wirelessTimeout: Runnable? = null
    private var reconnectUntil = 0L

    private val stateListener: (ConnectionSnapshot) -> Unit = {
        updateNotification(it)
        // A reconnect that streams again refills the budget; a dead link never streams, so it still gives up.
        if (it.phase == ConnectionPhase.STREAMING && it.link == CarLink.WIRELESS && it.wireless != WirelessPhase.IDLE) {
            handler.post { onWirelessStreaming() }
        }
        if (it.phase == ConnectionPhase.ATTACHED && it.link == CarLink.WIRELESS && it.wireless != WirelessPhase.IDLE) {
            handler.post { onCarAttached() }
        }
        if (it.phase == ConnectionPhase.STREAMING) {
            handler.post { transportReconnectAttempts = 0 }
            AppSettings.setCarConnectedOnce(this)
        }
    }

    // Shouldn't keep running (and showing a notification) indefinitely once
    // actually unplugged from the car -- 30s grace in case it's a brief
    // reseat, then quietly stop: no lingering service, no lingering AA
    // reconnect loop, notification gone.
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.i(TAG, "USB_ACCESSORY_DETACHED -- stopping in 30s unless reattached")
            detachStopRunnable?.let { handler.removeCallbacks(it) }
            val runnable = Runnable {
                Log.i(TAG, "detachStopRunnable: still unplugged after 30s, stopping")
                stopping = true
                stopSelfCleanly()
            }
            detachStopRunnable = runnable
            handler.postDelayed(runnable, 30_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        ConnectionStateHolder.addListener(stateListener)
        val filter = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(detachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(detachReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand: action=${intent?.action}")
        when (intent?.action) {
            ACTION_START_SNIFFER -> handleStart(intent) { accessory -> beginSniffing(accessory) }
            ACTION_START_ADB_PROBE -> handleStart(intent) { accessory -> beginAdbProbe(accessory) }
            ACTION_START_SESSION -> handleStart(intent) { accessory -> beginSession(accessory) }
            ACTION_START_WIRELESS -> {
                val address = intent.getStringExtra(EXTRA_CAR_ADDRESS)
                val target = address?.let { RememberedCar(intent.getStringExtra(EXTRA_CAR_NAME) ?: it, it) }
                    ?: AppSettings.wirelessCar(this)
                // The car's Bluetooth is the one cheap, certain sign that the car is there at all.
                // Without it a search is a Wi-Fi Direct scan every eight seconds against an empty
                // car park. Unknown counts as connected: a wrong answer here would be the thing
                // that stops the app connecting at all, which is worse than a wasted scan.
                if (dev.caraalink.wireless.CarBluetooth.carConnected(this) == false) {
                    wirelessLog.log("not searching: the car's Bluetooth is not connected")
                    standDown()
                } else {
                    beginWireless(target, auto = intent.getBooleanExtra(EXTRA_AUTO, false))
                }
            }
            ACTION_REFRESH_FOREGROUND -> {
                // The app is on screen now, so Android grants the microphone and location types it
                // refused to a start from the background.
                // A service this intent created has no link to refresh; one between reconnects still does.
                if (!foregroundStarted) standDown() else runCatching { startForegroundWithMic() }
            }
            ACTION_STOP_WIRELESS_SEARCH -> {
                // The car's Bluetooth has gone, so the car has gone. A search that has not reached
                // it yet is now searching for something that is not there, and a Wi-Fi Direct scan
                // every eight seconds for the rest of a ten minute window is real battery for no
                // possible result. A session that is already streaming is left alone: its own
                // reconnect window handles a link that drops mid-drive.
                if (wirelessTarget != null && !wirelessStreamed) {
                    wirelessLog.log("car Bluetooth disconnected -- giving up the search")
                    endWireless(WirelessPhase.IDLE)
                }
            }
            ACTION_STOP -> {
                Log.i(TAG, "onStartCommand: ACTION_STOP")
                stopping = true
                stopSelfCleanly()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent, begin: (UsbAccessory) -> Unit) {
        val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)
        if (accessory == null) {
            Log.w(TAG, "handleStart: ${intent.action} with no EXTRA_ACCESSORY")
            return
        }
        Log.i(TAG, "handleStart: ${intent.action} with accessory=${accessory.manufacturer}/${accessory.model}")
        pendingAccessory = accessory
        // The cable wins: drop any wireless search before the cable session starts.
        closeWireless(disconnect = true)
        detachStopRunnable?.let { handler.removeCallbacks(it) }
        detachStopRunnable = null
        // A fresh connect request from outside (user action, accessory
        // attach) -- not an internal transport-failure retry -- so the
        // backoff/stop state from any earlier reconnect attempt no longer
        // applies.
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        transportReconnectAttempts = 0
        stopping = false
        // CRASH SEEN ON REAL HARDWARE (claude/roadmap.md): starting a
        // connectedDevice-typed foreground service throws SecurityException
        // once the accessory's permission grant has lapsed (e.g. it was
        // unplugged between the intent being sent and this running). Don't
        // let that take the whole app down.
        val started = try {
            startForegroundWithMic()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground(connectedDevice) refused -- accessory permission likely lapsed", e)
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = "No USB accessory permission") }
            stopSelf()
            false
        }
        if (started) {
            acquireWakeLock()
            begin(accessory)
        }
    }

    private fun beginSniffing(accessory: UsbAccessory) {
        Log.i(TAG, "beginSniffing: ${accessory.manufacturer}/${accessory.model}")
        adbProbe?.stop()
        sniffer?.stop()
        val s = UsbSnifferDiagnostic(this)
        sniffer = s
        resumeActiveMode = ::beginSniffing
        s.start(accessory)
    }

    private fun beginAdbProbe(accessory: UsbAccessory) {
        Log.i(TAG, "beginAdbProbe: ${accessory.manufacturer}/${accessory.model}")
        sniffer?.stop()
        adbProbe?.stop()
        val p = AdbHandshakeProbe(this)
        adbProbe = p
        resumeActiveMode = ::beginAdbProbe
        p.start(accessory)
    }

    private fun beginSession(accessory: UsbAccessory) {
        // Stop a wireless session while link is still WIRELESS, so its ERROR can't stop the service.
        // It keeps Android Auto running, and the cable session attaches to it (openAndroidAuto).
        if (ConnectionStateHolder.snapshot.link == CarLink.WIRELESS) {
            session?.stop()
            session = null
        }
        ConnectionStateHolder.update { it.copy(link = CarLink.CABLE, wireless = WirelessPhase.IDLE, suggestion = null) }
        Log.i(TAG, "beginSession: ${accessory.manufacturer}/${accessory.model}")
        sniffer?.stop()
        adbProbe?.stop()
        session?.stop()
        val s = CarSession(this, accessory) { reason ->
            handler.post {
                Log.i(TAG, "session ended: $reason")
                session = null
                if (!stopping && isTransportIoFailure(reason) && pendingAccessory != null) {
                    scheduleTransportReconnect()
                } else {
                    stopSelfCleanly()
                }
            }
        }
        session = s
        if (!s.start()) {
            ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = "openAccessory() returned null") }
            session = null
            // openAccessory() can fail this way for a beat right after a
            // physical USB-C reconnect (uevent port0-partner "add" lands a
            // few hundred ms before the accessory is actually openable) --
            // confirmed live: a reconnect attempt landed here mid-retry
            // sequence and this unconditionally called stopSelfCleanly(),
            // throwing away the remaining retry budget even though the
            // accessory physically came back ~4s later. Route through the
            // same retry path as a transport read/write failure instead of
            // giving up on the first miss.
            if (!stopping && pendingAccessory != null) {
                scheduleTransportReconnect()
            } else {
                stopSelfCleanly()
            }
            return
        }
    }

    override fun onDestroy() {
        stopWifiWatch()
        closeWireless(disconnect = true)
        session?.stop()
        session = null
        ConnectionStateHolder.removeListener(stateListener)
        detachStopRunnable?.let { handler.removeCallbacks(it) }
        detachStopRunnable = null
        runCatching { unregisterReceiver(detachReceiver) }
        sniffer?.stop()
        adbProbe?.stop()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Called by the sniffer/transport layer (via ConnectionStateHolder) on
     * link loss. No auto-retry here (holding/retrying the accessory blocked
     * Android's app chooser on the next plug-in) -- just release everything;
     * [detachReceiver] handles the real "give it 30s in case it's a brief
     * reseat" grace period off the actual USB detach event instead.
     */
    private var lastPhase: ConnectionPhase? = null

    private fun maybeScheduleReconnect(snapshot: ConnectionSnapshot) {
        val previous = lastPhase
        lastPhase = snapshot.phase
        // Wireless runs its own reconnect window; see onWirelessSessionEnded.
        if (!shouldStopOnError(previous, snapshot)) return
        // A cable session's end callback reopens or stops; stopping here left its reopen running unprotected.
        if (session != null) return
        stopSelfCleanly()
    }

    /**
     * Android 14 refuses a microphone-typed start from the background (transport reconnects run there),
     * so fall back to connectedDevice alone rather than failing the session.
     */
    private fun startForegroundWithMic(wireless: Boolean = false) {
        val notification = buildNotification(ConnectionStateHolder.snapshot)
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // Wi-Fi Direct scans count as location access up to Android 12, so a reconnect mid-drive needs this type.
        val location = if (wireless && needsLocationForWifiDirect() && hasFineLocation()) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        // The microphone type only exists from Android 11; on 10 it's an undeclared type and throws.
        if (micGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or location)
                foregroundStarted = true
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "startForeground with microphone refused -- retrying connectedDevice only", e)
            }
        }
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or location)
        foregroundStarted = true
    }

    /**
     * Stops a service that has been started but has no work to do.
     *
     * startForegroundService promises Android that startForeground follows within a few seconds,
     * and a plain stopSelf does not discharge that promise: the system kills the process with
     * ForegroundServiceDidNotStartInTimeException, which is what the Bluetooth gate did on every
     * refusal. Going foreground for an instant and stopping immediately keeps the promise. The
     * notification is posted and torn down in the same breath, so nothing is seen.
     */
    private fun standDown() {
        if (!foregroundStarted) {
            runCatching { startForegroundWithMic() }
                .onFailure { Log.w(TAG, "standDown: startForeground refused", it) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        stopSelf()
    }

    private fun needsLocationForWifiDirect() = Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2

    private fun hasFineLocation() =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    // --- wireless ---

    /** [auto] is a start nobody asked for (the car's Bluetooth connected): it looks for longer and gives up quietly. */
    /**
     * True when a search for this car is already under way. Both wake paths -- the companion
     * association and the plain Bluetooth broadcast -- can fire for one arrival, and restarting a
     * search already running would throw away its progress.
     */
    private fun alreadySearching(target: RememberedCar?): Boolean {
        val current = ConnectionStateHolder.snapshot
        val busy = current.wireless == WirelessPhase.SEARCHING || current.wireless == WirelessPhase.CONNECTING
        return busy && wirelessLink != null && target != null && target.address == wirelessTarget?.address
    }

    private fun beginWireless(target: RememberedCar?, auto: Boolean = false) {
        // startForegroundService needs startForeground even when there turns out to be nothing to do.
        startForegroundWithMic(wireless = true)
        if (alreadySearching(target)) {
            wirelessLog.log("already searching for '${target?.name}' -- ignoring the second trigger")
            return
        }
        if (target == null || ConnectionStateHolder.snapshot.link == CarLink.CABLE) {
            wirelessLog.log("start wireless ignored: ${if (target == null) "no car" else "cable session active"}")
            if (session == null) stopSelfCleanly()
            return
        }
        wirelessLog.log("start wireless: looking for '${target.name}' ${target.address}")
        stopping = false
        acquireWakeLock()
        closeWireless(disconnect = false)
        wirelessTarget = target
        wirelessStreamed = false
        ConnectionStateHolder.update {
            it.copy(link = CarLink.WIRELESS, wireless = WirelessPhase.SEARCHING, suggestion = null,
                phase = ConnectionPhase.DISCONNECTED, target = target)
        }
        startWirelessSession()
        if (wirelessStartedAt == 0L) {
            wirelessStartedAt = android.os.SystemClock.elapsedRealtime()
            helloRounds = 0
            carAttached = false
        }
        wirelessLink = WirelessLink(this, wirelessLog, wirelessListener).also { it.scan() }
        requestCarWifi(target)
        autoSearch = auto
        // The head unit is still booting when Bluetooth connects, and the driver has yet to open its phone-link page.
        armWirelessTimeout(if (auto) AUTO_SEARCH_TIMEOUT_MS else SEARCH_TIMEOUT_MS) { endWireless(WirelessPhase.NOT_FOUND) }
    }

    private fun startWirelessSession() {
        session?.stop()
        session = null
        lateinit var s: CarSession
        s = CarSession(this, null, keepAndroidAuto = true) { reason -> handler.post { if (session === s) onWirelessSessionEnded(reason) } }
        session = s
        s.startWireless()
    }

    private val wirelessListener = object : WirelessLink.Listener {
        override fun onPeers(peers: List<NearbyDevice>) {
            val target = wirelessTarget ?: return
            if (connectingTo != null || carHost != null) return
            when (val match = findCar(peers, target)) {
                is CarMatch.Found -> {
                    connectingTo = match.device.address
                    val found = target.copy(name = match.device.name)
                    wirelessTarget = found
                    val reconnecting = reconnectUntil > 0
                    ConnectionStateHolder.update {
                        it.copy(wireless = if (reconnecting) WirelessPhase.RECONNECTING else WirelessPhase.CONNECTING, suggestion = null, target = found)
                    }
                    wirelessLink?.connect(match.device.address)
                    if (!reconnecting) armWirelessTimeout(CONNECT_TIMEOUT_MS) { onAttemptFailed() }
                }
                is CarMatch.SameName -> ConnectionStateHolder.update { it.copy(suggestion = match.device) }
                CarMatch.None -> {}
            }
        }

        override fun onCarReachable(host: String, local: InetAddress?) {
            carHost = host to local
            if (ConnectionStateHolder.snapshot.wireless == WirelessPhase.SEARCHING) {
                ConnectionStateHolder.update { it.copy(wireless = WirelessPhase.CONNECTING) }
                armWirelessTimeout(CONNECT_TIMEOUT_MS) { onAttemptFailed() }
            }
            sendHello(host, local)
        }

        override fun onGroupLost() {
            carHost = null
            connectingTo = null
            if (stopping || wirelessTarget == null) return
            if (!wirelessStreamed) {
                wirelessLink?.scan()
                return
            }
            if (needsLocationForWifiDirect() && !hasFineLocation()) {
                notifyOpenToReconnect()
                endWireless(WirelessPhase.IDLE)
                return
            }
            wirelessLog.log("link lost -- reconnecting for up to ${RECONNECT_WINDOW_MS / 1000}s")
            reconnectUntil = android.os.SystemClock.elapsedRealtime() + RECONNECT_WINDOW_MS
            ConnectionStateHolder.update { it.copy(wireless = WirelessPhase.RECONNECTING) }
            startWirelessSession()
            wirelessLink?.scan()
            armWirelessTimeout(RECONNECT_WINDOW_MS) { endWireless(WirelessPhase.IDLE) }
        }

        override fun onWifiOff() = waitForWifi()
    }

    /** Our own name first; CarbitLink's only if the car hasn't connected back within 3 s. */
    private fun sendHello(host: String, local: InetAddress?) {
        Thread({
            val before = SocketTransport.accepted
            for ((label, pkg) in listOf("own" to packageName, "carbitlink" to CarHello.CARBITLINK_PACKAGE)) {
                val answered = CarHello.send(host, local, pkg)
                val until = android.os.SystemClock.elapsedRealtime() + HELLO_WAIT_MS
                while (SocketTransport.accepted == before && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(100)
                if (SocketTransport.accepted > before) {
                    wirelessLog.log("hello answered: $label (reply=$answered)")
                    return@Thread
                }
                wirelessLog.log("hello as $label: no connect-back (reply=$answered)")
            }
            handler.post { if (carHost?.first == host) onHelloUnanswered(host, local) }
        }, "car-hello").start()
    }

    /**
     * The hotspot comes up with the car; the head unit's phone-link service does not. For the
     * first half-minute or so after the car is switched on its 10930 does not answer at all --
     * the connect does not even get refused, it just goes nowhere -- and the app used to say
     * hello twice, take 35 s doing it, and give up while the car was still booting. That is
     * exactly the case the driver hits: Bluetooth pairs within seconds of the ignition, so the
     * search starts earlier than the car can possibly answer. Now it keeps asking for the whole
     * search window, which is what the window was for.
     */
    private fun onHelloUnanswered(host: String, local: InetAddress?) {
        val window = if (autoSearch) AUTO_SEARCH_TIMEOUT_MS else SEARCH_TIMEOUT_MS
        val waited = if (wirelessStartedAt == 0L) 0L else android.os.SystemClock.elapsedRealtime() - wirelessStartedAt
        if (stopping || wirelessTarget == null || waited >= window) {
            onAttemptFailed()
            return
        }
        helloRounds++
        wirelessLog.log("car on Wi-Fi but not answering yet -- hello again (round $helloRounds, ${waited / 1000}s of ${window / 1000}s)")
        // The watchdog becomes the search window itself: the 30 s connect timeout was about to
        // cut the second hello off mid-flight anyway.
        armWirelessTimeout(window - waited) { onAttemptFailed() }
        handler.postDelayed({ if (!stopping && carHost?.first == host) sendHello(host, local) }, HELLO_RETRY_DELAY_MS)
    }

    /** Gives up, or inside the reconnect window drops the attempt and scans again. */
    private fun onAttemptFailed() {
        val phase = afterFailedAttempt(reconnectUntil, android.os.SystemClock.elapsedRealtime())
        if (phase != null) {
            endWireless(phase)
            return
        }
        wirelessLog.log("attempt failed -- scanning again inside the reconnect window")
        connectingTo = null
        carHost = null
        wirelessLink?.disconnect()
        wirelessLink?.scan()
    }

    /**
     * The car connected back and named itself, so the searching is over. What is left is waiting
     * for the head unit to ask for video, and that runs on the driver's clock: a page to open,
     * sometimes a prompt to accept. The 30 s connect watchdog was outliving the handshake and
     * killing finished sessions -- twice in one afternoon it tore down a connected car half a
     * minute after it had identified itself, then logged the failure as the car's.
     */
    private fun onCarAttached() {
        if (carAttached) return
        carAttached = true
        wirelessLog.log("car attached -- waiting up to ${ATTACHED_WAIT_MS / 60_000}min for it to ask for video")
        armWirelessTimeout(ATTACHED_WAIT_MS) { endWireless(WirelessPhase.FAILED) }
    }

    private fun onWirelessStreaming() {
        val target = wirelessTarget ?: return
        cancelWirelessTimeout()
        reconnectUntil = 0L
        wirelessStreamed = true
        quickRetries = 0
        helloRounds = 0
        carAttached = false
        wirelessStartedAt = 0L
        AppSettings.setWirelessCar(this, target)
        // The session proves this is the car; its Bluetooth is what wakes us next time.
        dev.caraalink.wireless.CarBluetooth.rememberCarIfUnset(this)
        // Recorded from a session that actually worked, so the Wi-Fi request below has a name to ask for.
        if (target.address.startsWith(WirelessLink.SOFTAP_PREFIX)) {
            wirelessLink?.ssid()?.let { AppSettings.setWirelessSsid(this, it) }
        }
        ConnectionStateHolder.update { it.copy(wireless = WirelessPhase.IDLE, suggestion = null) }
        wirelessLog.log("streaming to '${target.name}' -- remembered")
    }

    /** The car closed its connections; a group that is still up gets a fresh session and one more hello. */
    private fun onWirelessSessionEnded(reason: String) {
        session = null
        if (stopping || wirelessLink == null) return
        wirelessLog.log("wireless session ended: $reason")
        val host = carHost ?: return
        startWirelessSession()
        sendHello(host.first, host.second)
    }

    /**
     * Wi-Fi went off mid-search. Giving up here is what made the driver open the app again: the
     * service died and nothing was left to notice Wi-Fi returning. Instead the search is held --
     * the link is torn down, but the service stays up with a receiver watching for Wi-Fi, and
     * resumes by itself. Bounded, so a driver who turned Wi-Fi off on purpose isn't followed around.
     */
    private fun waitForWifi() {
        val target = wirelessTarget
        val auto = autoSearch
        if (target == null) {
            endWireless(WirelessPhase.WIFI_OFF)
            return
        }
        wirelessLog.log("Wi-Fi off -- holding the search for '${target.name}' until it returns")
        closeWireless(disconnect = false)
        ConnectionStateHolder.update { it.copy(wireless = WirelessPhase.WIFI_OFF) }
        stopWifiWatch()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1) != WifiManager.WIFI_STATE_ENABLED) return
                wirelessLog.log("Wi-Fi back on -- resuming the search")
                stopWifiWatch()
                beginWireless(target, auto = auto)
            }
        }
        wifiWatch = receiver
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
        // Registered at runtime by a service that is already foreground, so none of the manifest
        // receiver restrictions apply. NOT_EXPORTED is enough: this only ever comes from the system.
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
        armWirelessTimeout(WIFI_WAIT_MS) {
            stopWifiWatch()
            endWireless(WirelessPhase.WIFI_OFF)
        }
        // Wi-Fi Direct can report itself off while Wi-Fi is still on, and then no WIFI_STATE_CHANGED
        // is ever coming. Retry a few times on a timer instead of waiting for a broadcast that won't arrive.
        val wifiOn = runCatching { getSystemService(WifiManager::class.java)?.isWifiEnabled == true }.getOrDefault(false)
        if (wifiOn && quickRetries < MAX_QUICK_RETRIES) {
            quickRetries++
            wirelessLog.log("Wi-Fi itself is on -- retrying in 5 s (${quickRetries}/$MAX_QUICK_RETRIES)")
            handler.postDelayed({
                if (wifiWatch === receiver) {
                    stopWifiWatch()
                    beginWireless(target, auto = auto)
                }
            }, 5_000L)
        }
    }

    /**
     * With the setting on, asks Android to join the car's hotspot rather than waiting for it to
     * leave whatever network it is on. Only for a SoftAP car whose network name a working session
     * has already recorded; the scan loop runs regardless, so this only ever shortens the wait.
     */
    private fun requestCarWifi(target: RememberedCar) {
        if (!target.address.startsWith(WirelessLink.SOFTAP_PREFIX)) return
        if (!AppSettings.switchWifi(this) || !CarWifi.isAvailable()) return
        val ssid = AppSettings.wirelessSsid(this) ?: run {
            wirelessLog.log("car Wi-Fi: no network name recorded yet, connect once by hand first")
            return
        }
        if (wirelessLink?.ssid() == ssid) {
            wirelessLog.log("car Wi-Fi: already on '$ssid'")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) CarWifi.request(this, ssid, wirelessLog) {}
    }

    private fun stopWifiWatch() {
        wifiWatch?.let { runCatching { unregisterReceiver(it) } }
        wifiWatch = null
    }

    private fun endWireless(phase: WirelessPhase) {
        stopWifiWatch()
        val tried = if (wirelessStartedAt == 0L) "" else " after ${(android.os.SystemClock.elapsedRealtime() - wirelessStartedAt) / 1000}s"
        wirelessLog.log("wireless ended: $phase$tried (auto=$autoSearch, quickRetries=$quickRetries, helloRounds=$helloRounds, attached=$carAttached)")
        val shown = phaseToShow(phase, autoSearch, wirelessStreamed)
        ConnectionStateHolder.update { it.copy(wireless = shown) }
        stopping = true
        stopSelfCleanly()
    }

    private fun closeWireless(disconnect: Boolean) {
        CarWifi.release(this)
        cancelWirelessTimeout()
        wirelessLink?.let {
            if (disconnect) it.disconnect()
            it.close()
        }
        wirelessLink = null
        wirelessTarget = null
        connectingTo = null
        carHost = null
        reconnectUntil = 0L
    }

    private fun armWirelessTimeout(ms: Long, onTimeout: () -> Unit) {
        cancelWirelessTimeout()
        val r = Runnable { wirelessTimeout = null; onTimeout() }
        wirelessTimeout = r
        handler.postDelayed(r, ms)
    }

    private fun cancelWirelessTimeout() {
        wirelessTimeout?.let { handler.removeCallbacks(it) }
        wirelessTimeout = null
    }

    private fun notifyOpenToReconnect() {
        val name = wirelessTarget?.name ?: return
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.wireless_open_to_reconnect, name))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(OPEN_TO_RECONNECT_ID, n) }
    }

    /** Transport-level read/write failure, as opposed to a clean close or a real unplug. */
    private fun isTransportIoFailure(reason: String): Boolean =
        reason.contains("read failed", ignoreCase = true) || reason.contains("write failed", ignoreCase = true) ||
            reason.startsWith("watchdog")

    private fun scheduleTransportReconnect() {
        val accessory = pendingAccessory ?: return
        val qd = accessory.manufacturer == QdTransport.MANUFACTURER
        // QDLink keeps trying while plugged in; an unplug still stops the service through detachReceiver.
        if (!qd && transportReconnectAttempts >= MAX_TRANSPORT_RECONNECT_ATTEMPTS) {
            Log.w(TAG, "scheduleTransportReconnect: giving up after $transportReconnectAttempts attempts")
            stopSelfCleanly()
            return
        }
        transportReconnectAttempts++
        val delayMs = if (qd) QD_RECONNECT_DELAYS_MS[minOf(transportReconnectAttempts, QD_RECONNECT_DELAYS_MS.size) - 1]
            else TRANSPORT_RECONNECT_BASE_DELAY_MS * (1L shl (transportReconnectAttempts - 1))
        Log.i(TAG, "scheduleTransportReconnect: attempt $transportReconnectAttempts in ${delayMs}ms")
        val runnable = Runnable {
            transportReconnectRunnable = null
            if (!stopping) beginSession(accessory)
        }
        transportReconnectRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private var cleaningUp = false

    private fun stopSelfCleanly() {
        // A session stopped in here reports ERROR, which reaches maybeScheduleReconnect and calls back in.
        if (cleaningUp) return
        cleaningUp = true
        try {
            cleanUp()
        } finally {
            cleaningUp = false
        }
    }

    private fun cleanUp() {
        transportReconnectRunnable?.let { handler.removeCallbacks(it) }
        transportReconnectRunnable = null
        closeWireless(disconnect = true)
        session?.stop()
        session = null
        // Wireless sessions leave Android Auto running for a handover; the service ending is the last owner.
        dev.caraalink.aa.AaSessionProbe.active?.stop()
        // Searching phases end with the service; NOT_FOUND, FAILED and WIFI_OFF stay for Home.
        ConnectionStateHolder.update {
            val active = it.wireless == WirelessPhase.SEARCHING || it.wireless == WirelessPhase.CONNECTING || it.wireless == WirelessPhase.RECONNECTING
            it.copy(
                link = CarLink.NONE,
                // The car goes with the service, so a phase still saying ATTACHED or STREAMING is
                // stale. It used to survive here, and anything that asked later read it as a live
                // session: the Bluetooth receiver then refused to reconnect on the next drive until
                // the app was opened by hand. An ERROR stays, because Home shows what went wrong.
                phase = if (it.phase == ConnectionPhase.ERROR) it.phase else ConnectionPhase.DISCONNECTED,
                wireless = if (active) WirelessPhase.IDLE else it.wireless,
            )
        }
        sniffer?.stop()
        adbProbe?.stop()
        adbProbe = null
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "caraalink:usb-link").apply {
            setReferenceCounted(false)
            acquire(/* no timeout — released explicitly on stop/destroy */)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.fgs_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun updateNotification(snapshot: ConnectionSnapshot) {
        maybeScheduleReconnect(snapshot)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(snapshot))
    }

    private fun buildNotification(snapshot: ConnectionSnapshot): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, UsbLinkForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        // Drivers see this on every drive, so plain words; the raw error stays in the logs.
        val carName = wirelessTarget?.name ?: snapshot.carName ?: ""
        val statusText = when {
            snapshot.link == CarLink.WIRELESS && snapshot.wireless == WirelessPhase.RECONNECTING ->
                getString(R.string.fgs_reconnecting_wireless, carName)
            snapshot.link == CarLink.WIRELESS && snapshot.phase == ConnectionPhase.STREAMING ->
                getString(R.string.fgs_connected_wireless, carName)
            else -> cableStatus(snapshot)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.fgs_stop), stopIntent)
            .build()
    }

    private fun cableStatus(snapshot: ConnectionSnapshot): String = when (snapshot.phase) {
        ConnectionPhase.STREAMING -> getString(R.string.fgs_connected)
        ConnectionPhase.ERROR -> getString(R.string.fgs_problem)
        ConnectionPhase.SNIFFING -> "Diagnostic sniffer running (${snapshot.bytesRead} bytes)"
        else -> getString(R.string.fgs_connecting)
    }

    companion object {
        private const val TAG = "UsbLinkForegroundService"
        private const val CHANNEL_ID = "usb_link"
        private const val NOTIFICATION_ID = 1
        private const val MAX_TRANSPORT_RECONNECT_ATTEMPTS = 4
        private const val TRANSPORT_RECONNECT_BASE_DELAY_MS = 2_000L
        /** QDLink ignores a cable session within 6 s of the last one (Shams-eldin's Emgrand Auto, from QDLink's code). */
        private val QD_RECONNECT_DELAYS_MS = longArrayOf(6_000, 6_000, 10_000, 30_000, 60_000)
        private const val OPEN_TO_RECONNECT_ID = 4
        /**
         * A head unit powered on with the car takes its time: the hotspot has to come up and its
         * phone-link page has to be opened before it answers us at all. Half a minute was short
         * enough that the app regularly gave up while the car was still booting.
         */
        private const val SEARCH_TIMEOUT_MS = 90_000L

        /**
         * Longer again when nothing started this by hand, because nobody is watching to try again
         * and giving up early costs the whole drive. This is a backstop against searching forever,
         * not a judgement that the car is absent.
         */
        private const val AUTO_SEARCH_TIMEOUT_MS = 600_000L
        /** How long a held search waits for Wi-Fi before giving up for good. */
        private const val WIFI_WAIT_MS = 180_000L
        /** 5 s apart, so about a minute of retrying rather than fifteen seconds. */
        private const val MAX_QUICK_RETRIES = 12
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val RECONNECT_WINDOW_MS = 120_000L
        private const val HELLO_WAIT_MS = 3_000L
        /** A hello burst already takes ~35 s against a silent car, so this only spaces the rounds. */
        private const val HELLO_RETRY_DELAY_MS = 5_000L
        /** A backstop for a car that attached and then never asked for video, not a deadline for the driver. */
        private const val ATTACHED_WAIT_MS = 600_000L

        const val ACTION_START_SNIFFER = "dev.caraalink.service.action.START_SNIFFER"
        const val ACTION_START_ADB_PROBE = "dev.caraalink.service.action.START_ADB_PROBE"
        const val ACTION_STOP = "dev.caraalink.service.action.STOP"
        const val ACTION_START_SESSION = "dev.caraalink.service.action.START_SESSION"
        /** A session that just failed stops the service; a leftover ERROR seen by a later update must not. */
        /** A search nobody asked for that never reached the car ends without an error on Home. */
        internal fun phaseToShow(phase: WirelessPhase, autoSearch: Boolean, streamed: Boolean): WirelessPhase =
            if (autoSearch && !streamed && (phase == WirelessPhase.NOT_FOUND || phase == WirelessPhase.FAILED)) WirelessPhase.IDLE else phase

        internal fun shouldStopOnError(previous: ConnectionPhase?, snapshot: ConnectionSnapshot): Boolean =
            snapshot.phase == ConnectionPhase.ERROR && previous != ConnectionPhase.ERROR && snapshot.link != CarLink.WIRELESS

        /** Null keeps trying: inside the mid-drive window a failed attempt goes back to scanning. */
        internal fun afterFailedAttempt(reconnectUntil: Long, now: Long): WirelessPhase? =
            if (now < reconnectUntil) null else WirelessPhase.FAILED

        const val ACTION_START_WIRELESS = "dev.caraalink.service.action.START_WIRELESS"
        const val ACTION_STOP_WIRELESS_SEARCH = "dev.caraalink.service.action.STOP_WIRELESS_SEARCH"
        const val ACTION_REFRESH_FOREGROUND = "dev.caraalink.service.action.REFRESH_FOREGROUND"
        const val EXTRA_AUTO = "auto"
        const val EXTRA_CAR_ADDRESS = "car_address"
        const val EXTRA_CAR_NAME = "car_name"
    }
}
