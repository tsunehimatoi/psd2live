<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CUBISM_SDK_SETUP.md) · **English** · [한국어](../../ko/guide/CUBISM_SDK_SETUP.md) · [日本語](../../ja/guide/CUBISM_SDK_SETUP.md)

# Optional Cubism Native Preview

[Documentation](../README.md) · [CI & Release](CUBISM_CI_RELEASE.md)

Built-in rendering and standard export do not require the official SDK. This page configures the repository's optional native preview bridge so you can inspect rendering and physics under the official runtime; it does not guarantee full editor feature parity or pixel-for-pixel identity.

## Prerequisites

### Windows x64
- CMake 3.16+
- Visual Studio 2022 C++ / MSVC 143
- Local Cubism 5 SDK for Native (`5-r.5` directory layout)
- Required: `Core/lib/windows/x86_64/143/Live2DCubismCore_MT.lib`

### Linux x86_64 / arm64
- Supported: Linux x86_64 and arm64 with X11/GLX, including XWayland and `xvfb-run` (arm64 uses the SDK's experimental Cubism Core)
- Not supported: Pure Wayland without XWayland, or musl-based distributions such as Alpine
- CMake 3.16+
- GCC or Clang with C++14 support
- OpenGL / GLX development packages—e.g. Debian/Ubuntu: `libgl1-mesa-dev` and `libglx-dev` (or `libglx-mesa-dev`); Fedora: `mesa-libGL-devel`
- X11 development libraries (`libx11-dev` / `libX11-devel`)
- A working X11 `DISPLAY` at runtime (desktop session, or `xvfb-run` in headless environments)
- Local Cubism 5 SDK for Native (`5-r.5` directory layout)
- Required: `Core/lib/linux/x86_64/libLive2DCubismCore.a` (on arm64: `Core/lib/experimental/linux/arm64/libLive2DCubismCore.a`)

## Build and Deploy

### Windows

```powershell
$env:CUBISM_SDK_ROOT = "D:\path\to\CubismSdkForNative-5-r.5"
.\native\build_live2d_renderer.bat -Clean -Deploy
```

Run from the repository root. `-Deploy` copies the DLL and shaders to the gitignored directory below; `-Clean` clears stale build caches first.

```text
src/main/resources/cubism/windows-x86_64/
├── live2d_renderer.dll
└── FrameworkShaders/
```

### Linux

```bash
export CUBISM_SDK_ROOT=/path/to/CubismSdkForNative-5-r.5
./native/build_live2d_renderer.sh --clean --deploy
```

Run from the repository root. `--deploy` copies the shared library and shaders to the gitignored directory below; `--clean` clears stale build caches first.

```text
src/main/resources/cubism/linux-x86_64/   (or linux-arm64/ on arm64)
├── liblive2d_renderer.so
└── FrameworkShaders/
```

## Verification

Launch the app, open a model, and check the preview renderer status and logs. If native resources are missing or fail to load, preview falls back to the PSD2Live runtime (`p2lrt`) and logs why Cubism was unavailable (falling back to the edit-canvas renderer only if `p2lrt` is also unavailable). Always check the status/logs rather than assuming the SDK is active just because an image renders.

## Alternate Paths & Troubleshooting

You can also place deployed files under `<repo>/cubism/windows-x86_64/` (or `cubism/linux-x86_64/`), or point to a deployment directory with `CUBISM_SDK_PATH`, `LIVE2D_SDK_PATH`, or the JVM property `psd2live.cubism.path`. Those are runtime lookup paths; `CUBISM_SDK_ROOT` is the SDK source root used at build time.

The native library and `FrameworkShaders/` must come from matching builds.

### Windows
If `VCRUNTIME` or `MSVCP` DLLs are reported missing, verify the build did not accidentally use `/MD`; the provided script uses `/MT` with the static Core library. Check dependencies with `dumpbin /DEPENDENTS`.

### Linux
Check dependencies with `ldd liblive2d_renderer.so`. Expected system libraries: `libGL.so`, `libGLX.so` (or Mesa GLX), `libX11.so`, `libpthread.so`, and `libdl.so`.

Offscreen preview creates a GLX context and requires a valid X11 `DISPLAY`. In headless environments, install Xvfb and run e.g. `xvfb-run -a ./gradlew run` (or `xvfb-run -a java -jar …`). Without `DISPLAY`, native initialization fails and preview falls back to `p2lrt` (and then to the edit-canvas renderer if needed).

Restart the application process after changing environment variables.

This repository provides only open-source bridge code and does not bundle Live2D Core, Framework, or shaders. Obtain the SDK separately and comply with its license; this page is not a license grant.

For automated builds and Cubism-enabled releases, see [CUBISM_CI_RELEASE](CUBISM_CI_RELEASE.md) (never attach the SDK zip to a public Release).

[Native build](../../../native/live2d_renderer/README.md) · [Build scripts](../../../native/) · [Third-party notices](../../../THIRD_PARTY_NOTICES.md)
