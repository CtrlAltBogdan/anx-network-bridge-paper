# ANX Network Bridge for Paper

English · [Русский](README_RU.md)

The official [anx.run](https://anx.run) agent for Paper. It reports how many people play, shows temporary ownership codes in the
server list, counts Bedrock players through Floodgate and can give out rewards for votes.

## Requirements

- Paper or Folia 1.21.4 or newer, or a compatible fork
- Java 21, or Java 25 for Minecraft 26
- A pairing code from your server or network page on anx.run

Every build runs on real servers in GitHub Actions: Paper 1.21.4, 1.21.11, 26.4.1 and Folia 1.21.11, 26.3.

## Install

1. Download `anx-network-bridge-paper-1.3.0.jar` and its `.sha256` file from the latest [release](https://github.com/CtrlAltBogdan/anx-network-bridge-paper/releases/latest).
2. Verify it with `sha256sum -c anx-network-bridge-paper-1.3.0.jar.sha256`.
3. Copy the jar to the `plugins/` directory of the server and restart it.
4. Run `anx pair <code>` in the console. The key is written to `plugins/ANXNetworkBridge/identity.key`.
5. Review `plugins/ANXNetworkBridge/config.yml`. The whole server is one mode called `local`: to report it, write `survival: [local]` under `modes` with your own mode id. Then run `anx reload`.

Do not publish `identity.key`: it is the private key of this installation. Nicknames are received only for
vote rewards and are used in the commands that you write in `config.yml`.

### Update from 1.0.0 and 1.1.0

Replace the jar and restart. `config.yml` stays as it is and there is no need to pair again: the plugin gets a key of its own by itself and
removes the old `agent.key` after the first signed message.

## What is sent

| Part | What | Default |
|---|---|---|
| Counts | How many people play, by mode and server | on |
| `performance` | TPS, length of ticks, memory, processor, worlds, chunks, entities, the list of plugins. Only you and your team see it on anx.run | on |
| `players` | Names, ids, skins, the time of joining and leaving | off, also has to be switched on on anx.run |

Never sent: passwords, tokens, settings files, chat, commands, positions, inventories, IP addresses of players, variables of the
environment and private keys. If you switch `players` on, tell your players: [anx.run/guides/players-privacy](https://anx.run/guides/players-privacy).

Every message is signed with the key of this installation. A signature shows who has sent a message and that nobody has changed it. It
does not prove that the numbers are true: the server belongs to its owner, so anx.run compares them with its own checks.

## Confirm ownership

anx.run asks you to prove that an address is yours. After `anx pair <code>` the plugin adds a short code to the description in the
server list; anx.run sees it there, and the plugin removes it again. Your own MOTD is not changed.

A code from the page of a single server gives the plugin a key for this check only: it sends no measurements and expires about a
day after the check. To send statistics, pair with a code from the network settings.

## Commands

| Command | What it does |
|---|---|
| `anx status` | Shows the connection, the queue and the last error |
| `anx pair <code>` | Pairs with anx.run or replaces the key |
| `anx reload` | Applies `config.yml` without a restart |
| `anx update` | Tells whether there is a newer version. Installs nothing |
| `anx rotate` | Changes the key of this installation, for example after a leaked backup |
| `/anxlink <code>` | For players: the own statistics in an account of anx.run |

Permission: `anx.admin`; `/anxlink` is open to everybody.

## Language of the messages

The plugin writes to the console and answers players in Russian or in English. The owner chooses: `anx.language: ru` or `anx.language: en` in
`config.yml`, then `anx reload`. Without that line it is Russian.

Every setting in `config.yml` is described in both languages. An existing file is never changed, so after an update the complete sample with
its descriptions lies next to it: `config.example.yml`.

A console that cannot show Cyrillic letters gets English, players are still answered in the chosen language. To see Russian in the console,
start Java with `-Dstdout.encoding=UTF-8` or set `LANG=C.UTF-8`.

## Vote rewards

Switch rewards on for this agent on anx.run and write console commands to `rewards.commands`. `{player}` is the nickname and `{mode}`
the mode of the agent. Spaces in a nickname become `_`, as in Floodgate. Every vote is rewarded once, also after a lost connection.

When anx.run cannot be reached, the 10 latest measurements (at most four minutes old) are kept and sent later in order.

## Build and test

```sh
./gradlew clean build
scripts/server-test.py paper 1.21.4 build/libs/anx-network-bridge-paper-1.3.0.jar
```

The build treats warnings as errors, runs the self-test of the core, checks the core lock and inspects the jar. The second command
runs the jar on a real server; GitHub Actions do the same before every release. The core version is recorded in `core.lock`; update
it only with `scripts/update-core.sh vX.Y.Z` and commit `core/` together with the lock.

## Support and security

Use GitHub Issues for reproducible bugs. Report vulnerabilities privately as described in [SECURITY.md](SECURITY.md).

## License

MIT. See [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md).
