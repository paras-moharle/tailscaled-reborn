"""Post-run rehearsal. Change only an isolated archived copy's certificate pin."""
import sys, tempfile, json, zipfile, subprocess as sp, hashlib, re, os, shutil
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[2]))
from builder.release import validate, PIN
out=Path(sys.argv[1])
if not __debug__ or out.parent.resolve() != Path('next/build/verification').resolve():
    raise RuntimeError('run from project root against a local verification directory')
report=json.loads((out/'report.json').read_bytes())
assert report['mode']=='full' and not report['dirty'] and all(x['status']=='passed' for x in report['results'].values())
with tempfile.TemporaryDirectory(dir=out) as scratch:
    base=Path(scratch)
    os.environ['TMPDIR']=scratch
    stage=base/'fixture'
    stage.mkdir()
    sp.run(['tar','-x','-C',stage],input=sp.check_output(['git','archive','HEAD','builder','module.prop','next/helper/update/channel.go','customize.sh','service.sh','uninstall.sh','LICENSE','THIRD-PARTY-NOTICES.md','META-INF','tailscale']),check=True)
    seed=base/'current'
    seed.mkdir()
    for name in ('identity.json','integrations.json','dependencies.txt','jq-arm64','tailscaled-arm64'):
        shutil.copyfile(out/'current'/name,seed/name)
    validate(PIN,seed)
    for file in ('integrations.json','tailscaled-arm64','dependencies.txt'):
        with (seed/file).open('ab') as f: f.write(b'change')
        try: validate(PIN,seed)
        except ValueError: pass
        else: raise AssertionError(file)
        shutil.copyfile(out/'current'/file,seed/file)
    for f in ['report.json','TailBridge-qualification-unsigned.apk']:
        shutil.copyfile(out/f,base/f)
    key=base/'fixture.jks'
    apk=base/'fixture.apk'
    sp.run(['keytool','-genkeypair','-keystore',key,'-storepass','fixture-only','-alias','fixture','-dname','CN=Synthetic Only','-keyalg','RSA','-validity','2'],check=True)
    sp.run(['apksigner','sign','--ks',key,'--ks-pass','pass:fixture-only','--out',apk,base/'TailBridge-qualification-unsigned.apk'],check=True)
    os.environ.update(REBORN_SEED_DIR=str(seed),REBORN_SIGNED_APK=str(apk))
    def build():
        return sp.run(['bash',stage/'builder/build-module.sh','--qualification'],cwd=stage,stdout=sp.PIPE,stderr=sp.STDOUT,text=True)
    attempt=build()
    assert attempt.returncode and 'approved v2 signer required' in attempt.stdout,attempt.stdout[-500:]
    cert=re.search(r'certificate SHA-256 digest: (\w+)',sp.check_output(['apksigner','verify','--print-certs',apk],text=True))[1]
    (stage/'builder/release.json').write_text(json.dumps(dict(PIN,certificate=cert)))
    r=build()
    assert not r.returncode,r.stdout[-700:]
    z,=list((base/'owner').glob('*.zip'))
    with zipfile.ZipFile(z) as archive:
        assert archive.read('app/TailBridge.apk')==apk.read_bytes()
        assert archive.read('tailscale/bin/tailscaled-arm64')==(seed/'tailscaled-arm64').read_bytes()
        assert archive.read('tailscale/variant').strip()==b'full'
        assert archive.read('tailscale/channel').strip()==b'local'
        assert 'tailscale/bootstrap.json' not in archive.namelist()
        assert 'tailscale/fetch.zip' in archive.namelist()
        assert b'APP_PACKAGE=com.tailbridge\n' in archive.read('customize.sh')
        assert b'com.tailbridge.dev' not in archive.read('tailscale/scripts/tailscaled.receive')
    print('PASS synthetic isolated owner path, mismatched signer rejection, inventory drift and full offline contents')
