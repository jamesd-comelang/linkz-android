package com.bitchat.android.nostr

import android.util.Base64
import android.util.Log
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GROUP_MESSAGE_MARKER
import com.bitchat.android.model.GroupAliasPayload
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupControlPayloadCodec
import com.bitchat.android.model.GroupIconCodec
import com.bitchat.android.model.GroupIconPayload
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupMessagePayload
import com.bitchat.android.model.GroupReplayTracker
import com.bitchat.android.model.WireEnvelope
import com.bitchat.android.services.GroupKeyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Group broadcast receiver (plan v15, Phase 3): kind-1001 Nostr events
 * tagged `#d` = groupId, one encrypted event per message.
 *
 * Fail-closed at every step: wrong kind, missing/unknown group tag, bad
 * Nostr signature, malformed wire bytes, an unknown or retired key
 * version, a sender who is not on the roster at all, a failed AES-GCM
 * open, a malformed payload, or a replayed/stale sequence — all drop the
 * event with a log line and deliver nothing. A message under an
 * unknown/retired key version is never decrypted with the wrong key.
 *
 * Control-marker events: the owner-rendered group icon
 * ([GroupControlEvent.ACTION_ICON], 2026-12-15), owner rename/notice
 * ([GroupControlEvent.ACTION_RENAME] / [GroupControlEvent.ACTION_ANNOUNCE]),
 * per-member alias ([GroupControlEvent.ACTION_ALIAS]), and roster
 * sync ([GroupControlEvent.ACTION_ROSTER_DELTA] /
 * [GroupControlEvent.ACTION_REMOVE] / broadcast
 * [GroupControlEvent.ACTION_SNAPSHOT], S4) are applied today. Owner
 * actions are accepted only when the
 * signature-verified event pubkey is the roster owner's, the owner
 * entry is ACTIVE, the envelope decrypts under a retained key with
 * the owner as AAD sender, and the control event's Ed25519 signature
 * verifies against the owner entry's signing key — a non-owner
 * member, a removed member, or a forged event cannot rename the
 * group, set its notice, or set its icon. Alias is sent by the
 * member themself and authenticated like a group message (Nostr
 * signature + ACTIVE roster match + group-key envelope with the
 * member as AAD). Since S5, when the sender's roster entry carries
 * their PoP-verified Ed25519 signing key the alias event must also
 * carry a valid member signature — fail closed on mismatch; legacy
 * entries with no signing key keep message-style authentication.
 * Ordering/monotonicity is
 * enforced by the stores (control sequence for rename/notice, alias
 * version per member).
 *
 * A removed/left member's message is accepted only under the sequence
 * cutoff the owner recorded at removal (plan §1.4, decided 2026-12-09):
 * the removal transition carries, per sender, the highest sequence the
 * owner had observed; a receiver accepts an old-key message from the
 * removed member at or below that cutoff and drops any above it. The
 * check needs the sequence, which lives inside the ciphertext, so the
 * membership check runs after decrypt — not before.
 *
 * Delivery: the decoded [BitchatMessage] is copied with
 * `senderPeerID = groupId` before it reaches
 * `PrivateChatManager.handleIncomingPrivateMessageDurably`, because that
 * funnel derives the conversation ID from `senderPeerID` and the group —
 * not the sender — is the conversation. `isFromSelf` still works for the
 * sender's own messages through the nickname check; two members sharing
 * one nickname is the same pre-existing collision DMs already have.
 *
 * Our own broadcast, echoed back by relays, is skipped: the local echo
 * added at send time is the rendering. Event-ID dedup is done upstream by
 * `NostrRelayManager`'s deduplicator; message-ID dedup also lives
 * persistently in `AppStateStore`; the replay tracker below is the
 * per-sender sequence guard, and its highest sequences are persisted so a
 * restart cannot replay an accepted sequence as new.
 */
class GroupMessageHandler(
    private val keyManager: GroupKeyManager,
    private val scope: CoroutineScope,
    private val deliverMessage: suspend (BitchatMessage) -> Unit,
    /**
     * Ed25519 verifier `(signature, data, publicKeyBytes) -> Boolean`
     * for control events; production passes
     * `EncryptionService.verifyEd25519Signature`. Default rejects
     * everything, so an unwired handler can never accept an icon.
     */
    private val verifySignature: (ByteArray, ByteArray, ByteArray) -> Boolean =
        { _, _, _ -> false },
    /** Authenticated owner icon, for the icon store. Default drops it. */
    private val onGroupIcon: (groupId: String, payload: GroupIconPayload) -> Unit =
        { _, _ -> },
    /**
     * An owner rename/notice was applied to the record. The callback
     * posts the WeChat-style system message; [text] is the new name
     * or notice text (blank notice = cleared). Default drops it —
     * the record change itself already happened in the key manager.
     */
    private val onOwnerControlApplied: (
        groupId: String,
        action: String,
        text: String,
        controlSequence: Long,
        eventCreatedAtMs: Long
    ) -> Unit = { _, _, _, _, _ -> }
) {
    companion object {
        private const val TAG = "GroupMessage"
    }

    private val trackers = ConcurrentHashMap<String, GroupReplayTracker>()
    private val restoredGroups = ConcurrentHashMap.newKeySet<String>()

    fun onEvent(event: NostrEvent) {
        scope.launch {
            try {
                if (event.kind != GROUP_BROADCAST_KIND) return@launch
                val groupId = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.getOrNull(1)
                    ?: return@launch
                if (!GroupChat.isValidGroupId(groupId)) return@launch
                if (!event.isValidSignature()) {
                    Log.w(TAG, "dropping group event ${event.id.take(8)}…: bad Nostr signature")
                    return@launch
                }
                val wireBytes = try {
                    Base64.decode(event.content, Base64.URL_SAFE or Base64.NO_WRAP)
                } catch (_: Exception) {
                    null
                } ?: return@launch
                val envelope = GroupChat.parseWireEnvelope(wireBytes) ?: return@launch
                if (envelope.marker == GROUP_CONTROL_MARKER) {
                    handleControlEvent(groupId, event, envelope)
                    return@launch
                }
                if (envelope.marker != GROUP_MESSAGE_MARKER) return@launch

                val record = keyManager.getRecord(groupId) ?: run {
                    Log.d(TAG, "dropping group message for unknown group ${groupId.take(16)}… (no local record)")
                    return@launch
                }
                val currentVersion = keyManager.retainedKeyVersions(groupId).maxOrNull()
                    ?: run {
                        Log.d(TAG, "dropping group message for ${groupId.take(16)}… (no retained key versions)")
                        return@launch
                    }
                if (!GroupChat.isKeyVersionRetained(envelope.keyVersion, currentVersion)) {
                    if (envelope.keyVersion > currentVersion) {
                        // Newer than we hold: we missed a rotation. Drop
                        // the message (no undecrypted queue) but forget
                        // its event ID so the relay lookback re-delivers
                        // it after pull recovery lands the bundle, and
                        // signal the key manager to start that pull.
                        Log.d(TAG, "dropping group message under newer key v${envelope.keyVersion} (hold v$currentVersion); pull recovery")
                        NostrEventDeduplicator.getInstance().forget(event.id)
                        keyManager.noteNewerKeyVersion(groupId, envelope.keyVersion)
                    } else {
                        Log.d(TAG, "dropping group message under retired key v${envelope.keyVersion}")
                    }
                    return@launch
                }
                val member = record.memberForNostrPubkey(event.pubkey.lowercase())
                    ?: run {
                        Log.d(TAG, "dropping group message from non-member ${event.pubkey.take(8)}…")
                        return@launch
                    }
                if (member.noiseKeyHex.equals(keyManager.ownNoiseKeyHex(), ignoreCase = true)) {
                    return@launch
                }
                val key = keyManager.keyBytes(groupId, envelope.keyVersion) ?: run {
                    Log.d(TAG, "dropping group message: key bytes missing for v${envelope.keyVersion}")
                    return@launch
                }
                val plaintext = GroupChat.openEnvelope(envelope, key, groupId, member.noiseKeyHex)
                    ?: run {
                        Log.d(TAG, "dropping group message: decrypt failed")
                        return@launch
                    }
                val payload = GroupMessagePayload.decode(plaintext) ?: run {
                    Log.d(TAG, "dropping group message: malformed payload")
                    return@launch
                }
                val message = BitchatMessage.fromBinaryPayload(payload.messageBytes)
                    ?: run {
                        Log.d(TAG, "dropping group message: malformed message bytes")
                        return@launch
                    }

                // Membership is checked after decrypt: the sequence the
                // cutoff rule needs lives inside the ciphertext.
                if (member.status != GroupMemberStatus.ACTIVE) {
                    // Sequence cutoff (plan §1.4, decided 2026-12-09): the
                    // removal transition carries, per sender, the highest
                    // sequence the owner had observed; accept an old-key
                    // message from the removed member at or below that
                    // cutoff, drop any above it. A member with no recorded
                    // cutoff was never removed through the owner (or the
                    // local record predates the cutoff) — drop.
                    //
                    // Residual hole, stated honestly: a sequence at or
                    // below the cutoff that the owner never saw can be
                    // forged post-removal, because the removed member
                    // still holds the old key and can stamp anything at
                    // or below the cutoff. That hole is accepted — the
                    // removed member still cannot read anything under
                    // the new key, and the alternative (drop everything)
                    // loses legitimate late messages the owner had seen.
                    val cutoff = record.removalCutoffFor(member.noiseKeyHex)
                    if (cutoff == null || payload.sequenceNumber > cutoff) {
                        Log.d(TAG, "dropping group message from removed member ${member.noiseKeyHex.take(8)}… seq ${payload.sequenceNumber} above cutoff $cutoff")
                        return@launch
                    }
                }

                val tracker = trackers.getOrPut(groupId) { GroupReplayTracker() }
                if (restoredGroups.add(groupId)) {
                    val persisted = keyManager.loadHighestSequences()
                        .filterKeys { it.startsWith("$groupId|") }
                        .mapKeys { (persistedKey, _) -> persistedKey.removePrefix("$groupId|") }
                    tracker.restoreHighestSequences(persisted)
                }
                if (!tracker.shouldAccept(member.noiseKeyHex, envelope.keyVersion, payload.sequenceNumber, message.id)) {
                    Log.d(TAG, "dropping duplicate/stale group message ${message.id.take(8)}…")
                    return@launch
                }
                val persisted = keyManager.loadHighestSequences().toMutableMap()
                for ((trackerKey, highest) in tracker.highestSequences()) {
                    val sender = trackerKey.substringBefore("|")
                    val version = trackerKey.substringAfter("|").toIntOrNull() ?: continue
                    persisted[GroupKeyManager.replayPersistenceKey(groupId, sender, version)] = highest
                }
                keyManager.saveHighestSequences(persisted)

                // Stamp the verified sender identity alongside the group
                // conversation routing: senderPeerID must stay the groupId,
                // but the UI needs to know WHICH member sent this to show
                // their profile photo beside the message. event.pubkey is
                // signature-verified above and matched to the roster
                // member; senderNostrPubkey is local metadata (not wire
                // format) and ConversationRepository persists it, so the
                // photo survives restart.
                deliverMessage(
                    message.copy(
                        senderPeerID = groupId,
                        senderNostrPubkey = event.pubkey.lowercase()
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "onEvent error: ${e.message}")
            }
        }
    }

    /**
     * Control-marker path. Icon, rename, notice, and roster sync
     * are owner-only; alias is sent by the member themself; every
     * other action is logged and dropped.
     * Authentication is fail-closed: the event's Nostr signature was
     * verified by the caller, the pubkey must match an ACTIVE roster
     * entry (the owner for owner actions), the envelope must decrypt
     * under a retained key with that entry as AAD sender, and owner
     * actions must carry a valid Ed25519 signature against the owner
     * entry's signing key. Our own echo is skipped — the sender
     * stored its own change at send time.
     */
    private fun handleControlEvent(groupId: String, event: NostrEvent, envelope: WireEnvelope) {
        val record = keyManager.getRecord(groupId) ?: run {
            Log.d(TAG, "dropping control event for unknown group ${groupId.take(16)}… (no local record)")
            return
        }
        val sender = record.memberForNostrPubkey(event.pubkey.lowercase()) ?: run {
            Log.d(TAG, "dropping control event from non-member ${event.pubkey.take(8)}…")
            return
        }
        if (sender.status != GroupMemberStatus.ACTIVE) {
            Log.d(TAG, "dropping control event from inactive member ${event.pubkey.take(8)}…")
            return
        }
        if (sender.noiseKeyHex.equals(keyManager.ownNoiseKeyHex(), ignoreCase = true)) {
            return
        }
        val currentVersion = keyManager.retainedKeyVersions(groupId).maxOrNull() ?: run {
            Log.d(TAG, "dropping control event for ${groupId.take(16)}… (no retained key versions)")
            return
        }
        if (!GroupChat.isKeyVersionRetained(envelope.keyVersion, currentVersion)) {
            if (envelope.keyVersion > currentVersion) {
                // Same pull-recovery signal as messages: a control
                // event under a newer key proves a missed rotation.
                Log.d(TAG, "dropping control event under newer key v${envelope.keyVersion} (hold v$currentVersion); pull recovery")
                NostrEventDeduplicator.getInstance().forget(event.id)
                keyManager.noteNewerKeyVersion(groupId, envelope.keyVersion)
            } else {
                Log.d(TAG, "dropping control event under retired key v${envelope.keyVersion}")
            }
            return
        }
        val key = keyManager.keyBytes(groupId, envelope.keyVersion) ?: run {
            Log.d(TAG, "dropping control event: key bytes missing for v${envelope.keyVersion}")
            return
        }
        val plaintext = GroupChat.openEnvelope(envelope, key, groupId, sender.noiseKeyHex)
            ?: run {
                Log.d(TAG, "dropping control event: decrypt failed")
                return
            }
        val control = GroupChat.decodeControlEvent(String(plaintext, Charsets.UTF_8))
            ?: run {
                Log.d(TAG, "dropping control event: malformed payload")
                return
            }
        if (control.groupId != groupId ||
            !control.ownerIdentity.equals(record.ownerNoiseKeyHex, ignoreCase = true) ||
            control.currentKeyVersion != envelope.keyVersion
        ) {
            Log.d(TAG, "dropping control event: field mismatch for ${groupId.take(16)}…")
            return
        }
        when (control.action) {
            GroupControlEvent.ACTION_ICON,
            GroupControlEvent.ACTION_RENAME,
            GroupControlEvent.ACTION_ANNOUNCE,
            GroupControlEvent.ACTION_ROSTER_DELTA,
            GroupControlEvent.ACTION_REMOVE,
            GroupControlEvent.ACTION_SNAPSHOT -> {
                val owner = record.ownerEntry() ?: run {
                    Log.d(TAG, "dropping control event: no owner entry for ${groupId.take(16)}…")
                    return
                }
                if (!sender.noiseKeyHex.equals(owner.noiseKeyHex, ignoreCase = true)) {
                    Log.d(TAG, "dropping ${control.action} event from non-owner ${event.pubkey.take(8)}…")
                    return
                }
                if (owner.ed25519SigningKeyHex.isBlank() ||
                    !control.verifySignature(owner.ed25519SigningKeyHex, verifySignature)
                ) {
                    Log.w(TAG, "dropping ${control.action} event: owner signature invalid for ${groupId.take(16)}…")
                    return
                }
                when (control.action) {
                    GroupControlEvent.ACTION_ICON -> {
                        val payload = GroupIconCodec.decode(control.deltaJson) ?: run {
                            Log.d(TAG, "dropping icon event: malformed icon payload")
                            return
                        }
                        Log.d(TAG, "icon event for ${groupId.take(16)}… v${payload.iconVersion} accepted")
                        onGroupIcon(groupId, payload)
                    }
                    GroupControlEvent.ACTION_RENAME -> {
                        val name = GroupControlPayloadCodec.decodeRename(control.deltaJson)
                            ?.validNameOrNull() ?: run {
                            Log.d(TAG, "dropping rename event: malformed payload")
                            return
                        }
                        if (keyManager.applyOwnerRename(groupId, control)) {
                            onOwnerControlApplied(
                                groupId, control.action, name, control.controlSequence,
                                event.createdAt * 1_000L
                            )
                        }
                    }
                    GroupControlEvent.ACTION_ROSTER_DELTA,
                    GroupControlEvent.ACTION_REMOVE,
                    GroupControlEvent.ACTION_SNAPSHOT -> {
                        // Revision/hash acceptance + pull-on-gap live
                        // in the key manager (model/GroupRosterSync).
                        keyManager.applyRosterControl(groupId, control)
                    }
                    else -> {
                        val text = GroupControlPayloadCodec.decodeNotice(control.deltaJson)
                            ?.validTextOrNull() ?: run {
                            Log.d(TAG, "dropping notice event: malformed payload")
                            return
                        }
                        if (keyManager.applyOwnerNotice(groupId, control)) {
                            onOwnerControlApplied(
                                groupId, control.action, text, control.controlSequence,
                                event.createdAt * 1_000L
                            )
                        }
                    }
                }
            }
            GroupControlEvent.ACTION_ALIAS -> {
                // S5: when the sender's roster entry carries a signing
                // key, the member signature is required — an unsigned
                // or forged alias from a known-key member is dropped.
                // Legacy entries (empty key) keep message-style auth.
                if (sender.ed25519SigningKeyHex.isNotBlank() &&
                    !control.verifySignature(sender.ed25519SigningKeyHex, verifySignature)
                ) {
                    Log.w(TAG, "dropping alias event: member signature invalid for ${groupId.take(16)}…")
                    return
                }
                val payload: GroupAliasPayload =
                    GroupControlPayloadCodec.decodeAlias(control.deltaJson) ?: run {
                        Log.d(TAG, "dropping alias event: malformed payload")
                        return
                    }
                keyManager.acceptGroupAlias(groupId, sender.noiseKeyHex, payload)
            }
            else -> {
                Log.d(TAG, "control event for ${groupId.take(16)}…: ${control.action} parsed and dropped (not applied yet)")
            }
        }
    }

}
