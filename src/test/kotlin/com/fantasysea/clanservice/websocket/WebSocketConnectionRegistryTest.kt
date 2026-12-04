package com.fantasysea.clanservice.websocket

import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.argThat
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.CloseStatus
import tools.jackson.databind.json.JsonMapper

class WebSocketConnectionRegistryTest {
    @Test
    fun `new connection replaces old and stale close cannot remove new connection`() {
        val registry = WebSocketConnectionRegistry(JsonMapper.builder().build())
        val old = session("old")
        val replacement = session("replacement")

        registry.register("dev_1", old)
        registry.register("dev_1", replacement)

        verify(old).close(argThat<CloseStatus> { it.getCode() == WebSocketConnectionRegistry.REPLACED_CLOSE_CODE })
        assertNull(registry.remove(old))
        assertTrue(registry.isReachable("dev_1"))
    }

    @Test
    fun `reachability distinguishes missing and closed connections`() {
        val registry = WebSocketConnectionRegistry(JsonMapper.builder().build())

        assertEquals(WsReachability.NOT_REGISTERED, registry.reachability("missing"))

        val closed = session("closed")
        registry.register("dev_closed", closed)
        `when`(closed.isOpen).thenReturn(false)

        assertEquals(WsReachability.SESSION_CLOSED, registry.reachability("dev_closed"))
        assertFalse(registry.isReachable("dev_closed"))
    }

    @Test
    fun `reachability reports stale connection when last inbound frame is too old`() {
        val registry = WebSocketConnectionRegistry(JsonMapper.builder().build())
        registry.register("dev_stale", session("stale"))

        val byDeviceField = WebSocketConnectionRegistry::class.java.getDeclaredField("byDevice")
        byDeviceField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val byDevice = byDeviceField.get(registry) as ConcurrentHashMap<String, Any>
        val connection = byDevice.getValue("dev_stale")
        val lastActivityField = connection.javaClass.getDeclaredField("lastActivityMillis")
        lastActivityField.isAccessible = true
        lastActivityField.set(
            connection,
            System.currentTimeMillis() - WebSocketConnectionRegistry.LIVENESS_TIMEOUT_MS - 1,
        )

        assertEquals(WsReachability.STALE, registry.reachability("dev_stale"))
        assertFalse(registry.isReachable("dev_stale"))
    }

    private fun session(id: String): WebSocketSession = mock(WebSocketSession::class.java).also {
        `when`(it.id).thenReturn(id)
        `when`(it.isOpen).thenReturn(true)
    }
}
