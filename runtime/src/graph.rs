//! AOT-compiled expression graph & anti-snap state machine VM (`GRPH` chunk).
//!
//! Designed for zero per-frame heap allocations: all registers, filter states, input slots and
//! state-machine cursors are pre-allocated once on load. Models without a `GRPH` chunk skip this
//! stage with a single branch check (zero overhead).

use crate::expression::ExpressionPlayer;
use crate::rig::Rig;

/// Blend mode when a graph instruction writes to a rig parameter.
pub const WRITE_OVERWRITE: u8 = 0;
pub const WRITE_ADD: u8 = 1;
pub const WRITE_MULTIPLY: u8 = 2;

/// Sentinel state index meaning "from any state" in a transition rule.
pub const ANY_STATE: u16 = u16::MAX;

/// Sentinel clip index meaning "no clip on this state".
pub const NO_CLIP: i32 = -1;

/// One fixed-size flat instruction executed in topological order.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum GraphOp {
    Const { dst: u16, value: f32 },
    ReadTime { dst: u16 },
    ReadDt { dst: u16 },
    ReadInput { slot: u16, dst: u16 },
    ReadParam { param: u16, dst: u16 },
    /// Reads whether state machine [sm] is currently in [state] (1.0 or 0.0).
    ReadState { sm: u16, state: u16, dst: u16 },
    /// Reads elapsed time in current state of state machine [sm].
    ReadStateTime { sm: u16, dst: u16 },

    // Arithmetic & GLSL-style math
    Add { a: u16, b: u16, dst: u16 },
    Sub { a: u16, b: u16, dst: u16 },
    Mul { a: u16, b: u16, dst: u16 },
    Div { a: u16, b: u16, dst: u16 },
    Neg { a: u16, dst: u16 },
    Abs { a: u16, dst: u16 },
    Min { a: u16, b: u16, dst: u16 },
    Max { a: u16, b: u16, dst: u16 },
    Clamp { x: u16, lo: u16, hi: u16, dst: u16 },
    Mix { a: u16, b: u16, t: u16, dst: u16 },
    Smoothstep { edge0: u16, edge1: u16, x: u16, dst: u16 },
    Sin { a: u16, dst: u16 },
    Cos { a: u16, dst: u16 },
    Sqrt { a: u16, dst: u16 },

    // Comparisons & conditional select
    Lt { a: u16, b: u16, dst: u16 },
    Le { a: u16, b: u16, dst: u16 },
    Gt { a: u16, b: u16, dst: u16 },
    Ge { a: u16, b: u16, dst: u16 },
    And { a: u16, b: u16, dst: u16 },
    Or { a: u16, b: u16, dst: u16 },
    Not { a: u16, dst: u16 },
    Select { cond: u16, t_val: u16, f_val: u16, dst: u16 },

    // Stateful temporal filters (use 2 floats per slot in `states`: value, velocity)
    SmoothDamp { target: u16, smooth_time: u16, state_slot: u16, dst: u16 },
    Spring { target: u16, stiffness: u16, damping: u16, state_slot: u16, dst: u16 },

    // Outputs back into the rig
    WriteParam { param: u16, src: u16, weight: u16, mode: u8 },
    SetExpression { expr: u16, active: u16 },
}

/// One state in a presentation-layer state machine.
#[derive(Debug, Clone, PartialEq)]
pub struct SmState {
    pub id: String,
    /// Clip index played while in this state, or `NO_CLIP` (-1).
    pub clip: i32,
    /// Clip layer index (0..15).
    pub layer: u8,
    /// Default cross-fade duration when entering this state (seconds).
    pub fade_in: f32,
    /// Optional state to auto-transition to when a one-shot clip finishes (`ANY_STATE` = stay).
    pub on_finish: u16,
    /// Optional expression index activated while in this state (-1 = none).
    pub expression: i32,
}

/// One conditional transition between states.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SmTransition {
    /// Source state index, or `ANY_STATE` for any-state interrupts.
    pub from: u16,
    pub to: u16,
    /// Register index evaluated > 0.5 to trigger this transition.
    pub cond_reg: u16,
    /// Higher priority transitions win when multiple fire on the same frame.
    pub priority: u8,
    /// Override fade duration in seconds (negative uses target state's `fade_in`).
    pub fade_time: f32,
}

/// One state machine inside a compiled `GraphProgram`.
#[derive(Debug, Clone, PartialEq)]
pub struct StateMachine {
    pub id: String,
    pub initial_state: u16,
    pub states: Vec<SmState>,
    pub transitions: Vec<SmTransition>,
}

/// Compiled read-only graph program stored in `Rig.extensions.graph`.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct GraphProgram {
    pub register_count: u16,
    /// Number of 2-float temporal filter state pairs (`SmoothDamp`, `Spring`).
    pub state_slots: u16,
    /// Named input bus slots (`slot_index -> (name, default_value)`).
    pub inputs: Vec<(String, f32)>,
    pub ops: Vec<GraphOp>,
    pub machines: Vec<StateMachine>,
}

impl GraphProgram {
    pub fn is_empty(&self) -> bool {
        self.ops.is_empty() && self.machines.is_empty()
    }
}

#[derive(Debug, Clone)]
struct SmCursor {
    current: u16,
    time_in_state: f32,
    entered: bool,
}

/// Per-rig pre-allocated runtime state for `GraphProgram`. Zero heap allocations during `step`.
#[derive(Debug, Clone, Default)]
pub struct GraphRuntime {
    registers: Vec<f32>,
    /// Pairs of `(value, velocity)` for stateful temporal filters.
    states: Vec<(f32, f32)>,
    inputs: Vec<f32>,
    cursors: Vec<SmCursor>,
    time: f32,
}

impl GraphRuntime {
    pub fn new(program: &GraphProgram) -> Self {
        if program.is_empty() {
            return Self::default();
        }
        let inputs = program.inputs.iter().map(|(_, d)| *d).collect();
        let cursors = program
            .machines
            .iter()
            .map(|m| SmCursor {
                current: m.initial_state.min(m.states.len().saturating_sub(1) as u16),
                time_in_state: 0.0,
                entered: false,
            })
            .collect();
        Self {
            registers: vec![0.0; program.register_count as usize],
            states: vec![(0.0, 0.0); program.state_slots as usize],
            inputs,
            cursors,
            time: 0.0,
        }
    }

    #[inline]
    pub fn set_input(&mut self, slot: usize, value: f32) -> bool {
        if let Some(s) = self.inputs.get_mut(slot) {
            *s = if value.is_finite() { value } else { 0.0 };
            true
        } else {
            false
        }
    }

    #[inline]
    pub fn input(&self, slot: usize) -> f32 {
        self.inputs.get(slot).copied().unwrap_or(0.0)
    }

    #[inline]
    pub fn current_state(&self, sm: usize) -> Option<u16> {
        self.cursors.get(sm).map(|c| c.current)
    }

    /// Forces a state machine into [state] immediately (smoothly cross-fading its clip on the next step).
    pub fn set_state(&mut self, program: &GraphProgram, sm: usize, state: u16) -> bool {
        let Some(machine) = program.machines.get(sm) else { return false };
        if (state as usize) >= machine.states.len() {
            return false;
        }
        if let Some(c) = self.cursors.get_mut(sm) {
            if c.current != state {
                c.current = state;
                c.time_in_state = 0.0;
                c.entered = false;
            }
            true
        } else {
            false
        }
    }

    /// Whether all temporal filters in this graph have settled to rest.
    pub fn is_settled(&self) -> bool {
        self.states.iter().all(|(_, vel)| vel.abs() <= 1e-4)
    }

    /// Steps the compiled graph and state machines by [dt] seconds with zero heap allocations.
    /// [finished_layers_mask] has bit `l` set when clip layer `l` has finished a one-shot clip.
    pub fn step<FPlay>(
        &mut self,
        program: &GraphProgram,
        rig: &Rig,
        dt: f32,
        values: &mut [f32],
        expressions: &mut ExpressionPlayer,
        finished_layers_mask: u16,
        mut play_clip: FPlay,
    ) where
        FPlay: FnMut(usize, Option<usize>),
    {
        if program.is_empty() {
            return;
        }
        let dt = if dt.is_finite() { dt.clamp(0.0, 0.25) } else { 0.0 };
        self.time += dt;

        // 1. Ensure initial states trigger their clips/expressions on the very first step.
        for (sm_idx, machine) in program.machines.iter().enumerate() {
            let cursor = &mut self.cursors[sm_idx];
            cursor.time_in_state += dt;
            if !cursor.entered {
                cursor.entered = true;
                enter_state(machine, cursor.current, rig, expressions, &mut play_clip);
            }
        }

        // 2. Execute flat topological op stream (0 allocations).
        let reg_len = self.registers.len();
        macro_rules! r {
            ($idx:expr) => {
                self.registers.get($idx as usize).copied().unwrap_or(0.0)
            };
        }
        macro_rules! w {
            ($idx:expr, $val:expr) => {
                if ($idx as usize) < reg_len {
                    let v: f32 = $val;
                    self.registers[$idx as usize] = if v.is_finite() { v } else { 0.0 };
                }
            };
        }

        for &op in &program.ops {
            match op {
                GraphOp::Const { dst, value } => w!(dst, value),
                GraphOp::ReadTime { dst } => w!(dst, self.time),
                GraphOp::ReadDt { dst } => w!(dst, dt),
                GraphOp::ReadInput { slot, dst } => {
                    let v = self.inputs.get(slot as usize).copied().unwrap_or(0.0);
                    w!(dst, v);
                }
                GraphOp::ReadParam { param, dst } => {
                    let v = values.get(param as usize).copied().unwrap_or(0.0);
                    w!(dst, v);
                }
                GraphOp::ReadState { sm, state, dst } => {
                    let active = self.cursors.get(sm as usize).is_some_and(|c| c.current == state);
                    w!(dst, if active { 1.0 } else { 0.0 });
                }
                GraphOp::ReadStateTime { sm, dst } => {
                    let t = self.cursors.get(sm as usize).map_or(0.0, |c| c.time_in_state);
                    w!(dst, t);
                }
                GraphOp::Add { a, b, dst } => w!(dst, r!(a) + r!(b)),
                GraphOp::Sub { a, b, dst } => w!(dst, r!(a) - r!(b)),
                GraphOp::Mul { a, b, dst } => w!(dst, r!(a) * r!(b)),
                GraphOp::Div { a, b, dst } => {
                    let denom = r!(b);
                    w!(dst, if denom.abs() > 1e-8 { r!(a) / denom } else { 0.0 });
                }
                GraphOp::Neg { a, dst } => w!(dst, -r!(a)),
                GraphOp::Abs { a, dst } => w!(dst, r!(a).abs()),
                GraphOp::Min { a, b, dst } => w!(dst, r!(a).min(r!(b))),
                GraphOp::Max { a, b, dst } => w!(dst, r!(a).max(r!(b))),
                GraphOp::Clamp { x, lo, hi, dst } => {
                    let (a, b) = (r!(lo), r!(hi));
                    w!(dst, r!(x).clamp(a.min(b), a.max(b)));
                }
                GraphOp::Mix { a, b, t, dst } => {
                    let (va, vb, vt) = (r!(a), r!(b), r!(t));
                    w!(dst, va + (vb - va) * vt);
                }
                GraphOp::Smoothstep { edge0, edge1, x, dst } => {
                    let (e0, e1, vx) = (r!(edge0), r!(edge1), r!(x));
                    let t = if (e1 - e0).abs() > 1e-8 { ((vx - e0) / (e1 - e0)).clamp(0.0, 1.0) } else { 0.0 };
                    w!(dst, t * t * (3.0 - 2.0 * t));
                }
                GraphOp::Sin { a, dst } => w!(dst, r!(a).sin()),
                GraphOp::Cos { a, dst } => w!(dst, r!(a).cos()),
                GraphOp::Sqrt { a, dst } => w!(dst, r!(a).max(0.0).sqrt()),
                GraphOp::Lt { a, b, dst } => w!(dst, if r!(a) < r!(b) { 1.0 } else { 0.0 }),
                GraphOp::Le { a, b, dst } => w!(dst, if r!(a) <= r!(b) { 1.0 } else { 0.0 }),
                GraphOp::Gt { a, b, dst } => w!(dst, if r!(a) > r!(b) { 1.0 } else { 0.0 }),
                GraphOp::Ge { a, b, dst } => w!(dst, if r!(a) >= r!(b) { 1.0 } else { 0.0 }),
                GraphOp::And { a, b, dst } => w!(dst, if r!(a) > 0.5 && r!(b) > 0.5 { 1.0 } else { 0.0 }),
                GraphOp::Or { a, b, dst } => w!(dst, if r!(a) > 0.5 || r!(b) > 0.5 { 1.0 } else { 0.0 }),
                GraphOp::Not { a, dst } => w!(dst, if r!(a) <= 0.5 { 1.0 } else { 0.0 }),
                GraphOp::Select { cond, t_val, f_val, dst } => {
                    w!(dst, if r!(cond) > 0.5 { r!(t_val) } else { r!(f_val) });
                }
                GraphOp::SmoothDamp { target, smooth_time, state_slot, dst } => {
                    let target_v = r!(target);
                    let tau = r!(smooth_time).max(1e-4);
                    if let Some((pos, vel)) = self.states.get_mut(state_slot as usize) {
                        if dt > 0.0 {
                            let omega = 2.0 / tau;
                            let x = omega * dt;
                            let exp = 1.0 / (1.0 + x + 0.48 * x * x + 0.235 * x * x * x);
                            let change = *pos - target_v;
                            let temp = (*vel + omega * change) * dt;
                            *vel = (*vel - omega * temp) * exp;
                            *pos = target_v + (change + temp) * exp;
                        }
                        w!(dst, *pos);
                    }
                }
                GraphOp::Spring { target, stiffness, damping, state_slot, dst } => {
                    let target_v = r!(target);
                    let k = r!(stiffness).max(0.0);
                    let d = r!(damping).max(0.0);
                    if let Some((pos, vel)) = self.states.get_mut(state_slot as usize) {
                        let mut rem = dt;
                        while rem > 0.0 {
                            let h = rem.min(1.0 / 120.0);
                            *vel += ((target_v - *pos) * k - *vel * d) * h;
                            *pos += *vel * h;
                            rem -= h;
                        }
                        w!(dst, *pos);
                    }
                }
                GraphOp::WriteParam { param, src, weight, mode } => {
                    let idx = param as usize;
                    if let Some(slot) = values.get_mut(idx) {
                        let v = r!(src);
                        let w_val = r!(weight).clamp(0.0, 1.0);
                        if w_val > 0.0 {
                            *slot = match mode {
                                WRITE_ADD => *slot + v * w_val,
                                WRITE_MULTIPLY => *slot * (1.0 + (v - 1.0) * w_val),
                                _ => *slot * (1.0 - w_val) + v * w_val,
                            };
                        }
                    }
                }
                GraphOp::SetExpression { expr, active } => {
                    let idx = expr as usize;
                    if idx < rig.expressions.len() {
                        if r!(active) > 0.5 {
                            expressions.add(rig, idx);
                        } else {
                            expressions.remove(rig, idx);
                        }
                    }
                }
            }
        }

        // 3. Evaluate state machine transitions (highest priority wins; auto-return on one-shot finish).
        for (sm_idx, machine) in program.machines.iter().enumerate() {
            let cursor = &mut self.cursors[sm_idx];
            let mut best: Option<(u8, u16)> = None;
            for tr in &machine.transitions {
                if tr.from != ANY_STATE && tr.from != cursor.current {
                    continue;
                }
                if tr.to == cursor.current || (tr.to as usize) >= machine.states.len() {
                    continue;
                }
                if self.registers.get(tr.cond_reg as usize).copied().unwrap_or(0.0) > 0.5 {
                    if best.map_or(true, |(prio, _)| tr.priority > prio) {
                        best = Some((tr.priority, tr.to));
                    }
                }
            }
            if best.is_none() {
                // Auto-transition when a one-shot clip on the current state finishes.
                if let Some(st) = machine.states.get(cursor.current as usize) {
                    if st.on_finish != ANY_STATE && (st.on_finish as usize) < machine.states.len() {
                        if st.layer < 16 && (finished_layers_mask & (1u16 << st.layer)) != 0 {
                            best = Some((0, st.on_finish));
                        }
                    }
                }
            }
            if let Some((_, next_state)) = best {
                // Fade out previous state's expression if any.
                if let Some(prev) = machine.states.get(cursor.current as usize) {
                    if prev.expression >= 0 {
                        expressions.remove(rig, prev.expression as usize);
                    }
                }
                cursor.current = next_state;
                cursor.time_in_state = 0.0;
                enter_state(machine, next_state, rig, expressions, &mut play_clip);
            }
        }
    }
}

fn enter_state<FPlay>(
    machine: &StateMachine,
    state_idx: u16,
    rig: &Rig,
    expressions: &mut ExpressionPlayer,
    play_clip: &mut FPlay,
) where
    FPlay: FnMut(usize, Option<usize>),
{
    let Some(st) = machine.states.get(state_idx as usize) else { return };
    if st.clip >= 0 && (st.clip as usize) < rig.clips.len() {
        play_clip(st.layer as usize, Some(st.clip as usize));
    } else {
        play_clip(st.layer as usize, None);
    }
    if st.expression >= 0 && (st.expression as usize) < rig.expressions.len() {
        expressions.add(rig, st.expression as usize);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clip::Player;
    use crate::rig::*;

    fn minimal_rig() -> Rig {
        Rig {
            canvas: Canvas { width: 100.0, height: 100.0, origin_x: 50.0, origin_y: 50.0, pixels_per_unit: Some(100.0) },
            parameters: vec![
                Parameter { id: "AngleZ".into(), name: "AngleZ".into(), min: -30.0, max: 30.0, default: 0.0, repeat: false, blend: false },
            ],
            deformers: vec![],
            bones: vec![],
            parts: vec![],
            meshes: vec![],
            surface_slices: vec![],
            glues: vec![],
            render: RenderGroup { part: None, composite: None, channels: Channels::default(), draw_order: 0, children: vec![] },
            textures: vec![],
            physics_fps: 0.0,
            physics_gravity: [0.0, -1.0],
            physics_wind: [0.0, 0.0],
            physics: vec![],
            clips: vec![
                Clip { id: "idle".into(), name: "Idle".into(), group: "Idle".into(), duration: 1.0, fps: 30.0, looping: true, fade_in: Some(0.2), fade_out: Some(0.2), curves: vec![], extras: ClipExtras::default() },
                Clip { id: "react".into(), name: "React".into(), group: "Tap".into(), duration: 0.5, fps: 30.0, looping: false, fade_in: Some(0.1), fade_out: Some(0.1), curves: vec![], extras: ClipExtras::default() },
            ],
            roles: vec![],
            gui: None,
            meta: vec![],
            extensions: Extensions::default(),
            expressions: vec![],
            hit_areas: vec![],
            user_data: vec![],
            poses: vec![],
            pose_fade_in: 0.0,
            transform_order: vec![],
        }
    }

    #[test]
    fn graph_expression_drives_param_and_triggers_state_transition() {
        let rig = minimal_rig();
        // Registers: 0=input(stroke), 1=0.5(thresh), 2=cond(r0>r1), 3=12.0(scale), 4=r0*r3, 5=1.0(weight)
        let program = GraphProgram {
            register_count: 6,
            state_slots: 0,
            inputs: vec![("stroke_speed".into(), 0.0)],
            ops: vec![
                GraphOp::ReadInput { slot: 0, dst: 0 },
                GraphOp::Const { dst: 1, value: 0.5 },
                GraphOp::Gt { a: 0, b: 1, dst: 2 },
                GraphOp::Const { dst: 3, value: 12.0 },
                GraphOp::Mul { a: 0, b: 3, dst: 4 },
                GraphOp::Const { dst: 5, value: 1.0 },
                GraphOp::WriteParam { param: 0, src: 4, weight: 5, mode: WRITE_ADD },
            ],
            machines: vec![StateMachine {
                id: "main".into(),
                initial_state: 0,
                states: vec![
                    SmState { id: "idle".into(), clip: 0, layer: 0, fade_in: 0.2, on_finish: ANY_STATE, expression: -1 },
                    SmState { id: "react".into(), clip: 1, layer: 0, fade_in: 0.1, on_finish: 0, expression: -1 },
                ],
                transitions: vec![SmTransition { from: 0, to: 1, cond_reg: 2, priority: 10, fade_time: 0.1 }],
            }],
        };

        let mut rt = GraphRuntime::new(&program);
        let mut layers = vec![Player::new()];
        let mut exprs = ExpressionPlayer::new();
        let mut values = vec![0.0];

        // At stroke=0.0, stays in idle (state 0) and AngleZ = 0.
        rt.step(&program, &rig, 0.016, &mut values, &mut exprs, 0, |l, c| {
            if let Some(p) = layers.get_mut(l) {
                match c { Some(i) => p.play(i), None => p.stop() }
            }
        });
        assert_eq!(rt.current_state(0), Some(0));
        assert!((values[0] - 0.0).abs() < 1e-5);

        // Raise stroke to 0.75 -> AngleZ += 9.0 and transitions to react (state 1).
        rt.set_input(0, 0.75);
        values[0] = 0.0;
        rt.step(&program, &rig, 0.016, &mut values, &mut exprs, 0, |l, c| {
            if let Some(p) = layers.get_mut(l) {
                match c { Some(i) => p.play(i), None => p.stop() }
            }
        });
        assert_eq!(rt.current_state(0), Some(1));
        assert!((values[0] - 9.0).abs() < 1e-4);
    }
}
