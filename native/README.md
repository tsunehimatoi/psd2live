# Native Reference Harnesses & Packaging Helpers

This directory contains optional developer reference harnesses and Linux packaging helpers for PSD2Live.

## Components

| Directory | Purpose |
| --- | --- |
| [`live2d_renderer/`](live2d_renderer/README.md) | Optional standalone C++ reference harness for developer diagnostics (not included in distributions). |
| [`physics_reference/`](physics_reference/README.md) | Reference harness for comparing pendulum physics evaluation. |

## Linux Packaging Helper

```bash
# Package default distribution (includes clean-room cubism-host layer; zero proprietary SDK files bundled)
./native/package_linux.sh
```

To omit the `.moc3` Host layer when manually building PSD2Live from source:

```bash
./gradlew createDistributable -Ppsd2live.cubismHost=false
```

## Related Documentation

- Optional Host layer & SDK setup: [中文](../docs/zh/guide/EXTERNAL_SDK_SETUP.md) · [English](../docs/en/guide/EXTERNAL_SDK_SETUP.md) · [한국어](../docs/ko/guide/EXTERNAL_SDK_SETUP.md) · [日本語](../docs/ja/guide/EXTERNAL_SDK_SETUP.md)
- CI & release workflows: [中文](../docs/zh/guide/CI_RELEASE.md) · [English](../docs/en/guide/CI_RELEASE.md) · [한국어](../docs/ko/guide/CI_RELEASE.md) · [日本語](../docs/ja/guide/CI_RELEASE.md)
- Third-party notices: [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)
