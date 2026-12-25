## v4.1.3 · 2026-12-26

- **热修：修复 Windows 打包版桌面启动失败（`Failed to launch JVM`）**：在排除当前工作目录的 Windows DLL 搜索路径时保留 `runtime\bin` 搜索目录，修复 `v4.1.2` 打包版 `PSD2Live.exe` 启动时无法加载 `awt.dll` 依赖库的问题。
- **包含 `v4.1.2` 全部安全修复（[GHSA-64pc-34f4-5pvr](https://github.com/tsunehimatoi/psd2live/security/advisories/GHSA-64pc-34f4-5pvr)）**：禁止从当前工作目录加载运行库与解析外部程序（感谢 [@Des1re7](https://github.com/Des1re7)），并包含 Windows 安装器权限边界、Cubism 资源路径/贴图校验、插件/URL/队列安全加固及 `SECURITY.md` 的 SignPath Foundation 代码签名政策。

完整说明见 [更新日志](https://github.com/tsunehimatoi/psd2live/blob/v4.1.3/docs/zh/CHANGELOG.md#v413--2026-12-26) 与 [提交对比](https://github.com/tsunehimatoi/psd2live/compare/v4.1.1...v4.1.3)。

<details>
<summary>English</summary>

## v4.1.3 · 2026-12-26

- **Hotfix: Fix Windows Packaged Desktop Startup Failure (`Failed to launch JVM`).** Preserved the `runtime\bin` DLL search directory while excluding the current working directory from Windows DLL searches, fixing the `v4.1.2` packaged `PSD2Live.exe` crash when loading `awt.dll` dependencies.
- **Includes All `v4.1.2` Security Fixes ([GHSA-64pc-34f4-5pvr](https://github.com/tsunehimatoi/psd2live/security/advisories/GHSA-64pc-34f4-5pvr)).** Stops loading native libraries and resolving external programs from the working directory (thanks to [@Des1re7](https://github.com/Des1re7)), together with Windows installer privilege-scope hardening, Cubism asset loader validation, plugin/URL/queue checks, and the SignPath Foundation code signing policy in `SECURITY.md`.

See the [Changelog](https://github.com/tsunehimatoi/psd2live/blob/v4.1.3/docs/en/CHANGELOG.md#v413--2026-12-26) and [Full Diff](https://github.com/tsunehimatoi/psd2live/compare/v4.1.1...v4.1.3) for details.

</details>
