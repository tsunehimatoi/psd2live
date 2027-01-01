//! Static per-rig evaluation plan, dependency CSR tables, inverse bind poses, and topology fingerprinting.

use super::deform::{bone_frame, deformer_frame_in_place, grid_in_range};
use super::Transform;
use crate::rig::*;

/// Precomputed inverse of a bone's static bind-pose world transform `T_bind^-1`,
/// so steady-state frames compute `S = T_posed * T_bind^-1` without re-evaluating the bind tree.
#[derive(Clone, Copy, Debug)]
pub(super) struct InverseBind {
    pub(super) valid: bool,
    inv00: f32,
    inv01: f32,
    inv10: f32,
    inv11: f32,
    inv_tx: f32,
    inv_ty: f32,
}

impl InverseBind {
    const INVALID: InverseBind = InverseBind {
        valid: false,
        inv00: 0.0,
        inv01: 0.0,
        inv10: 0.0,
        inv11: 0.0,
        inv_tx: 0.0,
        inv_ty: 0.0,
    };

    pub(super) fn from_bind_transform(bind: &Transform) -> InverseBind {
        let Transform::Rotation { origin: bo, angle: ba, scale: bs, flip_x: bfx, flip_y: bfy } = bind else {
            return Self::INVALID;
        };
        let (bsn, bcs) = ba.to_radians().sin_cos();
        let (bfx_s, bfy_s) = (if *bfx { -1.0 } else { 1.0 }, if *bfy { -1.0 } else { 1.0 });
        let (bc12, bc13, bc14, bc15) = (bcs * bs * bfx_s, bfy_s * bcs * bs, bfx_s * bs * bsn, -bsn * bs * bfy_s);
        let det = bc12 * bc13 - bc15 * bc14;
        if det.abs() < 1e-12 {
            return Self::INVALID;
        }
        let inv_det = 1.0 / det;
        let (inv00, inv01, inv10, inv11) = (bc13 * inv_det, -bc15 * inv_det, -bc14 * inv_det, bc12 * inv_det);
        let inv_tx = -(inv00 * bo[0] + inv01 * bo[1]);
        let inv_ty = -(inv10 * bo[0] + inv11 * bo[1]);
        InverseBind { valid: true, inv00, inv01, inv10, inv11, inv_tx, inv_ty }
    }
}

/// Per-bone skinning delta transform `S = T_posed * T_bind^-1` in canvas space (Y down),
/// carrying both 2D affine coefficients (`SKIN_LBS`) and 2D unit dual quaternion + scale (`SKIN_DQS`).
#[derive(Clone, Copy, Debug)]
pub(super) struct BoneSkinTransform {
    pub(super) a00: f32, pub(super) a01: f32, pub(super) a10: f32, pub(super) a11: f32, pub(super) tx: f32, pub(super) ty: f32,
    pub(super) rw: f32, pub(super) rz: f32, pub(super) dx: f32, pub(super) dy: f32, pub(super) scale: f32,
}

impl BoneSkinTransform {
    const IDENTITY: BoneSkinTransform = BoneSkinTransform {
        a00: 1.0, a01: 0.0, a10: 0.0, a11: 1.0, tx: 0.0, ty: 0.0,
        rw: 1.0, rz: 0.0, dx: 0.0, dy: 0.0, scale: 1.0,
    };

    #[inline]
    pub(super) fn apply_affine(&self, x: f32, y: f32) -> [f32; 2] {
        [self.a00 * x + self.a01 * y + self.tx, self.a10 * x + self.a11 * y + self.ty]
    }

    #[inline]
    pub(super) fn from_inv_bind(inv: &InverseBind, posed: &Transform) -> BoneSkinTransform {
        if !inv.valid {
            return Self::IDENTITY;
        }
        let Transform::Rotation { origin: po, angle: pa, scale: ps, flip_x: pfx, flip_y: pfy } = posed else {
            return Self::IDENTITY;
        };
        let (psn, pcs) = pa.to_radians().sin_cos();
        let (pfx_s, pfy_s) = (if *pfx { -1.0 } else { 1.0 }, if *pfy { -1.0 } else { 1.0 });
        let (pc12, pc13, pc14, pc15) = (pcs * ps * pfx_s, pfy_s * pcs * ps, pfx_s * ps * psn, -psn * ps * pfy_s);

        let a00 = pc12 * inv.inv00 + pc15 * inv.inv10;
        let a01 = pc12 * inv.inv01 + pc15 * inv.inv11;
        let a10 = pc14 * inv.inv00 + pc13 * inv.inv10;
        let a11 = pc14 * inv.inv01 + pc13 * inv.inv11;
        let tx = pc12 * inv.inv_tx + pc15 * inv.inv_ty + po[0];
        let ty = pc14 * inv.inv_tx + pc13 * inv.inv_ty + po[1];

        let scale_raw = (a00 as f64).hypot(a10 as f64) as f32;
        let scale = if scale_raw > 1e-8 { scale_raw } else { 1.0 };
        let half = (a10 as f64).atan2(a00 as f64) * 0.5;
        let rw = half.cos() as f32;
        let rz = half.sin() as f32;
        let dx = 0.5 * (tx * rw + ty * rz);
        let dy = 0.5 * (ty * rw - tx * rz);
        BoneSkinTransform { a00, a01, a10, a11, tx, ty, rw, rz, dx, dy, scale }
    }
}

/// Borrows `(&transforms[parent], &mut transforms[idx])` without cloning any `Transform::Warp` buffer.
#[inline]
pub(super) fn split_parent_child(transforms: &mut [Transform], parent: Option<usize>, idx: usize) -> (Option<&Transform>, &mut Transform) {
    match parent {
        None => (None, &mut transforms[idx]),
        Some(p) if p < idx => {
            let (left, right) = transforms.split_at_mut(idx);
            (Some(&left[p]), &mut right[0])
        }
        Some(p) if p > idx => {
            let (left, right) = transforms.split_at_mut(p);
            (Some(&right[0]), &mut left[idx])
        }
        // Degenerate self-parent guard (cannot happen in valid acyclic rigs).
        Some(_) => (None, &mut transforms[idx]),
    }
}

/// Structural fingerprint of a [`Rig`] used to detect rig swaps or in-place topology mutations in tests.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct RigFingerprint {
    rig_ptr: usize,
    params_ptr: usize,
    params_len: usize,
    deformers_ptr: usize,
    deformers_len: usize,
    bones_ptr: usize,
    bones_len: usize,
    meshes_ptr: usize,
    meshes_len: usize,
    parts_ptr: usize,
    parts_len: usize,
    transform_order_ptr: usize,
    transform_order_len: usize,
    ext_counts: (usize, usize, usize, usize),
    topology_hash: u64,
}

impl RigFingerprint {
    #[inline]
    fn mix(h: &mut u64, v: u64) {
        *h ^= v;
        *h = h.wrapping_mul(0x100000001b3);
    }

    pub(super) fn of(rig: &Rig) -> RigFingerprint {
        let mut h = 0xcbf29ce484222325u64;
        for d in &rig.deformers {
            Self::mix(&mut h, d.parent.map_or(u64::MAX, |p| p as u64));
            Self::mix(&mut h, d.part.map_or(u64::MAX, |p| p as u64));
        }
        for b in &rig.bones {
            Self::mix(&mut h, b.parent.map_or(u64::MAX, |p| p as u64));
            Self::mix(&mut h, b.enabled as u64);
        }
        for m in &rig.meshes {
            Self::mix(&mut h, m.parent.map_or(u64::MAX, |p| p as u64));
            Self::mix(&mut h, m.slice_of.map_or(u64::MAX, |s| s as u64));
            Self::mix(&mut h, m.influences.len() as u64);
            Self::mix(&mut h, m.influences.as_ptr() as usize as u64);
        }
        RigFingerprint {
            rig_ptr: rig as *const Rig as usize,
            params_ptr: rig.parameters.as_ptr() as usize,
            params_len: rig.parameters.len(),
            deformers_ptr: rig.deformers.as_ptr() as usize,
            deformers_len: rig.deformers.len(),
            bones_ptr: rig.bones.as_ptr() as usize,
            bones_len: rig.bones.len(),
            meshes_ptr: rig.meshes.as_ptr() as usize,
            meshes_len: rig.meshes.len(),
            parts_ptr: rig.parts.as_ptr() as usize,
            parts_len: rig.parts.len(),
            transform_order_ptr: rig.transform_order.as_ptr() as usize,
            transform_order_len: rig.transform_order.len(),
            ext_counts: (
                rig.extensions.arcs.len(),
                rig.extensions.skins.len(),
                rig.extensions.simulations.len(),
                rig.extensions.virtual_bones.len(),
            ),
            topology_hash: h,
        }
    }
}

/// Static per-rig evaluation plan: precomputed inverse bind matrices and CSR parameter dependency tables.
/// Immutable once built and safe to share across [`Evaluator`] instances via `Arc<EvalPlan>`.
pub(crate) struct EvalPlan {
    pub(super) defaults: Vec<f32>,
    pub(super) bone_inv_binds: Vec<InverseBind>,
    param_transforms_offsets: Vec<u32>,
    param_transforms: Vec<u32>,
    param_meshes_offsets: Vec<u32>,
    param_meshes: Vec<u32>,
    param_parts_offsets: Vec<u32>,
    param_parts: Vec<u32>,
    pub(super) param_affects_composite: Vec<bool>,
    transform_meshes_offsets: Vec<u32>,
    transform_meshes: Vec<u32>,
    mesh_slices_offsets: Vec<u32>,
    mesh_slices: Vec<u32>,
    pub(super) sim_target_meshes: Vec<u32>,
    pub(super) has_part_channels: bool,
    pub(super) part_parent: Vec<Option<usize>>,
    pub(super) part_topo: Vec<usize>,
    pub(super) mesh_part: Vec<Option<usize>>,
}

fn flatten_csr(mut lists: Vec<Vec<u32>>) -> (Vec<u32>, Vec<u32>) {
    let mut offsets = Vec::with_capacity(lists.len() + 1);
    let mut total = 0usize;
    for list in &mut lists {
        list.sort_unstable();
        list.dedup();
        total += list.len();
    }
    let mut data = Vec::with_capacity(total);
    offsets.push(0);
    for list in lists {
        data.extend_from_slice(&list);
        offsets.push(data.len() as u32);
    }
    (offsets, data)
}

fn visit_grid_params<F>(grid: &Grid<F>, visit: &mut impl FnMut(usize)) {
    for axis in &grid.axes {
        visit(axis.parameter);
    }
}

fn visit_channels_params(channels: &Channels, visit: &mut impl FnMut(usize)) {
    for (_, grid) in channels {
        visit_grid_params(grid, visit);
    }
}

fn visit_bindings_params<S>(bindings: &[Binding<S>], visit: &mut impl FnMut(usize)) {
    for b in bindings {
        visit(b.parameter);
        for lim in &b.limits {
            visit(lim.parameter);
        }
    }
}

fn visit_deformer_params(d: &Deformer, visit: &mut impl FnMut(usize)) {
    visit_channels_params(&d.channels, visit);
    match &d.kind {
        DeformerKind::Warp { lattice, shapes, .. } => {
            if let Some(g) = lattice {
                visit_grid_params(g, visit);
            }
            visit_bindings_params(shapes, visit);
        }
        DeformerKind::Rotation { pivot, shapes, .. } => {
            if let Some(g) = pivot {
                visit_grid_params(g, visit);
            }
            visit_bindings_params(shapes, visit);
        }
    }
}

impl EvalPlan {
    pub(crate) fn build(rig: &Rig) -> EvalPlan {
        let param_count = rig.parameters.len();
        let deformer_count = rig.deformers.len();
        let bone_count = rig.bones.len();
        let total_transforms = deformer_count + bone_count;
        let mesh_count = rig.meshes.len();

        let defaults: Vec<f32> = rig.parameters.iter().map(|p| p.normalize(p.default)).collect();

        // Precompute static bind-pose inverse matrices once per rig when native bones exist.
        let bone_inv_binds = if bone_count > 0 {
            let mut bind_transforms = Vec::with_capacity(total_transforms);
            for _ in 0..total_transforms {
                bind_transforms.push(Transform::Rotation {
                    origin: [0.0, 0.0],
                    angle: 0.0,
                    scale: 1.0,
                    flip_x: false,
                    flip_y: false,
                });
            }
            let mut cells = Vec::new();
            let mut scratch_base = Vec::new();
            let mut bind_active = vec![true; total_transforms];
            let iter_order = |idx: usize| -> usize {
                if rig.transform_order.len() == total_transforms {
                    rig.transform_order[idx]
                } else {
                    idx
                }
            };
            for step in 0..total_transforms {
                let idx = iter_order(step);
                if idx < deformer_count {
                    let d = &rig.deformers[idx];
                    let safe_parent = d.parent.filter(|&p| p < total_transforms);
                    let (parent_t, slot) = split_parent_child(&mut bind_transforms, safe_parent, idx);
                    deformer_frame_in_place(d, parent_t, &defaults, &defaults, &mut cells, &mut scratch_base, None, slot);
                    let geom_in_range = match &d.kind {
                        DeformerKind::Warp { lattice, .. } => lattice.as_ref().map_or(true, |g| grid_in_range(g, &defaults)),
                        DeformerKind::Rotation { pivot, .. } => pivot.as_ref().map_or(true, |g| grid_in_range(g, &defaults)),
                    };
                    let parent_active = safe_parent.map_or(true, |p| bind_active[p]);
                    bind_active[idx] = parent_active && geom_in_range;
                } else if idx < total_transforms {
                    let b = &rig.bones[idx - deformer_count];
                    let safe_parent = b.parent.filter(|&p| p < total_transforms);
                    let parent_t = safe_parent.map(|p| &bind_transforms[p]);
                    bind_transforms[idx] = bone_frame(b, parent_t, &defaults, &defaults, &mut cells);
                    let geom_in_range = b.pivot.as_ref().map_or(true, |g| grid_in_range(g, &defaults));
                    let parent_active = safe_parent.map_or(true, |p| bind_active[p]);
                    bind_active[idx] = b.enabled && parent_active && geom_in_range;
                }
            }
            (0..bone_count)
                .map(|bi| {
                    if bind_active[deformer_count + bi] {
                        InverseBind::from_bind_transform(&bind_transforms[deformer_count + bi])
                    } else {
                        InverseBind::INVALID
                    }
                })
                .collect()
        } else {
            Vec::new()
        };

        let mut p_transforms: Vec<Vec<u32>> = vec![Vec::new(); param_count];
        let mut p_meshes: Vec<Vec<u32>> = vec![Vec::new(); param_count];
        let mut p_parts: Vec<Vec<u32>> = vec![Vec::new(); param_count];
        let mut param_affects_composite = vec![false; param_count];
        let mut t_meshes: Vec<Vec<u32>> = vec![Vec::new(); total_transforms];
        let mut m_slices: Vec<Vec<u32>> = vec![Vec::new(); mesh_count];

        // 1. Deformer & Bone parameter dependencies.
        for (i, d) in rig.deformers.iter().enumerate() {
            visit_deformer_params(d, &mut |p| {
                if p < param_count {
                    p_transforms[p].push(i as u32);
                }
            });
        }
        for (bi, b) in rig.bones.iter().enumerate() {
            let idx = (deformer_count + bi) as u32;
            if let Some(g) = &b.pivot {
                visit_grid_params(g, &mut |p| {
                    if p < param_count {
                        p_transforms[p].push(idx);
                    }
                });
            }
            visit_bindings_params(&b.shapes, &mut |p| {
                if p < param_count {
                    p_transforms[p].push(idx);
                }
            });
        }
        for arc in &rig.extensions.arcs {
            if arc.deformer < deformer_count && arc.parameter < param_count {
                p_transforms[arc.parameter].push(arc.deformer as u32);
            }
        }

        // 2. Mesh parameter, transform, influence, and slice dependencies.
        for (m, mesh) in rig.meshes.iter().enumerate() {
            let m_u32 = m as u32;
            visit_channels_params(&mesh.channels, &mut |p| {
                if p < param_count {
                    p_meshes[p].push(m_u32);
                }
            });
            if let Some(host) = mesh.slice_of {
                visit_bindings_params(&mesh.slice_shapes, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
                if host < mesh_count {
                    m_slices[host].push(m_u32);
                    if let Some(hp) = rig.meshes[host].parent {
                        if hp < total_transforms {
                            t_meshes[hp].push(m_u32);
                        }
                    }
                }
                continue;
            }
            if let Some(g) = &mesh.offsets {
                visit_grid_params(g, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
            }
            visit_bindings_params(&mesh.shapes, &mut |p| {
                if p < param_count {
                    p_meshes[p].push(m_u32);
                }
            });
            if let Some(parent) = mesh.parent {
                if parent < total_transforms {
                    t_meshes[parent].push(m_u32);
                }
            }
            for inf in &mesh.influences {
                for track in &inf.intensity_channels {
                    visit_grid_params(track, &mut |p| {
                        if p < param_count {
                            p_meshes[p].push(m_u32);
                        }
                    });
                }
                for m_mod in &inf.intensity_modulators {
                    if let Some(g) = &m_mod.track {
                        visit_grid_params(g, &mut |p| {
                            if p < param_count {
                                p_meshes[p].push(m_u32);
                            }
                        });
                    }
                    visit_bindings_params(&m_mod.shapes, &mut |p| {
                        if p < param_count {
                            p_meshes[p].push(m_u32);
                        }
                    });
                }
                if let Some(g) = &inf.local_offsets {
                    visit_grid_params(g, &mut |p| {
                        if p < param_count {
                            p_meshes[p].push(m_u32);
                        }
                    });
                }
                visit_bindings_params(&inf.local_shapes, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
                match inf.source {
                    InfluenceSource::Bone(bi) => {
                        let t_idx = deformer_count + bi;
                        if t_idx < total_transforms {
                            t_meshes[t_idx].push(m_u32);
                        }
                    }
                    InfluenceSource::DeformerChain(Some(t_idx)) => {
                        if t_idx < total_transforms {
                            t_meshes[t_idx].push(m_u32);
                        }
                    }
                    InfluenceSource::DeformerChain(None) => {}
                }
            }
        }

        // 3. Advanced extensions (SKIN axes/bones/virtual_bones, SIM statics & target meshes).
        let total_with_vb = rig.deformer_count_with_bones();
        let mut vb_stack = Vec::new();
        let mut vb_seen = Vec::new();
        for skin in &rig.extensions.skins {
            let m = skin.mesh;
            if m >= mesh_count {
                continue;
            }
            let m_u32 = m as u32;
            for &(p, _) in &skin.axes {
                if p < param_count {
                    p_meshes[p].push(m_u32);
                }
            }
            vb_stack.clear();
            vb_stack.extend_from_slice(&skin.bones);
            if let Some(home) = rig.meshes[m].parent {
                vb_stack.push(home);
            }
            vb_seen.clear();
            vb_seen.resize(total_with_vb, false);
            while let Some(d_idx) = vb_stack.pop() {
                if d_idx >= total_with_vb || vb_seen[d_idx] {
                    continue;
                }
                vb_seen[d_idx] = true;
                let d = rig.deformer_or_bone(d_idx);
                visit_deformer_params(d, &mut |p| {
                    if p < param_count {
                        p_meshes[p].push(m_u32);
                    }
                });
                for arc in &rig.extensions.arcs {
                    if arc.deformer == d_idx && arc.parameter < param_count {
                        p_meshes[arc.parameter].push(m_u32);
                    }
                }
                if let Some(parent) = d.parent {
                    vb_stack.push(parent);
                }
            }
        }

        let mut sim_target_meshes = Vec::new();
        for sim in &rig.extensions.simulations {
            for &(target_mesh, _) in &sim.targets {
                let host = rig.host_mesh_index(target_mesh);
                if host < mesh_count {
                    sim_target_meshes.push(host as u32);
                }
            }
            for (param, _, offsets) in &sim.statics {
                if *param < param_count {
                    for &(m, _) in offsets {
                        if m < mesh_count {
                            p_meshes[*param].push(m as u32);
                        }
                    }
                }
            }
        }
        sim_target_meshes.sort_unstable();
        sim_target_meshes.dedup();

        // 4. Part & isolated RenderGroup composite parameter dependencies + part hierarchy tables.
        let part_count = rig.parts.len();
        let has_part_channels = rig.parts.iter().any(|p| !p.channels.is_empty());
        let mut part_parent: Vec<Option<usize>> = Vec::new();
        let mut part_topo: Vec<usize> = Vec::new();
        let mut mesh_part: Vec<Option<usize>> = Vec::new();
        if has_part_channels {
            part_parent.resize(part_count, None);
            mesh_part.resize(mesh_count, None);
            for (pt, part) in rig.parts.iter().enumerate() {
                for child in &part.children {
                    match *child {
                        Child::Part(sub) if sub < part_count && sub != pt => {
                            if part_parent[sub].is_none() {
                                part_parent[sub] = Some(pt);
                            }
                        }
                        Child::Mesh(m) if m < mesh_count => {
                            if mesh_part[m].is_none() {
                                mesh_part[m] = Some(pt);
                            }
                        }
                        _ => {}
                    }
                }
            }
            // Topological parent-before-child order for parts (cycle-safe).
            let mut visited = vec![0u8; part_count];
            part_topo.reserve(part_count);
            fn topo_visit(
                p: usize,
                part_parent: &[Option<usize>],
                visited: &mut [u8],
                out: &mut Vec<usize>,
            ) {
                if visited[p] != 0 {
                    return;
                }
                visited[p] = 1;
                if let Some(par) = part_parent[p] {
                    topo_visit(par, part_parent, visited, out);
                }
                visited[p] = 2;
                out.push(p);
            }
            for p in 0..part_count {
                topo_visit(p, &part_parent, &mut visited, &mut part_topo);
            }
        }
        let mut part_deformers: Vec<Vec<u32>> = Vec::new();
        if has_part_channels {
            part_deformers.resize_with(part_count, Vec::new);
            for (di, d) in rig.deformers.iter().enumerate() {
                if let Some(p) = d.part {
                    if p < part_count {
                        part_deformers[p].push(di as u32);
                    }
                }
            }
            for (bi, b) in rig.bones.iter().enumerate() {
                if let Some(p) = b.part {
                    if p < part_count {
                        part_deformers[p].push((deformer_count + bi) as u32);
                    }
                }
            }
        }
        let mut desc_meshes = Vec::new();
        let mut desc_transforms = Vec::new();
        let mut desc_stack = Vec::new();
        let mut desc_seen = Vec::new();
        for (pt, part) in rig.parts.iter().enumerate() {
            let pt_u32 = pt as u32;
            if !part.channels.is_empty() {
                desc_meshes.clear();
                desc_transforms.clear();
                desc_stack.clear();
                desc_seen.clear();
                desc_seen.resize(part_count, false);
                desc_stack.push(pt);
                while let Some(cur) = desc_stack.pop() {
                    if cur >= part_count || std::mem::replace(&mut desc_seen[cur], true) {
                        continue;
                    }
                    desc_transforms.extend_from_slice(&part_deformers[cur]);
                    for child in &rig.parts[cur].children {
                        match *child {
                            Child::Mesh(m) if m < mesh_count => desc_meshes.push(m as u32),
                            Child::Part(sub) if sub < part_count => desc_stack.push(sub),
                            _ => {}
                        }
                    }
                }
                visit_channels_params(&part.channels, &mut |p| {
                    if p < param_count {
                        p_parts[p].push(pt_u32);
                        p_meshes[p].extend_from_slice(&desc_meshes);
                        p_transforms[p].extend_from_slice(&desc_transforms);
                    }
                });
            }
            visit_bindings_params(&part.shapes, &mut |p| {
                if p < param_count {
                    p_parts[p].push(pt_u32);
                }
            });
        }
        fn collect_composite_deps(
            g: &RenderGroup,
            parts: &[Part],
            param_affects_composite: &mut [bool],
        ) {
            if let (Some(pt), Some(_)) = (g.part, &g.composite) {
                visit_channels_params(&g.channels, &mut |p| {
                    if let Some(slot) = param_affects_composite.get_mut(p) {
                        *slot = true;
                    }
                });
                if let Some(part) = parts.get(pt) {
                    visit_bindings_params(&part.shapes, &mut |p| {
                        if let Some(slot) = param_affects_composite.get_mut(p) {
                            *slot = true;
                        }
                    });
                }
            }
            for child in &g.children {
                if let RenderNode::Group(cg) = child {
                    collect_composite_deps(cg, parts, param_affects_composite);
                }
            }
        }
        collect_composite_deps(&rig.render, &rig.parts, &mut param_affects_composite);

        let (param_transforms_offsets, param_transforms) = flatten_csr(p_transforms);
        let (param_meshes_offsets, param_meshes) = flatten_csr(p_meshes);
        let (param_parts_offsets, param_parts) = flatten_csr(p_parts);
        let (transform_meshes_offsets, transform_meshes) = flatten_csr(t_meshes);
        let (mesh_slices_offsets, mesh_slices) = flatten_csr(m_slices);

        EvalPlan {
            defaults,
            bone_inv_binds,
            param_transforms_offsets,
            param_transforms,
            param_meshes_offsets,
            param_meshes,
            param_parts_offsets,
            param_parts,
            param_affects_composite,
            transform_meshes_offsets,
            transform_meshes,
            mesh_slices_offsets,
            mesh_slices,
            sim_target_meshes,
            has_part_channels,
            part_parent,
            part_topo,
            mesh_part,
        }
    }

    #[inline]
    pub(super) fn param_transforms(&self, p: usize) -> &[u32] {
        let s = self.param_transforms_offsets[p] as usize;
        let e = self.param_transforms_offsets[p + 1] as usize;
        &self.param_transforms[s..e]
    }

    #[inline]
    pub(super) fn param_meshes(&self, p: usize) -> &[u32] {
        let s = self.param_meshes_offsets[p] as usize;
        let e = self.param_meshes_offsets[p + 1] as usize;
        &self.param_meshes[s..e]
    }

    #[inline]
    pub(super) fn param_parts(&self, p: usize) -> &[u32] {
        let s = self.param_parts_offsets[p] as usize;
        let e = self.param_parts_offsets[p + 1] as usize;
        &self.param_parts[s..e]
    }

    #[inline]
    pub(super) fn transform_meshes(&self, t: usize) -> &[u32] {
        let s = self.transform_meshes_offsets[t] as usize;
        let e = self.transform_meshes_offsets[t + 1] as usize;
        &self.transform_meshes[s..e]
    }

    #[inline]
    pub(super) fn mesh_slices(&self, m: usize) -> &[u32] {
        let s = self.mesh_slices_offsets[m] as usize;
        let e = self.mesh_slices_offsets[m + 1] as usize;
        &self.mesh_slices[s..e]
    }
}
