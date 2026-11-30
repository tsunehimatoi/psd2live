<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/TEXTURE_UPSCALE.md) · [English](../../en/guide/TEXTURE_UPSCALE.md) · **한국어** · [日本語](../../ja/guide/TEXTURE_UPSCALE.md)

# 텍스처 업스케일

[문서 목록](../README.md) · [사용 빠른 안내](USER_GUIDE.md) · [개발과 명령줄](DEVELOPMENT.md)

앱 내 입문자 코스 19강에 해당합니다. 업스케일은 텍스처 패킹 전에 레이어별로 텍스처를 확대하며 기본값은 꺼짐입니다. 원본 PSD, 캔버스 크기 또는 바인딩은 변경하지 않으며, 미리보기와 내보내기에서 처리된 텍스처를 사용합니다.

## 설정 및 사용

**모델 → 텍스처 업스케일…**(기본 `Ctrl+U`)을 열어 다음 항목을 설정합니다.

| 필드 | 입력 내용 |
| --- | --- |
| Python | nunif 의존성이 설치된 Python 실행 파일 경로(인자가 포함된 명령 문자열 아님) |
| nunif 디렉터리 | `nunif`와 `waifu2x` 하위 디렉터리가 포함된 로컬 소스 디렉터리 |
| 모델 디렉터리 | Art `.pth` 가중치가 실제로 저장된 디렉터리. 앱은 `swin_unet_v3/art`와 `swin_unet/art` 경로를 감지할 수 있음 |
| 배율 | 1 끄기, 2× 또는 4× 확대 |
| 노이즈 제거 | -1 확대만, 0–3은 사용 모델이 지원하는 노이즈 제거 단계(기본값 1) |
| 뉴럴 알파 | 기본 켜짐. 끄면 쌍선형 방식으로 알파 확대 |
| 입력 타일 | 64–512, 기본값 256. VRAM이 부족하면 줄임 |

로컬 Python, PyTorch, nunif 및 호환 가중치를 준비한 뒤 적용하세요. 기본 디렉터리 `~/.psd2live/runtime/`(`nunif`와 Art 가중치 포함)에 런타임 환경을 설치했다면 대화 상자에서 **로컬에 설치된 런타임 환경 채우기**를 눌러 경로를 자동으로 채울 수 있습니다. 배포 패키지에는 전체 추론 환경이 포함되지 않으며, 적용 시 미리보기를 다시 빌드하고 설정은 프로젝트와 함께 저장됩니다(다른 PC로 옮길 때는 로컬 경로를 다시 확인해야 합니다).

4×는 기본 4× 가중치를 우선 사용하며, 없을 경우 현재 worker가 지원하는 2× 모델을 두 번 실행할 수 있습니다. 호환 모델이 없으면 오류가 발생하며, 일반 보간으로 초해상도를 대체하지 않습니다.

## CLI 예시

```powershell
.\gradlew.bat run --args="--input examples/tml/psd-input/tml.psd --output build/upscaled-model --upscale 2 --upscale-python C:/venv/Scripts/python.exe --nunif-dir C:/nunif --upscale-model C:/nunif/waifu2x/pretrained_models/swin_unet_v3/art --upscale-tile 256"
```

뉴럴 알파를 끄려면 `--no-upscale-neural-alpha`를 사용합니다. 나머지 파라미터는 [CLI 표](DEVELOPMENT.md)를 참고하세요. 예시 경로는 로컬 경로로 바꿔야 하며, 공백이 포함되면 실행기 규칙에 따라 따옴표로 감쌉니다.

## 결과 및 리소스

RGB와 알파는 분리 처리되며, 투명 영역의 색상 확장은 샘플링 가장자리 오염을 줄이는 데 쓰입니다. 다만 뉴럴 알파가 반투명 윤곽을 바꿀 수 있으므로 어두운 배경과 밝은 배경 모두에서 머리카락, 속눈썹, 입술 선 및 움직일 때의 마스크 가장자리를 확인하세요.

추론은 레이어별로 순차 실행되며 출력과 텍스처 패킹에도 시스템 메모리가 사용됩니다. 캐시는 사용자 디렉터리 `.psd2live/cache/upscale`에 저장되며 소재, 설정, 코드, 가중치 관련 식별자를 포함합니다(앱 종료 후 정리 가능). 모델 오류, 크기 초과 또는 시간 초과가 발생하면 텍스처 아틀라스 크기만 키워 재시도하지 말고 로그를 확인하세요.

구현 근거: [설정 및 프로세스 관리](../../../src/main/kotlin/io/github/psd2live/core/TextureUpscale.kt), [nunif worker](../../../src/main/resources/upscale/nunif_worker.py).
