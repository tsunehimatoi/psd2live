<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/RUNTIME.md) · [English](../../en/spec/RUNTIME.md) · **한국어** · [日本語](../../ja/spec/RUNTIME.md)

# PSD2Live 런타임

[문서 목록](../README.md) · [`.p2lrt` 2.0 형식](P2LRT_V2.md) · [내보내기 대상](EXPORT_TARGETS.md)

`runtime/`은 PSD2Live가 컴파일한 `.p2lrt` 모델을 재생(파라미터 구동 변형, 물리, 모션 클립)하는 독립 Rust 라이브러리(MIT)이며, C ABI를 통해 다른 언어와 엔진에서 호출할 수 있습니다. 편집기도 `:format-eval`(JDK 25 Foreign Function & Memory API)을 통해 동일한 라이브러리를 호출합니다.

## 구성과 3계층 아키텍처

### 3계층 설계 개요

`.p2lrt`와 `p2l-runtime`은 확장과 호스트 덮어쓰기를 비활성화할 때 핵심 평가와 비트 단위로 일치하는 3계층 설계를 따릅니다.

1. **코어 동등 계층 및 부가 데이터(Cubism-equivalent Core + Sidecars)**: 파라미터, Warp/회전/블렌드 셰이프 디포머, 메시, Glue, 드로우 트리, 진자 물리(`PHYS`), 모션 클립, 절차적 동작 및 부가 청크(`EXPR`/`HITA`/`UDAT`/`POSE`/`CEXT`)를 포함합니다. 확장과 덮어쓰기를 끄면 `.moc3` 평가와 비트 단위로 일치하며, 선택형 클린룸 `cubism-host`로 동일 API에서 사용자 제공 코어의 `.moc3` 모델도 로드할 수 있습니다.
2. **호스트 덮어쓰기 및 세밀한 제어 계층(Low-level Host Overrides)**: 호스트 오케스트레이션과 편집기 직결을 위해 단계별 갱신(`p2l_update_stages`), 파라미터 덮어쓰기(`p2l_set_parameter_override`), `Rig`/`Part`/`Mesh` 불투명도 및 색상 덮어쓰기, 메시 그리기 순서·터치 정책 덮어쓰기, 일괄 해제 및 파라미터 초기화(`p2l_clear_overrides`, `p2l_reset_parameters`), O(1) `*_index` 조회, 점유 사각형 클러스터(`p2l_occupied_rects`), 저전력 텔레메트리(`p2l_frame_telemetry`), 사용자 정의 할당자(`p2l_set_allocator`)를 제공합니다.
3. **선택형 고급 확장 및 공통 렌더러(Optional Extensions & Renderers)**: [P2LRT_V2.md](P2LRT_V2.md)에 정의된 `H1`–`H6` 훅 위에서 네이티브 본·스키닝(`BONE`/`SKIN`), XPBD 천 시뮬레이션·충돌(`SIMS`/`COLL`/`MCOL`/`WALL`), 로직 그래프 VM(`GRPH`), 동적 외부 서피스(`SURF`)를 연결하고, CPU 소프트웨어 래스터(`p2l_render`)와 6개 네이티브 GPU 백엔드로 공통 렌더링합니다.

### 구성 요소와 빌드

| 구성 요소 | 위치 | 라이선스 |
| --- | --- | --- |
| `.p2lrt` 출력 및 내보내기 대상 `p2lrt` | `:targets:runtime`(`P2lrt`, `P2lrtTarget`) | MIT |
| 읽기, 평가, 물리, 모션 클립, C ABI | `runtime/`(crate `p2l-runtime`, cdylib + staticlib) | MIT |
| C 헤더 파일 | `runtime/include/p2l_runtime.h` | MIT |
| JVM 바인딩 | `:format-eval`(`P2lRuntime`, `NativeGeometryEvaluator`) | MIT |
| 웹 플레이어 | `:targets:web`(내보내기 대상 `web`: 페이지, `p2l.js`, WASM 빌드) | MIT |
| Godot 4 노드 `P2LCharacter` | `runtime/godot/`(GDExtension, Godot 4.3+), 데모 프로젝트 `runtime/godot/demo/` | MIT |

- **빌드 및 피처 구성**: `runtime/`에서 `cargo build --release`를 실행하면 동적 라이브러리(Windows의 경우 `p2l_runtime.dll`, 릴리스 프로필은 기본 LTO 및 `strip = "symbols"` 적용)가 생성됩니다. 기본 피처는 `["host-allocator", "gpu-all"]`이며 `gpu-all`은 6개의 세분화된 GPU 백엔드(`gpu-d3d12`, `gpu-d3d11`, `gpu-metal`, `gpu-opengl`, `gpu-vulkan`, `gpu-software`)를 포함합니다. `--no-default-features`로 필요한 백엔드만 선택하거나 `--features host-allocator`만 활성화해 내장 GPU 백엔드가 없는 경량 `-lite` 빌드를 만들 수 있습니다(비활성화된 `p2l_gpu_create_*`도 ABI 호환 스텁으로 내보내지며 `NULL` 반환). Godot 4 확장(`runtime/godot/Cargo.toml`)은 `default-features = false`를 사용합니다. Gradle의 `buildRuntime`은 `cargo`가 있으면 자동으로 빌드·패키징하고, 없으면 `fetchPrebuiltRuntime`으로 해시가 일치하는 사전 빌드 라이브러리를 내려받거나 편집기 평가기로 폴백합니다. `P2lRuntime.locate()`는 시스템 속성 `psd2live.runtime.library`, 환경 변수 `PSD2LIVE_RUNTIME`, 시스템 속성 `psd2live.runtime.dir`, 앱 리소스 디렉터리, `java.library.path`의 절대 경로 디렉터리 순으로 탐색합니다(현재 작업 디렉터리는 탐색하지 않음).
- **편집기 통합 및 독립 데스크톱 호스트(`native/desktop-host`)**:
  - 내보내기 베이크(Spine, DragonBones, glTF, Unity)는 우선 `NativeGeometryEvaluator`로 평가합니다. 소프트웨어 미리보기는 `NativePreview`가 백그라운드에서 컴파일한 뒤 런타임으로 전환합니다(`-Dpsd2live.preview.runtime=false`로 비활성화 가능).
  - 데스크톱 편집 캔버스와 미리보기 뷰포트는 순수 `p2l-runtime` 네이티브 GPU 백엔드(Windows Direct3D 12 / Direct3D 11, macOS Metal, OpenGL 3.3 / ES 3.0, Vulkan 1.1+ 및 소프트웨어 폴백)로 2D 레이어 메시 씬을 구동합니다. 데스크톱 GUI 전용 Skiko 창 연동 프로브와 제로카피 GPU 편집기 벡터 오버레이는 별도 크레이트 `native/desktop-host/`(`psd2live_desktop_host`, `buildDesktopHost` / `fetchPrebuiltDesktopHost`로 빌드·수신)로 분리되어 있으며, 데스크톱 배포판에만 번들되고 헤드리스 패키지나 MIT `p2l-runtime`에는 절대 포함되지 않습니다. 고급 모드는 스키닝과 정밀 링크를 켜고, 미리보기 물리 스위치는 `p2l_update_stages(dt, P2L_STAGE_SIM)`으로 실시간 시뮬레이션을 진행하며 작업 공간에서 이미 합성된 물리는 중복 계산하지 않고 그대로 유지합니다.
  - 또한 `p2l-runtime` 기반의 독립 경량 크로스 플랫폼 뷰어 [`p2l-player`](https://github.com/tsunehimatoi/p2l-player)(MIT, JVM 불필요)를 제공합니다.

## `.p2lrt` 형식 개요

리틀엔디안 바이너리로 컴파일된 IR(캔버스, 파라미터, 부모 우선 정렬 디포머, 파츠, 메시, Glue, 드로우 트리, 텍스처 페이지, 물리 그룹, 모션 클립, 파라미터 역할)을 조밀하게 저장하며, 모든 객체 참조는 인덱스를 사용합니다.

- 기본 출력은 버전 2입니다(청크 디렉터리, 16바이트 정렬, CRC, 문자열 테이블, 인코딩 배열, `PGUI` / `META`, 핵심 네이티브 프리미티브 `BONE` v2 / `INFL` / `SLCE` 및 선택적 확장 청크; 전체 명세는 [P2LRT_V2.md](P2LRT_V2.md) 참조).
- 내보내기 옵션 `v1`은 버전 1 단일 순차 스트림을 출력하고, `compress`(`zstd` 추가 시 zstd 선택)는 압축 가능한 청크를 축소하며, `compact_floats`는 위치와 UV를 `f16` / `unorm16`으로 압축하고, `strip_names`는 표시 이름을 제거합니다. `hidden_parts` / `hidden_meshes` / `guide_parts`는 공유 가시성 클리핑으로 숨겨진 객체를 걸러 냅니다.
- 리더(`runtime/src/rig/`, `container.rs`)는 v1과 v2를 모두 지원해 동일한 메모리 구조 `Rig`로 파싱하며, 범위 초과·정렬·길이를 엄격히 검증하고 알 수 없는 선택 청크는 건너뛰며 알 수 없는 필수 청크는 거부합니다.

## 평가 규칙

각 메시의 캔버스 픽셀 좌표(y 아래 방향) 정점, 불투명도, 곱하기/스크린 색상 및 그리기 순서를 출력합니다.

- **파라미터**: 유효 범위로 클램프합니다. 반복(repeat) 파라미터는 범위 밖의 값만 래핑하며 양 끝값은 그대로 유지합니다.
- **키폼 그리드**: 다중 선형 보간을 수행하며, 특정 키 포인트와의 거리가 0.001 미만이면 해당 포인트를 직접 취합니다. 희소 그리드의 누락된 격자점은 영(0) 형태로 계산하고 가중치를 재분배하지 않습니다. 플래그 채널은 현재 값 이하의 가장 가까운 키 포인트를 취합니다.
- **Warp**: 단위 정사각형 내부에서는 쌍선형 또는 `(1,0)–(0,1)` 대각 삼각 보간을 수행합니다. 외부는 `[-2, 3]²` 범위까지 가상 외곽 셀로 연장하고, 그보다 먼 곳은 네 모서리 평균 아핀 프레임으로 폴백합니다.
- **회전 디포머**: 각도는 키폼 각도에 기준 각도를 더합니다. 부모가 회전 디포머면 변환·각도·스케일을 중첩합니다(부모가 수직 반전 또는 음수 스케일이면 180° 추가 회전). 부모가 Warp면 강체 프레임을 유지하고, 원점은 격자를 통해 매핑하며 각도는 원점 위 0.1 지점의 v 방향을 따르고 스케일은 상위의 가장 가까운 회전을 상속합니다.
- **블렌드 셰이프**: 파라미터에 따라 인접 키 포인트 사이를 선형 혼합하고(중립 및 빈 키 포인트는 미기여), 가중치에 제한 파라미터의 구간 선형 계수를 곱해 기본 포즈 대비 차이를 더합니다.
- **불투명도, Glue 및 그리기 순서**: 일반 디포머 계층은 음수가 아닌 누적 곱 불투명도를 유지하며(상한을 미리 클램프하지 않음), 블렌드 셰이프 디포머와 최종 메시/슬라이스 출력에서 `[0, 1]`로 클램프합니다(파츠 불투명도는 메시 불투명도에 미포함, 불투명도가 0인 오프스크린 격리 그룹은 즉시 컬링). Glue는 모든 변형 이후 가중치×강도만큼 정점을 서로 당깁니다(Cubism v5+ Glue 블렌드 셰이프 지원). 드로우 트리는 각 그룹 하위 항목의 평가된 그리기 순서로 정렬하며(0.001을 더한 뒤 내림, 동값은 트리 순서 유지), 숨겨진 메시는 그리지 않습니다.

## 고급 모드, 물리, 모션 및 절차적 동작

- **고급 모드**(기본 꺼짐, `p2l_set_advanced`로 활성화; 꺼진 상태에서는 핵심 평가와 비트 단위로 일치하며 레이아웃은 [P2LRT_V2.md](P2LRT_V2.md) 참조):
  - 런타임 스키닝(`P2L_SKIN`): 2본 선형 혼합과 키 간 원호 보정으로 키 위에서는 베이크와 완전히 일치하며, 가상 본과 `p2l_bone_*` 조회를 지원합니다.
  - 정밀 링크(`P2L_EXACT_LINKS`): 공원(co-circular) 피벗을 원호 보간합니다.
  - 실시간 시뮬레이션 및 충돌(`P2L_SIM` / `P2L_COLLISION`): 편집기와 동일한 XPBD 솔버로 베이크된 시뮬레이션을 실시간 실행합니다. 원형·테이퍼드 캡슐·ArtMesh CCD 충돌체와 3가지 충돌 모드(`Exclude` 스윕 2D 배척, `SideEnvelope` 2.5D 측면 포락선, `OneWayFloor` 단방향 바닥면)를 지원하며, 메시 추종 충돌체 끝점은 메시 회전에 연동되는 로컬 오프셋으로 불완전 메시 외부까지 연장할 수 있습니다. 대화형 천 잡기(`p2l_sim_grab_*`)와 자동 감쇠 외력 관성(`p2l_inject_external_force`)도 제공합니다.
- **물리**: Cubism `physics3.json` 의미와 호환되며(중점 정규화, 고정 스텝 보간, 각도 출력만 스케일 적용, 5초 초과 시 초기화), 수직(Y) 입출력(`PHYS` v2), 사용자 지정 중력/바람(`PHYS` v3), 런타임 바람 덮어쓰기(`p2l_physics_wind`), 안정화(`p2l_physics_stabilize`)를 지원합니다.
- **모션 클립**: 선형, 제한 베지어, 계단, 역계단 곡선을 지원합니다. 단일 레이어 재생은 코사인 이징 크로스페이드를 지원하며, 다중 레이어 재생은 최대 `P2L_MAX_LAYERS`(16)개 레이어와 우선순위 관리를 지원합니다.
- **절차적 동작 및 로직 그래프**: 눈 깜빡임(`EyeBlink`, `p2l_blink_settings`, 표정으로 눈을 감을 때 자동 억제), 호흡(`Breath`), 시선 추종(`look_at`, 큰 고개 회전 시 자동 감쇠), 립싱크(`lip_sync` / `p2l_lip_sync_samples`) 및 0-할당 AOT 바이트코드·상태 머신 VM(`GRPH`)을 지원합니다. 갱신 순서는 **모션 클립 → 로직 그래프 → 표정 → 절차적 동작 → 물리 → 변형 및 실시간 시뮬레이션**입니다.

## C ABI (현재 버전 1.10)

헤더에 `P2L_ABI_VERSION_MAJOR = 1`, `P2L_ABI_VERSION_MINOR = 10`이 정의되어 있으며, 호스트는 `P2L_ABI_COMPATIBLE(p2l_abi_version())`으로 호환성을 확인합니다(총 219개 순수 C 함수 내보내기 — Skiko, 편집기 오버레이 등 데스크톱 전용 훅 미포함).

- **기본 흐름(1.0)**: `p2l_rig_load` / `p2l_rig_load_ex` → 포즈 설정(`p2l_parameter_values` / `p2l_set_parameter`) → `p2l_update(dt)` 또는 `p2l_evaluate` → 정점/색상/불투명도/그리기 순서 및 텍스처 읽기(`p2l_texture_png` / `p2l_texture_info`). 표정(`p2l_expression`), 히트 테스트(`p2l_hit_test`), 사용자 데이터(`p2l_mesh_user_data`), 파츠 상호 배타 포즈(`p2l_pose_show`)를 지원합니다.
- **ABI 1.1**: 모델과 인스턴스 분리(`p2l_model_load` 스레드 간 읽기 전용 공유 + `p2l_rig_create` 독립 핸들, 단일 핸들은 비스레드 안전), 단계별 갱신(`p2l_update_stages`), 호스트 파라미터 덮어쓰기 레이어(`p2l_set_parameter_override`), 파츠 및 격리 그룹 명령 스트림(`p2l_render_commands` / `p2l_part_*`), `PGUI` / `META` 조회.
- **ABI 1.2**: 다중 모션 레이어 및 우선순위(`p2l_play_layer` / `p2l_set_layer_weight`), `CEXT` 이벤트 및 비-파라미터 곡선(`p2l_event_*`), 다중 표정 중첩(`p2l_expression_add` / `remove`), 전체 불투명도 및 색상 덮어쓰기, 물리 바람/안정화 및 동작 파라미터 제어.
- **ABI 1.3**: 내장 CPU 소프트웨어 렌더링(`p2l_render`, `p2l_render_texture`).
- **ABI 1.4**: 메시별 변경 플래그(`p2l_mesh_changes`, Cubism dynamic flags 대응), 로그 콜백(`p2l_set_log`), 사용자 정의 호스트 할당자(`p2l_set_allocator`, 첫 할당 전 단일 스레드에서 호출 필수, 기본 피처 `host-allocator` 제공).
- **ABI 1.5–1.6**(선택 활성화·미사용 기능 0-오버헤드·핫패스 0-할당):
  - **깊이 순 터치 및 알파 컷아웃**: `p2l_hit_test_ex`(그리기 순서 관통, 1-bit 지연 알파 마스크, `OCCLUDER` 차단), `p2l_set_mesh_touch_policy` / `p2l_mesh_touch_policy`, GPU 리드백 없는 점유 사각형 클러스터(`p2l_occupied_rects`), 메시 경계(`p2l_mesh_bounds`).
  - **로직 그래프 및 상태 머신 VM**: `p2l_graph_*` 입력과 `p2l_state_machine_*` 상태 조회·전환(편집기 이중 모드 로직 그래프 패널과 연동).
  - **대화형 천 물리 및 충돌**: 순간 외력 관성 주입(`p2l_inject_external_force`), 소프트 천 잡기(`p2l_sim_grab_begin` / `move` / `end` / `tension`), ArtMesh CCD 충돌체 등록(`p2l_sim_add_mesh_collider` / `clear`).
  - **내장 동적 서피스 및 셰이더**: 제로카피 외부 텍스처 바인딩(`p2l_surface_bind_texture`), 3×3 평면 호모그래피(`p2l_surface_homography`), 가림 인식 화면/UV 양방향 투영(`p2l_surface_screen_to_uv` / `uv_to_screen`), 내장 OpenGL 3.3 Core / ES 3.0 셰이더(`p2l_gl_shader_source`).
  - **상주 저전력 텔레메트리**: `p2l_frame_telemetry`로 전역 수렴 여부, 다음 내부 이벤트까지의 기상 밀리초, 더티 영역을 반환합니다.
- **ABI 1.7–1.8(네이티브 크로스 플랫폼 GPU 렌더링 및 모바일 Host)**:
  - **ABI 1.7**: 네이티브 동일 디바이스/동일 큐 **Metal** 및 **Direct3D 12** GPU 렌더링 백엔드(및 헤드리스/무드라이버 환경용 참조 소프트웨어 GPU 백엔드)로 제로카피 모델 미리보기와 바이너리 캔버스/아틀라스 장면 스트림을 지원합니다(사전 컴파일 DXBC 및 `.metallib` 셰이더).
  - **ABI 1.8**: 네이티브 **OpenGL 3.3 Core / OpenGL ES 3.0**(표준 `p2l_gpu_target_gl_framebuffer` 포함), **Direct3D 11**, **Vulkan 1.1+** GPU 렌더링 백엔드를 추가해 순수 2D 레이어 메시 씬에 집중하고, **iOS Metal**과 Android / iOS / HarmonyOS NEXT용 선택적 Cubism Host 지원을 보완했습니다.
- **ABI 1.9**:
  - **전체 행렬 드로잉**: `p2l_gpu_draw_rig_transform`을 추가했습니다. `p2l_render`와 같은 전체 행렬(`[a, b, c, d, tx, ty]`)로 모델을 GPU에서 그리며, 임의의 위치·크기·각도와 반전을 지원합니다. 행렬에 NaN이나 무한대가 있으면 `false`를 반환합니다. 배율과 오프셋만 받는 `p2l_gpu_draw_rig`는 그대로입니다.
  - **표정 우선순위**(`p2l_set_expression_priority`): 시작한 순서와 관계없이(로직 그래프가 시작한 표정 포함) 우선순위가 낮은 표정부터 높은 표정 순으로 적용하며, 우선순위가 같으면(기본값 0) 나중에 시작한 표정을 나중에 적용합니다. 우선순위는 리그별로 유지되고, 표정이 재생되는 중에 바꿔도 페이드가 처음부터 다시 시작되지 않습니다. `p2l_expressions_playing`은 기존과 같이 시작한 순서대로 반환합니다.
  - **페이드 아웃 중인 표정 다시 시작**: `p2l_expression`, `p2l_expression_add`, 로직 그래프 중 무엇으로 시작하든 남아 있는 가중치에서 이어지며, 먼저 내려가지 않고 전체 페이드 인 시간에 걸쳐 1까지 올라갑니다. 중지한 뒤 `p2l_update` 호출 없이 다시 시작하면 중지하지 않은 것처럼 계속 재생됩니다. 단, 우선순위가 같은 다른 표정이 나중에 시작되어 아직 재생 중이거나 페이드 아웃 중이면 0부터 페이드 인하며 나중에 시작된 표정 위에 적용되고, 남아 있던 부분은 원래 자리에서 계속 페이드 아웃됩니다.
  - **효력이 없는 마스크**(`p2l_mesh_changes`의 `P2L_MESH_INACTIVE`): 값이 메시 모양, 상위 디포머 또는 소속 파트의 키 범위를 벗어나거나 상위 본이 비활성화되면 그 메시는 효력을 잃고 아무것도 마스킹하지 않습니다. `p2l_render`, GPU, 웹, Godot의 결과가 같으며, 마스크를 직접 그리는 호스트는 이 메시를 제외해야 합니다. 숨겨졌거나 투명한 메시는 계속 마스크로 작동합니다. Cubism `.moc3` 모델은 이 플래그를 보고하지 않으며, 마스크는 값과 관계없이 클리핑합니다.
- **ABI 1.10**:
  - **메시별 불투명도 및 그리기 순서 덮어쓰기**: `p2l_set_mesh_opacity` / `p2l_mesh_host_opacity` 및 `p2l_set_mesh_draw_order` / `p2l_mesh_host_draw_order`를 추가하여 원본 키폼을 수정하지 않고 개별 메시의 불투명도나 그리기 순서를 덮어쓸 수 있습니다(`NaN`을 전달하면 덮어쓰기를 해제하고 평가 순서로 복원하며 격리 그룹 클램핑 및 변경 플래그를 유지).
  - **덮어쓰기 일괄 해제 및 파라미터 초기화**: `p2l_clear_overrides(rig, mask)`(`P2L_OVERRIDE_PARAMETERS`, `P2L_OVERRIDE_OPACITY`, `P2L_OVERRIDE_COLORS`, `P2L_OVERRIDE_DRAW_ORDER`, `P2L_OVERRIDE_TOUCH`, `P2L_OVERRIDE_ALL` 비트 플래그)와 `p2l_reset_parameters(rig)`를 추가해 호스트 덮어쓰기를 일괄 해제하거나 모든 파라미터를 기본값으로 되돌립니다.
  - **O(1) ID→인덱스 조회 모음**: `p2l_clip_index`, `p2l_mesh_index`, `p2l_part_index`, `p2l_bone_index`, `p2l_expression_index`, `p2l_hit_area_index`, `p2l_surface_index`를 추가하고, 기존 `p2l_parameter_index` / `p2l_graph_input_index`와 함께 지연 해시 테이블 기반 O(1) 조회로 통합했습니다(중복 시 최초 일치 유지).
  - **호스트 색상 및 표정 상태 조회**: 활성 곱하기/스크린 색상 덮어쓰기를 확인하는 `p2l_mesh_host_colors` / `p2l_part_host_colors`와 현재 페이드 가중치 및 호스트 우선순위를 반환하는 `p2l_expression_weight` / `p2l_expression_priority`를 추가했습니다.
  - **Unity / .NET 래퍼 확장**: `P2l.cs`의 `P2lRig`에 파라미터 덮어쓰기, 일괄 해제, O(1) 인덱스 조회, 다중 레이어 클립, 표정 가중치/우선순위, 파츠·메시 불투명도/색상/그리기 순서 덮어쓰기 및 히트 테스트 헬퍼를 추가했습니다.
- **안전 경계**: 모든 함수는 null 핸들을 허용합니다. 내부 패닉은 FFI 경계를 넘어 전파되지 않으며, 핸들은 무효 상태로 전환되고 `p2l_rig_failure`로 원인을 보고합니다(WASM 대상 제외).

## 렌더링 아키텍처, 소프트웨어 렌더링 및 멀티 플랫폼 통합

- **렌더링 경로**: 내장 멀티 플랫폼 네이티브 GPU 백엔드(`p2l_gpu_*`: Direct3D 12, Direct3D 11, macOS/iOS Metal, OpenGL 3.3 Core / OpenGL ES 3.0, Vulkan 1.1+ 및 참조 소프트웨어 GPU)로 직접 그리거나, 호스트가 평가된 기하·속성을 읽어 `p2l_runtime.h` 상단에 정의된 프리멀티플라이드 부동소수점 합성 규칙대로 렌더링하는 두 경로를 모두 지원합니다(`:format-compile`의 `SoftwareRasterizer`와 일치하며 18종 색상 혼합 모드, Porter-Duff 알파 모드, 텍스처 알파 기반 정·역 마스크 및 중첩 격리 그룹 지원).
- **CPU 소프트웨어 렌더링(`p2l_render`)**: 가장 최근 평가 결과를 RGBA8 버퍼로 래스터화합니다. 비-인터레이스 PNG 디코더를 내장하며, KTX2 및 외부 텍스처 페이지는 `p2l_render_texture`로 제공합니다. 자체 GPU 렌더러가 없는 호스트나 썸네일/검증 용도에 적합합니다.
- **사전 빌드 배포판**:
  - **독립 MIT 릴리스([`tsunehimatoi/p2l-runtime`](https://github.com/tsunehimatoi/p2l-runtime/releases/latest))**: 매 릴리스마다 순수 `.p2lrt` 표준판과 `-cubism-host` 변형을 함께 제공하며, 전체(`gpu-all`) 및 경량 `-lite`(평가 + CPU `p2l_render`, 내장 GPU 백엔드 제외) 데스크톱 C/C++ SDK(Windows x64/arm64, macOS universal2, Linux x86_64/aarch64 glibc 및 정적 `musl`), Android NDK(`arm64-v8a`, `armeabi-v7a`, `x86_64`), iOS `P2lRuntime.xcframework`(`arm64` 기기 + `arm64`/`x86_64` 유니버설 시뮬레이터), Web/WASM, Godot 4.3+ 애드온(데스크톱 + Android, `default-features = false` 경량 빌드), Unity UPM(데스크톱 + Android + iOS)을 포함합니다.
  - **PSD2Live 번들 및 소스 캐시**: PSD2Live 데스크톱 패키지는 네이티브 `p2l_runtime`(`cubism-host` 포함)과 별도의 `psd2live_desktop_host`를 함께 내장하고, 6개 플랫폼 헤드리스 포터블 패키지는 `p2l_runtime`만 내장합니다(`psd2live_desktop_host` 미포함). 메인 저장소의 롤링 프리릴리스 `runtime-prebuilt`는 `cargo`가 없는 소스 빌드를 위해 Windows / Linux / macOS(`x86_64`·`aarch64`) 6개 타깃의 `p2l_runtime` 및 `psd2live_desktop_host` 공유 라이브러리를 제공합니다.
- **언어 및 플랫폼 바인딩**(자세한 내용은 [`runtime/bindings/README.md`](../../../runtime/bindings/README.md) 참조):
  - **C/C++**: 헤더 파일 및 `runtime/examples/c/render_example.c`
  - **.NET / Unity**: `bindings/csharp/P2lNative.cs`(219개 전체 P/Invoke 선언 자동 생성), `P2l.cs` 및 소프트웨어 렌더링 컴포넌트 `bindings/unity/P2LCharacter.cs`
  - **Android / iOS**: `runtime/build_android.sh`가 NDK로 `arm64-v8a` / `armeabi-v7a` / `x86_64`용 `libp2l_runtime.so`를 빌드하며, CI에서 iOS XCFramework를 함께 빌드합니다.
  - **Web**: 내보내기 대상 `web`이 `index.html`, `p2l.js`(ES 모듈 `P2LPlayer`), `p2l_runtime.wasm`(런타임 수정 후 `./gradlew :targets:web:updateWasm`으로 갱신)을 출력하며, WebGL에서 모든 혼합 모드, 마스크, 격리 그룹, 고급 모드 전환을 완전히 구현합니다.
  - **Godot 4**: `runtime/godot/`이 `P2LCharacter` 노드를 제공하며, 헤더 규칙에 따라 셰이더와 오프스크린 뷰포트로 모든 혼합 모드, 정·역 마스크, 중첩 격리 그룹을 구현합니다.

### 플랫폼 및 GPU 백엔드 호환성 매트릭스(ABI 1.10)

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
