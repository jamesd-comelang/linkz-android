package com.bitchat.android.ui.linkz

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Pure presentation helpers for the Linkz shell. No Android or Compose
 * dependencies, so they are covered by plain JVM unit tests.
 */

/** A person shown on the Contacts tab, already resolved to a display name. */
data class LinkzContact(
    val id: String,
    val displayName: String,
    val isFavorite: Boolean = false,
    val isConnected: Boolean = false,
    val fingerprint: String? = null,
    val isVerified: Boolean = false,
    val isBlocked: Boolean = false,
    val isMuted: Boolean = false,
    /** Peer id to use for favorite/block/verify actions; defaults to [id]. */
    val peerID: String = id,
    /** Local remark name, when set; [displayName] already shows it. */
    val remark: String? = null,
    /** The peer's own nickname, shown only when a remark overrides it. */
    val nickname: String? = null,
    /** Conversation id for message/mute actions, when this contact has one. */
    val conversationID: String? = null
)

/**
 * Dedupe contacts by id (case-insensitive), keeping the richest entry for
 * each id, then sort favorites first, connected peers next, then by name.
 */
fun dedupeLinkzContacts(contacts: List<LinkzContact>): List<LinkzContact> {
    val byId = linkedMapOf<String, LinkzContact>()
    for (contact in contacts) {
        val key = contact.id.lowercase()
        val existing = byId[key]
        if (existing == null) {
            byId[key] = contact
        } else {
            val betterName = contact.displayName.ifBlank { existing.displayName }
            byId[key] = existing.copy(
                displayName = betterName,
                isFavorite = existing.isFavorite || contact.isFavorite,
                isConnected = existing.isConnected || contact.isConnected,
                fingerprint = existing.fingerprint ?: contact.fingerprint,
                isVerified = existing.isVerified || contact.isVerified,
                isBlocked = existing.isBlocked || contact.isBlocked,
                isMuted = existing.isMuted || contact.isMuted,
                peerID = contact.peerID.takeIf { it != contact.id } ?: existing.peerID,
                conversationID = existing.conversationID ?: contact.conversationID
            )
        }
    }
    return byId.values.sortedWith(
        compareByDescending<LinkzContact> { it.isFavorite }
            .thenByDescending { it.isConnected }
            .thenBy { it.displayName.lowercase() }
            .thenBy { it.id.lowercase() }
    )
}

/**
 * WeChat-style list timestamp: time today, "Yesterday" yesterday, month/day
 * within the year, full date otherwise. Times are in the device timezone.
 */
fun formatChatTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return when {
        date == today -> {
            val time = Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalTime()
            DateTimeFormatter.ofPattern("HH:mm").format(time)
        }
        date == today.minusDays(1) -> "Yesterday"
        date.year == today.year -> DateTimeFormatter.ofPattern("MM/dd").format(date)
        else -> DateTimeFormatter.ofPattern("yyyy/MM/dd").format(date)
    }
}

/** Short fingerprint for the Me tab, e.g. the first 12 characters. */
fun shortFingerprint(fingerprint: String): String =
    fingerprint.takeIf { it.isNotBlank() }?.take(12) ?: ""

/**
 * Default group name, WeChat-style: the selected members' display names
 * joined with ", ". The group create screen always passes a non-blank
 * name, so the key manager's blank-name rejection stays a safety net.
 */
fun groupDefaultName(displayNames: List<String>): String =
    displayNames.joinToString(", ")

/** A–Z section key for a display name; "#" for anything not starting A–Z. */
fun sectionKeyForName(displayName: String): Char {
    val first = displayName.firstOrNull() ?: return '#'
    val upper = first.uppercaseChar()
    return if (upper in 'A'..'Z') upper else '#'
}

/** One letter section of a contact list. */
data class ContactSection(val key: Char, val contacts: List<LinkzContact>)

/**
 * Groups contacts into A–Z sections by first letter of display name,
 * each section sorted by name; "#" sorts last.
 */
fun groupContactsBySection(contacts: List<LinkzContact>): List<ContactSection> {
    val sorted = contacts.sortedWith(
        compareBy({ it.displayName.lowercase() }, { it.id.lowercase() })
    )
    return sorted.groupBy { sectionKeyForName(it.displayName) }
        .map { (key, list) -> ContactSection(key, list) }
        .sortedWith(compareBy({ it.key == '#' }, { it.key }))
}

/**
 * Index-rail jump target for a tapped key: the first item of that
 * section, or the nearest later section for a letter with no section
 * (falling back to the last section); null when there is nowhere to go.
 * '↑' always jumps to the top; '☆' and '#' need an exact section.
 */
fun railTargetIndex(key: Char, sectionFirstIndex: Map<Char, Int>): Int? {
    if (key == '↑') return 0
    sectionFirstIndex[key]?.let { return it }
    if (key == '☆' || key == '#') return null
    // Nearest later letter section; fall back to the last section.
    val later = ('A'..'Z').firstOrNull { it > key && sectionFirstIndex.containsKey(it) }
    if (later != null) return sectionFirstIndex[later]
    val ordered = sectionFirstIndex.keys
        .filter { it != '☆' }
        .sortedWith(compareBy({ it == '#' }, { it }))
    return ordered.lastOrNull()?.let { sectionFirstIndex[it] }
}
