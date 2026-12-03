package com.aleksandr.pockethud

import org.junit.Assert.*
import org.junit.Test

class SoundcorePcmHealthTest {
    @Test fun exactZeroWindow() {
        val h = SoundcorePcmHealth()
        assertFalse(h.allZero)
        h.add(ShortArray(1600), 1600)
        assertTrue(h.allZero)
        assertEquals(1600L, h.zeroSamples)
        assertEquals(0.0, h.rms, 0.0)
    }
    @Test fun lowLevelSignalIsNotDigitalSilence() {
        val h = SoundcorePcmHealth()
        h.add(shortArrayOf(0, 1, -1, 0), 4)
        assertFalse(h.allZero)
        assertEquals(2L, h.zeroSamples)
        assertEquals(1, h.peak)
        assertEquals(kotlin.math.sqrt(0.5), h.rms, 0.00001)
    }
    @Test fun handlesMinimumPcm16AndReset() {
        val h = SoundcorePcmHealth()
        h.add(shortArrayOf(Short.MIN_VALUE, 0, 100), 2)
        assertEquals(32768, h.peak)
        assertEquals(2L, h.samples)
        h.reset()
        assertEquals(0L, h.samples)
        assertFalse(h.allZero)
    }
}
