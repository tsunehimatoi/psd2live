<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <strong>中文</strong> · <a href="README.ja.md">日本語</a> · <a href="README.ko.md">한국어</a></sub></p>

# 多语言与跨平台集成 `p2l-runtime`

`p2l-runtime` 是 [PSD2Live](https://github.com/tsunehimatoi/psd2live) 生态（`p2l-desktop`、`p2l-cli` / `p2l-mcp`、`p2l-runtime` 及独立轻量预览器 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)）的 MIT 许可播放核心，通过 `include/p2l_runtime.h` 暴露单一向后兼容的 **C ABI 1.10**。下文路径与命令均以 `runtime/` 目录（或 `p2l-runtime` 仓库根目录）为基准。

**集成无需安装 Rust 工具链**：直接前往 [`tsunehimatoi/p2l-runtime` Releases](https://github.com/tsunehimatoi/p2l-runtime/releases/latest) 下载开箱即用的预编译 SDK（覆盖 Windows `x64`/`arm64`、macOS `universal2`、Linux `x86_64`/`aarch64` glibc 与静态 `musl`、Android NDK、iOS `P2lRuntime.xcframework`、Web/WASM、Godot 4 桌面+Android 与 Unity UPM，均提供纯 `.p2lrt` 与 `-cubism-host` 双变体，桌面 C/C++ SDK 另提供不含内嵌 GPU 后端的精简 **`-lite`** 归档）。仅在自定义细粒度特性或编译期静态链接本地 SDK 时才需执行 `cargo build --release` 从源码构建。启动时校验 `P2L_ABI_COMPATIBLE(p2l_abi_version())` 后，可按需选择两种接入方式：
- 直接调用内置硬件加速 GPU 后端（`p2l_gpu_*`：**Direct3D 12**、**Direct3D 11**、macOS & iOS **Metal**、**OpenGL 3.3 Core / OpenGL ES 3.0** 含 `p2l_gpu_target_gl_framebuffer`、**Vulkan 1.1+**）或内置软件光栅渲染器（`p2l_render`）渲染纯净 2D 分层网格场景；
- 按 `include/p2l_runtime.h` 顶部定义的合成规则，将求值后的网格数据交由自有引擎绘制。

> 想参考完整的原生 Rust + GPU 宿主实现？请查看 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)，其已完整接入 D3D12、D3D11、Metal、OpenGL 3.3、Vulkan 与 Software 渲染后端。

## 默认 `.p2lrt` 构建、细粒度 GPU 特性裁剪与可选 `.moc3` Host 层

默认构建（`cargo build --release`，默认启用 `strip = "symbols"` 与特性 `["host-allocator", "gpu-all"]`）为纯 `.p2lrt` 运行时，不包含 `.moc3` Host 层（`p2l_cubism_host_enabled()` 返回 `0`）。如需缩减二进制体积，可关闭默认特性并仅挑选所需的细粒度 GPU 后端（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`，或不选任何 GPU 后端以构建仅含求值与 CPU `p2l_render` 的 `-lite` 版本；未启用的 `p2l_gpu_create_*` 仍保留导出并返回 `NULL`）。Godot 4 扩展（`godot/Cargo.toml`）默认已使用 `default-features = false`。

若希望既有 `p2l_rig_load` / `p2l_model_load` / `p2l_rig_load_file` / `p2l_model_load_file` 调用方通过同一套 C ABI 自动识别并加载 `.p2lrt` 与 `.moc3` / `.model3.json` / `.zip` 模型，可在编译时启用 `--features cubism-host`（运行时动态加载）或 `--features cubism-sdk`（编译期静态/动态链接用户自行获取的 **Cubism SDK for Native**）：

```bash
# 精简 -lite 构建（仅求值 + CPU p2l_render，零内嵌 GPU 后端）：
cargo build --release --no-default-features --features host-allocator

# 单后端 GPU 裁剪构建（例如仅启用 OpenGL）：
cargo build --release --no-default-features --features host-allocator,gpu-opengl

# 启用运行时动态加载的可选 Host 层：
cargo build --release --features cubism-host
# 运行时将官方 Core 库传给 p2l_set_cubism_core(...)，或设置 CUBISM_CORE_LIBRARY / CUBISM_SDK_ROOT。

# 或将自行下载的官方 SDK 安装到本地并在编译期链接：
./install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/.cubism-sdk" cargo build --release --features cubism-sdk
```

Windows PowerShell 示例：

```powershell
.\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\.cubism-sdk"
cargo build --release --features cubism-sdk
```

第三方格式与许可声明请见 [THIRD_PARTY_NOTICES.md](https://github.com/tsunehimatoi/psd2live/blob/master/THIRD_PARTY_NOTICES.md)。

## C / C++ 与 Unreal Engine

`examples/c/render_example.c` 演示了注册自定义内存分配器与日志回调、通过共享模型加载 `.p2lrt` / `.moc3` / `.model3.json`、播放动画 1 秒并用软件渲染器输出 BMP 图像。`examples/c/build_example.bat` 使用 MSVC（`/W4 /WX`）将其同时编译为 C 与 C++ 程序并链接 `target/release/p2l_runtime.dll.lib`：

```powershell
examples\c\build_example.bat
examples\c\render_example_c.exe model.p2lrt frame.bmp 512
```

Unreal Engine 模块可直接将同一头文件与库作为第三方模块接入（配置 `PublicIncludePaths`、导入库 `PublicAdditionalLibraries` 与动态库 `RuntimeDependencies`）：既可每帧将 `p2l_render` 像素上传到 `UTexture2D`，也可读取 `p2l_mesh_vertices` 构建程序化网格并按头文件混合与遮罩规则渲染。

## .NET 与 Unity

`bindings/csharp/P2lNative.cs` 声明了全部 P/Invoke 入口，由 `bindings/csharp/generate.py` 从 `include/p2l_runtime.h` 自动生成（未同步时 `cargo test` 会报错）。`bindings/csharp/P2l.cs` 提供字符串辅助与自动释放句柄 `P2lRig`（支持内存字节与 `.p2lrt` / `.model3.json` / `.moc3` / `.zip` 文件路径）。`bindings/csharp/Smoke.cs` 通过 `Marshal.Prelink` 校验全部入口并执行加载、播放与渲染。

使用 Visual Studio Build Tools Roslyn 编译器构建验证：

```powershell
csc /langversion:6 /platform:x64 /out:Smoke.exe bindings\csharp\P2lNative.cs bindings\csharp\P2l.cs bindings\csharp\Smoke.cs
Smoke.exe model.p2lrt
```

Unity 集成步骤：
1. 将 `bindings/csharp/P2lNative.cs`、`bindings/csharp/P2l.cs` 与 `bindings/unity/P2LCharacter.cs` 复制到 `Assets/`。
2. 将目标平台的运行时动态库（如需加载 `.moc3`，另备官方 `Live2DCubismCore`）放入 `Assets/Plugins/`。
3. 将导出的 `.p2lrt`（或 `.moc3.zip`）重命名为 `.bytes`，并将 `P2LCharacter` 挂载到 Quad 上。

`P2LCharacter` 每帧调用 `p2l_render` 渲染角色，并暴露 `Rig` 用于控制参数、表情、动作组、点击区域、视线追踪与口型同步。

## Android、iOS 与 HarmonyOS NEXT

`build_android.sh` 使用 Android NDK clang 为 `arm64-v8a`、`armeabi-v7a` 与 `x86_64` 编译 `libp2l_runtime.so` 到 `target/android/<abi>/`（Unity：`Assets/Plugins/Android/libs/<abi>/`；Android 应用：`jniLibs/<abi>/`）：

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
ANDROID_NDK_HOME=/path/to/ndk ./build_android.sh
```

- **iOS**：在 macOS 上通过 `cargo build --release --lib --target aarch64-apple-ios` 编译静态库 `libp2l_runtime.a`（支持原生 iOS Metal `p2l_gpu_create_metal`、OpenGL ES 3.0、Vulkan/MoltenVK 与软件光栅；`--features cubism-host` / `--features cubism-sdk` 支持解析 iOS `Live2DCubismCore` 归档）。
- **HarmonyOS NEXT（`ohos`）**：支持 OpenGL ES 3.0、Vulkan 与软件光栅渲染，并支持可选 `--features cubism-host` 动态查找 Core 库。

## WebAssembly 与 Godot

网页播放器（`web/` / `modules/targets/web`）与 Godot 4 节点（[`godot/README.zh.md`](../godot/README.zh.md)）随 `p2l-runtime` 一并提供。完整运行时规范请参阅：[中文](https://github.com/tsunehimatoi/psd2live/blob/master/docs/zh/spec/RUNTIME.md) · [English](https://github.com/tsunehimatoi/psd2live/blob/master/docs/en/spec/RUNTIME.md) · [한국어](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ko/spec/RUNTIME.md) · [日本語](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ja/spec/RUNTIME.md)。
