#!/system/bin/sh
#
# Supervisor for the daemon and the Taildrop receiver.
#
# The boot script runs once. Anything that killed the daemon after that left
# the phone with no Tailscale at all: no daemon, no receiver, and nothing
# anywhere saying so. The only symptom was the app reporting that the local
# socket was refused, which reads like a broken module rather than a process
# that is simply not running.
#
# This loop is the missing supervisor. It restarts the daemon if it dies, and
# the receiver with it, because the receiver is what collects files that
# arrive from a desktop -- and the daemon reports a send as successful the
# moment the file is handed over. A dead receiver therefore means sends that
# look fine and arrive nowhere.
#
# Two things are respected, because the user asked for them:
#
#   - the `disable` file in the module directory switches the daemon off;
#   - a daemon that was switched off on purpose (the app's toggle) is left
#     alone, which is why tailscaled.service records the wanted state.
#
# Started detached by start.sh, so it outlives the boot script. It is run
# without `set -e` on purpose: a failed `pgrep` is an ordinary answer, not a
# reason to end the loop.

DIR=$(dirname "$(realpath "$0")")
# shellcheck source=../settings.sh
. "$DIR"/../settings.sh

set +e

# How often to look. Short enough that a dead daemon is noticed quickly,
# stable API probes are spaced three cycles apart.
INTERVAL=30
. "$DIR/ownership.sh"
exec 7>"$TS_DIR/supervisor.lock"
ts_lock 7 || exit 1
ts_record "$TS_DIR/supervisor.owner" "$$" || exit 1
trap 'exit 0' INT TERM
trap 'rm -f "$TS_DIR/supervisor.owner"' EXIT

daemon_running() { ts_owned "$TS_DIR/daemon.owner" >/dev/null; }
receiver_running() { ts_owned "$TS_DIR/receiver.owner" >/dev/null; }

wanted_state() {
	if [ -f "${TS_RUN_DIR}/daemon.wanted" ]; then
		cat "${TS_RUN_DIR}/daemon.wanted" 2>/dev/null
	else
		echo "running"
	fi
}

log_keepalive() {
	CURRENT_TIME=$(date +"%H:%M:%S")
	echo "${CURRENT_TIME} [${1}]: ${2}" >>"${TS_RUN_LOG_FILE}" 2>/dev/null
}

# The update check, every few hours.
#
# The boot script runs it once, and at boot the network is usually not up
# yet. The updater waits for the feed now, but a phone that stays offline
# for longer than that would still miss the check until its next boot.
# This is the second chance.
# How many of the supervisor's cycles make an hour, and how many hours
# between update checks.
_UPDATE_CHECK_HOURS="${TS_UPDATE_CHECK_EVERY_HOURS:-6}"
_CYCLES_PER_HOUR=$(( 3600 / INTERVAL ))
[ "$_CYCLES_PER_HOUR" -ge 1 ] || _CYCLES_PER_HOUR=1
_UPDATE_EVERY=$(( _CYCLES_PER_HOUR * _UPDATE_CHECK_HOURS ))
_since_update=0
failures=0
skip=0

# Three failed probes of one identity, at most two attempts per incident.
# Preserve the budget across a restart until five consecutive healthy cycles.
misses=0
attempts=0
healthy=0
observed=''
reported=''
save_budget() {
    printf '%s %s %s\n' "$boot" "$failures" "$attempts" > "$TS_RUN_DIR/budget.tmp.$$" &&
        mv -f "$TS_RUN_DIR/budget.tmp.$$" "$TS_RUN_DIR/recovery.budget"
}
clear_budget() {
    if [ -e "$TS_RUN_DIR/recovery.budget" ]; then rm -f "$TS_RUN_DIR/recovery.budget"; fi
}
load_budget() {
    failures=0; attempts=0; skip=0
    if [ -f "$TS_RUN_DIR/recovery.budget" ] &&
       read -r prior crashes hangs < "$TS_RUN_DIR/recovery.budget" && [ "$prior" = "$boot" ]; then
        case "$crashes:$hangs" in [0-5]:[0-2]) failures=$crashes; attempts=$hangs; skip=$(((1 << failures) - 1)) ;; esac
    fi
}
recover_missing() {
    healthy=0; misses=0; idle=0
    if [ "$failures" -ge 5 ]; then report_recovery exhausted; return; fi
    report_recovery missing
    if [ "$skip" -gt 0 ]; then skip=$((skip - 1)); return 0; fi
    ts_module_status stopped
    failures=$((failures + 1))
    save_budget || { report_recovery exhausted; return 1; }
    skip=$(((1 << failures) - 1))
    if "$TS_SCRIPTS_DIR/tailscaled.service" recover 7>&- >>"$TS_RUN_LOG_FILE" 2>&1; then
        report_recovery recovering
    else
        if [ "$?" -eq 75 ]; then
            failures=$((failures - 1)); skip=1; save_budget
        else
            log_keepalive Warning "Recovery failed. Skipping $skip cycles."
        fi
    fi
}
boot=unknown
IFS= read -r boot < /proc/sys/kernel/random/boot_id || exit 1
idle=0
report_recovery() {
    [ "$reported" != "$1" ] || return 0
    printf '%s\n' "$1" > "$TS_RUN_DIR/recovery.tmp.$$" &&
        mv -f "$TS_RUN_DIR/recovery.tmp.$$" "$TS_RUN_DIR/recovery.state" &&
        reported=$1
}
reset_recovery() {
    misses=0
    attempts=0
    healthy=0
    observed=''
    report_recovery "$1"
}
probe_owned() {
    IFS= read -r identity < "$TS_DIR/daemon.owner" || return
    if ts_health; then
        if [ "$healthy" = 0 ] || [ "$healthy" -ge 5 ]; then
            printf '%s %s\n' "$(date +%s)" "$identity" > "$TS_RUN_DIR/last-health.tmp.$$" && mv -f "$TS_RUN_DIR/last-health.tmp.$$" "$TS_RUN_DIR/last-health"
        fi
        misses=0
        # Revalidate an opted-in private endpoint once after a healthy start.
        # Never loop on failed setup or on externally changed debugging state.
        if [ "$healthy" = 1 ] && [ -f "$TS_DIR/adb-tailnet-v1" ] && [ "${adb_checked:-}" != "$identity" ]; then
            adb_checked=$identity
            timeout 10 "$TS_BIN_DIR/tailscaled" --reborn-adb restore - 7>&- >/dev/null 2>&1 || :
        fi
        healthy=$((healthy + 1))
        if [ "$healthy" -ge 5 ]; then
            healthy=5
            attempts=0
            failures=0
            skip=0
            clear_budget
        fi
        report_recovery healthy
        if [ "$healthy" -eq 1 ]; then ts_module_status running; fi
        return
    fi
    healthy=0
    if [ "$observed" != "$identity" ]; then
        observed=$identity
        misses=0
    fi
    misses=$((misses + 1))
    if [ "$attempts" -ge 2 ]; then
        if [ "$reported" != exhausted ]; then log_keepalive Error "Daemon recovery exhausted."; fi
        report_recovery exhausted
        return
    fi
    report_recovery degraded
    [ "$misses" -ge 3 ] || return 0
    misses=0
    attempts=$((attempts + 1))
    save_budget || return 1
    report_recovery recovering
    if printf '%s\n' "$identity" | "$TS_SCRIPTS_DIR/tailscaled.service" recover-hang 7>&- >>"$TS_RUN_LOG_FILE" 2>&1; then
        return 0
    elif [ "$?" -eq 75 ]; then
        attempts=$((attempts - 1))
        save_budget
    else
        log_keepalive Warning "Unresponsive daemon recovery attempt failed."
    fi
}

schedule_update() {
    _since_update=$((_since_update + 1))
    [ "$_since_update" -ge "$_UPDATE_EVERY" ] || return 0
    _since_update=0
    # The controller serializes activation. Never inherit the supervisor lock.
    "$TS_SCRIPTS_DIR/tailscaled.update" run --scheduled 7>&- </dev/null >>"$TS_RUN_LOG_FILE" 2>&1 &
}

# Check on existing wakeups. Truncate in place so O_APPEND writers
# retain the same inode. Never follow links or truncate a hard-linked file.
trim_runtime_log() {
    [ -f "$1" ] && [ ! -L "$1" ] || return 0
    info=$(stat -c '%h:%s' "$1" 2>/dev/null) || return 0
    case "$info" in 1:*) [ "${info#*:}" -le "$2" ] || : > "$1" ;; esac
}
log_ticks=0
load_budget
while true; do
	sleep "$INTERVAL" 7>&-
    log_ticks=$((log_ticks+1))
    if [ "$log_ticks" -ge 5 ]; then
        log_ticks=0
        trim_runtime_log "$TS_RUN_DIR/tailscaled.log" 5242880
        trim_runtime_log "$TS_RUN_LOG_FILE" 2097152
    fi

	# settings.sh was sourced once, at boot. Its clock is a snapshot, and a
	# supervisor that runs for days would otherwise log every line at the
	# minute it started.
	if [ ! -e "$TS_RUN_DIR/recovery.budget" ]; then failures=0; attempts=0; skip=0; fi

	# The module's own off switch.
	if [ -f "${TS_MOD_DIR}/disable" ]; then
		# Also stop a daemon that is still up. The inotify watcher normally
		# does this the moment the file appears, but it is a separate process
		# and may itself be dead -- and then disabling the module would leave
		# Tailscale running, which is the opposite of what the toggle says.
		if daemon_running; then
			"${TS_SCRIPTS_DIR}/tailscaled.service" suspend 7>&- >>"${TS_RUN_LOG_FILE}" 2>&1
		fi
		reset_recovery disabled
		ts_module_status stopped
		continue
	fi

	# Whether the user wants the daemon up. A stopped daemon is not a
	# stopped module: the receiver and the supervisor are module work, and
	# they are looked after in every cycle the module is enabled.
	_want_daemon=1
	if [ "$(wanted_state)" != "running" ]; then
		_want_daemon=0
	fi

    if [ "$_want_daemon" != 1 ]; then
        reset_recovery stopped
        healthy=0; failures=0; skip=0; idle=0
        clear_budget
    elif daemon_running; then
        # Always check identity. Only sample LocalAPI every third stable cycle.
        IFS= read -r current_owner < "$TS_DIR/daemon.owner" || current_owner=''
        if [ "$current_owner" != "$last_owner" ]; then
            healthy=0; idle=0; last_owner=$current_owner
            TS_HEALTH_FAST=0
            case " $(timeout 4 "$TS_BIN_DIR/tailscaled" --reborn-capabilities 2>/dev/null) " in
                *" service-v1 "*) TS_HEALTH_FAST=1 ;;
            esac
        fi
        if [ "$idle" -gt 0 ]; then idle=$((idle - 1))
        else
            probe_owned
            if [ "$healthy" -ge 5 ]; then idle=2; fi
        fi
    else
        recover_missing
    fi
    if [ "$_want_daemon" = 1 ]; then schedule_update; fi

	if ! receiver_running; then
		log_keepalive "Warning" "The Taildrop receiver was not running; starting it again."
		"${TS_SCRIPTS_DIR}/tailscaled.receive" run 7>&- >>"${TS_RUN_LOG_FILE}" 2>&1 &
		sleep 2
		if receiver_running; then
			log_keepalive "Info" "The Taildrop receiver is running again."
		else
			log_keepalive "Error" "The Taildrop receiver did not come back up."
		fi
	fi
done
