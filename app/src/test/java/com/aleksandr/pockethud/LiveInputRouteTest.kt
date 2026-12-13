package com.aleksandr.pockethud

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInputRouteTest {
    @Test
    fun usbMicrophoneUsesLivePcmCaptureAndRejectsFallback() {
        val usb = MicSource.USB_C
        assertEquals(TranslationEngine.LIVE_WEBSOCKET, usb.resolveEngine(TranslationEngine.LIVE_WEBSOCKET))
        assertTrue(canUseLiveExternalInput(usb, 4, 4, AudioDeviceInfo.TYPE_USB_DEVICE))
        assertFalse(canUseLiveExternalInput(usb, 4, 4, AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertFalse(canUseLiveExternalInput(usb, 4, 5, AudioDeviceInfo.TYPE_USB_HEADSET))
        assertFalse(canUseLiveExternalInput(usb, null, 4, AudioDeviceInfo.TYPE_USB_DEVICE))
    }

    @Test
    fun bluetoothInputRejectsBuiltInMissingAndDifferentDevices() {
        val sco = AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        for (mic in listOf(MicSource.BLUETOOTH, MicSource.SOUNDCORE_SCO)) {
            assertTrue(canUseLiveExternalInput(mic, 2, 2, sco))
            assertFalse(canUseLiveExternalInput(mic, null, 2, sco))
            assertFalse(canUseLiveExternalInput(mic, 2, 2, AudioDeviceInfo.TYPE_BUILTIN_MIC))
            assertFalse(canUseLiveExternalInput(mic, 2, 3, sco))
        }
        assertTrue(canUseLiveExternalInput(MicSource.BLUETOOTH, 2, 2, AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertFalse(canUseLiveExternalInput(MicSource.SOUNDCORE_SCO, 2, 2, AudioDeviceInfo.TYPE_BLE_HEADSET))
    }

    @Test
    fun routeRoundTripRetiresQueuedPcmAndDrainsAllFallbackFrames() {
        val retired = LiveInputEpoch(external = true)
        retired.observeDrain(1600, retired.routeVersion)
        retired.observeDrain(0, retired.routeVersion)
        val polledBeforeReroute = requireNotNull(retired.withPcm { 17 })
        assertTrue(retired.noteRouteChange())
        assertNull(retired.withPcm { polledBeforeReroute })
        assertTrue(retired.retire())

        val restarted = LiveInputEpoch(external = true)
        val published = mutableListOf<Int>()
        restarted.observeDrain(0, restarted.routeVersion)
        for (frame in listOf(91, 92, 93)) {
            restarted.observeDrain(1600, restarted.routeVersion)
            restarted.withPcm { published.add(frame) }
        }
        assertEquals(emptyList<Int>(), published)
        val beforeCallback = restarted.routeVersion
        assertFalse(restarted.noteRouteChange())
        restarted.observeDrain(0, beforeCallback)
        assertNull(restarted.withPcm { published.add(94) })
        val afterCallback = restarted.routeVersion
        restarted.observeDrain(0, afterCallback)
        assertNull(restarted.withPcm { published.add(95) })
        restarted.observeDrain(1600, afterCallback)
        assertNull(restarted.withPcm { published.add(96) })
        restarted.observeDrain(0, afterCallback)
        restarted.withPcm { published.add(18) }
        assertEquals(listOf(18), published)
    }

    @Test
    fun soundcoreWatchdogDetectsDigitalSilenceWithoutDiscardingQuietSpeech() {
        val startup = LiveInputSignalWatchdog(1_000L)
        assertFalse(startup.observe(0, 5_999L))
        assertFalse(startup.hasSignal)
        assertTrue(startup.observe(0, 6_000L))

        val speech = LiveInputSignalWatchdog(1_000L)
        assertFalse(speech.observe(1, 5_999L))
        assertTrue(speech.hasSignal)
        assertFalse(speech.observe(0, 10_998L))
        assertTrue(speech.observe(0, 10_999L))
    }
}
