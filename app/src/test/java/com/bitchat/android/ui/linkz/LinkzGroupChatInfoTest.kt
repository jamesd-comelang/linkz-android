package com.bitchat.android.ui.linkz

import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests for the Chat Info screen's pure helpers: member
 * display-name precedence and the remove-mode rule. Synthetic Noise
 * keys only, never real user data.
 */
class LinkzGroupChatInfoTest {

    private fun member(
        noiseKeyHex: String,
        role: GroupRole = GroupRole.MEMBER,
        status: GroupMemberStatus = GroupMemberStatus.ACTIVE,
        nickname: String = ""
    ) = GroupMember(
        noiseKeyHex = noiseKeyHex,
        nostrPubkeyHex = "aa".repeat(32),
        ed25519SigningKeyHex = "bb".repeat(32),
        role = role,
        status = status,
        nickname = nickname
    )

    @Test
    fun ownerSeesOwnNickname() {
        val owner = member("11".repeat(32), role = GroupRole.OWNER)
        assertEquals(
            "James Ding",
            groupMemberDisplayName(owner, true, "James Ding", "Remark", "Peer")
        )
    }

    @Test
    fun ownerWithoutNicknameFallsBackToKeyPrefix() {
        val owner = member("11".repeat(32), role = GroupRole.OWNER)
        assertEquals(
            "11111111",
            groupMemberDisplayName(owner, true, "", "Remark", "Peer")
        )
    }

    @Test
    fun memberNamePrefersFavoriteOverPeerNickname() {
        val other = member("22".repeat(32))
        assertEquals(
            "Remark",
            groupMemberDisplayName(other, false, "James Ding", "Remark", "Peer")
        )
    }

    @Test
    fun memberNameFallsBackToPeerNicknameThenKeyPrefix() {
        val other = member("22".repeat(32))
        assertEquals(
            "Peer",
            groupMemberDisplayName(other, false, "James Ding", null, "Peer")
        )
        assertEquals(
            "22222222",
            groupMemberDisplayName(other, false, "James Ding", null, null)
        )
    }

    @Test
    fun memberNameFallsBackToRosterNicknameBeforeKeyPrefix() {
        // A member who is not your contact: no favorite, no peer
        // nickname, but the owner synced their name in the roster.
        val other = member("22".repeat(32), nickname = "Synced Name")
        assertEquals(
            "Synced Name",
            groupMemberDisplayName(other, false, "Me", null, null)
        )
        // Local knowledge still wins over the synced name.
        assertEquals(
            "Remark",
            groupMemberDisplayName(other, false, "Me", "Remark", null)
        )
        assertEquals(
            "Peer",
            groupMemberDisplayName(other, false, "Me", null, "Peer")
        )
    }

    @Test
    fun removableOnlyForOwnerInRemoveModeOnActiveNonOwner() {
        val other = member("22".repeat(32))
        val owner = member("11".repeat(32), role = GroupRole.OWNER)
        val removed = member("33".repeat(32), status = GroupMemberStatus.REMOVED)

        assertTrue(groupMemberIsRemovable(other, true, true))
        assertFalse(groupMemberIsRemovable(owner, true, true))
        assertFalse(groupMemberIsRemovable(other, false, true))
        assertFalse(groupMemberIsRemovable(other, true, false))
        assertFalse(groupMemberIsRemovable(removed, true, true))
    }
}
