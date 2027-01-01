<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/RIG_PRESETS.md) · [English](../../en/spec/RIG_PRESETS.md) · **한국어** · [日本語](../../ja/spec/RIG_PRESETS.md)

# Rig 프리셋 아키텍처: 부위, 기본 알고리즘 및 모듈

[문서 목록](../README.md) · [디포머와 파라미터](DEFORMER_AND_PARAMETER_SPEC.md) · [문서 레이어](DOCUMENT_LAYER.md) · [PSD 소재와 명명](PSD_LAYER_SPEC.md)

이 문서는 자동 Rig 생성이 부위별로 **기본 알고리즘**과 조합 가능한 **모듈**로 나뉘는 구조와, 등록·레시피 저장·특징 피팅·재생 규칙을 규정합니다.

## 핵심 개념

| 용어 | 의미 | 코드 심볼 |
| --- | --- | --- |
| 부위(Area) | 하나의 카드가 관리하는 생성 범위(좌우 양측 동시 포함) | `RigArea` |
| 기본 알고리즘(Base) | 부위 내에서 상호 배타적인 주 알고리즘, ID는 `<부위>/<이름>`, 버전과 노브 포함 | `RigBase` |
| 모듈(Module) | 부위 내에서 중첩 가능한 독립 기능, ID는 `<부위>.<이름>` | `RigModule` |
| 노브(Knob) | 기본 알고리즘 또는 모듈의 조절 가능한 수치(단위, 범위, 기본값, 고급 여부) | `RecipeKnob` |
| 레시피(Recipe) | 프로젝트가 선택한 기본 알고리즘, 비활성 모듈, 변경된 노브 및 특징 핸들 변위(`settings.rig`에 저장) | `RigRecipe` |
| 파츠 역할(Part Role) | 레이어가 시맨틱 부위 내에서 가지는 세분 역할(하이라이트, 아래 속눈썹, 치마 등) | `PartRole` |
| 빠른 프리셋 | 시작 페이지와 프리셋 패널의 조합 단계(최소 / 기본 / 전체 등) | `StartQuickPreset` |
| Rig 수치 | 기존 기본 알고리즘의 파라미터 최대치 진폭 테이블 | `RigTuning` |

## 레지스트리와 레시피 규칙

`modules/app-core/src/main/kotlin/io/github/psd2live/core/recipe/RigModules.kt`가 유일한 권위 레지스트리입니다.

- **기본 알고리즘**: 각 부위의 첫 번째 항목은 항상 `<부위>/legacy`이며, 새 알고리즘은 그 뒤에 등록되고 마지막 항목이 신규 프로젝트의 기본값이 됩니다.
- **모듈 메타데이터**: 각 모듈은 중요도(`CORE` / `MAJOR` / `MINOR`), 의존성(`requires`), 소재 적용 조건(`applies`), 추가 파라미터, 비활성 시 예상 비용, 물리 그룹, 선택적 구버전 스위치 매핑을 선언합니다.
- **구버전 스위치를 이어 쓰는 모듈**: `eye.see-through`(`seeThroughEyes`), `eye.jelly`(`physicsEyeJelly`), `brow.see-through`(`seeThroughBrows`), `mouth.outline`(`mouthOutlineEnabled`). 이들은 독립 노브 없이 기존 설정 키를 직접 읽고 씁니다.
- **비용 산정**: 모듈이 켜져 있으면 `ModuleCost.measure`가 생성된 Rig에서 추가 파라미터, 키폼, 블렌드 셰이프, 물리 그룹 수를 실측합니다. 꺼져 있으면 추정치를 표시합니다(패널에 `≈` 표시).

### 레시피 저장과 호환성

- **신규 프로젝트**: `settings.rig`를 기록합니다(빈 객체 `{}`는 모든 부위에 기본 알고리즘을 쓰고 적용 가능한 모든 모듈을 켠다는 뜻). 기본값과 다른 항목(비활성 모듈과 변경된 수치)만 영속화합니다.
- **기존 프로젝트**: `settings.rig` 키가 없으면 `RigRecipe.Legacy`(모두 `legacy` 기본 알고리즘, 구버전 스위치 모듈만 유지)로 읽어 생성 결과와 리비전 식별이 변하지 않도록 보장합니다. `rig: {}`를 쓰면 실행 취소 가능한 업그레이드, `rig: null`을 쓰면 구버전 레시피로 복귀합니다.
- **수정 패치(`changes.rig`)**: UI와 MCP `settings_update`가 동일한 경로를 공유합니다.
  - `bases: {<부위>: {base, values}}`(`null`은 기본값 복원)
  - `modules: {<모듈>: {on, values}}`(`null`은 활성화 및 기본 수치 복원)
  - `moves`(특징 핸들 픽셀 변위) 및 `eyeParts`(눈 구조 보정)
  - 알 수 없는 ID, 범위 초과 수치, 잘못된 키는 커밋 시 거부됩니다. 기존/신규 프로젝트를 읽을 때는 알 수 없는 필드를 건너뛰고 수치를 유효 범위로 클램프합니다.
- **재구축과 재생**: 레시피는 생성 설정에 속하며 `RigBuilder.stageConfig`와 `RigGenerationChange`에 포함됩니다. 레시피를 변경하면 기본 Rig를 재생성한 뒤 현재 저작 상태와 삼자 병합하고 `rig_checkpoint`를 기록합니다.

## 부위 및 모듈 목록

현재 총 9개 부위(`face`, `eye`, `brow`, `mouth`, `hair`, `body`, `outfit`, `expression`, `motion`)가 등록되어 있습니다.

| 부위 | 기본 알고리즘 | 등록된 모듈 |
| --- | --- | --- |
| `face` | `face/legacy` | `face.depth-turn`(입체 고개 돌리기), `face.skin-clip`(얼굴 그림자 및 디테일 클리핑), `face.neck`(목 기울기 분담 및 그림자 클리핑) |
| `eye` | `eye/legacy`, `eye/fitted` | `eye.see-through`, `eye.smile`, `eye.wide`, `eye.emotion`, `eye.gaze-lid`, `eye.lid-fade`, `eye.highlight`, `eye.jelly`, `eye.aftershock`, `eye.squash` |
| `brow` | `brow/legacy`, `brow/fitted` | `brow.see-through`, `brow.shape`, `brow.lid-coupling`, `brow.blink`, `brow.spring` |
| `mouth` | `mouth/legacy`, `mouth/fitted` | `mouth.outline`, `mouth.vowel`, `mouth.capture`, `mouth.tongue`, `mouth.jaw`, `mouth.cheek-lid`, `mouth.interior-depth`, `mouth.spring` |
| `hair` | `hair/legacy`, `hair/chains` | (`hair/chains`가 앞·뒷머리 일괄 흔들림 대신 머리카락 가닥별 다단 진자 체인을 제공; 천 시뮬레이션이 켜진 머리카락에는 영향 없음) |
| `body` | `body/legacy` | `body.bust`(가슴 상하 흔들림), `body.arms`(늘어진 팔 스윙, 스켈레톤 활성화 시 스켈레톤이 인계) |
| `outfit` | `outfit/legacy` | `outfit.skirt`(치마 자락 3분할 진자 체인), `outfit.ribbons`(리본 및 펜던트 스윙), `outfit.creature`(동물 귀, 꼬리, 날개 스윙) |
| `expression` | `expression/legacy` | `expression.cheek`(볼터치), `expression.gloom`(우울), `expression.toggles`(차분 부드러운 전환 및 물리 임펄스) |
| `motion` | `motion/legacy`, `motion/natural` | (`motion/natural`이 자연스러운 깜빡임 리듬, 대기 시선 이동, 말하기 모션을 제공) |

- **유효 수치 필터링**: 특정 모듈이나 새 기본 알고리즘이 해당 변형을 인계하면 패널은 `RigTuning.replacedBy` / `RigModules.tuningInEffect`를 통해 대체된 기존 `RigTuning` 항목을 숨깁니다(프로젝트 파일과 MCP는 여전히 전체 필드를 허용).
- **패널 및 MCP 조회**: 패널은 부위 카드별로 적용 가능한 모듈, 비용, 파라미터 예산 제한을 표시합니다. MCP는 읽기 전용 `module_catalog`로 전체 부위, 모듈, 적용 가능 여부 및 `eye_structure`를 조회할 수 있습니다.

## 파츠 역할 (`PartRole`)

파츠 역할은 시맨틱 태그의 세분 키워드로 레이어 태그(`LayerTags`)에 기록되며, 허용된 시맨틱 부위에만 적용됩니다. 구버전 레시피는 역할을 읽지 않습니다.

현재 총 **24**개의 역할 키워드가 등록되어 있습니다.

- **눈과 눈썹**: `highlight`, `pupil`, `lower`, `lid`, `shadow`, `eye-detail`, `brow-detail`
- **입**: `upperlip`, `lowerlip`, `closedline`, `upperline`, `lowerline`
- **얼굴과 머리카락**: `blush`, `side`, `ahoge`, `ponytail`, `braid`
- **의상과 장신구**: `animal`, `ribbon`, `pendant`, `rigid`, `rear-headwear`, `sleeve`, `skirt`

추론 및 덮어쓰기 규칙(`PartRoles`):

1. 레이어 이름과 부모 그룹의 다국어 키워드로 매칭합니다.
2. 같은 부위 내 레이어들의 상대 위치, 크기, 혼합 모드를 종합해 추론합니다(예: 홍채 안의 작은 밝은 레이어는 `highlight`, 갈라지지 않은 넓은 하의는 `skirt`).
3. 사용자 수동 태그가 우선합니다. 추론된 역할을 명시적으로 제거하면 `PartRole.PLAIN`으로 기록되어 분석이 다시 덮어쓰지 않습니다. MCP `layer_classify`의 `part` 필드는 역할 키워드, `none` 또는 `auto`를 받습니다.

## 특징 피팅과 내장 모델 (`core/fit`)

이목구비와 고개 돌리기 알고리즘은 하드코딩된 고정 좌표 공식 대신 원화 기하 특징 추출과 파라미터화 피팅을 기반으로 동작합니다.

### 눈과 눈썹

- **좌표계와 추출(`EyeFitting`)**: 양쪽 흰자 중심을 잇는 선을 머리 수평축으로 삼아 내·외측 눈꼬리와 상·하 눈꺼풀 테두리(각 17점)를 추출하고, 눈 너비로 정규화된 로컬 공간에서 모델링합니다. 검출 기준을 충족하지 못하면 자동으로 기존 알고리즘으로 폴백합니다.
- **유사 3D 눈꺼풀과 보간(`EyelidModel`, `ThinPlateSpline`, `BiharmonicField`)**: 눈꺼풀은 눈꼬리 축을 중심으로 회전하는 구면 단면선을 따라 움직입니다. 템플릿은 얇은 판 스플라인(TPS)으로 특징점을 정합하고, 쌍꺼풀 선과 그림자는 이중 조화 변위장(biharmonic field)으로 부드럽게 따라갑니다.
- **획 분해와 닫힘(`EyeRig`, `EyeArtworkFitting`)**: `eye/fitted`는 주 획 몸통, 독립 끝단 가닥, 측면 테두리, 접합 구역을 구분하여 일반 감기와 웃는 감기를 각각 생성하며, 중립 원화 키는 정확히 유지합니다.
- **확장 크게 뜨기(`eye.wide`)**: 개폐 파라미터를 `0..2`로 확장하며, `1..2` 구간은 4차 체비쇼프 곡선(바이너리 리소스는 `:algorithms:binding`의 `rig/eye-opening.bin`)을 Clenshaw 점화식으로 평가합니다. 값 `1`은 원화와 정확히 일치하고, 감은 눈 선은 `> 1`에서 숨김 상태를 유지하며 홍채는 원화 크기와 위치를 유지합니다.
- **독립 시선(`eye.gaze-lid`)**: `ParamEyeBallLX/LY/RX/RY`를 추가하고 공유 시선 파라미터도 유지하여, 좌우 눈이 각자의 홍채와 눈꺼풀 연동을 독립적으로 구동합니다.
- **눈썹(`BrowRig`)**: 머리 로컬 좌표계에서 17점 중심선을 따라 피팅하며, 회전은 중점을 중심으로 호를 따라 전개되고 좌우 이동·아치·깜빡임 하강은 블렌드 셰이프로 중첩됩니다.

### 눈 구조 보정

- `module_catalog.eye_structure`는 각 눈의 컴포넌트 ID, 경로, 상하 귀속, 기하 유형, 접합 구역 및 소스 요약(`sourceStamp`)을 반환합니다.
- `settings.rig.eyeParts[layerId][componentId]`로 `side`, `region`, `primitive`, `contacts`, `path`를 덮어쓸 수 있습니다(눈 로컬 좌표 사용, 일치하는 `sourceStamp` 필수). 원화가 바뀌어 요약이 불일치하면 덮어쓰기를 유지하되 비활성화하며, `null`을 넘기면 초기화됩니다. `eyeParts`가 포함된 `settings` 노드는 스키마 5로 기록됩니다([프로젝트 형식](PROJECT_FORMAT.md#노드-및-리비전-스키마) 참조).

### 입체 고개 돌리기 (`HeadTurn` / `face.depth-turn`)

- **파라미터화 곡면 모델**: 얼굴 윤곽(호 길이 등분 24점), 이목구비 상대 변위 및 선형 스케일, 귀 장신구, 앞·뒷머리 변위장 파라미터를 4차 체비쇼프 곡면으로 표현합니다(독립 변수는 좌우 회전과 상하 숙임 비율이며 정지 포즈에서는 항상 0). 얼굴 곡면은 좌우를 각각(signed, -1..1) 또는 좌우 공통 미러(unsigned, 0..1)로 보관할 수 있어 대칭·비대칭 얼굴을 모두 표현합니다. 사전 계산된 계수 테이블은 `:algorithms:binding`의 `rig/head-turn-style.bin`에 저장됩니다.
- **스타일과 아트 슬라이더**: `style` 노브는 여러 프리셋 고개 돌리기 스타일(표준, 강한 입체, 과장, 큰 폭, 끄덕임, 부드러움)을 제공합니다. 사용자는 입체감, 원근감, 시선 유지, 볼선 흔들림, 대각 롤, 상하 깊이감, 장신구 추종 및 머리카락 추종/끝단 선행/뒷머리 시차 슬라이더로 미세 조정할 수 있습니다.
- **국소 연동과 제약**:
  - 얼굴 피부는 얇은 판 스플라인으로 고유 윤곽을 유지하고 이목구비 디포머는 각자의 메타 변형으로 배치됩니다. 먼 쪽 눈은 얼굴 가장자리 여유가 부족할 때 안쪽 눈꼬리를 앵커로 가로 개구부를 축소해 윤곽 밖으로 벗어나지 않게 합니다.
  - 이마 상단 윤곽은 앞머리 덮임과 연동해 수렴하며, 코와 입은 입 너비/눈선 얼굴 너비 비율과 턱 여유에 따라 제약됩니다.
  - 앞·뒷머리는 연속적이고 매끄러운 변위장으로 이동해 이마 부위에 단차가 생기지 않도록 하며, 옆머리는 크게 옆으로 돌릴 때 얼굴 뒤로 물러납니다.

### 입 (`MouthFitting` / `MouthRig`)

- **3계층 평가**: 정규화된 입술 테두리 윤곽(상하 각 49점 샘플링), 변형 부분 공간, 사용자 파라미터를 기반으로 평가합니다. 원화의 벌린 입 중립 포즈는 그대로 유지되며 다물 때는 윗입술과 아랫입술 테두리가 빈틈없이 맞물립니다.
- **분리 입술과 외곽선**:
  - 입술 원화가 없는 단일 구강 레이어에만 외곽선을 생성합니다. 입술 선, 입술 피부, 다문 입 선 또는 겹치는 완전한 입 모양 차분이 이미 있으면 외곽선을 추가하지 않습니다.
  - 분리 입술(`upperlip` / `lowerlip` / `upperline` / `lowerline` 보유)은 접선과 법선을 따라 입술 선 두께를 유지하며 입꼬리에서 자연스럽게 이어집니다. 구강 레이어(불투명도가 0이어도 포함)는 치아, 혀, 구강 내부의 클리핑 마스크 역할을 합니다.
- **추가 입 모양과 혀 내밀기**: `mouth.vowel`은 `ParamA/I/U/E/O`를 제공하며(입을 크게 벌릴수록 자동 감쇠), `mouth.capture`는 비뚤어진 입, 한쪽 입꼬리, 오므리기, 깔때기 입, 볼 부풀리기, 다문 입 턱 벌리기 등 페이셜 트래킹 파라미터를 제공합니다. `mouth.tongue`은 결정적 ID를 가진 동반 메시 `<혀 메시 ID>_Out`을 생성합니다(구강 클리핑 미적용, 아랫입술 위·윗입술 아래 배치).
- **알려진 제한**: 두꺼운 채색 입술 피부에서 최대 입 비틀기와 최대 입 벌리기를 동시에 중첩하면 입 주변 피부 메시 일부가 접힐 수 있습니다.

### 특징 핸들과 머리카락 체인

- **특징 핸들(`FeatureHandles`)**: 캔버스에서 눈꼬리/눈꺼풀 중점, 눈썹 끝/눈썹 산, 입꼬리/입술 중점을 미세 조정할 수 있으며, 변위는 `settings.rig.moves`에 저장되어 재피팅에 반영됩니다.
- **머리카락 체인(`HairChains`)**: 머리카락 가닥의 분류와 너비에 따라 구간·가닥별로 블렌드 셰이프와 진자 물리 그룹을 생성합니다. 머리카락 부드러움 수치는 굽힘 분포와 진자 감쇠를 함께 제어하며, 머리카락 그림자와 하이라이트는 소속 체인을 자동으로 따라갑니다.

## Cubism 블렌드 셰이프 정규화와 결정성

`CubismBlendShapes`는 기본 Rig 조립 후 실행되어 모든 생성 결과가 Cubism 규격을 준수하도록 보장합니다.

- 블렌드 셰이프에만 사용되고 기본값이 0인 파라미터는 블렌드 셰이프 파라미터로 변환합니다.
- 키폼 축으로도 동시에 사용되는 파라미터(고개 돌리기, 눈/입 개폐, 시선, 눈썹 높이/각도, 입 모양)는 메시 키폼 수 ≤ 256이고 정점 수가 상한 이내일 때 메시 키폼으로 병합하고, 그렇지 않으면 전용 부모 Warp(`<메시 ID>_Turn` / `<메시 ID>_Shape<n>`, 최소자승 피팅)로 분리합니다.
- 색상 및 불투명도 변화는 메시 채널로 병합하며, 생성된 셰이프는 그리기 순서를 변경하지 않습니다.
- 모든 생성 파라미터는 Cubism 표준명 또는 커뮤니티 표준 페이셜 트래킹 명칭을 우선 사용하며, 새 객체 ID는 모두 모듈과 대상에서 결정적으로 파생됩니다.
