package com.bitchat.android.ui.linkz

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRole
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.ui.ChatViewModel
import com.bitchat.android.ui.theme.LinkzColors

/**
 * Display name for a roster entry: the owner's own nickname for the
 * owner viewing themself, then the favorite (remark) name, the
 * live/cached peer nickname, the nickname carried in the roster
 * (synced by the owner, so members who are not your contacts still
 * show a name — WeChat behavior), then the first 8 hex chars of the
 * Noise key. The favorite and peer names arrive already filtered
 * (blank and "Unknown" dropped) by the caller.
 */
internal fun groupMemberDisplayName(
    member: GroupMember,
    isOwner: Boolean,
    ownNickname: String,
    favoriteName: String?,
    peerNickname: String?
): String {
    if (member.role == GroupRole.OWNER && isOwner) {
        return ownNickname.takeIf { it.isNotBlank() } ?: member.noiseKeyHex.take(8)
    }
    val rosterNickname = member.nickname?.trim()
        ?.takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
    return favoriteName ?: peerNickname ?: rosterNickname ?: member.noiseKeyHex.take(8)
}

/**
 * Whether a roster entry can be removed from the member strip: the
 * viewer is the owner, remove mode is on, the entry is active, and it
 * is not the owner themself.
 */
internal fun groupMemberIsRemovable(
    member: GroupMember,
    isOwner: Boolean,
    removeMode: Boolean
): Boolean =
    isOwner && removeMode &&
        member.status == GroupMemberStatus.ACTIVE &&
        member.role != GroupRole.OWNER

/**
 * Group Chat Info, WeChat-style (S8, plan v16 §S8): the screen behind
 * the group chat header "..." menu.
 *
 * Member strip first (avatar + name per active member, dashed "+"
 * to add and dashed "−" to remove for the owner), then the WeChat
 * rows in the screenshot's order. Wired for real: add/remove via the
 * S2 GroupKeyManager calls, Clear Chat History (local only), Display
 * Members' Nicknames (hides sender names in the transcript), and
 * Mute / Pin through the same ConversationListPreferences store the
 * Chats swipe actions use — so they behave exactly like mute/pin from
 * the Chats list (pin sorts to top, mute hides the unread badge).
 * Save to Contacts only persists; there is no saved-groups list yet.
 *
 * Everything else is display-only and says so on tap: Group Name
 * rename needs S4 signed control events (a local-only rename would
 * desync members), Group QR Code has no join-by-QR flow, Group Notice
 * and Manage Group need S4/S6 machinery, Remark / My Alias / Background
 * have no per-group store, Search Chat History has no in-chat search,
 * Report has no report flow, and Leave needs S6 (a local-only leave
 * would desync the roster).
 */
@Composable
fun LinkzGroupChatInfoScreen(
    groupId: String,
    viewModel: ChatViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val groupRecords by viewModel.groupRecords.collectAsStateWithLifecycle()
    val peerNicknames by viewModel.peerNicknames.collectAsStateWithLifecycle()
    val ownNickname by viewModel.nickname.collectAsStateWithLifecycle()
    val peerPhotos by viewModel.peerPhotos.collectAsStateWithLifecycle()
    val conversations by viewModel.conversations.collectAsStateWithLifecycle()
    val savedGroupIds by viewModel.savedGroupIds.collectAsStateWithLifecycle()
    val nicknamesHiddenGroups by viewModel.nicknamesHiddenGroupIds.collectAsStateWithLifecycle()

    val record = groupRecords[groupId]
    val activeMembers = record?.activeMembers().orEmpty()
    val isOwner = viewModel.isGroupOwner(groupId)
    val summary = conversations.firstOrNull {
        it.conversationID.equals(groupId, ignoreCase = true)
    }
    val comingSoon = { Toast.makeText(context, "Coming soon", Toast.LENGTH_SHORT).show() }

    var removeMode by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<GroupMember?>(null) }
    var showAddPicker by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    // Same name precedence as the S2 member list, resolved once per
    // member for the strip and the remove confirm.
    fun displayNameFor(member: GroupMember): String {
        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
        val favoriteName = runCatching {
            FavoritesPersistenceService.shared
                .getFavoriteStatus(member.noiseKeyHex)
                ?.peerNickname
                ?.takeIf {
                    it.isNotBlank() && !it.equals("Unknown", ignoreCase = true)
                }
        }.getOrNull()
        return groupMemberDisplayName(
            member = member,
            isOwner = isOwner,
            ownNickname = ownNickname,
            favoriteName = favoriteName,
            peerNickname = peerId?.let { peerNicknames[it] }
        )
    }

    // In remove mode back exits the mode first; otherwise back leaves
    // the screen and reveals the chat underneath.
    BackHandler {
        if (removeMode) removeMode = false else onBack()
    }

    if (confirmRemove != null) {
        val target = confirmRemove!!
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text("Remove ${displayNameFor(target)}?") },
            text = { Text("They will stop receiving group messages and the group will disappear from their app.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.removeGroupMember(groupId, target.noiseKeyHex)
                        confirmRemove = null
                    }
                ) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = null }) { Text("Cancel") }
            }
        )
    }
    if (showAddPicker) {
        GroupAddMembersDialog(
            groupId = groupId,
            viewModel = viewModel,
            onDismiss = { showAddPicker = false }
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear chat history?") },
            text = { Text("This deletes this group's messages on this device only. The group, its members, and its keys stay.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.clearGroupChatHistory(groupId)
                        confirmClear = false
                        Toast.makeText(context, "Chat history cleared", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Header: back, centered "Chat Info(N)", search icon.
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
                    text = "Chat Info(${activeMembers.size})",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 17.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.Center)
                )
                IconButton(
                    onClick = comingSoon,
                    modifier = Modifier.align(Alignment.CenterEnd).size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = "Search",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        if (record == null) {
            Text(
                text = "Group no longer available.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                // Member strip: avatar + name per active member, then the
                // dashed "+" and "−" boxes for the owner.
                Surface(color = MaterialTheme.colorScheme.surface) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 16.dp)
                    ) {
                        activeMembers.forEach { member ->
                            val peerId = ContactIdentityResolver
                                .peerIdForNoiseKeyHex(member.noiseKeyHex)
                            val displayName = displayNameFor(member)
                            val removable = groupMemberIsRemovable(member, isOwner, removeMode)
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .width(60.dp)
                                    .clickable(enabled = removable) { confirmRemove = member }
                            ) {
                                Box(
                                    modifier = Modifier.size(48.dp),
                                    contentAlignment = Alignment.TopEnd
                                ) {
                                    LinkzAvatar(
                                        name = displayName,
                                        color = linkzAvatarColor(
                                            peerId ?: member.noiseKeyHex
                                        ),
                                        size = 48.dp,
                                        photo = peerId?.let { peerPhotos[it] }
                                    )
                                    if (removable) {
                                        Box(
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.error),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "−",
                                                color = Color.White,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontSize = 12.sp
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        if (isOwner) {
                            MemberStripBox(label = "+") { showAddPicker = true }
                            MemberStripBox(label = "−") { removeMode = !removeMode }
                        }
                    }
                }
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                InfoCard {
                    InfoRow(
                        title = "Group Name",
                        value = record.groupName,
                        onClick = comingSoon
                    )
                    InfoDivider()
                    InfoRow(
                        title = "Group QR Code",
                        trailing = { QrCodeGlyph() },
                        onClick = comingSoon
                    )
                    InfoDivider()
                    InfoRow(
                        title = "Group Notice",
                        value = record.latestAnnouncement?.text,
                        onClick = comingSoon
                    )
                    InfoDivider()
                    InfoRow(title = "Manage Group", onClick = comingSoon)
                    InfoDivider()
                    InfoRow(title = "Remark", onClick = comingSoon)
                }
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                InfoCard {
                    InfoRow(title = "Search Chat History", onClick = comingSoon)
                }
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                InfoCard {
                    InfoToggleRow(
                        title = "Mute Notifications",
                        checked = summary?.isMuted == true,
                        onCheckedChange = { viewModel.toggleConversationMuted(groupId) }
                    )
                    InfoDivider()
                    InfoToggleRow(
                        title = "Pin to Top",
                        checked = summary?.isPinned == true,
                        onCheckedChange = { viewModel.toggleConversationPinned(groupId) }
                    )
                    InfoDivider()
                    InfoToggleRow(
                        title = "Save to Contacts",
                        checked = groupId.lowercase() in savedGroupIds,
                        onCheckedChange = { viewModel.toggleGroupSaved(groupId) }
                    )
                }
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                InfoCard {
                    InfoRow(
                        title = "My Alias in Group",
                        value = ownNickname.takeIf { it.isNotBlank() } ?: "Not Set",
                        onClick = comingSoon
                    )
                    InfoDivider()
                    InfoToggleRow(
                        title = "Display Members' Nicknames",
                        checked = groupId.lowercase() !in nicknamesHiddenGroups,
                        onCheckedChange = { viewModel.toggleGroupNicknamesHidden(groupId) }
                    )
                }
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                InfoCard {
                    InfoRow(title = "Background", onClick = comingSoon)
                    InfoDivider()
                    InfoRow(
                        title = "Clear Chat History",
                        onClick = { confirmClear = true }
                    )
                    InfoDivider()
                    InfoRow(title = "Report", onClick = comingSoon)
                }
            }
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item {
                InfoCard {
                    Text(
                        text = "Leave",
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = comingSoon)
                            .padding(vertical = 13.dp)
                    )
                }
            }
            item { Spacer(modifier = Modifier.height(24.dp)) }
            }
        }
    }
}

/** One white card of rows, separated from the next card by grey. */
@Composable
private fun InfoCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(content = content)
    }
}

/** Hairline between rows inside a card. */
@Composable
private fun InfoDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

/** One tappable row: title left, optional value + chevron right. */
@Composable
private fun InfoRow(
    title: String,
    value: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (value != null) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 4.dp)
            )
        }
        trailing?.invoke()
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** One row with a WeChat-green switch on the right. */
@Composable
private fun InfoToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCheckedChange)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = { onCheckedChange() }
        )
    }
}

/** Dashed "+" / "−" box at the end of the member strip (owner only). */
@Composable
private fun MemberStripBox(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .dashedBorder(color = MaterialTheme.colorScheme.outline)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 24.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** Rounded dashed outline, WeChat-style for the add/remove boxes. */
private fun Modifier.dashedBorder(color: Color, cornerRadius: Dp = 6.dp) =
    drawBehind {
        val stroke = Stroke(
            width = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f)
        )
        drawRoundRect(
            color = color,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = CornerRadius(cornerRadius.toPx()),
            style = stroke
        )
    }

/** Tiny QR glyph, as on the WeChat Group QR Code row. */
@Composable
private fun QrCodeGlyph() {
    Box(
        modifier = Modifier
            .size(20.dp)
            .padding(end = 4.dp)
            .drawBehind {
                val cell = size.width / 7f
                val color = LinkzColors.SecondaryTextLight
                fun finder(x: Int, y: Int) {
                    drawRect(
                        color = color,
                        topLeft = Offset(x * cell, y * cell),
                        size = Size(3 * cell, 3 * cell)
                    )
                }
                finder(0, 0)
                finder(4, 0)
                finder(0, 4)
                drawRect(
                    color = color,
                    topLeft = Offset(4 * cell, 4 * cell),
                    size = Size(cell, cell)
                )
                drawRect(
                    color = color,
                    topLeft = Offset(6 * cell, 4 * cell),
                    size = Size(cell, cell)
                )
                drawRect(
                    color = color,
                    topLeft = Offset(5 * cell, 5 * cell),
                    size = Size(cell, cell)
                )
            }
    )
}

/**
 * Add-members picker for the owner: their contacts only (instant-add,
 * plan v14), same list the S2 member dialog showed. Stays open after
 * each add so several members can be added in one go.
 */
@Composable
private fun GroupAddMembersDialog(
    groupId: String,
    viewModel: ChatViewModel,
    onDismiss: () -> Unit
) {
    val groupRecords by viewModel.groupRecords.collectAsStateWithLifecycle()
    val record = groupRecords[groupId]
    val candidates = remember(record?.rosterRevision) {
        viewModel.groupAddCandidates(groupId)
    }
    var addFailed by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add members") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (candidates.isEmpty()) {
                    Text(
                        text = "No contacts to add.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    candidates.forEach { candidate ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = candidate.displayName,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    val added = viewModel.addGroupMember(
                                        groupId,
                                        candidate.noiseKeyHex
                                    )
                                    addFailed = added == null
                                }
                            ) { Text("Add") }
                        }
                    }
                }
                if (addFailed) {
                    Text(
                        text = "Couldn't add — try again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
