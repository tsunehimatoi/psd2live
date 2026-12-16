<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CI_RELEASE.md) · [English](../../en/guide/CI_RELEASE.md) · **한국어** · [日本語](../../ja/guide/CI_RELEASE.md)

# CI 및 릴리스 워크플로

[문서 목차](../../README.md) · [외부 런타임 및 Host 설정](EXTERNAL_SDK_SETUP.md)

이 문서는 저장소의 지속적 통합(CI) 테스트와 멀티플랫폼 배포 패키징 절차를 설명합니다. 배포 패키지와 사전 빌드 런타임은 클린룸 MIT Host 계층을 기본으로 활성화하며, 서드파티 독점 바이너리를 일절 포함하지 않습니다.

## 워크플로 개요

| 워크플로 | 파일 | 역할 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | `master`(및 `main`)로의 `push` / `pull_request` 시 Linux, Windows, macOS x64 / arm64에서 `./gradlew test`(x64는 `pluginBuildTest` 포함)를 실행하고, `runtime/` 단독 기본 빌드(순수 `.p2lrt`)와 Host 계층 빌드 및 패키징 스모크 테스트를 검증합니다. |
| **Release** | `.github/workflows/release.yml` | 수동 `workflow_dispatch` 또는 `v*` 태그 푸시 시 Windows, Linux, macOS x64 및 ARM64 배포판을 빌드하여 GitHub Release를 생성합니다. |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | Rust 툴체인이 없는 소스 빌드를 위해 Linux x86_64 / aarch64 `p2l_runtime` 공유 라이브러리를 소스 해시와 함께 게시합니다. |

## 버전 배포하기

아래에서 `<version>`은 대상 버전 번호(예: `3.15.0`)를 나타냅니다.

1. **버전 번호 상향**: `build.gradle.kts`의 `version`을 업데이트하고, 4개 언어 `Messages*.properties`의 `cli.usage` 버전 번호 및 `src/main/resources/whatsnew/<언어>.md` 최신 항목을 동기화합니다(`VersionConsistencyTest`가 자동 검증). `docs/ko/CHANGELOG.md`와 `.github/release-notes.md`를 업데이트한 뒤 커밋 및 푸시합니다.
2. Actions → **Release** → **Run workflow**에서 `version`에 `<version>`(`v` 제외)을 입력하거나 `v<version>` 태그를 푸시합니다.
3. 워크플로가 완료되면 다음 배포 파일과 `SHA256SUMS.txt`가 업로드됩니다:
   - `PSD2Live-<version>-windows-x64-setup.exe`, `PSD2Live-<version>-windows-x64-portable.zip`
   - `PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`, `PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`, `PSD2Live-<version>-windows-arm64-portable.zip`
   - `PSD2Live-<version>-linux-x64.deb`, `PSD2Live-<version>-linux-arm64.deb`, `PSD2Live-<version>-linux-x64.tar.gz`, `PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`, `PSD2Live-<version>-macos-arm64.dmg`

서드파티 구성 요소 및 라이선스 고지는 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)를 참고하세요.
