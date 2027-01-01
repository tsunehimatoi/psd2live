//! The `.p2lrt` rig and its reader. Version 1 is documented with the writer, `modules/targets/runtime/.../P2lrt.kt`;
//! version 2 (chunks, the same records) in `docs/zh/spec/P2LRT_V2.md`. Every reference is an index and parents
//! come before children; both versions read into the same [Rig].

use crate::container::{self, Chunk};
use crate::expression::{Blend, Expression};
use crate::pose::PoseGroup;
use crate::sim::Simulation;
use std::collections::{BTreeMap, HashSet};
use std::fmt;

/// The newest major version this reader understands; version 1 is read too.
pub const VERSION: u32 = 2;
/// The chunks this reader understands, with the newest version of each.
pub const CHUNKS: [(&str, u16); 30] = [
    ("STRS", 1), ("CANV", 1), ("PARM", 1), ("DEFM", 1), ("PART", 1), ("MESH", 1), ("GLUE", 1),
    ("DRAW", 1), ("TEXR", 1), ("PHYS", 3), ("CLIP", 1), ("ROLE", 1), ("PGUI", 1), ("META", 1),
    ("BONE", 2), ("INFL", 2), ("SLCE", 1), ("SKIN", 1), ("COLL", 2), ("MCOL", 1), ("WALL", 1),
    ("SIMS", 2), ("EXPR", 1), ("HITA", 1), ("TOCH", 1), ("GRPH", 1), ("SURF", 1), ("UDAT", 1),
    ("POSE", 1), ("CEXT", 1),
];

#[derive(Debug)]
pub struct Error(pub String);

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

fn err<T>(message: impl Into<String>) -> Result<T> {
    Err(Error(message.into()))
}

pub type Rgb = [f32; 3];
pub const WHITE: Rgb = [1.0, 1.0, 1.0];
pub const BLACK: Rgb = [0.0, 0.0, 0.0];

#[derive(Debug, Clone, PartialEq)]
pub struct Canvas {
    pub width: f32,
    pub height: f32,
    pub origin_x: f32,
    pub origin_y: f32,
    pub pixels_per_unit: Option<f32>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Parameter {
    pub id: String,
    pub name: String,
    pub min: f32,
    pub max: f32,
    pub default: f32,
    pub blend: bool,
    pub repeat: bool,
}

impl Parameter {
    /// The value the rig is evaluated at: wrapped into a repeating range, clamped otherwise.
    pub fn normalize(&self, value: f32) -> f32 {
        if !value.is_finite() {
            return if self.default.is_finite() { self.default } else { 0.0 };
        }
        // A repeating range wraps values into `[min, max)` (matching Cubism Core).
        if self.repeat && self.max > self.min && (value < self.min || value >= self.max) {
            return (value - self.min).rem_euclid(self.max - self.min) + self.min;
        }
        value.clamp(self.min.min(self.max), self.max.max(self.min))
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct Axis {
    pub parameter: usize,
    pub keys: Vec<f32>,
}

/// Forms keyed over the cartesian product of parameter axes; cells may be sparse.
#[derive(Debug, Clone, PartialEq)]
pub struct Grid<F> {
    pub axes: Vec<Axis>,
    pub cells: Vec<(Vec<u16>, F)>,
    /// Cell index at each dense coordinate, `u32::MAX` where the combination is not authored.
    pub(crate) dense: Vec<u32>,
    pub(crate) strides: Vec<usize>,
}

impl<F> Grid<F> {
    pub fn new(axes: Vec<Axis>, cells: Vec<(Vec<u16>, F)>) -> Result<Self> {
        let mut strides = Vec::with_capacity(axes.len());
        let mut size = 1usize;
        for axis in &axes {
            if axis.keys.is_empty() {
                return err("A keyform axis has no keys");
            }
            strides.push(size);
            size = size.checked_mul(axis.keys.len()).filter(|s| *s <= 1 << 24).ok_or(Error("Keyform grid too large".into()))?;
        }
        let mut dense = vec![u32::MAX; size];
        for (index, (coordinate, _)) in cells.iter().enumerate() {
            let mut at = 0;
            for (i, c) in coordinate.iter().enumerate() {
                if *c as usize >= axes[i].keys.len() {
                    return err("Keyform cell outside its axes");
                }
                at += *c as usize * strides[i];
            }
            dense[at] = index as u32;
        }
        if cells.is_empty() {
            return err("Keyform grid without cells");
        }
        Ok(Grid { axes, cells, dense, strides })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Channel {
    DrawOrder,
    Opacity,
    MultiplyColor,
    ScreenColor,
    FlipX,
    FlipY,
    GlueIntensity,
}

const CHANNELS: [Channel; 7] = [
    Channel::DrawOrder, Channel::Opacity, Channel::MultiplyColor, Channel::ScreenColor, Channel::FlipX, Channel::FlipY, Channel::GlueIntensity,
];

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum ChannelValue {
    Scalar(f32),
    Color(Rgb),
    Flag(bool),
}

pub type Channels = Vec<(Channel, Grid<ChannelValue>)>;

#[derive(Debug, Clone, PartialEq)]
pub struct Limit {
    pub parameter: usize,
    pub points: Vec<(f32, f32)>,
}

/// An additive shape keyed on one parameter; `shapes` has one entry per key.
#[derive(Debug, Clone, PartialEq)]
pub struct Binding<S> {
    pub parameter: usize,
    pub keys: Vec<f32>,
    pub neutral: usize,
    pub shapes: Vec<Option<S>>,
    pub limits: Vec<Limit>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct LatticeShape {
    pub points: Vec<f32>,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Pivot {
    pub x: f32,
    pub y: f32,
    pub angle: f32,
    pub scale: f32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PivotShape {
    pub pivot: Pivot,
    pub flip_x: bool,
    pub flip_y: bool,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
}

#[derive(Debug, Clone, PartialEq)]
pub struct MeshShape {
    pub deltas: Vec<f32>,
    pub draw_order: f32,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PartShape {
    pub draw_order: f32,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
}

#[derive(Debug, Clone, PartialEq)]
pub enum DeformerKind {
    Warp { columns: usize, rows: usize, bilinear: bool, lattice: Option<Grid<Vec<f32>>>, shapes: Vec<Binding<LatticeShape>> },
    Rotation { base_angle: f32, pivot: Option<Grid<Pivot>>, flip_x: bool, flip_y: bool, shapes: Vec<Binding<PivotShape>> },
}

#[derive(Debug, Clone, PartialEq)]
pub struct Deformer {
    pub id: String,
    pub parent: Option<usize>,
    pub part: Option<usize>,
    pub visible: bool,
    pub enabled: bool,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
    pub channels: Channels,
    pub kind: DeformerKind,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Child {
    Part(usize),
    Mesh(usize),
}

#[derive(Debug, Clone, PartialEq)]
pub struct Composite {
    pub blend: u8,
    pub alpha_blend: u8,
    pub masked_by: Vec<usize>,
    pub masked_by_parts: Vec<usize>,
    pub invert_mask: bool,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Part {
    pub id: String,
    pub name: String,
    pub visible: bool,
    pub sketch: bool,
    pub group_mode: u8,
    pub draw_order: i32,
    pub children: Vec<Child>,
    pub channels: Channels,
    pub composite: Composite,
    pub shapes: Vec<Binding<PartShape>>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Geometry {
    pub positions: Vec<f32>,
    pub uvs: Vec<f32>,
    pub indices: Vec<u32>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Bone {
    pub id: String,
    pub name: String,
    /// Unified transform parent index (`0..deformers.len()` for a deformer, `deformers.len()..` for a bone).
    pub parent: Option<usize>,
    pub part: Option<usize>,
    pub visible: bool,
    pub enabled: bool,
    pub flip_x: bool,
    pub flip_y: bool,
    pub rest_x: f32,
    pub rest_y: f32,
    pub rest_angle: f32,
    pub length: f32,
    pub pivot: Option<Grid<Pivot>>,
    pub shapes: Vec<Binding<PivotShape>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InfluenceSource {
    /// Index into `Rig::bones`.
    Bone(usize),
    /// Unified transform index (`0..deformers.len()` for deformer, `deformers.len()..` for bone), or `None` for canvas root.
    DeformerChain(Option<usize>),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InfluenceBlendMode {
    WeightedSum,
    SkinLbs,
    SkinDqs,
}

#[derive(Debug, Clone, PartialEq)]
pub struct IntensityModulator {
    pub base: f32,
    pub track: Option<Grid<f32>>,
    pub shapes: Vec<Binding<f32>>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct DeformInfluence {
    pub source: InfluenceSource,
    pub blend_mode: InfluenceBlendMode,
    pub intensity: f32,
    pub weights: Vec<f32>,
    pub vertex_indices: Vec<u32>,
    pub intensity_channels: Vec<Grid<f32>>,
    pub intensity_modulators: Vec<IntensityModulator>,
    pub source_rest_positions: Option<Vec<f32>>,
    pub local_offsets: Option<Grid<Vec<f32>>>,
    pub local_shapes: Vec<Binding<MeshShape>>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct SurfaceSlice {
    pub id: String,
    pub name: String,
    pub mesh: usize,
    pub blend: u8,
    pub alpha_blend: u8,
    pub masked_by: Vec<usize>,
    pub invert_mask: bool,
    pub culling: bool,
    pub visible: bool,
    pub page: i32,
    pub indices: Vec<u32>,
    pub uvs: Option<Vec<f32>>,
    pub channels: Channels,
    pub draw_order: f32,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
    pub shapes: Vec<Binding<PartShape>>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Mesh {
    pub id: String,
    pub name: String,
    pub parent: Option<usize>,
    pub blend: u8,
    pub alpha_blend: u8,
    pub masked_by: Vec<usize>,
    pub invert_mask: bool,
    pub culling: bool,
    pub visible: bool,
    pub page: i32,
    pub geometry: Option<Geometry>,
    pub offsets: Option<Grid<Vec<f32>>>,
    pub channels: Channels,
    pub draw_order: f32,
    pub opacity: f32,
    pub multiply: Rgb,
    pub screen: Rgb,
    pub shapes: Vec<Binding<MeshShape>>,
    pub influences: Vec<DeformInfluence>,
    /// When `Some(host)`, this drawable is a `SurfaceSlice` sharing `meshes[host]`'s deformed vertex buffer.
    pub slice_of: Option<usize>,
    /// Blend shapes for a `SurfaceSlice` (`PartShape` deltas on draw order, opacity, multiply, screen).
    pub slice_shapes: Vec<Binding<PartShape>>,
}

impl Mesh {
    pub fn vertex_count(&self) -> usize {
        self.geometry.as_ref().map_or(0, |g| g.positions.len() / 2)
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct GluePair {
    pub a: usize,
    pub b: usize,
    pub weight_a: f32,
    pub weight_b: f32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Glue {
    pub id: String,
    pub mesh_a: usize,
    pub mesh_b: usize,
    pub intensity: f32,
    pub pairs: Vec<GluePair>,
    pub channels: Channels,
}

#[derive(Debug, Clone, PartialEq)]
pub enum RenderNode {
    Mesh(usize),
    Group(RenderGroup),
}

#[derive(Debug, Clone, PartialEq)]
pub struct RenderGroup {
    pub part: Option<usize>,
    pub draw_order: i32,
    pub channels: Channels,
    pub composite: Option<Composite>,
    pub children: Vec<RenderNode>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextureKind {
    Png,
    Ktx2,
    /// A file next to the rig, named by [Texture::uri]; the host loads it.
    External,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Texture {
    pub width: u32,
    pub height: u32,
    pub kind: TextureKind,
    /// The PNG or KTX2 bytes; empty for an external page.
    pub data: Vec<u8>,
    pub uri: String,
}

/// What an extension chunk overrides in the core evaluation, readable without understanding the rest of it.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct ExtensionHeader {
    /// The `p2l_set_advanced` bit that turns the extension on.
    pub feature: u16,
    /// The evaluation hooks it uses: H1 = 1, H2 = 2, H3 = 4, H4 = 8, H6 = 32.
    pub hooks: u16,
    /// H1: parameters evaluated at their defaults for the geometry while the extension is on.
    pub parameters: Vec<usize>,
    /// H1: physics groups skipped while the extension is on.
    pub physics_groups: Vec<usize>,
    /// H2: deformers whose frames the extension replaces.
    pub deformers: Vec<usize>,
    /// H4: per mesh, the keyform axes evaluated at their defaults and the blend shapes left out.
    pub meshes: Vec<MeshOverride>,
    /// Tags of the extension chunks this one needs.
    pub depends_on: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct MeshOverride {
    pub mesh: usize,
    pub axes: Vec<usize>,
    pub bindings: Vec<usize>,
}

/// A mesh the runtime skins: it follows [bones] (rotation deformers, its parent among them) with two-bone
/// weights, which the file gives or the runtime fits to the baked keyforms over [axes].
#[derive(Debug, Clone, PartialEq)]
pub struct Skin {
    pub mesh: usize,
    /// The parameters whose keys the baked skin was sampled at, each with those keys.
    pub axes: Vec<(usize, Vec<f32>)>,
    pub bones: Vec<usize>,
    /// Per vertex: the bone it follows, the bone it blends toward and how far; empty to fit at load.
    pub from: Vec<u32>,
    pub to: Vec<u32>,
    pub weight: Vec<f32>,
}

/// A rotation deformer whose keyed pivot positions along [parameter] lie on a circle about [center] (in its
/// parent's space): with exact links on they are interpolated along that circle rather than its chords.
#[derive(Debug, Clone, PartialEq)]
pub struct Arc {
    pub deformer: usize,
    pub parameter: usize,
    pub center: [f32; 2],
}

/// A circle, or a capsule from [a] to [b], that simulated particles keep out of: in [deformer]'s space, between
/// [mesh]'s vertices as evaluated, or fixed in canvas space. Radii are canvas pixels.
#[derive(Debug, Clone, PartialEq)]
pub struct Collider {
    pub id: String,
    pub capsule: bool,
    pub deformer: Option<usize>,
    pub mesh: Option<usize>,
    pub vertex_a: usize,
    pub vertex_b: usize,
    pub a: [f32; 2],
    pub b: [f32; 2],
    pub radius_a: f32,
    pub radius_b: f32,
    pub friction: f32,
    /// `0` = Exclude, `1` = SideEnvelope, `2` = OneWayFloor, `3` = Contain, `4` = ForceField.
    pub mode: u8,
    pub stiffness: f32,
    pub restitution: f32,
    pub normal_angle: f32,
    pub open_arc_start: f32,
    pub open_arc_sweep: f32,
    pub inside: bool,
}

/// Freehand open/closed polyline barrier wall (`WALL` chunk).
#[derive(Debug, Clone, PartialEq)]
pub struct WallCollider {
    pub id: String,
    pub mesh: Option<usize>,
    pub vertex: usize,
    /// Canvas-space points (or local canvas offsets from `mesh[vertex]`), interleaved `[x0, y0, ...]`.
    pub points: Vec<f32>,
    pub open_segments: Vec<u32>,
    pub two_sided: bool,
    pub flip_normal: bool,
    pub friction: f32,
    pub stiffness: f32,
    pub restitution: f32,
    pub sim_mask: u32,
}

/// The runtime's advanced data: skeleton bones, exact links, skins, colliders and simulations.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Extensions {
    pub bone_header: Option<ExtensionHeader>,
    /// Bones the rig folded into keyforms, as rotations only skinning evaluates. Deformer index `n + i` (n the
    /// rig's deformer count) is virtual bone `i`; a parent is a rig deformer or an earlier virtual bone.
    pub virtual_bones: Vec<Deformer>,
    /// Deformers a host can attach things to, with their bone ids.
    pub bones: Vec<(usize, String)>,
    pub arcs: Vec<Arc>,
    pub skin_header: Option<ExtensionHeader>,
    pub skins: Vec<Skin>,
    pub collider_header: Option<ExtensionHeader>,
    pub colliders: Vec<Collider>,
    pub simulation_header: Option<ExtensionHeader>,
    pub simulations: Vec<Simulation>,
    /// Per simulation, the parameters it holds at their defaults and the physics groups it skips.
    pub simulation_overrides: Vec<(Vec<usize>, Vec<usize>)>,
    /// Sparse per-mesh touch policy overrides (`TOCH` chunk): `(mesh_index, policy)` where policy is
    /// `0 = PASSTHROUGH`, `1 = INTERACTIVE`, `2 = OCCLUDER`.
    pub touch_policies: Vec<(usize, u8)>,
    /// Optional AOT-compiled expression graph & state machine (`GRPH` chunk).
    pub graph: crate::graph::GraphProgram,
    /// Optional ArtMesh-as-Collider CCD surfaces (`MCOL` chunk).
    pub mesh_colliders: Vec<crate::mesh_collider::MeshCollider>,
    /// Optional freehand polyline barrier walls (`WALL` chunk).
    pub wall_colliders: Vec<WallCollider>,
    /// Optional embedded dynamic surfaces (video/screen/UI ArtMeshes, `SURF` chunk).
    pub surfaces: Vec<crate::surface::DynamicSurface>,
}

/// How a parameter panel groups and shows the parameters; it does not affect evaluation.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Gui {
    /// Values a parameter snaps to, ascending.
    pub snaps: Vec<(usize, Vec<f32>)>,
    /// Pairs of parameters shown as one two-dimensional control: horizontal, vertical.
    pub joysticks: Vec<(usize, usize)>,
    /// The group tree in pre-order; each node is followed by its children.
    pub nodes: Vec<GuiNode>,
}

#[derive(Debug, Clone, PartialEq)]
pub enum GuiLabel {
    None,
    Preset(String),
    Custom(u32),
}

#[derive(Debug, Clone, PartialEq)]
pub struct GuiNode {
    /// The parameter a leaf shows; `None` for a group.
    pub parameter: Option<usize>,
    pub id: String,
    pub name: String,
    pub open: bool,
    pub label: GuiLabel,
    pub children: usize,
}

/// What a physics input drives or an output reads: sideways or vertical travel, or tilt and segment angle.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PhysicsSource {
    X,
    Angle,
    /// Vertical travel, Cubism's Y; physics chunk version 2.
    Y,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PhysicsInput {
    pub parameter: usize,
    pub weight: f32,
    pub source: PhysicsSource,
    pub reflect: bool,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PhysicsOutput {
    pub parameter: usize,
    pub vertex: usize,
    pub scale: f32,
    pub weight: f32,
    pub source: PhysicsSource,
    pub reflect: bool,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PhysicsSegment {
    pub length: f32,
    pub mobility: f32,
    pub delay: f32,
    pub acceleration: f32,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Normalization {
    pub position_min: f32,
    pub position_default: f32,
    pub position_max: f32,
    pub angle_min: f32,
    pub angle_default: f32,
    pub angle_max: f32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PhysicsGroup {
    pub id: String,
    pub name: String,
    pub inputs: Vec<PhysicsInput>,
    pub outputs: Vec<PhysicsOutput>,
    pub segments: Vec<PhysicsSegment>,
    pub normalization: Normalization,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Segment {
    Linear { time: f32, value: f32 },
    Bezier { c1: (f32, f32), c2: (f32, f32), time: f32, value: f32 },
    Stepped { time: f32, value: f32 },
    InverseStepped { time: f32, value: f32 },
}

impl Segment {
    pub fn end(&self) -> (f32, f32) {
        match *self {
            Segment::Linear { time, value }
            | Segment::Bezier { time, value, .. }
            | Segment::Stepped { time, value }
            | Segment::InverseStepped { time, value } => (time, value),
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct Curve {
    pub parameter: usize,
    pub start_time: f32,
    pub start_value: f32,
    pub segments: Vec<Segment>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Clip {
    pub id: String,
    pub name: String,
    pub group: String,
    pub duration: f32,
    pub fps: f32,
    pub looping: bool,
    pub fade_in: Option<f32>,
    pub fade_out: Option<f32>,
    pub curves: Vec<Curve>,
    /// What the clip extensions chunk adds; empty without it.
    pub extras: ClipExtras,
}

/// What a non-parameter curve of a clip drives.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CurveTarget {
    /// The opacity of a part, set outright as Cubism sets it.
    PartOpacity(usize),
    /// The opacity of the whole rig.
    ModelOpacity,
    /// Multiplies the EyeBlink parameters while the clip plays.
    EyeBlink,
    /// Adds to the LipSync parameters while the clip plays.
    LipSync,
}

/// A clip curve on something other than a parameter, with fade times of its own (`None` takes the clip's).
#[derive(Debug, Clone, PartialEq)]
pub struct TargetCurve {
    pub target: CurveTarget,
    pub fade_in: Option<f32>,
    pub fade_out: Option<f32>,
    pub curve: Curve,
}

/// What `CEXT` adds to a clip: events, curves on parts, the rig and the blink and lip sync effects, and fade
/// times for the clip's own curves.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct ClipExtras {
    /// Events in time order: when, and the text the host receives.
    pub events: Vec<(f32, String)>,
    pub curves: Vec<TargetCurve>,
    /// Per parameter curve of the clip that has its own fades: the curve's index and its fade-in and fade-out.
    pub fades: Vec<(usize, Option<f32>, Option<f32>)>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Role {
    pub role: String,
    pub parameters: Vec<usize>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Rig {
    pub canvas: Canvas,
    pub parameters: Vec<Parameter>,
    pub deformers: Vec<Deformer>,
    pub bones: Vec<Bone>,
    pub parts: Vec<Part>,
    pub meshes: Vec<Mesh>,
    pub surface_slices: Vec<SurfaceSlice>,
    pub glues: Vec<Glue>,
    pub render: RenderGroup,
    pub textures: Vec<Texture>,
    /// Physics steps per second, or 0 for the runtime's default.
    pub physics_fps: f32,
    /// Initial physics gravity direction (Y up, Cubism default `[0.0, -1.0]`).
    pub physics_gravity: [f32; 2],
    /// Initial physics wind vector (Y up, Cubism default `[0.0, 0.0]`).
    pub physics_wind: [f32; 2],
    pub physics: Vec<PhysicsGroup>,
    pub clips: Vec<Clip>,
    pub roles: Vec<Role>,
    /// Parameter panel layout, when the file carries one.
    pub gui: Option<Gui>,
    /// Generator and other information as key-value pairs.
    pub meta: Vec<(String, String)>,
    /// Advanced data, off until a host enables it.
    pub extensions: Extensions,
    pub expressions: Vec<Expression>,
    /// Hit areas: id, name and the meshes they cover.
    pub hit_areas: Vec<(String, String, Vec<usize>)>,
    /// User data per mesh.
    pub user_data: Vec<(usize, String)>,
    /// Part poses and how long the shown part takes to fade in.
    pub poses: Vec<PoseGroup>,
    pub pose_fade_in: f32,
    /// Precomputed topological order over `deformers` (`0..deformers.len()`) and `bones` (`deformers.len()..`).
    pub transform_order: Vec<usize>,
}

impl Rig {
    /// Host mesh index for drawable [m] (resolves `SurfaceSlice` entries to their host mesh).
    #[inline]
    pub fn host_mesh_index(&self, m: usize) -> usize {
        self.meshes.get(m).and_then(|mesh| mesh.slice_of).unwrap_or(m)
    }

    /// Computes a topological evaluation order across [deformers] (`0..D`) and [bones] (`D..D+B`).
    pub fn compute_transform_order(deformers: &[Deformer], bones: &[Bone]) -> Result<Vec<usize>> {
        let d_len = deformers.len();
        let total = d_len + bones.len();
        if bones.is_empty() {
            return Ok((0..d_len).collect());
        }
        let mut order = Vec::with_capacity(total);
        // 0 = unvisited, 1 = visiting, 2 = done
        let mut state = vec![0u8; total];
        fn visit(idx: usize, deformers: &[Deformer], bones: &[Bone], state: &mut [u8], order: &mut Vec<usize>) -> Result<()> {
            match state[idx] {
                2 => return Ok(()),
                1 => return err("Transform hierarchy (deformers/bones) contains a cycle"),
                _ => {}
            }
            state[idx] = 1;
            let parent = if idx < deformers.len() {
                deformers[idx].parent
            } else {
                bones[idx - deformers.len()].parent
            };
            if let Some(p) = parent {
                if p < state.len() {
                    visit(p, deformers, bones, state, order)?;
                }
            }
            state[idx] = 2;
            order.push(idx);
            Ok(())
        }
        for i in 0..total {
            visit(i, deformers, bones, &mut state, &mut order)?;
        }
        Ok(order)
    }

    /// Deformer [i] counting the virtual bones after the rig's own.
    pub fn deformer_or_bone(&self, i: usize) -> &Deformer {
        self.deformers.get(i).unwrap_or_else(|| &self.extensions.virtual_bones[i - self.deformers.len()])
    }

    /// The rig's deformers and the virtual bones after them.
    pub fn deformer_count_with_bones(&self) -> usize {
        self.deformers.len() + self.extensions.virtual_bones.len()
    }

    pub fn read(bytes: &[u8]) -> Result<Rig> {
        Rig::read_with(bytes, false)
    }

    /// Reads version 1 or 2; with [verify_crc], chunks that carry a CRC are checked against it.
    pub fn read_with(bytes: &[u8], verify_crc: bool) -> Result<Rig> {
        if bytes.len() < 12 || &bytes[..8] != b"P2LRT   " {
            return err("Not a .p2lrt rig");
        }
        let version = u32::from_le_bytes(bytes[8..12].try_into().unwrap());
        let mut rig = if version == 1 {
            Reader::new(bytes, None).rig()?
        } else if version & 0xFFFF == 2 {
            read_chunks(bytes, verify_crc)?
        } else {
            return err(format!("Unsupported .p2lrt version {}", version & 0xFFFF));
        };
        rig.validate()?;
        rig.lift_legacy_glues()?;
        Ok(rig)
    }

    /// Extensions refer to rotation deformers and to meshes whose vertices they weigh.
    fn validate_extensions(&self) -> Result<()> {
        let rotation = |d: usize| matches!(self.deformer_or_bone(d).kind, DeformerKind::Rotation { .. });
        for arc in &self.extensions.arcs {
            if !matches!(&self.deformer_or_bone(arc.deformer).kind, DeformerKind::Rotation { pivot: Some(g), .. } if g.axes.len() == 1 && g.axes[0].parameter == arc.parameter) {
                return err(format!("Arc on {} is not a rotation keyed on its parameter alone", self.deformer_or_bone(arc.deformer).id));
            }
        }
        for skin in &self.extensions.skins {
            let mesh = &self.meshes[skin.mesh];
            let parent_is_bone = mesh.parent.is_some_and(|p| rotation(p) && skin.bones.contains(&p));
            if !parent_is_bone || skin.bones.iter().any(|b| !rotation(*b)) {
                return err(format!("Skin of {} must hang from one of its bones, all rotations", mesh.id));
            }
            if !skin.from.is_empty() && skin.from.len() != mesh.vertex_count() {
                return err(format!("Skin weights of {} do not match its vertices", mesh.id));
            }
        }
        for c in &self.extensions.colliders {
            if let Some(m) = c.mesh {
                if c.vertex_a.max(c.vertex_b) >= self.meshes[self.host_mesh_index(m)].vertex_count() {
                    return err(format!("Collider {} rides vertices its mesh does not have", c.id));
                }
            }
        }
        for sim in &self.extensions.simulations {
            let particles = sim.particles();
            let last = sim.targets.last().map_or(0, |(m, first)| first + self.meshes[self.host_mesh_index(*m)].vertex_count());
            if last != particles || sim.targets.iter().enumerate().any(|(k, (m, first))| sim.targets.get(k + 1).map_or(false, |(_, next)| next - first != self.meshes[self.host_mesh_index(*m)].vertex_count())) {
                return err("A simulation's targets do not match their meshes");
            }
            if sim.anchors.iter().flatten().any(|(m, v)| *m >= self.meshes.len() || *v >= self.meshes[self.host_mesh_index(*m)].vertex_count()) {
                return err("A simulation pins to a vertex the rig does not have");
            }
            for (_, keys, offsets) in &sim.statics {
                if offsets.iter().any(|(m, per)| per.iter().any(|o| o.len() != self.meshes[self.host_mesh_index(*m)].vertex_count() * 2) || per.len() != keys.len()) {
                    return err("A simulation's static offsets do not match their meshes");
                }
            }
        }
        Ok(())
    }

    /// Checks that hold across sections: glue pairs and keyform offsets against their meshes' vertices.
    fn validate(&self) -> Result<()> {
        for g in &self.glues {
            for p in &g.pairs {
                if p.a >= self.meshes[g.mesh_a].vertex_count() || p.b >= self.meshes[g.mesh_b].vertex_count() {
                    return err(format!("Glue {} pairs a vertex its meshes do not have", g.id));
                }
            }
        }
        for mesh in &self.meshes {
            if let (Some(g), Some(offsets)) = (&mesh.geometry, &mesh.offsets) {
                if offsets.cells.iter().any(|(_, d)| !d.is_empty() && d.len() != g.positions.len()) {
                    return err(format!("Offsets of mesh {} do not match its vertices", mesh.id));
                }
            }
        }
        Ok(())
    }

    /// Lifts historical cross-mesh `GLUE` records at load time into per-mesh independent
    /// [DeformInfluence] (`WEIGHTED_SUM`) entries via exact symbolic linear expansion,
    /// then clears `self.glues` so runtime evaluation has zero cross-mesh dependencies.
    pub fn lift_legacy_glues(&mut self) -> Result<()> {
        if self.glues.is_empty() {
            return Ok(());
        }
        const WEIGHT_EPS: f32 = 1e-7;

        #[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord)]
        struct TermKey {
            origin_mesh: usize,
            origin_vertex: usize,
            channel_ids: Vec<usize>,
        }

        fn expr_of(
            state: &mut BTreeMap<usize, BTreeMap<usize, BTreeMap<TermKey, f32>>>,
            mesh_idx: usize,
            vertex: usize,
        ) -> BTreeMap<TermKey, f32> {
            state
                .entry(mesh_idx)
                .or_default()
                .entry(vertex)
                .or_insert_with(|| {
                    let mut m = BTreeMap::new();
                    m.insert(TermKey { origin_mesh: mesh_idx, origin_vertex: vertex, channel_ids: Vec::new() }, 1.0);
                    m
                })
                .clone()
        }

        fn merge_into(target: &mut BTreeMap<TermKey, f32>, key: TermKey, delta: f32) {
            if delta.abs() < WEIGHT_EPS {
                return;
            }
            if let Some(prev) = target.get_mut(&key) {
                let next = *prev + delta;
                if next.abs() < WEIGHT_EPS {
                    target.remove(&key);
                } else {
                    *prev = next;
                }
            } else {
                target.insert(key, delta);
            }
        }

        let glues = std::mem::take(&mut self.glues);
        let mut dynamic_channels: Vec<Grid<f32>> = Vec::new();
        let mut state: BTreeMap<usize, BTreeMap<usize, BTreeMap<TermKey, f32>>> = BTreeMap::new();

        for glue in &glues {
            if glue.mesh_a >= self.meshes.len() || glue.mesh_b >= self.meshes.len() {
                continue;
            }
            let vert_count_a = self.meshes[glue.mesh_a].vertex_count();
            let vert_count_b = self.meshes[glue.mesh_b].vertex_count();
            if vert_count_a == 0 || vert_count_b == 0 || glue.pairs.is_empty() {
                continue;
            }

            let dynamic_track = glue
                .channels
                .iter()
                .find(|(ch, _)| *ch == Channel::GlueIntensity)
                .and_then(|(_, grid)| scalar_grid_from_channel(grid));
            let dynamic_channel_id = if let Some(track) = dynamic_track {
                dynamic_channels.push(track);
                Some(dynamic_channels.len() - 1)
            } else {
                None
            };
            let static_intensity = if dynamic_channel_id.is_none() { glue.intensity } else { 1.0 };
            if dynamic_channel_id.is_none() && static_intensity.abs() < WEIGHT_EPS {
                continue;
            }

            for pair in &glue.pairs {
                if pair.a >= vert_count_a || pair.b >= vert_count_b {
                    continue;
                }
                if pair.weight_a.abs() < WEIGHT_EPS && pair.weight_b.abs() < WEIGHT_EPS {
                    continue;
                }

                // Snapshot both sides before mutating either (simultaneous read semantics).
                let snap_a = expr_of(&mut state, glue.mesh_a, pair.a);
                let snap_b = expr_of(&mut state, glue.mesh_b, pair.b);

                let mut apply_update = |target_mesh: usize,
                                        target_vertex: usize,
                                        self_snap: &BTreeMap<TermKey, f32>,
                                        other_snap: &BTreeMap<TermKey, f32>,
                                        weight: f32| {
                    if weight.abs() < WEIGHT_EPS {
                        return;
                    }
                    let mut next: BTreeMap<TermKey, f32> = BTreeMap::new();
                    if let Some(ch_id) = dynamic_channel_id {
                        // P_next = P_self + w * I * P_other - w * I * P_self
                        for (k, &w) in self_snap {
                            merge_into(&mut next, k.clone(), w);
                        }
                        for (k, &w) in other_snap {
                            let mut next_ch = k.channel_ids.clone();
                            next_ch.push(ch_id);
                            next_ch.sort_unstable();
                            merge_into(
                                &mut next,
                                TermKey { origin_mesh: k.origin_mesh, origin_vertex: k.origin_vertex, channel_ids: next_ch },
                                w * weight,
                            );
                        }
                        for (k, &w) in self_snap {
                            let mut next_ch = k.channel_ids.clone();
                            next_ch.push(ch_id);
                            next_ch.sort_unstable();
                            merge_into(
                                &mut next,
                                TermKey { origin_mesh: k.origin_mesh, origin_vertex: k.origin_vertex, channel_ids: next_ch },
                                -w * weight,
                            );
                        }
                    } else {
                        let f = weight * static_intensity;
                        let inv_f = 1.0 - f;
                        for (k, &w) in self_snap {
                            merge_into(&mut next, k.clone(), w * inv_f);
                        }
                        for (k, &w) in other_snap {
                            merge_into(&mut next, k.clone(), w * f);
                        }
                    }
                    state.entry(target_mesh).or_default().insert(target_vertex, next);
                };

                apply_update(glue.mesh_a, pair.a, &snap_a, &snap_b, pair.weight_a);
                apply_update(glue.mesh_b, pair.b, &snap_b, &snap_a, pair.weight_b);
            }
        }

        if state.is_empty() {
            return Ok(());
        }

        let mut lifted_per_mesh: Vec<(usize, Vec<DeformInfluence>)> = Vec::with_capacity(state.len());
        for (&mesh_idx, by_vertex) in &state {
            let mut buckets: BTreeMap<(usize, Vec<usize>), Vec<(usize, usize, f32)>> = BTreeMap::new();
            for (&v, terms) in by_vertex {
                for (key, &weight) in terms {
                    if key.origin_mesh == mesh_idx && key.origin_vertex == v {
                        continue;
                    }
                    if weight.abs() < WEIGHT_EPS {
                        continue;
                    }
                    buckets
                        .entry((key.origin_mesh, key.channel_ids.clone()))
                        .or_default()
                        .push((v, key.origin_vertex, weight));
                }
            }
            if buckets.is_empty() {
                continue;
            }
            let mut lifted = Vec::with_capacity(buckets.len());
            for ((origin_mesh, channel_ids), all_entries) in buckets {
                let src_mesh = &self.meshes[origin_mesh];
                let Some(src_geo) = &src_mesh.geometry else { continue };
                let src_base = &src_geo.positions;
                let tracks: Vec<Grid<f32>> = channel_ids.iter().map(|&id| dynamic_channels[id].clone()).collect();
                let layers = partition_unique_lift_vertices(&all_entries);
                for entries in layers {
                    let count = entries.len();
                    let mut vertex_indices = Vec::with_capacity(count);
                    let mut weights = Vec::with_capacity(count);
                    let mut rest_positions = Vec::with_capacity(count * 2);
                    let mut origin_vertices = Vec::with_capacity(count);
                    for &(target_v, origin_v, w) in &entries {
                        vertex_indices.push(target_v as u32);
                        weights.push(w);
                        origin_vertices.push(origin_v);
                        let src_idx = origin_v * 2;
                        if src_idx + 1 < src_base.len() {
                            rest_positions.push(src_base[src_idx]);
                            rest_positions.push(src_base[src_idx + 1]);
                        } else {
                            rest_positions.push(0.0);
                            rest_positions.push(0.0);
                        }
                    }
                    let local_offsets = slice_lift_offsets(src_mesh.offsets.as_ref(), &origin_vertices)?;
                    let local_shapes = slice_lift_shapes(&src_mesh.shapes, &origin_vertices);
                    lifted.push(DeformInfluence {
                        source: InfluenceSource::DeformerChain(src_mesh.parent),
                        blend_mode: InfluenceBlendMode::WeightedSum,
                        intensity: 1.0,
                        weights,
                        vertex_indices,
                        intensity_channels: tracks.clone(),
                        intensity_modulators: Vec::new(),
                        source_rest_positions: Some(rest_positions),
                        local_offsets,
                        local_shapes,
                    });
                }
            }
            if !lifted.is_empty() {
                lifted_per_mesh.push((mesh_idx, lifted));
            }
        }

        for (mesh_idx, lifted) in lifted_per_mesh {
            self.meshes[mesh_idx].influences.extend(lifted);
        }
        Ok(())
    }

    pub fn parameter(&self, id: &str) -> Option<usize> {
        self.parameters.iter().position(|p| p.id == id)
    }

    pub fn mesh(&self, id: &str) -> Option<usize> {
        self.meshes.iter().position(|m| m.id == id)
    }

    /// Every parameter at its default.
    pub fn defaults(&self) -> Vec<f32> {
        self.parameters.iter().map(|p| p.default).collect()
    }
}

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
    // Counts of what references may point at, checked as they are read.
    parameters: usize,
    deformers: usize,
    parts: usize,
    meshes: usize,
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
    fn new(bytes: &'a [u8], strings: Option<&'a [String]>) -> Self {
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
    fn u8(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }
    fn u16(&mut self) -> Result<u16> {
        Ok(u16::from_le_bytes(self.take(2)?.try_into().unwrap()))
    }
    fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }
    fn i32(&mut self) -> Result<i32> {
        Ok(i32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }
    fn f32(&mut self) -> Result<f32> {
        let v = f32::from_le_bytes(self.take(4)?.try_into().unwrap());
        if !v.is_finite() {
            return err("Non-finite value in the rig");
        }
        Ok(v)
    }
    fn bool(&mut self) -> Result<bool> {
        Ok(self.u8()? != 0)
    }
    fn rgb(&mut self) -> Result<Rgb> {
        Ok([self.f32()?, self.f32()?, self.f32()?])
    }
    /// A count of items each at least [min_size] bytes, bounded by what remains.
    fn count(&mut self, min_size: usize) -> Result<usize> {
        let n = self.u32()? as usize;
        if n.saturating_mul(min_size.max(1)) > self.bytes.len() - self.at {
            return err(format!("Count {} exceeds the rig at byte {}", n, self.at));
        }
        Ok(n)
    }
    fn str(&mut self) -> Result<String> {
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
    fn floats(&mut self) -> Result<Vec<f32>> {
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
    fn end(&self, tag: &str) -> Result<()> {
        if self.at != self.bytes.len() {
            return err(format!("Chunk {} has {} bytes its records do not cover", tag, self.bytes.len() - self.at));
        }
        Ok(())
    }
    fn index(&mut self, limit: usize, what: &str) -> Result<usize> {
        let i = self.u32()? as usize;
        if i >= limit {
            return err(format!("Invalid {} reference {}", what, i));
        }
        Ok(i)
    }
    fn optional(&mut self, limit: usize, what: &str) -> Result<Option<usize>> {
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

    fn rig(&mut self) -> Result<Rig> {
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

    fn canvas(&mut self) -> Result<Canvas> {
        Ok(Canvas {
            width: self.f32()?,
            height: self.f32()?,
            origin_x: self.f32()?,
            origin_y: self.f32()?,
            pixels_per_unit: Some(self.f32()?).filter(|v| *v >= 0.0),
        })
    }

    fn parameters(&mut self) -> Result<Vec<Parameter>> {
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
    fn deformers(&mut self, count: usize) -> Result<Vec<Deformer>> {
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

    fn native_bones(&mut self) -> Result<Vec<Bone>> {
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

    fn influences(&mut self, host_mesh_count: usize, bone_count: usize, meshes: &mut [Mesh]) -> Result<()> {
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

    fn surface_slices(&mut self, host_mesh_count: usize) -> Result<Vec<SurfaceSlice>> {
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

    fn glues(&mut self) -> Result<Vec<Glue>> {
        let n = self.count(1)?;
        (0..n).map(|_| self.glue()).collect()
    }

    fn physics(&mut self, version: u16) -> Result<(f32, [f32; 2], [f32; 2], Vec<PhysicsGroup>)> {
        let fps = self.f32()?;
        let (gravity, wind) = if version >= 3 {
            ([self.f32()?, self.f32()?], [self.f32()?, self.f32()?])
        } else {
            ([0.0, -1.0], [0.0, 0.0])
        };
        let n = self.count(1)?;
        Ok((fps, gravity, wind, (0..n).map(|_| self.physics_group()).collect::<Result<Vec<_>>>()?))
    }

    fn clips(&mut self) -> Result<Vec<Clip>> {
        let n = self.count(1)?;
        (0..n).map(|_| self.clip()).collect()
    }

    fn roles(&mut self) -> Result<Vec<Role>> {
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
    fn textures(&mut self) -> Result<Vec<Texture>> {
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

    fn gui(&mut self) -> Result<Gui> {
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
    fn bones(&mut self, ext: &mut Extensions) -> Result<()> {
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
    fn skins(&mut self, ext: &mut Extensions) -> Result<()> {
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
    fn colliders(&mut self, ext: &mut Extensions, version: u16) -> Result<()> {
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
    fn simulations(&mut self, ext: &mut Extensions, physics_groups: usize, version: u16) -> Result<()> {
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

    fn expressions(&mut self) -> Result<Vec<Expression>> {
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

    fn hit_areas(&mut self) -> Result<Vec<(String, String, Vec<usize>)>> {
        let n = self.count(12)?;
        (0..n)
            .map(|_| {
                let (id, name) = (self.str()?, self.str()?);
                let count = self.count(4)?;
                Ok((id, name, (0..count).map(|_| self.index(self.meshes, "mesh")).collect::<Result<Vec<_>>>()?))
            })
            .collect()
    }

    fn graph(&mut self) -> Result<crate::graph::GraphProgram> {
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
    fn poses(&mut self) -> Result<(f32, Vec<PoseGroup>)> {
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

    fn user_data(&mut self) -> Result<Vec<(usize, String)>> {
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

    fn meta(&mut self) -> Result<Vec<(String, String)>> {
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

    fn part(&mut self) -> Result<Part> {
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

    fn mesh(&mut self) -> Result<Mesh> {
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

    fn group(&mut self, depth: usize) -> Result<RenderGroup> {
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
    fn clip_extras(&mut self, clips: &mut [Clip]) -> Result<()> {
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

/// Reads a version 2 file: the core chunks into a [Rig], unknown optional chunks skipped.
fn read_chunks(bytes: &[u8], verify_crc: bool) -> Result<Rig> {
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

fn scalar_grid_from_channel(grid: &Grid<ChannelValue>) -> Option<Grid<f32>> {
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

fn partition_unique_lift_vertices(entries: &[(usize, usize, f32)]) -> Vec<Vec<(usize, usize, f32)>> {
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

fn slice_lift_offsets(grid: Option<&Grid<Vec<f32>>>, origin_vertices: &[usize]) -> Result<Option<Grid<Vec<f32>>>> {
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

fn slice_lift_shapes(bindings: &[Binding<MeshShape>], origin_vertices: &[usize]) -> Vec<Binding<MeshShape>> {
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
