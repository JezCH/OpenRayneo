// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A08 follow-up: the sync listener is rebound on the same port whenever the exposure changes, and a
 * connection accepted by the previous listener can still be shutting down at that moment. Android
 * leaves the address-reuse default of [ServerSocket] undefined, so [RecordSyncListener] sets it on
 * an unbound socket before binding; these tests hold that contract on the JVM.
 */
class RecordSyncListenerTest {
    @Test fun theListenerIsOpenedWithAddressReuseSetBeforeBinding() {
        RecordSyncListener.open("127.0.0.1", 0).use { server ->
            assertTrue(server.isBound)
            assertTrue("재바인딩을 위해 주소 재사용은 bind 전에 켜져 있어야 한다", server.reuseAddress)
        }
    }

    @Test fun theWildcardListenerIsReboundOnThePortItJustReleased() {
        val port = RecordSyncListener.open("0.0.0.0", 0).use { it.localPort }
        RecordSyncListener.open("0.0.0.0", port).use { server ->
            assertEquals(port, server.localPort)
            assertTrue(server.reuseAddress)
        }
    }

    @Test fun thePortIsReboundWhileAClientConnectionFromTheOldListenerIsStillClosing() {
        val port = RecordSyncListener.open("127.0.0.1", 0).use { server ->
            val client = Socket()
            client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
            val accepted = server.accept()
            // The server side closes first, which leaves the connection in TIME_WAIT on this port.
            accepted.close()
            client.close()
            server.localPort
        }
        RecordSyncListener.open("127.0.0.1", port).use { rebound ->
            assertEquals(port, rebound.localPort)
        }
    }

    @Test fun aListenerOnAPortThatIsStillHeldFailsInsteadOfReturningHalfOpen() {
        RecordSyncListener.open("127.0.0.1", 0).use { held ->
            val failure = runCatching { RecordSyncListener.open("127.0.0.1", held.localPort) }
            assertTrue("이미 사용 중인 포트는 예외로 끝나야 한다", failure.isFailure)
        }
    }
}
