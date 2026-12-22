import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class Terminal(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.scripts = self.work / "scripts"
        self.scripts.mkdir()
        for name in ("ownership.sh", "reborn"):
            shutil.copy(ROOT / "tailscale/scripts" / name, self.scripts)
        (self.work / "settings.sh").write_text('TS_DIR=$PWD; TS_BIN_DIR=$PWD; TS_CLI=$PWD/cli')
        (self.work / "jq").symlink_to(shutil.which("jq"))
        cli = self.work / "cli"
        cli.write_text('#!/bin/sh\nif [ "$2" = --json ]; then cat fixture; else printf "%s\\n" "$@"; fi\n')
        cli.chmod(0o700)

    def call(self, *args):
        return subprocess.run(["sh", self.scripts / "reborn", *args], cwd=self.work,
                              timeout=8, capture_output=True, text=True)

    def test_guide_dispatch(self):
        import re
        source = (self.scripts / "reborn").read_text().split("\nUSAGE\n", 1)[1]
        names = set(re.findall(r"\d:([a-z0-9-]+)", source))
        for line in self.call("help").stdout.splitlines():
            if line.startswith("reborn "):
                for verb in line.split()[1].split("|"):
                    self.assertIn(verb, names, line)

    def test_admin(self):
        daemon = self.work / "tailscaled"
        daemon.write_text("""#!/bin/sh
case "$1:$2" in
--reborn-capabilities:) echo 'admin-v1' ;;
--reborn-admin:show) echo '{"Revision":"version"}' ;;
--reborn-admin:edit) cat ;;
*) exit 2 ;;
esac
""")
        daemon.chmod(0o700)
        self.assertIn("admin-v1", self.call("capabilities").stdout.split())
        for action, value in [("routes", "10.0.0.0/8,fd00::/64"), ("exit", ""),
                              ("hostname", "$(touch unexpected)"), ("switch", "a001")]:
            result = self.call("admin", action, value)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(dict(Revision="version", Action=action, Value=value), json.loads(result.stdout))
        self.assertFalse((self.work / "unexpected").exists())

    def test_dns_policy_contract(self):
        controller = self.work / "reborn-controller"
        controller.touch(mode=0o700)
        daemon = self.work / "tailscaled"
        daemon.write_text("""#!/bin/sh
case "$1:$2" in
--reborn-capabilities:) echo 'admin-v1 dns-policy-v1' ;;
--reborn-admin:show) echo '{"Revision":"current"}' ;;
--reborn-admin:edit) cat > edit; test ! -f fail ;;
--reborn-network:) if [ -f stale ]; then echo '{"dns":false}'; else ./jq '{dns:(.Value=="managed")}' edit; fi ;;
*) exit 2 ;;
esac
""")
        daemon.chmod(0o700)
        self.assertIn("dns-policy-v1", self.call("capabilities").stdout.split())
        for value in ("automatic", "external", "managed", "split", "released", "settle"):
            result = self.call("admin", "dns-policy", value)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(dict(Revision="current", Action="dns-policy", Value=value),
                             json.loads((self.work / "edit").read_text()))
        for value, expected in (("on","managed"),("off","external")):
            result = self.call("network", "dns", value)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(expected, json.loads((self.work / "edit").read_text())["Value"])
        (self.work / "stale").touch()
        self.assertNotEqual(0, self.call("network", "dns", "on").returncode)
        (self.work / "fail").touch()
        self.assertNotEqual(0, self.call("network", "dns", "off").returncode)

    def test_adb_confirmation_and_rejection(self):
        daemon = self.work / "tailscaled"
        daemon.write_text("""#!/bin/sh
[ "$1" = --reborn-adb ] || exit 2
if [ "$2" != status ]; then
    [ "$2" = boot ] && [ "$3" = "$(printf '%064d' 1)" ] || exit 1
    touch approved
fi
printf '{"Reason":"fixture","Eligible":true,"Scope":"%064d"}' 1
""")
        daemon.chmod(0o700)
        for answer in ("no", "ENABLE"):
            attempt = subprocess.run(["sh",self.scripts/"reborn","adb","boot"],cwd=self.work,
                                     input=answer+"\n",text=True,capture_output=True,timeout=6)
            self.assertEqual(answer=="ENABLE",attempt.returncode==0,attempt.stderr)
            self.assertEqual(answer=="ENABLE",(self.work/"approved").exists())

    def test_adb_only_fixed_actions(self):
        daemon = self.work / "tailscaled"
        daemon.write_text("""#!/bin/sh
[ "$1" = --reborn-adb ] || exit 2
echo '{"Contract":1,"Eligible":true,"Scope":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
echo "$2" >> calls
""")
        daemon.chmod(0o700)
        for op in ("status", "off"):
            self.assertEqual(self.call("adb",op).returncode,0)
        for op in ("boot","session"):
            for key in (";id","a"*63,"a"*65):
                self.assertNotEqual(0,self.call("adb",op,key).returncode)
            self.assertEqual(self.call("adb",op,"a"*64).returncode,0)
        self.assertEqual((self.work/"calls").read_text().splitlines(),["status","off","boot","session"])
        for op in ("restore","tcp","settings","5555"):
            self.assertNotEqual(self.call("adb",op).returncode,0)
        self.assertNotIn("wireless",self.call("help").stdout)

    def test_component_and_diagnostic_contract(self):
        (self.work/"module.prop").write_text("version=v1.0.39-profile\n")
        with (self.work/"settings.sh").open("a") as f:
            f.write("\nTS_MOD_PROP=$PWD/module.prop\n")
        (self.work/"fixture").write_text(json.dumps(dict(BackendState="Running",Version="1.106.7-td2641f8fb-reborn.r2",
            ExitNodeStatus={"ID":"private"},TailscaleIPs=["100.64.0.1","fd00::1"])))
        result=self.work/"update-result.json"
        result.write_text(json.dumps(dict(result="expired",verified=100,private="private")))
        report=self.call("doctor").stdout
        data=json.loads(report)
        self.assertEqual(data["module"],"v1.0.39-profile")
        self.assertTrue(data["engine"].endswith("reborn.r2"))
        self.assertEqual({"verified":100,"result":"expired"},data["update"])
        self.assertTrue(all(data[k] for k in ("ipv4","ipv6","exitSelected")))
        for private in ["private","100.64.0.1","fd00::1"]:
            self.assertNotIn(private,report)
        result.write_text('{"result":"private"}')
        self.assertNotIn("private",self.call("doctor").stdout)
        self.assertEqual("on",self.call("companion","status").stdout.strip())
        self.assertEqual(0,self.call("companion","off").returncode)
        self.assertEqual("off",self.call("companion","status").stdout.strip())

    def test_private_doctor(self):
        for fixture, mode in [({}, "unknown"), ({"TUN": True}, "kernel"), ({"TUN": False}, "userspace")]:
            fixture.update(BackendState="NeedsLogin", Health=["private"], AuthURL="private")
            (self.work / "fixture").write_text(json.dumps(fixture))
            result = self.call("doctor")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertNotIn("private", result.stdout + result.stderr)
            report = json.loads(result.stdout)
            self.assertEqual(mode, report["mode"])
            self.assertEqual("unconfirmed", report["companion"])
            self.assertTrue(report["api"])
            self.assertFalse(report["owned"])
        (self.work / "run").mkdir(exist_ok=True)
        health = self.work / "run/receiver.health"
        for raw, state, streak in [("partial 3","partial",3),("empty 0","empty",0),("private 100","unknown",0)]:
            health.write_text(raw+"\n")
            report = json.loads(self.call("doctor").stdout)
            self.assertEqual((report["lastSweep"],report["consecutiveFailuresCapped"]), (state,streak))
        (self.work / "app").mkdir()
        (self.work / "app/replacement-pending").touch()
        self.assertEqual("pending", json.loads(self.call("doctor").stdout)["companion"])
        (self.work / "app/replacement-pending").rename(self.work / "app/replacement-accepted")
        self.assertEqual("accepted", json.loads(self.call("doctor").stdout)["companion"])
        (self.work / ".skip-tailbridge").touch()
        self.assertEqual("disabled", json.loads(self.call("doctor").stdout)["companion"])
        (self.work / "fixture").write_text("")
        self.assertFalse(json.loads(self.call("doctor").stdout)["api"])

    def test_no_shell_evaluation(self):
        self.assertEqual("version\n", self.call("version").stdout)
        self.assertEqual(2, self.call("status", "; touch unexpected").returncode)
        self.assertFalse((self.work / "unexpected").exists())

    def test_cli_only(self):
        self.assertEqual(0, self.call("companion", "off").returncode)
        section = (ROOT / "customize.sh").read_text().split('APP_APK="$TS_DIR/app/TailBridge.apk"')[1].split('ui_print ""')[0]
        result = subprocess.run(["sh", "-c", """
TS_DIR=$PWD
ui_print() { echo "$*"; }
unzip() { touch unexpected; }
pm() { touch unexpected; }
""" + section], cwd=self.work, capture_output=True, text=True, timeout=3)
        self.assertIn("CLI-only", result.stdout)
        self.assertFalse((self.work / "unexpected").exists())
        self.assertEqual(0, self.call("companion", "on").returncode)
        self.assertFalse((self.work / ".skip-tailbridge").exists())

    def test_repeat_upgrade_preserves_state(self):
        source = (ROOT / "customize.sh").read_text()
        section = source[source.index("# Installation journal"):source.index('if [ -f "$TS_DIR/generations')] + source[source.index("# Keep enrollment"):source.index('rm -rf "$work"', source.index("# Keep enrollment"))]
        for name in ("inbox", "run", "tmp"):
            (self.work / name).mkdir()
        files = ["run/daemon.wanted", "inbox/delivery", "taildrop.dir", "tailscaled.state",
                 "tmp/tailscaled.state", ".skip-tailbridge", "daemon.owner"]
        for name in files:
            (self.work / name).write_text(name)
        for i in range(2):
            (self.work / "settings.sh").write_text(str(i))
            subprocess.run(["sh", "-c", 'TS_DIR=$PWD; abort() { exit 1; }; ui_print() { :; }; work=$(mktemp -d "$PWD/stage.XXXXXXXX"); mkdir "$work/bin" "$work/scripts"; touch "$work/settings.sh"\n'+section+'rm "$pending"; rmdir "$work"'],
                           cwd=self.work, check=True, timeout=3)
        self.assertCountEqual(["0", "1"], [f.read_text() for f in (self.work / "backups").glob("*/settings.sh")])
        for name in files:
            self.assertEqual(name, (self.work / name).read_text())

    def test_structured_access_and_manual_abort(self):
        daemon = self.work / "tailscaled"
        daemon.write_text("""#!/bin/sh
case "$1:$2" in
--reborn-capabilities:) echo network-inspect-v1 ;;
--reborn-admin:show) echo '{"Revision":"guard"}' ;;
--reborn-admin:edit) cat > edit; test ! -e stale ;;
--reborn-network:) echo '{"shields":true,"ssh":true}' ;;
*) exit 2 ;;
esac
""")
        daemon.chmod(0o700)
        (self.work/"reborn-controller").symlink_to(daemon)
        for option in ("shields","ssh"):
            reply = self.call("network",option,"on")
            self.assertEqual(reply.returncode,0,reply.stderr)
            self.assertEqual(json.loads((self.work/"edit").read_text()),
                             {"Revision":"guard","Action":option,"Value":"on"})
        (self.work/"stale").touch()
        self.assertNotEqual(self.call("network","shields","off").returncode,0)
        update = self.scripts/"tailscaled.update"
        update.write_text('#!/bin/sh\necho "$1"\n')
        update.chmod(0o700)
        self.assertEqual(self.call("update","recover").stdout.strip(),"recover-prepared")

    def test_network_readback(self):
        prefs = self.work / "prefs"
        calls = self.work / "calls"
        (self.work / "cli").write_text("""#!/bin/sh
case "$1" in
debug) cat prefs ;;
set) echo "$2" >>calls; test ! -f fail || exit 2
     if test -f next; then mv next prefs; fi ;;
*) exit 3 ;;
esac
""")
        for name, field, flag in (("dns", "CorpDNS", "accept-dns"),
                                  ("routes", "RouteAll", "accept-routes"),
                                  ("shields", "ShieldsUp", "shields-up"),
                                  ("ssh", "RunSSH", "ssh")):
            prefs.write_text(json.dumps({field: False, "other": "private"}))
            result = self.call("network")
            self.assertNotIn("private", result.stdout + result.stderr)
            self.assertIs(json.loads(result.stdout)[name], False)
            (self.work/"next").write_text(json.dumps({field: True}))
            self.assertEqual(0, self.call("network", name, "on").returncode)
            self.assertEqual("--" + flag + "=true", calls.read_text().splitlines()[-1])
            before = calls.read_text()
            self.assertEqual(0, self.call("network", name, "on").returncode)
            self.assertEqual(before, calls.read_text())
            self.assertNotEqual(0, self.call("network", name, "off").returncode)
            (self.work/"next").write_text(json.dumps({field: False}))
            self.assertEqual(0, self.call("network", name, "off").returncode)
        (self.work/"fail").touch()
        self.assertNotEqual(0, self.call("network", "ssh", "on").returncode)
        before = calls.read_text()
        for raw in ("", "{}", '{"CorpDNS":"false"}', '{}{}'):
            prefs.write_text(raw)
            self.assertNotEqual(0, self.call("network", "dns", "off").returncode)
        self.assertEqual(2, self.call("network", "foo", "on").returncode)
        self.assertEqual(2, self.call("network", "dns", "bad").returncode)
        self.assertEqual(before, calls.read_text())

    def test_network_failure_after_valid_output(self):
        (self.work / "cli").write_text("""#!/bin/sh
if [ "$1" = debug ]; then
    echo '{"CorpDNS":true}'
    exit 1
fi
touch unexpected
""")
        self.assertNotEqual(0, self.call("network").returncode)
        self.assertNotEqual(0, self.call("network", "dns", "off").returncode)
        self.assertFalse((self.work/"unexpected").exists())

    def test_headscale_origin(self):
        for host in ("vpn.example.org", "head-scale.test:8443"):
            out = self.call("login", "https://" + host)
            self.assertEqual("login\n--login-server=https://" + host + "\n", out.stdout)
        for value in ("http://test", "https://", "https://host:65536", "https://host:-1",
                      "https://a@b", "https://x/a", "https://x\ny", "https://foo..test",
                      "https://x?key", "https://x;touch unexpected", "https://-test"):
            self.assertEqual(2, self.call("login", value).returncode, value)
        self.assertFalse((self.work/"unexpected").exists())

    def test_controller_status(self):
        self.assertEqual("lifecycle-v1 network-v1", self.call("capabilities").stdout.strip())
        (self.work/"run").mkdir()
        (self.work/"fixture").write_text('{"BackendState":["Running"]}')
        for value in ("stopped", "running", "unexpected"):
            (self.work/"run/daemon.wanted").write_text(value)
            data = json.loads(self.call("doctor").stdout)
            self.assertEqual("unknown" if value == "unexpected" else value, data["wanted"])
            self.assertEqual("Unknown", data["state"])
            self.assertFalse(data["api"])

    def test_routing_controls(self):
        (self.work / "reborn-controller").touch()
        (self.work / "reborn-controller").chmod(0o700)
        engine = self.work / "tailscaled"
        engine.write_text("""#!/bin/sh
case "$1" in
--reborn-capabilities) echo 'routing-v1 session-v1 snapshot-v1 generations-v1 dns-health-v1' ;;
--reborn-dns-health) echo '{"Contract":1,"IPv4":"matched","IPv6":"unassigned"}' ;;
--reborn-network) cat prefs ;;
*) exit 2 ;;
esac
""")
        engine.chmod(0o700)
        (self.work/"cli").write_text("""#!/bin/sh
[ "$1" = set ] || exit 2
echo "$2" >> calls
if [ -f next ]; then mv next prefs; fi
""")
        capabilities = self.call("capabilities").stdout.split()
        self.assertIn("routing-v1", capabilities)
        self.assertIn("dns-health-v1", capabilities)
        self.assertEqual("matched", json.loads(self.call("dns-health-v1").stdout)["IPv4"])
        self.assertEqual(2, self.call("dns-health-v1", "example").returncode)
        for key, flag in [("offerexit", "advertise-exit-node"), ("snat", "snat-subnet-routes")]:
            (self.work/"prefs").write_text(json.dumps({key: False}))
            (self.work/"next").write_text(json.dumps({key: True}))
            result = self.call("network", key, "on")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIs(json.loads(result.stdout)[key], True)
            self.assertEqual("--"+flag+"=true", (self.work/"calls").read_text().splitlines()[-1])
            self.assertNotEqual(0, self.call("network", key, "off").returncode)
        self.assertIn("source NAT", self.call("network", "snat", "off").stderr)

class RedactedEvents(unittest.TestCase):
    def test_events_and_retention(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            scripts = directory / 'scripts'
            scripts.mkdir()
            for name in ('ownership.sh', 'reborn'):
                shutil.copy(ROOT / 'tailscale/scripts' / name, scripts)
            (directory/'settings.sh').write_text('TS_DIR=$PWD')
            def logs():
                return subprocess.run(['sh', scripts/'reborn', 'logs'], cwd=directory, capture_output=True, text=True)
            self.assertNotEqual(logs().returncode, 0)
            path = directory/'run/tailscaled.log'
            path.parent.mkdir()
            path.write_text('control: private-key' + 'x'*70000 + '\n' + 'dns: secret\n'*90 + 'Error https://login.invalid/secret\n')
            self.assertEqual(logs().stdout.splitlines(), ['DNS']*79 + ['Failure signal'])
            script = (ROOT/'tailscale/scripts/keepalive.sh').read_text()
            trim = script[script.index('trim_runtime_log()'):script.index('log_ticks=0')]
            inode = path.stat().st_ino
            subprocess.run(['sh','-c',trim+'trim_runtime_log "$1" 10','sh',path],check=True)
            self.assertEqual((path.stat().st_ino,path.stat().st_size),(inode,0))

    def test_retired_and_unsupported(self):
        api = (ROOT/'tailscale/scripts/tailscaled.api').read_text()
        self.assertNotIn('webclient', api.lower())
        self.assertNotIn('--netfilter-mode',api)
        self.assertNotIn('netfilter',api.lower())
        self.assertNotIn('"$TS_CLI" set',api)
