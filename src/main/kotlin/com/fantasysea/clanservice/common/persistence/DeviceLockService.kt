package com.fantasysea.clanservice.common.persistence

import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.device.repository.DeviceRepository
import org.springframework.stereotype.Component

/*
设备锁服务
 */
@Component
class DeviceLockService(private val deviceRepository: DeviceRepository) {
    /**
     * 给传入的设备加上锁
     */
    fun lockAll(deviceIds: Collection<String>): List<Device> = deviceIds.distinct().sorted().map { id ->
        deviceRepository.findByIdForUpdate(id) ?: throw BusinessException(ErrorCode.DEVICE_NOT_FOUND)
    }

    /**
     * 在同一个数据库事务里，按固定顺序对两台
     *      设备加行级悲观写锁，并返回这两台设备的实体
     */
    fun lockPair(firstId: String, secondId: String): Pair<Device, Device> {
        val ids = listOf(firstId, secondId)
            //去重，避免自己对自己设备进行操作的情况
            .distinct()
            //排序，二次确保传入函数的 firstId 和secondId 他们的顺序是正确的
            .sorted()
        if (ids.size != 2) throw BusinessException(ErrorCode.SELF_PAIRING)
        val locked = lockAll(ids)

        //就能做到"加锁顺序是排序的，返回顺序是调用方传入的"，两者互不干扰。
        val byId = locked.associateBy { it.id }
        return byId.getValue(firstId) to byId.getValue(secondId)
    }

    /**
     * 锁单个设备
     */
    fun lock(deviceId: String): Device =
        deviceRepository.findByIdForUpdate(deviceId) ?: throw BusinessException(ErrorCode.DEVICE_NOT_FOUND)
}
