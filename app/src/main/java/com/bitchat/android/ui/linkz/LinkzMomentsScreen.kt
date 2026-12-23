package com.bitchat.android.ui.linkz

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.model.MOMENTS_MAX_TEXT_CHARS
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.services.MomentsFeedItem
import com.bitchat.android.services.MomentsManager

private val MomentsNicknameColor = Color(0xFF576B95)
private val MomentsLikeCommentBg = Color(0xFFF7F7F7)

/**
 * Moments timeline (M1 text-only, plan v4), WeChat layout: cover header
 * with back/camera overlaid, own avatar overlapping the cover's bottom
 * edge, flat post list with hairline dividers. Chronological, locked
 * posts in place, like/comment under commenter key (only decryptable
 * interactions shown), long-press camera = text composer (WeChat
 * gesture; M1 has no photos so tap opens it too).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LinkzMomentsScreen(ownNickname: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val manager = remember { MomentsManager.getInstance(context) }
    val feed by manager.feed.collectAsState()
    var showComposer by remember { mutableStateOf(false) }
    var commentTarget by remember { mutableStateOf<MomentsFeedItem?>(null) }
    var privacyTarget by remember { mutableStateOf<MomentsFeedItem?>(null) }
    val listState = rememberLazyListState()
    // Back/camera sit white-on-cover at the top; once the cover scrolls
    // away they get a solid bar and dark icons, as in WeChat.
    val coverScrolledAway by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 ||
                listState.firstVisibleItemScrollOffset > 240
        }
    }

    LaunchedEffect(Unit) {
        manager.refreshFeed()
        manager.markOpened()
        com.bitchat.android.nostr.NostrBackgroundRuntime.refreshMomentsSubscription()
    }

    fun nameFor(pubkey: String): String {
        if (pubkey == manager.ownPubkey()) return ownNickname.ifBlank { "Me" }
        return FavoritesPersistenceService.shared.getMutualFavorites()
            .firstOrNull {
                it.peerNostrPublicKey?.let { npub ->
                    ContactIdentityResolver.nostrPubkeyHex(npub) } == pubkey
            }?.peerNickname ?: pubkey.take(8)
    }

    // safeDrawingPadding: edge-to-edge is on app-wide, and every other
    // Linkz screen keeps clear of the system status/navigation bars.
    // Without it this screen ran full-bleed under the status bar
    // (user verdict: 满屏，挤掉系统 top).
    Box(
        modifier = Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .safeDrawingPadding()
    ) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            item(key = "cover") {
                MomentsCoverHeader(ownNickname.ifBlank { "Me" })
            }
            if (feed.isEmpty()) {
                item(key = "empty") {
                    Text(
                        "No moments yet. Long-press the camera to post text.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp)
                    )
                }
            }
            items(feed, key = { it.postId }) { item ->
                MomentsRow(
                    item = item,
                    authorName = nameFor(item.authorPubkey),
                    nameFor = ::nameFor,
                    onLike = { manager.like(item.postId, item.authorPubkey) },
                    onComment = { commentTarget = item },
                    onDelete = { manager.deletePost(item.postId) },
                    onLockedTap = {
                        manager.requestKey(item.authorPubkey, listOf(item.keyId))
                    },
                    onAuthorLongPress = { if (!item.mine) privacyTarget = item }
                )
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                )
            }
        }

        // Overlaid top bar: back chevron left, refresh + camera right.
        val barIconTint = if (coverScrolledAway) {
            MaterialTheme.colorScheme.onSurface
        } else {
            Color.White
        }
        Row(
            modifier = Modifier.fillMaxWidth()
                .background(
                    if (coverScrolledAway) MaterialTheme.colorScheme.surface
                    else Color.Transparent
                )
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Filled.ArrowBack,
                    contentDescription = "Back",
                    modifier = Modifier.size(24.dp),
                    tint = barIconTint
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = {
                    com.bitchat.android.nostr.NostrBackgroundRuntime
                        .refreshMomentsSubscription()
                    manager.markOpened()
                },
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Refresh",
                    modifier = Modifier.size(22.dp),
                    tint = barIconTint
                )
            }
            // Camera button: long-press = text post (WeChat). M1 text-only,
            // so tap opens the same composer.
            Box(
                modifier = Modifier.size(48.dp)
                    .combinedClickable(
                        onClick = { showComposer = true },
                        onLongClick = { showComposer = true }),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.PhotoCamera,
                    contentDescription = "Post moment",
                    modifier = Modifier.size(26.dp),
                    tint = barIconTint
                )
            }
        }
    }

    if (showComposer) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showComposer = false },
            title = { Text("Post moment") },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { if (it.length <= MOMENTS_MAX_TEXT_CHARS) text = it },
                        placeholder = { Text("Say something…") },
                        modifier = Modifier.fillMaxWidth().height(140.dp)
                    )
                    Text("${text.length}/$MOMENTS_MAX_TEXT_CHARS · visible to friends",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = text.isNotBlank(),
                    onClick = { manager.postText(text); showComposer = false }
                ) { Text("Post") }
            },
            dismissButton = {
                TextButton(onClick = { showComposer = false }) { Text("Cancel") }
            }
        )
    }

    commentTarget?.let { item ->
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { commentTarget = null },
            title = { Text("Comment") },
            text = {
                OutlinedTextField(value = text, onValueChange = { text = it },
                    placeholder = { Text("Comment…") },
                    modifier = Modifier.fillMaxWidth())
            },
            confirmButton = {
                TextButton(enabled = text.isNotBlank(), onClick = {
                    manager.comment(item.postId, text); commentTarget = null
                }) { Text("Send") }
            },
            dismissButton = {
                TextButton(onClick = { commentTarget = null }) { Text("Cancel") }
            }
        )
    }

    privacyTarget?.let { item ->
        val pubkey = item.authorPubkey
        var hideFrom by remember { mutableStateOf(manager.isHideFrom(pubkey)) }
        var dontSee by remember { mutableStateOf(manager.isDontSee(pubkey)) }
        var chatOnly by remember { mutableStateOf(manager.isChatOnly(pubkey)) }
        AlertDialog(
            onDismissRequest = { privacyTarget = null },
            title = { Text(nameFor(pubkey)) },
            text = {
                Column {
                    PrivacyToggle("Don't let them see my moments （不让他看）", hideFrom) {
                        hideFrom = it; manager.setHideFrom(pubkey, it)
                    }
                    PrivacyToggle("Don't see their moments （不看他）", dontSee) {
                        dontSee = it; manager.setDontSee(pubkey, it)
                    }
                    PrivacyToggle("Chat only （仅聊天）", chatOnly) {
                        chatOnly = it; manager.setChatOnly(pubkey, it)
                    }
                    Text("Turning these on rotates your key at once. " +
                        "Posts already unlocked stay readable.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = { privacyTarget = null }) { Text("Done") }
            }
        )
    }
}

/**
 * WeChat cover header: cover ~42% of screen height (aspect 1.1 width:
 * height on a typical phone), nickname white bold left of the 64dp
 * avatar, avatar overlapping the cover's bottom edge at the right.
 * No cover image in M1, so a muted grey gradient stands in.
 */
@Composable
private fun MomentsCoverHeader(ownNickname: String) {
    Box(
        modifier = Modifier.fillMaxWidth()
            // Room below the cover for the overlapping half of the avatar.
            .padding(bottom = 28.dp)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth()
                .aspectRatio(1.1f)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF6B6B6B), Color(0xFF424242))
                    )
                )
        )
        Row(
            modifier = Modifier.align(Alignment.BottomEnd)
                .padding(end = 16.dp)
                .offset(y = 28.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Text(
                ownNickname,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
                modifier = Modifier.padding(end = 12.dp, bottom = 36.dp)
            )
            Box(
                modifier = Modifier.size(64.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF07C160)),
                contentAlignment = Alignment.Center
            ) {
                Text(ownNickname.take(1).uppercase(), color = Color.White,
                    fontWeight = FontWeight.Bold, fontSize = 26.sp)
            }
        }
    }
}

@Composable
private fun PrivacyToggle(label: String, checked: Boolean,
                          onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MomentsRow(
    item: MomentsFeedItem,
    authorName: String,
    nameFor: (String) -> String,
    onLike: () -> Unit,
    onComment: () -> Unit,
    onDelete: () -> Unit,
    onLockedTap: () -> Unit,
    onAuthorLongPress: () -> Unit
) {
    var showActions by remember { mutableStateOf(false) }
    // Flat WeChat row, no card: 40dp avatar left, content right.
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Box(
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(4.dp))
                .background(Color(0xFF07C160))
                .combinedClickable(onClick = {}, onLongClick = onAuthorLongPress),
            contentAlignment = Alignment.Center
        ) {
            Text(authorName.take(1).uppercase(), color = Color.White,
                fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(authorName, color = MomentsNicknameColor,
                fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Spacer(Modifier.height(2.dp))
            if (item.text != null) {
                Text(item.text, fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface)
            } else {
                Text("🔒 Waiting for author to come online to unlock",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.combinedClickable(
                        onClick = onLockedTap, onLongClick = {}))
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(relativeTime(item.createdAtMs), fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (item.mine) {
                    Spacer(Modifier.width(12.dp))
                    Text("Delete", fontSize = 12.sp, color = MomentsNicknameColor,
                        modifier = Modifier.combinedClickable(
                            onClick = onDelete, onLongClick = {}))
                }
                Spacer(Modifier.weight(1f))
                if (item.text != null) {
                    // WeChat's small two-dot button; here it expands to
                    // Like / Comment text actions on tap.
                    if (showActions) {
                        Text("♥ Like", fontSize = 13.sp, color = MomentsNicknameColor,
                            modifier = Modifier
                                .combinedClickable(
                                    onClick = { onLike(); showActions = false },
                                    onLongClick = {})
                                .padding(horizontal = 6.dp, vertical = 2.dp))
                        Text("Comment", fontSize = 13.sp, color = MomentsNicknameColor,
                            modifier = Modifier
                                .combinedClickable(
                                    onClick = { onComment(); showActions = false },
                                    onLongClick = {})
                                .padding(horizontal = 6.dp, vertical = 2.dp))
                    } else {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(MomentsLikeCommentBg)
                                .combinedClickable(
                                    onClick = { showActions = true },
                                    onLongClick = {})
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("··", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = MomentsNicknameColor)
                        }
                    }
                }
            }
            if (item.likes.isNotEmpty() || item.comments.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.fillMaxWidth()
                        .background(MomentsLikeCommentBg, RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    if (item.likes.isNotEmpty()) {
                        Text("♥ " + item.likes.joinToString(", ") { nameFor(it) },
                            fontSize = 13.sp, color = MomentsNicknameColor)
                    }
                    item.comments.forEach { comment ->
                        Text("${nameFor(comment.authorPubkey)}: ${comment.text}",
                            fontSize = 13.sp,
                            color = Color(0xFF333333))
                    }
                }
            }
        }
    }
}

private fun relativeTime(ms: Long): String {
    val diff = System.currentTimeMillis() - ms
    return when {
        diff < 60_000 -> "just now"
        diff < 3600_000 -> "${diff / 60_000} min ago"
        diff < 86_400_000 -> "${diff / 3600_000} h ago"
        diff < 7 * 86_400_000 -> "${diff / 86_400_000} d ago"
        else -> java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date(ms))
    }
}
