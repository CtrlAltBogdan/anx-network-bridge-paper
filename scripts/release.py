#!/usr/bin/env python3
"""Describes a build and registers it with ANX Shield of anx.run. Run by the release workflow only.

    scripts/release.py describe <platform> <jar> <folder>     writes anx-release.json: what this build is
    scripts/release.py register <folder>                      asks anx.run to sign it, writes anx-release.sig.json

There is no secret in this repository. GitHub signs a short-lived token for this very manifest (OpenID Connect), anx.run checks that it
comes from the release workflow of this repository and signs the manifest with its own key. A pull request or a fork cannot get such a token.
"""
import base64
import hashlib
import json
import os
import pathlib
import re
import sys
import time
import urllib.error
import urllib.request

API = "https://api.anx.run/v1/plugins/builds"


def describe(platform, jar, folder):
    jar, root = pathlib.Path(jar), pathlib.Path(__file__).resolve().parent.parent
    version = re.search(r"^version=(.+)$", (root / "gradle.properties").read_text(), re.M).group(1).strip()
    about = json.loads((root / "release.json").read_text(encoding="utf-8"))
    vendored = root / "core.lock"
    agent = next(root.glob("**/src/main/java/run/anx/bridge/Agent.java")).read_text(encoding="utf-8")
    core = re.search(r"^core\.tag=v(.+)$", vendored.read_text(), re.M).group(1).strip() if vendored.exists() else version
    data = jar.read_bytes()
    manifest = {
        "name": "anx-network-bridge", "platform": platform, "version": version, "core": core,
        "protocol": int(re.search(r"PROTOCOL = (\d+);", agent).group(1)), "java": about["java"], "minecraft": about["minecraft"],
        "level": about["level"], "channel": "pre" if "-" in version else "stable", "commit": os.environ["GITHUB_SHA"],
        "build": f"{os.environ['GITHUB_RUN_ID']}-{os.environ.get('GITHUB_RUN_ATTEMPT', '1')}",
        "file": {"name": jar.name, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}, "changes": about["changes"],
    }
    (pathlib.Path(folder) / "anx-release.json").write_text(json.dumps(manifest, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    print(json.dumps(manifest, ensure_ascii=False, indent=2))


def call(url, headers, data=None):
    request = urllib.request.Request(url, data=data, headers={"Accept": "application/json", "User-Agent": "anx-network-bridge-release/1.0", **headers})
    for attempt in range(5):
        try:
            with urllib.request.urlopen(request, timeout=30) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            text = e.read().decode(errors="replace")[:500]
            if e.code < 500 and e.code != 429:
                raise SystemExit(f"::error::{url.split('?')[0]} answered {e.code}: {text}")
            problem = f"{e.code} {text}"
        except OSError as e:
            problem = str(e)
        if attempt == 4:
            raise SystemExit(f"::error::no answer: {problem}")
        time.sleep(5 * 2 ** attempt)


def register(folder):
    folder = pathlib.Path(folder)
    manifest = (folder / "anx-release.json").read_bytes()
    file = json.loads(manifest)["file"]
    if hashlib.sha256((folder / file["name"]).read_bytes()).hexdigest() != file["sha256"]:
        raise SystemExit("::error::the jar is not the one that was described")
    audience = "anx-bridge:" + hashlib.sha256(manifest).hexdigest()
    token = call(os.environ["ACTIONS_ID_TOKEN_REQUEST_URL"] + "&audience=" + audience, {"Authorization": "bearer " + os.environ["ACTIONS_ID_TOKEN_REQUEST_TOKEN"]})["value"]
    print("::add-mask::" + token)
    answer = call(API, {"Authorization": "Bearer " + token, "Content-Type": "application/json"}, json.dumps({"manifest": base64.b64encode(manifest).decode()}).encode())["data"]
    (folder / "anx-release.sig.json").write_text(json.dumps({"key": answer["key"], "public_key": answer["public_key"], "signature": answer["signature"], "signed": "anx-release-v1\\n + anx-release.json", "algorithm": "Ed25519"}, indent=2) + "\n")
    print("Registered, signed with the key", answer["key"])


if len(sys.argv) == 5 and sys.argv[1] == "describe":
    describe(*sys.argv[2:])
elif len(sys.argv) == 3 and sys.argv[1] == "register":
    register(sys.argv[2])
else:
    raise SystemExit(__doc__)
