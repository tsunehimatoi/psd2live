# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability in PSD2Live (including project parsing, MCP local server authentication, or algorithm plugin isolation/trust boundaries), **please do not open a public GitHub issue with exploit details**.

Instead:
1. Use GitHub **Private Vulnerability Reporting** (Security Advisories) on this repository (enabled under the **Security** tab); or
2. Contact the maintainers privately with:
   - Affected PSD2Live version and OS/architecture
   - Clear reproduction steps or minimal proof-of-concept
   - Impact assessment (e.g., arbitrary code execution, file traversal, token bypass)

We aim to acknowledge reports within 7 days and coordinate a fix before public disclosure.

---

## Code Signing Policy

Free code signing provided by [SignPath.io](https://signpath.io/), certificate by [SignPath Foundation](https://signpath.org/).

- **Scope & Provenance**: Official Windows installers and executables published on GitHub Releases are built exclusively by automated GitHub Actions workflows (`.github/workflows/release.yml`) from tagged commits of `tsunehimatoi/psd2live`, accompanied by GitHub build provenance attestations. Local developer builds are never signed, and optional user-installed third-party components (such as Live2D Cubism SDK, FFmpeg, or AI upscaler models) are never bundled or signed.
- **Team Roles**:
  - **Committer / Reviewer / Approver**: [@tsunehimatoi](https://github.com/tsunehimatoi) (project maintainer, with multi-factor authentication enabled on both GitHub and SignPath). External contributions are reviewed prior to merge, and release signing requests require explicit maintainer approval.
- **Privacy Policy**: PSD2Live does not collect telemetry, analytics, or crash reports, and does not send user data to any server in the background. Network requests occur only upon explicit user action (for example, manually checking GitHub Releases for updates, downloading user-selected FFmpeg/upscaler/plugin packages, or calling user-configured external services).

---

## Security & Trust Model Summary

PSD2Live executes local tools and extensible algorithm plugins. Understanding these boundaries helps distinguish expected behavior from vulnerabilities:

1. **Local MCP Server**:
   - Binds to `127.0.0.1` only and requires a `Bearer` token (`32..256` URL-safe characters).
   - Never expose the local MCP port directly to untrusted networks.
2. **Algorithm Plugin Trust (`PluginTrustRegistry`)**:
   - Every plugin package is content-addressed by SHA-256 and classified into 5 offline-first trust tiers: `VERIFIED_OFFICIAL`, `VERIFIED_COMMUNITY`, `USER_TRUSTED`, `DEV_LOCAL`, and `UNTRUSTED`.
   - Installing a plugin never executes build or post-install scripts.
   - Opening a `.psd2live` v3 project containing an untrusted embedded plugin (`.p2lplugin`) loads the model safely in **materialized mode** without running plugin code until the user explicitly chooses **Trust & Enable**.
   - Local development artifacts (`DEV_LOCAL`) are never trusted automatically after export or on another machine.
3. **Plugin Runtime Isolation**:
   - `wasm-inprocess-v1` executes inside a pure-JVM interpreter with zero host imports and memory/payload limits.
   - `jvm-inprocess-v1` loads via a child-first `URLClassLoader` restricted to frozen ABI packages; it is a modularity boundary, not an adversarial sandbox—only trust JVM plugins from trusted sources.
   - `external-service-v1` and external workers run in child processes with host-managed artifacts; only trust external plugins from trusted sources.
