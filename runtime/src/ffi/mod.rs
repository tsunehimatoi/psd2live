//! The C ABI module. A model holds what one `.p2lrt` file (or, with `cubism-host`, a Cubism `.moc3` /
//! `.model3.json` bundle) defines, read-only and shared; each rig handle holds one character's state.
//! Every function tolerates a null handle and catches panics before crossing the C boundary.

use crate::advanced::Advanced;
use crate::behavior::Behaviors;
use crate::clip::{Effects, Player};
use crate::eval::Evaluator;
use crate::expression::ExpressionPlayer;
use crate::hit::{AlphaMask, DEFAULT_ALPHA_THRESHOLD};
use crate::physics::Physics;
use crate::pose::PosePlayer;
use crate::rig::{Child, Composite, CurveTarget, GuiLabel, RenderGroup, RenderNode, Rig, TextureKind};
use std::any::Any;
use std::cell::OnceCell;
use std::collections::HashMap;
use std::ffi::{c_char, CStr, CString};
use std::panic::{self, AssertUnwindSafe};
use std::path::Path;
use std::ptr;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};

/// The ABI version, `p2l_abi_version`: the major changes when a function changes or goes, the minor when
/// functions are added. Kept equal to `P2L_ABI_VERSION_MAJOR` / `_MINOR` in the header.
pub const ABI_MAJOR: u32 = 1;
pub const ABI_MINOR: u32 = 10;

pub use crate::gpu::{GlGetProcAddress, VulkanInit};

/// `p2l_model_kind` values.
pub const MODEL_NONE: i32 = 0;
pub const MODEL_P2LRT: i32 = 1;
pub const MODEL_CUBISM: i32 = 2;

/// `p2l_update_stages` bits: the layers an update runs, in this order but for the graph, which follows the clips.
pub const STAGE_CLIPS: u32 = 1;
pub const STAGE_EXPRESSIONS: u32 = 2;
pub const STAGE_BEHAVIORS: u32 = 4;
pub const STAGE_POSES: u32 = 8;
pub const STAGE_PHYSICS: u32 = 16;
pub const STAGE_SIM: u32 = 32;
pub const STAGE_GRAPH: u32 = 64;
pub const STAGE_ALL: u32 = 127;

/// `p2l_render` flags: straight (not premultiplied) output, and drawing over what the image holds.
pub const RENDER_STRAIGHT: u32 = 1;
pub const RENDER_KEEP: u32 = 2;

/// `p2l_mesh_changes` bits: whether the mesh draws, what changed since the evaluation before the last, and whether the
/// mesh is out of effect, so that it masks nothing.
pub const MESH_VISIBLE: u32 = 1;
pub const MESH_VISIBILITY_CHANGED: u32 = 2;
pub const MESH_OPACITY_CHANGED: u32 = 4;
pub const MESH_DRAW_ORDER_CHANGED: u32 = 8;
pub const MESH_RENDER_ORDER_CHANGED: u32 = 16;
pub const MESH_VERTICES_CHANGED: u32 = 32;
pub const MESH_COLORS_CHANGED: u32 = 64;
pub const MESH_INACTIVE: u32 = 128;

/// How many clip layers a rig can play at once.
pub const MAX_LAYERS: u32 = 16;

/// `p2l_parameter_flags` bits.
pub const PARAMETER_REPEAT: u32 = 1;
pub const PARAMETER_BLEND_SHAPE: u32 = 2;

/// `p2l_part_flags` bits.
pub const PART_VISIBLE: u32 = 1;
pub const PART_SKETCH: u32 = 2;

/// Load flag: check the CRC of every chunk that carries one.
pub const LOAD_VERIFY_CRC: u32 = 1;

/// `p2l_clear_overrides` flags: which host override layers to clear.
pub const OVERRIDE_PARAMETERS: u32 = 1;
pub const OVERRIDE_OPACITY: u32 = 2;
pub const OVERRIDE_COLORS: u32 = 4;
pub const OVERRIDE_DRAW_ORDER: u32 = 8;
pub const OVERRIDE_TOUCH: u32 = 16;
pub const OVERRIDE_ALL: u32 = 31;

/// How an isolated part's group composites, as the render tree (or else the part) gives it.
pub(crate) struct Group {
    pub(crate) blend: i32,
    pub(crate) alpha_blend: i32,
    pub(crate) invert_mask: bool,
    /// The meshes masking the group, the masking parts' meshes included.
    pub(crate) masks: Vec<u32>,
}

/// Monotonic unique ID assigned to each `Model` so GPU texture caches never alias freed addresses.
static NEXT_MODEL_ID: AtomicU64 = AtomicU64::new(1);

/// Rigs created so far, so each after the first blinks on its own seed.
static INSTANCES: AtomicU32 = AtomicU32::new(0);

/// What every rig loaded from one file shares, read-only: the rig and the strings and indices handed out about it.
pub struct Model {
    #[cfg_attr(not(p2l_has_gpu_backend), allow(dead_code))]
    pub(crate) id: u64,
    pub(crate) rig: Rig,
    #[cfg(feature = "cubism-host")]
    pub(super) cubism: Option<crate::cubism::CubismModelData>,
    /// Fitted skinning for each SKIN/EXACT_LINKS combination, initialized by a host's preparation thread.
    pub(super) skinning: [std::sync::OnceLock<Arc<crate::advanced::PreparedSkinning>>; 4],
    /// Static per-model evaluation plan (precomputed inverse bind matrices and parameter dependency tables),
    /// shared read-only across all rig handles created from this model.
    eval_plan: std::sync::OnceLock<Arc<crate::eval::EvalPlan>>,
    pub(super) parameter_ids: Vec<CString>,
    pub(super) parameter_names: Vec<CString>,
    pub(super) mesh_ids: Vec<CString>,
    pub(super) mesh_names: Vec<CString>,
    pub(super) clip_ids: Vec<CString>,
    pub(super) clip_names: Vec<CString>,
    pub(super) clip_groups: Vec<CString>,
    pub(super) clip_sounds: Vec<CString>,
    pub(super) texture_uris: Vec<CString>,
    pub(super) bone_ids: Vec<CString>,
    pub(super) expression_ids: Vec<CString>,
    pub(super) expression_names: Vec<CString>,
    pub(super) hit_area_ids: Vec<CString>,
    pub(super) hit_area_names: Vec<CString>,
    pub(super) user_data: Vec<CString>,
    pub(super) part_ids: Vec<CString>,
    pub(super) part_names: Vec<CString>,
    pub(super) gui_ids: Vec<CString>,
    pub(super) gui_names: Vec<CString>,
    pub(super) gui_presets: Vec<CString>,
    pub(super) meta_keys: Vec<CString>,
    pub(super) meta_values: Vec<CString>,
    pub(super) layout: Vec<(CString, f32)>,
    /// Per clip, the text of each of its events.
    pub(super) event_values: Vec<Vec<CString>>,
    /// Compiled graph input names and state machine / state IDs.
    pub(super) graph_input_names: Vec<CString>,
    pub(super) sm_ids: Vec<CString>,
    pub(super) sm_state_ids: Vec<Vec<CString>>,
    /// Embedded dynamic surface IDs and O(1) mesh->surface index lookup (-1 for regular meshes).
    pub(super) surface_ids: Vec<CString>,
    pub(crate) mesh_surface: Vec<i32>,
    /// Each embedded PNG page decoded once, on the first render that needs it.
    pub(crate) decoded: Vec<std::sync::OnceLock<Option<crate::png::Image>>>,
    /// Lazy 1-bit alpha masks extracted on demand for pixel-accurate hit testing and tight occupied rects.
    alpha_masks: Vec<std::sync::OnceLock<Option<AlphaMask>>>,
    /// Per mesh, the hit area it belongs to, or -1 (pass-through by default).
    pub(super) mesh_hit_area: Vec<i32>,
    /// Per mesh, the default touch policy derived from hit areas.
    default_touch_policies: Vec<u8>,
    /// Per mesh, the part holding it, or -1.
    pub(super) mesh_part: Vec<i32>,
    /// Per part, the part holding it, or -1.
    pub(super) part_parent: Vec<i32>,
    pub(crate) groups: Vec<Group>,
    pub(super) blink_parameters: Vec<usize>,
    /// Lazy O(1) ID-to-index maps (first match wins, identical to linear scan).
    pub(super) parameter_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) clip_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) mesh_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) part_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) bone_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) expression_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) hit_area_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) graph_input_name_map: OnceLock<HashMap<Box<[u8]>, u32>>,
    pub(super) surface_id_map: OnceLock<HashMap<Box<[u8]>, u32>>,
}

fn c_string(text: &str) -> CString {
    CString::new(text.replace('\0', "")).unwrap()
}

fn c_strings<'a>(texts: impl Iterator<Item = &'a String>) -> Vec<CString> {
    texts.map(|t| c_string(t)).collect()
}

impl Model {
    /// Lazily extracts a compact 1-bit alpha mask for embedded PNG page [page].
    pub(super) fn alpha_mask_for_page(&self, page: usize) -> Option<&AlphaMask> {
        let lock = self.alpha_masks.get(page)?;
        lock.get_or_init(|| {
            let tex = self.rig.textures.get(page)?;
            if tex.kind != TextureKind::Png || tex.data.is_empty() {
                return None;
            }
            let img = self.decoded.get(page)?.get_or_init(|| crate::png::decode(&tex.data)).as_ref()?;
            AlphaMask::from_image(img, DEFAULT_ALPHA_THRESHOLD)
        })
        .as_ref()
    }

    pub fn new(rig: Rig) -> Model {
        #[cfg(feature = "cubism-host")]
        return Self::with_cubism(rig, None);
        #[cfg(not(feature = "cubism-host"))]
        return Self::build(rig, Vec::new(), Vec::new());
    }

    #[cfg(feature = "cubism-host")]
    pub fn with_cubism(rig: Rig, cubism: Option<crate::cubism::CubismModelData>) -> Model {
        let clip_sounds = cubism
            .as_ref()
            .map(|c| c.clip_sounds.clone())
            .unwrap_or_default();
        let layout = cubism
            .as_ref()
            .map(|c| c.layout.clone())
            .unwrap_or_default();
        let mut model = Self::build(rig, clip_sounds, layout);
        model.cubism = cubism;
        model
    }

    fn build(rig: Rig, mut clip_sounds: Vec<CString>, layout: Vec<(CString, f32)>) -> Model {
        while clip_sounds.len() < rig.clips.len() {
            clip_sounds.push(c_string(""));
        }
        let mut mesh_part = vec![-1; rig.meshes.len()];
        let mut part_parent = vec![-1; rig.parts.len()];
        for (p, part) in rig.parts.iter().enumerate() {
            for child in &part.children {
                match *child {
                    Child::Mesh(m) => mesh_part[m] = p as i32,
                    Child::Part(c) => part_parent[c] = p as i32,
                }
            }
        }
        // The part's own composite, unless the render tree gives its group one.
        let mut composites: Vec<&Composite> = rig.parts.iter().map(|p| &p.composite).collect();
        fn from_tree<'a>(g: &'a RenderGroup, out: &mut Vec<&'a Composite>) {
            if let (Some(p), Some(c)) = (g.part, &g.composite) {
                if let Some(slot) = out.get_mut(p) {
                    *slot = c;
                }
            }
            for child in &g.children {
                if let RenderNode::Group(child) = child {
                    from_tree(child, out);
                }
            }
        }
        from_tree(&rig.render, &mut composites);
        let groups = composites
            .iter()
            .map(|c| {
                let mut masks: Vec<u32> = c.masked_by.iter().map(|m| *m as u32).collect();
                for &p in &c.masked_by_parts {
                    for m in part_meshes(&rig, p) {
                        if !masks.contains(&(m as u32)) {
                            masks.push(m as u32);
                        }
                    }
                }
                Group { blend: c.blend as i32, alpha_blend: c.alpha_blend as i32, invert_mask: c.invert_mask, masks }
            })
            .collect();
        let mut user_data = vec![String::new(); rig.meshes.len()];
        for (m, text) in &rig.user_data {
            user_data[*m] = text.clone();
        }
        let (mesh_hit_area, default_touch_policies) = crate::hit::build_mesh_touch_maps(&rig);
        let mut mesh_surface = vec![-1i32; rig.meshes.len()];
        for (si, surf) in rig.extensions.surfaces.iter().enumerate() {
            if surf.mesh < mesh_surface.len() {
                mesh_surface[surf.mesh] = si as i32;
            }
        }
        let gui = rig.gui.as_ref();
        let gui_nodes = gui.map_or(&[][..], |g| &g.nodes[..]);
        Model {
            id: NEXT_MODEL_ID.fetch_add(1, Ordering::Relaxed),
            #[cfg(feature = "cubism-host")]
            cubism: None,
            skinning: std::array::from_fn(|_| std::sync::OnceLock::new()),
            eval_plan: std::sync::OnceLock::new(),
            parameter_ids: c_strings(rig.parameters.iter().map(|p| &p.id)),
            parameter_names: c_strings(rig.parameters.iter().map(|p| &p.name)),
            mesh_ids: c_strings(rig.meshes.iter().map(|m| &m.id)),
            mesh_names: c_strings(rig.meshes.iter().map(|m| &m.name)),
            clip_ids: c_strings(rig.clips.iter().map(|c| &c.id)),
            clip_names: c_strings(rig.clips.iter().map(|c| &c.name)),
            clip_groups: c_strings(rig.clips.iter().map(|c| &c.group)),
            clip_sounds,
            texture_uris: c_strings(rig.textures.iter().map(|t| &t.uri)),
            bone_ids: c_strings(rig.extensions.bones.iter().map(|(_, id)| id)),
            expression_ids: c_strings(rig.expressions.iter().map(|e| &e.id)),
            expression_names: c_strings(rig.expressions.iter().map(|e| &e.name)),
            hit_area_ids: c_strings(rig.hit_areas.iter().map(|h| &h.0)),
            hit_area_names: c_strings(rig.hit_areas.iter().map(|h| &h.1)),
            user_data: c_strings(user_data.iter()),
            part_ids: c_strings(rig.parts.iter().map(|p| &p.id)),
            part_names: c_strings(rig.parts.iter().map(|p| &p.name)),
            gui_ids: c_strings(gui_nodes.iter().map(|n| &n.id)),
            gui_names: c_strings(gui_nodes.iter().map(|n| &n.name)),
            gui_presets: gui_nodes.iter().map(|n| c_string(if let GuiLabel::Preset(p) = &n.label { p } else { "" })).collect(),
            meta_keys: c_strings(rig.meta.iter().map(|(k, _)| k)),
            meta_values: c_strings(rig.meta.iter().map(|(_, v)| v)),
            layout,
            event_values: rig.clips.iter().map(|c| c_strings(c.extras.events.iter().map(|(_, v)| v))).collect(),
            graph_input_names: c_strings(rig.extensions.graph.inputs.iter().map(|(n, _)| n)),
            sm_ids: c_strings(rig.extensions.graph.machines.iter().map(|m| &m.id)),
            sm_state_ids: rig.extensions.graph.machines.iter().map(|m| c_strings(m.states.iter().map(|s| &s.id))).collect(),
            surface_ids: c_strings(rig.extensions.surfaces.iter().map(|s| &s.id)),
            mesh_surface,
            decoded: rig.textures.iter().map(|_| std::sync::OnceLock::new()).collect(),
            alpha_masks: rig.textures.iter().map(|_| std::sync::OnceLock::new()).collect(),
            mesh_hit_area,
            default_touch_policies,
            blink_parameters: rig
                .roles
                .iter()
                .filter(|r| r.role == "EyeBlink")
                .flat_map(|r| r.parameters.iter().copied())
                .collect(),
            mesh_part,
            part_parent,
            groups,
            rig,
            parameter_id_map: OnceLock::new(),
            clip_id_map: OnceLock::new(),
            mesh_id_map: OnceLock::new(),
            part_id_map: OnceLock::new(),
            bone_id_map: OnceLock::new(),
            expression_id_map: OnceLock::new(),
            hit_area_id_map: OnceLock::new(),
            graph_input_name_map: OnceLock::new(),
            surface_id_map: OnceLock::new(),
        }
    }
}

/// The meshes under [part], however deep.
fn part_meshes(rig: &Rig, part: usize) -> Vec<usize> {
    let mut out = Vec::new();
    let mut stack = vec![part];
    let mut seen = vec![false; rig.parts.len()];
    while let Some(p) = stack.pop() {
        if p >= seen.len() || std::mem::replace(&mut seen[p], true) {
            continue;
        }
        for child in &rig.parts[p].children {
            match *child {
                Child::Mesh(m) => out.push(m),
                Child::Part(c) => stack.push(c),
            }
        }
    }
    out
}

/// One clip layer: its player, the priority of what it plays, and its weight over the layers below.
pub(super) struct Layer {
    pub(super) player: Player,
    pub(super) priority: u32,
    pub(super) weight: f32,
}

impl Layer {
    pub(super) fn new() -> Layer {
        Layer { player: Player::new(), priority: 0, weight: 1.0 }
    }
}

pub(super) type Colors = ([f32; 3], [f32; 3]);

/// Resolution-independent whole-body elastic spring driven by desktop drag acceleration & landing impulse.
/// Zero-cost when settled (skipped by a single `active` flag check).
#[derive(Default, Clone, Copy)]
pub(super) struct ExternalSpring {
    /// Current normalized elastic displacement (x: lateral sway, y: vertical squash/rebound).
    pos: [f32; 2],
    vel: [f32; 2],
    /// Pending frame acceleration (canvas-height normalized, cleared after each update).
    accel: [f32; 2],
    pub(super) active: bool,
}

impl ExternalSpring {
    pub(super) fn inject(&mut self, accel_x: f32, accel_y: f32, impulse_x: f32, impulse_y: f32) {
        let ax = if accel_x.is_finite() { accel_x.clamp(-20.0, 20.0) } else { 0.0 };
        let ay = if accel_y.is_finite() { accel_y.clamp(-20.0, 20.0) } else { 0.0 };
        let ix = if impulse_x.is_finite() { impulse_x.clamp(-10.0, 10.0) } else { 0.0 };
        let iy = if impulse_y.is_finite() { impulse_y.clamp(-10.0, 10.0) } else { 0.0 };
        self.accel[0] += ax;
        self.accel[1] += ay;
        self.vel[0] += ix;
        self.vel[1] += iy;
        if ax != 0.0 || ay != 0.0 || ix != 0.0 || iy != 0.0 {
            self.active = true;
        }
    }

    pub(super) fn step_and_apply(&mut self, rig: &Rig, dt: f32, values: &mut [f32]) {
        if !self.active {
            return;
        }
        let dt = if dt.is_finite() { dt.clamp(0.0, 0.25) } else { 0.0 };
        const K: f32 = 90.0;
        const D: f32 = 14.0;
        let mut rem = dt;
        while rem > 0.0 {
            let h = rem.min(1.0 / 120.0);
            for axis in 0..2 {
                let a = self.accel[axis] - K * self.pos[axis] - D * self.vel[axis];
                self.vel[axis] += a * h;
                self.pos[axis] = (self.pos[axis] + self.vel[axis] * h).clamp(-1.0, 1.0);
            }
            rem -= h;
        }
        self.accel = [0.0, 0.0];
        if self.pos[0].abs() < 1e-4 && self.pos[1].abs() < 1e-4 && self.vel[0].abs() < 1e-4 && self.vel[1].abs() < 1e-4 {
            self.pos = [0.0, 0.0];
            self.vel = [0.0, 0.0];
            self.active = false;
            return;
        }
        // Apply elastic sway (pos[0]) to BodyAngleX/AngleZ and vertical landing cushion (pos[1]) to AngleY/Breath.
        for role in &rig.roles {
            let factor = match role.role.as_str() {
                "BodyAngleX" => self.pos[0] * 0.65,
                "AngleZ" => -self.pos[0] * 0.45,
                "AngleY" => -self.pos[1] * 0.55,
                _ => continue,
            };
            for &p in &role.parameters {
                let param = &rig.parameters[p];
                let half = (param.max - param.min) * 0.5;
                values[p] = (values[p] + factor * half).clamp(param.min, param.max);
            }
        }
    }
}

pub struct Handle {
    pub(crate) model: Arc<Model>,
    #[cfg(feature = "cubism-host")]
    pub(super) cubism: Option<crate::cubism::CubismInstance>,
    pub(crate) evaluator: Evaluator,
    /// Clip layers, applied in order; layer 0 is the one p2l_play drives.
    pub(super) layers: Vec<Layer>,
    /// Events the last update's clips passed: layer, clip and event.
    pub(super) events: Vec<(u32, usize, usize)>,
    /// The rig's opacity: the host's, and the one clips set.
    pub(super) opacity: f32,
    pub(super) clip_opacity: f32,
    /// Per-mesh opacity multiplier set by the host (1 unless overridden), applied in `apply_pose_overrides`.
    pub(super) mesh_opacities: Vec<f32>,
    pub(super) mesh_opacity_override_count: usize,
    /// Per-mesh draw order override set by the host (NaN when unset).
    pub(super) mesh_draw_orders: Vec<f32>,
    pub(super) mesh_draw_order_override_count: usize,
    /// Colors the host puts in place of a mesh's, or of every mesh under a part.
    pub(super) mesh_colors: Vec<Option<Colors>>,
    pub(super) part_colors: Vec<Option<Colors>>,
    pub(super) color_override_count: usize,
    /// Textures the host gave pages in place of the file's, for the software renderer.
    pub(crate) textures: Vec<Option<crate::png::Image>>,
    /// Lazy 1-bit alpha masks for host-provided texture pages.
    pub(super) host_alpha_masks: Vec<Option<AlphaMask>>,
    /// Per-mesh touch policies (PASSTHROUGH / INTERACTIVE / OCCLUDER), initialized from Model defaults.
    pub(super) touch_policies: Vec<u8>,
    /// Reusable scratch buffer for `p2l_occupied_rects` (zero per-frame heap allocation).
    pub(super) rect_scratch: Vec<[f32; 4]>,
    /// External GPU texture handles bound to embedded dynamic surfaces (e.g. live video/UI GLuint).
    pub(crate) surface_bindings: Vec<crate::surface::SurfaceBinding>,
    /// What each mesh showed at the evaluation before the last, and what changed since.
    shown: Shown,
    pub(super) changes: Vec<u32>,
    pub(super) behaviors: Behaviors,
    pub(super) physics: Physics,
    /// The pose the host sets, under clips, expressions, behaviors and physics.
    pub(super) values: Vec<f32>,
    /// The values the last evaluation used: [values] with every layer applied, rebuilt from it each time.
    pub(super) current: Vec<f32>,
    /// The host's layer over clips and expressions: per parameter a value and the weight it takes over with.
    pub(super) overrides: Vec<(f32, f32)>,
    pub(super) expressions: ExpressionPlayer,
    pub(super) poses: PosePlayer,
    pub(super) graph: crate::graph::GraphRuntime,
    pub(super) external_spring: ExternalSpring,
    pub(super) advanced: Advanced,
    pub(super) render_order: Vec<u32>,
    pub(crate) render_commands: Vec<i32>,
    /// Why a call on this handle panicked; once set, the handle acts as a null one.
    pub(super) failure: OnceCell<CString>,
}

/// The message a panic carried.
pub(super) fn panic_message(payload: &(dyn Any + Send)) -> String {
    payload
        .downcast_ref::<&str>()
        .map(|s| s.to_string())
        .or_else(|| payload.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "unknown panic".to_string())
}

pub(super) fn write_error(message: &str, error: *mut c_char, capacity: usize) {
    if error.is_null() || capacity == 0 {
        return;
    }
    let bytes = message.as_bytes();
    let n = bytes.len().min(capacity - 1);
    unsafe {
        ptr::copy_nonoverlapping(bytes.as_ptr(), error as *mut u8, n);
        *error.add(n) = 0;
    }
}

impl Handle {
    /// A handle on [model] at its defaults, evaluated once.
    pub fn new(model: Arc<Model>) -> Handle {
        let rig = &model.rig;
        let values = rig.defaults();
        let mut behaviors = Behaviors::default();
        let instance = INSTANCES.fetch_add(1, Ordering::Relaxed);
        if instance > 0 {
            behaviors.seed(instance.wrapping_mul(0x9e37_79b9) ^ 0x2545_f491);
        }
        #[cfg(feature = "cubism-host")]
        let cubism = model
            .cubism
            .as_ref()
            .map(|c| c.create_instance().unwrap_or_else(|e| panic!("{e}")));
        #[allow(unused_mut)]
        let mut physics = Physics::new(rig);
        #[cfg(feature = "cubism-host")]
        if let Some(c) = &model.cubism {
            physics.wind = (c.initial_wind.0, -c.initial_wind.1);
        }
        let eval_plan = model.eval_plan.get_or_init(|| Arc::new(crate::eval::EvalPlan::build(rig))).clone();
        let mut handle = Handle {
            #[cfg(feature = "cubism-host")]
            cubism,
            physics,
            poses: PosePlayer::new(rig),
            overrides: vec![(0.0, 0.0); rig.parameters.len()],
            expressions: ExpressionPlayer::new(),
            graph: crate::graph::GraphRuntime::new(&rig.extensions.graph),
            external_spring: ExternalSpring::default(),
            advanced: Advanced::new(),
            failure: OnceCell::new(),
            evaluator: Evaluator::with_plan(rig, eval_plan),
            layers: vec![Layer::new()],
            events: Vec::new(),
            opacity: 1.0,
            clip_opacity: 1.0,
            mesh_opacities: vec![1.0; rig.meshes.len()],
            mesh_opacity_override_count: 0,
            mesh_draw_orders: vec![f32::NAN; rig.meshes.len()],
            mesh_draw_order_override_count: 0,
            mesh_colors: vec![None; rig.meshes.len()],
            part_colors: vec![None; rig.parts.len()],
            color_override_count: 0,
            textures: vec![None; rig.textures.len()],
            host_alpha_masks: vec![None; rig.textures.len()],
            touch_policies: model.default_touch_policies.clone(),
            rect_scratch: Vec::new(),
            surface_bindings: vec![crate::surface::SurfaceBinding::default(); rig.extensions.surfaces.len()],
            shown: Shown::default(),
            changes: Vec::new(),
            behaviors,
            current: values.clone(),
            values,
            render_order: Vec::new(),
            render_commands: Vec::new(),
            model,
        };
        evaluate(&mut handle);
        track_changes(&mut handle);
        handle
    }

    /// Records the panic a call ended in; the handle stays failed.
    pub(super) fn fail(&self, payload: Box<dyn Any + Send>) {
        let message = panic_message(payload.as_ref()).replace('\0', "");
        crate::host::log(crate::host::ERROR, &format!("The rig failed: {}", message));
        let _ = self.failure.set(CString::new(message).unwrap());
    }
}

pub(super) fn read_unified_bytes(data: &[u8], verify_crc: bool) -> Result<Arc<Model>, String> {
    if data.len() >= 8 && &data[..8] == b"P2LRT\0\0\0" {
        return Rig::read_with(data, verify_crc)
            .map(|rig| Arc::new(Model::new(rig)))
            .map_err(|e| e.0);
    }
    #[cfg(feature = "cubism-host")]
    if crate::cubism::is_cubism_bytes(data) {
        return crate::cubism::load_bytes(data, verify_crc)
            .map(|(rig, cubism)| Arc::new(Model::with_cubism(rig, cubism)));
    }
    #[cfg(not(feature = "cubism-host"))]
    if data.starts_with(b"MOC3") || data.starts_with(b"PK\x03\x04") {
        return Err("This p2lrt binary was built without cubism-host (default .p2lrt-only build); rebuild with --features cubism-host to load Cubism models".to_string());
    }
    Rig::read_with(data, verify_crc)
        .map(|rig| Arc::new(Model::new(rig)))
        .map_err(|e| e.0)
}

pub(super) fn read_unified_file(path: &Path, verify_crc: bool) -> Result<Arc<Model>, String> {
    if path.is_file() {
        let mut header = [0u8; 8];
        if let Ok(mut file) = std::fs::File::open(path) {
            use std::io::Read;
            if file.read_exact(&mut header).is_ok() && &header == b"P2LRT\0\0\0" {
                let bytes = std::fs::read(path).map_err(|e| format!("Failed to read `{}`: {e}", path.display()))?;
                return Rig::read_with(&bytes, verify_crc)
                    .map(|rig| Arc::new(Model::new(rig)))
                    .map_err(|e| e.0);
            }
        }
    }
    #[cfg(feature = "cubism-host")]
    {
        return crate::cubism::load_file(path, verify_crc)
            .map(|(rig, cubism)| Arc::new(Model::with_cubism(rig, cubism)));
    }
    #[cfg(not(feature = "cubism-host"))]
    {
        if !path.is_file() {
            return Err(format!("`{}` is not a .p2lrt file (this build was compiled without cubism-host)", path.display()));
        }
        let bytes = std::fs::read(path).map_err(|e| format!("Failed to read `{}`: {e}", path.display()))?;
        read_unified_bytes(&bytes, verify_crc)
    }
}

/// The model [read] gives; a message when it does not read or panics.
#[cfg(test)]
pub(super) fn read_model(read: impl FnOnce() -> crate::rig::Result<Rig>) -> Result<Arc<Model>, String> {
    read_unified_model(|| read().map(|rig| Arc::new(Model::new(rig))).map_err(|e| e.0))
}

pub(super) fn read_unified_model(read: impl FnOnce() -> Result<Arc<Model>, String>) -> Result<Arc<Model>, String> {
    let model = match panic::catch_unwind(AssertUnwindSafe(read)) {
        Ok(Ok(model)) => Ok(model),
        Ok(Err(e)) => Err(e),
        Err(payload) => Err(format!("The rig could not be read: {}", panic_message(payload.as_ref()))),
    };
    model.inspect_err(|message| crate::host::log(crate::host::ERROR, message))
}

/// A rig handle on [model], evaluated once; null with a message in [error] when that first evaluation panics.
pub(super) fn create(model: Arc<Model>, error: *mut c_char, error_capacity: usize) -> *mut Handle {
    match panic::catch_unwind(AssertUnwindSafe(|| Handle::new(model))) {
        Ok(handle) => Box::into_raw(Box::new(handle)),
        Err(payload) => {
            let message = format!("The rig could not be read: {}", panic_message(payload.as_ref()));
            crate::host::log(crate::host::ERROR, &message);
            write_error(&message, error, error_capacity);
            ptr::null_mut()
        }
    }
}

#[cfg(test)]
pub(super) fn open(read: impl FnOnce() -> crate::rig::Result<Rig>, error: *mut c_char, error_capacity: usize) -> *mut Handle {
    open_unified(|| read().map(|rig| Arc::new(Model::new(rig))).map_err(|e| e.0), error, error_capacity)
}

pub(super) fn open_unified(read: impl FnOnce() -> Result<Arc<Model>, String>, error: *mut c_char, error_capacity: usize) -> *mut Handle {
    match read_unified_model(read) {
        Ok(model) => create(model, error, error_capacity),
        Err(message) => {
            write_error(&message, error, error_capacity);
            ptr::null_mut()
        }
    }
}

/// What every mesh showed at an evaluation, to tell what the next one changes.
#[derive(Default)]
struct Shown {
    vertices: Vec<Vec<f32>>,
    opacity: Vec<f32>,
    draw_order: Vec<f32>,
    multiply: Vec<crate::rig::Rgb>,
    screen: Vec<crate::rig::Rgb>,
    /// Each mesh's place in the render order, -1 when it does not draw.
    place: Vec<i64>,
    place_scratch: Vec<i64>,
}

#[inline]
fn f32_slice_bits_differ(a: &[f32], b: &[f32]) -> bool {
    if a.len() != b.len() {
        return true;
    }
    if a.is_empty() {
        return false;
    }
    let byte_len = a.len() * std::mem::size_of::<f32>();
    let ab = unsafe { std::slice::from_raw_parts(a.as_ptr() as *const u8, byte_len) };
    let bb = unsafe { std::slice::from_raw_parts(b.as_ptr() as *const u8, byte_len) };
    ab != bb
}

/// Sets each mesh's MESH_* bits from the pose against the one shown before (everything changed the first time).
pub(super) fn track_changes(h: &mut Handle) {
    let rig = &h.model.rig;
    let pose = &h.evaluator.pose;
    let n = rig.meshes.len();
    let shown = &mut h.shown;
    shown.place_scratch.clear();
    shown.place_scratch.resize(n, -1i64);
    for (k, &m) in h.render_order.iter().enumerate() {
        if let Some(p) = shown.place_scratch.get_mut(m as usize) {
            *p = k as i64;
        }
    }
    let first = shown.place.len() != n;
    if first {
        shown.vertices.resize(n, Vec::new());
    }
    h.changes.resize(n, 0);
    for m in 0..n {
        let opacity = pose.opacity.get(m).copied().unwrap_or(0.0);
        let place_m = shown.place_scratch[m];
        let visible = place_m >= 0 && opacity > 0.0;
        let inactive = if pose.mesh_is_active(m) { 0 } else { MESH_INACTIVE };
        let mut bits = inactive | if visible { MESH_VISIBLE } else { 0 };
        let cur_verts = pose.vertices_for(rig, m);
        if first {
            bits |= MESH_VISIBILITY_CHANGED | MESH_OPACITY_CHANGED | MESH_DRAW_ORDER_CHANGED | MESH_RENDER_ORDER_CHANGED | MESH_VERTICES_CHANGED | MESH_COLORS_CHANGED;
            shown.vertices[m].clear();
            shown.vertices[m].extend_from_slice(cur_verts);
        } else {
            let was_visible = shown.place[m] >= 0 && shown.opacity[m] > 0.0;
            let changed = |bit: u32, differs: bool| if differs { bit } else { 0 };
            let verts_differ = f32_slice_bits_differ(cur_verts, &shown.vertices[m]);
            if verts_differ {
                shown.vertices[m].clear();
                shown.vertices[m].extend_from_slice(cur_verts);
            }
            // What a mask covers changes with this, and nothing else tells when the mask itself does not show.
            let was_inactive = h.changes[m] & MESH_INACTIVE;
            bits |= changed(MESH_VISIBILITY_CHANGED, visible != was_visible || inactive != was_inactive)
                | changed(MESH_OPACITY_CHANGED, opacity.to_bits() != shown.opacity[m].to_bits())
                | changed(MESH_DRAW_ORDER_CHANGED, pose.draw_order.get(m).map(|d| d.to_bits()) != Some(shown.draw_order[m].to_bits()))
                | changed(MESH_RENDER_ORDER_CHANGED, place_m != shown.place[m])
                | changed(MESH_VERTICES_CHANGED, verts_differ)
                | changed(MESH_COLORS_CHANGED, pose.multiply.get(m) != shown.multiply.get(m) || pose.screen.get(m) != shown.screen.get(m));
        }
        h.changes[m] = bits;
    }
    shown.opacity.clone_from(&pose.opacity);
    shown.opacity.resize(n, 0.0);
    shown.draw_order.clone_from(&pose.draw_order);
    shown.draw_order.resize(n, 0.0);
    shown.multiply.clone_from(&pose.multiply);
    shown.screen.clone_from(&pose.screen);
    std::mem::swap(&mut shown.place, &mut shown.place_scratch);
}

pub(super) fn apply_pose_overrides(handle: &mut Handle) {
    let pose = &mut handle.evaluator.pose;
    let opacity = handle.opacity * handle.clip_opacity;
    if opacity != 1.0 {
        pose.opacity.iter_mut().for_each(|o| *o *= opacity);
    }
    if handle.mesh_opacity_override_count > 0 {
        for (o, &m_op) in pose.opacity.iter_mut().zip(handle.mesh_opacities.iter()) {
            if m_op != 1.0 {
                *o *= m_op;
            }
        }
    }
    if handle.color_override_count > 0 {
        let model = &handle.model;
        for m in 0..pose.multiply.len() {
            // The mesh's own colors, else those of the nearest part above it that has some.
            let mut colors = handle.mesh_colors[m];
            let mut part = model.mesh_part[m];
            let mut steps = 0;
            while colors.is_none() && part >= 0 && steps <= model.part_parent.len() {
                colors = handle.part_colors[part as usize];
                part = model.part_parent[part as usize];
                steps += 1;
            }
            if let Some((multiply, screen)) = colors {
                pose.multiply[m] = multiply;
                pose.screen[m] = screen;
            }
        }
    }
}

pub(super) fn evaluate(handle: &mut Handle) {
    let rig = &handle.model.rig;
    #[cfg(feature = "cubism-host")]
    let evaluated_by_cubism = if let (Some(c_data), Some(c_inst)) = (&handle.model.cubism, &mut handle.cubism) {
        let draw_orders = if handle.mesh_draw_order_override_count > 0 {
            &handle.mesh_draw_orders[..]
        } else {
            &[]
        };
        c_inst.evaluate(
            c_data,
            rig,
            &handle.current,
            handle.poses.part_factors(),
            draw_orders,
            &mut handle.evaluator.pose,
            &mut handle.render_order,
            &mut handle.render_commands,
        );
        true
    } else {
        false
    };
    #[cfg(not(feature = "cubism-host"))]
    let evaluated_by_cubism = false;

    if !evaluated_by_cubism {
        let advanced = if handle.advanced.enabled() != 0 { Some(&mut handle.advanced) } else { None };
        handle.evaluator.evaluate_ext(rig, &handle.current, advanced);
        if handle.mesh_draw_order_override_count > 0 {
            for (dst, &ov) in handle.evaluator.pose.draw_order.iter_mut().zip(handle.mesh_draw_orders.iter()) {
                if ov.is_finite() {
                    *dst = ov;
                }
            }
        }
        handle.evaluator.fill_render_lists(rig, &mut handle.render_commands, &mut handle.render_order);
        handle.poses.apply(rig, &mut handle.evaluator.pose);
    }
    apply_pose_overrides(handle);
}

pub(super) fn active_clips_drive_blink(h: &Handle) -> bool {
    let rig = &h.model.rig;
    let blink_params = &h.model.blink_parameters;
    if blink_params.is_empty() {
        return false;
    }
    for layer in &h.layers {
        let Some(c_idx) = layer.player.playing() else { continue };
        if layer.player.finished(rig) || layer.weight <= 0.0 {
            continue;
        }
        let clip = &rig.clips[c_idx];
        if clip.extras.curves.iter().any(|tc| tc.target == CurveTarget::EyeBlink)
            || clip.curves.iter().any(|c| blink_params.contains(&c.parameter))
        {
            return true;
        }
    }
    false
}

/// Advances the layers in [stages] over the host's pose by [dt] seconds, updating `h.current`, `h.poses` and `h.clip_opacity`.
pub(super) fn advance_stages(h: &mut Handle, dt: f32, stages: u32) {
    // Every layer starts from the host's pose afresh, so blinks, sways and added expressions never pile up.
    h.current.clone_from(&h.values);
    let rig = &h.model.rig;
    let mut clip_drives_blink = false;
    if stages & STAGE_CLIPS != 0 {
        h.events.clear();
        let mut effects = Effects::default();
        for (l, layer) in h.layers.iter_mut().enumerate() {
            layer.player.update_layer(rig, dt, layer.weight, &mut h.current, &mut effects);
            h.events.extend(effects.events.drain(..).map(|(c, e)| (l as u32, c, e)));
            if layer.player.finished(rig) {
                layer.priority = 0;
            }
        }
        h.poses.set_clip_opacities(&effects.part_opacity);
        h.clip_opacity = effects.model_opacity.map_or(1.0, |o| if o.is_finite() { o.clamp(0.0, 1.0) } else { 1.0 });
        clip_drives_blink = active_clips_drive_blink(h);
    } else {
        // A frame that skips clips must not keep the opacity the previous clip frame applied.
        h.poses.set_clip_opacities(&[]);
        h.clip_opacity = 1.0;
    }
    if stages & STAGE_GRAPH != 0 && !rig.extensions.graph.is_empty() {
        let mut finished_mask = 0u16;
        for (i, l) in h.layers.iter().enumerate().take(16) {
            if l.player.finished(rig) {
                finished_mask |= 1u16 << i;
            }
        }
        let layers = &mut h.layers;
        let expressions = &mut h.expressions;
        let current = &mut h.current;
        h.graph.step(
            &rig.extensions.graph,
            rig,
            dt,
            current,
            expressions,
            finished_mask,
            |layer_idx, clip| {
                if layer_idx < MAX_LAYERS as usize {
                    while layers.len() <= layer_idx {
                        layers.push(Layer::new());
                    }
                    match clip {
                        Some(c) => layers[layer_idx].player.play(c),
                        None => layers[layer_idx].player.stop(),
                    }
                }
            },
        );
    }
    if stages & STAGE_EXPRESSIONS != 0 {
        h.expressions.update(rig, dt, &mut h.current);
    }
    if h.external_spring.active {
        h.external_spring.step_and_apply(rig, dt, &mut h.current);
    }
    if stages & STAGE_BEHAVIORS != 0 {
        let blink_inhibited = clip_drives_blink || h.expressions.inhibits_eye_blink(rig, &h.model.blink_parameters);
        h.behaviors.update_with_clip_blink(rig, dt, &mut h.current, blink_inhibited);
    }
    for (value, &(target, weight)) in h.current.iter_mut().zip(&h.overrides) {
        if weight > 0.0 {
            *value += (target - *value) * weight;
        }
    }
    if stages & STAGE_POSES != 0 {
        h.poses.update(rig, dt);
    }
    if stages & STAGE_PHYSICS != 0 {
        let skip = h.advanced.skipped_physics(rig);
        h.physics.step_skipping(rig, dt, &mut h.current, &skip);
    }
}

/// Evaluates deformed geometry for the current `h.current` / `h.poses` state, advances live simulations if requested, and tracks mesh changes.
pub(super) fn finish_update(h: &mut Handle, dt: f32, stages: u32) {
    evaluate(h);
    let rig = &h.model.rig;
    if stages & STAGE_SIM != 0 && h.advanced.enabled() & crate::advanced::SIM != 0 {
        let values: Vec<f32> = rig.parameters.iter().zip(&h.current).map(|(p, v)| p.normalize(*v)).collect();
        h.advanced.step_simulations(rig, &values, dt, &mut h.evaluator.pose);
    } else {
        h.advanced.show_simulations(rig, &mut h.evaluator.pose);
    }
    track_changes(h);
}

/// Runs the layers in [stages] over the host's pose by [dt] seconds, then evaluates.
pub(super) fn update(h: &mut Handle, dt: f32, stages: u32) {
    advance_stages(h, dt, stages);
    finish_update(h, dt, stages);
}

/// Runs [body] on a working handle, [default] for a null or failed one. A panic in [body] fails the handle and
/// gives [default] instead of unwinding into the host.
macro_rules! with {
    ($handle:expr, $default:expr, |$h:ident| $body:expr) => {{
        match ($handle as *const crate::ffi::Handle).as_ref() {
            Some($h) if $h.failure.get().is_none() => {
                match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| $body)) {
                    Ok(value) => value,
                    Err(payload) => {
                        $h.fail(payload);
                        $default
                    }
                }
            }
            _ => $default,
        }
    }};
}

macro_rules! with_mut {
    ($handle:expr, $default:expr, |$h:ident| $body:expr) => {{
        match $handle.as_mut() {
            Some($h) if $h.failure.get().is_none() => {
                match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| $body)) {
                    Ok(value) => value,
                    Err(payload) => {
                        $h.fail(payload);
                        $default
                    }
                }
            }
            _ => $default,
        }
    }};
}

/// Catches a panic inside an FFI call returning a value, falling back to `$default`.
macro_rules! catch_or {
    ($default:expr, $body:expr) => {
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| $body)).unwrap_or($default)
    };
}

/// The string at [index] of [strings], or null.
pub(super) fn string_at(strings: &[CString], index: u32) -> *const c_char {
    strings.get(index as usize).map_or(ptr::null(), |s| s.as_ptr())
}

/// Lazily builds an O(1) byte-slice lookup map (first match wins) and returns the index of [id], or -1.
pub(super) unsafe fn lookup_id(
    cache: &OnceLock<HashMap<Box<[u8]>, u32>>,
    ids: &[CString],
    id: *const c_char,
) -> i32 {
    if id.is_null() {
        return -1;
    }
    let key = CStr::from_ptr(id).to_bytes();
    let map = cache.get_or_init(|| {
        let mut m = HashMap::with_capacity(ids.len());
        for (i, s) in ids.iter().enumerate() {
            m.entry(s.as_bytes().into()).or_insert(i as u32);
        }
        m
    });
    map.get(key).map_or(-1, |&i| i as i32)
}

/// Writes host override [colors] into non-null [multiply] / [screen]; returns true when an override is set.
pub(super) unsafe fn write_colors(colors: Option<Colors>, multiply: *mut f32, screen: *mut f32) -> bool {
    let Some((m, s)) = colors else { return false };
    if !multiply.is_null() {
        ptr::copy_nonoverlapping(m.as_ptr(), multiply, 3);
    }
    if !screen.is_null() {
        ptr::copy_nonoverlapping(s.as_ptr(), screen, 3);
    }
    true
}

/// Writes [values] into [out] up to [capacity]; returns how many there are.
pub(super) unsafe fn write_all<T: Copy>(values: &[T], out: *mut T, capacity: u32) -> u32 {
    if !out.is_null() {
        let n = values.len().min(capacity as usize);
        ptr::copy_nonoverlapping(values.as_ptr(), out, n);
    }
    values.len() as u32
}

pub(super) unsafe fn put<T>(out: *mut T, value: T) {
    if !out.is_null() {
        *out = value;
    }
}

/// Colors the host gives: null for none when both are null, white multiply and black screen standing in for a
/// null one.
pub(super) unsafe fn colors_from(multiply: *const f32, screen: *const f32) -> Option<Colors> {
    if multiply.is_null() && screen.is_null() {
        return None;
    }
    let read = |p: *const f32, default: [f32; 3]| if p.is_null() { default } else { [*p, *p.add(1), *p.add(2)] };
    Some((read(multiply, crate::rig::WHITE), read(screen, crate::rig::BLACK)))
}

mod gpu_api;
mod motion_api;
mod render_api;
mod rig_api;
mod surface_api;

pub use self::gpu_api::*;
pub use self::motion_api::*;
pub use self::render_api::*;
pub use self::rig_api::*;
pub use self::surface_api::*;

#[cfg(test)]
#[path = "../ffi_tests.rs"]
mod tests;
