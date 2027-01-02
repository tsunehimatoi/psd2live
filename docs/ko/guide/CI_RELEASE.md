<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CI_RELEASE.md) · [English](../../en/guide/CI_RELEASE.md) · **한국어** · [日本語](../../ja/guide/CI_RELEASE.md)

# CI 및 릴리스 워크플로

[문서 목차](../../README.md) · [외부 런타임 및 Host 설정](EXTERNAL_SDK_SETUP.md)

이 문서는 저장소의 지속적 통합(CI) 테스트, 문서 검증 및 멀티플랫폼 배포 패키징 절차를 설명합니다. 데스크톱 배포 패키지와 사전 빌드 런타임은 클린룸 오픈소스 Host 계층을 기본으로 활성화하며, 서드파티 독점 바이너리를 일절 포함하지 않습니다.

## 워크플로 개요

| 워크플로 | 파일 | 역할 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | 일반 `push` / `pull_request`에서는 4개 플랫폼 매트릭스(Windows x64, Xvfb OpenGL 및 Vulkan Lavapipe를 포함한 Linux x64 / ARM64, Metal API Validation과 렌더링·계약 검증을 수행하는 macOS ARM64), `runtime/` `--no-default-features` 경량화 스모크 검사(Windows에서는 각 GPU 백엔드를 단독으로도 검사하고 Direct3D 셰이더가 미리 컴파일되는지 확인하며, Linux에서는 Windows 타깃용으로 두 Direct3D 백엔드도 각각 단독으로 검사), `native/desktop-host` 테스트, `pluginBuildTest`, MIT `p2l-runtime` 순수성·컴플라이언스 배포 감사(독점 SDK 및 데스크톱 전용 훅/산출물 차단; 순수 문서 변경과 `chore(release)` / `chore(sync)` 커밋은 자동 건너뜀)를 실행합니다. 주간 예약 실행 또는 수동 `workflow_dispatch`(`full_matrix: true`)에서는 Windows ARM64, macOS ARM64/Intel DMG 패키징 및 런처/워커 스모크 검사를 포함한 전체 6개 플랫폼 매트릭스로 확장됩니다. |
| **Docs Check** | `.github/workflows/docs-check.yml` | 문서 및 README 변경 시 중/영/일/한 4개 언어 문서 편제 일치성과 로컬 상대 링크(가리키는 섹션 포함) 무결성을 검증합니다(`.github/scripts/check_docs.py`). |
| **Release** | `.github/workflows/release.yml` | 수동 `workflow_dispatch` 또는 `v*` 태그 푸시 시 Windows, Linux, macOS용 데스크톱 배포판, 헤드리스 포터블 패키지, 크로스 플랫폼 헤드리스 Fat JAR을 빌드하고(헤드리스 패키지에 Cubism SDK 바이너리나 `psd2live_desktop_host`가 혼입되지 않았는지 감사), GitHub Release와 `SHA256SUMS.txt`를 게시합니다. |
| **Runtime Prebuilt** | `.github/workflows/runtime-prebuilt.yml` | Rust 툴체인이 없는 소스 빌드를 위해 Windows / Linux / macOS(`x86_64`·`aarch64`) 6개 타깃의 순수 `p2l_runtime`(`--features cubism-host`) 및 `psd2live_desktop_host` 사전 빌드 동적 라이브러리를 소스 해시 검증용으로 게시합니다. |
| **Sync runtime distribution** | `.github/workflows/runtime-sync.yml` | `runtime-v*` 태그 푸시 또는 수동 실행 시 `runtime/`, `p2l.js` 및 다중 언어 바인딩을 감사·패키징하여 독립 MIT 저장소 `p2l-runtime`에 동기화 배포하며, 순수 `.p2lrt` 및 `-cubism-host` 두 변형으로 전체(`gpu-all`) 및 경량 `-lite` 데스크톱 C/C++ SDK(Windows x64/arm64, macOS universal2, Linux glibc 및 정적 `musl` x86_64/aarch64), Android NDK, iOS 유니버설 XCFramework, Web/WASM, 경량 Godot 4(`default-features = false`, 데스크톱 + Android), Unity UPM 사전 빌드 패키지를 게시합니다. |

## 버전 배포하기

아래에서 `<version>`은 대상 버전 번호(예: `4.1.3`)를 나타냅니다.

1. **버전 번호 상향**: `build.gradle.kts`의 `version`을 업데이트하고, 4개 언어 `Messages*.properties`의 `cli.usage` 버전 번호 및 `src/main/resources/whatsnew/<언어>.md` 최신 항목을 동기화합니다(`VersionConsistencyTest`가 자동 검증). 4개 언어 `CHANGELOG.md`와 `.github/release-notes.md`를 업데이트한 뒤 커밋 및 푸시합니다.
2. Actions → **Release** → **Run workflow**에서 `version`에 `<version>`(`v` 제외)을 입력하거나 `v<version>` 태그를 푸시합니다.
3. 워크플로가 완료되면 다음 배포 파일과 `SHA256SUMS.txt`가 업로드됩니다.
   - **Windows**: `PSD2Live-<version>-windows-{x64,arm64}-setup.exe`, `PSD2Live-<version>-windows-{x64,arm64}-portable.zip`, `PSD2Live-<version>-windows-{x64,arm64}-headless.zip`
   - **Linux**: `PSD2Live-<version>-linux-{x64,arm64}.deb`, `PSD2Live-<version>-linux-{x64,arm64}.tar.gz`, `PSD2Live-<version>-linux-{x64,arm64}-headless.tar.gz`
   - **macOS**: `PSD2Live-<version>-macos-{x86_64,arm64}.dmg`, `PSD2Live-<version>-macos-{x86_64,arm64}-headless.tar.gz`
   - **크로스 플랫폼 헤드리스 패키지**: `PSD2Live-<version>-headless.jar`

서드파티 구성 요소, 보안 및 서명 안내는 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)와 [SECURITY.md](../../../.github/SECURITY.md)를 참고하세요.
