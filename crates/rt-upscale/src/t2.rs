// Peanuts Native - Tier 2 camera-UBO detector, f64 reprojection, and Halton jitter
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx

use core::ffi::c_int;

/// Persistent state for Tier 2 depth + camera-UBO reprojection and Halton(2, 3) jitter.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct PnT2State {
    pub prev_vp: [f64; 16],
    pub prev_pos: [f64; 3],
    pub prev_fwd: [f64; 3],
    pub has_prev: bool,
    pub jitter_on: bool,
    pub cur_jx: f32,
    pub cur_jy: f32,
    pub lod_bias: f32,
    pub last_iw: i32,
    pub last_ih: i32,
    pub last_ow: i32,
    pub last_oh: i32,
    pub seen_upscale: bool,
    pub missed_upscale_frames: u32,
    pub hooked_this_frame: bool,
    pub frame_idx: u64,
    pub last_ns: u64,
    pub log_sig: u64,
    pub log_count: u32,
}

impl Default for PnT2State {
    fn default() -> Self {
        Self {
            prev_vp: [0.0; 16],
            prev_pos: [0.0; 3],
            prev_fwd: [0.0; 3],
            has_prev: false,
            jitter_on: false,
            cur_jx: 0.0,
            cur_jy: 0.0,
            lod_bias: 0.0,
            last_iw: 0,
            last_ih: 0,
            last_ow: 0,
            last_oh: 0,
            seen_upscale: false,
            missed_upscale_frames: 0,
            hooked_this_frame: false,
            frame_idx: 0,
            last_ns: 0,
            log_sig: 0,
            log_count: 0,
        }
    }
}

#[inline]
fn read_f32_le(bytes: &[u8], off: usize) -> f64 {
    let arr = [bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]];
    f32::from_le_bytes(arr) as f64
}

#[inline]
fn read_mat4(bytes: &[u8], off: usize) -> [f64; 16] {
    let mut m = [0.0f64; 16];
    for (i, slot) in m.iter_mut().enumerate() {
        *slot = read_f32_le(bytes, off + i * 4);
    }
    m
}

#[inline]
fn read_mat3x4_as_4x4(bytes: &[u8], off: usize) -> [f64; 16] {
    let mut m = [0.0f64; 16];
    for (i, slot) in m.iter_mut().enumerate().take(12) {
        *slot = read_f32_le(bytes, off + i * 4);
    }
    m[15] = 1.0;
    m
}

/// Multiply two row-major 4x4 `f64` matrices (`a * b`).
pub fn mul_4x4_f64(a: &[f64; 16], b: &[f64; 16]) -> [f64; 16] {
    let mut out = [0.0f64; 16];
    for r in 0..4 {
        for c in 0..4 {
            out[r * 4 + c] = a[r * 4] * b[c]
                + a[r * 4 + 1] * b[4 + c]
                + a[r * 4 + 2] * b[8 + c]
                + a[r * 4 + 3] * b[12 + c];
        }
    }
    out
}

/// Invert a row-major 4x4 `f64` matrix using Gauss-Jordan elimination with partial pivoting.
pub fn inv_4x4_f64(m: &[f64; 16]) -> Option<[f64; 16]> {
    let mut a = [[0.0f64; 8]; 4];
    for r in 0..4 {
        for c in 0..4 {
            a[r][c] = m[r * 4 + c];
        }
        a[r][4 + r] = 1.0;
    }
    for col in 0..4 {
        let mut piv = col;
        let mut best = a[col][col].abs();
        for (r, row) in a.iter().enumerate().skip(col + 1) {
            let v = row[col].abs();
            if v > best {
                best = v;
                piv = r;
            }
        }
        if !best.is_finite() || best < 1.0e-12 {
            return None;
        }
        if piv != col {
            a.swap(piv, col);
        }
        let inv_diag = 1.0 / a[col][col];
        for v in &mut a[col] {
            *v *= inv_diag;
        }
        for r in 0..4 {
            if r == col {
                continue;
            }
            let f = a[r][col];
            if f == 0.0 {
                continue;
            }
            let piv_row = a[col];
            for (dst, &src) in a[r].iter_mut().zip(piv_row.iter()) {
                *dst -= f * src;
            }
        }
    }
    let mut out = [0.0f64; 16];
    for r in 0..4 {
        for c in 0..4 {
            let v = a[r][4 + c];
            if !v.is_finite() {
                return None;
            }
            out[r * 4 + c] = v;
        }
    }
    Some(out)
}

#[inline]
fn transpose_4x4(m: &[f64; 16]) -> [f64; 16] {
    let mut out = [0.0f64; 16];
    for r in 0..4 {
        for c in 0..4 {
            out[r * 4 + c] = m[c * 4 + r];
        }
    }
    out
}

fn is_perspective_proj(p: &[f64; 16]) -> bool {
    if p.iter().any(|v| !v.is_finite()) {
        return false;
    }
    let p00 = p[0].abs();
    let p11 = p[5].abs();
    if !(0.2..=10.0).contains(&p00) || !(0.2..=10.0).contains(&p11) {
        return false;
    }
    let aspect = p11 / p00;
    if !(1.0..=2.6).contains(&aspect) {
        return false;
    }
    let off = [p[1], p[3], p[4], p[7], p[8], p[9], p[12], p[13], p[15]];
    if off.iter().any(|v| v.abs() > 1.0e-3) {
        return false;
    }
    if p[2].abs() > 0.05 || p[6].abs() > 0.05 {
        return false;
    }
    (p[14].abs() - 1.0).abs() < 1.0e-3
        && p[10].abs() < 2.5
        && p[11].abs() > 1.0e-4
        && p[11].abs() < 5000.0
}

fn is_orthonormal_view_4x4(v: &[f64; 16]) -> bool {
    is_orthonormal_view_3x4(v)
        && v[12].abs() < 1.0e-2
        && v[13].abs() < 1.0e-2
        && v[14].abs() < 1.0e-2
        && (v[15] - 1.0).abs() < 1.0e-2
}

fn is_orthonormal_view_3x4(v: &[f64; 16]) -> bool {
    if v.iter().any(|x| !x.is_finite()) {
        return false;
    }
    let r0 = [v[0], v[1], v[2]];
    let r1 = [v[4], v[5], v[6]];
    let r2 = [v[8], v[9], v[10]];
    let n0 = (r0[0] * r0[0] + r0[1] * r0[1] + r0[2] * r0[2]).sqrt();
    let n1 = (r1[0] * r1[0] + r1[1] * r1[1] + r1[2] * r1[2]).sqrt();
    let n2 = (r2[0] * r2[0] + r2[1] * r2[1] + r2[2] * r2[2]).sqrt();
    if (n0 - 1.0).abs() > 1.0e-2 || (n1 - 1.0).abs() > 1.0e-2 || (n2 - 1.0).abs() > 1.0e-2 {
        return false;
    }
    let d01 = (r0[0] * r1[0] + r0[1] * r1[1] + r0[2] * r1[2]).abs();
    let d02 = (r0[0] * r2[0] + r0[1] * r2[1] + r0[2] * r2[2]).abs();
    let d12 = (r1[0] * r2[0] + r1[1] * r2[1] + r1[2] * r2[2]).abs();
    d01 < 1.0e-2 && d02 < 1.0e-2 && d12 < 1.0e-2
}

fn cam_pos_fwd(v: &[f64; 16]) -> ([f64; 3], [f64; 3]) {
    let tx = v[3];
    let ty = v[7];
    let tz = v[11];
    // For orthonormal View [R | t], camera world position is -R^T * t.
    let pos = [
        -(v[0] * tx + v[4] * ty + v[8] * tz),
        -(v[1] * tx + v[5] * ty + v[9] * tz),
        -(v[2] * tx + v[6] * ty + v[10] * tz),
    ];
    let fwd = [v[8], v[9], v[10]];
    (pos, fwd)
}

fn max_abs_diff(a: &[f64; 16], b: &[f64; 16]) -> f64 {
    let mut best = 0.0f64;
    for i in 0..16 {
        let d = (a[i] - b[i]).abs();
        if d > best {
            best = d;
        }
    }
    best
}

/// Clamp a draw viewport `vp = [x, y, w, h]` into texture bounds `tw x th` for Tier 2.
///
/// Returns `1` when the resolved sub-rect is landscape and at least `400x225`, else `0`.
///
/// # Safety
/// `vp`, when non-null, must point to 4 readable `f32`s. Output pointers, when non-null,
/// must be writable for one `c_int`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_rect(
    tw: c_int,
    th: c_int,
    vp: *const f32,
    out_x: *mut c_int,
    out_y: *mut c_int,
    out_w: *mut c_int,
    out_h: *mut c_int,
) -> c_int {
    if tw <= 0 || th <= 0 {
        return 0;
    }
    let (mut x0, mut y0, mut x1, mut y1) = (0i32, 0i32, tw, th);
    if !vp.is_null() {
        let v = unsafe { core::slice::from_raw_parts(vp, 4) };
        if v.iter().all(|f| f.is_finite()) && v[2].abs() >= 1.0 && v[3].abs() >= 1.0 {
            x0 = v[0].min(v[0] + v[2]).round() as i32;
            y0 = v[1].min(v[1] + v[3]).round() as i32;
            x1 = v[0].max(v[0] + v[2]).round() as i32;
            y1 = v[1].max(v[1] + v[3]).round() as i32;
            x0 = x0.clamp(0, tw);
            x1 = x1.clamp(0, tw);
            y0 = y0.clamp(0, th);
            y1 = y1.clamp(0, th);
        }
    }
    let w = x1 - x0;
    let h = y1 - y0;
    if !out_x.is_null() {
        unsafe { *out_x = x0 };
    }
    if !out_y.is_null() {
        unsafe { *out_y = y0 };
    }
    if !out_w.is_null() {
        unsafe { *out_w = w };
    }
    if !out_h.is_null() {
        unsafe { *out_h = h };
    }
    if w >= 400 && h >= 225 && w > h { 1 } else { 0 }
}

/// Classify a `(src_vk_fmt, dst_vk_fmt)` pair for Tier 2 upscaling and resolve the
/// color view format to sample (`out_cv_fmt`, stripping sRGB on matching `SRGB -> SRGB`
/// pairs so `texelFetch` reads encoded sRGB bytes without double-darkening).
///
/// Returns `1` for LDR pairs (upscale or `1:1` DLAA, packed LDR path),
/// `2` for matching floating-point HDR pairs on true upscales (`dw > iw || dh > ih`),
/// or `0` to reject mixed HDR/LDR, mixed linear/sRGB, and `1:1` HDR passes.
///
/// # Safety
/// `out_cv_fmt`, when non-null, must be writable for one `u32`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_fmt_mode(
    src_vk_fmt: u32,
    dst_vk_fmt: u32,
    iw: c_int,
    ih: c_int,
    dw: c_int,
    dh: c_int,
    out_cv_fmt: *mut u32,
) -> c_int {
    let is_hdr = |f: u32| matches!(f, 76 | 83 | 90 | 97 | 98 | 100 | 103 | 109 | 122 | 123);
    if src_vk_fmt == 0 || src_vk_fmt != dst_vk_fmt {
        return 0;
    }
    let sh = is_hdr(src_vk_fmt);
    let mode = if !sh {
        1
    } else if dw > iw || dh > ih {
        2
    } else {
        0
    };
    if mode > 0 && !out_cv_fmt.is_null() {
        let cv = match src_vk_fmt {
            43 => 37,
            50 => 44,
            other => other,
        };
        unsafe { *out_cv_fmt = cv };
    }
    mode
}

/// Return `1` when Tier 2 should log a new `(iw, ih, dw, dh, sfmt, dfmt)` hook signature.
///
/// Caps total transition logs per run at `16` to keep Docked/Handheld/DRS logs clean.
///
/// # Safety
/// `st` must be a valid writable pointer to `PnT2State`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_should_log(
    st: *mut PnT2State,
    iw: c_int,
    ih: c_int,
    dw: c_int,
    dh: c_int,
    sfmt: u32,
    dfmt: u32,
) -> c_int {
    if st.is_null() {
        return 0;
    }
    let s = unsafe { &mut *st };
    let mut sig = (iw as u64).wrapping_mul(0x9e37_79b9_7f4a_7c15);
    sig ^= (ih as u64).wrapping_mul(0xbf58_476d_1ce4_e5b9);
    sig ^= (dw as u64).wrapping_mul(0x94d0_49bb_1331_11eb);
    sig ^= (dh as u64).rotate_left(17);
    sig ^= (sfmt as u64) << 32 | (dfmt as u64);
    if sig != s.log_sig && s.log_count < 16 {
        s.log_sig = sig;
        s.log_count += 1;
        1
    } else {
        0
    }
}

/// Scan a vertex UBO (first 2048 bytes) for a row-major or column-major camera block
/// containing a perspective `Proj` (4x4) paired with either an orthonormal `View` (3x4/4x4)
/// or a matching `ViewProj` (4x4, recovering `View = inv(Proj) * ViewProj`).
///
/// Returns confidence: `0` = not found, `1` = valid `(View, Proj)` pair,
/// `2` = `(View, Proj)` pair verified against a matching `ViewProj` (4x4) or recovered from
/// `(Proj, ViewProj)`.
///
/// # Safety
/// `bytes` must be readable for `len` bytes. When non-null, `out_vp` must hold 16 `f64`s,
/// `out_pos` and `out_fwd` must hold 3 `f64`s, and `out_gl_depth` must hold 1 `c_int`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_scan_ubo(
    bytes: *const u8,
    len: usize,
    out_vp: *mut f64,
    out_pos: *mut f64,
    out_fwd: *mut f64,
    out_gl_depth: *mut c_int,
) -> c_int {
    if bytes.is_null() || len < 112 || out_vp.is_null() {
        return 0;
    }
    let cap = len.min(2048);
    let data = unsafe { core::slice::from_raw_parts(bytes, cap) };

    let mut best_conf: c_int = 0;
    let mut best_has_pos = false;
    let mut best_p = [0.0f64; 16];
    let mut best_vp = [0.0f64; 16];
    let mut best_pos = [0.0f64; 3];
    let mut best_fwd = [0.0f64; 3];

    let read_m4 = |off: usize, col_major: bool| -> [f64; 16] {
        let m = read_mat4(data, off);
        if col_major { transpose_4x4(&m) } else { m }
    };

    let mut p_off = 0usize;
    while p_off + 64 <= cap {
        for col_major in [false, true] {
            // Fast 2-float pre-filter before loading all 16 elements.
            let m_probe = if col_major {
                read_f32_le(data, p_off + 44)
            } else {
                read_f32_le(data, p_off + 56)
            };
            if (m_probe.abs() - 1.0).abs() >= 1.0e-3
                || read_f32_le(data, p_off + 60).abs() >= 1.0e-3
            {
                continue;
            }
            let p = read_m4(p_off, col_major);
            if !is_perspective_proj(&p) {
                continue;
            }
            // Path A: explicit View + Proj, optionally confirmed by ViewProj.
            let v_size = if col_major { 64usize } else { 48usize };
            let mut v_off = 0usize;
            while v_off + v_size <= cap {
                if v_off + v_size <= p_off || v_off >= p_off + 64 {
                    let v = if col_major {
                        read_m4(v_off, true)
                    } else {
                        read_mat3x4_as_4x4(data, v_off)
                    };
                    let v_ok = if col_major {
                        is_orthonormal_view_4x4(&v)
                    } else {
                        is_orthonormal_view_3x4(&v)
                    };
                    if v_ok {
                        let vp = mul_4x4_f64(&p, &v);
                        let mut conf: c_int = 1;
                        let mut vp_off = 0usize;
                        while vp_off + 64 <= cap {
                            if vp_off != p_off {
                                // Allow slight f32 rounding on large translation terms.
                                let tol =
                                    0.05 + 1.0e-4 * vp[3].abs().max(vp[7].abs()).max(vp[11].abs());
                                if (read_f32_le(data, vp_off) - vp[0]).abs() < tol {
                                    let cand = read_m4(vp_off, col_major);
                                    if max_abs_diff(&vp, &cand) < tol {
                                        conf = 2;
                                        break;
                                    }
                                }
                            }
                            vp_off += 16;
                        }
                        let (pos, fwd) = cam_pos_fwd(&v);
                        let has_pos = pos[0] * pos[0] + pos[1] * pos[1] + pos[2] * pos[2] > 1.0e-4;
                        if (conf, has_pos) > (best_conf, best_has_pos) {
                            best_conf = conf;
                            best_has_pos = has_pos;
                            best_p = p;
                            best_vp = vp;
                            best_pos = pos;
                            best_fwd = fwd;
                            if best_conf == 2 && best_has_pos {
                                break;
                            }
                        }
                    }
                }
                v_off += 16;
            }
            if best_conf == 2 && best_has_pos {
                break;
            }
            // Path B: Proj + ViewProj (recovers View = inv(P) * VP for UE4 / split-View UBOs).
            if let Some(ip) = inv_4x4_f64(&p) {
                let mut vp_off = 0usize;
                while vp_off + 64 <= cap {
                    if vp_off != p_off {
                        let cand = read_m4(vp_off, col_major);
                        let v_rec = mul_4x4_f64(&ip, &cand);
                        if is_orthonormal_view_4x4(&v_rec) {
                            let (pos, fwd) = cam_pos_fwd(&v_rec);
                            let has_pos =
                                pos[0] * pos[0] + pos[1] * pos[1] + pos[2] * pos[2] > 1.0e-4;
                            if (2, has_pos) > (best_conf, best_has_pos) {
                                best_conf = 2;
                                best_has_pos = has_pos;
                                best_p = p;
                                best_vp = cand;
                                best_pos = pos;
                                best_fwd = fwd;
                                if best_has_pos {
                                    break;
                                }
                            }
                        }
                    }
                    vp_off += 16;
                }
            }
            if best_conf == 2 && best_has_pos {
                break;
            }
        }
        if best_conf == 2 && best_has_pos {
            break;
        }
        p_off += 16;
    }

    if best_conf > 0 {
        unsafe {
            core::ptr::copy_nonoverlapping(best_vp.as_ptr(), out_vp, 16);
            if !out_pos.is_null() {
                core::ptr::copy_nonoverlapping(best_pos.as_ptr(), out_pos, 3);
            }
            if !out_fwd.is_null() {
                core::ptr::copy_nonoverlapping(best_fwd.as_ptr(), out_fwd, 3);
            }
            if !out_gl_depth.is_null() {
                if best_p[10].abs() < 0.25 && best_p[11] > 0.0 {
                    *out_gl_depth = 0;
                } else if *out_gl_depth < 0 {
                    *out_gl_depth = if best_p[10] < -0.95 && best_p[11] < 0.0 {
                        1
                    } else {
                        0
                    };
                }
            }
        }
    }
    best_conf
}

fn halton(mut index: u64, base: u64) -> f64 {
    let mut f = 1.0;
    let mut r = 0.0;
    while index > 0 {
        f /= base as f64;
        r += f * (index % base) as f64;
        index /= base;
    }
    r
}

/// Advance the per-frame Halton(2, 3) sub-pixel jitter phase and compute negative mip LOD bias.
///
/// # Safety
/// `st` must be a valid writable pointer to `PnT2State`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_step_jitter(
    st: *mut PnT2State,
    jitter_on: bool,
    iw: c_int,
    ih: c_int,
    ow: c_int,
    oh: c_int,
) {
    if st.is_null() {
        return;
    }
    let s = unsafe { &mut *st };
    if s.frame_idx > 0 && !s.hooked_this_frame {
        s.missed_upscale_frames = s.missed_upscale_frames.saturating_add(1);
        if s.missed_upscale_frames >= 2 {
            s.seen_upscale = false;
        }
    }
    if s.last_ow > 0 && (iw < s.last_ow || ih < s.last_oh) {
        s.missed_upscale_frames = 0;
    }
    s.hooked_this_frame = false;
    s.frame_idx = s.frame_idx.wrapping_add(1);
    s.jitter_on = jitter_on;
    let ow_eff = if ow > 0 {
        ow
    } else if s.last_ow >= iw {
        s.last_ow
    } else {
        1920.max(iw)
    };
    let oh_eff = if oh > 0 {
        oh
    } else if s.last_oh >= ih {
        s.last_oh
    } else {
        1080.max(ih)
    };
    if jitter_on && iw > 0 && ih > 0 && ow_eff >= iw && oh_eff >= ih {
        let phase = (s.frame_idx % 16) + 1;
        s.cur_jx = (halton(phase, 2) - 0.5) as f32;
        s.cur_jy = (halton(phase, 3) - 0.5) as f32;
        let ratio = (ow_eff as f32) / (iw as f32);
        s.lod_bias = (-ratio.log2()).clamp(-2.0, 0.0);
    } else {
        s.cur_jx = 0.0;
        s.cur_jy = 0.0;
        s.lod_bias = 0.0;
    }
}

/// Return whether a fullscreen draw (`iw x ih -> dw x dh`) should be hooked by Tier 2.
///
/// Prefers actual upscale draws (`dw > iw || dh > ih`) whenever observed or during the
/// initial 2-frame warmup window, falling back to `1:1` DLAA only for games without an
/// internal upscale draw.
///
/// # Safety
/// When non-null, `st` must point to a valid `PnT2State`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_should_hook(
    st: *const PnT2State,
    iw: c_int,
    ih: c_int,
    dw: c_int,
    dh: c_int,
) -> c_int {
    if st.is_null() || iw <= 0 || ih <= 0 || dw < iw || dh < ih {
        return 0;
    }
    if dw > iw || dh > ih {
        return 1;
    }
    let s = unsafe { &*st };
    if !s.seen_upscale && s.missed_upscale_frames >= 2 {
        1
    } else {
        0
    }
}

fn gcd_u32(mut a: u32, mut b: u32) -> u32 {
    while b != 0 {
        let t = a % b;
        a = b;
        b = t;
    }
    a.max(1)
}

/// Resolve the target output height for Switch 1 Tier 2 selective-`dst` upscaling.
///
/// `res_setting`: `0` = auto (panel height capped at 1080p), `1` = game native (disabled, returns `0`),
/// `2` = match display (`panel_h` clamped to `720..=2160`), `720..=2160` = explicit height,
/// `> 2160` = clamped to `2160`.
#[unsafe(no_mangle)]
pub extern "C" fn pn_upscale_t2_target_height(res_setting: u32, panel_h: u32) -> u32 {
    match res_setting {
        1 => 0,
        0 => {
            if panel_h > 0 {
                panel_h.min(1080)
            } else {
                1080
            }
        }
        2 => {
            if panel_h > 0 {
                panel_h.clamp(720, 2160)
            } else {
                1080
            }
        }
        720..=2160 => res_setting,
        n if n > 2160 => 2160,
        _ => 0,
    }
}

/// Compute the reduced rational scale `out_num / out_den` to promote a `(guest_w, guest_h)`
/// destination target up to `target_h` (capped at `4x` and `max_dim`).
///
/// Returns `1` when promotion should be applied, or `0` (writing `1/1`) when disabled, invalid,
/// already at/above `target_h`, over `4x`, or over `max_dim`.
///
/// # Safety
/// `out_num` and `out_den`, when non-null, must be writable for one `u32`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_dst_ratio(
    guest_w: u32,
    guest_h: u32,
    target_h: u32,
    max_dim: u32,
    out_num: *mut u32,
    out_den: *mut u32,
) -> c_int {
    let write = |n: u32, d: u32| {
        if !out_num.is_null() {
            unsafe { *out_num = n };
        }
        if !out_den.is_null() {
            unsafe { *out_den = d };
        }
    };
    if target_h == 0 || guest_w < 400 || guest_h < 225 || guest_h >= target_h {
        write(1, 1);
        return 0;
    }
    if target_h > guest_h.saturating_mul(4) {
        write(1, 1);
        return 0;
    }
    let g = gcd_u32(target_h, guest_h);
    let num = target_h / g;
    let den = guest_h / g;
    if max_dim > 0 {
        let scaled_w = (u64::from(guest_w) * u64::from(num)) / u64::from(den);
        let scaled_h = (u64::from(guest_h) * u64::from(num)) / u64::from(den);
        if scaled_w > u64::from(max_dim) || scaled_h > u64::from(max_dim) {
            write(1, 1);
            return 0;
        }
    }
    write(num, den);
    1
}

/// Record a successful Tier 2 hook (`iw x ih -> ow x oh`) where the guest draw was `gdw x gdh`.
///
/// Only latches `seen_upscale` when the **guest** draw is an upscale (`gdw > iw || gdh > ih`),
/// so selectively promoted `1:1` games (e.g. SMO `900p -> 1080p`) do not lock out their other
/// swapchain buffers on subsequent frames.
///
/// # Safety
/// `st` must be a valid writable pointer to `PnT2State`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_note_hooked_scaled(
    st: *mut PnT2State,
    iw: c_int,
    ih: c_int,
    gdw: c_int,
    gdh: c_int,
    ow: c_int,
    oh: c_int,
) {
    if st.is_null() || iw <= 0 || ih <= 0 || ow < iw || oh < ih {
        return;
    }
    let s = unsafe { &mut *st };
    s.hooked_this_frame = true;
    s.last_ow = ow;
    s.last_oh = oh;
    if gdw > iw || gdh > ih {
        s.seen_upscale = true;
        s.missed_upscale_frames = 0;
    }
    s.lod_bias = if s.jitter_on {
        (-((ow as f32) / (iw as f32)).log2()).clamp(-2.0, 0.0)
    } else {
        0.0
    };
}

/// Record a successful Tier 2 hook (`iw x ih -> ow x oh`) for the current frame.
///
/// # Safety
/// `st` must be a valid writable pointer to `PnT2State`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_note_hooked(
    st: *mut PnT2State,
    iw: c_int,
    ih: c_int,
    ow: c_int,
    oh: c_int,
) {
    unsafe { pn_upscale_t2_note_hooked_scaled(st, iw, ih, ow, oh, ow, oh) };
}

/// Return the negative mip LOD bias for active Tier 2 jittering, falling back to a `1.5x`
/// (`-log2(1.5) ≈ -0.585`) boot default so samplers created during loading screens receive bias.
///
/// # Safety
/// When non-null, `st` must point to a valid `PnT2State`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_lod_bias(st: *const PnT2State, active: bool) -> f32 {
    if !active {
        return 0.0;
    }
    if !st.is_null() {
        let s = unsafe { &*st };
        if s.last_ow > 0 || s.lod_bias < -1.0e-4 {
            return s.lod_bias;
        }
    }
    (-1.5f32.log2()).clamp(-2.0, 0.0)
}

/// Compute `clipToPrevClip = prevVP * inv(curVP)` in `f64`, detect scene cuts, and pack
/// the 128-byte push-constant block for `tupscale_mv.comp`.
///
/// Returns `1` when temporal history must be reset, else `0`.
///
/// # Safety
/// `st`, `cur_vp` (16 `f64`s), `cur_pos` (3 `f64`s), `cur_fwd` (3 `f64`s), and
/// `out_pc` (32 `u32`s) must be valid pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_t2_reproj(
    st: *mut PnT2State,
    cur_vp: *const f64,
    cur_pos: *const f64,
    cur_fwd: *const f64,
    sx: c_int,
    sy: c_int,
    iw: c_int,
    ih: c_int,
    gl_depth: c_int,
    rev_z: c_int,
    yflip: c_int,
    now_ns: u64,
    out_pc: *mut u32,
) -> c_int {
    if st.is_null() || cur_vp.is_null() || out_pc.is_null() {
        return 1;
    }
    let s = unsafe { &mut *st };
    let vp_slice = unsafe { core::slice::from_raw_parts(cur_vp, 16) };
    let mut vp = [0.0f64; 16];
    vp.copy_from_slice(vp_slice);
    let pos = if !cur_pos.is_null() {
        let sl = unsafe { core::slice::from_raw_parts(cur_pos, 3) };
        [sl[0], sl[1], sl[2]]
    } else {
        [0.0; 3]
    };
    let fwd = if !cur_fwd.is_null() {
        let sl = unsafe { core::slice::from_raw_parts(cur_fwd, 3) };
        [sl[0], sl[1], sl[2]]
    } else {
        [0.0; 3]
    };

    let stale = now_ns > 0 && s.last_ns > 0 && now_ns.saturating_sub(s.last_ns) > 250_000_000;
    if now_ns > 0 {
        s.last_ns = now_ns;
    }
    let mut reset = !s.has_prev || stale || s.last_iw != iw || s.last_ih != ih;
    if !reset {
        let dx = pos[0] - s.prev_pos[0];
        let dy = pos[1] - s.prev_pos[1];
        let dz = pos[2] - s.prev_pos[2];
        let dist2 = dx * dx + dy * dy + dz * dz;
        let dot_f = fwd[0] * s.prev_fwd[0] + fwd[1] * s.prev_fwd[1] + fwd[2] * s.prev_fwd[2];
        if dist2 > 10_000.0 || dot_f < 0.70 {
            reset = true;
        }
    }

    let c2p = if !reset {
        match inv_4x4_f64(&vp) {
            Some(inv) => mul_4x4_f64(&s.prev_vp, &inv),
            None => {
                reset = true;
                [0.0; 16]
            }
        }
    } else {
        [0.0; 16]
    };

    let mut pc = [0u32; 32];
    for i in 0..16 {
        pc[i] = (c2p[i] as f32).to_bits();
    }
    pc[16] = iw as u32;
    pc[17] = ih as u32;
    pc[18] = if gl_depth != 0 { 1 } else { 0 };
    pc[19] = if rev_z != 0 { 1 } else { 0 };
    let jx_uv = if iw > 0 && s.jitter_on {
        s.cur_jx / (iw as f32)
    } else {
        0.0
    };
    let jy_uv = if ih > 0 && s.jitter_on {
        s.cur_jy / (ih as f32)
    } else {
        0.0
    };
    pc[20] = (if yflip != 0 { 1.0f32 } else { 0.0f32 }).to_bits();
    pc[21] = jx_uv.to_bits();
    pc[22] = jy_uv.to_bits();
    pc[23] = (if reset { 1.0f32 } else { 0.0f32 }).to_bits();
    pc[24] = 1.0f32.to_bits();
    pc[26] = (sx as f32).to_bits();
    pc[27] = (sy as f32).to_bits();

    unsafe { core::ptr::copy_nonoverlapping(pc.as_ptr(), out_pc, 32) };

    s.prev_vp = vp;
    s.prev_pos = pos;
    s.prev_fwd = fwd;
    s.has_prev = true;
    s.last_iw = iw;
    s.last_ih = ih;
    if reset { 1 } else { 0 }
}
