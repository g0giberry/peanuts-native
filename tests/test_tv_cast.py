# SPDX-License-Identifier: GPL-3.0-only
"""Peanuts TV Cast: DNS-SD TXT, protocol golden, policy, pacer, and tv-app hygiene tests."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
APP = REPO / 'app/src'
CAST = APP / 'main/java/dev/peanuts/cast'
CAST_TESTS = APP / 'jvmtest/java/dev/peanuts/cast'
TV_DIR = REPO / 'tv-app/app/src/main/java/dev/peanuts/tv'
TV_TESTS = APP / 'jvmtest/java/dev/peanuts/tv'


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
class TvCastJvm(unittest.TestCase):
    def test_tv_cast_txt(self):
        with tempfile.TemporaryDirectory() as t:
            r = subprocess.run(
                ['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', t,
                 str(CAST / 'CastProtocol.java'),
                 str(CAST / 'TvCastTxt.java'),
                 str(CAST_TESTS / 'TvCastTxtJvmTest.java')],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.cast.TvCastTxtJvmTest'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')

    def test_cast_policy(self):
        with tempfile.TemporaryDirectory() as t:
            r = subprocess.run(
                ['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', t,
                 str(CAST / 'CastPolicy.java'),
                 str(CAST_TESTS / 'CastPolicyJvmTest.java')],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.cast.CastPolicyJvmTest'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')

    def test_tv_receiver_policy(self):
        with tempfile.TemporaryDirectory() as t:
            r = subprocess.run(
                ['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', t,
                 str(TV_DIR / 'TvReceiverPolicy.java'),
                 str(TV_DIR / 'TvFramePacer.java'),
                 str(TV_TESTS / 'TvReceiverPolicyJvmTest.java')],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.tv.TvReceiverPolicyJvmTest'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')

    def test_cast_protocol_golden(self):
        with tempfile.TemporaryDirectory() as t:
            r = subprocess.run(
                ['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', t,
                 str(CAST / 'CastProtocol.java'),
                 str(CAST / 'H264SpsPatcher.java'),
                 str(CAST / 'TvCastTxt.java'),
                 str(TV_DIR / 'TvReceiverPolicy.java'),
                 str(TV_DIR / 'TvFramePacer.java'),
                 str(TV_DIR / 'TvH264Csd.java'),
                 str(CAST_TESTS / 'CastProtocolGoldenJvmTest.java')],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.cast.CastProtocolGoldenJvmTest'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')

        # Confirm C audio tap header matches Java CastProtocol/TvReceiverPolicy.
        c_audio = (REPO / 'engine/host/cast_audio.c').read_text(encoding='utf-8')
        self.assertIn('0x504E4155u', c_audio)
        self.assertIn('CAST_HEADER_BYTES = 16', c_audio)

    @unittest.skipUnless(shutil.which('cc'), 'no C compiler')
    def test_cast_audio_c(self):
        harness = r'''
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include "engine/host/cast_audio.c"

int main(void) {
    /* Q15 6-ch -> stereo downmix: L = FL + C*0.707 + LFE*0.251 + BL*0.707 */
    int16_t src6[6] = {10000, -10000, 4000, 2000, 1000, -1000};
    int16_t dst2[2] = {0, 0};
    assert(downmix_6_to_2(src6, 6, dst2, 2) == 1);
    int64_t c = (int64_t)4000 * CAST_CC_Q15 + (int64_t)2000 * CAST_CL_Q15;
    int16_t exp_l = clamp_i16(((int64_t)10000 * CAST_CF_Q15 + c + (int64_t)1000 * CAST_CB_Q15) >> 15);
    int16_t exp_r = clamp_i16(((int64_t)-10000 * CAST_CF_Q15 + c + (int64_t)-1000 * CAST_CB_Q15) >> 15);
    assert(dst2[0] == exp_l && dst2[1] == exp_r);

    /* Saturation clamp */
    int16_t hot6[6] = {32000, -32000, 32000, 32000, 32000, -32000};
    assert(downmix_6_to_2(hot6, 6, dst2, 2) == 1);
    int64_t hc = (int64_t)32000 * CAST_CC_Q15 + (int64_t)32000 * CAST_CL_Q15;
    int16_t exp_hr = clamp_i16(((int64_t)-32000 * CAST_CF_Q15 + hc + (int64_t)-32000 * CAST_CB_Q15) >> 15);
    assert(dst2[0] == INT16_MAX && dst2[1] == exp_hr);

    /* Mono -> stereo upmix */
    int16_t mono[3] = {123, -456, 789};
    int16_t up[6] = {0};
    assert(upmix_1_to_2(mono, 3, up, 6) == 3);
    assert(up[0] == 123 && up[1] == 123 && up[2] == -456 && up[3] == -456 && up[4] == 789 && up[5] == 789);

    /* Ring push / trim / pop */
    cast_ring_t rg;
    memset(&rg, 0, sizeof(rg));
    int16_t samples[CAST_CHUNK_SAMPLES * 2];
    for (int i = 0; i < CAST_CHUNK_SAMPLES * 2; i++) samples[i] = (int16_t)i;
    ring_push(&rg, samples, CAST_CHUNK_SAMPLES * 2);
    ring_trim_to(&rg, CAST_CHUNK_SAMPLES);
    int16_t out[CAST_CHUNK_SAMPLES];
    assert(ring_pop(&rg, out, CAST_CHUNK_SAMPLES) == 1);
    assert(out[0] == CAST_CHUNK_SAMPLES);
    assert(ring_pop(&rg, out, 1) == 0);

    /* PNAU header and LE PCM payload framing */
    uint8_t pkt[CAST_PACKET_BYTES];
    encode_pnau_packet(pkt, 0x01020304u, out);
    assert(pkt[0] == 'P' && pkt[1] == 'N' && pkt[2] == 'A' && pkt[3] == 'U');
    assert(pkt[4] == 0x01 && pkt[5] == 0x02 && pkt[6] == 0x03 && pkt[7] == 0x04);
    assert(pkt[8] == 0x00 && pkt[9] == 0x00 && pkt[10] == 0xBB && pkt[11] == 0x80);
    assert(pkt[12] == 2 && pkt[13] == 0 && pkt[14] == 0x00 && pkt[15] == 0xF0);
    int16_t s0 = (int16_t)((uint16_t)pkt[16] | ((uint16_t)pkt[17] << 8));
    assert(s0 == out[0]);
    return 0;
}
'''
        with tempfile.TemporaryDirectory() as t:
            src = Path(t) / 't_cast_audio.c'
            exe = Path(t) / 't_cast_audio'
            src.write_text(harness, encoding='utf-8')
            r = subprocess.run(
                ['cc', '-std=c11', '-Wall', '-Wextra', '-I', str(REPO), str(src), '-pthread', '-o', str(exe)],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run([str(exe)], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_cast_diagnostics(self):
        with tempfile.TemporaryDirectory() as t:
            r = subprocess.run(
                ['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', t,
                 str(CAST / 'CastProtocol.java'),
                 str(CAST / 'CastDiagnostics.java'),
                 str(CAST_TESTS / 'CastDiagnosticsJvmTest.java')],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.cast.CastDiagnosticsJvmTest'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')

            r_full = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.cast.CastDiagnosticsJvmTest', '--dump-full'],
                capture_output=True, text=True,
            )
            self.assertEqual(r_full.returncode, 0, r_full.stdout + r_full.stderr)
            import json
            parsed = json.loads(r_full.stdout)
            self.assertIn('handheld_trace', parsed)
            self.assertEqual(parsed['handheld_trace']['session_s'], 12.5)
            self.assertIsNone(parsed['tv_trace'])
            self.assertEqual(len(parsed['host_tail']), 2)
            self.assertNotIn('192.' + '168.1.99', r_full.stdout)
            self.assertNotIn('MyShield', r_full.stdout)
            self.assertNotIn('/' + 'Users/alice', r_full.stdout)

    def test_tv_cast_beta_release_script(self):
        script = REPO / 'scripts/tv_cast_beta_release.py'
        r = subprocess.run(['python3', str(script), '--dry-run'], capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn('protocol_v=1', r.stdout)
        self.assertIn('Peanuts TV Cast', r.stdout)

        r_dl = subprocess.run(
            ['python3', str(script), '--dry-run', '--downloader-code', '123456'],
            capture_output=True, text=True,
        )
        self.assertEqual(r_dl.returncode, 0, r_dl.stdout + r_dl.stderr)
        self.assertIn('downloader_code: 123456', r_dl.stdout)

        import importlib.util
        spec = importlib.util.spec_from_file_location('tv_cast_beta_release', script)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        notes_default = mod.render_release_notes('t', '0.2.2.1', 'feat/tv-cast', 'abc', 1, 'hh.apk', 'hsha', 'tv.apk', 'tsha', None)
        self.assertIn('Downloader code: `<add go.aftvnews.com code after upload>`', notes_default)
        notes_code = mod.render_release_notes('t', '0.2.2.1', 'feat/tv-cast', 'abc', 1, 'hh.apk', 'hsha', 'tv.apk', 'tsha', None, downloader_code='654321')
        self.assertIn('Downloader code: `654321`', notes_code)
        self.assertIn('peanuts-tv.apk', notes_code)
        self.assertIn('/releases/latest/download/peanuts-tv.apk', notes_code)

        # Refuse a keystore path inside the git repository.
        with tempfile.NamedTemporaryFile(dir=REPO, suffix='.jks') as tf:
            env = dict(os.environ)
            env['PN_TV_CAST_SIGN_STORE'] = tf.name
            env['PN_TV_CAST_SIGN_ALIAS'] = 'beta'
            env['PN_TV_CAST_SIGN_PASS'] = 'dummy'
            r2 = subprocess.run(['python3', str(script), '--dry-run'],
                                capture_output=True, text=True, env=env)
            self.assertNotEqual(r2.returncode, 0)
            self.assertIn('repository', r2.stderr)

    def test_poor_network_simulation(self):
        with tempfile.TemporaryDirectory() as t:
            r = subprocess.run(
                ['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', t,
                 str(CAST / 'CastPolicy.java'),
                 str(TV_DIR / 'TvReceiverPolicy.java'),
                 str(TV_DIR / 'TvFramePacer.java'),
                 str(CAST_TESTS / 'CastPoorNetworkJvmTest.java')],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            r = subprocess.run(
                ['java', '-cp', t, 'dev.peanuts.cast.CastPoorNetworkJvmTest'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')

    def test_log_provider_json_sharing(self):
        lp = (REPO / 'app/src/main/java/dev/peanuts/app/LogProvider.java').read_text(encoding='utf-8')
        self.assertIn('".json"', lp)
        self.assertIn('"application/json"', lp)
        self.assertIn('getPathSegments().size() != 1', lp)
        self.assertIn('!n.startsWith(".")', lp)
        self.assertIn('projection == null || projection.length == 0', lp)
        self.assertIn('OpenableColumns.DISPLAY_NAME', lp)
        self.assertIn('OpenableColumns.SIZE', lp)

    def test_prerelease_all_presets_checklist(self):
        doc = (REPO / 'peanuts-docs/development/tv-cast.md').read_text(encoding='utf-8')
        self.assertIn('## Pre-release verification checklist', doc)
        for preset in ('`Low` (`720p, 8 Mbps`)', '`Balanced` (`1080p, 20 Mbps`)',
                       '`High` (`1080p, 30 Mbps`)', '`Max` (`1080p, 40 Mbps`)'):
            self.assertIn(preset, doc, f'missing preset {preset} in pre-release checklist')
        policy_test = (CAST_TESTS / 'CastPolicyJvmTest.java').read_text(encoding='utf-8')
        self.assertIn('for (int mbps : CastPolicy.QUALITY_MBPS)', policy_test)

    def test_tv_app_hygiene_and_build(self):
        gradle = (REPO / 'tv-app/app/build.gradle').read_text(encoding='utf-8')
        manifest = (REPO / 'tv-app/app/src/main/AndroidManifest.xml').read_text(encoding='utf-8')
        self.assertIn("applicationId 'dev.peanuts.tv'", gradle)
        self.assertIn('minSdk 26', gradle)
        self.assertIn('buildConfig true', gradle)
        self.assertIn('android.permission.WAKE_LOCK', manifest)
        self.assertFalse((REPO / 'tv-app/app/src/main/java/dev/peanuts/tv/spike').exists())

        controller_java = (TV_DIR / 'TvSessionController.java').read_text(encoding='utf-8')
        self.assertIn('Build.VERSION.SDK_INT >= 29', controller_java)
        self.assertIn('WIFI_MODE_FULL_HIGH_PERF', controller_java)

        # No binary files checked into tv-app/app/src.
        bad_exts = {'.so', '.apk', '.jar', '.dex', '.bin', '.png', '.jpg', '.webp'}
        for p in (REPO / 'tv-app/app/src').rglob('*'):
            if p.is_file():
                self.assertNotIn(p.suffix.lower(), bad_exts, f'unexpected binary in tv-app: {p}')

        # MainActivity must remain decomposed and API 30 getDisplay() must stay guarded.
        main_java = (TV_DIR / 'MainActivity.java').read_text(encoding='utf-8')
        self.assertLess(len(main_java.splitlines()), 1100, 'MainActivity.java grew too large')
        self.assertIn('Build.VERSION.SDK_INT >= 30', main_java)

        # Run Gradle Java compile check when Android SDK 35 is available locally.
        sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
        if sdk and (Path(sdk) / 'platforms/android-35').is_dir():
            r = subprocess.run(
                [str(REPO / 'app/gradlew'), '-p', str(REPO / 'tv-app'),
                 ':app:compileDebugJavaWithJavac', '--no-daemon'],
                capture_output=True, text=True,
            )
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)


if __name__ == '__main__':
    unittest.main()
