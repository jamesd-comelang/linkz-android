package com.bitchat.android.model

import android.os.Build
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * PrivateMessagePacket TLV encoding. Short content must stay
 * byte-identical to the iOS format (1-byte lengths); content over
 * 255 bytes uses the CONTENT_LONG extension (2-byte length) so
 * group key-bundle DMs — kilobytes of base64 — can be encoded at
 * all. Before the extension, encode() returned null for them and
 * the bundle died silently on both the mesh and Nostr paths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class PrivateMessagePacketTest {

    @Test
    fun `short content keeps the original 1-byte TLV format`() {
        val encoded = PrivateMessagePacket("m1", "hi").encode()!!
        assertArrayEquals(
            byteArrayOf(0x00, 0x02, 'm'.code.toByte(), '1'.code.toByte(), 0x01, 0x02, 'h'.code.toByte(), 'i'.code.toByte()),
            encoded
        )
        val decoded = PrivateMessagePacket.decode(encoded)!!
        assertEquals("m1", decoded.messageID)
        assertEquals("hi", decoded.content)
    }

    @Test
    fun `content at exactly 255 bytes still uses the short format`() {
        val content = "a".repeat(255)
        val encoded = PrivateMessagePacket("m1", content).encode()!!
        // [0x00][2][m1][0x01][255][content]
        assertEquals(0x01.toByte(), encoded[4])
        assertEquals(255.toByte(), encoded[5])
        assertEquals(content, PrivateMessagePacket.decode(encoded)!!.content)
    }

    @Test
    fun `content over 255 bytes round-trips through CONTENT_LONG`() {
        val content = "b".repeat(256)
        val encoded = PrivateMessagePacket("m1", content).encode()!!
        // [0x00][2][m1][0x02][0x01][0x00][content]
        assertEquals(0x02.toByte(), encoded[4])
        assertEquals(0x01.toByte(), encoded[5])
        assertEquals(0x00.toByte(), encoded[6])
        val decoded = PrivateMessagePacket.decode(encoded)!!
        assertEquals("m1", decoded.messageID)
        assertEquals(content, decoded.content)
    }

    @Test
    fun `bundle-sized content round-trips`() {
        // A group key-bundle DM is a prefix plus base64 JSON, roughly
        // 3.6k characters for a 4-member group.
        val content = "linkz-group-bundle-v1:" + "Ab3-_".repeat(720)
        val encoded = PrivateMessagePacket("123e4567-e89b-12d3-a456-426614174000", content).encode()!!
        assertEquals(content, PrivateMessagePacket.decode(encoded)!!.content)
    }

    @Test
    fun `content over 65535 bytes cannot be encoded`() {
        assertNull(PrivateMessagePacket("m1", "a".repeat(65536)).encode())
    }

    @Test
    fun `truncated CONTENT_LONG is rejected`() {
        val encoded = PrivateMessagePacket("m1", "b".repeat(300)).encode()!!
        assertNull(PrivateMessagePacket.decode(encoded.copyOf(encoded.size - 1)))
        // Length header itself cut off.
        assertNull(PrivateMessagePacket.decode(encoded.copyOf(6)))
    }

    @Test
    fun `unknown TLV type is rejected`() {
        val encoded = byteArrayOf(0x00, 0x02, 'm'.code.toByte(), '1'.code.toByte(), 0x7F, 0x02, 'h'.code.toByte(), 'i'.code.toByte())
        assertNull(PrivateMessagePacket.decode(encoded))
    }
}
