package com.bitchat.android.ui.linkz

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

/**
 * Moments timeline (M1 text-only, plan v4): chronological, locked
 * posts in place, like/comment under commenter key (only decryptable
 * interactions shown), long-press camera button = text composer
 * (WeChat gesture; M1 has no photos so tap opens it too).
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

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text("Moments", fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                modifier = Modifier.weight(1f))
            TextButton(onClick = {
                com.bitchat.android.nostr.NostrBackgroundRuntime
                    .refreshMomentsSubscription()
                manager.markOpened()
            }) { Text("Refresh") }
            // Camera button: long-press = text post (WeChat). M1 text-only,
            // so tap opens the same composer.
            Box(
                modifier = Modifier.size(40.dp).clip(CircleShape)
                    .combinedClickable(
                        onClick = { showComposer = true },
                        onLongClick = { showComposer = true }),
                contentAlignment = Alignment.Center
            ) { Text("📷", fontSize = 20.sp) }
        }

        if (feed.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No moments yet.\nLong-press the camera to post text.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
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
                }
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
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface) {
        Row(Modifier.padding(12.dp)) {
            Box(
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF07C160))
                    .combinedClickable(onClick = {}, onLongClick = onAuthorLongPress),
                contentAlignment = Alignment.Center
            ) {
                Text(authorName.take(1).uppercase(), color = Color.White,
                    fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(authorName, color = Color(0xFF576B95),
                    fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Spacer(Modifier.height(4.dp))
                if (item.text != null) {
                    Text(item.text, fontSize = 15.sp)
                } else {
                    Text("🔒 Waiting for author to come online to unlock",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.combinedClickable(
                            onClick = onLockedTap, onLongClick = {}))
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(relativeTime(item.createdAtMs), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f))
                    if (item.text != null) {
                        TextButton(onClick = onLike) { Text("♥ Like", fontSize = 13.sp) }
                        TextButton(onClick = onComment) { Text("Comment", fontSize = 13.sp) }
                    }
                    if (item.mine) {
                        TextButton(onClick = onDelete) { Text("Delete", fontSize = 13.sp) }
                    }
                }
                if (item.likes.isNotEmpty() || item.comments.isNotEmpty()) {
                    Column(
                        Modifier.fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(6.dp))
                            .padding(8.dp)
                    ) {
                        if (item.likes.isNotEmpty()) {
                            Text("♥ " + item.likes.joinToString(", ") { nameFor(it) },
                                fontSize = 13.sp, color = Color(0xFF576B95))
                        }
                        item.comments.forEach { comment ->
                            Text("${nameFor(comment.authorPubkey)}: ${comment.text}",
                                fontSize = 13.sp)
                        }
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
