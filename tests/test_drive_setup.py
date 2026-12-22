"""Offline guide integrity checks. Pixel privacy still requires human review."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GUIDE = ROOT / 'docs/guides/taildrive'


class DriveGuideTest(unittest.TestCase):
    def test_navigation(self):
        self.assertIn('docs/guides/taildrive', (ROOT / 'README.md').read_text())
        pages = list(GUIDE.glob('*.md'))
        self.assertGreaterEqual(len(pages), 8)
        for page in pages:
            for link in re.findall(r'\]\(([^)]+)\)', page.read_text()):
                if not link.startswith('https://'):
                    target = (page.parent / link.split('#')[0]).resolve()
                    self.assertIn(GUIDE, target.parents)
                    self.assertTrue(target.is_file(), link)

    def test_only_stripped_illustrations(self):
        assets = GUIDE / 'images'
        self.assertEqual(set(assets.iterdir()) - {assets / "access.webp"}, {assets / f'step{i}.webp' for i in range(1, 5)})
        for i in range(5):
            for path in (assets / (f'step{i}.webp' if i else 'access.webp'),
                         ROOT / 'next/src/main/res/drawable-nodpi' / (f'drive_step_{i}.webp' if i else 'drive_access.webp')):
                data = path.read_bytes()
                self.assertEqual(data[:4], b'RIFF')
                self.assertEqual(data[8:12], b'WEBP')
                pos = 12
                while pos < len(data):
                    self.assertIn(data[pos:pos+4], (b'VP8 ', b'VP8L', b'VP8X', b'ALPH'))
                    size = int.from_bytes(data[pos+4:pos+8], 'little')
                    pos += 8 + size + size % 2
                self.assertEqual(pos, len(data))

    def test_offline_tutorial_contract(self):
        src = ROOT / 'next/src/main/kotlin/com/paras/tailbridge'
        guide = (src / 'DriveSetup.kt').read_text()
        for required in ['HorizontalPager', 'ModalBottomSheet', 'rememberPagerState', 'chapters.indices', 'driveDraft(', 'skipPartiallyExpanded = true']:
            self.assertIn(required, guide)
        for forbidden in ['ModuleStatus', 'verifyDrive(', 'OutlinedTextField', 'LaunchedEffect', 'readAdmin(', 'Runtime.getRuntime']:
            self.assertNotIn(forbidden, guide)
        for entry in ['Taildrive', 'Aurora', 'RemoteBrowser', 'BridgeShell']:
            self.assertIn('driveGuideTitle', (src / (entry+'.kt')).read_text())
        self.assertEqual(guide.count('SetupImage(R.drawable.'), 5)
