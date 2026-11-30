<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/agent/MCP_AUTHORING.md) · [한국어](../../ko/agent/MCP_AUTHORING.md) · [日本語](../../ja/agent/MCP_AUTHORING.md)

# MCP 使用与接口

[文档目录](../../README.md) · [设计与验收](AGENT_DESIGN.md) · [能力实测](../STATUS.md)

公开定义位于应用层 [WorkspaceAuthoringOperations.kt](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceAuthoringOperations.kt) 、[WorkspaceDocumentBatch.kt](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceDocumentBatch.kt)、[WorkspaceAuxiliaryOperations.kt](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceAuxiliaryOperations.kt) 和 [WorkspaceOperations.kt](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceOperations.kt)，MCP 绑定见 [AgentToolCatalog.kt](../../../src/main/kotlin/io/github/psd2live/agent/AgentToolCatalog.kt)。工具使用 `domain_operation` 名称；旧的分支工具已删除，没有兼容别名。用 `workspace_list_operations` 分页发现能力，再用 `workspace_get_operation` 读取单项完整 schema。

## 接入

1. 启动桌面应用，载入或创建工作区。
2. 打开 **设置 → MCP**（标题栏右侧的齿轮），按宿主复制命令或配置：Claude Code 命令、Codex TOML、通用 `mcpServers` JSON（地址字段因宿主而异）或 Stdio 代理。「复制安装提示词」生成一段让 Agent 自行配置的短提示。
3. 优先使用 Streamable HTTP 和 Bearer 令牌。不要改用已废弃的 `/sse` 端点。
4. 仅支持 Stdio 的宿主使用 Python 3 运行 `tools/mcp_proxy.py`；代理读取 `PSD2LIVE_MCP_ENDPOINT` 和 `PSD2LIVE_MCP_TOKEN`，未设置时在 Windows 上读取应用保存的端口与令牌。脚本与命令行也用它调用：`python tools/mcp_proxy.py call <操作> [JSON | @文件] [--edit] [--out 目录]`（`--edit` 自动填入当前 `state`，图片存为 PNG）、`python tools/mcp_proxy.py operations`；Python 中 `from mcp_proxy import Client` 后 `call` / `edit`，两种工具档案都适用，后台操作等到结束再返回结果。
5. 列出工具后调用 `workspace_inspect`，读取实际对象 ID、参数、当前 `project_id` 与 `state`。

同一对话框设置是否启用服务、端口（1024–65535，默认 23871）、访问令牌（32–256 个字母、数字、`-`、`_`，可重新生成或自行填写）和工具集，保存在用户偏好中，应用后重启端点。重启保留进程内任务与请求去重记录；已连接的宿主需重连，改了端口或令牌还要更新宿主配置。

令牌允许编辑当前工作区，应保留在本机宿主配置中。工具不提供图像生成模型；新增图片可来自已有像素、绘画或宿主的图像生成器。

## 工具集

工具集只决定 `tools/list` 发布哪些工具，所有操作在两种工具集下都能调用，执行与校验相同。

- **精简（默认）**：27 个工具，直接覆盖 123 项操作（输入 schema 与说明约 8.5 万字符；完整工具集约 76 万字符，另有约 426 万字符的输出 schema）。
  - 单项工具：`workspace_overview`、`workspace_inspect`、`workspace_list_operations`、`workspace_get_operation`、`workspace_apply_edits`、`workspace_preview_edits`、`rig_deform`、`keyform_apply`，以及意图工具 `author_axis`、`author_physics`、`author_compile`（见[意图工具](#意图工具)）。
  - 族工具：`view`、`parameter`、`motion`、`expression`、`hit_area`、`pose`、`skeleton`、`path`、`physics`、`simulation`、`swing`、`modifier`、`source_paint`、`snapshot`、`history`、`project`、`job`。调用 `{"op":"set_key","request":{...},"wait_ms":20000}` 执行 `<族>_<op>`（此例为 `motion_set_key`），结果的 `operation` 为该操作 ID，`request` 按该操作的完整 schema 校验。成员取注册表中带该前缀的全部操作，私有草稿、试听与实时预览会话（`skeleton_draft_*`、`physics_audition*`、`*_preview*`）、历史注释和全局物理预设库除外。族工具发布各成员字段的扁平并集（不含 `oneOf`、`const`、`$ref`，形状因成员而异的字段只给说明），各 op 的必填字段列在工具说明中。
  - 其他操作经 `workspace_call` 调用：`{"operation":"layer_classify","request":{...}}`。操作 ID 同时是 `workspace_apply_edits` 成员名。
  - 不发布 `outputSchema`（结果仍以 `structuredContent` 返回，契约见 `workspace_get_operation`）；原子批量的 `edits` 成员只发布操作名枚举与 `request` 对象，成员字段执行时按单项 schema 严格校验。
  - `request_id` 与 `project_id` 可省略。`project_id` 取当前加载的工程；`state` 仍为必填，属于其他加载的 `state` 照常报 `state_conflict`。`request_id` 由操作与参数（含 `state`）派生，相同参数的重试取回原结果；上次相同调用已失败（含任务 `failed/cancelled`）时，再次调用作为新尝试执行。
  - 后台操作接受 `wait_ms`（0–30000，默认 20000）：任务在时限内结束则直接返回终态与结果（与 `job_wait` 相同结构），否则返回运行中的任务，继续用 `job_wait`。`wait_ms: 0` 立即返回任务句柄。
- **完整**：每项操作一个工具，发布完整输入与输出 schema，不派生上下文、不等待任务。适合按需加载工具的宿主或需要逐项契约的客户端。

## 意图工具

意图工具是注册表中的普通公开操作（两种工具集都可调用），定义在 [WorkspaceIntentOperations.kt](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceIntentOperations.kt)。写入类在请求的 `state` 对应的捕获模型上把意图编译成现有批量成员，再走与 `workspace_apply_edits` 相同的原子批量（`startDocumentBatch`）：重建、几何检查、CAS 全部相同，一次成功只追加一个历史节点，不新增日志语义。任务结果与 `workspace_apply_edits` 相同（`edit_count` 为编译出的成员数）；编译期发现的问题以 `invalid_argument` 立即返回，成员执行失败以 `invalid_edit` 指出成员序号与操作。捕获版本与请求 `state` 不同时报 `state_conflict`。

| 工具 | 编译为 | 说明 |
| --- | --- | --- |
| `workspace_overview` | 只读查询 | 一次捕获返回画布、参数、图层、变形器层级（含父级与子对象数）、网格数、物理组（输入/输出参数）与动作片段；每个列表带 `total`，按 `limit`（1–500，默认 200）截取；参数含 `kind` 与 `repeat`（循环参数） |
| `author_axis` | `parameter_create`（参数不存在时）→ `keyform_apply` seed → `rig_deform` | `parameter.id` 不存在时创建（`name` 缺省为 ID）；已存在时给出的 `min/max/default` 必须与现值一致。每个形状目标先在参数默认值处 seed，使当前形状成为中立形（该轴已在默认值有关键点且未给 `key` 时跳过）；再在 `value` 处执行 `rig_deform` 的 `operations/selection`。目标上直接绑定的其他轴取各自默认值，`key` 可指定组合角的取值。`value` 等于默认值时拒绝。`mirror: true` 时再把每个形状镜像到相反值（`2×默认值 − value`，须在范围内），一侧写完两侧都有。新参数轴的关键点由引擎按 min/默认/max 建立 |
| `author_physics` | `physics_put` → `physics_fit` | 字段同 `physics_put`，另加 `fit_target`（10–300，默认 100；`null` 跳过拟合）。只给 `id` 与 `fit_target` 时只重新拟合已有组；两者都不改时拒绝。输出参数需已有作者形状 |
| `author_compile` | 只读查询 | 返回意图将提交的成员，见下文 |

意图工具本身不试运行。`author_compile` 按请求的 `state` 编译同一意图并返回将提交的成员（`{"intent":"author_axis","request":{...}}`，`request` 带 `state`、不带 `request_id/project_id`），不改变工程；可检查或修改后交给 `workspace_preview_edits` 试运行其中的几何成员，或交给 `workspace_apply_edits` 提交，结果与直接调用意图相同。

## 公开工具速查

| 工具 | 请求结构 | 用途 |
| --- | --- | --- |
| `workspace_list_operations` | 可选 `domain`、`kind`、`query`、`offset`、`limit` | 分页发现工具、业务类型和执行元数据；`query` 的各个词须全部出现在操作 ID 或说明中（不区分大小写）；列表项只带说明的第一句，完整说明见 `workspace_get_operation` |
| `workspace_get_operation` | `id` | 读取单项 schema、字段说明与执行元数据 |
| `workspace_apply_edits` | `state`、`edits`（1–128 项），可选 `summary` | 后台有序编辑同一候选文档，全部成功后提交一个历史节点；返回任务句柄，成员支持情况见 `batchable` |
| `workspace_preview_edits` | `state`、`edits`（1–128 项），共用请求上下文 | 后台试运行几何作者编辑，返回候选 revision 与诊断；不发布文档、姿态、历史或资源 |
| `workspace_preview_regeneration` | `state`、`edits`（1–128 项，资源图层操作除外），共用请求上下文 | 后台试运行会再生成 Rig 的编辑（设置、分类、拆分、`rig_update_generation` 等），返回候选 revision、将写入的固化点及其合并问题、增删的对象；不发布任何东西；显式栈工程另返回 `modifiers`，包含候选各项的依赖状态、实际贡献和覆盖冲突，可在添加单项／整组前查看预计内容。使用同一 `state` 和请求提交时，候选修订及自动分配的实例身份保持一致 |
| `workspace_inspect` | `request` 内 `scope` / `target` | scope 为 `project/settings/preview/generation/objects/layers/parameters/physics/swings/paths/simulations/interiors/vertex_groups`；图层摘要包含有效网格配置、语义标签 `tags`，生成后放置或分类等待生成的图层带 `pending:true`，来自素材的带 `material_id`；`generation` 返回是否已生成、待生成图层、等待的分类与可刷新几何的图层；工程已加载时 `project` 带 `quality.overrides`：观察报告（版本 4），三项检查——未按记录生效的生成结果覆盖（冲突 / 孤立，均为 warning；颜色、透明度等通道的覆盖在 `evidence.channel` 给出通道），因只引用后续版本 2 拆分所取代的网格而按空操作重放的日志条目（`SUPERSEDED_ENTRY_SKIPPED`，info，`target` 为 `journal:<序号>`），以及设置要求却没能生成的透过刘海复制件（`SEE_THROUGH_DROPPED`，info，`target` 为原件 `mesh:<ID>`，`evidence.reason` 为 `original_missing` / `masks_missing` / `id_taken`，眼部图层在刘海上开窗时还有 `bangs_clipped`（刘海已有自己的蒙版）/ `target_unsupported`（运行时目标没有反向蒙版））；另带 `quality.regeneration`：观察报告（版本 2，两项检查），先列出日志最后一个固化点的再生成合并未能干净迁移的内容（`REGENERATION_CONFLICT`、`REGENERATION_TOPOLOGY_KEPT` 为 warning，`REGENERATION_DROPPED` 为 warning / validity，改挂、随生成器的接替改挂（`REGENERATION_FOLLOWED`）、保留退役对象、改父级、顶点迁移、用户拓扑跟随生成（`REGENERATION_TOPOLOGY_FOLLOWED`）与按本程序重新合并的固化点（`REGENERATION_REMERGED`）为 info），再列出较早版本合并、本程序会合并成不同结构且影响到 Rig 的再生成固化点（`REGENERATION_REPAIR_AVAILABLE`，warning，`target` 为 `journal:<序号>`，`evidence.detail` 列出结构不同的对象；执行 `rig_update_generation` 即可修复；每个模型第一次检查要重新合并，可能需要数秒），`can_proceed` 恒为 true；另带 `quality.skeleton`：观察报告（版本 1），列出骨骼绑定却不受其肢体骨骼带动的网格（`SKELETON_BINDING_INEFFECTIVE`）、挂在呼吸 Warp 下却绕过骨架躯干 Warp 的网格（`SKELETON_TORSO_BYPASSED`），均为 warning，以及绑定了 Rig 中没有的网格（`SKELETON_BINDING_MISSING`，info / validity）；`target` 为 `mesh:<ID>`，`evidence.bone` 为绑定它的骨骼，`can_proceed` 恒为 true |
| `layer_classify` | `request` 内 `state`、`layer_id` 及分类字段 | 后台更新既有源图层的类型、部件、侧别、参数关联和切换 ID；`part` 设图层在其部件内的角色（`highlight`、`pupil`、`lower`、`lid`、`shadow`、`blush`、`side`、`ahoge`、`ponytail`、`braid`、`animal`、`ribbon`、`pendant`、`rigid`、`sleeve`、`skirt`、`upperlip`、`lowerlip`、`upperline`、`lowerline`；`none` 为无角色，`auto` 交给分析推断），只有 Rig 模块读它；省略的字段保持捕获时的原值。已生成的图层不立即重新生成：结果带 `pending:true`，在下一次 `rig_generate` 时生效；需要立刻看到效果时在同一 `workspace_apply_edits` 批量末尾加 `rig_generate`。未生成的图层立即采用 |
| `interior_put` | `state`、`target`，可选 `enabled/settings/motion/parameters/guides`（最多 64 条引导线） | 后台生成/更新单网格内部造型；target为网格ID或mesh:ID。只给enabled时保留配方并开关效果，不重采样。参数省略时优先身体X/Y，显式空ID新建。写原生紧凑关键形和物理组；可进workspace_apply_edits，与UI共用作者链路 |
| `interior_delete` | `state`、`target`（Mesh ID 或 mesh:ID） | 删除内部造型和自有物理；保留被其他功能引用的参数，可撤销。`workspace_inspect scope=interiors` 读回设置、引导线、输入/输出 ID 与失效原因；不返回形变数组 |
| `shadow_world_set` | `state`，可选 `azimuth`、`elevation`、`style`、`color_mode`、`custom_color`、`intensity`、`composite_mode`、`preview_enabled` | 后台更新自动和手动阴影共用的静态主光。颜色为六位 RGB 十六进制，方位角与仰角使用度。Cubism 5.3 可用离屏合成，较早的目标使用联合蒙版 |
| `shadow_auto_generate` | `state`，可选 `include_covered` | 为相邻可见的刘海与脸、脸与颈部建立投影，并给脸部建立侧影。重跑刷新可用目标并保留已有阴影项的设置，固化项仍保留。`include_covered: true` 也在已绘制对应投影的区域生成 |
| `shadow_put` / `shadow_delete` / `shadow_apply` | `state`；修改、删除和固化需 `id`。新建使用 `kind: cast` 或 `kind: form`，分别给 `casters` 和 `receivers`，或 `targets` | 网格可用 ID 或 `mesh:ID`，`layer:ID` 选用该图层的网格。投影 `distance` 使用画布像素。固化单个可用的阴影项，保留已生成网格和关键形。用 `modifier_stack` 读回阴影配置、状态和稳定 ID |
| `layer_mesh_update` | `request` 内 `state`、`layer_id`、`changes` 或 `reset` | 后台逐图层覆盖或重置自适应网格参数；用 `workspace_inspect scope=layers` 读取当前值 |
| `source_sample_color` | `layer_id`、`x`、`y` | 读取源图层在画布整数坐标的 RGBA；不改变文档或历史 |
| `source_paint_brush / source_paint_pencil / source_paint_eraser / source_paint_bucket / source_paint_shape / source_paint_clear` | `request` | `brush/pencil/eraser/bucket/shape/clear`；画布单位坐标，按图层栅格密度落笔，一次手势一个历史节点 |
| `preview_set / preview_reset` | `request` 内 `state` | `set/reset`；修改当前预览参数值和锁定状态，不写关键形；`set` 可给 `expression`（表情 ID），在提交的姿态（先套用 `values`）上以全权重显示该表情，与动画面板的表情预览相同 |
| `snapshot_create / snapshot_update / snapshot_delete / snapshot_apply` | `state`，更新/删除/应用要求 `id`；创建/更新可给 `name`、`values` | 保存、改名/覆盖、删除及应用参数快照；应用保留锁、忽略已删除参数并按当前范围钳制；不写时间线关键帧 |
| `snapshot_get / snapshot_list` | 读取给 `id`；列表可给 `offset`、`limit` | 返回同一捕获的工程状态、快照 ID/编号；列表省略 values，详情返回 values |
| `history_annotation_put / history_annotation_delete / history_annotation_get` | `node_id`；写入还须 `title`、`note`、`hidden` | 管理历史节点的显示注释；辅助数据保存到工程，历史节点及 Rig revision 不变 |
| `timeline_bookmark_set / timeline_shy_set / timeline_freeze_set / timeline_marker_put / timeline_marker_delete` | `state`；书签给 `parameter`、`bookmarked`；其余给 `clip_id`（编辑器的动作 ID，生成动作为 `preset:<名称>`）及 `parameter`、`shy` / `frozen`（冻结须给 `value`）或标记的 `time`、`label`、`color`、`id` | 动画编辑器的时间轴辅助：参数书签、掩盖与冻结的轨道、时间轴标记。辅助数据随工程保存，不追加历史、不导出；冻结只让编辑器播放时保持该值，不阻止 `motion_*` 改键；不带 `id` 的标记取下一个 `marker_<n>` |
| `timeline_aids_get` | 可给 `clip_id` | 读取书签与各动作的掩盖、冻结值和标记 |
| `canvas_guides_get / canvas_guides_set` | `set` 需 `state`、`guides` | 读取或整体替换编辑画布的标尺辅助线：每条 `{axis: x / y, position, id?}`（画布像素，`x` 为竖线），无 `id` 时取下一个 `guide_<n>`，最多 256 条，空数组清除；与画布标尺共用辅助 CAS，随工程保存，不进历史、不导出 |
| `module_catalog` | 无 | 只读，不需要打开工程：列出 Rig 的部位（眼、眉、嘴与下半脸、头与脸、头发、身体、服饰与挂件、表情、动作）、每个部位的基础算法（互斥的做法，第一个为引入模块之前的 `legacy`）与模块（可叠加的能力，各自开关；`tier` 为 core / major / minor 重要程度，`requires` 为依赖），以及可调数值（单位、范围、默认值）。打开工程时另给出 `modern`（引入模块之前保存的工程为 false，照旧生成，`settings_update` 的 `changes.rig: {}` 升级）、各部位当前的基础算法，以及每个模块是否适用于素材、是否开启和成本（新增参数、关键形、混合形状、物理组；开启时实测，关闭时为估计 `estimated:true`）。见 [Rig 预设架构](../spec/RIG_PRESETS.md) |
| `modifier_convert` | `state` | 后台尝试将旧工程转换成显式修改器栈。通过模型和导出结果比对后才提交一个历史节点；若有差异则返回 `modifier_conversion_mismatch` 并保留原工程。错误包含差异字段、对象增删改数量及部分 ID |
| `modifier_catalog` | 无 | 注册类型、版本、依赖、提供的能力及互斥族；`groups` 列出旧／新算法各三档丰富程度。`face/fitted` 与 `face/legacy` 互斥；旧 `face.depth-turn` 只保留重放兼容。基础强度范围 0–4，其他值以目录 schema 为准 |
| `modifier_plan` | `type` 或 `group`，固定的 `targets`；原生摆动／物理／模拟／动作可给 `config`，动作和物理也可单独给 `preset` | 只读规划源图绑定或原生生成器。摆动可定位 Warp；其余规划目标为网格。省略原生配置时使用已有参数与原算法构造默认值；无可用参数时拒绝。返回完整新增 `entries`（已分配稳定 ID）及前置项 `plan`，区分新增、复用与已固化。六种组 ID 见 `modifier_catalog.groups`；`fitted` 是 `modern-standard` 的兼容别名。可将返回的 `group` 与 `entries` 传入 `workspace_preview_regeneration`，再以同一 `state` 提交 `modifier_add_group`；计划本身不改变文档 |
| `modifier_stack` | 无 | 读取捕获版本的栈、固定目标、配置、来源组、实际贡献与状态，并返回可用于下一次修改的 `state`。`owned_keyforms` 列出生成关键形的对象与参数引用，可选 `key` 指明已有轴上新增单元的完整参数坐标；`override_issues` 报告覆盖冲突或无法匹配的覆盖。模拟烘焙只返回摘要，不返回顶点数组 |
| `modifier_add` / `modifier_add_group` | `state`；单项的 `type`、`targets`、`config`，或组的 `group`、`entries` | 只对已有显式栈生效。可用 `id` 预先固定实例身份，供后续批量成员引用；省略时从文档分配。省略 `version` 选择该类型的默认版本，保存后锁定版本。仅供显式选择的版本可通过 `version` 指定，也可将 `plugin_list` 返回的包入口类型交给 `modifier_plan`；可用 `index` 显式指定插入位置（从 0 开始，省略为追加），不自动重排已有项。配置按类型严格校验；组只记录共同来源，各项仍独立。一次调用或整个批量只提交一个历史节点 |
| `modifier_update` / `modifier_enable` | `state`、`id`；`type` 与完整 `config`，或 `enabled` | 调整实例配置或启停，不改变实例身份、算法版本和捕获目标。禁用保留其覆盖记录 |
| `modifier_move` / `modifier_remove` | `state`、`id`；移动另带从 0 开始的 `index` | 移动改变实际求值顺序，违反依赖时拒绝；移除保留休眠覆盖并退休该身份，新实例不继承它 |
| `modifier_apply` | `state`、`id` | 固化截至该项的完整前缀，移除前缀实例并保留后续项。物理成为普通物理配置，动作成为保留文件名的普通片段；重建结果必须与应用前相等才提交。以上修改均返回进程任务，可由 `job_wait` / `job_get` 读取终态 |
| `settings_update` | `request` 内 `state`、`changes` | 后台修改自动 Rig、网格、贴图、高清化、物理预设、动作和导出配置；`rigTuning` 按字段合并 Rig 数值（头部转向、眼睛、眉毛、嘴巴、鼻子与耳朵、头发，以及身体的转身、上下、前后倾、大小变、身体 Z 与呼吸、立体与透视；单位与模型预设各部位卡片的「数值」一致，超出范围或未知的字段会被拒绝）；`rig` 修改 Rig 配方：`bases: {部位: {base, values}}` 选基础算法，`modules: {模块: {on, values}}` 开关模块并调数值，同一基础算法或模块的 `values` 与原有数值合并，条目为 `null` 回到默认（模块回到开启），`rig: {}` 升级引入模块之前的工程，`rig: null` 退回原有生成方式；沿用原有开关的模块（`eye.see-through`、`eye.jelly`、`brow.see-through`、`mouth.outline`）的 `on` 写到对应设置；`moves: {特征: {手柄: [dx, dy] 或 null}}` 移动拟合五官的手柄（特征 `eye.L` / `eye.R` / `brow.L` / `brow.R` / `mouth`，手柄依次为眼的 `inner` / `outer` / `upper` / `lower`、眉的 `inner` / `outer` / `arch`、嘴的 `left` / `right` / `upper` / `lower`，单位为画布像素，相对原画拟合的位置；`null` 使手柄或整个特征回到拟合位置）；未知部位 / 基础算法 / 模块 / 数值 / 特征 / 手柄与超出范围的值被拒绝（部位与模块见 `module_catalog`）；`meshOnly` 变化而未显式给出 `generateDeformers` 时联动为 `!meshOnly`（导入 CMO3 除外），生成动作子项变化而未显式给出 `exportMotions` 时联动为子项是否全开，显式字段优先；关闭来源时把其驱动的作者姿态逐工作区释放到参数默认值（跳过锁定参数），与设置同次提交；文档保存原始设置；先用 `workspace_inspect scope=settings` 读取 |
| `project_import_psd` | `path`，可选 `discard_unsaved`、`modifiers`、`preset` | 从绝对 PSD 路径后台创建工程。初始修改器可选 `recommended`（默认）、`empty`、`minimal`、`default`、`full` 或 `custom`。`custom` 必须提供 `preset`：可含 `headStrength`、`bodyStrength`（0–4），`featureDisplacement`、`mouthOutline`、`motionBasic`、`motionSkeleton`、`clothing`、`eyeJelly` 布尔值，以及 `frontHair`、`backHair`（`CLASSIC`、`SIMULATION`、`OFF`）。其他模式不能提供 `preset`。快捷组合经完整等价检查后一次性安装。已加载时可切换，默认拒绝未保存修改 |
| `project_create_artwork` | `width`、`height`、`layers`，可选 `discard_unsaved` | 从本地 PNG/WebP/TIFF/BMP 按位置创建新工程，图层自底向顶；后台任务，切换须保存或显式放弃 |
| `project_create` | `width`、`height`，可选 `discard_unsaved` | 后台新建未生成的空工程，用于先导入素材、摆放再生成，见[素材与 Layout](#素材与-layout) |
| `project_import_layout` | `path`，可选 `discard_unsaved` | 从 [Layout 清单](../spec/LAYOUT_MANIFEST.md)（绝对路径的 `.json`，或根目录放着清单的 `.zip`）后台新建未生成的 Layout 工程 |
| `project_import_cmo3` | `path`、`mode`（`new/replace`），可选 `discard_unsaved` | 后台导入绝对路径的 CMO3；新建默认拒绝未保存切换；替换按对象 ID 更新、保留未出现对象，并作为一次历史编辑提交 |
| `project_open` | `path`，可选 `discard_unsaved` | 后台打开绝对路径的工程归档；未保存默认拒绝，先保存或显式放弃；可从空工作区调用 |
| `project_save` / `project_save_as` | 保存无需额外字段；另存为要求 `path` | 后台保存工程；首次保存用另存为指定绝对路径，后续保存使用当前路径；无变更不追加历史节点 |
| `project_export_model` | `request_id`、`state`、`output_directory` | 后台导出模型文件族；返回任务句柄，目录须为绝对路径 |
| `project_export_target` | `request_id`、`state`、`target`、`output_directory`，可选 `settings` | 后台按一个导出目标导出已提交的模型，同“文件 → 导出为”（实验性目标除外）；`settings` 为该目标自己的设置键（`psd2live targets` 列出），结果含文件与损失 |
| `project_export_psd` | `request_id`、`state`、`path` | 后台导出 PSD；支持 1/2/4 倍及生成层选项 |
| `job_get` / `job_wait` | `id`；等待可给 `timeout_ms`（0–30000） | 查询进度、终态及结果；取消等待不会取消任务 |
| `job_list` | 可选 `project_id`、`offset`、`limit` | 分页查询应用内任务 |
| `job_cancel` | `request_id`、`id` | 请求取消；已完成提交保留 completed 状态 |
| `rig_deform` | `request` 内 `state`、`changes` | 在明确参数键上编辑 Mesh / Warp 连续形状；`selection.indices` 按索引选点（`mesh_get_topology` 列出），配 `soft_radius`（与 `radius` 同一归一化框）与 `falloff`（`smooth` 默认，另有 `sphere/root/inverse_square/sharp/linear/constant/random`）时周围的点按距离跟随，即编辑器的软选择；临时变形格子推动选中点的效果用 `landmarks` 表达 |
| `keyform_apply` | `request` 内 `state`、`changes` | `op: seed/copy/set/delete/mirror/reset/interpolate/paste/multi_key`，编辑关键形集合、标量 / 颜色通道与旋转形状；旋转 `set` 只给部分字段（例如只给 `angle`）时，其余字段取该旋转在此关键点处的现值 |
| `rig_create_warp` | `name`、`targets`；可选 `id`、`rows/columns`、`fit_local` | 后台创建共用父 Warp 的 Mesh 的独立 Warp，也支持原子批量；终态返回 `target` |
| `object_edit_appearance` | `request` 内 `state`、`edits` | 名称、显隐、结构等有序编辑；网格 `bind` 的 `space=local` 保留局部坐标与关键形（继承的运动与位置随新父级改变），`space=canvas` 把静止网格、关键形与混合形经新父级换算，使网格在默认姿态下留在画布原位（层级树拖放与检查器改父级即用此项）；变形器 `move` 只接受 `space=local` |
| `rig_edit_structure` | `request` 内 `state`、`edits` | 静态对象属性（`blend_mode` 取 `workspace_inspect` 读回的同一组混合模式名，如 `Normal`、`Multiply`、`Screen`）、变形器删除与 Part 归属、参数文件夹和 XY 关联 |
| `object_paste / mesh_duplicate / object_rename / object_convert_id` | `request` 内 `state` 及各自字段 | 复制粘贴物体、把网格拓扑复制到其他网格、批量改名与 ID 转变；均可批量，见[物体复制、查找替换与 ID 转变](#物体复制查找替换与-id-转变) |
| `canvas_warp / canvas_rotation / canvas_glue / canvas_topology` | `request` | `warp/rotation/glue/topology`。`glue` 必须同时给出两个不同的画元 `mesh_a` 与 `mesh_b`。`rotation` 的 `origin` 为画布像素（y 向下），提交时换算到其父变形器的局部空间；`preservePose` 缺省为 true，网格在静止姿态下保持原位。`topology` 见下文[网格拓扑](#网格拓扑) |
| `view_render_model / view_render_layer / view_render_context / view_render_poses / view_render_pad / view_check_coverage / view_compare_history / view_sample_motion` | `request` | `model/layer/context/poses/pad/coverage/compare/motion`；动作采样返回只读任务句柄，终态包含采样拼图与参数范围 |
| `parameter_create / parameter_update / parameter_delete` | `request` | `create/update/delete`；删除时按最后一次默认值选择最近的已写关键点切片并折叠轴。收窄范围时，动作中该参数的关键点与手柄被夹入新范围；删除参数时同时移除动作中该参数的曲线 |
| `layer_import_images` | `request` | 从 PNG、无损 WebP、TIFF 或 BMP 文件一次导入多层源图，后台完成后返回图层与网格句柄 |
| `layer_get_texture / atlas_get / atlas_render_page` | `layer_id`；`atlas_get` 可选 `page`；渲染要求 `page`，可选 `max_size` | 从同一捕获读取图层画布矩形、栅格像素、原生密度、纹理覆盖与图块，或纹理集预算、fit、提示、页面占用与全部图块；渲染页面为只读后台任务，终态返回 PNG |
| `layer_set_canvas_rect / layer_replace_image / layer_set_pixel_density / atlas_set_tile / atlas_set_budget / atlas_pack` | `request` 内 `state` 及各自字段 | 后台修改图层画布矩形、替换任意分辨率图像、设置纹理密度与锁定、移动图块、修改纹理集预算与自动排布，或一次性排布；均可加入原子批量，见[纹理与纹理集](#纹理与纹理集) |
| `source_get_components / source_split_components / source_split_polygon / source_split_depth / rig_update_generation / asset_prepare_reference / asset_import_png / asset_register / asset_preview_composite / layer_add_from_asset / layer_set_placement / layer_finalize_placement / asset_inspect / asset_reprocess / layer_delete / layer_restore` | `request` | 源图拆分、拆分记录升级与素材的参考、导入、配准、预览、添加、定位、确认、检查、重处理、软删除和恢复 |
| `swing_put / swing_delete` | `request` | `put/delete`，在 Warp 或 Mesh（自动包一层 Warp）上生成左右 / 上下摇摆及摆锤；`motions` 组合左右与上下，`parallel` 让多束头发平行摆动，`tilt` / `offset_along` / `offset_across` 旋转和平移摇摆矩形；`delete` 可 `bake` 为普通关键，见[摇摆生成](../guide/SWING.md) |
| `physics_put / physics_delete / physics_simulate / physics_fit / physics_config / physics_import` | `request` | `put/delete/simulate/fit/config/import`：按 ID 新建或局部修改任意物理组（含生成的预设、骨骼、摆动组）、删除自定义组或恢复生成值、后台只读阶跃采样，通过任务结果返回峰值与稳定时间、按标准晃动或 `observed_peaks` 实测峰值调整输出倍率、设置计算顺序与计算 FPS、导入 physics3.json，见[物理](../guide/PHYSICS.md) |
| `simulation_put / simulation_delete / simulation_simulate / simulation_compare / simulation_bake / simulation_clear_bake` | `request` 内 `state`、`id` | `put/delete/bake/clear_bake` 返回进程任务句柄（终态含原编辑结果与烘焙诊断）；`simulate`、`compare` 同样返回只读任务句柄，不改变工程，`compare` 用 `motions` 中的动作对比烘焙结果与参考模拟并返回视觉检查。网格上的 2D 布料 / 头发模拟，只在编辑器内运行；`bake` 把它烘焙成 -30…30 的 `ParamSim<id>_<k>` 参数（`keys` 个关键点，`blend_shapes` 选择写法，默认自动）与拟合摆锤 `PhysicsSim_<id>`，点头、身体上下和前后倾另外烘焙成由平移输入的摆锤 `PhysicsSim_<id>_y` 驱动的 `ParamSim<id>_Y`，不带动物体的输入不参与，并返回每个输入的读取结果、检验动作上的视觉检查（摆幅、滞后、回落、抖动等）以及 R²、误差、参数用量、顶到极值的帧占比和急动度比；`force_inputs` 强制保留输入，`training_clips` 让模型自己的动作参与训练；`exaggeration` 放大模态摆动且无需重新烘焙；`auto_bake` 开启（默认）时 `put` 在同一步内重新烘焙；新建未给 `inputs` 时写入默认输入，空数组即没有输入；`output_names` 重命名烘焙出的参数和摆锤；`input_ranges` 按输入设置训练范围，`vertical` 开关上下参数（`null` 为自动），`outputs` 按生成的模态参数 ID 改写出的 ID、范围（±1…±100）和增益（0…3），不需要重新烘焙；`obstacles`（整组替换）是粒子被挡在外面的障碍物：随另一网格变形的圆（顶点 `a`）或胶囊（`a` 到 `b`），`radius` 到 `radius_b` 渐变，`friction` 0…1，参与模拟与烘焙并导出到 p2lrt / 网页目标；物理面板对模拟摆锤的覆盖在重新烘焙后三方合并，见[模拟与烘焙](../guide/SIMULATION.md) |
| `model_apply_preset` | `request` 内 `preset`、`state`、`layers`、`sway` | `front_hair/back_hair/clothing/auto_weights/classic_front_hair/classic_back_hair/remove_clothing`：后台生成权重组与预设物理体并烘焙，返回任务句柄，成功后只增加一个历史节点；头发预设移除该类头发的旧摆动参数、变形器与摆锤，`classic_*` 恢复（`sway:false` 则关闭传统摆动），`remove_clothing` 删除全部服装预设物理体；`clothing` 只模拟上衣、下装、领饰、袖子和腿部穿戴中宽松的部分，返回每张网格的部位（下装另含裙子 / 裤子判定与腰线、裆部、下摆）、宽松比例、悬垂起点与是否模拟，见[模拟与烘焙](../guide/SIMULATION.md#模型预设) |
| `vertex_group_update` | `request` 内 `state`、`target`、`name` | 按规则 `fill/outline/gradient/glue/region` 生成或 `delete` 仅本软件使用的顶点权重组（固定点、刚度等），不导出 |
| `skeleton_get / skeleton_propose / skeleton_auto / skeleton_put / skeleton_enable / skeleton_bone / skeleton_move / skeleton_bind / skeleton_remove / skeleton_delete / skeleton_pose` | `request` | `get/propose/auto/put/enable/bone/move/bind/remove/delete/pose`：读取或推断骨架、提交完整骨架、编辑骨骼与绑定，`delete` 删除整副骨架（之后可再 `auto`/`put`）；`pose` 求 FK/IK 参数值，不写历史 |
| `motion_list / motion_get / motion_sample / motion_put / motion_delete / motion_seed_builtin / motion_set_key / motion_delete_key / motion_remove_curve` | `request` | `list/get/sample/put/delete/seed_builtin/set_key/delete_key/remove_curve`：读取插值姿态并持久化编辑动作片段、参数轨道和时间线关键帧 |
| `path_get / path_list / path_preview / path_put / path_delete / path_deform` | `request` | `get/list/preview/put/delete/deform` |
| `history_checkpoint / history_list / history_checkout` | `request` | 创建检查点、读取历史或切换节点 |

部件配置（`eye`、`brow`、`mouth`、`face`、`body`、`hair`）保持严格校验。子功能配置存入 `subConfigs`，键为原子功能类型，如 `mouth.outline`；值接受对应算法声明的数值、物理、依赖、颜色字段，以及固定的 `targets`。折叠记录还保存子实例 `id`、`version` 和 `outputAliases`，更新时应保留未编辑字段。子版本只支持公开 facade 版本 `1`，求值映射到对应实现版本；未知版本拒绝执行。描边开关为 `outline`。眉眼耦合规范键为 `lidCoupling`；历史 `lid` 仅在规范键不存在时读取，显式规范键 `false` 优先。界面修改该开关后只写规范键，读取和历史切换不改写旧配置。

新预设仅折叠顺序、身份、目标和依赖可保留的当前包候选。重复子功能、禁用成员、中间存在其他步骤、外部子实例引用、显式版本选择或包覆盖会使相关组保持展开；已保存的精确包锁定不自动转换。

动作修改器的 `config` 支持可选 `parameter_roles`，将运行时角色名映射到参数 ID 数组。眨眼添加计划填写 `EyeBlink`。求值会检查参数引用，并拒绝同一角色的不兼容定义。查询在关系贡献中报告变化；应用前缀后角色作为普通模型元数据保存。

固化后的动作查询可返回 `captured_ranges: {参数ID: {min, max, repeat}}`，用于保留固化时的曲线控制点。它随参数重命名、删除和范围编辑更新，并进入保存恢复。


物理规划可用 `preset: "PhysicsHairFront"`、`"PhysicsHairBack"` 或 `"PhysicsEyeJelly"` 捕获旧规则。动作规划可用 `natural:Idle`、`natural:Blink`、`natural:Nod`、`natural:Shake` 和 `natural:Talk` 捕获自然动作。物理预设和显式选择的自然动作会把缺失的基础绑定列入计划。两者都返回可编辑配置。 当参数由当前已求值的修改器创建时，消费者可固定该提供者。查询的 `parameter_providers` 返回参数 ID 到提供者实例 ID 的映射。

表中列出业务字段；所有修改还须携带 `request_id`，工作区修改须携带 `project_id` 和 `state`（精简工具集可省略前两者，见[工具集](#工具集)）。只读后台采样 `physics_simulate/simulation_simulate/simulation_compare/view_sample_motion` 同样要求这三个字段，用于去重并固定采样版本。各项操作字段不同，调用前读取当前服务提供的 JSON Schema。所有公开工具统一使用 `{"request": {...}}` 包装。发布与校验保留同一份 `oneOf`、`const`、字段约束及说明，外层和业务对象都拒绝未知字段。结果统一为 `{"ok":true,"operation":"...","data":{...}}`；错误包含 `ok:false` 和 `error.code/message`，字段校验错误还带 `field`。PNG 以 MCP 图片内容返回。

全部 195 项公开操作（其中 70 项后台、91 项可批量）都必须声明完整 `outputSchema`，完整工具集发布它，能力详情中的 `output_schema` 与其一致；成功 data 和失败 error 严格互斥。注册表在执行及去重边界校验业务结果，MCP 校验完整返回包装，遗漏结果契约不能注册。后台操作必须另有终态 `job_result_schema`，非后台操作不允许该字段。能力详情通过本地 `$defs/$ref` 描述嵌套 schema，查询自己的 schema 也可校验；实际 HTTP 保留所有根约束。`output_contract` 表示服务实现的结果与声明不符，不能作为修改已回滚的证据。

图片追加使用 `layer_import_images`：必需 `state` 和 1–128 个绝对路径组成的 `paths`，可选 `parent_deformer_id` 指向已有父变形器；省略时绑定模型根。可选 `anchor_layer_id` 让整批画在该图层（或网格）正前方，`in_front=false` 为正后方，批内第一张在最前，绘制顺序写为显式覆盖；可选 `at` `[x, y]` 把每张图居中到该画布坐标（贴住画布边界）；`as_reference=true` 作为图层栈中的参考图层导入（无网格、不导出），与拖到图层列表并选“设为参考”相同，仍是一个历史节点。透明边缘裁剪后居中；栅格保持原分辨率，超过画布时只把画布矩形等比缩小到画布内（图层密度大于 1 像素/画布单位），网格按画布分辨率生成。单文件最多 64 MiB、16 百万像素，整批最多 32 百万像素。一次成功只追加一个历史节点，任意文件失败则整批不发布；它读取文件，不能作为原子文档批量成员。新增源图及网格句柄从任务终态 `affectedLayerIds/affectedObjectIds` 获取。原图像素写入工程，后续重开不依赖输入文件。每张图片在作者态 Rig 中得到自己的网格（`canvas_mesh_create`，挂在所给父级下），生成器从不重新生成它；撤销即取消导入。

图层整体变换使用 `layer_transform`（任何图层：导入的或 PSD 的，根部或任意变形器下，有无绑定均可）：必需 `state/layer_id`，再给 `matrix [a,b,c,d,e,f]`（`x' = a·x + c·y + e`，`y' = b·x + d·y + f`，画布单位、y 向下），或 `translate [x,y]`、`scale`（数或 `[sx,sy]`）、`rotate`（度，屏幕上顺时针）与 `pivot [x,y]`；与图层已有变换复合。像素、纹理图块与纹理坐标都不变，不触发再生成：图层的每个网格在静止姿态下按该变换移动（关键形保持偏移），图层记下自己的像素显示在哪里，绘画随之对齐（旋转过的图层也一样）。一次可撤销的历史提交，可加入原子文档批量。

网格重建使用 `layer_mesh_rebuild`（必需 `state/layer_id`）：按图层当前像素和网格设置重新生成它的网格，关键形、路径、权重与 Glue 迁移到新拓扑，整体移动过的图层保持位置。网格只在这些时候重新生成：导入、本命令、绘画与换图的 `rebuild_mesh` 选项、网格设置变更、再生成；没有网格的图层首次绘画出可见像素时为它建网格。绘画到网格外的像素不显示，界面的网格面板会给出比例并提供“按当前像素重建”。

`layer_mesh_fill_stroke` 根据 `target`（网格 ID 或 `mesh:<ID>`）或 `layer_id` 找到源图层，沿纹理轮廓填充、描边或同时执行两项，保留网格拓扑。它返回进程任务，`job_wait` 的 `data.result` 包含实际更新的 `layer_id`。可分别指定 `fill_enabled`、`stroke_enabled`、`fill_color`、`stroke_color`（`#RRGGBB` 或 `#RRGGBBAA`）和 `fill_opacity`、`stroke_opacity`（0–1）。`stroke_width` 为 0.5–64 个画布单位，`stroke_placement` 可选 `inside` 或 `center`，`smoothness` 为 0–1。批量编辑也支持此操作。

按纹理结构重布点使用 `layer_mesh_structure`（必需 `state/target`，target 为网格 ID 或 `mesh:<ID>`；可选 `settings`：`sensitivity` 0–1、`min_length` 源像素、`near_density` 为线上点距相对保留边缘行点距的倍数（默认 1）、`fill` 是否在线间加点（默认否：只有边缘行与线上有顶点）、`far_density` 为填充时相对原内侧边长的边长、`bands` 是否在画出的褶皱线两侧加行与横档（默认否）、`kinds` 为 `FOLD`/`SHADE`/`PATTERN` 子集、`max_lines` ≤64、`max_vertices` ≤16000）：外轮廓行与边缘带不动，内侧沿纹理中的褶皱、明暗分界与图案线条重建；关键形、路径、权重与 Glue 照常迁移，写一条 `canvas_mesh_rebuild`。目标有内部造型时替换其检测出的 TOPOLOGY 引导线（手绘及已标为 FOLD 的保留），并在同一历史节点中重新烘焙（`interior_rebaked`）。无法成网或超过 `max_vertices` 时报错且不做任何修改。`layer_mesh_structure_preview`（只读，参数同上，无 `state`）返回识别线（类型、是否被采用 `followed`、是否加带 `banded`，源像素与画布坐标）及新网格的画布点与三角形。细节见按纹理结构重布点。

模拟修改器的配置可省略 `bake`；候选准备会在后台对该实例之前的实际栈进行烘焙，并把结果与输入身份一起提交。`auto_bake: false` 时必须提供有效结果，过期输入拒绝整次修改。预览同样不发布烘焙；取消和 CAS 失败不保留候选前缀。

`object_edit_appearance` 对生成对象执行的改名、显隐、静态外观及层级编辑归属创建对象的修改器。`parameter_update` 对生成参数名称、范围和默认值的修改归属提供该参数的实例。查询栈可查看无法重放的覆盖。

`rig.scaffold` 可选 `featureDisplacement: true`，用于保留旧面部特征位移的变形层级。默认关闭。可选的 `corrections` 使用旧配方的 `moves` 和 `eyeParts` 格式，保存拟合手柄及眼部结构修正。

`mouth.outline` 为适用的嘴部网格生成上下唇与独立贴图。`values.thickness` 范围为 0.5–8 像素，默认 1.5。可选 `color` 接受 0–16777215 的 RGB 整数，省略时从原素材取色。应用时网格和贴图一起固化。

`expression.toggles` 为目标中的开关和差分图层生成参数与透明度关键形。差分使用旧算法的半档重叠，参数定义兼容时复用。开关和差分参数会成为生成链条的物理输入。

眼部透视（`eye.see-through`）和眉部透视（`brow.see-through`）使用目标网格及原刘海算法。`values.opacity` 为 0–100，默认 50。查询会报告副本网格及蒙版关系；眼部开窗与已有蒙版冲突时拒绝添加。

眨眼余震（`eye.aftershock`）和眉毛回弹（`brow.spring`）附带原算法物理组；配置可给 `physics: {"原生组 ID": 完整物理配置}`，只允许模块目录声明的组。兼容的标准输出物理组复用并报告 `reused`；不兼容输出拒绝整次事务。物理组随前缀应用成为普通配置，保持修改后的值。

物理配置键为：`eye.aftershock` 的 `PhysicsEyeLBounce`／`PhysicsEyeRBounce`，以及 `brow.spring` 的 `PhysicsBrowLSpring`／`PhysicsBrowRSpring`。这些是配置槽名称，实际输出对象 ID 由持久实例确定。

伸舌（`mouth.tongue`）依赖口型捕捉（`mouth.capture`），嘴部回弹（`mouth.spring`）依赖下颌（`mouth.jaw`）；其 `dependencies` 固定相应实例。口腔纵深（`mouth.interior-depth`）固定 `face/legacy` 提供者。脸红／阴沉（`expression.cheek`／`expression.gloom`）包含颜色通道；查询提供实际颜色轴贡献。嘴部回弹的物理配置槽是 `PhysicsMouthSpring`。

皮肤裁切（`face.skin-clip`）添加脸部叠层与刘海阴影的蒙版关系；颈部联动（`face.neck`）添加头部倾斜绑定和颈部阴影蒙版，并通过 `dependencies` 固定 `face/legacy` 提供者。两项都复用已有素材，不生成新像素。 蒙版贡献的可选 `mask` 对象包含 `target`、`before`／`after` 来源 ID 列表、`before_inverted`／`after_inverted`；这些是该项执行时的实际变更，不从最终结果反推。

`hair/chains`、`body.bust`、`body.arms`、`outfit.skirt`、`outfit.ribbons` 和 `outfit.creature` 的添加计划包含 `body/legacy` 和 `face/legacy` 运动提供者。链条参数、承载变形器和物理组的 ID 由捕获素材及实例身份确定，临时链编号变化不会改写 ID。物理贡献的 `physics_slot` 是修改器 `config.physics` 中对应的配置键；请查询实际贡献以获取可用键。

显式栈的物理查询、模拟与播放读取实际求值组，来源为 `modifier`，旧全局生成字段不再决定是否生效。未固化的生成组通过所属修改器配置，`physics_put`、`physics_delete`、`physics_fit` 和旧重排接口会拒绝控制这些组并提示使用修改器操作；固化为普通配置后继续使用普通物理接口。旧设置字段保留作兼容值，实际状态以栈和物理查询为准。

### 网格拓扑

`canvas_topology`（`request.mode` 为 `topology`）与编辑器的拓扑操作是同一条 `canvas_topology` 作者日志，必需 `state/id/action`（`id` 为网格 ID；`vertices` 为当前网格的顶点索引，缺省为空）。`anchors` 每项是已有顶点 `{vertex}` 或自由点 `{x, y}` 之一，`add_points` 只接受自由点。拒绝时错误码为 `topology_refused`。索引来自当前网格，须使用最新 `state`：用 `mesh_get_topology` 读取顶点索引与静止坐标（`add_points` 锚点所用的网格自身空间）、三角形与轮廓边。提交成功时结果的 `new_vertices` 列出该操作在新网格中新建或留下选中的顶点索引（`add_points` 为新建的点，`knife` 为切线上的点，`merge` 为合并后的点）；批量成员不返回此字段。`action`：

| `action` | 输入 | 结果 |
| --- | --- | --- |
| `merge` / `duplicate` / `delete` | `vertices` | 合并为一点、复制顶点及其完整覆盖的面、删除并补洞（至少保留三个顶点） |
| `connect` | `vertices` 恰为两个 | 两点间直线切过的边被拆分，连成新边；已相连或无法沿直线切出新边时失败 |
| `subdivide` / `split` | `vertices` 或 `edges` | 细分选中顶点所涉及的边或所给边 |
| `knife` | `anchors` | 沿折线加边（编辑器布点工具的「线」）：每个锚点落到网格上，相邻锚点之间连成边；锚点为 `{vertex}` 或网格自身静止空间的 `{x, y}` |
| `add_points` | `anchors`（`{x, y}`，网格自身静止空间，与 `knife` 相同） | 每点加一个顶点：三角形内 1→3，边上拆边，网格外从最近可见轮廓边扩一个三角形；落在已有顶点上的点忽略；新顶点的 UV、关键形、混合形与权重由周围顶点按同一权重得出，随后在不改变贴图的前提下翻边 |
| `delete_edges` | `edges`（`[[a, b], …]`，必须给出；`vertices` 不决定删哪些边） | 内部边在其四边形内换到另一条对角线（四边形在静止形、任一关键形或混合形中不凸则失败），轮廓边删掉所在三角形，不再使用的顶点一并删除；造成顶点点接或删光三角形时整批失败 |
| `retriangulate` | `vertices`（空数组为全网格） | 在这些顶点周围向 Delaunay 翻边（在默认姿态的画布空间判定），只翻贴图映射不变、且在静止形与各关键形、混合形中都凸的四边形；顶点与关键形不变；已无可翻时为无变化（`applied:false`，不追加历史） |

操作不适用时返回错误，不写入任何内容。关键形、混合形、顶点组与 Glue 随拓扑迁移（被删顶点的 Glue 对删除），路径重新绑定；目标网格有内部造型且改动前一致时，同一节点内按新网格重新烘焙（烘焙失败不拒绝编辑，造型报告网格已变化）。结果须通过[几何检查](#几何检查与试运行)。算法与 Cubism 网格编辑的对照见网格拓扑。

### 物体复制、查找替换与 ID 转变

`object_paste`（`sources` 为 `mesh:/warp:/rotation:/part:/parameter:` 句柄；可选 `parent`、`part`、`parameter_group`、`ids`）复制网格、变形器（连同子树与其中网格）、Part（连同其子项）和参数，新 ID 在记录时确定（缺省为 `<ID>_copy`，冲突时加序号，`ids` 可逐项指定），重放结果与 ID 固定一致；副本之间的父级、遮罩、Glue、路径与顶点组改指副本，指向未复制对象的引用保留。给出 `parent` 时网格按画布坐标改挂、变形器按局部坐标改挂。粘贴在作者态 Rig 上规划：摆动、模拟与内部造型生成的对象不在其中，指名它们会被拒绝，复制子树时也不带上它们。副本不算其图层的网格：按图层查找网格（拾取、拆分与删除时保持网格 ID）只认原网格，删除图层时副本随之删除；副本按自身网格 ID 设绘制顺序，图层整体变换不移动副本。单独调用时结果的 `ids` 给出原句柄到新 ID 的映射，与写入的记录一致（请求按捕获版本固定全部新 ID 后提交），`paths` 给出随网格复制的变形路径（`path:<原 ID>` 到新 ID）；批量成员从 `changed` 读取新句柄。

`mesh_duplicate`（`source`、`targets`）把源网格的拓扑按画布位置套到每个目标网格上，UV 取目标自己的纹理；每个目标写一条 `canvas_mesh_rebuild`，关键形、路径、权重与 Glue 照常迁移。

`object_find`（只读）按名称或 ID（`field`）在 `kinds` 中查找，支持 `find`/`replace`、`regex`、`match_case`、`prefix`、`suffix`、`swap_sides`（独立的 L/R、Left/Right、左/右 互换）与 `standard_ids`（Cubism 2 式 ID 改为 Cubism 3 标准 ID），返回每项改前改后；`object_rename` 以同样参数一次提交；二者只列作者态 Rig 的对象，生成器在日志之后加入的对象保留生成器给的名称与 ID。按 ID 改名与 `object_convert_id`（`renames`：`target` 与新 `id`）都写一条 `convert_id` 日志项：引用它的关键形、混合形、遮罩、Glue、路径、顶点组、动作曲线、表情、姿势、命中区域、用户物理与摆动目标同时改名（尚未收入文档的标准表情也按新 ID 找到标准参数；透过刘海的复制件随原件改 ID，其本身不能转变、粘贴或复制网格，按 `generated_copy` 拒绝），之后的生成覆盖与延后面板编辑按新 ID 重放，内置物理、动作预设与表情按新 ID 找回标准参数；参数快照、各工作区的作者姿态与时间轴书签、隐藏、冻结随同一次提交改用新 ID，撤销或检出到转变之前时换回原 ID。ID 必须为字母开头的 1–64 位 ASCII 字母、数字或下划线，同类重名、已被占用和生成器所有的对象（模拟、内部造型、摆动参数）被拒绝且不做任何修改；骨骼绑定或加权的网格、骨骼参数与骨骼变形器同样被拒绝（骨骼在日志之前按原 ID 烘焙），反过来骨骼也不能新绑定已转变 ID 的网格或日志新建的网格（粘贴副本、画布新建网格），自动骨骼跳过它们；目标 ID 上残留已删参数的动作曲线或表情条目时拒绝转变并指出所在动作或表情。拆分、删除图层与重新生成时，基础阶段按转变前的 ID 保持网格，再由日志项改名；再生成三方合并也把生成结果换算到转变后的 ID。导出前对实际导出的模型检查 ID：同类（Warp、旋转与运行时虚拟骨共用；含参数文件夹、模拟与碰撞体）重名拒绝导出，字符不合规只警告。


### 纹理与纹理集

图层的画布矩形（画布单位，可为小数）与栅格像素相互独立：原生密度是每画布单位的栅格像素，纹理集图块保存 `栅格像素 × 密度 × fit`。密度默认 1；超出预算时，未锁定图块共用一个 fit（≤1）统一缩小，锁定与固定位置放不下时被取消（说明只写入程序日志，不进入工具结果）。几何不感知纹理集：密度、预算、固定位置和重排只改变图块与绑定 UV，不改变网格。

- `layer_get_texture`（查询）：`layer_id`；返回 `canvas_rect`、整数外包 `bounds`、`raster`、`native_density`、`override{density,lock,pin}`、`deleted`、`tile`（页、纹理像素矩形、每栅格像素的纹理像素 `scale_x/scale_y`、密度、锁定与固定；透明或已删除图层为 null）及 `atlas_fit`，全部来自同一捕获版本。
- `atlas_get`（查询）：可选 `page` 过滤图块；返回有效 `budget{page_size,max_pages,padding}`、`fit`、`notices`、`auto`（是否每次自动排布）、`pages[{index,width,height,tile_count,occupancy}]` 与 `tiles`。`occupancy` 对按网格排布的图块只计网格实际使用的单元格。`notices` 会指出页数超出预算，以及为放进页面而低于所设密度存放的图块：已保存的排布会保持 `fit`，所以换成更高分辨率的图像后，这两种情况都不会体现在 `fit` 里。纹理编辑与含纹理编辑的 `workspace_apply_edits` 结果也带 `atlas_fit` 与 `notices`；用 `atlas_set_budget` 加 `atlas_pack`（可与替换放在同一批中）即可收回预算内。
- `atlas_render_page`（只读后台任务，要求 `request_id/project_id/state`）：`page`，可选 `max_size`（64–16384，默认 2048，按长边缩小）；终态含 `revision`、原尺寸与渲染尺寸、`sha256`、该页图层，PNG 以图片内容返回，`job_get/job_wait` 可重复取图。
- `layer_set_canvas_rect`：`layer_id`、`rect{left,top,width,height}`；把图层移动、缩放到画布在该矩形处显示其像素，即一次从当前显示位置出发的 `layer_transform`（旋转过的图层拒绝，改用 `layer_transform`）。像素、纹理与生成输入不变，网格连同关键形移动；任何图层均可。`layer_get_texture` 的 `canvas_rect` 是图层当前显示的位置。相同矩形无变化。
- `layer_replace_image`：`layer_id` 与 `path`（绝对路径，PNG/WebP/TIFF/BMP，仅单项）或 `png_base64`、`material_id`（素材库中的素材，图层随之关联该素材）三选一，可选 `fit`（`stretch` 默认铺满，`contain` 保持比例居中补透明）与 `rebuild_mesh`（默认 false）。画布矩形不变，生成输入冻结在首次替换前的像素，网格、关键形与绑定保留，仅图块和 UV 改变；`rebuild_mesh=true` 改由新像素重新生成该层网格，带作者编辑或物化几何时拒绝。单项先核对状态再读取文件；批量成员只接受 `png_base64`，给出 `path` 时整批以 `invalid_edit` 失败。最多 16MP，像素相同为无变化。
- `atlas_check_placement`（查询）：`placements` 为 1–128 项 `{layer_id, page?, x?, y?, rotation?, density?}`，省略字段沿用已提交值；返回 `clear` 与每个图块的目标 `page/x/y/width/height/rotation`、`outside_page`（旋转后的外接框是否超出页面或页号超出预算）和 `overlaps`（网格会与之相交的图块）。与其他已提交图块及本次一并检查的图块比较，规则与提交时完全相同：两图块按间距外扩后的外接框相交时，才按网格实际使用的单元格（外扩间距）判断，两个都无网格且未旋转时按矩形判断。纹理集视图拖动、缩放、旋转时用的也是这一规则，`clear` 的放置一定原样落地，有冲突的放置会被下面的命令拒绝。
- `layer_set_pixel_density`：1–128 个唯一 `layer_ids`、必需的 `density`（1/64–16 连续取值，`null` 恢复为 1），可选 `lock`（省略保持原值）。已有排布时各图块保持左上角，若变大后会超出页面或与其他图块的网格相交，以 `tile_collides` 拒绝且不做任何修改。
- `atlas_set_tile`：`layer_id` 与 `pin{page,x,y,rotation?}`（纹理像素；`x`、`y` 为未旋转矩形的左上角，`rotation` 为绕图块中心旋转的任意度数，缺省 0）或 `null` 放入空闲区域；页号须在预算内。位置保存在排布（`atlasArrangement` 设置）中；自动排布的纹理集先按当前布局保存（`auto` 变为 false），已有排布时先按当前位置保存各图块并补上网格覆盖区域，因此其他图块不动，也不会挤进移走后空出的位置。旋转后会超出页面或与其他图块的网格相交的位置以 `tile_collides` 拒绝，不做任何修改；先用 `atlas_check_placement` 检查。要同时移动和缩放（例如保持对角不动的缩放，或互换两个图块的位置），把 `layer_set_pixel_density` 与 `atlas_set_tile` 放进同一个 `workspace_apply_edits`：只检查整批之后的布局，与纹理集视图“应用”调整会话完全相同。
- `atlas_set_budget`：`page_size`（256–16384 的 2 的幂）、`max_pages`（1–64）、`padding`（0–32）与 `auto`，至少给一项，省略项沿用当前值；预算写入 `atlas` 设置。`auto=true` 删除保存的排布，此后每次重建按矩形自动排布（MaxRects）；`auto=false` 保存当前布局。
- `atlas_pack`：一次性排布并保存结果（`auto` 变为 false）。可选 `shape`：`mesh`（默认）按各图层最终网格的纹理坐标覆盖区域（每格 4 栅格像素、外加间距）排布，矩形可以相互嵌套，各图块只写入自己的单元格；`rect` 按矩形。按占用面积从大到小放置，放不下预算页数时所有未锁定图块按 1/64 步长共同缩小。可选 `layer_ids` 只移动这些图块，其余保持原位与原 fit。同时清除自动排布的固定位置及已不存在图层的覆盖；相同输入再次排布无变化。之后若网格编辑超出排布时的覆盖区域，`atlas_get` 的 `notices` 会提示重新排布。图块 `shaped` 表示按网格覆盖区域排布。

六项编辑均为进程任务和原子批量成员，经 `WorkspaceTextureEdits` 纯候选、完整重建与 CAS 提交，一次成功只追加一个历史节点，撤销恢复此前图块。终态为 `project_id/state/history_node_id/revision/applied/layers/atlas_fit`（可含 `geometry_diagnostics`），`layers` 为纹理实际变化的图层。


## 工程与导出任务

新增的交互业务入口同样由 `workspace_get_operation` 提供完整 schema：

| 工具 | 共用行为 |
| --- | --- |
| `preview_pose` | 作者姿态及选中动作的自动打键同次 CAS；临时播放帧不触发此编辑 |
| `preview_playback / preview_playback_get / preview_physics` | 进程拥有的播放、单次动作、动画、鼠标跟踪及物理求值；临时帧不写工程姿态或历史 |
| `canvas_deform_stroke` | brush/smooth/inflate、多网格、连通限制及 Glue 保持；采样为画布像素，edit 保留图像，deform 写精确关键形；整笔一次提交 |
| `canvas_glue_edit / vertex_group_paint` | Glue 刷接、方向权重、解绑、重连及模拟权重笔刷/渐变/反转；保留连续 Glue 顺序与动画通道 |
| `layer_draw_order` | 以 `target` 设置 0–1000 的显式绘制顺序；`order:null` 重置为原有生成或作者动画顺序 |
| `hit_area_put / hit_area_delete / hit_area_preset` | 文档的点击区域（`rigEdits.hitAreas`），可批量的文档编辑，与检查器和层级树右键菜单共用：`put` 以 `id`（Cubism ID 字母表，如 `HitAreaHead`）新建或修改，`meshes` 为 `mesh:<id>` 列表（新建必需，给出时整体替换），`name` 为宿主查询的名称（缺省为去掉 `HitArea` 前缀的 ID），`new_id` 改名，`before_id` 排在另一区域之前（`null` 排最后）；`delete` 按 `id` 删除；`preset` 按语义加入 Head（脸）与 Body（上衣，否则颈或下装），已有同 ID 的保留。区域按列表顺序判定，先命中者优先；导出写入 model3.json `HitAreas`（每项一个 ArtMesh，多网格区域写成同名多项）与 `.p2lrt` 的 `HITA`，无区域时运行时使用自动的 Head/Body。单项调用的 `changed` 以 `hit_area:<id>` 列出涉及的区域（改名时新旧 ID 都在，`preset` 列出新加的区域） |
| `hit_area_list / hit_area_test` | 查询，来自一次已提交捕获：`list` 按测试顺序返回各区域的现有网格与已不存在的 `missing` 网格，`automatic=true` 表示未设置任何区域；`test` 在画布点 `x, y`（画布单位，y 向下）、可选 `pose` 姿势上按运行时规则命中测试（网格可见、不透明度大于 0、三角形含该点），返回 `hit` 与命中区域的 `id/name/meshes`；`pose` 含模型没有的参数时拒绝，未加载工程时为 `invalid_state` |
| `warp_get_controls` | 从一次已提交捕获读取 Bezier 分段数与编辑控制；`detail=summary` 不含控制点，`points` 按锚点、切线顺序分页（每页最多 256）；坐标为父级局部空间，`persisted=false` 表示控制由采样格点重建。CMO3 只保存采样几何与分段信息，不含这些编辑控制 |
| `mesh_get_topology` | 从一次已提交捕获读取一个网格（`target` 为 `mesh:ID`）的拓扑，即 `canvas_topology` 按索引所指的内容：`section` 选 `vertices`（默认，`[索引, x, y]`，网格自身静止空间）、`triangles`（`[索引, a, b, c]`）或 `outline`（只被一个三角形使用的轮廓边 `[a, b]`），按 `offset`/`limit`（1–4096，默认 1024）分页放在 `items`；顶点数、三角形数、轮廓边数与 `bounds` 总是返回。把返回的 `state` 交给 `canvas_topology`，索引才保证有效 |
| `warp_set_topology` | 后台重采样全部普通与混合关键形；返回父级局部空间的实际表面采样误差 |
| `warp_bezier_divisions / warp_bezier_anchor / warp_bezier_handle / warp_bezier_reset` | 后台保存分段数、锚点、切线或重置；控制坐标为父级局部空间，持久化完整编辑控制与采样格点 |
| `swing_preview / swing_preview_get / swing_preview_render / swing_preview_commit` | 私有摆动草稿、试听时钟与 PNG 观察；确认一次历史提交，取消不发布草稿 |
| `skeleton_draft_open / skeleton_draft_list / skeleton_draft_get / skeleton_draft_edit / skeleton_draft_preview_transfer / skeleton_draft_commit / skeleton_draft_cancel` | 与骨骼编辑工具共用的私有骨架草稿：打开时以自身姿态 CAS 回到静止姿态，返回的 `state` 为草稿谱系；`edit` 以 1–128 项类型化意图（批量变换、复制/镜像、细分/消解、尾/翼链、柔性骨链 `flex`（分叉即一根柔性骨下挂多根柔性子骨）与拉直 `straighten`（先把关节贴合到原画中线，静止为直，原画存为姿势）、权重绘制/清理/清除/转移、`revert` 等）全有或全无地修改草稿；`commit` 只在该谱系上 CAS，之后的姿态/文档修改、重开工程或新草稿均冲突，未变骨架不产生历史节点 |
| `physics_audition / physics_audition_step / physics_audition_get` | 与物理面板摆锤共用的选中组试听会话，不改文档、历史或保存的姿态：`start` 以工作区作者姿态（可叠加 `values`）驱动 `group_id` 并结束该工作区之前的会话，`target` 拖动摆锤根部到 -1…1，`release/reset/reset_peaks/stop`；`step` 以 dt ≤ 0.1 秒推进 1–240 步，在副本上求解，被拒绝的请求不留前缀；`get` 不推进时钟。同一加载内的文档编辑会更新该组，重开工程或删除组后会话为 `stale`；返回的 `peaks` 可直接作为 `physics_fit` 的 `observed_peaks` |
| `canvas_visibility / canvas_visibility_get` | 按 `workspace_id/canvas_id/mode`（edit/preview）寻址的局部图层/变形器显隐与 solo，与层级树眼睛和 solo 共用处理器；`action` 为 `layers/deformers/all_layers/invert_layers/solo/unsolo`，修改推进 `state` 但不改文档、历史、其他画布或导出，无变化不推进；查询返回每个画布会话的显隐、solo 记录与 `hidden_layer_ids`，未编辑过的画布全部可见。导出可见性仍由 `object_edit_appearance` 修改 |
| `physics_preset_list / physics_preset_put / physics_preset_rename / physics_preset_delete / physics_apply_preset` | 稳定 ID 的全局输入/摆锤预设库，库修改使用 `library_state`，应用为可批量文档编辑 |
| `simulation_preview / simulation_preview_step / simulation_preview_get / simulation_preview_render` | 私有实时模拟场景；启动/重启/停止和显式 dt 步进为后台会话，读取/渲染不会推进时钟 |
| `paint_session_begin / paint_session_list / paint_session_control / paint_session_commit` | 私有多笔触草稿、撤销/重做/跳转/取色/PNG；手势与取色使用画布单位，草稿是图层自身栅格（`width/height` 像素覆盖 `canvas_rect`）；确认前不修改工程像素，确认一次历史提交。`paint_session_begin` 传 `material_id`（代替 `layer_id`）在素材库条目自身像素上绘画：结果带 `material_id`，其他编辑提交不影响会话，只有该素材像素变化才使其失效；提交写成一次 `material_set_pixels`，显示该素材的图层随之更新，`rebuild_mesh` 不适用。`paint_session_control` 的 `select` 动作改变会话选区（`rectangle` / `ellipse` / `lasso` / `wand` / `quick`——由 `points` 与 `radius` 构成的一笔画笔，沿相近颜色扩展到边缘，`tolerance` 默认 32——或 `opaque`——图层透明度——以 `op` 新建、添加、减去或交叉，或 `all` / `none` / `invert` / `feather` / `expand` / `contract`，后三者取 `radius`），之后的手势与笔画只落在选区内；选区不进笔画历史，`session.selection` 为其栅格包围盒。手势另有 `transform`（`matrix` `[a,b,c,d,e,f]` 为画布单位的仿射映射，移动选区内像素——无选区时为图层全部内容——选区随之移动；`smooth:false` 按最近像素采样）、`blur`（`opacity` 为强度）、`fill`（填充选区包围盒内的选区；无选区时填图层原区域与已画区域）、`gradient`（`end_color`、`kind: linear / radial`），油漆桶可传 `contiguous:false`，各手势可传 `lock_alpha` 只改已有像素（`eraser` / `clear` 不接受，请用画笔画背景色）；`brush` / `pencil` / `eraser` / `blur` 可传 `symmetry`（`vertical` / `horizontal` / `both`），沿画布中线镜像，镜像与原笔画同属一笔，重叠处只落一次，与编辑器的对称相同；套索最多 4096 点 |
| `motion_create / motion_duplicate / motion_rename / motion_properties / motion_pose / motion_move_keys / motion_delete_keys / motion_paste_keys / motion_replace_keys / motion_preset / motion_close_loop` | 动作生命周期、姿态打键、键移动/删除/粘贴/替换及生成预设；全部可参与原子批量；`motion_close_loop` 让所列曲线（默认全部）首尾衔接：0 与结尾各有关键帧，结尾取开头的值（循环参数沿转动方向取整圈，会超过 64 圈时报错），进入结尾的一段缓动时结尾以开头的斜率进入；不带 `id` 的 `motion_create` / `motion_duplicate` 新 ID 跳过仍留有时间轴辅助数据的已删动作 ID；`parameter_create` / `parameter_update` 设 `repeat: true` 的参数，关键帧可超出范围至多 64 圈，导出原值、由运行时绕回（需 Cubism 5.3 目标；更早的目标在损失报告中逐条列出超出范围的动作曲线，运行时会截断）；`cmo3` 写入 `isRepeat` |
| `motion_set_event / motion_delete_event / motion_events` | 动作 Event（motion3 `UserData`）的写入、移动（`from_time`）与删除；`motion_events` 只读列出全部 Event 与网格用户数据 |
| `expression_create / expression_put / expression_update / expression_set_entries / expression_capture / expression_delete / expression_duplicate / expression_move / expression_reset / expression_list / expression_get` | 表情（exp3）：从姿态、快照或当前参数新建，条目混合方式 `ADD` / `MULTIPLY` / `OVERWRITE`，淡入淡出与顺序；编辑可参与原子批量，只校验本次写入的条目，读取结果的 `missing` 列出 Rig 已没有的参数 |
| `pose_put / pose_add_group / pose_set_group / pose_delete_group / pose_update / pose_clear / pose_get` | 姿势（pose3）组、链接部件与切换淡入；编辑可参与原子批量，只校验新加入的部件，`pose_get` 的 `missing_parts` 列出 Rig 已没有的部件。组按下标寻址，删除后其后的组下标前移：同一批量中先改后删，或从大下标删起 |

控制请求仍遵守修改去重及工作区令牌规则。会话可另外拥有自己的令牌；全局物理库使用独立库令牌。读取、渲染、播放帧和私有草稿不等同于文档提交；以 `kind/job_backed/batchable` 发现元数据区分执行方式。

GUI 和 MCP 的工程保存、打开调用同一应用层生命周期接口，由桌面适配器持有的工程控制器执行。GUI 入口可以先向用户确认未保存修改，再明确传入放弃标志；MCP 不调用确认对话框，默认拒绝未保存切换。GUI 调用保留开始时的工程和状态，并以可信用户身份提交。

GUI 字段完成在应用层队列中异步重建和提交，保存会先等待已排队的完成；被拒绝的草稿不能通过保存隐式覆盖工程。队列只承接自己的连续提交，外部修改或工程重开仍使旧状态失效。查询继续读取已提交捕获，不发布尚未完成的界面草稿。 `workspace_inspect` 及骨架/动作复合查询使用同一独立会话，返回的状态、模型、设置和历史属于同一次捕获；查询期间的提交或重开不混入这份结果。`scope=preview` 读取已提交姿态/锁；动画求值帧与尚未提交的 GUI 值不替代该姿态。列表发现返回 `items/total` 和适用的 `next`。inspect 结果带 `scope`，目标详情固定为 `object`，空分页仍能区分作用域。`scope=settings` 返回补齐默认项的已保存生成设置与文档网格覆盖；旧扩展字段继续保存在工程文档中。

`workspace_apply_edits`、`project_import_psd`、`project_create_artwork`、`project_import_cmo3`、`project_open`、`project_save`、`project_save_as`、`project_export_model`、`project_export_target` 与 `project_export_psd` 返回 `{"ok":true,"operation":"...","data":{"id":"job-...","status":"..."}}`。用 `job_wait` 或 `job_get` 读取 `data.result` 中的结果：工程操作返回 `project_id`、`state` 和 `history_node_id`，导出返回文件与警告。保存完成后的迟到取消保留 completed 及已写入结果；归档替换前的取消保留旧文件。任务归应用持有，断线重连后仍可查询；应用重启后不恢复。

上述任务的能力详情另含 `job_result_schema`，描述 completed 的业务结果；启动及查询的 outputSchema 同时描述任务状态。`queued/running/cancelling` 的 terminal 为 false，均没有 result/error；`cancelled` 没有 result/error，`failed` 要求结构化 error，`completed` 要求与 operation 对应的 result。任务列表返回 `items/total` 和适用的 next，省略成功 result 但保留失败 error。完成结果与持久完成标记均使用同一业务校验，提交后的取消仍保留实际成功。

`settings_update/layer_mesh_update/layer_classify` 同样返回进程任务句柄，要求 `request_id/project_id/state`；用 `job_get/job_wait` 的 `data.result` 取得新状态和历史节点。三项操作共用独立应用命令，准备与重建报告进度，提交前取消或并发冲突保留原文档与历史；CAS 后迟到取消、界面刷新失败及原请求重试保留完整成功终态。分类省略字段在起始状态检查后的捕获模型中合并，无变化不推进状态或追加历史。GUI 连续拖动和分类文字输入在会话结束时提交一次，单层网格临时预览不代替正式持久候选。

`paint_session_control` 的 `gesture` 支持 `mode: contour_fill_stroke`。轮廓取自选区，有选区时可在空图层上填充，没有选区时取自图层的不透明区域。颜色使用四个 RGBA 字节，宽度、位置、平滑度和不透明度与网格填充参数相同。`center` 描边可以跨过选区边缘，`lock_alpha` 仍保留原有透明度。整次手势记作一笔。

PSD 导入与图片创建共用独立应用层导入器。`project_import_psd` 要求绝对 `path`；`project_create_artwork` 给出画布 `width/height` 和 1–32 个 `layers`，每层要求绝对 `path` 与 `name`，可选整数画布位置 `x/y` 及枚举分类 `role/side`；坐标和枚举的发布 schema 与实际校验一致。两者从空工作区创建或切换已加载工程，默认拒绝未保存修改，先保存或明确给出 `discard_unsaved:true`。读取前捕获状态，重建后安装新工程 ID/加载代次，旧 Rig/journal、图层/网格/绘制顺序覆盖和辅助数据不带入新源图。任务成功结果还包含新源图层 `layers` ID。

CMO3 导入共用独立应用层导入器，GUI 入口确认后携带可信用户身份调用，MCP 不进入对话框。`mode=new` 使用新工程 ID 和加载代次；`mode=replace` 要求已加载工程，保留未出现的对象以及参数快照和历史注释，文档与姿态重置在同一次提交中发布。导入模型不套用 PSD 自动 Rig 或动作预设。任务进度依次覆盖文件读取、候选准备、重建及提交；提交前取消保留原工程，提交后取消保留完成结果。

同一工程内，同一 `request_id` 和相同操作、参数及作者重试返回原结果（导出为原任务句柄）；改动后必须使用新 ID。成功和失败结果保留最近 512 个，更早的会被清除；重试已清除的 ID 会重新执行（带旧 `state` 的修改会因冲突而失败，不会重复应用）。此去重在应用进程内共享，不依赖 MCP 连接。任务进度通过查询返回，不沿用已结束调用的 progress token。旧的 `export`、`export_psd` 名称已移除。

```json
{"request":{"request_id":"export-001","project_id":"project-id-from-inspect","state":"opaque-state-from-inspect","output_directory":"D:/exports/model"}}
```

所有修改操作都要求 `request_id`；工作区修改还要求 `project_id` 与 `state`。`workspace_inspect` 总是返回当前状态，包括未加载时的状态令牌。创建或导入空工作区时 `project_id` 为 `null`。`state` 是包含加载代次与持久版本的不透明令牌，重开同一历史节点后也会变化，不能填写历史 HEAD。文档写入返回自己的提交令牌及 `history_node_id`；无变化不建立节点。共享上下文由注册表发布并校验，提交端再次检查；请求等待断线不取消进程持有的执行。参数快照与历史注释已使用同一应用命令和持久版本，不追加 Rig 历史节点。GUI 和 MCP 的显式 pose 修改也推进状态，播放/物理求值帧及快照悬停不推进状态。GUI 改参数时先在本地显示，再按顺序提交；提交落地前 `scope=preview` 仍返回已提交的姿态。此时 MCP 先提交姿态或其他修改，GUI 排队中的修改会按冲突回滚到已提交姿态。

`physics_simulate/simulation_simulate` 启动前核对请求的工程与状态，并捕获一次独立查询会话。后续修改或重开工程不改变此次采样；completed 的 `result` 包含原采样诊断及捕获时的 `project_id/state/revision`。用 `job_get/job_wait` 查询，用 `job_cancel` 中断校准、静置及逐帧求解；取消等待或断线仍让任务继续，原请求重试取回同一任务。它们保持 `read_only:true`，不增加历史、不改变持久版本，也不能加入文档批量。`simulation_simulate` 的 `hold/release` 各为 0–20 秒。

```json
{"request":{"request_id":"sample-001","project_id":"project-id-from-inspect","state":"opaque-state-from-inspect","id":"simulation-id-from-inspect","hold":0.5,"release":1.5}}
```

## 错误与恢复

即时调用失败时工具返回 `ok:false` 和结构化 `error`。后台任务失败时，`job_get/job_wait` 查询本身仍返回 `ok:true`，须检查 `data.status`；`failed` 任务的 `data.error` 使用同一结构，并且没有成功 `result`。任务查询、列表、断线重连及原请求重试都保留原错误。修正问题后发起新尝试要使用新 `request_id`，复用旧 ID 会取得原结果。

| `error.code` | 恢复依据 |
| --- | --- |
| `invalid_request` | 读取当前 schema；`field` 定位字段 |
| `output_contract` | 服务实现返回了不符合声明的结果；`operation/field` 定位契约问题。先查询工程或任务的实际状态，不能据此假定修改已回滚或直接重做 |
| `invalid_argument` / `invalid_edit` | 修正参数或编辑；批量错误另带 `edit_index` 和 `edit_operation` |
| `not_found` / `id_conflict` / `owned_by_generator` / `key_incomplete` / `topology_refused` | 可区分的拒绝，带 `target`（`kind:id`，如 `parameter:ParamAngleX`、`hit_area:HitAreaHead`），批量成员另带 `edit_index` 和 `edit_operation`：所指对象、键或条目不存在；新 ID 或转变后的 ID 已被占用（含已删参数留下的动作曲线或表情条目）；对象归摆动、模拟、内部造型或骨骼所有，须在其面板中处理；关键形编辑的键缺少目标直接绑定的轴；拓扑操作不适用于该网格与选择。均未提交任何修改 |
| `tile_collides` | 移动、旋转或改密度后，`layer_ids` 中的图块会被挤离排布位置（超出页面或与其他图块的网格相交），整次修改未提交；用 `atlas_check_placement` 换一个位置，或把相关移动放进同一批量 |
| `state_conflict` | 重读工程；错误带 `expected_state` 和 `actual_state` |
| `project_conflict` | 确认目标工程；错误带可空的 `expected_project` 和 `actual_project` |
| `request_id_reused` | 同一 ID 被用于不同操作、参数或作者；使用新的请求 ID |
| `unsaved_changes` | 先保存，或明确传入支持的放弃标志 |
| `workspace_busy` | 等待正在进行的工作完成，再读取当前状态 |
| `io_error` / `permission_denied` | 根据 `message` 检查文件路径、访问权限或磁盘问题 |
| `invalid_state` / `operation_failed` | 根据 `message` 和当前工程状态诊断业务前提或执行问题 |

`cancelled` 是独立任务状态，不是错误码。成功提交后的迟到取消或刷新异常保留 `completed` 与已提交结果，不能据此声称修改被回滚。

`rig_create_warp` 在捕获的候选模型中解析 `mesh:<id>`，要求唯一目标和共同父 Warp。省略 `id` 时只分配一次；显式 `id` 可供同一批量后项引用，新 Warp 同时出现在批量 `changed`。`rows/columns` 默认 16，范围 1–32，实际格点对齐父格点，最终每轴不超过 64；以对象详情中的实际划分为准。`fit_local` 默认 true，以普通关键形和独立混合形叠加的保守包络裁剪，并同步重映射几何及混合形，保留 UV、标量通道、路径和顶点权重。包络超出父域时拒绝拟合，可先扩大父域或用 `fit_local:false` 保留完整父域。自由放置的画布 Warp 仍使用 `canvas_warp`。单项终态 `job_wait/job_get.result` 包含 `target/state/history_node_id`；提交前失败或取消不发布新 Warp，提交后刷新失败或迟到取消保留成功和句柄。

## 原子文档编辑

`workspace_apply_edits` 共用外层的 `request_id`、`project_id` 和 `state`。`edits` 中每项为 `{"operation":"...","request":{...}}`，内部 request 只填写该单项工具的业务字段，不重复上下文字段。成员使用单项工具发布的同一业务 schema；未知字段和不支持的成员在候选编辑之前被拒绝。

### 几何检查与试运行

`rig_deform`、`keyform_apply`、`rig_edit_structure`、`object_edit_appearance`、`canvas_warp/rotation/glue/topology`、`canvas_deform_stroke` 和 `path_deform` 的几何作者日志，在应用层完整重建后、正式 CAS 前接受几何检查；对应 GUI journal 与 MCP 使用同一规则。批量只检查最终候选，允许前项临时退化、后项修复。其他文档操作不因这项规则自动扩大检查范围。

`workspace_preview_edits` 使用与正式提交相同的有序候选准备、重建和检查，但不调用投影或 CAS，不改变 state、历史、未保存标志、姿态或资源。它是只读后台任务，仍要求 `request_id/project_id/state`，通过 `job_wait/job_get.result` 获取 `dry_run:true`、输入 `revision`、`candidate_revision`、`would_change`、`would_commit`、新建对象的 `changed` 句柄和 `diagnostics`。创建 Warp、Rotation 或 Glue 时须提供显式 `id`，之后在同一 state 上向 `workspace_apply_edits` 提交相同 edits；候选 revision 才可重复比较。试运行不预留对象 ID，也不授权绕过后续的状态冲突检查。几何以外的成员不接受试运行，支持范围以该操作的 schema 为准。

`workspace_preview_regeneration`（精简工具集中经 `workspace_call` 调用）以同样方式试运行任意文档操作（资源图层操作除外），用于在提交前查看再生成的结果：`checkpoints` 列出提交会写入日志的固化点（`index` 为其在候选日志中的位置；`kind: "regeneration"` 是生成结果合并到用户 Rig 上，`issues` 与 `rig_update_generation` 的问题格式相同；`kind: "materialized"` 是新条目之前固化的当前作者态），`added`/`removed` 为候选增删的对象句柄，另有 `dry_run:true`、`revision`、`candidate_revision`、`would_change`。

检查覆盖受影响对象的父级局部几何，包含普通关键点、混合形关键点与权重限制点的组合。非有限坐标、非法拓扑及新增零面积退化会阻止提交，返回 `geometry_unsafe` 和结构化 `diagnostics.violations`。新增局部翻面及面积不足参考三角形 1% 的局部塌缩保存在 `diagnostics.warnings`，默认不阻断：现有作者流程允许有意折叠，不能把翻面数直接当成制作失败。已有翻面、退化和塌缩单独计数，不阻止未新增缺陷的编辑。整张表面的可逆仿射镜像与压缩允许通过，零面积变换仍拒绝。拓扑变更无法沿用旧三角形身份时，使用新网格的参考几何。混合坐标的笛卡尔积超过 16384 时，改用确定性的分散采样，保留两端组合，不再以 GEOMETRY_SAMPLING_LIMIT 拒绝候选。报告 scope 明确注明大组合域使用采样，这不是对全部组合的证明。

在旧工程中，透过刘海的复制件（`<原件 ID>_SeeThrough`）由每次构建按设置重新生成，不能直接编辑：在引用字段（`target`、`id`、`layer_id`、`meshes` 等）点名复制件的任何文档操作返回 `generated_copy`，名称等自由文本不算（`details.target` 为复制件，`details.original` 为应编辑的原件）；改原件或设置 `seeThroughBrows` / `seeThroughEyes` / `seeThroughOpacity`。`objects` 查看复制件时 `topologyInfo.layerId` 为原件的图层，`topologyInfo.seeThroughOf` 为原件。眼睛改为在刘海上开窗透过：成品 Rig 以眼部图层反向剪切盖住它们的刘海，并画一份以它们剪切的刘海复制件（`<刘海 ID>_SeeThrough`，`seeThroughOf` 为刘海）；这些蒙版只在成品 Rig 中，刘海的 `topologyInfo.seeThroughWindow` 列出它们，文档中刘海自己的蒙版仍为空——不要把它们写回刘海的 `masked_by`。

候选相对起始文档只追加了作者日志时，检查范围由新增命令推导：命令直接指向的网格、Warp 和 Rotation，它们的全部子对象，所涉网格的 Glue 伙伴，以及未烘焙摆动和已烘焙模拟的目标（这两类生成器每次重放都会重算目标）。创建或改挂对象、网格重建等不能逐项列出受影响对象的命令，以及同时改变日志以外文档内容的候选，回退为比较全部对象。范围内的分类与完整比较相同。报告 `coverage` 给出 `mode`（`full` 或 `scoped`）、实际比较的对象数 `checkedTargets` 和两侧模型的对象总数 `totalTargets`；缩小范围时 `scope` 文本注明其余对象未比较。

诊断只覆盖这些采样点，不证明关键点之间的插值、父级组合变形、Glue、遮罩、像素覆盖、物理或视觉美观。试运行结果属于输入版本；工程后来被编辑或重开时，结果不会变成新版本的依据。

正式几何作者提交也可返回 `geometry_diagnostics`，包含同样的阻断项和 warnings；几何检查没有涉及对象时省略该字段。无需以修改回滚来表达翻面警告。

零面积判定包含浮点误差：三角形有向面积绝对值不足 `1e-12`，或其面积比例不超过参考形的 `1e-6`，视为数值退化；不会因顶点重合留下极小负面积而只报告翻面警告。

GUI 参数定义、文件夹位置和参数关键点可组合为一次共享提交；画布 journal、内部 typed 编辑和字段完成队列也进入同一候选/重建/CAS 边界。GUI 摆动会话、字段编辑、模拟修改和离线烘焙保留开始时的状态，避免把旧结果提交到重开或已变更的工程；GUI 作者由可信适配器指定为 `user`。

参数定义现在按实际编辑顺序写入 journal，删除会读取此前关键形及最后一次默认值；旧工程静态参数覆盖保持兼容读取，不改写历史。透明度和颜色等纯通道修改也会持久化，重复捕获已存在且相同的关键点不追加历史。

当前 87 项支持批量（包含素材图层添加、配准定位、确认、图层整体变换、网格重建及六项纹理编辑）：设置、图层分类/网格配置、源图多边形/连通块/深度拆分及删除/恢复、参数定义、独立 Warp 创建、Rig 变形/关键形/结构/外观/顶点组、六种源图绘画、七种骨架修改、六种动作修改、四种画布编辑、路径 put/delete/deform、摇摆 put/delete、物理 put/delete/config/fit，以及 simulation put/delete/bake/clear_bake 和 model_apply_preset。设置、分类、网格配置、源图拆分、图片定位/取消、图层软删除/恢复、独立 Warp、绘画、物理、模拟与预设的单项调用使用后台任务；批量直接执行同一应用层候选，拆分、绘画、烘焙和拟合进度包含所在批量成员，准备期间可取消整批，不嵌套成员的单项任务；`classic_front_hair/classic_back_hair` 支持 `sway:false`，移除模拟后关闭该类传统摆动。发现工具返回 `batchable:true` 才表示支持；GUI 字段完成已接入异步候选队列，生成设置/分类/网格草稿转换为共享纯候选。

素材图层添加支持导入模型及自建父变形器。应用候选将源画布几何转换到实际父级的中性坐标，并保存网格创建记录；重新配准使用原处理像素，原位替换创建几何而保留对象 ID 和父级。已有专属绑定或遮罩依赖仍拒绝单层定位。素材图层保持素材的原分辨率：裁剪透明边缘后，像素直接成为图层栅格，素材放置或配准给出的画布矩形成为图层矩形（`canvasUnitsPerPixelX/Y` 为实际比值），例如 1024 像素素材配准到 32 单位区域即 32 单位、1024 像素的图层。平移/缩放（含显式镜像，仅翻转行列）的配准不经过插值；只有带旋转的配准按素材自身密度栅格化到外包框。素材清单与图层都保存原始像素，不再缩回画布分辨率。分配前检查坐标、外包框 16MP 与栅格 16MP 及密度上限，准备阶段响应取消；GUI 连续放置经独立应用会话，保存排除预览并等待正式确认。

每项在前一项的候选文档和重建模型上执行，因此可以先创建参数，再在同一批次绑定关键形或动作轨道；创建画布对象后也可在后续编辑中引用它。需要后续引用的对象应提供稳定 ID。省略可选 ID 时，结果 `changed` 包含生成对象的 `kind:id` 句柄；相同请求重试返回原句柄。

最终 CAS 成功才发布文档、模型及一个历史节点。成员编辑或重建失败、提交前取消及状态冲突均保留原工作区。无变化和回到原文档的批量不推进 state 或追加历史。成员执行错误返回 `invalid_edit`，附从 0 开始的 `edit_index` 和 `edit_operation`；schema 错误返回 `invalid_request` 与字段路径。会话修改、工程切换、资源 I/O、只读时间模拟（simulation_simulate）及嵌套批量不能作为成员。批量返回进程任务句柄，通过 `job_wait/job_get` 读取状态及 `data.result`；成功结果包含 `project_id/state/history_node_id/revision/applied/edit_count/changed`。逐项准备及烘焙时报告进度，提交前取消不发布候选；成功 CAS 后立即保留完整结果，晚到的取消或刷新失败仍返回 completed。业务失败在任务的 `error` 中保留上述分类和索引，schema 错误在创建任务前返回。断线或取消等待不停止任务，原请求 ID 重试取回同一任务；GUI 内部直接调用仍使用同一命令边界。

```json
{
  "request": {
    "request_id": "batch-001",
    "project_id": "project-id-from-inspect",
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

## 参数快照与历史注释

`snapshot_create` 省略 `values` 时保存当前 authored pose；需要保存播放中的求值值时显式传入采样值。`snapshot_update` 可以只改名、只替换 values 或同时修改；省略字段保留原值。删除快照不改变其他快照的编号。GUI 快照栏和 MCP 共用中立编辑命令，数据从运行时捕获，保存/重开保留快照 ID、编号、参数值和历史注释。

`snapshot_apply` 保留已锁定参数的值，忽略快照中已删除的参数，并按当前参数范围钳制旧值。GUI 应用快照与 MCP 相同，不受时间线自动打关键帧开关影响；要记录时间线请另行调用动作编辑工具。无变化保留原 `state`；实际修改返回自己的 `state`、`project_id`、`history_node_id`。历史注释只改变节点的显示标题、说明与隐藏标记，节点内容和分支关系保持不变。

`preview_set` 的省略参数和锁保留运行时已提交姿态中的值；`snapshot_apply` 同样依据已提交锁，未命中的参数保持原值。动画求值帧和未提交 GUI 显示值不作为合并基线。`preview_reset` 恢复全部默认值并解除锁定。这三项共用独立应用命令及辅助 CAS，不追加 Rig 历史或自动关键帧；逻辑无变化不推进状态，但仍可恢复正确的界面姿态并停止播放。保存也逐工作区使用捕获的持久姿态和锁，复制工作区的姿态会立即登记；归档中投影为 `workspace.json` 的工作区字段。

## 最小调用

以下 JSON 是对应工具的参数，不是 HTTP 或 JSON-RPC 外层。示例 ID、`state` 和坐标须替换为当前工程返回值。

`workspace_inspect`：

```json
{
  "request": {
    "scope": "project"
  }
}
```

图层分类先读 `workspace_inspect scope=layers` 返回的 `type/role/side/parameter/switch_id`，再按需更新。例如将已有素材改成切换差分：

```json
{
  "request": {
    "project_id": "project-id-from-inspect",
    "request_id": "unique-request-id",
    "state": "opaque-state-from-inspect",
    "layer_id": "actualLayerId",
    "type": "switch",
    "parameter": "expression",
    "switch_id": 1
  }
}
```

这三个字段对应 UI 图层表格；`parameter_update` 只修改 Cubism 参数定义，不改变源图层的分类或差分关联。

按需查询，再读单对象：

```json
{
  "request": {
    "scope": "objects",
    "query": "hair",
    "limit": 24
  }
}
```

```json
{
  "request": {
    "target": "mesh:actualMeshId"
  }
}
```

`view_render_poses` 的固定镜头姿态比较：

```json
{
  "request": {
    "viewport": {
      "mode": "canvas_rect",
      "left": 0,
      "top": 0,
      "width": 1000,
      "height": 1000
    },
    "poses": [
      {
        "ParamAngleX": -30
      },
      {
        "ParamAngleX": 0
      },
      {
        "ParamAngleX": 30
      }
    ],
    "columns": 3,
    "target_long_edge": 1024
  }
}
```

`rig_deform`：

```json
{
  "request": {
    "project_id": "project-id-from-inspect",
    "request_id": "unique-request-id",
    "state": "opaque-state-from-inspect",
    "changes": [
      {
        "target": "warp:actualWarpId",
        "key": {
          "ParamCustom": 1
        },
        "operations": [
          {
            "type": "translate",
            "delta": [
              0.02,
              0
            ]
          }
        ]
      }
    ]
  }
}
```

这里的 `key` 必须涵盖目标直接绑定的相关轴；不要把观察姿态里的全部父级参数照搬为对象绑定。完成后使用返回的新 `state`，再渲染实际模型检查。

## 状态与历史

- 推进模型历史的写调用需要最新 `state`，成功返回后续调用可用的状态。过期时重新检查并协调编辑，不盲目覆盖。
- 批内编辑先验证与重建，成功后提交；一次 `rig_deform` / `keyform_apply` 可包含 1–128 条更改，单条形变可含 1–16 个操作。
- 摆动与模拟生成的关键形（键中有生成参数且不在默认值）：`rig_deform` 与 `keyform_apply` 的 `set` 记为生成结果覆盖，在生成器之后合并；`copy` 到或自这些格点、`delete` 与 `parameter_keys` 作用于生成器的轴时拒绝，错误中指明生成器。在其他对象上使用生成参数（打键、改名、改范围）会先把该参数按生成器当前定义写入工程，之后与普通参数相同；生成器自己的参数不能用 `parameter_delete` 删除。
- 普通无变化写入不应制造历史节点；`checkpoint` 是显式留点的例外。恢复是写操作，会移动 HEAD；从旧节点继续编辑形成分支，原分支保留。
- `project_save_as` 用绝对路径指定首次保存或另存位置；`project_save` 保存到当前位置。`project_open` 打开工程归档，未保存时先等待保存任务成功，或明确给出 `discard_unsaved=true`。这些操作不会打开 GUI 对话框。`project_export_model` 写出交付文件，但不替代工程保存。暂存素材不等于已经加入模型，也不等于已保存到磁盘。
- 超时或断线后用 `workspace_inspect` 和 `history_list` 检查是否已提交，再决定下一步。
- 多工具跨调用事务、结构化 `history_diff` 和 `task_*` 执行控制未作为当前公开接口提供。

## 形状、路径与物理

### 骨骼与动作

先调用 `skeleton_propose` 检查按当前图层推断出的骨架；`skeleton_auto` 才将它写入工程。`skeleton_get` 返回完整 `spec`，包含骨骼坐标、层级、画元绑定、关节角度范围和关节带宽。`skeleton_put` 可用返回的 `spec` 整体替换；`bone` 合并单根骨骼的字段，`move` 同时移动相连关节，`bind` 把画元绑定到指定骨骼（省略 `bone_id` 则解绑），`remove` 删除非身体骨骼，`delete` 删除整副骨架。画元 ID 从 `workspace_inspect scope=objects` 取得。写入使用最新 `state`，成功后重建并提交历史；无效骨架或不存在的画元会拒绝写入。

```json
{"request":{"mode":"propose"}}
```

```json
{
  "request": {
    "project_id": "project-id-from-inspect",
    "request_id": "unique-request-id",
    "state": "opaque-state-from-inspect",
    "bone_id": "actualBoneId",
    "end": "tail",
    "point": [
      420,
      610
    ]
  }
}
```

`skeleton_pose` 用画布像素坐标求骨骼朝向；`ik: true` 求末端及最多两级父骨骼的角度。返回的 `values` 是计算结果，可交给 `view_render_poses` 渲染检查（不移动用户的参数滑块），或经 `motion_set_key`、`motion_pose` 写入动作的参数轨道；它不改骨架、关键形或历史。骨骼形状已烘焙为参数、变形器和网格关键形，形状修正仍用 `keyform_apply` / `rig_deform`，物理用 `physics_put` 等物理操作。

```json
{
  "request": {
    "bone_id": "actualBoneId",
    "target": [
      560,
      440
    ],
    "ik": true
  }
}
```

`motion_list / motion_get` 读取持久的 `MotionClip`，`sample` 返回指定时刻按片段插值后的参数值。`seed_builtin` 将生成动作变为可编辑的同名覆盖片段；`put` 创建或整体替换片段，使用 `get` 返回的 JSON 可以往返编辑。片段可设置时长、循环、FPS、淡入淡出和参数曲线；键支持 `LINEAR`、`BEZIER`、`STEPPED`、`INVERSE_STEPPED` 及 `in` / `out` 控制柄。`set_key` 在指定时间写入或替换键，`delete_key` 和 `remove_curve` 删除键或整条轨道。参数必须存在，键值和时间必须落在参数与片段范围内。导出动作须启用 `settings_update exportMotions`；生成的基础动作（Idle、Blink、Nod、Shake）还须启用 `settings_update motionBasic`，骨骼预设还须启用 `settings_update motionSkeleton`。

```json
{
  "request": {
    "project_id": "project-id-from-inspect",
    "request_id": "unique-request-id",
    "state": "opaque-state-from-inspect",
    "clip": {
      "id": "wave_custom",
      "name": "WaveCustom",
      "duration": 2,
      "curves": [
        {
          "parameter": "ParamArmRA",
          "keys": [
            {
              "time": 0,
              "value": 0
            },
            {
              "time": 1,
              "value": 45
            },
            {
              "time": 2,
              "value": 0
            }
          ]
        }
      ]
    }
  }
}
```

### 通用形状与物理

`rig_deform` 操作包括 `translate`、`scale`、`rotate`、`arc`、`curve`、`landmarks`。坐标使用固定输入边界中的归一化约定，X 向右、Y 向下，角度以度表示。选区与衰减可限制作用范围；不接收任意网格逐点数组。

`keyform_apply op=seed` 在指定键采样已有形状；`copy` 复制明确来源键；`set` 写通道或旋转形状；`delete` 删除相应键数据。新建参数本身不会产生运动，需要形状与参数绑定。

`keyform_apply op=mirror` 把关键形沿竖直画布线左右镜像，提交时展开为普通 `set`（及 `copy`），重放不再计算镜像：

| 字段 | 含义 |
| --- | --- |
| `target` | 来源网格、Warp 或旋转变形器 |
| `destination` | 同类目标；缺省为 `target`（同一对象）；`auto` 按 ID 或名称中的 L/R、Left/Right、左/右找另一侧对象 |
| `from` / `all_keys` | 来源键；或 `all_keys: true` 处理来源的全部关键形格点，同一对象时只取 `side`（`positive` 缺省 / `negative`）一侧的键 |
| `key` | 目标键；缺省由 `from` 推出：左右参数以默认值为中心取反，带侧别的参数（ParamEyeLOpen）在目标绑定其另一侧或两者都未绑定时换成另一侧，目标缺少的轴取默认值。显式给出时须包含目标的全部直接绑定轴 |
| `reflect` | 取反的参数；缺省为范围以默认值对称、且为二维关联横轴或 ID 以 X、Z 结尾的普通参数 |
| `axis_x` | 镜像线的画布 x；缺省为两对象默认姿势包围盒中心的中点（同一对象即自身中心） |
| `channels` | 携带的内容：`geometry` 与 `copy` 的通道名；缺省只镜像几何 |

镜像的是对象自身的形变：两对象的点以默认姿势的父级映射到画布，来源各点相对默认形状的位移取 x 反向后，按目标点的镜像位置在来源三角形（Warp 为格子对角分割）上插值，再映射回目标的父级空间；旋转变形器镜像原点位移并把角度变化取反。对称对象或成对对象点对点对应。不支持融合变形键。

`keyform_apply op=reset / interpolate / paste` 写一个键的整个几何形状（或只写 `vertices` 给出的点），提交时同样展开为普通 `set`，重放不再读取其他键；几何 `set` 作用在生成器拥有的关键形上时记为生成结果覆盖。`paste` 写的是位移：网格相对原形，Warp 与旋转变形器相对默认键形状；来源在编译该条命令时取样：MCP 批量中后续的 `paste` 读到前序成员写入后的候选模型（因此两次 `paste` 换不了 A、B：无论同批还是分两次提交，第二次读到的都是第一次写入后的结果；要互换，先用 `copy` 把 A 存到一个空键 C，再把 B 贴到 A、C 贴到 B，可在同一批量中按此顺序）；编辑器的粘贴在复制时定格来源，并按粘贴前的模型一次算出全部 `set`：

| 字段 | 含义 |
| --- | --- |
| `target` | 网格、Warp 或旋转变形器；`paste` 时为来源 |
| `key` | 写入的键，须包含目标的全部直接绑定轴 |
| `vertices` | 只改这些点（网格顶点或 Warp 控制点的序号），其余点保持该键现有形状；旋转变形器不适用 |
| `to`（reset） | `default`（缺省）：`along` 中的参数取默认值时的形状；`rest`：仅网格，未变形的网格 |
| `along`（reset） | 与 `to: default` 合用：取默认值的参数，缺省为键的全部参数 |
| `parameter`（interpolate） | 沿哪条轴补间；缺省为键恰好夹在两个键之间的那条轴，有多条时必须给出。按位置在两侧相邻键的形状之间线性插值 |
| `from`（paste） | 来源键；来源缺少的轴取默认值，形状按该处插值读取 |
| `destination`（paste） | 缺省为 `target`；写几何时另一对象须同类、三角形（Warp 为行列）相同且父级相同，否则拒绝 |
| `all_keys`（reset） | 代替 `key`：对象的每个关键形都回到默认键形状（恢复变形器形状） |
| `ratio`（paste） | 0–1，缺省 1：当前键向粘贴值移动的比例，小于 1 即混合 |
| `flip`（paste） | `horizontal` 或 `vertical`：Warp 反转列或行；网格按静止位置找镜像对应的顶点（静止形状须在该方向对称，否则拒绝）；各点取对应点的位移并反向；旋转变形器角度变化取反 |
| `channels`（paste） | `geometry`、`opacity`、`drawOrder`、`multiplyColor`、`screenColor` 的组合，缺省只粘贴几何；通道值同样按 `ratio` 混合 |

`keyform_apply op=multi_key` 一次修改多个对象的多个关键形的通道，展开为每个关键形一条只含通道的 `set`：`targets`（网格、变形器或部件）；`keys`（部分键列表，关键形须匹配其中之一）与 `ranges`（每个参数允许的键值；不在该参数上的关键形不受限），缺省为全部关键形；`opacity`（0–1）、`drawOrder`（0–1000，变形器不可用）、`multiplyColor`、`screenColor`（`[r, g, b]`）；`method` 为 `overwrite`（缺省）、`add`、`multiply` 或 `screen`（绘制顺序只接受前两者），结果限制在合法范围内。每个通道只在自己已有轨道的键上写入，尚无轨道时才按对象的几何键写入；`keys` / `ranges` 针对这些键筛选。写入的是普通通道关键形，不记为生成结果覆盖。没有任何关键形匹配时拒绝。

`path_get / path_list / path_preview / path_put / path_delete / path_deform` 点使用 Mesh 局部坐标，支持只读查询、预览、绑定和烘焙关键形。路径是编辑辅助，兼容性见[变形路径](../guide/DEFORM_PATHS.md)。

物理组是 Cubism 摆锤：`inputs`（`parameter`、`weight` 0–100、`type` 为 `x` 位置X或 `angle` 倾斜重力、`reflect`）推动 1–16 节 `segments`（`length`、`mobility`、`delay`、`acceleration`），`outputs`（`parameter`、`vertex`、`scale`、`weight`、`reflect`）读取第 `vertex` 节末端相对上一节的角度，`scale` 是每弧度对应的参数值（Cubism 原生运行时不读取位移类型输出的倍率，这类输出恒为 0，因此只提供角度输出）。导出的 physics3.json 和 CMO3 声明工程的计算 FPS（默认 60）。`normalization.position/angle` 的 `min/default/max` 是输入范围映射的目标。

- `physics_put` 只修改给出的字段：已有 ID（含生成组）以当前组为基础，新 ID 以「头部与身体输入、一节长 10、无输出」为基础。列表字段整体替换；`length` 为整串总长并按比例缩放各节，`mobility/delay/acceleration` 与 `output_scale` 作用于全部节段 / 输出，`segment_count` 调整节数。只给 `enabled` 时只开关该组；生成组修改后替换生成版本，直到 `physics_delete`。旧版 `input_parameter` / `output_parameter` 仍按单输入单输出读取。
- 同一参数只能被一个生效组驱动；自定义组驱动生成组的输出时，生成组让位。`workspace_inspect scope=physics` 返回 `fps` 和按计算顺序排列的组，每组带 `origin`、`enabled`、`active`、`overridden`、`replaced_by` 与 `issue`。
- `physics_config`：`order` 列出要先计算的组 ID，其余组按原顺序排在后面；Cubism 按顺序计算，后面的组在同一步里读到前面组的输出。`fps` 是工程的物理帧率，为 1–240 的整数，0 表示无限制（物理随每个渲染帧计算，导出不声明 `Fps`）。预览出帧不受它限制：预览帧率是用户设置，默认跟随显示器。
- `physics_import`：`path` 为 physics3.json 的绝对路径。文件中的组成为自定义组（同 ID 替换已有组，生成组在 `physics_delete` 前保持被替换），按文件顺序排在现有组之后；驱动相同输出的其他自定义组被关闭；文件的 `Fps` 成为工程的计算 FPS。返回导入的 ID、被关闭的组和缺失参数。
- `physics_fit`：用面板响应曲线的标准晃动（向右牵动 1 秒后松开）运行该组，把每个输出的倍率调整到峰值恰好达到参数端点的 `target`%（默认 100）；不动的输出保持原倍率。给出 `observed_peaks`（键为输出序号 `"0"`、`"1"`…，值为 `physics_audition` 返回的到达比例，1 为参数端点）时改按这次实测响应拟合，与面板拖动摆锤后的「按最大值调整倍率」共用候选；序号非法、值不是非负数或没有任何输出移动时在提交前拒绝。

`physics_put/physics_delete/physics_config/physics_import/physics_fit` 返回进程任务句柄，均要求 `request_id/project_id/state`。使用 `job_wait/job_get` 读取提交后的状态和结果；导入结果还含 `imported`，以及适用的 `disabled/missing_parameters/fps`。读取、拟合、重建和提交报告进度；拟合静置及逐帧求解支持取消，提交前取消或状态冲突保留原工程，提交后迟到取消或界面刷新异常保留成功结果。断线不停止任务，原请求重试取回同一任务。拟合支持原子批量并读取前序候选；文件导入不支持批量。已达到目标倍率的再次拟合不创建历史节点，完全没有输出响应的组仍报错。
- 先为输出参数制作运动端点，再接物理。静态姿态拼图不包含时间推进；用 `physics_simulate` 以阶跃输入检查幅度、过冲与稳定时间，整体动作用 `view_sample_motion`（其原生采样环境需可用）。

## View 与空间映射

View 从模型数据渲染 PNG，不依赖桌面截图。`canvas_rect` 给出画布矩形，`focus_layers` 围绕对象取景；输出像素大小和模型画布尺寸是两个概念。

`view_render_layer/view_render_context/view_render_model/view_render_poses/view_check_coverage` 各读取一次捕获的工程版本。多姿态的每张图共用该模型和可见图层，后续编辑、重开或切换工程不会混入结果，也不会使已经捕获的查询失效。PNG、空间映射及 revision 保持一致，图片和空间引用保存在捕获时的工程中。

- `poses` 在同一版本、同一画布矩形内比较 1–9 个姿态，返回一张带标签拼图。总尺寸预算作用于整张图。
- 对比姿态在后台从捕获的已提交版本渲染，不读取、也不修改作者姿态与 GUI 参数滑块；不要用 `preview_set` 切换姿态来出对比图，它会改变用户的作者姿态并推进 `state`。
- 请求中未给出的参数按**参数默认值**渲染，而不是用户当前的作者姿态。要以当前姿态为基准，先用 `workspace_inspect scope=preview` 读取已提交的姿态，放入共享的 `parameters`，再在 `poses` 中只写差异。
- 省略 `include_layer_ids` 时使用当前活动画布的局部显隐：用户隐藏的图层、被隐藏变形器下的图层以及 solo 之外的图层都不会出现在图中。需要与用户画布无关的稳定结果时，显式传入图层 ID（可从 `workspace_inspect scope=layers` 取得）。
- `view_compare_history` 比较历史版本；`view_sample_motion` 按时间采样；`view_check_coverage` 只测指定矩形和指定图层的 Alpha 覆盖。
- 使用返回的像素↔画布映射定位；多姿态整张拼图不能直接作为单张素材的空间参考。
- Alpha 覆盖、网格诊断和文件成功写出都不是美术质量分数，也不能证明未采样姿态正常。

`view_sample_motion` 返回只读任务句柄，也要求 `request_id/project_id/state`。`frames` 为 2–32 个严格帧对象（`time/parameters`），时间从 0 严格递增，最长 10 秒；参数省略时沿用此前值。`samples` 为动作时长内的 1–9 个时间点，`fps` 为 15–120（默认 60），结果时间按采样帧率向下量化。任务启动前捕获模型、可见图层和资源目标；后续修改、重开或 GUI 动画不会混入采样。原生 Cubism 求值、逐图渲染和拼图报告进度并支持取消，需已安装可选原生运行时。

用 `job_get/job_wait` 读取终态诊断与 PNG，重复读取返回同一图片；完成结果含 `project_id/state/revision`，已有拼图 `revisionId` 也指向同一捕获版本。原生采样使用临时模型，不更改 GUI 的实时动画和物理状态；取消排队任务不会执行，帧循环取消后释放模型与临时文件。该只读操作不支持文档批量。历史对比仍是即时查询，但也使用同一次捕获的历史树，工程重开不替换它的对比依据。

## 素材与 Layout

工程内素材库与"先摆放、再生成"流程，设计与边界见 MATERIAL_LAYOUT_WORKSPACE.md。文档操作都可作为 `workspace_apply_edits` 成员；单独调用时返回进程任务句柄，`job_wait/job_get` 的 `data.result` 与批量结果相同（`state/history_node_id/edit_count/changed`），新素材以 `material:<id>`、新图层以 `layer:<id>` 出现在 `changed` 中。

| 工具 | 主要参数 | 说明 |
| --- | --- | --- |
| `project_create` | `width`、`height`，可选 `discard_unsaved` | 新建未生成的空工程 |
| `project_import_layout` | `path`（清单 `.json` 或含清单的 `.zip` 的绝对路径），可选 `discard_unsaved` | 按 [Layout 清单](../spec/LAYOUT_MANIFEST.md) 新建未生成的工程：图片保留原像素铺在 `rect` 上，图层保持清单的上下顺序、组、标签、差分、可见性与不透明度，同时登记为素材并关联；结果同 `project_create` |
| `material_import` | `state`、`paths`（1–64 个绝对路径），可选 `folder_id`、`as_reference`、`reference_under`（与 `as_reference` 同用，放在模型之后，同一次历史编辑） | 读取图片（PNG/BMP/TIFF/WebP/JPEG）、PSD（图层组成为子文件夹，每层记下位置）、CMO3 的各 ArtMesh 图片（与 `project_import_cmo3` 得到的图层像素相同）、SVG（按自身尺寸栅格化）、Layout 清单或含清单的 zip（组成为子文件夹，每层以 `rect` 为默认位置并带上标签）或文件夹（保留嵌套结构，子文件夹成为素材文件夹，跳过隐藏项与其中的清单、zip），作为一个历史节点加入素材库；`as_reference=true` 时第一项同时设为参考图；每张图不超过 16MP |
| `material_add` | `state`、`staging`，可选 `folder_id`、`as_reference`、`reference_under` | `material_import` 读取后实际提交的成员；`staging` 为进程内暂存的内容摘要，一般不直接调用 |
| `material_list` | 可选 `folder_id`、`recursive`、`query`、`kind`、`unused`、`offset`、`limit`（≤256） | 列出文件夹与条目；`query` 匹配名称和标签（含文件夹标签），`references` 为使用它的图层数；读自 PSD / CMO3 的文件夹带 `origin` 文件名 |
| `material_get` | `id`，可选 `include_svg` | 条目或文件夹详情；条目返回使用它的 `layers`，SVG 另有 `vector_size`，`include_svg` 时附存储的 SVG 原文 |
| `material_preview` | `id`，可选 `size`（16–4096，默认 512） | 返回条目或文件夹合成的 PNG 图像 |
| `material_folder_create` | `state`、`name`，可选 `parent_id`、`id` | 新建文件夹；`id` 供同批后项引用 |
| `material_move` / `material_rename` | `ids` + `folder_id`（null 为顶层）/ `id` + `name` | 整理；文件夹不能移入自身 |
| `material_delete` | `ids` | 删除条目与文件夹（含其中全部内容）；仍被未删除图层使用时拒绝并列出图层 |
| `material_tag` | `ids`，`set` 或 `add`/`remove` | 条目与文件夹的标签；放置时并入图层标签 |
| `material_set_resolution` | `id`、`width`、`height`（单边 ≤4096） | SVG 的纹理分辨率；使用它的图层画布矩形不变、像素随之替换 |
| `material_paint` | `state`、`id`，以及一笔（`mode` 及其参数）或 `gestures`（1–512 笔，各含 `mode` 及其参数，按顺序作为一次修改）；`mode` 为 `brush/pencil/eraser/bucket/shape/clear`，参数：`points`+`radius`+`hardness`、`point`+`tolerance`、`from`+`to`+`shape`+`stroke_width`+`filled`；可选 `color`（RGBA 字节）、`opacity` | 在条目自身像素坐标（左上为原点）上画一笔，算法与 `paint` 相同；使用它的图层画布矩形不变、像素随之替换，SVG 变为位图 |
| `material_fork` | `state`、`layer_ids`（1–128） | 给与其他图层共用素材的图层各一份自己的副本（素材库中紧随原素材），像素不变；没有素材的图层得到一个。每个图层显示一个素材，它是唯一来源：在共用素材的图层上 `source_paint_*` 与 `paint_session_begin`（`layer_id`）画到素材上，所有使用它的图层同步；其他让图层像素改变的编辑在只有它使用该素材时让素材跟随，否则给它一份副本，关联从不断开。`material_unlink` 为旧名 |
| `material_adopt_layers` | `state` | 为尚无素材的图层各登记一个素材（`Layers` 文件夹，组成为子文件夹）；用于此前的旧工程，新导入与编辑会自己登记 |
| `material_set_pixels` | `state`、`id`、`staging` | 写入素材绘画会话暂存的像素；由 `paint_session_commit` 发起，一般不直接调用 |
| `material_adjust` | `state`、`id`，至少一项：`flip`（`horizontal/vertical`）、`hue`（±180）、`saturation`/`lightness`/`contrast`（±100） | 先翻转再调色，尺寸不变；同步图层与 SVG 规则同上 |
| `material_export_psd` | `state`、`folder_id`、`path`（绝对 `.psd`） | 后台把文件夹写成 PSD：条目按默认位置（无则自左上排开），子文件夹为图层组 |
| `material_export_png` | `state`、`id`、`path`（绝对 `.png`） | 后台把条目自身像素原样写成 PNG（不缩放），例如把参考图特写交给外部工具画成更清晰的部件 |
| `layout_set_reference` | `state`，可选 `id`（默认第一张，没有时新建）、`material_id`（null 移除）、`rect`、`opacity`（0–1，默认 0.5）、`visible`、`rotation`（绕中心顺时针的角度）、`locked`、`under`（垫在模型下）、`points`（关键形点的数组，每个为参数 ID → 值，在任意一个点上显示；`[]` 取消）或单点 `pin` | 参考图：把条目叠在画布上（或垫在模型下）用于摆放与对照。它不是图层，生成、导出与 Rig 都看不到它；新设时不给 `rect` 则等比放大或缩小到画布内并居中，省略的字段保持原值；参考查询与渲染用第一张；`material_list` 返回第一张（`reference`）与全部（`references`） |
| `layout_add_reference` | `state`、`material_id`，其余字段同上 | 再加一张参考图，画在其他参考图之上 |
| `layout_order_reference` | `state`、`id`、`index` | 把参考图移到绘制顺序的 `index`（0 最先画） |
| `reference_set_mode` | `state`、`mode`（`background` / `layer` / `foreground`），`reference_id` 或 `layer_id` 二选一 | 在背景、图层栈和前景之间移动参考，保留素材、画布位置、旋转、不透明度、可见性与固定点。锁定适用于背景和前景的参考图 |
| `reference_set_opacity` | `state`、`opacity`（0–1），`reference_id` 或 `layer_id` 二选一 | 调整参考图或层内参考图的不透明度，生成前后均可；一次命令记录一条历史 |
| `material_crop` | `state`、`id`，`rect`（条目像素）或 `canvas_rect`（画布单位，条目须为参考图或按本画布摆放），可选 `name`、`new_id`、`folder_id` | 无损裁出新条目，新条目记住这些像素在画布上的位置，`layer_place` 不给 `rect` 时正好落回参考图上；保留标签与文件夹 |
| `material_set_placement` | `state`、`id`，`canvas_rect`（null 清除）或 `from`（另一条目） | 设置条目在画布上的默认位置，像素不变；外部从特写生成的高清图取特写的位置，多出的像素即更高的纹理密度 |
| `material_peel` | `state`、`id`（当前图）、`revealed`（同尺寸、去掉部件后的生成图），可选 `region`（同尺寸蒙版，白或不透明处可能是部件）、`threshold`（[低, 高] 色差 0–255，默认 [8, 30]）、`grow`、`core`、`close`（默认 2）、`band`（默认 24）、`color_match`（默认 true）、`keep`（部件上的 `[x, y]` 点，条目像素，1–64 个）、`compare_scale`（1–8，默认 1）、`name`、`part_id`、`base_id` | 剥离一个部件，新建两个放在 `id` 位置的条目：部件（`id` 自身像素，透明度来自两图差异，限制在 `region` 加 `grow` 内，`core` 把收缩后的蒙版强制并入，`keep` 只保留与这些点相连的块，丢掉远处碎点）与其下的图（只在部件区域取 `revealed`，按周围 `band` 像素宽的未改动区域做 Lab 颜色匹配）。部件之外保留原像素，部件叠回即原图；整图色调偏移（各通道差值中位数）不计为差异；生成图是从较小尺寸放大来的时，`compare_scale` 给出放大倍数，在原生成尺寸上比较，放大带来的线条差异不计入。从最前面的部件开始，在新底图上继续剥下一个 |
| `material_draw` | `state`、`id`，可选 `svg`、`edits`、`density`（0.05–16，每画布单位的纹理像素）、`name`、`folder_id` | 以矢量画一个部件或重画：`id` 空闲时新建。SVG 的 `viewBox` 就是部件在画布上的位置（画布单位），路径直接写画布坐标；按 `density` 渲染（省略时沿用条目当前密度，新条目为 1；单边 ≤4096 像素）。除 Skia 能渲染的内容（路径、渐变、裁剪、蒙版、`feGaussianBlur` 等滤镜、不透明度）外，还支持 `<style>` 中的元素、`#id`、`.class` 规则，`var(--name)` 取绘制套件的颜色，路径上的 `data-taper`（从头到尾均匀分布的宽度系数，如 `"0.1 1 0.2"`）把描边变成两头收细的填充线条；混合模式与自定义 CSS 变量不渲染。使用它的图层随之替换像素，原先摆在旧位置的移到新 `viewBox`；`edits` 按元素 `id` 局部修改当前绘制（或同时给出的 `svg`）：`set` 设置属性，null 删除属性，`text` 替换 `<style>` 的文本，例如只改一条路径的 `d` 或一个颜色；不给 `svg` 和 `edits` 时按新 `density` 重新渲染 |
| `layout_set_drawing_kit` | `state`，可选 `colors`（名称 → `#rgb`/`#rrggbb`，合并，null 删除）、`styles`（类规则样式表）、`defs`（SVG 定义：渐变、滤镜） | 所有绘制共用的颜色、类规则与定义；`styles`、`defs` 整体替换，绘制自身同名的规则与 id 优先。所有矢量条目按原分辨率重新渲染，变化的同步到图层；会让某个绘制缺少颜色时拒绝 |
| `reference_sample` | `points`（≤256 个 [x, y]）、`radius`（画布单位，取均值）、`rect`、`colors`（1–16，默认 6）至少给一项 | 读参考图颜色：各点的颜色与 alpha；`rect` 内不透明像素的主色（按明度从暗到亮，附占比），用来定套件颜色 |
| `reference_trace` | `seed`（[x, y]），可选 `tolerance`（Lab 距离，默认 12）、`compare`（`seed`/`neighbor`）、`simplify`（画布单位，默认 0.6） | 魔棒：从种子扩展到与种子颜色（`neighbor` 为与相邻像素，可越过柔和的阴影直到线条）相近的不透明像素，返回外轮廓的简化多边形 `polygon` 与经过它的平滑闭合路径 `path`（画布坐标，可直接作绘制的起稿），以及面积、包围盒、平均色、内部孔洞数；`touches_edge` 表示漫到了参考图边缘；`holes`（0–16）另返回最大的若干个孔洞轮廓 `hole_outlines`——从背景取时即人物剪影（人物碰到图像边缘时剪影在外轮廓里） |
| `reference_snap` | `points`（1–256），可选 `radius`（画布单位，默认 4） | 把点吸到 `radius` 内最近一条线的中心（取明显比周围暗的像素中最近的，再取其附近最暗处）；附近没有线条的点保持不动、`snapped` 为 false |
| `layer_place` | `state`、`material_id`，可选 `rect`（单个条目）、`at`（[x, y] 中心）、`layer_id`（单个条目的新图层 ID）、`reference`（`true` / `false` 全部放置为参考或模型图层，省略按各条目的标记） | 放置条目或整个文件夹为新源图层，画在已有图层之上；默认 PSD 位置（PSD 画布居中映射到工程画布，超出时等比缩小，尺寸相同时原位），否则 1 素材像素 = 1 画布单位并缩入画布；像素不重采样 |
| `layer_tag` | `state`、`layer_ids`（1–128），`set` 或 `add`/`remove` | 语义标签：部位词与 `left/right` 决定分类（如 `{hair, front}`、`{eye, iris, left}`），其余为用户标签；已生成图层的分类变化等待 `rig_generate` |
| `layer_set_variant` | `state`、`layer_id`、`variant`（`none/toggle/switch`），可选 `parameter`、`switch_id` | 差分属性，保留标签 |
| `layer_mark_reference` | `state`、`layer_ids`（1–128）、`reference` | 设为参考图层（`true`）或恢复为模型图层（`false`）：参考图层留在画布与上下顺序里，但不被生成读取，Rig 与导出都不含它；只接受未生成、待生成与参考图层，已生成图层返回错误；恢复的图层在已生成工程里等待 `rig_generate`。`workspace_inspect scope=generation` 的 `reference_layers` 列出它们 |
| `layer_pin_reference` | `state`、`layer_ids`，`points`（关键形点数组）或单点 `pin` | 把参考图层固定到关键形点：每个点为参数 ID → 值（各在参数范围内，最多 16 个参数），参考在任意一个点上显示（每个参数相差不超过范围的 0.5%），其余姿态隐藏；`[]`、`{}` 或 null 取消。替换原有的点 |
| `reference_place_grid` | `state`、`material_id`、`x_parameter`，可选 `y_parameter`、`x_values`、`y_values`、`columns`、`rows`、`pixel_rect`、`rect`、`id_prefix` | 把一张按关键形网格画成的参考图（如 3×3 的头部角度）均分成格，每格裁成素材并放置为参考图层，固定到对应关键形：列按 `x_values` 从左到右，行按 `y_values` 从上到下，与 `view_render_pad` 的排列相同。值省略时取参数的关键形值（y 从大到小，同 2D pad），此时数量须与 `columns`/`rows` 一致；无 `y_parameter` 时为单行。`pixel_rect` 为网格在图中的像素范围（默认整张），`rect` 为每格在画布上的位置（默认每格等比放入画布并居中）。图层与素材 ID 为 `<id_prefix>_<行>_<列>`。一个历史节点 |
| `material_mark_reference` | `state`、`ids`（条目或文件夹，1–1024）、`reference` | 条目（文件夹则为其中全部条目）在 `layer_place` 未指定时是否放置为参考图层 |
| `layer_reorder` | `state`、`layer_ids`（1–128）、`to`（`front/back/forward/backward/above/below`），`above/below` 需 `target` | 调整上下顺序（即基础绘制顺序）：移到最前或最后、越过一个未移动图层、或移到 `target` 正上方或正下方，被移动的图层之间保持原先后。只接受生成器未读过的图层（未生成工程的图层、待生成图层）；已生成图层返回错误，其描画顺序用 `layer_draw_order` 调整 |
| `rig_generate` | `state`，可选 `refresh_geometry`、`preset_group` | 生成或重新生成：未生成工程按当前全部图层构建；已生成工程并入上次生成后放置的图层与等待的分类，按三方合并保留用户编辑，未能干净迁移的内容见 `quality.regeneration`。`refresh_geometry` 列出按当前像素重建网格的已生成图层，省略为全部替换过图片的图层，`[]` 全部保留  显式栈只对未绑定素材添加所选组，默认 `modern-standard`，`none` 不添加。|

未生成工程、空画布与待生成图层都使用普通编辑工作区，支持网格、变形器、参数、层级、旋转和纹理编辑，导出包含当前模型。`rig_generate` 按标签在已有网格上生成绑定与参数，保持网格拓扑；`refresh_geometry` 显式刷新时除外。导入 PSD 的新工程同样把每个图层登记为素材并关联。

一个典型流程：`project_create` → `material_import` → `material_list` → 若干 `layer_place`（或放置整个 PSD 文件夹）→ `layer_tag` → `layer_reorder` → `rig_generate` → 作者编辑 → 再 `layer_place` → `rig_generate`。外部工具已经拆好部件时，写出 Layout 清单，用 `project_import_layout` 一步得到摆好的未生成工程，检查后 `rig_generate`。

`view_render_model` 把参考图层（`layer_mark_reference`）垫在模型之下画出（`reference.mode` 为 `difference` 时只比较模型）。`view_render_model` 另有 `grid`（每隔若干画布单位画带坐标标注的网格线，过密时按 ×2、×5、×10… 放宽，结果的 `gridStep` 为实际间距）与 `outline_material_ids`（把有画布位置的条目——绘制与裁出的特写——的不透明边缘按各自颜色描在视图上，附 id），用来读取坐标、对照绘制与参考图。只看参考图时给 `include_layer_ids: []` 与 `reference: {mode: under, opacity: 1}`。

`view_render_pad` 把模型在一组关键形上的样子拼成一张带标注的图集，一次看完整个 2D pad：列为 `x_parameter` 在 `x_values` 上从左到右，行为 `y_parameter` 在 `y_values` 上从上到下；值省略时取参数的关键形值（y 从大到小），属于 2D pad 的参数未给 `y_parameter` 时自动带上搭档。`columns` / `rows`（`[起, 止]`，含两端，为上述值的下标）截取任意子矩形，例如 5×3 的 pad 取 `columns: [1, 3]`、`rows: [0, 1]`。`show` 决定每格内容：`model`（只有模型）、`reference`（该关键形显示的参考图层——固定在此或未固定的）、`under` / `over`（参考垫在模型下，或按 `reference_opacity` 叠在上面）、`difference`（一致处为黑，每格给出 0–1 的 `difference`）、`side_by_side`（模型 | 参考）。结果的每格 `imageRect` `[x,y,width,height]` 映射到 `canvasRect`，并列出所示参考图层；最多 64 格，`target_long_edge` / `max_bytes` 约束整张图。外部按同样顺序画好的网格参考图可用 `reference_place_grid` 读回为固定的参考。

按参考图绘制部件的流程：`layout_set_reference` → `reference_sample` 取色，`layout_set_drawing_kit` 定颜色与线条类 → 带 `grid` 的 `view_render_model` 放大看部件，`reference_trace` 取轮廓、`reference_snap` 校正线条上的点 → `material_draw`（被遮挡部分按形体画完整，原画的缺陷不照描）→ `outline_material_ids` 或放置后用 `reference` 对照 → 反复修改 → `layer_place`、`layer_tag` → `rig_generate` → `view_render_poses` 检查转动时露出的部分。

按参考图拆件的流程：`material_import` 参考图 → `layout_set_reference` → `material_crop`（`canvas_rect`）截取特写 → `material_export_png` → 外部放大或重绘 → `material_import` → `material_set_placement`（`from` 特写）→ 逐层：外部生成去掉最前部件的图 → `material_peel` → 在新底图上继续 → `layer_place`→ `view_render_model` 的 `reference`（`difference` 看对齐，`referenceDifference` 为平均差值）与 `density`（纹理密度热力图，`texelDensity` 列出各图层每画布单位的纹理像素）检查 → `layer_set_canvas_rect` / `layer_transform` 微调 → `layer_tag` → `rig_generate` → `view_render_poses` 检查动作。

## 素材工作流（asset_*）

`asset_prepare_reference / asset_import_png / asset_register / asset_reprocess` 返回进程任务句柄，均要求 `request_id/project_id/state`。从 `job_wait/job_get` 的 `data.result` 读取业务结果及提交后的 `state/project_id/history_node_id`；参考图、配准预览及重处理图片可重复获取。断线或取消等待不停止任务，原请求重试取得同一任务。准备失败、提交前取消或状态冲突不发布素材；CAS 后的迟到取消保留 completed 和实际结果。

四项写入共用独立应用层素材会话：先准备私有候选，再在辅助 CAS 内发布不可变文件及素材清单。实际新增素材使旧 state 失效，但不改变 Rig revision 或追加历史；重复导入同一内容及映射属于无变化。检查和试拼使用捕获的文档与素材清单，不读取 GUI 草稿或后来配准。保存只复制捕获时属于工程的素材（`workspace.json` 的 `assetCatalog`）；PNG 导入在分配像素内存前检查 16 兆像素上限。

普通图片使用 `material_import → layer_place`。需要旧参考包的坐标配准或前景去底时，继续使用 `reference → import → register → preview → add`，必要时 `place → finalize`。`layer_add_from_asset` 把落位后的栅格和图层关联一起写入素材库 `Layers` 的对应分组。相同资产的同名、同组、同位置、同像素和同默认属性的落位共用条目；裁剪或其他落位差异可形成单独条目。未落位的 PNG 和配准仍由旧素材清单保存，已保存的旧素材 ID 和关联也照常读回。旧工程中未关联素材的图层可用 `material_adopt_layers` 补齐，或在素材面板选择「登记到素材库」。

`project_create_artwork` 可从放置素材后台创建新工程，切换时默认拒绝未保存修改；`source_split_polygon` 按画布多边形拆成内部和余部，`source_split_components` 按当前网格的连通块分配现有像素；两者不会补画被遮挡内容。

`source_get_components` 是只读查询，传 `layer_id`，返回捕获时的 `project_id/state/revision`、`can_split/count` 与组件中心 `canvas_x/canvas_y`。组件按源图 Y、再 X 排序；使用该顺序给 `source_split_components` 的 `names` 命名，可选同长度的 `sides` 与唯一 `piece_ids`。名称去除首尾空格后须非空且唯一，数量必须匹配当前组件；省略侧别或使用 `none` 继承原层。组件检测使用查询捕获的当前网格；后续修改不改变旧查询结果，提交须携带该捕获状态。

`source_split_polygon/source_split_components` 要求 `request_id/project_id/state`，返回后台任务句柄；`job_get/job_wait` 的 `result` 保留新状态、历史节点与新源图 `layers` ID。多边形要求 3–32 个画布顶点和两个 `names`（内部、余部），两侧都须有可见像素；可选两个唯一 `piece_ids`。指定新 ID 后可在同一原子批量的后续成员中引用它们，批量 `changed` 同时包含新源图的 `layer:<id>` 句柄和生成对象句柄。准备/重建可取消，提交前冲突或失败保留原文档；提交后的迟到取消或刷新异常保留完整成功终态，原请求取回同一任务。

部件取代原源图层：原图层离开源图（不进入 `deletedLayerIds`），部件成为普通源图层并继承分类、父级、可见性、逐层网格及绘制顺序覆盖。拆分是一次再生成：部件在原图层的位置参与生成，原图层上用户的关键形、通道、混合形、路径、顶点权重与 Glue 经三方合并带到部件上（摆动与模拟生成的轴除外），之后的脸部设置、站姿、骨架与分类变化同样到达部件；模拟的目标、烘焙偏移与连接角色迁移到部件。日志在拆分的 `art_primitive` 记录之后写一个固化点，记录本身不再重放。纹理集与导出不再包含原图层；`layer_restore`（包括省略 `layer_ids` 的恢复全部）不能带回它，只有撤销/历史切换回到拆分前。之后引用原图层或原网格 ID 的请求失败，错误信息列出取代它的部件 ID；`source_get_components` 同样。部件可以再拆分。导入 CMO3 模型仍按旧规则软删除原图层。记录格式见[文档层](../spec/DOCUMENT_LAYER.md#拆分物化画元记录-art_primitive)。普通、拆分、新建及导入 CMO3 网格在单层/全局网格更新及重置时通过有序替换保留绑定和已有模拟偏移，包含已删除网格的恢复；多边形拆分产生的新切点与边界顶点副本以方向 Glue 跟随拥有该原顶点的部件，切口两侧保持贴合。已删除、遮罩（剪切）、带通道遮罩或非普通混合的源图不能拆分。组件查询使用实际纹理地址，支持源图补边、旋转和缩放，已编辑的普通目标可以返回 `can_split:true`。GUI 网格连通块拆分对话框调用同一应用命令，保留检测时状态，多层决策一次用户历史提交；多边形操作目前是 MCP 入口，不能据此声称 GUI 有套索拆分菜单。

`rig_update_generation` 用本程序的生成器重新生成 Rig（对应 GUI 的 **模型 → 更新生成结果**）。日志带固化点的工程保留写下固化点时生成器的输出，升级程序后不会自动改变；此操作取固化点保存的生成快照、本程序现在为同样输入生成的结果与当前作者态 Rig 三方合并：用户没改过的对象跟随新输出，用户的修改保留，未能干净迁移的内容列在 `issues`（同样进入 `workspace_inspect` 的 `quality.regeneration`），结果作为新的固化点追加到日志末尾。日志中较早的再生成固化点若由本程序合并会得出不同的结构（父级、顶点数、关键形轴或混合形不同），先按本程序重新合并，并把修正经三方合并带到之后的固化点与当前作者态 Rig 上（问题 `remerged`，`target` 为 `journal:<序号>`，`detail` 列出结构不同的对象），之后的编辑保留。请求只需 `request_id/project_id/state`，返回后台任务句柄，也是原子批量成员。任务 `result` 为 `state/project_id/history_node_id/revision/applied`、`updated` 与 `issues`（每项 `{kind, target, detail?}`）；生成结果相同且每次合并都一致时 `updated:false`，不追加历史节点。没有固化点的工程每次构建本就由本程序生成，导入 CMO3 的模型没有生成结果，均无需更新（后者拒绝）。

`source_split_depth` 对应 GUI 的深度拆分菜单、多选和对话框。传当前网格的原始 `source_id` 和非空、唯一的 `middle_ids`（不带 `mesh:` 前缀，且不包含 source）；可选 `names` 为后层、前层的两个非空唯一名称，可选 `front_layer_id/front_mesh_id/back_layer_id/back_mesh_id/glue_id` 指定新 ID。它用后层、前层两个新图层和网格取代源网格及其图层，两层都带原像素、可独立绘画，中间网格位于两层之间；结果的 `layers` 依次为前层、后层。两层取得源网格当前的父级、几何、通道关键形、混合形、路径和顶点权重；后层接替源网格的 Glue、遮罩和模拟目标，方向 Glue 让前层跟随后层。两层采用固定绘制顺序，替换原绘制顺序动画。嘴部及派生嘴唇只复制所选网格，不生成额外嘴唇；前层擦空也保留拓扑。导入 CMO3 模型沿用旧记录：保留源网格及其图层，在其上复制出前层与方向 Glue（不新建后层）。

单项同样要求 `request_id/project_id/state`，任务终态的 `layers` 为新图层 ID（导入 CMO3 模型只有新前层）。可指定唯一的 `front_layer_id/front_mesh_id/back_layer_id/back_mesh_id/glue_id`，供同一原子批量后续成员绘画或编辑新对象；批量 `changed` 返回 `layer:<id>/mesh:<id>/glue:<id>`。GUI 保留菜单或对话框打开时的状态，辅助数据修改也会使旧确认失效。准备可取消，提交后保留精确终态；历史重放、保存重开和 CMO3 读回保留运动及 Glue 连接权重。它复制现有内容，隐藏部分仍需绘画补充。

已有 PSD 使用 `project_import_psd` 从本地绝对路径打开。`source_paint_brush / source_paint_pencil / source_paint_eraser / source_paint_bucket / source_paint_shape / source_paint_clear` 六种绘画返回进程任务句柄，通过 `job_wait/job_get` 获取 `data.result` 中的提交状态、历史节点及生成句柄。能力详情标注 `job_backed:true`、`batchable:true` 并提供 `job_result_schema`。画笔、橡皮、油漆桶和形状使用 UI 的栅格算法；点、半径与线宽都是画布单位，落在图层自身的栅格上：栅格密度（栅格像素 / 画布单位，见[逐层尺寸](../spec/DOCUMENT_LAYER.md#逐层尺寸)）为 1 的图层与此前相同，在 32 单位矩形上保存 1024² 栅格的图层，半径 2 的笔刷在栅格上画出半径 64 像素的笔触，提交后栅格保持原分辨率，不缩回画布分辨率。画到矩形之外时矩形按同一密度扩展，裁剪到不透明像素时密度不变；完全擦空的图层按画布分辨率留一个透明像素。私有草稿同样以图层栅格为底：`paint_session_begin` 等结果的 `width/height` 是草稿栅格像素，`canvas_rect` 为它覆盖的画布矩形 `[left, top, width, height]`，取色按画布像素中心读取栅格；草稿超过 16MP 时缩小矩形周围可绘画的边距。默认 `rebuild_mesh:false` 保留已有网格及全部绑定，并按图层网格裁切：落在网格上的像素留在图层（关联素材的图层写入素材，所有关联图层同步），落在网格外的像素拆成紧邻其上的新图层（名为原名加 `+`，自带网格，挂在同一父级与部件下，并作为新素材放在原图层素材所在文件夹、与之关联），网格外的擦除不生效；尚无网格的图层不裁切。需要图层自身网格覆盖新区域时传 `rebuild_mesh:true`，图层按全部像素扩展并迁移关键形、混合形、路径、顶点组及 Glue。两种方式都是一次提交一个历史节点。已有关键形、Warp 或 Glue 不再阻止绘画。`clear` 或擦除全部像素保留图层与绑定，最后一层也可清空再重画；删除图层使用 `layer_soft_delete`。深度拆分前层始终保留拓扑。普通已编辑图层、深度前后层及导入 CMO3 的删除/恢复先重放编辑再过滤活动对象，保留恢复所需的 ID、关键形和绑定；删除期间修改网格设置仍保存隐藏网格的重绑结果。旧工程首次实际删除或恢复会在新候选固定身份和生成基线，避免现有编辑因图层恢复而改指其他网格；旧历史节点不被改写。`layer_mesh_update` 修改单层网格参数，重置后继承全局值。

普通透明图层首次绘制可见像素时自动创建网格，无须先传 `rebuild_mesh:true`。嘴部首次绘画也创建派生嘴唇及其生成关键形。单项和批量任务完成结果的 `changed` 包含新对象的 `mesh:<id>` 等句柄，可继续编辑；相同请求重试取回同一任务，不重复创建或追加历史。完全擦空即使传入重建标志也保留网格及绑定。

生成嘴唇跟随显式重建或首次创建时保存的轮廓和颜色，后续保留网格绘画不重新生成派生贴图。GUI 冻结像素与 MCP 手势通过独立 `WorkspaceRasterCommands` 共用文档候选、重建及状态检查；创建数据进入有序日志，保存重开和导出重新解析当前贴图。准备过程中报告进度并检查取消，提交前取消保留原像素和历史；成功提交后的迟到取消或刷新失败仍保留完整完成结果。断线或取消等待不会停止任务。新网格的单层设置更新同样写入文档，保留 ID、重绑路径及权重。

`layer_delete` 与 `layer_restore` 都返回进程任务，支持原子批量；通过 `job_wait/job_get` 的 `result` 读取实际状态、历史节点和受影响图层。`layer_delete` 真正删除图层：像素离开工程，它的网格经日志记录 `layer_delete` 离开作者态 Rig，连同引用它们的遮罩、Glue、路径和权重；生成器读取的图层同时离开生成输入，随后的再生成不再为它生成网格，也不再影响任何框架。之前的历史节点保留它，`history_checkout` 即撤销。最后一个图层不能删除。嘴唇条带、旧版左右半边等不是独立源图层的行仍按旧方式隐藏。`layer_restore` 只恢复旧版本软删除的图层：可传 1–256 个唯一 `layer_ids`，省略时恢复全部（被拆分取代的原图层不在其中，指定它会报错并列出部件）；无删除内容时属于无变化，不追加历史。

全局网格单位使用 `settings_update` 的 `meshUnits`：`DOCUMENT` 以文档长边 2048 像素为参照，同一图像放大后使用相同密度；`PIXELS` 使用源像素长度。两种模式的单层参数仍表示所选单位内的长度。旧 v1 设置存在 `meshSpacing` 而没有单位时沿用 `PIXELS`，避免重开改变旧网格；新设置、生成基线与导出保存实际单位。GUI 单位开关和公开修改使用同一候选重生与拓扑迁移。`meshTrace` 决定轮廓读什么：`TEXTURE`（新工程默认）读图层自身像素，按最大 alpha 缩减到至多网格单位 4 倍细的分辨率，细于画布像素的笔画也留在网格内，顶点间距不变；`CANVAS` 读缩放到画布分辨率的视图。没有该字段的已有设置按 `CANVAS` 读取，`CANVAS` 也不写出该字段，旧工程的设置文本与网格不变。`meshWrap`（0–64 网格单位，默认 0）为包裹拓扑：描轮廓前闭合窄于该值的缝隙与凹口，睫毛、发梢等细小凸起共用一个包络，所有绘制像素仍在网格内；`layer_mesh` 的 `changes.wrap` 按图层覆盖，`inspect` 的图层网格设置返回实际 `wrap`。值为 0 时不写出字段，没有字段的设置读作 0。详见网格拓扑。

`import` 接受已有本地 PNG 绝对路径或图像字节；不要让模型逐字生成 Base64。省略 `solid_background` 保留原生 Alpha；需要去底时显式给出真实纯色。棋盘格截图不是透明素材。

`register` 可使用画框、对应锚点或绝对变换；锚点的目标位置是画布坐标，生成图坐标是原始完整 PNG 像素。镜像、非等比拉伸须明确声明。分辨率提高不应自动扩大模型中的占地。

先试拼并检查父级、绘制顺序、遮罩和运动余量，再正式加入或删除替代层。已经有独立绑定、关键形或完成定位的素材可能拒绝整体重定位，以实际错误和 Schema 为准。

## 相关实现

- [公开 Schema 与适配](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceAuthoringOperations.kt)
- [素材工具](../../../src/main/kotlin/io/github/psd2live/application/WorkspaceAssetCommands.kt)
- [路径工具](../../../src/main/kotlin/io/github/psd2live/application/WorkspacePathEdits.kt)
- [工程存储](../../../src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)

本页记录接口，不据此升级[能力实测](../STATUS.md)的评价。完整效果仍需实际模型、宿主与任务样本验证。

### 眼部结构纠正

`module_catalog` 的 `eye_structure` 返回眼部组件及 `sourceStamp`。通过 `settings` 的 `changes.rig.eyeParts`，按图层 ID 和组件 ID 设置 `side`（left/right）、`region`（upper/lower）、`primitive`（line/tuft/side/skin/auto）、`contacts` 或 `path`。首次设置组件时需要 `sourceStamp`；坐标为以眼宽归一、向脸下方为正的眼局部坐标。组件或图层为 null 时重置；不匹配原画摘要的覆盖保留但不生效。该编辑进入正常设置历史并随工程保存。

### 完整预设切换与衣物模拟

`modifier_catalog.baselines` 返回偏好库中的可切换预设 ID，包含内置与用户预设。`modifier_switch` 接收 `state` 和 `group`，整体替换当前预设并保留普通作者内容；走隔离候选、CAS 和单历史节点。旧版／新版是修改器组配置，直接创建实例并由同一栈求值，不执行旧工程生成和转换。生成内容覆盖或已固化能力不能安全迁移时拒绝切换。

`modifier_plan` 的 `type: "simulation"` 可配合 `preset: "clothing" | "front_hair" | "back_hair"`，调用原识别和自动权重流程。返回的模拟配置含 `automatic_weights`，权重随实例求值，作者已有同名权重优先。确认添加时后台烘焙并产生绑定及物理；计划本身不烘焙。旧 `groups` 和 `modifier_add_group` 保留追加语义以兼容已有客户端。

预设库的可切换条目由 `modifier_catalog.presets` 返回（`id`、`name`、可空的 `name_key`），`modifier_switch.group` 使用其中的 ID，包含用户保存和导入的 JSON 预设。`modifier_organize` 接收 `state` 和完整 `nodes` 数组；每个节点有 `id`、可空的 `parent`、可空的 `name`，有名称即文件夹，无名称即引用修改器实例。组织布局随文档事务保存，不改变执行顺序；实际重排仍使用 `modifier_move`。`modifier_stack.organization` 返回布局。

### 算法插件管理

`plugin_list`、`plugin_inspect`、`plugin_install`、`plugin_enable`、`plugin_disable`、`plugin_uninstall` 不要求已打开工程。除列表外返回后台任务。安装来源、版本固定和请求格式见[算法插件](../guide/ALGORITHM_PLUGINS.md)。

`plugin_dev_export` 将已封存的 `artifact_id` 写到绝对 `path`，返回可交给 `plugin_install` 的 ZIP 路径与固定包引用。后台任务接收现有目录中的新文件路径。详见[分享开发构建](../guide/ALGORITHM_PLUGINS.md#分享开发构建)。

插件描述中每项算法的 `context_version` 表示支持的上下文版本，`provides` 列出提供的能力别名；`requires` 仍表示执行前置项。
