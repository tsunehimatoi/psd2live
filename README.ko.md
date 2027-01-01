<!-- lang: en zh ja ko -->
<p align="right"><sub><a href="README.md">English</a> · <a href="README.zh.md">中文</a> · <a href="README.ja.md">日本語</a> · <strong>한국어</strong></sub></p>

# <img src="docs/branding/psd2live.svg" alt="" width="34" align="absmiddle">&nbsp; PSD2Live

**자유 오픈소스 2D 리깅 & 애니메이션 스위트** — 창작자, AI, 개발자를 위한 개방적이고 완전한 기반 역량을 제공합니다. 가벼운 자동 초기 세팅을 곁들여 데스크톱 에디터에서 단독 제작하거나, 헤드리스 엔진으로 Agent 파이프라인에 연결하고 오픈 런타임을 앱 및 렌더링 호스트에 임베드할 수 있으며 Cubism 생태계와 호환됩니다.

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=%EB%A6%B4%EB%A6%AC%EC%8A%A4&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=%EB%8B%A4%EC%9A%B4%EB%A1%9C%EB%93%9C&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=%EB%9D%BC%EC%9D%B4%EC%84%A0%EC%8A%A4&labelColor=1f2937)](#라이선스)<br>
[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20%EB%9F%B0%ED%83%80%EC%9E%84%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20%EB%B7%B0%EC%96%B4%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

[**다운로드**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [빠른 시작](#빠른-시작) &nbsp;·&nbsp; [전체 구성](#전체-구성-및-아키텍처) &nbsp;·&nbsp; [런타임 및 뷰어](#런타임-및-뷰어) &nbsp;·&nbsp; [문서](#문서) &nbsp;·&nbsp; [변경 이력](docs/ko/CHANGELOG.md) &nbsp;·&nbsp; [Discussions](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live 데스크톱 편집기: 실시간 캔버스 및 마스크 관계 미리보기, 썸네일이 포함된 계층 트리, 비파괴 모디파이어 스택, 2D 파라미터 패널" width="100%">

| 대상 | 권장 진입점 | 바로가기 |
| --- | --- | --- |
| **창작자** | `p2l-desktop`으로 2D 리깅, 천 시뮬레이션, 로직 그래프, 애니메이션을 다듬고 필요 시 가벼운 자동 초기 세팅 보조 활용 | [다운로드](#다운로드) · [빠른 시작](#빠른-시작) · [데스크톱 편집기](#데스크톱-편집기) · [기능 데모](#기능-데모-및-일치성-검증) |
| **앱 · 엔진 개발자** | MIT 라이선스 `p2l-runtime` 임베드, `p2l-player`로 모델 확인, 또는 중립 `RigIR`에서 다중 대상 컴파일 | [전체 구성](#전체-구성-및-아키텍처) · [런타임 및 뷰어](#런타임-및-뷰어) · [가져오기 및 내보내기](#가져오기-및-내보내기) · [바인딩](runtime/bindings/README.ko.md) |
| **AI · 배치 자동화** | `p2l-cli`, `p2l-mcp` 또는 `p2l companion`으로 헤드리스 코어 엔진과 롤백 가능한 편집 히스토리 구동 | [헤드리스 엔진 및 Agent](#헤드리스-엔진-및-agent) · [**README4AGENT.md**](README4AGENT.md) |
| **플러그인 개발 · 기여** | `plugin-sdk` 기반 알고리즘/모디파이어 플러그인 작성, 외부 이미지 파이프라인 연결 또는 소스 빌드 | [모디파이어 및 플러그인](#모디파이어-및-플러그인) · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [소스에서 빌드](#소스에서-빌드) |

---

## 전체 구성 및 아키텍처

PSD2Live는 헤드리스 편집 코어와 중립 리그 IR(`RigIR`)을 기반으로 데스크톱 창작, CLI 및 Agent 자동화, 런타임 임베드, 일상 모델 프리뷰를 위한 독립 구성 요소로 나뉘어 있으며 필요에 따라 강결합 없이 조합해 사용할 수 있습니다.

- **헤드리스 코어와 공유 프런트엔드**: 단일 권위 픽셀·씬·아틀라스 상태(`AssetPool` / `SceneState` / `AtlasSpec`), 비파괴 모디파이어, 분기형 Merkle 히스토리는 모두 `Editor Core` 내에서 직접 관리되며 구버전 프로젝트는 진입 시점에 명시적으로 일괄 마이그레이션됩니다. `p2l-desktop`(트레이 상주 `p2l companion` 포함), `p2l-cli`, `p2l-mcp`가 동일한 작업 인터페이스를 공유합니다.
- **중립 중간 표현 (`RigIR`)**: 수동 편집과 모디파이어 계산 결과는 먼저 `RigIR`(`format-model` / `format-compile`, MIT)로 컴파일되어 부모-자식 로컬 좌표 공간(캔버스, 워프 격자, 회전 로컬 좌표계), 다차원 희소 키폼 그리드, 합성 트리 및 확장 원시 객체를 통합한 뒤 각 대상 모듈을 통해 `.p2lrt`, Cubism 포맷 또는 이미지/비디오로 손실 리포트와 함께 출력됩니다.
- **공유 평가 및 런타임 (`p2l-runtime`)**: 독립 순수 Rust 라이브러리(MIT)로서 파라미터 평가, 물리, 인터랙션, 다중 백엔드 렌더링을 담당하며 C 인터페이스를 통해 외부 호스트와 `p2l-player`에 임베드됩니다. 편집기 자체도 `:format-eval`을 통해 같은 라이브러리를 호출하여 캔버스 평가, 실시간 프리뷰, 오프라인 베이킹을 수행합니다.

```mermaid
flowchart LR
    subgraph ENTRY["프런트엔드 및 인터페이스"]
        GUI["p2l-desktop (데스크톱 편집기 · companion)"]
        CLI["p2l-cli (배치 · server · call)"]
        MCP["p2l-mcp (HTTP / Stdio)"]
    end

    subgraph CORE["헤드리스 코어 엔진"]
        PIPE["편집기 Core (통합 소재 · 씬 · 아틀라스 · 히스토리)"]
        MOD["모디파이어 스택 (내장 알고리즘 · plugin-sdk · 브리지)"]
        PIPE <--> MOD
    end

    subgraph IR["중립 IR 및 컴파일 (MIT)"]
        RIGIR["RigIR → 대상 컴파일 / 베이크 + 손실 리포트"]
    end

    subgraph RT["p2l-runtime (MIT · Rust)"]
        EVAL["평가 · 물리 · 인터랙션"]
        RENDER["렌더 백엔드 · C API · 선택형 Host"]
        EVAL --> RENDER
    end

    subgraph OUT["런타임 · 뷰어 · 다중 출력"]
        PLR["p2l-player (독립 경량 뷰어)"]
        APP["자체 앱 · 게임 엔진 · Web"]
        CUB[".cmo3 / .can3 / .moc3 / VTS"]
        MEDIA["프레임 시퀀스 · 비디오 · 레이어 PSD"]
    end

    GUI <--> PIPE
    CLI <--> PIPE
    MCP <--> PIPE
    PIPE --> RIGIR
    RIGIR -->|".p2lrt"| EVAL
    RIGIR --> CUB
    RIGIR --> MEDIA
    RENDER --> PLR
    RENDER --> APP
    EVAL -.->|":format-eval 캔버스 및 프리뷰"| GUI
    CUB -.->|"가져오기 / 선택형 Host"| PIPE
```

| 구성 요소 | 위치 및 역할 | 위치 / 진입점 | 라이선스 |
| --- | --- | --- | --- |
| **편집기 Core** | 헤드리스 코어: 통합 소재/씬/아틀라스 권위 상태, 변형 원시 객체, 구버전 마이그레이션 및 분기 히스토리 관리 | `src/.../{document,rig,core,project,migration,history,application}` | GPL-3.0 |
| **중립 IR 및 컴파일 계층** | `RigIR` 모델, 평가 브리지 및 구조화 손실 리포트를 포함한 다중 대상 내보내기 프레임워크 | `format-model` · `format-compile` · `format-eval` · `targets/*` | MIT (`targets/{cubism,psd}` 코드는 GPL-3.0; Cubism 포맷 관련 사용 시 [제3자 안내](#제3자-포맷-및-구성-요소-안내-notice) 별도 준수 필요) |
| **모디파이어 및 플러그인** | 비파괴 모디파이어 스택, 내장 알고리즘 모듈 및 다국어 플러그인 SDK / 외부 브리지 | `core/modifier` · `algorithms/*` · [`extensions/plugin-sdk/`](extensions/plugin-sdk/) · [`bridges/`](extensions/comfyui-bridge/README.md) | MIT (SDK/API) / GPL-3.0 |
| **`p2l-desktop`** | 모듈형 데스크톱 2D 리깅 & 애니메이션 편집기; `p2l companion` 트레이 단일 패널 팝아웃 지원 | `p2l` / `p2l-desktop` / `p2l companion` | GPL-3.0 |
| **`p2l-cli`** | 헤드리스 CLI 엔진: 데몬(`server`), 파라미터 호출(`call`), 오프라인 매뉴얼(`help`), 일괄 내보내기 | `p2l` / `p2l-cli` | GPL-3.0 |
| **`p2l-mcp`** | AI Agent용 로컬 MCP 계층. 데스크톱과 동일한 작업 계약 및 원자적 커밋 공유 | `p2l mcp` / `p2l-mcp` ([README4AGENT](README4AGENT.md)) | GPL-3.0 |
| **`p2l-runtime`** | 독립 순수 Rust 임베디드 런타임: `.p2lrt` 읽기, 평가, 물리, 인터랙션, 렌더 백엔드 및 C API | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | `p2l-runtime` 기반 독립 경량 크로스 플랫폼 모델 뷰어(JVM 불필요) | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |

---

## 데스크톱 편집기

단독으로 완결된 2D 리깅 및 애니메이션 워크벤치(진입점 `p2l` / `p2l-desktop`)로서 캔버스, 계층 트리, 유선형 메시, 텍스처 예산, 모디파이어 스택, 레이어 테이블, 파라미터 패널, 소재 라이브러리, 모션 및 표정, 진자 물리, 텍스처 아틀라스, 천 시뮬레이션, 로그, 로직 그래프, 타임라인을 자유롭게 도킹하거나 독립 창으로 분리할 수 있는 22개 모듈로 구성했습니다.

<div align="center">
<img src="docs/imgs/readme/editor-modules-exploded.webp" alt="PSD2Live 데스크톱 편집기 16개 핵심 실기 패널: 워크스페이스 사이드바, 계층 트리, 유선형 메시, 텍스처 예산, 기본 리깅 캔버스, 모디파이어 스택, 레이어 테이블, 파라미터 슬라이더, 소재 라이브러리, 애니메이션, 진자 물리, 텍스처 아틀라스, 천 시뮬레이션, 로그, 로직 노드 그래프, 멀티트랙 타임라인" width="960">
</div>

- **소재 가져오기 및 내장 페인팅**: 빈 캔버스, 단일/다중 이미지, SVG, 레이어 PSD 또는 `.cmo3`에서 시작 가능하며 언제든 새 파츠와 포즈 참고 이미지를 드래그해 추가하고 내장 브러시, 선택 영역, 외곽선, 텍스처 보정을 사용할 수 있습니다.
- **포괄적인 변형 및 애니메이션 도구**: 메시 토폴로지 편집과 베지어 분할, 소프트 선택 및 변형 브러시, 워프/회전 디포머, 다차원 파라미터 및 블렌드 셰이프, 정/역마스크 및 전후 깊이 분할, 진자 물리, 네이티브 본 및 변형 영향, 천 시뮬레이션, 멀티트랙 커브/립싱크 베이크를 지원합니다.
- **효율적인 캔버스 조작**: 객체/요소 포커스, 방사형 파이 메뉴, 사용자 지정 단축키, 이미지 일괄 교체 및 `F1` 내장 대화형 튜토리얼을 제공합니다.
- **동일 런타임 네이티브 GPU 프리뷰**: 편집 캔버스와 프리뷰 뷰포트는 `p2l-runtime` 네이티브 GPU 백엔드가 통합 렌더링하며 로컬에 준비한 공식 런타임 라이브러리와의 동시 화면 비교도 지원합니다.

---

## 모디파이어 및 플러그인

- **비파괴 모디파이어와 수동 작업 공존**: 유선형 메시, 자동 초기 세팅, 스윙 생성, 천 시뮬레이션이 모두 모디파이어 노드로 실행되며 생성 결과 위에서 정점을 직접 수동 수정할 수 있고(파라미터 재조정 후에도 수동 수정 유지) 마무리 시 「클린 적용」으로 일반 디포머와 키폼으로 확정할 수 있습니다.
- **다국어 플러그인 확장**: 내장 알고리즘과 외부 플러그인이 동일한 공개 계약을 사용하며 [`extensions/plugin-sdk/`](extensions/plugin-sdk/)(Rust / Python / JVM / WebAssembly) 또는 독립 프로세스로 커스텀 리깅, 기하, 물리, 파이프라인 플러그인([ComfyUI 브리지](extensions/comfyui-bridge/README.md) 포함)을 작성할 수 있습니다.
- **미신뢰 코드 격리**: 내장 플러그인이 포함된 외부 프로젝트를 열 때 기본적으로 저장된 정적 결과만 표시하며 신뢰되지 않은 플러그인 코드를 자동 실행하지 않습니다.

---

## 헤드리스 엔진 및 Agent

데스크톱, 컴패니언, 헤드리스 3가지 실행 형태는 동일한 프로젝트 명령, 파라미터 검증, 롤백 히스토리를 공유합니다.

| 실행 형태 | 적합한 시나리오 | 연동 방식 |
| --- | --- | --- |
| **데스크톱 협업 (`p2l-desktop`)** | 창작자가 화면을 보며 수정하고 외부 스크립트나 AI와 실시간 캔버스 공유 | 기본 로컬 MCP 대기; **설정 → MCP**에서 설정 복사 |
| **데스크톱 컴패니언 (`p2l companion`)** | 자동화 주도 흐름에서 필요할 때만 프리뷰나 단일 편집 패널 팝아웃 | 트레이 상주; 단일 패널 호출 및 원클릭 주 창 확장 지원 |
| **순수 헤드리스 (`p2l-cli` / `p2l-mcp`)** | 서버, CI, 컨테이너 및 자동화 빌드 파이프라인 | 독립 헤드리스 패키지 또는 크로스 플랫폼 JAR(소프트웨어 렌더링 및 네이티브 Stdio 지원) |

```bash
p2l server start --daemon                      # 백그라운드 헤드리스 인스턴스 시작
p2l call project_open --path ./model.psd2live  # 프로젝트 열기
p2l call workspace_overview                    # 계층 및 파라미터 구조 확인
p2l help search modifier                       # 작업 스키마 및 내장 매뉴얼 오프라인 검색
p2l export model.psd2live --target p2lrt       # 대상 포맷 내보내기 + 손실 리포트 출력
p2l-mcp stdio                                  # 네이티브 Stdio MCP 서비스 시작
```

> PSD2Live는 결정론적이고 사전 검증(Dry-run)과 롤백이 가능한 기반 편집·컴파일 기능만 제공하며 **모델링 Skill, 미적 판단 전략 또는 이미지 생성 모델은 내장하지 않습니다**. 배포판 선택, 다중 프로세스 관리, 컴패니언 팝아웃 규약은 [**README4AGENT.md**](README4AGENT.md)를 참고하세요.

---

## 런타임 및 뷰어

[![p2l-runtime](https://img.shields.io/github/v/release/tsunehimatoi/p2l-runtime?style=flat-square&logo=rust&logoColor=white&label=p2l-runtime%20%C2%B7%20%EB%9F%B0%ED%83%80%EC%9E%84%20%28MIT%29&labelColor=1f2937&color=ea580c)](https://github.com/tsunehimatoi/p2l-runtime)
[![p2l-player](https://img.shields.io/github/v/release/tsunehimatoi/p2l-player?style=flat-square&logo=github&logoColor=white&label=p2l-player%20%C2%B7%20%EB%B7%B0%EC%96%B4%20%28MIT%29&labelColor=1f2937&color=7c3aed)](https://github.com/tsunehimatoi/p2l-player)

런타임 체계는 컨테이너 포맷, 코어 평가/렌더링 라이브러리, 선택형 제3자 호환 계층, 독립 뷰어, 엔진 바인딩의 독립된 계층으로 나뉩니다(모두 MIT 라이선스이며 모델 구동에 편집기가 필요하지 않음):

| 계층 | 역할 및 위치 | 라이선스 및 경계 |
| --- | --- | --- |
| **`.p2lrt` 모델 컨테이너** | 컴파일된 바이너리 배포 포맷: 코어 변형 계층 외에 네이티브 본 스키닝, 실시간 천 충돌, 로직 그래프, 동적 서피스가 선택형 확장으로 단일 파일에 공존 | 개방형 포맷 규격으로 편집 프로젝트 상태 미포함(편집은 `.psd2live`로 저장) |
| **`p2l-runtime` 코어 라이브러리** | [`runtime/`](runtime/)의 순수 Rust 라이브러리 및 통합 C ABI 1.9([`p2l_runtime.h`](runtime/include/p2l_runtime.h)), 순수 2D 레이어 메시 씬에 집중(Skiko·편집기 오버레이 훅 미포함): 평가, 물리, 실시간 천, 히트 테스트, 로직 그래프 구현과 함께 세분화된 Cargo 피처(`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`, 기본 `["host-allocator", "gpu-all"]`, `strip = "symbols"`)로 선택 가능한 Direct3D 12/11, Metal(macOS/iOS), OpenGL 3.3 / ES 3.0(`p2l_gpu_target_gl_framebuffer`), Vulkan 1.1+ 및 CPU 소프트웨어 래스터라이저 내장; 평가 지오메트리만 자체 렌더러로 전달 가능 | MIT, 기본 빌드 시 외부 독점 SDK 의존성 제로; 전체(`gpu-all`) 및 경량 `-lite` 데스크톱 C/C++ SDK, Android, iOS, Web, 경량 Godot(`default-features = false`), Unity 사전 빌드 패키지를 [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)에서 배포 |
| **선택형 `.moc3` Host 계층** | 선택형 컴파일 기능(기본 비활성): 사용자가 직접 확보한 공식 `Live2DCubismCore`와 결합 시 데스크톱, 모바일, 웹에서 동일한 인터페이스로 `.p2lrt`와 `.moc3` 로드 가능 | MIT 클린룸 어댑터; 공식 SDK 미배포, `.moc3` 로드 시 [제3자 안내](#제3자-포맷-및-구성-요소-안내-notice) 준수 필요 |
| **`p2l-player` 독립 뷰어** | 독립 저장소 [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player): `p2l-runtime` 기반 순수 Rust 경량 크로스 플랫폼 뷰어(JVM 불필요)로 `.p2lrt`와 Cubism 모델, 투명 데스크톱, 항상 위 고정, 파라미터 슬라이더, 모션 재생을 지원하며 `p2l-desktop`과 일관된 시각 스타일 제공 | MIT, 일상 프리뷰 / 파라미터 조절 / 애니메이션 재생에 집중 |
| **언어 바인딩 및 엔진 연동** | C / C++, Web(WebAssembly + WebGL), Godot `P2LCharacter` 노드([`runtime/godot/`](runtime/godot/)), C# / .NET 및 모바일 네이티브 바인딩 | MIT, 자세한 내용은 [다국어 바인딩](runtime/bindings/README.ko.md) 참고 |

<details>
<summary><b>플랫폼 및 GPU 백엔드 호환성 매트릭스 (C ABI 1.9)</b> (<code>●</code> 실기+CI · <code>◐</code> 실기 · <code>◇</code> CI · <code>~</code> 이론 호환 · <code>—</code> 미지원)</summary>

<br>

| 백엔드 | Windows | Linux | macOS | Android | iOS | HarmonyOS NEXT | Web |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Direct3D 12** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Direct3D 11** | ●<sup>1</sup> | — | — | — | — | — | — |
| **Metal** | — | — | ◇<sup>3</sup> | — | ~<sup>5</sup> | — | — |
| **OpenGL 3.3 / ES 3.0** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ◐<sup>6</sup> |
| **Vulkan 1.1+** | ◐<sup>1</sup> | ●<sup>2</sup> | ~<sup>3,7</sup> | ◐<sup>4</sup> | ~<sup>5,7</sup> | ~<sup>5</sup> | — |
| **소프트웨어** *(`p2l_render` / SW GPU)* | ●<sup>1</sup> | ●<sup>2</sup> | ◇<sup>3</sup> | ◐<sup>4</sup> | ~<sup>5</sup> | ~<sup>5</sup> | ~<sup>6</sup> |

> **범례:** `●` 실기 + CI 검증 · `◐` 실기 검증(CI 빌드 확인) · `◇` CI 검증 · `~` 이론 호환(구현·컴파일 가능, 실기 검증 대기) · `—` 미지원 / 비호환.
>
> <sup>1</sup> **Windows**: 외장·내장 GPU 환경에서 실기 검증; CI에서도 WARP 기반 D3D12 / D3D11 및 소프트웨어 렌더링을 자동 검증.  
> <sup>2</sup> **Linux**: 외장 GPU 환경에서 실기 검증; CI에서는 x86_64·ARM64에서 Xvfb(Mesa llvmpipe)와 Mesa Lavapipe로 자동 검증.  
> <sup>3</sup> **macOS**: CI의 Apple Silicon(Metal API Validation 활성) 및 Intel 러너에서 Metal과 소프트웨어 렌더링을 자동 검증; macOS OpenGL은 OS 지원 중단 예정이므로 Metal 권장.  
> <sup>4</sup> **Android**: `arm64-v8a` 실기 검증(선택형 `cubism-host` 동적 로드 포함); 릴리스 CI에서 `arm64-v8a`·`armeabi-v7a`·`x86_64` 크로스 컴파일.  
> <sup>5</sup> **iOS · HarmonyOS NEXT**: iOS는 릴리스 CI에서 `P2lRuntime.xcframework`(기기 + 시뮬레이터)를 크로스 컴파일; HarmonyOS NEXT는 GLES 3.0 / Vulkan / 소프트웨어 및 선택형 Host 경로 구현 완료(둘 다 실기 검증 대기).  
> <sup>6</sup> **Web**: 실제 브라우저에서 `p2l.js`(WebGL) + `p2l_runtime.wasm` 재생 검증(CI에서 WASM32 빌드 확인). 네이티브 `p2l_gpu_*`는 WASM32 미적용, CPU `p2l_render`는 WASM32에서 컴파일·내보내기됨.  
> <sup>7</sup> **MoltenVK**: macOS / iOS의 Vulkan은 MoltenVK 경로 사용(`libMoltenVK.dylib` / `libvulkan.1.dylib` 또는 호스트 제공 `vkGetInstanceProcAddr`).

자세한 명세는 [런타임 명세](docs/ko/spec/RUNTIME.md#플랫폼-및-gpu-백엔드-호환성-매트릭스abi-19)를 참고하세요.

</details>

---

## 가져오기 및 내보내기

일상 반복 작업은 `.psd2live`(또는 `.p2l`) 프로젝트로 저장하세요. 모든 내보내기는 `RigIR`을 거쳐 컴파일되며 출력물 옆에 `<이름>.<대상>.report.json` 손실 리포트를 생성합니다. Cubism 포맷은 `Ctrl+G`, 나머지 대상은 **파일 → 내보내기** 또는 `p2l export`에서 호출합니다.

| 대상 | 출력 내용 |
| --- | --- |
| **자체 앱 / 엔진 / 웹** | `.p2lrt` 런타임 모델 번들 또는 바로 열어 배포할 수 있는 독립 WebGL 플레이어 페이지 |
| **Cubism Editor** | `.cmo3` 프로젝트(모션 포함 시 동반 `.can3` 포함); 기존 `.cmo3` 직접 열기도 지원 |
| **Cubism 런타임 / VTube Studio** | `.moc3` + `.model3.json` 파일 세트; VTube Studio 대상은 `.vtube.json` 매핑과 단축키 자동 생성 |
| **이미지 · 비디오 · 레이어 PSD** | PNG 시퀀스, 스프라이트 시트, GIF; FFmpeg 기반 WebM / MOV / MP4 / APNG / WebP; 지정 포즈 또는 원본 레이어 기준 PSD |

`.moc3` / `.cmo3` 내보내기 시 보존 방식에 따라 3단계로 나뉩니다(하위 변환 및 제외 항목은 손실 리포트에 기록되며 전체 지원 매트릭스는 [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md) 및 하단 [제3자 안내](#제3자-포맷-및-구성-요소-안내-notice) 참고):

| 등급 | 의미 | 포함 기능 |
| :---: | --- | --- |
| **무손실** | 대상 포맷이 네이티브 지원하거나 편집 시점에만 작용 | 메시, 워프/회전 디포머, 파라미터, 블렌드 셰이프, 마스크, 진자 물리, 모션; 페인팅, 분할 및 확정된 모디파이어 |
| **베이크** | 내보내기 시 샘플링하여 표준 키폼, 파라미터 또는 진자로 자동 변환 | 네이티브 본 및 변형 영향, 천/머리카락 시뮬레이션, 스윙 생성, 변형 패스, 기하 모디파이어, 자동 그림자 |
| **런타임 전용** | 정적 베이크 불가; `.p2lrt` / `p2l-runtime`, `p2l-player`, Web, Godot에서 동작 | 가림 깊이 히트 테스트, 모델 내 로직 그래프 및 상태 머신, 실시간 천 소프트 그랩 및 충돌, 동적 외부 텍스처 서피스 |

---

## 기능 데모 및 일치성 검증

> [!NOTE]
> 아래 캐릭터 예제와 인터랙션 시연은 수동 리터칭 없이 자동 파이프라인만으로 직접 생성한 샘플로 파이프라인과 런타임 동작을 보여주기 위한 것입니다. 실제 제작에서는 작업자의 개입과 정밀한 다듬기가 완성품 품질을 결정하는 핵심 단계이며 데모가 모델 품질의 상한선을 의미하지는 않습니다. 아래 항목을 클릭해 펼쳐 보세요:

<details>
<summary><b>데스크톱 편집기 전용 워크스페이스</b> (애니메이션 타임라인 · 로직 노드 그래프 · 텍스처 예산)</summary>

<br>

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="애니메이션 워크스페이스: 멀티트랙 키프레임 도프 시트, 커브 및 실시간 프리뷰"><br><sub><b>애니메이션 및 타임라인</b>: 멀티트랙 도프 시트, 커브 녹화, 오디오 립싱크 베이크</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="로직 노드 그래프 편집기, 상태 머신 및 본 오버레이"><br><sub><b>로직 그래프 및 상태 머신</b>: 이중 노드/스크립트 모드, 런타임 실행용 컴파일</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="텍스처 워크스페이스: 아틀라스 배치 및 메모리 예산 패널"><br><sub><b>텍스처 아틀라스 및 예산</b>: 다중 페이지 배치, 레이어별 픽셀 밀도 및 VRAM 추정</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>p2l-runtime 실시간 인터랙션 · 멀티 플랫폼 임베딩 · 18종 블렌드 합성</b> (동적 서피스 · 천 잡기 · Web / Godot)</summary>

<br>

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime 종합 데모: 동적 외부 텍스처 서피스, 실시간 천 당기기 및 충돌, 픽셀 히트 테스트, 내장 로직 그래프" width="310"></td>
<td width="58%" valign="top">

- **동적 외부 텍스처 서피스**: 외부 프레임 스트림을 모델 파츠에 직접 투영하여 변형, 블렌드 모드, 마스크 클리핑, UV 클릭 역전달 지원(모델 내 클릭 가능한 화면이나 눈동자 반사 등).
- **실시간 천 및 충돌 인터랙션**: 런타임 실시간 천 풀이로 직접 잡아당기는 반동과 콜라이더 관통 방지를 지원.
- **정밀 피킹 및 내장 로직**: 픽셀 단위 알파 가림 히트 테스트를 내장 로직 그래프와 상태 머신에 직결하여 표정, 립싱크, 상태 전환 구동.
- **순수 Rust / WASM 단일 파이프라인**: 단일 경로에서 평가, 인터랙션, 합성 렌더링을 완료하여 외부 DOM 오버레이나 추가 리드백 오버헤드 불필요.

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="브라우저에서 샘플 캐릭터를 재생하는 웹 플레이어"><br><sub>Web (WebAssembly + WebGL)</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot의 P2LCharacter 노드"><br><sub>Godot 노드 (GDExtension)</sub></td>
</tr>
</table>

![18종 색상 블렌드 모드, 정/역마스크, 오프스크린 격리 그룹 및 알파 합성의 호스트 간 일치성 비교](docs/imgs/readme/runtime-blend.webp)

</details>

<details>
<summary><b>평가 및 포맷 간 일치성 검증 지표</b> (정점 · 불투명도 · 렌더링 순서 · 색상 · 물리 · RGBA 합성)</summary>

<br>

편집기 CPU 평가기, `RigIR` 평가기, Rust `p2l-runtime`(`.p2lrt` 다중 인코딩 변형, 프로젝트/`.moc3` 왕복 및 선택형 Host 경로 포함)에 대해 정지 포즈, 파라미터 극값, 무작위 비키폼(Off-keyform) 조합 포즈 및 연속 물리 스텝에서 아래 지표를 검증합니다.

| 지표 | 검증 범위 | 정밀도 및 일치성 |
| --- | --- | --- |
| **정점 좌표 (`VtxNorm` / `VtxPx`)** | 다단계 Warp / Rotation 교차 중첩, 희소 키폼 그리드, 블렌드 셰이프 및 제한 곡선, 격자 외삽, 네이티브 본 키의 무작위 비키폼 포즈 정점 위치 | 일반 캔버스 내 포즈 `< 0.01 px`(정규화 오차 `≤ 10⁻⁵` 수준; 일치성 임계값 `≤ 0.02 px` 또는 단정밀도 `f32` 파라미터 미세 섭동 경계) |
| **불투명도 (`Opacity`)** | 일반 디포머 비클램프 누적 곱셈, 블렌드 셰이프 국소 `[0, 1]` 선행 클램프, 파츠 키 범위 게이팅 및 최종 메시 출력 | `< 1 × 10⁻⁴`(동일 정밀도 평가기 간 `≤ 10⁻⁶`) |
| **그리기 값 및 렌더링 순서 (`DrawOrder` / `RenderOrder`)** | 동적 그리기 순서 보간, 블렌드 셰이프 개별 내림(`floor(v + 0.001)`), 동점 시 트리 순서 유지 및 불투명도 0 격리 그룹 컬링 | 그리기 값 오차 `< 1 × 10⁻³`; 실제 렌더링 시퀀스 일치(`1 ULP` 부동소수점 경계 동점 제외) |
| **곱하기 및 스크린 색상 (`Color`)** | 디포머, 파츠, 메시의 곱하기 / 스크린 색상 보간 및 단계별 합성 | `< 1 × 10⁻⁴` |
| **물리 및 동적 스텝 (`Physics` / `Sim`)** | 고정 및 지터 프레임 간격에서의 다단 진자 체인 연속 적분; 실시간 천 솔버 연속 궤적 | 진자 출력 프레임당 편차 `≤ 2 × 10⁻⁵`; 단독 천 솔버 좌표 비트 단위 일치(`0`) |
| **프리멀티플라이드 RGBA 합성 및 인코딩 (`RGBA`)** | D3D12 / D3D11 / Metal / Vulkan / OpenGL·ES / 소프트웨어 백엔드의 18종 색상 블렌드 × 알파 블렌드, 정/역마스크, 백페이스 컬링, 중첩 격리 그룹 래스터화; 비압축 / deflate / zstd 컨테이너 디코딩 | GPU와 기준 소프트웨어 래스터라이저 픽셀 단위 정렬; 모든 컨테이너 인코딩 로드 후 구조 및 평가값 비트 단위 일치 |

검증 도구: `RuntimeConformanceTool`, `p2lrt-conformance`, `P2lrtFullFeaturePipelineTest`, `FullPipelineFeatureMatrixTest`, `full_feature_gpu_conformance`, `multi_gpu_backend_conformance`, `CubismParityTool` (명세는 [런타임](docs/ko/spec/RUNTIME.md) 및 [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md) 참고).

</details>

<details>
<summary><b>물리 및 2D 천 시뮬레이션</b> (베이크 내보내기 vs. .p2lrt 실시간 풀이)</summary>

<br>

메시 위에 고정점 웨이트와 공간 충돌 영역을 직접 그려 머리카락, 치마, 소매, 리본의 자연스러운 지연과 반동을 구동합니다. Cubism 내보내기 시 표준 키폼과 진자 체인으로 베이크되며 `.p2lrt`에서는 `p2l-runtime`이 실시간 풀이합니다.

![2D 천 및 머리카락 시뮬레이션 비교 (위→아래: tml / ds, 좌→우: 끔 / Cubism 베이크 내보내기 / .p2lrt 실시간 물리 / 정점 고정 웨이트 맵)](docs/imgs/readme/sim-strip.webp)

</details>

<details>
<summary><b>선택 보조: 적응형 유선형 메시</b> (저폴리곤 윤곽 밀착 및 골격/엣지 밴드 밀도 사전 조절)</summary>

<br>

유선형 토폴로지 엔진이 어두운 주름 중심선, 호모토피 골격, 무절단 외곽 포락선을 결합해 낮은 폴리곤 수와 복잡한 윤곽 밀착을 함께 달성하며 가져오기 단계와 캔버스에서 레이어별 골격 예산과 다중 윤곽 보호 밴드를 조절할 수 있습니다.

![대표 캐릭터 파츠의 적응형 유선형 메시 토폴로지 예시](docs/imgs/readme/mesh-showcase.webp)

![분리된 골격 예산(50% / 100% / 200%) 및 다중 윤곽 보호 밴드(1 / 2 / 3겹) 비교](docs/imgs/readme/mesh-budgets.webp)

</details>

<details>
<summary><b>선택 보조: 가벼운 자동 초기 세팅</b> (빠른 초기 프레임워크 생성 및 재조정 후 수동 편집 보존)</summary>

<br>

기초 틀을 빠르게 잡고 싶을 때 레이어 PSD(한/중/영/일 레이어명 자동 인식)를 가져오면 적응형 메시, 표준 고개 9축 회전, 이목구비 파라미터, 자동 그림자, 기본 모션과 물리를 생성하며 이후 더한 수동 다듬기는 파라미터 재조정 후에도 그대로 유지됩니다.

![머리 파라미터 공간 9방향 초기 포즈 시연](docs/imgs/readme/rig-head.webp)

![이목구비 기본 표정 파라미터 초기 변형 시연](docs/imgs/readme/rig-face.webp)

</details>

---

## 다운로드

[Releases](https://github.com/tsunehimatoi/psd2live/releases/latest)에서 최신 버전을 다운로드할 수 있으며 변경 내역은 [변경 이력](docs/ko/CHANGELOG.md)을 참고하세요.

| 플랫폼 | 패키지 | 비고 |
| --- | --- | --- |
| Windows (x64 / ARM64) | 설치형 EXE, 포터블 ZIP, 헤드리스 포터블 ZIP | JRE 및 네이티브 `p2l-runtime` 내장; 설치 프로그램에서 `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp`의 `PATH` 등록 선택 가능; 비디오 내보내기는 시스템 FFmpeg 자동 감지 또는 설정 / `p2l ffmpeg`에서 설치 |
| Linux (x86_64 / arm64) | Deb, tar.gz, 헤드리스 포터블 tar.gz | JRE 및 네이티브 `p2l-runtime` 내장, X11 및 네이티브 Wayland 지원 |
| macOS (ARM64 / x86_64) | DMG, 헤드리스 포터블 tar.gz | JRE 및 네이티브 `p2l-runtime` 내장; 미공증 빌드의 첫 실행 시 Finder에서 우클릭 후 열기 실행 |
| 크로스 플랫폼 헤드리스 | `PSD2Live-*-headless.jar` | 로컬 Java 25 환경 필요; 서버, CI 및 Agent 파이프라인용 |
| 독립 런타임 (`p2l-runtime`) | C/C++ SDK (전체 & `-lite`), Android NDK, iOS XCFramework, Web/WASM, Godot 4, Unity UPM | MIT 라이선스로 [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest)에서 별도 배포(표준 `.p2lrt` 및 `-cubism-host` 변형 제공) |

<details>
<summary>업그레이드 및 제거 안내</summary>

- **업그레이드**: 기존 디렉터리에 덮어써 설치하면 이전 설정과 데이터가 자동 이전됩니다.
- **제거**: 기본적으로 사용자 설정과 프로젝트 파일을 유지하며 필요 시 앱 데이터 삭제를 선택할 수 있습니다.

</details>

## 빠른 시작

1. **출발점 선택**: 시작 화면에서 **빈 캔버스로 시작**해 소재를 자유롭게 조립하거나 `.psd2live` / `.p2l` / `.cmo3` / 레이어 `.psd`를 **열기**합니다(체험 예제는 [TML 샘플 ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip)을 받아 `tml/psd-input/tml.psd`를 사용할 수 있습니다).
2. **가이드 설정**: PSD 가져오기 시 수동 모델링 또는 가벼운 자동 초기 세팅을 고르고 마법사에서 분할, 부위 태그, 메시 밀도를 미리 조정합니다.
3. **프리뷰 및 다듬기**: 프리뷰 화면에서 모션·물리·인터랙션을 확인하고 편집 캔버스로 돌아와 메시, 웨이트, 모디파이어, 디포머를 세밀하게 다듬습니다.
4. **저장 및 내보내기**: `Ctrl+S`로 저장, `Ctrl+G`로 `.cmo3` / `.moc3` 내보내기, 또는 **파일 → 내보내기**에서 `.p2lrt`, 웹, 비디오를 출력합니다.

`F1`로 내장 대화형 튜토리얼을 열 수 있습니다. 자세한 조작법은 [사용자 가이드](docs/ko/guide/USER_GUIDE.md)와 [PSD 레이어 규격](docs/ko/spec/PSD_LAYER_SPEC.md)을 참고하세요.

## 소스에서 빌드

JDK 25와 저장소에 포함된 Gradle Wrapper가 필요합니다. 로컬에 Rust 툴체인이 설치되어 있으면 `p2l-runtime`과 데스크톱 GUI 전용 독립 네이티브 호스트 크레이트 `native/desktop-host`(`psd2live_desktop_host`, 헤드리스 패키지 및 MIT `p2l-runtime` 제외)를 자동 컴파일하며, Windows / Linux / macOS에서 `cargo`가 없을 때는 `runtime-prebuilt`에서 SHA-256 검증된 사전 빌드 라이브러리를 자동 다운로드하고, 사용할 수 없으면 내장 JVM 평가기로 폴백합니다.

```bash
# 데스크톱 편집기 실행 (Windows: .\gradlew.bat run 또는 tools/run-gui.bat)
./gradlew run

# 공개 샘플을 받아 CLI로 생성 / 내보내기
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# 테스트 실행 / 현재 OS 설치 패키지 빌드
./gradlew test
./gradlew packageDistributionForCurrentOS
```

더 많은 빌드 옵션과 모듈 경계는 [개발 및 CLI](docs/ko/guide/DEVELOPMENT.md)를 참고하세요.

## 문서

- **입문 및 편집**: [사용자 가이드](docs/ko/guide/USER_GUIDE.md) · [캔버스 편집](docs/ko/guide/CANVAS_EDITOR.md) · [소재 및 Layout](docs/ko/guide/LAYOUT.md) · [전후 분할](docs/ko/guide/DEPTH_SPLIT.md) · [애니메이션 및 베이크](docs/ko/guide/ANIMATION.md) · [프리셋 및 모디파이어](docs/ko/guide/MODIFIERS.md)
- **리깅 · 시뮬레이션 · 확장**: [본 및 포즈](docs/ko/guide/SKELETON.md) · [스윙 생성](docs/ko/guide/SWING.md) · [물리](docs/ko/guide/PHYSICS.md) · [시뮬레이션 및 베이크](docs/ko/guide/SIMULATION.md) · [MCP 인터페이스](docs/ko/agent/MCP_AUTHORING.md) · [알고리즘 플러그인](docs/ko/guide/ALGORITHM_PLUGINS.md) · [플러그인 개발](docs/ko/guide/PLUGIN_DEVELOPMENT.md)
- **포맷 및 기술 명세**: [PSD 소재 규격](docs/ko/spec/PSD_LAYER_SPEC.md) · [디포머 및 파라미터](docs/ko/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md) · [런타임](docs/ko/spec/RUNTIME.md) · [`.p2lrt` 포맷](docs/ko/spec/P2LRT_V2.md) · [프로젝트 포맷](docs/ko/spec/PROJECT_FORMAT.md) · [플러그인 프로토콜](docs/ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

전체 색인은 [문서 목차](docs/ko/README.md), 공개 예제는 [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples), 향후 계획은 [로드맵](docs/ko/ROADMAP.md)을 참고하세요.

## 기여하기

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**: 재현 가능한 소프트웨어 결함이나 내보내기/리깅 회귀 제보(OS, 재현 단계, 로그 첨부).
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**: 사용 질의응답(`Q&A`), 작품 공유(`Showcase`), 플러그인 교류(`Plugins & Modifiers`), 설계 논의(`RFCs`).
- **권장 기여 방향**: `plugin-sdk` 기반 독립 알고리즘/모디파이어 플러그인 개발; `p2l-runtime` 경량 호스트 연동 예제 작성; [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)에 오픈 라이선스 일러스트나 토폴로지 벤치마크 투고 또는 4개 국어 문서 개선.
- **코드 제출**: [CONTRIBUTING.md](.github/CONTRIBUTING.md)를 읽고 `./gradlew test` 통과를 확인해 주세요. 새로운 편집 기능은 프로젝트 저장 및 리플레이를 지원해야 합니다.
- **후원 및 기부**: 이 도구가 도움이 되었다면 [후원 및 기부](docs/ko/SPONSOR.md)를 확인해 보세요.

## 라이선스

| 본 저장소 코드 범위 | 오픈소스 라이선스 |
| --- | --- |
| 데스크톱 및 헤드리스 주 애플리케이션(데스크톱 GUI 네이티브 브리지 `native/desktop-host` 포함), 외부 워커 및 내장 알고리즘 모듈(`algorithm-worker`, `algorithms/*`), Cubism 및 PSD 대상 구현 모듈(`targets/cubism`, `targets/psd`) | [GPL-3.0](LICENSE) |
| 중립 리그 IR(`format-model`), 평가 브리지(`format-eval`), 컴파일 프레임워크(`format-compile`), 알고리즘 계약(`algorithm-api`), 플러그인 SDK(`extensions/plugin-sdk/`), 오픈 내보내기 대상(`targets/runtime`, `targets/web`, `targets/raster` 등 MIT 대상 모듈), Rust 런타임 `runtime/`(`runtime/godot/` 포함) | MIT (단독 재사용 가능) |

애플리케이션 전체 소스는 GPL-3.0으로 배포되며 각 모듈 경계는 해당 `LICENSE`, [내보내기 대상 명세](docs/ko/spec/EXPORT_TARGETS.md), [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)를 참고하세요. 참고: 위 표는 본 저장소 자체 코드의 오픈소스 라이선스만을 나타내며 워크플로에서 제3자 독점 포맷, 공식 편집기 또는 공식 SDK가 사용되는 경우 아래 제3자 약관을 별도로 준수해야 합니다.

### 코드 서명 정책 (Code Signing Policy)

Windows 배포 패키지의 무료 코드 서명은 [SignPath.io](https://signpath.io/)에서 제공하며, 인증서는 [SignPath Foundation](https://signpath.org/)에서 발급합니다.

- **커미터 및 리뷰어 (Committers & Reviewers)**: 저장소 메인테이너 (`tsunehimatoi`).
- **승인자 (Approvers)**: 저장소 소유자 (`tsunehimatoi`).
- **개인정보 보호**: PSD2Live는 로컬 우선 소프트웨어로, 사용자가 명시적으로 요청한 경우(업데이트 확인, 선택 구성 요소 다운로드, MCP 클라이언트 연결 등)를 제외하고 어떠한 네트워크 시스템에도 사용자 데이터를 전송하지 않습니다.

### 제3자 포맷 및 구성 요소 안내 (Notice)

본 프로젝트는 독립 오픈소스 소프트웨어이며 Live2D Inc.와 어떠한 제휴, 후원, 보증 또는 승인 관계도 없습니다. 본 저장소와 모든 배포 패키지에는 Live2D Cubism SDK 바이너리, 헤더 또는 독점 코드가 포함되어 있지 않으며 배포하지도 않습니다. `Live2D`, `Cubism`, `.cmo3`, `.moc3` 및 관련 명칭과 표식은 Live2D Inc.의 상표 또는 등록 상표이며 포맷 상호 운용성을 객관적으로 설명하기 위해서만 언급됩니다.

본 프로젝트는 어떠한 제3자 소프트웨어나 상용 배포 라이선스도 부여, 면제 또는 대체하지 않습니다. 제작, 연동 또는 배포의 어느 단계에서든 Live2D 소프트웨어, SDK 또는 독점 포맷이 포함되는 경우 사용자는 공식 경로를 통해 구성 요소를 확보하고 Live2D Inc.의 적용 계약 및 EULA를 준수해야 합니다(로컬 구성은 [외부 SDK 설정 안내](docs/ko/guide/EXTERNAL_SDK_SETUP.md) 참고):

- `PSD → PSD2Live → .p2lrt` (`p2l-runtime` 및 내보내기 모듈은 MIT 라이선스이며 Live2D 약관과 무관)
- `PSD → PSD2Live → .moc3` (사용자가 준비한 Cubism Core 런타임과 함께 사용할 경우 공식 **Cubism SDK 라이선스, 상용 배포 계약(Publication License) 및 EULA** 준수 필요)
- `… → .cmo3 → Live2D Cubism Editor → …` (어느 단계에서든 공식 편집기를 거치는 경우 최종 출력 포맷과 무관하게 **Live2D Cubism Editor EULA** 준수 필요)
