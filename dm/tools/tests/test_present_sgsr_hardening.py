# PEANUTS: verify present SGSR 1 FP16/NaN guards, crop UV clamping, SPIR-V validity, and DM_VK_PRESENT_SGSR_SHARP wiring.
"""Present-path SGSR 1 FP16/NaN guards, crop clamping, and sharpness tuning checks."""
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[3]
VKA = REPO / 'dm/gfx/vk_android'
JAVA = REPO / 'android/app/src/main/java/dev/nxnative/android'
SPIRV_VAL = shutil.which('spirv-val')


def spv_words(header_path, symbol):
    text = header_path.read_text(encoding='utf-8')
    m = re.search(rf'static\s+const\s+uint32_t\s+{re.escape(symbol)}\s*\[\]\s*=\s*\{{([^}}]+)\}};', text)
    assert m, f'{symbol} not found in {header_path}'
    return [int(w, 16) for w in re.findall(r'0x[0-9a-fA-F]+', m.group(1))]


class PresentSgsrHardening(unittest.TestCase):
    def test_sgsr_precision_nan_guards_and_crop_clamp(self):
        src = (VKA / 'sgsr/sgsr_present.frag').read_text(encoding='utf-8')
        self.assertNotIn('precision mediump float', src)
        self.assertIn('max(sum, 1.0 / 1048576.0)', src)
        self.assertIn('min(sumMean*sumMean, 65504.0)', src)
        self.assertIn('abs(aWY.x) > 1e-6', src)
        self.assertIn('pc.clamp_uv', src)
        self.assertIn('pc.gclamp_uv', src)
        self.assertIn('pc.params.x', src)

    def test_spirv_valid(self):
        words = spv_words(VKA / 'vka_present_sgsr.h', 'vka_sgsr_present_frag')
        self.assertGreater(len(words), 10)
        self.assertEqual(words[0], 0x07230203)
        if SPIRV_VAL:
            with tempfile.NamedTemporaryFile(suffix='.spv') as f:
                f.write(struct.pack(f'<{len(words)}I', *words))
                f.flush()
                r = subprocess.run([SPIRV_VAL, '--target-env', 'vulkan1.1', f.name], capture_output=True, text=True)
                self.assertEqual(r.returncode, 0, f'{r.stdout}{r.stderr}')

    def test_sharpness_wiring(self):
        pres = (VKA / 'vka_present.c').read_text(encoding='utf-8')
        self.assertIn('DM_VK_PRESENT_SGSR_SHARP', pres)
        self.assertIn('28 * sizeof(uint32_t)', pres)
        ctl = (VKA / 'vka_ctl.c').read_text(encoding='utf-8')
        self.assertIn('"DM_VK_PRESENT_SGSR_SHARP"', ctl)
        gu = (JAVA / 'GameUpscaler.java').read_text(encoding='utf-8')
        self.assertIn('DM_VK_PRESENT_SGSR_SHARP=', gu)
        self.assertIn('hasSharp(', gu)


if __name__ == '__main__':
    unittest.main()
