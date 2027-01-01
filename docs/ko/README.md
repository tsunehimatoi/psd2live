<!-- lang: zh en ko ja -->
> [中文](../README.md) · [English](../en/README.md) · **한국어** · [日本語](../ja/README.md)

# 문서 목록

[프로젝트 홈](../../README.ko.md) · [변경 이력](CHANGELOG.md) · [로드맵](ROADMAP.md) · [후원 및 기부](SPONSOR.md)

조작을 익힐 때는 프로그램 내 도움말 페이지의 **튜토리얼**(`F1`)부터 시작하세요. 입문자 코스 18강, Cubism 경험자 코스 13강으로 구성되어 있습니다. 아래 문서는 조작을 복습하거나 핵심 형식과 인터페이스를 찾아볼 때 활용합니다.

## 역할별 시작 가이드

| 역할 | 권장 읽기 경로 |
| --- | --- |
| **입문자 / 첫 PSD** | 앱 내 `F1` 튜토리얼 → [워크플로 가이드](guide/WORKFLOWS.md) → [사용 빠른 안내](guide/USER_GUIDE.md) → [용어집](guide/GLOSSARY.md) |
| **Cubism 사용자** | [용어집](guide/GLOSSARY.md) → [사용 빠른 안내](guide/USER_GUIDE.md) → [프리셋과 모디파이어](guide/MODIFIERS.md) |
| **AI / MCP 사용자·에이전트** | [MCP 저작 가이드](agent/MCP_AUTHORING.md) → [워크플로 가이드](guide/WORKFLOWS.md) → [에이전트 설계](agent/AGENT_DESIGN.md) |
| **플러그인 개발자** | [플러그인 개발 및 핫 리로드](guide/PLUGIN_DEVELOPMENT.md) → [알고리즘 플러그인 프로토콜](spec/ALGORITHM_PLUGIN_PROTOCOL.md) → [알고리즘 플러그인](guide/ALGORITHM_PLUGINS.md) |
| **메인 앱 기여자 / Coding Agent** | [기여 가이드(1분 저장소 지도 포함)](../../.github/CONTRIBUTING.md) → [개발과 명령줄](guide/DEVELOPMENT.md) → [보안 정책](../../.github/SECURITY.md) |

## 디렉터리 구조

`en/`, `ja/`, `ko/`는 `zh/`와 파일이 1:1로 대응합니다. 아래에는 한국어 문서를 기준으로 펼쳐 두었으며, 나머지 세 언어도 같은 경로 구조를 따릅니다.

```text
docs/
├─ README.md            # 중국어 문서 총색인
├─ branding/            # 앱 아이콘 리소스
├─ imgs/                # README 및 그래픽 튜토리얼 스크린샷(WebP)
├─ zh/                  # 中文(원본)
├─ en/                  # English
├─ ja/                  # 日本語
└─ ko/                  # 한국어
   ├─ README.md         # 한국어 문서 목록(이 파일)
   ├─ CHANGELOG.md      # 버전별 변경 이력
   ├─ ROADMAP.md        # 향후 계획
   ├─ SPONSOR.md        # 후원 및 기부
   ├─ guide/            # 사용 안내, 개발 및 빌드 문서
   ├─ spec/             # 형식 명세 및 핵심 아키텍처 계약
   └─ agent/            # MCP 인터페이스 및 Agent 협업 경계
```

## 사용 안내

| 문서 | 내용 |
| --- | --- |
| [변경 이력](CHANGELOG.md) | 각 버전에서 사용자가 체감할 수 있는 변화 |
| [워크플로 가이드](guide/WORKFLOWS.md) | 6가지 핵심 워크플로의 GUI / CLI / MCP 진입점 |
| [용어집](guide/GLOSSARY.md) | 2D 리깅·모디파이어 스택·MCP·플러그인 통합 용어 정의 |
| [사용 빠른 안내](guide/USER_GUIDE.md) | 앱 내 튜토리얼에 대응하는 텍스트판, 주요 단축키, 작업 공간과 텍스처 작업 공간 |
| [캔버스 편집](guide/CANVAS_EDITOR.md) | 모드 메뉴, 변형, 메시 토폴로지, Glue, 가중치, 페인팅 세션 |
| [소재와 Layout](guide/LAYOUT.md) | 소재 라이브러리, 배치 후 생성, 재생성, 시맨틱 태그 |
| [전후 분리 튜토리얼](guide/DEPTH_SPLIT.md) | 옷깃과 목, 머리카락과 어깨 장식의 전후 가림, 복제·접착·지우개 다듬기 |
| [스켈레톤과 포즈](guide/SKELETON.md) | 골격 추론, 바인딩, IK, 프리셋 모션과 베이크 구조 |
| [스윙 생성](guide/SWING.md) | 좌우 / 상하 스윙, 캔버스 핸들, 진자와 베이크 |
| [물리](guide/PHYSICS.md) | 물리 그룹 출처, 진자 캔버스, 입출력, 프리셋과 내보내기 |
| [시뮬레이션과 베이크](guide/SIMULATION.md) | 천 / 머리카락 2D 시뮬레이션, 정점 가중치 그룹, Glue 역할, 캡슐 장애물과 베이크 |
| [시뮬레이션 튜토리얼](guide/SIMULATION_TUTORIAL.md) | 머리카락과 의상 프리셋에서 시작해 고정점 가중치 조정, 재베이크, 내보내기 결과 확인까지 |
| [애니메이션 녹화, 템플릿 및 베이크](guide/ANIMATION.md) | 파라미터 컨트롤러 녹화, 애니메이션 템플릿 리매핑, 물리 베이크와 WAV 오디오 립싱크 베이크 |
| [프리셋과 모디파이어](guide/MODIFIERS.md) | 프리셋과 모디파이어 스택 사용법 |
| [변형 경로(실험적)](guide/DEFORM_PATHS.md) | 경로 생성, 바인딩과 내보내기 방식 |
| [알고리즘 플러그인](guide/ALGORITHM_PLUGINS.md) | 알고리즘 플러그인 설치, 관리와 개발 입문 |

## 빌드와 배포

| 문서 | 내용 |
| --- | --- |
| [개발과 명령줄](guide/DEVELOPMENT.md) | 소스 실행, CLI 옵션, 개발 레시피, 테스트와 패키징, 코드 구조 |
| [플러그인 개발 및 핫 리로드](guide/PLUGIN_DEVELOPMENT.md) | 런타임 선택, 다국어 개발, MCP/GUI 핫 리로드, 패키징 배포 |
| [기여 가이드](../../.github/CONTRIBUTING.md) | 브랜치/커밋 규칙, MIT/GPL 경계, PR 체크리스트, Coding Agent 지도 |
| [보안 정책](../../.github/SECURITY.md) | 취약점 제보, 로컬 MCP 인증 및 플러그인 신뢰 경계 |
| [외부 런타임 및 Host 설정](guide/EXTERNAL_SDK_SETUP.md) | 로컬 `.moc3` 런타임 설정 및 `p2lrt` Host 빌드 옵션 |
| [CI와 릴리스](guide/CI_RELEASE.md) | GitHub Actions 지속적 통합 테스트와 멀티플랫폼 릴리스 절차 |

## 형식과 핵심 계약

| 문서 | 내용 |
| --- | --- |
| [PSD 소재와 명명 규칙](spec/PSD_LAYER_SPEC.md) | 레이어 분리 요구 사항, 레이어 이름표, 좌우와 파츠 차분 |
| [디포머와 파라미터](spec/DEFORMER_AND_PARAMETER_SPEC.md) | 자동 생성 구조, 좌표 규칙, 기본 파라미터 |
| [프로젝트 형식 v3](spec/PROJECT_FORMAT.md) | `.psd2live` 아카이브 구조, v1/v2 마이그레이션, 내장 플러그인, 저장과 검증 |
| [Layout 매니페스트](spec/LAYOUT_MANIFEST.md) | 분리 소재의 JSON / zip 교환 형식 |
| [내보내기 대상](spec/EXPORT_TARGETS.md) | 중립 리그 IR, 각 내보내기 형식과 손실 보고서, 모듈 라이선스 |
| [런타임](spec/RUNTIME.md) | Rust 런타임, `.p2lrt` 형식, 웹 플레이어와 Godot 노드 |
| [`.p2lrt` 2.0 형식](spec/P2LRT_V2.md) | 청크 컨테이너, 핵심 계층과 확장 계층, 진화 규칙 |
| [문서 계층](spec/DOCUMENT_LAYER.md) | 생성기 의존 그래프, 생성 결과 덮어쓰기, 캐시 |
| [Rig 프리셋 아키텍처](spec/RIG_PRESETS.md) | 부위, 기본 알고리즘, 모듈과 레시피 |
| [모디파이어와 수동 편집 공존](spec/MODIFIER_AUTHORING_AND_APPLY.md) | 모디파이어와 수동 편집, 증분 덮어쓰기, 적용 및 기하 평가 계약 |
| [알고리즘 플러그인 프로토콜](spec/ALGORITHM_PLUGIN_PROTOCOL.md) | 외부 알고리즘 플러그인의 패키지 구조, 프로토콜과 보안 제약 |
| [천 시뮬레이션 결 방향](spec/SIM_TEXTURE_DIRECTIONS.md) | 천 시뮬레이션 결 방향 그리기 데이터와 베이크 계약 |

## Agent(MCP)

| 문서 | 내용 |
| --- | --- |
| [MCP 사용 및 인터페이스](agent/MCP_AUTHORING.md) | 연결 방식, 공개 작업, 원자적 일괄 커밋과 미리보기, 호출 예시 |
| [Agent 설계와 검증](agent/AGENT_DESIGN.md) | 역할 분담 경계, 도구 설계 원칙, 작업 검증 절차 |

## 하위 모듈 및 보조 문서

- [예제 소재와 출력](../../examples/readme.md)
- [알고리즘 플러그인 예제](../../extensions/examples/README.md)
- [독립 플러그인 SDK](../../extensions/plugin-sdk/README.md)
- [네이티브 브리지 빌드 스크립트](../../native/README.md)
- [런타임 다국어 및 플랫폼 바인딩](../../runtime/bindings/README.md)
- [Godot 4 런타임 노드](../../runtime/godot/README.md)
- [서드파티 구성 요소 고지](../../THIRD_PARTY_NOTICES.md)

## 유지 관리 규칙

1. **4개 언어 동기화 유지**: `docs/zh/`를 원본으로 삼고 중국어 확정 후 `docs/en/`, `docs/ja/`, `docs/ko/`와 루트의 `README.{en,ja,ko}.md`를 동기화합니다. 모든 페이지 상단에 통일된 4개 언어 전환 막대를 유지합니다.
2. **독자 중심 작성**: 짧은 문장과 명확한 구조로 작성합니다. 사용 안내는 용도, 진입점, 절차, 제한만 다루고, 기술 명세는 현행 아키텍처 경계, 형식 계약, 핵심 불변식만 다룹니다.
3. **개발 로그 기재 금지**: 정식 문서에는 테스트 통과 건수, 단일 PR 검증 보고, 성능 벤치마크, 기기·모델명, commit SHA, 로컬 임시 경로를 적지 않습니다.
4. **소스와 일치 유지**: 튜토리얼 순서는 `InteractiveTutorial.kt`, 단축키는 `ShortcutRegistry.kt`, CLI는 `Main.kt`, MCP 작업은 애플리케이션 계층 작업 정의와 대조합니다.
