<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PROJECT_FORMAT.md) · [English](../../en/spec/PROJECT_FORMAT.md) · **한국어** · [日本語](../../ja/spec/PROJECT_FORMAT.md)

# 프로젝트 형식 v2

[문서 목록](../README.md) · [문서 레이어](DOCUMENT_LAYER.md) · [MCP 계약](../agent/MCP_AUTHORING.md)

`.psd2live`는 암호화되지 않은 ZIP 아카이브이며, JSON은 UTF-8, 래스터 리소스는 PNG를 사용합니다. 저장된 프로젝트에는 편집을 이어가는 데 필요한 모든 원본 소재와 분기 히스토리가 포함되며, 외부 원본 PSD 경로에 의존하지 않습니다. 내보내기 리포트 `.psd2live.json`은 프로젝트 아카이브가 아닙니다.

## ZIP 인코딩과 결정성

- **압축 전략**: PNG(`assets/`, `images/`)와 CMO3 원본 파일은 이미 압축되어 있으므로 `STORED`로 기록합니다. 1 MiB 이상의 기타 비-JSON 파일(예: 원본 PSD)은 샘플링 테스트 후 압축 크기가 원본의 절반 미만일 때만 DEFLATE를 적용하고, 그렇지 않으면 `STORED`로 기록합니다. JSON 등 나머지 항목은 일반 DEFLATE를 사용합니다.
- **결정적 레이아웃**: 항목은 이름순으로 정렬하고 수정 시각은 `1980-01-01`로 통일하며, `manifest.json`은 항상 마지막 항목으로 기록합니다. 기본 ZIP 한도를 초과하면 ZIP64로 기록합니다. 읽기 측에서는 임의의 압축 방식과 항목 순서를 허용하며, 매니페스트 해시는 항상 압축 해제된 바이트 기준으로 계산합니다.
- **원자적 저장**: 불변 상태를 캡처한 뒤 같은 디렉터리의 임시 파일에 기록하고, 매니페스트와 CRC/길이를 검증한 다음 대상 파일을 원자적으로 교체합니다. 실패 시 기존 파일은 유지됩니다.

## 저장 상태와 미저장 경계

| 변경 유형 | 미저장(`*`) 표시 여부 |
| --- | --- |
| 원본 이미지, 모델 편집, 생성/내보내기 설정, 출력 디렉터리, 히스토리 전환 | 예 |
| 파라미터 포즈 및 잠금, 스냅샷, 히스토리 주석, 타임라인 보조, 캔버스 레이어/디포머 표시 여부, 소재 및 작업 기록 | 예 |
| 작업 공간 추가/삭제/이름 변경/순서 변경, 캔버스 전환 | 예 |
| 선택 및 호버, 검색, 카메라, 포커스, 편집/미리보기 모드, 레이아웃, 패널 펼침 및 표시 옵션 | 아니오(수동 저장 시 복원 가능한 UI 상태로 함께 기록) |
| 재생 상태, 트래킹 스위치, 실시간 미리보기 프레임, 관찰 로그 | 아니오 |

## 아카이브 레이아웃 (v2)

각 히스토리 리비전은 콘텐츠 주소 지정(content-addressed) 방식으로 독립된 문서 노드로 분할되며, 변경되지 않은 부분은 리비전 간에 공유됩니다. 각 노드는 자체 스키마 버전을 가집니다.

| 경로 | 내용 |
| --- | --- |
| `manifest.json` | 형식 이름, 버전 `2`, 프로젝트 UUID, 전체 페이로드의 SHA-256 매니페스트 |
| `source/original.psd` 또는 `original.cmo3` | 최초 가져온 원본 파일(이미지로 생성한 프로젝트는 루트 히스토리 원본 이미지에서 PSD 생성) |
| `history/HEAD.json` | 현재 노드 및 노드 순서 |
| `history/nodes/` | 불변 부모 체인 노드 및 메타데이터 |
| `history/revisions/<key>.json` | 리비전 인덱스: `{schema, nodes:{유형:해시}, overrides?, clips?, payloads?, rig?, bakes?}` |
| `document/nodes/<유형>/<sha256>.json` | 문서 노드 `{schema, kind, value}`(유형은 아래 참조) |
| `document/nodes/payload/<sha256>.json` | 512자 이상의 대형 로그 항목 페이로드(리비전 스키마 2+의 `payloads`에 나열) |
| `document/overrides/<sha256>.json` | 생성 결과 덮어쓰기 `generated_override` 및 로그 위치 |
| `document/clips/<sha256>.json` | 모션 클립(`motions`), 생성 모션 설정(`motionPresets`), 모션 소스(`motionSources`), 표정(`expressions`), 포즈(`pose`) |
| `document/bakes/<sha256>.bin` | 시뮬레이션 베이크 결과(패킹 JSON `PackedJson`, 리비전 스키마 4의 `bakes`에 나열) |
| `assets/` | 중복 제거된 RGBA 래스터(PNG, 투명 픽셀 아래의 RGB 유지) |
| `auxiliary/` | 임시 소재(`assets/`), 관찰 매핑(`views/`, `view-images/`), 레퍼런스 정합(`workflow/`), 작업 기록(`tasks.json`) |
| `workspace.json` | 영속 UI 상태, 원본 소스 기술자(`originalSource`), 소재 카탈로그 목록(`assetCatalog`), 타임라인 보조(`timelineAids`) |
| `images/<hash>.png` | 로그 이미지 |
| `rig/objects/<sha256>.bin` | Rig 바이너리 객체(체크포인트가 참조하는 객체 및 각 리비전의 저작 상태 Rig 객체) |
| `rig/revisions/<revision>.json` | 선택 사항, 각 리비전의 저작 상태 Rig 인덱스 |
| `cache/head/` | 선택 사항, HEAD 리비전의 삭제 가능한 재구축 캐시(열기 속도 향상 전용, 리비전 식별에 미참여) |
| `thumbnail.png` | 선택 사항, 시작 페이지 미리보기 이미지(정지 포즈, 긴 변 ≤ 256 px, 열 때 읽지 않음) |

문서 노드 유형은 다음과 같습니다: `source`(원본 레이어와 그룹), `generation-source` / `mesh-source`(생성 및 메시 입력 스냅샷, 구버전 `placement-source`는 읽을 때 무시), `layers`(표시 여부, 소프트 삭제, 분류, 부모, 메시 및 텍스처 덮어쓰기), `settings`, `rig`(파라미터, 스켈레톤, 스윙, 시뮬레이션, 물리, 히트 영역, 모디파이어 스택), `journal`(덮어쓰기를 제외한 저작 편집 로그), `layout`(사용자 태그, 소재 연결, 생성 상태), `materials`(폴더와 항목을 포함한 소재 라이브러리), `document`(나머지 최상위 필드). `layout`과 `materials`는 Layout 상태가 있을 때만 기록됩니다.

## 노드 및 리비전 스키마

노드와 리비전 인덱스는 새 필드가 포함될 때만 스키마 버전을 올리며, 새 필드가 없는 노드는 기존 스키마를 바이트 단위로 그대로 유지합니다.

| 레벨 | 적용 노드 / 인덱스 | 도입 필드 |
| --- | --- | --- |
| 노드 1 | 아래 새 필드가 없는 모든 노드 | 기본 필드 |
| 노드 2 | `source` / 보조 원본 이미지, `layers`, `settings` | 레이어 부동소수점 `rect`, `textureOverrides`, `atlas`, `atlasArrangement` |
| 노드 3 | `source` / 보조 원본 이미지 | 레이어 2×3 아핀 변환 `transform: [a, b, c, d, e, f]`(단위 변환은 생략) |
| 노드 4 | `layout` / `materials` | 레퍼런스 이미지, 레퍼런스 레이어와 핀 포인트, 드로잉, 소재 캔버스 및 레퍼런스 마커 |
| 노드 5 | `clips` | `expressions`, `pose`, 모션 클립 `events` |
| 노드 5 | `rig` | `hitAreas`(히트 영역 목록) |
| 노드 5 | `settings` | `rig.eyeParts`(눈 구조 보정) |
| 노드 6 | `rig` | `modifierStack`(명시적 정렬 모디파이어 스택, 알고리즘 버전, 설정, 휴면 덮어쓰기, 입력 지문 `inputFingerprint` 등) |
| 노드 6 | `clips` | 적용된 모션에 유지되는 안정 파일명 `file` |
| 노드 7 | `clips` | 적용된 모션의 파라미터 범위 `captured_ranges`(`{min, max, repeat}`) |
| 노드 8 | `clips` | 모션 소스 기록 `motionSources` |
| 리비전 1 | 리비전 인덱스 | 외장 페이로드 없음 |
| 리비전 2 | 리비전 인덱스 | 외장 로그 페이로드 `payloads`(로그에서 `{"$payload": "<sha256>"}`로 참조) |
| 리비전 3 | 리비전 인덱스 | 체크포인트가 참조하는 Rig 객체 목록 `rig`(`rig/objects/`에 위치) |
| 리비전 4 | 리비전 인덱스 | 외장 시뮬레이션 베이크 `bakes`(`rig` 노드에서 `{"$bake": "<sha256>"}`로 참조) |

읽기 측은 지원 상한을 검증합니다: 일반 노드 1–4, `settings` 1–5, `rig` 1–6, `clips` 1–8, 리비전 인덱스 1–4. 알 수 없는 노드 유형이나 더 높은 스키마를 만나면 데이터를 조용히 버리지 않고 열기를 거부합니다.

## 체크포인트, 저작 상태 Rig 및 바이너리 인코딩

- **체크포인트(`rig_checkpoint`)**: 로그 항목 `{op, v:1, authored:{header, frame, deformers, meshes}, issues}`가 저작 상태 Rig 인덱스와 병합 문제를 로그에 영속화합니다. 참조하는 객체는 `rig/objects/`에 보관되며 문서 콘텐츠에 속합니다(메커니즘은 [문서 레이어](DOCUMENT_LAYER.md) 참조).
- **저작 상태 Rig(`rig/revisions/`)**: HEAD, 각 분기 끝단, 체크포인트가 없는 리비전의 저작 상태 Rig 인덱스를 저장합니다(HEAD에는 메시-텍스처 페이지/레이어/중립 경계 매핑, 얼굴 파라미터, 바인딩 키 `binding_key` 포함). `-Dpsd2live.materializedRigs=false`로 읽기/쓰기를 끌 수 있습니다. 가져온 CMO3 모델은 저작 상태 Rig를 기록하지 않습니다.
- **바이너리 객체 인코딩(`RigIrBinary` / `RigIrObjects`)**: 각 객체는 프레임, 단일 디포머 또는 단일 메시의 바이너리 IR이며(부동소수점은 원본 비트 그대로 저장), 바이트 SHA-256 이름으로 공유됩니다.
  - 읽기는 `RigIrObjects.MIN_VERSION`(4) 이후의 모든 버전을 호환합니다.
  - 버전 5부터 부동소수점 배열을 바이트 평면(byte-plane) 순으로 배치해 DEFLATE 압축률을 높였습니다. 버전 6은 히트 영역을 추가했고, 현재 최고 버전은 **7**(모션 이벤트, 비-파라미터 트랙, 트랙별 페이드 인/아웃 저장; 새 필드가 없는 객체는 호환성을 위해 버전 6으로 기록)입니다.
- **헤드 캐시(`cache/head/`)**: HEAD 리비전의 스켈레톤 베이크(`skeleton-bake.bin`, 상한 64 MB)와 매니페스트(revision, `Compiler.version`, `ProjectHeadCache.GENERATOR`, 언어, `SkeletonRig.BAKE_VERSION` 기준 검증)를 저장합니다. 열 때 검증이 일치하지 않으면 즉시 폐기하고 전체 구축으로 폴백합니다. `-Dpsd2live.headCache=false`로 끌 수 있습니다.

## 패킹 JSON과 핵심 하위 구조

- **패킹 JSON(`PackedJson`, `document/bakes/<sha256>.bin`)**: 시뮬레이션 베이크의 대형 부동소수점 배열을 무손실로 저장합니다. 매직 넘버 `P2LJ`, 버전 1, 빅엔디안 정수를 사용하며, 길이 ≥ 8인 정규 float32 배열을 JSON 내에서 `{"$f32": 순번}`으로 치환하고 원본 부동소수점 데이터를 바이트 평면 순으로 텍스트 뒤에 첨부합니다.
- **스켈레톤 하위 구조(`rigEdits.skeleton`)**: 현재 버전은 **11**(아카이브 버전 2와 독립)이며, 명시적 `connected`, `parameterOverride`, `mirror`, `ik`, `symmetryAxisX`, `savedPoses`, `ikTargets`, 삼각형 보간 기반 `manualWeights`를 저장합니다. 구버전 누락 필드는 기본값으로 보완합니다.
- **텍스처 및 아틀라스 필드**(자세한 내용은 [문서 레이어](DOCUMENT_LAYER.md) 참조):
  - 원본 레이어 `rect: [left, top, width, height]`(부동소수점 캔버스 사각형, 정수 경계와 같으면 생략)
  - `textureOverrides: {<레이어 ID>: {density?, lock?, pin?: {page, x, y}}}`(`layers` 노드에 위치)
  - `atlas: {pageSize, maxPages, padding}` 및 `atlasArrangement: {fitStep, tiles: {<레이어 ID>: {page, x, y, rotation?, footprint?}}}`(`settings` 노드에 위치)

## 저작 로그와 원본 이미지 스냅샷

정렬된 로그 `rigEdits.authoringJournal`은 재생 가능한 편집 명령을 기록합니다. 구버전 정적 필드는 원래 순서대로 호환 읽기되며 히스토리 노드를 덮어쓰지 않습니다.

- **일반 및 구조 명령**: 파라미터 생성/수정/삭제, 독립 Warp 생성(`warp`), 채널 및 지오메트리 키폼 편집(`canvas_geometry` v2는 희소 양자화 증분 사용)은 모두 커밋 순서대로 재생됩니다.
- **메시 생성 및 교체**: `canvas_mesh_create`는 원래 생성 입력에 없던 신규 메시를 기록하고, `canvas_mesh_rebuild`는 토폴로지 교체 및 보간 출처를 기록하며, `mesh_generation_baseline`은 메시 생성 기준선을 기록합니다.
- **분할 및 삭제**: 생성된 모델의 분할은 `art_primitive` 기록 직후 `rig_checkpoint`를 기록합니다. 레이어 영구 삭제는 체크포인트를 먼저 기록한 뒤 `layer_delete`를 기록합니다. 구버전 `canvas_source_partition` / `canvas_depth_split`과 소프트 삭제 `deletedLayerIds`(및 `layer_membership` 플래그)는 호환 읽기용으로만 유지됩니다.
- **보조 원본 이미지 스냅샷**: 선택 사항인 `generationSource`(고정된 생성 입력 형태)와 `meshSource`(명시적 메시 재구축/입술 윤곽 입력)는 현재 `source`와 중복 제거된 PNG blob을 공유합니다.

## v1 호환, 작업 디렉터리 및 복구

- **v1 마이그레이션**: v1 아카이브(리비전당 전체 스냅샷이 `workspace/<projectId>/history/snapshots/`에 위치)도 무손실로 열 수 있으며, 다음 저장 시 자동으로 v2로 업그레이드되고 같은 디렉터리에 `<이름>.v1.psd2live` 백업을 남깁니다.
- **작업 디렉터리 최적화**: v2를 열 때는 HEAD 리비전만 디코딩하고 나머지 리비전은 필요할 때 디코딩합니다. 작업 디렉터리 `archive/` 미러는 이미 분할된 v2 노드를 재사용하며, `history/journal/`과 `history/bakes/`는 리비전 간 청크 단위로 로그와 베이크를 공유합니다. PNG는 하드 링크로 재사용해 중복 인코딩을 피합니다.
- **원본 소스 및 복구**: PSD/CMO3를 가져올 때 원본 바이트를 작업 디렉터리 `sources/<sha256>.<형식>`에 복사하고 `workspace.json`에 `originalSource`를 기록합니다. 자동 복구는 `recovery.json`(스키마 `version: 1`)에 로드 신원, HEAD, 영속 포즈, 작업 기록을 저장하며, 정상 저장하거나 변경 사항을 버리고 종료하면 정리됩니다.

## 검증 경계와 진입점

- **검증 경계**: 열 때 아카이브 버전(1 또는 2), 매니페스트, 전체 파일 및 노드 해시, 스키마 상한, 페이로드/베이크/Rig 객체 참조, HEAD를 검증합니다. 중복 항목과 경로 이탈은 거부하며, 압축 해제 상한은 1,000,000개 항목과 실제 압축 해제 크기 64 GiB입니다.
- **진입점**: UI에서는 PSD 가져오기(`Ctrl+Shift+O`), 열기(`Ctrl+O`), 저장 / 다른 이름으로 저장(`Ctrl+S` / `Ctrl+Shift+S`)을 제공합니다. MCP에서는 `project_save`, `project_save_as`, `project_open`, `history_checkpoint`, `history_list`, `history_checkout`을 제공합니다.

구현: [ProjectArchive](../../../src/main/kotlin/io/github/psd2live/project/ProjectArchive.kt) · [ProjectFormatV2](../../../src/main/kotlin/io/github/psd2live/project/ProjectFormatV2.kt) · [ProjectRepository](../../../src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt) · [WorkspaceStore](../../../src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
