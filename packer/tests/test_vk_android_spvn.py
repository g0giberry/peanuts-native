"""the native post-passes (vk_android_spvn.py, libdmsh_spvn from vk_android_spv_native/spvn.c) write the same modules as vk_android_spv.py. Real translated
modules (tests/fixtures/spvn: Yoshi's Crafted World, Trails in the Sky 1st Chapter, Hyrule Warriors: Age of Calamity; every stage the builds have and the
rewrites that fire on them) go through finish()'s steps with both, and every step's result and the module's bytes after it must be equal; the steps the library
does not make raise Fallback (finish() then makes the shader with the Python), and DMSH_VK_SPVN=0 turns the library off."""
import os
import struct
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'packer'))
import vk_android_spv as spv  # noqa: E402
import vk_android_spvn as spvn  # noqa: E402

FIXTURES = ROOT / 'tests/fixtures/spvn'


def steps(S, data, stage):
    """finish()'s calls of the passes (vk_android_build.py finish_with), the reflection's bindings made up → [(step, result, module bytes after it)]"""
    log = []
    m = S.Module(data)
    def rec(name, v): log.append((name, v, m.data()))
    if stage == 'vs': rec('integer_only_inputs', S.integer_only_inputs(m))
    rec('private_viewport_mask', stage == 'gs' and S.private_viewport_mask(m))
    rec('strip_unused_caps', S.strip_unused_caps(m))
    rec('formatless_storage_caps', S.formatless_storage_caps(m))
    rec('extended_format_caps', S.extended_format_caps(m))
    rec('workgroup_plain_arrays', S.workgroup_plain_arrays(m))
    rec('precise_minmax', S.precise_minmax(m))
    rec('txq_extra_components', S.txq_extra_components(m))
    hmma = stage == 'cs' and S.hmma_lds(m); rec('hmma_lds', hmma)
    if not hmma:
        S.promote_locals(m); rec('promote_locals', None)
        rec('ldc_fold_canon', S.ldc_fold_canon(m))
        rec('f2i_notrunc', S.f2i_notrunc(m))
        rec('loop_pool_search', S.loop_pool_search(m))
    rec('buffer_textures_split', S.buffer_textures_split(m))
    rec('nonuniform_arrays', S.nonuniform_arrays(m))
    rs = m.resources(); rec('resources', rs)
    for i, r in enumerate(sorted(rs, key=lambda e: e['binding'])): m.set_binding(r['id'], 1, 100 + i)
    rec('set_binding', None)
    rec('cache_raw_loads', S.cache_raw_loads(m, set()))
    if stage == 'vs': rec('init_outputs', S.init_outputs(m, {0, 1, 2, 3, 5, 9, 12}))
    elif stage == 'ps': rec('io', set(m.io(spv.SC_INPUT)))
    if stage in ('vs', 'ds', 'gs'): rec('gl_depth', S.gl_depth(m, 5))
    if stage == 'ps':
        rec('alpha_test', S.alpha_test(m, 6))
        fl = {l for l, (_, t) in m.io(spv.SC_OUTPUT).items() if not m.int_type(m.scalar_of(t))}
        fi = S.int_outputs(m); rec('outputs', (fl, fi, S.const_written_outputs(m)))
        for name, locs in (('retype_outputs', fl), ('retype_outputs mixed', fi & fl)):
            u = S.Module(m.data()); log.append((name, S.retype_outputs(u, locs), u.data()))
        d = S.Module(m.data()); log.append(('dual_source', S.dual_source(d), d.data()))
    if stage == 'cs':
        x = S.Module(m.data()); log.append(('shuffle_lds', S.shuffle_lds(x, 32768), x.data()))
    rec('facts', (sorted(set(m.caps)), sorted(set(m.exts)), S.functions_named(m), S.subgroup_used(m), S.has_spec_id(m, 5)))
    rec('block_rows', [S.block_rows(m, r['id']) for r in rs])
    return log


def ins(op, *w): return [(1 + len(w)) << 16 | op, *w]


def module(words, bound):
    flat = [v for x in words for v in x]
    return struct.pack('<%dI' % (5 + len(flat)), spv.MAGIC, 0x10300, 0, bound, 0, *flat)


def with_helper(op_in_helper, name='helper'):
    """A vertex module with one helper function (named name) holding op_in_helper"""
    return module([ins(17, 1), ins(14, 0, 1), ins(15, 0, 20, *spv.lit_string('main')), ins(5, 30, *spv.lit_string(name)),
                   ins(19, 1), ins(33, 2, 1),
                   ins(54, 1, 30, 0, 2), ins(248, 31), op_in_helper, ins(253), ins(56),
                   ins(54, 1, 20, 0, 2), ins(248, 21), ins(57, 1, 22, 30), ins(253), ins(56)], 40)


@unittest.skipUnless(spvn.available, f'no libdmsh_spvn: {spvn.WHY}')
class NativeSameAsPython(unittest.TestCase):
    def test_fixtures_step_by_step(self):
        files = sorted(FIXTURES.glob('*.spv'))
        self.assertGreaterEqual(len(files), 10)
        for f in files:
            key, stage = f.name.split('.')[:2]
            with self.subTest(fixture=f.name):
                data = f.read_bytes()
                py, nat = steps(spv, data, stage), steps(spvn, data, stage)
                self.assertEqual([s for s, _, _ in py], [s for s, _, _ in nat])
                for (s, a, ab), (_, b, bb) in zip(py, nat):
                    self.assertEqual(a, b, f'{s}: result')
                    self.assertEqual(ab, bb, f'{s}: module bytes')

    def test_rewrites_fire(self):
        """The fixtures change modules in every common pass (so the comparison above is not of untouched modules)"""
        fired = set()
        for f in sorted(FIXTURES.glob('*.spv')):
            stage = f.name.split('.')[1]
            log = steps(spv, f.read_bytes(), stage); before = f.read_bytes()
            for s, v, after in log:
                if after != before or (v and s not in ('resources', 'io', 'outputs', 'facts', 'block_rows')): fired.add(s)
                before = after
        for s in ('strip_unused_caps', 'formatless_storage_caps', 'precise_minmax', 'promote_locals', 'set_binding', 'init_outputs', 'gl_depth', 'alpha_test',
                  'retype_outputs', 'retype_outputs mixed'):
            self.assertIn(s, fired)

    def test_peepholes_parity(self):   # Python vs C parity for precise_minmax(FClamp 0..1), ldc_fold_canon, f2i_notrunc
        import shutil, tempfile
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        import test_vk_android_abi as abi
        if not shutil.which('spirv-as') or not shutil.which('spirv-val'):
            self.skipTest('SPIRV-Tools not installed')
        rw = abi.Rewrites()
        clamp_asm = (abi.VS.replace('OpMemoryModel', '%glsl = OpExtInstImport "GLSL.std.450"\nOpMemoryModel')
                           .replace('%f32 = OpTypeFloat 32', '%f32 = OpTypeFloat 32\n%f1 = OpConstant %f32 1\n%fn1 = OpConstant %f32 -1')
                           .replace('%v4 = OpTypeVector %f32 4', '%v4 = OpTypeVector %f32 4\n%v0 = OpConstantNull %v4\n%v1 = OpConstantComposite %v4 %f1 %f1 %f1 %f1\n%vn1 = OpConstantComposite %v4 %fn1 %fn1 %fn1 %fn1')
                           .replace('OpStore %p %x', '%y0 = OpExtInst %v4 %glsl FClamp %x %v0 %v1\n%y1 = OpExtInst %v4 %glsl FClamp %y0 %vn1 %v1\nOpStore %p %y1'))
        ldc_asm = '''
        OpCapability Shader
        OpMemoryModel Logical GLSL450
        OpEntryPoint Vertex %main "main" %idx %out
        OpDecorate %idx Location 0
        OpDecorate %out Location 0
        OpDecorate %ubo Block
        OpDecorate %arr ArrayStride 16
        OpMemberDecorate %ubo 0 Offset 0
        OpDecorate %ubovar DescriptorSet 0
        OpDecorate %ubovar Binding 0
        %void = OpTypeVoid
        %fn = OpTypeFunction %void
        %int = OpTypeInt 32 1
        %uint = OpTypeInt 32 0
        %f32 = OpTypeFloat 32
        %v4 = OpTypeVector %f32 4
        %c8 = OpConstant %uint 8
        %arr = OpTypeArray %v4 %c8
        %ubo = OpTypeStruct %arr
        %pubo = OpTypePointer Uniform %ubo
        %ubovar = OpVariable %pubo Uniform
        %pin = OpTypePointer Input %int
        %idx = OpVariable %pin Input
        %pout = OpTypePointer Output %f32
        %out = OpVariable %pout Output
        %pf = OpTypePointer Uniform %f32
        %pfun = OpTypePointer Function %int
        %c0 = OpConstant %int 0
        %c48 = OpConstant %int 48
        %c3 = OpConstant %int 3
        %c2 = OpConstant %int 2
        %c24 = OpConstant %int 24
        %c1 = OpConstant %int 1
        %main = OpFunction %void None %fn
        %entry = OpLabel
        %lvar = OpVariable %pfun Function
        %bone = OpLoad %int %idx
        %base = OpIMul %int %bone %c48
        %addr1 = OpIAdd %int %base %c8
        OpStore %lvar %addr1
        %addr1_ld = OpLoad %int %lvar
        %w1 = OpShiftRightLogical %int %addr1_ld %c2
        %comp1 = OpBitwiseAnd %int %w1 %c3
        %vec_a = OpShiftRightLogical %int %w1 %c2
        %addr2 = OpIAdd %int %base %c24
        %w2 = OpShiftRightLogical %int %addr2 %c2
        %w2p1 = OpIAdd %int %w2 %c1
        %vec_b = OpShiftRightLogical %int %w2p1 %c2
        %uvec_a = OpBitcast %uint %vec_a
        %uvec_b = OpBitcast %uint %vec_b
        %p0 = OpAccessChain %pf %ubovar %c0 %uvec_a %comp1
        %p1 = OpAccessChain %pf %ubovar %c0 %uvec_b %c0
        %v0 = OpLoad %f32 %p0
        %v1 = OpLoad %f32 %p1
        %sum = OpFAdd %f32 %v0 %v1
        OpStore %out %sum
        OpReturn
        OpFunctionEnd
        '''
        f2i_asm = '''
        OpCapability Shader
        %glsl = OpExtInstImport "GLSL.std.450"
        OpMemoryModel Logical GLSL450
        OpEntryPoint Vertex %main "main" %fin %uout %sout
        OpDecorate %fin Location 0
        OpDecorate %uout Location 0
        OpDecorate %sout Location 1
        %void = OpTypeVoid
        %fn = OpTypeFunction %void
        %f32 = OpTypeFloat 32
        %uint = OpTypeInt 32 0
        %int = OpTypeInt 32 1
        %pfin = OpTypePointer Input %f32
        %fin = OpVariable %pfin Input
        %puout = OpTypePointer Output %uint
        %uout = OpVariable %puout Output
        %psout = OpTypePointer Output %int
        %sout = OpVariable %psout Output
        %f0 = OpConstant %f32 0
        %fn128 = OpConstant %f32 -128
        %f127 = OpConstant %f32 127
        %main = OpFunction %void None %fn
        %entry = OpLabel
        %x = OpLoad %f32 %fin
        %t0 = OpExtInst %f32 %glsl Trunc %x
        %m0 = OpExtInst %f32 %glsl FMax %t0 %f0
        %u0 = OpConvertFToU %uint %m0
        OpStore %uout %u0
        %t1 = OpExtInst %f32 %glsl Trunc %x
        %c1 = OpExtInst %f32 %glsl NClamp %t1 %fn128 %f127
        %s1 = OpConvertFToS %int %c1
        OpStore %sout %s1
        OpReturn
        OpFunctionEnd
        '''
        for name, asm, fn in (('precise_minmax', clamp_asm, 'precise_minmax'),
                              ('ldc_fold_canon', ldc_asm, 'ldc_fold_canon'),
                              ('f2i_notrunc', f2i_asm, 'f2i_notrunc')):
            with self.subTest(pass_name=name):
                data = rw.module(asm).data()
                pm, nm = spv.Module(data), spvn.Module(data)
                pr, nr = getattr(spv, fn)(pm), getattr(spvn, fn)(nm)
                self.assertGreater(pr, 0)
                self.assertEqual(pr, nr)
                self.assertEqual(pm.data(), nm.data())
                with tempfile.TemporaryDirectory() as d:
                    p = Path(d) / 'out.spv'; p.write_bytes(nm.data())
                    r = subprocess.run(['spirv-val', '--target-env', 'vulkan1.3', str(p)], capture_output=True, text=True)
                    self.assertEqual(r.returncode, 0, r.stderr)

    def test_ldc_fold_new_zero_const_and_steps(self):
        """ldc_fold_canon counts each fold once when inserting a new OpConstant %int 0, and matches across full steps()."""
        import shutil, tempfile
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        import test_vk_android_abi as abi
        if not shutil.which('spirv-as') or not shutil.which('spirv-val'):
            self.skipTest('SPIRV-Tools not installed')
        rw = abi.Rewrites()
        # Note: NO pre-existing OpConstant %int 0 (struct member index uses %u0 of type %uint).
        asm = '''
        OpCapability Shader
        OpMemoryModel Logical GLSL450
        OpEntryPoint Vertex %main "main" %idx %out
        OpDecorate %idx Location 0
        OpDecorate %out Location 0
        OpDecorate %ubo Block
        OpDecorate %arr ArrayStride 16
        OpMemberDecorate %ubo 0 Offset 0
        OpDecorate %ubovar DescriptorSet 0
        OpDecorate %ubovar Binding 0
        %void = OpTypeVoid
        %fn = OpTypeFunction %void
        %int = OpTypeInt 32 1
        %uint = OpTypeInt 32 0
        %f32 = OpTypeFloat 32
        %v4 = OpTypeVector %f32 4
        %u8 = OpConstant %uint 8
        %u0 = OpConstant %uint 0
        %arr = OpTypeArray %v4 %u8
        %ubo = OpTypeStruct %arr
        %pubo = OpTypePointer Uniform %ubo
        %ubovar = OpVariable %pubo Uniform
        %pin = OpTypePointer Input %int
        %idx = OpVariable %pin Input
        %pout = OpTypePointer Output %f32
        %out = OpVariable %pout Output
        %pf = OpTypePointer Uniform %f32
        %c16 = OpConstant %int 16
        %c2 = OpConstant %int 2
        %c3 = OpConstant %int 3
        %main = OpFunction %void None %fn
        %entry = OpLabel
        %bone = OpLoad %int %idx
        %addr = OpIMul %int %bone %c16
        %w = OpShiftRightLogical %int %addr %c2
        %comp = OpBitwiseAnd %int %w %c3
        %vec = OpShiftRightLogical %int %addr %c2
        %uvec = OpBitcast %uint %vec
        %p = OpAccessChain %pf %ubovar %u0 %uvec %comp
        %v = OpLoad %f32 %p
        OpStore %out %v
        OpReturn
        OpFunctionEnd
        '''
        data = rw.module(asm).data()
        pm, nm = spv.Module(data), spvn.Module(data)
        self.assertFalse(any(pm.types.get(ct, [0, 0, 0, 0])[0] & 0xffff == spv.OP_TYPE_INT and pm.types[ct][3] == 1 and list(cv) == [0]
                             for ct, cv in pm.consts.values()), 'fixture must not already contain OpConstant %int 0')
        pr, nr = spv.ldc_fold_canon(pm), spvn.ldc_fold_canon(nm)
        self.assertEqual(pr, 1)
        self.assertEqual(nr, 1)
        self.assertEqual(pm.data(), nm.data())
        ac = next(x for x in pm.ins if x[0] & 0xffff == spv.OP_ACCESS_CHAIN)
        ct, cv = pm.consts[ac[-1]]
        self.assertEqual((pm.types[ct][3], list(cv)), (1, [0]))
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'out.spv'; p.write_bytes(nm.data())
            r = subprocess.run(['spirv-val', '--target-env', 'vulkan1.3', str(p)], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
        py, nat = steps(spv, data, 'vs'), steps(spvn, data, 'vs')
        self.assertEqual(py, nat)
        self.assertEqual(dict((s, v) for s, v, _ in py)['ldc_fold_canon'], 1)

    def test_peephole_variants_caught(self):
        """Regression tests for five wrong variants of ldc_fold_canon, f2i_notrunc, and precise_minmax."""
        import shutil, tempfile
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        import test_vk_android_abi as abi
        if not shutil.which('spirv-as') or not shutil.which('spirv-val'):
            self.skipTest('SPIRV-Tools not installed')
        rw = abi.Rewrites()

        def run_both(asm, fn):
            data = rw.module(asm).data()
            pm, nm = spv.Module(data), spvn.Module(data)
            pr, nr = getattr(spv, fn)(pm), getattr(spvn, fn)(nm)
            self.assertEqual(pr, nr, f'{fn}: count mismatch')
            self.assertEqual(pm.data(), nm.data(), f'{fn}: byte mismatch')
            with tempfile.TemporaryDirectory() as d:
                p = Path(d) / 'out.spv'; p.write_bytes(nm.data())
                r = subprocess.run(['spirv-val', '--target-env', 'vulkan1.3', str(p)], capture_output=True, text=True)
                self.assertEqual(r.returncode, 0, r.stderr)
            return data, pm, pr

        ldc_hdr = '''
        OpCapability Shader
        OpMemoryModel Logical GLSL450
        OpEntryPoint Vertex %main "main" %idx %out
        OpDecorate %idx Location 0
        OpDecorate %out Location 0
        OpDecorate %ubo Block
        OpDecorate %arr ArrayStride 16
        OpMemberDecorate %ubo 0 Offset 0
        OpDecorate %ubovar DescriptorSet 0
        OpDecorate %ubovar Binding 0
        %void = OpTypeVoid
        %fn = OpTypeFunction %void
        %int = OpTypeInt 32 1
        %uint = OpTypeInt 32 0
        %f32 = OpTypeFloat 32
        %v4 = OpTypeVector %f32 4
        %u8 = OpConstant %uint 8
        %u0 = OpConstant %uint 0
        %arr = OpTypeArray %v4 %u8
        %ubo = OpTypeStruct %arr
        %pubo = OpTypePointer Uniform %ubo
        %ubovar = OpVariable %pubo Uniform
        %pin = OpTypePointer Input %int
        %idx = OpVariable %pin Input
        %pout = OpTypePointer Output %f32
        %out = OpVariable %pout Output
        %pf = OpTypePointer Uniform %f32
        '''

        with self.subTest(variant='ldc_fold_wrong_const'):
            asm = ldc_hdr + '''
            %c48 = OpConstant %int 48
            %c8 = OpConstant %int 8
            %c4 = OpConstant %int 4
            %c2 = OpConstant %int 2
            %c3 = OpConstant %int 3
            %c0 = OpConstant %int 0
            %main = OpFunction %void None %fn
            %entry = OpLabel
            %bone = OpLoad %int %idx
            %base = OpIMul %int %bone %c48
            %addr = OpIAdd %int %base %c8
            %w = OpShiftRightLogical %int %addr %c2
            %comp = OpBitwiseAnd %int %w %c3
            %vec = OpShiftRightLogical %int %addr %c4
            %uvec = OpBitcast %uint %vec
            %p = OpAccessChain %pf %ubovar %u0 %uvec %comp
            %v = OpLoad %f32 %p
            OpStore %out %v
            OpReturn
            OpFunctionEnd
            '''
            _, pm, pr = run_both(asm, 'ldc_fold_canon')
            self.assertGreaterEqual(pr, 1)
            ac = next(x for x in pm.ins if x[0] & 0xffff == spv.OP_ACCESS_CHAIN)
            self.assertEqual(list(pm.consts[ac[-1]][1]), [2])

        with self.subTest(variant='ldc_fold_row_offset'):
            asm = ldc_hdr + '''
            %c48 = OpConstant %int 48
            %c24 = OpConstant %int 24
            %c2 = OpConstant %int 2
            %c1 = OpConstant %int 1
            %c0 = OpConstant %int 0
            %main = OpFunction %void None %fn
            %entry = OpLabel
            %bone = OpLoad %int %idx
            %base = OpIMul %int %bone %c48
            %addr = OpIAdd %int %base %c24
            %w = OpShiftRightLogical %int %addr %c2
            %wp1 = OpIAdd %int %w %c1
            %vec = OpShiftRightLogical %int %wp1 %c2
            %uvec = OpBitcast %uint %vec
            %p = OpAccessChain %pf %ubovar %u0 %uvec %c0
            %v = OpLoad %f32 %p
            OpStore %out %v
            OpReturn
            OpFunctionEnd
            '''
            _, pm, pr = run_both(asm, 'ldc_fold_canon')
            self.assertGreaterEqual(pr, 1)
            defn = {x[2]: x for x in pm.ins if len(x) >= 3 and spv._body_has_result(x[0] & 0xffff)}
            ac = next(x for x in pm.ins if x[0] & 0xffff == spv.OP_ACCESS_CHAIN)
            uvec_def = defn[ac[5]]
            vec_def = defn[uvec_def[3]]
            self.assertEqual(vec_def[0] & 0xffff, 194)
            self.assertEqual(list(pm.consts[vec_def[4]][1]), [4])
            row_add = defn[vec_def[3]]
            self.assertEqual(row_add[0] & 0xffff, spv.OP_IADD)
            self.assertEqual(list(pm.consts[row_add[4]][1]), [16])

        with self.subTest(variant='ldc_fold_carry_check'):
            asm = ldc_hdr + '''
            %c4 = OpConstant %int 4
            %c3 = OpConstant %int 3
            %c2 = OpConstant %int 2
            %c1 = OpConstant %int 1
            %c0 = OpConstant %int 0
            %main = OpFunction %void None %fn
            %entry = OpLabel
            %bone = OpLoad %int %idx
            %b0 = OpIMul %int %bone %c4
            %b = OpIAdd %int %b0 %c3
            %bp1 = OpIAdd %int %b %c1
            %vec = OpShiftRightLogical %int %bp1 %c2
            %uvec = OpBitcast %uint %vec
            %p = OpAccessChain %pf %ubovar %u0 %uvec %c0
            %v = OpLoad %f32 %p
            OpStore %out %v
            OpReturn
            OpFunctionEnd
            '''
            data, pm, pr = run_both(asm, 'ldc_fold_canon')
            self.assertEqual(pr, 0)
            self.assertEqual(pm.data(), data)

        with self.subTest(variant='f2i_notrunc_single_use'):
            asm = '''
            OpCapability Shader
            %glsl = OpExtInstImport "GLSL.std.450"
            OpMemoryModel Logical GLSL450
            OpEntryPoint Vertex %main "main" %fin %uout %fout
            OpDecorate %fin Location 0
            OpDecorate %uout Location 0
            OpDecorate %fout Location 1
            %void = OpTypeVoid
            %fn = OpTypeFunction %void
            %f32 = OpTypeFloat 32
            %uint = OpTypeInt 32 0
            %pfin = OpTypePointer Input %f32
            %fin = OpVariable %pfin Input
            %puout = OpTypePointer Output %uint
            %uout = OpVariable %puout Output
            %pfout = OpTypePointer Output %f32
            %fout = OpVariable %pfout Output
            %f0 = OpConstant %f32 0
            %main = OpFunction %void None %fn
            %entry = OpLabel
            %x = OpLoad %f32 %fin
            %t = OpExtInst %f32 %glsl Trunc %x
            %m = OpExtInst %f32 %glsl FMax %t %f0
            %u = OpConvertFToU %uint %m
            OpStore %uout %u
            OpStore %fout %m
            OpReturn
            OpFunctionEnd
            '''
            data, pm, pr = run_both(asm, 'f2i_notrunc')
            self.assertEqual(pr, 0)
            self.assertEqual(pm.data(), data)

        with self.subTest(variant='precise_minmax_upper_bound'):
            asm = (abi.VS.replace('OpMemoryModel', '%glsl = OpExtInstImport "GLSL.std.450"\nOpMemoryModel')
                         .replace('%f32 = OpTypeFloat 32', '%f32 = OpTypeFloat 32\n%f2 = OpConstant %f32 2')
                         .replace('%v4 = OpTypeVector %f32 4', '%v4 = OpTypeVector %f32 4\n%v0 = OpConstantNull %v4\n%v2 = OpConstantComposite %v4 %f2 %f2 %f2 %f2')
                         .replace('OpStore %p %x', '%y = OpExtInst %v4 %glsl FClamp %x %v0 %v2\nOpStore %p %y'))
            _, pm, pr = run_both(asm, 'precise_minmax')
            self.assertEqual(pr, 1)
            clamps = [x for x in pm.ins if x[0] & 0xffff == spv.OP_EXT_INST and x[4] in (43, 81)]
            self.assertEqual([x[4] for x in clamps], [81])

    def test_synthetic(self):
        """The rewrites no fixture needs, on the other tests' modules: a descriptor array at a computed index (test_vk_android_nonuniform)"""
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        import test_vk_android_nonuniform as nu
        data = nu.module().data()
        for stage in ('ps', 'vs', 'cs'):
            with self.subTest(stage=stage):
                py, nat = steps(spv, data, stage), steps(spvn, data, stage)
                self.assertEqual(py, nat)
                self.assertNotEqual(dict((s, b) for s, _, b in py)['nonuniform_arrays'], dict((s, b) for s, _, b in py)['buffer_textures_split'])

    def test_fallbacks(self):
        """What the library does not make: the GlobalToStorage raw helpers (an OpConvertUToPtr outside the entry point), the HMMA helper, a module it cannot read"""
        raw = spvn.Module(with_helper(ins(120, 3, 32, 33)))
        with self.assertRaises(spvn.Fallback): spvn.promote_locals(raw)
        hm = spvn.Module(with_helper(ins(249, 31), name=spv.HMMA_NAME))
        with self.assertRaises(spvn.Fallback): spvn.hmma_lds(hm)
        self.assertEqual(spvn.functions_named(hm), spv.functions_named(spv.Module(with_helper(ins(249, 31), name=spv.HMMA_NAME))))
        with self.assertRaises(spvn.Fallback): spvn.Module(b'\x03\x02\x23\x07' + b'\0' * 15)
        ok = with_helper(ins(249, 31))   # no raw helper: the same as the Python
        p, n = spv.Module(ok), spvn.Module(ok)
        spv.promote_locals(p); spvn.promote_locals(n)
        self.assertEqual(p.data(), n.data())

    def test_in_the_digest(self):
        """The library makes the modules too, so its sources move DMSH_VK_CHAIN as vk_android_spv.py does (peanuts-docs/development/android/SHADERS.md, Versions)"""
        src = (ROOT / 'packer/vk_android_build.py').read_text()
        for f in ('packer/vk_android_spvn.py', 'packer/vk_android_spv_native/spvn.c'): self.assertIn(f"'{f}'", src)
        self.assertIn("include 'packer/vk_android_spv_native/spvn.c'", (ROOT / 'app/build.gradle').read_text())


class Switch(unittest.TestCase):
    def test_off(self):
        env = dict(os.environ, DMSH_VK_SPVN='0')
        r = subprocess.run([sys.executable, '-c', 'import vk_android_spvn as s; print(s.available, s.WHY)'], cwd=ROOT / 'packer', env=env,
                           capture_output=True, text=True, check=True)
        self.assertEqual(r.stdout.strip(), 'False DMSH_VK_SPVN=0')

    def test_other_sources_refused(self):
        """A library whose embedded SHA-256 is not spvn.c's is not used (the Python runs)"""
        if not spvn.available: self.skipTest(spvn.WHY)
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            lib = os.path.join(d, 'libother.so')
            cc = os.environ.get('CC') or 'cc'
            subprocess.run([cc, '-shared', '-fPIC', '-O2', '-DSPVN_SOURCE="0000"', '-o', lib, spvn.SOURCE], check=True, capture_output=True)
            env = dict(os.environ, DMSH_VK_SPVN=lib)
            r = subprocess.run([sys.executable, '-c', 'import vk_android_spvn as s; print(s.available)'], cwd=ROOT / 'packer', env=env,
                               capture_output=True, text=True, check=True)
            self.assertEqual(r.stdout.strip(), 'False')


if __name__ == '__main__':
    unittest.main()
