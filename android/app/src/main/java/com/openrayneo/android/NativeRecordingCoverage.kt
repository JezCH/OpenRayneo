// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.BitSet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Exact byte coverage with an encrypted, bounded page cache. One worker owns
 * all accesses. The per-transfer key is deliberately not persisted; this is
 * temporary staging, not a cross-process recovery archive. */
internal class NativeRecordingCoverage(val size: Int, directory: File) : Closeable {
    companion object {
        private const val PAGE = 65_536
        private const val CACHE_PAGES = 4
        private const val IV = 12
        private const val SLOT = PAGE + IV + 16
    }
    init { require(size > 0) }
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val covered = BitSet(size)
    private val stored = BitSet()
    private class Page(val bytes: ByteArray, var dirty: Boolean = false)
    private val cache = LinkedHashMap<Int, Page>(CACHE_PAGES + 1, 0.75f, true)
    private val file = File.createTempFile("native-recording-", ".enc", directory)
    private val disk = try { RandomAccessFile(file, "rw") } catch (error: Exception) {
        file.delete(); throw error
    }
    var count = 0; private set
    val complete get() = count == size

    private fun cipher(mode: Int, page: Int, iv: ByteArray? = null): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(ByteBuffer.allocate(8).putInt(size).putInt(page).array())
        }

    private fun persist(index: Int, page: Page) {
        if (!page.dirty) return
        val encryption = cipher(Cipher.ENCRYPT_MODE, index)
        check(encryption.iv.size == IV)
        val encrypted = encryption.doFinal(page.bytes)
        check(encrypted.size == PAGE + 16)
        disk.seek(index.toLong() * SLOT)
        disk.write(encryption.iv); disk.write(encrypted)
        stored.set(index); page.dirty = false
    }

    private fun page(index: Int): Page {
        cache[index]?.let { return it }
        if (cache.size == CACHE_PAGES) {
            val oldest = cache.entries.iterator()
            val entry = oldest.next()
            persist(entry.key, entry.value)
            entry.value.bytes.fill(0)
            oldest.remove()
        }
        val bytes = if (stored[index]) {
            disk.seek(index.toLong() * SLOT)
            val iv = ByteArray(IV); disk.readFully(iv)
            val encrypted = ByteArray(PAGE + 16); disk.readFully(encrypted)
            cipher(Cipher.DECRYPT_MODE, index, iv).doFinal(encrypted).also { check(it.size == PAGE) }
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

    fun flush() {
        cache.forEach { (index, page) -> persist(index, page) }
        disk.fd.sync()
    }

    override fun close() {
        cache.values.forEach { it.bytes.fill(0) }
        cache.clear()
        try { disk.close() } finally { check(!file.exists() || file.delete()) { "임시 암호화 파일 정리 실패" } }
    }
}
