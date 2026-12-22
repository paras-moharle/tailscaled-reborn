import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from builder import discover, integrations


class Pipeline(unittest.TestCase):
    def test_reproduce_seed(self):
        r = dict(tag_name="v1.106.7", draft=False, prerelease=False)
        prior = dict(version="1.106.7", patchRevision=8)
        self.assertEqual(discover.select(r, prior, r["tag_name"], "8", False, True), r["tag_name"])
        for tag, patch, rebuild in [("", "8", False), ("v1.106.7", "9", False),
                                   ("v1.106.7", "8", True), ("v1.106.8", "8", False)]:
            with self.assertRaises(ValueError):
                discover.select(dict(r, tag_name=tag or r["tag_name"]), prior, tag, patch, rebuild, True)

    def test_dispatch_boundaries(self):
        workflows = Path("../.github/workflows")
        worker = (workflows/"engine-dispatch.yml").read_text()
        self.assertIn("github.actor == vars.REBORN_SCHEDULER_ACTOR", worker)
        self.assertIn("vars.REBORN_RECORD_BUILDS == 'enabled'", worker)
        self.assertNotIn("reproduce_seed", worker)
        self.assertIn("rebuild: false", worker)
        build = (workflows/"engine-build.yml").read_text()
        for gate in ['cmp "dist/$archive"', 'builder/release.py "$verify"', "builder/fixtures/check-state.sh"]:
            self.assertLess(build.index(gate), build.index("actions/upload-artifact@"))
        self.assertEqual({p.name for p in workflows.glob("*.y*ml")},
                         {"engine-"+x+".yml" for x in ("build","dispatch","watch","receipt","asset","expiry")} | {"promote-engine.yml"})
        for path in workflows.glob("*.yml"):
            source = path.read_text()
            if path.name in ("engine-asset.yml", "promote-engine.yml"):
                self.assertIn("vars.REBORN_PROMOTION == 'enabled'", source)
                self.assertIn("github.actor == 'paras-moharle'", source)
                self.assertIn("github.triggering_actor == github.actor", source)
                self.assertIn("github.ref == 'refs/heads/main'", source)
                self.assertIn("environment: " + ("engine-canary" if path.name == "engine-asset.yml" else "engine-stable"), source)
                self.assertNotIn("secrets.", source)
                self.assertNotIn("workflow_call:", source)
                self.assertNotIn("schedule:", source)
                continue
            if path.name == "engine-expiry.yml":
                self.assertIn("contents: read", source)
                self.assertNotIn("write", source)
                self.assertNotIn("secrets.", source)
                continue
            for forbidden in ("secrets.", "environment:", "actions: write", "git push", "gh release"):
                self.assertNotIn(forbidden, source)
            if path.name != "engine-receipt.yml":
                self.assertNotIn("contents: write", source)
            else:
                self.assertNotIn("uses:", source)
                self.assertIn('tag="qualified/$name"', source)
            if path.name != "engine-build.yml":
                self.assertIn("github.ref == 'refs/heads/main'", source)
                self.assertIn("triggering_actor", source)

    def test_drift(self):
        self.assertEqual(integrations.validate({"a":"1"},{"a":"2"},["a"]),{"a":"2"})
        for after in ({"a":"1"}, {}, {"a":"2","b":"3"}):
            with self.assertRaises(ValueError):
                integrations.validate({"a":"1"},after,["a"])

    def test_retained_promotion_precedes_artifact_lookup(self):
        release = dict(tag_name="v1.106.0",draft=False,prerelease=False)
        env = dict(DISTRIBUTION="enabled",GITHUB_REPOSITORY="owner/project",
                   REQUESTED="",PATCH="1",REBUILD="false")
        with patch.dict(discover.os.environ,env), patch.object(discover,"api") as api, \
             patch.object(discover.Path,"read_text",return_value='{"engine":{"Version":"1.104.7","Patch":1,"Source":"fixture"}}'):
            api.side_effect=[release,{"type":"file"}]
            discover.discover()
            self.assertEqual(api.call_count,2)

    def test_engine_build_is_unprivileged(self):
        y=Path("../.github/workflows/engine-build.yml").read_text()
        self.assertIn("python3 -B -m builder.qualify",y)
        self.assertIn("persist-credentials: false",y)
        self.assertNotIn("id-token: write",y)
        self.assertNotIn("environment:",y)

    def test_build_receipt_survives_expiry(self):
        release = dict(tag_name="v1.106.0",draft=False,prerelease=False)
        with patch.dict(discover.os.environ,dict(RECORD_BUILDS="enabled",GITHUB_REPOSITORY="a/b",
                REQUESTED="",PATCH="1",REBUILD="false")), patch.object(discover,"api") as api, \
                patch.object(discover.Path,"read_text",return_value='{"engine":{"Version":"1.104.7","Patch":1,"Source":"fixture"}}'):
            name = "qualified/engine-v1.106.0-r12"
            ref = dict(ref="refs/tags/"+name, object=dict(type="tag",sha="a"*40))
            record = dict(tag=name, object=dict(type="commit",sha="b"*40),
                          message="Host qualification run 1 artifact sha256:"+"c"*64)
            api.side_effect=[release,[ref],record]
            discover.discover()
            self.assertEqual(api.call_count,3)
            for bad in (dict(record,tag=name+"0"), dict(record,message="unqualified")):
                api.side_effect=[release,[ref],bad]
                with self.assertRaises(ValueError):
                    discover.discover()
