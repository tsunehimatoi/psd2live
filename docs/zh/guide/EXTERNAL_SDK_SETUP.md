<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](../../ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](../../ja/guide/EXTERNAL_SDK_SETUP.md)

# 外部 `.moc3` 运行库本地配置与 `p2lrt` Host 编译

[文档目录](../../README.md) · [CI 与发行](CI_RELEASE.md)

PSD2Live 桌面主程序、各平台发行安装包以及内置预编译的 WebAssembly 运行时（`p2l_runtime.wasm`）**默认已内置开源净室 Host 层**（MIT 许可，不包含任何官方 SDK 文件）。因此**普通桌面用户无需安装任何编译器、无需自行编译**，直接下载官方 SDK 压缩包即可在软件内一键启用 1:1 比对预览。

而开发者在**手动编译独立的 `p2lrt`（`runtime/` `cargo build`）**集成到自有项目时，**默认不编译 Host 层**（仅读取 `.p2lrt`），按需显式开启 `--features cubism-host` 即可接入 `.moc3` 兼容能力。

---

## 1. 桌面编辑器一键安装（零编译，开箱即用）

1. 前往 Live2D 官网获取 [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/)（例如 `CubismSdkForNative-5-r.5.zip`，无需手动解压）。
2. 在 PSD2Live 中任选一种方式安装：
   - **设置页一键安装**：打开 **设置 → 图形 → Live2D Cubism SDK**，点击 **一键安装 ZIP / 目录…**，直接选择下载好的 `.zip`（或解压后的目录 / `Live2DCubismCore` 动态库）。
   - **预览画布即点即装**：在 **预览** 模式下点击左侧工具栏的 **`C`**（或左下角状态胶囊菜单中的 **Cubism SDK**），选择该 `.zip` 或目录，即刻热激活并切换为 1:1 标准 Cubism 比对预览。
   - **命令行安装**：
     ```bash
     psd2live cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     psd2live cubism status
     psd2live cubism remove
     ```
   - **环境变量免拷贝探测**：也可设置 `P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY`（指向动态库文件）或 `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH`（指向解压后的 SDK 根目录）。

切换至 **Cubism SDK** 比对预览时，编辑器通过 `p2lrt` Host 层调用本地 `Live2DCubismCore` 评估真实导出的 `.moc3` + `.model3.json` 资源包（含导出 PNG 预乘 Alpha Mipmap、MSAA/SSAA 抗锯齿、`.motion3.json`、`EyeBlink`、`Look`、`Breath`、`.pose3.json`、`.exp3.json` 与 `.physics3.json`），用于与 `p2lrt` 进行 1:1 标准对照。

---

## 2. 开发者手动编译 `p2lrt`（默认不带 Host 层，可选开启）

直接对 `runtime/` 执行 `cargo build` 时，**默认不编译 `.moc3` Host 层**（`p2l_cubism_host_enabled() == false`，纯 `.p2lrt` 运行时）；如需让现有 `p2l_model_load` / `p2l_rig_load` / `p2l_model_load_file` / `p2l_rig_load_file` 代码无需修改即可同时自动识别 `.p2lrt` 与 `.moc3` / `.model3.json` / `.zip`（完整暴露两者能力并集），在编译时显式加上 `--features cubism-host` 或 `--features cubism-sdk`：

```bash
# 手动编译默认：不含 Host 层，仅支持 .p2lrt
cargo build --release --manifest-path runtime/Cargo.toml

# 可选开启 Host 层（方式 1：运行期动态加载用户本地 Live2DCubismCore）
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# 可选开启 Host 层（方式 2：编译期直接链接用户本地 Live2DCubismCore）
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

Windows PowerShell 编译期链接：

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **Web 播放器（`p2l_runtime.wasm` + `p2l.js`）**：主程序内置与导出的预编译 `p2l_runtime.wasm` 默认已开启 `cubism-host`（播放 `.p2lrt` 无需任何外部脚本；若网页开发者自行引入官方 `live2dcubismcore.min.js`，`P2LPlayer` 也可在浏览器中直接加载 `.moc3` / `.zip` 资源包）。
- **手动编译主程序时关闭 Host 层**：从源码构建 PSD2Live 主程序默认开启 Host 层，如需在自定义构建中剥离 Host 层，可传入 `-Ppsd2live.cubismHost=false`。

---

## 第三方格式与组件说明（Notice）

本项目为独立开源工具，与 Live2D Inc. 无任何隶属、赞助或授权关系。本仓库及发行包不包含、亦不分发任何 Live2D Cubism SDK 二进制文件、头文件或专有组件。

本项目不替代任何第三方软件或商业发行许可。如您选择自行加载官方运行库或使用 `.moc3` 等相关格式，请务必自行通过官方渠道获取组件，并确保您的使用及分发行为符合 Live2D Inc. 的适用许可协议及相关版权规定。

示例：
- `PSD → PSD2Live → .p2lrt`（`p2lrt` 运行时为 MIT 许可）
- `PSD → PSD2Live → .moc3`（适用相关 EULA）
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt`（适用相关 EULA）

详见 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)。
