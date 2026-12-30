// Peanuts Native - rolling GPU profiler window for vk-present upscaling
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx

use core::ffi::{c_char, c_int};

pub const PN_UPSCALE_PROF_N: usize = 60;

/// Rolling 60-frame GPU timestamp window for `vk-present` upscaling passes.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct PnUpscaleProfWindow {
    pub count: u32,
    pub mode: i32,
    pub flow_ns: [u64; PN_UPSCALE_PROF_N],
    pub upscale_ns: [u64; PN_UPSCALE_PROF_N],
    pub copy_ns: [u64; PN_UPSCALE_PROF_N],
}

impl Default for PnUpscaleProfWindow {
    fn default() -> Self {
        Self {
            count: 0,
            mode: 0,
            flow_ns: [0; PN_UPSCALE_PROF_N],
            upscale_ns: [0; PN_UPSCALE_PROF_N],
            copy_ns: [0; PN_UPSCALE_PROF_N],
        }
    }
}

fn mean_p95_ms(samples: &[u64; PN_UPSCALE_PROF_N]) -> (f64, f64) {
    let mut sorted = *samples;
    sorted.sort_unstable();
    let sum: u128 = samples.iter().map(|&v| v as u128).sum();
    let mean = (sum as f64 / PN_UPSCALE_PROF_N as f64) / 1e6;
    let p95 = sorted[(PN_UPSCALE_PROF_N * 95) / 100 - 1] as f64 / 1e6;
    (mean, p95)
}

/// Record one frame's `vk-present` GPU pass timings (ns).
///
/// Returns `true` every 60 samples after writing a summary string into `out_msg`.
///
/// # Safety
/// `win` must be a valid writable pointer. When `out_msg` is non-null, it must hold `out_cap` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_upscale_prof_record(
    win: *mut PnUpscaleProfWindow,
    mode: c_int,
    iw: c_int,
    ih: c_int,
    dw: c_int,
    dh: c_int,
    flow_ns: u64,
    upscale_ns: u64,
    copy_ns: u64,
    out_msg: *mut c_char,
    out_cap: usize,
) -> bool {
    if win.is_null() {
        return false;
    }
    let w = unsafe { &mut *win };
    if w.mode != mode {
        *w = PnUpscaleProfWindow {
            mode,
            ..PnUpscaleProfWindow::default()
        };
    }
    let idx = w.count as usize;
    if idx < PN_UPSCALE_PROF_N {
        w.flow_ns[idx] = flow_ns;
        w.upscale_ns[idx] = upscale_ns;
        w.copy_ns[idx] = copy_ns;
        w.count += 1;
    }
    if w.count < PN_UPSCALE_PROF_N as u32 {
        return false;
    }
    let (fm, fp) = mean_p95_ms(&w.flow_ns);
    let (um, up) = mean_p95_ms(&w.upscale_ns);
    let (cm, cp) = mean_p95_ms(&w.copy_ns);
    let mut totals = [0u64; PN_UPSCALE_PROF_N];
    for (i, dst) in totals.iter_mut().enumerate() {
        *dst = w.flow_ns[i] + w.upscale_ns[i] + w.copy_ns[i];
    }
    let (tm, tp) = mean_p95_ms(&totals);
    w.count = 0;

    let label = match mode {
        4 => "tier2-gsr2",
        3 => "tier1-gsr2",
        2 => "fsr1",
        1 => "sgsr1",
        _ => "blit",
    };
    let line = if mode == 4 {
        format!(
            "present prof ({label} {iw}x{ih} -> {dw}x{dh}, {PN_UPSCALE_PROF_N}f): mv {fm:.2}/{fp:.2} ms, gsr2 {um:.2}/{up:.2} ms, blit {cm:.2}/{cp:.2} ms, total {tm:.2}/{tp:.2} ms (mean/p95)"
        )
    } else {
        format!(
            "present prof ({label} {iw}x{ih} -> {dw}x{dh}, {PN_UPSCALE_PROF_N}f): flow {fm:.2}/{fp:.2} ms, upscale {um:.2}/{up:.2} ms, copy {cm:.2}/{cp:.2} ms, total {tm:.2}/{tp:.2} ms (mean/p95)"
        )
    };
    if !out_msg.is_null() && out_cap > 0 {
        let bytes = line.as_bytes();
        let n = bytes.len().min(out_cap - 1);
        unsafe {
            core::ptr::copy_nonoverlapping(bytes.as_ptr() as *const c_char, out_msg, n);
            *out_msg.add(n) = 0;
        }
    }
    true
}
