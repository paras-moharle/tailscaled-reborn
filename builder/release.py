"""Fail closed on v2 identity drift. No signing keys or remote sources."""
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PIN = json.loads((ROOT/'builder/release.json').read_bytes())


def check(ok, message):
    if not ok:
        raise ValueError(message)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate(pin, seed=None):
    prop = dict(line.split('=', 1) for line in (ROOT/'module.prop').read_text().splitlines() if '=' in line)
    e = pin['engine']
    check((prop['id'], prop['version'], prop['versionCode']) ==
          (pin['module'], pin['version'], pin['code']), 'module identity')
    check(pin['app'] == 'com.tailbridge' and 1000039 < pin['qualification'] <
          pin['stable'] == int(pin['code']), 'application identity')
    check(tuple(map(int, e['Version'].split('.'))) >= (1,106,7) and e['Patch'] >= 8, 'engine floor')
    check(e['Bundle'].startswith('paras-tailscaled/'+pin['code']+':') and
          'const Bundle = "'+e['Bundle']+'"' in (ROOT/'next/helper/update/channel.go').read_text(), 'controller bundle')
    if seed:
        identity = json.loads((seed/'identity.json').read_bytes())
        check(all(identity[k] == v for k,v in e.items()), 'engine provenance')
        for file,field in [('tailscaled-arm64','Digest'),('integrations.json','Integrations'),
                           ('dependencies.txt','Dependencies')]:
            check(sha(seed/file) == e[field], file)


def payload(apk):
    with zipfile.ZipFile(apk) as z:
        check(len(set(z.namelist())) == len(z.namelist()), 'duplicate APK entry')
        return {n:hashlib.sha256(z.read(n)).digest() for n in z.namelist()
                if not re.fullmatch(r'META-INF/(MANIFEST.MF|[^/]+\.(SF|RSA|DSA|EC))', n)}


def verify_apk(apk, private, signed=True):
    def run(*args):
        return subprocess.check_output(args, text=True)
    if signed:
        cert = run('apksigner','verify','--verbose','--print-certs',apk)
        # Build Tools 37 reports the same signer once per verified scheme.
        hashes = re.findall(r'^(?:Signer #1|V[1-4](?:[.]\d+)? Signer:) certificate SHA-256 digest: ([0-9a-f]{64})$',cert,re.M)
        check(re.findall(r'^Number of signers: (\d+)$', cert, re.M)==['1'] and
              set(hashes)=={PIN['certificate']} and len(hashes)==cert.count('certificate SHA-256 digest:'),
              'approved v2 signer required')
    code = PIN['qualification' if private else 'stable']
    version = PIN['version'] + ('-qualification' if private else '')
    check(f"package: name='{PIN['app']}' versionCode='{code}' versionName='{version}'"
          in run('aapt','dump','badging',apk), 'wrong APK identity')
    xml = run('aapt','dump','xmltree',apk,'AndroidManifest.xml')
    check(xml.count('E: activity-alias') == 1 and
          sum('android.intent.category.LAUNCHER' in l for l in xml.splitlines()) == 1, 'launcher')
    for token in ['.NextActivity','.MainActivity','.ReceiveNotifier','.ShareActivity',
                  'android.intent.action.SEND"', 'android.intent.action.SEND_MULTIPLE',
                  'android.permission.POST_NOTIFICATIONS','android.permission.DUMP',
                  *[PIN['app']+x for x in ('.files','.docs','.drive')]]:
        check(token in xml, token)


if __name__ == '__main__':
    validate(PIN, Path(sys.argv[1]) if len(sys.argv)>1 else None)
    if len(sys.argv)>2:
        _,folder,apk,mode = sys.argv
        out = Path(folder).parent
        report = json.loads((out/'report.json').read_bytes())
        check(report['mode']=='full' and not report['dirty'] and
              all(report['results'][k]['status']=='passed' for k in
                  ('ledger','shell','scheduler','app','engine','distribution','package','perf')), 'full evidence required')
        original = out/('TailBridge-qualification-unsigned.apk' if mode=='private' else 'TailBridge-release-unsigned.apk')
        check(sha(original)==report['artifacts'][original.name], 'unsigned APK changed')
        subprocess.run(['git','diff','--exit-code',report['commit'],'--','.',':!docs'],cwd=ROOT,check=True)
        verify_apk(apk, mode=='private')
        check(payload(apk)==payload(original), 'APK differs from qualified Compose payload')
