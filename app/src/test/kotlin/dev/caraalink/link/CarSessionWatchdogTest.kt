package dev.caraalink.link

import dev.caraalink.video.CarScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarSessionWatchdogTest {

    @Test
    fun onlyAReleasedSessionStopsReopening() {
        // There is no longer a screen that says "stay shut": nothing on the car can close
        // Android Auto on purpose, so the only reason not to reopen it is a session that is over.
        assertFalse(CarSession.mayAutoOpenAa(released = true, screen = CarScreen.STARTING))
        assertTrue(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.STARTING))
        assertTrue(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.WAITING))
    }

    @Test
    fun serverCountsAsLostAfterThirtySecondsWithoutAConnection() {
        assertFalse(CarSession.lostServer(connectionActive = false, inactiveForMs = 29_999))
        assertTrue(CarSession.lostServer(connectionActive = false, inactiveForMs = 30_000))
        assertFalse(CarSession.lostServer(connectionActive = true, inactiveForMs = 60_000))
    }
}
