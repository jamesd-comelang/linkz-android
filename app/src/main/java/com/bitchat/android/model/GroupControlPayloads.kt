package com.bitchat.android.model

import com.google.gson.Gson
import java.util.Date

/**
 * Chat Info control-event payloads (2026-12-15): group rename, group
 * notice, and per-member alias, following WeChat behaviour.
 *
 * Rename and notice are owner-only in Linkz (WeChat lets any member
 * rename a group of at most 100; Linkz roles are owner-only today, so
 * rename stays owner-only — a recorded divergence). They ride the
 * owner-signed control-event machinery the group icon uses
 * ([GroupControlEvent.ACTION_RENAME] / [GroupControlEvent.ACTION_ANNOUNCE]):
 * Ed25519-signed by the owner, encrypted under the group key, applied
 * by receivers in control-sequence order.
 *
 * Alias （群昵称） is set by each member for themself and syncs to the
 * group. It rides [GroupControlEvent.ACTION_ALIAS] authenticated the
 * same way a group message is — Nostr event signature matched to an
 * ACTIVE roster entry plus the group-key envelope with the sender as
 * AAD. Since S5 the event is also Ed25519-signed by the member;
 * receivers require that signature when the sender's roster entry
 * carries the PoP-verified signing key, and keep message-style
 * authentication for legacy entries without one. Aliases are display
 * only and live in a local per-group store, never in the
 * owner-authoritative roster.
 *
 * This file is pure payload/acceptance logic in `model/`
 * (wear-shared): pure Kotlin + Gson only. Transport and storage live
 * in services; authentication lives in `nostr/GroupMessageHandler`.
 */

/** Max group notice length. WeChat's limit is not published; this bounds the broadcast. */
const val GROUP_NOTICE_MAX_CHARS: Int = 2_000

/** Max per-group alias length, matching the nickname scale. */
const val GROUP_ALIAS_MAX_CHARS: Int = 64

/** Rename delta: the new shared group name. */
data class GroupRenamePayload(
    val name: String
) {
    /** Trimmed name when valid (non-blank, within the group-name cap), else null. */
    fun validNameOrNull(): String? =
        name.trim().takeIf { it.isNotEmpty() && it.length <= GROUP_NAME_MAX_CHARS }
}

/** Notice delta: the new announcement text. Blank clears the notice. */
data class GroupNoticePayload(
    val text: String
) {
    /** Trimmed text when within the cap (blank = clear), else null. */
    fun validTextOrNull(): String? =
        text.trim().takeIf { it.length <= GROUP_NOTICE_MAX_CHARS }
}

/**
 * Alias delta: the sender's per-group alias. Blank clears it.
 * [version] is monotonic per member (epoch seconds, floored at
 * last-sent + 1 like the icon version) so a stale relay replay never
 * rolls an alias back.
 */
data class GroupAliasPayload(
    val alias: String,
    val version: Long
) {
    /** Trimmed alias when valid (blank = clear), else null. */
    fun validAliasOrNull(): String? =
        if (version <= 0L) null
        else alias.trim().takeIf { it.length <= GROUP_ALIAS_MAX_CHARS }
}

object GroupControlPayloadCodec {
    private val gson = Gson()

    fun encodeRename(payload: GroupRenamePayload): String = gson.toJson(payload)

    fun decodeRename(json: String?): GroupRenamePayload? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, GroupRenamePayload::class.java)
                ?.takeIf { it.validNameOrNull() != null }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeNotice(payload: GroupNoticePayload): String = gson.toJson(payload)

    fun decodeNotice(json: String?): GroupNoticePayload? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, GroupNoticePayload::class.java)
                ?.takeIf { it.validTextOrNull() != null }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeAlias(payload: GroupAliasPayload): String = gson.toJson(payload)

    fun decodeAlias(json: String?): GroupAliasPayload? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, GroupAliasPayload::class.java)
                ?.takeIf { it.validAliasOrNull() != null }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Owner-control acceptance (rename/notice): the event must carry a
 * control sequence strictly newer than the record's and a roster
 * revision at least the record's. Membership changes bump both, so a
 * rename replayed after a later membership snapshot is stale and
 * dropped; a rename the member missed while offline heals from the
 * next snapshot, whose record already carries the new name/notice.
 */
fun shouldApplyOwnerControl(
    recordRosterRevision: Long,
    recordControlSequence: Long,
    eventRosterRevision: Long,
    eventControlSequence: Long
): Boolean =
    eventControlSequence > recordControlSequence &&
        eventRosterRevision >= recordRosterRevision

/** Alias acceptance: strictly newer version wins, per member. */
fun shouldAcceptGroupAlias(storedVersion: Long, incomingVersion: Long): Boolean =
    incomingVersion > storedVersion && incomingVersion > 0L

/** Next alias version: epoch seconds floored at last-sent + 1 (monotonic). */
fun nextGroupAliasVersion(lastSentVersion: Long, nowEpochSeconds: Long): Long =
    maxOf(lastSentVersion + 1, nowEpochSeconds)

/**
 * Deterministic ID for the local system message an applied owner
 * rename/notice posts. Owner and members derive the same ID from the
 * control sequence, so a replayed event can never post it twice.
 */
fun groupControlSystemMessageId(groupId: String, controlSequence: Long): String =
    "group-control-$groupId-$controlSequence"

/** WeChat-style rename notice: "X changed the group name to Y". */
fun groupRenameSystemText(ownerDisplayName: String, newName: String): String =
    "$ownerDisplayName changed the group name to \"$newName\""

/** WeChat-style notice announcement; blank text means the notice was cleared. */
fun groupNoticeSystemText(noticeText: String): String =
    if (noticeText.isBlank()) {
        "Group notice cleared"
    } else {
        "Group notice: $noticeText"
    }

/**
 * The local-only system message for an applied owner control event.
 * [timestamp] is the control event's own time (the owner's send time),
 * not apply time: a member who was offline backfills the rename among
 * the history it belongs to instead of at reconnect time. The owner
 * posting its own change passes the default, now.
 */
fun groupControlSystemMessage(
    groupId: String,
    controlSequence: Long,
    text: String,
    timestamp: Date = Date()
): BitchatMessage = BitchatMessage(
    id = groupControlSystemMessageId(groupId, controlSequence),
    sender = "system",
    content = text,
    timestamp = timestamp,
    isRelay = false,
    isPrivate = true,
    senderPeerID = groupId
)
