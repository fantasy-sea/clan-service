package com.fantasysea.clanservice.signaling.service

import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SignalCacheTest {
    private class MutableClock(var instant: Instant = Instant.parse("2026-11-23T00:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = instant
    }

    private val clock = MutableClock()
    private val cache = SignalCache(clock)

    private fun message(requestId: String, sessionId: String = "session_1") = WsOutboundMessage(
        type = "WEBRTC_OFFER",
        requestId = requestId,
        sessionId = sessionId,
        timestamp = clock.millis(),
        payload = mapOf("sdp" to "v=0"),
    )

    @Test
    fun `drain replays and removes pending signals for the target device`() {
        cache.put("dev_controlled", message("sig-1"))
        cache.put("dev_controller", message("sig-2"))

        val drained = cache.drainForDevice("dev_controlled")

        assertEquals(listOf("sig-1"), drained.map { it.requestId })
        assertTrue(cache.drainForDevice("dev_controlled").isEmpty())
        assertEquals("sig-2", cache.drainForDevice("dev_controller").single().requestId)
    }

    @Test
    fun `ack removes only the acknowledged signal`() {
        cache.put("dev_controlled", message("sig-1"))
        cache.put("dev_controlled", message("sig-2"))

        cache.ack("sig-1")

        assertEquals(listOf("sig-2"), cache.drainForDevice("dev_controlled").map { it.requestId })
    }

    @Test
    fun `expired signals are not replayed`() {
        cache.put("dev_controlled", message("sig-1"))
        clock.instant = clock.instant.plusMillis(SignalCache.TTL_MS + 1)

        assertTrue(cache.drainForDevice("dev_controlled").isEmpty())
    }

    @Test
    fun `clear session removes all of its signals`() {
        cache.put("dev_controlled", message("sig-1", "session_1"))
        cache.put("dev_controlled", message("sig-2", "session_2"))

        cache.clearSession("session_1")

        assertEquals(listOf("sig-2"), cache.drainForDevice("dev_controlled").map { it.requestId })
    }

    @Test
    fun `signals without request id are ignored`() {
        cache.put("dev_controlled", message(""))
        assertTrue(cache.drainForDevice("dev_controlled").isEmpty())
    }

    @Test
    fun `clearing session signals keeps call terminal events`() {
        cache.put("dev_controller", message("sig-1"))
        cache.put(
            "dev_controller",
            message("call_ulid_1").copy(type = "CALL_REJECT"),
        )

        cache.clearSessionSignals("session_1")

        assertEquals("CALL_REJECT", cache.drainForDevice("dev_controller").single().type)
    }

    @Test
    fun `ack of one target request id keeps the other target copy`() {
        // 会话事件按目标设备生成独立 requestId；一端确认不能删掉另一端的重放副本。
        cache.put("dev_controller", message("session_evt_session_1_SESSION_CONNECTED_dev_controller"))
        cache.put("dev_controlled", message("session_evt_session_1_SESSION_CONNECTED_dev_controlled"))

        cache.ack("session_evt_session_1_SESSION_CONNECTED_dev_controller")

        assertTrue(cache.drainForDevice("dev_controller").isEmpty())
        assertEquals(
            "session_evt_session_1_SESSION_CONNECTED_dev_controlled",
            cache.drainForDevice("dev_controlled").single().requestId,
        )
    }

    @Test
    fun `call terminal event is replayed after the caller reconnects`() {
        // CALL_REJECT/CALL_CANCEL/CALL_TIMEOUT/CALL_END 走同一份重放缓存：
        // 拒绝瞬间主叫离线时，重连后仍会收到终态，而不是一直停在"正在呼叫"。
        val reject = message("call_ulid_1").copy(
            type = "CALL_REJECT",
            payload = mapOf("callId" to "call_ulid_1", "reason" to "REJECTED"),
        )
        cache.put("dev_controller", reject)

        val replayed = cache.drainForDevice("dev_controller").single()
        assertEquals("CALL_REJECT", replayed.type)
        assertEquals("call_ulid_1", replayed.requestId)
        assertEquals("REJECTED", (replayed.payload as Map<*, *>)["reason"])
    }
}
