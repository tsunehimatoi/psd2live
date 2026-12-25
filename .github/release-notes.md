## v4.1.0 · 2026-12-25

- **原生骨骼、形变影响与前后分层原语**：统一底层绑定数据结构，新增原生骨骼（Bone）、形变影响（DeformInfluence）与前后分层切片（SurfaceSlice）原语；配套跨图层同步权重笔刷、白盒参数重绑定与 Order 宿主层级，在 `.p2lrt` 标准模式直接运行，导出 Cubism 时自动完成兼容降级与按需烘焙（[导出目标](https://github.com/tsunehimatoi/psd2live/blob/v4.1.0/docs/zh/spec/EXPORT_TARGETS.md)）。
- **`p2l` 统一命令族、原生 Windows 启动器与 WinGet 支持**：推出 `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` 原生零依赖启动器（Windows 安装包自动注册至 PATH），支持短命令调用、`.p2l` 扩展名与 `P2L_*` 环境变量，并新增 WinGet（`tsunehimatoi.p2l`）清单自动化工具。
- **`p2l-runtime` 全面升级（C ABI 1.8）与独立预览器 `p2l-player`**：纯 Rust 运行时补齐 OpenGL 3.3 / ES 3.0、Direct3D 11、Vulkan 1.1+ 与 iOS Metal 原生硬件加速后端，支持 Android / iOS / HarmonyOS NEXT 的可选 Cubism Host 动态加载；新增 D3D12 / Metal 着色器编译期预编译、多线程贴图上传与 `.moc3` 同目录配套资产自动识别，并同步推出基于 `p2l-runtime` 的独立轻量跨平台预览器 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)（[运行时规范](https://github.com/tsunehimatoi/psd2live/blob/v4.1.0/docs/zh/spec/RUNTIME.md)）。
- **大尺寸分层 PSD 流式导入与性能提升**：导入管线改为流式读取与多线程解码，优化网格种子、图集重采样、修改器缓存与 `.p2lrt` 体积压缩，降低大型工程峰值内存与冷加载耗时。
- **用户托管 FFmpeg、全新应用图标与导出菜单重整**：移除笨重的内置 FFmpeg 安装包变体，改为自动检测 PATH 或在「设置」/ `p2l ffmpeg` 按需下载安装；全新设计跨平台应用图标（Windows/Linux 紧凑圆角与 macOS HIG `.icns`），并将 **文件 → 导出** 整理为六大清晰分类。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.1.0/docs/zh/CHANGELOG.md#v410--2026-12-25) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v4.0.0...v4.1.0)。

<details>
<summary>English</summary>

## v4.1.0 · 2026-12-25

- **Native Bone, DeformInfluence & SurfaceSlice Primitives.** Unified core rigging primitives with native Bone, DeformInfluence, and SurfaceSlice support, paired with cross-layer sync weight brushes, white-box parameter rebinding, and Order host/add-on hierarchies. Runs directly in `.p2lrt` standard mode with late compatibility lowering and optional baking on Cubism export ([Export Targets](https://github.com/tsunehimatoi/psd2live/blob/v4.1.0/docs/en/spec/EXPORT_TARGETS.md)).
- **Unified `p2l` CLI Family, Native Windows Launchers & WinGet Packaging.** Added zero-dependency native Windows console launchers (`p2l`, `p2l-desktop`, `p2l-cli`, `p2l-mcp`) registered on PATH by the installer, alongside `.p2l` / `P2L_*` aliases and WinGet manifest tooling (`tsunehimatoi.p2l`).
- **`p2l-runtime` C ABI 1.8 Multi-GPU Expansion & Standalone `p2l-player`.** Added native OpenGL 3.3 / ES 3.0, Direct3D 11, Vulkan 1.1+, and iOS Metal GPU backends plus Android / iOS / HarmonyOS NEXT optional Cubism host support, build-time precompiled D3D12/Metal shaders, parallel texture mipmap uploads, and `.moc3` sibling asset discovery—accompanied by the standalone MIT lightweight cross-platform viewer [`p2l-player`](https://github.com/tsunehimatoi/p2l-player) ([Runtime Spec](https://github.com/tsunehimatoi/psd2live/blob/v4.1.0/docs/en/spec/RUNTIME.md)).
- **Streaming Large-PSD Import & Pipeline Acceleration.** Switched layered PSD import to streaming reads with parallel raster decoding, alongside cache reuse, parallel atlas resampling, and compact `.p2lrt` float codecs to cut peak memory and load time on complex projects.
- **User-Managed FFmpeg, Redesigned App Icon & Reorganized Export Menu.** Replaced bundled `-ffmpeg` Windows packages with PATH auto-detection and on-demand installation via Settings or `p2l ffmpeg`; refreshed the desktop app icon suite with platform-specific framing (Windows/Linux and macOS HIG `.icns`) and reorganized **File → Export** into six clear categories.

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.1.0/docs/en/CHANGELOG.md#v410--2026-12-25) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v4.0.0...v4.1.0) for details.

</details>
