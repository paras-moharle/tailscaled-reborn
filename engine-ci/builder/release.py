"""Fail closed on v2 identity drift. No signing keys or remote sources."""
import hashlib
import json
from pathlib import Path
import sys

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

if __name__ == '__main__':
    if len(sys.argv) != 2:
        raise SystemExit("expected engine evidence directory")
    validate(PIN, Path(sys.argv[1]))
