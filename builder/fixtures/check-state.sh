#!/usr/bin/env bash
# Synthetic state only. Default uses preserved pins, CI supplies module coordinates. No daemon, root operations or user state.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
umask 077
mkdir -p "$root/next/build"
d=$(mktemp -d "$root/next/build/state-check.XXXXXXXX")
trap 'rm -rf "$d"' EXIT
cp "$root/builder/fixtures/filestore.go.txt" "$d/main.go"
old=${1:-1.104.6}
new=${3:-1.104.7}
[[ $# == 0 || ( $# == 4 && -n "$2" && -n "$4" ) ]]
build_reader() {
    local version=$1 commit=$2 output=$3 src
    [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
    if [[ -n "$commit" ]]; then
        [[ "$commit" =~ ^[0-9a-f]{40}$ ]]
        src=$(cd "$d" && GOWORK=off go mod download -json "tailscale.com@v$version" |
            python3 -c 'import json,sys
m=json.load(sys.stdin)
if m["Origin"]["Hash"]!=sys.argv[1] or m["Origin"]["URL"]!="https://github.com/tailscale/tailscale":
    raise SystemExit("state reader source mismatch")
print(m["Dir"])' "$commit")
    else
        echo "Missing upstream state fixture coordinate" >&2
        exit 1
    fi
    (cd "$src"
     [[ $(cat VERSION.txt) == "$version" ]]
     GOWORK=off go build -mod=readonly -o "$d/$output" "$d/main.go")
}
if [[ $# == 0 ]]; then
    export GOPROXY=off
    set -- "$old" c54807352ae196919497b3f8fddc3cedf88368b9 "$new" cbc74fe48ef1b1649f69a4d9a602319427e25102
fi
build_reader "$old" "${2:-}" old
build_reader "$new" "${4:-}" new
"$d/old" "$d/state" old
cp "$d/state" "$d/before"
"$d/new" "$d/state" new
"$d/old" "$d/state" read
python3 -B - "$d" <<'PY'
import base64,json,pathlib,sys
d=pathlib.Path(sys.argv[1])
a,b=[json.loads((d/k).read_bytes()) for k in ['before','state']]
for k in a:
    if k.startswith('profile-'):
        old,new=[json.loads(base64.b64decode(x[k])) for x in (a,b)]
        old['ShieldsUp']=True
        assert old==new
    else: assert a[k]==b[k]
del b['profile-aa01']
(d/'partial').write_text(json.dumps(b))
PY
printf '{' > "$d/truncated"
for bad in partial truncated; do
    if "$d/old" "$d/$bad" read >/dev/null 2>&1; then exit 1; fi
done
echo "Synthetic FileStore and Prefs $old -> $new -> $old passed, partial and truncated rejected"
