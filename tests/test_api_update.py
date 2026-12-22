"""Run the original app API against inert commands in a private module tree."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ApiUpdate(unittest.TestCase):
    def setUp(self):
        self.dir = Path(self.enterContext(tempfile.TemporaryDirectory()))
        scripts = self.dir / 'scripts'
        scripts.mkdir()
        for name in ('reborn', 'ownership.sh', 'tailscaled.api', 'tailscaled.update'):
            target = scripts / name
            target.write_text((ROOT / 'tailscale/scripts' / name).read_text().replace('#!/system/bin/sh', '#!/bin/sh'))
            target.chmod(0o700)
        (self.dir / 'settings.sh').write_text("""
TS_DIR=$PWD
TS_BIN_DIR=$PWD
TS_MOD_DIR=$PWD
TS_RUN_DIR=$PWD
TS_UPDATE_AUTO=true
TS_UPDATE_INTERVAL_HOURS=24
ensure_cli_symlink() { :; }
""")
        (self.dir / 'jq').symlink_to(shutil.which('jq'))
        for name in ('tailscale', 'tailscaled'):
            self.script(name, 'echo 1.104.7')
        self.script('reborn-controller', """
[ "$1" = --reborn-update ] || exit 2
echo "$2" >> calls
[ ! -e fail ] || exit 1
echo '{"ok":true,"updated":true}'
""")
        (self.dir / 'controller.sha256').write_text(hashlib.sha256((self.dir / 'reborn-controller').read_bytes()).hexdigest())

    def script(self, name, body):
        file = self.dir / name
        file.write_text('#!/bin/sh\n' + body)
        file.chmod(0o700)

    def call(self, cmd, *args):
        return subprocess.run([self.dir / 'scripts' / cmd, *args], cwd=self.dir, timeout=5,
                              capture_output=True, text=True)

    def test_legacy_edits_and_stale_logout(self):
        for args in (("hostname",), ("advertise-routes",), ("exit-node",), ("run-webclient","true"), ("netfilter-mode","off")):
            self.assertFalse(json.loads(self.call("tailscaled.api","set",*args).stdout)["ok"])
        self.script("tailscale", """[ "$1" = status ] || exit 1
echo '{"Self":{"ID":"synthetic","UserID":42,"Name":"private"}}'
""")
        self.script("tailscaled", """[ "$1:$2" = "--reborn-session:logout" ] || exit 2
cat > expected
exit 1
""")
        result = self.call("tailscaled.api", "logout")
        self.assertFalse(json.loads(result.stdout)["ok"])
        self.assertEqual(json.loads((self.dir/"expected").read_text()), {"ID":"synthetic","UserID":42})

    def test_cli_and_api_dispatch(self):
        for app, cli in [('update-check', 'check'), ('update', 'apply'), ('rollback', 'rollback')]:
            result = self.call('tailscaled.api', app)
            self.assertTrue(json.loads(result.stdout)['ok'])
            self.assertEqual(0, self.call('reborn', 'update', cli).returncode)
        self.assertEqual(['check', 'check', 'run', 'run', 'rollback', 'rollback'],
                         (self.dir / 'calls').read_text().splitlines())
        (self.dir / 'fail').touch()
        self.assertFalse(json.loads(self.call('tailscaled.api', 'rollback').stdout)['ok'])

    def test_controller_observation(self):
        for operation in ("watch", "history", "progress"):
            self.assertEqual(0, self.call("reborn", "update", operation).returncode)
        self.assertEqual(0, self.call("reborn", "update", "cancel", "a"*64).returncode)
        self.assertNotEqual(0, self.call("reborn", "update", "apply", "extra").returncode)
        self.assertEqual(["watch","history","progress","cancel"], (self.dir/"calls").read_text().splitlines())

    def test_policy(self):
        for mode in ("manual", "notify", "automatic"):
            self.assertEqual(0, self.call("reborn", "update", "policy", mode, "24").returncode)
        for mode, hours in (("no", "24"), ("notify", "12"), ("automatic", "23"), ("automatic", "0"), ("manual", "7x"), ("notify", "169")):
            self.assertNotEqual(0, self.call("reborn", "update", "policy", mode, hours).returncode)
        self.assertEqual(["policy"]*3, (self.dir / "calls").read_text().splitlines())

    def test_controller_digest(self):
        self.script('reborn-controller', 'touch unexpected')
        self.assertNotEqual(0, self.call('reborn', 'update', 'apply').returncode)
        self.assertFalse((self.dir / 'unexpected').exists())

    def test_integrated_operations(self):
        self.script('tailscaled', """
case "$1" in
    --reborn-capabilities) echo 'publish-v1 send-v1 snapshot-v1 session-v1' ;;
    --reborn-snapshot) echo '{"Contract":1,"Owner":"root-module","TUN":false,"BackendState":"NeedsLogin"}' ;;
    --reborn-network) echo '{"dns":false,"routes":null,"shields":true,"ssh":null}' ;;
    --reborn-session)
        [ "$2" = login ] || exit 1
        echo '{"ok":true,"alreadyLoggedIn":true,"state":"Running"}' ;;
    *) exit 2 ;;
esac
""")
        self.assertIn("session-v1", self.call("reborn", "capabilities").stdout.split())
        snapshot = json.loads(self.call("reborn", "snapshot-v1").stdout)
        self.assertEqual(1, snapshot["Contract"])
        self.assertEqual("root-module", snapshot["Owner"])
        self.assertIs(snapshot["TUN"], False)
        self.assertIs(json.loads(self.call("reborn", "network").stdout)["dns"], False)
        for caller, args in [('reborn', ['session-v1', 'login']), ('tailscaled.api', ['login'])]:
            reply = self.call(caller, *args)
            self.assertTrue(json.loads(reply.stdout)['alreadyLoggedIn'])
        self.assertEqual(2, self.call('reborn', 'session-v1', 'unexpected').returncode)
        self.assertFalse(list(self.dir.rglob('login.*')))

    def test_failed_service(self):
        self.script('scripts/tailscaled.service', 'exit 1')
        self.assertFalse(json.loads(self.call('tailscaled.api', 'service', 'restart').stdout)['ok'])
