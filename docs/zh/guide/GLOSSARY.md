# 术语表

本页统一定义 PSD2Live 界面、文档、CLI、MCP 与算法插件中的核心概念，方便新手、Cubism 迁移者、插件作者与 AI Agent 快速对齐语义。

---

## 1. Live2D 与绑定基础

| 术语 | 英文 / 常见别称 | 说明 |
| --- | --- | --- |
| **艺术网格** | ArtMesh | 绑定到纹理贴图的 2D 三角网格，是最基本的可变形绘制单元。 |
| **曲面变形器** | Warp Deformer | 以 2D 网格控制点包裹子对象的变形器，适合脸部轮廓、头发、衣摆等柔性形变。 |
| **旋转变形器** | Rotation Deformer | 以枢轴点控制位移、旋转与缩放的刚体变形器，适合头颈、躯干、四肢关节。 |
| **部件** | Part | 用于组织层级和统一控制透明度的逻辑分组，本身不产生几何形变。 |
| **参数 / 轴** | Parameter / Axis | 驱动模型形变的数值通道（如 `ParamAngleX`、`ParamEyeLOpen`），包含最小值、默认值与最大值。 |
| **关键形** | Keyform | 绑定对象在特定参数点（或参数组合）上的目标形状。**注意区分时间轴上的关键帧（Keyframe）。** |
| **关键帧** | Keyframe | 动画时间轴上某一时刻的参数值采样点，属于动作片段（Motion Clip）。 |
| **融合变形** | Blend Shape | 以增量方式叠加到基础形变上的参数通道，适合微表情或独立叠加细节，不与普通参数产生组合爆炸。 |
| **胶水** | Glue | 将两个 ArtMesh 的边界顶点按权重粘合，防止弯曲或张嘴时出现裂缝。 |
| **绘制顺序** | Draw Order | 决定 ArtMesh 前后遮挡关系的整数排序，数值越大越靠前，可随参数变化。 |
| **裁切 / 反转蒙版** | Clipping / Inverted Mask | 将一个 ArtMesh 限制在另一个（或多个）遮罩网格之内或之外显示（如瞳孔裁切到眼白）。 |
| **碰撞区域** | Hit Area | 供外部宿主（如桌面宠物、游戏、直播软件）检测鼠标点击命中的网格区域。 |

---

## 2. PSD2Live 专有概念

| 术语 | 英文 / 标识 | 说明 |
| --- | --- | --- |
| **工作区文档** | `WorkspaceDocument` | `.psd2live` 工程的真实持久化内容：源图/图层、图层覆盖、可重放编辑日志（`RigEditOverlay`）、设置与网格覆盖。 |
| **重建 + 重放** | Rebuild + Replay | 工程重开或历史切换时，先由基础流水线生成初始模型，再按固定顺序重放编辑日志与修改器，保证结果确定且可分支撤销。 |
| **Layout 工程** | Layout Project | 尚未运行自动绑定的草稿工程，用于自由摆图、绘制图层或接入素材桥接；随时可执行生成绑定（`rig_generate`）转为完整可编辑模型。 |
| **修改器栈** | Modifier Stack | 有序排列的算法节点栈（如自动物理、摆动、布料模拟、自定义插件）。可随时调整顺序、开关或参数，也可**应用到此处（Apply）**将结果固化。 |
| **物化模型** | Materialized Rig | 不重新执行插件代码、直接按已保存几何与参数快照加载的只读/安全状态。打开包含未信任嵌入插件的 v3 工程时会先进入此模式。 |
| **检查点** | Checkpoint | 保存在工程历史中的命名里程碑，便于长周期精修或 AI 协作前后快速对照与回退。 |
| **固定权重** | Pin Weight | 2D 布料与头发模拟中用于标记“钉住不动”区域的顶点权重（`1.0` 完全固定，`0.0` 自由摆动）。 |
| **纹理高清化** | Texture Enhance | 通过矢量化或高清化流程为指定图层生成高分辨率候选材质，支持原稿/候选分屏对照后再决定采纳或回退。 |
| **素材桥接** | Asset Bridge | 将外部绘图或 AI 生图工具与当前工程图层打通的扩展工作流。 |
| **中立绑定 IR** | `RigIR` | 跨目标导出的中间表示；所有导出格式（Cubism、Spine、Unity、Web、视频等）均由同一份 `RigIR` 编译产生。 |
| **开放运行时格式** | `p2lrt` | PSD2Live 自有的轻量二进制运行时格式，配套 Rust / Web / Godot 播放器。 |

---

## 3. AI / MCP 协作概念

| 术语 | 标识 | 说明 |
| --- | --- | --- |
| **状态令牌** | `state` | 标识当前工程修订的不透明乐观锁（CAS）令牌。所有写入操作必须携带最新 `state`，若工程已被改动则返回 `state_conflict`。 |
| **历史节点** | `history_node_id` | 分支历史树中的节点标识。切换历史分支不会销毁旧分支，可用于多方案对比。 |
| **目标寻址** | `kind:id` | 在操作参数中唯一定位模型对象的格式，前缀支持 `mesh:`、`warp:`、`rotation:`、`part:`、`glue:`。 |
| **工具集模式** | `core` / `full` | MCP 服务暴露策略：`core` 将同类操作折叠为少量族工具（节省上下文）；`full` 直接平铺全部公开操作。 |
| **后台任务** | Job (`job_id`) | 耗时操作（导入、自动绑定、模拟烘焙、插件构建、导出等）返回的异步任务标识，通过 `job_get` 轮询进度与结果。 |
| **试运行** | `dry_run` | 在隔离候选副本上完整重放并校验编辑，返回变更摘要与潜在风险，但不修改当前工程状态。 |
| **请求幂等键** | `request_id` | 客户端传入的唯一请求 ID，用于断线重试时避免重复提交同一条历史记录。 |

---

## 4. 算法插件与热重载概念

| 术语 | 标识 | 说明 |
| --- | --- | --- |
| **JVM 进程内插件** | `jvm-inprocess-v1` | 以薄 JAR + `InProcessModifierModule` 运行在宿主隔离类加载器中的高性能插件，Windows 上通过 Shadow Copy 避免文件锁。 |
| **WASM 进程内插件** | `wasm-inprocess-v1` | 纯 JVM 解释器（Chicory）执行的 WebAssembly 插件，零宿主导入、零文件锁，适合跨平台轻量算法。 |
| **外部服务插件** | `external-service-v1` | 运行在独立子进程中的重型插件（Python / AI / ONNX / GPU），崩溃与显存异常隔离在进程内，不拖垮宿主。 |
| **候选 / 采纳制品** | `CANDIDATE` / `ADOPTED` | `plugin_dev_build` 产出的临时开发制品默认为 `CANDIDATE`（24 小时过期）；经 `modifier_code_apply` 应用到工程后晋升为永久 `ADOPTED`，以保障撤销重做与重开工程。 |
| **切换计划令牌** | `plan_token` | `modifier_code_plan` 校验通过后签发的短时效（5 分钟）签名令牌，传给 `modifier_code_apply` 以原子切换插件代码。 |
| **信任分级** | `PluginTrustLevel` | 按包内容 SHA-256 划分的离线优先五级信任：`VERIFIED_OFFICIAL`、`VERIFIED_COMMUNITY`、`USER_TRUSTED`、`DEV_LOCAL`、`UNTRUSTED`。 |
| **嵌入策略** | `embedPolicy` | v3 `.psd2live` 工程是否随工程嵌入非内置插件包（默认 ≤ 10 MB 自动嵌入，也可设为 `external-only`）。 |

---

相关：[流程指引](WORKFLOWS.md) · [用户指南](USER_GUIDE.md) · [MCP 协作指南](../agent/MCP_AUTHORING.md) · [插件开发与热重载](PLUGIN_DEVELOPMENT.md)
