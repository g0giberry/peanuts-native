# Peanuts TV Cast

Peanuts TV Cast streams a running game directly from your Android handheld to an Android TV device running the Peanuts TV receiver app over your local network, keeping the handheld screen free for controls or a companion display.

This feature is currently an experimental prototype on the `feat/tv-cast` branch. It is not yet part of the stable launcher UI.

## Design principle: plug-and-play first

Peanuts TV Cast is designed to be zero-config by default. Everything the handheld and TV can detect automatically (display refresh rate, encoder profile and rate control, frame pacing, audio format, and headphone routing) is negotiated without asking the player to tweak settings.

- Manual overrides exist only when user intent or quirky hardware EDIDs cannot be inferred.
- Per-room TV, projector, or AVR settings live in the **TV app Settings** menu rather than the handheld.
- The **in-game Cast quick menu** stays focused on mid-game controls: Connect / Stop, Handheld screen, Stream quality, and Refresh TV.
- Optional hardware-heavy upgrades (such as 4K TV upscaling, 5.1 surround, and 10-bit HEVC) are automatically gated to capable TV hardware and Android versions so older or lighter streaming sticks stay smooth on zero-copy defaults.

## What it does

- Streams up to 1080p at 60 fps (`Low` uses 720p VBR for 2.4 GHz or weak Wi-Fi; 720p-class TVs auto-start at `Low` for that session with a TV toast without changing your saved quality preference, and you can override it anytime with the **Stream quality** slider) directly from Vulkan into the handheld hardware H.264 encoder (preferring High profile and VBR with zero B-frames, falling back cleanly to Main/Constrained Baseline and CBR) with zero CPU readback and no screen capture permission prompt.
- Syncs the game automatically to the TV or projector's native refresh rate (`PNRF`, within ±2%) so 4K `59.94 Hz` displays stay locked with zero HDMI mode-switch blackout.
- Aligns decoded frames to TV VSYNC with an adaptive jitter cushion (`TvFramePacer`: starts at 10 ms `Low Latency` / 20 ms `Wi-Fi Smooth` and quietly widens on jittery Wi-Fi) and drops corrupted P-frames until the next keyframe (`waitingForIdr`) to prevent smearing after packet loss.
- Streams uncompressed 48 kHz stereo PCM16 audio over UDP in 5 ms chunks (quietly widening the TV audio buffer from `64 ms` to `96/128 ms` on boxes without FastMixer or during sustained underruns) and automatically mutes the handheld speakers while casting.
- Leaves the handheld screen independent while casting so you can switch between a full-screen companion display, on-screen touch controls, or a **Blackout** battery-saver mode (dimming both OLED and LCD panels to minimum backlight).
- Defaults the TV receiver to **TV Native** display mode (with an optional `1080p 60 Hz` override in TV app Settings).

## What works today

Checked on an AYN Odin 3 (Android 15, Snapdragon 8 Elite, Wi-Fi) casting Metroid Dread (`010093801237C000`) to a wired NVIDIA Shield TV (Android 11, Ethernet), 2026-12-22 to 2026-12-23:

- Both the Qualcomm system Adreno 830 driver and custom Turnip Gen8 V39 Patched render zero-copy into the hardware encoder swapchain at 59.8 to 60.0 fps.
- On 4K `59.94 Hz` (`TV Native`, zero HDMI mode switch), `PNRF` refresh sync + `TvFramePacer` holds **`59.91 fps`**, **`99.95%` exact 1-vsync cadence** (`2,058 / 2,059` intervals, `1` hitch in `34.4 s`, `actual-desired` p50 `4.06 ms`), steady **`5.24 ms`** decode, and `sup=0 / slip=0 / drops=0 / under=0` at **`38.2 Mbps`**.
- Audio runs continuously at 1.54 Mbps (200 to 204 packets per second) with zero underruns on both `Low Latency` (64 ms / 30 ms prefill) and `Wi-Fi Smooth` (96 ms / 45 ms prefill).
- Automatic LAN discovery (`_peanuts-tv._udp`) finds the Shield TV from the in-game **Cast to TV** menu in ~0.2 s without needing ADB commands, with a manual IP fallback and `Low (720p, 8 Mbps)` / `Balanced (1080p, 20 Mbps)` / `High (1080p, 30 Mbps)` / `Max (1080p, 40 Mbps)` quality picker.
- Switching between full-screen **Companion**, **Touch controls**, and **Blackout** (formerly OLED Black, with automatic screen dimming and restore) works mid-stream without interrupting gamepad input.
- Video and audio start and stop cleanly mid-game without restarting the game.

## Network and display tips

- **Wired Ethernet on the TV** and **5 GHz or 6 GHz Wi-Fi on the handheld** keep packet jitter low.
- **Clockwork ~20-second Wi-Fi hitches or audio drops** (even with strong signal) are commonly caused by router **EasyMesh**, **Smart Connect / band-steering**, or **wireless mesh backhaul** background scans. Disabling Smart Connect / EasyMesh or pinning the handheld to a dedicated 5 GHz or 6 GHz SSID on the main router usually resolves them.
- **Enable Game Mode or Low Latency Mode** on your TV or projector, and turn off motion smoothing and keystone correction. Projectors and TVs can add 40 to 100 ms of display lag outside the streaming pipeline.
- **Keep the handheld screen awake** while casting so Android keeps the game process and controller input at foreground priority.

## Roadmap

### Phase 1: Core streaming prototype (done)

- Zero-copy Vulkan to `MediaCodec` H.264 Constrained Baseline video stream on UDP port 5004.
- On-demand IDR recovery on UDP port 5005 (no periodic 2-second keyframe stalls).
- Lock-free C11 PCM16 audio tap in `engine/host/cast_audio.c` sending 5 ms packets on UDP port 5006, with local handheld speaker muting.
- Standalone zero-dependency Android TV receiver (`tv-app/`).
- Verified live on both Qualcomm system Adreno 830 and Turnip Gen8 V39 Patched.

### Phase 2: One-tap UX and companion display (done)

- Automatic LAN discovery of Peanuts TV receivers using mDNS/NSD (`_peanuts-tv._udp`).
- **Cast to TV** control inside the in-game side panel (`Display` tab) and left game menu, with manual IP fallback and bitrate selection.
- Full-screen companion display (`CompanionPage`) on the handheld while casting, with quick switching between companion, touch controls, and OLED-black battery saver.

### Phase 3: Handheld sleep QoL and controller polish (implemented; device check pending)

- One-tap nearby TV launch banner: when you start a game with Peanuts TV already open on your LAN, a brief tappable banner asks if you want to cast right away (toggleable in Cast options).
- Sleep/wake and app-switch QoL: auto-return to handheld when the TV is gone (or show a quick **Play on Handheld / Resume on TV** choice defaulting to handheld), optional **Stop casting on sleep** setting, temporary normal brightness while the in-game menu is open over OLED Black, IDR-on-resume, encoder-reclaim recovery, optional **Docked mode while casting** (with a hint when casting in Handheld mode), and an optional **Keep casting across games** setting.
- Smooth controller navigation across the Cast to TV controls (including Manual IP dialog A/B buttons) and the broader in-game side panel, plus live **Stream quality** presets (**Smooth** / **Balanced** / **Crisp** / **Max**, 15 to 40 Mbps) adjustable mid-game without restarting the stream and a clearer **Refresh TV** button.
- Static review completed for `CompanionEmbed` touch mapping and CRT filter scaling; live end-to-end check with a full graphical DSMod companion package is pending device connection.

### Phase 4: TV app design, icons and remote controls (implemented)

- Android TV Leanback banner and adaptive app icon matching Peanuts Native's brand and visual design, plus a Peanuts-styled idle/ready screen showing the TV name, LAN IP, mDNS status, active preset summary, and connection tips.
- Two-way disconnect: disconnecting from the TV remote (or exiting the TV app with Back/Home) automatically returns the handheld to its own screen, and stopping from the handheld immediately clears the TV back to its idle screen. A stream-idle watchdog dims with a pause notice after 2 seconds and returns to idle after 12 seconds if packets stop.
- TV remote controls: auto-hiding corner HUD (toggle with remote OK/Info), D-pad settings overlay (Menu/Down: HUD mode, Low Latency vs Wi-Fi Smooth pacing and audio preset, `TV Native` default vs `1080p 60 Hz` display mode, Refresh Stream, and Disconnect Session), and click-free audio fade-in/out transitions.

### Phase 4b: Alignment with the overhauled in-game menu (done)

- Rebased onto the latest runtime and rebuilt the **Cast to TV** and **Cast options** sections as cards with single-stop controller rows, a notched **Stream quality** slider (`Smooth` / `Balanced` / `Crisp` / `Max`), a segmented **Handheld screen** control (`Companion` / `Touch` / `OLED`), and centered dialogs with the TV icon and controller A/B support.
- The nearby TV launch banner now uses the TV icon and respects the app's **Reduced motion** setting.

### Phase 4c: Pre-beta verification and quick-menu declutter (mostly done)

- Live-verified `AVCProfileHigh` + `VBR` and `waitingForIdr` packet-loss recovery from AYN Odin 3 to NVIDIA Shield TV (`dec=1.88-3.88 ms` avg, `0.85-5.39 ms` steady, `59.8-60.0 fps`, `drops=0`, clean recovery after synthetic dropped fragment with zero smearing).
- In-house **Pixel 10 (PowerVR, Android 17)** smoke test passed: zero-copy Vulkan-to-encoder capture works directly with 18 swapchain images (no EGL blit fallback needed) streaming Super Mario Odyssey at 60 fps (`c2.google.avc.encoder`, crisp frame on Shield TV).
- Decluttered the in-game Cast quick menu by moving infrequent setup toggles into a secondary **Cast options** dialog, keeping the top-level quick menu focused on Connect / Stop, Handheld screen, Stream quality, Refresh TV, and Cast options.
- Verified One-menu `Game` tab (`Cast to TV` shortcut), `CastLaunchBanner`, `Stop casting on sleep`, `OLED Black` automatic brightness dim/restore, `Docked mode while casting` (without overwriting saved Handheld mode), Shield TV's 12 s stream-idle watchdog, and live graphical DSMod Metroid Dread companion rendering inside `CompanionEmbed`. Remaining manual checks: sleep/wake prompt, `Keep casting across games` across two game launches, and interactive DSMod map touch + `CompanionCrt`.

### Phase 4d: Pre-beta UX polish, TV polish and critical fixes (done)

- Keep the **Preparing shaders** progress screen visible at normal brightness on the handheld during first-run shader prep (verified live during Breath of the Wild's 17,176-program prewarm), and show a matching **Preparing shaders** card on the TV until gameplay begins (with `"Starting <Game>..."` transition and automatic timeout fallback).
- Added the mobile app's scrolling peanuts background to the TV idle and **Preparing shaders** screens (paused and hidden while streaming), cleared `FLAG_KEEP_SCREEN_ON` on idle so OLED TV screensavers can engage, required double-press `Back` on the TV remote to disconnect cleanly to idle (instead of exiting the app), and requested `AudioFocus` on stream lock.
- Moved the TV app to `dev.peanuts.tv`, displayed the version/build tag and active output resolution next to **TV Native** (for example `TV Native (3840x2160 @ 59.94 Hz)`) on idle and Settings, and replaced technical discovery jargon with plain-English Wi-Fi tips.
- Completed pre-beta compatibility and reliability fixes: explicit BT.709 limited-range color and zero-reorder SPS signaling for non-Shield TVs, Android 8.0+ (`minSdk 26`) support with API 29/30 guards, decoder-gated vendor low-latency hints, and a `KEY_OPERATING_RATE` fallback ladder, versioned reachability handshake (`PNHE`/`PNOK`) with a 4 s `"Connecting..."` timeout, busy/update rows in **Cast to TV**, 30 fps frame-pacing cadence, 6-channel direct-audio downmix, instant audio return on handheld disconnect, and Wi-Fi low-latency locking.

### Phase 5: Community multi-device beta, diagnostics and headphone routing (done; rebased on the runtime branch)

- Automatic Bluetooth / wired headphone routing (`Auto` default): if earbuds, wired, or USB-C headphones are connected to the handheld, audio plays privately there and mutes the TV mid-game without restarting video (manual **TV / Handheld** override inside **Cast options**).
- Lean two-sided `PNST` diagnostics and a 2-second **Test connection** check inside **Cast options**, with 1-tap **Copy diagnostics JSON** (compact ~1 KB summary) and **Share diagnostics JSON** (full scrubbed report including a rolling 120-second handheld and TV streaming-health timeline, TV presentation cadence percentiles, discrete events, and scrubbed host pacing/audio lines) for Discord testing (stripping LAN IPs, Wi-Fi SSID, serials, custom TV names, usernames, local paths, saves, and keys). No post-session nag popups on clean runs; passive prompt only if casting stops due to an encoder error.
- Paired beta release packaging script (`scripts/tv_cast_beta_release.py`) builds and verifies both handheld (`dev.nxnative.android.peanutsdev`, `"Peanuts TV Cast"`) and TV (`dev.peanuts.tv`, `"Peanuts TV"`) APKs from the same `VERSION` and `protocol_v`, emitting `SHA256SUMS.txt`, `RELEASE-NOTES.md`, and an unversioned `peanuts-tv.apk` alias for **Obtainium** (handheld) and one permanent **Downloader** URL (`/releases/latest/download/peanuts-tv.apk` on Android TV). `tv-app` performs zero outbound GitHub HTTP polling.
- **`0.1.1` polish (2026-12-26):** Added a matching **Cast to TV** menu icon (`pis_tv`), renamed the handheld screen-off option to **Blackout**, added backward-compatible paged `PNST` rolling 120-second diagnostics timelines on **Share diagnostics JSON**, and added the unversioned `peanuts-tv.apk` alias for permanent Downloader links. Verified live from the AYN Odin 3 device (`Turnip_Gen8_V39_Patched`, Metroid Dread) to wired NVIDIA Shield TV: clean `tv_trace: null` fallback against `0.1.0` TV, and `100.0%` on-cadence (`iv_p50=16.68 ms`, `iv_p95=16.68 ms`, `iv_p99=16.69 ms`, `iv_max=16.74 ms`, `RTT 4.8 ms`, `0%` loss, zero PII, zero export-time frame drops) on two-sided `0.1.1`.
- **Lifecycle:** Build/`protocol_v` tagging, opt-in diagnostics JSON export, Connection Test, and automatic headphone routing stay permanently for stable (with `Stats HUD` defaulting to `Off`). The beta pre-release channel retires on graduation to stable.
Rebased onto `upstream/dev` (`0.2.3`, `13d0a2f2f`, shader chain `cbe3ef255d8a`) for TV Cast Beta `0.1.0` (`tv-cast-beta-0.1.0`), porting the lock-free audio tap to `engine/host/cast_audio.c` and refresh sync to `engine/gfx/vk_android/vka_present.c` (with default-visibility exports so `libnxhost.so` exposes both hooks). Live-verified on 2026-12-25 with paired `0.1.0` debug APKs from the AYN Odin 3 device (`dev.nxnative.android.peanutsdev`, Metroid Dread, zero shader-version mismatch on `v-cbe3ef255d8a`, 18-image swapchain, both system Adreno 830 and `Turnip_Gen8_V39_Patched`) to a wired NVIDIA Shield TV (`dev.peanuts.tv` `0.1.0`, `OMX.Nvidia.h264.decode`, `TV Native 3840x2160 @ 59.94 Hz`): steady 1080p60 on Adreno 830 (`59.8-60.1 fps`, `enc=9.71-10.39 ms`, `dec=1.23-5.93 ms`, `drops=0`, `aud=1.53-1.54 Mbps`, `under=0`) and Turnip (`59.7-60.2 fps`, `enc=9.46-9.93 ms`, `dec=1.12-1.22 ms` steady, `drops=0`, `aud=1.53-1.54 Mbps`, `under=0`), mid-stream `handheld -> tv -> auto` audio hot-switch with zero encoder restart (`idr=2`), **Test connection** (`RTT 4.4 ms`, p95 `7.5 ms`, `0%` loss) + scrubbed **Share diagnostics JSON** (`rtt_ms=4.36`, `rtt_p95_ms=7.47`, `loss_pct=0.0`, zero PII), `30 fps` lock (`step=2`, `drops=0` steady, `dec=1.22-1.36 ms`) and clean return to `60 fps` (`step=1`) on both drivers, and clean `PNDC` disconnect returning Shield TV to `busy=0`. Earlier runtime-branch testing also covered Pixel 10 (PowerVR, Super Mario Odyssey, `59.8-60.0 fps`, `drops=0`) and Tears of the Kingdom 30 fps (`509/509`, `100.00%` 2-vsync cadence at `33.37 ms`). Only a packaged 6-ch direct-audio title check remains optional.

### Phase 6a: Rust transport (`crates/rt-cast`), pacing and selective NACK

- Move video and control transport into shared Rust (`crates/rt-cast`) for both handheld (`arm64-v8a`) and TV (`arm64-v8a` and `armeabi-v7a` so 32-bit Android TV boxes keep upgrading in place).
- Add sender packet pacing (preventing keyframe Wi-Fi bursts), a small multi-frame reorder buffer, fast selective NACK recovery, and lightweight audio packet redundancy to eliminate pops on busier Wi-Fi while leaving the stereo audio sink unchanged.
- Add pre-Phase-7 TV GPU/RAM capability diagnostics (`PNST`), extensible codec/bit-depth/HDR negotiation in `PNHE`/`PNOK`, padded-resolution crop fixes for non-Shield decoders, and Left/Right D-pad direction fixes in TV app Settings.

### Phase 6b: Native `AAudio` TV sink, adaptive jitter buffer and A/V lip-sync

- Replace Java `AudioTrack` (`~42-47 ms`) with a native `AAudio` low-latency sink (`~15-22 ms`) and automatic `AudioTrack` fallback, plus gentle clock-drift resampling.
- Sync audio and video by sender timestamps so faster audio never gets ahead of video on slower encoders, and show a low-battery warning toast on the TV when the handheld runs low in OLED Black mode.

### Phase 6c: Auto-negotiated 5.1 surround and optional stereo Opus

- Forward true 5.1 LPCM surround sound when casting to a verified 5.1-capable TV, AVR, or eARC soundbar (with an **Auto / Stereo** override in **TV app Settings** for quirky EDIDs).
- Add optional stereo **Opus** compression for congested Wi-Fi if Phase 5 / 6a telemetry shows it is needed (`5.1 Opus` deferred).

### Phase 7: Video clarity, capability-gated TV upscaling and authenticated controller forwarding

- Completed on `feat/tv-cast`: zero-B-frame H.264 High/Main/Constrained Baseline ladder with VBR preference, `PNRF` TV refresh-rate sync (`vka_present.c`), `TvFramePacer` VSYNC pacing, and `waitingForIdr` packet-loss recovery.
- Objective image-quality benchmarking (VMAF/SSIM/PSNR, including double-upscaling checks) and capability-gated hardware-only **10-bit HEVC (`Main10`, falling back to 8-bit HEVC -> H.264)** at `1080p60` (plus optional `1440p60` when rendering natively above 1080p), reducing dark-scene banding on Switch 1 games today while preparing the 10-bit/HDR10 pipeline for future Switch 2 titles (keeping optional flagship `4K60` HEVC for the Switch 2 horizon).
- Capability-gated **TV Upscaling** in **TV app Settings** (`Off (Direct)` default, `SGSR 1 (Sharp)`, and exact `Pixel (Integer)` 2x/3x on 4K TVs, with no sharpness slider). `Off (Direct)` remains the default for lowest latency, weak-stick reliability, and NVIDIA Shield TV's built-in AI-Enhanced upscaling. Upscaling auto-bypasses at 1:1, softens tuning on `720p` streams, clears the Settings dimming overlay for live couch Before/After previews, and saves an automatic `Auto-off` fallback (retryable in Settings) if a weaker TV GPU cannot hold smooth 60 fps.
- Optional **authenticated** TV Bluetooth controller forwarding back to the handheld (post-1.0 track, requiring session pairing so other LAN devices cannot inject input).
