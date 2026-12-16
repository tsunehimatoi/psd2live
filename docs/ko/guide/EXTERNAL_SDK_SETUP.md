<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/EXTERNAL_SDK_SETUP.md) · [English](../../en/guide/EXTERNAL_SDK_SETUP.md) · **한국어** · [日本語](../../ja/guide/EXTERNAL_SDK_SETUP.md)

# 외부 `.moc3` 런타임 설정 및 `p2lrt` Host 빌드

[문서 목차](../../README.md) · [CI 및 릴리스](CI_RELEASE.md)

PSD2Live 데스크톱 애플리케이션, 공식 배포 패키지 및 내장된 사전 컴파일 WebAssembly 런타임(`p2l_runtime.wasm`)에는 **클린룸 MIT Host 계층이 기본으로 포함되어 있습니다**(공식 SDK 파일은 일절 포함되지 않음). 따라서 **일반 사용자는 컴파일러를 설치하거나 직접 빌드할 필요 없이** 공식 사이트에서 받은 SDK ZIP 파일을 선택하기만 하면 1:1 비교 미리보기를 즉시 활성화할 수 있습니다.

반면 개발자가 자체 프로젝트 연동을 위해 **단독 `p2lrt`(`runtime/`의 `cargo build`)를 수동 컴파일할 때는 기본적으로 Host 계층이 컴파일되지 않으며**(`.p2lrt` 전용), `.moc3` 호환이 필요할 때 `--features cubism-host`로 명시적으로 활성화합니다.

---

## 1. 데스크톱 편집기 원클릭 설치 (컴파일 불필요)

1. Live2D 공식 사이트에서 [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/)(예: `CubismSdkForNative-5-r.5.zip`, 수동 압축 해제 불필요)를 다운로드합니다.
2. PSD2Live에서 다음 중 원하는 방식으로 설치합니다:
   - **설정 화면 원클릭 설치**: **설정 → 그래픽 → Live2D Cubism SDK**에서 **ZIP / 폴더 설치…**를 클릭하고 다운로드한 `.zip`(또는 압축 해제 폴더 / `Live2DCubismCore` 공유 라이브러리)을 선택합니다.
   - **미리보기 캔버스 즉시 설치**: **미리보기** 모드에서 왼쪽 툴바의 **`C`**(또는 왼쪽 아래 상태 캡슐 메뉴의 **Cubism SDK**)를 눌러 `.zip` 또는 폴더를 선택하면 즉시 활성화되어 1:1 비교 미리보기로 전환됩니다.
   - **명령줄 설치**:
     ```bash
     psd2live cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     psd2live cubism status
     psd2live cubism remove
     ```
   - **환경 변수 자동 탐색**: `P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY`(공유 라이브러리 경로) 또는 `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH`(압축 해제된 SDK 루트)를 지정합니다.

**Cubism SDK** 비교 미리보기 선택 시 `p2lrt` Host 계층이 로컬 `Live2DCubismCore`를 구동해 내보낸 `.moc3` + `.model3.json` 번들(내보낸 PNG 프리멀티플라이드 알파 Mipmap, MSAA/SSAA, `.motion3.json`, `EyeBlink`, `Look`, `Breath`, `.pose3.json`, `.exp3.json`, `.physics3.json`)을 그대로 평가하여 `p2lrt`와 1:1로 대조할 수 있습니다.

---

## 2. 개발자용 `p2lrt` 단독 수동 빌드 (기본 Host 미포함, 선택적 활성화)

`runtime/`에서 직접 `cargo build`를 실행할 때는 **기본적으로 `.moc3` Host 계층을 컴파일하지 않습니다**(`p2l_cubism_host_enabled() == false`, 순수 `.p2lrt` 런타임). 기존 `p2l_model_load` / `p2l_rig_load` / `p2l_model_load_file` / `p2l_rig_load_file` 코드를 수정하지 않고 `.p2lrt`와 `.moc3` / `.model3.json` / `.zip` 번들을 자동 감지해 로드하려면 `--features cubism-host` 또는 `--features cubism-sdk`를 전달합니다:

```bash
# 수동 빌드 기본값: Host 계층 미포함 (.p2lrt 전용)
cargo build --release --manifest-path runtime/Cargo.toml

# 선택적 Host 계층 활성화 (방법 1: 실행 시 사용자 로컬 Live2DCubismCore 동적 로드)
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# 선택적 Host 계층 활성화 (방법 2: 컴파일 타임에 로컬 Live2DCubismCore 직접 링크)
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

Windows PowerShell:

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **웹 플레이어(`p2l_runtime.wasm` + `p2l.js`)**: PSD2Live가 내장·내보내기하는 사전 컴파일 `p2l_runtime.wasm`은 기본적으로 `cubism-host`가 활성화되어 있습니다(`.p2lrt`는 외부 스크립트 없이 바로 재생되며, 웹 개발자가 공식 `live2dcubismcore.min.js`를 페이지에 로드하면 `P2LPlayer`로 `.moc3` / `.zip` 번들도 직접 재생할 수 있습니다).
- **편집기 본체 수동 빌드 시 Host 계층 제외**: `-Ppsd2live.cubismHost=false`를 전달하면 Host 계층 없이 빌드할 수 있습니다.

---

## 서드파티 형식 및 구성 요소 고지 (Notice)

본 프로젝트는 독립 오픈소스 도구이며 Live2D Inc.와 어떠한 제휴, 후원 또는 승인 관계도 없습니다. 본 저장소 및 배포 패키지는 어떠한 Live2D Cubism SDK 바이너리, 헤더 또는 독점 구성 요소도 포함하거나 배포하지 않습니다.

본 프로젝트는 어떠한 서드파티 소프트웨어나 상업적 배포 라이선스도 대체하지 않습니다. 공식 런타임 라이브러리를 직접 로드하거나 `.moc3` 등 관련 형식을 사용하는 경우 반드시 공식 경로를 통해 구성 요소를 직접 취득하고, 사용 및 배포 행위가 Live2D Inc.의 적용 가능한 라이선스 계약 및 관련 저작권 규정을 준수하는지 확인하시기 바랍니다.

예시:
- `PSD → PSD2Live → .p2lrt` (`p2lrt` 런타임은 MIT 라이선스)
- `PSD → PSD2Live → .moc3` (관련 EULA 적용)
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt` (관련 EULA 적용)

자세한 내용은 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)를 참고하세요.
