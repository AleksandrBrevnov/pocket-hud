package com.aleksandr.pockethud

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LiveOutputRouteTest {
    @Test
    fun selectedExternalOutputBlocksOtherHeadphonesUntilTheTargetReturns() {
        val initialOutputId = 7
        val reconnectedOutputId = 9
        assertTrue(canWriteLiveTranslation(true, initialOutputId, initialOutputId, true))
        assertFalse(canWriteLiveTranslation(true, null, 2, true))
        assertFalse(canWriteLiveTranslation(true, reconnectedOutputId, initialOutputId, true))
        assertTrue(canWriteLiveTranslation(true, reconnectedOutputId, reconnectedOutputId, true))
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
        assertTrue(canWriteLiveTranslation(true, null, 2, true, matchExpectedDevice = false))
        assertFalse(canWriteLiveTranslation(true, null, 2, false, matchExpectedDevice = false))
        assertTrue(canWriteLiveTranslation(false, null, 2, false))
    }

    @Test
    fun independentOutputUsesTheSelectedTransport() {
        val bluetooth = LiveOutputRoute.BLUETOOTH_MEDIA
        val usb = LiveOutputRoute.USB
        assertTrue(bluetooth.supports(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertFalse(bluetooth.supports(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(bluetooth.supports(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertTrue(usb.supports(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertTrue(usb.supports(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertFalse(usb.supports(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertFalse(usb.supports(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    }

    @Test
    fun reconnectResolvesCurrentIdByDeviceKeyAndDoesNotSubstituteAnotherDevice() {
        val headphones = "selected headphones"
        val otherDevice = "other headphones"
        val originalInventory = listOf(7 to headphones, 8 to otherDevice)
        assertEquals(7, selectLiveRouteDevice(originalInventory, headphones) { it.second }?.first)
        assertNull(selectLiveRouteDevice(originalInventory, null) { it.second })
        assertNull(selectLiveRouteDevice(listOf(8 to otherDevice), headphones) { it.second })
        assertEquals(9, selectLiveRouteDevice(listOf(9 to headphones), headphones) { it.second }?.first)
    }

    @Test
    fun usbPortWithTheSameProductNameRequiresNewSelection() {
        val type = AudioDeviceInfo.TYPE_USB_DEVICE
        val keys = LiveRouteDeviceKeys()
        val chosen = keys.key(type, 7, "card=1;device=0")
        val replacement = keys.key(type, 9, "card=1;device=0")

        assertNull(selectLiveRouteDevice(listOf(replacement), chosen) { it })
    }

    @Test
    fun bluetoothWithNoAddressCannotReattachByName() {
        val type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        val keys = LiveRouteDeviceKeys()
        val chosen = keys.key(type, 7, "")
        val replacement = keys.key(type, 9, "")

        assertNull(selectLiveRouteDevice(listOf(replacement), chosen) { it })
    }

    @Test
    fun bluetoothHardwareAddressSurvivesAChangeOfPort() {
        val type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        val keys = LiveRouteDeviceKeys()
        val chosen = keys.key(type, 7, "12:34:56:78:9a:bc")
        keys.removed(7)
        assertEquals(chosen, keys.key(type, 9, "12:34:56:78:9A:BC"))
        assertNull(selectLiveRouteDevice(listOf(keys.key(type, 10, "12:34:56:78:9A:BD")), chosen) { it })
    }

    @Test
    fun removedPortCannotReuseAnAttachmentKey() {
        val type = AudioDeviceInfo.TYPE_USB_HEADSET
        val keys = LiveRouteDeviceKeys()
        val chosen = keys.key(type, 7, "")
        assertEquals(chosen, keys.key(type, 7, ""))
        keys.removed(7)
        assertNull(selectLiveRouteDevice(listOf(keys.key(type, 7, "")), chosen) { it })
    }

    @Test
    fun callbackDuringValidationPreventsUnmuteAndPcmWrite() {
        val events = mutableListOf<String>()
        val playback = LiveOutputPlayback("FreeBuds", { events.add("mute") }, { events.add("unmute") }, {})
        val ticket = requireNotNull(playback.generationForEnqueue())
        assertTrue(playback.enqueue(ticket, ByteArray(1920)))
        val chunk = requireNotNull(playback.poll())
        val validationEntered = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val routeChanged = CountDownLatch(1)
        val invalidated = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val writer = threads.submit<Int?> {
                playback.write(chunk, 0, {
                    validationEntered.countDown()
                    check(allowWrite.await(5, TimeUnit.SECONDS))
                    true
                }, { _, _, _, count ->
                    events.add("write")
                    count
                })
            }
            assertTrue(validationEntered.await(5, TimeUnit.SECONDS))
            val callback = threads.submit {
                playback.noteRouteChange()
                routeChanged.countDown()
                playback.finishRouteChange()
                invalidated.countDown()
            }
            assertTrue(routeChanged.await(5, TimeUnit.SECONDS))
            assertFalse(invalidated.await(100, TimeUnit.MILLISECONDS))
            allowWrite.countDown()
            assertNull(writer.get(5, TimeUnit.SECONDS))
            callback.get(5, TimeUnit.SECONDS)
            assertFalse(events.any { it == "unmute" || it == "write" })
            assertNull(playback.write(chunk, 960, { true }, { _, _, _, _ -> error("stale PCM") }))
            val next = requireNotNull(playback.generationForEnqueue())
            assertTrue(playback.enqueue(next, ByteArray(1920)))
            val fresh = requireNotNull(playback.poll())
            assertEquals(960, playback.write(fresh, 0, { true }, { _, _, _, count -> count }))
        } finally {
            allowWrite.countDown()
            threads.shutdownNow()
        }
    }

    @Test
    fun closingAnOwnerDropsQueuedPcmAndRejectsLateWriterAndProducer() {
        val events = mutableListOf<String>()
        val old = LiveOutputPlayback("old", { events.add("mute $it") }, {}, { events.add("release $it") }, 8)
        val next = LiveOutputPlayback("new", {}, { events.add("unmute $it") }, {})
        val ticket = requireNotNull(old.generationForEnqueue())
        assertTrue(old.enqueue(ticket, ByteArray(4)))
        assertTrue(old.enqueue(ticket, ByteArray(4)))
        assertFalse(old.enqueue(ticket, ByteArray(2)))
        assertEquals(8, old.pendingBytes)
        val held = requireNotNull(old.poll())
        assertEquals(4, old.pendingBytes)

        old.close()
        old.close()
        assertNull(old.generationForEnqueue())
        assertEquals(0, old.pendingBytes)
        assertFalse(old.enqueue(ticket, ByteArray(2)))
        assertNull(old.write(held, 0, { true }, { _, _, _, _ -> error("released track") }))
        assertNull(next.write(held, 0, { true }, { _, _, _, _ -> error("replacement track") }))
        assertFalse(next.enqueue(ticket, ByteArray(2)))

        assertTrue(next.enqueue(requireNotNull(next.generationForEnqueue()), byteArrayOf(1, 2)))
        val fresh = requireNotNull(next.poll())
        assertEquals(2, next.write(fresh, 0, { true }, { track, _, _, count ->
            events.add("write $track")
            count
        }))
        assertEquals(listOf("mute old", "release old", "unmute new", "write new"), events)
    }

    @Test
    fun muteAndRoutingChangesRejectEvenPcmAlreadyTakenFromTheQueue() {
        val playback = LiveOutputPlayback(Unit, {}, {}, {})
        val previous = requireNotNull(playback.generationForEnqueue())
        assertTrue(playback.enqueue(previous, byteArrayOf(1, 2)))
        val held = requireNotNull(playback.poll())
        playback.suspendForRouting()
        assertNull(playback.generationForEnqueue())
        playback.resumeAfterRouting()
        assertFalse(playback.enqueue(previous, byteArrayOf(1, 2)))
        assertNull(playback.write(held, 0, { true }, { _, _, _, _ -> error("pre-routing PCM") }))
    }
}
