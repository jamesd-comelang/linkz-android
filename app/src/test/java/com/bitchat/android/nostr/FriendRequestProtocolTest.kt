package com.bitchat.android.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FriendRequestProtocolTest {

    private fun sampleRequest() = FriendRequestPayload(
        requestId = "req-1",
        fromPubkeyHex = "11".repeat(32),
        fromNickname = "Alice",
        fromNoiseKeyHex = "22".repeat(32),
        greeting = "Hi, I'm Alice",
        createdAtMs = 1_700_000_000_000L
    )

    @Test
    fun `request encode decode round trip preserves fields`() {
        val payload = sampleRequest()
        val decoded = FriendRequestProtocol.decodeRequest(
            FriendRequestProtocol.encodeRequest(payload)
        )
        assertEquals(payload, decoded)
    }

    @Test
    fun `request decode rejects non request content`() {
        assertNull(FriendRequestProtocol.decodeRequest("hello"))
        assertNull(FriendRequestProtocol.decodeRequest("bitchat1:aaaa"))
        assertNull(FriendRequestProtocol.decodeRequest("{not json"))
        assertNull(
            FriendRequestProtocol.decodeRequest(
                FriendRequestProtocol.REQUEST_PREFIX + "{\"v\":2,\"requestId\":\"x\",\"fromNpub\":\"ab\"}"
            )
        )
    }

    @Test
    fun `accept encode decode round trip preserves fields`() {
        val payload = FriendAcceptPayload(
            requestId = "req-1",
            fromPubkeyHex = "33".repeat(32),
            fromNickname = "Bob",
            fromNoiseKeyHex = "44".repeat(32),
            createdAtMs = 1_700_000_000_000L
        )
        val decoded = FriendRequestProtocol.decodeAccept(
            FriendRequestProtocol.encodeAccept(payload)
        )
        assertEquals(payload, decoded)
    }

    @Test
    fun `pending requests expire after seven days, accepted ones do not`() {
        val now = 1_700_000_000_000L
        val fresh = FriendRequest(
            requestId = "r1",
            remotePubkeyHex = "11".repeat(32),
            remoteNickname = "Alice",
            remoteNoiseKeyHex = "22".repeat(32),
            greeting = "",
            createdAtMs = now,
            direction = FriendRequestDirection.INCOMING
        )
        assertFalse(fresh.isExpired(now))
        val oldPending = fresh.copy(
            createdAtMs = now - FriendRequestProtocol.REQUEST_VALIDITY_MS - 1
        )
        assertTrue(oldPending.isExpired(now))
        val oldAccepted = oldPending.copy(status = FriendRequestStatus.ACCEPTED)
        assertFalse(oldAccepted.isExpired(now))
    }

    @Test
    fun `request and accept round trip signing key and pop signature`() {
        val request = sampleRequest().copy(
            fromSigningKeyHex = "55".repeat(32),
            popSignatureHex = "66".repeat(64)
        )
        assertEquals(
            request,
            FriendRequestProtocol.decodeRequest(FriendRequestProtocol.encodeRequest(request))
        )
        val accept = FriendAcceptPayload(
            requestId = "req-1",
            fromPubkeyHex = "33".repeat(32),
            fromNickname = "Bob",
            fromNoiseKeyHex = "44".repeat(32),
            createdAtMs = 1_700_000_000_000L,
            fromSigningKeyHex = "55".repeat(32),
            popSignatureHex = "66".repeat(64)
        )
        assertEquals(
            accept,
            FriendRequestProtocol.decodeAccept(FriendRequestProtocol.encodeAccept(accept))
        )
    }

    @Test
    fun `legacy payload without signing fields decodes with empty strings`() {
        // Old-build wire JSON: no fromSigningKey / popSignature. Gson
        // absent-field nulls must normalize, never reach callers.
        val legacyRequest = FriendRequestProtocol.REQUEST_PREFIX +
            "{\"v\":1,\"requestId\":\"req-1\",\"fromNpub\":\"" + "11".repeat(32) +
            "\",\"fromNickname\":\"Alice\",\"fromNoiseKey\":\"" + "22".repeat(32) +
            "\",\"greeting\":\"hi\",\"createdAt\":1700000000000}"
        val decodedRequest = FriendRequestProtocol.decodeRequest(legacyRequest)
        assertEquals("", decodedRequest?.fromSigningKeyHex)
        assertEquals("", decodedRequest?.popSignatureHex)

        val legacyAccept = FriendRequestProtocol.ACCEPT_PREFIX +
            "{\"v\":1,\"requestId\":\"req-1\",\"fromNpub\":\"" + "33".repeat(32) +
            "\",\"fromNickname\":\"Bob\",\"fromNoiseKey\":\"" + "44".repeat(32) +
            "\",\"createdAt\":1700000000000}"
        val decodedAccept = FriendRequestProtocol.decodeAccept(legacyAccept)
        assertEquals("", decodedAccept?.fromSigningKeyHex)
        assertEquals("", decodedAccept?.popSignatureHex)
    }

    @Test
    fun `invite code parsing accepts npub, nostr uri, and hex`() {
        val zeroNpub = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqzqujme"
        val zeroHex = "00".repeat(32)
        assertEquals(zeroHex, InviteCodeManager.parseInviteCode(zeroNpub))
        assertEquals(zeroHex, InviteCodeManager.parseInviteCode("nostr:$zeroNpub"))
        assertEquals(zeroHex, InviteCodeManager.parseInviteCode(zeroHex.uppercase()))
        assertNull(InviteCodeManager.parseInviteCode("not a code"))
        assertNull(InviteCodeManager.parseInviteCode(""))
        assertNull(InviteCodeManager.parseInviteCode("npub1qqqq"))
    }
}
