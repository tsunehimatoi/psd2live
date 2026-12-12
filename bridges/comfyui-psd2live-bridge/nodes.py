"""ComfyUI custom nodes for PSD2Live Asset Bridge.

Node matrix:
- PSD2LiveConnect
- PSD2LiveLoadLayer
- PSD2LiveLoadBatch
- PSD2LiveAlphaBleedSplit
- PSD2LiveMergeStraightRGBA
- PSD2LiveReplaceLayer
- PSD2LivePushLayout
"""

from __future__ import annotations

import json
import re
import tempfile
from pathlib import Path
from typing import Any

import numpy as np

if __package__:
    from . import alpha_utils
    from .mcp_client import Client, McpError
else:  # pragma: no cover - direct import fallback
    import alpha_utils
    from mcp_client import Client, McpError


CATEGORY = "PSD2Live"


def _unwrap_client(handle: Any) -> Client:
    if isinstance(handle, Client):
        return handle
    if isinstance(handle, dict) and isinstance(handle.get("client"), Client):
        return handle["client"]
    raise TypeError("Expected PSD2LIVE_CLIENT handle from PSD2LiveConnect")


def _sanitize_filename(name: str, fallback: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9_.-]+", "_", (name or "").strip()).strip("._")
    return cleaned[:64] if cleaned else fallback


def _parse_layer_names(raw: str, count: int) -> list[str]:
    parts = [
        item.strip()
        for line in (raw or "").replace(",", "\n").splitlines()
        for item in [line.strip()]
        if item.strip()
    ]
    names: list[str] = []
    for idx in range(count):
        if idx < len(parts):
            names.append(parts[idx])
        else:
            names.append(f"layer_{idx + 1:02d}")
    return names


def _resolve_layer(
    layers: list[dict[str, Any]],
    layer_id: str,
    layer_name: str,
) -> dict[str, Any]:
    target_id = (layer_id or "").strip()
    target_name = (layer_name or "").strip()

    if target_id:
        for layer in layers:
            if layer.get("id") == target_id:
                return layer
        raise ValueError(f"Layer ID not found in PSD2Live project: {target_id}")

    if target_name:
        lowered = target_name.lower()
        exact = [layer for layer in layers if str(layer.get("name", "")).lower() == lowered]
        if exact:
            return exact[0]
        partial = [layer for layer in layers if lowered in str(layer.get("name", "")).lower()]
        if partial:
            return partial[0]
        raise ValueError(f"No layer matching name '{target_name}' found in PSD2Live project")

    if layers:
        return layers[0]
    raise ValueError("PSD2Live project has no layers")


def _export_layer_rgba(
    client: Client,
    layer_id: str,
    material_id: str | None = None,
    state: str | None = None,
) -> np.ndarray:
    with tempfile.TemporaryDirectory(prefix="psd2live-comfy-export-") as tmp_dir:
        out_path = Path(tmp_dir) / f"{_sanitize_filename(layer_id, 'layer')}.png"
        client.export_layer_png(layer_id, out_path, material_id=material_id, state=state)
        return alpha_utils.load_rgba_png(out_path)


class PSD2LiveConnect:
    """Handshake with a local PSD2Live MCP instance and capture project state."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {},
            "optional": {
                "endpoint": ("STRING", {"default": "", "multiline": False}),
                "token": ("STRING", {"default": "", "multiline": False}),
                "project_hint": ("STRING", {"default": "", "multiline": False}),
            },
        }

    RETURN_TYPES = ("PSD2LIVE_CLIENT",)
    RETURN_NAMES = ("client",)
    FUNCTION = "connect"
    CATEGORY = CATEGORY

    def connect(
        self,
        endpoint: str = "",
        token: str = "",
        project_hint: str = "",
    ) -> tuple[dict[str, Any]]:
        client = Client(
            endpoint=endpoint.strip() or None,
            token=token.strip() or None,
        )
        project = client.project()
        if not project.get("loaded", True):
            raise McpError("PSD2Live has no loaded project")

        project_id = str(project.get("project_id") or "")
        hint = (project_hint or "").strip()
        if hint and hint not in project_id:
            raise McpError(
                f"Connected project '{project_id}' does not match project_hint '{hint}'"
            )

        handle = {
            "client": client,
            "endpoint": client.endpoint,
            "project_id": project_id,
            "state": str(project.get("state") or ""),
            "canvas": project.get("canvas", []),
            "project": project,
        }
        return (handle,)


class PSD2LiveLoadLayer:
    """Export one source layer from PSD2Live as RGB IMAGE, Alpha MASK, and metadata."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {
                "client": ("PSD2LIVE_CLIENT",),
                "bleed_alpha": ("BOOLEAN", {"default": True}),
            },
            "optional": {
                "layer_id": ("STRING", {"default": "", "multiline": False}),
                "layer_name": ("STRING", {"default": "", "multiline": False}),
                "bleed_radius": ("INT", {"default": 8, "min": 0, "max": 64}),
            },
        }

    RETURN_TYPES = ("IMAGE", "MASK", "PSD2LIVE_META")
    RETURN_NAMES = ("image", "mask", "meta")
    FUNCTION = "load_layer"
    CATEGORY = CATEGORY

    def load_layer(
        self,
        client: Any,
        bleed_alpha: bool = True,
        layer_id: str = "",
        layer_name: str = "",
        bleed_radius: int = 8,
    ) -> tuple[Any, Any, dict[str, Any]]:
        mcp = _unwrap_client(client)
        layers = mcp.list_layers()
        chosen = _resolve_layer(layers, layer_id, layer_name)
        resolved_id = str(chosen["id"])
        material_id = chosen.get("material_id")

        texture = mcp.get_layer_texture(resolved_id)
        current_state = str(texture.get("state") or mcp.state())
        rgba = _export_layer_rgba(mcp, resolved_id, material_id=material_id, state=current_state)

        radius = int(bleed_radius) if bleed_alpha else 0
        rgb_f, alpha_f = alpha_utils.split_rgb_alpha(rgba, bleed_radius=radius)

        meta: dict[str, Any] = {
            "layer_id": resolved_id,
            "layer_name": str(texture.get("name") or chosen.get("name") or resolved_id),
            "material_id": material_id,
            "canvas_rect": texture.get("canvas_rect"),
            "bounds": texture.get("bounds"),
            "raster_width": int(rgba.shape[1]),
            "raster_height": int(rgba.shape[0]),
            "native_density": texture.get("native_density"),
            "project_id": texture.get("project_id") or (client.get("project_id") if isinstance(client, dict) else None),
            "state": current_state,
            "source_rgba": rgba,
        }
        return (
            alpha_utils.to_comfy_image(rgb_f[np.newaxis, ...]),
            alpha_utils.to_comfy_mask(alpha_f[np.newaxis, ...]),
            meta,
        )


class PSD2LiveLoadBatch:
    """Load a filtered list of PSD2Live layers for batch/ForEach processing."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {
                "client": ("PSD2LIVE_CLIENT",),
                "scope": (["all", "selected", "tag"],),
                "max_long_edge": ("INT", {"default": 1024, "min": 0, "max": 16384}),
                "skip_vector": ("BOOLEAN", {"default": True}),
            },
            "optional": {
                "tag_filter": ("STRING", {"default": "", "multiline": False}),
                "bleed_alpha": ("BOOLEAN", {"default": True}),
                "bleed_radius": ("INT", {"default": 8, "min": 0, "max": 64}),
            },
        }

    RETURN_TYPES = ("IMAGE", "MASK", "PSD2LIVE_META")
    RETURN_NAMES = ("IMAGE_LIST", "MASK_LIST", "META_LIST")
    OUTPUT_IS_LIST = (True, True, True)
    FUNCTION = "load_batch"
    CATEGORY = CATEGORY

    def load_batch(
        self,
        client: Any,
        scope: str = "all",
        max_long_edge: int = 1024,
        skip_vector: bool = True,
        tag_filter: str = "",
        bleed_alpha: bool = True,
        bleed_radius: int = 8,
    ) -> tuple[list[Any], list[Any], list[dict[str, Any]]]:
        mcp = _unwrap_client(client)
        project = mcp.project()
        current_state = str(project.get("state") or "")
        layers = mcp.list_layers()

        vector_material_ids: set[str] = set()
        if skip_vector:
            try:
                for item in mcp.list_materials(recursive=True):
                    if item.get("kind") == "vector" and item.get("id"):
                        vector_material_ids.add(str(item["id"]))
            except McpError:
                pass

        selected_id = str(project.get("selection") or "")
        if ":" in selected_id:
            selected_id = selected_id.split(":", 1)[1]

        wanted_tags = {
            t.strip().lower()
            for t in (tag_filter or "").split(",")
            if t.strip()
        }

        images: list[Any] = []
        masks: list[Any] = []
        metas: list[dict[str, Any]] = []
        radius = int(bleed_radius) if bleed_alpha else 0

        for layer in layers:
            lid = str(layer.get("id") or "")
            if not lid:
                continue
            mat_id = layer.get("material_id")
            if skip_vector and mat_id and str(mat_id) in vector_material_ids:
                continue

            if scope == "selected":
                if not selected_id or lid != selected_id:
                    continue
            elif scope == "tag":
                layer_tags = {str(t).lower() for t in layer.get("tags", [])}
                role = str(layer.get("role") or "").lower()
                if role:
                    layer_tags.add(role)
                if wanted_tags and not (layer_tags & wanted_tags):
                    continue

            texture = mcp.get_layer_texture(lid)
            if texture.get("deleted"):
                continue

            raster_info = texture.get("raster") or {}
            rw = int(raster_info.get("width") or 0)
            rh = int(raster_info.get("height") or 0)
            if rw <= 0 or rh <= 0:
                continue
            if max_long_edge > 0 and max(rw, rh) > int(max_long_edge):
                continue

            rgba = _export_layer_rgba(mcp, lid, material_id=mat_id, state=current_state)
            rgb_f, alpha_f = alpha_utils.split_rgb_alpha(rgba, bleed_radius=radius)

            images.append(alpha_utils.to_comfy_image(rgb_f[np.newaxis, ...]))
            masks.append(alpha_utils.to_comfy_mask(alpha_f[np.newaxis, ...]))
            metas.append(
                {
                    "layer_id": lid,
                    "layer_name": str(texture.get("name") or layer.get("name") or lid),
                    "material_id": mat_id,
                    "canvas_rect": texture.get("canvas_rect"),
                    "bounds": texture.get("bounds"),
                    "raster_width": int(rgba.shape[1]),
                    "raster_height": int(rgba.shape[0]),
                    "native_density": texture.get("native_density"),
                    "project_id": texture.get("project_id") or project.get("project_id"),
                    "state": current_state,
                    "source_rgba": rgba,
                }
            )

        return (images, masks, metas)


class PSD2LiveAlphaBleedSplit:
    """Local preprocessing node: bleed RGB into transparent pixels and split RGB + Alpha."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {
                "image": ("IMAGE",),
                "bleed_radius": ("INT", {"default": 8, "min": 0, "max": 64}),
            },
            "optional": {
                "mask": ("MASK",),
            },
        }

    RETURN_TYPES = ("IMAGE", "MASK")
    RETURN_NAMES = ("image", "mask")
    FUNCTION = "bleed_and_split"
    CATEGORY = CATEGORY

    def bleed_and_split(
        self,
        image: Any,
        bleed_radius: int = 8,
        mask: Any = None,
    ) -> tuple[Any, Any]:
        img_batch = alpha_utils.from_comfy_image(image)
        mask_batch = alpha_utils.from_comfy_mask(mask) if mask is not None else None

        batch_size = img_batch.shape[0]
        rgb_list: list[np.ndarray] = []
        alpha_list: list[np.ndarray] = []

        for idx in range(batch_size):
            frame = img_batch[idx]
            frame_mask = (
                mask_batch[min(idx, mask_batch.shape[0] - 1)]
                if mask_batch is not None
                else None
            )
            rgba = alpha_utils.merge_straight_rgba(
                frame,
                frame_mask,
                zero_transparent_rgb=False,
            )
            rgb_f, alpha_f = alpha_utils.split_rgb_alpha(rgba, bleed_radius=int(bleed_radius))
            rgb_list.append(rgb_f)
            alpha_list.append(alpha_f)

        return (
            alpha_utils.to_comfy_image(np.stack(rgb_list, axis=0)),
            alpha_utils.to_comfy_mask(np.stack(alpha_list, axis=0)),
        )


class PSD2LiveMergeStraightRGBA:
    """Merge RGB IMAGE and Alpha MASK into PSD2Live Straight RGBA [B, H, W, 4]."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {
                "rgb_image": ("IMAGE",),
                "mask": ("MASK",),
                "zero_transparent_rgb": ("BOOLEAN", {"default": True}),
            },
        }

    RETURN_TYPES = ("IMAGE",)
    RETURN_NAMES = ("image",)
    FUNCTION = "merge"
    CATEGORY = CATEGORY

    def merge(
        self,
        rgb_image: Any,
        mask: Any,
        zero_transparent_rgb: bool = True,
    ) -> tuple[Any]:
        rgb_batch = alpha_utils.from_comfy_image(rgb_image)
        mask_batch = alpha_utils.from_comfy_mask(mask)

        rgba_list: list[np.ndarray] = []
        for idx in range(rgb_batch.shape[0]):
            frame = rgb_batch[idx]
            frame_mask = mask_batch[min(idx, mask_batch.shape[0] - 1)]
            rgba_u8 = alpha_utils.merge_straight_rgba(
                frame,
                frame_mask,
                zero_transparent_rgb=bool(zero_transparent_rgb),
            )
            rgba_list.append(rgba_u8.astype(np.float32) / 255.0)

        return (alpha_utils.to_comfy_image(np.stack(rgba_list, axis=0)),)


class PSD2LiveReplaceLayer:
    """Replace a PSD2Live layer (or shared material) atomically with 16 MP & alignment safety."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {
                "client": ("PSD2LIVE_CLIENT",),
                "meta": ("PSD2LIVE_META",),
                "image": ("IMAGE",),
                "fit": (["stretch", "contain"],),
                "rebuild_mesh": ("BOOLEAN", {"default": False}),
                "auto_pack_atlas": ("BOOLEAN", {"default": False}),
            },
            "optional": {
                "mask": ("MASK",),
                "replace_shared_material": ("BOOLEAN", {"default": False}),
                "check_alignment": ("BOOLEAN", {"default": True}),
                "auto_fix_drift": ("BOOLEAN", {"default": False}),
                "max_drift_px": ("FLOAT", {"default": 6.0, "min": 0.0, "max": 64.0, "step": 0.5}),
            },
        }

    RETURN_TYPES = ("STRING", "STRING")
    RETURN_NAMES = ("status_text", "new_state")
    FUNCTION = "replace_layer"
    OUTPUT_NODE = True
    CATEGORY = CATEGORY

    def replace_layer(
        self,
        client: Any,
        meta: dict[str, Any],
        image: Any,
        fit: str = "stretch",
        rebuild_mesh: bool = False,
        auto_pack_atlas: bool = False,
        mask: Any = None,
        replace_shared_material: bool = False,
        check_alignment: bool = True,
        auto_fix_drift: bool = False,
        max_drift_px: float = 6.0,
    ) -> tuple[str, str]:
        mcp = _unwrap_client(client)
        layer_id = str(meta.get("layer_id") or "")
        material_id = meta.get("material_id")
        if not layer_id and not material_id:
            raise ValueError("meta must include layer_id or material_id")

        img_batch = alpha_utils.from_comfy_image(image)
        mask_batch = alpha_utils.from_comfy_mask(mask) if mask is not None else None
        frame = img_batch[0]
        frame_mask = mask_batch[0] if mask_batch is not None else None

        rgba = alpha_utils.merge_straight_rgba(frame, frame_mask, zero_transparent_rgb=True)
        notices: list[str] = []

        rgba, clamped = alpha_utils.clamp_to_16mp(rgba, zero_transparent_rgb=True)
        if clamped:
            notices.append(f"CLAMPED_TO_16MP ({rgba.shape[1]}x{rgba.shape[0]})")

        source_rgba = meta.get("source_rgba")
        if check_alignment and isinstance(source_rgba, np.ndarray):
            report = alpha_utils.check_alignment(
                source_rgba,
                rgba,
                max_drift_px=float(max_drift_px),
            )
            if auto_fix_drift and 0.5 <= report["drift_px"] <= float(max_drift_px):
                corr_dx = -int(round(report["dx"]))
                corr_dy = -int(round(report["dy"]))
                rgba = alpha_utils.shift_rgba(rgba, corr_dx, corr_dy)
                notices.append(f"AUTO_ALIGNED ({corr_dx:+d}px, {corr_dy:+d}px)")
            elif report["warning"]:
                notices.append(str(report["warning"]))

        png_bytes = alpha_utils.rgba_to_png_bytes(rgba)
        current_state = mcp.state()

        if replace_shared_material and material_id:
            if auto_pack_atlas:
                result = mcp.replace_material_image(
                    str(material_id),
                    png_bytes=png_bytes,
                    fit=fit,
                    rebuild_mesh=rebuild_mesh,
                    auto_pack_atlas=True,
                    state=current_state,
                )
            else:
                with tempfile.TemporaryDirectory(prefix="psd2live-comfy-replace-") as tmp_dir:
                    out_path = Path(tmp_dir) / f"{_sanitize_filename(str(material_id), 'mat')}.png"
                    out_path.write_bytes(png_bytes)
                    result = mcp.replace_material_image(
                        str(material_id),
                        path=out_path,
                        fit=fit,
                        rebuild_mesh=rebuild_mesh,
                        auto_pack_atlas=False,
                        state=current_state,
                    )
            target_label = f"material:{material_id}"
        else:
            if auto_pack_atlas:
                result = mcp.replace_layer_image(
                    layer_id,
                    png_bytes=png_bytes,
                    fit=fit,
                    rebuild_mesh=rebuild_mesh,
                    auto_pack_atlas=True,
                    state=current_state,
                )
            else:
                with tempfile.TemporaryDirectory(prefix="psd2live-comfy-replace-") as tmp_dir:
                    out_path = Path(tmp_dir) / f"{_sanitize_filename(layer_id, 'layer')}.png"
                    out_path.write_bytes(png_bytes)
                    result = mcp.replace_layer_image(
                        layer_id,
                        path=out_path,
                        fit=fit,
                        rebuild_mesh=rebuild_mesh,
                        auto_pack_atlas=False,
                        state=current_state,
                    )
            target_label = f"layer:{layer_id}"

        new_state = str(result.get("state") or current_state)
        if isinstance(client, dict):
            client["state"] = new_state

        server_notices = result.get("notices")
        if isinstance(server_notices, list):
            notices.extend(str(item) for item in server_notices)

        summary = f"Replaced {target_label} ({rgba.shape[1]}x{rgba.shape[0]})"
        if notices:
            summary += " | " + "; ".join(notices)
        return (summary, new_state)


class PSD2LivePushLayout:
    """Push an RGBA batch of decomposed layers into a PSD2Live Layout or current project."""

    @classmethod
    def INPUT_TYPES(cls) -> dict[str, Any]:
        return {
            "required": {
                "client": ("PSD2LIVE_CLIENT",),
                "images": ("IMAGE",),
                "layer_names": ("STRING", {"default": "", "multiline": True}),
                "target_mode": (["new_layout", "add_to_current"],),
            },
            "optional": {
                "masks": ("MASK",),
                "project_name": ("STRING", {"default": "comfyui_layout", "multiline": False}),
                "discard_unsaved": ("BOOLEAN", {"default": False}),
                "output_dir": ("STRING", {"default": "", "multiline": False}),
            },
        }

    RETURN_TYPES = ("STRING", "STRING")
    RETURN_NAMES = ("project_id", "status_text")
    FUNCTION = "push_layout"
    OUTPUT_NODE = True
    CATEGORY = CATEGORY

    def push_layout(
        self,
        client: Any,
        images: Any,
        layer_names: str = "",
        target_mode: str = "new_layout",
        masks: Any = None,
        project_name: str = "comfyui_layout",
        discard_unsaved: bool = False,
        output_dir: str = "",
    ) -> tuple[str, str]:
        mcp = _unwrap_client(client)
        img_batch = alpha_utils.from_comfy_image(images)
        mask_batch = alpha_utils.from_comfy_mask(masks) if masks is not None else None
        count = int(img_batch.shape[0])
        if count <= 0:
            raise ValueError("images batch is empty")

        names = _parse_layer_names(layer_names, count)
        rgba_layers: list[np.ndarray] = []
        max_w = 1
        max_h = 1

        for idx in range(count):
            frame = img_batch[idx]
            frame_mask = (
                mask_batch[min(idx, mask_batch.shape[0] - 1)]
                if mask_batch is not None
                else None
            )
            rgba = alpha_utils.merge_straight_rgba(frame, frame_mask, zero_transparent_rgb=True)
            rgba, _ = alpha_utils.clamp_to_16mp(
                rgba,
                max_side=alpha_utils.MAX_LAYOUT_SIDE,
                zero_transparent_rgb=True,
            )
            rgba_layers.append(rgba)
            max_h = max(max_h, int(rgba.shape[0]))
            max_w = max(max_w, int(rgba.shape[1]))

        if target_mode == "new_layout":
            return self._push_new_layout(
                mcp=mcp,
                client_handle=client,
                rgba_layers=rgba_layers,
                names=names,
                canvas_w=max_w,
                canvas_h=max_h,
                project_name=project_name.strip() or "comfyui_layout",
                discard_unsaved=bool(discard_unsaved),
                output_dir=output_dir.strip(),
            )

        if target_mode == "add_to_current":
            return self._add_to_current(
                mcp=mcp,
                client_handle=client,
                rgba_layers=rgba_layers,
                names=names,
            )

        raise ValueError(f"Unsupported target_mode: {target_mode}")

    def _push_new_layout(
        self,
        *,
        mcp: Client,
        client_handle: Any,
        rgba_layers: list[np.ndarray],
        names: list[str],
        canvas_w: int,
        canvas_h: int,
        project_name: str,
        discard_unsaved: bool,
        output_dir: str,
    ) -> tuple[str, str]:
        def _write_and_import(work_dir: Path) -> tuple[str, str]:
            work_dir.mkdir(parents=True, exist_ok=True)
            manifest_layers: list[dict[str, Any]] = []
            for idx, (rgba, name) in enumerate(zip(rgba_layers, names)):
                filename = f"{idx:03d}_{_sanitize_filename(name, f'layer_{idx}')}.png"
                alpha_utils.save_rgba_png(rgba, work_dir / filename)
                h, w = int(rgba.shape[0]), int(rgba.shape[1])
                manifest_layers.append(
                    {
                        "name": name,
                        "rect": {"left": 0, "top": 0, "width": w, "height": h},
                        "image": {"path": filename, "width": w, "height": h},
                    }
                )

            manifest = {
                "format": "psd2live-layout",
                "version": 1,
                "name": project_name,
                "canvas": {"width": int(canvas_w), "height": int(canvas_h)},
                "layers": manifest_layers,
            }
            manifest_path = work_dir / "layout.json"
            manifest_path.write_text(
                json.dumps(manifest, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
            result = mcp.import_layout(manifest_path, discard_unsaved=discard_unsaved)
            project_id = str(result.get("project_id") or "")
            if isinstance(client_handle, dict):
                if project_id:
                    client_handle["project_id"] = project_id
                if result.get("state"):
                    client_handle["state"] = str(result["state"])
            status = (
                f"Imported layout '{project_name}' with {len(manifest_layers)} layer(s) "
                f"({canvas_w}x{canvas_h})"
            )
            return (project_id, status)

        if output_dir:
            return _write_and_import(Path(output_dir))
        with tempfile.TemporaryDirectory(prefix="psd2live-comfy-layout-") as tmp_dir:
            return _write_and_import(Path(tmp_dir))

    def _add_to_current(
        self,
        *,
        mcp: Client,
        client_handle: Any,
        rgba_layers: list[np.ndarray],
        names: list[str],
    ) -> tuple[str, str]:
        with tempfile.TemporaryDirectory(prefix="psd2live-comfy-add-") as tmp_dir:
            tmp_path = Path(tmp_dir)
            paths: list[Path] = []
            for idx, (rgba, name) in enumerate(zip(rgba_layers, names)):
                file_path = tmp_path / f"{idx:03d}_{_sanitize_filename(name, f'layer_{idx}')}.png"
                alpha_utils.save_rgba_png(rgba, file_path)
                paths.append(file_path)

            imported = mcp.import_materials(paths)
            material_ids: list[str] = []
            if isinstance(imported.get("materials"), list):
                material_ids = [str(m) for m in imported["materials"]]
            elif isinstance(imported.get("changed"), list):
                material_ids = [
                    str(entry).split(":", 1)[1]
                    for entry in imported["changed"]
                    if isinstance(entry, str) and entry.startswith("material:")
                ]

            next_state = str(imported.get("state") or mcp.state())
            if material_ids:
                place_edits = [
                    {"operation": "layer_place", "request": {"material_id": mat_id}}
                    for mat_id in material_ids
                ]
                placed = mcp.apply_edits(
                    place_edits,
                    summary=f"Place {len(material_ids)} ComfyUI layer(s)",
                    state=next_state,
                )
                next_state = str(placed.get("state") or next_state)
                project_id = str(placed.get("project_id") or imported.get("project_id") or "")
            else:
                project_id = str(imported.get("project_id") or mcp.project().get("project_id") or "")

            if isinstance(client_handle, dict):
                client_handle["state"] = next_state
                if project_id:
                    client_handle["project_id"] = project_id

            status = f"Added {len(material_ids)} layer(s) to project {project_id}"
            return (project_id, status)


NODE_CLASS_MAPPINGS = {
    "PSD2LiveConnect": PSD2LiveConnect,
    "PSD2LiveLoadLayer": PSD2LiveLoadLayer,
    "PSD2LiveLoadBatch": PSD2LiveLoadBatch,
    "PSD2LiveAlphaBleedSplit": PSD2LiveAlphaBleedSplit,
    "PSD2LiveMergeStraightRGBA": PSD2LiveMergeStraightRGBA,
    "PSD2LiveReplaceLayer": PSD2LiveReplaceLayer,
    "PSD2LivePushLayout": PSD2LivePushLayout,
}

NODE_DISPLAY_NAME_MAPPINGS = {
    "PSD2LiveConnect": "PSD2Live Connect",
    "PSD2LiveLoadLayer": "PSD2Live Load Layer",
    "PSD2LiveLoadBatch": "PSD2Live Load Batch",
    "PSD2LiveAlphaBleedSplit": "PSD2Live Alpha Bleed & Split",
    "PSD2LiveMergeStraightRGBA": "PSD2Live Merge Straight RGBA",
    "PSD2LiveReplaceLayer": "PSD2Live Replace Layer",
    "PSD2LivePushLayout": "PSD2Live Push Layout",
}
