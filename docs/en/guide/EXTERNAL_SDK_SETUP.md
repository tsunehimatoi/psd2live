<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/EXTERNAL_SDK_SETUP.md) · **English** · [한국어](../../ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](../../ja/guide/EXTERNAL_SDK_SETUP.md)

# External `.moc3` Runtime Setup & Multi-Platform Integration

[Documentation index](../../README.md) · [CI & Release](CI_RELEASE.md)

PSD2Live desktop distributions and exported Web runtimes (`p2l_runtime.wasm`) **include the clean-room MIT Host layer by default** (zero proprietary SDK files bundled). Most users **do not need a compiler or any build step**—pick your scenario below:

| What you want to do | Build required? | Section |
| --- | --- | --- |
| Enable 1:1 Cubism comparison preview in the PSD2Live desktop app | **No** | [1. Desktop Editor One-Click Setup](#1-desktop-editor-one-click-setup-no-build-required) |
| Render both `.p2lrt` and `.moc3` / `.zip` on the Web with one player | **No** | [2. Web Integration](#2-web-integration-no-build-required) |
| Embed `p2lrt` into your own native app (C / C++ / C# / Godot / Unity / Mobile, etc.) | **No** (prebuilt SDKs) | [3. Native Integration: Prebuilt SDKs or Optional Build](#3-native-integration-prebuilt-sdks-or-optional-build) |

---

## 1. Desktop Editor One-Click Setup (No Build Required)

1. Download [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/) directly from Live2D (e.g. `CubismSdkForNative-5-r.5.zip` — no manual unzipping required).
2. Install it in PSD2Live using any method below:
   - **Settings UI**: Open **Settings → Graphics → Live2D Cubism SDK**, click **Install ZIP / Folder…**, and select the `.zip` (or extracted folder / `Live2DCubismCore` shared library).
   - **Preview Canvas Quick-Install**: In **Preview** mode, click **`C`** on the left toolbar (or **Cubism SDK** in the bottom-left status pill menu) and select the `.zip` or folder to hot-activate immediately.
   - **CLI**:
     ```bash
     p2l cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     p2l cubism status
     p2l cubism remove
     ```
   - **Environment Discovery**: Set `P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY` (shared library path) or `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH` (extracted SDK root directory).

When **Cubism SDK** preview is active, the editor evaluates the exported `.moc3` + `.model3.json` bundle through your local `Live2DCubismCore` (textures, `.motion3.json`, `EyeBlink`, `Look`, `Breath`, `.pose3.json`, `.exp3.json`, and `.physics3.json`) for 1:1 comparison against `p2lrt`.

---

## 2. Web Integration (No Build Required)

Exporting the **Web** target from PSD2Live produces `p2l.js` and a precompiled `p2l_runtime.wasm` (with `cubism-host` already enabled). You do not need to compile WASM or any SDK—the same page can load both `.p2lrt` and `.moc3` model bundles:

### Files needed

Place these files in the same static directory:
- `p2l.js` and `p2l_runtime.wasm` (from PSD2Live's **Web** export)
- Your model file: a `.p2lrt`, or a `.zip` containing `.model3.json`, `.moc3`, textures, and motions
- **For `.p2lrt` only**: no extra scripts are needed.
- **For `.moc3` / `.zip` compatibility**: download [**Cubism SDK for Web**](https://www.live2d.com/download/cubism-sdk/download-web/) directly from Live2D and copy `Core/live2dcubismcore.min.js` into the same directory.

### Minimal example

```html
<!doctype html>
<meta charset="utf-8">
<canvas id="stage" style="width: 100vw; height: 100vh; display: block;"></canvas>

<!-- Omit this line if you only play .p2lrt; include your own official Core to also load .moc3 / .zip -->
<script src="./live2dcubismcore.min.js"></script>

<script type="module">
  import { P2LPlayer } from "./p2l.js";

  const canvas = document.getElementById("stage");
  // Auto-detects format: pass either a .p2lrt or a .moc3 .zip bundle
  const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.p2lrt");
  // To load a .moc3 bundle instead, simply change the 3rd argument:
  // const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.zip");

  // Same interaction API for both formats
  player.play(player.clips[0] ?? null);
  player.expression(player.expressions[0] ?? null);
  player.lipSync(0.5);
  player.lookAt(0.2, 0.1);
</script>
```

### Practical notes

- **Serve over HTTP**: Browsers block `fetch` and ES modules on `file://` URLs. Run a local static server (e.g. `python -m http.server`) when testing locally.
- **Zip `.moc3` bundles**: A standalone `.moc3` file has no textures or manifest. Zip `.model3.json`, `.moc3`, textures, and motions together and pass the `.zip` URL to `P2LPlayer.create`.
- **Switching models dynamically**: Pass a URL query parameter (e.g. `new URLSearchParams(location.search).get("rig")`) or call `player.dispose()` before creating a new `P2LPlayer` to switch freely between `.p2lrt` and `.zip`.

---

## 3. Native Integration: Prebuilt SDKs or Optional Build

### Recommended: Download Prebuilt Packages (No Rust / NDK / Xcode Needed)

Every release in the standalone MIT repository [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) ships CI-precompiled packages in both pure `.p2lrt` and `-cubism-host` (dynamic-loading hooks only; zero Cubism SDK binaries bundled) variants:

- **C/C++ Desktop SDKs**: Windows `x64`/`arm64`, macOS `universal2`, Linux `x86_64`/`aarch64` (glibc and static `musl`) — in both **full (`gpu-all`)** and slim **`-lite`** (evaluation + CPU `p2l_render`, no embedded GPU backends) archives
- **Mobile**: Android NDK (`arm64-v8a` / `armeabi-v7a` / `x86_64`), iOS `P2lRuntime.xcframework` (`arm64` device + universal `arm64`/`x86_64` simulator)
- **Engines & Web**: Godot 4.3+ addon (Desktop + Android, slim `default-features = false` build), Unity UPM (Desktop + Android + iOS), Web/WASM

To also load `.moc3` bundles, simply download the `-cubism-host` variant and point `p2l_set_cubism_core(...)`, `CUBISM_CORE_LIBRARY`, or `CUBISM_SDK_ROOT` to your locally obtained official `Live2DCubismCore` at runtime—no compilation required.

### Optional: Build from Source (Only for Custom Builds or Static SDK Linking)

Running `cargo build` directly on `runtime/` **omits the `.moc3` Host layer by default** (default features `["host-allocator", "gpu-all"]`, release `strip = "symbols"`, `p2l_cubism_host_enabled() == false`, pure `.p2lrt` runtime). When pruning granular GPU backends (`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`) or statically linking a local SDK at compile time, opt in with the corresponding Cargo features:

```bash
# Default: no Host layer compiled, all 6 GPU backends enabled (.p2lrt only, MIT)
cargo build --release --manifest-path runtime/Cargo.toml

# Slim -lite: evaluation + CPU p2l_render only (or add specific gpu-* backends)
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator,cubism-host

# Option 1: enable Host layer, dynamically loading user-supplied Live2DCubismCore at runtime
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# Option 2: enable Host layer, linking against local Live2DCubismCore at compile time
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

On Windows PowerShell:

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **Omitting Host in custom desktop builds**: Source builds of PSD2Live enable `cubismHost` by default; pass `-Ppsd2live.cubismHost=false` to omit it.

---

## Third-Party Format & Component Notice

PSD2Live is an independent open-source project unaffiliated with Live2D Inc. and neither bundles nor distributes any Live2D Cubism SDK files. Live2D Cubism SDK, Live2D Cubism Editor, and related trademarks are not provided by this program—they are independently introduced and used by the user. Whenever any stage of a workflow involves those components or proprietary formats (including loading `.moc3` or processing via `Live2D Cubism Editor`), users must comply with applicable Live2D EULA / SDK / Publication License terms and bear sole responsibility for all resulting compliance. Pure open-source workflows (`PSD → PSD2Live → .p2lrt`) are governed by MIT (`p2lrt`) and GPL-3.0 (app). This notice is for informational purposes only and does not constitute legal advice.

See [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) for the full disclaimer.
