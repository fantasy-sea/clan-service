package com.fantasysea.clanservice.session.service

import com.fantasysea.clanservice.binding.repository.DeviceBindingRepository
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.persistence.DeviceLockService
import com.fantasysea.clanservice.common.transaction.AfterCommitExecutor
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.pairing.service.DeliveryCompensator
import com.fantasysea.clanservice.session.entity.RemoteSession
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.repository.RemoteSessionRepository
import com.fantasysea.clanservice.signaling.service.SignalCache
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class SessionServiceTest {
    private lateinit var sessions: RemoteSessionRepository
    private lateinit var locks: DeviceLockService
    private lateinit var gateway: WsEventGateway
    private lateinit var signalCache: SignalCache
    private lateinit var service: SessionService

    @BeforeEach
    fun setUp() {
        sessions = mock(RemoteSessionRepository::class.java)
        locks = mock(DeviceLockService::class.java)
        gateway = mock(WsEventGateway::class.java)
        signalCache = SignalCache(Clock.fixed(NOW, ZoneOffset.UTC))
        service = SessionService(
            sessions,
            mock(DeviceBindingRepository::class.java),
            locks,
            mock(UlidGenerator::class.java),
            gateway,
            AfterCommitExecutor(),
            mock(DeliveryCompensator::class.java),
            Clock.fixed(NOW, ZoneOffset.UTC),
            mock(ApplicationEventPublisher::class.java),
            signalCache,
        )
    }

    @Test
    fun `third party cannot query a session`() {
        val session = requesting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))

        val error = assertThrows(BusinessException::class.java) { service.get("dev_intruder", session.id) }

        assertEquals(ErrorCode.SESSION_NOT_ALLOWED, error.errorCode)
    }

    @Test
    fun `only controlled device can reject and result has full response shape`() {
        val session = requesting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)

        val denied = assertThrows(BusinessException::class.java) { service.reject("dev_controller", session.id) }
        assertEquals(ErrorCode.SESSION_NOT_ALLOWED, denied.errorCode)

        val response = service.reject("dev_controlled", session.id)
        assertEquals("REJECTED", response.status)
        assertNotNull(response.rejectedAt)
        verify(locks, org.mockito.Mockito.times(2)).lockPair("dev_controller", "dev_controlled")
    }

    @Test
    fun `reject after request deadline transitions to failed and reports expiry`() {
        val session = RemoteSession(
            id = "session_expired",
            controllerDeviceId = "dev_controller",
            controlledDeviceId = "dev_controlled",
            status = RemoteSessionStatus.REQUESTING,
            expiresAt = NOW,
            createdAt = NOW.minusSeconds(60),
        )
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)

        val error = assertThrows(BusinessException::class.java) { service.reject("dev_controlled", session.id) }

        assertEquals(ErrorCode.SESSION_REQUEST_EXPIRED, error.errorCode)
        assertEquals(RemoteSessionStatus.FAILED, session.status)
        assertEquals("REQUEST_EXPIRED", session.failureReason)
    }

    @Test
    fun `connect moves connecting session to connected and notifies both parties`() {
        val session = connecting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)
        `when`(gateway.isReachable("dev_controller")).thenReturn(true)
        `when`(gateway.isReachable("dev_controlled")).thenReturn(true)

        val response = service.connect("dev_controlled", session.id)

        assertEquals("CONNECTED", response.status)
        assertEquals(NOW, response.connectedAt)
        assertEquals(RemoteSessionStatus.CONNECTED, session.status)
        assertEventSent("dev_controller", "SESSION_CONNECTED", session.id)
        assertEventSent("dev_controlled", "SESSION_CONNECTED", session.id)
    }

    @Test
    fun `connect when already connected re-sends only to the requesting device`() {
        val session = connected()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)

        val response = service.connect("dev_controller", session.id)

        assertEquals("CONNECTED", response.status)
        assertEquals(NOW, response.connectedAt)
        val event = sentTo("dev_controller").single()
        assertEquals("SESSION_CONNECTED", event.type)
        assertEquals(session.id, event.sessionId)
        assertNotNull(event.requestId)
        verify(gateway, never()).send(eq("dev_controlled"), any(WsOutboundMessage::class.java))
        // 单播补发也进缓存，供请求方 ACK 后清理；对端不应有副本。
        assertEquals(1, signalCache.drainForDevice("dev_controller").size)
        assertTrue(signalCache.drainForDevice("dev_controlled").isEmpty())
    }

    @Test
    fun `reliable establishment events use per target request ids`() {
        val session = requesting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)
        `when`(gateway.isReachable(anyString())).thenReturn(true)

        service.accept("dev_controlled", session.id)

        val controllerAccepted = sentTo("dev_controller").first { it.type == "CONTROL_RESULT" }
        val controlledAccepted = sentTo("dev_controlled").first { it.type == "CONTROL_RESULT" }
        assertNotEquals(controllerAccepted.requestId, controlledAccepted.requestId)
        assertTrue(controllerAccepted.requestId!!.endsWith("dev_controller"))
        assertTrue(controlledAccepted.requestId!!.endsWith("dev_controlled"))
        assertTrue(controllerAccepted.requestId!!.length <= 128)
        // SESSION_STARTED 是降级语义事件，刻意不进重放缓存。
        assertNull(sentTo("dev_controller").first { it.type == "SESSION_STARTED" }.requestId)

        signalCache.ack(controllerAccepted.requestId!!)
        // 一端 ACK 不得删掉另一端的缓存。
        assertEquals(1, signalCache.drainForDevice("dev_controlled").size)
        assertTrue(signalCache.drainForDevice("dev_controller").isEmpty())
    }

    @Test
    fun `third party cannot connect a session`() {
        val session = connecting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)

        val error = assertThrows(BusinessException::class.java) { service.connect("dev_intruder", session.id) }

        assertEquals(ErrorCode.SESSION_NOT_ALLOWED, error.errorCode)
        verifyNoInteractions(gateway)
    }

    @Test
    fun `connect in requesting state is rejected`() {
        val session = requesting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)

        val error = assertThrows(BusinessException::class.java) { service.connect("dev_controller", session.id) }

        assertEquals(ErrorCode.SESSION_INVALID_STATE, error.errorCode)
    }

    @Test
    fun `connect after deadline fails the session and reports timeout`() {
        val session = connecting(connectExpiresAt = NOW)
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)

        val error = assertThrows(BusinessException::class.java) { service.connect("dev_controller", session.id) }

        assertEquals(ErrorCode.SESSION_CONNECT_TIMEOUT, error.errorCode)
        assertEquals(RemoteSessionStatus.FAILED, session.status)
        assertEquals("CONNECT_TIMEOUT", session.failureReason)
        assertEventSent("dev_controller", "SESSION_FAILED", session.id)
        assertEventSent("dev_controlled", "SESSION_FAILED", session.id)
    }

    @Test
    fun `connect with offline peer fails the session`() {
        val session = connecting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))
        `when`(sessions.findByIdForUpdate(session.id)).thenReturn(session)
        `when`(gateway.isReachable("dev_controller")).thenReturn(true)
        `when`(gateway.isReachable("dev_controlled")).thenReturn(false)

        val error = assertThrows(BusinessException::class.java) { service.connect("dev_controller", session.id) }

        assertEquals(ErrorCode.DEVICE_OFFLINE, error.errorCode)
        assertEquals(RemoteSessionStatus.FAILED, session.status)
        assertEquals("DEVICE_OFFLINE", session.failureReason)
    }

    @Test
    fun `requireRelay rejects unknown, third party and wrong status`() {
        val session = connecting()
        `when`(sessions.findById(session.id)).thenReturn(Optional.of(session))

        val missing = assertThrows(BusinessException::class.java) {
            service.requireRelay("dev_controller", "missing", setOf(RemoteSessionStatus.CONNECTED))
        }
        assertEquals(ErrorCode.SESSION_NOT_FOUND, missing.errorCode)

        val intruder = assertThrows(BusinessException::class.java) {
            service.requireRelay("dev_intruder", session.id, setOf(RemoteSessionStatus.CONNECTED))
        }
        assertEquals(ErrorCode.SESSION_NOT_ALLOWED, intruder.errorCode)

        val wrongState = assertThrows(BusinessException::class.java) {
            service.requireRelay("dev_controller", session.id, setOf(RemoteSessionStatus.CONNECTED))
        }
        assertEquals(ErrorCode.SESSION_INVALID_STATE, wrongState.errorCode)
    }

    private fun sentTo(deviceId: String): List<WsOutboundMessage> {
        val captor = ArgumentCaptor.forClass(WsOutboundMessage::class.java)
        verify(gateway, atLeastOnce()).send(eq(deviceId) ?: deviceId, captor.capture())
        return captor.allValues
    }

    private fun assertEventSent(deviceId: String, type: String, sessionId: String) {
        val event = sentTo(deviceId).first { it.type == type }
        assertEquals(sessionId, event.sessionId)
    }

    private fun requesting() = RemoteSession(
        id = "session_01",
        controllerDeviceId = "dev_controller",
        controlledDeviceId = "dev_controlled",
        status = RemoteSessionStatus.REQUESTING,
        expiresAt = NOW.plusSeconds(60),
        createdAt = NOW,
    )

    private fun connecting(connectExpiresAt: Instant = NOW.plusSeconds(120)) = RemoteSession(
        id = "session_connecting",
        controllerDeviceId = "dev_controller",
        controlledDeviceId = "dev_controlled",
        status = RemoteSessionStatus.CONNECTING,
        expiresAt = NOW.plusSeconds(60),
        acceptedAt = NOW.minusSeconds(1),
        connectExpiresAt = connectExpiresAt,
        createdAt = NOW.minusSeconds(2),
    )

    private fun connected() = connecting().apply {
        status = RemoteSessionStatus.CONNECTED
        connectedAt = NOW
    }

    companion object { val NOW: Instant = Instant.parse("2026-01-01T00:00:00Z") }
}
