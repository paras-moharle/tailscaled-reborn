"""Create a fixed installer inventory from the reviewed source checkout."""
import json
from pathlib import Path
import re
import sys

REPO = "paras-moharle/tailscaled-reborn"
# Matches the recovered ARM64 jq in the v1.0.39 full release.
JQ = "100d88b043eb9286eb71f1a28fd3f7f92adca98f78796af82a738c930e57f87b"


def unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate member")
    return result


def inventory(raw):
    data = json.loads(raw, object_pairs_hook=unique)
    version = data["version"]
    if not re.fullmatch(r"(?:0|[1-9][0-9]{0,5})(?:\.(?:0|[1-9][0-9]{0,5})){2}", version):
        raise ValueError("invalid version")
    if (data["repo"] != REPO or data["tag"] != f"v{version}-android"
            or data["assets"] != {"arm64": f"tailscale_{version}_arm64.tgz"}):
        raise ValueError("invalid asset")
    for key in ("archiveSHA256", "binarySHA256"):
        if not re.fullmatch("[0-9a-f]{64}", data[key]):
            raise ValueError("invalid digest")
    return " ".join([version, data["archiveSHA256"], data["binarySHA256"], JQ])


if __name__ == "__main__":
    print(inventory(Path(sys.argv[1]).read_text()))
