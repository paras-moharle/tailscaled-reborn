import shutil
import hashlib
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
from builder.pins import inventory

ROOT = Path(__file__).resolve().parents[1]
SOURCE = (ROOT / 'customize.sh').read_text()
STAGE = SOURCE[SOURCE.index('verified() {'):SOURCE.index('[ "$ARCH" = arm64 ]')]
ELF = b'\x7fELF\x02\x01' + bytes(12) + b'\xb7\0'


def digest(data):
    return hashlib.sha256(data).hexdigest()


class Staging(unittest.TestCase):
    def test_companion_volume_selection(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            for present, skip, press, expected in [
                (True,False,'DOWN','no'), (True,True,'UP','yes'),
                (True,False,'','yes'), (True,True,'','no'),
                (False,False,'rawdown','no'), (True,True,'rawup','yes'),
                (True,True,'repeat','no'), (False,False,'unavailable','yes'),
                (False,False,'DOWN','no'), (False,True,'UP','yes'),
                (False,True,'','no'), (False,False,'','yes'),
            ]:
                marker = root/'.skip-tailbridge'
                marker.unlink(missing_ok=True)
                if skip:
                    marker.touch()
                (root/'asked').unlink(missing_ok=True)
                code = STAGE + """
TS_DIR=$PWD
ui_print() { :; }
timeout() {
    if [ "$2" = pm ]; then
        [ "$present" = 1 ] && echo package:/data/app/fake/base.apk
        return
    fi
    touch asked
    echo '/dev/input/event0: EV_KEY KEY_VOLUMEUP UP'
    echo '/dev/input/event0: EV_KEY KEY_POWER DOWN'
    case "$pressed" in
        rawup) echo '/dev/input/event0: 0001 0073 00000001' ;;
        rawdown) echo '/dev/input/event0: 0001 0072 00000001' ;;
        repeat) echo '/dev/input/event0: 0001 0073 00000002' ;;
        unavailable) return 127 ;;
        *) echo "/dev/input/event0: EV_KEY KEY_VOLUME$pressed DOWN" ;;
    esac
}
choose_companion
echo "$install_app"
"""
                got = subprocess.check_output(['sh','-c',f'present={int(present)}; pressed={press}\n'+code],
                                              cwd=root,text=True,timeout=4)
                self.assertEqual(expected,got.strip())
                self.assertTrue((root/'asked').exists())

    def test_same_engine_receiver_staging(self):
        import fcntl
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            for folder in ['scripts','bin','generations','module']:
                (root/folder).mkdir()
            (root/'generations/state.json').write_text('{}')
            for name in ['controller.sha256','reborn-controller','tailscaled','jq']:
                (root/'bin'/name).write_text(name)
            for script in (ROOT/'tailscale/scripts').iterdir():
                if script.is_file():
                    (root/'scripts'/script.name).write_text('echo prior')
            (root/'settings.sh').write_text('settings')
            work = root/'work'
            shutil.copytree(root/'scripts',work/'scripts')
            shutil.copytree(root/'bin',work/'bin')
            shutil.copy(root/'settings.sh',work)
            (work/'scripts/tailscaled.receive').write_text('echo new')
            init = """
set -eu
TS_DIR=$PWD
TS_SCRIPTS_DIR=$PWD/scripts
TS_SCRIPTS=$TS_SCRIPTS_DIR
MODPATH=$PWD/module
work=$PWD/work
channel=local
ui_print() { :; }
abort() { echo "$1"; exit 55; }
"""
            locks = SOURCE[SOURCE.index('for entry in update.lock'):SOURCE.index('# Old installations')]+ 'exit 56; fi\n'
            stage = SOURCE[SOURCE.index('if [ "$refresh" = yes ]; then'):SOURCE.index('# Classify state')]
            boot = (ROOT/'service.sh').read_text()
            promote = boot[boot.index('promote_receiver()'):boot.index('module=/data/adb/modules')]+ 'promote_receiver "$MODPATH" "$TS_DIR"'
            def run(code):
                return subprocess.run(['sh','-c',init+code],cwd=root,timeout=4,capture_output=True,text=True)
            install = STAGE+locks+stage
            receiver = root/'scripts/tailscaled.receive'
            with (root/'receiver.lock').open('w') as r, (root/'supervisor.lock').open('w') as s:
                for lock in (r,s):
                    fcntl.flock(lock,fcntl.LOCK_EX)
                for name in ('transfer','receive-sweep','lifecycle','update'):
                    with (root/(name+'.lock')).open('w') as lock:
                        fcntl.flock(lock,fcntl.LOCK_EX)
                        self.assertEqual(55,run(install).returncode)
                (work/'bin/jq').write_text('changed')
                self.assertEqual(55,run(install).returncode)
                (work/'bin/jq').write_text('jq')
                result = run(install)
                self.assertEqual(0,result.returncode,result.stderr)
                self.assertNotEqual(0,run(promote).returncode)
            (root/'module/receiver.next').write_text('echo corrupt')
            self.assertNotEqual(0,run(promote).returncode)
            self.assertEqual('echo prior',receiver.read_text())
            (root/'module/receiver.next').write_text('echo new')
            for _ in range(2):
                result = run(promote)
                self.assertEqual(0,result.returncode,result.stderr)
                self.assertEqual('echo new',receiver.read_text())
                self.assertEqual(0o755,receiver.stat().st_mode & 0o777)

    def test_metadata(self):
        raw = (ROOT / 'builder/fixtures/state-baseline.json').read_text()
        inventory(raw)
        with self.assertRaises(ValueError):
            inventory('{"version":"1.2.3",' + raw.strip()[1:])
        for field in ('repo', 'assets', 'version', 'archiveSHA256', 'binarySHA256', 'tag'):
            with self.assertRaises(ValueError):
                inventory(json.dumps({**json.loads(raw), field: 'invalid'}))

    def test_stage(self):
        for mode in ('full', 'slim'):
            for fault in ('none', 'wrongABI', 'tampered', 'jq', 'missingScript', 'offline', 'fallback', 'certificate', 'noDownloader', 'badArchive', 'signed', 'signedCorrupt', 'signedMissing', 'signedDowngrade', 'absentChannel', 'emptyChannel', 'unknownChannel'):
                with self.subTest(mode=mode, fault=fault), tempfile.TemporaryDirectory() as d:
                    root = Path(d)
                    daemon = ELF if fault != 'wrongABI' else ELF[:-2] + b'xx'
                    jq = ELF + b'jq'
                    (root/'tailscaled').write_bytes(daemon)
                    with tarfile.open(root/'archive', 'w:gz') as t:
                        t.add(root/'tailscaled', arcname='tailscaled')
                    archive = digest((root/'archive').read_bytes())
                    if fault == 'badArchive' and mode == 'slim':
                        archive = '0'*64
                    if fault.startswith('signed'):
                        archive='raw'
                    binary = digest(daemon) if fault not in ('tampered','signedCorrupt') else '0'*64
                    j = digest(jq) if fault != 'jq' else '0'*64
                    (root/'jq').write_bytes(jq)
                    with zipfile.ZipFile(root/'module.zip', 'w') as z:
                        for p in [ROOT/'tailscale/settings.sh', *(ROOT/'tailscale/scripts').iterdir()]:
                            if fault != 'missingScript' or p.name != 'reborn':
                                z.write(p, p.relative_to(ROOT))
                        z.writestr('app/TailBridge.apk', b'inert')
                        z.writestr('tailscale/variant', mode)
                        z.writestr('tailscale/bin/jq-arm64', jq)
                        z.writestr('tailscale/fetch.zip', b'inert transport')
                        if fault.startswith('signed'):
                            z.writestr('tailscale/channel','local' if fault=='signedDowngrade' else 'signed')
                            if fault!='signedMissing':
                                z.writestr('tailscale/bootstrap.json','inert floor')
                        elif fault!='absentChannel':
                            z.writestr('tailscale/channel',{'emptyChannel':'','unknownChannel':'bad'}.get(fault,'local'))
                        if mode == 'full':
                            z.writestr('tailscale/offline.sha256', f'{binary}\n{j}\n')
                            z.writestr('tailscale/bin/tailscaled-arm64', daemon)
                        else:
                            z.writestr('tailscale/inventory', f'1.2.3 {archive} {binary} {j}\n')
                    (root/'work').mkdir()
                    (root/fault).touch() if fault in ('offline', 'fallback', 'certificate', 'noDownloader') else None
                    helper = root/'app_process'
                    if fault != 'noDownloader':
                        helper.touch(mode=0o700)
                    script = STAGE.replace('/system/bin/app_process', str(helper))
                    if fault.startswith('signed'):
                        script=script.replace('expected_channel=local','expected_channel=signed')
                    # Reproduce BusyBox success for absent members on any host.
                    script+='''
unzip() {
    if [ "$1" = -p ] && ! /usr/bin/unzip -Z1 "$2" "$3" >/dev/null 2>&1; then return 0; fi
    /usr/bin/unzip "$@"
}
'''
                    result = subprocess.run(['sh', '-c', script + """
work=$PWD/work
ZIPFILE=$PWD/module.zip
ui_print() { echo "$*"; }
command() {
    if [ "$2" = curl ] && { [ -e fallback ] || [ -e certificate ] || [ -e noDownloader ]; }; then
        return 1
    fi
    return 0
}
timeout() {
    echo "$CLASSPATH $*" >> calls
    [ ! -e offline ] || return 1
    [ ! -e certificate ] || return 60
    for dst do :; done
    case "$*" in
        *download/engine-*) cp tailscaled "$dst" ;;
        *) cp archive "$dst" ;;
    esac
}
stage_inputs
"""], cwd=d, timeout=4, capture_output=True)
                    ok = fault in ('none', 'fallback', 'signed') or (mode == 'full' and fault in (
                        'offline', 'certificate', 'noDownloader', 'badArchive'))
                    self.assertEqual(ok, result.returncode == 0)
                    if ok:
                        self.assertEqual(daemon, (root/'work/bin/tailscaled').read_bytes())
                        self.assertEqual(jq, (root/'work/bin/jq').read_bytes())
                    if fault == 'signed':
                        self.assertEqual((root/'work/bin/bootstrap.json').read_bytes(), b'inert floor')
                    if fault == 'none':
                        for previous in ('full', 'slim'):
                            for cli in (False, True):
                                with self.subTest(previous=previous, new=mode, cli=cli):
                                    self.migrate(root, previous, daemon, cli)
                    if mode == 'full':
                        self.assertFalse((root/'calls').exists())
                    elif fault == 'noDownloader':
                        self.assertIn(b'full offline ZIP', result.stdout)
                        self.assertFalse((root/'calls').exists())
                    elif fault != 'missingScript':
                        calls = (root/'calls').read_text().splitlines()
                        self.assertLessEqual(len(calls), 2)
                        for call in calls:
                            if fault in ('fallback', 'certificate'):
                                self.assertIn('fetch.zip 130 ', call)
                                self.assertIn('com.paras.tailbridge.AssetFetch', call)
                                self.assertNotIn('TailBridge.apk', call)
                            else:
                                self.assertIn('curl -q --proto =https --proto-redir =https', call)
                            self.assertIn(f'/download/engine-{binary}/tailscaled-arm64' if archive=='raw' else '/download/v1.2.3-android/', call)
                            self.assertNotIn(' -k', call)

    def migrate(self, root, previous, daemon, cli):
        from test_install_recovery import INIT, RECOVER, SWAP
        dest = root / (previous + str(cli))
        dest.mkdir()
        shutil.copytree(root/'work', dest/'work')
        (dest/'tmp').mkdir()
        (dest/'tmp/tailscaled.state').write_bytes(b'synthetic-profile')
        (dest/'bin').mkdir()
        (dest/'bin/tailscaled').write_text('prior-' + previous)
        (dest/'settings.sh').write_text('touch unexpected\nTS_UPDATE_AUTO=false\nexport TS_UPDATE_INTERVAL_HOURS="72"\n')
        preserved = ['taildrop.dir','unknown','stopped','files','dns.json','history']
        if cli:
            preserved.append('.skip-tailbridge')
        for name in preserved:
            (dest/name).write_text('retain')
        start = SOURCE.index('# Classify state')
        script = INIT + RECOVER + SOURCE[start:SOURCE.index('# Keep enrollment')] + SWAP
        subprocess.run(['sh','-c',script],cwd=dest,timeout=6,check=True)
        self.assertEqual(daemon,(dest/'bin/tailscaled').read_bytes())
        self.assertFalse((dest/'unexpected').exists())
        self.assertEqual(dict(mode='manual',hours=72),json.loads((dest/'update-policy.json').read_text()))
        self.assertEqual(b'synthetic-profile',(dest/'tailscaled.state').read_bytes())
        self.assertEqual(not cli,(dest/'app/replacement-pending').exists())
        for name in preserved:
            self.assertEqual('retain',(dest/name).read_text())

    def test_fresh_no_old_runtime_or_companion(self):
        from test_install_recovery import INIT, RECOVER, SWAP
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stage = root/'work'
            (stage/'bin').mkdir(parents=True)
            (stage/'scripts').mkdir()
            (stage/'settings.sh').touch()
            (stage/'TailBridge.apk').write_bytes(b'inert')
            script = SOURCE[SOURCE.index('# Classify state'):SOURCE.index('# Keep enrollment')]
            subprocess.run(['sh','-c',INIT + RECOVER + script + 'test "$layout" = fresh\n' + SWAP],
                           cwd=root,check=True,timeout=5)
            self.assertTrue((root/'app/replacement-pending').exists())
            self.assertFalse((root/'tailscaled.state').exists())
            self.assertFalse((root/'update-policy.json').exists())

    def test_ambiguous_enrollment(self):
        from test_install_recovery import INIT
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/'tmp').mkdir()
            for f in ['tailscaled.state','tmp/tailscaled.state']:
                (root/f).write_text(f)
            script = SOURCE[SOURCE.index('# Classify state'):SOURCE.index('# Keep enrollment')]
            self.assertEqual(55,subprocess.run(['sh','-c',INIT+script],cwd=tmp).returncode)
            for f in ['tailscaled.state','tmp/tailscaled.state']:
                self.assertEqual(f,(root/f).read_text())
