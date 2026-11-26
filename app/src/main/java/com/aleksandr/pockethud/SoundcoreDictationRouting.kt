package com.aleksandr.pockethud

import android.media.AudioDeviceInfo

internal fun isSoundcoreDictationInput(name: CharSequence, type: Int): Boolean =
    (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
        name.contains("soundcore", ignoreCase = true) && name.contains("work", ignoreCase = true)

internal fun isSoundcoreDictationRoute(expectedId: Int?, actualId: Int?): Boolean =
    expectedId != null && actualId == expectedId

internal class SoundcoreCaptureProbe {
    // The capture thread writes this counter and the main thread reads it.
    @Volatile var verifiedSamples: Long = 0
        private set

    fun observeRead(samples: Int, expectedId: Int?, actualId: Int?): Boolean {
        if (samples <= 0 || !isSoundcoreDictationRoute(expectedId, actualId)) return false
        verifiedSamples += samples
        return true
    }
}
