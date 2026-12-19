<!-- lang: zh en ko ja -->
> [中文](../../zh/agent/AGENT_DESIGN.md) · [English](../../en/agent/AGENT_DESIGN.md) · **한국어** · [日本語](../../ja/agent/AGENT_DESIGN.md)

# Agent 설계와 검수

[문서 목록](../README.md) · [MCP 인터페이스](MCP_AUTHORING.md) · [로드맵](../ROADMAP.md)

이 문서는 Agent / MCP 연동의 설계 경계와 검수 방식을 설명합니다. 상세한 인터페이스 계약은 [MCP 인터페이스](MCP_AUTHORING.md)와 서비스 런타임 스키마를 기준으로 합니다.

---

## 1. 역할 분담

| 역할 | 책임 |
| --- | --- |
| **외부 Agent** | 사용자 의도 파악, 대상 객체 선택, 도구 호출 계획 및 결과 관찰(이미지 생성은 호스트 제공) |
| **PSD2Live** | 결정적인 소재, 메시, 파라미터, 모디파이어, 물리, 시뮬레이션 및 분기 히스토리 작업 실행 |
| **모델러** | 아트 스타일 결정, 결과 취사선택 및 최종 검수 |

---

## 2. 핵심 설계 경계

- **통합 명령 채널**: GUI와 MCP는 동일한 애플리케이션 계층 명령(`WorkspaceHost`)을 공유하며, 모두 캡처한 시작 `state` 위에서 후보를 준비하고 CAS로 단일 히스토리 노드를 커밋합니다. 렌더링 스냅샷만 수정하면 재구축이나 다시 열기 시 유실됩니다.
- **안정적인 식별자 참조**: 모든 객체는 결정적 ID로 참조하며 표시 이름으로 식별을 대체하지 않습니다.
- **동시성과 히스토리**: `state`는 낙관적 동시성 제어에 사용됩니다. 히스토리는 추가 전용으로 덮어쓰지 않으며, 이전 노드를 체크아웃해 계속 편집하면 분기가 형성됩니다.
- **저작 포즈 분리**: 미리보기 포즈(`preview_set` / `preview_reset`, 슬라이더 드래그, 자동 키프레임)는 `WorkspacePoseCommands` 보조 CAS를 통해 처리되며 Rig 편집 히스토리를 오염시키지 않습니다.
- **소재, 분할 및 모디파이어 단일 원천**:
  - 소재 라이브러리와 레이어드 가져오기(`material_*`, `layer_place`, `rig_generate`) 및 구버전 소재 정합 세션(`asset_*`)은 모두 애플리케이션 계층 순수 후보 커밋을 거치며 GUI와 상태를 공유합니다.
  - 연결 요소/다각형 분할(`source_split_components` / `source_split_polygon`)과 깊이 가림 분할(`source_split_depth`)은 사전 ID 지정을 지원해 같은 원자적 배치 안에서 새 레이어를 이어서 편집할 수 있습니다.
  - 명시적 모디파이어 스택(`modifier_*`)과 알고리즘 플러그인(`plugin_*` / `plugin_dev_*`) 역시 통합 격리 후보와 CAS 커밋을 거칩니다.
- **엄격한 계약과 오류**: 공개 작업은 모두 레지스트리에 `request`와 `outputSchema`를 선언합니다(백그라운드 작업은 종료 상태 `jobResultSchema` 추가 포함). 전체 도구 세트에서는 `tools/list`에 `outputSchema`를 게시하고, 기본 경량 도구 세트(`core`)에서는 컨텍스트 크기를 줄이기 위해 게시를 생략하되 동일하게 계약 검증을 수행하며 `workspace_get_operation`으로 조회할 수 있습니다. 실패 시에는 구조화된 오류 코드와 충돌 컨텍스트를 반환합니다. 작업 조회 성공이 비즈니스 성공을 의미하지는 않으므로 반드시 종료 상태 `status`를 확인해야 합니다.
- **요약 우선 관찰**: 먼저 `workspace_overview` / `workspace_inspect`로 요약을 조회한 뒤 대상과 페이지네이션으로 확장합니다. 미리보기 렌더링은 고정 캔버스 카메라를 사용하며 원본 소재, 레퍼런스 이미지, 런타임 모델을 명확히 구분합니다.
- **데스크톱 컴패니언 창 경계**: `stage_*`는 `application` 계층의 중립 계약 `WorkspaceStageController`를 통해 데스크톱 계층에 위임되며 UI/Compose 역의존성을 두지 않습니다. 컴패니언 모드는 동일한 `WorkspaceHost`와 `PSD2LiveViewModel`을 공유해 메인 창 없이 상주하며 Dock ID별 단일 모듈 창 팝아웃과 전체 편집기 전환을 지원하고, 순수 헤드리스 서버는 `stage_unavailable`을 반환합니다.

---

## 3. 작업 검수 체크리스트

1. **사전 확인**: 프로젝트 `state`, 대상 객체 ID, 모디파이어 소유권, 의존 레이어를 확인합니다.
2. **시험 실행과 원자적 배치**: 기하 편집은 `workspace_preview_edits`로 먼저 시험 실행하고, 재생성이나 모디파이어 변경이 포함되면 `workspace_preview_regeneration`으로 사전 점검한 뒤 `workspace_apply_edits`로 원자적 커밋합니다.
3. **재생과 영속성**: 수정 후 실행 취소/다시 실행이 정상 동작하고, `.psd2live` 프로젝트를 저장하고 다시 열었을 때 결과가 일치하는지 확인합니다.
4. **시각 및 내보내기 복검**: 다중 포즈 렌더링으로 변형과 가림을 확인합니다. `project_export_target`으로 대상 형식을 내보내고 `<name>.<target>.report.json` 손실 리포트를 점검합니다(`project_export_model` 사용 시 `<name>.psd2live.json` 확인).
