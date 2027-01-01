<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/DOCUMENT_LAYER.md) · [한국어](../../ko/spec/DOCUMENT_LAYER.md) · [日本語](../../ja/spec/DOCUMENT_LAYER.md)

# 文档层：状态、构建路径与生成内容

[文档目录](../../README.md) · [工程格式](PROJECT_FORMAT.md) · [变形器与参数](DEFORMER_AND_PARAMETER_SPEC.md) · [修改器与手工编辑](MODIFIER_AUTHORING_AND_APPLY.md)

工程即其 `WorkspaceDocument`：原画、作者态 Rig、纹理集，以及在其上生成的一切内容的设置。`PuppetModel` 不是持久状态，而是由文档构建。编辑直接修改文档本身，因此没有需要重放的编辑日志。仍含日志的工程须先[转换](PROJECT_FORMAT.md#旧版-v1--v2-兼容与转换)才能打开。

## 文档状态

| 部分 | 内容 |
| --- | --- |
| `source` 及其覆盖 | 引用 `assets` 的源图层，以及用户为各图层设置的分类、可见性、父级与网格设置 |
| `assets`（`AssetPool`） | 全部图片与矢量绘图 |
| `scene`（`SceneState`） | 作者态 Rig：部件、变形器、ArtMesh、参数及其树、关键形、胶水、变形路径、顶点组与参考图 |
| `atlas`（`AtlasState`） | 打包模式与配置、逐岛覆盖以及求解后的布局 |
| `rigEdits`（`RigEditOverlay`） | 在场景上生成或与场景并存的内容：修改器栈、骨架、摆动、模拟、内部造型、对生成关键形的覆盖、动作、物理、表情与姿势 |
| `settings`、`layout` | 生成与导出设置；标签、生成状态与参考图层 |

ArtMesh 的纹理坐标以其素材的像素为单位，而非纹理集页面的像素，因此重新打包纹理集不会改变场景。

## 构建路径

`WorkspacePreviewBuilder` 按以下三种路径之一构建模型：

| 文档 | 路径 |
| --- | --- |
| 场景有内容且没有修改器实例 | `PSD2LivePipeline.buildPreviewFromScene` 将场景映射到纹理集，不运行 `RigBuilder` |
| 其他带修改器栈的情况 | `RigModifierPipeline` 以场景为基础（场景尚无网格时以源图为基础），并在其上求值各修改器 |
| 既无场景也无修改器栈 | `RigBuilder` 根据源图与设置生成 Rig |

- **对场景的补充**：没有修改器栈且纹理集不是 `EXTERNAL` 时，第一条路径会补上场景中尚未包含的内容：先是骨架，然后是摆动、模拟与内部造型，再是用户对其关键形的覆盖，最后是叠在刘海之上的透发复制件。
- **修改器栈**：其阶段、手动编辑与应用见[修改器与手工编辑](MODIFIER_AUTHORING_AND_APPLY.md)。`RigModifierPipeline` 不接受 `rigEdits` 中的摆动、模拟与内部造型；在修改器栈中，摆动与模拟本身就是修改器。

## 编辑的去向

- **场景**：没有修改器实例时，编辑通过 `SceneMutations` 与 `SceneCommandApplier` 直接修改 `scene`。
- **修改器阶段**：有修改器实例时，编辑记录在其所在的阶段；不属于任何修改器的部分写入场景。
- **覆盖**：对摆动、模拟或内部造型所生成关键形的编辑保存为覆盖，见[生成结果覆盖](#生成结果覆盖)。
- **透发复制件**：`SeeThroughLayers` 在每次构建时重新生成刘海之上的眉眼复制件。引用复制件的编辑以 `generated_copy` 拒绝。
- **带内部造型的网格**：编辑改变此类网格的静止形状或拓扑时，会在同一步中重新烘焙该效果。

## 骨骼蒙皮

- **有修改器栈**：`rigEdits.skeleton` 保存关节与静止空间权重，`skeleton.skin` 实例决定它们在栈中的何处作用于几何。早于该修改器的栈会在加载工程时获得此实例，除非它已被移除或应用。
- **没有修改器栈**：`SkeletonRig` 将骨架烘焙到模型中，除非场景已包含其骨骼。

## 生成器与所有权

`DocumentGenerators.graph` 列出文档的各个生成器及其读取与拥有的对象。它给出摆动、模拟与内部造型的运行顺序，并指明用户所编辑的关键形归哪个生成器所有；它不决定需要重建哪些内容。对象命名为 `document:<部分>`、`rig:<阶段>`、`parameter:<id>` 与 `keyform:<warp|mesh>:<目标>@<参数>`。

| 节点 | 读取 | 拥有 |
| --- | --- | --- |
| `rig.footprints` | 源图、设置、逐层网格设置 | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`、图层分类、设置、骨架 | `rig:scaffold` |
| `rig.meshes`，或逐层的 `mesh:<layer>` | `rig:scaffold`、图层像素、分类、网格设置 | 图层网格 |
| `rig` | 图层网格、`rig:scaffold`、源图、设置、分类 | `rig:base` |
| `skeleton` | `rig:base`、骨架 | `rig:skeleton` |
| `journal` | `rig:skeleton` | `rig:authored`，即包含用户编辑的 Rig。名称沿用自过去的编辑日志。 |
| `swing:<id>` | `rig:authored`、摆动设置 | 其参数及目标曲面变形器上的对应关键形 |
| `simulation:<id>` | `rig:authored`、模拟设置与烘焙 | 其参数及已烘焙网格上的对应关键形 |
| `interiorEffect:<id>` | `rig:authored`、效果设置、源参数 | 其参数及目标网格上的对应关键形 |
| `modifier:<id>` | 前一阶段、修改器设置 | 该修改器在上次求值中写入的内容 |
| `overrides` | 生成的关键形、覆盖记录 | `rig:final` |
| `seeThrough` | `rig:final`、设置 | `rig:seeThrough` |
| `physics` | `rig:final`、`rig:seeThrough`、生成的参数、物理、骨架 | `physics` |
| `motions` | `rig:final`、`rig:seeThrough`、`physics`、动作、骨架 | `motions` |

- **唯一所有者**：两个摆动或模拟声明同一参数或关键形时，先声明者保留所有权。内部造型声明已有所有者的对象时会被拒绝。靠后的修改器接管其改写的内容。
- **复用**：摆动、模拟或内部造型只依赖自身设置与其读取的 Rig 部分。两者均未变化时，`GeneratorReuse` 直接复用上次的输出。

## 再次生成

- **无修改器栈时的 `rig_generate`**：根据源图生成 Rig 并合并到场景。已有网格保留其 ID、几何与父级；上次生成之后放置的图层获得网格；图像已被替换的图层重新生成网格。生成的部件、变形器与参数替换同 ID 的对象，生成的关键形替换同一目标的关键形；其余的予以保留，参考图、判定区域、动作与物理也予以保留。胶水、变形路径、顶点组与参数联动取自新 Rig，因此手动创建的会丢失。
- **有修改器栈时的 `rig_generate`**：为没有网格的图层生成网格，并由预设组为尚无修改器覆盖的网格添加修改器。
- **配方**：在没有修改器栈的工程中修改 `changes.rig` 会根据源图重新构建场景，仅保留参考图，不保留对场景的手动编辑。
- **分类**：已生成图层的新分类保存在 `pendingClassifications` 中，待下次 `rig_generate` 时生效。
- **为兼容而保留**：`rig_update_generation` 仍可调用但不做任何更改，`workspace_inspect` 的 `quality.regeneration` 不会再有发现项。

## 生成结果覆盖

- **记录**：在摆动、模拟或内部造型的参数偏离默认值的关键形上进行的编辑，会以 `generated_override` 记录到 `rigEdits.generatorOverrides`，其中包含编辑时的生成形状与用户的形状。适用于几何、贝塞尔手柄、关键形 `set`、不透明度、绘制顺序与颜色。对修改器输出的修正保存在修改器栈中。
- **合并**：生成器运行之后，`GeneratedOverrides` 按控制点、顶点或通道分量逐一合并每条记录。用户未改动的点跟随生成器，生成器未改动的点保留用户的值；两者都改动时以用户的值为准，并报告冲突。
- **被拒绝的编辑**：`GeneratedOverrides.ownedWrites` 拒绝无法表示为覆盖的编辑：保持子级不动、从生成的关键形复制或复制到其上，以及在生成器自身的参数上增删键。
- **生成的参数**：生成器添加的参数不能单独删除（`owned_by_generator`），请改为移除该生成器。
- **报告**：`workspace_inspect` 的 `quality.overrides` 列出 `GENERATED_OVERRIDE_CONFLICT`、`GENERATED_OVERRIDE_ORPHANED`（原因为 `missing_keyform` 或 `shape_mismatch`），以及刘海之上的复制件无法生成时的 `SEE_THROUGH_DROPPED`。它们都不会阻止编辑或导出。

## 确定性与缓存

- **确定性 ID**：请求创建 Rig 对象而未指定 ID 时，`StableIds` 根据请求本身推导 ID；ID 已被占用时依次加 `_2`、`_3` 等后缀。同一文档上的相同请求得到相同的 ID，因此试运行与其提交一致。
- **Rig 阶段**：`RigBuilder` 分阶段运行（`footprint`、`deformers`、`lean`、`mesh`、`channels`、`lips` 与 `bound`）。`RigStageCache` 仅以各阶段实际读取的内容为键保存其输出，因此修改单个图层的网格设置只会重建该图层的网格。
- **骨架**：骨架在 `UvBinding` 将 Rig 映射到纹理集页面之前烘焙，因此重新打包纹理集不会重新烘焙骨架。`SkeletonRig` 缓存完整烘焙与逐网格蒙皮，`SkeletonMeshRefine` 缓存在关节处添加的顶点。
- **修改器栈**：`WorkspaceBuildPlanner` 决定重建时可以检查哪些已缓存的修改器输出；各缓存仍会比对自己的完整键。
- **纹理集**：`AtlasBuildCache` 保存已求解并烘焙的页面。其键不包含静止位置、变形器、关键形与参数，因此编辑这些内容不会重新打包纹理集。
- **动作与导出**：`MotionPresets` 按骨架与设置缓存生成的动作，`Moc3Target` 缓存未变化的物理、动作与表情文件。编辑器预览使用快速编码的 `AtlasPage.previewPng`，导出使用 `AtlasPage.png`，两者像素相同。

## 逐层尺寸、纹理集与绘画

- **画布矩形与栅格**（`LayerSpace`）：图层在画布上的位置是浮点 `rect`，与栅格尺寸无关，两者之比即图层密度。分析与分类读取画布分辨率的图层（`CanvasDensityLayer`）。`meshTrace = CANVAS` 时网格轮廓同样如此；新工程默认的 `TEXTURE` 则按图层自身像素描绘轮廓。限制（`LayerSizeBudget`）：栅格与画布视图各不超过 16 MP，每轴密度不超过 256 px/单位，矩形每轴不小于 0.5 单位。
- **纹理集模式**（`AtlasMode`）：`AUTO` 在轮廓变化时重新打包。`MANUAL` 保留已有位置，`atlas_set_tile` 与 `atlas_pack` 会切换到该模式。`EXTERNAL` 原样使用导入模型的页面，直到执行 `atlas_take_over`。所有打包都经由 `AtlasEngine`。会使保留的图块相互碰撞或超出页面的编辑由 `WorkspaceTextureEdits.requireKept` 以 `tile_collides` 拒绝。
- **整层变换**（`layer_transform`）：移动图层的网格，并在图层上保存 2×3 仿射 `LayerTransform`。像素、图块与纹理坐标保持不变，生成过程不读取该变换。
- **绘画**（`PaintSpace`）：绘画在图层自身的像素上进行，采用图层的密度。
- **替换图像**（`LayerImageReplace`）：图层保留其画布矩形；除非设置 `rebuild_mesh`，否则也保留其网格。已生成的图层会被标记，以便下次 `rig_generate` 为其重新生成网格。

## 拆分图层

- **多边形、连通块与曲线**（`source_split_polygon`、`source_split_components`、`source_split_curves`）：拆分出的部分取代原图层，各自拥有素材与新网格，并保留父变形器、部件与绘制顺序。原网格的关键形、变形路径、顶点组与胶水不会保留。判定区域与修改器目标转移到拆分后的各部分。
- **前后拆分**（`source_split_depth`）：前后两片均复制网格及其像素，并逐顶点焊接。关键形、变形路径、顶点组与胶水归后片所有。

## 内部造型

内部造型用于没有修改器栈的工程：

- `NativeInteriorEffect` 将单个网格的配方、烘焙后的混合形状与物理组保存在 `rigEdits.interiorEffects` 中。
- 已有的源参数仅被读取；效果拥有其创建的参数。
- UI 与 MCP 共用 `interior_put` 与 `interior_delete`。在编辑器中试用效果不会写入文档。
- 网格、像素或源参数已发生变化的效果不会应用，并会在导出时报告。仅由已停用或失效的效果使用的参数会从导出副本中去除，但不会从工程中去除。

实现：[WorkspaceDocument](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceDocument.kt) · [WorkspacePreviewBuilder](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/media/WorkspacePreviewBuilder.kt) · [WorkspaceDocumentEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/commands/WorkspaceDocumentEdits.kt) · [DocumentGenerators](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/DocumentGenerators.kt) · [GeneratedOverrides](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/GeneratedOverrides.kt) · [WorkspaceGenerationEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/edits/WorkspaceGenerationEdits.kt)
