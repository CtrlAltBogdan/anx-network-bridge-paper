#!/usr/bin/env python3
"""Runs the built plugin or mod on a real server against a local stand-in for the anx.run API.

    scripts/server-test.py <platform> <version> <jar> [--java /path/to/java]

platform: paper | folia | velocity | bungeecord | waterfall | fabric | neoforge
Checks pairing with a key of the installation, signed messages, telemetry, the ownership code in the server list, a vote reward, a real
player who joins and leaves, the figures of ANX Performance, "anx reload", the removal of the code and a clean log. Only the Python standard library is used. Server files come from their official sources; running a Minecraft server
means accepting the Minecraft EULA (https://aka.ms/MinecraftEULA).
"""
import argparse
import base64
import hashlib
import http.server
import io
import json
import os
import pathlib
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import uuid
import zlib

PROXIES = ("velocity", "bungeecord", "waterfall")
MODS = ("fabric", "neoforge")
CODE = "anx-SERVERTEST01"
MOTD = "Own description"
AGENT = {"Accept": "*/*", "User-Agent": "anx-network-bridge-ci/1.0 (+https://anx.run)"}


def fetch(url, target=None, sha256=None):
    for attempt in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=AGENT), timeout=60) as r:
                data = r.read()
            break
        except OSError:
            if attempt == 3:
                raise
            time.sleep(3 * (attempt + 1))
    if sha256 and hashlib.sha256(data).hexdigest() != sha256:
        raise SystemExit(f"checksum mismatch: {url}")
    if target is None:
        return data
    target.write_bytes(data)
    return target


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def ed25519(public, signature, message):
    """Checks a signature with openssl, so the test needs nothing but the standard library."""
    with tempfile.TemporaryDirectory() as d:
        d = pathlib.Path(d)
        (d / "k").write_bytes(bytes.fromhex("302a300506032b6570032100") + base64.b64decode(public))
        (d / "s").write_bytes(base64.b64decode(signature))
        (d / "m").write_bytes(message.encode())
        return subprocess.run(["openssl", "pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", d / "k", "-rawin", "-in", d / "m", "-sigfile", d / "s"], capture_output=True).returncode == 0


class Api:
    """What the agent sees of https://api.anx.run/v1."""

    def __init__(self):
        self.calls, self.telemetry, self.acks, self.players, self.performance, self.beats, self.refused = [], [], [], [], [], [], []
        self.nonces, self.key = set(), None
        self.code, self.verified, self.lock = CODE, False, threading.Lock()
        api = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def answer(self):
                raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                body = json.loads(raw or b"{}")
                path = self.path.removeprefix("/v1/agents/")
                status, data = 200, {}
                with api.lock:
                    api.calls.append(path)
                    if path == "activate":
                        api.pairing, data = body, {"challenge": "0123456789abcdef0123456789abcdef", "nonce": "77"}
                    elif path.startswith("activate/"):
                        p = api.pairing
                        good = ed25519(p["public_key"], body["signature"], "\n".join(["anx-activation-v1", path[9:], "77", p["public_key"], p["platform"], p["version"]]))
                        status, api.key = 201 if good else 409, p["public_key"]
                        data = {"agent_id": "agt_ci", "installation": "ins_ci", "key_id": "ikey", "network": "ci"}
                    elif not api.signed(self, raw):
                        status = 401
                    elif path == "config":
                        data = {"agent_id": "agt_ci", "motd_proofs": [{"motd_code": api.code}] if api.code else [], "rewards": {"enabled": True}, "protocol": 4, "server_time": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                                "players": {"collect": True, "link": True}, "performance": {"collect": True, "categories": ["metrics", "game", "worlds", "extensions"]}}
                    elif path == "heartbeat":
                        api.beats.append(body)
                        data = {"ok": True, "verified_endpoints": []}
                        if api.verified:
                            data["verified_endpoints"], api.code, api.verified = [1], None, False
                    elif path == "telemetry":
                        api.telemetry.append(body)
                        status = 202
                    elif path == "players":
                        api.players.append(body)
                        status, data = 202, {"accepted": 1, "whole": False}
                    elif path == "performance":
                        api.performance.append(body)
                        status, data = 202, {"accepted": 1, "extensions": "x", "about": True}
                    elif path == "votes":
                        data = [] if api.acks else [{"vote_id": "6f1c0a52-2a8e-4c3e-9a51-0f1f2a3b4c5d", "nickname": "Ci_Player", "mode": "survival"}]
                    elif path.endswith("/ack"):
                        api.acks.append(path)
                out = json.dumps({"data": data, "message": "ci"}).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

            do_GET = do_POST = answer

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def signed(self, request, raw):
        h = {k: request.headers.get("X-Anx-" + k, "") for k in ("Key", "Time", "Sequence", "Boot", "Nonce", "Signature")}
        text = "\n".join(["anx-bridge-v1", "ins_ci", request.command, request.path, hashlib.sha256(raw).hexdigest(), h["Time"], h["Sequence"], h["Boot"], h["Nonce"]])
        good = h["Key"] == "ikey" and h["Nonce"] not in self.nonces and abs(time.time() - int(h["Time"] or 0)) < 120 and ed25519(self.key, h["Signature"], text)
        self.nonces.add(h["Nonce"])
        if not good:
            self.refused.append(request.path)
        return good

    def events(self):
        return [e for b in self.players for e in b.get("events", [])]

    def listed(self):
        return [p for b in self.players for p in b.get("whole", {}).get("players", [])]


# ---------------------------------------------------------------- server list ping

def varint(n):
    out = b""
    while True:
        b = n & 0x7F
        n >>= 7
        out += bytes([b | (0x80 if n else 0)])
        if not n:
            return out


def read_varint(f):
    n = shift = 0
    while True:
        b = f.read(1)
        if not b:
            raise OSError("connection closed")
        n |= (b[0] & 0x7F) << shift
        shift += 7
        if not b[0] & 0x80:
            return n


def ping(port):
    with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
        hello = varint(0) + varint(767) + varint(9) + b"127.0.0.1" + struct.pack(">H", port) + varint(1)
        s.sendall(varint(len(hello)) + hello + b"\x01\x00")
        f = s.makefile("rb")
        read_varint(f), read_varint(f)
        return json.loads(f.read(read_varint(f)))


def text(component):
    if isinstance(component, str):
        return component
    if isinstance(component, list):
        return "".join(map(text, component))
    return component.get("text", "") + "".join(map(text, component.get("extra", [])))


def backend(port):
    """A minimal game server behind the proxy: it only answers the server list ping."""
    def serve(c):
        with c:
            f = c.makefile("rb")
            f.read(read_varint(f))
            f.read(read_varint(f))
            body = json.dumps({"version": {"name": "CI", "protocol": 767}, "players": {"max": 10, "online": 0}, "description": {"text": "CI"}}).encode()
            packet = varint(0) + varint(len(body)) + body
            c.sendall(varint(len(packet)) + packet)
            try:
                size = read_varint(f)
                c.sendall(varint(size) + f.read(size))
            except OSError:
                pass

    s = socket.create_server(("127.0.0.1", port))

    def loop():
        while True:
            threading.Thread(target=lambda c=s.accept()[0]: quiet(serve, c), daemon=True).start()
    threading.Thread(target=loop, daemon=True).start()


def quiet(f, *a):
    try:
        f(*a)
    except OSError:
        pass


# ---------------------------------------------------------------- a player

class Player:
    """Joins an offline-mode server as the game does: login, configuration, then it only stands there until it leaves."""

    def __init__(self, port, name, asks):
        self.name, self.limit, self.stage, self.seen = name, None, "login", []
        self.id = uuid.UUID(bytes=hashlib.md5(("OfflinePlayer:" + name).encode()).digest(), version=3)
        protocol = ping(asks)["version"]["protocol"]  # a proxy repeats the version of whoever asks, so the game server is asked
        self.socket = socket.create_connection(("127.0.0.1", port), timeout=30)
        self.file = self.socket.makefile("rb")
        self.send(varint(0) + varint(protocol) + varint(9) + b"127.0.0.1" + struct.pack(">H", port) + varint(2))
        self.send(varint(0) + varint(len(name)) + name.encode() + self.id.bytes)
        threading.Thread(target=quiet, args=(self.read,), daemon=True).start()

    def send(self, packet):
        if self.limit is not None:
            packet = varint(0) + packet  # short ones are never compressed
        self.socket.sendall(varint(len(packet)) + packet)

    def read(self):
        while True:
            f = self.file
            size = read_varint(f)
            data = f.read(size)
            if self.limit is not None:
                b = io.BytesIO(data)
                full = read_varint(b)
                data = b.read() if full == 0 else zlib.decompress(b.read())
            b = io.BytesIO(data)
            kind = read_varint(b)
            if self.stage != "play":
                self.seen.append(f"{self.stage[:5]}:{kind}/{len(data)}")
            if self.stage == "login":
                if kind == 3:
                    self.limit = read_varint(b)
                elif kind == 2:
                    self.stage = "configuration"
                    self.send(varint(3))
                elif kind == 0:
                    self.stage = "refused: " + b.read()[:200].decode(errors="replace")
            elif self.stage == "configuration":
                if kind == 3:
                    self.send(varint(3))
                    self.stage = "play"
                elif b"minecraft\x04core" in data:  # its number has moved in Minecraft 26.4, its text has not
                    self.send(varint(7) + varint(0))  # knows no data packs: the server sends everything
                elif kind in (4, 5):
                    self.send(varint(kind) + b.read())  # keep-alive and ping: mod loaders wait for the answer
                elif kind == 19:
                    self.send(varint(9))
                elif kind == 2:
                    self.stage = "refused: " + b.read()[:200].decode(errors="replace")

    def leave(self):
        self.socket.shutdown(socket.SHUT_RDWR)
        self.socket.close()


# ---------------------------------------------------------------- servers

def papermc(project, version, folder):
    build = json.loads(fetch(f"https://fill.papermc.io/v3/projects/{project}/versions/{version}/builds/latest"))
    d = build["downloads"]["server:default"]
    print(f"{d['name']} ({build['channel']})")
    return fetch(d["url"], folder / "server.jar", d["checksums"]["sha256"])


def prepare(platform, version, folder, port, java):
    """Downloads the server and returns the command that starts it."""
    run = [java, "-Xmx1500m", "-Dcom.mojang.eula.agree=true"]
    if platform in ("paper", "folia"):
        papermc(platform, version, folder)
        return run + ["-jar", "server.jar", "--nogui"]
    if platform in ("velocity", "waterfall"):
        papermc(platform, version, folder)
        return run + ["-jar", "server.jar"]
    if platform == "bungeecord":
        fetch("https://github.com/SpigotMC/BungeeCord/releases/latest/download/BungeeCord.jar", folder / "server.jar")
        return run + ["-jar", "server.jar"]
    if platform == "fabric":
        meta = "https://meta.fabricmc.net/v2/versions"
        loader = json.loads(fetch(f"{meta}/loader/{version}"))[0]["loader"]["version"]
        installer = json.loads(fetch(f"{meta}/installer"))[0]["version"]
        fetch(f"{meta}/loader/{version}/{loader}/{installer}/server/jar", folder / "server.jar")
        listing = fetch("https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml").decode()
        found = [v for v in re.findall(r"<version>([^<]+)", listing) if v.endswith("+" + version)]
        newest = max(found, key=lambda v: [int(n) for n in v.split("+")[0].split(".")])
        fetch(f"https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/{newest}/fabric-api-{newest}.jar", folder / "mods/fabric-api.jar")
        print(f"Fabric Loader {loader}, Fabric API {newest}")
        return run + ["-jar", "server.jar", "--nogui"]
    base = f"https://maven.neoforged.net/releases/net/neoforged/neoforge/{version}/neoforge-{version}-installer.jar"
    fetch(base, folder / "installer.jar", fetch(base + ".sha256").decode().strip())
    subprocess.run([java, "-jar", "installer.jar", "--installServer", "."], cwd=folder, check=True, stdout=subprocess.DEVNULL)
    return run + [f"@{next(folder.glob('libraries/net/neoforged/neoforge/*/unix_args.txt')).relative_to(folder)}", "--nogui"]


def game_behind(folder, java):
    """A Paper server for the players of a proxy."""
    d = folder / "behind"
    d.mkdir()
    papermc("paper", "1.21.11", d)
    port = free_port()
    (d / "eula.txt").write_text("eula=true\n")
    (d / "server.properties").write_text(f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nwhite-list=false\nnetwork-compression-threshold=-1\nenforce-whitelist=false\nlevel-type=minecraft\\:flat\nview-distance=3\nsimulation-distance=3\ngenerate-structures=false\nspawn-monsters=false\n")
    return port, Server([java, "-Xmx1100m", "-Dcom.mojang.eula.agree=true", "-jar", "server.jar", "--nogui"], d)


def configure(platform, folder, port, api_port, up=None):
    """Server settings and the plugin's config.yml, as an owner would write them."""
    where = {"velocity": "plugins/anx-network-bridge", "fabric": "config/anx-network-bridge", "neoforge": "config/anx-network-bridge"}.get(platform, "plugins/ANXNetworkBridge")
    data = folder / where
    data.mkdir(parents=True)
    proxy = platform in PROXIES
    reward = {"velocity": "anx status", "bungeecord": "anx status", "waterfall": "anx status"}.get(platform, "say reward for {player} in {mode}")
    (data / "config.yml").write_text(
        f'anx:\n  language: en\n  api_url: "http://127.0.0.1:{api_port}/v1"\n  heartbeat_seconds: 15\n  telemetry_seconds: 15\n  players:\n    enabled: true\n  rewards:\n    commands: ["{reward}"]\n'
        + ("modes:\n  lobby: [lobby]\n  survival: [survival]\n" if proxy else "modes:\n  survival: [local]\n"))
    if not proxy:
        (folder / "eula.txt").write_text("eula=true\n")
        (folder / "server.properties").write_text(
            f"server-ip=127.0.0.1\nserver-port={port}\nmotd=\\u00a7c{MOTD}\nonline-mode=false\nwhite-list=false\nnetwork-compression-threshold=-1\nenforce-whitelist=false\nmax-players=37\nlevel-type=minecraft\\:flat\n"
            "view-distance=3\nsimulation-distance=3\nspawn-monsters=false\nspawn-animals=false\nspawn-npcs=false\ngenerate-structures=false\n")
        return data
    down = free_port()
    if up is None:
        up = free_port()
        backend(up)
    if platform == "velocity":
        (folder / "forwarding.secret").write_text("ci")
        (folder / "velocity.toml").write_text(
            f'config-version = "2.7"\nbind = "127.0.0.1:{port}"\nmotd = "<red>{MOTD}"\nshow-max-players = 37\nonline-mode = false\nforce-key-authentication = false\n'
            f'player-info-forwarding-mode = "NONE"\nforwarding-secret-file = "forwarding.secret"\n\n[servers]\nlobby = "127.0.0.1:{up}"\nsurvival = "127.0.0.1:{down}"\ntry = ["lobby"]\n\n[forced-hosts]\n')
    else:
        (folder / "config.yml").write_text(
            f"online_mode: false\nplayer_limit: 37\nstats: 00000000-0000-0000-0000-000000000000\nlisteners:\n- host: 127.0.0.1:{port}\n  motd: '&c{MOTD}'\n  max_players: 37\n  priorities: [lobby]\n"
            f"servers:\n  lobby: {{motd: up, address: '127.0.0.1:{up}', restricted: false}}\n  survival: {{motd: down, address: '127.0.0.1:{down}', restricted: false}}\n")
    return data


class Server:
    def __init__(self, command, folder):
        self.lines = []
        self.process = subprocess.Popen(command, cwd=folder, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", env={**os.environ, "LC_ALL": "C.UTF-8"})
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.process.stdout:
            self.lines.append(re.sub(r"\x1b\[[0-9;?]*[A-Za-z]", "", line).rstrip())

    def type(self, command):
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def logged(self, words):
        return any(words in line for line in list(self.lines))


def main():
    p = argparse.ArgumentParser()
    p.add_argument("platform", choices=("paper", "folia", *PROXIES, *MODS))
    p.add_argument("version")
    p.add_argument("jar", type=pathlib.Path)
    p.add_argument("--java", default="java")
    a = p.parse_args()
    proxy, name = a.platform in PROXIES, f"{a.platform} {a.version}"
    folder = pathlib.Path(tempfile.mkdtemp(prefix="anx-server-"))
    plugins = folder / ("mods" if a.platform in MODS else "plugins")
    plugins.mkdir()
    shutil.copy(a.jar, plugins / a.jar.name)
    api, port, server, behind, player = Api(), free_port(), None, None, None

    def wait(what, condition, seconds):
        end = time.time() + seconds
        while time.time() < end:
            if server.process.poll() is not None:
                raise AssertionError(f"{what}: the server has stopped")
            try:
                if condition():
                    print("ok:", what, flush=True)
                    return
            except (OSError, ValueError, KeyError, IndexError):
                pass
            time.sleep(0.5)
        raise AssertionError(what)

    def check(what, ok):
        if not ok:
            raise AssertionError(what)
        print("ok:", what, flush=True)

    def shown():
        return text(ping(port)["description"])

    try:
        command = prepare(a.platform, a.version, folder, port, a.java)
        up = None
        if proxy:
            up, behind = game_behind(folder, a.java)
        data = configure(a.platform, folder, port, api.port, up)
        server = Server(command, folder)
        wait("the server answers in the server list", lambda: MOTD in shown(), 240)
        wait("the plugin is loaded and says that it is not paired", lambda: server.logged("not paired yet"), 60)
        before = ping(port)["description"]
        server.type("anx pair ANX-AAAA-BBBB-CCCC")
        wait("paired from the console", lambda: server.logged("Paired as agt_ci"), 30)
        check("platform is reported", api.pairing["platform"] == {"waterfall": "bungeecord", "folia": "paper"}.get(a.platform, a.platform))
        key = json.loads((data / "identity.key").read_text())
        check("the key pair is stored in identity.key, readable by its owner only", key["public"] == api.key and (data / "identity.key").stat().st_mode & 0o77 == 0)
        wait("the ownership code follows the owner's description", lambda: shown().endswith(f"{MOTD} {CODE}"), 30)
        wait("measurements arrive", lambda: len(api.telemetry) >= 2, 60)
        if proxy:
            wait("the game server behind the proxy is up", lambda: any(s["name"] == "lobby" and s["online"] for s in api.telemetry[-1]["servers"]), 180)
        last = api.telemetry[-1]
        print(json.dumps(last))
        check("nobody is online, 37 places", last["network"]["online_unique"] == 0 and last["network"]["max_players"] == 37)
        modes = {m["id"]: m["status"] for m in last["modes"]}
        check("modes have the right state", modes == ({"lobby": "online", "survival": "offline"} if proxy else {"survival": "online"}))
        check("servers are reported by name", {s["name"]: s["online"] for s in last["servers"]} == ({"lobby": True, "survival": False} if proxy else {"local": True}))
        wait("a vote is rewarded and acknowledged", lambda: api.acks and (proxy or server.logged("reward for Ci_Player in survival")), 60)
        wait("the list of players begins empty", lambda: any("whole" in b for b in api.players) and not api.listed(), 60)
        player = Player(port, "Ci_Bot", up or port)
        wait("a player joins", lambda: player.stage == "play" or player.stage.startswith("refused"), 60)
        check("the game has let the player in: " + player.stage, player.stage == "play")
        wait("the join is told with the name and the place", lambda: any(e["e"] == "join" and e["n"] == "Ci_Bot" and e["u"] == str(player.id) and e.get("s") == ("lobby" if proxy else "local") for e in api.events()), 30)
        wait("the count knows the player", lambda: api.telemetry[-1]["network"]["online_unique"] == 1, 40)
        player.leave()
        wait("the leave is told", lambda: any(e["e"] == "quit" and e["u"] == str(player.id) for e in api.events()), 60)
        check("one visit is one join and one leave", [e["e"] for e in api.events() if e["e"] in ("join", "quit")] == ["join", "quit"])
        check("nothing but the agreed fields about a player", {k for e in api.events() for k in e} <= {"i", "e", "t", "u", "n", "b", "k", "w", "s", "m", "r", "v"})
        wait("figures of the server arrive", lambda: len(api.performance) >= 2, 150)
        about, point = api.performance[0]["about"], api.performance[-1]["points"][-1]
        print(json.dumps({"about": about, "point": point, "worlds": api.performance[0].get("worlds")}))
        check("Java, memory and processors are named", about["java"] and about["heap"] > 100 and about["cpus"] > 0 and point["heap"] > 0)
        if proxy:
            check("a proxy has no TPS, but knows its servers", "tps" not in point and point["backends"] == 2)
        elif a.platform == "folia":
            check("Folia has no common TPS and none is invented", "tps" not in point and about["regions"] is True)
        else:
            everything = [p for b in api.performance for p in b["points"]]
            check("ticks are measured", any(0 < p.get("tps", 0) <= 20 and p["mspt"] < 50 for p in everything) or all(p.get("players", 0) == 0 for p in everything))
            check("worlds are counted", len(api.performance[0]["worlds"]) >= 3 and all(w["chunks"] is not None for w in api.performance[0]["worlds"]))
        found = [e["name"] for b in api.performance for e in b.get("extensions", [])]
        check("the list of extensions has this one and was sent once: " + ", ".join(found[:8]), sum("ANX" in n for n in found) == 1)
        check("every request was signed and taken", not api.refused and len(api.nonces) > 10)
        server.type("anx reload")
        wait("settings are reloaded", lambda: server.logged("config.yml reloaded."), 20)
        api.verified = True
        wait("the code disappears after the proof", lambda: CODE not in shown(), 40)
        check("the owner's description is back", ping(port)["description"] == before)
        server.type("anx status")
        wait("status is shown", lambda: server.logged("ANX Network Bridge ") and server.logged("Agent: agt_ci") and server.logged("signed with the key of this installation"), 20)
        example = (data / "config.example.yml").read_text(encoding="utf-8")
        check("the sample describes every setting in both languages", example.count("# RU: ") == example.count("# EN: ") > 20)
        own = data / "config.yml"
        own.write_text(own.read_text(encoding="utf-8").replace("language: en", "language: ru"), encoding="utf-8")
        server.type("anx reload")
        wait("the owner switches to Russian", lambda: server.logged("config.yml перечитан."), 20)
        server.type("anx status")
        wait("status is shown in Russian", lambda: server.logged("Агент: agt_ci") and server.logged("подписаны ключом этой установки"), 20)
        server.type("end" if proxy and a.platform != "velocity" else "shutdown" if proxy else "stop")
        server.process.wait(90)
        bad = [line for line in server.lines if "run.anx" in line or "ANXNetworkBridge" in line and re.search(r"ERROR|SEVERE|Exception", line)]
        check("no errors of the plugin in the log", not bad)
        check("the key is not in the log", not server.logged(key["private"][:24]))
        print(f"{name}: all checks passed")
    except (AssertionError, subprocess.SubprocessError, OSError) as e:
        if server and server.process.poll() is None:
            server.process.kill()
        lines = server.lines if server else []
        print("\n".join(lines))
        tail = [line for line in lines if re.search(r"ANX|anx|ERROR|SEVERE|Exception|Caused", line)][-12:] or lines[-12:]
        note = "\n".join([f"{name}: {e or type(e).__name__}", f"API calls: {api.calls[-8:]}", f"The player saw: {player.seen[-40:]}" if player else "", *(line[:300] for line in tail)])
        if os.environ.get("GITHUB_ACTIONS"):
            print("::error title=Server test::" + note.replace("%", "%25").replace("\n", "%0A"))
        else:
            print(note)
        sys.exit(1)
    finally:
        if behind and behind.process.poll() is None:
            behind.process.kill()
            behind.process.wait(20)
        shutil.rmtree(folder, ignore_errors=True)


main()
