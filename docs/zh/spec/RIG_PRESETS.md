<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/RIG_PRESETS.md) · [한국어](../../ko/spec/RIG_PRESETS.md) · [日本語](../../ja/spec/RIG_PRESETS.md)

# Rig 预设架构：部位、基础算法与模块

[文档目录](../../README.md) · [变形器与参数](DEFORMER_AND_PARAMETER_SPEC.md) · [文档层](DOCUMENT_LAYER.md) · [PSD 素材与命名](PSD_LAYER_SPEC.md)

本页规定自动 Rig 生成如何按部位拆分为**基础算法**与可叠加**模块**，以及它们的注册、配方存储、特征拟合与重放规则。

## 核心概念

| 术语 | 含义 | 代码符号 |
| --- | --- | --- |
| 部位（Area） | 一张卡片管理的生成范围（同时覆盖左右两侧） | `RigArea` |
| 基础算法（Base） | 部位内互斥的主算法，ID 为 `<部位>/<名称>`，含版本与旋钮 | `RigBase` |
| 模块（Module） | 部位内可叠加的独立能力，ID 为 `<部位>.<名称>` | `RigModule` |
| 旋钮（Knob） | 基础算法或模块的可调数值（单位、范围、默认值、是否归入高级） | `RecipeKnob` |
| 配方（Recipe） | 工程所选基础算法、关闭的模块、改过的旋钮及特征手柄位移，存于 `settings.rig` | `RigRecipe` |
| 部件角色（Part Role） | 图层在其语义部位内的细化角色（如高光、下睫毛、裙子等） | `PartRole` |
| 快捷预设 | 开始页与预设面板的组合档位（最小 / 默认 / 完整等） | `StartQuickPreset` |
| Rig 数值 | 原有基础算法在参数满值时的幅度表 | `RigTuning` |

## 注册表与配方规则

`modules/app-core/src/main/kotlin/io/github/psd2live/core/recipe/RigModules.kt` 是唯一的权威注册表。

- **基础算法**：每个部位第一项固定为 `<部位>/legacy`；新算法登记在其后，最后一项为新工程默认。
- **模块元数据**：每个模块声明重要程度（`CORE` / `MAJOR` / `MINOR`）、依赖（`requires`）、素材适用条件（`applies`）、新增参数、关闭时成本估计、物理组与可选旧开关映射。
- **沿用旧开关的模块**：`eye.see-through`（`seeThroughEyes`）、`eye.jelly`（`physicsEyeJelly`）、`brow.see-through`（`seeThroughBrows`）、`mouth.outline`（`mouthOutlineEnabled`）。它们直接读写原设置键，不带独立旋钮。
- **成本核算**：模块开启时由 `ModuleCost.measure` 从生成后的 Rig 实测新增参数、关键形、混合形状与物理组数；关闭时展示估计值（面板以 `≈` 标出）。

### 配方保存与兼容性

- **新工程**：写入 `settings.rig`（空对象 `{}` 表示全部使用默认基础算法并开启全部适用模块）。只持久化与默认不同的项（关闭的模块与改过的数值）。
- **旧工程**：缺少 `settings.rig` 键时读作 `RigRecipe.Legacy`（全部使用 `legacy` 基础算法，仅保留旧开关模块），保证生成结果与修订身份不变。写入 `rig: {}` 可撤销升级，写入 `rig: null` 退回旧配方。
- **修改补丁（`changes.rig`）**：UI 与 MCP `settings_update` 共用同一路径：
  - `bases: {<部位>: {base, values}}`（`null` 恢复默认）；
  - `modules: {<模块>: {on, values}}`（`null` 恢复开启与默认数值）；
  - `moves`（特征手柄像素位移）与 `eyeParts`（眼部结构纠正）。
  - 未知 ID、越界数值或非法键在提交时拒绝；读取旧/新工程时跳过未知字段并将数值钳制到合法范围。
- **重建与重放**：配方属于生成设置，进入 `RigBuilder.stageConfig` 与 `RigGenerationChange`。修改配方会触发基础 Rig 再生成并与当前作者态三方合并、写入 `rig_checkpoint`。

## 部位与模块清单

当前共登记 9 个部位（`face`、`eye`、`brow`、`mouth`、`hair`、`body`、`outfit`、`expression`、`motion`）：

| 部位 | 基础算法 | 已登记模块 |
| --- | --- | --- |
| `face` | `face/legacy` | `face.depth-turn`（立体转头）、`face.skin-clip`（面部阴影与细节裁切）、`face.neck`（颈部歪头分担与阴影裁切） |
| `eye` | `eye/legacy`、`eye/fitted` | `eye.see-through`、`eye.smile`、`eye.wide`、`eye.emotion`、`eye.gaze-lid`、`eye.lid-fade`、`eye.highlight`、`eye.jelly`、`eye.aftershock`、`eye.squash` |
| `brow` | `brow/legacy`、`brow/fitted` | `brow.see-through`、`brow.shape`、`brow.lid-coupling`、`brow.blink`、`brow.spring` |
| `mouth` | `mouth/legacy`、`mouth/fitted` | `mouth.outline`、`mouth.vowel`、`mouth.capture`、`mouth.tongue`、`mouth.jaw`、`mouth.cheek-lid`、`mouth.interior-depth`、`mouth.spring` |
| `hair` | `hair/legacy`、`hair/chains` | （由 `hair/chains` 提供发束分级摆锤链，替代前后发整体摆动；已启布料模拟的头发不受影响） |
| `body` | `body/legacy` | `body.bust`（胸部起伏晃动）、`body.arms`（下垂手臂摆动，启骨架时由骨架接管） |
| `outfit` | `outfit/legacy` | `outfit.skirt`（裙摆三片摆锤链）、`outfit.ribbons`（缎带与吊坠摆动）、`outfit.creature`（兽耳、尾巴、翅膀摆动） |
| `expression` | `expression/legacy` | `expression.cheek`（脸红）、`expression.gloom`（阴沉）、`expression.toggles`（差分平滑过渡与物理冲量） |
| `motion` | `motion/legacy`、`motion/natural` | （`motion/natural` 提供自然眨眼节奏、待机视线漂移与说话动作） |

- **有效数值过滤**：某模块或新基础算法接管了对应形变时，面板通过 `RigTuning.replacedBy` / `RigModules.tuningInEffect` 隐藏被取代的旧 `RigTuning` 项（项目文件与 MCP 仍接受完整字段）。
- **面板与 MCP 查询**：面板按部位卡片展示适用模块、成本与参数预算裁剪；MCP 提供只读 `module_catalog` 查询全部部位、模块、适用性与 `eye_structure`。

## 部件角色（`PartRole`）

部件角色作为语义标签的细化词写入图层标签（`LayerTags`），仅对允许的语义部位生效。旧配方不读取角色。

当前共有 **24** 个已登记角色词：

- **眼部与眉毛**：`highlight`、`pupil`、`lower`、`lid`、`shadow`、`eye-detail`、`brow-detail`
- **嘴部**：`upperlip`、`lowerlip`、`closedline`、`upperline`、`lowerline`
- **脸部与头发**：`blush`、`side`、`ahoge`、`ponytail`、`braid`
- **服饰与挂件**：`animal`、`ribbon`、`pendant`、`rigid`、`rear-headwear`、`sleeve`、`skirt`

推断与覆盖规则（`PartRoles`）：

1. 按图层名与父分组的多语言关键词匹配；
2. 结合同部位各层的相对位置、尺寸与混合模式推断（如虹膜内小亮层为 `highlight`、下装未分叉阔摆为 `skirt`）；
3. 用户手动标签优先；显式移除推断角色后记为 `PartRole.PLAIN`，分析不再覆写。MCP `layer_classify` 的 `part` 字段接受角色词、`none` 或 `auto`。

## 特征拟合与内置模型（`core/fit`）

五官与转头算法基于原画几何特征提取与参数化拟合实现，不依赖写死的固定坐标公式。

### 眼部与眉毛

- **坐标系与提取（`EyeFitting`）**：以两眼白中心连线为头部水平轴，提取内外眼角与上下睑缘（各 17 点），在眼宽归一化局部空间建模；检测不合格时自动回退原有算法。
- **伪 3D 眼睑与插值（`EyelidModel`、`ThinPlateSpline`、`BiharmonicField`）**：眼睑按绕眼角轴旋转的球面截线运动；模板通过薄板样条对齐特征点；眼皮线与阴影通过双调和位移场平滑跟随。
- **笔触分解与闭合（`EyeRig`、`EyeArtworkFitting`）**：`eye/fitted` 区分主笔带身、独立尖束、侧缘与接合区，普通闭与笑闭分别生成，中性原画键精确不变。
- **扩展睁大（`eye.wide`）**：开合参数延伸至 `0..2`，`1..2` 段由四阶切比雪夫曲线（二进制资源位于 `:algorithms:binding` 的 `rig/eye-opening.bin`）通过 Clenshaw 递推求值；值 `1` 精确对应原画，闭眼线在 `> 1` 时保持隐藏，虹膜保持原画尺寸与位置。
- **独立视线（`eye.gaze-lid`）**：新增 `ParamEyeBallLX/LY/RX/RY` 并保留共享视线参数，左右眼独立驱动对应虹膜与眼睑联动。
- **眉毛（`BrowRig`）**：在头部局部坐标系沿 17 点中线拟合，旋转绕中点沿弧展开，左右位移、弯拱与眨眼下沉以混合形状叠加。

### 眼部结构纠正

- `module_catalog.eye_structure` 返回每眼的组件 ID、路径、上下归属、几何类型、接合区与来源摘要（`sourceStamp`）。
- 可通过 `settings.rig.eyeParts[layerId][componentId]` 覆盖 `side`、`region`、`primitive`、`contacts` 与 `path`（采用眼部局部坐标，须携带匹配的 `sourceStamp`）。原画变化导致摘要不匹配时保留覆盖但不生效，传入 `null` 重置。含 `eyeParts` 的 `settings` 节点写入 schema 5（见[工程格式](PROJECT_FORMAT.md#节点-schema)）。

### 立体转头（`HeadTurn` / `face.depth-turn`）

- **参数化曲面模型**：面部轮廓（24 个弧长等分点）、五官相对位移与线性缩放、耳饰与前后发场参数以四阶切比雪夫曲面表达，自变量为左右转头与上下俯仰份额，静止姿态恒为零。面部的曲面可左右各自拟合（signed，-1..1）或镜像共用一条（unsigned，0..1），对称与不对称的脸都能表达。预计算系数表存于 `:algorithms:binding` 的 `rig/head-turn-style.bin`。
- **风格与美术滑条**：`style` 旋钮提供多套预设转头风格（标准、强立体、夸张、大幅、点头、柔和）；用户可通过立体感、透视、视线保持、颊线摆动、对角滚转、俯仰纵深、配饰跟随及头发跟随/发梢领先/后发视差滑条微调。
- **局部联动与约束**：
  - 脸皮经薄板样条保持自身轮廓，五官变形器按各自元变形定位，远侧眼睛在脸缘余量受限时以内眼角为锚收缩横向开口并保持不越出轮廓；
  - 上额轮廓与前发覆盖联动收束；口鼻按嘴宽/眼线脸宽比与下巴余量约束；
  - 前后发按连续平滑位移场移动，避免额头处产生硬台阶；侧发在大幅横转时退至脸后。

### 嘴部（`MouthFitting` / `MouthRig`）

- **三层求值**：基于归一化唇缘轮廓（上下各 49 点采样）、形变子空间与用户参数求值，原画张口中性姿态保持不变，闭口时上下唇缘严密相接。
- **分层嘴与描边**：
  - 仅在无唇原画的单口腔层上生成描边；已有唇线、唇皮、闭合嘴缝或重叠完整口形差分时不追加描边。
  - 分层嘴（带 `upperlip` / `lowerlip` / `upperline` / `lowerline`）按切线与法线保持唇线粗细并在嘴角自然融合；口腔层（即使不透明度为 0）作为牙、舌与口腔深处的剪贴蒙版。
- **附加口型与吐舌**：`mouth.vowel` 提供 `ParamA/I/U/E/O`（随开口增大自动衰减）；`mouth.capture` 提供歪嘴、单侧口角、鼓抿、漏斗口、鼓腮与闭唇张颌等面捕参数；`mouth.tongue` 生成确定 ID 的伴生网格 `<舌网格 ID>_Out`（不受口腔裁剪，位于下唇之上、上唇之下）。
- **已知限制**：厚涂唇皮在最大歪嘴与最大开口同时叠加时，口周皮肤局部网格可能出现翻折。

### 特征手柄与发束链

- **特征手柄（`FeatureHandles`）**：支持在画布上微调眼角/睑中点、眉端/眉峰、嘴角/唇中点，位移存入 `settings.rig.moves` 并参与重拟合。
- **发束链（`HairChains`）**：按发片类别与宽度分段/分束生成混合形状与摆锤物理组，发质柔软度同步控制弯曲分布与摆锤阻尼；头发阴影与高光自动跟随所属发束链。

## Cubism 混合形状规整与确定性

`CubismBlendShapes` 在基础 Rig 组装后运行，确保所有生成结果符合 Cubism 规格：

- 仅被混合形状使用、默认值为 0 的参数转为混合形状参数；
- 同时作为关键形轴的参数（转头、眼/嘴开合、视线、眉高/角度、嘴形），在网格关键形数 ≤ 256 且顶点数在上限内时折进网格关键形，否则拆入专属父级 Warp（`<网格 ID>_Turn` / `<网格 ID>_Shape<n>`，按最小二乘拟合）；
- 颜色与不透明度变化折进网格通道，生成形状不修改绘制顺序；
- 所有生成参数优先采用 Cubism 标准名或社区通用面捕名，新对象 ID 均由模块与目标确定性派生。
