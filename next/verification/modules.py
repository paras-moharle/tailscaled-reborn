"""Verify the two Compose host artifacts without installing or running their payloads."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'next/build/qualification'
APK = ROOT / 'next/build/outputs/apk/profile/TailBridge-profile.apk'
BT = Path(os.environ['ANDROID_HOME']) / 'build-tools/37.0.0'
SEED = Path(os.environ['REBORN_SEED_DIR']).resolve()


def require(value, label):
    if not value:
        raise SystemExit('Failed verification of ' + label)


def verify():
    subprocess.run([BT / 'apksigner', 'verify', APK], check=True)
    manifest = subprocess.check_output([BT / 'aapt', 'dump', 'xmltree', APK, 'AndroidManifest.xml'], text=True)
    for component in ('NextActivity', 'ShareActivity', 'TransferService', 'FilesProvider', 'RemoteDocuments', 'TailscaleDocuments'):
        require(manifest.count('="com.paras.tailbridge.' + component + '"') == 1, component)
    for action in ('SEND', 'SEND_MULTIPLE', 'MAIN'):
        require(manifest.count('="android.intent.action.' + action + '"') == 1, action)
    require('com.paras.tailbridge.MainActivity' in manifest, 'activity alias')
    release = ROOT / 'next/build/outputs/apk/release/TailBridge-release-unsigned.apk'
    for package, apk in [('com.tailbridge', release), ('com.tailbridge.dev', APK)]:
        xml = subprocess.check_output([BT / 'aapt', 'dump', 'xmltree', apk, 'AndroidManifest.xml'], text=True)
        require(xml.count('="com.paras.tailbridge.ReceiveNotifier"') == 1, 'arrival receiver')
        require('="android.permission.DUMP"' in xml, 'broadcast permission')
        for authority in ['files', 'docs', 'drive']:
            require(xml.count(f'="{package}.{authority}"') == 1, 'provider authority')
        require('="android.permission.MANAGE_DOCUMENTS"' in xml, 'document permissions')
        badging = subprocess.check_output([BT / 'aapt', 'dump', 'badging', apk], text=True)
        code = int(next(line.split('=')[1] for line in (ROOT/'module.prop').read_text().splitlines()
                        if line.startswith('versionCode=')))
        require(f"package: name='{package}' versionCode='{code}'" in badging, 'version code')
    base = next(x[8:] for x in (ROOT / 'module.prop').read_text().splitlines() if x.startswith('version='))
    engine = (SEED / "tailscaled-arm64").read_bytes()
    require(engine[:6] == b"\x7fELF\x02\x01" and engine[18:20] == b"\xb7\0" and
            b"/system/bin/linker64" in engine, "Android ARM64")
    for entry in ("ADBRelay", "RunCLI", "collectWaiting", "publishStream", "receiptHistory", "sweepLocks", "send"):
        require(("rebornbridge." + entry).encode() in engine, entry)
    with zipfile.ZipFile(APK) as app:
        dex = b"".join(app.read(f) for f in app.namelist() if f.endswith(".dex"))
    for feature in (b"receipts-v1", b"send-v1", b"drive-read-v2", b"drive-create-v1", b"session-v2", b"peer-check-v1", b"connection-v1", b"network-inspect-v1", b"dns-policy-v1", b"service-v1", b"adb-tailnet-v1"):
        require(feature in engine and feature in dex, "APK and engine contract")
    pins = [hashlib.sha256(file.read_bytes()).hexdigest() for file in
            (OUT/"profile.tgz", SEED/"tailscaled-arm64", SEED/"jq-arm64")]
    for variant, suffix in [('slim', ''), ('full', '-full')]:
        path = OUT / f'Tailscaled-Reborn-{base}-Compose-Dev{suffix}.zip'
        with zipfile.ZipFile(path) as z, tempfile.TemporaryDirectory() as tmp:
            names = z.namelist()
            version, *listed = z.read("tailscale/inventory").decode().split()
            require(listed == pins and version.encode() in engine and
                    version == os.environ["REBORN_PROFILE_VERSION"], "version and pins")
            cli = z.read("tailscale/scripts/reborn")
            require(b"--reborn-wireless" not in engine and b"reborn wireless" not in cli
                    and b"reborn adb boot" in cli and b"--reborn-adb restore" in z.read("tailscale/scripts/keepalive.sh")
                    and b"--reborn-adb off" in z.read("uninstall.sh"), "ADB replacement and recovery")
            require(cli == (ROOT/"tailscale/scripts/reborn").read_bytes() and
                    b"--reborn-receipts list" in cli and b"receipts-v1" in cli and b"drive-read-v2" in cli and b"drive-create-v1" in cli, "CLI history contract")
            require(("tailscale/fetch.zip" in names) == (variant == "slim"), "standalone installer")
            require(z.read("tailscale/bin/jq-arm64") == (SEED/"jq-arm64").read_bytes(), "bundled jq")
            require(len(set(names)) == len(names) and z.testzip() is None, 'ZIP inventory')
            require(z.read('app/TailBridge.apk') == APK.read_bytes(), 'embedded profile')
            require(z.read('module.prop') == (ROOT / 'module.prop').read_bytes(), 'identity')
            require(z.read('tailscale/variant').decode().strip() == variant, 'variant')
            require(('tailscale/bin/tailscaled-arm64' in names) == (variant == 'full'), 'offline seed')
            for name in names:
                if name in ('service.sh', 'uninstall.sh') or name.startswith('tailscale/scripts/'):
                    require(z.getinfo(name).external_attr >> 16 & 0o111, name)
            receiver = z.read('tailscale/scripts/tailscaled.receive').decode()
            require('com.tailbridge.dev/com.paras.tailbridge.ReceiveNotifier' in receiver, 'profile recipient')
            require('com.tailbridge/com.paras.tailbridge.ReceiveNotifier' not in receiver, 'production recipient')
            require(not any(n.startswith('desktop/') for n in names), 'retired desktop integrations')
            script = z.read('customize.sh').decode()
            expected = (ROOT / 'customize.sh').read_text().replace('APP_PACKAGE=com.tailbridge',
                                                                   'APP_PACKAGE=com.tailbridge.dev')
            require(script == expected and 'APP_PACKAGE=com.tailbridge.dev' in script, 'installer')
            stage = script[script.index('verified() {'):script.index('[ "$ARCH" = arm64 ]')]
            fixture = """
work=$PWD
ZIPFILE=$1
fetch_pinned() {
    case "$1" in
        *.tgz) source_file=$ARCHIVE ;;
        *) return 1 ;;
    esac
    cp "$source_file" "$2" && verified "$2" "$3"
}
stage_inputs
"""
            subprocess.run(['sh', '-c', stage + fixture, 'sh', path], cwd=tmp, check=True,
                           timeout=20, env=dict(PATH='/usr/bin:/bin', ARCHIVE=str(OUT/'profile.tgz')))
            require((Path(tmp) / 'TailBridge.apk').read_bytes() == APK.read_bytes(), 'staged companion')
            require((Path(tmp)/'bin/jq').read_bytes() == (SEED/'jq-arm64').read_bytes(), 'pinned jq')
            if variant == 'slim':
                with zipfile.ZipFile(Path(tmp)/'fetch.zip') as helper:
                    require(b'Lcom/paras/tailbridge/AssetFetch;' in helper.read('classes.dex'), 'HTTPS helper')
            binary = Path(tmp) / 'bin/tailscaled'
            require(binary.samefile(binary.with_name('reborn-controller')), 'controller link')
            require(binary.read_bytes() == (SEED/'tailscaled-arm64').read_bytes(), 'engine')
            print(variant, path.stat().st_size, 'bytes, host staging passed')


if __name__ == '__main__':
    verify()
