package com.aleksandr.pockethud

import org.json.JSONArray
import org.json.JSONObject

object LiveTranslateReference {
    const val MODEL_NAME = "models/gemini-4-live-translate"
    const val TARGET_LANGUAGE_CODE = "ru"
    const val SHORT_TRANSLATION_CONTEXT =
        "Переводи разговор на русский, включая фразы на других языках. Сохраняй смысл и поправки говорящего. Выводи только перевод"

    private const val TRANSLATION_CONTEXT =
        "Translate conversational Italian and English into Russian, including when the speaker switches languages. " +
            "Preserve complete requests, references to speaking pace, negation, names and numbers. " +
            "For example, keep the full request to repeat something more slowly. " +
            "When 'pronto' is a greeting or audio check, translate it as 'Алло?'. " +
            "When it means readiness, such as 'è pronto', translate the meaning as 'готово' or 'готов' as appropriate."

    fun buildSetup(): JSONObject {
        val setup = JSONObject()
        setup.put("model", MODEL_NAME)
        setup.put(
            "systemInstruction",
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", TRANSLATION_CONTEXT)))
        )

        val translationConfig = JSONObject()
        translationConfig.put("targetLanguageCode", TARGET_LANGUAGE_CODE)
        translationConfig.put("echoTargetLanguage", false)

        val generationConfig = JSONObject()
        val responseModalities = JSONArray()
        responseModalities.put("AUDIO")
        generationConfig.put("responseModalities", responseModalities)
        generationConfig.put("translationConfig", translationConfig)

        setup.put("generationConfig", generationConfig)
        setup.put("inputAudioTranscription", JSONObject())
        setup.put("outputAudioTranscription", JSONObject())

        val envelope = JSONObject()
        envelope.put("setup", setup)
        return envelope
    }

    fun encodePcm(samples: ShortArray, length: Int): ByteArray {
        require(length in 0..samples.size) {
            "length $length out of valid range 0..${samples.size}"
        }
        val bytes = ByteArray(length * 2)
        for (i in 0 until length) {
            val s = samples[i].toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    fun audioStreamEnd(): String =
        JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()

    private val durationSeconds = Regex("""[0-9]+(?:\.[0-9]{1,9})?s""")

    fun goAwayDelayMs(timeLeft: String, preferredDelayMs: Long): Long {
        if (!durationSeconds.matches(timeLeft)) return preferredDelayMs
        val seconds = timeLeft.dropLast(1).toDoubleOrNull() ?: return preferredDelayMs
        return (seconds * 1_000 - 150).toLong().coerceIn(0L, preferredDelayMs)
    }

    // Accept the documented serverContent envelope and the legacy flat form.
    fun hasContentEvent(root: JSONObject): Boolean =
        root.optJSONObject("serverContent") != null ||
            listOf("outputTranscription", "inputTranscription", "inputAudioTranscription",
                "interimInputTranscription", "interrupted", "turnComplete", "finished", "modelTurn")
                .any { root.has(it) }

    fun outputText(serverContent: JSONObject): String {
        val direct = serverContent.optJSONObject("outputTranscription")
        if (direct != null) {
            return direct.optString("text", "")
        }
        val nested = serverContent.optJSONObject("serverContent")?.optJSONObject("outputTranscription")
        if (nested != null) {
            return nested.optString("text", "")
        }
        return ""
    }
}
