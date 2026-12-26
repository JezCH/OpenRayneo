// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** ORPCM1 mono remains readable; ORPCM2 retains both channels with a frame-based time cursor. */
internal class MeetingAudioStore(context: Context) {
    // Live capture, migration and native import may own independent writer
    // instances. Never race first creation of the shared encryption key.
    private companion object { val keyLock = Any() }
    private val folder = File(context.filesDir, "meeting-audio").apply { mkdirs() }
    private fun file(id: String): File { require(id.matches(Regex("[A-Za-z0-9-]{1,80}"))); return File(folder, "$id.pcm.enc") }
    private val secret by lazy { key() }
    private val readSecret by lazy { checkNotNull(existingKey()) { "기존 녹음 암호화 키를 확인할 수 없습니다" } }
    private var output: DataOutputStream? = null
    private val buffer = ByteArrayOutputStream(64000)
    private var recordingId: String? = null
    private var channels = 1
    private var samples = 0L
    @JvmOverloads fun start(id: String, channels: Int = 1) {
        check(output == null); require(channels in 1..2)
        // The PCM block buffer below already batches writes. Do not add a
        // second buffered stream that could retry partially failed ciphertext
        // on close. CREATE_NEW also prevents truncating an existing record.
        val target = file(id)
        val stream = DataOutputStream(java.nio.file.Files.newOutputStream(target.toPath(),
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE))
        try {
            stream.write((if (channels == 1) "ORPCM1" else "ORPCM2").toByteArray())
            if (channels == 2) stream.writeInt(channels)
            stream.flush()
        } catch (error: Exception) {
            runCatching { stream.close() }
            // CREATE_NEW succeeded but the header did not. No PCM has been
            // accepted, so only this newly created uncommitted file is removed.
            target.delete()
            throw error
        }
        this.channels = channels
        output = stream; recordingId = id; samples = 0; buffer.reset()
    }
    fun append(pcm: FloatArray) = appendChannels(ConversationPCM(listOf(pcm)))
    fun appendChannels(pcm: ConversationPCM) {
        check(output != null) { "원본 음성 저장 세션이 열려 있지 않습니다" }
        require(pcm.channels.size == channels && pcm.channels.all { it.size == pcm.frames })
        var first = 0
        val blockBytes = 32000 * channels
        while (first < pcm.frames) {
            val count = minOf((blockBytes - buffer.size()) / (2 * channels), pcm.frames - first)
            val bytes = ByteBuffer.allocate(count * 2 * channels).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in first until first + count) pcm.channels.forEach {
                bytes.putShort((it[frame] * 32768).toInt().coerceIn(-32768,32767).toShort())
            }
            buffer.write(bytes.array()); samples += count; first += count
            if (buffer.size() == blockBytes) flush()
        }
    }
    private fun flush() {
        if (buffer.size() == 0) return
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret) }
        val bytes = cipher.iv + cipher.doFinal(buffer.toByteArray())
        output!!.writeInt(bytes.size); output!!.write(bytes); output!!.flush(); buffer.reset()
    }
    fun finish(): Long {
        val stream = checkNotNull(output) { "원본 음성 저장 세션이 열려 있지 않습니다" }
        val count = samples
        try {
            stream.use { flush(); it.writeInt(0); it.flush() }
            return count
        } finally {
            clearWriter()
        }
    }
    /** Read-only integrity check before an offline import commits its record.
     * Verify the authenticated blocks, exact frame count and terminal EOF.
     * No recovery/truncation or new key creation is allowed here. */
    fun verifyCompleted(id: String, expectedFrames: Long, expectedChannels: Int, running: () -> Boolean) {
        check(id != recordingId)
        require(expectedFrames > 0 && expectedChannels in 1..2)
        DataInputStream(file(id).inputStream().buffered()).use { input ->
            check(header(input) == expectedChannels) { "저장 음원 채널 불일치" }
            val frameBytes = 2 * expectedChannels
            var remaining = expectedFrames
            while (true) {
                check(running()) { "음원 검증 중지" }
                val length = input.readInt()
                if (length == 0) {
                    check(remaining == 0L && input.read() == -1) { "저장 음원 길이 또는 종료 표식 불일치" }
                    break
                }
                check(length in 28..128000) { "저장 음원 블록 길이 오류" }
                val encrypted = ByteArray(length)
                input.readFully(encrypted)
                val decoded = decrypt(encrypted)
                try {
                    check(decoded.isNotEmpty() && decoded.size % frameBytes == 0) { "저장 음원 프레임 형식 오류" }
                    val frames = decoded.size / frameBytes
                    check(frames.toLong() <= remaining) { "저장 음원 길이 초과" }
                    remaining -= frames
                } finally { decoded.fill(0) }
            }
        }
    }

    /** A failed write may have persisted only a prefix. Never retry that
     * block or append a normal terminator. Leave the file for recovery. */
    fun abandonWrite() {
        val stream = output
        clearWriter()
        stream?.close()
    }
    private fun clearWriter() {
        output = null; recordingId = null; samples = 0; buffer.reset()
    }
    private fun header(input: DataInput): Int {
        val magic = ByteArray(6); input.readFully(magic)
        return when (magic.toString(Charsets.US_ASCII)) {
            "ORPCM1" -> 1
            "ORPCM2" -> input.readInt().also { require(it in 1..2) }
            else -> error("지원하지 않는 로컬 녹음 형식")
        }
    }
    /** Whether the encrypted original for this record is still on disk. */
    fun hasAudio(id: String): Boolean = file(id).exists()
    fun channelCount(id: String): Int = DataInputStream(file(id).inputStream().buffered()).use(::header)
    private fun decrypt(bytes: ByteArray, key: SecretKey = readSecret): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0,12))) }
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size))
    }
    fun recover(id: String): Long {
        val target = file(id); if (!target.exists()) return 0
        // Recovery must never create a replacement key for an existing ciphertext.
        val recoveryKey by lazy { checkNotNull(existingKey()) { "기존 녹음 암호화 키를 확인할 수 없습니다" } }
        RandomAccessFile(target, "rw").use { input ->
            val count = header(input)
            var total = 0L; var boundary = input.filePointer
            while (input.length() - input.filePointer >= 4) {
                val length = input.readInt()
                if (length == 0) {
                    require(input.filePointer == input.length()) { "녹음 종료 표식 이후 데이터 존재 · 원본 보존" }
                    return total
                }
                // Only an incomplete final write is recoverable by trimming its tail.
                // A complete but unauthenticated block or an invalid frame header is
                // ambiguous corruption/key mismatch. Preserve the entire file on error.
                require(length in 28..128000) { "녹음 블록 길이 오류 · 원본 보존" }
                if (input.length() - input.filePointer < length) break
                val bytes = ByteArray(length); input.readFully(bytes)
                val decoded = decrypt(bytes, recoveryKey)
                require(decoded.isNotEmpty() && decoded.size % (2 * count) == 0) { "녹음 프레임 형식 오류 · 원본 보존" }
                total += decoded.size / (2 * count); boundary = input.filePointer
            }
            input.setLength(boundary); input.seek(boundary); input.writeInt(0)
            return total
        }
    }
    // The enclosing reader does not yet own the file if header parsing fails.
    private fun <T> readHeaderOrClose(input: T): Int where T : DataInput, T : Closeable =
        try {
            header(input)
        } catch (error: Throwable) {
            try { input.close() } catch (closeError: Throwable) {
                if (closeError !== error) error.addSuppressed(closeError)
            }
            throw error
        }

    fun open(id: String): InputStream {
        check(id != recordingId) { "먼저 녹음을 중지하세요" }
        val input = DataInputStream(file(id).inputStream().buffered())
        readHeaderOrClose(input)
        return object : InputStream() {
            private var current = ByteArrayInputStream(byteArrayOf())
            private var ended = false
            private fun advance(): Boolean {
                if (ended) return false
                if (current.available() > 0) return true
                val length = input.readInt(); if (length == 0) { ended = true; return false }
                require(length in 28..128000)
                val bytes = input.readNBytes(length); check(bytes.size == length) { "오디오가 완전히 저장되지 않음" }
                current = ByteArrayInputStream(decrypt(bytes)); return true
            }
            override fun read(): Int = if (advance()) current.read() else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = if (length == 0) 0 else if (advance()) current.read(bytes, offset, length) else -1
            override fun close() = input.close()
        }
    }
    /** Decrypts complete blocks independently of the live writer. */
    inner class GrowingReader(id: String, offsetFrames: Long) : Closeable {
        private val input = RandomAccessFile(file(id), "r")
        val channelCount = readHeaderOrClose(input)
        private var skip = offsetFrames * 2 * channelCount
        private var current = ByteArray(0)
        private var offset = 0
        var finished = false; private set
        fun nextBlock(maxFrames: Int = 1600): ConversationPCM? {
            while (offset >= current.size) {
                val boundary = input.filePointer
                if (input.length() - boundary < 4) return null
                val length = input.readInt()
                if (length == 0) {
                    check(skip == 0L && input.filePointer == input.length()) { "녹음 시작 위치 또는 종료 표식 불일치" }
                    finished = true; input.seek(boundary); return null
                }
                require(length in 28..128000)
                if (input.length() - input.filePointer < length) { input.seek(boundary); return null }
                val bytes = ByteArray(length); input.readFully(bytes)
                current = decrypt(bytes)
                check(current.isNotEmpty() && current.size % (2 * channelCount) == 0) { "녹음 프레임 형식 오류" }
                offset = minOf(skip, current.size.toLong()).toInt(); skip -= offset
            }
            val count = minOf(maxFrames * 2 * channelCount, current.size - offset)
            val block = ConversationPCM.decode(current.copyOfRange(offset, offset + count), channelCount)
            offset += count; return block
        }
        fun next(maxSamples: Int = 1600): FloatArray? = nextBlock(maxSamples)?.channels?.first()
        override fun close() = input.close()
    }
    fun growing(id: String, offsetSamples: Long) = GrowingReader(id, offsetSamples)
    @JvmOverloads fun readSamples(id: String, beginMS: Long, endMS: Long, sourceChannel: Int = 1): FloatArray = open(id).use { input ->
        val count = channelCount(id); require(sourceChannel in 1..count)
        // An interrupted recording can end before the requested transcript segment.
        // Seek under the same stream ownership as the read so that failure closes it too.
        var remaining = beginMS * 32 * count
        val skip = ByteArray(32768)
        while (remaining > 0) {
            val skipped = input.read(skip, 0, minOf(remaining, skip.size.toLong()).toInt())
            check(skipped > 0) { "오디오 오프셋이 저장된 범위를 벗어남" }
            remaining -= skipped
        }
        val bytes = input.readNBytes(((endMS - beginMS) * 32 * count).toInt())
        ConversationPCM.decode(bytes, count).channels[sourceChannel - 1]
    }
    fun exportWav(id: String, samples: Long, destination: OutputStream) {
        val count = channelCount(id)
        val bytesPerFrame = 2 * count
        require(samples in 0..((Int.MAX_VALUE - 45L) / bytesPerFrame)) { "WAV 오디오 길이 범위 오류" }
        val size = samples * bytesPerFrame
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(size.toInt() + 36).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(count.toShort())
            .putInt(16000).putInt(32000 * count).putShort((2 * count).toShort()).putShort(16).put("data".toByteArray()).putInt(size.toInt()).array()
        open(id).use { input ->
            destination.write(header)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var remaining = size
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                check(read > 0) { "오디오 길이가 기록과 일치하지 않음" }
                destination.write(buffer, 0, read)
                remaining -= read
            }
            // Check for a mismatched tail without writing outside the RIFF data size.
            check(input.read() == -1) { "오디오 길이가 기록과 일치하지 않음" }
        }
    }
    /** Import only the canonical 16 kHz PCM WAV exported by the older companion.
     * The destination has a new random ID; plaintext is streamed into encrypted blocks.
     */
    fun importWav(id: String, input: InputStream, frames: Long, count: Int, cancelled: () -> Boolean) {
        require(count in 1..2 && frames in 1..((Int.MAX_VALUE - 44L) / (2 * count)))
        val size = frames * 2 * count
        val expected = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(size.toInt() + 36).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(count.toShort()).putInt(16000).putInt(32000 * count)
            .putShort((2 * count).toShort()).putShort(16).put("data".toByteArray()).putInt(size.toInt()).array()
        require(input.readNBytes(44).contentEquals(expected)) { "원본 WAV 헤더와 기록 정보가 다릅니다" }
        val target = file(id)
        check(folder.usableSpace > size + size / 100 + 4_194_304L && target.createNewFile()) { "저장공간 또는 오디오 ID 확인 필요" }
        try {
            DataOutputStream(target.outputStream().buffered()).use { out ->
                out.write((if (count == 1) "ORPCM1" else "ORPCM2").toByteArray())
                if (count == 2) out.writeInt(count)
                var remaining = size
                while (remaining > 0) {
                    check(!cancelled()) { "이전 중지" }
                    val n = minOf(remaining, (32000 * count).toLong()).toInt()
                    val block = input.readNBytes(n)
                    check(block.size == n) { "원본 WAV가 완전하지 않습니다" }
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret) }
                    val encrypted = cipher.iv + cipher.doFinal(block)
                    out.writeInt(encrypted.size); out.write(encrypted)
                    remaining -= n
                }
                check(input.read() == -1 && !cancelled()) { "원본 WAV 길이가 일치하지 않거나 이전이 중지되었습니다" }
                out.writeInt(0)
            }
        } catch (error: Exception) { target.delete(); throw error }
    }
    fun discardUncommittedImport(id: String): Boolean = file(id).let { !it.exists() || it.delete() }
    private fun existingKey(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("openrayneo.meeting-audio", null) as? SecretKey
    private fun key(): SecretKey = synchronized(keyLock) {
        val alias = "openrayneo.meeting-audio"
        existingKey()?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
}
