# Native Preview Bridge (`live2d_renderer`)

This open-source C++ wrapper builds the optional native Cubism preview bridge for **Windows x64**, **Linux x86_64**, and **Linux arm64** (using Live2D's experimental arm64 Core). It requires a locally supplied Cubism SDK for Native; proprietary Core, Framework, and shaders are not included in this repository.

## Build from the Repository Root

### Windows x64

Requirements:
- Visual Studio 2022 C++ / MSVC 143
- CMake 3.16+
- Local Cubism SDK for Native (5-r.5 layout), including `Core/lib/windows/x86_64/143/Live2DCubismCore_MT.lib`

```powershell
$env:CUBISM_SDK_ROOT = "D:\path\to\CubismSdkForNative-5-r.5"
.\native\build_live2d_renderer.bat -Clean -Deploy
```

The script builds the Release DLL and deploys it with `FrameworkShaders/` into `src/main/resources/cubism/windows-x86_64/` (gitignored).

### Linux (x86_64 / arm64)

Requirements:
- Linux x86_64 or arm64 with X11 / GLX (XWayland and `xvfb-run` are supported; pure Wayland without XWayland and musl/Alpine are not supported)
- GCC or Clang with C++14 support
- CMake 3.16+
- OpenGL and X11 development libraries
- Local Cubism SDK for Native (5-r.5 layout), including `Core/lib/linux/x86_64/libLive2DCubismCore.a` (or the experimental `arm64` Core library for arm64 hosts)

```bash
export CUBISM_SDK_ROOT=/path/to/CubismSdkForNative-5-r.5
./native/build_live2d_renderer.sh --clean --deploy
```

The script builds the Release shared library and deploys it with `FrameworkShaders/` into `src/main/resources/cubism/linux-<arch>/` (gitignored).

## Manual CMake

### Windows

Use a fresh build directory when changing CRT settings:

```powershell
cmake -G "Visual Studio 17 2022" -A x64 -DCUBISM_SDK_ROOT="D:/path/to/CubismSdkForNative-5-r.5" -DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded -B native/live2d_renderer/build-manual -S native/live2d_renderer
cmake --build native/live2d_renderer/build-manual --config Release --target live2d_renderer
```

Outputs are in `build-manual/bin/Release/`. Manual builds must deploy both the DLL and `FrameworkShaders/`.

### Linux

```bash
cmake -DCUBISM_SDK_ROOT=/path/to/CubismSdkForNative-5-r.5 -DCMAKE_BUILD_TYPE=Release -B native/live2d_renderer/build-manual -S native/live2d_renderer
cmake --build native/live2d_renderer/build-manual --config Release --target live2d_renderer
```

Outputs are in `build-manual/bin/`. Manual builds must deploy both the shared library and `FrameworkShaders/`.

## Runtime Checks

- **Windows**: The build uses static MSVC CRT (`/MT`) and static Core. Verify with `dumpbin /DEPENDENTS` that direct dependencies are only system OpenGL / Kernel / User / GDI libraries (no `VCRUNTIME` / `MSVCP`).
- **Linux**: Verify with `ldd liblive2d_renderer.so` that direct dependencies are only system libraries (`libGL.so`, `libX11.so`, `libpthread.so`, `libdl.so`, and standard C/C++ runtime).
- **Live preview updates**: The preview loads models from memory (`Live2D_CreateModelFromMemory`) and swaps changed texture pages in place (`Live2D_ReplaceTexture`). If an older bridge lacks these symbols, rebuild it to avoid temporary-file reloads.
- **Caller OpenGL context**: The application draws on its own window context (`Live2D_Init`, `Live2D_Draw`, `Live2D_UsesCallerContext`); the legacy offscreen entry points (`Live2D_InitOffscreen`, `Live2D_RenderToRgba`) are no longer used.

Without usable native resources, PSD2Live falls back to its built-in renderer; model export does not require this native library.

[中文](../../docs/zh/guide/EXTERNAL_SDK_SETUP.md) · [English](../../docs/en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](../../docs/ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](../../docs/ja/guide/EXTERNAL_SDK_SETUP.md) · [CMake configuration](CMakeLists.txt)
