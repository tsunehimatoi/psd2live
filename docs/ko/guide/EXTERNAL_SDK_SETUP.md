<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/EXTERNAL_SDK_SETUP.md) · [English](../../en/guide/EXTERNAL_SDK_SETUP.md) · **한국어** · [日本語](../../ja/guide/EXTERNAL_SDK_SETUP.md)

# 외부 `.moc3` 런타임 설정 및 멀티플랫폼 연동 가이드

[문서 목차](../../README.md) · [CI 및 릴리스](CI_RELEASE.md)

PSD2Live 데스크톱 배포 패키지와 내보내기된 Web 런타임(`p2l_runtime.wasm`)에는 **클린룸 MIT Host 계층이 기본으로 포함되어 있습니다**(공식 SDK 파일은 일절 포함되지 않음). 대부분의 사용자는 **컴파일러를 설치하거나 직접 빌드할 필요가 없으며**, 목적에 맞는 항목만 따라 하면 됩니다:

| 원하는 작업 | 빌드 필요 여부 | 해당 섹션 |
| --- | --- | --- |
| PSD2Live 데스크톱 앱에서 1:1 Cubism 비교 미리보기 사용 | **빌드 불필요** | [1. 데스크톱 편집기 원클릭 설치](#1-데스크톱-편집기-원클릭-설치빌드-불필요) |
| 웹에서 하나의 플레이어로 `.p2lrt`와 `.moc3` / `.zip`을 함께 렌더링 | **빌드 불필요** | [2. Web 웹페이지 호환 연동](#2-web-웹페이지-호환-연동빌드-불필요) |
| 자체 네이티브 앱(C / C++ / C# / Godot / Unity / 모바일 등)에 `p2lrt` 연동 | **빌드 불필요**(사전 빌드 SDK) | [3. 네이티브 연동: 사전 빌드 SDK 또는 선택적 소스 빌드](#3-네이티브-연동-사전-빌드-sdk-또는-선택적-소스-빌드) |

---

## 1. 데스크톱 편집기 원클릭 설치(빌드 불필요)

1. Live2D 공식 사이트에서 [**Cubism SDK for Native**](https://www.live2d.com/download/cubism-sdk/download-native/)(예: `CubismSdkForNative-5-r.5.zip`, 수동 압축 해제 불필요)를 다운로드합니다.
2. PSD2Live에서 아래 방법 중 하나로 설치합니다:
   - **설정 화면 설치**: **설정 → 그래픽 → Live2D Cubism SDK**에서 **ZIP / 폴더 설치…**를 클릭하고 다운로드한 `.zip`(또는 압축 해제 폴더 / `Live2DCubismCore` 공유 라이브러리)을 선택합니다.
   - **미리보기 캔버스 즉시 설치**: **미리보기** 모드에서 왼쪽 툴바의 **`C`**(또는 왼쪽 아래 상태 캡슐 메뉴의 **Cubism SDK**)를 눌러 `.zip` 또는 폴더를 선택하면 즉시 활성화됩니다.
   - **명령줄 설치**:
     ```bash
     p2l cubism install ~/Downloads/CubismSdkForNative-5-r.5.zip
     p2l cubism status
     p2l cubism remove
     ```
   - **환경 변수 자동 탐색**: `P2L_CUBISM_CORE` / `CUBISM_CORE_LIBRARY`(공유 라이브러리 경로) 또는 `CUBISM_SDK_ROOT` / `CUBISM_SDK_PATH`(압축 해제된 SDK 루트)를 지정합니다.

**Cubism SDK** 미리보기를 선택하면 로컬 `Live2DCubismCore`를 통해 실제 내보낸 `.moc3` + `.model3.json` 번들(텍스처, `.motion3.json`, `EyeBlink`, `Look`, `Breath`, `.pose3.json`, `.exp3.json`, `.physics3.json`)을 평가하여 `p2lrt`와 1:1로 비교할 수 있습니다.

---

## 2. Web 웹페이지 호환 연동(빌드 불필요)

PSD2Live에서 **Web** 대상으로 내보내면 `p2l.js`와 사전 컴파일된 `p2l_runtime.wasm`(`cubism-host` 활성화 포함)이 생성됩니다. WASM이나 SDK를 별도로 빌드할 필요 없이, 동일한 코드로 `.p2lrt`와 `.moc3` 번들을 모두 렌더링할 수 있습니다:

### 준비 파일

아래 파일을 같은 정적 디렉터리에 배치합니다:
- `p2l.js`, `p2l_runtime.wasm` (PSD2Live의 **Web** 내보내기 결과물 사용)
- 모델 파일: `.p2lrt` 또는 `.model3.json` + `.moc3` + 텍스처/모션이 담긴 `.zip`
- **`.p2lrt`만 재생할 때**: 추가 스크립트가 필요 없습니다.
- **`.moc3` / `.zip`도 호환할 때**: Live2D 공식 사이트에서 [**Cubism SDK for Web**](https://www.live2d.com/download/cubism-sdk/download-web/)을 직접 다운로드한 뒤 `Core/live2dcubismcore.min.js`를 같은 디렉터리에 복사합니다.

### 최소 예제

```html
<!doctype html>
<meta charset="utf-8">
<canvas id="stage" style="width: 100vw; height: 100vh; display: block;"></canvas>

<!-- .p2lrt만 재생하면 이 줄은 생략 가능. .moc3 / .zip을 로드하려면 직접 받은 공식 Core를 포함 -->
<script src="./live2dcubismcore.min.js"></script>

<script type="module">
  import { P2LPlayer } from "./p2l.js";

  const canvas = document.getElementById("stage");
  // 형식 자동 감지: .p2lrt 또는 .moc3 .zip 번들 모두 그대로 전달 가능
  const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.p2lrt");
  // .moc3 번들을 불러오려면 세 번째 인자만 바꾸면 됩니다:
  // const player = await P2LPlayer.create(canvas, "./p2l_runtime.wasm", "./model.zip");

  // 두 형식 모두 제어 API가 동일합니다
  player.play(player.clips[0] ?? null);
  player.expression(player.expressions[0] ?? null);
  player.lipSync(0.5);
  player.lookAt(0.2, 0.1);
</script>
```

### 사용 시 참고 사항

- **HTTP로 열기**: 브라우저는 `file://` 경로의 `fetch`와 ES 모듈을 차단하므로, 로컬 테스트 시 정적 서버(예: `python -m http.server`)로 열어야 합니다.
- **`.moc3`는 `.zip`으로 묶기**: 단독 `.moc3` 파일에는 텍스처와 설정이 없습니다. `.model3.json`, `.moc3`, 텍스처, 모션 파일을 하나의 `.zip`으로 묶어 `P2LPlayer.create`에 전달하세요.
- **동적 모델 전환**: URL 쿼리(`new URLSearchParams(location.search).get("rig")`)나 `player.dispose()` 후 재생성으로 `.p2lrt`와 `.zip` 사이를 자유롭게 전환할 수 있습니다.

---

## 3. 네이티브 연동: 사전 빌드 SDK 또는 선택적 소스 빌드

### 권장: 사전 빌드 패키지 바로 사용(Rust / NDK / Xcode 불필요)

독립 MIT 저장소 [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)의 매 릴리스에서는 순수 `.p2lrt` 표준판과 동적 로드 Host 계층이 포함된 `-cubism-host` 변형(Cubism SDK 바이너리 미포함)을 모두 GitHub Actions로 미리 빌드해 제공합니다:

- **C/C++ 데스크톱 SDK**: Windows `x64`/`arm64`, macOS `universal2`, Linux `x86_64`/`aarch64`(glibc 및 정적 `musl`) — **전체(`gpu-all`)**와 내장 GPU 백엔드를 제외한 경량 **`-lite`**(평가 + CPU `p2l_render`) 아카이브 모두 제공
- **모바일**: Android NDK(`arm64-v8a` / `armeabi-v7a` / `x86_64`), iOS `P2lRuntime.xcframework`(`arm64` 기기 + `arm64`/`x86_64` 유니버설 시뮬레이터)
- **엔진 및 Web**: Godot 4.3+ 애드온(데스크톱 + Android, `default-features = false` 경량 빌드), Unity UPM(데스크톱 + Android + iOS), Web/WASM

`.moc3`까지 지원하려면 `-cubism-host` 패키지를 다운로드한 뒤 실행 시 `p2l_set_cubism_core(...)`, `CUBISM_CORE_LIBRARY` 또는 `CUBISM_SDK_ROOT`로 직접 확보한 공식 `Live2DCubismCore`를 지정하면 별도 컴파일 없이 바로 사용할 수 있습니다.

### 선택: 소스에서 직접 빌드(커스텀 구성 또는 컴파일 시 정적 링크용)

`runtime/`에서 직접 `cargo build`를 실행할 때는 **기본적으로 `.moc3` Host 계층을 컴파일하지 않습니다**(기본 피처 `["host-allocator", "gpu-all"]`, 릴리스 `strip = "symbols"`, `p2l_cubism_host_enabled() == false`, 순수 `.p2lrt` 런타임). 세분화된 GPU 백엔드(`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`)를 경량화하거나 컴파일 시 정적 링크가 필요한 경우 해당 feature를 명시적으로 켭니다:

```bash
# 기본값: Host 계층 미포함, 6개 GPU 백엔드 활성(.p2lrt 전용, MIT)
cargo build --release --manifest-path runtime/Cargo.toml

# 경량 -lite: 평가 + CPU p2l_render 전용(또는 필요한 gpu-* 백엔드만 선택)
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator
cargo build --release --manifest-path runtime/Cargo.toml --no-default-features --features host-allocator,cubism-host

# 방법 1: Host 계층 활성화 (실행 시 사용자 로컬 Live2DCubismCore 동적 로드)
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-host

# 방법 2: Host 계층 활성화 (컴파일 시 로컬 Live2DCubismCore 직접 링크)
./runtime/install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/runtime/.cubism-sdk" cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

Windows PowerShell:

```powershell
.\runtime\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\runtime\.cubism-sdk"
cargo build --release --manifest-path runtime/Cargo.toml --features cubism-sdk
```

- **편집기 본체 소스 빌드에서 Host 계층 제외**: `-Ppsd2live.cubismHost=false`를 전달하면 Host 계층 없이 빌드할 수 있습니다.

---

## 서드파티 형식 및 구성 요소 고지（Notice）

본 프로젝트는 Live2D Inc.와 무관한 독립 오픈소스 소프트웨어이며 Live2D Cubism SDK 파일을 포함하거나 배포하지 않습니다. Live2D Cubism SDK, Live2D Cubism Editor 및 관련 상표는 본 프로그램이 제공하는 것이 아니라 사용자가 직접 도입·사용하는 것이므로, 작업 흐름의 어느 단계에서든 해당 구성 요소나 독점 형식(`.moc3` 로드 또는 `Live2D Cubism Editor` 처리 포함)을 사용하는 경우 사용자는 적용되는 Live2D EULA / SDK / 배포 라이선스를 준수하고 이에 따른 모든 책임을 스스로 부담합니다. Live2D 요소가 전혀 개입되지 않은 순수 오픈소스 경로(`PSD → PSD2Live → .p2lrt`)에는 MIT(`p2lrt`) 및 GPL-3.0(앱)이 적용됩니다. 본 안내는 정보 제공 목적이며 전문적인 법률 자문이 아닙니다.

전체 내용은 [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md)를 참고하세요.
