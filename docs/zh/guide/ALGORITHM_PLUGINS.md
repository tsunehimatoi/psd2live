<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/guide/ALGORITHM_PLUGINS.md) · [한국어](../../ko/guide/ALGORITHM_PLUGINS.md) · [日本語](../../ja/guide/ALGORITHM_PLUGINS.md)

# 算法插件

[文档目录](../../README.md) · [操作速查](USER_GUIDE.md) · [插件协议与契约](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 接口](../agent/MCP_AUTHORING.md)

预设中的每个修改器都通过算法插件求值。内置与轻量 JVM 插件可在进程内热插拔运行；WebAssembly 插件运行在无文件与网络权限的内存沙箱中；重型 AI / Python / GPU 插件运行在隔离的外部进程中。一个安装包可包含多个算法。

---

## 1. 安装与管理插件

打开 **设置 → 算法插件**，支持三种来源：

- **ZIP 安装包**：点 **浏览** 选择可信的 `.zip` 文件，再点 **安装**。
- **本地目录**：直接填写已构建好的插件目录路径。
- **Git 地址**：支持 `https://`、`ssh://` 或 `git://`，可附带分支、标签或完整提交号；仓库根目录须为已构建的插件包（不拉取子模块、不运行安装脚本、不在本机编译源码）。

> [!NOTE]
> - 私有 HTTPS 仓库需事先为 Git 配置非交互凭据助手；SSH 需确保应用进程可访问身份文件（或 `SSH_AUTH_SOCK`）与 `known_hosts`。
> - 插件运行本地代码，进程隔离不等于安全沙箱，请只安装可信来源的插件包。

### 启用、停用与卸载

- **安装目录与共享资源**：外部插件默认安装在 `~/.psd2live/plugins`，启用状态记入本机偏好；重型 AI / Python 插件所需的模型权重与运行环境分别共享存放在 `~/.psd2live/models` 与 `~/.psd2live/runtimes`，不会随工程重复复制。
- **随工程携带轻量插件**：保存 v3 `.psd2live` 工程时，体积不超过 10 MB 的第三方轻量插件会自动随工程打包携带，打开后无需手工重新安装；重型外部插件仅记录资源引用，不增大工程体积。
- **未受信任的内嵌插件确认**：打开包含未在已验证清单中内嵌插件的工程时，程序会先以安全的物化结果模式打开（不执行任何内嵌代码），并弹出 **未受信任的内嵌插件** 对话框列出插件名称、版本与 SHA-256。可选择 **仅保留物化结果**（正常预览、编辑其他部位并导出），或在确认来源可信后点击 **信任并启用**。
- **卸载、缺失与外部重型插件回退**：卸载普通插件后，工程中的修改器实例与覆盖仍会保留，但显示 **插件缺失** 且下游受影响的修改器暂停；重新安装相同版本与摘要的包即可恢复。对于未在本机安装模型或运行时的重型外部插件，工程会使用已保存的物化结果，预览、编辑其他部位与导出均可正常进行，仅在需要重新运行该修改器时才需安装对应本地资源。
- **内置算法**：应用自带的内置算法包（覆盖 `binding`、`physics`、`motion`、`swing`、`simulation`、`geometry`、`shadow`）可独立启停，但不能删除应用自带文件。
- **状态刷新**：安装、启停或卸载后，已打开的工程会在后台自动刷新求值，不追加历史节点。

### 添加到模型

1. 在 **编辑** 工作区选中目标对象（如网格）。
2. 打开右侧 **预设 → 添加预设 → 算法插件**（或 **自定义扩展**），选择已启用的插件并确认。
3. 若状态显示 **出错自动停用**，可在实例详情中查看错误日志；练习时直接 `Ctrl+Z` 撤销即可。

---

## 2. 从模板编写第一个插件

使用内置 MCP 开发工具可快速生成、构建并热更新 Kotlin 插件（需在本机安装 JDK 25 与 Gradle；若提示缺少 Gradle，可设置环境变量 `PSD2LIVE_GRADLE_BIN` 后重启应用）。

1. 在 **设置 → MCP** 获取本机连接信息，并按 [MCP 接口](../agent/MCP_AUTHORING.md) 配置 `tools/mcp_proxy.py`。
2. 查看环境并生成插件模板（将路径替换为本机不存在或为空的绝对目录）：
   ```bash
   python3 tools/mcp_proxy.py call plugin_dev_contract '{"include_example":true}'
   python3 tools/mcp_proxy.py call plugin_dev_scaffold '{"target_dir":"/absolute/path/learn-fade","plugin_id":"learn.fade","name":"练习透明度"}'
   ```
3. 注册源码目录并构建（首次构建会自动准备插件 SDK）：
   ```bash
   python3 tools/mcp_proxy.py call plugin_dev_register '{"source":"/absolute/path/learn-fade","mode":"managed_build"}'
   python3 tools/mcp_proxy.py call plugin_dev_build '{"source_id":"<上一步返回的 source_id>"}'
   ```
4. 在编辑器选中一个网格，通过 **预设 → 添加预设 → 自定义扩展** 添加「练习透明度」（默认 `factor = 0.5`，使所选网格不透明度减半），确认效果并保存练习项目。
5. 修改生成目录中的 `PluginWorker.kt`（例如把 `mesh.opacity * factor` 改为 `mesh.opacity * factor * factor`），回到修改器详情点击 **更新代码… → 构建并应用**。
   - 构建失败时可查看构建日志，修正后重试；原版本会保持有效，直到新候选包通过求值并提交。
   - 切换版本支持 `Ctrl+Z` / `Ctrl+Shift+Z` 撤销重做，保存重开后保持生效。

### 练习构建与安装多语言示例包

仓库在 [extensions/examples/](../../../extensions/examples/README.md) 提供了六语言 Fade 示例（版本 `1.0.1`）以及 [Ribbon Curl 示例](../../../extensions/examples/ribbon-curl/README.md)。以 Kotlin 示例为例：

```bash
./gradlew buildPluginExample
python3 extensions/examples/package.py --payload build/plugin-example --output build/plugins/kotlin.zip --language kotlin --platform jvm -- '$JAVA' -jar worker.jar
```

Windows 使用 `.\gradlew.bat` 与 `python`，并保留 `$JAVA` 的字面值（由 PSD2Live 自动填入内置 Java 路径）。随后在 **设置 → 算法插件** 安装 `build/plugins/kotlin.zip` 即可。

---

## 3. 打包、分享与跨版本恢复

### 分享开发构建

使用 `plugin_dev_export` 可把已构建的 `artifact_id` 导出为可分发的 ZIP：

- ZIP 保留原 `plugin.json`、载荷、版本号与内容摘要，并在 ZIP 注释中携带依赖锁。
- 接收端先安装依赖包，再用 **设置 → 算法插件** 或 `plugin_install` 安装原 ZIP。
- 若工程的撤销分支引用了多个历史版本的插件包，需一并导出并随工程传递；平台兼容性取决于包内二进制与命令。

### 跨版本重开与排查

- 打开旧工程时，若 `modifier_stack` 报告 `missing_plugin`，先核对其中要求的包 ID、版本与摘要，再排查 `missing_dependency`。
- 用 `plugin_inspect` 检查候选 ZIP 或目录的摘要与依赖，确认匹配后再安装。同版本号的不同构建摘要不会自动互相替换。

---

## 4. 依赖、版本与冲突规则

插件系统使用三个相互独立的版本维度：

| 维度 | 位置 | 含义 |
| --- | --- | --- |
| `protocol` | `plugin.json` 根级 | 工作进程通信协议版本（`1` 或 `2`） |
| 包 `version` | `plugin.json` 根级 | 语义版本号（如 `1.2.3`、`1.2.3-rc.1+build.7`），用于依赖解析 |
| 算法 `version` | `algorithms[]` | 整数修订号，与算法类型共同唯一标识已持久化的入口 |

### 声明依赖与冲突

`dependencies` 声明包级代码前置条件，`conflicts` 声明互斥包版本（与算法级 `requires` 不同，后者要求修改器栈中已有上游算法结果）：

```json
{
  "dependencies": [
    {"id": "geometry-core", "version": {"minimum": "1.2.0", "maximum": "2.0.0"}}
  ],
  "conflicts": [
    {"id": "other-cloth", "version": {"exact": "1.0.0"}}
  ]
}
```

- `minimum` 包含下界，`maximum` 不包含上界；`exact` 不可与范围同时使用；省略 `version` 表示任意版本。
- 安装时自动选择满足范围的最高已启用版本并锁定完整传递依赖；缺依赖、循环依赖或冲突都会拒绝安装或启用（不自动下载依赖）。
- 冲突检查为双向生效；禁用或卸载被依赖的包会使下游插件暂停，恢复原内容后自动恢复可用。
- 工程在实例引用中保存 `dependencyDigests`（`包ID@版本` → 摘要），后续安装新版本不会静默替换旧工程依赖。

---

## 5. MCP 插件管理操作

GUI 与 MCP 共用同一套插件管理服务，常用操作如下（无需打开工程）：

| 操作 | 作用 |
| --- | --- |
| `plugin_list` | 列出已安装包、可用性（`available` / `issues`）、算法与配置 schema |
| `plugin_inspect` | 检查 ZIP、目录或 Git 来源的清单、摘要与依赖，不安装 |
| `plugin_install` | 安装插件包（支持 `source` 与 Git `ref`），返回后台任务 |
| `plugin_enable` / `plugin_disable` | 按 `id` 与 `digest` 启停指定包 |
| `plugin_uninstall` | 按 `id` 与 `digest` 卸载外部插件包 |
| `plugin_dev_*` | 脚手架、注册、构建、列表与导出开发插件包 |

添加与编辑外部修改器使用 `modifier_plan`、`modifier_add`、`modifier_update` 等标准操作，详见 [MCP 接口](../agent/MCP_AUTHORING.md)。

---

## 6. 进阶开发入口

- **JVM 契约模块（MIT）**：`:algorithm-api`（当前版本 `1.10.0`）仅依赖 `:format-model` 与序列化库，可通过 `./gradlew :algorithm-api:build` 构建 API 与源码 JAR；`:algorithm-worker` 提供常驻 JVM 工作进程壳。
- **多语言 SDK**：[extensions/plugin-sdk/](../../../extensions/plugin-sdk/README.md) 提供 Python / Rust SDK 与打包脚本，[extensions/examples/](../../../extensions/examples/README.md) 提供六语言完整示例。
- **完整协议与契约**：清单字段、`protocol: 1` / `protocol: 2` 通信帧、结构化变更、上下文、读取跟踪与图像输出边界见 [插件协议与契约](../spec/ALGORITHM_PLUGIN_PROTOCOL.md)。
