// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.BitSet
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Recoverable exact byte coverage. One worker and one filesystem lock own
 * a device/recording/length identity. Atomic page replacement never overwrites
 * a previously covered byte with different data. The encrypted checkpoint is
 * committed only after its pages; extra bytes from an interrupted checkpoint
 * are not credited on recovery. */
internal class NativeRecordingCoverage(
    val size: Int, private val directory: File, private val identity: String,
    private val key: SecretKey
) : Closeable {
    companion object {
        private const val PAGE = 65_536
        private const val CACHE_PAGES = 4
        private const val IV = 12
        private const val TAG = 16
        private const val MANIFEST = -1
        private const val MARKERS = -2
        private const val MAX_MARKER_BYTES = 512 * 1024
    }
    init {
        require(size > 0 && identity.matches(Regex("[A-Za-z0-9-]{1,100}")))
        check(directory.isDirectory || directory.mkdirs()) { "녹음 복구 디렉터리 준비 실패" }
    }
    private val lockFile = RandomAccessFile(File(directory, "transfer.lock"), "rw")
    private val lock = try {
        checkNotNull(lockFile.channel.tryLock()) { "같은 녹음의 저장 작업이 이미 열려 있습니다" }
    } catch (error: Exception) {
        lockFile.close(); throw error
    }
    private val manifest = File(directory, "coverage.enc")
    private var covered = BitSet(size)
    private val stored = BitSet()
    private class Page(val bytes: ByteArray, var dirty: Boolean = false)
    private val cache = LinkedHashMap<Int, Page>(CACHE_PAGES + 1, 0.75f, true)
    var count = 0; private set
    val complete get() = count == size
    private var checkpointCount = 0
    private var checkpointAt = System.nanoTime()
    private var closed = false

    init {
        try {
            if (manifest.exists()) {
                val max = (size.toLong() + 7) / 8
                covered = BitSet.valueOf(readEncrypted(manifest, MANIFEST, max.toInt()))
                check(covered.length() <= size) { "저장된 녹음 범위가 일치하지 않습니다" }
                count = covered.cardinality()
                checkpointCount = count
                var next = covered.nextSetBit(0)
                while (next >= 0) {
                    val index = next / PAGE
                    check(pageFile(index).isFile) { "복구할 녹음 페이지가 없습니다" }
                    stored.set(index)
                    next = covered.nextSetBit(minOf(size, (index + 1) * PAGE))
                }
            } else {
                // An absent manifest is not permission to silently replace a
                // previous archive with unknown coverage.
                check(directory.listFiles()?.none { it.name.endsWith(".enc") } == true) {
                    "기존 암호화 녹음의 복구 정보가 없습니다"
                }
                flush()
            }
        } catch (error: Exception) {
            try { lock.release() } finally { lockFile.close() }
            throw error
        }
    }

    private fun pageFile(index: Int) = File(directory, "page-$index.enc")

    private fun cipher(mode: Int, page: Int, iv: ByteArray? = null): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(identity.toByteArray(Charsets.UTF_8))
            updateAAD(ByteBuffer.allocate(8).putInt(size).putInt(page).array())
        }

    private fun readEncrypted(file: File, index: Int, maximum: Int): ByteArray {
        val length = file.length()
        check(length in (IV + TAG).toLong()..(maximum.toLong() + IV + TAG))
        val bytes = file.readBytes()
        check(bytes.size.toLong() == length)
        return cipher(Cipher.DECRYPT_MODE, index, bytes.copyOfRange(0, IV))
            .doFinal(bytes, IV, bytes.size - IV).also { check(it.size <= maximum) }
    }

    private fun writeEncrypted(file: File, index: Int, plain: ByteArray) {
        val encryption = cipher(Cipher.ENCRYPT_MODE, index)
        check(encryption.iv.size == IV)
        val encrypted = encryption.doFinal(plain)
        // Same-directory atomic replacement; if writing fails, the previous
        // authenticated file remains the authoritative version.
        val pending = File(directory, file.name + ".new")
        FileOutputStream(pending).use { stream ->
            stream.write(encryption.iv); stream.write(encrypted); stream.fd.sync()
        }
        Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
    }

    private fun persist(index: Int, page: Page) {
        if (!page.dirty) return
        writeEncrypted(pageFile(index), index, page.bytes)
        stored.set(index); page.dirty = false
    }

    private fun page(index: Int): Page {
        check(!closed)
        cache[index]?.let { return it }
        if (cache.size == CACHE_PAGES) {
            val oldest = cache.entries.iterator()
            val entry = oldest.next()
            persist(entry.key, entry.value)
            entry.value.bytes.fill(0)
            oldest.remove()
        }
        val bytes = if (stored[index]) {
            readEncrypted(pageFile(index), index, PAGE).also { check(it.size == PAGE) }
        } else ByteArray(PAGE)
        return Page(bytes).also { cache[index] = it }
    }

    fun add(offset: Int, incoming: ByteArray): Boolean {
        require(incoming.isNotEmpty() && offset >= 0 && offset <= size - incoming.size)
        val end = offset + incoming.size
        // Check every overlapping byte before writing any of the incoming range.
        var at = covered.nextSetBit(offset)
        while (at >= 0 && at < end) {
            val stop = minOf(covered.nextClearBit(at), end)
            while (at < stop) {
                val p = page(at / PAGE)
                val n = minOf(stop - at, PAGE - at % PAGE)
                for (i in 0 until n) require(p.bytes[at % PAGE + i] == incoming[at - offset + i]) { "중복 음성 데이터 충돌" }
                at += n
            }
            at = covered.nextSetBit(stop)
        }
        var fresh = 0
        at = covered.nextClearBit(offset)
        while (at < end) {
            val next = covered.nextSetBit(at)
            val stop = if (next < 0) end else minOf(next, end)
            fresh += stop - at
            var pos = at
            while (pos < stop) {
                val p = page(pos / PAGE)
                val n = minOf(stop - pos, PAGE - pos % PAGE)
                incoming.copyInto(p.bytes, pos % PAGE, pos - offset, pos - offset + n)
                p.dirty = true
                pos += n
            }
            at = covered.nextClearBit(stop)
        }
        covered.set(offset, end)
        count += fresh
        return fresh > 0
    }

    val contiguousBytes: Int get() = covered.nextClearBit(0).coerceAtMost(size)

    /** Marker metadata uses the same recording identity, lock and encryption. */
    fun loadMarkerPayload(): ByteArray? {
        check(!closed)
        val file = File(directory, "markers.enc")
        return if (file.exists()) readEncrypted(file, MARKERS, MAX_MARKER_BYTES) else null
    }

    fun saveMarkerPayload(payload: ByteArray) {
        check(!closed && payload.size <= MAX_MARKER_BYTES)
        writeEncrypted(File(directory, "markers.enc"), MARKERS, payload)
    }

    /** A live session has an upper bound, not a known final length. Copy
     * only authenticated covered ranges into a separately sized inventory
     * archive. A contradictory reported length is not silently truncated. */
    fun mergeInto(target: NativeRecordingCoverage) {
        check(!closed && covered.length() <= target.size) { "녹음 보고 길이보다 큰 수신 범위" }
        var at = covered.nextSetBit(0)
        while (at >= 0) {
            val end = covered.nextClearBit(at)
            while (at < end) {
                val source = page(at / PAGE)
                val n = minOf(end - at, PAGE - at % PAGE)
                target.add(at, source.bytes.copyOfRange(at % PAGE, at % PAGE + n))
                at += n
            }
            at = covered.nextSetBit(end)
        }
        target.flush()
    }

    /** No packet is exposed to the decoder until the full range is present. */
    fun read(offset: Int, destination: ByteArray) {
        check(complete)
        require(offset >= 0 && offset <= size - destination.size)
        var pos = offset
        while (pos < offset + destination.size) {
            val p = page(pos / PAGE)
            val n = minOf(offset + destination.size - pos, PAGE - pos % PAGE)
            p.bytes.copyInto(destination, pos - offset, pos % PAGE, pos % PAGE + n)
            pos += n
        }
    }

    fun checkpointIfDue() {
        if (count != checkpointCount && (count - checkpointCount >= 4 * 1024 * 1024 ||
                System.nanoTime() - checkpointAt >= 15_000_000_000L)) flush()
    }

    fun flush() {
        check(!closed)
        cache.forEach { (index, page) -> persist(index, page) }
        writeEncrypted(manifest, MANIFEST, covered.toByteArray())
        checkpointCount = count
        checkpointAt = System.nanoTime()
    }

    /** Only call after the encrypted archive record has been committed. Hold the
     * lock while removing the exact staging files; never unlink the lock file. */
    fun discardCommitted() {
        check(!closed)
        val files = checkNotNull(directory.listFiles())
        for (file in files) {
            if (file.name in setOf("coverage.enc", "coverage.enc.new", "markers.enc", "markers.enc.new") ||
                file.name.matches(Regex("page-[0-9]+\\.enc(\\.new)?"))) {
                check(file.delete() || !file.exists()) { "수신 데이터 정리 실패" }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        cache.values.forEach { it.bytes.fill(0) }
        cache.clear()
        try { lock.release() } finally { lockFile.close() }
    }
}
