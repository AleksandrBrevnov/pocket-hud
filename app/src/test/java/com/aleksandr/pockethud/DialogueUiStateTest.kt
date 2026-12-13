package com.aleksandr.pockethud

import org.junit.Assert.assertEquals
import org.junit.Test

class DialogueUiStateTest {
    @Test
    fun migratesLegacySavedScreenModes() {
        assertEquals(ScreenMode.DIALOGUE, ScreenMode.fromSaved("BOTH"))
        assertEquals(ScreenMode.DIALOGUE, ScreenMode.fromSaved("DIALOGUE"))
        assertEquals(ScreenMode.TRANSLATION, ScreenMode.fromSaved("RUSSIAN"))
        assertEquals(ScreenMode.TRANSLATION, ScreenMode.fromSaved("TRANSLATION"))
        assertEquals(ScreenMode.ORIGINAL, ScreenMode.fromSaved("ITALIAN"))
        assertEquals(ScreenMode.ORIGINAL, ScreenMode.fromSaved("ORIGINAL"))
        assertEquals(ScreenMode.DIALOGUE, ScreenMode.fromSaved(null))
        assertEquals(ScreenMode.DIALOGUE, ScreenMode.fromSaved("UNKNOWN"))
    }

    @Test
    fun formatsInputToOutputRouteSubtitle() {
        assertEquals(
            "Soundcore BLE → AirPods Pro",
            formatRouteSubtitle(MicSource.SOUNDCORE_D3200, LiveOutputRoute.BLUETOOTH_MEDIA, "AirPods Pro", isMuted = false)
        )
        assertEquals(
            "Смартфон → Динамик",
            formatRouteSubtitle(MicSource.SMARTPHONE, LiveOutputRoute.SPEAKER, null, isMuted = false)
        )
        assertEquals(
            "USB-C → Без звука",
            formatRouteSubtitle(MicSource.USB_C, LiveOutputRoute.SPEAKER, null, isMuted = true)
        )
        assertEquals(
            "BT гарнитура → Авто (наушники)",
            formatRouteSubtitle(MicSource.BLUETOOTH, LiveOutputRoute.AUTOMATIC, "", isMuted = false)
        )
    }
}
