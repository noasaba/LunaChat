# Translation integration handoff (2026-10-03)

## Integrated state

Translation feature work was integrated on `c/translation-e2e-integration`, based
on master commit `54e7cac` (`Fix player directory freshness, final ACK retention
and shutdown admission`). The feature commits are `48667e6`, `63a944a`, and
`1bea975`. The product version is `4.0.23-SNAPSHOT`, API `1.1.0`, and LCN wire
protocol `9`. Paper and Velocity must be upgraded as a pair; wire 8 peers are
explicitly rejected by Velocity rather than silently mis-decoded.

The merge preserves the master-side gateway admission/shutdown, player-directory
freshness, final-ACK retention, and URL formatting fixes. The source-language
override such as `!en hello`, exact phrase file, cache, no-recipient short-circuit,
and recipient-locale translation are described in [chat-translation.md](chat-translation.md).

## Verification performed

`mvn -o -q clean verify` completed successfully on 2026-10-03. Surefire reports
show 167 tests, 0 failures, 0 errors, and 0 skipped. Coverage includes:

- no HTTP/provider call if the message has no translation recipients;
- custom exact phrase resolution before provider fallback;
- custom source-language prefix behavior and translation routing;
- URL, command, namespace, legacy color, and hex color token preservation;
- explicit rejection of a wire 8 plugin message on the wire 9 Velocity authority;
- existing cross-server directory delivery and API compatibility tests.

This is automated/unit-level verification, not a live Minecraft E2E. Per the
handoff scope, no `mc_server_test`, production server, or real Discord process was
operated, and no provider API key was used. A deployment owner should perform
the following manual checks in the test environment after installing both JARs:

1. Configure a file phrase (`source: en`, `text: hi`, `target: ja`,
   `translation: こんにちは`) and confirm it translates without a provider key.
2. With a Japanese-locale player and an English-locale player online, send
   `!en hello`; confirm the English source is shown to the English player and
   Japanese output to the Japanese player, with the prefix removed.
3. Repeat the same message and confirm it is served from the phrase/cache path.
4. Send a message with no eligible recipient and confirm provider usage/logs do
   not increase. Also test a normal Japanese message to validate locale routing.
5. Verify cross-server chat and private messages with Paper and Velocity both
   updated to wire 9; then check join, move, and quit visibility.

## Build artifacts

Artifacts from the successful verification are in this worktree:

- Paper: `lunachat-paper/target/LunaChat.jar` — SHA-256
  `9ac049e02a49581b9a8f274210a35225f3cbaedb8368786ec1d4eb5b68a1c248`
- Velocity: `lunachat-velocity/target/LunaChat-Velocity.jar` — SHA-256
  `5bbd03af03db40da9d1962b46d72c2003ff97859458de82ed7339af02363d83d`
- API: `lunachat-api/target/lunachat-api-1.1.0.jar` — SHA-256
  `852680ee13dc2e70dd315e153f5aec4ccac64ee27ba5088afe06fbfbf542ebc2`

Paper `plugin.yml` and Velocity `velocity-plugin.json` both report
`4.0.23-SNAPSHOT`. The API retains the original one-argument
`MessageGateway.publishExternal(ExternalMessageRequest)` abstract method; the
language-aware overload is a default method, preserving old implementations and
callers. LunaBridge beta.31's Discord connector calls the old one-argument
descriptor, so it remains binary-compatible. That connector does not provide a
source-language mapping, so its external messages remain untranslated until a
separate bridge change passes the source language.

These JARs are build outputs for the test owner; they have not been installed on
any server. No remote push was performed.
