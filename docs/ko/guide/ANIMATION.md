<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/ANIMATION.md) · [English](../../en/guide/ANIMATION.md) · **한국어** · [日本語](../../ja/guide/ANIMATION.md)

# 애니메이션 제작 및 베이크

[문서 목록](../README.md) · [물리](PHYSICS.md) · [시뮬레이션 및 베이크](SIMULATION.md) · [MCP 사용 및 인터페이스](../agent/MCP_AUTHORING.md)

PSD2Live는 네 가지 애니메이션 제작·베이크 기능을 제공합니다.

- **파라미터 컨트롤러 및 녹화**: 여러 파라미터를 2D 컨트롤 패드(X/Y)에 매핑해 실시간으로 드래그 미리보기하며 편집 가능한 애니메이션으로 녹화합니다.
- **애니메이션 템플릿**: 기존 모션을 다른 모델에서도 재사용할 수 있는 파라미터 템플릿으로 내보내고, 대상 모델의 기본값과 범위에 맞춰 자동 환산합니다.
- **물리 베이크**: 현재 활성화된 물리 그룹(베이크된 머리카락/천 시뮬레이션 포함)의 결과를 샘플링해 애니메이션 타임라인에 기록합니다.
- **WAV 오디오 립싱크 베이크**: 로컬 PCM WAV의 음량을 분석해 입 벌림 커브를 자동 생성합니다. MCP에서는 타임코드에 따라 모음 입모양도 함께 겹칠 수 있습니다.

모든 기능은 데스크톱 앱, 명령줄(CLI), 로컬 MCP에서 동일한 애니메이션 커브와 실행 취소 히스토리를 공유합니다.

---

## 진입점 및 기본값 비교

| 기능 | 데스크톱 진입점 | CLI 하위 명령 | MCP 작업 |
| --- | --- | --- | --- |
| 파라미터 컨트롤러 및 녹화 | 애니메이션 패널 / 애니메이션 편집기 메뉴 →「파라미터 컨트롤러 및 녹화…」 | `psd2live animation record` | —(커브 편집은 `motion_put` 사용) |
| 애니메이션 템플릿 저장 / 적용 | 모션 우클릭「애니메이션 템플릿으로 저장…」; 메뉴「애니메이션 템플릿 적용…」 | `save-template` / `apply-template` | — |
| 물리 베이크 | 사용자 모션 우클릭 또는 애니메이션 편집기 메뉴 →「물리를 애니메이션으로 베이크…」 | `psd2live animation bake-physics` | `motion_bake_physics` |
| WAV 오디오 립싱크 베이크 | 애니메이션 패널 / 애니메이션 편집기 메뉴 →「WAV 오디오 립싱크 베이크…」 | `psd2live animation bake-lip` | `motion_bake_lip_sync` |

### 진입점별 기본값 차이

진입점마다 기본 파라미터가 조금씩 다르므로 출력을 서로 비교할 때는 동일한 값을 명시하세요.

| 항목 | 데스크톱 | CLI | MCP |
| --- | --- | --- | --- |
| 물리 베이크 프레임레이트(`fps`) | 60 | 60 | 60 |
| 물리 베이크 꼬리 연장(`tail_seconds`) | **0.5초** | **0초**(생략 시) | **0초**(생략 시) |
| 립싱크 베이크 프레임레이트(`fps`) | 30 | 30 | 30 |
| 립싱크 감도(`gain`) | **3.0** | **3.0** | **1.0** |
| 립싱크 입 닫힘 값(`closed_value`) | 파라미터 최솟값 | 파라미터 최솟값(`min`) | 파라미터 범위에서 `0`에 가장 가까운 값 |

---

## 1. 파라미터 컨트롤러 및 녹화

### 데스크톱 사용법

1. **애니메이션 패널** 또는 **애니메이션 편집기**의 새로 만들기/도구 메뉴에서「**파라미터 컨트롤러 및 녹화…**」를 선택합니다.
2. **가로축(X)**과 **세로축(Y)**에 대상 파라미터를 추가하고 각 파라미터의 음수 끝·중앙·양수 끝 값을 지정합니다. 양 끝 값을 바꾸면 방향이 반전됩니다.
3. 컨트롤 패드를 드래그해 포즈를 실시간 미리보기하고,「**중앙으로 (0, 0)**」로 가운데로 되돌립니다.
4. 모션 이름과 FPS(기본 30)를 설정한 뒤「**녹화 시작**」을 누르고 패드를 조작합니다. 끝나면「**중지 후 저장**」을 클릭합니다.

녹화 결과는 일반 사용자 애니메이션으로 저장되며, 애니메이션 편집기에서 수정하거나 실행 취소할 수 있습니다.

### CLI 사용법

`animation list`로 프로젝트의 모션과 파라미터 ID를 확인한 뒤, `animation record`로 JSON 샘플에서 새 프로젝트를 생성합니다(출력 경로는 새 파일명이어야 함).

```sh
psd2live animation list character.psd2live
psd2live animation record character.psd2live take.json character-take.psd2live
```

입력은 `.psd2live` 프로젝트뿐 아니라 레이어가 분리된 `.psd`도 사용할 수 있습니다(권장 프리셋으로 자동 리깅됨). `take.json` 예시:

```json
{
  "name": "Head Turn Take",
  "fps": 30,
  "duration": 1.5,
  "controller": {
    "horizontal": [
      {"parameter": "ParamAngleX", "negative": -25, "center": 0, "positive": 25}
    ],
    "vertical": [
      {"parameter": "ParamAngleY", "negative": -12, "center": 0, "positive": 12}
    ]
  },
  "samples": [
    {"time": 0.0, "x": 0.0, "y": 0.0},
    {"time": 0.45, "x": -0.8, "y": 0.25},
    {"time": 0.9, "x": 0.8, "y": -0.25},
    {"time": 1.4, "x": 0.0, "y": 0.0}
  ]
}
```

- `x`, `y` 범위는 `-1`~`1`이며 `0`이 설정된 중앙값에 해당합니다.
- 샘플에 절대 파라미터 값을 직접 적을 수도 있습니다: `{"time": 0.5, "values": {"ParamAngleX": 20}}`.
- 시간 단위는 초이며, 같은 프레임의 샘플은 병합되고 간격 사이에는 이전 프레임 값이 유지됩니다.

---

## 2. 애니메이션 템플릿

템플릿은 일반 파라미터 커브와 타임라인 이벤트를 저장해 다른 캐릭터에서도 재사용할 수 있습니다. 적용할 때 대상 모델의 기본값과 가동 범위에 맞춰 키프레임과 제어점을 자동 환산하며, 순환 파라미터 간에는 회전 수 기준으로 환산합니다.

### 데스크톱 사용법

- **템플릿 저장**: 애니메이션 패널에서 대상 모션을 우클릭해「**애니메이션 템플릿으로 저장…**」을 선택하고 `.json`으로 저장합니다.
- **템플릿 적용**: 애니메이션 패널 또는 애니메이션 편집기 메뉴에서「**애니메이션 템플릿 적용…**」을 선택합니다. 템플릿 파일을 고른 뒤 각 원본 파라미터에 대응할 대상 파라미터를 확인·조정하고(동일 이름은 자동 매칭)「**모션 생성**」을 클릭합니다.

### CLI 사용법

이름이 같은 파라미터는 자동 매칭되며, 이름이 다른 파라미터는 `원본ID=대상ID` 형식으로 하나씩 매핑합니다.

```sh
psd2live animation save-template character-take.psd2live "Head Turn Take" head-turn.json
psd2live animation apply-template other.psd2live head-turn.json other-take.psd2live ParamAngleX=ParamHeadX
```

---

## 3. 물리를 애니메이션 타임라인으로 베이크

물리 베이크는 원본 모션의 첫 프레임 포즈로 활성화된 모든 물리 그룹을 예열한 뒤, 1회 재생분의 물리 출력을 새 사용자 애니메이션에 기록합니다. 원본 모션의 기존 커브와 이벤트도 함께 유지됩니다. 기존 물리 설정과 원본 모션은 바뀌지 않으며, 전체 작업은 실행 취소 가능한 히스토리 1단계로 기록됩니다.

### 준비 조건

- 베이크에 포함할 물리 그룹을 활성화하세요. 머리카락이나 천 시뮬레이션을 사용한다면 먼저「프리셋」패널(구버전 프로젝트는「시뮬레이션」패널)에서 시뮬레이션 베이크를 완료해 물리 그룹과 파라미터를 생성해야 합니다.
- 구동용 사용자 모션(예: 고개 돌리기, 몸 흔들기)을 준비합니다. 원본이 기본 제공 프리셋이라면 먼저 애니메이션 패널에서 사용자 모션으로 복제하세요.

### 데스크톱 사용법

1. 애니메이션 패널에서 사용자 모션을 우클릭하거나 애니메이션 편집기 메뉴에서「**물리를 애니메이션으로 베이크…**」를 선택합니다.
2. **FPS**(기본 60)와 **꼬리 연장**(기본 0.5초; 마지막 프레임 포즈를 유지해 물리가 자연스럽게 가라앉도록 하며 `0`이면 원래 길이를 유지)을 설정합니다.
3. 「**물리 베이크 시작**」을 클릭합니다. 완료되면 애니메이션 편집기에서 새 모션을 선택해 확인합니다.

### CLI 및 MCP 사용법

**CLI**: 뒤에 선택 인수로 `[fps] [tail-seconds]`를 지정할 수 있습니다(꼬리 연장을 생략하면 기본 `0`).

```sh
psd2live animation bake-physics character-take.psd2live "Head Turn Take" character-baked.psd2live 60 0.5
psd2live export character-baked.psd2live --target moc3 --set physics=false --output cubism-baked
```

**MCP**: 로컬 Agent에 연결한 뒤 `workspace_call`로 `motion_bake_physics`를 호출합니다(`project_id`, `state`, 고유 `request_id` 필요; 필드 명세는 [MCP 사용 및 인터페이스](../agent/MCP_AUTHORING.md) 참고).

```json
{
  "operation": "motion_bake_physics",
  "request": {
    "project_id": "workspace_inspect에서 조회",
    "state": "workspace_inspect에서 조회",
    "request_id": "고유 요청 ID",
    "source_clip_id": "motion_1",
    "name": "고개 돌리기와 머리카락",
    "fps": 60,
    "tail_seconds": 0.5
  }
}
```

백그라운드 작업 핸들이 반환되면 `job_wait`로 완료를 기다립니다. 결과의 `clip_id`가 새로 생성된 클립 ID입니다.

### 미리보기, 내보내기 및 제한

- **미리보기와 내보내기**: 베이크된 트랙을 확인할 때는 미리보기 도구 모음에서 실시간 물리를 끄세요. Cubism 재생 측에서도 같은 물리 그룹이 동작한다면 이중 적용을 막기 위해 내보낼 때 실시간 물리를 끄거나(예: CLI `--set physics=false`) 재생 측에서 해당 물리 그룹을 비활성화하세요. 모션 내보내기가 켜져 있으면 `.motion3.json`으로 출력됩니다.
- **길이 상한**: 커브당 키프레임은 꼬리 구간을 포함해 최대 4096개입니다. 60 FPS 기준 약 68초, 30 FPS 기준 약 136초까지 지원합니다.

---

## 4. WAV 오디오 립싱크 베이크

립싱크 베이크는 로컬 정수 PCM WAV를 읽어 프레임별 음량으로 입 벌림 커브를 생성합니다. 시작·끝과 무음 구간에서는 자동으로 입을 닫습니다. 표준 립싱크 파라미터 `ParamMouthOpenY`(이름이 변경된 표준 파라미터 포함)는 자동 매칭되며, 사용자 리그는 파라미터를 직접 지정할 수 있습니다.

### 오디오 형식 요구 사항

- 로컬 **정수 PCM WAV**만 지원합니다: 비트 심도 8 / 16 / 24 / 32비트, 샘플레이트 8–192 kHz, 1–8채널.
- 압축 오디오(MP3, OGG, FLAC 등)는 먼저 정수 PCM WAV로 변환하세요.
- 프로젝트와 `.motion3.json`에는 파라미터 커브만 저장됩니다. WAV 파일은 별도로 보관하고 재생·편집 도구에서 0초에 맞춰 함께 재생하세요.

### 데스크톱 사용법

1. 애니메이션 패널 또는 애니메이션 편집기 메뉴에서「**WAV 오디오 립싱크 베이크…**」를 선택합니다.
2. 「**WAV 선택…**」으로 로컬 오디오를 고르고 **립싱크 파라미터**, **FPS**(기본 30), **감도**(`gain`, 기본 3.0)를 확인합니다.
3. 「**립싱크 애니메이션 생성**」을 클릭합니다. 생성 후 애니메이션 편집기에서 키프레임을 미세 조정할 수 있습니다.

### CLI 및 MCP 사용법

**CLI**: 뒤에 선택 인수로 `[fps] [gain] [mouth-parameter]`를 지정할 수 있습니다(기본 30 FPS, 게인 3배, 입 닫힘 값은 파라미터 최솟값).

```sh
psd2live animation bake-lip character-baked.psd2live dialogue.wav character-dialogue.psd2live 30 3
```

**MCP**: `motion_bake_lip_sync`를 호출합니다(백그라운드 작업, `project_id`, `state`, `request_id` 필요).

```json
{
  "operation": "motion_bake_lip_sync",
  "request": {
    "project_id": "workspace_inspect에서 조회",
    "state": "workspace_inspect에서 조회",
    "request_id": "고유 요청 ID",
    "audio_path": "/로컬/대사.wav",
    "name": "대사 립싱크",
    "fps": 30,
    "gain": 1.0,
    "noise_floor_db": -42
  }
}
```

MCP 전용 미세 조정 옵션:

- `noise_floor_db`: 노이즈 플로어 임계값(기본 `-42` dBFS, 범위 `-90`~`-10`). 주변 소음이 크면 `-35` 등으로 높일 수 있습니다.
- `closed_value` / `open_value`: 입 닫힘·열림 끝점을 직접 지정해 파라미터를 보정하거나 반전할 수 있습니다.
- `vowel_cues`: 오디오 초 단위로 모음 형태를 겹칩니다. 예: `[{"start": 0.25, "end": 0.42, "vowel": "A"}]`(구간은 시간순으로 정렬되어야 하며 서로 겹치면 안 됨). 기본 대상은 `ParamA` / `ParamI` / `ParamU` / `ParamE` / `ParamO`이며, 이름이 다르면 `"vowel_bindings": {"A": "MouthVowelA"}`로 지정합니다.

### 길이 상한

커브당 키프레임은 최대 4096개입니다. 30 FPS 기준 약 136초까지 지원하며, 더 긴 녹음은 구간을 나누거나 샘플링 FPS를 낮춰 처리하세요.
