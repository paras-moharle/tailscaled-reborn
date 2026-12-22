"""Check the complete Android port footprint before compilation."""
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]


def snapshot(root):
    result = {}
    for path in root.rglob("*"):
        name = path.relative_to(root)
        if ".git" in name.parts or path.is_dir():
            continue
        if path.is_symlink():
            result[str(name)] = "link:" + str(path.readlink())
        else:
            result[str(name)] = hashlib.sha256(path.read_bytes()).hexdigest()
    return result


def validate(before, after, expected):
    actual = {k for k in before.keys() | after.keys() if before.get(k) != after.get(k)}
    if actual != set(expected) or not actual <= after.keys():
        raise ValueError(f"Port drift. Review missing {sorted(set(expected)-actual)}, "
                         f"unexpected {sorted(actual-set(expected))}, deleted {sorted(actual-after.keys())}")
    return {k: after[k] for k in sorted(actual)}


def check(source, before):
    inventory = json.loads((ROOT/"builder/integrations.json").read_text())
    result = validate(before, snapshot(source), inventory["changed"])
    for path in inventory["inputs"]:
        result["reborn/"+path] = hashlib.sha256((ROOT/path).read_bytes()).hexdigest()
    for name in ("bridge", "update"):
        files = {str(p.relative_to(ROOT)) for p in (ROOT/"next/helper"/name).glob("*.go")
                 if not p.name.endswith("_test.go")}
        if files != {p for p in inventory["inputs"] if p.startswith("next/helper/"+name+"/")}:
            raise ValueError("Review new or removed "+name+" sources in integrations.json")
        if name == "bridge":
            for path in files:
                if result["cmd/tailscaled/rebornbridge/"+Path(path).name] != result["reborn/"+path]:
                    raise ValueError("Bridge copy mismatch "+path)
    return result


if __name__ == "__main__":
    root, output = map(Path, sys.argv[1:3])
    data = snapshot(root) if len(sys.argv) == 3 else check(root, json.loads(Path(sys.argv[3]).read_text()))
    output.write_text(json.dumps(data, sort_keys=True, indent=2)+"\n")
