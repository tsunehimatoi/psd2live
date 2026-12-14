## v3.13.3 · 2026-12-14

### 新功能

- **ArtMesh 贝塞尔分割工具**：画布新增贝塞尔曲线分割工具，支持羽化、重叠过渡与实时预览，并仅对不透明像素进行连通区域拆分，方便精细切分图层部件。
- **多开窗口、自适应 MCP 端口与跨工程复制粘贴**：支持同时运行多个 PSD2Live 窗口，各自隔离锁、日志、自动恢复与临时文件；打开冲突工程时提供聚焦切换提示；MCP 服务支持自动探测可用端口；支持跨工程持久复制粘贴绑定、关键形与动作数据。
- **层级面板关系视图与交互升级**：层级面板新增三种模式切换，直观查看遮罩（剪贴）、胶水与景深拆分关系，支持拖拽建立遮罩、行内弹出层、关系感知排序、根到选中项路径高亮、关系连线/标尺开关与统一悬停提示。
- **单图层网格透明度覆盖与阈值独立设置**：可在网格面板及 MCP 中为单个图层单独覆盖透明度覆盖（Alpha Coverage）与透明度阈值，无需重新生成其他图层网格。

### 修复与改进

- **文档、应用内帮助与 CLI/MCP 体验优化**：新增术语表、工作流与插件开发/热重载指南，应用内帮助支持全文搜索，补充 MCP 帮助资源与更清晰的 CLI/MCP 说明。
- **修复插件开发与构建工具问题**：自动准备含 `format-eval` 的插件 SDK，Gradle 子进程正确继承 `JAVA_HOME` 与 TLS 信任库，保留外部 worker 文件的可执行权限，并支持 `$PYTHON` 占位符。
- **修复 MCP 设置查询缺少绘制顺序步长**：工作区设置检查结果现在包含绘制顺序步长（`drawOrderStep`）。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.13.3 · 2026-12-14

### New Features

- **Bezier ArtMesh Split Tool.** Added a Bezier curve split tool on the canvas with feathering, overlap, and live preview, flood-filling opaque pixels only for clean part separation.
- **Multi-Instance Windows, Adaptive MCP Port & Cross-Project Copy/Paste.** Run multiple PSD2Live windows in parallel with isolated locks, logs, recovery, and temp files, plus a conflict prompt to focus already-open projects. The MCP server now auto-probes fallback ports, and rig, keyform, and motion clipboards persist across projects.
- **Hierarchy Relationship Views & UX Upgrade.** Added a 3-mode view switcher in the Hierarchy panel to inspect masks (clipping), glue, and depth-split relationships, along with drag-to-clip prompts, inline popovers, relation-aware sorting, root-to-selection path highlighting, relation/ruler toggles, and unified hover callouts.
- **Per-Layer Mesh Alpha Coverage & Threshold Overrides.** Override alpha coverage and alpha threshold on individual layers from the Mesh panel or MCP without regenerating other layers.

### Fixes & Improvements

- **Docs, In-App Help & CLI/MCP DX Improvements.** Added a glossary, workflow guides, and a plugin development/hot-reload guide, enabled full-text manual search in the in-app help panel, and improved MCP help resources and CLI/MCP descriptions.
- **Fixed Plugin Development & Build Issues.** Auto-stages the plugin SDK with `format-eval`, inherits `JAVA_HOME` and TLS truststore settings in Gradle child processes, preserves executable permissions for external worker files, and adds `$PYTHON` command token support.
- **Fixed Missing Draw Order Step in MCP Settings Inspection.** Workspace settings inspection now includes the draw order step (`drawOrderStep`).

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
