#!/system/bin/sh
#
# Start the Tailscale daemon at boot.
#
# This file must stay inside the module directory. It used to be moved to
# /data/adb/service.d, KernelSU's "general scripts" directory, so the manager
# app could switch the service on and off. That turned out to be a trap: the
# manager's toggle works by truncating the script to zero bytes and removing
# its execute permission, and a script in that state is skipped at boot with
# one line in the log that nobody reads. The phone then came up with no
# daemon at all and no complaint. KernelSU and Magisk both run a module's own
# service.sh, so there is never a reason to move it.

TS_SCRIPTS="/data/adb/tailscale/scripts"
TS_RUN_DIR="/data/adb/tailscale/run"

[ ! -e /data/adb/tailscale/.install-pending ] || exit 1
mkdir -p "$TS_RUN_DIR" 2>/dev/null

# Wait for the boot to complete -- but not forever. The property is compared
# for exactly "1", so a device that reports "01", or a boot where it never
# arrives, used to hang this loop with no daemon started and nothing in the
# log to say why. Five minutes is far longer than any real boot needs.
waited=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
	sleep 1
	waited=$((waited + 1))
	if [ "$waited" -ge 300 ]; then
		echo "$(date +'%H:%M:%S' 2>/dev/null) [Warning]: boot did not complete after 300s; starting anyway" \
			>>"${TS_RUN_DIR}/runs.log" 2>/dev/null
		break
	fi
done

# The network needs a moment after boot before the daemon can reach the
# control plane.
sleep 5

# Replay only the manager-promoted image, after a change of boot ID. A journal
# here owns scripts and settings only. Enrollment and engine generations never
# participate in this transaction.
activate_scripts() (
    set -eu
    umask 077
    base=$1
    root=$2
    src="$base/runtime.next"
    tx="$root/.service-swap"
    for name in update lifecycle transfer receive-sweep supervisor receiver; do
        [ ! -L "$root/$name.lock" ] || exit 1
    done
    exec 8>>"$root/update.lock" 9>>"$root/lifecycle.lock" 4>>"$root/transfer.lock" 5>>"$root/receive-sweep.lock" 6>>"$root/supervisor.lock" 7>>"$root/receiver.lock"
    for fd in 8 9 4 5 6 7; do
        if command -v flock >/dev/null 2>&1; then
            flock -n 1 >&"$fd" || exit 1
        else
            busybox flock -n 1 >&"$fd" || exit 1
        fi
    done
    [ ! -L "$tx" ] && [ ! -L "$root/scripts" ] && [ ! -L "$root/settings.sh" ] || exit 1
    restore_scripts() {
        for part in scripts settings.sh; do
            if [ -e "$tx/$part" ]; then
                [ ! -e "$root/$part" ] || mv "$root/$part" "$tx/rejected-$part" || return 1
                mv "$tx/$part" "$root/$part" || return 1
            fi
        done
        mv "$tx" "$tx.failed.$$"
    }
    if [ -d "$tx" ]; then restore_scripts || exit 1; fi
    [ -d "$src" ] || exit 0
    [ ! -L "$base/runtime.sha256" ] && [ -s "$base/runtime.sha256" ] || exit 1
    [ ! -L "$src" ] && [ ! -L "$src/scripts" ] || exit 1
    [ ! -e "$root/.install-pending" ] || exit 1
    before=$(cat "$base/runtime.boot") || exit 1
    now=$(cat /proc/sys/kernel/random/boot_id) || exit 1
    [ -n "$before" ] && [ -n "$now" ] && [ "$before" != "$now" ] || exit 1
    check_tree() (
        cd "$1" || exit 1
        for item in settings.sh scripts/*; do
            [ -f "$item" ] && [ ! -L "$item" ] && sh -n "$item" || exit 1
        done
        sha256sum settings.sh scripts/* | cmp -s - "$base/runtime.sha256"
    )
    check_tree "$src" || exit 1
    if check_tree "$root"; then exit 0; fi
    [ -f "$root/settings.sh" ] && [ -d "$root/scripts" ] || exit 1
    mkdir "$tx" "$tx/new" "$tx/new/scripts" || exit 1
    trap 'restore_scripts || exit 1' EXIT
    cp "$src/settings.sh" "$tx/new/settings.sh" &&
        cp "$src"/scripts/* "$tx/new/scripts/" &&
        chmod 0755 "$tx/new/scripts" "$tx/new"/scripts/* &&
        chmod 0600 "$tx/new/settings.sh" || exit 1
    if [ -x /system/bin/chcon ]; then
        /system/bin/chcon u:object_r:system_file:s0 "$tx/new/scripts" "$tx/new"/scripts/* || exit 1
    fi
    check_tree "$tx/new" || exit 1
    for part in scripts settings.sh; do
        mv "$root/$part" "$tx/$part" && mv "$tx/new/$part" "$root/$part" || exit 1
    done
    check_tree "$root" || exit 1
    mkdir -p "$root/backups" && [ ! -L "$root/backups" ] || exit 1
    saved=$(mktemp -d "$root/backups/service.XXXXXXXX") || exit 1
    mv "$tx" "$saved/previous" || exit 1
    trap - EXIT
)

promoted_dir=/data/adb/modules/paras-tailscaled
runtime_dir=/data/adb/tailscale
if [ -d "$runtime_dir/.service-swap" ] || [ -d "$promoted_dir/runtime.next" ]; then
    # Check the original controller against the promoted manager before swapping.
    actual=$(sha256sum "$runtime_dir/bin/reborn-controller") || exit 1
    expected=$("$runtime_dir/bin/jq" -er '.engine.Digest' "$promoted_dir/release.json") || exit 1
    [ "${actual%% *}" = "$expected" ] || exit 1
    if ! activate_scripts "$promoted_dir" "$runtime_dir"; then
        echo "Service staging failed. Check module integrity and free space." >>"$TS_RUN_DIR/runs.log"
        [ ! -e "$runtime_dir/.service-swap" ] || exit 1
    fi
fi

# Never retry an uncertain install without confirmation. Reconcile the exact
# monolithic APK only after Android reports the package for the primary user.
confirm_companion() (
    app="$1/app"
    [ ! -L "$1/update.lock" ] && [ ! -e "$1/.skip-tailbridge" ] && [ ! -L "$app" ] &&
        [ -f "$app/replacement-pending" ] && [ ! -L "$app/TailBridge.apk" ] || exit 0
    exec 8>>"$1/update.lock"
    if command -v flock >/dev/null 2>&1; then flock -n 1 >&8 || exit 1
    else busybox flock -n 1 >&8 || exit 1; fi
    apk=$(timeout 10 pm path --user 0 "$2" 2>/dev/null) || exit 1
    case "$apk" in package:/data/app/*/base.apk) ;; *) exit 1 ;; esac
    apk=${apk#package:}
    case "$apk" in *[!a-zA-Z0-9_./~=+-]*|*/../*) exit 1 ;; esac
    [ -f "$apk" ] && [ ! -L "$apk" ] && cmp -s "$apk" "$app/TailBridge.apk" &&
        mv "$app/replacement-pending" "$app/replacement-accepted"
)
confirm_companion "$runtime_dir" com.tailbridge || echo "Companion verification pending" >>"$TS_RUN_DIR/runs.log"

# Start the daemon, the Taildrop receiver and the supervisor that keeps them
# alive.
(
    export TS_DIR=/data/adb/tailscale
    export TS_MOD_DIR=/data/adb/modules/paras-tailscaled
    . "$TS_SCRIPTS/ownership.sh"
    ts_promoted
) || exit 1
# A same-engine refresh stages only the receiver under the manager's module.
# Apply atomically before any service starts. Never remove a working receiver.
promote_receiver() (
    candidate="$1/receiver.next"
    [ -f "$candidate" ] && [ ! -L "$candidate" ] || return 1
    IFS= read -r expected < "$1/receiver.sha256" || return 1
    dest="$TS_SCRIPTS/tailscaled.receive"
    [ -f "$dest" ] && [ ! -L "$dest" ] || return 1
    current=$(sha256sum "$dest") || return 1
    [ "${current%% *}" != "$expected" ] || return 0
    exec 7>>"$2/receiver.lock" 8>>"$2/receive-sweep.lock"
    if command -v flock >/dev/null 2>&1; then
        flock -n 1 >&7 && flock -n 1 >&8 || return 1
    else
        busybox flock -n 1 >&7 && busybox flock -n 1 >&8 || return 1
    fi
    tmp=$(mktemp "$TS_SCRIPTS/.receive.XXXXXXXX") || return 1
    trap 'rm -f "$tmp"' EXIT
    cp "$candidate" "$tmp" && chmod 0755 "$tmp" || return 1
    if [ -x /system/bin/chcon ]; then
        /system/bin/chcon u:object_r:system_file:s0 "$tmp" || return 1
    fi
    digest=$(sha256sum "$tmp") || return 1
    [ "${digest%% *}" = "$expected" ] && sh -n "$tmp" && mv -f "$tmp" "$dest"
)
module=/data/adb/modules/paras-tailscaled
if [ -e "$module/receiver.next" ]; then
    promote_receiver "$module" /data/adb/tailscale ||
        echo "Receiver update failed. Keeping the prior receiver." >>"$TS_RUN_DIR/runs.log"
fi
if [ -f /data/adb/tailscale/generations/state.json ]; then
    "$TS_SCRIPTS/tailscaled.update" recover || exit 1
fi
"$TS_SCRIPTS/start.sh" || exit 1

# Keep the daemon binary current. This runs in the background: it can take
# minutes on a slow link, and the daemon must not wait for it. The updater
# has its own timeouts, its own health check and its own rollback.
( "$TS_SCRIPTS/tailscaled.update" run --scheduled >>"/dev/null" 2>&1 & )
