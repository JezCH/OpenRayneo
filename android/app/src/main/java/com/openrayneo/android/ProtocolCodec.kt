// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.ByteArrayOutputStream

internal object ProtocolCodec {
    data class Frame(val protocol: Int, val sequence: Int, val payload: ByteArray,
                     val flags: Int = 0, val acknowledgement: Boolean = false) {
        val requiresAcknowledgement: Boolean get() = !acknowledgement && (flags and 1 != 0)

        // The received frame owns its payload. Diagnostics, request routing and
        // audio/display consumers read the same immutable envelope; do not
        // decode/copy the Opus field independently for each consumer.
        // Raw non-Protobuf protocols never access this lazy value.
        val decodedMessage: Message by lazy { message(payload) }
    }

    fun crc16(bytes: ByteArray): Int = crcRange(bytes, 0, bytes.size)

    private fun crcRange(bytes: ByteArray, start: Int, end: Int): Int {
        var crc = 0
        for (index in start until end) {
            crc = crc xor ((bytes[index].toInt() and 255) shl 8)
            repeat(8) { crc = ((crc shl 1) xor if (crc and 0x8000 != 0) 0x1021 else 0) and 0xffff }
        }
        return crc
    }

    fun frame(protocol: Int, sequence: Int, payload: ByteArray, acknowledgement: Boolean = false): ByteArray {
        require(payload.size <= 65531) { "프로토콜 페이로드가 65531바이트를 초과함" }
        val body = be16(sequence) + byteArrayOf(0, protocol.toByte()) + payload
        val magic = if (acknowledgement) byteArrayOf(0x55, 0xaa.toByte()) else byteArrayOf(0xaa.toByte(), 0x55)
        return magic + be16(body.size) + body + be16(crc16(body))
    }

    fun acknowledgement(frame: Frame) = frame(frame.protocol, frame.sequence, byteArrayOf(), acknowledgement = true)

    fun transportAcknowledgements(frames: List<Frame>): List<ByteArray> =
        frames.filter { it.requiresAcknowledgement }.map(::acknowledgement)

    /** 1 = registration, 2 = reconnect. Callers must establish recovery eligibility. */
    fun pairingIntent(previouslyAuthenticatedRecovery: Boolean): Byte =
        if (previouslyAuthenticatedRecovery) 2 else 1

    /** Existing system pairing selects reconnect even on manual connect.
     * A zero/absent vendor identity is not proof of missing registration. Do not
     * regress the previously authenticated guest reconnect or silently re-register. */
    fun pairingIntentForLink(automatic: Boolean, systemBonded: Boolean): Byte {
        check(!automatic || systemBonded) { "기존 시스템 페어링이 없어 자동 연결 중단" }
        return pairingIntent(systemBonded)
    }

    /** Raw state notifications, not TLV. Upstream documents 17 00 02 02 00
     * (command 23); preserve the second byte without inventing its meaning. */
    fun pairingStatusBytes(payload: ByteArray): List<Int>? {
        if (payload.size !in 4..5 || (payload[0].toInt() and 255) !in setOf(22, 23) ||
            u16(payload, 1) != payload.size - 3) return null
        return payload.drop(3).map { it.toInt() and 255 }
    }

    fun pairingStatus(payload: ByteArray): Int? = pairingStatusBytes(payload)?.firstOrNull()

    /** Official APK 1.0.30 sc/b.k 488..520 -> sc/d.e: empty or
     * nonzero first byte is rejection; zero is positive. Only the known
     * raw cmd22 shapes are interpreted. cmd23 registration is independent. */
    fun initialPairingAccepted(payload: ByteArray): Boolean? {
        if (payload.firstOrNull()?.toInt() != 22) return null
        if (payload.contentEquals(byteArrayOf(22, 0, 0))) return false
        return pairingStatusBytes(payload)?.firstOrNull()?.let { it == 0 }
    }

    fun shouldRejectInitialPairing(accepted: Boolean?, ble: Boolean, pairingStarted: Boolean, ready: Boolean) =
        accepted == false && ble && pairingStarted && !ready

    fun isCapabilityRequest(frame: Frame): Boolean = decodeCapabilities(frame)?.type == 1

    /** Only explicit launcher settings/readback and enabling commands, one ATT payload.
     * AIX IO/Turbo IO demonstrate BLE launcher traffic; no guessed capability or account writes. */
    fun isBleLauncherControl(bytes: ByteArray, maxPayload: Int): Boolean {
        if (bytes.size !in 10..maxPayload) return false
        // A stream decoder may resynchronize past damaged or incomplete input.
        // The BLE control allowlist covers exactly the bytes we submit, not
        // merely one recoverable frame somewhere inside those bytes.
        if (bytes[0] != 0xaa.toByte() || bytes[1] != 0x55.toByte() ||
            u16(bytes, 2) != bytes.size - 6 ||
            crcRange(bytes, 4, bytes.size - 2) != u16(bytes, bytes.size - 2)) return false
        return runCatching {
            val frame = StreamDecoder().append(bytes).single()
            if (frame.protocol != 15 || frame.acknowledgement) return@runCatching false
            val message = message(frame.payload)
            val body = org.json.JSONObject(message.json ?: return@runCatching false)
            val payload = body.optJSONObject("payload") ?: return@runCatching false
            val cmd = body.optString("cmd")
            allowedBleLauncher(message.type, cmd, payload.opt("mode"), payload.opt("value"), payload.opt("data"))
        }.getOrDefault(false)
    }

    fun allowedBleLauncher(type: Int, command: String, mode: Any?, value: Any?, data: Any?): Boolean =
        when (type) {
            1 -> command == "request_general_status" && mode == 0 && value == 0 && data == ""
            4 -> command == "request_general_settings" && mode == 0 && value == 0 && data == ""
            16 -> command in setOf("set_ai_state", "set_ai_voice_wakeup") && mode == 1 && value == 0 && data == ""
            else -> false
        }

    /** Documented raw host visibility command 31; not a TLV or business ACK. */
    fun hostVisibility(sequence: Int, visible: Boolean): ByteArray =
        frame(0x10, sequence, byteArrayOf(0x1f, 0, 1, if (visible) 2 else 1))

    /** RNLink business 6, not navigation business 0x20 or RAPP/SLP2.
     * Stock 1.0.7.15 phase15: singleton-object items, 128 entries, 8192
     * UTF-8 bytes, four decimal version components. Only the host service
     * owner may declare actual feature support. */
    data class CapabilityMessage(val type: Int, val result: String?,
                                 val capabilities: Map<String, String>)

    private val capabilityVersion = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
    private val capabilityResults = setOf("OK", "TEMP_UNAVAILABLE", "UNSUPPORTED_TYPE",
        "INVALID_REQUEST", "INTERNAL_ERROR")

    private fun validCapability(name: String, version: String): Boolean =
        name.toByteArray(Charsets.UTF_8).size in 1..32 &&
            name.split('.').let { it.size == 3 && it.all { segment -> segment.isNotEmpty() } } &&
            capabilityVersion.matches(version)

    fun hostCapabilities(sequence: Int, reply: Boolean, capabilities: Map<String, String>): ByteArray {
        require(capabilities.size <= 128 && capabilities.all { (name, version) -> validCapability(name, version) })
        val items = capabilities.toSortedMap().entries.joinToString(",", "[", "]") { (name, version) ->
            "{${org.json.JSONObject.quote(name)}:${org.json.JSONObject.quote(version)}}"
        }
        val json = if (reply) """{"type":2,"ret":"OK","capabilities":$items}"""
            else """{"type":3,"capabilities":$items}"""
        val payload = json.toByteArray(Charsets.UTF_8)
        require(payload.size in 1..8192)
        return frame(0x06, sequence, payload)
    }

    /** Reject invalid shapes; do not turn them into an empty peer registry.
     * Duplicate names are ambiguous; no unverified normalization policy. */
    fun decodeCapabilities(frame: Frame): CapabilityMessage? {
        if (frame.protocol != 0x06 || frame.acknowledgement || frame.payload.size !in 1..8192) return null
        return runCatching {
            val utf8 = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(frame.payload)).toString()
            val reader = org.json.JSONTokener(utf8)
            val root = reader.nextValue() as? org.json.JSONObject ?: return null
            if (reader.nextClean() != '\u0000') return null
            val type = root.opt("type") as? Int ?: return null
            if (type == 1) return if (root.length() == 1) CapabilityMessage(1, null, emptyMap()) else null
            if (type !in 2..3 || root.length() != (if (type == 2) 3 else 2)) return null
            val result = if (type == 2) root.opt("ret") as? String ?: return null else null
            if (type == 2 && result !in capabilityResults) return null
            val items = root.optJSONArray("capabilities") ?: return null
            if (items.length() > 128 || (result != null && result != "OK" && items.length() != 0)) return null
            val entries = linkedMapOf<String, String>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: return null
                if (item.length() != 1) return null
                val name = item.keys().next()
                val version = item.opt(name) as? String ?: return null
                if (!validCapability(name, version) || entries.put(name, version) != null) return null
            }
            CapabilityMessage(type, result, entries.toMap())
        }.getOrNull()
    }

    fun emptyCapabilityReply(sequence: Int): ByteArray =
        hostCapabilities(sequence, reply = true, capabilities = emptyMap())

    fun capabilityQuery(sequence: Int): ByteArray =
        frame(0x06, sequence, """{"type":1}""".toByteArray(Charsets.UTF_8))

    fun recordingVisibility(sequence: Int, visible: Boolean): ByteArray =
        display(0x0e, sequence, 14, """{"isAppForeground":$visible}""", byteArrayOf())

    fun pairing(sequence: Int, command: Int, fields: List<Pair<Int, ByteArray>>): ByteArray {
        val tlvs = ByteArrayOutputStream()
        fields.forEach { (tag, value) ->
            tlvs.write(tag)
            tlvs.write(be16(value.size))
            tlvs.write(value)
        }
        val body = tlvs.toByteArray()
        return frame(0x10, sequence, byteArrayOf(command.toByte()) + be16(body.size) + body)
    }

    fun pairingFields(payload: ByteArray): Map<Int, ByteArray> {
        require(payload.size >= 3 && u16(payload, 1) == payload.size - 3) { "인증 메시지 길이가 잘못됨" }
        val fields = mutableMapOf<Int, ByteArray>()
        var offset = 3
        while (offset < payload.size) {
            require(offset + 3 <= payload.size) { "인증 TLV가 불완전함" }
            val tag = payload[offset].toInt() and 255
            val size = u16(payload, offset + 1)
            offset += 3
            require(offset + size <= payload.size) { "인증 TLV 내용이 불완전함" }
            val value = payload.copyOfRange(offset, offset + size)
            // Security-sensitive singleton values must not depend on TLV order.
            // Identical repeats and unrelated extension tags retain compatibility.
            val previous = fields[tag]
            if (tag in setOf(16, 17, 25, 26) && previous != null)
                require(previous.contentEquals(value)) { "인증 TLV의 중복 필드 값이 서로 다름" }
            fields[tag] = value
            offset += size
        }
        return fields
    }

    fun notification(sequence: Int, json: String): ByteArray {
        val text = json.toByteArray(Charsets.UTF_8)
        // AssistantMsg: action=1, type=2, JSON field 3, empty binary field 4.
        val protobuf = byteArrayOf(8, 1, 16, 2, 26) + varint(text.size) + text + byteArrayOf(34, 0)
        return frame(0x15, sequence, protobuf)
    }

    fun display(protocol: Int, sequence: Int, type: Int, json: String, binary: ByteArray? = null): ByteArray {
        val bytes = json.toByteArray(Charsets.UTF_8)
        return frame(protocol, sequence, byteArrayOf(8, 1, 16) + varint(type) + byteArrayOf(26) + varint(bytes.size) + bytes + (binary?.let { byteArrayOf(34) + varint(it.size) + it } ?: byteArrayOf()))
    }

    /** Navigation uses the full recovered six-field PbMsg envelope. Keep
     * its inner sequence separate from the transport's 16-bit sequence. */
    fun navigationCapabilityQuery(sequence: Int, querySequence: Int, requestId: String): ByteArray {
        require(querySequence > 0)
        // UUID-style ASCII identifier, safe to embed without escaping.
        require(requestId.length in 1..64 && requestId.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' })
        val json = """{"request_id":"$requestId","required_protocol_version":1}""".toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(8, 1, 16, 0x30, 26) + varint(json.size) + json +
            byteArrayOf(40) + varint(querySequence) + byteArrayOf(48, 1)
        return frame(0x20, sequence, payload)
    }

    /** Stock PRESET_SYNC: mode=1, positive inner sequence, no binary.
     * Addresses remain in the phone; IDs are 16 ASCII characters. */
    fun navigationPresetSync(sequence: Int, querySequence: Int, requestId: String,
                             revision: Int, homeId: String, companyId: String): ByteArray {
        require(querySequence > 0 && revision >= 0)
        require(requestId.length in 1..64 && requestId.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' })
        require(homeId.matches(Regex("[0-9a-f]{16}")) && companyId.matches(Regex("[0-9a-f]{16}")) && homeId != companyId)
        val json = """{"request_id":"$requestId","revision":$revision,"home":{"available":true,"preset_id":"$homeId"},"company":{"available":true,"preset_id":"$companyId"}}""".toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(8, 1, 16, 0x10, 26) + varint(json.size) + json +
            byteArrayOf(40) + varint(querySequence) + byteArrayOf(48, 1)
        return frame(0x20, sequence, payload)
    }

    /** Stock 0x3C is a mode=0/inner sequence=0 binary message. Zero fields are omitted. */
    fun navigationSceneFragment(sequence: Int, header: String, binary: ByteArray): ByteArray {
        require(binary.size in 1..4096)
        return display(0x20, sequence, 0x3c, header, binary)
    }

    data class Message(val type: Int, val json: String?, val audio: ByteArray?,
                       val version: Int = 0, val sequence: Long = 0, val mode: Long = 0)

    fun message(payload: ByteArray): Message {
        var offset = 0
        fun variable(): Int {
            var result = 0
            for (shift in 0..28 step 7) {
                require(offset < payload.size) { "Protobuf 필드가 불완전함" }
                val value = payload[offset++].toInt() and 255
                // The fifth byte of a uint32 varint has only four value bits.
                // Reject overflow rather than aliasing an out-of-range wire value
                // to a normal message type, tag, length or correlation sequence.
                require(shift != 28 || value and 0xf0 == 0) { "Protobuf 필드가 32비트를 초과함" }
                result = result or ((value and 127) shl shift)
                if (value and 128 == 0) return result
            }
            error("Protobuf 필드가 너무 김")
        }
        var type = -1
        var version = 0
        var sequence = 0L
        var mode = 0L
        var json: String? = null
        var audio: ByteArray? = null
        while (offset < payload.size) {
            val tag = variable()
            when (tag and 7) {
                0 -> {
                    val value = variable()
                    when (tag ushr 3) {
                        1 -> version = value
                        2 -> type = value
                        5 -> sequence = value.toLong() and 0xffffffffL
                        6 -> mode = value.toLong() and 0xffffffffL
                    }
                }
                2 -> {
                    val size = variable()
                    require(size >= 0 && size <= payload.size - offset) { "Protobuf 내용이 불완전함" }
                    if (tag ushr 3 == 3) json = String(payload, offset, size, Charsets.UTF_8)
                    if (tag ushr 3 == 4) audio = payload.copyOfRange(offset, offset + size)
                    offset += size
                }
                1 -> { require(payload.size - offset >= 8); offset += 8 }
                5 -> { require(payload.size - offset >= 4); offset += 4 }
                else -> error("지원하지 않는 Protobuf 타입")
            }
        }
        return Message(type, json, audio, version, sequence, mode)
    }

    private fun varint(value: Int): ByteArray {
        var remaining = value
        val output = ByteArrayOutputStream()
        while (remaining >= 128) {
            output.write((remaining and 127) or 128)
            remaining = remaining ushr 7
        }
        output.write(remaining)
        return output.toByteArray()
    }

    private fun be16(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())
    private fun u16(bytes: ByteArray, offset: Int) =
        ((bytes[offset].toInt() and 255) shl 8) or (bytes[offset + 1].toInt() and 255)

    class StreamDecoder(private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
        private var pending = byteArrayOf()
        private var incompleteSince: Long? = null
        private var discardedBytes = 0L
        private var invalidLengths = 0L
        private var invalidCrc = 0L
        private var invalidOffsets = 0L
        private var staleResets = 0L
        var diagnostic: ((String) -> Unit)? = null
        val pendingBytes: Int get() = pending.size
        val diagnosticState: String get() = "pending=${pending.size} discarded=$discardedBytes invalidLength=$invalidLengths crcFailure=$invalidCrc invalidOffset=$invalidOffsets staleReset=$staleResets"

        fun append(bytes: ByteArray): List<Frame> {
            if (bytes.isEmpty()) return emptyList()
            val now = monotonicMs()
            val before = discardedBytes + invalidLengths + invalidCrc + invalidOffsets + staleResets
            // Stock SDK pc/h has a 30-second incomplete-buffer reset. A stale
            // truncated header must not swallow later independent messages.
            // Bound the age of an incomplete prefix, not the gap between reads:
            // continuous subsequent input must not indefinitely renew it.
            if (incompleteSince?.let { now - it >= 30_000L } == true) {
                discardedBytes += pending.size
                staleResets++
                pending = byteArrayOf()
                incompleteSince = null
            }
            pending += bytes
            val frames = mutableListOf<Frame>()
            var cursor = 0
            while (pending.size - cursor >= 4) {
                var start = cursor
                while (start < pending.size - 1 &&
                    !((pending[start] == 0xaa.toByte() && pending[start + 1] == 0x55.toByte()) ||
                        (pending[start] == 0x55.toByte() && pending[start + 1] == 0xaa.toByte()))) start++
                if (start == pending.size - 1) {
                    discardedBytes += pending.size - cursor - 1
                    cursor = start
                    incompleteSince = null
                    break
                }
                if (start > cursor) { incompleteSince = null; discardedBytes += start - cursor }
                cursor = start
                if (pending.size - cursor < 4) break
                val length = u16(pending, cursor + 2)
                if (length < 4) {
                    invalidLengths++; discardedBytes++
                    cursor++
                    incompleteSince = null
                    continue
                }
                val total = length + 6
                if (pending.size - cursor < total) break
                val bodyStart = cursor + 4
                val bodyEnd = bodyStart + length
                if (crcRange(pending, bodyStart, bodyEnd) != u16(pending, bodyEnd)) {
                    invalidCrc++; discardedBytes++
                    cursor++
                    incompleteSince = null
                    continue
                }
                val flags = pending[bodyStart + 2].toInt() and 255
                val protocolOffset = 3 + (if (flags and 2 != 0) 1 else 0) + ((flags ushr 5) and 7)
                if (protocolOffset < length) {
                    frames += Frame(pending[bodyStart + protocolOffset].toInt() and 255, u16(pending, bodyStart),
                        pending.copyOfRange(bodyStart + protocolOffset + 1, bodyEnd), flags, pending[cursor] == 0x55.toByte())
                } else { invalidOffsets++; discardedBytes += total }
                cursor += total
                incompleteSince = null
            }
            // Preserve only the incomplete tail; payloads already have independent ownership.
            if (cursor > 0) pending = pending.copyOfRange(cursor, pending.size)
            incompleteSince = if (pending.isEmpty()) null else incompleteSince ?: now
            if (before != discardedBytes + invalidLengths + invalidCrc + invalidOffsets + staleResets) {
                diagnostic?.let { callback -> runCatching { callback(diagnosticState) } }
            }
            return frames
        }
    }
}
