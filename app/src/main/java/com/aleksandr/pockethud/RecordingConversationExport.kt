package com.aleksandr.pockethud

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure JVM helper for grouping and streaming ZIP export of audio recordings.
 *
 * Invariants:
 * - Pure JVM, no Android framework dependencies.
 * - Exact grouping by sessionId without heuristic truncation of archiveSegment or UUID.
 * - Numerical sorting of parts by index.
 * - Isolation of unknown/legacy files into separate single-item groups.
 * - Exclusion of .part, .incomplete, and sidecar files.
 * - Atomic ZIP creation via temporary file and streaming buffered I/O.
 * - Non-overwriting unique output naming and cleanup on failure.
 */
object RecordingConversationExport {

    data class Conversation(
        val key: String,
        val files: List<File>,
        val label: String
    )

    private val NEW_FORMAT_REGEX = Regex(
        """^record_(\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2})_(.+)_(0*(\d+))\.(wav|m4a)$""",
        RegexOption.IGNORE_CASE
    )

    private val OLD_FORMAT_REGEX = Regex(
        """^record_(.+)_(0*(\d+))\.(wav|m4a)$""",
        RegexOption.IGNORE_CASE
    )

    private val TIMESTAMP_COMPACT_REGEX = Regex(
        """^(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})"""
    )

    private val TIMESTAMP_HYPHEN_REGEX = Regex(
        """^(\d{4}-\d{2}-\d{2})_(\d{2})-(\d{2})-(\d{2})"""
    )
    private val rangeName = Regex("""^\d{4}-\d{2}-\d{2} \d{2}-\d{2} – \d{2}-\d{2}(?: \(\+\d+ д\))?(?: \(\d+\))?\.wav$""")
    private val dateAndTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.US)
    private val timeOnly = DateTimeFormatter.ofPattern("HH-mm", Locale.US)
    private val storedTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun recordingName(startedAtMillis: Long, pcmBytes: Long, zone: ZoneId): String {
        val start = Instant.ofEpochMilli(startedAtMillis).atZone(zone)
        val end = Instant.ofEpochMilli(startedAtMillis + pcmBytes / 32L).atZone(zone)
        val days = ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate())
        val daySuffix = if (days > 0) " (+$days д)" else ""
        return "${dateAndTime.format(start)} – ${timeOnly.format(end)}$daySuffix.wav"
    }

    fun displayName(file: File, zone: ZoneId = ZoneId.systemDefault()): String {
        if (rangeName.matches(file.name) || !file.extension.equals("wav", ignoreCase = true)) return file.name
        val parsed = parseFileInfo(file)
        return runCatching {
            val info = WavAudioClip.parseHeader(file)
            val start = parsed.datePrefix?.let {
                LocalDateTime.parse(it, DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.US))
                    .atZone(zone).toInstant().toEpochMilli()
            } ?: (file.lastModified() - info.dataSize / 32L)
            recordingName(start, info.dataSize, zone)
        }.getOrDefault(file.name)
    }

    fun preparedWavDirectory(outputDir: File, conversation: Conversation): File =
        File(outputDir, UUID.nameUUIDFromBytes(conversation.key.toByteArray(Charsets.UTF_8)).toString())

    fun prepareWav(
        conversation: Conversation,
        outputDir: File,
        zone: ZoneId = ZoneId.systemDefault()
    ): File {
        val files = conversation.files
        require(files.isNotEmpty() && files.all { it.extension.equals("wav", ignoreCase = true) }) {
            "Склейка доступна для WAV-записей Live"
        }
        val parsed = files.map(::parseFileInfo)
        val legacySession = parsed.first().sessionId
        if (legacySession != null) {
            require(parsed.all { it.sessionId == legacySession } &&
                parsed.map { it.index } == (1..files.size).toList()) {
                "В разговоре есть пропущенные части"
            }
            val unfinished = files.first().parentFile?.listFiles()?.any { candidate ->
                val completeName = candidate.name.removeSuffix(".incomplete").removeSuffix(".part")
                completeName != candidate.name && parseFileInfo(File(completeName)).sessionId == legacySession
            } == true
            require(!unfinished) { "В разговоре есть незавершённая часть" }
        } else {
            require(files.size == 1) { "Записи относятся к разным разговорам" }
            if (rangeName.matches(files.single().name)) {
                WavAudioClip.parseHeader(files.single())
                return files.single()
            }
        }
        val info = files.map(WavAudioClip::parseHeader)
        val totalBytes = info.sumOf { it.dataSize }
        require(totalBytes <= WavAudioClip.MAX_PCM_BYTES) { "Разговор превышает максимальный размер WAV" }
        val start = if (legacySession != null) {
            LocalDateTime.parse(extractDateTime(legacySession, parsed), storedTime)
                .atZone(zone).toInstant().toEpochMilli()
        } else {
            files.single().lastModified() - totalBytes / 32L
        }
        val fingerprint = files.joinToString("|") { "${it.absolutePath}:${it.length()}:${it.lastModified()}" }
        val directory = File(
            preparedWavDirectory(outputDir, conversation),
            UUID.nameUUIDFromBytes(fingerprint.toByteArray(Charsets.UTF_8)).toString()
        )
        check(directory.isDirectory || directory.mkdirs()) { "Не удалось создать папку для аудио" }
        val target = File(directory, recordingName(start, totalBytes, zone))
        if (target.isFile && target.length() == totalBytes + 44L) return target

        val temporary = File.createTempFile("conversation-", ".part", directory)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(WavAudioClip.pcmHeader(totalBytes))
                val buffer = ByteArray(64 * 1024)
                for ((file, wav) in files.zip(info)) {
                    RandomAccessFile(file, "r").use { input ->
                        input.seek(wav.dataOffset)
                        var remaining = wav.dataSize
                        while (remaining > 0L) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                            val count = minOf(remaining, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, count)
                            output.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                }
                output.fd.sync()
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            try {
                Files.move(temporary.toPath(), target.toPath())
            } catch (e: FileAlreadyExistsException) {
                if (!target.isFile || target.length() != totalBytes + 44L) throw e
            }
            return target
        } finally {
            temporary.delete()
        }
    }

    private data class ParsedFile(
        val file: File,
        val sessionId: String?,
        val datePrefix: String?,
        val index: Int?
    )

    fun group(files: List<File>): List<Conversation> {
        val validFiles = files.filter { file ->
            val name = file.name
            val lower = name.lowercase(Locale.US)
            val isAudio = lower.endsWith(".wav") || lower.endsWith(".m4a")
            val isIncomplete = lower.endsWith(".part") ||
                lower.endsWith(".incomplete") ||
                lower.contains(".part.") ||
                lower.contains(".incomplete.")
            isAudio && !isIncomplete
        }

        if (validFiles.isEmpty()) return emptyList()

        val parsedList = validFiles.map { file ->
            parseFileInfo(file)
        }

        val knownGroups = mutableMapOf<String, MutableList<ParsedFile>>()
        val unknownFiles = mutableListOf<ParsedFile>()

        for (parsed in parsedList) {
            if (parsed.sessionId != null) {
                knownGroups.getOrPut(parsed.sessionId) { mutableListOf() }.add(parsed)
            } else {
                unknownFiles.add(parsed)
            }
        }

        val result = mutableListOf<Conversation>()

        for ((sessionId, groupFiles) in knownGroups) {
            val sortedFiles = groupFiles.sortedWith(
                compareBy<ParsedFile> { it.index ?: Int.MAX_VALUE }
                    .thenBy { it.file.name }
            )
            val rawFiles = sortedFiles.map { it.file }
            val label = formatLabel(sessionId, sortedFiles)
            result.add(Conversation(key = sessionId, files = rawFiles, label = label))
        }

        for (unknown in unknownFiles) {
            val file = unknown.file
            val key = "file:${file.name}"
            val label = formatUnknownLabel(file)
            result.add(Conversation(key = key, files = listOf(file), label = label))
        }

        return result
    }

    private fun parseFileInfo(file: File): ParsedFile {
        val name = file.name

        val newMatch = NEW_FORMAT_REGEX.matchEntire(name)
        if (newMatch != null) {
            val datePrefix = newMatch.groupValues[1]
            val sessionId = newMatch.groupValues[2]
            val index = newMatch.groupValues[4].toIntOrNull()
            return ParsedFile(file, sessionId = sessionId, datePrefix = datePrefix, index = index)
        }

        val oldMatch = OLD_FORMAT_REGEX.matchEntire(name)
        if (oldMatch != null) {
            val sessionId = oldMatch.groupValues[1]
            val index = oldMatch.groupValues[3].toIntOrNull()
            return ParsedFile(file, sessionId = sessionId, datePrefix = null, index = index)
        }

        return ParsedFile(file, sessionId = null, datePrefix = null, index = null)
    }

    private fun formatLabel(sessionId: String, files: List<ParsedFile>): String {
        val dateStr = extractDateTime(sessionId, files)
        val count = files.size
        val countStr = formatPartsCount(count)

        val indices = files.mapNotNull { it.index }
        val hasGaps = if (indices.size == count && count > 0) {
            indices.first() != 1 || indices != (1..count).toList()
        } else {
            true
        }

        val gapSuffix = if (hasGaps) ", есть пропуски" else ""
        return "$dateStr ($countStr$gapSuffix)"
    }

    private fun formatUnknownLabel(file: File): String {
        if (rangeName.matches(file.name)) return file.nameWithoutExtension
        val dateStr = if (file.lastModified() > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(file.lastModified()))
        } else {
            null
        }
        return if (dateStr != null) {
            "$dateStr (${file.name}, 1 файл)"
        } else {
            "${file.name} (1 файл)"
        }
    }

    private fun extractDateTime(sessionId: String, files: List<ParsedFile>): String {
        val compactMatch = TIMESTAMP_COMPACT_REGEX.find(sessionId)
        if (compactMatch != null) {
            val (y, m, d, hh, mm, ss) = compactMatch.destructured
            return "$y-$m-$d $hh:$mm:$ss"
        }

        val hyphenMatch = TIMESTAMP_HYPHEN_REGEX.find(sessionId)
        if (hyphenMatch != null) {
            val (ymd, hh, mm, ss) = hyphenMatch.destructured
            return "$ymd $hh:$mm:$ss"
        }

        val firstDatePrefix = files.firstOrNull { it.datePrefix != null }?.datePrefix
        if (firstDatePrefix != null) {
            val prefixMatch = TIMESTAMP_HYPHEN_REGEX.find(firstDatePrefix)
            if (prefixMatch != null) {
                val (ymd, hh, mm, ss) = prefixMatch.destructured
                return "$ymd $hh:$mm:$ss"
            }
        }

        val firstFile = files.firstOrNull()?.file
        if (firstFile != null && firstFile.lastModified() > 0L) {
            return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(firstFile.lastModified()))
        }

        return sessionId
    }

    private fun formatPartsCount(count: Int): String {
        val rem10 = count % 10
        val rem100 = count % 100
        val word = when {
            rem100 in 11..19 -> "частей"
            rem10 == 1 -> "часть"
            rem10 in 2..4 -> "части"
            else -> "частей"
        }
        return "$count $word"
    }

    @Throws(IOException::class)
    fun writeZip(conversation: Conversation, outputDir: File): File {
        return writeArchive(
            "conversation_${safeKey(conversation.key)}",
            conversation.files.map { it.name to it },
            outputDir
        )
    }

    @Throws(IOException::class)
    fun writeBatchZip(
        conversations: List<Conversation>,
        recordings: List<File>,
        outputDir: File
    ): File {
        val included = mutableSetOf<File>()
        val entries = buildList {
            conversations.forEachIndexed { index, conversation ->
                val folder = "conversations/${index + 1}_${safeKey(conversation.key)}"
                for (file in conversation.files) {
                    checkCancelled()
                    if (included.add(file.canonicalFile)) add("$folder/${file.name}" to file)
                }
            }
            for (file in recordings) {
                checkCancelled()
                if (included.add(file.canonicalFile)) add("recordings/${file.name}" to file)
            }
        }
        return writeArchive("conversation_selection", entries, outputDir)
    }

    private fun safeKey(key: String): String = key
        .replace(Regex("[^A-Za-z0-9_-]"), "_")
        .trim('_')
        .ifEmpty { "conversation" }

    private fun writeArchive(
        baseName: String,
        entries: List<Pair<String, File>>,
        outputDir: File
    ): File {
        checkCancelled()
        require(entries.isNotEmpty()) { "No files to export" }

        for ((_, file) in entries) {
            val lower = file.name.lowercase(Locale.US)
            if (lower.endsWith(".part") || lower.endsWith(".incomplete")) {
                throw IOException("Cannot export incomplete file: ${file.name}")
            }
            if (!file.isFile || !file.canRead()) {
                throw IOException("File does not exist or cannot be read: ${file.absolutePath}")
            }
        }

        if (!outputDir.exists()) {
            outputDir.mkdirs()
        }
        check(outputDir.isDirectory) { "Output directory is not a directory: ${outputDir.absolutePath}" }

        val totalBytes = entries.sumOf { (_, file) -> file.length() }
        val usable = outputDir.usableSpace
        if (usable > 0L && usable < totalBytes + 1024L * 1024L) {
            throw IOException("Not enough free space on storage (required ~${totalBytes + 1024 * 1024} bytes, available $usable)")
        }

        var targetFile = File(outputDir, "$baseName.zip")
        var counter = 1
        while (targetFile.exists()) {
            targetFile = File(outputDir, "${baseName}_$counter.zip")
            counter++
        }

        val tempFile = File(
            outputDir,
            "${targetFile.name}.tmp_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        )

        var success = false
        try {
            FileOutputStream(tempFile).buffered().use { fos ->
                ZipOutputStream(fos).use { zos ->
                    val buffer = ByteArray(64 * 1024)
                    for ((name, file) in entries) {
                        checkCancelled()
                        val entry = ZipEntry(name)
                        entry.time = file.lastModified()
                        zos.putNextEntry(entry)
                        FileInputStream(file).buffered().use { fis ->
                            var bytesRead: Int
                            while (fis.read(buffer).also { bytesRead = it } != -1) {
                                checkCancelled()
                                zos.write(buffer, 0, bytesRead)
                            }
                        }
                        zos.closeEntry()
                    }
                    zos.finish()
                }
            }

            checkCancelled()
            Files.move(tempFile.toPath(), targetFile.toPath())
            success = true
            return targetFile
        } finally {
            if (!success && tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Экспорт отменён")
    }
}
