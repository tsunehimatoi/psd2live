<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [한국어](../../ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [日本語](../../ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

# 算法插件协议与契约

[文档目录](../../README.md) · [算法插件指南](../guide/ALGORITHM_PLUGINS.md) · [工程格式 v3](PROJECT_FORMAT.md) · [中立绑定 IR 与导出目标](EXPORT_TARGETS.md)

本规范定义 PSD2Live 统一三模式插件运行时、冻结宿主 ABI、清单与通信协议、打包与共享资源池策略以及 SHA-256 信任校验契约。

---

## 1. 统一三模式插件运行时

所有算法插件通过 `plugin.json` 中的 `runtimeMode` 声明执行模式，由宿主按统一边界调度与校验：

| 运行时模式 | 适用场景 | 核心隔离与加载机制 |
| --- | --- | --- |
| `jvm-inprocess-v1` | 官方内置包与轻量 JVM/Kotlin 第三方插件 | **薄 JAR + Shadow Copy 热插拔 + `libs/*.jar` 隔离**：每个 `(id, version, digest)` 先影子复制到临时目录（避免 Windows 文件锁，支持无重启热卸载/替换），再以子优先 `URLClassLoader` 隔离加载私有依赖，仅对冻结宿主 ABI 包采用父优先委派；进程内零 IPC 直接传递对象引用 |
| `wasm-inprocess-v1` | 跨语言安全沙箱插件（Rust / C / C++ / Zig 等编译为 `.wasm`） | **纯 JVM WebAssembly 沙箱（Chicory）**：零原生库依赖、零宿主文件系统与网络导入；`.wasm` 一次性读入堆内存解析为不可变模块（无磁盘文件锁）；要求导出 `memory`、`psd2live_alloc(i32) -> i32`、`psd2live_execute(i32, i32) -> i64`（高 32 位指针、低 32 位长度），可选导出 `psd2live_dealloc(i32, i32)` |
| `external-service-v1` | 重型 AI、Python、ONNX 或 GPU 推理插件 | **独立子进程/服务隔离**：原生崩溃、Python 异常或显存 OOM 仅隔离在该插件实例内，绝不导致宿主 JVM 崩溃；启动前按 SHA-256 解析共享资源池并注入环境变量 `PSD2LIVE_EXTERNAL_ARTIFACTS`、`PSD2LIVE_MODELS_DIR`、`PSD2LIVE_RUNTIMES_DIR` |

传统工作进程模式（`jvm-worker` 及无 `runtimeMode` 的多语言外部进程插件）继续通过常驻工作进程池兼容运行。

### 模块边界

- **MIT 契约层**：`:algorithm-api` 仅依赖 `:format-model` 与 `kotlinx-serialization-json`，不得依赖产品主模块、Compose、工程或历史。`:algorithm-worker` 提供独立常驻 JVM 工作进程入口。
- **内置算法模块**：覆盖 `binding`（共享运行时）、`physics`、`motion`、`swing`、`simulation`、`geometry` 与 `shadow`。各模块通过 `:format-model` 共享 IR，不依赖 `:targets:cubism` 或专有 Cubism SDK。

---

## 2. 冻结 `SourceArtwork` ABI v1

宿主通过只读纯数据视图向插件暴露源图层信息，契约固定为 `source_artwork/1`（上下文键 `source_artwork_v1`，`abiVersion = 1`）：

- **严格隔离内部类型**：宿主内部实现类（如源图解析与分类结构）绝不跨过插件边界。
- **纯数据快照**：`SourceArtworkViewV1` 包含画布宽高及 `SourceLayerSnapshotV1` 列表（`layerId`、`name`、像素坐标系下的 `SourceLayerBoundsV1`、`semanticTags`、`parentId`、`opacity`、`visible`、`anchorX`、`anchorY`）。
- **仅增量演进**：在 `abiVersion == 1` 生命周期内，已有字段名、类型与语义冻结，未来仅允许追加带默认值的可选字段。

---

## 3. 插件清单（`plugin.json`）

包根目录必须包含 `plugin.json`：

- **身份与模式**：`protocol`（`1` 或 `2`）、`id`、`version`（语义版本）、`name`、可选 `runtimeMode`（`jvm-inprocess-v1` / `wasm-inprocess-v1` / `external-service-v1`）、`entrypointClass`（`jvm-inprocess-v1` 必填，指向 `InProcessModifierModule` 实现类）、`libs`（`jvm-inprocess-v1` 可选第三方 JAR 列表）与 `wasmModule`（WASM 模式含多 `.wasm` 时指定）。
- **内嵌与外部资源**：可选 `embedPolicy`（支持 `auto`（默认，≤ 10 MB 时自动内嵌）、`embed`、`external-only`）与 `externalArtifacts`（声明所需模型/运行时的 `artifactId`、`sha256`、`sourceRef`、`sizeBytes`、`kind`）。
- **启动命令（`commands`）**：外部进程模式按平台键（如 `windows-x86_64`、`linux-x86_64`、`macos-aarch64`）或通用 `jvm` / `python` 声明参数数组，支持 `$JAVA` 与 `$PYTHON` 宿主解释器令牌，直接执行不经 shell。
- **文件完整性（`files`）**：列出全部载荷的相对路径与 SHA-256；禁止越界路径、符号链接及未列出文件。
- **算法声明（`algorithms`）**：
  - `type` 须以 `<包ID>/` 开头；可附 `aliases` 与整数 `version`。
  - `targets`、`requires`、`provides`、`exclusiveFamily`。
  - `reads`、`writes`、`composableKinds`：声明读写组件范围（如 `mesh`、`deformer`、`parameter`、`part`、`hierarchy`、`relations`、`glue`、`physics`、`motion`、`textures`、`canvas`、`authoring`、`hit_areas`、`rest_pose`、`advanced` 或 `*`）。
  - `configSchema`、`defaults`，可选 `contextVersion`（`2` 接收显式上游能力快照）、`parameters`（共享标准参数）与 `derivedOutputs`（确定性派生对象命名规则）。
- **包级关系**：可选 `dependencies` 与 `conflicts`（支持 `minimum`、`maximum`、`exact` 语义版本范围）。

---

## 4. 打包策略与全局共享资源池

- **轻量内嵌（清单 `auto` / `embed`，对应 v3 归档策略 `embed-if-lightweight`）**：体积 ≤ 10 MB 的非内置插件在保存 v3 工程时自动去重打包至 `plugins/<sha256>.p2lplugin`，按需惰性读取，并在 GC 时清理无引用包（详见 [工程格式 v3](PROJECT_FORMAT.md#内嵌轻量插件与外部重型插件)）。
- **重型外部插件（`external-only`）**：AI 权重、ONNX 模型或 Python/CUDA 环境绝不随工程打包，仅在工程清单中记录声明式 `externalArtifacts`。
- **全局共享缓存池**：
  - `~/.psd2live/models/`：存放 AI 模型权重与检查点文件；
  - `~/.psd2live/runtimes/`：存放 Python 环境、CUDA/ROCm 或 ONNX 运行时（`kind` 属于 `runtime`/`python`/`venv`/`conda`/`cuda`/`rocm`/`ort-runtime`）。
  - 所有引用按内容寻址与 SHA-256 严格校验，缺件或摘要不匹配时拒绝启动并保留物化结果回退。
- **物化结果回退**：当重型外部插件或本地资源缺失时，工程仍可通过已保存的物化结果正常预览、编辑其他部位与导出；仅在需要重新求值该修改器时才要求安装对应本地资源。

---

## 5. 信任注册表与未受信任插件确认

宿主内置离线优先的 SHA-256 信任注册表，分为五级信任状态：

| 状态 | 含义 | 可执行 | 随工程共享保持已验证 |
| --- | --- | --- | --- |
| `VERIFIED_OFFICIAL` | 官方内置与官方验证清单中的插件 | 是 | 是 |
| `VERIFIED_COMMUNITY` | 社区已验证清单中的插件 | 是 | 是 |
| `USER_TRUSTED` | 用户在本机显式按 SHA-256 信任的插件（存于 `~/.psd2live/trusted-plugins.json`） | 是 | 否（仅限本机） |
| `DEV_LOCAL` | 本机开发模式注册的源码目录 | 是 | 否（跨机视为未受信任） |
| `UNTRUSTED` | 未在清单与本机信任库中的插件 | 否（仅物化模式） | 否 |

- **离线优先 + 签名增量更新**：随应用附带 `verified-plugins.json` 离线基准清单，并支持加载经 Ed25519 签名校验的增量清单叠加层。
- **未受信任内嵌插件流程**：打开包含未受信任内嵌插件的 v3 工程时，宿主**不执行任何内嵌代码**，先以物化结果模式安全打开，并向用户展示插件 ID、版本与完整 SHA-256；用户可选择**仅保留物化结果**或按 SHA-256 **信任并启用**。

---

## 6. 工作进程通信协议与命令契约

常驻工作进程（`external-service-v1` 及传统外部进程）按命令与包摘要池化；标准输出仅用于协议传输，日志须写入标准错误。

- **`protocol: 1`（NDJSON + 资源目录）**：每条请求/响应占一行 UTF-8 JSON，二进制载荷存于 `PSD2LIVE_PLUGIN_RESOURCES`，引用格式为 `{"sha256": "...", "bytes": N}`。
- **`protocol: 2`（二进制分帧，零临时文件）**：宿主设置 `PSD2LIVE_PLUGIN_PROTOCOL=2`，帧格式为 `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*`，二进制引用改为 `{"inline": "<key>", "bytes": N}`。
- **互斥响应**：返回 `commands`（声明式编辑命令）、`objects`（增量对象差异，单资源 64 MiB、总计 512 MiB）、`changes`（结构化变更 `model_changes_v1`/`v2`）或 `error` 之一。
- **`wasm-inprocess-v1`（Chicory JSON 载荷）**：请求 JSON 包含 `protocol`、`runtimeMode`、`type`、`version`、`instance`、`config`、`targets`、`parameters`、`declared_parameters`、`meshes`、`context`；响应为 `{"commands": [...]}` 或 `{"error": "..."}`，单次请求与响应上限均为 16 MiB。
- **多语言通用命令**：覆盖 `structure`、`set`/`copy`/`delete`/`parameter_keys`、`mesh_opacity`/`mesh_positions`/`canvas_geometry`/`canvas_topology`/`canvas_create_warp`/`canvas_create_rotation`/`warp`、`canvas_create_glue`/`canvas_glue_edit`/`path_put`/`path_delete`、`vertex_group_put`/`vertex_group_delete`、`physics`/`motion`。非共享新增对象使用确定性 ID：`modifier:<实例ID>:<局部名称UTF-8十六进制>`（或清单批准的 `derivedOutputs`）。

---

## 7. JVM 契约演进接口（`:algorithm-api`）

| 接口 / 契约 | 能力协商 | 核心职责 |
| --- | --- | --- |
| `InProcessModifierModule` | `jvm-inprocess-v1` | 进程内 JVM 插件入口（须为 Kotlin `object` 单例或提供无参构造函数），通过 `entrypointClass` 声明并注册算法实现 |
| `ModifierAlgorithmPlugin` | 基础 | 接收只读 `RigIR`、`RigModifierInstance` 与取消检查 `checkpoint`，返回候选 `RigIR`（不得原地修改输入数组） |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | 接收不可变 `ModifierAlgorithmContext`（`values` 上限 1 MiB，`resources` 单项 64 MiB、最多 10000 项、总计 512 MiB） |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | 返回 `ModifierModelChanges`（显式声明新增/更新/删除/复用及预期旧值，对象操作上限 10000、单载荷 64 MiB） |
| `ModifierSourceInputs` | `source_layers/1` | 传递源图层元数据、非预乘 RGBA8 像素与 `to_model` 仿射矩阵 |
| `SourceArtworkViewV1` | `source_artwork/1` | 冻结的只读源图元数据快照（`source_artwork_v1`） |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | 通过 `ModifierEvaluationInput` 按需读取对象并记录精确 `reads` 集合，支持细粒度缓存复用 |
| 显式上游能力 | `contextVersion: 2` | 通过 `ModifierAlgorithmContext.upstream` 传递前置提供者身份、配置与包引用 |
| 生成图像输出 | `model_changes_v2` | 通过 `ModifierModelChanges.rasters` 提交新增网格、RGBA8 像素与路径，由宿主统一分配图集页（单资源 64 MiB，整批 256 MiB） |

---

## 8. 隔离、缓存与故障语义

- **校验与提交**：宿主合并插件结果后统一执行结构、数值、写入范围、输出 ID、冲突与覆盖检查；所有变更须经隔离候选与 CAS 事务提交。
- **失败隔离**：未固化实例求值失败或外部进程崩溃时，仅该实例不发布结果且其下游依赖暂停，无关实例继续求值；无效请求、取消或破坏已固化内容的修改拒绝整次提交。
- **缓存边界**：插件目录快照、依赖解析与按读取集合的求值缓存均按内容摘要与实际读取值校验；插件卸载、停用或信任撤销不会绕过可用性检查。
