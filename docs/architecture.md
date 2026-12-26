# Architecture

`PaperBridge` is the only platform adapter. It reads game state through Paper, schedules main-platform operations,
answers server-list ping events and delegates protocol behavior to the vendored Core. Core owns pairing, HTTP, configuration,
telemetry shaping, MOTD proof state, Floodgate lookup, rewards, retry ordering and credential handling.

The adapter sends Core an aggregate `Stats` snapshot. Player UUIDs are used only in memory to ask Floodgate which connected
players are Bedrock users; telemetry construction discards identifiers. The local Paper server is represented as the
`local` backend; no server address is collected.

`core.lock` binds the vendored `core/src` tree to an immutable Core tag, commit and source hash. Both Gradle and CI reject a
changed tree. This keeps all platform implementations on one protocol implementation without a runtime repository.

## Keys, players and performance (1.2.0)

`Identity` makes the Ed25519 pair, `Agent` signs every request with it: installation, method, path, SHA-256 of the body, time, sequence, run
and nonce. Pairing is a challenge: anx.run sends a random text, the plugin returns its signature. A token of an older version is exchanged for
a key without a new code.

`Players` turns joins, leaves and moves into numbered events with a checksum of the list. `Performance` adds one point a minute; `Ticks` is the
only part that runs on the game thread, it stores one number per tick. Both queues are bounded, so a long outage costs little memory.
