// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx
//! Resolution scale (`DM_RES_SCALE`; the images: `engine/gfx/vk_android/vka_resscale.inc`): the factor, the arithmetic of
//! scaled images and rectangles, and the shapes kept at 1x. What a shader module does with the scale is
//! `crates/rt-pso/src/res_scale.rs`. Both were `vka_resscale.h`.
//!
//! The factor is kept in quarters (2 = 0.5x, 3 = 0.75x, 4 = 1x: off, 5 = 1.25x, 6 = 1.5x, 8 = 2x) for `DM_RES_SCALE`,
//! or packed as `(num << 12) | den` (`q >= 0x1000`, 12-bit reduced numerator and denominator, `1..=4095`) for arbitrary
//! rational scales such as `6/5` (`1600x900 -> 1920x1080`) or `4/3` (`1080p -> 1440p`), so every size and rectangle is
//! integer arithmetic and the same on every device. A scaled image is the texture's size times the factor, rounded down,
//! at least 1 a side. A rectangle the game names in the texture's pixels (a scissor, a clear, a copy region, the present's
//! crop) becomes the image's pixels by rounding both of its edges down: two rectangles that touch still touch, with
//! neither a gap nor a doubled row between them, and one that covers the texture covers the image exactly.

use crate::image::PnTexImg;
use core::ffi::{c_char, c_int};

/// The factor's unit: quarters.
pub const PN_TEX_RS_ONE: u32 = 4;

const NVN_TEXTURE_TARGET_2D: i32 = 0x1;
const NVN_TEXTURE_FLAGS_VIDEO_DECODE: i32 = 0x2;
const NVN_TEXTURE_FLAGS_IMAGE: i32 = 0x4;
const NVN_TEXTURE_FLAGS_LINEAR: i32 = 0x10;
const NVN_TEXTURE_FLAGS_LINEAR_RENDER_TARGET: i32 = 0x40;
const VK_IMAGE_USAGE_STORAGE_BIT: u32 = 0x8;
const RATIONAL_MASK: u32 = 0xFFF;

fn gcd(mut a: u32, mut b: u32) -> u32 {
    while b != 0 {
        let t = a % b;
        a = b;
        b = t;
    }
    a.max(1)
}

/// Decodes `q` into `(num, den)`: legacy quarter-steps `q < 0x1000` decode as `(q, 4)`;
/// packed rationals `q >= 0x1000` decode as `((q >> 12) & 0xFFF, q & 0xFFF)`.
#[inline]
fn ratio(q: u32) -> (u32, u32) {
    if q < 0x1000 {
        (q.max(1), 4)
    } else {
        let num = (q >> 12) & RATIONAL_MASK;
        let den = q & RATIONAL_MASK;
        if num == 0 || den == 0 {
            (1, 1)
        } else {
            (num, den)
        }
    }
}

/// Packs an arbitrary rational scale `num / den` into the `u32` scale word (`<= 24` bits).
///
/// Returns [`PN_TEX_RS_ONE`] (`4`) when `num == 0`, `den == 0`, or `num == den`.
/// Reduced factors with `den == 4 && num <= 64` keep their legacy quarter encoding.
#[unsafe(no_mangle)]
pub extern "C" fn pn_tex_rs_pack(mut num: u32, mut den: u32) -> u32 {
    if num == 0 || den == 0 || num == den {
        return PN_TEX_RS_ONE;
    }
    let g = gcd(num, den);
    num /= g;
    den /= g;
    if den <= 4 && 4 % den == 0 {
        let q = num.saturating_mul(4 / den);
        if q <= 64 {
            return q;
        }
    }
    while num > RATIONAL_MASK || den > RATIONAL_MASK {
        num = (num >> 1).max(1);
        den = (den >> 1).max(1);
    }
    if num == den {
        return PN_TEX_RS_ONE;
    }
    (num << 12) | den
}

/// Returns the floating-point scale factor for `q` (`1.0` when `num == den`).
#[unsafe(no_mangle)]
pub extern "C" fn pn_tex_rs_float(q: u32) -> f32 {
    let (n, d) = ratio(q);
    if n == d { 1.0 } else { n as f32 / d as f32 }
}

unsafe extern "C" {
    fn strtod(s: *const c_char, end: *mut *mut c_char) -> f64;
}

/// `DM_RES_SCALE`'s value as quarters: one of the factors offered, else 1x (an unknown value changes nothing rather than
/// guessing).
///
/// # Safety
/// `s` must be null or a NUL-terminated string.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_tex_rs_parse(s: *const c_char) -> u32 {
    if s.is_null() {
        return PN_TEX_RS_ONE;
    }
    // SAFETY: a string per contract. (No number is 0, which is no factor either.)
    let v = 4.0 * unsafe { strtod(s, core::ptr::null_mut()) };
    let q = (v + 0.5) as u32;
    // (1.4 is not 1.5)
    if (v - f64::from(q)).abs() < 0.01 && matches!(q, 2 | 3 | 5 | 6 | 8) {
        q
    } else {
        PN_TEX_RS_ONE
    }
}

/// An image side of a texture side `v`: rounded down, at least 1.
#[unsafe(no_mangle)]
pub extern "C" fn pn_tex_rs_dim(v: u32, q: u32) -> u32 {
    let (n, d) = ratio(q);
    let r = (u64::from(v) * u64::from(n)) / u64::from(d);
    if r != 0 { r as u32 } else { 1 }
}

/// An edge at texture pixel `v` as the image's pixel: rounded down (toward minus infinity, for the negative origins a
/// scissor may have).
fn px(v: i64, q: u32) -> i64 {
    let (n, d) = ratio(q);
    v.wrapping_mul(i64::from(n)).div_euclid(i64::from(d))
}

/// The span `x0..x1` of texture pixels as image pixels: both edges rounded down. A span that was not empty keeps at least
/// one pixel (0.5x of a 1-pixel scissor).
fn span(x0: i64, x1: i64, q: u32) -> (i64, i64) {
    let (a, b) = (px(x0, q), px(x1, q));
    (
        a,
        if x1 > x0 && b <= a {
            a.wrapping_add(1)
        } else {
            b
        },
    )
}

/// The span `*x0..*x1` of texture pixels made image pixels: both edges rounded down, at least one pixel of a span that was
/// not empty.
///
/// # Safety
/// `x0` and `x1` must be valid for reads and writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_tex_rs_span(x0: *mut i64, x1: *mut i64, q: u32) {
    // SAFETY: valid per contract.
    unsafe { (*x0, *x1) = span(*x0, *x1, q) }
}

/// An offset and a size inside a texture side of `side` pixels (a copy or clear region) in image pixels, `None` when
/// nothing of it is inside. The result lies inside the image's side ([`pn_tex_rs_dim`]), so a region valid for the texture
/// is valid for the image. The region is cut to the texture before it is scaled: one that starts past the last pixel has
/// nothing inside (it was answered with the image's last pixel), and one that starts before pixel 0 keeps what it covers
/// (below 1x its span rounded to nothing).
fn region(off: i32, len: i32, side: u32, q: u32) -> Option<(i32, i32)> {
    if len <= 0 {
        return None;
    }
    let lim = i64::from(pn_tex_rs_dim(side, q));
    let a = i64::from(off).max(0);
    let b = (i64::from(off) + i64::from(len)).min(i64::from(side));
    if b <= a {
        return None;
    }
    let (mut a, mut b) = span(a, b, q);
    b = b.min(lim);
    if a >= lim {
        (a, b) = (lim - 1, lim); // the forced single pixel of a span at the texture's last pixel
    }
    Some((a as i32, b.wrapping_sub(a) as i32))
}

/// An offset and a size inside a texture side of `side` pixels made image pixels, cut to the texture: 1, or 0 with both as
/// they were when nothing of it is inside.
///
/// # Safety
/// `off` and `len` must be valid for reads and writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_tex_rs_region(
    off: *mut i32,
    len: *mut i32,
    side: u32,
    q: u32,
) -> c_int {
    // SAFETY: valid per contract.
    unsafe {
        let Some(r) = region(*off, *len, side, q) else {
            return 0;
        };
        (*off, *len) = r;
    }
    1
}

/// The bytes a scaled image takes for one that takes `bytes` at 1x (an estimate before it is made: the memory limit's
/// question).
#[unsafe(no_mangle)]
pub extern "C" fn pn_tex_rs_bytes(bytes: u64, q: u32) -> u64 {
    let (n, d) = ratio(q);
    let n128 = u128::from(n);
    let d128 = u128::from(d);
    ((u128::from(bytes) * n128 * n128) / (d128 * d128)) as u64
}

pub const PN_TEX_RS_DENY_MAX: usize = 256;

#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct PnTexRsShape {
    pub w: u32,
    pub h: u32,
    pub fmt: u32,
    pub flags: u32,
    pub why: u8,
}

/// Shapes that are not scaled again: a texture of this size, format and flags was scaled and then used in a way a scaled
/// image does not take (`vka_resscale.inc` `rs_set_locked`'s reasons), so the next image of that shape is made at 1x and
/// nothing changes scale back and forth. For the run. A full table denies nothing new (the images then keep changing when
/// the use comes again, each change logged). All zero is empty.
#[repr(C)]
pub struct PnTexRsDeny {
    pub n: u32,
    pub e: [PnTexRsShape; PN_TEX_RS_DENY_MAX],
}

impl PnTexRsDeny {
    fn has(&self, w: u32, h: u32, fmt: u32, flags: u32) -> bool {
        self.e
            .iter()
            .take(self.n as usize)
            .any(|e| e.w == w && e.h == h && e.fmt == fmt && e.flags == flags)
    }
}

/// Whether the shape is kept at 1x.
///
/// # Safety
/// `t` must point to a table nobody writes meanwhile.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_tex_rs_denied(
    t: *const PnTexRsDeny,
    w: u32,
    h: u32,
    fmt: u32,
    flags: u32,
) -> bool {
    // SAFETY: valid per contract.
    unsafe { &*t }.has(w, h, fmt, flags)
}

/// Keeps the shape at 1x: 1 = added, 0 = there already (its first reason stays), -1 = full.
///
/// # Safety
/// `t` must point to a table nobody else uses meanwhile.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_tex_rs_deny(
    t: *mut PnTexRsDeny,
    w: u32,
    h: u32,
    fmt: u32,
    flags: u32,
    why: u8,
) -> c_int {
    // SAFETY: valid and unshared per contract.
    let t = unsafe { &mut *t };
    if t.has(w, h, fmt, flags) {
        return 0;
    }
    let Some(e) = t.e.get_mut(t.n as usize) else {
        return -1;
    };
    *e = PnTexRsShape {
        w,
        h,
        fmt,
        flags,
        why,
    };
    t.n += 1;
    1
}

/// Checks whether `im` satisfies all permanent resolution-scale eligibility rules (`rs_can_locked` in `vka_resscale.inc`).
///
/// # Safety
/// `im` and `deny`, when non-null, must point to valid readable structs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_tex_rs_can_image(
    im: *const PnTexImg,
    q: u32,
    pot: bool,
    max_dim: u32,
    color_blit_ok: bool,
    deny: *const PnTexRsDeny,
) -> bool {
    if im.is_null() {
        return false;
    }
    // SAFETY: valid per contract.
    let im = unsafe { &*im };
    if im.rs_no != 0 || im.inited == 0 {
        return false;
    }
    let d = &im.d;
    if im.mode != 0
        || im.from_mem != 0
        || im.track != 0
        || im.vtrack != 0
        || im.wt != 0
        || im.is_video != 0
        || !im.rs.is_null()
        || !im.vpool.is_null()
        || im.soft != 0
        || im.base != 0
        || im.gl_ahb != 0
    {
        return false;
    }
    if d.target != NVN_TEXTURE_TARGET_2D
        || im.layers != 1
        || im.levels != 1
        || im.samples != 1
        || im.depth != 1
        || im.f.bw > 1
    {
        return false;
    }
    if (d.flags
        & (NVN_TEXTURE_FLAGS_LINEAR
            | NVN_TEXTURE_FLAGS_LINEAR_RENDER_TARGET
            | NVN_TEXTURE_FLAGS_VIDEO_DECODE))
        != 0
    {
        return false;
    }
    if !pot && d.width == d.height && (d.width & (d.width.wrapping_sub(1))) == 0 {
        return false;
    }
    if pn_tex_rs_dim(d.width, q) > max_dim || pn_tex_rs_dim(d.height, q) > max_dim {
        return false;
    }
    if im.f.kind <= 2 && !color_blit_ok {
        return false;
    }
    if !deny.is_null()
        && unsafe { pn_tex_rs_denied(deny, d.width, d.height, im.f.vk as u32, d.flags as u32) }
    {
        return false;
    }
    if (im.usage & VK_IMAGE_USAGE_STORAGE_BIT) != 0 && (d.flags & NVN_TEXTURE_FLAGS_IMAGE) == 0 {
        return false;
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    const QS: [u32; 6] = [2, 3, 4, 5, 6, 8];

    #[test]
    fn the_factor_is_one_of_those_offered() {
        let cases = [
            (c"", 4),
            (c"1", 4),
            (c"1.0", 4),
            (c"0.5", 2),
            (c".5", 2),
            (c"0.75", 3),
            (c"1.25", 5),
            (c"1.5", 6),
            (c"2", 8),
            (c"2.0", 8),
            (c"3", 4),
            (c"0", 4),
            (c"-1.5", 4),
            (c"abc", 4),
            (c"1.4", 4),
            (c"0.6", 4),
            (c"1e9", 4),
            (c"nan", 4),
            (c"1.5x", 6),
            (c" 1.5", 6),
            (c"0x1p1", 8),
        ];
        for (s, q) in cases {
            assert_eq!(unsafe { pn_tex_rs_parse(s.as_ptr()) }, q, "{s:?}");
        }
        assert_eq!(unsafe { pn_tex_rs_parse(core::ptr::null()) }, 4);
    }

    #[test]
    fn image_sides_and_bytes() {
        let dims = |w, h, q| (pn_tex_rs_dim(w, q), pn_tex_rs_dim(h, q));
        assert_eq!(dims(1920, 1080, 6), (2880, 1620));
        assert_eq!(dims(1280, 720, 6), (1920, 1080), "the 1080p panel");
        assert_eq!(dims(1920, 1080, 3), (1440, 810));
        assert_eq!(dims(1600, 900, 5), (2000, 1125));
        assert_eq!((dims(1, 1, 2), pn_tex_rs_dim(1, 3)), ((1, 1), 1));
        assert_eq!(pn_tex_rs_dim(0, 8), 1, "a side is at least 1");
        assert_eq!(pn_tex_rs_dim(16384, 8), 32768);
        for q in QS {
            for v in 1..5000 {
                assert_eq!(pn_tex_rs_dim(v, q), (v * q / 4).max(1), "{v} at {q}");
            }
        }
        let bytes = [2, 4, 6, 8].map(|q| pn_tex_rs_bytes(1000, q));
        assert_eq!(bytes, [250, 1000, 2250, 4000], "by the factor squared");
    }

    #[test]
    fn edges_round_toward_minus_infinity() {
        assert_eq!([0, 1, 2, 3, -1, -2].map(|v| px(v, 6)), [0, 1, 3, 4, -2, -3]);
        assert_eq!((px(-1, 2), px(-4, 3)), (-1, -3));
        for q in QS {
            for v in -3000..3000 {
                let (p, x) = (px(v, q), v * i64::from(q));
                assert!(p * 4 <= x && (p + 1) * 4 > x, "{v} at {q}: {p}");
                assert!(px(v + 1, q) >= p);
            }
        }
    }

    /// Spans that tile a side still tile it: no gap, and an overlap only where a span was forced to one pixel.
    #[test]
    fn touching_spans_still_touch() {
        for q in QS {
            for side in 1..=97i64 {
                let lim = i64::from(pn_tex_rs_dim(side as u32, q));
                for step in 1..=9 {
                    let (mut prev, mut x) = (0, 0);
                    while x < side {
                        let (a, b) = span(x, (x + step).min(side), q);
                        assert!(a <= prev, "gap before {x} of {side} at {q}");
                        assert!(b > a, "empty at {x} of {side} at {q}");
                        assert!(q < 4 || a == prev, "overlap at {x} of {side} at {q}");
                        prev = b;
                        x += step;
                    }
                    assert!(
                        prev == lim || q < 4 && prev <= lim + 1,
                        "{side} at {q} ends at {prev}, the image at {lim}"
                    );
                }
                assert_eq!(span(0, side, q), (0, lim), "the whole side");
            }
        }
        let (mut a, mut b) = (5, 5);
        unsafe { pn_tex_rs_span(&mut a, &mut b, 6) };
        assert_eq!((a, b), (7, 7), "an empty span stays empty");
        let (a, b) = span(7, 3, 2);
        assert!(b <= a, "a negative span stays empty");
    }

    #[test]
    fn a_region_of_the_texture_is_inside_the_image() {
        for q in QS {
            for side in 1..=40i32 {
                let lim = pn_tex_rs_dim(side as u32, q) as i32;
                let at = |off, len| region(off, len, side as u32, q);
                for x in 0..side {
                    for w in 1..=side - x {
                        let (o, l) = at(x, w).unwrap();
                        assert!(o >= 0 && l >= 1 && o + l <= lim, "{x}+{w} of {side} at {q}");
                        assert!(q != 4 || (o, l) == (x, w), "1x changes nothing");
                    }
                }
                assert_eq!(at(0, side), Some((0, lim)), "the whole texture");
                assert_eq!(at(side, 8), None, "past the last pixel");
                assert_eq!(at(side + 24, 1), None);
                let (o, l) = at(side - 1, 8).unwrap();
                assert!(o >= 0 && l >= 1 && o + l == lim, "from the last pixel");
                let (o, l) = at(-3, 4).unwrap();
                assert!(o == 0 && (1..=lim).contains(&l), "cut at pixel 0");
                assert_eq!(at(-8, 8), None, "ends at pixel 0");
            }
        }
        assert_eq!((region(0, 0, 16, 6), region(0, -4, 16, 6)), (None, None));
        assert_eq!(
            region(1900, 40, 1920, 6),
            Some((2850, 30)),
            "cut to the image"
        );
        assert_eq!(region(i32::MAX, i32::MAX, 16, 6), None);

        let (mut o, mut l) = (16, 8);
        assert_eq!(unsafe { pn_tex_rs_region(&mut o, &mut l, 16, 6) }, 0);
        assert_eq!((o, l), (16, 8), "left as they were");
        assert_eq!(unsafe { pn_tex_rs_region(&mut o, &mut l, 32, 6) }, 1);
        assert_eq!((o, l), (24, 12));
    }

    /// Two rectangles of one size at different offsets round to within a pixel of each other (rt-vk-backend `exec/blits.rs`
    /// takes the smaller extent for a plain copy).
    #[test]
    fn equal_sizes_stay_within_a_pixel() {
        for q in QS {
            for w in 1..64 {
                let sizes = (0..16).map(|x| region(x, w, 256, q).unwrap().1);
                let (lo, hi) = (sizes.clone().min().unwrap(), sizes.max().unwrap());
                assert!(hi - lo <= 1, "{w} at {q}: {lo} to {hi}");
            }
        }
    }

    #[test]
    fn a_denied_shape_stays_denied() {
        let mut t = PnTexRsDeny {
            n: 0,
            e: [PnTexRsShape::default(); PN_TEX_RS_DENY_MAX],
        };
        let deny = |t: &mut PnTexRsDeny, w, h, fmt, flags, why| unsafe {
            pn_tex_rs_deny(t, w, h, fmt, flags, why)
        };
        let denied =
            |t: &PnTexRsDeny, w, h, fmt, flags| unsafe { pn_tex_rs_denied(t, w, h, fmt, flags) };
        assert!(!denied(&t, 1280, 720, 37, 8));
        assert!(!denied(&t, 0, 0, 0, 0), "an unused entry is no shape");
        assert_eq!(deny(&mut t, 1280, 720, 37, 8, 2), 1);
        assert_eq!(deny(&mut t, 1280, 720, 37, 8, 3), 0);
        assert_eq!((t.n, t.e[0].why), (1, 2), "its first reason stays");
        assert!(denied(&t, 1280, 720, 37, 8));
        for (w, h, fmt, flags) in [
            (1280, 720, 37, 0),
            (1280, 720, 44, 8),
            (1280, 721, 37, 8),
            (1281, 720, 37, 8),
        ] {
            assert!(!denied(&t, w, h, fmt, flags), "another shape");
        }
        for i in 1..PN_TEX_RS_DENY_MAX as u32 {
            assert_eq!(deny(&mut t, i, 1, 1, 0, 0), 1);
        }
        assert_eq!(deny(&mut t, 9999, 9, 9, 9, 0), -1, "full");
        assert_eq!(t.n as usize, PN_TEX_RS_DENY_MAX);
        assert_eq!(deny(&mut t, 1280, 720, 37, 8, 0), 0);
        assert!(denied(&t, 255, 1, 1, 0));
    }

    #[test]
    fn rational_scales_pack_roundtrip_and_tile() {
        let q_6_5 = pn_tex_rs_pack(6, 5);
        assert!((0x1000..=0x00FF_FFFF).contains(&q_6_5));
        assert_eq!(
            (pn_tex_rs_dim(1600, q_6_5), pn_tex_rs_dim(900, q_6_5)),
            (1920, 1080)
        );
        assert!((pn_tex_rs_float(q_6_5) - 1.2).abs() < 1e-6);

        let q_4_3 = pn_tex_rs_pack(4, 3);
        assert_eq!(
            (pn_tex_rs_dim(1920, q_4_3), pn_tex_rs_dim(1080, q_4_3)),
            (2560, 1440)
        );
        assert!((pn_tex_rs_float(q_4_3) - (4.0 / 3.0)).abs() < 1e-6);

        let q_8_5 = pn_tex_rs_pack(8, 5);
        assert_eq!(
            (pn_tex_rs_dim(1600, q_8_5), pn_tex_rs_dim(900, q_8_5)),
            (2560, 1440)
        );

        let q_12_5 = pn_tex_rs_pack(12, 5);
        assert_eq!(
            (pn_tex_rs_dim(1600, q_12_5), pn_tex_rs_dim(900, q_12_5)),
            (3840, 2160)
        );

        // Legacy quarter encoding preserved for exact quarter factors.
        assert_eq!(pn_tex_rs_pack(2, 1), 8);
        assert_eq!(pn_tex_rs_pack(3, 2), 6);
        assert_eq!(pn_tex_rs_pack(1920, 1920), PN_TEX_RS_ONE);
        assert_eq!(pn_tex_rs_pack(0, 5), PN_TEX_RS_ONE);
        assert_eq!(pn_tex_rs_pack(5, 0), PN_TEX_RS_ONE);
        assert_eq!(pn_tex_rs_float(PN_TEX_RS_ONE), 1.0);
        assert_eq!(pn_tex_rs_float(8), 2.0);
        assert_eq!(
            (pn_tex_rs_dim(1920, 8), pn_tex_rs_dim(1080, 8)),
            (3840, 2160)
        );

        // Bytes scale quadratically with rational factor.
        assert_eq!(pn_tex_rs_bytes(1000, q_6_5), 1440);
        assert_eq!(pn_tex_rs_bytes(900, q_4_3), 1600);

        // Negative scissor edges round toward minus infinity.
        assert_eq!(px(-1, q_6_5), -2);
        assert_eq!(px(-5, q_6_5), -6);
        assert_eq!(px(-1, q_4_3), -2);

        // Touching spans tile without gaps for rational factors.
        for q in [q_6_5, q_4_3, q_8_5, q_12_5] {
            let side = 120i64;
            let lim = i64::from(pn_tex_rs_dim(side as u32, q));
            let mut prev = 0;
            let mut x = 0;
            while x < side {
                let (a, b) = span(x, (x + 7).min(side), q);
                assert_eq!(a, prev, "gap or overlap at {x} q={q:#x}");
                assert!(b > a);
                prev = b;
                x += 7;
            }
            assert_eq!(prev, lim);
            assert_eq!(
                region(0, side as i32, side as u32, q),
                Some((0, lim as i32))
            );
        }
    }

    #[test]
    fn can_image_checks_permanent_eligibility() {
        let mut im: PnTexImg = unsafe { core::mem::zeroed() };
        im.inited = 1;
        im.d.target = NVN_TEXTURE_TARGET_2D;
        im.d.width = 1600;
        im.d.height = 900;
        im.d.flags = 0;
        im.layers = 1;
        im.levels = 1;
        im.samples = 1;
        im.depth = 1;
        im.f.bw = 1;
        im.f.kind = 0;
        im.f.vk = 64;
        let deny = PnTexRsDeny {
            n: 0,
            e: [PnTexRsShape::default(); PN_TEX_RS_DENY_MAX],
        };
        let q = pn_tex_rs_pack(6, 5);
        assert!(unsafe { pn_tex_rs_can_image(&im, q, false, 16384, true, &deny) });
        assert!(!unsafe { pn_tex_rs_can_image(&im, q, false, 16384, false, &deny) });
        assert!(!unsafe { pn_tex_rs_can_image(&im, q, false, 1024, true, &deny) });
        im.gl_ahb = 1;
        assert!(!unsafe { pn_tex_rs_can_image(&im, q, false, 16384, true, &deny) });
        im.gl_ahb = 0;
        im.d.width = 1024;
        im.d.height = 1024;
        assert!(!unsafe { pn_tex_rs_can_image(&im, q, false, 16384, true, &deny) });
        assert!(unsafe { pn_tex_rs_can_image(&im, q, true, 16384, true, &deny) });
        im.d.width = 1600;
        im.d.height = 900;
        im.usage = VK_IMAGE_USAGE_STORAGE_BIT;
        assert!(!unsafe { pn_tex_rs_can_image(&im, q, false, 16384, true, &deny) });
        im.d.flags = NVN_TEXTURE_FLAGS_IMAGE;
        assert!(unsafe { pn_tex_rs_can_image(&im, q, false, 16384, true, &deny) });
    }
}
