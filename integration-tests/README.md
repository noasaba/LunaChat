# Process integration tests

`mctest-smoke.sh` runs `mvn -o clean verify`, then performs a disposable Paper
26.2 startup test using the freshly built Paper JAR. It creates a unique mctest
directory and Compose project, chooses non-default free host ports, caps the
Paper heap at 512 MiB, verifies the service is ready and the expected LunaChat
version loaded, and purges only that test directory on exit. It never operates
on the default `.mctest` directory. Set `MCTEST_BIN`, `MCTEST_PORT`, or
`MCTEST_RCON_PORT` to override the runner or selected ports. Docker/OrbStack
must be running.

The network release gate uses mctest with `--velocity --paper 2`, places
`LunaChat-Velocity.jar` in the generated Velocity plugin directory, configures
both Paper nodes as `network_edge` with the generated shared secret, and then
restarts all three processes. The manual assertions are:

1. Velocity reports plugin `lunachat` 4.0 and both Papers report LunaChat 4.0.
2. Both edges reach `AUTHORITY_CONNECTED` after a player carrier connects.
3. A Paper-A channel message is rendered once on A and once on B.
4. Drop only its ACK and confirm retry has a new frame ID but B does not render twice.
5. Restart Velocity and confirm HELLO/READY reconnect and local Paper chat remains usable during the outage.
6. Publish one Discord-origin identity twice; the second result is `DUPLICATE` with the same logical UUID and no second display/observer event.
7. Tamper a frame and use a wrong secret; both are rejected without local-chat failure.
8. Move carriers between servers and repeat routing.

The current mctest CLI installs `--plugin` artifacts only into Paper, so the
Velocity JAR and network configuration steps still require explicit setup in
the generated test directory; the automated smoke gate does not claim to cover
that multi-process path. Do not edit `.mctest` files as product source; treat
them only as disposable test configuration. CI should automate the full network
gate when mctest exposes proxy plugin/configuration support. The 2026-08-25
local attempt resolved Paper 26.2 build 117 but could not start because the
OrbStack Docker socket was absent.

## Automated player-ignore network E2E

`network-ignore-e2e.js` verifies `/lunachat ignore`, cross-server private tells,
network chat filtering, unaffected recipients, unignore behavior, and
preference persistence across a Velocity restart. It connects three offline
Minecraft protocol clients to Velocity and sends commands/chat as those players,
exercising the same Paper player paths as actual users without RCON or a
test-only Paper driver.

Use only a disposable two-Paper/one-Velocity stack with both Paper edges
configured for the same test-only shared secret. The script refuses non-loopback
hosts, requires an explicit opt-in, and refuses to run while any player is
online. Set `NODE_PATH` to the directory containing `minecraft-protocol` and
`MC_PORT` to the Velocity host port. Then run the first phase:

```sh
NODE_PATH=/path/to/mctest/client/node_modules \
MC_HOST=127.0.0.1 \
MC_PORT=28577 \
MC_E2E_ALLOW_EMPTY_LOOPBACK=1 \
node integration-tests/network-ignore-e2e.js before-restart
```

After it reports `RESULT`, restart only the isolated Velocity process (leave
both Paper servers running), then run the same command with
`after-restart`. The test logs synthetic chat packets and fails on any missing
or unexpectedly visible marker. It also fails if a client errors or disconnects
during a phase and verifies that visible marker messages arrive exactly once
after a settling interval. `MC_HOST`, `MC_VERSION`, `MC_IGNORE_VIEWER`,
`MC_IGNORE_SENDER`, and `MC_IGNORE_OBSERVER` can override the defaults. The test
binds no additional service ports; it only connects to Velocity.

## Automated player-translation network E2E

`network-translation-e2e.js` checks per-player language/enable settings across two Paper edges,
per-message English/Japanese detection that disagrees with the sender's saved locale, cross-backend
tell translation, translated and fallback delivery exactly once, gray original text, and the exact
click targets of URLs in both translated and original text. It registers and removes shared Velocity
phrasebook entries through the in-game admin command, so no provider API key or paid request is needed. The
synthetic players need the `lunachat-admin.translation` permission for those commands. It resets
their translation preferences and removes the phrase entries in `finally` after both success and
failure. It sends two offline-mode test clients and therefore requires an isolated loopback-only
stack with no existing players online; the script enforces both conditions and requires the
explicit `MC_E2E_ALLOW_EMPTY_LOOPBACK=1` opt-in.
Any changed preferences are also reset in `finally` if an assertion fails. Set
`MC_E2E_FORCE_FAILURE_AFTER_PREFERENCES=1` to intentionally fail after preference changes and
verify that cleanup path; the process should exit nonzero after logging the reset confirmations.

Install matching-wire LunaChat Paper and Velocity JARs, enable network translation in Velocity's
`translation.properties`, and grant the two test users `lunachat-admin.translation`. The script
temporarily creates exact English/Japanese `hello`, `こんにちは`, and URL-containing phrase mappings,
so this protocol/rendering test does not require an external translation API or credentials:

```sh
NODE_PATH=/path/to/minecraft-protocol/node_modules \
MC_HOST=127.0.0.1 \
MC_PORT=28577 \
MC_E2E_ALLOW_EMPTY_LOOPBACK=1 \
node integration-tests/network-translation-e2e.js
```

The script defaults to Minecraft 26.2 and test usernames `LCProbeJa26` and `LCProbeEn26`;
`MC_VERSION`, `MC_TRANSLATION_RECEIVER`, and `MC_TRANSLATION_SENDER` can override them. Until the
client library publishes native 26.2 data, the script uses a test-only 26.1 chat-packet schema while
advertising protocol 776; this shim covers only the login/chat path. Other selected versions must be
listed by the installed `minecraft-protocol` package.

To exercise the actual Gemini API, use `network-gemini-e2e.js` on the same isolated stack after
setting `provider=gemini`, `enabled=true`, and `providers.gemini.key-env` in Velocity's
`plugins/lunachat/translation.properties`. Make the configured API-key environment variable
available to the Velocity process (not Paper). The test sends one short synthetic English sentence, then verifies
that the Japanese translation and gray original arrive exactly once. It refuses non-loopback hosts
and online players, and it does not print or persist the API key. Its `finally` cleanup also restores
changed preferences after assertion failures. `MC_E2E_FORCE_FAILURE_AFTER_PREFERENCES=1` exercises
that cleanup without making a provider request.

## Automated LunaBridge external-publish API E2E

`network-bridge-api-e2e.js` exercises the public Velocity `LunaChatApiProvider`
and `MessageGateway.publishExternal` path used by LunaBridge, without Discord
credentials or a production test mode. Its test-only Velocity plugin submits a
synthetic `lunabridge:discord` identity twice after the first acceptance; the
test requires `ACCEPTED`, then `DUPLICATE` with the same logical ID, and exactly
one copy of the marker on clients carried by different Paper edges.

The driver is part of the root Maven reactor and is not bundled into either
production LunaChat JAR. Install
`integration-tests/velocity-e2e-driver/target/LunaChat-Velocity-E2E-Driver.jar`
only on an isolated Velocity test proxy, alongside the matching LunaChat
Velocity and Paper JARs. Use a canonical channel ID whose `external` policy is
enabled (`/lca list` shows it). Keep one test client on each Paper server.

Run with the isolated proxy port and channel ID:

```sh
NODE_PATH=/path/to/mctest/client/node_modules \
MC_TEST_STATE=/path/to/isolated/.mctest/state.json \
MC_PORT=28665 \
MC_E2E_CHANNEL_ID=00000000-0000-0000-0000-000000000000 \
node integration-tests/network-bridge-api-e2e.js
```

For a manually managed disposable loopback stack (without an mctest `state.json`), set
`MC_E2E_ALLOW_EMPTY_LOOPBACK=1` and use that stack's external-enabled channel UUID and port. The
script refuses non-loopback hosts and any server that already has online players; it only logs in
two synthetic clients. For example, the isolated `mc_server_test` run may use its `global` channel
UUID and Velocity port `28577`.

The driver is intentionally unrestricted and must never be installed on a
production proxy. This verifies LunaBridge's API contract and network delivery,
but not Discord gateway connectivity or LunaBridge's retry scheduler; those
remain separate external integration checks.

`network-bridge-cold-backend-e2e.js` checks that an external API publish is
retained for a backend that has not established its Velocity catalog session
yet, then delivered once after that Paper backend's first player connects. It
requires the same isolated loopback stack and test-only Velocity driver. Before
running it, ensure the stack has no online users and restart Velocity to clear
its in-memory Paper sessions; leave Paper-2 running but empty. Do not connect the
observer until the script asks it to join. The publisher is the only player
when LunaBridge's API publish occurs. The script polls `/lunachat status` until
the required Paper edge reports a synchronized authority catalog.

```sh
NODE_PATH=/path/to/mctest/client/node_modules \
MC_HOST=127.0.0.1 \
MC_PORT=28577 \
MC_TEST_STATE=/path/to/isolated/.mctest/state.json \
MC_E2E_CHANNEL_ID=00000000-0000-0000-0000-000000000000 \
node integration-tests/network-bridge-cold-backend-e2e.js
```

## Automated tell-candidate presence E2E

`network-tell-completion-e2e.js` sends the Minecraft protocol's tab-completion
request through Velocity and checks that a logged-out name (seeded in Paper's
offline-player cache) is not suggested, the sender is excluded, a live player
is suggested, and that player's name disappears after logout. It requires one isolated loopback
Velocity + two-Paper stack, no existing players, and the explicit
`MC_E2E_ALLOW_EMPTY_LOOPBACK=1` opt-in. The test uses two offline synthetic
clients at a time (three total, including the offline-cache seed) and moves the
target with Velocity's `/server paper-2` command; never use it against a
production server.

```sh
NODE_PATH=/path/to/mctest/client/node_modules \
MC_HOST=127.0.0.1 \
MC_PORT=28577 \
MC_E2E_ALLOW_EMPTY_LOOPBACK=1 \
node integration-tests/network-tell-completion-e2e.js
```

## Ten-account network delivery E2E

`network-ten-player-e2e.js` logs in ten offline synthetic clients, puts five on
each Paper backend through Velocity, checks that both network edges report
`READY`, sends ten simultaneous messages, and requires every account to receive
each message exactly once without being disconnected. It also sends one
cross-backend `/tell ... !en ...` and verifies the control prefix is not shown.
The server must be a disposable loopback-only two-Paper/one-Velocity network
with a canonical global channel already created (`/lcv create global true`,
then `/lcv setup global`). It refuses non-loopback hosts, an online player, or
fewer than ten free slots. No translation provider or API key is used.

The optional 26.2 compatibility shim reuses Prismarine's 26.1 packet schema
while advertising protocol 776 if the installed `minecraft-data` package has
not published native 26.2 definitions yet. It is suitable for this login/chat
path smoke test, not a complete protocol-compatibility certification; remove
the shim once the client library supports 26.2 natively.

```sh
NODE_PATH=/path/to/mctest/client/node_modules \
MC_HOST=127.0.0.1 \
MC_PORT=38665 \
MC_E2E_ALLOW_EMPTY_LOOPBACK=1 \
node integration-tests/network-ten-player-e2e.js
```
