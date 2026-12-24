"""Verify the actual release DEX method table, including the JNI return type."""
import argparse
import re
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZipFile

parser = argparse.ArgumentParser()
parser.add_argument("--dexdump", required=True)
parser.add_argument("apks", type=Path, nargs="+")
args = parser.parse_args()
target = 'Lcom/jarvis/assistant/voice/Kokoro$ChunkCallback;'
signature = '([F)Ljava/lang/Integer;'


def check(apk):
    with ZipFile(apk) as package, tempfile.TemporaryDirectory() as directory:
        for dex in package.namelist():
            if not re.fullmatch(r'classes[0-9]*\.dex', dex):
                continue
            path = Path(directory) / 'classes.dex'
            path.write_bytes(package.read(dex))
            if target.encode() not in path.read_bytes():
                continue
            active = matched = False
            with subprocess.Popen([args.dexdump, str(path)], stdout=subprocess.PIPE, text=True,
                                  errors="replace") as proc:
                for line in proc.stdout:
                    if "Class descriptor" in line:
                        active = line.rstrip().endswith("'" + target + "'")
                        matched = False
                    elif active and line.strip().startswith("name "):
                        matched = line.rstrip().endswith("'invoke'")
                    elif active and matched and line.strip().startswith("type "):
                        if line.rstrip().endswith("'" + signature + "'"):
                            for _ in proc.stdout:
                                pass  # drain before checking exit status
                            if proc.wait() != 0:
                                raise RuntimeError("dexdump failed")
                            return True
                if proc.wait() != 0:
                    raise RuntimeError("dexdump failed")
    return False


for apk in args.apks:
    if not check(apk):
        raise SystemExit(f"{apk.name}: missing {target} invoke{signature}")
    print(f"{apk.name}: JNI callback OK")
