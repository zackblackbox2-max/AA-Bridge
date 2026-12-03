package dev.caraalink.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.theme.Dash
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.caraalink.R
import dev.caraalink.settings.SettingsActivity
import dev.caraalink.wireless.CarBluetooth
import dev.caraalink.wireless.CarCompanion
import dev.caraalink.wireless.RememberedCar

/** Page with a back arrow and a title; Settings, Help and About share it. */
@Composable
fun SubScreen(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize().dashGlow(Dash.GlowIdle), color = Color.Transparent, contentColor = Dash.Text) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, tint = Dash.Teal) }
                Spacer(Modifier.width(2.dp))
                Text(title.uppercase(), color = Dash.Teal, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.5.sp)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), content = content)
        }
    }
}

@Composable
fun SettingsScreen(onBack: () -> Unit, onHelp: () -> Unit, onAbout: () -> Unit) {
    val context = LocalContext.current
    SubScreen(stringResource(R.string.settings), onBack) {
        WirelessCarRow()
        BackgroundWakeRow()
        NavAccessRow()
        LastDriveRow()
        DashGroup {
            SettingsRow(painterResource(R.drawable.ic_help), stringResource(R.string.help), onHelp)
            SettingsRow(rememberVectorPainter(Icons.Rounded.Info), stringResource(R.string.settings_about), onAbout)
            SettingsRow(painterResource(R.drawable.ic_tune), stringResource(R.string.settings_advanced)) {
                context.startActivity(Intent(context, SettingsActivity::class.java))
            }
        }
        Byline(Modifier.padding(horizontal = 24.dp, vertical = 16.dp))
    }
}

/** The remembered car, with Forget; hidden when there is none. */
@Composable
private fun WirelessCarRow() {
    val context = LocalContext.current
    var car by remember { mutableStateOf(AppSettings.wirelessCar(context)) }
    val name = car?.name ?: return
    DashGroup {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(stringResource(R.string.settings_wireless_car), style = MaterialTheme.typography.bodyLarge) },
            supportingContent = { Text(name) },
            leadingContent = { Icon(painterResource(R.drawable.ic_car), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            trailingContent = {
                TextButton(onClick = {
                    AppSettings.setWirelessCar(context, null)
                    car = null
                }) { Text(stringResource(R.string.settings_forget), fontWeight = FontWeight.Bold) }
            },
        )
        BluetoothConnectRow()
        SwitchWifiRow()
    }
}

/** Ask Android to join the car's hotspot rather than waiting for it to leave the current network. */
@Composable
private fun SwitchWifiRow() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(AppSettings.switchWifi(context)) }
    val set: (Boolean) -> Unit = { value ->
        on = value
        AppSettings.setSwitchWifi(context, value)
    }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(stringResource(R.string.settings_wifi_switch), style = MaterialTheme.typography.bodyLarge) },
        supportingContent = { Text(stringResource(R.string.settings_wifi_switch_hint)) },
        leadingContent = { Icon(painterResource(R.drawable.ic_wifi), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Switch(checked = on, onCheckedChange = set) },
        modifier = Modifier.clickable { set(!on) },
    )
}

/** The car as the system has it (an association) or as this app saved it (a paired device). */
private fun currentCar(context: Context, canAssociate: Boolean): RememberedCar? =
    (if (canAssociate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) CarCompanion.associated(context) else null)
        ?: AppSettings.carBluetooth(context)

/** What the picker needs: pairing names on 12+, and scanning, which the companion dialog does even for a paired device. */
private fun btPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    else emptyArray()

/** Connect by itself when the phone joins the car's Bluetooth: on once a paired device is chosen as the car. */
@Composable
private fun BluetoothConnectRow() {
    val context = LocalContext.current
    // An association is the only route by which the car turning up may start the link itself;
    // the paired-device list below is the fallback for phones that can't associate.
    val canAssociate = CarCompanion.isSupported(context)
    var device by remember { mutableStateOf(currentCar(context, canAssociate)) }
    var choices by remember { mutableStateOf<List<RememberedCar>?>(null) }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        // The system saves the association; arm the watch here too, in case onAssociationCreated
        // never reached us because this screen was recreated behind the dialog.
        if (canAssociate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) CarCompanion.observeAssociated(context)
        device = currentCar(context, canAssociate)
    }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) choices = CarBluetooth.paired(context)
        else Toast.makeText(context, context.getString(R.string.settings_bt_needs_permission), Toast.LENGTH_LONG).show()
    }
    // Picked from the paired list, then confirmed as a companion -- the association is what lets the
    // car's arrival start the link without the app being opened.
    val pick: (RememberedCar) -> Unit = { choice ->
        AppSettings.setCarBluetooth(context, choice)
        device = choice
        choices = null
        if (canAssociate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            CarCompanion.associate(
                context,
                choice.address,
                onPending = { sender -> chooser.launch(IntentSenderRequest.Builder(sender).build()) },
                onCreated = { car -> device = car },
                onFailed = { why -> Toast.makeText(context, context.getString(R.string.settings_bt_no_association, why ?: "?"), Toast.LENGTH_LONG).show() },
            )
        }
    }
    val set: (Boolean) -> Unit = { on ->
        when {
            !on -> {
                if (canAssociate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) CarCompanion.forget(context)
                AppSettings.setCarBluetooth(context, null)
                device = null
            }
            CarBluetooth.hasPermission(context) -> choices = CarBluetooth.paired(context)
            else -> askPermission.launch(btPermissions())
        }
    }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(stringResource(R.string.settings_bt_title), style = MaterialTheme.typography.bodyLarge) },
        supportingContent = {
            val name = device?.name
            Text(if (name == null) stringResource(R.string.settings_bt_off) else stringResource(R.string.settings_bt_on, name))
        },
        leadingContent = { Icon(painterResource(R.drawable.ic_wifi), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Switch(checked = device != null, onCheckedChange = set) },
        modifier = Modifier.clickable { set(device == null) },
    )
    choices?.let { list ->
        AlertDialog(
            onDismissRequest = { choices = null },
            title = { Text(stringResource(R.string.bt_pick_title)) },
            text = {
                Column {
                    if (list.isEmpty()) Text(stringResource(R.string.bt_pick_empty))
                    for (choice in list) {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(choice.name) },
                            modifier = Modifier.fillMaxWidth().clickable { pick(choice) },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choices = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** A dashboard tile holding a few rows. */
/** True when Android will let this app run and start a service while nothing is on screen. */
fun ignoringBatteryOptimisations(context: Context): Boolean =
    (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
        .isIgnoringBatteryOptimizations(context.packageName)

/**
 * Offered only while the exemption is missing. Without it ColorOS and the other
 * aggressive Android skins freeze the app soon after the screen goes off, and
 * the car's Bluetooth turning up wakes nothing -- so connecting needs the app
 * opened by hand, every drive.
 */
@Composable
private fun BackgroundWakeRow() {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(ignoringBatteryOptimisations(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exempt = ignoringBatteryOptimisations(context)
    }
    if (exempt) return
    DashGroup {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            overlineContent = { Text(stringResource(R.string.wake_title)) },
            headlineContent = { Text(stringResource(R.string.wake_action), style = MaterialTheme.typography.bodyLarge, color = Dash.Amber) },
            supportingContent = { Text(stringResource(R.string.wake_why), color = Dash.Muted) },
            modifier = Modifier.clickable {
                // The targeted dialog; Settings' own list is where the user lands if it is refused.
                val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:" + context.packageName))
                runCatching { ask.launch(intent) }.onFailure {
                    runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            },
        )
    }
}

/**
 * Asks for notification access, which is what lets the next turn show over the streaming page.
 * Hidden once it is granted, and hidden when the banner itself has been switched off, so it is
 * never a row about something nobody wanted.
 */
@Composable
private fun NavAccessRow() {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(dev.caraalink.nav.CarNavHints.hasAccess(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        granted = dev.caraalink.nav.CarNavHints.hasAccess(context)
    }
    if (granted || !AppSettings.navBanner(context)) return
    DashGroup {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            overlineContent = { Text(stringResource(R.string.nav_banner_title)) },
            headlineContent = { Text(stringResource(R.string.nav_access_action), style = MaterialTheme.typography.bodyLarge, color = Dash.Amber) },
            supportingContent = { Text(stringResource(R.string.nav_access_why), color = Dash.Muted) },
            modifier = Modifier.clickable {
                runCatching { ask.launch(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            },
        )
    }
}

/**
 * How the last drive went, in one line. Absent until a drive has actually
 * streamed to a car, so a fresh install shows nothing rather than zeroes.
 */
@Composable
private fun LastDriveRow() {
    val context = LocalContext.current
    val drive = remember { dev.caraalink.diagnostics.DriveLog.last(context) } ?: return
    val parts = listOf(
        stringResource(R.string.drive_minutes, drive.minutes),
        stringResource(if (drive.wireless) R.string.drive_wireless else R.string.drive_cable),
        stringResource(R.string.drive_restarts, drive.restarts),
    )
    DashGroup {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            overlineContent = { Text(stringResource(R.string.settings_last_drive)) },
            headlineContent = { Text(parts.joinToString("  ·  "), style = MaterialTheme.typography.bodyLarge) },
            supportingContent = {
                Text(android.text.format.DateUtils.getRelativeTimeSpanString(drive.endedAt).toString(), color = Dash.Muted)
            },
        )
    }
}

@Composable
internal fun DashGroup(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(shape).background(Dash.Tile).border(1.dp, Dash.TileBorder, shape),
        content = content,
    )
}

@Composable
private fun SettingsRow(icon: Painter, label: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label, style = MaterialTheme.typography.bodyLarge) },
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}
