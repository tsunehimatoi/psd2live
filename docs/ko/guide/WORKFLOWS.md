# 엔드투엔드 워크플로 가이드

PSD2Live의 6가지 핵심 워크플로를 **GUI**·**CLI**·**MCP** 진입점과 함께 정리합니다.

---

## 1. PSD 자동 리깅부터 내보내기까지(가장 일반적)

```mermaid
flowchart LR
    A["PSD 가져오기"] --> B["자동 리깅 및 미리보기"]
    B --> C["캔버스·키폼 보정"]
    C --> D["물리·천 시뮬레이션 베이크"]
    D --> E["내보내기 및 보고서 확인"]
```

1. **가져오기 및 기본 리그 생성**
   - **GUI**: 시작 화면에서 **PSD 열기**를 선택하고 리깅 프리셋(표준 / 전체)을 고릅니다.
   - **CLI**: `psd2live --input character.psd --output out/`(Cubism 직접 출력) 또는 `.psd2live` 저장 후 `psd2live export`로 다중 대상 내보내기.
   - **MCP**: `project_import_psd` → `job_get` 폴링 → `project_status`로 최신 `state` 확보.
2. **계층·메시·표준 파라미터 점검**
   - **GUI**: **미리보기 / 편집 / 텍스처** 작업 공간을 전환하며 슬라이더를 테스트하고, 옷깃·어깨 겹침은 깊이 분할로 정리합니다.
   - **MCP**: `view_inspect` / `view_render` 확인 → `author_axis` 또는 `keyform_apply` 보정.
3. **물리·흔들림·2D 천 시뮬레이션 추가**
   - **GUI**: 모디파이어 스택에 추가 후 Pin Weight 브러시로 칠하고 **베이크**를 클릭합니다.
   - **MCP**: `modifier` / `simulation` 패밀리로 설정 → `simulation(op=bake)`.
4. **내보내기 및 검증**
   - **GUI**: **파일 → 내보내기**에서 대상(`moc3`, `cmo3`, `vtube-studio`, `p2lrt`, `web`, `unity`, `spine`, 영상 등)을 선택하고 품질 저하 경고를 확인합니다.
   - **CLI**: `psd2live targets` → `psd2live export model.psd2live --target p2lrt --output dist/`.
   - **MCP**: `project_export_target` → `<name>.<target>.report.json` 확인.

---

## 2. 빈 프로젝트 / Layout에서 리깅까지

1. **빈 Layout 프로젝트 생성**: GUI **새 빈 프로젝트** 또는 MCP `project_create`.
2. **레이어 그리기·배치**: 페인트 모드, 에셋 브리지, 또는 MCP `asset_import_png` + `layer_place`로 레이어를 배치합니다.
3. **전체 리그로 변환**: GUI **리그 생성** 또는 MCP `rig_generate`. 기존 기본 메시는 유지되며 생성된 바인딩과 3-way 병합됩니다.
4. **워크플로 1에 따라 보정 및 내보내기**.

---

## 3. 기존 `.cmo3` 가져오기 및 재편집

1. **`.cmo3` 가져오기**: GUI **파일 → .cmo3 가져오기** 또는 MCP `project_import_cmo3`.
2. **`.psd2live`로 저장**: 분기 히스토리와 모디파이어 스택 활성화.
3. **보강**: 2D 천 시뮬레이션, 타임라인 애니메이션, 텍스처 고화질화 적용.
4. **내보내기**: `.cmo3`로 다시 출력하거나 `moc3`, `p2lrt`, Web, Unity, 영상으로 내보내기.

---

## 4. AI / MCP 협업 루프

```mermaid
flowchart LR
    A["로컬 MCP 연결"] --> B["state 및 매니페스트 읽기"]
    B --> C["view_render 시각 확인"]
    C --> D["dry_run / 원자 편집·배치 커밋"]
    D --> E["재렌더링 검증"]
    E -->|재시도 필요| F["history_checkout 롤백"]
    E -->|통과| G["저장 또는 내보내기"]
```

1. **시작 및 연결**
   - 데스크톱: **설정 → AI / MCP**에서 활성화하고 클라이언트 설정(Claude Code / Codex / JSON / Stdio 프록시) 복사.
   - 헤드리스: `psd2live mcp --port 0 --profile core` 실행 후 stdout의 `endpoint`와 `token` 확인.
2. **읽기 우선**
   - `psd2live://project/current/manifest`와 도움말 리소스(`psd2live://docs/workflows`, `psd2live://docs/errors`) 확인;
   - `project_status`로 최신 `state`를 얻고 모르는 작업은 `workspace_list_operations` / `workspace_get_operation`으로 스키마 조회.
3. **시각 루프 및 원자 커밋**
   - 관련 편집은 `workspace_batch`로 단일 히스토리 노드에 묶고, 큰 변경 전 `dry_run: true`로 검증;
   - `state_conflict` 발생 시 `project_status`로 최신 `state`를 다시 받아 재시도;
   - 시각 변경 후 `view_render`로 확인하고 필요 시 `history_checkout`으로 복원.

---

## 5. 알고리즘 플러그인 개발 및 핫 리로드 루프

1. **호스트 계약 확인**: MCP `plugin_dev(op=contract)`로 `host_api_version`과 JDK/Gradle 환경 점검.
2. **스캐폴드 또는 등록**:
   - Kotlin 관리 빌드: `plugin_dev(op=scaffold)` → `plugin_dev(op=register, mode=managed_build)`;
   - Rust / Python / WASM / 커스텀 빌드: `plugin_dev(op=register, mode=built_package)`.
3. **빌드 및 핫 리로드 순환**: 코드 수정 → `plugin_dev(op=build)`(`CANDIDATE`) → `modifier(op=code_plan)`(`plan_token`) → `modifier(op=code_apply)`(단일 히스토리 노드 원자 전환; GUI는 **코드 업데이트…**).
4. **패키징 및 공유**: `plugin_dev(op=export)` 또는 `python plugin-sdk/pack.py`로 SHA-256 검증 `.zip` 생성.

자세한 내용은 [플러그인 개발 및 핫 리로드](PLUGIN_DEVELOPMENT.md)를 참고하세요.

---

## 6. 메인 앱 기여 루프

1. **아키텍처 및 경계 확인**: [`CONTRIBUTING.md`](../../../CONTRIBUTING.md)와 [개발 가이드](DEVELOPMENT.md)(MIT/GPL 및 `application`/`ui` 경계) 숙지.
2. **구현 및 테스트**: `./gradlew :test --tests "..."` 및 `./gradlew unitTest` 실행; 편집 기능은 실행취소/다시실행 재생·저장 후 재오픈·내보내기 역검증 수행.
3. **4개 언어 동기화**: `Messages{,_zh_CN,_ja,_ko}.properties`, `manual/`, `docs/{zh,en,ja,ko}/` 동기화.
4. **PR 제출**: `type(scope): summary` 커밋 형식과 `.github/PULL_REQUEST_TEMPLATE.md` 체크리스트 준수.

---

관련: [용어집](GLOSSARY.md) · [사용자 가이드](USER_GUIDE.md) · [MCP 저작 가이드](../agent/MCP_AUTHORING.md) · [플러그인 개발 및 핫 리로드](PLUGIN_DEVELOPMENT.md) · [개발 가이드](DEVELOPMENT.md)
