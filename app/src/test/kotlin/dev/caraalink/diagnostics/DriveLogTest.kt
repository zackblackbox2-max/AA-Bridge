package dev.caraalink.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

class DriveLogTest {

    @Test
    fun `whole minutes are rounded down`() {
        assertEquals(5L, DriveLog.minutesBetween(0L, 5 * 60_000L + 59_000L))
        assertEquals(22L, DriveLog.minutesBetween(1_000_000L, 1_000_000L + 22 * 60_000L))
    }

    @Test
    fun `a drive shorter than a minute still counts as one`() {
        assertEquals(1L, DriveLog.minutesBetween(0L, 1L))
        assertEquals(1L, DriveLog.minutesBetween(0L, 0L))
    }
}
