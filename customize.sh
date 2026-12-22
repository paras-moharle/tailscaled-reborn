#!/system/bin/sh

# shellcheck disable=SC2034
SKIPUNZIP=1
# shellcheck disable=SC2034
SKIPMOUNT=false

if [ "$BOOTMODE" != true ]; then
	ui_print "! Please install in Magisk Manager or KernelSU Manager"
	ui_print "! Install from recovery is NOT supported"
	abort "-----------------------------------------------------------"
elif [ "$KSU" = true ] && [ "$KSU_VER_CODE" -lt 10670 ]; then
	abort "error: Please update your KernelSU and KernelSU Manager"
fi

SERVICE_DIR="/data/adb/service.d"
KSU_SERVICE_DIR="/data/adb/ksu/service.d"

TS_DIR="/data/adb/tailscale"
TS_BIN_DIR="$TS_DIR/bin"
TS_SCRIPTS_DIR="$TS_DIR/scripts"

# Bootstrap trust is the installed module ZIP. No release feed or downloaded
# checksum is accepted as authority for an executable.
verified() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ -s "$1" ] || return 1
    case "$2" in ''|*[!0-9a-f]*) return 1 ;; esac
    [ "${#2}" = 64 ] || return 1
    actual=$(sha256sum "$1") || return 1
    [ "${actual%% *}" = "$2" ]
}

arm64_elf() {
    [ "$(od -An -tx1 -N6 "$1" | tr -d '[:space:]')" = 7f454c460201 ] &&
    [ "$(od -An -tx1 -j18 -N2 "$1" | tr -d '[:space:]')" = b700 ]
}

fetch_pinned() {
    attempt=0
    while [ "$attempt" -lt 2 ]; do
        attempt=$((attempt + 1))
        tmp="$2.part.$attempt"
        if command -v curl >/dev/null 2>&1; then
            timeout 130 curl -q --proto '=https' --proto-redir '=https' --connect-timeout 12 \
                --max-time 120 --max-filesize 50331648 -fsSL "$1" -o "$tmp" 2>/dev/null || continue
        else
            if [ ! -x /system/bin/app_process ] || [ ! -s "$work/fetch.zip" ]; then
                ui_print "! HTTPS downloader unavailable. Install the verified full offline ZIP."
                return 1
            fi
            CLASSPATH="$work/fetch.zip" timeout 130 /system/bin/app_process /system/bin \
                com.paras.tailbridge.AssetFetch "$1" "$tmp" >/dev/null 2>&1 || continue
        fi
        verified "$tmp" "$3" || return 1
        mv "$tmp" "$2" && return 0
    done
    return 1
}

stage_inputs() {
    stage_step=directories
    mkdir "$work/bin" "$work/scripts" || return 1
    stage_step=companion
    unzip -p "$ZIPFILE" app/TailBridge.apk > "$work/TailBridge.apk" || return 1
    [ -s "$work/TailBridge.apk" ] && chmod 0444 "$work/TailBridge.apk" || return 1
    stage_step=scripts
    unzip -p "$ZIPFILE" tailscale/settings.sh > "$work/settings.sh" || return 1
    unzip -qqjo "$ZIPFILE" 'tailscale/scripts/*' -d "$work/scripts" || return 1
    for part in settings.sh scripts/ownership.sh scripts/reborn scripts/start.sh scripts/keepalive.sh \
        scripts/tailscaled.service scripts/tailscaled.api scripts/tailscaled.receive scripts/tailscaled.update scripts/tailscaled.inotify; do
        stage_step="$part"
        [ -s "$work/$part" ] && [ ! -L "$work/$part" ] && sh -n "$work/$part" || return 1
    done
    stage_step=jq
    unzip -p "$ZIPFILE" tailscale/bin/jq-arm64 > "$work/bin/jq" || return 1
    stage_step=variant
    variant=$(unzip -p "$ZIPFILE" tailscale/variant) || return 1
    case "$variant" in
    full)
        stage_step=offline-hashes
        unzip -p "$ZIPFILE" tailscale/offline.sha256 > "$work/hashes" || return 1
        [ "$(wc -l < "$work/hashes")" -eq 2 ] || return 1
        binary=$(sed -n 1p "$work/hashes")
        jq_hash=$(sed -n 2p "$work/hashes")
        stage_step=offline-engine
        unzip -p "$ZIPFILE" tailscale/bin/tailscaled-arm64 > "$work/bin/tailscaled" || return 1
        ;;
    slim)
        stage_step=slim-transport
        unzip -p "$ZIPFILE" tailscale/fetch.zip > "$work/fetch.zip" &&
            chmod 0444 "$work/fetch.zip" || return 1
        unzip -p "$ZIPFILE" tailscale/inventory > "$work/inventory" || return 1
        [ "$(wc -l < "$work/inventory")" -eq 1 ] || return 1
        IFS=' ' read -r version archive binary jq_hash extra < "$work/inventory" || return 1
        [ -z "$extra" ] && printf '%s\n' "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$' || return 1
        if [ "$archive" = raw ]; then
            printf '%s\n' "$binary" | grep -Eq '^[0-9a-f]{64}$' || return 1
            fetch_pinned "https://github.com/paras-moharle/tailscaled-reborn/releases/download/engine-$binary/tailscaled-arm64" "$work/bin/tailscaled" "$binary" || return 1
        else
            fetch_pinned "https://github.com/paras-moharle/tailscaled-reborn/releases/download/v$version-android/tailscale_${version}_arm64.tgz" "$work/daemon.tgz" "$archive" || return 1
            tar -xOzf "$work/daemon.tgz" tailscaled > "$work/bin/tailscaled" || return 1
        fi
        ;;
    *) return 1 ;;
    esac
    stage_step=engine-integrity
    verified "$work/bin/tailscaled" "$binary" && arm64_elf "$work/bin/tailscaled" || return 1
    stage_step=jq-integrity
    verified "$work/bin/jq" "$jq_hash" && arm64_elf "$work/bin/jq" || return 1
    stage_step=permissions
    chmod 0755 "$work/bin/tailscaled" "$work/bin/jq" || return 1
    stage_step=controller
    ln "$work/bin/tailscaled" "$work/bin/reborn-controller" || return 1
    printf '%s\n' "$binary" > "$work/bin/controller.sha256" || return 1
    # BusyBox unzip can succeed with zero bytes for a missing member.
    # Pin the expected channel in the installer as well as the archive.
    stage_step=channel
    expected_channel=local
    channel=$(unzip -p "$ZIPFILE" tailscale/channel) || return 1
    [ "$channel" = "$expected_channel" ] || return 1
    if [ "$channel" = signed ]; then
        stage_step=bootstrap
        unzip -p "$ZIPFILE" tailscale/bootstrap.json > "$work/bin/bootstrap.json" &&
            [ -s "$work/bin/bootstrap.json" ] || return 1
    fi
    return 0
}

APP_PACKAGE=com.tailbridge
# Selection precedes all runtime locks. Never wait for input during a transfer freeze.
choose_companion() {
    install_app=yes
    [ ! -f "$TS_DIR/.skip-tailbridge" ] || install_app=no
    ui_print "- TailBridge app (optional)"
    ui_print "  Volume UP = install or update. Volume DOWN = skip."
    ui_print "  Skipping leaves any installed app untouched."
    ui_print "  12 seconds. Default install app: $install_app"
    # Consume only key-down volume events. Never log input events.
    key=$(timeout 12 getevent -ql 2>/dev/null | awk '
        NF>=3 && $(NF-2)=="EV_KEY" && $NF=="DOWN" &&
        ($(NF-1)=="KEY_VOLUMEUP" || $(NF-1)=="KEY_VOLUMEDOWN") {print $(NF-1); exit}
        NF>=3 && $(NF-2)=="0001" && $NF=="00000001" {
            if ($(NF-1)=="0073") {print "KEY_VOLUMEUP"; exit}
            if ($(NF-1)=="0072") {print "KEY_VOLUMEDOWN"; exit}
        }
    ') || key=""
    case "$key" in
        KEY_VOLUMEUP) install_app=yes ;;
        KEY_VOLUMEDOWN) install_app=no ;;
        *) ui_print "- No volume choice received. Using default." ;;
    esac
    ui_print "- Install TailBridge: $install_app"
}

# A managed seed can be running before the first engine journal exists.
# Never select a different controller or cross the local/signed trust boundary.
refresh_eligible() {
    upgrade_reason="Historical or interrupted installation"
    [ ! -L "$TS_DIR/generations" ] && [ ! -L "$TS_DIR/bin" ] && [ ! -L "$TS_DIR/scripts" ] || return 1
    refresh_scripts=no
    [ ! -e "$TS_DIR/.install-pending" ] && [ ! -L "$TS_DIR/.install-pending" ] &&
        [ ! -e "$TS_DIR/tmp/tailscaled.state" ] && [ ! -L "$TS_DIR/tmp" ] &&
        [ ! -L "$TS_DIR/generations/state.json" ] &&
        [ ! -L "$TS_DIR/bin/install-boot" ] &&
        { [ -f "$TS_DIR/generations/state.json" ] || [ -s "$TS_DIR/bin/install-boot" ]; } || return 1
    upgrade_reason="Trust bootstrap differs"
    if [ "$channel" = local ]; then
        [ ! -e "$TS_DIR/bin/bootstrap.json" ] && [ ! -L "$TS_DIR/bin/bootstrap.json" ] || return 1
    fi
    for file in "$work"/bin/*; do
        file=${file#"$work"/}
        # The active daemon may already be newer than the module seed.
        # Its journal and live digest are independently verified under lock below.
        if [ "$file" = bin/tailscaled ] && [ -f "$TS_DIR/generations/state.json" ]; then continue; fi
        upgrade_reason="Runtime component differs ($file)"
        [ -f "$TS_DIR/$file" ] && [ ! -L "$TS_DIR/$file" ] &&
            cmp -s "$work/$file" "$TS_DIR/$file" || return 1
    done
    for file in "$work"/settings.sh "$work"/scripts/*; do
        file=${file#"$work"/}
        upgrade_reason="Missing or linked runtime component ($file)"
        [ -f "$TS_DIR/$file" ] && [ ! -L "$TS_DIR/$file" ] || return 1
        [ "$file" = scripts/tailscaled.receive ] ||
            cmp -s "$work/$file" "$TS_DIR/$file" || refresh_scripts=yes
    done
}

stage_scripts() {
    candidate="$MODPATH/runtime.next"
    mkdir "$candidate" "$candidate/scripts" || return 1
    for src in "$work"/settings.sh "$work"/scripts/*; do
        rel=${src#"$work"/}
        cp "$src" "$candidate/$rel" && cmp -s "$src" "$candidate/$rel" || return 1
    done
    (cd "$candidate" && sha256sum settings.sh scripts/*) > "$MODPATH/runtime.sha256" &&
        cat /proc/sys/kernel/random/boot_id > "$MODPATH/runtime.boot" &&
        [ -s "$MODPATH/runtime.boot" ] && [ -s "$MODPATH/runtime.sha256" ]
}

[ "$ARCH" = arm64 ] || abort "Only ARM64 module builds are available."
[ ! -L "$TS_DIR" ] || abort "Linked installation path"
mkdir -p "$TS_DIR" || abort "Cannot prepare private storage."
[ ! -e "$TS_DIR/.service-swap" ] && [ ! -L "$TS_DIR/.service-swap" ] || abort "Service activation interrupted. Boot the last promoted module to recover before retrying."
work=$(mktemp -d "$TS_DIR/.install.XXXXXXXX") || abort "Cannot stage installation."
if ! stage_inputs; then
    rm -rf "$work"
    abort "Module input check failed ($stage_step). Existing runtime retained. Check ZIP checksum and free space."
fi
ui_print "- Verified ARM64 module inputs."
# Decide before the prompt without holding any locks. Recheck under locks.
if [ -d "$TS_DIR/bin" ] && ! refresh_eligible; then
    ui_print "- $upgrade_reason. Checking whether migration is safe."
    if [ ! -L "$TS_DIR/supervisor.lock" ] && [ ! -L "$TS_DIR/receiver.lock" ]; then
        (exec 6>>"$TS_DIR/supervisor.lock" 7>>"$TS_DIR/receiver.lock"
         flock -n 1 >&6 && flock -n 1 >&7) ||
            abort "$upgrade_reason. Active service requires migration. Disable Reborn, reboot and retry without uninstalling."
    fi
fi
choose_companion
if [ "$install_app" = yes ]; then
    ui_print "- Companion package: $APP_PACKAGE"
    for legacy in com.paras.tailbridge com.paras.tailbridge.dev; do
        if timeout 5 pm path --user 0 "$legacy" 2>/dev/null | grep -q '^package:'; then
            ui_print "- $legacy is a separate app. Its data will stay there. Verify the new app before retiring it."
        fi
    done
fi
for entry in update.lock lifecycle.lock transfer.lock receive-sweep.lock supervisor.lock receiver.lock generations bin scripts app settings.sh; do
    [ ! -L "$TS_DIR/$entry" ] || abort "Linked runtime path"
done
exec 8>>"$TS_DIR/update.lock" 9>>"$TS_DIR/lifecycle.lock"
flock -n 1 >&8 && flock -n 1 >&9 || abort "Runtime busy or flock unavailable"
exec 4>>"$TS_DIR/transfer.lock" 5>>"$TS_DIR/receive-sweep.lock" 6>>"$TS_DIR/supervisor.lock" 7>>"$TS_DIR/receiver.lock"
flock -n 1 >&4 || abort "File transfer active. Wait until transfers finish and retry."
flock -n 1 >&5 || abort "Inbox check active. Retry in a moment."
refresh=no
if refresh_eligible; then
    refresh=yes
    if [ "$refresh_scripts" = yes ]; then
        ui_print "- Compatible runtime. Service changes will activate after reboot."
    else
        ui_print "- Same controller and service scripts. Keeping the running engine."
    fi
else
    flock -n 1 >&6 && flock -n 1 >&7 ||
        abort "$upgrade_reason. Active service cannot be replaced live. Disable Reborn, reboot and retry without uninstalling."
    if [ ! -d "$TS_DIR/bin" ]; then
        ui_print "- Preparing a new installation or restoring a retained installation."
    else
        ui_print "- $upgrade_reason. Checking stopped installation."
    fi
    # Old installations may not participate in any of the current locks.
    check_processes() {
        while read -r pid command args; do
            case "$command $args" in
                tailscaled\ *|*/tailscaled\ *|*tailscaled.receive*|*tailscaled.update*|*keepalive.sh*|*reborn-controller*|*tailscaled.inotify*|*tailscaled.service*)
                    return 1 ;;
            esac
        done
    }
    processes=$(/system/bin/ps -A -o PID,NAME,ARGS) || abort "Cannot inspect historical services"
    printf '%s\n' "$processes" | grep -q '^[[:space:]]*[0-9]' &&
        printf '%s\n' "$processes" | check_processes || abort "Historical service active or unknown. Stop it before retrying."
    unset processes
fi
cat /proc/sys/kernel/random/boot_id > "$work/bin/install-boot" || abort "Boot identity unavailable"
[ -s "$work/bin/install-boot" ] || abort "Missing boot identity"
# Historical boot registrations. Only exact shipped bytes are module-owned.
# The name alone cannot distinguish a user-created script. An inactive unknown
# file may remain in place. Conflicting executable files require owner review.
legacy_boot() {
    boot_path="$1/tailscaled_service.sh"
    [ ! -L "$1" ] && [ ! -L "$boot_path" ] || return 1
    [ -e "$boot_path" ] || return 0
    [ -f "$boot_path" ] || return 1
    boot_digest=$(sha256sum "$boot_path") || return 1
    case "${boot_digest%% *}" in
        # service.sh from e85c866, 8e1d6bb and dace17d respectively.
        53c15e2c23d21a1bbec602786f12c46e55a8bd6895442eee0e716402717714c7|\
        1bdc9999d20ad2f752c636919e271e601f6010f18beaf3987baafdf8a1a552f0|\
        933d282aa8c289fa41df61fcd1e1a97e78dcfbab22ec23c8549e7486c8f3bf5e)
            [ "$3" = inspect ] && return 0
            mv "$boot_path" "$backup/$2" || return 1 ;;
        *) [ ! -x "$boot_path" ] || return 1 ;;
    esac
}

restore_boot() {
    [ -f "$old/$2" ] || return 0
    [ ! -L "$old/$2" ] && [ ! -L "$1" ] &&
        [ ! -e "$1/tailscaled_service.sh" ] && [ ! -L "$1/tailscaled_service.sh" ] &&
        mv "$old/$2" "$1/tailscaled_service.sh"
}

# Installation journal. Only the installer writes these paths under both locks.
pending="$TS_DIR/.install-pending"
restore_install() {
    [ ! -L "$pending" ] && [ ! -L "$TS_DIR/backups" ] || return 1
    [ -e "$pending" ] || return 0
    [ -f "$pending" ] && IFS= read -r name < "$pending" || return 1
    case "$name" in install.????????) ;; *) return 1 ;; esac
    case "$name" in *[!a-zA-Z0-9.]* ) return 1 ;; esac
    old="$TS_DIR/backups/$name"
    [ -d "$old" ] && [ ! -L "$old" ] || return 1
    for part in bin scripts settings.sh app; do
        [ ! -L "$old/$part" ] && [ ! -L "$TS_DIR/$part" ] || return 1
        if [ -e "$old/$part" ] || [ -f "$old/absent-$part" ]; then
            if [ -e "$TS_DIR/$part" ]; then
                [ ! -e "$old/rejected-$part" ] &&
                    mv "$TS_DIR/$part" "$old/rejected-$part" || return 1
            fi
            if [ -e "$old/$part" ]; then
                mv "$old/$part" "$TS_DIR/$part" || return 1
            fi
        fi
    done
    if [ -e "$old/general-boot" ]; then restore_boot "$SERVICE_DIR" general-boot || return 1; fi
    if [ -e "$old/ksu-boot" ]; then restore_boot "$KSU_SERVICE_DIR" ksu-boot || return 1; fi
    rm "$pending"
}
install_failed() {
    restore_install || abort "Recovery incomplete. Preserve backups and retry the verified module."
    abort "Activation failed. Prior runtime restored."
}
restore_install || abort "Cannot recover interrupted installation"
[ ! -L "$TS_DIR/generations/state.json" ] || abort "Linked generation journal"
if [ -f "$TS_DIR/generations/state.json" ]; then
    # A module refresh never resets a newer committed daemon to the seed.
    active=$("$work/bin/jq" -er 'select(.Pending=="") | .Active' "$TS_DIR/generations/state.json") ||
        abort "Recover the pending daemon update before installing"
    case "$active" in ''|*[!0-9a-f]*) abort "Invalid generation identifier" ;; esac
    [ "${#active}" = 64 ] || abort "Invalid generation length"
    [ "${refresh:-no}" = yes ] || verified "$work/bin/tailscaled" "$active" ||
        abort "Retained generation differs from this build. Preserve it and qualify an explicit transition."
    generation="$TS_DIR/generations/$active"
    verified "$generation" "$active" || abort "Committed generation unavailable"
    # Removal retires the bin directory and retains committed generations.
    # An existing live tree must still agree with its journal.
    if [ -e "$TS_DIR/bin" ]; then
        verified "$TS_DIR/bin/tailscaled" "$active" || abort "Active generation mismatch"
    fi
    ln "$generation" "$work/live" && mv -f "$work/live" "$work/bin/tailscaled" ||
        abort "Unable to preserve active generation"
fi
legacy_boot "$SERVICE_DIR" general-boot inspect && legacy_boot "$KSU_SERVICE_DIR" ksu-boot inspect ||
    abort "Unrecognized or conflicting boot registration. Existing installation retained."
mkdir -p "$SERVICE_DIR" "$MODPATH/system/bin/" || abort "Unable to prepare module"
unzip -qqo "$ZIPFILE" -x 'META-INF/*' 'tailscale/*' -d "$MODPATH" || abort "Cannot extract module"

if [ "$refresh" = yes ]; then
    if [ "$refresh_scripts" = yes ]; then
        stage_scripts || abort "Could not stage service files. Check free space and retry."
    else
        receiver_digest=$(sha256sum "$work/scripts/tailscaled.receive") || abort "Cannot hash receiver"
        cp "$work/scripts/tailscaled.receive" "$MODPATH/receiver.next" &&
            cmp -s "$work/scripts/tailscaled.receive" "$MODPATH/receiver.next" &&
            chmod 0600 "$MODPATH/receiver.next" &&
            printf '%s\n' "${receiver_digest%% *}" > "$MODPATH/receiver.sha256" || abort "Cannot stage receiver for reboot"
    fi
fi

# Classify state before writing a migrated preference. Never source old shell.
layout=fresh
for entry in tmp/tailscaled.state tailscaled.state update-policy.json .skip-tailbridge generations/state.json; do
    path="$TS_DIR/$entry"
    [ ! -L "$path" ] && { [ ! -e "$path" ] || [ -f "$path" ]; } ||
        abort "Unsupported state layout. Preserve installation for recovery."
done
[ ! -L "$TS_DIR/tmp" ] || abort "Linked state directory"
if [ -f "$TS_DIR/tmp/tailscaled.state" ]; then
    [ ! -f "$TS_DIR/tailscaled.state" ] || abort "Two enrollment stores found. Review before migrating."
    layout=legacy
elif [ -f "$TS_DIR/tailscaled.state" ]; then
    layout=persistent
fi
if [ -f "$TS_DIR/generations/state.json" ]; then layout=managed; fi
ui_print "- Preserving installation state ($layout)"
# Preserve literal, bounded settings only. Never infer unattended installation.
if [ "${refresh:-no}" != yes ] && [ ! -e "$TS_DIR/update-policy.json" ] && [ -f "$TS_DIR/settings.sh" ]; then
    mode=notify
    hours=24
    if grep -Eq '^(export +)?TS_UPDATE_AUTO="?false"?[[:space:]]*$' "$TS_DIR/settings.sh"; then
        mode=manual
    fi
    interval=$(sed -nE 's/^(export +)?TS_UPDATE_INTERVAL_HOURS="?([1-9][0-9]{0,2})"?[[:space:]]*$/\2/p' "$TS_DIR/settings.sh")
    case "$interval" in
        ''|*[!0-9]*) ;;
        *) if [ "$interval" -ge 24 ] && [ "$interval" -le 168 ]; then hours=$interval; fi ;;
    esac
    if [ "$mode" = manual ] || [ "$hours" != 24 ]; then
        printf '{"mode":"%s","hours":%s}\n' "$mode" "$hours" > "$work/manual-policy" &&
            mv "$work/manual-policy" "$TS_DIR/update-policy.json" || abort "Cannot retain update preference"
    fi
fi
# Keep enrollment, queues, preferences, process ownership and prior backups in
# place. Never construct a cleanup path from version data in module.prop.
[ ! -L "$TS_DIR" ] || abort "Unexpected linked module directory"
if [ -d "$TS_DIR" ]; then
    [ ! -L "$TS_DIR/tmp" ] && [ ! -L "$TS_DIR/tmp/tailscaled.state" ] &&
        [ ! -L "$TS_DIR/tailscaled.state" ] || abort "Cannot establish enrollment location"
    if [ -f "$TS_DIR/tmp/tailscaled.state" ] && [ ! -e "$TS_DIR/tailscaled.state" ] &&
       [ ! -L "$TS_DIR/tailscaled.state" ] && [ ! -L "$TS_DIR/tmp/tailscaled.state" ]; then
        mv -n "$TS_DIR/tmp/tailscaled.state" "$TS_DIR/tailscaled.state" &&
            [ ! -e "$TS_DIR/tmp/tailscaled.state" ] && [ -f "$TS_DIR/tailscaled.state" ] ||
            abort "State migration failed"
    fi
    [ ! -L "$TS_DIR/backups" ] || abort "Unexpected linked backup directory"
    mkdir -p "$TS_DIR/backups" || abort "Backup directory unavailable"
    if [ "${refresh:-no}" = yes ]; then
        # App-only changes must never leave the active service blocked by
        # an interrupted runtime installation. Only move the prepared APK.
        if [ "${install_app:-yes}" = yes ]; then
            mkdir -p "$TS_DIR/app" || abort "Cannot prepare companion directory"
            for marker in TailBridge.apk replacement-pending replacement-accepted; do
                target="$TS_DIR/app/$marker"
                [ ! -L "$target" ] && { [ ! -e "$target" ] || [ -f "$target" ]; } ||
                    abort "Unexpected companion storage layout"
            done
            if [ -e "$TS_DIR/app/replacement-pending" ]; then
                backup=$(mktemp -d "$TS_DIR/backups/install.XXXXXXXX") || abort "Cannot save previous status"
                mkdir "$backup/app" && : > "$backup/app/replacement-pending" || abort "Cannot record interrupted replacement"
            fi
            : > "$TS_DIR/app/replacement-pending" &&
                rm -f "$TS_DIR/app/replacement-accepted" &&
                mv -f "$work/TailBridge.apk" "$TS_DIR/app/TailBridge.apk" ||
                abort "Cannot stage companion. Retry the same ZIP."
        fi
    else
        backup=$(mktemp -d "$TS_DIR/backups/install.XXXXXXXX") || abort "Cannot stage backup"
        printf '%s\n' "${backup##*/}" > "$work/pending" &&
            mv "$work/pending" "$pending" || abort "Cannot journal installation"
        for part in bin scripts settings.sh app; do
            [ ! -L "$TS_DIR/$part" ] || abort "Unexpected linked runtime"
            if [ ! -e "$TS_DIR/$part" ]; then
                : > "$backup/absent-$part" || install_failed
                continue
            fi
            mv "$TS_DIR/$part" "$backup/" || install_failed
        done
    fi
fi

ui_print "- Preparing the selected components..."
for part in bin scripts settings.sh; do
    [ "${refresh:-no}" != yes ] || break
    mv "$work/$part" "$TS_DIR/$part" || install_failed
done
# Keep the same staged APK through the runtime commit. An interruption before
# commit restores app/ with the runtime. Afterwards PM may have committed even
# if its caller never observed success, so never infer failure or uninstall.
if [ -z "${install_app:-}" ]; then
    install_app=yes
    [ ! -f "$TS_DIR/.skip-tailbridge" ] || install_app=no
fi
if [ "$install_app" = yes ] && [ "${refresh:-no}" != yes ]; then
    mkdir "$TS_DIR/app" &&
        mv "$work/TailBridge.apk" "$TS_DIR/app/TailBridge.apk" &&
        : > "$TS_DIR/app/replacement-pending" || install_failed
fi
rm -rf "$work"

if [ "$refresh" != yes ]; then
    ln -sf "$TS_BIN_DIR/tailscaled" "$TS_BIN_DIR/tailscale" || install_failed
fi
for tool in tailscale tailscaled jq; do
    ln -sf "$TS_BIN_DIR/$tool" "$MODPATH/system/bin/" || abort "Unable to link CLI"
done

ln -sf "$TS_SCRIPTS_DIR/tailscaled.service" "$MODPATH/system/bin/"
ln -sf "$TS_SCRIPTS_DIR/reborn" "$MODPATH/system/bin/"
ln -sf "$TS_SCRIPTS_DIR/tailscaled.update" "$MODPATH/system/bin/"

ui_print "- Setting permissions"
if [ "$refresh" != yes ]; then
set_perm_recursive "$TS_BIN_DIR/" 0 0 0755 0755 "u:object_r:system_file:s0"
set_perm_recursive "$TS_SCRIPTS_DIR/" 0 0 0755 0755 "u:object_r:system_file:s0"
fi
set_perm_recursive "$MODPATH/system/bin/" 0 0 0755 0755 "u:object_r:system_file:s0"
set_perm "$MODPATH/service.sh" 0 0 0755 "u:object_r:system_file:s0"

# uninstall.sh must be executable or the module manager cannot run it.
# KernelSU executes it directly rather than through `sh`, so a non-executable
# uninstall.sh fails with permission denied -- and the module is removed while
# everything it installed, including the app, stays behind.
set_perm "$MODPATH/uninstall.sh" 0 0 0755 "u:object_r:system_file:s0"

# The boot script stays inside the module directory.
#
# It used to be moved into /data/adb/service.d -- KernelSU's "general scripts"
# directory -- so the manager app could switch the service on and off. That
# turned out to be a trap, and it cost a phone its Tailscale for a day.
#
# The manager's toggle works by truncating the script to zero bytes and
# removing its execute permission. A script in that state is skipped at boot
# with a single line in the log that nobody reads:
#
#   ksud::module: /data/adb/service.d/tailscaled_service.sh is not executable, skip
#
# The phone then came up with no daemon and no complaint anywhere. The only
# symptom was the app reporting that the local socket was refused, which reads
# like a broken module rather than a boot script that was switched off.
#
# KernelSU and Magisk both run a module's own service.sh at boot -- the boot
# log shows it executing service.sh for every module that has one -- so
# keeping the script here is both safer and simpler.
ui_print "- Keeping the boot script inside the module."

# The boot script is the only thing that starts the daemon when the phone
# boots, so a missing or non-executable copy means a phone with no Tailscale
# and no way to tell why. Check it here, where someone is still watching,
# rather than finding out at the next reboot.
if [ ! -s "$MODPATH/service.sh" ]; then
	abort "error: the boot script did not install correctly."
fi
if [ ! -x "$MODPATH/service.sh" ]; then
	set_perm "$MODPATH/service.sh" 0 0 0755 "u:object_r:system_file:s0"
fi
if [ ! -x "$MODPATH/service.sh" ]; then
	abort "error: the boot script is not executable."
fi

# The module directory is named after the id in module.prop, so the scripts
# cannot know it in advance. Write it down for them: hardcoding it meant that
# a build installed under a different id could not find its own module.prop,
# and the version read as empty.
# The path the module will LIVE at, not $MODPATH.
#
# The manager unpacks a module into modules_update/<id> and moves it to
# modules/<id> only after the install has finished, so $MODPATH is a
# temporary path. Writing that down left every later read of module.prop
# pointing at a directory that no longer existed, and under `set -e` that
# took the boot script down with it -- so the daemon, the receiver and the
# supervisor silently failed to start.
_ts_id="$(sed -n 's/^id=//p' "$MODPATH/module.prop" 2>/dev/null | head -1)"
[ -n "$_ts_id" ] || _ts_id="paras-tailscaled"
echo "/data/adb/modules/${_ts_id}" > "$TS_DIR/module-dir" 2>/dev/null || true

# Retain recognized historical registrations beside the prior runtime. They
# must be recoverable with it if installation is interrupted before commit.
if [ "$refresh" != yes ]; then
    legacy_boot "$SERVICE_DIR" general-boot retire && legacy_boot "$KSU_SERVICE_DIR" ksu-boot retire ||
        install_failed
    rm "$pending" || install_failed
fi
if [ "$install_app" = yes ]; then
    rm -f "$TS_DIR/.skip-tailbridge" || abort "Cannot save companion preference"
else
    [ -f "$TS_DIR/.skip-tailbridge" ] || (set -C; : > "$TS_DIR/.skip-tailbridge") || abort "Cannot save CLI-only preference"
fi
APP_APK="$TS_DIR/app/TailBridge.apk"
# If PM committed before the last installer stopped, an identical signed
# monolithic APK needs no second replacement. Never infer this by version alone.
previous_install_matches() {
    [ -n "${backup:-}" ] && [ -f "$backup/app/replacement-pending" ] && installed_matches
}
installed_matches() {
    result=$(timeout 10 pm path --user 0 "${APP_PACKAGE:-com.tailbridge}" 2>/dev/null) || return 1
    case "$result" in package:/data/app/*/base.apk) ;; *) return 1 ;; esac
    installed=${result#package:}
    case "$installed" in *[!a-zA-Z0-9_./~=+-]*|*/../*) return 1 ;; esac
    [ -f "$installed" ] && [ ! -L "$installed" ] && cmp -s "$installed" "$APP_APK"
}
# Only a completely extracted candidate can reach Android. Package Manager
# checks package, signature lineage and version before committing replacement.
if [ -f "$TS_DIR/.skip-tailbridge" ]; then
    ui_print "- CLI-only mode. Existing applications left untouched."
elif [ -f "$TS_DIR/app/replacement-pending" ] && [ -s "$APP_APK" ] && [ ! -L "$APP_APK" ]; then
    set_perm "$APP_APK" 0 0 0644
    pm_report=$(mktemp "$TS_DIR/app/.pm.XXXXXXXX") || abort "Cannot record Android installation result."
    if previous_install_matches || { pm install -r --pkg "${APP_PACKAGE:-com.tailbridge}" -S "$(wc -c < "$APP_APK")" < "$APP_APK" >"$pm_report" 2>&1 && installed_matches; }; then
        mv "$TS_DIR/app/replacement-pending" "$TS_DIR/app/replacement-accepted" ||
            ui_print "! Cannot clear replacement marker. Verify the installed companion."
        ui_print "  TailBridge installed. Exact APK verified for user 0."
    else
        if [ "${APP_PACKAGE:-com.tailbridge}" = com.tailbridge.dev ]; then
            ui_print "! This Dev APK can only update com.tailbridge.dev signed with the same development key."
        fi
        case "$(head -c 2048 "$pm_report")" in
            *UPDATE_INCOMPATIBLE*|*SIGNATURE*|*CERTIFICATES*)
                ui_print "! ${APP_PACKAGE:-com.tailbridge} signing conflict. Use an APK signed by the original key. Keep the existing app." ;;
            *VERSION_DOWNGRADE*) ui_print "! Installed app is newer. Use an equal or higher version code." ;;
            *INSUFFICIENT_STORAGE*) ui_print "! Android needs more space. Free storage and retry." ;;
            *Success*) ui_print "! Android accepted the request but installed bytes could not be verified. Check the app after reboot." ;;
            *) ui_print "! TailBridge replacement unverified. Check Android package compatibility and available storage." ;;
        esac
    fi
    rm -f "$pm_report"
else
    ui_print "! Staged TailBridge unavailable. Existing application retained."
fi
ui_print ""
ui_print "  After reboot: run reborn help in a root terminal."
ui_print "  TailBridge is optional and requires root access when used."

ui_print "- Runtime staged. Activation requires module promotion and reboot. Check reborn doctor afterwards."
