# Rust Core Temporal Upscaler Build Specification

Status: Phase 0 foundation retained (`crates/rt-upscale`, GSR 2 shader fixes, per-caller `dlss_ctx`, `vk-present` `VkQueryPool` profiler, pre-`ovl_draw()` burst PNG capture). Gate 0.5 Tier 1 present-time DIS optical flow was benchmarked on Odin 3 and failed all three kill criteria (**NO-GO: pivoted directly to Tier 2**). Estimated GPU timings, VRAM footprints, and visual outcomes outside Gate 0.5 remain marked as estimated or with "should" until measured on target hardware.

This specification defines a two-tier temporal upscaling architecture for Nintendo Switch 1 (NVN1) games in Peanuts Native, built inside the Rust runtime architecture (`crates/rt-upscale`) with thin Vulkan command-recording bridges under `engine/gfx/vk_android/`. It starts with a mandatory falsifiable **Gate 0.5 spike** to prove whether present-time optical-flow upscaling beats iso-performance `SGSR 1` before committing to the full implementation.

## 1. Branching Strategy (Integration Branch vs `upstream/dev`) & Stacked-PR Delivery

Development branches from the **Rust core integration branch**, not `upstream/dev`.

- The integration branch is 826 commits ahead of `upstream/dev` and already contains the full Rust runtime workspace (`rt-config`, `rt-gpu-hal`, `rt-ir`, `rt-memory`, `rt-rendergraph`, `rt-scheduler`, `rt-pso`, `rt-texture`, `rt-framegen`, `rt-companion`, and `rt-host`) as well as the mechanical guardrails (`scripts/c_subsystem_baseline.json`, `scripts/check_crate_layers.py`, `scripts/check_no_new_c_subsystems.py`, and `scripts/rust_core_gate.py`).
- `upstream/dev` only carries `crates/android-pack-jni` and lacks every runtime crate, `cbindgen` ABI header, and guardrail required to implement this design cleanly.
- This worktree branch (`temporal_upscaler_motion_vectors`) is already based on the integration branch.

### Stacked-PR & Rebase Strategy

Recent history on the integration branch shows heavy churn in `vka_draw.c`, `crates/rt-rendergraph`, and `vka_present.c`, while `vka_dlss.c` and `vka_fsr3.c` are quiet. Split delivery into small, isolated PRs to minimize rebase conflicts:

1. **Gate 0.5 Spike (local / fork validation):** Throwaway-safe 3 to 5 day proof of concept testing Tier 1 against iso-performance `SGSR 1` before landing full PRs.
2. **PR 1 (`rt-upscale` scaffold + thread-safe GSR 2 / FSR 3.1):** Add `crates/rt-upscale`, move `G_TUNES` / overrides / constant math out of `vka_dlss.c`, introduce per-caller contexts, retire hooks, `on_replay` guards, and GSR 2 shader fixes (low-churn files).
3. **PR 2 (HAL probes + `rt-config` zero-idle + gated HID ring):** Extend `PnHalProbeInput` and `PnAdaptiveAdvice` in `rt-gpu-hal`, add `temporal_upscale_active` to `rt-config`, and add the atomic-gated zero-readback HID ring in `hle_hid.c`.
4. **PR 3 (Tier 1 DIS flow + table-driven `vka_present.c` bridge + UI + profiling):** Land clean-room DIS `.comp` sources and generated `&[u32]` Rust arrays, table-driven compute dispatch loop, fused RCAS + pre-rotation final fragment pass, `vk-present` `VkQueryPool` timing, pre-`ovl_draw()` burst capture, and Android UI controls.
5. **PR 4 (external `davdxpx/pnk-crates` schema bump + re-vendor):** Separate upstream PR adding declarative `tupscale_*` profile keys to `pnk-profile`, bumping pinned revisions in `crates/Cargo.toml`, and re-vendoring `third_party/rust-vendor/`.
6. **PR 5 (Tier 2 pre-HUD depth/UBO reprojection):** Land `rt-rendergraph` and `vka_draw.c` Tier 2 hooks once active L6/L8 churn settles. Never mix `games/` profile changes with core PRs (`scripts/check_core_purity.py`).

## 2. Problem Statement & Existing Assets

Switch 2 (NVN2) games that emit `OP_DLSS` already have two production Vulkan temporal upscalers in Peanuts Native, whereas Switch 1 (NVN1) games only have present-time spatial upscalers (`SGSR 1` and `FSR 1`).

| Existing Asset | Location | Role & Reuse |
|---|---|---|
| Snapdragon GSR2 3-pass + RCAS | [vka_dlss.c](../../../../engine/gfx/vk_android/vka_dlss.c), [gsr2_upscale.comp](../../../../engine/gfx/vk_android/gsr2/gsr2_upscale.comp) | Temporal accumulator already wired for NVN2 `OP_DLSS`; core backend for Tier 1 and Tier 2 |
| AMD FSR 3.1.4 | [vka_fsr3.c](../../../../engine/gfx/vk_android/vka_fsr3.c) | Higher-cost temporal backend for Tier 2 / NVN2 |
| Present-time spatial upscalers | [vka_present.c](../../../../engine/gfx/vk_android/vka_present.c), [sgsr.rs](../../../../crates/rt-vk-backend/src/present/shaders/sgsr.rs), [fsr.rs](../../../../crates/rt-vk-backend/src/present/shaders/fsr.rs) | Current Switch 1 fallback; Tier 1 runs in a dedicated `vk-present` command buffer before `present_one()` into a landscape `(dw, dh)` `R8G8B8A8_UNORM` target, followed by a fused RCAS + pre-rotation + letterbox fragment pass in `present_one()` (never running temporal state inside `present_one()` across FrameGen loops) |
| ZeroFG DIS optical flow | [third_party/zerofg/src/df/df_context.cc](../../../../third_party/zerofg/src/df/df_context.cc), [vka_fg_zerofg.c](../../../../engine/gfx/vk_android/vka_fg_zerofg.c) | Apache-2.0 reference design (SHA-256 pinned in `ZEROFG.sha256`; never modified in place and never sharing private pyramids) |
| Mid-frame upscaler interception | [vka_draw.c](../../../../engine/gfx/vk_android/vka_draw.c) (`ndsr_iface`), [vka_ndsr_sgsr.h](../../../../engine/gfx/vk_android/vka_ndsr_sgsr.h) | Proven pattern for replacing an internal game upscale dispatch mid-frame before HUD draws |
| Host-side UBO reads | [vka_draw.c](../../../../engine/gfx/vk_android/vka_draw.c) (`cpu_read`), [vka_mem.c](../../../../engine/gfx/vk_android/vka_mem.c) (`vka_cpu_read_gpu`) | Safe replay-thread inspection of guest UBO memory (already proven by `DM_VK_UB_PEEK`) |
| Input & 200 Hz IMU stamping | [hle_hid.c](../../../../engine/host/hle_hid.c), [input_android.c](../../../../engine/host/android/input_android.c), [motion_fusion.h](../../../../engine/host/motion_fusion.h) | `DM_REC` (`rec_read`) already stamps player-1 input with `dm_guest_frame()` |
| Resolution scaling | [vka_resscale.inc](../../../../engine/gfx/vk_android/vka_resscale.inc) | `DM_RES_SCALE` (0.5x, 0.75x, 1x, 1.25x, 1.5x, 2x) frees fillrate to pay for temporal upscaling |

**Shader chain impact (`DMSH_VK_CHAIN`):** Zero. None of the files hashed by `packer/dmsh_chain.py` or `packer/vk_android_build.py` are modified. Translated game shader libraries remain valid across all devices.

### 2.1 SGSR 1 vs SGSR 2 (GSR 2) and Current UI Gating

- **SGSR 2 and GSR 2 are the same algorithm:** Qualcomm's Snapdragon Game Super Resolution 2 (3-pass temporal compute pipeline: `convert`, `activate`, `upscale` + RCAS). Peanuts Native's UI and source shorten the name to **GSR 2**.
- **SGSR 1** ([sgsr.rs](../../../../crates/rt-vk-backend/src/present/shaders/sgsr.rs)) is a separate 1-pass **spatial** edge-directed fragment shader with no temporal history.
- Both **GSR 2** (`DM_VK_DLSS=3`) and **FSR 3.1.4** (`DM_VK_DLSS=4`) already ship in both the integration branch and `upstream/dev` with live Android UI controls ([DlssTune.java](../../../../app/src/main/java/dev/peanuts/app/DlssTune.java), [GameSettings.java](../../../../app/src/main/java/dev/peanuts/app/GameSettings.java)). Today they are gated strictly to NVN2 `dlss_standin` games (`Prefs.dlssGame`), which is why Switch 1 games only expose spatial `SGSR 1` and `FSR 1`.

## 3. Rust Migration Architecture & Guardrail Compliance

Because `rt-vk-backend` does not exist yet in [crates/Cargo.toml](../../../../crates/Cargo.toml), all new logic, planning, math, state, and generated SPIR-V arrays live in Rust behind a generated `cbindgen` header, following the Strangler-Fig pattern used by `rt-framegen` and `rt-rendergraph`.

```text
  base layer:     crates/rt-config      (PnEngineConfig, PnLiveControls, PnActiveFeatures)
                  crates/rt-gpu-hal     (7 PnGpuBackend profiles, probes, thermal adapt)
                        |
                        v
  runtime layer:  crates/rt-upscale     (NEW: planner, GSR2 tunes, DRS max_render_size,
                  |  |                   table-driven DIS compute-graph plan,
                  |  |                   generated &[u32] SPIR-V modules,
                  |  |                   zero-readback HID gating,
                  |  |                   Tier 2 f64 reprojection math)
                  |  +----------------> crates/rt-host (librt_host.a)
                  v
  cbindgen ABI:   engine/include/pn_upscale.h (exempt from C baseline ratchet)
                        |
                        v
  thin C bridge:  vka_dlss.c / vka_fsr3.c / vka_present.c / hle_hid.c (gated hook)
                  (~40 to 60 line table-driven dispatch loop executing Rust pass plans)
```

### 3.1 Zero-Headroom C Ratchet, `CODEOWNERS` & Table-Driven Dispatch

Every C file touched by this feature currently sits at **0 lines of headroom** in [c_subsystem_baseline.json](../../../../scripts/c_subsystem_baseline.json) (`vka_dlss.c` `258/258`, `vka_fsr3.c` `428/428`, `vka_present.c` `1496/1496`, `vka_worker.c` `474/474`, `vka_ctl.c` `598/598`, `hle_hid.c` `1166/1166`, `vka_draw.c` `4903/4903`, `vka_gsr2_spv.h` `1590/1590`, `vka_tex.c` `6186/6186`, `vka_dev.c` `2112/2112`, `vka_hal.c` `493/493`, `vka.h` `958/958`).

- `scripts/check_c_density.py` mechanically blocks statement-packing onto existing lines.
- `.github/CODEOWNERS` and `.github/workflows/protected-files.yml` protect `scripts/c_subsystem_baseline.json`, guardrail scripts (`check_crate_layers.py`, `rust_core_gate.py`, etc.), and `engine/include/pn_*.h` (only `@igawa6` and `@davdxpx` may modify them; other accounts' PRs touching them are auto-closed).
- **Mitigation:** Shrink existing C files first by moving `G_TUNES`, override parsing, constant/resize math, and descriptor layouts into `crates/rt-upscale`. For Phase 1's ~25 to 30 DIS compute passes, `crates/rt-upscale` returns a **table-driven compute-graph plan** (`{shader_id, bindings[], push_constants[128], dispatch[3], barrier_mask}`) executed by a single ~40 to 60 line C dispatch loop rather than hand-coded Vulkan boilerplate. Coordinate any unavoidable `c_subsystem_baseline.json` or `CODEOWNERS` update (such as `/engine/include/pn_upscale.h`) with maintainers. Long-term, `crates/rt-vk-backend` replaces the C dispatch loop entirely without rewriting `crates/rt-upscale`.

### 3.2 SPIR-V Storage & Licensing Rules

Binary `.spv` blobs embedded via `include_bytes!` are **forbidden**: `scripts/pr_ready.py` rejects `.spv` in its `BINARY` regex, and `scripts/rust_core_gate.py` (`check_lf_only()`) rejects any `0x0D` byte anywhere under `crates/`.

- **Generated Rust text arrays:** Commit GLSL `.comp` sources and generate Rust `&[u32]` text-array modules under `crates/rt-upscale/src/spv/` via a reproducible script.
- **Qualcomm GSR 2 `.comp` sources (BSD-3-Clause):** Keep modified `gsr2_*.comp` files inside `engine/gfx/vk_android/gsr2/` (already in `scripts/check_copyright_headers.py` `SKIP_PREFIXES`), retaining Qualcomm's BSD-3-Clause notice and `gsr2/LICENSE` as required by BSD-3-Clause Condition 1. Update corresponding rows in `peanuts-docs/development/core/ledger/gsr2_*.comp.tsv`.
- **DIS optical-flow `.comp` sources (clean-room `GPL-3.0-only`):** Author clean-room GLSL from the Kroeger et al. (2016) DIS paper under `GPL-3.0-only` (`Copyright (C) 2026 davdxpx`, design credit in `app/NOTICE.md`). Do not copy ZeroFG GLSL into `crates/` (since `crates/` is `GPL-3.0-only` and `check_copyright_headers.py` rejects third-party `Copyright` lines inside `crates/`).

### 3.3 Mandatory Guardrail, Registration & Ledger Checklist

1. **Crate layer registration (`scripts/check_crate_layers.py`):** Add `"rt-upscale": "runtime"` to `LAYERS`. It may depend only on base crates (`rt-config`, `rt-gpu-hal`, `rt-ir`), never on another runtime crate such as `rt-rendergraph`. Summary structs from `rt-rendergraph` cross through the C bridge.
2. **One static library & build wiring:** `crates/rt-upscale` builds as an `rlib`, re-exports `pub use rt_upscale;` in `crates/rt-host/src/lib.rs`, and joins `crates/rt-host/Cargo.toml`, `app/host/CMakeLists.txt` (`PN_RT_PARTS`), `tests/test_rust_libs_mandatory.py` (`RT_PARTS`), `app/build.gradle` (`nxRustAndroid` `inputs.dir`), `scripts/rust_core_gate.py` (`LF_CHECK_ROOTS`), and `.github/CODEOWNERS` (`/engine/include/pn_upscale.h`, maintainer-coordinated). Keep it `cargo fmt --check` clean from commit 1 (never added to `FMT_PENDING`).
3. **Header parity test:** Generate `engine/include/pn_upscale.h` with `cbindgen`, and include a test in `crates/rt-upscale/tests/` verifying byte-for-byte parity with `cbindgen`.
4. **No new C/C++ files (`scripts/check_no_new_c_subsystems.py`):** Zero new `.c`, `.h`, or `.inc` files under `engine/` or `app/host/`.
5. **Function & knowledge ledgers:** Any function or branch moved out of C (`G_TUNES`, `ovr()`, etc.) must receive a `fate=moved` row (`where` + `test`) in `peanuts-docs/development/core/functions/<path>.tsv` (`scripts/check_function_ledger.py`). Open rows in `peanuts-docs/development/core/ledger/` for touched files (`vka_dlss.c.tsv`, `vka_fsr3.c.tsv`, `gsr2_*.comp.tsv`, `vka_present.c.tsv`, `vka_worker.c.tsv`, `vka_ctl.c.tsv`) must stay accurate (`scripts/check_knowledge_ledger.py`).
6. **Configuration, switch tables & layout invariants:** No hot-path `getenv()` (`scripts/check_no_hotpath_env.py`). Register any new `DM_*` switch in both `peanuts-docs/reference/env_switches.tsv` and `peanuts-docs/reference/advanced_settings.tsv` (`packer/env_switches.py --check`, `packer/advanced_switches.py --check`). Preserve `crates/rt-config/src/lib.rs` assertions (`size_of::<PnLiveControls>() == 896`, `size_of::<PnPresentConfig>() == 24`) and `CONFIG_STR_COUNT = 51`. Any default behavior change affecting look or timing requires a `PnEpochGateId` in `crates/rt-config/src/epochs.rs`.
7. **Multi-GPU HAL invariants (all 7 `PnGpuBackend` profiles):** [hal.rs](../../../../crates/rt-gpu-hal/src/hal.rs) defines **seven** backends: `TurnipAdreno`, `QualcommStock`, `MaliStock`, `MaliPanVk`, `XclipseRadv`, `PowerVr`, and `GenericFallback`. Extend `PnHalProbeInput` with `has_push_desc`, `max_push_desc`, `subgroup_supported_stages`, `subgroup_supported_operations`, `storage_ext_fmt`, `shader_float16`, and per-format (`R16F`, `RG16F`, `RGBA16F`, `R8_UNORM`) `STORAGE | SAMPLED | LINEAR` capability bits. Any new `PN_QUIRK_*` bit must gain a non-HAL reader in the same PR (`scripts/check_driver_branches.py`). Extend `PnAdaptiveAdvice` with `upscale_flow_pct` / `fallback_spatial` (or explicitly share existing advice fields) for thermal throttling under `pn_hal_adapt_step`.
8. **Zero idle cost:** Add `temporal_upscale_active: bool` (default `false`) to `PnActiveFeatures` and check it inside `PnEngineConfig::is_zero_idle_cost()`. Guard `hle_hid.c` ring writes and `vka_worker.c` snapshot attachment behind a single relaxed atomic so disabled launches incur zero allocations, zero threads, and zero ring writes.
9. **No title IDs or shader keys (`check_game_ids.py`, `check_shader_keys.py`):** Tier 2 per-game descriptors enter strictly via `.pnk` `profile/runtime.toml` / `games/<title ID>/game.tsv`.

## 4. Gate 0.5 Falsifiable Spike & Go/No-Go Kill Criteria

Before committing to full Phase 0/1 engineering, run a **3 to 5 day throwaway-safe spike** to answer the central product question: *does unjittered post-HUD `DIS Flow -> GSR 2` visibly beat spending the same GPU budget on higher render resolution + `SGSR 1`?*

### Spike Scope

- **Include:** Existing unpacked `RGBA16F` GSR 2 with `ldr_mode` (`tm = 0, itm = 0`) and synthetic `depthclip`, minimal half-res DIS optical flow, non-blocking pre-`ovl_draw()` post-upscale N-frame burst capture, and a `vk-present` `VkQueryPool` timing hook.
- **Exclude:** Output-format packing, Vulkan 1.1 fallback, HID RLS calibrator, FSR 3.1 refactor, split-screen debug divider, and Tier 2 UBO fingerprinter.

### Hard Kill Criteria (Go / No-Go)

Test on **1x 30 fps 3D game**, **1x 60 fps 3D game**, and **1x DRS/TAA 3D game** across System + Turnip drivers. Run the mandatory **iso-performance comparison**: `540p + Tier 1 GSR 2` vs **`720p + SGSR 1`** (or nearest iso-GPU-ms / iso-watt scale) alongside `540p + SGSR 1` and `1080p` native.

**Kill Tier 1 and pivot directly to Tier 2** if any of the following occur:

1. `540p + Tier 1 GSR 2` fails to visibly beat iso-GPU-time `720p + SGSR 1` in static + motion A/B review (especially 30 fps panning and HUD legibility).
2. Unoptimized spike timing projects **> 4.0 ms on Adreno 740** or **> 2.5 ms on Adreno 840** even after estimated ~35 to 45% output-format/fusion savings.
3. 30 fps panning produces distracting HUD halos, ghost trails, or worse shimmer than `720p + SGSR 1`.

If killed, keep Phase 0's thread-safe GSR 2 / DRS fixes and proceed directly to Tier 2 (pre-HUD depth + camera/native MVs + true sub-pixel jitter).

### Gate 0.5 Measured Outcome (NO-GO: Pivot to Tier 2)

Measured on an Odin 3 (Adreno 830 SoC, Turnip Gen8 V41, Super Mario Odyssey, `DM_LSFG=0`, `DM_VK_GPUPROF=60`, locked 59.8 FPS, zero upscaler `[RED]` lines) using the `vk-present` `VkQueryPool` profiler and pre-`ovl_draw()` upright burst captures:

| Scale (input -> output) | `SGSR 1` (mean / p95) | Tier 1 `DIS + GSR 2` (mean / p95) | Breakdown (`flow` / `upscale` / `copy`, mean / p95) | Ratio |
|---|---|---|---|---|
| `640x360 -> 1920x1080` | `0.39 / 0.41 ms` | `4.03 / 4.61 ms` | `1.44/1.50` / `2.22/2.63` / `0.38/0.52` ms | 10.3x slower |
| `1280x720 -> 1920x1080` | `0.43 / 0.46 ms` | `7.50 / 7.57 ms` | `4.57/4.60` / `2.62/2.67` / `0.30/0.33` ms | 17.4x slower |

All three kill criteria triggered:
1. **Image quality loss:** 400% crops showed unjittered Tier 1 GSR 2's isotropic 3x3 kernel produced visible stair-stepping on HUD rings and softer grass/silhouettes than `SGSR 1`'s 12-tap edge-directed kernel at identical input resolution (though temporal accumulation resolved tiny glyphs slightly better).
2. **Post-HUD ghosting:** The `720p` capture caught double-image ghosting on top-right HUD heart icons during a fly-in transition due to post-HUD optical flow lacking real depth and motion vectors.
3. **GPU budget:** Even with estimated ~40% output-format and fusion savings, `720p` (~4.5 ms) exceeds the 2.5 ms Adreno 840 kill threshold.

**Decision:** Throwaway Tier 1 DIS optical-flow shaders, planner, dispatch loop, and `DM_VK_PRESENT_GSR2` were removed. Development pivots directly to **Tier 2** (pre-HUD depth + camera-UBO `f64` reprojection + real sub-pixel jitter), reusing Phase 0's `crates/rt-upscale`, GSR 2 shader fixes (`ldr`, reactive mask, `Wfactor` decay), per-caller `dlss_ctx`, `vk-present` `VkQueryPool` profiler, and pre-`ovl_draw()` burst capture.

## 5. Phase 0: Shared Temporal Upscaler Core & Zero-Readback HID Telemetry

Phase 0 builds the shared foundation reused by Tier 1, Tier 2, and future ML backends.

### 5.1 Thread-Safe Contexts, Descriptor Fallback & Pipeline Cache

- Define `PnUpscaleInput` in `crates/rt-upscale` (`pn_upscale_in` in `pn_upscale.h`) and wrapper `vka_upscale_in` carrying: `color`, `depth` (optional), `motion`, `reactive` (optional), `dst`, `sfmt`, `enc`, source/dest rects `(sx, sy, iw, ih, dx, dy, ow, oh)`, `jitter[2]`, `mv_scale[2]`, and `reset`.
- **Replace static singletons with per-caller context structs (`vka_dlss_ctx` / `vka_fsr3_ctx`):** Today `vka_dlss.c` holds global mutable `D` and `vka_fsr3.c` holds global mutable `F`. Running Tier 1 on `vk-present` while `vk-replay` runs `OP_DLSS` or Tier 2 races and corrupts work images and ping-pong indices unless each caller owns its own context.
- **Guard `vka_dyn_invalidate()` behind `bool on_replay`:** Both `dpass()` (`vka_dlss.c`) and `pass()` (`vka_fsr3.c`) call `vka_dyn_invalidate()`, which mutates unsynchronized replay-thread caches (`DY`, `VB`, `VBC`, `IB`, `g_pd` in `vka_draw.c`). Calling it from `vk-present` races directly with `vk-replay`.
- **Caller-supplied retire hook:** `wimg_get()` (`vka_dlss.c`) and `vka_dlss_fsr3()` (`vka_fsr3.c`) currently call `vka_after(vka_retire_fence(), ...)`, which tracks only `vk-replay`'s fence (`g_cur_fence`). On `vk-present`, deferred frees must track `g_fr[k].fence` (matching `fsr_free(k)` in `vka_present.c`).
- **Pause/resume reset:** Add a `dt_ms > 250` temporal history reset in `vka_dlss.c` (already present in `vka_fsr3.c`).
- **Descriptor-set fallback (`!V.push_desc || V.max_push < N`):** `vka_dlss.c` hard-fails without `VK_KHR_push_descriptor` (breaking older Mali Stock, PowerVR, and `DM_VK_PUSH_DESC=0`), and never checks `V.max_push >= 6`. Add a pre-allocated per-slot `VkDescriptorPool` / `VkDescriptorSet` fallback for both GSR 2 and DIS flow (like `lsfg_chain.c`; never call replay-only `vka_aux_desc_alloc()` from `vk-present`).
- **Shared `VkPipelineCache` & stall guard:** Pass a shared `VkPipelineCache` when compiling GSR 2, DIS, and FSR 3.1 compute pipelines (currently `VK_NULL_HANDLE` in `vka_dlss.c` and `vka_fsr3.c`) and wrap `vk-present` pipeline creation in `vka_gate_host_stall(1)` to avoid tripping GPU gate timeouts on slow compilers (`QualcommStock`, `MaliStock`, `PowerVr`).
- Note `ctl_sync_live_key` in `vka_ctl.c` already syncs `DM_VK_DLSS`, `DM_VK_DLSS_SHARP`, `DM_VK_GSR2_CLARITY`, and `DM_VK_FSR3_SHARP` into `DLSS_LIVE_*` atomics; add them to `g_live[]` so `DM_CTL env` recognizes them cleanly.

### 5.2 Fix Four Concrete GSR 2 / FSR 3.1 Shader Defects

1. **LDR vs linear HDR tonemap toggle (`gsr2_convert.comp`, `dlss_rcas.comp`, `vka_dlss.c`):** `gsr2_convert.comp` unconditionally applies HDR Reinhard tonemapping `c / (max(c) + 1)`, and `vka_dlss.c` hardcodes `pc.itm = 1` in `dlss_rcas.comp`. Feeding Switch 1's `[0, 1]` sRGB-encoded `R8G8B8A8_UNORM` input through HDR tonemapping crushes values to `[0, 0.5]`, halves YCoCg variance (`rectboxvar.x`), skews `boxtol`, and clips/rings bright highlights and white HUD text on inverse tonemap. Add an explicit `ldr_mode` (`tm = 0, itm = 0`) for Tier 1 LDR inputs while keeping `tm = 1, itm = 1` for NVN2 / Tier 2 linear HDR (do not rely on `VK_FORMAT_R8G8B8A8_SRGB` view mutability on arbitrary Switch 1 `UNORM` textures).
2. **DRS `max_render_size` UV scaling:** Remove `vka_fsr3.c`'s `rw != src->w || rh != src->h` subrect rejection; allocate render-resolution images at `max_render_size` and preserve history across dynamic `(iw, ih)` changes. Scale `gsr2_upscale.comp`'s `textureLod(..., Jitteruv, 0.0)` UVs by `renderSize / allocatedSize` and clamp to `(renderSize - 0.5) / allocatedSize`, and apply `cbase` consistently across `InputColor`, `InputVelocity`, and `InputDepth`.
3. **Reactive mask scaling mismatch (`gsr2_activate.comp`, `gsr2_upscale.comp`):** `gsr2_activate.comp` writes `floor(alphamask) + 0.5 * float(...)` while `gsr2_upscale.comp` unpacks `(alphab - fract(alphab)) * 0.001f`, silently zeroing any `R8_UNORM` `[0, 1]` reactive mask below `1.0`. Replace with a clean normalized encoding matching the optional `R8_UNORM` reactive/disocclusion texture (also replacing `vka_fsr3.c`'s 1x1 zero `def_react`).
4. **Permanent `Wfactor` latch bug (`gsr2_upscale.comp`):** Line 63 computes `Wfactor = max(clamp(abs(History.w), 0.0, 1.0), alphamask)` and line 116 writes `Wfactor` verbatim into `HistoryOutput.w` with zero decay. Once a real reactive mask or HUD weight is wired, any pixel that ever triggers `alphamask > 0` permanently disables temporal accumulation until a scene cut. Decay `History.w` each frame instead.

### 5.3 Zero-Readback HID Telemetry (Phase 0/1 Scope)

- Add a lock-free 32-entry ring inside `engine/host/hle_hid.c` (`fill()` and `six_states()`), indexed by `dm_guest_frame()`, gated behind the relaxed atomic `temporal_upscale_active` flag (zero idle cost when OFF).
- Attach the snapshot reference in `vka_worker.c:gpb_present()` onto `job_t` -> `pq_item`.
- In Phase 0/1, use **zero-readback heuristics only** inside `crates/rt-upscale::hid_motion`:
  - `at_rest` stillness lock (suppresses shimmer when sticks/gyro are neutral and frame luma delta is low).
  - Menu button edge (`DM_BTN_PLUS`, `DM_BTN_MINUS`, `DM_BTN_B`, D-pad) + luma-jump cut-reset hint (`reset = 1`).
  - Pan-onset reactivity clamp (tightens variance rejection 16 to 100 ms early at 60 fps, 33 to 100 ms at 30 fps).
- **Deferred to optional Phase 1.5:** Online RLS lag/gain calibration + coarse global optical-flow GPU -> CPU staging readback is **removed from Phase 0/1** to eliminate the broken phase dependency (RLS has nothing to correlate against until Phase 1 flow exists) and avoid unbudgeted GPU -> CPU readback complexity. Only pursue Phase 1.5 if Gate 0.5 / Phase 1 captures show whip-pan coarse-search failures.
- **Why pure HID-to-MV synthesis is rejected:** Nonlinear curves, deadzones, aim acceleration, ADS multipliers, pitch clamps, cutscenes, Z-targeting/lock-on, moving NPCs/particles, baked 2D HUD, and 1 to 3 frame engine-internal lag make direct HID-to-pixel motion synthesis mathematically impossible.

## 6. Phase 1: Tier 1 Universal Present-Time Optical-Flow TSR

Tier 1 is an **opt-in upscaler for 3D Switch 1 games** (never auto-enabled globally over 2D or pixel-art titles).

### 6.1 Canonical `vk-present` Pipeline Topology & FrameGen Policy

1. **Dedicated `vk-present` command buffer (`NFRAME` slots):** Run DIS optical flow + GSR 2 into a landscape `(dw, dh)` **`R8G8B8A8_UNORM`** intermediate image **before** `present_one()` (handling `present_fmt()` aliasing for `A2B10G10R10` window textures). Release `vka_rs_mu` immediately after `vkEndCommandBuffer`, **before** any GPU wait/submit, and replicate `present_one()`'s `vka_tl_wait`, Turnip `vka_gate_drain()`, and `wv[1] <= V.tl_queued` clamp under `V.qmu` to avoid queue deadlocks.
2. **Single fused final fragment pass in `present_one()`:** Swapchain images never carry `STORAGE_BIT`, and `vkCmdBlitImage` cannot apply `g_pre` pre-rotation, `vka_swap_rb()`, or `vka_present_origin_ll()`. Fuse **RCAS + `g_pre` pre-rotation + letterbox + `origin_ll` + `swap_rb`** into one final fragment draw straight into `g_simg[idx]`, eliminating `D.r` and the final blit completely.
3. **FrameGen (`DM_LSFG` / ZeroFG) mutual-exclusion policy:** Tier 1 does **not** share ZeroFG's private luma pyramid (`ZEROFG.sha256` pin + resolution mismatch if upscaling before FrameGen). In Phase 1, whenever FrameGen is active (`DM_LSFG=1`), Tier 1 automatically falls back to spatial `SGSR 1` (preventing both 4x FrameGen 1080p slowdown and synthetic-frame temporal history corruption).
4. **TBDR image layouts & barriers:** Transition sampled intermediate images to `VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL` and use scoped `COMPUTE -> COMPUTE` `VkImageMemoryBarrier`s (matching `lsfg_chain.c`). Never keep ~30 compute passes in `VK_IMAGE_LAYOUT_GENERAL` with `ALL_COMMANDS` `vka_barrier()` calls, which decompress Adreno UBWC / Mali AFBC and stall single-queue GPUs.

### 6.2 Clean-Room Vulkan 1.1/1.2 Flow-Only DIS Compute Chain

Do not modify `third_party/zerofg/`. Implement a clean-room `GPL-3.0-only` DIS flow-only chain (`.comp` sources compiled to generated `&[u32]` Rust modules inside `crates/rt-upscale/src/spv/`), runnable on Vulkan 1.2 without `synchronization2`:

1. **Luma pyramid (`R16_SFLOAT`):** Binomial 4-tap downsample with frame-A bank reuse (rebuild only current frame B each frame).
2. **Static HUD detection:** Fused 4x4-cell logistic static-HUD weight computed every 4 frames to suppress motion bleeding along opaque HUD borders.
3. **Global coarse camera search:** Exhaustive shift search on the coarsest pyramid level (testing `(0, 0)`, previous global shift, and grid candidates; optional HID prior added only if Phase 1.5 is pursued).
4. **Coarse-to-fine 8x8 patch search (stride 4):** 8-lane subgroup shuffle fast path (gated by `rt-gpu-hal` when `subgroupSize >= 8`, compute stage supported, and `VK_SUBGROUP_FEATURE_SHUFFLE_BIT`, without requiring `VK_EXT_subgroup_size_control` on Vulkan 1.2) plus portable workgroup fallback.
5. **Residual-weighted densification & color-guided joint bilateral upsampling:** `RGBA16F` flow images (`.rg` = vector, `.b` = guide luma) snapping coarse flow onto full-resolution object edges.
6. **Scene-cut detection:** Global correlation drop emits `reset = 1.0`.

Do not rely on `B10G11R11_UFLOAT_PACK32` as a storage image (frequently unsupported on Mali/PowerVR).

### 6.3 Flow-Adapted GSR 2 3-Pass

- Feed backward flow `F10` (B -> A) in render-resolution pixels with `mvs = (1/iw, 1/ih)`. Preserve the exact net sign cancellation in stock GSR 2 (`-2.0 * -0.5 = +1.0` -> `PrevUV = ViewportUV + vel * mvs`).
- **Synthetic disocclusion shader change:** Stock `gsr2_activate.comp` overwrites `MotionDepthClipAlphaBuffer.z` (`depthclip`) and forces `0.0` when `depth <= 1e-5`, and `gsr2_convert.comp` reads `InputDepth` unconditionally. Add a synthetic-disocclusion branch in `gsr2_activate.comp` (plus dummy/optional depth binding in `gsr2_convert.comp`) packing **forward-backward loop error `|F10 + F01(x + F10)|` + photometric mismatch `|Y_B(x) - Y_A(x + F10)|`** into `depthclip` while preserving `LumaHistory` anti-flicker. Compile updated SPIR-V via `glslc -O --target-env=vulkan1.1 -mfmt=num` and emit into `crates/rt-upscale/src/spv/` (avoiding `vka_gsr2_spv.h`'s exact `1590`-line ceiling).
- Note `gsr2_upscale.comp` clamps `Biasmax_viewportXScale = min(outputSize.x / renderSize.x, 1.99)`, slightly capping bias on exact `2.0x` (`540p -> 1080p`) upscales.
- Keep `jitter = (0, 0)` by default. Host `VkViewport` jitter is NOT enabled in Tier 1 because it desynchronizes `gl_FragCoord` from unjittered `InvViewProj` in deferred renderers, conflicts with native TAA, and triggers a DIS jitter-absorption trap on static HUD pixels.
- Evaluate `mediump` / FP16 ALU and `hcr` tuning so Mali and Adreno 740 are not choked by 16-tap `texelFetch` `HCR` at 1080p.

### 6.4 Corrected VRAM Budget, Slab Pooling & Trim Lifecycle

Stock `vka_dlss.c` allocates 10 raw `RGBA16F` images via `vkAllocateMemory()` (invisible to `texlimit` and never freed on disable or trim):
- `540p -> 1080p`: `87.0 MiB` (`6 * 3.96 + 4 * 15.82`)
- `720p -> 1080p`: `105.5 MiB` (`6 * 7.03 + 4 * 15.82`)
- `1080p -> 1440p`: `~207 MiB`

**60 to 73% of that VRAM is the 4 output-res `RGBA16F` buffers (`63.3 MiB` at 1080p).** For Phase 1 LDR:

1. **Target output-res buffers first:** Store `h[0]/h[1]` and `e` as **`R8G8B8A8_UNORM`** (`Co+0.5, Cg+0.5` bias: mandatory Vulkan 1.0 storage, linear, and UBWC/AFBC) and eliminate `D.r` via the fused RCAS + rotate pass. That drops output-res VRAM from `63.3 MiB` to **`23.7 MiB`** (saving **~40 MiB + 1 full-res pass**) cleanly without `R32_UINT` complexity.
2. **Slab allocation & VRAM accounting:** Sub-allocate DIS + GSR 2 work images from 1 to 2 pooled `VkDeviceMemory` slabs (gating `VK_IMAGE_CREATE_ALIAS_BIT` aliasing off when `PN_QUIRK_NO_IMAGE_ALIASING` is set on `MaliStock` and `PowerVr`), and report allocated bytes to `vka_mem_grew()` / `texlimit`.
3. **Teardown on disable / surface loss / low memory:** Free work slabs and fall back to spatial `SGSR 1` on live disable, `swap_destroy(1)`, `pn_hal_os_trim_level() >= 15`, and `PnMemPressure::Critical`.

| Component (540p -> 1080p, Optimized LDR) | Passes | Est. VRAM | Est. Adreno 840 | Est. Adreno 740 | Est. Mid Mali |
|---|---|---|---|---|---|
| DIS flow-only | ~25 to 30 compute | ~5.5 MB | ~0.8 to 1.5 ms | ~1.5 to 2.8 ms | ~2.5 to 4.5 ms |
| GSR 2 3-pass (`UNORM` output) + fused RCAS/rotate | 3 compute + 1 frag | ~47 MB | ~1.0 to 1.8 ms | ~1.8 to 3.2 ms | ~2.8 to 4.8 ms |
| **Total Tier 1** | **~28 to 33 compute + 1 frag** | **~53 MB** | **~1.8 to 3.3 ms** | **~3.3 to 6.0 ms** | **~5.3 to 9.3 ms** |

### 6.5 Hardware Compute Target: Adreno GPU vs Hexagon NPU

- **Hexagon NPU offload is rejected for GSR 2 and DIS optical flow.** Neither workload contains dense INT8/FP8 `GEMM` or neural-network convolutions accelerated by Hexagon HVX/HMX. Both rely on hardware Texture Mapping Unit (TMU) bilinear and Catmull-Rom sampling, UBWC-compressed `VkImage` access, and GPU subgroup shuffles. Exporting frames from Adreno to detiled linear `dma-buf` memory, synchronizing across GPU -> DSP -> GPU fences, and re-tiling adds an estimated ~1 to 2 ms of overhead, matching or exceeding running GSR 2 directly on Adreno.
- **Async compute overlap (future work):** `engine/gfx/vk_android/vka_dev.c` currently creates only a single queue (`queueCount = 1`), and `prefer_async_compute` remains in `RESERVED_PROFILE_FLAGS` in `scripts/check_driver_branches.py`. Multi-queue async compute overlap is future work outside Phase 0/1.

## 7. Phase 2: Tier 2 Pre-HUD Depth/UBO Reprojection TSR

Tier 2 targets "Topology 1" games (titles with an internal pre-HUD scene -> window upscale, DRS blit, or TAA pass) to achieve true sub-pixel super-resolution with native-resolution HUD composition.

- **Mid-frame interception & scene boundary:** Reuse the `ndsr_iface` replacement pattern in [vka_draw.c](../../../../engine/gfx/vk_android/vka_draw.c). Extend `crates/rt-rendergraph` to emit scene target, primary depth attachment, active DRS viewport subrect, and depth-direction facts (`DY.dc` + `clear_ds`) via summary structs across the C bridge.
- **Camera matrix extraction & `f64` reprojection:** Read pass-invariant camera `ViewProj` UBOs via `cpu_read` / `vka_cpu_read_gpu` (or 64-byte `vkCmdCopyBuffer` for GPU-written UBOs). Compute `clipToPrevClip = prevVP * inv(curVP)` in **64-bit `f64`** inside `crates/rt-upscale`. Run 1 render-res compute pass (`tupscale_mv.comp`, estimated ~0.2 ms) outputting `SynthMV` (`R16G16_SFLOAT`, `prevUV - curUV`, pure rotation on far plane), `RevDepth` (`R32_SFLOAT`, inverting `1.0 - depth` for Standard-Z), and optional `ReactiveMask` (`R8_UNORM`).
- **Hybrid native velocity buffers:** Fuse engine-native velocity buffers (UE4/UE5, id Tech 7, Frostbite) via format encoding, scale/bias, and Y-sign descriptors. For UE4 `R16G16_UNORM`, fall back to camera-matrix depth reprojection whenever the pixel holds the `0.0` static sentinel.
- **Jitter & negative LOD bias:** Reuse native TAA Halton jitter when present; otherwise allow opt-in host Halton(2,3) jitter via `VkViewport` (forward renderers) or shadowed `ViewProj` + `InvViewProj` UBO poke (deferred renderers), paired with negative `mipLodBias = -log2(out_w / render_w)` in [vka_tex.c](../../../../engine/gfx/vk_android/vka_tex.c) (`.mipLodBias = bias`).
- **External `davdxpx/pnk-crates` contract dependency:** `pnk_profile::convert_game_tsv` currently rejects unrecognized keys (`ConvertError::UnknownKey`), `compile_profile_bin` drops `policies.gpu.extra`, and `crates/rt-config/src/parse.rs` ignores `gpu.extra`. Adding declarative `tupscale_hook`, `tupscale_cam`, `tupscale_native_mv`, `tupscale_jitter`, and `tupscale_depth` keys requires a prerequisite upstream PR in `davdxpx/pnk-crates`, bumping the 4 pinned revisions in `crates/Cargo.toml`, re-vendoring `third_party/rust-vendor/`, and updating `games/game.py`, `scripts/pr_ready.py`, and `app/NOTICE.md`.
- **Estimated mobile budget (720p -> 1080p):** ~1.4 to 2.4 ms with GSR 2 (5 compute passes), ~2.7 to 4.7 ms with FSR 3.1 (9 to 10 compute passes).

## 8. Phase 3: Future ML Backend Slot (FSR 4.1 Lite INT8 / W8A8)

AMD's compact INT8 / W8A8 FSR 4.1 Lite model is an upscaler **backend**, not a motion-vector source: it consumes jittered color, `1x FLOAT` depth, `2x FLOAT` motion vectors, and jitter (all transitioned to `VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL`).

- Slots directly behind Phase 0's `PnUpscaleInput` interface for Switch 2 `OP_DLSS` and Switch 1 Tier 1 / Tier 2.
- On Snapdragon devices, zero-copy `dma-buf` -> `VkBuffer` offload to the Hexagon NPU is explicitly targeted here (dense INT8 CNN/U-Net convolutions estimated ~5 to 10 ms on mobile GPU shaders justify an estimated ~0.5 to 1 ms `dma-buf` handoff on Hexagon HMX).
- Proprietary weights must never be committed to the repository; any loader should follow the user-supplied pattern used for `Lossless.dll`.

## 9. Android UI & UX Surface Specification

Switch 1 Tier 2 temporal upscaling is unified into the existing **`Upscaler`** row (`ndsr_choice2`, `GameUpscaler.MODES`, `Recommend.UPSCALERS`, `ctl/Settings.UPSCALERS`) as **`SGSR 2 (temporal 3D, sharp, smooth)`** (index `5`, key `sgsr2`), matching the **`SGSR 1`** naming right above it. This keeps one clear upscaler picker for players both globally (`Settings › Upscaler`) and per-game (`Game settings › Upscaler` and the live in-game `SidePanel`).

- **Factory default stays safe (`SGSR 1`, `DM_VK_TUPSCALE=0`):** Index `4` (`SGSR 1`) remains `MODE_DEFAULT`, so out of the box there is zero idle Tier 2 cost until the player chooses `SGSR 2` globally or for a game.
- **Dedicated switches (isolated from NVN2 `DM_VK_DLSS`):**
  - `DM_VK_TUPSCALE` (live, default **`0` = Off**): `0` off (zero idle cost, trims work images on live disable), `1` Snapdragon GSR 2 with depth + camera-UBO reprojection, Halton(2,3) sub-pixel jitter and negative `mipLodBias` (opt-in via Advanced switches or verified `.pnk` game profiles), `2` GSR 2 without host jitter or LOD bias (the safe default emitted when `SGSR 2` is selected in the UI, avoiding deferred-lighting floor shimmer and native-TAA double-jitter).
  - `DM_VK_TUPSCALE_SHARP` (live, `0..100`, default **`0` = Off**): RCAS sharpening for Tier 2 (`0` skips the `~0.52 ms` RCAS pass on packed LDR targets and avoids double-sharpening with `SGSR 1`; NVN2 `DM_VK_DLSS_SHARP=15` stays untouched).
  - Reuses `DM_VK_GSR2_CLARITY` (live, `0..4`, default **`2` = Balanced**).
- **Global & per-game UI (`MainActivity.java`, `GameSettings.java`, Picture section):**
  - Main row: **`Upscaler`** now ends with **`SGSR 2 (temporal 3D, sharp, smooth)`** (`ndsr_choice2 = 5`). Global `Settings › Upscaler` sets the default for every game (while `DlssTune.presentOf(5)` maps cleanly to `SGSR 1` present scaling on Switch 2 `dlssGame` titles).
  - Conditional `.sub()` / settings rows (shown only when `SGSR 2` is selected): **`Motion clarity`** (global `gsr2_clarity`, default `Balanced`) and **`Temporal sharpness`** (global `tupscale_sharp`, default `Off`).
  - Registered in `GameAreas.java`, `GameHelp.java`, `SettingsSections.java`, `SettingsHelp.java`, and `Prefs.GAME_SETTINGS` (`ndsr_choice2`, `gsr2_clarity`, `tupscale_sharp`).
- **Live in-game visibility (`SidePanel.java`, Performance tab):**
  - Shown for every Switch 1 game (`!simple`) **independent of `Native.ndsrStatus()`**, pushing `DM_VK_NDSR`, `DM_VK_NDSR_SHARP`, `DM_VK_FSR`, `DM_VK_FSR_SHARP`, `DM_VK_PRESENT_NEAREST`, `DM_VK_PRESENT_SGSR`, `DM_VK_TUPSCALE`, `DM_VK_GSR2_CLARITY`, and `DM_VK_TUPSCALE_SHARP` live via `ctl.txt`.
- **Composability:**
  - **With `SGSR 1` at present:** Choosing `SGSR 2` sets `DM_VK_TUPSCALE=2` and keeps `DM_VK_PRESENT_SGSR=1` underneath, so 2D games and unsupported passes automatically fall back to `SGSR 1` screen scaling. When `dw == cw` (for example BotW `1080p` on a `1080p` panel), `vka_present.c` automatically bypasses spatial scaling. When `dw > cw` (for example `900p` SMO on `1080p` or `1080p` BotW on `1440p`), Tier 2 runs pre-HUD (`1:1` DLAA on SMO, `720p -> 1080p` on BotW) and `SGSR 1` handles the final window-to-display stretch until Phase E (selective-`dst`) lands.
  - **With FrameGen (`DM_LSFG`):** Unlike killed Tier 1, Tier 2 runs pre-HUD on `vk-replay`, so it composes cleanly with FrameGen.

## 10. Milestone Checklist, CI Gates & A/B Verification Protocol

### Host & CI Checks (Required per PR)

```sh
python3 scripts/rust_core_gate.py --offline
cargo fmt --manifest-path crates/Cargo.toml --all -- --check
cargo test --manifest-path crates/Cargo.toml --workspace --locked
cargo clippy --manifest-path crates/Cargo.toml --workspace --all-targets -- -D warnings
python3 scripts/check_crate_layers.py
python3 scripts/check_no_new_c_subsystems.py
python3 scripts/check_c_density.py
python3 scripts/check_function_ledger.py
python3 scripts/check_knowledge_ledger.py
python3 scripts/check_core_purity.py
python3 scripts/check_copyright_headers.py
python3 scripts/check_no_hotpath_env.py
python3 scripts/check_driver_branches.py
python3 scripts/check_game_ids.py
python3 scripts/check_shader_keys.py
python3 packer/env_switches.py --check
python3 packer/advanced_switches.py --check
python3 -m unittest tests/test_rust_libs_mandatory.py
python3 packer/vk_android_build.py --digest
python3 -m unittest packer/tests/test_docs.py
python3 scripts/docs_style.py <base> HEAD
```

Confirm `packer/vk_android_build.py --digest` is unchanged before and after every phase.

### Device Validation & Iso-Performance A/B Protocol

- Run on a **test app** (never the release `dev.nxnative.android.peanuts` install) with a copied save and **`DM_LSFG=0`** during the core upscaler matrix.
- Test both the **System driver** and a **Turnip driver** across four required game profiles:
  1. **30 fps 3D game** (2x inter-frame displacement stress test for optical flow)
  2. **60 fps 3D game** (baseline motion clarity & frame-budget test)
  3. **DRS/TAA 3D game** (verifies `dw == cw` behavior and checks for double-TAA ringing)
  4. **2D / pixel-art negative control** (verifies Tier 1 does not auto-enable or corrupt pixel grids)
- Evaluate the **mandatory Iso-Performance Matrix** on a 6-inch 1080p panel (~367 PPI):
  - `540p + Tier 1 GSR 2` vs **`720p + SGSR 1`** (or nearest iso-GPU-ms / iso-watt scale) vs `540p + SGSR 1` vs **`1080p` native** baseline.

#### 4-Condition Capture Matrix & Tooling Fixes

| Condition | Capture Method | What It Proves |
|---|---|---|
| **Static scene** (thin fences, grass, power lines, UI text) | Non-blocking post-upscale 1080p PNG capture + 400% desktop crops; **sharpening parity** (`RCAS=0` baseline + matched perceptual sharpness across `SGSR 1` fixed `EdgeSharpness=2.0`, `FSR 1` `0.841`, `GSR 2` `0.15`) + LPIPS/VMAF alongside PSNR/SSIM | True edge sharpness, RCAS ringing, HUD text crispness without sharpening bias |
| **In-motion pan** (repeatable scripted stick sweeps via `tools/nxrun`, see [TESTING.md](../../android/TESTING.md)) | Non-blocking post-upscale N-frame burst ring (16 to 30 frames) + temporal high-frequency flicker variance | Temporal anti-shimmering, motion clarity, character trailing, disocclusion lag, HUD haloing |
| **Menu / cut transition** (scripted `+` / pause toggle) | 3 consecutive frames from the async burst ring | Verifies HID menu-cut reset kills transition ghosting |
| **Performance & thermal soak** (~20 s steady soak past level load) | **`vk-present`-owned `VkQueryPool`** per `g_fr[k]` slot read back after `vkWaitForFences(g_fr[k].fence)` (not `vka_gprof.c`), avg/p95 FPS, VRAM/RSS delta, SoC watts & temperature | Exact GPU pass ms (`SGSR 1` vs `DIS Flow` + `GSR 2`), zero new `[RED]` lines, and iso-performance winner |

#### Required Capture & Profiling Additions (Do Not Rely on `screencap` or `vka_gprof.c`)

- **Replace `adb screencap`:** `adb exec-out screencap -p` is asynchronous with `vkQueuePresentKHR` and captures `ovl_draw()` overlays and SurfaceFlinger scaling. Implement a non-blocking **post-upscale N-frame ring capture recorded before `ovl_draw()`** (while `vka_ctl.c`'s existing `screenshot` remains pre-scale).
- **Add `vk-present` `VkQueryPool`:** [gpu_marks.rs](../../../../crates/rt-vk-backend/src/diag/gpu_marks.rs) only records timestamps on `vk-replay`'s `g_cb` command buffer, so `DM_VK_GPUPROF` is a silent no-op on `vk-present`. Add a lightweight per-`g_fr[k]`-slot `VkQueryPool` gated by `DM_VK_GPUPROF` to measure `SGSR 1`, `DIS Flow`, and `GSR 2` passes accurately.

## 11. Measured Implementation Status, Gaps & 1440p/4K Roadmap (Phases 0-C)

### 11.1 Gate 0.5 & Architecture Pivot

- **Tier 1 present-time DIS optical flow was killed (NO-GO) and stripped cleanly.**
- **Tier 2 pre-HUD depth + camera-UBO `f64` reprojection** is implemented in `crates/rt-upscale` (`gsr2.rs`, `t2.rs`, `spv.rs`, `png.rs`) with packed LDR GSR 2 (`rgb10_a2` history + `rgba8` opaque output + optional RCAS skip), Halton(2, 3) sub-pixel jitter, and negative `mipLodBias`. Dead Phase 0 modules (`prof.rs`, `xform.rs`), unused `Gsr2Convert`/`Gsr2Activate` Tier 2 pipelines, and the duplicate `G_TUNES` table in `rt-vk-backend` have been pruned.
- On `9f970b3a2`, Tier 2 orchestration, viewport jitter, sampler mip LOD bias, and post-upscale burst PNG capture live in `crates/rt-vk-backend` (`exec/upscale.rs`, `dynamic.rs`, `texture/samplers.rs`, `present/burst.rs`) backed by `crates/rt-upscale`, leaving only thin C forwarders under `engine/gfx/vk_android/` with zero new C subsystems and zero `c_subsystem_baseline.json` exceptions.
- `vka_dlss.c` restores the `DM_VK_PUSH_DESC=0` (`vka_aux_desc_alloc`) descriptor-set fallback, `VkPipelineCache`, and `vka_mem_grew()` accounting; `exec/upscale.rs` adds a lock-free `T2_NEEDS_CLEANUP` fast path on `pn_vkb_t2_note_draw`, critical OS trim teardown (`pn_hal_os_trim_level() >= 15`), and a `T2_RS.shaders_unscaled` guard deferring live `0 -> 2` selective-`dst` promotion until the next start when shaders loaded without res-scale.
- `python3 packer/vk_android_build.py --digest` remains unchanged at `df9ea1d5d178` on `9f970b3a2` (`a1e5a4fe0612` on the earlier `acb9a1be5` base).
- All 18 `rt-upscale` unit tests, `clippy -D warnings`, `check_no_new_c_subsystems`, `check_c_density`, `check_function_ledger`, and `check_copyright_headers` pass.

### 11.2 Measured Hardware Results (Adreno 830, `DM_LSFG=0`)

| Driver / Test | Game / Engine | Hook & Formats (`gl_depth / rev_z / sfmt -> dfmt`) | Tier 2 GPU ms | FPS | Replay CPU (T2 vs Stock) | Notes |
|---|---|---|---:|---:|---:|---|
| **Turnip Gen8 V41 (`660 MHz`)** | BotW (`720p -> 1080p`, `sharp=15`) | `1280x720 -> 1920x1080` (`1 / 0`) | `2.37` | `59.8` | - | `t2conv 0.232 + act 0.372 + up 1.114 + rcas 0.519 + copy 0.135` |
| **Turnip Gen8 V41 (`660 MHz`)** | BotW (`720p -> 1080p`, `sharp=0`) | `1280x720 -> 1920x1080` (`1 / 0`) | `1.85` | `59.9` | - | RCAS skipped (~31% faster than Phase A `RGBA16F`) |
| **Turnip Gen8 V41 (`660 MHz`)** | BotW (`720p`, `DM_VK_PUSH_DESC=0`) | `1280x720 -> 1920x1080` (`1 / 0`) | `1.85` | `59.8` | `8.6 ms` | `push_desc=0 packed_ldr=1` (`vka_aux_desc_alloc` verified) |
| **Turnip Gen8 V41 (`660 MHz`)** | BotW (`900p`, `vka_tex_own` check) | `1600x900 -> 1920x1080` (`1 / 0`) | - | `60.1` | `8.2 ms` | **0** `[RED] vk: zero-shared image` lines |
| **Turnip Gen8 V41 (`660 MHz`)** | BotW (`720p`, peak fast pan) | `1280x720 -> 1920x1080` (`1 / 0`) | `1.91-1.96` | - | - | Peak MAE `9.23` Stock / `10.90` T2; Laplacian `7.43 -> 17.45` (`+135%`), zero ghosting |
| **System Qualcomm (`1100 MHz`)** | BotW (`720p -> 1080p`, `sharp=15`) | `1280x720 -> 1920x1080` (`1 / 0`) | `1.55` | `58.8` | - | `~1.24 ms` at `sharp=0`; pixel-identical to Turnip, zero upscaler `[RED]` lines |
| **Turnip Gen8 V41 (`660 MHz`)** | Super Mario Odyssey (EPD `sead/agl`) | `1600x900 -> 1600x900` (`1 / 0 / 64 -> 64`) | `1.95` | `59.9` | `5.8 ms` vs `5.5 ms` | MRT/HDR guard fixed exposure blowout; 2-float UBO pre-filter eliminated CPU overhead |
| **Turnip Gen8 V41 (`660 MHz`)** | Yoshi's Crafted World (**UE4.18**) | `1268x716 -> 1920x1080` (`0 / 1 / 44 -> 37`) | `2.03` | `59.8` | `4.2 ms` vs `4.3 ms` | First non-Nintendo engine auto-hooked via Path B (`Proj + ViewProj`) with zero per-game code |
| **Turnip Gen8 V41 (`660 MHz`)** | Metroid Dread (MercurySteam) | Skipped safely after `dl_ready()` | - | `59.8` | - | Camera UBO detected; `1600x900` hook rejected safely |
| **Turnip Gen8 V41 (`660 MHz`)** | Tears of the Kingdom (EPD + FSR1, **Phase C**) | Skipped safely (title screen, HDR `122`) | - | `59.8` | - | `1600x896 -> 1920x1080` uses HDR `B10G11R11_UFLOAT_PACK32`, skipped prior to Phase D HDR path |
| **Turnip Gen8 V41 (`660 MHz`)** | Tears of the Kingdom (**Phase D HDR, title**) | `1600x896 -> 1920x1080` (`1 / 0 / 122 -> 122`) | `3.45` | `60.0` | `4.2 ms` vs `4.2 ms` | Linear HDR Reinhard tonemap + unpacked `RGBA16F` GSR 2 + RCAS `itm=1` (`t2conv 0.378 + gact 0.625 + gup 1.613 + rcas 0.521 + copy 0.312`); clean exposure, zero `[RED]` lines |
| **Turnip Gen8 V41 (`832 MHz`)** | Tears of the Kingdom (**Phase D HDR, in-game**) | `1600x896 -> 1920x1080` (`1 / 0 / 122 -> 122`) | `2.36` | `49.4` | `9.9 ms` | Same-scene A/B/C (7,358-7,366 draws, `t2conv 0.292 + gact 0.511 + gup 0.933 + rcas 0.413 + copy 0.21`): `sharp=0` anti-aliases cleanly (`|L|` `-0.8%` to `-4.8%`); `sharp=15` beats Stock (`+11.9%` shield/bow, `+24.3%` dragon/stone, `+39.1%` cobblestone). 5-condition flicker burst (`4` frames each, cobblestone `300x180`): jittered `=1` caused `0.327-0.374` `mean\|df\|` (`p99 3.47-5.19`) regardless of clarity/sharp, while no-jitter `=2` (`sharp=15`) matched Stock at `0.0010` (`p99 0.00`), boosted cobblestone `\|L\|` `+26.7%` (`11.12` vs `8.78`), and halved Link/shield shimmer (`0.1827` vs `0.3904`) |
| **Turnip Gen8 V41 (`660 MHz`)** | BotW (**Phase D default-OFF + live**) | `1600x900 -> 1920x1080` (`1 / 0 / 64 -> 64`) | - | `60.0` | - | Default-OFF verified (0 upscaler init over 2,209 frames); live `DM_VK_TUPSCALE=1 -> 0 -> 1` clean with zero `[RED]` lines |
| **Turnip Gen8 V41 (`660 MHz`)** | Super Mario Odyssey (**Phase D regression**) | `1600x900 -> 1600x900` (`1 / 0 / 64 -> 64`) | - | `60.0` | - | HDR->LDR tonemapper (`122 -> 64`) remains rejected; clean exposure, zero `[RED]` lines |

- **Where visual impact is highest:** sub-1080p games without built-in TAA (for example BotW `540p`/`720p -> 1080p`: Laplacian sharpness `+60-67%` static, `+135%` in fast pan).
- **Where visual impact is subtler:** `1:1` DLAA on `900p`/`1080p` titles (edge shimmer reduction in motion rather than still-frame sharpness) and UE4 titles that already run built-in TAA plus heavy depth-of-field blur.

### 11.3 Honest Gaps & Post-v1 Follow-Up Backlog

1. **Linear HDR upscale path (`B10G11R11_UFLOAT_PACK32` / `RGBA16F`):** *Implemented & verified in Phase D* (`tupscale_mv.comp` optional Reinhard tonemap when `hdr_tm == 1`, `pn_upscale_t2_fmt_mode` allowing matching HDR pairs only on true upscales `dw > iw || dh > ih`, unpacked `RGBA16F` GSR 2 + `dlss_rcas.comp` `itm = 1` or inline `params.tm == 2` un-tonemap). Verified on Tears of the Kingdom (title and in-game, 1080p and 1440p).
2. **Avoid double-jitter on native-TAA engines:** Skip injecting host Halton(2, 3) viewport jitter whenever `pn_upscale_t2_scan_ubo` detects non-zero projection-matrix jitter (`|p[2]| > 1e-4 || |p[6]| > 1e-4`, such as UE4 TAA titles).
3. **`mediump` / FP16 ALU optimization in `gsr2_upscale.comp`:** *Implemented & verified in the 2-pass optimization pass* (`#ifdef GSR2_FAST_T2` uses `mediump` ALU with `highp` UVs/motion, 5-tap cross, and factored `exp2`). Non-Tier-2 stock NVN2 paths remain isolated in `#else` matching `vka_gsr2_spv.h` / `vka_dlss_fsr.h`.
4. **Metroid Dread post-`dl_ready()` rejection audit:** Add a one-line rejection reason log/counter to confirm which filter (`fmt_mode` vs `cv`/`dv`) skipped its `1600x900` pass.
5. **Additional non-Nintendo engine validation:** Test Next Level Games and UE4.27 titles once packs are staged on the test device.

### 11.4 Phase E Roadmap: Selective-`dst` Higher-Res Upscaling (`900p -> 1080p`, `1440p` / `4K` & Peanuts TV)

- **Why this is the next phase:** On sub-1080p-swapchain Switch 1 games (such as docked Super Mario Odyssey, which draws 3D + HUD into a `1600x900` swapchain target), Tier 2 today runs `1:1` DLAA (`900p -> 900p`, `mipLodBias = 0.0`) before `vka_present.c` runs spatial `SGSR 1` `900p -> 1080p`. Similarly, QHD+/4K phones and Peanuts TV (`1440p`/`4K`) currently scale the `<= 1080p` swapchain target spatially in `vka_present.c`. Turning on `DM_RES_SCALE` today scales the heavy 3D scene pass too (defeating the performance savings), and `vka_draw.c` currently passes unscaled guest `rt->depth->d.width/height` into `vka_dlss.c`, so `DM_RES_SCALE != 1` misses the `im->w == T2.iw` match.
- **Estimated scaled cost (from measured Adreno 830 `1080p` timings; `gsr2_upscale.comp` scales ~linearly with output pixel count):**

| Target Output | Pixels vs 1080p | Est. Tier 2 GPU Cost (System / Turnip) | Packed VRAM (`H0/H1/Out`) | Practical Use |
|---|---:|---:|---:|---|
| **`1080p`** (2.07 MP) | `1.0x` | `1.24-1.55 ms` / `1.85-2.37 ms` | `~25 MB` | Safe default for every 60 fps handheld and phone |
| **`1440p`** (3.69 MP) | `1.78x` | `~2.2-2.8 ms` / `~3.3-4.2 ms` | `~44 MB` | Sweet spot for QHD+ phones and `1440p` Peanuts TV |
| **`4K`** (8.29 MP) | `4.0x` | `~5.0-6.2 ms` / `~7.4-9.5 ms` | `~100 MB` | Good for 30 fps games on 4K TV; too heavy for 60 fps until `mediump`/FP16 or NPU |

- **Recommended user-facing policy:** Default to **`Auto (1080p cap)`** so QHD+/4K phones and 4K TV casts do not silently spend excessive GPU time on upscaling and break 60 fps pacing. Expose a user-settable output cap (`1080p`, `1440p`, `4K`, `Match Display` / Peanuts TV stream resolution) via `DM_VK_TUPSCALE_RES` (`auto | native | 1080 | 1440 | 2160 | display`).
- **Fused 2-pass SGSR 2 baseline (`61e731d36`, Odin 3 `Turnip_Gen8_V41`, `660 MHz`, `1080p`):**
  - BotW Docked (`1600x900 -> 1920x1080`): **`1.39 ms`** total (`sharp=0`, 2-pass: `1.24 ms` compute + `0.15 ms` blit, **-48.9%** vs 4-pass `2.72 ms`) or **`1.88 ms`** (`sharp=15`, 3-pass: `1.75 ms` compute + `0.13 ms` blit, **-30.9%**).
  - TotK Docked HDR (`1600x896 -> 1920x1080`): **`1.87 ms`** total (`sharp=0`, 2-pass inline inverse-tonemap: `1.57 ms` compute + `0.30 ms` blit, **-38.7%** vs 4-pass `3.05 ms`), `59.8 fps`, `4.2 W`.
- **Phase E Selective-`dst` Status (Implemented & Verified on Odin 3, `Turnip_Gen8_V41`, `660 MHz`, `DM_VK_TUPSCALE=2`, `sharp=0`):**
  1. Rational scale packing `(num << 12) | den` (`crates/rt-texture/src/res_scale.rs`, preserving legacy quarter encoding) and `pn_tex_rs_can_image` eligibility helper.
  2. Lock-free `T2_RS` selective-`dst` filter (`crates/rt-vk-backend/src/exec/upscale.rs`), `DM_VK_TUPSCALE_RES` live switch (`crates/rt-config`), and `Output target` UI in `MainActivity`, `GameSettings`, and `SidePanel`.
  3. Unconditional `vka_rs_mu` lock in `vka_present.c` (with `trylock` in `vka_tex_rs_t2_set` to prevent AB-BA deadlock) so held swapchain targets promote without skipping passes.

| Test Case (Phase E, Odin 3 `Turnip_Gen8_V41`, `660 MHz`) | Hook (`sel_dst=1`) | Tier 2 GPU ms (compute + blit) | FPS | Scaled Images | Scale-downs / Skips | Power |
|---|---|---:|---:|---:|---:|---:|
| **SMO Docked** (`DM_VK_TUPSCALE_RES=auto`) | `1600x900 -> 1920x1080` (`x1.20`) | - (title/load profile) | `59.8` (`1% low 56`) | `1` (`8.0 MiB`) | `0 / 0` | `3.6 W` |
| **BotW Docked** (`DM_VK_TUPSCALE_RES=1440`) | `1600x900 -> 2560x1440` (`x1.33`) | **`2.16-2.33 ms`** (`1.90-1.97` + `0.26-0.36`) | `29.9` | `4` (`56.5 MiB`) | `0 / 0` | `3.9 W` |
| **BotW Docked `4K`** (`DM_VK_TUPSCALE_RES=2160`) | `1600x900 -> 3840x2160` (`x2.00`) | **`4.53 ms`** (`0.37` + `3.45` + `0.70`) | `29.9` (`1% low 27`) | `4` (`127.1 MiB`) | `0 / 0` | `4.2-5.0 W` |
| **BotW Docked System Qualcomm** (`800.72`, `1100 MHz`, `1440`) | `1600x900 -> 2560x1440` (`x1.33`) | **`1.45 ms`** (`0.24-0.25` + `0.96` + `0.24-0.25`) | `29.9` (`1% low 23`) | `4` (`56.5 MiB`) | `0 / 0` | `4.7-6.3 W` |
| **BotW Live Disable** (`env DM_VK_TUPSCALE=0`) | Demoted cleanly at frame `1632` | GPU busy `15.6 -> 13.6 ms` (`-2.0 ms`) | `30.0` | demoted | `0` `[RED]` | `4.3 W` |
| **TotK Docked HDR** (`DM_VK_TUPSCALE_RES=1440`) | `1600x896 -> 2560x1440` (`x1.33`, `hdr=1`) | **`2.56-2.66 ms`** (`2.05-2.11` + `0.50-0.55`) | `59.8` (`1% low 58`) | `4` (`56.5 MiB`) | `0 / 0` | `4.3-4.8 W` |

- **No-jitter `FastLanczos` kernel fix (5-tap `GSR2_FAST_T2`, verified on Odin 3):**
  - Without per-frame subpixel jitter (`DM_VK_TUPSCALE=2`, `jitterOffset == (0, 0)`), narrowing `Biasmax_viewportXScale` by `outputSize / renderSize` caused inter-texel pixels to stay at `Upsampledcw.w <= 0` every frame above `1.2x` (`22%` at `1440p`, `45%` at `4K`), creating dark-clamped edge dots and staircase blocks on both Turnip and Qualcomm System drivers.
  - Setting `Biasmax_viewportXScale = 1.0` when `all(equal(InputJitter, vec2(0.0)))` and falling back to `rectboxcenter` when `Upsampledcw.w <= 1e-4` (keeping the 5-tap cross) eliminated the artifacts across all three runs:
    - **Turnip 1440p**: `2.12-2.32 ms` (`vka_dlss.c:109` `1.87-1.96 ms` + `vka_dlss.c:114` `0.25-0.36 ms`), `0` `[RED]`.
    - **System Qualcomm 1440p**: `1.45-1.46 ms` (`vka_dlss.c:109` `1.21-1.22 ms` + `vka_dlss.c:114` `0.24 ms`), `sel_dst=1`, `0` `[RED]`.
    - **Turnip 4K**: `4.25-4.35 ms` (`vka_dlss.c:109` `3.72-3.82 ms` + `vka_dlss.c:114` `0.53 ms`), `sel_dst=1`, `0` `[RED]`.

- **Zero-Quality-Loss 2-Pass Shader Optimizations (verified on Odin 3, `Turnip_Gen8_V41`, BotW 60 fps, `DM_VK_TUPSCALE=2`, `sharp=0`, `PN_GPU_FLOOR_BEAT=0`):**
  - **1-pass LDS-tiled fusion experiment (rejected & reverted):** Fusing Pass 1 + Pass 2 into a single `6,215`-word compute shader with 2 `barrier()` stalls and `2.3 KB` LDS cut Adreno 830 wave occupancy and regressed GPU time by **`+28%` to `+42%`** (`1080p`: `1.75-1.95 ms` vs `1.37 ms` at `660 MHz`; `1440p`: `2.41-2.52 ms` at `832 MHz` vs `1.94 ms` at `734 MHz`). Stay on 2-pass.
  - **Bit-exact 2-pass optimizations (kept):**
    - `gsr2_upscale.comp` (`#ifdef GSR2_FAST_T2` only): eliminated dead `alphab`/`Wfactor`/`history_value`/`alphamask`/`tcontribute` paths (Tier 2 always writes `0.0` to `.w`), collapsed duplicate `HCR(PrevUV)` calls into one branch (skipping the bilinear fetch when `hcr_w >= 1.0`), unrolled the 5-tap cross with batched `texelFetch` and factored out `exp2(o2 * curvebias_l2)`, omitted UNORM-impossible `isnan`/`isinf` checks under `GSR2_FAST_T2 && GSR2_PACKED_LDR`, and wrote `0.0` to `HistoryOutput.w`. SPIR-V shrank: `GSR2_UPSCALE_PACKED_SPV` `4440 -> 3998` words (`-10.0%`), `GSR2_UPSCALE_SPV` `4384 -> 4239` words (`-3.3%`).
    - `tupscale_mv.comp`: batched `InputColor` + 5 `InputDepth` fetches, skipped dead HDR tonemap/NaN-Inf check on `raw` under `T2_YCC_RGB10A2`, unrolled the 5-tap depth reduction, and dropped unused `prev.z`. SPIR-V grew due to the depth unroll (`T2_CONV_PACKED_SPV` `1933 -> 2287`, `T2_MV_SPV` `1934 -> 2534`), with Pass 1 GPU time unchanged/slightly faster (`0.361 -> 0.360 ms` at `1080p`, `0.327-0.335 -> 0.324-0.325 ms` at `1440p`).

| Configuration (BotW Great Plateau, `60 fps`, `Turnip_Gen8_V41`) | Pass 1 (`tupscale_mv`) | Pass 2 (`gsr2_upscale`) | Blit (`dlss_blit`) | Total Tier 2 | vs 2-Pass Baseline | GPU Clock | FPS / Power |
|---|---:|---:|---:|---:|---:|---:|---:|
| **Baseline 2-pass `1080p`** (unoptimized 2-pass) | `0.361 ms` | `0.859 ms` | `0.15 ms` | `1.37 ms` | - | `660 MHz` | `59.8 fps` / `6.1-7.5 W` |
| **Fused 1-pass `1080p`** *(reverted)* | - | `1.61-1.79 ms` | `0.15-0.16 ms` | `1.75-1.95 ms` | `+28% to +42%` | `660 MHz` | `59.8 fps` |
| **Optimized 2-pass `1080p`** (optimized 2-pass) | `0.360 ms` | **`0.748-0.752 ms`** | `0.15-0.16 ms` | **`1.27 ms`** | **`-0.10 ms` (`-7.3%`)** | `660 MHz` | `59.8 fps` / `6.0-6.9 W` |
| **Baseline 2-pass `1440p`** (unoptimized 2-pass) | `0.327-0.335 ms` | `1.364-1.376 ms` | `0.24 ms` | `1.94 ms` | - | `734 MHz` | `59.8 fps` / `7.6-8.3 W` |
| **Fused 1-pass `1440p`** *(reverted)* | - | `2.17-2.26 ms` | `0.24-0.26 ms` | `2.41-2.52 ms` | `+24% to +30%` | `832 MHz` | `59.8 fps` / `8.5-9.2 W` |
| **Optimized 2-pass `1440p`** (optimized 2-pass) | `0.324-0.325 ms` | **`1.186-1.199 ms`** | `0.25-0.26 ms` | **`1.77 ms`** | **`-0.17 ms` (`-8.8%`)** | `734 MHz` | `59.8-60.0 fps` / `8.0-8.6 W` |

  - `0` upscaler/ctl/fps `[RED]` lines; screenshots visually identical to baseline at `1080p` and `1440p`.

## Back to feature index

- [Core Feature Engineering Docs](README.md)
- [Core Architecture Handbook](../README.md)
