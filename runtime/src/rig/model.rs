//! In-memory `.p2lrt` rig data structures, keyform grids, extensions, and animation records.

use super::{err, Error, Result};
use crate::expression::Expression;
use crate::pose::PoseGroup;
use crate::sim::Simulation;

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

pub(super) const CHANNELS: [Channel; 7] = [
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
