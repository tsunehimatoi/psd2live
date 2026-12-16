# Using the PSD2Live runtime from other languages and platforms

The runtime exposes one backward-compatible C ABI in `include/p2l_runtime.h`. All paths and commands below are relative to the `runtime/` directory.

Build the library with `cargo build --release` in `runtime/` (`p2l_runtime.dll` / `libp2l_runtime.so` / `libp2l_runtime.dylib`, plus a static library). Check `P2L_ABI_COMPATIBLE(p2l_abi_version())` at startup, then either draw meshes yourself following the header's rules or call the built-in software renderer `p2l_render`.

## Default `.p2lrt` Build & Optional `.moc3` Host Layer

By default (`cargo build --release`), `p2l_runtime` compiles as a pure `.p2lrt` runtime without the `.moc3` Host layer (`p2l_cubism_host_enabled()` returns `0`).

Developers who want existing `p2l_rig_load` / `p2l_model_load` / `p2l_rig_load_file` / `p2l_model_load_file` callers to transparently auto-detect and load `.moc3` / `.model3.json` / `.zip` bundles alongside `.p2lrt` (exposing the full union of `.p2lrt` and `.moc3` capabilities through the same C ABI) can opt in at compile time with `--features cubism-host` (dynamic loading) or `--features cubism-sdk` (compile-time linking against a user-obtained **Cubism SDK for Native**):

```bash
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

See [THIRD_PARTY_NOTICES.md](../../THIRD_PARTY_NOTICES.md) for third-party format and licensing notices.

## C and C++ (and Unreal)

`examples/c/render_example.c` registers a custom allocator and logger, loads a rig through a shared model (`.p2lrt`, `.moc3`, or `.model3.json`), plays a clip for one second, and writes the software renderer's frame to a BMP. `examples/c/build_example.bat` builds it as both C and C++ with MSVC (`/W4 /WX`) against `target/release/p2l_runtime.dll.lib`:

```powershell
# Run from runtime/
examples\c\build_example.bat
examples\c\render_example_c.exe model.p2lrt frame.bmp 512
```

An Unreal Engine module integrates the same header and library as a third-party module (`PublicIncludePaths`, `PublicAdditionalLibraries` for the import library, `RuntimeDependencies` for the DLL). Either upload `p2l_render` pixels to a `UTexture2D` each frame or build a procedural mesh from `p2l_mesh_vertices` and draw with materials matching the header's blend and mask rules.

## .NET and Unity

`bindings/csharp/P2lNative.cs` declares every P/Invoke entry point; it is generated from `include/p2l_runtime.h` by `bindings/csharp/generate.py`, and `cargo test` fails if it falls out of sync. `bindings/csharp/P2l.cs` adds string helpers and `P2lRig`, a self-freeing handle supporting both in-memory bytes and file paths (`.p2lrt`, `.model3.json`, `.moc3`, `.zip`). `bindings/csharp/Smoke.cs` resolves every entry point (`Marshal.Prelink`) and loads, plays, and renders a rig.

With the Visual Studio Build Tools Roslyn compiler (from `runtime/`):

```powershell
csc /langversion:6 /platform:x64 /out:Smoke.exe bindings\csharp\P2lNative.cs bindings\csharp\P2l.cs bindings\csharp\Smoke.cs
Smoke.exe model.p2lrt
```

For Unity:
1. Copy `bindings/csharp/P2lNative.cs`, `bindings/csharp/P2l.cs`, and `bindings/unity/P2LCharacter.cs` into `Assets/`.
2. Copy the platform runtime library (and `Live2DCubismCore` if loading `.moc3` models) into `Assets/Plugins/`.
3. Rename the exported `.p2lrt` (or `.moc3.zip`) rig to `.bytes` and attach `P2LCharacter` to a quad.

`P2LCharacter` renders the rig via `p2l_render` each frame and exposes `Rig` for parameters, expressions, motion groups, hit areas, gaze, and lip sync.

## Android

`build_android.sh` builds `libp2l_runtime.so` for `arm64-v8a`, `armeabi-v7a`, and `x86_64` with the NDK's clang into `target/android/<abi>/` (Unity: `Assets/Plugins/Android/libs/<abi>/`; Android apps: `jniLibs/<abi>/`):

```bash
# Run from runtime/
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
ANDROID_NDK_HOME=/path/to/ndk ./build_android.sh
```

iOS builds a static library (`libp2l_runtime.a`) on macOS via `cargo build --release --lib --target aarch64-apple-ios`.

## WebAssembly and Godot

The web player (`targets/web`) and the Godot 4 node (`runtime/godot`) ship with PSD2Live. See the runtime specification: [中文](../../docs/zh/spec/RUNTIME.md) · [English](../../docs/en/spec/RUNTIME.md) · [한국어](../../docs/ko/spec/RUNTIME.md) · [日本語](../../docs/ja/spec/RUNTIME.md).
