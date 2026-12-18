package com.bitchat.android.ui

import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Roster peer ID -> Nostr hex map behind group transcript photo/nickname
 * keying: a non-contact member's cached photo must be findable by the
 * sender pubkey stamped on their messages.
 */
class GroupMemberPhotoKeyingTest {

    private val ownerNoise = "a".repeat(64)
    private val memberNoise = "c".repeat(64)
    private val memberPubkey = "b".repeat(64)

    private fun member(
        noise: String = memberNoise,
        pubkey: String = memberPubkey,
        status: GroupMemberStatus = GroupMemberStatus.ACTIVE
    ) = GroupMember(
        noiseKeyHex = noise,
        nostrPubkeyHex = pubkey,
        ed25519SigningKeyHex = "",
        status = status
    )

    private fun record(members: List<GroupMember>) = GroupRecord(
        groupId = "group_" + "d".repeat(64),
        groupName = "Hike",
        ownerNoiseKeyHex = ownerNoise,
        members = members
    )

    // Stand-in for ContactIdentityResolver.peerIdForNoiseKeyHex.
    private fun peerId(noiseKeyHex: String): String? =
        noiseKeyHex.takeIf { it.length == 64 }?.take(16)

    @Test
    fun `active member maps peer id to nostr hex`() {
        val map = groupMemberNostrHexByPeerId(
            mapOf("g" to record(listOf(member())))
        ) { peerId(it) }
        assertEquals(memberPubkey, map[memberNoise.take(16)])
    }

    @Test
    fun `removed member and blank pubkey are excluded`() {
        val removed = member(status = GroupMemberStatus.REMOVED)
        val blank = member(noise = "e".repeat(64), pubkey = "  ")
        val map = groupMemberNostrHexByPeerId(
            mapOf("g" to record(listOf(removed, blank)))
        ) { peerId(it) }
        assertTrue(map.isEmpty())
    }

    @Test
    fun `pubkey is lowercased and unresolvable noise key skipped`() {
        val upper = member(pubkey = memberPubkey.uppercase())
        val badNoise = member(noise = "not-hex", pubkey = "f".repeat(64))
        val map = groupMemberNostrHexByPeerId(
            mapOf("g" to record(listOf(upper, badNoise)))
        ) { peerId(it) }
        assertEquals(mapOf(memberNoise.take(16) to memberPubkey), map)
    }

    @Test
    fun `member shared across groups maps once`() {
        val records = mapOf(
            "g1" to record(listOf(member())),
            "g2" to record(listOf(member()))
        )
        val map = groupMemberNostrHexByPeerId(records) { peerId(it) }
        assertEquals(1, map.size)
    }
}
