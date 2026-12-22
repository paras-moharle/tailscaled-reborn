"""Synthetic release gates. Payloads are inert and never executed."""
import hashlib
import io
import json
from pathlib import Path
import tarfile
import struct
import tempfile
import unittest

from builder.check_release import verify


class Release(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.prior = self.root/"prior.json"
        self.prior.write_text('{"version":"1.9.9"}')
        self.name = "tailscale_1.10.0_arm64.tgz"
        self.elf = bytearray(256)
        self.elf[:7] = b"\x7fELF\x02\x01\x01"
        self.elf[16:20] = b"\x03\0\xb7\0"
        struct.pack_into("<Q", self.elf, 32, 64)
        struct.pack_into("<HH", self.elf, 54, 56, 2)
        loader = b"/system/bin/linker64\0"
        struct.pack_into("<IIQQQQ", self.elf, 64, 3, 4, 176, 0, 0, len(loader))
        struct.pack_into("<IIQQQQ", self.elf, 120, 1, 5, 220, 0, 0, 8)
        self.elf[176:176+len(loader)] = loader
        self.pack()

    def pack(self, names=("tailscaled",)):
        path = self.root/self.name
        with tarfile.open(path, 'w:gz') as archive:
            for name in names:
                info = tarfile.TarInfo(name)
                info.mode = 0o755
                info.size = len(self.elf)
                archive.addfile(info, io.BytesIO(self.elf))
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        (self.root/"SHA256SUMS").write_text(f"{digest}  {self.name}\n")
        self.meta = dict(version="1.10.0", tag="v1.10.0-android", gitCommit="a"*40,
                         archiveSHA256=digest, binarySHA256=hashlib.sha256(self.elf).hexdigest(),
                         assets=dict(arm64=self.name))

    def check(self, **edits):
        (self.root/"latest.json").write_text(json.dumps({**self.meta, **edits}))
        verify(self.root,"v1.10.0",self.prior)

    def test_identity(self):
        self.check()
        for k in self.meta:
            with self.subTest(field=k), self.assertRaises(ValueError):
                self.check(**{k:"bad"})
        for prior in ("1.10.0","1.11.0","1.10.1","1.9.9-rc1"):
            self.prior.write_text(json.dumps({"version":prior}))
            with self.assertRaises(ValueError):
                self.check()

    def test_archive(self):
        for names in (("../tailscaled",), ("tailscaled","extra"), ("tailscaled","tailscaled")):
            self.pack(names)
            with self.assertRaises(ValueError):
                self.check()
        self.elf[64] = 0  # Decoy linker string outside a valid PT_INTERP.
        self.pack()
        with self.assertRaises(ValueError):
            self.check()
        self.elf = bytes(100)
        self.pack()
        with self.assertRaises(ValueError):
            self.check()

    def test_stale_or_tampered_assets(self):
        stale = self.root/"old.tgz"
        stale.touch()
        with self.assertRaises(ValueError):
            self.check()
        stale.unlink()
        (self.root/"SHA256SUMS").write_text("")
        with self.assertRaises(ValueError):
            self.check()
        self.pack()
        (self.root/self.name).write_bytes(b"partial")
        with self.assertRaises(ValueError):
            self.check()

    def test_workflow_contract(self):
        # Static assertions only. No GitHub Actions jobs are dispatched here.
        workflow = (Path(__file__).parents[1]/"tests/fixtures/workflows/build-android.yml").read_text()
        watch = (Path(__file__).parents[1]/"tests/fixtures/workflows/watch-upstream.yml").read_text()
        for text in [workflow, watch]:
            for forbidden in ["contents: write", "actions: write", "git push", "gh release", "secrets."]:
                self.assertNotIn(forbidden, text)
        self.assertIn("17 6 * * *", watch)
        self.assertIn("persist-credentials: false", workflow)
        for gate in ["python3 builder/check_release.py", "go test -race", "go vet", "unittest discover"]:
            self.assertLess(workflow.index(gate), workflow.index("actions/upload-artifact@"))
        self.assertIn("REBORN_UPSTREAM_COMMIT", workflow)

    def test_stable_selection(self):
        from builder.discover import select
        r = dict(tag_name="v1.100.0", draft=False, prerelease=False)
        p = dict(version="1.98.9")
        self.assertEqual(select(r, p, "", "1", False), r["tag_name"])
        for bad in [dict(r, draft=True), dict(r, prerelease=True), dict(r, tag_name="v1.101.0"),
                    dict(r, tag_name="v1.98.8"), dict(r, tag_name="v1.100.0-rc1")]:
            with self.assertRaises(ValueError):
                select(bad, p, "", "1", False)
        p.update(version="1.100.0", patchRevision=2)
        self.assertIsNone(select(r, p, "", "1", False))
        for tag, patch in [("", "3"), ("v1.100.0", "2"), ("v1.100.1", "3"), ("v1.100.0", "0")]:
            with self.assertRaises(ValueError):
                select(r, p, tag, patch, True)
        self.assertEqual(select(r, p, "v1.100.0", "3", True), "v1.100.0")

    def test_discovery_network_and_duplicate_handling(self):
        from builder import discover as d
        from unittest.mock import patch
        tag = "v1.106.0"
        sha = "a"*40
        release = dict(tag_name=tag, draft=False, prerelease=False)
        out = self.root/"output"
        env = dict(REQUESTED="", PATCH="1", REBUILD="false", GITHUB_OUTPUT=str(out),
                   GITHUB_REPOSITORY="owner/project", GITHUB_REF_NAME="main")
        with patch.dict(d.os.environ, env), patch.object(d, "api") as api, \
                patch.object(d.subprocess, "check_output") as git, \
                patch.object(d.urllib.request, "urlopen") as proxy, \
                patch.object(d.Path, "read_text", return_value='{"engine":{"Version":"1.104.7","Patch":1,"Source":"fixture"}}'):
            api.side_effect = TimeoutError()
            with self.assertRaises(TimeoutError):
                d.discover()
            api.side_effect = [release, {"artifacts": [dict(name="engine-v1.106.0-r1", expired=False,
                workflow_run=dict(head_branch="main"))]}]
            d.discover()
            git.assert_not_called()
            git.return_value = f"{'b'*40} refs/tags/{tag}\n{sha} refs/tags/{tag}^{{}}\n"
            for origin in ("c"*40, sha):
                api.side_effect = [release, {"artifacts": []}]
                proxy.return_value = io.BytesIO(json.dumps(dict(Version=tag, Origin=dict(Hash=origin))).encode())
                if origin != sha:
                    with self.assertRaises(ValueError):
                        d.discover()
                    self.assertFalse(out.exists())
                else:
                    d.discover()
        self.assertIn("commit="+sha+"\n", out.read_text())

    def test_requalify_orphan_once(self):
        from builder import discover as d
        from unittest.mock import patch
        import time
        tag = "v1.106.0"
        sha = "a"*40
        out = self.root/"recovered"
        release = dict(tag_name=tag, draft=False, prerelease=False)
        env = dict(RECORD_BUILDS="enabled", GITHUB_SHA=sha, GITHUB_OUTPUT=str(out),
                   GITHUB_REPOSITORY="owner/project", GITHUB_REF_NAME="main", PATCH="1")
        artifact = dict(name="engine-v1.106.0-r1", expired=False, created_at="2020-01-01T00:00:00Z",
                        workflow_run=dict(head_branch="main", head_sha=sha))
        with patch.dict(d.os.environ, env), patch.object(d, "api") as api, \
                patch.object(d.subprocess, "check_output") as git, \
                patch.object(d.urllib.request, "urlopen") as proxy, \
                patch.object(d.Path, "read_text", return_value='{"engine":{"Version":"1.104.7","Patch":1,"Source":"fixture"}}'):
            git.return_value = f"{sha} refs/tags/{tag}\n"
            proxy.return_value = io.BytesIO(json.dumps(dict(Version=tag,Origin=dict(Hash=sha))).encode())
            api.side_effect = [release, [], {"artifacts":[artifact]}]
            d.discover()
            self.assertTrue(out.exists())
            for items in [[artifact,artifact],[dict(artifact,workflow_run=dict(head_branch="main",head_sha="b"*40))]]:
                api.side_effect = [release, [], {"artifacts":items}]
                with self.assertRaises(ValueError):
                    d.discover()
            api.side_effect = [release, [], {"artifacts":[dict(artifact,created_at=time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime()))]}]
            d.discover()
            self.assertEqual(git.call_count,1)

    def test_receipt_gate_with_fake_github(self):
        import subprocess
        import textwrap
        workflow = (Path(__file__).parents[1]/"tests/fixtures/workflows/engine-receipt.yml").read_text()
        self.assertNotIn("uses:", workflow)
        self.assertIn("github.event.workflow_run.triggering_actor.login", workflow)
        self.assertIn("github.event.workflow_run.head_repository.full_name", workflow)
        script = textwrap.dedent(workflow.split("        run: |\n")[1])
        stub = """
        gh() {
            case "$2" in
              */commits/main) echo "$TIP" ;;
              */runs/7) echo "$RESULT" ;;
              */runs/7/artifacts) echo "$FILES" ;;
              */artifacts/5/zip) printf %s "$BYTES" ;;
              */git/tags) echo "tag-object" ;;
              */git/refs) echo "created" ;;
              *) return 1 ;;
            esac
        }
        """
        source = "a"*40
        actor = dict(login="scheduler[bot]")
        repo = "example/project"
        trigger = "tests/fixtures/workflows/engine-dispatch.yml"
        run = dict(path=trigger, actor=actor, triggering_actor=actor, run_attempt=1,
                   status="completed", conclusion="success", head_repository=dict(full_name=repo),
                   head_branch="main", head_sha=source)
        ref = dict(head_sha=source, head_branch="main", id=7)
        artifact = dict(name="engine-v1.106.7-r1", expired=False, size_in_bytes=4, id=5,
                        workflow_run=ref, digest="sha256:"+hashlib.sha256(b"test").hexdigest())

        def invoke(result=run, files=(artifact,), **changes):
            env = dict(GITHUB_REPOSITORY=repo, RUN="7", ATTEMPT="1", ACTOR=actor["login"],
                       SOURCE=source, TRIGGER=trigger, TIP=source, RESULT=json.dumps(result),
                       FILES=json.dumps(dict(total_count=len(files), artifacts=files)), BYTES="test")
            return subprocess.run(["bash", "-c", stub+script], env={**env, **changes},
                                  capture_output=True, text=True)

        ok = invoke()
        self.assertEqual(ok.returncode, 0, ok.stderr)
        self.assertEqual(ok.stdout.strip(), "created")
        self.assertEqual(invoke(files=[]).stdout, "")
        for failure in (invoke(BYTES="bad"), invoke(TIP="b"*40), invoke(ATTEMPT="2"),
                        invoke(result=dict(run, conclusion="failure")),
                        invoke(result=dict(run, actor=dict(login="other"))),
                        invoke(result=dict(run, path="unrelated")),
                        invoke(files=[artifact, artifact]), invoke(files=[dict(artifact, expired=True)]),
                        invoke(files=[dict(artifact, workflow_run=dict(ref, id=8))]),
                        invoke(files=[dict(artifact, name="engine-v1.106.7-r2")])):
            self.assertNotEqual(failure.returncode, 0)
            self.assertNotIn("created", failure.stdout)
