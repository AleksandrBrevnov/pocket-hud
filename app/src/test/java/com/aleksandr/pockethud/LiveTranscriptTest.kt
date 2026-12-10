package com.aleksandr.pockethud

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveTranscriptTest {
    @Test fun delayedOriginalPairsWithTheCorrectTranslation() {
        val transcript = LiveTranscript()
        val rows = linkedMapOf<Long, LiveTranscript.Line>()
        fun apply(updates: List<LiveTranscript.Line>) { updates.forEach { rows[it.id] = it } }

        apply(transcript.accept(0, translation = "Да"))
        apply(transcript.accept(100, translation = ", да", turnComplete = true))
        apply(transcript.accept(150, translation = "Это 2,"))
        apply(transcript.accept(180, source = "Sì, sì", sourceFinished = true))
        apply(transcript.accept(200, source = "Sono € 2,", translation = "50 евро,"))
        apply(transcript.accept(300, source = "50, anzi 3", translation = " точнее 3"))
        apply(transcript.seal())

        assertEquals(listOf("Sì, sì", "Sono € 2,50, anzi 3"), rows.values.map { it.source })
        assertEquals(listOf("Да, да", "Это 2,50 евро, точнее 3"), rows.values.map { it.translation })
        assertTrue(rows.values.all { it.complete })
    }

    @Test fun replayOfRecordedEventsUsesPausesAndPreservesGeminiWords() {
        val transcript = LiveTranscript()
        val rows = linkedMapOf<Long, LiveTranscript.Line>()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/live-italian-baseline-transcript.jsonl"))
        fixture.bufferedReader(Charsets.UTF_8).useLines { events ->
            events.forEach { event ->
                val json = JSONObject(event)
                val server = json.getJSONObject("serverContent")
                transcript.accept(
                    json.getLong("atMs"),
                    source = server.optJSONObject("inputTranscription")?.optString("text").orEmpty(),
                    translation = server.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                ).forEach { rows[it.id] = it }
            }
        }
        transcript.seal().forEach { rows[it.id] = it }
        assertEquals(
            listOf(
                "Non sono le 2:00, sono le 3:00.",
                "Scusa, potresti ripetere un po' più lentamente?",
                "Aspetta, avevo detto 13. Anzi, 30.",
                "Senti, Can you wait a minute? Torno subito.",
                "Guarda, non è che non mi piaccia. È che costa troppo."
            ),
            rows.values.map { it.source }
        )
        assertEquals(
            listOf(
                "Сейчас не 2:00, сейчас 3:00.",
                "Извини, не мог бы ты повторить немного медленнее?",
                "Подожди, я сказал 13. Точнее, 30.",
                "Слушай, Можешь подождать минутку? Я сейчас вернусь.",
                "Смотри, дело не в том, что мне это не нравится. Просто это слишком дорого."
            ),
            rows.values.map { it.translation }
        )
    }
}
