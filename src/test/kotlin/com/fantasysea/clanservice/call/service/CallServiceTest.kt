package com.fantasysea.clanservice.call.service

import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.ratelimit.InMemoryRateLimiter
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.device.entity.DevicePlatform
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.service.SessionRelay
import com.fantasysea.clanservice.session.service.SessionService
import com.fantasysea.clanservice.signaling.service.SignalCache
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.concurrent.ScheduledFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.scheduling.TaskScheduler
import tools.jackson.databind.json.JsonMapper

class CallServiceTest {
    private lateinit var sessions: SessionService
    private lateinit var devices: DeviceRepository
    private lateinit var gateway: RecordingGateway
    private lateinit var scheduler: TaskScheduler
    private lateinit var future: ScheduledFuture<*>
    private lateinit var signalCache: SignalCache
    private lateinit var service: CallService
    private val mapper = JsonMapper.builder().build()

    @BeforeEach
    fun setUp() {
        sessions = mock(SessionService::class.java)
        devices = mock(DeviceRepository::class.java)
        gateway = RecordingGateway()
        scheduler = mock(TaskScheduler::class.java)
        future = mock(ScheduledFuture::class.java)
        `when`(scheduler.schedule(any(Runnable::class.java), any(Instant::class.java))).thenAnswer { future }
        `when`(devices.findById("dev_controller")).thenReturn(
            Optional.of(Device("dev_controller", "控制手机", DevicePlatform.ANDROID, deviceTokenHash = "h1")),
        )
        `when`(devices.findById("dev_controlled")).thenReturn(
            Optional.of(Device("dev_controlled", "被控手机", DevicePlatform.ANDROID, deviceTokenHash = "h2")),
        )
        `when`(sessions.requireRelay("dev_controller", "session_1", CONNECTED_ONLY)).thenReturn(relay())
        `when`(sessions.requireRelay("dev_controlled", "session_1", CONNECTED_ONLY)).thenReturn(relay())

        signalCache = SignalCache(CLOCK)
        service = CallService(
            sessions = sessions,
            devices = devices,
            gateway = gateway,
            rateLimiter = InMemoryRateLimiter(CLOCK),
            scheduler = scheduler,
            ulidGenerator = UlidGenerator(),
            clock = CLOCK,
            signalCache = signalCache,
        )
    }

    @Test
    fun `reverse sequential rejected calls clear state and notify respective callers`() {
        // 1. 被控方发起，控制方拒绝
        service.request("dev_controlled", "session_1", payload("{}"))
        val firstCallId = gateway.sent.first { it.second.type == "CALL_RINGING" }.second.requestId!!
        assertTrue(service.isCallRinging("session_1"))

        service.reject("dev_controller", "session_1", firstCallId, payload("""{"callId":"$firstCallId"}"""))
        assertFalse(service.isCallRinging("session_1"))
        val firstReject = gateway.sent.last()
        assertEquals("dev_controlled", firstReject.first)
        assertEquals("CALL_REJECT", firstReject.second.type)
        assertEquals(firstCallId, firstReject.second.requestId)

        // 2. 控制方再次发起，被控方拒绝
        gateway.sent.clear()
        service.request("dev_controller", "session_1", payload("{}"))
        val secondCallId = gateway.sent.first { it.second.type == "CALL_RINGING" }.second.requestId!!
        assertTrue(service.isCallRinging("session_1"))

        service.reject("dev_controlled", "session_1", secondCallId, payload("""{"callId":"$secondCallId"}"""))
        assertFalse(service.isCallRinging("session_1"))
        val secondReject = gateway.sent.last()
        assertEquals("dev_controller", secondReject.first)
        assertEquals("CALL_REJECT", secondReject.second.type)
        assertEquals(secondCallId, secondReject.second.requestId)
    }

    @Test
    fun `request rolls back call state when delivery fails`() {
        gateway.failForDevice = "dev_controlled"

        val error = assertThrows(BusinessException::class.java) {
            service.request("dev_controller", "session_1", payload("{}"))
        }

        assertEquals(ErrorCode.DEVICE_OFFLINE, error.errorCode)
        assertFalse(service.isCallRinging("session_1"))
        verify(future).cancel(false)

        // 清理后同会话可立即重新发起，不会误报 CALL_BUSY
        gateway.failForDevice = null
        service.request("dev_controller", "session_1", payload("{}"))
        assertTrue(service.isCallRinging("session_1"))
    }

    private fun relay() = SessionRelay("session_1", "dev_controller", "dev_controlled", RemoteSessionStatus.CONNECTED)

    private fun payload(json: String) = mapper.readTree(json)

    private class RecordingGateway : WsEventGateway {
        val sent = mutableListOf<Pair<String, WsOutboundMessage>>()
        var failForDevice: String? = null

        override fun isReachable(deviceId: String): Boolean = true

        override fun send(deviceId: String, message: WsOutboundMessage): Boolean {
            if (failForDevice == deviceId) return false
            sent += deviceId to message
            return true
        }

        override fun closeDevice(deviceId: String) = Unit
    }

    companion object {
        val CLOCK: Clock = Clock.fixed(Instant.parse("2026-11-27T00:00:00Z"), ZoneOffset.UTC)
        val CONNECTED_ONLY = setOf(RemoteSessionStatus.CONNECTED)
    }
}
