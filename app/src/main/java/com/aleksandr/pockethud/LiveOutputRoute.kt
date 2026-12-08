package com.aleksandr.pockethud

import android.media.AudioDeviceInfo

internal val PRIVATE_AUDIO_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET
)

internal fun isUsbAudioOutputType(type: Int): Boolean =
    type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE

/**
 * Select a USB sink before Bluetooth media for Soundcore. Once USB is selected,
 * a missing USB sink means no output, not a fallback to another route.
 * The caller supplies sink-only, non-Soundcore devices.
 */
internal fun <T> selectSoundcoreMediaOutput(
    devices: List<T>, typeOf: (T) -> Int, usbRequired: Boolean
): T? {
    val usb = devices.firstOrNull { typeOf(it) == AudioDeviceInfo.TYPE_USB_HEADSET }
        ?: devices.firstOrNull { typeOf(it) == AudioDeviceInfo.TYPE_USB_DEVICE }
    if (usb != null || usbRequired) return usb
    return devices.firstOrNull { typeOf(it) == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        ?: devices.firstOrNull {
            typeOf(it) == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                typeOf(it) == AudioDeviceInfo.TYPE_HEARING_AID
        }
}

internal fun canWriteLiveTranslation(
    headphonesRequired: Boolean, expectedId: Int?, routedId: Int?, privateRoute: Boolean
): Boolean = !headphonesRequired || (privateRoute && routedId != null && (expectedId == null || routedId == expectedId))
