# Ribbon Curl

把网格顶端固定，沿高度以二次曲线把自由端向侧面卷起。横向正弦曲线抬起中央纹理，保留原 UV、三角形、关键形偏移和其他网格。选一条狭长、颜色或纹理容易辨认的带状图层。

## 创建和换包

1. 在桌面打开 PSD2Live，通过 Agent 对话框把工具宿主接到本机 MCP。用 `plugin_dev_contract` 检查 Java 和 Gradle。首次构建会从应用的类路径准备插件 SDK。
2. 调用 `plugin_dev_scaffold`，给出空的绝对路径 `target_dir`，加上 `plugin_id: "custom.ribbon"`、`name: "Ribbon Curl"`、`algorithm_type: "curl"` 和 `package_name: "custom.ribbon"`。把本目录的 [PluginWorker.kt](PluginWorker.kt) 放到脚手架的 `src/main/kotlin/custom/ribbon/PluginWorker.kt`，把 [plugin-meta.json](plugin-meta.json) 放到项目根目录。
3. 调用 `plugin_dev_register`，传项目路径和 `mode: "managed_build"`。用返回的 `source_id` 调用 `plugin_dev_build`。等待后台任务完成，从 `result.artifact` 取 `artifact_id` 和 `packages[0]`。
4. 在桌面新建工程、放置透明 PNG 或导入 PSD，生成网格。通过 `workspace_inspect` 的 `objects` 范围找到源网格 ID。若 `modifier_stack` 返回 `legacy: true`，先调用 `modifier_convert`。调用 `modifier_add`，使用 `type: "custom.ribbon/curl"`、`version: 1`、`plugin: packages[0]` 和 `targets: [{"kind":"mesh","id":"网格 ID"}]`。配置用 `{"bend":0.28,"lift":0.14}`，再观察画布。
5. 将 Kotlin 文件里的 `DIRECTION` 改为 `-1.0`，再用同一 `source_id` 和新的 `request_id` 构建 B。将 B 的 `artifact_id` 和原实例 ID 传给 `modifier_code_plan`，确认无阻断，再把 `plan_token` 和最新 `state` 传给 `modifier_code_apply`。卷曲方向反转。撤销、重做各恢复一版，保存并关闭重开后确认当前版本。
6. 分别用 A 和 B 的 `artifact_id` 调用 `plugin_dev_export`。每次传入一个不存在的绝对 `path`，所在目录须已创建。随工程传递两个完整 ZIP。在接收端的「算法插件」安装，或者调用 `plugin_inspect`、`plugin_install`，然后重开工程并切换两个历史节点。

Agent 核心工具集把 `plugin_dev_*` 放在 `plugin_dev` 工具，把 `modifier_code_*` 放在 `modifier` 工具。其他操作也可经 `workspace_call` 调用。写入步骤使用最新的工程 `state`。

在桌面的「预设 → 顺序」选择列表末尾的 Ribbon Curl，可直接调整 Tip bend 和 Center lift。用「历史」工具栏撤销与重做，可在两个版本间来回比较。

## Python 对照

在 Linux 上可以把同一几何公式作为 Protocol 2 外部插件执行。Python 通过小端 float32 缓冲读写多个顶点坐标，Kotlin 通过结构化网格变更写回。保持素材、父变形器和配置相同，两端使用同一版 A 公式。以下检验包需要目标环境有 `python3`。在无需单独装 Python 的接收环境，使用上面导出的 Kotlin/JVM 包。

从仓库根目录执行。命令生成 Linux x86-64 的示例 ZIP，默认使用系统解释器。

```bash
stage=$(mktemp -d)
mkdir "$stage/src" "$stage/package"
cp extensions/examples/ribbon-curl/worker.py "$stage/src/__main__.py"
cp extensions/plugin-sdk/python/psd2live_plugin.py "$stage/src/"
python3 -m zipapp "$stage/src" -p '/usr/bin/env python3' -o "$stage/package/worker"
python3 - "$stage/package/plugin.manifest.json" <<'PY'
import json
from pathlib import Path
import sys

meta = json.loads(Path("extensions/examples/ribbon-curl/plugin-meta.json").read_text())
meta["version"] = "0.2.0"
meta["commands"] = {"linux-x86_64": ["worker"]}
Path(sys.argv[1]).write_text(json.dumps(meta))
PY
python3 extensions/plugin-sdk/pack.py "$stage/package" "$stage/Ribbon-Curl-Python.zip"
```

安装这个 ZIP，在尚未应用卷曲的同一工程节点添加 `custom.ribbon/curl`，显式选择 Python 包的版本与摘要。用相同视图和配置渲染并对照 A。新命令需要宿主在 worker 的 `capabilities` 中声明 `mesh_positions`。
