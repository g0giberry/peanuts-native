"""Quick menu Upscaler visibility wiring for present-path upscaling."""
from pathlib import Path
import unittest

REPO = Path(__file__).resolve().parents[2]
VKA = REPO / 'engine/gfx/vk_android'
JAVA = REPO / 'app/src/main/java/dev/peanuts/app'
CPP = REPO / 'app/src/main/cpp'


class QuickMenuUpscaler(unittest.TestCase):
    def test_wiring(self):
        pres = (VKA / 'vka_present.c').read_text(encoding='utf-8')
        self.assertIn('atomic_load_explicit(&g_present_upscale, memory_order_relaxed)', pres)
        self.assertIn('atomic_store_explicit(&g_present_upscale, (dw > cw || dh > ch) ? 1 : 0, memory_order_relaxed);', pres)
        nx = (CPP / 'nxlaunch.c').read_text(encoding='utf-8')
        self.assertIn('Java_dev_peanuts_app_Native_presentUpscale', nx)
        self.assertIn('nxhost_present_upscale ? nxhost_present_upscale() : -1', nx)
        nat = (JAVA / 'Native.java').read_text(encoding='utf-8')
        self.assertIn('static native int presentUpscale();', nat)
        gu = (JAVA / 'GameUpscaler.java').read_text(encoding='utf-8')
        self.assertIn('static boolean ndsrShown(', gu)
        self.assertNotIn('static boolean shown(', gu)
        sp = (JAVA / 'SidePanel.java').read_text(encoding='utf-8')
        self.assertIn('upscalerFixed', sp)
        self.assertIn('lastPresentUpscale', sp)
        self.assertIn('upscalerShown = fixedOn || (!upscalerFixed && lastPresentUpscale > 0);', sp)
        self.assertIn('if ((pu > 0) != upscalerShown)', sp)


if __name__ == '__main__':
    unittest.main()
