<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/WORKFLOWS.md) · [English](../../en/guide/WORKFLOWS.md) · **한국어** · [日本語](../../ja/guide/WORKFLOWS.md)

# 엔드투엔드 워크플로 가이드

[문서 목록](../README.md) · [사용 빠른 안내](USER_GUIDE.md) · [MCP 인터페이스](../agent/MCP_AUTHORING.md) · [개발과 CLI](DEVELOPMENT.md)

이 페이지는 실제 사용 시나리오에 따라 PSD2Live의 6가지 핵심 워크플로를 정리하고, 각 단계의 **GUI 진입점**, **CLI 명령**, **MCP 작업**을 함께 표시해 사람과 AI Agent 모두 바로 따라 할 수 있도록 안내합니다.

---

## 1. PSD 자동 리깅부터 내보내기까지(가장 일반적)

```mermaid
flowchart LR
    A["PSD 가져오기"] --> B["자동 리깅 및 미리보기"]
    B --> C["캔버스·파라미터 보정"]
    C --> D["물리·천 시뮬레이션 베이크"]
    D --> E["내보내기 및 보고서 확인"]
```

1. **가져오기 및 기본 모델 생성**
   - **GUI**: 시작 페이지에서 **열기**(또는 `Ctrl+Shift+O`)를 선택해 PSD를 가져오고, 안내에 따라 분리, 유선 메시 미리보기, 바인딩 및 프리셋 선택을 완료합니다.
   - **CLI**: `p2l --input character.psd --output out/`(Cubism 파일 직접 생성) 또는 `.psd2live` 저장 후 `p2l export`로 다중 대상 내보내기.
   - **MCP**: `asset_import_psd` → 백그라운드 작업 완료 대기 → `workspace_overview`로 최신 `state` 확보.
2. **계층·메시·표준 파라미터 점검**
   - **GUI**: **미리보기 / 편집 / 텍스처** 작업 공간을 전환하며 파라미터 패널에서 각도와 이목구비를 드래그해 겹침·뚫림을 점검하고, 전후 분리로 옷깃/어깨 가림을 정리합니다.
   - **MCP**: `workspace_inspect` / `view_render_model` 스크린샷 확인 → `author_axis`, `rig_deform` 또는 `keyform_apply`로 미세 조정.
3. **물리·흔들림·2D 천 시뮬레이션 추가**
   - **GUI**: 프리셋(모디파이어 스택) 패널에서 물리/스윙/시뮬레이션 노드를 추가하고 가중치 브러시로 Pin Weight를 칠한 뒤 **베이크**를 클릭합니다.
   - **MCP**: `modifier` / `simulation` 패밀리 도구로 설정 → `simulation(op=bake)` 베이크.
4. **내보내기 및 검증**
   - **GUI**: **파일 → 내보내기**에서 대상(`p2lrt`, `moc3`, `cmo3`, `vtube-studio`, `web`, `unity`, 이미지/동영상, PSD 등)을 선택하고 다운그레이드 경고를 확인합니다.
   - **CLI**: `p2l targets`로 전체 대상 확인 → `p2l export model.psd2live --target p2lrt --output dist/`.
   - **MCP**: `project_export_target` → `<name>.<target>.report.json` 확인.

---

## 2. 빈 프로젝트 / Layout에서 리깅까지

그리면서 레이어를 나누거나 AI 소재로 캐릭터를 한 층씩 쌓아 올릴 때 적합합니다.

1. **빈 Layout 프로젝트 생성**: GUI **빈 캔버스에서 시작** 또는 MCP `project_create`.
2. **레이어 가져오기 또는 그리기**: 페인트 모드, 텍스처 향상과 소재 브리지, 또는 MCP `asset_import_png` + `layer_place`로 레이어를 하나씩 배치하고 순서와 불투명도를 조정합니다.
3. **전체 리깅 모델로 변환**: GUI **리그 생성** 또는 MCP `rig_generate`. 기존 기본 메시는 유지되며 새로 생성된 바인딩 파라미터와 3-way 병합됩니다.
4. **워크플로 1에 따라 보정 및 내보내기**.

---

## 3. 기존 `.cmo3` 가져오기 및 재편집

Cubism Editor 프로젝트를 PSD2Live로 옮겨 천 시뮬레이션, 애니메이션 제작, 텍스처 향상, AI 정교화 또는 멀티플랫폼 내보내기를 수행할 때 적합합니다.

1. **`.cmo3` 가져오기**: GUI **파일 → 새로 만들기 → CMO3에서 새 프로젝트 만들기…**(또는 시작 페이지 통합 열기) 또는 MCP `asset_import_cmo3`.
2. **`.psd2live`로 저장**: 분기 히스토리와 모디파이어 스택 기능 유지.
3. **시뮬레이션 / 애니메이션 / 텍스처 향상 보강**: 필요에 따라 천 시뮬레이션, 타임라인 애니메이션 또는 텍스처 향상 비교(`Ctrl+U`)를 적용합니다.
4. **`.cmo3` 재출력 또는 다중 대상 내보내기**: 새 `.cmo3`, `moc3`, `p2lrt`, Web, Unity 등으로 내보내기를 지원합니다.

---

## 4. AI / MCP 협업 루프

```mermaid
flowchart LR
    A["로컬 MCP / CLI 연결"] --> B["state 및 개요 읽기"]
    B --> C["view_render_model 시각 확인"]
    C --> D["미리보기 / workspace_apply_edits 원자 커밋"]
    D --> E["재렌더링 검증"]
    E -->|불만족| F["history_checkout 브랜치 롤백"]
    E -->|통과| G["저장 또는 내보내기"]
```

1. **시작 및 연결**
   - 데스크톱 협업: **설정 → MCP**에서 서비스를 켜고 클라이언트 설정을 복사합니다. 필요할 때만 미리보기나 단일 패널을 띄우려면 `p2l companion` 컴패니언 모드를 사용할 수 있습니다.
   - 헤드리스 자동화: `p2l server start --daemon` + `p2l call ...`, 또는 `p2l-mcp stdio` / `p2l mcp --shape grouped --scope all`을 직접 실행합니다.
2. **읽기 우선**
   - `p2l help search <키워드>` 또는 `workspace_list_operations` / `workspace_get_operation`으로 정확한 계약을 조회합니다.
   - `workspace_overview`와 `workspace_inspect`를 호출해 실제 객체 ID와 최신 `state`를 확보합니다.
3. **시각 루프 및 원자 커밋**
   - 여러 단계 편집은 `workspace_apply_edits`(1–128단계, 배치 변수 참조 지원)로 단일 히스토리 노드에 묶고, 큰 변경 전에는 `workspace_preview_edits` 또는 `workspace_preview_regeneration`으로 사전 점검합니다.
   - `state_conflict`가 발생하면 `workspace_overview` / `workspace_inspect`를 다시 호출해 `actual_state`를 받은 뒤 재시도합니다.
   - 시각 변경마다 `view_render_model` 또는 `view_render_motion`으로 실제 렌더링 프레임을 확인하고, 불만족 시 `history_checkout`으로 체크포인트로 복귀합니다.

---

## 5. 알고리즘 플러그인 개발 및 핫 리로드 루프

1. **호스트 계약 확인**: MCP `plugin_dev(op=contract)`로 `host_api_version`과 JDK/Gradle 환경 점검.
2. **스캐폴드 또는 등록**:
   - Kotlin 관리 빌드: `plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`;
   - Rust / Python / WASM / 커스텀 빌드: `plugin_dev(op=register, mode=built_package)`.
3. **빌드 및 핫 리로드 순환**: 코드 수정 → `plugin_dev(op=build)`(`CANDIDATE`) → `modifier(op=code_plan)`(`plan_token`) → `modifier(op=code_apply)`(단일 히스토리 노드 원자 전환; GUI는 **코드 업데이트…**).
4. **패키징 및 공유**: `plugin_dev(op=export)` 또는 `python extensions/plugin-sdk/pack.py`로 SHA-256 검증 `.zip` 생성.

자세한 내용은 [플러그인 개발 및 핫 리로드](PLUGIN_DEVELOPMENT.md)를 참고하세요.

---

## 6. 메인 앱 기여 루프

1. **아키텍처 및 경계 확인**: [`CONTRIBUTING.md`](../../../.github/CONTRIBUTING.md)와 [개발 가이드](DEVELOPMENT.md)(MIT/GPL 및 `application`/`ui` 경계) 숙지.
2. **구현 및 테스트**: `./gradlew :test --tests "..."` 및 `./gradlew unitTest` 실행; 편집 기능은 실행취소/다시실행 재생·저장 후 재오픈·내보내기 역검증 수행.
3. **4개 언어 동기화**: `Messages{,_zh_CN,_ja,_ko}.properties`, `manual/`, `docs/{zh,en,ja,ko}/` 동기화.
4. **PR 제출**: `type(scope): summary` 커밋 형식과 `.github/PULL_REQUEST_TEMPLATE.md` 체크리스트 준수.

---

관련: [용어집](GLOSSARY.md) · [사용자 가이드](USER_GUIDE.md) · [MCP 저작 가이드](../agent/MCP_AUTHORING.md) · [플러그인 개발 및 핫 리로드](PLUGIN_DEVELOPMENT.md) · [개발 가이드](DEVELOPMENT.md)
