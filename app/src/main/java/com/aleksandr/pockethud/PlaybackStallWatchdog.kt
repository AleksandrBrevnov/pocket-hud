package com.aleksandr.pockethud

internal class PlaybackStallWatchdog {
    private var lastWriteAt: Long? = null
    private var lastHeadPosition = 0
    private var stalledSince = 0L
    private var bytesWithoutProgress = 0L

    fun onWrite(nowMs: Long, headPosition: Int, bytesWritten: Int): Boolean {
        val previousWriteAt = lastWriteAt
        lastWriteAt = nowMs
        if (previousWriteAt == null || nowMs - previousWriteAt >= STALL_MS ||
            headPosition != lastHeadPosition
        ) {
            lastHeadPosition = headPosition
            stalledSince = nowMs
            bytesWithoutProgress = 0
        }
        bytesWithoutProgress += bytesWritten
        return nowMs - stalledSince >= STALL_MS && bytesWithoutProgress >= MIN_STALLED_BYTES
    }

    private companion object {
        const val STALL_MS = 3_000L
        const val MIN_STALLED_BYTES = 24_000L
    }
}
