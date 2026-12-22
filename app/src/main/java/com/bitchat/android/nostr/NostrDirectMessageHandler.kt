package com.bitchat.android.nostr

import android.app.Application
import android.util.Log
import com.bitchat.android.favorites.FavoriteControlMessage
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.model.BitchatFilePacket
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.IDENTITY_POP_CHALLENGE_PREFIX
import com.bitchat.android.model.IDENTITY_POP_RESPONSE_PREFIX
import com.bitchat.android.model.IdentityChallengeRegistry
import com.bitchat.android.model.IdentityPopChallengePayload
import com.bitchat.android.model.IdentityPopCodec
import com.bitchat.android.model.IdentityPopResponsePayload
import com.bitchat.android.model.IdentityProof
import com.bitchat.android.model.IdentityTuple
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.model.PrivateMessagePacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.services.SeenMessageStore
import com.bitchat.android.ui.ChatState
import com.bitchat.android.ui.PrivateChatManager
import com.bitchat.android.ui.PrivateMessageOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class NostrDirectMessageHandler(
    private val application: Application,
    private val state: ChatState,
    private val privateChatManager: PrivateChatManager,
    private val updateDeliveryStatus: (String, DeliveryStatus) -> Unit,
    private val scope: CoroutineScope,
    private val repo: GeohashRepository,
    private val dataManager: com.bitchat.android.ui.DataManager,
    private val groupBundleConsumer: com.bitchat.android.model.GroupBundleConsumer? = null,
    private val groupRemovalNoticeConsumer: com.bitchat.android.model.GroupRemovalNoticeConsumer? = null,
    private val groupPullRequestConsumer: com.bitchat.android.model.GroupPullRequestConsumer? = null,
    private val momentsDmConsumer: ((String, String) -> Boolean)? = null,
    private val seenStoreProvider: () -> SeenMessageStore = {
        SeenMessageStore.getInstance(application)
    }
) {
    companion object { private const val TAG = "NostrDirectMessageHandler" }

    private val seenStore by lazy(seenStoreProvider)

    // S5 identity PoP verification (Ed25519). Lazy: constructing the
    // service touches encrypted prefs.
    private val encryptionService by lazy { EncryptionService(application.applicationContext) }

    /**
     * S5: verify the Ed25519 proof of possession for a friend-exchange
     * payload. Returns the verified signing key hex, "" for a legacy
     * payload with no signing key (old build — contact has no known
     * signing key), or null when a signing key is advertised but the
     * proof is missing/invalid — the caller drops the payload, fail
     * closed, so a forged binding is never stored.
     */
    private fun verifiedSigningKeyOrNull(
        requestId: String,
        fromPubkeyHex: String,
        fromNoiseKeyHex: String,
        fromSigningKeyHex: String,
        popSignatureHex: String,
        createdAtMs: Long
    ): String? {
        if (fromSigningKeyHex.isBlank()) return ""
        val tuple = IdentityTuple(
            requestId = requestId,
            nostrPubkeyHex = fromPubkeyHex.lowercase(),
            noiseKeyHex = fromNoiseKeyHex.lowercase(),
            signingKeyHex = fromSigningKeyHex.lowercase()
        )
        val ok = IdentityProof.verifyEd25519Proof(
            tuple = tuple,
            createdAtMs = createdAtMs,
            signatureHex = popSignatureHex,
            verifier = { sig, data, key ->
                encryptionService.verifyEd25519Signature(sig, data, key)
            }
        )
        return if (ok) tuple.signingKeyHex else null
    }

    // Reassembly for chunked private media arriving over Nostr (one
    // transferId per send; keyed by the random UUID, so concurrent sends
    // from different peers do not mix).
    private val mediaReassembly = com.bitchat.android.model.ChunkedPayload.Reassembly()

    // Simple event deduplication
    private val processedIds = ArrayDeque<String>()
    private val seen = HashSet<String>()
    private val max = 2000

    private fun dedupe(id: String): Boolean {
        if (seen.contains(id)) return true
        seen.add(id)
        processedIds.addLast(id)
        if (processedIds.size > max) {
            val old = processedIds.removeFirst()
            seen.remove(old)
        }
        return false
    }

    fun onGiftWrap(giftWrap: NostrEvent, geohash: String, identity: NostrIdentity) {
        scope.launch {
            try {
                if (dedupe(giftWrap.id)) return@launch

                val messageAge = System.currentTimeMillis() / 1000 - giftWrap.createdAt
                if (messageAge > 173700) return@launch // 48 hours + 15 mins

                val decryptResult = NostrProtocol.decryptPrivateMessage(giftWrap, identity)
                if (decryptResult == null) {
                    Log.w(TAG, "Failed to decrypt Nostr message")
                    return@launch
                }

                val (content, rawSenderPubkey, rumorTimestamp) = decryptResult
                val senderPubkey = rawSenderPubkey.lowercase()

                // If sender is blocked for geohash contexts, drop any events from this pubkey
                // Applies to both geohash DMs (geohash != "") and account DMs (geohash == "")
                if (dataManager.isGeohashUserBlocked(senderPubkey)) return@launch
                // Friend-request acceptance: a plain rumor, not a bitchat1: packet.
                // It arrives on the main identity (the request was sent to our real npub).
                if (content.startsWith(FriendRequestProtocol.ACCEPT_PREFIX)) {
                    handleFriendAccept(content, senderPubkey)
                    return@launch
                }
                // Friend request sent to our main npub instead of the one-time
                // invite code: the sender pasted our QR code, not the invite
                // code. Take it into New Friends the same way — but it did not
                // use the invite, so it must not consume it.
                if (content.startsWith(FriendRequestProtocol.REQUEST_PREFIX)) {
                    handleFriendRequestAtMainIdentity(content, senderPubkey)
                    return@launch
                }
                // S5 identity PoP challenge/response: hidden DM, never rendered.
                if (content.startsWith(IDENTITY_POP_CHALLENGE_PREFIX)) {
                    handleIdentityPopChallenge(content, senderPubkey, identity)
                    return@launch
                }
                if (content.startsWith(IDENTITY_POP_RESPONSE_PREFIX)) {
                    handleIdentityPopResponse(content, senderPubkey)
                    return@launch
                }
                if (!content.startsWith("bitchat1:")) return@launch

                val base64Content = content.removePrefix("bitchat1:")
                val packetData = base64URLDecode(base64Content) ?: run {
                    Log.w(TAG, "Gift-wrap DM dropped: base64 decode failed (${content.length} chars)")
                    return@launch
                }
                val packet = BitchatPacket.fromBinaryData(packetData) ?: run {
                    Log.w(TAG, "Gift-wrap DM dropped: packet parse failed (${packetData.size} bytes)")
                    return@launch
                }

                if (packet.type != com.bitchat.android.protocol.MessageType.NOISE_ENCRYPTED.value) return@launch

                val noisePayload = NoisePayload.decode(packet.payload) ?: run {
                    Log.w(TAG, "Gift-wrap DM dropped: noise payload decode failed (${packet.payload.size} bytes)")
                    return@launch
                }
                val messageTimestamp = Date(rumorTimestamp * 1000L)
                val convKey = "nostr_${senderPubkey.take(16)}"
                repo.putNostrKeyMapping(convKey, senderPubkey)
                com.bitchat.android.nostr.GeohashAliasRegistry.put(convKey, senderPubkey)
                if (geohash.isNotEmpty()) {
                    // Remember which geohash this conversation belongs to so we can subscribe on-demand
                    repo.setConversationGeohash(convKey, geohash)
                    GeohashConversationRegistry.set(convKey, geohash)
                }

                // Ensure sender appears in geohash people list even if they haven't posted publicly yet
                if (geohash.isNotEmpty()) {
                    // Cache a best-effort nickname and mark as participant
                    val cached = repo.getCachedNickname(senderPubkey)
                    if (cached == null) {
                        val base = repo.displayNameForNostrPubkeyUI(senderPubkey).substringBefore("#")
                        repo.cacheNickname(senderPubkey, base)
                    }
                    repo.updateParticipant(geohash, senderPubkey, messageTimestamp)
                }

                val senderNickname = repo.displayNameForNostrPubkeyUI(senderPubkey)
                val conversationID = ContactDirectory.canonicalConversationId(convKey)

                processNoisePayload(noisePayload, conversationID, senderNickname, messageTimestamp, senderPubkey, identity)

            } catch (e: Exception) {
                Log.e(TAG, "onGiftWrap error: ${e.message}")
            }
        }
    }

    /**
     * Gift wrap addressed to a live one-time invite code, decrypted with the
     * invite identity. Only a friend request is ever valid here: anything
     * else (including a plain DM) is dropped, so the invite npub can never
     * become a DM channel.
     */
    fun onInviteGiftWrap(giftWrap: NostrEvent, identity: NostrIdentity) {
        scope.launch {
            try {
                if (dedupe(giftWrap.id)) return@launch

                val messageAge = System.currentTimeMillis() / 1000 - giftWrap.createdAt
                if (messageAge > 173700) return@launch // 48 hours + 15 mins, same as DMs

                val decryptResult = NostrProtocol.decryptPrivateMessage(giftWrap, identity)
                if (decryptResult == null) return@launch

                val (content, rawSenderPubkey, _) = decryptResult
                val senderPubkey = rawSenderPubkey.lowercase()

                if (dataManager.isGeohashUserBlocked(senderPubkey)) return@launch

                val payload = FriendRequestProtocol.decodeRequest(content) ?: return@launch
                // The rumor's sender must match the request's claimed identity.
                if (payload.fromPubkeyHex.lowercase() != senderPubkey) return@launch
                if (payload.fromNoiseKeyHex.isBlank()) return@launch
                val signingKey = verifiedSigningKeyOrNull(
                    payload.requestId, payload.fromPubkeyHex, payload.fromNoiseKeyHex,
                    payload.fromSigningKeyHex, payload.popSignatureHex, payload.createdAtMs
                ) ?: run {
                    Log.w(TAG, "dropping friend request: identity PoP invalid")
                    return@launch
                }

                recordIncomingRequest(payload, signingKey)
            } catch (e: Exception) {
                Log.e(TAG, "onInviteGiftWrap error: ${e.message}")
            }
        }
    }

    private fun recordIncomingRequest(
        payload: FriendRequestPayload,
        verifiedSigningKeyHex: String,
        consumeInvite: Boolean = true
    ) {
        val current = AppStateStore.friendRequests.value
        // One pending row per person: a re-sent request replaces the old one.
        val withoutSameSender = current.filterNot {
            it.direction == FriendRequestDirection.INCOMING &&
                it.remotePubkeyHex.equals(payload.fromPubkeyHex, ignoreCase = true) &&
                it.status == FriendRequestStatus.PENDING
        }
        val request = FriendRequest(
            requestId = payload.requestId,
            remotePubkeyHex = payload.fromPubkeyHex.lowercase(),
            remoteNickname = payload.fromNickname,
            remoteNoiseKeyHex = payload.fromNoiseKeyHex.lowercase(),
            remoteSigningKeyHex = verifiedSigningKeyHex,
            greeting = payload.greeting,
            createdAtMs = payload.createdAtMs,
            direction = FriendRequestDirection.INCOMING,
            status = FriendRequestStatus.PENDING
        )
        val updated = withoutSameSender + request
        AppStateStore.setFriendRequests(updated)
        dataManager.saveFriendRequests(updated)
        // Single-use: the invite dies the moment its first valid request lands.
        // A request that arrived at the main npub did not use the invite,
        // so it must not kill it.
        if (consumeInvite) {
            InviteCodeManager.consumeInvite(application.applicationContext)
            NostrBackgroundRuntime.refreshInviteSubscription()
        }
        Log.d(TAG, "Recorded friend request from ${payload.fromNickname} (${payload.fromPubkeyHex.take(16)}...)")
    }

    /**
     * A friend request that arrived at the main identity, i.e. the sender
     * used our QR code instead of the one-time invite code. Same checks as
     * the invite path ([onInviteGiftWrap]) — rumor sender must match the
     * request's claimed identity, Noise key must be present — then the same
     * New Friends row, without consuming the live invite.
     */
    private fun handleFriendRequestAtMainIdentity(content: String, senderPubkey: String) {
        val payload = FriendRequestProtocol.decodeRequest(content) ?: return
        if (payload.fromPubkeyHex.lowercase() != senderPubkey) return
        if (payload.fromNoiseKeyHex.isBlank()) return
        val signingKey = verifiedSigningKeyOrNull(
            payload.requestId, payload.fromPubkeyHex, payload.fromNoiseKeyHex,
            payload.fromSigningKeyHex, payload.popSignatureHex, payload.createdAtMs
        ) ?: run {
            Log.w(TAG, "dropping friend request: identity PoP invalid")
            return
        }
        recordIncomingRequest(payload, signingKey, consumeInvite = false)
    }

    private suspend fun handleFriendAccept(content: String, senderPubkey: String) {
        val payload = FriendRequestProtocol.decodeAccept(content) ?: return
        if (payload.fromPubkeyHex.lowercase() != senderPubkey) return
        val noiseKeyBytes = ContactIdentityResolver.bytesFromHex(payload.fromNoiseKeyHex) ?: return
        val signingKey = verifiedSigningKeyOrNull(
            payload.requestId, payload.fromPubkeyHex, payload.fromNoiseKeyHex,
            payload.fromSigningKeyHex, payload.popSignatureHex, payload.createdAtMs
        ) ?: run {
            Log.w(TAG, "dropping friend accept: identity PoP invalid")
            return
        }

        val current = AppStateStore.friendRequests.value
        // Match by requestId only: the outgoing row stores the invite npub,
        // the accept carries the accepter's real npub, so they differ.
        val match = current.firstOrNull {
            it.direction == FriendRequestDirection.OUTGOING &&
                it.requestId == payload.requestId &&
                it.status == FriendRequestStatus.PENDING
        } ?: return

        val updated = current.map {
            if (it.requestId == match.requestId) it.copy(
                status = FriendRequestStatus.ACCEPTED,
                remotePubkeyHex = payload.fromPubkeyHex.lowercase(),
                remoteNickname = payload.fromNickname,
                remoteNoiseKeyHex = payload.fromNoiseKeyHex.lowercase(),
                remoteSigningKeyHex = signingKey
            ) else it
        }
        AppStateStore.setFriendRequests(updated)
        dataManager.saveFriendRequests(updated)

        // The two sides are now mutual favorites, so the ordinary Nostr DM
        // path (which requires mutual-favorite status) works from here on.
        FavoritesPersistenceService.shared.updateFavoriteStatus(noiseKeyBytes, payload.fromNickname, true)
        FavoritesPersistenceService.shared.updatePeerFavoritedUs(noiseKeyBytes, true)
        FavoritesPersistenceService.shared.updateNostrPublicKey(noiseKeyBytes, payload.fromPubkeyHex.lowercase())
        if (signingKey.isNotBlank()) {
            FavoritesPersistenceService.shared.updateSigningKey(noiseKeyBytes, signingKey)
        }

        // S5: challenge the accepter to prove Noise-key possession.
        if (signingKey.isNotBlank()) {
            issueIdentityPopChallenge(
                tuple = IdentityTuple(
                    requestId = payload.requestId,
                    nostrPubkeyHex = payload.fromPubkeyHex.lowercase(),
                    noiseKeyHex = payload.fromNoiseKeyHex.lowercase(),
                    signingKeyHex = signingKey
                ),
                recipientPubkeyHex = payload.fromPubkeyHex.lowercase()
            )
        }

        val conversationID = ContactDirectory.canonicalConversationId(
            ContactIdentityResolver.contactConversationIdForNoiseKey(noiseKeyBytes)
        )
        val displayName = payload.fromNickname.takeIf { it.isNotBlank() } ?: "Unknown"
        val systemMessage = BitchatMessage(
            sender = "system",
            content = "$displayName accepted. You can chat now.",
            timestamp = Date(),
            isRelay = false,
            isPrivate = true,
            senderPeerID = conversationID
        )
        withContext(Dispatchers.Main) {
            privateChatManager.handleIncomingPrivateMessageDurably(
                message = systemMessage,
                suppressUnread = true,
                origin = PrivateMessageOrigin.NOSTR
            )
        }
    }

    /**
     * Issue an X25519 identity PoP challenge to a new friend (S5):
     * ephemeral keypair + fresh nonce, expected secret registered
     * single-use, challenge sent by hidden DM. The ephemeral private
     * key is dropped after computing the expected secret.
     */
    private fun issueIdentityPopChallenge(tuple: IdentityTuple, recipientPubkeyHex: String) {
        val (ephemeralPrivate, ephemeralPublic) =
            encryptionService.generateEphemeralX25519KeyPair() ?: return
        val claimantNoiseKey = ContactIdentityResolver.bytesFromHex(tuple.noiseKeyHex) ?: return
        val sharedSecret = encryptionService.x25519SharedSecret(ephemeralPrivate, claimantNoiseKey)
            ?: return
        val nonceHex = IdentityProof.newChallengeNonceHex()
        val ephemeralPublicHex = ephemeralPublic.joinToString("") { "%02x".format(it) }
        if (!IdentityChallengeRegistry.verifier.register(
                tuple, nonceHex, ephemeralPublicHex, sharedSecret
            )
        ) {
            return
        }
        NostrTransport.getInstance(application).sendIdentityPop(
            recipientPubkeyHex,
            IdentityPopCodec.encodeChallenge(
                IdentityPopChallengePayload(
                    requestId = tuple.requestId,
                    nostrPubkeyHex = tuple.nostrPubkeyHex,
                    noiseKeyHex = tuple.noiseKeyHex,
                    signingKeyHex = tuple.signingKeyHex,
                    nonceHex = nonceHex,
                    ephemeralPublicKeyHex = ephemeralPublicHex
                )
            )
        )
        Log.d(TAG, "identity PoP challenge issued for request ${tuple.requestId.take(8)}…")
    }

    /**
     * Answer an identity PoP challenge — only when the tuple is
     * exactly our own identity (Nostr + Noise + signing keys). A
     * challenge naming anyone else is dropped silently: answering it
     * would prove nothing and could be used as a DH oracle.
     */
    private fun handleIdentityPopChallenge(
        content: String,
        senderPubkey: String,
        identity: NostrIdentity
    ) {
        val payload = IdentityPopCodec.decodeChallenge(content) ?: return
        val ownNoiseHex = encryptionService.getStaticPublicKey()
            ?.joinToString("") { "%02x".format(it) } ?: return
        val ownSigningHex = encryptionService.getSigningPublicKey()
            ?.joinToString("") { "%02x".format(it) } ?: return
        val tuple = payload.tuple().normalized()
        if (tuple.nostrPubkeyHex != identity.publicKeyHex.lowercase() ||
            tuple.noiseKeyHex != ownNoiseHex.lowercase() ||
            tuple.signingKeyHex != ownSigningHex.lowercase()
        ) {
            Log.w(TAG, "dropping identity PoP challenge: tuple is not our identity")
            return
        }
        val ephemeralPublic = ContactIdentityResolver.bytesFromHex(payload.ephemeralPublicKeyHex)
            ?: return
        val sharedSecret = encryptionService.noiseX25519SharedSecret(ephemeralPublic) ?: return
        val response = IdentityProof.x25519Response(
            tuple, payload.nonceHex, payload.ephemeralPublicKeyHex, sharedSecret
        ) ?: return
        NostrTransport.getInstance(application).sendIdentityPop(
            senderPubkey,
            IdentityPopCodec.encodeResponse(
                IdentityPopResponsePayload(payload.requestId, response)
            )
        )
        Log.d(TAG, "identity PoP challenge answered for request ${payload.requestId.take(8)}…")
    }

    /**
     * Verify an identity PoP response against the single-use registry.
     * Success marks the contact's Noise binding verified; failure
     * (wrong, replayed, expired, unknown request) is logged and the
     * binding stays unverified — fail closed.
     */
    private fun handleIdentityPopResponse(content: String, senderPubkey: String) {
        val payload = IdentityPopCodec.decodeResponse(content) ?: return
        val ok = IdentityChallengeRegistry.verifier.verifyAndConsume(
            payload.requestId, payload.responseHex
        )
        if (!ok) {
            Log.w(TAG, "identity PoP response rejected for request ${payload.requestId.take(8)}…")
            return
        }
        val noiseKey = FavoritesPersistenceService.shared.findNoiseKey(senderPubkey)
        if (noiseKey != null) {
            FavoritesPersistenceService.shared.markNoiseVerified(noiseKey)
        }
        Log.d(TAG, "identity PoP verified for request ${payload.requestId.take(8)}…")
    }

    /**
     * Handle one complete file packet received over Nostr — either a whole
     * FILE_TRANSFER payload, or a FILE_TRANSFER_CHUNK stream reassembled
     * by [mediaReassembly]. Same save + message path for both, so a voice
     * note arriving over Nostr displays exactly like one from the mesh.
     */
    private suspend fun handleFileTransferPayload(
        data: ByteArray,
        conversationID: String,
        senderNickname: String,
        timestamp: Date,
        senderPubkey: String
    ) {
        // Properly handle encrypted file transfer
        val file = BitchatFilePacket.decode(data)
        if (file != null) {
            val uniqueMsgId = java.util.UUID.randomUUID().toString().uppercase()
            val savedPath = com.bitchat.android.features.file.FileUtils.saveIncomingFile(application, file)
            val message = BitchatMessage(
                id = uniqueMsgId,
                sender = senderNickname,
                content = savedPath,
                type = com.bitchat.android.features.file.FileUtils.messageTypeForMime(file.mimeType),
                timestamp = timestamp,
                isRelay = false,
                isPrivate = true,
                recipientNickname = state.getNicknameValue(),
                senderPeerID = conversationID,
                senderNostrPubkey = senderPubkey
            )
            Log.d(TAG, "📄 Saved Nostr encrypted incoming file to $savedPath (msgId=$uniqueMsgId)")
            val admitted = withContext(Dispatchers.Main) {
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = message,
                    suppressUnread = false,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
            if (!admitted) {
                com.bitchat.android.features.file.FileUtils.deleteStoredMediaPaths(
                    application,
                    listOf(savedPath)
                )
            }
        } else {
            Log.w(TAG, "Failed to decode Nostr file transfer from $conversationID")
        }
    }

    private suspend fun processNoisePayload(
        payload: NoisePayload,
        conversationID: String,
        senderNickname: String,
        timestamp: Date,
        senderPubkey: String,
        recipientIdentity: NostrIdentity
    ) {
        when (payload.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val pm = PrivateMessagePacket.decode(payload.data) ?: run {
                    Log.w(TAG, "Gift-wrap DM dropped: private message decode failed (${payload.data.size} bytes)")
                    return
                }
                val existingMessages = state.getPrivateChatsValue()[conversationID] ?: emptyList()
                if (existingMessages.any { it.id == pm.messageID }) return

                val favoriteControl = FavoriteControlMessage.parse(pm.content)
                if (favoriteControl != null) {
                    val admitted = handleFavoriteControl(
                        favoriteControl,
                        conversationID,
                        senderNickname,
                        timestamp,
                        senderPubkey
                    )
                    if (!admitted) return
                    if (!seenStore.hasDelivered(pm.messageID)) {
                        val nostrTransport = NostrTransport.getInstance(application)
                        nostrTransport.sendDeliveryAckGeohash(pm.messageID, senderPubkey, recipientIdentity)
                        seenStore.markDelivered(pm.messageID)
                    }
                    return
                }

                // Group key-bundle DMs are consumed here, never rendered as
                // chat messages. The sender is authenticated by the gift-wrap
                // seal: senderPubkey is the verified Nostr pubkey.
                if (groupBundleConsumer?.tryConsumeBundle(null, senderPubkey, pm.content) == true) {
                    return
                }

                // Group removal notices are consumed here too, never
                // rendered as chat messages.
                if (groupRemovalNoticeConsumer?.tryConsumeRemovalNotice(null, senderPubkey, pm.content) == true) {
                    return
                }

                // Group pull requests (S3) are consumed here too. The
                // key manager authorizes against the roster; a denied
                // request still never reaches the transcript.
                if (groupPullRequestConsumer?.tryConsumePullRequest(null, senderPubkey, pm.content) == true) {
                    return
                }

                // Moments key request/grant/re-publish DMs are consumed
                // here too, never rendered. Manager authorizes friends.
                if (momentsDmConsumer?.invoke(senderPubkey, pm.content) == true) {
                    return
                }

                val message = BitchatMessage(
                    id = pm.messageID,
                    sender = senderNickname,
                    content = pm.content,
                    timestamp = timestamp,
                    isRelay = false,
                    isPrivate = true,
                    recipientNickname = state.getNicknameValue(),
                    senderPeerID = conversationID,
                    senderNostrPubkey = senderPubkey,
                    deliveryStatus = DeliveryStatus.Delivered(to = state.getNicknameValue() ?: "Unknown", at = Date())
                )

                val isViewing = state.getSelectedPrivateChatPeerValue() == conversationID
                val suppressUnread = seenStore.hasBeenReadLocally(pm.messageID)

                val admitted = withContext(Dispatchers.Main) {
                    privateChatManager.handleIncomingPrivateMessageDurably(
                        message = message,
                        suppressUnread = suppressUnread,
                        origin = PrivateMessageOrigin.NOSTR
                    )
                }
                if (!admitted) return

                if (!seenStore.hasDelivered(pm.messageID)) {
                    val nostrTransport = NostrTransport.getInstance(application)
                    nostrTransport.sendDeliveryAckGeohash(pm.messageID, senderPubkey, recipientIdentity)
                    seenStore.markDelivered(pm.messageID)
                }

                if (isViewing && !suppressUnread) {
                    val nostrTransport = NostrTransport.getInstance(application)
                    nostrTransport.sendReadReceiptGeohash(pm.messageID, senderPubkey, recipientIdentity)
                    seenStore.markReadLocally(pm.messageID)
                    seenStore.markReadReceiptSent(pm.messageID)
                }
            }
            NoisePayloadType.DELIVERED -> {
                val messageId = String(payload.data, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    updateDeliveryStatus(
                        messageId,
                        DeliveryStatus.Delivered(conversationID, Date())
                    )
                }
            }
            NoisePayloadType.READ_RECEIPT -> {
                val messageId = String(payload.data, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    updateDeliveryStatus(
                        messageId,
                        DeliveryStatus.Read(conversationID, Date())
                    )
                }
            }
            NoisePayloadType.FILE_TRANSFER -> {
                handleFileTransferPayload(payload.data, conversationID, senderNickname, timestamp, senderPubkey)
            }
            NoisePayloadType.FILE_TRANSFER_CHUNK -> {
                // Chunked private media over Nostr (voice notes / images /
                // files sent when the sender has no mesh route). Strangers
                // drop here, like the profile-sync branches: only a known
                // favorite resolves to a peer ID.
                val peerID = com.bitchat.android.favorites.FavoritesPersistenceService.shared
                    .findPeerIDForNostrPubkey(senderPubkey) ?: return
                val chunk = com.bitchat.android.model.ChunkedPayload.decodeChunk(
                    payload.data,
                    com.bitchat.android.services.NostrMediaSender.MAX_NOSTR_MEDIA_BYTES
                ) ?: run {
                    Log.w(TAG, "Dropping malformed media chunk from ${peerID.take(8)}")
                    return
                }
                val completed = mediaReassembly.add(chunk) ?: return
                Log.d(TAG, "Reassembled ${completed.size}-byte media file from ${peerID.take(8)} (${chunk.total} chunks)")
                handleFileTransferPayload(completed, conversationID, senderNickname, timestamp, senderPubkey)
            }
            // Profile sync (lazy avatar sync): only for peers we know. The
            // sender's Nostr pubkey must resolve to a mesh peer ID — a
            // favorite, or an active member of a group we also belong to
            // (two members need not be contacts; the roster carries their
            // keys). conversationID here is a `nostr_<hex>` key, not the
            // peer ID, and strangers resolve to null and are ignored.
            // Background, low priority; malformed payloads are dropped.
            NoisePayloadType.PROFILE_REQUEST -> {
                val peerID = profilePeerIdForSender(senderPubkey) ?: return
                val cachedVersion =
                    com.bitchat.android.model.ProfileSync.decodeRequest(payload.data)
                        ?: return
                val profileSync = com.bitchat.android.services.ProfileSyncManager.getInstance(application)
                profileSync.replyOverNostr(peerID, cachedVersion)
            }

            NoisePayloadType.PROFILE_ANNOUNCE -> {
                val peerID = profilePeerIdForSender(senderPubkey) ?: return
                val announce =
                    com.bitchat.android.model.ProfileSync.decodeAnnounce(payload.data)
                        ?: return
                val profileSync = com.bitchat.android.services.ProfileSyncManager.getInstance(application)
                profileSync.onProfileAnnounce(peerID, announce)
            }

            NoisePayloadType.PROFILE_RESPONSE -> {
                val peerID = profilePeerIdForSender(senderPubkey) ?: return
                val profileSync = com.bitchat.android.services.ProfileSyncManager.getInstance(application)
                profileSync.onProfileResponse(peerID, payload.data)
            }

            NoisePayloadType.PROFILE_RESPONSE_CHUNK -> {
                val peerID = profilePeerIdForSender(senderPubkey) ?: return
                val profileSync = com.bitchat.android.services.ProfileSyncManager.getInstance(application)
                profileSync.onProfileChunk(peerID, payload.data)
            }

            NoisePayloadType.VERIFY_CHALLENGE,
            NoisePayloadType.VERIFY_RESPONSE,
            NoisePayloadType.VOICE_FRAME,
            NoisePayloadType.PEER_STATE -> Unit // Peer state is bound to a live mesh Noise generation.
        }
    }

    /**
     * Peer ID for a profile-sync sender: a known favorite, or an active
     * member of a group we also belong to (roster-scoped, fail closed
     * for strangers and removed members).
     */
    private fun profilePeerIdForSender(senderPubkey: String): String? =
        com.bitchat.android.favorites.FavoritesPersistenceService.shared
            .findPeerIDForNostrPubkey(senderPubkey)
            ?: try {
                com.bitchat.android.services.GroupKeyManager
                    .getInstance(application)
                    .peerIdForGroupMemberNostrPubkey(senderPubkey)
            } catch (_: Exception) {
                null
            }

    private suspend fun handleFavoriteControl(
        control: FavoriteControlMessage,
        conversationID: String,
        senderNickname: String,
        timestamp: Date,
        senderPubkey: String
    ): Boolean {
        return try {
            val senderNpub = control.npub ?: ContactIdentityResolver.npubFromHex(senderPubkey)
            val noiseKey = senderNpub?.let { FavoritesPersistenceService.shared.findNoiseKey(it) }
                ?: FavoritesPersistenceService.shared.findNoiseKey(senderPubkey)

            if (noiseKey == null) {
                Log.w(TAG, "Favorite notification from Nostr sender without known Noise key: ${senderPubkey.take(16)}...")
                return false
            }

            FavoritesPersistenceService.shared.updatePeerFavoritedUs(noiseKey, control.isFavorite)
            senderNpub?.let { FavoritesPersistenceService.shared.updateNostrPublicKey(noiseKey, it) }
            val targetConversationID = ContactDirectory.canonicalConversationId(conversationID)

            val relationship = FavoritesPersistenceService.shared.getFavoriteStatus(noiseKey)
            val displayName = relationship
                ?.peerNickname
                ?.takeUnless { it.equals("Unknown", ignoreCase = true) }
                ?: senderNickname
            val guidance = if (control.isFavorite) {
                if (relationship?.isFavorite == true) {
                    " - mutual! You can continue DMs via Nostr when out of mesh."
                } else {
                    " - favorite back to continue DMs later."
                }
            } else {
                ". DMs over Nostr will pause unless you both favorite again."
            }
            val action = if (control.isFavorite) "favorited" else "unfavorited"
            val systemMessage = BitchatMessage(
                sender = "system",
                content = "$displayName $action you$guidance",
                timestamp = timestamp,
                isRelay = false,
                isPrivate = true,
                senderPeerID = targetConversationID
            )

            withContext(Dispatchers.Main) {
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = systemMessage,
                    suppressUnread = true,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle Nostr favorite notification: ${e.message}")
            false
        }
    }

    private fun base64URLDecode(input: String): ByteArray? {
        return try {
            val padded = input.replace("-", "+")
                .replace("_", "/")
                .let { str ->
                    val padding = (4 - str.length % 4) % 4
                    str + "=".repeat(padding)
                }
            android.util.Base64.decode(padded, android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode base64url: ${e.message}")
            null
        }
    }
}
