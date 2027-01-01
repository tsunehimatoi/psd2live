<!-- lang: zh en ko ja -->
> **中文** · [English](en/README.md) · [한국어](ko/README.md) · [日本語](ja/README.md)

# 文档目录

[项目首页](../README.zh.md) · [更新日志](zh/CHANGELOG.md) · [路线图](zh/ROADMAP.md) · [赞助与捐赠](zh/SPONSOR.md)

学习操作请先用程序内帮助页的 **教程**（`F1`）：零基础路线 18 课，Cubism 经验者路线 13 课。下列文档用于回看操作与查阅核心格式及接口。

## 按角色从这里开始

| 你的角色 | 推荐阅读路径 |
| --- | --- |
| **新手美术 / 首次导入 PSD** | 程序内 `F1` 教程 → [端到端流程指引](zh/guide/WORKFLOWS.md) → [操作速查](zh/guide/USER_GUIDE.md) → [术语表](zh/guide/GLOSSARY.md) |
| **既有 2D 绑定经验者** | [术语表](zh/guide/GLOSSARY.md) → [操作速查](zh/guide/USER_GUIDE.md) → [预设与修改器](zh/guide/MODIFIERS.md) |
| **AI / MCP 协作用户与 Agent** | [MCP 协作指南](zh/agent/MCP_AUTHORING.md) → [端到端流程指引](zh/guide/WORKFLOWS.md) → [Agent 协作边界](zh/agent/AGENT_DESIGN.md) |
| **算法插件开发者** | [插件开发与热重载](zh/guide/PLUGIN_DEVELOPMENT.md) → [算法插件协议规范](zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) → [算法插件](zh/guide/ALGORITHM_PLUGINS.md) |
| **主程序贡献者 / Coding Agent** | [贡献指南（含 1 分钟仓库地图）](../.github/CONTRIBUTING.md) → [开发与命令行](zh/guide/DEVELOPMENT.md) → [安全策略](../.github/SECURITY.md) |

## 目录结构

`en/`、`ja/`、`ko/` 与 `zh/` 的文件一一对应。下面只展开中文主稿；其余三种语言是同一套路径。

```text
docs/
├─ README.md            # 中文文档总索引（本文件）
├─ branding/            # 应用图标资源
├─ imgs/                # README 与图文教程截图（WebP）
├─ zh/                  # 中文（主稿）
│  ├─ CHANGELOG.md      # 版本更新日志
│  ├─ ROADMAP.md        # 后续规划
│  ├─ SPONSOR.md        # 赞助与捐赠
│  ├─ guide/            # 使用指南、开发与构建文档
│  ├─ spec/             # 格式规范与核心架构契约
│  └─ agent/            # MCP 接口与 Agent 协作边界
├─ en/                  # English
├─ ja/                  # 日本語
└─ ko/                  # 한국어
```

## 使用指南

| 文档 | 内容 |
| --- | --- |
| [更新日志](zh/CHANGELOG.md) | 各版本中使用者能感知到的变化 |
| [端到端流程指引](zh/guide/WORKFLOWS.md) | 6 条核心工作流的 GUI / CLI / MCP 对应入口 |
| [术语表](zh/guide/GLOSSARY.md) | 2D 绑定、修改器栈、MCP 与插件体系的统一术语定义 |
| [操作速查](zh/guide/USER_GUIDE.md) | 与程序内教程对应的文字版、常用快捷键、工作区与纹理工作区 |
| [画布编辑](zh/guide/CANVAS_EDITOR.md) | 模式菜单、形变、网格拓扑、Glue、权重、绘画会话 |
| [素材与 Layout](zh/guide/LAYOUT.md) | 素材库、先摆放再生成、重新生成、语义标签 |
| [前后分层图文教程](zh/guide/DEPTH_SPLIT.md) | 衣领与脖子、头发与肩部装饰的前后遮挡，复制、黏合与橡皮擦修边 |
| [骨骼与姿态](zh/guide/SKELETON.md) | 骨架推断、绑定、IK、预设动作与烘焙结构 |
| [摇摆生成](zh/guide/SWING.md) | 左右 / 上下摇摆、画布手柄、摆锤与烘焙 |
| [物理](zh/guide/PHYSICS.md) | 物理组来源、摆锤画布、输入输出、预置与导出 |
| [模拟与烘焙](zh/guide/SIMULATION.md) | 布料 / 头发的 2D 模拟、顶点权重组、胶水角色、胶囊障碍物与烘焙 |
| [模拟图文教程](zh/guide/SIMULATION_TUTORIAL.md) | 从头发与服装预设开始，调整固定点权重、重新烘焙并检查导出效果 |
| [动画录制、模板与烘焙](zh/guide/ANIMATION.md) | 参数控制器录制、动画模板重映射、物理烘焙与 WAV 音频口型烘焙 |
| [预设与修改器](zh/guide/MODIFIERS.md) | 预设与修改器栈用法 |
| [变形路径（实验性）](zh/guide/DEFORM_PATHS.md) | 路径的创建、绑定与导出方式 |
| [算法插件](zh/guide/ALGORITHM_PLUGINS.md) | 算法插件安装、管理与开发入门 |

## 构建与发布

| 文档 | 内容 |
| --- | --- |
| [开发与命令行](zh/guide/DEVELOPMENT.md) | 源码运行、CLI 参数、模块结构、开发配方、测试与打包 |
| [插件开发与热重载](zh/guide/PLUGIN_DEVELOPMENT.md) | 运行时选型、多语言开发、MCP/GUI 热重载闭环与打包分发 |
| [贡献指南](../.github/CONTRIBUTING.md) | 分支/提交规范、MIT/GPL 红线、Issue/PR 检查清单与 Agent 仓库地图 |
| [安全策略](../.github/SECURITY.md) | 漏洞反馈渠道、本地 MCP 与插件信任隔离边界 |
| [外部运行库与 Host 配置](zh/guide/EXTERNAL_SDK_SETUP.md) | 本地 `.moc3` 运行库配置与 `p2lrt` Host 编译选项 |
| [CI 与发行](zh/guide/CI_RELEASE.md) | GitHub Actions 持续集成与多平台发行打包流程 |

## 格式与核心契约

| 文档 | 内容 |
| --- | --- |
| [PSD 素材与命名](zh/spec/PSD_LAYER_SPEC.md) | 分层要求、图层名称表、左右与差分 |
| [变形器与参数](zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) | 自动生成的结构、坐标约定、默认参数 |
| [工程格式 v3](zh/spec/PROJECT_FORMAT.md) | `.psd2live` 归档布局、v1/v2 迁移、嵌入插件、保存与校验 |
| [Layout 清单](zh/spec/LAYOUT_MANIFEST.md) | 分层素材的 JSON / zip 交换格式 |
| [导出目标](zh/spec/EXPORT_TARGETS.md) | 中立绑定 IR、各导出格式与损失报告、模块许可证 |
| [运行时](zh/spec/RUNTIME.md) | Rust 运行时、`.p2lrt` 格式、网页播放器与 Godot 节点 |
| [`.p2lrt` 2.0 格式](zh/spec/P2LRT_V2.md) | 分块容器、核心层与扩展层、演进规则 |
| [文档层](zh/spec/DOCUMENT_LAYER.md) | 生成器依赖图、生成结果覆盖、缓存 |
| [Rig 预设架构](zh/spec/RIG_PRESETS.md) | 部位、基础算法、模块与配方 |
| [修改器与手工编辑共存](zh/spec/MODIFIER_AUTHORING_AND_APPLY.md) | 修改器与手工编辑、增量覆盖、应用与几何求值契约 |
| [算法插件协议](zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) | 外部算法插件的包结构、协议与安全约束 |
| [布料模拟纹理方向](zh/spec/SIM_TEXTURE_DIRECTIONS.md) | 布料模拟纹理方向绘制数据与烘焙契约 |

## Agent（MCP）

| 文档 | 内容 |
| --- | --- |
| [MCP 使用与接口](zh/agent/MCP_AUTHORING.md) | 接入方式、公开操作、原子批量与试运行、调用示例 |
| [Agent 设计与验收](zh/agent/AGENT_DESIGN.md) | 分工边界、工具设计原则、任务验收步骤 |

## 子模块与辅助说明

- [示例素材与输出](../examples/readme.md)
- [算法插件示例](../extensions/examples/README.md)
- [独立插件 SDK](../extensions/plugin-sdk/README.md)
- [原生桥接构建脚本](../native/README.md)
- [运行时多语言与平台绑定](../runtime/bindings/README.md)
- [Godot 4 运行时节点](../runtime/godot/README.md)
- [第三方组件声明](../THIRD_PARTY_NOTICES.md)

## 维护约定

1. **四语同步维护**：以 `docs/zh/` 为主稿，中文定稿后同步更新 `docs/en/`、`docs/ja/`、`docs/ko/` 以及根目录的 `README.{en,ja,ko}.md`，每页顶部保留统一四语切换栏。
2. **面向读者写作**：短句分段、结构清晰。用户指南只写用途、入口、步骤与限制；技术规范只写现行架构边界、格式契约与核心不变量。
3. **禁止写入开发日志**：正式文档中不写测试通过条数、单次验收汇报、性能跑分、机器或模型型号、commit SHA 或本机临时路径。
4. **与源码保持一致**：教程顺序对照 `InteractiveTutorial.kt`，快捷键对照 `ShortcutRegistry.kt`，CLI 对照 `Main.kt`，MCP 操作对照应用层操作定义。
