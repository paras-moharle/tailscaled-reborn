"""Build a pinned test transport fixture. Never run the target executable."""
import hashlib
import gzip
import io
from pathlib import Path
import sys
import tarfile

from check_release import android_arm64


def package(engine, output):
    data = engine.read_bytes()
    required = (b"rebornbridge.ReadStatus", b"rebornbridge.preferences", b"rebornbridge.session",
                b"tailbridge/status/update.Main", b"rebornbridge.send", b"rebornbridge.publish")
    if len(data) < 64 or not android_arm64(data) or not all(name in data for name in required):
        raise ValueError("Expected integrated Android ARM64 multicall build")
    # Full and slim packages must reference identical compressed bytes.
    with output.open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as gz, tarfile.open(fileobj=gz, mode="w") as archive:
        info = tarfile.TarInfo("tailscaled")
        info.size = len(data)
        info.mode = 0o755
        archive.addfile(info, io.BytesIO(data))
    return hashlib.sha256(output.read_bytes()).hexdigest(), hashlib.sha256(data).hexdigest()


if __name__ == "__main__":
    print(*package(Path(sys.argv[1]), Path(sys.argv[2])))
