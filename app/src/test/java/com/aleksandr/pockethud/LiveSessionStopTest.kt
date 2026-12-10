package com.aleksandr.pockethud

import org.junit.Assert.*
import org.junit.Test

class LiveSessionStopTest {
    @Test fun completionWaitsForReservedPlaybackAndTrackHead() {
        val playback = LiveOutputPlayback(Unit, {}, {}, {})
        val stop = LiveSessionStop()
        stop.request(0)
        stop.inputEnded(hasAudio = true, nowMs = 10)
        stop.serverContent(200, turnComplete = true, hasOutput = true)
        assertTrue(playback.enqueue(requireNotNull(playback.generationForEnqueue()), ByteArray(640)))
        assertNull(stop.completion(700, playback.isDrained { 0 }))

        val chunk = requireNotNull(playback.poll())
        assertNull(stop.completion(710, playback.isDrained { 0 }))
        assertEquals(640, playback.write(chunk, 0, { true }) { _, _, _, count -> count })
        playback.finishChunk(chunk)
        assertNull(stop.completion(720, playback.isDrained { 319 }))
        assertEquals("drained", stop.completion(730, playback.isDrained { 320 }))
    }

    @Test fun stopDuringReconnectSendsUnacceptedTailBeforeEndMarker() {
        val stop = LiveSessionStop()
        val queue = LivePcmQueue(4, 4_000, ByteArray::size)
        val gate = LiveSocketGate<String>()
        val replacement = gate.begin()
        gate.bind(replacement, "new")
        queue.offer(LiveTranslateReference.encodePcm(shortArrayOf(123, 456), 1), 0)
        stop.request(10)

        assertFalse(gate.send { error("Replacement WebSocket is not ready") })
        assertNull(stop.completion(700, true))
        assertTrue(gate.markReady(replacement, "new"))
        val outgoing = mutableListOf<String>()
        gate.send {
            val frame = requireNotNull(queue.reserve(800))
            outgoing.add("pcm:${frame.value.size}")
            queue.settle(frame, sent = true, retry = false, nowMs = 800)
            true
        }
        gate.send {
            outgoing.add(LiveTranslateReference.audioStreamEnd())
            stop.inputEnded(hasAudio = true, nowMs = 801)
            true
        }
        assertEquals(listOf("pcm:2", """{"realtimeInput":{"audioStreamEnd":true}}"""), outgoing)
        assertNull(stop.completion(900, true))
    }

    @Test fun delayedTailCanArriveAndPlayBeforeArchiveCloses() {
        val stop = LiveSessionStop()
        assertTrue(stop.request(0))
        assertNull("Stop must not close while capture and sending drain", stop.completion(50, true))
        stop.inputEnded(hasAudio = true, nowMs = 100)
        assertNull(stop.completion(500, true))
        stop.serverContent(700, turnComplete = true, hasOutput = true)
        stop.serverContent(900, turnComplete = false, hasOutput = false) // Late input transcription.
        assertNull(stop.completion(1_000, true))
        assertNull(stop.completion(2_000, false))
        assertEquals("drained", stop.completion(2_050, true))
    }

    @Test fun secondStopDoesNotExtendDeadline() {
        val stop = LiveSessionStop()
        assertTrue(stop.request(100))
        stop.inputEnded(hasAudio = true, nowMs = 150)
        assertFalse(stop.request(5_000))
        assertNull(stop.completion(8_099, true))
        assertEquals("timeout", stop.completion(8_100, false))
    }

    @Test fun emptySessionDoesNotWaitForTranslation() {
        val stop = LiveSessionStop()
        stop.request(0)
        stop.inputEnded(hasAudio = false, nowMs = 25)
        assertEquals("empty", stop.completion(50, true))
    }

    @Test fun disconnectStillLetsReceivedAudioPlay() {
        val stop = LiveSessionStop()
        stop.request(0)
        stop.connectionLost()
        assertNull(stop.completion(100, false))
        assertEquals("connection_lost", stop.completion(200, true))
    }

    @Test fun newOutputAfterAnEarlierTurnCompletionNeedsItsOwnEnd() {
        val stop = LiveSessionStop()
        stop.request(0)
        stop.inputEnded(hasAudio = true, nowMs = 50)
        stop.serverContent(100, turnComplete = true, hasOutput = true)
        stop.serverContent(200, turnComplete = false, hasOutput = true)
        assertNull(stop.completion(1_000, true))
        stop.serverContent(1_100, turnComplete = true, hasOutput = false)
        assertEquals("drained", stop.completion(1_600, true))
    }

    @Test fun continuousTranslationWithoutTurnCompleteUsesOutputQuietTime() {
        val stop = LiveSessionStop()
        stop.request(0)
        stop.inputEnded(hasAudio = true, nowMs = 100)
        stop.serverContent(700, turnComplete = false, hasOutput = true)
        assertNull(stop.completion(2_499, true))
        assertEquals("output_idle", stop.completion(2_500, true))
    }

    @Test fun audioStreamEndMatchesTheLiveRealtimeInputSchema() {
        val envelope = org.json.JSONObject(LiveTranslateReference.audioStreamEnd())
        assertEquals(setOf("realtimeInput"), envelope.keySet())
        val input = envelope.getJSONObject("realtimeInput")
        assertEquals(setOf("audioStreamEnd"), input.keySet())
        assertEquals(true, input.get("audioStreamEnd"))
        assertFalse(
            LiveTranslateReference.buildSetup().getJSONObject("setup")
                .optJSONObject("realtimeInputConfig")?.optJSONObject("automaticActivityDetection")
                ?.optBoolean("disabled") == true
        )
    }
}
