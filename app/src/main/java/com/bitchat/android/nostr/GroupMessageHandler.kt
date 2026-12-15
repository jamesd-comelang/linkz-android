package com.bitchat.android.nostr

import android.util.Base64
import android.util.Log
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GROUP_MESSAGE_MARKER
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupMessagePayload
import com.bitchat.android.model.GroupReplayTracker
import com.bitchat.android.services.GroupKeyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Group broadcast receiver (plan v15, Phase 3): kind-1001 Nostr events
 * tagged `#d` = groupId, one encrypted event per message.
 *
 * Fail-closed at every step: wrong kind, missing/unknown group tag, bad
 * Nostr signature, malformed wire bytes, a control marker (S1 parses and
 * drops control events; S4 applies them), an unknown or retired key
 * version, a sender who is not on the roster at all, a failed AES-GCM
 * open, a malformed payload, or a replayed/stale sequence — all drop the
 * event with a log line and deliver nothing. A message under an
 * unknown/retired key version is never decrypted with the wrong key.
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
    private val deliverMessage: suspend (BitchatMessage) -> Unit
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
                    Log.d(TAG, "control event for ${groupId.take(16)}…: parsed and dropped (S4 applies control events)")
                    return@launch
                }
                if (envelope.marker != GROUP_MESSAGE_MARKER) return@launch

                val record = keyManager.getRecord(groupId) ?: return@launch
                val currentVersion = keyManager.retainedKeyVersions(groupId).maxOrNull()
                    ?: return@launch
                if (!GroupChat.isKeyVersionRetained(envelope.keyVersion, currentVersion)) {
                    Log.d(TAG, "dropping group message under retired/unknown key v${envelope.keyVersion}")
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
                val key = keyManager.keyBytes(groupId, envelope.keyVersion) ?: return@launch
                val plaintext = GroupChat.openEnvelope(envelope, key, groupId, member.noiseKeyHex)
                    ?: run {
                        Log.d(TAG, "dropping group message: decrypt failed")
                        return@launch
                    }
                val payload = GroupMessagePayload.decode(plaintext) ?: return@launch
                val message = BitchatMessage.fromBinaryPayload(payload.messageBytes)
                    ?: return@launch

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
}
