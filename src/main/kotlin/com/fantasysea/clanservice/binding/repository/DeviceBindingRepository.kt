package com.fantasysea.clanservice.binding.repository

import com.fantasysea.clanservice.binding.entity.DeviceBinding
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface DeviceBindingRepository : JpaRepository<DeviceBinding, Long> {

    /**
     * 查询两个设备之间是否有绑定关系
     */
    fun existsByDeviceLowIdAndDeviceHighId(deviceLowId: String, deviceHighId: String): Boolean

    /**
     * 查询两个设备有关的所有绑定信息
     */
    fun findByDeviceLowIdOrDeviceHighId(deviceLowId: String, deviceHighId: String): List<DeviceBinding>

    /**
     * 在DeviceBinding 表中查询对应绑定关系的绑定信息返回
     */
    @Query("select b from DeviceBinding b where (b.deviceLowId = :low and b.deviceHighId = :high)")
    fun findPair(@Param("low") low: String, @Param("high") high: String): DeviceBinding?
}
