<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DOCUMENT_LAYER.md) · [English](../../en/spec/DOCUMENT_LAYER.md) · **한국어** · [日本語](../../ja/spec/DOCUMENT_LAYER.md)

# 문서 계층: 생성기, 덮어쓰기 및 재구축 불변식

[문서 목록](../README.md) · [프로젝트 형식](PROJECT_FORMAT.md) · [디포머와 파라미터](DEFORMER_AND_PARAMETER_SPEC.md) · [모디파이어와 수동 편집](MODIFIER_AUTHORING_AND_APPLY.md)

PSD2Live는 프로젝트를 "의도 + 사용자 덮어쓰기"로 모델링합니다. `PuppetModel`은 영속 상태가 아니며, `WorkspaceDocument`(소스 이미지, 레이어 덮어쓰기, `RigEditOverlay`, 설정, 메시 덮어쓰기)를 결정론적으로 재구축하고 재생해 얻는 파생 결과입니다.

## 본 스키닝

명시적 스택은 편집할 관절과 정지 공간 가중치를 `rigEdits.skeleton`에 저장합니다. `skeleton.skin`의 위치에서 스키닝을 계산합니다. 이전 스택은 읽을 때 노드를 추가하며, 스택이 없는 문서는 아래의 기존 재생 순서를 유지합니다. 바인딩 결과는 진단과 고급 런타임으로 내보낼 접힌 회전 본을 제공합니다.

## 핵심 인프라

| 모듈 / 클래스 | 위치 | 역할 |
| --- | --- | --- |
| `ContentHash` | `:format-compile`(MIT) | 각 부분의 정규 텍스트와 IR 값에 대한 길이 구분 SHA-256 해시 |
| `GeneratorGraph` | `:format-compile`(MIT) | 생성기 읽기·쓰기 의존성 선언, 위상 정렬, 비순환 검증, 단일 소유자 제약 |
| `GenerationCache` | `:format-compile`(MIT) | 입력 내용 해시 기준 LRU 캐시; 미스 시 락 외부에서 계산 |
| `ThreeWayMerge` | `:format-compile`(MIT) | 키 단위 3-way 병합: 미수정 항목은 생성기 추종, 생성기 미변경 항목은 사용자 값 유지, 양측 충돌 시 사용자 값 유지 및 보고 |
| `DocumentGenerators` | 루트 프로젝트 `core` | 프로젝트 생성기 의존 그래프 등록, 무효화 범위 계산, 객체 단위 출력 재사용(`GeneratorReuse`) |
| `GeneratedOverrides` | 루트 프로젝트 `core` | 생성기가 소유한 키폼 편집을 `generated_override`로 캡처하고 모든 생성기 실행 후 3-way 병합 |
| `RigCheckpoint` / `RigRegeneration` | 루트 프로젝트 `core` | 저작 상태 Rig 체크포인트, 재생성 3-way 병합, 병합 품질 보고 |
| `MaterializedRigStore` | 루트 프로젝트 `project` | 개정별 저작 상태 Rig 객체 저장 및 재사용 |

`:format-compile`의 프레임워크 컴포넌트는 MIT 라이선스를 유지하며 어떤 GPL 모듈에도 의존하지 않습니다.

## 생성기 의존 그래프와 재생 순서

`DocumentGenerators.graph`는 프로젝트 재구축을 순서가 정해진 노드로 분해합니다(객체 ID 규약: `document:<부분>`, `rig:<단계>`, `parameter:<ID>`, `keyform:<warp|mesh>:<대상>@<파라미터>`).

| 노드 | 주요 읽기 | 소유 출력 |
| --- | --- | --- |
| `rig.footprints` | 소스 이미지, 설정, 레이어별 메시 설정 | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`, 레이어 분류, 설정, 스켈레톤 정의 | `rig:scaffold` |
| `mesh:<레이어>` | `rig:scaffold`, 해당 레이어 픽셀, 분류, 메시 설정 | `rig:mesh:<레이어>` |
| `rig` | 각 레이어 메시, `rig:scaffold`, 소스 이미지, 설정, 분류 | `rig:base` |
| `skeleton` | `rig:base`, 스켈레톤 정의 | `rig:skeleton` |
| `journal` | `rig:skeleton`, 저작 편집 로그 | `rig:authored` |
| `skeleton.skin` | `rig:authored`, 스켈레톤 정의(로그가 배치한 본 바인딩 메시 전용) | 해당 메시의 본 및 포즈 파라미터 키폼 |
| `swing:<ID>` | `rig:authored`, 해당 스윙 구성 | 스윙 파라미터 및 대상 Warp 키폼 |
| `simulation:<ID>` | `rig:authored`, 해당 시뮬레이션 구성과 베이크 | 모드 파라미터 및 베이크 메시 키폼 |
| `interiorEffect:<ID>` | `rig:authored`, 내부 조형 구성 | 효과 파라미터 및 대상 메시 축 |
| `overrides` | 전체 생성 키폼, 덮어쓰기 기록, 생성기 집합 | `rig:final` |
| `seeThrough` | `rig:final`, 앞머리 투과 설정 | `rig:seeThrough`(눈·눈썹 투과 복제본과 앞머리 창 열기) |
| `physics` | `rig:final`, `rig:seeThrough`, 생성 파라미터, 물리 및 스켈레톤 설정 | `physics` |
| `motions` | `rig:final`, `rig:seeThrough`, `physics`, 모션 및 스켈레톤 설정 | `motions` |

핵심 불변식:

- **단일 소유자**: 동일 파라미터를 여러 생성기가 선언하면 먼저 선언한 쪽이 소유권을 유지하며, 충돌은 생성기가 보고합니다.
- **위상 재생**: `RigEditOverlay.applyTo`는 두 단계로 실행됩니다. 먼저 저작 상태 단계(`replayAuthored`)를 마친 뒤, 그래프 위상 순서대로 `skeleton.skin`, 스윙, 시뮬레이션, 내부 조형, 덮어쓰기 병합, 앞머리 투과 복제본, 지연 패널 편집(`finish`)을 실행합니다.
- **최소 무효화 집합**: `DocumentGenerators.stale(before, after)`는 변경된 부분을 읽은 노드와 그 하위 노드만 표시합니다. 런타임에서는 `GeneratorReuse`가 객체 단위 읽기 집합을 기준으로 미변경 생성기의 출력 패치를 재사용합니다.
- **앞머리 투과 복제본 경계**: `SeeThroughLayers`는 완성 Rig 단계에서만 복제본과 앞머리 창 열기를 생성합니다. 복제본은 저작 상태 Rig에 존재하지 않으며, 이를 참조하는 문서 편집은 `generated_copy`로 거부되고, 미리보기 드래그는 `SeeThroughLayers.refresh`로 외형을 동기화합니다.

## 체크포인트와 재생성 병합

로그 재생은 기초 생성 결과가 안정적이어야 합니다. 생성 입력이 바뀌거나 로그가 임계치에 도달하면 체크포인트(`rig_checkpoint`)를 사용해 바뀐 기초 Rig 위에서 구 로그를 재생하는 문제를 방지합니다.

- **재생성 병합**: 생성 설정, 레이어 분류, 스켈레톤, 부모/그리기 순서 덮어쓰기, 분할 등으로 기초 Rig가 변경되면(`G → G′`), 이전 기초 `G`, 새 기초 `G′`, 현재 저작 상태 `M`을 3-way 병합(`RigRegeneration.merge`)해 결과와 `G′` 스냅샷을 `rig_checkpoint`에 기록합니다. 병합 문제는 `RegenerationQuality`를 통해 `workspace_inspect`의 `quality.regeneration`에 표시됩니다. 커밋 전 `workspace_preview_regeneration`으로 사전 점검할 수 있습니다.
- **주기적 체크포인트**: 생성된 모델은 최초 편집 시, 그리고 마지막 체크포인트 이후 로그가 `RigEditOverlay.CHECKPOINT_INTERVAL`(32)개에 도달했을 때 이번 새 항목 직전에 현재 저작 상태 Rig의 체크포인트를 자동 기록합니다. 이후 빌드는 마지막 체크포인트에서 뒤따르는 항목만 재생하며 기초 Rig를 다시 생성하지 않습니다.
- **마무리 단계 불변**: 체크포인트 통과 여부와 무관하게 `generated_override`와 지연 패널 편집은 전체 로그를 스캔해 모든 생성기 이후에 적용합니다.
- **프리셋 설정 초안**: UI 슬라이더, 수치 입력란, 토글은 `WorkspaceSettingsIntent.patchSettings`와 `WorkspaceSettingsDraft`로 연속 샘플을 병합하고, 커밋 시 `WorkspaceDraftQueue`와 런타임 CAS를 통해 단일 히스토리 노드를 게시합니다. 변화가 없으면 히스토리를 추가하지 않습니다.

## 생성 결과 덮어쓰기

- **캡처 규칙**: 편집한 키폼 좌표에 생성기 소유 파라미터가 기본값에서 벗어난 축이 포함되면, 커밋 시 `GeneratedOverrides.capture`가 이를 `generated_override`로 변환합니다(캔버스 기하, 베지어, 회전 보정, 키폼 `set`, 채널 키폼 지원). 기본값에서의 편집은 정지 형태에 작용하므로 일반 로그로 기록합니다.
- **변환 불가 연산**: 자식 위치 유지 편집, 생성 격자 간 복사/붙여넣기, 생성기 축에서의 키 추가·삭제는 덮어쓰기로 표현할 수 없으므로 기록 시 `GeneratedOverrides.ownedWrites`가 거부합니다.
- **파라미터 편입**: 다른 객체에서 생성 파라미터를 사용할 때는 `GeneratedParameterAdoption`으로 먼저 로그에 현재 정의대로 파라미터를 생성하며, 이후 해당 파라미터는 문서 소유가 되고 생성기가 이를 이어서 사용합니다.
- **문제 보고**: 재생 시 적용되지 못한 덮어쓰기는 `GeneratedOverrideIssue`(`conflict` 또는 `orphaned`, 사유는 `missing_keyform` / `shape_mismatch` / `superseded`)로 기록되며, `GeneratedOverrideQuality`(버전 4, 도메인 `overrides`)가 구조화된 발견 항목(`GENERATED_OVERRIDE_CONFLICT`, `GENERATED_OVERRIDE_ORPHANED`, `SUPERSEDED_ENTRY_SKIPPED`, `SEE_THROUGH_DROPPED`)으로 변환해 인스펙터와 `workspace_inspect`의 `quality.overrides`에 표시합니다.

## 결정론, 캐시 및 단계 경계

- **결정론적 ID**: ID를 지정하지 않은 신규 객체는 `StableIds`가 요청 내용으로 결정론적 ID를 파생합니다(중복 이름은 `_2`, `_3` 순으로 접미사 부여). 눈·입술 변형 경로는 메시 ID와 역할에서 파생하며 무작위 UUID는 금지합니다.
- **Rig 단계 캐시**: `RigBuilder.build`는 풋프린트(`footprint`), 스캐폴드, 디포머(`deformers`), 얼굴 기울기(`lean`), 레이어별 메시(`mesh:<레이어>`), 채널(`channels`), 입술(`lips`), 바인딩 스켈레톤(`bound`) 단계로 나뉘며, `RigStageCache`가 각 단계의 최소 읽기 집합과 `RasterDigest` 기준으로 캐시합니다.
- **언바운드 Rig와 스켈레톤 캐시**: `RigBuilder`는 먼저 캔버스 단위 오프셋 기준의 언바운드 Rig를 만들고 스켈레톤을 그 위에 베이크한 뒤, `UvBinding` / `LayerTexture`로 현재 아틀라스 페이지 UV에 매핑합니다. 아틀라스 배치 변경은 스켈레톤 재베이크를 유발하지 않습니다.
- **스켈레톤 2단계 캐시**: `SkeletonRig`는 읽기 집합 기준으로 전체 베이크(`BAKE_VERSION = "skeleton-7"`)와 단일 메시 스키닝(`SKIN_VERSION = "skin-4"`)을 캐시하고, 관절 세분화(`SkeletonMeshRefine`)는 별도로 캐시합니다. ARAP는 역 Cuthill-McKee 정렬과 밴드 Cholesky 분해를 사용하며 병렬 샘플링 후 결정론적 순서로 기록해 스레드 수와 무관하게 같은 결과를 냅니다.
- **로그 배치 메시**: 본에 바인딩되었지만 로그에 의해 비-본 디포머 아래로 옮겨진 메시(`SkeletonCanvasSkin`)는 베이크 단계에서 관절 세분화와 용접만 유지하고 부모를 바꾸지 않으며, 로그 이후의 `skeleton.skin` 노드가 캔버스 공간에서 평가한 뒤 최종 부모 공간으로 역매핑합니다.
- **모션과 내보내기 캐시**: 생성 모션은 프리셋과 스켈레톤 정의 기준으로 `GenerationCache`에 연결합니다. `Moc3Target`은 미변경 물리/모션 사이드카 텍스트를 캐시합니다. 편집기 미리보기는 지연 스트립 PNG 인코딩(`AtlasPage.previewPng`)을, 내보내기는 정규 PNG 인코딩(`AtlasPage.png`)을 사용하며 두 디코딩 픽셀은 완전히 동일합니다.

## 레이어별 크기, 텍스처 아틀라스 및 페인팅

- **캔버스 사각형과 래스터 분리**(`core/LayerSpace.kt`): 레이어의 캔버스 위치는 부동소수점 `rect`가 결정하고 소스 픽셀 해상도는 래스터 `W×H`가 결정하며, 네이티브 밀도는 둘의 비율입니다. 분석, 분류, 윤곽은 `meshTrace = CANVAS`에서 캔버스 해상도 뷰(`CanvasDensityLayer`)를 읽고, `meshTrace = TEXTURE`(신규 프로젝트 기본값)에서는 메시 윤곽만 원본 텍스처 밀도를 읽습니다. 크기 상한(`LayerSizeBudget`): 단일 레이어 래스터와 캔버스 뷰 각 ≤ 16 MP, 네이티브 밀도 축당 ≤ 256 px/단위, 사각형 축당 ≥ 0.5 단위.
- **아틀라스 배치**(`AtlasLayout`, `project/AtlasArrangement.kt`): 자동 배치는 문서 내용에만 의존하는 결정론적 MaxRects 패킹(`RectPack`)을 사용합니다. 저장된 배치(`atlasArrangement`)가 있으면 충돌하지 않는 타일을 제자리에 우선 유지하며, 회전과 메시 점유 셀 기준 패킹(`atlas_pack`)을 지원합니다. 드래그나 밀도 조정으로 유지 타일이 밀려나면 `WorkspaceTextureEdits.requireKept`가 `tile_collides`로 커밋을 거부합니다.
- **레이어 전체 변환**(`layer_transform`): 레이어 프레임(경계와 `rect`)이 픽셀과 UV를 고정하며, 2×3 아핀 변환 `LayerTransform`은 레이어에 기록되어 오브젝트 모드 기하 기록으로 표현되므로 기초 Rig 재생성을 유발하지 않습니다.
- **페인팅과 이미지 교체**(`core/PaintSpace.kt`, `core/LayerImageReplace.kt`): 페인팅은 캔버스 해상도로 다운샘플링하지 않고 레이어 자체 래스터 밀도 공간에서 수행합니다. 메시를 유지하는 페인팅과 이미지 교체는 픽셀만 교체하고 필요 시 생성 입력을 동결하며, 기존 메시·키폼·바인딩은 변경하지 않습니다.

## 분할 구체화와 구버전 재생 경계

- **분할 구체화(`art_primitive`)**: 다각형, 연결 요소, 전후 계층 분할은 원본 레이어를 파츠 레이어로 교체하고, 재생성 3-way 병합으로 원본 메시에 대한 사용자 수정을 파츠로 이전한 뒤 `art_primitive` 바로 뒤에 `rig_checkpoint`를 기록합니다. 생성된 원본 메시는 버전 2 선언(`authored` 비움, 파츠가 이후 기초 생성과 병합에 참여)을 쓰고, 로그가 생성한 비생성 메시는 버전 1(파츠가 전체 데이터를 가진 사용자 객체)을 씁니다. 대체된 레이어나 메시 ID를 참조하면 현재 대체 ID 목록과 함께 오류를 반환합니다.
- **구버전 재생 격리(`core.legacy`)**: 체크포인트가 없는 구 로그(구형 정적 필드, 버전 1 또는 저작 데이터가 포함된 버전 2 `art_primitive`, 구 생성 마이그레이션 기록 `rig_generation_*` / `rig_mesh_activation`, 구 분할 기록 `canvas_source_partition` / `canvas_depth_split`)는 `core.legacy`(`ArtPrimitiveReplay`, `ReplayCheckpoints`, `RigGenerationMigration`, `RigGenerationJournal`, `RigGenerationFrames`, `RigGenerationScaffold`, `RigGenerationTextures`, `RigMeshActivation`, `StubTolerance`, `VanishedParent`)가 호환 재생합니다. 읽기나 히스토리 전환 시 구 기록을 개서하지 않으며, 해당 로그를 이어서 최초 편집할 때 원 로그 끝에 체크포인트가 자동 기록되어 이후에는 구버전 재생 경로에 진입하지 않습니다(`LegacyReplayBoundaryTest`로 경계 보장).

## 내부 조형 생성기

선택적 `interiorEffect:<id>` 노드는 저작 로그 이후, 생성 결과 덮어쓰기 이전에 실행됩니다.

- `NativeInteriorEffect`는 `rigEdits.interiorEffects`에 레시피, 네이티브 혼합 필드, 물리 그룹을 저장합니다.
- 기존 입력 파라미터는 읽기 전용이며, 생성 파라미터와 대상 메시 축은 단일 소유자 규칙을 따릅니다. 레시피 변경은 무효화 전파에 참여합니다.
- UI와 MCP는 `interior_put`과 `interior_delete`를 공유하며, 임시 시험 동작은 문서에 기록하지 않습니다. 비활성화되거나 무효화된 효과의 미사용 자체 파라미터는 내보내기 사본에서만 정리합니다.
