package dev.vibenfs.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibnfsOptionsTest {
    @Test
    fun roundTripsInStableOrderAndDropsUnknownOrEmpty() {
        val parsed = parseOptions("dircache=0&version=3&timeo=150&retrans=")
        assertEquals(mapOf(LibnfsOption.DIRCACHE to "0", LibnfsOption.TIMEO to "150"), parsed)
        assertEquals("timeo=150&dircache=0", parsed.toOptions())
        assertEquals(emptyMap<LibnfsOption, String>(), parseOptions(""))
        assertEquals("", (parsed - LibnfsOption.TIMEO - LibnfsOption.DIRCACHE).toOptions())
    }

    @Test
    fun flagsValuesLibnfsWouldRefuse() {
        assertTrue(LibnfsOption.TIMEO.invalid("50"))
        assertFalse(LibnfsOption.TIMEO.invalid("100"))
        assertFalse(LibnfsOption.TIMEO.invalid(""))
        assertFalse(LibnfsOption.AUTORECONNECT.invalid("-1"))
        assertTrue(LibnfsOption.RETRANS.invalid("-"))
        assertTrue(LibnfsOption.AUTORECONNECT.invalid("-"))
        assertTrue(LibnfsOption.TIMEO.invalid("99999999"))
    }
}
