//! Version 2 chunk container decoding, string table parsing, and legacy glue lift helpers.

use super::reader::Reader;
use super::*;
use crate::container::{self, Chunk};
use std::collections::HashSet;

/// Reads a version 2 file: the core chunks into a [Rig], unknown optional chunks skipped.
pub(super) fn read_chunks(bytes: &[u8], verify_crc: bool) -> Result<Rig> {
    let file = container::read(bytes, verify_crc)?;
    let mut known: Vec<Option<&Chunk>> = vec![None; CHUNKS.len()];
    for chunk in &file.chunks {
        let name = chunk.name();
        let slot = CHUNKS.iter().position(|(tag, _)| *tag == name);
        match slot {
            Some(i) if chunk.version <= CHUNKS[i].1 => {
                if known[i].is_some() {
                    return err(format!("Chunk {} appears twice", name));
                }
                known[i] = Some(chunk);
            }
            _ if chunk.required => return err(format!("This rig requires feature {} version {}", name, chunk.version)),
            _ => {}
        }
    }
    let chunk = |tag: &str| known[CHUNKS.iter().position(|(t, _)| *t == tag).unwrap()].map(|c| &c.data[..]);
    let chunk_ver = |tag: &str| known[CHUNKS.iter().position(|(t, _)| *t == tag).unwrap()].map(|c| (c.version, &c.data[..]));
    let need = |tag: &str| chunk(tag).ok_or(Error(format!("Missing chunk {}", tag)));

    let strings = read_strings(need("STRS")?)?;
    let strings = Some(&strings[..]);
    // Records refer forward (deformers to parts, parts to meshes); each table starts with its count.
    let count = |data: &[u8]| if data.len() < 4 { err("Truncated chunk") } else { Ok(u32::from_le_bytes(data[..4].try_into().unwrap()) as usize) };
    let (parm, defm, part, mesh) = (need("PARM")?, need("DEFM")?, need("PART")?, need("MESH")?);
    let native_bone_count = match chunk_ver("BONE") {
        Some((2, data)) => count(data)?,
        _ => 0,
    };
    let slice_count = match chunk("SLCE") {
        Some(data) => count(data)?,
        None => 0,
    };
    let host_mesh_count = count(mesh)?;
    let counts = (count(parm)?, count(defm)? + native_bone_count, count(part)?, host_mesh_count + slice_count);
    let deformer_count = count(defm)?;
    let reader = |data| {
        let mut r = Reader::new(data, strings);
        (r.parameters, r.deformers, r.parts, r.meshes) = counts;
        r
    };
    let empty: &[u8] = &[];

    let mut r = reader(need("CANV")?);
    let canvas = r.canvas()?;
    r.end("CANV")?;
    let mut r = reader(parm);
    let parameters = r.parameters()?;
    r.end("PARM")?;
    let mut r = reader(defm);
    r.count(1)?;
    let deformers = r.deformers(deformer_count)?;
    r.end("DEFM")?;
    let mut bones = vec![];
    if let Some((2, data)) = chunk_ver("BONE") {
        let mut r = reader(data);
        bones = r.native_bones()?;
        r.end("BONE")?;
    }
    let transform_order = Rig::compute_transform_order(&deformers, &bones)?;
    let mut r = reader(part);
    r.count(1)?;
    let parts = (0..counts.2).map(|_| r.part()).collect::<Result<Vec<_>>>()?;
    r.end("PART")?;
    let mut r = reader(mesh);
    r.count(1)?;
    let mut meshes = (0..host_mesh_count).map(|_| r.mesh()).collect::<Result<Vec<_>>>()?;
    r.end("MESH")?;
    if let Some(data) = chunk("INFL") {
        let mut r = reader(data);
        r.influences(host_mesh_count, bones.len(), &mut meshes)?;
        r.end("INFL")?;
    }
    let mut surface_slices = vec![];
    if let Some(data) = chunk("SLCE") {
        let mut r = reader(data);
        surface_slices = r.surface_slices(host_mesh_count)?;
        r.end("SLCE")?;
        for s in &surface_slices {
            let host_uvs = meshes[s.mesh].geometry.as_ref().map(|g| g.uvs.clone()).unwrap_or_default();
            let uvs = s.uvs.clone().unwrap_or(host_uvs);
            let host_parent = meshes[s.mesh].parent;
            meshes.push(Mesh {
                id: s.id.clone(),
                name: s.name.clone(),
                parent: host_parent,
                blend: s.blend,
                alpha_blend: s.alpha_blend,
                masked_by: s.masked_by.clone(),
                invert_mask: s.invert_mask,
                culling: s.culling,
                visible: s.visible,
                page: if s.page >= 0 { s.page } else { meshes[s.mesh].page },
                geometry: Some(Geometry { positions: Vec::new(), uvs, indices: s.indices.clone() }),
                offsets: None,
                channels: s.channels.clone(),
                draw_order: s.draw_order,
                opacity: s.opacity,
                multiply: s.multiply,
                screen: s.screen,
                shapes: Vec::new(),
                influences: Vec::new(),
                slice_of: Some(s.mesh),
                slice_shapes: s.shapes.clone(),
            });
        }
    }
    let mut r = reader(need("DRAW")?);
    let render = r.group(0)?;
    r.end("DRAW")?;
    // Optional core tables are empty when absent.
    let mut glues = vec![];
    if let Some(data) = chunk("GLUE") {
        let mut r = reader(data);
        glues = r.glues()?;
        r.end("GLUE")?;
    }
    let mut textures = vec![];
    if let Some(data) = chunk("TEXR") {
        let mut r = reader(data);
        textures = r.textures()?;
        r.end("TEXR")?;
    }
    let (mut physics_fps, mut physics_gravity, mut physics_wind, mut physics) = (0.0, [0.0, -1.0], [0.0, 0.0], vec![]);
    if let Some((ver, data)) = chunk_ver("PHYS") {
        let mut r = reader(data);
        (physics_fps, physics_gravity, physics_wind, physics) = r.physics(ver)?;
        r.end("PHYS")?;
    }
    let mut clips = vec![];
    if let Some(data) = chunk("CLIP") {
        let mut r = reader(data);
        clips = r.clips()?;
        r.end("CLIP")?;
    }
    let mut roles = vec![];
    if let Some(data) = chunk("ROLE") {
        let mut r = reader(data);
        roles = r.roles()?;
        r.end("ROLE")?;
    }
    let mut gui = None;
    if let Some(data) = chunk("PGUI") {
        let mut r = reader(data);
        gui = Some(r.gui()?);
        r.end("PGUI")?;
    }
    let mut r = reader(chunk("META").unwrap_or(empty));
    let meta = if r.bytes.is_empty() { vec![] } else { r.meta()? };
    r.end("META")?;
    let mut extensions = Extensions::default();
    if let Some((1, data)) = chunk_ver("BONE") {
        let mut r = reader(data);
        r.bones(&mut extensions)?;
        r.end("BONE")?;
    }
    if let Some(data) = chunk("SKIN") {
        let mut r = reader(data);
        r.deformers += extensions.virtual_bones.len();
        r.skins(&mut extensions)?;
        r.end("SKIN")?;
    }
    if let Some((ver, data)) = chunk_ver("COLL") {
        let mut r = reader(data);
        // `counts.1` already includes `deformers + native_bone_count`; add legacy virtual bones if present.
        r.deformers += extensions.virtual_bones.len();
        r.colliders(&mut extensions, ver)?;
        r.end("COLL")?;
    }
    if let Some((ver, data)) = chunk_ver("SIMS") {
        let mut r = reader(data);
        r.simulations(&mut extensions, physics.len(), ver)?;
        r.end("SIMS")?;
    }
    let mut expressions = vec![];
    if let Some(data) = chunk("EXPR") {
        let mut r = reader(data);
        expressions = r.expressions()?;
        r.end("EXPR")?;
    }
    let mut hit_areas = vec![];
    if let Some(data) = chunk("HITA") {
        let mut r = reader(data);
        hit_areas = r.hit_areas()?;
        r.end("HITA")?;
    }
    if let Some(data) = chunk("TOCH") {
        let mut r = reader(data);
        let n = r.count(5)?;
        let mut policies = Vec::with_capacity(n);
        for _ in 0..n {
            let m = r.index(meshes.len(), "touch policy mesh")?;
            let policy = r.u8()?;
            if policy > 2 {
                return err(format!("Unknown touch policy {}", policy));
            }
            policies.push((m, policy));
        }
        r.end("TOCH")?;
        extensions.touch_policies = policies;
    }
    if let Some(data) = chunk("GRPH") {
        let mut r = reader(data);
        extensions.graph = r.graph()?;
        r.end("GRPH")?;
    }
    if let Some(data) = chunk("MCOL") {
        let mut r = reader(data);
        let n = r.count(50)?;
        let mut specs = Vec::with_capacity(n);
        for _ in 0..n {
            let mesh_idx = r.index(meshes.len(), "mesh collider")?;
            let friction = r.f32()?;
            let margin = r.f32()?;
            let mode_code = r.u8()?;
            let ext_top = r.f32()?;
            let ext_bottom = r.f32()?;
            let ext_left = r.f32()?;
            let ext_right = r.f32()?;
            let stiffness = r.f32()?.clamp(0.05, 1.0);
            let restitution = r.f32()?.clamp(0.0, 1.0);
            let normal_angle = r.f32()?;
            let sim_mask = r.u32()?;
            let inside = r.bool()?;
            let open_n = r.count(4)?;
            let mut open_edges = Vec::with_capacity(open_n);
            for _ in 0..open_n { open_edges.push(r.u32()?); }
            specs.push((mesh_idx, friction, margin, mode_code, ext_top, ext_bottom, ext_left, ext_right, stiffness, restitution, normal_angle, sim_mask, inside, open_edges));
        }
        r.end("MCOL")?;
        // Build boundary edges once the Rig's meshes are assembled below.
        for (mesh_idx, friction, margin, mode_code, ext_top, ext_bottom, ext_left, ext_right, stiffness, restitution, normal_angle, sim_mask, inside, open_edges) in specs {
            let host_idx = meshes.get(mesh_idx).and_then(|m| m.slice_of).unwrap_or(mesh_idx);
            if let (Some(g), Some(pos_g)) = (
                meshes.get(mesh_idx).and_then(|m| m.geometry.as_ref()),
                meshes.get(host_idx).and_then(|m| m.geometry.as_ref()),
            ) {
                let mode = match mode_code {
                    1 => crate::mesh_collider::MeshColliderMode::SideEnvelope,
                    2 => crate::mesh_collider::MeshColliderMode::OneWayFloor,
                    3 => crate::mesh_collider::MeshColliderMode::Contain,
                    4 => crate::mesh_collider::MeshColliderMode::ForceField,
                    _ => crate::mesh_collider::MeshColliderMode::Exclude,
                };
                let mut tmp = crate::mesh_collider::MeshCollider {
                    mesh: mesh_idx,
                    friction: friction.clamp(0.0, 1.0),
                    margin: margin.max(0.0),
                    mode,
                    sim_mask,
                    extend_top: ext_top.max(0.0),
                    extend_bottom: ext_bottom.max(0.0),
                    extend_left: ext_left.max(0.0),
                    extend_right: ext_right.max(0.0),
                    stiffness,
                    restitution,
                    normal_angle,
                    open_edges,
                    inside,
                    boundary_edges: Vec::new(),
                };
                // Extract boundary edges directly from mesh geometry.
                let mut area2 = 0.0f64;
                let mut edge_counts: std::collections::HashMap<(u32, u32), (u32, u32, u32)> =
                    std::collections::HashMap::with_capacity(g.indices.len());
                for tri in g.indices.chunks_exact(3) {
                    let (i0, i1, i2) = (tri[0], tri[1], tri[2]);
                    let p = |i: u32| -> (f64, f64) {
                        let idx = i as usize * 2;
                        if idx + 1 < pos_g.positions.len() { (pos_g.positions[idx] as f64, -(pos_g.positions[idx + 1] as f64)) } else { (0.0, 0.0) }
                    };
                    let (a, b, c) = (p(i0), p(i1), p(i2));
                    area2 += (b.0 - a.0) * (c.1 - a.1) - (b.1 - a.1) * (c.0 - a.0);
                    for (u, v) in [(i0, i1), (i1, i2), (i2, i0)] {
                        let key = if u < v { (u, v) } else { (v, u) };
                        edge_counts.entry(key).and_modify(|e| e.2 += 1).or_insert((u, v, 1));
                    }
                }
                let flip = area2 < 0.0;
                for (_, (u, v, count)) in edge_counts {
                    if count == 1 {
                        tmp.boundary_edges.push(if flip { (v, u) } else { (u, v) });
                    }
                }
                tmp.boundary_edges.sort_unstable_by_key(|&(a, b)| (a.min(b), a.max(b)));
                if !tmp.boundary_edges.is_empty() {
                    extensions.mesh_colliders.push(tmp);
                }
            }
        }
    }
    if let Some(data) = chunk("WALL") {
        let mut r = reader(data);
        let n = r.count(24)?;
        let mut walls = Vec::with_capacity(n);
        for _ in 0..n {
            let id = r.str()?;
            let mesh = r.optional(meshes.len(), "wall mesh")?;
            let vertex = r.u32()? as usize;
            let points = r.floats()?;
            let open_n = r.count(4)?;
            let mut open_segments = Vec::with_capacity(open_n);
            for _ in 0..open_n { open_segments.push(r.u32()?); }
            let two_sided = r.bool()?;
            let flip_normal = r.bool()?;
            let friction = r.f32()?.clamp(0.0, 1.0);
            let stiffness = r.f32()?.clamp(0.05, 1.0);
            let restitution = r.f32()?.clamp(0.0, 1.0);
            let sim_mask = r.u32()?;
            if points.len() >= 4 && points.len() % 2 == 0 {
                walls.push(WallCollider { id, mesh, vertex, points, open_segments, two_sided, flip_normal, friction, stiffness, restitution, sim_mask });
            }
        }
        r.end("WALL")?;
        extensions.wall_colliders = walls;
    }
    if let Some(data) = chunk("SURF") {
        let mut r = reader(data);
        let n = r.count(40)?;
        let mut surfaces = Vec::with_capacity(n);
        for _ in 0..n {
            let id = r.str()?;
            let mesh = r.index(meshes.len(), "surface mesh")?;
            let corners_uv = [
                [r.f32()?, r.f32()?],
                [r.f32()?, r.f32()?],
                [r.f32()?, r.f32()?],
                [r.f32()?, r.f32()?],
            ];
            surfaces.push(crate::surface::DynamicSurface { id, mesh, corners_uv });
        }
        r.end("SURF")?;
        extensions.surfaces = surfaces;
    }
    let mut user_data = vec![];
    if let Some(data) = chunk("UDAT") {
        let mut r = reader(data);
        user_data = r.user_data()?;
        r.end("UDAT")?;
    }
    let (mut pose_fade_in, mut poses) = (0.0, vec![]);
    if let Some(data) = chunk("POSE") {
        let mut r = reader(data);
        (pose_fade_in, poses) = r.poses()?;
        r.end("POSE")?;
    }
    if let Some(data) = chunk("CEXT") {
        let mut r = reader(data);
        r.clip_extras(&mut clips)?;
        r.end("CEXT")?;
    }
    let rig = Rig {
        canvas, parameters, deformers, bones, parts, meshes, surface_slices, glues, render, textures,
        physics_fps, physics_gravity, physics_wind, physics, clips, roles, gui, meta, extensions,
        expressions, hit_areas, user_data, poses, pose_fade_in, transform_order,
    };
    rig.validate_extensions()?;
    Ok(rig)
}

/// The string table: a count, `count + 1` ascending offsets into the UTF-8 that follows, then that UTF-8.
fn read_strings(data: &[u8]) -> Result<Vec<String>> {
    let mut r = Reader::new(data, None);
    let n = r.count(4)?;
    let offsets = (0..=n).map(|_| r.u32().map(|v| v as usize)).collect::<Result<Vec<_>>>()?;
    let blob = &data[r.at..];
    if offsets[0] != 0 || offsets[n] != blob.len() || offsets.windows(2).any(|w| w[1] < w[0]) {
        return err("Invalid string table");
    }
    offsets
        .windows(2)
        .map(|w| String::from_utf8(blob[w[0]..w[1]].to_vec()).map_err(|_| Error("Invalid UTF-8 in the string table".into())))
        .collect()
}

pub(super) fn scalar_grid_from_channel(grid: &Grid<ChannelValue>) -> Option<Grid<f32>> {
    let mut cells = Vec::with_capacity(grid.cells.len());
    for (coord, val) in &grid.cells {
        if let ChannelValue::Scalar(s) = *val {
            cells.push((coord.clone(), s));
        }
    }
    if cells.is_empty() {
        return None;
    }
    Grid::new(grid.axes.clone(), cells).ok()
}

pub(super) fn partition_unique_lift_vertices(entries: &[(usize, usize, f32)]) -> Vec<Vec<(usize, usize, f32)>> {
    let mut layers: Vec<Vec<(usize, usize, f32)>> = Vec::new();
    let mut seen: Vec<HashSet<usize>> = Vec::new();
    for &entry in entries {
        let mut placed = false;
        for i in 0..layers.len() {
            if seen[i].insert(entry.0) {
                layers[i].push(entry);
                placed = true;
                break;
            }
        }
        if !placed {
            layers.push(vec![entry]);
            let mut set = HashSet::new();
            set.insert(entry.0);
            seen.push(set);
        }
    }
    layers
}

pub(super) fn slice_lift_offsets(grid: Option<&Grid<Vec<f32>>>, origin_vertices: &[usize]) -> Result<Option<Grid<Vec<f32>>>> {
    let Some(grid) = grid else { return Ok(None) };
    if origin_vertices.is_empty() {
        return Ok(None);
    }
    let mut any_non_zero = false;
    let mut sliced_cells = Vec::with_capacity(grid.cells.len());
    for (coord, src_deltas) in &grid.cells {
        let mut out = vec![0.0f32; origin_vertices.len() * 2];
        for (i, &ov) in origin_vertices.iter().enumerate() {
            let src_idx = ov * 2;
            if src_idx + 1 < src_deltas.len() {
                let dx = src_deltas[src_idx];
                let dy = src_deltas[src_idx + 1];
                out[i * 2] = dx;
                out[i * 2 + 1] = dy;
                if dx != 0.0 || dy != 0.0 {
                    any_non_zero = true;
                }
            }
        }
        sliced_cells.push((coord.clone(), out));
    }
    if any_non_zero {
        Ok(Some(Grid::new(grid.axes.clone(), sliced_cells)?))
    } else {
        Ok(None)
    }
}

pub(super) fn slice_lift_shapes(bindings: &[Binding<MeshShape>], origin_vertices: &[usize]) -> Vec<Binding<MeshShape>> {
    if bindings.is_empty() || origin_vertices.is_empty() {
        return Vec::new();
    }
    let mut result = Vec::new();
    for binding in bindings {
        let mut any_non_zero = false;
        let sliced_shapes = binding
            .shapes
            .iter()
            .map(|shape_opt| {
                shape_opt.as_ref().map(|shape| {
                    let mut out = vec![0.0f32; origin_vertices.len() * 2];
                    for (i, &ov) in origin_vertices.iter().enumerate() {
                        let src_idx = ov * 2;
                        if src_idx + 1 < shape.deltas.len() {
                            let dx = shape.deltas[src_idx];
                            let dy = shape.deltas[src_idx + 1];
                            out[i * 2] = dx;
                            out[i * 2 + 1] = dy;
                            if dx != 0.0 || dy != 0.0 {
                                any_non_zero = true;
                            }
                        }
                    }
                    MeshShape {
                        deltas: out,
                        draw_order: shape.draw_order,
                        opacity: shape.opacity,
                        multiply: shape.multiply,
                        screen: shape.screen,
                    }
                })
            })
            .collect();
        if any_non_zero {
            result.push(Binding {
                parameter: binding.parameter,
                keys: binding.keys.clone(),
                neutral: binding.neutral,
                shapes: sliced_shapes,
                limits: binding.limits.clone(),
            });
        }
    }
    result
}
