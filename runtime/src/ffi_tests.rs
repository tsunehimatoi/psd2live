//! The C ABI: failures, versioning, shared models, update stages and what it reports about parts and clips.

use super::*;
use crate::rig::*;
use crate::tests::{mesh, parameter, rig};
use std::ffi::CStr;
use std::sync::Arc;

fn triangle(parent: Option<usize>) -> Rig {
    rig(vec![parameter("A", 0.0, 1.0, 0.0)], vec![], vec![mesh("M", parent, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0])])
}

/// A clip holding parameter 0 at [value] for two seconds, fading in and out over a second.
fn hold(id: &str, value: f32) -> Clip {
    Clip {
        id: id.into(), name: id.into(), group: "Idle".into(), duration: 2.0, fps: 30.0, looping: true, fade_in: None, fade_out: None,
        curves: vec![Curve { parameter: 0, start_time: 0.0, start_value: value, segments: vec![Segment::Linear { time: 2.0, value }] }],
        extras: ClipExtras::default(),
    }
}

fn scalar_channel(parameter: usize, at_min: f32, at_max: f32) -> (Channel, Grid<ChannelValue>) {
    let axes = vec![Axis { parameter, keys: vec![0.0, 1.0] }];
    (Channel::Opacity, Grid::new(axes, vec![(vec![0], ChannelValue::Scalar(at_min)), (vec![1], ChannelValue::Scalar(at_max))]).unwrap())
}

/// A triangle in a part isolated into its own group, whose opacity follows parameter 0 from 0.2 to 0.8.
fn isolated() -> Rig {
    let mut r = triangle(None);
    r.parameters[0] = parameter("A", 0.0, 1.0, 0.0);
    let composite = Composite {
        blend: 10, alpha_blend: 1, masked_by: vec![], masked_by_parts: vec![0], invert_mask: true, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    r.parts = vec![Part {
        id: "P".into(), name: "Part".into(), visible: true, sketch: false, group_mode: 2, draw_order: 500, children: vec![Child::Mesh(0)],
        channels: vec![], composite: composite.clone(), shapes: vec![],
    }];
    r.render.children = vec![RenderNode::Group(RenderGroup {
        part: Some(0), draw_order: 500, channels: vec![scalar_channel(0, 0.2, 0.8)], composite: Some(composite), children: vec![RenderNode::Mesh(0)],
    })];
    r
}

fn rig_on(r: Rig) -> *mut Handle {
    let handle = open(|| Ok(r), ptr::null_mut(), 0);
    assert!(!handle.is_null());
    handle
}

fn current(handle: *mut Handle) -> f32 {
    unsafe { *p2l_parameter_current(handle) }
}

#[test]
fn model_instances_reuse_fitted_skinning_and_keep_their_poses_independent() {
    let model = Arc::new(Model::new(crate::advanced_tests::arm().0));
    let first = Box::into_raw(Box::new(Handle::new(model.clone())));
    let second = Box::into_raw(Box::new(Handle::new(model.clone())));
    unsafe {
        assert_eq!(p2l_set_advanced(first, crate::advanced::SKIN), crate::advanced::SKIN);
        let fitted = model.skinning[1].get().unwrap().clone();
        assert_eq!(Arc::strong_count(&fitted), 3); // model, first rig and this reference
        p2l_set_advanced(second, crate::advanced::SKIN);
        assert_eq!(Arc::strong_count(&fitted), 4);
        p2l_set_parameter(first, 0, 15.0);
        p2l_set_parameter(second, 0, -45.0);
        p2l_evaluate(first);
        p2l_evaluate(second);
        let vertices = (*first).evaluator.pose.vertices.clone();
        assert_ne!(vertices, (*second).evaluator.pose.vertices);
        p2l_set_advanced(first, 0);
        p2l_set_advanced(first, crate::advanced::SKIN);
        assert!(Arc::ptr_eq(&fitted, model.skinning[1].get().unwrap()));
        assert_eq!((*first).evaluator.pose.vertices, vertices);
        p2l_rig_free(first);
        p2l_rig_free(second);
    }
}

#[test]
fn a_panic_fails_the_handle_instead_of_unwinding_into_the_host() {
    let handle = rig_on(triangle(None));
    unsafe {
        assert!(p2l_rig_failure(handle).is_null());
        assert_eq!(p2l_mesh_count(handle), 1);
        // A mesh under a deformer the rig does not have panics in the evaluation.
        Arc::get_mut(&mut (&mut *handle).model).unwrap().rig.meshes[0].parent = Some(7);
        p2l_update(handle, 0.1);
        let failure = p2l_rig_failure(handle);
        assert!(!failure.is_null());
        assert!(!CStr::from_ptr(failure).to_bytes().is_empty());
        // From then on the handle acts as a null one, reads and writes alike.
        assert_eq!(p2l_mesh_count(handle), 0);
        assert!(p2l_mesh_vertices(handle, 0).is_null());
        assert!(p2l_parameter_values(handle).is_null());
        p2l_evaluate(handle);
        p2l_rig_free(handle);
        assert!(p2l_rig_failure(ptr::null()).is_null());
    }
}

#[test]
fn a_panic_in_the_first_evaluation_fails_the_load_with_its_message() {
    let mut error = [0 as c_char; 256];
    let handle = open(|| Ok(triangle(Some(7))), error.as_mut_ptr(), error.len());
    assert!(handle.is_null());
    let message = unsafe { CStr::from_ptr(error.as_ptr()) }.to_string_lossy();
    assert!(message.starts_with("The rig could not be read: "), "{message}");
}

#[test]
fn the_header_declares_every_exported_function_and_this_abi_version() {
    let header = include_str!("../include/p2l_runtime.h");
    let source = concat!(
        include_str!("ffi/mod.rs"),
        include_str!("ffi/rig_api.rs"),
        include_str!("ffi/motion_api.rs"),
        include_str!("ffi/surface_api.rs"),
        include_str!("ffi/render_api.rs"),
        include_str!("ffi/gpu_api.rs"),
    );
    let exported: Vec<&str> = source.split("extern \"C\" fn ").skip(1).map(|s| &s[..s.find('(').unwrap()]).collect();
    // Declarations: the first p2l_ name followed by a parenthesis on each line outside comments and macros.
    let declared: Vec<&str> = header.lines()
        .map(str::trim_start)
        .filter(|l| !l.starts_with("/*") && !l.starts_with('*') && !l.starts_with('#'))
        .filter_map(|l| {
            let start = l.find("p2l_")?;
            let name = &l[start..];
            let end = name.find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))?;
            name[end..].starts_with('(').then(|| &name[..end])
        })
        .collect();
    let mut a = exported.clone();
    let mut b = declared.clone();
    a.sort_unstable();
    b.sort_unstable();
    assert_eq!(a, b);
    assert!(header.contains(&format!("#define P2L_ABI_VERSION_MAJOR {ABI_MAJOR}\n")));
    assert!(header.contains(&format!("#define P2L_ABI_VERSION_MINOR {ABI_MINOR}\n")));
    assert_eq!(p2l_abi_version(), ABI_MAJOR << 16 | ABI_MINOR);
    // The C# declarations generated from the header (bindings/csharp/generate.py) are up to date.
    let csharp = include_str!("../bindings/csharp/P2lNative.cs");
    for name in &exported {
        assert!(csharp.contains(&format!(" {name}(")), "{name} is missing from P2lNative.cs; run bindings/csharp/generate.py");
    }
    assert!(csharp.contains(&format!("ABI_VERSION_MINOR = {ABI_MINOR};")));
    // The constants the header names for the bits and modes the functions take and give.
    for (name, value) in [
        ("P2L_STAGE_CLIPS", STAGE_CLIPS), ("P2L_STAGE_EXPRESSIONS", STAGE_EXPRESSIONS), ("P2L_STAGE_BEHAVIORS", STAGE_BEHAVIORS),
        ("P2L_STAGE_POSES", STAGE_POSES), ("P2L_STAGE_PHYSICS", STAGE_PHYSICS), ("P2L_STAGE_SIM", STAGE_SIM), ("P2L_STAGE_ALL", STAGE_ALL),
        ("P2L_PARAMETER_REPEAT", PARAMETER_REPEAT), ("P2L_PARAMETER_BLEND_SHAPE", PARAMETER_BLEND_SHAPE),
        ("P2L_PART_VISIBLE", PART_VISIBLE), ("P2L_PART_SKETCH", PART_SKETCH), ("P2L_LOAD_VERIFY_CRC", LOAD_VERIFY_CRC),
        ("P2L_OVERRIDE_PARAMETERS", OVERRIDE_PARAMETERS), ("P2L_OVERRIDE_OPACITY", OVERRIDE_OPACITY),
        ("P2L_OVERRIDE_COLORS", OVERRIDE_COLORS), ("P2L_OVERRIDE_DRAW_ORDER", OVERRIDE_DRAW_ORDER),
        ("P2L_OVERRIDE_TOUCH", OVERRIDE_TOUCH), ("P2L_OVERRIDE_ALL", OVERRIDE_ALL),
    ] {
        assert!(header.contains(&format!("#define {name} {value}u\n")), "{name}");
    }
}

#[test]
fn rigs_created_from_one_model_share_it_and_keep_their_own_state() {
    let model = Arc::into_raw(read_model(|| Ok(triangle(None))).unwrap());
    unsafe {
        let a = p2l_rig_create(model, ptr::null_mut(), 0);
        let b = p2l_rig_create(model, ptr::null_mut(), 0);
        assert!(!a.is_null() && !b.is_null());
        assert!(Arc::ptr_eq(&(*a).model, &(*b).model));
        // The model outlives the host's reference while rigs hold it.
        p2l_model_free(model);
        p2l_set_parameter(a, 0, 1.0);
        p2l_evaluate(a);
        p2l_evaluate(b);
        assert_eq!(current(a), 1.0);
        assert_eq!(current(b), 0.0);
        assert_eq!(CStr::from_ptr(p2l_mesh_id(b, 0)).to_str().unwrap(), "M");
        p2l_rig_free(a);
        p2l_rig_free(b);
        assert!(p2l_rig_create(ptr::null(), ptr::null_mut(), 0).is_null());
    }
}

#[test]
fn a_model_that_does_not_read_is_null_with_the_readers_message() {
    let mut error = [0 as c_char; 256];
    let bytes = [1u8, 2, 3];
    let model = unsafe { p2l_model_load(bytes.as_ptr(), bytes.len(), 0, error.as_mut_ptr(), error.len()) };
    assert!(model.is_null());
    assert!(!unsafe { CStr::from_ptr(error.as_ptr()) }.to_bytes().is_empty());
}

#[test]
fn the_host_layer_sits_over_clips_and_stages_run_only_when_asked() {
    let mut r = triangle(None);
    r.clips = vec![hold("c", 0.9)];
    let handle = rig_on(r);
    unsafe {
        p2l_behaviors(handle, 0);
        p2l_play(handle, 0);
        p2l_update(handle, 2.0);
        assert!((current(handle) - 0.9).abs() < 1e-6);
        // The override replaces what the clip set, and taking it off gives the clip back.
        assert!(p2l_set_parameter_override(handle, 0, 0.25, 1.0));
        p2l_update(handle, 0.1);
        assert!((current(handle) - 0.25).abs() < 1e-6);
        assert!(p2l_set_parameter_override(handle, 0, 0.25, 0.5));
        p2l_update(handle, 0.1);
        assert!((current(handle) - 0.575).abs() < 1e-6);
        p2l_clear_parameter_overrides(handle);
        // Without the clip stage the clip neither applies nor advances.
        let time = p2l_clip_time(handle);
        p2l_update_stages(handle, 0.5, STAGE_ALL & !STAGE_CLIPS);
        assert_eq!(current(handle), 0.0);
        assert_eq!(p2l_clip_time(handle), time);
        p2l_update_stages(handle, 0.0, STAGE_ALL);
        assert!((current(handle) - 0.9).abs() < 1e-6);
        assert!(!p2l_set_parameter_override(handle, 5, 0.0, 1.0));
        p2l_rig_free(handle);
    }
}

#[test]
fn switching_clips_mid_fade_keeps_every_replaced_clip_fading() {
    let mut r = triangle(None);
    r.parameters[0] = parameter("A", 0.0, 100.0, 0.0);
    r.clips = vec![hold("a", 10.0), hold("b", 20.0), hold("c", 30.0)];
    let handle = rig_on(r);
    unsafe {
        p2l_behaviors(handle, 0);
        p2l_play(handle, 0);
        p2l_update(handle, 2.5);
        p2l_play(handle, 1);
        p2l_update(handle, 0.1);
        let before = current(handle);
        // The third switch comes while the first clip still fades out: it goes on fading instead of vanishing.
        p2l_play(handle, 2);
        p2l_update(handle, 0.1);
        assert!((current(handle) - before).abs() < 1.0, "{before} -> {}", current(handle));
        assert_eq!(p2l_clip_playing(handle), 2);
        p2l_rig_free(handle);
    }
}

#[test]
fn clips_report_their_settings_and_seek() {
    let mut r = triangle(None);
    r.clips = vec![hold("c", 0.5)];
    let handle = rig_on(r);
    unsafe {
        let (mut duration, mut fps, mut looping, mut fade_in, mut fade_out) = (0.0, 0.0, false, 0.0, 0.0);
        assert!(p2l_clip_info(handle, 0, &mut duration, &mut fps, &mut looping, &mut fade_in, &mut fade_out));
        assert_eq!((duration, fps, looping, fade_in, fade_out), (2.0, 30.0, true, 1.0, 1.0));
        assert_eq!(CStr::from_ptr(p2l_clip_group(handle, 0)).to_str().unwrap(), "Idle");
        assert!(!p2l_clip_info(handle, 1, ptr::null_mut(), ptr::null_mut(), ptr::null_mut(), ptr::null_mut(), ptr::null_mut()));
        assert_eq!(p2l_clip_playing(handle), -1);
        p2l_play(handle, 0);
        p2l_update(handle, 0.5);
        p2l_clip_seek(handle, 2.5);
        assert!((p2l_clip_time(handle) - 0.5).abs() < 1e-6);
        p2l_rig_free(handle);
    }
}

#[test]
fn isolated_parts_keep_their_group_in_the_render_commands_with_its_composite() {
    let handle = rig_on(isolated());
    unsafe {
        let mut commands = [0i32; 8];
        let n = p2l_render_commands(handle, commands.as_mut_ptr(), 8);
        assert_eq!(&commands[..n as usize], &[-2, 0, -1]);
        assert_eq!(p2l_render_order(handle, ptr::null_mut(), 0), 1);
        let (mut blend, mut alpha, mut invert) = (0, 0, false);
        assert_eq!(p2l_part_group(handle, 0, &mut blend, &mut alpha, &mut invert), 2);
        assert_eq!((blend, alpha, invert), (10, 1, true));
        // A part masking the group stands for its meshes.
        let mut masks = [9u32; 4];
        assert_eq!(p2l_part_masks(handle, 0, masks.as_mut_ptr(), 4), 1);
        assert_eq!(masks[0], 0);
        // The group's opacity follows its channel.
        let mut opacity = 0.0;
        p2l_set_parameter(handle, 0, 0.5);
        p2l_evaluate(handle);
        assert!(p2l_part_composite(handle, 0, &mut opacity, ptr::null_mut(), ptr::null_mut()));
        assert!((opacity - 0.5).abs() < 1e-6);
        assert_eq!(p2l_mesh_part(handle, 0), 0);
        assert_eq!(p2l_part_parent(handle, 0), -1);
        assert_eq!(p2l_part_flags(handle, 0), PART_VISIBLE);
        assert_eq!(CStr::from_ptr(p2l_part_name(handle, 0)).to_str().unwrap(), "Part");
        p2l_rig_free(handle);
    }
}

#[test]
fn a_part_opacity_the_host_sets_multiplies_the_meshes_under_it() {
    let handle = rig_on(isolated());
    unsafe {
        assert_eq!(p2l_part_opacity(handle, 0), 1.0);
        assert!(p2l_set_part_opacity(handle, 0, 0.25));
        p2l_evaluate(handle);
        assert_eq!(p2l_mesh_opacity(handle, 0), 0.25);
        assert_eq!(p2l_part_opacity(handle, 0), 0.25);
        assert!(!p2l_set_part_opacity(handle, 3, 0.5));
        p2l_rig_free(handle);
    }
}

#[test]
fn an_index_out_of_range_reads_as_none_rather_than_as_a_value() {
    let handle = rig_on(triangle(None));
    unsafe {
        assert!(p2l_mesh_opacity(handle, 4).is_nan());
        assert!(p2l_mesh_draw_order(handle, 4).is_nan());
        assert_eq!(p2l_mesh_blend(handle, 4, ptr::null_mut()), -1);
        assert_eq!(p2l_mesh_alpha_blend(handle, 4), -1);
        assert!(p2l_part_opacity(handle, 0).is_nan());
        assert_eq!(p2l_part_group(handle, 0, ptr::null_mut(), ptr::null_mut(), ptr::null_mut()), -1);
        assert!(p2l_parameter_name(handle, 1).is_null());
        // A null handle still reads as zeros.
        assert_eq!(p2l_mesh_opacity(ptr::null(), 0), 0.0);
        let mut len = 7usize;
        assert!(p2l_texture_png(handle, 0, &mut len, ptr::null_mut(), ptr::null_mut()).is_null());
        assert_eq!(len, 0);
        p2l_rig_free(handle);
    }
}

#[test]
fn parameters_report_their_names_flags_and_ids_as_handed_out() {
    let mut r = triangle(None);
    r.parameters = vec![Parameter { id: "Angle".into(), name: "Angle X".into(), min: -30.0, max: 30.0, default: 0.0, blend: true, repeat: true }];
    r.canvas.pixels_per_unit = Some(512.0);
    let handle = rig_on(r);
    unsafe {
        assert_eq!(CStr::from_ptr(p2l_parameter_name(handle, 0)).to_str().unwrap(), "Angle X");
        assert_eq!(p2l_parameter_flags(handle, 0), PARAMETER_REPEAT | PARAMETER_BLEND_SHAPE);
        assert_eq!(p2l_parameter_index(handle, p2l_parameter_id(handle, 0)), 0);
        let mut ppu = 0.0;
        p2l_canvas_origin(handle, ptr::null_mut(), ptr::null_mut(), &mut ppu);
        assert_eq!(ppu, 512.0);
        assert_eq!(p2l_gui_node_count(handle), 0);
        assert_eq!(p2l_parameter_snaps(handle, 0, ptr::null_mut(), 0), 0);
        p2l_rig_free(handle);
    }
}

#[test]
fn host_memory_round_trips_at_its_length() {
    unsafe {
        for len in [0usize, 1, 4096] {
            let p = p2l_alloc(len);
            assert!(!p.is_null());
            if len > 0 {
                *p.add(len - 1) = 7;
            }
            p2l_dealloc(p, len);
        }
    }
}

/// A clip holding parameter 0 at [value], looping over a second, without fades.
fn instant(id: &str, value: f32) -> Clip {
    Clip { duration: 1.0, fade_in: Some(0.0), fade_out: Some(0.0), ..hold(id, value) }
}

#[test]
fn layers_play_over_each_other_by_weight_and_priority() {
    let mut r = triangle(None);
    r.parameters[0] = parameter("A", 0.0, 10.0, 0.0);
    r.clips = vec![instant("low", 2.0), instant("high", 6.0)];
    let handle = rig_on(r);
    unsafe {
        p2l_behaviors(handle, 0);
        assert!(p2l_play_layer(handle, 0, 0, 1));
        assert!(p2l_play_layer(handle, 1, 1, 2));
        p2l_update(handle, 0.1);
        assert!((current(handle) - 6.0).abs() < 1e-5);
        assert!(p2l_set_layer_weight(handle, 1, 0.5));
        p2l_update(handle, 0.1);
        assert!((current(handle) - 4.0).abs() < 1e-5);
        // A lower priority cannot take the layer over; an equal or higher one can, and stopping frees it.
        assert!(!p2l_play_layer(handle, 1, 0, 1));
        assert!(p2l_play_layer(handle, 1, 0, 2));
        let (mut clip, mut priority) = (0, 0);
        assert!(p2l_layer_state(handle, 1, &mut clip, ptr::null_mut(), &mut priority, ptr::null_mut()));
        assert_eq!((clip, priority), (0, 2));
        assert!(p2l_play_layer(handle, 1, -1, 0));
        assert!(p2l_play_layer(handle, 1, 1, 0));
        assert!(!p2l_play_layer(handle, MAX_LAYERS, 0, 9));
        p2l_rig_free(handle);
    }
}

fn event_texts(handle: *mut Handle) -> Vec<String> {
    unsafe {
        (0..p2l_event_count(handle))
            .map(|i| CStr::from_ptr(p2l_event(handle, i, ptr::null_mut(), ptr::null_mut(), ptr::null_mut())).to_string_lossy().into_owned())
            .collect()
    }
}

#[test]
fn clip_events_fire_as_the_clip_passes_them() {
    let mut r = triangle(None);
    let mut clip = instant("c", 0.5);
    clip.extras.events = vec![(0.0, "start".into()), (0.5, "middle".into())];
    r.clips = vec![clip];
    let handle = rig_on(r);
    unsafe {
        p2l_play(handle, 0);
        p2l_update(handle, 0.6);
        assert_eq!(event_texts(handle), ["start", "middle"]);
        p2l_update(handle, 0.2);
        assert!(event_texts(handle).is_empty());
        // The loop comes round: the start fires again.
        p2l_update(handle, 0.3);
        assert_eq!(event_texts(handle), ["start"]);
        // A seek jumps over what lies between.
        p2l_clip_seek(handle, 0.9);
        p2l_update(handle, 0.05);
        assert!(event_texts(handle).is_empty());
        let (mut layer, mut clip, mut time) = (9, 9, 0.0);
        p2l_update(handle, 0.6);
        assert!(!p2l_event(handle, 0, &mut layer, &mut clip, &mut time).is_null());
        assert_eq!((layer, clip, time), (0, 0, 0.0));
        p2l_rig_free(handle);
    }
}

#[test]
fn clips_set_part_and_rig_opacity_and_drive_the_blink_and_lip_sync_effects() {
    let mut r = isolated();
    r.parameters = vec![parameter("A", 0.0, 1.0, 0.0), parameter("Eye", 0.0, 1.0, 1.0), parameter("Mouth", 0.0, 1.0, 0.0)];
    r.roles = vec![Role { role: "EyeBlink".into(), parameters: vec![1] }, Role { role: "LipSync".into(), parameters: vec![2] }];
    let constant = |value: f32| Curve { parameter: usize::MAX, start_time: 0.0, start_value: value, segments: vec![] };
    let mut clip = instant("c", 0.0);
    clip.extras.curves = vec![
        TargetCurve { target: CurveTarget::PartOpacity(0), fade_in: None, fade_out: None, curve: constant(0.5) },
        TargetCurve { target: CurveTarget::ModelOpacity, fade_in: None, fade_out: None, curve: constant(0.5) },
        TargetCurve { target: CurveTarget::EyeBlink, fade_in: None, fade_out: None, curve: constant(0.25) },
        TargetCurve { target: CurveTarget::LipSync, fade_in: None, fade_out: None, curve: constant(0.5) },
    ];
    r.clips = vec![clip];
    let handle = rig_on(r);
    unsafe {
        p2l_behaviors(handle, 0);
        p2l_play(handle, 0);
        p2l_update(handle, 0.1);
        // Part 0.5 times rig 0.5.
        assert!((p2l_mesh_opacity(handle, 0) - 0.25).abs() < 1e-6);
        assert!((p2l_opacity(handle) - 0.5).abs() < 1e-6);
        // Skipping the clip stage drops the opacity that stage set, instead of leaving it in place.
        p2l_update_stages(handle, 0.0, STAGE_ALL & !STAGE_CLIPS);
        assert!((p2l_opacity(handle) - 1.0).abs() < 1e-6);
        assert!((p2l_mesh_opacity(handle, 0) - 1.0).abs() < 1e-6);
        p2l_update(handle, 0.1);
        assert!((p2l_opacity(handle) - 0.5).abs() < 1e-6);
        let values = std::slice::from_raw_parts(p2l_parameter_current(handle), 3);
        assert!((values[1] - 0.25).abs() < 1e-6, "{:?}", values);
        assert!((values[2] - 0.5).abs() < 1e-6, "{:?}", values);
        // Evaluating the host pose alone drops what the clip set.
        p2l_evaluate(handle);
        assert_eq!(p2l_mesh_opacity(handle, 0), 1.0);
        p2l_rig_free(handle);
    }
}

#[test]
fn a_curve_with_fades_of_its_own_weighs_by_them() {
    let mut r = triangle(None);
    r.parameters[0] = parameter("A", 0.0, 10.0, 0.0);
    let mut clip = instant("c", 10.0);
    clip.extras.fades = vec![(0, Some(1.0), None)];
    r.clips = vec![clip];
    let handle = rig_on(r);
    unsafe {
        p2l_behaviors(handle, 0);
        p2l_play(handle, 0);
        p2l_update(handle, 0.5);
        // The clip has no fade, but its curve fades in over a second: half way, the cosine ease gives a half.
        assert!((current(handle) - 5.0).abs() < 1e-4, "{}", current(handle));
        p2l_rig_free(handle);
    }
}

#[test]
fn several_expressions_play_at_once() {
    use crate::expression::{Blend, Expression};
    let mut r = triangle(None);
    r.parameters[0] = parameter("A", -10.0, 10.0, 0.0);
    let add = |id: &str, v: f32| Expression { id: id.into(), name: id.into(), fade_in: 0.0, fade_out: 0.0, parameters: vec![(0, Blend::Add, v)] };
    r.expressions = vec![add("a", 1.0), add("b", 2.0)];
    let handle = rig_on(r);
    unsafe {
        p2l_behaviors(handle, 0);
        assert!(p2l_expression_add(handle, 0));
        assert!(p2l_expression_add(handle, 1));
        assert!(!p2l_expression_add(handle, 1));
        p2l_update(handle, 0.1);
        assert!((current(handle) - 3.0).abs() < 1e-6);
        let mut playing = [9u32; 4];
        assert_eq!(p2l_expressions_playing(handle, playing.as_mut_ptr(), 4), 2);
        assert_eq!(&playing[..2], &[0, 1]);
        assert!(p2l_expression_remove(handle, 0));
        p2l_update(handle, 0.1);
        assert!((current(handle) - 2.0).abs() < 1e-6);
        // Playing one alone fades out the rest.
        p2l_expression(handle, 0);
        p2l_update(handle, 0.1);
        assert!((current(handle) - 1.0).abs() < 1e-6);
        p2l_rig_free(handle);
    }
}

/// One parameter at 4 and expressions over it, each (fade time in and out, blend, value).
fn faces(expressions: &[(f32, crate::expression::Blend, f32)]) -> Rig {
    let mut r = triangle(None);
    r.parameters[0] = parameter("A", -10.0, 10.0, 4.0);
    r.expressions = expressions.iter().enumerate()
        .map(|(i, &(fade, blend, v))| crate::expression::Expression {
            id: i.to_string(), name: i.to_string(), fade_in: fade, fade_out: fade, parameters: vec![(0, blend, v)],
        })
        .collect();
    r
}

/// What parameter 0 shows through expressions that start, stop, start again mid-fade and replace each other.
unsafe fn faces_coming_and_going(handle: *mut Handle) -> Vec<f32> {
    let mut shown = vec![];
    let mut step = |times: usize| for _ in 0..times {
        p2l_update(handle, 0.1);
        shown.push(current(handle));
    };
    p2l_behaviors(handle, 0);
    p2l_expression_add(handle, 2);
    step(2);
    p2l_expression_add(handle, 0);
    step(1);
    p2l_expression_add(handle, 1);
    step(2);
    p2l_expression_remove(handle, 2);
    step(1);
    p2l_expression_add(handle, 2);
    step(2);
    p2l_expression(handle, 1);
    step(3);
    p2l_expression(handle, -1);
    step(3);
    shown
}

#[test]
fn expressions_of_equal_priority_apply_as_they_did_without_priorities() {
    use crate::expression::Blend;
    // Recorded with ABI 1.8, which had no priorities.
    let recorded = [
        2.535534, -1.0, -4.0355344, -3.375, -2.0, -1.2677672, -0.451903, -1.8661165, -0.14708573, 0.9375, 1.6338835, 3.0, 4.0, 4.0,
    ];
    let expressions = [(0.3, Blend::Add, 2.0), (0.2, Blend::Multiply, 0.5), (0.4, Blend::Overwrite, -6.0)];
    let shown = |priority: Option<u32>| unsafe {
        let handle = rig_on(faces(&expressions));
        for i in 0..3 {
            assert!(priority.is_none_or(|p| p2l_set_expression_priority(handle, i, p)));
        }
        let shown = faces_coming_and_going(handle);
        p2l_rig_free(handle);
        shown
    };
    let unset = shown(None);
    assert_eq!(unset.len(), recorded.len());
    assert!(unset.iter().zip(&recorded).all(|(a, b)| (a - b).abs() < 1e-5), "{unset:?}");
    for priority in [0, 7, u32::MAX] {
        assert_eq!(shown(Some(priority)), unset);
    }
}

/// Two expressions overwriting parameter 0 with 1 and 2, without fades.
fn rivals() -> Rig {
    use crate::expression::Blend;
    faces(&[(0.0, Blend::Overwrite, 1.0), (0.0, Blend::Overwrite, 2.0)])
}

#[test]
fn the_expression_of_higher_priority_wins_whichever_started_later() {
    // The last two pairs would change places if priorities were cut short, capped or signed.
    for (priorities, winner) in [([1, 2], 2.0), ([2, 1], 1.0), ([0xFFFF, 0x10000], 2.0), ([u32::MAX, 1], 1.0)] {
        for started in [[0u32, 1], [1, 0]] {
            for set_first in [true, false] {
                let handle = rig_on(rivals());
                let set = || (0..2).for_each(|i| assert!(unsafe { p2l_set_expression_priority(handle, i, priorities[i as usize]) }));
                unsafe {
                    p2l_behaviors(handle, 0);
                    if set_first {
                        set();
                    }
                    p2l_expression(handle, started[0] as i32);
                    assert!(p2l_expression_add(handle, started[1]));
                    if !set_first {
                        p2l_update(handle, 0.1);
                        assert_eq!(current(handle), [1.0, 2.0][started[1] as usize]);
                        set();
                    }
                    p2l_update(handle, 0.1);
                    assert_eq!(current(handle), winner, "{priorities:?} {started:?} {set_first}");
                    // The priorities outlast the expressions, also through updates with none on.
                    p2l_expression(handle, -1);
                    p2l_update(handle, 0.1);
                    p2l_update(handle, 0.1);
                    assert_eq!(current(handle), 4.0);
                    assert!(p2l_expression_add(handle, started[0]) && p2l_expression_add(handle, started[1]));
                    p2l_update(handle, 0.1);
                    assert_eq!(current(handle), winner);
                    p2l_rig_free(handle);
                }
            }
        }
    }
}

#[test]
fn three_expressions_apply_by_priority_then_by_when_they_started() {
    use crate::expression::Blend;
    // Blends that give another value in every order, one of them fading out while the others fade in.
    let expressions = [(0.4, Blend::Add, 2.0), (0.8, Blend::Multiply, 0.5), (0.6, Blend::Overwrite, -6.0)];
    for started in [[0usize, 1, 2], [0, 2, 1], [1, 0, 2], [1, 2, 0], [2, 0, 1], [2, 1, 0]] {
        for mix in 0..27 {
            let priorities = [mix % 3, mix / 3 % 3, mix / 9];
            for stopped in 0..3 {
                let mut order = started;
                order.sort_by_key(|&i| priorities[i]);
                let want = order.iter().fold(4.0, |value, &i| {
                    let (fade, blend, v) = expressions[i];
                    let weight = if i == stopped { eased(0.3 / fade) * (1.0 - eased(0.1 / fade)) } else { eased(0.4 / fade) };
                    match blend {
                        Blend::Add => value + v * weight,
                        Blend::Multiply => value * (1.0 + (v - 1.0) * weight),
                        Blend::Overwrite => value * (1.0 - weight) + v * weight,
                    }
                });
                let handle = rig_on(faces(&expressions));
                unsafe {
                    p2l_behaviors(handle, 0);
                    for i in started {
                        assert!(p2l_expression_add(handle, i as u32));
                        assert!(p2l_set_expression_priority(handle, i as u32, priorities[i]));
                    }
                    p2l_update(handle, 0.3);
                    assert!(p2l_expression_remove(handle, stopped as u32));
                    p2l_update(handle, 0.1);
                    assert!((current(handle) - want).abs() < 1e-4, "{started:?} {priorities:?} {stopped}: {} for {want}", current(handle));
                    p2l_rig_free(handle);
                }
            }
        }
    }
}

#[test]
fn expressions_the_graph_starts_apply_by_priority_too() {
    use crate::graph::*;
    let mut r = rivals();
    // Input 0 switches expression 0 by an op, input 1 expression 1 by a state.
    let state = |id: &str, expression| SmState { id: id.into(), clip: -1, layer: 0, fade_in: 0.0, on_finish: ANY_STATE, expression };
    r.extensions.graph = GraphProgram {
        register_count: 2,
        state_slots: 0,
        inputs: vec![("a".into(), 0.0), ("b".into(), 0.0)],
        ops: vec![
            GraphOp::ReadInput { slot: 0, dst: 0 },
            GraphOp::ReadInput { slot: 1, dst: 1 },
            GraphOp::SetExpression { expr: 0, active: 0 },
        ],
        machines: vec![StateMachine {
            id: "m".into(),
            initial_state: 0,
            states: vec![state("off", -1), state("on", 1)],
            transitions: vec![SmTransition { from: 0, to: 1, cond_reg: 1, priority: 0, fade_time: 0.0 }],
        }],
    };
    let model = Arc::new(Model::new(r));
    for (priorities, winner) in [([1, 2], 2.0), ([2, 1], 1.0)] {
        for started in [[0u32, 1], [1, 0]] {
            let handle = Box::into_raw(Box::new(Handle::new(model.clone())));
            unsafe {
                p2l_behaviors(handle, 0);
                for input in started {
                    assert!(p2l_graph_set_input(handle, input, 1.0));
                    p2l_update(handle, 0.1);
                    assert_eq!(current(handle), [1.0, 2.0][input as usize]);
                }
                (0..2).for_each(|i| assert!(p2l_set_expression_priority(handle, i, priorities[i as usize])));
                p2l_update(handle, 0.1);
                assert_eq!(current(handle), winner, "{priorities:?} {started:?}");
                p2l_rig_free(handle);
            }
        }
    }
}

/// An expression overwriting parameter 0 with 10 that fades over a second, and one with -10 that does not.
fn slow_and_instant() -> Rig {
    use crate::expression::Blend;
    faces(&[(1.0, Blend::Overwrite, 10.0), (0.0, Blend::Overwrite, -10.0)])
}

/// How far a fade in is at [x] of its time.
fn eased(x: f32) -> f32 {
    0.5 - 0.5 * (x * std::f32::consts::PI).cos()
}

/// The weight the expression at 10 has over the one at -10.
fn weight_over(handle: *mut Handle) -> f32 {
    (current(handle) + 10.0) / 20.0
}

#[test]
fn changing_the_priority_of_a_playing_expression_keeps_its_fade() {
    let handle = rig_on(slow_and_instant());
    unsafe {
        p2l_behaviors(handle, 0);
        assert!(p2l_expression_add(handle, 0) && p2l_expression_add(handle, 1));
        p2l_update(handle, 0.4);
        assert_eq!(current(handle), -10.0);
        // Moved over the other, it shows at the weight it has reached by now.
        assert!(p2l_set_expression_priority(handle, 0, 3));
        assert_eq!(current(handle), -10.0);
        p2l_update(handle, 0.2);
        assert!((weight_over(handle) - eased(0.6)).abs() < 1e-5);
        p2l_set_expression_priority(handle, 0, 9);
        p2l_update(handle, 0.1);
        assert!((weight_over(handle) - eased(0.7)).abs() < 1e-5);
        // Fading out, it moves and goes on the same way.
        assert!(p2l_expression_remove(handle, 0));
        p2l_update(handle, 0.2);
        assert!((weight_over(handle) - eased(0.7) * (1.0 - eased(0.2))).abs() < 1e-5);
        p2l_set_expression_priority(handle, 0, 0);
        p2l_update(handle, 0.1);
        assert_eq!(current(handle), -10.0);
        p2l_set_expression_priority(handle, 0, 1);
        p2l_update(handle, 0.1);
        assert!((weight_over(handle) - eased(0.7) * (1.0 - eased(0.4))).abs() < 1e-5);
        p2l_rig_free(handle);
    }
}

#[test]
fn an_expression_fading_out_stays_over_a_new_one_of_lower_priority() {
    // By p2l_expression, which fades the others out, and by removing one and adding the other.
    for alone in [true, false] {
        let handle = rig_on(slow_and_instant());
        unsafe {
            p2l_behaviors(handle, 0);
            assert!(p2l_set_expression_priority(handle, 0, 2) && p2l_set_expression_priority(handle, 1, 1));
            p2l_expression(handle, 0);
            p2l_update(handle, 1.0);
            assert_eq!(current(handle), 10.0);
            if alone {
                p2l_expression(handle, 1);
            } else {
                assert!(p2l_expression_remove(handle, 0) && p2l_expression_add(handle, 1));
            }
            for passed in [0.25, 0.5, 0.75] {
                p2l_update(handle, 0.25);
                assert!((weight_over(handle) - (1.0 - eased(passed))).abs() < 1e-5);
            }
            p2l_update(handle, 0.25);
            assert_eq!(current(handle), -10.0);
            p2l_rig_free(handle);
        }
    }
}

/// An expression on parameter 0 with a fade in and a fade out of their own, and what it adds to the 4 there at full
/// weight; the other one, without fades, overwrites with -10.
fn one_to_restart(fade_in: f32, fade_out: f32, blend: crate::expression::Blend) -> (Rig, f32) {
    use crate::expression::Blend;
    let (v, full) = if blend == Blend::Add { (2.0, 2.0) } else { (-6.0, -10.0) };
    let mut r = faces(&[(0.0, blend, v), (0.0, Blend::Overwrite, -10.0)]);
    (r.expressions[0].fade_in, r.expressions[0].fade_out) = (fade_in, fade_out);
    (r, full)
}

/// Starts or stops expression 0, by p2l_expression or by adding and removing it.
unsafe fn switch(handle: *mut Handle, alone: bool, on: bool) {
    match (alone, on) {
        (true, _) => p2l_expression(handle, if on { 0 } else { -1 }),
        (false, true) => assert!(p2l_expression_add(handle, 0)),
        (false, false) => assert!(p2l_expression_remove(handle, 0)),
    }
}

#[test]
fn an_expression_started_again_while_it_fades_out_goes_on_from_its_weight() {
    use crate::expression::Blend;
    for blend in [Blend::Add, Blend::Overwrite] {
        for (fade_in, fade_out) in [(1.0, 1.0), (0.2, 1.0), (1.0, 0.2)] {
            for priority in [None, Some(3)] {
                for alone in [true, false] {
                    let (rig, full) = one_to_restart(fade_in, fade_out, blend);
                    let handle = rig_on(rig);
                    unsafe {
                        p2l_behaviors(handle, 0);
                        assert!(priority.is_none_or(|p| p2l_set_expression_priority(handle, 0, p)));
                        let weight = || (current(handle) - 4.0) / full;
                        switch(handle, alone, true);
                        p2l_update(handle, fade_in);
                        switch(handle, alone, false);
                        p2l_update(handle, fade_out / 2.0);
                        let left = weight();
                        assert!((left - 0.5).abs() < 1e-5, "{left}");
                        switch(handle, alone, true);
                        let mut before = left;
                        for passed in 1..=12 {
                            p2l_update(handle, fade_in / 10.0);
                            let (now, want) = (weight(), left + (1.0 - left) * eased((passed as f32 / 10.0).min(1.0)));
                            let case = format!("{blend:?} {fade_in} {fade_out} {priority:?} {alone} {passed}: {now} for {want}");
                            assert!((now - want).abs() < 1e-5, "{case}");
                            assert!(now > before - 1e-6 && now < 1.0 + 1e-6, "{case}");
                            before = now;
                        }
                        p2l_rig_free(handle);
                    }
                }
            }
        }
    }
}

#[test]
fn an_expression_switched_on_and_off_in_a_row_goes_on_from_its_weight_every_time() {
    use crate::expression::Blend;
    for blend in [Blend::Add, Blend::Overwrite] {
        for alone in [true, false] {
            let (rig, full) = one_to_restart(1.0, 0.8, blend);
            let handle = rig_on(rig);
            unsafe {
                p2l_behaviors(handle, 0);
                let mut want = 0.0;
                for (on, time) in [(true, 0.6), (false, 0.3), (true, 0.3), (false, 0.2), (true, 0.1), (false, 0.5), (true, 0.7), (false, 0.4)] {
                    switch(handle, alone, on);
                    p2l_update(handle, time);
                    want = if on { want + (1.0 - want) * eased(time) } else { want * (1.0 - eased(time / 0.8)) };
                    let now = (current(handle) - 4.0) / full;
                    assert!((now - want).abs() < 1e-5, "{blend:?} {alone} {on} {time}: {now} for {want}");
                }
                p2l_rig_free(handle);
            }
        }
    }
}

/// What is left of [below] under an expression overwriting with [v] at [weight].
fn overwritten(below: f32, v: f32, weight: f32) -> f32 {
    below * (1.0 - weight) + v * weight
}

#[test]
fn an_expression_started_again_over_a_later_one_of_its_priority_fades_in_anew() {
    use crate::expression::Blend;
    // Expression 0 comes back over 1, which started while it faded out. 1 still plays then or, stopped 0.1 s before,
    // fades out itself.
    for priority in [None, Some(3)] {
        for (alone, stopped) in [(true, false), (false, false), (true, true), (false, true)] {
            let handle = rig_on(faces(&[(1.0, Blend::Overwrite, 10.0), (0.8, Blend::Overwrite, -10.0)]));
            unsafe {
                p2l_behaviors(handle, 0);
                (0..2).for_each(|i| assert!(priority.is_none_or(|p| p2l_set_expression_priority(handle, i, p))));
                switch(handle, alone, true);
                p2l_update(handle, 1.0);
                switch(handle, alone, false);
                p2l_update(handle, 0.2);
                if alone { p2l_expression(handle, 1) } else { assert!(p2l_expression_add(handle, 1)) }
                p2l_update(handle, 0.3);
                let waited = if stopped { 0.1 } else { 0.0 };
                if stopped {
                    if alone { p2l_expression(handle, -1) } else { assert!(p2l_expression_remove(handle, 1)) }
                    p2l_update(handle, waited);
                }
                switch(handle, alone, true);
                for passed in [0.1f32, 0.2, 0.3, 0.4] {
                    p2l_update(handle, 0.1);
                    let other = if alone || stopped {
                        eased(0.3 / 0.8) * (1.0 - eased((waited + passed) / 0.8))
                    } else {
                        eased((0.3 + passed) / 0.8)
                    };
                    let left = overwritten(4.0, 10.0, 1.0 - eased(0.5 + waited + passed));
                    let want = overwritten(overwritten(left, -10.0, other), 10.0, eased(passed));
                    let case = format!("{priority:?} {alone} {stopped} {passed}: {} for {want}", current(handle));
                    assert!((current(handle) - want).abs() < 1e-4, "{case}");
                }
                p2l_rig_free(handle);
            }
        }
    }
}

#[test]
fn an_expression_fading_out_in_two_places_goes_on_from_the_later_one() {
    use crate::expression::Blend;
    let handle = rig_on(faces(&[(1.0, Blend::Overwrite, 10.0), (1.0, Blend::Overwrite, -10.0)]));
    unsafe {
        p2l_behaviors(handle, 0);
        // 0 fades out under 1 and, started again, over it.
        assert!(p2l_expression_add(handle, 0));
        p2l_update(handle, 1.0);
        assert!(p2l_expression_remove(handle, 0));
        p2l_update(handle, 0.1);
        assert!(p2l_expression_add(handle, 1));
        p2l_update(handle, 0.1);
        assert!(p2l_expression_add(handle, 0));
        p2l_update(handle, 0.6);
        assert!(p2l_expression_remove(handle, 0));
        p2l_update(handle, 0.1);
        let from = eased(0.6) * (1.0 - eased(0.1));
        assert!(p2l_expression_add(handle, 0));
        for passed in [0.05f32, 0.1, 0.15, 0.2] {
            p2l_update(handle, 0.05);
            let below = overwritten(4.0, 10.0, 1.0 - eased((0.9 + passed).min(1.0)));
            let want = overwritten(overwritten(below, -10.0, eased(0.8 + passed)), 10.0, from + (1.0 - from) * eased(passed));
            assert!((current(handle) - want).abs() < 1e-4, "{passed}: {} for {want}", current(handle));
        }
        p2l_rig_free(handle);
    }
}

#[test]
fn an_expression_started_again_under_or_over_one_of_another_priority_goes_on_from_its_weight() {
    for (priority, over) in [(1, false), (3, true)] {
        let handle = rig_on(slow_and_instant());
        unsafe {
            p2l_behaviors(handle, 0);
            assert!(p2l_set_expression_priority(handle, 0, priority) && p2l_set_expression_priority(handle, 1, 2));
            assert!(p2l_expression_add(handle, 0));
            p2l_update(handle, 1.0);
            assert!(p2l_expression_remove(handle, 0) && p2l_expression_add(handle, 1));
            p2l_update(handle, 0.5);
            assert!(p2l_expression_add(handle, 0));
            p2l_update(handle, 0.5);
            let shown = if over { weight_over(handle) } else {
                assert_eq!(current(handle), -10.0);
                // Without the one over it, 4 is left under the weight.
                assert!(p2l_expression_remove(handle, 1));
                p2l_update(handle, 0.0);
                (current(handle) - 4.0) / 6.0
            };
            assert!((shown - 0.75).abs() < 1e-5, "{priority}: {shown}");
            // It started later than the other one, so it is listed after it.
            assert!(!over || {
                let mut playing = [9u32; 2];
                p2l_expressions_playing(handle, playing.as_mut_ptr(), 2) == 2 && playing == [1, 0]
            });
            p2l_rig_free(handle);
        }
    }
}

#[test]
fn an_expression_that_never_went_plays_on_when_started_again() {
    use crate::expression::Blend;
    // Without a fade out nothing of it would be left to go on from: between two updates it is stopped and started
    // again, as by a graph state that follows another with the same expression, or left alone by p2l_expression.
    for fade_out in [0.0, 1.0] {
        for left_alone in [true, false] {
            let (rig, full) = one_to_restart(1.0, fade_out, Blend::Overwrite);
            let handle = rig_on(rig);
            unsafe {
                p2l_behaviors(handle, 0);
                if left_alone {
                    assert!(p2l_expression_add(handle, 1));
                }
                assert!(p2l_expression_add(handle, 0));
                p2l_update(handle, 0.5);
                if left_alone {
                    p2l_expression(handle, 0);
                } else {
                    assert!(p2l_expression_remove(handle, 0) && p2l_expression_add(handle, 0));
                }
                let mut playing = [9u32; 2];
                assert_eq!((p2l_expressions_playing(handle, playing.as_mut_ptr(), 2), playing), (1, [0, 9]));
                // Its fade in goes on as if nothing had happened; the other one is gone at once.
                p2l_update(handle, 0.25);
                let now = (current(handle) - 4.0) / full;
                assert!((now - eased(0.75)).abs() < 1e-5, "{fade_out} {left_alone}: {now}");
                p2l_rig_free(handle);
            }
        }
    }
}

#[test]
fn an_expression_started_and_stopped_before_every_update_fades_out_as_if_left_alone() {
    use crate::expression::Blend;
    for fade_in in [0.0, 0.3, 1.0] {
        for alone in [true, false] {
            let (rig, full) = one_to_restart(fade_in, 1.0, Blend::Overwrite);
            let handle = rig_on(rig);
            unsafe {
                p2l_behaviors(handle, 0);
                switch(handle, alone, true);
                p2l_update(handle, 1.0);
                switch(handle, alone, false);
                for passed in 1..=12 {
                    p2l_update(handle, 0.1);
                    // Without a fade in it is at full weight as soon as it starts, so it fades out from there every time.
                    let faded = if fade_in > 0.0 { (passed as f32 / 10.0).min(1.0) } else { 0.1 };
                    let (now, want) = ((current(handle) - 4.0) / full, 1.0 - eased(faded));
                    assert!((now - want).abs() < 1e-5, "{fade_in} {alone} {passed}: {now} for {want}");
                    switch(handle, alone, true);
                    switch(handle, alone, false);
                }
                p2l_rig_free(handle);
            }
        }
    }
}

#[test]
fn of_two_graph_ops_on_one_expression_the_last_decides() {
    use crate::graph::*;
    // Both set expression 0 on every update, one to on and one to off.
    for last_on in [true, false] {
        let mut r = faces(&[(1.0, crate::expression::Blend::Overwrite, 10.0)]);
        r.extensions.graph = GraphProgram {
            register_count: 2,
            state_slots: 0,
            inputs: vec![("a".into(), 1.0), ("b".into(), 1.0)],
            ops: vec![
                GraphOp::ReadInput { slot: 0, dst: 0 },
                GraphOp::ReadInput { slot: 1, dst: 1 },
                GraphOp::SetExpression { expr: 0, active: 0 },
                GraphOp::SetExpression { expr: 0, active: 1 },
            ],
            machines: vec![],
        };
        let handle = rig_on(r);
        unsafe {
            p2l_behaviors(handle, 0);
            p2l_update(handle, 1.0);
            assert_eq!(current(handle), 10.0);
            assert!(p2l_graph_set_input(handle, if last_on { 0 } else { 1 }, 0.0));
            for passed in 1..=10 {
                p2l_update(handle, 0.1);
                let want = if last_on { 10.0 } else { overwritten(4.0, 10.0, 1.0 - eased(passed as f32 / 10.0)) };
                assert!((current(handle) - want).abs() < 1e-4, "{last_on} {passed}: {} for {want}", current(handle));
            }
            p2l_rig_free(handle);
        }
    }
}

#[test]
fn rigs_of_one_model_have_expression_priorities_of_their_own() {
    let model = Arc::new(Model::new(rivals()));
    let rigs = [0; 3].map(|_| Box::into_raw(Box::new(Handle::new(model.clone()))));
    unsafe {
        p2l_set_expression_priority(rigs[0], 0, 1);
        p2l_set_expression_priority(rigs[1], 1, 1);
        for handle in rigs {
            p2l_behaviors(handle, 0);
            assert!(p2l_expression_add(handle, 1) && p2l_expression_add(handle, 0));
            p2l_update(handle, 0.1);
        }
        // The last one has none set, so the expression started later wins there.
        assert_eq!(rigs.map(current), [1.0, 2.0, 1.0]);
        p2l_set_expression_priority(rigs[0], 1, 2);
        rigs.iter().for_each(|&handle| p2l_update(handle, 0.1));
        assert_eq!(rigs.map(current), [2.0, 2.0, 1.0]);
        rigs.iter().for_each(|&handle| p2l_rig_free(handle));
    }
}

#[test]
fn priorities_leave_the_order_expressions_started_in_alone() {
    let handle = rig_on(rivals());
    unsafe {
        p2l_behaviors(handle, 0);
        let playing = |handle: *mut Handle| {
            let mut out = [9u32; 2];
            assert_eq!(p2l_expressions_playing(handle, out.as_mut_ptr(), 2), 2);
            out
        };
        assert!(p2l_expression_add(handle, 1) && p2l_expression_add(handle, 0));
        assert!(p2l_set_expression_priority(handle, 1, 5));
        p2l_update(handle, 0.1);
        assert_eq!((current(handle), playing(handle)), (2.0, [1, 0]));
        // Back at equal priorities, the one started later wins again.
        assert!(p2l_set_expression_priority(handle, 1, 0));
        p2l_update(handle, 0.1);
        assert_eq!((current(handle), playing(handle)), (1.0, [1, 0]));
        // There is no expression 2, and no rig.
        assert!(!p2l_set_expression_priority(handle, 2, 1));
        assert!(!p2l_set_expression_priority(handle, u32::MAX, 1));
        assert!(p2l_rig_failure(handle).is_null());
        assert!(!p2l_set_expression_priority(ptr::null_mut(), 0, 1));
        p2l_rig_free(handle);
    }
}

#[test]
fn the_host_sets_the_rig_opacity_and_colors_in_place_of_the_evaluated_ones() {
    let handle = rig_on(isolated());
    unsafe {
        p2l_set_opacity(handle, 0.5);
        let red = [1.0f32, 0.0, 0.0];
        assert!(p2l_set_part_colors(handle, 0, red.as_ptr(), ptr::null()));
        p2l_evaluate(handle);
        assert_eq!(p2l_mesh_opacity(handle, 0), 0.5);
        let (mut multiply, mut screen) = ([0.0f32; 3], [9.0f32; 3]);
        p2l_mesh_colors(handle, 0, multiply.as_mut_ptr(), screen.as_mut_ptr());
        assert_eq!((multiply, screen), (red, [0.0; 3]));
        // The mesh setting wins over its part; clearing both gives the evaluated colors back.
        let blue = [0.0f32, 0.0, 1.0];
        assert!(p2l_set_mesh_colors(handle, 0, blue.as_ptr(), ptr::null()));
        p2l_evaluate(handle);
        p2l_mesh_colors(handle, 0, multiply.as_mut_ptr(), ptr::null_mut());
        assert_eq!(multiply, blue);
        p2l_set_mesh_colors(handle, 0, ptr::null(), ptr::null());
        p2l_set_part_colors(handle, 0, ptr::null(), ptr::null());
        p2l_evaluate(handle);
        p2l_mesh_colors(handle, 0, multiply.as_mut_ptr(), ptr::null_mut());
        assert_eq!(multiply, [1.0; 3]);
        assert!(!p2l_set_mesh_colors(handle, 5, red.as_ptr(), ptr::null()));
        p2l_rig_free(handle);
    }
}

/// A pendulum: parameter 0 moves the root sideways, parameter 1 reads the segment angle.
fn pendulum() -> Rig {
    let mut r = triangle(None);
    r.parameters = vec![parameter("Tilt", -10.0, 10.0, 0.0), parameter("Swing", -10.0, 10.0, 0.0)];
    r.physics = vec![PhysicsGroup {
        id: "g".into(), name: "g".into(),
        inputs: vec![PhysicsInput { parameter: 0, weight: 100.0, source: PhysicsSource::X, reflect: false }],
        outputs: vec![PhysicsOutput { parameter: 1, vertex: 1, scale: 10.0, weight: 100.0, source: PhysicsSource::Angle, reflect: false }],
        segments: vec![PhysicsSegment { length: 10.0, mobility: 0.9, delay: 0.9, acceleration: 1.0 }],
        normalization: Normalization { position_min: -10.0, position_default: 0.0, position_max: 10.0, angle_min: -10.0, angle_default: 0.0, angle_max: 10.0 },
    }];
    r
}

#[test]
fn wind_pushes_the_pendulums_and_stabilizing_hangs_them_at_rest() {
    let handle = rig_on(pendulum());
    unsafe {
        p2l_behaviors(handle, 0);
        let swing = |handle: *mut Handle| *p2l_parameter_current(handle).add(1);
        p2l_physics_stabilize(handle);
        assert_eq!(swing(handle), 0.0);
        // A sideways wind tilts the hanging segment; at rest it hangs along gravity plus the wind.
        p2l_physics_wind(handle, 1.0, 0.0);
        p2l_physics_stabilize(handle);
        let at_rest = swing(handle);
        assert!(at_rest.abs() > 1.0, "{}", at_rest);
        // Stepping on from rest keeps it there.
        for _ in 0..30 {
            p2l_update(handle, 1.0 / 30.0);
        }
        assert!((swing(handle) - at_rest).abs() < 0.05, "{} vs {}", swing(handle), at_rest);
        p2l_rig_free(handle);
    }
}

#[test]
fn behaviors_take_settings_and_lip_sync_follows_audio() {
    let mut r = triangle(None);
    r.parameters = vec![parameter("Mouth", 0.0, 1.0, 0.0)];
    r.roles = vec![Role { role: "LipSync".into(), parameters: vec![0] }];
    let handle = rig_on(r);
    unsafe {
        assert!(!p2l_blink_settings(handle, 3.0, 2.0, 0.1, 0.05, 0.15));
        assert!(p2l_blink_settings(handle, 1.0, 1.5, 0.05, 0.0, 0.05));
        assert!(!p2l_behavior_strength(handle, -1.0, 1.0, 1.0));
        assert!(p2l_behavior_strength(handle, 0.0, 1.0, 2.0));
        p2l_behaviors(handle, 8);
        // A square wave of amplitude 0.5 has a root mean square of 0.5.
        let samples = [0.5f32, -0.5, 0.5, -0.5];
        assert!((p2l_lip_sync_samples(handle, samples.as_ptr(), 4, 1.0) - 0.5).abs() < 1e-6);
        p2l_update(handle, 0.1);
        assert!((current(handle) - 0.5).abs() < 1e-6);
        assert_eq!(p2l_lip_sync_samples(handle, ptr::null(), 0, 1.0), 0.0);
        p2l_rig_free(handle);
    }
}

#[test]
fn meshes_report_what_changed_since_the_evaluation_before() {
    // The triangle's first vertex follows parameter A.
    let mut r = triangle(None);
    r.meshes[0].offsets = Some(Grid::new(
        vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
        vec![(vec![0], vec![0.0; 6]), (vec![1], vec![5.0, 0.0, 0.0, 0.0, 0.0, 0.0])],
    ).unwrap());
    r.render.children = vec![RenderNode::Mesh(0)];
    let handle = rig_on(r);
    unsafe {
        let all = MESH_VISIBILITY_CHANGED | MESH_OPACITY_CHANGED | MESH_DRAW_ORDER_CHANGED | MESH_RENDER_ORDER_CHANGED | MESH_VERTICES_CHANGED | MESH_COLORS_CHANGED;
        assert_eq!(p2l_mesh_changes(handle, 0), MESH_VISIBLE | all);
        p2l_evaluate(handle);
        assert_eq!(p2l_mesh_changes(handle, 0), MESH_VISIBLE);
        p2l_set_parameter(handle, 0, 1.0);
        p2l_evaluate(handle);
        assert_eq!(p2l_mesh_changes(handle, 0), MESH_VISIBLE | MESH_VERTICES_CHANGED);
        p2l_set_opacity(handle, 0.0);
        p2l_evaluate(handle);
        assert_eq!(p2l_mesh_changes(handle, 0), MESH_VISIBILITY_CHANGED | MESH_OPACITY_CHANGED);
        assert_eq!(p2l_mesh_changes(handle, 9), 0);
        p2l_rig_free(handle);
    }
}

/// Nothing else tells of it when the mesh is a hidden mask.
#[test]
fn a_mesh_reports_when_it_goes_out_of_effect() {
    let mut r = triangle(None);
    r.meshes[0].offsets = Some(crate::tests::grid(0, &[0.5, 1.0], vec![vec![0.0; 6]; 2]));
    r.meshes[0].opacity = 0.0;
    r.meshes[0].visible = false;
    r.render.children = vec![RenderNode::Mesh(0)];
    let handle = rig_on(r);
    unsafe {
        assert_eq!(p2l_mesh_changes(handle, 0) & MESH_INACTIVE, MESH_INACTIVE);
        for (value, bits) in [
            (0.0, MESH_INACTIVE),
            (0.7, MESH_VISIBILITY_CHANGED),
            (0.9, 0),
            (0.2, MESH_INACTIVE | MESH_VISIBILITY_CHANGED),
            (0.1, MESH_INACTIVE),
        ] {
            p2l_set_parameter(handle, 0, value);
            p2l_evaluate(handle);
            assert_eq!(p2l_mesh_changes(handle, 0), bits, "at {value}");
        }
        p2l_rig_free(handle);
    }
}

#[test]
fn what_goes_wrong_reaches_the_hosts_log() {
    use std::sync::Mutex;
    static MESSAGES: Mutex<Vec<(i32, String)>> = Mutex::new(Vec::new());
    unsafe extern "C" fn log(level: i32, message: *const c_char, _user: *mut std::ffi::c_void) {
        MESSAGES.lock().unwrap().push((level, CStr::from_ptr(message).to_string_lossy().into_owned()));
    }
    unsafe {
        p2l_set_log(Some(log), ptr::null_mut());
        let bytes = [9u8; 16];
        assert!(p2l_rig_load(bytes.as_ptr(), bytes.len(), ptr::null_mut(), 0).is_null());
        p2l_set_log(None, ptr::null_mut());
        assert!(p2l_rig_load(bytes.as_ptr(), bytes.len(), ptr::null_mut(), 0).is_null());
    }
    // Other tests may log meanwhile; this one's failed load is there, and nothing came after the log was cleared
    // from this load.
    let messages = MESSAGES.lock().unwrap();
    assert!(messages.iter().any(|(level, text)| *level == crate::host::ERROR && text.contains("rig")), "{:?}", *messages);
}

#[test]
fn a_host_allocator_comes_too_late_once_the_runtime_has_allocated() {
    unsafe extern "C" fn allocate(size: usize, align: usize, _user: *mut std::ffi::c_void) -> *mut std::ffi::c_void {
        std::alloc::System.alloc(std::alloc::Layout::from_size_align(size, align).unwrap()) as *mut std::ffi::c_void
    }
    unsafe extern "C" fn free(pointer: *mut std::ffi::c_void, size: usize, align: usize, _user: *mut std::ffi::c_void) {
        std::alloc::System.dealloc(pointer as *mut u8, std::alloc::Layout::from_size_align(size, align).unwrap())
    }
    use std::alloc::GlobalAlloc;
    // The test harness has allocated long before: memory must go back where it came from, so the host's comes too late.
    let _warm = vec![0u8; 16];
    assert!(!unsafe { p2l_set_allocator(Some(allocate), Some(free), ptr::null_mut()) });
    assert!(!unsafe { p2l_set_allocator(None, None, ptr::null_mut()) });
}

#[test]
fn load_file_accepts_p2lrt_files_regardless_of_host_feature() {
    let bytes = crate::format_tests::sample_v2_bytes();
    let dir = std::env::temp_dir().join(format!("p2l_file_test_{}", std::process::id()));
    let _ = std::fs::create_dir_all(&dir);
    let file = dir.join("character.p2lrt");
    std::fs::write(&file, &bytes).unwrap();
    let c_path = CString::new(file.to_str().unwrap()).unwrap();
    let mut err = [0 as c_char; 256];
    unsafe {
        let model = p2l_model_load_file(c_path.as_ptr(), 0, err.as_mut_ptr(), err.len());
        assert!(!model.is_null(), "err: {}", CStr::from_ptr(err.as_ptr()).to_string_lossy());
        let rig = p2l_rig_create(model, err.as_mut_ptr(), err.len());
        assert!(!rig.is_null());
        assert_eq!(p2l_model_kind(rig), MODEL_P2LRT);
        assert!(p2l_mesh_count(rig) > 0);
        p2l_rig_free(rig);
        p2l_model_free(model);

        let direct = p2l_rig_load_file(c_path.as_ptr(), 0, err.as_mut_ptr(), err.len());
        assert!(!direct.is_null());
        assert_eq!(p2l_model_kind(direct), MODEL_P2LRT);
        p2l_rig_free(direct);
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn many_key_axes_binary_search_and_active_corner_pruning_match_exact_interpolation() {
    // 12 keys (> 8 binary-search threshold) along axis 0, plus a 2nd axis pinned on a key.
    let keys0: Vec<f32> = (0..12).map(|i| i as f32 * 10.0).collect();
    let keys1 = vec![-1.0f32, 0.0, 1.0];
    let mut cells = Vec::new();
    for (i0, &k0) in keys0.iter().enumerate() {
        for (i1, &k1) in keys1.iter().enumerate() {
            cells.push((vec![i0 as u16, i1 as u16], vec![k0 + k1 * 5.0, k0 * 0.5 - k1]));
        }
    }
    let grid = Grid::new(
        vec![
            Axis { parameter: 0, keys: keys0 },
            Axis { parameter: 1, keys: keys1 },
        ],
        cells,
    )
    .unwrap();
    let mut m = mesh("M", None, vec![0.0, 0.0]);
    m.offsets = Some(grid);
    let r = rig(
        vec![
            parameter("P0", 0.0, 110.0, 0.0),
            parameter("P1", -1.0, 1.0, 0.0),
        ],
        vec![],
        vec![m],
    );
    let mut ev = crate::eval::Evaluator::new();
    // P0 = 75.0 (halfway between key 70 and 80), P1 = 0.0 (pinned on middle key -> only 1 active axis!)
    let pose = ev.evaluate(&r, &[75.0, 0.0]);
    assert!((pose.vertices[0][0] - 75.0).abs() < 1e-4);
    assert!((pose.vertices[0][1] - 37.5).abs() < 1e-4);
    // P0 = 80.0004 (within KEY_SNAP of 80.0), P1 = 0.5 (between 0 and 1)
    let pose2 = ev.evaluate(&r, &[80.0004, 0.5]);
    assert!((pose2.vertices[0][0] - (80.0 + 2.5)).abs() < 1e-4);
    assert!((pose2.vertices[0][1] - (40.0 - 0.5)).abs() < 1e-4);
}

#[test]
fn parameter_overrides_supersede_procedural_behaviors_while_driving_pendulum_physics() {
    let mut r = pendulum();
    r.parameters.push(parameter("Eye", 0.0, 1.0, 1.0));
    r.roles = vec![
        Role { role: "AngleX".into(), parameters: vec![0] },
        Role { role: "EyeBlink".into(), parameters: vec![2] },
    ];
    let handle = rig_on(r);
    unsafe {
        // Turn on BLINK | BREATH | LOOK and aim gaze hard right (+1.0), which would push AngleX toward +10.0.
        p2l_behaviors(handle, 1 | 2 | 4);
        p2l_look_at(handle, 1.0, 0.0);
        // Override AngleX (param 0) to -6.0 at weight 1.0, leaving Eye (param 2) to blink freely.
        assert!(p2l_set_parameter_override(handle, 0, -6.0, 1.0));
        for _ in 0..30 {
            p2l_update(handle, 1.0 / 60.0);
        }
        let vals = std::slice::from_raw_parts(p2l_parameter_current(handle), 3);
        assert!(
            (vals[0] - (-6.0)).abs() < 1e-5,
            "weight=1.0 override must hold AngleX at -6.0 without LOOK/BREATH adding on top, got {}",
            vals[0]
        );
        assert!(
            vals[1].abs() > 0.1,
            "pendulum physics must still react to the overridden AngleX, got swing={}",
            vals[1]
        );
        p2l_rig_free(handle);
    }
}

#[test]
#[cfg(feature = "gpu-software")]
fn p2l_gpu_draw_rig_matches_p2l_render_across_isolated_groups_masks_and_extended_blends() {
    // Build a multi-mesh rig with backdrop, semi-transparent mask, and an isolated Screen group.
    let quad_geom = |x0: f32, y0: f32, x1: f32, y1: f32| Geometry {
        uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
        // Counter-clockwise in (+x right, +y down): (0,0) -> (0,1) -> (1,0) has negative area!
        indices: vec![0, 2, 1, 1, 2, 3],
        positions: vec![x0, y0, x1, y0, x0, y1, x1, y1],
    };
    let mut m_bg = mesh("bg", None, vec![]);
    m_bg.page = 0;
    m_bg.geometry = Some(quad_geom(0.0, 0.0, 32.0, 32.0));

    let mut m_mask = mesh("mask", None, vec![]);
    m_mask.page = 1;
    m_mask.opacity = 0.0; // invisible on its own, used only as mask!
    m_mask.geometry = Some(quad_geom(4.0, 4.0, 28.0, 28.0));

    let mut m_fg = mesh("fg", None, vec![]);
    m_fg.page = 2;
    m_fg.culling = true;
    m_fg.geometry = Some(quad_geom(2.0, 2.0, 30.0, 30.0));

    let mut r = rig(vec![parameter("P", 0.0, 1.0, 0.5)], vec![], vec![m_bg, m_mask, m_fg]);
    r.canvas.width = 32.0;
    r.canvas.height = 32.0;
    r.textures = vec![
        Texture { kind: TextureKind::External, width: 4, height: 4, uri: "bg.png".into(), data: vec![] },
        Texture { kind: TextureKind::External, width: 4, height: 4, uri: "mask.png".into(), data: vec![] },
        Texture { kind: TextureKind::External, width: 4, height: 4, uri: "fg.png".into(), data: vec![] },
    ];
    let comp = Composite {
        blend: 10, // Screen
        alpha_blend: 0, // Over
        masked_by: vec![1],
        masked_by_parts: vec![],
        invert_mask: false,
        opacity: 0.85,
        multiply: [0.9, 1.0, 0.8],
        screen: [0.1, 0.0, 0.05],
    };
    r.parts = vec![Part {
        id: "G".into(),
        name: "Group".into(),
        visible: true,
        sketch: false,
        group_mode: 2,
        draw_order: 600,
        children: vec![Child::Mesh(2)],
        channels: vec![],
        composite: comp.clone(),
        shapes: vec![],
    }];
    r.render.children = vec![
        RenderNode::Mesh(0),
        RenderNode::Group(RenderGroup {
            part: Some(0),
            draw_order: 600,
            channels: vec![],
            composite: Some(comp),
            children: vec![RenderNode::Mesh(2)],
        }),
    ];

    let handle = rig_on(r);
    let bg_rgba = [40u8, 90, 200, 255].repeat(16);
    let mask_rgba = [255u8, 255, 255, 160].repeat(16);
    let fg_rgba = [220u8, 80, 50, 255].repeat(16);

    unsafe {
        assert!(p2l_render_texture(handle, 0, bg_rgba.as_ptr(), 4, 4));
        assert!(p2l_render_texture(handle, 1, mask_rgba.as_ptr(), 4, 4));
        assert!(p2l_render_texture(handle, 2, fg_rgba.as_ptr(), 4, 4));

        let mut sw_pixels = vec![0u8; 32 * 32 * 4];
        let tr = [1.0f32, 0.0, 0.0, 1.0, 0.0, 0.0];
        assert!(p2l_render(handle, sw_pixels.as_mut_ptr(), 32, 32, tr.as_ptr(), 0));

        let gpu = p2l_gpu_create_software();
        assert!(!gpu.is_null());
        assert_eq!(p2l_gpu_backend(gpu), crate::gpu::BACKEND_SOFTWARE);
        assert!(!p2l_gpu_adapter_name(gpu).is_null());

        let t0 = p2l_gpu_upload_texture(gpu, bg_rgba.as_ptr(), 4, 4, crate::gpu::PIXEL_RGBA8_STRAIGHT, false, crate::gpu::FILTER_BILINEAR);
        let t1 = p2l_gpu_upload_texture(gpu, mask_rgba.as_ptr(), 4, 4, crate::gpu::PIXEL_RGBA8_STRAIGHT, false, crate::gpu::FILTER_BILINEAR);
        let t2 = p2l_gpu_upload_texture(gpu, fg_rgba.as_ptr(), 4, 4, crate::gpu::PIXEL_RGBA8_STRAIGHT, false, crate::gpu::FILTER_BILINEAR);
        let page_ids = [t0, t1, t2];

        let target = p2l_gpu_target_create(gpu);
        assert!(!target.is_null());
        let mut nat_tex = 0u64;
        let mut cap_w = 0u32;
        let mut cap_h = 0u32;
        let mut nat_fmt = 0i32;
        assert!(p2l_gpu_target_ensure(
            gpu, target, 32, 32, 0, 1, &mut nat_tex, &mut cap_w, &mut cap_h, &mut nat_fmt
        ));
        assert!(nat_tex != 0 && cap_w >= 64 && cap_h >= 64);

        assert!(p2l_gpu_draw_rig(
            gpu,
            target,
            handle,
            page_ids.as_ptr(),
            3,
            32,
            32,
            1.0,
            0.0,
            0.0
        ));

        let mut gpu_pixels = vec![0u8; 32 * 32 * 4];
        assert!(p2l_gpu_target_read_pixels(gpu, target, 32, 32, gpu_pixels.as_mut_ptr()));

        let max_diff = sw_pixels
            .iter()
            .zip(gpu_pixels.iter())
            .map(|(&a, &b)| (a as i32 - b as i32).abs())
            .max()
            .unwrap_or(0);
        assert!(
            max_diff <= 1,
            "p2l_gpu_draw_rig diverged from p2l_render by {max_diff} (max tolerance 1 LSB)"
        );

        p2l_gpu_target_destroy(gpu, target);
        p2l_gpu_free_texture(gpu, t0);
        p2l_gpu_free_texture(gpu, t1);
        p2l_gpu_free_texture(gpu, t2);
        p2l_gpu_destroy(gpu);
        p2l_rig_free(handle);
    }
}

/// An opaque quad from 10 to 90 on both axes of a square canvas, and a software GPU target to draw it on.
#[cfg(feature = "gpu-software")]
struct QuadOnGpu {
    rig: *mut Handle,
    gpu: *mut crate::gpu::GpuDevice,
    target: *mut crate::gpu::GpuRenderTarget,
}

#[cfg(feature = "gpu-software")]
impl QuadOnGpu {
    const WIDTH: u32 = 40;
    const HEIGHT: u32 = 24;

    fn new(canvas: f32) -> Self {
        let mut m = mesh("M", None, vec![]);
        m.page = 0;
        m.geometry = Some(Geometry {
            uvs: vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0],
            indices: vec![0, 2, 1, 1, 2, 3],
            positions: vec![10.0, 10.0, 90.0, 10.0, 10.0, 90.0, 90.0, 90.0],
        });
        let mut r = rig(vec![], vec![], vec![m]);
        (r.canvas.width, r.canvas.height) = (canvas, canvas);
        r.textures = vec![Texture { kind: TextureKind::External, width: 4, height: 4, uri: "page.png".into(), data: vec![] }];
        r.render.children = vec![RenderNode::Mesh(0)];
        let rig = rig_on(r);
        let page = [220u8, 80, 50, 255].repeat(16);
        unsafe {
            assert!(p2l_render_texture(rig, 0, page.as_ptr(), 4, 4));
            let gpu = p2l_gpu_create_software();
            let target = p2l_gpu_target_create(gpu);
            let (w, h) = (Self::WIDTH, Self::HEIGHT);
            let none = ptr::null_mut();
            assert!(p2l_gpu_target_ensure(gpu, target, w, h, 0, 1, ptr::null_mut(), none, none, ptr::null_mut()));
            Self { rig, gpu, target }
        }
    }

    /// Draws through `transform`, or through null for `None`.
    fn draw(&self, transform: Option<[f32; 6]>) -> bool {
        let transform = transform.as_ref().map_or(ptr::null(), |t| t.as_ptr());
        unsafe { p2l_gpu_draw_rig_transform(self.gpu, self.target, self.rig, ptr::null(), 0, Self::WIDTH, Self::HEIGHT, transform) }
    }

    fn draw_scaled(&self, scale: f32, x: f32, y: f32) -> bool {
        unsafe { p2l_gpu_draw_rig(self.gpu, self.target, self.rig, ptr::null(), 0, Self::WIDTH, Self::HEIGHT, scale, x, y) }
    }

    fn pixels(&self) -> Vec<u8> {
        let mut pixels = vec![0u8; (Self::WIDTH * Self::HEIGHT * 4) as usize];
        assert!(unsafe { p2l_gpu_target_read_pixels(self.gpu, self.target, Self::WIDTH, Self::HEIGHT, pixels.as_mut_ptr()) });
        pixels
    }

    /// What `p2l_render` draws through the same matrix.
    fn rendered(&self, transform: Option<[f32; 6]>) -> Vec<u8> {
        let transform = transform.as_ref().map_or(ptr::null(), |t| t.as_ptr());
        let mut pixels = vec![9u8; (Self::WIDTH * Self::HEIGHT * 4) as usize];
        assert!(unsafe { p2l_render(self.rig, pixels.as_mut_ptr(), Self::WIDTH, Self::HEIGHT, transform, 0) });
        pixels
    }

    /// The columns and rows of the painted pixels, when they fill that rectangle.
    fn painted(pixels: &[u8]) -> Option<(std::ops::Range<u32>, std::ops::Range<u32>)> {
        let at = |(i, p): (usize, &[u8])| (p[3] != 0).then_some((i as u32 % Self::WIDTH, i as u32 / Self::WIDTH));
        let points: Vec<(u32, u32)> = pixels.chunks_exact(4).enumerate().filter_map(at).collect();
        let span = |of: fn(&(u32, u32)) -> u32| Some(points.iter().map(of).min()?..points.iter().map(of).max()? + 1);
        let (x, y) = (span(|p| p.0)?, span(|p| p.1)?);
        assert_eq!(points.len(), x.len() * y.len(), "the painted pixels are no rectangle");
        Some((x, y))
    }
}

#[cfg(feature = "gpu-software")]
impl Drop for QuadOnGpu {
    fn drop(&mut self) {
        unsafe {
            p2l_gpu_target_destroy(self.gpu, self.target);
            p2l_gpu_destroy(self.gpu);
            p2l_rig_free(self.rig);
        }
    }
}

#[test]
#[cfg(feature = "gpu-software")]
fn a_null_matrix_fits_the_canvas_as_in_p2l_render() {
    // 100 canvas pixels into 24 image pixels: the quad goes from 2.4 to 21.6 and covers the centers of 2 to 21.
    let quad = QuadOnGpu::new(100.0);
    assert!(quad.draw(None));
    assert_eq!(QuadOnGpu::painted(&quad.pixels()), Some((2..22, 2..22)));
    assert_eq!(QuadOnGpu::painted(&quad.rendered(None)), Some((2..22, 2..22)));

    // Nothing fits a rig without a canvas: both draw an empty picture over what was there.
    let quad = QuadOnGpu::new(0.0);
    assert!(quad.draw(Some([1.0, 0.0, 0.0, 1.0, 0.0, 0.0])));
    assert!(QuadOnGpu::painted(&quad.pixels()).is_some());
    assert!(quad.draw(None));
    assert_eq!(QuadOnGpu::painted(&quad.pixels()), None);
    assert_eq!(QuadOnGpu::painted(&quad.rendered(None)), None);
}

#[test]
#[cfg(feature = "gpu-software")]
fn a_matrix_that_is_not_finite_is_refused_and_leaves_the_target_alone() {
    let quad = QuadOnGpu::new(100.0);
    assert!(quad.draw(None));
    let before = quad.pixels();
    for at in 0..6 {
        for value in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            let mut transform = [1.0f32, 0.0, 0.0, 1.0, 0.0, 0.0];
            transform[at] = value;
            assert!(!quad.draw(Some(transform)), "{transform:?}");
        }
    }
    let (w, h) = (QuadOnGpu::WIDTH, QuadOnGpu::HEIGHT);
    let draw = |gpu, target, rig| unsafe { p2l_gpu_draw_rig_transform(gpu, target, rig, ptr::null(), 0, w, h, ptr::null()) };
    assert!(!draw(ptr::null_mut(), quad.target, quad.rig));
    assert!(!draw(quad.gpu, ptr::null_mut(), quad.rig));
    assert!(!draw(quad.gpu, quad.target, ptr::null()));
    assert!(quad.pixels() == before, "a refused draw changed the target");

    // p2l_gpu_draw_rig has always taken such numbers and drawn nothing.
    for (scale, x) in [(f32::NAN, 0.0), (f32::INFINITY, 0.0), (1.0, f32::NAN), (1.0, f32::NEG_INFINITY)] {
        assert!(quad.draw(None));
        assert!(quad.draw_scaled(scale, x, 0.0), "scale {scale}, offset {x}");
        assert_eq!(QuadOnGpu::painted(&quad.pixels()), None, "scale {scale}, offset {x}");
    }
}

#[test]
#[cfg(feature = "gpu-software")]
fn a_rig_far_larger_than_the_image_still_covers_it() {
    let quad = QuadOnGpu::new(100.0);
    // Past the range of i64 on both sides of the image, where the scissor is worked out in whole pixels.
    for transform in [[1e18, 0.0, 0.0, 1.0, -5e19, 0.0], [1e18, -1e18, 0.0, 1.0, 0.0, 0.0], [-1e18, 0.0, 0.0, 1.0, 5e19, 0.0]] {
        assert!(quad.draw(Some(transform)), "{transform:?}");
        let rendered = QuadOnGpu::painted(&quad.rendered(Some(transform)));
        assert_eq!(rendered, Some((0..40, 10..24)), "p2l_render, {transform:?}");
        assert_eq!(QuadOnGpu::painted(&quad.pixels()), rendered, "{transform:?}");
    }
}

#[test]
fn dynamic_mesh_changes_and_shared_eval_plan_with_bones_and_overrides() {
    // Two independent meshes: Mesh 0 is skinned by Bone 0 (parameter 0); Mesh 1 is static (under Part 0).
    let bone0 = Bone {
        id: "B0".into(),
        name: "B0".into(),
        parent: None,
        part: None,
        visible: true,
        enabled: true,
        flip_x: false,
        flip_y: false,
        rest_x: 0.0,
        rest_y: 0.0,
        rest_angle: 0.0,
        length: 20.0,
        pivot: Some(
            Grid::new(
                vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
                vec![
                    (vec![0], Pivot { x: 0.0, y: 0.0, angle: 0.0, scale: 1.0 }),
                    (vec![1], Pivot { x: 10.0, y: 0.0, angle: 45.0, scale: 1.0 }),
                ],
            )
            .unwrap(),
        ),
        shapes: vec![],
    };
    let mut m0 = mesh("Skinned", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m0.influences = vec![DeformInfluence {
        source: InfluenceSource::Bone(0),
        blend_mode: InfluenceBlendMode::SkinDqs,
        intensity: 1.0,
        weights: vec![1.0, 1.0, 1.0],
        vertex_indices: vec![],
        intensity_channels: vec![],
        intensity_modulators: vec![],
        source_rest_positions: None,
        local_offsets: None,
        local_shapes: vec![],
    }];
    let m1 = mesh("Static", None, vec![30.0, 0.0, 40.0, 0.0, 30.0, 10.0]);
    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = rig(vec![parameter("Turn", 0.0, 1.0, 0.0)], vec![], vec![m0, m1]);
    r.bones = vec![bone0];
    r.transform_order = Rig::compute_transform_order(&r.deformers, &r.bones).unwrap();
    r.parts = vec![Part {
        id: "P1".into(), name: "P1".into(), visible: true, sketch: false, group_mode: 0, draw_order: 500,
        children: vec![Child::Mesh(1)], channels: vec![], composite: comp, shapes: vec![],
    }];
    r.render.children = vec![RenderNode::Mesh(0), RenderNode::Mesh(1)];

    let model = Arc::into_raw(read_model(|| Ok(r)).unwrap());
    unsafe {
        let a = p2l_rig_create(model, ptr::null_mut(), 0);
        let b = p2l_rig_create(model, ptr::null_mut(), 0);
        assert!(!a.is_null() && !b.is_null());
        p2l_model_free(model);

        // Idle frame: no changes reported on either mesh.
        p2l_evaluate(a);
        assert_eq!(p2l_mesh_changes(a, 0), MESH_VISIBLE);
        assert_eq!(p2l_mesh_changes(a, 1), MESH_VISIBLE);

        // Moving Bone 0 marks only Mesh 0's vertices changed; Mesh 1 stays clean.
        p2l_set_parameter(a, 0, 1.0);
        p2l_evaluate(a);
        assert_eq!(p2l_mesh_changes(a, 0), MESH_VISIBLE | MESH_VERTICES_CHANGED);
        assert_eq!(p2l_mesh_changes(a, 1), MESH_VISIBLE);

        // Second evaluation at the exact same parameter must report zero changes (no drift).
        p2l_evaluate(a);
        assert_eq!(p2l_mesh_changes(a, 0), MESH_VISIBLE);
        assert_eq!(p2l_mesh_changes(a, 1), MESH_VISIBLE);

        // External part opacity & mesh color overrides must apply cleanly on zero-param-change frames and revert cleanly when cleared.
        assert!(p2l_set_part_opacity(a, 0, 0.5));
        let red = [1.0f32, 0.0, 0.0];
        assert!(p2l_set_mesh_colors(a, 1, red.as_ptr(), ptr::null()));
        p2l_evaluate(a);
        assert_eq!(p2l_mesh_opacity(a, 1), 0.5);
        assert_eq!(p2l_mesh_changes(a, 1), MESH_VISIBLE | MESH_OPACITY_CHANGED | MESH_COLORS_CHANGED);
        // Repeating evaluation must NOT compound opacity (0.5 -> 0.25).
        p2l_evaluate(a);
        assert_eq!(p2l_mesh_opacity(a, 1), 0.5);
        assert_eq!(p2l_mesh_changes(a, 1), MESH_VISIBLE);
        // Clearing overrides restores exact base opacity & colors.
        assert!(p2l_set_part_opacity(a, 0, 1.0));
        assert!(p2l_set_mesh_colors(a, 1, ptr::null(), ptr::null()));
        p2l_evaluate(a);
        assert_eq!(p2l_mesh_opacity(a, 1), 1.0);
        assert_eq!(p2l_mesh_changes(a, 1), MESH_VISIBLE | MESH_OPACITY_CHANGED | MESH_COLORS_CHANGED);

        // Handle `b` stayed at default pose completely independent of `a`.
        p2l_evaluate(b);
        assert_eq!(p2l_mesh_changes(b, 0), MESH_VISIBLE);
        assert!((&*a).model.eval_plan.get().is_some());
        assert_ne!((&(*a).evaluator.pose.vertices)[0], (&(*b).evaluator.pose.vertices)[0]);

        p2l_rig_free(a);
        p2l_rig_free(b);
    }
}

#[test]
fn surface_slice_reports_vertex_changes_bounds_and_hit_test_via_ffi() {
    let mut host = mesh("Host", None, vec![0.0, 0.0, 40.0, 0.0, 40.0, 40.0, 0.0, 40.0]);
    host.geometry = Some(Geometry {
        positions: vec![0.0, 0.0, 40.0, 0.0, 40.0, 40.0, 0.0, 40.0],
        uvs: vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0],
        indices: vec![0, 1, 2, 0, 2, 3],
    });
    host.offsets = Some(
        Grid::new(
            vec![Axis { parameter: 0, keys: vec![0.0, 1.0] }],
            vec![
                (vec![0], vec![0.0; 8]),
                (vec![1], vec![20.0, 10.0, 20.0, 10.0, 20.0, 10.0, 20.0, 10.0]),
            ],
        )
        .unwrap(),
    );
    let slice = Mesh {
        id: "Slice".into(),
        name: "Slice".into(),
        parent: None,
        blend: 0,
        alpha_blend: 0,
        masked_by: vec![],
        invert_mask: false,
        culling: false,
        visible: true,
        page: -1,
        geometry: Some(Geometry {
            positions: vec![],
            uvs: vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0],
            indices: vec![0, 1, 2, 0, 2, 3],
        }),
        offsets: None,
        channels: vec![],
        draw_order: 600.0,
        opacity: 1.0,
        multiply: WHITE,
        screen: BLACK,
        shapes: vec![],
        influences: vec![],
        slice_of: Some(0),
        slice_shapes: vec![],
    };
    let mut r = rig(vec![parameter("Shift", 0.0, 1.0, 0.0)], vec![], vec![host, slice]);
    r.render.children = vec![RenderNode::Mesh(0), RenderNode::Mesh(1)];
    r.hit_areas = vec![("HitSlice".into(), "Slice".into(), vec![1])];

    let model = Arc::into_raw(read_model(|| Ok(r)).unwrap());
    unsafe {
        let h = p2l_rig_create(model, ptr::null_mut(), 0);
        assert!(!h.is_null());
        p2l_model_free(model);

        // Idle frame after load: no changes yet.
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_changes(h, 1), MESH_VISIBLE);

        // Bounds and hit test at rest [0..40, 0..40].
        let (mut x0, mut y0, mut x1, mut y1) = (0.0f32, 0.0f32, 0.0f32, 0.0f32);
        assert!(p2l_mesh_bounds(h, 1, &mut x0, &mut y0, &mut x1, &mut y1));
        assert_eq!([x0, y0, x1, y1], [0.0, 0.0, 40.0, 40.0]);
        let (mut area, mut mesh_idx, mut u, mut v, mut occ) = (-1i32, -1i32, 0.0f32, 0.0f32, false);
        assert!(p2l_hit_test_ex(h, 20.0, 20.0, 0, &mut area, &mut mesh_idx, &mut u, &mut v, &mut occ));
        assert_eq!((area, mesh_idx, occ), (0, 1, false));

        // Deforming the host mesh MUST flag MESH_VERTICES_CHANGED on the SurfaceSlice too!
        p2l_set_parameter(h, 0, 1.0);
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_changes(h, 0), MESH_VISIBLE | MESH_VERTICES_CHANGED);
        assert_eq!(p2l_mesh_changes(h, 1), MESH_VISIBLE | MESH_VERTICES_CHANGED);
        assert!(p2l_mesh_bounds(h, 1, &mut x0, &mut y0, &mut x1, &mut y1));
        assert_eq!([x0, y0, x1, y1], [20.0, 10.0, 60.0, 50.0]);

        // Second evaluation at same parameter clears MESH_VERTICES_CHANGED on the slice.
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_changes(h, 1), MESH_VISIBLE);

        p2l_rig_free(h);
    }
}

#[test]
fn gpu_target_gl_framebuffer_and_disabled_backend_stubs_preserve_abi() {
    unsafe {
        assert_eq!(p2l_gpu_target_gl_framebuffer(ptr::null()), 0);
        #[cfg(feature = "gpu-software")]
        {
            let dev = p2l_gpu_create_software();
            assert!(!dev.is_null());
            let target = p2l_gpu_target_create(dev);
            assert!(!target.is_null());
            assert_eq!(p2l_gpu_target_gl_framebuffer(target), 0);
            p2l_gpu_target_destroy(dev, target);
            p2l_gpu_destroy(dev);
        }
        #[cfg(not(feature = "gpu-software"))]
        {
            assert!(p2l_gpu_create_software().is_null());
        }
        #[cfg(not(all(feature = "gpu-metal", any(target_os = "macos", target_os = "ios"))))]
        {
            let mut err = [0 as c_char; 256];
            let dev = p2l_gpu_create_metal(0, 0, err.as_mut_ptr(), err.len());
            assert!(dev.is_null());
            let msg = CStr::from_ptr(err.as_ptr()).to_string_lossy();
            assert!(!msg.is_empty(), "disabled Metal stub must report a clear error");
        }
        #[cfg(not(all(feature = "gpu-d3d12", target_os = "windows")))]
        {
            let mut err = [0 as c_char; 256];
            let dev = p2l_gpu_create_d3d12(0, 0, err.as_mut_ptr(), err.len());
            assert!(dev.is_null());
            let msg = CStr::from_ptr(err.as_ptr()).to_string_lossy();
            assert!(!msg.is_empty(), "disabled D3D12 stub must report a clear error");
        }
    }
}

#[test]
fn a_mesh_host_opacity_override_hides_and_restores_without_deactivating_clip_masks() {
    let mut r = triangle(None);
    r.meshes[0].id = "mask".into();
    r.meshes[0].draw_order = 10.0;
    let mut target = r.meshes[0].clone();
    target.id = "target".into();
    target.draw_order = 20.0;
    target.masked_by = vec![0];
    r.meshes.push(target);
    r.render.children = vec![RenderNode::Mesh(0), RenderNode::Mesh(1)];

    unsafe {
        let h = open(|| Ok(r), ptr::null_mut(), 0);
        assert!(!h.is_null());
        assert_eq!(p2l_mesh_host_opacity(ptr::null(), 0), 0.0);
        assert!(!p2l_set_mesh_opacity(ptr::null_mut(), 0, 0.0));
        assert_eq!(p2l_mesh_host_opacity(h, 0), 1.0);
        assert!(p2l_mesh_host_opacity(h, 9).is_nan());
        assert!(!p2l_set_mesh_opacity(h, 9, 0.0));

        // Hide mask mesh itself: opacity drops to 0 and P2L_MESH_VISIBLE clears, but it is NOT P2L_MESH_INACTIVE.
        assert!(p2l_set_mesh_opacity(h, 0, 0.0));
        assert_eq!(p2l_mesh_host_opacity(h, 0), 0.0);
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_opacity(h, 0), 0.0);
        assert_eq!(p2l_mesh_changes(h, 0) & MESH_VISIBLE, 0);
        assert_eq!(p2l_mesh_changes(h, 0) & MESH_INACTIVE, 0);
        assert_ne!(p2l_mesh_changes(h, 0) & MESH_VISIBILITY_CHANGED, 0);
        assert_eq!(p2l_mesh_opacity(h, 1), 1.0);

        // Non-finite resets to 1.0 and restores visibility cleanly.
        assert!(p2l_set_mesh_opacity(h, 0, f32::NAN));
        assert_eq!(p2l_mesh_host_opacity(h, 0), 1.0);
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_opacity(h, 0), 1.0);
        assert_ne!(p2l_mesh_changes(h, 0) & MESH_VISIBLE, 0);

        // Clamping out-of-range values to 0..1.
        assert!(p2l_set_mesh_opacity(h, 1, -0.5));
        assert_eq!(p2l_mesh_host_opacity(h, 1), 0.0);
        assert!(p2l_set_mesh_opacity(h, 1, 2.5));
        assert_eq!(p2l_mesh_host_opacity(h, 1), 1.0);
        p2l_rig_free(h);
    }
}

#[test]
fn mesh_draw_order_override_resorts_render_lists_isolated_groups_and_restores_on_static_params() {
    let mut m0 = mesh("back", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m0.draw_order = 100.0;
    let mut m1 = mesh("mid", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m1.draw_order = 200.0;
    let mut m2 = mesh("iso_child", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m2.draw_order = 50.0;
    let mut m3 = mesh("iso_peer", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m3.draw_order = 150.0;
    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = rig(vec![parameter("P", 0.0, 1.0, 0.0)], vec![], vec![m0, m1, m2, m3]);
    r.parts = vec![Part {
        id: "Iso".into(), name: "Iso".into(), visible: true, sketch: false, group_mode: 2, draw_order: 300,
        children: vec![Child::Mesh(2), Child::Mesh(3)], channels: vec![], composite: comp.clone(), shapes: vec![],
    }];
    r.render.children = vec![
        RenderNode::Mesh(0),
        RenderNode::Mesh(1),
        RenderNode::Group(RenderGroup {
            part: Some(0), draw_order: 300, channels: vec![], composite: Some(comp),
            children: vec![RenderNode::Mesh(2), RenderNode::Mesh(3)],
        }),
    ];

    unsafe {
        // Null-handle safety.
        assert_eq!(p2l_mesh_host_draw_order(ptr::null(), 0), 0.0);
        assert!(!p2l_set_mesh_draw_order(ptr::null_mut(), 0, 50.0));

        let h = rig_on(r);
        assert!(p2l_mesh_host_draw_order(h, 0).is_nan());
        assert!(p2l_mesh_host_draw_order(h, 99).is_nan());
        assert!(!p2l_set_mesh_draw_order(h, 99, 50.0));

        let mut order = [0u32; 8];
        let mut cmds = [0i32; 8];
        assert_eq!(p2l_render_order(h, order.as_mut_ptr(), 8), 4);
        assert_eq!(&order[..4], &[0, 1, 2, 3]);
        let nc = p2l_render_commands(h, cmds.as_mut_ptr(), 8) as usize;
        assert_eq!(&cmds[..nc], &[0, 1, -2, 2, 3, -1]);

        // Override m0 past iso group (order > 1000) and swap iso children (m2 above m3).
        assert!(p2l_set_mesh_draw_order(h, 0, 1500.0));
        assert!(p2l_set_mesh_draw_order(h, 2, -10.0));
        assert_eq!(p2l_mesh_host_draw_order(h, 0), 1500.0);
        assert_eq!(p2l_mesh_host_draw_order(h, 2), -10.0);
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_draw_order(h, 0), 1500.0);
        assert_eq!(p2l_mesh_draw_order(h, 2), -10.0);
        assert_eq!(p2l_render_order(h, order.as_mut_ptr(), 8), 4);
        assert_eq!(&order[..4], &[1, 2, 3, 0]);
        let nc = p2l_render_commands(h, cmds.as_mut_ptr(), 8) as usize;
        assert_eq!(&cmds[..nc], &[1, -2, 2, 3, -1, 0]);
        assert_ne!(p2l_mesh_changes(h, 0) & (MESH_DRAW_ORDER_CHANGED | MESH_RENDER_ORDER_CHANGED), 0);

        // Now move m2 above m3 inside the isolated group.
        assert!(p2l_set_mesh_draw_order(h, 2, 999.0));
        p2l_evaluate(h);
        assert_eq!(p2l_render_order(h, order.as_mut_ptr(), 8), 4);
        assert_eq!(&order[..4], &[1, 3, 2, 0]);
        let nc = p2l_render_commands(h, cmds.as_mut_ptr(), 8) as usize;
        assert_eq!(&cmds[..nc], &[1, -2, 3, 2, -1, 0]);
        assert_ne!(p2l_mesh_changes(h, 2) & MESH_DRAW_ORDER_CHANGED, 0);
        assert_ne!(p2l_mesh_changes(h, 2) & MESH_RENDER_ORDER_CHANGED, 0);

        // Clear with NaN on static parameters: evaluated draw order & render order must restore immediately.
        assert!(p2l_set_mesh_draw_order(h, 0, f32::NAN));
        assert!(p2l_set_mesh_draw_order(h, 2, f32::INFINITY));
        assert!(p2l_mesh_host_draw_order(h, 0).is_nan());
        assert!(p2l_mesh_host_draw_order(h, 2).is_nan());
        p2l_evaluate(h);
        assert_eq!(p2l_mesh_draw_order(h, 0), 100.0);
        assert_eq!(p2l_mesh_draw_order(h, 2), 50.0);
        assert_eq!(p2l_render_order(h, order.as_mut_ptr(), 8), 4);
        assert_eq!(&order[..4], &[0, 1, 2, 3]);
        assert_ne!(p2l_mesh_changes(h, 0) & MESH_DRAW_ORDER_CHANGED, 0);
        assert_ne!(p2l_mesh_changes(h, 0) & MESH_RENDER_ORDER_CHANGED, 0);
        assert_eq!((*h).mesh_draw_order_override_count, 0);

        p2l_rig_free(h);
    }
}

#[test]
fn clear_overrides_bits_and_reset_parameters_work_independently_and_in_bulk() {
    let mut m0 = mesh("M0", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m0.draw_order = 10.0;
    let mut m1 = mesh("M1", None, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    m1.draw_order = 20.0;
    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = rig(
        vec![parameter("P0", -1.0, 1.0, 0.25), parameter("P1", 0.0, 10.0, 5.0)],
        vec![],
        vec![m0, m1],
    );
    r.parts = vec![Part {
        id: "Part0".into(), name: "Part0".into(), visible: true, sketch: false, group_mode: 0, draw_order: 500,
        children: vec![Child::Mesh(0)], channels: vec![], composite: comp, shapes: vec![],
    }];
    r.hit_areas = vec![("Hit0".into(), "Hit0".into(), vec![0])];
    r.render.children = vec![RenderNode::Mesh(0), RenderNode::Mesh(1)];

    unsafe {
        p2l_clear_overrides(ptr::null_mut(), OVERRIDE_ALL);
        p2l_reset_parameters(ptr::null_mut());

        let h = rig_on(r);
        let mul = [0.2f32, 0.4, 0.6];
        let scr = [0.1f32, 0.2, 0.3];
        p2l_set_parameter(h, 0, -0.8);
        p2l_set_parameter(h, 1, 9.0);
        assert!(p2l_set_parameter_override(h, 0, 0.9, 1.0));
        p2l_set_opacity(h, 0.5);
        assert!(p2l_set_part_opacity(h, 0, 0.4));
        assert!(p2l_set_mesh_opacity(h, 1, 0.3));
        assert!(p2l_set_mesh_colors(h, 0, mul.as_ptr(), scr.as_ptr()));
        assert!(p2l_set_part_colors(h, 0, mul.as_ptr(), ptr::null()));
        assert!(p2l_set_mesh_draw_order(h, 0, 99.0));
        assert!(p2l_set_mesh_touch_policy(h, 0, 2)); // OCCLUDER
        assert!(p2l_set_mesh_touch_policy(h, 1, 1)); // INTERACTIVE

        // Clear only PARAMETERS.
        p2l_clear_overrides(h, OVERRIDE_PARAMETERS);
        p2l_update_stages(h, 0.0, 0);
        assert_eq!(*p2l_parameter_current(h), -0.8);
        assert_eq!(p2l_opacity(h), 0.5);
        assert_eq!(p2l_part_opacity(h, 0), 0.4);
        assert_eq!(p2l_mesh_host_opacity(h, 1), 0.3);
        assert!(p2l_mesh_host_colors(h, 0, ptr::null_mut(), ptr::null_mut()));
        assert_eq!(p2l_mesh_host_draw_order(h, 0), 99.0);
        assert_eq!(p2l_mesh_touch_policy(h, 0), 2);

        // Clear only OPACITY.
        p2l_clear_overrides(h, OVERRIDE_OPACITY);
        assert_eq!(p2l_opacity(h), 1.0);
        assert_eq!(p2l_part_opacity(h, 0), 1.0);
        assert_eq!(p2l_mesh_host_opacity(h, 1), 1.0);
        assert_eq!((*h).mesh_opacity_override_count, 0);
        assert!(p2l_mesh_host_colors(h, 0, ptr::null_mut(), ptr::null_mut()));

        // Clear only COLORS.
        p2l_clear_overrides(h, OVERRIDE_COLORS);
        assert!(!p2l_mesh_host_colors(h, 0, ptr::null_mut(), ptr::null_mut()));
        assert!(!p2l_part_host_colors(h, 0, ptr::null_mut(), ptr::null_mut()));
        assert_eq!((*h).color_override_count, 0);
        assert_eq!(p2l_mesh_host_draw_order(h, 0), 99.0);

        // Clear only DRAW_ORDER.
        p2l_clear_overrides(h, OVERRIDE_DRAW_ORDER);
        assert!(p2l_mesh_host_draw_order(h, 0).is_nan());
        assert_eq!((*h).mesh_draw_order_override_count, 0);
        assert_eq!(p2l_mesh_touch_policy(h, 0), 2);

        // Clear only TOUCH.
        p2l_clear_overrides(h, OVERRIDE_TOUCH);
        assert_eq!(p2l_mesh_touch_policy(h, 0), 1); // back to default INTERACTIVE
        assert_eq!(p2l_mesh_touch_policy(h, 1), 0); // back to default PASSTHROUGH

        // Test OVERRIDE_ALL.
        assert!(p2l_set_parameter_override(h, 1, 1.0, 1.0));
        p2l_set_opacity(h, 0.2);
        assert!(p2l_set_mesh_colors(h, 0, mul.as_ptr(), scr.as_ptr()));
        assert!(p2l_set_mesh_draw_order(h, 1, 5.0));
        assert!(p2l_set_mesh_touch_policy(h, 1, 2));
        p2l_clear_overrides(h, OVERRIDE_ALL);
        p2l_update_stages(h, 0.0, 0);
        assert_eq!(*p2l_parameter_current(h).add(1), 9.0);
        assert_eq!(p2l_opacity(h), 1.0);
        assert!(!p2l_mesh_host_colors(h, 0, ptr::null_mut(), ptr::null_mut()));
        assert!(p2l_mesh_host_draw_order(h, 1).is_nan());
        assert_eq!(p2l_mesh_touch_policy(h, 1), 0);

        // Reset base parameters to defaults.
        p2l_reset_parameters(h);
        p2l_evaluate(h);
        assert_eq!(*p2l_parameter_values(h), 0.25);
        assert_eq!(*p2l_parameter_values(h).add(1), 5.0);
        assert_eq!(*p2l_parameter_current(h), 0.25);
        assert_eq!(*p2l_parameter_current(h).add(1), 5.0);

        p2l_rig_free(h);
    }
}

#[test]
fn host_color_readback_reports_mesh_and_part_overrides_accurately() {
    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    let mut r = triangle(None);
    r.parts = vec![Part {
        id: "P".into(), name: "P".into(), visible: true, sketch: false, group_mode: 0, draw_order: 500,
        children: vec![Child::Mesh(0)], channels: vec![], composite: comp, shapes: vec![],
    }];

    unsafe {
        assert!(!p2l_mesh_host_colors(ptr::null(), 0, ptr::null_mut(), ptr::null_mut()));
        assert!(!p2l_part_host_colors(ptr::null(), 0, ptr::null_mut(), ptr::null_mut()));

        let h = rig_on(r);
        let mut mul_out = [0.0f32; 3];
        let mut scr_out = [0.0f32; 3];
        assert!(!p2l_mesh_host_colors(h, 0, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        assert!(!p2l_part_host_colors(h, 0, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        assert!(!p2l_mesh_host_colors(h, 5, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        assert!(!p2l_part_host_colors(h, 5, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));

        let mul = [0.1f32, 0.2, 0.3];
        let scr = [0.4f32, 0.5, 0.6];
        assert!(p2l_set_mesh_colors(h, 0, mul.as_ptr(), ptr::null()));
        assert!(p2l_mesh_host_colors(h, 0, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        assert_eq!(mul_out, mul);
        assert_eq!(scr_out, BLACK);
        assert!(p2l_mesh_host_colors(h, 0, ptr::null_mut(), ptr::null_mut()));

        assert!(p2l_set_part_colors(h, 0, ptr::null(), scr.as_ptr()));
        assert!(p2l_part_host_colors(h, 0, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        assert_eq!(mul_out, WHITE);
        assert_eq!(scr_out, scr);

        assert!(p2l_set_mesh_colors(h, 0, ptr::null(), ptr::null()));
        assert!(p2l_set_part_colors(h, 0, ptr::null(), ptr::null()));
        assert!(!p2l_mesh_host_colors(h, 0, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        assert!(!p2l_part_host_colors(h, 0, mul_out.as_mut_ptr(), scr_out.as_mut_ptr()));
        p2l_rig_free(h);
    }
}

#[test]
fn o1_id_lookups_match_first_occurrence_and_handle_missing_and_null() {
    let mut r = rig(
        vec![parameter("ParamA", 0.0, 1.0, 0.0), parameter("ParamA", 0.0, 1.0, 0.0)],
        vec![],
        vec![
            mesh("MeshA", None, vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0]),
            mesh("MeshA", None, vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0]),
            mesh("MeshB", None, vec![0.0, 0.0, 1.0, 0.0, 0.0, 1.0]),
        ],
    );
    let comp = Composite {
        blend: 0, alpha_blend: 0, masked_by: vec![], masked_by_parts: vec![], invert_mask: false, opacity: 1.0, multiply: WHITE, screen: BLACK,
    };
    r.clips = vec![hold("Clip0", 0.5), hold("Clip0", 1.0), hold("Clip1", 0.2)];
    r.parts = vec![
        Part {
            id: "Part0".into(), name: "P0".into(), visible: true, sketch: false, group_mode: 0, draw_order: 100,
            children: vec![], channels: vec![], composite: comp.clone(), shapes: vec![],
        },
        Part {
            id: "Part1".into(), name: "P1".into(), visible: true, sketch: false, group_mode: 0, draw_order: 200,
            children: vec![], channels: vec![], composite: comp, shapes: vec![],
        },
    ];
    r.extensions.bones = vec![(0, "Bone0".into()), (1, "Bone0".into()), (2, "Bone1".into())];
    r.expressions = vec![
        crate::expression::Expression { id: "Expr0".into(), name: "E0".into(), fade_in: 0.5, fade_out: 0.5, parameters: vec![] },
        crate::expression::Expression { id: "Expr1".into(), name: "E1".into(), fade_in: 0.5, fade_out: 0.5, parameters: vec![] },
    ];
    r.hit_areas = vec![
        ("Hit0".into(), "H0".into(), vec![0]),
        ("Hit0".into(), "H0dup".into(), vec![1]),
        ("Hit1".into(), "H1".into(), vec![2]),
    ];
    r.extensions.graph.inputs = vec![("In0".into(), 0.0), ("In0".into(), 1.0), ("In1".into(), 0.5)];
    r.extensions.surfaces = vec![
        crate::surface::DynamicSurface {
            id: "Surf0".into(),
            mesh: 0,
            corners_uv: [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]],
        },
        crate::surface::DynamicSurface {
            id: "Surf1".into(),
            mesh: 2,
            corners_uv: [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]],
        },
    ];

    let c = |s: &str| CString::new(s).unwrap();
    unsafe {
        let missing = c("Nope");
        let h = rig_on(r);

        assert_eq!(p2l_parameter_index(ptr::null(), c("ParamA").as_ptr()), -1);
        assert_eq!(p2l_parameter_index(h, ptr::null()), -1);
        assert_eq!(p2l_parameter_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_parameter_index(h, c("ParamA").as_ptr()), 0);

        assert_eq!(p2l_clip_index(ptr::null(), c("Clip0").as_ptr()), -1);
        assert_eq!(p2l_clip_index(h, ptr::null()), -1);
        assert_eq!(p2l_clip_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_clip_index(h, c("Clip0").as_ptr()), 0);
        assert_eq!(p2l_clip_index(h, c("Clip1").as_ptr()), 2);

        assert_eq!(p2l_mesh_index(ptr::null(), c("MeshA").as_ptr()), -1);
        assert_eq!(p2l_mesh_index(h, ptr::null()), -1);
        assert_eq!(p2l_mesh_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_mesh_index(h, c("MeshA").as_ptr()), 0);
        assert_eq!(p2l_mesh_index(h, c("MeshB").as_ptr()), 2);

        assert_eq!(p2l_part_index(ptr::null(), c("Part0").as_ptr()), -1);
        assert_eq!(p2l_part_index(h, ptr::null()), -1);
        assert_eq!(p2l_part_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_part_index(h, c("Part0").as_ptr()), 0);
        assert_eq!(p2l_part_index(h, c("Part1").as_ptr()), 1);

        assert_eq!(p2l_bone_index(ptr::null(), c("Bone0").as_ptr()), -1);
        assert_eq!(p2l_bone_index(h, ptr::null()), -1);
        assert_eq!(p2l_bone_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_bone_index(h, c("Bone0").as_ptr()), 0);
        assert_eq!(p2l_bone_index(h, c("Bone1").as_ptr()), 2);

        assert_eq!(p2l_expression_index(ptr::null(), c("Expr0").as_ptr()), -1);
        assert_eq!(p2l_expression_index(h, ptr::null()), -1);
        assert_eq!(p2l_expression_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_expression_index(h, c("Expr0").as_ptr()), 0);
        assert_eq!(p2l_expression_index(h, c("Expr1").as_ptr()), 1);

        assert_eq!(p2l_hit_area_index(ptr::null(), c("Hit0").as_ptr()), -1);
        assert_eq!(p2l_hit_area_index(h, ptr::null()), -1);
        assert_eq!(p2l_hit_area_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_hit_area_index(h, c("Hit0").as_ptr()), 0);
        assert_eq!(p2l_hit_area_index(h, c("Hit1").as_ptr()), 2);

        assert_eq!(p2l_graph_input_index(ptr::null(), c("In0").as_ptr()), -1);
        assert_eq!(p2l_graph_input_index(h, ptr::null()), -1);
        assert_eq!(p2l_graph_input_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_graph_input_index(h, c("In0").as_ptr()), 0);
        assert_eq!(p2l_graph_input_index(h, c("In1").as_ptr()), 2);

        assert_eq!(p2l_surface_index(ptr::null(), c("Surf0").as_ptr()), -1);
        assert_eq!(p2l_surface_index(h, ptr::null()), -1);
        assert_eq!(p2l_surface_index(h, missing.as_ptr()), -1);
        assert_eq!(p2l_surface_index(h, c("Surf0").as_ptr()), 0);
        assert_eq!(p2l_surface_index(h, c("Surf1").as_ptr()), 1);

        p2l_rig_free(h);
    }
}

#[test]
fn expression_weight_and_priority_readback_track_fades_and_bounds() {
    let mut r = triangle(None);
    r.expressions = vec![
        crate::expression::Expression {
            id: "Smile".into(), name: "Smile".into(), fade_in: 1.0, fade_out: 1.0,
            parameters: vec![(0, crate::expression::Blend::Overwrite, 1.0)],
        },
        crate::expression::Expression {
            id: "Blink".into(), name: "Blink".into(), fade_in: 0.5, fade_out: 0.5,
            parameters: vec![(0, crate::expression::Blend::Overwrite, 0.0)],
        },
    ];

    unsafe {
        assert_eq!(p2l_expression_weight(ptr::null(), 0), 0.0);
        assert_eq!(p2l_expression_priority(ptr::null(), 0), 0);

        let h = rig_on(r);
        assert_eq!(p2l_expression_weight(h, 0), 0.0);
        assert!(p2l_expression_weight(h, 5).is_nan());
        assert_eq!(p2l_expression_priority(h, 0), 0);
        assert_eq!(p2l_expression_priority(h, 5), 0);

        assert!(p2l_set_expression_priority(h, 0, 7));
        assert_eq!(p2l_expression_priority(h, 0), 7);
        assert_eq!(p2l_expression_priority(h, 1), 0);

        assert!(p2l_expression_add(h, 0));
        p2l_update(h, 0.5);
        let mid = p2l_expression_weight(h, 0);
        assert!((mid - 0.5).abs() < 1e-4, "expected mid fade ~0.5, got {mid}");

        p2l_update(h, 0.6);
        assert!((p2l_expression_weight(h, 0) - 1.0).abs() < 1e-4);

        assert!(p2l_expression_remove(h, 0));
        p2l_update(h, 0.5);
        let out_mid = p2l_expression_weight(h, 0);
        assert!((out_mid - 0.5).abs() < 1e-4, "expected mid fade-out ~0.5, got {out_mid}");

        p2l_update(h, 0.6);
        assert_eq!(p2l_expression_weight(h, 0), 0.0);
        assert_eq!(p2l_expression_priority(h, 0), 7);

        p2l_rig_free(h);
    }
}
