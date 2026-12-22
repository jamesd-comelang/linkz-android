package com.bitchat.android.ui

import android.app.Application
import android.util.Log
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.favorites.FavoritesChangeListener
import com.bitchat.android.model.IdentityChallengeRegistry
import com.bitchat.android.model.IdentityPopChallengePayload
import com.bitchat.android.model.IdentityPopCodec
import com.bitchat.android.model.IdentityProof
import com.bitchat.android.model.IdentityTuple
import com.bitchat.android.favorites.FavoritesPersistenceService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import com.bitchat.android.mesh.BluetoothMeshDelegate
import com.bitchat.android.mesh.BluetoothMeshService
import com.bitchat.android.mesh.MeshService
import com.bitchat.android.service.MeshServiceHolder
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.BitchatMessageType
import com.bitchat.android.model.creatorJoinMessageText
import com.bitchat.android.model.groupJoinSystemMessage
import com.bitchat.android.nostr.FriendAcceptPayload
import com.bitchat.android.nostr.FriendRequest
import com.bitchat.android.nostr.FriendRequestDirection
import com.bitchat.android.nostr.FriendRequestPayload
import com.bitchat.android.nostr.FriendRequestProtocol
import com.bitchat.android.nostr.FriendRequestStatus
import com.bitchat.android.nostr.InviteCodeManager
import com.bitchat.android.nostr.NostrBackgroundRuntime
import com.bitchat.android.nostr.NostrIdentity
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.nostr.NostrTransport
import com.bitchat.android.nostr.GeohashConversationRegistry
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.services.NostrMediaSender


import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.util.Date
import kotlin.random.Random
import com.bitchat.android.services.VerificationService
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.noise.NoiseSession
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.util.hexEncodedString
import com.bitchat.android.features.voice.AudioDurationCache
import com.bitchat.android.features.voice.LiveVoicePreferences
import com.bitchat.android.features.voice.LiveVoiceTarget
import com.bitchat.android.features.voice.VoiceRecorder

private data class ConversationLiveIdentityState(
    val connectedPeerIDs: List<String>,
    val peerNicknames: Map<String, String>,
    val persistedDisplayNames: Map<String, String>
)

/**
 * Refactored ChatViewModel - Main coordinator for bitchat functionality
 * Delegates specific responsibilities to specialized managers while maintaining 100% iOS compatibility
 */
class ChatViewModel(
    application: Application,
    initialMeshService: BluetoothMeshService,
    initialUnifiedMeshService: MeshService
) : AndroidViewModel(application), BluetoothMeshDelegate {

    // Made var to support mesh service replacement after panic clear
    var meshService: BluetoothMeshService = initialMeshService
        private set
    private var unifiedMeshService: MeshService = initialUnifiedMeshService
    private val mesh: MeshService
        get() = unifiedMeshService
    private val debugManager by lazy { try { com.bitchat.android.ui.debug.DebugSettingsManager.getInstance() } catch (e: Exception) { null } }

    companion object {
        private const val TAG = "ChatViewModel"
        private const val CONVERSATION_DISCONNECT_GRACE_MS = 3_000L

        /**
         * Map keys a peer's cached profile is stored under: the bare peer
         * ID and its canonical conversation ID, resolved through the
         * contact directory (a 16-hex mesh peer ID maps to a
         * `contact_<64-hex fingerprint>` conversation ID via the
         * favorites record; an ID with no record keeps just the bare
         * form). Readers use whichever form they have; storing both
         * keeps the Chats list (conversation ID) and the Contacts picker
         * (bare peer ID) from missing each other. NOTE: do not use
         * contactConversationIdForFingerprint here — it takes a 64-hex
         * fingerprint, and every peer ID in the loader is a 16-hex mesh
         * peer ID, for which it returns null.
         */
        internal fun profileCacheKeys(peerID: String): Set<String> {
            val keys = mutableSetOf(peerID)
            ContactDirectory.canonicalConversationId(peerID).let { keys += it }
            return keys
        }
    }

    fun sendVoiceNote(toPeerIDOrNull: String?, channelOrNull: String?, filePath: String) {
        mediaSendingManager.sendVoiceNote(toPeerIDOrNull, channelOrNull, filePath)
    }

    fun createVoiceRecorder(toPeerIDOrNull: String?, channelOrNull: String?): VoiceRecorder {
        val context = getApplication<Application>().applicationContext
        if (!LiveVoicePreferences.isEnabled(context)) return VoiceRecorder(context)
        val recipientPeerID = toPeerIDOrNull?.let {
            PrivateMediaRecipientResolver.resolve(it, mesh)?.meshPeerID
        }
        val liveTarget = when {
            toPeerIDOrNull != null && recipientPeerID != null && mesh.hasEstablishedSession(recipientPeerID) ->
                LiveVoiceTarget { payload -> mesh.sendVoiceFrame(recipientPeerID, payload) }
            toPeerIDOrNull == null && channelOrNull == null && mesh.getActivePeerCount() > 0 ->
                LiveVoiceTarget { payload -> mesh.sendVoiceFrame(null, payload) }
            else -> null
        }
        return VoiceRecorder(context, liveTarget)
    }

    fun sendFileNote(toPeerIDOrNull: String?, channelOrNull: String?, filePath: String) {
        mediaSendingManager.sendFileNote(toPeerIDOrNull, channelOrNull, filePath)
    }

    fun sendImageNote(toPeerIDOrNull: String?, channelOrNull: String?, filePath: String) {
        mediaSendingManager.sendImageNote(toPeerIDOrNull, channelOrNull, filePath)
    }

    fun approveLegacyPrivateMedia(requestId: String) {
        mediaSendingManager.approveLegacyPrivateMedia(requestId)
    }

    fun cancelLegacyPrivateMedia(requestId: String) {
        mediaSendingManager.cancelLegacyPrivateMedia(requestId)
    }

    fun getCurrentNpub(): String? {
        return try {
            NostrIdentityBridge
                .getCurrentNostrIdentity(getApplication())
                ?.npub
        } catch (_: Exception) {
            null
        }
    }

    fun buildMyQRString(nickname: String, npub: String?): String {
        return VerificationService.buildMyQRString(nickname, npub) ?: ""
    }

    // MARK: - State management
    private val state = ChatState(
        scope = viewModelScope,
    )

    // Transfer progress tracking
    private val transferMessageMap = mutableMapOf<String, String>()
    private val messageTransferMap = mutableMapOf<String, String>()

    // Specialized managers
    private val dataManager = DataManager(application.applicationContext)
    private val identityManager by lazy { SecureIdentityStateManager(getApplication()) }
    private val seenMessageStore by lazy {
        com.bitchat.android.services.SeenMessageStore.getInstance(getApplication())
    }
    private val conversationListPreferences =
        com.bitchat.android.services.ConversationListPreferences.getInstance(getApplication())
    private val messageManager = MessageManager(state)
    private val channelManager = ChannelManager(
        state,
        messageManager,
        dataManager,
        viewModelScope,
        onSwitchToMeshLocation = {
            com.bitchat.android.geohash.LocationChannelManager
                .getInstance(getApplication())
                .select(com.bitchat.android.geohash.ChannelID.Mesh)
        }
    )

    // Create Noise session delegate for clean dependency injection
    private val noiseSessionDelegate = object : NoiseSessionDelegate {
        override fun hasEstablishedSession(peerID: String): Boolean = hasEstablishedSessionOnAnyLocalTransport(peerID)
        override fun initiateHandshake(peerID: String) = initiateNoiseHandshakeOnBestLocalTransport(peerID)
        override fun getMyPeerID(): String = mesh.myPeerID
    }

    val privateChatManager = PrivateChatManager(
        state,
        messageManager,
        dataManager,
        noiseSessionDelegate,
        hasReadReceiptBeenSent = { messageID ->
            seenMessageStore.hasReadReceiptBeenSent(messageID)
        },
        markMessageReadLocally = { messageID ->
            seenMessageStore.markReadLocally(messageID)
        }
    )
    private val commandProcessor = CommandProcessor(
        state,
        messageManager,
        channelManager,
        privateChatManager,
        viewModelScope
    )
    private val notificationManager = NotificationManager(
      application.applicationContext,
      NotificationManagerCompat.from(application.applicationContext)
    )

    private val verificationHandler = VerificationHandler(
        context = application.applicationContext,
        scope = viewModelScope,
        getMeshService = { mesh },
        identityManager = identityManager,
        state = state,
        notificationManager = notificationManager,
        messageManager = messageManager
    )
    val verifiedFingerprints = verificationHandler.verifiedFingerprints

    // Media file sending manager. The Nostr sender is the fallback for
    // private media when no BLE mesh route exists (two copies on one
    // phone, or a remote mutual favorite): voice notes ride the same
    // gift-wrap path as text DMs, chunked.
    private val mediaSendingManager = MediaSendingManager(
        state,
        messageManager,
        channelManager,
        viewModelScope,
        nostrMediaSender = NostrMediaSender(sendPacket = { embedded, to ->
            NostrTransport.getInstance(application.applicationContext)
                .sendMediaPacket(embedded, to)
        })
    ) { mesh }
    
    // Delegate handler for mesh callbacks
    private val meshDelegateHandler = MeshDelegateHandler(
        state = state,
        messageManager = messageManager,
        channelManager = channelManager,
        privateChatManager = privateChatManager,
        notificationManager = notificationManager,
        coroutineScope = viewModelScope,
        onHapticFeedback = { ChatViewModelUtils.triggerHapticFeedback(application.applicationContext) },
        getMyPeerID = { mesh.myPeerID },
        getMeshService = { mesh },
        markMessageReadLocally = { messageID ->
            seenMessageStore.markReadLocally(messageID)
        }
    )
    
    // New Geohash architecture ViewModel (replaces God object service usage in UI path)
    val geohashViewModel = GeohashViewModel(
        application = application,
        state = state,
        messageManager = messageManager,
        dataManager = dataManager,
        notificationManager = notificationManager
    )





    val messages: StateFlow<List<BitchatMessage>> = state.messages
    val connectedPeers: StateFlow<List<String>> = state.connectedPeers
    val nickname: StateFlow<String> = state.nickname
    val isConnected: StateFlow<Boolean> = state.isConnected
    val meshHeardPeers: StateFlow<Set<String>> = state.meshHeardPeers
    val isNostrConnected: StateFlow<Boolean> = state.isNostrConnected
    val privateChats: StateFlow<Map<String, List<BitchatMessage>>> = state.privateChats
    val selectedPrivateChatPeer: StateFlow<String?> = state.selectedPrivateChatPeer
    val unreadPrivateMessages: StateFlow<Set<String>> = state.unreadPrivateMessages
    internal val conversationStoreState =
        com.bitchat.android.services.AppStateStore.conversationStoreState
    private val conversationPresencePeers = MutableStateFlow<List<String>>(emptyList())
    private val conversationPresenceRemovalJobs = mutableMapOf<String, Job>()
    private val conversationDirectoryRevision = MutableStateFlow(0L)
    private var favoriteRelationshipListenerRegistered = false
    private val favoriteRelationshipChangeListener = object : FavoritesChangeListener {
        override fun onFavoriteChanged(noiseKeyHex: String) {
            refreshConversationDirectoryState()
        }

        override fun onAllCleared() {
            refreshConversationDirectoryState()
        }
    }

    private fun refreshConversationDirectoryState() {
        viewModelScope.launch {
            refreshPeerFavoritedUs()
            conversationListPreferences.canonicalizeAliases()
            conversationDirectoryRevision.update { it + 1L }
        }
    }

    private val conversationLiveIdentityState = combine(
        conversationPresencePeers,
        state.peerNicknames,
        state.peerFingerprints,
        conversationDirectoryRevision,
        com.bitchat.android.services.AppStateStore.privateConversationDisplayNames
    ) { connectedPeerIDs, peerNicknames, _, _, persistedDisplayNames ->
        ConversationLiveIdentityState(
            connectedPeerIDs = connectedPeerIDs,
            peerNicknames = peerNicknames,
            persistedDisplayNames = persistedDisplayNames
                .mapKeys { (conversationID, _) -> conversationID.lowercase() }
        )
    }

    // Cached profile nicknames of peers (background profile sync). Declared
    // before baseConversations: the conversation flow combines this flow,
    // and a combine input must be initialized before the flow that reads it.
    // The display-name chain consults these when no live Bluetooth nickname
    // exists: without them a nickname that arrived over Nostr is saved to
    // disk and never shown anywhere.
    private val _peerProfileNicknames =
        MutableStateFlow<Map<String, String>>(emptyMap())
    val peerProfileNicknames: StateFlow<Map<String, String>> =
        _peerProfileNicknames.asStateFlow()

    // Voice-clip lengths by message id, for the Chats preview ("[Audio] 3\"").
    // Probed once per new clip by observeAudioDurations below; the combine
    // re-emits when a length lands, so the row fills in seconds after the
    // clip itself appears.
    private val _audioDurations =
        MutableStateFlow<Map<String, Int>>(emptyMap())

    // Group chat (S1 spine): key store + bundle push, and the Nostr
    // broadcast sender. Wired in init: bundle DMs ride the existing DM
    // path, and sent echoes land in the group conversation.
    private val groupKeyManager =
        com.bitchat.android.services.GroupKeyManager.getInstance(getApplication())
    private val groupMessageSender =
        com.bitchat.android.services.GroupMessageSender.getInstance(getApplication())

    // Group names by group id, for the Chats list and the chat header.
    // The key manager's record flow directly: a group that arrives by
    // bundle DM shows its name as soon as the bundle is consumed.
    // (Deliberately not derived with flow `map`: that import changes
    // standalone kotlinc overload resolution for unrelated `.map { }`
    // calls on unresolved types and produces a false "no parameter with
    // name 'status'" error on the friend-request `.copy(status = ...)`
    // lines. In a real build `List.map` wins there regardless.)
    val groupRecords: StateFlow<Map<String, com.bitchat.android.model.GroupRecord>> =
        groupKeyManager.groupRecordsFlow

    // Owner-rendered group icons by group id (2026-12-15). The Chats
    // list shows this when present and falls back to the locally
    // composited grid until the owner's icon arrives.
    private val groupIconManager =
        com.bitchat.android.services.GroupIconManager.getInstance(getApplication())
    val groupIcons: StateFlow<Map<String, androidx.compose.ui.graphics.ImageBitmap>> =
        groupIconManager.groupIcons

    private val baseConversations = combine(
        state.unreadPrivateMessages,
        state.privateChats,
        state.nickname,
        conversationLiveIdentityState,
        com.bitchat.android.services.AppStateStore.unreadPrivateMessageCounts,
        _peerProfileNicknames,
        _audioDurations,
        groupKeyManager.groupRecordsFlow,
        conversationListPreferences.groupRemarks,
        conversationListPreferences.groupAliases
    ) { values ->
        // The typed combine overload does not resolve here (the
        // compiler picks the vararg overload), so unpack the values
        // explicitly. Order matches the flows above.
        @Suppress("UNCHECKED_CAST")
        val unreadConversationIDs = values[0] as Set<String>
        @Suppress("UNCHECKED_CAST")
        val chats = values[1] as Map<String, List<BitchatMessage>>
        val currentNickname = values[2] as String
        val liveIdentity = values[3] as ConversationLiveIdentityState
        @Suppress("UNCHECKED_CAST")
        val unreadCounts = values[4] as Map<String, Int>
        @Suppress("UNCHECKED_CAST")
        val cachedNicknames = values[5] as Map<String, String>
        @Suppress("UNCHECKED_CAST")
        val audioDurations = values[6] as Map<String, Int>
        @Suppress("UNCHECKED_CAST")
        val groupRecords = values[7] as Map<String, com.bitchat.android.model.GroupRecord>
        @Suppress("UNCHECKED_CAST")
        val groupRemarks = values[8] as Map<String, String>
        @Suppress("UNCHECKED_CAST")
        val groupAliases = values[9] as Map<
            String,
            Map<String, com.bitchat.android.services.ConversationListPreferences.GroupAliasEntry>
            >
        val seenStore = seenMessageStore
        val connectedPeerByIdentity = buildMap {
            liveIdentity.connectedPeerIDs.forEach { peerID ->
                val identities = runCatching {
                    ContactDirectory.aliasesForConversation(peerID) +
                        ContactDirectory.canonicalConversationId(peerID)
                }.getOrDefault(setOf(peerID))
                identities.forEach { identity ->
                    putIfAbsent(identity.lowercase(), peerID)
                }
            }
        }
        // Live group names by conversation id, from the records the app
        // holds. Used twice below: buildConversationSummaries takes it as
        // the group display name, and resolveConversationDisplayName takes
        // the per-row entry so a known-record group's live name beats its
        // persisted name. A local remark （备注） replaces the group name
        // in the Chats list, WeChat-style; it never syncs.
        val groupNames = groupRecords.mapValues { (groupId, record) ->
            groupRemarks[groupId.lowercase()]?.takeIf { it.isNotBlank() }
                ?: record.groupName
        }
        buildConversationSummaries(
            unreadConversationIDs = unreadConversationIDs,
            privateChats = chats,
            currentUserIdentifiers = setOf(currentNickname, mesh.myPeerID),
            canonicalize = ContactDirectory::canonicalConversationId,
            isMessageRead = { message ->
                com.bitchat.android.services.AppStateStore.isPrivateMessageRead(message.id) ||
                    seenStore.hasBeenReadLocally(message.id)
            },
            persistedUnreadCounts = unreadCounts,
            audioDurations = audioDurations,
            groupNames = groupNames,
            groupSenderAliases = buildGroupSenderAliases(groupRecords, groupAliases)
        ).map { summary ->
            val resolution = ContactDirectory.resolve(summary.conversationID)
            val resolvedNostrPubkey = summary.nostrPubkey
                ?: resolution.nostrPubkey?.let(ContactIdentityResolver::nostrPubkeyHex)
            val aliases = buildSet {
                addAll(summary.identityAliases)
                add(summary.conversationID)
                add(resolution.conversationID)
                resolution.meshPeerID?.let(::add)
                resolution.noiseKeyHex?.let(::add)
                resolvedNostrPubkey
                    ?.let(ContactIdentityResolver::nostrAliasForPubkey)
                    ?.let(::add)
            }.mapTo(mutableSetOf()) { it.lowercase() }
            val connectedPeerID = aliases
                .asSequence()
                .mapNotNull(connectedPeerByIdentity::get)
                .firstOrNull()
            val persistedDisplayName = liveIdentity.persistedDisplayNames[
                summary.conversationID.lowercase()
            ] ?: aliases
                .asSequence()
                .mapNotNull(liveIdentity.persistedDisplayNames::get)
                .firstOrNull()

            summary.copy(
                displayName = resolveConversationDisplayName(
                    fallbackName = summary.displayName,
                    connectedPeerID = connectedPeerID,
                    peerNicknames = liveIdentity.peerNicknames,
                    // The canonical conversation ID is itself a key in the
                    // cached-nickname map (see profileCacheKeys), so this
                    // hits whether the conversation id is the contact_ form
                    // or a bare peer id.
                    cachedProfileName = cachedNicknames[summary.conversationID],
                    resolvedContactName = resolution.displayName,
                    persistedDisplayName = persistedDisplayName,
                    // Only non-null when the app holds this group's record:
                    // the live record name then beats the persisted name,
                    // so the list refreshes on removal/rename with no
                    // message following. Unknown-record groups and DMs
                    // keep the persisted name.
                    liveGroupName = groupNames[summary.conversationID]
                ),
                nostrPubkey = resolvedNostrPubkey,
                transport = if (resolvedNostrPubkey != null) {
                    DirectMessageTransport.NOSTR
                } else {
                    summary.transport
                },
                identityAliases = aliases,
                isConnected = connectedPeerID != null,
                connectedPeerID = connectedPeerID,
                sourceGeohash = aliases
                    .asSequence()
                    .mapNotNull(GeohashConversationRegistry::get)
                    .firstOrNull()
            )
        }
    }

    internal val conversations: StateFlow<List<ConversationSummary>> = combine(
        baseConversations,
        conversationListPreferences.pinned,
        conversationListPreferences.muted,
        conversationListPreferences.drafts
    ) { summaries, pinned, muted, drafts ->
        sortConversationSummaries(
            summaries.map { summary ->
                val key = summary.conversationID.lowercase()
                summary.copy(
                    isPinned = key in pinned,
                    isMuted = key in muted,
                    draft = drafts[key]
                )
            }
        )
    }
        .flowOn(Dispatchers.IO)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList()
        )
    val joinedChannels: StateFlow<Set<String>> = state.joinedChannels
    val currentChannel: StateFlow<String?> = state.currentChannel
    val channelMessages: StateFlow<Map<String, List<BitchatMessage>>> = state.channelMessages
    val unreadChannelMessages: StateFlow<Map<String, Int>> = state.unreadChannelMessages
    val passwordProtectedChannels: StateFlow<Set<String>> = state.passwordProtectedChannels
    val showPasswordPrompt: StateFlow<Boolean> = state.showPasswordPrompt
    val passwordPromptChannel: StateFlow<String?> = state.passwordPromptChannel
    val hasUnreadChannels = state.hasUnreadChannels
    val hasUnreadPrivateMessages = state.hasUnreadPrivateMessages
    val showCommandSuggestions: StateFlow<Boolean> = state.showCommandSuggestions
    val commandSuggestions: StateFlow<List<CommandSuggestion>> = state.commandSuggestions
    val showMentionSuggestions: StateFlow<Boolean> = state.showMentionSuggestions
    val mentionSuggestions: StateFlow<List<String>> = state.mentionSuggestions
    val favoritePeers: StateFlow<Set<String>> = state.favoritePeers
    val peerFavoritedUs: StateFlow<Set<String>> = state.peerFavoritedUs
    val peerSessionStates: StateFlow<Map<String, String>> = state.peerSessionStates
    val peerFingerprints: StateFlow<Map<String, String>> = state.peerFingerprints
    val peerNicknames: StateFlow<Map<String, String>> = state.peerNicknames
    // Cached profile photos of peers (background profile sync). Each photo is
    // stored under BOTH the bare 16-hex fingerprint and the canonical
    // `contact_<fingerprint>` conversation ID: the Chats list looks photos up
    // by conversation ID, the Contacts picker by bare peer ID, and the two
    // forms must not miss each other. Absent peers show the initial instead.
    // Loaded from DataManager's per-peer cache; refreshed whenever a peer's
    // cached profile changes.
    private val _peerPhotos =
        MutableStateFlow<Map<String, androidx.compose.ui.graphics.ImageBitmap>>(emptyMap())
    val peerPhotos: StateFlow<Map<String, androidx.compose.ui.graphics.ImageBitmap>> =
        _peerPhotos.asStateFlow()
    val peerRSSI: StateFlow<Map<String, Int>> = state.peerRSSI
    val peerDirect: StateFlow<Map<String, Boolean>> = state.peerDirect
    val showAppInfo: StateFlow<Boolean> = state.showAppInfo
    val showMeshPeerList: StateFlow<Boolean> = state.showMeshPeerList
    val privateChatSheetPeer: StateFlow<String?> = state.privateChatSheetPeer
    val showVerificationSheet: StateFlow<Boolean> = state.showVerificationSheet
    val showSecurityVerificationSheet: StateFlow<Boolean> = state.showSecurityVerificationSheet
    val legacyPrivateMediaConsent: StateFlow<LegacyPrivateMediaConsentRequest?> =
        mediaSendingManager.legacyPrivateMediaConsent
    val selectedLocationChannel: StateFlow<com.bitchat.android.geohash.ChannelID?> = state.selectedLocationChannel
    val isTeleported: StateFlow<Boolean> = state.isTeleported
    val geohashPeople: StateFlow<List<GeoPerson>> = state.geohashPeople
    val teleportedGeo: StateFlow<Set<String>> = state.teleportedGeo
    val geohashParticipantCounts: StateFlow<Map<String, Int>> = state.geohashParticipantCounts
    val meshServiceFacade: MeshService
        get() = mesh
    val myPeerID: String
        get() = mesh.myPeerID

    fun getMeshPeerFingerprint(peerID: String): String? = mesh.getPeerFingerprint(peerID)

    fun getMeshPeerInfo(peerID: String): com.bitchat.android.mesh.PeerInfo? = mesh.getPeerInfo(peerID)

    fun initiateMeshHandshake(peerID: String) {
        mesh.initiateNoiseHandshake(peerID)
    }

    init {
        observeConversationPresenceWithDisconnectGrace()
        // Note: Mesh service delegate is now set by MainActivity
        loadAndInitialize()
        ContactDirectory.initialize(getApplication()) { mesh }
        com.bitchat.android.services.AppStateStore.canonicalizePrivateChats()
        observeConversationDisplayNames()
        observeAudioDurations()
        // Application startup performs the initial restore. Repeat it for every new UI owner
        // because a quick reopen can reuse a process whose in-memory state was cleared during
        // controlled shutdown.
        com.bitchat.android.services.AppStateStore.reloadConversationPersistence(
            getApplication()
        )
        // Group display names come from GroupKeyManager (app-only); re-set the provider
        // here because a reused process may have cleared the process-wide state.
        com.bitchat.android.services.AppStateStore.groupDisplayNameProvider = { groupId ->
            com.bitchat.android.services.GroupKeyManager.getInstance(getApplication()).getRecord(groupId)?.groupName
        }
        // Friend requests (New Friends inbox) persist in DataManager; hydrate
        // the process store so the background processor and the UI share one list.
        com.bitchat.android.services.AppStateStore.setFriendRequests(dataManager.loadFriendRequests())
        // Mark queued private messages as failed when the router gives up on them
        try {
            com.bitchat.android.services.MessageRouter.getInstance(getApplication(), mesh).onMessageExpired = { messageID ->
                messageManager.updateMessageDeliveryStatus(
                    messageID,
                    com.bitchat.android.model.DeliveryStatus.Failed("Message expired before delivery")
                )
            }
        } catch (_: Exception) { }
        // Hydrate UI state from process-wide AppStateStore to survive Activity recreation
        viewModelScope.launch {
            try { com.bitchat.android.services.AppStateStore.peers.collect { peers ->
                state.setConnectedPeers(peers)
                state.setIsConnected(peers.isNotEmpty())
            } } catch (_: Exception) { }
        }
        // Surface Nostr relay connectivity for the #mesh header hide rule:
        // the #mesh status must not show while relays are connected.
        viewModelScope.launch {
            try { com.bitchat.android.nostr.NostrRelayManager.shared.isConnected.collect { connected ->
                state.setIsNostrConnected(connected)
            } } catch (_: Exception) { }
        }
        // Expire #mesh heard entries on the same cadence PeerManager uses for
        // stale-peer cleanup, so the count also drops when no peer-list update
        // or new message arrives to trigger a prune. No new constant: reuses
        // PEER_CLEANUP_INTERVAL_MS; StateFlow only emits when the set changes.
        viewModelScope.launch {
            while (true) {
                delay(com.bitchat.android.util.AppConstants.Mesh.PEER_CLEANUP_INTERVAL_MS)
                state.pruneMeshHeardPeers()
            }
        }
        viewModelScope.launch {
            try { com.bitchat.android.services.AppStateStore.publicMessages.collect { msgs ->
                // Source of truth is AppStateStore; replace to avoid duplicate keys in LazyColumn
                state.setMessages(msgs)
            } } catch (_: Exception) { }
        }
        viewModelScope.launch {
            try {
                combine(
                    com.bitchat.android.services.AppStateStore.privateMessages,
                    com.bitchat.android.services.AppStateStore.unreadPrivateMessageCounts
                ) { byPeer, unreadCounts -> byPeer to unreadCounts }
                    .collect { (byPeer, unreadCounts) ->
                val (canonicalChats, unreadConversationIDs) = withContext(Dispatchers.IO) {
                    val canonical = ContactDirectory.canonicalizePrivateChats(byPeer)
                    val unread = try {
                        val myNick = state.getNicknameValue().ifBlank { mesh.myPeerID }
                        canonical
                            .filterValues { messages ->
                                messages.any { message ->
                                    message.sender != myNick &&
                                        message.sender != "system" &&
                                        !com.bitchat.android.services.AppStateStore
                                            .isPrivateMessageRead(message.id) &&
                                        !seenMessageStore.hasBeenReadLocally(message.id)
                                }
                            }
                            .keys + unreadCounts
                                .filterValues { it > 0 }
                                .keys
                    } catch (_: Exception) {
                        state.getUnreadPrivateMessagesValue()
                    }
                    canonical to unread
                }
                state.setPrivateChats(canonicalChats)
                // Recompute unread set using SeenMessageStore for robustness across Activity recreation
                state.setUnreadPrivateMessages(unreadConversationIDs)
            } } catch (_: Exception) { }
        }
        viewModelScope.launch {
            try { com.bitchat.android.services.AppStateStore.channelMessages.collect { byChannel ->
                // Replace with store snapshot
                state.setChannelMessages(byChannel)
            } } catch (_: Exception) { }
        }
        // Subscribe to BLE transfer progress and reflect in message deliveryStatus
        viewModelScope.launch {
            com.bitchat.android.mesh.TransferProgressManager.events.collect { evt ->
                mediaSendingManager.handleTransferProgressEvent(evt)
            }
        }
        
        // Removed background location notes subscription. Notes now load only when sheet opens.

        // Profile sync: reload cached peer photos and nicknames whenever a
        // peer's profile changes, and load the existing cache once at startup.
        viewModelScope.launch {
            try {
                com.bitchat.android.services.ProfileSyncManager.getInstance(getApplication())
                    .profileUpdated.collect {
                        refreshPeerProfiles()
                        // A member photo/nickname just landed: if we own
                        // groups, their icons may need a re-render. The
                        // manager debounces and hash-gates, so bursts
                        // and no-op updates send nothing.
                        groupIconManager.scheduleAllOwnedIconChecks()
                    }
            } catch (_: Exception) { }
        }
        refreshPeerProfiles()
        // Existing owned groups get their first owner icon (or a
        // catch-up after an offline stretch) without waiting for a
        // membership change. Hash-gated: unchanged groups send nothing.
        groupIconManager.scheduleAllOwnedIconChecks()
    }

    /**
     * Reload cached peer photos and nicknames from DataManager (disk) into
     * [peerPhotos] and [peerProfileNicknames].
     *
     * The peer set is the union of starred peers, Bluetooth-connected peers,
     * mutual favorites, and every peer with a cached profile record. The
     * last two matter: a friend added via Friend Code is in neither the
     * starred set nor the connected set, so the old set (starred +
     * connected only) left their cached photo and nickname unloaded even
     * when the bytes were already on disk.
     */
    private fun refreshPeerProfiles() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val mutualRelationships =
                    FavoritesPersistenceService.shared.getMutualFavorites()
                val mutualFingerprints = mutualRelationships
                    .mapNotNull { relationship ->
                        ContactIdentityResolver.peerIdForNoiseKey(
                            relationship.peerNoisePublicKey
                        )
                    }
                // Group transcript rows identify the sender by verified
                // Nostr pubkey hex (senderPhotoLookupKey), not by mesh
                // peer ID, so cached photos/nicknames are also keyed by
                // that hex below. Mutual favorites cover contacts, but a
                // group member need not be a contact — the roster map
                // covers every active member of every known group.
                val nostrHexByPeerId = mutualRelationships.mapNotNull { relationship ->
                    val peerId = ContactIdentityResolver.peerIdForNoiseKey(
                        relationship.peerNoisePublicKey
                    )
                    val nostrHex = relationship.peerNostrPublicKey
                        ?.let { ContactIdentityResolver.nostrPubkeyHex(it) }
                        ?.lowercase()
                    if (nostrHex == null) null else peerId to nostrHex
                }.toMap() + groupMemberNostrHexByPeerId(groupRecords.value) { noiseKeyHex ->
                    ContactIdentityResolver.peerIdForNoiseKeyHex(noiseKeyHex)
                }
                val peerIDs = (
                    dataManager.favoritePeers +
                        state.connectedPeers.value +
                        dataManager.listPeerProfileIDs() +
                        mutualFingerprints +
                        nostrHexByPeerId.keys
                    ).toSet()
                val photos = mutableMapOf<String, androidx.compose.ui.graphics.ImageBitmap>()
                val nicknames = mutableMapOf<String, String>()
                for (peerID in peerIDs) {
                    val keys = profileCacheKeys(peerID) +
                        listOfNotNull(nostrHexByPeerId[peerID])
                    dataManager.loadPeerProfile(peerID)?.nickname
                        ?.takeIf { it.isNotBlank() }
                        ?.let { nickname ->
                            for (key in keys) nicknames[key] = nickname
                        }
                    dataManager.loadPeerPhotoBitmap(peerID)?.asImageBitmap()?.let { bitmap ->
                        for (key in keys) photos[key] = bitmap
                    }
                }
                _peerPhotos.value = photos
                _peerProfileNicknames.value = nicknames
            } catch (_: Exception) { }
        }
    }

    /**
     * Opportunistic profile fetch when opening a chat. Requests with the
     * cached version when one exists (the peer answers with the full
     * profile only when it is newer), so a missed announce still heals on
     * the next chat open. Same-version re-requests are cooldown-guarded.
     */
    fun maybeFetchPeerProfile(peerID: String) {
        try {
            com.bitchat.android.services.ProfileSyncManager.getInstance(getApplication())
                .fetchOnChatOpen(peerID)
        } catch (e: Exception) {
            Log.w(TAG, "Profile fetch for ${peerID.take(8)} failed: ${e.message}")
        }
    }

    /**
     * Opportunistic profile fetch for every active member of a group, on
     * group open / Chat Info open. Without this, a member whose photo was
     * never fetched through a 1:1 DM open shows only the initial-letter
     * avatar in the group transcript and member strip. Same cooldown and
     * staleness guards as the DM fetch, so repeat opens are cheap.
     */
    fun maybeFetchGroupMemberProfiles(groupId: String) {
        try {
            val record = groupKeyManager.getRecord(groupId)
            if (record == null) {
                Log.d(TAG, "Group member profile fetch: no record for ${groupId.take(14)}")
                return
            }
            val ownNoise = groupKeyManager.ownNoiseKeyHex()
            var fetching = 0
            for (member in record.members) {
                if (member.status != com.bitchat.android.model.GroupMemberStatus.ACTIVE) {
                    Log.d(TAG, "Group member profile fetch: skip non-active ${member.noiseKeyHex.take(8)}")
                    continue
                }
                if (member.noiseKeyHex.equals(ownNoise, ignoreCase = true)) continue
                val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
                if (peerId == null) {
                    Log.w(TAG, "Group member profile fetch: bad Noise key ${member.noiseKeyHex.take(8)}")
                    continue
                }
                fetching++
                maybeFetchPeerProfile(peerId)
            }
            Log.d(
                TAG,
                "Group member profile fetch: ${record.members.size} members, " +
                    "fetching $fetching for ${groupId.take(14)}"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Group member profile fetch failed: ${e.message}")
        }
    }

    /**
     * Mesh discovery can briefly drop a peer while transports hand over. Preserve its online
     * treatment for a short grace window to keep conversation rows from jumping between sections.
     * New connections still appear immediately.
     */
    private fun observeConversationPresenceWithDisconnectGrace() {
        viewModelScope.launch {
            state.connectedPeers.collect { connected ->
                val current = connected.toSet()
                current.forEach { peerID ->
                    conversationPresenceRemovalJobs.remove(peerID)?.cancel()
                }

                val displayed = conversationPresencePeers.value.toMutableList()
                connected.forEach { peerID ->
                    if (peerID !in displayed) displayed.add(peerID)
                }
                if (displayed != conversationPresencePeers.value) {
                    conversationPresencePeers.value = displayed
                }

                (displayed.toSet() - current).forEach { peerID ->
                    if (peerID in conversationPresenceRemovalJobs) return@forEach
                    conversationPresenceRemovalJobs[peerID] = launch {
                        delay(CONVERSATION_DISCONNECT_GRACE_MS)
                        if (peerID !in state.connectedPeers.value) {
                            conversationPresencePeers.value =
                                conversationPresencePeers.value - peerID
                        }
                        conversationPresenceRemovalJobs.remove(peerID)
                    }
                }
            }
        }
    }

    // Probes the length of each conversation's latest voice clip once, so
    // the Chats preview can read "[Audio] 3\"". The probe is a header-only
    // read (AudioDurationCache), and the result lands in _audioDurations,
    // which the conversations combine re-emits from.
    private fun observeAudioDurations() {
        viewModelScope.launch {
            state.privateChats.collect { chats ->
                val known = _audioDurations.value
                val latestClips = chats.values.mapNotNull { messages ->
                    messages.filter { it.type == BitchatMessageType.Audio }
                        .maxByOrNull { it.timestamp.time }
                }.filter { it.id !in known }
                for (message in latestClips) {
                    val seconds = AudioDurationCache.probeSeconds(message.content.trim())
                    if (seconds != null) {
                        _audioDurations.update { it + (message.id to seconds) }
                    }
                }
            }
        }
    }

    private fun observeConversationDisplayNames() {
        viewModelScope.launch {
            combine(
                state.peerNicknames,
                state.connectedPeers,
                state.peerFingerprints
            ) { peerNicknames, connectedPeers, _ ->
                connectedPeers.mapNotNull { peerID ->
                    peerNicknames[peerID]?.let { peerID to it }
                }.toMap()
            }.collect { connectedNames ->
                conversationListPreferences.canonicalizeAliases()
                com.bitchat.android.services.AppStateStore
                    .updatePrivateConversationDisplayNames(connectedNames)
            }
        }
    }

    fun cancelMediaSend(messageId: String) {
        // Delegate to MediaSendingManager which tracks transfer IDs and cleans up UI state
        mediaSendingManager.cancelMediaSend(messageId)
    }
    
    private fun loadAndInitialize() {
        // Load nickname
        val nickname = dataManager.loadNickname()
        state.setNickname(nickname)
        
        // Load data
        val (joinedChannels, protectedChannels) = channelManager.loadChannelData()
        state.setJoinedChannels(joinedChannels)
        state.setPasswordProtectedChannels(protectedChannels)
        
        // Initialize channel messages
        joinedChannels.forEach { channel ->
            if (!state.getChannelMessagesValue().containsKey(channel)) {
                val updatedChannelMessages = state.getChannelMessagesValue().toMutableMap()
                updatedChannelMessages[channel] = emptyList()
                state.setChannelMessages(updatedChannelMessages)
            }
        }
        
        // Load other data
        dataManager.loadFavorites()
        state.setFavoritePeers(dataManager.favoritePeers.toSet())
        dataManager.loadBlockedUsers()
        dataManager.loadGeohashBlockedUsers()

        // Log all favorites at startup
        dataManager.logAllFavorites()
        logCurrentFavoriteState()
        
        // Initialize session state monitoring
        initializeSessionStateMonitoring()

        // Bridge DebugSettingsManager -> Chat messages when verbose logging is on
        viewModelScope.launch {
            com.bitchat.android.ui.debug.DebugSettingsManager.getInstance().debugMessages.collect { msgs ->
                if (com.bitchat.android.ui.debug.DebugSettingsManager.getInstance().verboseLoggingEnabled.value) {
                    // Only show debug logs in the Mesh chat timeline to avoid leaking into geohash chats
                    val selectedLocation = state.selectedLocationChannel.value
                    if (selectedLocation is com.bitchat.android.geohash.ChannelID.Mesh) {
                        // Append only latest debug message as system message to avoid flooding
                        msgs.lastOrNull()?.let { dm ->
                            messageManager.addSystemMessage(dm.content)
                        }
                    }
                }
            }
        }
        
        // Initialize new geohash architecture
        geohashViewModel.initialize()

        // Initialize favorites persistence service
        com.bitchat.android.favorites.FavoritesPersistenceService.initialize(getApplication())

        // Reflect "they favorited us" changes into reactive UI state (drives star celebrations)
        refreshPeerFavoritedUs()
        try {
            com.bitchat.android.favorites.FavoritesPersistenceService.shared.addListener(
                favoriteRelationshipChangeListener
            )
            favoriteRelationshipListenerRegistered = true
        } catch (_: Exception) { }

        // Load verified fingerprints from secure storage
        verificationHandler.loadVerifiedFingerprints()


        // Group chat (S1 spine): bundle DMs ride the existing DM path
        // (mesh-first with Nostr fallback); a DROPPED route means the push
        // did not leave this device. Sent echoes land in the group
        // conversation, marked read because we wrote them.
        groupKeyManager.dmSender =
            com.bitchat.android.services.GroupKeyManager.DmSender { content, toPeerID, nickname, messageId ->
                val router = com.bitchat.android.services.MessageRouter.getInstance(
                    getApplication(),
                    mesh
                )
                router.sendPrivate(content, toPeerID, nickname, messageId) !=
                    com.bitchat.android.services.MessageRouter.RouteResult.DROPPED
            }

        // Group chat (S2): signed control events (roster delta / remove)
        // ride the Nostr group broadcast, sealed under the new key. A
        // failed post returns false; the transition is not re-published —
        // members still learn the roster from the bundle+snapshot DM.
        groupKeyManager.controlEventPoster = { event ->
            groupMessageSender.postControlEvent(event)
        }
        groupMessageSender.deliverEcho = { groupId, echo ->
            viewModelScope.launch {
                messageManager.addPrivateMessageDurably(
                    peerID = groupId,
                    message = echo,
                    forceRead = true
                )
            }
        }

        // Ensure NostrTransport knows our mesh peer ID for embedded packets
        try {
            val nostrTransport = com.bitchat.android.nostr.NostrTransport.getInstance(getApplication())
            nostrTransport.senderPeerID = mesh.myPeerID
        } catch (_: Exception) { }

        // Note: Mesh service is now started by MainActivity

        // BLE receives are inserted by MessageHandler path; no VoiceNoteBus for Tor in this branch.
    }
    
    override fun onCleared() {
        if (favoriteRelationshipListenerRegistered) {
            runCatching {
                FavoritesPersistenceService.shared.removeListener(
                    favoriteRelationshipChangeListener
                )
            }
            favoriteRelationshipListenerRegistered = false
        }
        geohashViewModel.shutdownUiSubscriptions()
        com.bitchat.android.services.AppStateStore.setSelectedPrivateChatPeer(null)
        // Note: Mesh service lifecycle is now managed by MainActivity
    }
    
    // MARK: - Nickname Management
    
    /**
     * Own profile photo chosen during onboarding setup, if any.
     * Local only: the mesh carries nickname + fingerprint, never a photo.
     */
    fun loadAvatarBitmap(): androidx.compose.ui.graphics.ImageBitmap? {
        return dataManager.loadAvatarBitmap()?.asImageBitmap()
    }

    fun setNickname(newNickname: String) {
        state.setNickname(newNickname)
        dataManager.saveNickname(newNickname)
        mesh.sendBroadcastAnnounce()
        // A nickname change bumps the profile version: push the new version
        // to favorites over Nostr so they fetch the updated profile.
        try {
            com.bitchat.android.services.ProfileSyncManager.getInstance(getApplication())
                .announceOwnProfileChange()
        } catch (_: Exception) { }
        // Group members who are not contacts learn the owner's name
        // from the roster, so re-push roster nicknames for owned groups.
        try { groupKeyManager.syncAllRosterNicknames() } catch (_: Exception) { }
        // Our tile's initial may have changed in owned groups' icons.
        groupIconManager.scheduleAllOwnedIconChecks()
    }
    
    /**
     * Ensure Nostr DM subscription for a geohash conversation key if known
     */
    private fun ensureGeohashDMSubscriptionIfNeeded(convKey: String) {
        geohashViewModel.ensureGeohashDMSubscriptionForConversation(convKey)
    }

    // MARK: - Channel Management (delegated)
    
    fun joinChannel(channel: String, password: String? = null): Boolean {
        return channelManager.joinChannel(channel, password, mesh.myPeerID)
    }
    
    fun switchToChannel(channel: String?) {
        channelManager.switchToChannel(channel)
    }
    
    fun leaveChannel(channel: String) {
        channelManager.leaveChannel(channel)
        mesh.sendMessage("left $channel", emptyList(), null)
    }
    
    // MARK: - Group Chat (S1 spine)

    /**
     * Creates a group with this device as owner and [inviteeNoiseKeyHexes]
     * as members (instant-add, plan v15 §1.5: at least 2 invitees, each a
     * contact). Returns the record, or null when validation fails. On
     * success the new group's broadcast subscription opens immediately.
     */
    fun createGroup(name: String, inviteeNoiseKeyHexes: List<String>): com.bitchat.android.model.GroupRecord? {
        val record = groupKeyManager.createGroup(name, inviteeNoiseKeyHexes) ?: return null
        com.bitchat.android.nostr.NostrBackgroundRuntime.refreshGroupSubscriptions()
        // Owner-rendered icon: first broadcast for the new group.
        groupIconManager.scheduleIconCheck(record.groupId)
        // WeChat-style join system message: "You invited Alice, Bob to
        // the group chat". The notice creates the group's Chats row — a
        // group with no messages is otherwise invisible. Posted through
        // the same durable funnel as the friend-accept notice.
        viewModelScope.launch {
            val invitedNames = inviteeNoiseKeyHexes
                .map { it.trim().lowercase() }.distinct()
                .map { noiseKeyHex ->
                    ContactDirectory.resolve(noiseKeyHex).displayName
                        ?.takeIf { it.isNotBlank() }
                        ?: "Unknown"
                }
            val message = groupJoinSystemMessage(
                record.groupId,
                creatorJoinMessageText(invitedNames)
            )
            withContext(Dispatchers.Main) {
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = message,
                    suppressUnread = true,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        }
        return record
    }

    /**
     * Contacts the owner may add to [groupId] (mutual favorites with a
     * Nostr pubkey, not already an active member — a removed member may
     * be added back). Empty for a non-owner — the picker only opens for
     * the owner.
     */
    fun groupAddCandidates(groupId: String): List<com.bitchat.android.services.GroupKeyManager.AddCandidate> {
        val record = groupKeyManager.getRecord(groupId) ?: return emptyList()
        val ownNoise = groupKeyManager.ownNoiseKeyHex() ?: return emptyList()
        if (!record.ownerNoiseKeyHex.equals(ownNoise, ignoreCase = true)) return emptyList()
        return groupKeyManager.addCandidates(groupId)
    }

    /** Our own Noise key hex, for marking self in a group roster. */
    fun ownGroupNoiseKeyHex(): String? = groupKeyManager.ownNoiseKeyHex()

    /** True when this device is the owner of [groupId]. */
    fun isGroupOwner(groupId: String): Boolean {
        val record = groupKeyManager.getRecord(groupId) ?: return false
        val ownNoise = groupKeyManager.ownNoiseKeyHex() ?: return false
        return record.ownerNoiseKeyHex.equals(ownNoise, ignoreCase = true)
    }

    /**
     * Owner adds a contact to the group — in immediately, no accept step
     * (instant-add, plan v14). Returns the new record, or null when
     * validation fails. On success the new member's broadcast
     * subscription opens immediately.
     */
    fun addGroupMember(groupId: String, contactNoiseKeyHex: String): com.bitchat.android.model.GroupRecord? {
        val record = groupKeyManager.addMember(groupId, contactNoiseKeyHex) ?: return null
        com.bitchat.android.nostr.NostrBackgroundRuntime.refreshGroupSubscriptions()
        groupIconManager.scheduleIconCheck(record.groupId)
        return record
    }

    /**
     * Owner removes a member. Returns the new record, or null when
     * validation fails. The removed member's client deletes the group
     * locally on receipt of the owner-signed removal notice.
     */
    fun removeGroupMember(groupId: String, targetNoiseKeyHex: String): com.bitchat.android.model.GroupRecord? {
        val record = groupKeyManager.removeMember(groupId, targetNoiseKeyHex) ?: return null
        groupIconManager.scheduleIconCheck(record.groupId)
        return record
    }

    // MARK: - Group Chat Info (S8, plan v16 §S8)

    // Which group the Chat Info screen is open for, if any. Held here
    // (like privateChatSheetPeer) so the header "…" menu opens it from
    // both hosts of the chat: the full-screen page and the bottom sheet
    // over a channel timeline. LinkzShell renders the page while set;
    // back just clears it and reveals the chat underneath.
    private val _groupInfoGroupId = MutableStateFlow<String?>(null)
    val groupInfoGroupId: StateFlow<String?> = _groupInfoGroupId.asStateFlow()

    fun showGroupChatInfo(groupId: String) {
        val canonical = ContactDirectory.canonicalConversationId(groupId)
        // Owner opening Chat Info is a natural sync point: if roster
        // nicknames are stale or missing, push current names to all
        // members (no-op when unchanged or not the owner).
        try { groupKeyManager.syncRosterNicknames(canonical) } catch (_: Exception) { }
        // Owner opening Chat Info also re-checks the group icon
        // (no-op for non-owners and unchanged inputs).
        groupIconManager.scheduleIconCheck(canonical)
        // Member strip photos: fetch any member profile not yet cached.
        maybeFetchGroupMemberProfiles(canonical)
        // Re-post my group alias (daily gate) so late joiners learn it.
        try { maybeRebroadcastOwnGroupAlias(canonical) } catch (_: Exception) { }
        _groupInfoGroupId.value = canonical
    }

    fun hideGroupChatInfo() {
        _groupInfoGroupId.value = null
    }

    // Groups marked "Save to Contacts" in Chat Info. No behaviour reads
    // this yet — there is no saved-groups list — the value only persists.
    val savedGroupIds: StateFlow<Set<String>> = conversationListPreferences.savedGroups

    internal fun toggleGroupSaved(groupId: String) {
        conversationListPreferences.toggleSaved(groupId)
    }

    // Groups where "Display Members' Nicknames" is off. PrivateChatContent
    // reads this to hide sender names in the group transcript.
    val nicknamesHiddenGroupIds: StateFlow<Set<String>> =
        conversationListPreferences.nicknamesHiddenGroups

    internal fun toggleGroupNicknamesHidden(groupId: String) {
        conversationListPreferences.toggleNicknamesHidden(groupId)
    }

    // Chat Info local stores (2026-12-15): remark, background, aliases.
    val groupRemarks: StateFlow<Map<String, String>> =
        conversationListPreferences.groupRemarks
    val groupBackgrounds: StateFlow<Map<String, String>> =
        conversationListPreferences.groupBackgrounds
    internal val groupAliases: StateFlow<
        Map<String, Map<String, com.bitchat.android.services.ConversationListPreferences.GroupAliasEntry>>
        > = conversationListPreferences.groupAliases

    /** Set or clear (blank) this device's remark for a group. Local only. */
    internal fun setGroupRemark(groupId: String, remark: String) {
        conversationListPreferences.setGroupRemark(groupId, remark)
    }

    /** Set or clear (null) this device's chat background preset for a group. */
    internal fun setGroupBackground(groupId: String, presetId: String?) {
        conversationListPreferences.setGroupBackground(groupId, presetId)
    }

    /**
     * Owner renames the group; broadcasts the signed rename and posts
     * the same system message members post on receipt. Returns false
     * when not owner / invalid / post failed (local rename kept).
     */
    internal fun renameGroup(groupId: String, newName: String): Boolean {
        val record = groupKeyManager.renameGroup(groupId, newName) ?: return false
        postOwnGroupControlSystemMessage(
            groupId = record.groupId,
            controlSequence = record.controlSequence,
            text = com.bitchat.android.model.groupRenameSystemText(
                "You", record.groupName
            ),
            suppressUnread = true
        )
        return true
    }

    /** Owner sets/clears the group notice; same sync path as rename. */
    internal fun setGroupNotice(groupId: String, text: String): Boolean {
        val record = groupKeyManager.setGroupNotice(groupId, text) ?: return false
        postOwnGroupControlSystemMessage(
            groupId = record.groupId,
            controlSequence = record.controlSequence,
            text = com.bitchat.android.model.groupNoticeSystemText(
                record.latestAnnouncement?.text ?: ""
            ),
            suppressUnread = true
        )
        return true
    }

    private fun postOwnGroupControlSystemMessage(
        groupId: String,
        controlSequence: Long,
        text: String,
        suppressUnread: Boolean
    ) {
        viewModelScope.launch {
            withContext(Dispatchers.Main) {
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = com.bitchat.android.model.groupControlSystemMessage(
                        groupId = groupId,
                        controlSequence = controlSequence,
                        text = text
                    ),
                    suppressUnread = suppressUnread,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        }
    }

    /** Set or clear (blank) my per-group alias; broadcasts to the group. */
    internal fun setOwnGroupAlias(groupId: String, alias: String): Boolean =
        groupKeyManager.setOwnGroupAlias(groupId, alias)

    // Last alias re-broadcast per group, in-memory: opening Chat Info
    // re-posts my alias at most once a day so late joiners learn it.
    private val aliasRebroadcastAt = mutableMapOf<String, Long>()

    internal fun maybeRebroadcastOwnGroupAlias(groupId: String) {
        val now = System.currentTimeMillis()
        val last = aliasRebroadcastAt[groupId.lowercase()] ?: 0L
        if (now - last < 24 * 60 * 60 * 1000L) return
        if (groupKeyManager.rebroadcastOwnGroupAlias(groupId)) {
            aliasRebroadcastAt[groupId.lowercase()] = now
        }
    }

    /**
     * Clears a group's local message history (Chat Info → Clear Chat
     * History). Local only: the roster and keys are untouched, the chat
     * stays open on an empty transcript, and the Chats row returns on
     * the next message. Mute/pin/save/nicknames prefs are kept — this is
     * a history wipe, not a conversation delete.
     */
    fun clearGroupChatHistory(groupId: String) {
        val canonicalID = ContactDirectory.canonicalConversationId(groupId)
        viewModelScope.launch {
            val messageIDs = withContext(Dispatchers.IO) {
                com.bitchat.android.services.AppStateStore
                    .clearPrivateConversationHistory(canonicalID)
            }
            val unreadAliases = matchingUnreadAliases(
                unreadConversationIDs = state.getUnreadPrivateMessagesValue(),
                canonicalConversationID = canonicalID,
                canonicalize = ContactDirectory::canonicalConversationId
            )
            state.setPrivateChats(
                ContactDirectory.canonicalizePrivateChats(
                    com.bitchat.android.services.AppStateStore.privateMessages.value
                )
            )
            state.setUnreadPrivateMessages(
                state.getUnreadPrivateMessagesValue() - unreadAliases
            )
            seenMessageStore.remove(messageIDs)
            clearNotificationsForSender(canonicalID)
        }
    }

    // MARK: - Private Chat Management (delegated)
    
    suspend fun startPrivateChat(peerID: String) {
        // For geohash conversation keys, ensure DM subscription is active
        if (peerID.startsWith("nostr_")) {
            ensureGeohashDMSubscriptionIfNeeded(peerID)
        }

        val (conversationID, success) = withContext(Dispatchers.IO) {
            val canonicalID = ContactDirectory.canonicalConversationId(peerID)
            com.bitchat.android.services.AppStateStore
                .loadPrivateConversationHistory(canonicalID)
            state.setPrivateChats(
                ContactDirectory.canonicalizePrivateChats(
                    com.bitchat.android.services.AppStateStore.privateMessages.value
                )
            )
            val unreadAliases = matchingUnreadAliases(
                unreadConversationIDs = state.getUnreadPrivateMessagesValue(),
                canonicalConversationID = canonicalID,
                canonicalize = ContactDirectory::canonicalConversationId
            )
            canonicalID to privateChatManager.startPrivateChat(
                peerID = canonicalID,
                meshService = mesh,
                unreadAliases = unreadAliases
            )
        }
        if (success) {
            // Opening a group re-sends any envelopes still queued in its
            // durable outbox (exact persisted bytes, never re-encrypted).
            if (com.bitchat.android.model.GroupChat.isGroupId(conversationID)) {
                groupMessageSender.retryOutbox(conversationID)
            }
            // Notify notification manager about current private chat
            setCurrentPrivateChatPeer(conversationID)
            // Clear notifications for this sender since user is now viewing the chat
            clearNotificationsForSender(conversationID)
        }
    }
    
    fun endPrivateChat() {
        val conversationID = state.getSelectedPrivateChatPeerValue()
        privateChatManager.endPrivateChat()
        if (conversationID != null) {
            com.bitchat.android.services.AppStateStore
                .releasePrivateConversationHistory(conversationID)
            state.setPrivateChats(
                ContactDirectory.canonicalizePrivateChats(
                    com.bitchat.android.services.AppStateStore.privateMessages.value
                )
            )
        }
        // Notify notification manager that no private chat is active
        setCurrentPrivateChatPeer(null)
        // Clear mesh mention notifications since user is now back in mesh chat
        clearMeshMentionNotifications()
        // Ensure sheet is hidden
        hidePrivateChatSheet()
    }

    internal suspend fun deletePrivateConversation(
        peerOrConversationID: String
    ): com.bitchat.android.services.DeletedPrivateConversation? {
        val canonicalID = ContactDirectory.canonicalConversationId(peerOrConversationID)
        val wasPinned = conversationListPreferences.isPinned(canonicalID)
        val wasMuted = conversationListPreferences.isMuted(canonicalID)
        val draft = conversationListPreferences.draftFor(canonicalID)
        val unreadAliases = matchingUnreadAliases(
            unreadConversationIDs = state.getUnreadPrivateMessagesValue(),
            canonicalConversationID = canonicalID,
            canonicalize = ContactDirectory::canonicalConversationId
        )
        val deletion = withContext(Dispatchers.IO) {
            com.bitchat.android.services.AppStateStore
                .deletePrivateConversationAndWait(canonicalID)
        }?.copy(
            wasPinned = wasPinned,
            wasMuted = wasMuted,
            draft = draft
        ) ?: return null
        conversationListPreferences.removeConversation(canonicalID)

        state.setPrivateChats(
            ContactDirectory.canonicalizePrivateChats(
                com.bitchat.android.services.AppStateStore.privateMessages.value
            )
        )
        state.setUnreadPrivateMessages(
            state.getUnreadPrivateMessagesValue() - unreadAliases
        )
        seenMessageStore.remove(deletion.messageIDs)

        val selected = state.getSelectedPrivateChatPeerValue()
        if (
            selected != null &&
            ContactDirectory.canonicalConversationId(selected)
                .equals(canonicalID, ignoreCase = true)
        ) {
            privateChatManager.endPrivateChat()
            setCurrentPrivateChatPeer(null)
        }
        val sheetPeer = state.getPrivateChatSheetPeerValue()
        if (
            sheetPeer != null &&
            ContactDirectory.canonicalConversationId(sheetPeer)
                .equals(canonicalID, ignoreCase = true)
        ) {
            hidePrivateChatSheet()
        }
        clearNotificationsForSender(canonicalID)
        notificationManager.removeConversationShortcut(canonicalID)
        return deletion
    }

    internal suspend fun restoreDeletedConversation(
        deletion: com.bitchat.android.services.DeletedPrivateConversation
    ): Boolean {
        val restored = withContext(Dispatchers.IO) {
            com.bitchat.android.services.AppStateStore
                .restoreDeletedConversation(deletion)
        }
        if (!restored) return false
        if (deletion.wasPinned != conversationListPreferences.isPinned(deletion.conversationID)) {
            conversationListPreferences.togglePinned(deletion.conversationID)
        }
        if (deletion.wasMuted != conversationListPreferences.isMuted(deletion.conversationID)) {
            conversationListPreferences.toggleMuted(deletion.conversationID)
        }
        deletion.draft?.let {
            conversationListPreferences.setDraft(deletion.conversationID, it)
        }
        state.setPrivateChats(
            ContactDirectory.canonicalizePrivateChats(
                com.bitchat.android.services.AppStateStore.privateMessages.value
            )
        )
        if (deletion.unreadMessageCount > 0) {
            state.setUnreadPrivateMessages(
                state.getUnreadPrivateMessagesValue() + deletion.conversationID
            )
        }
        return true
    }

    internal suspend fun setConversationRead(
        conversationID: String,
        isRead: Boolean
    ): Boolean {
        val canonicalID = ContactDirectory.canonicalConversationId(conversationID)
        val updated = withContext(Dispatchers.IO) {
            com.bitchat.android.services.AppStateStore
                .setPrivateConversationRead(canonicalID, isRead)
        }
        if (!updated) return false
        state.setUnreadPrivateMessages(
            if (isRead) {
                state.getUnreadPrivateMessagesValue().filterNotTo(mutableSetOf()) {
                    ContactDirectory.canonicalConversationId(it)
                        .equals(canonicalID, ignoreCase = true)
                }
            } else {
                state.getUnreadPrivateMessagesValue() + canonicalID
            }
        )
        return true
    }

    internal fun toggleConversationPinned(conversationID: String) {
        conversationListPreferences.togglePinned(conversationID)
    }

    internal fun toggleConversationMuted(conversationID: String) {
        conversationListPreferences.toggleMuted(conversationID)
    }

    internal fun conversationDraft(conversationID: String?): String =
        conversationID
            ?.let(ContactDirectory::canonicalConversationId)
            ?.lowercase()
            ?.let(conversationListPreferences.drafts.value::get)
            .orEmpty()

    internal fun setConversationDraft(conversationID: String?, text: String) {
        if (conversationID.isNullOrBlank()) return
        conversationListPreferences.setDraft(conversationID, text)
    }

    // MARK: - Open Latest Unread Private Chat

    fun openLatestUnreadPrivateChat() {
        try {
            val unreadKeys = state.getUnreadPrivateMessagesValue()
            if (unreadKeys.isEmpty()) return

            val me = state.getNicknameValue() ?: mesh.myPeerID
            val chats = state.getPrivateChatsValue()

            // Pick the latest incoming message among unread conversations
            var bestKey: String? = null
            var bestTime: Long = Long.MIN_VALUE

            unreadKeys.forEach { key ->
                val list = chats[key]
                if (!list.isNullOrEmpty()) {
                    // Prefer the latest incoming message (sender != me), fallback to last message
                    val latestIncoming = list.lastOrNull { it.sender != me }
                    val candidateTime = (latestIncoming ?: list.last()).timestamp.time
                    if (candidateTime > bestTime) {
                        bestTime = candidateTime
                        bestKey = key
                    }
                }
            }

            val targetKey = bestKey ?: unreadKeys.firstOrNull() ?: return

            val openPeer: String = if (targetKey.startsWith("nostr_")) {
                // Use the exact conversation key for geohash DMs and ensure DM subscription
                ensureGeohashDMSubscriptionIfNeeded(targetKey)
                targetKey
            } else {
                // Resolve to a canonical mesh peer if needed
                val canonical = com.bitchat.android.services.ConversationAliasResolver.resolveCanonicalPeerID(
                selectedPeerID = targetKey,
                connectedPeers = state.getConnectedPeersValue(),
                meshNoiseKeyForPeer = { pid -> mesh.getPeerInfo(pid)?.noisePublicKey },
                nostrPubHexForAlias = { alias -> com.bitchat.android.nostr.GeohashAliasRegistry.get(alias) },
                findNoiseKeyForNostr = { key -> com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNoiseKey(key) }
                )
                canonical ?: targetKey
            }

            showPrivateChatSheet(openPeer)
        } catch (e: Exception) {
            Log.w(TAG, "openLatestUnreadPrivateChat failed: ${e.message}")
        }
    }

    // END - Open Latest Unread Private Chat

    
    // MARK: - Message Sending
    
    fun sendMessage(
        content: String,
        onAccepted: (Boolean) -> Unit = {}
    ) {
        if (content.isEmpty()) {
            onAccepted(false)
            return
        }
        
        // Check for commands
        if (content.startsWith("/")) {
            val selectedLocationForCommand = state.selectedLocationChannel.value
            commandProcessor.processCommand(content, mesh, mesh.myPeerID, { messageContent, mentions, channel ->
                if (selectedLocationForCommand is com.bitchat.android.geohash.ChannelID.Location) {
                    // Route command-generated public messages via Nostr in geohash channels
                    geohashViewModel.sendGeohashMessage(
                        messageContent,
                        selectedLocationForCommand.channel,
                        mesh.myPeerID,
                        state.getNicknameValue()
                    )
                } else if (channel != null && channelManager.hasChannelKey(channel)) {
                    channelManager.sendEncryptedChannelMessage(
                        messageContent,
                        mentions,
                        channel,
                        state.getNicknameValue(),
                        mesh.myPeerID,
                        onEncryptedPayload = {
                            mesh.sendMessage(messageContent, mentions, channel)
                        },
                        onFallback = {
                            mesh.sendMessage(messageContent, mentions, channel)
                        }
                    )
                } else {
                    mesh.sendMessage(messageContent, mentions, channel)
                }
            }, this)
            onAccepted(true)
            return
        }
        
        val mentions = messageManager.parseMentions(content, mesh.getPeerNicknames().values.toSet(), state.getNicknameValue())
        var selectedPeer = state.getSelectedPrivateChatPeerValue()
        val currentChannelValue = state.getCurrentChannelValue()
        
        if (selectedPeer != null) {
            // If the selected peer is a temporary Nostr alias or a noise-hex identity, resolve to a canonical target
            selectedPeer = ContactDirectory.canonicalConversationId(
                com.bitchat.android.services.ConversationAliasResolver.resolveCanonicalPeerID(
                selectedPeerID = selectedPeer,
                connectedPeers = state.getConnectedPeersValue(),
                meshNoiseKeyForPeer = { pid -> mesh.getPeerInfo(pid)?.noisePublicKey },
                nostrPubHexForAlias = { alias -> com.bitchat.android.nostr.GeohashAliasRegistry.get(alias) },
                findNoiseKeyForNostr = { key -> com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNoiseKey(key) }
                )
            ).also { canonical ->
                if (canonical != state.getSelectedPrivateChatPeerValue()) {
                    privateChatManager.startPrivateChat(canonical, mesh)
                    // If we're in the private chat sheet, update its active peer too
                    if (state.getPrivateChatSheetPeerValue() != null) {
                        showPrivateChatSheet(canonical)
                    }
                }
            }
            // Group message: never through MessageRouter.sendPrivate().
            // The group path encrypts once with the shared group key and
            // posts one Nostr broadcast event (plan v15 §1.4).
            if (com.bitchat.android.model.GroupChat.isGroupId(selectedPeer)) {
                val groupId = selectedPeer
                viewModelScope.launch {
                    onAccepted(groupMessageSender.sendGroupMessage(groupId, content) != null)
                }
                return
            }
            // Send private message
            val recipientNickname = nicknameForPeer(selectedPeer)
            val destination = selectedPeer
            viewModelScope.launch {
                val accepted = privateChatManager.sendPrivateMessageDurably(
                    content,
                    destination,
                    recipientNickname,
                    state.getNicknameValue(),
                    mesh.myPeerID
                ) { messageContent, peerID, recipientNicknameParam, messageId ->
                    val router = com.bitchat.android.services.MessageRouter.getInstance(
                        getApplication(),
                        mesh
                    )
                    val route = router.sendPrivate(
                        messageContent,
                        peerID,
                        recipientNicknameParam,
                        messageId
                    )
                    if (route == com.bitchat.android.services.MessageRouter.RouteResult.NOSTR) {
                        messageManager.updateMessageDeliveryStatus(
                            messageId,
                            com.bitchat.android.model.DeliveryStatus.Sent
                        )
                    }
                }
                onAccepted(accepted)
            }
        } else {
            // Check if we're in a location channel
            val selectedLocationChannel = state.selectedLocationChannel.value
            if (selectedLocationChannel is com.bitchat.android.geohash.ChannelID.Location) {
                // Send to geohash channel via Nostr ephemeral event
                geohashViewModel.sendGeohashMessage(content, selectedLocationChannel.channel, mesh.myPeerID, state.getNicknameValue())
            } else {
                // Send public/channel message via mesh
                val message = BitchatMessage(
                    sender = state.getNicknameValue() ?: mesh.myPeerID,
                    content = content,
                    timestamp = Date(),
                    isRelay = false,
                    senderPeerID = mesh.myPeerID,
                    mentions = if (mentions.isNotEmpty()) mentions else null,
                    channel = currentChannelValue
                )

                if (currentChannelValue != null) {
                    channelManager.addChannelMessage(currentChannelValue, message, mesh.myPeerID)

                    // Check if encrypted channel
                    if (channelManager.hasChannelKey(currentChannelValue)) {
                        channelManager.sendEncryptedChannelMessage(
                            content,
                            mentions,
                            currentChannelValue,
                            state.getNicknameValue(),
                            mesh.myPeerID,
                            onEncryptedPayload = { encryptedData ->
                                mesh.sendMessage(content, mentions, currentChannelValue)
                            },
                            onFallback = {
                                mesh.sendMessage(content, mentions, currentChannelValue)
                            }
                        )
                    } else {
                        mesh.sendMessage(content, mentions, currentChannelValue)
                    }
                } else {
                    messageManager.addMessage(message)
                    mesh.sendMessage(content, mentions, null)
                }
            }
            onAccepted(true)
        }
    }

    // MARK: - Utility Functions
    
    fun getPeerIDForNickname(nickname: String): String? {
        return mesh.getPeerNicknames().entries.find { it.value == nickname }?.key
    }
    
    fun toggleFavorite(peerID: String) {
        Log.d("ChatViewModel", "toggleFavorite called for peerID: $peerID")
        privateChatManager.toggleFavorite(peerID)

        // Persist relationship in FavoritesPersistenceService
        try {
            var noiseKey: ByteArray? = null
            var nickname: String = mesh.getPeerNicknames()[peerID] ?: peerID

            val peerInfo = mesh.getPeerInfo(peerID)
            if (peerInfo?.noisePublicKey != null) {
                noiseKey = peerInfo.noisePublicKey
                nickname = peerInfo.nickname
            } else if (ContactIdentityResolver.isNoiseKeyHex(peerID)) {
                noiseKey = ContactIdentityResolver.bytesFromHex(peerID)
                val rel = noiseKey?.let {
                    com.bitchat.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(it)
                }
                if (rel != null) nickname = rel.peerNickname
            } else {
                val contact = ContactDirectory.resolve(peerID)
                noiseKey = contact.noisePublicKey
                contact.displayName?.let { nickname = it }
            }

            if (noiseKey != null) {
                val identityManager = com.bitchat.android.identity.SecureIdentityStateManager(getApplication())
                val fingerprint = identityManager.generateFingerprint(noiseKey!!)
                val isNowFavorite = dataManager.favoritePeers.contains(fingerprint)

                com.bitchat.android.favorites.FavoritesPersistenceService.shared.updateFavoriteStatus(
                    noisePublicKey = noiseKey!!,
                    nickname = nickname,
                    isFavorite = isNowFavorite
                )

                try {
                    com.bitchat.android.services.MessageRouter
                        .getInstance(getApplication(), mesh)
                        .sendFavoriteNotification(peerID, isNowFavorite)
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }

        // Log current state after toggle
        logCurrentFavoriteState()
    }

    // Linkz remark names: local-only display overrides, like WeChat
    // remarks. The tick forces the shell to re-read remarks after an
    // edit, since DataManager prefs are not a StateFlow.
    private val _remarksTick = MutableStateFlow(0)
    val remarksTick: StateFlow<Int> = _remarksTick.asStateFlow()

    fun getRemark(peerID: String): String? = dataManager.getRemark(peerID)

    fun setRemark(peerID: String, remark: String) {
        dataManager.setRemark(peerID, remark)
        _remarksTick.value += 1
    }

    // Linkz own profile fields: gender, region, and status ("What's
    // Up") on the Profile page. Local only, same tick pattern as
    // remarks — DataManager prefs are not a StateFlow.
    private val _profileTick = MutableStateFlow(0)
    val profileTick: StateFlow<Int> = _profileTick.asStateFlow()

    fun getProfileGender(): String = dataManager.getProfileGender()

    fun setProfileGender(gender: String) {
        dataManager.setProfileGender(gender)
        _profileTick.value += 1
    }

    fun getProfileRegion(): String = dataManager.getProfileRegion()

    fun setProfileRegion(region: String) {
        dataManager.setProfileRegion(region)
        _profileTick.value += 1
    }

    fun getProfileStatus(): String = dataManager.getProfileStatus()

    fun setProfileStatus(status: String) {
        dataManager.setProfileStatus(status)
        _profileTick.value += 1
    }

    // MARK: - One-time invite friend requests (New Friends inbox)

    /** Process-wide request list, written by the background Nostr processor on arrival and by the UI below. */
    val friendRequests: StateFlow<List<FriendRequest>> = AppStateStore.friendRequests

    private val _inviteTick = MutableStateFlow(0)
    val inviteTick: StateFlow<Int> = _inviteTick.asStateFlow()

    /** Live invite code, or null when there is none, it was used, or it expired. */
    fun getInviteStatus(): InviteCodeManager.InviteStatus =
        InviteCodeManager.status(getApplication())

    /** Live invite, generating a fresh one when the old one is dead. */
    fun getOrCreateInviteCode(): NostrIdentity {
        val existing = InviteCodeManager.getLiveInvite(getApplication())
        if (existing != null) return existing
        val created = InviteCodeManager.regenerateInvite(getApplication())
        NostrBackgroundRuntime.refreshInviteSubscription()
        _inviteTick.value += 1
        return created
    }

    /** New keypair; the previous code stops working immediately. */
    fun regenerateInviteCode(): NostrIdentity {
        val created = InviteCodeManager.regenerateInvite(getApplication())
        NostrBackgroundRuntime.refreshInviteSubscription()
        _inviteTick.value += 1
        return created
    }

    /** Invite code prefilled by scanning a QR code (VerificationSheet) or pasting. */
    private val _pendingInviteNpub = MutableStateFlow<String?>(null)
    val pendingInviteNpub: StateFlow<String?> = _pendingInviteNpub.asStateFlow()

    fun onInviteCodeScanned(invitePubkeyHex: String) {
        _pendingInviteNpub.value = invitePubkeyHex
    }

    fun clearPendingInviteNpub() {
        _pendingInviteNpub.value = null
    }

    enum class SendFriendRequestResult { SENT, INVALID_CODE, SELF_CODE, NO_IDENTITY }

    // S5 identity PoP signing. Lazy: constructing the service touches
    // encrypted prefs; keys are the same persisted pair the group
    // owner signatures use.
    private val identityEncryptionService by lazy {
        EncryptionService(getApplication<Application>().applicationContext)
    }

    /**
     * Own (signingKeyHex, popSignatureHex) for a friend-exchange
     * payload, or ("", "") when the signing key is unavailable — the
     * payload then looks like an old build's and the peer stores no
     * signing key for us (legacy path, never a forged binding).
     */
    private fun ownIdentityProof(
        requestId: String,
        nostrPubkeyHex: String,
        noiseKeyHex: String,
        createdAtMs: Long
    ): Pair<String, String> {
        val signingKeyHex = try {
            identityEncryptionService.getSigningPublicKey()
                ?.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        } ?: return "" to ""
        val tuple = IdentityTuple(
            requestId = requestId,
            nostrPubkeyHex = nostrPubkeyHex.lowercase(),
            noiseKeyHex = noiseKeyHex.lowercase(),
            signingKeyHex = signingKeyHex.lowercase()
        )
        val signature = IdentityProof.signEd25519Proof(tuple, createdAtMs) { data ->
            identityEncryptionService.signData(data)
        } ?: return "" to ""
        return tuple.signingKeyHex to signature
    }

    /**
     * Send a friend request to a one-time invite code. The invite npub can
     * carry only a request — it never becomes a DM channel — and the code
     * dies after this one request or 7 days, whichever comes first.
     */
    fun sendFriendRequest(inviteCodeText: String, greeting: String): SendFriendRequestResult {
        val inviteHex = InviteCodeManager.parseInviteCode(inviteCodeText)
            ?: return SendFriendRequestResult.INVALID_CODE
        val myIdentity = try {
            NostrIdentityBridge.getCurrentNostrIdentity(getApplication())
        } catch (_: Exception) {
            null
        } ?: return SendFriendRequestResult.NO_IDENTITY
        if (inviteHex.equals(myIdentity.publicKeyHex, ignoreCase = true)) {
            return SendFriendRequestResult.SELF_CODE
        }
        val myNoiseKeyHex = try {
            mesh.getStaticNoisePublicKey()?.let { ContactIdentityResolver.noiseKeyHex(it) }
        } catch (_: Exception) {
            null
        } ?: return SendFriendRequestResult.NO_IDENTITY
        val requestId = java.util.UUID.randomUUID().toString()
        val createdAtMs = System.currentTimeMillis()
        val (mySigningKeyHex, popSignatureHex) = ownIdentityProof(
            requestId, myIdentity.publicKeyHex, myNoiseKeyHex, createdAtMs
        )
        val payload = FriendRequestPayload(
            requestId = requestId,
            fromPubkeyHex = myIdentity.publicKeyHex.lowercase(),
            fromNickname = state.getNicknameValue().orEmpty(),
            fromNoiseKeyHex = myNoiseKeyHex.lowercase(),
            greeting = greeting.trim(),
            createdAtMs = createdAtMs,
            fromSigningKeyHex = mySigningKeyHex,
            popSignatureHex = popSignatureHex
        )
        NostrTransport.getInstance(getApplication()).sendFriendRequest(
            inviteHex,
            FriendRequestProtocol.encodeRequest(payload)
        )
        // Record the outgoing request so the accept can be matched by requestId.
        // remotePubkeyHex is the invite npub here; the accept carries the
        // accepter's real npub and replaces it.
        val updated = AppStateStore.friendRequests.value + FriendRequest(
            requestId = requestId,
            remotePubkeyHex = inviteHex.lowercase(),
            remoteNickname = "",
            remoteNoiseKeyHex = "",
            greeting = greeting.trim(),
            createdAtMs = payload.createdAtMs,
            direction = FriendRequestDirection.OUTGOING,
            status = FriendRequestStatus.PENDING
        )
        AppStateStore.setFriendRequests(updated)
        dataManager.saveFriendRequests(updated)
        return SendFriendRequestResult.SENT
    }

    /** Accept an incoming request: mutual favorite both ways, then tell the requester. */
    fun acceptFriendRequest(requestId: String) {
        val current = AppStateStore.friendRequests.value
        val match = current.firstOrNull {
            it.requestId == requestId &&
                it.direction == FriendRequestDirection.INCOMING &&
                it.status == FriendRequestStatus.PENDING
        } ?: return
        val myIdentity = try {
            NostrIdentityBridge.getCurrentNostrIdentity(getApplication())
        } catch (_: Exception) {
            null
        } ?: return
        val myNoiseKeyHex = try {
            mesh.getStaticNoisePublicKey()?.let { ContactIdentityResolver.noiseKeyHex(it) }
        } catch (_: Exception) {
            null
        } ?: return
        val noiseKeyBytes = ContactIdentityResolver.bytesFromHex(match.remoteNoiseKeyHex) ?: return
        // The two sides are now mutual favorites, so the ordinary Nostr DM
        // path (which requires mutual-favorite status) works from here on.
        FavoritesPersistenceService.shared.updateFavoriteStatus(noiseKeyBytes, match.remoteNickname, true)
        FavoritesPersistenceService.shared.updatePeerFavoritedUs(noiseKeyBytes, true)
        FavoritesPersistenceService.shared.updateNostrPublicKey(noiseKeyBytes, match.remotePubkeyHex.lowercase())
        // S5: the requester's signing key was PoP-verified when the
        // request was recorded; persist it for group roster entries.
        val remoteSigningKeyHex = match.remoteSigningKeyHex ?: ""
        if (remoteSigningKeyHex.isNotBlank()) {
            FavoritesPersistenceService.shared.updateSigningKey(noiseKeyBytes, remoteSigningKeyHex)
        }
        val acceptCreatedAtMs = System.currentTimeMillis()
        val (mySigningKeyHex, popSignatureHex) = ownIdentityProof(
            requestId, myIdentity.publicKeyHex, myNoiseKeyHex, acceptCreatedAtMs
        )
        val accept = FriendAcceptPayload(
            requestId = requestId,
            fromPubkeyHex = myIdentity.publicKeyHex.lowercase(),
            fromNickname = state.getNicknameValue().orEmpty(),
            fromNoiseKeyHex = myNoiseKeyHex.lowercase(),
            createdAtMs = acceptCreatedAtMs,
            fromSigningKeyHex = mySigningKeyHex,
            popSignatureHex = popSignatureHex
        )
        NostrTransport.getInstance(getApplication()).sendFriendAccept(
            match.remotePubkeyHex,
            FriendRequestProtocol.encodeAccept(accept)
        )
        // S5: challenge the requester to prove Noise-key possession.
        // The response lands in the DM handler, which verifies it
        // against the shared single-use registry.
        if (remoteSigningKeyHex.isNotBlank()) {
            issueIdentityPopChallenge(
                tuple = IdentityTuple(
                    requestId = requestId,
                    nostrPubkeyHex = match.remotePubkeyHex.lowercase(),
                    noiseKeyHex = match.remoteNoiseKeyHex.lowercase(),
                    signingKeyHex = remoteSigningKeyHex.lowercase()
                ),
                recipientPubkeyHex = match.remotePubkeyHex.lowercase()
            )
        }
        val updated = current.map {
            if (it.requestId == requestId) it.copy(status = FriendRequestStatus.ACCEPTED) else it
        }
        AppStateStore.setFriendRequests(updated)
        dataManager.saveFriendRequests(updated)
        // A system message creates the DM conversation row.
        val conversationID = ContactDirectory.canonicalConversationId(
            ContactIdentityResolver.contactConversationIdForNoiseKey(noiseKeyBytes)
        )
        val displayName = match.remoteNickname.takeIf { it.isNotBlank() } ?: "Unknown"
        val systemMessage = BitchatMessage(
            sender = "system",
            content = "You accepted $displayName. You can chat now.",
            timestamp = Date(),
            isRelay = false,
            isPrivate = true,
            senderPeerID = conversationID
        )
        viewModelScope.launch {
            withContext(Dispatchers.Main) {
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = systemMessage,
                    suppressUnread = true,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        }
    }

    /** Issue an X25519 identity PoP challenge (S5); see DM handler twin. */
    private fun issueIdentityPopChallenge(tuple: IdentityTuple, recipientPubkeyHex: String) {
        val (ephemeralPrivate, ephemeralPublic) =
            identityEncryptionService.generateEphemeralX25519KeyPair() ?: return
        val claimantNoiseKey = com.bitchat.android.services.ContactIdentityResolver
            .bytesFromHex(tuple.noiseKeyHex) ?: return
        val sharedSecret = identityEncryptionService
            .x25519SharedSecret(ephemeralPrivate, claimantNoiseKey) ?: return
        val nonceHex = IdentityProof.newChallengeNonceHex()
        val ephemeralPublicHex = ephemeralPublic.joinToString("") { "%02x".format(it) }
        if (!IdentityChallengeRegistry.verifier.register(
                tuple, nonceHex, ephemeralPublicHex, sharedSecret
            )
        ) {
            return
        }
        NostrTransport.getInstance(getApplication()).sendIdentityPop(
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
    }

    /** Decline is local only — WeChat sends no notification when a request is ignored. */
    fun declineFriendRequest(requestId: String) {
        val current = AppStateStore.friendRequests.value
        if (current.none { it.requestId == requestId && it.status == FriendRequestStatus.PENDING }) return
        val updated = current.map {
            if (it.requestId == requestId) it.copy(status = FriendRequestStatus.DECLINED) else it
        }
        AppStateStore.setFriendRequests(updated)
        dataManager.saveFriendRequests(updated)
    }

    /** Open the DM with an accepted friend request. */
    fun openFriendChat(request: FriendRequest) {
        val noiseKeyBytes = ContactIdentityResolver.bytesFromHex(request.remoteNoiseKeyHex) ?: return
        val conversationID = ContactDirectory.canonicalConversationId(
            ContactIdentityResolver.contactConversationIdForNoiseKey(noiseKeyBytes)
        )
        showPrivateChatSheet(conversationID)
    }

    fun setAvatarFromUri(uri: android.net.Uri): Boolean {
        val saved = dataManager.saveAvatarFromUri(uri)
        if (saved) {
            // A new photo bumps the profile version: re-announce over BLE
            // and push the new version to favorites over Nostr so they
            // fetch the updated profile in the background.
            mesh.sendBroadcastAnnounce()
            try {
                com.bitchat.android.services.ProfileSyncManager.getInstance(getApplication())
                    .announceOwnProfileChange()
            } catch (_: Exception) { }
            // Our tile photo changed in owned groups' icons.
            groupIconManager.scheduleAllOwnedIconChecks()
        }
        return saved
    }

    // Linkz DM message menu support: local delete and forward. Forward
    // reuses the exact private-send path sendMessage uses (same packets,
    // no protocol change); quote, recall, and reactions stay out because
    // they need wire support the mesh does not have.
    fun deleteMessageLocally(messageID: String) {
        messageManager.removeMessageById(messageID)
    }

    fun forwardMessage(
        targetPeerID: String,
        content: String,
        onAccepted: (Boolean) -> Unit = {}
    ) {
        if (content.isEmpty()) {
            onAccepted(false)
            return
        }
        val recipientNickname = nicknameForPeer(targetPeerID)
        viewModelScope.launch {
            val accepted = privateChatManager.sendPrivateMessageDurably(
                content,
                targetPeerID,
                recipientNickname,
                state.getNicknameValue(),
                mesh.myPeerID
            ) { messageContent, peerID, recipientNicknameParam, messageId ->
                val router = com.bitchat.android.services.MessageRouter.getInstance(
                    getApplication(),
                    mesh
                )
                val route = router.sendPrivate(
                    messageContent,
                    peerID,
                    recipientNicknameParam,
                    messageId
                )
                if (route == com.bitchat.android.services.MessageRouter.RouteResult.NOSTR) {
                    messageManager.updateMessageDeliveryStatus(
                        messageId,
                        com.bitchat.android.model.DeliveryStatus.Sent
                    )
                }
            }
            onAccepted(accepted)
        }
    }

    // Thin wrappers so the Linkz Contacts tab can block and unblock peers
    // through the existing PrivateChatManager; no protocol change.
    fun blockPeer(peerID: String): Boolean {
        val blocked = privateChatManager.blockPeer(peerID, meshServiceFacade)
        // Moments: block triggers instant key rotation (decided).
        if (blocked) {
            com.bitchat.android.services.MomentsManager
                .getInstance(getApplication()).rotateNow("block")
        }
        return blocked
    }

    fun unblockPeer(peerID: String): Boolean {
        return privateChatManager.unblockPeer(peerID, meshServiceFacade)
    }

    fun isPeerBlocked(peerID: String): Boolean {
        return privateChatManager.isPeerBlocked(peerID)
    }
    
    private fun refreshPeerFavoritedUs() {
        try {
            val fingerprints = com.bitchat.android.favorites.FavoritesPersistenceService.shared
                .getAllRelationships()
                .filter { it.theyFavoritedUs }
                .mapNotNull { relationship ->
                    runCatching {
                        ContactIdentityResolver.fingerprintHex(relationship.peerNoisePublicKey)
                    }.getOrNull()
                }
                .toSet()
            state.setPeerFavoritedUs(fingerprints)
        } catch (_: Exception) { }
    }

    private fun logCurrentFavoriteState() {        Log.i("ChatViewModel", "=== CURRENT FAVORITE STATE ===")
        Log.i("ChatViewModel", "StateFlow favorite peers: ${favoritePeers.value}")
        Log.i("ChatViewModel", "DataManager favorite peers: ${dataManager.favoritePeers}")
        Log.i("ChatViewModel", "Peer fingerprints: ${privateChatManager.getAllPeerFingerprints()}")
        Log.i("ChatViewModel", "==============================")
    }

    private fun isConnectedOnMesh(peerID: String): Boolean {
        return try {
            mesh.getPeerInfo(peerID)?.isConnected == true
        } catch (_: Exception) {
            false
        }
    }

    private fun hasEstablishedSessionOnMesh(peerID: String): Boolean {
        return try {
            mesh.getPeerInfo(peerID)?.isConnected == true &&
                mesh.hasEstablishedSession(peerID)
        } catch (_: Exception) {
            false
        }
    }

    private fun hasEstablishedSessionOnAnyLocalTransport(peerID: String): Boolean {
        return hasEstablishedSessionOnMesh(peerID)
    }

    private fun initiateNoiseHandshakeOnBestLocalTransport(peerID: String) {
        mesh.initiateNoiseHandshake(peerID)
    }

    private fun nicknameForPeer(peerID: String): String? {
        val contact = ContactDirectory.resolve(peerID)
        val meshPeerID = contact.meshPeerID ?: peerID
        return contact.displayName
            ?: state.peerNicknames.value[meshPeerID]
            ?: try { mesh.getPeerNicknames()[meshPeerID] } catch (_: Exception) { null }
    }

    private fun sessionStateForPeer(peerID: String): NoiseSession.NoiseSessionState {
        return try { mesh.getSessionState(peerID) } catch (_: Exception) { NoiseSession.NoiseSessionState.Uninitialized }
    }
    
    /**
     * Initialize session state monitoring for reactive UI updates
     */
    private fun initializeSessionStateMonitoring() {
        viewModelScope.launch {
            while (true) {
                delay(1000) // Check session states every second
                updateReactiveStates()
            }
        }
    }
    
    // Location notes subscription management moved to LocationNotesViewModelExtensions.kt
    
    /**
     * Update reactive states for all connected peers (session states, fingerprints, nicknames, RSSI)
     */
    private suspend fun updateReactiveStates() {
        val currentPeers = state.getConnectedPeersValue()
        
        // Update session states
        val prevStates = state.getPeerSessionStatesValue()
        val sessionStates = currentPeers.associateWith { peerID ->
            sessionStateForPeer(peerID).toString()
        }
        state.setPeerSessionStates(sessionStates)
        // Detect new established sessions and flush router outbox for them and their noiseHex aliases
        sessionStates.forEach { (peerID, newState) ->
            val old = prevStates[peerID]
            if (old != "established" && newState == "established") {
                com.bitchat.android.services.MessageRouter
                    .getInstance(getApplication(), mesh)
                    .onSessionEstablished(peerID)
            }
        }
        // Update fingerprint mappings from centralized manager
        val cacheGeneration = identityManager.cacheGeneration()
        val fingerprints = privateChatManager.getAllPeerFingerprints()
        state.setPeerFingerprints(fingerprints)
        withContext(Dispatchers.IO) {
            identityManager.cachePeerIdentities(fingerprints.map { (peerID, fingerprint) ->
                val info = try { mesh.getPeerInfo(peerID) } catch (_: Exception) { null }
                SecureIdentityStateManager.CachedPeerIdentity(
                    peerID, fingerprint, info?.noisePublicKey?.hexEncodedString(), info?.nickname
                )
            }, cacheGeneration)
        }

        state.setPeerNicknames(mesh.getPeerNicknames())

        state.setPeerRSSI(mesh.getPeerRSSI())

        // Update directness per peer (driven by PeerManager state)
        try {
            val directMap = state.getConnectedPeersValue().associateWith { pid ->
                mesh.getPeerInfo(pid)?.isDirectConnection == true
            }
            state.setPeerDirect(directMap)
        } catch (_: Exception) { }

        // Flush any pending QR verification once a Noise session is established
        currentPeers.forEach { peerID ->
            if (sessionStateForPeer(peerID) is NoiseSession.NoiseSessionState.Established) {
                verificationHandler.sendPendingVerificationIfNeeded(peerID)
            }
        }
    }

    // MARK: - QR Verification
    
    fun isPeerVerified(peerID: String, verifiedFingerprints: Set<String>): Boolean {
        if (peerID.startsWith("nostr_") || peerID.startsWith("nostr:")) return false
        val fingerprint = verificationHandler.getPeerFingerprintForDisplay(peerID)
        return fingerprint != null && verifiedFingerprints.contains(fingerprint)
    }

    fun isNoisePublicKeyVerified(noisePublicKey: ByteArray, verifiedFingerprints: Set<String>): Boolean {
        val fingerprint = verificationHandler.fingerprintFromNoiseBytes(noisePublicKey)
        return verifiedFingerprints.contains(fingerprint)
    }

    fun unverifyFingerprint(peerID: String) {
        verificationHandler.unverifyFingerprint(peerID)
    }

    fun beginQRVerification(qr: VerificationService.VerificationQR): Boolean {
        return verificationHandler.beginQRVerification(qr)
    }

    // MARK: - Debug and Troubleshooting
    
    fun getDebugStatus(): String {
        return mesh.getDebugStatus()
    }
    
    fun setCurrentPrivateChatPeer(peerID: String?) {
        notificationManager.setCurrentPrivateChatPeer(peerID)
    }
    
    fun setCurrentGeohash(geohash: String?) {
        notificationManager.setCurrentGeohash(geohash)
    }

    fun clearNotificationsForSender(peerID: String) {
        notificationManager.clearNotificationsForSender(peerID)
    }
    
    fun clearNotificationsForGeohash(geohash: String) {
        notificationManager.clearNotificationsForGeohash(geohash)
    }

    fun clearMeshMentionNotifications() {
        notificationManager.clearMeshMentionNotifications()
    }

    fun showVerificationSheet() {
        state.setShowVerificationSheet(true)
    }

    fun hideVerificationSheet() {
        state.setShowVerificationSheet(false)
    }

    fun showSecurityVerificationSheet() {
        state.setShowSecurityVerificationSheet(true)
    }

    fun hideSecurityVerificationSheet() {
        state.setShowSecurityVerificationSheet(false)
    }

    fun showMeshPeerList() {
        state.setShowMeshPeerList(true)
    }

    fun hideMeshPeerList() {
        state.setShowMeshPeerList(false)
    }

    fun showPrivateChatSheet(peerID: String) {
        val conversationID = ContactDirectory.canonicalConversationId(peerID)
        // Opportunistic profile fetch: when opening a chat with a peer we
        // have never cached, ask for their profile in the background.
        // A group has no single peer to fetch — fetch its members instead,
        // so their photos show beside their messages.
        if (com.bitchat.android.model.GroupChat.isValidGroupId(conversationID)) {
            maybeFetchGroupMemberProfiles(conversationID)
            groupIconManager.scheduleIconCheck(conversationID)
            // Pull recovery (S3): opening the group heals a missed
            // rotation when the last sync is stale or a newer key
            // version was seen — gated inside, never on every open.
            try { groupKeyManager.maybeHealOnOpen(conversationID) } catch (_: Exception) { }
        } else {
            maybeFetchPeerProfile(peerID)
        }
        state.setPrivateChatSheetPeer(conversationID)
    }

    fun hidePrivateChatSheet() {
        state.setPrivateChatSheetPeer(null)
    }

    fun getPeerFingerprintForDisplay(peerID: String): String? {
        return verificationHandler.getPeerFingerprintForDisplay(peerID)
    }

    fun getMyFingerprint(): String {
        return verificationHandler.getMyFingerprint()
    }

    fun resolvePeerDisplayNameForFingerprint(peerID: String): String {
        return verificationHandler.resolvePeerDisplayNameForFingerprint(peerID)
    }

    fun verifyFingerprintValue(fingerprint: String) {
        verificationHandler.verifyFingerprintValue(fingerprint)
    }

    fun unverifyFingerprintValue(fingerprint: String) {
        verificationHandler.unverifyFingerprintValue(fingerprint)
    }

    // MARK: - Command Autocomplete (delegated)
    
    fun updateCommandSuggestions(input: String) {
        commandProcessor.updateCommandSuggestions(input)
    }

    fun clearSuggestions() {
        commandProcessor.clearSuggestions()
    }

    fun selectCommandSuggestion(suggestion: CommandSuggestion): String {
        return commandProcessor.selectCommandSuggestion(suggestion)
    }
    
    // MARK: - Mention Autocomplete
    
    fun updateMentionSuggestions(input: String) {
        commandProcessor.updateMentionSuggestions(input, mesh, this)
    }
    
    fun selectMentionSuggestion(nickname: String, currentText: String): String {
        return commandProcessor.selectMentionSuggestion(nickname, currentText)
    }
    
    // MARK: - BluetoothMeshDelegate Implementation (delegated)
    
    override fun didReceiveMessage(message: BitchatMessage) {
        meshDelegateHandler.didReceiveMessage(message)
    }
    
    override fun didUpdatePeerList(peers: List<String>) {
        meshDelegateHandler.didUpdatePeerList(peers)
    }

    override fun didReceiveChannelLeave(channel: String, fromPeer: String) {
        meshDelegateHandler.didReceiveChannelLeave(channel, fromPeer)
    }
    
    override fun didReceiveDeliveryAck(messageID: String, recipientPeerID: String) {
        meshDelegateHandler.didReceiveDeliveryAck(messageID, recipientPeerID)
    }
    
    override fun didReceiveReadReceipt(messageID: String, recipientPeerID: String) {
        meshDelegateHandler.didReceiveReadReceipt(messageID, recipientPeerID)
    }

    override fun didReceiveVerifyChallenge(peerID: String, payload: ByteArray, timestampMs: Long) {
        verificationHandler.didReceiveVerifyChallenge(peerID, payload)
    }

    override fun didReceiveVerifyResponse(peerID: String, payload: ByteArray, timestampMs: Long) {
        verificationHandler.didReceiveVerifyResponse(peerID, payload)
    }

    override fun didResolvePrivateMediaPolicy(peerID: String) {
        mediaSendingManager.retryPendingPrivateMedia(peerID)
    }
    
    override fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String? {
        return meshDelegateHandler.decryptChannelMessage(encryptedContent, channel)
    }
    
    override fun getNickname(): String? {
        return meshDelegateHandler.getNickname()
    }
    
    override fun isFavorite(peerID: String): Boolean {
        return meshDelegateHandler.isFavorite(peerID)
    }
    
    // MARK: - Emergency Clear

    private var panicClearInProgress = false

    fun panicClearAllData() {
        if (panicClearInProgress) return
        panicClearInProgress = true
        viewModelScope.launch {
            try {
                performPanicClearAllData()
            } finally {
                panicClearInProgress = false
            }
        }
    }

    private suspend fun performPanicClearAllData() {
        Log.w(TAG, "🚨 PANIC MODE ACTIVATED - Clearing all sensitive data")
        try {
            com.bitchat.android.geohash.LocationChannelManager
                .getInstance(getApplication())
                .disableLocationServices()
        } catch (_: Exception) { }

        // A pending one-shot downgrade confirmation must not survive panic or
        // become actionable against the fresh post-wipe identity.
        mediaSendingManager.clearPendingPrivateMediaConsent()

        // Stop all message admission before wiping storage. The AppStateStore gate also rejects
        // any transport callback already in flight until the fresh identity is ready.
        clearAllMeshServiceData()
        val conversationsCleared =
            com.bitchat.android.services.AppStateStore
                .panicClearPrivateConversations()

        // Clear all UI managers
        com.bitchat.android.services.AppStateStore.clear()
        messageManager.clearAllMessages()
        channelManager.clearAllChannels()
        privateChatManager.clearAllPrivateChats()
        dataManager.clearAllData()
        conversationListPreferences.clearAll()
        
        // Every stage that wipes data at rest reports here. The success message is a
        // security assurance, so it requires all of them, not just the conversation database.
        var wipeComplete = true

        // Clear seen message store and MessageRouter outbox
        try {
            com.bitchat.android.services.SeenMessageStore.getInstance(getApplication()).clear()
        } catch (_: Exception) {
            wipeComplete = false
        }
        try {
            com.bitchat.android.services.MessageRouter.tryGetInstance()?.clearAll()
        } catch (_: Exception) {
            wipeComplete = false
        }

        // The spam filter keeps recent message text and sender keys for its repeat checks
        com.bitchat.android.spam.SpamFilter.shared.reset()
        
        // Clear all cryptographic data
        if (!clearAllCryptographicData()) wipeComplete = false
        
        // Clear all notifications
        notificationManager.clearAllNotifications(removeConversationShortcuts = true)

        // Clear all media files
        if (!com.bitchat.android.features.file.FileUtils.clearAllMedia(getApplication())) {
            wipeComplete = false
        }
        
        // Clear Nostr/geohash state, keys, connections, bookmarks, and reinitialize from scratch
        try {
            // Clear geohash bookmarks too (panic should remove everything)
            try {
                val store = com.bitchat.android.geohash.GeohashBookmarksStore.getInstance(getApplication())
                store.clearAll()
            } catch (_: Exception) {
                wipeComplete = false
            }

            try {
                val locationManager = com.bitchat.android.geohash.LocationChannelManager.getInstance(getApplication())
                locationManager.clearPersistedChannel()
            } catch (_: Exception) {
                wipeComplete = false
            }

            if (!geohashViewModel.panicReset()) wipeComplete = false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reset Nostr/geohash: ${e.message}")
            wipeComplete = false
        }

        // Reset nickname
        val newNickname = "anon${Random.nextInt(1000, 9999)}"
        state.setNickname(newNickname)
        dataManager.saveNickname(newNickname)

        if (!conversationsCleared) {
            // Privacy wins over availability: keep private-message admission and transports
            // stopped if SQLite could not prove that the conversation history was erased.
            Log.e(TAG, "🚨 PANIC MODE INCOMPLETE - conversation database wipe failed")
            // A wipe that does not commit must be as visible as the wipe itself: the
            // person who triggered it may be relying on the device being clean.
            messageManager.addSystemMessage(
                getApplication<Application>().getString(com.bitchat.android.R.string.system_panic_incomplete)
            )
            return
        }

        // Recreate mesh service with fresh identity
        com.bitchat.android.services.AppStateStore
            .resumePrivateConversationsAfterPanic()
        recreateMeshServiceAfterPanic()

        // In a duress scenario "did it work?" must not be a guess: the natural
        // response to uncertainty is to trigger the wipe again. Announce success
        // only when every stage confirmed its wipe.
        val outcome = if (wipeComplete) {
            com.bitchat.android.R.string.system_panic_completed
        } else {
            Log.e(TAG, "🚨 PANIC MODE INCOMPLETE - a wipe stage did not confirm")
            com.bitchat.android.R.string.system_panic_incomplete
        }
        messageManager.addSystemMessage(getApplication<Application>().getString(outcome))

        Log.w(TAG, "🚨 PANIC MODE COMPLETED - New identity: ${mesh.myPeerID}")
    }

    /**
     * Recreate the mesh service with a fresh identity after panic clear.
     * This ensures the new cryptographic keys are used for a new peer ID.
     */
    private fun recreateMeshServiceAfterPanic() {
        val oldPeerID = mesh.myPeerID

        // Clear the holder so getOrCreate() returns a fresh instance
        MeshServiceHolder.clear()

        // Create fresh mesh service with new identity (keys were regenerated in clearAllCryptographicData)
        val freshMeshService = MeshServiceHolder.getOrCreate(getApplication())
        val freshUnifiedMeshService = MeshServiceHolder.getUnifiedOrCreate(getApplication())

        // Replace our reference and set up the new service
        meshService = freshMeshService
        unifiedMeshService = freshUnifiedMeshService
        mesh.delegate = this

        // Restart mesh operations with new identity
        mesh.startServices()
        mesh.sendBroadcastAnnounce()

        Log.d(
            TAG,
            "✅ Mesh service recreated. Old peerID: $oldPeerID, New peerID: ${mesh.myPeerID}"
        )
    }
    
    /**
     * Clear all mesh service related data
     */
    private fun clearAllMeshServiceData() {
        try {
            // Request mesh service to clear all its internal data
            mesh.clearAllInternalData()
            
            Log.d(TAG, "✅ Cleared all mesh service data")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error clearing mesh service data: ${e.message}")
        }
    }
    
    /**
     * Clear all cryptographic data including persistent identity
     */
    /** Returns true only when every identity, key, and favorites store confirmed its wipe. */
    private fun clearAllCryptographicData(): Boolean {
        var cleared = true
        try {
            // Clear encryption service persistent identity (Ed25519 signing keys)
            if (!mesh.clearAllEncryptionData()) cleared = false
            
            // Clear secure identity state (if used)
            try {
                val identityManager = SecureIdentityStateManager(getApplication())
                if (!identityManager.clearIdentityData()) cleared = false
                // Also clear secure values used by FavoritesPersistenceService (favorites + peerID index)
                if (!identityManager.clearSecureValuesSynchronously("favorite_relationships", "favorite_peerid_index")) {
                    cleared = false
                }
                Log.d(TAG, "✅ Cleared secure identity state and secure favorites store")
            } catch (e: Exception) {
                Log.e(TAG, "❌ Failed to clear secure identity state: ${e.message}")
                cleared = false
            }

            // Clear FavoritesPersistenceService persistent relationships
            try {
                FavoritesPersistenceService.shared.clearAllFavorites()
                Log.d(TAG, "✅ Cleared FavoritesPersistenceService relationships")
            } catch (_: Exception) {
                cleared = false
            }
            
            Log.d(TAG, "✅ Cleared all cryptographic data")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error clearing cryptographic data: ${e.message}")
            cleared = false
        }
        return cleared
    }

    /**
     * Get participant count for a specific geohash (5-minute activity window)
     */
    fun geohashParticipantCount(geohash: String): Int {
        return geohashViewModel.geohashParticipantCount(geohash)
    }

    /**
     * Begin sampling multiple geohashes for participant activity
     */
    fun beginGeohashSampling(
        liveLocationGeohashes: Collection<String>,
        userSelectedGeohashes: Collection<String>,
    ) {
        geohashViewModel.beginGeohashSampling(
            liveLocationGeohashes = liveLocationGeohashes,
            userSelectedGeohashes = userSelectedGeohashes
        )
    }

    /**
     * End geohash sampling
     */
    fun endGeohashSampling() {
        geohashViewModel.endGeohashSampling()
    }

    /**
     * Check if a geohash person is teleported (iOS-compatible)
     */
    fun isPersonTeleported(pubkeyHex: String): Boolean {
        return geohashViewModel.isPersonTeleported(pubkeyHex)
    }

    /**
     * Start geohash DM with pubkey hex (iOS-compatible)
     */
    fun startGeohashDM(pubkeyHex: String) {
        geohashViewModel.startGeohashDM(pubkeyHex) { convKey ->
            showPrivateChatSheet(convKey)
        }
    }

    fun startGeohashDMByNickname(nickname: String) {
        geohashViewModel.startGeohashDMByNickname(nickname) { convKey ->
            showPrivateChatSheet(convKey)
        }
    }

    fun startGeohashDMByShortId(shortId: String) {
        geohashViewModel.startGeohashDMByShortId(shortId) { convKey ->
            showPrivateChatSheet(convKey)
        }
    }

    fun selectLocationChannel(channel: com.bitchat.android.geohash.ChannelID) {
        geohashViewModel.selectLocationChannel(channel)
    }

    /**
     * Block a user in geohash channels, preferring the sender's Nostr pubkey over the nickname
     */
    fun blockUserInGeohash(targetNickname: String, pubkeyHex: String? = null) {
        geohashViewModel.blockUserInGeohash(targetNickname, pubkeyHex)
    }

    // MARK: - Navigation Management
    
    fun showAppInfo() {
        state.setShowAppInfo(true)
    }
    
    fun hideAppInfo() {
        state.setShowAppInfo(false)
    }

    /**
     * Handle Android back navigation
     * Returns true if the back press was handled, false if it should be passed to the system
     */
    fun handleBackPressed(): Boolean {
        return when {
            // Close app info dialog
            state.getShowAppInfoValue() -> {
                hideAppInfo()
                true
            }
            // Close password dialog
            state.getShowPasswordPromptValue() -> {
                state.setShowPasswordPrompt(false)
                state.setPasswordPromptChannel(null)
                true
            }
            // Exit private chat
            state.getSelectedPrivateChatPeerValue() != null || state.getPrivateChatSheetPeerValue() != null -> {
                endPrivateChat()
                true
            }
            // Exit channel view
            state.getCurrentChannelValue() != null -> {
                switchToChannel(null)
                true
            }
            // No special navigation state - let system handle (usually exits app)
            else -> false
        }
    }

    // MARK: - Canonical peer identities

    /**
     * Return the stable identity used by every UI surface to color a mesh peer.
     */
    fun peerIdentityForMeshPeer(peerID: String): PeerIdentity = PeerIdentity.mesh(peerID)

    /**
     * Return the stable identity used by every UI surface to color a Nostr peer.
     */
    fun peerIdentityForNostrPubkey(pubkeyHex: String): PeerIdentity =
        geohashViewModel.peerIdentityForNostrPubkey(pubkeyHex)

}
