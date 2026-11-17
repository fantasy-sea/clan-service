package com.fantasysea.clanservice.device.repository

import com.fantasysea.clanservice.device.entity.DeviceIdentifier
import com.fantasysea.clanservice.device.entity.DeviceIdentifierType
import org.springframework.data.jpa.repository.JpaRepository

interface DeviceIdentifierRepository : JpaRepository<DeviceIdentifier, Long> {

    fun findByTypeAndHash(
        type: DeviceIdentifierType,
        hash: String,
    ): DeviceIdentifier?

    fun findAllByDeviceId(deviceId: String): List<DeviceIdentifier>
}
