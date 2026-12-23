package com.bitchat.android.model

import com.google.gson.Gson

/**
 * Group pull recovery (S3, user decisions 2026-12-15): a member who
 * missed a bundle push asks for the current bundle + roster snapshot by
 * pairwise DM instead of staying deaf until the next membership change.
 *
 * Responder order is the owner's call: owner first, then any other
 * member in fixed roster order (`seq`). "Online" cannot be known in
 * advance, so the requester tries responders sequentially with a
 * per-attempt timeout and moves on when no bundle lands.
 *
 * The response is the full current bundle + snapshot from the owner
 * (gzip above the snapshot-push threshold); a non-owner relays its
 * stored owner-signed payload, which in a large group may be
 * bundle-only. The bundle is owner-signed; a
 * non-owner responder can only relay the owner-signed bytes it stored
 * when the bundle reached it — it cannot mint a version. The bundle
 * carries the current key only, so a late joiner (or a member offline
 * through 2 rotations) never receives a pre-join / expired key; the
 * 2-key retention rule (current + previous) is unchanged.
 *
 * Pure Kotlin + Gson, no Android types: `model/` is in the wear
 * includes, so this file must stay wear-safe.
 */

/** DM content prefix for a group pull request. A DM whose content starts with this is a request, not a chat message. */
const val GROUP_PULL_DM_PREFIX: String = "linkz-group-pull-v1:"

/**
 * Per-responder attempt timeout. A gift-wrap round trip through a relay
 * is seconds when the responder is online; an offline responder never
 * answers at all. 45s is long enough for a slow relay / Tor circuit and
 * short enough that walking a few responders still heals within minutes.
 */
const val GROUP_PULL_ATTEMPT_TIMEOUT_MS: Long = 45_000L

/**
 * Minimum gap between pull chains for one group. A chain already walks
 * every responder; re-running it more often than this only spams DMs at
 * members who are offline or on an old build.
 */
const val GROUP_PULL_CHAIN_COOLDOWN_MS: Long = 5 * 60_000L

/**
 * Open / app-start / relay-reconnect heal threshold: pull when the last
 * advancing bundle sync is older than this (or a newer key version was
 * seen since that sync). A member cannot know it is stale while idle,
 * so this is the periodic safety net for a missed rotation — the
 * 2026-12-16 live test showed 24h is far too long: an equal-revision
 * nickname re-push refreshed the sync clock, the gate stayed closed,
 * and a message sent during 2 missed rotations never backfilled. 1h
 * bounds the owner's DM load (with the 5-min chain cooldown and the
 * already-current ack ending most chains at the first responder)
 * while healing within the hour. [lastSyncMs] only advances on a
 * version/revision advance, never on an equal-revision re-push.
 */
const val GROUP_PULL_STALE_SYNC_MS: Long = 60 * 60_000L

/**
 * DM content prefix for a pull already-current ack. When a responder
 * holds nothing newer than the requester, it answers with this small
 * ack instead of silence, so the requester's chain ends at the first
 * responder instead of timing out on every member. Old clients do not
 * know the prefix and render it as a chat message — but an old client
 * never sends a pull request in the first place, and a new requester
 * asking an old responder simply gets silence and walks on, as before.
 */
const val GROUP_PULL_ACK_DM_PREFIX: String = "linkz-group-pull-ack-v1:"

/**
 * Minimum gap between bundle responses to the same requester for the
 * same group. The bundle is a few KB; this bounds a spamming (but
 * authorized) member to a trickle without blocking a genuine retry.
 */
const val GROUP_PULL_RESPONSE_MIN_INTERVAL_MS: Long = 2 * 60_000L

/**
 * One pull request, DM-carried. [knownKeyVersion] / [knownRosterRevision]
 * are what the requester already holds, so the responder can tell
 * "requester is behind" from "requester is already current" and from
 * "responder is the one behind".
 */
data class GroupPullRequest(
    val groupId: String,
    val knownKeyVersion: Int,
    val knownRosterRevision: Long,
    val requestedAtMs: Long = 0L,
    val protocolVersion: Int = GROUP_PROTOCOL_VERSION
) {
    /** Structural validity only; authorization is the responder's roster check. */
    fun isWellFormed(): Boolean =
        GroupChat.isValidGroupId(groupId) &&
            knownKeyVersion in 0..1_000_000 &&
            knownRosterRevision in 0..1_000_000_000L &&
            requestedAtMs >= 0L &&
            protocolVersion >= 1
}

object GroupPullCodec {
    private val gson = Gson()

    fun encode(request: GroupPullRequest): String = gson.toJson(request)

    /** Parse a pull request; null on anything malformed. Never throws. */
    fun decode(json: String?): GroupPullRequest? {
        if (json.isNullOrBlank()) return null
        val request = try {
            gson.fromJson(json, GroupPullRequest::class.java)
        } catch (_: Exception) {
            null
        } ?: return null
        // Gson absent-field trap: a missing groupId decodes as null.
        @Suppress("SENSELESS_COMPARISON")
        if (request.groupId == null) return null
        return request.takeIf { it.isWellFormed() }
    }
}

/**
 * Already-current ack, DM-carried: the responder's current key version
 * and roster revision. The requester ends its chain when an ack from an
 * ACTIVE roster member shows nothing newer than it already holds. A
 * forged ack can only end a chain early (the next trigger retries);
 * it carries no key material and grants nothing.
 */
data class GroupPullAck(
    val groupId: String,
    val keyVersion: Int,
    val rosterRevision: Long,
    val protocolVersion: Int = GROUP_PROTOCOL_VERSION
) {
    fun isWellFormed(): Boolean =
        GroupChat.isValidGroupId(groupId) &&
            keyVersion in 0..1_000_000 &&
            rosterRevision in 0..1_000_000_000L &&
            protocolVersion >= 1
}

object GroupPullAckCodec {
    private val gson = Gson()

    fun encode(ack: GroupPullAck): String = gson.toJson(ack)

    /** Parse a pull ack; null on anything malformed. Never throws. */
    fun decode(json: String?): GroupPullAck? {
        if (json.isNullOrBlank()) return null
        val ack = try {
            gson.fromJson(json, GroupPullAck::class.java)
        } catch (_: Exception) {
            null
        } ?: return null
        @Suppress("SENSELESS_COMPARISON")
        if (ack.groupId == null) return null
        return ack.takeIf { it.isWellFormed() }
    }
}

/**
 * DM content that carries a group pull request. Implemented by
 * `services/GroupKeyManager`; both DM receive paths consult it next to
 * the bundle consumer. Same contract: true when the content carried the
 * pull prefix (valid or not), so it never reaches the DM transcript.
 * Old clients do not know the prefix and render the DM as a chat
 * message — a stated limit of asking an old-build member.
 */
fun interface GroupPullRequestConsumer {
    fun tryConsumePullRequest(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean
}

/**
 * Responders to try, in the owner's decided order: the owner first,
 * then the remaining ACTIVE members in fixed roster order (`seq`,
 * ties broken by Noise key for determinism). Self is skipped, as is
 * anyone without a known Nostr pubkey (the request rides a DM; there
 * is no address to send it to). REMOVED/LEFT tombstones never serve.
 */
fun groupPullResponderOrder(record: GroupRecord, ownNoiseKeyHex: String?): List<GroupMember> {
    val candidates = record.activeMembers().filter { member ->
        member.nostrPubkeyHex.isNotBlank() &&
            !member.noiseKeyHex.equals(ownNoiseKeyHex, ignoreCase = true)
    }
    val owner = candidates.firstOrNull {
        it.noiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true)
    }
    val rest = candidates
        .filter { it !== owner }
        .sortedWith(compareBy({ it.seq }, { it.noiseKeyHex.lowercase() }))
    return listOfNotNull(owner) + rest
}

/** Why a pull request was or was not answered. Logged by the responder; never sent on the wire. */
sealed interface GroupPullDecision {
    /** Requester is ACTIVE and behind us: send the current bundle + snapshot. */
    data class Serve(val requester: GroupMember) : GroupPullDecision

    /** Requester is not an ACTIVE member (removed, left, or never on the roster). Send nothing. */
    data class DenyNotActiveMember(val reason: String) : GroupPullDecision

    /** Requester already holds our current version + revision. Answer with an ack, no bundle. */
    data class DenyAlreadyCurrent(val requester: GroupMember) : GroupPullDecision

    /**
     * Requester knows a NEWER version than we hold: we are the stale
     * one. Send nothing (our bundle would be a downgrade) and heal
     * ourselves instead.
     */
    data class ResponderBehind(val requester: GroupMember) : GroupPullDecision
}

/**
 * Authorization for one pull request against the responder's local
 * record. Fail closed: anything but an ACTIVE roster member whose
 * authenticated Nostr pubkey matches the roster entry is denied.
 * [ourCurrentKeyVersion] is the highest key version the responder
 * actually holds bytes for (0 when it holds none — then it cannot
 * serve, and a requester at version >= 1 means we are behind).
 */
fun authorizeGroupPull(
    record: GroupRecord,
    requesterNostrPubkeyHex: String?,
    request: GroupPullRequest,
    ourCurrentKeyVersion: Int
): GroupPullDecision {
    if (request.groupId != record.groupId) {
        return GroupPullDecision.DenyNotActiveMember("group mismatch")
    }
    if (record.lifecycleStatus != GroupLifecycle.ACTIVE) {
        return GroupPullDecision.DenyNotActiveMember("group not active")
    }
    val requester = requesterNostrPubkeyHex
        ?.takeIf { it.isNotBlank() }
        ?.let { record.memberForNostrPubkey(it) }
        ?: return GroupPullDecision.DenyNotActiveMember("requester not on roster")
    if (requester.status != GroupMemberStatus.ACTIVE) {
        return GroupPullDecision.DenyNotActiveMember("requester ${requester.status}")
    }
    if (request.knownKeyVersion > ourCurrentKeyVersion) {
        return GroupPullDecision.ResponderBehind(requester)
    }
    if (ourCurrentKeyVersion < 1) {
        // We hold no key bytes at all: nothing valid to serve.
        return GroupPullDecision.DenyNotActiveMember("responder holds no key")
    }
    if (request.knownKeyVersion >= ourCurrentKeyVersion &&
        request.knownRosterRevision >= record.rosterRevision
    ) {
        return GroupPullDecision.DenyAlreadyCurrent(requester)
    }
    return GroupPullDecision.Serve(requester)
}

/**
 * Whether an open / app-start / relay-reconnect trigger should start a
 * pull chain. Pull when a newer key version was seen after the last
 * advancing sync, or when that sync is older than
 * [GROUP_PULL_STALE_SYNC_MS] — and only when the chain cooldown has
 * elapsed. A group that advanced recently and saw nothing newer does
 * not pull: no DM spam on open.
 */
fun shouldPullOnOpenOrStart(
    lastSyncMs: Long,
    newerVersionSeenMs: Long,
    lastChainStartMs: Long,
    nowMs: Long
): Boolean {
    if (nowMs - lastChainStartMs < GROUP_PULL_CHAIN_COOLDOWN_MS) return false
    if (newerVersionSeenMs > lastSyncMs) return true
    return nowMs - lastSyncMs >= GROUP_PULL_STALE_SYNC_MS
}

/**
 * Whether a newer-version signal should start a pull chain right now.
 * The signal itself proves staleness, so only the chain cooldown gates
 * it; a later message after the cooldown re-triggers.
 */
fun shouldPullOnNewerVersion(lastChainStartMs: Long, nowMs: Long): Boolean =
    nowMs - lastChainStartMs >= GROUP_PULL_CHAIN_COOLDOWN_MS

/**
 * Minimum-interval rate limiter keyed by an opaque string
 * (responder side: `groupId|requesterNoiseKeyHex`). [allow] records
 * the attempt when it returns true. Bounded: stale entries are pruned
 * on each call once the map grows past [MAX_KEYS].
 */
class GroupPullRateLimiter(
    private val minIntervalMs: Long = GROUP_PULL_RESPONSE_MIN_INTERVAL_MS
) {
    companion object {
        const val MAX_KEYS: Int = 512
    }

    private val lastAllowedMs = mutableMapOf<String, Long>()

    @Synchronized
    fun allow(key: String, nowMs: Long): Boolean {
        val last = lastAllowedMs[key]
        if (last != null && nowMs - last < minIntervalMs) return false
        lastAllowedMs[key] = nowMs
        if (lastAllowedMs.size > MAX_KEYS) {
            val cutoff = nowMs - minIntervalMs
            lastAllowedMs.entries.removeAll { it.value < cutoff }
        }
        return true
    }
}
