package com.aleksandr.pockethud

import org.junit.Assert.*
import org.junit.Test

class D3200DiagnosticSessionTest {
    private class Link {
        val sent = mutableListOf<Int>()
        val trace = mutableListOf<String>()
        var closed = false
        val s = D3200DiagnosticSession(
            { sent.add((D3200Protocol.u8(it, 5) shl 8) or D3200Protocol.u8(it, 6)) },
            {}, {}, { closed = true }, { trace.add(it) }, { true }
        )
        fun reply(type: Int, id: Int, bytes: ByteArray, status: Int = 1) {
            s.receive(D3200Protocol.Frame(status, type, id, bytes))
        }
    }

    @Test fun bound0368DiagnosticNeverRequestsAudioOrModifiesRecorder() {
        val l = Link()
        l.s.begin()
        val info = ByteArray(65)
        "03.68".toByteArray().copyInto(info, 3)
        info[50] = 1
        l.reply(1, 1, info)
        l.reply(0x2e, 1, byteArrayOf(-1), 255)
        l.reply(0x1b, 0x0e, byteArrayOf(-1), 255)
        l.reply(0x1a, 0x0e, byteArrayOf(-1), 255)
        l.reply(0x1a, 6, ByteArray(8))
        l.s.timeout()
        assertTrue(l.closed)
        assertEquals(listOf(0x0101, 0x2e01, 0x1b0e, 0x1a0e), l.sent)
        assertTrue(l.trace.any { it.contains("firmware=03.68") })
        assertTrue(l.trace.any { it.contains("recordingEvents=1") && it.contains("auth=NOT_ATTEMPTED") })
    }

    @Test fun missingInfoStopsWithoutAdditionalRequests() {
        val l = Link()
        l.s.begin()
        l.s.timeout()
        l.s.timeout()
        assertEquals(listOf(0x0101), l.sent)
        assertTrue(l.closed)
    }
}
