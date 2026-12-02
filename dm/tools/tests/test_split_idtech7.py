"""PEANUTS: id Tech 7 IDCL v12 .resources archive reader (DOOM Eternal, shader_split.py idtech7_jobs/idtech7_shaders). Synthetic bytes only."""
import contextlib
import io
import struct
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from dm.tools.tests.test_unity_text_glslc import glslc_output, ss


def idcl_v12_archive(entries):
    """Build a synthetic id Tech 7 IDCL v12 .resources archive from [(type_str, name_str, payload_bytes, uncomp_sz, comp_mode)]."""
    strings = []
    str_map = {}

    def intern(s):
        if s not in str_map:
            str_map[s] = len(strings)
            strings.append(s)
        return str_map[s]

    str_idx_tbl = []
    for ts, ns, _, _, _ in entries:
        str_idx_tbl.append(intern(ts))
        str_idx_tbl.append(intern(ns))

    # String table: u64 num_strs, u64[num_strs] offs, NUL-terminated UTF-8 strings
    blob = bytearray()
    offs = []
    for s in strings:
        offs.append(len(blob))
        blob += s.encode('utf-8') + b'\0'
    st_bytes = struct.pack('<Q', len(strings)) + struct.pack(f'<{len(offs)}Q', *offs) + bytes(blob)

    num_files = len(entries)
    num_dep_idx = 0
    num_str_idx = len(str_idx_tbl)

    off_entries = 0x7c
    off_strings = off_entries + num_files * 0x90
    off_60 = off_strings + len(st_bytes)
    off_data = off_60 + num_dep_idx * 4 + num_str_idx * 8

    # Align data payloads and build file entries
    data_buf = bytearray()
    ent_buf = bytearray()
    for i, (_, _, payload, usz, cm) in enumerate(entries):
        data_off = off_data + len(data_buf)
        data_buf += payload
        q = [0] * 18
        q[2] = (1 << 64) - 1
        q[4] = i * 2
        q[7] = data_off
        q[8] = len(payload)
        q[9] = usz
        q[14] = cm
        ent_buf += struct.pack('<18Q', *q)

    hdr = bytearray(0x7c)
    struct.pack_into('<4sIII', hdr, 0, b'IDCL', 12, 0, 1)
    struct.pack_into('<4I', hdr, 0x20, num_files, 0, num_dep_idx, num_str_idx)
    struct.pack_into('<7Q', hdr, 0x38, len(st_bytes), off_strings, off_60, off_entries, off_60, off_60, off_data)
    str_idx_bytes = struct.pack(f'<{num_str_idx}Q', *str_idx_tbl)
    return bytes(hdr) + bytes(ent_buf) + st_bytes + str_idx_bytes + bytes(data_buf)


class IdTech7Split(unittest.TestCase):
    def test_stored_and_oodle_renderprog_entries(self):
        sh0 = glslc_output()
        sh1_b = bytearray(glslc_output())
        sh1_b[-1] ^= 1
        sh1 = bytes(sh1_b)
        fake_comp = b'OODLE_FAKE_STREAM'
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            res = base / 'gameresources.resources'
            res.write_bytes(idcl_v12_archive([
                ('renderProgResource', 'prog_stored', b'HDR' + sh0, len(sh0) + 3, 0),
                ('renderProgResource', 'prog_oodle', fake_comp, len(sh1), 2),
                ('image', 'ignored_tex', b'NO_SHADER_DATA', 14, 0),
            ]))
            other = base / 'other.resources'
            other.write_bytes(b'NOT_IDCL' + bytes(128))
            files = [
                (str(res), 'base/gameresources.resources'),
                (str(other), 'base/other.resources'),
            ]
            with contextlib.redirect_stdout(io.StringIO()) as log:
                jobs, taken = ss.idtech7_jobs(files, parts=1)
                self.assertEqual(taken, {str(res)})
                self.assertEqual(len(jobs), 1)
                with mock.patch.object(ss, 'oodle', return_value=sh1) as m_oodle:
                    _, keys, _, extra = ss.scan_file(jobs[0])
                    self.assertEqual(extra, {})
                    m_oodle.assert_called_once_with(fake_comp, len(sh1))
                srcs = [v[0] for v in keys.values()]
            self.assertNotIn('[RED]', log.getvalue())
            self.assertIn('/base/gameresources.resources#prog_stored#GLSLC@0x3', srcs)
            self.assertIn('/base/gameresources.resources#prog_oodle#GLSLC@0x0', srcs)

    def test_spurious_ctl_magic_single_stage_not_dropped(self):
        sh = bytearray(glslc_output())
        c_real = sh.find(ss.CTL_MAGIC)
        nctl = struct.unpack_from('<I', sh, c_real + 0x20)[0]
        ctl = sh[c_real:c_real + nctl]
        code = sh[c_real + nctl:]
        # Build 1-section GLSLC output: header (0x90) + 1 section header (0x90) + spurious CTL_MAGIC (0x10) + real ctl + code.
        soff = 0x130
        ssz = len(ctl) + len(code)
        pre = bytearray(soff)
        struct.pack_into('<I', pre, 0, 0x19866891)
        struct.pack_into('<I', pre, 0x44, soff + ssz)
        struct.pack_into('<I', pre, 0x4c, 1)
        struct.pack_into('<3I', pre, 0x90, ssz, soff, 0)
        struct.pack_into('<4I', pre, 0x90 + 0x30, 0, len(ctl), len(code), len(ctl))
        pre[0x120:0x124] = ss.CTL_MAGIC
        blob = bytes(pre) + ctl + code
        found = ss.glslc_shaders(blob, '/test#spurious_ctl', need=False)
        self.assertEqual(len(found), 1)
        self.assertEqual(found[0][1], 'vs')

    def test_corrupt_header_and_unsupported_comp_mode_red(self):
        with tempfile.TemporaryDirectory() as t:
            base = Path(t) / 'base'
            base.mkdir()
            bad = base / 'bad.resources'
            bad.write_bytes(b'IDCL' + struct.pack('<I', 12) + bytes(16))
            unk = base / 'unk.resources'
            unk.write_bytes(idcl_v12_archive([
                ('renderProgResource', 'prog_unk', b'1234', 4, 99),
            ]))
            with contextlib.redirect_stdout(io.StringIO()) as log:
                jobs, taken = ss.idtech7_jobs([
                    (str(bad), 'base/bad.resources'),
                    (str(unk), 'base/unk.resources'),
                ])
                self.assertEqual(taken, {str(bad), str(unk)})
                self.assertEqual(len(jobs), 1)
                ss.scan_file(jobs[0])
            out = log.getvalue()
            self.assertIn('[RED] /base/bad.resources:', out)
            self.assertIn('[RED] /base/unk.resources#prog_unk: unsupported IDCL compression mode 99', out)


if __name__ == '__main__':
    unittest.main()
