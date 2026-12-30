// Peanuts Native - present pre-rotation and letterbox transform math
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx

use core::ffi::{c_float, c_int};

const VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR: u32 = 0x0000_0002;
const VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR: u32 = 0x0000_0004;
const VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR: u32 = 0x0000_0008;

/// Compute the rotated viewport and UV-transform push constants for `rot_copy`.
///
/// # Safety
/// `out_vp4` must hold 4 floats `(x, y, width, height)` and `out_pc6` must hold 6 floats.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_rot_xform(
    pre: u32,
    ext_w: u32,
    ext_h: u32,
    dx: c_int,
    dy: c_int,
    dw: c_int,
    dh: c_int,
    im_w: u32,
    im_h: u32,
    cx: c_int,
    cy: c_int,
    cw: c_int,
    ch: c_int,
    origin_ll: c_int,
    out_vp4: *mut c_float,
    out_pc6: *mut c_float,
) {
    if out_vp4.is_null() || out_pc6.is_null() {
        return;
    }
    let w = ext_w as f32;
    let h = ext_h as f32;
    let (vx, vy, vw, vh, a, b, c, d, e, f) = match pre {
        VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR => (
            w - (dy + dh) as f32,
            dx as f32,
            dh as f32,
            dw as f32,
            0.0f32,
            1.0f32,
            -1.0f32,
            0.0f32,
            0.0f32,
            1.0f32,
        ),
        VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR => (
            dy as f32,
            h - (dx + dw) as f32,
            dh as f32,
            dw as f32,
            0.0f32,
            -1.0f32,
            1.0f32,
            0.0f32,
            1.0f32,
            0.0f32,
        ),
        VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR => (
            w - (dx + dw) as f32,
            h - (dy + dh) as f32,
            dw as f32,
            dh as f32,
            -1.0f32,
            0.0f32,
            0.0f32,
            -1.0f32,
            1.0f32,
            1.0f32,
        ),
        _ => (
            dx as f32, dy as f32, dw as f32, dh as f32, 1.0f32, 0.0f32, 0.0f32, 1.0f32, 0.0f32,
            0.0f32,
        ),
    };
    let tw = im_w.max(1) as f32;
    let th = im_h.max(1) as f32;
    let su = cw as f32 / tw;
    let mut sv = ch as f32 / th;
    let ou = cx as f32 / tw;
    let mut ov = cy as f32 / th;
    if origin_ll != 0 {
        sv = -sv;
        ov = (cy + ch) as f32 / th;
    }
    unsafe {
        let vp = core::slice::from_raw_parts_mut(out_vp4, 4);
        vp.copy_from_slice(&[vx, vy, vw, vh]);
        let pc = core::slice::from_raw_parts_mut(out_pc6, 6);
        pc.copy_from_slice(&[su * a, su * b, sv * c, sv * d, ou + su * e, ov + sv * f]);
    }
}

/// Compute the rotated viewport and integer pixel-inverse matrix for `letterbox_turn`.
///
/// # Safety
/// `out_vp4` must hold 4 floats `(x, y, width, height)` and `out_m6` must hold 6 ints.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_letterbox_turn(
    pre: u32,
    ext_w: u32,
    ext_h: u32,
    dx: c_int,
    dy: c_int,
    dw: c_int,
    dh: c_int,
    out_vp4: *mut c_float,
    out_m6: *mut c_int,
) {
    if out_vp4.is_null() || out_m6.is_null() {
        return;
    }
    let w = ext_w as i32;
    let h = ext_h as i32;
    let (vp, m) = match pre {
        VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR => (
            [(w - dy - dh) as f32, dx as f32, dh as f32, dw as f32],
            [0, -1, 1, 0, -dx, w - 1 - dy],
        ),
        VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR => (
            [dy as f32, (h - dx - dw) as f32, dh as f32, dw as f32],
            [0, 1, -1, 0, h - 1 - dx, -dy],
        ),
        VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR => (
            [
                (w - dx - dw) as f32,
                (h - dy - dh) as f32,
                dw as f32,
                dh as f32,
            ],
            [-1, 0, 0, -1, w - 1 - dx, h - 1 - dy],
        ),
        _ => (
            [dx as f32, dy as f32, dw as f32, dh as f32],
            [1, 0, 0, 1, -dx, -dy],
        ),
    };
    unsafe {
        core::slice::from_raw_parts_mut(out_vp4, 4).copy_from_slice(&vp);
        core::slice::from_raw_parts_mut(out_m6, 6).copy_from_slice(&m);
    }
}
