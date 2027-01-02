<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CI_RELEASE.md) · **English** · [한국어](../../ko/guide/CI_RELEASE.md) · [日本語](../../ja/guide/CI_RELEASE.md)

# CI & Release Workflows

[Documentation](../README.md) · [External Runtime & Host Setup](EXTERNAL_SDK_SETUP.md)

This page documents the repository's continuous integration tests, documentation checks, and multi-platform release packaging pipeline. Desktop release packages and prebuilt runtime artifacts enable the open-source clean-room Host layer by default and ship zero third-party proprietary binaries.

## Workflow Overview

| Workflow | File | Purpose |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | On regular `push` / `pull_request`, runs the 4-platform matrix (Windows x64, Linux x64 / ARM64 with Xvfb OpenGL and Vulkan Lavapipe, and macOS ARM64 with Metal API Validation and render/contract checks), `runtime/` `--no-default-features` pruning smoke checks (on Windows also each GPU backend on its own, with the Direct3D shaders compiled ahead; on Linux also each Direct3D backend on its own for the Windows target), `native/desktop-host` tests, `pluginBuildTest`, and the MIT `p2l-runtime` purity/compliance staging audit (rejecting proprietary SDKs and desktop-only hooks/artifacts, while skipping doc-only and `chore(release)` / `chore(sync)` commits); on the weekly schedule or manual `workflow_dispatch` (`full_matrix: true`), expands to the full 6-platform matrix (adding Windows ARM64, macOS ARM64/Intel DMG packaging, and launcher/worker smoke checks). |
| **Docs Check** | `.github/workflows/docs-check.yml` | On documentation and README changes, verifies 4-language parity across zh/en/ja/ko and the integrity of local relative links, including the sections they point at (`.github/scripts/check_docs.py`). |
| **Release** | `.github/workflows/release.yml` | On manual `workflow_dispatch` or a `v*` tag push, builds Windows, Linux, and macOS desktop installers/packages, headless portable archives, and the cross-platform headless Fat JAR (auditing that headless packages never bundle Cubism SDK binaries or `psd2live_desktop_host`), publishing a GitHub Release with `SHA256SUMS.txt`. |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | Builds Windows, Linux, and macOS (`x86_64` & `aarch64`) pure `p2l_runtime` (`--features cubism-host`) and `psd2live_desktop_host` shared libraries for source builds without a local Rust toolchain, verified by source-file hash. |
| **Sync runtime distribution** | `.github/workflows/runtime-sync.yml` | On `runtime-v*` tag push or manual trigger, audits, packages, and syncs `runtime/`, `p2l.js`, and multi-language bindings to the standalone MIT repository `p2l-runtime`, publishing both pure `.p2lrt` and `-cubism-host` prebuilt packages for full (`gpu-all`) and slim `-lite` Desktop C/C++ SDKs (Windows x64/arm64, macOS universal2, Linux glibc & static `musl` x86_64/aarch64), Android NDK, iOS universal XCFramework, Web/WASM, slim Godot 4 (`default-features = false`, Desktop + Android), and Unity UPM. |

## Publishing a Release

`<version>` below denotes the target version number, for example `4.1.3`.

1. **Bump version**: Update `version` in `build.gradle.kts`, update `cli.usage` in all four `Messages*.properties` files, and add the latest entry in all four `src/main/resources/whatsnew/<lang>.md` files (checked automatically by `VersionConsistencyTest`). Update the four-language `CHANGELOG.md` files and `.github/release-notes.md`, commit, and push.
2. Open Actions → **Release** → **Run workflow** with `version` set to `<version>` (without leading `v`), or push tag `v<version>`.
3. Once completed, the workflow uploads the following release artifacts along with `SHA256SUMS.txt`:
   - **Windows**: `PSD2Live-<version>-windows-{x64,arm64}-setup.exe`, `PSD2Live-<version>-windows-{x64,arm64}-portable.zip`, `PSD2Live-<version>-windows-{x64,arm64}-headless.zip`
   - **Linux**: `PSD2Live-<version>-linux-{x64,arm64}.deb`, `PSD2Live-<version>-linux-{x64,arm64}.tar.gz`, `PSD2Live-<version>-linux-{x64,arm64}-headless.tar.gz`
   - **macOS**: `PSD2Live-<version>-macos-{x86_64,arm64}.dmg`, `PSD2Live-<version>-macos-{x86_64,arm64}-headless.tar.gz`
   - **Cross-platform headless**: `PSD2Live-<version>-headless.jar`

See [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) and [SECURITY.md](../../../.github/SECURITY.md) for third-party component, security, and signing details.
