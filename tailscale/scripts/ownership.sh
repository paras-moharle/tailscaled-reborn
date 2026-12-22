#!/system/bin/sh
# Shared by the daemon, receiver and supervisor. State lives outside the
# transient run directory, which older installers recreated during upgrades.
# Requires the module's private TS_DIR and BusyBox or native flock.
# Android mksh marks exec-opened descriptors close-on-exec. Explicitly
# duplicate the same open file description onto stdout for flock only.
ts_lock() {
    ts_flock -n 1 >&"$1"
}
ts_flock() {
    if command -v flock >/dev/null 2>&1; then
        flock "$@"
    else
        busybox flock "$@"
    fi
}

# /proc stat field 2 can contain spaces and ')'. Strip through its last ') '.
ts_identity() (
    case "$1" in *[!0-9]*|''|0*|1) exit 1 ;; esac
    pid=$1
    IFS= read -r statline < "/proc/$pid/stat" || exit 1
    set -f
    # shellcheck disable=SC2086
    set -- ${statline##*) }
    [ "$#" -ge 20 ] && [ "$1" != Z ] || exit 1
    exe=$(stat -Lc '%d:%i' "/proc/$pid/exe" 2>/dev/null) || exit 1
    IFS= read -r boot < /proc/sys/kernel/random/boot_id || exit 1
    [ -n "$boot" ] || exit 1
    printf '%s %s %s\n' "$pid" "$boot:${20}" "$exe"
)

ts_record() (
    identity=$(ts_identity "$2") || exit 1
    printf '%s\n' "$identity" > "$1.tmp.$$" && mv -f "$1.tmp.$$" "$1"
)

ts_owned() (
    IFS=' ' read -r pid born exe < "$1" || exit 1
    [ -n "$born" ] && [ -n "$exe" ] || exit 1
    [ "$(ts_identity "$pid")" = "$pid $born $exe" ] || exit 1
    printf '%s\n' "$pid"
) 2>/dev/null

# Never escalate against an unverified or replaced process. Re-check before
# each signal. A native pidfd path would eliminate the last check/signal race.
ts_stop() (
    pid=$(ts_owned "$1") || exit 0
    for sig in TERM KILL; do
        [ "$(ts_owned "$1")" = "$pid" ] || exit 0
        kill "-$sig" "$pid" 2>/dev/null || break
        n=0
        while [ "$n" -lt 20 ]; do
            [ "$(ts_owned "$1")" = "$pid" ] || exit 0
            sleep 0.25
            n=$((n + 1))
        done
    done
    [ "$(ts_owned "$1")" != "$pid" ]
)

ts_health() {
    if [ "${TS_HEALTH_FAST:-0}" = 1 ]; then
        timeout 5 "$TS_BIN_DIR/tailscaled" --reborn-health >/dev/null 2>&1
        return $?
    fi
    { timeout 5 "$TS_CLI" status --json 2>/dev/null || echo invalid; } |
        "$TS_BIN_DIR/jq" -e '.BackendState | type == "string" and length > 0' >/dev/null 2>&1
}

# A journal ID is a digest, never an arbitrary pathname.
ts_generation() (
    journal="$TS_DIR/generations/state.json"
    [ -f "$journal" ] || { echo seed; exit 0; }
    [ ! -L "$journal" ] || exit 1
    active=$("$TS_BIN_DIR/jq" -er 'select(.Pending=="") | .Active | select(test("^[0-9a-f]{64}$"))' "$journal") || exit 1
    [ "${#active}" = 64 ] || exit 1
    for image in "$TS_DIR/generations/$active" "$TS_BIN_DIR/tailscaled"; do
        [ -f "$image" ] && [ ! -L "$image" ] || exit 1
        digest=$(sha256sum "$image") || exit 1
        [ "${digest%% *}" = "$active" ] || exit 1
    done
    echo verified
)

# Do not run a newly staged runtime under an old manager image.
ts_promoted() (
[ ! -e "$TS_DIR/.install-pending" ] || exit 1
if [ -f "$TS_DIR/bin/install-boot" ]; then
    boot=$(cat /proc/sys/kernel/random/boot_id) || exit 1
    original=$(cat "$TS_DIR/bin/install-boot") || exit 1
    [ -n "$boot" ] && [ -n "$original" ] && [ "$boot" != "$original" ] || exit 1
    grep -qx 'versionCode=02000000' "$TS_MOD_DIR/module.prop" || exit 1
    expected=$(cat "$TS_DIR/bin/controller.sha256") || exit 1
    promoted=$("$TS_DIR/bin/jq" -er '.engine.Digest' "$TS_MOD_DIR/release.json") || exit 1
    [ "$expected" = "$promoted" ] || exit 1
    actual=$(sha256sum "$TS_DIR/bin/reborn-controller") || exit 1
    [ "${actual%% *}" = "$expected" ] || exit 1
    if [ ! -f "$TS_DIR/generations/state.json" ]; then
        actual=$(sha256sum "$TS_DIR/bin/tailscaled") || exit 1
        [ "${actual%% *}" = "$expected" ] || exit 1
    fi
fi
)
