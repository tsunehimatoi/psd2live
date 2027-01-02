<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/agent/MCP_AUTHORING.md) · [한국어](../../ko/agent/MCP_AUTHORING.md) · [日本語](../../ja/agent/MCP_AUTHORING.md)

# MCP 使用与接口

[文档目录](../../README.md) · [设计与验收](AGENT_DESIGN.md) · [路线图](../ROADMAP.md)

本页说明 PSD2Live 本地 MCP 服务的接入方式、工具集机制、通用契约与按领域分组的操作索引。所有操作均使用 `domain_operation` 命名；逐项字段定义、枚举与输出契约以运行时 **`workspace_list_operations`** 与 **`workspace_get_operation`** 返回的 JSON Schema 为唯一真相源。

---

## 1. 接入与配置

1. 启动桌面应用，载入或创建工作区。
2. 打开 **设置 → MCP**（标题栏右侧齿轮），按宿主复制配置：Claude Code 命令、Codex TOML、通用 `mcpServers` JSON 或原生 Stdio 命令；「复制安装提示词」可生成供 Agent 自动配置的短提示。
3. 优先使用 **Streamable HTTP**（`/mcp`）与 Bearer 令牌，不再使用已废弃的 `/sse` 端点。
4. **仅支持 Stdio 的宿主与命令行调用**：
   - **原生 Stdio 桥接（零 Python 依赖，推荐）**：`p2l-mcp stdio` 或 `p2l mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]`，自动探测运行中的桌面/伴侣/无头实例。
   - **Shell 优先命令行套件**：`p2l server start --daemon` 启动后台守护实例，`p2l call <操作> [--body-json @文件 | --stdin] [--out-dir 目录]` 自动补齐 `state`/`project_id`/`request_id` 并落盘 PNG，`p2l help <操作或关键词>` 离线查契约与手册（旧命令 `psd2live` 保留兼容）。
   - **Python 代理脚本**：`tools/mcp_proxy.py` 仍可用作 Python SDK（`from mcp_proxy import Client`）或脚本调用，读取 `P2L_MCP_ENDPOINT` / `P2L_MCP_TOKEN`（及旧版 `PSD2LIVE_MCP_*`，缺省自动读取 `~/.psd2live/preferences.json`）。
5. 连接后先调用 `workspace_overview` 或 `workspace_inspect`，读取实际对象 ID、参数、当前 `project_id` 与不透明令牌 `state`。
6. **桌面伴侣模式（无主窗按需弹窗）**：若希望由 Agent 主导工程、仅在需要时向桌面弹出交互预览或单个 Dock 模块窗口，可用桌面版启动伴侣模式：
   - 前台启动：`p2l companion` 或 `p2l server start --companion [--open <文件>]`
   - 后台守护：`p2l server start --companion --daemon [--open <文件>]`
   - 伴侣模式默认不显示完整主编辑器窗口并跳过人类引导页，以系统托盘常驻；Agent 可通过 `stage_*` 按模块 ID 弹出任意独立窗口（如 `preview`、`parameters`、`physics`、`history`、`atlas`），用户也可随时点击「打开完整编辑器」无缝展开主窗口。纯无头 `p2l mcp` 不提供桌面窗口（`workspace_capabilities` 返回 `stage_windows: false`）。

同一设置面板可配置：启用开关、端口（`1024–65535`，默认 `23871`）、访问令牌（`32–256` 位 ASCII 字母/数字/`-`/`_`）、工具形态（`minimal` / `grouped` / `flat`）、能力范围（`cubism` / `p2lrt` / `all`）与严格范围限制（`strict_scope`）。修改并应用后会重启端点，进程内任务与请求去重记录保持不变；已连接宿主需重连，修改端口或令牌后需同步更新宿主配置。

> [!NOTE]
> 访问令牌具有编辑当前工作区的权限，仅保存在本机宿主配置中。PSD2Live 不内置图像生成模型；新增美术素材来自本地文件、内置绘画或宿主图像生成器。

---

## 2. 工具形态与能力范围（正交配置）

MCP 端点将「**工具暴露形态（Shape）**」与「**能力范围（Scope）**」拆分为两个独立维度，可通过 **设置 → MCP**、CLI 参数（`--shape` / `--scope` / `--strict-scope`）、环境变量（`P2L_MCP_*` / `PSD2LIVE_MCP_*`）或单会话 HTTP 请求头（`X-P2L-Shape`、`X-P2L-Scope`、`X-P2L-Strict-Scope`，旧头 `X-PSD2Live-*` 保留兼容）按需覆盖：

### 工具形态（`shape`）

形态决定 `tools/list` 的组织粒度；参数校验与执行语义在三种形态下完全一致：

- **极简形态（`minimal`）**：仅发布 ~10 个核心/元工具（`workspace_overview`、`workspace_inspect`、`workspace_apply_edits`、`workspace_preview_edits`、`view`、`history` 及按需检索三件套 `workspace_list_operations` / `workspace_get_operation` / `workspace_call`），初始上下文占用最低，适合上下文紧张或多 MCP 共存场景。
- **分组形态（`grouped`，兼容旧名 `core`，默认）**：核心直出 + 按能力范围裁剪的族聚合工具 + `workspace_call`，兼顾低冷启动成本与上下文体积：
  - **单项工具**：`workspace_overview`、`workspace_inspect`、`workspace_list_operations`、`workspace_get_operation`、`workspace_apply_edits`、`workspace_preview_edits`、`rig_deform`、`keyform_apply`，以及意图工具 `author_axis`、`author_physics`、`author_compile`。
  - **族工具**：`view`、`parameter`、`motion`、`expression`、`hit_area`、`pose`、`skeleton`、`path`、`physics`、`simulation`、`swing`、`modifier`、`plugin_dev`、`source_paint`、`snapshot`、`history`、`project`、`job`、`stage` 等。调用格式为 `{"op": "<子操作>", "request": {...}, "wait_ms": 20000}`，映射到 `<族>_<子操作>`；执行时仍按目标操作的精确 Schema 严格校验。
  - **通用入口**：其余操作通过 `workspace_call` 调用：`{"operation": "<操作ID>", "request": {...}, "wait_ms": 20000}`。
  - **自动上下文与等待**：`minimal` 与 `grouped` 形态下，`request_id` 与 `project_id` 可省略（自动取当前工程并由操作与规范化参数派生 `request_id`，上次同参失败时自动作为新尝试执行；`state` 仍为必填）；后台操作支持外层 `wait_ms`（`0–30000`，默认 `20000`），时限内完成直接返回终态结果，超时返回任务句柄。
- **扁平形态（`flat`，兼容旧名 `full`）**：每项允许范围内的公开操作发布为独立同名工具，附带完整精确的输入与输出 `outputSchema`，不自动派生 `request_id`/`project_id`，后台操作立即返回任务句柄。适合强类型脚本或需要逐项静态契约的客户端。

### 能力范围（`scope`）与严格护栏（`strict_scope`）

- **`cubism`**：仅包含工程基础能力与 Cubism 兼容能力（可映射至 `.cmo3` / `.moc3` / `model3` 等），隐藏 `p2lrt` 专属扩展与插件开发工具。
- **`p2lrt`**：在 `cubism` 基础上开放 `p2lrt` 原生扩展（动态表面 `surface_*`、深度触控策略 `touch_policy_*`、逻辑图 `logic_graph_*`、碰撞体 `collider_*`、实时模拟与阴影等）。
- **`all`（默认）**：开放全部能力，包括算法插件热重载开发工具（`plugin_*` / `plugin_dev_*`）。
- **严格范围（`strict_scope`）**：开启后不仅 `tools/list` 隐藏范围外工具，`workspace_call` 与 `workspace_apply_edits` 也会拒绝范围外调用并返回 `capability_disabled`，防止纯 Cubism 交付项目误写入仅运行时特性。

---

## 3. 通用契约

### 3.1 请求包装、上下文与去重

- 所有工具参数统一包装在 `{"request": {...}}` 中（族工具与 `workspace_call` 为 `{"op"/"operation": "...", "request": {...}}`）。外层与业务对象均拒绝未知字段。
- 成功返回 `{"ok": true, "operation": "...", "data": {...}}`；失败返回 `{"ok": false, "operation": "...", "error": {"code": "...", "message": "...", ...}}`。渲染与预览图像以 MCP `ImageContent`（PNG）随结果返回。
- 所有写操作及只读后台采样（`physics_simulate`、`simulation_simulate`、`simulation_compare`、`view_sample_motion`、`atlas_render_page`）均要求 `request_id`；工作区绑定写操作另需 `project_id` 与 `state`（精简模式可省略前两者）。
- `state` 是包含加载代次与持久版本的不透明令牌，不能用 `history_node_id` 代替。文档写入成功返回新的 `state` 与 `history_node_id`；逻辑无变化时 `applied: false`，不追加历史节点。
- **请求去重**：同一工程内，相同 `request_id`、操作、参数与作者的重试直接返回原结果（后台任务返回原任务句柄）。进程内保留最近 512 条记录；更改参数或意图后必须使用新 `request_id`。
- **结果契约**：注册表在执行与去重边界校验业务结果，MCP 层校验完整包装。若服务端实现与声明不符，返回 `output_contract`——该错误不能作为修改已回滚的证据，须先查询实际工程或任务状态。

### 3.2 后台任务（`job_*`）

耗时操作（导入/打开/保存/导出、再生成、修改器、物理/模拟/烘焙、绘画、拆分、插件构建等，发现元数据标注 `job_backed: true`）在应用进程内异步执行，断线重连不中断任务（应用退出后不保留）。

- 启动返回 `{"id": "job-...", "status": "...", "terminal": false, ...}`；通过 `job_wait`（`timeout_ms` `0–30000`）或 `job_get` 读取终态与 `data.result`。
- 状态流转：
  - 非终态（`terminal: false`）：`queued`、`running`、`cancelling`（不含 `result` / `error`）。
  - 终态（`terminal: true`）：`completed`（含符合 `job_result_schema` 的 `result`）、`failed`（含结构化 `error`，无 `result`）、`cancelled`（无 `result` / `error`）。
- **查询成功 ≠ 业务成功**：任务失败时 `job_get` / `job_wait` 本身返回 `ok: true`，必须检查 `data.status` 与 `data.error`。
- **提交边界**：CAS 提交前取消或冲突保留原工作区；CAS 成功后迟到的取消或界面刷新异常仍保留 `completed` 与实际提交结果。

### 3.3 原子批量与试运行

- **`workspace_apply_edits`**：在单个 `state` 上按顺序执行 `1–128` 项标记为 `batchable: true` 的文档操作。成员 `request` 只填业务字段（不重复 `state`/`project_id`/`request_id`）。后项基于前项候选模型求值，全部成功才通过 CAS 提交**一个**历史节点；任一项失败或取消整批不生效。结果返回 `changed`（新建/变更对象的 `kind:id` 句柄）。
- **`workspace_preview_edits`**：只读后台试运行 `1–128` 项几何作者操作，执行与正式提交相同的候选重建与几何安全检查，返回 `dry_run: true`、`revision`、`candidate_revision`、`would_change`、`would_commit`、`changed` 与 `diagnostics`，不发布任何状态或历史。创建曲面变形器 / Rotation / Glue 时须显式指定 `id` 以便复现候选修订。
- **`workspace_preview_regeneration`**：只读后台试运行会触发再生成的文档操作（`settings_update`、`layer_classify`、`source_split_*`、`rig_update_generation`、`modifier_*` 等；资源图层操作除外），返回预计写入的固化点 `checkpoints`（含合并问题 `issues`）、增删对象句柄 `added`/`removed`，显式修改器栈工程另返回 `modifiers` 候选报告。

### 3.4 几何安全检查与生成复制件规则

- **检查范围**：`rig_deform`、`keyform_apply`、`rig_edit_structure`、`object_edit_appearance`、`canvas_warp`、`canvas_rotation`、`canvas_glue`、`canvas_topology`、`canvas_deform_stroke`、`path_deform` 与 `layer_place`（带 `parent_deformer_id` 或 `anchor_layer_id` 时）在完整重建后、CAS 提交前接受几何安全检查。批量只在最终候选上检查，允许中间步骤临时退化并由后续步骤修复。
- **阻断与警告**：
  - 非有限坐标、非法拓扑、新增零面积退化（有向面积绝对值 `< 1e-12` 或面积比 `≤ 1e-6`）阻断提交，返回 `geometry_unsafe` 与 `diagnostics.violations`。
  - 新增局部翻面与面积不足参考形 `1%` 的局部塌缩记录在 `diagnostics.warnings`，默认不阻断提交。
  - 混合形笛卡尔积超过 `16384` 时采用确定性分散采样，报告 `scope` 明确注明采样范围。
  - 仅追加作者日志时自动缩小比较范围（`coverage.mode = "scoped"`），结构变更或非日志变更回退为全量比较（`"full"`）。
- **生成复制件与刘海开窗**：透过刘海的复制件（`<原件ID>_SeeThrough`）每次构建动态生成，任何文档操作在引用字段中点名它都会被 `generated_copy` 拒绝（应编辑原件或调整 `seeThrough*` 设置）。眼睛在刘海上开窗产生的反向蒙版只存在于成品 Rig（见 `topologyInfo.seeThroughWindow`），勿将其写回刘海文档的 `masked_by`。

### 3.5 错误码与恢复

所有错误字段均扁平合并在 `error` 对象顶层（如 `error.code`、`error.target`、`error.edit_index`）。`cancelled` 是任务状态而非错误码。

| `error.code` | 附加字段 | 含义与恢复建议 |
| --- | --- | --- |
| `invalid_request` | `field` | 请求不符合 JSON Schema；用 `workspace_get_operation` 核对字段 |
| `output_contract` | `operation`, `field` | 服务端输出与声明契约不符；先查询实际状态，勿盲目假定回滚 |
| `invalid_argument` | — | 业务参数非法；根据 `message` 修正后使用新 `request_id` 重试 |
| `invalid_edit` | `edit_index`, `edit_operation` | 原子批量中某成员执行失败，整批未提交 |
| `not_found` | `target`（批量另含 `edit_*`） | 所指对象、关键点或条目不存在 |
| `id_conflict` | `target`（批量另含 `edit_*`） | 新建或转换后的 ID 已被占用（含已删参数残留的动作/表情引用） |
| `owned_by_generator` | `target`（批量另含 `edit_*`） | 对象归摇摆、模拟、内部造型或骨骼所有，须通过对应生成器接口操作 |
| `key_incomplete` | `target`（批量另含 `edit_*`） | 关键形编辑的 `key` 缺少目标直接绑定的参数轴 |
| `topology_refused` | `target`（批量另含 `edit_*`） | 网格拓扑操作不适用于当前网格与选区 |
| `generated_copy` | `target`, `original`（批量另含 `edit_*`） | 尝试直接编辑动态生成的透过刘海复制件；改为编辑 `error.original` |
| `not_generated` | （批量含 `edit_*`） | 工程或图层尚未生成 Rig；先执行 `rig_generate` |
| `geometry_unsafe` | `diagnostics` | 候选几何存在非有限坐标、非法拓扑或新增零面积退化；按 `diagnostics.violations` 修正 |
| `tile_collides` | `layer_ids` | 纹理集图块移动、旋转或改密度后越界或与网格相交；先用 `atlas_check_placement` 检查或同批提交 |
| `modifier_conversion_mismatch` | `fields`, `objects`（批量另含 `edit_*`） | 旧工程转显式修改器栈时结果与原模型/导出不一致，原工程未改动 |
| `state_conflict` | `expected_state`, `actual_state` | 工程状态已变化；重新 `workspace_inspect` 后基于最新 `state` 协调提交 |
| `project_conflict` | `expected_project`, `actual_project` | 目标工程 ID 与当前加载工程不匹配 |
| `request_id_reused` | — | 同一 `request_id` 被用于不同操作、参数或作者；改用新 ID |
| `unsaved_changes` | — | 切换/新建工程时存在未保存修改；先保存或显式传 `discard_unsaved: true` |
| `workspace_busy` | — | 工作区正忙；等待当前操作完成后重读状态 |
| `mesh_check_timeout` | — | 断开网格检查超时 |
| `stage_unavailable` | `operation`, `recovery_hint` | 当前实例为纯无头服务，不支持桌面伴侣窗口；改用 `psd2live companion` / `server start --companion` 或退回 `view_render_model` 出图 |
| `out_of_memory` / `stack_overflow` | `exception_type` | 资源耗尽；减小画布/图层规模或层级深度后重试 |
| `io_error` / `permission_denied` | — | 本地文件路径、权限或磁盘 I/O 问题 |
| `invalid_state` / `operation_failed` | — | 业务前提不满足（如未加载工程）或其他执行失败 |

---

## 4. 意图工具

意图工具定义在 [WorkspaceIntentOperations.kt](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt)，在两种工具集下均可直接调用。写操作在捕获的 `state` 上编译为标准批量成员，走与 `workspace_apply_edits` 相同的隔离重建、几何检查与 CAS，一次提交仅产生一个历史节点。

| 工具 | 类型 | 说明 |
| --- | --- | --- |
| `workspace_overview` | 只读查询 | 一次捕获返回画布、参数（含 `kind` 与循环标记 `repeat`）、图层、变形器层级、网格数、物理组与动作片段；各列表带 `total`，按 `limit`（`1–500`，默认 `200`）截取 |
| `author_axis` | 后台批量 | 编译为 `parameter_create`（不存在时）→ `keyform_apply seed`（默认值中立形）→ `rig_deform` → 可选 `keyform_apply mirror`（`mirror: true` 时镜像到 `2×默认值 − value`）。`value` 不能等于默认值 |
| `author_physics` | 后台批量 | 编译为 `physics_put` → `physics_fit`（`fit_target` `10–300`，默认 `100`；`null` 跳过拟合）。仅传 `id` 与 `fit_target` 时重新拟合已有组；输出参数须已有作者形状 |
| `author_compile` | 只读查询 | 按请求 `state` 编译意图并返回成员列表（不修改工程），可检查调整后交给 `workspace_preview_edits` 或 `workspace_apply_edits` |

---

## 5. 按领域分组的公开操作索引

以下按领域列出全部公开操作的核心用途与关键约束；完整字段、类型与范围请通过 `workspace_get_operation` 查询。

### 5.1 工程、发现、历史与任务

| 操作 | 说明与关键约束 |
| --- | --- |
| `workspace_list_operations` / `workspace_get_operation` | 按 `domain`、`kind`、`query` 分页发现操作；按 `id` 读取完整输入/输出 Schema 与 `job_backed`/`batchable` 元数据 |
| `workspace_inspect` | 按 `scope`（`project`/`settings`/`preview`/`generation`/`objects`/`layers`/`parameters`/`physics`/`swings`/`paths`/`simulations`/`interiors`/`vertex_groups`）或 `target`（`kind:id`）查询同一捕获版本。`scope=project` 包含三项观察质量报告：`quality.overrides`（版本 4：覆盖冲突/孤立、`SUPERSEDED_ENTRY_SKIPPED`、`SEE_THROUGH_DROPPED`）、`quality.regeneration`（版本 2：再生成合并问题与 `REGENERATION_REPAIR_AVAILABLE`）、`quality.skeleton`（版本 1：`SKELETON_BINDING_INEFFECTIVE`、`SKELETON_TORSO_BYPASSED`、`SKELETON_BINDING_MISSING`），均不阻断操作（`can_proceed: true`）。`scope=layers` 也列出导入模型的网格（不含 `mesh` 设置） |
| `workspace_apply_edits` / `workspace_preview_edits` / `workspace_preview_regeneration` | 原子批量提交、几何试运行、再生成/修改器试运行（均后台任务） |
| `project_import_psd` | 从绝对 PSD 路径新建工程（后台任务）。可选 `modifiers`（`recommended` 默认 / `empty` / `minimal` / `default` / `full` / `custom`）；仅 `custom` 可传 `preset` |
| `project_reload_psd` | 从绝对 PSD 路径重载外部图像到当前工程（后台任务），保留作者 Rig、工程路径与历史；变化图层替换本地绘画，裁切新像素的网格自动重建并迁移 Rig 数据，不兼容的画布/结构变化将被拒绝 |
| `project_create_artwork` | 从 `1–32` 个本地 PNG/WebP/TIFF/BMP 图层按位置新建工程（后台任务） |
| `project_create` / `project_import_layout` | 新建未生成的空工程，或从 [Layout 清单](../spec/LAYOUT_MANIFEST.md)（`.json` 或 `.zip`）新建未生成 Layout 工程（后台任务） |
| `project_import_cmo3` | 从绝对路径导入 CMO3（`mode: new | replace`，后台任务）；不套用 PSD 自动 Rig 或动作预设 |
| `project_open` / `project_save` / `project_save_as` | 打开/保存 `.psd2live` 归档（后台任务）；切换工程默认拒绝未保存修改，除非传 `discard_unsaved: true` |
| `project_export_model` / `project_export_target` / `project_export_psd` | 导出模型文件族（写 `.psd2live.json`）、按指定导出目标导出（写 `<name>.<target>.report.json`，`settings` 键列表内联在 Schema 说明中）或导出 PSD（`scale: 1|2|4`）；均为后台任务 |
| `history_checkpoint` / `history_list` / `history_checkout` | 创建检查点、查看分支历史或切换 `HEAD`（检出旧节点继续编辑形成分支） |
| `history_log` / `history_status` / `history_diff` | 按提交链查询历史日志、查看当前分支/分离头指针与存储统计（Packfile 数量、松散比例、整理阈值），或对比任意两个历史节点的 Merkle 树差异 |
| `history_branch` / `history_tag` | 管理 Git 兼容分支（`list`/`create`/`rename`/`delete`）与里程碑标签（受保护引用在 GC 时自动保留） |
| `history_cherry_pick` / `history_reset` / `history_squash` / `history_gc` | 将指定提交的编辑增量遴选重放到 `HEAD`；将 `HEAD`（及当前分支）重置到目标引用；将线性区间折叠为等价单提交（保留热区与里程碑）；后台执行可达性垃圾回收、清理孤立节点并可选重打包 v3 Packfile（`history_gc` 为后台任务） |
| `history_annotation_put` / `history_annotation_delete` / `history_annotation_get` | 读写历史节点的显示标题、备注与隐藏标记（辅助数据，不改变历史树或修订号） |
| `job_get` / `job_wait` / `job_list` / `job_cancel` | 查询、等待、分页列出或请求取消进程内后台任务 |

### 5.2 素材库、分层导入与参考图

详细工作流见 [分层导入与素材库](../guide/LAYOUT.md) 与 [Layout 清单规范](../spec/LAYOUT_MANIFEST.md)。文档类操作均可进入 `workspace_apply_edits`，单独调用时返回后台任务句柄。

| 操作 | 说明与关键约束 |
| --- | --- |
| `material_import` / `material_add` | 从 `1–64` 个本地路径（图片/PSD/CMO3/SVG/Layout 清单/文件夹，单图 ≤16MP）导入素材库；可选 `folder_id`、`as_reference`、`reference_under`。`material_add` 为内部暂存提交成员 |
| `material_list` / `material_get` / `material_preview` | 查询目录/条目（支持 `query`/`kind`/`unused` 过滤）、读取详情（SVG 可选 `include_svg`）或渲染预览 PNG |
| `material_folder_create` / `material_move` / `material_rename` / `material_delete` / `material_tag` | 整理素材文件夹与标签；仍被未删除图层引用的素材拒绝删除 |
| `material_set_resolution` / `material_paint` / `material_adjust` / `material_set_pixels` | 调整 SVG 纹理分辨率（单边 ≤4096）、在素材像素坐标直接绘画（1–512 笔）或翻转/调色；使用该素材的图层同步更新 |
| `material_crop` / `material_set_placement` / `material_peel` | 无损裁剪新素材、设置默认画布位置、按去除部件后的生成图 `revealed` 剥离部件与底图 |
| `material_draw` / `layout_set_drawing_kit` | 用 SVG `viewBox`（画布坐标）绘制/增量编辑矢量部件并配置共享色板、样式表与 `<defs>` |
| `material_fork` / `material_unlink` / `material_adopt_layers` / `material_mark_reference` | 为共用素材的图层分叉独立副本（`material_unlink` 为兼容旧名，仍可调用）；补登记旧工程无素材图层；标记默认参考属性 |
| `material_export_png` / `material_export_psd` | 后台导出素材条目原图 PNG 或将文件夹导出为 PSD |
| `layout_set_reference` / `layout_add_reference` / `layout_order_reference` | 管理画布参考图（位置、旋转、不透明度、前景/垫底、关键形固定点 `points`/`pin`） |
| `reference_set_mode` / `reference_set_opacity` / `reference_place_grid` | 在 `background` / `layer` / `foreground` 之间切换参考模式、调不透明度，或将关键形网格图均分裁切并固定为参考图层 |
| `reference_sample` / `reference_trace` / `reference_snap` | 对参考图取色/提取调色板、魔棒描轮廓（返回多边形与 SVG 路径）或将点吸附到线条中心 |
| `layer_place` | 将素材条目或文件夹放置为新源图层；支持 `rect`/`at`/`layer_id`/`reference`，以及 `parent_deformer_id`、`anchor_layer_id`、`in_front`（带父级或锚点定位时支持 `workspace_preview_edits`） |
| `layer_tag` / `layer_set_variant` / `layer_mark_reference` / `layer_pin_reference` / `layer_reorder` | 设置语义标签、开关/差分属性、参考图层状态与固定关键形点，以及未生成图层的上下顺序 |
| `rig_generate` | 对未生成工程构建 Rig，或将新放置图层与待生效分类三方合并到已有 Rig；可选 `refresh_geometry` 与 `preset_group`（显式栈默认 `modern-standard`，`none` 不添加） |

### 5.3 源图层、拆分、绘画与纹理集

| 操作 | 说明与关键约束 |
| --- | --- |
| `layer_classify` / `layer_mesh_update` | 更新图层类型、语义角色、侧别、`part` 子角色、差分参数，或逐层覆盖/重置自适应网格参数（含 `wrap`）；已生成图层的分类变更标记 `pending: true`，在下一次 `rig_generate` 生效 |
| `layer_import_images` | 批量导入 `1–128` 张本地图片为独立网格图层（单文件 ≤64 MiB / 16MP，整批 ≤32MP；不可批量） |
| `layer_transform` / `layer_draw_order` | 对任意图层做画布仿射变换（`matrix` 或 `translate`/`scale`/`rotate`/`pivot`，不改像素与 UV）；或设置 `0–1000` 显式绘制顺序（`null` 重置） |
| `layer_mesh_rebuild` / `layer_mesh_fill_stroke` | 按当前像素重建图层网格并迁移绑定；或沿网格轮廓填充/描边到源纹理且保持拓扑不变 |
| `layer_mesh_structure` / `layer_mesh_structure_preview` | 沿纹理中的褶皱/明暗/图案线重建网格内部布点（保留外轮廓带，有内部造型时自动重烘焙）；`preview` 只读返回识别线与候选网格 |
| `layer_delete` / `layer_restore` | 彻底删除源图层及其网格与引用（不可删最后一层，撤销靠 `history_checkout`）；`layer_restore` 仅用于恢复旧版本软删除的图层 |
| `source_sample_color` | 读取源图层指定画布整数坐标的 RGBA |
| `source_get_components` / `source_split_components` / `source_split_polygon` / `source_split_depth` | 查询可拆分连通块，执行连通块拆分、多边形（`3–32` 点）拆分或前后深度遮挡拆分（见 [深度拆分](../guide/DEPTH_SPLIT.md)）；支持预设新对象 ID 供同批后续引用 |
| `source_paint_brush` / `source_paint_pencil` / `source_paint_eraser` / `source_paint_bucket` / `source_paint_shape` / `source_paint_clear` | 按画布坐标在图层自身栅格密度上单笔落笔（默认 `rebuild_mesh: false` 保留网格并裁切溢出为新层；`true` 扩展并迁移绑定）。导入模型的网格直接画在其显示的纹理页上：网格外的笔迹会丢失，显示相同像素的网格一并改变，且拒绝 `rebuild_mesh` |
| `paint_session_begin` / `paint_session_list` / `paint_session_control` / `paint_session_commit` | 交互式多笔触草稿会话（支持 `layer_id` 或 `material_id`），支持选区、`contour_fill_stroke`、`transform`、`blur`、`fill`、`gradient`、`symmetry` 与 `lock_alpha`，确认时一次提交历史 |
| `layer_get_texture` / `atlas_get` / `atlas_check_placement` / `atlas_render_page` | 查询图层画布矩形/栅格/图块、纹理集预算与占用、预检放置碰撞，或后台渲染纹理页 PNG。对导入模型的网格，栅格是其所显示的纹理页部分 |
| `layer_set_canvas_rect` / `layer_replace_image` / `layer_set_pixel_density` / `atlas_set_tile` / `atlas_set_budget` / `atlas_pack` | 6 项可批量纹理集编辑：调整画布矩形、替换图像（批量仅接受 `png_base64`）、设密度/锁定、定位/旋转图块、设预算与自动排布、按网格或矩形一次性打包 |
| `asset_prepare_reference` / `asset_import_png` / `asset_register` / `asset_preview_composite` / `asset_inspect` / `asset_reprocess` / `layer_add_from_asset` / `layer_set_placement` / `layer_finalize_placement` | 旧参考包配准与前景去底工作流（普通图片优先使用 `material_import` → `layer_place`） |

### 5.4 Rig 预设、设置与显式修改器栈

架构契约见 [Rig 预设架构](../spec/RIG_PRESETS.md) 与 [修改器指南](../guide/MODIFIERS.md)。

| 操作 | 说明与关键约束 |
| --- | --- |
| `module_catalog` | 只读（无需打开工程）：列出全部部位、基础算法、可叠加模块及数值范围；打开工程时另返回 `modern`、启用状态、实测/估计成本与 `eye_structure`（含 `sourceStamp`） |
| `settings_update` | 更新自动 Rig、网格（含 `meshUnits`、`meshTrace`、`meshWrap`、`meshAlphaCoverage`）、贴图高清化、物理、动作与导出配置；支持按字段合并 `rigTuning` 与 `rig`（`bases`/`modules`/`moves`/`eyeParts`） |
| `rig_update_generation` | 为兼容而保留，不做任何更改；带修改器栈的工程与导入的 CMO3 模型会拒绝。请改用 `rig_generate`。 |
| `modifier_catalog` / `modifier_plan` / `modifier_stack` / `modifier_apply_plan` | 查询注册算法/预设组/`baselines`/`presets`；只读规划添加项（支持物理/动作/模拟预设）；读取当前栈、贡献、`owned_keyforms`、`override_issues` 与 `organization`；只读预览 `modifier_apply`（`scope: prefix | selected`）的影响 |
| `modifier_convert` / `modifier_initialize` | 将旧工程显式转换为修改器栈（经模型与导出等价校验，不一致报 `modifier_conversion_mismatch`）；或在空白栈上完成源图导入初始化（`modifiers` + 可选 `preset`） |
| `modifier_add` / `modifier_add_group` / `modifier_update` / `modifier_enable` / `modifier_move` / `modifier_organize` / `modifier_remove` | 编辑显式修改器栈实例、配置、启停、求值顺序、文件夹组织（不改变求值顺序）与移除（保留休眠覆盖并退休 ID） |
| `modifier_apply` / `modifier_switch` / `modifier_upgrade` / `modifier_use_opening_artwork` | 固化修改器（`scope: "prefix"` 默认固化前缀，`"selected"` 仅固化所选项）；按预设库 ID 整体切换预设（可选 `richness: base | minimal | standard | full`）；显式可逆地将单个实例（`instance_id` + 可选 `target_version`）或全部可升级实例（`upgrade_all: true`）升级到更新的已安装插件版本（单步可撤销，跳过已固化节点）；启用拟合嘴部修改器隐藏的张嘴原画及匹配牙齿/舌头 |
| `modifier_code_plan` / `modifier_code_apply` | 规划并原子将选定修改器实例切换到候选插件开发构建产物（带签名 `plan_token`，后台任务） |

### 5.5 变形、关键形、拓扑、对象与路径

画布交互与路径细节见 [画布编辑](../guide/CANVAS_EDITOR.md) 与 [变形路径](../guide/DEFORM_PATHS.md)。

| 操作 | 说明与关键约束 |
| --- | --- |
| `rig_deform` | 在明确参数键上对 Mesh/Warp 施加 `1–16` 个形变操作（`translate`/`scale`/`rotate`/`arc`/`curve`/`landmarks`），支持按 `selection.indices` 软选择（`soft_radius`/`falloff`） |
| `keyform_apply` | 关键形批处理（`1–128` 项）：`seed`、`copy`、`set`（通道/旋转）、`delete`、`mirror`（竖直镜像）、`reset`（支持 `all_keys`/`to: rest`）、`interpolate`、`paste`（支持 `ratio`/`flip`/`channels`）、`multi_key`（批量改通道） |
| `rig_create_warp` | 为共用父 Warp 的网格创建贴合包络的独立 Warp（`rows/columns` 1–32 默认 16，`fit_local` 默认 true） |
| `object_edit_appearance` / `rig_edit_structure` | 有序编辑名称、显隐、父级改挂（网格支持 `space=local|canvas`，变形器仅 `local`）、静态外观（混合模式、遮罩、剔除等）、变形器删除与参数文件夹/2D 关联 |
| `object_find` / `object_rename` / `object_paste` / `mesh_duplicate` / `object_convert_id` | 查找/批量改名（正则、前后缀、左右互换、Cubism 3 标准 ID）、确定性复制对象子树、复制网格拓扑、全局转换对象 ID（同步更新关键形、动作、表情、快照与时间轴辅助） |
| `canvas_warp` / `canvas_rotation` / `canvas_glue` / `canvas_topology` | 创建画布 Warp/旋转变形器（`origin` 为画布像素）/Glue（需两个不同网格），或执行网格拓扑编辑（`merge`/`duplicate`/`delete`/`connect`/`subdivide`/`split`/`knife`/`add_points`/`delete_edges`/`retriangulate`） |
| `canvas_deform_stroke` / `canvas_glue_edit` / `mesh_get_topology` | 画布变形笔刷（`brush`/`smooth`/`inflate`）、Glue 权重与连接编辑、分页读取网格顶点/三角形/轮廓边索引 |
| `warp_get_controls` / `warp_set_topology` / `warp_bezier_divisions` / `warp_bezier_anchor` / `warp_bezier_handle` / `warp_bezier_reset` | 读取/重采样 Warp 拓扑与持久化 Bezier 编辑控制点（父级局部坐标） |
| `path_get` / `path_list` / `path_preview` / `path_put` / `path_delete` / `path_deform` | 网格局部坐标的变形路径查询、预览、绑定与关键形烘焙 |
| `interior_put` / `interior_delete` | 单网格内部造型生成/开关（最多 64 条引导线）与删除，写原生紧凑关键形与物理组 |
| `shadow_world_set` / `shadow_auto_generate` / `shadow_put` / `shadow_delete` / `shadow_apply` | 配置主光方向/颜色/合成模式、自动或手动管理投影与侧影（`cast`/`form`）并支持单条固化 |
| `hit_area_put` / `hit_area_delete` / `hit_area_preset` / `hit_area_list` / `hit_area_test` | 管理导出到 `model3.json` 与 `.p2lrt` 的点击区域，或在指定姿态与画布点做命中测试 |

### 5.6 骨骼、动作、表情、姿势与时间轴辅助

详见 [骨骼系统](../guide/SKELETON.md) 与 [动画制作](../guide/ANIMATION.md)。

| 操作 | 说明与关键约束 |
| --- | --- |
| `skeleton_get` / `skeleton_propose` / `skeleton_auto` / `skeleton_put` / `skeleton_enable` / `skeleton_bone` / `skeleton_move` / `skeleton_bind` / `skeleton_remove` / `skeleton_delete` / `skeleton_pose` | 读取/推断/编辑骨架与画元绑定；`skeleton_pose` 按画布目标点求 FK/IK 参数值（只读，不写历史） |
| `skeleton_draft_open` / `skeleton_draft_list` / `skeleton_draft_get` / `skeleton_draft_edit` / `skeleton_draft_preview_transfer` / `skeleton_draft_commit` / `skeleton_draft_cancel` | 与骨骼编辑器共用的私有骨架草稿会话（支持 `flex` 柔性链、`straighten` 拉直、权重绘制与转移，提交时按草稿谱系 CAS） |
| `motion_list` / `motion_get` / `motion_sample` / `motion_put` / `motion_create` / `motion_duplicate` / `motion_rename` / `motion_properties` / `motion_delete` / `motion_seed_builtin` / `motion_preset` | 读写动作片段（`MotionClip`）、采样插值姿态、复制/改名/调属性与管理内置生成动作 |
| `motion_set_key` / `motion_delete_key` / `motion_remove_curve` / `motion_pose` / `motion_move_keys` / `motion_delete_keys` / `motion_paste_keys` / `motion_replace_keys` / `motion_close_loop` | 编辑参数曲线与关键帧（支持 `LINEAR`/`BEZIER`/`STEPPED`/`INVERSE_STEPPED`、循环参数最多 ±64 圈与首尾无缝闭环） |
| `motion_set_event` / `motion_delete_event` / `motion_events` | 管理 `motion3` UserData 事件并读取全部事件与网格用户数据 |
| `motion_bake_physics` / `motion_bake_lip_sync` | 后台将源动作经当前生效物理烘焙为非循环新片段（可选 `tail_seconds` `0–30`）；或将本地整数 PCM WAV 振幅及可选 `vowel_cues`（A/I/U/E/O）烘焙为口型动作片段 |
| `expression_create` / `expression_put` / `expression_update` / `expression_set_entries` / `expression_capture` / `expression_delete` / `expression_duplicate` / `expression_move` / `expression_reset` / `expression_list` / `expression_get` | 读写 `exp3` 表情（`ADD`/`MULTIPLY`/`OVERWRITE`、淡入淡出、从姿态/快照捕获） |
| `pose_put` / `pose_add_group` / `pose_set_group` / `pose_delete_group` / `pose_update` / `pose_clear` / `pose_get` | 读写 `pose3` 互斥部件组、链接部件与切换淡入（同批删除多个组时请从大下标删起） |
| `timeline_aids_get` / `timeline_bookmark_set` / `timeline_shy_set` / `timeline_freeze_set` / `timeline_marker_put` / `timeline_marker_delete` / `canvas_guides_get` / `canvas_guides_set` | 读写时间轴书签、掩盖/冻结轨道、标记与画布标尺辅助线（最多 256 条）；随工程保存，不进历史、不导出 |

### 5.7 摇摆、物理、模拟与模型预设

详见 [摇摆生成](../guide/SWING.md)、[物理](../guide/PHYSICS.md)、[模拟与烘焙](../guide/SIMULATION.md) 与 [模拟纹理方向规范](../spec/SIM_TEXTURE_DIRECTIONS.md)。

| 操作 | 说明与关键约束 |
| --- | --- |
| `swing_put` / `swing_delete` / `swing_preview` / `swing_preview_get` / `swing_preview_render` / `swing_preview_commit` | 在 Warp 或 Mesh 上生成左右/上下摇摆与摆锤（`delete` 可 `bake` 为普通关键形）；支持私有试听草稿与提交 |
| `physics_put` / `physics_delete` / `physics_simulate` / `physics_fit` / `physics_config` / `physics_import` | 管理 Cubism 摆锤物理组（`1–16` 节、仅角度输出）、后台阶跃采样、按标准晃动或 `observed_peaks` 自动拟合倍率、设求值顺序与计算 FPS（`0` 或 `1–240`）、导入 `physics3.json`。显式修改器栈下未固化的生成组须通过所属修改器配置 |
| `physics_audition` / `physics_audition_step` / `physics_audition_get` | 选中物理组的交互试听会话，不改文档或历史；返回的 `peaks` 可直接作为 `physics_fit` 的 `observed_peaks` |
| `physics_preset_list` / `physics_preset_put` / `physics_preset_rename` / `physics_preset_delete` / `physics_apply_preset` | 管理全局输入/摆锤预设库（使用独立 `library_state`）并将预设应用到文档物理组 |
| `simulation_put` / `simulation_delete` / `simulation_simulate` / `simulation_compare` / `simulation_bake` / `simulation_clear_bake` | 网格 2D 布料/头发模拟与烘焙（参数 `ParamSim<id>_<k>` / `_Y` 与摆锤 `PhysicsSim_<id>`），支持 `obstacles` 碰撞体、`texture_directions` 布料纹理方向稀疏场、`training_clips`、`input_ranges`、`outputs` 增益/范围覆写与 `compare` 视觉误差对比 |
| `simulation_preview` / `simulation_preview_step` / `simulation_preview_get` / `simulation_preview_render` | 私有实时模拟会话，显式 `dt` 步进与渲染 |
| `vertex_group_update` / `vertex_group_paint` | 按规则（`fill`/`outline`/`gradient`/`glue`/`region`）或笔刷编辑仅供编辑器模拟使用的顶点权重组（不导出） |
| `model_apply_preset` | 一键应用模型模拟预设（`front_hair`、`back_hair`、`clothing`、`auto_weights`、`classic_front_hair`、`classic_back_hair`、`remove_clothing`），后台烘焙并提交单个历史节点 |

### 5.8 预览姿态、视图渲染与画布显隐

View 系列直接从捕获的已提交模型渲染 PNG，不依赖桌面截图，也不读取或改动用户当前作者姿态。请求中未给出的参数按**参数默认值**渲染；省略 `include_layer_ids` 时遵循活动画布的局部显隐与 solo。

| 操作 | 说明与关键约束 |
| --- | --- |
| `preview_set` / `preview_reset` / `preview_pose` | 修改已提交的作者预览参数与锁（`set` 可叠加 `expression`）；`preview_pose` 支持 FK/IK 目标与 `auto_key` 原子打键 |
| `preview_playback` / `preview_playback_get` / `preview_physics` | 控制进程内临时播放时钟、指针跟踪（`smooth`）与物理预览步进，不推进文档状态 |
| `snapshot_create` / `snapshot_update` / `snapshot_delete` / `snapshot_apply` / `snapshot_get` / `snapshot_list` | 保存、编辑与应用命名参数快照（保留锁、按范围钳制、不写时间轴关键帧） |
| `canvas_visibility` / `canvas_visibility_get` | 按 `workspace_id`/`canvas_id`/`mode`（`edit`/`preview`）读写局部图层/变形器显隐与 solo，不影响导出可见性 |
| `view_render_model` / `view_render_layer` / `view_render_context` | 按 `canvas_rect` 或 `focus_layers` 渲染模型、单层或上下文；`view_render_model` 支持参考图对照（`reference`）、坐标网格（`grid`）、素材轮廓（`outline_material_ids`）与纹理密度热力图（`density`） |
| `view_render_poses` | 在同一捕获版本与固定画布矩形下比较 `1–9` 个姿态并输出带标签拼图 |
| `view_check_coverage` / `view_compare_history` / `view_sample_motion` | 测量指定矩形 Alpha 覆盖、对比历史节点，或后台按时间采样导出动作（`2–32` 帧、最长 10 秒、`1–9` 个采样点，需可选原生运行时） |

### 5.9 算法插件与开发工作流

详见 [算法插件](../guide/ALGORITHM_PLUGINS.md)。插件管理与开发脚手架均不要求已打开工程。

| 操作 | 说明与关键约束 |
| --- | --- |
| `plugin_list` / `plugin_inspect` / `plugin_install` / `plugin_enable` / `plugin_disable` / `plugin_uninstall` | 列出/检查/安装（本地目录、ZIP 或 Git URL + 可选 `ref`）/启停/卸载算法插件（内置算法可启停不可卸载）。除 `plugin_list` 外均为后台任务；描述中的 `context_version`/`provides`/`requires` 声明上下文版本与依赖 |
| `plugin_dev_contract` / `plugin_dev_scaffold` / `plugin_dev_list` / `plugin_dev_register` / `plugin_dev_build` / `plugin_dev_export` / `plugin_dev_detach` | 完整插件开发闭环：查询宿主契约与示例、后台生成独立 Kotlin/Gradle 脚手架、列出/登记本地源码、后台构建封存候选产物、导出可安装 ZIP（[分享开发构建](../guide/ALGORITHM_PLUGINS.md#分享开发构建)）或解绑源码 |

### 5.10 桌面伴侣窗口（`stage_*`）

适用于桌面 GUI 与伴侣模式（`psd2live companion` / `psd2live server start --companion`），不要求已打开工程。每个伴侣窗口承载一个独立 Dock 模块并具备原生缩放边缘与自定义标题栏；需要同时查看多个模块时使用不同 `window_id` 弹出多个窗口即可。

| 操作 | 说明与关键约束 |
| --- | --- |
| `stage_catalog` | 列出所有可弹出的 Dock 模块 ID（`preview`、`canvas`、`hierarchy`、`skeleton`、`layers`、`history`、`parameters`、`inspector`、`tools`、`mesh`、`settings`、`animation`、`animationEditor`、`physics`、`simulation`、`interior`、`shadow`、`logicGraph`、`atlas`、`texture`、`materials`、`log`）及当前实例是否支持桌面窗口 |
| `stage_open` | 按 `window_id`（默认同 `module`）幂等弹出或原地更新单模块独立窗口；支持 `title`、`width`/`height`、`always_on_top`、`transparent`、`focus`（首次弹出默认置前，原地更新默认静默刷新）以及可选 `pose`/`reset_pose`/`camera`。若窗口被用户手动关闭（`closed_by: "user"`），默认跳过重开并返回 `skipped_user_closed: true`，仅在显式传 `force_reopen: true` 时重新弹出 |
| `stage_list` | 查询当前已打开及最近关闭的伴侣窗口列表（含 `closed_by: "user" \| "agent"`）与主编辑器显隐状态 |
| `stage_close` | 按 `window_id` 关闭单个伴侣窗口，或传 `all: true` 关闭全部伴侣窗口 |
| `stage_main_window` | 控制完整主编辑器窗口的显示、隐藏与聚焦（`visible`、`focus`），在伴侣态与完整编辑器间无缝切换 |

---

## 6. 最小调用示例

以下 JSON 均为工具参数（非 HTTP/JSON-RPC 外层），示例中的 ID、`state` 与坐标须替换为当前工程返回值。精简模式下 `project_id` 与 `request_id` 可省略。

查询工程概览与对象：

```json
{"request": {"scope": "project"}}
```

固定镜头多姿态对比（`view_render_poses`）：

```json
{
  "request": {
    "viewport": {"mode": "canvas_rect", "left": 0, "top": 0, "width": 1000, "height": 1000},
    "poses": [{"ParamAngleX": -30}, {"ParamAngleX": 0}, {"ParamAngleX": 30}],
    "columns": 3,
    "target_long_edge": 1024
  }
}
```

原子批量编辑（`workspace_apply_edits`）：

```json
{
  "request": {
    "state": "opaque-state-from-inspect",
    "summary": "Create an axis and its motion key",
    "edits": [
      {"operation": "parameter_create", "request": {"parameter_id": "ParamAccessory", "name": "Accessory", "min": -1, "max": 1}},
      {"operation": "motion_put", "request": {"clip": {"id": "accessory", "name": "Accessory", "duration": 1}}},
      {"operation": "motion_set_key", "request": {"id": "accessory", "parameter": "ParamAccessory", "key": {"time": 0, "value": 1}}}
    ]
  }
}
```

---

## 7. 对照图层高清候选

`material_vectorize_hd` 接受 `layer_ids` 和 `density`。通过静态测量的 SVG 随工程保存为候选，当前图层继续使用原材质。用 `material_hd_report` 的 `route`、`attempts` 和 `status` 查看分流、衬底、门禁指标及退回原因。

`view_compare_hd` 接受 `layer_id`、`scale`（1、2 或 4）、可选姿态 `parameters` 和局部左上角 `origin: [x,y]`。两张 PNG 依次为原稿与候选，在当前可见层组中使用同一姿态和 128 × 128 画布像素的选区。可用返回的 `rect` 锁定位置，或平移检查细笔触、柔光和交界线。图层菜单也可打开对照。明确采用时调用 `material_adopt_hd`。需要临时换装查看完整动作可用 `material_preview_hd`，再以 `material_revert_hd` 切回原层。两种换装都保留原材质引用。

桌面安装默认通过 `~/.psd2live/locks/unlimited-svg.lock` 排队。共用一台推理服务的进程应设置同一 `PSD2LIVE_SVG_LOCK` 绝对路径。JVM 参数 `-Dpsd2live.svg.lock=...` 优先。客户端持排他锁直至收到响应，遇 503 释放锁并退避。服务地址和超时可分别用 `-Dpsd2live.svg.endpoint=...` 和 `-Dpsd2live.svg.timeoutMs=...` 配置。

## 8. 相关实现

- [应用层操作总注册](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceOperations.kt)
- [作者操作与 Schema](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuthoringOperations.kt)
- [原子批量与试运行](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceDocumentBatch.kt)
- [意图操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt)
- [辅助状态操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuxiliaryOperations.kt)
- [MCP 工具目录与族定义](../../../modules/app-core/src/main/kotlin/io/github/psd2live/agent/AgentToolCatalog.kt)
- [伴侣舞台窗口契约与操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceStageOperations.kt)
- [Git 历史与存储维护操作](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceHistoryGitOperations.kt)
- [工程存储](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
