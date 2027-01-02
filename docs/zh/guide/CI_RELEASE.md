<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/CI_RELEASE.md) · [한국어](../../ko/guide/CI_RELEASE.md) · [日本語](../../ja/guide/CI_RELEASE.md)

# CI 与发行工作流

[文档目录](../../README.md) · [外部运行库与 Host 配置](EXTERNAL_SDK_SETUP.md)

本页说明仓库的持续集成测试、文档校验与多平台发行打包流程。桌面发行包与预编译运行时默认启用开源净室 Host 层，不包含任何第三方专有二进制文件。

## 工作流概览

| 工作流 | 文件 | 作用 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | 常规 `push` / `pull_request` 运行 4 平台矩阵（Windows x64、Linux x64 / ARM64 含 Xvfb OpenGL 与 Vulkan Lavapipe、macOS ARM64 含 Metal API Validation 与渲染/契约校验）、`runtime/` `--no-default-features` 裁剪冒烟检查（在 Windows 上另对每个 GPU 后端单独检查，并确认 Direct3D 着色器已预编译；在 Linux 上另以 Windows 为目标单独检查两个 Direct3D 后端）、`native/desktop-host` 测试、`pluginBuildTest` 及 MIT `p2l-runtime` 纯净度/合规分发审计（拒绝专有 SDK 与桌面专用符号/残留，并自动跳过纯文档与 `chore(release)` / `chore(sync)` 提交）；每周定时任务或手动 `workflow_dispatch`（`full_matrix: true`）扩展至完整 6 平台矩阵（含 Windows ARM64 与 macOS ARM64/Intel DMG 打包及启动器/worker 冒烟检查）。 |
| **Docs Check** | `.github/workflows/docs-check.yml` | 文档与 README 变更时校验中/英/日/韩四语文档篇目一致性与本地相对链接（含其指向的章节）完整性（`.github/scripts/check_docs.py`）。 |
| **Release** | `.github/workflows/release.yml` | 手动 `workflow_dispatch` 或推送 `v*` 标签时，构建 Windows、Linux、macOS 的桌面发行包、无头便携包与跨平台无头 Fat JAR（并审计确保无头包不包含 Cubism SDK 二进制或 `psd2live_desktop_host`），发布 GitHub Release 与 `SHA256SUMS.txt`。 |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | 构建 Windows / Linux / macOS（`x86_64` 与 `aarch64`）全 6 平台的纯净 `p2l_runtime`（`--features cubism-host`）与 `psd2live_desktop_host` 预构建动态库产物，供无 Rust 工具链的源码构建按源文件哈希校验下载。 |
| **Sync runtime distribution** | `.github/workflows/runtime-sync.yml` | 推送 `runtime-v*` 标签或手动触发时，将 `runtime/`、`p2l.js` 与多语言绑定审计打包并同步发布至独立 MIT 仓库 `p2l-runtime`，在纯 `.p2lrt` 与 `-cubism-host` 双变体下构建完整版（`gpu-all`）与精简 `-lite` 桌面 C/C++ SDK（Windows x64/arm64、macOS universal2、Linux glibc & `musl` 静态 x86_64/aarch64）、Android NDK、iOS 通用 XCFramework、Web/WASM、精简 Godot 4（`default-features = false`，桌面 + Android）与 Unity UPM 预编译产物。 |

## 发布一个版本

下文以 `<version>` 表示目标版本号，例如 `4.1.3`。

1. **提升版本号**：在 `build.gradle.kts` 中更新 `version`，同步更新四份 `Messages*.properties` 中 `cli.usage` 的版本号与四份 `src/main/resources/whatsnew/<语言>.md` 的最新条目（`VersionConsistencyTest` 会自动校验）。更新四语 `CHANGELOG.md` 与 `.github/release-notes.md`，提交并推送。
2. 打开 Actions → **Release** → **Run workflow**，`version` 填 `<version>`（不带 `v`），或直接推送标签 `v<version>`。
3. 工作流完成后会上传以下发行附件与 `SHA256SUMS.txt`：
   - **Windows**：`PSD2Live-<version>-windows-{x64,arm64}-setup.exe`、`PSD2Live-<version>-windows-{x64,arm64}-portable.zip`、`PSD2Live-<version>-windows-{x64,arm64}-headless.zip`
   - **Linux**：`PSD2Live-<version>-linux-{x64,arm64}.deb`、`PSD2Live-<version>-linux-{x64,arm64}.tar.gz`、`PSD2Live-<version>-linux-{x64,arm64}-headless.tar.gz`
   - **macOS**：`PSD2Live-<version>-macos-{x86_64,arm64}.dmg`、`PSD2Live-<version>-macos-{x86_64,arm64}-headless.tar.gz`
   - **跨平台无头包**：`PSD2Live-<version>-headless.jar`

第三方组件、安全与签名说明详见 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md) 与 [SECURITY.md](../../../.github/SECURITY.md)。
