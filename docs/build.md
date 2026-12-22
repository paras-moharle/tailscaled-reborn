# Build from source

[Project home](../README.md) · [All handbooks](README.md)

Use a full Git checkout on Linux x86-64. Run these commands from the repository root. The source tree contains no production credentials. Build tools and dependency downloads require internet access on first use.

## Android

Install JDK 17, Gradle 8.11.1, Android command-line tools, SDK platform 36 extension 19 and Build Tools 37.0.0. Set `JAVA_HOME` and `ANDROID_HOME` and put Gradle and the JDK on PATH. Accept the Android SDK licenses. Use a fresh development environment without release signing settings.

```sh
sdkmanager "platforms;android-36-ext19" "build-tools;37.0.0"
export ANDROID_USER_HOME="$HOME/.local/share/tailbridge-dev"
install -d -m 700 "$ANDROID_USER_HOME"
gradle --no-daemon -p next -PdevSender=false testDebugUnitTest lintDebug lintProfile assembleProfile assembleRelease
```

Android Gradle Plugin 8.9.2 and Kotlin 2.1.21 are pinned in [the build](../next/build.gradle.kts). Look under `next/build/outputs/apk/`. Debug and optimized Profile use `com.tailbridge.dev`. Profile uses the local debug certificate. Different certificates cannot update one another. Release produces the unsigned `com.tailbridge` APK. The lower-code qualification variant is reserved for migration testing. Do not distribute development builds as updates.

## Host tests

Use Go 1.27.5, Python 3.11 or newer, Node.js 22 or newer, Git, Bash, GNU coreutils, patch, tar, gzip, zip, unzip and a working C toolchain for the race detector. Install ShellCheck and actionlint for the script checks.

```sh
(cd next/helper && go mod download && go mod verify && go test -race ./... && go vet ./...)
python3 -B -m unittest discover -s tests
node --test builder/scheduler/worker.test.mjs
shellcheck -s sh -S warning tailscale/scripts/reborn
actionlint
```

Keep the full history for installer tests that replay earlier service scripts. Preserve source checksums. Do not edit a release pin to make a mismatch pass.

### Reproduce the GitHub qualification workspace

In a fresh checkout, run `bash builder/prepare-engine-ci.sh` once. It assembles the ignored `engine-ci/` directory from committed source at HEAD and the CI-specific files in `builder/engine-ci/`. It refuses to overwrite an existing workspace. Run `(cd engine-ci && python3 -B -m unittest discover -s tests)` to check the isolated build and its workflow permissions. The main test suite reads the same active workflows under `.github/workflows/`.

## ARM64 engine and development modules

Check [the manifest](../builder/release.json) before starting. The example targets Tailscale v1.106.7, Reborn revision 8. Source pins and integration inventory are part of the identity. Use a clean shell with no CI or signing variables. Allow space for Go caches and the state compatibility builds.

```bash
set -euo pipefail
export PATH="$ANDROID_HOME/build-tools/37.0.0:$PATH"
export REBORN_SEED_DIR="$(mktemp -d)"
export REBORN_OUTPUT="$REBORN_SEED_DIR"
export REBORN_UPSTREAM_COMMIT=d2641f8fb86254fe12d145ff57e6846603ef0257
export PATCH=8
bash builder/build-binaries.sh v1.106.7
tar -xOf "$REBORN_SEED_DIR/tailscale_1.106.7_arm64.tgz" tailscaled > "$REBORN_SEED_DIR/tailscaled-arm64"
python3 -B -m builder.qualify "$REBORN_SEED_DIR" "$REBORN_SEED_DIR/tailscaled-arm64" 8
python3 -B builder/release.py "$REBORN_SEED_DIR"
```

Supply the pinned ARM64 jq. The historical [v1.0.39 release](https://github.com/paras-moharle/tailscaled-reborn/releases/tag/v1.0.39) Full ZIP is the reference. Set `OLD_FULL` to its local filename. Extract only jq. Stop if the digest differs.

```bash
unzip -p "$OLD_FULL" tailscale/bin/jq-arm64 > "$REBORN_SEED_DIR/jq-arm64"
echo "100d88b043eb9286eb71f1a28fd3f7f92adca98f78796af82a738c930e57f87b  $REBORN_SEED_DIR/jq-arm64" | sha256sum -c -
bash builder/build-module.sh --compose-profile --full
bash builder/build-module.sh --compose-profile
```

Development outputs go to `next/build/profile/modules/`. Use Full for offline packaging checks. Slim needs a matching retrievable engine at install time. A successful build does not authorize installation. Production packaging additionally requires a verified release APK, bootstrap trust and a separately approved distribution process.

[Contribution guidelines](CONTRIBUTING.md) · [Security boundaries](SECURITY.md)
