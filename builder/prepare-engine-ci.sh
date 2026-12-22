#!/usr/bin/env bash
# Only committed build inputs enter the isolated workspace. Keep operator tools out.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
mkdir engine-ci
git archive HEAD -- LICENSE module.prop \
  builder/{release.json,androidrouter,attach-bridge.py,build-binaries.sh,check_release.py,dev-engine.json,discover.py,go.mod,integrations.json,integrations.py,pins.py,port-android.sh} \
  builder/fixtures/{check-state.sh,filestore.go.txt} builder/patches/android-core.patch \
  builder/scheduler/{worker.mjs,worker.test.mjs} \
  next/helper/{go.mod,go.sum,main.go,main_test.go,androiddns,bridge,update} |
  tar -x -C engine-ci
git archive HEAD:builder/engine-ci | tar -x -C engine-ci
