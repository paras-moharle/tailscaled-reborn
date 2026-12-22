"""CI artifact consistency check. This does not establish publisher trust."""
from hashlib import sha256
import json
from pathlib import Path
import re
import struct
import sys
import tarfile

if __package__:
    from .pins import unique
else:
    from pins import unique


def version(value):
    if not isinstance(value, str) or not re.fullmatch(r"(0|[1-9][0-9]{0,5})(\.(0|[1-9][0-9]{0,5})){2}", value):
        raise ValueError("invalid stable version")
    return tuple(map(int, value.split(".")))


def android_arm64(binary):
    if binary[:7] != b"\x7fELF\x02\x01\x01" or binary[16:20] != b"\x03\0\xb7\0":
        return False
    start = struct.unpack_from("<Q", binary, 32)[0]
    stride, count = struct.unpack_from("<HH", binary, 54)
    if start < 64 or stride != 56 or not 1 <= count <= 256 or start + stride*count > len(binary):
        return False
    interpreters = []
    executable = False
    for i in range(count):
        kind, flags, offset, _, _, length = struct.unpack_from("<IIQQQQ", binary, start + stride*i)
        if offset + length > len(binary):
            return False
        if kind == 3:
            interpreters.append(binary[offset:offset+length])
        if kind == 1 and flags & 1 and length:
            executable = True
    return executable and interpreters == [b"/system/bin/linker64\0"]


def verify(folder, tag, current=None):
    meta = json.loads((folder / "latest.json").read_bytes(), object_pairs_hook=unique)
    v = meta["version"]
    numeric = version(v)
    name = f"tailscale_{v}_arm64.tgz"
    if tag != "v" + v or meta["tag"] != tag + "-android" or meta["assets"] != {"arm64": name}:
        raise ValueError("release identity mismatch")
    if not re.fullmatch("[0-9a-f]{40}", meta["gitCommit"]):
        raise ValueError("missing upstream commit")
    if current is not None:
        prior = json.loads(current.read_bytes(), object_pairs_hook=unique)
        if numeric <= version(prior["version"]):
            raise ValueError("publication must advance stable version")
    if {p.name for p in folder.glob("*.tgz")} != {name}:
        raise ValueError("ambiguous release directory")
    archive = folder / name
    if archive.is_symlink() or not 0 < archive.stat().st_size <= 48 << 20:
        raise ValueError("invalid archive")
    digest = sha256(archive.read_bytes()).hexdigest()
    if meta["archiveSHA256"] != digest or (folder/"SHA256SUMS").read_bytes() != f"{digest}  {name}\n".encode():
        raise ValueError("archive digest or manifest mismatch")
    with tarfile.open(archive, "r:gz") as tar:
        first = tar.next()
        if (not first or first.name != "tailscaled" or not first.isfile() or first.issparse()
                or not 64 <= first.size <= 96 << 20 or not first.mode & 0o100):
            raise ValueError("unexpected executable entry")
        binary = tar.extractfile(first).read()
        if tar.next() is not None or sha256(binary).hexdigest() != meta["binarySHA256"]:
            raise ValueError("unexpected archive contents")
        if not android_arm64(binary):
            raise ValueError("expected Android arm64 PIE")


if __name__ == "__main__":
    verify(Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3]) if len(sys.argv) == 4 else None)
