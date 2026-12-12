"""Alpha-safe image utilities for ComfyUI-PSD2Live-Bridge.

Implements Straight RGBA handling required by PSD2Live and Live2D textures:
- Alpha Bleeding into transparent pixels (eliminates black/white upscale halos)
- Clean Straight RGBA merge and zero-alpha RGB cleanup
- 16 MP hard pixel-budget clamping
- Lightweight alignment drift detection & optional pixel shift correction

Uses only numpy and Pillow (PIL), with optional torch tensor adapters when
running inside ComfyUI.
"""

from __future__ import annotations

import io
import math
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image

try:
    import torch
except ImportError:  # pragma: no cover - optional outside ComfyUI
    torch = None


MAX_PIXELS_16MP = 16 * 1024 * 1024  # 16,777,216 pixels (PSD2Live limit)
MAX_LAYOUT_SIDE = 8192


def _to_numpy(array_or_tensor: Any) -> np.ndarray:
    """Convert a torch.Tensor, mock tensor, or array-like object to a numpy ndarray."""
    if isinstance(array_or_tensor, np.ndarray):
        return array_or_tensor
    if hasattr(array_or_tensor, "detach"):
        array_or_tensor = array_or_tensor.detach()
    if hasattr(array_or_tensor, "cpu"):
        array_or_tensor = array_or_tensor.cpu()
    if hasattr(array_or_tensor, "numpy"):
        return np.asarray(array_or_tensor.numpy())
    return np.asarray(array_or_tensor)


def to_comfy_image(array: np.ndarray) -> Any:
    """Wrap a float32 [B, H, W, C] numpy array as a torch.Tensor when torch is available."""
    arr = np.ascontiguousarray(array, dtype=np.float32)
    if torch is not None:
        return torch.from_numpy(arr)
    return arr


def to_comfy_mask(array: np.ndarray) -> Any:
    """Wrap a float32 [B, H, W] numpy array as a torch.Tensor when torch is available."""
    arr = np.ascontiguousarray(array, dtype=np.float32)
    if torch is not None:
        return torch.from_numpy(arr)
    return arr


def from_comfy_image(image: Any) -> np.ndarray:
    """Convert a ComfyUI IMAGE tensor ([B, H, W, C] or [H, W, C], float 0..1) to float32 [B, H, W, C]."""
    arr = _to_numpy(image)
    if arr.ndim == 3:
        arr = arr[np.newaxis, ...]
    if arr.ndim != 4 or arr.shape[-1] not in (3, 4):
        raise ValueError(f"Expected IMAGE shape [B, H, W, 3|4], got {arr.shape}")
    if arr.dtype == np.uint8:
        return arr.astype(np.float32) / 255.0
    return np.clip(arr.astype(np.float32), 0.0, 1.0)


def from_comfy_mask(mask: Any) -> np.ndarray:
    """Convert a ComfyUI MASK tensor ([B, H, W] or [H, W], float 0..1) to float32 [B, H, W]."""
    arr = _to_numpy(mask)
    if arr.ndim == 2:
        arr = arr[np.newaxis, ...]
    elif arr.ndim == 4 and arr.shape[-1] == 1:
        arr = arr[..., 0]
    if arr.ndim != 3:
        raise ValueError(f"Expected MASK shape [B, H, W], got {arr.shape}")
    if arr.dtype == np.uint8:
        return arr.astype(np.float32) / 255.0
    return np.clip(arr.astype(np.float32), 0.0, 1.0)


def load_rgba_png(path: str | Path) -> np.ndarray:
    """Load a PNG file as Straight RGBA uint8 [H, W, 4]."""
    with Image.open(path) as img:
        return np.asarray(img.convert("RGBA"), dtype=np.uint8)


def png_bytes_to_rgba(data: bytes) -> np.ndarray:
    """Decode PNG bytes into Straight RGBA uint8 [H, W, 4]."""
    with Image.open(io.BytesIO(data)) as img:
        return np.asarray(img.convert("RGBA"), dtype=np.uint8)


def rgba_to_png_bytes(rgba: np.ndarray) -> bytes:
    """Encode Straight RGBA uint8 [H, W, 4] into PNG bytes."""
    arr = np.ascontiguousarray(rgba, dtype=np.uint8)
    if arr.ndim != 3 or arr.shape[2] != 4:
        raise ValueError(f"Expected RGBA uint8 [H, W, 4], got {arr.shape}")
    buf = io.BytesIO()
    Image.fromarray(arr, mode="RGBA").save(buf, format="PNG")
    return buf.getvalue()


def save_rgba_png(rgba: np.ndarray, path: str | Path) -> None:
    """Save Straight RGBA uint8 [H, W, 4] to a PNG file."""
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(rgba_to_png_bytes(rgba))


def bleed_alpha_rgba(rgba: np.ndarray, radius: int = 8) -> np.ndarray:
    """Extend opaque edge RGB colors outward into alpha==0 pixels by up to `radius` pixels.

    Leaves all pixels with alpha > 0 completely untouched, and preserves the
    original alpha channel identically. Prevents dark/light halo artifacts when
    feeding textures through RGB-only upscalers or convolutional models.
    """
    arr = np.asarray(rgba, dtype=np.uint8)
    if arr.ndim != 3 or arr.shape[2] != 4:
        raise ValueError(f"Expected RGBA [H, W, 4], got {arr.shape}")
    if radius <= 0 or arr.size == 0:
        return arr.copy()

    out = arr.copy()
    rgb = out[:, :, :3].astype(np.float32)
    valid = out[:, :, 3] > 0

    if not np.any(valid) or np.all(valid):
        return out

    h, w = valid.shape
    offsets = (
        (-1, -1), (-1, 0), (-1, 1),
        (0, -1),           (0, 1),
        (1, -1),  (1, 0),  (1, 1),
    )

    for _ in range(int(radius)):
        invalid = ~valid
        if not np.any(invalid):
            break

        rgb_pad = np.pad(rgb, ((1, 1), (1, 1), (0, 0)), mode="constant", constant_values=0.0)
        valid_pad = np.pad(valid, ((1, 1), (1, 1)), mode="constant", constant_values=False)

        accum = np.zeros((h, w, 3), dtype=np.float32)
        count = np.zeros((h, w), dtype=np.float32)

        for dy, dx in offsets:
            y0, y1 = 1 + dy, 1 + dy + h
            x0, x1 = 1 + dx, 1 + dx + w
            mask_n = valid_pad[y0:y1, x0:x1]
            if np.any(mask_n):
                accum += rgb_pad[y0:y1, x0:x1] * mask_n[:, :, np.newaxis]
                count += mask_n.astype(np.float32)

        frontier = invalid & (count > 0)
        if not np.any(frontier):
            break

        rgb[frontier] = accum[frontier] / count[frontier, np.newaxis]
        valid = valid | frontier

    out[:, :, :3] = np.clip(np.rint(rgb), 0, 255).astype(np.uint8)
    return out


def split_rgb_alpha(
    rgba: np.ndarray,
    *,
    bleed_radius: int = 8,
) -> tuple[np.ndarray, np.ndarray]:
    """Split Straight RGBA uint8 [H, W, 4] into float32 RGB [H, W, 3] and Alpha [H, W]."""
    bled = bleed_alpha_rgba(rgba, radius=bleed_radius) if bleed_radius > 0 else np.asarray(rgba, dtype=np.uint8)
    rgb_f = bled[:, :, :3].astype(np.float32) / 255.0
    alpha_f = np.asarray(rgba, dtype=np.uint8)[:, :, 3].astype(np.float32) / 255.0
    return rgb_f, alpha_f


def resize_alpha(alpha: np.ndarray, target_width: int, target_height: int) -> np.ndarray:
    """Resize a 2D alpha channel cleanly using Bicubic (upscale) or Lanczos (downscale)."""
    arr = np.asarray(alpha)
    if arr.ndim != 2:
        raise ValueError(f"Expected 2D alpha array, got {arr.shape}")
    if arr.dtype != np.uint8:
        arr_u8 = np.clip(np.rint(arr.astype(np.float32) * 255.0), 0, 255).astype(np.uint8)
    else:
        arr_u8 = arr

    src_h, src_w = arr_u8.shape
    if src_w == target_width and src_h == target_height:
        return arr_u8.copy()

    resampling = (
        Image.Resampling.LANCZOS
        if (target_width < src_w or target_height < src_h)
        else Image.Resampling.BICUBIC
    )
    resized = Image.fromarray(arr_u8, mode="L").resize(
        (int(target_width), int(target_height)),
        resample=resampling,
    )
    return np.asarray(resized, dtype=np.uint8)


def merge_straight_rgba(
    rgb_or_rgba: np.ndarray,
    alpha: np.ndarray | None = None,
    *,
    zero_transparent_rgb: bool = True,
    alpha_threshold: int = 0,
) -> np.ndarray:
    """Merge RGB/RGBA image and optional alpha mask into PSD2Live Straight RGBA uint8 [H, W, 4].

    Resizes `alpha` if its spatial dimensions differ from `rgb_or_rgba`. When
    `zero_transparent_rgb` is True, forces R=G=B=0 wherever alpha <= alpha_threshold.
    """
    img = np.asarray(rgb_or_rgba)
    if img.ndim != 3 or img.shape[2] not in (3, 4):
        raise ValueError(f"Expected [H, W, 3|4], got {img.shape}")

    if img.dtype == np.uint8:
        img_u8 = img.copy()
    else:
        img_u8 = np.clip(np.rint(img.astype(np.float32) * 255.0), 0, 255).astype(np.uint8)

    h, w = img_u8.shape[:2]
    rgb_u8 = img_u8[:, :, :3]

    if alpha is not None:
        alpha_u8 = resize_alpha(alpha, target_width=w, target_height=h)
    elif img_u8.shape[2] == 4:
        alpha_u8 = img_u8[:, :, 3].copy()
    else:
        alpha_u8 = np.full((h, w), 255, dtype=np.uint8)

    out = np.empty((h, w, 4), dtype=np.uint8)
    out[:, :, :3] = rgb_u8
    out[:, :, 3] = alpha_u8

    if zero_transparent_rgb:
        transparent = out[:, :, 3] <= int(alpha_threshold)
        out[transparent, :3] = 0

    return out


def clamp_to_16mp(
    rgba: np.ndarray,
    *,
    max_pixels: int = MAX_PIXELS_16MP,
    max_side: int | None = None,
    zero_transparent_rgb: bool = True,
) -> tuple[np.ndarray, bool]:
    """Clamp an RGBA uint8 image to PSD2Live's 16 MP (and optional max-side) ceiling.

    Performs Alpha Bleeding before Lanczos downscaling and zeroes fully
    transparent RGB afterward so edges stay free of dark halos.
    """
    arr = np.asarray(rgba, dtype=np.uint8)
    if arr.ndim != 3 or arr.shape[2] != 4:
        raise ValueError(f"Expected RGBA [H, W, 4], got {arr.shape}")

    h, w = arr.shape[:2]
    pixels = h * w
    scale = 1.0
    if pixels > max_pixels:
        scale = min(scale, math.sqrt(max_pixels / float(pixels)))
    if max_side is not None and max(w, h) > max_side:
        scale = min(scale, max_side / float(max(w, h)))

    if scale >= 1.0:
        return arr, False

    new_w = max(1, int(math.floor(w * scale)))
    new_h = max(1, int(math.floor(h * scale)))
    while new_w * new_h > max_pixels and (new_w > 1 or new_h > 1):
        if new_w >= new_h and new_w > 1:
            new_w -= 1
        elif new_h > 1:
            new_h -= 1

    bled = bleed_alpha_rgba(arr, radius=4)
    rgb_resized = Image.fromarray(bled[:, :, :3], mode="RGB").resize(
        (new_w, new_h), resample=Image.Resampling.LANCZOS
    )
    alpha_resized = Image.fromarray(arr[:, :, 3], mode="L").resize(
        (new_w, new_h), resample=Image.Resampling.LANCZOS
    )
    out = merge_straight_rgba(
        np.asarray(rgb_resized, dtype=np.uint8),
        np.asarray(alpha_resized, dtype=np.uint8),
        zero_transparent_rgb=zero_transparent_rgb,
    )
    return out, True


def _edge_signature(rgba: np.ndarray, width: int, height: int) -> tuple[np.ndarray, np.ndarray]:
    """Build a downsampled luminance + silhouette map for lightweight alignment check."""
    pil_rgba = Image.fromarray(np.asarray(rgba, dtype=np.uint8), mode="RGBA").resize(
        (width, height), resample=Image.Resampling.BILINEAR
    )
    arr = np.asarray(pil_rgba, dtype=np.float32) / 255.0
    alpha = arr[:, :, 3]
    luma = (0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]) * alpha
    # Combine alpha silhouette with luminance gradients so both opaque and masked layers align.
    gx = np.abs(np.diff(luma, axis=1, prepend=luma[:, :1]))
    gy = np.abs(np.diff(luma, axis=0, prepend=luma[:1, :]))
    signal = alpha + 0.5 * (gx + gy)
    return signal, alpha > 0.1


def check_alignment(
    reference_rgba: np.ndarray,
    candidate_rgba: np.ndarray,
    *,
    max_drift_px: float = 6.0,
    thumb_size: int = 128,
) -> dict[str, Any]:
    """Estimate translation drift (dx, dy) in candidate pixels and silhouette IoU.

    Positive `dx` / `dy` means `candidate_rgba` is shifted right / down relative
    to `reference_rgba`.
    """
    ref = np.asarray(reference_rgba, dtype=np.uint8)
    cand = np.asarray(candidate_rgba, dtype=np.uint8)
    if ref.ndim != 3 or ref.shape[2] != 4 or cand.ndim != 3 or cand.shape[2] != 4:
        raise ValueError("Both reference and candidate must be RGBA [H, W, 4]")

    cand_h, cand_w = cand.shape[:2]
    long_edge = max(cand_w, cand_h, 1)
    scale = min(1.0, float(thumb_size) / float(long_edge))
    tw = max(8, int(round(cand_w * scale)))
    th = max(8, int(round(cand_h * scale)))

    ref_sig, ref_mask = _edge_signature(ref, tw, th)
    cand_sig, cand_mask = _edge_signature(cand, tw, th)

    union = np.logical_or(ref_mask, cand_mask).sum()
    inter = np.logical_and(ref_mask, cand_mask).sum()
    iou = float(inter) / float(union) if union > 0 else 1.0

    # Zero-mean normalized cross-correlation via FFT.
    ref_zm = ref_sig - float(ref_sig.mean())
    cand_zm = cand_sig - float(cand_sig.mean())
    if float(np.linalg.norm(ref_zm)) < 1e-6 or float(np.linalg.norm(cand_zm)) < 1e-6:
        return {
            "dx": 0.0,
            "dy": 0.0,
            "drift_px": 0.0,
            "iou": iou,
            "drifted": False,
            "warning": None,
        }

    corr = np.fft.ifft2(np.fft.fft2(cand_zm) * np.conj(np.fft.fft2(ref_zm))).real
    peak_y, peak_x = np.unravel_index(int(np.argmax(corr)), corr.shape)

    shift_y = int(peak_y) if peak_y <= th // 2 else int(peak_y - th)
    shift_x = int(peak_x) if peak_x <= tw // 2 else int(peak_x - tw)

    dx = float(shift_x) * (cand_w / float(tw))
    dy = float(shift_y) * (cand_h / float(th))
    drift_px = float(max(abs(dx), abs(dy)))
    drifted = drift_px > float(max_drift_px) or iou < 0.75

    warning = None
    if drifted:
        warning = (
            f"ALIGNMENT_DRIFT: estimated shift=({dx:+.1f}px, {dy:+.1f}px), "
            f"silhouette IoU={iou:.3f}; inspect edges or enable rebuild_mesh"
        )

    return {
        "dx": dx,
        "dy": dy,
        "drift_px": drift_px,
        "iou": iou,
        "drifted": drifted,
        "warning": warning,
    }


def shift_rgba(rgba: np.ndarray, dx: int, dy: int) -> np.ndarray:
    """Translate an RGBA uint8 image by integer pixels (dx right, dy down) with transparent padding."""
    arr = np.asarray(rgba, dtype=np.uint8)
    if dx == 0 and dy == 0:
        return arr.copy()
    h, w = arr.shape[:2]
    out = np.zeros_like(arr)

    src_x0 = max(0, -dx)
    src_x1 = min(w, w - dx)
    dst_x0 = max(0, dx)
    dst_x1 = min(w, w + dx)

    src_y0 = max(0, -dy)
    src_y1 = min(h, h - dy)
    dst_y0 = max(0, dy)
    dst_y1 = min(h, h + dy)

    if src_x1 > src_x0 and src_y1 > src_y0:
        out[dst_y0:dst_y1, dst_x0:dst_x1] = arr[src_y0:src_y1, src_x0:src_x1]
    return out
