<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/PROJECT_FORMAT.md) · [English](../../en/spec/PROJECT_FORMAT.md) · **한국어** · [日本語](../../ja/spec/PROJECT_FORMAT.md)

# 프로젝트 형식 v3

[문서 목록](../README.md) · [문서 계층](DOCUMENT_LAYER.md) · [알고리즘 플러그인 프로토콜](ALGORITHM_PLUGIN_PROTOCOL.md) · [MCP 계약](../agent/MCP_AUTHORING.md)

`.psd2live`는 비암호화 프로젝트 컨테이너로, 외부 원본 PSD 경로에 의존하지 않고 편집을 이어 가는 데 필요한 모든 소스 소재, 편집 상태, 분기 히스토리 및 경량 내장 플러그인을 포함합니다. 내보내기 보고서 `.psd2live.json`은 프로젝트 아카이브가 아닙니다.

## 컨테이너 인코딩과 증분 저장

- **외부 `STORED` ZIP**: v3 외부 ZIP의 모든 항목은 `STORED` 방식으로 기록되어 이중 압축을 제거하고 O(1) 임의 탐색을 지원합니다. 항목은 이름순으로 정렬되며 `manifest.json`은 항상 마지막 항목입니다. 클래식 ZIP 상한을 넘으면 자동으로 ZIP64를 기록합니다.
- **Seekable Zstd Packfile**: 콘텐츠 주소 지정 객체는 `objects/pack/pack-<id>.p2lp`(데이터 프레임)와 `.p2li`(256 버킷 팬아웃 정렬 인덱스)에 저장됩니다. 데이터 프레임은 Zstd로 압축되며 네이티브 JNI를 사용할 수 없으면 순수 JVM Deflate로 자동 폴백합니다. 부동소수점 배열은 IEEE-754 바이트 셔플(`BINARY_FLOAT_JSON`)로 압축률을 높입니다.
- **증분 저장 및 자동 재패킹**: 열려 있는 v3 프로젝트에 덮어쓸 때는 **Append-Only ZIP(끝부분 추가 기록)**을 사용하여 변경되지 않은 대용량 항목(원본 PSD, 기존 Packfile, `assets/` 등)을 복사하지 않고 새 증분 객체, 갱신된 메타데이터, 새 Central Directory 및 EOCD만 파일 끝에 추가하고 증분 검증합니다. Packfile 수가 8개를 초과하거나 루즈 객체 비율이 20%를 넘거나, 데드 스페이스 비율이 20%(1 MiB 이상)를 넘으면 자동으로 전체 재패킹을 수행합니다.
- **원자적 커밋과 크래시 복구**: 전체 재작성/재패킹은 같은 디렉터리의 임시 파일에 기록한 뒤 `fsync`와 전체 SHA-256 검증을 거쳐 원자적으로 교체합니다. 끝부분 추가 기록은 이미 커밋된 바이트를 덮어쓰지 않으며, 비정상 중단 시 같은 디렉터리의 복구 저널과 EOCD 끝부분 스캔으로 직전 정상 커밋 위치까지 자동 절단하여 복구합니다.

## 아카이브 레이아웃(v3)

| 경로 | 내용 |
| --- | --- |
| `manifest.json` | 3계층 버전 거버넌스 매니페스트, 프로젝트 UUID, 플러그인 참조 및 전체 항목 SHA-256 목록 |
| `objects/pack/pack-<id>.p2lp` / `.p2li` | 커밋, 트리, 문서 블롭, 저널 청크 및 베이크를 담는 Seekable Zstd Packfile과 정렬 인덱스 |
| `objects/loose/` | 선택 항목. 아직 Packfile에 병합되지 않은 루즈 콘텐츠 주소 지정 객체 |
| `history/index.p2li` | 사전 계산된 커밋 토폴로지 인덱스(`HEAD`만 디코딩하는 빠른 콜드 오픈 지원) |
| `refs/HEAD` | 현재 헤드 노드, 활성 브랜치 및 노드 순서 |
| `refs/heads/<브랜치>` / `refs/tags/<태그>` | Git 호환 브랜치 및 태그 참조 |
| `refs/reflog.json` | 히스토리 복구 및 GC용 참조 변경 로그 |
| `plugins/index.json` | 프로젝트가 참조하는 플러그인 목록(내장 정책 및 외부 선언 아티팩트 참조 포함) |
| `plugins/<sha256>.p2lplugin` | SHA-256 중복 제거된 경량 내장 플러그인 패키지(최대 10 MB, 필요 시 지연 읽기) |
| `source/original.psd` 또는 `original.cmo3` | 원본 가져오기 파일(이미지로 만든 프로젝트는 루트 히스토리에서 PSD 생성) |
| `assets/` | 중복 제거 RGBA 래스터(PNG, 투명 픽셀 아래의 RGB 보존) |
| `auxiliary/` | 임시 스테이징 소재, 관찰 매핑, 레퍼런스 정합 및 작업 기록 |
| `workspace.json` | 영구 UI 상태, 원본 소스 설명자, 소재 카탈로그 및 타임라인 보조 |
| `images/<hash>.png` | 저널 이미지 |
| `rig/objects/<sha256>.bin` | 체크포인트 및 저작 상태 Rig 바이너리 객체(`RigIrBinary`) |
| `rig/revisions/<revision>.json` | 선택 항목. 리비전별 저작 상태 Rig 인덱스 |
| `cache/head/` | 선택 항목. 재구축 가능한 헤드 캐시(열기 가속 전용, 리비전 식별에 비관여) |
| `thumbnail.png` | 선택 항목. 시작 페이지 미리보기(정지 자세, 긴 변 ≤ 256 px, 열 때 읽지 않음) |

## 세밀한 Merkle 트리와 저널 청킹

각 리비전 스냅샷은 객체 저장소에서 콘텐츠 주소 지정 Merkle 트리로 분할되어 변경되지 않은 서브트리는 커밋 간 그대로 공유됩니다.

- **루트 트리**: `document`, `source`(및 추가 소스), `layers`, `settings`, `layout`, `materials`, `rig`.
- **`rig` 서브트리**: `core`, `importedCmo3`, `modifierStack`(인스턴스별 분할), `meshSeeds`(레이어별 고정된 콘텐츠 주소 지정 기본 메시), `landmarks`(일급 `MetaRigLandmarks` 특징점 랜드마크), `physics`, `warps`, `swings`, `interiorEffects`, `keyformSetEdits`, `hitAreas`, `clips`, `simulations`(외부화 `bakes` 포함), `journal`, `overrides`로 분할.
- **저널 청킹**: 저작 편집 저널은 64개 항목 단위의 `JOURNAL_CHUNK` 객체로 저장되어 편집을 추가할 때 이전 저널 청크를 다시 쓰지 않습니다.
- **세션 실행 취소와 경량 마일스톤 저장**: 메모리 내 세션 실행 취소(Session Undo)와 영구 마일스톤(Milestone)을 분리합니다. 기본 저장은 경량 마일스톤만 기록하고 일시적 초안 노드를 건너뛰어 아카이브 용량을 크게 줄입니다. 전체 세션 히스토리를 모두 보관해야 한다면 저장 설정이나 프로젝트 저장소 패널에서 명시적으로 켤 수 있습니다.
- **4대 원장 저장소 거버넌스 및 회수**: 아카이브 객체는 내장 플러그인, 삭제된 레이어 래스터, 고정 Rig 객체, Merkle 콘텐츠 청크의 4가지 원장별로 도달성을 추적합니다. 저장 정리나 회수 실행 시 도달 불가 객체를 자동 정리하며, 도킹 가능한 **프로젝트 저장소** 작업 공간 패널에서 용량 내역 확인과 원클릭 캐시 정리/중복 회수를 수행할 수 있습니다.

## 3계층 버전 거버넌스

`manifest.json`은 세 가지 독립 계층으로 전방·후방 호환성을 관리하여 국소 스키마 확장이 컨테이너 형식을 깨뜨리지 않도록 합니다.

1. **컨테이너 버전(`containerVersion` / `minReaderVersion`)**: 현재 `3`이며 비호환 컨테이너 또는 Packfile 구조 변경 시에만 증가합니다. 리더 버전이 `minReaderVersion`보다 낮으면 열기를 거부하고 업그레이드를 안내합니다.
2. **기능 선언(`requiredCapabilities` / `optionalCapabilities`)**:
   - `requiredCapabilities`(미지원 시 엄격 거부): `pack.zstd.v1`, `pack.deflate.v1`, `tree.rig-split.v1`, `journal.chunked.v1`, `encoding.binary-float.v1`.
   - `optionalCapabilities`(미지원 시 안전 무시): `cache.head.v1`, `index.history.v1`, `refs.git.v1`, `embedded_plugins_v1`.
3. **서브트리 스키마 레지스트리(`schemaRegistry`)**: 논리 서브트리(`document`, `source`, `layers`, `settings`, `layout`, `materials`, `rig.core`, `rig.modifiers`, `rig.physics`, `rig.clips`, `rig.simulations`, `rig.journal`, `rig.overrides` 등)마다 독립적인 단조 증가 정수 버전을 관리하며, 지원 상한을 넘는 서브트리 버전을 만나면 데이터를 조용히 버리지 않고 열기를 거부합니다.

## 경량 내장 플러그인과 외부 전용 대형 플러그인

v3 프로젝트는 `plugins/index.json`에서 두 가지 플러그인 정책을 구분합니다.

- **경량 내장 플러그인(`embed-if-lightweight`)**: 비내장 플러그인 중 크기가 10 MB 이하인 경우 저장 시 `plugins/<sha256>.p2lplugin`으로 지연 패키징됩니다. 프로젝트를 열 때 미리 압축 해제하지 않으며 신뢰되고 평가가 필요할 때만 지연 읽기합니다. 히스토리 GC 또는 재패킹 실행 시 도달 가능한 어떤 커밋에서도 참조하지 않는 블롭을 자동 정리합니다.
- **외부 전용 대형 플러그인(`external-only`)**: AI 모델, Python 런타임 또는 10 MB를 초과하는 패키지는 `.psd2live`에 포함하지 않고, 플러그인 식별자·SHA-256과 선언적 `externalArtifacts`(`artifactId`, `sha256`, `sourceRef`, `sizeBytes`, `kind`)만 기록합니다. 로컬 리소스가 없어도 저장된 구체화 출력으로 미리보기, 다른 부위 편집 및 내보내기를 정상 수행합니다.

신뢰 검증과 미신뢰 플러그인 확인 흐름은 [알고리즘 플러그인 프로토콜 및 계약](ALGORITHM_PLUGIN_PROTOCOL.md#5-신뢰-레지스트리-및-신뢰할-수-없는-플러그인-확인)을 참고하세요.

## 체크포인트, 저작 Rig 및 핵심 하위 구조

- **체크포인트(`rig_checkpoint`)**: 저작 상태 Rig 인덱스와 병합 문제를 저널에 영속화하며, 참조 객체는 문서 콘텐츠로서 `rig/objects/`에 보관됩니다([문서 계층](DOCUMENT_LAYER.md#체크포인트와-재생성-병합)).
- **저작 상태 Rig(`rig/revisions/`)**: 헤드 및 브랜치 끝단의 저작 상태 Rig 인덱스를 보관해 오프라인 미리보기, 구체화 폴백 및 내보내기를 지원합니다(`-Dpsd2live.materializedRigs=false`로 비활성화 가능). 가져온 CMO3 모델에는 기록하지 않습니다.
- **바이너리 객체 인코딩(`RigIrBinary`)**: SHA-256 기준 공유, 버전 4–7 호환. 버전 7은 모션 이벤트, 비파라미터 트랙 및 트랙별 페이드를 지원합니다(신규 필드가 없으면 버전 6 유지).
- **패킹 JSON(`PackedJson`)**: 매직 `P2LJ`, 버전 1. 시뮬레이션 베이크의 대형 float32 배열을 무손실 저장합니다.
- **헤드 캐시(`cache/head/`)**: 헤드 리비전의 스켈레톤 베이크(최대 64 MB)를 보관하며 리비전 및 컴파일러 버전 불일치 시 폐기 후 재구축합니다(`-Dpsd2live.headCache=false`로 비활성화 가능).

## WAL 충돌 복구 및 미저장 경계

- **로컬 작업 공간 WAL(`refs/WAL`)**: 로컬 작업 디렉터리는 커밋마다 CRC32 검증이 포함된 NDJSON 한 줄(`<crc32>|<json>\n`)을 `refs/WAL`에 추가합니다. 비정상 종료 후 다시 열면 유효한 레코드를 순서대로 재생하고 끝에 잘리거나 손상된 줄은 자동 무시하며, 정상 저장 시 WAL을 비웁니다.
- **복구 체크포인트**: `recovery.json`에 로드 식별자, HEAD, 영구 포즈 및 작업을 기록하며 정상 저장 또는 폐기 종료 시 정리합니다.
- **미저장 경계(`*`)**: 소스 이미지, 모델 편집, 생성/내보내기 설정, 히스토리 전환, 파라미터 포즈/잠금, 스냅샷, 캔버스 표시 여부, 소재 및 작업 공간 구조 변경은 미저장으로 표시됩니다. 선택, 카메라, 편집/미리보기 모드, 레이아웃, 재생 상태, 실시간 미리보기 프레임은 표시하지 않습니다.

## 구버전 v1 / v2 호환성 및 무손실 마이그레이션

- **스트리밍 무손실 마이그레이션**: 모든 v1 및 v2(전체 과거 노드·리비전 스키마 포함) 프로젝트를 v3로 무손실 업그레이드합니다. 위상 순서로 한 리비전씩 스트리밍 디코딩·패킹하여 대형 프로젝트의 메모리 피크를 억제합니다.
- **전체 검증 및 원자적 커밋**: 임시 v3 파일을 작성한 뒤 전체 항목 SHA-256 검증과 재오픈을 통한 HEAD(및 루트/샘플) 스냅샷 논리 동등성 검증을 모두 통과한 경우에만 대상 파일을 교체합니다.
- **원본 파일 처리 방식**:
  - **백업 유지(기본값)**: 원본 파일을 `<파일명>.v1.psd2live` 또는 `<파일명>.v2.psd2live`로 보존해 언제든 되돌릴 수 있습니다.
  - **검증 후 정리**: 무결성 및 동등성 검증이 모두 통과한 경우에만 기존 파일을 삭제합니다.
  - **호환 모드로 열기**: 디스크의 구버전 파일을 수정하지 않고 열어 탐색·편집합니다.

## 검증 경계 및 진입점

- **검증 경계**: 열기 시 컨테이너 버전(1, 2 또는 3), 3계층 거버넌스 선언, 모든 파일·객체 해시, 참조 무결성 및 HEAD를 검증합니다. 중복 항목과 경로 이탈을 거부하며 압축 해제 상한은 1,000,000개 항목 및 실제 해제 크기 64 GiB입니다.
- **UI 진입점**: PSD 가져오기(`Ctrl+Shift+O`), 열기(`Ctrl+O`), 저장 / 다른 이름으로 저장(`Ctrl+S` / `Ctrl+Shift+S`), 도킹 가능한 **프로젝트 저장소** 패널(용량 분류 조회, 캐시 정리 및 중복 회수), 그리고 **설정 → 프로젝트 및 히스토리**의 마일스톤/전체 히스토리 정책, 재패킹, 미사용 브랜치 정리 및 콜드 히스토리 병합.
- **MCP 진입점**: `project_save`, `project_save_as`, `project_open`, `history_checkpoint`, `history_list`, `history_checkout`, 그리고 Git 히스토리 작업 `history_log`, `history_status`, `history_branch`, `history_tag`, `history_diff`, `history_cherry_pick`, `history_reset`, `history_squash`, `history_gc`.

구현: [ProjectFormatV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectFormatV3.kt) · [PackFileV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/PackFileV3.kt) · [MerkleTreeV3](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/MerkleTreeV3.kt) · [ProjectVersionGovernance](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectVersionGovernance.kt) · [ProjectEmbeddedPlugins](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectEmbeddedPlugins.kt) · [ProjectMigrationGateway](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/ProjectMigrationGateway.kt) · [LegacyProjectConverter](../../../modules/app-core/src/main/kotlin/io/github/psd2live/migration/legacy/LegacyProjectConverter.kt) · [ProjectRepository](../../../modules/app-core/src/main/kotlin/io/github/psd2live/project/ProjectRepository.kt)
