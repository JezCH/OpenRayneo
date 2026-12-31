// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

class HudHomeLocalLinkTest {
    @Test fun explicitBearerAndReadOnlyRoute() {
        val reads = AtomicInteger()
        HudHomeLocalLink(0) { reads.incrementAndGet(); """{"schema":1,"header":"연결"}""" }.use { link ->
            fun request(method: String, path: String, token: String): String =
                Socket("127.0.0.1", link.boundPort).use { s ->
                    s.soTimeout = 3000
                    s.getOutputStream().write(("$method $path HTTP/1.1\r\nAuthorization: Bearer $token\r\n\r\n").toByteArray())
                    s.getInputStream().bufferedReader().readText()
                }
            assertTrue(request("GET","/v1/hud/home","wrong").startsWith("HTTP/1.1 401"))
            assertTrue(request("POST","/v1/hud/home",link.token).startsWith("HTTP/1.1 404"))
            assertTrue(request("GET","/v1/status",link.token).startsWith("HTTP/1.1 404"))
            assertEquals(0,reads.get())
            val response=request("GET","/v1/hud/home",link.token)
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.contains("\\uc5f0\\uacb0"))
            assertEquals(1,reads.get())
        }
    }
}
