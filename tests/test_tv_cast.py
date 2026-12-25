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

        # Confirm Rust audio tap header matches Java CastProtocol/TvReceiverPolicy.
        rust_audio = (REPO / 'crates/rt-host/src/cast_audio.rs').read_text(encoding='utf-8')
        self.assertIn('0x504E_4155', rust_audio)
        self.assertIn('const HEADER_BYTES: usize = 16;', rust_audio)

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

    def test_tv_app_hygiene_and_build(self):
        gradle = (REPO / 'tv-app/app/build.gradle').read_text(encoding='utf-8')
        manifest = (REPO / 'tv-app/app/src/main/AndroidManifest.xml').read_text(encoding='utf-8')
        self.assertIn("applicationId 'dev.peanuts.tv'", gradle)
        self.assertIn('buildConfig true', gradle)
        self.assertIn('android.permission.WAKE_LOCK', manifest)
        self.assertFalse((REPO / 'tv-app/app/src/main/java/dev/peanuts/tv/spike').exists())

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
