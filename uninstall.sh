#!/system/bin/sh
# Only retire the managed runtime. Enrollment, queues and companion are user data.
set -eu
umask 077
TS_DIR=/data/adb/tailscale
[ ! -L "$TS_DIR" ] || exit 1
[ -d "$TS_DIR" ] || exit 0
for part in adb-tailnet-v1 adb-tailnet-v1.local adb-tailnet-v1.attempt scripts scripts/ownership.sh update.lock lifecycle.lock inotify.lock backups bin settings.sh app run \
    supervisor.owner receiver.owner daemon.owner inotify.owner; do
    [ ! -L "$TS_DIR/$part" ] || exit 1
done
# A second invocation after successful removal has nothing to retire.
if [ ! -d "$TS_DIR/scripts" ] && [ ! -e "$TS_DIR/bin" ]; then exit 0; fi
[ -f "$TS_DIR/scripts/ownership.sh" ] || exit 1
# shellcheck source=tailscale/scripts/ownership.sh
. "$TS_DIR/scripts/ownership.sh"
exec 8>>"$TS_DIR/update.lock"
ts_lock 8 || exit 1
[ ! -e "$TS_DIR/.install-pending" ] || exit 1
exec 9>>"$TS_DIR/lifecycle.lock"
ts_lock 9 || exit 1
exec 6>>"$TS_DIR/inotify.lock"
ts_lock 6 || exit 1
# Reinstallation must never inherit an old boot debugging grant. The fixed
# off operation takes only the ADB lock and checks the owned property token.
if [ -f "$TS_DIR/adb-tailnet-v1" ] || [ -f "$TS_DIR/adb-tailnet-v1.local" ]; then
    timeout 10 "$TS_DIR/bin/tailscaled" --reborn-adb off - >/dev/null || exit 1
    [ ! -e "$TS_DIR/adb-tailnet-v1" ] && [ ! -e "$TS_DIR/adb-tailnet-v1.local" ] || exit 1
fi
mkdir -p "$TS_DIR/backups" "$TS_DIR/run"
archive=$(mktemp -d "$TS_DIR/backups/removed.XXXXXXXX")
for role in supervisor inotify receiver daemon; do
    ts_stop "$TS_DIR/$role.owner" || exit 1
done
# Leave the ownership helper available until the final rename for safe retry.
for part in adb-tailnet-v1.attempt app settings.sh bin scripts; do
    if [ -e "$TS_DIR/$part" ]; then
        mv "$TS_DIR/$part" "$archive/$part" || exit 1
    fi
done
echo 'Runtime retired. Tailscale state, files and TailBridge have been retained.'
