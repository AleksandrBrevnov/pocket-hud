package com.aleksandr.pockethud

import android.media.AudioDeviceInfo

internal val PRIVATE_AUDIO_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET
)

internal fun canWriteLiveTranslation(
    headphonesRequired: Boolean, expectedId: Int?, routedId: Int?, privateRoute: Boolean
): Boolean = !headphonesRequired || (privateRoute && routedId != null && (expectedId == null || routedId == expectedId))
