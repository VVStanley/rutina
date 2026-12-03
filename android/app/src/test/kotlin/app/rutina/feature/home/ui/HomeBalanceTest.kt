package app.rutina.feature.home.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeBalanceTest {
    @Test
    fun acceptsExplicitZeroAndSignedAmountsInKopecks() {
        assertEquals(0L, parseOpeningBalance("0"))
        assertEquals(-12875L, parseOpeningBalance(" -128,75 "))
        assertEquals(1050L, parseOpeningBalance("10.5"))
        assertEquals(Long.MIN_VALUE, parseOpeningBalance("-92233720368547758.08"))
    }

    @Test
    fun rejectsMissingExtraDecimalsAndOverflow() {
        assertNull(parseOpeningBalance(""))
        assertNull(parseOpeningBalance("1,234"))
        assertNull(parseOpeningBalance("92233720368547758.08"))
        assertNull(parseOpeningBalance("1e3"))
    }
}
