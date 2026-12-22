package com.bitchat.android.model

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * S5 identity proof acceptance: Ed25519 PoP sign/verify, forged and
 * cross-request/cross-tuple rejection, X25519 challenge/response with
 * real agreement, single-use + expiry fail-closed, alias member
 * signature, and the legacy empty-signing-key path. Synthetic keys only.
 */
class IdentityProofTest {

    private val random = SecureRandom()

    private fun ed25519KeyPair(): Pair<ByteArray, ByteArray> {
        val keyGen = Ed25519KeyPairGenerator()
        keyGen.init(Ed25519KeyGenerationParameters(random))
        val keyPair = keyGen.generateKeyPair()
        return Pair(
            (keyPair.private as Ed25519PrivateKeyParameters).encoded,
            (keyPair.public as Ed25519PublicKeyParameters).encoded
        )
    }

    private fun x25519KeyPair(): Pair<ByteArray, ByteArray> {
        val keyGen = X25519KeyPairGenerator()
        keyGen.init(X25519KeyGenerationParameters(random))
        val keyPair = keyGen.generateKeyPair()
        return Pair(
            (keyPair.private as X25519PrivateKeyParameters).encoded,
            (keyPair.public as X25519PublicKeyParameters).encoded
        )
    }

    private fun sign(privateKey: ByteArray, data: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKey, 0))
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    private val verify: (ByteArray, ByteArray, ByteArray) -> Boolean =
        { signature, data, publicKey ->
            try {
                val verifier = Ed25519Signer()
                verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
                verifier.update(data, 0, data.size)
                verifier.verifySignature(signature)
            } catch (_: Exception) {
                false
            }
        }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun agree(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privateKey, 0))
        val secret = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(publicKey, 0), secret, 0)
        return secret
    }

    private val createdAtMs = 1_700_000_000_000L

    @Test
    fun `ed25519 proof verifies for the bound tuple`() {
        val (signingPrivate, signingPublic) = ed25519KeyPair()
        val tuple = IdentityTuple(
            requestId = "req-1",
            nostrPubkeyHex = "11".repeat(32),
            noiseKeyHex = "22".repeat(32),
            signingKeyHex = signingPublic.hex()
        )
        val signature = IdentityProof.signEd25519Proof(tuple, createdAtMs) { data ->
            sign(signingPrivate, data)
        }
        assertNotNull(signature)
        assertTrue(
            IdentityProof.verifyEd25519Proof(tuple, createdAtMs, signature, verify)
        )
    }

    @Test
    fun `ed25519 proof rejects forged key, cross-request, and tampered tuple`() {
        val (signingPrivate, signingPublic) = ed25519KeyPair()
        val (attackerPrivate, attackerPublic) = ed25519KeyPair()
        val tuple = IdentityTuple(
            requestId = "req-1",
            nostrPubkeyHex = "11".repeat(32),
            noiseKeyHex = "22".repeat(32),
            signingKeyHex = signingPublic.hex()
        )
        val signature = IdentityProof.signEd25519Proof(tuple, createdAtMs) { data ->
            sign(signingPrivate, data)
        }!!

        // Attacker signs the same tuple with their own key: the
        // advertised signing key does not match, verification fails.
        val forged = IdentityProof.signEd25519Proof(tuple, createdAtMs) { data ->
            sign(attackerPrivate, data)
        }!!
        assertFalse(IdentityProof.verifyEd25519Proof(tuple, createdAtMs, forged, verify))

        // Same proof replayed into a different request.
        assertFalse(
            IdentityProof.verifyEd25519Proof(
                tuple.copy(requestId = "req-2"), createdAtMs, signature, verify
            )
        )
        // Tuple tampered after signing (different Noise key claimed).
        assertFalse(
            IdentityProof.verifyEd25519Proof(
                tuple.copy(noiseKeyHex = "33".repeat(32)), createdAtMs, signature, verify
            )
        )
        // Signing key swapped for the attacker's.
        assertFalse(
            IdentityProof.verifyEd25519Proof(
                tuple.copy(signingKeyHex = attackerPublic.hex()),
                createdAtMs, signature, verify
            )
        )
        // Missing / malformed signature fails closed.
        assertFalse(IdentityProof.verifyEd25519Proof(tuple, createdAtMs, "", verify))
        assertFalse(IdentityProof.verifyEd25519Proof(tuple, createdAtMs, null, verify))
        assertFalse(IdentityProof.verifyEd25519Proof(tuple, createdAtMs, "zz", verify))
    }

    @Test
    fun `x25519 challenge response verifies once and only for its tuple`() {
        val (noisePrivate, noisePublic) = x25519KeyPair()
        val (ephemeralPrivate, ephemeralPublic) = x25519KeyPair()
        val tuple = IdentityTuple(
            requestId = "req-1",
            nostrPubkeyHex = "11".repeat(32),
            noiseKeyHex = noisePublic.hex(),
            signingKeyHex = "44".repeat(32)
        )
        val nonceHex = IdentityProof.newChallengeNonceHex(random)
        val verifierSecret = agree(ephemeralPrivate, noisePublic)
        val claimantSecret = agree(noisePrivate, ephemeralPublic)
        assertTrue(verifierSecret.contentEquals(claimantSecret))

        val verifier = IdentityChallengeVerifier()
        assertTrue(
            verifier.register(tuple, nonceHex, ephemeralPublic.hex(), verifierSecret, createdAtMs)
        )
        val response = IdentityProof.x25519Response(
            tuple, nonceHex, ephemeralPublic.hex(), claimantSecret
        )
        assertNotNull(response)
        assertTrue(verifier.verifyAndConsume("req-1", response, createdAtMs + 1_000))
        // Single-use: the same response never verifies twice.
        assertFalse(verifier.verifyAndConsume("req-1", response, createdAtMs + 2_000))

        // A response computed for a different tuple (cross-request)
        // does not verify against this challenge, and burns it.
        assertTrue(
            verifier.register(tuple, nonceHex, ephemeralPublic.hex(), verifierSecret, createdAtMs)
        )
        val crossResponse = IdentityProof.x25519Response(
            tuple.copy(requestId = "req-2"), nonceHex, ephemeralPublic.hex(), claimantSecret
        )
        assertFalse(verifier.verifyAndConsume("req-1", crossResponse, createdAtMs + 1_000))
        assertFalse(verifier.verifyAndConsume("req-1", response, createdAtMs + 1_000))
    }

    @Test
    fun `x25519 challenge expires and wrong secret fails closed`() {
        val (noisePrivate, noisePublic) = x25519KeyPair()
        val (ephemeralPrivate, ephemeralPublic) = x25519KeyPair()
        val tuple = IdentityTuple(
            requestId = "req-1",
            nostrPubkeyHex = "11".repeat(32),
            noiseKeyHex = noisePublic.hex(),
            signingKeyHex = "44".repeat(32)
        )
        val nonceHex = IdentityProof.newChallengeNonceHex(random)
        val verifier = IdentityChallengeVerifier(ttlMs = 60_000)
        assertTrue(
            verifier.register(
                tuple, nonceHex, ephemeralPublic.hex(),
                agree(ephemeralPrivate, noisePublic), createdAtMs
            )
        )
        val response = IdentityProof.x25519Response(
            tuple, nonceHex, ephemeralPublic.hex(), agree(noisePrivate, ephemeralPublic)
        )
        // Expired: even the correct response is rejected.
        assertFalse(verifier.verifyAndConsume("req-1", response, createdAtMs + 60_001))

        // Claimant who does not hold the Noise private key (wrong
        // secret) cannot produce a verifying response.
        assertTrue(
            verifier.register(
                tuple, nonceHex, ephemeralPublic.hex(),
                agree(ephemeralPrivate, noisePublic), createdAtMs
            )
        )
        val wrongSecretResponse = IdentityProof.x25519Response(
            tuple, nonceHex, ephemeralPublic.hex(), ByteArray(32) { 7 }
        )
        assertFalse(verifier.verifyAndConsume("req-1", wrongSecretResponse, createdAtMs + 1_000))
    }

    @Test
    fun `challenge and response codecs round trip and reject junk`() {
        val challenge = IdentityPopChallengePayload(
            requestId = "req-1",
            nostrPubkeyHex = "11".repeat(32),
            noiseKeyHex = "22".repeat(32),
            signingKeyHex = "33".repeat(32),
            nonceHex = "44".repeat(32),
            ephemeralPublicKeyHex = "55".repeat(32)
        )
        assertEquals(
            challenge,
            IdentityPopCodec.decodeChallenge(IdentityPopCodec.encodeChallenge(challenge))
        )
        val response = IdentityPopResponsePayload("req-1", "ab".repeat(32))
        assertEquals(
            response,
            IdentityPopCodec.decodeResponse(IdentityPopCodec.encodeResponse(response))
        )
        assertNull(IdentityPopCodec.decodeChallenge("hello"))
        assertNull(IdentityPopCodec.decodeResponse("hello"))
        assertNull(
            IdentityPopCodec.decodeChallenge(
                IDENTITY_POP_CHALLENGE_PREFIX + "{\"requestId\":\"x\"}"
            )
        )
    }

    @Test
    fun `alias event signature verifies against member signing key, forged fails`() {
        val (memberPrivate, memberPublic) = ed25519KeyPair()
        val (attackerPrivate, _) = ed25519KeyPair()
        val unsigned = GroupControlEvent(
            action = GroupControlEvent.ACTION_ALIAS,
            groupId = "group_" + "f".repeat(64),
            ownerEpoch = 1,
            ownerIdentity = "aa".repeat(32),
            rosterRevision = 3,
            controlSequence = 5,
            previousRosterHash = "bb".repeat(32),
            resultingRosterHash = "bb".repeat(32),
            currentKeyVersion = 2,
            deltaJson = GroupControlPayloadCodec.encodeAlias(GroupAliasPayload("Al", 10))
        )
        val signed = unsigned.withSignature { data -> sign(memberPrivate, data) }!!
        assertTrue(signed.verifySignature(memberPublic.hex(), verify))

        // Unsigned alias from a known-key member: handler rejects it.
        assertFalse(unsigned.verifySignature(memberPublic.hex(), verify))
        // Forged with another key.
        val forged = unsigned.withSignature { data -> sign(attackerPrivate, data) }!!
        assertFalse(forged.verifySignature(memberPublic.hex(), verify))
        // Alias text tampered after signing.
        val tampered = signed.copy(
            deltaJson = GroupControlPayloadCodec.encodeAlias(GroupAliasPayload("Mallory", 11))
        )
        assertFalse(tampered.verifySignature(memberPublic.hex(), verify))
    }

    @Test
    fun `legacy tuple without signing key is not well formed`() {
        // Old-build contact: no signing key exchanged. The handler
        // treats this as legacy (message-style auth), never as a
        // verified binding — the proof layer refuses it outright.
        val legacy = IdentityTuple(
            requestId = "req-1",
            nostrPubkeyHex = "11".repeat(32),
            noiseKeyHex = "22".repeat(32),
            signingKeyHex = ""
        )
        assertFalse(legacy.isWellFormed())
        assertNull(IdentityProof.signEd25519Proof(legacy, createdAtMs) { ByteArray(64) })
        assertFalse(
            IdentityProof.verifyEd25519Proof(legacy, createdAtMs, "ab".repeat(64), verify)
        )
    }
}
