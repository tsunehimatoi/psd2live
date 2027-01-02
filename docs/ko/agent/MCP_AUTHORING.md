<!-- lang: zh en ko ja -->
> [中文](../../zh/agent/MCP_AUTHORING.md) · [English](../../en/agent/MCP_AUTHORING.md) · **한국어** · [日本語](../../ja/agent/MCP_AUTHORING.md)

# MCP 사용과 인터페이스

[문서 목록](../README.md) · [설계와 검수](AGENT_DESIGN.md) · [로드맵](../ROADMAP.md)

이 문서는 PSD2Live 로컬 MCP 서비스의 연동 방법, 도구 세트 메커니즘, 공통 계약 및 영역별 작업 인덱스를 설명합니다. 모든 작업은 `domain_operation` 명명 규칙을 따르며, 개별 필드 정의·열거형·출력 계약의 유일한 진실 원천은 런타임의 **`workspace_list_operations`** 및 **`workspace_get_operation`**이 반환하는 JSON Schema입니다.

---

## 1. 연동과 설정

1. 데스크톱 앱을 실행하고 작업 공간을 불러오거나 새로 만듭니다.
2. **설정 → MCP**(제목 표시줄 오른쪽 톱니바퀴)를 열어 호스트에 맞는 설정을 복사합니다: Claude Code 명령, Codex TOML, 범용 `mcpServers` JSON 또는 네이티브 Stdio 명령. 「설치 프롬프트 복사」를 누르면 Agent가 자동 설정할 수 있는 짧은 프롬프트를 생성합니다.
3. **Streamable HTTP**(`/mcp`)와 Bearer 토큰 사용을 권장하며, 폐기된 `/sse` 엔드포인트는 사용하지 않습니다.
4. **Stdio 전용 호스트 및 명령줄 호출**:
   - **네이티브 Stdio 브리지(Python 불필요, 권장)**: `p2l-mcp stdio` 또는 `p2l mcp stdio [--instance ID | --project PATH] [--shape minimal|grouped|flat] [--scope cubism|p2lrt|all]`로 실행 중인 데스크톱/컴패니언/헤드리스 인스턴스를 자동 탐색합니다.
   - **셸 우선 명령줄 도구 모음**: `p2l server start --daemon`으로 백그라운드 데몬 인스턴스를 시작하고, `p2l call <작업> [--body-json @파일 | --stdin] [--out-dir 디렉터리]`로 `state`/`project_id`/`request_id`를 자동 채워 호출 및 PNG 저장을 수행하며, `p2l help <작업 또는 키워드>`로 계약과 매뉴얼을 오프라인 조회합니다(구 명령 `psd2live` 호환 유지).
   - **Python 프록시 스크립트**: `tools/mcp_proxy.py`도 Python SDK(`from mcp_proxy import Client`)나 스크립트 호출로 계속 사용할 수 있으며, `P2L_MCP_ENDPOINT` / `P2L_MCP_TOKEN`(및 구버전 `PSD2LIVE_MCP_*`, 미설정 시 `~/.psd2live/preferences.json` 자동 읽기)을 읽습니다.
5. 연결 후 먼저 `workspace_overview` 또는 `workspace_inspect`를 호출해 실제 객체 ID, 파라미터, 현재 `project_id`, 불투명 토큰 `state`를 읽습니다.
6. **데스크톱 컴패니언 모드(메인 창 없이 온디맨드 모듈 팝아웃)**: Agent가 프로젝트를 주도하면서 필요할 때만 실시간 미리보기나 단일 Dock 모듈 창을 데스크톱에 띄우고 싶다면 데스크톱 바이너리를 컴패니언 모드로 실행합니다.
   - 포그라운드: `p2l companion` 또는 `p2l server start --companion [--open <파일>]`
   - 백그라운드 데몬: `p2l server start --companion --daemon [--open <파일>]`
   - 컴패니언 모드는 전체 메인 편집기 창을 열지 않고 사용자용 시작 화면/가이드를 건너뛴 채 시스템 트레이에 상주합니다. Agent는 `stage_*`로 임의의 Dock 모듈(`preview`, `parameters`, `physics`, `history`, `atlas` 등)을 독립 창으로 띄우고 관리할 수 있으며, 사용자는 언제든 「전체 편집기 열기」로 메인 창을 펼칠 수 있습니다. 순수 헤드리스 `p2l mcp`는 데스크톱 창을 제공하지 않습니다(`workspace_capabilities`가 `stage_windows: false` 반환).

같은 설정 패널에서 활성화 스위치, 포트(`1024–65535`, 기본 `23871`), 액세스 토큰(`32–256`자 ASCII 영숫자/`-`/`_`), 도구 형태(`minimal` / `grouped` / `flat`), 기능 범위(`cubism` / `p2lrt` / `all`), 엄격 범위 제한(`strict_scope`)을 설정할 수 있습니다. 변경 적용 시 엔드포인트가 재시작되며 프로세스 내 작업과 요청 중복 제거 기록은 유지됩니다. 연결된 호스트는 재연결이 필요하며, 포트나 토큰을 바꿨다면 호스트 설정도 함께 갱신해야 합니다.

> [!NOTE]
> 액세스 토큰은 현재 작업 공간을 편집할 권한을 가지므로 로컬 호스트 설정에만 보관하세요. PSD2Live는 이미지 생성 모델을 내장하지 않으며, 새 아트 소재는 로컬 파일, 내장 페인팅 또는 호스트 이미지 생성기에서 가져옵니다.

---

## 2. 도구 형태와 기능 범위(직교 구성)

MCP 엔드포인트는 「**도구 노출 형태(Shape)**」와 「**기능 범위(Scope)**」를 두 개의 독립 차원으로 분리합니다. **설정 → MCP**, CLI 인수(`--shape` / `--scope` / `--strict-scope`), 환경 변수(`P2L_MCP_*` / `PSD2LIVE_MCP_*`) 또는 단일 세션 HTTP 요청 헤더(`X-P2L-Shape`, `X-P2L-Scope`, `X-P2L-Strict-Scope`, 구 헤더 `X-PSD2Live-*` 호환 유지)로 필요에 따라 덮어쓸 수 있습니다.

### 도구 형태(`shape`)

형태는 `tools/list`의 구성 단위를 결정하며, 파라미터 검증과 실행 의미는 세 가지 형태에서 완전히 동일합니다.

- **초경량 형태(`minimal`)**: ~10개의 핵심/메타 도구(`workspace_overview`, `workspace_inspect`, `workspace_apply_edits`, `workspace_preview_edits`, `view`, `history` 및 온디맨드 검색 3종 `workspace_list_operations` / `workspace_get_operation` / `workspace_call`)만 게시합니다. 초기 컨텍스트 점유가 가장 낮아 컨텍스트가 부족하거나 여러 MCP가 공존하는 환경에 적합합니다.
- **그룹 형태(`grouped`, 구 명칭 `core` 호환, 기본)**: 핵심 단독 도구 + 기능 범위에 맞게 필터링된 패밀리 집계 도구 + `workspace_call` 조합으로, 낮은 콜드 스타트 비용과 컨텍스트 크기의 균형을 맞춥니다.
  - **단일 도구**: `workspace_overview`, `workspace_inspect`, `workspace_list_operations`, `workspace_get_operation`, `workspace_apply_edits`, `workspace_preview_edits`, `rig_deform`, `keyform_apply`, 그리고 의도 도구 `author_axis`, `author_physics`, `author_compile`.
  - **패밀리 도구**: `view`, `parameter`, `motion`, `expression`, `hit_area`, `pose`, `skeleton`, `path`, `physics`, `simulation`, `swing`, `modifier`, `plugin_dev`, `source_paint`, `snapshot`, `history`, `project`, `job`, `stage` 등. 호출 형식은 `{"op": "<하위작업>", "request": {...}, "wait_ms": 20000}`이며 `<패밀리>_<하위작업>`으로 매핑되고, 실행 시 대상 작업의 정확한 스키마로 엄격히 검증합니다.
  - **범용 진입점**: 나머지 작업은 `workspace_call`로 호출합니다: `{"operation": "<작업ID>", "request": {...}, "wait_ms": 20000}`.
  - **자동 컨텍스트 및 대기**: `minimal`과 `grouped` 형태에서는 `request_id`와 `project_id`를 생략할 수 있습니다(현재 로드된 프로젝트로 자동 채워지고 작업 ID와 정규화 파라미터에서 `request_id` 파생, 이전 동일 파라미터 호출이 실패했다면 자동으로 새 시도로 실행; `state`는 여전히 필수). 백그라운드 작업은 외곽 `wait_ms`(`0–30000`, 기본 `20000`)를 지원해 제한 시간 내 완료 시 종료 결과를 바로 반환하고 초과 시 작업 핸들을 반환합니다.
- **평탄 형태(`flat`, 구 명칭 `full` 호환)**: 허용 범위 내의 모든 공개 작업을 동일한 이름의 독립 도구로 게시하며, 완전하고 정확한 입력 및 출력 `outputSchema`를 제공합니다. `request_id`/`project_id`를 자동 파생하지 않고 백그라운드 작업은 즉시 작업 핸들을 반환합니다. 강타입 스크립트나 항목별 정적 계약이 필요한 클라이언트에 적합합니다.

### 기능 범위(`scope`)와 엄격 가드레일(`strict_scope`)

- **`cubism`**: 프로젝트 기본 기능과 Cubism 호환 기능(`.cmo3` / `.moc3` / `model3` 등에 매핑 가능)만 포함하며, `p2lrt` 전용 확장과 플러그인 개발 도구를 숨깁니다.
- **`p2lrt`**: `cubism` 기반으로 `p2lrt` 네이티브 확장(동적 서피스 `surface_*`, 깊이 터치 정책 `touch_policy_*`, 로직 그래프 `logic_graph_*`, 충돌체 `collider_*`, 실시간 시뮬레이션 및 그림자 등)을 개방합니다.
- **`all`(기본)**: 알고리즘 플러그인 핫 리로드 개발 도구(`plugin_*` / `plugin_dev_*`)를 포함한 모든 기능을 개방합니다.
- **엄격 범위(`strict_scope`)**: 활성화하면 `tools/list`에서 범위 밖 도구를 숨길 뿐 아니라 `workspace_call`과 `workspace_apply_edits`에서도 범위 밖 호출을 거부하고 `capability_disabled`를 반환하여, 순수 Cubism 납품 프로젝트에 런타임 전용 기능이 실수로 기록되는 것을 방지합니다.

---

## 3. 공통 계약

### 3.1 요청 래핑, 컨텍스트 및 중복 제거

- 모든 도구 파라미터는 `{"request": {...}}`로 감쌉니다(패밀리 도구와 `workspace_call`은 `{"op"/"operation": "...", "request": {...}}`). 외곽과 비즈니스 객체 모두 알 수 없는 필드를 거부합니다.
- 성공 시 `{"ok": true, "operation": "...", "data": {...}}`, 실패 시 `{"ok": false, "operation": "...", "error": {"code": "...", "message": "...", ...}}`를 반환합니다. 렌더링 및 미리보기 이미지는 MCP `ImageContent`(PNG)로 결과와 함께 반환됩니다.
- 모든 쓰기 작업과 읽기 전용 백그라운드 샘플링(`physics_simulate`, `simulation_simulate`, `simulation_compare`, `view_sample_motion`, `atlas_render_page`)은 `request_id`가 필요합니다. 작업 공간 바인딩 쓰기 작업은 `project_id`와 `state`도 필요합니다(경량 모드에서는 앞의 둘 생략 가능).
- `state`는 로드 세대와 영속 버전을 담은 불투명 토큰이며 `history_node_id`로 대체할 수 없습니다. 문서 쓰기가 성공하면 새 `state`와 `history_node_id`를 반환하고, 논리적 변화가 없으면 `applied: false`로 히스토리 노드를 추가하지 않습니다.
- **요청 중복 제거**: 같은 프로젝트 내에서 동일한 `request_id`, 작업, 파라미터, 작성자로 재시도하면 기존 결과를 그대로 반환합니다(백그라운드 작업은 기존 작업 핸들 반환). 프로세스 내에 최근 512건이 유지되며, 파라미터나 의도를 바꿨다면 반드시 새 `request_id`를 사용해야 합니다.
- **결과 계약**: 레지스트리가 실행 및 중복 제거 경계에서 비즈니스 결과를 검증하고, MCP 계층이 전체 래퍼를 검증합니다. 서버 구현이 선언과 다르면 `output_contract`를 반환합니다. 이 오류는 수정이 롤백되었다는 증거가 아니므로 반드시 실제 프로젝트나 작업 상태를 먼저 조회해야 합니다.

### 3.2 백그라운드 작업 (`job_*`)

시간이 오래 걸리는 작업(가져오기/열기/저장/내보내기, 재생성, 모디파이어, 물리/시뮬레이션/베이크, 페인팅, 분할, 플러그인 빌드 등; 탐색 메타데이터 `job_backed: true`)은 앱 프로세스 내에서 비동기로 실행되며, 연결이 끊겼다 재연결되어도 중단되지 않습니다(앱 종료 시에는 유지되지 않음).

- 시작 시 `{"id": "job-...", "status": "...", "terminal": false, ...}`를 반환하며, `job_wait`(`timeout_ms` `0–30000`) 또는 `job_get`으로 종료 상태와 `data.result`를 읽습니다.
- 상태 전이:
  - 비종료 상태(`terminal: false`): `queued`, `running`, `cancelling`(`result` / `error` 미포함)
  - 종료 상태(`terminal: true`): `completed`(`job_result_schema`에 부합하는 `result` 포함), `failed`(구조화된 `error` 포함, `result` 없음), `cancelled`(`result` / `error` 없음)
- **조회 성공 ≠ 비즈니스 성공**: 작업이 실패해도 `job_get` / `job_wait` 호출 자체는 `ok: true`를 반환하므로 반드시 `data.status`와 `data.error`를 확인해야 합니다.
- **커밋 경계**: CAS 커밋 전 취소되거나 충돌하면 기존 작업 공간을 유지합니다. CAS 성공 이후 뒤늦게 도착한 취소나 UI 갱신 예외가 발생해도 `completed`와 실제 커밋 결과를 유지합니다.

### 3.3 원자적 배치와 시험 실행

- **`workspace_apply_edits`**: 단일 `state` 위에서 `batchable: true`로 표시된 `1–128`개의 문서 작업을 순차 실행합니다. 멤버 `request`에는 비즈니스 필드만 채웁니다(`state`/`project_id`/`request_id` 중복 금지). 뒤 항목은 앞 항목의 후보 모델 위에서 평가되며, 모두 성공해야 CAS로 **단일** 히스토리 노드를 커밋합니다. 하나라도 실패하거나 취소되면 전체 배치가 무효화됩니다. 결과로 `changed`(신규/변경 객체의 `kind:id` 핸들)를 반환합니다.
- **`workspace_preview_edits`**: `1–128`개의 기하 저작 작업을 읽기 전용 백그라운드에서 시험 실행합니다. 정식 커밋과 동일한 후보 재구축과 기하 안전 검사를 수행하고, `dry_run: true`, `revision`, `candidate_revision`, `would_change`, `would_commit`, `changed`, `diagnostics`를 반환하며 상태나 히스토리를 게시하지 않습니다. Warp / Rotation / Glue 생성 시 후보 리비전 재현을 위해 `id`를 명시해야 합니다.
- **`workspace_preview_regeneration`**: 재생성을 유발하는 문서 작업(`settings_update`, `layer_classify`, `source_split_*`, `rig_update_generation`, `modifier_*` 등; 리소스 레이어 작업 제외)을 읽기 전용 백그라운드에서 시험 실행합니다. 기록 예정 체크포인트 `checkpoints`(병합 문제 `issues` 포함), 추가·삭제 객체 핸들 `added`/`removed`를 반환하며, 명시적 모디파이어 스택 프로젝트에서는 `modifiers` 후보 리포트도 함께 반환합니다.

### 3.4 기하 안전 검사와 생성 복제본 규칙

- **검사 범위**: `rig_deform`, `keyform_apply`, `rig_edit_structure`, `object_edit_appearance`, `canvas_warp`, `canvas_rotation`, `canvas_glue`, `canvas_topology`, `canvas_deform_stroke`, `path_deform`, 그리고 `layer_place`(`parent_deformer_id` 또는 `anchor_layer_id` 포함 시)는 전체 재구축 후 CAS 커밋 전에 기하 안전 검사를 거칩니다. 배치에서는 최종 후보만 검사하므로 중간 단계의 일시적 퇴화를 후속 단계에서 복구할 수 있습니다.
- **차단과 경고**:
  - 비유한 좌표, 잘못된 토폴로지, 신규 영면적 퇴화(부호 있는 면적 절댓값 `< 1e-12` 또는 면적비 `≤ 1e-6`)는 커밋을 차단하고 `geometry_unsafe`와 `diagnostics.violations`를 반환합니다.
  - 신규 국소 뒤집힘 및 기준 형태 대비 면적 `1%` 미만의 국소 붕괴는 `diagnostics.warnings`에 기록되며 기본적으로 커밋을 차단하지 않습니다.
  - 블렌드 셰이프 데카르트 곱이 `16384`를 초과하면 결정적 분산 샘플링을 수행하며 리포트 `scope`에 샘플링 범위를 명시합니다.
  - 저작 로그만 추가된 경우 비교 범위를 자동으로 축소하고(`coverage.mode = "scoped"`), 구조 변경이나 비-로그 변경 시 전체 비교(`"full"`)로 폴백합니다.
- **생성 복제본과 앞머리 창**: 앞머리를 투과하는 복제본(`<원본ID>_SeeThrough`)은 빌드할 때마다 동적으로 생성되므로, 어떤 문서 작업이든 참조 필드에서 이를 지목하면 `generated_copy`로 거부됩니다(원본을 편집하거나 `seeThrough*` 설정을 조정하세요). 눈이 앞머리에 여는 창의 역마스크는 완성 Rig에만 존재하므로(`topologyInfo.seeThroughWindow` 참조), 앞머리 문서의 `masked_by`에 되돌려 쓰지 마세요.

### 3.5 오류 코드와 복구

모든 오류 필드는 `error` 객체 최상위에 평탄하게 병합됩니다(예: `error.code`, `error.target`, `error.edit_index`). `cancelled`는 오류 코드가 아니라 작업 상태입니다.

| `error.code` | 추가 필드 | 의미와 복구 가이드 |
| --- | --- | --- |
| `invalid_request` | `field` | 요청이 JSON Schema에 맞지 않음. `workspace_get_operation`으로 필드 확인 |
| `output_contract` | `operation`, `field` | 서버 출력이 선언된 계약과 불일치. 롤백을 가정하지 말고 실제 상태를 먼저 조회 |
| `invalid_argument` | — | 비즈니스 파라미터가 잘못됨. `message`에 따라 수정 후 새 `request_id`로 재시도 |
| `invalid_edit` | `edit_index`, `edit_operation` | 원자적 배치 내 특정 멤버 실행 실패, 전체 배치 미커밋 |
| `not_found` | `target`(배치는 `edit_*` 포함) | 지정한 객체, 키 포인트 또는 항목이 존재하지 않음 |
| `id_conflict` | `target`(배치는 `edit_*` 포함) | 신규 생성 또는 변환 후 ID가 이미 사용 중(삭제된 파라미터의 잔여 모션/표정 참조 포함) |
| `owned_by_generator` | `target`(배치는 `edit_*` 포함) | 객체가 스윙, 시뮬레이션, 내부 조형 또는 스켈레톤 소유임. 해당 생성기 인터페이스로 조작 |
| `key_incomplete` | `target`(배치는 `edit_*` 포함) | 키폼 편집의 `key`에 대상이 직접 바인딩한 파라미터 축이 누락됨 |
| `topology_refused` | `target`(배치는 `edit_*` 포함) | 메시 토폴로지 작업이 현재 메시와 선택 영역에 적용 불가 |
| `generated_copy` | `target`, `original`(배치는 `edit_*` 포함) | 동적 생성된 앞머리 투과 복제본을 직접 편집 시도. `error.original`을 편집 |
| `not_generated` | (배치는 `edit_*` 포함) | 프로젝트 또는 레이어가 아직 Rig를 생성하지 않음. `rig_generate` 먼저 실행 |
| `geometry_unsafe` | `diagnostics` | 후보 기하에 비유한 좌표, 잘못된 토폴로지 또는 신규 영면적 퇴화 존재. `diagnostics.violations` 기준으로 수정 |
| `tile_collides` | `layer_ids` | 텍스처 아틀라스 타일 이동·회전·밀도 변경 후 경계 이탈 또는 메시 충돌. `atlas_check_placement`로 사전 확인하거나 같은 배치로 커밋 |
| `modifier_conversion_mismatch` | `fields`, `objects`(배치는 `edit_*` 포함) | 기존 프로젝트를 명시적 모디파이어 스택으로 변환 시 원 모델/내보내기와 불일치, 원본 미변경 |
| `state_conflict` | `expected_state`, `actual_state` | 프로젝트 상태가 변경됨. `workspace_inspect`를 다시 호출해 최신 `state` 기준으로 커밋 |
| `project_conflict` | `expected_project`, `actual_project` | 대상 프로젝트 ID가 현재 로드된 프로젝트와 불일치 |
| `request_id_reused` | — | 같은 `request_id`가 다른 작업, 파라미터 또는 작성자에 재사용됨. 새 ID 사용 |
| `unsaved_changes` | — | 프로젝트 전환/생성 시 미저장 변경 존재. 먼저 저장하거나 `discard_unsaved: true` 명시 |
| `workspace_busy` | — | 작업 공간이 사용 중. 현재 작업 완료 후 상태 재조회 |
| `mesh_check_timeout` | — | 분리 메시 검사 시간 초과 |
| `stage_unavailable` | `operation`, `recovery_hint` | 순수 헤드리스 인스턴스이므로 데스크톱 창을 지원하지 않음. `psd2live companion` / `server start --companion`으로 실행하거나 `view_render_model`로 폴백 |
| `out_of_memory` / `stack_overflow` | `exception_type` | 리소스 고갈. 캔버스/레이어 규모나 계층 깊이를 줄여 재시도 |
| `io_error` / `permission_denied` | — | 로컬 파일 경로, 권한 또는 디스크 I/O 문제 |
| `invalid_state` / `operation_failed` | — | 비즈니스 전제 미충족(예: 미로드 프로젝트) 또는 기타 실행 실패 |

---

## 4. 의도 도구

의도 도구는 [WorkspaceIntentOperations.kt](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt)에 정의되어 있으며 두 도구 세트 모두에서 직접 호출할 수 있습니다. 쓰기 작업은 캡처한 `state` 위에서 표준 배치 멤버로 컴파일되어 `workspace_apply_edits`와 동일한 격리 재구축·기하 검사·CAS를 거치며, 한 번의 커밋당 하나의 히스토리 노드만 생성합니다.

| 도구 | 유형 | 설명 |
| --- | --- | --- |
| `workspace_overview` | 읽기 전용 조회 | 단일 캡처로 캔버스, 파라미터(`kind` 및 반복 플래그 `repeat` 포함), 레이어, 디포머 계층, 메시 수, 물리 그룹, 모션 클립 반환. 각 목록에 `total` 포함, `limit`(`1–500`, 기본 `200`)으로 제한 |
| `author_axis` | 백그라운드 배치 | `parameter_create`(미존재 시) → `keyform_apply seed`(기본값 중립 형태) → `rig_deform` → 선택적 `keyform_apply mirror`(`mirror: true`일 때 `2×기본값 − value`로 미러링)로 컴파일. `value`는 기본값과 같을 수 없음 |
| `author_physics` | 백그라운드 배치 | `physics_put` → `physics_fit`(`fit_target` `10–300`, 기본 `100`; `null`이면 피팅 생략)으로 컴파일. `id`와 `fit_target`만 넘기면 기존 그룹 재피팅. 출력 파라미터에는 저작된 형태가 있어야 함 |
| `author_compile` | 읽기 전용 조회 | 요청 `state` 기준으로 의도를 컴파일해 멤버 목록을 반환(프로젝트 미변경). 확인·조정 후 `workspace_preview_edits`나 `workspace_apply_edits`에 전달 가능 |

---

## 5. 영역별 공개 작업 인덱스

아래는 모든 공개 작업의 핵심 용도와 주요 제약을 영역별로 정리한 목록입니다. 전체 필드·유형·범위는 `workspace_get_operation`으로 조회하세요.

### 5.1 프로젝트, 탐색, 히스토리 및 작업

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `workspace_list_operations` / `workspace_get_operation` | `domain`, `kind`, `query` 기준 페이지네이션 작업 탐색; `id`로 전체 입출력 스키마 및 `job_backed`/`batchable` 메타데이터 조회 |
| `workspace_inspect` | `scope`(`project`/`settings`/`preview`/`generation`/`objects`/`layers`/`parameters`/`physics`/`swings`/`paths`/`simulations`/`interiors`/`vertex_groups`) 또는 `target`(`kind:id`)으로 동일 캡처 버전 조회. `scope=project`는 세 가지 관찰 품질 리포트를 포함: `quality.overrides`(버전 4: 덮어쓰기 충돌/고립, `SUPERSEDED_ENTRY_SKIPPED`, `SEE_THROUGH_DROPPED`), `quality.regeneration`(버전 2: 재생성 병합 문제 및 `REGENERATION_REPAIR_AVAILABLE`), `quality.skeleton`(버전 1: `SKELETON_BINDING_INEFFECTIVE`, `SKELETON_TORSO_BYPASSED`, `SKELETON_BINDING_MISSING`). 모두 작업을 차단하지 않음(`can_proceed: true`). `scope=layers`는 가져온 모델의 메시도 나열(`mesh` 설정 없음) |
| `workspace_apply_edits` / `workspace_preview_edits` / `workspace_preview_regeneration` | 원자적 배치 커밋, 기하 시험 실행, 재생성/모디파이어 시험 실행(모두 백그라운드 작업) |
| `project_import_psd` | 절대 PSD 경로에서 새 프로젝트 생성(백그라운드 작업). 선택 `modifiers`(`recommended` 기본 / `empty` / `minimal` / `default` / `full` / `custom`); `custom`일 때만 `preset` 전달 가능 |
| `project_reload_psd` | 절대 PSD 경로에서 현재 프로젝트로 외부 이미지 다시 불러오기(백그라운드 작업). 저작 Rig, 프로젝트 경로, 히스토리를 유지하며 변경된 레이어는 로컬 페인팅을 교체하고 새 픽셀이 잘리는 메시는 자동 재구축·데이터 이전. 호환되지 않는 캔버스/구조 변경은 거부 |
| `project_create_artwork` | 로컬 PNG/WebP/TIFF/BMP 레이어 `1–32`개를 지정 위치로 배치해 새 프로젝트 생성(백그라운드 작업) |
| `project_create` / `project_import_layout` | 미생성 빈 프로젝트 생성 또는 [Layout 매니페스트](../spec/LAYOUT_MANIFEST.md)(`.json` 또는 `.zip`)에서 미생성 Layout 프로젝트 생성(백그라운드 작업) |
| `project_import_cmo3` | 절대 경로에서 CMO3 가져오기(`mode: new | replace`, 백그라운드 작업). PSD 자동 Rig나 모션 프리셋은 적용하지 않음 |
| `project_open` / `project_save` / `project_save_as` | `.psd2live` 아카이브 열기/저장(백그라운드 작업). 프로젝트 전환 시 `discard_unsaved: true`가 없으면 미저장 변경 거부 |
| `project_export_model` / `project_export_target` / `project_export_psd` | 모델 파일군 내보내기(`.psd2live.json` 기록), 지정 내보내기 대상으로 내보내기(`<name>.<target>.report.json` 기록, `settings` 키 목록은 스키마 설명에 포함) 또는 PSD 내보내기(`scale: 1|2|4`); 모두 백그라운드 작업 |
| `history_checkpoint` / `history_list` / `history_checkout` | 체크포인트 생성, 분기 히스토리 조회 또는 `HEAD` 전환(이전 노드 체크아웃 후 편집 시 분기 생성) |
| `history_log` / `history_status` / `history_diff` | 커밋 체인 기준 히스토리 로그 조회, 활성 브랜치/분리 HEAD 및 저장소 통계(Packfile 수, 루즈 비율, 정리 임계값) 조회, 임의 두 노드의 Merkle 트리 차이 비교 |
| `history_branch` / `history_tag` | Git 호환 브랜치(`list`/`create`/`rename`/`delete`) 및 마일스톤 태그 관리(보호 참조는 GC 시 유지) |
| `history_cherry_pick` / `history_reset` / `history_squash` / `history_gc` | 지정 커밋의 편집 증분을 `HEAD`에 재적용, `HEAD`(및 활성 브랜치)를 대상 참조로 리셋, 선형 구간을 동등한 단일 커밋으로 병합(핫 영역·마일스톤 유지), 도달성 GC·고아 노드 정리 및 선택적 v3 Packfile 재패킹(`history_gc`는 백그라운드 작업) |
| `history_annotation_put` / `history_annotation_delete` / `history_annotation_get` | 히스토리 노드의 표시 제목, 메모, 숨김 플래그 읽기/쓰기(보조 데이터, 히스토리 트리나 리비전 번호 미변경) |
| `job_get` / `job_wait` / `job_list` / `job_cancel` | 프로세스 내 백그라운드 작업 조회, 대기, 페이지네이션 목록 조회 또는 취소 요청 |

### 5.2 소재 라이브러리, 레이어드 가져오기 및 레퍼런스 이미지

자세한 워크플로는 [레이어드 가져오기와 소재 라이브러리](../guide/LAYOUT.md) 및 [Layout 매니페스트 명세](../spec/LAYOUT_MANIFEST.md)를 참조하세요. 문서 계열 작업은 모두 `workspace_apply_edits`에 포함할 수 있으며 단독 호출 시 백그라운드 작업 핸들을 반환합니다.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `material_import` / `material_add` | `1–64`개의 로컬 경로(이미지/PSD/CMO3/SVG/Layout 매니페스트/폴더, 단일 이미지 ≤16MP)를 소재 라이브러리로 가져오기; 선택 `folder_id`, `as_reference`, `reference_under`. `material_add`는 내부 임시 스테이징 커밋 멤버 |
| `material_list` / `material_get` / `material_preview` | 디렉터리/항목 조회(`query`/`kind`/`unused` 필터 지원), 상세 조회(SVG는 선택 `include_svg`) 또는 미리보기 PNG 렌더링 |
| `material_folder_create` / `material_move` / `material_rename` / `material_delete` / `material_tag` | 소재 폴더 및 태그 정리. 삭제되지 않은 레이어가 참조 중인 소재는 삭제 거부 |
| `material_set_resolution` / `material_paint` / `material_adjust` / `material_set_pixels` | SVG 텍스처 해상도 조정(한 변 ≤4096), 소재 픽셀 좌표 직접 페인팅(`1–512`획) 또는 반전/색조 보정; 해당 소재를 쓰는 레이어 동시 갱신 |
| `material_crop` / `material_set_placement` / `material_peel` | 무손실 크롭으로 새 소재 생성, 기본 캔버스 위치 설정, 파츠 제거 후 생성 이미지 `revealed` 기반 파츠·배경 분리 |
| `material_draw` / `layout_set_drawing_kit` | SVG `viewBox`(캔버스 좌표)로 벡터 파츠 그리기/증분 편집 및 공용 팔레트·스타일시트·`<defs>` 구성 |
| `material_fork` / `material_unlink` / `material_adopt_layers` / `material_mark_reference` | 공용 소재 레이어용 독립 사본 분기(`material_unlink`는 구버전 호환 별칭), 구버전 프로젝트의 미등록 레이어 편입, 기본 레퍼런스 속성 표시 |
| `material_export_png` / `material_export_psd` | 백그라운드에서 소재 항목 원본 PNG 내보내기 또는 폴더를 PSD로 내보내기 |
| `layout_set_reference` / `layout_add_reference` / `layout_order_reference` | 캔버스 레퍼런스 이미지 관리(위치, 회전, 불투명도, 전경/배경, 키폼 핀 포인트 `points`/`pin`) |
| `reference_set_mode` / `reference_set_opacity` / `reference_place_grid` | `background` / `layer` / `foreground` 간 레퍼런스 모드 전환, 불투명도 조절 또는 키폼 그리드 이미지를 균등 분할해 레퍼런스 레이어로 고정 |
| `reference_sample` / `reference_trace` / `reference_snap` | 레퍼런스 이미지 스포이드/팔레트 추출, 마술봉 윤곽 추적(다각형 및 SVG 경로 반환) 또는 선 중심 스냅 |
| `layer_place` | 소재 항목이나 폴더를 새 원본 레이어로 배치. `rect`/`at`/`layer_id`/`reference` 및 `parent_deformer_id`, `anchor_layer_id`, `in_front` 지원(부모나 앵커 지정 시 `workspace_preview_edits` 지원) |
| `layer_tag` / `layer_set_variant` / `layer_mark_reference` / `layer_pin_reference` / `layer_reorder` | 시맨틱 태그, 스위치/차분 속성, 레퍼런스 레이어 상태와 고정 키폼 포인트, 미생성 레이어 상하 순서 설정 |
| `rig_generate` | 미생성 프로젝트의 Rig 구축, 또는 새로 배치한 레이어와 보류 중인 분류를 기존 Rig에 삼자 병합. 선택 `refresh_geometry` 및 `preset_group`(명시적 스택 기본 `modern-standard`, `none`은 미추가) |

### 5.3 원본 레이어, 분할, 페인팅 및 텍스처 아틀라스

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `layer_classify` / `layer_mesh_update` | 레이어 유형, 시맨틱 역할, 좌우, `part` 하위 역할, 차분 파라미터 갱신 또는 레이어별 적응형 메시 파라미터(`wrap` 포함) 덮어쓰기/초기화. 이미 생성된 레이어의 분류 변경은 `pending: true`로 표시되어 다음 `rig_generate`에 반영 |
| `layer_import_images` | 로컬 이미지 `1–128`장을 독립 메시 레이어로 일괄 가져오기(단일 파일 ≤64 MiB / 16MP, 전체 ≤32MP; 배치 불가) |
| `layer_transform` / `layer_draw_order` | 임의 레이어의 캔버스 아핀 변환(`matrix` 또는 `translate`/`scale`/`rotate`/`pivot`, 픽셀·UV 미변경) 또는 `0–1000` 명시적 그리기 순서 설정(`null`은 초기화) |
| `layer_mesh_rebuild` / `layer_mesh_fill_stroke` | 현재 픽셀 기준으로 레이어 메시 재구축 및 바인딩 이전, 또는 토폴로지를 유지한 채 메시 윤곽을 따라 원본 텍스처에 채우기/외곽선 그리기 |
| `layer_mesh_structure` / `layer_mesh_structure_preview` | 텍스처의 주름/명암/패턴 선을 따라 메시 내부 정점 재구축(외곽대 유지, 내부 조형 존재 시 자동 재베이크); `preview`는 읽기 전용으로 인식 선과 후보 메시 반환 |
| `layer_delete` / `layer_restore` | 원본 레이어와 해당 메시·참조 영구 삭제(마지막 레이어 삭제 불가, 실행 취소는 `history_checkout`); `layer_restore`는 구버전 소프트 삭제 레이어 복원 전용 |
| `source_sample_color` | 원본 레이어의 지정 캔버스 정수 좌표 RGBA 조회 |
| `source_get_components` / `source_split_components` / `source_split_polygon` / `source_split_depth` | 분할 가능한 연결 요소 조회, 연결 요소 분할, 다각형(`3–32`점) 분할 또는 전후 깊이 가림 분할([깊이 분할](../guide/DEPTH_SPLIT.md) 참조). 같은 배치 후속 참조를 위한 신규 객체 ID 사전 지정 지원 |
| `source_paint_brush` / `source_paint_pencil` / `source_paint_eraser` / `source_paint_bucket` / `source_paint_shape` / `source_paint_clear` | 레이어 고유 래스터 밀도에서 캔버스 좌표 기준 단획 페인팅(기본 `rebuild_mesh: false`는 메시를 유지하고 넘친 영역을 새 레이어로 분리; `true`는 확장 및 바인딩 이전). 가져온 모델의 메시는 표시하는 아틀라스 페이지에 그려짐: 메시 밖의 페인트는 사라지고, 같은 픽셀을 표시하는 메시도 함께 바뀌며, `rebuild_mesh`는 거부됨 |
| `paint_session_begin` / `paint_session_list` / `paint_session_control` / `paint_session_commit` | 대화형 다획 초안 세션(`layer_id` 또는 `material_id` 지원), 선택 영역·`contour_fill_stroke`·`transform`·`blur`·`fill`·`gradient`·`symmetry`·`lock_alpha` 지원, 확정 시 단일 히스토리 커밋 |
| `layer_get_texture` / `atlas_get` / `atlas_check_placement` / `atlas_render_page` | 레이어 캔버스 사각형/래스터/타일 조회, 텍스처 아틀라스 예산 및 점유율 조회, 배치 충돌 사전 검사 또는 백그라운드 텍스처 페이지 PNG 렌더링. 가져온 모델의 메시에서 래스터는 표시하는 아틀라스 페이지의 일부 |
| `layer_set_canvas_rect` / `layer_replace_image` / `layer_set_pixel_density` / `atlas_set_tile` / `atlas_set_budget` / `atlas_pack` | 배치 가능한 6개 텍스처 아틀라스 편집: 캔버스 사각형 조정, 이미지 교체(배치에서는 `png_base64`만 허용), 밀도/잠금 설정, 타일 배치/회전, 예산 설정 및 자동 배치, 메시 또는 사각형 기준 일괄 패킹 |
| `asset_prepare_reference` / `asset_import_png` / `asset_register` / `asset_preview_composite` / `asset_inspect` / `asset_reprocess` / `layer_add_from_asset` / `layer_set_placement` / `layer_finalize_placement` | 구버전 레퍼런스 패키지 정합 및 전경 누끼 워크플로(일반 이미지는 `material_import` → `layer_place` 우선 사용) |

### 5.4 Rig 프리셋, 설정 및 명시적 모디파이어 스택

아키텍처 계약은 [Rig 프리셋 아키텍처](../spec/RIG_PRESETS.md)와 [모디파이어 가이드](../guide/MODIFIERS.md)를 참조하세요.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `module_catalog` | 읽기 전용(프로젝트 미오픈 가능): 전체 부위, 기본 알고리즘, 조합 모듈 및 수치 범위 조회. 프로젝트가 열려 있으면 `modern`, 활성 상태, 실측/추정 비용, `eye_structure`(`sourceStamp` 포함) 추가 반환 |
| `settings_update` | 자동 Rig, 메시(`meshUnits`, `meshTrace`, `meshWrap`, `meshAlphaCoverage` 포함), 텍스처 업스케일, 물리, 모션, 내보내기 설정 갱신. `rigTuning` 및 `rig`(`bases`/`modules`/`moves`/`eyeParts`) 필드 단위 병합 지원 |
| `rig_update_generation` | 호환성을 위해 유지하며 아무것도 바꾸지 않습니다. 모디파이어 스택이 있는 프로젝트와 가져온 CMO3 모델에서는 거부됩니다. 대신 `rig_generate`를 사용하세요. |
| `modifier_catalog` / `modifier_plan` / `modifier_stack` / `modifier_apply_plan` | 등록된 알고리즘/프리셋 그룹/`baselines`/`presets` 조회; 추가 항목 읽기 전용 계획(물리/모션/시뮬레이션 프리셋 지원); 현재 스택·기여·`owned_keyforms`·`override_issues`·`organization` 조회; `modifier_apply`(`scope: prefix | selected`) 영향 읽기 전용 미리보기 |
| `modifier_convert` / `modifier_initialize` | 기존 프로젝트를 명시적 모디파이어 스택으로 변환(모델 및 내보내기 동치 검증 수행, 불일치 시 `modifier_conversion_mismatch`), 또는 빈 스택에서 원본 이미지 가져오기 초기화(`modifiers` + 선택 `preset`) |
| `modifier_add` / `modifier_add_group` / `modifier_update` / `modifier_enable` / `modifier_move` / `modifier_organize` / `modifier_remove` | 명시적 모디파이어 스택 인스턴스, 설정, 활성/비활성, 평가 순서, 폴더 정리(평가 순서 미변경), 제거(휴면 덮어쓰기 유지 및 ID 은퇴) 편집 |
| `modifier_apply` / `modifier_switch` / `modifier_upgrade` / `modifier_use_opening_artwork` | 모디파이어 적용(`scope: "prefix"` 기본 접두 적용, `"selected"` 선택 항목만 적용); 프리셋 라이브러리 ID로 일괄 전환(선택 `richness: base | minimal | standard | full`); 단일 인스턴스(`instance_id` + 선택 `target_version`) 또는 전체 대상(`upgrade_all: true`)을 더 새로운 설치 플러그인 버전으로 명시적·가역적 업그레이드(1단계 실행 취소 가능, 고정 노드 제외); 피팅 입 모디파이어가 숨긴 벌린 입 원화와 일치하는 치아/혀 활성화 |
| `modifier_code_plan` / `modifier_code_apply` | 선택한 모디파이어 인스턴스를 후보 플러그인 개발 빌드 산출물로 원자적 전환 계획 및 적용(서명된 `plan_token` 포함, 백그라운드 작업) |

### 5.5 변형, 키폼, 토폴로지, 객체 및 경로

캔버스 상호작용과 경로 상세는 [캔버스 편집](../guide/CANVAS_EDITOR.md)과 [변형 경로](../guide/DEFORM_PATHS.md)를 참조하세요.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `rig_deform` | 명시된 파라미터 키에서 Mesh/Warp에 `1–16`개 변형 연산(`translate`/`scale`/`rotate`/`arc`/`curve`/`landmarks`) 적용, `selection.indices` 기반 소프트 선택(`soft_radius`/`falloff`) 지원 |
| `keyform_apply` | 키폼 일괄 처리(`1–128`항목): `seed`, `copy`, `set`(채널/회전), `delete`, `mirror`(수직 대칭), `reset`(`all_keys`/`to: rest` 지원), `interpolate`, `paste`(`ratio`/`flip`/`channels` 지원), `multi_key`(채널 일괄 수정) |
| `rig_create_warp` | 부모 Warp를 공유하는 메시에 외곽 밀착 독립 Warp 생성(`rows/columns` 1–32 기본 16, `fit_local` 기본 true) |
| `object_edit_appearance` / `rig_edit_structure` | 이름, 표시 여부, 부모 재연결(메시는 `space=local|canvas`, 디포머는 `local`만 지원), 정적 외관(혼합 모드, 마스크, 컬링 등), 디포머 삭제, 파라미터 폴더/2D 연결 순차 편집 |
| `object_find` / `object_rename` / `object_paste` / `mesh_duplicate` / `object_convert_id` | 검색/일괄 이름 변경(정규식, 접두/접미, 좌우 반전, Cubism 3 표준 ID), 결정적 객체 서브트리 복제, 메시 토폴로지 복제, 전역 객체 ID 변환(키폼·모션·표정·스냅샷·타임라인 보조 동시 갱신) |
| `canvas_warp` / `canvas_rotation` / `canvas_glue` / `canvas_topology` | 캔버스 Warp/회전 디포머(`origin`은 캔버스 픽셀)/Glue(서로 다른 두 메시 필요) 생성, 또는 메시 토폴로지 편집(`merge`/`duplicate`/`delete`/`connect`/`subdivide`/`split`/`knife`/`add_points`/`delete_edges`/`retriangulate`) |
| `canvas_deform_stroke` / `canvas_glue_edit` / `mesh_get_topology` | 캔버스 변형 브러시(`brush`/`smooth`/`inflate`), Glue 가중치 및 연결 편집, 메시 정점/삼각형/윤곽 간선 인덱스 페이지네이션 조회 |
| `warp_get_controls` / `warp_set_topology` / `warp_bezier_divisions` / `warp_bezier_anchor` / `warp_bezier_handle` / `warp_bezier_reset` | Warp 토폴로지 조회/리샘플링 및 영속 Bezier 편집 제어점(부모 로컬 좌표) 조작 |
| `path_get` / `path_list` / `path_preview` / `path_put` / `path_delete` / `path_deform` | 메시 로컬 좌표 변형 경로 조회, 미리보기, 바인딩 및 키폼 베이크 |
| `interior_put` / `interior_delete` | 단일 메시 내부 조형 생성/전환(최대 64개 가이드 선) 및 삭제, 네이티브 조밀 키폼과 물리 그룹 기록 |
| `shadow_world_set` / `shadow_auto_generate` / `shadow_put` / `shadow_delete` / `shadow_apply` | 주광 방향/색상/합성 모드 설정, 투영 및 측면 그림자(`cast`/`form`) 자동·수동 관리 및 개별 적용 |
| `hit_area_put` / `hit_area_delete` / `hit_area_preset` / `hit_area_list` / `hit_area_test` | `model3.json`과 `.p2lrt`로 내보내는 히트 영역 관리, 또는 지정 포즈·캔버스 좌표 히트 테스트 |

### 5.6 스켈레톤, 모션, 표정, 포즈 및 타임라인 보조

자세한 내용은 [스켈레톤 시스템](../guide/SKELETON.md)과 [애니메이션 제작](../guide/ANIMATION.md)을 참조하세요.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `skeleton_get` / `skeleton_propose` / `skeleton_auto` / `skeleton_put` / `skeleton_enable` / `skeleton_bone` / `skeleton_move` / `skeleton_bind` / `skeleton_remove` / `skeleton_delete` / `skeleton_pose` | 스켈레톤 및 아트메시 바인딩 조회/추론/편집; `skeleton_pose`는 캔버스 목표점 기준 FK/IK 파라미터 값 계산(읽기 전용, 히스토리 미기록) |
| `skeleton_draft_open` / `skeleton_draft_list` / `skeleton_draft_get` / `skeleton_draft_edit` / `skeleton_draft_preview_transfer` / `skeleton_draft_commit` / `skeleton_draft_cancel` | 스켈레톤 편집기와 공유하는 비공개 스켈레톤 초안 세션(`flex` 유연 체인, `straighten` 펴기, 가중치 페인팅 및 전이 지원, 커밋 시 초안 계보 기준 CAS) |
| `motion_list` / `motion_get` / `motion_sample` / `motion_put` / `motion_create` / `motion_duplicate` / `motion_rename` / `motion_properties` / `motion_delete` / `motion_seed_builtin` / `motion_preset` | 모션 클립(`MotionClip`) 읽기/쓰기, 보간 포즈 샘플링, 복제/이름 변경/속성 조정 및 내장 생성 모션 관리 |
| `motion_set_key` / `motion_delete_key` / `motion_remove_curve` / `motion_pose` / `motion_move_keys` / `motion_delete_keys` / `motion_paste_keys` / `motion_replace_keys` / `motion_close_loop` | 파라미터 곡선과 키프레임 편집(`LINEAR`/`BEZIER`/`STEPPED`/`INVERSE_STEPPED`, 반복 파라미터 최대 ±64회전 및 시작·끝 심리스 루프 지원) |
| `motion_set_event` / `motion_delete_event` / `motion_events` | `motion3` UserData 이벤트 관리 및 전체 이벤트·메시 사용자 데이터 조회 |
| `motion_bake_physics` / `motion_bake_lip_sync` | 백그라운드에서 원본 모션에 현재 활성 물리를 적용해 비루프 새 클립으로 베이크(선택 `tail_seconds` `0–30`), 또는 로컬 정수 PCM WAV 진폭 및 선택 `vowel_cues`(A/I/U/E/O)를 립싱크 모션 클립으로 베이크 |
| `expression_create` / `expression_put` / `expression_update` / `expression_set_entries` / `expression_capture` / `expression_delete` / `expression_duplicate` / `expression_move` / `expression_reset` / `expression_list` / `expression_get` | `exp3` 표정(`ADD`/`MULTIPLY`/`OVERWRITE`, 페이드 인/아웃, 포즈/스냅샷 캡처) 읽기/쓰기 |
| `pose_put` / `pose_add_group` / `pose_set_group` / `pose_delete_group` / `pose_update` / `pose_clear` / `pose_get` | `pose3` 상호 배타 파츠 그룹, 연결 파츠, 전환 페이드 읽기/쓰기(같은 배치에서 여러 그룹 삭제 시 큰 인덱스부터 삭제 권장) |
| `timeline_aids_get` / `timeline_bookmark_set` / `timeline_shy_set` / `timeline_freeze_set` / `timeline_marker_put` / `timeline_marker_delete` / `canvas_guides_get` / `canvas_guides_set` | 타임라인 북마크, 숨김/고정 트랙, 마커 및 캔버스 눈금자 가이드선(최대 256개) 읽기/쓰기; 프로젝트와 함께 저장되나 히스토리·내보내기에는 미포함 |

### 5.7 스윙, 물리, 시뮬레이션 및 모델 프리셋

자세한 내용은 [스윙 생성](../guide/SWING.md), [물리](../guide/PHYSICS.md), [시뮬레이션과 베이크](../guide/SIMULATION.md), [시뮬레이션 텍스처 방향 명세](../spec/SIM_TEXTURE_DIRECTIONS.md)를 참조하세요.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `swing_put` / `swing_delete` / `swing_preview` / `swing_preview_get` / `swing_preview_render` / `swing_preview_commit` | Warp 또는 Mesh에 좌우/상하 스윙과 진자 생성(`delete` 시 일반 키폼으로 `bake` 가능); 비공개 시연 초안 및 커밋 지원 |
| `physics_put` / `physics_delete` / `physics_simulate` / `physics_fit` / `physics_config` / `physics_import` | Cubism 진자 물리 그룹(`1–16`마디, 각도 출력 전용) 관리, 백그라운드 스텝 샘플링, 표준 흔들림 또는 `observed_peaks` 기반 자동 배율 피팅, 평가 순서 및 계산 FPS(`0` 또는 `1–240`) 설정, `physics3.json` 가져오기. 명시적 모디파이어 스택에서 미적용 생성 그룹은 소속 모디파이어로 설정 |
| `physics_audition` / `physics_audition_step` / `physics_audition_get` | 선택한 물리 그룹의 대화형 시연 세션(문서·히스토리 미변경); 반환된 `peaks`를 `physics_fit`의 `observed_peaks`로 바로 사용 가능 |
| `physics_preset_list` / `physics_preset_put` / `physics_preset_rename` / `physics_preset_delete` / `physics_apply_preset` | 전역 입력/진자 프리셋 라이브러리 관리(독립 `library_state` 사용) 및 문서 물리 그룹 적용 |
| `simulation_put` / `simulation_delete` / `simulation_simulate` / `simulation_compare` / `simulation_bake` / `simulation_clear_bake` | 메시 2D 천/머리카락 시뮬레이션 및 베이크(파라미터 `ParamSim<id>_<k>` / `_Y`, 진자 `PhysicsSim_<id>`). `obstacles` 충돌체, `texture_directions` 천 텍스처 방향 희소장, `training_clips`, `input_ranges`, `outputs` 게인/범위 덮어쓰기 및 `compare` 시각 오차 비교 지원 |
| `simulation_preview` / `simulation_preview_step` / `simulation_preview_get` / `simulation_preview_render` | 비공개 실시간 시뮬레이션 세션, 명시적 `dt` 스텝 진행 및 렌더링 |
| `vertex_group_update` / `vertex_group_paint` | 규칙(`fill`/`outline`/`gradient`/`glue`/`region`) 또는 브러시로 편집기 시뮬레이션 전용 정점 가중치 그룹 편집(내보내기 미포함) |
| `model_apply_preset` | 원클릭 모델 시뮬레이션 프리셋 적용(`front_hair`, `back_hair`, `clothing`, `auto_weights`, `classic_front_hair`, `classic_back_hair`, `remove_clothing`), 백그라운드 베이크 후 단일 히스토리 노드 커밋 |

### 5.8 미리보기 포즈, 뷰 렌더링 및 캔버스 표시 여부

View 계열 작업은 캡처된 커밋 모델에서 직접 PNG를 렌더링하며, 데스크톱 스크린샷에 의존하지 않고 사용자의 현재 저작 포즈를 읽거나 변경하지 않습니다. 요청에 지정하지 않은 파라미터는 **파라미터 기본값**으로 렌더링하며, `include_layer_ids`를 생략하면 활성 캔버스의 국소 표시 여부와 solo 설정을 따릅니다.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `preview_set` / `preview_reset` / `preview_pose` | 커밋된 저작 미리보기 파라미터와 잠금 수정(`set`에 `expression` 중첩 가능); `preview_pose`는 FK/IK 목표와 `auto_key` 원자적 키 입력 지원 |
| `preview_playback` / `preview_playback_get` / `preview_physics` | 프로세스 내 임시 재생 시계, 포인터 트래킹(`smooth`), 물리 미리보기 스텝 제어(문서 상태 미진행) |
| `snapshot_create` / `snapshot_update` / `snapshot_delete` / `snapshot_apply` / `snapshot_get` / `snapshot_list` | 이름 지정 파라미터 스냅샷 저장, 편집, 적용(잠금 유지, 범위 클램프, 타임라인 키프레임 미기록) |
| `canvas_visibility` / `canvas_visibility_get` | `workspace_id`/`canvas_id`/`mode`(`edit`/`preview`)별 국소 레이어/디포머 표시 여부와 solo 읽기/쓰기(내보내기 표시 여부 미영향) |
| `view_render_model` / `view_render_layer` / `view_render_context` | `canvas_rect` 또는 `focus_layers` 기준으로 모델, 단일 레이어 또는 컨텍스트 렌더링; `view_render_model`은 레퍼런스 대조(`reference`), 좌표 격자(`grid`), 소재 윤곽(`outline_material_ids`), 텍스처 밀도 히트맵(`density`) 지원 |
| `view_render_poses` | 동일 캡처 버전과 고정 캔버스 사각형에서 `1–9`개 포즈를 비교해 라벨이 붙은 모음 이미지 출력 |
| `view_check_coverage` / `view_compare_history` / `view_sample_motion` | 지정 사각형의 알파 커버리지 측정, 히스토리 노드 비교 또는 백그라운드에서 내보내기 모션 시간 샘플링(`2–32`프레임, 최대 10초, `1–9`개 샘플 지점, 선택적 네이티브 런타임 필요) |

### 5.9 알고리즘 플러그인 및 개발 워크플로

자세한 내용은 [알고리즘 플러그인](../guide/ALGORITHM_PLUGINS.md)을 참조하세요. 플러그인 관리와 개발 스캐폴드는 프로젝트가 열려 있지 않아도 사용할 수 있습니다.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `plugin_list` / `plugin_inspect` / `plugin_install` / `plugin_enable` / `plugin_disable` / `plugin_uninstall` | 알고리즘 플러그인 목록/검사/설치(로컬 디렉터리, ZIP 또는 Git URL + 선택 `ref`)/활성·비활성/제거(내장 알고리즘은 활성·비활성만 가능하며 제거 불가). `plugin_list` 제외 모두 백그라운드 작업; 설명의 `context_version`/`provides`/`requires`가 컨텍스트 버전과 의존성 선언 |
| `plugin_dev_contract` / `plugin_dev_scaffold` / `plugin_dev_list` / `plugin_dev_register` / `plugin_dev_build` / `plugin_dev_export` / `plugin_dev_detach` | 완전한 플러그인 개발 루프: 호스트 계약 및 예제 조회, 백그라운드 독립 Kotlin/Gradle 스캐폴드 생성, 로컬 소스 목록/등록, 백그라운드 후보 산출물 빌드·봉인, 설치 가능한 ZIP 내보내기([알고리즘 플러그인](../guide/ALGORITHM_PLUGINS.md)) 또는 소스 연결 해제 |

### 5.10 데스크톱 컴패니언 창 (`stage_*`)

데스크톱 GUI와 컴패니언 모드(`psd2live companion` / `psd2live server start --companion`)에서 모두 사용할 수 있으며 프로젝트가 열려 있지 않아도 호출 가능합니다. 각 창은 단일 Dock 모듈을 네이티브 리사이즈가 가능한 커스텀 제목 표시줄 셸에 담아 표시하며, 여러 모듈이 필요하면 서로 다른 `window_id`로 독립 창을 추가합니다.

| 작업 | 설명 및 주요 제약 |
| --- | --- |
| `stage_catalog` | 팝아웃 가능한 모든 Dock 모듈 ID(`preview`, `canvas`, `hierarchy`, `skeleton`, `layers`, `history`, `parameters`, `inspector`, `tools`, `mesh`, `settings`, `animation`, `animationEditor`, `physics`, `simulation`, `interior`, `shadow`, `logicGraph`, `atlas`, `texture`, `materials`, `log`)와 현재 인스턴스의 데스크톱 창 지원 여부 반환 |
| `stage_open` | `window_id`(기본값은 `module`과 동일)로 단일 모듈 독립 창을 멱등하게 열거나 갱신. `title`, `width`/`height`, `always_on_top`, `transparent`, `focus`(최초 열기 시 기본 포커스, 제자리 갱신 시 기본 무음 갱신) 및 선택적 `pose`/`reset_pose`/`camera` 지원. 사용자가 직접 닫은 창(`closed_by: "user"`)은 `force_reopen: true`가 없으면 다시 열지 않고 `skipped_user_closed: true` 반환 |
| `stage_list` | 현재 열린 창 및 최근 닫힌 창 목록(`closed_by: "user" \| "agent"` 포함)과 메인 편집기 표시 상태 조회 |
| `stage_close` | `window_id`로 단일 창을 닫거나 `all: true`로 모든 컴패니언 창 닫기 |
| `stage_main_window` | 전체 메인 편집기 창의 표시, 숨김 및 포커스 제어(`visible`, `focus`)로 컴패니언 상태와 전체 편집기를 매끄럽게 전환 |

---

## 6. 최소 호출 예시

아래 JSON은 모두 도구 파라미터(HTTP/JSON-RPC 외곽 제외)이며, 예시의 ID·`state`·좌표는 현재 프로젝트 반환값으로 대체해야 합니다. 경량 모드에서는 `project_id`와 `request_id`를 생략할 수 있습니다.

프로젝트 개요 및 객체 조회:

```json
{"request": {"scope": "project"}}
```

고정 카메라 다중 포즈 비교(`view_render_poses`):

```json
{
  "request": {
    "viewport": {"mode": "canvas_rect", "left": 0, "top": 0, "width": 1000, "height": 1000},
    "poses": [{"ParamAngleX": -30}, {"ParamAngleX": 0}, {"ParamAngleX": 30}],
    "columns": 3,
    "target_long_edge": 1024
  }
}
```

원자적 배치 편집(`workspace_apply_edits`):

```json
{
  "request": {
    "state": "opaque-state-from-inspect",
    "summary": "Create an axis and its motion key",
    "edits": [
      {"operation": "parameter_create", "request": {"parameter_id": "ParamAccessory", "name": "Accessory", "min": -1, "max": 1}},
      {"operation": "motion_put", "request": {"clip": {"id": "accessory", "name": "Accessory", "duration": 1}}},
      {"operation": "motion_set_key", "request": {"id": "accessory", "parameter": "ParamAccessory", "key": {"time": 0, "value": 1}}}
    ]
  }
}
```

---

## 7. 레이어 고해상도 후보 비교

`material_vectorize_hd`는 `layer_ids`와 `density`를 받습니다. 정적 측정을 통과한 SVG는 후보로 프로젝트와 함께 저장되며, 현재 레이어는 원본 소재를 유지합니다. `material_hd_report`의 `route`, `attempts`, `status`로 분기, 배경, 게이트 지표와 폴백 사유를 확인할 수 있습니다.

`view_compare_hd`는 `layer_id`, `scale`(1, 2 또는 4), 선택적 포즈 `parameters`, 국소 좌상단 `origin: [x, y]`를 받습니다. 반환되는 두 장의 PNG는 현재 보이는 레이어 그룹에서 동일 포즈와 128 × 128 캔버스 픽셀 영역의 원본과 후보입니다. 반환된 `rect`로 위치를 고정하거나 이동해 가는 선, 부드러운 빛, 경계선을 확인할 수 있으며 레이어 메뉴에서도 비교를 열 수 있습니다. 명시적 채택은 `material_adopt_hd`, 전체 모션 확인을 위한 임시 적용은 `material_preview_hd`, 원본 복귀는 `material_revert_hd`를 사용합니다(모두 원본 소재 참조를 유지합니다).

데스크톱 설치본은 기본으로 `~/.psd2live/locks/unlimited-svg.lock`을 통해 대기열을 직렬화합니다. 같은 추론 서버를 공유하는 프로세스는 동일한 절대 경로 `PSD2LIVE_SVG_LOCK`을 설정해야 합니다(`-Dpsd2live.svg.lock=...` 우선). 클라이언트는 응답을 받을 때까지 배타 잠금을 유지하고 503 응답 시 잠금을 해제하고 백오프합니다. 서버 주소와 타임아웃은 `-Dpsd2live.svg.endpoint=...`와 `-Dpsd2live.svg.timeoutMs=...`로 설정할 수 있습니다.

## 8. 관련 구현

- [애플리케이션 계층 작업 총 레지스트리](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceOperations.kt)
- [저작 작업 및 스키마](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuthoringOperations.kt)
- [원자적 배치 및 시험 실행](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceDocumentBatch.kt)
- [의도 작업](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceIntentOperations.kt)
- [보조 상태 작업](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceAuxiliaryOperations.kt)
- [MCP 도구 카탈로그 및 패밀리 정의](../../../modules/app-core/src/main/kotlin/io/github/psd2live/agent/AgentToolCatalog.kt)
- [컴패니언 스테이지 창 작업](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceStageOperations.kt)
- [Git 히스토리 및 저장소 유지 관리 작업](../../../modules/app-core/src/main/kotlin/io/github/psd2live/application/operations/WorkspaceHistoryGitOperations.kt)
- [프로젝트 저장소](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/WorkspaceStore.kt)
