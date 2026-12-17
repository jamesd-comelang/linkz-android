package com.bitchat.android.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chat Info control payloads: validation, codec round-trips, and the
 * ordering rules receivers enforce (control sequence for owner
 * rename/notice, version per member for alias).
 */
class GroupControlPayloadsTest {

    @Test
    fun `rename payload trims and bounds the name`() {
        assertEquals("Weekend Hike", GroupRenamePayload("  Weekend Hike  ").validNameOrNull())
        assertNull(GroupRenamePayload("   ").validNameOrNull())
        assertNull(GroupRenamePayload("x".repeat(GROUP_NAME_MAX_CHARS + 1)).validNameOrNull())
        assertEquals(
            "x".repeat(GROUP_NAME_MAX_CHARS),
            GroupRenamePayload("x".repeat(GROUP_NAME_MAX_CHARS)).validNameOrNull()
        )
    }

    @Test
    fun `notice payload allows blank clear and bounds length`() {
        assertEquals("", GroupNoticePayload("  ").validTextOrNull())
        assertEquals("Meet at 9", GroupNoticePayload(" Meet at 9 ").validTextOrNull())
        assertNull(
            GroupNoticePayload("x".repeat(GROUP_NOTICE_MAX_CHARS + 1)).validTextOrNull()
        )
    }

    @Test
    fun `alias payload requires positive version and bounds length`() {
        assertEquals("Ace", GroupAliasPayload(" Ace ", 10L).validAliasOrNull())
        assertEquals("", GroupAliasPayload("", 10L).validAliasOrNull())
        assertNull(GroupAliasPayload("Ace", 0L).validAliasOrNull())
        assertNull(
            GroupAliasPayload("x".repeat(GROUP_ALIAS_MAX_CHARS + 1), 10L).validAliasOrNull()
        )
    }

    @Test
    fun `codec round trips and rejects malformed deltas`() {
        val rename = GroupRenamePayload("New Name")
        assertEquals(rename, GroupControlPayloadCodec.decodeRename(
            GroupControlPayloadCodec.encodeRename(rename)
        ))
        val notice = GroupNoticePayload("Hello all")
        assertEquals(notice, GroupControlPayloadCodec.decodeNotice(
            GroupControlPayloadCodec.encodeNotice(notice)
        ))
        val alias = GroupAliasPayload("Ace", 42L)
        assertEquals(alias, GroupControlPayloadCodec.decodeAlias(
            GroupControlPayloadCodec.encodeAlias(alias)
        ))
        assertNull(GroupControlPayloadCodec.decodeRename(null))
        assertNull(GroupControlPayloadCodec.decodeRename("not json"))
        assertNull(GroupControlPayloadCodec.decodeNotice(""))
        assertNull(GroupControlPayloadCodec.decodeAlias("{\"alias\":\"Ace\"}"))
    }

    @Test
    fun `owner control applies only in sequence order`() {
        // Newer sequence, same revision: applies.
        assertTrue(shouldApplyOwnerControl(1L, 0L, 1L, 1L))
        // Duplicate replay: dropped.
        assertFalse(shouldApplyOwnerControl(1L, 1L, 1L, 1L))
        // Stale rename after a membership change bumped both: dropped.
        assertFalse(shouldApplyOwnerControl(2L, 2L, 1L, 1L))
        // Newer sequence but older revision (forged mix): dropped.
        assertFalse(shouldApplyOwnerControl(2L, 2L, 1L, 3L))
        // After membership change, next rename applies.
        assertTrue(shouldApplyOwnerControl(2L, 2L, 2L, 3L))
    }

    @Test
    fun `alias version is monotonic and strictly newer wins`() {
        assertTrue(shouldAcceptGroupAlias(0L, 100L))
        assertTrue(shouldAcceptGroupAlias(100L, 101L))
        assertFalse(shouldAcceptGroupAlias(100L, 100L))
        assertFalse(shouldAcceptGroupAlias(100L, 99L))
        assertFalse(shouldAcceptGroupAlias(0L, 0L))
        assertEquals(101L, nextGroupAliasVersion(100L, 50L))
        assertEquals(200L, nextGroupAliasVersion(100L, 200L))
    }

    @Test
    fun `system message id is deterministic per control sequence`() {
        assertEquals(
            "group-control-group_abc-3",
            groupControlSystemMessageId("group_abc", 3L)
        )
        assertEquals(
            "Alice changed the group name to \"Hike\"",
            groupRenameSystemText("Alice", "Hike")
        )
        assertEquals("Group notice: Meet at 9", groupNoticeSystemText("Meet at 9"))
        assertEquals("Group notice cleared", groupNoticeSystemText(""))
    }

    @Test
    fun `system message carries event time not apply time`() {
        val message = groupControlSystemMessage(
            groupId = "group_abc",
            controlSequence = 3L,
            text = "Alice changed the group name to \"Hike\"",
            timestamp = java.util.Date(1_700_000_000_000L)
        )
        assertEquals(1_700_000_000_000L, message.timestamp.time)
        assertEquals("system", message.sender)
        assertEquals("group_abc", message.senderPeerID)
    }
}
