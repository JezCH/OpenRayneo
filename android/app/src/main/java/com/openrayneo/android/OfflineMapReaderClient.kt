// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** No Mapsforge parser runs in the navigation process, including import
 * validation. A bound isolated service receives only a read-only descriptor,
 * not app permissions or private file paths. Never wait on the UI thread. */
internal object OfflineMapReaderClient {
    fun validate(context: Context, file: File): Boolean =
        call(context, file, 10_000L) { reader, fd, callback ->
            reader.validate(fd, callback)
        }?.contentEquals(byteArrayOf(1)) == true

    fun read(context: Context, file: File, key: OfflineBasemap.Window): ByteArray? =
        call(context, file, 8_000L) { reader, fd, callback ->
            reader.readWindow(fd, key.zoom, key.x0, key.y0, key.x1, key.y1, callback)
        }

    private fun call(context: Context, file: File, timeoutMs: Long,
                     request: (IOfflineMapReader, ParcelFileDescriptor, IOfflineMapResult) -> Unit): ByteArray? {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        val fd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
            .getOrNull() ?: return null
        return fd.use {
            val done = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            val result = AtomicReference<ByteArray?>()
            fun complete(bytes: ByteArray?) {
                if (!done.compareAndSet(false, true)) return
                result.set(bytes?.takeIf { it.size <= OfflineMapReaderWire.MAX_BYTES })
                latch.countDown()
            }
            val callback = object : IOfflineMapResult.Stub() {
                override fun completed(bytes: ByteArray) = complete(bytes)
            }
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (done.get()) return
                    try {
                        // Both methods are oneway, including the reply callback.
                        request(IOfflineMapReader.Stub.asInterface(binder), fd, callback)
                    } catch (_: Exception) { complete(null) }
                }
                override fun onServiceDisconnected(name: ComponentName) = complete(null)
                override fun onBindingDied(name: ComponentName) = complete(null)
                override fun onNullBinding(name: ComponentName) = complete(null)
            }
            val bound = runCatching {
                context.bindService(Intent(context, OfflineMapReaderService::class.java),
                    connection, Context.BIND_AUTO_CREATE or Context.BIND_NOT_FOREGROUND)
            }.getOrDefault(false)
            try {
                if (bound && latch.await(timeoutMs, TimeUnit.MILLISECONDS)) result.get() else null
            } finally {
                done.set(true)
                if (bound) runCatching { context.unbindService(connection) }
            }
        }
    }
}
