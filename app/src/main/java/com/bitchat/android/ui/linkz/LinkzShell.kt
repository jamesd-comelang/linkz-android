package com.bitchat.android.ui.linkz

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.bitchat.android.BuildConfig
import com.bitchat.android.geohash.ChannelID
import com.bitchat.android.ui.AboutSheet
import com.bitchat.android.ui.ChatScreen
import com.bitchat.android.nostr.FriendRequestDirection
import com.bitchat.android.nostr.FriendRequestStatus
import com.bitchat.android.ui.ChatViewModel
import com.bitchat.android.ui.PrivateChatContent
import com.bitchat.android.ui.LocationChannelsSheet
import com.bitchat.android.ui.MeshPeerListSheet
import com.bitchat.android.ui.PrivateChatSheet
import com.bitchat.android.ui.SecurityVerificationSheet
import com.bitchat.android.ui.VerificationSheet
import com.bitchat.android.ui.debug.DebugSettingsSheet

/**
 * The Linkz home shell: WeChat-style tabs over the unchanged Bitchat
 * engine.
 *
 * Navigation rule, kept deliberately small:
 * - The tab list is the home state. Opening anything that already has a
 *   Bitchat surface (a private chat sheet, a channel timeline, the mesh
 *   timeline) leaves the tab list and shows that surface.
 * - Closing that surface (sheet dismiss, channel switch back, back press)
 *   returns to the tab list, because the underlying ViewModel state that
 *   triggered the surface is cleared.
 * - Sheets that ChatScreen used to own (peer list, verification, about,
 *   debug) are rendered here too, so Discover and Me can open them
 *   without mounting the timeline.
 */

/**
 * The shell shows one full-screen page at a time. Home is the only
 * depth-0 page; every other page is depth 1, which is all the slide
 * transition needs: pushing a page slides in from the right, popping
 * back to home slides out to the right.
 */
private sealed interface LinkzPage {
    data object Home : LinkzPage
    data object Timeline : LinkzPage
    data class Dm(val peerID: String) : LinkzPage
    data object Profile : LinkzPage
    data object InviteCode : LinkzPage
    data object NewFriends : LinkzPage
    data object DebugLogs : LinkzPage
    data object Settings : LinkzPage
    data object NewGroup : LinkzPage
    data object Moments : LinkzPage
    data class GroupInfo(val groupId: String) : LinkzPage
}

@Composable
fun LinkzShell(viewModel: ChatViewModel) {
    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val currentChannel by viewModel.currentChannel.collectAsStateWithLifecycle()
    val selectedLocationChannel by viewModel.selectedLocationChannel.collectAsStateWithLifecycle()
    val privateChatSheetPeer by viewModel.privateChatSheetPeer.collectAsStateWithLifecycle()
    val groupInfoGroupId by viewModel.groupInfoGroupId.collectAsStateWithLifecycle()
    val selectedPrivateChatPeer by viewModel.selectedPrivateChatPeer.collectAsStateWithLifecycle()
    val showMeshPeerList by viewModel.showMeshPeerList.collectAsStateWithLifecycle()
    val showVerificationSheet by viewModel.showVerificationSheet.collectAsStateWithLifecycle()
    val showSecurityVerificationSheet by viewModel.showSecurityVerificationSheet.collectAsStateWithLifecycle()
    val showAppInfo by viewModel.showAppInfo.collectAsStateWithLifecycle()
    val nickname by viewModel.nickname.collectAsStateWithLifecycle()
    val isConnected by viewModel.isConnected.collectAsStateWithLifecycle()
    val connectedPeers by viewModel.connectedPeers.collectAsStateWithLifecycle()
    val peerNicknames by viewModel.peerNicknames.collectAsStateWithLifecycle()
    val favoritePeers by viewModel.favoritePeers.collectAsStateWithLifecycle()
    val peerFingerprints by viewModel.peerFingerprints.collectAsStateWithLifecycle()
    // Cached profile nicknames of peers (background profile sync).
    val peerProfileNicknames by viewModel.peerProfileNicknames.collectAsStateWithLifecycle()
    val joinedChannels by viewModel.joinedChannels.collectAsStateWithLifecycle()
    val unreadChannelMessages by viewModel.unreadChannelMessages.collectAsStateWithLifecycle()
    val remarksTick by viewModel.remarksTick.collectAsStateWithLifecycle()
    val profileTick by viewModel.profileTick.collectAsStateWithLifecycle()
    val privateChats by viewModel.privateChats.collectAsStateWithLifecycle()

    var selectedTabIndex by remember { mutableStateOf(0) }
    val selectedTab = LinkzTab.entries[selectedTabIndex]
    var showMeshTimeline by remember { mutableStateOf(false) }
    var showDebugSheet by remember { mutableStateOf(false) }
    var showLocationChannelsSheet by remember { mutableStateOf(false) }
    var showPanicDialog by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showProfile by remember { mutableStateOf(false) }
    var showInviteCode by remember { mutableStateOf(false) }
    var showNewFriends by remember { mutableStateOf(false) }
    var showDebugLogs by remember { mutableStateOf(false) }
    var showNewGroup by remember { mutableStateOf(false) }
    var showMoments by remember { mutableStateOf(false) }

    val inTimeline = currentChannel != null ||
        selectedLocationChannel is ChannelID.Location ||
        showMeshTimeline

    val totalUnread = conversations.sumOf { it.unreadCount } +
        unreadChannelMessages.values.sum()

    // One full-screen page at a time, like WeChat: opening a chat or a
    // pushed page slides in from the right, going back slides out to the
    // right. A DM opened from home is a page too — the bottom-sheet DM
    // only survives when it opens over a channel timeline.
    val page: LinkzPage = when {
        // Group Chat Info sits above the chat it was opened from, in
        // either host: back reveals the full-screen chat, or the
        // timeline with the chat sheet still open under it.
        groupInfoGroupId != null -> LinkzPage.GroupInfo(groupInfoGroupId!!)
        privateChatSheetPeer != null && !inTimeline ->
            LinkzPage.Dm(privateChatSheetPeer!!)
        inTimeline -> LinkzPage.Timeline
        showProfile -> LinkzPage.Profile
        showInviteCode -> LinkzPage.InviteCode
        showNewFriends -> LinkzPage.NewFriends
        showDebugLogs -> LinkzPage.DebugLogs
        showSettings -> LinkzPage.Settings
        showNewGroup -> LinkzPage.NewGroup
        showMoments -> LinkzPage.Moments
        else -> LinkzPage.Home
    }

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            val slide = tween<IntOffset>(300)
            if (targetState == LinkzPage.Home) {
                // Popping back: home slides in from the left, the page out to the right.
                slideInHorizontally(slide) { -it } togetherWith
                    slideOutHorizontally(slide) { it }
            } else {
                // Pushing: the page slides in from the right, home out to the left.
                slideInHorizontally(slide) { it } togetherWith
                    slideOutHorizontally(slide) { -it }
            }
        },
        modifier = Modifier.fillMaxSize(),
        label = "linkz-page"
    ) { currentPage ->
        when (currentPage) {
            LinkzPage.Timeline -> {
                // Back returns to the tab list instead of leaving the app.
                BackHandler {
                    when {
                        showMeshTimeline -> showMeshTimeline = false
                        currentChannel != null -> viewModel.switchToChannel(null)
                        selectedLocationChannel is ChannelID.Location ->
                            viewModel.selectLocationChannel(ChannelID.Mesh)
                    }
                }
                ChatScreen(viewModel = viewModel)
            }
            is LinkzPage.Dm -> {
                val dismissDm = {
                    viewModel.hidePrivateChatSheet()
                    viewModel.endPrivateChat()
                }
                BackHandler { dismissDm() }
                PrivateChatContent(
                    peerID = currentPage.peerID,
                    viewModel = viewModel,
                    onDismiss = dismissDm,
                    isFullScreen = true
                )
            }
            is LinkzPage.GroupInfo -> {
                BackHandler { viewModel.hideGroupChatInfo() }
                LinkzGroupChatInfoScreen(
                    groupId = currentPage.groupId,
                    viewModel = viewModel,
                    onBack = { viewModel.hideGroupChatInfo() }
                )
            }
            LinkzPage.Profile -> {
                BackHandler { showProfile = false }
                LinkzProfileScreen(
                    viewModel = viewModel,
                    nickname = nickname,
                    onBack = { showProfile = false },
                    // Opening a pushed page from Profile closes Profile too:
                    // the chain below is a when, so leaving showProfile
                    // true would keep rendering Profile instead of the new page.
                    onShowInviteCode = { showProfile = false; showInviteCode = true },
                    onShowDebugLogs = { showProfile = false; showDebugLogs = true }
                )
            }
            LinkzPage.InviteCode -> {
                BackHandler { showInviteCode = false }
                LinkzInviteCodeScreen(
                    viewModel = viewModel,
                    onBack = { showInviteCode = false }
                )
            }
            LinkzPage.NewFriends -> {
                BackHandler { showNewFriends = false }
                LinkzNewFriendsScreen(
                    viewModel = viewModel,
                    onBack = { showNewFriends = false }
                )
            }
            LinkzPage.DebugLogs -> {
                BackHandler { showDebugLogs = false }
                LinkzDebugLogScreen(
                    onBack = { showDebugLogs = false }
                )
            }
            LinkzPage.Settings -> {
                BackHandler { showSettings = false }
                LinkzSettingsScreen(
                    onBack = { showSettings = false },
                    onShowDebug = { showDebugSheet = true },
                    onShowAbout = { viewModel.showAppInfo() },
                    onShowPanicDialog = { showPanicDialog = true },
                    onShowBlocked = {
                        showSettings = false
                        selectedTabIndex = LinkzTab.entries.indexOf(LinkzTab.CONTACTS)
                    }
                )
            }
            LinkzPage.NewGroup -> {
                BackHandler { showNewGroup = false }
                // Same people list as the Chats tab, starred flags
                // included so the create screen can show Starred
                // Friends first.
                val groupPeople = rememberLinkzPeople(
                    viewModel = viewModel,
                    connectedPeers = connectedPeers,
                    peerNicknames = peerNicknames,
                    peerFingerprints = peerFingerprints,
                    conversations = conversations,
                    remarksTick = remarksTick,
                    peerProfileNicknames = peerProfileNicknames,
                    favoritePeers = favoritePeers
                )
                val groupPhotos by viewModel.peerPhotos.collectAsStateWithLifecycle()
                LinkzGroupCreateScreen(
                    contacts = groupPeople,
                    peerPhotos = groupPhotos,
                    onBack = { showNewGroup = false },
                    onDone = { noiseHexes, defaultName ->
                        val record = viewModel.createGroup(defaultName, noiseHexes)
                        if (record != null) {
                            showNewGroup = false
                            viewModel.showPrivateChatSheet(record.groupId)
                        }
                    }
                )
            }
            LinkzPage.Moments -> {
                BackHandler { showMoments = false }
                LinkzMomentsScreen(
                    ownNickname = nickname,
                    onBack = { showMoments = false }
                )
            }
            LinkzPage.Home -> {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = MaterialTheme.colorScheme.surface,
                bottomBar = {
                    LinkzBottomNav(
                        selected = selectedTab,
                        onSelect = { selectedTabIndex = LinkzTab.entries.indexOf(it) },
                        totalUnread = totalUnread
                    )
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    when (selectedTab) {
                        LinkzTab.CHATS -> LinkzChatsTab(
                            viewModel = viewModel,
                            conversations = conversations,
                            connectedPeers = connectedPeers,
                            peerNicknames = peerNicknames,
                            peerFingerprints = peerFingerprints,
                            favoritePeers = favoritePeers,
                            joinedChannels = joinedChannels,
                            isConnected = isConnected,
                            remarksTick = remarksTick,
                            privateChats = privateChats,
                            totalUnread = totalUnread,
                            onOpenMeshTimeline = { showMeshTimeline = true },
                            onShowInviteCode = { showInviteCode = true },
                            onShowNewFriends = { showNewFriends = true },
                            onShowNewGroup = { showNewGroup = true }
                        )
                        LinkzTab.CONTACTS -> LinkzContactsTab(
                            viewModel = viewModel,
                            connectedPeers = connectedPeers,
                            peerNicknames = peerNicknames,
                            favoritePeers = favoritePeers,
                            peerFingerprints = peerFingerprints,
                            conversations = conversations,
                            remarksTick = remarksTick,
                            onShowInviteCode = { showInviteCode = true },
                            onShowNewFriends = { showNewFriends = true }
                        )
                        LinkzTab.DISCOVER -> LinkzDiscoverTab(
                            viewModel = viewModel,
                            connectedPeersCount = connectedPeers.size,
                            joinedChannels = joinedChannels,
                            onOpenMeshTimeline = { showMeshTimeline = true },
                            onShowLocationChannels = { showLocationChannelsSheet = true },
                            onShowMoments = { showMoments = true }
                        )
                        LinkzTab.ME -> LinkzMeTab(
                            viewModel = viewModel,
                            nickname = nickname,
                            isConnected = isConnected,
                            nearbyCount = connectedPeers.size,
                            profileTick = profileTick,
                            onShowProfile = { showProfile = true },
                            onShowSettings = { showSettings = true },
                            onShowFavorites = {
                                selectedTabIndex = LinkzTab.entries.indexOf(LinkzTab.CONTACTS)
                            }
                        )
                    }
                }
            }
            }
        }
    }

    // Sheets, rendered in list mode so Discover and Me can open them
    // without mounting the timeline (ChatScreen renders them in
    // timeline mode, so they are not duplicated here).
    if (showMeshPeerList) {
        MeshPeerListSheet(
            isPresented = true,
            viewModel = viewModel,
            onDismiss = viewModel::hideMeshPeerList,
            onShowVerification = viewModel::showVerificationSheet
        )
    }
    if (showVerificationSheet) {
        VerificationSheet(
            isPresented = true,
            onDismiss = viewModel::hideVerificationSheet,
            viewModel = viewModel
        )
    }
    // Scanning an invite-code QR pre-fills the friend-request dialog.
    val pendingInviteNpub by viewModel.pendingInviteNpub.collectAsStateWithLifecycle()
    if (pendingInviteNpub != null) {
        LinkzSendInviteRequestDialog(
            viewModel = viewModel,
            prefilledNpub = pendingInviteNpub?.let {
                com.bitchat.android.services.ContactIdentityResolver.npubFromHex(it)
            },
            onDismiss = { viewModel.clearPendingInviteNpub() },
            onSent = { showNewFriends = true }
        )
    }
    if (showSecurityVerificationSheet) {
        SecurityVerificationSheet(
            isPresented = true,
            onDismiss = viewModel::hideSecurityVerificationSheet,
            viewModel = viewModel
        )
    }
    if (showAppInfo) {
        AboutSheet(
            isPresented = true,
            onDismiss = viewModel::hideAppInfo,
            onShowDebug = { showDebugSheet = true }
        )
    }
    if (showDebugSheet) {
        DebugSettingsSheet(
            isPresented = true,
            onDismiss = { showDebugSheet = false },
            meshService = viewModel.meshService
        )
    }
    if (showLocationChannelsSheet) {
        LocationChannelsSheet(
            isPresented = true,
            onDismiss = { showLocationChannelsSheet = false },
            onLocationNotesClick = { showLocationChannelsSheet = false },
            viewModel = viewModel
        )
    }
    // The DM is a full-screen page now (the Dm arm above) when opened
    // from home; the sheet survives only over a channel timeline, where
    // ChatScreen mounts it. So there is no sheet mount here any more.
    if (showPanicDialog) {
        AlertDialog(
            onDismissRequest = { showPanicDialog = false },
            title = { Text(text = "Clear all data?") },
            text = {
                Text(
                    text = "This erases all Linkz messages, contacts, and keys " +
                        "on this device. It cannot be undone."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPanicDialog = false
                        viewModel.panicClearAllData()
                    }
                ) {
                    Text(
                        text = "Clear all",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showPanicDialog = false }) {
                    Text(text = "Cancel")
                }
            }
        )
    }
}

@Composable
internal fun LinkzSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    TextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(text = "Search") },
        singleLine = true,
        shape = RoundedCornerShape(10.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        ),
        // WeChat's search field is ~36dp tall (was the 56dp TextField
        // default + 16dp padding = 72dp); the explicit height overrides
        // the TextField's internal 56dp minimum.
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .height(36.dp)
            .semantics { contentDescription = "Search chats" }
    )
}

/**
 * The shared people list: nearby peers plus past conversations, deduped,
 * blocked peers left out, starred flags from [favoritePeers]. Used by the
 * Chats tab (New Chat picker, Add by ID) and the group create screen.
 */
@Composable
private fun rememberLinkzPeople(
    viewModel: ChatViewModel,
    connectedPeers: List<String>,
    peerNicknames: Map<String, String>,
    peerFingerprints: Map<String, String>,
    conversations: List<com.bitchat.android.ui.ConversationSummary>,
    remarksTick: Int,
    peerProfileNicknames: Map<String, String>,
    favoritePeers: Set<String>
): List<LinkzContact> {
    return remember(
        connectedPeers, peerNicknames, peerFingerprints,
        conversations, remarksTick, peerProfileNicknames, favoritePeers
    ) {
        val fromPeers = connectedPeers
            .filter { !viewModel.isPeerBlocked(it) }
            .map { peerID ->
                val fingerprint = peerFingerprints[peerID]
                val remark = viewModel.getRemark(peerID)
                LinkzContact(
                    id = peerID,
                    displayName = remark ?: peerNicknames[peerID]
                        ?: peerProfileNicknames[peerID] ?: peerID.take(12),
                    isFavorite = fingerprint != null && favoritePeers.contains(fingerprint),
                    isConnected = true,
                    fingerprint = fingerprint,
                    remark = remark,
                    nickname = if (remark != null) {
                        peerNicknames[peerID] ?: peerProfileNicknames[peerID]
                    } else null
                )
            }
        val fromConversations = conversations.map { summary ->
            val peerID = summary.connectedPeerID ?: summary.conversationID
            val fingerprint = summary.connectedPeerID?.let { peerFingerprints[it] }
                ?: peerFingerprints[summary.conversationID]
            val remark = viewModel.getRemark(peerID)
            LinkzContact(
                id = summary.conversationID,
                displayName = remark ?: summary.displayName,
                isFavorite = fingerprint != null && favoritePeers.contains(fingerprint) ||
                    favoritePeers.contains(summary.conversationID),
                isConnected = summary.isConnected,
                isBlocked = viewModel.isPeerBlocked(peerID),
                fingerprint = fingerprint,
                peerID = peerID,
                conversationID = summary.conversationID,
                remark = remark,
                nickname = if (remark != null) summary.displayName else null
            )
        }
        dedupeLinkzContacts(fromPeers + fromConversations)
            .filter { !it.isBlocked }
    }
}

@Composable
private fun LinkzChatsTab(
    viewModel: ChatViewModel,
    conversations: List<com.bitchat.android.ui.ConversationSummary>,
    connectedPeers: List<String>,
    peerNicknames: Map<String, String>,
    peerFingerprints: Map<String, String>,
    favoritePeers: Set<String>,
    joinedChannels: Set<String>,
    isConnected: Boolean,
    remarksTick: Int,
    privateChats: Map<String, List<com.bitchat.android.model.BitchatMessage>>,
    totalUnread: Int,
    onOpenMeshTimeline: () -> Unit,
    onShowInviteCode: () -> Unit,
    onShowNewFriends: () -> Unit,
    onShowNewGroup: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var showAddMenu by remember { mutableStateOf(false) }
    var showJoinChannelDialog by remember { mutableStateOf(false) }
    var joinChannelName by remember { mutableStateOf("") }
    var showNewChatPicker by remember { mutableStateOf(false) }
    var showAddContactsSheet by remember { mutableStateOf(false) }
    var showAddByIdDialog by remember { mutableStateOf(false) }
    var addByIdInput by remember { mutableStateOf("") }
    var addByIdNote by remember { mutableStateOf<String?>(null) }
    var showAddByInviteDialog by remember { mutableStateOf(false) }
    // Cached profile photos of peers (background profile sync).
    val peerPhotos by viewModel.peerPhotos.collectAsStateWithLifecycle()
    // Cached profile nicknames of peers (background profile sync).
    val peerProfileNicknames by viewModel.peerProfileNicknames.collectAsStateWithLifecycle()
    // Group rosters, for the WeChat-style composite group icon on
    // group rows. Tiles are rebuilt only when a roster, a cached
    // photo/nickname, or our own nickname changes; building them is
    // pure map lookups over data already in memory.
    val groupRecords by viewModel.groupRecords.collectAsStateWithLifecycle()
    // Owner-rendered group icons; rows prefer these over local tiles.
    val groupIcons by viewModel.groupIcons.collectAsStateWithLifecycle()
    val ownNickname by viewModel.nickname.collectAsStateWithLifecycle()
    // Our own photo is a disk read; reload it only when our nickname
    // changes (profile edits bump both), not on every roster/photo
    // flow update below.
    val ownPhoto = remember(ownNickname) { viewModel.loadAvatarBitmap() }
    val groupIconTiles = remember(
        groupRecords, peerPhotos, peerProfileNicknames, ownNickname, ownPhoto
    ) {
        val ownNoise = viewModel.ownGroupNoiseKeyHex()
        groupRecords.mapValues { (_, record) ->
            buildGroupIconTiles(
                record = record,
                ownNoiseKeyHex = ownNoise,
                ownNickname = ownNickname,
                ownPhoto = ownPhoto,
                peerPhotos = peerPhotos,
                peerProfileNicknames = peerProfileNicknames
            )
        }
    }
    // Same people list as the Contacts tab: nearby peers plus past
    // conversations, deduped, blocked peers left out. Powers the New
    // Chat picker and Add by ID matching.
    val people = rememberLinkzPeople(
        viewModel = viewModel,
        connectedPeers = connectedPeers,
        peerNicknames = peerNicknames,
        peerFingerprints = peerFingerprints,
        conversations = conversations,
        remarksTick = remarksTick,
        peerProfileNicknames = peerProfileNicknames,
        favoritePeers = favoritePeers
    )
    // remarksTick is a recomposition trigger: when a remark changes,
    // this tab re-reads viewModel.getRemark for every row below.
    @Suppress("UNUSED_VARIABLE")
    val remarkVersion = remarksTick
    // WeChat search covers message text, not just names and previews:
    // a conversation matches when any of its messages contains the
    // query. identityAliases already holds every key form the
    // conversation is stored under, so alias mismatches cannot hide
    // a match. Remark names match too, since rows show the remark.
    val filtered = conversations.filter { summary ->
        if (query.isBlank()) return@filter true
        val shownName = viewModel.getRemark(
            summary.connectedPeerID ?: summary.conversationID
        ) ?: summary.displayName
        if (shownName.contains(query, ignoreCase = true)) return@filter true
        if (summary.latestMessagePreview.contains(query, ignoreCase = true)) {
            return@filter true
        }
        privateChats.entries
            .filter { (key, _) -> key.lowercase() in summary.identityAliases }
            .flatMap { it.value }
            .any { it.content.contains(query, ignoreCase = true) }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        // WeChat-style header: plain title, no mesh-status subtitle (mesh
        // status still shows on Discover and Me). Search lives behind the
        // top-bar icon instead of a permanent field in the list.
        LinkzTopBar(
            // WeChat shows the unread count in the Chats title.
            title = if (totalUnread > 0) "Linkz ($totalUnread)" else "Linkz",
            onSearchClick = {
                showSearch = !showSearch
                if (!showSearch) query = ""
            },
            onAddClick = { showAddMenu = true }
        )
        // WeChat's + menu: dark popup, icon rows, New Chat first, then
        // Add Contacts, then Scan. Join channel stays last: it has no
        // WeChat equivalent, but dropping it would lose a Linkz feature.
        // Money is deliberately left out: Linkz has no payments.
        DropdownMenu(
            expanded = showAddMenu,
            onDismissRequest = { showAddMenu = false },
            containerColor = Color(0xFF4C4C4C)
        ) {
            DropdownMenuItem(
                text = { Text(text = "New Chat", color = Color.White) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.ChatBubble,
                        contentDescription = null,
                        tint = Color.White
                    )
                },
                onClick = {
                    showAddMenu = false
                    showNewChatPicker = true
                }
            )
            HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
            DropdownMenuItem(
                text = { Text(text = "New Group", color = Color.White) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Group,
                        contentDescription = null,
                        tint = Color.White
                    )
                },
                onClick = {
                    showAddMenu = false
                    onShowNewGroup()
                }
            )
            HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
            DropdownMenuItem(
                text = { Text(text = "Add Contacts", color = Color.White) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.PersonAdd,
                        contentDescription = null,
                        tint = Color.White
                    )
                },
                onClick = {
                    showAddMenu = false
                    showAddContactsSheet = true
                }
            )
            HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
            DropdownMenuItem(
                text = { Text(text = "Scan", color = Color.White) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.QrCodeScanner,
                        contentDescription = null,
                        tint = Color.White
                    )
                },
                onClick = {
                    showAddMenu = false
                    viewModel.showVerificationSheet()
                }
            )
            HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
            DropdownMenuItem(
                text = { Text(text = "Join channel", color = Color.White) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Tag,
                        contentDescription = null,
                        tint = Color.White
                    )
                },
                onClick = {
                    showAddMenu = false
                    joinChannelName = ""
                    showJoinChannelDialog = true
                }
            )
        }
        if (!isConnected) {
            Text(
                text = "Mesh offline",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
        if (showJoinChannelDialog) {
            AlertDialog(
                onDismissRequest = { showJoinChannelDialog = false },
                title = { Text(text = "Join channel") },
                text = {
                    TextField(
                        value = joinChannelName,
                        onValueChange = { joinChannelName = it },
                        placeholder = { Text(text = "Channel name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val name = joinChannelName.trim()
                            showJoinChannelDialog = false
                            if (name.isNotBlank() && viewModel.joinChannel(name)) {
                                viewModel.switchToChannel(name)
                            }
                        }
                    ) {
                        Text(text = "Join")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showJoinChannelDialog = false }) {
                        Text(text = "Cancel")
                    }
                }
            )
        }
        if (showNewChatPicker) {
            AlertDialog(
                onDismissRequest = { showNewChatPicker = false },
                title = { Text(text = "New Chat") },
                text = {
                    if (people.isEmpty()) {
                        Text(
                            text = "No contacts yet. People nearby " +
                                "will appear here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 400.dp)
                        ) {
                            items(people, key = { it.id.lowercase() }) { contact ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            showNewChatPicker = false
                                            viewModel.showPrivateChatSheet(
                                                contact.conversationID ?: contact.id
                                            )
                                        }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    LinkzAvatar(
                                        name = contact.displayName,
                                        color = linkzAvatarColor(contact.id),
                                        size = 40.dp,
                                        photo = peerPhotos[contact.id]
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = contact.displayName,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { showNewChatPicker = false }) {
                        Text(text = "Cancel")
                    }
                }
            )
        }
        if (showAddContactsSheet) {
            AlertDialog(
                onDismissRequest = { showAddContactsSheet = false },
                title = { Text(text = "Add Contacts") },
                text = {
                    Column {
                        LinkzMenuRow(
                            title = "Scan QR",
                            onClick = {
                                showAddContactsSheet = false
                                viewModel.showVerificationSheet()
                            }
                        )
                        LinkzMenuRow(
                            title = "Nearby people",
                            onClick = {
                                showAddContactsSheet = false
                                viewModel.showMeshPeerList()
                            }
                        )
                        LinkzMenuRow(
                            title = "Add by ID",
                            onClick = {
                                showAddContactsSheet = false
                                addByIdInput = ""
                                addByIdNote = null
                                showAddByIdDialog = true
                            }
                        )
                        LinkzMenuRow(
                            title = "Share Friend Code",
                            onClick = {
                                showAddContactsSheet = false
                                onShowInviteCode()
                            }
                        )
                        LinkzMenuRow(
                            title = "Add by Friend Code",
                            onClick = {
                                showAddContactsSheet = false
                                showAddByInviteDialog = true
                            }
                        )
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { showAddContactsSheet = false }) {
                        Text(text = "Cancel")
                    }
                }
            )
        }
        if (showAddByIdDialog) {
            AlertDialog(
                onDismissRequest = { showAddByIdDialog = false },
                title = { Text(text = "Add by ID") },
                text = {
                    Column {
                        Text(
                            text = "Paste a peer's Linkz ID or fingerprint.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextField(
                            value = addByIdInput,
                            onValueChange = { addByIdInput = it },
                            placeholder = { Text(text = "Linkz ID or fingerprint") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (addByIdNote != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = addByIdNote!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val input = addByIdInput.trim()
                            val match = people.firstOrNull { contact ->
                                contact.fingerprint?.equals(input, ignoreCase = true) == true ||
                                    contact.id.equals(input, ignoreCase = true) ||
                                    contact.peerID.equals(input, ignoreCase = true)
                            }
                            if (match != null) {
                                showAddByIdDialog = false
                                viewModel.showPrivateChatSheet(
                                    match.conversationID ?: match.id
                                )
                            } else {
                                addByIdNote = "No nearby peer matches that ID. " +
                                    "Add by ID only finds people nearby over Bluetooth. " +
                                    "To add someone over the internet, use an invite code instead."
                            }
                        }
                    ) {
                        Text(text = "Find")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showAddByIdDialog = false }) {
                        Text(text = "Cancel")
                    }
                }
            )
        }
        if (showAddByInviteDialog) {
            LinkzSendInviteRequestDialog(
                viewModel = viewModel,
                prefilledNpub = null,
                onDismiss = { showAddByInviteDialog = false },
                onSent = { onShowNewFriends() }
            )
        }
        if (showSearch) {
            LinkzSearchField(query = query, onQueryChange = { query = it })
        }
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                LinkzChatRow(
                    name = "#mesh",
                    preview = "Public mesh timeline",
                    timeLabel = "",
                    unreadCount = 0,
                    avatarColor = linkzAvatarColor("#mesh"),
                    onClick = onOpenMeshTimeline
                )
            }
            items(joinedChannels.sorted(), key = { "channel:$it" }) { channel ->
                LinkzChatRow(
                    name = "#$channel",
                    preview = "Channel",
                    timeLabel = "",
                    unreadCount = 0,
                    avatarColor = linkzAvatarColor(channel),
                    onClick = { viewModel.switchToChannel(channel) }
                )
            }
            items(filtered, key = { it.conversationID }) { summary ->
                LinkzSwipeableChatRow(
                    summary = summary,
                    viewModel = viewModel,
                    photo = peerPhotos[summary.conversationID],
                    groupTiles = groupIconTiles[summary.conversationID],
                    groupIcon = groupIcons[summary.conversationID]
                )
            }
            if (filtered.isEmpty() && joinedChannels.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = 16.dp,
                            vertical = 24.dp
                        )
                    ) {
                        Text(
                            text = "No chats yet",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "People you chat with on the mesh will appear here. " +
                                "Open the mesh timeline to find nearby people.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * A private-chat row with WeChat-style swipe actions. Swiping left
 * reveals buttons; it never deletes on its own. Pin, mute, mark
 * read/unread, and delete all call existing ViewModel actions, so
 * no engine change was needed. Channel and #mesh rows stay plain.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinkzSwipeableChatRow(
    summary: com.bitchat.android.ui.ConversationSummary,
    viewModel: ChatViewModel,
    // Cached profile photo of this peer (from background profile sync),
    // passed down from the Chats tab, which collects the photos flow.
    photo: androidx.compose.ui.graphics.ImageBitmap? = null,
    // Group chats only: member tiles for the composite group icon,
    // built by the Chats tab from the roster. Null for DMs.
    groupTiles: List<GroupIconTile>? = null,
    // Owner-rendered group icon when received; beats local tiles.
    groupIcon: androidx.compose.ui.graphics.ImageBitmap? = null
) {
    val scope = rememberCoroutineScope()
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { false }
    )
    val preview = summary.draft
        ?.takeIf { it.isNotBlank() }
        ?.let { "Draft: $it" }
        ?: summary.latestMessagePreview
    val shownName = viewModel.getRemark(
        summary.connectedPeerID ?: summary.conversationID
    ) ?: summary.displayName
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        scope.launch {
                            viewModel.setConversationRead(
                                summary.conversationID,
                                summary.unreadCount == 0
                            )
                            dismissState.reset()
                        }
                    }
                ) {
                    Text(text = if (summary.unreadCount > 0) "Read" else "Unread")
                }
                TextButton(
                    onClick = {
                        viewModel.toggleConversationPinned(summary.conversationID)
                        scope.launch { dismissState.reset() }
                    }
                ) {
                    Text(text = if (summary.isPinned) "Unpin" else "Pin")
                }
                TextButton(
                    onClick = {
                        viewModel.toggleConversationMuted(summary.conversationID)
                        scope.launch { dismissState.reset() }
                    }
                ) {
                    Text(text = if (summary.isMuted) "Unmute" else "Mute")
                }
                TextButton(
                    onClick = {
                        scope.launch {
                            viewModel.deletePrivateConversation(summary.conversationID)
                            dismissState.reset()
                        }
                    }
                ) {
                    Text(
                        text = "Delete",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    ) {
        LinkzChatRow(
            name = shownName,
            preview = preview,
            timeLabel = formatChatTime(summary.latestMessageAt),
            unreadCount = summary.unreadCount,
            avatarColor = linkzAvatarColor(summary.conversationID),
            isMuted = summary.isMuted,
            photo = photo,
            groupTiles = groupTiles,
            groupIcon = groupIcon,
            onClick = { viewModel.showPrivateChatSheet(summary.conversationID) }
        )
    }
}

@Composable
private fun LinkzContactsTab(
    viewModel: ChatViewModel,
    connectedPeers: List<String>,
    peerNicknames: Map<String, String>,
    favoritePeers: Set<String>,
    peerFingerprints: Map<String, String>,
    conversations: List<com.bitchat.android.ui.ConversationSummary>,
    remarksTick: Int,
    onShowInviteCode: () -> Unit,
    onShowNewFriends: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var showAddMenu by remember { mutableStateOf(false) }
    var selectedContactId by remember { mutableStateOf<String?>(null) }
    var showAddByIdDialog by remember { mutableStateOf(false) }
    var addByIdInput by remember { mutableStateOf("") }
    var addByIdNote by remember { mutableStateOf<String?>(null) }
    var showAddByInviteDialog by remember { mutableStateOf(false) }
    val friendRequests by viewModel.friendRequests.collectAsStateWithLifecycle()
    // Cached profile photos of peers (background profile sync).
    val peerPhotos by viewModel.peerPhotos.collectAsStateWithLifecycle()
    // Save to Contacts: saved groups land here, WeChat-style
    // (Contacts -> Group Chats), so a group stays findable after it
    // leaves the Chats list.
    val groupRecords by viewModel.groupRecords.collectAsStateWithLifecycle()
    val savedGroupIds by viewModel.savedGroupIds.collectAsStateWithLifecycle()
    val groupRemarks by viewModel.groupRemarks.collectAsStateWithLifecycle()
    val groupIcons by viewModel.groupIcons.collectAsStateWithLifecycle()
    val ownNickname by viewModel.nickname.collectAsStateWithLifecycle()
    val ownPhoto = remember(ownNickname) { viewModel.loadAvatarBitmap() }
    val savedGroups = remember(
        groupRecords, savedGroupIds, groupRemarks, query
    ) {
        groupRecords.values
            .filter { it.groupId.lowercase() in savedGroupIds }
            .map { record ->
                record to (groupRemarks[record.groupId.lowercase()]
                    ?.takeIf { it.isNotBlank() } ?: record.groupName)
            }
            .filter { (_, name) ->
                query.isBlank() || name.contains(query, ignoreCase = true)
            }
            .sortedBy { (_, name) -> name.lowercase() }
    }
    val pendingRequestCount = friendRequests.count {
        it.direction == FriendRequestDirection.INCOMING &&
            it.status == FriendRequestStatus.PENDING && !it.isExpired()
    }
    // Block state is not a StateFlow, so bump this after a block/unblock
    // to recompute the list below.
    var blockTick by remember { mutableStateOf(0) }
    val verifiedFingerprints by viewModel.verifiedFingerprints.collectAsStateWithLifecycle()
    // Cached profile nicknames of peers (background profile sync).
    val peerProfileNicknames by viewModel.peerProfileNicknames.collectAsStateWithLifecycle()
    val baseContacts = remember(
        connectedPeers, peerNicknames, favoritePeers, peerFingerprints,
        conversations, verifiedFingerprints, blockTick, remarksTick,
        peerProfileNicknames
    ) {
        val fromPeers = connectedPeers.map { peerID ->
            val fingerprint = peerFingerprints[peerID]
            val nickname = peerNicknames[peerID]
                ?: peerProfileNicknames[peerID] ?: peerID.take(12)
            val remark = viewModel.getRemark(peerID)
            LinkzContact(
                id = peerID,
                displayName = remark ?: nickname,
                isFavorite = fingerprint != null && favoritePeers.contains(fingerprint),
                isConnected = true,
                fingerprint = fingerprint,
                isVerified = fingerprint != null && verifiedFingerprints.contains(fingerprint),
                isBlocked = viewModel.isPeerBlocked(peerID),
                remark = remark,
                nickname = if (remark != null) nickname else null
            )
        }
        val fromConversations = conversations.map { summary ->
            val peerID = summary.connectedPeerID ?: summary.conversationID
            val fingerprint = summary.connectedPeerID?.let { peerFingerprints[it] }
                ?: peerFingerprints[summary.conversationID]
            val remark = viewModel.getRemark(peerID)
            LinkzContact(
                id = summary.conversationID,
                displayName = remark ?: summary.displayName,
                isFavorite = fingerprint != null && favoritePeers.contains(fingerprint) ||
                    favoritePeers.contains(summary.conversationID),
                isConnected = summary.isConnected,
                fingerprint = fingerprint,
                isVerified = fingerprint != null && verifiedFingerprints.contains(fingerprint),
                isBlocked = viewModel.isPeerBlocked(peerID),
                isMuted = summary.isMuted,
                peerID = peerID,
                conversationID = summary.conversationID,
                remark = remark,
                nickname = if (remark != null) summary.displayName else null
            )
        }
        dedupeLinkzContacts(fromPeers + fromConversations)
    }
    val contacts = baseContacts.filter {
        query.isBlank() || it.displayName.contains(query, ignoreCase = true)
    }
    val favorites = contacts.filter { it.isFavorite && !it.isBlocked }
    val others = contacts.filter { !it.isFavorite && !it.isBlocked }
    val blocked = contacts.filter { it.isBlocked }
    Column(modifier = Modifier.fillMaxSize()) {
        LinkzTopBar(
            title = "Contacts",
            subtitle = "${contacts.size} contacts",
            onSearchClick = {
                showSearch = !showSearch
                if (!showSearch) query = ""
            },
            onAddClick = { showAddMenu = true }
        )
        DropdownMenu(
            expanded = showAddMenu,
            onDismissRequest = { showAddMenu = false }
        ) {
            DropdownMenuItem(
                text = { Text(text = "Scan QR") },
                onClick = {
                    showAddMenu = false
                    viewModel.showVerificationSheet()
                }
            )
            DropdownMenuItem(
                text = { Text(text = "Nearby people") },
                onClick = {
                    showAddMenu = false
                    viewModel.showMeshPeerList()
                }
            )
            DropdownMenuItem(
                text = { Text(text = "Add by ID") },
                onClick = {
                    showAddMenu = false
                    addByIdInput = ""
                    addByIdNote = null
                    showAddByIdDialog = true
                }
            )
            DropdownMenuItem(
                text = { Text(text = "Share Friend Code") },
                onClick = {
                    showAddMenu = false
                    onShowInviteCode()
                }
            )
            DropdownMenuItem(
                text = { Text(text = "Add by Friend Code") },
                onClick = {
                    showAddMenu = false
                    showAddByInviteDialog = true
                }
            )
        }
        if (showAddByIdDialog) {
            AlertDialog(
                onDismissRequest = { showAddByIdDialog = false },
                title = { Text(text = "Add by ID") },
                text = {
                    Column {
                        Text(
                            text = "Paste a peer's Linkz ID or fingerprint. " +
                                "IDs only match people in range.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextField(
                            value = addByIdInput,
                            onValueChange = { addByIdInput = it },
                            placeholder = { Text(text = "Linkz ID or fingerprint") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (addByIdNote != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = addByIdNote!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val input = addByIdInput.trim()
                            val match = baseContacts.firstOrNull { contact ->
                                contact.fingerprint?.equals(input, ignoreCase = true) == true ||
                                    contact.id.equals(input, ignoreCase = true) ||
                                    contact.peerID.equals(input, ignoreCase = true)
                            }
                            if (match != null) {
                                showAddByIdDialog = false
                                selectedContactId = match.id
                            } else {
                                addByIdNote = "No nearby peer matches that ID. " +
                                    "Add by ID only finds people nearby over Bluetooth. " +
                                    "To add someone over the internet, use an invite code instead."
                            }
                        }
                    ) {
                        Text(text = "Find")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showAddByIdDialog = false }) {
                        Text(text = "Cancel")
                    }
                }
            )
        }
        if (showAddByInviteDialog) {
            LinkzSendInviteRequestDialog(
                viewModel = viewModel,
                prefilledNpub = null,
                onDismiss = { showAddByInviteDialog = false },
                onSent = { onShowNewFriends() }
            )
        }
        if (showSearch) {
            LinkzSearchField(query = query, onQueryChange = { query = it })
        }
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                LinkzChatRow(
                    name = "New Friends",
                    preview = if (pendingRequestCount > 0) "$pendingRequestCount waiting" else "",
                    timeLabel = "",
                    unreadCount = pendingRequestCount,
                    avatarColor = linkzAvatarColor("new-friends"),
                    onClick = onShowNewFriends
                )
            }
            if (savedGroups.isNotEmpty()) {
                item { LinkzSectionHeader(text = "Group Chats") }
                items(savedGroups, key = { it.first.groupId.lowercase() }) { (record, name) ->
                    LinkzChatRow(
                        name = name,
                        preview = "${record.activeMembers().size} members",
                        timeLabel = "",
                        unreadCount = 0,
                        avatarColor = linkzAvatarColor(record.groupId),
                        groupTiles = buildGroupIconTiles(
                            record = record,
                            ownNoiseKeyHex = viewModel.ownGroupNoiseKeyHex(),
                            ownNickname = ownNickname,
                            ownPhoto = ownPhoto,
                            peerPhotos = peerPhotos,
                            peerProfileNicknames = peerProfileNicknames
                        ),
                        groupIcon = groupIcons[record.groupId],
                        onClick = { viewModel.showPrivateChatSheet(record.groupId) }
                    )
                }
            }
            if (favorites.isNotEmpty()) {
                item { LinkzSectionHeader(text = "Favorites") }
                items(favorites, key = { it.id.lowercase() }) { contact ->
                    LinkzContactRow(
                        contact,
                        onClick = { selectedContactId = contact.id },
                        photo = peerPhotos[contact.id]
                    )
                }
            }
            if (others.isNotEmpty()) {
                item { LinkzSectionHeader(text = "Contacts") }
                items(others, key = { it.id.lowercase() }) { contact ->
                    LinkzContactRow(
                        contact,
                        onClick = { selectedContactId = contact.id },
                        photo = peerPhotos[contact.id]
                    )
                }
            }
            if (blocked.isNotEmpty()) {
                item { LinkzSectionHeader(text = "Blocked") }
                items(blocked, key = { it.id.lowercase() }) { contact ->
                    LinkzContactRow(
                        contact,
                        onClick = { selectedContactId = contact.id },
                        photo = peerPhotos[contact.id]
                    )
                }
            }
            if (contacts.isEmpty()) {
                item {
                    Text(
                        text = "No contacts yet. People you chat with and " +
                            "nearby peers will appear here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
    // Re-derive the sheet's contact from the list so toggles (favorite,
    // mute, block) update the sheet instead of showing stale state.
    val selectedContact = selectedContactId?.let { id ->
        baseContacts.firstOrNull { it.id == id }
    }
    if (selectedContact != null) {
        LinkzContactSheet(
            contact = selectedContact,
            onDismiss = { selectedContactId = null },
            onSendMessage = {
                selectedContactId = null
                viewModel.showPrivateChatSheet(
                    selectedContact.conversationID ?: selectedContact.id
                )
            },
            onVerify = {
                selectedContactId = null
                viewModel.showVerificationSheet()
            },
            onToggleFavorite = { viewModel.toggleFavorite(selectedContact.peerID) },
            onToggleMute = selectedContact.conversationID?.let { conversationID ->
                { viewModel.toggleConversationMuted(conversationID) }
            },
            onToggleBlock = {
                if (selectedContact.isBlocked) {
                    viewModel.unblockPeer(selectedContact.peerID)
                } else {
                    viewModel.blockPeer(selectedContact.peerID)
                }
                blockTick++
            },
            remark = selectedContact.remark,
            onSetRemark = { viewModel.setRemark(selectedContact.peerID, it) }
        )
    }
}

@Composable
private fun LinkzContactRow(
    contact: LinkzContact,
    onClick: () -> Unit,
    // Cached profile photo of this peer (from background profile sync).
    photo: androidx.compose.ui.graphics.ImageBitmap? = null
) {
    val preview = when {
        contact.isBlocked -> "Blocked"
        contact.isFavorite -> "★ Favorite"
        contact.isConnected -> "Nearby"
        else -> "Past chat"
    }
    LinkzChatRow(
        name = contact.displayName,
        preview = preview,
        timeLabel = "",
        unreadCount = 0,
        avatarColor = linkzAvatarColor(contact.id),
        isMuted = contact.isMuted,
        photo = photo,
        onClick = onClick
    )
}

@Composable
private fun LinkzDiscoverTab(
    viewModel: ChatViewModel,
    connectedPeersCount: Int,
    joinedChannels: Set<String>,
    onOpenMeshTimeline: () -> Unit,
    onShowLocationChannels: () -> Unit,
    onShowMoments: () -> Unit = {}
) {
    val momentsUnread by com.bitchat.android.services.MomentsManager
        .getInstance(androidx.compose.ui.platform.LocalContext.current)
        .hasUnread.collectAsStateWithLifecycle()
    Column(modifier = Modifier.fillMaxSize()) {
        LinkzTopBar(title = "Discover")
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(modifier = Modifier.height(8.dp))
                LinkzMenuRow(
                    title = if (momentsUnread) "Moments  ●" else "Moments",
                    subtitle = "Friends' moments （朋友圈）",
                    onClick = onShowMoments
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinkzSectionHeader(text = "Nearby")
                LinkzMenuRow(
                    title = "Nearby people",
                    subtitle = "$connectedPeersCount nearby",
                    onClick = { viewModel.showMeshPeerList() }
                )
                LinkzMenuRow(
                    title = "Location channels",
                    subtitle = "Channels for places around you",
                    onClick = onShowLocationChannels
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinkzSectionHeader(text = "Channels")
                if (joinedChannels.isEmpty()) {
                    LinkzMenuRow(
                        title = "Channels",
                        subtitle = "Join a channel from the mesh timeline",
                        onClick = onOpenMeshTimeline
                    )
                } else {
                    for (channel in joinedChannels.sorted()) {
                        LinkzMenuRow(
                            title = "#$channel",
                            onClick = { viewModel.switchToChannel(channel) }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                LinkzSectionHeader(text = "Scan")
                LinkzMenuRow(
                    title = "Scan QR code",
                    subtitle = "Verify a contact by QR code",
                    onClick = { viewModel.showVerificationSheet() }
                )
            }
        }
    }
}

@Composable
/**
 * Me tab, copied from WeChat's Me page: no top bar, the profile
 * header first (photo, name, Linkz ID, QR button, chevron into the
 * Profile page), then icon rows, then the Mesh status. The header
 * tap opens the Profile page, where the photo and nickname are
 * edited; the + Status pill edits the same What's Up line the
 * Profile page shows. Left out, because Linkz has no equivalent:
 * Pay and Services, My Posts (needs Moments), Stores and Cards,
 * Sticker Gallery. Icons are Material icons, not WeChat artwork.
 */
private fun LinkzMeTab(
    viewModel: ChatViewModel,
    nickname: String,
    isConnected: Boolean,
    nearbyCount: Int,
    profileTick: Int,
    onShowProfile: () -> Unit,
    onShowSettings: () -> Unit,
    onShowFavorites: () -> Unit
) {
    val displayName = nickname.ifBlank { "Set a nickname" }
    val fingerprint = try {
        viewModel.getMyFingerprint()
    } catch (_: Exception) {
        ""
    }
    // profileTick is a recomposition trigger: when a profile field
    // changes, this tab re-reads the status line below.
    @Suppress("UNUSED_VARIABLE")
    val profileVersion = profileTick
    val status = viewModel.getProfileStatus()
    // The photo is local only, like the onboarding photo: it is shown
    // here and changed from the Profile page, not what peers see.
    val ownAvatar = viewModel.loadAvatarBitmap()
    var showStatusSheet by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            onClick = onShowProfile
        ) {
            androidx.compose.foundation.layout.Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                if (ownAvatar != null) {
                    Image(
                        bitmap = ownAvatar,
                        contentDescription = "Your photo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(6.dp))
                    )
                } else {
                    LinkzAvatar(
                        name = displayName,
                        color = linkzAvatarColor(displayName),
                        size = 64.dp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (fingerprint.isNotBlank()) {
                        Text(
                            text = "Linkz ID: ${shortFingerprint(fingerprint)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { showStatusSheet = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text(
                            text = if (status.isBlank()) "+ Status" else status,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        LinkzIconMenuRow(
            icon = Icons.Filled.Star,
            iconTint = Color(0xFFFA9D3B),
            title = "Favorites",
            onClick = onShowFavorites,
            showDivider = true
        )
        LinkzIconMenuRow(
            icon = Icons.Filled.Settings,
            iconTint = Color(0xFF576B95),
            title = "Settings",
            onClick = onShowSettings
        )
        Spacer(modifier = Modifier.height(8.dp))
        LinkzSectionHeader(text = "Mesh")
        LinkzMenuRow(
            title = "Mesh status",
            subtitle = if (isConnected) {
                "Connected · $nearbyCount nearby"
            } else {
                "Not connected"
            },
            onClick = { viewModel.showMeshPeerList() }
        )
        // Build identifier: debug APKs share one versionName/versionCode,
        // so the git commit is what tells builds apart.
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = "Linkz ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.GIT_COMMIT}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp)
        )
    }
    if (showStatusSheet) {
        LinkzTextFieldSheet(
            title = "What's Up",
            helper = "A short status line, shown on your Profile page and on Me.",
            initial = status,
            label = "What's Up",
            allowEmpty = true,
            onDismiss = { showStatusSheet = false },
            onSave = { newStatus ->
                viewModel.setProfileStatus(newStatus)
                showStatusSheet = false
            }
        )
    }
}
