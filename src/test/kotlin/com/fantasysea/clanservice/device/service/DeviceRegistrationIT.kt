package com.fantasysea.clanservice.device.service

import com.fantasysea.clanservice.binding.entity.DeviceBinding
import com.fantasysea.clanservice.binding.repository.DeviceBindingRepository
import com.fantasysea.clanservice.common.exception.BusinessException
import com.fantasysea.clanservice.common.exception.ErrorCode
import com.fantasysea.clanservice.common.security.DeviceTokenService
import com.fantasysea.clanservice.device.dto.RegisterDeviceRequest
import com.fantasysea.clanservice.device.entity.Device
import com.fantasysea.clanservice.device.entity.DeviceIdentifier
import com.fantasysea.clanservice.device.entity.DeviceIdentifierType
import com.fantasysea.clanservice.device.entity.DevicePlatform
import com.fantasysea.clanservice.device.repository.DeviceIdentifierRepository
import com.fantasysea.clanservice.device.repository.DeviceRepository
import com.fantasysea.clanservice.device.security.DeviceFingerprintHasher
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException

/**
 * 设备档案分层匹配的集成测试：真实 service + JPA repository + H2 唯一约束。
 */
@SpringBootTest
class DeviceRegistrationIT {

    @Autowired
    private lateinit var deviceService: DeviceService

    @Autowired
    private lateinit var deviceRepository: DeviceRepository

    @Autowired
    private lateinit var identifierRepository: DeviceIdentifierRepository

    @Autowired
    private lateinit var bindingRepository: DeviceBindingRepository

    @Autowired
    private lateinit var deviceTokenService: DeviceTokenService

    @Autowired
    private lateinit var fingerprintHasher: DeviceFingerprintHasher

    private fun request(
        oaid: String? = null,
        androidId: String? = null,
        legacy: String? = null,
        deviceName: String = "爸爸的手机",
        model: String = "Pixel 8",
    ) = RegisterDeviceRequest(
        deviceName = deviceName,
        platform = "ANDROID",
        model = model,
        androidVersion = "16",
        oaidFingerprint = oaid,
        androidIdFingerprint = androidId,
        deviceFingerprint = legacy,
    )

    private fun unique(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    @Test
    fun `same OAID and ANDROID_ID reuse profile and rotate token`() {
        val oaid = unique("oaid")
        val androidId = unique("android")

        val first = deviceService.registerDevice(request(oaid = oaid, androidId = androidId, deviceName = "爸爸的手机"))
        val second = deviceService.registerDevice(
            request(oaid = oaid, androidId = androidId, deviceName = "新名字", model = "Pixel 9"),
        )

        assertEquals(first.deviceId, second.deviceId)
        assertNotEquals(first.deviceToken, second.deviceToken)

        val stored = requireNotNull(deviceRepository.findById(first.deviceId).orElse(null))
        // 设备名称可能已被对端改名，重复注册不能覆盖；型号/版本按最新注册更新。
        assertEquals("爸爸的手机", stored.deviceName)
        assertEquals("Pixel 9", stored.model)
        assertNull(deviceRepository.findByDeviceTokenHash(deviceTokenService.hash(first.deviceToken)))
        assertNotNull(deviceRepository.findByDeviceTokenHash(deviceTokenService.hash(second.deviceToken)))

        assertEquals(
            setOf(DeviceIdentifierType.OAID, DeviceIdentifierType.ANDROID_ID),
            identifierRepository.findAllByDeviceId(first.deviceId).map { it.type }.toSet(),
        )
    }

    @Test
    fun `ANDROID_ID fallback reuses profile and attaches OAID when it appears`() {
        val androidId = unique("android")
        val oaid = unique("oaid")

        val first = deviceService.registerDevice(request(androidId = androidId))
        val second = deviceService.registerDevice(request(androidId = androidId, oaid = oaid))

        assertEquals(first.deviceId, second.deviceId)
        val identifiers = identifierRepository.findAllByDeviceId(first.deviceId)
        assertEquals(2, identifiers.size)
        assertTrue(identifiers.any { it.type == DeviceIdentifierType.OAID })
        assertTrue(
            identifiers.any {
                it.type == DeviceIdentifierType.ANDROID_ID && it.hash == fingerprintHasher.hash(androidId)
            },
        )
    }

    @Test
    fun `both misses create a new profile`() {
        val first = deviceService.registerDevice(request(oaid = unique("oaid"), androidId = unique("android")))
        val second = deviceService.registerDevice(request(oaid = unique("oaid"), androidId = unique("android")))

        assertNotEquals(first.deviceId, second.deviceId)
        assertTrue(deviceRepository.findById(first.deviceId).isPresent)
        assertTrue(deviceRepository.findById(second.deviceId).isPresent)
    }

    @Test
    fun `registration without any identifier is rejected`() {
        val ex = assertThrows(BusinessException::class.java) {
            deviceService.registerDevice(request())
        }
        assertEquals(ErrorCode.INVALID_PARAMETER, ex.errorCode)
    }

    @Test
    fun `legacy deviceFingerprint matches ANDROID_ID identifier`() {
        val androidId = unique("android")
        val first = deviceService.registerDevice(request(androidId = androidId))
        val second = deviceService.registerDevice(request(legacy = androidId))

        assertEquals(first.deviceId, second.deviceId)
    }

    @Test
    fun `identifiers are stored as second-level hashes only`() {
        val oaid = unique("oaid")
        val androidId = unique("android")
        val response = deviceService.registerDevice(request(oaid = oaid, androidId = androidId))

        val identifiers = identifierRepository.findAllByDeviceId(response.deviceId)
        val oaidRow = requireNotNull(identifiers.firstOrNull { it.type == DeviceIdentifierType.OAID })
        val androidRow = requireNotNull(identifiers.firstOrNull { it.type == DeviceIdentifierType.ANDROID_ID })
        assertEquals(fingerprintHasher.hash(oaid), oaidRow.hash)
        assertEquals(fingerprintHasher.hash(androidId), androidRow.hash)
        assertNotEquals(oaid, oaidRow.hash)
        assertNotEquals(androidId, androidRow.hash)
    }

    @Test
    fun `OAID profile absorbs ANDROID_ID profile and migrates bindings`() {
        val oaid = unique("oaid")
        val androidId = unique("android")
        val peerOaid = unique("peer-oaid")

        val target = deviceService.registerDevice(request(oaid = oaid))
        val source = deviceService.registerDevice(request(androidId = androidId))
        val peer = deviceService.registerDevice(request(oaid = peerOaid))

        bindingRepository.saveAndFlush(DeviceBinding.of(target.deviceId, peer.deviceId, Instant.now()))
        bindingRepository.saveAndFlush(DeviceBinding.of(source.deviceId, peer.deviceId, Instant.now()))
        // 两个重复档案彼此绑定：合并后必须被丢弃，不能留下自绑定。
        bindingRepository.saveAndFlush(DeviceBinding.of(target.deviceId, source.deviceId, Instant.now()))

        val merged = deviceService.registerDevice(request(oaid = oaid, androidId = androidId))

        assertEquals(target.deviceId, merged.deviceId)
        assertTrue(deviceRepository.findById(source.deviceId).isEmpty)
        assertTrue(
            identifierRepository.findAllByDeviceId(target.deviceId)
                .any { it.type == DeviceIdentifierType.ANDROID_ID && it.hash == fingerprintHasher.hash(androidId) },
        )

        val targetBindings = bindingRepository.findByDeviceLowIdOrDeviceHighId(target.deviceId, target.deviceId)
        assertEquals(listOf(peer.deviceId), targetBindings.map { it.peerOf(target.deviceId) })
    }

    @Test
    fun `cross-profile merge is refused when source already has another OAID`() {
        val oaid = unique("oaid")
        val androidId = unique("android")
        val sourceOaid = unique("source-oaid")

        val target = deviceService.registerDevice(request(oaid = oaid))
        val source = deviceService.registerDevice(request(oaid = sourceOaid, androidId = androidId))

        val ex = assertThrows(BusinessException::class.java) {
            deviceService.registerDevice(request(oaid = oaid, androidId = androidId))
        }
        assertEquals(ErrorCode.DEVICE_IDENTITY_CONFLICT, ex.errorCode)
        assertTrue(deviceRepository.findById(target.deviceId).isPresent)
        assertTrue(deviceRepository.findById(source.deviceId).isPresent)
    }

    @Test
    fun `concurrent registration with same identifiers creates one profile`() {
        val oaid = unique("oaid")
        val androidId = unique("android")
        val executor = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val futures = (1..2).map {
                executor.submit<String> {
                    start.await()
                    deviceService.registerDevice(request(oaid = oaid, androidId = androidId)).deviceId
                }
            }
            start.countDown()
            val deviceIds = futures.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, deviceIds.toSet().size)
            assertEquals(
                deviceIds.first(),
                identifierRepository
                    .findByTypeAndHash(DeviceIdentifierType.OAID, fingerprintHasher.hash(oaid))
                    ?.deviceId,
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `database rejects duplicate identifier for a different profile`() {
        val suffix = UUID.randomUUID().toString()
        val deviceA = deviceRepository.saveAndFlush(
            Device(
                id = "dev_ident_a_$suffix",
                deviceName = "a",
                platform = DevicePlatform.ANDROID,
                deviceTokenHash = deviceTokenService.hash("token-a-$suffix"),
            ),
        )
        deviceRepository.saveAndFlush(
            Device(
                id = "dev_ident_b_$suffix",
                deviceName = "b",
                platform = DevicePlatform.ANDROID,
                deviceTokenHash = deviceTokenService.hash("token-b-$suffix"),
            ),
        )
        val hash = fingerprintHasher.hash(unique("shared"))

        identifierRepository.saveAndFlush(
            DeviceIdentifier(
                deviceId = deviceA.id,
                type = DeviceIdentifierType.ANDROID_ID,
                hash = hash,
                firstSeenAt = Instant.now(),
                lastSeenAt = Instant.now(),
            ),
        )

        assertThrows(DataIntegrityViolationException::class.java) {
            identifierRepository.saveAndFlush(
                DeviceIdentifier(
                    deviceId = "dev_ident_b_$suffix",
                    type = DeviceIdentifierType.ANDROID_ID,
                    hash = hash,
                    firstSeenAt = Instant.now(),
                    lastSeenAt = Instant.now(),
                ),
            )
        }
    }
}
