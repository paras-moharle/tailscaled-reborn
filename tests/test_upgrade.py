"""Exercise the real installer and boot fragments with no device or live service."""
import fcntl
import hashlib
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = (ROOT/'customize.sh').read_text()
BOOT = (ROOT/'service.sh').read_text()
CHECK = SOURCE[SOURCE.index('verified() {'):SOURCE.index('[ "$ARCH" = arm64 ]')]


class Upgrade(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        for d in ('bin', 'module', 'work', 'app'):
            (self.root/d).mkdir()
        for name in ('tailscaled','jq','reborn-controller'):
            (self.root/'bin'/name).write_text('seed')
        self.digest = hashlib.sha256(b'seed').hexdigest()
        (self.root/'bin/controller.sha256').write_text(self.digest+'\n')
        shutil.copytree(self.root/'bin', self.root/'work/bin')
        (self.root/'bin/install-boot').write_text('old-boot')
        for name in ('scripts','settings.sh'):
            src = ROOT/'tailscale'/name
            for dest in (self.root,self.root/'work'):
                (shutil.copytree if src.is_dir() else shutil.copy)(src,dest/name)
        (self.root/'tailscaled.state').write_text('enrollment')
        self.init = """
TS_DIR=$PWD
TS_SCRIPTS_DIR=$PWD/scripts
MODPATH=$PWD/module
work=$PWD/work
channel=local
ui_print() { echo "$*"; }
abort() { echo "$*"; exit 55; }
"""

    def shell(self, script):
        return subprocess.run(['sh','-ec',self.init+script], cwd=self.root,
                              capture_output=True, text=True, timeout=6)

    def test_live_seed_without_journal(self):
        with (self.root/'supervisor.lock').open('w') as supervisor:
            fcntl.flock(supervisor, fcntl.LOCK_EX)
            self.assertEqual(0,self.shell(CHECK+'refresh_eligible').returncode)
            (self.root/'work/scripts/start.sh').write_text('echo new')
            self.assertEqual(0,self.shell(CHECK+'refresh_eligible').returncode)
            (self.root/'work/bin/reborn-controller').write_text('other')
            self.assertNotEqual(0,self.shell(CHECK+'refresh_eligible').returncode)
            (self.root/'bin/install-boot').unlink()
            self.assertNotEqual(0,self.shell(CHECK+'refresh_eligible').returncode)

    def prepare(self):
        (self.root/'work/scripts/start.sh').write_text('echo new\n')
        r = self.shell(CHECK+'refresh_eligible && stage_scripts')
        self.assertEqual(0,r.returncode,r.stderr)
        (self.root/'module/runtime.boot').write_text('different-boot\n')
        return BOOT[BOOT.index('activate_scripts()'):BOOT.index('promoted_dir=')]+'activate_scripts "$MODPATH" "$TS_DIR"'

    def test_activation(self):
        activate = self.prepare()
        old = (self.root/'scripts/start.sh').read_bytes()
        self.assertNotEqual(b'echo new\n',old)
        for name in ('update','lifecycle','supervisor','receiver','transfer','receive-sweep'):
            with (self.root/(name+'.lock')).open('w') as lock:
                fcntl.flock(lock,fcntl.LOCK_EX)
                self.assertNotEqual(0,self.shell(activate).returncode,name)
                self.assertEqual(old,(self.root/'scripts/start.sh').read_bytes())
        for _ in range(2):
            r=self.shell(activate)
            self.assertEqual(0,r.returncode,r.stderr)
            self.assertEqual('echo new\n',(self.root/'scripts/start.sh').read_text())
        self.assertEqual('enrollment',(self.root/'tailscaled.state').read_text())
        self.assertEqual(1,len(list((self.root/'backups').iterdir())))

    def test_recovery(self):
        activate=self.prepare()
        prior=(self.root/'scripts/start.sh').read_bytes()
        tx=self.root/'.service-swap'
        tx.mkdir()
        (self.root/'scripts').rename(tx/'scripts')
        shutil.copytree(self.root/'work/scripts',self.root/'scripts')
        (self.root/'module/runtime.next/scripts/start.sh').write_text('echo bad')
        self.assertNotEqual(0,self.shell(activate).returncode)
        self.assertEqual(prior,(self.root/'scripts/start.sh').read_bytes())
        self.assertFalse(tx.exists())
        (self.root/'module/runtime.next/scripts/start.sh').write_text('echo new\n')
        self.assertEqual(0,self.shell(activate).returncode)

    def test_cancel_before_promotion(self):
        activate=self.prepare()
        shutil.copyfile('/proc/sys/kernel/random/boot_id',self.root/'module/runtime.boot')
        self.assertNotEqual(0,self.shell(activate).returncode)
        self.assertEqual((ROOT/'tailscale/scripts/start.sh').read_bytes(),(self.root/'scripts/start.sh').read_bytes())

    def test_package_results(self):
        fragment=SOURCE.split('APP_APK="$TS_DIR/app/TailBridge.apk"',1)[1].split('ui_print ""',1)[0]
        fragment=fragment.replace('/data/app/','installed/')
        (self.root/'installed').mkdir()
        app=self.root/'app'
        (app/'TailBridge.apk').write_text('new')
        for pkg in ('com.tailbridge.dev','com.tailbridge'):
            for response,rc,installed,message in [
                ('INSTALL_FAILED_UPDATE_INCOMPATIBLE',1,'old','signing conflict'),
                ('INSTALL_FAILED_VERSION_DOWNGRADE',1,'old','newer'),
                ('INSTALL_FAILED_INSUFFICIENT_STORAGE',1,'old','more space'),
                ('Failure',1,'old','unverified'),
                ('Success',0,'old','could not be verified'),
                ('Success',0,'new','TailBridge installed.'),
            ]:
                (app/'replacement-pending').touch()
                (app/'replacement-accepted').unlink(missing_ok=True)
                (self.root/'installed/base.apk').write_text(installed)
                r=self.shell(f"""
APP_PACKAGE={pkg}
APP_APK=$TS_DIR/app/TailBridge.apk
set_perm() {{ :; }}
timeout() {{ echo 'package:installed/base.apk'; }}
pm() {{ echo "$*" > request; echo {response}; return {rc}; }}
"""+fragment.replace('installed/*/base.apk','installed/base.apk'))
                self.assertIn(message,r.stdout,r.stderr)
                self.assertEqual(installed=='new',(app/'replacement-accepted').exists())
                self.assertEqual('install -r --pkg '+pkg+' -S 3',(self.root/'request').read_text().strip())

    def test_full_installer(self):
        """Run fresh and active installs in one synthetic manager filesystem."""
        import zipfile
        archive=self.root/'module.zip'
        binary=b'\x7fELF\x02\x01'+bytes(12)+b'\xb7\x00'
        pin=hashlib.sha256(binary).hexdigest()
        def package(app,script):
            with zipfile.ZipFile(archive,'w') as z:
                for item in ['module.prop','service.sh','uninstall.sh','customize.sh','tailscale/settings.sh']:
                    z.write(ROOT/item,item)
                for item in (ROOT/'tailscale/scripts').iterdir():
                    z.writestr('tailscale/scripts/'+item.name,script if item.name=='start.sh' else item.read_bytes())
                z.writestr('tailscale/channel','local\n')
                z.writestr('tailscale/variant','full\n')
                z.writestr('tailscale/offline.sha256',(pin+'\n')*2)
                z.writestr('tailscale/bin/jq-arm64',binary)
                z.writestr('tailscale/bin/tailscaled-arm64',binary)
                z.writestr('app/TailBridge.apk',app)
        installer=SOURCE.replace('/data/adb',str(self.root/'adb')).replace('/data/app/',str(self.root/'installed')+'/').replace('/system/bin/ps','fake_ps')
        live=self.root/'adb/tailscale'
        installed=self.root/'installed/app/base.apk'
        installed.parent.mkdir(parents=True)
        def install(key):
            prefix="""
ARCH=arm64
BOOTMODE=true
KSU=false
ZIPFILE=$PWD/module.zip
MODPATH=$(mktemp -d "$PWD/proposed.XXXXXXXX")
fake_ps() { echo '  1 init init'; }
set_perm() { chmod "$4" "$1"; }
set_perm_recursive() { :; }
pm() { cat > installed/app/base.apk; echo Success; }
timeout() {
    case "$2" in
        getevent) echo "event: EV_KEY KEY_VOLUME$choice DOWN" ;;
        pm) [ "$5" = 0 ] && [ "$6" = com.tailbridge ] && echo "package:$PWD/installed/app/base.apk" ;;
    esac
}
"""
            r=self.shell('choice='+key+'\n'+prefix+installer)
            self.assertEqual(0,r.returncode,r.stdout+r.stderr)
            return r.stdout
        package('first','echo original')
        self.assertIn('Exact APK verified',install('UP'))
        self.assertEqual('first',installed.read_text())
        (live/'tailscaled.state').write_text('saved enrollment')
        with (live/'supervisor.lock').open('w') as lock, (live/'receiver.lock').open('w') as receiver:
            for f in (lock,receiver):
                fcntl.flock(f,fcntl.LOCK_EX)
            self.assertIn('Same controller',install('DOWN'))
            package('second','echo replacement')
            self.assertIn('CLI-only',install(''))
            self.assertEqual('first',installed.read_text())
            self.assertIn('Exact APK verified',install('UP'))
            self.assertEqual('second',installed.read_text())
            self.assertEqual('echo original',(live/'scripts/start.sh').read_text())
            self.assertEqual('saved enrollment',(live/'tailscaled.state').read_text())
