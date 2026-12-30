// Peanuts Native - temporal upscaler planner and utilities
// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx
//! Shared temporal upscaler runtime crate: GSR 2 tunes and push-constant planning,
//! Tier 2 camera-UBO detection and `f64` reprojection, generated SPIR-V word modules,
//! present transform math, PNG capture writer, and rolling profiler stats.

pub mod gsr2;
pub mod png;
pub mod prof;
pub mod spv;
pub mod t2;
pub mod xform;

pub use gsr2::{
    PnGsr2Graph, PnGsr2Input, PnGsr2Pass, PnGsr2Plan, pn_upscale_check_packed,
    pn_upscale_fsr1_easu_pc, pn_upscale_gsr2_build_graph, pn_upscale_gsr2_fill_live,
    pn_upscale_gsr2_params, pn_upscale_gsr2_tune, pn_upscale_gsr2_tune_name, pn_upscale_live_i32,
};
pub use png::{
    pn_upscale_burst_arm, pn_upscale_burst_path, pn_upscale_burst_take,
    pn_upscale_write_png_pixels, pn_upscale_write_png_rgb,
};
pub use prof::{PN_UPSCALE_PROF_N, PnUpscaleProfWindow, pn_upscale_prof_record};
pub use spv::{PnUpscaleShaderId, pn_upscale_spv, spv_words};
pub use t2::{
    PnT2State, inv_4x4_f64, mul_4x4_f64, pn_upscale_t2_dst_ratio, pn_upscale_t2_fmt_mode,
    pn_upscale_t2_lod_bias, pn_upscale_t2_note_hooked, pn_upscale_t2_note_hooked_scaled,
    pn_upscale_t2_rect, pn_upscale_t2_reproj, pn_upscale_t2_scan_ubo, pn_upscale_t2_should_hook,
    pn_upscale_t2_should_log, pn_upscale_t2_step_jitter, pn_upscale_t2_target_height,
};
pub use xform::{pn_upscale_letterbox_turn, pn_upscale_rot_xform};
