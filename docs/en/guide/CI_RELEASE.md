<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CI_RELEASE.md) · **English** · [한국어](../../ko/guide/CI_RELEASE.md) · [日本語](../../ja/guide/CI_RELEASE.md)

# CI & Release Workflows

[Documentation index](../../README.md) · [External Runtime & Host Setup](EXTERNAL_SDK_SETUP.md)

This page documents the repository's continuous integration tests and multi-platform release packaging pipeline. Desktop release packages and prebuilt runtime artifacts enable the clean-room MIT Host layer by default and ship zero third-party proprietary binaries.

## Workflow Overview

| Workflow | File | Purpose |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | On `push` / `pull_request` to `master` (and `main`), runs `./gradlew test` (plus `pluginBuildTest` on x64) across Linux, Windows, and macOS x64 / arm64, tests both the standalone `runtime/` default build (pure `.p2lrt`) and the Host layer build, and smoke-tests packaged binaries. |
| **Release** | `.github/workflows/release.yml` | On manual `workflow_dispatch` or a `v*` tag push, builds Windows, Linux, and macOS x64 & ARM64 distributions and creates a GitHub Release. |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | Builds Linux x86_64 and aarch64 `p2l_runtime` shared libraries for source builds without a local Rust toolchain, verified by source SHA-256. |

## Publishing a Release

`<version>` below denotes the target version number, for example `3.15.0`.

1. **Bump version**: Update `version` in `build.gradle.kts`, update `cli.usage` in all four `Messages*.properties` files, and add the latest entry in all four `src/main/resources/whatsnew/<lang>.md` files (checked automatically by `VersionConsistencyTest`). Update `docs/en/CHANGELOG.md` and `.github/release-notes.md`, commit, and push.
2. Open Actions → **Release** → **Run workflow** with `version` set to `<version>` (without leading `v`), or push tag `v<version>`.
3. Once completed, the workflow uploads the following release artifacts along with `SHA256SUMS.txt`:
   - `PSD2Live-<version>-windows-x64-setup.exe`, `PSD2Live-<version>-windows-x64-portable.zip`
   - `PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`, `PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`, `PSD2Live-<version>-windows-arm64-portable.zip`
   - `PSD2Live-<version>-linux-x64.deb`, `PSD2Live-<version>-linux-arm64.deb`, `PSD2Live-<version>-linux-x64.tar.gz`, `PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`, `PSD2Live-<version>-macos-arm64.dmg`

See [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) for third-party component and license notices.
