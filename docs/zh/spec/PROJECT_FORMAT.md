<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/PROJECT_FORMAT.md) · [한국어](../../ko/spec/PROJECT_FORMAT.md) · [日本語](../../ja/spec/PROJECT_FORMAT.md)

# 工程格式 v3

[文档目录](../../README.md) · [文档层](DOCUMENT_LAYER.md) · [算法插件协议](ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 契约](../agent/MCP_AUTHORING.md)

`.psd2live` 是未加密的工程容器，保存继续编辑所需的全部源素材、编辑状态、分支历史与轻量内嵌插件，不依赖外部原 PSD 路径。导出报告 `.psd2live.json` 不是工程归档。

## 容器编码与增量保存

- **外层 `STORED` ZIP**：v3 外层 ZIP 全部条目以 `STORED` 方式写入，避免二次压缩并支持 O(1) 随机寻址。条目按名称排序，`manifest.json` 固定为最后一个条目；超出经典 ZIP 上限时自动写 ZIP64。
- **Seekable Zstd Packfile**：对象按内容寻址存储在 `objects/pack/pack-<id>.p2lp`（数据帧）与 `.p2li`（256 桶扇出排序索引）中。数据帧使用 Zstd 压缩，原生库不可用时自动回退纯 JVM Deflate；浮点数组采用 IEEE-754 字节平面重排（`BINARY_FLOAT_JSON`）提升压缩率。
- **增量保存与自动重打包**：原地覆盖已打开的 v3 工程时采用 **Append-Only ZIP（尾部追加写）**，不搬运未改动的大条目（原 PSD、已有 Packfile、`assets/` 等），仅在文件末尾追加增量对象、更新的元数据、新 Central Directory 与 EOCD，并做增量校验；当 Packfile 数量超过 8 个、松散对象占比超过 20%，或尾部追加产生的死空间占比超过 20%（且达到 1 MiB）时自动触发完整重打包整理。
- **原子提交与崩溃恢复**：完整重写/重打包走同目录临时文件 → `fsync` → 全量 SHA-256 校验 → 原子替换；尾部追加写永不覆写已提交字节，并通过同目录回滚日志与 EOCD 尾扫描兜底在异常中断后自动截断恢复至上一完整提交。

## 归档布局（v3）

| 路径 | 内容 |
| --- | --- |
| `manifest.json` | 3 层版本治理清单、工程 UUID、插件引用与全部条目的 SHA-256 校验表 |
| `objects/pack/pack-<id>.p2lp` / `.p2li` | Seekable Zstd Packfile 与排序索引，承载提交、树、文档块、日志分块与烘焙对象 |
| `objects/loose/` | 可选，尚未合并进 Packfile 的松散内容寻址对象 |
| `history/index.p2li` | 预计算的提交拓扑索引，支持仅解码 `HEAD` 的冷启动 |
| `refs/HEAD` | 当前头节点、活动分支与节点顺序 |
| `refs/heads/<分支>` / `refs/tags/<标签>` | Git 兼容分支与标签引用 |
| `refs/reflog.json` | 引用变更记录，供历史回收与恢复使用 |
| `plugins/index.json` | 工程引用的插件清单（含内嵌策略与外部声明式资源引用） |
| `plugins/<sha256>.p2lplugin` | 按 SHA-256 去重的轻量内嵌插件包（单包上限 10 MB，按需惰性读取） |
| `source/original.psd` 或 `original.cmo3` | 原始导入源文件（图片新建工程由根历史源图生成 PSD） |
| `assets/` | 去重 RGBA 栅格（PNG，保留透明像素下的 RGB） |
| `auxiliary/` | 暂存素材、观察映射、参考配准与任务记录 |
| `workspace.json` | 持久 UI 状态、原始来源描述符、素材目录清单与时间轴辅助 |
| `images/<hash>.png` | 日志图片 |
| `rig/objects/<sha256>.bin` | 固化点与作者态 Rig 二进制对象（`RigIrBinary`） |
| `rig/revisions/<revision>.json` | 可选，各修订的作者态 Rig 索引 |
| `cache/head/` | 可选，头部修订的可重建缓存（仅加速打开，不参与修订身份） |
| `thumbnail.png` | 可选，开始页预览图（静止姿态，长边 ≤ 256 px，打开时不读取） |

## 细粒度 Merkle 树与日志分块

每个修订快照在对象库中拆分为内容寻址的 Merkle 树，未改动子树跨提交直接复用：

- **根树**：`document`、`source`（及附加源图）、`layers`、`settings`、`layout`、`materials` 与 `rig`。
- **`rig` 子树**：按领域拆分为 `core`、`importedCmo3`、`modifierStack`（逐实例拆分）、`meshSeeds`（逐层固化的内容寻址基础网格）、`landmarks`（一等 `MetaRigLandmarks` 特征地标）、`physics`、`warps`、`swings`、`interiorEffects`、`keyformSetEdits`、`hitAreas`、`clips`、`simulations`（含外置烘焙 `bakes`）、`journal` 与 `overrides`。
- **日志分块**：作者编辑日志按 64 条目分块存储为 `JOURNAL_CHUNK` 对象，追加编辑不重写历史日志块。
- **会话撤销与轻量里程碑保存**：分离内存中的会话撤销（Session Undo）与持久化里程碑（Milestone）。默认保存仅落盘轻量里程碑并跳过瞬态草稿节点，大幅减小归档体积；需要保留全部会话历史时可在保存设置或工程存储面板中显式开启。
- **四账本存储治理与回收**：归档对象按嵌入插件、已删图层栅格、固化 Rig 对象与 Merkle 内容块四类账本追踪可达性；执行保存整理或回收时自动清理不可达对象，并可通过可停靠的 **工程存储** 工作区面板查看占用明细与一键清理缓存/回收冗余。

## 三层版本治理

`manifest.json` 通过三个独立维度管理向前与向后兼容，避免因局部字段扩展破坏容器格式：

1. **容器版本（`containerVersion` / `minReaderVersion`）**：当前为 `3`，仅在不兼容的容器或 Packfile 布局变更时递增；读取端版本低于 `minReaderVersion` 时拒绝打开并提示升级。
2. **能力声明（`requiredCapabilities` / `optionalCapabilities`）**：
   - `requiredCapabilities`（未知即严格拒绝）：`pack.zstd.v1`、`pack.deflate.v1`、`tree.rig-split.v1`、`journal.chunked.v1`、`encoding.binary-float.v1`。
   - `optionalCapabilities`（未知则安全忽略）：`cache.head.v1`、`index.history.v1`、`refs.git.v1`、`embedded_plugins_v1`。
3. **子树 Schema 注册表（`schemaRegistry`）**：为每个逻辑子树独立维护单调递增整数版本（如 `document`、`source`、`layers`、`settings`、`layout`、`materials`、`rig.core`、`rig.modifiers`、`rig.physics`、`rig.clips`、`rig.simulations`、`rig.journal`、`rig.overrides` 等）；遇到高于支持上限的子树版本时拒绝打开，不静默丢弃数据。

## 内嵌轻量插件与外部重型插件

v3 工程通过 `plugins/index.json` 区分两类插件载荷：

- **轻量内嵌插件（`embed-if-lightweight`）**：非内置插件且包体积 ≤ 10 MB 时，保存时惰性打包为 `plugins/<sha256>.p2lplugin` 写入归档。打开工程时不预解压，仅在受信任且需要求值时按需读取；执行历史 GC 或重打包时自动清理不再被任何可达提交引用的内嵌包。
- **外部重型插件（`external-only`）**：AI 模型、Python 环境或体积超过 10 MB 的插件绝不写入 `.psd2live`，仅在 `plugins/index.json` 中记录插件身份、SHA-256 与声明式 `externalArtifacts`（`artifactId`、`sha256`、`sourceRef`、`sizeBytes`、`kind`）。在未安装对应本地资源时，工程通过物化结果正常预览、编辑其他部位并导出。

信任校验与未受信任插件确认流程见 [算法插件协议与契约](ALGORITHM_PLUGIN_PROTOCOL.md#5-信任注册表与未受信任插件确认)。

## 固化点、作者态 Rig 与核心子结构

- **固化点（`rig_checkpoint`）**：将作者态 Rig 索引与合并问题写入日志，对象归档于 `rig/objects/`，属于文档内容（机制见 [文档层](DOCUMENT_LAYER.md#固化点与再生成合并)）。
- **作者态 Rig（`rig/revisions/`）**：保存头部与分支末端的作者态 Rig 索引，支持离线预览、物化回退与导出；可通过 `-Dpsd2live.materializedRigs=false` 关闭读写。导入的 CMO3 不写作者态 Rig。
- **二进制对象编码（`RigIrBinary`）**：按对象 SHA-256 共享，兼容版本 4–7；版本 7 保存动作事件、非参数轨道与逐轨道淡入淡出，不含新字段的对象保持版本 6 兼容。
- **打包 JSON（`PackedJson`）**：魔数 `P2LJ`、版本 1，用于无损存储模拟烘焙中的大型浮点数组。
- **头部缓存（`cache/head/`）**：保存头部修订的骨架烘焙（上限 64 MB），按修订与编译器版本校验，不符时丢弃重建；`-Dpsd2live.headCache=false` 可关闭。

## WAL 崩溃恢复与未保存边界

- **本地工作区 WAL（`refs/WAL`）**：本地工作目录在每次提交时向 `refs/WAL` 追加一行带 CRC32 校验的 NDJSON 记录（`<crc32>|<json>\n`）。异常退出后重新打开时，恢复流程顺序重放全部校验通过的记录，自动忽略尾部半写或损坏行；正常保存后截断清理。
- **恢复检查点**：`recovery.json` 记录加载身份、HEAD、持久姿态与任务记录，正常保存或放弃退出后清理。
- **未保存边界（`*`）**：源图、模型编辑、生成/导出设置、历史切换、参数姿态与锁定、快照、画布显隐、素材与工作区结构变化均标记未保存；选择、镜头、编辑/预览模式、布局、播放状态与实时预览帧不触发未保存标记。

## 旧版 v1 / v2 兼容与无损迁移

- **流式无损迁移**：支持从全部 v1 与 v2（含全部历史节点与修订 Schema）工程无损升级为 v3。迁移按拓扑序逐修订流式解码并打包，避免大工程内存峰值。
- **完整校验与原子提交**：迁移写入临时 v3 文件后，校验全部条目 SHA-256 并重新打开核对 HEAD（及根/抽样）快照逻辑等价；仅在全部校验通过后才替换目标文件。
- **旧文件处理策略**：
  - **保留备份（默认）**：将原始文件保存为 `<文件名>.v1.psd2live` 或 `<文件名>.v2.psd2live`，随时可回退。
  - **校验后清理**：仅在完整性与等价校验全部通过后删除旧文件。
  - **兼容模式打开**：不修改磁盘上的旧版文件，以兼容模式打开浏览与编辑。

## 校验边界与入口

- **校验边界**：打开时校验容器版本（1、2 或 3）、3 层治理声明、全部文件与对象哈希、引用完整性及 HEAD；拒绝重复条目与路径越界；解包上限为 1,000,000 条目与 64 GiB 实际解压数据。
- **UI 入口**：导入 PSD（`Ctrl+Shift+O`）、打开（`Ctrl+O`）、保存 / 另存为（`Ctrl+S` / `Ctrl+Shift+S`），可停靠的 **工程存储** 面板（查看占用分类、清理缓存与回收冗余），以及 **设置 → 工程与历史** 中的里程碑/完整历史策略、重打包、分支清理与冷区折叠。
- **MCP 入口**：`project_save`、`project_save_as`、`project_open`、`history_checkpoint`、`history_list`、`history_checkout`，以及 Git 历史操作 `history_log`、`history_status`、`history_branch`、`history_tag`、`history_diff`、`history_cherry_pick`、`history_reset`、`history_squash`、`history_gc`。

实现：[ProjectFormatV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectFormatV3.kt) · [PackFileV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/PackFileV3.kt) · [MerkleTreeV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/MerkleTreeV3.kt) · [ProjectVersionGovernance](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectVersionGovernance.kt) · [ProjectEmbeddedPlugins](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectEmbeddedPlugins.kt) · [ProjectMigrationGateway](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/ProjectMigrationGateway.kt) · [LegacyProjectConverter](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/legacy/LegacyProjectConverter.kt) · [ProjectRepository](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt)
