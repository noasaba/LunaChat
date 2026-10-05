# Deployment, failures, upgrade, and rollback

## Standalone Paper

Install `LunaChat.jar`, leave `integration.sharePass` empty, and explicitly
enable `accepts_external_messages` only on intended channel YAML entries.
Install one standalone LunaBridge consumer on that Paper.

## Velocity network

Install `LunaChat-Velocity.jar` on Velocity and set `sharePass` in
`plugins/lunachat/network.properties`. Put the same value in every Paper's
`integration.sharePass`. A non-empty passphrase automatically selects network
edge mode; Velocity assigns each Paper its registered-server identity during
the authenticated HELLO/READY exchange. No `role`, `serverId`, or Base64 key is
required. Install `LunaChat.jar` on each Paper and LunaBridge only on Velocity.

Use a unique passphrase of at least 12 characters. LunaChat derives the actual
256-bit key with PBKDF2-HMAC-SHA256. Legacy `sharedSecret` remains readable when
`sharePass` is blank; LunaChat never invents or logs a replacement secret.
Velocity `network.properties` is operator config at `config-version=2`.
Migration preserves comments and unknown keys, creates a versioned backup,
validates the complete result, and replaces the file atomically. Future config
versions fail closed.

Define channels once with the Velocity `/lcv` command before starting Papers:

```text
/lcv create global true
/lcv setup global
/lcv list
```

`channels.properties` is machine-managed state at data schema 2, not operator
config. Do not edit it by hand. Migration from v1 creates
`channels.properties.data-v1.bak` and writes atomically. The UUID is the stable
ChannelId and must not be regenerated for a rename.
Papers receive this catalog automatically; do not create or edit Paper
`channels/*.yml` for network channels. Configure LunaBridge Discord mappings
only on Velocity, against that ChannelId.

Do not combine standalone and network bridge modes. A bridge must check role and
capabilities and refuse to start on `NETWORK_EDGE`.

## Command and permission surfaces

Paper registers `/lunachat` (aliases `/ch`, `/lc`), `/tell` (aliases `/msg`,
`/message`, `/m`, `/t`), `/reply` (alias `/r`), and `/japanize` (alias `/jp`).
Velocity administration uses `/lcv` (compatibility aliases `/lcauthority` and
`/lca`) so it does not shadow Paper's `/lunachat` player commands. `/lcv reload`
re-reads live translation settings and the shared phrase file; network transport
changes still require a coordinated Velocity and Paper restart.
`lunachat-admin` is the documented op-default bypass while channel chat is
disabled; the granular `lunachat-admin.*` nodes remain unchanged.

## Failure signals

- LunaBridge/Discord down: LunaChat local and network chat are independent.
- A Paper server with no online player cannot carry plugin messages. Its status
  is `DEGRADED (AWAITING_PLAYER_CARRIER)`, not authority failure. After the
  first player joins, HELLO is sent immediately and the status becomes
  `AUTHORITY_CONNECTING`, then `READY (AUTHORITY_MEMBERSHIP_SYNCHRONIZED)`.
- Velocity/transport down or catalog mismatch: Paper local rendering continues;
  edge network status becomes `UNAVAILABLE`; cross-backend and integration work
  is not reported as success or delivered. Legacy same-name/different-ID Paper
  YAML is replaced in memory by the Velocity catalog on reconnect.
- Paper down: other backends and the Velocity API continue; its bounded outbox expires.
- Passphrase mismatch/tamper/protocol/session mismatch: warning plus session removal.
- Replay: debug/fine discard, session retained.
- Queue/dedup full: explicit `OVER_CAPACITY` or warning; no unbounded growth.
- Translation queue full: affected recipients still receive the original body immediately;
  this overload fallback can overtake earlier messages waiting for translation.
  If an outbound network publication bypasses the translation-order queue under
  saturation, it may overtake messages already waiting for translation; check
  the queue warning before investigating order.
- Observer failure: isolated and never fails chat delivery.

Monitor rejected frame counts, outbox-full warnings, API status/result codes,
and migration errors. Rotate a passphrase as a coordinated outage: stop edges,
replace Velocity and every Paper value, then restart Velocity before Papers.

## Upgrade and rollback

1. Back up every Paper plugin data directory and Velocity `plugins/lunachat`.
2. Check API, wire, config, and data schema release notes separately.
3. For wire-compatible updates, upgrade Velocity, then Papers, then the bridge.
4. For a wire break, stop network integrations and upgrade all LunaChat nodes
   before re-enabling the bridge; mixed versions intentionally reject frames.
5. Validate startup, role/capabilities, channel IDs, and a local message before
   enabling external publish.

Rollback by stopping the topology, restoring plugin jars and matching config/state
from the backups taken in step 1, then restarting Velocity first. For the first v0
to v1 Paper migration, `migration-backup-v0/channels` is the automatic source
for rollback; never copy it over live files while the server runs. A future
schema error requires the newer binary or an operator-approved full restore,
not a downgrade rewrite.
