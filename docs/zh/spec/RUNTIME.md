<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/spec/RUNTIME.md) · [한국어](../../ko/spec/RUNTIME.md) · [日本語](../../ja/spec/RUNTIME.md)

# PSD2Live 运行时

[文档目录](../../README.md) · [`.p2lrt` 2.0 格式](P2LRT_V2.md) · [导出目标](EXPORT_TARGETS.md)

`runtime/` 是独立的 Rust 库（MIT），用于播放 PSD2Live 编译的 `.p2lrt` 模型（参数驱动变形、物理与动作片段），并通过 C ABI 提供给其他语言和引擎调用。编辑器经 `:format-eval`（JDK 25 Foreign Function & Memory API）调用同一个库。

## 组成与三层架构

### 三层设计概览

`.p2lrt` 与 `p2l-runtime` 采用分层设计，关闭扩展与宿主覆盖时与核心求值逐位一致：

1. **核心等效层与附属数据（Cubism-equivalent Core + Sidecars）**：涵盖参数、Warp/旋转/混合形变形器、网格、Glue、绘制树、摆锤物理（`PHYS`）、动作片段、程序化行为与附属块（`EXPR`/`HITA`/`UDAT`/`POSE`/`CEXT`）。关闭扩展与覆盖时与 `.moc3` 求值逐位一致，并可通过可选净室 `cubism-host` 以同一套 API 加载用户自带核心的 `.moc3` 模型。
2. **宿主覆写与细粒度控制层（Low-level Host Overrides）**：面向宿主运行时编排与编辑器直连，提供分阶段更新（`p2l_update_stages`）、参数覆盖（`p2l_set_parameter_override`）、`Rig`/`Part`/`Mesh` 级透明度与颜色覆盖、网格绘制顺序与点击策略覆盖、批量清除与参数复位（`p2l_clear_overrides`、`p2l_reset_parameters`）、O(1) `*_index` 查表、占据矩形簇（`p2l_occupied_rects`）、休眠遥测（`p2l_frame_telemetry`）以及自定义分配器（`p2l_set_allocator`）。
3. **可选高级扩展与跨层渲染器（Optional Extensions & Renderers）**：在 [P2LRT_V2.md](P2LRT_V2.md) 定义的 `H1`–`H6` 挂点上按需挂载原生骨骼与蒙皮（`BONE`/`SKIN`）、XPBD 布料模拟与碰撞（`SIMS`/`COLL`/`MCOL`/`WALL`）、逻辑图虚拟机（`GRPH`）及动态外部表面（`SURF`），并由横跨各层的 CPU 软件光栅（`p2l_render`）与 6 大原生 GPU 后端统一绘制。

### 组件与构建

| 部分 | 位置 | 许可证 |
| --- | --- | --- |
| `.p2lrt` 写出与导出目标 `p2lrt` | `:targets:runtime`（`P2lrt`、`P2lrtTarget`） | MIT |
| 读取、求值、物理、动作片段、C ABI | `runtime/`（crate `p2l-runtime`，cdylib + staticlib） | MIT |
| C 头文件 | `runtime/include/p2l_runtime.h` | MIT |
| JVM 绑定 | `:format-eval`（`P2lRuntime`、`NativeGeometryEvaluator`） | MIT |
| 网页播放器 | `:targets:web`（导出目标 `web`：页面、`p2l.js`、WASM 构建） | MIT |
| Godot 4 节点 `P2LCharacter` | `runtime/godot/`（GDExtension，Godot 4.3+），演示工程 `runtime/godot/demo/` | MIT |

- **构建与特性裁剪**：在 `runtime/` 运行 `cargo build --release` 生成动态库（Windows 为 `p2l_runtime.dll`，Release 配置默认开启 LTO 与 `strip = "symbols"`）。默认特性为 `["host-allocator", "gpu-all"]`，其中 `gpu-all` 包含 6 个细粒度 GPU 后端特性（`gpu-d3d12`、`gpu-d3d11`、`gpu-metal`、`gpu-opengl`、`gpu-vulkan`、`gpu-software`）；可通过 `--no-default-features` 按需保留单个或多个后端，或仅启用 `--features host-allocator` 构建不含 GPU 后端的 `-lite` 版本（未启用的 `p2l_gpu_create_*` 仍保留 ABI 兼容桩并返回 `NULL`）。Godot 4 扩展（`runtime/godot/Cargo.toml`）默认使用 `default-features = false`。Gradle 的 `buildRuntime` 在存在 `cargo` 时自动构建并打包，缺失时经 `fetchPrebuiltRuntime` 下载匹配哈希的预编译库或回退编辑器求值器。`P2lRuntime.locate()` 依次查找系统属性 `psd2live.runtime.library`、环境变量 `PSD2LIVE_RUNTIME`、系统属性 `psd2live.runtime.dir`、应用资源目录与 `java.library.path` 中的绝对路径目录（不搜索当前工作目录）。
- **编辑器集成与独立桌面宿主库（`native/desktop-host`）**：
  - 导出烘焙（Spine、DragonBones、glTF、Unity）优先经 `NativeGeometryEvaluator` 求值；软件预览经 `NativePreview` 在后台编译后切换至运行时（`-Dpsd2live.preview.runtime=false` 可关闭）。
  - 桌面编辑画布与预览视口由纯净 `p2l-runtime` 原生 GPU 后端（Windows Direct3D 12 / Direct3D 11、macOS Metal、OpenGL 3.3 / ES 3.0、Vulkan 1.1+ 及软件回退）按头文件合成规则驱动 2D 分层网格场景；桌面 GUI 专用的 Skiko 窗口互操作探测与零拷贝 GPU 编辑器矢量叠加层独立位于 `native/desktop-host/`（`psd2live_desktop_host`，由 `buildDesktopHost` / `fetchPrebuiltDesktopHost` 构建或拉取，仅随桌面端打包，绝不进入无头发行包或 MIT `p2l-runtime`）。高级模式开启蒙皮与精确链接，预览物理开关控制 `p2l_update_stages(dt, P2L_STAGE_SIM)` 推进实时模拟，工作区已合成的物理直接保留且不重复计算。
  - 另提供基于 `p2l-runtime` 的独立轻量跨平台预览器 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)（MIT，无需 JVM）。

## `.p2lrt` 格式概览

小端二进制，紧凑存储编译后的 IR（画布、参数、父级在前的变形器、部件、网格、Glue、绘制树、贴图页、物理组、动作片段与参数角色），对象引用均为索引：

- 默认写出版本 2（块目录、16 字节对齐、CRC、字符串表、编码数组、`PGUI` / `META`、核心原生原语 `BONE` v2 / `INFL` / `SLCE` 与可选扩展块，完整规范见 [P2LRT_V2.md](P2LRT_V2.md)）；
- 导出选项 `v1` 写出版本 1 单一顺序流；`compress`（加 `zstd` 选 zstd）压缩可缩小块；`compact_floats` 以 `f16` / `unorm16` 压缩位置与 UV；`strip_names` 剥离显示名；`hidden_parts` / `hidden_meshes` / `guide_parts` 经共享可见性裁剪过滤隐藏对象；
- 读取器（`runtime/src/rig/`、`container.rs`）同时支持 v1 与 v2 并解析为同一内存结构 `Rig`，严格校验越界、对齐与长度，跳过未知可选块，拒绝未知必需块。

## 求值规则

输出每个网格在画布像素坐标（y 向下）中的顶点、透明度、乘算/屏幕色与绘制顺序：

- **参数**：钳制到合法范围；循环参数仅回绕范围之外的值，两端保持原值。
- **关键形网格**：多线性插值；距某关键点小于 0.001 时直接取该点；稀疏网格缺失格点按零形状计入且不重分权重；标志通道取不大于当前值的关键点。
- **Warp**：单位正方形内按双线性或 `(1,0)–(0,1)` 对角三角插值；外部在 `[-2, 3]²` 内以虚拟外层格子延伸，更远处退回四角平均仿射框架。
- **旋转变形器**：角度为关键形角度加基准角。父级为旋转时叠加变换、角度与缩放（父级垂直翻转或负缩放额外转 180°）；父级为 Warp 时保持刚性框架，原点经格子映射，角度跟随原点上方 0.1 处的 v 方向，缩放继承上方最近旋转。
- **混合形**：按参数在相邻关键点间线性混合（中性与空关键点不贡献），权重乘以限制参数的分段线性系数，叠加相对默认姿势的差值。
- **透明度、Glue 与绘制顺序**：普通变形器级联保留非负累乘透明度（不提前钳制上限），在混合形变形器及最终网格/切片输出处钳制到 `[0, 1]`（部件透明度不计入网格透明度，零透明度离屏隔离组直接剔除）；Glue 在全部变形后按权重乘强度互拉顶点（支持 Cubism v5+ 胶水混合形状）；绘制树按各组子项求值后的绘制顺序排序（加 0.001 后取整，同值保持树序），隐藏网格不绘制。

## 高级模式、物理、动作与程序化行为

- **高级模式**（默认关闭，经 `p2l_set_advanced` 开启；关闭时与核心求值逐位一致，布局见 [P2LRT_V2.md](P2LRT_V2.md)）：
  - 运行时蒙皮（`P2L_SKIN`）：两骨线性混合加键间弧线修正，键上与烘焙完全一致；支持虚拟骨骼与 `p2l_bone_*` 查询；
  - 精确链接（`P2L_EXACT_LINKS`）：共圆枢轴按圆弧插值；
  - 实时模拟与碰撞（`P2L_SIM` / `P2L_COLLISION`）：以与编辑器一致的 XPBD 求解器实时运行已烘焙模拟；支持圆、渐变胶囊与 ArtMesh CCD 碰撞体，提供三种碰撞模式（`Exclude` 扫掠 2D 排斥、`SideEnvelope` 2.5D 侧边包络、`OneWayFloor` 单向托举面），绑定网格的碰撞体端点支持随网格旋转的局部偏移以延申至不完整网格外侧；并支持交互式软抓取（`p2l_sim_grab_*`）与自动衰减的外力惯性（`p2l_inject_external_force`）。
- **物理**：兼容 Cubism `physics3.json` 语义（中点归一化、固定步长插值、仅角度输出带缩放、超 5 秒清零），支持纵向（Y）输入输出（`PHYS` v2）、自定义重力/风力（`PHYS` v3）、运行时风力覆盖（`p2l_physics_wind`）与稳定化（`p2l_physics_stabilize`）。
- **动作片段**：支持线性、受限 Bezier、阶梯与反阶梯曲线；单层播放支持余弦缓动交叉过渡，多层播放最多支持 `P2L_MAX_LAYERS`（16）层与优先级管理。
- **程序化行为与逻辑图**：支持眨眼（`EyeBlink`、`p2l_blink_settings`，表情闭眼时自动抑制眨眼）、呼吸（`Breath`）、视线跟随（`look_at`，大角度转头时自动衰减防穿帮）与口型同步（`lip_sync` / `p2l_lip_sync_samples`）；可选逻辑图虚拟机（`GRPH`）以零堆分配执行 AOT 字节码与防跳变状态机。更新顺序为：动作片段 → 逻辑图 → 表情 → 程序化行为 → 物理 → 变形与实时模拟。

## C ABI（当前版本 1.10）

头文件中 `P2L_ABI_VERSION_MAJOR = 1`、`P2L_ABI_VERSION_MINOR = 10`，宿主通过 `P2L_ABI_COMPATIBLE(p2l_abi_version())` 检查兼容性（共导出 219 个纯净 C 函数，不包含任何 Skiko、编辑器矢量叠加或桌面私有钩子）：

- **基础流程（1.0）**：`p2l_rig_load` / `p2l_rig_load_ex` → 设置姿势（`p2l_parameter_values` / `p2l_set_parameter`）→ `p2l_update(dt)` 或 `p2l_evaluate` → 读取顶点/颜色/透明度/绘制顺序与贴图（`p2l_texture_png` / `p2l_texture_info`）。支持表情（`p2l_expression`）、点击测试（`p2l_hit_test`）、用户数据（`p2l_mesh_user_data`）与部件互斥姿势（`p2l_pose_show`）。
- **ABI 1.1**：模型与实例分离（`p2l_model_load` 跨线程只读共享 + `p2l_rig_create` 独立句柄，单句柄非线程安全）、分层更新（`p2l_update_stages`）、宿主参数覆盖层（`p2l_set_parameter_override`）、部件与隔离组命令流（`p2l_render_commands` / `p2l_part_*`）及 `PGUI` / `META` 查询。
- **ABI 1.2**：多动作层与优先级（`p2l_play_layer` / `p2l_set_layer_weight`）、`CEXT` 事件与非参数曲线（`p2l_event_*`）、多表情叠加（`p2l_expression_add` / `remove`）、整体透明度与颜色覆盖、物理风力/稳定化与行为参数控制。
- **ABI 1.3**：内置 CPU 软件渲染（`p2l_render`、`p2l_render_texture`）。
- **ABI 1.4**：逐网格变化标志（`p2l_mesh_changes`，对应 Cubism dynamic flags）、日志回调（`p2l_set_log`）与自定义宿主分配器（`p2l_set_allocator`，须在首次分配前单线程调用，由默认特性 `host-allocator` 提供）。
- **ABI 1.5–1.6**（按需启用，未用特性零开销，热路径零堆分配）：
  - **深度层级点击与镂空遮挡**：`p2l_hit_test_ex`（支持按绘制顺序穿透、1-bit 懒构建 Alpha 遮罩与 `OCCLUDER` 阻断）、`p2l_set_mesh_touch_policy` / `p2l_mesh_touch_policy`、免 GPU 回读占据矩形簇（`p2l_occupied_rects`）与网格包围盒（`p2l_mesh_bounds`）；
  - **逻辑图与状态机 VM**：`p2l_graph_*` 输入读写与 `p2l_state_machine_*` 状态查询/切换，对应编辑器双模式逻辑图面板；
  - **交互式布料物理与碰撞**：外力瞬态惯性注入（`p2l_inject_external_force`）、软抓取拉扯（`p2l_sim_grab_begin` / `move` / `end` / `tension`）与 ArtMesh CCD 碰撞注册（`p2l_sim_add_mesh_collider` / `clear`）；
  - **内生动态表面与着色器**：零拷贝外部纹理绑定（`p2l_surface_bind_texture`）、3×3 平面单应性矩阵（`p2l_surface_homography`）、遮挡感知屏幕/UV 双向坐标桥接（`p2l_surface_screen_to_uv` / `uv_to_screen`）及 OpenGL 3.3 Core / OpenGL ES 3.0 内置着色器源码（`p2l_gl_shader_source`）；
  - **常驻低功耗遥测**：`p2l_frame_telemetry` 输出全局收敛状态、距下次内部事件的休眠唤醒毫秒数及本帧脏区。
- **ABI 1.7–1.8（原生跨平台 GPU 渲染与移动端 Host）**：
  - **ABI 1.7**：原生同设备/同队列 **Metal** 与 **Direct3D 12** GPU 渲染后端（及用于无头/无驱动环境的参考软件 GPU 后端），支持零拷贝模型预览与二进制画布/图集场景流（预编译 DXBC 与 `.metallib` 着色器）；
  - **ABI 1.8**：新增原生 **OpenGL 3.3 Core / OpenGL ES 3.0**（含标准 `p2l_gpu_target_gl_framebuffer`）、**Direct3D 11** 与 **Vulkan 1.1+** GPU 渲染后端，纯净聚焦 2D 分层网格场景，并补齐 **iOS Metal** 及 Android / iOS / HarmonyOS NEXT 的可选 Cubism Host 支持。
- **ABI 1.9**：
  - **完整矩阵绘制**：新增 `p2l_gpu_draw_rig_transform`，在 GPU 上以与 `p2l_render` 相同的完整矩阵（`[a, b, c, d, tx, ty]`）绘制模型，可任意平移、缩放、旋转与镜像；矩阵含 NaN 或无穷大时返回 `false`。仅含缩放与偏移的 `p2l_gpu_draw_rig` 保持不变。
  - **表情优先级**（`p2l_set_expression_priority`）：无论以何种顺序启用（包括由逻辑图启用），表情均按优先级从低到高依次叠加；优先级相同时（默认均为 0），后启用的后叠加。优先级属于单个 rig 实例，可在表情播放期间修改，且不会重新开始淡入淡出。`p2l_expressions_playing` 仍按启用先后列出。
  - **淡出途中重新启用表情**：表情尚在淡出时再次启用（`p2l_expression`、`p2l_expression_add` 或逻辑图），会从当前剩余权重继续，并在完整的淡入时间内升至 1，不会先回落；若停用与再次启用之间没有调用 `p2l_update`，则如同从未停用，继续播放。若在它之后启用了相同优先级的其他表情，且后者仍在播放或淡出，则改为从 0 重新淡入并叠加在后者之上，剩余部分在原位置继续淡出。
  - **未生效的蒙版**（`p2l_mesh_changes` 中的 `P2L_MESH_INACTIVE`）：当参数值超出网格形状、上级变形器或所属部件的关键形范围，或上级骨骼被停用时，该网格未生效，也不再起蒙版作用；`p2l_render`、GPU、Web 与 Godot 的结果一致，自行绘制蒙版的宿主应跳过它。隐藏或全透明的网格仍然作为蒙版生效。Cubism `.moc3` 模型从不报告该标志，其蒙版无论参数值如何都会剪贴。
- **ABI 1.10**：
  - **逐网格透明度与绘制顺序覆盖**：新增 `p2l_set_mesh_opacity` / `p2l_mesh_host_opacity` 与 `p2l_set_mesh_draw_order` / `p2l_mesh_host_draw_order`，支持宿主在不修改源关键形的前提下覆写单个网格的透明度或绘制顺序（传入非有限值 `NaN` 即清除覆盖并恢复求值顺序，含隔离组边界约束与变化标志同步）。
  - **批量清除覆盖与参数复位**：新增 `p2l_clear_overrides(rig, mask)`（配合 `P2L_OVERRIDE_PARAMETERS`、`P2L_OVERRIDE_OPACITY`、`P2L_OVERRIDE_COLORS`、`P2L_OVERRIDE_DRAW_ORDER`、`P2L_OVERRIDE_TOUCH` 与 `P2L_OVERRIDE_ALL` 位标志）及 `p2l_reset_parameters(rig)`，一次性恢复宿主覆盖或重置所有参数至默认值。
  - **O(1) ID 转索引查表套件**：新增 `p2l_clip_index`、`p2l_mesh_index`、`p2l_part_index`、`p2l_bone_index`、`p2l_expression_index`、`p2l_hit_area_index`、`p2l_surface_index`，并与既有 `p2l_parameter_index` / `p2l_graph_input_index` 统一走惰性哈希索引表实现 O(1) 查找（同名项保持首次匹配语义）。
  - **宿主颜色与表情状态回读**：新增 `p2l_mesh_host_colors` / `p2l_part_host_colors` 查询当前乘算/屏幕色覆盖，以及 `p2l_expression_weight` / `p2l_expression_priority` 读取表情实时淡入淡出权重与宿主优先级。
  - **Unity / .NET 封装扩展**：`P2l.cs` 的 `P2lRig` 补充参数覆盖、批量清除、各类 O(1) 索引查询、多层动作、表情权重/优先级、部件与网格透明度/颜色/绘制顺序覆盖及点击测试等高层方法。
- **安全边界**：所有函数接受空句柄；内部 panic 不跨 FFI 展开，句柄转为失效状态并由 `p2l_rig_failure` 报告原因（WASM 目标除外）。

## 渲染架构、软件渲染与多平台集成

- **渲染方式**：运行时支持两种渲染路径——调用内置跨平台原生 GPU 后端（`p2l_gpu_*`：Direct3D 12、Direct3D 11、macOS/iOS Metal、OpenGL 3.3 Core / OpenGL ES 3.0、Vulkan 1.1+ 及软件 GPU 参考后端），或由宿主提取求值几何并按 `p2l_runtime.h` 开头定义的预乘浮点合成规则自行绘制（与 `:format-compile` 的 `SoftwareRasterizer` 一致，覆盖全部 18 种颜色混合模式、Porter-Duff 透明度模式、按纹理 alpha 的正反相遮罩与嵌套隔离组）。
- **CPU 软件渲染（`p2l_render`）**：将最近一次求值光栅化到 RGBA8 缓冲，内置非隔行 PNG 解码，KTX2 与外部贴图页经 `p2l_render_texture` 提供，适合无自带 GPU 渲染器的宿主或缩略图/校验场景。
- **预编译分发**：
  - **独立 MIT 发行包（[`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)）**：每次版本均同时提供标准纯 `.p2lrt` 与 `-cubism-host` 两种变体，覆盖完整版（`gpu-all`）与精简 `-lite`（仅求值 + CPU `p2l_render`，无内嵌 GPU 后端）C/C++ 桌面 SDK（Windows x64/arm64、macOS universal2、Linux x86_64/aarch64 glibc 与 `musl` 静态库）、Android NDK（`arm64-v8a`、`armeabi-v7a`、`x86_64`）、iOS `P2lRuntime.xcframework`（`arm64` 真机 + `arm64`/`x86_64` 通用模拟器）、Web/WASM、Godot 4.3+ 插件（桌面 + Android，`default-features = false` 精简构建）与 Unity UPM（桌面 + Android + iOS）。
  - **PSD2Live 内置与源码缓存**：PSD2Live 桌面版捆绑原生 `p2l_runtime`（默认含 `cubism-host`）与独立 `psd2live_desktop_host`，6 平台无头便携包仅捆绑 `p2l_runtime`（不含 `psd2live_desktop_host`）；主仓库滚动预发布标签 `runtime-prebuilt` 另提供 Windows / Linux / macOS（`x86_64` 与 `aarch64`）全 6 平台的 `p2l_runtime` 与 `psd2live_desktop_host` 预编译动态库供无 Rust 工具链的源码构建自动下载。
- **语言与平台绑定**（详见 [`runtime/bindings/README.md`](../../../runtime/bindings/README.md)）：
  - **C/C++**：头文件与 `runtime/examples/c/render_example.c`；
  - **.NET / Unity**：`bindings/csharp/P2lNative.cs`（自动生成全部 219 个 P/Invoke 声明）、`P2l.cs` 与软件渲染组件 `bindings/unity/P2LCharacter.cs`；
  - **Android / iOS**：`runtime/build_android.sh` 使用 NDK 构建 `arm64-v8a` / `armeabi-v7a` / `x86_64` 的 `libp2l_runtime.so`，CI 同步构建 iOS XCFramework；
  - **Web**：导出目标 `web` 输出 `index.html`、`p2l.js`（ES 模块 `P2LPlayer`）与 `p2l_runtime.wasm`（修改运行时后经 `./gradlew :targets:web:updateWasm` 更新），WebGL 完整实现全部混合模式、遮罩、隔离组与高级模式切换；
  - **Godot 4**：`runtime/godot/` 提供 `P2LCharacter` 节点，按头文件规则经着色器与离屏视口实现全部混合模式、正反相遮罩与嵌套隔离组。

### 平台与 GPU 后端兼容性矩阵（ABI 1.10）

| 后端 | Windows | Linux | macOS | Android | iOS | HarmonyOS NEXT | Web |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Direct3D 12** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Direct3D 11** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Metal** | — | — | ◇<sup>3</sup> | — | ~<sup>5</sup> | — | — |
| **OpenGL 3.3 / ES 3.0** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ◐<sup>6</sup> |
| **Vulkan 1.1+** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3,7</sup> | ◐<sup>4</sup> | ~<sup>5,7</sup> | ~<sup>5</sup> | — |
| **软件光栅** *（`p2l_render` / SW GPU）* | ●<sup>1</sup> | ●<sup>2</sup> | ◇<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ~<sup>6</sup> |

> **符号说明：** `●` 实测 + CI 通过 · `◐` 真机/实卡实测通过（CI 覆盖编译） · `◇` 仅 CI 自动化验证 · `~` 理论兼容（已实现并可编译，待真机实测） · `—` 不支持 / 不兼容。
>
> <sup>1</sup> **Windows**：已在独显与核显双显卡环境实测；CI 另在 WARP 下自动验证 D3D12、D3D11 与软件光栅。  
> <sup>2</sup> **Linux**：已在独显环境实测；CI 在 x86_64 与 ARM64 上通过 Xvfb（Mesa llvmpipe）与 Mesa Lavapipe 自动验证。  
> <sup>3</sup> **macOS**：CI 在 Apple Silicon（启用 Metal API Validation）与 Intel 节点上自动验证 Metal 与软件光栅；macOS OpenGL 已被系统弃用，推荐优先使用 Metal。  
> <sup>4</sup> **Android**：已在 `arm64-v8a` 真机实测（含可选 `cubism-host` 动态加载）；发行 CI 交叉编译 `arm64-v8a`、`armeabi-v7a` 与 `x86_64`。  
> <sup>5</sup> **iOS 与 HarmonyOS NEXT**：iOS 由发行 CI 交叉编译 `P2lRuntime.xcframework`（真机 + 模拟器）；HarmonyOS NEXT 已实现 GLES 3.0 / Vulkan / 软件光栅与可选 Host 路径；二者均待真机实测。  
> <sup>6</sup> **Web**：浏览器端经 `p2l.js`（WebGL）+ `p2l_runtime.wasm` 实测可用，CI 校验 WASM32 编译；原生 `p2l_gpu_*` 后端不适用于 WASM32，CPU `p2l_render` 在 WASM32 下已导出并编译。  
> <sup>7</sup> **MoltenVK**：macOS / iOS 端 Vulkan 经 MoltenVK 适配（`libMoltenVK.dylib` / `libvulkan.1.dylib` 或宿主传入 `vkGetInstanceProcAddr`）。
