# 端到端流程指引

本页按真实使用场景整理 PSD2Live 的 6 条主干流程，并标明每一步对应的 **GUI 入口**、**CLI 命令** 与 **MCP 操作**，方便人工与 AI Agent 按图索骥。

---

## 1. PSD 自动绑定到导出（最常用）

```mermaid
flowchart LR
    A["导入 PSD"] --> B["自动绑定与预览"]
    B --> C["画布与参数精修"]
    C --> D["物理 / 布料模拟烘焙"]
    D --> E["导出目标与报告核对"]
```

1. **导入并生成基础模型**
   - **GUI**：启动页选择 **打开 PSD**，按图层结构选择绑定预设（标准 / 完整）。
   - **CLI**：`psd2live --input character.psd --output out/`（直接生成 Cubism 文件）；或先保存 `.psd2live` 后用 `psd2live export` 导出多目标。
   - **MCP**：`project_import_psd` → 轮询 `job_get` → `project_status` 获取最新 `state`。
2. **检查层级、网格与标准参数**
   - **GUI**：切换 **预览 / 编辑 / 纹理** 工作区，在参数面板拖动角度与五官检查穿帮；用深度拆分解决领口/肩部遮挡。
   - **MCP**：`view_inspect` / `view_render` 截图观察 → `author_axis` 或 `keyform_apply` 精修。
3. **添加物理、摆动或 2D 布料模拟**
   - **GUI**：在修改器栈添加物理/摆动/模拟节点，用权重笔刷涂抹 Pin Weight，点击 **烘焙**。
   - **MCP**：`modifier` / `simulation` 族工具配置 → `simulation(op=bake)` 烘焙。
4. **导出与核对**
   - **GUI**：**文件 → 导出**，选择目标（`moc3`、`cmo3`、`vtube-studio`、`p2lrt`、`web`、`unity`、`spine`、视频等），检查降级警告。
   - **CLI**：`psd2live targets` 查看全部目标 → `psd2live export model.psd2live --target p2lrt --output dist/`。
   - **MCP**：`project_export_target` → 查看 `<name>.<target>.report.json`。

---

## 2. 从零开始 / Layout 工程到绑定

适合边画边拆图层、或用 AI 素材逐层搭建角色。

1. **创建空白 Layout 工程**：GUI **新建空白工程**，或 MCP `project_create`。
2. **导入或绘制图层**：使用绘图模式、素材桥接，或通过 MCP `asset_import_png` + `layer_place` 逐层摆放并调整顺序与透明度。
3. **转换为完整绑定模型**：GUI 点击 **生成绑定**，或 MCP 调用 `rig_generate`。已有基础网格会被保留，并与新生成的绑定参数三方合并。
4. **按流程 1 继续精修与导出**。

---

## 3. 导入现有 `.cmo3` 二次编辑

适合将 Cubism Editor 工程迁移进 PSD2Live 做布料模拟、动画制作、AI 精修或多平台导出。

1. **导入 `.cmo3`**：GUI **文件 → 导入 .cmo3**，或 MCP `project_import_cmo3`。
2. **保存为 `.psd2live`**：保留分支历史与修改器栈能力。
3. **补充模拟 / 动画 / 纹理高清化**：按需使用布料模拟、时间轴动画或纹理高清化对照。
4. **回出 `.cmo3` 或多目标导出**：支持导出新 `.cmo3`、`moc3`、`p2lrt`、Web、Unity 等。

---

## 4. AI / MCP 协作闭环

```mermaid
flowchart LR
    A["连接本地 MCP"] --> B["读取 state 与清单"]
    B --> C["view_render 视觉检查"]
    C --> D["dry_run / 原子编辑或批量提交"]
    D --> E["再次渲染验证"]
    E -->|不满意| F["history_checkout 分支回退"]
    E -->|通过| G["保存或导出"]
```

1. **启动与连接**
   - 桌面模式：在 **设置 → AI / MCP** 开启服务，复制对应客户端配置（Claude Code / Codex / JSON / Stdio 代理）。
   - 无头模式：`psd2live mcp --port 0 --profile core`，读取标准输出的 `endpoint` 与 `token`。
2. **先读后写**
   - 读取资源 `psd2live://project/current/manifest` 与帮助资源 `psd2live://docs/workflows`、`psd2live://docs/errors`；
   - 调用 `project_status` 获取最新 `state`，未知操作用 `workspace_list_operations` / `workspace_get_operation` 查精确 schema。
3. **视觉闭环与原子提交**
   - 多步改动使用 `workspace_batch` 打包成单个历史节点；大改动前先开 `dry_run: true`；
   - 若遇到 `state_conflict`，重新拉取 `project_status` 获取 `actual_state` 后重试；
   - 每次视觉改动后调用 `view_render` 检查实际渲染帧，不满意则用 `history_checkout` 切回检查点。

---

## 5. 算法插件开发与热重载闭环

1. **检查宿主契约**：MCP `plugin_dev(op=contract)` 查看 `host_api_version`、支持的运行时与 JDK/Gradle 环境。
2. **创建或注册插件源码**：
   - Kotlin 托管构建：`plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`；
   - Rust / Python / WASM / 自定义构建：`plugin_dev(op=register, mode=built_package)`。
3. **构建与热重载循环**：修改代码 → `plugin_dev(op=build)` 生成 `CANDIDATE` 制品 → `modifier(op=code_plan)` 校验并签发 `plan_token` → `modifier(op=code_apply)` 单历史节点无缝切换（或在 GUI 修改器栈点击 **更新代码…**）。
4. **打包与分发**：`plugin_dev(op=export)` 或 `python plugin-sdk/pack.py` 生成带 SHA-256 清单的 `.zip`。

详见 [插件开发与热重载指南](PLUGIN_DEVELOPMENT.md)。

---

## 6. 主程序源码贡献闭环

1. **定位模块与边界**：阅读 [`CONTRIBUTING.md`](../../../CONTRIBUTING.md) 与 [开发指南](DEVELOPMENT.md)，确认 MIT / GPL 与 `application` / `ui` 依赖边界。
2. **实现与自测**：改动后运行定向测试 `./gradlew :test --tests "..."` 与快速回归 `./gradlew unitTest`；涉及编辑功能须验证撤销/重做、保存重开与导出读回。
3. **四语同步**：同步 `Messages{,_zh_CN,_ja,_ko}.properties`、内置手册 `manual/` 与正式文档 `docs/{zh,en,ja,ko}/`。
4. **提交 PR**：按 `type(scope): summary` 书写提交信息，对照 `.github/PULL_REQUEST_TEMPLATE.md` 完成检查项。

---

相关：[术语表](GLOSSARY.md) · [用户指南](USER_GUIDE.md) · [MCP 协作指南](../agent/MCP_AUTHORING.md) · [插件开发与热重载](PLUGIN_DEVELOPMENT.md) · [开发指南](DEVELOPMENT.md)
