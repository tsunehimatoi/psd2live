<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <a href="README.zh.md">中文</a> · <a href="README.ja.md">日本語</a> · <strong>한국어</strong></sub></p>

# 다른 언어 및 플랫폼에서 `p2l-runtime` 사용하기

`p2l-runtime`은 [PSD2Live](https://github.com/tsunehimatoi/psd2live) 생태계(`p2l-desktop`, `p2l-cli` / `p2l-mcp`, `p2l-runtime` 및 독립 경량 뷰어 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player))의 MIT 라이선스 재생 코어이며, `include/p2l_runtime.h`를 통해 하위 호환 단일 **C ABI 1.10**를 제공합니다. 아래 모든 경로와 명령은 `runtime/` 디렉터리(또는 `p2l-runtime` 저장소 루트) 기준입니다.

**연동에 Rust 툴체인이 필요하지 않습니다**: [`tsunehimatoi/p2l-runtime` Releases](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)에서 바로 사용할 수 있는 사전 빌드 SDK(Windows `x64`/`arm64`, macOS `universal2`, Linux `x86_64`/`aarch64` glibc 및 정적 `musl`, Android NDK, iOS `P2lRuntime.xcframework`, Web/WASM, Godot 4 데스크톱+Android, Unity UPM — 순수 `.p2lrt` 및 `-cubism-host` 변형과 내장 GPU 백엔드를 제외한 경량 **`-lite`** C/C++ SDK 아카이브 포함)를 다운로드하세요. `cargo build --release` 소스 빌드는 세분화된 피처 구성이나 정적 링크가 필요할 때만 수행하면 됩니다. 시작 시 `P2L_ABI_COMPATIBLE(p2l_abi_version())`을 확인한 뒤 다음 중 하나를 선택합니다:
- 내장 하드웨어 가속 GPU 백엔드(`p2l_gpu_*`: **Direct3D 12**, **Direct3D 11**, macOS & iOS **Metal**, `p2l_gpu_target_gl_framebuffer`를 포함한 **OpenGL 3.3 Core / OpenGL ES 3.0**, **Vulkan 1.1+**) 또는 내장 소프트웨어 렌더러(`p2l_render`)로 순수 2D 레이어 메시 씬을 직접 렌더링하거나,
- `include/p2l_runtime.h` 상단의 합성 규칙에 따라 평가된 메시 데이터를 자체 엔진에서 직접 그립니다.

> 완성된 네이티브 Rust + GPU 참조 호스트가 필요하신가요? D3D12, D3D11, Metal, OpenGL 3.3, Vulkan, Software 전반에 `p2l_gpu_*`를 통합한 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)를 확인해 보세요.

## 기본 `.p2lrt` 빌드, 세분화된 GPU 피처 및 선택형 `.moc3` Host 계층

기본값(`cargo build --release`, `strip = "symbols"` 및 기본 피처 `["host-allocator", "gpu-all"]`)에서 `p2l_runtime`은 `.moc3` Host 계층이 없는 순수 `.p2lrt` 런타임으로 컴파일됩니다(`p2l_cubism_host_enabled()`는 `0`을 반환). 바이너리 크기를 줄이려면 기본 피처를 끄고 필요한 GPU 백엔드(`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`)만 선택하거나 GPU 백엔드 없이 평가 + CPU `p2l_render`만 포함하는 `-lite` 빌드를 사용할 수 있습니다(비활성화된 `p2l_gpu_create_*` 심볼도 ABI 호환 스텁으로 유지되며 `NULL`을 반환). Godot 4 확장(`godot/Cargo.toml`)은 기본적으로 `default-features = false`를 사용합니다.

기존 `p2l_rig_load` / `p2l_model_load` / `p2l_rig_load_file` / `p2l_model_load_file` 호출부가 동일한 C ABI를 통해 `.p2lrt`와 `.moc3` / `.model3.json` / `.zip` 번들을 자동 감지하여 로드하도록 하려면 컴파일 시 `--features cubism-host`(동적 로드) 또는 `--features cubism-sdk`(사용자가 직접 확보한 **Cubism SDK for Native**와 컴파일 시 링크)를 활성화합니다:

```bash
# 경량 -lite 빌드(평가 + CPU p2l_render 전용, 내장 GPU 백엔드 제외):
cargo build --release --no-default-features --features host-allocator

# 단일 GPU 백엔드 빌드(예: OpenGL 전용):
cargo build --release --no-default-features --features host-allocator,gpu-opengl

# 런타임 동적 로드를 사용하는 선택형 Host 계층:
cargo build --release --features cubism-host
# 런타임에 공식 Core 라이브러리를 p2l_set_cubism_core(...)로 전달하거나 CUBISM_CORE_LIBRARY / CUBISM_SDK_ROOT를 설정합니다.

# 또는 다운로드한 공식 SDK를 로컬 설치하여 컴파일 시 링크:
./install_external_sdk.sh ~/Downloads/CubismSdkForNative-5-r.5.zip
CUBISM_SDK_ROOT="$PWD/.cubism-sdk" cargo build --release --features cubism-sdk
```

Windows PowerShell의 경우:

```powershell
.\install_external_sdk.ps1 "$HOME\Downloads\CubismSdkForNative-5-r.5.zip"
$env:CUBISM_SDK_ROOT = "$PWD\.cubism-sdk"
cargo build --release --features cubism-sdk
```

제3자 포맷 및 라이선스 안내는 [THIRD_PARTY_NOTICES.md](https://github.com/tsunehimatoi/psd2live/blob/master/THIRD_PARTY_NOTICES.md)를 참고하세요.

## C / C++ 및 Unreal Engine

`examples/c/render_example.c`는 사용자 지정 할당자와 로거를 등록하고 공유 모델을 통해 리그(`.p2lrt`, `.moc3` 또는 `.model3.json`)를 로드한 뒤 클립을 1초 재생하여 소프트웨어 렌더러 프레임을 BMP로 출력합니다. `examples/c/build_example.bat`은 MSVC(`/W4 /WX`)로 이를 C와 C++ 모두로 빌드하여 `target/release/p2l_runtime.dll.lib`에 링크합니다:

```powershell
examples\c\build_example.bat
examples\c\render_example_c.exe model.p2lrt frame.bmp 512
```

Unreal Engine 모듈은 동일한 헤더와 라이브러리를 서드파티 모듈로 통합합니다(`PublicIncludePaths`, 임포트 라이브러리용 `PublicAdditionalLibraries`, DLL용 `RuntimeDependencies`). 매 프레임 `p2l_render` 픽셀을 `UTexture2D`에 업로드하거나 `p2l_mesh_vertices`로 프로시저럴 메시를 구성해 헤더의 블렌드 및 마스크 규칙에 맞는 머티리얼로 그릴 수 있습니다.

## .NET 및 Unity

`bindings/csharp/P2lNative.cs`는 모든 P/Invoke 진입점을 선언하며 `bindings/csharp/generate.py`가 `include/p2l_runtime.h`에서 자동 생성합니다(동기화가 어긋나면 `cargo test`가 실패합니다). `bindings/csharp/P2l.cs`는 문자열 헬퍼와 메모리 바이트 및 파일 경로(`.p2lrt`, `.model3.json`, `.moc3`, `.zip`)를 지원하는 자동 해제 핸들 `P2lRig`를 제공합니다. `bindings/csharp/Smoke.cs`는 `Marshal.Prelink`로 모든 진입점을 검증하고 리그 로드·재생·렌더링을 수행합니다.

Visual Studio Build Tools Roslyn 컴파일러 사용 예:

```powershell
csc /langversion:6 /platform:x64 /out:Smoke.exe bindings\csharp\P2lNative.cs bindings\csharp\P2l.cs bindings\csharp\Smoke.cs
Smoke.exe model.p2lrt
```

Unity 연동 절차:
1. `bindings/csharp/P2lNative.cs`, `bindings/csharp/P2l.cs`, `bindings/unity/P2LCharacter.cs`를 `Assets/`로 복사합니다.
2. 대상 플랫폼의 런타임 라이브러리(`.moc3` 모델을 로드할 경우 공식 `Live2DCubismCore` 포함)를 `Assets/Plugins/`에 배치합니다.
3. 내보낸 `.p2lrt`(또는 `.moc3.zip`) 확장자를 `.bytes`로 바꾸고 `P2LCharacter`를 Quad에 부착합니다.

`P2LCharacter`는 매 프레임 `p2l_render`로 리그를 렌더링하며 파라미터, 표정, 모션 그룹, 히트 영역, 시선, 립싱크를 제어할 수 있는 `Rig`를 노출합니다.

## Android, iOS 및 HarmonyOS NEXT

`build_android.sh`는 NDK clang으로 `arm64-v8a`, `armeabi-v7a`, `x86_64`용 `libp2l_runtime.so`를 `target/android/<abi>/`에 빌드합니다(Unity: `Assets/Plugins/Android/libs/<abi>/`, Android 앱: `jniLibs/<abi>/`):

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
ANDROID_NDK_HOME=/path/to/ndk ./build_android.sh
```

- **iOS**: macOS에서 `cargo build --release --lib --target aarch64-apple-ios`로 정적 라이브러리(`libp2l_runtime.a`)를 빌드합니다(`p2l_gpu_create_metal`을 통한 네이티브 iOS Metal, OpenGL ES 3.0, Vulkan/MoltenVK, Software 지원; `--features cubism-host` / `--features cubism-sdk`는 iOS `Live2DCubismCore` 아카이브도 지원).
- **HarmonyOS NEXT(`ohos`)**: OpenGL ES 3.0, Vulkan, Software 렌더링 및 선택형 `--features cubism-host` 동적 Core 탐색을 지원합니다.

## WebAssembly 및 Godot

웹 플레이어(`web/` / `modules/targets/web`)와 Godot 4 노드([`godot/README.ko.md`](../godot/README.ko.md))가 함께 제공됩니다. 런타임 명세는 각 언어 문서를 참고하세요: [中文](https://github.com/tsunehimatoi/psd2live/blob/master/docs/zh/spec/RUNTIME.md) · [English](https://github.com/tsunehimatoi/psd2live/blob/master/docs/en/spec/RUNTIME.md) · [한국어](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ko/spec/RUNTIME.md) · [日本語](https://github.com/tsunehimatoi/psd2live/blob/master/docs/ja/spec/RUNTIME.md).
