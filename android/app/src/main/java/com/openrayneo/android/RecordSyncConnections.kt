// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Bound accepted sockets independently of the kernel backlog and the listener lifetime. */
internal class RecordSyncConnections(
    workers: Int = 3,
    private val requestMillis: Long = 30_000,
    private val idleResponseMillis: Long = 60_000,
    private val checkMillis: Long = 1_000
) {
    private val lock = Any()
    private val pool = ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
        SynchronousQueue<Runnable>())
    private val watchdog = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var owner: ServerSocket? = null
    private val active = mutableSetOf<Lease>()

    internal class Lease(val socket: Socket, private val current: () -> Boolean,
                         private val requestMillis: Long, private val idleResponseMillis: Long,
                         private val authorized: () -> Boolean = { true }) {
        private val started = System.nanoTime()
        @Volatile private var lastWrite = started
        @Volatile private var received = false

        // The watchdog may close a socket before an admitted transfer reports failure.
        // Listener ownership is independent of socket liveness; never use it for admission.
        fun listenerCurrent(): Boolean = current()
        fun isCurrent(): Boolean = !socket.isClosed && listenerCurrent() && authorized()

        fun requestRead() {
            check(isCurrent()) { "동기화 연결이 변경됨" }
            lastWrite = System.nanoTime()
            received = true
        }

        fun expired(): Boolean {
            val now = System.nanoTime()
            return if (received) TimeUnit.NANOSECONDS.toMillis(now - lastWrite) >= idleResponseMillis
                else TimeUnit.NANOSECONDS.toMillis(now - started) >= requestMillis
        }

        // Java Socket SO_TIMEOUT only limits reads. Close a stuck response from
        // the watchdog, but let long WAV transfers continue while bytes progress.
        fun output(): OutputStream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun write(b: Int) { check(isCurrent()); out.write(b); lastWrite = System.nanoTime() }
            override fun write(b: ByteArray, off: Int, len: Int) {
                check(isCurrent()); out.write(b, off, len); lastWrite = System.nanoTime()
            }
            override fun flush() { check(isCurrent()); out.flush(); lastWrite = System.nanoTime() }
        }
    }

    fun start(server: ServerSocket, handle: (Lease) -> Unit,
              authorized: () -> Boolean = { true }, failed: (Exception) -> Unit) {
        synchronized(lock) {
            check(owner == null && !pool.isShutdown)
            owner = server
        }
        // A dedicated acceptor never occupies one of the three request workers.
        Thread({
            try {
                while (!server.isClosed) {
                    val client = server.accept()
                    synchronized(lock) {
                        if (owner !== server || server.isClosed || !authorized()) {
                            closeSocket(client)
                        } else {
                            val lease = Lease(client, { synchronized(lock) { owner === server } },
                                requestMillis, idleResponseMillis, authorized)
                            active.add(lease)
                            try {
                                // No application-side waiting queue: excess sockets
                                // are closed immediately, before parsing or authentication.
                                pool.execute {
                                    var timeout: java.util.concurrent.ScheduledFuture<*>? = null
                                    try {
                                        timeout = watchdog.scheduleWithFixedDelay({
                                            if (!lease.isCurrent() || lease.expired()) closeSocket(client)
                                        }, checkMillis, checkMillis, TimeUnit.MILLISECONDS)
                                        if (lease.isCurrent()) handle(lease)
                                    } catch (_: RejectedExecutionException) {
                                        // Service shutdown can race the first watchdog scheduling.
                                    } finally {
                                        timeout?.cancel(false)
                                        closeSocket(client)
                                        synchronized(lock) { active.remove(lease) }
                                    }
                                }
                            } catch (_: RejectedExecutionException) {
                                active.remove(lease)
                                closeSocket(client)
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                if (!server.isClosed) failed(error)
            }
        }, "record-sync-accept").apply { isDaemon = true; start() }
    }

    fun stop() = synchronized(lock) {
        owner?.let { runCatching { it.close() } }
        owner = null
        active.forEach { closeSocket(it.socket) }
    }

    fun close() {
        stop()
        pool.shutdownNow()
        watchdog.shutdownNow()
    }

    private fun closeSocket(socket: Socket) { runCatching { socket.close() } }
}
