<!-- lang: zh en ko ja -->
> [中文](../../zh/guide/DEFORM_PATHS.md) · **English** · [한국어](../../ko/guide/DEFORM_PATHS.md) · [日本語](../../ja/guide/DEFORM_PATHS.md)

# Deform Paths (Experimental)

[Documentation](../README.md) · [Canvas Editor](CANVAS_EDITOR.md) · [MCP Authoring](../agent/MCP_AUTHORING.md)

A Deform Path is a curve-editing helper attached to an ArtMesh—not a third deformer type alongside Warp and Rotation. A single ArtMesh can hold multiple deform paths; controlling multiple ArtMeshes with one path is not yet supported.

---

## 1. Basic Workflow

1. Select the target ArtMesh and right-click it in the hierarchy tree to choose **Add Deform Path** (or press the default shortcut `P` / `D`).
2. Click on the canvas to place at least two control points, then press `Enter` to confirm or `Esc` to cancel.
3. In **Edit mode**, adjust binding placement, width, hardness, closed state, and corners (this does not deform the artwork).
4. Set a target pose in the Parameters panel, switch to **Deform mode**, and drag control points to write the deformation into the ArtMesh's keyforms.

### Edit Levels & Visibility

- **Object mode**: Selection only.
- **L2 / L3 Groups**: Paths are stored in two separate groups, L2 and L3 (independent of Warp deformers' Vertex/Bezier levels). Choose the group in the placement panel or in **Tool Details → Path Edit Level** when creating, or change it in the Inspector for existing paths. The canvas displays and edits only the active group.
- Guide curves follow selection state and edit-view display settings, and are hidden in Preview mode. Standard path edits participate in the main canvas undo history.

---

## 2. Saving & Exporting

| Format | Stored Data |
| --- | --- |
| `.psd2live` | Path settings, bindings, and replayable shape edits |
| `.cmo3` | Native path controller structures and mesh keyforms |
| `.moc3` | Baked mesh keyforms (path algorithms do not run at runtime) |

### Caveats

- Main-canvas topology edits (such as rebuilding or subdividing a mesh) automatically rebind paths. If a mesh is too sparse or constraints conflict, a deformation may be rejected.
- This feature is experimental. After exporting `.cmo3`, review width, hardness, large-angle bends, and non-uniform parent scaling in Cubism Editor.

---

## 3. MCP Quick Reference

- **Query & Manage**: `path_list`, `path_get`, `path_put`, `path_delete`; `workspace_inspect` with `scope=paths` lists all paths.
- **Preview & Commit**: `path_preview` (test-drag control points) and `path_deform` (commit drag results as keyforms). See [MCP Authoring](../agent/MCP_AUTHORING.md) for full schemas.
