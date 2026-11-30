<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/CUBISM_SDK_SETUP.md) · [English](../../en/guide/CUBISM_SDK_SETUP.md) · **한국어** · [日本語](../../ja/guide/CUBISM_SDK_SETUP.md)

# 선택적 Cubism Native 미리보기

[문서 목록](../README.md) · [CI 및 릴리스](CUBISM_CI_RELEASE.md)

내장 렌더링과 기본 내보내기에는 공식 SDK가 필요하지 않습니다. 이 문서는 공식 런타임의 렌더링과 물리를 확인하기 위한 이 저장소의 네이티브 미리보기 브리지 설정만 다루며, 에디터의 모든 기능이나 모든 픽셀 일치를 보장하지 않습니다.

## 준비 사항

### Windows x64
- CMake 3.16+
- Visual Studio 2022 C++ / MSVC 143
- 로컬 Cubism 5 SDK for Native(5-r.5 디렉터리 구조)
- 필수 파일: `Core/lib/windows/x86_64/143/Live2DCubismCore_MT.lib`

### Linux x86_64 / arm64
- 지원 플랫폼: X11/GLX가 있는 Linux x86_64 및 arm64(XWayland, `xvfb-run` 포함); arm64는 SDK의 실험적 Cubism Core 사용
- 미지원: XWayland 없는 순수 Wayland, musl 기반 Alpine 등
- CMake 3.16+
- C++14를 지원하는 GCC 또는 Clang
- OpenGL / GLX 개발 패키지(예: Debian/Ubuntu는 `libgl1-mesa-dev` 및 `libglx-dev` 또는 `libglx-mesa-dev`, Fedora는 `mesa-libGL-devel`)
- X11 개발 라이브러리(`libx11-dev` / `libX11-devel`)
- 실행 시 사용 가능한 X11 `DISPLAY` 필요(데스크톱 세션 또는 헤드리스 환경에서 `xvfb-run`)
- 로컬 Cubism 5 SDK for Native(5-r.5 디렉터리 구조)
- 필수 파일: `Core/lib/linux/x86_64/libLive2DCubismCore.a`(arm64는 `Core/lib/experimental/linux/arm64/libLive2DCubismCore.a`)

## 빌드 및 배포

### Windows

```powershell
$env:CUBISM_SDK_ROOT = "D:\path\to\CubismSdkForNative-5-r.5"
.\native\build_live2d_renderer.bat -Clean -Deploy
```

저장소 루트에서 실행합니다. `-Deploy`는 DLL과 셰이더를 아래 gitignored 디렉터리로 복사하며, `-Clean`은 기존 빌드 캐시를 비운 뒤 다시 빌드합니다.

```text
src/main/resources/cubism/windows-x86_64/
├── live2d_renderer.dll
└── FrameworkShaders/
```

### Linux

```bash
export CUBISM_SDK_ROOT=/path/to/CubismSdkForNative-5-r.5
./native/build_live2d_renderer.sh --clean --deploy
```

저장소 루트에서 실행합니다. `--deploy`는 공유 라이브러리와 셰이더를 아래 gitignored 디렉터리로 복사하며, `--clean`은 기존 빌드 캐시를 비운 뒤 다시 빌드합니다.

```text
src/main/resources/cubism/linux-x86_64/   (arm64는 linux-arm64/)
├── liblive2d_renderer.so
└── FrameworkShaders/
```

## 확인

앱을 실행해 모델을 열고 미리보기의 렌더러 상태와 로그를 확인합니다. 네이티브 리소스가 없거나 로드하지 못하면 미리보기는 PSD2Live 런타임(p2lrt)으로 전환되고 로그에 Cubism을 사용할 수 없는 원인이 기록됩니다. 런타임 라이브러리마저 사용할 수 없을 때만 편집 캔버스 그리기로 폴백합니다. 화면이 보인다고 해서 SDK가 활성화된 것은 아니므로 반드시 로그를 확인하세요.

## 기타 경로 및 문제 해결

저장소의 `cubism/windows-x86_64/`(또는 `cubism/linux-x86_64/`)에 배치하거나, `CUBISM_SDK_PATH`, `LIVE2D_SDK_PATH`, JVM 속성 `psd2live.cubism.path`로 배포 디렉터리를 지정할 수 있습니다. 이들은 런타임 경로이며, 빌드 시 사용하는 `CUBISM_SDK_ROOT`는 SDK 소스 루트 디렉터리입니다.

네이티브 라이브러리와 `FrameworkShaders`는 반드시 같은 버전으로 짝을 맞춰야 합니다.

### Windows
`VCRUNTIME` / `MSVCP`가 누락된다면 실수로 `/MD`로 빌드되지 않았는지 확인하세요. 현재 스크립트는 `/MT`와 정적 Core를 사용합니다. `dumpbin /DEPENDENTS`로 확인할 수 있습니다.

### Linux
`ldd liblive2d_renderer.so`로 의존성을 확인합니다. 예상 시스템 라이브러리는 `libGL.so`, `libGLX.so`(또는 Mesa GLX), `libX11.so`, `libpthread.so`, `libdl.so`입니다.

오프스크린 미리보기는 GLX 컨텍스트를 생성하므로 유효한 X11 `DISPLAY`가 필요합니다. 그래픽 환경이 없다면 Xvfb를 설치해 `xvfb-run -a ./gradlew run`(또는 `xvfb-run -a java -jar …`)처럼 실행하세요. `DISPLAY`가 없으면 네이티브 초기화가 실패해 PSD2Live 런타임으로 전환됩니다(런타임 라이브러리도 없을 때만 편집 캔버스 그리기로 폴백).

환경 변수를 변경한 뒤에는 앱을 실행하는 프로세스를 다시 시작하세요.

이 저장소는 오픈소스 브리지 코드만 제공하며 공식 Core, Framework, 셰이더는 포함하지 않습니다. SDK는 직접 취득하고 해당 라이선스를 준수해야 하며 이 문서는 라이선스 부여가 아닙니다.

자동 빌드와 Cubism 포함 릴리스 절차는 [CUBISM_CI_RELEASE](CUBISM_CI_RELEASE.md)를 참고하세요(공개 저장소에서는 SDK zip을 공개 Release에 첨부하지 마세요).

[Native build](../../../native/live2d_renderer/README.md) · [빌드 스크립트](../../../native/) · [Third-party notices](../../../THIRD_PARTY_NOTICES.md)
