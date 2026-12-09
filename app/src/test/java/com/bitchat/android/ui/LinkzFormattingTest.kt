package com.bitchat.android.ui

import com.bitchat.android.ui.linkz.ContactSection
import com.bitchat.android.ui.linkz.LinkzContact
import com.bitchat.android.ui.linkz.dedupeLinkzContacts
import com.bitchat.android.ui.linkz.formatChatTime
import com.bitchat.android.model.groupDefaultName
import com.bitchat.android.model.isDefaultGroupName
import com.bitchat.android.ui.linkz.groupContactsBySection
import com.bitchat.android.ui.linkz.railTargetIndex
import com.bitchat.android.ui.linkz.sectionKeyForName
import com.bitchat.android.ui.linkz.shortFingerprint
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkzFormattingTest {

    private fun millis(dateTime: LocalDateTime): Long =
        dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun chatTimeTodayShowsTime() {
        val now = LocalDateTime.of(2026, 10, 29, 14, 30)
        assertEquals("14:05", formatChatTime(millis(LocalDateTime.of(2026, 10, 29, 14, 5)), millis(now)))
    }

    @Test
    fun chatTimeYesterdayShowsYesterday() {
        val now = LocalDateTime.of(2026, 10, 29, 9, 0)
        assertEquals("Yesterday", formatChatTime(millis(LocalDateTime.of(2026, 10, 28, 20, 0)), millis(now)))
    }

    @Test
    fun chatTimeEarlierThisYearShowsMonthDay() {
        val now = LocalDateTime.of(2026, 10, 29, 9, 0)
        assertEquals("03/04", formatChatTime(millis(LocalDateTime.of(2026, 3, 4, 10, 0)), millis(now)))
    }

    @Test
    fun chatTimeLastYearShowsFullDate() {
        val now = LocalDateTime.of(2026, 10, 29, 9, 0)
        assertEquals("2025/12/31", formatChatTime(millis(LocalDateTime.of(2025, 12, 31, 10, 0)), millis(now)))
    }

    @Test
    fun contactsDedupeKeepsRichestAndSortsFavoritesFirst() {
        val contacts = listOf(
            LinkzContact(id = "peer-a", displayName = "Amy"),
            LinkzContact(id = "PEER-A", displayName = "Amy", isFavorite = true),
            LinkzContact(id = "peer-b", displayName = "Bo", isConnected = true),
            LinkzContact(id = "peer-c", displayName = "Cy")
        )
        val result = dedupeLinkzContacts(contacts)
        assertEquals(listOf("peer-a", "peer-b", "peer-c"), result.map { it.id })
        assertEquals(true, result[0].isFavorite)
        assertEquals(true, result[1].isConnected)
    }

    @Test
    fun contactsDedupeMergesContactFlags() {
        val contacts = listOf(
            LinkzContact(id = "peer-a", displayName = "Amy", fingerprint = "fp-a"),
            LinkzContact(
                id = "PEER-A",
                displayName = "Amy",
                isVerified = true,
                isBlocked = true,
                isMuted = true,
                peerID = "peer-a",
                conversationID = "peer-a"
            )
        )
        val result = dedupeLinkzContacts(contacts)
        assertEquals(1, result.size)
        assertEquals("fp-a", result[0].fingerprint)
        assertEquals(true, result[0].isVerified)
        assertEquals(true, result[0].isBlocked)
        assertEquals(true, result[0].isMuted)
        assertEquals("peer-a", result[0].conversationID)
    }

    @Test
    fun shortFingerprintTakesTwelveChars() {
        assertEquals("abcdef123456", shortFingerprint("abcdef1234567890"))
        assertEquals("", shortFingerprint(""))
    }

    @Test
    fun groupDefaultNameIsGroupChatWithCount() {
        assertEquals("Group Chat(2)", groupDefaultName(2))
        assertEquals("Group Chat(3)", groupDefaultName(3))
        assertEquals("Group Chat(500)", groupDefaultName(500))
    }

    @Test
    fun isDefaultGroupNameMatchesOnlyTheDefaultPattern() {
        assertTrue(isDefaultGroupName("Group Chat(2)"))
        assertTrue(isDefaultGroupName("Group Chat(500)"))
        assertFalse(isDefaultGroupName("Group Chat"))
        assertFalse(isDefaultGroupName("Amy, Bo"))
        assertFalse(isDefaultGroupName("Group Chat(2) "))
    }

    @Test
    fun sectionKeyIsFirstLetterUppercaseOrHash() {
        assertEquals('A', sectionKeyForName("Aaron"))
        assertEquals('A', sectionKeyForName("alice"))
        assertEquals('Z', sectionKeyForName("Zoe"))
        assertEquals('#', sectionKeyForName("3D"))
        assertEquals('#', sectionKeyForName("丁建仁"))
        assertEquals('#', sectionKeyForName(""))
    }

    @Test
    fun groupContactsBySectionSortsLettersThenHash() {
        val contacts = listOf(
            LinkzContact(id = "peer-c", displayName = "Cy"),
            LinkzContact(id = "peer-a2", displayName = "Aaron"),
            LinkzContact(id = "peer-h", displayName = "丁建仁"),
            LinkzContact(id = "peer-a1", displayName = "Amy"),
            LinkzContact(id = "peer-b", displayName = "Bo")
        )
        val sections = groupContactsBySection(contacts)
        assertEquals(
            listOf('A', 'B', 'C', '#'),
            sections.map { it.key }
        )
        assertEquals(
            listOf("Aaron", "Amy"),
            sections.first { it.key == 'A' }.contacts.map { it.displayName }
        )
        assertEquals(
            listOf("丁建仁"),
            sections.first { it.key == '#' }.contacts.map { it.displayName }
        )
        assertEquals(emptyList<ContactSection>(), groupContactsBySection(emptyList()))
    }

    @Test
    fun railTargetJumpsToExactSectionOrNearestLater() {
        val index = mapOf('☆' to 1, 'A' to 3, 'C' to 7, 'Z' to 12)
        assertEquals(0, railTargetIndex('↑', index))
        assertEquals(1, railTargetIndex('☆', index))
        assertEquals(7, railTargetIndex('C', index))
        // No 'B' section: nearest later section is 'C'.
        assertEquals(7, railTargetIndex('B', index))
        // No section at or after 'Z': falls back to the last section.
        assertEquals(3, railTargetIndex('Z', mapOf('A' to 3)))
        assertEquals(null, railTargetIndex('☆', mapOf('A' to 3)))
        assertEquals(null, railTargetIndex('#', mapOf('A' to 3)))
        assertEquals(null, railTargetIndex('M', emptyMap()))
        assertEquals(0, railTargetIndex('↑', emptyMap()))
    }
}
