package com.fantasysea.clanservice.device.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DeviceFingerprintHasherTest {

    private val hasher = DeviceFingerprintHasher()

    @Test
    fun `hash produces 64 char sha256 hex`() {
        val hash = hasher.hash("client-fingerprint")
        assertEquals(64, hash.length)
        assertTrue(hash.all { it.isDigit() || it in 'a'..'f' })
    }

    @Test
    fun `hash is deterministic and distinguishes inputs`() {
        assertEquals(hasher.hash("client-fingerprint"), hasher.hash("client-fingerprint"))
        assertNotEquals(hasher.hash("client-fingerprint"), hasher.hash("other-fingerprint"))
    }
}
