package com.aleksandr.pockethud

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundcoreDictationRoutingTest {
    @Test fun advertisedInputWithoutSamplesDoesNotConfirmCapture() {
        val probe = SoundcoreCaptureProbe()

        assertFalse(probe.observeRead(samples = 0, expectedId = 208, actualId = 208))
        assertFalse(probe.observeRead(samples = 1600, expectedId = 208, actualId = 17))
        assertEquals(0L, probe.verifiedSamples)
    }

    @Test fun samplesFromTheSelectedSoundcoreConfirmCapture() {
        val probe = SoundcoreCaptureProbe()

        assertTrue(probe.observeRead(samples = 400, expectedId = 208, actualId = 208))
        assertTrue(probe.observeRead(samples = 1600, expectedId = 208, actualId = 208))
        assertEquals(2000L, probe.verifiedSamples)
    }

    @Test fun recognizesSoundcoreInputOverEitherAndroidBluetoothProfile() {
        assertTrue(isSoundcoreDictationInput("soundcore Work", AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(isSoundcoreDictationInput("Soundcore Work (D3200)", AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertFalse(isSoundcoreDictationInput("soundcore Liberty", AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(isSoundcoreDictationInput("soundcore Work", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
    }

    @Test fun directCaptureRejectsUnexpectedAndMissingInputs() {
        assertTrue(isSoundcoreDictationRoute(expectedId = 7, actualId = 7))
        assertFalse(isSoundcoreDictationRoute(expectedId = 7, actualId = 8))
        assertFalse(isSoundcoreDictationRoute(expectedId = 7, actualId = null))
        assertFalse(isSoundcoreDictationRoute(expectedId = null, actualId = 8))
        assertFalse(isSoundcoreDictationRoute(expectedId = null, actualId = null))
    }
}
