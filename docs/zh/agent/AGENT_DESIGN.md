<!-- lang: zh en ko ja -->
> **中文** · [English](../../en/agent/AGENT_DESIGN.md) · [한국어](../../ko/agent/AGENT_DESIGN.md) · [日本語](../../ja/agent/AGENT_DESIGN.md)

# Agent 设计与验收

[文档目录](../../README.md) · [MCP 接口](MCP_AUTHORING.md) · [路线图](../ROADMAP.md)

本页说明 Agent / MCP 接入的设计边界与验收方式；具体接口契约以 [MCP 接口](MCP_AUTHORING.md) 与服务运行时 Schema 为准。

---

## 1. 角色分工

| 角色 | 职责 |
| --- | --- |
| **外部 Agent** | 理解用户意图、选择目标对象、规划工具调用与观察结果（图像生成由宿主提供） |
| **PSD2Live** | 执行确定性的素材、网格、参数、修改器、物理、模拟与分支历史操作 |
| **建模者** | 决定美术风格、效果取舍与最终验收 |

---

## 2. 核心设计边界

- **统一命令通道**：GUI 与 MCP 共用同一套应用层命令（`WorkspaceHost`），均在捕获的起始 `state` 上准备候选并以 CAS 提交单个历史节点；仅修改渲染快照会在重建或重开时丢失。
- **稳定身份引用**：所有对象通过确定性 ID 引用，不使用显示名代替标识。
- **并发与历史**：`state` 用于乐观并发控制；历史只追加不改写，检出旧节点继续编辑形成分支。
- **作者姿态分离**：预览姿态（`preview_set` / `preview_reset`、滑块拖动与自动关键帧）走 `WorkspacePoseCommands` 辅助 CAS，不污染 Rig 编辑历史。
- **素材、拆分与修改器同源**：
  - 素材库与分层导入（`material_*`、`layer_place`、`rig_generate`）和旧素材配准会话（`asset_*`）均经应用层纯候选提交，与 GUI 共用状态。
  - 连通块/多边形拆分（`source_split_components` / `source_split_polygon`）与深度遮挡拆分（`source_split_depth`）支持指定预设 ID，便于在同一原子批量中继续编辑新图层。
  - 显式修改器栈（`modifier_*`）与算法插件（`plugin_*` / `plugin_dev_*`）同样经统一隔离候选与 CAS 提交。
- **严格契约与错误**：公开操作均在注册表中声明 `request` 与 `outputSchema`（后台任务另含终态 `jobResultSchema`）；完整工具集在 `tools/list` 中发布 `outputSchema`，默认精简工具集（`core`）省略发布以减小上下文体积，仍按契约校验返回并可通过 `workspace_get_operation` 读取。失败统一返回结构化错误码与冲突上下文；任务查询成功不代表业务成功，须检查终态 `status`。
- **摘要优先的观察**：优先用 `workspace_overview` / `workspace_inspect` 获取摘要，再按目标与分页展开；预览渲染使用固定画布镜头，明确区分原始素材、参考图与运行时模型。
- **桌面伴侣窗口边界**：`stage_*` 通过 `application` 层的纯数据契约 `WorkspaceStageController` 由桌面层实现，不引入 UI/Compose 反向依赖；伴侣模式共享同一 `WorkspaceHost` 与 `PSD2LiveViewModel`，支持无主窗常驻、按 ID 弹出单模块独立窗口及无缝展开完整编辑器，纯无头端则返回 `stage_unavailable`。

---

## 3. 任务验收检查项

1. **前置检查**：确认工程 `state`、目标对象 ID、修改器归属与依赖图层。
2. **试运行与原子批量**：几何编辑优先用 `workspace_preview_edits` 试运行，涉及再生成或修改器变更时用 `workspace_preview_regeneration` 预检，确认后再以 `workspace_apply_edits` 原子提交。
3. **重放与持久化**：修改后确认可撤销/重做，且保存并重开 `.psd2live` 工程后结果一致。
4. **视觉与导出复核**：通过多姿态渲染核对变形与遮挡；使用 `project_export_target` 导出目标格式并检查 `<name>.<target>.report.json` 损失报告（使用 `project_export_model` 时检查 `<name>.psd2live.json`）。
