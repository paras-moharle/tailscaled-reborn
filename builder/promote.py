"""Offline operator tooling. Never execute a candidate or push a ref."""
import argparse
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


def read(path):
    return json.loads(path.read_bytes())


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def plan(candidate, channel, serial, revision, predecessors, days, timestamp_days=None):
    evidence = candidate/"evidence.json"
    e = read(evidence)
    if channel not in ("canary", "stable") or not 1 <= days <= 30:
        raise ValueError("channel or expiry")
    short = {}
    if timestamp_days is not None:
        if channel != "stable" or not 1 <= timestamp_days < days:
            raise ValueError("timestamp must be shorter than stable authorization")
        short["TimestampExpires"] = (datetime.now(timezone.utc)+timedelta(days=timestamp_days)).isoformat()
    return dict(short, **{k:e[k] for k in ("Version","Digest","Bundle","Reborn","Source","Patch")},
                Evidence=digest(evidence), Channel=channel, Serial=serial, Revision=revision,
                From=predecessors or None,
                Expires=(datetime.now(timezone.utc)+timedelta(days=days)).isoformat())


def stage(tool, floor, keys, candidate, approval, pin, canary, out):
    # The output is a delta for the matching channel. Its parent must be
    # private operator storage. Nothing is exposed on failed verification.
    if out.exists() or out.is_symlink() or digest(approval) != pin:
        raise ValueError("output exists or plan approval mismatch")
    p = read(approval)
    with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
        delta = Path(tmp)/"delta"
        subprocess.run([tool,"export",floor,keys,candidate,approval,pin,canary,delta],check=True)
        receipt = f"engine-v{p['Version']}-r{p['Patch']}"
        records = delta/"records"
        records.mkdir()
        (records/(receipt+".json")).write_text(json.dumps(
            {k:p[k] for k in ("Version","Digest","Source","Reborn","Patch","Evidence","Revision")},sort_keys=True)+"\n")
        history = records/str(p["Serial"])
        history.mkdir()
        shutil.copyfile(approval,history/"plan.json")
        for name, key in [("evidence.json","Evidence"),("dependencies.txt","Dependencies"),
                          ("integrations.json","Integrations")]:
            shutil.copyfile(candidate/name,history/name)
            expected = p[key] if key == "Evidence" else read(history/"evidence.json")[key]
            if digest(history/name) != expected:
                raise ValueError("evidence changed during staging")
        if digest(history/"plan.json") != pin:
            raise ValueError("plan changed during staging")
        os.rename(delta,out)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    commands = cli.add_subparsers(dest="op",required=True)
    create = commands.add_parser("plan")
    create.add_argument("candidate",type=Path)
    create.add_argument("channel",choices=["canary","stable"])
    create.add_argument("serial",type=int)
    create.add_argument("revision",type=int)
    create.add_argument("predecessors",nargs="*")
    create.add_argument("--days",type=int,default=14)
    create.add_argument("--timestamp-days",type=int)
    publish = commands.add_parser("stage")
    for k in ("tool","floor","keys","candidate","approval","pin","canary","out"):
        publish.add_argument(k,type=str if k=="pin" else Path)
    args = vars(cli.parse_args())
    if args.pop("op")=="plan":
        print(json.dumps(plan(**args),indent=2))
    else:
        stage(**args)


if __name__=="__main__":
    main()
