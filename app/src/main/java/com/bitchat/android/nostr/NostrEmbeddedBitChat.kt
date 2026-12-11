package com.bitchat.android.nostr

import android.util.Base64
import android.util.Log
import com.bitchat.android.mesh.MeshPacketUtils
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.PrivateMessagePacket
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.services.ContactIdentityResolver
import java.security.SecureRandom
import java.util.*

/**
 * BitChat-over-Nostr Adapter
 */
object NostrEmbeddedBitChat {
    
    private const val TAG = "NostrEmbeddedBitChat"
    private const val SENDER_ID_SIZE = 8
    private val secureRandom = SecureRandom()
    
    /**
     * Encode any Noise payload as a Nostr DM envelope.
     *
     * Builds a `bitchat1:` base64url-encoded BitChat packet carrying the
     * given [NoisePayloadType] (PROFILE_REQUEST / PROFILE_ANNOUNCE /
     * PROFILE_RESPONSE / PROFILE_RESPONSE_CHUNK, FILE_TRANSFER_CHUNK, ...).
     * Returns null when either peer ID is blank or encoding fails.
     */
    fun encodePacketForNostr(
        type: NoisePayloadType,
        data: ByteArray,
        recipientPeerID: String,
        senderPeerID: String
    ): String? {
        if (recipientPeerID.isEmpty() || senderPeerID.isEmpty()) return null
        return try {
            val payload = NoisePayload(type, data)
            val payloadBytes = payload.encode()
            val recipientIDHex = normalizeRecipientPeerID(recipientPeerID)
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = hexStringToByteArray(senderPeerID),
                recipientID = hexStringToByteArray(recipientIDHex),
                timestamp = System.currentTimeMillis().toULong(),
                payload = payloadBytes,
                signature = null,
                ttl = 0u
            )
            // Same `bitchat1:` envelope as encodePMForNostr below; there is no
            // shared packet-to-string helper, so the two lines are repeated here.
            val data = packet.toBinaryData() ?: return null
            return "bitchat1:" + base64URLEncode(data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encode packet for Nostr: ${e.message}")
            null
        }
    }

    /**
     * Encode a profile-sync payload as a Nostr DM envelope.
     *
     * Like [encodePMForNostr] but for [NoisePayloadType.PROFILE_REQUEST] /
     * PROFILE_ANNOUNCE / PROFILE_RESPONSE / PROFILE_RESPONSE_CHUNK instead of
     * a chat message. Returns null when either peer ID is blank or encoding
     * fails.
     */
    fun encodeProfilePacketForNostr(
        type: NoisePayloadType,
        data: ByteArray,
        recipientPeerID: String,
        senderPeerID: String
    ): String? = encodePacketForNostr(type, data, recipientPeerID, senderPeerID)

    /**
     * Build a `bitchat1:` base64url-encoded BitChat packet carrying a private message for Nostr DMs.
     */
    fun encodePMForNostr(
        content: String,
        messageID: String,
        recipientPeerID: String,
        senderPeerID: String
    ): String? {
        try {
            // TLV-encode the private message
            val pm = PrivateMessagePacket(messageID = messageID, content = content)
            val tlv = pm.encode() ?: run {
                Log.e(TAG, "PM content too large to encode (${content.length} chars); not sent")
                return null
            }
            
            // Prefix with NoisePayloadType
            val payload = ByteArray(1 + tlv.size)
            payload[0] = NoisePayloadType.PRIVATE_MESSAGE.value.toByte()
            System.arraycopy(tlv, 0, payload, 1, tlv.size)
            
            // Determine 8-byte recipient ID to embed
            val recipientIDHex = normalizeRecipientPeerID(recipientPeerID)
            
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = hexStringToByteArray(senderPeerID),
                recipientID = hexStringToByteArray(recipientIDHex),
                timestamp = System.currentTimeMillis().toULong(),
                payload = payload,
                signature = null,
                ttl = com.bitchat.android.util.AppConstants.MESSAGE_TTL_HOPS
            )
            
            val data = packet.toBinaryData() ?: return null
            return "bitchat1:" + base64URLEncode(data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encode PM for Nostr: ${e.message}")
            return null
        }
    }
    
    /**
     * Build a `bitchat1:` base64url-encoded BitChat packet carrying a delivery/read ack for Nostr DMs.
     */
    fun encodeAckForNostr(
        type: NoisePayloadType,
        messageID: String,
        recipientPeerID: String,
        senderPeerID: String
    ): String? {
        if (type != NoisePayloadType.DELIVERED && type != NoisePayloadType.READ_RECEIPT) {
            return null
        }
        
        try {
            val payload = ByteArray(1 + messageID.toByteArray(Charsets.UTF_8).size)
            payload[0] = type.value.toByte()
            val messageIDBytes = messageID.toByteArray(Charsets.UTF_8)
            System.arraycopy(messageIDBytes, 0, payload, 1, messageIDBytes.size)
            
            val recipientIDHex = normalizeRecipientPeerID(recipientPeerID)
            
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = hexStringToByteArray(senderPeerID),
                recipientID = hexStringToByteArray(recipientIDHex),
                timestamp = System.currentTimeMillis().toULong(),
                payload = payload,
                signature = null,
                ttl = com.bitchat.android.util.AppConstants.MESSAGE_TTL_HOPS
            )
            
            val data = packet.toBinaryData() ?: return null
            return "bitchat1:" + base64URLEncode(data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encode ACK for Nostr: ${e.message}")
            return null
        }
    }
    
    /**
     * Build a `bitchat1:` ACK (delivered/read) without an embedded recipient peer ID (geohash DMs).
     * The sender ID is random per envelope; see [unlinkableSenderID].
     */
    fun encodeAckForNostrNoRecipient(
        type: NoisePayloadType,
        messageID: String
    ): String? {
        if (type != NoisePayloadType.DELIVERED && type != NoisePayloadType.READ_RECEIPT) {
            return null
        }
        
        try {
            val payload = ByteArray(1 + messageID.toByteArray(Charsets.UTF_8).size)
            payload[0] = type.value.toByte()
            val messageIDBytes = messageID.toByteArray(Charsets.UTF_8)
            System.arraycopy(messageIDBytes, 0, payload, 1, messageIDBytes.size)
            
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = unlinkableSenderID(),
                recipientID = null, // No recipient for geohash DMs
                timestamp = System.currentTimeMillis().toULong(),
                payload = payload,
                signature = null,
                ttl = com.bitchat.android.util.AppConstants.MESSAGE_TTL_HOPS
            )
            
            val data = packet.toBinaryData() ?: return null
            return "bitchat1:" + base64URLEncode(data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encode ACK for Nostr (no recipient): ${e.message}")
            return null
        }
    }
    
    /**
     * Build a `bitchat1:` payload without an embedded recipient peer ID (used for geohash DMs).
     * The sender ID is random per envelope; see [unlinkableSenderID].
     */
    fun encodePMForNostrNoRecipient(
        content: String,
        messageID: String
    ): String? {
        try {
            val pm = PrivateMessagePacket(messageID = messageID, content = content)
            val tlv = pm.encode() ?: run {
                Log.e(TAG, "PM content too large to encode (${content.length} chars); not sent")
                return null
            }
            
            val payload = ByteArray(1 + tlv.size)
            payload[0] = NoisePayloadType.PRIVATE_MESSAGE.value.toByte()
            System.arraycopy(tlv, 0, payload, 1, tlv.size)
            
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = unlinkableSenderID(),
                recipientID = null, // No recipient for geohash DMs
                timestamp = System.currentTimeMillis().toULong(),
                payload = payload,
                signature = null,
                ttl = com.bitchat.android.util.AppConstants.MESSAGE_TTL_HOPS
            )
            
            val data = packet.toBinaryData() ?: return null
            return "bitchat1:" + base64URLEncode(data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encode PM for Nostr (no recipient): ${e.message}")
            return null
        }
    }
    
    /**
     * Sender ID for the recipient-less envelopes above. They go out under a
     * per-geohash identity (and as the acks for inbound account DMs), where no
     * receiver reads this field: iOS and Android both key these conversations
     * on the Nostr sender pubkey. The mesh peer ID must never go here: it is the
     * stable Noise fingerprint prefix, so anyone who DMs a geohash identity (and
     * gets the automatic DELIVERED ack back) could link that persona to the
     * device and to its other geohash personas. Fresh random bytes per envelope
     * keep even our own envelopes unlinkable.
     */
    private fun unlinkableSenderID(): ByteArray =
        ByteArray(SENDER_ID_SIZE).also { secureRandom.nextBytes(it) }

    /**
     * Normalize recipient peer ID (matches iOS implementation)
     */
    private fun normalizeRecipientPeerID(recipientPeerID: String): String {
        val clean = recipientPeerID.trim().lowercase()
        return when {
            ContactIdentityResolver.isNoiseKeyHex(clean) ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(clean) ?: clean
            ContactIdentityResolver.isMeshPeerId(clean) -> clean
            else -> recipientPeerID
        }
    }
    
    /**
     * Base64url encode without padding (matches iOS implementation)
     */
    private fun base64URLEncode(data: ByteArray): String {
        val b64 = Base64.encodeToString(data, Base64.NO_WRAP)
        return b64
            .replace("+", "-")
            .replace("/", "_")
            .replace("=", "")
    }
    
    /**
     * Convert hex string to byte array
     */
    private fun hexStringToByteArray(hexString: String): ByteArray =
        MeshPacketUtils.hexStringToByteArray(hexString)
}
