package com.aleksandr.pockethud

import org.junit.Assert.*
import org.junit.Test

class LivePcmQueueTest {
    @Test fun plannedRotationUsesTheServerDeadline() {
        assertEquals(1_100L, LiveTranslateReference.goAwayDelayMs("1.250s", 8_000))
        assertEquals(0L, LiveTranslateReference.goAwayDelayMs("0.015s", 8_000))
        assertEquals(2_000L, LiveTranslateReference.goAwayDelayMs("40s", 2_000))
        assertEquals(2_000L, LiveTranslateReference.goAwayDelayMs("unknown", 2_000))
    }

    @Test fun delayedReadyAndSendRejectionRetryOnlyUnacceptedFramesInOrder() {
        val queue = LivePcmQueue(4, 500, String::length)
        val gate = LiveSocketGate<String>()
        val old = gate.begin()
        gate.bind(old, "old")
        val received = mutableListOf<String>()
        fun send(at: Long, refuse: Boolean = false) {
            gate.send { socket ->
                val frame = requireNotNull(queue.reserve(at))
                if (!refuse) received.add("$socket:${frame.value}")
                queue.settle(frame, sent = !refuse, retry = refuse, nowMs = at)
                !refuse
            }
        }

        queue.offer("A", 0)
        send(100)
        gate.markReady(old, "old")
        send(110)
        queue.offer("B", 120)
        send(130, refuse = true)
        val next = gate.begin()
        gate.bind(next, "new")
        queue.offer("C", 140)
        assertFalse(gate.isCurrent(old, "old"))
        assertFalse(gate.markReady(old, "old"))
        send(200)
        gate.markReady(next, "new")
        send(300)
        send(310)
        assertEquals(listOf("old:A", "new:B", "new:C"), received)
        val counts = queue.snapshot()
        assertEquals(3L, counts.accepted)
        assertEquals(counts.captured, counts.accepted + counts.dropped + counts.remaining)
    }

    @Test fun overflowAndExpiryAreCountedDuringAConnectionGap() {
        val queue = LivePcmQueue(2, 100, String::length)
        queue.offer("A", 0)
        val pending = requireNotNull(queue.reserve(5))
        queue.offer("BB", 10)
        assertEquals("BB", queue.offer("CCC", 20)?.value)
        queue.settle(pending, sent = false, retry = true, nowMs = 30)
        assertTrue(queue.hasPending(100))
        assertEquals("CCC", queue.reserve(110)?.value)
        val counts = queue.snapshot()
        assertEquals(2L, counts.dropped)
        assertEquals(2L, counts.overflowBytes)
        assertEquals(1L, counts.discardedBytes)
        assertEquals(3L, counts.remainingBytes)
        assertEquals(counts.capturedBytes, counts.acceptedBytes + counts.overflowBytes +
            counts.clearedBytes + counts.discardedBytes + counts.remainingBytes)
    }

    @Test fun clearedInputGenerationCannotRetryItsReservedFrame() {
        val queue = LivePcmQueue(2, 100, String::length)
        queue.offer("A", 0)
        val pending = requireNotNull(queue.reserve(5))
        queue.clear()
        queue.offer("BB", 8)
        queue.settle(pending, sent = false, retry = true, nowMs = 9)
        assertEquals("BB", queue.reserve(10)?.value)
        assertEquals(1L, queue.snapshot().clearedBytes)
    }
}
