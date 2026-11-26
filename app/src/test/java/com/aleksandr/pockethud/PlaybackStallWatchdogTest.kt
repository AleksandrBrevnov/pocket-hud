package com.aleksandr.pockethud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStallWatchdogTest {
    @Test fun waitingForFirstGeminiAudioDoesNotCountAsAPlaybackStall() {
        val watchdog = PlaybackStallWatchdog()

        assertFalse(watchdog.onWrite(4_000, 0, 12_000))
        assertFalse(watchdog.onWrite(4_200, 0, 12_000))
        assertFalse(watchdog.onWrite(4_450, 2_400, 12_000))
    }

    @Test fun continuousWritesWithoutPlaybackProgressTriggerRecovery() {
        val watchdog = PlaybackStallWatchdog()

        for (time in 0L until 3_000L step 250) {
            assertFalse(watchdog.onWrite(time, 0, 12_000))
        }
        assertTrue(watchdog.onWrite(3_000, 0, 12_000))
    }

    @Test fun progressAndIdleGapsEachResetTheStallWindow() {
        val watchdog = PlaybackStallWatchdog()

        assertFalse(watchdog.onWrite(0, 0, 12_000))
        assertFalse(watchdog.onWrite(1_500, 0, 12_000))
        assertFalse(watchdog.onWrite(2_900, 2_400, 12_000))
        assertFalse(watchdog.onWrite(3_100, 2_400, 12_000))
        assertFalse(watchdog.onWrite(8_000, 2_400, 12_000))
        assertFalse(watchdog.onWrite(8_250, 2_400, 12_000))
    }
}
