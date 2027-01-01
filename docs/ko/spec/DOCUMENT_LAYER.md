<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DOCUMENT_LAYER.md) · [English](../../en/spec/DOCUMENT_LAYER.md) · **한국어** · [日本語](../../ja/spec/DOCUMENT_LAYER.md)

# 문서 계층: 상태, 빌드 경로 및 생성 콘텐츠

[문서 목록](../README.md) · [프로젝트 형식](PROJECT_FORMAT.md) · [디포머와 파라미터](DEFORMER_AND_PARAMETER_SPEC.md) · [모디파이어와 수동 편집](MODIFIER_AUTHORING_AND_APPLY.md)

프로젝트의 본체는 `WorkspaceDocument`입니다. 원화, 저작 상태 Rig, 텍스처 아틀라스, 그리고 그 위에 생성되는 모든 것의 설정을 담습니다. `PuppetModel`은 영속 상태가 아니며 문서에서 빌드됩니다. 편집은 문서 자체를 변경하므로 재생할 편집 저널이 없습니다. 저널이 남아 있는 프로젝트는 열기 전에 [변환](PROJECT_FORMAT.md#구버전-v1--v2-호환성-및-변환)됩니다.

## 문서 상태

| 부분 | 내용 |
| --- | --- |
| `source`와 그 덮어쓰기 | `assets`를 참조하는 소스 레이어와 레이어별 분류, 가시성, 부모, 메시 설정 |
| `assets`(`AssetPool`) | 모든 이미지와 벡터 드로잉 |
| `scene`(`SceneState`) | 저작 상태 Rig: 파츠, 디포머, ArtMesh, 파라미터와 그 트리, 키폼, 글루, 변형 패스, 정점 그룹, 레퍼런스 이미지 |
| `atlas`(`AtlasState`) | 패킹 모드와 구성, 아일랜드별 덮어쓰기, 계산된 배치 |
| `rigEdits`(`RigEditOverlay`) | 씬 위에 생성되거나 씬과 나란히 보관되는 내용: 모디파이어 스택, 스켈레톤, 스윙, 시뮬레이션, 내부 조형, 생성 키폼의 덮어쓰기, 모션, 물리, 표정, 포즈 |
| `settings`, `layout` | 생성 및 내보내기 설정, 태그, 생성 상태, 레퍼런스 레이어 |

ArtMesh의 텍스처 좌표는 아틀라스 페이지가 아니라 소재의 픽셀 단위입니다. 따라서 아틀라스를 다시 패킹해도 씬은 바뀌지 않습니다.

## 빌드 경로

`WorkspacePreviewBuilder`는 다음 세 경로 중 하나로 모델을 빌드합니다.

| 문서 | 경로 |
| --- | --- |
| 씬에 내용이 있고 모디파이어 인스턴스가 없음 | `PSD2LivePipeline.buildPreviewFromScene`이 씬을 아틀라스에 매핑합니다. `RigBuilder`는 실행하지 않습니다. |
| 그 밖에 모디파이어 스택이 있음 | `RigModifierPipeline`이 씬(아직 메시가 없으면 원화)에서 기반을 빌드하고 그 위에서 모디파이어를 평가합니다 |
| 씬도 스택도 없음 | `RigBuilder`가 원화와 설정으로 Rig를 생성합니다 |

- **씬에 추가되는 내용**: 스택이 없고 아틀라스가 `EXTERNAL`이 아니면 첫 번째 경로는 씬에 아직 없는 내용을 추가합니다. 먼저 스켈레톤, 다음으로 스윙·시뮬레이션·내부 조형, 이어서 그 키폼에 대한 사용자 덮어쓰기, 마지막으로 앞머리 위에 겹치는 투과 복제본입니다.
- **모디파이어 스택**: 단계, 수동 편집, 적용은 [모디파이어와 수동 편집](MODIFIER_AUTHORING_AND_APPLY.md)을 참고하세요. `RigModifierPipeline`은 `rigEdits`의 스윙·시뮬레이션·내부 조형을 거부합니다. 스택에서는 스윙과 시뮬레이션이 모디파이어입니다.

## 편집이 기록되는 곳

- **씬**: 모디파이어 인스턴스가 없으면 편집은 `SceneMutations`와 `SceneCommandApplier`를 통해 `scene`을 직접 변경합니다.
- **모디파이어 단계**: 인스턴스가 있으면 편집은 편집이 이루어진 단계에 기록됩니다. 어느 모디파이어에도 속하지 않는 편집은 씬에 반영됩니다.
- **덮어쓰기**: 스윙·시뮬레이션·내부 조형이 생성하는 키폼의 편집은 덮어쓰기로 보관합니다. [생성 결과 덮어쓰기](#생성-결과-덮어쓰기)를 참고하세요.
- **앞머리 투과 복제본**: `SeeThroughLayers`는 앞머리 위에 겹치는 눈썹과 눈의 복제본을 빌드할 때마다 새로 만듭니다. 복제본을 참조하는 편집은 `generated_copy`로 거부됩니다.
- **내부 조형이 있는 메시**: 정지 형태나 토폴로지를 바꾸는 편집은 같은 단계에서 효과를 다시 베이크합니다.

## 본 스키닝

- **스택이 있는 경우**: `rigEdits.skeleton`이 관절과 정지 공간 가중치를 저장하고, `skeleton.skin` 인스턴스가 스택의 어느 위치에서 기하에 작용할지 정합니다. 이 모디파이어 이전에 만들어진 스택에는, 제거되었거나 적용된 경우가 아니면 프로젝트를 불러올 때 인스턴스를 추가합니다.
- **스택이 없는 경우**: 씬에 아직 본이 없으면 `SkeletonRig`가 스켈레톤을 모델에 베이크합니다.

## 생성기와 소유권

`DocumentGenerators.graph`는 문서의 생성기와 각 생성기가 읽고 소유하는 대상을 나열합니다. 스윙·시뮬레이션·내부 조형의 실행 순서를 정하고, 사용자가 편집하는 키폼을 어느 생성기가 소유하는지 알려 줍니다. 무엇을 다시 빌드할지는 정하지 않습니다. 객체 이름은 `document:<부분>`, `rig:<단계>`, `parameter:<id>`, `keyform:<warp|mesh>:<대상>@<파라미터>`입니다.

| 노드 | 읽기 | 소유 |
| --- | --- | --- |
| `rig.footprints` | 원화, 설정, 레이어별 메시 설정 | `rig:footprints` |
| `rig.scaffold` | `rig:footprints`, 레이어 분류, 설정, 스켈레톤 | `rig:scaffold` |
| `rig.meshes` 또는 레이어별 `mesh:<layer>` | `rig:scaffold`, 레이어 픽셀, 분류, 메시 설정 | 레이어 메시 |
| `rig` | 레이어 메시, `rig:scaffold`, 원화, 설정, 분류 | `rig:base` |
| `skeleton` | `rig:base`, 스켈레톤 | `rig:skeleton` |
| `journal` | `rig:skeleton` | `rig:authored`(사용자 편집이 포함된 Rig). 이름은 이전의 편집 저널에서 유래합니다. |
| `swing:<id>` | `rig:authored`, 스윙 설정 | 자체 파라미터와 대상 워프 디포머의 해당 키폼 |
| `simulation:<id>` | `rig:authored`, 시뮬레이션 설정과 베이크 | 자체 파라미터와 베이크된 메시의 해당 키폼 |
| `interiorEffect:<id>` | `rig:authored`, 효과 설정, 소스 파라미터 | 자체 파라미터와 대상 메시의 해당 키폼 |
| `modifier:<id>` | 바로 앞 단계, 모디파이어 설정 | 마지막 평가에서 모디파이어가 기록한 내용 |
| `overrides` | 생성된 키폼, 덮어쓰기 기록 | `rig:final` |
| `seeThrough` | `rig:final`, 설정 | `rig:seeThrough` |
| `physics` | `rig:final`, `rig:seeThrough`, 생성 파라미터, 물리, 스켈레톤 | `physics` |
| `motions` | `rig:final`, `rig:seeThrough`, `physics`, 모션, 스켈레톤 | `motions` |

- **단일 소유자**: 두 스윙이나 시뮬레이션이 같은 파라미터 또는 키폼을 선언하면 먼저 선언한 쪽이 계속 소유합니다. 이미 소유자가 있는 대상을 내부 조형이 선언하면 거부됩니다. 뒤쪽 모디파이어는 자신이 다시 쓴 대상을 넘겨받습니다.
- **재사용**: 스윙·시뮬레이션·내부 조형은 자체 설정과 자신이 읽는 Rig 부분에만 의존합니다. 둘 다 바뀌지 않았으면 `GeneratorReuse`가 마지막 출력을 다시 적용합니다.

## 다시 생성

- **스택이 없는 `rig_generate`**: 원화에서 Rig를 생성해 씬에 병합합니다. 기존 메시는 ID, 기하, 부모를 유지하고, 마지막 생성 이후 배치한 레이어에는 메시를 만듭니다. 이미지를 교체한 레이어는 메시를 다시 만듭니다. 생성된 파츠, 디포머, 파라미터는 같은 ID의 객체를, 생성된 키폼은 같은 대상의 키폼을 대체합니다. 나머지는 유지되며 레퍼런스 이미지, 히트 영역, 모션, 물리도 유지됩니다. 글루, 변형 패스, 정점 그룹, 파라미터 링크는 새 Rig의 것을 사용하므로 직접 만든 것은 사라집니다.
- **스택이 있는 `rig_generate`**: 메시가 없는 레이어에 메시를 만들고, 아직 어느 모디파이어도 담당하지 않는 메시에 프리셋 그룹이 모디파이어를 추가합니다.
- **레시피**: 스택이 없는 프로젝트에서 `changes.rig`를 바꾸면 원화에서 씬을 새로 만듭니다. 레퍼런스 이미지만 이어지고 씬의 수동 편집은 이어지지 않습니다.
- **분류**: 이미 생성된 레이어의 새 분류는 `pendingClassifications`에 보관되었다가 다음 `rig_generate` 때 반영됩니다.
- **호환성을 위해 유지**: `rig_update_generation`은 받아들이지만 아무것도 바꾸지 않으며, `workspace_inspect`의 `quality.regeneration`에는 발견 항목이 나오지 않습니다.

## 생성 결과 덮어쓰기

- **캡처**: 스윙·시뮬레이션·내부 조형의 파라미터가 기본값에서 벗어난 키폼을 편집하면 `generated_override`로 `rigEdits.generatorOverrides`에 기록합니다. 기록에는 편집 당시의 생성 형태와 사용자의 형태가 들어 있습니다. 기하, 베지어 핸들, 키폼 `set`, 불투명도, 그리기 순서, 색상에 적용됩니다. 모디파이어 출력에 대한 보정은 스택에 저장됩니다.
- **병합**: 생성기가 실행된 뒤 `GeneratedOverrides`가 제어점, 정점 또는 채널 성분별로 각 기록을 병합합니다. 사용자가 건드리지 않은 점은 생성기를 따르고, 생성기가 바꾸지 않은 점은 사용자 값을 유지합니다. 양쪽이 모두 바꾼 점은 사용자 값을 우선하고 충돌로 보고합니다.
- **거부되는 편집**: `GeneratedOverrides.ownedWrites`는 덮어쓰기로 표현할 수 없는 편집을 거부합니다. 자식 위치 유지, 생성된 키폼에서 또는 생성된 키폼으로의 복사, 생성기 자체 파라미터에서의 키 추가·삭제가 해당합니다.
- **생성 파라미터**: 생성기가 추가한 파라미터는 따로 삭제할 수 없습니다(`owned_by_generator`). 대신 생성기를 제거하세요.
- **보고**: `workspace_inspect`의 `quality.overrides`는 `GENERATED_OVERRIDE_CONFLICT`, `GENERATED_OVERRIDE_ORPHANED`(사유는 `missing_keyform` 또는 `shape_mismatch`), 그리고 앞머리 위 복제본을 만들 수 없을 때의 `SEE_THROUGH_DROPPED`를 나열합니다. 어느 것도 편집이나 내보내기를 막지 않습니다.

## 결정론과 캐시

- **결정론적 ID**: 요청이 ID를 지정하지 않고 Rig 객체를 만들면 `StableIds`가 요청 자체에서 ID를 파생합니다. 이미 사용 중인 ID에는 `_2`, `_3` 등을 붙입니다. 같은 문서에 대한 같은 요청은 같은 ID를 얻으므로 시험 실행과 실제 커밋이 일치합니다.
- **Rig 단계**: `RigBuilder`는 단계별(`footprint`, `deformers`, `lean`, `mesh`, `channels`, `lips`, `bound`)로 실행됩니다. `RigStageCache`는 각 단계가 실제로 읽는 내용만을 키로 출력을 보관하므로, 한 레이어의 메시 설정을 바꾸면 그 레이어의 메시만 다시 빌드합니다.
- **스켈레톤**: 스켈레톤은 `UvBinding`이 Rig를 아틀라스 페이지에 매핑하기 전에 베이크됩니다. 따라서 아틀라스를 다시 패킹해도 스켈레톤을 다시 베이크하지 않습니다. `SkeletonRig`는 전체 베이크와 메시별 스키닝을, `SkeletonMeshRefine`은 관절에 추가된 정점을 캐시합니다.
- **모디파이어 스택**: `WorkspaceBuildPlanner`는 다시 빌드할 때 어느 모디파이어 출력 캐시를 확인해도 되는지 정합니다. 각 캐시는 자체 전체 키도 계속 비교합니다.
- **아틀라스**: `AtlasBuildCache`는 계산되고 베이크된 페이지를 보관합니다. 키에 정지 위치, 디포머, 키폼, 파라미터가 포함되지 않으므로 이를 편집해도 아틀라스를 다시 패킹하지 않습니다.
- **모션과 내보내기**: `MotionPresets`는 생성 모션을 스켈레톤과 설정별로, `Moc3Target`은 바뀌지 않은 물리·모션·표정 파일을 캐시합니다. 편집기 미리보기는 빠르게 인코딩한 `AtlasPage.previewPng`를, 내보내기는 `AtlasPage.png`를 사용하며 두 이미지의 픽셀은 같습니다.

## 레이어별 크기, 텍스처 아틀라스 및 페인팅

- **캔버스 사각형과 래스터**(`LayerSpace`): 레이어의 캔버스 위치는 부동소수점 `rect`이며 래스터 크기와 무관합니다. 둘의 비율이 레이어의 밀도입니다. 분석과 분류는 캔버스 해상도의 레이어(`CanvasDensityLayer`)를 읽습니다. `meshTrace = CANVAS`에서는 메시 윤곽도 마찬가지이며, 신규 프로젝트의 기본값인 `TEXTURE`에서는 레이어 자체 픽셀에서 윤곽을 추적합니다. 제한(`LayerSizeBudget`): 래스터와 캔버스 뷰 각각 16 MP 이하, 축별 밀도 256 px/단위 이하, 사각형은 축별 0.5 단위 이상.
- **아틀라스 모드**(`AtlasMode`): `AUTO`는 실루엣이 바뀌면 다시 패킹합니다. `MANUAL`은 기존 배치를 유지하며, `atlas_set_tile`과 `atlas_pack`은 이 모드로 전환합니다. `EXTERNAL`은 `atlas_take_over`를 실행하기 전까지 가져온 모델의 페이지를 그대로 사용합니다. 모든 패킹은 `AtlasEngine`을 거칩니다. 유지되는 타일이 서로 겹치거나 페이지를 벗어나게 하는 편집은 `WorkspaceTextureEdits.requireKept`가 `tile_collides`로 거부합니다.
- **레이어 전체 변환**(`layer_transform`): 레이어의 메시를 옮기고 2×3 아핀 `LayerTransform`을 레이어에 저장합니다. 픽셀, 아틀라스 타일, 텍스처 좌표는 그대로이며 생성 과정은 이 변환을 읽지 않습니다.
- **페인팅**(`PaintSpace`): 레이어 자체 픽셀 위에서 레이어의 밀도로 그립니다.
- **이미지 교체**(`LayerImageReplace`): 레이어는 캔버스 사각형을 유지하고, `rebuild_mesh`를 지정하지 않으면 메시도 유지합니다. 이미 생성된 레이어는 표시해 두었다가 다음 `rig_generate` 때 메시를 다시 만들 수 있습니다.

## 레이어 분할

- **다각형, 연결 요소, 곡선**(`source_split_polygon`, `source_split_components`, `source_split_curves`): 나뉜 조각이 원래 레이어를 대체합니다. 각 조각은 자체 소재와 새 메시를 가지며 부모 디포머, 파츠, 그리기 순서를 이어받습니다. 원래 메시의 키폼, 변형 패스, 정점 그룹, 글루는 이어지지 않습니다. 히트 영역과 모디파이어 대상은 조각으로 옮겨집니다.
- **앞뒤 분할**(`source_split_depth`): 두 조각 모두 메시와 픽셀을 복제하며 정점마다 용접됩니다. 키폼, 변형 패스, 정점 그룹, 글루는 뒤쪽 조각으로 옮겨집니다.

## 내부 조형

내부 조형은 모디파이어 스택이 없는 프로젝트에서 사용합니다.

- `NativeInteriorEffect`는 메시 하나의 레시피, 베이크된 블렌드 셰이프, 물리 그룹을 `rigEdits.interiorEffects`에 저장합니다.
- 기존 소스 파라미터는 읽기만 하며, 효과는 자신이 만든 파라미터를 소유합니다.
- UI와 MCP는 `interior_put`과 `interior_delete`를 함께 사용합니다. 편집기에서 효과를 시험해도 문서에는 아무것도 기록하지 않습니다.
- 메시, 픽셀 또는 소스 파라미터가 바뀐 효과는 적용하지 않으며 내보낼 때 보고합니다. 꺼져 있거나 적용되지 않는 효과만 사용하는 파라미터는 내보내기 사본에서 제외하지만 프로젝트에서는 제외하지 않습니다.

구현: [WorkspaceDocument](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceDocument.kt) · [WorkspacePreviewBuilder](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/media/WorkspacePreviewBuilder.kt) · [WorkspaceDocumentEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/commands/WorkspaceDocumentEdits.kt) · [DocumentGenerators](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/DocumentGenerators.kt) · [GeneratedOverrides](../../../modules/app-core/src/main/kotlin/io/github/psd2live/core/rig/GeneratedOverrides.kt) · [WorkspaceGenerationEdits](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/edits/WorkspaceGenerationEdits.kt)
