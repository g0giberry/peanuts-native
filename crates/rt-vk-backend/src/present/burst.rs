// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 davdxpx
//! Non-blocking post-upscale N-frame burst PNG capture on the present thread.
//!
//! Armed via the control line `burst <n> <prefix>` ([`pn_vkb_present_ctl`]). Each frame slot
//! copies the swapchain image right after scaling (before the launcher overlay) into a lazily
//! allocated host-cached staging buffer, then writes the PNG on a detached worker thread once
//! the present thread waits for that slot's fence ([`pn_vkb_present_burst_poll`]).
//! While idle, both present hooks exit on a single relaxed atomic load.

use super::pane::{BufferCopyRegion, SubresourceLayers};
use super::{Gpu, PN_VKB_PRESENT_SLOTS, PnVkbPresent, PnVkbPresentTarget};
use crate::framegen::vk::{AllocateInfo, BufferInfo, MemoryRequirements, make};
use crate::present::vk::LAYOUT_PRESENT;
use rt_upscale::{
    pn_upscale_burst_arm, pn_upscale_burst_path, pn_upscale_burst_take, pn_upscale_write_png_pixels,
};
use std::ffi::{CStr, CString, c_char, c_int, c_void};
use std::ptr::{null, null_mut};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, PoisonError};

const ASPECT_COLOR: u32 = 1;
const LAYOUT_TRANSFER_SRC: i32 = 6;
const BUFFER_TRANSFER_DST: u32 = 2;
const MEMORY_HOST_VISIBLE: u32 = 2;
const MEMORY_HOST_COHERENT: u32 = 4;
const MEMORY_HOST_CACHED: u32 = 8;
const WHOLE_SIZE: u64 = !0;

const FORMAT_R8G8B8A8_UNORM: i32 = 37;
const FORMAT_R8G8B8A8_SRGB: i32 = 43;
const FORMAT_B8G8R8A8_UNORM: i32 = 44;
const FORMAT_B8G8R8A8_SRGB: i32 = 50;
const FORMAT_A2B10G10R10_UNORM_PACK32: i32 = 64;
const FORMAT_R16G16B16A16_SFLOAT: i32 = 97;

#[derive(Clone, Copy)]
struct StagingBuf {
    buffer: u64,
    mem: u64,
    map: *mut u8,
    cap: u64,
}

// SAFETY: accessed only under `BURST` mutex on the present thread.
unsafe impl Send for StagingBuf {}

#[derive(Clone)]
struct PendingShot {
    w: u32,
    h: u32,
    fmt: i32,
    turn: u32,
    bpp: usize,
    path: String,
}

struct BurstState {
    active_slots: u32,
    bufs: [Option<StagingBuf>; PN_VKB_PRESENT_SLOTS],
    pending: [Option<PendingShot>; PN_VKB_PRESENT_SLOTS],
}

impl BurstState {
    const fn new() -> Self {
        const NONE_BUF: Option<StagingBuf> = None;
        const NONE_SHOT: Option<PendingShot> = None;
        Self {
            active_slots: 0,
            bufs: [NONE_BUF; PN_VKB_PRESENT_SLOTS],
            pending: [NONE_SHOT; PN_VKB_PRESENT_SLOTS],
        }
    }
}

static ARMED: AtomicBool = AtomicBool::new(false);
static BURST: Mutex<BurstState> = Mutex::new(BurstState::new());

fn bpp_of(fmt: i32) -> usize {
    match fmt {
        FORMAT_R8G8B8A8_UNORM
        | FORMAT_R8G8B8A8_SRGB
        | FORMAT_B8G8R8A8_UNORM
        | FORMAT_B8G8R8A8_SRGB
        | FORMAT_A2B10G10R10_UNORM_PACK32 => 4,
        FORMAT_R16G16B16A16_SFLOAT => 8,
        _ => 0,
    }
}

fn ensure_buf(gpu: &Gpu, slot: &mut Option<StagingBuf>, need: u64) -> Option<StagingBuf> {
    if let Some(b) = *slot {
        if b.cap >= need {
            return Some(b);
        }
        // SAFETY: the present thread waited for this slot's fence before calling record.
        unsafe {
            (gpu.vk.base.destroy_buffer)(gpu.device, b.buffer, null());
            (gpu.vk.base.free_memory)(gpu.device, b.mem, null());
        }
        *slot = None;
    }
    let bi = BufferInfo {
        size: need,
        usage: BUFFER_TRANSFER_DST,
        ..Default::default()
    };
    let buf = make(gpu.device, gpu.vk.base.create_buffer, &bi).ok()?;
    let mut breq = MemoryRequirements::default();
    // SAFETY: newly created buffer on `gpu.device`.
    unsafe { (gpu.vk.base.buffer_requirements)(gpu.device, buf, &mut breq) };
    let coherent = MEMORY_HOST_VISIBLE | MEMORY_HOST_COHERENT;
    // SAFETY: plain memory type query preferring cached host-visible memory.
    let mut ty = unsafe { (gpu.replay.memory_type)(breq.types, coherent | MEMORY_HOST_CACHED, 0) };
    if ty == !0 {
        // SAFETY: fallback uncached coherent query.
        ty = unsafe { (gpu.replay.memory_type)(breq.types, coherent, 0) };
    }
    if ty == !0 {
        // SAFETY: never bound or submitted.
        unsafe { (gpu.vk.base.destroy_buffer)(gpu.device, buf, null()) };
        return None;
    }
    let ai = AllocateInfo {
        size: breq.size,
        memory_type: ty,
        ..Default::default()
    };
    let Ok(mem) = make(gpu.device, gpu.vk.base.allocate_memory, &ai) else {
        // SAFETY: never bound or submitted.
        unsafe { (gpu.vk.base.destroy_buffer)(gpu.device, buf, null()) };
        return None;
    };
    // SAFETY: freshly created buffer and memory.
    let bind = unsafe { (gpu.vk.base.bind_buffer_memory)(gpu.device, buf, mem, 0) };
    let mut map: *mut c_void = null_mut();
    let res = if bind == 0 {
        // SAFETY: host-visible allocation.
        unsafe { (gpu.vk.base.map_memory)(gpu.device, mem, 0, WHOLE_SIZE, 0, &mut map) }
    } else {
        bind
    };
    if res != 0 || map.is_null() {
        // SAFETY: never submitted.
        unsafe {
            (gpu.vk.base.destroy_buffer)(gpu.device, buf, null());
            (gpu.vk.base.free_memory)(gpu.device, mem, null());
        }
        return None;
    }
    let b = StagingBuf {
        buffer: buf,
        mem,
        map: map.cast::<u8>(),
        cap: need,
    };
    *slot = Some(b);
    Some(b)
}

/// Handles `burst <n> <prefix>` control lines. Returns `1` if handled, `0` otherwise.
///
/// # Safety
///
/// `line` and `dir` are valid NUL-terminated C strings (or null).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_vkb_present_ctl(line: *const c_char, dir: *const c_char) -> c_int {
    if line.is_null() {
        return 0;
    }
    // SAFETY: documented by caller.
    let text = unsafe { CStr::from_ptr(line) }.to_string_lossy();
    let Some(rest) = text.strip_prefix("burst") else {
        return 0;
    };
    if !rest.is_empty() && !rest.starts_with(' ') {
        return 0;
    }
    let mut parts = rest.split_whitespace();
    let count: i32 = parts.next().and_then(|s| s.parse().ok()).unwrap_or(16);
    let prefix = parts.next().unwrap_or("");
    let args = if prefix.is_empty() {
        format!("{count}")
    } else {
        format!("{count} {prefix}")
    };
    let c_args = match CString::new(args) {
        Ok(c) => c,
        Err(_) => return 1,
    };
    let dir_c = if dir.is_null() {
        CString::new("").unwrap()
    } else {
        // SAFETY: documented by caller.
        unsafe { CStr::from_ptr(dir) }.to_owned()
    };
    // SAFETY: valid NUL-terminated C strings.
    let n = unsafe { pn_upscale_burst_arm(c_args.as_ptr(), dir_c.as_ptr(), 0) };
    if n > 0 {
        ARMED.store(true, Ordering::Release);
    }
    1
}

/// Writes any completed burst frame for `slot` on a worker thread. Called after waiting on `slot`'s fence.
///
/// # Safety
///
/// `present` is null or live on the present thread.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_vkb_present_burst_poll(_present: *mut PnVkbPresent, slot: u32) {
    if !ARMED.load(Ordering::Relaxed) {
        return;
    }
    let idx = slot as usize;
    if idx >= PN_VKB_PRESENT_SLOTS {
        return;
    }
    let (shot, raw) = {
        let mut g = BURST.lock().unwrap_or_else(PoisonError::into_inner);
        let Some(shot) = g.pending[idx].take() else {
            return;
        };
        g.active_slots = g.active_slots.saturating_sub(1);
        let Some(buf) = g.bufs[idx] else {
            return;
        };
        let bytes = (shot.w as usize) * (shot.h as usize) * shot.bpp;
        // SAFETY: `slot`'s fence has signaled, and `buf.cap >= bytes`.
        let copy = unsafe { std::slice::from_raw_parts(buf.map, bytes) }.to_vec();
        (shot, copy)
    };
    let _ = std::thread::Builder::new()
        .name("vk-burst".to_owned())
        .spawn(move || {
            let Ok(c_path) = CString::new(shot.path.as_str()) else {
                return;
            };
            // SAFETY: `c_path` and `raw` live for the call duration.
            unsafe {
                pn_upscale_write_png_pixels(
                    c_path.as_ptr(),
                    raw.as_ptr(),
                    shot.w as c_int,
                    shot.h as c_int,
                    shot.fmt,
                    0,
                    0,
                    shot.turn,
                );
            }
        });
}

/// Records a swapchain copy for an armed burst capture right before the launcher overlay.
///
/// # Safety
///
/// `present` and `target` are live on the present thread; `target.cmd` is recording and `target.image` is in `PRESENT_SRC_KHR`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn pn_vkb_present_burst_record(
    present: *mut PnVkbPresent,
    target: *const PnVkbPresentTarget,
    xfer_src: bool,
) {
    if !ARMED.load(Ordering::Relaxed) || !xfer_src {
        return;
    }
    // SAFETY: documented by caller.
    let (Some(p), Some(to)) = (unsafe { (present.as_mut(), target.as_ref()) }) else {
        return;
    };
    let idx = to.slot as usize;
    if idx >= PN_VKB_PRESENT_SLOTS || to.cmd.is_null() {
        return;
    }
    let bpp = bpp_of(to.format);
    if bpp == 0 {
        return;
    }
    let mut seq = 0i32;
    // SAFETY: valid writable out pointer.
    if unsafe { pn_upscale_burst_take(&mut seq) } == 0 {
        let g = BURST.lock().unwrap_or_else(PoisonError::into_inner);
        if g.active_slots == 0 {
            ARMED.store(false, Ordering::Release);
        }
        return;
    }
    let Some(gpu) = p.gpu() else { return };
    let need = (to.width as u64) * (to.height as u64) * (bpp as u64);
    let mut g = BURST.lock().unwrap_or_else(PoisonError::into_inner);
    let Some(buf) = ensure_buf(&gpu, &mut g.bufs[idx], need) else {
        return;
    };
    let mut path_buf = [0u8; 1024];
    // SAFETY: valid buffer passed to `rt-upscale`.
    unsafe { pn_upscale_burst_path(seq, path_buf.as_mut_ptr().cast::<c_char>(), path_buf.len()) };
    let path = CStr::from_bytes_until_nul(&path_buf)
        .map(|c| c.to_string_lossy().into_owned())
        .unwrap_or_default();
    if path.is_empty() {
        return;
    }
    gpu.image_barrier(to.cmd, to.image, LAYOUT_PRESENT, LAYOUT_TRANSFER_SRC);
    let copy = BufferCopyRegion {
        offset: 0,
        row_length: 0,
        image_height: 0,
        subresource: SubresourceLayers {
            aspect: ASPECT_COLOR,
            level: 0,
            layer: 0,
            layers: 1,
        },
        at: [0, 0, 0],
        extent: [to.width, to.height, 1],
    };
    // SAFETY: `to.image` is in `TRANSFER_SRC_OPTIMAL` and `buf.buffer` holds at least `need` bytes.
    unsafe {
        (gpu.vk.copy_image_to_buffer)(to.cmd, to.image, LAYOUT_TRANSFER_SRC, buf.buffer, 1, &copy);
    }
    gpu.image_barrier(to.cmd, to.image, LAYOUT_TRANSFER_SRC, LAYOUT_PRESENT);
    g.pending[idx] = Some(PendingShot {
        w: to.width,
        h: to.height,
        fmt: to.format,
        turn: to.turn,
        bpp,
        path,
    });
    g.active_slots += 1;
}
