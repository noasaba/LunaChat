# Optional chat translation

LunaChat provides optional per-recipient translation. In a Velocity network
(`network_authority` + `network_edge`), Velocity owns the provider, persistent
cache, language allowlist, rate limit, and executor. Paper's old
`translation.*` provider settings do not enable network translation. Follow
[`velocity-translation-migration.md`](velocity-translation-migration.md): set
`enabled=true` and the provider's `api-key` directly in Velocity's
`plugins/lunachat/translation.properties`. Restrict access to that file and do
not commit/share it. A disabled or unconfigured authority intentionally shows
the original text. `/lcv status` reports readiness and recent outcomes; `/lcv
reload` applies valid translation and phrase-file edits without a restart.

In standalone Paper mode, translation remains local to Paper and the Paper YAML
settings below apply. Translation is fail-open: provider errors, timeouts, rate
limits, unsupported locales, and overload leave the original body visible.

## Setup

For standalone Paper mode only, set `translation.enabled: true` in each Paper
`config.yml`, choose one provider, and configure its model/base URL as
applicable. API credentials are read from the configured environment-variable
name. They are never printed or included in provider error diagnostics. Startup
warnings name a missing environment variable or provider setting. A credential
present message means only that the configured environment variable is
non-empty; it does not validate the key or provider account. Runtime fallback
warnings identify the provider, model, and fallback status at most once per
minute per status. They never log chat content, credentials, or provider
response bodies. For example, a standalone Paper OpenAI-compatible endpoint
uses:

```yaml
translation:
  enabled: true
  external:
    enabled: true # attach one target-language variant for LunaBridge/Discord
    target-language: ja
  allowed-languages: [en, ja] # only configured languages are translated or offered by /lc locale
  provider: openai-compatible
  cache:
    enabled: true
    storage: sqlite # sqlite is local to each Paper; use mysql or mariadb to share a database
    maximum-size: 10000
    maximum-text-length: 128
    expire-after-days: 1 # -1 means no age or capacity eviction
    mysql:
      jdbc-url: jdbc:mariadb://db.example.net:3306/lunachat?sslMode=verify-full
      username: lunachat
      password-env: LUNACHAT_TRANSLATION_DB_PASSWORD
      table-name: lunachat_translation_cache
      pool-size: 8
  rate-limit:
    requests-per-minute: 30 # per Paper server; 0 disables the limit
  providers:
    openai-compatible:
      base-url: https://api.openai.com/v1
      api-key-env: OPENAI_API_KEY
      model: gpt-4o-mini
```

Available providers are `deepl`, `google`, `openai`, `gemini`, `deepseek`,
`ollama`, and `openai-compatible`. OpenAI, DeepSeek, and Ollama share one
OpenAI-compatible adapter. Ollama needs no API key. Google uses the Cloud
Translation Basic v2 API-key REST endpoint; service-account OAuth is not part
of this initial adapter. Gemini uses Google's `generateContent` API. Its
standalone Paper default model is `gemini-3.5-flash-lite`; the Velocity starter
config also selects `gemini-3.5-flash-lite`.
OpenAI chat-completion requests use `max_completion_tokens`, which supports
current reasoning models; DeepSeek and Ollama use `max_tokens`. Generic
OpenAI-compatible endpoints default to `max_tokens`; select
`translation.providers.openai-compatible.output-token-parameter` as
`max_completion_tokens` when required by the endpoint. The limit is controlled
by `translation.maximum-output-tokens` (default 512, bounded to 1..8192). This
limits generated output; input usage and provider-side billing are separate.
Existing configurations naming a retired `gemini-2.0-*` model are upgraded to
that default at runtime.
Gemini 3 models use minimal thinking for Flash-Lite and low thinking for other
models to reduce latency and token use. The adapter leaves temperature at the
model default, bounds generated output based on input length, and rejects
truncated or non-normal completions. Gemini requests plain-text output and
defensively extracts the `translated_text` value if a model still returns that
JSON wrapper; the changed prompt has its own cache version so old wrapped
results are not reused. OpenAI-compatible responses with a structured
`message.refusal` field are treated as provider failures and are not cached.
Providers that return a refusal as ordinary prose, an echo, or a fluent but
incorrect translation cannot be reliably recognized in general; matching the
same result twice is cache confirmation, not a quality guarantee. Standalone
Paper mode reads credentials from the configured environment variable.
Velocity network mode reads the selected
provider key directly from `translation.properties` (legacy `key-env` values
still work when `api-key` is blank). Protect the Velocity config file and do
not commit/share it. Keys are never written to logs.

For standalone Paper mode, the relevant Gemini configuration is:

```yaml
translation:
  enabled: true
  provider: gemini
  providers:
    gemini:
      api-key-env: GEMINI_API_KEY
      model: gemini-3.5-flash-lite
```

`GEMINI_API_KEY` must be present in the environment inherited by **each Paper
process** before it starts. In Velocity network mode, put the key value in
`providers.gemini.api-key` in Velocity's `translation.properties`. If that
setting is empty, provider requests will not be sent; messages remain original
except for any matching custom phrase mappings. A configured key is not
validated until a real translation request reaches Gemini.

An opt-in adapter-level live API check is available for maintainers with a
rotated test key. It makes one short request and verifies that a protected URL
survives; normal builds skip it and make no external request. Set
`GEMINI_API_KEY` in the Maven process environment and explicitly enable the
request. Set `LUNACHAT_GEMINI_MODEL` to test the same model as the running
Velocity provider:

```sh
LUNACHAT_GEMINI_LIVE_TEST=1 LUNACHAT_GEMINI_MODEL=gemini-3.5-flash-lite mvn -o -pl lunachat-paper -am \
  -Dtest=GeminiLiveApiIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

This validates the real Gemini API adapter only; it does not replace the
multi-process Paper/Velocity/LunaBridge E2E test.

The implementation uses JDK `HttpClient` and the Gson dependency already
shaded by LunaChat. The official provider SDKs and LangChain4j would add larger
transitive dependency sets/class-loader surface for this simple translate-text
operation; direct REST adapters keep Velocity free of translation libraries.

## Behavior and limits

- Only chat body text is submitted; formatting, names, channel labels, errors,
  system/join/quit messages, and Japanize supplemental lines are excluded.
- When one-line Japanize is enabled, translation mode sends the translated
  primary body separately and keeps the Japanize companion as its own
  untranslated supplementary line.
- A player's saved `/lc locale` choice, or their Minecraft client locale when
  unset, is the default language for both their outgoing messages and incoming
  translations. For each outgoing message, LunaChat also runs a local,
  deterministic detector: confident English/Japanese text can override that
  message's source language when the detected language is allowed, without
  changing the saved preference. Ambiguous, very short, unsupported, or
  disallowed text falls back to the player's default. This
  detector currently recognizes English and Japanese only; other configured
  languages use the default or an explicit `!<language>` message prefix. It
  does not call a translation provider to detect language.
- Players can use `/lc locale <language>` to set a BCP-47 locale (for example,
  `en` or `zh-Hant`). That selection is used both as the player's outgoing
  source language and as the target language for messages delivered to them.
  `/lc locale` shows the current choice and the configured allowed-language
  candidates. `/lc locale reset` returns to the current Minecraft client
  locale. Only languages in `translation.allowed-languages` (standalone) or
  Velocity's `allowed-languages` (network mode) are accepted or sent to a
  provider; if a client's source/target language is not allowed,
  translation is skipped. The defaults are English (`en`) and Japanese (`ja`).
  A base tag such as `ja` can select a single configured regional variant such
  as `ja-JP`; a generic tag is rejected when the allow-list contains conflicting
  script variants such as both `zh-Hans` and `zh-Hant`.
  Common additional BCP-47 candidates are `ko`, `zh-Hans`, `zh-Hant`, `fr`,
  `de`, `es`, `pt-BR`, and `ru`; actual language support depends on the chosen
  provider. Add only languages you intend to permit, since each distinct
  source/target pair can consume provider requests.
- `/lc translate off|on|status` controls whether that player receives automatic
  translations. It does not change the source language they announce to other
  players. Both locale and translation-enabled preferences are keyed by player
  UUID. In network mode they are stored by Velocity, shared by all Paper
  backends, and survive a Velocity restart. In standalone mode they remain in
  `plugins/LunaChat/translation-preferences.yml` and survive that Paper server's
  restart.
- Minecraft-to-Discord translation is separate from each player's incoming
  translation toggle. To send English Minecraft chat to LunaBridge as
  `English (Japanese)`, set `translation.enabled: true` and
  `translation.external.enabled: true` on the Paper servers, with `ja` included
  in `translation.allowed-languages`. The sender's selected/client locale is
  treated as the source language; when it is already Japanese, no provider call
  is made. LunaBridge `0.3.0-beta.37` or newer reports mapped Discord-channel
  demand through Integration API 1.4. Only demanded channels receive a Japanese
  variant, which travels with the accepted message to the Velocity authority.
  Older Bridge versions may read an existing variant, but do not register demand
  and therefore do not trigger external provider calls. Network mode uses the
  shared Velocity cache, phrasebook, and network-wide request limiter; standalone
  mode uses the Paper-local cache and limiter. Failures and rate limits leave
  the original intact. The feature is opt-in by
  default to avoid unexpected provider charges.
- A player may override the source language for one message with a valid
  BCP-47 tag permitted by the Paper `translation.allowed-languages` list, for
  example `!en hello` or `!pt-BR bom dia`. This applies to normal chat, the
  message body of `/tell` and `/reply`, and the message body supplied to `/lc join`.
  The prefix is consumed only when it is the first token, is followed by
  whitespace and a non-empty body, and its language is allowed; otherwise the
  override parser leaves the message unchanged. This keeps unconfigured
  prefixes such as `!tp ...` from being mistaken for translation directives,
  and text after a recognized prefix is not parsed again. Other existing chat
  handling, such as a configured `!` global-chat marker, still applies to
  unrecognized input. In network mode Velocity validates the source language
  again against its own `allowed-languages`; therefore keep the Paper and
  Velocity allow-lists aligned. A tag allowed by Velocity but not Paper is not
  consumed as a prefix. A recognized prefix is removed before delivery and
  translation, so `!en hello` is treated as English even when the player's
  Minecraft locale is Japanese. `!en` is recognized before the legacy `!`
  global-chat marker.
- Supported Minecraft locale mappings include `ja_jp`, `en_us`/`en_gb`,
  `ko_kr`, `zh_cn`/`zh_sg`, and `zh_tw`/`zh_hk`. Unsupported locales show the
  original. Same-language recipients do not invoke a provider.
- Successful translations are stored in `plugins/lunachat/translation-cache.db`
  (SQLite by default) on Velocity in network mode. Standalone Paper stores its
  own cache in `plugins/LunaChat/translation-cache.db`. Set
  `translation.cache.storage: mysql` or `mariadb` to use one shared
  MySQL-compatible database from all Paper backends; the bundled
  MariaDB Connector/J driver supports both MariaDB and MySQL, and its bounded
  connection pool reuses connections. Keep the password in the environment
  variable named by `translation.cache.mysql.password-env`, not in YAML or the
  JDBC URL; use `cache.mysql.password-env` in network mode. Remote databases
  should use TLS (for example, `sslMode=verify-full`)
  and a database user scoped to this cache table. LunaChat creates the table
  and performs additive schema migration automatically. The configured DB user
  needs `CREATE`, `ALTER`, `SELECT`, `INSERT`, `UPDATE`, and `DELETE` for the
  configured table. SQLite remains local to each Paper server and is not a
  cross-server cache. An exact normalized phrase is sent to the provider until the same
  successful translation has been returned twice; only then is it reused after
  Paper restarts. A different result resets confirmation to one, and provider
  errors/timeouts are never cached or counted. Existing cache rows are treated
  as one observation and revalidated once after upgrading. Matching is exact
  after normalization; there is no fuzzy/similarity reuse. The key
  includes normalized content, source/target language, provider, model, and
  prompt version. NFC, surrounding whitespace, and line endings are normalized;
  letter case, punctuation, and internal spaces are preserved. By default,
  entries are retranslated after one day from the successful translation;
  `translation.cache.expire-after-days: -1` in standalone mode, or
  `cache.expire-after-days=-1` on Velocity, disables age-based expiration. In
  network mode the in-memory result cache is disabled; SQLite/MySQL is the
  shared persistent cache. In standalone mode, a finite `maximum-size` also
  evicts the oldest in-memory/SQLite entries when full. Cache reads and writes
  run off the server thread. Network mode stops further paid calls if its
  required database becomes unavailable. Standalone mode can fall back to
  memory for that Paper session if persistent cache initialization fails.
- A successfully translated message is shown as `translated(original)`: the
  translation remains in the normal chat color, while the parentheses and
  original text are gray. If translation is skipped or falls back, only the
  original text is shown.
- Only bodies up to `translation.cache.maximum-text-length` Unicode code points
  in standalone mode or `cache.maximum-text-length` in network mode (128 by
  default) are cached. Longer bodies are still translated but never
  read from or written to the cache, which avoids accumulating unlikely exact
  matches when retention is unlimited.
- In standalone mode, `plugins/LunaChat/translation-phrases.yml` is an editable
  exact-phrase list checked before both the cache and provider. In network mode,
  phrase mappings are stored centrally by Velocity; import existing Paper YAML
  files with `/lc translation phrase import` as described in the migration guide.
  Add `source`, `text`, `target`,
  and `translation` rows there for common phrases (for example `en` / `hi` /
  `ja` / `こんにちは`) to avoid provider tokens entirely. Admins can also edit
  it in-game with `/lc translation phrase add <source> <target> <text...> --
  <translation...>`, `/lc translation phrase remove <source> <target> <text...>`,
  and `/lc translation phrase list [source] [target]` (permission:
  `lunachat-admin.translation`). Changes are saved immediately and take effect
  without a restart. In standalone mode the file remains local to each Paper
  server, so run the command on each backend or distribute the same file to all
  backends. Phrase matching is case-sensitive and normalized like the provider
  cache. Phrase entries are not stored in the translation DB; standalone file
  edits take effect after `/lc reload`.
- A network administrator can enable translation for all players with
  `/lc admin translate all on` (`lunachat-admin.translation`). Velocity saves
  the change with player preferences and immediately pushes updated settings to
  online users across backends; saved offline users are updated as well. Locale
  and ignore preferences are preserved. Paper and Velocity must both use wire
  17 for this operation.
- Administrators can inspect translation readiness with `/lcv status`
  on Velocity. It reports the selected provider/model, cache status, active
  timeout, sanitized provider failure codes, and counts by translation outcome
  without printing credentials, response bodies, or message text.
  `/lc admin translate status` on a networked Paper server directs operators to
  Velocity. In standalone mode it reports that Paper's local provider config
  and environment credential are present; that does not validate the remote
  API key.
- No provider request is made when there are no recipients, all recipients
  share the source language, or all required translations are already cached or
  match the custom phrase file. Repeated recipient target locales share the
  same in-flight/cache result.
- Defaults cap messages at 512 characters. Network mode uses a 4-second
  Velocity deadline (Paper's RPC fallback is 5 seconds); standalone mode uses
  its configured Paper timeout. The deadline covers executor wait, cache access,
  and provider wait. Expiration returns
  the original message even if a cache driver does not stop immediately. There are
  four workers/concurrent requests and a 128-job translation queue. Bounded recipient and
  external-message queues preserve order while capacity remains. When a
  recipient queue is full, including its original-text fallbacks, the affected
  recipient receives the newest original synchronously without adding another
  queue slot. This overflow fallback can appear before earlier messages waiting
  for translation; a rate-limited warning reports the cumulative fallback count.
  When the outbound translation-order queue is full, the message is published
  without translation immediately; it may overtake messages waiting for
  translation. Both cases warn instead of accumulating an unbounded backlog.
  `limits.requests-per-minute` in Velocity network mode defaults to 30 provider
  requests per minute across the whole network (`0` disables it). Standalone
  `translation.rate-limit.requests-per-minute` is per Paper server. The bucket
  counts cache misses after identical in-flight requests have been
  coalesced; the token bucket permits a burst up to the configured limit. On
  exhaustion, the message is delivered in its original language without
  waiting or retrying. The short circuit breaker also protects provider costs.
- The HTTP adapters use JDK HTTP. In network mode, provider SDKs/adapters run on
  Velocity. Source-language metadata remains part of the current wire protocol.
  Upgrade Paper and Velocity together (current network wire: 17).
- In standalone mode, external/Discord messages need the bridge to call
  `messages().publishExternal(request, sourceLanguage)` with a configured
  language; otherwise source language may be unknown. In network mode, Velocity
  detects common English/Japanese text when the Bridge omits a source language,
  while an explicit language takes precedence. Unsupported or ambiguous text
  stays original. Translation is performed through Velocity's shared provider,
  cache, and network-wide rate limit; Paper still decides each local recipient
  and renders their translated message. API acceptance does not wait for an
  external provider translation to finish; provider failures and limits leave
  the original visible, and LunaBridge should not retry an accepted post merely
  to recover a translation.
- Integration API `1.2.0` also exposes `SourceLanguageDetector.detect(text)`
  for bridges and future chat adapters that need local, reusable source
  language detection. It recognizes common English and Japanese text without
  sending content to a translation provider; unsupported or ambiguous input
  yields no source language and should be delivered unchanged. Language
  detection is deliberately separate from translation and does not spend
  provider tokens. The recognizer includes common informal English chat such
  as contractions and abbreviations; unsupported/ambiguous Latin text still
  remains unchanged rather than risking a wrong translation.
- Integration API `1.4.0` adds
  `MessageGateway.observeAcceptedMessageContexts(Consumer<AcceptedMessageContext>)`.
  The immutable context carries the accepted message, source language, and
  translated variants keyed by target BCP-47 language. LunaChat network wire 17
  transports variants from Paper through Velocity. LunaBridge
  `0.3.0-beta.36` or newer consumes them without making a second provider request; the
  original `AcceptedMessage` observer remains compatible.
- LunaBridge `0.3.0-beta.32` adds an optional
  `discord.channels.<channel-id>.source-language` mapping and passes it through
  `publishExternal(request, sourceLanguage)` on each attempt; the retry queue
  retains that value. The overload is part of Integration API `1.1.0`; the
  reusable local source detector is part of API `1.2.0`. In Velocity network
  mode, when Bridge uses the one-argument API, Velocity attempts common
  English/Japanese detection; ambiguous or unsupported text remains original.
  Standalone Paper mode needs explicit source-language metadata for external
  translation. When Bridge runs with API `1.0.0`, it falls back to the
  one-argument API and logs a warning. The Bridge's
  `external publish request` log records the configured language before method
  selection, so that line alone does not prove that API `1.1.0` was used.
  LunaChat's external idempotency receipts are in memory;
  same-process retries with the same identity are deduplicated, but after an
  authority restart a retried identity may be admitted again. Short exact-text
  retries can still hit the persistent translation cache, while longer-than-
  limit messages are deliberately translated again. The rate bucket is also
  process-local and is replenished on restart; use the provider account's own
  quota as a network-wide backstop.

Provider prompts treat chat as untrusted data. URLs, slash commands, namespaced
identifiers, and Minecraft legacy/hex color codes are temporarily protected and
must be restored exactly; otherwise the translation is discarded and the
original text is used. Messages containing only protected literals (such as a
URL, command, or namespaced identifier), punctuation, numbers, or symbols are
skipped before any provider request, including for API-published messages.
