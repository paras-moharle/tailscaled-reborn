"""Exercise the real service script with private state and an inert test child."""
import concurrent.futures
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1] / "tailscale/scripts"


class Lifecycle(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.bin = self.root / "bin"
        self.bin.mkdir()
        scripts = self.root / "scripts"
        scripts.mkdir()
        for name in ("ownership.sh", "tailscaled.service"):
            shutil.copy(SCRIPTS / name, scripts)
        self.service = scripts / "tailscaled.service"
        self.owner = self.root / "daemon.owner"
        (self.root / "settings.sh").write_text("""
set -e
umask 077
TS_DIR=$PWD
TS_BIN_DIR=$PWD/bin
TS_MOD_DIR=$PWD
TS_RUN_DIR=$PWD/run
TS_LOG_FILE=$PWD/run/log
TS_CLI=$PWD/bin/tailscale
TS_DAEMON_CMD="tailscaled -no-logs-no-support"
log() { :; }
ts_module_status() { echo "$1" > state; }
am() { :; }
busybox() { return 1; }
""")
        subprocess.run(["cc", "-x", "c", "-", "-o", self.bin / "tailscaled"],
                       input=b"""
#include <unistd.h>
#include <stdio.h>
int main(void) {
  FILE *f = fopen("started","a");
  fprintf(f,"%d\\n",getpid()); fclose(f);
  sleep(45);
  return 0;
}
""", check=True)
        (self.bin / "jq").symlink_to(shutil.which("jq"))
        cli = self.bin / "tailscale"
        cli.write_text("""#!/bin/sh
[ -f daemon.owner ] || exit 42
read -r pid rest < daemon.owner
[ "$(readlink "/proc/$pid/exe")" = "$PWD/bin/tailscaled" ] || exit 42
if [ -f unhealthy ]; then echo '{}'; else echo '{"BackendState":"NeedsLogin"}'; fi
""")
        cli.chmod(0o700)
        self.addCleanup(self.reap)

    def reap(self):
        started = self.root / "started"
        if started.exists():
            for pid in started.read_text().splitlines():
                if Path(f"/proc/{pid}/exe").resolve() == self.bin / "tailscaled":
                    os.kill(int(pid), 15)

    def call(self, op):
        return subprocess.run(["sh", self.service, op], cwd=self.root,
                              capture_output=True, timeout=12).returncode

    def test_crash_restart_and_transfer_deferral(self):
        self.assertEqual(0,self.call("start"))
        pid=int(self.owner.read_text().split()[0])
        with (self.root/"transfer.lock").open("a") as f:
            fcntl.flock(f,fcntl.LOCK_SH)
            self.assertEqual(75,self.call("restart"))
            self.assertEqual(75,self.call("stop"))
            self.assertEqual("running",(self.root/"run/daemon.wanted").read_text().strip())
        self.assertEqual(self.bin/"tailscaled",Path(f"/proc/{pid}/exe").resolve())
        os.kill(pid,9)
        self.assertEqual(0,self.call("recover"))
        self.assertNotEqual(pid,int(self.owner.read_text().split()[0]))
        self.assertEqual(0,self.call("stop"))

    def test_generation_integrity_and_foreign_process(self):
        generations=self.root/"generations"
        generations.mkdir()
        image=self.bin/"tailscaled"
        active=hashlib.sha256(image.read_bytes()).hexdigest()
        state=generations/"state.json"
        state.write_text(json.dumps(dict(Active=active,Pending="")))
        (generations/active).write_text("wrong engine")
        self.assertNotEqual(0,self.call("start"))
        shutil.copyfile(image,generations/active)
        state.write_text(json.dumps(dict(Active=active,Pending=active)))
        self.assertNotEqual(0,self.call("recover"))
        state.write_text(json.dumps(dict(Active=active,Pending="")))
        foreign=subprocess.Popen(["sleep","15"])
        try:
            subprocess.run(["sh","-c",'. ./scripts/ownership.sh; ts_record daemon.owner "$1"',"_",str(foreign.pid)],cwd=self.root,check=True)
            self.assertNotEqual(0,self.call("start"))
            self.assertNotEqual(0,self.call("stop"))
            self.assertIsNone(foreign.poll())
        finally:
            foreign.terminate()
            foreign.wait()
        self.assertEqual(0,self.call("start"))
        self.assertEqual(0,self.call("stop"))

    def test_supervisor_missing_budget_survives_restart(self):
        src=(SCRIPTS/"keepalive.sh").read_text()
        functions=src[src.index("_since_update=0"):src.index("while true; do\n\tsleep")]
        (self.root/"run").mkdir()
        self.service.write_text("#!/bin/sh\necho attempt >> tries\nexit 0\n")
        self.service.chmod(0o700)
        cmd="""TS_DIR=$PWD TS_RUN_DIR=$PWD/run TS_SCRIPTS_DIR=$PWD/scripts TS_RUN_LOG_FILE=$PWD/log
ts_module_status(){ :; }
""" + functions + """
for tick in $(seq 1 120); do recover_missing; done
test "$(cat run/recovery.state)" = exhausted
test "$(wc -l < tries)" = 5
"""
        for _ in range(2):
            subprocess.run(["sh","-e","-c",cmd],cwd=self.root,check=True,timeout=5)

    def test_competing_launch_and_pause(self):
        with concurrent.futures.ThreadPoolExecutor(6) as pool:
            self.assertIn(0, list(pool.map(self.call, ["start"] * 6)))
        self.assertEqual(0, self.call("start"))
        self.assertEqual(1, len((self.root / "started").read_text().splitlines()))
        self.assertEqual(0, self.call("stop"))
        self.assertEqual(0, self.call("recover"))
        self.assertEqual(0, self.call("reactivate"))
        self.assertEqual("stopped", (self.root / "run/daemon.wanted").read_text().strip())
        self.assertEqual(1, len((self.root / "started").read_text().splitlines()))

    def test_unhealthy_is_not_duplicate_start(self):
        self.assertEqual(0, self.call("start"))
        (self.root / "unhealthy").touch()
        self.assertNotEqual(0, self.call("recover"))
        self.assertEqual(1, len((self.root / "started").read_text().splitlines()))
        self.assertEqual(0, self.call("stop"))

    def test_foreign_pid_never_signalled(self):
        self.assertEqual(0, self.call("start"))
        record = self.owner.read_text()
        pid, birth, exe = record.split()
        for raw in (f"{pid} stale {exe}", f"{pid} {birth} wrong", "-1 bad bad", "0 bad bad"):
            self.owner.write_text(raw + "\n")
            self.call("stop")
            self.assertEqual(self.bin / "tailscaled", Path(f"/proc/{pid}/exe").resolve())
        self.owner.write_text(record)
        self.assertEqual(0, self.call("stop"))

    def test_locked_does_not_change_intent(self):
        with (self.root / "lifecycle.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertNotEqual(0, self.call("start"))
            self.assertFalse((self.root / "run/daemon.wanted").exists())
        self.assertFalse(self.owner.exists())

    def test_restart_and_suspend(self):
        self.assertEqual(0, self.call("start"))
        old = self.owner.read_text()
        self.assertEqual(0, self.call("restart"))
        self.assertNotEqual(old, self.owner.read_text())
        self.assertEqual(0, self.call("suspend"))
        self.assertEqual("running", (self.root / "run/daemon.wanted").read_text().strip())
        (self.root / "disable").touch()
        self.assertNotEqual(0, self.call("recover"))
        self.assertEqual(2, len((self.root / "started").read_text().splitlines()))

    def test_retire_runtime_preserves_user_data(self):
        source = (SCRIPTS.parents[1] / "uninstall.sh").read_text()
        self.assertNotIn("pm uninstall", source)
        self.assertNotIn("pgrep", source)
        self.assertNotIn("rm -rf", source)
        script = source.replace("TS_DIR=/data/adb/tailscale", "TS_DIR=$PWD")
        self.assertNotIn("/data/", script)
        grant = self.root / "adb-tailnet-v1"
        grant.write_text("fixture")
        # A failed revocation must prevent retirement with an armed grant.
        probe = script.replace('timeout 10 "$TS_DIR/bin/tailscaled" --reborn-adb off -', 'false')
        self.assertNotEqual(0, subprocess.run(["sh","-c",probe],cwd=self.root,timeout=5).returncode)
        self.assertTrue(grant.exists())
        script = script.replace('timeout 10 "$TS_DIR/bin/tailscaled" --reborn-adb off -', 'unlink adb-tailnet-v1')
        self.assertEqual(0, self.call("start"))
        (self.root / "inbox").mkdir()
        for path in ("tailscaled.state", "taildrop.dir", "inbox/pending"):
            (self.root / path).write_text(path)

        def retire():
            return subprocess.run(["sh", "-c", script], cwd=self.root, timeout=10,
                                  capture_output=True).returncode

        with (self.root / "update.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertNotEqual(0, retire())
            self.assertTrue(self.service.exists())
        with (self.root / "lifecycle.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertNotEqual(0, retire())
            self.assertTrue(self.service.exists())
        (self.root / "backups").symlink_to(self.root / "inbox")
        self.assertNotEqual(0, retire())
        (self.root / "backups").unlink()
        self.assertEqual(0, retire())
        self.assertEqual(0, retire())
        self.assertFalse(self.service.exists())
        self.assertEqual(1, len(list(self.root.glob("backups/removed.*/bin/tailscaled"))))
        self.assertEqual("running", (self.root/"run/daemon.wanted").read_text().strip())
        for path in ("tailscaled.state", "taildrop.dir", "inbox/pending"):
            self.assertEqual(path, (self.root / path).read_text())

    def test_hang_rechecks_intent_identity_and_health(self):
        self.assertEqual(self.call("start"), 0)
        identity = self.owner.read_text()
        def repair(token):
            subprocess.run(["sh", self.service, "recover-hang"], cwd=self.root, input=token,
                           text=True, capture_output=True, check=True, timeout=10)
        repair(identity)  # Healthy when the lock is acquired.
        (self.root / "unhealthy").touch()
        repair(identity.replace(" ", " stale ", 1))
        (self.root / "disable").touch()
        repair(identity)
        (self.root / "disable").unlink()
        (self.root / "run/daemon.wanted").write_text("stopped\n")
        repair(identity)
        self.assertEqual(self.owner.read_text(), identity)
        self.assertEqual(self.call("stop"), 0)
        repair(identity)
        self.assertEqual(len((self.root / "started").read_text().splitlines()), 1)

    def test_supervisor_budget_and_update_independence(self):
        src = (SCRIPTS / "keepalive.sh").read_text()
        functions = src[src.index("_since_update=0"):src.index('while true; do\n\tsleep "$INTERVAL"')]
        (self.root / "run").mkdir()
        self.owner.write_text("first\n")
        self.service.write_text('#!/bin/sh\n[ "$1" = recover-hang ] && cat >> attempts\n')
        self.service.chmod(0o700)
        updater = self.service.with_name("tailscaled.update")
        updater.write_text("""#!/bin/sh
[ ! -e /proc/$$/fd/7 ] || exit 1
for i in 1 2 3 4 5 6 7 8 9 10; do
    if [ -e progressed ]; then touch background; exit 0; fi
    sleep .1
done
exit 1
""")
        updater.chmod(0o700)
        result = subprocess.run(["sh", "-ec", functions + """
TS_DIR=$PWD TS_RUN_DIR=$PWD/run TS_SCRIPTS_DIR=$PWD/scripts TS_RUN_LOG_FILE=$PWD/log
_UPDATE_EVERY=1
ts_health() { [ -f healthy ]; }
log_keepalive() { :; }
ts_module_status() { :; }
exec 7>lock
schedule_update
worker=$!
probe_owned
probe_owned
echo second > daemon.owner
probe_owned
probe_owned
[ ! -e attempts ]
touch progressed
wait "$worker"
for n in 1 2 3 4 5 6 7 8 9; do probe_owned; done
[ "$(cat run/recovery.state)" = exhausted ]
[ "$(wc -l < attempts)" = 2 ]
touch healthy
for n in 1 2 3 4 5; do probe_owned; done
[ "$(cat run/recovery.state)" = healthy ]
rm healthy
probe_owned
probe_owned
probe_owned
"""], cwd=self.root, capture_output=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / "background").exists())
        self.assertEqual((self.root / "attempts").read_text().splitlines(), ["second"] * 3)

class AndroidDescriptorTests(unittest.TestCase):
    def test_flock_with_only_standard_descriptors(self):
        # Simulate mksh closing nonstandard descriptors at external exec.
        with tempfile.TemporaryDirectory() as directory:
            wrapper = Path(directory) / "flock"
            wrapper.write_text("#!/bin/sh\nexec /usr/bin/flock \"$@\" 4>&- 5>&- 6>&- 7>&- 8>&- 9>&-\n")
            wrapper.chmod(0o700)
            subprocess.run(["sh", "-ec", """
                . "$1"
                PATH="$PWD:$PATH"
                (exec 9>>life; ts_lock 9; ! flock -n life true)
                flock -n life true
                (exec 5>>transfer 6>>sweep
                 ts_flock -s -n 1 >&5
                 ts_lock 6
                 flock -s -n transfer true
                 ! flock -n transfer true
                 ! flock -n sweep true)
                flock -n transfer true
                flock -n sweep true
            """, "_", str(SCRIPTS / "ownership.sh")], cwd=directory, check=True)
