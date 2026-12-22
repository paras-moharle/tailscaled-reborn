from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

MAIN = Path(__file__).resolve().parents[1] / "next/src/main"
A = "{http://schemas.android.com/apk/res/android}"


class ShareWindow(unittest.TestCase):
    def test_all_file_shares_have_one_nonfloating_target(self):
        activities = ET.parse(MAIN / "AndroidManifest.xml").findall("application/activity")
        for suffix in ("SEND", "SEND_MULTIPLE"):
            targets = [a for a in activities for f in a.findall("intent-filter")
                       if "android.intent.action." + suffix in [x.get(A+"name") for x in f.findall("action")]
                       and "*/*" in [x.get(A+"mimeType") for x in f.findall("data")]]
            self.assertEqual([".ShareActivity"], [a.get(A+"name") for a in targets])
            target = targets[0]
            for key, value in dict(resizeableActivity="false", taskAffinity="", exported="true",
                                   excludeFromRecents="true", theme="@style/ShareWindow").items():
                self.assertEqual(value, target.get(A + key))
        style = ET.parse(MAIN / "res/values/share.xml").find("style[@name='ShareWindow']")
        values = {i.get("name"): i.text for i in style}
        self.assertEqual("false", values["android:windowIsFloating"])
        self.assertEqual("false", values["android:windowIsTranslucent"])

    def test_no_launcher_or_second_window_in_primary_share_flow(self):
        package = MAIN / "kotlin/com/paras/tailbridge"
        host = (package / "ShareActivity.kt").read_text()
        surface = (package / "ShareSurface.kt").read_text()
        for operation in ("NextActivity", "MainActivity", "startActivity(", "finishAffinity(",
                          "finishAndRemoveTask(", "ModalBottomSheet(", "SYSTEM_ALERT_WINDOW"):
            self.assertNotIn(operation, host + surface)
        self.assertIn("ShareSurface(windowed", host)
        self.assertIn("BackHandler", surface)
        self.assertIn("job.accepted.value", host)

    def test_explicit_incoming_receiver(self):
        receivers = ET.parse(MAIN / "AndroidManifest.xml").findall("application/receiver")
        target, = [r for r in receivers if r.get(A+"name") == ".ReceiveNotifier"]
        self.assertEqual("true", target.get(A+"exported"))
        self.assertEqual("android.permission.DUMP", target.get(A+"permission"))
        script = (MAIN.parents[2] / "tailscale/scripts/tailscaled.receive").read_text()
        self.assertIn("com.tailbridge/com.paras.tailbridge.ReceiveNotifier", script)


class StartingSurface(unittest.TestCase):
    def test_launch_and_share_use_graphite_before_compose(self):
        app = ET.parse(MAIN / "AndroidManifest.xml").find("application")
        self.assertEqual(app.get(A + "theme"), "@style/TailBridgeLaunch")
        base = ET.parse(MAIN / "res/values/share.xml")
        self.assertEqual(base.find("color[@name='starting_surface']").text, "#090B10")
        self.assertEqual(base.find("style[@name='ShareWindow']").get("parent"), "TailBridgeLaunch")
        self.assertEqual(base.find("style[@name='TailBridgeLaunch']").get("parent"), "LaunchBase")
        for style, key in [(base.find("style[@name='LaunchBase']"), "windowBackground"),
                           (ET.parse(MAIN / "res/values-v31/launch.xml").find("style"), "windowSplashScreenBackground")]:
            self.assertEqual(style.find(f"item[@name='android:{key}']").text, "@color/starting_surface")
