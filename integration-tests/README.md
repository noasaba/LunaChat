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
