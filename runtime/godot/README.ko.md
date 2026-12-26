<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <a href="README.zh.md">中文</a> · <a href="README.ja.md">日本語</a> · <strong>한국어</strong></sub></p>

# Godot 4용 `P2LCharacter` 노드

GDExtension(`godot-rust`, Godot 4.3+)으로 구현되어 [PSD2Live](https://github.com/tsunehimatoi/psd2live)에서 내보낸 `.p2lrt` 리그를 `p2l-runtime`을 통해 재생합니다. MIT 라이선스.

```bash
cargo build --release          # target/release/p2l_godot.{dll,so,dylib} 생성
```

`demo/p2l.gdextension`을 프로젝트로 복사하고 라이브러리 경로를 빌드된 파일로 지정한 뒤 `P2LCharacter` 노드를 추가하여 **Rig Path**에 내보낸 `.p2lrt` 파일을 설정합니다.

| 멤버 | 설명 |
| --- | --- |
| `rig_path`, `load(path)` | 재생할 리그 경로; 로드 완료 후 `rig_loaded` 시그널 발생 |
| `centered` | 캔버스를 노드 중앙 기준(기본값) 또는 좌상단 기준으로 렌더링 |
| `autoplay`, `play(id)`, `stop()`, `get_clip_ids()` | 클립 재생 및 크로스페이드 |
| `behaviors` | 동작 비트마스크: `1` 깜빡임, `2` 호흡, `4` 시선, `8` 립싱크(기본값: 깜빡임·호흡) |
| `look_at_mouse`, `look_at_point(global)` | 마우스 또는 지정 전역 좌표를 향한 시선 추적 |
| `lip_sync(level)` | 입 열림 정도 `0..1` |
| `set_parameter(id, value)`, `get_parameter(id)`, `get_parameter_ids()` | 클립 및 동작 아래에 적용되는 기본 포즈 파라미터 |
| `advance(delta)`, `reset_physics()` | 수동 스텝 진행(기본은 매 프레임 자동 진행); 물리 초기화 시 실시간 천 시뮬레이션도 함께 재시작 |
| `get_expression_ids()`, `set_expression(id)` | 모션 위에 표정을 페이드인(빈 문자열 전달 시 페이드아웃) |
| `hit_test(global)` | 전역 좌표 아래의 히트 영역(`HitAreaHead`, `HitAreaBody` 등) 또는 빈 문자열 반환 |
| `advanced_features`, `get_advanced_available()`, `set_advanced(features)` | 리그가 지원하는 고급 기능 활성화: `1` 호 기반 스키닝, `2` 정밀 링크, `4` 실시간 천·머리카락, `8` 충돌; `0`(기본값)은 Cubism 호환 모드 |
| `get_pose_group_sizes()`, `show_pose(group, entry)` | 파츠 포즈 전환: 각 그룹에서 지정 파츠만 표시하고 나머지는 페이드아웃 |
| `get_bone_ids()`, `get_bone_transform(id)` | 노드 공간 기준 스켈레톤 본 트랜스폼 조회(액세서리 부착 등에 활용) |

노드는 `include/p2l_runtime.h` 상단의 규칙에 따라 렌더링합니다. 각 메시는 리그의 렌더링 순서대로 개별 CanvasItem에 그려지며, 셰이더가 프리멀티플라이드 텍스처에 곱하기·스크린 색상, 불투명도 및 마스크 커버리지를 적용해 색상/알파 블렌드 모드로 합성합니다. Over 아래의 Normal, Cubism의 Add 및 Multiply(모든 알파 모드), Out은 하드웨어 블렌드를 사용하며, 하단 색상을 읽는 나머지 색상 모드와 Atop / Conjoint / Disjoint Over는 하단 버퍼를 읽어 합성합니다.

격리 그룹은 대상 뷰포트와 동일한 크기의 오프스크린 Viewport 레이어에 소속 메시를 그리며, 그룹의 순서 위치에서 단일 CanvasItem으로 그룹 블렌드 모드·불투명도·곱하기/스크린 색상·마스크를 적용해 합성합니다(중첩 지원). Godot의 Forward+ 및 Mobile 렌더러에서는 백 버퍼 복사 시 알파가 손실되므로, 레이어 내부에서 하단 색상을 읽는 항목은 별도 서브 뷰포트를 열어 현재까지의 레이어를 복사해 읽습니다. 그룹 외부에서는 화면 복사본을 읽습니다(불투명 씬 위에서는 정확하며 투명 창 위에서는 근사치).

커버리지 뷰포트는 마스크 메시 집합당 하나의 색상 채널에 비차폐 비율을 저장합니다(뷰포트당 최대 3개 집합). 각 마스크는 텍스처의 `1 - alpha`를 해당 채널에 곱하고, 메시나 레이어는 자체 픽셀에서 결합 커버리지를 샘플링합니다(역마스크는 비차폐 비율 사용). 각 격리 레이어, 레이어 내 하단 색상 읽기 항목, 커버리지 뷰포트는 화면 크기의 렌더 타깃과 프레임당 패스 1회를 소비합니다.

`demo/` 예제는 명령줄에서 리그를 바로 불러올 수 있습니다:

```bash
godot --path demo -- --rig model.p2lrt                     # 창 모드, 마우스 시선 추적
godot --path demo -- --rig model.p2lrt --shot frame.png    # 1초 후 프레임 저장 후 종료
godot --headless --path demo --script smoke_test.gd -- model.p2lrt
```

편집기 테스트의 `GodotLayerSamplesTool`(`PSD2LIVE_TOOLS=1`)은 배경 및 중첩 격리 그룹 위의 모든 색상/알파 블렌드 조합, 색상·불투명도·정/역마스크(메시/파츠 단위)를 포괄하는 테스트 리그와 기대 샘플 색상을 생성하며, `--resolution 800x600 ... --shot`으로 렌더링하여 픽셀을 비교 검증할 수 있습니다.
