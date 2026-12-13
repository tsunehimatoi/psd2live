<div align="center">

<!-- lang: zh en ko ja -->
> [中文](README.md) · [English](README.en.md) · **한국어** · [日本語](README.ja.md)

<img src="docs/branding/psd2live-icon-mesh.png" width="112" alt="PSD2Live 아이콘">

# PSD2Live

**오픈소스 2D 캐릭터 리깅 및 애니메이션 편집기**

레이어가 나뉜 PSD에서 움직이는 초안을 자동으로 만들고, 같은 작업 공간에서 형태 수정, 스켈레톤 리깅, 물리·시뮬레이션, 애니메이션 편집까지 마친 뒤,<br>
Cubism, VTube Studio, 내장 런타임, 웹, 게임 엔진, 동영상으로 내보냅니다.

[![Release](https://img.shields.io/github/v/release/tsunehimatoi/psd2live?label=%EB%8B%A4%EC%9A%B4%EB%A1%9C%EB%93%9C)](https://github.com/tsunehimatoi/psd2live/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0%20%2F%20MIT-blue)](#라이선스)
[![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20Linux%20%7C%20macOS-lightgrey)](#다운로드)
[![Cubism](https://img.shields.io/badge/Cubism-3.0%20%E2%80%93%205.3-ff6b9d)](#내보내기와-재생)
[![MCP](https://img.shields.io/badge/MCP-Local%20Server-8a63d2)](#agent-연결mcp)

[다운로드](https://github.com/tsunehimatoi/psd2live/releases/latest) · [빠른 시작](#빠른-시작) · [문서](docs/ko/README.md) · [변경 이력](docs/ko/CHANGELOG.md) · [로드맵](docs/ko/ROADMAP.md)

</div>

PSD2Live는 완전한 2D 캐릭터 리깅 도구 체인입니다. 레이어가 나뉜 PSD에서 메시, 디포머, 파라미터, 모션, 물리를 자동으로 생성하고 데스크톱 편집기에서 정교하게 다듬은 뒤, Cubism, 내장 런타임 p2lrt, 다양한 범용 형식으로 컴파일합니다. 자체 평가 엔진, 프로젝트 형식, 분기 히스토리를 갖추고 있으며, 원클릭 생성은 시작점일 뿐 모든 수동 수정은 재생 가능한 편집으로 저장되어 다시 생성해도 그대로 유지됩니다.

> [!NOTE]
> Cubism은 주요 내보내기 대상일 뿐 기능의 한계가 아닙니다. 스켈레톤, 2D 시뮬레이션, 비파괴 모디파이어처럼 Cubism에 없는 기능도 내보낼 때 네이티브 디포머, 파라미터, 키폼, 진자로 베이크됩니다. 완성된 모델은 PSD2Live에 의존하지 않습니다.

## 이런 분께 맞습니다

| 상황 | PSD2Live가 할 수 있는 일 |
| --- | --- |
| **기초가 없어도 움직이는 모델이 필요할 때** | 명명 규칙에 맞춰 레이어를 나누고 불러와 프리셋을 고르면, 몇 분 만에 대기·깜빡임·끄덕임·머리카락 물리가 포함된 모델을 얻어 VTube Studio나 웹으로 바로 내보낼 수 있습니다 |
| **모델링이 익숙하지 않아 AI에 맡기고 싶을 때** | 로컬 MCP 서버로 Claude Code, Codex 등의 Agent가 프로젝트를 직접 읽고 수정합니다. 모든 단계가 같은 히스토리에 기록되어 화면에서 확인하고 실행 취소할 수 있습니다 |
| **경험이 있어 반복 작업을 줄이고 싶을 때** | 메시, 디포머 체인, 이목구비 파라미터, 그림자, 물리를 한 번에 생성한 뒤 캔버스에서 항목별로 다듬습니다. 수동 수정은 재생 가능한 편집으로 남아 재생성 후에도 유지됩니다 |
| **오픈소스 대안이 필요할 때** | 편집기, 엔진, 프로젝트 형식이 모두 오픈소스이며, 공식 SDK 없이도 `.moc3` / `.cmo3`를 편집·미리보기·내보내기할 수 있습니다 |
| **Cubism 기능만으로 부족할 때** | 스켈레톤과 IK, 2D 천·머리카락 시뮬레이션, 월드 조명 그림자, 모디파이어와 사용자 정의 알고리즘 플러그인을 사용하며, 내보낼 때 네이티브 구조로 베이크합니다 |
| **내 프로그램에 캐릭터를 넣고 싶을 때** | 오픈소스 Rust 런타임 p2lrt를 C / C++, .NET, Android, 웹, Godot에 연동할 수 있으며 소프트웨어 렌더러를 내장합니다. 동영상, 시퀀스 이미지, Spine, glTF, Unity(실험적) 내보내기도 지원합니다 |

## 핵심 기능

| 모듈 | 기능 |
| --- | --- |
| **자동 생성** | 한국어 / 중국어 / 영어 / 일본어 레이어 이름 인식. 적응형 메시, 머리·몸 디포머 체인, 이목구비 파라미터, 대기 / 깜빡임 / 끄덕임 / 고개 흔들기 모션, 머리카락 물리와 천 시뮬레이션 |
| **월드 조명과 그림자** | 월드 광원 구체(방위각, 고도각, 스타일, 자동 피부색), 투영 그림자와 형태 그림자 자동 생성, 수동 조정 및 고정 지원. 소프트 마스크가 미리보기·래스터·런타임에서 일치 |
| **캔버스 편집** | 선택, 변형, 편집, 시뮬레이션, 스켈레톤, 페인팅, 미리보기 7가지 모드. 변형 브러시, 메시 토폴로지 편집, 전후 분리, Warp / Rotation, Glue. 페인팅은 선택 영역, 단색 윤곽 채우기, 외곽선 그리기, 적용 시 메시 재구축 지원 |
| **모디파이어와 플러그인** | 결정적 DAG 병렬 평가를 지원하는 비파괴 모디파이어 스택, 프로세스 내 핫플러그 JVM·WebAssembly 샌드박스·격리 외부 AI/Python 통합 3모드 플러그인, v3 프로젝트 경량 내장, SHA-256 신뢰 검증 및 명시적·가역적 업그레이드 지원 |
| **스켈레톤과 시뮬레이션** | 자동 골격, FK / IK, 프리셋 모션. XPBD 천·머리카락 시뮬레이션, 캔버스 캡슐 장애물과 천 결 방향 그리기 지원. 모두 Cubism 네이티브 구조로 베이크 |
| **애니메이션과 물리** | 타임라인, 키프레임, 커브. 파라미터 컨트롤러 녹화, 애니메이션 템플릿 리매핑. 모델 물리와 로컬 WAV 오디오 립싱크를 편집 가능한 트랙으로 베이크. 시각적 진자 편집, Cubism Native Framework와 일치하는 평가 |
| **텍스처** | 텍스처 아틀라스 배치, 레이어별 텍스처 밀도, SVG 벡터 고해상도화 및 파츠 분할 |
| **컴파일과 내보내기** | 모든 대상이 동일한 중립 리그 IR에서 컴파일되며, 매번 손실 보고서를 출력 |
| **p2lrt 런타임** | 오픈소스 Rust 런타임: C ABI, 소프트웨어 렌더러, WebAssembly 웹 플레이어, Godot 4 노드, .NET 및 Android 빌드. 편집기 평가와 자세별 일치 |
| **Agent(MCP)** | 로컬 MCP 서버, UI와 동일한 편집 명령 및 히스토리 공유, 원자적 일괄 커밋과 미리보기(드라이런) 지원 |

## 기능 검증

아래 이미지는 [예제 저장소](https://github.com/tsunehimatoi/psd2live-examples)의 PSD 두 개(무릎 테스트와 몸 움직임 애니메이션은 긴 다리 캐릭터 프로젝트 별도 사용)를 바탕으로 제작했습니다. 두 예제 모두 가져올 때 「완전」 프리셋을 선택해 수동 수정 없이 생성했으며, 머리카락과 치마 자락은 베이크된 시뮬레이션입니다. 테스트 이미지는 CLI 내보내기 결과로 생성했고, 화면 스크린샷은 실제 편집기 창의 렌더링 프레임입니다.

### 편집기

<table>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-animation.webp" alt="애니메이션 작업 공간: 모션 목록, 미리보기 캔버스, 파라미터 패널, 애니메이션 편집기의 파라미터 트랙"><br><sub><b>애니메이션</b>: 모션 목록, 타임라인, 커브 편집. 재생 헤드에 맞춰 미리보기와 파라미터가 동기화됩니다</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/skeleton-ds.webp" alt="스켈레톤 모드: 자동 추론된 몸통, 사지, 꼬리 골격이 캐릭터 위에 겹쳐 표시됨"><br><sub><b>스켈레톤</b>: 캔버스에서 관절 조정, FK / IK 포징</sub></td>
</tr>
<tr>
<td width="50%" valign="top"><img src="docs/imgs/readme/workspace-texture.webp" alt="텍스처 작업 공간: 텍스처 아틀라스 페이지의 타일 배치, 모델 미리보기, 텍스처 패널"><br><sub><b>텍스처</b>: 텍스처 아틀라스에 파츠를 배치하고 레이어별 밀도를 설정합니다</sub></td>
<td width="50%" valign="top"><img src="docs/imgs/readme/start-screen.webp" alt="시작 페이지: 왼쪽 탐색, 가운데 프리셋과 최근 파일, 오른쪽 속성"><br><sub><b>시작</b>: 프리셋을 고른 뒤 PSD를 끌어다 놓아 원클릭 생성하거나, Layout 프로젝트를 새로 만들고 최근 프로젝트를 엽니다</sub></td>
</tr>
</table>

### 물리와 시뮬레이션

몸 각도를 상하, 좌우, 타원 궤도로 한 바퀴씩 움직입니다. 머리카락, 치마, 소매, 리본은 베이크된 시뮬레이션이 이끌어 상하·회전 움직임에 따라 지연되며 흔들리고, 멈춘 뒤 되돌아옵니다. 왼쪽은 각 파츠의 pin 가중치입니다. 1은 몸을 그대로 따라가고, 0은 완전히 자유로우며, 중간 값은 비율에 따라 당겨집니다.

<p align="center"><img src="docs/imgs/readme/star-orbit.webp" alt="왼쪽: 각 시뮬레이션 파츠(뒷머리, 앞머리, 치마, 소매, 리본)의 pin 가중치. 오른쪽: 몸 각도가 캐릭터를 상하, 좌우, 타원으로 움직이고 머리카락과 천이 지연되며 흔들림" width="785"></p>

<p align="center"><img src="docs/imgs/readme/sim-skirt.webp" alt="치마 자락 클로즈업: 동일한 몸 X / Y 움직임에서 왼쪽은 시뮬레이션을 꺼 치마가 굳은 채 몸을 따라가고, 오른쪽은 베이크된 천 시뮬레이션을 켜 지연과 되돌림이 나타남" width="660"></p>

### 자동 리깅

불러오는 즉시 완전한 머리와 이목구비 리그가 만들어집니다. 얼굴 Warp, 이목구비 평면, 머리카락과 몸 추종이 생성된 하나의 디포머 체인으로 구동됩니다.

![머리 파라미터 공간: 두 예제 캐릭터의 AngleX ±45, AngleY ±30 아홉 가지 조합 자세. 모두 수동 수정 없이 자동 생성됨](docs/imgs/readme/rig-head.webp)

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

### 자동 스켈레톤

레이어 태그로 몸통, 사지, 꼬리를 추론하며 스켈레톤은 네이티브 디포머와 키폼으로 베이크됩니다. 무릎과 팔꿈치는 인체 관절에 맞춰 바깥쪽 윤곽이 돌출되고 안쪽이 접히며, 허벅지 강체 구간이 종아리를 따라 밀리지 않습니다. 같은 프리셋 모션이 서로 다른 체형에 맞춰 적용됩니다.

![무릎 관절 굽힘 테스트: 긴 다리 캐릭터의 한쪽 종아리를 0°, 60°, 120° 굽힌 모습과 0°, 30°, 120° 무릎 확대. 바깥쪽 무릎 윤곽과 안쪽 접힘 확인](docs/imgs/readme/rig-knee.webp)

![스켈레톤 프리셋 자세: 두 예제 캐릭터의 정지 및 손 흔들기, 환호, 쪼그려 앉기, 무게중심 이동, 수줍음, 고개 갸웃 여섯 가지 프리셋 모션 최대 진폭 자세](docs/imgs/readme/rig-body.webp)

### p2lrt 런타임 일치성

Rust 런타임이 편집기의 기준 자세와 궤적을 하나씩 재생합니다. 기하, 물리, 시뮬레이션이 모두 일치하며 서로 다른 파일 인코딩에서도 같은 결과를 읽습니다.

![런타임과 편집기 평가기의 일치성: 리그 최대 정점 오차 분포와 물리·시뮬레이션 일치](docs/imgs/readme/runtime-conformance.webp)

![각 호스트에서의 블렌드 모드 일치성: 18종 색상 블렌드 모드, 곱하기 / 스크린 색, 마스크와 반전 마스크, 격리 파츠 그룹, 5종 투명도 합성 모드](docs/imgs/readme/runtime-blend.webp)

## Cubism과의 관계

PSD2Live는 Cubism Editor나 SDK 없이 실행되지만 Cubism 형식과 호환됩니다. 각 기능은 Cubism 반영 가능 여부에 따라 세 등급으로 나뉩니다.

| 등급 | 의미 | 예시 |
| :---: | --- | --- |
| **무손실** | Cubism이 네이티브로 지원하거나 편집 과정에만 영향 | 메시, 디포머, 파라미터, 물리, 모션; 브러시, 분할, 자동 생성 |
| **베이크** | Cubism에 없지만 키폼, 파라미터, 진자로 베이크 가능 | 스켈레톤과 IK, 천 / 머리카락 시뮬레이션, 스윙 생성, 기하 모디파이어, 자동 그림자 |
| **런타임 전용** | 베이크 불가. 내장 런타임, 웹, Godot, 래스터 내보내기에서만 동작 | 계획 중인 동적 조명과 스타일화 렌더링([로드맵](docs/ko/ROADMAP.md) 참조) |

`.moc3` / `.cmo3`를 내보낼 때 뒤의 두 등급은 대상 버전(Cubism 3.0 – 5.3)에 맞춰 다운그레이드되며 손실 보고서에 기록됩니다.

## 다운로드

[Releases](https://github.com/tsunehimatoi/psd2live/releases/latest)에서 최신 버전을 받을 수 있으며, 버전별 변경 사항은 [변경 이력](docs/ko/CHANGELOG.md)에서 확인할 수 있습니다.

| 플랫폼 | 패키지 | 설명 |
| --- | --- | --- |
| Windows 10 / 11 x64 | 포터블 ZIP, EXE | Java 런타임 포함, 압축 해제 또는 설치 후 바로 실행. ffmpeg 내장 `-ffmpeg` 버전 별도 제공 |
| Windows 11 ARM64 | 포터블 ZIP, EXE | Java 런타임 포함. Cubism 네이티브 미리보기 미포함(Live2D가 해당 플랫폼용 Cubism Core 미제공), 미리보기는 PSD2Live 런타임 사용 |
| Linux x86_64 / arm64 | Deb, tar.gz | 런타임과 Cubism 네이티브 미리보기 포함(arm64는 실험적), X11 / GLX 필요(XWayland 사용 가능). tar.gz 압축 해제 후 `PSD2Live/bin/PSD2Live` 실행 |
| macOS 13 이상 | DMG | Java 런타임 포함, 열어서 "응용 프로그램"으로 드래그. 공증이 없으므로 인터넷에서 받은 뒤 Finder에서 오른쪽 클릭으로 실행 |

<details>
<summary>업그레이드, 제거 및 Linux 안내</summary>

- **업그레이드**: 기존 설치 디렉터리에 그대로 설치하며 경로를 다시 고를 필요가 없습니다. 3.1.x 이하의 EXE / MSI 설치는 자동으로 제거되고 기존 경로를 이어받습니다.
- **제거**: 기본적으로 설정과 작업 공간 데이터를 유지합니다. 제거 시 PSD2Live 데이터를 함께 삭제할지 선택할 수 있습니다. 저장된 프로젝트 파일과 사용자가 설치 디렉터리에 둔 파일은 항상 보존됩니다.
- **Linux**: 네이티브 미리보기는 XWayland 없는 순수 Wayland와 musl(예: Alpine)을 지원하지 않으며, 해당 환경에서는 내장 렌더러로 자동 폴백합니다. 자세한 내용은 [Cubism Native 미리보기](docs/ko/guide/CUBISM_SDK_SETUP.md)를 참고하세요.

</details>

## 빠른 시작

1. **레이어 분리 PSD 준비**. 직접 준비한 소재가 없다면 [TML 예제 ZIP 다운로드](https://github.com/tsunehimatoi/psd2live-examples/releases/download/assets-v1/tml-1.0.0.zip) 후 압축을 풀어 `tml/psd-input/tml.psd`를 사용합니다.
2. **가져오기와 프리셋 선택**. 「시작 → PSD에서 생성」에서 「PSD 가져오기…」를 누르거나 창에 PSD를 끌어다 놓습니다. 가져오기 마법사가 분할, 부위와 좌우 귀속, 프리셋, 얼굴 스타일을 순서대로 확인합니다. 처음에는 「스타일화(권장)」와 「표준」을 유지하고 「얼굴 스타일」 단계에서 「완료」를 눌러 프로젝트를 만듭니다.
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
