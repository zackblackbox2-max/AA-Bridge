package dev.caraalink.link

import dev.caraalink.settings.CarKeyAction
import dev.caraalink.ui.buttonsToShow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarSessionKeyTest {

    @Test
    fun `the same key again within the window is one press`() {
        assertTrue(CarSession.isKeyRepeat(1042, lastKey = 1042, sinceLastMs = 20))
        assertTrue(CarSession.isKeyRepeat(1042, lastKey = 1042, sinceLastMs = 0))
    }

    @Test
    fun `the same key again after the window is a new press`() {
        assertFalse(CarSession.isKeyRepeat(1042, lastKey = 1042, sinceLastMs = 400))
    }

    @Test
    fun `a different key is never a repeat, however quickly it follows`() {
        assertFalse(CarSession.isKeyRepeat(1044, lastKey = 1042, sinceLastMs = 5))
    }

    @Test
    fun `the first key of a session is not a repeat`() {
        assertFalse(CarSession.isKeyRepeat(1042, lastKey = -1, sinceLastMs = 0))
    }

    @Test
    fun `a clock that went backwards is not treated as a repeat`() {
        assertFalse(CarSession.isKeyRepeat(1042, lastKey = 1042, sinceLastMs = -50))
    }

    @Test
    fun `the two known buttons match the numbers the car protocol actually sends`() {
        // CarKeys names them itself rather than importing the protocol; if one side ever
        // moves, Home and Back silently stop being Home and Back. This is that tripwire.
        assertEquals(MirrorControlChannel.KEY_HOME, dev.caraalink.settings.CarKeys.KEY_HOME)
        assertEquals(MirrorControlChannel.KEY_BACK, dev.caraalink.settings.CarKeys.KEY_BACK)
    }

    @Test
    fun `the buttons screen lists mapped buttons and anything else pressed, in order`() {
        val mapping = mapOf(1044 to CarKeyAction.BACK, 1042 to CarKeyAction.CLOSE_AA)

        assertEquals(listOf(77, 1042, 1044), buttonsToShow(mapping, setOf(1044, 77)))
        assertEquals(listOf(1042, 1044), buttonsToShow(mapping, emptySet()))
    }
}
