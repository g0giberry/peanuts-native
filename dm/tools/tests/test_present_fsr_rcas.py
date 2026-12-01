# PEANUTS(upstream-candidate): verify present-path FSR 1 RCAS finite-reciprocal NaN guard and SPIR-V validity.
"""Present-path FSR 1 RCAS NaN guard and SPIR-V validation checks."""
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[3]
VKA = REPO / 'dm/gfx/vk_android'
SPIRV_VAL = shutil.which('spirv-val')


def spv_words(header_path, symbol):
    text = header_path.read_text(encoding='utf-8')
    m = re.search(rf'static\s+const\s+uint32_t\s+{re.escape(symbol)}\s*\[\]\s*=\s*\{{([^}}]+)\}};', text)
    assert m, f'{symbol} not found in {header_path}'
    return [int(w, 16) for w in re.findall(r'0x[0-9a-fA-F]+', m.group(1))]


class PresentFsrRcas(unittest.TestCase):
    def test_rcas_nan_guard(self):
        rcas = (VKA / 'fsr/fsr_rcas.frag').read_text(encoding='utf-8')
        self.assertIn('TINY = 1.0 / 1048576.0', rcas)
        self.assertIn('max(4.0 * mx4, vec3(TINY))', rcas)
        self.assertIn('min(4.0 * mn4 - 4.0, vec3(-TINY))', rcas)
        self.assertNotIn('ffx_fsr1.h', rcas)

    def test_spirv_valid(self):
        for sym in ('vka_fsr_vert', 'vka_fsr_easu_frag', 'vka_fsr_rcas_frag'):
            words = spv_words(VKA / 'vka_present_fsr.h', sym)
            self.assertGreater(len(words), 10)
            self.assertEqual(words[0], 0x07230203, f'{sym} SPIR-V magic')
            if sym == 'vka_fsr_rcas_frag':
                self.assertIn(0x35800000, words, 'missing 2^-20 TINY guard constant')
                self.assertIn(0xb5800000, words, 'missing -2^-20 TINY guard constant')
            if SPIRV_VAL:
                with tempfile.NamedTemporaryFile(suffix='.spv') as f:
                    f.write(struct.pack(f'<{len(words)}I', *words))
                    f.flush()
                    r = subprocess.run([SPIRV_VAL, '--target-env', 'vulkan1.1', f.name], capture_output=True, text=True)
                    self.assertEqual(r.returncode, 0, f'{sym}: {r.stdout}{r.stderr}')


if __name__ == '__main__':
    unittest.main()
