<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [English](../../en/spec/ALGORITHM_PLUGIN_PROTOCOL.md) · **한국어** · [日本語](../../ja/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

# 알고리즘 플러그인 프로토콜과 계약

[문서 목록](../README.md) · [알고리즘 플러그인 가이드](../guide/ALGORITHM_PLUGINS.md) · [중립 리깅 IR과 내보내기 대상](EXPORT_TARGETS.md)

이 규격은 PSD2Live 알고리즘 플러그인의 모듈 경계, 매니페스트 형식, 워커 프로세스 통신 프로토콜, JVM 계약을 정의합니다.

---

## 1. 모듈 경계와 내장 패키지 아키텍처

- **MIT 계약 계층**: `:algorithm-api`(버전 `1.10.0`)는 `:format-model`과 `kotlinx-serialization-json`에만 의존하며, 제품 주 모듈, Umamo, Compose, 프로젝트, 히스토리에 의존할 수 없습니다. `:algorithm-worker`는 독립 상주 JVM 워커 프로세스 진입점 `AlgorithmWorker.run(...)`을 제공합니다.
- **내장 알고리즘 모듈**:
  - 독립 패키징 모듈: `:algorithms:physics`, `:algorithms:motion`, `:algorithms:swing`, `:algorithms:simulation`, `:algorithms:geometry`(모두 `:algorithms:<name>:pluginPackage`로 빌드) 및 `:algorithms:shadow`(`:algorithms:shadow:pluginPackages`).
  - 공유 런타임 바인딩 모듈: `:algorithms:binding`은 `:algorithms:binding:pluginPackages`를 통해 단일 공유 `shared/runtime.jar`(진입점 `ExpressionWorker`)과 각 바인딩 유형의 경량 `<slug>/plugin.json` 매니페스트를 생성합니다. 바인딩 모디파이어는 정규 파사드 `version = 1`을 사용합니다(`rig.scaffold`는 `v1`과 `v2` 유지).
  - 엔진에 의존하는 GPL 모듈(`:algorithms:binding`, `:algorithms:swing`, `:algorithms:simulation`)은 `:umamo-ir-bridge`의 `PuppetIr`로 IR을 변환하며, `:targets:cubism`이나 독점 Cubism SDK에 의존하지 않습니다.
- **실행 방식**: 현재 번들 패키지의 내용 해시와 완전히 일치하는 내장 인스턴스는 애플리케이션 프로세스 내에서 직접 평가합니다. 이전 버전 패키지와 서드파티 패키지는 상주 워커 프로세스에서 평가합니다.

---

## 2. 플러그인 매니페스트(`plugin.json`)

패키지 루트 디렉터리에는 반드시 `plugin.json`이 있어야 합니다.

- **식별자와 프로토콜**: `protocol`(`1` 또는 `2`), `id`, `version`(시맨틱 버전), `name`.
- **실행 명령(`commands`)**: 플랫폼 키(예: `windows-x86_64`, `linux-x86_64`, `macos-arm64`) 또는 공용 `jvm`(예: `["$JAVA", "-jar", "worker.jar"]`)별로 인수 배열을 선언하며, 셸을 거치지 않고 직접 실행합니다.
- **파일 무결성(`files`)**: 모든 페이로드의 상대 경로와 SHA-256을 나열합니다. 경로 이탈, 심볼릭 링크, 목록에 없는 파일은 금지합니다.
- **알고리즘 선언(`algorithms`)**:
  - `type`은 반드시 `<패키지ID>/`로 시작해야 합니다. 안정적인 유형 이름 호환을 위한 `aliases`와 정수 `version`을 추가할 수 있습니다.
  - `targets`, `requires`, `provides`(기능 별칭), `exclusiveFamily`.
  - `reads`, `writes`, `composableKinds`: 읽기·쓰기 컴포넌트 범위를 선언합니다(예: `mesh`, `deformer`, `parameter`, `part`, `hierarchy`, `relations`, `glue`, `physics`, `motion`, `textures`, `canvas`, `authoring`, `hit_areas`, `rest_pose`, `advanced` 또는 `*`).
  - `configSchema` 및 `defaults`.
  - 선택적 `contextVersion`(기본값 `1`; `2`로 설정하면 명시적 업스트림 기능 스냅샷을 수신).
  - 선택적 `parameters`: 공유 표준 파라미터의 `id/name/min/max/default`를 선언합니다(업스트림의 동일 이름 정의와 호환되어야 함).
  - 선택적 `derivedOutputs`: 결정론적 파생 객체 명명 규칙(`kind`, `localName`, `prefix`, `suffixes`, `numbered`)을 선언합니다. 호스트는 정규 접두사와 `_2.._10000` 번호 접미사만 허용합니다.
- **패키지 관계**: 선택적 `dependencies`와 `conflicts`(`minimum`, `maximum`, `exact` 시맨틱 버전 범위 지원).

---

## 3. 워커 프로세스 통신 프로토콜

호스트는 명령과 패키지 해시별로 상주 워커 프로세스를 풀링합니다. 동일 프로세스는 요청을 직렬 처리하며, 시간 초과나 예외가 발생하면 프로세스를 재생성합니다. 실행 중인 요청을 취소하면 프로세스를 종료하고 부분 결과를 커밋하지 않습니다. 표준 출력은 프로토콜 전송 전용이며, 로그는 반드시 표준 오류에 기록해야 합니다.

### `protocol: 1`(NDJSON + 리소스 디렉터리)

- 각 요청과 응답은 UTF-8 JSON 한 줄을 차지합니다.
- 바이너리 페이로드는 내용 주소 파일로 `PSD2LIVE_PLUGIN_RESOURCES` 디렉터리에 저장하며, 참조 형식은 `{"sha256": "...", "bytes": N}`입니다.

### `protocol: 2`(바이너리 프레이밍, 임시 파일 없음)

- 네이티브 바이너리와 고성능 플러그인에 적합합니다. 호스트는 프로세스 실행 시 `PSD2LIVE_PLUGIN_PROTOCOL=2`를 설정합니다.
- 프레임 형식은 `[u32le headerLen][UTF-8 JSON header][u32le blobCount]([u32le keyLen][UTF-8 key][u32le dataLen][bytes])*`입니다.
- 바이너리 참조는 인라인 키 `{"inline": "<key>", "bytes": N}`를 사용하여 디스크 쓰기와 중복 해싱을 피합니다.

### 요청 및 응답 구조

- **요청**: `protocol`, `id`, `method`, `type`, `version`, `instance`(및 JVM 전체 `invocation`), `config`, `targets`, `capabilities`, 읽기·쓰기 범위에 따라 잘라낸 모델 증분 인덱스(`reset`/`changed`/`removed`/`mesh_order`/`deformer_order`), 선택적 포터블 뷰(`meshes`/`parameters`, 리틀 엔디언 `f32le` 버퍼), 선택적 `context`를 포함합니다.
- **응답**: `protocol`과 `id`를 그대로 돌려주며, 아래 네 가지 중 하나(상호 배타적)를 반환합니다.
  1. `commands`: 선언적 편집 명령 배열.
  2. `objects`: 증분 객체 차이(`changed`/`removed`/`mesh_order`/`deformer_order`, 단일 리소스 상한 64 MiB, 총합 512 MiB).
  3. `changes`: 구조화된 모델 변경(`model_changes_v1` 또는 `model_changes_v2` 협상 필요).
  4. `error`: 구조화된 오류 정보.

---

## 4. 명령 프로토콜(다국어 공용)

외부 워커 프로세스는 격리된 후보 명령을 반환할 수 있으며(문서, 히스토리, UI를 직접 수정하지 않음), 호스트가 실제 쓰기 범위와 불변식을 검증합니다.

| 분류 | 명령 | 주요 쓰기 범위 |
| --- | --- | --- |
| 구조와 파라미터 | `structure` | `parameter` / `hierarchy` / `relations` / `mesh` / `deformer` / `part` |
| 키폼과 채널 | `set` / `copy` / `delete` / `parameter_keys` | `mesh` / `deformer` / `parameter` / `glue` |
| 메시와 디포머 | `mesh_opacity` / `mesh_positions` / `canvas_geometry` / `canvas_topology` / `canvas_create_warp` / `canvas_create_rotation` / `warp` | `mesh` / `deformer` / `hierarchy` / `authoring` |
| Glue와 경로 | `canvas_create_glue` / `canvas_glue_edit` / `path_put` / `path_delete` | `glue` / `authoring` |
| 정점 가중치 그룹 | `vertex_group_put` / `vertex_group_delete` | `authoring` |
| 물리와 모션 | `physics` / `motion` | `physics` / `motion` |

비공유 신규 객체는 모두 결정론적 ID `modifier:<인스턴스ID>:<로컬이름의UTF-8_16진수>`(또는 매니페스트에서 승인한 `derivedOutputs`)를 사용합니다.

---

## 5. JVM 계약 진화 인터페이스(`:algorithm-api`)

| 인터페이스 / 계약 | 기능 협상 | 핵심 역할 |
| --- | --- | --- |
| `ModifierAlgorithmPlugin` | 기본 | 읽기 전용 `RigIR`, `RigModifierInstance`, 취소 검사 `checkpoint`를 받아 후보 `RigIR`을 반환(입력 배열을 제자리 수정할 수 없음) |
| `ContextualModifierAlgorithmPlugin` | `author_context_v1` | 불변 `ModifierAlgorithmContext` 수신(`values` 메타데이터 상한 1 MiB, `resources` 단일 항목 상한 64 MiB, 최대 10000개 항목, 총합 512 MiB) |
| `ChangingModifierAlgorithmPlugin` | `model_changes_v1` | `ModifierModelChanges` 반환(추가/갱신/삭제/재사용 및 예상 이전 값을 명시 선언, 객체 연산 상한 10000, 단일 페이로드 상한 64 MiB) |
| `ModifierSourceInputs` | `source_layers/1` | 캡처된 소스 레이어 메타데이터, 비프리멀티플라이드 RGBA8 픽셀, `to_model` 아핀 행렬 전달(픽셀 좌표 Y 아래 방향) |
| `ReadingModifierAlgorithmPlugin` | `input_reads_v1` / `input_mesh_ids_v1` | `ModifierEvaluationInput`을 통해 필요한 객체를 온디맨드로 읽고 정확한 `reads` 집합을 기록하여 세밀한 결과 캐시 재사용 지원(상한 10000개 항목) |
| 명시적 업스트림 기능 | `contextVersion: 2` | `ModifierAlgorithmContext.upstream`을 통해 해석된 선행 제공자 식별자, 구성, 패키지 참조 전달 |
| 생성 이미지 출력 | `model_changes_v2` | `ModifierModelChanges.rasters`(`ModifierRasterOutput`)로 신규 메시, RGBA8 픽셀, 경로를 제출하면 호스트가 아틀라스 페이지를 일괄 할당(단일 리소스 64 MiB, 전체 배치 256 MiB, `mesh`/`part`/`hierarchy`/`textures`/`authoring` 쓰기 범위 선언 필요) |

---

## 6. 격리, 캐시 및 장애 의미론

- **검증과 커밋**: 호스트는 플러그인 결과를 병합한 뒤 구조, 수치, 쓰기 범위, 출력 ID, 충돌, 덮어쓰기 검사를 일괄 수행합니다. 모든 변경은 격리 후보와 CAS 트랜잭션으로 커밋해야 합니다.
- **실패 격리**: 고정되지 않은 인스턴스 평가가 실패하면 해당 인스턴스만 결과를 게시하지 않고 하위 의존 항목을 일시 중지하며, 무관한 인스턴스는 계속 평가합니다. 잘못된 요청, 취소, 고정된 내용을 손상시키는 수정은 전체 커밋을 거부합니다.
- **캐시 경계**: 플러그인 카탈로그 스냅샷, 의존성 해석, 읽기 집합 기반 평가 캐시는 모두 내용 해시와 실제 읽은 값으로 검증합니다. 플러그인 프로세스 종료, 비활성화, 제거 시 가용성 검사를 우회하지 않습니다.
- **지표 경계**: 알고리즘 생성, 워커 프로세스 통신, 동기 베이크 소요 시간은 독립 지표이므로 캔버스 GPU 리드백이나 창 표시 시간과 직접 합산해서는 안 됩니다.
