"""Exercise privileged promotion shell with a local GitHub double and no token."""
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest


class PromotionBoundary(unittest.TestCase):
    def test_permissions(self):
        for name in ("promote-engine", "engine-asset"):
            source = Path(f".github/workflows/{name}.yml").read_text()
            for gate in ("github.repository == 'paras-moharle/tailscaled-reborn'",
                         "github.actor == 'paras-moharle'", "github.triggering_actor == github.actor",
                         "github.ref == 'refs/heads/main'", "vars.REBORN_PROMOTION == 'enabled'"):
                self.assertIn(gate, source)
            self.assertNotIn("secrets.", source)
            self.assertNotIn("force=true", source)

    def test_ref_recheck(self):
        step = textwrap.dedent(Path(".github/workflows/promote-engine.yml").read_text().rsplit("run: |", 1)[1])
        mock = """
gh() {
  case "$2" in
    */ref/heads/engine-staging) echo "$STAGE" ;;
    */ref/heads/main) echo "$MAIN" ;;
    */ref/heads/updates) echo "$CURRENT" ;;
    -X) echo "$*" >> writes ;;
    *) exit 99 ;;
  esac
}
"""
        for base, drift in (("first", ""), ("a"*40, ""), ("first","MAIN"),
                            ("first","STAGE"), ("a"*40,"CURRENT")):
            with tempfile.TemporaryDirectory() as tmp:
                env = dict(PATH=os.environ["PATH"], GITHUB_REPOSITORY="test/local",
                           NEXT="b"*40, BASE=base, GITHUB_SHA="c"*40,
                           STAGE="b"*40, CURRENT=base, MAIN="c"*40)
                if drift:
                    env[drift] = "d"*40
                result = subprocess.run(["bash","-c",mock+step],cwd=tmp,env=env)
                writes = Path(tmp)/"writes"
                self.assertEqual(result.returncode == 0, not drift)
                self.assertEqual(writes.exists(), not drift)
                if not drift:
                    self.assertIn("POST" if base == "first" else "PATCH", writes.read_text())
