<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](../../ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](../../ja/guide/EXTERNAL_SDK_SETUP.md)

# 外部 `.moc3` 运行库配置与多端接入指南

[文档目录](../../README.md) · [CI 与发行](CI_RELEASE.md)

PSD2Live 桌面端发行包与导出的 Web 运行时（`p2l_runtime.wasm`）**默认已内置开源净室 Host 层**（MIT 许可，不含任何官方 SDK 文件）。大多数用户**不需要安装编译器或自行编译**，直接按下面的场景选择即可：

| 你的需求 | 是否需要编译 | 对应章节 |
| --- | --- | --- |
| 在 PSD2Live 桌面端启用 1:1 Cubism 比对预览 | **无需编译** | [1. 桌面编辑器一键安装](#1-桌面编辑器一键安装无需编译) |
| 在网页中同时兼容渲染 `.p2lrt` 和 `.moc3` / `.zip` | **无需编译** | [2. Web 网页端兼容接入](#2-web-网页端兼容接入无需编译) |
| 在自研原生程序（C / C++ / C# / Godot / Unity / 移动端等）中集成 `p2lrt` | **无需编译**（优先用预编译包） | [3. 原生集成：下载预编译包或按需编译](#3-原生集成下载预编译包或按需编译) |

---

## 1. 桌面编辑器一键安装（无需编译）

1. 前往 Live2D 官网下载 [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/)（例如 `CubismSdkForNative-5-r.5.zip`，无需手动解压）。
2. 在 PSD2Live 中任选一种方式安装：
   - **设置页安装**：打开 **设置 → 图形 → Live2D Cubism SDK**，点击 **一键安装 ZIP / 目录…**，选择下载好的 `.zip`（或解压后的目录 / `Live2DCubismCore` 动态库）。
   - **预览画布即点即装**：在 **预览** 模式下点击左侧工具栏的 **`C`**（或左下角状态胶囊菜单中的 **Cubism SDK**），选择该 `.zip` 或目录即可热激活。
   - **命令行安装**：
     ```bash
     p2l cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     p2l cubism status
     p2l cubism remove
     ```
   - **环境变量免拷贝探测**：设置 `P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY`（指向动态库文件）或 `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH`（指向解压后的 SDK 根目录）。

切换至 **Cubism SDK** 预览后，编辑器会通过本地 `Live2DCubismCore` 评估实际导出的 `.moc3` + `.model3.json` 资源包（含导出贴图、`.motion3.json`、`EyeBlink`、`Look`、`Breath`、`.pose3.json`、`.exp3.json` 与 `.physics3.json`），用于与 `p2lrt` 进行 1:1 比对。

---

## 2. Web 网页端兼容接入（无需编译）

PSD2Live 导出 **Web** 目标时会自动生成 `p2l.js` 和预编译的 `p2l_runtime.wasm`（已内置 `cubism-host`）。你无需编译任何 WASM 或 SDK，一套前端代码即可同时渲染 `.p2lrt` 和 `.moc3` 模型包：

### 准备文件

将以下文件放在同一静态目录中：
- `p2l.js`、`p2l_runtime.wasm`（直接取自 PSD2Live 导出的 Web 产物）
- 你的模型文件：`.p2lrt`，或包含 `.model3.json` + `.moc3` + 贴图 / 动作的 `.zip` 压缩包
- **仅播放 `.p2lrt`**：不需要任何额外脚本。
- **需兼容 `.moc3` / `.zip`**：自行前往 Live2D 官网下载 [**Cubism SDK for Web**](https://www.live2d.com/download/cubism-sdk/download-web/)，将包内的 `Core/live2dcubismcore.min.js` 复制到同一目录。

### 最简示例

```html
<!doctype html>
<meta charset="utf-8">
<canvas id="stage" style="width: 100vw; height: 100vh; display: block;"></canvas>

<!-- 仅播放 .p2lrt 时可省略此行；需兼容 .moc3 / .zip 时引入你自行下载的官方 Core -->
<script src="./live2dcubismcore.min.js"></script>

<script type="module">
  import { P2LPlayer } from "./p2l.js";

  const canvas = document.getElementById("stage");
  // 自动识别格式：传入 .p2lrt 或 .moc3 模型 .zip 均可
  const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.p2lrt");
  // 切换为加载 .moc3 资源包时，只需改第三个参数：
  // const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.zip");

  // 两种格式的交互 API 完全一致
  player.play(player.clips[0] ?? null);
  player.expression(player.expressions[0] ?? null);
  player.lipSync(0.5);
  player.lookAt(0.2, 0.1);
</script>
```

### 使用要点

- **通过 HTTP 访问**：浏览器会拦截 `file://` 下的 `fetch` 与 ES Module，请在目录中启动本地静态服务（例如 `python -m http.server`）后打开页面。
- **`.moc3` 请打包为 `.zip`**：单独的 `.moc3` 不包含贴图和配置；将 `.model3.json`、`.moc3`、贴图和动作文件一起打包为 `.zip` 传入 `P2LPlayer.create` 即可完整渲染。
- **动态切换模型**：可通过 URL 参数（如 `new URLSearchParams(location.search).get("rig")`）或调用 `player.dispose()` 后重新 `P2LPlayer.create(...)` 在 `.p2lrt` 与 `.zip` 之间自由切换。

---

## 3. 原生集成：下载预编译包或按需编译

### 优先方式：直接下载预编译包（无需安装 Rust / NDK / Xcode）

独立 MIT 仓库 [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) 的每次发布都通过 GitHub Actions 预先编译好全平台产物（均同时提供纯 `.p2lrt` 标准版与内置动态加载 Host 层的 `-cubism-host` 变体，不含任何 Cubism SDK 文件）：

- **C/C++ 桌面 SDK**：Windows `x64`/`arm64`、macOS `universal2`、Linux `x86_64`/`aarch64`（glibc 与 `musl` 静态库），提供**完整版（`gpu-all`）**与不含内嵌 GPU 后端的精简 **`-lite`**（仅求值 + CPU `p2l_render`）归档
- **移动端**：Android NDK（`arm64-v8a` / `armeabi-v7a` / `x86_64`）、iOS `P2lRuntime.xcframework`（`arm64` 真机 + `arm64`/`x86_64` 通用模拟器）
- **引擎与 Web**：Godot 4.3+ 插件（桌面 + Android，`default-features = false` 精简构建）、Unity UPM（桌面 + Android + iOS）、Web/WASM

如需支持 `.moc3`，直接下载 `-cubism-host` 变体并在运行期通过 `p2l_set_cubism_core(...)`、`CUBISM_CORE_LIBRARY` 或 `CUBISM_SDK_ROOT` 指向你自行获取的官方 `Live2DCubismCore` 即可，无需自行编译。

### 可选方式：从源码编译（仅自定义裁切或编译期静态链接时需要）

直接对 `runtime/` 执行 `cargo build` 时，**默认不编译 `.moc3` Host 层**（默认特性为 `["host-allocator", "gpu-all"]`，Release 默认 `strip = "symbols"`，`p2l_cubism_host_enabled() == false`，纯 `.p2lrt` 运行时）。如需按需裁剪 GPU 后端（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）或在编译期静态链接本地 SDK，显式启用对应 feature：

```bash
# 默认：不含 Host 层，含全部 6 个 GPU 后端（纯 .p2lrt，MIT）
cargo build --release --manifest-path runtime/Cargo.toml

# 精简 -lite：仅求值 + CPU p2l_render（或额外挑选单个 gpu-* 后端）
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator,cubism-host

# 方式 1：开启 Host 层，运行期动态加载用户本地 Live2DCubismCore
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# 方式 2：开启 Host 层，编译期直接链接用户本地 Live2DCubismCore
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

Windows PowerShell 编译期链接：

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **从源码构建 PSD2Live 主程序时关闭 Host 层**：主程序构建默认开启 Host 层，如需剥离可传入 `-Ppsd2live.cubismHost=false`。

---

## 第三方格式与组件说明（Notice）

本项目为独立开源软件，与 Live2D Inc. 无任何关联，亦不附带或分发任何 Live2D Cubism SDK 文件。Live2D Cubism SDK、Live2D Cubism Editor 及相关商标均非本程序提供，系由用户自行引入或使用；凡在任一环节涉及上述组件或专有格式（含加载 `.moc3` 或经由 `Live2D Cubism Editor` 处理），用户须自行遵守适用的 Live2D EULA / SDK / 发行许可并独立承担一切合规责任。全程未引入 Live2D 内容的纯开源路径（`PSD → PSD2Live → .p2lrt`）适用 MIT（`p2lrt`）与 GPL-3.0（主程序）。本说明仅供参考，不构成专业法律意见。

完整说明见 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)。
