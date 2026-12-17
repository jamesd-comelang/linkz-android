package com.bitchat.android.services

import com.bitchat.android.model.BitchatMessage

/**
 * Process-local receipt registry for private messages.
 *
 * Transcripts order by sender timestamp, not arrival: offline backfill
 * delivers old messages late and in relay-race order, and arrival order
 * scrambled history (2026-12-16). Peer clocks can differ, so the
 * ordering time clamps a future sender timestamp to receipt time plus
 * [FUTURE_SKEW_ALLOWANCE_MS]; arrival sequence breaks ties. The clamp
 * is ordering-only — the stored/displayed timestamp is never rewritten.
 * This registry follows the lifetime of [AppStateStore] and lets alias
 * merges reconstruct that order even when messages were initially
 * stored under different keys.
 */
internal object PrivateMessageArrivalOrder {
    private val sequenceByMessageID = mutableMapOf<String, Long>()
    private val receivedAtByMessageID = mutableMapOf<String, Long>()
    private var nextSequence = 0L

    fun record(messageID: String, receivedAt: Long = System.currentTimeMillis()) {
        synchronized(this) {
            if (messageID !in sequenceByMessageID) {
                sequenceByMessageID[messageID] = nextSequence++
                receivedAtByMessageID[messageID] = receivedAt
            }
        }
    }

    fun restore(
        persistedOrder: List<String>,
        liveMessageIDs: List<String>,
        persistedReceivedAt: Map<String, Long> = emptyMap(),
        persistedSequences: Map<String, Long> = emptyMap()
    ) {
        synchronized(this) {
            val previousSequences = sequenceByMessageID.toMap()
            val previousReceivedAt = receivedAtByMessageID.toMap()
            sequenceByMessageID.clear()
            receivedAtByMessageID.clear()
            nextSequence = (persistedSequences.values.maxOrNull() ?: -1L) + 1L
            (persistedOrder + liveMessageIDs).forEach { messageID ->
                if (messageID !in sequenceByMessageID) {
                    val sequence = persistedSequences[messageID]
                        ?: previousSequences[messageID]
                        ?: nextSequence++
                    sequenceByMessageID[messageID] = sequence
                    (persistedReceivedAt[messageID] ?: previousReceivedAt[messageID])?.let {
                        receivedAtByMessageID[messageID] = it
                    }
                }
            }
            nextSequence = maxOf(
                nextSequence,
                (sequenceByMessageID.values.maxOrNull() ?: -1L) + 1L
            )
        }
    }

    fun sequenceOf(messageID: String): Long? = synchronized(this) {
        sequenceByMessageID[messageID]
    }

    fun receivedAtOf(messageID: String): Long? = synchronized(this) {
        receivedAtByMessageID[messageID]
    }

    /**
     * Effective ordering time: sender timestamp, clamped so a peer
     * clock set far ahead cannot pin its messages at the end of the
     * transcript forever. 5 minutes covers ordinary clock drift and
     * timezone-free epoch disagreement; anything beyond is treated as
     * "just now" for ordering. Unknown receipt time (message never
     * recorded) falls back to the raw sender timestamp.
     */
    fun orderingTime(message: BitchatMessage): Long = synchronized(this) {
        val receivedAt = receivedAtByMessageID[message.id]
        if (receivedAt == null) {
            message.timestamp.time
        } else {
            minOf(message.timestamp.time, receivedAt + FUTURE_SKEW_ALLOWANCE_MS)
        }
    }

    /** Transcript order: clamped sent time, then arrival sequence, then id. */
    fun comparator(): Comparator<BitchatMessage> =
        compareBy<BitchatMessage> { orderingTime(it) }
            .thenBy { sequenceOf(it.id) ?: Long.MAX_VALUE }
            .thenBy { it.id }

    fun order(messages: List<BitchatMessage>): List<BitchatMessage> =
        if (messages.size < 2) messages else messages.sortedWith(comparator())

    const val FUTURE_SKEW_ALLOWANCE_MS: Long = 5L * 60L * 1_000L

    fun clear() {
        synchronized(this) {
            sequenceByMessageID.clear()
            receivedAtByMessageID.clear()
            nextSequence = 0L
        }
    }
}
