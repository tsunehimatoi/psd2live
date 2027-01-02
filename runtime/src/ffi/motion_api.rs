//! C ABI for evaluation, frame telemetry, clips, expressions, poses, physics, behaviors,
//! lip-sync, gaze, expression graphs, state machines, bones, and live simulation controls.

#[cfg(all(feature = "cubism-host", any(target_arch = "wasm32", test)))]
use super::{advance_stages, apply_pose_overrides, finish_update};
use super::{
    active_clips_drive_blink, evaluate, lookup_id, put, string_at, track_changes, update,
    write_all, Handle, Layer, MAX_LAYERS, MESH_COLORS_CHANGED, MESH_DRAW_ORDER_CHANGED,
    MESH_OPACITY_CHANGED, MESH_RENDER_ORDER_CHANGED, MESH_VERTICES_CHANGED,
    MESH_VISIBILITY_CHANGED, STAGE_ALL,
};
use crate::advanced::{Advanced, Affine};
use crate::physics::Physics;
use std::ffi::{c_char, CStr};
use std::ptr;

// --- evaluation ---

/// Deforms the rig at the host's pose as it is, without clips, behaviors or physics.
#[no_mangle]
pub unsafe extern "C" fn p2l_evaluate(handle: *mut Handle) {
    with_mut!(handle, (), |h| {
        h.current.clone_from(&h.values);
        h.poses.set_clip_opacities(&[]);
        h.clip_opacity = 1.0;
        evaluate(h);
        h.advanced.show_simulations(&h.model.rig, &mut h.evaluator.pose);
        track_changes(h);
    })
}

/// Advances clips, expressions, behaviors and physics by [dt] seconds over the host's pose, then evaluates.
#[no_mangle]
pub unsafe extern "C" fn p2l_update(handle: *mut Handle, dt: f32) {
    with_mut!(handle, (), |h| update(h, dt, STAGE_ALL))
}

/// [p2l_update] running only the layers in [stages]; the others neither advance nor apply.
#[no_mangle]
pub unsafe extern "C" fn p2l_update_stages(handle: *mut Handle, dt: f32, stages: u32) {
    with_mut!(handle, (), |h| update(h, dt, stages))
}

/// WebAssembly two-phase `cubism-host` update, phase 1: advances [stages] by [dt] seconds and writes normalized
/// parameters and part opacities (`pose * host * clip`) into the bound `WasmInstance` input buffers without
/// resetting animated state or copying stale deformed vertices.
#[cfg(all(feature = "cubism-host", any(target_arch = "wasm32", test)))]
pub(crate) unsafe fn wasm_prepare_update(handle: *mut Handle, dt: f32, stages: u32) {
    with_mut!(handle, (), |h| {
        advance_stages(h, dt, stages);
        if let (Some(c_data), Some(c_inst)) = (&h.model.cubism, &mut h.cubism) {
            c_inst.prepare_inputs(c_data, &h.model.rig, &h.current, h.poses.part_factors());
        } else {
            finish_update(h, dt, stages);
        }
    })
}

/// WebAssembly two-phase `cubism-host` update, phase 2: commits deformed drawables, offscreens and render order
/// written by `Live2DCubismCore.Model.update()` into the rig pose while preserving animated `h.current`,
/// `h.clip_opacity` (`Model` `Opacity` curves), and `h.poses` clip part opacities.
#[cfg(all(feature = "cubism-host", any(target_arch = "wasm32", test)))]
pub(crate) unsafe fn wasm_commit(handle: *mut Handle) {
    with_mut!(handle, (), |h| {
        if let (Some(c_data), Some(c_inst)) = (&h.model.cubism, &mut h.cubism) {
            let draw_orders = if h.mesh_draw_order_override_count > 0 {
                &h.mesh_draw_orders[..]
            } else {
                &[]
            };
            c_inst.read_outputs(
                c_data,
                &h.model.rig,
                draw_orders,
                &mut h.evaluator.pose,
                &mut h.render_order,
                &mut h.render_commands,
            );
            apply_pose_overrides(h);
        } else {
            evaluate(h);
        }
        h.advanced.show_simulations(&h.model.rig, &mut h.evaluator.pose);
        track_changes(h);
    })
}

/// Whether clips, expressions, procedural behaviors, part poses, pendulum physics and live simulations are
/// all currently at rest (no active motion or un-damped swing).
#[no_mangle]
pub unsafe extern "C" fn p2l_settled(handle: *const Handle) -> bool {
    with!(handle, true, |h| {
        let rig = &h.model.rig;
        let clips_done = h.layers.iter().all(|l| l.player.finished(rig));
        if !clips_done {
            return false;
        }
        if !h.behaviors.is_settled() || !h.poses.is_settled(rig) || !h.physics.is_settled() {
            return false;
        }
        if h.advanced.enabled() & crate::advanced::SIM != 0 {
            return false;
        }
        // Check that no mesh changed on the most recent evaluation.
        let any_changed = h.changes.iter().any(|&bits| {
            bits & (MESH_VISIBILITY_CHANGED | MESH_OPACITY_CHANGED | MESH_DRAW_ORDER_CHANGED | MESH_RENDER_ORDER_CHANGED | MESH_VERTICES_CHANGED | MESH_COLORS_CHANGED) != 0
        });
        !any_changed
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_physics_reset(handle: *mut Handle) {
    with_mut!(handle, (), |h| {
        let wind = h.physics.wind;
        h.physics = Physics::new(&h.model.rig);
        h.physics.wind = wind;
    })
}

/// Wind on every pendulum besides gravity, in physics units (x right, y down), as Cubism's physics wind.
#[no_mangle]
pub unsafe extern "C" fn p2l_physics_wind(handle: *mut Handle, x: f32, y: f32) {
    with_mut!(handle, (), |h| if x.is_finite() && y.is_finite() {
        h.physics.wind = (x, y)
    })
}

/// Hangs every pendulum at rest under the last evaluation's pose, as Cubism's stabilization does, and evaluates.
#[no_mangle]
pub unsafe extern "C" fn p2l_physics_stabilize(handle: *mut Handle) {
    with_mut!(handle, (), |h| {
        let mut values = h.current.clone();
        h.physics.stabilize(&h.model.rig, &mut values);
        h.current = values;
        evaluate(h);
        track_changes(h);
    })
}

// --- behaviors ---

/// Switches behaviors on: 1 blink, 2 breathing, 4 gaze, 8 lip sync. Blinking and breathing start on.
#[no_mangle]
pub unsafe extern "C" fn p2l_behaviors(handle: *mut Handle, flags: u32) {
    with_mut!(handle, (), |h| h.behaviors.enabled = flags)
}

/// Blink timing in seconds: the interval drawn evenly between [interval_min] and [interval_max], and how long
/// the eyes take to close, stay closed and open; false, changing nothing, for negative or reversed times.
#[no_mangle]
pub unsafe extern "C" fn p2l_blink_settings(handle: *mut Handle, interval_min: f32, interval_max: f32, closing: f32, closed: f32, opening: f32) -> bool {
    with_mut!(handle, false, |h| {
        let times = [interval_min, interval_max, closing, closed, opening];
        if times.iter().any(|t| !t.is_finite() || *t < 0.0) || interval_max < interval_min || closing <= 0.0 || opening <= 0.0 {
            return false;
        }
        let s = &mut h.behaviors.settings;
        s.blink_interval = (interval_min, interval_max);
        (s.blink_closing, s.blink_closed, s.blink_opening) = (closing, closed, opening);
        true
    })
}

/// How strongly breathing sways and gaze turns (1 as they are), and how quickly gaze follows (1 settles in about
/// a third of a second); false, changing nothing, for negative values.
#[no_mangle]
pub unsafe extern "C" fn p2l_behavior_strength(handle: *mut Handle, sway: f32, look: f32, look_speed: f32) -> bool {
    with_mut!(handle, false, |h| {
        if [sway, look, look_speed].iter().any(|v| !v.is_finite() || *v < 0.0) {
            return false;
        }
        let s = &mut h.behaviors.settings;
        (s.sway, s.look, s.look_speed) = (sway, look, look_speed);
        true
    })
}

/// Lip sync from audio: the root mean square of [count] samples (-1..1) times [gain], clamped to 0..1, becomes
/// the mouth opening; returns it.
#[no_mangle]
pub unsafe extern "C" fn p2l_lip_sync_samples(handle: *mut Handle, samples: *const f32, count: usize, gain: f32) -> f32 {
    with_mut!(handle, 0.0, |h| {
        let samples = if samples.is_null() || count == 0 { &[][..] } else { std::slice::from_raw_parts(samples, count) };
        h.behaviors.lip_sync_samples(samples, gain)
    })
}

/// Reseeds the blink timing; rigs after the first get seeds of their own.
#[no_mangle]
pub unsafe extern "C" fn p2l_behavior_seed(handle: *mut Handle, seed: u32) {
    with_mut!(handle, (), |h| h.behaviors.seed(seed))
}

/// Where to look, each axis -1..1 (x right, y up); gaze follows smoothly.
#[no_mangle]
pub unsafe extern "C" fn p2l_look_at(handle: *mut Handle, x: f32, y: f32) {
    with_mut!(handle, (), |h| h.behaviors.look_at(x, y))
}

/// The mouth opening 0..1 for lip sync.
#[no_mangle]
pub unsafe extern "C" fn p2l_lip_sync(handle: *mut Handle, level: f32) {
    with_mut!(handle, (), |h| h.behaviors.lip_sync(level))
}

// --- clips ---

#[no_mangle]
pub unsafe extern "C" fn p2l_clip_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.clips.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_clip_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.clip_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_clip_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.clip_names, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_clip_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.clip_id_map, &h.model.clip_ids, id))
}

/// The group a clip belongs to (such as "Idle"), empty when none.
#[no_mangle]
pub unsafe extern "C" fn p2l_clip_group(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.clip_groups, index))
}

/// The optional sound path of clip [index] from `.model3.json`, empty when none.
#[no_mangle]
pub unsafe extern "C" fn p2l_clip_sound(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.clip_sounds, index))
}

/// How many clips belong to [group] (e.g. `"Idle"`, `"TapBody"`).
#[no_mangle]
pub unsafe extern "C" fn p2l_group_clip_count(handle: *const Handle, group: *const c_char) -> u32 {
    if group.is_null() {
        return 0;
    }
    let g = CStr::from_ptr(group);
    with!(handle, 0, |h| h.model.clip_groups.iter().filter(|s| s.as_c_str() == g).count() as u32)
}

/// The clip index of the [entry]-th clip inside [group], or `-1`.
#[no_mangle]
pub unsafe extern "C" fn p2l_group_clip(handle: *const Handle, group: *const c_char, entry: u32) -> i32 {
    if group.is_null() {
        return -1;
    }
    let g = CStr::from_ptr(group);
    with!(handle, -1, |h| {
        h.model
            .clip_groups
            .iter()
            .enumerate()
            .filter(|(_, s)| s.as_c_str() == g)
            .nth(entry as usize)
            .map_or(-1, |(idx, _)| idx as i32)
    })
}

/// Clip [index]'s length in seconds, frame rate, whether it loops and its fade times (the 1 second default when
/// the file names none); false when there is no such clip.
#[no_mangle]
pub unsafe extern "C" fn p2l_clip_info(
    handle: *const Handle, index: u32, duration: *mut f32, fps: *mut f32, looping: *mut bool, fade_in: *mut f32, fade_out: *mut f32,
) -> bool {
    with!(handle, false, |h| match h.model.rig.clips.get(index as usize) {
        Some(c) => {
            put(duration, c.duration);
            put(fps, c.fps);
            put(looping, c.looping);
            put(fade_in, c.fade_in.unwrap_or(1.0));
            put(fade_out, c.fade_out.unwrap_or(1.0));
            true
        }
        None => false,
    })
}

/// Starts clip [index], fading out the current one; -1 stops.
#[no_mangle]
pub unsafe extern "C" fn p2l_play(handle: *mut Handle, index: i32) {
    with_mut!(handle, (), |h| {
        if index < 0 {
            h.layers[0].player.stop();
            h.layers[0].priority = 0;
        } else if (index as usize) < h.model.rig.clips.len() {
            h.layers[0].player.play(index as usize);
            h.layers[0].priority = 0;
        }
    })
}

/// Starts clip [index] on [layer] (0 to MAX_LAYERS - 1) when [priority] is at least that of the clip the layer
/// plays (0 once it finishes or stops); -1 stops the layer. Returns whether it did.
#[no_mangle]
pub unsafe extern "C" fn p2l_play_layer(handle: *mut Handle, layer: u32, index: i32, priority: u32) -> bool {
    with_mut!(handle, false, |h| {
        if layer >= MAX_LAYERS || (index >= 0 && index as usize >= h.model.rig.clips.len()) {
            return false;
        }
        while h.layers.len() <= layer as usize {
            h.layers.push(Layer::new());
        }
        let l = &mut h.layers[layer as usize];
        if index < 0 {
            l.player.stop();
            l.priority = 0;
            return true;
        }
        let current = if l.player.finished(&h.model.rig) { 0 } else { l.priority };
        if priority < current {
            return false;
        }
        l.player.play(index as usize);
        l.priority = priority;
        true
    })
}

/// How much [layer] covers the layers below it, 0..1 (1 until set).
#[no_mangle]
pub unsafe extern "C" fn p2l_set_layer_weight(handle: *mut Handle, layer: u32, weight: f32) -> bool {
    with_mut!(handle, false, |h| {
        if layer >= MAX_LAYERS || !weight.is_finite() {
            return false;
        }
        while h.layers.len() <= layer as usize {
            h.layers.push(Layer::new());
        }
        h.layers[layer as usize].weight = weight.clamp(0.0, 1.0);
        true
    })
}

/// What [layer] plays: the clip (-1 for none), its time, its priority and whether it is a finished one-shot.
#[no_mangle]
pub unsafe extern "C" fn p2l_layer_state(handle: *const Handle, layer: u32, clip: *mut i32, time: *mut f32, priority: *mut u32, finished: *mut bool) -> bool {
    with!(handle, false, |h| {
        if layer >= MAX_LAYERS {
            return false;
        }
        let rig = &h.model.rig;
        match h.layers.get(layer as usize) {
            Some(l) => {
                let done = l.player.finished(rig);
                put(clip, l.player.playing().map_or(-1, |c| c as i32));
                put(time, l.player.time(rig));
                put(priority, if done { 0 } else { l.priority });
                put(finished, done);
            }
            None => {
                put(clip, -1);
                put(time, 0.0);
                put(priority, 0);
                put(finished, true);
            }
        }
        true
    })
}

/// Moves the clip [layer] plays to [time] seconds; the events it jumps over do not fire.
#[no_mangle]
pub unsafe extern "C" fn p2l_layer_seek(handle: *mut Handle, layer: u32, time: f32) {
    with_mut!(handle, (), |h| if let Some(l) = h.layers.get_mut(layer as usize) {
        l.player.seek(time)
    })
}

/// How many clip events the last update passed.
#[no_mangle]
pub unsafe extern "C" fn p2l_event_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.events.len() as u32)
}

/// Event [index] of the last update: its text, and the layer, clip and clip time it came from.
#[no_mangle]
pub unsafe extern "C" fn p2l_event(handle: *const Handle, index: u32, layer: *mut u32, clip: *mut i32, time: *mut f32) -> *const c_char {
    with!(handle, ptr::null(), |h| match h.events.get(index as usize) {
        Some(&(l, c, e)) => {
            put(layer, l);
            put(clip, c as i32);
            put(time, h.model.rig.clips[c].extras.events[e].0);
            h.model.event_values[c][e].as_ptr()
        }
        None => ptr::null(),
    })
}

/// The clip playing, or -1.
#[no_mangle]
pub unsafe extern "C" fn p2l_clip_playing(handle: *const Handle) -> i32 {
    with!(handle, -1, |h| h.layers[0].player.playing().map_or(-1, |c| c as i32))
}

/// The playing clip's time in seconds, wrapped for a loop and held at the end for a one-shot.
#[no_mangle]
pub unsafe extern "C" fn p2l_clip_time(handle: *const Handle) -> f32 {
    with!(handle, 0.0, |h| h.layers[0].player.time(&h.model.rig))
}

/// Moves the playing clip to [time] seconds; its fade-in goes on as it was.
#[no_mangle]
pub unsafe extern "C" fn p2l_clip_seek(handle: *mut Handle, time: f32) {
    with_mut!(handle, (), |h| h.layers[0].player.seek(time))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_clip_finished(handle: *const Handle) -> bool {
    with!(handle, true, |h| h.layers[0].player.finished(&h.model.rig))
}

// --- expressions & poses ---

#[no_mangle]
pub unsafe extern "C" fn p2l_expression_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.expressions.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_expression_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.expression_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_expression_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.expression_names, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_expression_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.expression_id_map, &h.model.expression_ids, id))
}

/// Fades expression [index] in over the motion, fading the others out; -1 fades them all out.
#[no_mangle]
pub unsafe extern "C" fn p2l_expression(handle: *mut Handle, index: i32) {
    with_mut!(handle, (), |h| h.expressions.play(&h.model.rig, usize::try_from(index).ok()))
}

/// Fades expression [index] in with those playing; false when there is no such expression or it already plays.
#[no_mangle]
pub unsafe extern "C" fn p2l_expression_add(handle: *mut Handle, index: u32) -> bool {
    with_mut!(handle, false, |h| h.expressions.add(&h.model.rig, index as usize))
}

/// Fades expression [index] out, leaving the others; false when it is not playing.
#[no_mangle]
pub unsafe extern "C" fn p2l_expression_remove(handle: *mut Handle, index: u32) -> bool {
    with_mut!(handle, false, |h| h.expressions.remove(&h.model.rig, index as usize))
}

/// Sets the priority of expression [index], 0 until then: a higher one applies over a lower one whichever
/// started later, and at equal ones the later started applies later. False when there is no such expression.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_expression_priority(handle: *mut Handle, index: u32, priority: u32) -> bool {
    with_mut!(handle, false, |h| h.expressions.set_priority(&h.model.rig, index as usize, priority))
}

/// Returns expression [index]'s current fade weight 0..1 (0 when inactive or null handle, NaN when out of range).
#[no_mangle]
pub unsafe extern "C" fn p2l_expression_weight(handle: *const Handle, index: u32) -> f32 {
    with!(handle, 0.0, |h| h.expressions.weight_of(&h.model.rig, index as usize))
}

/// Returns expression [index]'s host priority (0 until set, out of range, or null handle).
#[no_mangle]
pub unsafe extern "C" fn p2l_expression_priority(handle: *const Handle, index: u32) -> u32 {
    with!(handle, 0, |h| h.expressions.priority_of(index as usize))
}

/// The expressions playing (not fading out), oldest first whatever their priorities, into [out]; returns how many.
#[no_mangle]
pub unsafe extern "C" fn p2l_expressions_playing(handle: *const Handle, out: *mut u32, capacity: u32) -> u32 {
    with!(handle, 0, |h| write_all(&h.expressions.active().map(|i| i as u32).collect::<Vec<_>>(), out, capacity))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_pose_group_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.poses.len() as u32)
}

/// How many parts pose group [group] switches between.
#[no_mangle]
pub unsafe extern "C" fn p2l_pose_group_size(handle: *const Handle, group: u32) -> u32 {
    with!(handle, 0, |h| h.model.rig.poses.get(group as usize).map_or(0, |g| g.entries.len() as u32))
}

/// Shows part [entry] of pose group [group], fading the others out over the next updates.
#[no_mangle]
pub unsafe extern "C" fn p2l_pose_show(handle: *mut Handle, group: u32, entry: u32) -> bool {
    with_mut!(handle, false, |h| h.poses.show(&h.model.rig, group as usize, entry as usize))
}

/// The part pose group [group] shows, or -1.
#[no_mangle]
pub unsafe extern "C" fn p2l_pose_shown(handle: *const Handle, group: u32) -> i32 {
    with!(handle, -1, |h| h.poses.shown(group as usize).map_or(-1, |e| e as i32))
}

// --- advanced mode & simulations ---

/// The advanced features this rig's file carries: P2L_SKIN | P2L_EXACT_LINKS | ...
#[no_mangle]
pub unsafe extern "C" fn p2l_advanced_available(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| Advanced::available(&h.model.rig))
}

/// Turns on the advanced [features] the rig carries and the rest off (0 is the Cubism-equivalent evaluation);
/// returns those now on and re-evaluates.
#[no_mangle]
pub unsafe extern "C" fn p2l_set_advanced(handle: *mut Handle, features: u32) -> u32 {
    with_mut!(handle, 0, |h| {
        let features = features & Advanced::available(&h.model.rig);
        let key = (features & (crate::advanced::SKIN | crate::advanced::EXACT_LINKS)) as usize;
        let skinning = h.model.skinning[key].get_or_init(|| Advanced::prepare_skinning(&h.model.rig, features)).clone();
        let on = h.advanced.set_prepared(&h.model.rig, features, skinning);
        evaluate(h);
        track_changes(h);
        on
    })
}

/// Starts the simulations again from the next update's pose, at rest.
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_reset(handle: *mut Handle) {
    with_mut!(handle, (), |h| h.advanced.reset_simulations())
}

/// Wind every simulation feels besides its own, canvas pixels per second² (x right, y down).
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_wind(handle: *mut Handle, x: f32, y: f32) {
    with_mut!(handle, (), |h| h.advanced.set_wind(x, y))
}

/// Injects resolution-independent normalized acceleration (heights/s²) and instantaneous impulse (heights/s)
/// from desktop dragging, falling and taskbar landing into whole-body elastic springs, pendulum physics
/// and live cloth simulations (`P2L_SIM`).
#[no_mangle]
pub unsafe extern "C" fn p2l_inject_external_force(
    handle: *mut Handle,
    accel_x: f32,
    accel_y: f32,
    impulse_x: f32,
    impulse_y: f32,
) {
    with_mut!(handle, (), |h| {
        h.external_spring.inject(accel_x, accel_y, impulse_x, impulse_y);
        let canvas_h = h.model.rig.canvas.height.max(1.0);
        // Feed transient inertia into live XPBD cloth simulations (auto-decays to 0 when motion stops).
        let ax = if accel_x.is_finite() { accel_x.clamp(-20.0, 20.0) } else { 0.0 };
        let ay = if accel_y.is_finite() { accel_y.clamp(-20.0, 20.0) } else { 0.0 };
        if h.advanced.enabled() & crate::advanced::SIM != 0 {
            h.advanced.set_inertia(-ax * canvas_h, -ay * canvas_h);
        }
    })
}

/// Starts an MD-style soft cloth grab at canvas point ([x], [y]) within [radius] pixels (`P2L_SIM` only).
/// Returns a non-zero grab handle ID, or 0 if no free cloth particle lies inside [radius].
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_grab_begin(
    handle: *mut Handle,
    x: f32,
    y: f32,
    radius: f32,
    compliance: f32,
    max_force: f32,
) -> u32 {
    with_mut!(handle, 0, |h| h.advanced.grab_begin(&h.model.rig, x, y, radius, compliance, max_force))
}

/// Updates the target canvas position of active cloth grab [grab_id].
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_grab_move(handle: *mut Handle, grab_id: u32, x: f32, y: f32) -> bool {
    with_mut!(handle, false, |h| h.advanced.grab_move(grab_id, x, y))
}

/// Releases active cloth grab [grab_id] so the cloth rebounds naturally.
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_grab_end(handle: *mut Handle, grab_id: u32) -> bool {
    with_mut!(handle, false, |h| h.advanced.grab_end(grab_id))
}

/// Returns the last-step pull tension of cloth grab [grab_id] (0 when inactive), suitable for driving state machines.
#[no_mangle]
pub unsafe extern "C" fn p2l_sim_grab_tension(handle: *const Handle, grab_id: u32) -> f32 {
    with!(handle, 0.0, |h| h.advanced.grab_tension(grab_id))
}

// --- bones ---

#[no_mangle]
pub unsafe extern "C" fn p2l_bone_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.extensions.bones.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_bone_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.bone_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_bone_index(handle: *const Handle, id: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.bone_id_map, &h.model.bone_ids, id))
}

/// The bone's frame at the last evaluation as a canvas-space affine map `[a, b, c, d, tx, ty]`
/// (x' = a x + b y + tx, y' = c x + d y + ty); false when there is no such bone.
#[no_mangle]
pub unsafe extern "C" fn p2l_bone_transform(handle: *mut Handle, index: u32, out: *mut f32) -> bool {
    with_mut!(handle, false, |h| {
        let rig = &h.model.rig;
        let Some((d, _)) = rig.extensions.bones.get(index as usize) else { return false };
        let m = match h.evaluator.pose.deformers.get(*d) {
            Some(t) => Affine::of(t),
            // A virtual bone: evaluated on request at the current values.
            None => {
                let values: Vec<f32> = rig.parameters.iter().zip(&h.current).map(|(p, v)| p.normalize(*v)).collect();
                h.advanced.bone_frame(rig, &values, *d)
            }
        };
        let Some(m) = m else { return false };
        if !out.is_null() {
            for (i, v) in [m.a, m.b, m.c, m.d, m.tx, m.ty].into_iter().enumerate() {
                *out.add(i) = v;
            }
        }
        true
    })
}

// --- expression graph & state machines ---

#[no_mangle]
pub unsafe extern "C" fn p2l_graph_input_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.extensions.graph.inputs.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_graph_input_name(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.graph_input_names, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_graph_input_index(handle: *const Handle, name: *const c_char) -> i32 {
    with!(handle, -1, |h| lookup_id(&h.model.graph_input_name_map, &h.model.graph_input_names, name))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_graph_set_input(handle: *mut Handle, index: u32, value: f32) -> bool {
    with_mut!(handle, false, |h| h.graph.set_input(index as usize, value))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_graph_input(handle: *const Handle, index: u32) -> f32 {
    with!(handle, f32::NAN, |h| {
        if (index as usize) < h.model.rig.extensions.graph.inputs.len() {
            h.graph.input(index as usize)
        } else {
            f32::NAN
        }
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_state_machine_count(handle: *const Handle) -> u32 {
    with!(handle, 0, |h| h.model.rig.extensions.graph.machines.len() as u32)
}

#[no_mangle]
pub unsafe extern "C" fn p2l_state_machine_id(handle: *const Handle, index: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| string_at(&h.model.sm_ids, index))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_state_machine_state(handle: *const Handle, index: u32) -> i32 {
    with!(handle, -1, |h| h.graph.current_state(index as usize).map_or(-1, |s| s as i32))
}

#[no_mangle]
pub unsafe extern "C" fn p2l_state_machine_state_id(handle: *const Handle, sm: u32, state: u32) -> *const c_char {
    with!(handle, ptr::null(), |h| {
        h.model
            .sm_state_ids
            .get(sm as usize)
            .map_or(ptr::null(), |states| string_at(states, state))
    })
}

#[no_mangle]
pub unsafe extern "C" fn p2l_state_machine_set_state(handle: *mut Handle, sm: u32, state: u32) -> bool {
    with_mut!(handle, false, |h| {
        if state > u16::MAX as u32 {
            return false;
        }
        h.graph.set_state(&h.model.rig.extensions.graph, sm as usize, state as u16)
    })
}

// --- low-power telemetry ---

/// Low-power residency telemetry: reports global convergence ([settled]), milliseconds until the next
/// scheduled internal timer event ([next_wakeup_ms], `UINT32_MAX` when fully idle), and the union
/// canvas bounding box of meshes that changed on the last evaluation (`dirty_*`, all zeros if clean).
#[no_mangle]
pub unsafe extern "C" fn p2l_frame_telemetry(
    handle: *const Handle,
    settled: *mut bool,
    next_wakeup_ms: *mut u32,
    dirty_min_x: *mut f32,
    dirty_min_y: *mut f32,
    dirty_max_x: *mut f32,
    dirty_max_y: *mut f32,
) -> bool {
    with!(handle, false, |h| {
        let rig = &h.model.rig;
        let clips_done = h.layers.iter().all(|l| l.player.finished(rig));
        let blink_inhibited = active_clips_drive_blink(h)
            || h.expressions.inhibits_eye_blink(rig, &h.model.blink_parameters);
        let sim_settled = h.advanced.simulations_settled();
        let all_settled = clips_done
            && h.behaviors.is_settled()
            && h.poses.is_settled(rig)
            && h.physics.is_settled()
            && h.graph.is_settled()
            && !h.external_spring.active
            && sim_settled;

        let wakeup_ms = if !all_settled {
            0u32
        } else if let Some(sec) = h.behaviors.next_blink_in(blink_inhibited) {
            (sec * 1000.0).clamp(0.0, u32::MAX as f32) as u32
        } else {
            u32::MAX
        };

        let mut min_x = f32::INFINITY;
        let mut min_y = f32::INFINITY;
        let mut max_x = f32::NEG_INFINITY;
        let mut max_y = f32::NEG_INFINITY;
        let mut any_dirty = false;
        let change_mask = MESH_VISIBILITY_CHANGED
            | MESH_OPACITY_CHANGED
            | MESH_DRAW_ORDER_CHANGED
            | MESH_RENDER_ORDER_CHANGED
            | MESH_VERTICES_CHANGED
            | MESH_COLORS_CHANGED;
        for (m, &bits) in h.changes.iter().enumerate() {
            if bits & change_mask != 0 {
                if let Some([x0, y0, x1, y1]) = crate::hit::mesh_bounds_for(&h.model.rig, &h.evaluator.pose, m) {
                    min_x = min_x.min(x0);
                    min_y = min_y.min(y0);
                    max_x = max_x.max(x1);
                    max_y = max_y.max(y1);
                    any_dirty = true;
                }
            }
        }
        put(settled, all_settled && !any_dirty);
        put(next_wakeup_ms, wakeup_ms);
        if any_dirty {
            put(dirty_min_x, min_x);
            put(dirty_min_y, min_y);
            put(dirty_max_x, max_x);
            put(dirty_max_y, max_y);
        } else {
            put(dirty_min_x, 0.0);
            put(dirty_min_y, 0.0);
            put(dirty_max_x, 0.0);
            put(dirty_max_y, 0.0);
        }
        true
    })
}
