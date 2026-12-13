## v3.13.2 · 2026-12-14

### 修复与改进

- **修复修改器栈模型上的部件拆分错位问题**：部件拆分规划、网格拆分计算与 PSD 导入拆分预览现在统一基于修改器生效前的原始网格与贴图坐标执行，解决启用修改器栈后拆分部件位置偏移或贴图错乱的问题。
- **修复命令行与无头 MCP 退出及隔离问题**：命令行模式统一以无界面方式运行，不再提前初始化图形设置，修复导出或执行命令后进程偶尔卡住不退出的问题；无头 MCP 服务默认不再覆盖桌面端的运行状态文件，并补充 `--help` 说明与退出保护。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.13.2 · 2026-12-14

### Fixes & Improvements

- **Fixed part splitting on models with active modifiers.** Component split planning, mesh splitting geometry, and the PSD import split preview now consistently operate on the pre-modifier base mesh and atlas UVs, preventing misaligned parts or distorted textures when a modifier stack is present.
- **Hardened headless CLI exit & MCP runtime isolation.** All CLI commands now run in headless mode without initializing GUI graphics settings, fixing hangs after CLI export or generation; the headless MCP server no longer overwrites the desktop app's runtime status file by default and adds `--help` output and a shutdown watchdog.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
