package com.aleksandr.pockethud

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveOutputRouteTest {
    private data class Sink(val id: Int, val type: Int)

    @Test
    fun soundcorePrefersUsbHeadsetOrDeviceOverA2dp() {
        val a2dp = Sink(1, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        val usbDevice = Sink(2, AudioDeviceInfo.TYPE_USB_DEVICE)
        val usbHeadset = Sink(3, AudioDeviceInfo.TYPE_USB_HEADSET)
        assertEquals(usbHeadset, selectSoundcoreMediaOutput(listOf(a2dp, usbDevice, usbHeadset), { it.type }, false))
        assertEquals(usbDevice, selectSoundcoreMediaOutput(listOf(a2dp, usbDevice), { it.type }, false))
        assertEquals(a2dp, selectSoundcoreMediaOutput(listOf(a2dp), { it.type }, false))
    }

    @Test
    fun usbRequiredNeverFallsBackAndCanSelectReconnectedUsb() {
        val a2dp = Sink(1, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        val speaker = Sink(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val reconnected = Sink(4, AudioDeviceInfo.TYPE_USB_DEVICE)
        assertNull(selectSoundcoreMediaOutput(listOf(a2dp, speaker), { it.type }, true))
        assertEquals(reconnected, selectSoundcoreMediaOutput(listOf(a2dp, reconnected), { it.type }, true))
        assertFalse(canWriteLiveTranslation(true, reconnected.id, a2dp.id, true))
        assertTrue(canWriteLiveTranslation(true, reconnected.id, reconnected.id, true))
    }

    @Test
    fun bluetoothTranslationRequiresAConfirmedPrivateRoute() {
        assertFalse(canWriteLiveTranslation(true, 7, null, false))
        assertFalse(canWriteLiveTranslation(true, 7, 7, false))
        assertFalse(canWriteLiveTranslation(true, 7, 8, true))
        assertTrue(canWriteLiveTranslation(true, 7, 7, true))
    }

    @Test
    fun ordinaryBluetoothAcceptsItsCommunicationHeadsetAndPhoneCanUseSpeaker() {
        assertTrue(canWriteLiveTranslation(true, null, 2, true))
        assertFalse(canWriteLiveTranslation(true, null, 2, false))
        assertTrue(canWriteLiveTranslation(false, null, 2, false))
    }
}
