package com.aleksandr.pockethud

/** Keeps one frame reserved while the sender calls WebSocket.send outside the queue lock. */
internal class LivePcmQueue<T>(
    private val capacity: Int,
    private val maxAgeMs: Long,
    private val byteCount: (T) -> Int
) {
    class Frame<T>(val value: T, val sequence: Long, val queuedAtMs: Long)

    data class Snapshot(
        val captured: Long, val accepted: Long, val dropped: Long, val remaining: Int,
        val capturedBytes: Long, val acceptedBytes: Long, val overflowBytes: Long,
        val clearedBytes: Long, val discardedBytes: Long, val maxQueueDelayMs: Long,
        val remainingBytes: Long
    )

    private val queued = ArrayDeque<Frame<T>>()
    private var reserved: Frame<T>? = null
    private var discardOnRetry = false
    private var captured = 0L
    private var accepted = 0L
    private var dropped = 0L
    private var capturedBytes = 0L
    private var acceptedBytes = 0L
    private var overflowBytes = 0L
    private var clearedBytes = 0L
    private var discardedBytes = 0L
    private var maxQueueDelayMs = 0L

    init {
        require(capacity > 1)
        require(maxAgeMs > 0)
    }

    @Synchronized fun offer(value: T, nowMs: Long): Frame<T>? {
        expire(nowMs)
        captured++
        capturedBytes += byteCount(value)
        val overflow = if (size() == capacity) queued.removeFirst() else null
        if (overflow != null) {
            dropped++
            overflowBytes += byteCount(overflow.value)
        }
        queued.addLast(Frame(value, captured, nowMs))
        return overflow
    }

    @Synchronized fun hasPending(nowMs: Long): Boolean {
        expire(nowMs)
        return size() != 0
    }

    @Synchronized fun reserve(nowMs: Long): Frame<T>? {
        check(reserved == null)
        expire(nowMs)
        val frame = queued.removeFirstOrNull() ?: return null
        maxQueueDelayMs = maxOf(maxQueueDelayMs, nowMs - frame.queuedAtMs)
        reserved = frame
        return frame
    }

    @Synchronized fun settle(frame: Frame<T>, sent: Boolean, retry: Boolean, nowMs: Long) {
        check(reserved === frame)
        reserved = null
        val bytes = byteCount(frame.value)
        when {
            sent -> {
                accepted++
                acceptedBytes += bytes
            }
            discardOnRetry -> {
                dropped++
                clearedBytes += bytes
            }
            retry && nowMs - frame.queuedAtMs < maxAgeMs -> queued.addFirst(frame)
            else -> {
                dropped++
                discardedBytes += bytes
            }
        }
        discardOnRetry = false
    }

    @Synchronized fun clear() {
        dropped += queued.size
        while (queued.isNotEmpty()) clearedBytes += byteCount(queued.removeFirst().value)
        discardOnRetry = reserved != null
    }

    @Synchronized fun snapshot(): Snapshot = Snapshot(
        captured, accepted, dropped, size(), capturedBytes, acceptedBytes, overflowBytes, clearedBytes,
        discardedBytes, maxQueueDelayMs, queued.sumOf { byteCount(it.value).toLong() } +
            (reserved?.let { byteCount(it.value) } ?: 0)
    )

    private fun size(): Int = queued.size + if (reserved == null) 0 else 1

    private fun expire(nowMs: Long) {
        while (queued.firstOrNull()?.let { nowMs - it.queuedAtMs >= maxAgeMs } == true) {
            dropped++
            discardedBytes += byteCount(queued.removeFirst().value)
        }
    }
}
