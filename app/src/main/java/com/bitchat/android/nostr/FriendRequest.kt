package com.bitchat.android.nostr

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

/**
 * One-time invite code (一次性邀请码) friend requests.
 *
 * A request travels as a NIP-17 gift wrap whose rumor content is a plain text
 * line: "linkz-friend-request:{json}" or "linkz-friend-accept:{json}".
 *
 * No Noise session is involved: the two sides have never met over BLE, so
 * there is no shared Noise state and no peerID mapping yet. Confidentiality
 * and sender authentication come from the gift wrap itself (NIP-44 seal +
 * signature), and the rumor's pubkey is the sender's real Nostr identity.
 *
 * The request/accept JSONs carry each side's Noise public key. On accept,
 * both sides store the other as a mutual favorite keyed by that Noise key,
 * so the ordinary mutual-favorite Nostr DM path works afterwards with no
 * parallel transport.
 *
 * S5 (2026-12-21): both payloads also carry `fromSigningKey` (the sender's
 * Ed25519 signing public key, additive — old readers ignore it) and
 * `popSignature`, an Ed25519 proof of possession over the identity tuple
 * (see model/IdentityProof). A payload whose signing key is present but
 * whose proof does not verify is dropped, never stored. Payloads from
 * old builds carry neither field and decode with empty strings: the
 * contact simply has no known signing key (legacy limit).
 *
 * Requests live 7 days, like WeChat's QR codes, then expire.
 */

enum class FriendRequestDirection { INCOMING, OUTGOING }

enum class FriendRequestStatus { PENDING, ACCEPTED, DECLINED }

data class FriendRequest(
    val requestId: String,
    /** Remote party's real Nostr pubkey, lowercase hex. */
    val remotePubkeyHex: String,
    val remoteNickname: String,
    /** Remote party's Noise public key, lowercase hex. Exchanged so the two sides can DM after accept. */
    val remoteNoiseKeyHex: String,
    /**
     * Remote party's Ed25519 signing public key, lowercase hex (S5).
     * Empty when unknown (old build, or not yet exchanged). Persisted
     * rows written before S5 decode this as null; readers normalize.
     */
    val remoteSigningKeyHex: String = "",
    /** Verification greeting attached to the request. Empty for outgoing rows we did not write. */
    val greeting: String,
    val createdAtMs: Long,
    val direction: FriendRequestDirection,
    val status: FriendRequestStatus = FriendRequestStatus.PENDING
) {
    /** Pending requests expire 7 days after they were sent. Expired is derived, never stored. */
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        status == FriendRequestStatus.PENDING &&
            nowMs - createdAtMs > FriendRequestProtocol.REQUEST_VALIDITY_MS
}

/** Wire payload of a friend request (gift-wrapped to a one-time invite npub). */
data class FriendRequestPayload(
    @SerializedName("v") val version: Int = 1,
    @SerializedName("requestId") val requestId: String,
    /** Sender's real Nostr pubkey, lowercase hex. */
    @SerializedName("fromNpub") val fromPubkeyHex: String,
    @SerializedName("fromNickname") val fromNickname: String,
    /** Sender's Noise public key, lowercase hex. */
    @SerializedName("fromNoiseKey") val fromNoiseKeyHex: String,
    @SerializedName("greeting") val greeting: String = "",
    @SerializedName("createdAt") val createdAtMs: Long,
    /** Sender's Ed25519 signing public key, lowercase hex (S5, additive). Empty from old builds. */
    @SerializedName("fromSigningKey") val fromSigningKeyHex: String = "",
    /** Ed25519 PoP signature hex over the identity tuple (S5). Empty from old builds. */
    @SerializedName("popSignature") val popSignatureHex: String = ""
)

/** Wire payload of a friend-request acceptance (gift-wrapped to the requester's real npub). */
data class FriendAcceptPayload(
    @SerializedName("v") val version: Int = 1,
    @SerializedName("requestId") val requestId: String,
    /** Accepter's real Nostr pubkey, lowercase hex. */
    @SerializedName("fromNpub") val fromPubkeyHex: String,
    @SerializedName("fromNickname") val fromNickname: String,
    /** Accepter's Noise public key, lowercase hex. */
    @SerializedName("fromNoiseKey") val fromNoiseKeyHex: String,
    @SerializedName("createdAt") val createdAtMs: Long,
    /** Accepter's Ed25519 signing public key, lowercase hex (S5, additive). Empty from old builds. */
    @SerializedName("fromSigningKey") val fromSigningKeyHex: String = "",
    /** Ed25519 PoP signature hex over the identity tuple (S5). Empty from old builds. */
    @SerializedName("popSignature") val popSignatureHex: String = ""
)

object FriendRequestProtocol {
    const val REQUEST_PREFIX = "linkz-friend-request:"
    const val ACCEPT_PREFIX = "linkz-friend-accept:"

    /** 7 days, matching WeChat's QR code validity. */
    const val REQUEST_VALIDITY_MS = 7L * 24 * 60 * 60 * 1000

    private val gson = Gson()

    fun encodeRequest(payload: FriendRequestPayload): String =
        REQUEST_PREFIX + gson.toJson(payload)

    fun decodeRequest(content: String): FriendRequestPayload? {
        if (!content.startsWith(REQUEST_PREFIX)) return null
        return try {
            gson.fromJson(content.removePrefix(REQUEST_PREFIX), FriendRequestPayload::class.java)
                ?.normalized()
                ?.takeIf { it.version == 1 && it.requestId.isNotBlank() && it.fromPubkeyHex.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeAccept(payload: FriendAcceptPayload): String =
        ACCEPT_PREFIX + gson.toJson(payload)

    fun decodeAccept(content: String): FriendAcceptPayload? {
        if (!content.startsWith(ACCEPT_PREFIX)) return null
        return try {
            gson.fromJson(content.removePrefix(ACCEPT_PREFIX), FriendAcceptPayload::class.java)
                ?.normalized()
                ?.takeIf { it.version == 1 && it.requestId.isNotBlank() && it.fromPubkeyHex.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}


/**
 * Gson absent-field normalization: payloads from old builds have no
 * `fromSigningKey`/`popSignature`, which decode as null despite the
 * Kotlin defaults. Never let those nulls reach a caller.
 */
private fun FriendRequestPayload.normalized(): FriendRequestPayload = copy(
    fromSigningKeyHex = fromSigningKeyHex ?: "",
    popSignatureHex = popSignatureHex ?: "",
    greeting = greeting ?: ""
)

private fun FriendAcceptPayload.normalized(): FriendAcceptPayload = copy(
    fromSigningKeyHex = fromSigningKeyHex ?: "",
    popSignatureHex = popSignatureHex ?: ""
)
