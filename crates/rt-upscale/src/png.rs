// Peanuts Native - PNG writer for pre-scale screenshots and post-upscale burst captures
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx

use core::ffi::{CStr, c_char, c_int};
use std::fs::File;
use std::io::Write;
use std::path::Path;
use std::sync::Mutex;

struct BurstState {
    rem: i32,
    next_seq: i32,
    prefix: String,
}

static BURST_STATE: Mutex<BurstState> = Mutex::new(BurstState {
    rem: 0,
    next_seq: 0,
    prefix: String::new(),
});

/// Arm a post-upscale N-frame burst capture from a `DM_CTL` `"burst"` argument string.
///
/// Format: optional `<n> [prefix]`, where `n` defaults to 16 and clamps to `1..=60`.
/// Returns the armed frame count.
///
/// # Safety
/// `args` and `ctl_dir` may be null or valid NUL-terminated C strings.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_burst_arm(
    args: *const c_char,
    ctl_dir: *const c_char,
    frame: u64,
) -> c_int {
    let raw_args = if args.is_null() {
        ""
    } else {
        unsafe { CStr::from_ptr(args) }.to_str().unwrap_or("")
    };
    let dir = if ctl_dir.is_null() {
        "/data/local/tmp"
    } else {
        unsafe { CStr::from_ptr(ctl_dir) }
            .to_str()
            .unwrap_or("/data/local/tmp")
    };
    let mut parts = raw_args.split_whitespace();
    let n = parts
        .next()
        .and_then(|s| s.parse::<i32>().ok())
        .unwrap_or(16)
        .clamp(1, 60);
    let prefix = match parts.next() {
        Some(p) if !p.is_empty() => p.to_string(),
        _ => format!("{dir}/burst-{frame}"),
    };
    let mut st = BURST_STATE.lock().unwrap_or_else(|e| e.into_inner());
    st.rem = n;
    st.next_seq = 0;
    st.prefix = prefix;
    n
}

/// Reserve the next burst frame slot. Returns `1` and writes `*out_seq` when armed, else `0`.
///
/// # Safety
/// `out_seq` must be a valid writable pointer when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_burst_take(out_seq: *mut c_int) -> c_int {
    let mut st = BURST_STATE.lock().unwrap_or_else(|e| e.into_inner());
    if st.rem <= 0 {
        return 0;
    }
    let seq = st.next_seq;
    st.next_seq += 1;
    st.rem -= 1;
    if !out_seq.is_null() {
        unsafe { *out_seq = seq };
    }
    1
}

/// Format the output PNG path for burst frame `seq` into `out_path`.
///
/// # Safety
/// `out_path` must point to writable storage of `cap` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_burst_path(seq: c_int, out_path: *mut c_char, cap: usize) {
    if out_path.is_null() || cap == 0 {
        return;
    }
    let st = BURST_STATE.lock().unwrap_or_else(|e| e.into_inner());
    let path = format!("{}-{seq:02}.png", st.prefix);
    let bytes = path.as_bytes();
    let n = bytes.len().min(cap - 1);
    unsafe {
        core::ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, out_path, n);
        *out_path.add(n) = 0;
    }
}

const VK_FORMAT_R8G8B8A8_UNORM: i32 = 37;
const VK_FORMAT_R8G8B8A8_SRGB: i32 = 43;
const VK_FORMAT_B8G8R8A8_UNORM: i32 = 44;
const VK_FORMAT_B8G8R8A8_SRGB: i32 = 50;
const VK_FORMAT_A2B10G10R10_UNORM_PACK32: i32 = 64;
const VK_FORMAT_R16G16B16A16_SFLOAT: i32 = 97;

const VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR: u32 = 0x0000_0002;
const VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR: u32 = 0x0000_0004;
const VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR: u32 = 0x0000_0008;

fn write_chunk(out: &mut Vec<u8>, tag: &[u8; 4], data: &[u8]) {
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(tag);
    out.extend_from_slice(data);
    let mut h = crc32fast::Hasher::new();
    h.update(tag);
    h.update(data);
    out.extend_from_slice(&h.finalize().to_be_bytes());
}

fn encode_png_rgb(rgb: &[u8], w: u32, h: u32) -> Option<Vec<u8>> {
    let row = w as usize * 3;
    if rgb.len() < row.checked_mul(h as usize)? {
        return None;
    }
    let mut raw = Vec::with_capacity((row + 1) * h as usize);
    for y in 0..h as usize {
        raw.push(0);
        raw.extend_from_slice(&rgb[y * row..(y + 1) * row]);
    }
    let z = miniz_oxide::deflate::compress_to_vec_zlib(&raw, 3);
    let mut png = Vec::with_capacity(z.len() + 64);
    png.extend_from_slice(&[0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1a, b'\n']);
    let mut ihdr = [0u8; 13];
    ihdr[0..4].copy_from_slice(&w.to_be_bytes());
    ihdr[4..8].copy_from_slice(&h.to_be_bytes());
    ihdr[8] = 8;
    ihdr[9] = 2;
    write_chunk(&mut png, b"IHDR", &ihdr);
    write_chunk(&mut png, b"IDAT", &z);
    write_chunk(&mut png, b"IEND", &[]);
    Some(png)
}

fn write_file_bytes(path: &Path, bytes: &[u8]) -> bool {
    let Ok(mut f) = File::create(path) else {
        return false;
    };
    if f.write_all(bytes).is_err() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o644));
    }
    true
}

#[inline]
fn half8(h: u16) -> u8 {
    let e = (h >> 10) & 31;
    let m = h & 1023;
    if (h & 0x8000) != 0 {
        return 0;
    }
    let v = if e == 0 {
        m as f32 / 16_777_216.0
    } else if e == 31 {
        1.0
    } else {
        (1.0 + m as f32 / 1024.0) * (1u32 << e) as f32 / 32_768.0
    };
    if v.is_nan() || v <= 0.0 {
        return 0;
    }
    if v >= 1.0 {
        return 255;
    }
    (v.powf(1.0 / 2.2) * 255.0 + 0.5) as u8
}

/// Convert packed Vulkan image pixels (RGBA8, BGRA8, RGB10A2, RGBA16F) into an upright RGB8 PNG.
#[allow(clippy::too_many_arguments)]
pub fn write_png_pixels_to_path(
    path: &Path,
    pixels: &[u8],
    w: u32,
    h: u32,
    vk_fmt: i32,
    swap_rb: bool,
    flip_y: bool,
    pre_transform: u32,
) -> bool {
    if w == 0 || h == 0 {
        return false;
    }
    let bpp = match vk_fmt {
        VK_FORMAT_R8G8B8A8_UNORM
        | VK_FORMAT_R8G8B8A8_SRGB
        | VK_FORMAT_B8G8R8A8_UNORM
        | VK_FORMAT_B8G8R8A8_SRGB
        | VK_FORMAT_A2B10G10R10_UNORM_PACK32 => 4usize,
        VK_FORMAT_R16G16B16A16_SFLOAT => 8usize,
        _ => return false,
    };
    let need = (w as usize)
        .checked_mul(h as usize)
        .and_then(|n| n.checked_mul(bpp));
    if need.is_none_or(|n| pixels.len() < n) {
        return false;
    }

    let mut rgb = vec![0u8; w as usize * h as usize * 3];
    for y in 0..h as usize {
        let sy = if flip_y { h as usize - 1 - y } else { y };
        for x in 0..w as usize {
            let off = (sy * w as usize + x) * bpp;
            let (r, g, b) = if vk_fmt == VK_FORMAT_R16G16B16A16_SFLOAT {
                let r = half8(u16::from_le_bytes([pixels[off], pixels[off + 1]]));
                let g = half8(u16::from_le_bytes([pixels[off + 2], pixels[off + 3]]));
                let b = half8(u16::from_le_bytes([pixels[off + 4], pixels[off + 5]]));
                (r, g, b)
            } else if vk_fmt == VK_FORMAT_A2B10G10R10_UNORM_PACK32 {
                let p = u32::from_le_bytes([
                    pixels[off],
                    pixels[off + 1],
                    pixels[off + 2],
                    pixels[off + 3],
                ]);
                (
                    ((p & 1023) >> 2) as u8,
                    (((p >> 10) & 1023) >> 2) as u8,
                    (((p >> 20) & 1023) >> 2) as u8,
                )
            } else if vk_fmt == VK_FORMAT_B8G8R8A8_UNORM || vk_fmt == VK_FORMAT_B8G8R8A8_SRGB {
                (pixels[off + 2], pixels[off + 1], pixels[off])
            } else {
                (pixels[off], pixels[off + 1], pixels[off + 2])
            };
            let dst = (y * w as usize + x) * 3;
            rgb[dst] = if swap_rb { b } else { r };
            rgb[dst + 1] = g;
            rgb[dst + 2] = if swap_rb { r } else { b };
        }
    }

    let (ow, oh, upright) = match pre_transform {
        VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR => {
            let (nw, nh) = (h, w);
            let mut out = vec![0u8; nw as usize * nh as usize * 3];
            for dy in 0..nh as usize {
                for dx in 0..nw as usize {
                    // Inverse of ROTATE_90 viewport mapping in rot_copy: ul = py, vl = 1 - px.
                    let sx = w as usize - 1 - dy;
                    let sy = dx;
                    let s = (sy * w as usize + sx) * 3;
                    let d = (dy * nw as usize + dx) * 3;
                    out[d..d + 3].copy_from_slice(&rgb[s..s + 3]);
                }
            }
            (nw, nh, out)
        }
        VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR => {
            let (nw, nh) = (h, w);
            let mut out = vec![0u8; nw as usize * nh as usize * 3];
            for dy in 0..nh as usize {
                for dx in 0..nw as usize {
                    // Inverse of ROTATE_270 viewport mapping in rot_copy: ul = 1 - py, vl = px.
                    let sx = dy;
                    let sy = h as usize - 1 - dx;
                    let s = (sy * w as usize + sx) * 3;
                    let d = (dy * nw as usize + dx) * 3;
                    out[d..d + 3].copy_from_slice(&rgb[s..s + 3]);
                }
            }
            (nw, nh, out)
        }
        VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR => {
            let mut out = vec![0u8; w as usize * h as usize * 3];
            for dy in 0..h as usize {
                for dx in 0..w as usize {
                    let sx = w as usize - 1 - dx;
                    let sy = h as usize - 1 - dy;
                    let s = (sy * w as usize + sx) * 3;
                    let d = (dy * w as usize + dx) * 3;
                    out[d..d + 3].copy_from_slice(&rgb[s..s + 3]);
                }
            }
            (w, h, out)
        }
        _ => (w, h, rgb),
    };

    let Some(png) = encode_png_rgb(&upright, ow, oh) else {
        return false;
    };
    write_file_bytes(path, &png)
}

/// Write a tightly packed RGB8 image to `path` as a PNG. Returns `1` on success, `0` on failure.
///
/// # Safety
/// `path` must be a valid NUL-terminated C string; `rgb` must hold `w * h * 3` readable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_write_png_rgb(
    path: *const c_char,
    rgb: *const u8,
    w: c_int,
    h: c_int,
) -> c_int {
    if path.is_null() || rgb.is_null() || w <= 0 || h <= 0 {
        return 0;
    }
    let Ok(p) = unsafe { CStr::from_ptr(path) }.to_str() else {
        return 0;
    };
    let Some(len) = (w as usize)
        .checked_mul(h as usize)
        .and_then(|n| n.checked_mul(3))
    else {
        return 0;
    };
    let slice = unsafe { core::slice::from_raw_parts(rgb, len) };
    let Some(png) = encode_png_rgb(slice, w as u32, h as u32) else {
        return 0;
    };
    i32::from(write_file_bytes(Path::new(p), &png))
}

/// Convert packed Vulkan image bytes into an upright RGB8 PNG at `path`. Returns `1` on success.
///
/// # Safety
/// `path` must be a valid NUL-terminated C string; `pixels` must hold `w * h * bpp(vk_fmt)` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_write_png_pixels(
    path: *const c_char,
    pixels: *const u8,
    w: c_int,
    h: c_int,
    vk_fmt: c_int,
    swap_rb: c_int,
    flip_y: c_int,
    pre_transform: u32,
) -> c_int {
    if path.is_null() || pixels.is_null() || w <= 0 || h <= 0 {
        return 0;
    }
    let bpp = match vk_fmt {
        VK_FORMAT_R8G8B8A8_UNORM
        | VK_FORMAT_R8G8B8A8_SRGB
        | VK_FORMAT_B8G8R8A8_UNORM
        | VK_FORMAT_B8G8R8A8_SRGB
        | VK_FORMAT_A2B10G10R10_UNORM_PACK32 => 4usize,
        VK_FORMAT_R16G16B16A16_SFLOAT => 8usize,
        _ => return 0,
    };
    let Ok(p) = unsafe { CStr::from_ptr(path) }.to_str() else {
        return 0;
    };
    let Some(len) = (w as usize)
        .checked_mul(h as usize)
        .and_then(|n| n.checked_mul(bpp))
    else {
        return 0;
    };
    let slice = unsafe { core::slice::from_raw_parts(pixels, len) };
    i32::from(write_png_pixels_to_path(
        Path::new(p),
        slice,
        w as u32,
        h as u32,
        vk_fmt,
        swap_rb != 0,
        flip_y != 0,
        pre_transform,
    ))
}
