package com.aleksandr.pockethud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveOutputRouteTest {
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
