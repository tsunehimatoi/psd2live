<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/SIM_TEXTURE_DIRECTIONS.md) · **English** · [한국어](../../ko/spec/SIM_TEXTURE_DIRECTIONS.md) · [日本語](../../ja/spec/SIM_TEXTURE_DIRECTIONS.md)

# Cloth Simulation Texture Directions

[Documentation](../README.md) · [Cloth & Hair Simulation](../guide/SIMULATION.md) · [Modifiers & Manual Edits](MODIFIER_AUTHORING_AND_APPLY.md)

Each simulation body can store a sparse per-triangle direction field in `texture_directions`. Legacy projects omit this field and continue deriving directions from pin-distance gradients. The field is shared by both the legacy rig edit overlay and the explicit modifier stack; baking still emits standard parameters, keyforms, and physics groups.

## Data Structure and Commands

```json
{
  "texture_directions": [
    {
      "mesh": "ArtMeshCloth",
      "topology": "v1:<64-char hex digest>",
      "triangles": [{ "triangle": 0, "u": 1, "v": 0 }]
    }
  ]
}
```

- **Local basis representation**: Triangles are 0-indexed by mesh index triplets. The canvas reads vertices `A`, `B`, `C` at the same pose and decomposes stroke displacement as `u × (B − A) + v × (C − A)` (canvas Y-up world coordinates recommended). Directions are undirected axes (scaling and negation are equivalent); at most one entry is stored per triangle, and unpainted triangles fall back to the pin-distance gradient.
- **Topology digest**: Computed by `SimTextureDirections.topology(mesh)` — `v1` hashes big-endian vertex count, index count, and all ordered indices with SHA-256. Geometry moves, poses, and atlas repacking do not change the digest; after a topology change, new commits must supply the current digest while old strokes are kept inactive with a diagnostic and automatically reactivate if the original topology is restored.
- **Command semantics (`simulation_put`)**:
  - Omit `texture_directions`: keep existing strokes.
  - Pass empty array `[]`: clear strokes for the entire simulation body.
  - Pass non-empty array: update only the listed meshes, where each mesh's `triangles` is its full sparse field (an empty list clears that mesh).
  - Writing non-empty strokes requires a cloth simulation target (direct hair baking uses independent strand centerlines). Querying a simulation returns saved strokes alongside each mesh's current topology digest.

## Evaluation and Compatibility

- The solver reconstructs directions from neutral-pose world-space vertices. Only edges adjacent to triangles with painted directions recompute their along-grain ratio (each side contributes squared projection); all other edges keep the original computation.
- Directions are governed by material anisotropy parameters and reuse both live XPBD edge constraints and default cloth-bake edge stiffness. Runtime live-simulation export carries the evaluated constraint coefficients, while Cubism and standard `.p2lrt` playback use baked keyforms.
- Stroke contents and current topology enter the directional bake fingerprint, reverting to the original non-directional fingerprint when cleared; older history preserves its original package identity and bake results.
