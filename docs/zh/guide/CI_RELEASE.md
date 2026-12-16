<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/CI_RELEASE.md) · [한국어](../../ko/guide/CI_RELEASE.md) · [日本語](../../ja/guide/CI_RELEASE.md)

# CI 与发行工作流

[文档目录](../../README.md) · [外部运行库与 Host 配置](EXTERNAL_SDK_SETUP.md)

本页说明仓库的持续集成测试与多平台发行打包流程。桌面发行包与预编译运行时默认启用开源净室 Host 层，不包含任何第三方专有二进制文件。

## 工作流概览

| 工作流 | 文件 | 作用 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | `push` / `pull_request` 到 `master`（及 `main`）时，在 Linux、Windows 与 macOS 的 x64 / arm64 上运行 `./gradlew test`（x64 另跑 `pluginBuildTest`），同时测试 `runtime/` 的独立默认构建（纯 `.p2lrt`）与 Host 层构建，并执行打包冒烟检查。 |
| **Release** | `.github/workflows/release.yml` | 手动 `workflow_dispatch` 或推送 `v*` 标签时，构建 Windows、Linux 和 macOS 的 x64 与 ARM64 发行包并创建 GitHub Release。 |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | 构建 Linux x86_64 与 aarch64 的 `p2l_runtime` 预构建动态库产物，供无 Rust 工具链的源码构建按源文件哈希校验下载。 |

## 发布一个版本

下文以 `<version>` 表示目标版本号，例如 `3.15.0`。

1. **提升版本号**：在 `build.gradle.kts` 中更新 `version`，同步更新四份 `Messages*.properties` 中 `cli.usage` 的版本号与四份 `src/main/resources/whatsnew/<语言>.md` 的最新条目（`VersionConsistencyTest` 会自动校验）。更新 `docs/zh/CHANGELOG.md` 与 `.github/release-notes.md`，提交并推送。
2. 打开 Actions → **Release** → **Run workflow**，`version` 填 `<version>`（不带 `v`），或直接推送标签 `v<version>`。
3. 工作流完成后会上传以下发行附件与 `SHA256SUMS.txt`：
   - `PSD2Live-<version>-windows-x64-setup.exe`、`PSD2Live-<version>-windows-x64-portable.zip`
   - `PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`、`PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`、`PSD2Live-<version>-windows-arm64-portable.zip`
   - `PSD2Live-<version>-linux-x64.deb`、`PSD2Live-<version>-linux-arm64.deb`、`PSD2Live-<version>-linux-x64.tar.gz`、`PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`、`PSD2Live-<version>-macos-arm64.dmg`

第三方组件与许可说明详见 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)。
