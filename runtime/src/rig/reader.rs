//! Binary reader primitives and version 1/2 record decoders for `.p2lrt` files.

use super::model::CHANNELS;
use super::*;
use crate::container;
use crate::expression::{Blend, Expression};
use crate::pose::PoseGroup;
use crate::sim::Simulation;

pub(super) struct Reader<'a> {
    pub(super) bytes: &'a [u8],
    pub(super) at: usize,
    // Counts of what references may point at, checked as they are read.
    pub(super) parameters: usize,
    pub(super) deformers: usize,
    pub(super) parts: usize,
    pub(super) meshes: usize,
    /// Version 2's string table: strings are indices into it and arrays carry a codec. `None` reads version 1.
    strings: Option<&'a [String]>,
}

/// Array codecs of version 2.
const F32: u8 = 0;
const F16: u8 = 1;
const UNORM16: u8 = 2;
const U16: u8 = 16;
const U32: u8 = 17;
const U8: u8 = 32;

impl<'a> Reader<'a> {
    pub(super) fn new(bytes: &'a [u8], strings: Option<&'a [String]>) -> Self {
        Reader { bytes, at: 0, parameters: 0, deformers: 0, parts: 0, meshes: 0, strings }
    }
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        if self.bytes.len() - self.at < n {
            return err(format!("Truncated rig at byte {}", self.at));
        }
        let slice = &self.bytes[self.at..self.at + n];
        self.at += n;
        Ok(slice)
    }
    pub(super) fn u8(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }
    fn u16(&mut self) -> Result<u16> {
        Ok(u16::from_le_bytes(self.take(2)?.try_into().unwrap()))
    }
    pub(super) fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }
    fn i32(&mut self) -> Result<i32> {
        Ok(i32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }
    pub(super) fn f32(&mut self) -> Result<f32> {
        let v = f32::from_le_bytes(self.take(4)?.try_into().unwrap());
        if !v.is_finite() {
            return err("Non-finite value in the rig");
        }
        Ok(v)
    }
    pub(super) fn bool(&mut self) -> Result<bool> {
        Ok(self.u8()? != 0)
    }
    fn rgb(&mut self) -> Result<Rgb> {
        Ok([self.f32()?, self.f32()?, self.f32()?])
    }
    /// A count of items each at least [min_size] bytes, bounded by what remains.
    pub(super) fn count(&mut self, min_size: usize) -> Result<usize> {
        let n = self.u32()? as usize;
        if n.saturating_mul(min_size.max(1)) > self.bytes.len() - self.at {
            return err(format!("Count {} exceeds the rig at byte {}", n, self.at));
        }
        Ok(n)
    }
    pub(super) fn str(&mut self) -> Result<String> {
        if let Some(strings) = self.strings {
            let i = self.u32()?;
            if i == u32::MAX {
                return Ok(String::new());
            }
            return strings.get(i as usize).cloned().ok_or(Error(format!("Invalid string reference {}", i)));
        }
        let n = self.count(1)?;
        String::from_utf8(self.take(n)?.to_vec()).map_err(|_| Error("Invalid UTF-8 in the rig".into()))
    }
    /// A version 2 array header, after zero padding to a four-byte boundary: its codec and length.
    fn array(&mut self, codecs: &[u8]) -> Result<(u8, usize)> {
        while self.at % 4 != 0 {
            if self.u8()? != 0 {
                return err("Non-zero padding before an array");
            }
        }
        let codec = self.u8()?;
        self.take(3)?;
        if !codecs.contains(&codec) {
            return err(format!("Array codec {} is not allowed here", codec));
        }
        let size = match codec {
            F32 | U32 => 4,
            F16 | UNORM16 | U16 => 2,
            _ => 1,
        };
        Ok((codec, self.count(size)?))
    }
    pub(super) fn floats(&mut self) -> Result<Vec<f32>> {
        if self.strings.is_none() {
            let n = self.count(4)?;
            return (0..n).map(|_| self.f32()).collect();
        }
        let (codec, n) = self.array(&[F32, F16, UNORM16])?;
        (0..n)
            .map(|_| match codec {
                F32 => self.f32(),
                F16 => Some(container::f16_to_f32(self.u16()?)).filter(|v| v.is_finite()).ok_or(Error("Non-finite value in the rig".into())),
                _ => Ok(self.u16()? as f32 / 65535.0),
            })
            .collect()
    }
    fn indices(&mut self) -> Result<Vec<u32>> {
        if self.strings.is_none() {
            let n = self.count(4)?;
            return (0..n).map(|_| self.u32()).collect();
        }
        let (codec, n) = self.array(&[U16, U32])?;
        (0..n).map(|_| if codec == U16 { self.u16().map(u32::from) } else { self.u32() }).collect()
    }
    fn bytes_field(&mut self) -> Result<Vec<u8>> {
        let n = if self.strings.is_none() { self.count(1)? } else { self.array(&[U8])?.1 };
        Ok(self.take(n)?.to_vec())
    }
    /// The end of a version 2 chunk, which its records must fill exactly.
    pub(super) fn end(&self, tag: &str) -> Result<()> {
        if self.at != self.bytes.len() {
            return err(format!("Chunk {} has {} bytes its records do not cover", tag, self.bytes.len() - self.at));
        }
        Ok(())
    }
    pub(super) fn index(&mut self, limit: usize, what: &str) -> Result<usize> {
        let i = self.u32()? as usize;
        if i >= limit {
            return err(format!("Invalid {} reference {}", what, i));
        }
        Ok(i)
    }
    pub(super) fn optional(&mut self, limit: usize, what: &str) -> Result<Option<usize>> {
        let i = self.i32()?;
        if i < 0 {
            return Ok(None);
        }
        if i as usize >= limit {
            return err(format!("Invalid {} reference {}", what, i));
        }
        Ok(Some(i as usize))
    }
    fn parameter(&mut self) -> Result<usize> {
        self.index(self.parameters, "parameter")
    }

    pub(super) fn rig(&mut self) -> Result<Rig> {
        if self.take(8)? != b"P2LRT\0\0\0" {
            return err("Not a .p2lrt rig");
        }
        let version = self.u32()?;
        if version != 1 {
            return err(format!("Unsupported .p2lrt version {}", version));
        }
        let canvas = self.canvas()?;
        let parameters = self.parameters()?;
        self.parameters = parameters.len();

        // Sections refer forward (deformers to parts, parts to meshes), so their counts come from a first
        // pass that only skips; reading twice keeps the format free of an index table.
        let start = self.at;
        let deformer_count = self.count(1)?;
        self.deformers = deformer_count;
        self.parts = usize::MAX;
        self.meshes = usize::MAX;
        for _ in 0..deformer_count {
            self.deformer()?;
        }
        let part_count = self.count(1)?;
        for _ in 0..part_count {
            self.part()?;
        }
        let mesh_count = self.count(1)?;
        self.at = start;
        self.parts = part_count;
        self.meshes = mesh_count;

        self.count(1)?;
        let deformers = self.deformers(deformer_count)?;
        self.count(1)?;
        let parts = (0..part_count).map(|_| self.part()).collect::<Result<Vec<_>>>()?;
        self.count(1)?;
        let meshes = (0..mesh_count).map(|_| self.mesh()).collect::<Result<Vec<_>>>()?;
        let glues = self.glues()?;
        let render = self.group(0)?;
        let n = self.count(12)?;
        let mut textures = Vec::with_capacity(n);
        for _ in 0..n {
            textures.push(Texture { width: self.u32()?, height: self.u32()?, kind: TextureKind::Png, data: self.bytes_field()?, uri: String::new() });
        }
        let (physics_fps, physics_gravity, physics_wind, physics) = self.physics(1)?;
        let clips = self.clips()?;
        let roles = self.roles()?;
        if self.at != self.bytes.len() {
            return err("Trailing bytes after the rig");
        }
        let transform_order = (0..deformers.len()).collect();
        Ok(Rig {
            canvas, parameters, deformers, bones: vec![], parts, meshes, surface_slices: vec![], glues, render, textures,
            physics_fps, physics_gravity, physics_wind, physics, clips, roles, gui: None, meta: vec![],
            extensions: Extensions::default(), expressions: vec![], hit_areas: vec![], user_data: vec![], poses: vec![], pose_fade_in: 0.0,
            transform_order,
        })
    }

    pub(super) fn canvas(&mut self) -> Result<Canvas> {
        Ok(Canvas {
            width: self.f32()?,
            height: self.f32()?,
            origin_x: self.f32()?,
            origin_y: self.f32()?,
            pixels_per_unit: Some(self.f32()?).filter(|v| *v >= 0.0),
        })
    }

    pub(super) fn parameters(&mut self) -> Result<Vec<Parameter>> {
        let n = self.count(if self.strings.is_some() { 21 } else { 25 })?;
        let mut parameters = Vec::with_capacity(n);
        for _ in 0..n {
            let id = self.str()?;
            let name = self.str()?;
            let (min, max, default) = (self.f32()?, self.f32()?, self.f32()?);
            let flags = self.u8()?;
            parameters.push(Parameter { id, name, min, max, default, blend: flags & 1 != 0, repeat: flags & 2 != 0 });
        }
        Ok(parameters)
    }

    /// Deformers, each deformer parent before its children (bone parents are validated by topological sort).
    pub(super) fn deformers(&mut self, count: usize) -> Result<Vec<Deformer>> {
        let mut deformers: Vec<Deformer> = Vec::with_capacity(count);
        for i in 0..count {
            let d = self.deformer()?;
            if let Some(parent) = d.parent {
                if parent >= i && parent < count {
                    return err("A deformer's parent must come before it");
                }
            }
            deformers.push(d);
        }
        Ok(deformers)
    }

    pub(super) fn native_bones(&mut self) -> Result<Vec<Bone>> {
        let n = self.count(20)?;
        let mut bones = Vec::with_capacity(n);
        for _ in 0..n {
            let id = self.str()?;
            let name = self.str()?;
            let parent = self.optional(self.deformers, "deformer/bone")?;
            let part = self.optional(self.parts, "part")?;
            let flags = self.u8()?;
            let (rest_x, rest_y, rest_angle, length) = (self.f32()?, self.f32()?, self.f32()?, self.f32()?);
            let pivot = self.grid(|r| Ok(Pivot { x: r.f32()?, y: r.f32()?, angle: r.f32()?, scale: r.f32()? }))?;
            let shapes = self.bindings(|r| {
                Ok(PivotShape {
                    pivot: Pivot { x: r.f32()?, y: r.f32()?, angle: r.f32()?, scale: r.f32()? },
                    flip_x: r.bool()?,
                    flip_y: r.bool()?,
                    opacity: r.f32()?,
                    multiply: r.rgb()?,
                    screen: r.rgb()?,
                })
            })?;
            bones.push(Bone {
                id,
                name,
                parent,
                part,
                visible: flags & 1 != 0,
                enabled: flags & 2 != 0,
                flip_x: flags & 4 != 0,
                flip_y: flags & 8 != 0,
                rest_x,
                rest_y,
                rest_angle,
                length,
                pivot,
                shapes,
            });
        }
        Ok(bones)
    }

    pub(super) fn influences(&mut self, host_mesh_count: usize, bone_count: usize, meshes: &mut [Mesh]) -> Result<()> {
        let n = self.count(12)?;
        for _ in 0..n {
            let mesh_idx = self.index(host_mesh_count, "mesh")?;
            let source_kind = self.u8()?;
            let source_index = self.i32()?;
            let source = match source_kind {
                0 => {
                    if source_index < 0 || (source_index as usize) >= bone_count {
                        return err(format!("Invalid influence bone reference {}", source_index));
                    }
                    InfluenceSource::Bone(source_index as usize)
                }
                1 => {
                    if source_index < 0 {
                        InfluenceSource::DeformerChain(None)
                    } else if (source_index as usize) < self.deformers {
                        InfluenceSource::DeformerChain(Some(source_index as usize))
                    } else {
                        return err(format!("Invalid influence deformer reference {}", source_index));
                    }
                }
                _ => return err(format!("Unknown influence source kind {}", source_kind)),
            };
            let blend_mode = match self.u8()? {
                0 => InfluenceBlendMode::WeightedSum,
                1 => InfluenceBlendMode::SkinLbs,
                2 => InfluenceBlendMode::SkinDqs,
                m => return err(format!("Unknown influence blend mode {}", m)),
            };
            let flags = self.u8()?;
            let intensity = self.f32()?;
            let weights = self.floats()?;
            let vertex_indices = if flags & 1 != 0 { self.indices()? } else { Vec::new() };
            let ch_count = self.u16()? as usize;
            let mut intensity_channels = Vec::with_capacity(ch_count);
            for _ in 0..ch_count {
                if let Some(g) = self.grid(|r| r.f32())? {
                    intensity_channels.push(g);
                }
            }
            let source_rest_positions = if flags & 2 != 0 { Some(self.floats()?) } else { None };
            let local_offsets = if flags & 4 != 0 { self.grid(|r| r.floats())? } else { None };
            let local_shapes = if flags & 8 != 0 {
                self.bindings(|r| Ok(MeshShape { deltas: r.floats()?, draw_order: r.f32()?, opacity: r.f32()?, multiply: r.rgb()?, screen: r.rgb()? }))?
            } else {
                Vec::new()
            };
            let intensity_modulators = if flags & 16 != 0 {
                let mod_count = self.u16()? as usize;
                let mut mods = Vec::with_capacity(mod_count);
                for _ in 0..mod_count {
                    let base = self.f32()?;
                    let track = self.grid(|r| r.f32())?;
                    let shapes = self.bindings(|r| r.f32())?;
                    mods.push(IntensityModulator { base, track, shapes });
                }
                mods
            } else {
                Vec::new()
            };
            meshes[mesh_idx].influences.push(DeformInfluence {
                source,
                blend_mode,
                intensity,
                weights,
                vertex_indices,
                intensity_channels,
                intensity_modulators,
                source_rest_positions,
                local_offsets,
                local_shapes,
            });
        }
        Ok(())
    }

    pub(super) fn surface_slices(&mut self, host_mesh_count: usize) -> Result<Vec<SurfaceSlice>> {
        let n = self.count(20)?;
        let mut slices = Vec::with_capacity(n);
        for _ in 0..n {
            let id = self.str()?;
            let name = self.str()?;
            let mesh = self.index(host_mesh_count, "slice host mesh")?;
            let (blend, alpha_blend) = (self.u8()?, self.u8()?);
            let mask_count = self.count(4)?;
            let masked_by = (0..mask_count).map(|_| self.index(self.meshes, "mesh")).collect::<Result<Vec<_>>>()?;
            let flags = self.u8()?;
            let page = self.i32()?;
            let indices = self.indices()?;
            if indices.len() % 3 != 0 {
                return err(format!("Surface slice {} has invalid triangle index count", id));
            }
            let uvs = if flags & 8 != 0 { Some(self.floats()?) } else { None };
            let channels = self.channels()?;
            let (draw_order, opacity, multiply, screen) = (self.f32()?, self.f32()?, self.rgb()?, self.rgb()?);
            let shapes = self.bindings(|r| Ok(PartShape { draw_order: r.f32()?, opacity: r.f32()?, multiply: r.rgb()?, screen: r.rgb()? }))?;
            slices.push(SurfaceSlice {
                id,
                name,
                mesh,
                blend,
                alpha_blend,
                masked_by,
                invert_mask: flags & 1 != 0,
                culling: flags & 2 != 0,
                visible: flags & 4 != 0,
                page,
                indices,
                uvs,
                channels,
                draw_order,
                opacity,
                multiply,
                screen,
                shapes,
            });
        }
        Ok(slices)
    }

    pub(super) fn glues(&mut self) -> Result<Vec<Glue>> {
        let n = self.count(1)?;
        (0..n).map(|_| self.glue()).collect()
    }

    pub(super) fn physics(&mut self, version: u16) -> Result<(f32, [f32; 2], [f32; 2], Vec<PhysicsGroup>)> {
        let fps = self.f32()?;
        let (gravity, wind) = if version >= 3 {
            ([self.f32()?, self.f32()?], [self.f32()?, self.f32()?])
        } else {
            ([0.0, -1.0], [0.0, 0.0])
        };
        let n = self.count(1)?;
        Ok((fps, gravity, wind, (0..n).map(|_| self.physics_group()).collect::<Result<Vec<_>>>()?))
    }

    pub(super) fn clips(&mut self) -> Result<Vec<Clip>> {
        let n = self.count(1)?;
        (0..n).map(|_| self.clip()).collect()
    }

    pub(super) fn roles(&mut self) -> Result<Vec<Role>> {
        let n = self.count(8)?;
        let mut roles = Vec::with_capacity(n);
        for _ in 0..n {
            let role = self.str()?;
            let count = self.count(4)?;
            let parameters = (0..count).map(|_| self.parameter()).collect::<Result<Vec<_>>>()?;
            roles.push(Role { role, parameters });
        }
        Ok(roles)
    }

    /// Version 2 texture pages: a kind, the size, then the bytes or a file name.
    pub(super) fn textures(&mut self) -> Result<Vec<Texture>> {
        let n = self.count(13)?;
        let mut textures = Vec::with_capacity(n);
        for _ in 0..n {
            let kind = match self.u8()? {
                0 => TextureKind::Png,
                1 => TextureKind::Ktx2,
                2 => TextureKind::External,
                k => return err(format!("Unknown texture kind {}", k)),
            };
            let (width, height) = (self.u32()?, self.u32()?);
            let (data, uri) = if kind == TextureKind::External { (vec![], self.str()?) } else { (self.bytes_field()?, String::new()) };
            textures.push(Texture { width, height, kind, data, uri });
        }
        Ok(textures)
    }

    pub(super) fn gui(&mut self) -> Result<Gui> {
        let n = self.count(12)?;
        let mut snaps = Vec::with_capacity(n);
        for _ in 0..n {
            let parameter = self.parameter()?;
            let keys = self.floats()?;
            if keys.windows(2).any(|w| w[1] < w[0]) {
                return err("Snap values must ascend");
            }
            snaps.push((parameter, keys));
        }
        let n = self.count(8)?;
        let joysticks = (0..n).map(|_| Ok((self.parameter()?, self.parameter()?))).collect::<Result<Vec<_>>>()?;
        let n = self.count(28)?;
        let mut nodes = Vec::with_capacity(n);
        for _ in 0..n {
            let (kind, open, label, _) = (self.u8()?, self.u8()?, self.u8()?, self.u8()?);
            let parameter = self.optional(self.parameters, "parameter")?;
            let (id, name, preset, argb, children) = (self.str()?, self.str()?, self.str()?, self.u32()?, self.u32()? as usize);
            let label = match label {
                0 => GuiLabel::None,
                1 => GuiLabel::Preset(preset),
                2 => GuiLabel::Custom(argb),
                _ => return err("Unknown parameter group label"),
            };
            match kind {
                0 if parameter.is_some() && children == 0 => {}
                1 if parameter.is_none() => {}
                _ => return err("Invalid parameter tree node"),
            }
            nodes.push(GuiNode { parameter, id, name, open: open != 0, label, children });
        }
        // Each node's children follow it; together they must cover the list exactly.
        fn subtree(nodes: &[GuiNode], at: usize, depth: usize) -> Result<usize> {
            if depth > 256 {
                return err("Parameter tree too deep");
            }
            let mut next = at + 1;
            for _ in 0..nodes[at].children {
                if next >= nodes.len() {
                    return err("A parameter group has missing children");
                }
                next = subtree(nodes, next, depth + 1)?;
            }
            Ok(next)
        }
        let mut at = 0;
        while at < nodes.len() {
            at = subtree(&nodes, at, 0)?;
        }
        Ok(Gui { snaps, joysticks, nodes })
    }

    fn extension_header(&mut self) -> Result<ExtensionHeader> {
        let (feature, hooks) = (self.u16()?, self.u16()?);
        let n = self.count(4)?;
        let parameters = (0..n).map(|_| self.parameter()).collect::<Result<Vec<_>>>()?;
        let n = self.count(4)?;
        let physics_groups = (0..n).map(|_| self.u32().map(|v| v as usize)).collect::<Result<Vec<_>>>()?;
        let n = self.count(4)?;
        let deformers = (0..n).map(|_| self.index(self.deformers, "deformer")).collect::<Result<Vec<_>>>()?;
        let n = self.count(12)?;
        let mut meshes = Vec::with_capacity(n);
        for _ in 0..n {
            let mesh = self.index(self.meshes, "mesh")?;
            let count = self.count(4)?;
            let axes = (0..count).map(|_| self.parameter()).collect::<Result<Vec<_>>>()?;
            let count = self.count(4)?;
            let bindings = (0..count).map(|_| self.u32().map(|v| v as usize)).collect::<Result<Vec<_>>>()?;
            meshes.push(MeshOverride { mesh, axes, bindings });
        }
        let n = self.count(4)?;
        let depends_on = (0..n).map(|_| Ok(String::from_utf8_lossy(self.take(4)?).into_owned())).collect::<Result<Vec<_>>>()?;
        Ok(ExtensionHeader { feature, hooks, parameters, physics_groups, deformers, meshes, depends_on })
    }

    /// BONE: the header, the virtual bones, the attachable bones, then the arcs.
    pub(super) fn bones(&mut self, ext: &mut Extensions) -> Result<()> {
        ext.bone_header = Some(self.extension_header()?);
        let rig_deformers = self.deformers;
        let n = self.count(1)?;
        for i in 0..n {
            // A virtual bone's parent may be any rig deformer or an earlier virtual bone.
            self.deformers = rig_deformers + i;
            let bone = self.deformer()?;
            if !matches!(bone.kind, DeformerKind::Rotation { .. }) {
                return err("A virtual bone must be a rotation");
            }
            ext.virtual_bones.push(bone);
        }
        self.deformers = rig_deformers + n;
        let n = self.count(8)?;
        for _ in 0..n {
            let d = self.index(self.deformers, "deformer")?;
            ext.bones.push((d, self.str()?));
        }
        let n = self.count(16)?;
        for _ in 0..n {
            let (deformer, parameter) = (self.index(self.deformers, "deformer")?, self.parameter()?);
            ext.arcs.push(Arc { deformer, parameter, center: [self.f32()?, self.f32()?] });
        }
        Ok(())
    }

    /// SKIN: the header, then per mesh its axes, bones and optional weights.
    pub(super) fn skins(&mut self, ext: &mut Extensions) -> Result<()> {
        ext.skin_header = Some(self.extension_header()?);
        let n = self.count(16)?;
        for _ in 0..n {
            let mesh = self.index(self.meshes, "mesh")?;
            let count = self.count(8)?;
            let mut axes = Vec::with_capacity(count);
            for _ in 0..count {
                let parameter = self.parameter()?;
                let keys = self.floats()?;
                if keys.is_empty() || keys.windows(2).any(|w| w[1] < w[0]) {
                    return err("Skin axis keys must ascend");
                }
                axes.push((parameter, keys));
            }
            let count = self.count(4)?;
            let bones = (0..count).map(|_| self.index(self.deformers, "deformer")).collect::<Result<Vec<_>>>()?;
            let (from, to, weight) = (self.indices()?, self.indices()?, self.floats()?);
            if from.len() != to.len() || from.len() != weight.len() || from.iter().chain(&to).any(|b| *b as usize >= bones.len()) {
                return err("Invalid skin weights");
            }
            ext.skins.push(Skin { mesh, axes, bones, from, to, weight });
        }
        Ok(())
    }

    /// COLL: the header, then the colliders.
    pub(super) fn colliders(&mut self, ext: &mut Extensions, version: u16) -> Result<()> {
        ext.collider_header = Some(self.extension_header()?);
        let n = self.count(45)?;
        for _ in 0..n {
            let id = self.str()?;
            let capsule = self.bool()?;
            let deformer = self.optional(self.deformers, "deformer")?;
            let mesh = self.optional(self.meshes, "mesh")?;
            let (vertex_a, vertex_b) = (self.u32()? as usize, self.u32()? as usize);
            let a = [self.f32()?, self.f32()?];
            let b = [self.f32()?, self.f32()?];
            let (radius_a, radius_b, friction) = (self.f32()?, self.f32()?, self.f32()?);
            let (mode, stiffness, restitution, normal_angle, open_arc_start, open_arc_sweep, inside) = if version >= 2 {
                (
                    self.u8()?.min(4),
                    self.f32()?.clamp(0.05, 1.0),
                    self.f32()?.clamp(0.0, 1.0),
                    self.f32()?,
                    self.f32()?,
                    self.f32()?.clamp(0.0, 360.0),
                    self.bool()?,
                )
            } else {
                (0, 1.0, 0.0, 90.0, 0.0, 0.0, false)
            };
            if !(radius_a > 0.0 && radius_b > 0.0) || !(0.0..=1.0).contains(&friction) {
                return err(format!("Collider {} has an invalid radius or friction", id));
            }
            ext.colliders.push(Collider { id, capsule, deformer, mesh, vertex_a, vertex_b, a, b, radius_a, radius_b, friction, mode, stiffness, restitution, normal_angle, open_arc_start, open_arc_sweep, inside });
        }
        Ok(())
    }

    /// SIMS: the header, then each simulation's scene.
    pub(super) fn simulations(&mut self, ext: &mut Extensions, physics_groups: usize, version: u16) -> Result<()> {
        ext.simulation_header = Some(self.extension_header()?);
        let n = self.count(1)?;
        for _ in 0..n {
            let mut sim = Simulation { fps: 0.0, ..Default::default() };
            let id = self.str()?;
            sim.fps = self.f32()?;
            sim.substeps = self.u32()?;
            if !(sim.fps > 0.0) || !(1..=128).contains(&sim.substeps) {
                return err(format!("Simulation {} has an invalid rate", id));
            }
            sim.gravity = [self.f32()?, self.f32()?];
            sim.wind = [self.f32()?, self.f32()?];
            sim.pin_compliance = self.f32()?;
            let count = self.count(8)?;
            let mut first = 0;
            for _ in 0..count {
                let mesh = self.index(self.meshes, "mesh")?;
                sim.targets.push((mesh, first));
                first += self.u32()? as usize;
            }
            let particles = first;
            let floats = |r: &mut Self, len: usize| -> Result<Vec<f32>> {
                let v = r.floats()?;
                if v.len() != len { err(format!("Simulation {} has {} values where it needs {}", id, v.len(), len)) } else { Ok(v) }
            };
            let indices = |r: &mut Self, limit: usize, len: Option<usize>| -> Result<Vec<u32>> {
                let v = r.indices()?;
                if len.is_some_and(|l| v.len() != l) || v.iter().any(|i| *i as usize >= limit) {
                    err(format!("Simulation {} refers past its particles or constraints", id))
                } else {
                    Ok(v)
                }
            };
            sim.inv_mass = floats(self, particles)?;
            sim.damping = floats(self, particles)?;
            sim.wind_factor = floats(self, particles)?;
            sim.pin_weight = floats(self, particles)?;
            sim.goal_compliance = floats(self, particles)?;
            sim.goal_offset_x = floats(self, particles)?;
            sim.goal_offset_y = floats(self, particles)?;
            let anchor_mesh = self.indices()?;
            let anchor_vertex = self.indices()?;
            if anchor_mesh.len() != particles || anchor_vertex.len() != particles {
                return err(format!("Simulation {} has anchors that do not match its particles", id));
            }
            sim.anchors = anchor_mesh.iter().zip(&anchor_vertex).map(|(m, v)| (*m != u32::MAX).then_some((*m as usize, *v as usize))).collect();
            sim.stretch_a = indices(self, particles, None)?;
            let edges = sim.stretch_a.len();
            sim.stretch_b = indices(self, particles, Some(edges))?;
            sim.stretch_rest = floats(self, edges)?;
            sim.stretch_compliance = floats(self, edges)?;
            sim.compression_compliance = floats(self, edges)?;
            sim.tri_a = indices(self, particles, None)?;
            let triangles = sim.tri_a.len();
            sim.tri_b = indices(self, particles, Some(triangles))?;
            sim.tri_c = indices(self, particles, Some(triangles))?;
            sim.area_compliance = floats(self, triangles)?;
            sim.bend_t1 = indices(self, triangles, None)?;
            let bends = sim.bend_t1.len();
            sim.bend_t2 = indices(self, triangles, Some(bends))?;
            sim.bend_compliance = floats(self, bends)?;
            sim.weld_a = indices(self, particles, None)?;
            let welds = sim.weld_a.len();
            sim.weld_b = indices(self, particles, Some(welds))?;
            sim.weld_weight_a = floats(self, welds)?;
            sim.weld_weight_b = floats(self, welds)?;
            sim.weld_compliance = floats(self, welds)?;
            sim.long_particle = indices(self, particles, None)?;
            let long = sim.long_particle.len();
            sim.long_root = indices(self, particles, Some(long))?;
            sim.long_distance = floats(self, long)?;
            let count = self.count(4)?;
            let parameters = (0..count).map(|_| self.parameter()).collect::<Result<Vec<_>>>()?;
            let count = self.count(4)?;
            let groups = (0..count).map(|_| self.index(physics_groups, "physics group")).collect::<Result<Vec<_>>>()?;
            let count = self.count(12)?;
            for _ in 0..count {
                let parameter = self.parameter()?;
                let keys = self.floats()?;
                if keys.is_empty() || keys.windows(2).any(|w| w[1] < w[0]) {
                    return err(format!("Simulation {} has static keys out of order", id));
                }
                let meshes = self.count(4)?;
                let mut offsets = Vec::with_capacity(meshes);
                for _ in 0..meshes {
                    let mesh = self.index(self.meshes, "mesh")?;
                    offsets.push((mesh, (0..keys.len()).map(|_| self.floats()).collect::<Result<Vec<_>>>()?));
                }
                sim.statics.push((parameter, keys, offsets));
            }
            let count = self.count(4)?;
            sim.colliders = (0..count).map(|_| self.index(ext.colliders.len(), "collider")).collect::<Result<Vec<_>>>()?;
            if version >= 2 && self.bool()? {
                let kinds = self.indices()?;
                let weights = floats(self, particles)?;
                let dir_x = floats(self, particles)?;
                let dir_y = floats(self, particles)?;
                if kinds.len() != particles {
                    return err(format!("Simulation {} painted collision kinds do not match particles", id));
                }
                sim.coll_kind = kinds.into_iter().map(|k| k.min(3) as u8).collect();
                sim.coll_weight = weights;
                sim.coll_dir_x = dir_x;
                sim.coll_dir_y = dir_y;
            }
            ext.simulations.push(sim);
            ext.simulation_overrides.push((parameters, groups));
        }
        Ok(())
    }

    pub(super) fn expressions(&mut self) -> Result<Vec<Expression>> {
        let n = self.count(20)?;
        let mut expressions = Vec::with_capacity(n);
        for _ in 0..n {
            let (id, name, fade_in, fade_out) = (self.str()?, self.str()?, self.f32()?, self.f32()?);
            let count = self.count(9)?;
            let mut parameters = Vec::with_capacity(count);
            for _ in 0..count {
                let p = self.parameter()?;
                let blend = match self.u8()? {
                    0 => Blend::Add,
                    1 => Blend::Multiply,
                    2 => Blend::Overwrite,
                    _ => return err("Unknown expression blend"),
                };
                parameters.push((p, blend, self.f32()?));
            }
            expressions.push(Expression { id, name, fade_in, fade_out, parameters });
        }
        Ok(expressions)
    }

    pub(super) fn hit_areas(&mut self) -> Result<Vec<(String, String, Vec<usize>)>> {
        let n = self.count(12)?;
        (0..n)
            .map(|_| {
                let (id, name) = (self.str()?, self.str()?);
                let count = self.count(4)?;
                Ok((id, name, (0..count).map(|_| self.index(self.meshes, "mesh")).collect::<Result<Vec<_>>>()?))
            })
            .collect()
    }

    pub(super) fn graph(&mut self) -> Result<crate::graph::GraphProgram> {
        use crate::graph::{GraphOp, GraphProgram, SmState, SmTransition, StateMachine};
        let register_count = self.u16()?;
        let state_slots = self.u16()?;
        let input_count = self.count(8)?;
        let mut inputs = Vec::with_capacity(input_count);
        for _ in 0..input_count {
            inputs.push((self.str()?, self.f32()?));
        }
        let op_count = self.count(1)?;
        let mut ops = Vec::with_capacity(op_count);
        for _ in 0..op_count {
            let code = self.u8()?;
            let op = match code {
                0 => GraphOp::Const { dst: self.u16()?, value: self.f32()? },
                1 => GraphOp::ReadTime { dst: self.u16()? },
                2 => GraphOp::ReadDt { dst: self.u16()? },
                3 => GraphOp::ReadInput { slot: self.u16()?, dst: self.u16()? },
                4 => GraphOp::ReadParam { param: self.u16()?, dst: self.u16()? },
                5 => GraphOp::ReadState { sm: self.u16()?, state: self.u16()?, dst: self.u16()? },
                6 => GraphOp::ReadStateTime { sm: self.u16()?, dst: self.u16()? },
                10 => GraphOp::Add { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                11 => GraphOp::Sub { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                12 => GraphOp::Mul { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                13 => GraphOp::Div { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                14 => GraphOp::Neg { a: self.u16()?, dst: self.u16()? },
                15 => GraphOp::Abs { a: self.u16()?, dst: self.u16()? },
                16 => GraphOp::Min { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                17 => GraphOp::Max { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                18 => GraphOp::Clamp { x: self.u16()?, lo: self.u16()?, hi: self.u16()?, dst: self.u16()? },
                19 => GraphOp::Mix { a: self.u16()?, b: self.u16()?, t: self.u16()?, dst: self.u16()? },
                20 => GraphOp::Smoothstep { edge0: self.u16()?, edge1: self.u16()?, x: self.u16()?, dst: self.u16()? },
                21 => GraphOp::Sin { a: self.u16()?, dst: self.u16()? },
                22 => GraphOp::Cos { a: self.u16()?, dst: self.u16()? },
                23 => GraphOp::Sqrt { a: self.u16()?, dst: self.u16()? },
                30 => GraphOp::Lt { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                31 => GraphOp::Le { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                32 => GraphOp::Gt { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                33 => GraphOp::Ge { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                34 => GraphOp::And { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                35 => GraphOp::Or { a: self.u16()?, b: self.u16()?, dst: self.u16()? },
                36 => GraphOp::Not { a: self.u16()?, dst: self.u16()? },
                37 => GraphOp::Select { cond: self.u16()?, t_val: self.u16()?, f_val: self.u16()?, dst: self.u16()? },
                40 => GraphOp::SmoothDamp { target: self.u16()?, smooth_time: self.u16()?, state_slot: self.u16()?, dst: self.u16()? },
                41 => GraphOp::Spring { target: self.u16()?, stiffness: self.u16()?, damping: self.u16()?, state_slot: self.u16()?, dst: self.u16()? },
                50 => GraphOp::WriteParam { param: self.u16()?, src: self.u16()?, weight: self.u16()?, mode: self.u8()? },
                51 => GraphOp::SetExpression { expr: self.u16()?, active: self.u16()? },
                _ => return err(format!("Unknown graph opcode {}", code)),
            };
            ops.push(op);
        }
        let sm_count = self.count(8)?;
        let mut machines = Vec::with_capacity(sm_count);
        for _ in 0..sm_count {
            let id = self.str()?;
            let initial_state = self.u16()?;
            let st_count = self.count(16)?;
            let mut states = Vec::with_capacity(st_count);
            for _ in 0..st_count {
                let st_id = self.str()?;
                let clip = self.i32()?;
                let layer = self.u8()?;
                let fade_in = self.f32()?;
                let on_finish = self.u16()?;
                let expression = self.i32()?;
                states.push(SmState { id: st_id, clip, layer, fade_in, on_finish, expression });
            }
            let tr_count = self.count(11)?;
            let mut transitions = Vec::with_capacity(tr_count);
            for _ in 0..tr_count {
                let from = self.u16()?;
                let to = self.u16()?;
                let cond_reg = self.u16()?;
                let priority = self.u8()?;
                let fade_time = self.f32()?;
                transitions.push(SmTransition { from, to, cond_reg, priority, fade_time });
            }
            machines.push(StateMachine { id, initial_state, states, transitions });
        }
        Ok(GraphProgram { register_count, state_slots, inputs, ops, machines })
    }

    /// POSE: the fade-in time, then per group its parts, each with the parts linked to it.
    pub(super) fn poses(&mut self) -> Result<(f32, Vec<PoseGroup>)> {
        let fade = self.f32()?;
        let n = self.count(4)?;
        let mut groups = Vec::with_capacity(n);
        for _ in 0..n {
            let count = self.count(8)?;
            let mut entries = Vec::with_capacity(count);
            for _ in 0..count {
                let part = self.index(self.parts, "part")?;
                let links = self.count(4)?;
                entries.push((part, (0..links).map(|_| self.index(self.parts, "part")).collect::<Result<Vec<_>>>()?));
            }
            if entries.is_empty() {
                return err("A pose group without parts");
            }
            groups.push(PoseGroup { entries });
        }
        Ok((fade, groups))
    }

    pub(super) fn user_data(&mut self) -> Result<Vec<(usize, String)>> {
        let n = self.count(9)?;
        (0..n)
            .map(|_| {
                if self.u8()? != 0 {
                    return err("Unknown user data target");
                }
                Ok((self.index(self.meshes, "mesh")?, self.str()?))
            })
            .collect()
    }

    pub(super) fn meta(&mut self) -> Result<Vec<(String, String)>> {
        let n = self.count(8)?;
        (0..n).map(|_| Ok((self.str()?, self.str()?))).collect()
    }

    fn grid<F>(&mut self, mut form: impl FnMut(&mut Self) -> Result<F>) -> Result<Option<Grid<F>>> {
        let axis_count = self.u16()?;
        if axis_count == 0xFFFF {
            return Ok(None);
        }
        let mut axes = Vec::with_capacity(axis_count as usize);
        for _ in 0..axis_count {
            let parameter = self.parameter()?;
            let keys = self.floats()?;
            if keys.windows(2).any(|w| w[1] < w[0]) {
                return err("Keyform axis keys must ascend");
            }
            axes.push(Axis { parameter, keys });
        }
        let n = self.count(2 * axes.len())?;
        let mut cells = Vec::with_capacity(n);
        for _ in 0..n {
            let coordinate = (0..axes.len()).map(|_| self.u16()).collect::<Result<Vec<_>>>()?;
            cells.push((coordinate, form(self)?));
        }
        Grid::new(axes, cells).map(Some)
    }

    fn channels(&mut self) -> Result<Channels> {
        let n = self.u8()?;
        let mut channels = Vec::with_capacity(n as usize);
        for _ in 0..n {
            let channel = *CHANNELS.get(self.u8()? as usize).ok_or(Error("Unknown channel".into()))?;
            let kind = self.u8()?;
            let grid = self
                .grid(|r| match kind {
                    0 => Ok(ChannelValue::Scalar(r.f32()?)),
                    1 => Ok(ChannelValue::Color(r.rgb()?)),
                    2 => Ok(ChannelValue::Flag(r.bool()?)),
                    _ => err("Unknown channel kind"),
                })?
                .ok_or(Error("A channel without a grid".into()))?;
            channels.push((channel, grid));
        }
        Ok(channels)
    }

    fn bindings<S>(&mut self, mut shape: impl FnMut(&mut Self) -> Result<S>) -> Result<Vec<Binding<S>>> {
        let n = self.u16()?;
        let mut bindings = Vec::with_capacity(n as usize);
        for _ in 0..n {
            let parameter = self.parameter()?;
            let keys = self.floats()?;
            let neutral = self.u32()? as usize;
            if keys.is_empty() || neutral >= keys.len() || keys.windows(2).any(|w| w[1] < w[0]) {
                return err("Invalid blend binding keys");
            }
            let mut shapes = Vec::with_capacity(keys.len());
            for _ in 0..keys.len() {
                shapes.push(if self.bool()? { Some(shape(self)?) } else { None });
            }
            let limit_count = self.u16()?;
            let mut limits = Vec::with_capacity(limit_count as usize);
            for _ in 0..limit_count {
                let parameter = self.parameter()?;
                let points = self.u16()?;
                let points = (0..points).map(|_| Ok((self.f32()?, self.f32()?))).collect::<Result<Vec<_>>>()?;
                limits.push(Limit { parameter, points });
            }
            bindings.push(Binding { parameter, keys, neutral, shapes, limits });
        }
        Ok(bindings)
    }

    fn deformer(&mut self) -> Result<Deformer> {
        let kind = self.u8()?;
        let id = self.str()?;
        let parent = self.optional(self.deformers, "deformer")?;
        let part = self.optional(self.parts, "part")?;
        let flags = self.u8()?;
        let (opacity, multiply, screen) = (self.f32()?, self.rgb()?, self.rgb()?);
        let kind = match kind {
            0 => {
                let columns = self.u32()? as usize;
                let rows = self.u32()? as usize;
                if columns == 0 || rows == 0 || columns > 4096 || rows > 4096 {
                    return err(format!("Warp {} has an invalid lattice size", id));
                }
                let points = (columns + 1) * (rows + 1) * 2;
                let lattice = self.grid(|r| r.floats())?;
                if let Some(grid) = &lattice {
                    if grid.cells.iter().any(|(_, p)| p.len() != points) {
                        return err(format!("Warp {} keyforms do not match its lattice", id));
                    }
                }
                let channels = self.channels()?;
                let shapes = self.bindings(|r| Ok(LatticeShape { points: r.floats()?, opacity: r.f32()?, multiply: r.rgb()?, screen: r.rgb()? }))?;
                if shapes.iter().flat_map(|b| b.shapes.iter().flatten()).any(|s| s.points.len() != points) {
                    return err(format!("Warp {} blend shapes do not match its lattice", id));
                }
                return Ok(Deformer {
                    id, parent, part, visible: flags & 1 != 0, enabled: flags & 2 != 0, opacity, multiply, screen, channels,
                    kind: DeformerKind::Warp { columns, rows, bilinear: flags & 16 != 0, lattice, shapes },
                });
            }
            1 => {
                let base_angle = self.f32()?;
                let pivot = self.grid(|r| Ok(Pivot { x: r.f32()?, y: r.f32()?, angle: r.f32()?, scale: r.f32()? }))?;
                let channels = self.channels()?;
                let shapes = self.bindings(|r| {
                    Ok(PivotShape {
                        pivot: Pivot { x: r.f32()?, y: r.f32()?, angle: r.f32()?, scale: r.f32()? },
                        flip_x: r.bool()?,
                        flip_y: r.bool()?,
                        opacity: r.f32()?,
                        multiply: r.rgb()?,
                        screen: r.rgb()?,
                    })
                })?;
                (DeformerKind::Rotation { base_angle, pivot, flip_x: flags & 4 != 0, flip_y: flags & 8 != 0, shapes }, channels)
            }
            _ => return err("Unknown deformer kind"),
        };
        let (kind, channels) = kind;
        Ok(Deformer { id, parent, part, visible: flags & 1 != 0, enabled: flags & 2 != 0, opacity, multiply, screen, channels, kind })
    }

    fn composite(&mut self) -> Result<Composite> {
        let (blend, alpha_blend) = (self.u8()?, self.u8()?);
        let n = self.count(4)?;
        let masked_by = (0..n).map(|_| self.index(self.meshes, "mesh")).collect::<Result<Vec<_>>>()?;
        let n = self.count(4)?;
        let masked_by_parts = (0..n).map(|_| self.index(self.parts, "part")).collect::<Result<Vec<_>>>()?;
        Ok(Composite { blend, alpha_blend, masked_by, masked_by_parts, invert_mask: self.bool()?, opacity: self.f32()?, multiply: self.rgb()?, screen: self.rgb()? })
    }

    pub(super) fn part(&mut self) -> Result<Part> {
        let id = self.str()?;
        let name = self.str()?;
        let flags = self.u8()?;
        let group_mode = self.u8()?;
        let draw_order = self.i32()?;
        let n = self.count(5)?;
        let mut children = Vec::with_capacity(n);
        for _ in 0..n {
            children.push(match self.u8()? {
                0 => Child::Part(self.index(self.parts, "part")?),
                1 => Child::Mesh(self.index(self.meshes, "mesh")?),
                _ => return err("Unknown part child"),
            });
        }
        let channels = self.channels()?;
        let composite = self.composite()?;
        let shapes = self.bindings(|r| Ok(PartShape { draw_order: r.f32()?, opacity: r.f32()?, multiply: r.rgb()?, screen: r.rgb()? }))?;
        Ok(Part { id, name, visible: flags & 1 != 0, sketch: flags & 2 != 0, group_mode, draw_order, children, channels, composite, shapes })
    }

    pub(super) fn mesh(&mut self) -> Result<Mesh> {
        let id = self.str()?;
        let name = self.str()?;
        let parent = self.optional(self.deformers, "deformer")?;
        let (blend, alpha_blend) = (self.u8()?, self.u8()?);
        let n = self.count(4)?;
        let masked_by = (0..n).map(|_| self.index(self.meshes, "mesh")).collect::<Result<Vec<_>>>()?;
        let flags = self.u8()?;
        let page = self.i32()?;
        let geometry = if flags & 8 != 0 {
            let positions = self.floats()?;
            let uvs = self.floats()?;
            let indices = self.indices()?;
            let vertices = positions.len() / 2;
            if positions.len() % 2 != 0 || uvs.len() != positions.len() || indices.len() % 3 != 0 || indices.iter().any(|i| *i as usize >= vertices) {
                return err(format!("Mesh {} has invalid geometry", id));
            }
            Some(Geometry { positions, uvs, indices })
        } else {
            None
        };
        let offsets = self.grid(|r| r.floats())?;
        let channels = self.channels()?;
        let (draw_order, opacity, multiply, screen) = (self.f32()?, self.f32()?, self.rgb()?, self.rgb()?);
        let shapes = self.bindings(|r| Ok(MeshShape { deltas: r.floats()?, draw_order: r.f32()?, opacity: r.f32()?, multiply: r.rgb()?, screen: r.rgb()? }))?;
        let vertices = geometry.as_ref().map_or(0, |g| g.positions.len());
        if shapes.iter().flat_map(|b| b.shapes.iter().flatten()).any(|s| !s.deltas.is_empty() && s.deltas.len() != vertices) {
            return err(format!("Blend shapes of mesh {} do not match its vertices", id));
        }
        Ok(Mesh {
            id, name, parent, blend, alpha_blend, masked_by, invert_mask: flags & 1 != 0, culling: flags & 2 != 0, visible: flags & 4 != 0,
            page, geometry, offsets, channels, draw_order, opacity, multiply, screen, shapes,
            influences: Vec::new(), slice_of: None, slice_shapes: Vec::new(),
        })
    }

    fn glue(&mut self) -> Result<Glue> {
        let id = self.str()?;
        let mesh_a = self.index(self.meshes, "mesh")?;
        let mesh_b = self.index(self.meshes, "mesh")?;
        let intensity = self.f32()?;
        let n = self.count(16)?;
        let mut pairs = Vec::with_capacity(n);
        for _ in 0..n {
            pairs.push(GluePair { a: self.u32()? as usize, b: self.u32()? as usize, weight_a: self.f32()?, weight_b: self.f32()? });
        }
        Ok(Glue { id, mesh_a, mesh_b, intensity, pairs, channels: self.channels()? })
    }

    pub(super) fn group(&mut self, depth: usize) -> Result<RenderGroup> {
        if depth > 256 {
            return err("Render tree too deep");
        }
        let part = self.optional(self.parts, "part")?;
        let draw_order = self.i32()?;
        let channels = self.channels()?;
        let composite = if self.bool()? { Some(self.composite()?) } else { None };
        let n = self.count(5)?;
        let mut children = Vec::with_capacity(n);
        for _ in 0..n {
            children.push(match self.u8()? {
                1 => RenderNode::Mesh(self.index(self.meshes, "mesh")?),
                0 => RenderNode::Group(self.group(depth + 1)?),
                _ => return err("Unknown render node"),
            });
        }
        Ok(RenderGroup { part, draw_order, channels, composite, children })
    }

    fn source(&mut self) -> Result<PhysicsSource> {
        match self.u8()? {
            0 => Ok(PhysicsSource::X),
            1 => Ok(PhysicsSource::Angle),
            2 => Ok(PhysicsSource::Y),
            _ => err("Unknown physics source"),
        }
    }

    fn physics_group(&mut self) -> Result<PhysicsGroup> {
        let id = self.str()?;
        let name = self.str()?;
        let n = self.count(10)?;
        let mut inputs = Vec::with_capacity(n);
        for _ in 0..n {
            inputs.push(PhysicsInput { parameter: self.parameter()?, weight: self.f32()?, source: self.source()?, reflect: self.bool()? });
        }
        let n = self.count(18)?;
        let mut outputs = Vec::with_capacity(n);
        for _ in 0..n {
            outputs.push(PhysicsOutput {
                parameter: self.parameter()?,
                vertex: self.u32()? as usize,
                scale: self.f32()?,
                weight: self.f32()?,
                source: self.source()?,
                reflect: self.bool()?,
            });
        }
        let n = self.count(16)?;
        let mut segments = Vec::with_capacity(n);
        for _ in 0..n {
            let length = self.f32()?;
            if !(length.is_finite() && length >= 0.0) {
                return err(format!("Physics group {id} has a segment with negative length"));
            }
            segments.push(PhysicsSegment { length, mobility: self.f32()?, delay: self.f32()?, acceleration: self.f32()? });
        }
        let normalization = Normalization {
            position_min: self.f32()?,
            position_default: self.f32()?,
            position_max: self.f32()?,
            angle_min: self.f32()?,
            angle_default: self.f32()?,
            angle_max: self.f32()?,
        };
        // An output past the strand's tip (or on its root) is kept and writes nothing, as in Cubism.
        Ok(PhysicsGroup { id, name, inputs, outputs, segments, normalization })
    }

    fn clip(&mut self) -> Result<Clip> {
        let id = self.str()?;
        let name = self.str()?;
        let group = self.str()?;
        let (duration, fps, looping) = (self.f32()?, self.f32()?, self.bool()?);
        let fade_in = Some(self.f32()?).filter(|v| *v >= 0.0);
        let fade_out = Some(self.f32()?).filter(|v| *v >= 0.0);
        let n = self.count(16)?;
        let mut curves = Vec::with_capacity(n);
        for _ in 0..n {
            let parameter = self.parameter()?;
            curves.push(self.curve(parameter)?);
        }
        Ok(Clip { id, name, group, duration, fps, looping, fade_in, fade_out, curves, extras: ClipExtras::default() })
    }

    /// A curve's start point and segments, driving [parameter].
    fn curve(&mut self, parameter: usize) -> Result<Curve> {
        let (start_time, start_value) = (self.f32()?, self.f32()?);
        let count = self.count(9)?;
        let mut segments = Vec::with_capacity(count);
        for _ in 0..count {
            let kind = self.u8()?;
            let c = if kind == 1 { [self.f32()?, self.f32()?, self.f32()?, self.f32()?] } else { [0.0; 4] };
            let (time, value) = (self.f32()?, self.f32()?);
            segments.push(match kind {
                0 => Segment::Linear { time, value },
                1 => Segment::Bezier { c1: (c[0], c[1]), c2: (c[2], c[3]), time, value },
                2 => Segment::Stepped { time, value },
                3 => Segment::InverseStepped { time, value },
                _ => return err("Unknown curve segment"),
            });
        }
        Ok(Curve { parameter, start_time, start_value, segments })
    }

    /// A fade time, negative for none.
    fn fade(&mut self) -> Result<Option<f32>> {
        Ok(Some(self.f32()?).filter(|v| *v >= 0.0))
    }

    /// CEXT: per extended clip its events, its curves on other targets and the fades of its own curves.
    pub(super) fn clip_extras(&mut self, clips: &mut [Clip]) -> Result<()> {
        let n = self.count(16)?;
        for _ in 0..n {
            let c = self.index(clips.len(), "clip")?;
            let mut extras = ClipExtras::default();
            let events = self.count(8)?;
            for _ in 0..events {
                extras.events.push((self.f32()?, self.str()?));
            }
            if extras.events.windows(2).any(|w| w[1].0 < w[0].0) {
                return err("Clip events out of time order");
            }
            let targets = self.count(25)?;
            for _ in 0..targets {
                let (kind, index) = (self.u8()?, self.i32()?);
                let target = match kind {
                    1 if index >= 0 && (index as usize) < self.parts => CurveTarget::PartOpacity(index as usize),
                    1 => return err(format!("Invalid part reference {}", index)),
                    2 => CurveTarget::ModelOpacity,
                    3 => CurveTarget::EyeBlink,
                    4 => CurveTarget::LipSync,
                    t => return err(format!("Unknown clip curve target {}", t)),
                };
                let (fade_in, fade_out) = (self.fade()?, self.fade()?);
                extras.curves.push(TargetCurve { target, fade_in, fade_out, curve: self.curve(usize::MAX)? });
            }
            let fades = self.count(12)?;
            for _ in 0..fades {
                let curve = self.index(clips[c].curves.len(), "clip curve")?;
                extras.fades.push((curve, self.fade()?, self.fade()?));
            }
            if clips[c].extras != ClipExtras::default() {
                return err(format!("Clip {} extended twice", clips[c].id));
            }
            clips[c].extras = extras;
        }
        Ok(())
    }
}
