package com.bitchat.android.qa

import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRosterDelta
import com.bitchat.android.model.Moments
import com.bitchat.android.nostr.FriendRequestProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated 3-phone QA scenarios (Cruz = owner, Dave, Anon) over
 * [FakeRelay]. Each test is one manual QA script from the install
 * round, exercised against production model/codec/crypto code.
 * Seams that stay manual are listed in docs/qa-harness.md.
 */
class QaScenarioTest {

    private class World {
        val relay = FakeRelay()
        val cruz = FakePhone("Cruz", relay)
        val dave = FakePhone("Dave", relay)
        val anon = FakePhone("Anon", relay)

        fun groupOf3(): String = cruz.createGroup(listOf(dave, anon))

        fun mutual(a: FakePhone, b: FakePhone) {
            a.mutualFriends.add(b.nostrPubkeyHex)
            b.mutualFriends.add(a.nostrPubkeyHex)
            a.contacts[b.nostrPubkeyHex] = b.noiseKeyHex to b.signingKeyHex
            b.contacts[a.nostrPubkeyHex] = a.noiseKeyHex to a.signingKeyHex
        }
    }

    // ---------- scenario 5: group message round-trip ----------

    @Test
    fun groupMessageMembersDecryptRemovedMemberCannotReadNewEpoch() {
        val w = World()
        w.groupOf3()
        assertEquals(1, w.dave.currentKeyVersion)
        assertEquals(1, w.anon.currentKeyVersion)

        w.cruz.sendGroupMessage("hello group")
        assertTrue("hello group" in w.dave.groupPlaintexts)
        assertTrue("hello group" in w.anon.groupPlaintexts)

        // Remove Dave -> key rotates to v2; Dave keeps only the old key.
        w.cruz.removeMember(w.dave)
        assertEquals(2, w.anon.currentKeyVersion)
        assertEquals(1, w.dave.currentKeyVersion)
        assertFalse(w.dave.hasGroupKey(2))

        w.cruz.sendGroupMessage("after removal")
        assertTrue("after removal" in w.anon.groupPlaintexts)
        assertFalse("after removal" in w.dave.groupPlaintexts)
    }

    // ---------- scenario 1: S3 offline heal ----------

    @Test
    fun s3AnonOfflineThroughTwoRotationsHealsByPull() {
        val w = World()
        w.groupOf3()
        w.cruz.sendGroupMessage("before offline")
        assertTrue("before offline" in w.anon.groupPlaintexts)

        // Anon offline; 2 rotations (remove Dave, re-add Dave).
        w.anon.online = false
        w.cruz.removeMember(w.dave)
        w.cruz.readdMember(w.dave)
        assertEquals(3, w.cruz.currentKeyVersion)
        assertEquals(1, w.anon.currentKeyVersion)

        w.cruz.sendGroupMessage("while anon offline")
        assertFalse("while anon offline" in w.anon.groupPlaintexts)

        // Reconnect: broadcast replay lands the deltas (roster heals)
        // and the v3 message, but the bundle DMs never landed, so the
        // key is still v1 and the message stays unreadable.
        w.anon.online = true
        assertEquals(3L, w.anon.groupRecord!!.rosterRevision)
        assertEquals(1, w.anon.currentKeyVersion)
        assertFalse("while anon offline" in w.anon.groupPlaintexts)

        // S3 pull: owner serves bundle + snapshot; Anon is current.
        w.anon.pullGroup()
        assertEquals(3, w.anon.currentKeyVersion)
        assertTrue(w.anon.hasGroupKey(3))
        // Bundle carries the current key only: Anon never receives v2,
        // and retention prunes the expired v1.
        assertFalse(w.anon.hasGroupKey(2))
        assertFalse(w.anon.hasGroupKey(1))

        w.cruz.sendGroupMessage("after heal")
        assertTrue("after heal" in w.anon.groupPlaintexts)
        assertTrue("after heal" in w.dave.groupPlaintexts)
    }

    @Test
    fun s3RemovedMemberPullGetsNothing() {
        val w = World()
        w.groupOf3()
        w.cruz.removeMember(w.dave)
        assertEquals(2, w.cruz.currentKeyVersion)

        // Dave's local record still lists him active (he never got the
        // bundle), so his pull chain runs — the responder's roster
        // check must deny him and send no bundle.
        val daveKeyBefore = w.dave.currentKeyVersion
        w.dave.pullGroup()
        assertEquals(daveKeyBefore, w.dave.currentKeyVersion)
        assertTrue(w.cruz.log.any { it.contains("pull denied") })

        w.cruz.sendGroupMessage("members only")
        assertFalse("members only" in w.dave.groupPlaintexts)
    }

    @Test
    fun s3AlreadyCurrentPullEndsWithAck() {
        val w = World()
        w.groupOf3()
        w.dave.pullGroup()
        assertEquals(1, w.dave.currentKeyVersion)
        assertTrue(w.dave.log.any { it.contains("pull ack") })
    }

    // ---------- scenario 2: S4 remove / re-add ----------

    @Test
    fun s4RemoveReaddDeltasApplyDuplicateIsNoOp() {
        val w = World()
        w.groupOf3()

        w.cruz.removeMember(w.anon)
        assertEquals(
            GroupMemberStatus.REMOVED,
            w.dave.groupRecord!!.memberForNoiseKey(w.anon.noiseKeyHex)!!.status
        )
        assertEquals(2L, w.dave.groupRecord!!.rosterRevision)

        // Duplicate redelivery of the same delta: no-op, no pull.
        val deltaEvent = w.relay.events(GROUP_BROADCAST_KIND)
            .last { it.content.startsWith("{") }
        val revisionBefore = w.dave.groupRecord!!.rosterRevision
        w.relay.redeliver(w.dave, deltaEvent)
        assertEquals(revisionBefore, w.dave.groupRecord!!.rosterRevision)
        assertFalse(w.dave.lastRosterOutcomeNeedsPull)

        w.cruz.readdMember(w.anon)
        assertEquals(
            GroupMemberStatus.ACTIVE,
            w.dave.groupRecord!!.memberForNoiseKey(w.anon.noiseKeyHex)!!.status
        )
        assertEquals(3, w.anon.currentKeyVersion)

        w.cruz.sendGroupMessage("welcome back")
        assertTrue("welcome back" in w.anon.groupPlaintexts)
    }

    @Test
    fun s4WrongHashDeltaRejectedThenSnapshotHeals() {
        val w = World()
        val groupId = w.groupOf3()
        val daveRecord = w.dave.groupRecord!!

        // Owner-signed delta whose previous hash does not match Dave's
        // roster: signature verifies, roster logic must reject + pull.
        val forged = GroupControlEvent(
            action = GroupControlEvent.ACTION_ROSTER_DELTA,
            groupId = groupId,
            ownerEpoch = 1,
            ownerIdentity = w.cruz.noiseKeyHex,
            rosterRevision = daveRecord.rosterRevision + 1,
            controlSequence = daveRecord.controlSequence + 1,
            previousRosterHash = "0".repeat(64),
            resultingRosterHash = "1".repeat(64),
            currentKeyVersion = 2,
            deltaJson = GroupChat.encodeRosterDelta(GroupRosterDelta())
        ).withSignature { w.cruz.sign(it) }!!
        w.relay.publish(
            GROUP_BROADCAST_KIND, w.cruz.nostrPubkeyHex,
            mapOf("d" to listOf(groupId)),
            GroupChat.encodeControlEvent(forged)
        )
        assertEquals(1L, w.dave.groupRecord!!.rosterRevision)
        assertTrue(w.dave.lastRosterOutcomeNeedsPull)

        // A real membership change + pull heals Dave to current.
        w.cruz.removeMember(w.anon)
        w.dave.pullGroup()
        assertEquals(w.cruz.groupRecord!!.rosterRevision, w.dave.groupRecord!!.rosterRevision)
        assertEquals(w.cruz.currentKeyVersion, w.dave.currentKeyVersion)
    }

    @Test
    fun corruptGzipJoinPayloadRejectedStateUnchanged() {
        val w = World()
        w.groupOf3()
        // Owner-crafted gzip join payload with one flipped char in
        // the encoded body: codec must reject, Dave's state unchanged.
        val genuine = w.cruz.currentJoinDmContent()
        val mid = genuine.length / 2
        val corrupt = genuine.substring(0, mid) +
            (if (genuine[mid] == 'A') 'B' else 'A') + genuine.substring(mid + 1)
        w.cruz.dmRaw(w.dave, corrupt)
        assertEquals(1, w.dave.currentKeyVersion)
        assertEquals(1L, w.dave.groupRecord!!.rosterRevision)
        assertTrue(w.dave.log.any { it.contains("malformed/corrupt") })
    }

    // ---------- scenario 3: S5 friend exchange ----------

    @Test
    fun s5FriendExchangeVerifiesBothDirections() {
        val w = World()
        w.cruz.sendFriendRequest(w.dave, "req-qa-1")

        // Both sides stored the contact with the signing key, and both
        // X25519 challenges verified (one per direction).
        assertEquals(w.dave.signingKeyHex, w.cruz.contacts[w.dave.nostrPubkeyHex]?.second)
        assertEquals(w.cruz.signingKeyHex, w.dave.contacts[w.cruz.nostrPubkeyHex]?.second)
        assertEquals(1, w.cruz.identityProofsVerified)
        assertEquals(1, w.dave.identityProofsVerified)
    }

    @Test
    fun s5TamperedPopRejected() {
        val w = World()
        // Capture a genuine request, flip one signature hex char, deliver.
        val relay2 = FakeRelay()
        val sender = FakePhone("Sender", relay2)
        val sink = FakePhone("Sink", relay2)
        sender.sendFriendRequest(sink, "req-qa-2")
        val genuine = relay2.events(DM_KIND).first().content
        val payload = FriendRequestProtocol.decodeRequest(genuine)!!
        val tamperedPop = payload.popSignatureHex.dropLast(1) +
            if (payload.popSignatureHex.endsWith("0")) "1" else "0"
        val tampered = FriendRequestProtocol.encodeRequest(
            payload.copy(popSignatureHex = tamperedPop)
        )

        w.relay.publish(
            DM_KIND, sender.nostrPubkeyHex,
            mapOf("p" to listOf(w.dave.nostrPubkeyHex)), tampered
        )
        assertNull(w.dave.contacts[sender.nostrPubkeyHex])
        assertTrue(w.dave.log.any { it.contains("PoP invalid") })
    }

    @Test
    fun s5LegacyRequestWithoutSigningFieldsAccepted() {
        val w = World()
        // Old-build wire format: no fromSigningKey / popSignature fields.
        val legacyJson = """{"v":1,"requestId":"req-legacy","fromNpub":"${w.anon.nostrPubkeyHex}",""" +
            """"fromNickname":"Anon","fromNoiseKey":"${w.anon.noiseKeyHex}",""" +
            """"greeting":"hi","createdAt":1700000000000}"""
        w.relay.publish(
            DM_KIND, w.anon.nostrPubkeyHex,
            mapOf("p" to listOf(w.dave.nostrPubkeyHex)),
            FriendRequestProtocol.REQUEST_PREFIX + legacyJson
        )
        val contact = w.dave.contacts[w.anon.nostrPubkeyHex]
        assertNotNull(contact)
        assertEquals("", contact!!.second) // no known signing key (legacy limit)
    }

    @Test
    fun s5ChallengeResponseReplayRejected() {
        val w = World()
        w.cruz.sendFriendRequest(w.dave, "req-qa-3")
        assertEquals(1, w.cruz.identityProofsVerified)

        // Replay Dave's genuine response DM to Cruz: challenge already
        // consumed, so it must not verify a second time.
        val response = w.relay.events(DM_KIND)
            .first { it.content.startsWith("linkz-identity-pop-response:") }
        w.relay.redeliver(w.cruz, response)
        assertEquals(1, w.cruz.identityProofsVerified)
        assertTrue(w.cruz.log.any { it.contains("verified=false") })
    }

    // ---------- scenario 4: Moments ----------

    @Test
    fun momentsMutualFriendReadsNonMutualDenied() {
        val w = World()
        w.mutual(w.cruz, w.dave)
        // Anon is not a mutual friend of Cruz.

        val post = w.cruz.postMoment("first moment")
        assertEquals("first moment", w.dave.momentsFeed[post.id])
        assertNull(w.anon.momentsFeed[post.id]) // locked, grant denied
        assertTrue(w.cruz.momentsGrantsSent >= 1)
        assertTrue(w.cruz.momentsGrantsDenied >= 1)
    }

    @Test
    fun momentsBlockedMutualAndHideFromDenied() {
        val w = World()
        w.mutual(w.cruz, w.dave)
        w.mutual(w.cruz, w.anon)

        // Block Anon by Noise fingerprint (production block-list keying).
        w.cruz.blockedFingerprints.add(Moments.fingerprintHex(w.anon.noiseKeyHex)!!)
        val post1 = w.cruz.postMoment("not for anon")
        assertEquals("not for anon", w.dave.momentsFeed[post1.id])
        assertNull(w.anon.momentsFeed[post1.id])

        // 不让他看 Dave + rotate: new post locked for Dave, old stays readable.
        w.cruz.hideFromPubkeys.add(w.dave.nostrPubkeyHex)
        w.cruz.rotateMomentsKey()
        val post2 = w.cruz.postMoment("after hide")
        assertNull(w.dave.momentsFeed[post2.id])
        assertEquals("not for anon", w.dave.momentsFeed[post1.id])
    }

    @Test
    fun momentsLikeCommentUnderCommenterKeyAndDeleteHides() {
        val w = World()
        w.mutual(w.cruz, w.dave)

        val post = w.cruz.postMoment("like me")
        assertEquals("like me", w.dave.momentsFeed[post.id])

        // Dave's like/comment encrypt under Dave's key; Cruz is mutual,
        // requests and is granted Dave's key, then reads them.
        w.dave.interactMoment(post.id, "like")
        w.dave.interactMoment(post.id, "comment", "nice")
        assertTrue(w.cruz.momentsInteractions.any { it.startsWith("like:") })
        assertTrue(w.cruz.momentsInteractions.any { it == "comment:nice@${post.id}" })

        w.cruz.deleteMoment(post.id)
        assertFalse(post.id in w.dave.momentsFeed)
    }

    @Test
    fun momentsManifestDiffDetectsMissingAndRepublishHeals() {
        val w = World()
        w.mutual(w.cruz, w.dave)
        val post1 = w.cruz.postMoment("kept")
        assertEquals("kept", w.dave.momentsFeed[post1.id])

        // Relay loses post2 before Dave ever sees it.
        w.dave.online = false
        val post2 = w.cruz.postMoment("lost by relay")
        w.relay.forget(post2.id)
        w.dave.online = true
        assertFalse("lost by relay" in w.dave.momentsFeed.values)

        // Manifest diff flags the gap; Dave asks, Cruz re-publishes.
        w.cruz.publishManifest()
        assertTrue(w.dave.log.any { it.contains("manifest diff missing=1") })
        assertTrue("lost by relay" in w.dave.momentsFeed.values)
    }
}
