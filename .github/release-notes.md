## v3.13.1 · 2026-12-14

### 新功能与修复

- **修改器面板新增「应用（转为底层内容）」入口**：在修改器面板顶部与条目右键菜单中新增 **应用** 操作及确认弹窗，可将修改器结果直接固化为模型的原生参数、网格与变形器并移出列表，减少与手工精修的冲突（支持 `Ctrl+Z` 撤销）；同时支持将已冻结项及其前置修改器一并并入底层。
- **修复应用修改器后模拟结果失效的问题**：固化前置修改器时，完整保留模型的部位角色与表情签名，避免下游模拟修改器因指纹变化而失效或被迫重算。
- **修复进程内插件类隔离问题**：修正模拟插件辅助类加载顺序，并精确收紧插件与主程序之间的共享接口边界、隔离物理插件实现，避免自定义或不同版本的物理/模拟插件与主程序发生冲突。

### 上一版本（v3.13.0）插件机制补充说明

- **自带插件、外部插件与工程体积**：
  - 插件分为 **主程序自带插件**（全部 7 个内置算法包合计约 **3.9 MB**，随主程序分发，不会重复打包进每个工程）与 **外部插件**（你自写或第三方安装的插件）。
  - 保存 v3 `.psd2live` 工程时，用到的轻量外部插件（单个不超过 **10 MB**）会自动打包进工程文件，工程体积仅增加所用外部插件本身的大小；自带插件与重型外部插件不重复塞进工程，而是锁定原版本与计算结果。因此软件更新后，旧工程会继续沿用原有插件与效果，不会破坏旧工程的表现。
- **使用体验更像 Blender 修改器栈**：
  - 就像在 Blender 中使用修改器一样，你可以按顺序叠加非破坏性修改器、随时开关和调参；当主程序自带插件或本地插件更新时，修改器面板会出现 **升级** / **全部升级** 提示，点击即可将旧工程的修改器升级到新版（随时可撤销）。
  - 如果希望彻底定稿、避免与手工操作产生冲突，也可以像 Blender 一样在修改器中点击 **应用**，将其结果固化为底层原生内容。
- **开发方式像写 Minecraft Mod（JAR 包 + WASM）**：
  - 插件本质上就是独立的 **JAR 包** 或 **WebAssembly（WASM）模块**（重型 AI 插件也可运行在外部进程）。你的 AI Agent 可以像写 Minecraft Mod 一样，直接用 LLM 最熟悉的代码方式编写并打包修改器，自由扩展绑定、物理、变形或批量编辑能力。
- **欢迎分享通用插件**：如果你制作的插件具有一定的通用性，欢迎通过提交 GitHub Issue 并附上关联仓库，或直接发起 PR 分享给大家。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器。

<details>
<summary>English</summary>

## v3.13.1 · 2026-12-14

### New & Fixes

- **Native "Apply (Bake to Base)" UI in the Modifier Stack.** Added an **Apply** button in the Modifier Stack header, row context menu, and confirmation dialog so you can bake modifier outputs directly into native model parameters, meshes, and deformers and remove them from the stack (undoable with `Ctrl+Z`), including merging frozen modifiers and their predecessors into the base rig.
- **Preserved simulation fingerprints on apply.** Applying upstream modifiers now keeps authored part roles and expression signatures intact so downstream simulation modifiers stay valid instead of invalidating.
- **Fixed in-process plugin class isolation.** Loaded simulation plugin helpers child-first, tightened the host/plugin shared interface boundary to the exact `algorithm-api` contract, and isolated the physics plugin implementation to prevent conflicts between custom/versioned plugins and the host app.

### Additional notes on the v3.13.0 plugin system

- **Built-in plugins, external plugins & project size.**
  - Plugins come in two kinds: **built-in plugins** shipped with the app (all 7 bundled algorithm packages total about **3.9 MB** and are not duplicated into each project) and **external plugins** (custom or third-party).
  - When saving a v3 `.psd2live` project, lightweight external plugins you use (up to **10 MB** each) are automatically bundled inside the project file, increasing file size only by those plugins themselves; built-in and heavy external plugins are pinned by version and materialized results instead. Updating PSD2Live therefore preserves older projects without breaking their existing look.
- **Blender-style modifier workflow.**
  - Using plugins feels like Blender's modifier stack: stack non-destructive modifiers in order, toggle or tweak parameters anytime, and click **Upgrade** / **Upgrade All** whenever newer bundled or local plugin versions are available (fully undoable).
  - Just like in Blender, you can click **Apply** on a modifier to permanently bake its output into the native base model and avoid conflicts with manual edits.
- **Author plugins like Minecraft mods (JAR + WASM).**
  - Plugins are standalone **JAR packages** or **WebAssembly (WASM) modules** (with external processes supported for heavy AI workloads). Your AI agent can build and package modifiers just like writing Minecraft mods—editing models using the code workflow LLMs know best.
- **Share reusable plugins.** If you build a generally useful plugin, feel free to share it with the community by opening a GitHub Issue linking your repository or submitting a Pull Request.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer.

</details>
