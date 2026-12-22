package com.bitchat.android.nostr

import android.app.Application
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.groupControlSystemMessage
import com.bitchat.android.model.groupJoinSystemMessage
import com.bitchat.android.model.groupNoticeSystemText
import com.bitchat.android.model.groupRenameSystemText
import com.bitchat.android.model.inviteeJoinMessageText
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.GroupIconManager
import com.bitchat.android.services.GroupKeyManager
import com.bitchat.android.ui.ChatState
import com.bitchat.android.ui.DataManager
import com.bitchat.android.ui.MessageManager
import com.bitchat.android.ui.NoiseSessionDelegate
import com.bitchat.android.ui.PrivateChatManager
import com.bitchat.android.ui.PrivateMessageOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Process-owned Nostr event processing.
 *
 * Relay subscriptions must remain useful when no Activity exists, so their handlers cannot be
 * borrowed from a ViewModel. This processor owns only application-scoped collaborators and writes
 * messages to [AppStateStore], which the next UI instance hydrates from.
 */
internal class NostrBackgroundEventProcessor(
    application: Application,
    parentScope: CoroutineScope,
    participantStore: GeohashParticipantStore = NostrBackgroundRuntime.participants
) {
    private val scope = CoroutineScope(
        parentScope.coroutineContext + Dispatchers.IO.limitedParallelism(1)
    )
    private val state = ChatState(scope)
    private val dataManager = DataManager(application.applicationContext).apply {
        state.setNickname(loadNickname())
        loadBlockedUsers()
        loadGeohashBlockedUsers()
    }
    private val messageManager = MessageManager(state)
    private val geohashRepository = GeohashRepository(application, state, dataManager, scope, participantStore)
    private val privateChatManager = PrivateChatManager(
        state = state,
        messageManager = messageManager,
        dataManager = dataManager,
        noiseSessionDelegate = object : NoiseSessionDelegate {
            override fun hasEstablishedSession(peerID: String): Boolean = false
            override fun initiateHandshake(peerID: String) = Unit
            override fun getMyPeerID(): String = ""
        },
        trackUnreadMessages = false
    )
    private val geohashMessageHandler = GeohashMessageHandler(
        application = application,
        repo = geohashRepository,
        scope = scope,
        dataManager = dataManager,
        addChannelMessage = AppStateStore::addChannelMessage
    )
    private val groupKeyManager = GroupKeyManager.getInstance(application.applicationContext)
    private val momentsManager =
        com.bitchat.android.services.MomentsManager.getInstance(application.applicationContext)
    private val encryptionService = EncryptionService(application.applicationContext)
    private val groupIconManager = GroupIconManager.getInstance(application.applicationContext)
    private val groupMessageHandler = GroupMessageHandler(
        keyManager = groupKeyManager,
        scope = scope,
        deliverMessage = { message ->
            privateChatManager.handleIncomingPrivateMessageDurably(
                message = message,
                suppressUnread = false,
                origin = PrivateMessageOrigin.NOSTR
            )
        },
        verifySignature = { signature, data, key ->
            encryptionService.verifyEd25519Signature(signature, data, key)
        },
        onGroupIcon = { groupId, payload ->
            groupIconManager.acceptIcon(groupId, payload)
        },
        onOwnerControlApplied = { groupId, action, text, controlSequence, eventCreatedAtMs ->
            // WeChat-style system message for an applied owner
            // rename/notice. Notice notifies (WeChat @所有人 on
            // posting); rename is quiet. Deterministic ID dedups
            // replays. Wired here because control events arrive
            // while no Activity exists.
            scope.launch {
                val record = groupKeyManager.getRecord(groupId)
                val ownerName = record?.ownerEntry()?.noiseKeyHex
                    ?.let { ContactDirectory.resolve(it).displayName }
                    ?.takeIf { it.isNotBlank() }
                    ?: "Unknown"
                val isNotice = action == GroupControlEvent.ACTION_ANNOUNCE
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = groupControlSystemMessage(
                        groupId = groupId,
                        controlSequence = controlSequence,
                        text = if (isNotice) {
                            groupNoticeSystemText(text)
                        } else {
                            groupRenameSystemText(ownerName, text)
                        },
                        timestamp = java.util.Date(eventCreatedAtMs)
                    ),
                    suppressUnread = !isNotice,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        }
    )
    private val directMessageHandler = NostrDirectMessageHandler(
        application = application,
        state = state,
        privateChatManager = privateChatManager,
        updateDeliveryStatus = ::updateDeliveryStatus,
        scope = scope,
        repo = geohashRepository,
        dataManager = dataManager,
        groupBundleConsumer = groupKeyManager,
        groupRemovalNoticeConsumer = groupKeyManager,
        groupPullRequestConsumer = groupKeyManager,
        momentsDmConsumer = { sender, content -> momentsManager.tryConsumeDm(sender, content) }
    )

    init {
        // Pull recovery (S3) wiring, process-owned so it works with no
        // Activity: direct gift-wrap DMs to roster members (who may not
        // be contacts), and a subscription re-open after a bundle
        // advances so the relay lookback re-delivers dropped messages.
        groupKeyManager.groupDmSender = GroupKeyManager.GroupDmSender { content, nostrPubkeyHex, noiseKeyHex ->
            NostrTransport.getInstance(application).sendGroupDm(
                content = content,
                recipientNostrPubkeyHex = nostrPubkeyHex,
                recipientNoiseKeyHex = noiseKeyHex,
                senderNoiseKeyHex = groupKeyManager.ownNoiseKeyHex()
            )
        }
        groupKeyManager.onBundleAdvanced = { groupId ->
            NostrBackgroundRuntime.resubscribeGroup(groupId)
        }
        // Keep the headless state aligned with messages sent or received through other transports.
        // This preserves duplicate detection and focused-conversation behavior without retaining UI.
        scope.launch {
            AppStateStore.privateMessages.collect(state::setPrivateChats)
        }
        scope.launch {
            AppStateStore.nickname.collect(state::setNickname)
        }
        scope.launch {
            AppStateStore.selectedPrivateChatPeer.collect(state::setSelectedPrivateChatPeer)
        }
        scope.launch {
            // A group that arrives by bundle DM (or is created on this
            // device) must open its broadcast subscription even while the
            // UI is closed. The runtime no-ops until it is initialized, so
            // the first emission — during construction — is harmless.
            groupKeyManager.groupRecordsFlow.collect {
                NostrBackgroundRuntime.refreshGroupSubscriptions()
            }
        }

        // WeChat-style join system message: the first bundle consume for
        // a group posts "<owner> invited you to the group chat" into the
        // group conversation, which creates its Chats row. Wired here —
        // not in a ViewModel — because bundles arrive while no Activity
        // exists; this processor owns the application-scoped
        // PrivateChatManager that writes durably to AppStateStore. The
        // callback sits on the singleton manager, so mesh bundle consumes
        // fire it too. First-consume-only is enforced by GroupKeyManager;
        // the deterministic message ID dedups any simultaneous double post.
        groupKeyManager.onFirstBundleConsumed = { record ->
            scope.launch {
                val ownerName = record.ownerEntry()?.noiseKeyHex
                    ?.let { ContactDirectory.resolve(it).displayName }
                    ?.takeIf { it.isNotBlank() }
                    ?: "Unknown"
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = groupJoinSystemMessage(
                        record.groupId,
                        inviteeJoinMessageText(ownerName)
                    ),
                    suppressUnread = true,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        }
    }

    fun onAccountDm(event: NostrEvent, identity: NostrIdentity) {
        refreshBlockLists()
        directMessageHandler.onGiftWrap(event, "", identity)
    }

    fun onInviteRequest(event: NostrEvent, identity: NostrIdentity) {
        refreshBlockLists()
        directMessageHandler.onInviteGiftWrap(event, identity)
    }

    fun onGeohashMessage(event: NostrEvent, geohash: String) {
        refreshBlockLists()
        geohashMessageHandler.onEvent(event, geohash)
    }

    fun onMomentsEvent(event: NostrEvent) {
        momentsManager.onEvent(event)
    }

    fun onGroupMessage(event: NostrEvent) {
        refreshBlockLists()
        groupMessageHandler.onEvent(event)
    }

    fun onGeohashDm(event: NostrEvent, geohash: String, identity: NostrIdentity) {
        refreshBlockLists()
        directMessageHandler.onGiftWrap(event, geohash, identity)
    }

    fun conversationGeohash(conversationKey: String): String? =
        geohashRepository.getConversationGeohash(conversationKey)
            ?: GeohashConversationRegistry.get(conversationKey)

    fun displayNameForNostrPubkey(pubkeyHex: String): String =
        geohashRepository.displayNameForNostrPubkeyUI(pubkeyHex)

    fun displayNameForGeohashConversation(pubkeyHex: String, sourceGeohash: String): String =
        geohashRepository.displayNameForGeohashConversation(pubkeyHex, sourceGeohash)

    private fun updateDeliveryStatus(messageId: String, status: DeliveryStatus) {
        messageManager.updateMessageDeliveryStatus(messageId, status)
        // The headless state may not yet contain a just-sent UI message. Update the process store
        // unconditionally so a delivery/read receipt can never be lost during Activity handoff.
        AppStateStore.updatePrivateMessageStatus(messageId, status)
    }

    private fun refreshBlockLists() {
        dataManager.loadBlockedUsers()
        dataManager.loadGeohashBlockedUsers()
    }
}
