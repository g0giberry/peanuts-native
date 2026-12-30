// Peanuts Native - unit and ABI parity tests for rt-upscale
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx

use std::ffi::{CStr, CString};
use std::path::{Path, PathBuf};
use std::process::Command;

use rt_upscale::{
    PnGsr2Graph, PnGsr2Input, PnGsr2Plan, PnT2State, PnUpscaleProfWindow, PnUpscaleShaderId,
    pn_upscale_burst_arm, pn_upscale_burst_path, pn_upscale_burst_take, pn_upscale_check_packed,
    pn_upscale_fsr1_easu_pc, pn_upscale_gsr2_build_graph, pn_upscale_gsr2_params,
    pn_upscale_gsr2_tune, pn_upscale_gsr2_tune_name, pn_upscale_letterbox_turn,
    pn_upscale_live_i32, pn_upscale_prof_record, pn_upscale_rot_xform, pn_upscale_spv,
    pn_upscale_t2_dst_ratio, pn_upscale_t2_fmt_mode, pn_upscale_t2_lod_bias,
    pn_upscale_t2_note_hooked, pn_upscale_t2_note_hooked_scaled, pn_upscale_t2_rect,
    pn_upscale_t2_reproj, pn_upscale_t2_scan_ubo, pn_upscale_t2_should_hook,
    pn_upscale_t2_should_log, pn_upscale_t2_step_jitter, pn_upscale_t2_target_height,
    pn_upscale_write_png_pixels, pn_upscale_write_png_rgb,
};

fn find_cbindgen() -> Option<PathBuf> {
    if let Ok(p) = std::env::var("CBINDGEN") {
        let pb = PathBuf::from(p);
        if pb.is_file() {
            return Some(pb);
        }
    }
    let exe = if cfg!(windows) {
        "cbindgen.exe"
    } else {
        "cbindgen"
    };
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let cand = dir.join(exe);
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    for home_var in ["CARGO_HOME", "USERPROFILE", "HOME"] {
        if let Ok(base) = std::env::var(home_var) {
            let cand = if home_var == "CARGO_HOME" {
                Path::new(&base).join("bin").join(exe)
            } else {
                Path::new(&base).join(".cargo").join("bin").join(exe)
            };
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    None
}

#[test]
fn spv_modules_have_valid_magic_and_size() {
    let ids = [
        PnUpscaleShaderId::Gsr2Convert,
        PnUpscaleShaderId::Gsr2Activate,
        PnUpscaleShaderId::Gsr2Upscale,
        PnUpscaleShaderId::T2MotionVec,
        PnUpscaleShaderId::T2ConvPacked,
        PnUpscaleShaderId::Gsr2UpscalePacked,
        PnUpscaleShaderId::RcasRgba8,
    ];
    for id in ids {
        let mut bytes = 0usize;
        let ptr = unsafe { pn_upscale_spv(id, &mut bytes) };
        assert!(!ptr.is_null(), "null SPV for {id:?}");
        assert!(bytes >= 20 && bytes % 4 == 0, "bad SPV size for {id:?}");
        let magic = unsafe { *ptr };
        assert_eq!(magic, 0x0723_0203, "bad SPIR-V magic for {id:?}");
    }
}

#[test]
fn gsr2_params_and_overrides_match_contract() {
    assert_eq!(pn_upscale_gsr2_tune(-1, 2), 5);
    assert_eq!(pn_upscale_gsr2_tune(0, 2), 0);
    let name = unsafe { CStr::from_ptr(pn_upscale_gsr2_tune_name(5)) }
        .to_str()
        .unwrap();
    assert_eq!(name, "m2");

    let inp = PnGsr2Input {
        iw: 960,
        ih: 540,
        ow: 1920,
        oh: 1080,
        sx: 0,
        sy: 0,
        mv_x: 1.0,
        mv_y: 1.0,
        mv_sign: 1.0,
        jx: 0.0,
        jy: 0.0,
        reset: 0,
        ldr: 1,
        synth_dc: 1,
        yflip: 1,
        enc: 0,
        sharp: 0.15,
        tune_idx: -1,
        clarity: 2,
        ovr_vrej: 0.75,
        ovr_vlo: f32::NAN,
        ovr_vk: f32::NAN,
        ovr_sfcap: f32::NAN,
        ovr_mvnear: f32::NAN,
        ovr_boxmotw: f32::NAN,
        ovr_bsmov: f32::NAN,
        kfov: 1.0,
        minlerp: 0.3,
        hmin: 0.1,
    };
    let mut plan = unsafe { core::mem::zeroed::<PnGsr2Plan>() };
    unsafe { pn_upscale_gsr2_params(&inp, &mut plan) };
    assert_eq!(plan.tune_idx, 5);
    assert_eq!(plan.pc_conv_act[13], 1); // ldr
    assert_eq!(plan.pc_conv_act[14], 1); // synth_dc
    assert_eq!(plan.pc_conv_act[15], 1); // yflip
    assert_eq!(plan.pc_conv_act[16], 540); // ih
    assert_eq!(plan.pc_up[14], 0); // tm=0 for ldr
    assert_eq!(plan.pc_rcas[6], 0); // itm=0 for ldr
    assert!((plan.resolved[0] - 0.75).abs() < 1e-6);
    assert!((plan.resolved[1] - 0.5).abs() < 1e-6);

    let mut easu = [0u32; 32];
    unsafe { pn_upscale_fsr1_easu_pc(960, 540, 1920, 1080, 0.0, 0.0, 1.0, easu.as_mut_ptr()) };
    assert!((f32::from_bits(easu[0]) - 0.5).abs() < 1e-6);
    assert_eq!(easu[16], 1920);
    assert_eq!(easu[17], 1080);
}

#[test]
fn rot_and_letterbox_transforms_cover_all_rotations() {
    for pre in [1u32, 2, 4, 8] {
        let mut vp = [0.0f32; 4];
        let mut pc = [0.0f32; 6];
        let mut m = [0i32; 6];
        unsafe {
            pn_upscale_rot_xform(
                pre,
                1080,
                1920,
                0,
                0,
                1920,
                1080,
                1280,
                720,
                0,
                0,
                1280,
                720,
                1,
                vp.as_mut_ptr(),
                pc.as_mut_ptr(),
            );
            assert!(vp[2] > 0.0 && vp[3] > 0.0);
            pn_upscale_letterbox_turn(
                pre,
                1080,
                1920,
                0,
                0,
                1920,
                1080,
                vp.as_mut_ptr(),
                m.as_mut_ptr(),
            );
            assert!(vp[2] > 0.0 && vp[3] > 0.0);
        }
    }
}

#[test]
fn png_writer_emits_valid_png_and_prof_reports_at_60_frames() {
    let dir = std::env::temp_dir().join(format!("pn_upscale_test_{}", std::process::id()));
    let _ = std::fs::create_dir_all(&dir);

    let p1 = dir.join("rgb.png");
    let cp1 = CString::new(p1.to_string_lossy().as_bytes()).unwrap();
    let rgb = [255u8, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 0];
    assert_eq!(
        unsafe { pn_upscale_write_png_rgb(cp1.as_ptr(), rgb.as_ptr(), 2, 2) },
        1
    );
    let data = std::fs::read(&p1).unwrap();
    assert_eq!(&data[0..8], b"\x89PNG\r\n\x1a\n");

    let p2 = dir.join("rot.png");
    let cp2 = CString::new(p2.to_string_lossy().as_bytes()).unwrap();
    let mut rgba = [0u8; 2 * 3 * 4];
    // Mark (sx=1, sy=0) red -> ROTATE_90 maps it to (dx=0, dy=0); ROTATE_270 maps (sx=0, sy=2) to (0, 0).
    rgba[4] = 255;
    rgba[7] = 255;
    assert_eq!(
        unsafe { pn_upscale_write_png_pixels(cp2.as_ptr(), rgba.as_ptr(), 2, 3, 37, 0, 0, 2) },
        1
    );
    let data2 = std::fs::read(&p2).unwrap();
    assert_eq!(&data2[0..8], b"\x89PNG\r\n\x1a\n");
    // Un-rotated 2x3 ROTATE_90 becomes 3x2.
    assert_eq!(
        u32::from_be_bytes([data2[16], data2[17], data2[18], data2[19]]),
        3
    );
    assert_eq!(
        u32::from_be_bytes([data2[20], data2[21], data2[22], data2[23]]),
        2
    );
    let idat_len = u32::from_be_bytes([data2[33], data2[34], data2[35], data2[36]]) as usize;
    let raw = miniz_oxide::inflate::decompress_to_vec_zlib(&data2[41..41 + idat_len]).unwrap();
    assert_eq!(&raw[1..4], &[255, 0, 0]);

    let _ = std::fs::remove_dir_all(&dir);

    let mut win = PnUpscaleProfWindow::default();
    let mut msg = [0u8; 256];
    for i in 0..59 {
        assert!(!unsafe {
            pn_upscale_prof_record(
                &mut win,
                3,
                960,
                540,
                1920,
                1080,
                1_000_000 + i * 1000,
                2_000_000,
                250_000,
                msg.as_mut_ptr() as *mut _,
                msg.len(),
            )
        });
    }
    assert!(unsafe {
        pn_upscale_prof_record(
            &mut win,
            3,
            960,
            540,
            1920,
            1080,
            1_500_000,
            2_500_000,
            300_000,
            msg.as_mut_ptr() as *mut _,
            msg.len(),
        )
    });
    let s = unsafe { CStr::from_ptr(msg.as_ptr() as *const _) }
        .to_str()
        .unwrap();
    assert!(s.contains("tier1-gsr2 960x540 -> 1920x1080"));

    let args = CString::new("2 /tmp/b").unwrap();
    let cdir = CString::new("/tmp").unwrap();
    assert_eq!(
        unsafe { pn_upscale_burst_arm(args.as_ptr(), cdir.as_ptr(), 42) },
        2
    );
    let mut seq = -1;
    assert_eq!(unsafe { pn_upscale_burst_take(&mut seq) }, 1);
    assert_eq!(seq, 0);
    let mut pbuf = [0u8; 64];
    unsafe { pn_upscale_burst_path(seq, pbuf.as_mut_ptr() as *mut _, pbuf.len()) };
    assert_eq!(
        unsafe { CStr::from_ptr(pbuf.as_ptr() as *const _) }
            .to_str()
            .unwrap(),
        "/tmp/b-00.png"
    );
    assert_eq!(unsafe { pn_upscale_burst_take(&mut seq) }, 1);
    assert_eq!(seq, 1);
    assert_eq!(unsafe { pn_upscale_burst_take(&mut seq) }, 0);
}

#[test]
fn checked_in_header_matches_cbindgen() {
    let crate_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    let repo_root = crate_dir
        .parent()
        .and_then(|p| p.parent())
        .expect("crates/rt-upscale lives two levels below repo root");
    let header_path = repo_root
        .join("engine")
        .join("include")
        .join("pn_upscale.h");
    assert!(
        header_path.is_file(),
        "missing checked-in header at {}",
        header_path.display()
    );

    let Some(cbindgen_bin) = find_cbindgen() else {
        if std::env::var("CI").is_ok() {
            panic!("cbindgen binary must be installed in CI to verify header parity");
        }
        eprintln!("skipping checked_in_header_matches_cbindgen: cbindgen not found locally");
        return;
    };
    let output = Command::new(cbindgen_bin)
        .arg("--config")
        .arg(crate_dir.join("cbindgen.toml"))
        .arg("--crate")
        .arg("rt-upscale")
        .arg(crate_dir)
        .output()
        .expect("failed to invoke cbindgen");
    assert!(
        output.status.success(),
        "cbindgen failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let generated = String::from_utf8(output.stdout)
        .expect("cbindgen output must be UTF-8")
        .replace("\r\n", "\n");
    let checked_in = std::fs::read_to_string(&header_path).expect("read pn_upscale.h");
    assert!(
        !checked_in.contains('\r'),
        "pn_upscale.h must use LF line endings"
    );
    assert_eq!(
        checked_in, generated,
        "engine/include/pn_upscale.h is out of date; regenerate with cbindgen"
    );
}

#[test]
fn t2_scan_ubo_detects_botw_measured_camera_block() {
    // Exact measured Breath of the Wild stage 0 binding 6 camera UBO (words 0..63).
    let words: [f32; 64] = [
        // 0x00: 3x4 View
        0.761148, 0.0, 0.648579, -381.298, 0.0, 1.0, 0.0, -238.99, -0.648579, 0.0, 0.761148,
        -2196.12, // 0x30: 4x4 ViewProj
        1.03363, 0.0, 0.880767, -517.801, 0.0, 2.41421, 0.0, -576.973, 0.648584, 0.0, -0.761154,
        2195.94, 0.648579, 0.0, -0.761148, 2196.12, // 0x70: 4x4 Proj
        1.358, 0.0, 0.0, 0.0, 0.0, 2.41421, 0.0, 0.0, 0.0, 0.0, -1.00001, -0.200001, 0.0, 0.0,
        -1.0, 0.0, // 0xB0: 3x4 InvView
        0.761148, 0.0, -0.648579, -1134.13, 0.0, 1.0, 0.0, 238.99, 0.648579, 0.0, 0.761148,
        1918.87, // 0xE0: scalars
        0.1, 25000.0, 4e-6, 0.999996, 4.00002e-5, 4.00002e-6, 1.77778, 0.5625,
    ];
    let mut bytes = [0u8; 256];
    for (i, &w) in words.iter().enumerate() {
        bytes[i * 4..i * 4 + 4].copy_from_slice(&w.to_le_bytes());
    }
    let mut vp = [0.0f64; 16];
    let mut pos = [0.0f64; 3];
    let mut fwd = [0.0f64; 3];
    let mut gl = -1;
    let conf = unsafe {
        pn_upscale_t2_scan_ubo(
            bytes.as_ptr(),
            bytes.len(),
            vp.as_mut_ptr(),
            pos.as_mut_ptr(),
            fwd.as_mut_ptr(),
            &mut gl,
        )
    };
    assert_eq!(conf, 2, "expected high-confidence View+Proj+ViewProj match");
    assert_eq!(gl, 1, "expected GL [-1, 1] depth convention");
    assert!((vp[0] - 1.03363).abs() < 1e-3);
    assert!((vp[5] - 2.41421).abs() < 1e-3);
    assert!((pos[0] - (-1134.13)).abs() < 0.1);
    assert!((pos[1] - 238.99).abs() < 0.1);
    assert!((pos[2] - 1918.87).abs() < 0.1);
}

#[test]
fn t2_reproj_f64_static_is_identity_and_pan_gives_exact_mv() {
    let p: [f64; 16] = [
        1.358, 0.0, 0.0, 0.0, 0.0, 2.41421, 0.0, 0.0, 0.0, 0.0, -1.00001, -0.200001, 0.0, 0.0,
        -1.0, 0.0,
    ];
    let yaw0 = 0.0f64;
    let make_vp = |yaw: f64| -> ([f64; 16], [f64; 3], [f64; 3]) {
        let (s, c) = yaw.sin_cos();
        let v = [
            c, 0.0, s, 0.0, 0.0, 1.0, 0.0, 0.0, -s, 0.0, c, 0.0, 0.0, 0.0, 0.0, 1.0,
        ];
        (
            rt_upscale::mul_4x4_f64(&p, &v),
            [0.0, 0.0, 0.0],
            [-s, 0.0, c],
        )
    };
    let mut st = PnT2State::default();
    let mut pc = [0u32; 32];
    let (vp0, pos0, fwd0) = make_vp(yaw0);
    // First frame forces reset.
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp0.as_ptr(),
                pos0.as_ptr(),
                fwd0.as_ptr(),
                0,
                0,
                800,
                450,
                1,
                0,
                1,
                0,
                pc.as_mut_ptr(),
            )
        },
        1
    );
    // Second frame static -> identity clipToPrevClip.
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp0.as_ptr(),
                pos0.as_ptr(),
                fwd0.as_ptr(),
                0,
                0,
                800,
                450,
                1,
                0,
                1,
                0,
                pc.as_mut_ptr(),
            )
        },
        0
    );
    for r in 0..4 {
        for c in 0..4 {
            let expected = if r == c { 1.0 } else { 0.0 };
            let got = f32::from_bits(pc[r * 4 + c]);
            assert!((got - expected).abs() < 1e-5, "c2p[{r}][{c}]={got}");
        }
    }
    // Third frame: 1 degree yaw pan -> reproject world point (0, 0, -10) and compare exact UV delta.
    let (vp1, pos1, fwd1) = make_vp(1.0f64.to_radians());
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp1.as_ptr(),
                pos1.as_ptr(),
                fwd1.as_ptr(),
                0,
                0,
                800,
                450,
                1,
                0,
                1,
                0,
                pc.as_mut_ptr(),
            )
        },
        0
    );
    let proj = |vp: &[f64; 16], pt: [f64; 4]| -> (f64, f64, f64) {
        let x = vp[0] * pt[0] + vp[1] * pt[1] + vp[2] * pt[2] + vp[3] * pt[3];
        let y = vp[4] * pt[0] + vp[5] * pt[1] + vp[6] * pt[2] + vp[7] * pt[3];
        let z = vp[8] * pt[0] + vp[9] * pt[1] + vp[10] * pt[2] + vp[11] * pt[3];
        let w = vp[12] * pt[0] + vp[13] * pt[1] + vp[14] * pt[2] + vp[15] * pt[3];
        (x / w, y / w, z / w)
    };
    let (nx0, ny0, _) = proj(&vp0, [0.0, 0.0, -10.0, 1.0]);
    let (nx1, ny1, nz1) = proj(&vp1, [0.0, 0.0, -10.0, 1.0]);
    let m = |r: usize, c: usize| f32::from_bits(pc[r * 4 + c]) as f64;
    let px = m(0, 0) * nx1 + m(0, 1) * ny1 + m(0, 2) * nz1 + m(0, 3);
    let py = m(1, 0) * nx1 + m(1, 1) * ny1 + m(1, 2) * nz1 + m(1, 3);
    let pw = m(3, 0) * nx1 + m(3, 1) * ny1 + m(3, 2) * nz1 + m(3, 3);
    assert!((px / pw - nx0).abs() < 1e-4);
    assert!((py / pw - ny0).abs() < 1e-4);
    assert_eq!(pc[24], 1.0f32.to_bits());
}

#[test]
fn t2_halton_jitter_stays_in_half_pixel_bounds() {
    let mut st = PnT2State::default();
    let (mut sx, mut sy) = (0.0f32, 0.0f32);
    for _ in 0..16 {
        unsafe { pn_upscale_t2_step_jitter(&mut st, true, 800, 450, 1920, 1080) };
        assert!(st.cur_jx >= -0.5 && st.cur_jx < 0.5);
        assert!(st.cur_jy >= -0.5 && st.cur_jy < 0.5);
        assert!(st.lod_bias < -1.0 && st.lod_bias > -1.5);
        sx += st.cur_jx;
        sy += st.cur_jy;
    }
    assert!((sx / 16.0).abs() < 0.15);
    assert!((sy / 16.0).abs() < 0.15);
    assert!((unsafe { pn_upscale_t2_lod_bias(&st, true) } - st.lod_bias).abs() < 1e-6);
    assert_eq!(unsafe { pn_upscale_t2_lod_bias(&st, false) }, 0.0);
    let mut d = PnT2State::default();
    assert!(unsafe { pn_upscale_t2_lod_bias(&d, true) } < -0.2);
    unsafe { pn_upscale_t2_step_jitter(&mut d, true, 1920, 1080, 1920, 1080) };
    assert!(d.jitter_on && d.cur_jx >= -0.5 && d.cur_jx < 0.5 && d.lod_bias == 0.0);
}

#[test]
fn t2_hook_priority_prefers_upscale_and_falls_back_to_dlaa() {
    // Upscale game (1280x720 -> 1920x1080): rejects 1:1, accepts upscale, tracks seen_upscale.
    let mut up = PnT2State::default();
    unsafe { pn_upscale_t2_step_jitter(&mut up, true, 1280, 720, 0, 0) };
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&up, 1280, 720, 1280, 720) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&up, 1280, 720, 1920, 1080) },
        1
    );
    unsafe { pn_upscale_t2_note_hooked(&mut up, 1280, 720, 1920, 1080) };
    assert!(up.seen_upscale);
    assert!((up.lod_bias - (-(1920.0f32 / 1280.0).log2())).abs() < 1e-4);
    unsafe { pn_upscale_t2_step_jitter(&mut up, true, 1280, 720, 0, 0) };
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&up, 1280, 720, 1280, 720) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&up, 1280, 720, 1920, 1080) },
        1
    );

    // 1:1 game (1600x900 -> 1600x900): rejects during 2-frame warmup, then falls back to DLAA.
    let mut dlaa = PnT2State::default();
    unsafe { pn_upscale_t2_step_jitter(&mut dlaa, true, 1600, 900, 0, 0) };
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&dlaa, 1600, 900, 1600, 900) },
        0
    );
    unsafe { pn_upscale_t2_step_jitter(&mut dlaa, true, 1600, 900, 0, 0) };
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&dlaa, 1600, 900, 1600, 900) },
        0
    );
    unsafe { pn_upscale_t2_step_jitter(&mut dlaa, true, 1600, 900, 0, 0) };
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&dlaa, 1600, 900, 1600, 900) },
        1
    );
    unsafe { pn_upscale_t2_note_hooked(&mut dlaa, 1600, 900, 1600, 900) };
    assert_eq!(dlaa.lod_bias, 0.0);
    assert_eq!(unsafe { pn_upscale_t2_lod_bias(&dlaa, true) }, 0.0);
    unsafe { pn_upscale_t2_step_jitter(&mut dlaa, true, 1600, 900, 0, 0) };
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&dlaa, 1600, 900, 1600, 900) },
        1
    );

    // DRS drop from 1920x1080 1:1 to 1600x900 resets warmup and prefers 1600x900 -> 1920x1080.
    let mut drs = PnT2State::default();
    unsafe {
        pn_upscale_t2_step_jitter(&mut drs, true, 1920, 1080, 0, 0);
        pn_upscale_t2_step_jitter(&mut drs, true, 1920, 1080, 0, 0);
        pn_upscale_t2_step_jitter(&mut drs, true, 1920, 1080, 0, 0);
        pn_upscale_t2_note_hooked(&mut drs, 1920, 1080, 1920, 1080);
        pn_upscale_t2_step_jitter(&mut drs, true, 1600, 900, 0, 0);
    }
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&drs, 1600, 900, 1600, 900) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&drs, 1600, 900, 1920, 1080) },
        1
    );
    unsafe { pn_upscale_t2_note_hooked(&mut drs, 1600, 900, 1920, 1080) };
    assert!((drs.lod_bias - (-(1920.0f32 / 1600.0).log2())).abs() < 1e-4);
}

#[test]
fn t2_target_height_and_dst_ratio() {
    // 0 = auto (capped at 1080p), 1 = native (0), 2 = match display, explicit clamped.
    assert_eq!(pn_upscale_t2_target_height(0, 0), 1080);
    assert_eq!(pn_upscale_t2_target_height(0, 720), 720);
    assert_eq!(pn_upscale_t2_target_height(0, 1080), 1080);
    assert_eq!(pn_upscale_t2_target_height(0, 1440), 1080);
    assert_eq!(pn_upscale_t2_target_height(1, 1440), 0);
    assert_eq!(pn_upscale_t2_target_height(2, 1440), 1440);
    assert_eq!(pn_upscale_t2_target_height(2, 2160), 2160);
    assert_eq!(pn_upscale_t2_target_height(2, 3200), 2160);
    assert_eq!(pn_upscale_t2_target_height(2, 480), 720);
    assert_eq!(pn_upscale_t2_target_height(1440, 1080), 1440);
    assert_eq!(pn_upscale_t2_target_height(3000, 1080), 2160);

    let (mut num, mut den) = (0u32, 0u32);
    // SMO 1600x900 -> 1080p (6/5)
    assert_eq!(
        unsafe { pn_upscale_t2_dst_ratio(1600, 900, 1080, 16384, &mut num, &mut den) },
        1
    );
    assert_eq!((num, den), (6, 5));
    // BotW 1920x1080 -> 1440p (4/3)
    assert_eq!(
        unsafe { pn_upscale_t2_dst_ratio(1920, 1080, 1440, 16384, &mut num, &mut den) },
        1
    );
    assert_eq!((num, den), (4, 3));
    // SMO 1600x900 -> 1440p (8/5)
    assert_eq!(
        unsafe { pn_upscale_t2_dst_ratio(1600, 900, 1440, 16384, &mut num, &mut den) },
        1
    );
    assert_eq!((num, den), (8, 5));
    // Already at or above target height -> disabled.
    assert_eq!(
        unsafe { pn_upscale_t2_dst_ratio(1920, 1080, 1080, 16384, &mut num, &mut den) },
        0
    );
    assert_eq!((num, den), (1, 1));
    // Exceeds max_dim -> disabled.
    assert_eq!(
        unsafe { pn_upscale_t2_dst_ratio(1920, 1080, 2160, 3000, &mut num, &mut den) },
        0
    );
    // Disabled target -> 0.
    assert_eq!(
        unsafe { pn_upscale_t2_dst_ratio(1600, 900, 0, 16384, &mut num, &mut den) },
        0
    );

    // Promoted 1:1 game (SMO 900p guest, 1080p promoted dst) must NOT latch seen_upscale.
    let mut promo = PnT2State::default();
    unsafe {
        pn_upscale_t2_step_jitter(&mut promo, true, 1600, 900, 0, 0);
        pn_upscale_t2_step_jitter(&mut promo, true, 1600, 900, 0, 0);
        pn_upscale_t2_step_jitter(&mut promo, true, 1600, 900, 0, 0);
        pn_upscale_t2_note_hooked_scaled(&mut promo, 1600, 900, 1600, 900, 1920, 1080);
    }
    assert!(!promo.seen_upscale);
    assert_eq!((promo.last_ow, promo.last_oh), (1920, 1080));
    assert!((promo.lod_bias - (-(1920.0f32 / 1600.0).log2())).abs() < 1e-4);
    assert_eq!(
        unsafe { pn_upscale_t2_should_hook(&promo, 1600, 900, 1600, 900) },
        1
    );
}

#[test]
fn gsr2_build_graph_selects_packed_and_skip_rcas() {
    let mut gi = PnGsr2Input {
        iw: 1280,
        ih: 720,
        ow: 1920,
        oh: 1080,
        sx: 0,
        sy: 0,
        mv_x: 1280.0,
        mv_y: 720.0,
        mv_sign: 1.0,
        jx: 0.0,
        jy: 0.0,
        reset: 0,
        ldr: 1,
        synth_dc: 0,
        yflip: 0,
        enc: 0,
        sharp: 0.15,
        tune_idx: -1,
        clarity: 2,
        ovr_vrej: f32::NAN,
        ovr_vlo: f32::NAN,
        ovr_vk: f32::NAN,
        ovr_sfcap: f32::NAN,
        ovr_mvnear: f32::NAN,
        ovr_boxmotw: f32::NAN,
        ovr_bsmov: f32::NAN,
        kfov: 1.0,
        minlerp: 0.3,
        hmin: 0.1,
    };
    let t2_pc = [0u32; 32];
    let mut g = PnGsr2Graph::default();
    assert_eq!(pn_upscale_check_packed(1, 0x1002, 0x4403), 1);
    assert_eq!(pn_upscale_check_packed(0, 0x1002, 0x4403), 0);
    assert_eq!(pn_upscale_check_packed(1, 0x0002, 0x4403), 0);
    assert_eq!(pn_upscale_check_packed(1, 0x1008, 0x4409), 0);

    unsafe { pn_upscale_gsr2_build_graph(&gi, t2_pc.as_ptr(), 3, 1.0, 1, 0, 0, 0, &mut g) };
    assert_eq!(g.n_pass, 3);
    assert_eq!(g.slot_fmt[3], 2);
    assert_eq!(g.slot_fmt[1], 3);
    assert_eq!(g.slot_fmt[4], 0);
    assert_eq!(g.slot_fmt[5], 0);
    assert_eq!(g.slot_fmt[6], 1);
    assert_eq!(g.slot_fmt[7], 0);
    assert_eq!(g.slot_fmt[8], 0);
    assert_eq!(g.pass[0].pipe, 8);
    assert_eq!(g.pass[1].pipe, 9);
    assert_eq!(g.pass[2].pipe, 10);
    assert_eq!(g.out_slot, 2);

    gi.sharp = 0.0;
    gi.reset = 1;
    unsafe { pn_upscale_gsr2_build_graph(&gi, t2_pc.as_ptr(), 3, 1.0, 1, 1, 0, 0, &mut g) };
    assert_eq!(g.n_pass, 2);
    assert_eq!(g.pass[0].pc[23], 1.0f32.to_bits());
    assert_eq!(g.pass[1].out_slot[1], 14);
    assert_eq!(g.out_slot, 14);
    assert_eq!(g.slot_fmt[1], 0);
    assert_eq!(g.slot_fmt[2], 0);

    gi.ldr = 0;
    unsafe { pn_upscale_gsr2_build_graph(&gi, core::ptr::null(), 3, 1.0, 1, 1, 0, 0, &mut g) };
    assert_eq!(g.n_pass, 4);
    assert_eq!(g.slot_fmt[3], 1);
    assert_eq!(g.slot_fmt[7], 1);
    assert_eq!(g.slot_fmt[8], 1);
    assert_eq!(g.pass[0].pipe, 4);
    assert_eq!(g.pass[2].pipe, 6);
    assert_eq!(g.pass[3].pipe, 2);

    unsafe { pn_upscale_gsr2_build_graph(&gi, core::ptr::null(), 2, 1.0, 1, 0, 0, 0, &mut g) };
    assert_eq!(g.n_pass, 3);
    assert_eq!(g.pass[0].pipe, 0);
    assert_eq!(g.pass[1].pipe, 1);
    assert_eq!(g.pass[2].pipe, 2);
    assert_eq!(g.slot_fmt[0], 1);
    assert_eq!(g.slot_fmt[1], 1);
    assert_eq!(g.slot_fmt[2], 1);
    assert_eq!(g.out_slot, 2);
}

fn write_mat4_le(buf: &mut [u8], off: usize, m: &[f64; 16], col_major: bool) {
    for r in 0..4 {
        for c in 0..4 {
            let v = if col_major {
                m[c * 4 + r]
            } else {
                m[r * 4 + c]
            } as f32;
            let idx = off + (r * 4 + c) * 4;
            buf[idx..idx + 4].copy_from_slice(&v.to_le_bytes());
        }
    }
}

fn write_mat3x4_le(buf: &mut [u8], off: usize, m: &[f64; 16]) {
    for (i, &val) in m.iter().enumerate().take(12) {
        let v = val as f32;
        let idx = off + i * 4;
        buf[idx..idx + 4].copy_from_slice(&v.to_le_bytes());
    }
}

#[test]
fn t2_scan_ubo_detects_col_major_view_proj_and_viewproj() {
    let p: [f64; 16] = [
        1.358, 0.0, 0.0, 0.0, 0.0, 2.41421, 0.0, 0.0, 0.0, 0.0, -1.00001, -0.200001, 0.0, 0.0,
        -1.0, 0.0,
    ];
    let yaw = 0.35f64;
    let (s, c) = yaw.sin_cos();
    let v: [f64; 16] = [
        c, 0.0, s, -12.5, 0.0, 1.0, 0.0, -4.0, -s, 0.0, c, -30.0, 0.0, 0.0, 0.0, 1.0,
    ];
    let vp_exp = rt_upscale::mul_4x4_f64(&p, &v);

    let mut bytes = [0u8; 256];
    write_mat4_le(&mut bytes, 0x00, &v, true);
    write_mat4_le(&mut bytes, 0x40, &p, true);
    write_mat4_le(&mut bytes, 0x80, &vp_exp, true);

    let mut vp = [0.0f64; 16];
    let mut pos = [0.0f64; 3];
    let mut fwd = [0.0f64; 3];
    let mut gl = -1;
    let conf = unsafe {
        pn_upscale_t2_scan_ubo(
            bytes.as_ptr(),
            bytes.len(),
            vp.as_mut_ptr(),
            pos.as_mut_ptr(),
            fwd.as_mut_ptr(),
            &mut gl,
        )
    };
    assert_eq!(conf, 2);
    assert_eq!(gl, 1);
    for i in 0..16 {
        assert!(
            (vp[i] - vp_exp[i]).abs() < 1e-3,
            "vp[{i}] got {} exp {}",
            vp[i],
            vp_exp[i]
        );
    }
    let exp_pos = [
        -(v[0] * v[3] + v[4] * v[7] + v[8] * v[11]),
        -(v[1] * v[3] + v[5] * v[7] + v[9] * v[11]),
        -(v[2] * v[3] + v[6] * v[7] + v[10] * v[11]),
    ];
    for i in 0..3 {
        assert!((pos[i] - exp_pos[i]).abs() < 1e-2);
        assert!((fwd[i] - v[8 + i]).abs() < 1e-3);
    }
}

#[test]
fn t2_scan_ubo_detects_ue4_large_ubo_reversed_z_jittered_without_view() {
    // Left-handed infinite reversed-Z projection (UE4 style, cm near plane = 10.0) with TAA jitter.
    let p: [f64; 16] = [
        1.2, 0.0, 0.0025, 0.0, 0.0, 2.1333, -0.0018, 0.0, 0.0, 0.0, 0.0, 10.0, 0.0, 0.0, 1.0, 0.0,
    ];
    let make_vp = |yaw: f64, tx: f64, ty: f64, tz: f64| -> ([f64; 16], [f64; 16]) {
        let (s, c) = yaw.sin_cos();
        let v = [
            c, 0.0, s, tx, 0.0, 1.0, 0.0, ty, -s, 0.0, c, tz, 0.0, 0.0, 0.0, 1.0,
        ];
        (rt_upscale::mul_4x4_f64(&p, &v), v)
    };
    let (vp_world, v_world) = make_vp(0.2, -500.0, -150.0, 200.0);
    // Camera-relative TranslatedWorldToClip has zero translation (pos == 0).
    let (vp_trans, _) = make_vp(0.2, 0.0, 0.0, 0.0);

    let mut bytes = [0u8; 1024];
    write_mat4_le(&mut bytes, 0x00, &vp_trans, false);
    write_mat4_le(&mut bytes, 0x40, &vp_world, false);
    write_mat4_le(&mut bytes, 0x200, &p, false); // offset > 256 bytes, no WorldToView stored

    let mut vp = [0.0f64; 16];
    let mut pos = [0.0f64; 3];
    let mut fwd = [0.0f64; 3];
    let mut gl = 1; // caller hint should be overridden to 0 for [0,1] reversed-Z
    let conf = unsafe {
        pn_upscale_t2_scan_ubo(
            bytes.as_ptr(),
            bytes.len(),
            vp.as_mut_ptr(),
            pos.as_mut_ptr(),
            fwd.as_mut_ptr(),
            &mut gl,
        )
    };
    assert_eq!(conf, 2, "expected Path B recovery from Proj + ViewProj");
    assert_eq!(gl, 0, "reversed-Z [0,1] must force gl_depth=0");
    // Must prefer WorldToClip (has_pos=true) over TranslatedWorldToClip (has_pos=false).
    let exp_pos = [
        -(v_world[0] * v_world[3] + v_world[4] * v_world[7] + v_world[8] * v_world[11]),
        -(v_world[1] * v_world[3] + v_world[5] * v_world[7] + v_world[9] * v_world[11]),
        -(v_world[2] * v_world[3] + v_world[6] * v_world[7] + v_world[10] * v_world[11]),
    ];
    assert!(
        pos[0].abs() > 100.0,
        "expected world-space camera pos, got {pos:?}"
    );
    for i in 0..3 {
        assert!((pos[i] - exp_pos[i]).abs() < 0.25);
        assert!((fwd[i] - v_world[8 + i]).abs() < 1e-3);
    }

    // Verify reprojection with gl_depth=0, rev_z=1 (static identity + 1-deg yaw pan).
    let mut st = PnT2State::default();
    let mut pc = [0u32; 32];
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp.as_ptr(),
                pos.as_ptr(),
                fwd.as_ptr(),
                0,
                0,
                1280,
                720,
                0,
                1,
                0,
                0,
                pc.as_mut_ptr(),
            )
        },
        1
    );
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp.as_ptr(),
                pos.as_ptr(),
                fwd.as_ptr(),
                0,
                0,
                1280,
                720,
                0,
                1,
                0,
                0,
                pc.as_mut_ptr(),
            )
        },
        0
    );
    for r in 0..4 {
        for c in 0..4 {
            let expected = if r == c { 1.0 } else { 0.0 };
            let got = f32::from_bits(pc[r * 4 + c]);
            assert!((got - expected).abs() < 1e-4, "c2p[{r}][{c}]={got}");
        }
    }

    let (vp1, _) = make_vp(0.2 + 1.0f64.to_radians(), -500.0, -150.0, 200.0);
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp1.as_ptr(),
                pos.as_ptr(),
                fwd.as_ptr(),
                0,
                0,
                1280,
                720,
                0,
                1,
                0,
                0,
                pc.as_mut_ptr(),
            )
        },
        0
    );
    let proj_pt = |mat: &[f64; 16], pt: [f64; 4]| -> (f64, f64, f64) {
        let x = mat[0] * pt[0] + mat[1] * pt[1] + mat[2] * pt[2] + mat[3] * pt[3];
        let y = mat[4] * pt[0] + mat[5] * pt[1] + mat[6] * pt[2] + mat[7] * pt[3];
        let z = mat[8] * pt[0] + mat[9] * pt[1] + mat[10] * pt[2] + mat[11] * pt[3];
        let w = mat[12] * pt[0] + mat[13] * pt[1] + mat[14] * pt[2] + mat[15] * pt[3];
        (x / w, y / w, z / w)
    };
    let (nx0, ny0, _) = proj_pt(&vp, [0.0, 150.0, 500.0, 1.0]);
    let (nx1, ny1, nz1) = proj_pt(&vp1, [0.0, 150.0, 500.0, 1.0]);
    let m = |r: usize, c: usize| f32::from_bits(pc[r * 4 + c]) as f64;
    let px = m(0, 0) * nx1 + m(0, 1) * ny1 + m(0, 2) * nz1 + m(0, 3);
    let py = m(1, 0) * nx1 + m(1, 1) * ny1 + m(1, 2) * nz1 + m(1, 3);
    let pw = m(3, 0) * nx1 + m(3, 1) * ny1 + m(3, 2) * nz1 + m(3, 3);
    assert!((px / pw - nx0).abs() < 1e-3);
    assert!((py / pw - ny0).abs() < 1e-3);
}

#[test]
fn t2_scan_ubo_compact_split_view_proj_preserves_caller_gl_depth() {
    let p: [f64; 16] = [
        1.358, 0.0, 0.0, 0.0, 0.0, 2.41421, 0.0, 0.0, 0.0, 0.0, -1.00001, -0.100001, 0.0, 0.0,
        -1.0, 0.0,
    ];
    let v: [f64; 16] = [
        1.0, 0.0, 0.0, -5.0, 0.0, 1.0, 0.0, -2.0, 0.0, 0.0, 1.0, -10.0, 0.0, 0.0, 0.0, 1.0,
    ];
    let mut bytes = [0u8; 128];
    write_mat3x4_le(&mut bytes, 0x00, &v);
    write_mat4_le(&mut bytes, 0x30, &p, false);

    let mut vp = [0.0f64; 16];
    let mut pos = [0.0f64; 3];
    let mut fwd = [0.0f64; 3];
    let mut gl = 0; // caller says Vulkan [0,1] standard-Z
    let conf = unsafe {
        pn_upscale_t2_scan_ubo(
            bytes.as_ptr(),
            bytes.len(),
            vp.as_mut_ptr(),
            pos.as_mut_ptr(),
            fwd.as_mut_ptr(),
            &mut gl,
        )
    };
    assert_eq!(conf, 1);
    assert_eq!(gl, 0, "caller [0,1] standard-Z hint must be preserved");
}

#[test]
fn live_i32_push_desc_and_reproj_cm_scale_threshold() {
    let live = rt_config::PnLiveControls::new();
    assert_eq!(
        unsafe { pn_upscale_live_i32(&live as *const _ as *const _, 5, -9) },
        -1
    );
    live.push_desc
        .store(0, core::sync::atomic::Ordering::Relaxed);
    assert_eq!(
        unsafe { pn_upscale_live_i32(&live as *const _ as *const _, 5, -9) },
        0
    );

    let vp: [f64; 16] = [
        1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, -1.0, -0.1, 0.0, 0.0, -1.0, 0.0,
    ];
    let fwd = [0.0f64, 0.0, 1.0];
    let mut st = PnT2State::default();
    let mut pc = [0u32; 32];
    let p0 = [0.0f64, 0.0, 0.0];
    let p50 = [50.0f64, 0.0, 0.0];
    let p200 = [200.0f64, 0.0, 0.0];
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp.as_ptr(),
                p0.as_ptr(),
                fwd.as_ptr(),
                16,
                8,
                1280,
                720,
                1,
                0,
                1,
                1_000_000_000,
                pc.as_mut_ptr(),
            )
        },
        1
    );
    assert_eq!(f32::from_bits(pc[26]), 16.0);
    assert_eq!(f32::from_bits(pc[27]), 8.0);
    // 50 units/frame (UE4 cm-scale walk/sprint) must NOT reset.
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp.as_ptr(),
                p50.as_ptr(),
                fwd.as_ptr(),
                16,
                8,
                1280,
                720,
                1,
                0,
                1,
                1_016_000_000,
                pc.as_mut_ptr(),
            )
        },
        0
    );
    // > 250 ms gap MUST reset stale history.
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp.as_ptr(),
                p50.as_ptr(),
                fwd.as_ptr(),
                16,
                8,
                1280,
                720,
                1,
                0,
                1,
                1_300_000_000,
                pc.as_mut_ptr(),
            )
        },
        1
    );
    // 150 units/frame (teleport/cut) MUST reset.
    assert_eq!(
        unsafe {
            pn_upscale_t2_reproj(
                &mut st,
                vp.as_ptr(),
                p200.as_ptr(),
                fwd.as_ptr(),
                16,
                8,
                1280,
                720,
                1,
                0,
                1,
                1_316_000_000,
                pc.as_mut_ptr(),
            )
        },
        1
    );
}

#[test]
fn t2_rect_clamps_handheld_and_drs_viewports() {
    let (mut x, mut y, mut w, mut h) = (-1, -1, -1, -1);
    let vp_hh = [0.0f32, 0.0, 1280.0, 720.0];
    assert_eq!(
        unsafe { pn_upscale_t2_rect(1920, 1080, vp_hh.as_ptr(), &mut x, &mut y, &mut w, &mut h) },
        1
    );
    assert_eq!((x, y, w, h), (0, 0, 1280, 720));

    // Negative-height / offset viewport clamped to texture bounds.
    let vp_drs = [80.0f32, 900.0, 1440.0, -810.0];
    assert_eq!(
        unsafe { pn_upscale_t2_rect(1600, 900, vp_drs.as_ptr(), &mut x, &mut y, &mut w, &mut h) },
        1
    );
    assert_eq!((x, y, w, h), (80, 90, 1440, 810));

    // Null viewport falls back to full texture.
    assert_eq!(
        unsafe { pn_upscale_t2_rect(1600, 900, core::ptr::null(), &mut x, &mut y, &mut w, &mut h) },
        1
    );
    assert_eq!((x, y, w, h), (0, 0, 1600, 900));

    // Tiny or portrait viewport rejected.
    let vp_small = [0.0f32, 0.0, 320.0, 180.0];
    assert_eq!(
        unsafe {
            pn_upscale_t2_rect(
                1920,
                1080,
                vp_small.as_ptr(),
                &mut x,
                &mut y,
                &mut w,
                &mut h,
            )
        },
        0
    );
    let vp_port = [0.0f32, 0.0, 600.0, 800.0];
    assert_eq!(
        unsafe { pn_upscale_t2_rect(1920, 1080, vp_port.as_ptr(), &mut x, &mut y, &mut w, &mut h) },
        0
    );
}

#[test]
fn t2_should_log_tracks_transitions_and_caps() {
    let mut st = PnT2State::default();
    assert_eq!(
        unsafe { pn_upscale_t2_should_log(&mut st, 1600, 900, 1920, 1080, 64, 64) },
        1
    );
    assert_eq!(
        unsafe { pn_upscale_t2_should_log(&mut st, 1600, 900, 1920, 1080, 64, 64) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_should_log(&mut st, 1280, 720, 1280, 720, 43, 43) },
        1
    );
    for i in 0..20 {
        let _ = unsafe { pn_upscale_t2_should_log(&mut st, 800 + i, 450, 1280, 720, 37, 37) };
    }
    assert_eq!(st.log_count, 16);
}

#[test]
fn t2_fmt_mode_classifies_ldr_and_hdr_upscales() {
    let mut cv = 0u32;
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(37, 37, 1280, 720, 1920, 1080, &mut cv) },
        1
    );
    assert_eq!(cv, 37);
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(64, 64, 1600, 900, 1600, 900, &mut cv) },
        1
    );
    assert_eq!(cv, 64);
    // Matching SRGB -> SRGB strips sRGB on sampled color view to avoid double-darkening.
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(43, 43, 1280, 720, 1280, 720, &mut cv) },
        1
    );
    assert_eq!(cv, 37);
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(50, 50, 1280, 720, 1920, 1080, &mut cv) },
        1
    );
    assert_eq!(cv, 44);
    // Mixed linear format-converting draws (e.g. BotW Handheld 64 -> 37) must be rejected.
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(64, 37, 1280, 720, 1280, 720, &mut cv) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(64, 37, 1280, 720, 1920, 1080, &mut cv) },
        0
    );
    // Mixed linear <-> sRGB rejected (never replace a gamma conversion pass).
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(64, 43, 1280, 720, 1920, 1080, &mut cv) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(43, 37, 1280, 720, 1920, 1080, &mut cv) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(122, 122, 1600, 896, 1920, 1080, &mut cv) },
        2
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(97, 97, 1280, 720, 1920, 1080, &mut cv) },
        2
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(122, 122, 1600, 900, 1600, 900, &mut cv) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(122, 37, 1280, 720, 1920, 1080, &mut cv) },
        0
    );
    assert_eq!(
        unsafe { pn_upscale_t2_fmt_mode(37, 123, 1280, 720, 1920, 1080, &mut cv) },
        0
    );
}

#[test]
fn t2_hdr_build_graph_uses_fp16_tonemap_and_rcas_itm() {
    let mut inp = PnGsr2Input {
        iw: 1600,
        ih: 896,
        ow: 1920,
        oh: 1080,
        sx: 0,
        sy: 0,
        mv_x: 1600.0,
        mv_y: 896.0,
        mv_sign: 1.0,
        jx: 0.0,
        jy: 0.0,
        reset: 0,
        ldr: 0,
        synth_dc: 0,
        yflip: 0,
        enc: 0,
        sharp: 0.0,
        tune_idx: -1,
        clarity: 2,
        ovr_vrej: f32::NAN,
        ovr_vlo: f32::NAN,
        ovr_vk: f32::NAN,
        ovr_sfcap: f32::NAN,
        ovr_mvnear: f32::NAN,
        ovr_boxmotw: f32::NAN,
        ovr_bsmov: f32::NAN,
        kfov: 1.0,
        minlerp: 0.3,
        hmin: 0.1,
    };
    let t2_pc = [0u32; 32];
    let mut g = PnGsr2Graph::default();
    unsafe { pn_upscale_gsr2_build_graph(&inp, t2_pc.as_ptr(), 3, 0.0, 1, 1, 0, 0, &mut g) };
    assert_eq!(g.n_pass, 2);
    assert_eq!(g.pass[0].pipe, 7); // T2CONV (RGBA16F)
    assert_eq!(g.pass[0].pc[25], 1.0f32.to_bits()); // hdr_tm = 1
    assert_eq!(g.pass[1].pipe, 6); // GUP (RGBA16F, inline inverse tonemap)
    assert_eq!(g.pass[1].pc[14], 2); // tm = 2
    assert_eq!(g.slot_fmt[3], 1); // YCC = RGBA16F
    assert_eq!(g.slot_fmt[4], 0); // MDA0 unused
    assert_eq!(g.slot_fmt[5], 0); // MDA1 unused
    assert_eq!(g.slot_fmt[6], 1); // MDC = RGBA16F
    assert_eq!(g.slot_fmt[7], 0); // LUMA0 unused
    assert_eq!(g.slot_fmt[8], 0); // LUMA1 unused
    assert_eq!(g.slot_fmt[9], 1); // H0 = RGBA16F
    assert_eq!(g.out_slot, 1); // W_E

    inp.sharp = 0.15;
    unsafe { pn_upscale_gsr2_build_graph(&inp, t2_pc.as_ptr(), 3, 0.0, 1, 1, 0, 0, &mut g) };
    assert_eq!(g.n_pass, 3);
    assert_eq!(g.pass[1].pc[14], 1); // tm = 1 (RCAS undoes tonemap)
    assert_eq!(g.pass[2].pipe, 2); // RCAS (RGBA16F)
    assert_eq!(g.pass[2].pc[6], 1); // itm = 1
    assert_eq!(g.out_slot, 2); // W_R
}
