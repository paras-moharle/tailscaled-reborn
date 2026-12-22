"""Run only under unshare -Urn. All daemon state is ephemeral and local."""
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import tempfile
import time


def benchmark(label, command, env, work):
    wall, cpu, peak = [], [], []
    for _ in range(30):
        start = time.monotonic()
        with subprocess.Popen(command, env=env, cwd=work, stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL) as child:
            _, status, usage = os.wait4(child.pid, 0)
            child.returncode = os.waitstatus_to_exitcode(status)
            if child.returncode:
                raise RuntimeError(f"{label} failed with exit {child.returncode}")
        wall.append((time.monotonic() - start) * 1000)
        cpu.append((usage.ru_utime + usage.ru_stime) * 1000)
        peak.append(usage.ru_maxrss)
    print(label, "median ms, p95 ms, median CPU ms, median peak KiB",
          round(statistics.median(wall), 2), round(sorted(wall)[28], 2),
          round(statistics.median(cpu), 2), statistics.median(peak))


def run(root, work):
    sock = str(work / "ts.sock")
    env = dict(PATH="/usr/bin:/bin", HOME=str(work), TS_NO_LOGS_NO_SUPPORT="true",
               ISOLATED_SOCKET=sock)
    start = time.monotonic()
    command = ["/usr/bin/tailscaled", "--tun=userspace-networking", "--state=mem:",
               "--statedir=" + str(work), "--socket=" + sock, "--port=0", "--no-logs-no-support"]
    with subprocess.Popen(command, cwd=work, env=env, stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL) as daemon:
        try:
            cli = ["/usr/bin/tailscale", "--socket=" + sock, "status", "--json"]
            for _ in range(150):
                if daemon.poll() is not None:
                    raise RuntimeError("Isolated daemon exited")
                result = subprocess.run(cli, capture_output=True, env=env, timeout=3)
                if result.returncode == 0 and json.loads(result.stdout)["BackendState"] == "NeedsLogin":
                    break
                time.sleep(0.05)
            else:
                raise RuntimeError("Isolated status unavailable")
            print("Daemon ready ms", round((time.monotonic() - start) * 1000))
            status = Path(f"/proc/{daemon.pid}/status").read_text().splitlines()
            print(next(line for line in status if line.startswith("VmRSS")))
            (root / "cli.json").write_bytes(result.stdout)
            benchmark("CLI", cli, env, work)
            benchmark("LocalAPI test executable", [str(root / "live"), "-test.run=^TestLive$"], env, work)
            (root / "live.json").write_bytes((work / "snapshot.json").read_bytes())
        finally:
            daemon.terminate()
            try:
                daemon.wait(timeout=10)
            except subprocess.TimeoutExpired:
                daemon.kill()


if __name__ == "__main__":
    interfaces = {line.split(":")[0].strip() for line in Path("/proc/net/dev").read_text().splitlines()[2:]}
    if (os.getuid() != 0 or os.readlink("/proc/self/ns/net") == os.environ["ORIGINAL_NET"]
            or interfaces != {"lo"}):
        raise SystemExit("Run inside a fresh, disconnected user and network namespace")
    os.umask(0o077)
    directory = Path(sys.argv[1]).resolve(strict=True)
    if directory.stat().st_mode & 0o077:
        raise SystemExit("Use a private temporary directory")
    with tempfile.TemporaryDirectory(dir=directory) as scratch:
        run(directory, Path(scratch))
