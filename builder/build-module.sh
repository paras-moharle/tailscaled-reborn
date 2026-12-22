#!/usr/bin/env bash
# Build the installable module zip.
#
#   builder/build-module.sh            slim zip (installer downloads tailscaled)
#   builder/build-module.sh --full     also bundle the daemon + jq, for offline installs
#
# The app APK is always bundled and optionally installed by customize.sh, so a flash gives
# you a working interface with no second download.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(dirname "$here")"
dist="$root/dist"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

FULL=0
PRIVATE=0
PROFILE=0
for opt in "$@"; do
    case "$opt" in
        --qualification) PRIVATE=1; FULL=1 ;;
        --full) FULL=1 ;;
        --compose-profile) PROFILE=1 ;;
        *) echo "Unknown build option" >&2; exit 2 ;;
    esac
done

version="$(sed -n 's/^version=//p' "$root/module.prop")"
name="Tailscaled-Reborn-${version}"
arch="arm64"

say() { printf '%s\n' "$*"; }

seed=${REBORN_SEED_DIR:?Supply absolute qualified current directory}
[[ $seed == /* && -z ${REBORN_BOOTSTRAP:-} ]] || exit 2
python3 "$here/release.py" "$seed"
cp "$here/release.json" "$stage/release.json"
engine_version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["engine"]["Version"])' "$here/release.json")
(( PROFILE + PRIVATE <= 1 )) || exit 2
if (( PROFILE )); then
    # This is an isolated qualification channel, never the release job input.
    [[ -z "${REBORN_BOOTSTRAP:-}" && -z "${TAILBRIDGE_KEYSTORE:-}" ]] || exit 2
    dist="${REBORN_PROFILE_OUTPUT:-$root/next/build/profile/modules}"
    name="$name-Compose-Dev"
    gradle -p "$root/next" -PdevSender=false assembleProfile
    apk="$root/next/build/outputs/apk/profile/TailBridge-profile.apk"
    sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Set ANDROID_HOME}}"
    bt="$sdk/build-tools/37.0.0"
    "$bt/apksigner" verify "$apk"
    "$bt/aapt" dump badging "$apk" > "$stage/badging.tmp"
    code=$(sed -n 's/^versionCode=0*//p' "$root/module.prop")
    grep -F "package: name='com.tailbridge.dev' versionCode='$code' versionName='$version-profile'" "$stage/badging.tmp" >/dev/null
    grep -F "launchable-activity: name='com.paras.tailbridge.NextActivity'" "$stage/badging.tmp" >/dev/null
    rm "$stage/badging.tmp"
else
    apk=${REBORN_SIGNED_APK:?Supply owner-signed Compose APK}
    mode=stable
    if (( PRIVATE )); then
        mode=private
        name="$name-qualification"
        dist="$seed/../owner"
    fi
    python3 "$here/release.py" "$seed" "$apk" "$mode"
    if (( ! PRIVATE )); then
        test -s "$here/root.json"
        (cd "$root/next/helper" && go run ./cmd/verifyseed "$here/root.json" "$seed/tailscaled-arm64" "$engine_version") > "$stage/floor"
        REBORN_BOOTSTRAP="$stage/floor"
    fi
fi

# --- stage -------------------------------------------------------------------
say "==> staging"
mkdir -p "$stage/app" "$stage/tailscale/scripts" "$stage/META-INF/com/google/android"
cp "$root/module.prop" "$root/customize.sh" "$root/service.sh" \
   "$root/uninstall.sh" "$root/LICENSE" "$root/THIRD-PARTY-NOTICES.md" "$stage/"
if (( PROFILE )); then
    sed -i 's/^APP_PACKAGE=com\.tailbridge$/APP_PACKAGE=com.tailbridge.dev/' "$stage/customize.sh"
    sed -i '/^confirm_companion /s/com\.tailbridge /com.tailbridge.dev /' "$stage/service.sh"
    grep -Fq 'confirm_companion "$runtime_dir" com.tailbridge.dev ' "$stage/service.sh"
    grep -Fx 'APP_PACKAGE=com.tailbridge.dev' "$stage/customize.sh" >/dev/null
fi
cp -R "$root/META-INF/com/google/android/." "$stage/META-INF/com/google/android/"
cp "$root/tailscale/settings.sh" "$stage/tailscale/"
cp "$root/tailscale/scripts/"*.sh "$root/tailscale/scripts/tailscaled.inotify" \
   "$root/tailscale/scripts/tailscaled.service" "$root/tailscale/scripts/tailscaled.api" \
   "$root/tailscale/scripts/tailscaled.update" "$root/tailscale/scripts/tailscaled.receive" \
   "$root/tailscale/scripts/reborn" \
   "$stage/tailscale/scripts/"
cp "$apk" "$stage/app/TailBridge.apk"
if (( ! PROFILE )); then
    python3 "$here/release.py" "$seed" "$stage/app/TailBridge.apk" "$mode"
fi
if (( PROFILE )); then
    sed -i 's|com\.tailbridge/com\.paras\.tailbridge\.ReceiveNotifier|com.tailbridge.dev/com.paras.tailbridge.ReceiveNotifier|g' \
        "$stage/tailscale/scripts/tailscaled.receive" "$stage/tailscale/scripts/tailscaled.update"
    sed -i 's/-p com\.tailbridge /-p com.tailbridge.dev /g' "$stage/tailscale/scripts/tailscaled.service"
    grep -Fq "com.tailbridge.dev/com.paras.tailbridge.ReceiveNotifier" "$stage/tailscale/scripts/tailscaled.receive"
fi
jq_pin=$(cd "$here" && python3 -B -c 'from pins import JQ; print(JQ)')
engine_pin=$(sha256sum "$seed/tailscaled-arm64" | cut -d' ' -f1)
tar_pin=raw
if (( PROFILE )); then
    mkdir -p "$dist"
    python3 "$here/profile_seed.py" "$seed/tailscaled-arm64" "$dist/profile.tgz" > "$stage/profile.hashes"
    read -r tar_pin engine_pin < "$stage/profile.hashes"
    rm "$stage/profile.hashes"
fi
printf '%s %s %s %s\n' "$engine_version" "$tar_pin" "$engine_pin" "$jq_pin" > "$stage/tailscale/inventory"
# Include reviewed jq in both variants. Only the engine requires device HTTPS.
mkdir -p "$stage/tailscale/bin"
read -r _ _ _ jq_pin < "$stage/tailscale/inventory"
for cand in "${REBORN_SEED_DIR:-}" "$root/tailscale/bin" "$here/seed-bin"; do
    [[ -n "$cand" ]] || continue
    for jq_file in "$cand/jq-arm64" "$cand/jq"; do
        if [[ -f "$jq_file" ]]; then
            cp "$jq_file" "$stage/tailscale/bin/jq-arm64"
            break 2
        fi
    done
done
printf '%s  %s\n' "$jq_pin" "$stage/tailscale/bin/jq-arm64" | sha256sum -c -
chmod 0755 "$stage/tailscale/bin/jq-arm64"
bash "$here/build-fetch.sh" "$stage/tailscale/fetch.zip"
echo slim > "$stage/tailscale/variant"
echo local > "$stage/tailscale/channel"
# A release build supplies the reviewed PUBLIC bootstrap through the checkout.
# Never download a root or take one from the daemon release endpoint.
if [ -n "${REBORN_BOOTSTRAP:-}" ]; then
    test -s "$REBORN_BOOTSTRAP"
    mv "$REBORN_BOOTSTRAP" "$stage/tailscale/bootstrap.json"
    sed -i 's/^    expected_channel=local$/    expected_channel=signed/' "$stage/customize.sh"
    grep -qx '    expected_channel=signed' "$stage/customize.sh"
    echo signed > "$stage/tailscale/channel"
    # Signed seed builds fetch the digest-addressed TUF target directly.
    read -r version _ binary jq_pin < "$stage/tailscale/inventory"
    printf '%s raw %s %s\n' "$version" "$binary" "$jq_pin" > "$stage/tailscale/inventory"
fi

# --- sanity: never ship a package that cannot install -----------------------
chmod +x "$stage/tailscale/scripts/"*
fail() { say "!! $1"; exit 1; }

# Everything Magisk/KernelSU runs at install time or boot must parse, or the
# device silently ends up with a half-installed module.
for f in "$stage"/*.sh "$stage/tailscale/settings.sh" "$stage/tailscale/scripts/"*; do
	[ -f "$f" ] || continue
	sh -n "$f" 2>/dev/null || fail "shell syntax error in ${f#$stage/}"
done

# A stray CR turns every line into a syntax error on the device. Only text
# files are checked; the APK is binary and will of course match.
crlf=$(find "$stage" -type f \
	\( -name '*.sh' -o -name '*.prop' -o -name '*.json' -o -name '*.md' -o -name 'LICENSE' \) \
	-exec grep -lU $'\r' {} + 2>/dev/null || true)
[ -z "$crlf" ] || fail "CRLF line endings in: $(echo "$crlf" | tr '\n' ' ')"

# The WebUI was removed; make sure nothing brings it back.
[ -e "$stage/webroot" ] && fail "webroot/ must not ship"
[ -e "$stage/action.sh" ] && fail "action.sh must not ship (it only existed for the WebUI)"

for req in module.prop customize.sh service.sh uninstall.sh \
	   META-INF/com/google/android/update-binary \
	   META-INF/com/google/android/updater-script \
	   tailscale/settings.sh app/TailBridge.apk \
	   tailscale/scripts/ownership.sh \
	   tailscale/scripts/reborn \
	   tailscale/scripts/keepalive.sh \
	   tailscale/scripts/tailscaled.service \
	   tailscale/scripts/tailscaled.receive; do
	[ -e "$stage/$req" ] || fail "missing $req"
done

# The boot script is the only thing that starts the daemon when the phone
# boots. An empty or missing one means a phone with no Tailscale and no
# complaint, which is exactly what happened when a broken install shipped a
# zero-byte copy of it.
[ -s "$stage/service.sh" ] || fail "service.sh is empty"
[ -s "$stage/tailscale/scripts/keepalive.sh" ] || fail "keepalive.sh is empty"

# The installer must not move the boot script into KernelSU's general
# scripts directory: the manager app can disable a script there, and a
# disabled one is skipped at boot with nothing to show for it.
if grep -Eq 'mv .*MODPATH/service[.]sh|rm .*tailscaled_service[.]sh' "$stage/customize.sh"; then
    fail "unexpected legacy boot registration or deletion"
fi
grep -Fq 'legacy_boot "$SERVICE_DIR" general-boot retire' "$stage/customize.sh" ||
    fail "legacy boot migration missing"

# The optional companion must be intact in both variants.
[ -s "$stage/app/TailBridge.apk" ] || fail "app APK is empty"
unzip -Z1 "$stage/app/TailBridge.apk" | grep -Fx 'classes.dex' >/dev/null || fail "app APK has no classes.dex"

say "    checks passed"

# Magisk and KernelSU execute uninstall.sh as a program, not through sh, so a
# non-executable one fails with permission denied: the module is removed and
# everything it installed -- including the TailBridge app -- stays behind.
chmod 0755 "$stage"/*.sh "$stage/META-INF/com/google/android/update-binary"

say "==> zipping"
mkdir -p "$dist"
# Build a fresh archive. zip otherwise keeps removed members from a prior build.
archive_dir="$(mktemp -d "$dist/.module.XXXXXXXX")"
trap 'rm -rf "$stage" "$archive_dir"' EXIT
( cd "$stage" && zip -qr9 "$archive_dir/module.zip" . -x '.*' )
unzip -tq "$archive_dir/module.zip" >/dev/null
if (( ! PRIVATE )); then mv -f "$archive_dir/module.zip" "$dist/${name}.zip"; fi

if [ "$FULL" = 1 ]; then
    if (( ! PRIVATE )); then rm "$stage/tailscale/fetch.zip"; fi
	# Binaries may already be in tailscale/bin (CI downloads them there first)
	# or in builder/seed-bin (local builds).
	seed=""
	for cand in "${REBORN_SEED_DIR:-}" "$root/tailscale/bin" "$here/seed-bin"; do
		[ -n "$(find "$cand" -maxdepth 1 -name 'tailscaled*' 2>/dev/null)" ] && { seed="$cand"; break; }
	done
	[ -n "$seed" ] || { say "!! --full needs tailscaled + jq in tailscale/bin or builder/seed-bin"; exit 1; }
	mkdir -p "$stage/tailscale/bin"
	cp "$seed/tailscaled-${arch}" "$stage/tailscale/bin/tailscaled-${arch}" 2>/dev/null ||
		cp "$seed/tailscaled" "$stage/tailscale/bin/tailscaled-${arch}"
	[ -s "$stage/tailscale/bin/tailscaled-${arch}" ] || fail "tailscaled missing from $seed"
	[ -s "$stage/tailscale/bin/jq-${arch}" ] || fail "jq missing from $seed"
	# Full development builds may contain an unreleased local engine.
    printf '%s  %s\n' "$engine_pin" "$stage/tailscale/bin/tailscaled-arm64" | sha256sum -c -
    echo full > "$stage/tailscale/variant"
    chmod 0755 "$stage/tailscale/bin/tailscaled-arm64"
    sha256sum "$stage/tailscale/bin/tailscaled-arm64" "$stage/tailscale/bin/jq-arm64" |
        cut -d' ' -f1 > "$stage/tailscale/offline.sha256"
    ( cd "$stage" && zip -qr9 "$archive_dir/full.zip" . -x '.*' )
    unzip -tq "$archive_dir/full.zip" >/dev/null
    mv -f "$archive_dir/full.zip" "$dist/${name}-full.zip"
fi

for z in "$dist/${name}.zip" "$dist/${name}-full.zip"; do
	[ -f "$z" ] || continue
	say ""
	say "==> $(basename "$z")  ($(du -h "$z" | cut -f1))"
	unzip -l "$z" | grep -E 'module.prop|TailBridge|customize.sh|settings.sh|bin/' || true
done
say ""
say "Done."