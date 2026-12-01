# PEANUTS: verify live Upscaler controls in Quick menu for upscaled games.
"""Quick menu Upscaler visibility wiring for present-path upscaling."""
from pathlib import Path
import unittest

REPO = Path(__file__).resolve().parents[3]
VKA = REPO / 'dm/gfx/vk_android'
JAVA = REPO / 'android/app/src/main/java/dev/nxnative/android'
CPP = REPO / 'android/app/src/main/cpp'


class QuickMenuUpscaler(unittest.TestCase):
    def test_wiring(self):
        pres = (VKA / 'vka_present.c').read_text(encoding='utf-8')
        self.assertIn('nxhost_present_upscale', pres)
        self.assertIn('dw > cw || dh > ch', pres)
        nx = (CPP / 'nxlaunch.c').read_text(encoding='utf-8')
        self.assertIn('Java_dev_nxnative_android_Native_presentUpscale', nx)
        nat = (JAVA / 'Native.java').read_text(encoding='utf-8')
        self.assertIn('static native int presentUpscale();', nat)
        gu = (JAVA / 'GameUpscaler.java').read_text(encoding='utf-8')
        self.assertIn('ndsrShown', gu)
        self.assertIn('Native.presentUpscale() > 0', gu)
        sp = (JAVA / 'SidePanel.java').read_text(encoding='utf-8')
        self.assertIn('upscalerShown', sp)
        self.assertIn('upscalerFixed', sp)
        self.assertIn('lastPresentUpscale', sp)


if __name__ == '__main__':
    unittest.main()
