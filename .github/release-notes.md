## v4.1.2 · 2026-12-26

- **安全修复：禁止从当前工作目录加载运行库与启动外部程序（[GHSA-64pc-34f4-5pvr](https://github.com/tsunehimatoi/psd2live/security/advisories/GHSA-64pc-34f4-5pvr)）**：修复通过双击打开工程文件时，应用或运行时可能从工程所在目录加载本地库（`p2l_runtime`、Cubism Core、预览渲染器或系统 DLL）及解析外部命令的安全问题（感谢 [@Des1re7](https://github.com/Des1re7) 负责任地报告并提供修复）。
- **全面安全加固与 SignPath Foundation 代码签名政策**：修复 Windows 安装器跨作用域卸载时的权限边界问题；加固 Cubism 模型资源路径、压缩包与贴图校验以及本地 Cubism SDK 压缩包解压路径校验；限制浏览器/更新链接协议、拦截远程明文 `git://` 插件源、校验开发插件来源 ID 与同源队列鉴权，并在 `SECURITY.md` 补充 SignPath Foundation 代码签名政策与发版供应链校验。
- **v3 工程迁移提示稳定性修复**：修复打开旧工程触发迁移弹窗时的任务状态竞争问题。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.1.2/docs/zh/CHANGELOG.md#v412--2026-12-26) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v4.1.1...v4.1.2)。

<details>
<summary>English</summary>

## v4.1.2 · 2026-12-26

- **Security: Stop Loading Libraries and Programs from the Working Directory ([GHSA-64pc-34f4-5pvr](https://github.com/tsunehimatoi/psd2live/security/advisories/GHSA-64pc-34f4-5pvr)).** Fixed an issue where opening a project file could cause PSD2Live or its runtime to load native libraries (`p2l_runtime`, Cubism Core, preview renderer, or DLLs) or resolve external executables from the project's folder (thanks to [@Des1re7](https://github.com/Des1re7) for responsibly reporting and fixing this).
- **Broader Security Hardening & SignPath Foundation Code Signing Policy.** Hardened Windows installer cross-scope uninstall privilege boundaries, Cubism model asset path/archive/texture validation, local Cubism SDK ZIP extraction, browser/update URL scheme checks, remote plugin Git transport, dev source IDs, same-origin queue auth, and release build verification, and added the SignPath Foundation code signing policy to `SECURITY.md`.
- **Project Migration Prompt Stability Fix.** Fixed a task-state race condition when displaying the legacy migration prompt upon opening a project.

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.1.2/docs/en/CHANGELOG.md#v412--2026-12-26) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v4.1.1...v4.1.2) for details.

</details>
