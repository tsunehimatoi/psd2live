<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/ALGORITHM_PLUGINS.md) · [English](../../en/guide/ALGORITHM_PLUGINS.md) · **한국어** · [日本語](../../ja/guide/ALGORITHM_PLUGINS.md)

# 알고리즘 플러그인

[문서 목록](../README.md) · [사용 가이드](USER_GUIDE.md) · [플러그인 프로토콜 및 계약](../spec/ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 인터페이스](../agent/MCP_AUTHORING.md)

프리셋의 각 모디파이어는 알고리즘 플러그인으로 평가됩니다. 내장 및 경량 JVM 플러그인은 프로세스 내에서 핫플러그로 실행되고, WebAssembly 플러그인은 파일·네트워크 권한이 없는 메모리 샌드박스에서 실행되며, 대형 AI·Python·GPU 플러그인은 격리된 외부 프로세스에서 동작합니다. 하나의 설치 패키지에 여러 알고리즘을 담을 수 있습니다.

---

## 1. 플러그인 설치 및 관리

**설정 → 알고리즘 플러그인**에서 세 가지 방식으로 설치할 수 있습니다.

- **ZIP 패키지**: **찾아보기**로 신뢰할 수 있는 `.zip` 파일을 선택한 뒤 **설치**를 클릭합니다.
- **로컬 폴더**: 이미 빌드된 플러그인 폴더 경로를 직접 입력합니다.
- **Git 주소**: `https://`, `ssh://`, `git://`를 지원하며 브랜치, 태그 또는 전체 커밋 해시를 지정할 수 있습니다. 저장소 루트는 빌드 완료된 플러그인 패키지여야 합니다(서브모듈 체크아웃, 설치 스크립트 실행, 로컬 소스 컴파일은 수행하지 않음).

> [!NOTE]
> - 비공개 HTTPS 저장소는 Git에 비대화형 자격 증명 도우미를 미리 설정해야 합니다. SSH는 앱 프로세스가 키 파일(또는 `SSH_AUTH_SOCK`)과 `known_hosts`에 접근할 수 있어야 합니다.
> - 플러그인은 로컬 코드를 실행합니다. 프로세스 격리는 보안 샌드박스가 아니므로 신뢰할 수 있는 출처의 패키지만 설치하세요.

### 활성화, 비활성화 및 제거

- **설치 경로 및 공용 리소스**: 외부 플러그인의 기본 설치 경로는 `~/.psd2live/plugins`이며 활성화 상태는 로컬 환경 설정에 저장됩니다. 대형 AI·Python 플러그인의 모델 가중치와 런타임은 `~/.psd2live/models`와 `~/.psd2live/runtimes`에 공용 저장되어 프로젝트마다 중복 복사되지 않습니다.
- **경량 플러그인 프로젝트 내장**: v3 `.psd2live` 프로젝트를 저장할 때 10 MB 이하의 서드파티 경량 플러그인은 프로젝트 아카이브에 자동으로 함께 담기므로 받는 쪽에서 따로 설치할 필요가 없습니다. 대형 외부 플러그인은 리소스 참조만 기록합니다.
- **신뢰할 수 없는 내장 플러그인 확인**: 검증된 레지스트리에 없는 내장 플러그인이 포함된 프로젝트를 열면 내장 코드를 실행하지 않고 안전한 구체화 모드로 열리며, **신뢰할 수 없는 내장 플러그인** 대화 상자에 ID·버전·SHA-256이 표시됩니다. **구체화 결과만 유지**(미리보기·타 부위 편집·내보내기 가능) 또는 출처를 확인한 뒤 **신뢰 및 활성화**를 선택할 수 있습니다.
- **제거, 누락 및 대형 외부 플러그인 폴백**: 일반 플러그인을 제거하면 모디파이어 인스턴스와 오버라이드는 유지되지만 **플러그인 누락**으로 표시되고 하위 모디파이어가 일시 정지됩니다(같은 버전·다이제스트 재설치 시 복구). 로컬 모델이나 런타임이 없는 외부 전용 대형 플러그인은 저장된 구체화 출력으로 미리보기·타 부위 편집·내보내기가 정상 작동하며, 다시 실행해야 할 때만 로컬 리소스를 설치하면 됩니다.
- **내장 알고리즘**: 앱에 포함된 내장 알고리즘 패키지(`binding`, `physics`, `motion`, `swing`, `simulation`, `geometry`, `shadow`)는 개별적으로 켜고 끌 수 있지만 내장 파일 자체는 삭제할 수 없습니다.
- **상태 새로 고침**: 설치·활성화·비활성화·제거 후 열려 있는 프로젝트는 백그라운드에서 자동으로 다시 평가되며 히스토리 노드는 추가되지 않습니다.

### 모델에 추가

1. **편집** 작업 공간에서 대상 오브젝트(예: 메시)를 선택합니다.
2. 오른쪽 **프리셋 → 프리셋 추가 → 알고리즘 플러그인**(또는 **사용자 확장**)을 열어 활성화된 플러그인을 선택하고 확인합니다.
3. 상태에 **오류로 자동 비활성화됨**이 표시되면 인스턴스 상세에서 오류 로그를 확인할 수 있습니다. 연습 중에는 `Ctrl+Z`로 바로 실행 취소할 수 있습니다.

---

## 2. 템플릿으로 첫 플러그인 만들기

내장 MCP 개발 도구를 사용하면 Kotlin 플러그인을 빠르게 생성·빌드·핫 업데이트할 수 있습니다(로컬에 JDK 25과 Gradle 필요; Gradle을 찾지 못하면 `PSD2LIVE_GRADLE_BIN` 환경 변수를 설정한 뒤 앱을 다시 시작하세요).

1. **설정 → MCP**에서 로컬 연결 정보를 확인하고 [MCP 인터페이스](../agent/MCP_AUTHORING.md)에 따라 `tools/mcp_proxy.py`를 설정합니다.
2. 환경을 확인하고 플러그인 템플릿을 생성합니다(경로는 아직 없거나 비어 있는 절대 경로로 바꾸세요).
   ```bash
   python3 tools/mcp_proxy.py call plugin_dev_contract '{"include_example":true}'
   python3 tools/mcp_proxy.py call plugin_dev_scaffold '{"target_dir":"/absolute/path/learn-fade","plugin_id":"learn.fade","name":"연습 불투명도"}'
   ```
3. 소스 폴더를 등록하고 빌드합니다(첫 빌드 시 플러그인 SDK가 자동으로 준비됩니다).
   ```bash
   python3 tools/mcp_proxy.py call plugin_dev_register '{"source":"/absolute/path/learn-fade","mode":"managed_build"}'
   python3 tools/mcp_proxy.py call plugin_dev_build '{"source_id":"<이전 단계에서 반환된 source_id>"}'
   ```
4. 에디터에서 메시 하나를 선택한 뒤 **프리셋 → 프리셋 추가 → 사용자 확장**에서「연습 불투명도」(기본 `factor = 0.5`, 선택한 메시의 불투명도를 절반으로 줄임)를 추가하고 결과를 확인한 뒤 연습 프로젝트를 저장합니다.
5. 생성된 폴더의 `PluginWorker.kt`를 수정한 뒤(예: `mesh.opacity * factor`를 `mesh.opacity * factor * factor`로 변경), 모디파이어 상세로 돌아가 **코드 업데이트… → 빌드 후 적용**을 클릭합니다.
   - 빌드에 실패하면 빌드 로그를 확인해 수정한 뒤 다시 시도할 수 있습니다. 새 후보 패키지가 평가를 통과해 커밋되기 전까지 기존 버전이 계속 유지됩니다.
   - 버전 전환은 `Ctrl+Z` / `Ctrl+Shift+Z` 실행 취소·다시 실행을 지원하며, 저장 후 다시 열어도 그대로 유지됩니다.

### 다국어 예제 패키지 빌드 및 설치 연습

저장소의 [extensions/examples/](../../../extensions/examples/README.md)에 6개 언어용 Fade 예제(버전 `1.0.1`)와 [Ribbon Curl 예제](../../../extensions/examples/ribbon-curl/README.md)가 제공됩니다. Kotlin 예제 기준:

```bash
./gradlew buildPluginExample
python3 extensions/examples/package.py --payload build/plugin-example --output build/plugins/kotlin.zip --language kotlin --platform jvm -- '$JAVA' -jar worker.jar
```

Windows에서는 `.\gradlew.bat`와 `python`을 사용하며 `$JAVA`는 문자열 그대로 유지하세요(PSD2Live가 내장 Java 경로로 자동 치환합니다). 그다음 **설정 → 알고리즘 플러그인**에서 `build/plugins/kotlin.zip`을 설치하면 됩니다.

---

## 3. 패키징, 공유 및 버전 간 복구

### 개발 빌드 공유

`plugin_dev_export`로 빌드된 `artifact_id`를 배포용 ZIP으로 내보낼 수 있습니다.

- ZIP에는 원본 `plugin.json`, 페이로드, 버전 번호, 콘텐츠 다이제스트가 그대로 유지되며 ZIP 주석에 의존성 잠금 정보가 포함됩니다.
- 받는 쪽에서는 의존 패키지를 먼저 설치한 뒤 **설정 → 알고리즘 플러그인** 또는 `plugin_install`로 원본 ZIP을 설치합니다.
- 프로젝트의 실행 취소 분기가 여러 이전 버전의 플러그인 패키지를 참조한다면 해당 버전들도 함께 내보내 프로젝트와 같이 전달해야 합니다. 플랫폼 호환성은 패키지 내부 바이너리와 실행 명령에 따릅니다.

### 버전 간 다시 열기 및 문제 해결

- 오래된 프로젝트를 열 때 `modifier_stack`이 `missing_plugin`을 보고하면 먼저 요구되는 패키지 ID, 버전, 다이제스트를 확인한 뒤 `missing_dependency`를 점검합니다.
- `plugin_inspect`로 후보 ZIP이나 폴더의 다이제스트와 의존성을 확인해 일치 여부를 검증한 뒤 설치합니다. 같은 버전 번호라도 다이제스트가 다른 빌드는 자동으로 대체되지 않습니다.

---

## 4. 의존성, 버전 및 충돌 규칙

플러그인 시스템은 서로 독립된 세 가지 버전 축을 사용합니다.

| 축 | 위치 | 의미 |
| --- | --- | --- |
| `protocol` | `plugin.json` 루트 | 워커 프로세스 통신 프로토콜 버전(`1` 또는 `2`) |
| 패키지 `version` | `plugin.json` 루트 | 시맨틱 버전(예: `1.2.3`, `1.2.3-rc.1+build.7`), 의존성 해석에 사용 |
| 알고리즘 `version` | `algorithms[]` | 정수 리비전 번호, 알고리즘 타입과 함께 영속화된 항목을 고유 식별 |

### 의존성 및 충돌 선언

`dependencies`는 패키지 수준의 코드 선행 조건을, `conflicts`는 상호 배타적인 패키지 버전을 선언합니다(모디파이어 스택의 상위 알고리즘 결과를 요구하는 알고리즘 수준 `requires`와는 다릅니다).

```json
{
  "dependencies": [
    {"id": "geometry-core", "version": {"minimum": "1.2.0", "maximum": "2.0.0"}}
  ],
  "conflicts": [
    {"id": "other-cloth", "version": {"exact": "1.0.0"}}
  ]
}
```

- `minimum`은 하한 포함, `maximum`은 상한 미포함입니다. `exact`는 범위와 함께 쓸 수 없으며 `version`을 생략하면 모든 버전을 허용합니다.
- 설치 시 범위를 만족하는 가장 높은 활성 버전을 자동 선택하고 전체 전이 의존성을 잠급니다. 의존성 누락, 순환 의존성, 충돌이 있으면 설치나 활성화가 거부됩니다(의존성 자동 다운로드는 하지 않음).
- 충돌 검사는 양방향으로 적용됩니다. 의존 대상 패키지를 비활성화하거나 제거하면 하위 플러그인이 일시 정지되며, 원래 패키지를 복원하면 자동으로 다시 활성화됩니다.
- 프로젝트는 인스턴스 참조에 `dependencyDigests`(`패키지ID@버전` → 다이제스트)를 저장하므로 이후 새 버전을 설치해도 기존 프로젝트의 의존성이 조용히 교체되지 않습니다.

---

## 5. MCP 플러그인 관리 작업

GUI와 MCP는 동일한 플러그인 관리 서비스를 공유합니다. 주요 작업은 프로젝트를 열지 않고도 호출할 수 있습니다.

| 작업 | 설명 |
| --- | --- |
| `plugin_list` | 설치된 패키지, 사용 가능 여부(`available` / `issues`), 알고리즘 및 설정 스키마 조회 |
| `plugin_inspect` | 설치하지 않고 ZIP·폴더·Git 소스의 매니페스트, 다이제스트, 의존성 검사 |
| `plugin_install` | 플러그인 패키지 설치(`source` 및 Git `ref` 지원), 백그라운드 작업 반환 |
| `plugin_enable` / `plugin_disable` | `id`와 `digest`로 지정한 패키지 활성화/비활성화 |
| `plugin_uninstall` | `id`와 `digest`로 외부 플러그인 패키지 제거 |
| `plugin_dev_*` | 개발 플러그인 스캐폴딩, 등록, 빌드, 목록 조회, 내보내기 |

외부 모디파이어 추가 및 편집에는 `modifier_plan`, `modifier_add`, `modifier_update` 등 표준 작업을 사용합니다. 자세한 내용은 [MCP 인터페이스](../agent/MCP_AUTHORING.md)를 참고하세요.

---

## 6. 심화 개발 안내

- **JVM 계약 모듈(MIT)**: `:algorithm-api`(현재 버전 `1.10.0`)는 `:format-model`과 직렬화 라이브러리만 의존하며 `./gradlew :algorithm-api:build`로 API 및 소스 JAR을 빌드할 수 있습니다. `:algorithm-worker`는 상주 JVM 워커 프로세스 셸을 제공합니다.
- **다국어 SDK**: [extensions/plugin-sdk/](../../../extensions/plugin-sdk/README.md)에 Python / Rust SDK와 패키징 스크립트가 있으며, [extensions/examples/](../../../extensions/examples/README.md)에 6개 언어 전체 예제가 있습니다.
- **전체 프로토콜 및 계약**: 매니페스트 필드, `protocol: 1` / `protocol: 2` 통신 프레임, 구조화 변경, 컨텍스트, 읽기 추적, 이미지 출력 경계는 [플러그인 프로토콜 및 계약](../spec/ALGORITHM_PLUGIN_PROTOCOL.md)을 참고하세요.
