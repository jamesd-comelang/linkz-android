package com.bitchat.android.ui.linkz

import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Plain JVM tests for the WeChat-style group icon: exact grid rows
 * per member count, first-9-by-join-order member selection, and tile
 * name/photo-key fallbacks. Synthetic Noise keys only, never real
 * user data.
 */
class LinkzGroupIconTest {

    private fun member(
        seq: Int,
        status: GroupMemberStatus = GroupMemberStatus.ACTIVE,
        nickname: String = "",
        joinedAt: Long = seq * 1000L
    ) = GroupMember(
        noiseKeyHex = "%02x".format(seq).repeat(32),
        nostrPubkeyHex = "aa".repeat(32),
        ed25519SigningKeyHex = "bb".repeat(32),
        role = if (seq == 1) GroupRole.OWNER else GroupRole.MEMBER,
        status = status,
        joinedAt = joinedAt,
        seq = seq,
        nickname = nickname
    )

    @Test
    fun gridRowsMatchWeChatTable() {
        // Defensive counts below the 3-member design minimum.
        assertEquals(emptyList<Int>(), groupIconGridRows(0))
        assertEquals(listOf(1), groupIconGridRows(1))
        assertEquals(listOf(2), groupIconGridRows(2))
        // The table: 3-4 on a 2x2 base, 5-8 on a 3x3 base, short
        // top row centered.
        assertEquals(listOf(1, 2), groupIconGridRows(3))
        assertEquals(listOf(2, 2), groupIconGridRows(4))
        assertEquals(listOf(2, 3), groupIconGridRows(5))
        assertEquals(listOf(3, 3), groupIconGridRows(6))
        assertEquals(listOf(1, 3, 3), groupIconGridRows(7))
        assertEquals(listOf(2, 3, 3), groupIconGridRows(8))
        // 9 or more locks to the full 3x3.
        assertEquals(listOf(3, 3, 3), groupIconGridRows(9))
        assertEquals(listOf(3, 3, 3), groupIconGridRows(10))
        assertEquals(listOf(3, 3, 3), groupIconGridRows(500))
    }

    @Test
    fun gridRowsSumToMemberCountUpToNine() {
        for (count in 1..9) {
            assertEquals(count, groupIconGridRows(count).sum())
        }
    }

    @Test
    fun selectsFirstNineActiveByJoinOrder() {
        // Roster stored out of order, one removed member in the
        // middle: selection is active only, seq order, capped at 9.
        val members = (12 downTo 1).map { seq ->
            member(
                seq,
                status = if (seq == 3) {
                    GroupMemberStatus.REMOVED
                } else {
                    GroupMemberStatus.ACTIVE
                }
            )
        }
        val selected = selectGroupIconMembers(members)
        assertEquals(listOf(1, 2, 4, 5, 6, 7, 8, 9, 10), selected.map { it.seq })
    }

    @Test
    fun seqBeatsJoinedAtForJoinOrder() {
        // A re-added member keeps their seq slot but gets a fresh
        // joinedAt; seq stays authoritative.
        val readded = member(seq = 2, joinedAt = 999_000L)
        val later = member(seq = 3, joinedAt = 3_000L)
        val selected = selectGroupIconMembers(listOf(later, readded, member(seq = 1)))
        assertEquals(listOf(1, 2, 3), selected.map { it.seq })
    }

    @Test
    fun tilesUseOwnNicknameForSelfAndRosterNicknameForOthers() {
        val owner = member(seq = 1, nickname = "StaleOwnerName")
        val other = member(seq = 2, nickname = "RosterName")
        val unnamed = member(seq = 3)
        val record = GroupRecord(
            groupId = "group_" + "ab".repeat(32),
            groupName = "Group Chat(3)",
            ownerNoiseKeyHex = owner.noiseKeyHex,
            members = listOf(owner, other, unnamed)
        )
        val tiles = buildGroupIconTiles(
            record = record,
            ownNoiseKeyHex = owner.noiseKeyHex,
            ownNickname = "Me",
            ownPhoto = null,
            peerPhotos = emptyMap(),
            peerProfileNicknames = emptyMap()
        )
        assertEquals(3, tiles.size)
        assertEquals("Me", tiles[0].name)
        assertEquals("RosterName", tiles[1].name)
        // No nickname anywhere: short key, never an invented name.
        assertEquals(unnamed.noiseKeyHex.take(8), tiles[2].name)
        assertNull(tiles[0].photo)
        assertNull(tiles[1].photo)
    }
}
