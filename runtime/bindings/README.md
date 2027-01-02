<!-- lang: en zh ja ko -->
<p align="right"><sub><strong>English</strong> · <a href="README.zh.md">中文</a> · <a href="README.ja.md">日本語</a> · <a href="README.ko.md">한국어</a></sub></p>

# Using `p2l-runtime` from Other Languages and Platforms

`p2l-runtime` is the MIT-licensed playback core of the [PSD2Live](https://github.com/tsunehimatoi/psd2live) ecosystem (`p2l-desktop`, `p2l-cli` / `p2l-mcp`, `p2l-runtime`, and the standalone lightweight viewer [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)). It exposes one backward-compatible **C ABI 1.10** in `include/p2l_runtime.h`. All paths and commands below are relative to the `runtime/` directory (or the `p2l-runtime` repository root).

**No Rust toolchain required for integration**: download ready-to-use prebuilt SDKs (Windows `x64`/`arm64`, macOS `universal2`, Linux `x86_64`/`aarch64` glibc & static `musl`, Android NDK, iOS `P2lRuntime.xcframework`, Web/WASM, Godot 4 Desktop+Android, and Unity UPM — in both pure `.p2lrt` and `-cubism-host` variants, plus slim **`-lite`** C/C++ SDK archives without embedded GPU backends) from [`tsunehimatoi/p2l-runtime` Releases](https://github.com/tsunehimatoi/p2l-runtime/releases/latest). Building from source (`cargo build --release`) is only needed when customizing granular features or statically linking a local SDK. Check `P2L_ABI_COMPATIBLE(p2l_abi_version())` at startup, then either:
- Render directly with the built-in hardware-accelerated GPU backends (`p2l_gpu_*`: **Direct3D 12**, **Direct3D 11**, **Metal** on macOS & iOS, **OpenGL 3.3 Core / OpenGL ES 3.0** including `p2l_gpu_target_gl_framebuffer`, **Vulkan 1.1+**) or the built-in software renderer (`p2l_render`) for pure 2D layered mesh scenes, or
- Draw meshes yourself in any engine following the compositing rules at the top of `include/p2l_runtime.h`.

> Looking for a complete native Rust + GPU reference host? Check out [`p2l-player`](https://github.com/tsunehimatoi/p2l-player), which integrates `p2l_gpu_*` across D3D12, D3D11, Metal, OpenGL 3.3, Vulkan, and Software.

## Default `.p2lrt` Build, Granular GPU Features & Optional `.moc3` Host Layer

By default (`cargo build --release`, with `strip = "symbols"` and default features `["host-allocator", "gpu-all"]`), `p2l_runtime` compiles as a pure `.p2lrt` runtime without the `.moc3` Host layer (`p2l_cubism_host_enabled()` returns `0`). To minimize binary size, disable default features and select only the granular GPU backends you need (`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`, or none for a `-lite` evaluation + CPU `p2l_render` build; disabled `p2l_gpu_create_*` symbols stay exported as ABI-preserving stubs returning `NULL`). The Godot 4 extension (`godot/Cargo.toml`) already depends on `p2l-runtime` with `default-features = false`.

Developers who want existing `p2l_rig_load` / `p2l_model_load` / `p2l_rig_load_file` / `p2l_model_load_file` callers to transparently auto-detect and load `.moc3` / `.model3.json` / `.zip` bundles alongside `.p2lrt` (exposing the full union of `.p2lrt` and `.moc3` capabilities through the same C ABI) can opt in at compile time with `--features cubism-host` (dynamic loading) or `--features cubism-sdk` (compile-time linking against a user-obtained **Cubism SDK for Native**):

```bash
# Slim -lite build (evaluation + CPU p2l_render only, zero embedded GPU backends):
cargo build --release --no-default-features --features host-allocator

# Single-backend GPU build (example: OpenGL only):
cargo build --release --no-default-features --features host-allocator,gpu-opengl

# Optional Host layer with runtime dynamic loading:
cargo build --release --features cubism-host
# At runtime, pass your official Core library to p2l_set_cubism_core(...) or set CUBISM_CORE_LIBRARY / CUBISM_SDK_ROOT.

# Or install your downloaded official SDK locally and link at compile time:
./install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/.cubism-sdk" cargo build --release --features cubism-sdk
```

On Windows PowerShell:

```powershell
.\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\.cubism-sdk"
cargo build --release --features cubism-sdk
```

See [THIRD_PARTY_NOTICES.md](https://github.com/tsunehimatoi/psd2live/blob/master/THIRD_PARTY_NOTICES.md) for third-party format and licensing notices.

## C and C++ (and Unreal)

`examples/c/render_example.c` registers a custom allocator and logger, loads a rig through a shared model (`.p2lrt`, `.moc3`, or `.model3.json`), plays a clip for one second, and writes the software renderer's frame to a BMP. `examples/c/build_example.bat` builds it as both C and C++ with MSVC (`/W4 /WX`) against `target/release/p2l_runtime.dll.lib`:

```powershell
examples\c\build_example.bat
examples\c\render_example_c.exe model.p2lrt frame.bmp 512
```

An Unreal Engine module integrates the same header and library as a third-party module (`PublicIncludePaths`, `PublicAdditionalLibraries` for the import library, `RuntimeDependencies` for the DLL). Either upload `p2l_render` pixels to a `UTexture2D` each frame or build a procedural mesh from `p2l_mesh_vertices` and draw with materials matching the header's blend and mask rules.

## .NET and Unity

`bindings/csharp/P2lNative.cs` declares every P/Invoke entry point; it is generated from `include/p2l_runtime.h` by `bindings/csharp/generate.py`, and `cargo test` fails if it falls out of sync. `bindings/csharp/P2l.cs` adds string helpers and `P2lRig`, a self-freeing handle supporting both in-memory bytes and file paths (`.p2lrt`, `.model3.json`, `.moc3`, `.zip`). `bindings/csharp/Smoke.cs` resolves every entry point (`Marshal.Prelink`) and loads, plays, and renders a rig.

With the Visual Studio Build Tools Roslyn compiler:

```powershell
csc /langversion:6 /platform:x64 /out:Smoke.exe bindings\csharp\P2lNative.cs bindings\csharp\P2l.cs bindings\csharp\Smoke.cs
Smoke.exe model.p2lrt
```

For Unity:
1. Copy `bindings/csharp/P2lNative.cs`, `bindings/csharp/P2l.cs`, and `bindings/unity/P2LCharacter.cs` into `Assets/`.
2. Copy the platform runtime library (and `Live2DCubismCore` if loading `.moc3` models) into `Assets/Plugins/`.
3. Rename the exported `.p2lrt` (or `.moc3.zip`) rig to `.bytes` and attach `P2LCharacter` to a quad.

`P2LCharacter` renders the rig via `p2l_render` each frame and exposes `Rig` for parameters, expressions, motion groups, hit areas, gaze, and lip sync.

## Android, iOS & HarmonyOS NEXT

`build_android.sh` builds `libp2l_runtime.so` for `arm64-v8a`, `armeabi-v7a`, and `x86_64` with the NDK's clang into `target/android/<abi>/` (Unity: `Assets/Plugins/Android/libs/<abi>/`; Android apps: `jniLibs/<abi>/`):

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
ANDROID_NDK_HOME=/path/to/ndk ./build_android.sh
```

- **iOS**: build a static library (`libp2l_runtime.a`) on macOS via `cargo build --release --lib --target aarch64-apple-ios` (supports native iOS Metal via `p2l_gpu_create_metal`, OpenGL ES 3.0, Vulkan/MoltenVK, and Software; `--features cubism-host` / `--features cubism-sdk` resolves iOS `Live2DCubismCore` archives).
- **HarmonyOS NEXT (`ohos`)**: supports OpenGL ES 3.0, Vulkan, and Software rendering alongside optional `--features cubism-host` dynamic Core discovery.

## WebAssembly and Godot

The web player (`web/` / `modules/targets/web`) and the Godot 4 node ([`godot/README.md`](../godot/README.md)) ship with `p2l-runtime`. See the runtime specification: [中文](https://github.com/tsunehimatoi/psd2live/blob/master/docs/zh/spec/RUNTIME.md) · [English](https://github.com/tsunehimatoi/psd2live/blob/master/docs/en/spec/RUNTIME.md) · [한국어](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ko/spec/RUNTIME.md) · [日本語](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ja/spec/RUNTIME.md).
