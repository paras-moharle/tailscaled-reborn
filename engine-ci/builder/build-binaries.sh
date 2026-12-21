#!/usr/bin/env bash
# build-binaries.sh — build Android tailscaled binaries for a given Tailscale
# release.
#
#   ./builder/build-binaries.sh                 # latest upstream stable release
#   ./builder/build-binaries.sh v1.104.1        # a specific tag
#   ./builder/build-binaries.sh --with-arm v1.104.1
#
# Produces in dist/:
#   tailscale_<ver>_arm64.tgz      (always)
#   tailscale_<ver>_arm.tgz        (only with --with-arm)
#   SHA256SUMS
#
# The tgz layout (a single file named `tailscaled` at the root) is what the
# in-binary `tailscale update` expects to extract, and what customize.sh
# untars on install. Keep it that way.
set -euo pipefail

WITH_ARM=0
while [ $# -gt 0 ]; do
	case "$1" in
	--with-arm) WITH_ARM=1; shift ;;
	-*) echo "unknown option: $1" >&2; exit 1 ;;
	*) break ;;
	esac
done

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/.." && pwd)"
UPSTREAM="https://github.com/tailscale/tailscale.git"
TS_UPDATE_REPO="${TS_UPDATE_REPO:-paras-moharle/tailscaled-reborn}"

TAG="${1:-}"
if [ -z "$TAG" ]; then
	echo "==> Resolving latest Tailscale stable release"
	TAG="$(git ls-remote --tags --refs "$UPSTREAM" \
		| awk '{print $2}' | sed 's|refs/tags/||' \
		| grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -1)"
	[ -n "$TAG" ] || { echo "!! could not resolve latest release" >&2; exit 1; }
fi
echo "==> Building Tailscale $TAG"

VERSION="${TAG#v}"                      # 1.104.1
SHORT="${VERSION%%-*}"                  # strip -pre / -dev suffixes for asset names

WORKDIR="$(mktemp -d)"
OUT="${REBORN_OUTPUT:-$REPO_ROOT/dist}"
mkdir -p "$OUT"
trap 'rm -rf "$WORKDIR"' EXIT

echo "==> Fetching upstream $TAG"
if [[ -n "${REBORN_UPSTREAM_COMMIT:-}" ]]; then
    [[ "$TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ && "$REBORN_UPSTREAM_COMMIT" =~ ^[0-9a-f]{40}$ ]]
    [[ "${PATCH:-1}" =~ ^[1-9][0-9]{0,5}$ ]]
    [[ "$(go env GOVERSION)" = "go$(awk '/^go /{print $2}' "$HERE/go.mod")" ]]
    (cd "$WORKDIR" && GOWORK=off go mod download -json "tailscale.com@$TAG") > "$OUT/source.json"
    src=$(python3 - "$OUT/source.json" "$TAG" "$REBORN_UPSTREAM_COMMIT" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
o=d["Origin"]
if (d["Version"]!=sys.argv[2] or o["Hash"]!=sys.argv[3] or o["URL"]!="https://github.com/tailscale/tailscale"
    or o["Ref"]!="refs/tags/"+sys.argv[2] or not d["Sum"].startswith("h1:")):
    raise SystemExit("Unconfirmed Go module origin")
print(d["Dir"])
PY
    )
    cp -R "$src" "$WORKDIR/tailscale"
    chmod -R u+w "$WORKDIR/tailscale"
    python3 - "$OUT/source.json" <<'PY'
import json,sys
from pathlib import Path
p=Path(sys.argv[1])
data=json.loads(p.read_bytes())
p.write_text(json.dumps({k:data[k] for k in ("Version","Origin","Sum","GoModSum","Path")})+"\n")
PY
    export GIT_CEILING_DIRECTORIES="$WORKDIR"
else
    git clone -q --depth 1 --branch "$TAG" "$UPSTREAM" "$WORKDIR/tailscale"
fi
python3 "$HERE/integrations.py" "$WORKDIR/tailscale" "$WORKDIR/clean.json"
echo "==> Applying Android port"
TS_UPDATE_REPO="$TS_UPDATE_REPO" "$HERE/port-android.sh" "$WORKDIR/tailscale"
python3 "$HERE/attach-bridge.py" "$WORKDIR/tailscale"

python3 "$HERE/integrations.py" "$WORKDIR/tailscale" "$OUT/integrations.json" "$WORKDIR/clean.json"
(cd "$WORKDIR" && go work init ./tailscale "$REPO_ROOT/next/helper")
cd "$WORKDIR/tailscale"

if [[ -n "${REBORN_UPSTREAM_COMMIT:-}" ]]; then
    VERSION_GIT_HASH=$REBORN_UPSTREAM_COMMIT
    VERSION_SHORT=$VERSION
    VERSION_LONG="$VERSION-t${VERSION_GIT_HASH:0:9}-reborn.r${PATCH:-1}"
    [[ "$(cat VERSION.txt)" == "$VERSION" ]]
else
    eval "$(./build_dist.sh shellvars)"
fi
echo "==> upstream reports: $VERSION_LONG ($VERSION_GIT_HASH)"

BUILD_TAGS="$(GOOS= GOARCH= go run ./cmd/featuretags \
	--remove 'aws,bird,tap,kube,completion,completion_scripts,wakeonlan,capture,systray,syspolicy,appconnectors,identityfederation,usermetrics,logtail,netlog,linuxdnsfight,tpm' \
	--add 'cli')"

LDFLAGS="-X tailscale.com/version.longStamp=${VERSION_LONG} \
-X tailscale.com/version.shortStamp=${VERSION_SHORT} \
-X tailscale.com/version.gitCommitStamp=${VERSION_GIT_HASH} \
-w -s"

mkdir -p "$OUT"

# CGO_ENABLED=0 produces a self-contained binary with no NDK requirement.
# The upstream author builds with cgo+NDK; cgo=0 builds cleanly for arm64 and
# removes the NDK from CI entirely. Tailscale DNS on Android goes through the
# patched net/dns manager, not the libc resolver, so this is safe.
#
# Caveat: Go's 32-bit android/arm port REQUIRES external linking, so the
# legacy arm build needs cgo plus the Android NDK. arm64 is the only arch
# built by default — every 64-bit Android device is covered.
export CGO_ENABLED=0

build_arch() {
	local ARCH="$1"
	case "$ARCH" in
	arm64) GOARCH_TARGET=arm64 ;;
	arm) GOARCH_TARGET=arm ;;
	esac
	echo "==> Building $ARCH (cgo=$CGO_ENABLED)"
	GOOS=android GOARCH="$GOARCH_TARGET" go build \
		-tags="$BUILD_TAGS" \
		-ldflags="$LDFLAGS" \
		-o "$WORKDIR/tailscaled.$ARCH" \
		-buildvcs=false -trimpath ./cmd/tailscaled

	# Sanity check: must be an Android ELF, not a host binary.
	file "$WORKDIR/tailscaled.$ARCH" | grep -q 'ELF' || {
		echo "!! $ARCH: not an ELF binary" >&2; exit 1; }
	file "$WORKDIR/tailscaled.$ARCH" | grep -q 'linker6\|linker' || {
		echo "!! $ARCH: not an Android-linked binary" >&2; exit 1; }

	tar --format=ustar --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=0755 -czf "$OUT/tailscale_${SHORT}_${ARCH}.tgz" \
		-C "$WORKDIR" --transform="s/tailscaled.${ARCH}/tailscaled/" "tailscaled.${ARCH}"
	echo "    -> dist/tailscale_${SHORT}_${ARCH}.tgz ($(du -h "$OUT/tailscale_${SHORT}_${ARCH}.tgz" | cut -f1))"
}

build_arch arm64

if [ "$WITH_ARM" -eq 1 ]; then
	if [ -z "${ANDROID_NDK_PATH:-}" ]; then
		echo "!! --with-arm needs the Android NDK." >&2
		echo "!! Set ANDROID_NDK_PATH to \$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin" >&2
		exit 1
	fi
	echo "==> Building legacy arm (cgo=1, NDK r27c required)"
	CGO_ENABLED=1 \
	PATH="${ANDROID_NDK_PATH}:$PATH" \
	build_arch arm
fi

go mod verify
cd "$OUT"
sha256sum tailscale_${SHORT}_*.tgz > SHA256SUMS

# Machine-readable "what is current" pointer.
#
# Deliberately NOT the GitHub API: unauthenticated api.github.com is limited to
# 60 requests/hour PER IP, and phones sit behind CGNAT where a whole mobile
# carrier can share one address. Checking for updates through the API means a
# phone can get 403'd for hours. Attach this to the release and read it via
# https://github.com/<owner>/<repo>/releases/latest/download/latest.json,
# which is a plain redirect with no rate limit.
cat > latest.json <<JSON
{
  "version": "${SHORT}",
  "tag": "v${SHORT}-android",
  "longVersion": "${VERSION_LONG}",
  "gitCommit": "${VERSION_GIT_HASH}",
  "archiveSHA256": "$(sha256sum "tailscale_${SHORT}_arm64.tgz" | cut -d' ' -f1)",
  "binarySHA256": "$(sha256sum "$WORKDIR/tailscaled.arm64" | cut -d' ' -f1)",
  "assets": {
    "arm64": "tailscale_${SHORT}_arm64.tgz"
  }
}
JSON

echo
echo "==> Done"
ls -1 tailscale_${SHORT}_*.tgz
echo "SHA256SUMS and latest.json written."
echo
echo "Release tag to publish:  v${SHORT}-android"
echo "Assets must be named:   tailscale_${SHORT}_arm.tgz, tailscale_${SHORT}_arm64.tgz"
echo "                        SHA256SUMS, latest.json"