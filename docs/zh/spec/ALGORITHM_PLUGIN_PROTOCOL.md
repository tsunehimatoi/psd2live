<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [한국어](../../ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [日本語](../../ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

# 算法插件协议与契约

[文档目录](../../README.md) · [算法插件指南](../guide/ALGORITHM_PLUGINS.md) · [中立绑定 IR 与导出目标](EXPORT_TARGETS.md)

本规范定义 PSD2Live 算法插件的模块边界、清单格式、工作进程通信协议与 JVM 契约。

---

## 1. 模块边界与内置包架构

- **MIT 契约层**：`:algorithm-api`（版本 `1.10.0`）仅依赖 `:format-model` 与 `kotlinx-serialization-json`，不得依赖产品主模块、Umamo、Compose、工程或历史。`:algorithm-worker` 提供独立常驻 JVM 工作进程入口 `AlgorithmWorker.run(...)`。
- **内置算法模块**：
  - 独立打包模块：`:algorithms:physics`、`:algorithms:motion`、`:algorithms:swing`、`:algorithms:simulation`、`:algorithms:geometry`（均通过 `:algorithms:<name>:pluginPackage` 构建）与 `:algorithms:shadow`（`:algorithms:shadow:pluginPackages`）。
  - 共享运行时绑定模块：`:algorithms:binding` 通过 `:algorithms:binding:pluginPackages` 产出单一共享 `shared/runtime.jar`（入口 `ExpressionWorker`）与各绑定类型的轻量 `<slug>/plugin.json` 清单。绑定修改器使用规范 facade `version = 1`（`rig.scaffold` 保留 `v1` 与 `v2`）。
  - 其中依赖引擎的 GPL 模块（`:algorithms:binding`、`:algorithms:swing`、`:algorithms:simulation`）通过 `:umamo-ir-bridge` 的 `PuppetIr` 转换 IR，不依赖 `:targets:cubism` 或专有 Cubism SDK。
- **执行方式**：与当前随附包内容摘要完全匹配的内置实例直接在应用进程内求值；历史版本包与第三方包在常驻工作进程中求值。

---

## 2. 插件清单（`plugin.json`）

包根目录必须包含 `plugin.json`：

- **身份与协议**：`protocol`（`1` 或 `2`）、`id`、`version`（语义版本）、`name`。
- **启动命令（`commands`）**：按平台键（如 `windows-x86_64`、`linux-x86_64`、`macos-arm64`）或通用 `jvm`（如 `["$JAVA", "-jar", "worker.jar"]`）声明参数数组，直接执行不经 shell。
- **文件完整性（`files`）**：列出全部载荷的相对路径与 SHA-256；禁止越界路径、符号链接及未列出文件。
- **算法声明（`algorithms`）**：
  - `type` 须以 `<包ID>/` 开头；可附 `aliases`（用于兼容稳定类型名）与整数 `version`。
  - `targets`、`requires`、`provides`（能力别名）、`exclusiveFamily`。
  - `reads`、`writes`、`composableKinds`：声明读写组件范围（如 `mesh`、`deformer`、`parameter`、`part`、`hierarchy`、`relations`、`glue`、`physics`、`motion`、`textures`、`canvas`、`authoring`、`hit_areas`、`rest_pose`、`advanced` 或 `*`）。
  - `configSchema` 与 `defaults`。
  - 可选 `contextVersion`（默认 `1`；设为 `2` 时接收显式上游能力快照）。
  - 可选 `parameters`：声明共享标准参数的 `id/name/min/max/default`（须兼容上游同名定义）。
  - 可选 `derivedOutputs`：声明确定性派生对象命名规则（`kind`、`localName`、`prefix`、`suffixes`、`numbered`），宿主仅接受规范前缀与 `_2.._10000` 编号后缀。
- **包级关系**：可选 `dependencies` 与 `conflicts`（支持 `minimum`、`maximum`、`exact` 语义版本范围）。

---

## 3. 工作进程通信协议

宿主按命令与包摘要池化常驻工作进程；同一进程串行处理请求，超时或异常时重建进程；取消执行中的请求会终止进程且不提交部分结果。标准输出仅用于协议传输，日志须写入标准错误。

### `protocol: 1`（NDJSON + 资源目录）

- 每次请求与响应各占一行 UTF-8 JSON。
- 二进制载荷以内容寻址文件存于 `PSD2LIVE_PLUGIN_RESOURCES` 目录，引用格式为 `{"sha256": "...", "bytes": N}`。

### `protocol: 2`（二进制分帧，零临时文件）

- 适用于原生二进制与高性能插件；宿主启动进程时设置 `PSD2LIVE_PLUGIN_PROTOCOL=2`。
- 帧格式为 `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*`。
- 二进制引用改为内联键 `{"inline": "<key>", "bytes": N}`，避免落盘与重复哈希。

### 请求与响应结构

- **请求**：包含 `protocol`、`id`、`method`、`type`、`version`、`instance`（及 JVM 完整 `invocation`）、`config`、`targets`、`capabilities`、按读写范围裁剪的模型增量索引（`reset`/`changed`/`removed`/`mesh_order`/`deformer_order`）、可选便携视图（`meshes`/`parameters`，小端 `f32le` 缓冲）及可选 `context`。
- **响应**：回显 `protocol` 与 `id`，并返回以下四者之一（互斥）：
  1. `commands`：声明式编辑命令数组。
  2. `objects`：增量对象差异（`changed`/`removed`/`mesh_order`/`deformer_order`，单资源上限 64 MiB，总计 512 MiB）。
  3. `changes`：结构化模型变更（需协商 `model_changes_v1` 或 `model_changes_v2`）。
  4. `error`：结构化错误信息。

---

## 4. 命令协议（多语言通用）

外部工作进程可返回隔离候选命令（不直接修改文档、历史或 UI），由宿主校验实际写入范围与不变量：

| 类别 | 命令 | 主要写入范围 |
| --- | --- | --- |
| 结构与参数 | `structure` | `parameter` / `hierarchy` / `relations` / `mesh` / `deformer` / `part` |
| 关键形与通道 | `set` / `copy` / `delete` / `parameter_keys` | `mesh` / `deformer` / `parameter` / `glue` |
| 网格与变形器 | `mesh_opacity` / `mesh_positions` / `canvas_geometry` / `canvas_topology` / `canvas_create_warp` / `canvas_create_rotation` / `warp` | `mesh` / `deformer` / `hierarchy` / `authoring` |
| Glue 与路径 | `canvas_create_glue` / `canvas_glue_edit` / `path_put` / `path_delete` | `glue` / `authoring` |
| 顶点权重组 | `vertex_group_put` / `vertex_group_delete` | `authoring` |
| 物理与动作 | `physics` / `motion` | `physics` / `motion` |

非共享新增对象统一使用确定性 ID：`modifier:<实例ID>:<局部名称的UTF-8十六进制>`（或清单批准的 `derivedOutputs`）。

---

## 5. JVM 契约演进接口（`:algorithm-api`）

| 接口 / 契约 | 能力协商 | 核心职责 |
| --- | --- | --- |
| `ModifierAlgorithmPlugin` | 基础 | 接收只读 `RigIR`、`RigModifierInstance` 与取消检查 `checkpoint`，返回候选 `RigIR`（不得原地修改输入数组） |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | 接收不可变 `ModifierAlgorithmContext`（`values` 元数据上限 1 MiB，`resources` 单项上限 64 MiB、最多 10000 项、总计 512 MiB） |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | 返回 `ModifierModelChanges`（显式声明新增/更新/删除/复用及预期旧值，对象操作上限 10000、单载荷上限 64 MiB） |
| `ModifierSourceInputs` | `source_layers/1` | 传递捕获的源图层元数据、非预乘 RGBA8 像素与 `to_model` 仿射矩阵（像素坐标 Y 向下） |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | 通过 `ModifierEvaluationInput` 按需读取对象并记录精确 `reads` 集合，支持细粒度结果缓存复用（上限 10000 项） |
| 显式上游能力 | `contextVersion: 2` | 通过 `ModifierAlgorithmContext.upstream` 传递已解析的前置提供者身份、配置与包引用 |
| 生成图像输出 | `model_changes_v2` | 通过 `ModifierModelChanges.rasters`（`ModifierRasterOutput`）提交新增网格、RGBA8 像素与路径，由宿主统一分配图集页（单资源 64 MiB，整批 256 MiB，需声明 `mesh`/`part`/`hierarchy`/`textures`/`authoring` 写入范围） |

---

## 6. 隔离、缓存与故障语义

- **校验与提交**：宿主合并插件结果后统一执行结构、数值、写入范围、输出 ID、冲突与覆盖检查；所有变更须经隔离候选与 CAS 事务提交。
- **失败隔离**：未固化实例求值失败时，仅该实例不发布结果且其下游依赖暂停，无关实例继续求值；无效请求、取消或破坏已固化内容的修改拒绝整次提交。
- **缓存边界**：插件目录快照、依赖解析与按读取集合的求值缓存均按内容摘要与实际读取值校验；插件进程退出、停用或卸载时不会绕过可用性检查。
- **指标边界**：算法生成、工作进程通信与同步烘焙耗时属于独立指标，不可与画布 GPU 读回或窗口呈现耗时直接相加。
