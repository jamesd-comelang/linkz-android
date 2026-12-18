package com.bitchat.android.ui

import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.BitchatMessageType
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.services.ConversationListPreferences
import com.bitchat.android.services.PrivateMessageArrivalOrder

/**
 * Presence-independent presentation state for every retained private conversation.
 */
internal data class ConversationSummary(
    val conversationID: String,
    val displayName: String,
    val unreadCount: Int,
    val latestMessageAt: Long,
    val latestActivityOrder: Long,
    val latestMessageType: BitchatMessageType,
    val latestMessagePreview: String,
    val latestMessageIsOutgoing: Boolean = false,
    val latestDeliveryStatus: DeliveryStatus? = null,
    val transport: DirectMessageTransport,
    val nostrPubkey: String?,
    val identityAliases: Set<String>,
    val isConnected: Boolean = false,
    val connectedPeerID: String? = null,
    val sourceGeohash: String? = null,
    val isPinned: Boolean = false,
    val isMuted: Boolean = false,
    val draft: String? = null
)

internal fun buildConversationSummaries(
    unreadConversationIDs: Set<String>,
    privateChats: Map<String, List<BitchatMessage>>,
    currentUserIdentifiers: Set<String>,
    canonicalize: (String) -> String,
    isMessageRead: (BitchatMessage) -> Boolean,
    persistedUnreadCounts: Map<String, Int> = emptyMap(),
    // Voice-clip lengths by message id, probed once per clip (see
    // AudioDurationCache). Without an entry the preview is just "[Audio]".
    audioDurations: Map<String, Int> = emptyMap(),
    // Group names by group id. A group row shows its name, never the last
    // sender's name; without an entry the group falls back to the DM rule.
    groupNames: Map<String, String> = emptyMap(),
    // Group sender aliases: groupId (lowercase) -> member Nostr pubkey
    // hex (lowercase) -> alias. The Chats preview prefix uses the alias
    // over the stamped nickname, matching transcript sender labels.
    groupSenderAliases: Map<String, Map<String, String>> = emptyMap()
): List<ConversationSummary> {
    if (privateChats.isEmpty()) return emptyList()

    val currentUsers = currentUserIdentifiers
        .filter(String::isNotBlank)
        .mapTo(mutableSetOf()) { it.lowercase() }
    val unreadCanonicalIDs = unreadConversationIDs
        .mapTo(mutableSetOf()) { canonicalize(it).lowercase() }
    val unreadCountsByCanonicalID = persistedUnreadCounts.entries
        .groupingBy { canonicalize(it.key).lowercase() }
        .fold(0) { total, entry -> total + entry.value }
    val aliasesByCanonicalID = linkedMapOf<String, MutableSet<String>>()
    val messagesByCanonicalID = linkedMapOf<String, MutableList<BitchatMessage>>()
    val displayCanonicalIDByNormalized = linkedMapOf<String, String>()

    privateChats.forEach { (sourceID, messages) ->
        val canonicalID = canonicalize(sourceID)
        val normalizedID = canonicalID.lowercase()
        displayCanonicalIDByNormalized.putIfAbsent(normalizedID, canonicalID)
        aliasesByCanonicalID
            .getOrPut(normalizedID) { linkedSetOf() }
            .add(sourceID)
        messagesByCanonicalID
            .getOrPut(normalizedID) { mutableListOf() }
            .addAll(messages)
    }

    return messagesByCanonicalID.mapNotNull { (normalizedConversationID, sourceMessages) ->
        val conversationID =
            displayCanonicalIDByNormalized.getValue(normalizedConversationID)
        val messages = sourceMessages.distinctBy { it.id }
        if (messages.isEmpty()) return@mapNotNull null

        // Latest by transcript (clamped sent) order, so a backfilled
        // old message never becomes the Chats preview.
        val latest = messages.maxWithOrNull(
            PrivateMessageArrivalOrder.comparator()
        ) ?: return@mapNotNull null
        fun isOutgoing(message: BitchatMessage): Boolean =
            message.sender.lowercase() in currentUsers ||
                message.senderPeerID?.lowercase() in currentUsers

        val incoming = messages.filterNot {
            isOutgoing(it) || it.sender == "system"
        }
        val latestIncoming = incoming.maxWithOrNull(
            PrivateMessageArrivalOrder.comparator()
        )
        val canonicalUnread = conversationID.lowercase() in unreadCanonicalIDs
        val persistedUnreadCount = unreadCountsByCanonicalID[conversationID.lowercase()] ?: 0
        val unreadCount = maxOf(
            persistedUnreadCount,
            if (canonicalUnread && incoming.isNotEmpty()) {
                incoming.count { !isMessageRead(it) }.coerceAtLeast(1)
            } else {
                0
            }
        )
        val aliases = aliasesByCanonicalID[normalizedConversationID].orEmpty()
        val nostrPubkey = latestIncoming?.senderNostrPubkey ?: latest.senderNostrPubkey
        val isNostrConversation = nostrPubkey != null ||
            aliases.any(::isNostrConversationKey) ||
            isNostrConversationKey(conversationID)
        val isGroup = GroupChat.isGroupId(conversationID)
        val displayName = groupNames[conversationID]
            ?: latestIncoming
            ?.sender
            ?.takeIf { it.isNotBlank() }
            ?: latest.recipientNickname
                ?.takeIf { it.isNotBlank() }
            ?: latest.sender.takeIf {
                it.isNotBlank() && it !in currentUsers && it != "system"
            }
            ?: conversationID.take(12)

        // Incoming group messages are prefixed with the sender's name,
        // WeChat-style ("Bob: hi"); outgoing ones and DMs keep the plain
        // preview, since the reader already knows who sent them. The
        // sender's group alias beats the stamped nickname, as in the
        // transcript. Messages received before sender pubkeys were
        // stamped (pre-3ccd88a) have no pubkey and keep the nickname.
        val latestPreview = latest.conversationPreview(audioDurations[latest.id])
        val preview = if (isGroup && !isOutgoing(latest) && latest.sender != "system") {
            val alias = latest.senderNostrPubkey?.lowercase()?.let { pubkey ->
                groupSenderAliases[conversationID.lowercase()]?.get(pubkey)
            }?.takeIf { it.isNotBlank() }
            "${alias ?: latest.sender}: $latestPreview"
        } else {
            latestPreview
        }

        ConversationSummary(
            conversationID = conversationID,
            displayName = displayName,
            unreadCount = unreadCount,
            latestMessageAt = PrivateMessageArrivalOrder.orderingTime(latest),
            latestActivityOrder = PrivateMessageArrivalOrder.orderingTime(latest),
            latestMessageType = latest.type,
            latestMessagePreview = preview,
            latestMessageIsOutgoing = isOutgoing(latest),
            latestDeliveryStatus = latest.deliveryStatus,
            transport = if (isGroup) {
                // Group chat is Nostr-only by design (plan v15 §1.4).
                DirectMessageTransport.NOSTR
            } else if (isNostrConversation) {
                DirectMessageTransport.NOSTR
            } else {
                DirectMessageTransport.MESH
            },
            nostrPubkey = nostrPubkey,
            identityAliases = (aliases + conversationID)
                .mapTo(mutableSetOf()) { it.lowercase() }
        )
    }
}

/**
 * Re-keys stored group aliases (groupId -> member Noise key -> entry)
 * by member Nostr pubkey, the identity stamped on incoming group
 * messages. Active members only, blank aliases excluded — mirrors the
 * transcript sender-label re-keying in MeshPeerListSheet.
 */
internal fun buildGroupSenderAliases(
    groupRecords: Map<String, GroupRecord>,
    groupAliases: Map<String, Map<String, ConversationListPreferences.GroupAliasEntry>>
): Map<String, Map<String, String>> =
    groupRecords.mapNotNull { (groupId, record) ->
        val aliases = groupAliases[groupId.lowercase()].orEmpty()
        if (aliases.isEmpty()) return@mapNotNull null
        val byPubkey = record.activeMembers().mapNotNull { member ->
            val alias = aliases[member.noiseKeyHex.lowercase()]
                ?.alias?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            member.nostrPubkeyHex.lowercase() to alias
        }.toMap()
        if (byPubkey.isEmpty()) null else groupId.lowercase() to byPubkey
    }.toMap()

/**
 * Peer ID -> Nostr pubkey hex for every active member of every known
 * group. Group transcript rows identify the sender by verified Nostr
 * pubkey hex, so cached member photos/nicknames must also be keyed by
 * that hex — including members who are not contacts, whose hex never
 * appears in the mutual-favorites map. Blank roster pubkeys and
 * unresolvable Noise keys are skipped.
 */
internal fun groupMemberNostrHexByPeerId(
    groupRecords: Map<String, GroupRecord>,
    peerIdForNoiseKeyHex: (String) -> String?
): Map<String, String> {
    val byPeerId = mutableMapOf<String, String>()
    for (record in groupRecords.values) {
        for (member in record.activeMembers()) {
            val nostrHex = member.nostrPubkeyHex.trim().lowercase()
            if (nostrHex.isEmpty()) continue
            val peerId = peerIdForNoiseKeyHex(member.noiseKeyHex) ?: continue
            byPeerId[peerId] = nostrHex
        }
    }
    return byPeerId
}

internal fun resolveConversationDisplayName(
    fallbackName: String,
    connectedPeerID: String?,
    peerNicknames: Map<String, String>,
    resolvedContactName: String?,
    persistedDisplayName: String?,
    // Nickname from the peer's synced profile cache (background profile
    // sync). Beats the favorite/persisted names, which are frozen at the
    // time the friend was added; loses to a live Bluetooth nickname, which
    // is the same value from the same peer over the live transport.
    cachedProfileName: String? = null,
    // Live name from the group record, only when the conversation is a
    // group the app holds a record for. Beats the persisted display name,
    // which is frozen at the last message insert and goes stale when the
    // record changes with no message following (member removed, group
    // renamed). Null for DMs and for groups with no record, so those keep
    // the existing precedence exactly.
    liveGroupName: String? = null
): String {
    fun String?.usableName(): String? = this?.takeUnless {
        it.isBlank() || it.equals("Unknown", ignoreCase = true)
    }

    val liveName = connectedPeerID?.let { peerID ->
        peerNicknames[peerID]
            ?: peerNicknames.entries
                .firstOrNull { (candidateID, _) ->
                    candidateID.equals(peerID, ignoreCase = true)
                }
                ?.value
    }
    return liveName.usableName()
        ?: cachedProfileName.usableName()
        ?: resolvedContactName.usableName()
        ?: liveGroupName.usableName()
        ?: persistedDisplayName.usableName()
        ?: fallbackName
}

internal fun sortConversationSummaries(
    conversations: List<ConversationSummary>
): List<ConversationSummary> = conversations.sortedWith(
    compareByDescending<ConversationSummary> { it.isConnected }
        .thenByDescending { it.isPinned }
        .thenByDescending { it.unreadCount > 0 }
        .thenByDescending { it.latestActivityOrder }
        .thenBy { it.displayName.lowercase() }
        .thenBy { it.conversationID }
)

private fun isNostrConversationKey(value: String): Boolean =
    value.startsWith("nostr_") || value.startsWith("nostr:")

private fun BitchatMessage.conversationPreview(audioDurationSeconds: Int? = null): String {
    // WeChat-style labels: a voice note or photo shows its kind, not
    // the file path or empty content behind it. A voice note also shows
    // its length in seconds, the way WeChat's Chats list does ("[Audio] 3\"").
    val preview = when (type) {
        BitchatMessageType.Audio -> "[Audio]" + (audioDurationSeconds?.let { " $it\"" } ?: "")
        BitchatMessageType.Image -> "[Photo]"
        BitchatMessageType.File -> content
            .substringAfterLast('/')
            .substringAfterLast('\\')
        else -> content
    }
    return preview
        .replace(CONVERSATION_PREVIEW_WHITESPACE, " ")
        .trim()
        .take(MAX_CONVERSATION_PREVIEW_LENGTH)
}

private val CONVERSATION_PREVIEW_WHITESPACE = Regex("\\s+")
private const val MAX_CONVERSATION_PREVIEW_LENGTH = 240
