package com.bitchat.android.services

import android.app.Application
import android.content.Context
import android.util.Base64
import android.util.Log
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GROUP_MESSAGE_MARKER
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupMessagePayload
import com.bitchat.android.model.GroupOutboxEntry
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.ui.DataManager
import java.util.Date
import java.util.UUID

/**
 * Group message sender (plan v15, Phase 3): one encrypted event per
 * message, kind 1001 (confirmed 2026-12-08), tagged `#d` = groupId,
 * posted to all default relays.
 *
 * Send order is load-bearing: the sealed envelope is persisted in the
 * durable outbox BEFORE the send attempt, so a crash or a failed send
 * can be retried later by resending the exact bytes — never re-encrypting.
 *
 * Sent means the send call succeeded, NOT a relay OK: main has no
 * relay-ACK (unmerged `linkz/relay-ack` branch). This does NOT re-implement
 * relay ACK here. A failed post leaves the entry queued for [retryOutbox].
 *
 * Group sends never go through `MessageRouter.sendPrivate()`.
 */
class GroupMessageSender internal constructor(
    application: Application,
    private val keyManager: GroupKeyManager = GroupKeyManager.getInstance(application),
    private val postEvent: ((NostrEvent) -> Unit)? = null,
    // The echo carries the sender's own peer id, not the group id, so the
    // group id travels alongside it: the caller stores the echo under the
    // group conversation. Defaults to a no-op until the UI layer wires it.
    var deliverEcho: (String, BitchatMessage) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "GroupSend"

        @Volatile
        private var INSTANCE: GroupMessageSender? = null

        fun getInstance(context: Context): GroupMessageSender {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: GroupMessageSender(context.applicationContext as Application)
                    .also { INSTANCE = it }
            }
        }
    }

    private val appContext: Context = application.applicationContext
    private val dataManager = DataManager(appContext)

    /** The signed kind-1001 broadcast event for sealed [wireBytes]. Null when no Nostr identity exists. */
    internal fun buildBroadcastEvent(groupId: String, wireBytes: ByteArray): NostrEvent? {
        val identity = NostrIdentityBridge.getCurrentNostrIdentity(appContext) ?: return null
        val content = Base64.encodeToString(wireBytes, Base64.URL_SAFE or Base64.NO_WRAP)
        val event = NostrEvent(
            pubkey = identity.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = GROUP_BROADCAST_KIND,
            tags = listOf(listOf("d", groupId)),
            content = content
        )
        return try {
            event.sign(identity.privateKeyHex)
        } catch (_: Exception) {
            null
        }
    }

    private fun post(event: NostrEvent) {
        postEvent?.invoke(event)
            ?: NostrRelayManager.getInstance(appContext as Application).sendEvent(event)
    }

    /**
     * Posts one signed control event (a roster delta or a removal, plan
     * §1.4) to the group broadcast as a kind-1001 event, sealed with the
     * `GROUP_CONTROL_MARKER` under `event.currentKeyVersion`. A control
     * event is one-shot — no outbox (control-event gap/heal is S4), so a
     * failed post returns false and the transition is not re-published;
     * members still learn the roster from the bundle+snapshot DM, and
     * applying broadcast control events is S4.
     *
     * The sealed payload is the signed event JSON: the signature covers
     * the control payload, so a receiver who decrypts it can verify the
     * owner signature before trusting the delta.
     */
    fun postControlEvent(
        event: GroupControlEvent,
        // Envelope AAD sender. Owner actions seal as the owner; the
        // per-member alias action seals as the member themself, and
        // receivers open it with the roster entry matched by the
        // event's Nostr pubkey.
        senderNoiseKeyHex: String = event.ownerIdentity
    ): Boolean {
        val wire = try {
            val eventJson = GroupChat.encodeControlEvent(event)
            GroupChat.sealEnvelope(
                marker = GROUP_CONTROL_MARKER,
                keyBytes = keyManager.keyBytes(event.groupId, event.currentKeyVersion) ?: run {
                    Log.w(TAG, "postControlEvent: no key v${event.currentKeyVersion} for ${event.groupId.take(16)}…")
                    return false
                },
                nonce = GroupChat.freshNonce(),
                groupId = event.groupId,
                senderNoiseKeyHex = senderNoiseKeyHex,
                keyVersion = event.currentKeyVersion,
                plaintext = eventJson.toByteArray(Charsets.UTF_8)
            )
        } catch (e: Exception) {
            Log.w(TAG, "postControlEvent: seal failed: ${e.message}")
            return false
        } ?: run {
            Log.w(TAG, "postControlEvent: seal returned null")
            return false
        }
        val broadcast = buildBroadcastEvent(event.groupId, wire) ?: run {
            Log.w(TAG, "postControlEvent: no Nostr identity; control event not posted")
            return false
        }
        return try {
            post(broadcast)
            Log.d(TAG, "postControlEvent: ${event.action} rev ${event.rosterRevision} v${event.currentKeyVersion} posted")
            true
        } catch (e: Exception) {
            Log.w(TAG, "postControlEvent: post failed: ${e.message}")
            false
        }
    }

    /**
     * Sends [content] as a group message. Returns the echoed message with
     * [DeliveryStatus.Sent] on success, null on failure. On failure before
     * the post, nothing is queued (nothing was sealed); on a failed post,
     * the outbox entry stays queued for [retryOutbox].
     */
    fun sendGroupMessage(groupId: String, content: String): BitchatMessage? {
        if (keyManager.getRecord(groupId) == null) {
            Log.w(TAG, "sendGroupMessage: unknown group ${groupId.take(16)}…")
            return null
        }
        val ownNoise = keyManager.ownNoiseKeyHex() ?: run {
            Log.w(TAG, "sendGroupMessage: no own Noise key")
            return null
        }
        val version = keyManager.retainedKeyVersions(groupId).maxOrNull() ?: run {
            Log.w(TAG, "sendGroupMessage: no key for ${groupId.take(16)}…")
            return null
        }
        val key = keyManager.keyBytes(groupId, version) ?: run {
            Log.w(TAG, "sendGroupMessage: key v$version missing for ${groupId.take(16)}…")
            return null
        }
        val sequence = keyManager.nextOwnSequence(groupId)
        val message = BitchatMessage(
            sender = dataManager.loadNickname(),
            content = content,
            timestamp = Date(),
            isPrivate = true,
            senderPeerID = ContactIdentityResolver.peerIdForNoiseKeyHex(ownNoise),
            deliveryStatus = DeliveryStatus.Sending
        )
        val messageBytes = message.toBinaryPayload() ?: run {
            Log.w(TAG, "sendGroupMessage: message encoding failed")
            return null
        }
        // The payload codec enforces the 4096-byte ceiling (returns null
        // instead of truncating). The BitchatMessage encoder silently
        // truncates individual fields, but its caps (255-byte id/sender,
        // 65535-byte content) sit far above the 4096 ceiling, so a payload
        // that fits the ceiling was never truncated.
        val payload = GroupMessagePayload.encode(sequence, messageBytes) ?: run {
            Log.w(TAG, "sendGroupMessage: message exceeds the 4096-byte group ceiling")
            return null
        }
        val wireBytes = GroupChat.sealEnvelope(
            GROUP_MESSAGE_MARKER,
            key,
            GroupChat.freshNonce(),
            groupId,
            ownNoise,
            version,
            payload
        ) ?: run {
            Log.w(TAG, "sendGroupMessage: seal failed")
            return null
        }
        keyManager.recordKeyUsage(groupId, version, payload.size)
        keyManager.enqueueOutbox(
            GroupOutboxEntry(
                groupId = groupId,
                messageId = message.id,
                envelopeBase64 = Base64.encodeToString(wireBytes, Base64.NO_WRAP),
                sequenceNumber = sequence,
                createdAtMs = System.currentTimeMillis()
            )
        )
        val event = buildBroadcastEvent(groupId, wireBytes) ?: run {
            Log.w(TAG, "sendGroupMessage: no Nostr identity; envelope stays queued")
            return null
        }
        try {
            post(event)
        } catch (e: Exception) {
            Log.w(TAG, "sendGroupMessage: post failed, stays queued: ${e.message}")
            return null
        }
        keyManager.markOutboxSent(message.id)
        val sent = message.copy(deliveryStatus = DeliveryStatus.Sent)
        deliverEcho(groupId, sent)
        Log.d(TAG, "sendGroupMessage: ${groupId.take(16)}… seq $sequence v$version")
        return sent
    }

    /**
     * Re-sends every queued outbox envelope (or only [groupId]'s) with its
     * exact persisted bytes — never re-encrypts. Returns (sent, stillQueued).
     * A retry posts a new Nostr event around the same envelope bytes, so
     * receivers see a new event id; the message ID inside the payload plus
     * the replay tracker dedup it.
     */
    fun retryOutbox(groupId: String? = null): Pair<Int, Int> {
        var sent = 0
        var failed = 0
        for (entry in keyManager.loadOutbox()) {
            if (groupId != null && entry.groupId != groupId) continue
            val wireBytes = try {
                Base64.decode(entry.envelopeBase64, Base64.NO_WRAP)
            } catch (_: Exception) {
                null
            }
            if (wireBytes == null) {
                keyManager.removeOutboxEntry(entry.messageId)
                continue
            }
            val event = buildBroadcastEvent(entry.groupId, wireBytes)
            if (event == null) {
                failed++
                continue
            }
            try {
                post(event)
                keyManager.markOutboxSent(entry.messageId)
                sent++
            } catch (_: Exception) {
                failed++
            }
        }
        if (sent > 0 || failed > 0) Log.d(TAG, "retryOutbox: sent=$sent failed=$failed")
        return sent to failed
    }
}
