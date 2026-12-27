#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Build, verify, and package paired Peanuts TV Cast beta APKs (tv-cast-beta-*).

Builds BOTH paired APKs from the exact same VERSION and PROTOCOL_VERSION:
  - Handheld: dev.nxnative.android.peanutsdev ("Peanuts TV Cast", arm64-v8a)
  - TV:       dev.peanuts.tv ("Peanuts TV")

By default requires a persistent local beta keystore supplied via environment
variables (never stored inside the repository):
  PN_TV_CAST_SIGN_STORE, PN_TV_CAST_SIGN_ALIAS, PN_TV_CAST_SIGN_PASS
  (optional: PN_TV_CAST_SIGN_KEY_PASS; falls back to NX_SIGN_* when unset).

Pass --unsigned-debug for local dry-build verification without a beta keystore.
Emits SHA256SUMS.txt and RELEASE-NOTES.md into --out.
"""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile

REPO = Path(__file__).resolve().parents[1]
HANDHELD_ID = 'dev.nxnative.android.peanutsdev'
HANDHELD_LABEL = 'Peanuts TV Cast'
TV_ID = 'dev.peanuts.tv'
TV_LABEL = 'Peanuts TV'
TV_LATEST_ALIAS = 'peanuts-tv.apk'


def read_protocol_versions(repo: Path) -> tuple[int, int, int]:
    cast_proto = (repo / 'app/src/main/java/dev/peanuts/cast/CastProtocol.java').read_text(encoding='utf-8')
    tv_policy = (repo / 'tv-app/app/src/main/java/dev/peanuts/tv/TvReceiverPolicy.java').read_text(encoding='utf-8')
    tv_gradle = (repo / 'tv-app/app/build.gradle').read_text(encoding='utf-8')

    m_cast = re.search(r'PROTOCOL_VERSION\s*=\s*(\d+);', cast_proto)
    m_tv = re.search(r'PROTOCOL_VERSION\s*=\s*(\d+);', tv_policy)
    m_gradle = re.search(r"buildConfigField\s+'int',\s*'PROTOCOL_VERSION',\s*'(\d+)'", tv_gradle)
    if not (m_cast and m_tv and m_gradle):
        raise SystemExit('error: could not parse PROTOCOL_VERSION across CastProtocol, TvReceiverPolicy, and tv-app/app/build.gradle')
    return int(m_cast.group(1)), int(m_tv.group(1)), int(m_gradle.group(1))


def check_no_outbound_github_polling(repo: Path) -> None:
    tv_src = repo / 'tv-app/app/src'
    bad = re.compile(r'api\.github\.com|github\.com', re.IGNORECASE)
    for p in sorted(tv_src.rglob('*')):
        if not p.is_file():
            continue
        try:
            text = p.read_text(encoding='utf-8')
        except UnicodeDecodeError:
            continue
        if bad.search(text):
            raise SystemExit(f'error: outbound GitHub reference found in tv-app source: {p.relative_to(repo)}')


def check_keystore_outside_repo(store_path: str, repo: Path) -> Path:
    p = Path(store_path).expanduser().resolve()
    if not p.is_file():
        raise SystemExit(f'error: keystore file does not exist: {p}')
    repo_root = repo.resolve()
    try:
        p.relative_to(repo_root)
    except ValueError:
        return p
    raise SystemExit('error: beta keystore must never live inside the git repository')


def find_build_tool(name: str) -> str | None:
    found = shutil.which(name)
    if found:
        return found
    sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    if not sdk:
        return None
    bt_root = Path(sdk) / 'build-tools'
    if not bt_root.is_dir():
        return None
    candidates = sorted(bt_root.iterdir(), reverse=True)
    for d in candidates:
        tool = d / name
        if tool.is_file() and os.access(tool, os.X_OK):
            return str(tool)
    return None


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def git_info(repo: Path) -> tuple[str, str]:
    commit = subprocess.run(['git', 'rev-parse', '--short=12', 'HEAD'], cwd=repo,
                            capture_output=True, text=True).stdout.strip() or 'unknown'
    branch = subprocess.run(['git', 'rev-parse', '--abbrev-ref', 'HEAD'], cwd=repo,
                            capture_output=True, text=True).stdout.strip() or 'unknown'
    dirty = subprocess.run(['git', 'status', '--porcelain', '--untracked-files=no'], cwd=repo,
                           capture_output=True, text=True).stdout.strip()
    if dirty:
        commit += '+dirty'
    return branch, commit


def verify_apk(apk: Path, expected_id: str, expected_label: str, expected_ver: str,
               require_arm64: bool) -> None:
    if not apk.is_file():
        raise SystemExit(f'error: missing APK: {apk}')
    if require_arm64:
        with zipfile.ZipFile(apk, 'r') as zf:
            if not any(n.startswith('lib/arm64-v8a/') for n in zf.namelist()):
                raise SystemExit(f'error: {apk.name} is missing lib/arm64-v8a/ native libraries')
    aapt2 = find_build_tool('aapt2')
    if aapt2:
        r = subprocess.run([aapt2, 'dump', 'badging', str(apk)], capture_output=True, text=True)
        if r.returncode != 0:
            raise SystemExit(f'error: aapt2 failed on {apk.name}: {r.stderr.strip()}')
        out = r.stdout
        if f"name='{expected_id}'" not in out:
            raise SystemExit(f'error: {apk.name} package mismatch (expected {expected_id})')
        if f"versionName='{expected_ver}'" not in out:
            raise SystemExit(f'error: {apk.name} versionName mismatch (expected {expected_ver})')
        if f"application-label:'{expected_label}'" not in out:
            raise SystemExit(f'error: {apk.name} label mismatch (expected {expected_label})')


def verify_matching_signatures(handheld_apk: Path, tv_apk: Path) -> str:
    apksigner = find_build_tool('apksigner')
    if not apksigner:
        raise SystemExit('error: apksigner is required to verify signed beta APKs')
    digests = []
    for apk in (handheld_apk, tv_apk):
        r = subprocess.run([apksigner, 'verify', '--print-certs', str(apk)], capture_output=True, text=True)
        if r.returncode != 0:
            raise SystemExit(f'error: apksigner verify failed on {apk.name}: {r.stderr.strip() or r.stdout.strip()}')
        m = re.search(r'SHA-256 digest:\s*([0-9a-fA-F]+)', r.stdout)
        if not m:
            raise SystemExit(f'error: could not parse signer SHA-256 digest for {apk.name}')
        digests.append(m.group(1).lower())
    if digests[0] != digests[1]:
        raise SystemExit(f'error: paired APKs signed with different keys ({digests[0]} vs {digests[1]})')
    return digests[0]


def render_release_notes(tag: str, version: str, branch: str, commit: str, protocol_v: int,
                         hh_name: str, hh_sha: str, tv_name: str, tv_sha: str,
                         signed_cert_sha: str | None,
                         downloader_code: str = '') -> str:
    signing_line = (
        f'Signer SHA-256: `{signed_cert_sha}` (both APKs signed with the same persistent beta keystore for in-place upgrades).'
        if signed_cert_sha
        else 'Unsigned / debug verification build (do not distribute to beta testers).'
    )
    dl_code = downloader_code.strip() or '<add go.aftvnews.com code after upload>'
    return (
        f'# Peanuts TV Cast Beta `{tag}`\n\n'
        f'Paired handheld and Android TV builds from the same commit and protocol version.\n\n'
        f'- Version: `{version}`\n'
        f'- Commit: `{branch}@{commit}`\n'
        f'- Protocol version: `protocol_v={protocol_v}`\n'
        f'- {signing_line}\n\n'
        f'## Downloads and SHA-256\n\n'
        f'| Target | Package | APK | SHA-256 |\n'
        f'|---|---|---|---|\n'
        f'| Handheld (`arm64-v8a`) | `{HANDHELD_ID}` (`{HANDHELD_LABEL}`) | `{hh_name}` | `{hh_sha}` |\n'
        f'| Android TV | `{TV_ID}` (`{TV_LABEL}`) | `{tv_name}` | `{tv_sha}` |\n'
        f'| Android TV (latest alias) | `{TV_ID}` (`{TV_LABEL}`) | `{TV_LATEST_ALIAS}` | `{tv_sha}` |\n\n'
        f'## Install and upgrade\n\n'
        f'Always install or update both APKs together so `protocol_v` matches.\n\n'
        f'- Handheld (Obtainium): track releases on this fork matching tag `tv-cast-beta-*` and APK regex `peanuts-handheld-.*\\.apk$`.\n'
        f'- Android TV (Downloader / sideload): use the permanent Downloader code (pointing to `/releases/latest/download/{TV_LATEST_ALIAS}` on non-prerelease fork releases) or sideload `{tv_name}` over the existing `{TV_ID}` app. `tv-app` performs zero outbound GitHub HTTP polling.\n'
        f'- Downloader code: `{dl_code}`\n\n'
        f'## Diagnostics and feedback\n\n'
        f'Open the in-game menu, select **Display -> Cast to TV -> Cast options**, run **Test connection** (2-second probe), '
        f'and tap **Copy diagnostics JSON** (compact ~1 KB summary) or **Share diagnostics JSON** (full scrubbed report with the rolling 120 s streaming-health and frame-presentation timeline). '
        f'The exported JSON scrubs LAN IPs, SSID/BSSID, serials, custom TV names, usernames, local paths, saves, and keys.\n'
    )


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description='Build and package paired Peanuts TV Cast beta APKs.')
    ap.add_argument('--tag', default='', help='Release tag (default: tv-cast-beta-<version>)')
    ap.add_argument('--version', default='', help='Version name (default: VERSION file)')
    ap.add_argument('--out', default='', help='Output directory for APKs, SHA256SUMS.txt, and RELEASE-NOTES.md')
    ap.add_argument('--games', default='', help='Comma-separated title IDs (default: release/release-titles.txt)')
    ap.add_argument('--downloader-code', default='', help='Optional go.aftvnews.com Downloader code for RELEASE-NOTES.md')
    ap.add_argument('--unsigned-debug', action='store_true', help='Build debug APKs without requiring beta keystore env vars')
    ap.add_argument('--dry-run', action='store_true', help='Validate version parity, hygiene, and print commands without building')
    args = ap.parse_args(argv)

    version = args.version.strip() or (REPO / 'VERSION').read_text(encoding='utf-8').strip()
    tag = args.tag.strip() or f'tv-cast-beta-{version}'
    if not args.dry_run and not args.out:
        ap.error('--out is required unless --dry-run is set')

    v_cast, v_tv, v_gradle = read_protocol_versions(REPO)
    if not (v_cast == v_tv == v_gradle):
        raise SystemExit(
            f'error: PROTOCOL_VERSION mismatch (CastProtocol={v_cast}, TvReceiverPolicy={v_tv}, tv-app/build.gradle={v_gradle})'
        )
    check_no_outbound_github_polling(REPO)

    branch, commit = git_info(REPO)
    if args.games.strip():
        games = args.games.strip()
    else:
        titles_file = REPO / 'release/release-titles.txt'
        games = ','.join(line.strip() for line in titles_file.read_text(encoding='utf-8').splitlines()
                         if line.strip() and not line.startswith('#'))

    if not args.unsigned_debug:
        store = os.environ.get('PN_TV_CAST_SIGN_STORE') or os.environ.get('NX_SIGN_STORE') or ''
        alias = os.environ.get('PN_TV_CAST_SIGN_ALIAS') or os.environ.get('NX_SIGN_ALIAS') or ''
        pw = os.environ.get('PN_TV_CAST_SIGN_PASS') or os.environ.get('NX_SIGN_PASS') or ''
        if store:
            check_keystore_outside_repo(store, REPO)
        if not args.dry_run and not (store and alias and pw):
            raise SystemExit('error: set PN_TV_CAST_SIGN_STORE, PN_TV_CAST_SIGN_ALIAS, and PN_TV_CAST_SIGN_PASS (or pass --unsigned-debug)')

    gradlew = str(REPO / 'app/gradlew')
    variant = 'Debug' if args.unsigned_debug else 'Release'
    sign_flag = [] if args.unsigned_debug else ['-PtvCastBetaSign=true']

    hh_cmd = [
        gradlew, '-p', str(REPO / 'app'),
        '-PnxApp=peanuts',
        '-PnxAppId=peanutsdev',
        f'-PnxLabel={HANDHELD_LABEL}',
        f'-PnxVersion={version}',
        f'-PnxGames={games}',
        *sign_flag,
        f'assemble{variant}',
    ]
    tv_cmd = [
        gradlew, '-p', str(REPO / 'tv-app'),
        f'-PtvVersion={version}',
        *sign_flag,
        f'assemble{variant}',
    ]

    if args.dry_run:
        print(f'ok: tag={tag} version={version} protocol_v={v_cast} commit={branch}@{commit}')
        if args.downloader_code.strip():
            print(f'downloader_code: {args.downloader_code.strip()}')
        print('handheld:', ' '.join(hh_cmd))
        print('tv:', ' '.join(tv_cmd))
        return 0

    out_dir = Path(args.out).expanduser().resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    for label, cmd in (('handheld', hh_cmd), ('tv', tv_cmd)):
        print(f'building {label} APK ({variant})...')
        r = subprocess.run(cmd, cwd=REPO)
        if r.returncode != 0:
            raise SystemExit(r.returncode)

    build_type = 'debug' if args.unsigned_debug else 'release'
    hh_src = REPO / f'app/build/outputs/apk/{build_type}/nxnative-{build_type}.apk'
    if not hh_src.is_file():
        hh_src = REPO / f'app/build/outputs/apk/{build_type}/app-{build_type}.apk'
    tv_src = REPO / f'tv-app/app/build/outputs/apk/{build_type}/app-{build_type}.apk'

    verify_apk(hh_src, HANDHELD_ID, HANDHELD_LABEL, version, require_arm64=True)
    verify_apk(tv_src, TV_ID, TV_LABEL, version, require_arm64=False)
    signed_cert_sha = None if args.unsigned_debug else verify_matching_signatures(hh_src, tv_src)

    hh_name = f'peanuts-handheld-{version}.apk'
    tv_name = f'peanuts-tv-{version}.apk'
    hh_dst = out_dir / hh_name
    tv_dst = out_dir / tv_name
    tv_alias_dst = out_dir / TV_LATEST_ALIAS
    shutil.copy2(hh_src, hh_dst)
    shutil.copy2(tv_src, tv_dst)
    shutil.copy2(tv_src, tv_alias_dst)

    hh_sha = sha256_file(hh_dst)
    tv_sha = sha256_file(tv_dst)

    (out_dir / 'SHA256SUMS.txt').write_text(
        f'{hh_sha}  {hh_name}\n{tv_sha}  {tv_name}\n{tv_sha}  {TV_LATEST_ALIAS}\n',
        encoding='utf-8',
    )
    notes = render_release_notes(tag, version, branch, commit, v_cast,
                                 hh_name, hh_sha, tv_name, tv_sha, signed_cert_sha,
                                 downloader_code=args.downloader_code)
    (out_dir / 'RELEASE-NOTES.md').write_text(notes, encoding='utf-8')
    print(f'ok: wrote paired beta artifacts to {out_dir}')
    print(f'  {hh_name} ({hh_sha[:12]})')
    print(f'  {tv_name} ({tv_sha[:12]})')
    print(f'  {TV_LATEST_ALIAS} ({tv_sha[:12]})')
    print('Pre-release check: verify all presets (Low 720p/8M, Balanced 1080p/20M, High 1080p/30M, Max 1080p/40M) live before publishing.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
