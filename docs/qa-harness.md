# Automated QA harness (3 fake phones)

Shrinks the manual 3-phone install round to a smoke test. JVM unit
tests under `app/src/test/java/com/bitchat/android/qa/` simulate
Cruz (owner), Dave, and Anon over an in-memory fake relay, running
every CI via `testDebugUnitTest`.

- `FakeRelay` — subscription filters (kind, `#d`, `#p`), live
  delivery to online phones, reconnect replay of broadcast events.
  DM events are deliver-and-drop (never replayed): that models the
  missed bundle/key DM push S3 pull recovery exists for, and keeps
  retention bounded — before snapshot Option A a 500-member
  snapshot DM was ~187 KB and a rotation fanned out ~1000 of them,
  which OOM'd the CI test JVM when every payload was stored
  (run 51175015990). The relay keeps only
  per-DM metadata (content head + exact byte count) for wire-size
  assertions, plus full copies of small DMs (friend/PoP/pull/bundle,
  <= 8 K chars) so scenarios can redeliver a genuine DM.
  `forget(id)` models a relay losing a stored broadcast event.
  Likewise `FakePhone` interns member identity strings from decoded
  snapshots, so 500 phones share one copy of each hex string instead
  of retaining 500 decoded rosters' worth of duplicates.
- `FakePhone` — synthetic identity (Nostr pubkey, Noise X25519,
  Ed25519 signing; generated per run) plus group / Moments /
  friend-exchange state. Protocol decisions call production code:
  `applyRosterDelta` / `applyRosterSnapshot`, `authorizeGroupPull`,
  `groupPullResponderOrder`, bundle/control signature verification,
  `GroupChat.sealEnvelope` / `openEnvelope`, roster hashing,
  `Moments.seal` / `open` / `canGrantKey` / `isBlockedRequester` /
  `diffManifest`, `IdentityProof` + `IdentityChallengeVerifier`,
  and the production wire codecs (bundle, control, pull, friend
  request/accept, PoP challenge/response, Moments key
  request/grant/republish).
- `QaScenarioTest` — one named test per manual QA script:
  S3 offline heal through 2 rotations + pull, removed-member pull
  denied, already-current ack; S4 remove/re-add deltas, duplicate
  no-op, wrong-hash rejection + snapshot heal; S5 friend exchange
  both directions, tampered PoP rejected, legacy request accepted,
  challenge replay rejected; Moments mutual grant, non-mutual /
  blocked / 不让他看 denial (old posts stay readable), like/comment
  under the commenter's key, delete tombstone, manifest diff +
  re-publish heal; group message round-trip and removed member
  locked out of the new epoch.

## Seams — what this does NOT cover (still manual / Mesh Lab)

- Android-coupled managers and handlers: `GroupKeyManager`,
  `MomentsManager`, `GroupMessageHandler`, DM handlers, storage,
  `ChatViewModel`, UI rendering. The harness re-implements their
  glue at the model level; a wiring bug there (wrong prefix check,
  missed trigger, storage round-trip) is not caught here.
- Real transport: gift-wrap (NIP-17/44) sealing, relay behaviour
  and retention, Tor, reconnect/backoff timing, BLE mesh.
- Sender resolution: production resolves a group sender from the
  event author via the roster; the harness tags the Noise identity
  the envelope AAD binds.
- Bootstrap: the first snapshot establishes a phone's record after
  owner-signature + roster-hash verification, mirroring
  `GroupKeyManager`; the exact production accept path is not run.
- Timing/rate limits: pull chain timeouts and cooldowns, Moments
  grant rate limiting, challenge TTL expiry (covered in
  `IdentityProofTest` / `GroupPullTest` at unit level).
- On-device rendering, Island/work-profile behaviour, notifications.

Manual round after this harness: install, open the group, open
Moments, send one message — a smoke test, not the full script.

## Scale tests (500 fake phones)

`QaScaleTest` builds a full 500-member group per test (synthetic
identities, same fake relay) and prints `[scale]` timings and wire
sizes to the test log:

- Cap: `GROUP_MAX_MEMBERS` is 500. Enforcement found by source
  inspection: `GroupKeyManager.addMember` rejects a new member at
  500 (re-adding a tombstone consumes no slot), but
  `GroupKeyManager.createGroup` checks only the minimum invitee
  count, and the receiver layer (`applyRosterDelta`) accepts an
  owner-signed 501-member roster — the test proves the receiver
  accepts it. Cap is owner-client politeness, not a protocol rule.
- Roster delta at 500: remove 1, delta applies on sampled members,
  roster hash matches the owner's. Wire sizes measured in-test
  (snapshot Option A): delta ~0.8 KB, bundle-only DM <2 KB, gzip
  bootstrap/pull snapshot DM ~50–160 KB (prefix + Base64url of the
  gzip wrapper). The single-copy snapshot still exceeds a 64 KB
  relay limit at 500 — chunking stays an S9 relay-matrix item.
- Key rotation at 500: removed member cannot read the new epoch,
  sampled members can. Fan-out measured in-test after Option A:
  498 bundle-only DMs, <1 MB total (was 996 DMs / ~93 MB when every
  member got bundle+snapshot). Real gift-wrap adds overhead.
- Missed delta at 500: bundle-only key lands, roster mismatch is
  flagged, pull from the owner (gzip snapshot) reconciles.
- Non-owner pull responder: relays its stored bundle-only payload
  (key advances, roster still behind); owner pull then heals.
- Bootstrap at 499→500: exactly one gzip snapshot DM (the added
  member), 498 bundle-only DMs to existing members.
- Threshold boundary: 100 members keeps the legacy
  bundle+snapshot push; 101 pushes bundle-only + delta.
- Offline heal: 50 members offline through a rotation, reconnect
  (delta replay heals roster, not key), pull heals all 50 to the
  current key.
- Broadcast: 1 message decrypts on all 500 phones.

Runtime: ~80 s for the original 5 scale tests standalone on a
1.5-CPU VM (9 scale tests now)
(group creation fan-out dominates, ~8 s per 500-group); CI runners
should be faster. If it ever slows CI materially, move
`QaScaleTest` to a nightly job rather than deleting it.

Scale seams, on top of the list above: 500 fake phones prove logic,
sizes, and lockout — not 500 real phones against real relays (rate
limits, Tor latency, gift-wrap size limits, snapshot acceptance by
relays all stay untested), and not succession order at scale (S6).
