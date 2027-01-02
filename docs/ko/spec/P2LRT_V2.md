<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/P2LRT_V2.md) · [English](../../en/spec/P2LRT_V2.md) · **한국어** · [日本語](../../ja/spec/P2LRT_V2.md)

# `.p2lrt` 2.0 형식

[런타임](RUNTIME.md)

상태: 컨테이너, 핵심 청크(네이티브 프리미티브 `BONE` v2, `INFL` v1–2, `SLCE` 및 `PHYS` v1–3 포함), `PGUI`, `META`, 확장 청크 `BONE` v1, `SKIN`, `COLL`, `SIMS`, `MCOL` / `MCSM`, `WALL`, `SURF`, `TOCH`, `GRPH` 및 부가 청크 `EXPR`, `HITA`, `UDAT`, `POSE`, `CEXT`가 모두 구현되었으며 내보내기는 기본적으로 버전 2를 씁니다. 리더는 모든 압축 방식, 배열 인코딩, 텍스처 페이지 유형을 지원합니다. 라이터는 deflate / zstd 압축과 선택적 콤팩트 부동소수점 인코딩(`compact_floats`: `f16` / `unorm16`)을 지원하며 텍스처 페이지는 내장 PNG입니다.

## 목표

- **진화 규칙 일괄 확정**: 2.0 이후 새 기능은 청크만 추가하고 기존 레코드 레이아웃을 바꾸지 않으며 주 버전을 다시 올리지 않습니다.
- **핵심 계층의 Cubism 동등성**: 핵심 청크만 읽어도 완전히 재생할 수 있으며 결과는 v1과 비트 단위로 일치하고 의미론은 moc3와 일대일 대응합니다.
- **선택적 확장 계층**: 런타임 스키닝, 정점 시뮬레이션, 충돌 같은 고급 데이터는 선택 청크에 담아 이를 모르는 런타임은 Cubism 효과로 폴백합니다(단일 파일 이중 모드).
- **로딩 편의성**: 임의 접근, 온디맨드 로딩, 배열 제로 카피를 지원하며 단일 파일에 기존 사이드카 내용을 함께 담을 수 있습니다.
- **재현성**: 같은 IR에서 출력한 바이트는 완전히 같으며 타임스탬프 등 가변 데이터를 넣지 않습니다.

비목표: 범용 장면 형식, 편집 가능한 프로젝트 형식(프로젝트는 여전히 `.psd2live`), 암호화 또는 난독화.

## 컨테이너

리틀 엔디언. 파일은 헤더, 청크 목차(TOC), 청크 데이터로 구성됩니다.

```
Header  (32바이트)
  u8[8]  magic        "P2LRT\0\0\0"
  u16    major        = 2
  u16    minor        라이터가 아는 최고 부 버전, 정보용
  u32    flags        bit0 이름 제거됨; 나머지 예약, 0 기록
  u32    chunk_count
  u32    toc_offset   = 32
  u32    reserved[2]  0 기록
TOC     chunk_count × 40바이트
  u8[4]  tag          4문자 ASCII, 대문자는 정규 청크, 소문자는 벤더/비공개 청크
  u16    version      청크 버전(레이아웃 및 평가 의미론)
  u16    flags        bit0 필수; bit1 CRC 포함; bit2–3 압축 방식(아래 참조); 나머지 0 기록
  u64    offset       파일 헤더 기준 청크 데이터 오프셋, 16바이트 정렬
  u64    length       파일에 저장된 청크 바이트 수(패딩 제외; 압축 시 압축 후 길이)
  u64    raw_length   압축 해제 후 바이트 수; 미압축 시 length와 동일
  u32    crc32        저장된 바이트(압축 후)에 대한 IEEE CRC32(bit1이 0이면 0 기록)
  u32    reserved     0 기록
Chunks  각 청크 데이터, 청크 사이는 0으로 패딩해 16바이트 정렬
```

- 파일 헤더 `magic` 앞 5바이트는 v1과 같습니다. v1은 `magic` 뒤에 `u32 version = 1`이 오고, v2는 같은 위치에 `u16 major = 2, u16 minor`가 옵니다. 리더는 u32를 읽어 값이 1이면 v1, 하위 16비트가 2이면 v2로 해석하고 나머지는 거부합니다.
- 동일한 정규 태그는 한 파일에 최대 한 번만 나타납니다. 파일 내 청크 순서는 자유이며 라이터는 이 문서의 「핵심 청크」 표 순서대로 씁니다.
- 청크 간 겹침은 허용하지 않으며 모든 청크는 파일 안에 있어야 합니다. 청크 이후 파일 끝 너머에 여분의 데이터가 있어서는 안 됩니다(패딩 제외).
- 오프셋과 길이는 u64이며, 리더는 자체 주소 폭(예: WASM32)을 초과하면 잘라내지 않고 파일을 거부합니다.

### 청크 압축

| flags bit2–3 | 방식 | 저장 내용 |
| --- | --- | --- |
| 0 | 없음 | 원본 청크 데이터 |
| 1 | deflate | zlib 스트림(RFC 1950) |
| 2 | zstd | 단일 zstd 프레임(RFC 8878), 외부 사전 미사용 |
| 3 | 예약 | 리더 거부 |

- 리더는 deflate와 zstd를 반드시 지원해야 합니다. 압축 해제 후 길이는 `raw_length`와 같아야 하며 다르면 거부합니다. 해제 결과는 16바이트 정렬 버퍼에 넣고 미압축 청크와 동일하게 해석합니다.
- 압축은 저장 형태만 바꾸며 청크 내용은 바꾸지 않습니다. 청크 내부 오프셋과 배열 정렬은 모두 압축 해제된 데이터 기준입니다.
- 압축 청크는 제로 카피가 불가하므로 메모리 매핑이나 스트리밍 로딩이 필요한 호스트는 미압축 파일을 선택해야 합니다.
- 라이터는 기본적으로 압축하지 않습니다. 내보내기 옵션에서 압축을 켜면 크기가 줄어드는 청크만 압축하며, 이미 압축된 텍스처 페이로드(PNG, KTX2)가 담긴 `TEXR`은 압축하지 않습니다. 압축 후 원본보다 작아지지 않으면 미압축으로 씁니다.
- 바이트 안정성은 같은 라이터 버전과 같은 압축 설정에서만 요구하며, 일치 비교는 압축 해제된 청크 내용을 기준으로 합니다.

### 호환 규칙

| 상황 | 리더 동작 |
| --- | --- |
| `major`가 1이나 2가 아님 | 거부 |
| 아는 태그, `version` ≤ 지원 버전 | 해당 버전으로 해석, 정확히 `length` 바이트를 모두 읽어야 함 |
| 아는 태그, `version`이 더 높음 | 알 수 없는 청크로 간주 |
| 알 수 없는 청크, 비필수 | 건너뜀 |
| 알 수 없는 청크, 필수 | 거부, 오류 메시지에 태그 명시("특성 XXXX 필요") |
| 필수 핵심 청크 누락 | 거부 |
| CRC 불일치(호스트가 검증을 요청한 경우에만 검사) | 거부 |
| 예약된 압축 방식, 압축 해제 실패, 해제 길이 ≠ `raw_length` | 거부 |

`minor`는 판정에 쓰지 않으며 진단용으로만 사용합니다.

### 진화 규칙

1. 같은 주 버전 안에서 이미 공개된 청크 버전의 레이아웃과 평가 의미론은 영구히 변경하지 않습니다.
2. 기존 객체에 속성을 추가할 때는 원본 레코드를 고치지 않고 객체 인덱스 기준으로 열을 저장하는 "병렬 청크"를 새로 추가합니다. 예를 들어 메시에 스키닝을 추가할 때는 `SKIN` 청크(메시 인덱스 → 스키닝 데이터)를 쓰고 `MESH`는 바꾸지 않습니다.
3. 청크 안에 "특정 플래그가 1일 때 몇 바이트를 더 읽는다"는 조건부 필드를 허용하지 않습니다. 선택 내용은 항상 독립 청크나 명시적 길이로 감쌉니다.
4. 어떤 청크의 평가 의미론을 바꿀 때는 해당 청크 버전을 올려야 하며 구 버전은 여전히 구 의미론으로 평가합니다.
5. 핵심 청크는 확장 청크에 절대 의존하지 않습니다. 확장 청크는 핵심 청크와 먼저 정의된 확장 청크만 참조할 수 있습니다.
6. 벤더·실험 청크는 소문자 태그를 쓰며 반드시 비필수 청크여야 합니다. 정규 청크는 대문자 태그를 씁니다.

## 기본 인코딩

| 이름 | 인코딩 |
| --- | --- |
| `u8/u16/u32/i32/f32` | 리틀 엔디언; f32는 유한값이어야 함 |
| `ref` | u32 인덱스; 널 가능 참조는 i32, -1이 널 |
| `sref` | u32 문자열 테이블 인덱스(`STRS`), `0xFFFFFFFF`가 널 |
| `rgb` | 3 × f32 |
| `str` | `STRS` 내부에서만 사용; 다른 위치의 문자열은 모두 `sref` |
| `array<T>` | 청크 내 4바이트 정렬까지 0 패딩 후 `u8 codec, u8 reserved[3], u32 count`, 이어서 `count`개 원소 |
| `grid<F>` | v1과 동일: `u16 axes`(`0xFFFF`는 격자 없음) × `{ ref parameter, array<f32> keys }`, `u32 cells` × `{ u16 coordinate[axes], F }` |
| `channels` | v1과 동일: `u8 n` × `{ u8 channel, u8 kind, grid<value> }`; channel은 순서대로 DrawOrder, Opacity, MultiplyColor, ScreenColor, FlipX, FlipY, GlueIntensity; kind 0 스칼라, 1 색상, 2 플래그 |
| `bindings<S>` | v1과 동일: `u16 n` × `{ ref parameter, array<f32> keys, u32 neutral, u8 present + S 각 키포인트, u16 n × { ref limit_parameter, u16 n × { f32 value, f32 weight } } }` |

배열 인코딩(`codec`):

| 값 | 원소 | 용도 |
| --- | --- | --- |
| 0 | f32 | 기본값; 모든 일치성 테스트에 사용 |
| 1 | f16 | 선택적 용량 최적화(위치, 오프셋) |
| 2 | unorm16 | 선택적 용량 최적화(UV, 범위 [0,1]) |
| 16 | u16 | 인덱스, 정점 수 ≤ 65535일 때 |
| 17 | u32 | 인덱스 |
| 32 | u8 | 바이트열(텍스처 페이로드) |

부동소수점 배열의 codec 1, 2는 호스트가 "배포 용량 최적화"를 명시적으로 선택할 때만 씁니다. 리더는 모든 인코딩을 지원해야 하며 디코딩 후 f32와 동등하게 취급합니다. 배열은 자체 정렬됩니다. 헤더가 청크 내 4바이트 정렬 위치에서 시작해 8바이트이므로 원소도 4바이트 정렬되며, 청크 자체가 16바이트 정렬되므로 codec 0/16/17 배열은 슬라이스로 바로 읽을 수 있습니다. 배열 앞 패딩 외에는 레코드 내 추가 패딩이 없으며 스칼라는 비정렬일 수 있습니다.

## 핵심 청크

모두 필수 청크(플래그 bit0)이며, 청크 버전은 `PHYS`를 제외하고 모두 1입니다. 평가 의미론은 [런타임](RUNTIME.md)의 「평가 규칙」「물리」「모션 클립」 절과 같습니다. 필드 순서와 개수 폭은 v1과 같으며, 문자열이 `sref`로, 부동소수점 배열·인덱스·바이트열이 `array<T>`로 바뀌고 텍스처 페이지에 유형이 추가된 점만 다릅니다.

| 태그 | 내용 | 필수 존재 |
| --- | --- | --- |
| `STRS` | 문자열 테이블 | 예 |
| `CANV` | 캔버스: f32 width, height, originX, originY, pixelsPerUnit(-1 없음) | 예 |
| `PARM` | 파라미터 | 예(0개 가능) |
| `DEFM` | 디포머, 부모가 앞 | 예(0개 가능) |
| `BONE`(v2) | 네이티브 본 계층, 로컬 포즈 및 바인드 변환(핵심 프리미티브) | 아니요 |
| `PART` | 파츠 | 예 |
| `MESH` | 메시 | 예 |
| `INFL`(v1–2) | 메시 변형 영향(본 스키닝 가중치 및 영향 프리미티브; v2는 강도 변조기 파라미터 포함) | 아니요 |
| `SLCE` | 전후 분리 슬라이스(SurfaceSlice) | 아니요 |
| `GLUE` | Glue | 아니요(기본 0개) |
| `DRAW` | 그리기 트리 | 예 |
| `TEXR` | 텍스처 페이지 | 아니요(기본 텍스처 없음) |
| `PHYS` | 물리 그룹 | 아니요 |
| `CLIP` | 모션 클립 | 아니요 |
| `ROLE` | 파라미터 역할 | 아니요 |

모션 클립의 이벤트, 비파라미터 커브, 커브 페이드 인·아웃은 비필수 부가 청크 `CEXT`에 담습니다(아래 「부가 청크」 참조).

「필수 존재」가 아니요인 청크가 없으면 빈 집합으로 처리하며, 존재할 때는 핵심 평가에 참여하므로 여전히 필수 플래그를 표시합니다.

### `STRS`

```
u32 count
u32 offsets[count + 1]   blob 내 각 문자열의 시작·끝 오프셋
u8  blob[...]            UTF-8, 널 종단 없음
```

라이터가 중복을 제거합니다. 파일 헤더 flags bit0(이름 제거됨)이 1이면 모든 `name` 필드는 빈 `sref`가 되며 `id`는 유지되므로 호스트는 id로 파라미터와 메시를 조회합니다.

### `PARM`

`u32 n` × `{ sref id, sref name, f32 min, max, default, u8 flags (1 blend, 2 repeat) }`

### `DEFM`

`u32 n` × 디포머, 부모가 반드시 자식보다 앞에 와야 합니다.

```
u8 kind (0 Warp, 1 Rotation), sref id, i32 parent, i32 part,
u8 flags (1 visible, 2 enabled, 4 flipX, 8 flipY, 16 bilinear),
f32 opacity, rgb multiply, rgb screen
Warp:     u32 columns, rows, grid<array<f32> points>, channels,
          bindings<{ array<f32> points, f32 opacity, rgb multiply, rgb screen }>
Rotation: f32 baseAngle, grid<{ f32 x, y, angle, scale }>, channels,
          bindings<{ f32 x, y, angle, scale, u8 flipX, u8 flipY, f32 opacity, rgb multiply, rgb screen }>
```

### `PART`

```
u32 n × { sref id, sref name, u8 flags (1 visible, 2 sketch), u8 groupMode, i32 drawOrder,
          u32 n × { u8 kind (0 part, 1 mesh), ref target },
          channels, composite,
          bindings<{ f32 drawOrder, f32 opacity, rgb multiply, rgb screen }> }
composite = { u8 blend, u8 alphaBlend, u32 n × ref maskMesh, u32 n × ref maskPart,
              u8 invertMask, f32 opacity, rgb multiply, rgb screen }
```

### `MESH`

```
u32 n × { sref id, sref name, i32 parent, u8 blend, u8 alphaBlend, u32 n × ref maskMesh,
          u8 flags (1 invertMask, 2 culling, 4 visible, 8 geometry), i32 texturePage,
          [geometry] array<f32> positions, array<f32> uvs, array<u16|u32> indices,
          grid<array<f32> deltas>, channels,
          f32 drawOrder, f32 opacity, rgb multiply, rgb screen,
          bindings<{ array<f32> deltas, f32 drawOrder, f32 opacity, rgb multiply, rgb screen }> }
```

`[geometry]`는 flags bit3이 1일 때만 나타나며, `CLIP`의 베지어 세그먼트 제어점도 세그먼트 유형이 1일 때만 나타납니다. 이 두 곳은 v1과의 일대일 대응을 위해 유지한 유산 조건부 필드이며 규칙 3의 유일한 예외입니다.

### `GLUE`

`u32 n × { sref id, ref meshA, ref meshB, f32 intensity, u32 n × { u32 a, u32 b, f32 weightA, f32 weightB }, channels }`

### `DRAW`

그리기 트리 루트 그룹, 재귀 구조: `{ i32 part, i32 drawOrder, channels, u8 hasComposite, [composite], u32 n × { u8 kind (0 group, 1 mesh), group | ref mesh } }`

### `TEXR`

```
u32 n × { u8 kind, u32 width, height, payload }
kind 0  PNG        payload = array<u8> png      모든 런타임 필수 지원
kind 1  KTX2       payload = array<u8> ktx2     선택; 미지원 런타임은 해당 페이지 사용 불가 보고
kind 2  외부 파일  payload = sref uri           모델 파일 기준 상대 경로, 호스트가 로드
```

`p2l_texture_png`는 비-PNG 페이지에 대해 빈 값을 반환하며, 신규 `p2l_texture_info(i)`가 kind, 너비·높이, uri를 반환합니다.

### `PHYS`

`f32 fps (0 런타임 기본값), u32 n × { sref id, sref name, inputs, outputs, segments, normalization }`, 각 필드는 v1과 동일합니다.

입력과 출력의 `u8 source`는 0 가로(X), 1 각도, 2 세로(Y, Cubism physics3의 `Y`)입니다. 청크 버전 2는 세로를 허용하며, 청크 버전 3은 청크 내부에 사용자 지정 중력·바람 벡터(`gravityX/Y`, `windX/Y`)를 추가로 기록합니다. 라이터는 필요에 따라 버전 1, 2, 3을 선택하므로 해당 버전보다 오래된 런타임은 잘못 읽지 않고 필요한 버전을 보고합니다. 세로 입력은 정규화 값을 루트의 y 변위에 더하고, 세로 출력은 해당 정점의 이전 정점 대비 y 오프셋을 읽습니다. 가로와 마찬가지로 평행 이동 출력의 스케일은 0입니다(Cubism 동작). 버전 1 파일(내보내기 옵션 `v1`)은 세로 입출력과 사용자 지정 역장을 쓰지 않고 손실 보고서에 명시합니다.

### `CLIP`

v1과 같으며 문자열을 `sref`로 변경했습니다.

### `ROLE`

`u32 n × { sref role, u32 n × ref parameter }`

## 파라미터 UI 청크 `PGUI`(비필수)

호스트가 파라미터 패널을 표시하기 위한 메타데이터로 평가에는 참여하지 않습니다. 이를 모르거나 필요 없는 런타임은 건너뜁니다. 청크 버전 1:

```
u32 n × { ref parameter, array<f32> keys }        스냅 값: 스냅 값이 있는 파라미터만 나열, keys 오름차순
u32 n × { ref horizontal, ref vertical }          2D 조이스틱: 두 파라미터가 하나의 평면 컨트롤 구성
u32 n × node                                      파라미터 그룹 트리, 전위 순회 전개
node = { u8 kind (0 파라미터, 1 그룹), u8 open, u8 label (0 없음, 1 프리셋, 2 사용자 지정), u8 reserved,
         i32 parameter (그룹은 -1), sref id, sref name, sref preset, u32 argb, u32 children }
```

- 노드는 고정 길이 레코드이며 모든 필드를 항상 씁니다. 파라미터 노드는 `id`, `name`, `preset`이 비고, 그룹 노드는 `parameter`가 -1입니다. `label`이 1이 아니면 `preset`이 비고, 2가 아니면 `argb`가 0입니다. `children`은 바로 뒤따르는 직속 자식 노드 수입니다.
- 파일 헤더 flags bit0(이름 제거됨)이 1이면 그룹 `name`이 빕니다.
- 그룹 트리에 포함되지 않은 파라미터는 호스트가 `PARM` 순서대로 끝에 배치합니다.
- `RigIR.restPose`는 캔버스 공간 기본 메시로 저장하는 형식(예: Spine)에만 쓰이므로 파라미터에서 직접 평가하는 p2lrt에는 쓰지 않습니다.

## 정보 청크 `META`(비필수)

`u32 n × { sref key, sref value }`. 정규 키: `generator`, `generator_version`, `source_hash`(캐시 및 진단용 프로젝트 소스 데이터 해시), `capabilities`(로딩 전 호스트 표시용 공백 구분 파일 내 확장 태그). 재현성을 위해 타임스탬프는 쓰지 않습니다.

## 평가 단계와 확장 훅

핵심 평가는 아래 단계로 고정됩니다. 확장 청크는 표시된 훅에서만 동작하며, 청크 규격에 어느 훅에 연결되어 어떤 기여분을 대체하는지 반드시 명시해야 합니다.

| 번호 | 단계 | 핵심 내용 | 확장 훅 |
| --- | --- | --- | --- |
| 1 | 파라미터 | 모션 클립 → 절차적 동작 → Cubism 진자 → 클램프 / 랩 | **H1 파라미터 덮어쓰기**: 대체된 파라미터는 이번 평가에서 기본값을 취하고, 대체된 진자 그룹은 건너뜀 |
| 2 | 디포머 | 부모 우선, Warp / 회전 프레임 | **H2 프레임 교체**: 지정 디포머를 정밀 합성 프레임(예: 접힌 링크)으로 교체 |
| 3 | 본 프레임 | 없음(핵심 계층에는 본 없음) | **H3 본 프레임**: 디포머 프레임이나 가상 프레임에서 각 본의 캔버스 변환을 구해 H4, 충돌체, 호스트 부착물에 제공 |
| 4 | 메시 | 정지 위치 + 키폼 오프셋 + 블렌드 셰이프 → 부모 변환 | **H4 메시 기여분 교체**: 지정 메시의 지정 기여분(스키닝 축 키폼, 지정 블렌드 셰이프)을 확장 계산 결과로 교체, 나머지는 그대로 유지 |
| 5 | Glue | 정점 쌍 상호 당김 | 없음 |
| 6 | 타임스텝 후처리 | 없음 | **H6 정점 시뮬레이션**: dt 필요, 이번 평가 정점을 목표로 고정 스텝 시뮬레이션 후 대상 메시 정점 덮어쓰기; 충돌은 이 단계에서 풀이 |
| 7 | 그리기 순서 | 그리기 트리 정렬 | 없음 |

훅 공통 규칙:

- 확장을 켜지 않으면 모든 훅은 빈 연산이며 코드 경로가 핵심 평가와 동일합니다.
- H1 덮어쓰기는 해당 평가 전체에 적용됩니다. 라이터는 대체된 기하만 구동하는 파라미터(예: `ParamSim*`)만 나열해야 하므로 채널은 영향을 받지 않습니다.
- `p2l_evaluate`(dt 없음)는 H6을 진행하지 않으며 시뮬레이션 메시는 직전 시뮬레이션 상태를, 한 번도 진행하지 않았으면 목표 상태를 표시합니다.

### 확장 청크 공용 헤더

각 확장 청크의 페이로드는 통일된 덮어쓰기 선언으로 시작하므로 리더가 청크 내용을 이해하지 못해도 무엇을 대체하는지 알 수 있습니다(진단 및 `META` 표시용).

```
u16 feature_bit           p2l_set_advanced에 대응하는 특성 비트
u16 hooks                 비트 집합: H1=1, H2=2, H3=4, H4=8, H6=32
u32 n × ref parameter     H1에서 기본값으로 덮어쓰는 파라미터
u32 n × ref physicsGroup  H1에서 건너뛰는 진자 그룹
u32 n × ref deformer      H2에서 프레임을 교체하는 디포머
u32 n × { ref mesh, u32 n × ref axisParameter, u32 n × u32 binding }
                          H4에서 교체하는 기여분: 해당 키폼 축은 기본값 사용, 해당 블렌드 셰이프 제외
u32 n × u8[4] depends_on  의존하는 다른 확장 청크 태그
```

그 뒤에 청크 고유 내용이 이어집니다. 의존 청크가 없거나 꺼져 있으면 해당 확장은 자동 비활성화됩니다.

### 특성 비트와 모드 스위치

| 비트 | 청크 | 설명 |
| --- | --- | --- |
| 1 | `SKIN`(가상 본 참조 시 `BONE` 필요) | 런타임 스키닝 |
| 2 | `BONE`의 원호 | 정밀 링크(원호를 따라 보간하는 피벗) |
| 4 | `SIMS` | 정점 단위 실시간 시뮬레이션 |
| 8 | `COLL`(`SIMS` 필요; 시뮬레이션과 함께 활성화) | 충돌 |

- `p2l_advanced_available()`은 파일이 포함하고 런타임이 지원하는 비트를 반환합니다. `p2l_set_advanced(bits)`는 실제 켜진 비트를 반환하며 0이 Cubism 모드(기본값)입니다. 전환 시 시뮬레이션 상태를 초기화합니다.
- `p2l_bone_count / p2l_bone_id / p2l_bone_transform`은 H3의 본 프레임을 출력합니다.
- 타임스텝 확장은 반드시 고정 스텝(청크 내부에 스텝 크기 기록), 단일 스레드, 고정 순회 순서를 사용하며, 1회 업데이트 스텝 수에 상한을 두고 초과 시간은 버리며 마지막 두 스텝 사이를 보간해 출력합니다(`PHYS`와 동일).

## 확장 청크 `BONE`(버전 1)

```
공용 헤더                    feature 2, hooks H2 | H3, deformers = 원호가 있는 디포머
u32 n × deformer            가상 본: DEFM 형식의 회전 디포머 레코드, i번째 인덱스는 n_DEFM + i;
                            부모는 DEFM의 디포머 또는 앞선 가상 본
u32 n × { ref deformer, sref id }            호스트가 부착할 수 있는 본(DEFM 또는 가상 본)
u32 n × { ref deformer, ref parameter, f32 cx, cy }   원호
```

- **가상 본**: 스켈레톤 베이크 시 메시가 직접 달리지 않아 잘리거나 접힌 본입니다. 런타임 스키닝에서만 평가하며 핵심 평가에는 참여하지 않습니다. 본 파라미터와 각도의 관계는 베이크 전 회전 디포머와 같습니다(각도 = 파라미터 값 × 방향, 피벗 = 본 위치).
- **원호**: 해당 회전 디포머의 피벗이 `parameter` 한 축에만 키를 가지고 각 키 위치가 (cx, cy)를 중심(부모 공간)으로 하는 같은 원 위에 놓입니다. 정밀 링크를 켜면 인접 두 키 사이의 피벗 위치를 현이 아니라 각도와 반지름으로 보간합니다. 라이터는 키가 4개 이상이고 모두 같은 원 위에 있으며 회전 방향이 일정하고 각 스텝이 반 바퀴 미만인 피벗에만 원호를 기록합니다.
- `p2l_bone_count / p2l_bone_id / p2l_bone_transform`은 부착 가능한 본을 나열하며, 가상 본의 변환은 현재 파라미터로 즉시 계산합니다.

## 확장 청크 `SKIN`(버전 1)

```
공용 헤더                    feature 1, hooks H4, 어떤 기여분도 교체하지 않음
u32 n × {
  ref mesh                  부모가 회전 디포머이며 bones에 포함됨
  u32 n × { ref parameter, array<f32> keys }   스키닝 축: 베이크 시 샘플링한 파라미터와 키
  u32 n × ref deformer      본: DEFM 또는 가상 본의 회전 디포머
  array<u16|u32> from, array<u16|u32> to, array<f32> weight   정점별 2본 가중치; 길이가 0이면 런타임이 피팅
}
```

평가(H4, 메시의 부모 공간, 부모 변환 이전):

1. 각 본 b가 정지 포즈 대비 정점을 옮기는 변환: A_b = H⁻¹ · B · B_rest⁻¹ · H_rest. 여기서 H는 메시 부모(home) 프레임, B는 본 프레임이며 모두 현재 파라미터에서의 캔버스 변환입니다.
2. 2본 선형 혼합: LBS(v) = (1 − w) · A_from(v) · p + w · A_to(v) · p, p는 정지 위치.
3. 메시에 LBS(현재 값) − Σ_c w_c · LBS(c)를 더합니다. c는 현재 값 양옆의 스키닝 축 키 조합을 순회하고 w_c는 베이크와 같은 다중 선형 가중치이며 나머지 파라미터는 현재 값을 유지합니다.

이 보정은 각 키 조합에서 정확히 0이므로 고급 모드는 베이크된 모든 키에서 Cubism 모드와 일치하며, 키 사이에서는 베이크의 현을 본의 호로 바꿉니다. 가중치가 주어지지 않으면 런타임이 활성화 시 피팅합니다. 전체 키 조합(최대 1024개, 초과 시 축별)에서 각 정점의 베이크 위치를 가장 잘 재현하는 본 쌍과 가중치를 선택하며 동점일 때는 단일 본을 강체 추종합니다.

라이터는 부모가 회전 디포머이고 그 아래(회전 디포머로 연결, 가상 본 포함 가능)에 메시 축으로 키가 잡힌 회전 디포머가 있는 메시에 대해 최대 16개 본, 8개 축까지 `SKIN`을 기록합니다. 다리 메시는 스탠스 Warp에 달려 있으므로 베이크를 유지합니다.

## 확장 청크 `COLL`(버전 1 / 2)

```
공용 헤더                    feature 8, hooks H6
u32 n × { sref id, u8 capsule, i32 deformer, i32 mesh, u32 vertexA, u32 vertexB,
          f32 ax, ay, bx, by, radiusA, radiusB, friction
          [, u8 mode, f32 stiffness, f32 restitution, f32 normalAngle, f32 openArcStart, f32 openArcSweep, u8 inside (v2)] }
```

충돌체는 원(capsule이 0, a 끝점만 사용) 또는 a에서 b까지 반지름이 radiusA에서 radiusB로 변하는 캡슐이며 반지름 단위는 캔버스 픽셀입니다. 위치는 아래 중 하나로 결정합니다.

- **메시 정점 추종**: mesh가 -1이 아니면 양 끝점은 현재 평가된 `vertexA` / `vertexB`에 고정되며, `(ax, ay)`와 `(bx, by)`는 메시의 2D 강체 회전에 연동되는 캔버스 공간 로컬 오프셋으로 동작합니다(0이면 정점에 직결). 치마 내부의 불완전한 다리 메시처럼 잘린 메시 바깥까지 충돌체를 매끄럽게 연장할 수 있으며, 편집기와 런타임이 동일한 배치·솔버 수식을 공유합니다.
- **디포머 추종**: deformer가 -1이 아니면(가상 본 가능) (ax, ay), (bx, by)는 해당 디포머 로컬 공간의 점입니다.
- **고정**: 둘 다 -1이면 양 끝점은 캔버스 고정점입니다.

friction은 0–1이며 접촉 시 상쇄하는 미끄러짐 비율입니다. 비기본 모드 사용 시 버전 2(`u8 mode`), 확장 모드나 연속 물리 파라미터(`stiffness`, `restitution`, `normalAngle`) 사용 시 버전 3으로 기록합니다.

- `0`(`Exclude`): 전방향 2D 실체 배척(스윕 선분 CCD로 모든 프레임레이트에서 터널링 방지).
- `1`(`SideEnvelope`): 2.5D 측면 포락선(치마-다리 등). 내부 천 파티클은 다리 앞을 자연스럽게 덮고, 좌우 토폴로지 외곽 파티클은 모든 활성 포락선의 합집합 수평 범위 바깥으로 구속합니다.
- `2`(`OneWayFloor`): `normalAngle`(기본 `90°` 위쪽 지지, 임의 각도 회전 가능) 방향의 단방향 배리어.
- `3`(`Contain`): 내부 구속 경계(영역 밖으로 벗어난 파티클을 내부로 당겨 유지).
- `4`(`ForceField`): 소프트 반발 쿠션 필드(부드럽게 밀어냄).

충돌은 시뮬레이션에서만 작동하며 `SIMS`의 각 시뮬레이션이 피해야 할 충돌체를 나열합니다.

## 확장 청크 `SIMS`(버전 1)

```
공용 헤더                    feature 4, hooks H1 | H4 | H6; parameters, physics groups는 각 시뮬레이션 대체 항목의 합집합
u32 n × {
  sref id, f32 fps, u32 substeps, f32 gravityX, gravityY, windX, windY, pinCompliance
  u32 n × { ref mesh, u32 vertexCount }                 대상 메시, 파티클은 이 순서로 배열
  array<f32> invMass, damping, windFactor, pinWeight, goalCompliance, goalOffsetX, goalOffsetY
  array<u32> anchorMesh (0xFFFFFFFF는 자신 추종), array<u32> anchorVertex
  array<u32> stretchA, stretchB; array<f32> rest, compliance, compressionCompliance
  array<u32> triA, triB, triC; array<f32> areaCompliance
  array<u32> bendT1, bendT2; array<f32> bendCompliance
  array<u32> weldA, weldB; array<f32> weightA, weightB, weldCompliance
  array<u32> longParticle, longRoot; array<f32> maxDistance
  u32 n × ref parameter                                 이 시뮬레이션이 대체하는 베이크 모드 파라미터
  u32 n × u32 physicsGroup                              이 시뮬레이션이 대체하는 진자 그룹(PHYS 인덱스)
  u32 n × { ref parameter, array<f32> keys, u32 n × { ref mesh, keys × array<f32> offsets } }   베이크가 추가한 정적 보정
  u32 n × u32 collider                                  COLL 인덱스
}
```

장면은 편집기의 XPBD 솔버(`XpbdSolver`)와 항목별로 일대일 대응합니다. 월드 공간은 캔버스 x, 부호 반전한 캔버스 y(y 위 방향)입니다. compliance가 음수이면 해당 제약이 없음(편집기의 무한대)을 뜻합니다.

시뮬레이션을 켜면 다음과 같이 동작합니다.

- **H1**: 대체된 모드 파라미터는 기본값을 유지하고 대응 진자 그룹은 건너뜁니다.
- **H4**: 대상 메시에서 정적 보정을 뺍니다(베이크가 키폼에 기록한 방식과 같이 키 사이를 선형 보간). 이때 평가된 대상 메시가 베이크되지 않은 리깅이며 각 파티클의 목표가 됩니다. 고정된 파티클은 자신 또는 추종 대상 메시 정점의 위치를 따릅니다.
- **H6**: `p2l_update`는 장면 자체의 fps로 고정 스텝을 진행합니다. 1회 업데이트당 최대 4스텝이며 초과 시간은 버리고 마지막 두 스텝 사이를 보간해 그립니다. `p2l_evaluate`는 직전 스텝만 그립니다. 첫 업데이트 시 파티클은 당시 포즈에 정지해 있습니다. `p2l_sim_reset`은 다음 업데이트를 처음부터 다시 시작하고 `p2l_sim_wind`는 호스트의 바람을 더합니다.

내보내기 시(런타임 및 웹 대상 전용) 편집기는 최종 리깅 위에서 베이크된 각 시뮬레이션을 재구축하고 보정합니다. 기본 포즈에서 모드 파라미터가 0이고 정적 보정이 정지 키에 있으므로 장면이 베이크 시점과 같습니다.

## 부가 청크(비필수, 버전 1, 공용 헤더 없음)

### `EXPR`

```
u32 n × { sref id, sref name, f32 fadeIn, f32 fadeOut, u32 n × { ref parameter, u8 blend (0 Add, 1 Multiply, 2 Overwrite), f32 value } }
```

표정은 Cubism의 exp3와 같습니다. 가중치 w는 사인 이징 기반 페이드 인·아웃 계수이며 각 혼합 방식은 다음과 같이 계산합니다.

- Add: 값 + v·w
- Multiply: 값 · (1 + (v − 1)·w)
- Overwrite: 값 · (1 − w) + v·w

여러 표정을 동시에 재생할 수 있으며, 우선순위(`p2l_set_expression_priority`) 순으로, 우선순위가 같으면 시작한 순서대로 적용합니다. `p2l_expression`은 표정 하나만 재생하고 나머지는 페이드 아웃합니다. 페이드 아웃 중인 표정을 다시 시작하면 남아 있는 가중치에서 이어집니다(나중에 시작한 같은 우선순위의 표정이 아직 표시 중이면 제외). 갱신 순서는 모션 클립 → 로직 그래프 → 표정 → 절차적 동작 → 물리입니다. 내보내기 시 편집기는 리깅에 존재하는 파라미터에 따라 미소, 슬픔, 분노, 놀람 4개 표정을 생성하고 해당 모듈 파라미터가 있으면 부끄러움, 졸림, 음침함을 추가하며 페이드 인·아웃은 각 0.5초입니다.

### `HITA`

```
u32 n × { sref id, sref name, u32 n × ref mesh }
```

클릭 영역은 소속 메시가 그리는 범위를 덮습니다. `p2l_hit_test(x, y)`는 파일 순서대로 해당 캔버스 점을 포함하는 보이는 메시가 있는 첫 번째 영역을 반환합니다. 내보내기 시 문서에 설정된 클릭 영역을 기록하며([내보내기 대상](EXPORT_TARGETS.md#클릭-영역) 참조), 문서에 설정이 없으면 `HitAreaHead`(얼굴)와 `HitAreaBody`(상의, 없으면 목 또는 하의)를 생성합니다.

### `UDAT`

```
u32 n × { u8 kind (0 = 메시), ref target, sref value }
```

메시의 사용자 데이터(가져온 CMO3 출처)로 `p2l_mesh_user_data`로 읽습니다.

### `POSE`

```
f32 fadeIn, u32 n × { u32 n × { ref part, u32 n × ref linkedPart } }
```

파츠 상호 배타 그룹은 Cubism의 pose3와 같습니다. 각 그룹은 동시에 파츠 하나만 표시하며 전환 시 선택된 파츠는 fadeIn초 동안 페이드 인되고 나머지는 Cubism 규칙(φ = 0.5, 뒷면 불투명도 임계값 0.15)에 따라 페이드 아웃됩니다. 링크된 파츠는 소속 파츠를 따릅니다.

이는 평가 이후의 한 단계로, 메시 불투명도에 모든 조상 파츠의 자세 불투명도를 곱합니다. 어떤 그룹에도 속하지 않은 파츠는 1이므로 `POSE`가 없는 파일의 평가는 변하지 않으며, 핵심 평가에서 파츠 불투명도는 여전히 메시 불투명도에 반영되지 않습니다. 초기에는 각 그룹의 첫 번째 파츠를 표시합니다.

호스트는 `p2l_pose_show(group, entry)`로 전환합니다. 내보내기 설정 `pose_groups`는 `파츠|파츠; 파츠|파츠`로 그룹을 지정하고 `파츠+링크파츠`로 링크를 표시합니다.

### `CEXT`

```
u32 n × { ref clip,
          u32 n × { f32 time, sref value },                                    이벤트, 시간 오름차순
          u32 n × { u8 target, i32 part, f32 fadeIn, f32 fadeOut,
                    f32 startTime, f32 startValue, u32 n × segment },          비파라미터 커브
          u32 n × { u32 curve, f32 fadeIn, f32 fadeOut } }                     클립 자체 커브의 페이드 인·아웃
```

모션 클립의 확장으로 Cubism motion3에서 파라미터 커브 외의 내용에 대응합니다. 비필수이며 이를 모르는 런타임은 `CLIP`의 파라미터 커브만 재생합니다. 클립당 최대 한 레코드입니다.

- **이벤트**(motion3의 `UserData`): 클립 시간이 이벤트 시각을 지날 때 `p2l_event_count` / `p2l_event`로 호스트에 알립니다. 반복 클립은 매 회전마다 한 번 발생하며 점프(`p2l_clip_seek`)로 건너뛴 이벤트는 발생하지 않습니다.
- **비파라미터 커브**: `target` 1 파츠 불투명도(`part`는 파츠 인덱스), 2 전체 불투명도, 3 눈 깜빡임 효과, 4 립싱크 효과(뒤 셋은 `part`에 -1 기록). 커브 세그먼트 인코딩은 `CLIP`과 같습니다. 파츠 불투명도와 전체 불투명도는 커브 값으로 직접 설정(페이드 인·아웃 미적용, Cubism과 동일)해 파츠 아래 메시와 전체 모델에 승수로 작용합니다. 눈 깜빡임 효과는 `EyeBlink` 역할 파라미터에 곱하고 립싱크 효과는 `LipSync` 역할 파라미터에 더합니다. 클립에 해당 파라미터 커브가 있으면 커브 값에, 없으면 클립 가중치로 현재 값에 적용합니다.
- **페이드 인·아웃**: 음수는 클립 설정을 따릅니다. `curve`는 `CLIP`에 기록된 해당 커브의 순번(파일에 존재하는 파라미터만 계산)입니다. 자체 페이드 인·아웃이 있는 커브는 Cubism 규칙으로 가중치를 구합니다(페이드 인 계수는 커브 또는 클립의 페이드 인, 페이드 아웃 계수는 커브 또는 클립의 페이드 아웃을 사용하며 둘을 곱함).

### `TOCH`(비필수, 버전 1)

```
u32 n × { ref mesh, u8 policy (0 PASSTHROUGH, 1 INTERACTIVE, 2 OCCLUDER) }
```

메시별 터치 정책 덮어쓰기를 희소하게 저장하며 `p2l_hit_test_ex`가 실시간 그리기 순서 앞쪽부터 평가합니다. `PASSTHROUGH`는 아래 메시로 통과, `INTERACTIVE`는 소속 `HITA`를 적중, `OCCLUDER`는 하단 영역을 차단합니다(1-bit 알파 마스크 컷아웃 통과 지원).

### `GRPH`(비필수, 버전 1)

```
u16 registerCount, u16 stateSlots
u32 n × { sref name, f32 defaultValue }          호스트 기록 가능 입력 슬롯
u32 n × op                                       평탄 AOT 바이트코드 명령(연산/감쇠/파라미터·상태 입출력)
u32 n × { sref id, u16 initialState,
          u32 s × { sref id, i32 clip, u8 layer, f32 fadeIn, u16 onFinish, i32 expression },
          u32 t × { u16 from (0xFFFF 임의), u16 to, u16 condReg, u8 priority, f32 fadeTime } }
```

편집기 이중 모드 로직 그래프에서 컴파일된 AOT 바이트코드와 상태 머신입니다. `GRPH`가 없는 모델은 0-비용으로 건너뛰며, 존재 시 사전 할당된 레지스터 버퍼에서 힙 할당 없이 실행합니다.

### `MCOL`(비필수, 버전 1)

```
u32 n × { ref mesh, f32 friction, f32 margin, u8 mode,
          f32 extendTop, f32 extendBottom, f32 extendLeft, f32 extendRight,
          f32 stiffness, f32 restitution, f32 normalAngle, u32 simMask,
          u8 inside, u32 openCount × u32 edgeIdx }
```

지정 ArtMesh를 2D CCD 충돌 윤곽으로 등록합니다(로드 시 결정론적으로 정렬된 외곽 에지 추출). 모드·4방향 연장·강성/반발/각도·`simMask`·내부 유지(`inside`) 및 개구부 에지 인덱스(`openEdges`)를 지원합니다. 충돌체가 64비트 `simMask` 또는 명시적 `simIds`를 사용하는 경우, 구버전 `MCOL` v1 리더를 깨뜨리지 않고 비필수 동반 청크 **`MCSM`(버전 1)**(`u32 n × { u32 mcolIndex, u64 simMask, u32 idCount × sref simId }`)을 추가로 기록합니다.

### `WALL`(비필수, 버전 1)

```
u32 n × { sref id, i32 mesh, u32 vertex, array<f32> points,
          u32 openCount × u32 segIdx, u8 twoSided, u8 flipNormal,
          f32 friction, f32 stiffness, f32 restitution, u32 simMask }
```

자유롭게 그린 열림/닫힘 꺾은선 장벽(고정 또는 메시 정점 추종)으로, 선분별 개구부와 단면/양면 법선을 지원합니다. `SIMS` 버전 2의 파티클별 페인트 충돌 맵(`collKind`, `collWeight`, `collDirX`, `collDirY`)과 결합해 자유 겹침, 실체 차단, 방향 회피 가장자리를 직접 정의합니다.

### `SURF`(비필수, 버전 1)

```
u32 n × { sref id, ref mesh, f32 tlU, tlV, trU, trV, brU, brV, blU, blV }
```

내장 동적 서피스 설명자입니다. 네 모서리 UV는 메시 로컬 정규화 좌표 `0..1`이며 런타임이 아틀라스 내 실제 UV 범위로 자동 매핑해 3×3 평면 호모그래피를 계산하고 `SHADER_SURFACE_FS` 및 가림 인식 포인터/IME 좌표 변환에 사용합니다.

확장 청크 공통 제약:

- 핵심 평가의 특정 기여분(예: 보정 키폼, `ParamSim*` 구동 형태)만 대체하거나 보완하며, 파라미터, 모션, 동작, Cubism 진자는 그대로 구동합니다.
- 기본값은 꺼짐입니다. 호스트가 `p2l_set_advanced(features)`로 켜며, 껐을 때 평가 결과는 핵심 청크만 있는 파일과 비트 단위로 일치합니다.
- 라이터는 핵심 청크에 대응하는 Cubism 베이크 결과를 항상 유지합니다.

## 런타임과 라이터

- **읽기**: v1과 v2를 모두 지원하며 둘 다 같은 메모리 구조 `Rig`로 해석하므로 평가 코드는 하나뿐입니다.
- **쓰기**: `P2lrtTarget`은 기본적으로 v2를 씁니다. 내보내기 옵션 `v1`은 핵심 내용만 v1 레이아웃으로 쓰며, 이때 확장 데이터가 있으면 `CapabilityScan`이 베이크 형태로 보존됨을 보고합니다. `compress`는 크기가 줄어드는 청크를 deflate(`zstd`와 함께 쓰면 zstd)로 압축하고, `compact_floats`는 좌표와 UV를 `f16`/`unorm16`으로 압축하며, `strip_names`는 이름을 제거합니다. `advanced`는 고급 확장 청크 출력 여부를 제어하고, `hidden_parts` / `hidden_meshes` / `guide_parts`는 공유 `RigIrVisibility`를 통해 숨겨진 객체를 클리핑합니다.
- **기능 조회**: 신규 `p2l_format_support()`가 지원하는 주 버전과 청크 태그·버전 목록을 반환합니다. `p2l_rig_load_ex(bytes, len, flags)`의 flags bit0은 CRC 검증을 요구합니다.
- **압축 의존성**: Rust 읽기 측은 순수 Rust `miniz_oxide`(deflate)와 `ruzstd`(zstd 디코딩)를 사용해 WASM 컴파일을 지원합니다. Kotlin 쓰기 측 deflate는 JDK `Deflater`, zstd는 순수 Java `aircompressor`를 사용합니다.
- **바이트 안정성**: 같은 IR을 두 번 쓰면 바이트가 동일하며 이름 제거와 배열 인코딩은 환경에 영향받지 않고 내보내기 옵션으로만 결정됩니다.

## 검증

- **v1/v2 비트 단위 일치**: `RuntimeConformanceTool`의 모든 무작위 모델, 샘플, 물리 궤적을 v1과 v2로 동시 출력해 런타임 평가 결과를 `to_bits()`로 비교하며 정점, 불투명도, 색상, 그리기 순서가 완전히 일치해야 합니다.
- **리더**: v1 허용, v2 최소 파일 허용, 알 수 없는 선택 청크 건너뛰기, 알 수 없는 필수 청크 거부 및 태그 보고, 청크 범위 이탈·겹침·초과 읽기·부족 읽기·중복 정규 태그·필수 핵심 청크 누락·잘못된 정렬·CRC 불일치(검증 활성 시) 모두 거부. Rust(`runtime/src/tests.rs`)와 Kotlin(`P2lrtTest.kt`) 각각 한 세트씩 보유합니다.
- **재현성**: 같은 IR과 같은 설정으로 두 번 쓰면 바이트가 같으며, `STRS` 중복 제거 후 쓰기 순서와 무관하게 내용이 일치합니다.
- **압축**: 같은 모델을 미압축, deflate, zstd로 출력해 압축 해제 후 청크 내용의 바이트 일치와 평가 비트 일치를 확인합니다. `raw_length` 불일치, 잘린 압축 스트림, 예약 압축 방식은 모두 거부하며 Kotlin 쓰기, Rust·WASM 읽기를 모두 포괄합니다.
- **`PGUI`**: 그룹 트리, 2D 조이스틱, 스냅 값을 쓰고 다시 읽었을 때 `RigIR`과 일치하며 `PGUI`를 제거해도 평가가 변하지 않습니다.
- **배열 인코딩**: f16 / unorm16 모델과 f32 모델의 정점 오차가 인코딩 정밀도 이내임을 별도 보고하며 비트 일치 코퍼스에는 넣지 않습니다.
- **크로스 언어**: Kotlin 쓰기, Rust 읽기, WASM 빌드가 동일한 리더 테스트를 통과합니다.
- **확장 존재 시 Cubism 모드 불변**: 확장 청크가 있는 파일은 특성 비트가 0일 때 확장 청크를 뺀 같은 파일과 평가가 비트 단위로 일치하며, 켰다가 다시 꺼도 일치합니다(잔류 상태 없음).
- **확장 참고 구현**: 모든 확장 청크는 Kotlin 참고 구현을 갖추어 일치성 대조 코퍼스에 포함합니다.
