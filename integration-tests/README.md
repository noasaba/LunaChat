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
Minecraft protocol clients to Velocity. Since those clients cannot execute
Paper player commands/chat as authenticated Bukkit `Player`s, the test invokes
the real Bukkit player paths through the test-only `LunaChatE2EDriver` plugin
over each isolated Paper server's loopback RCON port.

Use only a disposable two-Paper/one-Velocity test stack. Build the driver with:

```sh
mvn -o -f integration-tests/e2e-driver/pom.xml package
```

Install the resulting `integration-tests/e2e-driver/target/lunachat-e2e-driver-1.0.0.jar`
on both Paper test servers, and install the same freshly built LunaChat version
on Velocity and both Paper servers. Configure both Papers as `network_edge`
with the same test-only shared secret, then start all three servers. The
`LunaChatE2EDriver` command is `lce2e`; it is deliberately test-only and must
never be installed on production servers. Keep RCON bound to loopback and do
not commit or print mctest's `state.json`, which contains its RCON credentials.

Set `MC_TEST_STATE` to that isolated stack's `state.json`, `NODE_PATH` to the
directory containing `minecraft-protocol`, and `MC_PORT` to the Velocity host
port. Then run the first phase:

```sh
MC_TEST_STATE=/path/to/isolated/state.json \
NODE_PATH=/path/to/mctest/client/node_modules \
MC_PORT=28665 node integration-tests/network-ignore-e2e.js before-restart
```

After it reports `RESULT`, restart only the isolated Velocity process (leave
both Paper servers running), then run the same command with
`after-restart`. The test logs synthetic chat packets and fails on any missing
or unexpectedly visible marker. It also fails if a client errors or disconnects
during a phase, and verifies that visible marker messages arrive exactly once
after a settling interval. This prevents a disconnected client from being
mistaken for a successful ignore and catches duplicate delivery. `MC_HOST`,
`MC_VERSION`, and the three player names can be overridden with `MC_HOST`,
`MC_VERSION`, `MC_IGNORE_VIEWER`, `MC_IGNORE_SENDER`, and `MC_IGNORE_OBSERVER`
respectively. The test binds no additional service ports; it connects to Velocity
and the stack's loopback RCON ports.

## Automated player-translation network E2E

`network-translation-e2e.js` checks per-player language/enable settings across two Paper edges,
translated and fallback delivery exactly once, gray original text, and the exact click targets of
URLs in both translated and original text. It resets the synthetic players' translation
preferences when the run succeeds. It sends two offline-mode test clients and therefore requires an
isolated loopback-only stack with no existing players online; the script enforces both conditions
and requires the explicit `MC_E2E_ALLOW_EMPTY_LOOPBACK=1` opt-in.

Provide exact `hello` and `Visit https://example.org/?x=1&a=2&b=3#abc` phrase mappings so this
protocol/rendering test does not require an external translation API or credentials:

```sh
NODE_PATH=/path/to/minecraft-protocol/node_modules \
MC_HOST=127.0.0.1 \
MC_PORT=28577 \
MC_E2E_ALLOW_EMPTY_LOOPBACK=1 \
node integration-tests/network-translation-e2e.js
```

The script defaults to Minecraft 26.2 and test usernames `LCProbeJa26` and `LCProbeEn26`;
`MC_VERSION`, `MC_TRANSLATION_RECEIVER`, and `MC_TRANSLATION_SENDER` can override them.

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
