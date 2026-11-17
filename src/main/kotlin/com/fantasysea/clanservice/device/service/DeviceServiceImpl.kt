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
    private val transactions: TransactionOperations,
    private val fingerprintHasher: DeviceFingerprintHasher = DeviceFingerprintHasher(),
    private val deletionCoordinator: DeviceDeletionCoordinator? = null,
    private val clock: Clock = Clock.systemUTC(),
) : DeviceService {

    /**
     * 注册是“先解析标识、再决定复用/合并/新建”的读改写过程。单实例部署下用一把公平锁
     * 串行化整个事务：事务在锁内提交完成，避免两个并发注册各自看不到对方而建出重复档案。
     * 数据库的 (identifier_type, identifier_hash) 唯一键仍是最后防线。
     */
    private val registrationLock = ReentrantLock(true)

    override fun register(request: RegisterDeviceRequest): RegisterDeviceResponse {
        val command = normalize(request)
        registrationLock.withLock {
            repeat(REGISTRATION_ATTEMPTS) {
                try {
                    return transactions.execute { doRegister(command) }
                        ?: throw IllegalStateException("registration transaction returned no result")
                } catch (_: RegistrationRetryException) {
                    // 匹配到的档案在加锁前被并发删除/合并：重新解析一次。
                } catch (_: DataIntegrityViolationException) {
                    // 唯一键竞态（理论上被锁排除，保留兜底）：事务已回滚，可安全重试。
                } catch (_: TransactionSystemException) {
                    // 提交阶段才暴露的唯一键冲突同样已经回滚，重试一次。
                }
            }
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
        return when (val match = resolve(command)) {
            is Match.Reuse -> reuse(match.device, command, now)
            is Match.Merge -> {
                profileMerger.merge(match.target, match.source, now)
                reuse(match.target, command, now)
            }
            Match.Create -> create(command, now)
            Match.Retry -> throw RegistrationRetryException()
        }
    }

    /**
     * OAID 优先，ANDROID_ID 次之；两个命中不同档案时，只有来源档案“没有自己的 OAID”
     * 才可安全合并。来源档案已带不同 OAID 时说明可能是两台真实设备，拒绝合并。
     */
    private fun resolve(command: NormalizedRegistration): Match {
        val oaidHash = command.fingerprints[DeviceIdentifierType.OAID]
        val androidIdHash = command.fingerprints[DeviceIdentifierType.ANDROID_ID]
        val oaidProfile = oaidHash?.let { findProfile(DeviceIdentifierType.OAID, it) }
        val androidIdProfile = androidIdHash?.let { findProfile(DeviceIdentifierType.ANDROID_ID, it) }

        val lockIds = listOfNotNull(oaidProfile?.id, androidIdProfile?.id).distinct().sorted()
        val locked = try {
            deviceLockService.lockAll(lockIds)
        } catch (ex: BusinessException) {
            if (ex.errorCode == ErrorCode.DEVICE_NOT_FOUND) return Match.Retry
            throw ex
        }
        val byId = locked.associateBy { it.id }
        val oaidDevice = oaidProfile?.let { byId[it.id] }
        val androidIdDevice = androidIdProfile?.let { byId[it.id] }
        if ((oaidProfile != null && oaidDevice == null) || (androidIdProfile != null && androidIdDevice == null)) {
            return Match.Retry
        }

        // 加锁后重新确认两个标识仍然指向解析到的档案；否则说明期间发生了删除/合并。
        if (!identifierStillMatches(DeviceIdentifierType.OAID, oaidHash, oaidDevice) ||
            !identifierStillMatches(DeviceIdentifierType.ANDROID_ID, androidIdHash, androidIdDevice)
        ) {
            return Match.Retry
        }

        return when {
            oaidDevice != null && androidIdDevice != null && oaidDevice.id == androidIdDevice.id ->
                Match.Reuse(oaidDevice)
            oaidDevice != null && androidIdDevice != null -> {
                val sourceHasOaid = deviceIdentifierRepository.findAllByDeviceId(androidIdDevice.id)
                    .any { it.type == DeviceIdentifierType.OAID }
                if (sourceHasOaid) throw BusinessException(ErrorCode.DEVICE_IDENTITY_CONFLICT)
                Match.Merge(target = oaidDevice, source = androidIdDevice)
            }
            oaidDevice != null -> Match.Reuse(oaidDevice)
            androidIdDevice != null -> Match.Reuse(androidIdDevice)
            else -> Match.Create
        }
    }

    private fun findProfile(type: DeviceIdentifierType, hash: String): Device? {
        val identifier = deviceIdentifierRepository
            .findByTypeAndHash(type, hash)
            ?: return null
        val device = deviceRepository.findById(identifier.deviceId).orElse(null)
        if (device == null) {
            // H2 测试 schema 没有数据库外键级联时可能留下孤儿标识；生产 MySQL 由外键保证。
            deviceIdentifierRepository.delete(identifier)
            deviceIdentifierRepository.flush()
        }
        return device
    }

    private fun identifierStillMatches(type: DeviceIdentifierType, hash: String?, expected: Device?): Boolean {
        if (hash == null) return true
        val identifier = deviceIdentifierRepository.findByTypeAndHash(type, hash)
        return if (expected == null) {
            identifier == null
        } else {
            identifier?.deviceId == expected.id
        }
    }

    private fun reuse(device: Device, command: NormalizedRegistration, now: Instant): RegisterDeviceResponse {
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

    private fun create(command: NormalizedRegistration, now: Instant): RegisterDeviceResponse {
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

    private fun normalize(request: RegisterDeviceRequest): NormalizedRegistration {
        val platform = parsePlatform(request.platform.trim())
        val oaid = request.oaidFingerprint?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val androidId = request.androidIdFingerprint?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val legacyAndroidId = request.deviceFingerprint?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (androidId != null && legacyAndroidId != null && androidId != legacyAndroidId) {
            throw BusinessException(
                ErrorCode.INVALID_PARAMETER,
                "deviceFingerprint must match androidIdFingerprint",
            )
        }
        val resolvedAndroidId = androidId ?: legacyAndroidId
        if (oaid == null && resolvedAndroidId == null) {
            throw BusinessException(ErrorCode.INVALID_PARAMETER, "at least one device identifier is required")
        }

        val fingerprints = linkedMapOf<DeviceIdentifierType, String>()
        oaid?.let { fingerprints[DeviceIdentifierType.OAID] = fingerprintHasher.hash(it) }
        resolvedAndroidId?.let {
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

    private fun parsePlatform(value: String): DevicePlatform =
        DevicePlatform.entries.firstOrNull { it.name == value }
            ?: throw BusinessException(ErrorCode.INVALID_PARAMETER, "Unknown platform: " + value)

    private data class NormalizedRegistration(
        val deviceName: String,
        val platform: DevicePlatform,
        val model: String?,
        val androidVersion: String?,
        val fingerprints: Map<DeviceIdentifierType, String>,
    )

    private sealed interface Match {
        data class Reuse(val device: Device) : Match
        data class Merge(val target: Device, val source: Device) : Match
        data object Create : Match
        data object Retry : Match
    }

    private class RegistrationRetryException : RuntimeException()

    private companion object {
        const val REGISTRATION_ATTEMPTS = 2
    }
}
