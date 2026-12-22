package com.bitchat.android.nostr

import android.content.Context
import android.util.Log
import com.bitchat.android.favorites.FavoriteControlMessage
import com.bitchat.android.model.ReadReceipt
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import kotlinx.coroutines.*
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Nostr transport for offline private messages and receipts.
 */
class NostrTransport(
    private val context: Context,
    // BLE short peer ID embedded in favorites (recipient-addressed) envelopes.
    // Geohash envelopes never carry it (see NostrEmbeddedBitChat).
    var senderPeerID: String = ""
) {
    
    companion object {
        private const val TAG = "NostrTransport"
        private const val READ_ACK_INTERVAL = com.bitchat.android.util.AppConstants.Nostr.READ_ACK_INTERVAL_MS // ~3 per second (0.35s interval like iOS)
        
        @Volatile
        private var INSTANCE: NostrTransport? = null
        
        fun getInstance(context: Context): NostrTransport {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: NostrTransport(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
    
    // Throttle READ receipts to avoid relay rate limits (like iOS)
    private data class QueuedRead(
        val receipt: ReadReceipt,
        val peerID: String
    )
    
    private val readQueue = ConcurrentLinkedQueue<QueuedRead>()
    private var isSendingReadAcks = false
    private val transportScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    // MARK: - Transport Interface Methods
    
    val myPeerID: String get() = senderPeerID

    /**
     * Send one group DM (pull request / bundle response, S3) directly
     * to a roster member's Nostr pubkey. Group members are not
     * necessarily mutual favorites, so this bypasses the favorites
     * resolution [sendPrivateMessage] requires — the caller
     * (GroupKeyManager) does roster authorization before sending and
     * before accepting anything back. The embedded recipient/sender
     * peer IDs derive from the roster Noise keys, same derivation the
     * mesh path uses. Returns false when the packet cannot be built;
     * true means gift wraps were handed to the relay manager (relay
     * acceptance is logged, not returned).
     */
    fun sendGroupDm(
        content: String,
        recipientNostrPubkeyHex: String,
        recipientNoiseKeyHex: String,
        senderNoiseKeyHex: String?
    ): Boolean {
        val recipientHex = ContactIdentityResolver.nostrPubkeyHex(recipientNostrPubkeyHex)
            ?: run {
                Log.w(TAG, "sendGroupDm: recipient pubkey malformed")
                return false
            }
        val recipientPeerID = ContactIdentityResolver.peerIdForNoiseKeyHex(recipientNoiseKeyHex)
            ?: run {
                Log.w(TAG, "sendGroupDm: recipient noise key malformed")
                return false
            }
        val ownPeerID = senderNoiseKeyHex
            ?.let { ContactIdentityResolver.peerIdForNoiseKeyHex(it) }
            ?: senderPeerID.takeIf { it.isNotBlank() }
            ?: run {
                Log.w(TAG, "sendGroupDm: own peer ID unknown")
                return false
            }
        val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
            ?: run {
                Log.e(TAG, "sendGroupDm: no Nostr identity available")
                return false
            }
        val embedded = NostrEmbeddedBitChat.encodePMForNostr(
            content = content,
            messageID = UUID.randomUUID().toString(),
            recipientPeerID = recipientPeerID,
            senderPeerID = ownPeerID
        ) ?: run {
            Log.e(TAG, "sendGroupDm: failed to embed PM packet")
            return false
        }
        val giftWraps = NostrProtocol.createPrivateMessage(
            content = embedded,
            recipientPubkey = recipientHex,
            senderIdentity = senderIdentity
        )
        giftWraps.forEach { event ->
            NostrRelayManager.registerPendingGiftWrap(event.id)
            NostrRelayManager.getInstance(context).sendEvent(event) { result ->
                when (result) {
                    is RelayAckResult.Accepted ->
                        Log.i(TAG, "group DM gift wrap accepted by relay ${result.relayUrl}")
                    is RelayAckResult.Rejected ->
                        Log.w(TAG, "group DM gift wrap rejected by all relays: ${result.reason}")
                    RelayAckResult.Timeout ->
                        Log.w(TAG, "group DM gift wrap: no relay answered")
                    RelayAckResult.NoRelayConnected ->
                        Log.w(TAG, "group DM gift wrap: no relay connected at send time")
                }
            }
        }
        return giftWraps.isNotEmpty()
    }

    fun sendPrivateMessage(
        content: String,
        to: String,
        recipientNickname: String,
        messageID: String
    ) {
        transportScope.launch {
            try {
                val recipientNostrPubkey = resolveNostrPublicKey(to)
                
                if (recipientNostrPubkey == null) {
                    Log.w(TAG, "No Nostr public key found for peerID: $to")
                    return@launch
                }
                
                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
                if (senderIdentity == null) {
                    Log.e(TAG, "No Nostr identity available")
                    return@launch
                }
                
                val recipientHex = ContactIdentityResolver.nostrPubkeyHex(recipientNostrPubkey)
                if (recipientHex == null) {
                    Log.e(TAG, "NostrTransport: recipient key is not a valid Nostr pubkey")
                    return@launch
                }

                val recipientPeerIDForEmbed = try {
                    com.bitchat.android.favorites.FavoritesPersistenceService.shared
                        .findPeerIDForNostrPubkey(recipientNostrPubkey)
                } catch (_: Exception) { null }
                if (recipientPeerIDForEmbed.isNullOrBlank()) {
                    Log.e(TAG, "NostrTransport: no peerID stored for recipient npub; cannot embed PM")
                    return@launch
                }
                val embedded = NostrEmbeddedBitChat.encodePMForNostr(
                    content = content,
                    messageID = messageID,
                    recipientPeerID = recipientPeerIDForEmbed,
                    senderPeerID = senderPeerID
                )
                
                
                if (embedded == null) {
                    Log.e(TAG, "NostrTransport: failed to embed PM packet")
                    return@launch
                }
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = recipientHex,
                    senderIdentity = senderIdentity
                )
                
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event) { result ->
                        // Relay acceptance is the only delivery signal Nostr gives:
                        // it proves a relay stored the gift wrap, not that the
                        // recipient read it. Logged so relay problems stop being
                        // invisible; no message status changes on it.
                        when (result) {
                            is RelayAckResult.Accepted ->
                                Log.i(TAG, "DM gift wrap accepted by relay ${result.relayUrl}")
                            is RelayAckResult.Rejected ->
                                Log.w(TAG, "DM gift wrap rejected by all relays: ${result.reason}")
                            RelayAckResult.Timeout ->
                                Log.w(TAG, "DM gift wrap: no relay answered within ${NostrRelayManager.RELAY_ACK_TIMEOUT_MS}ms")
                            RelayAckResult.NoRelayConnected ->
                                Log.w(TAG, "DM gift wrap: no relay connected at send time")
                        }
                    }
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to send private message via Nostr: ${e.message}")
            }
        }
    }
    
    /**
     * Send a one-time invite friend request: a gift wrap to the invite npub
     * whose rumor is a plain "linkz-friend-request:{json}" line. No Noise
     * session exists with a stranger, so the request does not ride the
     * bitchat1: packet path — the gift wrap itself authenticates the sender.
     */
    fun sendFriendRequest(invitePubkeyHex: String, requestContent: String) {
        transportScope.launch {
            try {
                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context) ?: run {
                    Log.e(TAG, "No Nostr identity available")
                    return@launch
                }
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = requestContent,
                    recipientPubkey = invitePubkeyHex,
                    senderIdentity = senderIdentity
                )
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send friend request via Nostr: ${e.message}")
            }
        }
    }

    /**
     * Send a friend-request acceptance to the requester's real npub.
     * Same shape as [sendFriendRequest]: a gift wrap carrying a plain
     * "linkz-friend-accept:{json}" rumor.
     */
    fun sendFriendAccept(requesterPubkeyHex: String, acceptContent: String) {
        transportScope.launch {
            try {
                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context) ?: run {
                    Log.e(TAG, "No Nostr identity available")
                    return@launch
                }
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = acceptContent,
                    recipientPubkey = requesterPubkeyHex,
                    senderIdentity = senderIdentity
                )
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send friend accept via Nostr: ${e.message}")
            }
        }
    }

    /**
     * Send an S5 identity PoP challenge/response: same plain-rumor
     * gift-wrap shape as [sendFriendAccept]. Old builds drop the
     * unknown prefix in their DM handler (never rendered there either:
     * non-bitchat1: content is discarded).
     */
    fun sendIdentityPop(recipientPubkeyHex: String, content: String) {
        sendFriendAccept(recipientPubkeyHex, content)
    }

    fun sendReadReceipt(receipt: ReadReceipt, to: String) {
        // Enqueue and process with throttling to avoid relay rate limits
        readQueue.offer(QueuedRead(receipt, to))
        processReadQueueIfNeeded()
    }
    
    private fun processReadQueueIfNeeded() {
        if (isSendingReadAcks) return
        if (readQueue.isEmpty()) return
        
        isSendingReadAcks = true
        sendNextReadAck()
    }
    
    private fun sendNextReadAck() {
        val item = readQueue.poll()
        if (item == null) {
            isSendingReadAcks = false
            return
        }
        
        transportScope.launch {
            try {
                val recipientNostrPubkey = resolveNostrPublicKey(item.peerID)
                
                if (recipientNostrPubkey == null) {
                    Log.w(TAG, "No Nostr public key found for read receipt to: ${item.peerID}")
                    scheduleNextReadAck()
                    return@launch
                }
                
                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
                if (senderIdentity == null) {
                    Log.e(TAG, "No Nostr identity available for read receipt")
                    scheduleNextReadAck()
                    return@launch
                }
                
                val recipientHex = ContactIdentityResolver.nostrPubkeyHex(recipientNostrPubkey)
                if (recipientHex == null) {
                    scheduleNextReadAck()
                    return@launch
                }
                
                val ack = NostrEmbeddedBitChat.encodeAckForNostr(
                    type = NoisePayloadType.READ_RECEIPT,
                    messageID = item.receipt.originalMessageID,
                    recipientPeerID = item.peerID,
                    senderPeerID = senderPeerID
                )
                
                if (ack == null) {
                    Log.e(TAG, "NostrTransport: failed to embed READ ack")
                    scheduleNextReadAck()
                    return@launch
                }
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = ack,
                    recipientPubkey = recipientHex,
                    senderIdentity = senderIdentity
                )
                
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }

                scheduleNextReadAck()
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send read receipt via Nostr: ${e.message}")
                scheduleNextReadAck()
            }
        }
    }
    
    private fun scheduleNextReadAck() {
        transportScope.launch {
            delay(READ_ACK_INTERVAL)
            isSendingReadAcks = false
            processReadQueueIfNeeded()
        }
    }
    
    fun sendFavoriteNotification(to: String, isFavorite: Boolean) {
        transportScope.launch {
            try {
                val recipientNostrPubkey = resolveNostrPublicKey(to)
                
                if (recipientNostrPubkey == null) {
                    Log.w(TAG, "No Nostr public key found for favorite notification to: $to")
                    return@launch
                }
                
                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
                if (senderIdentity == null) {
                    Log.e(TAG, "No Nostr identity available for favorite notification")
                    return@launch
                }
                
                val content = FavoriteControlMessage.encode(isFavorite, senderIdentity.npub)

                val recipientHex = ContactIdentityResolver.nostrPubkeyHex(recipientNostrPubkey)
                if (recipientHex == null) {
                    return@launch
                }
                
                val embedded = NostrEmbeddedBitChat.encodePMForNostr(
                    content = content,
                    messageID = UUID.randomUUID().toString(),
                    recipientPeerID = to,
                    senderPeerID = senderPeerID
                )
                
                if (embedded == null) {
                    Log.e(TAG, "NostrTransport: failed to embed favorite notification")
                    return@launch
                }
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = recipientHex,
                    senderIdentity = senderIdentity
                )
                
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to send favorite notification via Nostr: ${e.message}")
            }
        }
    }
    
    /**
     * Gift-wrap one already-embedded `bitchat1:` packet and send it to a
     * peer. Shared by the profile-sync and media paths: both resolve the
     * recipient's Nostr pubkey the same way and both are fire-and-forget.
     * [kind] is only for the log lines ("profile", "media").
     */
    private fun sendEmbeddedPacket(embedded: String, to: String, kind: String) {
        transportScope.launch {
            try {
                // Profile packets may also resolve through a shared group
                // roster: two group members need not be contacts, and the
                // roster already carries each member's Nostr pubkey. DM,
                // media, and ack routing stay contacts-only.
                val recipientNostrPubkey = resolveNostrPublicKey(to)
                    ?: if (kind == "profile") {
                        com.bitchat.android.services.GroupKeyManager
                            .getInstance(context)
                            .nostrPubkeyHexForGroupMemberPeerId(to)
                    } else {
                        null
                    }
                if (recipientNostrPubkey == null) {
                    Log.w(TAG, "No Nostr public key found for $kind packet to: $to")
                    return@launch
                }

                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
                if (senderIdentity == null) {
                    Log.e(TAG, "No Nostr identity available for $kind packet")
                    return@launch
                }

                val recipientHex = ContactIdentityResolver.nostrPubkeyHex(recipientNostrPubkey)
                    ?: return@launch

                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = recipientHex,
                    senderIdentity = senderIdentity
                )

                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send $kind packet via Nostr: ${e.message}")
            }
        }
    }

    /**
     * Send one profile-sync packet (already embedded as a `bitchat1:` string)
     * to a peer over Nostr as a NIP-17 gift wrap. Fire-and-forget, like the
     * other profile-independent sends here: no delivery guarantee, the peer
     * retries from the next advertisement when it gets nothing.
     */
    fun sendProfilePacket(embedded: String, to: String) {
        sendEmbeddedPacket(embedded, to, "profile")
    }

    /**
     * Send one chunk of a private-media file packet (already embedded as a
     * `bitchat1:` string) to a peer over Nostr as a NIP-17 gift wrap.
     * Fire-and-forget, like the profile packets above: the receiver
     * reassembles the chunks, and a missing chunk just means the file
     * never displays — the sender retries by sending again.
     */
    fun sendMediaPacket(embedded: String, to: String) {
        sendEmbeddedPacket(embedded, to, "media")
    }

    fun sendDeliveryAck(messageID: String, to: String) {
        transportScope.launch {
            try {
                val recipientNostrPubkey = resolveNostrPublicKey(to)
                
                if (recipientNostrPubkey == null) {
                    Log.w(TAG, "No Nostr public key found for delivery ack to: $to")
                    return@launch
                }
                
                val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(context)
                if (senderIdentity == null) {
                    Log.e(TAG, "No Nostr identity available for delivery ack")
                    return@launch
                }
                
                val recipientHex = ContactIdentityResolver.nostrPubkeyHex(recipientNostrPubkey)
                if (recipientHex == null) {
                    return@launch
                }

                val ack = NostrEmbeddedBitChat.encodeAckForNostr(
                    type = NoisePayloadType.DELIVERED,
                    messageID = messageID,
                    recipientPeerID = to,
                    senderPeerID = senderPeerID
                )
                
                if (ack == null) {
                    Log.e(TAG, "NostrTransport: failed to embed DELIVERED ack")
                    return@launch
                }
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = ack,
                    recipientPubkey = recipientHex,
                    senderIdentity = senderIdentity
                )
                
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to send delivery ack via Nostr: ${e.message}")
            }
        }
    }
    
    // MARK: - Geohash ACK helpers (for per-geohash identity DMs)
    
    fun sendDeliveryAckGeohash(
        messageID: String,
        toRecipientHex: String,
        fromIdentity: NostrIdentity
    ) {
        transportScope.launch {
            try {
                val embedded = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(
                    type = NoisePayloadType.DELIVERED,
                    messageID = messageID
                )
                
                if (embedded == null) return@launch
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = toRecipientHex,
                    senderIdentity = fromIdentity
                )
                
                // Register pending gift wrap for deduplication and send all
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send geohash delivery ack: ${e.message}")
            }
        }
    }
    
    fun sendReadReceiptGeohash(
        messageID: String,
        toRecipientHex: String,
        fromIdentity: NostrIdentity
    ) {
        transportScope.launch {
            try {
                val embedded = NostrEmbeddedBitChat.encodeAckForNostrNoRecipient(
                    type = NoisePayloadType.READ_RECEIPT,
                    messageID = messageID
                )
                
                if (embedded == null) return@launch
                
                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = toRecipientHex,
                    senderIdentity = fromIdentity
                )
                
                // Register pending gift wrap for deduplication and send all
                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
                
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send geohash read receipt: ${e.message}")
            }
        }
    }
    
    // MARK: - Geohash DMs (per-geohash identity)
    
    fun sendPrivateMessageGeohash(
        content: String,
        toRecipientHex: String,
        messageID: String,
        sourceGeohash: String? = null
    ) {
        // Use provided geohash or derive from current location
        val geohash = sourceGeohash ?: run {
            val selected = try {
                com.bitchat.android.geohash.LocationChannelManager.getInstance(context).selectedChannel.value
            } catch (_: Exception) { null }
            if (selected !is com.bitchat.android.geohash.ChannelID.Location) {
                Log.w(TAG, "NostrTransport: cannot send geohash PM - not in a location channel and no geohash provided")
                return
            }
            selected.channel.geohash
        }
        
        val fromIdentity = try {
            NostrIdentityBridge.deriveIdentity(geohash, context)
        } catch (e: Exception) {
            Log.e(TAG, "NostrTransport: cannot derive geohash identity for $geohash: ${e.message}")
            return
        }
        
        transportScope.launch {
            try {
                if (toRecipientHex.isEmpty()) return@launch

                // Build embedded BitChat packet without recipient peer ID
                val embedded = NostrEmbeddedBitChat.encodePMForNostrNoRecipient(
                    content = content,
                    messageID = messageID
                ) ?: run {
                    Log.e(TAG, "NostrTransport: failed to embed geohash PM packet")
                    return@launch
                }

                val giftWraps = NostrProtocol.createPrivateMessage(
                    content = embedded,
                    recipientPubkey = toRecipientHex,
                    senderIdentity = fromIdentity
                )

                giftWraps.forEach { event ->
                    NostrRelayManager.registerPendingGiftWrap(event.id)
                    NostrRelayManager.getInstance(context).sendEvent(event)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send geohash private message: ${e.message}")
            }
        }
    }
    
    // MARK: - Helper Methods
    
    /**
     * Resolve Nostr public key for a peer ID
     */
    private fun resolveNostrPublicKey(peerID: String): String? {
        try {
            ContactDirectory.resolve(peerID).nostrPubkey?.let { return it }

            com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerID)?.let { return it }

            if (ContactIdentityResolver.isNoiseKeyHex(peerID)) {
                val noiseKey = ContactIdentityResolver.bytesFromHex(peerID) ?: return null
                val favoriteStatus = com.bitchat.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(noiseKey)
                if (favoriteStatus?.peerNostrPublicKey != null) return favoriteStatus.peerNostrPublicKey
            }

            if (ContactIdentityResolver.isMeshPeerId(peerID)) {
                val fallbackStatus = com.bitchat.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(peerID)
                return fallbackStatus?.peerNostrPublicKey
            }
            
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve Nostr public key for $peerID: ${e.message}")
            return null
        }
    }
    
    fun cleanup() {
        transportScope.cancel()
    }
}
