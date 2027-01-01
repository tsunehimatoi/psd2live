<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/DEVELOPMENT.md) · [English](../../en/guide/DEVELOPMENT.md) · **한국어** · [日本語](../../ja/guide/DEVELOPMENT.md)

# 개발 및 명령줄(CLI)

[문서 목록](../README.md) · [사용 가이드](USER_GUIDE.md) · [내보내기 대상](../spec/EXPORT_TARGETS.md) · [외부 런타임 및 Host 설정](EXTERNAL_SDK_SETUP.md)

이 문서는 소스에서 직접 실행하거나 CLI를 사용하거나 개발에 참여하는 독자를 대상으로 합니다. 배포판에는 런타임이 포함되어 있으므로 일반 데스크톱 사용자는 읽지 않아도 됩니다.

---

## 1. 환경 준비

- **JDK 25**: Windows에서는 시스템 창 프레임(최대화, 스냅, 테두리 크기 조절)을 유지하면서 앱이 제목 표시줄을 그릴 수 있는 **JetBrains Runtime(JBR) 25**을 권장합니다. 다른 JDK 25로도 빌드·테스트·실행할 수 있습니다.
  - Windows 패키징(`createDistributable`, `packageExe`)은 기본적으로 JBR 25 SDK와 Windows SDK의 `mt.exe`를 요구합니다. 비-JBR로 패키징하려면 `-Ppsd2live.allowNonJbr=true`를 추가하세요.
  - macOS의 `packageDmg`는 Swift 래퍼로 시스템 창 프레임을 유지하며 Gradle을 실행하는 임의의 JDK 25로 빌드할 수 있습니다.
- **Gradle**: 저장소 내장 Wrapper를 사용합니다. Windows는 `.\gradlew.bat`, Linux / macOS는 `./gradlew`(이하 `./gradlew`로 통일).
- **선택 구성 요소**:
  - **`.moc3` 비교 미리보기 및 Host 계층**: 데스크톱 Gradle 빌드는 기본적으로 Host 계층을 활성화하며([외부 런타임 및 Host 설정](EXTERNAL_SDK_SETUP.md) 참고), `runtime/` 단독 `cargo build`는 기본적으로 Host 계층을 포함하지 않습니다.
  - **Rust 런타임(`runtime/`) 및 독립 데스크톱 호스트(`native/desktop-host/`)**: 버전 조건을 만족하는 `cargo`가 설치되어 있으면 `p2l_runtime`(`buildRuntime`)과 데스크톱 GUI 전용 `psd2live_desktop_host`(`buildDesktopHost`, Skiko 창 연동 및 제로카피 GPU 벡터 오버레이 담당; 헤드리스 배포판이나 MIT `p2l-runtime`에는 포함되지 않음)를 자동 빌드합니다. Windows / Linux / macOS에 `cargo`가 없으면 기본적으로 CI 사전 빌드(`runtime-prebuilt`)에서 소스 해시별로 내려받아 SHA-256을 검증하며(`fetchPrebuiltRuntime` / `fetchPrebuiltDesktopHost`, `-Ppsd2live.prebuiltRuntime=false`로 비활성화), 오프라인이거나 찾지 못하면 내장 평가기로 폴백합니다. 네이티브 코드를 반복 개발할 때는 `-Ppsd2live.fastRuntime=true`로 LTO를 꺼서 컴파일을 빠르게 할 수 있습니다(패키징에는 사용 금지).

---

## 2. 실행 및 명령줄(CLI)

```bash
./gradlew run                                     # 인수 없음: GUI 실행(Windows는 tools/run-gui.bat 직접 실행 가능)
./gradlew run --args="--help"                     # 전체 CLI 도움말 보기
python tools/examples/fetch.py --case tml         # 고정 예제 소재 다운로드
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
```

### PSD 직접 내보내기 인수

기본값은 [`Main.kt`](../../../src/main/kotlin/io/github/psd2live/Main.kt) 기준입니다(참고: GUI 초기 메시 간격은 `PipelineConfig`의 `40`, CLI 기본값은 `64`).

| 인수 | 기본값 | 설명 |
| --- | --- | --- |
| `--input <path>` | 필수 | 입력 레이어드 PSD |
| `--output <path>` | PSD와 같은 폴더의 `psd2live-output` | 내보내기 폴더 |
| `--lang <zh\|en\|ja\|ko>` | 시스템 언어 | 출력 및 로그 언어 |
| `--atlas <size>` | `4096` | 텍스처 아틀라스 크기 |
| `--mesh-spacing <px>` | `64` | 메시 간격 |
| `--mesh-pixels` | 꺼짐 | 긴 변 2048 px 정규화 문서 단위 대신 원본 픽셀 기준으로 메시 길이 계산 |
| `--mesh-wrap <단위>` | `0` | 래핑 토폴로지 너비; 이 값보다 좁은 외곽 틈을 닫음 |
| `--head-strength <value>` | `1.0` | 머리 변형 강도 |
| `--body-strength <value>` | `1.0` | 몸통 변형 강도 |
| `--mesh-only` | 꺼짐 | 메시만 생성 |
| `--no-deformers` | 꺼짐 | 디포머 생성 안 함 |
| `--no-see-through` | 꺼짐 | 눈썹과 눈 모두 앞머리 투과 비활성화(기본은 모두 투과) |
| `--no-see-through-eyes` | 꺼짐 | 눈만 앞머리 투과 비활성화(`--see-through-eyes`는 호환용 유지) |
| `--see-through-opacity <0..1>` | `0.5` | 눈썹·눈 앞머리 투과 불투명도 |
| `--no-motions` / `--no-physics` | 꺼짐 | 모션 또는 물리 생성 끄기 |
| `--no-cmo3` / `--no-moc3` / `--no-json` | 꺼짐 | 해당 출력 끄기(셋 중 하나 이상 유지 필요) |
| `--clear-user-data` | — | 단독 실행: 현재 사용자 설정, 작업 공간 저장소 및 `~/.psd2live` 삭제 후 종료(에디터 실행 중이면 1 반환) |

### 하위 명령과 설치판 런처

설치판 또는 헤드리스 포터블 패키지는 통합 명령줄 진입점 **`p2l`**을 제공합니다(전용 바로가기 `p2l-desktop`, `p2l-cli`, `p2l-mcp`도 함께 등록되며 구 명칭 `psd2live`는 호환 유지. 소스에서 실행할 때는 `./gradlew run --args="<하위 명령>"` 사용).

- **백그라운드 서비스 및 명령줄 호출(`server` / `call` / `help` / `companion`)**:
  ```bash
  p2l server start --daemon --idle-timeout 600   # 백그라운드 헤드리스 인스턴스 시작(--companion 트레이 컴패니언 모드 지원)
  p2l server list                                # 실행 중인 모든 GUI / 컴패니언 / 헤드리스 인스턴스 목록 조회
  p2l call workspace_overview                    # 컨텍스트를 자동 보완해 임의의 공개 작업 호출
  p2l help search modifier                       # 작업 계약과 내장 매뉴얼 오프라인 검색
  p2l companion --open ./model.psd2live          # 데스크톱 컴패니언 모드 시작(트레이 상주 + 온디맨드 팝아웃)
  ```
- **다중 대상 내보내기(`targets` / `export`)**: 중립 IR을 통해 `.psd2live` 또는 PSD를 내보내고 `<이름>.<대상>.report.json` 손실 리포트를 출력합니다(종료 코드: `0` 성공, `1` 실패, `2` 인수 오류).
  ```bash
  p2l targets
  p2l export model.psd2live --target gif --set clip=Nod --set size=512 --output out/gif
  ```
- **헤드리스 애니메이션(`animation`)**: 조회, 녹화, 애니메이션 템플릿 적용, 물리/립싱크 베이크(모든 출력 경로는 새 파일이어야 함; 사용 예시는 [애니메이션 가이드](ANIMATION.md) 참고).
  ```bash
  p2l animation --help
  p2l animation list model.psd2live
  p2l animation bake-physics model.psd2live Nod out.psd2live
  p2l animation bake-lip model.psd2live voice.wav out.psd2live
  ```
- **헤드리스 MCP 서버 및 네이티브 Stdio 브리지(`mcp`)**: 창과 Compose 상태를 만들지 않고 Streamable HTTP 또는 네이티브 Stdio MCP 엔드포인트를 바로 노출합니다(기본 저장소는 `~/psd2live-mcp`로 데스크톱과 분리됨; `P2L_MCP_*` 및 구버전 `PSD2LIVE_MCP_*` 환경 변수 지원).
  ```bash
  p2l mcp [--port N] [--token T] [--store DIR] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all] [--strict-scope]
  p2l-mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]
  ```
- **외부 구성 요소 관리(`cubism` / `ffmpeg`)**: 사용자 관리 로컬 Cubism Core와 FFmpeg를 필요에 따라 설치, 조회 또는 제거합니다(SHA-256 검증 및 미러 지원).
  ```bash
  p2l cubism status | install <ZIP 또는 디렉터리> | remove
  p2l ffmpeg status | download | install <경로> | remove
  ```

---

## 3. 테스트 및 패키징

```bash
./gradlew unitTest                                 # 빠른 단위·계약 테스트(scenario 및 외부 worker/plugin 제외)
./gradlew integrationTest                          # 시나리오 및 외부 worker/plugin 통합 테스트
./gradlew test                                     # 전체 일상 JVM 회귀 테스트
./gradlew test pluginBuildTest                     # 전체 회귀 + 외부 플러그인 실제 컴파일 및 핫스왑 검증
./gradlew test --tests "io.github.psd2live.scenario.CatalogContractsTest"
./gradlew createDistributable                      # 런타임 포함 앱 디렉터리 생성
./gradlew packageDistributionForCurrentOS          # 현재 플랫폼 설치 파일(Win: Inno Setup exe / Linux: deb / macOS: dmg)
./gradlew packageDmg                               # macOS 전용: Swift 래퍼 포함 DMG(macOS 13+ 필요)
```

### 패키징 및 런타임 스모크 검사

- **패키징 내장 worker 검사**: 알고리즘 플러그인은 패키지 내부 `java.home/bin/java`로 독립 JVM을 실행합니다. 패키징 후 시스템 JDK가 없는 환경과 공백/비영문 경로에서 정상 실행되는지 확인합니다.
  ```bash
  python3 packaging/smoke-test-workers.py build/compose/binaries/main/app/PSD2Live
  ```
- **Linux 런처 검사**: Linux 앱 이미지는 긴 클래스패스 실행 문제를 피하기 위해 매니페스트 `Class-Path` JAR을 사용합니다. JDK나 패키징 설정을 바꾼 뒤 실행하세요.
  ```bash
  python3 packaging/linux/smoke-test.py build/compose/binaries/main/app/PSD2Live
  ```
- **독립 사용자 디렉터리로 GUI 실행**(설치된 버전의 작업 공간과 `~/.psd2live/preferences.json`에 영향을 주지 않음):
  ```bash
  ./gradlew writeRunArgs
  "$JAVA_HOME/bin/java" "-Duser.home=$PWD/build/gui-check/home" "-Dpsd2live.prefs.dir=$PWD/build/gui-check/home/prefs" @build/run/jvm.args
  ```
- **Git 플러그인 배포 테스트**: 로컬에 Git과 `git daemon`이 필요하며 `PSD2LIVE_PLUGIN_GIT_TEST=1`을 설정한 뒤 `./gradlew test --tests '*ModifierPluginTest.gitTagsAndCommitsInstallPrebuiltPinnedPackages'`를 실행합니다.
- **Host 계층 및 세분화된 GPU 경량화**: 데스크톱 Gradle 빌드와 사전 컴파일 WASM은 기본적으로 `cubism-host`를 활성화하며(`-Ppsd2live.cubismHost=false`로 제외 가능), `runtime/` 단독 수동 `cargo build`의 기본 피처는 `["host-allocator", "gpu-all"]`(`strip = "symbols"` 적용, Host 계층 제외)입니다. `--no-default-features`와 세분화된 `gpu-*` 피처(`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`) 또는 `--features host-allocator`(`-lite`)로 필요한 백엔드만 선택할 수 있습니다([외부 런타임 및 Host 설정](EXTERNAL_SDK_SETUP.md) 참고). 네이티브 코드 수정 후에는 `cargo check --locked --manifest-path runtime/Cargo.toml --no-default-features`와 `cargo test --locked --manifest-path native/desktop-host/Cargo.toml`로 빠르게 검증할 수 있습니다.
- **외부 예제 소재**: [psd2live-examples](https://github.com/tsunehimatoi/psd2live-examples)와 `tools/examples/fixtures.lock.json`으로 버전과 해시가 고정되어 있으며 `python tools/examples/fetch.py --case <id>`(또는 `--all`)로 `examples/<id>/`에 내려받습니다.

---

## 4. 개발 검사 도구

`src/test/kotlin/io/github/psd2live/tools/`의 수동 육안 검사 및 진단 도구는 `PSD2LIVE_TOOLS=1`을 설정했을 때만 컴파일·실행됩니다(일상 `./gradlew test`에서는 자동 건너뜀). 출력은 `build/tools/`에 모입니다.

```bash
PSD2LIVE_TOOLS=1 PSD2LIVE_SAMPLE=tml ./gradlew test --tests "io.github.psd2live.tools.ExportGoldenTool"
```

| 분류 | 대표 도구 | 용도 |
| --- | --- | --- |
| 내보내기 및 골든 샘플 | `ExportGoldenTool`, `ExportGoldenComparisonTool`, `LayoutGoldenTool`, `SafetyGoldenTool`, `CubismCoreCheckTool` | 리팩터링 전후 내보내기 다이제스트 바이트 단위 대조, 지오메트리 안전 분류, Cubism Core 일치 검증 |
| 렌더링 및 시각 비교 | `MotionSheetTool`, `RigReviewTool`, `FitDetectionTool`, `CubismParityTool`, `ShadowVisualTool`, `P2lrtShadowVisualTool`, `DeformerDeletionVisualTool`, `ArtPrimitiveV2VisualTool` | 포즈 시트, 모션 GIF, 특징점 피팅 오버레이, 렌더러 비교 이미지 출력 |
| 메시 및 스켈레톤 | `MeshTraceTool`, `StructureMeshTool`, `SkeletonAutoViewTool`, `SkeletonBakeDiffTool`, `ModelProfileTool`, `RigStudyTool` | 외곽선 트레이싱, 구조 재배치, 자동 스켈레톤, 완성 모델 프로파일 검사 |
| 시뮬레이션 및 런타임 | `SimBakeSuite`, `DirectSimulationReviewTool`, `RuntimeConformanceTool`, `RuntimeSamplesTool`, `DragonBonesFidelityTool`, `WebPlayerCheckTool`, `GodotLayerSamplesTool` | 시뮬레이션 및 Rust/Web/Godot/DragonBones 런타임 일치성 참조 데이터 생성 |
| UI 및 종단간 검사 | `ExportDialogTool`, `ModalDialogTool`, `CanvasLookSheetTool`, `TextureWorkspaceTool`, `LayoutPanelsTool`, `LayoutWindowTool`, `LinuxWindowModesTool` | 대화 상자, 테마 스타일, 텍스처/소재 작업 공간, Linux 창 모드 확인 |
| 성능 진단 | `FirstCorrectFrameTool`, `WindowActivationTool`, `CanvasPerfTool`, `PreviewFpsTool`, `CommitPerfTool`, `ModifierPerfTool`, `OpenPerfTool`, `SavePerfTool`, `ExportPerfTool`, `TexturePerfTool` | 첫 프레임, 캔버스 FPS, 커밋/열기/저장/내보내기 단계별 소요 시간 측정 |
| 장시간 종단간 시나리오 | `ExportTargetsScenario`, `GenerateAndRigScenario`, `PaintAndReplaceScenario`, `SplitThenRegenerateScenario`, `Cmo3ImportScenario`, `MotionScenario` | 합성 캐릭터 기준 전체 파이프라인 및 콜드 리플레이 검증 |

자주 쓰는 환경 변수: `PSD2LIVE_SAMPLE`(`tml`/`ds` 또는 PSD 경로), `PSD2LIVE_GOLDEN_LABEL`(골든 샘플 라벨), `PSD2LIVE_TEST_CUBISM_CORE`(공식 Core 동적 라이브러리 경로), `-Ppsd2live.testHeap=8g`(대형 모델용 테스트 힙 확장).

---

## 5. 코드 구조 및 핵심 불변식

저장소는 루트 프로젝트와 21개 Gradle 하위 모듈로 구성됩니다([`settings.gradle.kts`](../../../settings.gradle.kts) 참고).

```text
psd2live/
├─ src/main/kotlin/io/github/psd2live/
│  ├─ document/          # 권위 픽셀 풀, 씬 상태, 아틀라스 규약 및 값 타입(core/project/application/ui 미의존)
│  ├─ rig/               # 리그 모델, 키폼 및 디포머 데이터 구조
│  ├─ codec/             # 원본 이미지 및 포맷 코덱
│  ├─ core/              # 생성 파이프라인, 모디파이어 스택, 플러그인 런타임 및 품질 검사
│  ├─ project/           # WorkspaceDocument, WorkspaceStore, .psd2live v3 아카이브
│  ├─ migration/         # 구버전 v1/v2/legacy 프로젝트의 명시적 일괄 변환 경계
│  ├─ application/       # WorkspaceRuntime, 호스트, 명령 등록 및 스키마(ui/Compose 미의존)
│  ├─ history/           # 분기형 Merkle 실행 취소 / 다시 실행
│  ├─ agent/             # 로컬 MCP 서버 및 공개 작업
│  ├─ help/              # 오프라인 검색 도움말 및 매뉴얼 색인
│  ├─ render/            # 편집 캔버스 및 p2lrt 네이티브 GPU 렌더링
│  ├─ ui/                # Compose Desktop UI, ViewModel, 테마, 단축키, 인터랙티브 튜토리얼
│  ├─ i18n/              # 4개 언어 문구 로더(modules/app-core/src/main/resources/i18n/)
│  └─ util/              # 공용 유틸리티
├─ format-model/         # 중립 리깅 IR(MIT)
├─ format-compile/       # 내보내기 컴파일 프레임워크 및 손실 리포트(MIT)
├─ format-eval/          # 런타임 평가 바인딩(MIT)
├─ algorithm-api/        # 독립 JVM 알고리즘 계약(MIT)
├─ algorithm-worker/     # 외부 알고리즘 상주 워커 프로세스 호스트
├─ algorithms/           # 내장 알고리즘(binding / geometry / motion / physics / shadow / simulation / swing)
├─ targets/              # 내보내기 대상(cubism / raster / psd / spine / runtime / web / gltf / unity / dragonbones)
├─ extensions/plugin-sdk/           # Python / Rust 플러그인 SDK 및 패키징 스크립트
├─ plugins/              # 네이티브 플러그인(native-core)
├─ runtime/              # 순수 Rust 런타임(p2l-runtime, MIT, 세분화된 gpu-* 경량화 지원), Web / Godot 바인딩
├─ native/               # 데스크톱 GUI 전용 독립 네이티브 호스트 크레이트(native/desktop-host -> psd2live_desktop_host; 헤드리스 및 MIT 런타임 제외) 및 선택적 참조 도구
└─ packaging/            # Windows / Linux / macOS 패키징 및 스모크 스크립트
```

### 핵심 불변식

- **모듈 및 계층 의존성**: MIT 모듈(`format-*`, 오픈 `targets:*`, `algorithm-api`)은 GPL 모듈에 의존할 수 없습니다. 루트 프로젝트의 패키지 경계는 `LayerDependencyTest`로 강제되며 파이프라인이나 비즈니스 로직을 Compose UI에 작성하지 않습니다.
- **단일 권위 상태 및 명시적 마이그레이션**: 픽셀은 `AssetPool`, 씬/레이어/메시/디포머/바인딩은 `SceneState`, 아틀라스 배치는 `AtlasSpec`에만 보관하며 구조 공유로 Merkle 히스토리에 저장합니다. 구버전 형식은 `migration/` 경계에서 한 번만 명시 변환하며 활성 코드에 이중 사본이나 구 리플레이 분기를 남기지 않습니다(`SingleStateArchitectureContractTest` 및 `LayerDependencyTest`로 보호). GUI와 MCP가 동일한 작업을 공유합니다. 자세한 내용은 [문서 계층](../spec/DOCUMENT_LAYER.md)을 참고하세요.
- **4개 언어 동기화**: UI 문구는 `Messages{,_zh_CN,_ja,_ko}.properties`(`CatalogContractsTest`), 앱 내 매뉴얼은 `manual/{zh,en,ja,ko}/`(`ManualTest`), 새 소식은 `src/main/resources/whatsnew/<언어>.md`(`WhatsNewTest`)를 4개 언어로 동기화합니다.
- **배포 파일 확인**: 런타임 모델을 내보낼 때는 `.model3.json`이 참조하는 모든 파일을 함께 전달해야 합니다. `.psd2live.json`은 진단 리포트일 뿐이므로 편집을 이어 가려면 `.psd2live` 프로젝트로 저장하세요.

### 데이터 흐름 및 주요 개발 레시피

```mermaid
flowchart LR
    Doc["WorkspaceDocument<br/>(AssetPool + SceneState + AtlasSpec + 설정)"] --> Eval["모디파이어 스택 및 씬 평가<br/>(Immediate-Mode 단일 권위 상태)"]
    Eval --> IR["RigIrCompiler -> RigIR"]
    IR --> Export["ExportTarget<br/>(Cubism / p2lrt / Web / Unity / 영상)"]
```

- **편집 작업 추가**: `document/scene/` / `core/`에 결정적 상태 갱신을 구현 → `application/operations/WorkspaceAuthoringOperations.kt`에 작업과 엄격한 스키마 등록 → UI는 `beginEditorGesture` / `beginEditorField`로 동일 명령 실행 → 실행취소 및 저장/재오픈 테스트 작성.
- **UI 및 단축키 추가**: `LocalToolColors` / `LocalToolTypography` / `PanelChrome` / `Compact*` 재사용, 단축키는 `ui/state/prefs/ShortcutRegistry.kt`에만 등록, 4개 언어 `Messages*.properties` 동기화.
- **생성기 / 내보내기 대상 추가**: 생성기는 `core/DocumentGenerators.kt` 및 `GeneratedOverrides`에 등록; 내보내기 대상은 `:format-compile`의 `ExportTarget` 구현(타임스탬프·랜덤 ID 금지).
- **핵심 계약 테스트**: `LayerDependencyTest`, `SingleStateArchitectureContractTest`, `CatalogContractsTest`, `ManualTest`, `ProjectFormatV3Test`, `P2lRuntimeValidationTest`, `pluginBuildTest`.

---

관련 문서: [기여 가이드](../../../.github/CONTRIBUTING.md) · [플러그인 개발 및 핫 리로드](PLUGIN_DEVELOPMENT.md) · [외부 런타임 및 Host 설정](EXTERNAL_SDK_SETUP.md) · [CI 및 릴리스](CI_RELEASE.md) · [`build.gradle.kts`](../../../build.gradle.kts)
