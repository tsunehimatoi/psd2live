# Native Components & Packaging Scripts

This directory contains optional native wrappers and Linux packaging helpers for PSD2Live. Proprietary Live2D Cubism SDK files are **never included** in this repository; developers must supply a local SDK installation when building native Cubism components.

## Components

| Directory | Purpose |
| --- | --- |
| [`live2d_renderer/`](live2d_renderer/README.md) | Optional C++ Cubism SDK preview bridge (Windows x64, Linux x86_64 / arm64). See its README for prerequisites, CMake flags, and runtime checks. |
| [`physics_reference/`](physics_reference/README.md) | Reference harness for comparing `PhysicsEngine` against the official Cubism Native Framework. |

## Quick Build Commands (from Repository Root)

```powershell
# Windows x64: build and deploy preview bridge DLL
.\native\build_live2d_renderer.bat -Clean -Deploy
```

```bash
# Linux x86_64 / arm64: build and deploy preview bridge shared library
./native/build_live2d_renderer.sh --clean --deploy
```

Set `CUBISM_SDK_ROOT` to your local Cubism SDK for Native (5-r.5 layout) directory before running.

## Linux Packaging Helper

```bash
# Package without Cubism SDK (for public distribution)
./native/package_linux.sh

# Package with local Cubism SDK (PERSONAL USE ONLY)
./native/package_linux.sh --include-local-cubism
```

Default Gradle builds exclude `src/main/resources/cubism/**`. Opt in with `-Ppsd2live.includeCubism=true` (or `PSD2LIVE_INCLUDE_CUBISM=true`). `--include-local-cubism` enables that property and copies local binaries beside the jar with `CUBISM_SDK_PATH` configured in the launcher.

> [!CAUTION]
> Packages built with `--include-local-cubism` contain proprietary Live2D binaries and **must not be redistributed publicly**.

## Documentation

- Cubism Native preview setup: [中文](../docs/zh/guide/CUBISM_SDK_SETUP.md) · [English](../docs/en/guide/CUBISM_SDK_SETUP.md) · [한국어](../docs/ko/guide/CUBISM_SDK_SETUP.md) · [日本語](../docs/ja/guide/CUBISM_SDK_SETUP.md)
- CI and Cubism-inclusive release packaging: [中文](../docs/zh/guide/CUBISM_CI_RELEASE.md) · [English](../docs/en/guide/CUBISM_CI_RELEASE.md) · [한국어](../docs/ko/guide/CUBISM_CI_RELEASE.md) · [日本語](../docs/ja/guide/CUBISM_CI_RELEASE.md)

## License Compliance

This directory contains only open-source wrapper code under GPL-3.0. Live2D Cubism SDK (Core, Framework, shaders) is proprietary software owned by Live2D Inc. See [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md) for details.
