// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * A08 follow-up: the sync listener is rebound on the same port every time the exposure changes
 * (loopback ↔ LAN, LAN window expiring, credential reset). A client connection accepted by the
 * previous listener can still be in TIME_WAIT at that moment, and Android leaves the default of
 * [ServerSocket.getReuseAddress] undefined, so a plain `ServerSocket(port, …)` may fail to bind the
 * port it just released. The flag is set on an unbound socket first, which is the only point where
 * it counts, and the socket is closed again if the bind fails so no half-open listener is left.
 */
internal object RecordSyncListener {
    fun open(host: String, port: Int, backlog: Int = 8): ServerSocket {
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName(host), port), backlog)
        } catch (error: Exception) {
            runCatching { server.close() }
            throw error
        }
        return server
    }
}
