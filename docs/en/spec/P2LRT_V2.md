<!-- lang: zh en ko ja -->
> [中文](../../zh/spec/P2LRT_V2.md) · **English** · [한국어](../../ko/spec/P2LRT_V2.md) · [日本語](../../ja/spec/P2LRT_V2.md)

# `.p2lrt` 2.0 Format

[Documentation](../README.md) · [Runtime](RUNTIME.md)

Status: The container, core chunks (including native primitives `BONE` v2, `INFL` v1–2, `SLCE`, and `PHYS` v1–3), `PGUI`, `META`, extension chunks (`BONE` v1, `SKIN`, `COLL`, `SIMS`, `MCOL` / `MCSM`, `WALL`, `SURF`, `TOCH`, `GRPH`), and companion chunks (`EXPR`, `HITA`, `UDAT`, `POSE`, `CEXT`) are implemented; export writes version 2 by default. The reader supports all compression modes, array codecs, and texture page types; the writer supports deflate / zstd compression and optional compact float encoding (`compact_floats`: `f16` / `unorm16`), with embedded PNG texture pages.

## Goals

- **Fixed evolution rules**: After 2.0, new features only add chunks without changing existing record layouts or bumping the major version.
- **Cubism-equivalent core layer**: Reading core chunks alone gives complete playback, bit-identical to v1 and 1:1 with moc3 semantics.
- **Optional extension layer**: Advanced runtime data (skinning, vertex simulation, collisions) lives in optional chunks; runtimes that ignore them fall back to Cubism behavior (dual-mode in one file).
- **Load-friendly**: Random access, on-demand loading, zero-copy arrays, and optional bundled sidecar data in a single file.
- **Reproducible**: Identical IR produces byte-identical output with no timestamps or volatile fields.

Non-goals: general-purpose scene format, editable project format (projects remain `.psd2live`), encryption, or obfuscation.

## Container

Little-endian. A file consists of a header, table of contents (TOC), and chunk payloads:

```
Header  (32 bytes)
  u8[8]  magic        "P2LRT\0\0\0"
  u16    major        = 2
  u16    minor        Highest minor version known to writer (informational)
  u32    flags        bit0 names stripped; remaining bits reserved (0)
  u32    chunk_count
  u32    toc_offset   = 32
  u32    reserved[2]  0
TOC     chunk_count × 40 bytes
  u8[4]  tag          4-char ASCII; uppercase = standard, lowercase = vendor/private
  u16    version      Chunk version (layout and evaluation semantics)
  u16    flags        bit0 required; bit1 has CRC; bit2–3 compression (below); rest 0
  u64    offset       Byte offset from file start, 16-byte aligned
  u64    length       Stored bytes in file (excluding padding; compressed length if compressed)
  u64    raw_length   Uncompressed byte length; equals length when uncompressed
  u32    crc32        IEEE CRC32 over stored (compressed) bytes (0 when bit1 is 0)
  u32    reserved     0
Chunks  Chunk payloads, zero-padded to 16-byte alignment between chunks
```

- The first 5 bytes of `magic` match v1. Where v1 has `u32 version = 1`, v2 has `u16 major = 2, u16 minor`. Reading that u32: value 1 parses as v1, low 16 bits equal to 2 parses as v2, anything else is rejected.
- Each standard tag may appear at most once. Chunks may appear in any order; the writer emits them in the order of the "Core Chunks" table below.
- Chunks must not overlap and must lie within the file; no trailing data is allowed beyond the last chunk (except alignment padding).
- Offsets and lengths are u64; readers on narrower address widths (e.g., WASM32) reject overflowing files instead of truncating.

### Chunk Compression

| flags bit2–3 | Method | Stored Payload |
| --- | --- | --- |
| 0 | None | Raw chunk data |
| 1 | deflate | zlib stream (RFC 1950) |
| 2 | zstd | Single zstd frame (RFC 8878), no external dictionary |
| 3 | Reserved | Rejected by reader |

- Readers must support deflate and zstd. Decompressed length must equal `raw_length` or the file is rejected; decompressed bytes are placed in a 16-byte-aligned buffer and parsed identically to uncompressed chunks.
- Compression affects storage only; internal offsets and array alignment are relative to uncompressed chunk bytes.
- Compressed chunks cannot be zero-copied; hosts requiring mmap or streaming should use uncompressed files.
- The writer does not compress by default. When compression is enabled, only chunks that shrink are compressed; `TEXR` carrying already-compressed payloads (PNG, KTX2) is left uncompressed, as is any chunk that does not shrink.
- Byte stability holds for the same writer version and compression settings; conformance compares uncompressed chunk contents.

### Compatibility Rules

| Condition | Reader Behavior |
| --- | --- |
| `major` is not 1 or 2 | Reject |
| Known tag, `version` ≤ supported | Parse at that version; must consume exactly `length` bytes |
| Known tag, `version` > supported | Treat as unknown chunk |
| Unknown chunk, not required | Skip |
| Unknown chunk, required | Reject with error naming the tag ("requires feature XXXX") |
| Missing required core chunk | Reject |
| CRC mismatch (when verification requested) | Reject |
| Reserved compression, decompression error, or `raw_length` mismatch | Reject |

`minor` is diagnostic only and never gates loading.

### Evolution Rules

1. Within a major version, a published chunk version's layout and evaluation semantics never change.
2. Adding attributes to existing objects uses a parallel chunk indexed by object index rather than altering the original record (e.g., `SKIN` maps mesh index → skinning data while `MESH` stays unchanged).
3. Conditional fields ("if flag is 1, read extra bytes") are forbidden; optional data uses separate chunks or explicit length prefixes.
4. Changing a chunk's evaluation semantics requires incrementing its chunk version while keeping the old version's semantics intact.
5. Core chunks never depend on extension chunks; extension chunks may only reference core chunks and earlier-defined extensions.
6. Vendor/experimental chunks use lowercase tags and must be non-required; standard chunks use uppercase tags.

## Primitive Encodings

| Name | Encoding |
| --- | --- |
| `u8/u16/u32/i32/f32` | Little-endian; `f32` must be finite |
| `ref` | `u32` index; nullable references use `i32` with `-1` for null |
| `sref` | `u32` string table index (`STRS`), `0xFFFFFFFF` for null |
| `rgb` | `3 × f32` |
| `str` | Used only inside `STRS`; all other strings are `sref` |
| `array<T>` | Zero-pad to 4-byte alignment within chunk, then `u8 codec, u8 reserved[3], u32 count`, followed by `count` elements |
| `grid<F>` | Same as v1: `u16 axes` (`0xFFFF` = no grid) × `{ ref parameter, array<f32> keys }`, `u32 cells` × `{ u16 coordinate[axes], F }` |
| `channels` | Same as v1: `u8 n` × `{ u8 channel, u8 kind, grid<value> }`; channels are DrawOrder, Opacity, MultiplyColor, ScreenColor, FlipX, FlipY, GlueIntensity; kinds: 0 scalar, 1 color, 2 flag |
| `bindings<S>` | Same as v1: `u16 n` × `{ ref parameter, array<f32> keys, u32 neutral, u8 present + S per key, u16 n × { ref limit_parameter, u16 n × { f32 value, f32 weight } } }` |

Array codecs (`codec`):

| Value | Element | Purpose |
| --- | --- | --- |
| 0 | `f32` | Default; used by all conformance tests |
| 1 | `f16` | Optional size optimization (positions, deltas) |
| 2 | `unorm16` | Optional size optimization (UVs in `[0, 1]`) |
| 16 | `u16` | Indices when vertex count ≤ 65535 |
| 17 | `u32` | Indices |
| 32 | `u8` | Byte strings (texture payloads) |

Float codecs 1 and 2 are only emitted when the host explicitly opts into size optimization; readers must support all codecs and decode them identically to `f32`. Arrays self-align: the 8-byte header starts at a 4-byte boundary within a 16-byte-aligned chunk, so `codec` 0/16/17 arrays can be sliced directly. No other padding exists inside records; scalars may be unaligned.

## Core Chunks

All core chunks are marked required (bit0). Every core chunk version is 1 except `PHYS`. Evaluation semantics match the "Evaluation Rules", "Physics", and "Motion Clips" sections of [Runtime](RUNTIME.md). Field order and count widths match v1, differing only in `sref` strings, `array<T>` buffers, and typed texture pages.

| Tag | Contents | Mandatory |
| --- | --- | --- |
| `STRS` | String table | Yes |
| `CANV` | Canvas: `f32 width, height, originX, originY, pixelsPerUnit` (`-1` if unset) | Yes |
| `PARM` | Parameters | Yes (may be 0) |
| `DEFM` | Deformers, parents before children | Yes (may be 0) |
| `BONE` (v2) | Native bone hierarchy, local poses, and bind transforms (core primitive) | No |
| `PART` | Parts | Yes |
| `MESH` | Meshes | Yes |
| `INFL` (v1–2) | Mesh deform influences (bone skinning weights and influence primitives; v2 adds strength modulator parameters) | No |
| `SLCE` | Front/back depth-split slices (`SurfaceSlice`) | No |
| `GLUE` | Glue | No (default 0) |
| `DRAW` | Draw tree | Yes |
| `TEXR` | Texture pages | No (default none) |
| `PHYS` | Physics groups | No |
| `CLIP` | Motion clips | No |
| `ROLE` | Parameter roles | No |

Motion clip events, non-parameter curves, and per-curve fades live in the optional companion chunk `CEXT` (see "Companion Chunks" below).

Optional core chunks default to empty when absent; when present, they are still marked required because they participate in core evaluation.

### `STRS`

```
u32 count
u32 offsets[count + 1]   Start/end byte offsets of each string in blob
u8  blob[...]            UTF-8, not NUL-terminated
```

The writer deduplicates strings. When header flags bit0 (names stripped) is 1, all `name` fields are null `sref` while `id` fields remain intact for host lookup.

### `PARM`

`u32 n` × `{ sref id, sref name, f32 min, max, default, u8 flags (1 blend, 2 repeat) }`

### `DEFM`

`u32 n` × deformer (parents before children):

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

`[geometry]` appears only when flags bit3 is 1, and Bezier control points in `CLIP` appear only for segment type 1. These two legacy v1 conditional fields are preserved for 1:1 v1 parity and are the only exceptions to Evolution Rule 3.

### `GLUE`

`u32 n × { sref id, ref meshA, ref meshB, f32 intensity, u32 n × { u32 a, u32 b, f32 weightA, f32 weightB }, channels }`

### `DRAW`

Root draw-tree group, recursive: `{ i32 part, i32 drawOrder, channels, u8 hasComposite, [composite], u32 n × { u8 kind (0 group, 1 mesh), group | ref mesh } }`

### `TEXR`

```
u32 n × { u8 kind, u32 width, height, payload }
kind 0  PNG            payload = array<u8> png    Mandatory in all runtimes
kind 1  KTX2           payload = array<u8> ktx2   Optional; unsupported runtimes report page unavailable
kind 2  External file  payload = sref uri         Path relative to model file, loaded by host
```

`p2l_texture_png` returns empty for non-PNG pages; `p2l_texture_info(i)` returns kind, dimensions, and URI.

### `PHYS`

`f32 fps (0 = runtime default), u32 n × { sref id, sref name, inputs, outputs, segments, normalization }`, fields identical to v1.

Input/output `u8 source` is 0 horizontal (X), 1 angle, 2 vertical (Y, Cubism physics3 `Y`). Chunk version 2 permits vertical Y, and chunk version 3 further writes custom gravity and wind vectors (`gravityX/Y`, `windX/Y`) in the chunk: the writer selects version 1, 2, or 3 on demand so older runtimes report the required version instead of misreading. Vertical input adds its normalized value to the root's Y offset; vertical output reads the vertex's Y offset relative to the previous vertex; like X, translation output scale is zero (matching Cubism). Version 1 files (`v1` export option) omit vertical inputs/outputs and custom force fields and note this in the loss report.

### `CLIP`

Same as v1, with strings as `sref`.

### `ROLE`

`u32 n × { sref role, u32 n × ref parameter }`

## Parameter UI Chunk `PGUI` (Optional)

Metadata for host parameter panels; does not participate in evaluation and is safely skipped by runtimes that ignore it. Chunk version 1:

```
u32 n × { ref parameter, array<f32> keys }        Snap values (ascending, only listed if present)
u32 n × { ref horizontal, ref vertical }          2D pads pairing two parameters
u32 n × node                                      Parameter group tree in pre-order
node = { u8 kind (0 param, 1 group), u8 open, u8 label (0 none, 1 preset, 2 custom), u8 reserved,
         i32 parameter (-1 for group), sref id, sref name, sref preset, u32 argb, u32 children }
```

- Records are fixed-length with all fields written: parameter nodes leave `id`, `name`, `preset` null; group nodes set `parameter = -1`; `preset` is null unless `label == 1`, and `argb` is 0 unless `label == 2`. `children` is the count of immediate children following.
- When header flags bit0 (names stripped) is 1, group `name` is null.
- Parameters omitted from the tree are appended by the host in `PARM` order.
- `RigIR.restPose` is only for canvas-space base-mesh formats (such as Spine) and is not written to `.p2lrt`.

## Metadata Chunk `META` (Optional)

`u32 n × { sref key, sref value }`. Standard keys: `generator`, `generator_version`, `source_hash` (project source digest for caching/diagnostics), and `capabilities` (space-separated list of extension tags present in the file). Timestamps are omitted for reproducibility.

## Evaluation Stages and Extension Hooks

Core evaluation runs in fixed stages; extension chunks may only act at declared hooks and must specify which contributions they replace:

| # | Stage | Core Behavior | Extension Hook |
| --- | --- | --- | --- |
| 1 | Parameters | Clips → procedural behaviors → Cubism pendulums → clamp / repeat | **H1 Parameter override**: replaced parameters hold default values; replaced physics groups are skipped |
| 2 | Deformers | Parents before children, Warp / Rotation frames | **H2 Frame replace**: replace frames of designated deformers (e.g., collapsed links) |
| 3 | Bone frames | None (no bones in core) | **H3 Bone frames**: compute canvas transform of every bone from deformer or virtual frames for H4, colliders, and host attachments |
| 4 | Meshes | Rest positions + keyform deltas + blend shapes → parent transform | **H4 Mesh contribution replace**: designated contributions (skinning axes, blend shapes) replaced by extension output |
| 5 | Glue | Vertex-pair attraction | None |
| 6 | Timestep post-process | None | **H6 Vertex simulation**: fixed-timestep simulation using evaluated vertices as targets; solves collisions |
| 7 | Draw order | Sort draw tree | None |

Common hook rules:

- With extensions disabled, all hooks are no-ops on the exact same code path as core evaluation.
- H1 overrides apply for the entire evaluation. Writers may only list parameters that exclusively drive replaced geometry (such as `ParamSim*`), leaving channels unaffected.
- `p2l_evaluate` (without `dt`) does not step H6; simulated meshes show their last simulated state (or targets if never stepped).

### Common Extension Header

Every extension chunk payload starts with a uniform override header so readers can inspect what it replaces without understanding the chunk body:

```
u16 feature_bit           Bit for p2l_set_advanced
u16 hooks                 Bitmask: H1=1, H2=2, H3=4, H4=8, H6=32
u32 n × ref parameter     H1 parameters forced to default
u32 n × ref physicsGroup  H1 skipped pendulum groups
u32 n × ref deformer      H2 frame-replaced deformers
u32 n × { ref mesh, u32 n × ref axisParameter, u32 n × u32 binding }
                          H4 replaced contributions (axes forced to default, bindings excluded)
u32 n × u8[4] depends_on  Dependent extension chunk tags
```

The chunk's own payload follows. If any dependency is absent or disabled, the extension automatically disables itself.

### Feature Bits and Mode Switch

| Bit | Chunk | Description |
| --- | --- | --- |
| 1 | `SKIN` (requires `BONE` if using virtual bones) | Runtime skinning |
| 2 | `BONE` arcs | Exact links (circular-arc pivot interpolation) |
| 4 | `SIMS` | Real-time vertex simulation |
| 8 | `COLL` (requires `SIMS`; enabled with simulation) | Collisions |

- `p2l_advanced_available()` returns bits both present in the file and supported by the runtime; `p2l_set_advanced(bits)` returns actually enabled bits, with `0` being Cubism mode (default). Toggling resets simulation state.
- `p2l_bone_count / p2l_bone_id / p2l_bone_transform` expose H3 bone frames.
- Timestep extensions must use a fixed step (stored in the chunk), single-threaded execution, deterministic iteration order, a per-update step cap discarding excess time, and interpolation between the last two steps, matching `PHYS`.

## Extension Chunk `BONE` (Version 1)

```
Common header               feature 2, hooks H2 | H3, deformers = deformers with arcs
u32 n × deformer            Virtual bones: DEFM-format rotation deformers indexed n_DEFM + i;
                            parents are DEFM deformers or earlier virtual bones
u32 n × { ref deformer, sref id }            Attachable bones for host (DEFM or virtual)
u32 n × { ref deformer, ref parameter, f32 cx, cy }   Circular arcs
```

- **Virtual bones**: Bones with no directly attached meshes that were pruned or collapsed during baking. Evaluated only for runtime skinning, never in core evaluation. Angle = parameter × direction, pivot at bone position.
- **Circular arcs**: Rotation deformers whose pivot is keyed along a single `parameter` axis on a circle centered at `(cx, cy)` in parent space. With exact links enabled, pivots interpolate by angle and radius rather than chords. The writer emits arcs only for ≥ 4 keys lying on one circle with consistent winding and < 180° per step.
- `p2l_bone_count / p2l_bone_id / p2l_bone_transform` expose attachable bones; virtual bone transforms evaluate on demand for current parameters.

## Extension Chunk `SKIN` (Version 1)

```
Common header               feature 1, hooks H4, replaces no contributions
u32 n × {
  ref mesh                  Parent is a rotation deformer included in bones
  u32 n × { ref parameter, array<f32> keys }   Skinning axes sampled during baking
  u32 n × ref deformer      Bones: DEFM or virtual rotation deformers
  array<u16|u32> from, array<u16|u32> to, array<f32> weight   Per-vertex 2-bone weights; empty = runtime fit
}
```

Evaluation (H4, in mesh parent space before parent transform):

1. Each bone `b`'s transform carrying rest vertices: `A_b = H⁻¹ · B · B_rest⁻¹ · H_rest`, where `H` is the mesh parent (home) frame and `B` is the bone frame in canvas space at current parameters.
2. Two-bone linear blend: `LBS(v) = (1 − w) · A_from(v) · p + w · A_to(v) · p` for rest position `p`.
3. Add `LBS(current) − Σ_c w_c · LBS(c)` to the mesh, where `c` iterates surrounding skinning-axis key combinations and `w_c` are the same multilinear weights used in baking (other parameters held at current values).

This correction is identically zero at every baked key combination, so advanced mode matches Cubism mode exactly at keys while replacing chord interpolation with bone arcs between keys. When weights are omitted, the runtime fits them on enable across all key combinations (up to 1,024, else per axis), picking the bone pair and weight that best reproduces baked positions (ties break to rigid single-bone follow).

The writer emits `SKIN` for meshes whose parent is a rotation deformer with descendant rotation deformers (including virtual bones) keyed along mesh axes, up to 16 bones and 8 axes. Leg meshes attached to stance warps remain baked.

## Extension Chunk `COLL` (Version 1 / 2)

```
Common header               feature 8, hooks H6
u32 n × { sref id, u8 capsule, i32 deformer, i32 mesh, u32 vertexA, u32 vertexB,
          f32 ax, ay, bx, by, radiusA, radiusB, friction
          [, u8 mode, f32 stiffness, f32 restitution, f32 normalAngle, f32 openArcStart, f32 openArcSweep, u8 inside (v2)] }
```

Each collider is a circle (`capsule == 0`, endpoint `a` only) or tapered capsule from `a` to `b` with radii `radiusA` to `radiusB` in canvas pixels. Positioning modes:

- **Follow mesh vertices**: When `mesh != -1`, endpoints anchor at `vertexA` / `vertexB` of that mesh in the current evaluation; `(ax, ay)` and `(bx, by)` provide canvas-space local offsets (zero places endpoints directly on the vertices) rotated rigidly with the bound mesh's 2D orientation, allowing colliders on incomplete meshes (such as legs truncated inside a skirt) to extend cleanly outside the mesh. Editor and runtime share identical placement and solver math.
- **Follow deformer**: When `deformer != -1` (may be a virtual bone), `(ax, ay)` and `(bx, by)` are in that deformer's local space.
- **Fixed**: When both are `-1`, endpoints are fixed canvas coordinates.

`friction` in `0..1` damps tangential slide on contact. Version 2 appends `u8 mode` when non-default modes are used (version 1 defaults to `0`); version 3 appends `stiffness` (`0.05..1`), `restitution` (`0..1`), and `normalAngle` (degrees, default `90°` = +Y up) whenever extended modes or continuous physics parameters are non-default:

- `0` (`Exclude`): full 2D solid exclusion with swept segment CCD for zero tunneling at any FPS;
- `1` (`SideEnvelope`): 2.5D layered cloth-over-body envelope (e.g. skirt over legs), keeping interior cloth overlapping naturally while constraining left/right topological silhouette edges outside the combined horizontal body span;
- `2` (`OneWayFloor`): directional one-way barrier along `normalAngle` (default `90°` top support shelf; rotatable to any angle);
- `3` (`Contain`): interior containment boundary pulling escaped particles back inside the collider;
- `4` (`ForceField`): soft repulsion cushion field smoothly pushing particles away without hard surface snapping.

Collisions apply only during simulation; each `SIMS` entry lists its active colliders.

## Extension Chunk `SIMS` (Version 1)

```
Common header               feature 4, hooks H1 | H4 | H6; parameters & physics groups are the union across sims
u32 n × {
  sref id, f32 fps, u32 substeps, f32 gravityX, gravityY, windX, windY, pinCompliance
  u32 n × { ref mesh, u32 vertexCount }                 Target meshes in particle order
  array<f32> invMass, damping, windFactor, pinWeight, goalCompliance, goalOffsetX, goalOffsetY
  array<u32> anchorMesh (0xFFFFFFFF = self), array<u32> anchorVertex
  array<u32> stretchA, stretchB; array<f32> rest, compliance, compressionCompliance
  array<u32> triA, triB, triC; array<f32> areaCompliance
  array<u32> bendT1, bendT2; array<f32> bendCompliance
  array<u32> weldA, weldB; array<f32> weightA, weightB, weldCompliance
  array<u32> longParticle, longRoot; array<f32> maxDistance
  u32 n × ref parameter                                 Baked mode parameters replaced by this sim
  u32 n × u32 physicsGroup                              Pendulum groups replaced (PHYS indices)
  u32 n × { ref parameter, array<f32> keys, u32 n × { ref mesh, keys × array<f32> offsets } }   Static bake corrections
  u32 n × u32 collider                                  COLL indices
}
```

Fields map 1:1 to the editor's XPBD solver (`XpbdSolver`). World space uses canvas X and negated canvas Y (Y-up). Negative compliance denotes no constraint (infinite compliance in the editor).

When simulation is enabled:

- **H1**: Replaced mode parameters hold default values and corresponding pendulum groups are skipped.
- **H4**: Target meshes subtract static bake corrections (linearly interpolated between keys, matching bake writeout), recovering the unbaked rig as particle targets; pinned particles track themselves or their anchor mesh vertex.
- **H6**: `p2l_update` steps at each scene's fixed `fps` (at most 4 steps per update, discarding excess time, interpolating render output between the last two steps); `p2l_evaluate` draws the last state. Particles initialize at rest on the first update; `p2l_sim_reset` restarts on the next update; `p2l_sim_wind` adds host wind.

On export (runtime and web targets only), the editor rebuilds and calibrates each baked simulation on the final rig. At default pose, mode parameters are zero and static corrections sit at the rest key, matching the baked scene.

## Companion Chunks (Optional, Version 1, No Common Header)

### `EXPR`

```
u32 n × { sref id, sref name, f32 fadeIn, f32 fadeOut, u32 n × { ref parameter, u8 blend (0 Add, 1 Multiply, 2 Overwrite), f32 value } }
```

Expressions match Cubism `exp3`. With sine-eased fade weight `w`:

- Add: `value + v · w`
- Multiply: `value · (1 + (v − 1) · w)`
- Overwrite: `value · (1 − w) + v · w`

Several expressions can play at once. They apply by priority (`p2l_set_expression_priority`) and, at equal priorities, in the order they started; `p2l_expression` plays one alone and fades out the others. An expression started again while it fades out goes on from the weight it has left, unless one of the same priority that started after it still shows. Update order: clips → logic graph → expressions → procedural behaviors → physics. On export, the editor generates smile, sad, angry, and surprised from available parameters, plus blush, sleepy, and gloom when corresponding modules exist (0.5 s fade-in/out).

### `HITA`

```
u32 n × { sref id, sref name, u32 n × ref mesh }
```

Hit areas cover their constituent meshes. `p2l_hit_test(x, y)` returns the first area in file order with a visible mesh containing `(x, y)`. Export writes document hit areas (see [Export Targets](EXPORT_TARGETS.md#hit-areas)), falling back to `HitAreaHead` (face) and `HitAreaBody` (topwear, else neck or bottomwear).

### `UDAT`

```
u32 n × { u8 kind (0 = mesh), ref target, sref value }
```

Mesh user data (from imported CMO3), read via `p2l_mesh_user_data`.

### `POSE`

```
f32 fadeIn, u32 n × { u32 n × { ref part, u32 n × ref linkedPart } }
```

Mutually exclusive part groups matching Cubism `pose3`: one part visible per group at a time; selected part fades in over `fadeIn` seconds while others fade out per Cubism's rule (`φ = 0.5`, back-opacity threshold `0.15`); linked parts follow their primary part.

Applied post-evaluation: mesh opacity multiplies by the pose opacity of all ancestor parts (parts outside any group have factor 1, so files without `POSE` are unaffected; core part opacity remains excluded from mesh opacity). Initially the first part in each group is shown.

Hosts switch via `p2l_pose_show(group, entry)`. Export option `pose_groups` uses `part|part; part|part` syntax, with `part+linkedPart` for links.

### `CEXT`

```
u32 n × { ref clip,
          u32 n × { f32 time, sref value },                                    Events (ascending time)
          u32 n × { u8 target, i32 part, f32 fadeIn, f32 fadeOut,
                    f32 startTime, f32 startValue, u32 n × segment },          Non-parameter curves
          u32 n × { u32 curve, f32 fadeIn, f32 fadeOut } }                     Per-curve fades
```

Clip extensions covering Cubism motion3 features beyond parameter curves; optional (runtimes ignoring it still play `CLIP` parameter curves). At most one record per clip.

- **Events** (motion3 `UserData`): Reported via `p2l_event_count` / `p2l_event` when playback crosses event time; looping clips fire once per loop; seeks (`p2l_clip_seek`) skip intermediate events.
- **Non-parameter curves**: `target` 1 = part opacity (`part` index), 2 = model opacity, 3 = EyeBlink effect, 4 = LipSync effect (`part = -1` for 2–4). Segments match `CLIP`. Part and model opacities set directly (un-faded, matching Cubism) as multipliers; EyeBlink multiplies `EyeBlink`-role parameters and LipSync adds to `LipSync`-role parameters (on the clip curve if present, else weighted onto current value).
- **Fades**: Negative values inherit clip fade times. `curve` is the emitted curve index in `CLIP` (counting only parameters present in the file). Per-curve weight multiplies its fade-in factor (curve or clip) by its fade-out factor (curve or clip), matching Cubism.

### `TOCH` (Optional, Version 1)

```
u32 n × { ref mesh, u8 policy (0 PASSTHROUGH, 1 INTERACTIVE, 2 OCCLUDER) }
```

Sparse per-mesh touch policy overrides evaluated front-to-back in live draw order by `p2l_hit_test_ex`: `PASSTHROUGH` falls through to lower meshes, `INTERACTIVE` intercepts for its `HITA` area, and `OCCLUDER` blocks lower hits (paired with lazy 1-bit alpha masks for transparent cutout pass-through).

### `GRPH` (Optional, Version 1)

```
u16 registerCount, u16 stateSlots
u32 n × { sref name, f32 defaultValue }          Host-writable input slots
u32 n × op                                       Flat AOT bytecode ops (math/trig/damping, param & state I/O)
u32 n × { sref id, u16 initialState,
          u32 s × { sref id, i32 clip, u8 layer, f32 fadeIn, u16 onFinish, i32 expression },
          u32 t × { u16 from (0xFFFF any), u16 to, u16 condReg, u8 priority, f32 fadeTime } }
```

AOT bytecode expression graph and anti-snap state machine compiled from the editor's dual-mode Logic Graph panel. Models without `GRPH` skip the stage at zero cost; when present, hot-path execution runs with zero heap allocations over pre-sized register buffers.

### `MCOL` (Optional, Version 1)

```
u32 n × { ref mesh, f32 friction, f32 margin, u8 mode,
          f32 extendTop, f32 extendBottom, f32 extendLeft, f32 extendRight,
          f32 stiffness, f32 restitution, f32 normalAngle, u32 simMask,
          u8 inside, u32 openCount × u32 edgeIdx }
```

Registers an ArtMesh as a 2D CCD collider (deterministically sorted boundary edges extracted at load time) with collision mode, directional extensions, stiffness/restitution/normalAngle, `simMask`, inward blocking (`inside`), and pass-through opening edge indices (`openEdges`). When a collider uses a 64-bit `simMask` or explicit `simIds`, an optional companion chunk **`MCSM` (Version 1)** (`u32 n × { u32 mcolIndex, u64 simMask, u32 idCount × sref simId }`) is emitted without breaking legacy `MCOL` v1 readers.

### `WALL` (Optional, Version 1)

```
u32 n × { sref id, i32 mesh, u32 vertex, array<f32> points,
          u32 openCount × u32 segIdx, u8 twoSided, u8 flipNormal,
          f32 friction, f32 stiffness, f32 restitution, u32 simMask }
```

Freehand open/closed polyline barrier walls (fixed canvas coordinates or local offsets rotating rigidly with a bound mesh vertex), supporting per-segment openings and one/two-sided normals. Paired with `SIMS` version 2 optional per-particle painted collision maps (`collKind`, `collWeight`, `collDirX`, `collDirY`) for direct overlap, solid, and directed keep-out authoring.

### `SURF` (Optional, Version 1)

```
u32 n × { sref id, ref mesh, f32 tlU, tlV, trU, trV, brU, brV, blU, blV }
```

Embedded dynamic surface descriptor (such as an in-rig screen or tablet). The four corner UVs are mesh-local normalized `0..1` coordinates automatically mapped into the mesh's packed atlas UV bounds at runtime to solve a 3×3 planar homography for `SHADER_SURFACE_FS` and occlusion-aware pointer/IME bridging.

Common extension constraints:

- Extensions only replace or augment specific contributions (such as corrective keyforms or `ParamSim*` shapes); parameters, clips, behaviors, and Cubism pendulums continue operating normally.
- Disabled by default; enabled via `p2l_set_advanced(features)`. When disabled, evaluation is bit-identical to core-only files.
- Writers always preserve the corresponding Cubism-baked results in core chunks.

## Runtime and Writer

- **Reader**: Supports both v1 and v2 into a single in-memory `Rig` struct with one evaluation implementation.
- **Writer**: `P2lrtTarget` writes v2 by default; `v1` emits the sequential v1 layout (reporting baked extension preservation via `CapabilityScan`); `compress` deflates shrinking chunks (with `zstd` for zstd); `compact_floats` encodes positions and UVs with `f16`/`unorm16`; `strip_names` removes display names; `advanced` controls whether advanced extension chunks are written; `hidden_parts` / `hidden_meshes` / `guide_parts` prune hidden objects via shared `RigIrVisibility`.
- **Capability query**: `p2l_format_support()` reports supported major versions and chunk tags/versions; `p2l_rig_load_ex(bytes, len, flags)` bit0 enforces CRC verification.
- **Compression dependencies**: Rust uses pure-Rust `miniz_oxide` (deflate) and `ruzstd` (zstd decode), WASM-compatible; Kotlin uses JDK `Deflater` and pure-Java `aircompressor` (zstd).
- **Byte stability**: Writing the same IR twice yields identical bytes; name stripping and array codecs are controlled strictly by export options.

## Verification

- **v1/v2 bit parity**: All random models, samples, and physics trajectories in `RuntimeConformanceTool` are written as both v1 and v2 and compared via `to_bits()` for identical vertices, opacity, color, and draw order.
- **Reader validation**: Accepts v1 and minimal v2; skips unknown optional chunks; rejects unknown required chunks naming the tag; rejects out-of-bounds, overlapping, overread, underread, duplicate standard tags, missing required core chunks, bad alignment, and CRC mismatches (when enabled). Covered in both Rust (`runtime/src/tests.rs`) and Kotlin (`P2lrtTest.kt`).
- **Reproducibility**: Writing the same IR and options twice produces identical bytes; deduplicated `STRS` is order-independent.
- **Compression**: Uncompressed, deflate, and zstd outputs decompress to byte-identical chunks with bit-identical evaluation; `raw_length` mismatches, truncated streams, and reserved methods are rejected across Kotlin write, Rust read, and WASM read.
- **`PGUI`**: Group trees, 2D pads, and snap keys round-trip cleanly to `RigIR`; stripping `PGUI` leaves evaluation unchanged.
- **Array codecs**: `f16` / `unorm16` vertex errors stay within encoding precision and are reported separately from the bit-exact corpus.
- **Cross-language**: Kotlin write → Rust read; WASM build passes the same reader test suite.
- **Cubism-mode invariance**: Files with extension chunks at feature bits `0` evaluate bit-identically to files stripped of extensions, including after toggling extensions on and back off.
- **Extension reference implementations**: Every extension chunk has a Kotlin reference implementation in the conformance suite.
