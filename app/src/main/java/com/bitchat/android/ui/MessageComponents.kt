package com.bitchat.android.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.R
import com.bitchat.android.core.ui.component.text.AnnotatedClickableText
import com.bitchat.android.mesh.MeshService
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.BitchatMessageType
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.spam.SpamFilter
import com.bitchat.android.spam.SpamVerdict
import com.bitchat.android.ui.media.FileMessageItem
import com.bitchat.android.ui.theme.BASE_FONT_SIZE
import com.bitchat.android.ui.theme.BitchatMotion
import com.bitchat.android.ui.theme.ChatUiModeManager
import com.bitchat.android.ui.theme.ChatVisualTokens
import com.bitchat.android.ui.theme.colorForPeer
import com.bitchat.android.ui.theme.LocalBitchatPalette
import com.bitchat.android.ui.theme.MessageBodyTextStyle
import com.bitchat.android.ui.theme.MessageSenderTextStyle
import com.bitchat.android.ui.theme.linkzBubbleStyle
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Locale


// WeChat-style voice bubble lives in com.bitchat.android.ui.media.WeChatVoiceBubble

/**
 * Message display components for ChatScreen
 * Extracted from ChatScreen.kt for better organization
 */

/** How far a newly arrived message travels up into place. */
private val MessageEntrySlide = 14.dp

/**
 * Entry motion for a new message: quick, with just enough damping to settle rather than snap.
 * Runs entirely on a graphics layer, so it costs a transform and nothing else.
 */
private val MessageEntrySpec: AnimationSpec<Float> =
    spring(dampingRatio = 0.85f, stiffness = 1200f)

/**
 * Motion for messages being pushed out of the way by an arrival. Softer than the entry so the
 * conversation glides up while the new message itself lands crisply.
 */
private val MessagePlacementSpec: FiniteAnimationSpec<IntOffset> = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = Spring.StiffnessMediumLow,
    visibilityThreshold = IntOffset.VisibilityThreshold
)

/** Removals are not worth dwelling on. */
private val MessageFadeOutSpec: FiniteAnimationSpec<Float> = tween(BitchatMotion.QUICK_MS)

/**
 * How long placement animation stays armed after the list gains or loses a message.
 *
 * Comfortably longer than [MessagePlacementSpec] takes to settle, so an arrival's push is never cut
 * short.
 */
private const val PlacementArmWindowMs = 600L

/**
 * Above this many simultaneous arrivals, entry animations are skipped.
 *
 * A history sync or a channel switch can append hundreds of messages in one frame. Animating each
 * would spend the entire frame budget on motion nobody asked to see, so a burst is adopted
 * silently and only conversational-pace arrivals animate.
 */
internal const val MaxAnimatedArrivals = 6

/**
 * Remembers which message ids have already been seen, so genuine arrivals can be told apart from
 * items merely scrolling back into view.
 *
 * This distinction is the whole reason the entry animation is usable: `LazyColumn` composes items
 * on demand, so animating on first composition would replay the animation for every old message
 * the user scrolled back to.
 */
internal class MessageArrivalTracker {
    val known = HashSet<String>()
    var seeded = false
    var previousSize = 0
    var previousFirstID: String? = null
    var previousLastID: String? = null
}

/**
 * Ids that should animate in on this composition pass.
 *
 * Deliberately computed during composition rather than in a `LaunchedEffect`: effects run *after*
 * the frame's composition, by which point a new message's item has already composed and would
 * have missed its cue.
 */
internal fun MessageArrivalTracker.arrivals(messages: List<BitchatMessage>): Set<String> {
    val oldSize = previousSize
    // Ordinary arrivals append to an unchanged timeline. Only inspect the new suffix in that case.
    // Replacements, clears, and retention trimming use the full reconciliation path below.
    val appended = seeded && oldSize > 0 && messages.size > oldSize &&
        messages.first().id == previousFirstID && messages[oldSize - 1].id == previousLastID
    previousSize = messages.size
    previousFirstID = messages.firstOrNull()?.id
    previousLastID = messages.lastOrNull()?.id

    if (!seeded) {
        // First load adopts everything silently. A whole screenful animating on open reads as a
        // glitch, not a flourish.
        messages.forEach { known.add(it.id) }
        seeded = true
        return emptySet()
    }

    if (appended) {
        val added = messages.subList(oldSize, messages.size).filter { known.add(it.id) }
        return if (added.size in 1..MaxAnimatedArrivals) {
            added.mapTo(HashSet(added.size)) { it.id }
        } else emptySet()
    }

    // A list with nothing in common with the last one is a different conversation, not a burst of
    // arrivals — /clear, or a switch the caller did not give us a distinct key for. Adopt it
    // silently rather than sliding in every message at once.
    val isWholesaleReplacement =
        messages.isNotEmpty() && known.isNotEmpty() && messages.none { it.id in known }

    // `HashSet.add` reports whether the id was new, so this both diffs and updates in one pass.
    val added = messages.filter { known.add(it.id) }

    if (known.size > messages.size) {
        // Messages disappeared (/clear, channel switch). Drop the stale ids so the set cannot
        // grow without bound and so re-added messages animate again.
        known.retainAll(messages.mapTo(HashSet(messages.size)) { it.id })
    }

    return when {
        isWholesaleReplacement -> emptySet()
        added.isEmpty() || added.size > MaxAnimatedArrivals -> emptySet()
        else -> added.mapTo(HashSet(added.size)) { it.id }
    }
}

@Composable
fun MessagesList(
    messages: List<BitchatMessage>,
    currentUserNickname: String,
    meshService: MeshService,
    modifier: Modifier = Modifier,
    mentionPeerIdentities: Map<String, PeerIdentity>? = null,
    /**
     * Extra inset on top of the list's own gutters.
     *
     * The chat screen's bars are translucent and the list scrolls underneath them, so the caller
     * has to reserve room for their heights here rather than by shrinking the viewport.
     */
    contentPadding: PaddingValues = PaddingValues(0.dp),
    /**
     * Identity of the conversation being shown — a channel, a geohash, a peer.
     *
     * Everything below that is per-conversation state is keyed on this. Without it, switching
     * channels reused the previous conversation's scroll offset, follow flag and seen-message set,
     * so the new channel opened at a stale position and then animated itself into place.
     */
    conversationKey: Any? = null,
    forceScrollToBottom: Boolean = false,
    onScrolledUpChanged: ((Boolean) -> Unit)? = null,
    onNicknameClick: ((String) -> Unit)? = null,
    onMessageLongPress: ((BitchatMessage) -> Unit)? = null,
    onCancelTransfer: ((BitchatMessage) -> Unit)? = null,
    onImageClick: ((String, List<String>, Int) -> Unit)? = null,
    /**
     * Cached profile photo of the other party in a 1:1 DM (background
     * profile sync), shown beside their messages. Null in channels and
     * group chats, where one photo cannot stand for every sender —
     * group rows resolve per sender through [senderPhotos] instead.
     */
    peerPhoto: androidx.compose.ui.graphics.ImageBitmap? = null,
    /**
     * Cached profile photos keyed by sender Nostr pubkey hex, for group
     * chats where each row's sender differs. Empty in channels, so
     * channel rows keep the initial-letter avatar.
     */
    senderPhotos: Map<String, androidx.compose.ui.graphics.ImageBitmap> = emptyMap(),
    /**
     * Sender display-name overrides by Nostr pubkey hex (group chats):
     * contact remark, else per-group alias （群昵称）, WeChat precedence.
     * Absent sender keeps the nickname stamped on the message.
     */
    senderNameOverrides: Map<String, String> = emptyMap(),
    /** Our own cached profile photo, shown beside our messages. */
    ownPhoto: androidx.compose.ui.graphics.ImageBitmap? = null,
    /**
     * True when this list is a group chat. Group messages are private
     * (isPrivate = true) yet show the sender's name, WeChat-group style,
     * unlike 1:1 DMs which show no name.
     */
    isGroup: Boolean = false,
    /**
     * Chat Info → "Display Members' Nicknames" for this group. Off hides
     * the sender name above group messages; DMs and channels are
     * unaffected (their names are already hidden, or not sender names).
     */
    showSenderNames: Boolean = true
) {
    val resolvedMentionPeerIdentities = mentionPeerIdentities
        ?: rememberMentionPeerIdentities(messages, conversationKey = conversationKey)

    // Collected once here so individual rows never subscribe to the preference flow; a mode
    // switch simply recomposes the list against the new layout.
    val bubbles by ChatUiModeManager.modeFlow.collectAsState()
    // Spam let through by the debug bypass; empty unless that debug setting is on.
    val spamFlags by SpamFilter.shared.flagged.collectAsState()

    // A fresh scroll position per conversation. Sharing one state meant a switch inherited the
    // previous channel's offset and then had to correct itself, which is what the jump was.
    //
    // Passing the key as an *input* rather than as `key =` is deliberate: it discards the saved
    // offset on every switch, so a conversation always opens on its newest message instead of
    // wherever the reader happened to be some time ago, with unseen messages below them.
    val listState = rememberSaveable(conversationKey, saver = LazyListState.Saver) {
        LazyListState()
    }

    // Track if this is the first time messages are being loaded
    var hasScrolledToInitialPosition by remember(conversationKey) { mutableStateOf(false) }
    var followIncomingMessages by remember(conversationKey) { mutableStateOf(true) }
    
    // Smart scroll: auto-scroll to bottom for initial load, then follow unless user scrolls away.
    //
    // Keyed on the newest message as well as the count: a timeline at its retention cap evicts its
    // oldest message for every arrival, so its size stops changing while messages keep coming in.
    LaunchedEffect(conversationKey, messages.size, messages.lastOrNull()?.id) {
        if (messages.isNotEmpty()) {
            val isFirstLoad = !hasScrolledToInitialPosition
            if (isFirstLoad || followIncomingMessages) {
                listState.scrollToItem(0)
                if (isFirstLoad) {
                    hasScrolledToInitialPosition = true
                }
            }
        }
    }
    
    // Track whether user has scrolled away from the latest messages
    val isAtLatest by remember(listState) {
        derivedStateOf {
            val firstVisibleIndex = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: -1
            firstVisibleIndex <= 2
        }
    }
    LaunchedEffect(isAtLatest) {
        followIncomingMessages = isAtLatest
        onScrolledUpChanged?.invoke(!isAtLatest)
    }
    
    // Force scroll to bottom when requested (e.g., when user sends a message)
    LaunchedEffect(forceScrollToBottom) {
        if (messages.isNotEmpty()) {
            // With reverseLayout=true and reversed data, latest is at index 0
            followIncomingMessages = true
            listState.scrollToItem(0)
        }
    }
    
    // Recomputed only when the list actually gains or loses a message, and synchronously, so the
    // arriving item can read its cue during the same composition pass in which it first appears.
    // Reset per conversation, so a switch adopts the incoming messages silently instead of
    // treating a whole channel's backlog as brand-new arrivals and sliding each one in.
    val arrivalTracker = remember(conversationKey) { MessageArrivalTracker() }
    val enteringIds = remember(conversationKey, messages.size, messages.lastOrNull()?.id) {
        arrivalTracker.arrivals(messages)
    }

    // Placement animation exists to soften insertions and removals. But *any* relayout moves every
    // item — the keyboard opening behind a bottom sheet, that sheet closing again, the composer
    // growing a line — and animating those made the whole conversation lurch. So it is armed only
    // briefly around a genuine change to the list, and is otherwise off, letting items track the
    // viewport exactly.
    var placementArmed by remember(conversationKey) { mutableStateOf(false) }
    var previousMessageCount by remember(conversationKey) { mutableStateOf<Int?>(null) }
    LaunchedEffect(conversationKey, messages.size) {
        val previous = previousMessageCount
        previousMessageCount = messages.size
        // Skip the first composition: the list settling into its initial padding is not a change
        // worth animating.
        if (previous == null || previous == messages.size) return@LaunchedEffect
        placementArmed = true
        delay(PlacementArmWindowMs)
        placementArmed = false
    }

    val layoutDirection = LocalLayoutDirection.current
    // WeChat-style centered date/time separators ("12/23/25 3:13 PM"). The pattern is
    // resolved per device locale so month/day order and the 12/24-hour clock follow the phone.
    val dateSeparatorFormatter = remember {
        SimpleDateFormat(
            android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "M/d/yy h:mm a"),
            Locale.getDefault()
        )
    }
    LazyColumn(
        state = listState,
        // Wider side gutters than the old 12.dp: the redesign trades a little line length for
        // a much calmer edge, and long monospace lines were running into the screen bezel.
        contentPadding = PaddingValues(
            start = 16.dp + contentPadding.calculateStartPadding(layoutDirection),
            end = 16.dp + contentPadding.calculateEndPadding(layoutDirection),
            top = 8.dp + contentPadding.calculateTopPadding(),
            bottom = 12.dp + contentPadding.calculateBottomPadding()
        ),
        // Spacing is owned by each item. The exported transcript uses a consistent 8.dp rhythm;
        // a new speaker gets additional separation from the visible sender row's top inset.
        verticalArrangement = Arrangement.spacedBy(0.dp),
        modifier = modifier,
        reverseLayout = true
    ) {
        val reversed = messages.asReversed()
        itemsIndexed(
            items = reversed,
            key = { _, message -> message.id }
        ) { reversedIndex, message ->
            // reverseLayout renders index 0 at the bottom, so the chronological predecessor of
            // this row lives at a *higher* original index offset. Resolve against the original
            // list rather than the reversed view to keep the grouping logic readable.
            val originalIndex = messages.lastIndex - reversedIndex
            val previous = messages.getOrNull(originalIndex - 1)
            val isGrouped = MessageGrouping.shouldGroup(previous, message)
            val dateSeparatorText =
                if (MessageGrouping.shouldShowDateSeparator(previous, message)) {
                    dateSeparatorFormatter.format(message.timestamp)
                } else {
                    null
                }

            // Decided once per item instance, so an item recycling back into view during a scroll
            // never re-animates. Items that are not arriving skip the animation machinery
            // entirely: no Animatable, no coroutine, and no extra render layer per row.
            val isArriving = remember(message.id) { message.id in enteringIds }
            val entryModifier = if (isArriving) {
                val entry = remember(message.id) { Animatable(0f) }
                LaunchedEffect(message.id) { entry.animateTo(1f, MessageEntrySpec) }
                // A draw-time transform only: no measure, no layout, and no recomposition of the
                // message content on any frame of the animation.
                Modifier.graphicsLayer {
                    val progress = entry.value
                    alpha = progress
                    translationY = (1f - progress) * MessageEntrySlide.toPx()
                }
            } else {
                Modifier
            }

            MessageItem(
                message = message,
                messages = messages,
                currentUserNickname = currentUserNickname,
                meshService = meshService,
                mentionPeerIdentities = resolvedMentionPeerIdentities,
                showSender = !isGrouped && showSenderNames,
                isGroup = isGroup,
                bubbles = bubbles.isBubbles,
                spamVerdict = spamFlags[message.id],
                peerPhoto = peerPhoto,
                senderPhotos = senderPhotos,
                senderNameOverride = senderPhotoLookupKey(message)
                    ?.let { senderNameOverrides[it] },
                ownPhoto = ownPhoto,
                topSpacing = MessageGrouping.topSpacingFor(
                    isGrouped = isGrouped,
                    isFirstInList = originalIndex == 0
                ),
                onNicknameClick = onNicknameClick,
                onMessageLongPress = onMessageLongPress,
                onCancelTransfer = onCancelTransfer,
                onImageClick = onImageClick,
                dateSeparatorText = dateSeparatorText,
                modifier = Modifier
                    // Animates the shift when a neighbour is inserted or removed: this is what
                    // makes the conversation glide up instead of jumping.
                    .animateItem(
                        // Entry fade is handled by entryModifier, together with the slide, so the
                        // two cannot drift out of step.
                        fadeInSpec = null,
                        placementSpec = if (placementArmed) MessagePlacementSpec else null,
                        fadeOutSpec = MessageFadeOutSpec
                    )
                    .then(entryModifier)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageItem(
    message: BitchatMessage,
    currentUserNickname: String,
    meshService: MeshService,
    messages: List<BitchatMessage> = emptyList(),
    mentionPeerIdentities: Map<String, PeerIdentity> = emptyMap(),
    showSender: Boolean = true,
    bubbles: Boolean = false,
    /** True for a group chat: private messages still show the sender. */
    isGroup: Boolean = false,
    /** Set when the spam filter's debug bypass let this message through; tints the row red. */
    spamVerdict: SpamVerdict? = null,
    topSpacing: Dp = 0.dp,
    onNicknameClick: ((String) -> Unit)? = null,
    onMessageLongPress: ((BitchatMessage) -> Unit)? = null,
    onCancelTransfer: ((BitchatMessage) -> Unit)? = null,
    onImageClick: ((String, List<String>, Int) -> Unit)? = null,
    /** WeChat-style centered date/time line above this message, or null when the gap is short. */
    dateSeparatorText: String? = null,
    /** Cached profile photo of the other party in a 1:1 DM; null in channels. */
    peerPhoto: androidx.compose.ui.graphics.ImageBitmap? = null,
    /** Cached photos by sender Nostr pubkey hex (group chats); see MessagesList. */
    senderPhotos: Map<String, androidx.compose.ui.graphics.ImageBitmap> = emptyMap(),
    /** Remark/alias display name for this row's sender, if any. */
    senderNameOverride: String? = null,
    /** Our own cached profile photo. */
    ownPhoto: androidx.compose.ui.graphics.ImageBitmap? = null,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val palette = LocalBitchatPalette.current
    val haptic = LocalHapticFeedback.current
    val isSelf = message.isFromSelf(currentUserNickname, meshService.myPeerID)
    // Remark/alias wins over the nickname stamped at send time. Only
    // incoming rows get an override (the caller excludes self), so
    // isSelf above is unaffected.
    val displayMessage = if (!isSelf && !senderNameOverride.isNullOrBlank()) {
        message.copy(sender = senderNameOverride)
    } else {
        message
    }
    val spamModifier = if (spamVerdict != null) {
        Modifier
            .background(colorScheme.error.copy(alpha = 0.18f), RoundedCornerShape(8.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp)
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = topSpacing)
            .then(spamModifier),
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        if (dateSeparatorText != null) {
            Text(
                text = dateSeparatorText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                textAlign = TextAlign.Center,
                fontFamily = FontFamily.Default,
                fontSize = 12.sp,
                color = colorScheme.onSurfaceVariant,
            )
        }

        if (message.sender == "system") {
            // Centered grey narration, WeChat-style: no "//" prefix, no timestamp.
            val systemText = remember(message, colorScheme.onSurface) {
                formatSystemMessage(message = message, contentColor = colorScheme.onSurface)
            }
            Text(
                text = systemText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp)
                    .pointerInput(message) {
                        detectTapGestures(
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onMessageLongPress?.invoke(message)
                            }
                        )
                    },
                textAlign = TextAlign.Center,
                softWrap = true,
                overflow = TextOverflow.Visible,
                style = ChatVisualTokens.SystemActionStyle.copy(
                    color = colorScheme.onSurface.copy(alpha = ChatVisualTokens.MutedTextAlpha),
                )
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.Top
            ) {
                val isFailed = message.deliveryStatus is DeliveryStatus.Failed
                if (!isSelf) {
                    PeerAvatar(
                        name = displayMessage.sender,
                        color = colorForPeer(peerIdentityForMessage(message), palette),
                        // Square like the home screen's LinkzAvatar, not circular.
                        shape = RoundedCornerShape(6.dp),
                        fontFamily = FontFamily.Default,
                        // 1:1 DM photo when set; in a group, the photo of
                        // the member who sent this row, keyed by their
                        // verified Nostr pubkey. No cached photo (or a
                        // legacy unstamped message) keeps the initial.
                        photo = peerPhoto
                            ?: senderPhotoLookupKey(message)?.let { senderPhotos[it] }
                    )
                    Spacer(Modifier.width(8.dp))
                } else if (isFailed) {
                    // WeChat shows a red "!" immediately left of a failed outgoing bubble.
                    FailedDeliveryMarker(modifier = Modifier.padding(top = 10.dp))
                    Spacer(Modifier.width(8.dp))
                }
                // Create a custom layout that combines selectable text with clickable nickname areas
                MessageTextWithClickableNicknames(
                    message = displayMessage,
                    messages = messages,
                    currentUserNickname = currentUserNickname,
                    meshService = meshService,
                    mentionPeerIdentities = mentionPeerIdentities,
                    colorScheme = colorScheme,
                    showSender = showSender,
                    isGroup = isGroup,
                    bubbles = bubbles,
                    onNicknameClick = onNicknameClick,
                    onMessageLongPress = onMessageLongPress,
                    onCancelTransfer = onCancelTransfer,
                    onImageClick = onImageClick,
                    modifier = Modifier.weight(1f)
                )
                if (isSelf) {
                    Spacer(Modifier.width(8.dp))
                    PeerAvatar(
                        name = currentUserNickname,
                        color = palette.accentOrange,
                        // Square like the home screen's LinkzAvatar, not circular.
                        shape = RoundedCornerShape(6.dp),
                        fontFamily = FontFamily.Default,
                        photo = ownPhoto
                    )
                } else if (isFailed) {
                    Spacer(Modifier.width(8.dp))
                    FailedDeliveryMarker(modifier = Modifier.padding(top = 10.dp))
                }
            }
        }

        // Link previews removed; links are now highlighted inline and clickable within the message text

        if (spamVerdict != null) {
            Text(
                text = "spam filter would hide this: ${spamVerdict.debugLabel()}",
                fontFamily = FontFamily.Default,
                fontSize = 11.sp,
                color = colorScheme.error,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

/**
 * WeChat-style failure marker: a red circle with a white "!" beside a failed bubble.
 * Only failures are shown — sending, sent, delivered and read show nothing.
 */
@Composable
private fun FailedDeliveryMarker(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(20.dp)
            .background(MaterialTheme.colorScheme.error, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "!",
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

private fun SpamVerdict.debugLabel(): String = when (this) {
    SpamVerdict.ALLOWED -> "allowed"
    SpamVerdict.MESSAGE_RATE -> "too many messages"
    SpamVerdict.CHARACTER_RATE -> "too many characters"
    SpamVerdict.LINK_RATE -> "too many links"
    SpamVerdict.REPEATED_MESSAGE -> "repeated message"
    SpamVerdict.REPEATED_ACROSS_USERS -> "same text from other users"
    SpamVerdict.REPEATED_CHARACTERS -> "repeated characters"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
    private fun MessageTextWithClickableNicknames(
        message: BitchatMessage,
        messages: List<BitchatMessage>,
        currentUserNickname: String,
        meshService: MeshService,
        mentionPeerIdentities: Map<String, PeerIdentity>,
        colorScheme: ColorScheme,
        showSender: Boolean,
        bubbles: Boolean = false,
        /** True for a group chat: private messages still show the sender. */
        isGroup: Boolean = false,
        onNicknameClick: ((String) -> Unit)?,
        onMessageLongPress: ((BitchatMessage) -> Unit)?,
        onCancelTransfer: ((BitchatMessage) -> Unit)?,
        onImageClick: ((String, List<String>, Int) -> Unit)?,
        modifier: Modifier = Modifier
    ) {
    val palette = LocalBitchatPalette.current

    // Image special rendering
    if (message.type == BitchatMessageType.Image) {
        com.bitchat.android.ui.media.ImageMessageItem(
            message = message,
            messages = messages,
            currentUserNickname = currentUserNickname,
            meshService = meshService,
            colorScheme = colorScheme,
            showSender = showSender,
            bubbles = bubbles,
            onNicknameClick = onNicknameClick,
            onMessageLongPress = onMessageLongPress,
            onCancelTransfer = onCancelTransfer,
            onImageClick = onImageClick,
            modifier = modifier
        )
        return
    }

    // Voice note special rendering
    if (message.type == BitchatMessageType.Audio) {
        com.bitchat.android.ui.media.AudioMessageItem(
            message = message,
            currentUserNickname = currentUserNickname,
            meshService = meshService,
            colorScheme = colorScheme,
            showSender = showSender,
            bubbles = bubbles,
            onNicknameClick = onNicknameClick,
            onMessageLongPress = onMessageLongPress,
            onCancelTransfer = onCancelTransfer,
            modifier = modifier
        )
        return
    }

    // File special rendering
    if (message.type == BitchatMessageType.File) {
        val path = message.content.trim()
        // Derive sending progress if applicable
        val (overrideProgress, _) = when (val st = message.deliveryStatus) {
            is com.bitchat.android.model.DeliveryStatus.PartiallyDelivered -> {
                if (st.total > 0 && st.reached < st.total) {
                    (st.reached.toFloat() / st.total.toFloat()) to Color(0xFF1E88E5) // blue while sending
                } else null to null
            }
            else -> null to null
        }
        Column(
            modifier = modifier.fillMaxWidth(),
            // Bubble mode aligns self-authored file rows to the end side, mirroring text bubbles.
            horizontalAlignment = if (bubbles && message.isFromSelf(currentUserNickname, meshService.myPeerID)) {
                Alignment.End
            } else {
                Alignment.Start
            },
        ) {
            // Header: plain grey nickname above the file in a channel, nothing in a DM.
            // WeChat shows no name or time above a DM file.
            val headerText = formatMessageHeaderAnnotatedString(
                message = message,
                currentUserNickname = currentUserNickname,
                myPeerID = meshService.myPeerID,
                contentColor = colorScheme.onSurface,
                includeSender = showSender,
                isGroup = isGroup
            )
            val haptic = LocalHapticFeedback.current
            if (headerText.isNotEmpty()) {
                AnnotatedClickableText(
                    text = headerText,
                    annotationTags = listOf("nickname_click"),
                    onAnnotationClick = { tag, item ->
                        if (tag == "nickname_click" && onNicknameClick != null) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onNicknameClick.invoke(item)
                            true
                        } else {
                            false
                        }
                    },
                    onLongPress = { onMessageLongPress?.invoke(message) },
                    fontFamily = FontFamily.Default,
                    color = colorScheme.onSurface,
                )
            }

            // Try to load the file packet from the path
            val packet = try {
                val file = java.io.File(path)
                if (file.exists()) {
                    // Create a temporary BitchatFilePacket for display
                    // In a real implementation, this would be stored with the packet metadata
                    com.bitchat.android.model.BitchatFilePacket(
                        fileName = file.name,
                        fileSize = file.length(),
                        mimeType = com.bitchat.android.features.file.FileUtils.getMimeTypeFromExtension(file.name),
                        content = file.readBytes()
                    )
                } else null
            } catch (e: Exception) {
                null
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (bubbles && message.isFromSelf(currentUserNickname, meshService.myPeerID)) {
                    Arrangement.End
                } else {
                    Arrangement.Start
                }
            ) {
                Box {
                    if (packet != null) {
                        if (overrideProgress != null) {
                            // Show sending animation while in-flight
                            com.bitchat.android.ui.media.FileSendingAnimation(
                                fileName = packet.fileName,
                                progress = overrideProgress,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            // Static file display with open/save dialog
                            FileMessageItem(
                                packet = packet,
                                onFileClick = {
                                    // handled inside FileMessageItem via dialog
                                }
                            )
                        }

                        // Cancel button overlay during sending
                        val showCancel = message.sender == currentUserNickname && (message.deliveryStatus is DeliveryStatus.PartiallyDelivered)
                        if (showCancel) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(22.dp)
                                    .background(colorScheme.surfaceVariant.copy(alpha = 0.85f), CircleShape)
                                    .clickable { onCancelTransfer?.invoke(message) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.cd_cancel),
                                    tint = colorScheme.onSurface,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.file_unavailable),
                            fontFamily = FontFamily.Default,
                            color = palette.textTertiary
                        )
                    }
                }
            }
        }
        return
    }

    val cashuTokens = remember(message.content) {
        CashuTokenDecoder.extractTokens(message.content)
    }
    if (cashuTokens.isNotEmpty() && message.sender != "system") {
        CashuMessageContent(
            message = message,
            tokens = cashuTokens,
            currentUserNickname = currentUserNickname,
            meshService = meshService,
            colorScheme = colorScheme,
            bubbles = bubbles,
            onNicknameClick = onNicknameClick,
            onMessageLongPress = onMessageLongPress,
            modifier = modifier
        )
        return
    }

    // System messages are rendered by MessageItem as a centered line and never reach here.
    TextMessageLayout(
        message = message,
        currentUserNickname = currentUserNickname,
        meshService = meshService,
        mentionPeerIdentities = mentionPeerIdentities,
        colorScheme = colorScheme,
        showSender = showSender,
        isGroup = isGroup,
        bubbles = bubbles,
        onNicknameClick = onNicknameClick,
        onMessageLongPress = onMessageLongPress,
        modifier = modifier,
    )
}

@Composable
internal fun TextMessageLayout(
    message: BitchatMessage,
    currentUserNickname: String,
    meshService: MeshService,
    mentionPeerIdentities: Map<String, PeerIdentity> = emptyMap(),
    colorScheme: ColorScheme,
    onNicknameClick: ((String) -> Unit)?,
    onMessageLongPress: ((BitchatMessage) -> Unit)?,
    modifier: Modifier = Modifier,
    showSender: Boolean = true,
    bubbles: Boolean = false,
    /** True for a group chat: private messages still show the sender. */
    isGroup: Boolean = false,
    bodyContent: String = message.content,
) {
    val palette = LocalBitchatPalette.current
    val myPeerId = meshService.myPeerID
    val displayMessage = remember(message, bodyContent) {
        if (bodyContent == message.content) message else message.copy(content = bodyContent)
    }
    val isSelf = message.isFromSelf(currentUserNickname, myPeerId)
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val handleLongPress: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onMessageLongPress?.invoke(message)
    }

    // No timestamp anywhere in the body: WeChat shows the time only as a centered
    // separator between message groups (see MessagesList).
    val bodyText = remember(
        displayMessage,
        currentUserNickname,
        palette,
        colorScheme.onSurface,
        colorScheme.secondary,
        mentionPeerIdentities,
    ) {
        formatTextMessageBody(
            message = displayMessage,
            currentUserNickname = currentUserNickname,
            palette = palette,
            contentColor = colorScheme.onSurface,
            linkColor = colorScheme.secondary,
            mentionPeerIdentities = mentionPeerIdentities,
        )
    }

    if (bubbles) {
        BubbleTextMessageLayout(
            message = message,
            bodyText = bodyText,
            isSelf = isSelf,
            showSender = showSender,
            isGroup = isGroup,
            onNicknameClick = onNicknameClick,
            onLongPress = handleLongPress,
            modifier = modifier,
        )
        return
    }

    // Channel only: plain grey nickname above the body. DMs show no name at all.
    // Group chats show the sender too, WeChat-group style, even though the
    // messages are private.
    val labelText = remember(message, colorScheme.onSurfaceVariant) {
        if (showSender && !isSelf && (!message.isPrivate || isGroup)) {
            formatChannelSenderLabel(
                message = message,
                isSelf = false,
                labelColor = colorScheme.onSurfaceVariant,
            )
        } else {
            null
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MessageGrouping.SENDER_TO_BODY_SPACING),
    ) {
        if (labelText != null) {
            AnnotatedClickableText(
                text = labelText,
                annotationTags = listOf("nickname_click"),
                onAnnotationClick = { tag, item ->
                    if (tag == "nickname_click" && onNicknameClick != null) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onNicknameClick.invoke(item)
                        true
                    } else {
                        false
                    }
                },
                onLongPress = handleLongPress,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = MessageGrouping.SENDER_TOP_PADDING),
                fontFamily = FontFamily.Default,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                style = MessageSenderTextStyle,
            )
        }

        AnnotatedClickableText(
            text = bodyText,
            annotationTags = listOf("geohash_click", "url_click"),
            onAnnotationClick = { tag, item ->
                when (tag) {
                    "geohash_click" -> {
                        navigateToGeohash(context, item)
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        true
                    }

                    "url_click" -> {
                        openMessageUrl(context, item)
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        true
                    }

                    else -> false
                }
            },
            onLongPress = handleLongPress,
            fontFamily = FontFamily.Default,
            softWrap = true,
            overflow = TextOverflow.Visible,
            style = MessageBodyTextStyle.copy(color = colorScheme.onSurface),
        )
    }
}

/**
 * Classic messenger rendering of a text message: a rounded bubble that hugs its content, own
 * messages on the right and everyone else on the left, with the corner on the speaker's side
 * tightened into a subtle tail.
 *
 * Linkz-style bubbles (see `linkzBubbleStyle`): own messages are solid
 * green, incoming messages are the theme surface. Body text keeps the
 * standard `onSurface` tone, so it stays legible on both fills. In a channel the sender's
 * plain nickname sits above the bubble, WeChat-group style; DMs show no name. No timestamp
 * and no delivery marks live inside the bubble — the time appears only as a centered
 * separator (see MessagesList) and only a failed send shows a red "!" beside the bubble
 * (see MessageItem).
 */
@Composable
private fun BubbleTextMessageLayout(
    message: BitchatMessage,
    bodyText: AnnotatedString,
    isSelf: Boolean,
    showSender: Boolean,
    isGroup: Boolean = false,
    onNicknameClick: ((String) -> Unit)?,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme

    val bubbleStyle = linkzBubbleStyle(isSelf, colorScheme)

    val corner = ChatVisualTokens.BubbleCornerRadius
    val tail = ChatVisualTokens.BubbleTailRadius
    val bubbleShape = if (isSelf) {
        RoundedCornerShape(topStart = corner, topEnd = corner, bottomEnd = tail, bottomStart = corner)
    } else {
        RoundedCornerShape(topStart = corner, topEnd = corner, bottomEnd = corner, bottomStart = tail)
    }

    // Channel only: the sender's plain nickname above the bubble. DMs show no name.
    // Group chats show the sender too, WeChat-group style, even though the
    // messages are private.
    val labelText = remember(message, colorScheme.onSurfaceVariant) {
        if (showSender && !isSelf && (!message.isPrivate || isGroup)) {
            formatChannelSenderLabel(
                message = message,
                isSelf = false,
                labelColor = colorScheme.onSurfaceVariant,
            )
        } else {
            null
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (isSelf) Alignment.End else Alignment.Start,
    ) {
        if (labelText != null) {
            AnnotatedClickableText(
                text = labelText,
                annotationTags = listOf("nickname_click"),
                onAnnotationClick = { tag, item ->
                    if (tag == "nickname_click" && onNicknameClick != null) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onNicknameClick.invoke(item)
                        true
                    } else {
                        false
                    }
                },
                onLongPress = onLongPress,
                modifier = Modifier.padding(bottom = 2.dp),
                fontFamily = FontFamily.Default,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                style = MessageSenderTextStyle,
            )
        }

        // Cap the bubble at a fraction of the row so long messages wrap instead of touching the
        // opposite edge, while short ones hug their content.
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val maxBubbleWidth = maxWidth * ChatVisualTokens.BubbleMaxWidthFraction
            Box(
                modifier = Modifier
                    .align(if (isSelf) Alignment.CenterEnd else Alignment.CenterStart)
                    .widthIn(max = maxBubbleWidth)
                    .border(
                        width = 1.dp,
                        color = bubbleStyle.border,
                        shape = bubbleShape
                    )
                    .background(
                        color = bubbleStyle.fill,
                        shape = bubbleShape
                    )
                    .padding(
                        horizontal = ChatVisualTokens.BubblePaddingHorizontal,
                        vertical = ChatVisualTokens.BubblePaddingVertical,
                    )
            ) {
                AnnotatedClickableText(
                    text = bodyText,
                    annotationTags = listOf("geohash_click", "url_click"),
                    onAnnotationClick = { tag, item ->
                        when (tag) {
                            "geohash_click" -> {
                                navigateToGeohash(context, item)
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                true
                            }

                            "url_click" -> {
                                openMessageUrl(context, item)
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                true
                            }

                            else -> false
                        }
                    },
                    onLongPress = onLongPress,
                    fontFamily = FontFamily.Default,
                    softWrap = true,
                    overflow = TextOverflow.Visible,
                    style = MessageBodyTextStyle.copy(color = colorScheme.onSurface),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CashuMessageContent(
    message: BitchatMessage,
    tokens: List<String>,
    currentUserNickname: String,
    meshService: MeshService,
    colorScheme: ColorScheme,
    bubbles: Boolean = false,
    onNicknameClick: ((String) -> Unit)?,
    onMessageLongPress: ((BitchatMessage) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val remainingText = tokens.fold(message.content) { text, token ->
        text.replace("cashu://$token", "", ignoreCase = true)
            .replace("cashu:$token", "", ignoreCase = true)
            .replace(token, "")
    }.trim()
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        TextMessageLayout(
            message = message,
            currentUserNickname = currentUserNickname,
            meshService = meshService,
            colorScheme = colorScheme,
            bubbles = bubbles,
            onNicknameClick = onNicknameClick,
            onMessageLongPress = onMessageLongPress,
            bodyContent = remainingText,
        )
        tokens.forEach { token -> CashuPaymentChip(token) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CashuPaymentChip(
    token: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    showActions: Boolean = true,
) {
    val context = LocalContext.current
    val info = remember(token) { CashuTokenDecoder.decode(token) }
    val primaryLabel = listOfNotNull(info?.displayAmount, info?.mintHost)
        .joinToString(" · ")
        .ifEmpty { stringResource(R.string.cashu_pay_via) }
    var showMenu by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = modifier
                .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                .background(
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                    RoundedCornerShape(12.dp)
                )
                .combinedClickable(
                    onClick = onClick ?: { redeemCashu(context, token, preferWallet = true) },
                    onLongClick = if (showActions) {
                        { showMenu = true }
                    } else {
                        null
                    }
                )
                .semantics {
                    contentDescription = buildString {
                        append(context.getString(R.string.cashu_payment_description))
                        append(": ")
                        append(primaryLabel)
                        info?.memo?.let { append(", $it") }
                    }
                }
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("🥜")
            Column {
                Text(
                    primaryLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                info?.memo?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        DropdownMenu(
            expanded = showActions && showMenu,
            onDismissRequest = { showMenu = false }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.cashu_copy_token)) },
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Cashu token", token))
                    showMenu = false
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.cashu_redeem_wallet)) },
                onClick = {
                    showMenu = false
                    redeemCashu(context, token, preferWallet = true)
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.cashu_redeem_web)) },
                onClick = {
                    showMenu = false
                    redeemCashu(context, token, preferWallet = false)
                }
            )
        }
    }
}

private fun redeemCashu(context: Context, token: String, preferWallet: Boolean) {
    val wallet = CashuTokenDecoder.walletUri(token)
    val web = CashuTokenDecoder.webRedeemUri(token) ?: return
    if (preferWallet && wallet != null) {
        val walletIntent = Intent(Intent.ACTION_VIEW, Uri.parse(wallet))
        try {
            context.startActivity(walletIntent)
            return
        } catch (_: ActivityNotFoundException) {
            // No wallet registered for cashu:, so use the explicit web fallback.
        }
    }
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(web))) }
}
