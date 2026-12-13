<div align="center">

<!-- lang: zh en ko ja -->
> [中文](README.md) · [English](README.en.md) · **한국어** · [日本語](README.ja.md)

# PSD2Live

**오픈소스 2D 캐릭터 리깅 및 애니메이션 편집기**

데스크톱 수동 편집, AI 협업, 레이어 분리 PSD 자동 생성을 함께 지원하며,<br>
Cubism, VTube Studio, 내장 런타임, 웹, 게임 엔진, 동영상으로 내보냅니다.

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?label=%EB%8B%A4%EC%9A%B4%EB%A1%9C%EB%93%9C)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0%20%2F%20MIT-blue)](#라이선스)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Linux%20%7C%20macOS-lightgrey)](#다운로드)
[![Cubism](https://img.shields.io/badge/Cubism-3.0%20%E2%80%93%205.3-ff6b9d)](#내보내기와-재생)
[![MCP](https://img.shields.io/badge/MCP-Local%20Server-8a63d2)](#agent-연결mcp)

[다운로드](https://github.com/tsunehimatoi/psd2live/releases/latest) · [빠른 시작](#빠른-시작) · [문서](docs/ko/README.md) · [변경 이력](docs/ko/CHANGELOG.md) · [로드맵](docs/ko/ROADMAP.md)

</div>

**PSD2Live는 무료 오픈소스 2D 캐릭터 리깅 및 애니메이션 스위트입니다.** 소재와 페인팅, 메시와 변형, 리깅, 시뮬레이션, 애니메이션, AI 협업(MCP 및 플러그인 확장), 다중 대상 내보내기까지 2D 캐릭터 제작 파이프라인 전체를 지원합니다. 빈 캔버스에서 수동으로 제작하거나, 레이어 분리 PSD에서 초안을 자동 생성하거나, AI와 같은 프로젝트를 공동 편집할 수 있으며 모든 수정은 분기 히스토리와 재생 가능한 편집으로 저장됩니다.

> [!NOTE]
> PSD2Live는 Cubism Editor에 의존하지 않습니다. 편집과 내보내기는 내장 오픈소스 평가 엔진으로 동작하며, 대부분의 배포 패키지에는 공식 렌더링·물리와 대조해 내보내기 일관성을 확인할 수 있는 선택적 Cubism Native 미리보기도 포함됩니다. 비파괴 모디파이어, 2D 시뮬레이션, 월드 조명 그림자 등 Cubism에 없는 기능은 내보낼 때 네이티브 디포머, 파라미터, 키폼, 진자로 베이크되며 완성된 모델은 PSD2Live에 의존하지 않습니다.

## 이런 분께 맞습니다

| 상황 | PSD2Live가 할 수 있는 일 |
| --- | --- |
| **독립적인 2D 리깅·애니메이션 편집기가 필요할 때** | Cubism Editor 없이 `.moc3` / `.cmo3`를 편집·미리보기·내보내기합니다. 내장 페인팅, 수시 소재 추가, SVG 벡터 레이어, 비파괴 모디파이어, 물리 시뮬레이션과 애니메이션 도구를 제공합니다 |
| **AI와 협업하거나 자동화 파이프라인을 돌리고 싶을 때** | 로컬 MCP 서버가 UI와 동일한 하위 명령 및 분기 히스토리 트리를 공유하며, 시각 검수, 헤드리스 실행, 코드 기반 모디파이어 플러그인을 지원해 AI에 완전한 권한을 주면서도 언제든 되돌릴 수 있습니다 |
| **경험이 있어 반복적인 초기 작업을 줄이고 싶을 때** | 메시, 디포머 체인, 이목구비 파라미터, 그림자, 물리를 한 번에 생성한 뒤 캔버스에서 항목별로 다듬습니다. 수동 수정은 재생 가능한 편집으로 남아 재생성 후에도 유지됩니다 |
| **기초가 없지만 빠르게 움직이는 모델을 만들고 싶을 때** | 명명 규칙에 맞춰 레이어를 나누고 프리셋을 고르면 대기·깜빡임·끄덕임·머리카락 물리가 포함된 모델을 얻어 VTube Studio나 웹으로 내보낼 수 있으며, 프로그램 내 도움말과 인터랙티브 튜토리얼로 단계적으로 익힐 수 있습니다 |
| **내 프로그램에 캐릭터를 넣고 싶을 때** | 오픈소스 Rust 런타임 `p2lrt`를 C / C++, .NET, Android, 웹, Godot에 연동할 수 있으며 소프트웨어 렌더러를 내장합니다. 동영상, 시퀀스 이미지, Spine, glTF, Unity(실험적) 내보내기도 지원합니다 |

## 데스크톱 편집기

자동 생성을 쓰지 않고 독립적인 2D 리깅·애니메이션 편집기로만 사용해도 Cubism 이상의 일상 작업 흐름을 지원합니다.

- **포토샵처럼 수시로 소재와 참고 이미지 추가**: 파츠 하나를 추가하려고 PSD 전체를 다시 불러올 필요가 없습니다. 빈 캔버스에서 시작하거나 새 이미지를 ArtMesh로 계층 트리에 바로 끌어다 놓을 수 있으며, 특정 자세에 고정한 참고 이미지를 보며 형태를 다듬을 수 있습니다.
- **편집기 안에서 직접 페인팅**: 브러시, 지우개, 선택 영역, 단색 윤곽 채우기, 외곽선 그리기를 내장해 가려진 부분 보정이나 가장자리 수정을 위해 외부 드로잉 프로그램을 오갈 필요가 없습니다. 기존 메시 범위를 넘겨 그리면 바로 메시를 재구축할 수 있습니다.
- **네이티브 SVG 벡터 소재와 고해상도화**: SVG를 그대로 소재로 사용할 수 있으며 실행 시 필요에 따라 비트맵으로 렌더링되어 해상도 변경과 그룹 분할이 자유롭습니다. 비트맵 레이어도 텍스처 향상(`Ctrl+U`)과 2× SVG 변환을 지원합니다.
- **자유롭게 조합하는 프리셋 체계**: 원하는 시작점을 자유롭게 선택·조합·전환·조정하고 확정 시 언제든 네이티브 객체로 「적용」할 수 있습니다. 숙련자는 **프리셋을 전혀 넣지 않고 0부터 시작**할 수도 있습니다.
- **캔버스 및 리깅 도구**: 전후 분리, 독립 메시 자동 분할, 변형 경로, 변형 브러시, 전체 픽셀 커버리지 적응형 자동 메시.
- **천·그림자 생성 및 애니메이션 도구**: 도구를 이용해 2D 천·머리카락 시뮬레이션(캡슐 장애물 및 천 결 방향 그리기 포함)과 월드 조명 자동 그림자를 손쉽게 생성할 수 있습니다. 애니메이션 측면에서는 파라미터 컨트롤러 녹화, 애니메이션 템플릿 리매핑, 물리 및 로컬 WAV 오디오 립싱크 베이크를 지원합니다.
- **최적화된 성능과 화면 제어**: 고프레임 GPU 실시간 합성을 지원합니다. Windows에서 내장/외장 GPU를 자유롭게 지정하고 렌더링 경로(GPU / 하이브리드 / 전체 소프트웨어), 안티앨리어싱, 텍스처 필터링, 화질 프리셋, 프레임 상한, 절전 모드를 조절할 수 있습니다. v3 프로젝트 형식은 빠른 열기, 증분 저장, 비차단 히스토리 압축 알림을 지원합니다.
- **일괄 자동화 및 사용자 지정 작업 공간**: 이미지 일괄 내보내기·가져오기 및 자동화(CLI / 소재 브리지 / ComfyUI 브리지), 사용자 지정 단축키, 도킹 가능한 다중 작업 공간과 `F1` 인터랙티브 튜토리얼.

## AI 협업

> [!NOTE]
> 현재 시점에서 LLM은 인간의 미감에 맞는 오리지널 캐릭터를 창작하는 능력을 갖추지 못했으므로, 사용자가 기본적인 이해를 갖추는 것이 불가피합니다(영상이나 프로그램 내 도움말·튜토리얼을 통해 익힐 수 있습니다). AI 협업에서 PSD2Live는 AI에 가능한 모든 능력과 도구, 그리고 되돌릴 수 있는 퇴로를 제공하며 발휘를 제한하지 않습니다. 결과가 만족스럽지 않다면 그 병목은 현재 LLM 자체의 심미적 능력 부족에 있으며, 이 부분은 현재로서는 창작자가 직접 채워야 합니다.

- **인간과 동일한 하위 인터페이스**: 로컬 MCP 서버가 데스크톱 UI와 동일한 프로젝트 명령 및 상태 머신을 직접 호출해 메시, 디포머, 파라미터, 모디파이어, 소재(레이어 PNG 일괄 내보내기·교체 포함), 내보내기 기능을 모두 개방합니다.
- **시각 및 검수 도구**: 구조화 조회(`workspace_overview`, `workspace_inspect`) 외에도 임의 파라미터 자세 렌더링, 부분 뷰, 참고 비교 도구를 제공해 시각 능력을 갖춘 Agent가 화면을 직접 확인하며 작업할 수 있습니다.
- **멀티플랫폼 헤드리스 실행**: Windows, Linux, macOS를 지원하며 데스크톱이나 GPU가 없는 Linux 환경에서도 헤드리스 모드와 소프트웨어 렌더링으로 실행되므로 **클라우드 Agent(Grok Bot, Dot 등)**가 Linux PC나 서버에서 자유롭게 프로젝트를 다루고 내보낼 수 있습니다. 클라우드 도우미에게 PSD2Live로 자기 자신의 아바타를 만들어 보라고 시켜 볼 수도 있습니다(지금은 대체로 완벽하지 않지만 귀엽게 움직이는 GIF로 보여 줄 가능성이 높지만, 미래의 LLM 능력은 누가 알겠습니까? 니치 분야에서의 창발도 기대해 볼 만합니다).
- **퇴로가 되는 Git 스타일 히스토리 트리**: AI의 모든 단계가 사람의 편집과 같은 분기 히스토리 트리에 기록되며, 드라이런(`workspace_preview_edits`), 원자적 일괄 커밋(`workspace_apply_edits`), MCP 기반 브랜치·로그·비교·되돌리기를 지원합니다. AI가 잘못된 방향으로 멀리 갔더라도 언제든 복구할 수 있습니다.
- **코드로 플러그인 작성(Mod처럼)**: 플러그인 시스템은 독립된 JAR 패키지, WebAssembly 모듈 및 격리된 외부 프로세스의 무거운 AI / Python 플러그인을 지원해 폭넓은 코드 표현력과 다양성을 제공합니다. AI가 코드 작성 능력을 발휘해 맞춤형 리깅·기하 변형·물리·일괄 처리 플러그인을 직접 작성해 핫로드할 수 있으며, 직접 플러그인을 변형하고 공유할 수도 있습니다(10 MB 이하 경량 외부 플러그인은 v3 프로젝트에 내장되며, 낯선 플러그인은 신뢰 확인을 표시합니다. 프로젝트나 플러그인의 출처를 신뢰할 수 있다고 확인한 경우에만 승인해 주세요).

## 자동 생성과 기능 검증

레이어 분리 PSD를 가져올 때 한국어 / 중국어 / 영어 / 일본어 레이어 이름을 인식해 적응형 메시, 3×3 9점 스타일화 고개 회전(VTS 표준 `AngleX ±30°` / `AngleY ±20°`), 머리·몸 디포머 체인, 이목구비 파라미터, 월드 조명 그림자, 대기 / 깜빡임 / 끄덕임 / 고개 흔들기 모션, 머리카락 물리와 천 시뮬레이션을 자동 생성합니다. 가져올 때 프리셋 없는 수동 모델링도 선택할 수 있습니다.

아래 이미지는 [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples)의 PSD 두 개(몸 움직임 애니메이션은 긴 다리 캐릭터 프로젝트 별도 사용)를 바탕으로 제작했습니다. 두 예제 모두 가져올 때 「완전」 프리셋을 선택해 **수동 수정 없이** 생성했으며, 머리카락과 치마 자락은 베이크된 시뮬레이션입니다. 테스트 이미지는 CLI 내보내기 결과로 생성했고, 화면 스크린샷은 실제 편집기 창의 렌더링 프레임입니다.

### 편집기

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-edit.webp" alt="편집 작업 공간: 왼쪽 작업 공간 탐색과 계층 트리, 가운데 편집 캔버스, 오른쪽 비파괴 모디파이어 스택과 레이어 패널"><br><sub><b>편집과 모디파이어</b>: 계층 트리, 캔버스, 비파괴 모디파이어 스택에서 파라미터 조정, 원클릭 업그레이드, 네이티브 적용을 지원합니다</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="애니메이션 작업 공간: 모션·표정 목록, 미리보기 캔버스, 파라미터 패널, 애니메이션 편집기"><br><sub><b>애니메이션</b>: 모션·표정 목록과 실시간 미리보기, 타임라인 편집·파라미터 녹화·템플릿 적용·WAV 립싱크 베이크를 지원합니다</sub></td>
</tr>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="텍스처 작업 공간: 텍스처 아틀라스 페이지의 타일 배치, 모델 미리보기, 텍스처 패널"><br><sub><b>텍스처</b>: 텍스처 아틀라스에 파츠를 배치하고 레이어별 밀도를 설정합니다</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/start-screen.webp" alt="시작 페이지: 통합 열기, 빈 캔버스에서 시작, 프로젝트 그리드 브라우저와 오른쪽 파일 정보"><br><sub><b>시작</b>: <code>.psd2live</code> / <code>.psd</code> / <code>.cmo3</code> 통합 열기 또는 빈 캔버스에서 시작하며, 유형 필터·정렬과 파일 상세 정보를 제공합니다</sub></td>
</tr>
</table>

### 물리와 시뮬레이션

몸 각도를 상하, 좌우, 타원 궤도로 한 바퀴씩 움직입니다. 머리카락, 치마, 소매, 리본은 베이크된 시뮬레이션이 이끌어 상하·회전 움직임에 따라 지연되며 흔들리고, 멈춘 뒤 되돌아옵니다. 왼쪽은 각 파츠의 pin 가중치입니다. 1은 몸을 그대로 따라가고, 0은 완전히 자유로우며, 중간 값은 비율에 따라 당겨집니다.

<p align="center"><img src="docs/imgs/readme/star-orbit.webp" alt="왼쪽: 각 시뮬레이션 파츠(뒷머리, 앞머리, 치마, 소매, 리본)의 pin 가중치. 오른쪽: 몸 각도가 캐릭터를 상하, 좌우, 타원으로 움직이고 머리카락과 천이 지연되며 흔들림" width="785"></p>

<p align="center"><img src="docs/imgs/readme/sim-skirt.webp" alt="치마 자락 클로즈업: 동일한 몸 X / Y 움직임에서 왼쪽은 시뮬레이션을 꺼 치마가 굳은 채 몸을 따라가고, 오른쪽은 베이크된 천 시뮬레이션을 켜 지연과 되돌림이 나타남" width="660"></p>

### 자동 리깅

불러오는 즉시 완전한 머리와 이목구비 리그가 만들어집니다. 얼굴 Warp, 이목구비 평면, 머리카락과 몸 추종이 생성된 하나의 디포머 체인으로 구동됩니다.

개인적으로 Live2D 같은 형식은 가능한 한 **변형**으로 효과를 구현해야 한다고 생각하며, 기본 프리셋의 모든 효과는 원본 이미지를 변형해 만들어집니다. 이론적으로는 차분(다른 이미지로 표시 전환)으로 표정을 구현할 수도 있지만, 차분의 남용에는 동의하지 않으며 꼭 필요한 경우에만 사용해야 한다고 봅니다.

![머리 파라미터 공간: 두 예제 캐릭터의 AngleX ±30, AngleY ±20 아홉 가지 조합 자세. 모두 수동 수정 없이 자동 생성됨](docs/imgs/readme/rig-head.webp)

![이목구비 파라미터: 중립, 깜빡임, 웃는 눈, 놀람, 화남, 슬픔 여섯 가지 상태](docs/imgs/readme/rig-face.webp)

### 자동 메시 토폴로지

텍스처 윤곽에 따라 메시를 생성하며, 구멍·가는 연결부·끝부분이 각각 고리를 이룹니다. 파라미터는 전역과 레이어별 두 단계에서 조절할 수 있습니다.

![토폴로지 스트레스 테스트: 원형 구멍 20개, 방사형 슬롯 28개, 6홀 허브, 가는 살 12개, 가늘어지는 덩굴 4개를 담은 합성 레이어에 자동 메시가 정확히 밀착됨. 오른쪽은 부분 확대](docs/imgs/readme/mesh-stress.webp)

![가장자리 링 수와 내부 채우기 파라미터 행렬: 행은 1 / 2 / 3겹 윤곽 링, 열은 계층 푸아송, 적응 쿼드트리, 윤곽 타일링, 삼각 프랙탈 4종 채우기. 각 칸에 정점 수, 삼각형 수, 소요 시간 표시](docs/imgs/readme/mesh-params.webp)

![래핑 파라미터: 간격 2~10픽셀의 머리카락 26가닥에 래핑 폭 0, 3, 8, 20을 적용한 메시. 폭이 클수록 좁은 틈이 한 윤곽으로 합쳐지고 정점이 줄어듦](docs/imgs/readme/mesh-wrap.webp)

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/mesh-real.webp" alt="편집기에서 예제 캐릭터의 긴 웨이브 머리에 생성된 자동 메시"><br><sub><b>실제 소재</b>: 예제 캐릭터의 긴 웨이브 머리. 윤곽이 머리카락 가닥마다 따라갑니다</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/sim-weights-hair.webp" alt="시뮬레이션 모드에서 뒷머리의 고정점 가중치. 위쪽 빨간색이 고정, 아래로 갈수록 파란색으로 변화"><br><sub><b>정점 가중치</b>: 시뮬레이션 모드에서 같은 메시 위에 고정점 가중치를 표시하고 칠합니다(빨강 고정, 파랑 자유)</sub></td>
</tr>
</table>

### p2lrt 런타임 일치성

Rust 런타임이 편집기의 기준 자세와 궤적을 하나씩 재생합니다. 기하, 물리, 시뮬레이션이 모두 일치하며 서로 다른 파일 인코딩에서도 같은 결과를 읽습니다.

![런타임과 편집기 평가기의 일치성: 리그 최대 정점 오차 분포와 물리·시뮬레이션 일치](docs/imgs/readme/runtime-conformance.webp)

![각 호스트에서의 블렌드 모드 일치성: 18종 색상 블렌드 모드, 곱하기 / 스크린 색, 마스크와 반전 마스크, 격리 파츠 그룹, 5종 투명도 합성 모드](docs/imgs/readme/runtime-blend.webp)

## Cubism과의 관계

PSD2Live는 Cubism Editor 없이 실행되며 Cubism 형식과 호환됩니다(대부분의 배포 패키지에는 공식 렌더링·물리와 대조할 수 있는 선택적 Cubism Native 미리보기가 포함됩니다). 각 기능은 Cubism 반영 가능 여부에 따라 세 등급으로 나뉩니다.

| 등급 | 의미 | 예시 |
| :---: | --- | --- |
| **무손실** | Cubism이 네이티브로 지원하거나 편집 과정에만 영향 | 메시, 디포머, 파라미터, 물리, 모션; 브러시, 페인팅, 분할, 자동 생성 |
| **베이크** | Cubism에 없지만 키폼, 파라미터, 진자로 베이크 가능 | 천 / 머리카락 시뮬레이션, 스윙 생성, 기하 모디파이어, 자동 그림자 |
| **런타임 전용** | 베이크 불가. 내장 런타임, 웹, Godot, 래스터 내보내기에서만 동작 | 계획 중인 동적 조명과 스타일화 렌더링([로드맵](docs/ko/ROADMAP.md) 참조) |

`.moc3` / `.cmo3`를 내보낼 때 뒤의 두 등급은 대상 버전(Cubism 3.0 – 5.3)에 맞춰 다운그레이드되며 손실 보고서에 기록됩니다.

## 다운로드

[Releases](https://github.com/tsunehimatoi/psd2live/releases/latest)에서 최신 버전을 받을 수 있으며, 버전별 변경 사항은 [변경 이력](docs/ko/CHANGELOG.md)에서 확인할 수 있습니다.

| 플랫폼 | 패키지 | 설명 |
| --- | --- | --- |
| Windows 10 / 11 x64 | 포터블 ZIP, EXE | Java 런타임 포함 및 GPU 지정 선택 지원, 압축 해제 또는 설치 후 바로 실행. ffmpeg 내장 `-ffmpeg` 버전 별도 제공 |
| Windows 11 ARM64 | 포터블 ZIP, EXE | Java 런타임 포함. Cubism 네이티브 미리보기 미포함(Live2D가 해당 플랫폼용 Cubism Core 미제공), 미리보기는 PSD2Live 런타임 사용 |
| Linux x86_64 / arm64 | Deb, tar.gz | 런타임과 Cubism 네이티브 미리보기 포함(arm64는 실험적), X11 / GLX 및 선택적 네이티브 Wayland 지원. tar.gz 압축 해제 후 `PSD2Live/bin/PSD2Live` 실행 |
| macOS 13 이상 | DMG | Java 런타임 포함, 열어서 "응용 프로그램"으로 드래그. 공증이 없으므로 인터넷에서 받은 뒤 Finder에서 오른쪽 클릭으로 실행 |

<details>
<summary>업그레이드, 제거 및 Linux 안내</summary>

- **업그레이드**: 기존 설치 디렉터리에 그대로 설치하며 경로를 다시 고를 필요가 없습니다. 3.1.x 이하의 EXE / MSI 설치는 자동으로 제거되고 기존 경로를 이어받습니다.
- **제거**: 기본적으로 설정과 작업 공간 데이터를 유지합니다. 제거 시 PSD2Live 데이터를 함께 삭제할지 선택할 수 있습니다. 저장된 프로젝트 파일과 사용자가 설치 디렉터리에 둔 파일은 항상 보존됩니다.
- **Linux**: 네이티브 미리보기는 XWayland 없는 순수 Wayland와 musl(예: Alpine)을 지원하지 않으며, 해당 환경에서는 내장 렌더러로 자동 폴백합니다. 자세한 내용은 [Cubism Native 미리보기](docs/ko/guide/CUBISM_SDK_SETUP.md)를 참고하세요.

</details>

## 빠른 시작

1. **레이어 분리 PSD 준비**. 직접 준비한 소재가 없다면 [TML 예제 ZIP 다운로드](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) 후 압축을 풀어 `tml/psd-input/tml.psd`를 사용합니다.
2. **가져오기와 프리셋 선택**. 시작 페이지에서 **열기**(`.psd2live` / `.psd` / `.cmo3` 지원)를 누르거나 창에 PSD를 끌어다 놓습니다. 가져오기 마법사가 모드 선택(자동 생성 / 수동 리깅), 분할, 부위와 좌우 귀속, 프리셋, 얼굴 스타일을 순서대로 확인합니다. 처음에는 「스타일화(권장)」와 「표준」을 유지하고 「얼굴 스타일」 단계에서 「완료」를 눌러 프로젝트를 만듭니다.
3. **모션 시험과 간단한 수정**. 「미리보기」 작업 공간으로 전환해 **Nod**(끄덕임)나 **Blink**(깜빡임)를 재생한 뒤, 「편집」으로 돌아와 메시 하나를 고르고 「인스펙터」에서 불투명도 슬라이더를 움직여 봅니다.
4. **저장, 다시 열기, 내보내기**. `Ctrl+S`로 `.psd2live`를 저장하고 「파일 → 프로젝트 열기」(`Ctrl+O`)로 같은 파일을 열어 방금 한 수정을 확인합니다. `Ctrl+G`로 Live2D를 내보냅니다. Cubism Editor에서는 `.cmo3`를 열고, Cubism 플레이어는 `.model3.json`에서 전체 폴더를 불러옵니다.

`F1`을 누르면 프로그램 「도움말」에서 인터랙티브 튜토리얼을 열 수 있습니다. 전체 절차와 자주 막히는 부분은 [사용 빠른 안내](docs/ko/guide/USER_GUIDE.md)를 참고하세요. 익힌 뒤에는 [알고리즘 플러그인](docs/ko/guide/ALGORITHM_PLUGINS.md)도 시험해 볼 수 있습니다.

### 소재 준비

자동 생성 품질은 주로 PSD 레이어 분리에 달려 있습니다.

- 흰자, 동공, 위 속눈썹을 분리하고, 동공은 눈꺼풀에 가려진 부분까지 그려 둡니다.
- 입을 벌린 소재를 제공합니다(또는 윗니, 아랫니, 혀를 분리합니다).
- 앞머리와 뒷머리를 나누고 가려지는 영역에 여유를 둡니다.
- 몸은 가급적 정면 직립 자세로 두고, 레이어 효과와 텍스트는 미리 래스터화합니다.

전체 명명표는 [PSD 소재와 명명 규칙](docs/ko/spec/PSD_LAYER_SPEC.md)을 참고하세요. 인식되지 않은 레이어도 유지되며 화면에서 수동으로 유형을 지정할 수 있습니다.

## 내보내기와 재생

| 대상 | 출력 |
| --- | --- |
| **Cubism Editor** | `.cmo3` 모델 프로젝트(모션 포함 시 `.can3` 동봉), 공식 편집기에서 검사 및 마감 |
| **Cubism 런타임** | `.model3.json` + `.moc3` + 텍스처, 물리, 모션 등 파일 묶음. `.model3.json`에서 로드 |
| **VTube Studio** | `.moc3` 파일 묶음과 `.vtube.json`. 얼굴 추적을 표준 파라미터에 매핑, 모션별 핫키 부여 |
| **자체 프로그램 / 엔진 / 웹** | `.p2lrt` 모델. C / C++, .NET, Unity, Godot, Android에 사용하거나 브라우저에서 바로 여는 WebGL 플레이어 페이지 출력 |
| **이미지와 동영상** | PNG 시퀀스, 스프라이트 시트, GIF; APNG, 애니메이션 WebP, MP4, WebM, ProRes 4444(ffmpeg 경유) |
| **PSD** | 현재 자세 기준 레이어 분리 PSD, 또는 생성 레이어가 포함된 원본 PSD |
| **실험적** | Spine 4.2, DragonBones 5.5, glTF 2.0은 CLI로 내보내기; Unity 프리팹은 **파일 → 다른 형식으로 내보내기** |

`Ctrl+G`로 Cubism 형식을 내보내며 대상 버전은 3.0 – 5.3(기본 5.0)을 선택할 수 있습니다. 그 외 형식은 **파일 → 다른 형식으로 내보내기**에 있습니다. 자세한 내용은 [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md)을 참고하세요.

> [!IMPORTANT]
> 작업을 이어가려면 `.psd2live` 프로젝트를 저장하세요. 원본 PSD, 소재, 설정, 모든 편집과 히스토리 분기가 담겨 있습니다. 내보낼 때 함께 나오는 `.psd2live.json`은 진단 보고서일 뿐입니다. 정식 납품 전에는 대상 편집기와 실행 환경에서 확인해야 하며, 지원 범위는 [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md)을 참고하세요.

내장 렌더링에는 공식 SDK가 필요 없습니다. [Cubism Native 미리보기](docs/ko/guide/CUBISM_SDK_SETUP.md)는 공식 런타임의 렌더링과 물리를 대조하기 위한 선택 사항입니다.

## p2lrt 런타임

[`runtime/`](runtime/)은 내보낸 `.p2lrt` 모델을 재생하는 오픈소스(MIT) Rust 런타임입니다. 편집기의 소프트웨어 미리보기도 같은 라이브러리로 평가합니다.

| 항목 | 설명 |
| --- | --- |
| **핵심 평가** | Cubism과 동등한 Warp / Rotation 변형, 블렌드 셰이프, Glue, 파츠 및 그리기 순서, 불투명도와 색상 채널. 편집기 평가와 자세별 일치 |
| **물리와 모션** | `physics3.json` 규격의 진자 물리(바람과 안정화 포함). 최대 16레이어 모션 우선순위 합성, 이벤트와 파츠 / 전체 불투명도 커브 지원. 여러 표정 동시 적용 |
| **절차적 동작** | 깜빡임, 호흡, 시선 추적, 립싱크(오디오 구동 가능). 호스트 계층이 모션 위에 외부 파라미터 중첩 가능 |
| **고급 확장** | 선택 활성화: 관절 런타임 스키닝, 정밀 링크, XPBD 실시간 천·머리카락 및 충돌. 끄면 핵심 평가와 동일한 결과 |
| **렌더링** | 호스트가 헤더의 그리기 규칙대로 직접 그리거나, 내장 소프트웨어 렌더러 `p2l_render`로 RGBA 이미지 출력. 모든 블렌드 모드, 마스크, 격리 그룹, 컬링 지원 |
| **호스트 통합** | 읽기 전용 모델을 다중 인스턴스가 공유. 단계별 갱신, 히트 영역, 로그, 사용자 정의 메모리 할당자 지원. 내부 오류는 해당 핸들만 무효화 |
| **파일 형식** | `.p2lrt` 2.0 청크 컨테이너. 핵심 청크는 moc3와 1:1 대응하며 확장 청크는 선택. deflate / zstd 압축, 결정적 쓰기 지원 |
| **연동 방식** | C / C++ [`p2l_runtime.h`](runtime/include/p2l_runtime.h)(Unreal 사용 가능), .NET / Unity 바인딩, Android, WebAssembly 웹 플레이어, Godot 4 노드 `P2LCharacter`([`runtime/godot/`](runtime/godot/)). [기타 언어 및 플랫폼](runtime/bindings/README.md) 참조 |

<table>
<tr>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-web.webp" alt="브라우저에서 예제 캐릭터를 재생하는 웹 플레이어, 아래에 모션·표정·립싱크 컨트롤"><br><sub>웹 플레이어(WebAssembly + WebGL)</sub></td>
<td width="50%" align="center"><img src="docs/imgs/readme/runtime-godot.webp" alt="Godot 4의 P2LCharacter 노드에서 표시되는 예제 캐릭터"><br><sub>Godot 4 노드</sub></td>
</tr>
</table>

형식과 평가 규칙은 [런타임](docs/ko/spec/RUNTIME.md)과 [`.p2lrt` 2.0 형식](docs/ko/spec/P2LRT_V2.md)을 참고하세요.

## Agent 연결(MCP)

1. MCP 서버는 기본적으로 켜져 있으며 PSD2Live 실행 시 `http://127.0.0.1:23871/mcp`에서 대기합니다. **설정 → MCP**(제목 표시줄 오른쪽 톱니바퀴)에서 끄거나 포트, 액세스 토큰, 공개 도구 세트(기본 간소화)를 설정할 수 있습니다. 액세스 토큰은 로컬 사용자 환경설정에 저장됩니다.
2. 호스트에 맞는 명령이나 설정(Claude Code, Codex, 범용 JSON)을 복사합니다. Stdio만 지원하는 호스트는 [`tools/mcp_proxy.py`](tools/mcp_proxy.py)를 사용합니다.
3. Agent가 먼저 `workspace_overview`로 프로젝트 개요를 읽고 `workspace_inspect`로 개별 객체를 확인하게 합니다. 도구 목록에 없는 작업은 `workspace_list_operations`로 찾고 `workspace_call`로 호출합니다.

여러 편집은 `workspace_apply_edits`로 원자적 커밋하거나 `workspace_preview_edits`로 먼저 시뮬레이션할 수 있습니다. 인터페이스 설명은 [MCP 사용 및 인터페이스](docs/ko/agent/MCP_AUTHORING.md), 모디파이어 스택 사용법은 [프리셋과 모디파이어](docs/ko/guide/MODIFIERS.md)를 참고하세요.

> [!NOTE]
> MCP 자체는 이미지를 생성하지 않으므로, 새 소재를 추가하려면 호스트에 이미지 생성 기능이 있어야 합니다.

## 소스에서 빌드

JDK 25이 필요하며(Windows 배포판은 JetBrains Runtime 25 사용, [개발과 명령줄](docs/ko/guide/DEVELOPMENT.md) 참조), Gradle은 저장소 내장 Wrapper를 사용합니다. Rust(cargo, rustc 1.87 이상)가 설치되어 있으면 Rust 런타임도 함께 빌드되며, cargo가 없으면 내장 평가기로 폴백합니다. macOS 13 이상에서는 `./gradlew packageDmg`로 런타임 포함 DMG를 만듭니다.

```bash
# GUI 실행 (Windows: .\gradlew.bat run 또는 run-gui.bat)
./gradlew run

# 명령줄에서 PSD로 모델 바로 생성
python tools/examples/fetch.py --case tml
./gradlew run --args="--input examples/tml/psd-input/tml.psd --output build/example-output"

# 프로젝트를 다른 형식으로 내보내기 (예: GIF)
./gradlew run --args="export model.psd2live --target gif --set clip=Nod"

# 테스트 실행 / 현재 플랫폼 설치 패키지 빌드
./gradlew test
./gradlew packageDistributionForCurrentOS
```

소스 빌드는 기본적으로 내장 렌더링을 사용하며, 공식 Cubism SDK는 직접 확보해 브리지 라이브러리를 별도로 빌드해야 합니다. 전체 CLI 옵션, 패키징 방법, 네이티브 미리보기 빌드는 [개발과 명령줄](docs/ko/guide/DEVELOPMENT.md)을 참고하세요.

## 문서

| 입문 | 리깅과 애니메이션 | 레퍼런스 |
| --- | --- | --- |
| [사용 빠른 안내](docs/ko/guide/USER_GUIDE.md) | [스켈레톤과 포즈](docs/ko/guide/SKELETON.md) | [PSD 소재와 명명 규칙](docs/ko/spec/PSD_LAYER_SPEC.md) |
| [캔버스 편집](docs/ko/guide/CANVAS_EDITOR.md) | [스윙 생성](docs/ko/guide/SWING.md) | [디포머와 파라미터](docs/ko/spec/DEFORMER_AND_PARAMETER_SPEC.md) |
| [소재와 Layout](docs/ko/guide/LAYOUT.md) | [물리](docs/ko/guide/PHYSICS.md) | [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md) |
| [전후 분리](docs/ko/guide/DEPTH_SPLIT.md) | [시뮬레이션과 베이크](docs/ko/guide/SIMULATION.md) | [런타임](docs/ko/spec/RUNTIME.md) · [`.p2lrt` 2.0](docs/ko/spec/P2LRT_V2.md) |
| [애니메이션 녹화, 템플릿 및 베이크](docs/ko/guide/ANIMATION.md) | [알고리즘 플러그인](docs/ko/guide/ALGORITHM_PLUGINS.md) | [프로젝트 형식](docs/ko/spec/PROJECT_FORMAT.md) · [문서 계층](docs/ko/spec/DOCUMENT_LAYER.md) |
| [프리셋과 모디파이어](docs/ko/guide/MODIFIERS.md) | [MCP 사용 및 인터페이스](docs/ko/agent/MCP_AUTHORING.md) | [알고리즘 플러그인 프로토콜](docs/ko/spec/ALGORITHM_PLUGIN_PROTOCOL.md) |
| [개발과 명령줄](docs/ko/guide/DEVELOPMENT.md) | | [Rig 프리셋 아키텍처](docs/ko/spec/RIG_PRESETS.md) |

전체 문서는 [문서 목록](docs/ko/README.md), 예제 소재·프로젝트·제작 사례·프롬프트·스킬은 [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples), 향후 방향은 [로드맵](docs/ko/ROADMAP.md)에서 확인할 수 있습니다.

## 기여하기

이슈 제보, 재현 가능한 PSD, 문서 수정, 코드 개선을 환영합니다.

[예제 저장소 투고](https://github.com/tsunehimatoi/psd2live-examples/issues/new/choose)로 소재, 프로젝트, 제작 노하우, 프롬프트, 스킬을 공유해 주셔도 좋습니다.

- **문제 제보**: 버전, 운영체제, 재현 단계, 기대 결과와 실제 결과, 로그 패널의 관련 기록을 함께 첨부해 주세요.
- **코드 제출**: 변경과 관련된 테스트(`./gradlew test`)를 먼저 실행하세요. 새 편집 기능은 프로젝트에 저장되고 다시 열었을 때 재생되어야 합니다([개발과 명령줄](docs/ko/guide/DEVELOPMENT.md) 참조).

## 라이선스

| 구성 | 라이선스 |
| --- | --- |
| 앱 본체, 엔진 `umamo`, IR 브리지 `umamo-ir-bridge`, 알고리즘 계약 및 내장 알고리즘 모듈(`algorithm-api`, `algorithm-worker`, `algorithms/*`), Cubism 및 PSD 내보내기 대상(`targets/cubism`, `targets/psd`) | [GPL-3.0](LICENSE) |
| 중립 리그 IR `format-model`, 참조 평가기 `format-eval`, 내보내기 컴파일 프레임워크 `format-compile`, 기타 내보내기 대상(`targets/raster`, `targets/runtime`, `targets/web`, `targets/spine`, `targets/dragonbones`, `targets/gltf`, `targets/unity`), Rust 런타임 `runtime/`(`runtime/godot/` 포함) | MIT(개별 재사용 가능) |

애플리케이션 전체는 GPL-3.0으로 배포되며, 각 모듈의 라이선스는 해당 `LICENSE`와 [내보내기 대상](docs/ko/spec/EXPORT_TARGETS.md)을 참고하세요. 서드파티 구성 요소는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), 예제 소재의 사용 조건은 각 안내를 따릅니다.

<sub>PSD2Live는 독립 프로젝트이며 Live2D Inc.와 제휴하거나 후원을 받지 않습니다. 본 저장소는 Live2D Cubism SDK의 독점 구성 요소를 포함하거나 배포하지 않습니다. Live2D와 Cubism은 Live2D Inc.의 상표입니다.</sub>
