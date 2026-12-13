<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [English](../../en/spec/DEFORMER_AND_PARAMETER_SPEC.md) · **한국어** · [日本語](../../ja/spec/DEFORMER_AND_PARAMETER_SPEC.md)

# 디포머와 파라미터 참고

[문서 목록](../README.md) · [PSD 소재와 이름](PSD_LAYER_SPEC.md) · [Rig 프리셋 아키텍처](RIG_PRESETS.md)

이 페이지는 자동 생성되는 기본 디포머 계층, 좌표 규약, 파라미터 표, 편집 기능 비교를 설명합니다. 실제 객체는 소재, 모델 프리셋, 후속 편집에 따라 달라지므로 계층 트리, 파라미터 패널 또는 MCP `workspace_inspect` 결과를 기준으로 확인하세요.

## 기본 디포머 계층

- **몸통 루트(`DeformBodyXY`)**: 몸통, 의상, 팔, 치마, 꼬리, 목을 포함하며 머리카락과 다리는 포함하지 않습니다. `BodyAngleX`는 허리 위 전체를 중심선 기준으로 회전시키며 골반을 미세 이동합니다. `BodyAngleY`는 어깨와 등의 펴짐 및 골반의 침강/상승을 제어합니다.
- **몸통 기울기와 등신비(`DeformBodyLean`)**: `DeformBodyXY` 아래에 위치하며 `ParamBodyLean`(3D 입체 원근 앞기울기/뒤젖힘, 골반이 일부 각도를 분담하며 치마와 머리의 낮춤·들림을 연동)과 `ParamProportion`(양수일수록 머리를 키우고 몸통과 사지를 줄여 SD 비율에 가깝게 하며 발 위치는 고정)을 바인딩합니다.
- **팔 늘어짐(`DeformArmHang_L/R`)**: 스켈레톤을 쓰지 않을 때 `DeformBodyLean` 아래에 배치되어 팔이 어깨를 따라 이동·확대축소되고 몸을 돌릴 때 어깨를 축으로 반대 방향으로 살짝 흔들립니다. 스켈레톤을 켜면 상완 회전 디포머가 이 역할을 맡습니다.
- **몸통 기울기와 호흡(`DeformBodyZBreath`)**: `ParamBodyAngleZ`(허리선 위쪽이 허리를 축으로 기울어짐)와 `ParamBreath`(어깨선과 허리선 기준으로 어깨, 머리, 팔을 들어 올리고 가슴을 미세하게 확장하며 허리 아래는 고정)를 바인딩합니다. 머리 회전과 두개골 추종이 그 아래에 위치합니다.
- **다리 루트(`DeformLegs`)**: 서 있는 전신 캐릭터의 병렬 루트 디포머(몸통 X/Y와 등신비 바인딩)로 다리와 신발만 담습니다. 골반-무릎-발목 2본 IK로 무릎을 굽히며 발바닥 위치를 고정합니다. 다리 본을 켜면 다리 본 아래에 스탠스 Warp를 추가로 달아 굽힘 위치를 이어받습니다.
- **얼굴과 머리카락**: 얼굴 경위망, 얼굴 윤곽, 이목구비 디포머가 눈·눈썹·코·입·귀를 담당합니다. 앞머리와 뒷머리는 강한 얼굴 변형에서 분리되어 각각 두개골 추종과 물리 분기를 가집니다.

각 부위 파라미터의 최대 진폭은 모델 프리셋 「수치」 또는 MCP `settings.rigTuning`에서 조정할 수 있으며, 전역 「머리 진폭」과 「몸통 진폭」으로 전체 배율을 조절합니다.

## 좌표와 키폼 규약

- 캔버스 원점은 왼쪽 위이며 X는 오른쪽, Y는 아래쪽입니다. 객체 기하는 부모의 로컬 공간에서 평가합니다.
- Warp의 정규화 로컬 좌표(`0..1`)와 회전 디포머의 로컬 픽셀 좌표는 혼용할 수 없으며, 내보내기 시 `restMeshesToCanvasSpace` 등의 규칙으로 변환합니다.
- 직접 바인딩은 객체 자신의 키폼 축을 결정하고 부모 파라미터는 계층을 통해 상속됩니다. 키폼은 타임라인 프레임이 아니라 파라미터 좌표에서의 객체 형태입니다.

## 앞머리 투과 눈·눈썹(`SeeThroughLayers`)

기본값으로 눈썹과 눈 투과가 모두 켜집니다(설정 `seeThroughBrows`, `seeThroughEyes`, `seeThroughOpacity`, CLI는 `--no-see-through` / `--no-see-through-eyes` / `--see-through-opacity` 사용).

- **2단계 메커니즘**: 기초 Rig는 정적 가림 후보(`BuiltRig.seeThrough`, 구체화 Rig와 함께 저장되며 `see_through_rules` 포함)만 기록합니다. 완성 Rig는 로그, 생성기, 덮어쓰기, 가시성/그리기 순서를 적용한 뒤 설정에 따라 복제본(`BuiltRig.seeThroughCopies`)을 생성합니다. 설정 변경은 재생만으로 반영되며 재생성을 유발하지 않습니다.
- **눈썹 복제본**: 앞머리에 가려진 눈썹에 `<원본 ID>_SeeThrough`를 생성해 해당 앞머리 위에 배치하고, 그 앞머리들을 정방향 클리핑 마스크로 삼아 불투명도에 `seeThroughOpacity`(기본 50%)를 곱하며 원본의 모든 변형과 편집을 그대로 따릅니다.
- **눈 창 열기**: 클리핑 마스크는 흰자와 앞머리를 동시에 교차할 수 없으므로, 눈 레이어를 가리는 앞머리에 대해 완성 Rig에서 클리핑되지 않은 눈 레이어(흰자, 속눈썹, 흰자 클리핑이 없는 홍채)로 **반전 클리핑**(`BuiltRig.seeThroughWindows`)을 적용하고, 그 위에 같은 마스크로 정방향 클리핑한 앞머리 복제본(불투명도에 `1 − seeThroughOpacity` 곱함)을 겹칩니다. 감은 눈 선은 개폐에 따라 페이드 인·아웃하므로 눈썹과 같은 방식으로 복제합니다. 앞머리에 자체 마스크가 이미 있거나 대상 버전이 Cubism 4.0 미만이면 창을 열지 않고 각각 `bangs_clipped` / `target_unsupported`를 보고합니다.
- **경계와 제한**: 복제본과 창 열기는 완성 Rig에만 존재하고 저작 상태 Rig에는 없습니다(직접 지정 편집 시 `generated_copy` 반환, 캔버스 선택 불가; 인스펙터는 `authoredMasksOf`로 문서 고유 마스크를 표시·편집). 가져온 CMO3/MOC3에는 복제본을 생성하지 않습니다. Glue, 변형 경로, 정점 그룹은 복제하지 않습니다. 원본이 분할 교체되거나 앞머리가 사라지면 `SEE_THROUGH_DROPPED`(info)로 보고합니다.

## 기본 파라미터 표

아래 표는 `StandardParameters`와 내장 Rig 모듈이 생성하는 표준 파라미터를 정리한 것입니다(실제 구성은 소재와 활성화된 모듈에 따라 달라집니다).

| ID | 범위 | 기본값 | 출처 / 설명 |
| --- | --- | --- | --- |
| `ParamAngleX` | -30…30 | 0 | 머리 좌우 회전 |
| `ParamAngleY` | -20…20 | 0 | 머리 상하 끄덕임 |
| `ParamAngleZ` | -30…30 | 0 | 머리 갸우뚱 |
| `ParamBodyAngleX`, `ParamBodyAngleY`, `ParamBodyAngleZ`, `ParamBodyLean`, `ParamProportion` | -10…10 | 0 | 몸통 회전, 상하, 기울기, 앞뒤 기울기, 등신비 |
| `ParamEyeLOpen`, `ParamEyeROpen` | 0…1(`eye.wide` 사용 시 0…2) | 1 | 좌우 눈 개폐(`1..2` 구간은 완만히 크게 뜨기, 1은 원화와 정확히 일치) |
| `ParamEyeBallX`, `ParamEyeBallY`, `ParamEyeBallForm` | -1…1 | 0 | 공유 시선과 동공 크기 조절 |
| `ParamEyeBallLX`, `ParamEyeBallLY`, `ParamEyeBallRX`, `ParamEyeBallRY` | -1…1 | 0 | 좌우 눈 독립 시선(`eye.gaze-lid`) |
| `ParamEyeLSmile`, `ParamEyeRSmile` | 0…1 | 0 | 웃는 눈(`eye.smile`) |
| `ParamEyeLForm`, `ParamEyeRForm` | -1…1 | 0 | 눈 감정, −1 슬픔 … +1 분노(`eye.emotion`) |
| `ParamEyeLSquint`, `ParamEyeRSquint` | 0…1 | 0 | 찡그린 눈(`eye.emotion`) |
| `ParamEyeLBounce`, `ParamEyeRBounce` | -1…1 | 0 | 눈 깜빡임 여진(`eye.aftershock`, 물리 출력) |
| `ParamBrowLY`, `ParamBrowRY` | -1…1 | 0 | 좌우 눈썹 상하 |
| `ParamBrowLAngle`, `ParamBrowRAngle` | -1…1 | 0 | 눈썹 각도, −1 안쪽 내림 … +1 올림(`brow.shape`) |
| `ParamBrowLX`, `ParamBrowRX`, `ParamBrowLForm`, `ParamBrowRForm` | -1…1 | 0 | 눈썹 좌우 이동과 휨(`brow.shape`) |
| `ParamBrowLSpring`, `ParamBrowRSpring` | -1…1 | 0 | 눈썹 탄성 복원(`brow.spring`, 물리 출력) |
| `ParamMouthForm` | -1…1 | 0 | 입 모양(삐죽임 … 미소) |
| `ParamMouthOpenY`, `ParamBreath` | 0…1 | 0 | 입 벌리기, 호흡 |
| `ParamA`, `ParamI`, `ParamU`, `ParamE`, `ParamO` | 0…1 | 0 | 5모음 입 모양(`mouth.vowel`) |
| `ParamMouthX`, `ParamMouthCornerL`, `ParamMouthCornerR`, `ParamMouthPuckerWidenL`, `ParamMouthPuckerWidenR`, `ParamMouthPuckerWiden`, `ParamMouthPressLipOpen` | -1…1 | 0 | 페이셜 캡처 입 모양 확장(`mouth.capture`) |
| `ParamMouthFunnel`, `ParamMouthShrug`, `ParamCheekPuff`, `ParamJawOpen` | 0…1 | 0 | 오므린 입, 입 올림, 볼 부풀리기, 입 다문 턱 벌림(`mouth.capture`) |
| `ParamTongueOut` | 0…1 | 0 | 혀 내밀기(`mouth.tongue`) |
| `ParamMouthSpring` | -1…1 | 0 | 턱 탄성 복원(`mouth.spring`, 물리 출력) |
| `ParamCheek`, `ParamGloom` | 0…1 | 0 | 볼 붉힘, 음침함(`expression.cheek` / `expression.gloom`) |
| `ParamHairFront`, `ParamHairBack` | -1…1 | 0 | 구버전 앞·뒷머리 전체 흔들림 |
| `ParamHair<Kind><n>[L/C/R]<seg>`, `ParamHair<Kind><n>Y`, `ParamCloth<Kind><n>…` | -1…1 | 0 | 머리카락 다발/의상 진자 체인(`hair/chains`, `outfit.*`, 물리 출력) |
| `ParamPartEar<n>…`, `ParamPartAnimalTail<n>…`, `ParamPartWing<n>…` | -1…1 | 0 | 동물 귀, 꼬리, 날개 흔들림(`outfit.creature`, 물리 출력) |
| `ParamArmLSwing`, `ParamArmRSwing` | -1…1 | 0 | 팔 물리 흔들림(`body.arms`, 물리 출력) |
| `ParamBustY`, `ParamBustX` | -1…1 | 0 | 가슴 물리 상하·좌우 흔들림(`body.bust`, 물리 출력) |

## 도구 비교와 차이

아래 표는 일반적인 Cubism Editor 변형 및 키폼 기능과의 비교입니다(상태는 **구현됨**과 **후속**으로만 구분하며, 후속 항목은 [로드맵](../ROADMAP.md)을 참조하세요).

| 분류 | 일반 기능 | PSD2Live 기능과 진입점 | 상태 |
| --- | --- | --- | --- |
| 선택 | 클릭 선택, 박스 선택, 올가미, 브러시 선택, 전체/반전/연결 선택 | 선택(V), 올가미(L), 브러시 선택(W), `Ctrl+A` / `Ctrl+I` / `Shift+L`, Z 길게 눌러 임시 선택; 점/변/면 선택 지원 | 구현됨 |
| 변환 | 이동, 크기 조절, 회전, 앵커 포인트 | 변환 도구(T), Alt 중심 크기 조절, Shift 비율 유지/15°, X/Y 축 고정, 정밀 수치 변환 지원 | 구현됨 |
| 소프트 선택 | 감쇠 추종 편집 | 소프트 선택(O), 반경과 감쇠 곡선 조절 가능, 캔버스 빨간 원 미리보기 | 구현됨 |
| 변형 브러시 | 밀고 당기기, 스무스, 팽창/수축 | 밀고 당기기(B), 스무스(Shift+B), 팽창/수축(I), 브러시 팁 3종과 감쇠 8종 | 구현됨 |
| 임시 변형 | 일회성 자유 변형 격자 | 임시 변형 격자(Shift+T), 1×1–4×4 이중선형 격자, 놓으면 히스토리 1단계 기록 | 구현됨 |
| Warp 디포머 | 생성, 세분화 조정, 베지어 편집 | Warp 생성(C), 정점/베지어 2단계 편집과 `warp_set_topology` 세분화 이전 지원 | 구현됨 |
| 회전 디포머 | 생성, 원점 및 각도/크기 핸들 | 회전 생성(R), Shift 15° 및 Alt 크기 조절 지원 | 구현됨 |
| 변형 경로 | 경로 바인딩과 변형 | 변형 경로(P / D), 내보내기 시 메시 키폼으로 베이크 | 구현됨 |
| Glue | Glue와 가중치 | Glue(G), Glue 브러시, 가중치 브러시, 거리 기준 병합 포함 | 구현됨 |
| 키폼 복사/붙여넣기 | 형태와 채널 복사, 혼합 비율, 반전, 대상 매핑 | 우클릭 「키폼 → 복사/붙여넣기」(`Ctrl+Alt+C` / `Ctrl+Alt+V`) 및 「옵션으로 붙여넣기…」; MCP `keyform_apply op=copy/paste` | 구현됨 |
| 키폼 초기화/보간/샘플링 | 기본 키 초기화, 인접 키 보간, 현재 값 키 추가 | 초기화(`Ctrl+Alt+X`), 인접 키 보간(`Ctrl+Alt+I`), 모든 키 기본값 복원; MCP `op=reset/interpolate/seed` | 구현됨 |
| 미러 및 다중 키 편집 | 키폼 미러; 다중 키 채널 일괄 수정 | 키폼 미러(`Shift+M`); 「다중 키 편집…」으로 불투명도/그리기 순서/색상 수정(MCP `op=multi_key`); 기하 다중 키 동시 편집은 미지원 | 구현됨 |
| 스켈레톤 및 시뮬레이션 가중치 | 본 포즈와 바인딩, 시뮬레이션 가중치 페인팅 | 본 포즈(Shift+W), 본 편집(Alt+W); 가중치 브러시(Shift+V), 가중치 그라데이션(Alt+V) | 구현됨 |
| 파라미터 키 | 추가·삭제, 드래그, 균등 분배, 언바인딩 | 파라미터 패널 전체 조작 | 구현됨 |
| 대칭 편집 / 네 모서리 자동 합성 / 확장 보간 / 단일 점 잠금·숨기기 | 실시간 대칭, 네 모서리 합성, 비선형 파라미터 보간, 점 단위 잠금 | 현재는 편집 후 미러, 모서리별 제작, 선형 보간, 레이어/선택 영역 가시성으로 대체 | 후속 |

키폼 복사/붙여넣기, 초기화, 보간, 다중 키 편집, 미러는 커밋 시 모두 일반 `set`으로 전개되며(재생 시 다른 키에 의존하지 않음), GUI와 MCP가 `keyform_apply`를 공유합니다. 생성기가 소유한 키폼 위의 기하 편집은 `generated_override`로 기록됩니다.

소스 진입점: [RigBuilder / StandardParameters](../../../src/main/kotlin/io/github/psd2live/core/RigBuilder.kt) · [PSD2LivePipeline](../../../src/main/kotlin/io/github/psd2live/core/PSD2LivePipeline.kt) · [PuppetModel](../../../umamo/src/main/kotlin/org/umamo/runtime/model/PuppetModel.kt)
