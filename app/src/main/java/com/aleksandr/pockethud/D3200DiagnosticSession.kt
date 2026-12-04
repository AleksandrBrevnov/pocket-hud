package com.aleksandr.pockethud

import com.aleksandr.pockethud.D3200Protocol.Command
import com.aleksandr.pockethud.D3200Protocol.Frame
import java.security.KeyPair
import java.security.interfaces.ECPublicKey

/**
 * Read-only interoperability diagnostic. Does not authenticate, access recording content,
 * or issue record/start/stop, account, delete, or firmware commands.
 * No recording IDs, device identifiers, keys or raw payloads are logged.
 */
internal class D3200DiagnosticSession(
    private val send: (ByteArray) -> Unit,
    private val status: (String) -> Unit,
    private val deadline: (Long) -> Unit,
    private val close: () -> Unit,
    private val trace: (String) -> Unit,
    private val boundHint: () -> Boolean
) {
    private enum class Phase { NEW, INFO, HANDSHAKE, MODERN_LIST, LEGACY_LIST, PASSIVE, CLOSED }
    private var phase = Phase.NEW
    private var pair: KeyPair? = null
    private var recordingEvents = 0
    private var controlEvents = 0
    private var audioNotifications = 0
    private var audioBytes = 0L

    fun begin() {
        check(phase == Phase.NEW)
        trace("BLE_DIAG_BEGIN boundHint=${boundHint()} auth=NOT_ATTEMPTED_NO_CREDENTIALS")
        status("BLE тест: только диагностика, без передачи аудио")
        request(Phase.INFO, Command.INFO.frame())
    }

    fun receive(frame: Frame) {
        if (phase == Phase.CLOSED || phase == Phase.NEW) return
        val cmd = (frame.type shl 8) or frame.id
        when (cmd) {
            0x1a06 -> {
                recordingEvents++
                trace("BLE_DIAG_RECORDING_EVENT count=$recordingEvents payloadBytes=${frame.payload.size}")
            }
            0x1882 -> {
                controlEvents++
                trace("BLE_DIAG_CONTROL_EVENT count=$controlEvents signal=${frame.recordingSignal()}")
            }
            0x1a08, 0x1a12 -> {
                audioNotifications++
                audioBytes += frame.payload.size
                if (audioNotifications == 1) trace("BLE_DIAG_UNSOLICITED_AUDIO_NOTIFICATION")
            }
        }
        when (phase) {
            Phase.INFO -> if (cmd == 0x0101) {
                val p = frame.payload
                val firmware = if (!frame.isRejected && p.size >= 8) {
                    p.copyOfRange(3, 8).toString(Charsets.US_ASCII)
                        .takeIf { it.matches(Regex("[0-9]{2}[.][0-9]{2}")) } ?: "unknown"
                } else "unknown"
                val state = if (!frame.isRejected && p.size > 50)
                    D3200Protocol.u8(p, 50).takeIf { it in 0..2 }?.toString() ?: "unknown"
                    else "unknown"
                trace("BLE_DIAG_INFO firmware=$firmware recordingState=$state status=${frame.status} refused=${frame.isRejected} payloadBytes=${p.size}")
                if (frame.isRejected || p.size < 8) {
                    passive()
                } else {
                    val generated = D3200Crypto.generate()
                    pair = generated
                    request(Phase.HANDSHAKE, Command.HANDSHAKE.frame(D3200Crypto.encode(generated.public as ECPublicKey)))
                }
            }
            Phase.HANDSHAKE -> if (cmd == 0x2e01) {
                val key = pair
                pair = null
                val confirmed = if (frame.isRejected || key == null) false else runCatching {
                    D3200Crypto.sessionKey(key, frame.payload).fill(0)
                    true
                }.getOrDefault(false)
                trace("BLE_DIAG_ECDH verified=$confirmed status=${frame.status} payloadBytes=${frame.payload.size}")
                // An authenticated session is NOT established by ECDH.
                // These two ordinary list requests probe firmware compatibility only.
                // Never request any recording content, even if a list is returned.
                request(Phase.MODERN_LIST, Command.LIST.frame())
            }
            Phase.MODERN_LIST -> if (cmd == 0x1b0e) {
                listResult("1B/0E", frame)
                request(Phase.LEGACY_LIST, Command.LEGACY_LIST.frame())
            }
            Phase.LEGACY_LIST -> if (cmd == 0x1a0e) {
                listResult("1A/0E", frame)
                passive()
            }
            else -> Unit
        }
    }

    private fun listResult(label: String, frame: Frame) {
        trace("BLE_DIAG_LIST cmd=$label status=${frame.status} refused=${frame.isRejected} payloadBytes=${frame.payload.size}")
    }

    fun timeout() {
        if (phase == Phase.CLOSED) return
        trace("BLE_DIAG_TIMEOUT phase=$phase")
        when (phase) {
            Phase.HANDSHAKE -> {
                pair = null
                request(Phase.MODERN_LIST, Command.LIST.frame())
            }
            Phase.MODERN_LIST -> request(Phase.LEGACY_LIST, Command.LEGACY_LIST.frame())
            Phase.LEGACY_LIST, Phase.INFO -> passive()
            Phase.PASSIVE -> stop()
            else -> stop()
        }
    }

    private fun request(next: Phase, data: ByteArray) {
        phase = next
        deadline(6000)
        send(data)
    }

    private fun passive() {
        phase = Phase.PASSIVE
        pair = null
        trace("BLE_DIAG_PASSIVE seconds=30")
        deadline(30000)
        status("BLE тест: начни пробную запись кнопкой Soundcore; наблюдение 30 секунд")
    }

    fun stop() {
        if (phase == Phase.CLOSED) return
        trace("BLE_DIAG_END phase=$phase recordingEvents=$recordingEvents controlEvents=$controlEvents audioNotifications=$audioNotifications audioBytes=$audioBytes auth=NOT_ATTEMPTED")
        discard()
        status("BLE тест завершён. Останови перевод и отправь ЛОГ.")
        close()
    }

    fun discard() {
        phase = Phase.CLOSED
        pair = null
    }
}
