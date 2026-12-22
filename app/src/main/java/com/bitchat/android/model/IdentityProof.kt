package com.bitchat.android.model

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * S5 identity proof (plan v16 §1.1, `fromSigningKey` adopted 2026-12-21):
 * binding a contact's THREE keys — Nostr pubkey, Noise (X25519) key, and
 * Ed25519 signing key — with proof of possession of the two non-Nostr
 * private keys. The Nostr seal signature on the friend exchange proves
 * the Nostr key sent the payload; it proves nothing about the advertised
 * Noise or signing keys, so both need their own proof, bound to the same
 * tuple `(requestId, Nostr pubkey, Noise key, signing key)`:
 *
 * 1. **Ed25519 proof** — a signature by the advertised signing private
 *    key over [IdentityProof.ed25519ProofBytes]. It rides inside the
 *    friend request/accept payload itself: the requestId is single-use
 *    (matched once, then the request is consumed/accepted), so a replay
 *    of the same payload proves nothing new and binds no other tuple.
 * 2. **X25519 proof** — a challenge/response: the verifier generates an
 *    ephemeral X25519 keypair and a fresh 32-byte nonce; the claimant
 *    answers with HMAC-SHA256 keyed by the ECDH shared secret between
 *    its Noise private key and the verifier's ephemeral public key, over
 *    [IdentityProof.x25519ResponseBytes]. Only the holder of the Noise
 *    private key can compute that secret. Challenges are single-use and
 *    expire ([IdentityChallengeVerifier]); a response for a different
 *    request, tuple, nonce, or ephemeral key fails closed.
 *
 * Exact byte layouts are protocol: canonical length-prefixed fields
 * ([GroupChat.canonicalBytes]) under domain [IDENTITY_POP_DOMAIN] with a
 * proof-kind field, so an Ed25519 proof can never be replayed as an
 * X25519 response or vice versa. Changing any layout needs a domain bump.
 *
 * This file is pure logic in `model/` (wear-shared): Kotlin +
 * `java.security`/`javax.crypto` only. Ed25519 sign/verify and the X25519
 * agreement itself are injected by production callers
 * (`EncryptionService`), matching [GroupKeyBundle.verifySignature].
 */

/** Domain separation for both identity proofs (plan §1.1). */
const val IDENTITY_POP_DOMAIN: String = "LinkZ-Group-Identity-PoP-v1"

/** Challenge nonce size: fresh random 32 bytes per challenge (plan §1.1). */
const val IDENTITY_POP_NONCE_BYTES: Int = 32

/** A pending X25519 challenge dies after this long; responses after it fail closed. */
const val IDENTITY_POP_CHALLENGE_TTL_MS: Long = 5L * 60 * 1000

/**
 * The three-key identity tuple both proofs bind, plus the friend-exchange
 * request it belongs to. All keys lowercase hex, 32 bytes each.
 */
data class IdentityTuple(
    val requestId: String,
    val nostrPubkeyHex: String,
    val noiseKeyHex: String,
    val signingKeyHex: String
) {
    /** True when every key is exactly 32 bytes of hex and the request id is present. */
    fun isWellFormed(): Boolean =
        requestId.isNotBlank() &&
            nostrPubkeyHex.hexToBytesOrNull()?.size == 32 &&
            noiseKeyHex.hexToBytesOrNull()?.size == 32 &&
            signingKeyHex.hexToBytesOrNull()?.size == 32

    /** Lowercased copy, so proofs compare equal regardless of sender casing. */
    fun normalized(): IdentityTuple = copy(
        nostrPubkeyHex = nostrPubkeyHex.lowercase(),
        noiseKeyHex = noiseKeyHex.lowercase(),
        signingKeyHex = signingKeyHex.lowercase()
    )
}

object IdentityProof {

    /**
     * Exact bytes the Ed25519 proof signs:
     * canonical(domain, "ed25519", requestId, nostr, noise, signing,
     * createdAtMs). [createdAtMs] is the payload's own timestamp, so the
     * proof cannot be lifted into a later payload for the same tuple.
     */
    fun ed25519ProofBytes(tuple: IdentityTuple, createdAtMs: Long): ByteArray {
        val t = tuple.normalized()
        return GroupChat.canonicalBytes(
            IDENTITY_POP_DOMAIN,
            "ed25519",
            t.requestId,
            t.nostrPubkeyHex,
            t.noiseKeyHex,
            t.signingKeyHex,
            createdAtMs.toString()
        )
    }

    /** Sign the Ed25519 proof. [signer] is production `EncryptionService.signData`. */
    fun signEd25519Proof(
        tuple: IdentityTuple,
        createdAtMs: Long,
        signer: (ByteArray) -> ByteArray?
    ): String? {
        if (!tuple.isWellFormed()) return null
        return signer(ed25519ProofBytes(tuple, createdAtMs))?.toHexString()
    }

    /**
     * Verify an Ed25519 proof against the tuple's advertised signing key.
     * Fail closed on malformed tuple, missing/malformed signature, or a
     * verifier error. [verifier] is `(signature, data, publicKeyBytes)`.
     */
    fun verifyEd25519Proof(
        tuple: IdentityTuple,
        createdAtMs: Long,
        signatureHex: String?,
        verifier: (ByteArray, ByteArray, ByteArray) -> Boolean
    ): Boolean {
        if (!tuple.isWellFormed()) return false
        val signature = signatureHex?.hexToBytesOrNull() ?: return false
        if (signature.size != 64) return false
        val publicKey = tuple.signingKeyHex.hexToBytesOrNull() ?: return false
        return try {
            verifier(signature, ed25519ProofBytes(tuple, createdAtMs), publicKey)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Exact bytes the X25519 response MACs:
     * canonical(domain, "x25519", requestId, nostr, noise, signing,
     * nonceHex, ephemeralPublicKeyHex). Binding the ephemeral key stops
     * a response being replayed against a different challenge that
     * happens to reuse a nonce.
     */
    fun x25519ResponseBytes(
        tuple: IdentityTuple,
        nonceHex: String,
        ephemeralPublicKeyHex: String
    ): ByteArray {
        val t = tuple.normalized()
        return GroupChat.canonicalBytes(
            IDENTITY_POP_DOMAIN,
            "x25519",
            t.requestId,
            t.nostrPubkeyHex,
            t.noiseKeyHex,
            t.signingKeyHex,
            nonceHex.lowercase(),
            ephemeralPublicKeyHex.lowercase()
        )
    }

    /**
     * The claimant's X25519 response: HMAC-SHA256 hex keyed by
     * [sharedSecret] (ECDH of claimant Noise private × verifier
     * ephemeral public), over [x25519ResponseBytes]. Null on any
     * malformed input.
     */
    fun x25519Response(
        tuple: IdentityTuple,
        nonceHex: String,
        ephemeralPublicKeyHex: String,
        sharedSecret: ByteArray
    ): String? {
        if (!tuple.isWellFormed()) return null
        if (nonceHex.hexToBytesOrNull()?.size != IDENTITY_POP_NONCE_BYTES) return null
        if (ephemeralPublicKeyHex.hexToBytesOrNull()?.size != 32) return null
        if (sharedSecret.isEmpty()) return null
        return hmacSha256Hex(
            sharedSecret,
            x25519ResponseBytes(tuple, nonceHex, ephemeralPublicKeyHex)
        )
    }

    /**
     * Verify a claimant response against the verifier's copy of the
     * shared secret (ECDH of verifier ephemeral private × claimant
     * Noise public). Constant-time compare; fail closed on malformed
     * input.
     */
    fun verifyX25519Response(
        tuple: IdentityTuple,
        nonceHex: String,
        ephemeralPublicKeyHex: String,
        sharedSecret: ByteArray,
        responseHex: String?
    ): Boolean {
        val expected = x25519Response(tuple, nonceHex, ephemeralPublicKeyHex, sharedSecret)
            ?: return false
        val actual = responseHex?.lowercase() ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8)
        )
    }

    /** Fresh challenge nonce, lowercase hex. */
    fun newChallengeNonceHex(random: SecureRandom = SecureRandom()): String {
        val nonce = ByteArray(IDENTITY_POP_NONCE_BYTES)
        random.nextBytes(nonce)
        return nonce.toHexString()
    }

    private fun hmacSha256Hex(key: ByteArray, data: ByteArray): String? = try {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.doFinal(data).toHexString()
    } catch (_: Exception) {
        null
    }
}

/**
 * Verifier-side single-use challenge state for the X25519 proof. One
 * pending challenge per requestId; [verifyAndConsume] removes the
 * challenge whether the response is right, wrong, or expired, so a
 * response can never be replayed and a wrong guess burns the challenge
 * (the claimant must be re-challenged). The verifier keeps the shared
 * secret it computed from its ephemeral private key; the ephemeral
 * private key itself is never stored here.
 */
class IdentityChallengeVerifier(
    private val ttlMs: Long = IDENTITY_POP_CHALLENGE_TTL_MS
) {
    private data class Pending(
        val tuple: IdentityTuple,
        val nonceHex: String,
        val ephemeralPublicKeyHex: String,
        val sharedSecret: ByteArray,
        val expiresAtMs: Long
    )

    private val pending = mutableMapOf<String, Pending>()

    /**
     * Register a fresh challenge. Returns false (and stores nothing) on
     * a malformed tuple/nonce/ephemeral key or empty secret. A new
     * challenge for the same request replaces the old one, which can
     * then never verify.
     */
    @Synchronized
    fun register(
        tuple: IdentityTuple,
        nonceHex: String,
        ephemeralPublicKeyHex: String,
        sharedSecret: ByteArray,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!tuple.isWellFormed()) return false
        if (nonceHex.hexToBytesOrNull()?.size != IDENTITY_POP_NONCE_BYTES) return false
        if (ephemeralPublicKeyHex.hexToBytesOrNull()?.size != 32) return false
        if (sharedSecret.isEmpty()) return false
        pending[tuple.requestId] = Pending(
            tuple = tuple.normalized(),
            nonceHex = nonceHex.lowercase(),
            ephemeralPublicKeyHex = ephemeralPublicKeyHex.lowercase(),
            sharedSecret = sharedSecret.copyOf(),
            expiresAtMs = nowMs + ttlMs
        )
        return true
    }

    /**
     * Verify [responseHex] for [requestId] and consume the challenge
     * either way. False when there is no pending challenge (never
     * issued, already consumed, or replaced), when it has expired, or
     * when the response does not match — including a response computed
     * for a different tuple, nonce, or ephemeral key.
     */
    @Synchronized
    fun verifyAndConsume(
        requestId: String,
        responseHex: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val challenge = pending.remove(requestId) ?: return false
        if (nowMs > challenge.expiresAtMs) return false
        return IdentityProof.verifyX25519Response(
            tuple = challenge.tuple,
            nonceHex = challenge.nonceHex,
            ephemeralPublicKeyHex = challenge.ephemeralPublicKeyHex,
            sharedSecret = challenge.sharedSecret,
            responseHex = responseHex
        )
    }

    /** Drop a pending challenge without verifying (request declined/expired). */
    @Synchronized
    fun cancel(requestId: String) {
        pending.remove(requestId)
    }
}

/** DM content prefix for an X25519 identity PoP challenge. Never rendered. */
const val IDENTITY_POP_CHALLENGE_PREFIX: String = "linkz-identity-pop-challenge:"

/** DM content prefix for an X25519 identity PoP response. Never rendered. */
const val IDENTITY_POP_RESPONSE_PREFIX: String = "linkz-identity-pop-response:"

/**
 * Wire payload of an X25519 challenge: the claimant tuple being tested,
 * the fresh nonce, and the verifier's ephemeral public key. Travels as
 * a plain gift-wrap rumor like the friend accept; the gift wrap
 * authenticates the verifier's Nostr key, and the claimant only answers
 * when the tuple is exactly its own identity.
 */
data class IdentityPopChallengePayload(
    val requestId: String,
    val nostrPubkeyHex: String,
    val noiseKeyHex: String,
    val signingKeyHex: String,
    val nonceHex: String,
    val ephemeralPublicKeyHex: String
) {
    fun tuple(): IdentityTuple =
        IdentityTuple(requestId, nostrPubkeyHex, noiseKeyHex, signingKeyHex)
}

/** Wire payload of an X25519 response: request id + HMAC hex. */
data class IdentityPopResponsePayload(
    val requestId: String,
    val responseHex: String
)

object IdentityPopCodec {
    private val gson = com.google.gson.Gson()

    fun encodeChallenge(payload: IdentityPopChallengePayload): String =
        IDENTITY_POP_CHALLENGE_PREFIX + gson.toJson(payload)

    fun decodeChallenge(content: String): IdentityPopChallengePayload? {
        if (!content.startsWith(IDENTITY_POP_CHALLENGE_PREFIX)) return null
        return try {
            gson.fromJson(
                content.removePrefix(IDENTITY_POP_CHALLENGE_PREFIX),
                IdentityPopChallengePayload::class.java
            )?.takeIf {
                it.tuple().isWellFormed() &&
                    it.nonceHex.hexToBytesOrNull()?.size == IDENTITY_POP_NONCE_BYTES &&
                    it.ephemeralPublicKeyHex.hexToBytesOrNull()?.size == 32
            }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeResponse(payload: IdentityPopResponsePayload): String =
        IDENTITY_POP_RESPONSE_PREFIX + gson.toJson(payload)

    fun decodeResponse(content: String): IdentityPopResponsePayload? {
        if (!content.startsWith(IDENTITY_POP_RESPONSE_PREFIX)) return null
        return try {
            gson.fromJson(
                content.removePrefix(IDENTITY_POP_RESPONSE_PREFIX),
                IdentityPopResponsePayload::class.java
            )?.takeIf { it.requestId.isNotBlank() && it.responseHex.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Process-wide pending X25519 challenges. The challenge is issued from
 * the UI layer (accept) or the DM handler (accept received) and the
 * response always lands in the DM handler, so the single-use state
 * lives in one shared registry. In-memory only: an app restart drops
 * pending challenges and their responses fail closed; the next friend
 * exchange re-challenges.
 */
object IdentityChallengeRegistry {
    val verifier = IdentityChallengeVerifier()
}
