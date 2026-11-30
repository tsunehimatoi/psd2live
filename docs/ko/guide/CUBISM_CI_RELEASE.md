<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CUBISM_CI_RELEASE.md) · [English](../../en/guide/CUBISM_CI_RELEASE.md) · **한국어** · [日本語](../../ja/guide/CUBISM_CI_RELEASE.md)

# Cubism CI 및 릴리스 워크플로

[문서 목록](../README.md) · [Cubism Native 미리보기](CUBISM_SDK_SETUP.md)

이 문서는 저장소의 두 가지 GitHub Actions 워크플로인 공개 테스트(SDK 미포함)와 선택적 Cubism 미리보기 패키징을 설명합니다. Live2D 라이선스를 대체하지 않으며 독점 구성 요소의 재배포 권한을 부여하지 않습니다.

## 두 가지 워크플로

| 워크플로 | 파일 | 역할 |
| --- | --- | --- |
| **CI** | `.github/workflows/ci.yml` | `master`(및 `main`)로 `push` / `pull_request`할 때 Linux, Windows, macOS의 x64 / arm64에서 `./gradlew test`를 실행하고(x64는 `pluginBuildTest`도 추가 실행), 네이티브 런타임을 빌드하며 패키징된 런처와 알고리즘 워커를 검증합니다(macOS는 DMG도 빌드·검증). Cubism SDK를 다운로드하지 않으며 `PSD2LIVE_INCLUDE_CUBISM`을 설정하지 않습니다. |
| **Release Cubism** | `.github/workflows/release-cubism.yml` | 수동 `workflow_dispatch` 또는 `v*` 태그 푸시 시 Windows, Linux, macOS의 x64 및 ARM64 버전을 패키징하고 GitHub Release를 생성할 수 있습니다. Windows x64와 Linux는 비공개 소스에서 SDK를 받아 미리보기 브리지를 컴파일하며, Windows ARM64와 macOS는 내장 미리보기를 사용합니다. |

## 공개 저장소와 SDK 유출 주의(필독)

**공개 저장소에서는 GitHub Release 첨부 파일이 기본적으로 모든 사람에게 공개됩니다.** `CubismSdkForNative-*.zip`을 이 공개 앱 저장소의 Release에 올리지 마세요.

워크플로는 비공개 소스에서 SDK를 가져와 미리보기 브리지를 빌드합니다. 공개 Release 첨부 파일에는 앱 설치 파일, 포터블 패키지, 체크섬 파일만 업로드됩니다. 아래 설정으로 SDK 소스를 구성하세요.

1. **비공개 형제 저장소**에 SDK zip을 보관하고 프리릴리스/태그(예: `internal-sdk/cubism-5-r.5`)를 생성합니다. 기본 첨부 파일 이름은 `CubismSdkForNative-5-r.5.zip`입니다.
2. 이 저장소의 변수 `CUBISM_SDK_SOURCE_REPO`를 해당 비공개 저장소(`owner/name`)로 지정합니다.
3. 시크릿 `SDK_FETCH_TOKEN`에 해당 비공개 저장소의 Release를 읽을 수 있는 PAT(또는 fine-grained token)를 설정합니다. 비워 두면 `GITHUB_TOKEN`으로 대체되는데, 일반적으로 다른 비공개 저장소는 읽을 수 **없습니다**.

대안으로 다른 비공개 스토리지에 zip을 두고 워크플로의 다운로드 로직을 수정할 수도 있습니다. 현재 구현은 `gh release download`를 기준으로 합니다.

## 변수 및 시크릿

| 이름 | 유형 | 기본값 | 설명 |
| --- | --- | --- | --- |
| `CUBISM_SDK_SOURCE_REPO` | Repository variable | 현재 저장소 `github.repository` | SDK Release가 위치한 저장소. **공개 앱 저장소에서는 반드시 비공개 저장소로 변경하세요.** |
| `CUBISM_SDK_RELEASE_TAG` | Repository variable | `internal-sdk/cubism-5-r.5` | 비공개 SDK Release / 태그 이름 |
| `CUBISM_SDK_ASSET_NAME` | Repository variable | `CubismSdkForNative-5-r.5.zip` | 첨부 파일 이름 |
| `SDK_FETCH_TOKEN` | Secret | (비어 있으면 `GITHUB_TOKEN` 사용) | 비공개 SDK 저장소에서 내려받을 때 사용 |

## Environment 보호

`build-windows`, `build-linux`, `release` 잡은 GitHub Environment 이름 **`release-cubism`**을 사용합니다. 저장소의 Settings → Environments에서 해당 환경을 만들고 필수 검토자 및 배포 브랜치 제한을 설정해 임의의 협업자가 SDK가 포함된 패키지를 바로 빌드하지 못하도록 보호하세요.

## 버전 릴리스 절차

릴리스 전에 `release-cubism` 환경, SDK 소스, 접근 시크릿을 준비합니다. 아래에서 `<version>`은 대상 버전 번호(예: `3.9.0`)를 뜻합니다.

1. **먼저 버전 번호를 올립니다.** `build.gradle.kts`의 `version`을 수정하면 설치 파일과 `psd2live/version.properties`에 이 값이 반영됩니다. 네 개 언어의 `Messages*.properties`에 있는 `cli.usage` 버전 번호와 `src/main/resources/whatsnew/<언어>.md`의 최신 버전도 함께 갱신합니다(`VersionConsistencyTest`가 이를 검증). `docs/zh/CHANGELOG.md`에 이번 버전 항목을 추가하고 `.github/release-notes.md`를 업데이트합니다(중국어를 앞에 두고 영어는 접힌 `<details><summary>English</summary>` 안에 작성). 릴리스 시 `.github/scripts/release_notes.py`가 첨부 파일에 맞춰 다운로드 영역을 생성합니다. 변경 사항을 커밋하고 푸시합니다.
2. Actions → **Release Cubism** → **Run workflow**를 열고 `version`에 `<version>`(`v` 제외)을 입력합니다.
3. 필요에 따라 `create_github_release`를 선택합니다(기본 켜짐; 끄면 빌드 아티팩트만 생성). 미리보기 버전이면 `prerelease`를 선택해 프리릴리스로 발행하며 최신(Latest)으로 표시하지 않습니다.
4. `release-cubism` 환경에 필수 검토자가 설정되어 있으면 여기서 승인합니다. 워크플로가 모든 플랫폼 빌드가 끝날 때까지 대기합니다.
5. 릴리스 생성이 켜져 있으면 태그 `v<version>`에 대해 GitHub Release를 생성하거나 업데이트합니다. 릴리스 유형은 `prerelease`로 제어되며 첨부 파일은 다음과 같습니다.
   - `PSD2Live-<version>-windows-x64-setup.exe`, `PSD2Live-<version>-windows-x64-portable.zip`
   - 위 두 항목의 ffmpeg 내장 버전: `PSD2Live-<version>-windows-x64-setup-ffmpeg.exe`, `PSD2Live-<version>-windows-x64-portable-ffmpeg.zip`
   - `PSD2Live-<version>-windows-arm64-setup.exe`, `PSD2Live-<version>-windows-arm64-portable.zip`: Windows ARM64, Cubism 미포함(Live2D에서 해당 플랫폼용 Cubism Core 미제공), ffmpeg 버전 없음
   - `PSD2Live-<version>-linux-x64.deb`, `PSD2Live-<version>-linux-arm64.deb` 및 동일 구성의 `PSD2Live-<version>-linux-x64.tar.gz`, `PSD2Live-<version>-linux-arm64.tar.gz`
   - `PSD2Live-<version>-macos-x86_64.dmg`, `PSD2Live-<version>-macos-arm64.dmg` 및 `SHA256SUMS.txt`

   3.4.0 및 이전 버전은 구 명명 규칙(`PSD2Live-<version>.exe`, `-windows-x86_64-portable.zip`, `-linux-amd64.deb` 등)을 따릅니다.

태그 `v<version>`을 직접 푸시해도 같은 워크플로가 실행됩니다. 전체 빌드 매트릭스가 중복 실행되지 않도록 두 방법 중 하나만 사용하세요.

이미 발행된 정식 Release의 Cubism 포함 패키지를 다시 빌드해야 할 때는 `workflow_dispatch`에서 기존 버전 번호를 입력하고 `refresh_cubism`을 켜세요. 해당 버전의 릴리스 노트를 준비해 두면 워크플로가 기존 태그에서 Windows x64와 Linux 패키지를 다시 빌드해 첨부 파일과 체크섬을 갱신합니다. Windows ARM64와 macOS는 기존 첨부 파일을 유지합니다.

## 산출물 및 플랫폼 제한

- Linux 미리보기는 X11/GLX(XWayland / `xvfb-run` 포함)가 필요합니다. 순수 Wayland와 musl/Alpine은 지원하지 않습니다. 자세한 내용은 [CUBISM_SDK_SETUP](CUBISM_SDK_SETUP.md)을 참고하세요.
- ARM64 패키지는 실기기 테스트를 거치지 않았습니다. 첨부 파일에 ARM64 패키지가 포함되면 `release_notes.py`가 다운로드 영역에 이 제한을 안내합니다. Linux ARM64 빌드에 쓰이는 Cubism Core는 SDK의 실험적 버전입니다.
- v1에서는 불안정한 GUI 스모크 테스트를 수행하지 않으며, Linux 측은 `.deb` 파일의 존재와 비어 있지 않음으로 검증합니다.
- Windows 패키지는 두 번 빌드합니다. 두 번째 빌드에서는 `-Ppsd2live.ffmpegDir=<폴더>`를 추가해 고정 버전의 Gyan.dev ffmpeg essentials 빌드(GPLv3, 다운로드 후 SHA-256 검증 및 영상·GIF 내보내기용 인코더 확인)와 `LICENSE.txt`, `README.txt`를 앱의 `resources/ffmpeg/`에 포함합니다. ffmpeg를 업그레이드할 때는 워크플로의 `FFMPEG_URL`과 `FFMPEG_SHA256`을 함께 수정하세요. Linux 패키지에는 ffmpeg가 포함되지 않습니다.
- **Windows 설치 파일**: `packageExe`가 Inno Setup 6(`packaging/windows/psd2live.iss`)으로 앱 이미지를 패키징합니다. `ISCC.exe`는 `-Ppsd2live.iscc`, `ISCC` 환경 변수, 기본 설치 경로 순으로 탐색합니다.
  - 기본값은 모든 사용자 설치이며 대화 상자나 `/CURRENTUSER`로 현재 사용자만 설치할 수 있습니다. 업그레이드 시 `app/`과 `runtime/`만 제자리 교체하고 설치 폴더의 사용자 파일은 보존합니다. ffmpeg 포함/미포함 패키지는 같은 AppId를 공유해 서로 덮어쓸 수 있습니다.
  - 구버전 3.1.x 이하의 MSI 설치가 감지되면 설치 프로그램이 폴더를 자동 마이그레이션하고 기존 MSI를 무인 제거합니다. 제거 시 사용자 데이터 함께 삭제(`--clear-user-data` 호출, 명령줄 `/CLEARUSERDATA=1`)를 선택할 수 있으며, 설치/제거 로그는 `%TEMP%\Setup Log *.txt`에 기록됩니다.
- Cubism 미리보기 브리지가 포함된 앱 패키지는 라이선스가 허용하는 범위 내에서만 배포하세요. SDK 압축 파일, 헤더, 라이브러리, 예제는 비공개 빌드 용도로만 사용해야 합니다.

## 라이선스 안내

이 저장소의 브리지 코드는 GPL입니다. Live2D Cubism Core / Framework / 셰이더는 Live2D의 독점 소프트웨어이므로 직접 취득하고 해당 라이선스를 준수해야 합니다. [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)를 참고하세요.

[로컬 SDK 설정](CUBISM_SDK_SETUP.md) · [native 스크립트](../../../native/README.md)
