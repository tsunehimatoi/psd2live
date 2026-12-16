<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/EXTERNAL_SDK_SETUP.md) · **English** · [한국어](../../ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](../../ja/guide/EXTERNAL_SDK_SETUP.md)

# External `.moc3` Runtime Setup & `p2lrt` Host Build

[Documentation index](../../README.md) · [CI & Release](CI_RELEASE.md)

The PSD2Live desktop application, official release installers, and bundled precompiled WebAssembly runtime (`p2l_runtime.wasm`) **include the clean-room MIT Host layer by default** (with zero proprietary SDK files bundled). **End users never need to install a compiler or compile anything**—simply download the official SDK ZIP and one-click install it inside PSD2Live to enable 1:1 comparison preview.

When developers **manually compile standalone `p2lrt` (`runtime/` via `cargo build`)** for their own applications, the **Host layer is omitted by default** (`.p2lrt` only) and can be opted into explicitly via `--features cubism-host`.

---

## 1. Desktop Editor One-Click Setup (Zero Compilation Required)

1. Obtain [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/) directly from Live2D (e.g. `CubismSdkForNative-5-r.5.zip` — no manual unzipping required).
2. Install it locally in PSD2Live using any method below:
   - **Settings UI**: Open **Settings → Graphics → Live2D Cubism SDK**, click **Install ZIP / Folder…**, and select the downloaded `.zip` (or extracted folder / `Live2DCubismCore` shared library).
   - **Preview Canvas Quick-Install**: In **Preview** mode, click **`C`** on the left toolbar (or **Cubism SDK** in the bottom-left status pill menu) and select the `.zip` or folder to hot-activate 1:1 comparison preview immediately.
   - **CLI**:
     ```bash
     psd2live cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     psd2live cubism status
     psd2live cubism remove
     ```
   - **Environment Discovery**: Set `P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY` (shared library path) or `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH` (extracted SDK directory).

When **Cubism SDK** comparison preview is active, the editor evaluates the exported `.moc3` + `.model3.json` bundle through `p2lrt`'s Host layer driving your local `Live2DCubismCore` (exported PNG premultiplied-alpha mipmaps, MSAA/SSAA anti-aliasing, `.motion3.json`, `EyeBlink`, `Look`, `Breath`, `.pose3.json`, `.exp3.json`, and `.physics3.json`) for 1:1 visual comparison against `p2lrt`.

---

## 2. Manual `p2lrt` Compilation for Developers (Off by Default, Opt-In Host)

Running `cargo build` directly on `runtime/` **omits the `.moc3` Host layer by default** (`p2l_cubism_host_enabled() == false`, pure `.p2lrt` runtime). To let existing `p2l_model_load` / `p2l_rig_load` / `p2l_model_load_file` / `p2l_rig_load_file` callers transparently auto-detect and load `.moc3` / `.model3.json` / `.zip` bundles alongside `.p2lrt` (exposing the full union of both formats' capabilities), pass `--features cubism-host` or `--features cubism-sdk`:

```bash
# Manual default: no Host layer compiled (.p2lrt only)
cargo build --release --manifest-path runtime/Cargo.toml

# Opt-in Host layer (Option 1: dynamically load user-supplied Live2DCubismCore at runtime)
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# Opt-in Host layer (Option 2: link against local Live2DCubismCore at compile time)
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

On Windows PowerShell:

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **Web Player (`p2l_runtime.wasm` + `p2l.js`)**: Precompiled `p2l_runtime.wasm` exported by PSD2Live includes `cubism-host` by default (playing `.p2lrt` with zero external scripts, while also allowing `P2LPlayer` to load `.moc3` / `.zip` bundles in the browser if a web developer includes their own official `live2dcubismcore.min.js`).
- **Omitting Host when manually building PSD2Live**: Source builds of PSD2Live enable `cubismHost` by default; pass `-Ppsd2live.cubismHost=false` to omit the Host layer in a custom desktop build.

---

## Third-Party Format & Component Notice

This project is an independent open-source tool and has no affiliation, sponsorship, or authorization relationship with Live2D Inc. Neither this repository nor any release package contains or distributes any Live2D Cubism SDK binaries, headers, or proprietary components.

This project does not replace any third-party software or commercial distribution license. If you choose to load official runtime libraries or use `.moc3` and related formats, you must obtain any required components directly through official channels and ensure your use and distribution comply with Live2D Inc.'s applicable license agreements and copyright rules.

Examples:
- `PSD → PSD2Live → .p2lrt` (`p2lrt` runtime under MIT)
- `PSD → PSD2Live → .moc3` (subject to applicable EULA)
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt` (subject to applicable EULA)

See [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md).
