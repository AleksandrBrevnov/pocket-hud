package com.aleksandr.pockethud

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RecoveredFeaturesTest {
    @Test fun stalledPlaybackRequiresContinuousWrites() {
        val w = PlaybackStallWatchdog()
        assertFalse(w.onWrite(0, 0, 12000))
        assertFalse(w.onWrite(1000, 0, 12000))
        assertFalse(w.onWrite(2000, 0, 12000))
        assertTrue(w.onWrite(3000, 0, 12000))
        assertFalse(w.onWrite(4000, 1, 12000))
        assertFalse(w.onWrite(20000, 1, 12000))
    }

    @Test fun wavExportPreservesOrderedPcmAndHeader() {
        val dir = Files.createTempDirectory("pockethud-wav").toFile()
        try {
            val first = File(dir, "record_session_0001.wav")
            val second = File(dir, "record_session_0002.wav")
            val pcmA = byteArrayOf(1, 2, 3, 4)
            val pcmB = byteArrayOf(5, 6)
            first.writeBytes(WavAudioClip.pcmHeader(pcmA.size.toLong()) + pcmA)
            second.writeBytes(WavAudioClip.pcmHeader(pcmB.size.toLong()) + pcmB)
            val c = RecordingConversationExport.Conversation("session", listOf(second, first), "test")
            val result = RecordingConversationExport.prepareWav(c, File(dir, "export"))
            val info = WavAudioClip.parseHeader(result)
            assertEquals(6L, info.dataSize)
            assertArrayEquals(pcmA + pcmB, result.readBytes().drop(info.dataOffset.toInt()).toByteArray())
            assertTrue(first.exists() && second.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun wavExportRejectsMissingPart() {
        val dir = Files.createTempDirectory("pockethud-gap").toFile()
        try {
            val f = File(dir, "record_session_0002.wav")
            f.writeBytes(WavAudioClip.pcmHeader(2) + byteArrayOf(0, 0))
            try {
                RecordingConversationExport.prepareWav(
                    RecordingConversationExport.Conversation("session", listOf(f), "test"), dir)
                fail("Expected missing-part error")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("пропущенные"))
            }
        } finally { dir.deleteRecursively() }
    }
}
