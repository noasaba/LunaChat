# LunaChat 4 Integration API design

## Supported topology

Standalone uses `LunaBridge-Paper -> Bukkit ServicesManager -> LunaChat-Paper`.
Network mode uses `LunaBridge-Velocity -> LunaChatApiProvider -> LunaChat-Velocity`
and authenticated `lunachat:network_v17` frames between Velocity and every Paper.
A Paper configured as `network_edge` deliberately lacks observe/publish
capabilities, so a standalone bridge cannot start there.

| Module | Responsibility | Must not own |
| --- | --- | --- |
| `lunachat-api` | Immutable contracts, roles, capabilities, result codes | Bukkit, Velocity, JDA, crypto/wire types |
| `lunachat-core` | Bounded gateway, channel query, dedup, secure frames, retry state | Platform lifecycle and rendering |
| `lunachat-paper` | Existing chat semantics, final-content boundary, standalone authority, network edge | Discord/JDA and network authority |
| `lunachat-velocity` | Durable channel authority, authenticated routing, authority API/provider | Paper rendering and Discord tokens |
| `lunachat-api-testkit` | Reusable authority/edge contract tests | Product implementation |

The old `com.github.ucchyocean.lc` and `com.github.ucchyocean.lc3` APIs remain
present. The new API is additive under `com.github.ucchyocean.lunachat.api`.

## Acceptance contract

`AcceptedMessage` is emitted after LunaChat authorization, filtering,
Japanize/event transformation, and final string selection, immediately before
local rendering. It does not assert that all clients rendered the message.
`messageId` identifies one logical delivery and is stable across retries.
Observers run on a bounded, isolated executor; exceptions do not fail chat.
The authority keeps bounded receipts until `expiresAt + 5 minutes`. Receipt
capacity exhaustion rejects new admission rather than evicting live identities.

External publish commits only after a Paper has accepted the final content.
The provider identity is the idempotency key. A duplicate returns the first
logical UUID and never renders or notifies again. External origin metadata is
preserved across Paper and Velocity; a bridge must relay only `MINECRAFT`
origins to avoid Discord loops.

`observeAcceptedMessageContexts` is an additive observer for language-aware
bridges. It provides the accepted message together with the original source
language and immutable target-language variants. Wire 14 introduced carrying
these variants from Paper to the Velocity authority; older accepted-message
observers continue to receive the same message without needing to understand them.

API 1.4 adds `updateExternalTranslationDemand(integrationId, targetsByChannel)`.
Bridge consumers declare target languages for their mapped stable channel IDs.
LunaChat sends the aggregated demand to Paper over authenticated wire 17. The
map is replaced per integration ID; sending an empty map removes that
integration's demand. Older integrations can keep relaying accepted messages
without supplying this optional signal.

## Discovery and lifecycle

Paper registers `LunaChatIntegrationApi` with Bukkit `ServicesManager` after
channel initialization and unregisters it before shutdown. Velocity plugin ID
is `lunachat`; its plugin instance implements `LunaChatApiProvider`, and
`current()` is empty until `ProxyInitializeEvent` completes or after shutdown.
Consumers depend on `lunachat-api` as compile-only and must not shade another
copy of the API into the same runtime.

Minimal Paper consumer:

```java
RegisteredServiceProvider<LunaChatIntegrationApi> registration =
    Bukkit.getServicesManager().getRegistration(LunaChatIntegrationApi.class);
LunaChatIntegrationApi api = registration == null ? null : registration.getProvider();
if (api == null
        || !api.capabilities().contains(Capability.OBSERVE_ACCEPTED_MESSAGES)
        || !api.capabilities().contains(Capability.PUBLISH_EXTERNAL_MESSAGES)
        || api.runtimeRole() == RuntimeRole.NETWORK_EDGE) {
    throw new IllegalStateException("LunaChat authority is unavailable");
}
Subscription subscription = api.messages().observeAcceptedMessages(message -> {
    if (message.origin().kind() == OriginKind.MINECRAFT) relayToDiscord(message);
});
```

Minimal external publish:

```java
ExternalMessageRequest request = new ExternalMessageRequest(
    channelId,
    new ExternalMessageIdentity("lunabridge:discord", discordMessageId),
    new MessageAuthor.External("lunabridge:discord", discordUserId, displayName),
    content, Instant.now(), Duration.ofMinutes(5));
api.messages().publishExternal(request).thenAccept(result -> {
    if (result.retryable()) scheduleBoundedRetry(result.diagnosticCode());
});
```

Integrations that have no authoritative locale can reuse the API's local,
best-effort detector before publishing. It currently recognizes common English
and Japanese chat and returns empty for unsupported or ambiguous text; it does
not call Gemini or another provider:

```java
String sourceLanguage = SourceLanguageDetector.detect(content).orElse("");
api.messages().publishExternal(request, sourceLanguage);
```

An empty result preserves the existing untranslated behavior. Players' future
Minecraft-side message flows can call this same function rather than
reimplementing language detection in each adapter.

Close every `Subscription` during consumer disable. Never wait synchronously on
the returned stage from a Paper main thread or Velocity event thread.

## Channel identity and migration

Channel YAML schema 1 adds `channel_id` (canonical UUID), `schema_version`, and
`accepts_external_messages`. Startup first copies v0 files to
`migration-backup-v0/channels`, then writes the new values. Re-running preserves
the ID and backup. A future schema aborts plugin startup without rewriting data.
Names and aliases are display/lookup values only; integrations persist the ID.

Velocity owns `plugins/lunachat/channels.properties`.  It is the only channel
definition source in a network topology: each `channel.<uuid>.name`,
`.aliases`, and `.external` entry is distributed to every authenticated Paper
edge. Paper never proposes, creates, migrates, or writes channel YAML in this
mode. A Paper receives the catalog before it is eligible for network message
delivery and acknowledges the exact snapshot; mismatches fail closed.

Legacy Paper YAML is not a source in network mode. A same-name or alias entry
with a different legacy ID is replaced in memory by Velocity's canonical ID on
each catalog sync; no Paper YAML is rewritten. Standalone Paper keeps the
normal YAML-owned behavior.

LunaBridge in a network topology must run on Velocity and keep its Discord
mapping there, keyed by the authority ChannelId. LunaChat has no Discord/JDA
dependency and Paper-side mappings are not consulted in network mode.

## Current network semantics and limitations

Wire 16 routes accepted channel messages, external publishes, channel
membership changes, and per-player private messages through the Velocity
authority. Membership and channel join/policy state are persisted by Velocity
before a successful result is returned, then synchronized to the Paper edges.
Channel-specific moderator, ban, and mute policy is also authority-owned;
Paper-side policy commands direct operators to the proxy authority rather than
claiming a local change succeeded. Personal ignore and translation preferences
are a separate UUID-keyed Velocity store with acknowledged Paper application.

Online `/tell` and `/reply` work across Paper backends. Velocity resolves the
currently online, visible player and routes by UUID; the sender receives
success only after the target Paper confirms rendering. Offline private
messages and offline queues are unsupported. Reply targets are session state
and are cleared on logout or restart. Private messages are deliberately
excluded from the `AcceptedMessage` stream observed by LunaBridge, preventing
them from being relayed as public channel messages. Network operations fail
closed when the authority or target backend is unavailable.

These code paths have unit/protocol coverage, but their multi-process behavior
still requires the disposable Velocity + two-Paper E2E gate described in
`integration-tests/README.md`; do not infer that gate passed from unit tests.
