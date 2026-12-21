"""Read-only stable candidate discovery. No write token or publication."""
import json
import os
from pathlib import Path
import re
import subprocess
import urllib.request

from builder.check_release import version


def select(release, prior, requested, patch, rebuild, reproduce=False):
    tag = release["tag_name"]
    if release["draft"] is not False or release["prerelease"] is not False or not tag.startswith("v"):
        raise ValueError("expected a published Tailscale release")
    if requested and requested != tag:
        raise ValueError("requested tag differs from release")
    target = version(tag[1:])
    if target[1] % 2 or not re.fullmatch("[1-9][0-9]{0,5}", patch):
        raise ValueError("expected stable minor and positive patch revision")
    previous = version(prior["version"])
    if reproduce:
        if rebuild or not requested or target != previous or int(patch) != prior["patchRevision"]:
            raise ValueError("reproduction requires exact approved seed and no rebuild")
        return tag
    if target < previous:
        raise ValueError("older than module feed")
    if target == previous:
        if not rebuild:
            return None
        if int(patch) <= prior.get("patchRevision", 1):
            raise ValueError("rebuild must increase patch revision")
    if (rebuild or patch != "1") and not (requested and rebuild and int(patch) > 1):
        raise ValueError("rebuild requires an explicit tag and new revision")
    return tag


def api(endpoint):
    return json.loads(subprocess.check_output(["gh", "api", endpoint], timeout=45))


def discover():
    tag = os.environ.get("REQUESTED", "")
    if tag and not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
        raise ValueError("expected vMAJOR.MINOR.PATCH")
    patch = os.environ.get("PATCH") or "1"
    release = api("repos/tailscale/tailscale/releases/" + ("tags/" + tag if tag else "latest"))
    engine = json.loads(Path("builder/release.json").read_text())["engine"]
    prior = dict(version=engine["Version"], gitCommit=engine["Source"], patchRevision=engine["Patch"])
    tag = select(release, prior, tag, patch, os.environ.get("REBUILD") == "true",
                 os.environ.get("REPRODUCE_SEED") == "true")
    if not tag:
        print("Already in approved v2 engine manifest")
        return
    name = f"engine-{tag}-r{patch}"
    if os.environ.get("RECORD_BUILDS") == "enabled":
        path = "tags/qualified/" + name
        matches = api(f"repos/{os.environ['GITHUB_REPOSITORY']}/git/matching-refs/{path}")
        if any(row["ref"] == "refs/"+path for row in matches):
            print("Host-qualified previously. For expired artifacts request a higher patch revision", name)
            return
    if os.environ.get("DISTRIBUTION") == "enabled":
        # Protected branch receipt survives Actions artifact expiration.
        base = f"repos/{os.environ['GITHUB_REPOSITORY']}/contents/"
        try:
            record = api(base + f"records/{name}.json?ref=updates")
        except subprocess.CalledProcessError as exc:
            if b'"status":"404"' not in exc.output.replace(b" ", b""):
                raise
        else:
            if record.get("type") != "file":
                raise ValueError("invalid distribution receipt")
            print("Already promoted", name)
            return
    artifacts = api(f"repos/{os.environ['GITHUB_REPOSITORY']}/actions/artifacts?name={name}&per_page=100")
    if any(a["name"] == name and not a["expired"] and a["workflow_run"]["head_branch"] == os.environ["GITHUB_REF_NAME"]
           for a in artifacts["artifacts"]):
        print("Candidate already retained", name)
        return
    ref = f"refs/tags/{tag}"
    lines = subprocess.check_output(["git", "ls-remote", "--exit-code",
        "https://github.com/tailscale/tailscale.git", ref, ref + "^{}"], timeout=60, text=True)
    refs = {r: sha for sha, r in (line.split() for line in lines.splitlines())}
    sha = refs.get(ref + "^{}", refs[ref])
    if not re.fullmatch("[0-9a-f]{40}", sha) or (tag == "v" + prior["version"] and sha != prior["gitCommit"]):
        raise ValueError("unexpected or moved upstream tag")
    with urllib.request.urlopen(f"https://proxy.golang.org/tailscale.com/@v/{tag}.info", timeout=30) as response:
        info = json.load(response)
    if info["Version"] != tag or info["Origin"]["Hash"] != sha:
        raise ValueError("Go module origin does not confirm upstream tag")
    with open(os.environ["GITHUB_OUTPUT"], "a") as out:
        print(f"tag={tag}\ncommit={sha}\nname={name}\npatch={patch}", file=out)


if __name__ == "__main__":
    discover()
