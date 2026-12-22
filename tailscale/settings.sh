#!/system/bin/sh
#
# `set -e` is on, and this file is *sourced* by every script in the module, so
# it applies to the sourcing shell too. That makes any command here that
# fails fatal: the script that sourced us dies before it has printed
# anything, which is the worst possible moment to fail silently. Every
# command below is therefore written to survive its own failure.
set -e

# Files this module writes are root's alone until something proves
# otherwise. Every file created after this line inherits this PERMISSION:
# 077 removes group and other, so a log, a store or a token file lands at
# 0600 and nothing readable-but-rootless can open it. The old install ran
# at the caller's umask, which was 0666/0722 depending on who sourced us,
# which is how a private file readable by every app on the phone happened
# in the first place.
umask 077

# Custom settings

# Set tailscale directory variables
TS_DIR="/data/adb/tailscale"
TS_BIN_DIR="${TS_DIR}/bin"
TS_SCRIPTS_DIR="${TS_SCRIPTS_DIR:-${TS_DIR}/scripts}"

# Set Magisk Tailscale module variables
# The module directory is named after `id` in module.prop, so it cannot be
# hardcoded: the id has changed over the life of this project, and a build
# installed under a different id then could not find its own module.prop.
#
# The installer writes the path down, but it has to write the path the module
# will LIVE at, not the one it is unpacked into: the manager unpacks a module
# into modules_update/ and only moves it to modules/ once the install is
# finished. Recording the temporary path meant that every later read of
# module.prop looked at a directory that no longer existed -- and because
# those reads happen under `set -e`, a failing read took the whole boot
# script down with it. The daemon, the receiver and the supervisor all
# failed to start, silently, on a phone that had been working the day before.
#
# So: trust the recorded path only if module.prop is actually there, and
# otherwise go looking for the module.
TS_MOD_DIR=""
if [ -f "${TS_DIR}/module-dir" ]; then
	TS_MOD_DIR="$(cat "${TS_DIR}/module-dir" 2>/dev/null)"
fi
if [ -n "$TS_MOD_DIR" ] && [ ! -f "${TS_MOD_DIR}/module.prop" ]; then
	TS_MOD_DIR=""
fi
if [ -z "$TS_MOD_DIR" ]; then
	# Find it by the one thing every copy of this module has: the update
	# feed in its module.prop.
	for _prop in /data/adb/modules/*/module.prop; do
		[ -f "$_prop" ] || continue
		grep -q 'tailscaled-reborn' "$_prop" 2>/dev/null || continue
		TS_MOD_DIR="${_prop%/module.prop}"
		break
	done
fi
[ -n "$TS_MOD_DIR" ] || TS_MOD_DIR="/data/adb/modules/paras-tailscaled"
export TS_MOD_DIR
export TS_MOD_PROP="${TS_MOD_DIR}/module.prop"

# Where "what version is current?" is answered from. This is a release asset
# behind GitHub's /releases/latest/ redirect, not the GitHub API:
# unauthenticated api.github.com allows only 60 requests/hour per IP, and
# phones sit behind CGNAT where a whole carrier can share one address, so an
# API-based check gets 403'd for hours at a time.
# The feed is a file on the default branch, not /releases/latest/download/:
# this repo publishes BOTH module releases and (for historical builds) daemon binaries
# (v1.105.0-android), so "latest" would flip between the two and break the
# check roughly half the time. One pinned URL cannot do that.
export TS_LATEST_URL="${TS_LATEST_URL:-https://raw.githubusercontent.com/paras-moharle/tailscaled-reborn/main/tailscale-latest.json}"

# Set path environment for busybox & other.
export PATH="${TS_DIR}/bin:${TS_DIR}/scripts:/data/adb/magisk:/data/adb/ksu/bin:/data/adb/ap/bin:$PATH:/system/bin:${TS_MOD_DIR}/system/bin"
export HOME="/data/adb/tailscale/" # Because tailscaled will write log to $HOME

# tailscaled inherits TMPDIR from whoever started it. Start it once from an app
# and it keeps pointing at that app's cache directory forever — and when that
# app is later uninstalled the path vanishes, incoming Taildrop files fail to
# stage, and every send reports success while nothing is ever written.
# Pin it inside the module so the daemon is independent of its launcher.
export TMPDIR="${TS_DIR}/tmp"
# Not fatal if it fails: a missing TMPDIR is reported by the daemon
# itself, which is a better place for the news than a silent exit here.
mkdir -p "$TMPDIR" 2>/dev/null || true

# Set tailscaled & tailscale configuration
export TS_DAEMON_CMD="tailscaled -no-logs-no-support"

# Set tailscaled directory variables
export TS_RUN_DIR="${TS_DIR}/run"

# Set tailscaled log variables
export TS_LOG_FILE="${TS_RUN_DIR}/tailscaled.log"
export TS_RUN_LOG_FILE="${TS_RUN_DIR}/runs.log"

# The tailscale CLI. Defined here rather than only in tailscaled.api so every
# script that sources settings.sh can reach it -- an undefined TS_CLI expands to
# nothing and turns "tailscale" into a no-op that silently succeeds.
export TS_CLI="${TS_BIN_DIR}/tailscale"

# Where Taildrop deliveries are placed so they show up in the Files app.
export TS_TAILDROP_DIR="${TS_TAILDROP_DIR:-/sdcard/Download/Tailscale}"

# The app can move the receive folder. It writes the chosen absolute path to
# taildrop.dir when the user picks one, and removes the file to go back to the
# default. Read here, at source time, because the receiver learns its
# destination once when it starts. Only an absolute path is trusted: a blank
# or mangled line must not turn the destination into "/".
if [ -f "${TS_DIR}/taildrop.dir" ]; then
	_ts_chosen="$(head -n 1 "${TS_DIR}/taildrop.dir" 2>/dev/null || true)"
	case "${_ts_chosen}" in
	/*) TS_TAILDROP_DIR="${_ts_chosen}" ;;
	esac
	unset _ts_chosen
fi
export TS_TAILDROP_DIR

# Module status in the root manager
# ---------------------------------------------------------------------------
#
# The root manager shows a module's description line in its list, and this
# module puts the daemon's state there. That is worth doing -- it is the
# first place a person looks to see whether the daemon is alive -- but it
# used to be written only when the daemon was started or stopped.
#
# A daemon that was killed rather than stopped never produced a "stopped"
# message, so the root manager went on saying "running" for hours, on a
# phone that had no Tailscale at all. The line was not wrong when it was
# written; it was simply never revised.
#
# So the state is now re-checked rather than remembered. The description is
# rewritten only when what it says actually changes, because module.prop
# lives on flash and rewriting it every few seconds is wear for nothing.
#
# The clock used to be part of this line, but it was stamped once when the
# supervisor started and then froze, so "7:28" stayed on screen all day.
# The line now says what is true right now instead: whether the daemon is
# up and whether the Taildrop receiver is alongside it.
#
#   running, receiver up    -> "[ ✔ tailscaled running · Taildrop ready ]"
#   running, receiver down  -> "[ ✔ tailscaled running · receiver down ]"
#   stopped                 -> "[ ✘ tailscaled stopped ]"
TS_MODULE_STATE_FILE="${TS_RUN_DIR}/module.state"

ts_module_desc() {
	case "$1" in
	running)
		if ts_owned "$TS_DIR/receiver.owner" >/dev/null 2>&1; then
			printf '[ ✔ tailscaled running · Taildrop ready ] '
		else
			printf '[ ✔ tailscaled running · receiver down ] '
		fi
		;;
	stopped) printf '[ ✘ tailscaled stopped ] ' ;;
	*) return 1 ;;
	esac
}

# ts_module_status <running|stopped>
#
# Writes the state into module.prop, but only when what it says actually
# changes. A missing or unreadable module.prop is not fatal: the module
# still works, it just does not advertise itself in the manager.
ts_module_status() {
	_want="$1"
	_desc="$(ts_module_desc "$_want")" || return 0

	# The description's bracketed prefix, as the file actually has it now.
	#
	# Not what we last wrote: after a reboot the file and our memory of it
	# can both be stale -- the description says "running" from yesterday,
	# and the state file says "running" too, so comparing the two would
	# agree with a lie. The file is the only thing the root manager reads.
	_have=""
	if [ -f "$TS_MOD_PROP" ]; then
		_have="$(sed -n 's/^description=\(\[[^]]*\] \).*/\1/p' "$TS_MOD_PROP" 2>/dev/null | head -1)"
	fi
	[ "$_have" = "$_desc" ] && return 0

	mkdir -p "$TS_RUN_DIR" 2>/dev/null
	echo "$_want" > "$TS_MODULE_STATE_FILE" 2>/dev/null || true

	[ -f "$TS_MOD_PROP" ] || return 0
	# The description carries a sentence of its own after the status, so the
	# status is replaced rather than the whole line.
	_tmp="$TS_MOD_PROP.ts.$$"
	# The status prefix is optional: a freshly installed module.prop has a
	# plain description and no prefix at all, and the first write has to put
	# one there. The delimiter is @ and the match stops at the first ], since
	# the description text itself contains a "|" and a "]", either of which
	# would break a naive substitution.
	if sed -E "s@^description=(\[[^]]*\][[:space:]]*)?@description=${_desc}@" \
		"$TS_MOD_PROP" > "$_tmp" 2>/dev/null; then
		mv -f "$_tmp" "$TS_MOD_PROP" 2>/dev/null || rm -f "$_tmp" 2>/dev/null
	else
		rm -f "$_tmp" 2>/dev/null
	fi
	return 0
}

# ---------------------------------------------------------------------------
# CLI symlink
# ---------------------------------------------------------------------------
# The `tailscale` CLI is the same binary as `tailscaled`. Upstream's
# createTailscaleSymlink() tries to maintain this itself, but it derives the
# link from os.Executable(), and because we install atomically via rename the
# running daemon can end up resolving to a replaced inode. That has been
# observed leaving `tailscale -> tailscaled.prev`, which makes every
# `tailscale` invocation silently run the OLD binary (wrong version, wrong
# update feed). Repair it explicitly wherever we start or update the daemon.
ensure_cli_symlink() {
	[ -f "${TS_BIN_DIR}/tailscaled" ] || return 0
	[ "$(readlink "${TS_BIN_DIR}/tailscale" 2>/dev/null || true)" = "tailscaled" ] && return 0
	ln -sf "tailscaled" "${TS_BIN_DIR}/tailscale" 2>/dev/null || true
	return 0
}

# ts_fetch <url> — print a URL to stdout.
#
# A stock Android kernel has no standalone wget/curl; busybox provides one.
# IMPORTANT: this busybox build does NOT validate TLS certificates. Only use
# this for unauthenticated, non-sensitive reads such as the version feed.
# Never use it to download binaries — those go through the Go updater inside
# tailscaled, which does verify certificates.
ts_fetch() {
	if command -v curl >/dev/null 2>&1; then
		timeout 30 curl -fsSL "$1" 2>/dev/null
	elif command -v wget >/dev/null 2>&1; then
		timeout 30 wget -qO- "$1" 2>/dev/null
	elif command -v busybox >/dev/null 2>&1; then
		timeout 30 busybox wget -qO- "$1" 2>/dev/null
	else
		return 1
	fi
}

# latest_version — newest published Android build, or empty if unreachable.
latest_version() {
	feed_field '.version // empty'
}

# When the current feed entry was published, as a unix timestamp.
#
# An epoch integer rather than ISO-8601 on purpose: Android's toybox date has no
# `-d`, so parsing a formatted timestamp would fail on the one machine that
# needs it. An absent or empty field means "settled", so an older feed file can
# never block updates.
# The feed, fetched once per operation.
#
# Everything below reads FEED_JSON rather than calling the network again. The
# decision "is there an update" and the install "fetch this exact release" must
# be made from the same bytes: two fetches can disagree, and the second can
# simply fail, which on the device surfaced as an update that was decided on
# and then not installed.
FEED_JSON=""

fetch_feed() {
	[ -n "$FEED_JSON" ] && return 0
	FEED_JSON="$(ts_fetch "$TS_LATEST_URL" 2>/dev/null || true)"
	[ -n "$FEED_JSON" ]
}

feed_field() {
	fetch_feed || return 1
	printf '%s' "$FEED_JSON" | "${TS_BIN_DIR}/jq" -r "$1" 2>/dev/null
}

# The release the feed names, e.g. v1.104.1-android.
#
# The tag and the repository are both read from the feed rather than assumed.
# A repo that publishes both module zips and daemon builds makes
# /releases/latest ambiguous, which is exactly what broke the installer.
latest_release_tag() {
	feed_field '.tag // empty'
}

# Which repository that release lives in. Absent means this repo.
latest_repo() {
	feed_field '.repo // empty'
}

latest_published_epoch() {
	feed_field '.publishedAtEpoch // empty'
}

# Take the current time. 24-hour, so there is no AM/PM to lose: busybox
# date on Android does not understand the GNU-only %P, which made every log
# line and the module description read "7:28 " with the half of the clock
# missing.
CURRENT_TIME=$(date +"%H:%M:%S" 2>/dev/null || echo "--:--:--")

# ---------------------------------------------------------------------------
# Auto-update settings
# ---------------------------------------------------------------------------
# The tailscaled binary is static and never updates itself, so without this it
# drifts behind upstream and Tailscale's own health check nags about it.
# Legacy false defaults to manual. Use reborn update policy to override.
# Legacy true permits scheduled checks only. Installation requires explicit opt-in.
# Where `tailscale update` fetches the v<version>-android release from. This
# must be the repo the build workflow actually publishes to.
export TS_UPDATE_REPO="${TS_UPDATE_REPO:-paras-moharle/tailscaled-reborn}"
export TS_UPDATE_AUTO="${TS_UPDATE_AUTO:-true}"
export TS_UPDATE_INTERVAL_HOURS="${TS_UPDATE_INTERVAL_HOURS:-24}"

# A freshly published build is held back for this long before phones are offered
# it. The check interval is not the risk; the timing is. Without a window, a bad
# upstream release reaches every phone within minutes of our CI finishing, which
# is too fast to notice and withdraw. Rollback still protects each device, but
# it is better not to roll the whole fleet back in the first place.
export TS_UPDATE_SETTLE_HOURS="${TS_UPDATE_SETTLE_HOURS:-6}"

# Coloring
normal="\033[0m"
orange="\033[1;38;5;208m"
red="\033[1;31m"
green="\033[1;32m"
yellow="\033[1;33m"
blue="\033[1;34m"

# Logs function
log() {
  # Selects the text color according to the parameters
  case $1 in
  Info) color="${blue}" ;;
  Success) color="${green}" ;;
  Error) color="${red}" ;;
  Warning) color="${yellow}" ;;
  Debug) color="${orange}" ;;
  *) color="${normal}" ;;
  esac
  # Add messages to time and parameters
  message="${CURRENT_TIME} [$1]: $2"
  if [ -z "$color" ]; then
    echo "${CURRENT_TIME} [Debug]: $1 $2" >>${TS_RUN_LOG_FILE} 2>&1 || true
    return
  fi
  if [ -t 1 ]; then
    # Prints messages to the console
    echo "${color}${message}${normal}" || true
    echo "${message}" >>${TS_RUN_LOG_FILE} 2>&1 || true
  else
    # Print messages to a log file
    echo "${message}" >>${TS_RUN_LOG_FILE} 2>&1 || true
  fi
}

[ -n "${DEBUG:-}" ] && set -u && set -x && PS4='+ ${0##*/}:${LINENO}: ' || true