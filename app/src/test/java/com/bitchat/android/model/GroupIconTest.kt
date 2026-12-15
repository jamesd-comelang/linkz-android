package com.bitchat.android.model

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner-rendered group icon payload/acceptance logic. Synthetic data
 * only: fake JPEG header bytes and fake hashes, never real photos.
 */
class GroupIconTest {

    private val hash = "a".repeat(64)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)

    private fun payload(
        version: Long = 100L,
        inputHash: String = hash,
        bytes: ByteArray = jpeg
    ) = GroupIconPayload(
        iconVersion = version,
        inputHash = inputHash,
        jpegBase64 = Base64.getEncoder().encodeToString(bytes)
    )

    @Test
    fun `payload codec round-trips`() {
        val decoded = GroupIconCodec.decode(GroupIconCodec.encode(payload()))
        assertEquals(payload(), decoded)
        assertTrue(decoded!!.jpegBytesOrNull()!!.contentEquals(jpeg))
    }

    @Test
    fun `malformed payloads decode to null`() {
        assertNull(GroupIconCodec.decode(null))
        assertNull(GroupIconCodec.decode(""))
        assertNull(GroupIconCodec.decode("not json"))
        assertNull(GroupIconCodec.decode(GroupIconCodec.encode(payload(version = 0L))))
        assertNull(GroupIconCodec.decode(GroupIconCodec.encode(payload(inputHash = "xyz"))))
        // Not a JPEG (no SOI marker).
        assertNull(
            GroupIconCodec.decode(
                GroupIconCodec.encode(payload(bytes = byteArrayOf(1, 2, 3, 4)))
            )
        )
        // Over the size cap.
        val oversized = ByteArray(GROUP_ICON_MAX_JPEG_BYTES + 1) { 7 }
        oversized[0] = 0xFF.toByte()
        oversized[1] = 0xD8.toByte()
        assertNull(GroupIconCodec.decode(GroupIconCodec.encode(payload(bytes = oversized))))
    }

    @Test
    fun `acceptance is strictly newer wins`() {
        assertTrue(shouldAcceptGroupIcon(storedVersion = 0L, incomingVersion = 1L))
        assertTrue(shouldAcceptGroupIcon(storedVersion = 100L, incomingVersion = 101L))
        assertFalse(shouldAcceptGroupIcon(storedVersion = 100L, incomingVersion = 100L))
        assertFalse(shouldAcceptGroupIcon(storedVersion = 100L, incomingVersion = 99L))
        assertFalse(shouldAcceptGroupIcon(storedVersion = 0L, incomingVersion = 0L))
    }

    @Test
    fun `next version is monotonic and survives counter loss`() {
        // Same-second sends still increase.
        assertEquals(101L, nextGroupIconVersion(lastSentVersion = 100L, nowEpochSeconds = 100L))
        // Clock ahead of the counter wins (reinstalled owner).
        assertEquals(1_700_000_000L, nextGroupIconVersion(5L, 1_700_000_000L))
        // Counter ahead of a skewed-back clock still increases.
        assertEquals(1_700_000_001L, nextGroupIconVersion(1_700_000_000L, 42L))
    }

    @Test
    fun `input hash tracks tile inputs in order`() {
        val tiles = listOf("1|aa|Alice|hash1", "2|bb|Bob|none", "3|cc|Carol|hash3")
        val base = groupIconInputHash(tiles)
        assertEquals(base, groupIconInputHash(tiles.toList()))
        // Photo change, rename, membership change, and reorder all differ.
        assertNotEquals(base, groupIconInputHash(tiles.mapIndexed { i, t -> if (i == 1) "2|bb|Bob|hash2" else t }))
        assertNotEquals(base, groupIconInputHash(tiles.mapIndexed { i, t -> if (i == 0) "1|aa|Alicia|hash1" else t }))
        assertNotEquals(base, groupIconInputHash(tiles.drop(1)))
        assertNotEquals(base, groupIconInputHash(tiles.reversed()))
    }
}
