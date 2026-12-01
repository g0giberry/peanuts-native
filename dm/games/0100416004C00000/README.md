# DOOM (`0100416004C00000`)

<!-- PEANUTS: a Peanuts Native profile and note (Banana Native has none for this title). -->

Update 1.4.1 (`v327680`), SDK 6.4.0, NVN 53.313. id Tech 6 engine with Wwise audio and Bink (`.bik`/`.bk2`) videos. Modules: `main`, `sdk`, `rtld`, 0-byte `subsdk0`.

**Status (current): plays on Android.** Verified on an AYN Odin 3 (Adreno 830) on both `Turnip_Gen8_V39-patched` (11+ min run across 30 fps and 60 fps caps) and Qualcomm `V@0800.72` (system driver, 30 fps and 60 fps caps) with 0 skipped draws, 0 missing shaders, and 0 unexpected `[RED]` lines.

## Builds

| Version | Module | Build ID |
|---|---|---|
| 1.4.1 (v327680) | `main` | `c638a0730217792b1ceaecf0d635f410` |
| 1.4.1 (v327680) | `sdk` | `e29be8ad6778527aa248310d0c71a8a5` |

## What it needs

| Setting | Where | Why |
|---|---|---|
| `mem_reserve 0x100000000`, `mem_alias 0x10000000`, `mem_stack 0x10000000`, `mem_used 0x5800000`, `app_pool 0xCD500000` | `game.tsv` | `main` sets a heap up to pool minus 64 MB minus 42 MB bss |
| `sys_resource 0x0` | `game.tsv` | NPDM declares no system resource |
| `place_join_mb 1024` | `game.tsv` | Coalesce placed memory allocations into 1 GiB regions |
| `modules main sdk` | `game.tsv` | Active guest modules |
| `option DM_VK_UBWC_RAWVIEW` (`recommend any`) | `game.tsv` | `computedeferredcomposite_cs` reads the `B10G11R11_UFLOAT_PACK32` HDR target as an `R32_UINT` storage image; without uncompressed raw views, binding 7 is unbound and the 3D scene renders dark |
| `option DM_VK_CS_IMG_ALIAS` (`recommend any`, `#982`) | `game.tsv` | `computedeferredcomposite_cs` reads `serial 2` via `R32_UINT` while writing it via `B10G11R11`; reading from a scratch copy prevents Adreno per-wave read-write bloom flashes |
| `option DM_VK_LRZ_TOUCH` (`recommend driver.id=8`, `#1145`) | `game.tsv` | Qualcomm's system driver (`driverID` 8) leaves stale LRZ bins across depth-buffer switches, causing 8x8 blocky corruption on world geometry and weapons |
| `option DM_VK_DLOOP_KEEP` (`recommend driver.id=8`, `#1318`) | `game.tsv` | Qualcomm's system driver (`driverID` 8) lacks `VK_EXT_attachment_feedback_loop_layout`, so Pre-Z depth-sampling draws split into 1-draw passes without `DM_VK_DLOOP_KEEP=1` |

No game-specific rewriter patches are needed.

## Files and shaders

- Shaders live in `base/gameresources_003.patch` (`\x05SER` `.index`/`.pindex` + `.patch` `.sb` GLSLC outputs), extracted by `dm/gfx/tools/shader_split.py`.
- 863 shaders: 262 vertex, 560 pixel, 6 geometry, 35 compute; 584 variation pairs; 35 compute answers (`1,189` SPIR-V modules in `dmsh_vk.lib`).
- **Fast Prepare ([`shader_files.tsv`](shader_files.tsv)):** The [targeted shader split](../../../android/SHADERS.md#targeted-split) scans `1` of `343` RomFS files (`base/gameresources_003.patch`) on `1.4.1`. On a PC against the `.nup`, the full split took `26.23 s` and the targeted split took `0.75 s`; all four generated tables (`shader_map.tsv`, `shader_facts.tsv`, `shader_pairs.tsv`, `pso_pairs.tsv`) match byte for byte.

## Frame rate

- **Default 30 fps (`fps_limit 30`), with `20–60` fps and `Game owned` unlocked via `fpslocker` rows** (adapted from [masagrator's FPSLocker Warehouse config](https://github.com/masagrator/FPSLocker-Warehouse/blob/v4/SaltySD/plugins/FPSLocker/patches/0100416004C00000/C638A0730217792B.yaml) with every BSS offset verified in `main`'s `.rela.dyn`): `com_adaptiveTick=1` (`@0x66b1560`), `com_adaptiveTickMinHz=15` (`@0x66b3eb8`), `com_adaptiveTickMaxHz` (`@0x66b3f50`/`+4`), dynamic resolution budgets `rs_raiseMilliseconds` (`@0x593e9ec`, `0.966x`) and `rs_dropMilliseconds` (`@0x593e954`, `0.99x`), and `flag_cap_u8` at `@0x7377d64` (`0:30`) so fixed-speed scripted scenes (cutscenes, imp deaths, Praetor suit, Bink intro) lock back to 30 fps while normal gameplay runs up to 60 fps with live switching between numeric caps and no code patches.
- **Odin 3 (Adreno 830), baseline shader library (`v-c1eff1d2d8c1`, `863` shaders / `1,189` modules):**
  - **Turnip (`driverID` 18, `Turnip_Gen8_V39-patched`, `Mesa 27.0.0-devel`, `vk.api 1.4.367`, auto-recommended `DM_VK_UBWC_RAWVIEW=1` + `DM_VK_CS_IMG_ALIAS=1`):** 11.0 min (`36,556` frames, `150` dropped, 0 unexpected `[RED]`), normal 1:1 game speed at both caps: at **30 fps** default cap (~85 s), median `29.9 fps` (`29.9–30.1` steady), GPU busy median p50/p90 `8.7/11.7 ms`, replay recording median `11.3 ms`; at **60 fps** cap (~575 s), median `60.7 fps` (`60.3–60.9` steady), frame time p50 `16.48 ms` / p95 `16.56 ms` (worst `7,907.7 ms` during level load), GPU busy median p50/p90 `9.9/11.7 ms`, replay recording median `5.6 ms`. Peak memory: `3,549 MiB` process footprint (`3,501 MiB` median), `1,775 MiB` GPU memory (`1,737 MiB` median).
  - **Qualcomm system driver (`driverID` 8, `V@0800.72`, auto-recommended `DM_VK_UBWC_RAWVIEW=1` + `DM_VK_CS_IMG_ALIAS=1` + `DM_VK_LRZ_TOUCH=1` + `DM_VK_DLOOP_KEEP=1`):** 2.8 min (`8,371` frames, `171` dropped, 0 unexpected `[RED]`), normal 1:1 game speed at both caps: at **30 fps** default cap, `29.7–30.1 fps` (median `29.9 fps`), GPU busy median p50/p90 `15.8/19.7 ms`, replay recording median `12.2 ms`; at **60 fps** cap, median `57.9 fps` (`60.7 fps` max), overall frame time p50 `16.49 ms` / p95 `19.9 ms` (worst `1,321.8 ms` during level load), GPU busy median p50/p90 `10.7/13.4 ms`, replay recording median `7.5 ms`. Peak memory: `2,441 MiB` process footprint (`2,366 MiB` median), `1,746 MiB` GPU memory (`1,692 MiB` median). Earlier bring-up (`uac.nvncap` `nxreplay`): `DM_VK_DLOOP_KEEP=1` reduced passes `304 -> 87` (`16.41 -> 14.57 ms` GPU).

## Found on this game

- [Simultaneous depth-read and depth-write draws splitting Pre-Z into 1-draw passes (Android)](../../../docs/reference/rendering.md#simultaneous-depth-read-and-depth-write-draws-splitting-pre-z-into-1-draw-passes-android) (`#1318`): Pre-Z geometry shaders (`38d8127afde928b3`, `ffdce93f088cbe5c`, `e174c6bd26026776`) sample the active `1280x720` depth buffer while writing depth, previously triggering `R.dread` pass splits after every draw (`467 -> 63` passes / `40.4 -> 60.7 fps` on Qualcomm); `DM_VK_DLOOP_KEEP=1` keeps the pass open on Qualcomm (`driverID` 8).
- [Stale LRZ bins across depth-buffer switches on Qualcomm's driver (Android)](../../../docs/reference/rendering.md#stale-lrz-bins-across-depth-buffer-switches-on-qualcomms-driver-android) (`#1145`): caused 8x8 / 8x4 blocky artifacts across world geometry and weapon on Qualcomm's system driver until `DM_VK_LRZ_TOUCH=1` (switch-only flush) was enabled for `driverID` 8.
- [Cross-format in-place compute storage image aliasing (Android)](../../../docs/reference/rendering.md#cross-format-in-place-compute-storage-image-aliasing-android) (`#982`): `computedeferredcomposite_cs` (`7376789d2f755269`) reads `serial 2` (`B10G11R11`) via `R32_UINT` (`binding 7`) while writing `serial 2` via `B10G11R11` (`binding 8`), causing `8x4` wave/tile corruption (`65024` white/green bloom flashes) on Adreno until reading from a cached copy (`DM_VK_CS_IMG_ALIAS=1`).
- **Packed 32-bit float formats bound as integer storage images (`DM_VK_UBWC_RAWVIEW`, `06756fbf`):** `computedeferredcomposite_cs` reads the `1280x720` `VK_FORMAT_B10G11R11_UFLOAT_PACK32` HDR target through an `R32_UINT` storage image view; without uncompressed raw views, binding 7 was left unbound and the 3D scene rendered too dark on both drivers.
- [Primitive restart enabled on non-strip and non-fan topologies](../../../docs/reference/rendering.md#primitive-restart-enabled-on-non-strip-and-non-fan-topologies) (`#1143`): id Tech 6 leaves NVN primitive restart index `0xffff` set across `TRIANGLE_LIST` draws.
- [Single-lane subgroup rewrite leaving subgroup capabilities on geometry stages](../../../docs/reference/shaders.md#single-lane-subgroup-rewrite-leaving-subgroup-capabilities-on-geometry-stages) (`#1142`): caused Qualcomm Pre-Z geometry-shader indirect draws to produce `0/32` non-zero counts, and GS passthrough linking duplicated existing `Location` inputs.
- [Unfenced `nvnSyncWait` returning timeout on early spin](../../../docs/reference/nvn-objects.md#unfenced-nvnsyncwait-returning-timeout-on-early-spin) (`#1144`): unblocks DOOM's render thread before its first `nvnWindowAcquireTexture`.

## Open

- **Bink intro videos (`Boot_Sequence.bik`):** `ctl-shot` framebuffer capture during playback (`1280x720` Y + `640x360` U/V double-buffered `R8` textures) is tear-free; visual tearing during intro stems from presentation timing while initial loading / background asset streaming triggers heavy write-protection faults (`~505k-813k` faults during `Boot_Sequence.bik`).
- **Large joystick deadzone feel:** The host's default 10% deadzone (`DM_PAD_DEADZONE=0.1` in `dm/host/android/input_android.c`) stacks with DOOM's own large internal radial deadzone, leaving a wide zone where small stick tilts do not register. Under **Settings > Advanced > Input**, lowering `DM_PAD_DEADZONE` (e.g., `0.02` or `0` on Hall-effect sticks) and setting `DM_PAD_ANTI_DEADZONE` (e.g., `0.30`, `#1055`) compensates for the game's internal deadzone.
