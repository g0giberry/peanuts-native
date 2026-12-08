"""id Tech 6 \x05SER .index/.pindex + .resources/.patch archive reader (DOOM, ssr_idtech6.py). Synthetic bytes only."""
import contextlib
import io
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from packer.tests.test_unity_text_glslc import glslc_output, ss


def raw_deflate(data):
    c = zlib.compressobj(9, zlib.DEFLATED, -15)
    return c.compress(data) + c.flush()


def ser_index(entries):
    """Build a synthetic id Tech 6 \\x05SER index from [(kind, name, epath, off, sz, csz, pnum)]."""
    body = bytearray(struct.pack('>I', len(entries)))
    for i, (kind, name, epath, off, sz, csz, pnum) in enumerate(entries):
        b1 = kind.encode('latin1')
        b2 = name.encode('latin1')
        b3 = epath.encode('latin1')
        body += struct.pack('<II', i, len(b1)) + b1
        body += struct.pack('<I', len(b2)) + b2
        body += struct.pack('<I', len(b3)) + b3
        body += struct.pack('>QIIIB', off, sz, csz, 0, pnum)
    return b'\x05SER' + struct.pack('>I', len(body)) + bytes(24) + bytes(body)


class IdTech6Split(unittest.TestCase):
    def test_compressed_and_stored_entries_across_resources_and_patch(self):
        sh0 = glslc_output()
        sh2 = glslc_output() + b'\x00' * 16
        z_sh2 = raw_deflate(sh2)
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            patch2 = base / 'gameresources_002.patch'
            res.write_bytes(b'HDR' + sh0)
            patch2.write_bytes(b'PAD' + z_sh2 + b'ignored_non_sb')
            idx = base / 'gameresources_002.pindex'
            idx.write_bytes(ser_index([
                ('shader', 's0', 'generated/nx/s0.sb', 3, len(sh0), len(sh0), 0),
                ('shader', 's2', 'generated/nx/s2.sb', 3, len(sh2), len(z_sh2), 2),
                ('tex', 't0', 'generated/nx/tex.bimage', 3 + len(z_sh2), 14, 14, 2),
            ]))
            files = [
                (str(idx), 'base/gameresources_002.pindex'),
                (str(res), 'base/gameresources.resources'),
                (str(patch2), 'base/gameresources_002.patch'),
            ]
            with contextlib.redirect_stdout(io.StringIO()) as log:
                jobs, taken = ss.idtech6_jobs(files)
                self.assertEqual(taken, {str(idx), str(res), str(patch2)})
                self.assertEqual(len(jobs), 2)
                found_srcs = []
                for job in jobs:
                    _, keys, _, extra = ss.scan_file(job)
                    self.assertEqual(extra, {})
                    found_srcs.extend(v[0] for v in keys.values())
            self.assertNotIn('[RED]', log.getvalue())
            self.assertIn('/base/gameresources.resources#generated/nx/s0.sb#GLSLC@0x0', found_srcs)
            self.assertIn('/base/gameresources_002.patch#generated/nx/s2.sb#GLSLC@0x0', found_srcs)

    def test_newest_index_wins_and_non_ser_ignored(self):
        sh = glslc_output()
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            res.write_bytes(sh)
            old_idx = base / 'gameresources.index'
            mid_idx = base / 'gameresources.pindex'
            new_idx = base / 'gameresources_003.pindex'
            old_idx.write_bytes(ser_index([('shader', 'old', 'generated/nx/old.sb', 0, len(sh), len(sh), 0)]))
            mid_idx.write_bytes(ser_index([('shader', 'mid', 'generated/nx/mid.sb', 0, len(sh), len(sh), 0)]))
            new_idx.write_bytes(ser_index([('shader', 'new', 'generated/nx/new.sb', 0, len(sh), len(sh), 0)]))
            other_idx = base / 'other.index'
            other_res = base / 'other.resources'
            other_idx.write_bytes(b'NOT_SER_MAGIC' + bytes(32))
            other_res.write_bytes(b'dummy')
            files = [
                (str(old_idx), 'base/gameresources.index'),
                (str(mid_idx), 'base/gameresources.pindex'),
                (str(new_idx), 'base/gameresources_003.pindex'),
                (str(res), 'base/gameresources.resources'),
                (str(other_idx), 'base/other.index'),
                (str(other_res), 'base/other.resources'),
            ]
            jobs, taken = ss.idtech6_jobs(files)
            self.assertEqual(taken, {str(old_idx), str(mid_idx), str(new_idx), str(res)})
            self.assertNotIn(str(other_idx), taken)
            self.assertEqual(len(jobs), 1)
            self.assertEqual([e[0] for e in jobs[0][2][1]], ['generated/nx/new.sb'])

    def test_targeted_want_keeps_only_wanted_archive(self):
        sh = glslc_output()
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            patch2 = base / 'gameresources_002.patch'
            res.write_bytes(sh)
            patch2.write_bytes(sh)
            idx = base / 'gameresources_002.pindex'
            idx.write_bytes(ser_index([
                ('shader', 's0', 'generated/nx/s0.sb', 0, len(sh), len(sh), 0),
                ('shader', 's2', 'generated/nx/s2.sb', 0, len(sh), len(sh), 2),
            ]))
            files = [
                (str(idx), 'base/gameresources_002.pindex'),
                (str(res), 'base/gameresources.resources'),
                (str(patch2), 'base/gameresources_002.patch'),
            ]
            big, loose = ss.scan_jobs(files, want={'base/gameresources_002.patch'})
            self.assertEqual([j[1] for j in big], ['base/gameresources_002.patch'])
            self.assertEqual(loose, [])

    def test_corrupt_index_and_bad_deflate_emit_red_without_crashing(self):
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            res.write_bytes(b'not-deflate-stream')
            bad_idx = base / 'gameresources.index'
            bad_idx.write_bytes(b'\x05SER' + struct.pack('>I', 4) + bytes(24) + struct.pack('>I', 1))
            with contextlib.redirect_stdout(io.StringIO()) as log1:
                jobs, taken = ss.idtech6_jobs([
                    (str(bad_idx), 'base/gameresources.index'),
                    (str(res), 'base/gameresources.resources'),
                ])
            self.assertEqual((jobs, taken), ([], set()))
            self.assertIn('[RED] /base/gameresources.index:', log1.getvalue())

            good_idx = base / 'gameresources.index'
            good_idx.write_bytes(ser_index([
                ('shader', 'broken', 'generated/nx/broken.sb', 0, 100, 10, 0),
            ]))
            with contextlib.redirect_stdout(io.StringIO()) as log2:
                jobs, _ = ss.idtech6_jobs([
                    (str(good_idx), 'base/gameresources.index'),
                    (str(res), 'base/gameresources.resources'),
                ])
                _, keys, _, _ = ss.scan_file(jobs[0])
            self.assertEqual(keys, {})
            self.assertIn('[RED] /base/gameresources.resources#generated/nx/broken.sb:', log2.getvalue())

    def test_zero_csz_stored_entry_in_base_index(self):
        sh = glslc_output()
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            res.write_bytes(b'PAD' + sh)
            idx = base / 'gameresources.index'
            idx.write_bytes(ser_index([('shader', 's0', 'generated/nx/s0.sb', 3, len(sh), 0, 0)]))
            files = [
                (str(idx), 'base/gameresources.index'),
                (str(res), 'base/gameresources.resources'),
            ]
            with contextlib.redirect_stdout(io.StringIO()) as log:
                jobs, taken = ss.idtech6_jobs(files)
                self.assertEqual(taken, {str(idx), str(res)})
                self.assertEqual(len(jobs), 1)
                _, keys, _, extra = ss.scan_file(jobs[0])
                self.assertEqual(extra, {})
            self.assertNotIn('[RED]', log.getvalue())
            self.assertIn('/base/gameresources.resources#generated/nx/s0.sb#GLSLC@0x0', [v[0] for v in keys.values()])

    def test_overlong_raw_deflate_is_rejected_with_bounded_buffer(self):
        sh = glslc_output() + b'\x00' * 128
        z_sh = raw_deflate(sh)
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            res.write_bytes(z_sh)
            idx = base / 'gameresources.index'
            idx.write_bytes(ser_index([('shader', 'overlong', 'generated/nx/overlong.sb', 0, len(sh) - 16, len(z_sh), 0)]))
            with contextlib.redirect_stdout(io.StringIO()) as log:
                jobs, _ = ss.idtech6_jobs([
                    (str(idx), 'base/gameresources.index'),
                    (str(res), 'base/gameresources.resources'),
                ])
                _, keys, _, _ = ss.scan_file(jobs[0])
            self.assertEqual(keys, {})
            self.assertIn('inflated size', log.getvalue())


if __name__ == '__main__':
    unittest.main()
