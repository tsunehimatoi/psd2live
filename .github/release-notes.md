## v3.13.0 · 2026-12-14

### 新功能

- **插件运行机制重构（进程内热插拔 + 沙箱 + 外部重型插件）**：
  - 内置算法与轻量第三方插件现在直接在软件内运行，安装、更新、启停或卸载时无需重启，也不再因文件被占用而无法替换。
  - 新增 **WebAssembly 沙箱插件**（无法访问本地文件与网络，运行更安全）以及 **重型 AI / Python / GPU 外部插件**支持（大模型权重与运行环境集中存放在本机共享目录，不会随每个工程重复复制）。
  - 彼此独立的修改器现在支持自动并行计算，插件也可直接读取原始图层画稿。
- **v3 工程自动随身携带轻量插件，并加入安全信任机制**：
  - 保存 v3 `.psd2live` 工程时，用到的 10 MB 以内第三方轻量插件会自动打包进工程文件，换电脑或分享给他人时打开即可使用，不再提示「插件缺失」；同时不再重复存多份源图，工程体积更小。
  - 打开包含陌生内嵌插件的工程时，软件会先安全地直接显示已保存好的成品效果（**不执行任何内嵌插件代码**），并弹出 **未受信任的内嵌插件** 提示框：可选择 **仅保留物化结果** 正常预览、编辑其他部位并导出，确认来源可信后再点 **信任并启用**。
  - 对于需要本地大模型或独立运行环境的重型外部插件，没装环境的电脑也能正常预览、编辑其他部位并导出，只有在需要重新运行该修改器时才会提示安装对应的本地资源。
- **工程内一键升级修改器（不静默改画面，随时可撤销）**：
  - 已保存的工程始终锁定原有插件版本，更新软件或插件不会悄悄改变你调好的模型效果。
  - 当本机安装了更新的兼容版本时，修改器旁会显示 **升级** 按钮、面板顶部会显示 **全部升级** 按钮；点击即可升级并保留已有参数与手工编辑，且只记为一步历史，随时可按 `Ctrl+Z` 撤销（MCP 同步支持 `modifier_upgrade`）。
- **导航栏精简、项目浏览器改版与检查更新**：
  - 移除开始页多余的嵌套侧栏，在左侧与顶部导航中将应用页面与已打开的工程标签清晰分开；正在编辑的工程在列表中会标出「编辑中」，可直接点击「继续编辑」。
  - 项目浏览器改为按每行列数自由缩放网格，统一卡片与缩略图样式，新增按类型筛选和按「最近 / 名称」排序，并重新对齐右侧文件详情面板。
  - 在 **帮助** 菜单中新增 **检查更新**（自动对比 GitHub Releases 最新版本并直达下载页），同时将「新功能」移入帮助菜单。
- **Windows 指定显卡选择与 Linux Wayland 支持**：
  - Windows 端可直接列出本机所有显卡，并在图形设置中精确指定要使用的显卡（无需再通过外部命令行修改系统设置）。
  - Linux 端新增可选的原生 Wayland 窗口支持。

### 改进与修复

- **打开工程大幅提速、启动更快、安装包更小**：
  - 缓存修改器栈的最新计算结果，重开工程时无需从头重算所有修改器，中间步骤按需再读取，大幅缩短打开等待时间并降低内存占用。
  - 底层运行环境升级至 JDK 25 / JBR 25 并启用启动预热缓存，精简多余界面库与重复打包的算法文件，加快软件启动速度并明显缩小各平台安装包体积。
- **旧工程插件兼容与防崩溃修复**：
  - 修复旧工程中内置绑定插件（眼部微笑/情绪/余震、身体与手臂、头发、网格拆分）打开或升级时的兼容问题。
  - 修复切换界面语言后，共享参数因显示名称不同而误报校验失败的问题。
  - 遇到损坏的插件时，应用前会安全拦截并给出明确提示，不再导致界面闪退。
- **多平台与旧版系统稳定性修复**：
  - 修复 Windows 10/11 深色标题栏与指定显卡设置回退、高刷画面同步卡顿风险、Cubism 预览加载初始化异常以及 Linux 启动环境兼容问题。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.13.0 · 2026-12-14

### New

- **Reworked plugin architecture (in-process hot-plug, sandbox, and external heavy plugins).**
  - Built-in algorithms and lightweight third-party plugins now run directly inside the app with restart-free install, update, toggle, and uninstall—no more file-locking issues on Windows.
  - Added **WebAssembly sandboxed plugins** (no file or network access) and **heavy AI / Python / GPU external plugins** whose model weights and runtimes are stored in shared local folders rather than duplicated per project.
  - Independent modifiers now evaluate in parallel, and plugins can directly read the original source artwork.
- **Portable lightweight plugins in v3 projects with trust protection.**
  - Saving a v3 `.psd2live` project automatically bundles used lightweight third-party plugins (up to 10 MB) inside the project file and avoids duplicate source image copies, so sharing or moving projects to another computer works without missing-plugin errors.
  - Opening a project with unverified embedded plugins loads safely in materialized-result mode (**without running any embedded plugin code**) and shows an **Untrusted Embedded Plugins** dialog: you can keep the materialized results to preview, edit other parts, and export as usual, or click **Trust & Enable** once you verify the source.
  - Projects using heavy external plugins can still be previewed, edited elsewhere, and exported on machines without the local model or runtime; those resources are only needed if you choose to re-run that modifier.
- **One-click modifier version upgrades (never silent, fully undoable).**
  - Existing projects stay pinned to their original plugin versions so updating the app or plugins never silently alters your rig.
  - When a newer compatible plugin is installed, **Upgrade** and **Upgrade All** buttons appear in the Modifier Stack panel. Upgrading preserves your parameters and manual edits as a single undoable history step (`Ctrl+Z`), and is also available via MCP (`modifier_upgrade`).
- **Streamlined navigation, refreshed Projects browser & update checker.**
  - Removed the redundant nested sidebar on the Start page so app pages and open project tabs are cleanly separated in both left and top navigation layouts; open projects are labeled "Editing" with a direct "Continue Editing" action.
  - Upgraded the Projects browser to column-count grid scaling, unified card and thumbnail styling, added filter and "Recent / Name" sort controls, and aligned the right-hand file inspector.
  - Added **Check for Updates** (via GitHub Releases) and moved What's New into the **Help** menu.
- **Direct Windows GPU selection & optional Linux Wayland support.**
  - Windows now enumerates installed GPUs directly and writes per-adapter graphics preferences without shelling out to external registry tools.
  - Added optional native Wayland display support on Linux.

### Improvements and fixes

- **Much faster project opening, quicker startup & smaller installers.**
  - Cached the latest modifier-stack output so reopening a project no longer recomputes every modifier from scratch, with intermediate stages loaded on demand—significantly cutting open time and memory usage.
  - Upgraded the bundled runtime to JDK 25 / JBR 25 with startup warmup caching, and removed redundant UI libraries and duplicate bundled algorithm packages for faster launch and noticeably smaller installers.
- **Legacy project plugin compatibility & crash guards.**
  - Fixed compatibility when opening or upgrading older projects using built-in binding plugins (eye smile/emotion/aftershock, body/arms, hair, and mesh splitting).
  - Fixed false shared-parameter validation errors caused by localized parameter display names.
  - Broken plugins are now blocked cleanly with a clear message before applying instead of crashing the interface.
- **Cross-platform & legacy OS stability fixes.**
  - Fixed Windows 10/11 dark title bar and GPU preference fallbacks, frame-sync stall risks, Cubism preview startup initialization errors, and Linux launcher compatibility issues.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
