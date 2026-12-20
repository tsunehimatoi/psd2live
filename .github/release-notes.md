## v4.0.0 · 2026-12-20

- **自适应流线网格引擎与 PSD 导入网格预览**：全新统一流线拓扑引擎兼顾低面数与复杂轮廓贴合，解耦主干与填充预算；PSD 导入向导新增独立「网格」步骤，提供带实时缩略图的可搜索图层列表、双向悬停高亮与多圈轮廓边带预览。
- **原生 Direct3D 12 / Metal GPU 画布与渲染提速**：编辑画布与预览视口全面接入跨平台原生 Direct3D 12、Metal 与软件后端，配合局部脏区重放、三槽合成器表面环与虚拟化列表，带来更低重绘开销与高帧率体验（[运行时规范](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/zh/spec/RUNTIME.md)）。
- **画布交互重构与互动预览沙盒**：统一绑定模式与变换工具，新增对象/元素聚焦、层级面包屑栏、径向饼菜单、可停靠双模式逻辑图、2.5D 空间碰撞绘制，以及支持直接抓取 XPBD 布料的实时互动预览（[画布编辑指南](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/zh/guide/CANVAS_EDITOR.md)）。
- **桌面伴侣模式、按需舞台窗口与 Agent CLI / MCP 套件**：新增 `companion` 模式与按需独立舞台窗口、全新 `server` / `call` / `help` / `mcp stdio` 命令行套件、正交解耦的 MCP 工具形态与范围，并新增面向 AI Agent 的 [README4AGENT](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/README4AGENT.md)（[MCP 指南](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/zh/agent/MCP_AUTHORING.md)）。
- **v3 工程增量追加保存与崩溃恢复**：v3 `.psd2live` 归档支持原地增量追加写入、自动空间压缩与崩溃恢复，加快大工程保存并提升数据可靠性（[工程格式](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/zh/spec/PROJECT_FORMAT.md)）。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/zh/CHANGELOG.md#v400--2026-12-20) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v3.15.0...v4.0.0)。

<details>
<summary>English</summary>

## v4.0.0 · 2026-12-20

- **Adaptive Streamline Mesh Engine & PSD Import Mesh Preview.** A new unified streamline topology engine balances low polygon counts with complex silhouette fidelity and decoupled backbone/fill budgets, paired with a dedicated Mesh step in the PSD import wizard featuring a searchable layer list with live cropped thumbnails, bidirectional hover highlights, and multi-ring edge-band previews.
- **Native Direct3D 12 & Metal GPU Canvas and Performance Overhaul.** Both the editing canvas and preview viewport now run on cross-platform native Direct3D 12, Metal, and software backends, combined with partial dirty-region replay, a 3-slot compositor surface ring, and virtualized lists for smooth high-FPS editing ([Runtime Spec](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/en/spec/RUNTIME.md)).
- **Canvas UX Overhaul & Interactive Preview Sandbox.** Unified Rig mode and Transform tool with Object/Element focus, hierarchy breadcrumb bar, radial pie menus, dockable dual-mode logic graph, 2.5D spatial collision painting, and an interactive preview sandbox with direct XPBD cloth grabbing ([Canvas Editor Guide](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/en/guide/CANVAS_EDITOR.md)).
- **Desktop Companion Mode, On-Demand Stage Windows & Agent CLI/MCP Suite.** Added `companion` mode and on-demand standalone module stage windows, a new `server` / `call` / `help` / `mcp stdio` CLI suite, decoupled MCP tool shape and capability scope, and [README4AGENT](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/README4AGENT.md) ([MCP Guide](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/en/agent/MCP_AUTHORING.md)).
- **Append-Only Incremental Save & Crash Recovery for v3 Archives.** Switched v3 `.psd2live` archives to in-place append-only ZIP saves with automatic compaction and crash recovery for faster saves on large projects and stronger data safety ([Project Format](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/en/spec/PROJECT_FORMAT.md)).

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.0.0/docs/en/CHANGELOG.md#v400--2026-12-20) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v3.15.0...v4.0.0) for details.

</details>
