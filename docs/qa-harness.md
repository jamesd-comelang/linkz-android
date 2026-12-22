# Automated QA harness (3 fake phones)

Shrinks the manual 3-phone install round to a smoke test. JVM unit
tests under `app/src/test/java/com/bitchat/android/qa/` simulate
Cruz (owner), Dave, and Anon over an in-memory fake relay, running
every CI via `testDebugUnitTest`.

- `FakeRelay` — event store, subscription filters (kind, `#d`, `#p`),
  live delivery to online phones, reconnect replay of broadcast
  events. DM events for an offline phone are not retained: that
  models the missed bundle/key DM push S3 pull recovery exists for.
  `forget(id)` models a relay losing a stored event.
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
