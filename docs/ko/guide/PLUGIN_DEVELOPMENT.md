# 알고리즘 플러그인 개발 및 핫 리로드 가이드

**플러그인 개발자**와 **AI 코딩 에이전트**를 위해 런타임 선택, 다국어 개발, 핫 리로드 반복, 패키징 및 신뢰 모델을 정리합니다.

> 기존 플러그인 설치·사용만 필요하다면 [알고리즘 플러그인](ALGORITHM_PLUGINS.md)을, 와이어 스키마와 바이너리 프레임 규격은 [알고리즘 플러그인 프로토콜](../spec/ALGORITHM_PLUGIN_PROTOCOL.md)을 참고하세요.

---

## 1. 런타임 모드 선택

| 런타임 모드(`runtimeMode`) | 대표 언어 / 용도 | 격리 및 성능 | v3 자동 내장(≤10 MB) | 권장 용도 |
| --- | --- | --- | --- | --- |
| **`jvm-inprocess-v1`** | Kotlin / Java 지오메트리·수치 알고리즘 | 호스트 인프로세스 자식 우선 `URLClassLoader` + Windows Shadow Copy(파일 잠금 회피) | 예 | 최저 지연, `:algorithm-api`·`:format-model` 직접 재사용 |
| **`wasm-inprocess-v1`** | Rust / C / C++ / AssemblyScript `.wasm` | 순수 JVM Chicory 인터프리터 메모리 실행(호스트 임포트·파일 잠금 없음) | 예 | 크로스 플랫폼 배포, 고격리 경량 알고리즘 |
| **`external-service-v1`** | Python / PyTorch / ONNX / GPU 추론 | 독립 자식 프로세스 격리(충돌·VRAM OOM이 호스트에 영향 없음) | 아니오(보통 `external-only`) | 중량 AI 추론 또는 독립 Python/네이티브 환경 |
| **기존 외부 워커**(생략 또는 `jvm-worker`) | Rust / Python / C / C++ / C# / Kotlin 프로세스 | 상주 자식 프로세스 풀(`protocol: 2` 바이너리 프레임 / `protocol: 1` NDJSON) | 크기별 상이 | `extensions/plugin-sdk/` 기반 빠른 다국어 프로토타입 |

---

## 2. 개발 워크플로: 스캐폴드에서 패키징까지

### 2.1 호스트 계약 및 SDK 확인

MCP `plugin_dev(op=contract)`로 다음을 한 번에 조회합니다:

- `host_api_version`, 지원 `protocol`(`1..2`), `context_version`(`1..2`);
- 로컬 JDK 25+ / Gradle 감지 상태;
- 호스트 SDK JAR 스테이징 경로(`~/.psd2live/extensions/plugin-sdk/<host_api_version>/`, `-Dpsd2live.sdkDir` / `PSD2LIVE_SDK_DIR`로 변경 가능);
- 지원 `targets`, `components`, `config_schema_keywords`, `ui_field_types`, `minimal_example`.

### 2.2 경로 A: Kotlin 관리 빌드(`managed_build`)

1. **스캐폴드**: `plugin_dev(op=scaffold)`로 빈 디렉터리에 독립 Gradle 프로젝트 생성(`plugin-meta.json`, `PluginWorker.kt`, `workerJar`, `pluginPackage` 태스크).
   > 참고: 기본 스캐폴드는 외부 JVM 워커(`protocol: 1`, `worker.jar`)용입니다. `jvm-inprocess-v1`은 `InProcessModifierModule`을 구현하고 `plugin.json`에 `runtimeMode: "jvm-inprocess-v1"`과 `entrypointClass`를 선언합니다.
2. **개발 소스 등록**: `plugin_dev(op=register, mode="managed_build", profile_id="custom-plugin")`로 결정적 `source_id`를 `~/.psd2live/dev-sources.json`에 저장.
3. **빌드**: `plugin_dev(op=build)`(비동기 작업)가 `pluginPackage --no-daemon`을 실행하고 SHA-256 검증 후 `CANDIDATE` 아티팩트(`art_<digest>`)를 봉인합니다.

### 2.3 경로 B: 다국어 사전 빌드 패키지(`built_package`: Rust / Python / WASM / C / C++ / C#)

1. **SDK 및 예제**: [`extensions/plugin-sdk/`](../../../extensions/plugin-sdk/README.md)(Python / Rust SDK 및 `pack.py`), [`extensions/examples/`](../../../extensions/examples/README.md)(6개 언어 예제 및 테스트 하니스), `extensions/native-core/`(Rust 멀티 알고리즘 참조 구현).
2. **패키징**: `python extensions/plugin-sdk/pack.py <dir>`로 SHA-256 맵이 포함된 `plugin.json`과 `.zip` 생성.
3. **로컬 프로토콜 테스트**: `python extensions/examples/test_fade.py -- <cmd>`로 프레임 및 출력 명령 검증.
4. **개발 소스 등록**: `plugin_dev(op=register, mode="built_package", path="<dir-or-zip>")`로 아래 핫 리로드 루프에 연결.

---

## 3. 플러그인 핫 리로드 및 실시간 반복

PSD2Live는 **백그라운드 파일 감시기를 실행하지 않습니다**. 모든 리로드는 명시적 명령으로 구동되어 빌드 원자성, 실행취소 가능성, 실패 시 깔끔한 롤백을 보장합니다.

```mermaid
flowchart LR
    A["소스 수정"] --> B["plugin_dev(op=build)<br/>CANDIDATE 봉인"]
    B --> C["modifier(op=code_plan)<br/>능력/의존/Schema 검증<br/>plan_token 발급 (5분)"]
    C --> D["modifier(op=code_apply)<br/>executionGeneration 증가<br/>단일 히스토리 노드 전환"]
    D --> E["view_render 검증"]
    E -->|롤백| F["Ctrl+Z / history_checkout<br/>이전 버전 무손실 복원"]
    E -->|반복| A
```

### 3.1 MCP 4단계 핫 리로드 루프

1. **새 아티팩트 빌드**: `plugin_dev(op=build, source_id="...")`
   - 불변 `artifact_id`(`CANDIDATE`, 24시간 유지) 생성. 실패 시 구조화된 진단과 `~/.psd2live/dev-logs/<sourceId>-<ts>.log` 반환.
2. **전환 계획 생성**: `modifier(op=code_plan, artifact_id="...", instance_ids=[...])`
   - `appliedCapabilities` 접두사, 의존 폐포, 타입/버전/타깃, `configSchema`를 검증하고 HMAC-SHA256 서명 `plan_token`(5분 유효) 반환.
3. **원자적 적용**: `modifier(op=code_apply, state="...", plan_token="...", request_id="...")`
   - `executionGeneration`을 증가시키고 단일 CAS 히스토리 노드에서 `modifier_rebind`와 리플레이를 실행. 성공 시 영구 **`ADOPTED`**로 승격.
4. **검증 또는 롤백**: `view_render`로 확인하고 필요 시 `history_checkout`으로 되돌리거나 1단계부터 반복.

### 3.2 GUI 실시간 업데이트 흐름

- **개발 아티팩트 추가**: **모디파이어 스택 → 프리셋 추가 → 커스텀 확장**에서 선택.
- **코드 업데이트**: 모디파이어 카드의 **코드 업데이트…**에서 개발 소스를 선택하고(같은 `pluginId`의 모든 인스턴스 일괄 갱신 가능) **빌드 및 적용** 클릭.
- **관리**: **설정 → 알고리즘 플러그인**에서 개발 소스 **연결 해제** 및 `candidate` / `adopted` 아티팩트 확인.

### 3.3 잠금 및 잔류 프로세스 방지 메커니즘

- **`jvm-inprocess-v1`**: 로드 전 JAR과 `libs/*.jar`를 임시 디렉터리로 Shadow Copy해 Windows 파일 잠금을 피하고 참조 카운트 + 지연 닫기로 안전하게 언로드합니다.
- **`wasm-inprocess-v1`**: `.wasm`을 메모리에 한 번에 읽어 불변 `WasmModule`로 실행(파일 잠금 없음).
- **`external-service-v1` 및 외부 워커**: `(storeRoot, protocol, command, files, dependencies, executionGeneration, extraEnvironment)` 키로 프로세스 풀을 관리해 코드 변경 시 새 프로세스를 기동하고 이전 세션은 비동기 퇴역합니다.

---

## 4. 배포·신뢰 모델·테스트

1. **배포용 `.zip` 내보내기**: `plugin_dev(op=export, ...)` 또는 `python extensions/plugin-sdk/pack.py <dir>`.
2. **설치 전 검사**: `plugin_inspect`로 코드 실행 없이 매니페스트·SHA-256·의존성/충돌 검증.
3. **신뢰 및 v3 내장**: 로컬 개발 빌드는 `DEV_LOCAL`(타 환경에서는 `UNTRUSTED`). ≤10 MB 비내장 플러그인은 v3 프로젝트에 자동 내장되며 수신자는 **구체화 모드**로 안전하게 연 뒤 명시적으로 **신뢰 및 활성화**를 선택합니다.
4. **저장소 수락 테스트**: `./gradlew test pluginBuildTest`.

---

관련: [알고리즘 플러그인](ALGORITHM_PLUGINS.md) · [알고리즘 플러그인 프로토콜](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 저작 가이드](../agent/MCP_AUTHORING.md) · [`extensions/plugin-sdk/README.md`](../../../extensions/plugin-sdk/README.md)
