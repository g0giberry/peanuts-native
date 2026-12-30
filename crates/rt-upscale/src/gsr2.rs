// Peanuts Native - GSR 2 tune table and push-constant planner
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx

use core::ffi::{c_char, c_float, c_int};

#[derive(Debug, Clone, Copy)]
pub struct Gsr2Tune {
    pub name: &'static [u8], // NUL-terminated
    pub motw: f32,
    pub boxmotw: f32,
    pub hscale: f32,
    pub boxtol3: f32,
    pub mlo: f32,
    pub mhi: f32,
    pub hsmov: f32,
    pub afmot: f32,
    pub bsmov: f32,
    pub hcr: f32,
    pub sfcap: f32,
    pub vrej: f32,
    pub vlo: f32,
    pub vk: f32,
    pub mvnear: f32,
}

pub const G_CLARITY0: usize = 3;

pub const G_TUNES: [Gsr2Tune; 8] = [
    Gsr2Tune {
        name: b"m1\0",
        motw: 0.05,
        boxmotw: 0.12,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 2.0,
        mhi: 8.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 0.0,
        hcr: 2.0,
        sfcap: 20.0,
        vrej: 0.0,
        vlo: 0.0,
        vk: 0.0,
        mvnear: 0.0,
    },
    Gsr2Tune {
        name: b"r3\0",
        motw: 0.03,
        boxmotw: 0.02,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 0.0,
        mhi: 0.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 0.0,
        hcr: 0.0,
        sfcap: 20.0,
        vrej: 0.0,
        vlo: 0.0,
        vk: 0.0,
        mvnear: 0.0,
    },
    Gsr2Tune {
        name: b"up\0",
        motw: 0.05,
        boxmotw: 0.05,
        hscale: 1.0,
        boxtol3: 0.05,
        mlo: 0.0,
        mhi: 0.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 0.0,
        hcr: 0.0,
        sfcap: 20.0,
        vrej: 0.0,
        vlo: 0.0,
        vk: 0.0,
        mvnear: 0.0,
    },
    Gsr2Tune {
        name: b"c0\0",
        motw: 0.05,
        boxmotw: 0.15,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 2.0,
        mhi: 8.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 0.5,
        hcr: 2.0,
        sfcap: 12.0,
        vrej: 0.0,
        vlo: 0.0,
        vk: 0.0,
        mvnear: 1.0,
    },
    Gsr2Tune {
        name: b"c1\0",
        motw: 0.05,
        boxmotw: 0.20,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 2.0,
        mhi: 8.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 0.75,
        hcr: 2.0,
        sfcap: 8.0,
        vrej: 0.25,
        vlo: 0.5,
        vk: 1.0,
        mvnear: 1.0,
    },
    Gsr2Tune {
        name: b"m2\0",
        motw: 0.05,
        boxmotw: 0.30,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 2.0,
        mhi: 8.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 1.0,
        hcr: 2.0,
        sfcap: 4.0,
        vrej: 0.5,
        vlo: 0.5,
        vk: 1.0,
        mvnear: 1.0,
    },
    Gsr2Tune {
        name: b"c3\0",
        motw: 0.05,
        boxmotw: 0.50,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 2.0,
        mhi: 8.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 1.0,
        hcr: 2.0,
        sfcap: 2.0,
        vrej: 0.9,
        vlo: 0.5,
        vk: 1.0,
        mvnear: 1.0,
    },
    Gsr2Tune {
        name: b"c4\0",
        motw: 0.05,
        boxmotw: 0.50,
        hscale: 1.25,
        boxtol3: 0.03,
        mlo: 2.0,
        mhi: 8.0,
        hsmov: -1.0,
        afmot: 0.0,
        bsmov: 1.0,
        hcr: 2.0,
        sfcap: 2.0,
        vrej: 1.0,
        vlo: 0.75,
        vk: 0.75,
        mvnear: 1.0,
    },
];

/// Input parameters for building GSR 2 and RCAS 128-byte push-constant blocks.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct PnGsr2Input {
    pub iw: i32,
    pub ih: i32,
    pub ow: i32,
    pub oh: i32,
    pub sx: i32,
    pub sy: i32,
    pub mv_x: f32,
    pub mv_y: f32,
    pub mv_sign: f32,
    pub jx: f32,
    pub jy: f32,
    pub reset: i32,
    pub ldr: i32,
    pub synth_dc: i32,
    pub yflip: i32,
    pub enc: i32,
    pub sharp: f32,
    pub tune_idx: i32,
    pub clarity: i32,
    pub ovr_vrej: f32,
    pub ovr_vlo: f32,
    pub ovr_vk: f32,
    pub ovr_sfcap: f32,
    pub ovr_mvnear: f32,
    pub ovr_boxmotw: f32,
    pub ovr_bsmov: f32,
    pub kfov: f32,
    pub minlerp: f32,
    pub hmin: f32,
}

/// Pre-packed 128-byte push-constant blocks for GSR 2 convert/activate, upscale, and RCAS.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct PnGsr2Plan {
    pub tune_idx: i32,
    pub clarity: i32,
    pub pc_conv_act: [u32; 32],
    pub pc_up: [u32; 32],
    pub pc_rcas: [u32; 32],
    pub resolved: [f32; 7], // vrej, vlo, vk, sfcap, mvnear, boxmotw, bsmov
}

#[inline]
fn ovr(v: f32, o: f32) -> f32 {
    if o.is_nan() { v } else { o }
}

/// Resolve the active GSR 2 tune index from `tune_idx` (0..7) or `clarity` (0..4).
#[unsafe(no_mangle)]
pub extern "C" fn pn_upscale_gsr2_tune(tune_idx: c_int, clarity: c_int) -> c_int {
    let cl = clarity.clamp(0, 4) as usize;
    if tune_idx >= 0 && (tune_idx as usize) < G_TUNES.len() {
        tune_idx
    } else {
        (G_CLARITY0 + cl) as c_int
    }
}

/// Return the NUL-terminated name of GSR 2 tune `tune_idx`.
#[unsafe(no_mangle)]
pub extern "C" fn pn_upscale_gsr2_tune_name(tune_idx: c_int) -> *const c_char {
    let idx = if tune_idx >= 0 && (tune_idx as usize) < G_TUNES.len() {
        tune_idx as usize
    } else {
        G_CLARITY0 + 2
    };
    G_TUNES[idx].name.as_ptr() as *const c_char
}

/// Pack 128-byte push constants for `gsr2_convert`, `gsr2_activate`, `gsr2_upscale`, and `dlss_rcas`.
///
/// # Safety
/// `inp` and `out` must be valid, non-null pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_gsr2_params(inp: *const PnGsr2Input, out: *mut PnGsr2Plan) {
    if inp.is_null() || out.is_null() {
        return;
    }
    let i = unsafe { &*inp };
    let cl = i.clarity.clamp(0, 4);
    let ti = pn_upscale_gsr2_tune(i.tune_idx, cl);
    let t = G_TUNES[ti as usize];

    let vrej = ovr(t.vrej, i.ovr_vrej);
    let vlo = ovr(t.vlo, i.ovr_vlo);
    let vk = ovr(t.vk, i.ovr_vk);
    let sfcap = ovr(t.sfcap, i.ovr_sfcap);
    let mvnear = ovr(t.mvnear, i.ovr_mvnear);
    let boxmotw = ovr(t.boxmotw, i.ovr_boxmotw);
    let bsmov = ovr(t.bsmov, i.ovr_bsmov);

    let iw = i.iw.max(1) as f32;
    let ih = i.ih.max(1) as f32;
    let ow = i.ow.max(1) as f32;
    let oh = i.oh.max(1) as f32;
    let mvx = (if i.mv_x != 0.0 { i.mv_x } else { 1.0 }) / iw * i.mv_sign;
    let mvy = (if i.mv_y != 0.0 { i.mv_y } else { 1.0 }) / ih * i.mv_sign;
    let rst = if i.reset != 0 { 1.0f32 } else { 0.0f32 };

    let mut pc3 = [0u32; 32];
    pc3[0] = iw.to_bits();
    pc3[1] = ih.to_bits();
    pc3[2] = (1.0f32 / iw).to_bits();
    pc3[3] = (1.0f32 / ih).to_bits();
    pc3[4] = mvx.to_bits();
    pc3[5] = mvy.to_bits();
    pc3[6] = i.kfov.to_bits();
    pc3[7] = rst.to_bits();
    pc3[8] = i.sx as u32;
    pc3[9] = i.sy as u32;
    pc3[10] = vrej.to_bits();
    pc3[11] = vlo.to_bits();
    pc3[12] = vk.to_bits();
    pc3[13] = i.ldr as u32;
    pc3[14] = i.synth_dc as u32;
    pc3[15] = i.yflip as u32;
    pc3[16] = i.ih as u32;

    let area = (ow * oh) / (iw * ih);
    let sr = area * area * area;
    let hsmov = if t.hsmov < 0.0 { t.hscale } else { t.hsmov };
    let mrcp = if t.mhi > t.mlo {
        1.0f32 / (t.mhi - t.mlo)
    } else {
        0.0f32
    };
    let mut pc1 = [0u32; 32];
    pc1[0] = iw.to_bits();
    pc1[1] = ih.to_bits();
    pc1[2] = ow.to_bits();
    pc1[3] = oh.to_bits();
    pc1[4] = (1.0f32 / iw).to_bits();
    pc1[5] = (1.0f32 / ih).to_bits();
    pc1[6] = (1.0f32 / ow).to_bits();
    pc1[7] = (1.0f32 / oh).to_bits();
    pc1[8] = i.jx.to_bits();
    pc1[9] = i.jy.to_bits();
    pc1[10] = (ow / iw).to_bits();
    pc1[11] = sr.min(sfcap).to_bits();
    pc1[12] = i.minlerp.to_bits();
    pc1[13] = rst.to_bits();
    pc1[14] = if i.ldr != 0 { 0u32 } else { 1u32 };
    pc1[15] = 1u32;
    pc1[16] = i.hmin.to_bits();
    pc1[17] = t.motw.to_bits();
    pc1[18] = t.boxtol3.to_bits();
    pc1[19] = boxmotw.to_bits();
    pc1[20] = t.hscale.to_bits();
    pc1[21] = t.mlo.to_bits();
    pc1[22] = mrcp.to_bits();
    pc1[23] = hsmov.to_bits();
    pc1[24] = t.afmot.to_bits();
    pc1[25] = bsmov.to_bits();
    pc1[26] = t.hcr.to_bits();
    pc1[27] = mvnear.to_bits();

    let mut pr = [0u32; 32];
    pr[0] = i.sharp.clamp(0.0, 1.0).to_bits();
    pr[4] = i.ow as u32;
    pr[5] = i.oh as u32;
    pr[6] = if i.ldr != 0 { 0u32 } else { 1u32 };
    pr[7] = i.enc as u32;

    unsafe {
        *out = PnGsr2Plan {
            tune_idx: ti,
            clarity: cl,
            pc_conv_act: pc3,
            pc_up: pc1,
            pc_rcas: pr,
            resolved: [vrej, vlo, vk, sfcap, mvnear, boxmotw, bsmov],
        };
    }
}

/// Pack 128-byte push constants for `dlss_easu.comp` (FSR 1 with optional un-jitter).
///
/// # Safety
/// `out_pc` must point to writable storage for 32 `u32` words.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_fsr1_easu_pc(
    iw: c_int,
    ih: c_int,
    ow: c_int,
    oh: c_int,
    jx: c_float,
    jy: c_float,
    un: c_float,
    out_pc: *mut u32,
) {
    if out_pc.is_null() {
        return;
    }
    let fiw = iw.max(1) as f32;
    let fih = ih.max(1) as f32;
    let fow = ow.max(1) as f32;
    let foh = oh.max(1) as f32;
    let sxr = fiw / fow;
    let syr = fih / foh;
    let rw = 1.0f32 / fiw;
    let rh = 1.0f32 / fih;
    let easu = [
        sxr,
        syr,
        0.5 * sxr - 0.5 + jx * un,
        0.5 * syr - 0.5 + jy * un,
        rw,
        rh,
        rw,
        -rh,
        -rw,
        2.0 * rh,
        rw,
        2.0 * rh,
        0.0,
        4.0 * rh,
        0.0,
        0.0,
    ];
    let out = unsafe { core::slice::from_raw_parts_mut(out_pc, 32) };
    out.fill(0);
    for (k, v) in easu.iter().enumerate() {
        out[k] = v.to_bits();
    }
    out[16] = ow.max(0) as u32;
    out[17] = oh.max(0) as u32;
}

/// Read one live `rt-config` integer used by `vka_dlss.c` (`which`: 0=mode, 1=jx, 2=jy, 3=unjitter, 4=gpuprof, 5=push_desc, 6=tupscale_mode).
///
/// # Safety
/// When non-null, `live_ptr` must point to a valid `PnLiveControls`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_live_i32(
    live_ptr: *const core::ffi::c_void,
    which: c_int,
    def: c_int,
) -> c_int {
    if live_ptr.is_null() {
        return def;
    }
    use core::sync::atomic::Ordering::Relaxed;
    let l = unsafe { &*(live_ptr as *const rt_config::PnLiveControls) };
    match which {
        0 => l.dlss_mode.load(Relaxed),
        1 => l.upscale_debug_jx.load(Relaxed),
        2 => l.upscale_debug_jy.load(Relaxed),
        3 => l.upscale_debug_unjitter.load(Relaxed),
        4 => l.gpuprof_every.load(Relaxed),
        5 => l.push_desc.load(Relaxed),
        6 => l.tupscale_mode.load(Relaxed).clamp(0, 2),
        _ => def,
    }
}

/// Fill a `PnGsr2Input` from live `rt-config` atomics (`live_ptr` is `*const PnLiveControls`).
///
/// # Safety
/// `out` must be writable. When non-null, `live_ptr` must point to a valid `PnLiveControls`.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn pn_upscale_gsr2_fill_live(
    live_ptr: *const core::ffi::c_void,
    iw: c_int,
    ih: c_int,
    ow: c_int,
    oh: c_int,
    sx: c_int,
    sy: c_int,
    mv_x: c_float,
    mv_y: c_float,
    jx: c_float,
    jy: c_float,
    reset: c_int,
    ldr: c_int,
    synth_dc: c_int,
    yflip: c_int,
    enc: c_int,
    out: *mut PnGsr2Input,
) {
    if out.is_null() {
        return;
    }
    use core::sync::atomic::Ordering::Relaxed;
    let is_t2 = ldr != 0;
    let out_ldr = i32::from(ldr == 1);
    let (
        sharp_u,
        mv_sign,
        tune_idx,
        clarity,
        vrej,
        vlo,
        vk,
        sfcap,
        mvnear,
        boxmotw,
        bsmov,
        kfov,
        minlerp,
        hmin,
    ) = if !live_ptr.is_null() {
        let l = unsafe { &*(live_ptr as *const rt_config::PnLiveControls) };
        (
            if is_t2 {
                l.tupscale_sharp.load(Relaxed)
            } else {
                l.dlss_sharp.load(Relaxed)
            },
            l.upscale_debug_mv.load(Relaxed) as f32,
            l.gsr2_tune.load(Relaxed),
            l.gsr2_clarity.load(Relaxed) as c_int,
            f32::from_bits(l.gsr2_ovr_vrej_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_vlo_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_vk_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_sfcap_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_mvnear_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_boxmotw_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_bsmov_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_kfov_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_minlerp_bits.load(Relaxed)),
            f32::from_bits(l.gsr2_ovr_hmin_bits.load(Relaxed)),
        )
    } else {
        (
            if is_t2 { 0u32 } else { 15u32 },
            1.0f32,
            -1i32,
            2i32,
            f32::NAN,
            f32::NAN,
            f32::NAN,
            f32::NAN,
            f32::NAN,
            f32::NAN,
            f32::NAN,
            1.0f32,
            0.3f32,
            0.1f32,
        )
    };
    let sharp = (sharp_u.min(100) as f32) / 100.0;
    unsafe {
        *out = PnGsr2Input {
            iw,
            ih,
            ow,
            oh,
            sx,
            sy,
            mv_x,
            mv_y,
            mv_sign,
            jx,
            jy,
            reset,
            ldr: out_ldr,
            synth_dc,
            yflip,
            enc,
            sharp,
            tune_idx,
            clarity,
            ovr_vrej: vrej,
            ovr_vlo: vlo,
            ovr_vk: vk,
            ovr_sfcap: sfcap,
            ovr_mvnear: mvnear,
            ovr_boxmotw: boxmotw,
            ovr_bsmov: bsmov,
            kfov,
            minlerp,
            hmin,
        };
    }
}

/// Check Vulkan format feature flags for packed LDR Tier 2 buffers (`rgb10_a2` + `rgba8`).
#[unsafe(no_mangle)]
pub extern "C" fn pn_upscale_check_packed(ext_fmt: c_int, f10: u32, f8: u32) -> c_int {
    const SAMPLED: u32 = 0x0001; // VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
    const STORAGE: u32 = 0x0002; // VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT
    const BLIT_SRC: u32 = 0x0400; // VK_FORMAT_FEATURE_BLIT_SRC_BIT
    const FILTER_LIN: u32 = 0x1000; // VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT
    const XFER_SRC: u32 = 0x4000; // VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
    const NEED10: u32 = STORAGE | FILTER_LIN;
    const NEED8: u32 = STORAGE | SAMPLED | XFER_SRC | BLIT_SRC;
    if ext_fmt != 0 && (f10 & NEED10) == NEED10 && (f8 & NEED8) == NEED8 {
        1
    } else {
        0
    }
}

/// One compute pass in a GSR 2 / FSR 1 / Tier 2 dispatch sequence.
/// Slot indices for `in_slot` / `out_slot`:
/// `0..=10` = `ctx->im[0..11]`, `11` = `cv`, `12` = `dv`, `13` = `mv`, `14` = `direct_dst`, `-1` = unused.
#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct PnGsr2Pass {
    pub pipe: i32,
    pub in_slot: [i32; 4],
    pub in_lin: [u8; 4],
    pub out_slot: [i32; 2],
    pub w: u32,
    pub h: u32,
    pub pc: [u32; 32],
}

/// Table-driven GSR 2 / FSR 1 / Tier 2 compute-graph plan (up to 4 passes).
/// `slot_fmt`: `0 = unused`, `1 = RGBA16F`, `2 = A2B10G10R10_UNORM_PACK32`, `3 = R8G8B8A8_UNORM`.
#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct PnGsr2Graph {
    pub n_pass: i32,
    pub out_slot: i32,
    pub next_m: i32,
    pub next_hc: i32,
    pub slot_w: [u32; 11],
    pub slot_h: [u32; 11],
    pub slot_fmt: [u8; 11],
    pub pass: [PnGsr2Pass; 4],
}

/// Build the FSR 1 (`mode == 2`) or GSR 2 / Tier 2 (`mode == 3`) dispatch plan.
///
/// Pipe indices match `vka_dlss.c`: `0=PREP, 1=EASU, 2=RCAS, 4=GCONV, 5=GACT, 6=GUP, 7=T2CONV, 8=T2CONV_P, 9=GUP_P, 10=RCAS8`.
///
/// # Safety
/// `gi` and `out` must be valid pointers. When non-null, `t2_pc` must point to 32 `u32` words.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn pn_upscale_gsr2_build_graph(
    gi: *const PnGsr2Input,
    t2_pc: *const u32,
    mode: c_int,
    unjitter: c_float,
    packed_ok: c_int,
    has_direct_dst: c_int,
    cur_m: c_int,
    cur_hc: c_int,
    out: *mut PnGsr2Graph,
) {
    if gi.is_null() || out.is_null() {
        return;
    }
    let inp = unsafe { &*gi };
    let mut pl = unsafe { core::mem::zeroed::<PnGsr2Plan>() };
    unsafe { pn_upscale_gsr2_params(gi, &mut pl) };

    const W_T: usize = 0;
    const W_E: usize = 1;
    const W_R: usize = 2;
    const W_YCC: usize = 3;
    const W_MDA0: usize = 4;
    const W_MDC: usize = 6;
    const W_LUMA0: usize = 7;
    const W_H0: usize = 9;
    const CV: i32 = 11;
    const DV: i32 = 12;
    const MV: i32 = 13;
    const DIRECT: i32 = 14;

    let iw = inp.iw.max(1) as u32;
    let ih = inp.ih.max(1) as u32;
    let ow = inp.ow.max(1) as u32;
    let oh = inp.oh.max(1) as u32;

    if mode == 2 {
        let mut g = PnGsr2Graph {
            n_pass: 3,
            out_slot: W_R as i32,
            next_m: cur_m,
            next_hc: cur_hc,
            ..PnGsr2Graph::default()
        };
        g.slot_w[W_T] = iw;
        g.slot_h[W_T] = ih;
        g.slot_fmt[W_T] = 1;
        g.slot_w[W_E] = ow;
        g.slot_h[W_E] = oh;
        g.slot_fmt[W_E] = 1;
        g.slot_w[W_R] = ow;
        g.slot_h[W_R] = oh;
        g.slot_fmt[W_R] = 1;

        let mut pp = [0u32; 32];
        pp[0] = inp.iw as u32;
        pp[1] = inp.ih as u32;
        pp[2] = inp.sx as u32;
        pp[3] = inp.sy as u32;
        pp[4] = 1;
        let mut pe = [0u32; 32];
        unsafe {
            pn_upscale_fsr1_easu_pc(
                inp.iw,
                inp.ih,
                inp.ow,
                inp.oh,
                inp.jx,
                inp.jy,
                unjitter,
                pe.as_mut_ptr(),
            );
        }
        g.pass[0] = PnGsr2Pass {
            pipe: 0,
            in_slot: [CV, -1, -1, -1],
            in_lin: [0; 4],
            out_slot: [W_T as i32, -1],
            w: iw,
            h: ih,
            pc: pp,
        };
        g.pass[1] = PnGsr2Pass {
            pipe: 1,
            in_slot: [W_T as i32, -1, -1, -1],
            in_lin: [1, 0, 0, 0],
            out_slot: [W_E as i32, -1],
            w: ow,
            h: oh,
            pc: pe,
        };
        g.pass[2] = PnGsr2Pass {
            pipe: 2,
            in_slot: [W_E as i32, -1, -1, -1],
            in_lin: [0; 4],
            out_slot: [W_R as i32, -1],
            w: ow,
            h: oh,
            pc: pl.pc_rcas,
        };
        unsafe { *out = g };
        return;
    }

    let is_t2 = !t2_pc.is_null();
    let packed = inp.ldr != 0 && packed_ok != 0 && is_t2;
    let skip_rcas = if is_t2 {
        inp.sharp <= 0.0 && inp.enc == 0
    } else {
        packed && inp.sharp <= 0.0 && inp.enc == 0
    };
    let direct = has_direct_dst != 0 && packed;
    let yf = if packed { 2u8 } else { 1u8 };
    let of = if packed { 3u8 } else { 1u8 };

    let m = (cur_m & 1) ^ 1;
    let m_prev = cur_m & 1;
    let hc = cur_hc & 1;
    let hc_next = hc ^ 1;

    let mut g = PnGsr2Graph {
        n_pass: if is_t2 {
            if skip_rcas { 2 } else { 3 }
        } else if skip_rcas {
            3
        } else {
            4
        },
        out_slot: if direct {
            DIRECT
        } else if skip_rcas {
            W_E as i32
        } else {
            W_R as i32
        },
        next_m: m,
        next_hc: hc_next,
        ..PnGsr2Graph::default()
    };

    if is_t2 {
        g.slot_w[W_YCC] = iw;
        g.slot_h[W_YCC] = ih;
        g.slot_fmt[W_YCC] = yf;
        g.slot_w[W_MDC] = iw;
        g.slot_h[W_MDC] = ih;
        g.slot_fmt[W_MDC] = 1;
    } else {
        for idx in [W_YCC, W_MDA0, W_MDA0 + 1, W_MDC, W_LUMA0, W_LUMA0 + 1] {
            g.slot_w[idx] = iw;
            g.slot_h[idx] = ih;
            g.slot_fmt[idx] = if idx == W_YCC { yf } else { 1 };
        }
    }
    for idx in [W_H0, W_H0 + 1] {
        g.slot_w[idx] = ow;
        g.slot_h[idx] = oh;
        g.slot_fmt[idx] = yf;
    }
    if !direct || !skip_rcas {
        g.slot_w[W_E] = ow;
        g.slot_h[W_E] = oh;
        g.slot_fmt[W_E] = of;
    }
    if !skip_rcas && !direct {
        g.slot_w[W_R] = ow;
        g.slot_h[W_R] = oh;
        g.slot_fmt[W_R] = of;
    }

    if is_t2 {
        let mut pc = [0u32; 32];
        unsafe { core::ptr::copy_nonoverlapping(t2_pc, pc.as_mut_ptr(), 32) };
        if inp.reset != 0 {
            pc[23] = 1.0f32.to_bits();
        }
        pc[25] = if inp.ldr == 0 { 1.0f32.to_bits() } else { 0u32 };
        if inp.ldr == 0 && skip_rcas {
            pl.pc_up[14] = 2u32;
        }
        g.pass[0] = PnGsr2Pass {
            pipe: if packed { 8 } else { 7 },
            in_slot: [DV, CV, -1, -1],
            in_lin: [0; 4],
            out_slot: [W_YCC as i32, W_MDC as i32],
            w: iw,
            h: ih,
            pc,
        };
        g.pass[1] = PnGsr2Pass {
            pipe: if packed { 9 } else { 6 },
            in_slot: [W_H0 as i32 + hc, W_MDC as i32, W_YCC as i32, W_YCC as i32],
            in_lin: [1, 0, 0, 0],
            out_slot: [
                W_H0 as i32 + hc_next,
                if skip_rcas && direct {
                    DIRECT
                } else {
                    W_E as i32
                },
            ],
            w: ow,
            h: oh,
            pc: pl.pc_up,
        };
        if !skip_rcas {
            g.pass[2] = PnGsr2Pass {
                pipe: if packed { 10 } else { 2 },
                in_slot: [W_E as i32, -1, -1, -1],
                in_lin: [0; 4],
                out_slot: [if direct { DIRECT } else { W_R as i32 }, -1],
                w: ow,
                h: oh,
                pc: pl.pc_rcas,
            };
        }
    } else {
        g.pass[0] = PnGsr2Pass {
            pipe: 4,
            in_slot: [DV, CV, MV, DV],
            in_lin: [0; 4],
            out_slot: [W_YCC as i32, W_MDA0 as i32 + m],
            w: iw,
            h: ih,
            pc: pl.pc_conv_act,
        };
        g.pass[1] = PnGsr2Pass {
            pipe: 5,
            in_slot: [
                W_LUMA0 as i32 + m_prev,
                W_MDA0 as i32 + m,
                W_YCC as i32,
                W_MDA0 as i32 + m_prev,
            ],
            in_lin: [0; 4],
            out_slot: [W_MDC as i32, W_LUMA0 as i32 + m],
            w: iw,
            h: ih,
            pc: pl.pc_conv_act,
        };
        g.pass[2] = PnGsr2Pass {
            pipe: 6,
            in_slot: [W_H0 as i32 + hc, W_MDC as i32, W_YCC as i32, W_YCC as i32],
            in_lin: [1, 1, 0, 0],
            out_slot: [W_H0 as i32 + hc_next, W_E as i32],
            w: ow,
            h: oh,
            pc: pl.pc_up,
        };
        if !skip_rcas {
            g.pass[3] = PnGsr2Pass {
                pipe: 2,
                in_slot: [W_E as i32, -1, -1, -1],
                in_lin: [0; 4],
                out_slot: [if direct { DIRECT } else { W_R as i32 }, -1],
                w: ow,
                h: oh,
                pc: pl.pc_rcas,
            };
        }
    }

    unsafe { *out = g };
}
