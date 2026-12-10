package com.aleksandr.pockethud

internal class LiveSessionStop {
    @Volatile var requested = false
        private set
    private var deadlineMs = 0L
    private var inputEndedAt: Long? = null
    private var hasAudio = false
    private var lostConnection = false
    private var lastContentAt = 0L
    private var terminalEvent = false
    private var receivedOutput = false
    val hasEndedInput: Boolean @Synchronized get() = inputEndedAt != null

    @Synchronized fun request(nowMs: Long): Boolean {
        if (requested) return false
        deadlineMs = nowMs + 8_000L
        requested = true
        return true
    }

    @Synchronized fun inputEnded(hasAudio: Boolean, nowMs: Long, alreadyReceivedOutput: Boolean = false) {
        if (inputEndedAt != null) return
        this.hasAudio = hasAudio
        inputEndedAt = nowMs
        receivedOutput = alreadyReceivedOutput
    }

    @Synchronized fun serverContent(nowMs: Long, turnComplete: Boolean, hasOutput: Boolean) {
        if (inputEndedAt == null) return
        lastContentAt = nowMs
        if (hasOutput || turnComplete) terminalEvent = turnComplete
        receivedOutput = receivedOutput || hasOutput
    }

    @Synchronized fun connectionLost() { lostConnection = true }

    @Synchronized fun completion(nowMs: Long, playbackDrained: Boolean): String? {
        if (!requested) return null
        if (nowMs >= deadlineMs) return "timeout"
        if (!playbackDrained) return null
        if (lostConnection) return "connection_lost"
        val endedAt = inputEndedAt ?: return null
        if (!hasAudio) return "empty"
        val quietMs = nowMs - maxOf(endedAt, lastContentAt)
        if (terminalEvent && quietMs >= 400L) return "drained"
        if (receivedOutput && quietMs >= 1_800L) return "output_idle"
        return null
    }
}
