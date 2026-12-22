"""Interrupt the real installer swap after each rename, without invoking Android."""
from pathlib import Path
import subprocess
import tempfile
import unittest

SOURCE = (Path(__file__).resolve().parents[1] / 'customize.sh').read_text()
RECOVER = SOURCE[SOURCE.index('# Historical boot registrations'):SOURCE.index('if [ -f "$TS_DIR/generations')]
SWAP = SOURCE[SOURCE.index('# Keep enrollment'):SOURCE.index('rm -rf "$work"', SOURCE.index('# Keep enrollment'))]
INIT = """
set -eu
TS_DIR=$PWD
SERVICE_DIR=$PWD/general
KSU_SERVICE_DIR=$PWD/ksu
work=$PWD/work
abort() { exit 55; }
ui_print() { :; }
"""


class InstallRecovery(unittest.TestCase):
    def test_interrupted_moves(self):
        for existing in (True, False):
            for cut in range(1, 10 if existing else 6):
                with self.subTest(existing=existing, cut=cut), tempfile.TemporaryDirectory() as d:
                    root = Path(d)
                    for part in ('bin', 'scripts', 'settings.sh', 'app'):
                        if existing:
                            (root / part).write_bytes(b'original')
                        if part != 'app':
                            (root / 'work').mkdir(exist_ok=True)
                            (root / 'work' / part).write_bytes(b'candidate')
                    (root / 'work' / 'TailBridge.apk').write_bytes(b'inert')
                    (root / 'tailscaled.state').write_bytes(b'enrolled')
                    hook = """
n=0
mv() {
    command mv "$@" || return 1
    n=$((n+1))
    if [ "$n" = CUT_POINT ]; then exit 77; fi
    return 0
}
""".replace("CUT_POINT", str(cut))
                    result = subprocess.run(['sh', '-c', INIT + RECOVER + hook + SWAP], cwd=d, timeout=5)
                    self.assertEqual(77, result.returncode)
                    subprocess.run(['sh', '-c', INIT + RECOVER + 'restore_install'], cwd=d, check=True, timeout=5)
                    self.assertFalse((root / '.install-pending').exists())
                    self.assertEqual(b'enrolled', (root / 'tailscaled.state').read_bytes())
                    for part in ('bin', 'scripts', 'settings.sh', 'app'):
                        if existing:
                            self.assertEqual(b'original', (root / part).read_bytes())
                        else:
                            self.assertFalse((root / part).exists())

    def test_reinstall(self):
        import hashlib
        import json
        import shutil
        verify = SOURCE[SOURCE.index('verified() {'):SOURCE.index('arm64_elf() {')]
        select = SOURCE[SOURCE.index('if [ -f "$TS_DIR/generations'):SOURCE.index('legacy_boot "$SERVICE_DIR" general-boot inspect')]
        for fault in ['none', 'corrupt', 'linked', 'pending', 'mismatch', 'invalid', 'different']:
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                store = root/'generations'
                store.mkdir()
                active = hashlib.sha256(b'committed').hexdigest()
                (store/'state.json').write_text(json.dumps({
                    'Active': '../outside' if fault == 'invalid' else active,
                    'Pending': active if fault == 'pending' else ''
                }))
                (root/'outside').write_bytes(b'committed')
                if fault == 'linked':
                    (store/active).symlink_to(root/'outside')
                else:
                    (store/active).write_bytes(b'corrupt' if fault == 'corrupt' else b'committed')
                if fault == 'mismatch':
                    (root/'bin').mkdir()
                    (root/'bin/tailscaled').write_bytes(b'other')
                stage = root/'work/bin'
                stage.mkdir(parents=True)
                (stage/'jq').symlink_to(shutil.which('jq'))
                seed = b'seed' if fault=='different' else b'committed'
                (stage/'tailscaled').write_bytes(seed)
                result = subprocess.run(['sh', '-c', INIT + verify + select], cwd=d, timeout=5)
                self.assertEqual(fault == 'none', result.returncode == 0)
                self.assertEqual(seed, (stage/'tailscaled').read_bytes())
                self.assertEqual(b'committed', (root/'outside').read_bytes())

    def test_boot_registration_recovery(self):
        for rev in ("e85c866", "8e1d6bb", "dace17d"):
            with self.subTest(rev=rev), tempfile.TemporaryDirectory() as d:
                original = subprocess.check_output(["git", "show", rev+":service.sh"],
                                                    cwd=Path(__file__).resolve().parents[1])
                root = Path(d)
                for folder in ["general", "ksu"]:
                    (root/folder).mkdir()
                    (root/folder/"tailscaled_service.sh").write_bytes(original)
                subprocess.run(["sh", "-c", INIT + RECOVER + """
backup=$PWD/backups/install.12345678
mkdir -p "$backup"
echo install.12345678 > "$pending"
legacy_boot "$SERVICE_DIR" general-boot inspect
legacy_boot "$SERVICE_DIR" general-boot retire
legacy_boot "$KSU_SERVICE_DIR" ksu-boot retire
[ ! -e general/tailscaled_service.sh ] && [ ! -e ksu/tailscaled_service.sh ]
restore_install
restore_install
"""], cwd=d, check=True, timeout=5)
                for folder in ["general", "ksu"]:
                    self.assertEqual((root/folder/"tailscaled_service.sh").read_bytes(), original)

    def test_unknown_boot_registration_untouched(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root/"general").mkdir()
            script = root/"general/tailscaled_service.sh"
            script.write_bytes(b"custom")
            for mode, allowed in [(0o700, False), (0o600, True)]:
                script.chmod(mode)
                result = subprocess.run(["sh", "-c", INIT + RECOVER +
                    'legacy_boot "$SERVICE_DIR" general-boot inspect'], cwd=d, timeout=5)
                self.assertEqual(result.returncode == 0, allowed)
                self.assertEqual(script.read_bytes(), b"custom")
