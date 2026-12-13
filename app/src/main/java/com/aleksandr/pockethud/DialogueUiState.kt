package com.aleksandr.pockethud

enum class ScreenMode {
    DIALOGUE,
    TRANSLATION,
    ORIGINAL;

    companion object {
        fun fromSaved(raw: String?): ScreenMode = when (raw) {
            "BOTH", "DIALOGUE" -> DIALOGUE
            "RUSSIAN", "TRANSLATION" -> TRANSLATION
            "ITALIAN", "ORIGINAL" -> ORIGINAL
            else -> DIALOGUE
        }
    }
}

internal fun shortMicLabel(mic: MicSource): String = when (mic) {
    MicSource.SMARTPHONE -> "Смартфон"
    MicSource.BLUETOOTH -> "BT гарнитура"
    MicSource.USB_C -> "USB-C"
    MicSource.SOUNDCORE_SCO -> "Soundcore BT"
    MicSource.SOUNDCORE_D3200 -> "Soundcore BLE"
}

internal fun shortOutputLabel(
    route: LiveOutputRoute,
    deviceName: String?,
    isMuted: Boolean
): String {
    if (isMuted) return "Без звука"
    val cleanDevice = deviceName?.trim()?.takeIf { it.isNotEmpty() }
    return when (route) {
        LiveOutputRoute.AUTOMATIC -> cleanDevice ?: "Авто (наушники)"
        LiveOutputRoute.BLUETOOTH_MEDIA -> cleanDevice ?: "Наушники BT"
        LiveOutputRoute.USB -> cleanDevice ?: "USB-C выход"
        LiveOutputRoute.SPEAKER -> "Динамик"
    }
}

internal fun formatRouteSubtitle(
    mic: MicSource,
    outputRoute: LiveOutputRoute,
    outputDeviceName: String?,
    isMuted: Boolean
): String = "${shortMicLabel(mic)} → ${shortOutputLabel(outputRoute, outputDeviceName, isMuted)}"
