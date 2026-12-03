package com.aleksandr.pockethud

/** Distinguishes continuous stalled writes from normal idle gaps. */
internal class PlaybackStallWatchdog {
    private var lastWriteAt: Long? = null
    private var lastHeadPosition = 0
    private var stalledSince = 0L
    private var bytesWithoutProgress = 0L

    fun onWrite(now: Long, head: Int, bytes: Int): Boolean {
        val previous = lastWriteAt
        lastWriteAt = now
        if (previous == null || now - previous >= 3000L || head != lastHeadPosition) {
            lastHeadPosition = head
            stalledSince = now
            bytesWithoutProgress = 0L
        }
        bytesWithoutProgress += bytes.coerceAtLeast(0)
        return now - stalledSince >= 3000L && bytesWithoutProgress >= 24000L
    }
}
