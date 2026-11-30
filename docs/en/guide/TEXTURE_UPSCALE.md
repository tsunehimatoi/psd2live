<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/TEXTURE_UPSCALE.md) · **English** · [한국어](../../ko/guide/TEXTURE_UPSCALE.md) · [日本語](../../ja/guide/TEXTURE_UPSCALE.md)

# Texture Upscaling

[Documentation](../README.md) · [Quick Reference](USER_GUIDE.md) · [Development and CLI](DEVELOPMENT.md)

Corresponds to Lesson 19 of the in-app beginner path. Upscaling enlarges textures layer by layer before atlas packing and is off by default; it does not alter the source PSD, canvas dimensions, or rig. Both preview and export use the upscaled textures.

## Configuration and Usage

Open **Model → Texture Upscaling…** (default `Ctrl+U`) and configure:

| Field | Value |
| --- | --- |
| Python | Python executable with nunif dependencies installed (not a command string with arguments) |
| nunif Directory | Local source directory containing the `nunif` and `waifu2x` subdirectories |
| Model Directory | Directory storing Art `.pth` weights; the app detects `swin_unet_v3/art` and `swin_unet/art` paths |
| Scale | `1` (off), `2×`, or `4×` |
| Denoise | `-1` (upscale only) or `0–3` as supported by the model; default `1` |
| Neural Alpha | Enabled by default; when off, alpha is upscaled bilinearly |
| Input Tile | `64–512`, default `256`; lower this if VRAM is limited |

Prepare local Python, PyTorch, nunif, and matching weights before applying. If the runtime is installed in the default directory `~/.psd2live/runtime/` (containing `nunif` and Art weights), click **Fill Installed Local Runtime** in the dialog to populate paths automatically. Release packages do not bundle a full inference runtime. Applying rebuilds the preview, and settings are saved with the project (re-check local paths when moving between machines).

4× prefers native 4× weights; when missing, the worker can run a supported 2× model twice. Missing matching weights report an error rather than silently falling back to ordinary interpolation.

## CLI Example

```powershell
.\gradlew.bat run --args="--input examples/tml/psd-input/tml.psd --output build/upscaled-model --upscale 2 --upscale-python C:/venv/Scripts/python.exe --nunif-dir C:/nunif --upscale-model C:/nunif/waifu2x/pretrained_models/swin_unet_v3/art --upscale-tile 256"
```

Disable Neural Alpha with `--no-upscale-neural-alpha`. See the [CLI table](DEVELOPMENT.md) for all flags. Replace example paths with your local paths and quote paths containing spaces according to your shell rules.

## Quality and Resources

RGB and Alpha are processed separately, with color bleeding into transparent regions to reduce edge fringing; Neural Alpha can still subtly shift semi-transparent edges. Inspect hair tips, eyelashes, lip lines, and mask edges in motion against both light and dark backgrounds.

Inference runs serially per layer, and outputs plus atlas packing consume system RAM. The cache lives under `~/.psd2live/cache/upscale`, keyed by assets, settings, code, and weights, and can be cleared after closing the app. On model errors, size overflows, or timeouts, check the logs instead of simply enlarging the atlas and retrying.

Implementation reference: [Config & Process Management](../../../src/main/kotlin/io/github/psd2live/core/TextureUpscale.kt), [nunif worker](../../../src/main/resources/upscale/nunif_worker.py).
