import copy
from pathlib import Path
import subprocess
import tempfile
import unittest

from builder.release import ROOT, PIN, validate


class ReleaseTests(unittest.TestCase):
    def test_identity(self):
        validate(PIN)
        for field,value in [('Version','1.104.7'),('Bundle','wrong'),('Patch',7)]:
            bad = copy.deepcopy(PIN)
            bad['engine'][field] = value
            with self.assertRaises(ValueError):
                validate(bad)

    def test_workflow(self):
        directory = ROOT / ".github/workflows"
        self.assertFalse((directory / "release.yml").exists())
        writers = {"engine-asset.yml": "engine-canary", "promote-engine.yml": "engine-stable"}
        for path in sorted(directory.glob("*.y*ml")):
            workflow = path.read_text()
            with self.subTest(workflow=path.name):
                for forbidden in ("push:", "tags:", "secrets.", "git push"):
                    self.assertNotIn(forbidden, workflow)
                if path.name != "engine-asset.yml":
                    self.assertNotIn("gh release", workflow)
                if path.name in writers:
                    self.assertIn("environment: " + writers[path.name], workflow)
                    self.assertIn("workflow_dispatch:", workflow)
                    self.assertIn("default_branch", workflow)
                elif path.name == "engine-receipt.yml":
                    self.assertIn("workflow_run:", workflow)
                    self.assertIn("qualified/", workflow)
                    self.assertNotIn("uses:", workflow)
                else:
                    self.assertNotIn("contents: write", workflow)
        self.assertTrue(all((directory / name).is_file() for name in writers))

    def test_legacy_idle(self):
        source = (ROOT/'customize.sh').read_text()
        check = source[source.index('check_processes()'):source.index('processes=$(/system/bin/ps')]
        for process in ('sh keepalive.sh','sh tailscaled.receive','tailscaled --state','sh tailscaled.update','reborn-controller run','other service'):
            code = subprocess.run(['sh','-c',check+'check_processes'],input='1 '+process+'\n',text=True).returncode
            self.assertEqual(code==0, process=='other service')

    def test_promotion(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/'bin').mkdir()
            guard = (ROOT/'tailscale/scripts/ownership.sh').read_text().replace('/proc/sys/kernel/random/boot_id','boot')
            def ok():
                return subprocess.run(['sh','-c',guard+'\nTS_DIR=$PWD TS_MOD_DIR=$PWD ts_promoted'],cwd=root).returncode==0
            (root/'bin/install-boot').write_text('one')
            (root/'boot').write_text('one')
            (root/'module.prop').write_text('versionCode=02000000\n')
            (root/'bin/jq').symlink_to('/usr/bin/jq')
            import hashlib
            import json
            digest=hashlib.sha256(b'seed').hexdigest()
            (root/'release.json').write_text(json.dumps({'engine':{'Digest':digest}}))
            (root/'bin/controller.sha256').write_text(digest)
            for file in ['tailscaled','reborn-controller']:
                (root/'bin'/file).write_bytes(b'seed')
            self.assertFalse(ok())
            (root/'boot').write_text('two')
            self.assertTrue(ok())
            self.assertTrue(ok())
            (root/'bin/tailscaled').write_bytes(b'other')
            self.assertFalse(ok())
