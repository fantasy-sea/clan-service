package com.fantasysea.clanservice.session.service

import com.fantasysea.clanservice.binding.dto.DeviceSummary
import com.fantasysea.clanservice.binding.repository.DeviceBindingRepository
import com.fantasysea.clanservice.common.cleanup.SessionTerminatedEvent
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.persistence.DeviceLockService
import com.fantasysea.clanservice.common.transaction.AfterCommitExecutor
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.pairing.service.DeliveryCompensator
import com.fantasysea.clanservice.session.dto.SessionResponse
import com.fantasysea.clanservice.session.entity.RemoteSession
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.repository.RemoteSessionRepository
import com.fantasysea.clanservice.signaling.service.SignalCache
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/*
应用会话服务
 */
@Service
class SessionService(
    private val sessionRepository: RemoteSessionRepository,
    private val bindingRepository: DeviceBindingRepository,
    private val deviceLockService: DeviceLockService,
    private val ulidGenerator: UlidGenerator,
    private val gateway: WsEventGateway,
    private val afterCommit: AfterCommitExecutor,
    private val deliveryCompensator: DeliveryCompensator,
    private val clock: Clock,
    private val publisher: ApplicationEventPublisher,
    // 终态事件的短时重放缓存；默认值仅用于直接构造的单测。
    private val signalCache: SignalCache = SignalCache(clock),
) {
    companion object {
        val REQUEST_TTL: Duration = Duration.ofSeconds(60)
        val CONNECT_TTL: Duration = Duration.ofSeconds(120)

        /** 与 WsMessageRouter 的入站 requestId 上限保持一致，避免 ACK 被协议层拒绝。 */
        private const val MAX_EVENT_REQUEST_ID_LENGTH = 128
    }

    private val log = LoggerFactory.getLogger(SessionService::class.java)

    @Transactional(noRollbackFor = [BusinessException::class])
    fun create(controllerId: String, controlledId: String): SessionResponse {
        //判断是否自己的设备连接自己的设备
        if (controllerId == controlledId) throw BusinessException(ErrorCode.DEVICES_NOT_BOUND)

        //判断传入的设备间是否有匹配关系
        val (low, high) = normalize(controllerId, controlledId)
        if (!bindingRepository.existsByDeviceLowIdAndDeviceHighId(low, high)) {
            throw BusinessException(ErrorCode.DEVICES_NOT_BOUND)
        }

        //判断这两设备的websocket 是否连接成功
        if (!gateway.isReachable(controllerId) || !gateway.isReachable(controlledId)) {
            throw BusinessException(ErrorCode.DEVICE_OFFLINE)
        }

        //给设备加锁
        val (controller, controlled) = deviceLockService.lockPair(controllerId, controlledId)
        val now = clock.instant()
        val activeSessionsList =
            sessionRepository.findActiveForDevicesForUpdate(controllerId, controlledId, RemoteSession.ACTIVE_STATUSES)
        if (activeSessionsList.any { it.isActive() }) throw BusinessException(ErrorCode.SESSION_CONFLICT)
        activeSessionsList.forEach { session -> expireIfDue(session, now) }
        //构建远程会话对象
        val session = RemoteSession(
            id = "session_${ulidGenerator.ulid()}",
            controllerDeviceId = controllerId,
            controlledDeviceId = controlledId,
            status = RemoteSessionStatus.REQUESTING,
            expiresAt = now.plus(REQUEST_TTL),
            createdAt = now,
        )
        sessionRepository.save(session)
        afterCommit.execute {
            // CONTROL_REQUEST 也进入短时重放缓存：被控端在 accept 前瞬间断线/重连时，
            // 不能只靠一次瞬时投递（否则控制端会一直等，用户永远看不到确认框）。
            val request = event(
                "CONTROL_REQUEST",
                session,
                mapOf(
                    "controller" to controller.summary(),
                    "expiresAt" to session.expiresAt,
                )
            ).copy(
                requestId = sessionEventRequestId(
                    session,
                    "CONTROL_REQUEST",
                    controlledId
                )
            )
            signalCache.put(controlledId, request)
            val delivered = gateway.send(controlledId, request)
            if (!delivered) {
                try {
                    deliveryCompensator.failSession(session.id, clock.instant())
                } catch (ex: BusinessException) {
                    if (ex.errorCode != ErrorCode.DEVICE_NOT_FOUND) throw ex
                }
                throw BusinessException(ErrorCode.DEVICE_OFFLINE)
            }
        }
        return SessionResponse.from(session)
    }

    @Transactional(readOnly = true)
    fun get(deviceId: String, sessionId: String): SessionResponse {
        val session =
            sessionRepository.findById(sessionId).orElseThrow { BusinessException(ErrorCode.SESSION_NOT_FOUND) }
        requireParticipant(session, deviceId)
        return SessionResponse.from(session)
    }

    @Transactional(noRollbackFor = [BusinessException::class])
    fun accept(deviceId: String, sessionId: String): SessionResponse {
        val session = lockSessionAndDevices(sessionId)
        if (deviceId != session.controlledDeviceId) throw BusinessException(ErrorCode.SESSION_NOT_ALLOWED)
        if (session.status != RemoteSessionStatus.REQUESTING) throw BusinessException(ErrorCode.SESSION_INVALID_STATE)
        val now = clock.instant()
        if (!now.isBefore(session.expiresAt)) {
            fail(session, now, "REQUEST_EXPIRED")
            afterCommit.execute {
                sendBoth(
                    session,
                    event("CONTROL_RESULT", session, controlResult("EXPIRED")),
                    reliable = true
                )
            }
            throw BusinessException(ErrorCode.SESSION_REQUEST_EXPIRED)
        }
        if (!gateway.isReachable(session.controllerDeviceId) || !gateway.isReachable(session.controlledDeviceId)) {
            fail(session, now, "DEVICE_OFFLINE")
            afterCommit.execute {
                sendBoth(
                    session,
                    event("CONTROL_RESULT", session, controlResult("FAILED", "DEVICE_OFFLINE")),
                    reliable = true
                )
            }
            throw BusinessException(ErrorCode.DEVICE_OFFLINE)
        }
        session.status = RemoteSessionStatus.CONNECTING
        session.acceptedAt = now
        session.connectExpiresAt = now.plus(CONNECT_TTL)
        afterCommit.execute {
            // 控制端靠 ACCEPTED 才能从 REQUESTING 进入 CONNECTING 并开始协商；丢失后
            // 只能等 REST 对账，故与终态一样进入短时重放缓存。
            sendBoth(session, event("CONTROL_RESULT", session, controlResult("ACCEPTED")), reliable = true)
            sendBoth(
                session,
                event("SESSION_STARTED", session, mapOf("connectExpiresAt" to session.connectExpiresAt)),
                reliable = true
            )
        }
        return SessionResponse.from(session)
    }

    /**
     * P4：由任一参与方在 WebRTC 真正连通后调用。
     * 首次 CONNECTING -> CONNECTED 并向双方广播 SESSION_CONNECTED；重复调用幂等，
     * 不重复广播。连接截止时间或对端可达性失败会推进到 FAILED。
     */
    @Transactional(noRollbackFor = [BusinessException::class])
    fun connect(deviceId: String, sessionId: String): SessionResponse {
        val session = lockSessionAndDevices(sessionId)
        requireParticipant(session, deviceId)
        if (session.status == RemoteSessionStatus.CONNECTED) {
            // 幂等补发：只回给当前请求方，不落库、不广播。
            // 客户端在“媒体已连通但没收到确认”时会重报，这里必须让它拿到 CONNECTED，
            // 否则控制端会一直停在“连接中…”，直到下一次 REST 对账。
            afterCommit.execute {
                sendTo(session = session, targetDeviceId = deviceId, event = connectedEvent(session), reliable = true)
            }
            return SessionResponse.from(session)
        }
        if (session.status != RemoteSessionStatus.CONNECTING) throw BusinessException(ErrorCode.SESSION_INVALID_STATE)
        val now = clock.instant()
        if (session.connectExpiresAt?.let { now.isBefore(it) } != true) {
            fail(session, now, "CONNECT_TIMEOUT")
            afterCommit.execute {
                sendBoth(
                    session,
                    event("SESSION_FAILED", session, mapOf("reason" to "CONNECT_TIMEOUT")),
                    reliable = true
                )
            }
            throw BusinessException(ErrorCode.SESSION_CONNECT_TIMEOUT)
        }
        val peerId =
            if (deviceId == session.controllerDeviceId) session.controlledDeviceId else session.controllerDeviceId
        if (!gateway.isReachable(peerId)) {
            fail(session, now, "DEVICE_OFFLINE")
            afterCommit.execute {
                sendBoth(
                    session,
                    event("SESSION_FAILED", session, mapOf("reason" to "DEVICE_OFFLINE")),
                    reliable = true
                )
            }
            throw BusinessException(ErrorCode.DEVICE_OFFLINE)
        }
        session.status = RemoteSessionStatus.CONNECTED
        session.connectedAt = now
        afterCommit.execute {
            sendBoth(session, connectedEvent(session), reliable = true)
        }
        return SessionResponse.from(session)
    }

    /**
     * P4：校验实时消息的会话归属与状态，只读，不修改状态。
     * 控制/信令服务用返回的 [SessionRelay] 判断方向并选择转发目标。
     */
    @Transactional(readOnly = true)
    fun requireRelay(
        deviceId: String,
        sessionId: String,
        allowed: Set<RemoteSessionStatus>,
    ): SessionRelay {
        val session =
            sessionRepository.findById(sessionId).orElseThrow { BusinessException(ErrorCode.SESSION_NOT_FOUND) }
        if (!session.involves(deviceId)) throw BusinessException(ErrorCode.SESSION_NOT_ALLOWED)
        if (session.status !in allowed) throw BusinessException(ErrorCode.SESSION_INVALID_STATE)
        return SessionRelay(session.id, session.controllerDeviceId, session.controlledDeviceId, session.status)
    }

    @Transactional(noRollbackFor = [BusinessException::class])
    fun reject(deviceId: String, sessionId: String): SessionResponse {
        val session = lockSessionAndDevices(sessionId)
        if (deviceId != session.controlledDeviceId) throw BusinessException(ErrorCode.SESSION_NOT_ALLOWED)
        if (session.status != RemoteSessionStatus.REQUESTING) throw BusinessException(ErrorCode.SESSION_INVALID_STATE)
        val now = clock.instant()
        if (!now.isBefore(session.expiresAt)) {
            fail(session, now, "REQUEST_EXPIRED")
            afterCommit.execute {
                sendBoth(
                    session,
                    event("CONTROL_RESULT", session, controlResult("EXPIRED")),
                    reliable = true
                )
            }
            throw BusinessException(ErrorCode.SESSION_REQUEST_EXPIRED)
        }
        session.status = RemoteSessionStatus.REJECTED
        session.rejectedAt = now
        publishTerminated(session, "REJECTED")
        afterCommit.execute {
            sendBoth(
                session,
                event("CONTROL_RESULT", session, controlResult("REJECTED")),
                reliable = true
            )
        }
        return SessionResponse.from(session)
    }

    @Transactional
    fun end(deviceId: String, sessionId: String): SessionResponse {
        val session = lockSessionAndDevices(sessionId)
        requireParticipant(session, deviceId)
        if (!session.isActive()) throw BusinessException(ErrorCode.SESSION_INVALID_STATE)
        session.status = RemoteSessionStatus.ENDED
        session.endedAt = clock.instant()
        publishTerminated(session, "ENDED_BY_DEVICE")
        afterCommit.execute {
            sendBoth(
                session,
                event("SESSION_ENDED", session, mapOf("reason" to "ENDED_BY_DEVICE")),
                reliable = true
            )
        }
        return SessionResponse.from(session)
    }

    private fun lockSessionAndDevices(sessionId: String): RemoteSession {
        val initial =
            sessionRepository.findById(sessionId).orElseThrow { BusinessException(ErrorCode.SESSION_NOT_FOUND) }
        deviceLockService.lockPair(initial.controllerDeviceId, initial.controlledDeviceId)
        return sessionRepository.findByIdForUpdate(sessionId) ?: throw BusinessException(ErrorCode.SESSION_NOT_FOUND)
    }

    private fun requireParticipant(session: RemoteSession, deviceId: String) {
        if (!session.involves(deviceId)) throw BusinessException(ErrorCode.SESSION_NOT_ALLOWED)
    }

    private fun fail(session: RemoteSession, now: java.time.Instant, reason: String) {
        session.status = RemoteSessionStatus.FAILED
        session.failedAt = now
        session.failureReason = reason
        publishTerminated(session, reason)
    }

    /**
     * 终态清理（信令缓存/通话状态）延到事务提交后执行：
     * - 事务回滚时不得清掉仍然有效会话的缓存帧；
     * - 先清理、后入队终态帧，避免「清缓存 → 并发 offer 又写回 → 再也不清」的窗口。
     */
    private fun publishTerminated(session: RemoteSession, reason: String) {
        val deviceIds = listOf(session.controllerDeviceId, session.controlledDeviceId)
        afterCommit.execute { publisher.publishEvent(SessionTerminatedEvent(session.id, deviceIds, reason)) }
    }

    /**
    给指定会话中的双方设备发送对应状态广播
     */
    private fun expireIfDue(session: RemoteSession, now: java.time.Instant) {
        when (session.status) {
            // 若会话处于请求阶段则发送连接请求广播
            RemoteSessionStatus.REQUESTING if !now.isBefore(session.expiresAt) -> {
                fail(session, now, "REQUEST_EXPIRED")
                afterCommit.execute {
                    sendBoth(
                        session,
                        event("CONTROL_RESULT", session, controlResult("EXPIRED")),
                        reliable = true
                    )
                }
            }

            //若会话处于连接中状态则发送建立会话失败广播
            RemoteSessionStatus.CONNECTING if session.connectExpiresAt?.let { !now.isBefore(it) } == true -> {
                fail(session, now, "CONNECT_TIMEOUT")
                afterCommit.execute {
                    sendBoth(
                        session,
                        event("SESSION_FAILED", session, mapOf("reason" to "CONNECT_TIMEOUT")),
                        reliable = true
                    )
                }
            }

            else -> Unit
        }
    }

    private fun controlResult(result: String, reason: String? = null): Map<String, Any?> =
        mapOf("scope" to "SESSION_REQUEST", "result" to result, "reason" to reason)

    private fun event(type: String, session: RemoteSession, payload: Any) =
        WsOutboundMessage(type = type, sessionId = session.id, timestamp = clock.millis(), payload = payload)

    /**
     * 向双方广播会话事件。
     *
     * [reliable] 用于终态与建立阶段的关键帧：先把帧放进 30 秒重放缓存，再投递。一方恰好
     * 离线或服务端重启导致 WS 帧丢失时，对端重连认证后会收到补发，避免「控制端一直连接中」
     * 或「控制端已结束、被控端仍显示正在被控制」。缓存按 sessionId 隔离，旧会话不会污染新会话。
     */
    private fun sendBoth(session: RemoteSession, event: WsOutboundMessage, reliable: Boolean = false) {
        listOf(session.controllerDeviceId, session.controlledDeviceId).forEach { target ->
            sendTo(session = session, targetDeviceId = target, event = event, reliable = reliable)
        }
    }

    /**
     * 单目标投递。
     *
     * reliable 时 requestId 必须带上目标设备：`SignalCache.ack(requestId)` 不区分 target，
     * 两端共用同一 requestId 会让一端 ACK 时把另一端的缓存一起删掉。
     */
    private fun sendTo(
        session: RemoteSession,
        targetDeviceId: String,
        event: WsOutboundMessage,
        reliable: Boolean,
    ) {
        val message = if (reliable) {
            event.copy(requestId = sessionEventRequestId(session, event.type, targetDeviceId))
        } else {
            event
        }
        if (reliable) signalCache.put(targetDeviceId, message)
        if (!gateway.send(targetDeviceId, message)) {
            // 发送失败不改变业务结果：reliable 帧已入缓存，对端重连后会补发；
            // 非 reliable 帧由客户端对账兜底。这里只留痕便于排查。
            log.warn(
                "session event not delivered type={} session={} target={} reliable={}",
                event.type,
                session.id,
                targetDeviceId,
                reliable,
            )
        }
    }

    /** 形如 `session_evt_{sessionId}_{TYPE}_{deviceId}`；超长时用 target 哈希压缩，仍按目标唯一。 */
    private fun sessionEventRequestId(session: RemoteSession, type: String, targetDeviceId: String): String {
        val full = "session_evt_${session.id}_${type}_$targetDeviceId"
        if (full.length <= MAX_EVENT_REQUEST_ID_LENGTH) return full
        return "session_evt_${session.id}_${type}_${targetDeviceId.hashCode().toUInt().toString(16)}"
    }

    private fun connectedEvent(session: RemoteSession) =
        event("SESSION_CONNECTED", session, mapOf("connectedAt" to session.connectedAt))

    private fun normalize(a: String, b: String) = if (a < b) a to b else b to a
    private fun Device.summary() = DeviceSummary(id, deviceName, platform, model, androidVersion)

}
