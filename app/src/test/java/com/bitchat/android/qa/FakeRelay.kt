package com.bitchat.android.qa

import java.security.MessageDigest

/**
 * In-memory fake Nostr relay for QA scenarios (docs/qa-harness.md).
 *
 * Delivers live to online subscribers whose filter matches, and
 * replays stored broadcast matches on reconnect (events a phone
 * already received are not redelivered).
 *
 * Retention is deliberately bounded — the 500-phone scale tests fan
 * out ~1000 DMs carrying ~187 KB roster snapshots each, and keeping
 * every payload OOM'd the CI test JVM (run 51175015990):
 *
 * - Broadcast events (group kind 1001, Moments kind 1042) are stored
 *   for reconnect replay; they are small (delta ~0.8 KB).
 * - DM events (kind [DM_KIND]) are deliver-and-drop: replay never
 *   redelivers DMs (that models the missed bundle/key DM push S3
 *   pull recovery exists for — a scenario tool, not a claim about
 *   real relay behaviour), so only lightweight [DmStat] metadata is
 *   kept for wire-size assertions. The one exception is small DMs
 *   (<= [DM_RETAIN_MAX_CHARS]: friend request/accept, PoP
 *   challenge/response, pull request/ack, bundle), retained so
 *   scenarios can redeliver a genuine DM (replay-rejection test).
 *   Snapshot DMs are far above the cap and never retained.
 */
const val DM_KIND: Int = 4

/** DMs at or below this content length are retained for redelivery. */
const val DM_RETAIN_MAX_CHARS: Int = 8192

data class RelayEvent(
    val id: String,
    val kind: Int,
    val authorPubkeyHex: String,
    val tags: Map<String, List<String>>,
    val content: String,
    val createdAtMs: Long
) {
    fun tag(name: String): String? = tags[name]?.firstOrNull()
}

/**
 * What the relay remembers about a DM after delivering it: content
 * head (enough for every DM prefix, longest is 31 chars) and exact
 * UTF-8 byte count, for fan-out / wire-size assertions without
 * retaining the payload.
 */
data class DmStat(val head: String, val bytes: Int)

/** Subscription filter: kinds + optional `#d` / `#p` tag values. */
data class RelayFilter(
    val kinds: Set<Int>,
    val dTag: String? = null,
    val pTag: String? = null
) {
    fun matches(event: RelayEvent): Boolean =
        event.kind in kinds &&
            (dTag == null || event.tag("d") == dTag) &&
            (pTag == null || event.tag("p") == pTag)
}

class FakeRelay {
    private val store = mutableListOf<RelayEvent>()
    private val subscribers = mutableListOf<FakePhone>()
    private val deliveredIds = mutableMapOf<String, MutableSet<String>>()
    private var counter = 0L

    /** Metadata for every DM ever published, in publish order. */
    val dmStats = mutableListOf<DmStat>()

    fun subscribe(phone: FakePhone) {
        if (phone !in subscribers) subscribers.add(phone)
    }

    /** Publish one event; returns it with its relay-assigned id. */
    fun publish(
        kind: Int,
        authorPubkeyHex: String,
        tags: Map<String, List<String>> = emptyMap(),
        content: String,
        createdAtMs: Long = System.currentTimeMillis()
    ): RelayEvent {
        counter++
        // Id uniqueness comes from the counter; hashing the full
        // content would churn ~187 KB per snapshot DM for nothing.
        val id = MessageDigest.getInstance("SHA-256")
            .digest("$counter|$kind|$authorPubkeyHex|${content.length}"
                .toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val event = RelayEvent(id, kind, authorPubkeyHex, tags, content, createdAtMs)
        val retained = kind != DM_KIND || content.length <= DM_RETAIN_MAX_CHARS
        if (kind == DM_KIND) {
            dmStats.add(
                DmStat(
                    head = content.take(48),
                    bytes = content.toByteArray(Charsets.UTF_8).size
                )
            )
        }
        if (retained) store.add(event)
        for (phone in subscribers.toList()) {
            if (phone.online && phone.filters.any { it.matches(event) }) {
                deliver(phone, event, track = retained)
            }
        }
        return event
    }

    /** Reconnect replay: stored broadcast matches not yet delivered. */
    fun replayTo(phone: FakePhone) {
        for (event in store.toList()) {
            if (event.kind == DM_KIND) continue // missed DM pushes stay missed
            if (phone.filters.any { it.matches(event) }) deliver(phone, event)
        }
    }

    /** Redeliver one stored event (duplicate-delivery scenarios). */
    fun redeliver(phone: FakePhone, event: RelayEvent) {
        phone.onRelayEvent(event)
    }

    /** Simulate a relay losing one stored event (retention/expiry). */
    fun forget(eventId: String) {
        store.removeAll { it.id == eventId }
    }

    /**
     * Retained events only: all broadcasts, plus DMs small enough to
     * retain. For DM counts / wire sizes use [dmStats] — snapshot DMs
     * are intentionally absent here.
     */
    fun events(kind: Int? = null): List<RelayEvent> =
        store.filter { kind == null || it.kind == kind }

    private fun deliver(phone: FakePhone, event: RelayEvent, track: Boolean = true) {
        if (track) {
            val seen = deliveredIds.getOrPut(phone.name) { mutableSetOf() }
            if (!seen.add(event.id)) return
        }
        phone.onRelayEvent(event)
    }
}
