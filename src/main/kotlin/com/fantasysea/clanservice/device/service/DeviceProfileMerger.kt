package com.fantasysea.clanservice.device.service

import com.fantasysea.clanservice.binding.entity.DeviceBinding
import com.fantasysea.clanservice.binding.repository.DeviceBindingRepository
import com.fantasysea.clanservice.common.transaction.AfterCommitExecutor
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.device.entity.DeviceIdentifier
import com.fantasysea.clanservice.device.repository.DeviceIdentifierRepository
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.websocket.WsEventGateway
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * 把一个设备档案（source）合并进另一个设备档案（target）。
 *
 * 调用前提：
 * - 调用方已在同一事务内锁定 target/source 两行；
 * - 调用方已经确认 source 不含任何 OAID 标识（否则应返回 DEVICE_IDENTITY_CONFLICT）。
 *
 * 合并只迁移“需要长期保留”的绑定与标识；活动会话、待处理配对请求、配对码属于短期状态，
 * 随 source 删除由数据库外键级联清理。
 */
@Component
class DeviceProfileMerger(
    private val bindings: DeviceBindingRepository,
    private val identifiers: DeviceIdentifierRepository,
    private val devices: DeviceRepository,
    private val gateway: WsEventGateway,
    private val afterCommit: AfterCommitExecutor,
) {

    @Transactional(propagation = Propagation.MANDATORY)
    fun merge(target: Device, source: Device, now: Instant) {
        require(target.id != source.id) { "Cannot merge a device profile into itself" }

        // 1. 记录 source 的绑定目标，以及 target 已有的绑定目标。
        val sourceBindings = bindings.findByDeviceLowIdOrDeviceHighId(source.id, source.id)
        val targetPeers = bindings.findByDeviceLowIdOrDeviceHighId(target.id, target.id)
            .map { it.peerOf(target.id) }
            .filter { it != source.id }
            .toSet()
        val peerBoundAt = sourceBindings
            .map { it.peerOf(source.id) to it.boundAt }
            .filter { (peer, _) -> peer != target.id && peer != source.id }
            .distinctBy { it.first }
            .toMap()

        // 2. 先删掉 target 与 source 之间的自绑定，再删掉 source 的全部绑定。
        val (low, high) = normalize(target.id, source.id)
        bindings.findPair(low, high)?.let { bindings.delete(it) }
        sourceBindings.forEach { bindings.delete(it) }
        bindings.flush()

        // 3. 为 target 补回尚未存在的绑定，保留 source 原来的 boundAt。
        peerBoundAt.filterKeys { it !in targetPeers }.forEach { (peer, boundAt) ->
            bindings.save(DeviceBinding.of(target.id, peer, boundAt))
        }
        bindings.flush()

        // 4. 标识改挂：同一 (type, hash) 已属于 target 时删除来源重复行。
        val targetIdentifierKeys = identifiers.findAllByDeviceId(target.id)
            .map { it.type to it.hash }
            .toSet()
        identifiers.findAllByDeviceId(source.id).forEach { identifier ->
            if ((identifier.type to identifier.hash) in targetIdentifierKeys) {
                identifiers.delete(identifier)
            } else {
                identifier.deviceId = target.id
                identifier.lastSeenAt = now
                identifiers.save(identifier)
            }
        }
        identifiers.flush()

        // 5. 删除来源档案。配对码/配对请求/会话由 MySQL 外键 ON DELETE CASCADE 清理。
        devices.delete(source)
        devices.flush()

        // 旧设备的 WebSocket 连接使用已失效的 deviceId/token；提交后关闭，避免残留连接。
        afterCommit.execute { gateway.closeDevice(source.id) }
    }

    private fun normalize(first: String, second: String): Pair<String, String> =
        if (first < second) first to second else second to first
}
