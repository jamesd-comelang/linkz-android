package com.bitchat.android.model

import java.util.Date

/**
 * WeChat-style join system message for group chat.
 *
 * WeChat shows a group in the Chats list the moment you join because the
 * add itself posts a system message ("X invited Y to the group chat"),
 * and the Chats list is built from conversations that have messages.
 * Linkz builds its Chats rows the same way
 * (buildConversationSummaries), so a joined group with no messages is
 * invisible until this local-only notice creates the row.
 *
 * Local only, never sent on the wire: the creator posts theirs at
 * creation, each invitee posts theirs on first bundle consume. The
 * deterministic ID is the dedup key — AppStateStore drops a second
 * insert with the same ID (persistently, across restarts), so a bundle
 * re-consumed on two transports at once can never post the notice twice.
 */
fun groupJoinMessageId(groupId: String): String = "group-join-$groupId"

/** Creator side: "You invited Alice to the group chat" / "You invited Alice, Bob to the group chat". */
fun creatorJoinMessageText(invitedNames: List<String>): String =
    "You invited ${invitedNames.joinToString(", ")} to the group chat"

/** Invitee side: "Alice invited you to the group chat". */
fun inviteeJoinMessageText(ownerDisplayName: String): String =
    "$ownerDisplayName invited you to the group chat"

/**
 * The local-only system message for [groupId] with [text].
 * Stamped at consume time: no event time is known for a bundle
 * consume, so after offline backfill this notice can sit after
 * history that predates the join. Accepted limit.
 */
fun groupJoinSystemMessage(groupId: String, text: String): BitchatMessage = BitchatMessage(
    id = groupJoinMessageId(groupId),
    sender = "system",
    content = text,
    timestamp = Date(),
    isRelay = false,
    isPrivate = true,
    senderPeerID = groupId
)
