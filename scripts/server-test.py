#!/usr/bin/env python3
"""Runs the built plugin or mod on a real server against a local stand-in for the anx.run API.

    scripts/server-test.py <platform> <version> <jar> [--java /path/to/java]

platform: paper | folia | velocity | bungeecord | waterfall | fabric | neoforge
Checks pairing, telemetry, the ownership code in the server list, a vote reward, "anx reload", the removal of the code and a
clean log. Only the Python standard library is used. Server files come from their official sources; running a Minecraft server
means accepting the Minecraft EULA (https://aka.ms/MinecraftEULA).
"""
import argparse
import hashlib
import http.server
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


class Api:
    """What the agent sees of https://api.anx.run/v1."""

    def __init__(self):
        self.calls, self.telemetry, self.acks = [], [], []
        self.code, self.verified, self.lock = CODE, False, threading.Lock()
        api = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def answer(self):
                size = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(size) or b"{}")
                path = self.path.removeprefix("/v1/agents/")
                status, data = 200, {}
                with api.lock:
                    api.calls.append(path)
                    if path == "pair":
                        api.pairing, status = body, 201
                        data = {"agent_id": "agt_ci", "token": "1|ci-only", "network": "ci"}
                    elif self.headers.get("Authorization") != "Bearer 1|ci-only":
                        status = 401
                    elif path == "config":
                        data = {"agent_id": "agt_ci", "motd_proofs": [{"motd_code": api.code}] if api.code else [], "rewards": {"enabled": True}}
                    elif path == "heartbeat":
                        data = {"ok": True, "verified_endpoints": []}
                        if api.verified:
                            data["verified_endpoints"], api.code, api.verified = [1], None, False
                    elif path == "telemetry":
                        api.telemetry.append(body)
                        status = 202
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


def configure(platform, folder, port, api_port):
    """Server settings and the plugin's config.yml, as an owner would write them."""
    where = {"velocity": "plugins/anx-network-bridge", "fabric": "config/anx-network-bridge", "neoforge": "config/anx-network-bridge"}.get(platform, "plugins/ANXNetworkBridge")
    data = folder / where
    data.mkdir(parents=True)
    proxy = platform in PROXIES
    reward = {"velocity": "anx status", "bungeecord": "anx status", "waterfall": "anx status"}.get(platform, "say reward for {player} in {mode}")
    (data / "config.yml").write_text(
        f'anx:\n  api_url: "http://127.0.0.1:{api_port}/v1"\n  heartbeat_seconds: 15\n  telemetry_seconds: 15\n  rewards:\n    commands: ["{reward}"]\n'
        + ("modes:\n  lobby: [lobby]\n  survival: [survival]\n" if proxy else "modes:\n  survival: [local]\n"))
    if not proxy:
        (folder / "eula.txt").write_text("eula=true\n")
        (folder / "server.properties").write_text(
            f"server-ip=127.0.0.1\nserver-port={port}\nmotd=\\u00a7c{MOTD}\nonline-mode=false\nmax-players=37\nlevel-type=minecraft\\:flat\n"
            "view-distance=3\nsimulation-distance=3\nspawn-monsters=false\nspawn-animals=false\nspawn-npcs=false\ngenerate-structures=false\n")
        return data
    up, down = free_port(), free_port()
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
        self.process = subprocess.Popen(command, cwd=folder, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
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
    api, port, server = Api(), free_port(), None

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
        data = configure(a.platform, folder, port, api.port)
        server = Server(command, folder)
        wait("the server answers in the server list", lambda: MOTD in shown(), 240)
        wait("the plugin is loaded and says that it is not paired", lambda: server.logged("not paired yet"), 60)
        before = ping(port)["description"]
        server.type("anx pair ANX-AAAA-BBBB-CCCC")
        wait("paired from the console", lambda: server.logged("Paired as agt_ci"), 30)
        check("platform is reported", api.pairing["platform"] == {"waterfall": "bungeecord", "folia": "paper"}.get(a.platform, a.platform))
        check("the key is stored in agent.key", (data / "agent.key").read_text() == "1|ci-only")
        wait("the ownership code follows the owner's description", lambda: shown().endswith(f"{MOTD} {CODE}"), 30)
        wait("measurements arrive", lambda: len(api.telemetry) >= 2, 60)
        last = api.telemetry[-1]
        print(json.dumps(last))
        check("nobody is online, 37 places", last["network"]["online_unique"] == 0 and last["network"]["max_players"] == 37)
        modes = {m["id"]: m["status"] for m in last["modes"]}
        check("modes have the right state", modes == ({"lobby": "online", "survival": "offline"} if proxy else {"survival": "online"}))
        check("servers are reported by name", {s["name"]: s["online"] for s in last["servers"]} == ({"lobby": True, "survival": False} if proxy else {"local": True}))
        wait("a vote is rewarded and acknowledged", lambda: api.acks and (proxy or server.logged("reward for Ci_Player in survival")), 60)
        server.type("anx reload")
        wait("settings are reloaded", lambda: server.logged("config.yml reloaded."), 20)
        api.verified = True
        wait("the code disappears after the proof", lambda: CODE not in shown(), 40)
        check("the owner's description is back", ping(port)["description"] == before)
        server.type("anx status")
        wait("status is shown", lambda: server.logged("ANX Network Bridge ") and server.logged("Agent: agt_ci"), 20)
        server.type("end" if proxy and a.platform != "velocity" else "shutdown" if proxy else "stop")
        server.process.wait(90)
        bad = [line for line in server.lines if "run.anx" in line or "ANXNetworkBridge" in line and re.search(r"ERROR|SEVERE|Exception", line)]
        check("no errors of the plugin in the log", not bad)
        check("the key is not in the log", not server.logged("ci-only"))
        print(f"{name}: all checks passed")
    except (AssertionError, subprocess.SubprocessError, OSError) as e:
        if server and server.process.poll() is None:
            server.process.kill()
        lines = server.lines if server else []
        print("\n".join(lines))
        tail = [line for line in lines if re.search(r"ANX|anx|ERROR|SEVERE|Exception|Caused", line)][-12:] or lines[-12:]
        note = "\n".join([f"{name}: {e or type(e).__name__}", f"API calls: {api.calls[-8:]}", *(line[:300] for line in tail)])
        if os.environ.get("GITHUB_ACTIONS"):
            print("::error title=Server test::" + note.replace("%", "%25").replace("\n", "%0A"))
        else:
            print(note)
        sys.exit(1)
    finally:
        shutil.rmtree(folder, ignore_errors=True)


main()
