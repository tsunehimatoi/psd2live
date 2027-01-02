<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/RUNTIME.md) · **English** · [한국어](../../ko/spec/RUNTIME.md) · [日本語](../../ja/spec/RUNTIME.md)

# PSD2Live Runtime

[Documentation](../README.md) · [`.p2lrt` 2.0 Format](P2LRT_V2.md) · [Export Targets](EXPORT_TARGETS.md)

`runtime/` is a standalone Rust library (MIT) for playing PSD2Live-compiled `.p2lrt` models (parameter-driven deformation, physics, and motion clips), exposed to other languages and engines via a C ABI. The editor invokes the exact same library through `:format-eval` (JDK 25 Foreign Function & Memory API).

## Architecture and Build

### Three-Tier Design Overview

`.p2lrt` and `p2l-runtime` use a three-tier architecture that stays bit-identical to core evaluation when extensions and host overrides are off:

1. **Cubism-equivalent Core + Sidecars**: Covers parameters, warp/rotation/blend-shape deformers, meshes, Glue, draw tree, pendulum physics (`PHYS`), motion clips, procedural behaviors, and sidecar chunks (`EXPR`/`HITA`/`UDAT`/`POSE`/`CEXT`). Bit-exact with `.moc3` evaluation when extensions and overrides are disabled; the optional clean-room `cubism-host` loads user-supplied Core `.moc3` models through the same API.
2. **Low-level Host Overrides & Fine-grained Control**: Built for host orchestration and direct editor binding, providing staged updates (`p2l_update_stages`), parameter overrides (`p2l_set_parameter_override`), `Rig`/`Part`/`Mesh` opacity and color overrides, mesh draw-order and touch-policy overrides, bulk clearing and parameter reset (`p2l_clear_overrides`, `p2l_reset_parameters`), O(1) `*_index` lookups, occupied rect clusters (`p2l_occupied_rects`), sleep telemetry (`p2l_frame_telemetry`), and custom allocators (`p2l_set_allocator`).
3. **Optional Advanced Extensions & Cross-cutting Renderers**: Attaches native bones and skinning (`BONE`/`SKIN`), XPBD cloth simulation and collisions (`SIMS`/`COLL`/`MCOL`/`WALL`), logic graph VM (`GRPH`), and dynamic external surfaces (`SURF`) on the `H1`–`H6` hooks defined in [P2LRT_V2.md](P2LRT_V2.md), rendered across CPU software rasterization (`p2l_render`) and 6 native GPU backends.

### Components and Build

| Component | Location | License |
| --- | --- | --- |
| `.p2lrt` writer & `p2lrt` export target | `:targets:runtime` (`P2lrt`, `P2lrtTarget`) | MIT |
| Reader, evaluator, physics, clips, C ABI | `runtime/` (crate `p2l-runtime`, cdylib + staticlib) | MIT |
| C header | `runtime/include/p2l_runtime.h` | MIT |
| JVM bindings | `:format-eval` (`P2lRuntime`, `NativeGeometryEvaluator`) | MIT |
| Web player | `:targets:web` (export target `web`: HTML, `p2l.js`, WASM build) | MIT |
| Godot 4 node `P2LCharacter` | `runtime/godot/` (GDExtension, Godot 4.3+), demo in `runtime/godot/demo/` | MIT |

- **Build, features & pruning**: Run `cargo build --release` in `runtime/` to produce the shared library (`p2l_runtime.dll` on Windows; release profile enables LTO and `strip = "symbols"`). Default features are `["host-allocator", "gpu-all"]`, where `gpu-all` enables all six granular GPU backends (`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`); pass `--no-default-features` to select only the backends you need or `--features host-allocator` for a slim `-lite` evaluation + CPU `p2l_render` build (disabled `p2l_gpu_create_*` symbols stay exported as ABI-preserving stubs returning `NULL`). The Godot 4 extension (`runtime/godot/Cargo.toml`) uses `default-features = false`. Gradle's `buildRuntime` builds and bundles it automatically when `cargo` is available, falling back to `fetchPrebuiltRuntime` or the editor evaluator otherwise. `P2lRuntime.locate()` searches system property `psd2live.runtime.library`, env var `PSD2LIVE_RUNTIME`, system property `psd2live.runtime.dir`, app resources, and the absolute directories in `java.library.path` (never the working directory).
- **Editor integration & standalone desktop host (`native/desktop-host`)**:
  - Export baking (Spine, DragonBones, glTF, Unity) prefers `NativeGeometryEvaluator`; software preview compiles in the background via `NativePreview` and switches to the runtime (disable with `-Dpsd2live.preview.runtime=false`).
  - Desktop edit canvases and preview viewports drive pure 2D layered mesh scenes through `p2l-runtime` native GPU backends (Windows Direct3D 12 / Direct3D 11, macOS Metal, OpenGL 3.3 / ES 3.0, Vulkan 1.1+, plus software fallback) following the header compositing rules. Desktop GUI-specific Skiko window interop probes and zero-copy GPU editor vector overlays live in the separate `native/desktop-host/` crate (`psd2live_desktop_host`, built via `buildDesktopHost` or fetched via `fetchPrebuiltDesktopHost`; bundled only in desktop distributions and never in headless packages or MIT `p2l-runtime`). Advanced mode enables skinning and exact links; the preview physics toggle steps real-time simulation via `p2l_update_stages(dt, P2L_STAGE_SIM)` while preserving workspace-composited physics without double-stepping.
  - A standalone lightweight cross-platform previewer [`p2l-player`](https://github.com/tsunehimatoi/p2l-player) (MIT, no JVM required) is also built on `p2l-runtime`.

## `.p2lrt` Format Overview

Little-endian binary compactly storing compiled IR (canvas, parameters, parents-first deformers, parts, meshes, glue, draw tree, texture pages, physics groups, motion clips, and parameter roles) with index-based references:

- Writes version 2 by default (chunk TOC, 16-byte alignment, CRC, string table, typed arrays, `PGUI` / `META`, core native primitives `BONE` v2 / `INFL` / `SLCE`, and optional extension chunks; see [P2LRT_V2.md](P2LRT_V2.md));
- Export option `v1` writes the sequential v1 stream; `compress` (plus `zstd` for zstd) compresses shrinking chunks; `compact_floats` encodes positions and UVs with `f16` / `unorm16`; `strip_names` removes display names; `hidden_parts` / `hidden_meshes` / `guide_parts` filter hidden objects via shared visibility pruning;
- The reader (`runtime/src/rig/`, `container.rs`) parses both v1 and v2 into one `Rig` struct, strictly validating bounds, alignment, and lengths, skipping unknown optional chunks and rejecting unknown required chunks.

## Evaluation Rules

Outputs each mesh's canvas-pixel vertices (Y-down), opacity, multiply/screen colors, and draw order:

- **Parameters**: Clamped to valid range; repeat parameters wrap only out-of-range values while keeping endpoints intact.
- **Keyform grids**: Multilinear interpolation; snaps directly to keys within `0.001`; missing sparse cells contribute zero without renormalizing weights; flag channels take the greatest key ≤ current value.
- **Warps**: Bilinear or `(1,0)–(0,1)` diagonal triangle interpolation inside the unit square; extends via virtual outer cells within `[-2, 3]²` and falls back to the 4-corner average affine frame beyond.
- **Rotation deformers**: Angle equals keyform angle plus base angle. Under a rotation parent, composes transform, angle, and scale (adding 180° on parent vertical flip or negative scale); under a warp parent, keeps a rigid frame with mapped origin, angle following the `v` direction 0.1 above origin, and scale inherited from the nearest ancestor rotation.
- **Blend shapes**: Linearly blended between adjacent parameter keys (neutral and empty keys contribute nothing), scaled by piecewise-linear limit-parameter weights, adding deltas relative to rest pose.
- **Opacity, Glue, and Draw Order**: Normal deformer cascades preserve non-negative multiplied opacity (without early upper clamping), clamping to `[0, 1]` at blend-shape deformers and final mesh/slice output (part opacity does not multiply into mesh opacity, and zero-opacity offscreen isolated groups are culled directly). Glue pulls vertex pairs after all deformations by weight × intensity (supporting Cubism v5+ Glue Blend Shapes). The draw tree sorts each group's children by evaluated draw order (`floor(value + 0.001)`, ties keep tree order); hidden meshes are skipped.

## Advanced Mode, Physics, Clips, and Procedural Behaviors

- **Advanced mode** (off by default, enabled via `p2l_set_advanced`; bit-identical to core evaluation when off; layouts in [P2LRT_V2.md](P2LRT_V2.md)):
  - Runtime skinning (`P2L_SKIN`): Two-bone linear blend plus between-key arc correction, exact at baked keys; supports virtual bones and `p2l_bone_*` queries;
  - Exact links (`P2L_EXACT_LINKS`): Circular-arc interpolation for co-circular pivots;
  - Live simulation & collisions (`P2L_SIM` / `P2L_COLLISION`): Runs baked simulations live using the same XPBD solver as the editor with circles, tapered capsules, and ArtMesh CCD colliders across three modes (`Exclude` swept 2D CCD, `SideEnvelope` 2.5D layered cloth-over-body, and `OneWayFloor` support shelf). Mesh-bound collider endpoints support local offsets rotated with the mesh so colliders can extend outside incomplete meshes. Also supports interactive soft cloth grabbing (`p2l_sim_grab_*`) and auto-decaying external inertia (`p2l_inject_external_force`).
- **Physics**: Compatible with Cubism `physics3.json` semantics (midpoint normalization, fixed-step interpolation, angle-only output scaling, reset after > 5 s), supporting vertical (Y) inputs/outputs (`PHYS` v2), custom gravity/wind (`PHYS` v3), runtime wind override (`p2l_physics_wind`), and stabilization (`p2l_physics_stabilize`).
- **Motion clips**: Supports linear, restricted Bezier, stepped, and inverse-stepped curves; single-layer playback with cosine crossfades, and multi-layer playback up to `P2L_MAX_LAYERS` (16) with priority management.
- **Procedural behaviors & logic graph**: Eye blink (`EyeBlink`, `p2l_blink_settings`, automatically inhibited when expressions close eyes), breathing (`Breath`), gaze follow (`look_at`, attenuated at large head turns), and lip sync (`lip_sync` / `p2l_lip_sync_samples`); optional AOT expression graph and anti-snap state machine VM (`GRPH`) running with zero heap allocations. Update order: clips → logic graph → expressions → procedural behaviors → physics → deformation & live sim.

## C ABI (Current Version 1.10)

The header defines `P2L_ABI_VERSION_MAJOR = 1` and `P2L_ABI_VERSION_MINOR = 10`; hosts check compatibility via `P2L_ABI_COMPATIBLE(p2l_abi_version())` (219 pure exported C functions total, with zero Skiko, editor overlay, or desktop-only hooks):

- **Core flow (1.0)**: `p2l_rig_load` / `p2l_rig_load_ex` → set pose (`p2l_parameter_values` / `p2l_set_parameter`) → `p2l_update(dt)` or `p2l_evaluate` → read vertices/colors/opacity/draw order and textures (`p2l_texture_png` / `p2l_texture_info`). Supports expressions (`p2l_expression`), hit testing (`p2l_hit_test`), user data (`p2l_mesh_user_data`), and mutually exclusive poses (`p2l_pose_show`).
- **ABI 1.1**: Model/instance split (`p2l_model_load` read-only shared across threads + `p2l_rig_create` per-instance handle; individual handles are not thread-safe), staged updates (`p2l_update_stages`), host parameter overrides (`p2l_set_parameter_override`), part and isolated-group render commands (`p2l_render_commands` / `p2l_part_*`), and `PGUI` / `META` queries.
- **ABI 1.2**: Multi-layer clips with priorities (`p2l_play_layer` / `p2l_set_layer_weight`), `CEXT` events and non-parameter curves (`p2l_event_*`), stacked expressions (`p2l_expression_add` / `remove`), model-wide opacity/color overrides, physics wind/stabilization, and behavior controls.
- **ABI 1.3**: Built-in CPU software rendering (`p2l_render`, `p2l_render_texture`).
- **ABI 1.4**: Per-mesh dynamic change flags (`p2l_mesh_changes`, matching Cubism dynamic flags), log callback (`p2l_set_log`), and custom host allocator (`p2l_set_allocator`, must be called single-threaded before first allocation, provided by default feature `host-allocator`).
- **ABI 1.5–1.6** (opt-in zero-cost extensions, zero per-frame hot-path heap allocations):
  - **Depth-ordered touch & alpha cutout**: `p2l_hit_test_ex` (draw-order pass-through, lazy 1-bit alpha masks, and `OCCLUDER` blocking), `p2l_set_mesh_touch_policy` / `p2l_mesh_touch_policy`, zero-readback occupied rect clusters (`p2l_occupied_rects`), and mesh bounds (`p2l_mesh_bounds`).
  - **Logic graph & state machine VM**: `p2l_graph_*` inputs and `p2l_state_machine_*` queries/transitions matching the editor's dual-mode Logic Graph panel.
  - **Interactive cloth physics & collisions**: Transient external inertia (`p2l_inject_external_force`), interactive soft grabbing (`p2l_sim_grab_begin` / `move` / `end` / `tension`), and ArtMesh CCD collider registration (`p2l_sim_add_mesh_collider` / `clear`).
  - **Embedded dynamic surfaces & shaders**: Zero-copy external texture binding (`p2l_surface_bind_texture`), 3×3 planar homography (`p2l_surface_homography`), occlusion-aware screen/UV bridging (`p2l_surface_screen_to_uv` / `uv_to_screen`), and built-in OpenGL 3.3 Core / OpenGL ES 3.0 shaders (`p2l_gl_shader_source`).
  - **Low-power residency telemetry**: `p2l_frame_telemetry` reports global settlement, milliseconds until next internal wakeup, and frame dirty bounds.
- **ABI 1.7–1.8 (Native Cross-Platform GPU Rendering & Mobile Host)**:
  - **ABI 1.7**: Native same-device / same-queue **Metal** and **Direct3D 12** GPU rendering backends (plus a reference software GPU backend for headless/driverless environments), supporting zero-copy model preview and binary canvas/atlas scene streams (precompiled DXBC and `.metallib` shaders).
  - **ABI 1.8**: Adds native **OpenGL 3.3 Core / OpenGL ES 3.0** (including standard `p2l_gpu_target_gl_framebuffer`), **Direct3D 11**, and **Vulkan 1.1+** GPU rendering backends focused on pure 2D layered mesh scenes, plus **iOS Metal** and optional Cubism Host support on Android, iOS, and HarmonyOS NEXT.
- **ABI 1.9**:
  - **Drawing through a full matrix**: Adds `p2l_gpu_draw_rig_transform`, which draws the model on the GPU through the same full matrix as `p2l_render` (`[a, b, c, d, tx, ty]`): any position, size, and angle, mirrored too. It returns `false` for a matrix with a NaN or an infinity in it; `p2l_gpu_draw_rig` with a scale and an offset is unchanged.
  - **Expression priorities** (`p2l_set_expression_priority`): expressions apply from the lowest priority to the highest in whatever order they start, including those the logic graph starts; at equal priorities (0 by default) the one started later applies later. A priority belongs to the rig and can change while the expression plays, without restarting its fade. `p2l_expressions_playing` still lists them oldest first.
  - **Starting an expression again while it fades out**: whether by `p2l_expression`, `p2l_expression_add`, or the logic graph, it goes on from the weight it has left and rises to 1 over its whole fade-in time, without sinking first; stopped and started again with no `p2l_update` between, it plays on as if it had not been stopped. If another expression of the same priority started after it and still plays or fades out, it fades in from 0 over that one instead, while what is left of it fades out in its old place.
  - **Masks out of effect** (`P2L_MESH_INACTIVE` in `p2l_mesh_changes`): a mesh is out of effect while the values are outside the key range of its shape, of a deformer above it, or of its part, or a bone above it is disabled. It masks nothing then, in `p2l_render`, on the GPU, on the web, and in Godot alike; hosts that draw masks themselves leave it out. A hidden or transparent mesh still masks. Cubism `.moc3` models never report the flag, and their masks clip whatever the values are.
- **ABI 1.10**:
  - **Per-mesh opacity & draw-order overrides**: Adds `p2l_set_mesh_opacity` / `p2l_mesh_host_opacity` and `p2l_set_mesh_draw_order` / `p2l_mesh_host_draw_order`, allowing hosts to override individual mesh opacity or draw order without altering source keyforms (passing `NaN` clears the override and restores evaluated order, preserving isolated-group clamping and change flags).
  - **Bulk override clearing & parameter reset**: Adds `p2l_clear_overrides(rig, mask)` (with `P2L_OVERRIDE_PARAMETERS`, `P2L_OVERRIDE_OPACITY`, `P2L_OVERRIDE_COLORS`, `P2L_OVERRIDE_DRAW_ORDER`, `P2L_OVERRIDE_TOUCH`, and `P2L_OVERRIDE_ALL` bit flags) and `p2l_reset_parameters(rig)` to clear host overrides in bulk or reset every parameter to its default value.
  - **O(1) ID-to-index lookup suite**: Adds `p2l_clip_index`, `p2l_mesh_index`, `p2l_part_index`, `p2l_bone_index`, `p2l_expression_index`, `p2l_hit_area_index`, and `p2l_surface_index`, and routes existing `p2l_parameter_index` / `p2l_graph_input_index` through lazy hash tables for O(1) lookups (preserving first-match semantics on duplicates).
  - **Host color & expression state readbacks**: Adds `p2l_mesh_host_colors` / `p2l_part_host_colors` to inspect active multiply/screen overrides, plus `p2l_expression_weight` / `p2l_expression_priority` to read live fade weights and host priorities.
  - **Expanded Unity / .NET wrapper**: `P2lRig` in `P2l.cs` adds high-level helpers for parameter overrides, bulk clearing, O(1) index lookups, multi-layer clips, expression weights/priorities, part/mesh opacity/color/draw-order overrides, and hit testing.
- **Safety boundary**: All functions tolerate null handles; internal panics never unwind across FFI — instead the handle enters a failed state reported by `p2l_rig_failure` (except on WASM targets).

## Rendering Architecture, Software Rendering, and Platform Bindings

- **Rendering modes**: The runtime supports two rendering paths — invoking its built-in native cross-platform GPU backends (`p2l_gpu_*`: Direct3D 12, Direct3D 11, macOS/iOS Metal, OpenGL 3.3 Core / OpenGL ES 3.0, Vulkan 1.1+, and reference Software GPU), or reading evaluated geometry into a host renderer following the premultiplied floating-point compositing rules at the top of `p2l_runtime.h` (matching `:format-compile` `SoftwareRasterizer` across all 18 color blend modes, Porter-Duff alpha modes, texture-alpha normal/inverted masks, and nested isolated groups).
- **CPU software renderer (`p2l_render`)**: Rasterizes the latest evaluation into an RGBA8 buffer with built-in non-interlaced PNG decoding (KTX2 and external pages supplied via `p2l_render_texture`), ideal for hosts without a GPU renderer, thumbnails, or verification.
- **Prebuilt distributions**:
  - **Standalone MIT releases ([`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest))**: Every release provides both pure `.p2lrt` and `-cubism-host` variants covering full (`gpu-all`) and slim `-lite` (evaluation + CPU `p2l_render`, no embedded GPU backends) Desktop C/C++ SDKs (Windows x64/arm64, macOS universal2, Linux x86_64/aarch64 glibc & static `musl`), Android NDK (`arm64-v8a`, `armeabi-v7a`, `x86_64`), iOS `P2lRuntime.xcframework` (`arm64` device + universal `arm64`/`x86_64` simulator), Web/WASM, Godot 4.3+ addon (Desktop + Android, slim `default-features = false` build), and Unity UPM (Desktop + Android + iOS).
  - **PSD2Live bundled & source cache**: PSD2Live desktop packages bundle native `p2l_runtime` (with `cubism-host`) alongside the separate `psd2live_desktop_host` library, while 6-platform headless portable packages bundle only `p2l_runtime` (never `psd2live_desktop_host`). The rolling `runtime-prebuilt` prerelease in the main repo publishes Windows, Linux, and macOS (`x86_64` & `aarch64`) shared libraries for both `p2l_runtime` and `psd2live_desktop_host` for source builds without `cargo`.
- **Language and platform bindings** (see [`runtime/bindings/README.md`](../../../runtime/bindings/README.md)):
  - **C/C++**: Header and `runtime/examples/c/render_example.c`;
  - **.NET / Unity**: `bindings/csharp/P2lNative.cs` (auto-generated with all 219 P/Invoke declarations), `P2l.cs`, and software-rendered `bindings/unity/P2LCharacter.cs`;
  - **Android / iOS**: `runtime/build_android.sh` builds `libp2l_runtime.so` for `arm64-v8a` / `armeabi-v7a` / `x86_64` via NDK, and CI builds the iOS XCFramework in parallel;
  - **Web**: Export target `web` emits `index.html`, `p2l.js` (ES module `P2LPlayer`), and `p2l_runtime.wasm` (rebuild via `./gradlew :targets:web:updateWasm` after runtime changes); WebGL implements all blend modes, masks, isolated groups, and advanced mode switching;
  - **Godot 4**: `runtime/godot/` provides `P2LCharacter`, implementing all blend modes, normal/inverted masks, and nested isolated groups via shaders and offscreen viewports.

### Platform & GPU Backend Compatibility Matrix (ABI 1.10)

| Backend | Windows | Linux | macOS | Android | iOS | HarmonyOS NEXT | Web |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Direct3D 12** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Direct3D 11** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Metal** | — | — | ◇<sup>3</sup> | — | ~<sup>5</sup> | — | — |
| **OpenGL 3.3 / ES 3.0** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ◐<sup>6</sup> |
| **Vulkan 1.1+** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3,7</sup> | ◐<sup>4</sup> | ~<sup>5,7</sup> | ~<sup>5</sup> | — |
| **Software** *(`p2l_render` / SW GPU)* | ●<sup>1</sup> | ●<sup>2</sup> | ◇<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ~<sup>6</sup> |

> **Legend:** `●` Hardware & CI verified · `◐` Hardware verified (CI compiles) · `◇` CI verified · `~` Theoretically compatible (implemented & compiles; real-device test pending) · `—` Unsupported / incompatible.
>
> <sup>1</sup> **Windows**: Verified on real discrete and integrated GPUs; CI runs D3D12, D3D11 (WARP), and Software.  
> <sup>2</sup> **Linux**: Verified on real discrete GPUs; CI covers x86_64 and ARM64 via Xvfb (Mesa llvmpipe) and Mesa Lavapipe.  
> <sup>3</sup> **macOS**: CI verifies Metal (with Metal API Validation) and Software on Apple Silicon and Intel runners; Apple deprecated OpenGL (Metal recommended).  
> <sup>4</sup> **Android**: Verified on a real `arm64-v8a` device (incl. optional `cubism-host` dynamic loading); release CI cross-compiles `arm64-v8a`, `armeabi-v7a`, and `x86_64`.  
> <sup>5</sup> **iOS & HarmonyOS NEXT**: Release CI cross-compiles `P2lRuntime.xcframework` (device + simulator) for iOS; HarmonyOS NEXT GLES 3.0 / Vulkan / Software and optional Host paths are implemented; both await real-device verification.  
> <sup>6</sup> **Web**: Browser playback uses WebGL via `p2l.js` + `p2l_runtime.wasm` (verified in real browsers; WASM32 checked in CI). Native `p2l_gpu_*` backends do not apply to WASM32; CPU `p2l_render` compiles and exports on WASM32.  
> <sup>7</sup> **MoltenVK**: Vulkan on macOS/iOS routes through MoltenVK (`libMoltenVK.dylib` / `libvulkan.1.dylib` or host-supplied `vkGetInstanceProcAddr`).
