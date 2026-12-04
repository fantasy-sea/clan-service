package com.fantasysea.clanservice.device.service

import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.persistence.DeviceLockService
import com.fantasysea.clanservice.common.security.DeviceTokenService
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.device.dto.DeviceResponse
import com.fantasysea.clanservice.device.dto.RegisterDeviceRequest
import com.fantasysea.clanservice.device.dto.RegisterDeviceResponse
import com.fantasysea.clanservice.device.dto.UpdateDeviceRequest
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.device.entity.DeviceIdentifier
import com.fantasysea.clanservice.device.entity.DeviceIdentifierType
import com.fantasysea.clanservice.device.entity.DevicePlatform
import com.fantasysea.clanservice.device.repository.DeviceIdentifierRepository
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.device.security.DeviceFingerprintHasher
import java.time.Clock
import java.time.Instant
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations

@Service
class DeviceServiceImpl(
    private val deviceRepository: DeviceRepository,
    private val deviceIdentifierRepository: DeviceIdentifierRepository,
    private val deviceTokenService: DeviceTokenService,
    private val ulidGenerator: UlidGenerator,
    private val deviceLockService: DeviceLockService,
    private val profileMerger: DeviceProfileMerger,
    /**
     * Spring提供的编程式事务入口
     */
    private val transactions: TransactionOperations,
    /**
     * 设备标识符入库哈希加密，提供了默认实现
     */
    private val fingerprintHasher: DeviceFingerprintHasher = DeviceFingerprintHasher(),
    private val deletionCoordinator: DeviceDeletionCoordinator? = null,
    private val clock: Clock = Clock.systemUTC(),
) : DeviceService {

    private companion object {
        /**
         * 注册重试次数
         */
        const val REGISTRATION_ATTEMPTS = 2
    }

    /**
     * 将前端传入的注册请求规范后的设备注册类
     */
    private data class NormalizedRegistration(
        val deviceName: String,
        val platform: DevicePlatform,
        val model: String?,
        val androidVersion: String?,
        /**
        设备指纹认证信息
         */
        val fingerprints: Map<DeviceIdentifierType, String>,
    )

    private sealed interface DeviceMatchStatus {
        /**
         * 复用
         */
        data class Reuse(val device: Device) : DeviceMatchStatus

        /**
         * 合并
         */
        data class Merge(val target: Device, val source: Device) : DeviceMatchStatus

        /**
         * 新增
         */
        data object Create : DeviceMatchStatus

        /**
         * 重试
         */
        data object Retry : DeviceMatchStatus
    }

    private class RegistrationRetryException : RuntimeException()


    /**
     * 注册是“先解析标识、再决定复用/合并/新建”的读改写过程。单实例部署下用一把公平锁
     * 串行化整个事务：事务在锁内提交完成，避免两个并发注册各自看不到对方而建出重复档案。
     * 数据库的 (identifier_type, identifier_hash) 唯一键仍是最后防线。
     */
    private val registrationLock = ReentrantLock(true)

    override fun registerDevice(request: RegisterDeviceRequest): RegisterDeviceResponse {
        val command = normalize(request)
        registrationLock.withLock {
            repeat(REGISTRATION_ATTEMPTS) {
                try {
                    return transactions.execute {
                        //开启事务并执行doRegister，成功
                        doRegister(command)
                    }
                } catch (_: RegistrationRetryException) {
                    // 匹配到的档案在加锁前被并发删除/合并：重新解析一次。
                } catch (_: DataIntegrityViolationException) {
                    // 唯一键竞态（理论上被锁排除，保留兜底）：事务已回滚，可安全重试。
                } catch (_: TransactionSystemException) {
                    // 提交阶段才暴露的唯一键冲突同样已经回滚，重试一次。
                }
            }
            //注册重试次数用完之后抛出 设备注册冲突
            throw BusinessException(ErrorCode.INTERNAL_ERROR, "device registration conflict")
        }
    }

    @Transactional(readOnly = true)
    override fun getDevice(deviceId: String): DeviceResponse = DeviceResponse.from(findEntity(deviceId))

    @Transactional
    override fun updateDevice(deviceId: String, request: UpdateDeviceRequest): DeviceResponse {
        val hasChange = request.deviceName != null || request.platform != null ||
                request.model != null || request.androidVersion != null
        if (!hasChange) {
            throw BusinessException(ErrorCode.INVALID_PARAMETER, "At least one field must be provided")
        }
        val device = findEntity(deviceId)
        request.deviceName?.let { value ->
            if (value.isBlank()) throw BusinessException(ErrorCode.INVALID_PARAMETER, "deviceName must not be blank")
            device.deviceName = value.trim()
        }
        request.platform?.let { value ->
            if (value.isBlank()) throw BusinessException(ErrorCode.INVALID_PARAMETER, "platform must not be blank")
            device.platform = parsePlatform(value.trim())
        }
        request.model?.let { value -> device.model = value.takeIf { it.isNotBlank() } }
        request.androidVersion?.let { value -> device.androidVersion = value.takeIf { it.isNotBlank() } }
        return DeviceResponse.from(device)
    }

    @Transactional
    override fun deleteDevice(deviceId: String) {
        val device = findEntity(deviceId)
        deletionCoordinator?.notifyAfterDelete(deviceId)
        deviceRepository.delete(device)
    }

    @Transactional
    override fun markOnline(deviceId: String) {
        val device = findEntity(deviceId)
        device.online = true
        device.lastSeenAt = clock.instant()
    }

    @Transactional
    override fun markOffline(deviceId: String) {
        val device = findEntity(deviceId)
        device.online = false
        device.lastSeenAt = clock.instant()
    }

    @Transactional
    override fun updateLastSeen(deviceId: String) {
        findEntity(deviceId).lastSeenAt = clock.instant()
    }

    private fun doRegister(command: NormalizedRegistration): RegisterDeviceResponse {
        val now = clock.instant()
        return when (
            //根据传入的注册信息决策注册流程怎么走
            val match = registerResolve(command)
        ) {
            is DeviceMatchStatus.Reuse -> registerReuse(match.device, command, now)
            is DeviceMatchStatus.Merge -> {
                profileMerger.merge(match.target, match.source, now)
                registerReuse(match.target, command, now)
            }

            DeviceMatchStatus.Create -> registerCreate(command, now)
            DeviceMatchStatus.Retry -> throw RegistrationRetryException()
        }
    }

    /**
     * 注册流程决策
     */
    private fun registerResolve(command: NormalizedRegistration): DeviceMatchStatus {
        val oaidHash = command.fingerprints[DeviceIdentifierType.OAID]
        val androidIdHash = command.fingerprints[DeviceIdentifierType.ANDROID_ID]
        //从库中查询当前的注册提交的身份标识是否存在对应的设备
        val oaidProfile = oaidHash?.let { findProfile(DeviceIdentifierType.OAID, it) }
        val androidIdProfile = androidIdHash?.let { findProfile(DeviceIdentifierType.ANDROID_ID, it) }

        //listOfNotNull构建一个过滤空值的只读列表，这里的排序是为了统一顺序防止死锁
        val lockIds = listOfNotNull(oaidProfile?.id, androidIdProfile?.id).distinct().sorted()
        val locked = try {
            deviceLockService.lockAll(lockIds)
        } catch (ex: BusinessException) {
            if (ex.errorCode == ErrorCode.DEVICE_NOT_FOUND) return DeviceMatchStatus.Retry
            throw ex
        }
        //拿到加锁后的设备
        val oaidDevice = oaidProfile?.let { device -> locked.find { it.id == device.id } }
        val androidIdDevice = androidIdProfile?.let { device -> locked.find { it.id == device.id } }

        //判断是否有加锁失败的情况
        if ((oaidProfile != null && oaidDevice == null) || (androidIdProfile != null && androidIdDevice == null)) {
            return DeviceMatchStatus.Retry
        }
        // 进行设备与认证信息的关系校验 ，加锁后重新确认标识仍然指向解析到的档案；否则说明期间发生了删除/合并。
        if (identifierStillMatches(DeviceIdentifierType.OAID, oaidHash, oaidDevice) ||
            identifierStillMatches(DeviceIdentifierType.ANDROID_ID, androidIdHash, androidIdDevice)
        ) {
            return DeviceMatchStatus.Retry
        }

        return when {
            oaidDevice != null && androidIdDevice != null && oaidDevice.id == androidIdDevice.id ->
                DeviceMatchStatus.Reuse(oaidDevice)

            //注册传入的两个设备标识符都存在也都有设备信息的情况下，获取android标识符设备相关的所有认证信息数据 判断认证信息中是否全为OAID
            oaidDevice != null && androidIdDevice != null -> {
                val sourceHasOaid = deviceIdentifierRepository
                    .findAllByDeviceId(androidIdDevice.id)
                    .any { it.type == DeviceIdentifierType.OAID }
                //如果是则报身份冲突错误
                if (sourceHasOaid) throw BusinessException(ErrorCode.DEVICE_IDENTITY_CONFLICT)
                //如不全是OAID则进行合并设备标识信息注册
                DeviceMatchStatus.Merge(target = oaidDevice, source = androidIdDevice)
            }
            //只要传入注册的标识符存在有设备信息则进行复用注册信息
            oaidDevice != null -> DeviceMatchStatus.Reuse(oaidDevice)
            androidIdDevice != null -> DeviceMatchStatus.Reuse(androidIdDevice)
            //其他情况正常创建
            else -> DeviceMatchStatus.Create
        }
    }

    /**
    查询传入的认证信息是否在库中有对应的数据
     */
    private fun findProfile(type: DeviceIdentifierType, hash: String): Device? {
        //判断传入设备标识是否存在记录，没有直接返回null
        val identifier = deviceIdentifierRepository
            .findByTypeAndHash(type, hash) ?: return null
        //orElse 会判断调用方是否为null,如果为null将传入orElse的值作为最终值返回，用于java返回值没有kotlin可空类型的情况
        val device = deviceRepository.findById(identifier.deviceId).orElse(null)
        if (device == null) {
            // H2 测试 schema 没有数据库外键级联时可能留下孤儿标识；生产 MySQL 由外键保证。
            deviceIdentifierRepository.delete(identifier)
            //更新库里的数据
            deviceIdentifierRepository.flush()
        }
        return device
    }

    /**
    判断DeviceService中注册设备加锁后 认证信息和设备的关系是否正常 ，不正常的关系重走流程
     */
    private fun identifierStillMatches(type: DeviceIdentifierType, hash: String?, expected: Device?): Boolean {
        //没有对应的身份标识直接跳过关系校验
        if (hash == null) return false
        val identifier = deviceIdentifierRepository.findByTypeAndHash(type, hash)
        return if (expected == null) {
            //如果对应认证信息下没有设备，那这个认证信息也必须不存在，认证信息为空不需要校验，认证信息存在，但没有对应设备的情况需要检验
            identifier != null
        } else {
            //如果对应认证信息下有这个设备，判断认证信息和设备是否匹配，如果匹配无需校验，反之需要校验
            identifier?.deviceId != expected.id
        }
    }

    private fun registerReuse(device: Device, command: NormalizedRegistration, now: Instant): RegisterDeviceResponse {
        val rawToken = deviceTokenService.generate()
        // 设备名称可能已被对端改名，必须保留；型号/版本按最新注册更新。
        device.platform = command.platform
        device.model = command.model
        device.androidVersion = command.androidVersion
        device.deviceTokenHash = deviceTokenService.hash(rawToken)
        attachIdentifiers(device, command.fingerprints, now)
        deviceRepository.save(device)
        return RegisterDeviceResponse(deviceId = device.id, deviceToken = rawToken)
    }

    private fun registerCreate(command: NormalizedRegistration, now: Instant): RegisterDeviceResponse {
        val rawToken = deviceTokenService.generate()
        val device = Device(
            id = "dev_" + ulidGenerator.ulid(),
            deviceName = command.deviceName,
            platform = command.platform,
            model = command.model,
            androidVersion = command.androidVersion,
            deviceTokenHash = deviceTokenService.hash(rawToken),
        )
        // 先落设备行，再写标识行，避免 MySQL 外键检查先看到子行。
        deviceRepository.saveAndFlush(device)
        attachIdentifiers(device, command.fingerprints, now)
        return RegisterDeviceResponse(deviceId = device.id, deviceToken = rawToken)
    }

    /**
     * 把本次请求的标识挂到档案上：已存在且属于本档案只更新 lastSeenAt；
     * 不存在则插入；意外属于其它档案时抛出重试信号，由外层重新解析（可能触发合并）。
     */
    private fun attachIdentifiers(
        device: Device,
        fingerprints: Map<DeviceIdentifierType, String>,
        now: Instant,
    ) {
        fingerprints.forEach { (type, hash) ->
            val existing = deviceIdentifierRepository.findByTypeAndHash(type, hash)
            when {
                existing == null -> deviceIdentifierRepository.save(
                    DeviceIdentifier(
                        deviceId = device.id,
                        type = type,
                        hash = hash,
                        firstSeenAt = now,
                        lastSeenAt = now,
                    ),
                )

                existing.deviceId == device.id -> existing.lastSeenAt = now
                else -> throw RegistrationRetryException()
            }
        }
        deviceIdentifierRepository.flush()
    }


    /**判断传入的设备注册请求信息是否合法，返回规范处理后的注册对象
     *
     */
    private fun normalize(request: RegisterDeviceRequest): NormalizedRegistration {
        val platform = parsePlatform(request.platform.trim())
        val oaid = request.oaidFingerprint
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        val androidId = request.androidIdFingerprint
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
        if (oaid == null && androidId == null) {
            throw BusinessException(ErrorCode.INVALID_PARAMETER, "至少需要oaid 或 androidID 其中一项作为设备标识符")
        }
        //设备认证信息map 这边需要保证map中的顺序因此使用linkMap保证其中是顺序
        val fingerprints = linkedMapOf<DeviceIdentifierType, String>()
        oaid?.let { fingerprints[DeviceIdentifierType.OAID] = fingerprintHasher.hash(it) }
        androidId?.let {
            fingerprints[DeviceIdentifierType.ANDROID_ID] = fingerprintHasher.hash(it)
        }
        return NormalizedRegistration(
            deviceName = request.deviceName.trim(),
            platform = platform,
            model = request.model?.takeIf { it.isNotBlank() },
            androidVersion = request.androidVersion?.takeIf { it.isNotBlank() },
            fingerprints = fingerprints,
        )
    }

    private fun findEntity(deviceId: String): Device =
        deviceRepository.findById(deviceId).orElseThrow {
            BusinessException(ErrorCode.DEVICE_NOT_FOUND)
        }

    /**
     * 校验传入的系统标识符是否合法
     */
    private fun parsePlatform(value: String): DevicePlatform =
        DevicePlatform.entries.firstOrNull { it.name == value }
            ?: throw BusinessException(ErrorCode.INVALID_PARAMETER, "Unknown platform: $value")


}
