package com.aleksandr.pockethud

import android.media.AudioDeviceInfo

internal fun isSoundcoreDictationInput(name: CharSequence, type: Int): Boolean =
    (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
        name.contains("soundcore", ignoreCase = true) && name.contains("work", ignoreCase = true)

internal fun isSoundcoreDictationRoute(expectedId: Int?, actualId: Int?): Boolean =
    expectedId != null && actualId == expectedId
