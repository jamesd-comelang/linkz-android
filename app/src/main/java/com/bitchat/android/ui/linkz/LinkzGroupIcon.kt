package com.bitchat.android.ui.linkz

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.services.ContactIdentityResolver

/**
 * One member tile of a WeChat-style group icon: the member's cached
 * profile photo when we have it, else their initial on their avatar
 * color, exactly like a 1:1 [LinkzAvatar] fallback.
 */
data class GroupIconTile(
    val name: String,
    val colorKey: String,
    val photo: ImageBitmap?
)

/**
 * WeChat group-icon grid rows, top to bottom, as tile counts per row.
 * 3-4 members sit on a 2x2 base, 5-9 on a 3x3 base, and a short top
 * row is centered. At 9 or more members the icon locks to a full 3x3
 * of the first 9 who joined (see [selectGroupIconMembers]), so the
 * count here never exceeds 9 in practice; larger counts still map to
 * the full grid. Linkz groups have at least 3 members by design, but
 * 1-2 are handled defensively: one full tile, or two side by side.
 */
fun groupIconGridRows(memberCount: Int): List<Int> = when {
    memberCount <= 0 -> emptyList()
    memberCount == 1 -> listOf(1)
    memberCount == 2 -> listOf(2)
    memberCount == 3 -> listOf(1, 2)
    memberCount == 4 -> listOf(2, 2)
    memberCount == 5 -> listOf(2, 3)
    memberCount == 6 -> listOf(3, 3)
    memberCount == 7 -> listOf(1, 3, 3)
    memberCount == 8 -> listOf(2, 3, 3)
    else -> listOf(3, 3, 3)
}

/**
 * The members shown in the group icon: active members only, first
 * joined first, capped at 9. Roster [GroupMember.seq] is the join
 * order (owner 1, invitees in pick order, later adds appended; a
 * re-added member keeps their original slot), so it is authoritative
 * over joinedAt, which refreshes on re-add.
 */
fun selectGroupIconMembers(members: List<GroupMember>): List<GroupMember> =
    members
        .filter { it.status == GroupMemberStatus.ACTIVE }
        .sortedWith(
            compareBy<GroupMember> { it.seq }
                .thenBy { it.joinedAt }
                .thenBy { it.noiseKeyHex.lowercase() }
        )
        .take(9)

/**
 * Build the icon tiles for [record] from data the Chats list already
 * holds: cached peer photos/nicknames and our own nickname/photo. No
 * disk or network work here. Self is a tile like everyone else
 * (WeChat includes you), using our own photo and nickname; other
 * members use their cached profile photo and nickname, falling back
 * to the roster-synced nickname, then the short key.
 */
fun buildGroupIconTiles(
    record: GroupRecord,
    ownNoiseKeyHex: String?,
    ownNickname: String,
    ownPhoto: ImageBitmap?,
    peerPhotos: Map<String, ImageBitmap>,
    peerProfileNicknames: Map<String, String>
): List<GroupIconTile> =
    selectGroupIconMembers(record.members).map { member ->
        val isSelf = ownNoiseKeyHex != null &&
            member.noiseKeyHex.equals(ownNoiseKeyHex, ignoreCase = true)
        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
        // Gson decodes absent fields as null despite the non-null type.
        @Suppress("SENSELESS_COMPARISON")
        val rosterNickname = member.nickname?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
        val name = if (isSelf) {
            ownNickname.takeIf { it.isNotBlank() } ?: rosterNickname
                ?: member.noiseKeyHex.take(8)
        } else {
            peerId?.let { peerProfileNicknames[it] } ?: rosterNickname
                ?: member.noiseKeyHex.take(8)
        }
        GroupIconTile(
            name = name,
            colorKey = peerId ?: member.noiseKeyHex,
            photo = if (isSelf) ownPhoto else peerId?.let { peerPhotos[it] }
        )
    }

/**
 * WeChat-style composite group icon: member photos (or initials) in
 * the [groupIconGridRows] grid on a light grey tile, same size and
 * corner radius as a 1:1 [LinkzAvatar] in the Chats list. The grid
 * block is centered both ways, so short top rows and two-row grids
 * on a 3x3 base sit in the middle, as on WeChat.
 */
@Composable
fun LinkzGroupIcon(
    tiles: List<GroupIconTile>,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier
) {
    val rows = groupIconGridRows(tiles.size)
    val base = rows.maxOrNull() ?: 1
    val padding = 2.dp
    val gap = 2.dp
    val tileSize = (size - padding * 2 - gap * (base - 1)) / base
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(gap)
        ) {
            var index = 0
            for (rowCount in rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    repeat(rowCount) {
                        val tile = tiles[index++]
                        GroupIconMemberTile(tile = tile, tileSize = tileSize)
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupIconMemberTile(tile: GroupIconTile, tileSize: Dp) {
    val color = linkzAvatarColor(tile.colorKey)
    Box(
        modifier = Modifier
            .size(tileSize)
            .clip(RoundedCornerShape(2.dp))
            .background(color.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center
    ) {
        if (tile.photo != null) {
            Image(
                bitmap = tile.photo,
                contentDescription = null,
                modifier = Modifier.size(tileSize),
                contentScale = ContentScale.Crop
            )
        } else {
            Text(
                text = tile.name.trim().firstOrNull()?.uppercase() ?: "#",
                fontSize = (tileSize.value * 0.55f).sp,
                fontWeight = FontWeight.SemiBold,
                color = color
            )
        }
    }
}
