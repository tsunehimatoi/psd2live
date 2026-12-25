<div align="center">

<!-- lang: zh en ko ja -->
<sub>[中文](README.md) · [English](README.en.md) · **한국어** · [日本語](README.ja.md)</sub>

# PSD2Live

**자유 오픈소스 2D 리깅 & 애니메이션 스위트**<br>
창작자, AI, 개발자를 위한 개방적이고 완전한 기반 역량 제공<br>
가벼운 자동 초기 세팅을 곁들여 데스크톱 에디터에서 단독 제작하거나,<br>
헤드리스 엔진으로 Agent 파이프라인에 연결하고 오픈 런타임을 앱 및 렌더링 호스트에 임베드 가능 — Cubism 생태계 호환

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?style=flat-square&label=%EB%A6%B4%EB%A6%AC%EC%8A%A4&labelColor=1f2937&color=2563eb)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/tsunehimatoi/psd2live/total?style=flat-square&label=%EB%8B%A4%EC%9A%B4%EB%A1%9C%EB%93%9C&labelColor=1f2937&color=059669)](https://github.com/tsunehimatoi/psd2live/releases)
[![Stars](https://img.shields.io/github/stars/tsunehimatoi/psd2live?style=flat-square&label=Stars&labelColor=1f2937&color=d97706)](https://github.com/tsunehimatoi/psd2live/stargazers)
[![License](https://img.shields.io/badge/GPL--3.0%20%2F%20MIT-475569?style=flat-square&label=%EB%9D%BC%EC%9D%B4%EC%84%A0%EC%8A%A4&labelColor=1f2937)](#라이선스)

[**다운로드**](https://github.com/tsunehimatoi/psd2live/releases/latest) &nbsp;·&nbsp; [빠른 시작](#빠른-시작) &nbsp;·&nbsp; [문서](docs/ko/README.md) &nbsp;·&nbsp; [변경 이력](docs/ko/CHANGELOG.md) &nbsp;·&nbsp; [Discussions](https://github.com/tsunehimatoi/psd2live/discussions) &nbsp;·&nbsp; [**README4AGENT**](README4AGENT.md)

<br>

<img src="docs/imgs/readme/workspace-edit.webp" alt="PSD2Live 데스크톱 편집기: 통합 리깅 캔버스, 계층 트리와 관계 배지, 비파괴 모디파이어 스택, 레이어 패널" width="900">

</div>

## 전체 생태계 구성

PSD2Live는 중립 리그 IR과 단일 헤드리스 코어 엔진을 기반으로 제작·AI 자동화·임베디드 런타임·일상 미리보기를 담당하는 구성 요소들로 느슨하게 결합되어 있습니다.

| 구성 요소 | 역할 및 핵심 용도 | 진입점 / 저장소 | 라이선스 |
| --- | --- | --- | --- |
| **`p2l-desktop`** | 완전한 데스크톱 2D 리깅 및 애니메이션 편집기; 필요한 Dock 창만 띄우는 **`p2l companion`** 트레이 모드 포함 | `p2l` / `p2l-desktop` (본 저장소) | GPL-3.0 |
| **`p2l-cli`** | 순수 헤드리스 CLI 엔진: 다중 인스턴스 데몬(`server`), 매개변수 호출(`call`), 오프라인 매뉴얼(`help`), 일괄 내보내기·립싱크 | `p2l` / `p2l-cli` (본 저장소) | GPL-3.0 |
| **`p2l-mcp`** | AI Agent용 로컬 MCP 연동 계층(Streamable HTTP 및 네이티브 Stdio 브리지), 편집기와 분기 히스토리·원자적 커밋 공유 | `p2l mcp` / `p2l-mcp` ([README4AGENT](README4AGENT.md)) | GPL-3.0 |
| **`p2l-runtime`** | 순수 Rust 경량 임베디드 런타임 및 단일 C ABI(1.8): `.p2lrt`와 선택형 `.moc3` Host 로드, 멀티 백엔드 네이티브 GPU·소프트웨어 렌더링 내장 | [`runtime/`](runtime/) · [`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) | MIT |
| **`p2l-player`** | `p2l-runtime` 기반 독립 경량 크로스 플랫폼 모델 뷰어: `.p2lrt` 및 Cubism 모델, 투명 데스크톱, 항상 위 고정, 파라미터·모션 재생 | [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player) | MIT |
| **확장 및 주변 도구** | 독립 알고리즘/모디파이어 플러그인 SDK([`plugin-sdk/`](plugin-sdk/)), ComfyUI 브리지([`bridges/`](bridges/comfyui-psd2live-bridge/README.md)), 커뮤니티 예제 | [`psd2live-examples`](https://github.com/tsunehimatoi/psd2live-examples) | MIT / GPL-3.0 |

```mermaid
flowchart LR
    subgraph EXP["프런트엔드 및 인터페이스"]
        GUI["p2l-desktop (데스크톱 편집기 · companion)"]
        CLI["p2l-cli (배치 · server · call)"]
        MCP["p2l-mcp (HTTP / Stdio)"]
        CLI --> MCP
    end

    subgraph IN["입력과 확장"]
        SRC["빈 캔버스 · 이미지 / SVG · PSD · .cmo3"]
        PLG["plugin-sdk · ComfyUI 브리지"]
    end

    subgraph CORE["헤드리스 코어 엔진"]
        API["통합 명령 인터페이스"]
        IR["중립 리그 IR · 모디파이어 스택 · 분기 히스토리"]
        API <--> IR
    end

    subgraph OUT["런타임 · 뷰어 · 멀티 타깃 배포"]
        direction TB
        O1[".p2lrt → p2l-runtime (MIT · 멀티 GPU)"]
        O4["p2l-player (독립 경량 뷰어) · Web · Godot · Unity"]
        O2[".moc3 / .cmo3 → Cubism · VTS"]
        O3["영상 · 시퀀스 · PSD · 오픈 포맷"]
        O1 --> O4
        O2 -.->|"선택 cubism-host"| O1
    end

    GUI <-.-> API
    CLI <--> API
    MCP <--> API
    SRC --> IR
    PLG -.-> IR
    IR --> O1
    IR --> O2
    IR --> O3
```

| 대상 | 권장 진입점 | 바로가기 |
| --- | --- | --- |
| **창작자** | `p2l-desktop`으로 2D 리깅, 천 시뮬레이션, 로직 그래프, 애니메이션을 단독 완결 (선택적 자동 초기 세팅) | [데스크톱 편집기](#데스크톱-편집기) |
| **AI & 자동화** | `p2l-cli` / `p2l-mcp` 또는 `p2l companion`으로 동일한 기반 엔진과 분기 히스토리 제어 | [헤드리스 엔진과 Agent](#헤드리스-엔진과-agent) · [README4AGENT](README4AGENT.md) |
| **개발자 & 미리보기** | MIT 오픈소스 `p2l-runtime` 임베드, `p2l-player`로 바로 모델 확인, 또는 Cubism 등 다중 포맷 내보내기 | [p2lrt 런타임과 뷰어](#p2lrt-런타임과-뷰어) · [내보내기와 호환성](#내보내기와-호환성) |

> [!NOTE]
> **데모 에셋 안내**: 이 페이지의 캐릭터 예시와 인터랙티브 데모는 파이프라인과 런타임 역량을 보여주기 위해 AI 또는 자동화 절차로 직접 생성되었으며 수동 보정을 거치지 않았습니다. 실제 제작에서는 완성도를 높이기 위한 수동 개입과 정교한 마감이 여전히 핵심이며, 본 데모는 모델 품질의 상한을 의미하지 않습니다.

---

## 데스크톱 편집기

독립적으로 완결되는 2D 리깅 및 애니메이션 제작 환경(CLI 진입점 `p2l` / `p2l-desktop`)——빈 캔버스, 단일/다중 이미지, SVG, 레이어 PSD, `.cmo3`에서 시작할 수 있으며 모든 편집이 재생 가능한 분기 히스토리로 저장됩니다.

<table>
<tr>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="애니메이션 작업 공간: 멀티트랙 키프레임 도프시트, 커브, 실시간 미리보기"><br><sub><b>애니메이션 & 타임라인</b>: 멀티트랙 도프시트, 녹화 및 WAV 립싱크 베이크</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-logic.webp" alt="로직 노드 그래프 편집기, 상태 머신 및 본 오버레이"><br><sub><b>로직 그래프 & 상태 머신</b>: 노드/스크립트 겸용, 런타임으로 컴파일 실행</sub></td>
<td width="33.3%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="텍스처 작업 공간: 아틀라스 배치 및 메모리 예산 패널"><br><sub><b>텍스처 아틀라스 & 예산</b>: 다중 페이지 패킹, 레이어 밀도 및 VRAM 추정</sub></td>
</tr>
</table>

- **소재 관리와 내장 페인팅**: 파츠, 네이티브 SVG, 포즈 참고 이미지를 언제든 추가하며 브러시·선택·외곽선·텍스처 향상 도구 내장.
- **비파괴 모디파이어와 분기 히스토리**: 모디파이어를 자유롭게 적층·조정·업그레이드하고 확정 시 네이티브 오브젝트로 적용; Git 스타일 분기 비교와 롤백 지원.
- **효율적인 캔버스와 계층 관리**: 오브젝트/요소 포커스, 래디얼 메뉴, 베지어 메시 분할 및 마스크·글루·전후 분할 3뷰 관계 패널.
- **네이티브 GPU 실시간 미리보기**: Direct3D 12, Metal, OpenGL 및 소프트웨어 렌더링을 `p2l-runtime`으로 통합 구동하며 로컬 설치된 공식 SDK와 비교 가능.
- **일괄 처리와 사용자 지정**: 이미지 일괄 내보내기/교체(CLI, 에셋 브리지, ComfyUI 브리지), 단축키, 도킹 작업 공간 및 `F1` 대화형 튜토리얼.

### 적응형 유선 메시

통합 유선 토폴로지 엔진이 어두운 주름 중심선, 호모토피 골격, 무절단 외곽 포락선을 결합해 적은 정점 수로 복잡한 윤곽에 밀착되며, 가져오기 단계와 캔버스에서 레이어별 백본·외곽 띠 밀도를 조절할 수 있습니다.

![대표 Live2D 파츠에 적용한 적응형 유선 메시 토폴로지: 눈썹, 얼굴, 동공과 홍채, 긴 뒷머리, 칼라 상의, 주름 치마, 소매 팔, 곡선 꼬리](docs/imgs/readme/mesh-showcase.webp)

![분리된 백본 예산과 다층 윤곽 띠 비교: 주름 치마 백본 예산 50% / 100% / 200%, 얼굴 1 / 2 / 3겹 윤곽 띠](docs/imgs/readme/mesh-budgets.webp)

### 물리 및 2D 천 시뮬레이션

메시 위에 고정점 가중치와 공간 콜라이더를 직접 페인트해 머리카락, 치마, 소매, 리본의 자연스러운 지연 흔들림과 반동을 구동합니다. Cubism 내보내기 시 네이티브 키폼과 진자로 자동 베이크되며, `.p2lrt` 확장 모드에서는 `p2l-runtime` 실시간 XPBD 솔버가 직접 계산합니다.

![2D 천 및 머리카락 시뮬레이션 비교 (위에서 아래로: tml / ds; 왼쪽에서 오른쪽으로: OFF / Cubism 베이크 / p2lrt 확장 모드 실시간 XPBD / 정점 고정 가중치 맵)](docs/imgs/readme/sim-strip.webp)

### 가벼운 자동 초기 세팅

빠르게 기본 틀을 세우고 싶을 때 레이어 PSD(한/중/영/일 레이어명 자동 인식)를 가져오면 적응형 메시, VTS 표준 머리 회전(`AngleX ±30°` / `AngleY ±20°`), 표정 파라미터, 자동 그림자, 기본 모션과 물리를 자동 생성합니다. 내장 프리셋은 원본 메시와 디포머만으로 구동되며 수동 보정은 재생성 후에도 그대로 유지됩니다.

![머리 파라미터 공간: 샘플 캐릭터 2종의 AngleX ±30 / AngleY ±20 9가지 조합 자동 초기 세팅 결과](docs/imgs/readme/rig-head.webp)

<details>
<summary>표정 파라미터 자동 초기 세팅 비교 펼치기</summary>

<br>

![표정 파라미터: 기본, 눈 깜빡임, 웃는 눈, 놀람, 화남, 슬픔 6가지 상태](docs/imgs/readme/rig-face.webp)

</details>

---

## 헤드리스 엔진과 Agent

> [!NOTE]
> PSD2Live는 **완비된 기반 역량만 제공하며, 모델링 Skill·심미 전략·이미지 생성 모델은 내장하지 않습니다**. 원하는 Agent나 외부 Skill과 자유롭게 결합하면서 동일한 분기 히스토리 트리에서 언제든 검토·인계·복원할 수 있습니다. AI Agent용 릴리스 선택, CLI / MCP 제어, 다중 프로세스 가이드는 [**README4AGENT.md**](README4AGENT.md)를 참고하세요.

데스크톱, 컴패니언, 순수 헤드리스 세 형태가 완전히 동일한 편집 명령, 상태 머신, 분기 히스토리를 공유하며 통합 런처 계열(`p2l` 자동 분기, `p2l-desktop` GUI, `p2l-cli` 헤드리스, `p2l-mcp` MCP 진입점)로 호출합니다.

| 실행 형태 | 적합한 용도 | 연결 방식 |
| --- | --- | --- |
| **데스크톱 협업(`p2l-desktop`)** | 창작자가 실시간 화면을 보며 AI와 공동 작업 | 로컬 MCP 기본 대기; **설정 → MCP**에서 구성 복사 |
| **데스크톱 컴패니언(`p2l companion`)** | Agent 주도 작업 중 필요할 때만 미리보기·단일 패널 표시 | 트레이 상주, 온디맨드 창 표시 및 원클릭 전체 편집기 전환 |
| **순수 헤드리스(`p2l-cli` / `p2l-mcp`)** | 서버, CI, 컨테이너, 클라우드 Agent | 독립 헤드리스 번들 또는 Fat JAR; 소프트웨어 렌더링 및 네이티브 `p2l-mcp stdio` 지원 |

- **검증 가능한 안전한 협업**: 사람과 AI의 편집이 같은 분기 히스토리에 기록되어 드라이런 검증, 원자적 일괄 커밋, 분기 비교 및 즉시 롤백을 지원합니다.
- **완전한 CLI & MCP 연동**: 다중 인스턴스 데몬 관리(`server`), 명령 실행(`call`), 오프라인 매뉴얼 검색(`help`) 및 네이티브 Stdio 지원(자세한 내용은 [MCP 사용과 API](docs/ko/agent/MCP_AUTHORING.md)).
- **코드 플러그인 확장**: JAR, WebAssembly 또는 외부 프로세스로 커스텀 리깅·지오메트리·물리·배치 플러그인을 작성하고 핫 리로드할 수 있습니다.

---

## p2lrt 런타임과 뷰어

포맷·코어 라이브러리·서드파티 호환·호스트 통합·독립 뷰어를 명확히 분리하기 위해 PSD2Live 런타임 체계는 독립 계층으로 나뉩니다(모두 MIT 라이선스로 제공되며 완성 모델은 PSD2Live에 의존하지 않습니다).

```mermaid
flowchart LR
    subgraph FMT["1. 모델 파일"]
        direction TB
        F1[".p2lrt 청크 컨테이너 (코어 계층 + 확장 블록)"]
        F2[".moc3 / .model3.json (외부 모델)"]
    end

    subgraph CORE["2. p2l-runtime 코어 라이브러리 (MIT · Rust · C ABI 1.8)"]
        direction TB
        R1["평가 · 물리 · XPBD 시뮬레이션 · 로직 그래프 · 히트 테스트"]
        R2["네이티브 GPU (D3D12 / D3D11 / Metal / OpenGL·ES / Vulkan) 및 소프트웨어"]
        H1["3. 선택형 .moc3 Host 어댑터 (사용자 확보 Cubism Core 연동)"]
    end

    subgraph BIND["4. 뷰어 · 언어 바인딩 · 호스트 통합"]
        direction TB
        B0["p2l-player (독립 경량 크로스 플랫폼 뷰어)"]
        B1["C / C++ · .NET / Unity · Android / iOS / HarmonyOS NEXT"]
        B2["웹 플레이어 (WASM + WebGL) · Godot 4 노드"]
        B3["p2l-desktop 편집기 실시간 미리보기"]
    end

    F1 --> R1
    F2 -.-> H1
    H1 -.-> R1
    R1 --> R2 --> BIND
    R1 --> BIND
```

| 계층 | 역할과 위치 | 라이선스와 경계 |
| --- | --- | --- |
| **`.p2lrt` 모델 파일** | 컴파일된 청크 바이너리 배포 포맷: Cubism 등가 코어 블록에 더해 런타임 스키닝·XPBD 시뮬레이션·콜라이더·로직 그래프·동적 서피스를 선택 확장 블록으로 공존(단일 파일 듀얼 모드) | 오픈 포맷 규격; 편집 프로젝트 상태 미포함(작업 저장은 `.psd2live`) |
| **`p2l-runtime` 코어 라이브러리** | [`runtime/`](runtime/)의 순수 Rust 라이브러리 및 단일 C ABI 1.8([`p2l_runtime.h`](runtime/include/p2l_runtime.h)): 변형 평가, 진자 물리, 실시간 XPBD, 로직 그래프, 히트 테스트 및 **Direct3D 12·Direct3D 11·Metal(macOS / iOS)·OpenGL 3.3 / ES 3.0·Vulkan 1.1+·소프트웨어 렌더러** 내장 | MIT; 기본 빌드 기준 서드파티 SDK 의존성 없음 |
| **`.moc3` Host 어댑터 계층** | 선택적 컴파일 기능(기본 비활성): 동일 C ABI / WASM 인터페이스에 결합해 사용자가 직접 확보한 공식 `Live2DCubismCore`와 함께 Windows / macOS / Linux / Android / iOS / HarmonyOS NEXT에서 `.p2lrt` 및 `.moc3`를 동시 로드 | MIT 클린룸 어댑터; 공식 SDK 바이너리 미배포 |
| **`p2l-player` 독립 뷰어** | 독립 저장소 [`tsunehimatoi/p2l-player`](https://github.com/tsunehimatoi/p2l-player): `p2l-runtime` 기반 순수 Rust 경량 크로스 플랫폼 뷰어로 `.p2lrt` 및 `.moc3` / `.model3.json` / `.zip` 재생, 투명 데스크톱, 항상 위 고정, 파라미터 슬라이더·모션 재생을 `p2l-desktop` 통일 UI로 제공 | MIT; 미리보기·파라미터·재생에 집중 |
| **언어 바인딩 및 호스트 통합** | C / C++ SDK, .NET / Unity, Android / iOS, 웹 플레이어(WASM + WebGL), Godot 4 `P2LCharacter`([`runtime/godot/`](runtime/godot/)) 제공 및 [`p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime) 동기화 배포 | MIT([언어 바인딩](runtime/bindings/README.md) 참고) |

### 실시간 인터랙티브 데모

단일 `.p2lrt` 모델을 `p2l-runtime`으로 직접 구동한 시연입니다. 모든 기능은 **Web(WASM / WebGL), 데스크톱, Unity, Godot, Android**에 일관되게 통합할 수 있습니다(화면 커서는 가상 마우스):

<table>
<tr>
<td width="42%" align="center" valign="middle"><img src="docs/imgs/readme/runtime-interactive.webp" alt="p2l-runtime 런타임 종합 데모: 동적 외부 텍스처 서피스, XPBD 천 잡기 및 충돌, 픽셀 단위 히트 테스트, 내장 로직 그래프" width="310"></td>
<td width="58%" valign="top">

- **동적 외부 텍스처 서피스**: 외부 프레임 스트림을 모델 파츠에 직접 매핑해 변형, 블렌드 모드, 마스크 클리핑 및 UV 클릭 반환에 네이티브 참여(클릭 가능한 화면, 상태 패널, 동공 반사 등).
- **실시간 천 & 충돌 상호작용**: XPBD 머리카락/천 실시간 솔버와 직접 잡기 반동, 2.5D 충돌체 관통 방지.
- **정밀 피킹과 내장 로직**: 픽셀 단위 알파 히트 테스트를 내장 로직 그래프 및 상태 머신에 직결해 모델 내부에서 표정·립싱크·상태 전환 구동.
- **순수 Rust / WASM 단일 파이프라인**: 평가·상호작용·렌더링을 단일 파이프라인으로 처리해 외부 DOM 오버레이나 불필요한 리드백 비용을 제거.

</td>
</tr>
</table>

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="브라우저에서 샘플 캐릭터를 재생하는 웹 플레이어"><br><sub>웹 플레이어 (WebAssembly + WebGL)</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 4의 P2LCharacter 노드에서 샘플 캐릭터 표시"><br><sub>Godot 4 노드</sub></td>
</tr>
</table>

<details>
<summary>p2l-runtime 평가 일치성 및 18종 블렌드 모드 호스트 비교 펼치기</summary>

<br>

![런타임과 편집기 평가기 간 평가 일치성 비교](docs/imgs/readme/runtime-conformance.webp)

![18종 컬러 블렌드, 마스크, 격리 그룹, 알파 합성 호스트 간 일치성 비교](docs/imgs/readme/runtime-blend.webp)

</details>

세부 규격은 [런타임 규격](docs/ko/spec/RUNTIME.md)과 [`.p2lrt` 2.0 포맷](docs/ko/spec/P2LRT_V2.md)을 참고하세요.

---

## 내보내기와 호환성

모든 내보내기는 중립 IR을 통해 컴파일되며 손실 리포트를 함께 생성합니다. `Ctrl+G`로 Cubism 포맷(3.0–5.3, 기본 5.0)을 내보내고, 그 외 타깃은 **파일 → 다른 형식으로 내보내기** 또는 `p2l export`로 호출합니다.

| 대상 | 출력물 |
| --- | --- |
| **Cubism Editor** | `.cmo3` 프로젝트(모션 포함 시 `.can3` 동봉), 공식 에디터에서 이어서 편집 가능 |
| **Cubism 런타임 / VTS** | `.model3.json` + `.moc3` 번들; VTube Studio 타깃은 `.vtube.json` 매핑과 단축키 자동 생성 |
| **자체 앱 / 엔진 / 웹** | `.p2lrt` 모델 번들 또는 바로 열리는 WebGL 재생 페이지 |
| **이미지·영상·레이어 PSD** | PNG 시퀀스, 스프라이트 시트, GIF; ffmpeg 경유 APNG / WebP / MP4 / WebM / ProRes 4444; 현재 포즈 또는 소스 레이어 PSD |
| **실험적** | Spine 4.2, DragonBones 5.5, glTF 2.0(CLI); Unity 프리팹(GUI) |

`.moc3` / `.cmo3` 내보내기 시 충실도 단계(다운그레이드 항목은 손실 리포트에 기록):

| 단계 | 의미 | 해당 기능 |
| :---: | --- | --- |
| **무손실** | Cubism 네이티브 지원 또는 편집 단계 전용 | 메시, 디포머, 파라미터, 진자 물리, 모션; 페인팅, 분할, 자동 초기 세팅 |
| **베이크** | 내보내기 시 네이티브 키폼·파라미터·진자로 베이크 | 천/머리카락 시뮬레이션, 스윙 생성, 지오메트리 모디파이어, 자동 그림자 |
| **런타임 전용** | 베이크 불가; `.p2lrt` / `p2l-runtime`, 웹, Godot, 래스터 내보내기에서 동작 | 깊이 인식 터치·가림, 로직 그래프·상태 머신, 2.5D 충돌·소프트 잡기, 동적 외부 텍스처 서피스 |

> 일상적인 반복 작업에는 `.psd2live` 프로젝트(원본 소재와 전체 분기 히스토리 포함)를 저장하세요. 내보내기 시 생성되는 `.psd2live.json`은 진단 리포트입니다. 전체 지원 표는 [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md)을 참고하세요.

---

## 다운로드

최신 버전은 [Releases](https://github.com/tsunehimatoi/psd2live/releases/latest)에서 받을 수 있으며 변경 내역은 [변경 이력](docs/ko/CHANGELOG.md)에 정리되어 있습니다.

| 플랫폼 | 패키지 | 설명 |
| --- | --- | --- |
| Windows x64 / ARM64 | 포터블 ZIP, EXE, 헤드리스 ZIP | 런타임 내장; 설치 프로그램에서 `p2l` / `p2l-desktop` / `p2l-cli` / `p2l-mcp` PATH 등록 지원; 동영상 내보내기는 PATH의 FFmpeg 자동 감지 또는 설정 / `p2l ffmpeg`를 통한 온디맨드 다운로드 설치 지원; 헤드리스 빌드는 CLI / MCP 자동화용 |
| Linux x86_64 / arm64 | Deb, tar.gz, 헤드리스 tar.gz | 런타임 내장; X11 및 네이티브 Wayland 지원 |
| macOS 13+ | DMG, 헤드리스 tar.gz | 런타임 내장; 미공증 시 Finder에서 우클릭 → 열기 |
| 크로스 플랫폼 헤드리스 | `PSD2Live-*-headless.jar` | 로컬 Java 25+ 필요; CI, 서버, Agent 파이프라인용 |

<details>
<summary>업그레이드 및 제거 안내</summary>

- **업그레이드**: 기존 디렉터리에 그대로 설치하면 됩니다(3.1.x 이하 설치본은 자동 이전).
- **제거**: 기본적으로 사용자 설정과 프로젝트 파일을 유지하며 필요 시 앱 데이터 삭제를 선택할 수 있습니다.

</details>

## 빠른 시작

1. **시작점 선택**: 시작 화면에서 **빈 캔버스에서 시작**으로 소재를 자유롭게 구성하거나 `.psd2live` / `.cmo3` / 레이어 `.psd`를 엽니다(체험용으로 [TML 샘플 ZIP](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip)의 `tml/psd-input/tml.psd` 사용 가능).
2. **마법사 설정**: PSD 가져오기 시 자동 초기 세팅 또는 수동 제작을 선택하고 분할, 부위 분류, 메시 밀도를 미리 조정합니다.
3. **미리보기와 마감**: 미리보기에서 모션과 상호작용을 확인한 뒤 편집 캔버스에서 메시·가중치·디포머를 정밀 조정합니다.
4. **저장과 내보내기**: `Ctrl+S`로 `.psd2live` 저장, `Ctrl+G`로 `.cmo3` / `.moc3` 내보내기, **파일 → 다른 형식으로 내보내기**로 `.p2lrt`·웹·영상 출력.

`F1`으로 내장 대화형 튜토리얼을 열 수 있습니다. 자세한 내용은 [사용자 가이드](docs/ko/guide/USER_GUIDE.md)와 [PSD 레이어 규격](docs/ko/spec/PSD_LAYER_SPEC.md)을 참고하세요.

## 소스에서 빌드

JDK 25(Windows 릴리스는 JetBrains Runtime 25 내장)와 저장소에 포함된 Gradle Wrapper를 사용합니다. 로컬에 Rust 1.87+가 설치되어 있으면 네이티브 `p2l-runtime` 라이브러리가 자동 빌드되며, 없으면 내장 평가기로 폴백합니다.

```bash
# 데스크톱 편집기 실행 (Windows: .\gradlew.bat run 또는 run-gui.bat)
./gradlew run

# 샘플 가져오기 및 CLI 생성 / 내보내기
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# 테스트 실행 / 현재 OS용 설치 패키지 빌드
./gradlew test
./gradlew packageDistributionForCurrentOS
```

자세한 CLI 옵션과 모듈 경계는 [개발과 CLI](docs/ko/guide/DEVELOPMENT.md)를 참고하세요.

## 문서

- **입문과 편집**: [사용자 가이드](docs/ko/guide/USER_GUIDE.md) · [캔버스 편집](docs/ko/guide/CANVAS_EDITOR.md) · [소재와 Layout](docs/ko/guide/LAYOUT.md) · [전후 분할](docs/ko/guide/DEPTH_SPLIT.md) · [애니메이션과 베이크](docs/ko/guide/ANIMATION.md) · [프리셋과 모디파이어](docs/ko/guide/MODIFIERS.md)
- **리깅·시뮬레이션·확장**: [스켈레톤과 포즈](docs/ko/guide/SKELETON.md) · [스윙 생성](docs/ko/guide/SWING.md) · [물리](docs/ko/guide/PHYSICS.md) · [시뮬레이션과 베이크](docs/ko/guide/SIMULATION.md) · [MCP 사용과 API](docs/ko/agent/MCP_AUTHORING.md) · [알고리즘 플러그인](docs/ko/guide/ALGORITHM_PLUGINS.md) · [플러그인 개발](docs/ko/guide/PLUGIN_DEVELOPMENT.md)
- **포맷과 기술 규격**: [PSD 레이어 규격](docs/ko/spec/PSD_LAYER_SPEC.md) · [디포머와 파라미터](docs/ko/spec/DEFORMER_AND_PARAMETER_SPEC.md) · [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md) · [런타임](docs/ko/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/ko/spec/P2LRT_V2.md) · [프로젝트 형식](docs/ko/spec/PROJECT_FORMAT.md) · [플러그인 프로토콜](docs/ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md)

전체 색인은 [문서 목록](docs/ko/README.md), 샘플과 사례는 [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples), 향후 계획은 [로드맵](docs/ko/ROADMAP.md)을 참고하세요.

## 기여하기

- **[GitHub Issues](https://github.com/tsunehimatoi/psd2live/issues)**: 재현 가능한 버그나 내보내기·리깅 회귀 보고(버전, OS, 재현 절차, 로그 첨부).
- **[GitHub Discussions](https://github.com/tsunehimatoi/psd2live/discussions)**: 사용 질문(`Q&A`), 작품 공유(`Showcase`), 플러그인 교류(`Plugins & Modifiers`), 설계 논의(`RFCs`).
- **추천 기여 분야**: `plugin-sdk` 기반 독립 알고리즘·모디파이어 플러그인 개발, `p2lrt` 경량 호스트 통합 예제, [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)에 오픈 라이선스 원화·토폴로지 벤치마크 기여 및 4개 언어 문서 개선.
- **코드 제출**: 먼저 [CONTRIBUTING.md](CONTRIBUTING.md)를 읽고 관련 테스트(`./gradlew test`)를 실행하세요. 새 편집 기능은 프로젝트 저장 및 재열기 후 재생 가능해야 합니다.
- **후원 및 기부**: 이 도구가 도움이 되셨다면 [후원 및 기부](docs/ko/SPONSOR.md)를 참고해 주세요.

## 라이선스

| 구성 요소 | 라이선스 |
| --- | --- |
| 메인 앱, 알고리즘 계약 및 내장 모듈(`algorithm-api`, `algorithm-worker`, `algorithms/*`), Cubism 및 PSD 내보내기 타깃(`targets/cubism`, `targets/psd`) | [GPL-3.0](LICENSE) |
| 중립 리그 IR `format-model`, 참조 평가기 `format-eval`, 내보내기 컴파일러 `format-compile`, 기타 내보내기 타깃(`targets/raster`, `targets/runtime`, `targets/web`, `targets/spine`, `targets/dragonbones`, `targets/gltf`, `targets/unity`), Rust 런타임 `runtime/`(`runtime/godot/` 포함) | MIT, 단독 재사용 가능 |

애플리케이션 전체는 GPL-3.0으로 배포되며 각 모듈 라이선스는 해당 `LICENSE`, [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md) 및 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)를 참고하세요.

### 서드파티 포맷 및 구성 요소 안내 (Notice)

본 프로젝트는 독립 오픈소스 도구이며 Live2D Inc.와 어떠한 제휴, 후원 또는 공식 인증 관계도 없습니다. 본 저장소와 배포 패키지에는 Live2D Cubism SDK 바이너리, 헤더 또는 독점 구성 요소가 포함되거나 배포되지 않습니다. `Live2D`, `Cubism` 등의 명칭과 표장은 Live2D Inc.의 상표이며 포맷 호환성 설명 목적으로만 언급됩니다.

본 프로젝트는 어떠한 서드파티 소프트웨어나 상용 배포 라이선스도 대체하지 않습니다. 공식 런타임 라이브러리를 직접 로드하거나([외부 SDK 설정 안내](docs/ko/guide/EXTERNAL_SDK_SETUP.md) 참고) `.moc3` 등 관련 포맷을 사용하는 경우, 반드시 공식 경로로 구성 요소를 확보하고 Live2D Inc.의 해당 라이선스 계약 및 저작권 규정을 준수해야 합니다.

- `PSD → PSD2Live → .p2lrt` (`p2l-runtime`은 MIT 라이선스)
- `PSD → PSD2Live → .moc3` (해당 EULA 적용)
- `PSD → PSD2Live → .cmo3 → Live2D Cubism Editor → PSD2Live → .p2lrt` (해당 EULA 적용)
