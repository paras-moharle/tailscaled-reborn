"""Stage only timestamp renewal from a protected, independently pinned floor."""
import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import subprocess


def renew(tool, feed, pin, key, out, now=None):
    raw = (feed / "floor.json").read_bytes()
    if hashlib.sha256(raw).hexdigest() != pin:
        raise ValueError("protected floor pin mismatch")
    floor = json.loads(raw)
    if floor["Qualification"]["Channel"] != "stable":
        raise ValueError("stable authorization required")
    stamp = (feed / "metadata/timestamp.json").read_bytes()
    if hashlib.sha256(stamp).hexdigest() != floor["TimestampHash"]:
        raise ValueError("timestamp mismatch")
    expires = datetime.fromisoformat(json.loads(stamp)["signed"]["expires"].replace("Z", "+00:00"))
    remaining = expires - (now or datetime.now(timezone.utc))
    if remaining <= timedelta(0):
        raise ValueError("expired timestamp requires operator recovery")
    if remaining > timedelta(days=7):
        return "current"
    for role in ("Snapshot", "Targets"):
        path = feed / "metadata" / f"{floor[role]}.{role.lower()}.json"
        body = path.read_bytes()
        if hashlib.sha256(body).hexdigest() != floor[role+"Hash"]:
            raise ValueError("metadata mismatch")
        deadline = datetime.fromisoformat(json.loads(body)["signed"]["expires"].replace("Z", "+00:00"))
        if deadline <= expires + timedelta(hours=1):
            raise ValueError("renew full authorization before expiry")
    # The pinned reader verifies all signatures, limits expiry to the existing
    # authorization and rejects any change other than the timestamp.
    subprocess.run([tool, "renew", feed, pin, key, out], check=True)
    return "staged"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("tool", "feed", "pin", "key", "out"):
        parser.add_argument(name, type=str if name == "pin" else Path)
    print(renew(**vars(parser.parse_args())))
