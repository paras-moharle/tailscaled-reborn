"""Exercise the actual status shell branch without invoking su or an Android module."""
from pathlib import Path
import subprocess
import unittest


class RootStatus(unittest.TestCase):
    def test_status_exit_mapping(self):
        source = (Path(__file__).resolve().parents[1] /
                  "next/src/main/kotlin/com/paras/tailbridge/RootBackend.kt").read_text()
        query = source.split('Query.STATUS -> "', 1)[1].split('"', 1)[0]
        command = source.split('"{ $operation;', 1)[1].split('"', 1)[0]
        shell = '{ ' + query + ';' + command
        shell = shell.replace('$CLI', '/bin/sh').replace('$legacy', 'legacy')
        stubs = (
            'timeout() { return "$probe"; }\n'
            'legacy() { echo fallback; return "$old"; }\n'
            'grep() { return "$wanted"; }\n'
        )
        for probe, old, wanted, code in [
            (0, 1, 1, 0), (2, 0, 1, 0), (2, 124, 1, 124), (124, 0, 0, 124),
            (1, 0, 0, 45), (1, 0, 1, 42), (2, 1, 1, 42),
        ]:
            with self.subTest(probe=probe, old=old, wanted=wanted):
                result = subprocess.run(['/bin/sh', '-c', stubs + shell], text=True,
                                        env=dict(probe=str(probe), old=str(old), wanted=str(wanted)),
                                        capture_output=True, timeout=2)
                self.assertEqual(result.returncode, code, result.stderr)
                self.assertEqual(result.stdout.strip() == 'fallback', probe == 2)
