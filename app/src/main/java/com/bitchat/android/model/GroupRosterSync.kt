package com.bitchat.android.model

/**
 * S4 roster synchronization: incremental roster deltas + signed
 * snapshots (plan v16 §1.4).
 *
 * The owner already broadcasts a signed `roster_delta` / `remove`
 * control event on every membership change (S2), carrying the
 * previous and resulting roster hashes; receivers used to parse and
 * drop it. This file is the receiver-side acceptance logic:
 *
 * - A delta applies only as the exact next revision, only when the
 *   locally computed hash of the current roster equals the event's
 *   `previousRosterHash`, and only when recomputing the hash after
 *   applying the delta reproduces `resultingRosterHash`. Any gap or
 *   mismatch rejects the delta and asks for a snapshot pull (S3) —
 *   the delta is an optimization, never the only copy of the truth.
 * - A snapshot carries the full record and heals any number of
 *   missed revisions, but never overwrites a newer verified state.
 *   The owner broadcasts one every [GROUP_SNAPSHOT_INTERVAL] control
 *   revisions (at/below the snapshot-push threshold; above it the
 *   broadcast snapshot is skipped — one ~187 KB event is what a
 *   64 KB relay rejects — and this delta path plus S3 pull carry
 *   the roster). Creation/bootstrap and S3 pull responses keep
 *   carrying snapshots (gzip above the threshold), and at/below
 *   the threshold the bundle DM push does too, so old builds that
 *   ignore deltas still receive full state in small groups.
 *
 * Pure logic in `model/` (wear-shared). Owner-signature verification
 * and sender authentication live in `nostr/GroupMessageHandler`;
 * storage and pull triggering live in `services/GroupKeyManager`.
 * Callers must only pass events whose owner signature verified.
 */

/** Broadcast a full snapshot every this many control revisions (plan §1.4). */
const val GROUP_SNAPSHOT_INTERVAL: Long = 50L

/** Outcome of evaluating one roster control event against local state. */
data class RosterControlOutcome(
    /** Record to store, or null when nothing applies. */
    val record: GroupRecord? = null,
    /** True when [record] advances revision/sequence (a real sync). */
    val advanced: Boolean = false,
    /** True when local state cannot be reconciled and an S3 snapshot pull should start. */
    val needsPull: Boolean = false,
    /** Loggable reason, always set. */
    val reason: String
)

/**
 * Evaluate a signed `roster_delta` / `remove` event. The previous
 * hash was computed by the owner at the retired key version
 * (`currentKeyVersion - 1`), the resulting hash at the new one —
 * matching `publishMembershipChange`.
 */
fun applyRosterDelta(local: GroupRecord, control: GroupControlEvent): RosterControlOutcome {
    if (control.action != GroupControlEvent.ACTION_ROSTER_DELTA &&
        control.action != GroupControlEvent.ACTION_REMOVE
    ) {
        return RosterControlOutcome(reason = "not a roster delta: ${control.action}")
    }
    if (control.groupId != local.groupId ||
        !control.ownerIdentity.equals(local.ownerNoiseKeyHex, ignoreCase = true)
    ) {
        return RosterControlOutcome(reason = "delta group/owner mismatch")
    }
    if (control.rosterRevision < local.rosterRevision) {
        return RosterControlOutcome(
            reason = "stale delta rev ${control.rosterRevision} < local ${local.rosterRevision}"
        )
    }
    if (control.rosterRevision == local.rosterRevision) {
        // Duplicate of a change already applied (usually via the
        // bundle snapshot). Consistent only if our roster hashes to
        // the event's resulting hash; otherwise local state diverged
        // (e.g. a missed rename) and only a snapshot can heal it.
        val localHash = GroupChat.computeRosterHash(local, control.ownerEpoch, control.currentKeyVersion)
        return if (localHash != null && localHash == control.resultingRosterHash) {
            RosterControlOutcome(reason = "delta rev ${control.rosterRevision} already applied")
        } else {
            RosterControlOutcome(
                needsPull = true,
                reason = "delta rev ${control.rosterRevision} hash differs from local roster"
            )
        }
    }
    if (control.rosterRevision > local.rosterRevision + 1) {
        return RosterControlOutcome(
            needsPull = true,
            reason = "delta gap: rev ${control.rosterRevision}, local ${local.rosterRevision}"
        )
    }
    if (control.controlSequence <= local.controlSequence) {
        return RosterControlOutcome(
            needsPull = true,
            reason = "delta seq ${control.controlSequence} not newer than local ${local.controlSequence}"
        )
    }
    val previousHash = GroupChat.computeRosterHash(
        local, control.ownerEpoch, control.currentKeyVersion - 1
    )
    if (previousHash == null || previousHash != control.previousRosterHash) {
        return RosterControlOutcome(
            needsPull = true,
            reason = "delta previous-hash mismatch at rev ${control.rosterRevision}"
        )
    }
    val delta = GroupChat.decodeRosterDelta(control.deltaJson)
        ?: return RosterControlOutcome(needsPull = true, reason = "malformed roster delta")
    val candidate = rosterAfterDelta(local, delta, control)
        ?: return RosterControlOutcome(needsPull = true, reason = "invalid roster delta contents")
    val resultingHash = GroupChat.computeRosterHash(
        candidate, control.ownerEpoch, control.currentKeyVersion
    )
    if (resultingHash == null || resultingHash != control.resultingRosterHash) {
        return RosterControlOutcome(
            needsPull = true,
            reason = "delta resulting-hash mismatch at rev ${control.rosterRevision}"
        )
    }
    return RosterControlOutcome(
        record = candidate,
        advanced = true,
        reason = "delta applied rev ${control.rosterRevision}"
    )
}

/** Build the post-delta record, or null when the delta contents are invalid. */
private fun rosterAfterDelta(
    local: GroupRecord,
    delta: GroupRosterDelta,
    control: GroupControlEvent
): GroupRecord? {
    val addedKeys = delta.added.map { it.noiseKeyHex.lowercase() }
    val removedKeys = delta.removed.map { it.noiseKeyHex.lowercase() }
    if (addedKeys.any { it.isBlank() } || removedKeys.any { it.isBlank() }) return null
    if (addedKeys.distinct().size != addedKeys.size) return null
    if (removedKeys.distinct().size != removedKeys.size) return null
    if (addedKeys.any { it in removedKeys }) return null
    if (removedKeys.any { it.equals(local.ownerNoiseKeyHex, ignoreCase = true) }) return null
    if (delta.added.any { it.seq <= 0L }) return null

    var members = local.members
    for (added in delta.added) {
        members = if (members.any { it.noiseKeyHex.equals(added.noiseKeyHex, ignoreCase = true) }) {
            // Re-add: replace the tombstone in place, as the owner did.
            members.map {
                if (it.noiseKeyHex.equals(added.noiseKeyHex, ignoreCase = true)) added else it
            }
        } else {
            members + added
        }
    }
    for (removed in delta.removed) {
        if (members.none { it.noiseKeyHex.equals(removed.noiseKeyHex, ignoreCase = true) }) {
            return null
        }
        members = members.map {
            if (it.noiseKeyHex.equals(removed.noiseKeyHex, ignoreCase = true)) {
                it.copy(status = GroupMemberStatus.REMOVED)
            } else {
                it
            }
        }
    }
    val cutoffs = (local.removalCutoffs - addedKeys.toSet()) +
        delta.removed.associate { it.noiseKeyHex.lowercase() to it.cutoffSequence }
    val updated = local.copy(
        members = members,
        removalCutoffs = cutoffs,
        rosterRevision = control.rosterRevision,
        controlSequence = control.controlSequence
    )
    // The default name tracks the active count and the hash commits
    // to it; mirror the owner's sync before hashing.
    return if (isDefaultGroupName(updated.groupName)) {
        updated.copy(
            groupName = groupDefaultName(
                updated.members.count { it.status == GroupMemberStatus.ACTIVE }
            )
        )
    } else {
        updated
    }
}

/**
 * Evaluate a signed `snapshot` control event (full record in
 * `deltaJson`). Heals missed revisions; a stale snapshot never
 * overwrites newer verified state. An equal-revision snapshot with
 * a newer control sequence heals a missed rename/notice.
 */
fun applyRosterSnapshot(local: GroupRecord, control: GroupControlEvent): RosterControlOutcome {
    if (control.action != GroupControlEvent.ACTION_SNAPSHOT) {
        return RosterControlOutcome(reason = "not a snapshot: ${control.action}")
    }
    if (control.groupId != local.groupId ||
        !control.ownerIdentity.equals(local.ownerNoiseKeyHex, ignoreCase = true)
    ) {
        return RosterControlOutcome(reason = "snapshot group/owner mismatch")
    }
    val snapshot = control.deltaJson?.let { GroupChat.decodeRecord(it) }
        ?: return RosterControlOutcome(needsPull = true, reason = "snapshot carries no valid record")
    if (snapshot.groupId != local.groupId ||
        !snapshot.ownerNoiseKeyHex.equals(local.ownerNoiseKeyHex, ignoreCase = true) ||
        snapshot.rosterRevision != control.rosterRevision ||
        snapshot.controlSequence != control.controlSequence
    ) {
        return RosterControlOutcome(needsPull = true, reason = "snapshot fields do not match event")
    }
    val snapshotHash = GroupChat.computeRosterHash(
        snapshot, control.ownerEpoch, control.currentKeyVersion
    )
    if (snapshotHash == null || snapshotHash != control.resultingRosterHash) {
        return RosterControlOutcome(needsPull = true, reason = "snapshot resulting-hash mismatch")
    }
    val newer = snapshot.rosterRevision > local.rosterRevision ||
        (snapshot.rosterRevision == local.rosterRevision &&
            snapshot.controlSequence > local.controlSequence)
    if (newer) {
        return RosterControlOutcome(
            record = snapshot,
            advanced = true,
            reason = "snapshot applied rev ${snapshot.rosterRevision} seq ${snapshot.controlSequence}"
        )
    }
    if (snapshot.rosterRevision == local.rosterRevision &&
        snapshot.controlSequence == local.controlSequence
    ) {
        val localHash = GroupChat.computeRosterHash(local, control.ownerEpoch, control.currentKeyVersion)
        return if (localHash == control.resultingRosterHash) {
            // Same state; storing it refreshes display-only nicknames.
            RosterControlOutcome(
                record = snapshot,
                reason = "snapshot rev ${snapshot.rosterRevision} already current"
            )
        } else {
            RosterControlOutcome(
                needsPull = true,
                reason = "snapshot rev ${snapshot.rosterRevision} conflicts with local roster"
            )
        }
    }
    return RosterControlOutcome(
        reason = "stale snapshot rev ${snapshot.rosterRevision} seq ${snapshot.controlSequence}"
    )
}
