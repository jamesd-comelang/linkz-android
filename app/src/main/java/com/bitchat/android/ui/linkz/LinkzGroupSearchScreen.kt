package com.bitchat.android.ui.linkz

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.ui.ChatViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure search over one group's stored messages (Chat Info → Search
 * Chat History). WeChat searches this chat only, on-device history
 * only; Linkz does the same. Keyword matches content or sender,
 * case-insensitive; [senderFilter] narrows to one sender name (the
 * WeChat 群成员 category). System messages are excluded. Newest
 * first, capped so a huge history cannot flood the list.
 */
internal fun searchGroupMessages(
    messages: List<BitchatMessage>,
    query: String,
    senderFilter: String? = null,
    limit: Int = 200
): List<BitchatMessage> {
    val needle = query.trim()
    if (needle.isEmpty() && senderFilter == null) return emptyList()
    return messages
        .filter { it.sender != "system" }
        .filter { senderFilter == null || it.sender == senderFilter }
        .filter {
            needle.isEmpty() ||
                it.content.contains(needle, ignoreCase = true) ||
                it.sender.contains(needle, ignoreCase = true)
        }
        .sortedByDescending { it.timestamp.time }
        .take(limit)
}

/**
 * Search Chat History screen for one group. Keyword box plus sender
 * chips (WeChat's member category). Tapping a result returns to the
 * chat; MessagesList has no scroll-to-message API yet, so there is
 * no jump/highlight — stated plainly rather than faked.
 */
@Composable
fun LinkzGroupSearchScreen(
    groupId: String,
    viewModel: ChatViewModel,
    onBack: () -> Unit,
    onOpenChat: () -> Unit
) {
    val privateChats by viewModel.privateChats.collectAsStateWithLifecycle()
    val messages = privateChats[groupId] ?: emptyList()
    var query by remember { mutableStateOf("") }
    var senderFilter by remember { mutableStateOf<String?>(null) }
    val senders = remember(messages) {
        messages.filter { it.sender != "system" }
            .map { it.sender }
            .distinct()
            .sorted()
    }
    val results = remember(messages, query, senderFilter) {
        searchGroupMessages(messages, query, senderFilter)
    }
    val timeFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    BackHandler { onBack() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Surface(color = MaterialTheme.colorScheme.background, tonalElevation = 0.dp) {
            Box(modifier = Modifier.fillMaxWidth().height(48.dp)) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.align(Alignment.CenterStart).size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ArrowBack,
                        contentDescription = "Back",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "Search Chat History",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 17.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }
        LinkzSearchField(query = query, onQueryChange = { query = it })
        if (senders.isNotEmpty()) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                SenderChip(
                    label = "All members",
                    selected = senderFilter == null,
                    onClick = { senderFilter = null }
                )
                senders.forEach { sender ->
                    Spacer(modifier = Modifier.width(8.dp))
                    SenderChip(
                        label = sender,
                        selected = senderFilter == sender,
                        onClick = {
                            senderFilter = if (senderFilter == sender) null else sender
                        }
                    )
                }
            }
        }
        if (query.isBlank() && senderFilter == null) {
            Text(
                text = "Search messages in this group.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        } else if (results.isEmpty()) {
            Text(
                text = "No results.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(results, key = { it.id }) { message ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenChat)
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = message.sender,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = timeFormat.format(Date(message.timestamp.time)),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.height(1.dp))
                }
            }
        }
    }
}

@Composable
private fun SenderChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1
        )
    }
}
