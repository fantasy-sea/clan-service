package com.fantasysea.clanservice.binding.service

import com.fantasysea.clanservice.binding.dto.BindingResponse
import com.fantasysea.clanservice.binding.dto.UpdateBindingRequest
import com.fantasysea.clanservice.binding.repository.DeviceBindingRepository
import com.fantasysea.clanservice.common.cleanup.SessionTerminatedEvent
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.persistence.DeviceLockService
import com.fantasysea.clanservice.common.transaction.AfterCommitExecutor
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.session.entity.RemoteSessionStatus
import com.fantasysea.clanservice.session.entity.RemoteSession
import com.fantasysea.clanservice.session.repository.RemoteSessionRepository
import com.fantasysea.clanservice.websocket.WsEventGateway
import com.fantasysea.clanservice.websocket.WsOutboundMessage
import java.time.Clock
import java.time.Instant
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class BindingService(
    private val bindingRepository: DeviceBindingRepository,
    private val deviceRepository: DeviceRepository,
    private val sessionRepository: RemoteSessionRepository,
    private val deviceLockService: DeviceLockService,
    private val gateway: WsEventGateway,
    private val afterCommit: AfterCommitExecutor,
    private val clock: Clock,
    private val publisher: ApplicationEventPublisher,
) {
    /**
     * 查询所有匹配过的设备列表
     */
    @Transactional(readOnly = true)
    fun list(deviceId: String): List<BindingResponse> {
        val bindings = bindingRepository.findByDeviceLowIdOrDeviceHighId(deviceId, deviceId)
        val devices = deviceRepository.findAllById(bindings.map { it.peerOf(deviceId) }).associateBy { it.id }
        return bindings.mapNotNull { binding ->
            devices[binding.peerOf(deviceId)]?.let { peer -> bindingResponse(peer, binding.boundAt) }
        }
    }

    /**
     * 查询指定的设备之间是否存在匹配过关系
     * 自身、未绑定和第三方一律返回 BINDING_NOT_FOUND，避免泄露设备是否存在。
     */
    @Transactional(readOnly = true)
    fun get(deviceId: String, peerId: String): BindingResponse {
        if (deviceId == peerId) throw BusinessException(ErrorCode.BINDING_NOT_SELF)
        val (low, high) = normalize(deviceId, peerId)
        //查询指定的设备间是否存在关系
        val binding = bindingRepository.findPair(low, high) ?: throw BusinessException(ErrorCode.BINDING_NOT_FOUND)
        //查询指定的设备是否存在
        val peer = deviceRepository.findById(peerId).orElseThrow { BusinessException(ErrorCode.BINDING_NOT_FOUND) }
        return bindingResponse(peer, binding.boundAt)
    }

    /**
     * 修改已绑定对端设备的展示名称。
     * 名称保存在 devices.device_name，对端本机及其他绑定关系都会看到新名称。
     * 自身、未绑定和第三方统一返回 BINDING_NOT_FOUND，避免泄露设备是否存在。
     */
    @Transactional
    fun rename(deviceId: String, peerId: String, request: UpdateBindingRequest): BindingResponse {
        if (deviceId == peerId) throw BusinessException(ErrorCode.BINDING_NOT_SELF)
        val name = request.deviceName.trim()
        if (name.isEmpty()) throw BusinessException(ErrorCode.INVALID_PARAMETER, "设备名不能为空")
        val (low, high) = normalize(deviceId, peerId)
        val binding = bindingRepository.findPair(low, high) ?: throw BusinessException(ErrorCode.BINDING_NOT_FOUND)
        val peer = deviceRepository.findById(peerId).orElseThrow { BusinessException(ErrorCode.BINDING_NOT_FOUND) }
        /*
        在事务提交时，Hibernate 的 脏检查（dirty checking） 会自动发出：
     UPDATE devices SET device_name = ?, updated_at = ? WHERE id = ?
     updated_at 由 Device 实体的 @PreUpdate onCreate/
     onUpdate（Device.kt:90）自动维护。所以不写 save() 也是持久化的，这是 JPA 的标准行为。
     因此这边虽然只看到改的是内存中的设备名称，但是实际数据库中也改了
         */
        peer.deviceName = name
        return bindingResponse(peer, binding.boundAt)
    }

    /**
     * 解绑设备之间的关系
     */
    @Transactional
    fun unbind(deviceId: String, peerId: String) {
        deviceLockService.lockPair(deviceId, peerId)
        val (low, high) = normalize(deviceId, peerId)
        val binding = bindingRepository.findPair(low, high) ?: throw BusinessException(ErrorCode.BINDING_NOT_FOUND)
        //获取当前时间作为解绑时间
        val now = clock.instant()
        val sessions = sessionRepository.findActiveForDevice(deviceId, RemoteSession.ACTIVE_STATUSES)
            .filter { it.involves(peerId) }
            .mapNotNull { sessionRepository.findByIdForUpdate(it.id) }
        sessions.forEach {
            it.status = RemoteSessionStatus.ENDED
            it.endedAt = now
            it.failureReason = "UNBOUND"
        }
        bindingRepository.delete(binding)
        afterCommit.execute {
            sessions.forEach { session ->
                // 先清该会话的信令/通话缓存，再投递终态帧，与 SessionService 的终结顺序一致。
                publisher.publishEvent(SessionTerminatedEvent(
                    session.id,
                    listOf(session.controllerDeviceId, session.controlledDeviceId),
                    "UNBOUND",
                ))
                val event = WsOutboundMessage(
                    "SESSION_ENDED",
                    sessionId = session.id,
                    timestamp = clock.millis(),
                    payload = mapOf("reason" to "UNBOUND")
                )
                gateway.send(session.controllerDeviceId, event)
                gateway.send(session.controlledDeviceId, event)
            }
        }
    }


    private fun bindingResponse(peer: Device, boundAt: Instant): BindingResponse = BindingResponse(
        deviceId = peer.id,
        deviceName = peer.deviceName,
        platform = peer.platform,
        model = peer.model,
        androidVersion = peer.androidVersion,
        online = peer.online && gateway.isReachable(peer.id),
        lastSeenAt = peer.lastSeenAt,
        boundAt = boundAt,
        createdAt = peer.createdAt,
    )

    /**
     * 设备间的绑定关系在绑定关系表中 是 device_low_id :设备A device_high_id ：设备B ,他们间的绑定关系只会记录一条
     *  传入Sql 中的 id 顺序一旦错误就会出现找不到绑定关系的问题
     */

    private fun normalize(first: String, second: String): Pair<String, String> =
        if (first < second) first to second else second to first
}
