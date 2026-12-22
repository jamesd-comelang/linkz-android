package com.bitchat.android.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsTest {
    private val author = "a".repeat(64)

    @Test fun postSealOpenRoundtrip() {
        val key = Moments.freshKey()
        val payload = MomentsPostPayload("hello moments", 1234)
        val wire = Moments.seal(key, author, MomentsEventType.POST, Moments.encodePost(payload))
        val opened = Moments.open(key, author, MomentsEventType.POST, wire)
        assertEquals(payload, Moments.decodePost(opened!!))
    }

    @Test fun wrongKeyFailsClosed() {
        val wire = Moments.seal(Moments.freshKey(), author, MomentsEventType.POST, "{}")
        assertNull(Moments.open(Moments.freshKey(), author, MomentsEventType.POST, wire))
    }

    @Test fun retaggedAuthorOrTypeFails() {
        val key = Moments.freshKey()
        val wire = Moments.seal(key, author, MomentsEventType.POST, "{}")
        assertNull(Moments.open(key, "b".repeat(64), MomentsEventType.POST, wire))
        assertNull(Moments.open(key, author, MomentsEventType.COMMENT, wire))
    }

    @Test fun paddingBucketsHideExactLength() {
        val key = Moments.freshKey()
        val short = Moments.seal(key, author, MomentsEventType.POST,
            Moments.encodePost(MomentsPostPayload("hi", 1)))
        val longer = Moments.seal(key, author, MomentsEventType.POST,
            Moments.encodePost(MomentsPostPayload("x".repeat(100), 1)))
        assertEquals(short.length, longer.length)
    }

    @Test fun keyIdStableAndDistinct() {
        val key = Moments.freshKey()
        assertEquals(Moments.keyId(key), Moments.keyId(key.copyOf()))
        assertEquals(8, Moments.keyId(key).length)
        assertNotEquals(Moments.keyId(key), Moments.keyId(Moments.freshKey()))
    }

    @Test fun manifestDiffNamesMissingAndTombstoned() {
        val manifest = MomentsManifestPayload(3, listOf(
            MomentsManifestEntry("p1", 300), MomentsManifestEntry("p2", 200),
            MomentsManifestEntry("p3", 100, tombstoned = true)))
        val diff = Moments.diffManifest(setOf("p1", "p3"), manifest)
        assertEquals(listOf("p2"), diff.missingPostIds)
        assertEquals(listOf("p3"), diff.tombstonedPostIds)
        assertFalse(diff.complete)
        assertTrue(Moments.diffManifest(setOf("p1", "p2"), manifest).complete)
    }

    @Test fun manifestHashChangesWithEntries() {
        val a = MomentsManifestPayload(1, listOf(MomentsManifestEntry("p1", 1)))
        val b = MomentsManifestPayload(2, listOf(
            MomentsManifestEntry("p1", 1, tombstoned = true)))
        assertNotEquals(a.hash(), b.hash())
    }

    @Test fun grantAuthorization() {
        assertTrue(Moments.canGrantKey(true, false, false, false))
        assertFalse(Moments.canGrantKey(false, false, false, false)) // stranger
        assertFalse(Moments.canGrantKey(true, true, false, false))   // blocked
        assertFalse(Moments.canGrantKey(true, false, true, false))   // 不让他看
        assertFalse(Moments.canGrantKey(true, false, false, true))   // 仅聊天
    }

    @Test fun blockedMutualFriendDeniedKey() {
        // Block list is Noise-fingerprint keyed; request arrives by
        // Nostr pubkey. Blocked mutual favorite must not get new key.
        val requester = "d".repeat(64)
        val noiseHex = "11".repeat(32)
        val fingerprint = Moments.fingerprintHex(noiseHex)!!
        assertTrue(Moments.isBlockedRequester(
            requester, emptySet(), setOf(fingerprint), listOf(noiseHex)))
        assertFalse(Moments.canGrantKey(
            isMutualFriend = true,
            isBlocked = Moments.isBlockedRequester(
                requester, emptySet(), setOf(fingerprint), listOf(noiseHex)),
            hideFromThem = false, chatOnly = false))
        // Geohash pubkey block also denies, case-insensitive.
        assertTrue(Moments.isBlockedRequester(
            requester, setOf(requester.uppercase()), emptySet(), emptyList()))
        // Unblocked friend with known noise key passes.
        assertFalse(Moments.isBlockedRequester(
            requester, emptySet(), setOf("e".repeat(64)), listOf(noiseHex)))
        // Malformed noise key never matches.
        assertFalse(Moments.isBlockedRequester(
            requester, emptySet(), setOf(fingerprint), listOf("not-hex")))
        assertNull(Moments.fingerprintHex("zz"))
    }

    @Test fun mutualCommentVisibilityIsCryptographic() {
        // Dave and Anon both comment on Cruz's post, each under own key.
        // Cruz holds both keys; Dave holds only his own -> cannot read Anon's.
        val daveKey = Moments.freshKey(); val anonKey = Moments.freshKey()
        val anonComment = Moments.seal(anonKey, "c".repeat(64),
            MomentsEventType.COMMENT,
            Moments.encodeInteraction(MomentsInteractionPayload("comment", "hi", "", 1)))
        assertNull(Moments.open(daveKey, "c".repeat(64),
            MomentsEventType.COMMENT, anonComment))
        assertTrue(Moments.open(anonKey, "c".repeat(64),
            MomentsEventType.COMMENT, anonComment) != null)
    }

    @Test fun dmCodecsRoundtripAndRejectForeign() {
        val req = MomentsKeyRequest(listOf("abcd1234", "ef567890"))
        assertEquals(req, Moments.decodeKeyRequest(Moments.encodeKeyRequest(req)))
        assertNull(Moments.decodeKeyRequest("hello"))
        val grant = MomentsKeyGrant(mapOf("abcd1234" to Moments.b64(Moments.freshKey())))
        assertEquals(grant, Moments.decodeKeyGrant(Moments.encodeKeyGrant(grant)))
        val repub = MomentsRepublishRequest(listOf("p1"))
        assertEquals(repub, Moments.decodeRepublishRequest(
            Moments.encodeRepublishRequest(repub)))
    }

    @Test fun rateLimiterWindow() {
        val limiter = MomentsRateLimiter(1, 3600_000)
        assertTrue(limiter.tryAcquire("peer", 0))
        assertFalse(limiter.tryAcquire("peer", 1000))
        assertTrue(limiter.tryAcquire("other", 1000))
        assertTrue(limiter.tryAcquire("peer", 3600_001))
    }

    @Test fun tombstoneCodec() {
        val t = MomentsTombstonePayload("post1", 42)
        assertEquals(t, Moments.decodeTombstone(Moments.encodeTombstone(t)))
    }
}
