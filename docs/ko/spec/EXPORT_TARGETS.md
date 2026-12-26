<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/EXPORT_TARGETS.md) · [English](../../en/spec/EXPORT_TARGETS.md) · **한국어** · [日本語](../../ja/spec/EXPORT_TARGETS.md)

# 중립 리깅 IR과 내보내기 대상

[문서 목록](../README.md) · [런타임](RUNTIME.md) · [`.p2lrt` 2.0 형식](P2LRT_V2.md) · [개발과 CLI](../guide/DEVELOPMENT.md)

모든 내보내기는 동일한 중립 리깅 IR(`RigIR`)에서 출발합니다. 편집기가 현재 커밋된 Rig를 IR로 컴파일하면, 각 내보내기 대상은 IR을 자체 형식으로 다운그레이드하고 무손실 보존이 불가능한 특성을 명시한 구조화 손실 보고서를 출력합니다.

## 모듈과 라이선스 경계

| 모듈 | 내용 | 라이선스 |
| --- | --- | --- |
| `:format-model` | 중립 리깅 IR(`RigIR`): 파라미터, 파츠, Warp/회전 디포머, 메시, 키폼, 채널, 블렌드 셰이프, Glue, 그리기 트리, 텍스처 페이지, 물리 그룹, 모션 클립, 클릭 영역, 표정/자세, 편집기 메타데이터 | MIT |
| `:format-compile` | 내보내기 프레임워크(`ExportTarget`, `CapabilityProfile`, `LossEntry`, `ExportReport`, `Compiler`), 파라미터 베이크 및 교차항 오차 측정(`ParameterBake`), 키프레임 간소화(`KeyReduction`), 소프트웨어 래스터라이저(`SoftwareRasterizer`), 호스트 인터페이스(`FrameRenderer`, `GeometryEvaluator`) | MIT |
| `:format-eval` | Rust 런타임의 JVM 바인딩(JNA), 호스트 기하 평가기 역할 | MIT |
| `:targets:runtime` | `p2lrt`: PSD2Live 런타임 모델([런타임](RUNTIME.md) 참조) | MIT |
| `:targets:web` | `web`: 독립 웹 플레이어(WASM + WebGL + 페이지와 모델) | MIT |
| `:targets:raster` | `png-sequence`, `sprite-sheet`, `gif` 및 ffmpeg 인코딩 기반 `mp4`, `webm`, `mov`, `apng`, `webp` | MIT |
| `:targets:spine` | `spine`: Spine 4.2 스켈레톤(JSON / `.skel`) + 아틀라스 | MIT |
| `:targets:dragonbones` | `dragonbones`: DragonBones 5.5 스켈레톤 JSON + 아틀라스 | MIT |
| `:targets:gltf` | `gltf`: glTF 2.0 바이너리(`.glb`) | MIT |
| `:targets:unity` | `unity`: Unity 6.0+ 프리팹 패키지(`.p2lunity` + 텍스처 + 임포트 스크립트) | MIT |
| `:targets:cubism` | Cubism 대상 다운그레이드, `moc3`, `cmo3`(`.can3` 포함), `vtube-studio` 컴파일 및 사이드카 파일 출력 | GPL-3 |
| `:targets:psd` | `psd-pose`: 지정 포즈의 레이어 분리 PSD | GPL-3 |
| 루트 프로젝트 | `RigIrCompiler`, `IrFrameRenderer`, `ExportService`, CLI 및 UI | GPL-3 |

MIT 모듈은 어떤 GPL 모듈에도 의존할 수 없으며, Gradle 의존성 경계로 컴파일 시점에 보장합니다.

## IR 규약

- **로컬 좌표계**: 메시 정지 위치와 디포머 키폼은 부모 디포머 공간에 놓입니다. 루트는 캔버스 픽셀(y 아래 방향), Warp 자식은 `0..1` 격자 공간, 회전 자식은 로컬 픽셀 좌표입니다.
- **안정성**: 모든 객체와 파라미터 ID는 결정론적이고 안정적입니다. 모션 클립은 제어점 시간이 제한된 베지어/선형/계단 커브로 컴파일됩니다(Cubism `AreBeziersRestricted`와 동일).
- **사이드카 데이터**: 표정, 자세, 클립 이벤트는 프로젝트(`RigEditOverlay.expressions` / `pose`, `MotionClip.events`)에서 가져오며, 컴파일 시 존재하지 않는 파라미터와 파츠 참조를 제거합니다.
- **`restPose`**: 캔버스 공간 기본 메시가 필요한 대상(예: Spine)을 위해 베이크된 정지 자세를 제공합니다.
- **`PuppetIr` 왕복 경계**: 양방향 매핑은 `PuppetModel` 보유 필드로 제한됩니다. 텍스처 페이지, 물리, 모션, 파라미터 역할, 고급 런타임 데이터는 호출자가 명시적으로 전달하거나 보존합니다.

## 내보내기 대상 개요

`spine`, `dragonbones`, `gltf`는 실험적 대상(`ExportService.experimental`)으로 「파일 → 내보내기」 메뉴에서 숨겨지며 CLI로만 내보낼 수 있습니다(`p2l targets`에서 experimental로 표시; 구 명칭 `psd2live` 호환 유지). `unity`는 내보내기 메뉴에 표시됩니다.

| ID | 분류 | 출력 내용 | 주요 손실 설명 |
| --- | --- | --- | --- |
| `moc3` | 구조화 리깅 | `.moc3`, model3, physics3, motion3, exp3, pose3, cdi3, userdata3, 텍스처 | 대상 Cubism 버전에 따라 미지원 기능 제거(Cubism v5+ Glue 블렌드 셰이프 지원); 네이티브 스켈레톤, 변형 영향 및 전후 분리 슬라이스는 지연 다운그레이드 또는 베이크로 출력; 5.3 미만에서는 확장 혼합 모드를 구 모드로 근사하고 항목별 `blend_mode` 손실 기록; 다중 메시 클릭 영역은 동일 이름 다중 항목으로 분할 |
| `cmo3` | 구조화 리깅 | `.cmo3` 프로젝트; 모션이 있으면 짝을 이루는 `.can3` 추가 출력 | 생성기 의도, 표정과 자세, 정점 가중치 그룹 미보존; 네이티브 스켈레톤, 변형 영향 및 슬라이스는 다운그레이드 또는 베이크로 출력; Animator는 눈 깜빡임/립싱크 효과 커브 미지원; 5.3 미만에서는 파라미터 `isRepeat` 제거 |
| `vtube-studio` | 구조화 리깅 | 전체 `moc3` 파일, `.vtube.json`, 512×512 모델 아이콘 PNG | `moc3`와 동일; 페이셜 캡처 매핑 및 모션/표정 단축키 자동 생성 |
| `p2lrt` | 구조화 리깅 | `.p2lrt`(기본 버전 2) | 편집기 메타데이터 미기록; 핵심 Cubism 동등 평가, 네이티브 스켈레톤/변형 영향/슬라이스 및 선택적 고급 확장 청크 지원; 공유 런타임 가시성 클리핑 및 죽은 픽셀/중복 디포머 제거 |
| `web` | 구조화 리깅 | `index.html`, `p2l.js`, `p2l_runtime.wasm`, `.p2lrt` | WebGL이 모든 혼합 모드와 격리 그룹 구현(프레임버퍼 생성 불가 시 격리 그룹 패스스루); 공유 런타임 가시성 클리핑; HTTP 접근 필요 |
| `unity` | 구조화 리깅 | `.p2lunity`, 텍스처 페이지, 일회성 설치 스크립트(임포터 v9, Unity 6.0+ 필요) | 네이티브 본 계층, bindposes, Bone4 스키닝 가중치 및 슬라이스 서브메시 출력; 파라미터 키포인트를 Blend Shape로 베이크(조합 포즈는 가산 근사); 마스크, 비일반 혼합, 스크린 색, 불투명도 커브, 물리 미지원 |
| `spine` | 실험적 | Spine 4.2 JSON / `.skel`, `.atlas`, 텍스처 페이지 | 회전 디포머를 본 체인으로 변환, 나머지 변형은 파라미터별 베이크; 마스크는 다각형 클리핑으로 변환(반전 폐기); 본 회전만 구동하는 진자를 물리 제약으로 근사 |
| `dragonbones` | 실험적 | `_ske.json`, `_tex_<i>.json`, 텍스처 | 네이티브 본 스키닝과 슬라이스 출력 지원, 나머지 파라미터는 변형 애니메이션으로 변환; 16비트 오프셋 초과 시 허용 오차를 자동 확대해 간소화; 마스크, 스크린 색, 물리 없음 |
| `gltf` | 실험적 | `.glb`(`KHR_materials_unlit` + 네이티브 본 스키닝 및 모프 타깃) | 네이티브 본 스키닝과 슬라이스 지원, 잔여 가중치는 정적 루트 조인트로 귀속; 파라미터 키포인트를 모프 타깃으로 변환(가산 근사); 정지 그리기 순서로 깊이 계층화; 마스크, 혼합 모드, 불투명도 커브, 물리 없음 |
| `psd-pose` | 합성 | 보이는 각 메시당 레이어 1개, 정지 그리기 순서 | 디포머와 파라미터 미보존; Cubism 구 가산/곱셈은 선형 닷지/곱하기로 근사; non-over 알파 혼합은 over로 다운그레이드 |
| `png-sequence` / `sprite-sheet` / `gif` | 래스터 | 번호 PNG / 스프라이트 시트 + TexturePacker JSON / 256색 GIF | 구조를 모두 픽셀로 베이크; `sprite-sheet` 크기가 16384 px를 초과하면 거부 |
| `mp4` / `webm` / `mov` / `apng` / `webp` | 래스터 비디오 | ffmpeg 인코딩(`mp4` 투명 미지원; `webm`/`mov` 투명 지원) | 구조를 모두 픽셀로 베이크; `webp` 손실 압축 |

래스터 계열과 `psd-pose`는 호스트 `FrameRenderer`(`IrFrameRenderer` + `:format-compile`의 `SoftwareRasterizer`)를 통해 `p2l_runtime.h`와 동일한 프리멀티플라이드 부동소수점 합성 규칙으로 렌더링하며 프레임 간 진자 물리를 진행합니다.

## 대상 설정 키

| 대상 | 설정 키 |
| --- | --- |
| `moc3` | `physics`, `user_data`, `display_info`, `hidden_parts`, `hidden_meshes`, `guide_parts`(불리언), `pixels_per_unit`(양수) |
| `vtube-studio` | `moc3`의 모든 설정 상속, 추가 항목: `vts_mouth`(`standard` / `voice` / `voice_hybrid` / `vbridger`), `vts_gaze`(`independent` / `shared` / `mouse`), `vts_brows`(`independent` / `shared`), `vts_position`(기본 끔, `ParamFacePositionX/Y/Z` 매핑), `vts_angry`(기본 끔, 실험적 FaceAngry 매핑) |
| `cmo3` | `timestamp`(밀리초, 기본 0), `clips`(`.can3` 출력 여부, 기본 true); 내부 항목 `layer_art`(기본 `canvas`, 미검증 옵션 `native`) |
| `p2lrt` | `v1`(버전 1 출력, 기본 false), `compress`(deflate 압축, 기본 false), `zstd`(`compress`와 함께 zstd 사용, 기본 false), `compact_floats`(`f16`/`unorm16` 콤팩트 부동소수점 인코딩, 기본 false), `strip_names`(표시 이름 제거, 기본 false), `advanced`(고급 확장 청크 출력, 기본 true), `hidden_parts`, `hidden_meshes`, `guide_parts`(공유 가시성 클리핑), `pose_groups`(파츠 상호 배타 그룹 식) |
| `spine` | `binary`(`.skel` 출력, 기본 false), `clip_fps`(기본 15), `clips`(기본 true), `key_tolerance`(픽셀, 기본 0.25), `sample_pairs` |
| `unity` | `clips`(기본 true), `clip_fps`(기본 30), `pixels_per_unit`(기본 100), `sample_pairs` |
| `psd-pose` | `clip`과 `time`(초), 또는 `pose`(`ParamAngleX=20,ParamEyeLOpen=0`); `scale`(0.25–2, 기본 1) |
| 래스터 / 비디오 계열 | `clip`, `fps`, `size`(기본 1024), `background`(ARGB 16진수), `physics`(기본 true); `gif`는 `dither` 추가; 비디오 계열은 `ffmpeg` 추가(미지정 시 `P2L_FFMPEG` / `PSD2LIVE_FFMPEG`, 사용자 설치 `~/.psd2live/ffmpeg`, PATH, 시스템 기본 경로 순으로 탐색) |

## 주요 대상 세부 규칙

### VTube Studio 모델 패키지

- 내보낸 디렉터리 전체를 VTube Studio의 `Live2DModels`에 넣으면 바로 불러올 수 있습니다. `<이름>.icon.png`는 기본 포즈를 가운데 정렬·축소해 생성합니다(완전 투명 시 생략).
- 모션과 표정 단축키는 실제 출력된 파일을 참조하며, 키보드 필드는 비우고 `Triggers.ScreenButton`은 `-1`(공식 미할당 값과 동일)로 기록합니다.
- 파라미터 매핑은 공식 33개 머리, 시선, 입, 마우스, 음성 입력을 포괄합니다. 각 출력 파라미터는 한 번만 매핑하며 존재하지 않는 모델 파라미터에는 매핑을 생성하지 않습니다. 사용자 정의 모델은 `Param<입력명>`으로 공식 입력에 연결할 수 있으며, `vbridger` 모드는 VBridger 플러그인이 필요합니다.

### CMO3와 Cubism Animator(`.can3`)

- **텍스처와 메타데이터**: 내보내기 전 메시 텍스처 소스를 텍스처 페이지와 타일로 구체화합니다. Glue의 기존 ID는 보존합니다. 런타임 정점 가중치 그룹은 CMO3에 저장할 수 없으므로 메시별로 `structure` / `dropped` 손실을 기록합니다. `layer_art=canvas`에서는 고밀도 레이어를 다운샘플링해 레이어 아트에 기록하고, 고해상도는 텍스처 페이지에 보존하며 `TEXTURE_SIZE` / `APPROXIMATED`를 보고합니다.
- **`.can3` 짝 규칙**: `.cmo3`와 동일한 CAFF 컨테이너를 사용하며 같은 디렉터리의 파일 이름으로 `.cmo3`를 연결합니다. 파츠 불투명도 트랙은 해당 내보내기에서 생성된 파츠 GUID에 바인딩되므로 `.can3`는 반드시 같은 회차에 내보낸 `.cmo3`와 짝을 이룹니다. 각 모션 클립은 하나의 장면에 대응하며, 눈 깜빡임/립싱크 효과 커브와 끊어진 참조는 `timeline` / `dropped`로 기록합니다.

### 표정, 자세 및 모션 이벤트

`core/ModelSidecars.kt`에 정의되어 `RigIrCompiler`를 통해 IR로 컴파일됩니다.

- **표정**: `RigEditOverlay.expressions`가 `null`이면 생성 모델은 표준 표정(미소, 슬픔, 분노, 놀람 및 필요 시 부끄러움, 졸림, 음침함)을 사용하고, 가져온 CMO3는 자동 생성하지 않습니다. 최초 편집 이후 프로젝트 목록으로 편입됩니다. `moc3`는 `<base>.<id>.exp3.json`을 출력해 `model3.json`에 등록하고, `p2lrt`는 `EXPR` 청크에 기록합니다.
- **자세**: `moc3`는 `<base>.pose3.json`을 출력하고(미리보기 번들은 첫 번째 외 파츠가 숨겨지지 않도록 pose3를 제외), `p2lrt`는 `POSE` 청크에 기록합니다.
- **이벤트**: motion3 `UserData`, `.can3` 사용자 데이터 프레임, `p2lrt`의 `CEXT` 청크에 기록합니다.
- **ID 동기화와 출력 매핑**: 파라미터 삭제 시 표정 항목을 함께 정리하고, 범위 축소 시 덮어쓰기 값을 자동 클램핑합니다. 파라미터나 파츠 이름 변경은 `ModelSidecars.withIdRenamed`(`WorkspaceObjectEdits`와 `AppliedMotionRecords`에 연결)로 모션, 표정, 자세 참조를 동기 갱신합니다. `moc3` 사이드카 파일은 `Moc3Sidecars.withWrittenIds`를 통해 실제 축약/필터링된 ID로 출력합니다.

### 클릭 영역

- 문서 클릭 영역(`rigEdits.hitAreas`)은 판정 순서대로 `RigIR.hitAreas`에 컴파일합니다(바이너리 IR 버전 6부터 인코딩). 메시 분할 시 조각이 원본 메시 자리를 이어받으며, 레이어 삭제 시 해당 메시를 제외합니다.
- `moc3` / `vtube-studio`는 `model3.json`의 `HitAreas`에 기록합니다(다중 메시 영역은 동일 이름 다중 항목으로 분할하고 `approximated` 손실 기록). `p2lrt` v2는 `HITA` 청크에 기록합니다(문서 미설정 시 의미 기반으로 `HitAreaHead` / `HitAreaBody` 생성). 클릭 영역을 지원하지 않는 나머지 대상은 `structure` / `dropped`를 기록합니다.
- **적중 규칙**: 목록 순서대로 첫 번째 적중 영역(보임, 불투명도 > 0, 삼각형이 해당 점 포함)을 반환합니다. 편집기 클릭, MCP `hit_area_test`, 런타임 `p2l_hit_test`가 동일한 규칙을 공유합니다.

### Unity, Spine, DragonBones, glTF 핵심 사항

- **Unity**: 디렉터리 전체를 `Assets`에 복사하면 설치 스크립트가 `Psd2LiveUnityImporter.cs`를 `Assets/PSD2Live/Editor`에 설치하고 스스로 삭제됩니다. 같은 텍스처의 인접 그리기 순서는 스킨드 메시로 병합(페이지 교차 시 `sortingOrder` 보존을 위해 분할)하고, 파라미터 키포인트는 Blend Shape로, 모션은 동일 이름의 `.controller`(기본 상태는 `Idle` 우선)로 변환하며, 독립 `param_<id>` 클립도 생성합니다.
- **Spine**: 회전 디포머를 본 체인으로 미러링하고(원점은 캔버스 하단 중앙, y 위 방향), 파라미터는 1초 가산 트랙 애니메이션 `param/<ID>`로, 모션 클립은 `KeyReduction`으로 간소화해 `clip/<이름>`으로 변환합니다. `binary=true`이면 Spine 4.2 `SkeletonBinary` 레이아웃으로 `.skel`을 출력합니다.
- **DragonBones**: 단일 루트 본 + 파라미터 변형 애니메이션을 출력하며, 16비트 오프셋 상한을 넘으면 이분 탐색으로 허용 오차를 높여 간소화하고 보고서에 명시합니다.
- **glTF**: 비조명 양면 반투명 평면 메시로 출력하며, 레이어마다 시선 방향으로 0.5 mm씩 앞으로 배치하고 파라미터 키포인트를 모프 타깃으로 기록합니다(`extras.psd2live.parameters`에 매핑 저장).

## 손실 보고서, 결정론 및 진입점

- **손실 보고서**: 매 내보내기마다 출력 옆에 `<이름>.<대상>.report.json`을 작성합니다. 대상 이름, 컴파일러 버전, 파일 목록, `losses` 배열(`object`, `feature`, `handling`: `baked` / `approximated` / `dropped`, `note`, 선택적 `error`)을 포함합니다.
- **결정론**: 동일한 IR과 컴파일러 버전은 바이트 단위로 일치하는 파일을 출력하며 타임스탬프나 난수를 넣지 않습니다(`cmo3` 객체 GUID만 예외).
- **진입점**: UI 「파일 → 내보내기」는 모든 비실험 대상을 6개 분류—런타임(`p2lrt`, `moc3`), Cubism 프로젝트(`cmo3`), 앱 및 엔진(`vtube-studio`, `web`, `unity`), 이미지(`png-sequence`, `sprite-sheet`, `gif`, `apng`, `webp`), 동영상(`mp4`, `webm`, `mov`), PSD(`psd-pose`, 원본 PSD)—로 정리해 제공합니다. 편집기 미리보기와 내보내기는 같은 컴파일 결과를 공유하며, 기초 Rig를 재생성하지 않고 현재 커밋된 모델을 바로 출력합니다. CLI는 [개발과 CLI](../guide/DEVELOPMENT.md)를 참고하세요.
