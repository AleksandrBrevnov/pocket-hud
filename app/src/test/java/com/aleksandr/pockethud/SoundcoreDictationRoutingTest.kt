package com.aleksandr.pockethud

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundcoreDictationRoutingTest {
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
