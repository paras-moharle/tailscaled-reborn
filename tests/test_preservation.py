"""Run only bounded fragments with private files and synthetic command responses."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from hashlib import sha256

ROOT = Path(__file__).resolve().parents[1]


class PreservationTests(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def run_shell(self, code):
        return subprocess.run(["sh", "-c", code], cwd=self.work, capture_output=True,
                              env={"PATH": "/usr/bin:/bin"}, timeout=5)

    def test_replacement(self):
        installer = (ROOT / "customize.sh").read_text()
        section = installer.split('APP_APK="$TS_DIR/app/TailBridge.apk"', 1)[1].split('ui_print ""', 1)[0]
        (self.work / "app").mkdir()
        (self.work / "app/TailBridge.apk").write_bytes(b"inert")
        marker = self.work / "app/replacement-pending"
        marker.touch()
        interrupted = self.run_shell("""
            TS_DIR=$PWD
            APP_APK="$PWD/app/TailBridge.apk"
            set_perm() { :; }
            pm() { exit 77; }
        """ + section)
        self.assertEqual(77, interrupted.returncode)
        self.assertTrue(marker.exists())
        for rc in (1, 0):
            with self.subTest(rc=rc):
                calls = self.work / "calls"
                calls.write_text("")
                result = self.run_shell(f"""
                    TS_DIR=$PWD
                    APP_APK="$PWD/app/TailBridge.apk"
                    ui_print() {{ echo "$*"; }}
                    set_perm() {{ :; }}
                    unzip() {{ exit 99; }}
                    pm() {{ echo "$*" >> calls; return {rc}; }}
                """ + section)
                self.assertEqual(result.returncode, 0, result.stderr)
                commands = calls.read_text().splitlines()
                self.assertEqual(len(commands), 1)
                self.assertTrue(commands[0].startswith("install -r "))
                self.assertNotIn("-d", commands[0].split())
                self.assertNotIn("-g", commands[0].split())
                self.assertIn("--pkg com.tailbridge -S 5", commands[0])
                self.assertNotIn(b"TailBridge installed.", result.stdout)
                self.assertTrue(marker.exists())
                self.assertFalse((marker.parent / "replacement-accepted").exists())

    def test_interrupted_pm_reconciliation(self):
        installer = (ROOT / "customize.sh").read_text()
        section = installer.split('APP_APK="$TS_DIR/app/TailBridge.apk"', 1)[1].split('ui_print ""', 1)[0]
        section = section.replace("/data/app/", "installed/")
        (self.work / "installed/package").mkdir(parents=True)
        (self.work / "old/app").mkdir(parents=True)
        (self.work / "old/app/replacement-pending").touch()
        (self.work / "app").mkdir()
        (self.work / "app/TailBridge.apk").write_bytes(b"candidate")
        for data, answer, expected in [
            (b"candidate", "package:installed/package/base.apk", True),
            (b"different", "package:installed/package/base.apk", False),
            (b"candidate", "package:installed/package/base.apk\npackage:installed/split/base.apk", False),
            (b"candidate", "", False),
        ]:
            with self.subTest(data=data, answer=answer):
                (self.work / "installed/package/base.apk").write_bytes(data)
                (self.work / "app/replacement-pending").touch()
                accepted = self.work / "app/replacement-accepted"
                accepted.unlink(missing_ok=True)
                result = self.run_shell(f"""
                    TS_DIR=$PWD
                    APP_APK="$PWD/app/TailBridge.apk"
                    backup=$PWD/old
                    ui_print() {{ :; }}
                    set_perm() {{ :; }}
                    timeout() {{ shift; "$@"; }}
                    pm() {{
                        if [ "$*" = "path --user 0 com.tailbridge" ]; then
                            echo '{answer}'
                        else
                            echo "attempt" >> attempts
                            return 1
                        fi
                    }}
                """ + section)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(expected, accepted.exists())
                self.assertEqual(not expected, (self.work / "attempts").exists())
                (self.work / "attempts").unlink(missing_ok=True)
                self.assertEqual(not expected, (self.work / "app/replacement-pending").exists())

    def drain(self, inject=""):
        source = (ROOT / "tailscale/scripts/tailscaled.receive").read_text()
        functions = source[source.index("copy_out() {"):source.index("# Consecutive failures")]
        for folder in ("out", "drop", "inbox"):
            (self.work / folder).mkdir(exist_ok=True)
        return self.run_shell("""
            DEST="$PWD/out" INBOX="$PWD/inbox" DROP_DIR="$PWD/drop"
            TS_RUN_DIR="$PWD" TS_BIN_DIR="$PWD" COLLECT_V1=1
            cat > tailscaled <<'PUBLISH'
#!/bin/sh
[ "$1" = --reborn-publish ] || exit 1
[ ! -e refuse ] || exit 1
name=$4
[ ! -e "$3/$name" ] || name=second-$4
mv -n "$2/$4" "$3/$name" && [ ! -e "$2/$4" ] && echo "$name"
PUBLISH
            chmod +x tailscaled
            exec 5>>transfer.lock 6>>receive-sweep.lock
            timeout() { return 0; }
            notify() { echo "$1" >> notifications; }
            log_line() { :; }
        """ + functions + inject + "\ndrain")

    def test_independent_deliveries(self):
        for folder, data in [("out", b"prior"), ("drop", b"alpha"), ("inbox", b"bravo")]:
            (self.work / folder).mkdir()
            (self.work / folder / "same.txt").write_bytes(data)
        result = self.drain()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertCountEqual([sha256(f.read_bytes()).digest() for f in (self.work / "out").iterdir()],
                              [sha256(b).digest() for b in (b"prior", b"alpha")])
        # Historical CLI leftovers could be truncated ordinary filenames.
        self.assertEqual((self.work/"inbox/same.txt").read_bytes(), b"bravo")
        self.assertEqual((self.work / "notifications").read_text(), "1\n")

    def test_identical_bytes(self):
        for folder in ("drop", "inbox"):
            (self.work / folder).mkdir()
            (self.work / folder / "same").write_bytes(b"x")
        self.drain()
        self.assertEqual([p.read_bytes() for p in (self.work / "out").iterdir()], [b"x"])
        self.assertEqual((self.work/"inbox/same").read_bytes(), b"x")

    def test_skipped_move_preserves_pending(self):
        (self.work / "drop").mkdir()
        pending = self.work / "drop/item"
        pending.write_bytes(b"keep")
        self.drain("touch refuse")
        self.assertEqual(pending.read_bytes(), b"keep")
        self.assertFalse((self.work / "notifications").exists())
        self.assertFalse((self.work / "last-received").exists())

    def test_link_and_incomplete_entries_are_left_alone(self):
        drop = self.work / "drop"
        drop.mkdir()
        private = self.work / "outside"
        private.write_bytes(b"untouched")
        (drop / "link").symlink_to(private)
        (drop / "working.partial").write_bytes(b"pending")
        (drop / "pending.deleted").write_bytes(b"marker")
        (drop / ".hidden").write_bytes(b"complete")
        self.drain()
        self.assertEqual(private.read_bytes(), b"untouched")
        self.assertTrue((drop / "link").is_symlink())
        self.assertEqual((drop / "working.partial").read_bytes(), b"pending")
        self.assertEqual((drop / "pending.deleted").read_bytes(), b"marker")
        self.assertEqual((self.work / "out/.hidden").read_bytes(), b"complete")
        self.assertEqual((self.work / "notifications").read_text(), "1\n")

    def test_failed_move_does_not_notify(self):
        (self.work / "drop").mkdir()
        source = self.work / "drop/new file"
        source.write_bytes(b"hold")
        self.drain("touch refuse")
        self.assertEqual(source.read_bytes(), b"hold")
        self.assertFalse((self.work / "notifications").exists())

class ManualReceive(unittest.TestCase):
    def test_once(self):
        import fcntl
        import json
        import time
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        scripts = root/'scripts'
        scripts.mkdir()
        for name in ('reborn', 'ownership.sh', 'tailscaled.receive'):
            p = scripts/name
            p.write_text((ROOT/'tailscale/scripts'/name).read_text().replace('#!/system/bin/sh', '#!/bin/sh'))
            p.chmod(0o700)
        (root/'settings.sh').write_text("""
TS_DIR=$PWD TS_BIN_DIR=$PWD TS_CLI=$PWD/cli TS_RUN_DIR=$PWD
TS_RUN_LOG_FILE=$PWD/log TS_TAILDROP_DIR=$PWD/out TS_DROP_DIR=$PWD/drop
""")
        for name, body in {
            'cli': 'echo get >> calls; test ! -e offline',
            'am': 'echo notify >> alerts',
            'tailscaled': """
case "$1" in
--reborn-capabilities) [ ! -e unsupported ] && echo publish-v1 collect-v1 ;;
--reborn-collect)
    echo collect >> calls
    if [ -e pause ]; then
        echo collecting > stage
        while [ ! -e next ]; do sleep 0.02; done
    fi
    [ ! -e offline ] || exit 124
    [ ! -e verified ] || { mv verified "$2/collected" && echo collected; }
    exit 0 ;;
--reborn-publish)
    [ -f /proc/self/fd/5 ] && [ -f /proc/self/fd/6 ] || exit 1
    echo publish >> calls
    if [ -e pause ]; then
        echo publishing > stage
        while [ ! -e finish ]; do sleep 0.02; done
    fi
    [ "$4" != stuck ] || exit 1
    name=$4
    [ ! -e "$3/$name" ] || name=second-${2##*/}
    mv -n "$2/$4" "$3/$name" && echo "$name" ;;
*) exit 2 ;;
esac"""
        }.items():
            p = root/name
            p.write_text('#!/bin/sh\n'+body+'\n')
            p.chmod(0o700)

        def check(code, **fields):
            r = subprocess.run([scripts/'reborn', 'receive'], cwd=root, timeout=5,
                               env={'PATH':str(root)+':/usr/bin:/bin'}, capture_output=True)
            self.assertEqual(code, r.returncode, r.stderr)
            self.assertEqual(dict(contract=1, **fields), json.loads(r.stdout))
        for folder in ('drop','inbox','out'):
            (root/folder).mkdir()
            (root/folder/'same').write_text(folder)
        with (root/'receive-sweep.lock').open('w') as lock:
            fcntl.flock(lock,fcntl.LOCK_EX)
            check(1,error='busy')
        (root/'unsupported').touch()
        check(1,error='publisher unavailable')
        (root/'unsupported').unlink()
        self.assertFalse((root/'calls').exists())
        (root/'verified').write_text('verified')
        with (root/'transfer.lock').open('w') as lock:
            fcntl.flock(lock,fcntl.LOCK_EX)
            check(1,error='busy')
        self.assertFalse((root/'calls').exists())
        stuck = root/'drop/stuck'
        stuck.write_text('retain')
        check(1,published=2,pending=1,collection='ok')
        self.assertEqual('retain', stuck.read_text())
        self.assertEqual({'out','drop','verified'}, {p.read_text() for p in (root/'out').iterdir()})
        self.assertEqual('inbox', (root/'inbox/same').read_text())
        stuck.rename(root/'drop/recovered')
        check(0,published=1,pending=0,collection='ok')
        check(0,published=0,pending=0,collection='ok')
        (root/'offline').touch()
        check(1,published=0,pending=0,collection='failed')
        self.assertEqual('inbox', (root/'inbox/same').read_text())
        self.assertEqual(['notify','notify'], (root/'alerts').read_text().splitlines())
        (root/'offline').unlink()
        (root/'drop/normal').write_text('normal')
        (root/'pause').touch()
        # Stop after the first actual automatic sweep instead of starting the watch.
        auto = scripts/'auto'
        auto.write_text((scripts/'tailscaled.receive').read_text().replace('while :; do\n    automatic',
            'wait_for_incoming() { exit 0; }\nwhile :; do\n    automatic'))
        auto.chmod(0o700)
        with subprocess.Popen([auto,'run'],cwd=root,env={'PATH':str(root)+':/usr/bin:/bin'}) as child:
            try:
                for stage,release in [('collecting','next'),('publishing','finish')]:
                    for _ in range(150):
                        if (root/'stage').exists() and (root/'stage').read_text().strip()==stage:
                            break
                        time.sleep(0.02)
                    else: self.fail(stage)
                    with (root/'transfer.lock').open('a') as transfer:
                        with self.assertRaises(BlockingIOError):
                            fcntl.flock(transfer,fcntl.LOCK_EX|fcntl.LOCK_NB)
                        fcntl.flock(transfer,fcntl.LOCK_SH|fcntl.LOCK_NB)
                    check(1,error='busy')
                    (root/release).touch()
                self.assertEqual(child.wait(timeout=4),0)
            finally:
                for name in ('next','finish'): (root/name).touch()
                child.kill()
        self.assertEqual((root/'receiver.health').read_text().strip(),'published 0')
        self.assertEqual((root/'out/normal').read_text(),'normal')
        self.assertEqual(len((root/'alerts').read_text().splitlines()),3)
        check(0,published=0,pending=0,collection='ok')

    def test_automatic_health_and_denied_notifications(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        source = (ROOT/'tailscale/scripts/tailscaled.receive').read_text()
        functions = source[source.index('# Consecutive failures'):source.index('# ---------------------------------------------------------------- singleton')]
        script = functions + """
TS_RUN_DIR=$PWD
timeout() { echo denied >> notifications; return 1; }
collect() { echo "$outcome"; }
sleep() { echo "$1" >> delays; }
wait_for_incoming() { :; }
for outcome in empty failed partial busy storage failed failed failed failed published failed empty; do
    automatic
    cat receiver.health
done
"""
        r = subprocess.run(['sh','-c',script],cwd=root,capture_output=True,text=True,timeout=4)
        self.assertEqual(r.returncode,0,r.stderr)
        self.assertEqual(r.stdout.splitlines(),['empty 0','failed 1','partial 2','partial 2','storage 3',
            'failed 4','failed 5','failed 6','failed 6','published 0','failed 1','empty 0'])
        self.assertEqual((root/'notifications').read_text(),'denied\n')
        self.assertEqual((root/'delays').read_text().splitlines(),['2','4','2','8','16','32','64','64','2'])
