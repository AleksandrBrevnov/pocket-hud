package com.aleksandr.pockethud

/** Gemini sends independent text deltas. Keep their whitespace until a line is displayed. */
internal class LiveTranscript {
    data class Line(val id: Long, val source: String, val translation: String, val complete: Boolean)

    private class PendingLine(val id: Long) {
        val source = StringBuilder()
        val translation = StringBuilder()
        var sourceDone = false
        var translationDone = false
        fun snapshot() = Line(id, source.toString().trim(), translation.toString().trim(), sourceDone && translationDone)
    }

    private val pending = ArrayList<PendingLine>()
    private var nextId = 0L
    private var lastTextAtMs: Long? = null

    val quietPeriodMs: Long
        get() = if (pending.any { it.source.isBlank() || it.translation.isBlank() }) 3_500L else 1_400L

    val hasOpenLine: Boolean
        get() = pending.isNotEmpty()

    fun accept(
        atMs: Long,
        source: String = "",
        translation: String = "",
        sourceFinished: Boolean = false,
        translationFinished: Boolean = false,
        turnComplete: Boolean = false
    ): List<Line> {
        val hasText = source.isNotBlank() || translation.isNotBlank()
        if (!hasText && !sourceFinished && !translationFinished && !turnComplete) return emptyList()
        val updates = mutableListOf<Line>()
        val lastTextAt = lastTextAtMs
        if (hasText && lastTextAt != null && atMs - lastTextAt >= quietPeriodMs) updates.addAll(seal())
        val changed = linkedSetOf<PendingLine>()
        fun newLine() = PendingLine(++nextId).also(pending::add)

        if (source.isNotEmpty() || sourceFinished) {
            val line = pending.firstOrNull { !it.sourceDone } ?: if (source.isNotBlank()) newLine() else null
            if (line != null) {
                line.source.append(source)
                line.sourceDone = sourceFinished
                changed.add(line)
            }
        }
        if (translation.isNotEmpty() || translationFinished || turnComplete) {
            val line = if (translation.isEmpty() && !translationFinished) {
                pending.lastOrNull { it.translation.isNotBlank() }
            } else {
                pending.firstOrNull { !it.translationDone } ?: if (translation.isNotBlank()) newLine() else null
            }
            if (line != null) {
                line.translation.append(translation)
                line.translationDone = translationFinished || turnComplete
                if (turnComplete && line.source.isNotBlank()) line.sourceDone = true
                changed.add(line)
            }
        }
        if (hasText) lastTextAtMs = atMs
        updates.addAll(changed.map(PendingLine::snapshot))
        pending.removeAll { it.sourceDone && it.translationDone }
        return updates
    }

    fun seal(): List<Line> {
        val completed = pending.map { it.snapshot().copy(complete = true) }
        pending.clear()
        lastTextAtMs = null
        return completed
    }
}
