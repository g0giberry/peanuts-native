// SPDX-License-Identifier: GPL-3.0-only
//! Lock-free low-latency PCM16 UDP audio tap for the Peanuts TV cast spike.
//!
//! `nxhost_cast_audio_tap` is called from the real-time AAudio callback in `hle_audio.c`:
//! zero locks, zero heap allocations, zero syscalls. A background thread mixes active
//! streams and sends 5 ms (240-frame) stereo 48 kHz PCM16 packets on UDP port 5006.

use std::cell::UnsafeCell;
use std::ffi::CStr;
use std::net::{SocketAddr, ToSocketAddrs, UdpSocket};
use std::os::raw::c_char;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::Duration;

const MAGIC_AUDIO: u32 = 0x504E_4155; // "PNAU"
const HEADER_BYTES: usize = 16;
const SAMPLE_RATE: u32 = 48_000;
const CHANNELS: usize = 2;
const CHUNK_FRAMES: usize = 240; // 5 ms at 48 kHz
const CHUNK_SAMPLES: usize = CHUNK_FRAMES * CHANNELS; // 480 i16 samples = 960 bytes
const PACKET_BYTES: usize = HEADER_BYTES + CHUNK_SAMPLES * 2; // 976 bytes
const MAX_STREAMS: usize = 4;
const RING_SAMPLES: usize = 16_384; // power of 2; ~170 ms stereo at 48 kHz
const MAX_BACKLOG_SAMPLES: usize = CHUNK_SAMPLES * 8; // 40 ms cap before trimming
const DOWNMIX_CHUNK_FRAMES: usize = 128;
const IP_TOS_AC_VI: i32 = 0xA0; // WMM AC_VI / DSCP CS5

// Default Q15 6-channel -> stereo downmix coefficients (matches hle_audio.c / hle_audren.c).
const CF_Q15: i64 = 32_768;
const CC_Q15: i64 = 23_167;
const CL_Q15: i64 = 8_224;
const CB_Q15: i64 = 23_167;

/// Downmixes interleaved 6-channel (`FL, FR, C, LFE, BL, BR`) PCM16 frames to stereo.
/// Returns the number of frames written into `dst`.
fn downmix_6_to_2(src: &[i16], dst: &mut [i16]) -> usize {
    let frames = (src.len() / 6).min(dst.len() / 2);
    for i in 0..frames {
        let p = &src[i * 6..i * 6 + 6];
        let c = i64::from(p[2]) * CC_Q15 + i64::from(p[3]) * CL_Q15;
        let l = (i64::from(p[0]) * CF_Q15 + c + i64::from(p[4]) * CB_Q15) >> 15;
        let r = (i64::from(p[1]) * CF_Q15 + c + i64::from(p[5]) * CB_Q15) >> 15;
        dst[i * 2] = l.clamp(i64::from(i16::MIN), i64::from(i16::MAX)) as i16;
        dst[i * 2 + 1] = r.clamp(i64::from(i16::MIN), i64::from(i16::MAX)) as i16;
    }
    frames
}

/// Duplicates mono PCM16 frames to interleaved stereo.
/// Returns the number of frames written into `dst`.
fn upmix_1_to_2(src: &[i16], dst: &mut [i16]) -> usize {
    let frames = src.len().min(dst.len() / 2);
    for i in 0..frames {
        let s = src[i];
        dst[i * 2] = s;
        dst[i * 2 + 1] = s;
    }
    frames
}

#[cfg(unix)]
fn set_socket_tos_ac_vi(sock: &UdpSocket) {
    use std::os::unix::io::AsRawFd;
    const IPPROTO_IP: i32 = 0;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const IP_TOS: i32 = 1;
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const IP_TOS: i32 = 3;
    unsafe extern "C" {
        fn setsockopt(
            socket: i32,
            level: i32,
            option_name: i32,
            option_value: *const core::ffi::c_void,
            option_len: u32,
        ) -> i32;
    }
    let tos = IP_TOS_AC_VI;
    unsafe {
        let _ = setsockopt(
            sock.as_raw_fd(),
            IPPROTO_IP,
            IP_TOS,
            (&tos as *const i32).cast(),
            core::mem::size_of::<i32>() as u32,
        );
    }
}

#[cfg(not(unix))]
fn set_socket_tos_ac_vi(_sock: &UdpSocket) {}

struct StreamRing {
    buf: Box<[UnsafeCell<i16>; RING_SAMPLES]>,
    read: AtomicUsize,
    write: AtomicUsize,
}

// Single-producer (AAudio callback for that stream) / single-consumer (sender thread).
unsafe impl Sync for StreamRing {}

impl StreamRing {
    fn new() -> Self {
        let mut v = Vec::with_capacity(RING_SAMPLES);
        for _ in 0..RING_SAMPLES {
            v.push(UnsafeCell::new(0));
        }
        let buf: Box<[UnsafeCell<i16>; RING_SAMPLES]> = v
            .into_boxed_slice()
            .try_into()
            .ok()
            .expect("ring size mismatch");
        Self {
            buf,
            read: AtomicUsize::new(0),
            write: AtomicUsize::new(0),
        }
    }

    fn push(&self, src: &[i16]) {
        let w = self.write.load(Ordering::Relaxed);
        let r = self.read.load(Ordering::Acquire);
        let used = w.wrapping_sub(r);
        let free = RING_SAMPLES.saturating_sub(used);
        let n = src.len().min(free);
        let mask = RING_SAMPLES - 1;
        for (i, &sample) in src[..n].iter().enumerate() {
            unsafe {
                *self.buf[(w.wrapping_add(i)) & mask].get() = sample;
            }
        }
        self.write.store(w.wrapping_add(n), Ordering::Release);
    }

    fn pop(&self, dst: &mut [i16]) -> bool {
        let r = self.read.load(Ordering::Relaxed);
        let w = self.write.load(Ordering::Acquire);
        if w.wrapping_sub(r) < dst.len() {
            return false;
        }
        let mask = RING_SAMPLES - 1;
        for (i, out) in dst.iter_mut().enumerate() {
            *out = unsafe { *self.buf[(r.wrapping_add(i)) & mask].get() };
        }
        self.read
            .store(r.wrapping_add(dst.len()), Ordering::Release);
        true
    }

    fn trim_to(&self, max_samples: usize) {
        let w = self.write.load(Ordering::Acquire);
        let r = self.read.load(Ordering::Relaxed);
        let used = w.wrapping_sub(r);
        if used > max_samples {
            self.read
                .store(w.wrapping_sub(max_samples), Ordering::Release);
        }
    }

    fn clear(&self) {
        let w = self.write.load(Ordering::Acquire);
        self.read.store(w, Ordering::Release);
    }
}

static ENABLED: AtomicBool = AtomicBool::new(false);
static THREAD_STARTED: AtomicBool = AtomicBool::new(false);
static TARGET: Mutex<Option<SocketAddr>> = Mutex::new(None);
static RINGS: OnceLock<[StreamRing; MAX_STREAMS]> = OnceLock::new();

fn rings() -> &'static [StreamRing; MAX_STREAMS] {
    RINGS.get_or_init(|| {
        [
            StreamRing::new(),
            StreamRing::new(),
            StreamRing::new(),
            StreamRing::new(),
        ]
    })
}

fn spawn_sender_if_needed() {
    if THREAD_STARTED.swap(true, Ordering::AcqRel) {
        return;
    }
    let _ = thread::Builder::new()
        .name("pn-cast-aud".to_string())
        .spawn(|| {
            let sock = match UdpSocket::bind("0.0.0.0:0") {
                Ok(s) => s,
                Err(_) => return,
            };
            set_socket_tos_ac_vi(&sock);
            let mut mix = [0i16; CHUNK_SAMPLES];
            let mut aux = [0i16; CHUNK_SAMPLES];
            let mut pkt = [0u8; PACKET_BYTES];
            let mut seq: u32 = 0;
            loop {
                if !ENABLED.load(Ordering::Acquire) {
                    thread::sleep(Duration::from_millis(20));
                    continue;
                }
                let addr = match TARGET.lock().ok().and_then(|g| *g) {
                    Some(a) => a,
                    None => {
                        thread::sleep(Duration::from_millis(10));
                        continue;
                    }
                };
                let rs = rings();
                rs[0].trim_to(MAX_BACKLOG_SAMPLES);

                let mut got_any = rs[0].pop(&mut mix);
                if got_any {
                    for ring in &rs[1..] {
                        ring.trim_to(MAX_BACKLOG_SAMPLES);
                        if ring.pop(&mut aux) {
                            for i in 0..CHUNK_SAMPLES {
                                mix[i] = mix[i].saturating_add(aux[i]);
                            }
                        }
                    }
                } else {
                    for ring in &rs[1..] {
                        ring.trim_to(MAX_BACKLOG_SAMPLES);
                        if ring.pop(&mut mix) {
                            got_any = true;
                            break;
                        }
                    }
                }

                if !got_any {
                    thread::sleep(Duration::from_millis(1));
                    continue;
                }

                pkt[0..4].copy_from_slice(&MAGIC_AUDIO.to_be_bytes());
                pkt[4..8].copy_from_slice(&seq.to_be_bytes());
                pkt[8..12].copy_from_slice(&SAMPLE_RATE.to_be_bytes());
                pkt[12] = CHANNELS as u8;
                pkt[13] = 0;
                pkt[14..16].copy_from_slice(&(CHUNK_FRAMES as u16).to_be_bytes());
                for (i, &sample) in mix.iter().enumerate() {
                    let b = sample.to_le_bytes();
                    let off = HEADER_BYTES + i * 2;
                    pkt[off] = b[0];
                    pkt[off + 1] = b[1];
                }
                let _ = sock.send_to(&pkt, addr);
                seq = seq.wrapping_add(1);
            }
        });
}

#[unsafe(no_mangle)]
pub extern "C" fn nxhost_cast_audio_active() -> i32 {
    if ENABLED.load(Ordering::Relaxed) {
        1
    } else {
        0
    }
}

/// Real-time audio tap called from `hle_audio.c`'s `aa_render()`.
/// Copies stereo 48 kHz PCM16 into the lock-free ring and zeroes `pcm` in place while casting.
#[unsafe(no_mangle)]
pub extern "C" fn nxhost_cast_audio_tap(
    stream_id: i32,
    pcm: *mut i16,
    frames: u32,
    rate: u32,
    ch: u32,
) {
    if !ENABLED.load(Ordering::Relaxed) || pcm.is_null() || frames == 0 || ch == 0 {
        return;
    }
    let samples = unsafe { std::slice::from_raw_parts_mut(pcm, (frames as usize) * (ch as usize)) };
    if rate == SAMPLE_RATE {
        let slot = (stream_id.max(0) as usize).min(MAX_STREAMS - 1);
        let ring = &rings()[slot];
        if ch == CHANNELS as u32 {
            ring.push(samples);
        } else if ch == 6 {
            let mut tmp = [0i16; DOWNMIX_CHUNK_FRAMES * CHANNELS];
            let mut off = 0usize;
            let total_frames = frames as usize;
            while off < total_frames {
                let chunk = (total_frames - off).min(DOWNMIX_CHUNK_FRAMES);
                let src = &samples[off * 6..(off + chunk) * 6];
                let n = downmix_6_to_2(src, &mut tmp[..chunk * 2]);
                ring.push(&tmp[..n * 2]);
                off += chunk;
            }
        } else if ch == 1 {
            let mut tmp = [0i16; DOWNMIX_CHUNK_FRAMES * CHANNELS];
            let mut off = 0usize;
            let total_frames = frames as usize;
            while off < total_frames {
                let chunk = (total_frames - off).min(DOWNMIX_CHUNK_FRAMES);
                let src = &samples[off..off + chunk];
                let n = upmix_1_to_2(src, &mut tmp[..chunk * 2]);
                ring.push(&tmp[..n * 2]);
                off += chunk;
            }
        }
    }
    samples.fill(0);
}

/// Enables or disables UDP PCM16 audio casting to `host:port`.
/// Passing null or port 0 disables casting and unmutes local playback.
#[unsafe(no_mangle)]
pub extern "C" fn nxhost_cast_audio_set(host: *const c_char, port: u16) {
    let rs = rings();
    if host.is_null() || port == 0 {
        ENABLED.store(false, Ordering::Release);
        if let Ok(mut g) = TARGET.lock() {
            *g = None;
        }
        return;
    }
    let host_str = match unsafe { CStr::from_ptr(host) }.to_str() {
        Ok(s) if !s.is_empty() => s,
        _ => return,
    };
    let mut resolved = None;
    if let Ok(addrs) = format!("{host_str}:{port}").to_socket_addrs() {
        for addr in addrs {
            if addr.is_ipv4() {
                resolved = Some(addr);
                break;
            }
            if resolved.is_none() {
                resolved = Some(addr);
            }
        }
    }
    let Some(addr) = resolved else { return };
    for ring in rs {
        ring.clear();
    }
    if let Ok(mut g) = TARGET.lock() {
        *g = Some(addr);
    }
    ENABLED.store(true, Ordering::Release);
    spawn_sender_if_needed();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn downmix_6_to_2_routes_all_channels_and_clamps() {
        let src: [i16; 30] = [
            // Frame 0: FL / FR unity
            1000, -1000, 0, 0, 0, 0, // Frame 1: Center + LFE equal on L/R
            0, 0, 10_000, 4_000, 0, 0, // Frame 2: BL / BR routing
            0, 0, 0, 0, 10_000, -10_000,
            // Frame 3: positive + negative saturation clamping
            30_000, -30_000, 0, 0, 20_000, -20_000, // Frame 4: silence
            0, 0, 0, 0, 0, 0,
        ];
        let mut dst = [0i16; 10];
        let frames = downmix_6_to_2(&src, &mut dst);
        assert_eq!(frames, 5);

        // FL / FR unity
        assert_eq!(dst[0], 1000);
        assert_eq!(dst[1], -1000);

        // Center + LFE equal on L/R
        let expect_cl = ((10_000i64 * CC_Q15 + 4_000i64 * CL_Q15) >> 15) as i16;
        assert_eq!(dst[2], expect_cl);
        assert_eq!(dst[3], expect_cl);

        // BL / BR routing
        assert_eq!(dst[4], ((10_000i64 * CB_Q15) >> 15) as i16);
        assert_eq!(dst[5], ((-10_000i64 * CB_Q15) >> 15) as i16);

        // Saturation
        assert_eq!(dst[6], i16::MAX);
        assert_eq!(dst[7], i16::MIN);

        // Silence
        assert_eq!(dst[8], 0);
        assert_eq!(dst[9], 0);
    }

    #[test]
    fn upmix_1_to_2_duplicates_mono() {
        let src: [i16; 3] = [1234, -5678, 0];
        let mut dst = [0i16; 6];
        let frames = upmix_1_to_2(&src, &mut dst);
        assert_eq!(frames, 3);
        assert_eq!(dst, [1234, 1234, -5678, -5678, 0, 0]);
    }

    #[test]
    fn ring_accepts_downmixed_6ch_frames() {
        let ring = StreamRing::new();
        let src: [i16; 12] = [1000, 2000, 0, 0, 0, 0, -500, 500, 8000, 0, 0, 0];
        let mut tmp = [0i16; 4];
        let n = downmix_6_to_2(&src, &mut tmp);
        ring.push(&tmp[..n * 2]);

        let mut out = [0i16; 4];
        assert!(ring.pop(&mut out));
        assert_eq!(out[0], 1000);
        assert_eq!(out[1], 2000);
        let c = ((8000i64 * CC_Q15) >> 15) as i16;
        assert_eq!(out[2], -500 + c);
        assert_eq!(out[3], 500 + c);
    }
}
