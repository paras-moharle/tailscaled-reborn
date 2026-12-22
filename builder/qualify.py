"""Record host evidence only after the candidate's regression gates succeed."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from builder.check_release import verify
from builder.integrations import ROOT


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def qualify(folder, engine, patch):
    meta = json.loads((folder/"latest.json").read_bytes())
    version = meta["version"]
    verify(folder, "v"+version)
    origin = json.loads((folder/"source.json").read_bytes())
    source = origin["Origin"]["Hash"]
    if (source != meta["gitCommit"] or sha(engine) != meta["binarySHA256"]
            or meta["longVersion"] != f"{version}-t{source[:9]}-reborn.r{patch}"):
        raise ValueError("wrong version, revision or engine")
    inputs = json.loads((folder/"integrations.json").read_bytes())
    inventory = json.loads((ROOT/"builder/integrations.json").read_bytes())
    if set(inputs) != set(inventory["changed"]) | {"reborn/"+i for i in inventory["inputs"]}:
        raise ValueError("incomplete integration footprint")
    for name in inventory["inputs"]:
        if inputs["reborn/"+name] != sha(ROOT/name):
            raise ValueError("changed build input "+name)
    env = dict(os.environ, REBORN_TEST_ENGINE=str(engine.resolve()),
               REBORN_TEST_VERSION=version, REBORN_UPSTREAM_COMMIT=source)
    commit = subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()
    if commit != env.get("GITHUB_SHA",commit):
        raise ValueError("checkout revision mismatch")
    base = json.loads((ROOT/"builder/fixtures/state-baseline.json").read_bytes())
    subprocess.run(["bash", ROOT/"builder/fixtures/check-state.sh", base["version"], base["gitCommit"],
                    version,source],check=True)
    deps = subprocess.check_output(["go","version","-m",engine])
    if b"vcs.revision=" in deps or b"-trimpath=true" not in deps or b"GOARCH=arm64" not in deps:
        raise ValueError("unexpected VCS, path or architecture in engine build")
    pin = json.loads((ROOT/"builder/dev-engine.json").read_bytes())
    if (version, int(patch)) == (pin["Version"], pin["Patch"]) and sha(engine) != pin["Digest"]:
        raise ValueError("reserved development identity, increment PATCH")
    deps = b"tailscaled-arm64: "+deps.split(b": ",1)[1]
    (folder/"dependencies.txt").write_bytes(deps)
    for args in (["mod","verify"],["test","-race","-count=1","./..."],["vet","./..."]):
        subprocess.run(["go",*args],env=env,cwd=ROOT/"next/helper",check=True)
    subprocess.run([sys.executable,"-B","-m","unittest","discover","-s","tests"],check=True)
    if sha(engine) != meta["binarySHA256"]:
        raise ValueError("engine changed during verification")
    evidence = dict(Version=version, Source=source, Reborn=commit, Patch=int(patch),
                    Digest=sha(engine), When=int(time.time()), Checks="race+vet+python+arm64+prefs-v2",
                    StateFrom=base["version"],StateCommit=base["gitCommit"],
                    Dependencies=sha(folder/"dependencies.txt"), Integrations=sha(folder/"integrations.json"),
                    ModuleSum=origin["Sum"], Toolchain=deps.splitlines()[0].decode().split()[-1],
                    Bundle=subprocess.check_output(["go","run","./cmd/publish","bundle"],
                                                   cwd=ROOT/"next/helper",text=True).strip())
    (folder/"evidence.json").write_text(json.dumps(evidence,sort_keys=True)+"\n")
    # A local fingerprint of the immutable release inputs. Keep the existing
    # strict signed evidence schema. Never use this sidecar for trust.
    identity = {key:evidence[key] for key in ("Version", "Source", "Reborn", "Patch",
        "Integrations", "Toolchain", "Dependencies", "ModuleSum", "Bundle", "Digest")}
    identity["Architecture"] = "android/arm64"
    (folder/"identity.json").write_text(json.dumps(identity, sort_keys=True)+"\n")
    print("Review evidence SHA256",sha(folder/"evidence.json"))


if __name__ == "__main__":
    qualify(Path(sys.argv[1]),Path(sys.argv[2]),sys.argv[3])
