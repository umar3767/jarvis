"""Assemble four externally signed APKs from GitHub blob IDs, without a Git commit."""
import hashlib
import json
import os
import re
import subprocess
from pathlib import Path

manifest = json.loads(os.environ["ASSETS"])
repo = os.environ["GITHUB_REPOSITORY"]
if manifest["commit"] != os.environ["GITHUB_SHA"]:
    raise SystemExit("Wrong source revision")
for flavor in ("Lite", "Full"):
    for abi in ("ARM64", "Universal"):
        name = f"JARVIS-{flavor}-{abi}.apk"
        entry = manifest[name]
        if not 1 <= len(entry["parts"]) <= 128:
            raise SystemExit("Invalid number of parts")
        digest = hashlib.sha256()
        with Path(name).open("xb") as out:
            for oid in entry["parts"]:
                if not re.fullmatch("[0-9a-f]{40}", oid):
                    raise SystemExit("Invalid blob identifier")
                chunk = subprocess.check_output([
                    "gh", "api", f"repos/{repo}/git/blobs/{oid}",
                    "-H", "Accept: application/vnd.github.raw+json",
                ])
                digest.update(chunk)
                out.write(chunk)
        if digest.hexdigest() != entry["sha256"]:
            raise SystemExit(f"Digest mismatch for {name}")
        print(name, digest.hexdigest())
