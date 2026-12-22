"""Assemble or inspect metadata-only Git objects. Never change the checkout or publish."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ALLOWED = re.compile(r"(floor\.json|metadata/(timestamp|[1-9][0-9]*\.(root|snapshot|targets))\.json|"
                     r"records/(engine-v[0-9]+\.[0-9]+\.[0-9]+-r[1-9][0-9]*\.json|"
                     r"[1-9][0-9]*/(plan\.json|evidence\.json|dependencies\.txt|integrations\.json)))")
MUTABLE = {"metadata/timestamp.json","floor.json"}


def git(*args, **kwargs):
    return subprocess.check_output(["git",*args],**kwargs)


def tree(ref):
    if ref=="first":
        return {}
    if not re.fullmatch("[0-9a-f]{40}",ref):
        raise ValueError("expected full commit SHA")
    entries={}
    for row in git("ls-tree","-r",ref).decode().splitlines():
        mode,kind,oid,name=row.split()
        if mode!="100644" or kind!="blob" or not ALLOWED.fullmatch(name):
            raise ValueError("unexpected file in feed")
        entries[name]=oid
    return entries


def validate(old,new):
    for name,oid in old.items():
        if name not in new or (name not in MUTABLE and new[name]!=oid):
            raise ValueError("immutable record changed "+name)
    if any(k not in new or old.get(k)==new[k] for k in MUTABLE):
        raise ValueError("incomplete or duplicate release")


def prepare(delta,base):
    old=tree(base)
    new=old.copy()
    with tempfile.TemporaryDirectory(dir=delta.parent) as tmp:
        env=dict(os.environ,GIT_INDEX_FILE=str(Path(tmp)/"index"))
        if old:
            git("read-tree",base,env=env)
        for f in delta.rglob("*"):
            if f.is_symlink():
                raise ValueError("link in delta")
            if f.is_dir() or "targets" in f.relative_to(delta).parts:
                continue
            name=str(f.relative_to(delta))
            if not ALLOWED.fullmatch(name) or f.stat().st_size>3<<20:
                raise ValueError("unexpected metadata "+name)
            oid=git("hash-object","-w","--",str(f)).decode().strip()
            new[name]=oid
            git("update-index","--add","--cacheinfo",f"100644,{oid},{name}",env=env)
        validate(old,new)
        parent=["-p",base] if old else []
        return git("commit-tree",git("write-tree",env=env).decode().strip(),*parent,
                   "-m","Stage reviewed engine metadata").decode().strip()


def verify(ref,base,out):
    new=tree(ref)
    old=tree(base)
    parents=[s[7:] for s in git("cat-file","commit",ref).decode().split("\n\n",1)[0].splitlines()
             if s.startswith("parent ")]
    if parents!=([] if base=="first" else [base]):
        raise ValueError("unexpected parent")
    validate(old,new)
    out.mkdir()
    for name,oid in new.items():
        if name.startswith("records/"):
            continue
        path=out/name
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(git("cat-file","blob",oid))
    if old:
        (out/"prior.json").write_bytes(git("cat-file","blob",old["floor.json"]))
    f=json.loads((out/"floor.json").read_bytes())
    q=f["Qualification"]
    prefix=f"records/{f['Targets']}/"
    def record(name):
        return git("cat-file","blob",new[prefix+name])
    ev=record("evidence.json")
    if hashlib.sha256(ev).hexdigest()!=q["Evidence"]:
        raise ValueError("evidence digest mismatch")
    evidence=json.loads(ev)
    for key,name in [("Dependencies","dependencies.txt"),("Integrations","integrations.json")]:
        if hashlib.sha256(record(name)).hexdigest()!=evidence[key]:
            raise ValueError("audit record mismatch")
    plan=json.loads(record("plan.json"))
    identity=dict(Version=f["Upstream"],Digest=f["Digest"],**{k:q[k] for k in ("Bundle","Reborn","Source","Patch")})
    if any(evidence[k]!=v for k,v in identity.items()):
        raise ValueError("candidate identity mismatch")
    expected=dict(identity, Evidence=q["Evidence"], Revision=f["Revision"], Serial=f["Targets"],
                  Channel=q["Channel"], From=q.get("From") or None)
    if any(plan[k]!=v for k,v in expected.items()):
        raise ValueError("approval identity mismatch")
    receipt=f"records/engine-v{f['Upstream']}-r{q['Patch']}.json"
    approved={k:expected[k] for k in ("Version","Digest","Source","Reborn","Patch","Evidence","Revision")}
    if q["Channel"]!="stable" or json.loads(git("cat-file","blob",new[receipt]))!=approved:
        raise ValueError("missing stable receipt")


if __name__=="__main__":
    op,*args=sys.argv[1:]
    if op=="prepare":
        print(prepare(Path(args[0]),args[1]))
    elif op=="verify":
        verify(args[0],args[1],Path(args[2]))
    else:
        raise SystemExit("prepare DELTA BASE | verify COMMIT BASE OUTPUT")
