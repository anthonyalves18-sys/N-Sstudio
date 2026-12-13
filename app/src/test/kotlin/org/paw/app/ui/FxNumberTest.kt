package org.paw.app.ui

import org.junit.Assert.*
import org.junit.Test

class FxNumberTest {
    @Test fun boundsAndIntegers() {
        assertEquals(-2.75f, parseFx("−2,75", -3f, 3f, false))
        assertEquals(3f, parseFx("3.0", -3f, 3f, true))
        assertNull(parseFx("2.5", -3f, 3f, true))
        for (s in listOf("", "NaN", "Infinity", "1,2.3", "-3.00000001", "4", "1e2")) {
            assertNull(parseFx(s, -3f, 3f, false))
        }
    }

    @Test fun precision() {
        assertEquals("1234.567", fxText(1234.567f))
        assertEquals("0.00001", fxText(0.00001f))
        assertEquals("37.25", fxText(0.3725f, true))
        for (mix in listOf(0f, 0.33333334f, 1f)) {
            assertEquals(mix, parseFx(fxText(mix, true), 0f, 1f, false, true))
        }
    }
}
