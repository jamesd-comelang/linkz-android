package com.bitchat.android.ui.linkz

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.model.groupDefaultName
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.ui.theme.LinkzColors
import kotlinx.coroutines.launch

private sealed interface GroupCreateItem {
    data class SectionLabel(val text: String, val key: Char) : GroupCreateItem
    data class Row(val contact: LinkzContact, val showDivider: Boolean) : GroupCreateItem
}

/** Right-edge index rail keys, as in the WeChat group create screen. */
private val railKeys = listOf('↑', '☆') + ('A'..'Z') + listOf('#')

/**
 * Group creation, WeChat-style (S1 spine, UI restyle).
 *
 * Full-screen picker: selected avatars plus search on top, Starred
 * Friends first, then A–Z sections with a right-edge index rail that
 * jumps to the section. No group-name field: Done auto-names the group
 * from the selected members' display names, WeChat-style. Only mutual
 * favorites with a known Nostr key can be picked, because the key bundle
 * push rides the DM path, which needs both; everyone else is greyed out
 * and cannot be picked.
 *
 * The screenshot's "Join Private Group" and "Select friends in groups"
 * rows are omitted: Linkz has no join-by-code flow and no existing
 * groups to pick members from.
 */
@Composable
fun LinkzGroupCreateScreen(
    contacts: List<LinkzContact>,
    peerPhotos: Map<String, ImageBitmap>,
    onBack: () -> Unit,
    onDone: (inviteeNoiseHexes: List<String>, defaultName: String) -> Unit
) {
    // Same eligibility rule as the old create dialog.
    val eligibleNoiseHex = remember(contacts) {
        contacts.mapNotNull { contact ->
            val status = runCatching {
                FavoritesPersistenceService.shared.getFavoriteStatus(contact.peerID)
            }.getOrNull() ?: return@mapNotNull null
            if (!status.isMutual || status.peerNostrPublicKey == null) {
                return@mapNotNull null
            }
            contact.id to ContactIdentityResolver.noiseKeyHex(status.peerNoisePublicKey)
        }.toMap()
    }
    var query by remember { mutableStateOf("") }
    // Ordered selection: the avatar strip and the generated name follow
    // pick order.
    var selectedIds by remember { mutableStateOf(listOf<String>()) }
    val toggle: (String) -> Unit = { id ->
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    val selectedContacts = selectedIds.mapNotNull { id ->
        contacts.firstOrNull { it.id == id }
    }

    val trimmedQuery = query.trim()
    val searching = trimmedQuery.isNotBlank()
    // Display name already shows the remark, so it covers remark
    // matches; nickname is the peer's own name when a remark overrides it.
    val visibleContacts = remember(contacts, trimmedQuery) {
        contacts.filter { contact ->
            trimmedQuery.isBlank() ||
                contact.displayName.contains(trimmedQuery, ignoreCase = true) ||
                contact.nickname?.contains(trimmedQuery, ignoreCase = true) == true
        }
    }
    val nameSort = compareBy<LinkzContact>({ it.displayName.lowercase() }, { it.id.lowercase() })
    val starred = remember(visibleContacts, searching) {
        if (searching) emptyList()
        else visibleContacts.filter { it.isFavorite }.sortedWith(nameSort)
    }
    val sections = remember(visibleContacts, searching) {
        if (searching) emptyList()
        else groupContactsBySection(visibleContacts.filter { !it.isFavorite })
    }
    val items: List<GroupCreateItem> = remember(starred, sections, searching, visibleContacts) {
        val out = mutableListOf<GroupCreateItem>()
        if (searching) {
            val sorted = visibleContacts.sortedWith(nameSort)
            sorted.forEachIndexed { index, contact ->
                out += GroupCreateItem.Row(contact, showDivider = index < sorted.lastIndex)
            }
        } else {
            out += GroupCreateItem.SectionLabel("Create group", key = ' ')
            if (starred.isNotEmpty()) {
                out += GroupCreateItem.SectionLabel("Starred Friends", key = '☆')
                starred.forEachIndexed { index, contact ->
                    out += GroupCreateItem.Row(contact, showDivider = index < starred.lastIndex)
                }
            }
            for (section in sections) {
                out += GroupCreateItem.SectionLabel(section.key.toString(), key = section.key)
                section.contacts.forEachIndexed { index, contact ->
                    out += GroupCreateItem.Row(
                        contact,
                        showDivider = index < section.contacts.lastIndex
                    )
                }
            }
        }
        out
    }
    val sectionFirstIndex = remember(items) {
        val map = linkedMapOf<Char, Int>()
        items.forEachIndexed { index, item ->
            if (item is GroupCreateItem.SectionLabel && item.key != ' ') {
                map.putIfAbsent(item.key, index)
            }
        }
        map
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val jumpTo: (Char) -> Unit = { key ->
        val target = railTargetIndex(key, sectionFirstIndex)
        if (target != null) {
            scope.launch { listState.scrollToItem(target) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Header: back, centered title, green Done (n).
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
                    text = "Group Chat",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 17.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.Center)
                )
                val doneEnabled = selectedIds.size >= 2
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 12.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            if (doneEnabled) LinkzColors.AccentGreen
                            else MaterialTheme.colorScheme.surfaceVariant
                        )
                        .clickable(enabled = doneEnabled) {
                            val noiseHexes = selectedIds.mapNotNull { eligibleNoiseHex[it] }
                            // Default name is "Group Chat(N)" with the
                            // creator counted, WeChat-style.
                            onDone(noiseHexes, groupDefaultName(selectedIds.size + 1))
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Done (${selectedIds.size})",
                        color = if (doneEnabled) Color.White
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // Selected avatars plus search, as in the WeChat screen: tapping
        // a selected avatar removes it.
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectedContacts.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        items(selectedContacts, key = { it.id.lowercase() }) { contact ->
                            LinkzAvatar(
                                name = contact.displayName,
                                color = linkzAvatarColor(contact.id),
                                size = 36.dp,
                                photo = peerPhotos[contact.id],
                                modifier = Modifier.clickable { toggle(contact.id) }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }
                TextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(text = "Search") },
                    singleLine = true,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent
                    ),
                    modifier = Modifier.weight(1f).height(36.dp)
                )
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            if (contacts.isEmpty()) {
                Text(
                    text = "No contacts yet. Add a friend first.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            } else if (searching && visibleContacts.isEmpty()) {
                Text(
                    text = "No matching contacts.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(
                        items,
                        key = { item ->
                            when (item) {
                                is GroupCreateItem.SectionLabel -> "header:${item.key}"
                                is GroupCreateItem.Row -> "contact:${item.contact.id.lowercase()}"
                            }
                        }
                    ) { item ->
                        when (item) {
                            is GroupCreateItem.SectionLabel -> LinkzSectionHeader(text = item.text)
                            is GroupCreateItem.Row -> {
                                val contact = item.contact
                                val eligible = eligibleNoiseHex.containsKey(contact.id)
                                val selected = contact.id in selectedIds
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surface)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = eligible) { toggle(contact.id) }
                                            .padding(
                                                start = 16.dp,
                                                end = 28.dp,
                                                top = 8.dp,
                                                bottom = 8.dp
                                            ),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        GroupSelectCircle(selected = selected, enabled = eligible)
                                        Spacer(modifier = Modifier.width(12.dp))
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
                                            color = if (eligible) MaterialTheme.colorScheme.onSurface
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (item.showDivider) {
                                        HorizontalDivider(
                                            modifier = Modifier.padding(
                                                start = 102.dp,
                                                end = 24.dp
                                            ),
                                            color = MaterialTheme.colorScheme.outlineVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (!searching && sectionFirstIndex.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .padding(vertical = 8.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceEvenly
                    ) {
                        for (key in railKeys) {
                            val hasTarget = railTargetIndex(key, sectionFirstIndex) != null
                            Text(
                                text = key.toString(),
                                fontSize = 11.sp,
                                color = if (hasTarget) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                modifier = Modifier
                                    .clickable { jumpTo(key) }
                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Green filled circle with a white check when selected, empty otherwise. */
@Composable
private fun GroupSelectCircle(selected: Boolean, enabled: Boolean) {
    val borderColor = when {
        selected -> LinkzColors.AccentGreen
        enabled -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
    }
    Box(
        modifier = Modifier
            .size(22.dp)
            .border(width = 1.5.dp, color = borderColor, shape = CircleShape)
            .background(
                color = if (selected) LinkzColors.AccentGreen else Color.Transparent,
                shape = CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}
