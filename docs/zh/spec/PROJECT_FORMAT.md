<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/PROJECT_FORMAT.md) · [한국어](../../ko/spec/PROJECT_FORMAT.md) · [日本語](../../ja/spec/PROJECT_FORMAT.md)

# 工程格式 v2

[文档目录](../../README.md) · [文档层](DOCUMENT_LAYER.md) · [MCP 契约](../agent/MCP_AUTHORING.md)

`.psd2live` 是未加密 ZIP 归档，JSON 采用 UTF-8，栅格资源采用 PNG。保存后的工程包含继续编辑所需的全部源素材与分支历史，不依赖外部原 PSD 路径。导出报告 `.psd2live.json` 不是工程归档。

## ZIP 编码与确定性

- **压缩策略**：PNG（`assets/`、`images/`）与 CMO3 源文件本身已压缩，按 `STORED` 写入；1 MiB 以上的其他非 JSON 文件（如源 PSD）先抽样测试，压缩后不足原大小一半才 DEFLATE，否则 `STORED`；JSON 等其余条目常规 DEFLATE。
- **确定性布局**：条目按名称排序，修改时间统一写 `1980-01-01`，`manifest.json` 固定为最后一个条目；超出经典 ZIP 上限时写 ZIP64。读取端接受任意压缩方式与条目顺序；清单哈希始终针对解压后字节计算。
- **原子保存**：捕获不可变状态后写入同目录临时文件、校验清单与 CRC/长度，再原子替换目标；失败时保留原文件。

## 保存状态与未保存边界

| 变化类型 | 是否标记未保存（`*`） |
| --- | --- |
| 源图、模型编辑、生成/导出设置、输出目录、历史切换 | 是 |
| 参数姿态与锁定、快照、历史注释、时间轴辅助、画布图层/变形器可见性、素材与任务记录 | 是 |
| 工作区增删/重命名/重排、画布开关 | 是 |
| 选择与悬停、搜索、镜头、焦点、编辑/预览模式、布局、面板展开与显示选项 | 否（手动保存时一并记录可恢复界面状态） |
| 播放状态、跟踪开关、实时预览帧、观察日志 | 否 |

## 归档布局（v2）

每个历史修订按内容寻址拆分为独立文档节点，未变化部分跨修订共享，节点各自带 schema 版本：

| 路径 | 内容 |
| --- | --- |
| `manifest.json` | 格式名、版本 `2`、工程 UUID、全部载荷的 SHA-256 清单 |
| `source/original.psd` 或 `original.cmo3` | 原始导入源文件（图片创建工程由根历史源图生成 PSD） |
| `history/HEAD.json` | 当前节点与节点顺序 |
| `history/nodes/` | 不可变父链节点与元数据 |
| `history/revisions/<key>.json` | 修订索引：`{schema, nodes:{类型:哈希}, overrides?, clips?, payloads?, rig?, bakes?}` |
| `document/nodes/<类型>/<sha256>.json` | 文档节点 `{schema, kind, value}`（类型见下） |
| `document/nodes/payload/<sha256>.json` | 512 字符以上的大型日志条目载荷（修订 schema 2+ 的 `payloads` 列出） |
| `document/overrides/<sha256>.json` | 生成结果覆盖 `generated_override` 及日志位置 |
| `document/clips/<sha256>.json` | 动作片段（`motions`）、生成动作设置（`motionPresets`）、动作来源（`motionSources`）、表情（`expressions`）与姿势（`pose`） |
| `document/bakes/<sha256>.bin` | 模拟烘焙结果（打包 JSON `PackedJson`，修订 schema 4 的 `bakes` 列出） |
| `assets/` | 去重 RGBA 栅格（PNG，保留透明像素下的 RGB） |
| `auxiliary/` | 暂存素材（`assets/`）、观察映射（`views/`、`view-images/`）、参考配准（`workflow/`）与任务记录（`tasks.json`） |
| `workspace.json` | 持久 UI 状态、原始来源描述符（`originalSource`）、素材目录清单（`assetCatalog`）与时间轴辅助（`timelineAids`） |
| `images/<hash>.png` | 日志图片 |
| `rig/objects/<sha256>.bin` | Rig 二进制对象（固化点引用的对象及各修订作者态 Rig 对象） |
| `rig/revisions/<revision>.json` | 可选，各修订的作者态 Rig 索引 |
| `cache/head/` | 可选，头部修订的可删除重建缓存（仅加速打开，不参与修订身份） |
| `thumbnail.png` | 可选，开始页预览图（静止姿态，长边 ≤ 256 px，打开时不读取） |

文档节点类型包括：`source`（源图层与组）、`generation-source` / `mesh-source`（生成与网格输入快照，旧版 `placement-source` 读取时忽略）、`layers`（可见性、软删除、分类、父级、网格与纹理覆盖）、`settings`、`rig`（参数、骨架、摆动、模拟、物理、点击区域、修改器栈）、`journal`（作者编辑日志，不含覆盖）、`layout`（用户标签、素材关联、生成状态）、`materials`（素材库，含文件夹与条目）与 `document`（其余顶层字段）。`layout` 与 `materials` 仅在含 Layout 状态时写出。

## 节点与修订 Schema

节点和修订索引只在包含新字段时升级 schema，不含新字段的节点保持原 schema 逐字节不变：

| 级别 | 适用节点 / 索引 | 引入字段 |
| --- | --- | --- |
| 节点 1 | 所有不含下述新字段的节点 | 基础字段 |
| 节点 2 | `source` / 附加源图、`layers`、`settings` | 图层浮点 `rect`、`textureOverrides`、`atlas`、`atlasArrangement` |
| 节点 3 | `source` / 附加源图 | 图层 2×3 仿射变换 `transform: [a, b, c, d, e, f]`（单位变换不写） |
| 节点 4 | `layout` / `materials` | 参考图、参考图层与钉点、绘图、素材画布与参考标记 |
| 节点 5 | `clips` | `expressions`、`pose`、动作片段 `events` |
| 节点 5 | `rig` | `hitAreas`（点击区域列表） |
| 节点 5 | `settings` | `rig.eyeParts`（眼部结构纠正） |
| 节点 6 | `rig` | `modifierStack`（显式有序修改器栈、算法版本、配置、休眠覆盖、输入指纹 `inputFingerprint` 等） |
| 节点 6 | `clips` | 固化动作保留的稳定文件名 `file` |
| 节点 7 | `clips` | 固化动作参数范围 `captured_ranges`（`{min, max, repeat}`） |
| 节点 8 | `clips` | 动作来源记录 `motionSources` |
| 修订 1 | 修订索引 | 无外置载荷 |
| 修订 2 | 修订索引 | 外置日志载荷 `payloads`（日志中以 `{"$payload": "<sha256>"}` 引用） |
| 修订 3 | 修订索引 | 固化点引用的 Rig 对象列表 `rig`（位于 `rig/objects/`） |
| 修订 4 | 修订索引 | 外置模拟烘焙 `bakes`（`rig` 节点中以 `{"$bake": "<sha256>"}` 引用） |

读取端校验支持上限：通用节点 1–4、`settings` 1–5、`rig` 1–6、`clips` 1–8、修订索引 1–4；遇到未知节点类型或更高 schema 时拒绝打开，不静默丢弃数据。

## 固化点、作者态 Rig 与二进制编码

- **固化点（`rig_checkpoint`）**：日志条目 `{op, v:1, authored:{header, frame, deformers, meshes}, issues}` 将作者态 Rig 索引与合并问题持久化到日志中；其引用的对象归档于 `rig/objects/`，属于文档内容（机制见[文档层](DOCUMENT_LAYER.md#固化点与再生成合并)）。
- **作者态 Rig（`rig/revisions/`）**：保存头部、各分支末端与无固化点修订的作者态 Rig 索引（头部含网格到纹理页/图层/中性边界映射、面部参数与绑定键 `binding_key`），通过 `-Dpsd2live.materializedRigs=false` 可关闭读写。导入的 CMO3 模型不写作者态 Rig。
- **二进制对象编码（`RigIrBinary` / `RigIrObjects`）**：每个对象为框架、单个变形器或单个网格的二进制 IR（浮点按原始位保存），按字节 SHA-256 命名共享。
  - 读取兼容自 `RigIrObjects.MIN_VERSION`（4）起的全部版本；
  - 版本 5 起浮点数组按字节平面排列提升 DEFLATE 压缩率；版本 6 加入点击区域；当前最高版本为 **7**（保存动作事件、非参数轨道与逐轨道淡入淡出，不含新增字段的对象仍写版本 6 以保持兼容）。
- **头部缓存（`cache/head/`）**：保存头部修订的骨架烘焙（`skeleton-bake.bin`，上限 64 MB）与清单（按 revision、`Compiler.version`、`ProjectHeadCache.GENERATOR`、语言与 `SkeletonRig.BAKE_VERSION` 校验）。打开时若校验不符则直接丢弃并回退完整构建；`-Dpsd2live.headCache=false` 可关闭。

## 打包 JSON 与核心子结构

- **打包 JSON（`PackedJson`，`document/bakes/<sha256>.bin`）**：用于无损存储模拟烘焙中的大型浮点数组。魔数 `P2LJ`、版本 1、大端整数；长度 ≥ 8 且为规范 float32 文本的数组在 JSON 中替换为 `{"$f32": 序号}`，原始浮点按字节平面附在文本之后。
- **骨骼子结构（`rigEdits.skeleton`）**：当前版本为 **11**（独立于归档版本 2），保存显式 `connected`、`parameterOverride`、`mirror`、`ik`、`symmetryAxisX`、`savedPoses`、`ikTargets` 与按三角形插值的 `manualWeights`。旧版本缺省补默认值。
- **纹理与图集字段**（详见[文档层](DOCUMENT_LAYER.md#逐层尺寸纹理集与绘画)）：
  - 源图层 `rect: [left, top, width, height]`（浮点画布矩形，等于整数边界时不写）；
  - `textureOverrides: {<图层 ID>: {density?, lock?, pin?: {page, x, y}}}`（位于 `layers` 节点）；
  - `atlas: {pageSize, maxPages, padding}` 与 `atlasArrangement: {fitStep, tiles: {<图层 ID>: {page, x, y, rotation?, footprint?}}}`（位于 `settings` 节点）。

## 作者日志与源图快照

有序日志 `rigEdits.authoringJournal` 记录可重放的编辑命令，旧版静态字段按原顺序兼容读取且不改写历史节点：

- **常规与结构命令**：参数创建/更新/删除、独立 Warp 新建（`warp`）、通道与几何关键形编辑（`canvas_geometry` v2 采用稀疏量化增量）均按提交顺序重放。
- **网格创建与替换**：`canvas_mesh_create` 记录原生成输入中不存在的新建网格；`canvas_mesh_rebuild` 记录拓扑替换及插值来源；`mesh_generation_baseline` 记录网格生成基线。
- **拆分与删除**：生成模型上的拆分写 `art_primitive` 并紧跟 `rig_checkpoint`；图层真删除写 `layer_delete` 并预先写入固化点；旧版 `canvas_source_partition` / `canvas_depth_split` 与软删除 `deletedLayerIds`（及 `layer_membership` 标记）仅作兼容读取。
- **附加源图快照**：可选 `generationSource`（冻结的生成输入形状）与 `meshSource`（显式网格重建/唇部轮廓输入）与当前 `source` 共用去重 PNG blob。

## v1 兼容、工作目录与恢复

- **v1 迁移**：仍可无损打开 v1（每修订整份快照位于 `workspace/<projectId>/history/snapshots/`），下次保存自动升级为 v2 并在同目录保留 `<名称>.v1.psd2live` 备份。
- **工作目录优化**：打开 v2 时仅解码头部修订，其余修订按需解码；工作目录 `archive/` 镜像复用已拆分的 v2 节点，`history/journal/` 与 `history/bakes/` 跨修订分块共享日志与烘焙；PNG 通过硬链接复用，避免重复编码。
- **原始来源与恢复**：导入 PSD/CMO3 时将原始字节复制到工作目录 `sources/<sha256>.<格式>` 并在 `workspace.json` 记录 `originalSource`。自动恢复写入 `recovery.json`（schema `version: 1`），记录加载身份、HEAD、持久姿态与任务记录，正常保存或放弃退出后清理。

## 校验边界与入口

- **校验边界**：打开时校验归档版本（1 或 2）、清单、全部文件与节点哈希、schema 上限、载荷/烘焙/Rig 对象引用及 HEAD；拒绝重复条目与路径越界；解包上限为 1,000,000 条目与 64 GiB 实际解压数据。
- **入口**：UI 导入 PSD（`Ctrl+Shift+O`）、打开（`Ctrl+O`）、保存 / 另存为（`Ctrl+S` / `Ctrl+Shift+S`）；MCP 提供 `project_save`、`project_save_as`、`project_open`、`history_checkpoint`、`history_list`、`history_checkout`。

实现：[ProjectArchive](../../../src/main/kotlin/io/github/psd2live/project/ProjectArchive.kt) · [ProjectFormatV2](../../../src/main/kotlin/io/github/psd2live/project/ProjectFormatV2.kt) · [ProjectRepository](../../../src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt) · [WorkspaceStore](../../../src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
