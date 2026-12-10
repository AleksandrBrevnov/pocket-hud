package com.aleksandr.pockethud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class LiveBenchmarkReplayTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun sendsExactPcmAndSilenceInRealtimeEvenWithAPartialFrame() {
        val source = ByteArray(1500) { (it % 127).toByte() }
        val wav = folder.newFile("reference.wav")
        wav.writeBytes(WavAudioClip.pcmHeader(source.size.toLong()) + source)
        val output = mutableListOf<Pair<Long, ByteArray>>()
        var clock = 0L

        val replay = LiveBenchmarkReplay.send(
            wav, WavAudioClip.parseHeader(wav), chunkMs = 20, tailMs = 25,
            nowNs = { clock }, sleepNs = { clock += it }
        ) { output += clock to it }

        assertEquals(listOf(0L, 20_000_000L, 40_000_000L, 46_875_000L, 66_875_000L), output.map { it.first })
        assertEquals(listOf(640, 640, 220, 640, 160), output.map { it.second.size })
        assertArrayEquals(source + ByteArray(800), output.flatMap { it.second.asIterable() }.toByteArray())
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(source), replay)
        assertEquals(71_875_000L, clock)
    }

    @Test
    fun readingAChunkDoesNotShiftTheLaterDeadlines() {
        val source = ByteArray(3 * 1280)
        val wav = folder.newFile("reference.wav")
        wav.writeBytes(WavAudioClip.pcmHeader(source.size.toLong()) + source)
        val submitted = mutableListOf<Long>()
        var clock = 100L

        LiveBenchmarkReplay.send(
            wav, WavAudioClip.parseHeader(wav), chunkMs = 40, tailMs = 0,
            nowNs = { clock }, sleepNs = { clock += it }
        ) {
            submitted += clock
            clock += 700_000
        }

        assertEquals(listOf(100L, 40_000_100L, 80_000_100L), submitted)
        assertEquals(120_000_100L, clock)
    }
}
