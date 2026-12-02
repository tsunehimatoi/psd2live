<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/DOCUMENT_LAYER.md) · [한국어](../../ko/spec/DOCUMENT_LAYER.md) · [日本語](../../ja/spec/DOCUMENT_LAYER.md)

# 文档层：生成器、覆盖与重建不变量

[文档目录](../../README.md) · [工程格式](PROJECT_FORMAT.md) · [变形器与参数](DEFORMER_AND_PARAMETER_SPEC.md) · [修改器与手工编辑](MODIFIER_AUTHORING_AND_APPLY.md)

PSD2Live 将工程建模为“意图 + 用户覆盖”。`PuppetModel` 不是持久状态，而是由 `WorkspaceDocument`（源图、图层覆盖、`RigEditOverlay`、设置与网格覆盖）经确定性重建与重放得到的派生结果。

## 骨骼蒙皮

显式修改器栈把可编辑关节和静止空间权重保存在 `rigEdits.skeleton`，由 `skeleton.skin` 的位置决定何时蒙皮。旧栈在读取时补入节点，无栈工程沿用下文的历史回放顺序。绑定结果提供质检数据以及高级运行时导出所需的折叠旋转骨。

## 核心基础设施

| 模块 / 类 | 位置 | 职责 |
| --- | --- | --- |
| `ContentHash` | `:format-compile`（MIT） | 各部分规范文本与 IR 值的 SHA-256 哈希，按长度分隔 |
| `GeneratorGraph` | `:format-compile`（MIT） | 生成器读写依赖声明、拓扑排序、无环校验与单拥有者约束 |
| `GenerationCache` | `:format-compile`（MIT） | 按输入内容哈希缓存的 LRU；未命中时在锁外计算 |
| `ThreeWayMerge` | `:format-compile`（MIT） | 逐键三方合并：未改项随生成器，生成器未变项保留用户值，双边冲突保留用户值并报告 |
| `DocumentGenerators` | 根项目 `core` | 登记工程生成器依赖图、计算失效范围与对象级输出复用（`GeneratorReuse`） |
| `GeneratedOverrides` | 根项目 `core` | 将生成器拥有的关键形编辑捕获为 `generated_override`，在全部生成器后三方合并 |
| `RigCheckpoint` / `RigRegeneration` | 根项目 `core` | 作者态 Rig 固化点、再生成三方合并与合并质量报告 |
| `MaterializedRigStore` | 根项目 `project` | 按修订保存和复用作者态 Rig 对象 |

`:format-compile` 中的框架组件保持 MIT 许可，不依赖任何 GPL 模块。

## 生成器依赖图与重放顺序

`DocumentGenerators.graph` 将工程重建拆分为有序节点（对象 ID 约定：`document:<部分>`、`rig:<阶段>`、`parameter:<ID>`、`keyform:<warp|mesh>:<目标>@<参数>`）：

| 节点 | 主要读取 | 拥有输出 |
| --- | --- | --- |
| `rig.footprints` | 源图、设置、逐层网格设置 | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`、图层分类、设置、骨架定义 | `rig:scaffold` |
| `mesh:<图层>` | `rig:scaffold`、该层像素、分类与网格设置 | `rig:mesh:<图层>` |
| `rig` | 各层网格、`rig:scaffold`、源图、设置、分类 | `rig:base` |
| `skeleton` | `rig:base`、骨架定义 | `rig:skeleton` |
| `journal` | `rig:skeleton`、作者编辑日志 | `rig:authored` |
| `skeleton.skin` | `rig:authored`、骨架定义（仅日志安放的骨骼绑定网格） | 对应网格在骨骼与姿态参数上的关键形 |
| `swing:<ID>` | `rig:authored`、该摆动配置 | 摆动参数及目标 Warp 上的关键形 |
| `simulation:<ID>` | `rig:authored`、该模拟配置与烘焙 | 模式参数及烘焙网格上的关键形 |
| `interiorEffect:<ID>` | `rig:authored`、内部造型配置 | 效果参数与目标网格轴 |
| `overrides` | 全部生成关键形、覆盖记录与生成器集合 | `rig:final` |
| `seeThrough` | `rig:final`、透发设置 | `rig:seeThrough`（眉眼透发复制件与刘海开窗） |
| `physics` | `rig:final`、`rig:seeThrough`、生成参数、物理与骨架设置 | `physics` |
| `motions` | `rig:final`、`rig:seeThrough`、`physics`、动作与骨架设置 | `motions` |

关键不变式：

- **单拥有者**：同一参数若被多个生成器声明，先声明者保留拥有权，冲突由生成器报告。
- **拓扑重放**：`RigEditOverlay.applyTo` 分两阶段运行——先完成作者态阶段（`replayAuthored`），再按图拓扑顺序执行 `skeleton.skin`、摆动、模拟、内部造型、覆盖合并、透发复制件与延后面板编辑（`finish`）。
- **最小失效集**：`DocumentGenerators.stale(before, after)` 只标记读取了变化部分的节点及其下游；运行时另由 `GeneratorReuse` 按对象级读取集复用未变生成器的输出补丁。
- **透发复制件边界**：`SeeThroughLayers` 只在成品 Rig 阶段生成复制件与刘海开窗；复制件不在作者态 Rig 中，引用它的文档编辑以 `generated_copy` 拒绝，预览拖拽通过 `SeeThroughLayers.refresh` 同步外观。

## 固化点与再生成合并

日志重放要求基础生成结果稳定。当生成输入变化或日志增长到阈值时，系统通过固化点（`rig_checkpoint`）避免在变化后的基础 Rig 上重放旧日志：

- **再生成合并**：生成设置、图层分类、骨架、父级/绘制顺序覆盖或拆分改变了基础 Rig（`G → G′`）时，以旧基础 `G`、新基础 `G′` 与当前作者态 `M` 做三方合并（`RigRegeneration.merge`），将结果与 `G′` 快照写入 `rig_checkpoint`。合并问题通过 `RegenerationQuality` 进入 `workspace_inspect` 的 `quality.regeneration`。提交前可用 `workspace_preview_regeneration` 试运行。
- **周期固化**：生成的模型在首次编辑时，以及最后一个固化点之后达到 `RigEditOverlay.CHECKPOINT_INTERVAL`（32）条日志时，自动在本次新条目之前写入当前作者态 Rig 的固化点。后续构建从最后一个固化点直接重放其后条目，不重新生成基础 Rig。
- **收尾阶段不变**：无论是否经过固化点，`generated_override` 与延后面板编辑仍扫描整条日志并在全部生成器之后应用。
- **预设设置草稿**：UI 滑块、数值框与开关通过 `WorkspaceSettingsIntent.patchSettings` 和 `WorkspaceSettingsDraft` 合并连续采样，提交时经 `WorkspaceDraftQueue` 与运行时 CAS 发布单个历史节点；无变化不追加历史。

## 生成结果覆盖

- **捕获规则**：编辑的关键形坐标中若有生成器拥有的参数偏离默认值，提交时由 `GeneratedOverrides.capture` 改写为 `generated_override`（支持画布几何、Bezier、旋转修正、关键形 `set` 及通道关键形）。默认值处的编辑仍作用于静止形，记为普通日志。
- **不支持改写的操作**：保留子级位置的编辑、跨生成格点的复制/粘贴以及在生成器轴上增删键，无法表达为覆盖，记录时由 `GeneratedOverrides.ownedWrites` 拒绝。
- **参数领养**：在其他对象上使用生成参数时，通过 `GeneratedParameterAdoption` 先在日志中按当前定义创建该参数，之后参数归属文档，生成器沿用它。
- **问题报告**：重放时将未生效覆盖记录为 `GeneratedOverrideIssue`（`conflict` 或 `orphaned`，原因含 `missing_keyform` / `shape_mismatch` / `superseded`），由 `GeneratedOverrideQuality`（版本 4，领域 `overrides`）转为结构化发现项（`GENERATED_OVERRIDE_CONFLICT`、`GENERATED_OVERRIDE_ORPHANED`、`SUPERSEDED_ENTRY_SKIPPED`、`SEE_THROUGH_DROPPED`），在检查器与 `workspace_inspect` 的 `quality.overrides` 中展示。

## 确定性、缓存与阶段边界

- **确定性 ID**：未指定 ID 的新建对象由 `StableIds` 按请求内容派生确定性 ID（重名依次加 `_2`、`_3`）；眼唇变形路径按网格 ID 与角色派生，禁止随机 UUID。
- **Rig 阶段缓存**：`RigBuilder.build` 按足迹（`footprint`）、框架、变形器（`deformers`）、面部前倾（`lean`）、逐层网格（`mesh:<图层>`）、通道（`channels`）、嘴唇（`lips`）与绑定骨架（`bound`）分阶段，由 `RigStageCache` 按各阶段最小读取集与 `RasterDigest` 缓存。
- **未绑定 Rig 与骨架缓存**：`RigBuilder` 先产出画布单位偏移的未绑定 Rig，骨架在其上烘焙，再由 `UvBinding` / `LayerTexture` 映射到当前图集页 UV。图集排布变化不触发骨架重烘。
- **骨架两级缓存**：`SkeletonRig` 按读取集缓存整次烘焙（`BAKE_VERSION = "skeleton-7"`）与单网格蒙皮（`SKIN_VERSION = "skin-4"`），关节细分（`SkeletonMeshRefine`）独立缓存；ARAP 采用逆 Cuthill-McKee 排序与包络 Cholesky 分解，并行采样后按确定顺序回写，结果与线程数无关。
- **日志安放的网格**：骨骼绑定但被日志挂到非骨骼变形器下的网格（`SkeletonCanvasSkin`），烘焙阶段仅保留关节细分与焊接而不改挂，由日志之后的 `skeleton.skin` 节点在画布空间求值并逆映射回最终父级空间。
- **动作与导出缓存**：生成动作按预设与骨架定义接入 `GenerationCache`；`Moc3Target` 缓存未变的物理/动作旁车文本；编辑器预览使用惰性条带 PNG 编码（`AtlasPage.previewPng`），导出使用规范 PNG 编码（`AtlasPage.png`），两者解码像素完全一致。

## 逐层尺寸、纹理集与绘画

- **画布矩形与栅格解耦**（`core/LayerSpace.kt`）：图层在画布上的位置由浮点 `rect` 决定，源像素分辨率由栅格 `W×H` 决定，原生密度为二者之比。分析、分类与轮廓在 `meshTrace = CANVAS` 下读画布分辨率视图（`CanvasDensityLayer`）；`meshTrace = TEXTURE`（新工程默认）下仅网格轮廓读原贴图密度。尺寸上限（`LayerSizeBudget`）：单层栅格与画布视图各 ≤ 16 MP，原生密度每轴 ≤ 256 px/单位，矩形每轴 ≥ 0.5 单位。
- **图集布局**（`AtlasLayout`、`project/AtlasArrangement.kt`）：自动布局采用确定性 MaxRects 排布（`RectPack`），仅取决于文档内容；存在保存排布（`atlasArrangement`）时优先原位保留未冲突图块，支持旋转与按网格覆盖单元格排布（`atlas_pack`）。拖动或调整密度导致已保留图块被挤离时，由 `WorkspaceTextureEdits.requireKept` 以 `tile_collides` 拒绝提交。
- **图层整体变换**（`layer_transform`）：图层帧（边界与 `rect`）锚定像素与 UV，2×3 仿射变换 `LayerTransform` 记在图层上并以物体模式几何记录呈现，不触发基础 Rig 再生成。
- **绘画与换图**（`core/PaintSpace.kt`、`core/LayerImageReplace.kt`）：绘画在图层自身栅格密度空间进行，不降采样回画布分辨率；保留网格的绘画与换图仅替换像素并按需冻结生成输入，不改变已有网格、关键形与绑定。

## 拆分物化与旧版重放边界

- **拆分物化（`art_primitive`）**：多边形、连通块与前后分层拆分将原图层替换为部件图层，按再生成三方合并将用户对原网格的修改迁移到部件上，并在 `art_primitive` 后紧跟写入 `rig_checkpoint`。生成的原网格写版本 2 声明（`authored` 为空，部件参与后续基础生成与合并）；日志创建的非生成网格写版本 1（部件带完整数据作为用户对象）。引用已被取代的图层或网格 ID 时返回错误并列出当前替代 ID。
- **旧版重放隔离（`core.legacy`）**：不含固化点的旧日志（含旧格式静态字段、版本 1 或带作者数据的版本 2 `art_primitive`、旧生成迁移记录 `rig_generation_*` / `rig_mesh_activation`、旧分区记录 `canvas_source_partition` / `canvas_depth_split`）由 `core.legacy`（`ArtPrimitiveReplay`、`ReplayCheckpoints`、`RigGenerationMigration`、`RigGenerationJournal`、`RigGenerationFrames`、`RigGenerationScaffold`、`RigGenerationTextures`、`RigMeshActivation`、`StubTolerance`、`VanishedParent`）兼容重放。读取与历史切换不改写旧记录；延续该日志的首次编辑会自动在原日志末尾写入固化点，之后不再进入旧版重放路径（边界由 `LegacyReplayBoundaryTest` 守卫）。

## 内部造型生成器

可选 `interiorEffect:<id>` 节点在作者日志之后、生成结果覆盖之前运行：

- `NativeInteriorEffect` 在 `rigEdits.interiorEffects` 中保存配方、原生混合字段与物理组。
- 现有输入参数只读，生成参数与目标网格轴遵循单拥有者规则；配方变更参与失效传播。
- UI 与 MCP 共用 `interior_put` 与 `interior_delete`，临时试动不写入文档；停用或失效效果的闲置自有参数仅在导出副本中清理。
