# Moving network translation to Velocity

Network mode now sends authenticated translation requests from Paper to Velocity.
Paper still determines the final Bukkit recipients and renders one message per
recipient; Velocity owns source detection, provider calls, rate limiting, language
allowlists, and the persistent result cache. Standalone Paper servers continue to
use their existing translation configuration.

## Upgrade sequence

1. Back up `plugins/LunaChat/config.yml`, `translation-phrases.yml`, and each
   existing Paper `translation-cache.db`. Keep a copy of any external cache DB.
2. Install the same new LunaChat build on Velocity and every Paper backend in one
   maintenance window. The network protocol is wire 17; wire 16 backends are
   intentionally rejected until upgraded.
3. Start Velocity once to create `plugins/lunachat/translation.properties`, then
   stop it and edit the file. Set the provider/model, `enabled=true`, allowed
   languages, limits, and cache backend. The starter config defaults to disabled.
4. Put the selected provider API key directly in Velocity's
   `translation.properties`, for example
   `providers.gemini.api-key=YOUR_GEMINI_API_KEY`. Restrict file permissions and
   never commit or share this file. Existing `key-env` entries remain supported
   as a compatibility fallback when the corresponding `api-key` is blank.
5. Check `/lcv status`. A Velocity administrator with `lunachat.admin` can
   reload live Velocity LunaChat settings in-game with `/lcv reload`. This
   reloads `translation.properties` (provider/model, API key, limits, cache/DB,
   and executor settings) and re-reads `translation-phrases.properties`; command
   output never prints credentials or phrase data. Invalid or unusable settings
   are rejected while the working runtime is kept. The command also validates
   `network.properties`. If its passphrase or fixed transport capacities have
   changed, reload is refused and a coordinated Velocity + all-Paper restart is
   required so authenticated sessions and bounded queues are rebuilt together.
   Channel catalog and membership files are durable authority state, not
   reloadable operator config. `/lcauthority` and `/lca` remain aliases. Paper's
   `/lc admin translate status` directs network administrators to Velocity.

Map the existing Paper YAML settings into the Velocity properties file as follows:

| Paper setting | Velocity setting |
| --- | --- |
| `translation.provider` | `provider` |
| `translation.providers.<provider>.model` | `model` (or `providers.<provider>.model`) |
| `translation.providers.<provider>.api-key-env` | `providers.<provider>.api-key` (paste the key value) |
| `translation.allowed-languages` | `allowed-languages` |
| `translation.timeout-millis` | `timeout-ms` |
| `translation.maximum-message-length` | `maximum-message-length` |
| `translation.maximum-output-tokens` | `maximum-output-tokens` |
| `translation.executor.*` | same suffix under `executor.*` |
| `translation.rate-limit.requests-per-minute` | `limits.requests-per-minute` |
| `translation.cache.maximum-text-length` | `cache.maximum-text-length` |
| `translation.cache.expire-after-days` | `cache.expire-after-days` |
| `translation.cache.storage` | `cache.storage` |
| `translation.cache.mysql.*` | `cache.mysql.*` (password stays in Velocity's named environment variable) |

For `openai-compatible` and Ollama, copy their base URL and model to
`providers.openai-compatible.*` and `providers.ollama.*`. In network mode,
external target languages come from LunaBridge's authenticated per-channel demand;
the old Paper `translation.external.*` target no longer selects the central
provider destination.

Example minimum settings:

```properties
enabled=true
provider=gemini
model=gemini-3.5-flash-lite
providers.gemini.api-key=YOUR_GEMINI_API_KEY
allowed-languages=en,ja
limits.requests-per-minute=30
cache.storage=sqlite
cache.sqlite.file=translation-cache.db
cache.expire-after-days=-1
cache.maximum-text-length=128
maximum-message-length=512
```

`timeout-ms` accepts `100..30000`. Increase it only when provider latency requires
it: chat may wait up to this deadline before falling back to the original text.

`cache.expire-after-days=-1` keeps successful short-text results indefinitely in
the Velocity database. The memory result-cache limit remains zero; only bounded
in-flight duplicate requests occupy temporary heap. This is persistent disk use,
so back up and monitor the SQLite file. `1..36500` sets an expiry in days. The
short-text limit avoids retaining long, unlikely-to-repeat messages. MariaDB and
MySQL may be selected with `cache.storage=mariadb` or `mysql`; put the JDBC URL,
username, table, and password environment-variable name in the config, with the
password value supplied only to Velocity's environment.

The MySQL/MariaDB cache password still uses `cache.mysql.password-env`; that
database credential is separate from translation-provider API keys.

## Migration behavior and safety

Earlier generated `translation.properties` files may still select
`gemini-2.5-flash`. If that model returns HTTP 404 for the configured key,
change `model` to `gemini-3.5-flash-lite` (or another model explicitly enabled
for that API key); model visibility in `models.list` alone does not guarantee
generation access. Existing operator-selected models are never overwritten.

- The old Paper provider settings are ignored for network-mode provider calls;
  remove the provider secrets from Paper's process environment after the cutover.
  They remain in use for `integration.role: standalone` installations.
- Existing Paper cache databases are not automatically merged. Preserve them as
  backups; the central Velocity cache starts cold. A cache entry is reused only
  after two matching successful provider results, so the first repeated messages
  can still call the provider before they are trusted.
- Existing `translation-phrases.yml` files are not auto-merged because different
  backends can contain conflicting rows. Run `/lc translation phrase import`
  once on each backend whose phrase file has entries. Entries are upserted into
  the single Velocity-owned `translation-phrases.properties`; chat lookups and
  later `/lc translation phrase add|remove|list` operations use that shared store.
  The command requires `lunachat-admin.translation`. Keep old YAML files as backups.
- On a cache database read/write failure, Velocity stops making subsequent paid
  provider requests and returns the original chat text. The request whose provider
  call already succeeded may still be shown translated, but the service reports
  the cache as unavailable in `/lcv status`; use `/lcv reload` after repairing DB
  access to clear the fail-closed state.
- Provider concurrency, queue length, request timeout, allowed targets, and the
  network-wide requests-per-minute bucket are bounded by the Velocity config.
  When a limit, timeout, provider failure, disabled preference, or unavailable
  authority blocks a translation, Paper displays the original once.
- Online locale is rechecked on Velocity when the RPC arrives and again when the
  result returns. If the recipient changed backend, locale, or translation setting
  during the request, the stale translation is discarded and the original remains.

## First verification

Use two test backends and test accounts with `allowed-languages=en,ja`. Check
`/lcv status` reports the active `timeoutMs` and safe `providerFailureCodes`
(for example `HTTP_403`, `HTTP_400_INVALID_ARGUMENT_BadRequest_FIELD_THINKING_LEVEL_REASON_API_KEY_INVALID`, `HTTP_429`,
`TIMEOUT`, or `NETWORK_IO`) alongside outcome counts. For Google-style API
errors, all recognized status, reason, detail-type, and request-field labels are
included; free-form response messages, credentials, and chat text are never
exposed. Then send one short
Japanese and one English message. Confirm
one display per recipient, no translation request for same-language recipients,
and matching output after a repeat. Stop the DB temporarily and confirm original
text is delivered and provider calls do not continue. For LunaBridge, enable the
existing external-translation demand for the mapped channel and verify the variant
appears in the accepted context; with no demand, no external translation RPC is
sent. Do not use a production API key for the first protocol test.
