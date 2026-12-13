<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [한국어](../../ko/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [日本語](../../ja/spec/DEFORMER_AND_PARAMETER_SPEC.md)

# 变形器与参数参考

[文档目录](../../README.md) · [PSD 素材与命名](PSD_LAYER_SPEC.md) · [Rig 预设架构](RIG_PRESETS.md)

本页描述自动生成的默认变形器层级、坐标约定、参数表与编辑能力对照。实际对象随素材、模型预设与后续编辑变化，应以层级树、参数面板或 MCP `workspace_inspect` 返回为准。

## 默认变形器层级

- **身体根（`DeformBodyXY`）**：覆盖躯干、衣服、手臂、裙子、尾巴与脖子，不覆盖头发与腿。`BodyAngleX` 带动腰以上整体绕中线转向并伴随髋部微移；`BodyAngleY` 控制肩背舒展与髋部下沉/抬升。
- **身体倾角与头身比（`DeformBodyLean`）**：位于 `DeformBodyXY` 之下，绑定 `ParamBodyLean`（三维实体透视前倾/后仰，骨盆分担部分角度并带动裙子与头部低抬）与 `ParamProportion`（正值放大头部、缩短躯干与四肢趋向 Q 版，脚部固定）。
- **手臂下垂（`DeformArmHang_L/R`）**：未启用骨架时挂于 `DeformBodyLean` 之下，使手臂随肩移动缩放并在转身时绕肩反向小幅摆动；启用骨架后由上臂旋转变形器承担。
- **身体倾斜与呼吸（`DeformBodyZBreath`）**：绑定 `ParamBodyAngleZ`（腰线以上绕腰倾斜）与 `ParamBreath`（按肩线与腰线抬升肩、头、臂并微扩胸口，腰以下不动），头部旋转与头壳跟随位于其下。
- **腿部根（`DeformLegs`）**：站立全身角色的并列根变形器（绑定身体 X/Y 与头身比），仅承载腿与鞋，按髋-膝-踝两骨 IK 屈膝并固定脚底位置；启用腿骨时在腿骨下另挂站姿 Warp 承接弯曲位置。
- **面部与头发**：面部经纬网、脸部轮廓与五官变形器承接眼眉鼻嘴耳；前后发分离于强面部形变，各自拥有头壳跟随与物理分支。

各部位参数满值幅度均可在模型预设「数值」或 MCP `settings.rigTuning` 中调整，并由全局「头部幅度」「身体幅度」整体缩放。

## 坐标与关键形约定

- 画布原点在左上，X 向右、Y 向下；对象几何在父级局部空间求值。
- Warp 的归一化局部坐标（`0..1`）与旋转变形器的局部像素坐标不可混用；导出时通过 `restMeshesToCanvasSpace` 等规则转换。
- 直接绑定决定对象自身的关键形轴，父级参数通过层级继承；关键形是参数坐标处的对象形状，不是时间轴帧。

## 眉眼透过刘海（`SeeThroughLayers`）

默认同时开启眉毛与眼睛透发（设置 `seeThroughBrows`、`seeThroughEyes`、`seeThroughOpacity`，CLI 可用 `--no-see-through` / `--no-see-through-eyes` / `--see-through-opacity`）：

- **两阶段机制**：基础 Rig 仅记录静态覆盖候选（`BuiltRig.seeThrough`，随物化 Rig 保存并带 `see_through_rules`）；成品 Rig 在日志、生成器、覆盖与显隐/绘制顺序应用之后按设置生成复制件（`BuiltRig.seeThroughCopies`）。修改设置只需重放，不触发再生成。
- **眉毛复制件**：为被前发遮挡的眉毛生成 `<原件 ID>_SeeThrough`，置于覆盖它的刘海之上，以这些刘海为正向剪切蒙版，不透明度乘以 `seeThroughOpacity`（默认 50%），跟随原件全部变形与编辑。
- **眼睛开窗**：剪切蒙版无法同时与眼白和刘海相交，因此覆盖眼部图层的刘海在成品 Rig 中以未被剪切的眼部图层（眼白、睫毛、无眼白剪切的虹膜）做**反向剪切**（`BuiltRig.seeThroughWindows`），再在其上叠加同蒙版正向剪切的刘海复制件（不透明度乘以 `1 − seeThroughOpacity`）。闭眼线因随开合淡入淡出，仍按眉毛方式复制；刘海已有自有蒙版或目标低于 Cubism 4.0 时不开窗，分别报告 `bangs_clipped` / `target_unsupported`。
- **边界与限制**：复制件与开窗仅存在于成品 Rig，不在作者态 Rig 中（点名编辑返回 `generated_copy`，画布不可选；检查器通过 `authoredMasksOf` 显示/编辑文档自有蒙版）；导入的 CMO3/MOC3 不生成复制件；胶水、变形路径与顶点组不复制；原件拆分替换或刘海消失时以 `SEE_THROUGH_DROPPED`（info）报告。

## 默认参数表

下表汇集 `StandardParameters` 与内置 Rig 模块生成的标准参数（实际集合取决于素材与已启用的模块）：

| ID | 范围 | 默认值 | 来源 / 说明 |
| --- | --- | --- | --- |
| `ParamAngleX` | -30…30 | 0 | 头部左右转 |
| `ParamAngleY` | -20…20 | 0 | 头部俯仰 |
| `ParamAngleZ` | -30…30 | 0 | 头部歪头 |
| `ParamBodyAngleX`, `ParamBodyAngleY`, `ParamBodyAngleZ`, `ParamBodyLean`, `ParamProportion` | -10…10 | 0 | 身体转、上下、倾、前后倾、头身比 |
| `ParamEyeLOpen`, `ParamEyeROpen` | 0…1（`eye.wide` 时 0…2） | 1 | 左右眼开合（`1..2` 段温和睁大，1 精确对应原画） |
| `ParamEyeBallX`, `ParamEyeBallY`, `ParamEyeBallForm` | -1…1 | 0 | 共享视线与瞳孔缩放 |
| `ParamEyeBallLX`, `ParamEyeBallLY`, `ParamEyeBallRX`, `ParamEyeBallRY` | -1…1 | 0 | 左右眼独立视线（`eye.gaze-lid`） |
| `ParamEyeLSmile`, `ParamEyeRSmile` | 0…1 | 0 | 笑眼（`eye.smile`） |
| `ParamEyeLForm`, `ParamEyeRForm` | -1…1 | 0 | 眼部情绪，−1 哀 … +1 怒（`eye.emotion`） |
| `ParamEyeLSquint`, `ParamEyeRSquint` | 0…1 | 0 | 眯眼（`eye.emotion`） |
| `ParamEyeLBounce`, `ParamEyeRBounce` | -1…1 | 0 | 眨眼余震（`eye.aftershock`，物理输出） |
| `ParamBrowLY`, `ParamBrowRY` | -1…1 | 0 | 左右眉上下 |
| `ParamBrowLAngle`, `ParamBrowRAngle` | -1…1 | 0 | 眉角度，−1 内端压低 … +1 抬起（`brow.shape`） |
| `ParamBrowLX`, `ParamBrowRX`, `ParamBrowLForm`, `ParamBrowRForm` | -1…1 | 0 | 眉左右与弯拱（`brow.shape`） |
| `ParamBrowLSpring`, `ParamBrowRSpring` | -1…1 | 0 | 眉回弹（`brow.spring`，物理输出） |
| `ParamMouthForm` | -1…1 | 0 | 嘴形（撅嘴 … 微笑） |
| `ParamMouthOpenY`, `ParamBreath` | 0…1 | 0 | 张嘴、呼吸 |
| `ParamA`, `ParamI`, `ParamU`, `ParamE`, `ParamO` | 0…1 | 0 | 五元音口型（`mouth.vowel`） |
| `ParamMouthX`, `ParamMouthCornerL`, `ParamMouthCornerR`, `ParamMouthPuckerWidenL`, `ParamMouthPuckerWidenR`, `ParamMouthPuckerWiden`, `ParamMouthPressLipOpen` | -1…1 | 0 | 面捕嘴型扩展（`mouth.capture`） |
| `ParamMouthFunnel`, `ParamMouthShrug`, `ParamCheekPuff`, `ParamJawOpen` | 0…1 | 0 | 漏斗口、耸嘴、鼓腮、闭唇张颌（`mouth.capture`） |
| `ParamTongueOut` | 0…1 | 0 | 吐舌（`mouth.tongue`） |
| `ParamMouthSpring` | -1…1 | 0 | 下颌回弹（`mouth.spring`，物理输出） |
| `ParamCheek`, `ParamGloom` | 0…1 | 0 | 脸红、阴沉（`expression.cheek` / `expression.gloom`） |
| `ParamHairFront`, `ParamHairBack` | -1…1 | 0 | 旧版前后发整体摆动 |
| `ParamHair<Kind><n>[L/C/R]<seg>`, `ParamHair<Kind><n>Y`, `ParamCloth<Kind><n>…` | -1…1 | 0 | 发束/服饰摆锤链（`hair/chains`、`outfit.*`，物理输出） |
| `ParamPartEar<n>…`, `ParamPartAnimalTail<n>…`, `ParamPartWing<n>…` | -1…1 | 0 | 兽耳、尾巴、翅膀摆动（`outfit.creature`，物理输出） |
| `ParamArmLSwing`, `ParamArmRSwing` | -1…1 | 0 | 手臂物理摆动（`body.arms`，物理输出） |
| `ParamBustY`, `ParamBustX` | -1…1 | 0 | 胸部物理起伏与晃动（`body.bust`，物理输出） |

## 变形与关键形编辑能力对照

下表对照常见 Cubism Editor 变形与关键形功能（状态仅区分**已实现**与**后续**，后续项见[路线图](../ROADMAP.md)）：

| 类别 | 通用功能 | PSD2Live 能力与入口 | 状态 |
| --- | --- | --- | --- |
| 选择 | 点选、框选、套索、笔刷选择、全选/反选/相连 | 选择（V）、套索（L）、笔刷选择（W）、`Ctrl+A` / `Ctrl+I` / `Shift+L`，按住 Z 临时选择；支持点/边/面选择 | 已实现 |
| 变换 | 移动、缩放、旋转、锚点 | 变换工具（T），支持 Alt 中心缩放、Shift 等比/15°、X/Y 约束与精确数值变换 | 已实现 |
| 软选择 | 衰减跟随编辑 | 软选择（O），半径与衰减曲线可调，画布红圈预览 | 已实现 |
| 变形笔刷 | 推拉、平滑、膨胀/收缩 | 推拉（B）、平滑（Shift+B）、膨胀/收缩（I），3 种笔尖与 8 种衰减 | 已实现 |
| 临时变形 | 一次性自由变形网格 | 临时变形网格（Shift+T），1×1–4×4 双线性网格，松开记一步历史 | 已实现 |
| 弯曲变形器 | 创建、细分调整、贝塞尔编辑 | 创建 Warp（C），支持顶点/贝塞尔两级编辑与 `warp_set_topology` 细分迁移 | 已实现 |
| 旋转变形器 | 创建、原点与角度/缩放手柄 | 创建旋转（R），支持 Shift 15° 与 Alt 缩放 | 已实现 |
| 变形路径 | 路径绑定与变形 | 变形路径（P / D），导出时烘焙为网格关键形 | 已实现 |
| 胶水 | 胶水与权重 | Glue（G），含胶水刷、权重笔刷与按距离合并 | 已实现 |
| 关键形复制/粘贴 | 形状与通道复制、混合比例、翻转与目标映射 | 右键「关键形 → 复制/粘贴」（`Ctrl+Alt+C` / `Ctrl+Alt+V`）与「按选项粘贴…」；MCP `keyform_apply op=copy/paste` | 已实现 |
| 关键形重置/补间/取样 | 重置默认键、相邻键补间、当前值加键 | 重置（`Ctrl+Alt+X`）、相邻键补间（`Ctrl+Alt+I`）、全部键恢复默认；MCP `op=reset/interpolate/seed` | 已实现 |
| 镜像与多键编辑 | 关键形镜像；批量修改多键通道 | 镜像关键形（`Shift+M`）；「多键编辑…」改不透明度/画序/颜色（MCP `op=multi_key`）；几何多键同步编辑尚无 | 已实现 |
| 骨骼与模拟权重 | 骨骼姿态与绑定、模拟权重绘制 | 骨骼姿态（Shift+W）、编辑骨骼（Alt+W）；权重笔刷（Shift+V）、权重渐变（Alt+V） | 已实现 |
| 参数键 | 增删、拖动、均分、解绑 | 参数面板完整操作 | 已实现 |
| 对称编辑 / 四角自动合成 / 扩展插值 / 单点锁定隐藏 | 实时对称、四角合成、非线性参数插值、点级锁定 | 目前通过编辑后镜像、逐角制作、线性插值与图层/选区显隐替代 | 后续 |

关键形复制/粘贴、重置、补间、多键编辑与镜像在提交时均展开为普通 `set`（重放不依赖其他键），GUI 与 MCP 共用 `keyform_apply`；落在生成器拥有关键形上的几何编辑按 `generated_override` 记录。

源码入口：[RigBuilder / StandardParameters](../../../src/main/kotlin/io/github/psd2live/core/RigBuilder.kt) · [PSD2LivePipeline](../../../src/main/kotlin/io/github/psd2live/core/PSD2LivePipeline.kt) · [PuppetModel](../../../umamo/src/main/kotlin/org/umamo/runtime/model/PuppetModel.kt)
