<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [English](../../en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · **한국어** · [日本語](../../ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

# 알고리즘 플러그인 프로토콜 및 계약

[문서 목록](../README.md) · [알고리즘 플러그인 가이드](../guide/ALGORITHM_PLUGINS.md) · [프로젝트 형식 v3](PROJECT_FORMAT.md) · [중립 리그 IR 및 내보내기 대상](EXPORT_TARGETS.md)

이 규격은 PSD2Live의 통합 3모드 플러그인 런타임, 동결 호스트 ABI, 매니페스트 및 워커 통신 프로토콜, 패키징과 공용 리소스 풀 정책, 그리고 SHA-256 신뢰 검증 계약을 정의합니다.

---

## 1. 통합 3모드 플러그인 런타임

모든 알고리즘 플러그인은 `plugin.json`의 `runtimeMode`로 실행 모드를 선언하며, 호스트가 단일 경계 아래에서 스케줄링하고 검증합니다.

| 런타임 모드 | 적용 대상 | 핵심 격리 및 로딩 메커니즘 |
| --- | --- | --- |
| `jvm-inprocess-v1` | 공식 내장 패키지 및 경량 JVM/Kotlin 서드파티 플러그인 | **씬(Thin) JAR + Shadow Copy 핫플러그 + `libs/*.jar` 격리**: 각 `(id, version, digest)`를 임시 디렉터리로 섀도 복사(Windows 파일 잠금을 방지해 재시작 없이 핫 언로드·교체 가능)한 뒤 자식 우선 `URLClassLoader`로 전용 의존성을 격리 로드하며, 동결 호스트 ABI 패키지만 부모 우선 위임; 프로세스 내 제로 IPC 메모리 참조 전달 |
| `wasm-inprocess-v1` | 크로스 언어 샌드박스 플러그인(Rust / C / C++ / Zig 등을 `.wasm`으로 컴파일) | **순수 JVM WebAssembly 샌드박스(Chicory)**: 네이티브 라이브러리 의존 없음, 호스트 파일시스템·네트워크 임포트 없음; `.wasm`을 힙 메모리에 일괄 로드해 디스크 잠금 없음; 필수 내보내기 `memory`, `psd2live_alloc(i32) -> i32`, `psd2live_execute(i32, i32) -> i64`(상위 32비트 포인터, 하위 32비트 길이), 선택 내보내기 `psd2live_dealloc(i32, i32)` |
| `external-service-v1` | 대형 AI, Python, ONNX 또는 GPU 추론 플러그인 | **격리된 자식 프로세스 / 서비스**: 네이티브 충돌, Python 예외 또는 GPU OOM을 해당 인스턴스 내부로만 격리해 호스트 JVM 충돌 방지; 실행 전 공용 풀을 SHA-256 검증으로 해석하고 `PSD2LIVE_EXTERNAL_ARTIFACTS`, `PSD2LIVE_MODELS_DIR`, `PSD2LIVE_RUNTIMES_DIR` 환경 변수 주입 |

기존 워커 프로세스(`jvm-worker` 및 `runtimeMode` 미지정 외부 프로세스 플러그인)도 상주 워커 풀을 통해 계속 호환 실행됩니다.

### 모듈 경계

- **MIT 계약 계층**: `:algorithm-api`는 `:format-model`과 `kotlinx-serialization-json`에만 의존하며 메인 앱, Compose, 프로젝트 또는 히스토리에 의존하지 않습니다. `:algorithm-worker`는 독립 상주 JVM 워커 진입점을 제공합니다.
- **내장 알고리즘 모듈**: `binding`(공용 런타임), `physics`, `motion`, `swing`, `simulation`, `geometry`, `shadow`를 포함합니다. 각 모듈은 `:format-model`을 통해 IR을 공유하며 `:targets:cubism`이나 독점 Cubism SDK에 의존하지 않습니다.

---

## 2. 동결 `SourceArtwork` ABI v1

호스트는 읽기 전용 순수 데이터 뷰 `source_artwork/1`(컨텍스트 키 `source_artwork_v1`, `abiVersion = 1`)을 통해 원본 레이어 메타데이터를 공개합니다.

- **내부 타입 엄격 격리**: 호스트 내부 파싱·분류 클래스는 플러그인 경계를 넘지 않습니다.
- **순수 데이터 스냅샷**: `SourceArtworkViewV1`은 캔버스 크기와 `SourceLayerSnapshotV1` 목록(`layerId`, `name`, 픽셀 좌표계의 `SourceLayerBoundsV1`, `semanticTags`, `parentId`, `opacity`, `visible`, `anchorX`, `anchorY`)을 담습니다.
- **추가 전용 진화**: `abiVersion == 1` 범위에서는 기존 필드명·타입·의미를 동결하며 향후 기본값이 있는 선택 필드만 추가할 수 있습니다.

---

## 3. 플러그인 매니페스트(`plugin.json`)

패키지 루트에 `plugin.json`이 반드시 존재해야 합니다.

- **식별자 및 모드**: `protocol`(`1` 또는 `2`), `id`, `version`(SemVer), `name`, 선택 `runtimeMode`(`jvm-inprocess-v1` / `wasm-inprocess-v1` / `external-service-v1`), `entrypointClass`(`jvm-inprocess-v1` 필수, `InProcessModifierModule` 구현 클래스), `libs`(`jvm-inprocess-v1` 선택 추가 JAR), `wasmModule`(다수 `.wasm` 포함 시 지정).
- **내장 정책 및 외부 아티팩트**: 선택 `embedPolicy`(`auto`(기본, 10 MB 이하 자동 내장), `embed`, 대형 플러그인용 `external-only`) 및 `externalArtifacts`(`artifactId`, `sha256`, `sourceRef`, `sizeBytes`, `kind`).
- **실행 명령(`commands`)**: 외부 프로세스 모드에서 플랫폼 키(`windows-x86_64`, `linux-x86_64`, `macos-aarch64` 등) 또는 공용 `jvm` / `python` 인자 배열을 선언하며 `$JAVA` 및 `$PYTHON` 호스트 인터프리터 토큰을 지원하고 셸을 거치지 않고 직접 실행합니다.
- **파일 무결성(`files`)**: 모든 페이로드의 상대 경로와 SHA-256. 경로 이탈, 심볼릭 링크, 미등록 파일은 거부합니다.
- **알고리즘 선언(`algorithms`)**:
  - `type`은 `<패키지ID>/`로 시작; 선택 `aliases` 및 정수 `version`.
  - `targets`, `requires`, `provides`, `exclusiveFamily`.
  - `reads`, `writes`, `composableKinds`(`mesh`, `deformer`, `parameter`, `part`, `hierarchy`, `relations`, `glue`, `physics`, `motion`, `textures`, `canvas`, `authoring`, `hit_areas`, `rest_pose`, `advanced`, `*`).
  - `configSchema`, `defaults`, 선택 `contextVersion`(`2`는 명시적 상위 기능 스냅샷 수신), `parameters`, `derivedOutputs`.
- **패키지 관계**: 선택 `dependencies`, `conflicts`(`minimum`/`maximum`/`exact` SemVer 범위).

---

## 4. 패키징 정책 및 전역 공용 리소스 풀

- **경량 내장(매니페스트 `auto` / `embed`, v3 아카이브 정책 `embed-if-lightweight`에 매핑)**: 10 MB 이하 비내장 플러그인은 v3 저장 시 `plugins/<sha256>.p2lplugin`으로 중복 제거 저장되며 필요 시 지연 읽기하고 GC에서 미참조 블롭을 정리합니다([프로젝트 형식 v3](PROJECT_FORMAT.md#경량-내장-플러그인과-외부-전용-대형-플러그인)).
- **외부 전용 대형 플러그인(`external-only`)**: AI 가중치, ONNX 모델, Python/CUDA 런타임은 `.psd2live`에 포함하지 않고 선언적 `externalArtifacts`만 기록합니다.
- **전역 공용 풀**:
  - `~/.psd2live/models/`: 공용 AI 모델, 가중치 및 체크포인트;
  - `~/.psd2live/runtimes/`: 공용 Python 환경, CUDA/ROCm 또는 ONNX 런타임(`kind`가 `runtime`/`python`/`venv`/`conda`/`cuda`/`rocm`/`ort-runtime`).
  - 모든 아티팩트는 크기와 SHA-256으로 엄격 검증하며 누락·불일치 시 실행을 차단하고 구체화 폴백을 유지합니다.
- **구체화(materialized) 폴백**: 외부 전용 플러그인이나 로컬 리소스가 없어도 저장된 구체화 출력으로 미리보기, 다른 부위 편집 및 내보내기를 정상 수행하며 해당 모디파이어를 재실행할 때만 로컬 설치를 요구합니다.

---

## 5. 신뢰 레지스트리 및 신뢰할 수 없는 플러그인 확인

호스트는 오프라인 우선 SHA-256 검증 플러그인 신뢰 레지스트리를 운영하며 5단계 신뢰 상태를 구분합니다.

| 상태 | 의미 | 실행 허용 | 프로젝트 공유 시 검증 유지 |
| --- | --- | --- | --- |
| `VERIFIED_OFFICIAL` | 공식 내장 및 공식 검증 목록 플러그인 | 예 | 예 |
| `VERIFIED_COMMUNITY` | 커뮤니티 검증 목록 플러그인 | 예 | 예 |
| `USER_TRUSTED` | 사용자가 로컬에서 SHA-256으로 신뢰한 플러그인(`~/.psd2live/trusted-plugins.json`) | 예 | 아니요(로컬 전용) |
| `DEV_LOCAL` | 로컬 개발 모드 소스 디렉터리 | 예 | 아니요(타 기기 미신뢰) |
| `UNTRUSTED` | 검증 목록과 로컬 신뢰 저장소 모두에 없음 | 아니요(구체화만 허용) | 아니요 |

- **오프라인 우선 + 서명 증분 업데이트**: 앱에 기본 포함된 `verified-plugins.json`을 기준으로 하며 Ed25519 서명 검증을 거친 증분 매니페스트 오버레이를 지원합니다.
- **미신뢰 내장 플러그인 확인 흐름**: 신뢰할 수 없는 내장 플러그인이 포함된 v3 프로젝트를 열 때 호스트는 **내장 코드를 실행하지 않고** 구체화 모드로 안전하게 연 뒤 ID, 버전, 전체 SHA-256을 표시합니다. 사용자는 **구체화 결과만 유지** 또는 SHA-256 기준 **신뢰 및 활성화**를 선택할 수 있습니다.

---

## 6. 워커 통신 프로토콜 및 명령 계약

상주 워커(`external-service-v1` 및 기존 외부 프로세스)는 명령과 패키지 다이제스트별로 풀링됩니다. 표준 출력은 프로토콜 전용이며 로그는 표준 오류로 기록합니다.

- **`protocol: 1`(NDJSON + 리소스 디렉터리)**: 요청/응답당 한 줄 UTF-8 JSON; 바이너리는 `PSD2LIVE_PLUGIN_RESOURCES`에 저장하고 `{"sha256": "...", "bytes": N}`로 참조.
- **`protocol: 2`(바이너리 프레이밍, 임시 파일 없음)**: 호스트가 `PSD2LIVE_PLUGIN_PROTOCOL=2`를 설정하며 프레임 구조는 `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*`, 인라인 참조는 `{"inline": "<key>", "bytes": N}`.
- **상호 배타 응답**: `commands`, `objects`(단일 64 MiB / 합계 512 MiB), `changes`(`model_changes_v1`/`v2`), `error` 중 하나를 반환합니다.
- **`wasm-inprocess-v1`(Chicory JSON 페이로드)**: 요청 JSON은 `protocol`, `runtimeMode`, `type`, `version`, `instance`, `config`, `targets`, `parameters`, `declared_parameters`, `meshes`, `context`를 포함하며 응답은 `{"commands": [...]}` 또는 `{"error": "..."}`(요청·응답 각 16 MiB 상한).
- **다국어 공용 명령**: `structure`, `set`/`copy`/`delete`/`parameter_keys`, `mesh_opacity`/`mesh_positions`/`canvas_geometry`/`canvas_topology`/`canvas_create_warp`/`canvas_create_rotation`/`warp`, `canvas_create_glue`/`canvas_glue_edit`/`path_put`/`path_delete`, `vertex_group_put`/`vertex_group_delete`, `physics`/`motion`. 비공유 신규 객체는 결정적 ID `modifier:<인스턴스ID>:<로컬명UTF-8 16진>`(또는 매니페스트 승인 `derivedOutputs`)을 사용합니다.

---

## 7. JVM 계약 진화 인터페이스(`:algorithm-api`)

| 인터페이스 / 계약 | 기능 협상 | 핵심 역할 |
| --- | --- | --- |
| `InProcessModifierModule` | `jvm-inprocess-v1` | 인프로세스 JVM 플러그인 진입점(Kotlin `object` 싱글턴 또는 인자 없는 생성자), `entrypointClass`로 선언 |
| `ModifierAlgorithmPlugin` | 기본 | 읽기 전용 `RigIR`, `RigModifierInstance`, 취소 `checkpoint`를 받아 입력을 변조하지 않고 후보 `RigIR` 반환 |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | 불변 `ModifierAlgorithmContext` 수신(`values` 1 MiB, `resources` 단일 64 MiB·최대 10000개·합계 512 MiB) |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | `ModifierModelChanges` 반환(추가/수정/삭제/재사용 및 기대 이전값, 최대 10000 작업·단일 64 MiB) |
| `ModifierSourceInputs` | `source_layers/1` | 원본 레이어 메타데이터, 비프리멀티플라이 RGBA8 픽셀, `to_model` 아핀 행렬 전달 |
| `SourceArtworkViewV1` | `source_artwork/1` | 동결된 읽기 전용 원본 아트워크 메타데이터 스냅샷(`source_artwork_v1`) |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | `ModifierEvaluationInput`으로 필요 객체만 읽고 정확한 `reads` 집합을 기록해 세밀한 캐시 재사용 |
| 명시적 상위 기능 | `contextVersion: 2` | `ModifierAlgorithmContext.upstream`으로 해석된 상위 제공자 식별자·설정·패키지 참조 전달 |
| 생성 이미지 출력 | `model_changes_v2` | `ModifierModelChanges.rasters`로 신규 메시·RGBA8·경로를 제출해 호스트가 아틀라스 배치(단일 64 MiB, 일괄 256 MiB) |

---

## 8. 격리, 캐싱 및 실패 의미론

- **검증 및 커밋**: 플러그인 결과 병합 후 호스트가 구조·수치·쓰기 범위·출력 ID·충돌·덮어쓰기를 일괄 검증하며 모든 변경은 격리 후보와 CAS 트랜잭션으로 커밋됩니다.
- **실패 격리**: 미고정 인스턴스가 실패하거나 외부 서비스가 충돌하면 해당 인스턴스만 결과를 보류하고 의존 하위 항목을 일시 정지하며 무관한 인스턴스는 평가를 계속합니다. 잘못된 요청, 취소 또는 고정 계약 위반은 전체 커밋을 거부합니다.
- **캐시 경계**: 카탈로그 스냅샷, 의존성 해석 및 읽기 집합 평가 캐시는 모두 콘텐츠 다이제스트와 실제 읽기 값으로 검증되며 제거·비활성화·신뢰 철회를 우회하지 않습니다.
