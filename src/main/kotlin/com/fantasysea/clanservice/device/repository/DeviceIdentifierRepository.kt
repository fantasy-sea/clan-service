package com.fantasysea.clanservice.device.repository

import com.fantasysea.clanservice.device.entity.DeviceIdentifier
import com.fantasysea.clanservice.device.entity.DeviceIdentifierType
import org.springframework.data.jpa.repository.JpaRepository

/**
 * 设备认证信息
 */
interface DeviceIdentifierRepository : JpaRepository<DeviceIdentifier, Long> {

    /**
     * 查询指定认证信息是否有记录（返回第一条）
     */
    fun findByTypeAndHash(
        type: DeviceIdentifierType,
        hash: String,
    ): DeviceIdentifier?

    /**
    查询指定设备所有认证信息列表
     */
    fun findAllByDeviceId(deviceId: String): List<DeviceIdentifier>
}
