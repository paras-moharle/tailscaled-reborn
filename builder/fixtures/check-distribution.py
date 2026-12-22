"""Offline integration check. All keys are generated in a temporary private directory."""
from pathlib import Path
import json
from datetime import datetime, timedelta, timezone
import os
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from builder import feed, renew_timestamp
from builder.promote import digest, plan, stage

HELPER = ROOT/"next/helper"


def run(*args, **kwargs):
    subprocess.run(args,check=True,cwd=HELPER,**kwargs)


def keys(d):
    d.mkdir()
    for name in ("root1","root2","root3","targets","snapshot","timestamp"):
        key = d/(name+".pem")
        run("openssl","genpkey","-algorithm","ED25519","-out",key)
        run("openssl","pkey","-in",key,"-pubout","-out",d/(name+".pub"))
    # Restore an encrypted copy with a disposable password supplied over a pipe.
    password = os.urandom(32).hex().encode() + b"\n"
    run("openssl","pkcs8","-topk8","-in",d/"root1.pem","-v2","aes-256-cbc",
        "-iter","600000","-passout","stdin","-out",d/"encrypted.pem",input=password)
    shutil.copyfile(d/"encrypted.pem",d/"restored.pem")
    run("openssl","pkey","-in",d/"restored.pem","-passin","stdin","-pubout",
        "-out",d/"restored.pub",input=password)
    assert digest(d/"restored.pub")==digest(d/"root1.pub")
    return [d/"root1.pem",d/"root2.pem"]


def ceremony(tool, directory, previous, out, signers):
    expiry = (datetime.now(timezone.utc) + timedelta(days=365)).replace(microsecond=0).strftime("%Y-%m-%dT%H:%M:%SZ")
    common = [directory, previous, expiry]
    draft = directory/"unsigned.json"
    run(tool, "root-plan", *common, draft)
    pin = digest(draft)
    def reject(*args, **kwargs):
        try:
            run(tool, *args, **kwargs)
        except subprocess.CalledProcessError:
            return
        raise AssertionError("invalid ceremony accepted")
    signatures = []
    for index, signer in enumerate(signers):
        sig = directory/f"root-{index}.sig"
        with signer.open("rb") as secret:
            run(tool, "root-sign", *common, pin, sig, stdin=secret)
        signatures.append(sig)
    reject("root-sign", *common, "0"*64, directory/"wrong.sig", input=signers[0].read_bytes())
    reject("root-sign", *common, pin, directory/"wrong.sig", input=(directory/"targets.pem").read_bytes())
    join = ["root-join", *common, pin, out]
    reject(*join, signatures[0], signatures[0])
    if previous != "-":
        reject(*join, *signatures[:2])
        reject(*join, *signatures[2:])
    assert not out.exists()
    run(tool, *join, *signatures)
    reject(*join, *signatures)
    print("Separate root signers verified",out.name,flush=True)


def main(tmp, candidates):
    tool=tmp/"publish"
    run("go","build","-o",tool,"./cmd/publish")
    k=tmp/"k"
    signers=keys(k)
    root=tmp/"1.root.json"
    ceremony(tool,k,"-",root,signers)
    initial=tmp/"initial"
    with initial.open("wb") as f:
        run(tool,"bootstrap",root,stdout=f)
    f={"stable":initial,"canary":initial}
    chain=[]
    predecessors=[]
    approval=tmp/"plan.json"

    def send(p, dest, reject=False):
        approval.write_text(json.dumps(p))
        channel=p["Channel"]
        try:
            stage(tool,f[channel],k,c,approval,digest(approval),canary,dest)
        except subprocess.CalledProcessError:
            if not reject or dest.exists():
                raise
            return
        if reject:
            raise AssertionError("unsafe promotion")
        f[channel]=dest/"floor.json"

    for i,c in enumerate(candidates,1):
        canary=tmp/f"canary-{i}"
        stable=tmp/f"stable-{i}"
        p=plan(c,"canary",i,i,predecessors.copy(),14)
        bad=tmp/"rejected"
        send(dict(p,Channel="stable"),bad,True)
        send(dict(p,Evidence="0"*64),bad,True)
        send(dict(p,Expires="2000-01-01T00:00:00Z"),bad,True)
        if predecessors:
            send(dict(p,From=["1"*64]),bad,True)
        if i==1:
            original=c
            c=tmp/"altered"
            shutil.copytree(original,c)
            with (c/"engine").open("r+b") as file:
                file.write(b"bad")
            send(p,bad,True)
            shutil.copyfile(original/"engine",c/"engine")
            raw=json.loads((c/"evidence.json").read_bytes())
            for change in (dict(Checks="failed"),dict(When=1),dict(Source="f"*40)):
                (c/"evidence.json").write_text(json.dumps(dict(raw,**change)))
                send(dict(p,Evidence=digest(c/"evidence.json")),bad,True)
            c=original
        send(p,canary)
        send(dict(p,Channel="stable"),stable)
        chain.append(stable)
        predecessors.append(p["Digest"])
        print("promoted",c.name,p["Digest"],flush=True)
    # Rotate all roles. Keep the release identity and advance metadata only.
    k=tmp/"next"
    new=keys(k)
    rotation=tmp/"2.root.json"
    ceremony(tool,k,root,rotation,signers+new)
    rotated=tmp/"rotated"
    with rotated.open("wb") as file:
        run(tool,"rotate",f["stable"],rotation,stdout=file)
    f["stable"]=rotated
    renewed=tmp/"renewed"
    send(plan(c,"stable",i+1,i,predecessors[:-1],30,7),renewed)
    shutil.copyfile(rotation,renewed/"metadata"/rotation.name)
    chain.append(renewed)
    # No engine, root, snapshot or targets signer required to refresh timestamp.
    delta=tmp/"stamp"
    pin=digest(renewed/"floor.json")
    for badpin,role in [("0"*64,"timestamp"),(pin,"targets")]:
        try:
            run(tool,"renew",renewed,badpin,k/(role+".pem"),delta)
        except subprocess.CalledProcessError:
            assert not delta.exists()
        else:
            raise AssertionError("invalid renewal")
    for bad, now in [("0"*64,None),(pin,datetime.now(timezone.utc)+timedelta(days=8))]:
        try:
            renew_timestamp.renew(tool,renewed,bad,k/"timestamp.pem",delta,now)
        except ValueError:
            assert not delta.exists()
        else:
            raise AssertionError("unsafe scheduled renewal")
    assert renew_timestamp.renew(tool,renewed,pin,k/"timestamp.pem",delta)=="staged"
    assert {str(x.relative_to(delta)) for x in delta.rglob("*") if x.is_file()} == {"floor.json","metadata/timestamp.json"}
    # Replay the timestamp-only delta against the now-current authorization.
    # A new signature must not silently buy an additional window.
    current=tmp/"after-renewal"
    shutil.copytree(renewed,current,ignore=shutil.ignore_patterns("targets"))
    shutil.copytree(delta,current,dirs_exist_ok=True)
    assert renew_timestamp.renew(tool,current,digest(current/"floor.json"),tmp/"missing-key",tmp/"unused")=="current"
    assert not (tmp/"unused").exists()
    try:
        run(tool,"renew",current,digest(current/"floor.json"),k/"timestamp.pem",tmp/"duplicate")
    except subprocess.CalledProcessError:
        assert not (tmp/"duplicate").exists()
    else:
        raise AssertionError("immediate renewal accepted")
    chain.append(delta)
    # Exercise real Git trees without refs or writes to the repository object store.
    objects=tmp/"objects"
    objects.mkdir()
    base="first"
    snapshots=[]
    original=dict(os.environ)
    os.environ["GIT_OBJECT_DIRECTORY"]=str(objects)
    try:
        for i,delta in enumerate(chain):
            commit=feed.prepare(delta,base)
            snap=tmp/f"feed-{i}"
            feed.verify(commit,base,snap)
            if i == 0:
                for n, target in enumerate([next((delta/"records").glob("*/plan.json")),
                                             next((delta/"records").glob("engine-*.json"))]):
                    original_record = target.read_bytes()
                    tampered = json.loads(original_record)
                    tampered["Reborn"] = "0"*40
                    target.write_text(json.dumps(tampered))
                    try:
                        feed.verify(feed.prepare(delta,base),base,tmp/f"rejected-{n}")
                    except ValueError as exc:
                        assert str(exc) in ("approval identity mismatch","missing stable receipt")
                    else:
                        raise AssertionError("altered operator record accepted")
                    finally:
                        target.write_bytes(original_record)
            shutil.copytree((delta if (delta/"targets").exists() else renewed)/"targets",snap/"targets")
            snapshots.append(snap)
            base=commit
        try:
            feed.prepare(chain[-1],base)
        except ValueError:
            pass
        else:
            raise AssertionError("duplicate metadata accepted")
    finally:
        os.environ.clear()
        os.environ.update(original)
    chain=snapshots
    run("go","test","-race","-v","-run","^TestSignedDistribution$","-count=1","./update",
        env=dict(os.environ,REBORN_TEST_ROOT=str(root),REBORN_TEST_FEEDS=os.pathsep.join(map(str,chain))))


if __name__=="__main__":
    if len(sys.argv)<3:
        raise SystemExit("supply qualified candidate directories in ascending order")
    os.umask(0o077)
    with tempfile.TemporaryDirectory(dir=ROOT/"next/build") as d:
        main(Path(d),[Path(x).resolve() for x in sys.argv[1:]])
