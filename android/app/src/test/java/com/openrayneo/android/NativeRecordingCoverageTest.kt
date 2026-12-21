// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The recorder only calls a recording safe when exact bytes are covered, so the coverage ledger is
 * the one place where "received" can silently turn into "saved". These pin its promises: bytes are
 * credited once, a conflicting resend never half-applies, an interrupted checkpoint credits only
 * what its manifest names, and a tampered or foreign key never reopens as a trusted archive.
 */
class NativeRecordingCoverageTest {
    @get:Rule val temp = TemporaryFolder()

    // More than CACHE_PAGES (4) pages of 65,536 bytes, so eviction and reload are exercised.
    private val size = 400_000
    private val key: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private fun data(from: Int, length: Int) = ByteArray(length) { ((from + it) * 31 % 251).toByte() }
    private fun open(dir: java.io.File, k: SecretKey = key, length: Int = size) =
        NativeRecordingCoverage(length, dir, "device-rec-1", k)

    @Test fun countsFreshBytesOnceAndTracksContiguousPrefix() {
        open(temp.newFolder()).use { c ->
            assertTrue(c.add(0, data(0, 1000)))
            assertTrue(c.add(5000, data(5000, 1000)))
            assertEquals(2000, c.count)
            assertEquals(1000, c.contiguousBytes)
            assertFalse(c.add(0, data(0, 1000)))
            assertEquals(2000, c.count)
            assertTrue(c.add(500, data(500, 1000)))
            assertEquals(2500, c.count)
            assertEquals(1500, c.contiguousBytes)
            assertFalse(c.complete)
        }
    }

    @Test fun conflictingResendChangesNothing() {
        open(temp.newFolder()).use { c ->
            c.add(100, data(100, 100))
            val bad = data(50, 200).also { it[100] = (it[100] + 1).toByte() }
            try { c.add(50, bad); fail("conflict must be rejected") } catch (_: IllegalArgumentException) {}
            assertEquals(100, c.count)
            assertEquals(0, c.contiguousBytes)
            // The new bytes around the conflict were not credited, so the honest range still lands.
            assertTrue(c.add(50, data(50, 200)))
            assertEquals(200, c.count)
        }
    }

    @Test fun fullRecordingSurvivesPageEvictionAndReadsBackExactly() {
        open(temp.newFolder()).use { c ->
            val chunk = 50_000
            var at = size
            while (at > 0) {
                val start = maxOf(0, at - chunk)
                c.add(start, data(start, at - start))
                at = start
            }
            assertTrue(c.complete)
            val out = ByteArray(size)
            c.read(0, out)
            assertArrayEquals(data(0, size), out)
            val tail = ByteArray(70_000)
            c.read(size - tail.size, tail)
            assertArrayEquals(data(size - tail.size, tail.size), tail)
        }
    }

    @Test fun readRefusesUntilEveryByteIsPresent() {
        open(temp.newFolder()).use { c ->
            c.add(0, data(0, size - 1))
            try { c.read(0, ByteArray(10)); fail("incomplete read must be refused") }
            catch (_: IllegalStateException) {}
        }
    }

    @Test fun reopenCreditsOnlyTheCheckpointedManifest() {
        val dir = temp.newFolder()
        open(dir).use { c ->
            c.add(0, data(0, 70_000))
            c.flush()
            c.add(200_000, data(200_000, 10_000)) // never checkpointed
        }
        open(dir).use { c ->
            assertEquals(70_000, c.count)
            assertEquals(70_000, c.contiguousBytes)
            // Resending the uncredited range is a fresh write, not a conflict.
            assertTrue(c.add(200_000, data(200_000, 10_000)))
            assertEquals(80_000, c.count)
        }
    }

    @Test fun recoveredPagesKeepEarlierBytesWhenLaterBytesLandInSamePage() {
        val dir = temp.newFolder()
        open(dir).use { c -> c.add(0, data(0, 1000)); c.flush() }
        open(dir).use { c ->
            c.add(1000, data(1000, size - 1000))
            assertTrue(c.complete)
            val out = ByteArray(size)
            c.read(0, out)
            assertArrayEquals(data(0, size), out)
        }
    }

    @Test fun foreignKeyOrLengthNeverReopensAnExistingArchive() {
        val dir = temp.newFolder()
        open(dir).use { c -> c.add(0, data(0, 1000)); c.flush() }
        val other = SecretKeySpec(ByteArray(32) { 9 }, "AES")
        try { open(dir, other).close(); fail("wrong key must not open") } catch (_: Exception) {}
        try { open(dir, length = size + 8).close(); fail("different length must not open") } catch (_: Exception) {}
        // The failed attempts released the lock and left the data intact.
        open(dir).use { assertEquals(1000, it.count) }
    }

    @Test fun secondOpenerOfTheSameRecordingIsRefused() {
        val dir = temp.newFolder()
        open(dir).use {
            try { open(dir).close(); fail("same recording must be single-owner") } catch (_: Exception) {}
        }
    }

    @Test fun markersRoundTripUnderTheSameIdentity() {
        val dir = temp.newFolder()
        open(dir).use { c ->
            assertNull(c.loadMarkerPayload())
            c.saveMarkerPayload("[{\"a\":1}]".toByteArray())
        }
        open(dir).use { assertEquals("[{\"a\":1}]", String(it.loadMarkerPayload()!!)) }
    }

    @Test fun mergeCopiesOnlyCoveredRangesIntoTheReportedLength() {
        open(temp.newFolder()).use { live ->
            live.add(0, data(0, 70_000))
            live.add(120_000, data(120_000, 30_000))
            open(temp.newFolder(), length = 150_000).use { target ->
                live.mergeInto(target)
                assertEquals(100_000, target.count)
                assertEquals(70_000, target.contiguousBytes)
                target.add(70_000, data(70_000, 50_000))
                assertTrue(target.complete)
                val out = ByteArray(150_000)
                target.read(0, out)
                assertArrayEquals(data(0, 150_000), out)
            }
        }
    }

    @Test fun mergeRefusesALengthShorterThanReceivedRanges() {
        open(temp.newFolder()).use { live ->
            live.add(0, data(0, 1000))
            live.add(200_000, data(200_000, 1000))
            open(temp.newFolder(), length = 100_000).use { target ->
                try { live.mergeInto(target); fail("contradictory length must not truncate") }
                catch (_: IllegalStateException) {}
                assertEquals(0, target.count)
            }
        }
    }

    @Test fun discardRemovesOnlyCommittedStagingFiles() {
        val dir = temp.newFolder()
        open(dir).use { c ->
            c.add(0, data(0, 70_000))
            c.saveMarkerPayload("[]".toByteArray())
            c.flush()
            c.discardCommitted()
        }
        val left = dir.list()!!.toSet()
        assertEquals(setOf("transfer.lock"), left)
    }
}
