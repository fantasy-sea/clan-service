package com.fantasysea.clanservice.device.service

import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.persistence.DeviceLockService
import com.fantasysea.clanservice.common.security.DeviceTokenService
import com.fantasysea.clanservice.common.util.UlidGenerator
import com.fantasysea.clanservice.device.dto.RegisterDeviceRequest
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
import java.time.ZoneOffset
import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations

class DeviceServiceImplTest {

    private lateinit var deviceRepository: DeviceRepository
    private lateinit var identifierRepository: DeviceIdentifierRepository
    private lateinit var deviceTokenService: DeviceTokenService
    private lateinit var ulidGenerator: UlidGenerator
    private lateinit var deviceLockService: DeviceLockService
    private lateinit var profileMerger: DeviceProfileMerger
    private lateinit var deviceService: DeviceServiceImpl

    private val hasher = DeviceFingerprintHasher()
    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val clock: Clock = Clock.fixed(now, ZoneOffset.UTC)
    private val transactions = object : TransactionOperations {
        override fun <T> execute(action: TransactionCallback<T>): T =
            action.doInTransaction(mock(TransactionStatus::class.java))
    }

    @BeforeEach
    fun setUp() {
        deviceRepository = mock(DeviceRepository::class.java)
        identifierRepository = mock(DeviceIdentifierRepository::class.java)
        deviceTokenService = mock(DeviceTokenService::class.java)
        ulidGenerator = mock(UlidGenerator::class.java)
        deviceLockService = mock(DeviceLockService::class.java)
        profileMerger = mock(DeviceProfileMerger::class.java)
        deviceService = DeviceServiceImpl(
            deviceRepository = deviceRepository,
            deviceIdentifierRepository = identifierRepository,
            deviceTokenService = deviceTokenService,
            ulidGenerator = ulidGenerator,
            deviceLockService = deviceLockService,
            profileMerger = profileMerger,
            transactions = transactions,
            fingerprintHasher = hasher,
            clock = clock,
        )

        `when`(deviceLockService.lockAll(anyList())).thenReturn(emptyList())
        `when`(identifierRepository.save(any(DeviceIdentifier::class.java)))
            .thenAnswer { it.getArgument<DeviceIdentifier>(0) }
        `when`(deviceRepository.save(any(Device::class.java)))
            .thenAnswer { it.getArgument<Device>(0) }
        `when`(deviceRepository.saveAndFlush(any(Device::class.java)))
            .thenAnswer { it.getArgument<Device>(0) }
    }

    @Test
    fun `register creates a profile with OAID and ANDROID_ID identifiers`() {
        `when`(ulidGenerator.ulid()).thenReturn("01ARZ3NDEKTSV4RRFFQ69G5FAV")
        `when`(deviceTokenService.generate()).thenReturn("raw-token-abc")
        `when`(deviceTokenService.hash("raw-token-abc")).thenReturn("sha256-token-hash")

        val oaid = "a".repeat(64)
        val androidId = "b".repeat(64)
        val response = deviceService.registerDevice(
            RegisterDeviceRequest(
                deviceName = "爸爸的手机",
                platform = "ANDROID",
                model = "Pixel 8",
                androidVersion = "16",
                oaidFingerprint = oaid,
                androidIdFingerprint = androidId,
            ),
        )

        assertEquals("dev_01ARZ3NDEKTSV4RRFFQ69G5FAV", response.deviceId)
        assertEquals("raw-token-abc", response.deviceToken)

        val deviceCaptor = ArgumentCaptor.forClass(Device::class.java)
        verify(deviceRepository).saveAndFlush(deviceCaptor.capture())
        val saved = deviceCaptor.value
        assertEquals("sha256-token-hash", saved.deviceTokenHash)
        assertEquals(DevicePlatform.ANDROID, saved.platform)
        assertFalse(saved.online)

        val identifierCaptor = ArgumentCaptor.forClass(DeviceIdentifier::class.java)
        verify(identifierRepository, times(2)).save(identifierCaptor.capture())
        val byType = identifierCaptor.allValues.associateBy { it.type }
        assertEquals(hasher.hash(oaid), byType.getValue(DeviceIdentifierType.OAID).hash)
        assertEquals(hasher.hash(androidId), byType.getValue(DeviceIdentifierType.ANDROID_ID).hash)
        assertEquals(response.deviceId, byType.getValue(DeviceIdentifierType.OAID).deviceId)
    }

    @Test
    fun `register reuses device matched by OAID and rotates token`() {
        val oaid = "a".repeat(64)
        val oaidHash = hasher.hash(oaid)
        val existing = Device(
            id = "dev_existing",
            deviceName = "爸爸的手机",
            platform = DevicePlatform.ANDROID,
            model = "Pixel 8",
            androidVersion = "16",
            deviceTokenHash = "old-token-hash",
        )
        val identifier = identifier(existing.id, DeviceIdentifierType.OAID, oaidHash)
        stubMatch(DeviceIdentifierType.OAID, oaidHash, existing, identifier)
        `when`(deviceTokenService.generate()).thenReturn("new-token")
        `when`(deviceTokenService.hash("new-token")).thenReturn("new-token-hash")

        val response = deviceService.registerDevice(
            RegisterDeviceRequest(
                deviceName = "新名字",
                platform = "ANDROID",
                model = "Pixel 9",
                androidVersion = "17",
                oaidFingerprint = oaid,
            ),
        )

        assertEquals("dev_existing", response.deviceId)
        assertEquals("new-token", response.deviceToken)
        assertEquals("new-token-hash", existing.deviceTokenHash)
        // 设备名称可能已被对端改名，重复注册不能覆盖。
        assertEquals("爸爸的手机", existing.deviceName)
        assertEquals("Pixel 9", existing.model)
        assertEquals("17", existing.androidVersion)
        assertEquals(now, identifier.lastSeenAt)
        verify(deviceRepository).save(existing)
    }

    @Test
    fun `register reuses device matched by ANDROID_ID when OAID is absent`() {
        val androidId = "b".repeat(64)
        val androidHash = hasher.hash(androidId)
        val existing = Device(
            id = "dev_android",
            deviceName = "妈妈的手机",
            platform = DevicePlatform.ANDROID,
            deviceTokenHash = "old",
        )
        val identifier = identifier(existing.id, DeviceIdentifierType.ANDROID_ID, androidHash)
        stubMatch(DeviceIdentifierType.ANDROID_ID, androidHash, existing, identifier)
        `when`(deviceTokenService.generate()).thenReturn("new-token")
        `when`(deviceTokenService.hash("new-token")).thenReturn("new-token-hash")

        val response = deviceService.registerDevice(
            RegisterDeviceRequest(
                deviceName = "妈妈的手机",
                platform = "ANDROID",
                androidIdFingerprint = androidId,
            ),
        )

        assertEquals("dev_android", response.deviceId)
        verify(deviceRepository).save(existing)
    }

    @Test
    fun `register merges ANDROID_ID profile into OAID profile and keeps target identity`() {
        val oaid = "a".repeat(64)
        val androidId = "b".repeat(64)
        val oaidHash = hasher.hash(oaid)
        val androidHash = hasher.hash(androidId)
        val target = Device(
            id = "dev_oaid",
            deviceName = "OAID 档案",
            platform = DevicePlatform.ANDROID,
            deviceTokenHash = "old-target",
        )
        val source = Device(
            id = "dev_android",
            deviceName = "ANDROID_ID 档案",
            platform = DevicePlatform.ANDROID,
            deviceTokenHash = "old-source",
        )
        val oaidRow = identifier(target.id, DeviceIdentifierType.OAID, oaidHash)
        var androidRow: DeviceIdentifier = identifier(source.id, DeviceIdentifierType.ANDROID_ID, androidHash)

        `when`(identifierRepository.findByTypeAndHash(DeviceIdentifierType.OAID, oaidHash))
            .thenReturn(oaidRow)
        `when`(identifierRepository.findByTypeAndHash(DeviceIdentifierType.ANDROID_ID, androidHash))
            .thenAnswer { androidRow }
        `when`(deviceRepository.findById(target.id)).thenReturn(Optional.of(target))
        `when`(deviceRepository.findById(source.id)).thenReturn(Optional.of(source))
        `when`(deviceLockService.lockAll(anyList())).thenReturn(listOf(target, source))
        `when`(identifierRepository.findAllByDeviceId(source.id)).thenReturn(listOf(androidRow))
        doAnswer {
            androidRow = identifier(target.id, DeviceIdentifierType.ANDROID_ID, androidHash)
            androidRow
        }.`when`(profileMerger).merge(target, source, now)
        `when`(deviceTokenService.generate()).thenReturn("merged-token")
        `when`(deviceTokenService.hash("merged-token")).thenReturn("merged-token-hash")

        val response = deviceService.registerDevice(
            RegisterDeviceRequest(
                deviceName = "新名字",
                platform = "ANDROID",
                oaidFingerprint = oaid,
                androidIdFingerprint = androidId,
            ),
        )

        assertEquals("dev_oaid", response.deviceId)
        assertEquals("merged-token-hash", target.deviceTokenHash)
        verify(profileMerger).merge(target, source, now)
        verify(deviceRepository).save(target)
    }

    @Test
    fun `register refuses merge when ANDROID_ID profile already has a different OAID`() {
        val oaid = "a".repeat(64)
        val androidId = "b".repeat(64)
        val oaidHash = hasher.hash(oaid)
        val androidHash = hasher.hash(androidId)
        val target = Device(
            id = "dev_oaid",
            deviceName = "OAID 档案",
            platform = DevicePlatform.ANDROID,
            deviceTokenHash = "old-target",
        )
        val source = Device(
            id = "dev_android",
            deviceName = "ANDROID_ID 档案",
            platform = DevicePlatform.ANDROID,
            deviceTokenHash = "old-source",
        )
        `when`(identifierRepository.findByTypeAndHash(DeviceIdentifierType.OAID, oaidHash))
            .thenReturn(identifier(target.id, DeviceIdentifierType.OAID, oaidHash))
        `when`(identifierRepository.findByTypeAndHash(DeviceIdentifierType.ANDROID_ID, androidHash))
            .thenReturn(identifier(source.id, DeviceIdentifierType.ANDROID_ID, androidHash))
        `when`(deviceRepository.findById(target.id)).thenReturn(Optional.of(target))
        `when`(deviceRepository.findById(source.id)).thenReturn(Optional.of(source))
        `when`(deviceLockService.lockAll(anyList())).thenReturn(listOf(target, source))
        `when`(identifierRepository.findAllByDeviceId(source.id)).thenReturn(
            listOf(
                identifier(source.id, DeviceIdentifierType.ANDROID_ID, androidHash),
                identifier(source.id, DeviceIdentifierType.OAID, hasher.hash("z".repeat(64))),
            ),
        )

        val error = assertThrows(BusinessException::class.java) {
            deviceService.registerDevice(
                RegisterDeviceRequest(
                    deviceName = "手机",
                    platform = "ANDROID",
                    oaidFingerprint = oaid,
                    androidIdFingerprint = androidId,
                ),
            )
        }

        assertEquals(ErrorCode.DEVICE_IDENTITY_CONFLICT, error.errorCode)
        verifyNoInteractions(profileMerger)
    }

    @Test
    fun `register accepts legacy deviceFingerprint as ANDROID_ID`() {
        val legacy = "legacy-client-fingerprint"
        val legacyHash = hasher.hash(legacy)
        val existing = Device(
            id = "dev_legacy",
            deviceName = "爸爸的手机",
            platform = DevicePlatform.ANDROID,
            deviceTokenHash = "old",
        )
        stubMatch(
            DeviceIdentifierType.ANDROID_ID,
            legacyHash,
            existing,
            identifier(existing.id, DeviceIdentifierType.ANDROID_ID, legacyHash),
        )
        `when`(deviceTokenService.generate()).thenReturn("legacy-token")
        `when`(deviceTokenService.hash("legacy-token")).thenReturn("legacy-token-hash")

        val response = deviceService.registerDevice(
            RegisterDeviceRequest(
                deviceName = "爸爸的手机",
                platform = "ANDROID",
                deviceFingerprint = legacy,
            ),
        )

        assertEquals("dev_legacy", response.deviceId)
    }

    @Test
    fun `register rejects missing identifiers`() {
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.registerDevice(RegisterDeviceRequest(deviceName = "手机", platform = "ANDROID"))
        }
        assertEquals(ErrorCode.INVALID_PARAMETER, ex.errorCode)
    }

    @Test
    fun `register rejects mismatched legacy and android id fingerprints`() {
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.registerDevice(
                RegisterDeviceRequest(
                    deviceName = "手机",
                    platform = "ANDROID",
                    androidIdFingerprint = "a".repeat(64),
                    deviceFingerprint = "b".repeat(64),
                ),
            )
        }
        assertEquals(ErrorCode.INVALID_PARAMETER, ex.errorCode)
    }

    @Test
    fun `register rejects unknown platform`() {
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.registerDevice(
                RegisterDeviceRequest(
                    deviceName = "手机",
                    platform = "WINDOWS",
                    oaidFingerprint = "a".repeat(64),
                ),
            )
        }
        assertEquals(ErrorCode.INVALID_PARAMETER, ex.errorCode)
    }

    @Test
    fun `getDevice throws device not found`() {
        `when`(deviceRepository.findById("dev_missing")).thenReturn(Optional.empty())
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.getDevice("dev_missing")
        }
        assertEquals(ErrorCode.DEVICE_NOT_FOUND, ex.errorCode)
    }

    @Test
    fun `updateDevice applies partial patch`() {
        val device = device("dev_1")
        `when`(deviceRepository.findById("dev_1")).thenReturn(Optional.of(device))

        val result = deviceService.updateDevice("dev_1", UpdateDeviceRequest(deviceName = "new name"))

        assertEquals("new name", result.deviceName)
        assertEquals("dev_1", result.deviceId)
    }

    @Test
    fun `updateDevice rejects empty patch`() {
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.updateDevice("dev_1", UpdateDeviceRequest())
        }
        assertEquals(ErrorCode.INVALID_PARAMETER, ex.errorCode)
    }

    @Test
    fun `updateDevice rejects unknown platform`() {
        val device = device("dev_1")
        `when`(deviceRepository.findById("dev_1")).thenReturn(Optional.of(device))

        val ex = assertThrows(BusinessException::class.java) {
            deviceService.updateDevice("dev_1", UpdateDeviceRequest(platform = "WINDOWS"))
        }
        assertEquals(ErrorCode.INVALID_PARAMETER, ex.errorCode)
    }

    @Test
    fun `deleteDevice removes device`() {
        val device = device("dev_1")
        `when`(deviceRepository.findById("dev_1")).thenReturn(Optional.of(device))

        deviceService.deleteDevice("dev_1")

        verify(deviceRepository).delete(device)
    }

    @Test
    fun `deleteDevice throws when missing`() {
        `when`(deviceRepository.findById("dev_missing")).thenReturn(Optional.empty())
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.deleteDevice("dev_missing")
        }
        assertEquals(ErrorCode.DEVICE_NOT_FOUND, ex.errorCode)
    }

    @Test
    fun `markOnline sets online and lastSeen`() {
        val device = device("dev_1")
        `when`(deviceRepository.findById("dev_1")).thenReturn(Optional.of(device))

        deviceService.markOnline("dev_1")

        org.junit.jupiter.api.Assertions.assertTrue(device.online)
        org.junit.jupiter.api.Assertions.assertNotNull(device.lastSeenAt)
    }

    private fun stubMatch(
        type: DeviceIdentifierType,
        hash: String,
        device: Device,
        identifier: DeviceIdentifier,
    ) {
        `when`(identifierRepository.findByTypeAndHash(type, hash)).thenReturn(identifier)
        `when`(deviceRepository.findById(device.id)).thenReturn(Optional.of(device))
        `when`(deviceLockService.lockAll(listOf(device.id))).thenReturn(listOf(device))
        `when`(identifierRepository.findAllByDeviceId(device.id)).thenReturn(listOf(identifier))
    }

    private fun identifier(deviceId: String, type: DeviceIdentifierType, hash: String) = DeviceIdentifier(
        deviceId = deviceId,
        type = type,
        hash = hash,
        firstSeenAt = now.minusSeconds(60),
        lastSeenAt = now.minusSeconds(60),
    )

    private fun device(id: String) = Device(
        id = id,
        deviceName = "old name",
        platform = DevicePlatform.ANDROID,
        deviceTokenHash = "h",
    )
}
