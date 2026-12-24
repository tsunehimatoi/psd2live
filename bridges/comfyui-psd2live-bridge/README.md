# ComfyUI-PSD2Live-Bridge

Official ComfyUI custom nodes for exchanging Live2D layers, Straight RGBA textures, and decomposed layouts directly with a running PSD2Live instance over its local Streamable HTTP MCP endpoint.

## Features

- **Zero extra Python dependencies**: MCP communication uses only the Python standard library (`urllib`), and image/tensor helpers use only ComfyUI's built-in `numpy`, `Pillow`, and `torch`.
- **Loopback-only security**: Endpoint validation strictly restricts requests to `http://127.0.0.1`, `http://localhost`, or `http://[::1]` so bearer tokens are never sent off-machine.
- **Live2D Straight RGBA safety**: Includes Alpha Bleeding before RGB-only upscalers, clean Straight RGBA recombination with zeroed transparent RGB, automatic 16 MP clamping, and lightweight alignment drift detection.
- **Cross-platform discovery**: Auto-discovers the active PSD2Live endpoint and token from environment variables, `~/.psd2live/preferences.json` (with legacy Windows Registry fallback), or `~/.psd2live/mcp-runtime.json` (with PID liveness verification).

## Installation

1. Copy or symlink this folder into your ComfyUI `custom_nodes` directory:

   ```bash
   # Example from ComfyUI/custom_nodes/
   cp -r <psd2live>/bridges/comfyui-psd2live-bridge ./comfyui-psd2live-bridge
   ```

2. Restart ComfyUI. The nodes appear under the **PSD2Live** category.

## Connecting to PSD2Live

Start PSD2Live with its local Agent MCP server enabled (default `http://127.0.0.1:23871/mcp`).

In **PSD2Live Connect**, leave `endpoint` and `token` empty for automatic discovery:

1. `PSD2LIVE_MCP_ENDPOINT` / `PSD2LIVE_MCP_TOKEN` environment variables (if set)
2. `~/.psd2live/preferences.json` (or `PSD2LIVE_PREFS_DIR` / `PSD2LIVE_PREFS_FILE`, with fallback to legacy Windows Registry `HKCU\Software\JavaSoft\Prefs\io\github\psd2live\agent`)
3. `~/.psd2live/mcp-runtime.json` (verified against the running process PID)

## Nodes

| Node | Inputs | Outputs | Purpose |
| --- | --- | --- | --- |
| `PSD2Live Connect` | `endpoint`, `token`, `project_hint` | `client` | Handshake with local PSD2Live MCP and capture project state |
| `PSD2Live Load Layer` | `client`, `layer_id`, `layer_name`, `bleed_alpha`, `bleed_radius` | `image`, `mask`, `meta` | Export one layer as RGB `IMAGE`, Alpha `MASK`, and placement metadata |
| `PSD2Live Load Batch` | `client`, `scope`, `max_long_edge`, `skip_vector`, `tag_filter`, `bleed_alpha` | `IMAGE_LIST`, `MASK_LIST`, `META_LIST` | Filter project layers and emit ComfyUI lists for per-layer batch pipelines |
| `PSD2Live Alpha Bleed & Split` | `image`, `bleed_radius`, `mask` | `image`, `mask` | Local preprocessing node for RGB-only upscalers and diffusion models |
| `PSD2Live Merge Straight RGBA` | `rgb_image`, `mask`, `zero_transparent_rgb` | `image` | Resize alpha cleanly if needed and recombine into Straight RGBA (`[B,H,W,4]`) |
| `PSD2Live Replace Layer` | `client`, `meta`, `image`, `fit`, `rebuild_mesh`, `auto_pack_atlas`, `mask`, `replace_shared_material`, `check_alignment`, `auto_fix_drift` | `status_text`, `new_state` | Clamp to 16 MP, check alignment drift, and atomically update the layer or shared material |
| `PSD2Live Push Layout` | `client`, `images`, `layer_names`, `target_mode`, `masks`, `project_name`, `discard_unsaved`, `output_dir` | `project_id`, `status_text` | Import a multi-layer RGBA batch as a new Layout project (`psd2live-layout`) or place layers into the current project |

## Starter Workflows

Drag any JSON file from `workflows/` onto the ComfyUI canvas:

- `workflows/01_seedvr2_alpha_safe_upscale.json`: Single-layer Alpha Bleed + SeedVR2 RGB upscale + Bicubic Alpha upscale + Straight RGBA merge + atomic replace.
- `workflows/02_spandrel_anime_upscale_batch.json`: Filtered batch loading (`max_long_edge <= 1024`, skipping vector materials) through Spandrel (`4x-AnimeSharp.pth` / SPAN / Real-ESRGAN) with automatic atlas repacking.
- `workflows/03_inpaint_reveal_and_peel.json`: Occlusion inpainting template for revealing hidden base regions before replacing or running PSD2Live's `material_peel`.
- `workflows/04_qwen_layered_to_layout.json`: Flat illustration decomposition (`Qwen-Image-Layered`) pushed directly into a PSD2Live Layout project via `PSD2Live Push Layout`.

## Running Tests

Unit tests run with standard Python `unittest` (no ComfyUI or `torch` installation required):

```bash
python -m unittest discover -s bridges/comfyui-psd2live-bridge/tests -v
```
