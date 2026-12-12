## v3.11.0 · 2026-12-12

### 新功能

- **纹理增强与素材桥接工作区**：新增停靠式纹理增强工作区（`Ctrl+U` 或从层级树/素材库进入）与原图对照视图，支持透明通道保护超分、硬件自动探测、3 引擎 8 模型本地目录与一键安装、抠图后处理及实时进度与日志输出；内置 9 种素材桥接方案，可在 **设置 → 素材桥接** 与 **文件与数据** 中管理配置与缓存。
- **ComfyUI 桥接插件与 MCP 素材扩展**：新增 `ComfyUI-PSD2Live-Bridge` 插件与开箱工作流模板；MCP 新增 `material_replace_image`、`layer_export_png` 与运行期发现/代理辅助，方便外部工具与 AI Agent 直接导出、处理并回写工程图层素材。
- **开始页统一入口与新人引导重构**：精简开始页导航，将打开入口整合为统一的 **打开** 格子（支持 `.psd2live`、`.psd`、`.cmo3`）、**从空画布开始** 格子与空列表「如何开始？」入口；在帮助手册「在你开始前」新增 **如何开始** 全流程与立绘/拆分导航页；PSD 导入引导新增「算法自动生成 / 手动建模（无预设）」模式选择、分步「不再提示」与末步 MCP 协作开关。

### 改进与修复

- **渲染与图形设置优化**：扩充后台帧率档位（60 / 90 / 120 / 240 FPS）并将省电模式前台上限提升至 60 FPS；修复 GL 上下文销毁前缓存的 Skia 画面释放顺序，提升窗口关闭与切换稳定性。
- **界面一致性与任务可靠性**：将纹理增强改为非阻塞工作区标签页，统一导入模式与帮助文档的扁平风格并清理多余装饰元素；修复后台任务协程取消传播与跨平台打包验证稳定性。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.11.0 · 2026-12-12

### New

- **Texture enhancement & Asset Bridge workspace.** Added a docked Texture Enhancement workspace (`Ctrl+U`, or from the hierarchy tree and materials panel) with side-by-side comparison, alpha-safe upscaling, automatic hardware detection, a 3-engine 8-model local catalog with one-click installation, matting post-processing, and live progress/log output. Ships with 9 asset bridge providers, with profile and cache management under **Settings → Asset Bridge** and **Files & Data**.
- **ComfyUI bridge plugin & MCP material extensions.** Added the `ComfyUI-PSD2Live-Bridge` plugin with starter workflows, and expanded MCP with `material_replace_image`, `layer_export_png`, and runtime discovery/proxy helpers so external tools and AI agents can export, process, and replace project layer images directly.
- **Unified Start page & onboarding overhaul.** Simplified Start navigation into unified **Open** (`.psd2live`, `.psd`, `.cmo3`), **Start from Blank Canvas**, and empty-state **How to Start?** tiles; merged a **How to Start** pipeline, art, and layer-splitting guide with direct cross-links into the manual under **Before you begin**; added Algorithmic Auto-Generation vs. Manual Modeling (No Presets) mode selection, per-step "Don't show again" opt-outs, and a final-step MCP collaboration toggle in the PSD import guide.

### Improvements and fixes

- **Rendering & graphics settings.** Expanded background frame rate caps (60 / 90 / 120 / 240 FPS) and raised the power-saving foreground cap to 60 FPS; released cached Skia pictures before GL context teardown for safer window disposal and exit.
- **UI consistency & job reliability.** Moved texture enhancement into a non-blocking workspace page, aligned import mode and help pages to a flat DCC layout without decorative chrome, and fixed coroutine cancellation propagation and cross-platform packaging checks.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
