"""Host-only supervisor workload. No system service, signal or network access."""
from pathlib import Path
from statistics import median
import subprocess
import tempfile
import time

root = Path(__file__).resolve().parents[2]
scripts = Path("tailscale/scripts")
samples = 11


def source(name, old):
    path = scripts / name
    if old:
        return subprocess.check_output(["git", "show", f"d832952:{path}"], cwd=root, text=True)
    return (root / path).read_text()


def trial(directory, old, workload):
    loop = source("keepalive.sh", old)
    loop = loop[loop.index("_since_update=0"):]
    prefix = """
TS_DIR=$PWD TS_RUN_DIR=$PWD TS_MOD_DIR=$PWD TS_RUN_LOG_FILE=$PWD/log TS_SCRIPTS_DIR=$PWD
_UPDATE_EVERY=720 INTERVAL=30
exec 7>lock
n=0; probes=0
sleep(){ n=$((n+1)); if [ "$n" -gt 65 ]; then echo "$probes"; exit; fi; }
receiver_running(){ return 0; }
daemon_running(){ return 0; }
ts_health(){ probes=$((probes+1)); }
wanted_state(){ echo running; }
log_keepalive(){ :; }
ts_module_status(){ :; }
"""
    if workload == "retry":
        prefix += 'daemon_running(){ return 1; }\n'
    if workload == "ownership":
        loop = source("ownership.sh", old) + """
ts_record sample "$$" || exit 1
i=0
while [ "$i" -lt 50 ]; do ts_owned sample >/dev/null || exit 1; i=$((i+1)); done
echo 50
"""
    start = time.perf_counter_ns()
    result = subprocess.check_output(["sh","-c",prefix+loop], cwd=directory, timeout=10)
    elapsed = (time.perf_counter_ns()-start)/1e6
    return elapsed, len((directory/"attempts").read_text().splitlines()) if workload=="retry" else int(result)


if __name__=="__main__":
    for workload in ("ownership","idle","retry"):
        values={True:[],False:[]}
        for i in range(samples):
            for old in (i%2==0,i%2!=0):
                with tempfile.TemporaryDirectory(dir=root/"next/build") as tmp:
                    d=Path(tmp)
                    (d/"attempts").touch()
                    (d/"daemon.owner").write_text("fixture\n")
                    service=d/"tailscaled.service"
                    service.write_text("#!/bin/sh\necho retry >> attempts\nexit 1\n")
                    service.chmod(0o700)
                    elapsed,calls=trial(d,old,workload)
                    assert calls==dict(ownership=50,idle=65 if old else 25,retry=6 if old else 5)[workload], (workload,old,calls)
                    values[old].append(elapsed)
        for old,v in values.items():
            print(workload, "before" if old else "after", "median/max ms",round(median(v),3),round(max(v),3))
