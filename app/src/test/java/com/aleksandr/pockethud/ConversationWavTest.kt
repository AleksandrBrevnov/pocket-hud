package com.aleksandr.pockethud

import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationWavTest {
    @get:Rule val folder = TemporaryFolder()
    private val start = Instant.parse("2026-12-01T14:05:00Z").toEpochMilli()
    private val session = "20261201_140500_1_00112233"

    @Test
    fun livePublishesOneNamedWavAfterStop() {
        val directory = folder.newFolder()
        val archive = PcmArchive(
            directory, session, maxDataBytes = 4, startedAtMillis = start,
            zoneId = ZoneOffset.UTC, singleRecording = true
        )
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertTrue(archive.offer(pcm))
        assertTrue(archive.close())
        val recording = directory.listFiles()!!.single()
        assertEquals("2026-12-01 14-05 – 14-05.wav", recording.name)
        assertArrayEquals(pcm, recording.readBytes().drop(44).toByteArray())
    }

    @Test
    fun twoHourLiveRecordingKeepsTheWholePcmStreamInOneWav() {
        val directory = folder.newFolder()
        val archive = PcmArchive(
            directory, session, startedAtMillis = start, zoneId = ZoneOffset.UTC, singleRecording = true
        )
        val pcm = ByteArray(320_000)
        for (index in 1..720) {
            assertTrue(archive.offer(pcm))
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (archive.bytesWritten < index * pcm.size.toLong() && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(index * pcm.size.toLong(), archive.bytesWritten)
        }
        assertTrue(directory.listFiles()!!.single().name.endsWith(".part"))
        assertTrue(archive.close())
        val recording = directory.listFiles()!!.single()
        assertEquals("2026-12-01 14-05 – 16-05.wav", recording.name)
        assertEquals(115_200_000L, WavAudioClip.parseHeader(recording).totalFrames)
        assertEquals(230_400_044L, recording.length())
    }

    @Test
    fun legacyPartsAreMergedInOrderWithoutChangingSources() {
        val directory = folder.newFolder()
        val archive = PcmArchive(
            directory, session, maxDataBytes = 4, startedAtMillis = start, zoneId = ZoneOffset.UTC
        )
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        assertTrue(archive.offer(pcm))
        assertTrue(archive.close())
        val conversation = RecordingConversationExport.group(directory.listFiles()!!.reversed()).single()
        val destination = folder.newFolder()
        val joined = RecordingConversationExport.prepareWav(conversation, destination, ZoneOffset.UTC)
        assertEquals("2026-12-01 14-05 – 14-05.wav", joined.name)
        assertArrayEquals(pcm, joined.readBytes().drop(44).toByteArray())
        assertEquals(5L, WavAudioClip.parseHeader(joined).totalFrames)
        assertTrue(conversation.files.all(File::isFile))
        assertEquals(joined, RecordingConversationExport.prepareWav(conversation, destination, ZoneOffset.UTC))
    }

    @Test(expected = IllegalArgumentException::class)
    fun missingPartCannotBePresentedAsACompleteConversation() {
        val directory = folder.newFolder()
        val archive = PcmArchive(
            directory, session, maxDataBytes = 2, startedAtMillis = start, zoneId = ZoneOffset.UTC
        )
        assertTrue(archive.offer(byteArrayOf(1, 2, 3, 4, 5, 6)))
        assertTrue(archive.close())
        val files = directory.listFiles()!!.sortedBy { it.name }
        val conversation = RecordingConversationExport.group(listOf(files.first(), files.last())).single()
        RecordingConversationExport.prepareWav(conversation, folder.newFolder(), ZoneOffset.UTC)
    }
}
