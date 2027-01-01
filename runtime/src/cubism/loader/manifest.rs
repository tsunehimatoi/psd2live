//! Cubism `.model3.json` manifest parsing and bare `.moc3` companion asset resolution.
//!
//! Both entry points delegate JSON parsing and registration to the shared helpers in `assets`.

use super::assets::{
    add_or_merge_role, c_string_clean, discover_moc_textures, load_display_info,
    load_expression_entry, load_motion_entry, load_physics, load_pose, load_userdata,
    pick_companion_json, png_dimensions, stem_matches_moc, strip_case_insensitive_suffix,
    CompanionAssets,
};
use crate::cubism::archive::{join_rel, parent_rel, Bundle};
use crate::cubism::json::JsonValue;
use crate::rig::{Parameter, Part, Texture, TextureKind};
use std::collections::{HashMap, HashSet};

/// Resolves all textures, sidecar JSONs, groups, hit areas, and layout declared in a `.model3.json` manifest.
#[allow(clippy::too_many_arguments)]
pub(super) fn load_manifest_assets(
    manifest: &JsonValue,
    base_dir: &str,
    bundle: &Bundle,
    parameters: &mut [Parameter],
    parts: &mut [Part],
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
    mesh_by_id: &HashMap<String, usize>,
    snaps: Vec<(usize, Vec<f32>)>,
    assets: &mut CompanionAssets,
) {
    if let Some(refs) = manifest.get("FileReferences") {
        // Textures
        if let Some(tex_arr) = refs.get("Textures").and_then(JsonValue::as_array) {
            for item in tex_arr {
                if let Some(rel) = item.as_str() {
                    let loaded = join_rel(base_dir, rel)
                        .ok()
                        .and_then(|resolved| bundle.read(&resolved))
                        .and_then(|bytes| png_dimensions(&bytes).map(|(w, h)| (w, h, bytes)));
                    if let Some((w, h, bytes)) = loaded {
                        assets.textures.push(Texture {
                            width: w,
                            height: h,
                            kind: TextureKind::Png,
                            data: bytes,
                            uri: rel.to_string(),
                        });
                    } else {
                        assets.textures.push(Texture {
                            width: 0,
                            height: 0,
                            kind: TextureKind::External,
                            data: Vec::new(),
                            uri: rel.to_string(),
                        });
                    }
                }
            }
        }

        // DisplayInfo (.cdi3.json)
        if let Some(cdi_rel) = refs.str_field("DisplayInfo") {
            if let Ok(path) = join_rel(base_dir, cdi_rel) {
                if let Some(g) = load_display_info(bundle, &path, parameters, parts, param_by_id, part_by_id, snaps) {
                    assets.gui = Some(g);
                }
            }
        }

        // Physics (.physics3.json)
        if let Some(phys_rel) = refs.str_field("Physics") {
            if let Ok(path) = join_rel(base_dir, phys_rel) {
                load_physics(bundle, &path, param_by_id, assets);
            }
        }

        // Pose (.pose3.json)
        if let Some(pose_rel) = refs.str_field("Pose") {
            if let Ok(path) = join_rel(base_dir, pose_rel) {
                load_pose(bundle, &path, part_by_id, assets);
            }
        }

        // UserData (.userdata3.json)
        if let Some(ud_rel) = refs.str_field("UserData") {
            if let Ok(path) = join_rel(base_dir, ud_rel) {
                load_userdata(bundle, &path, mesh_by_id, assets);
            }
        }

        let moc_stem = refs
            .str_field("Moc")
            .map(|m| {
                let base = m.rsplit(['/', '\\']).next().unwrap_or(m);
                strip_case_insensitive_suffix(base, ".moc3").unwrap_or(base)
            })
            .unwrap_or("");

        // Expressions (.exp3.json)
        if let Some(exp_arr) = refs.get("Expressions").and_then(JsonValue::as_array) {
            let mut used_exp_ids: HashSet<String> = HashSet::new();
            for (idx, entry) in exp_arr.iter().enumerate() {
                let Some(file_rel) = entry.str_field("File") else { continue };
                let raw_name = entry.str_field("Name").unwrap_or("");
                if let Ok(path) = join_rel(base_dir, file_rel) {
                    load_expression_entry(
                        bundle,
                        &path,
                        raw_name,
                        file_rel,
                        moc_stem,
                        idx,
                        param_by_id,
                        &mut used_exp_ids,
                        assets,
                    );
                }
            }
        }

        // Motions (.motion3.json)
        if let Some(motions_obj) = refs.get("Motions").and_then(JsonValue::as_object) {
            let mut used_clip_ids: HashSet<String> = HashSet::new();
            for (group_name, group_val) in motions_obj {
                let Some(arr) = group_val.as_array() else { continue };
                let group_len = arr.len();
                for (entry_idx, entry) in arr.iter().enumerate() {
                    let Some(file_rel) = entry.str_field("File") else { continue };
                    let Ok(path) = join_rel(base_dir, file_rel) else { continue };

                    let file_base = file_rel.rsplit(['/', '\\']).next().unwrap_or(file_rel);
                    let stem = strip_case_insensitive_suffix(file_base, ".motion3.json")
                        .or_else(|| strip_case_insensitive_suffix(file_base, ".json"))
                        .unwrap_or(file_base);
                    let explicit_name = entry.str_field("Name").filter(|n| !n.is_empty());
                    let base_id = if let Some(n) = explicit_name {
                        let n_base = n.rsplit(['/', '\\']).next().unwrap_or(n);
                        strip_case_insensitive_suffix(n_base, ".motion3.json")
                            .or_else(|| strip_case_insensitive_suffix(n_base, ".json"))
                            .unwrap_or(n)
                            .to_string()
                    } else if group_name.is_empty() {
                        stem.to_string()
                    } else if group_len == 1 {
                        group_name.clone()
                    } else {
                        format!("{group_name}_{entry_idx}")
                    };
                    let display_name = explicit_name.unwrap_or(stem).to_string();
                    let fade_in_override = entry.f32_field("FadeInTime").filter(|&v| v >= 0.0);
                    let fade_out_override = entry.f32_field("FadeOutTime").filter(|&v| v >= 0.0);
                    let sound = entry.str_field("Sound").unwrap_or("");
                    load_motion_entry(
                        bundle,
                        &path,
                        base_id,
                        display_name,
                        group_name.clone(),
                        entry_idx,
                        fade_in_override,
                        fade_out_override,
                        sound,
                        param_by_id,
                        part_by_id,
                        &mut used_clip_ids,
                        assets,
                    );
                }
            }
        }
    }

    // Groups -> Roles
    if let Some(groups_arr) = manifest.get("Groups").and_then(JsonValue::as_array) {
        for g in groups_arr {
            let target = g.str_field("Target").unwrap_or("Parameter");
            if target != "Parameter" {
                continue;
            }
            let Some(name) = g.str_field("Name") else { continue };
            let Some(ids) = g.get("Ids").and_then(JsonValue::as_array) else { continue };
            let indices: Vec<usize> = ids
                .iter()
                .filter_map(|v| v.as_str().and_then(|id| param_by_id.get(id).copied()))
                .collect();
            if !indices.is_empty() {
                add_or_merge_role(&mut assets.roles, name, indices);
            }
        }
    }

    // HitAreas: `.model3.json` maps logical `Name` (e.g. "Head", "Body") to target ArtMesh `Id`.
    if let Some(hit_arr) = manifest.get("HitAreas").and_then(JsonValue::as_array) {
        for h in hit_arr {
            let raw_id = h.str_field("Id").unwrap_or("");
            let raw_name = h.str_field("Name").unwrap_or("");
            let (mesh_idx, logical_name) = if let Some(&m) = mesh_by_id.get(raw_id) {
                let label = if !raw_name.is_empty() { raw_name } else { raw_id };
                (Some(m), label)
            } else if let Some(&m) = mesh_by_id.get(raw_name) {
                let label = if !raw_id.is_empty() { raw_id } else { raw_name };
                (Some(m), label)
            } else {
                (None, "")
            };
            if let Some(m) = mesh_idx {
                if let Some(existing) = assets.hit_areas.iter_mut().find(|(aid, _, _)| aid == logical_name) {
                    if !existing.2.contains(&m) {
                        existing.2.push(m);
                    }
                } else {
                    assets.hit_areas.push((logical_name.to_string(), logical_name.to_string(), vec![m]));
                }
            }
        }
    }

    // Layout
    if let Some(layout_obj) = manifest.get("Layout").and_then(JsonValue::as_object) {
        for (k, v) in layout_obj {
            if let Some(num) = v.as_f32() {
                assets.layout_meta.push((format!("layout.{k}"), num.to_string()));
                assets.layout.push((c_string_clean(k), num));
            }
        }
    }
}

/// Auto-discovers companion textures and Cubism JSON sidecars for a bare `.moc3` opened without a manifest.
#[allow(clippy::too_many_arguments)]
pub(super) fn discover_bare_moc_assets(
    bundle: &Bundle,
    moc_entry_rel: Option<&str>,
    parameters: &mut [Parameter],
    parts: &mut [Part],
    param_by_id: &HashMap<String, usize>,
    part_by_id: &HashMap<String, usize>,
    mesh_by_id: &HashMap<String, usize>,
    snaps: Vec<(usize, Vec<f32>)>,
    assets: &mut CompanionAssets,
) {
    let moc_rel = moc_entry_rel.unwrap_or("");
    let base_dir = parent_rel(moc_rel);
    let moc_file = moc_rel.rsplit('/').next().unwrap_or(moc_rel);
    let moc_stem = strip_case_insensitive_suffix(moc_file, ".moc3").unwrap_or(moc_file);
    let all_files = bundle.list_files();
    let scoped: Vec<String> = all_files
        .into_iter()
        .filter(|f| {
            if base_dir.is_empty() {
                true
            } else {
                f.starts_with(base_dir)
                    && f.as_bytes().get(base_dir.len()) == Some(&b'/')
            }
        })
        .collect();

    let moc_rel_lower = moc_rel.to_ascii_lowercase();
    let multi_model_dir = scoped.iter().any(|f| {
        let lower = f.to_ascii_lowercase();
        lower.ends_with(".model3.json")
            || (lower.ends_with(".moc3") && lower != moc_rel_lower)
    });

    // 1. Companion texture pages
    let discovered_tex_paths = discover_moc_textures(&scoped, base_dir, moc_stem, multi_model_dir);
    for rel in discovered_tex_paths {
        if let Some(bytes) = bundle.read(&rel) {
            let (w, h) = png_dimensions(&bytes).unwrap_or((0, 0));
            assets.textures.push(Texture {
                width: w,
                height: h,
                kind: TextureKind::Png,
                data: bytes,
                uri: rel,
            });
        }
    }

    // 2. DisplayInfo (.cdi3.json)
    if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".cdi3.json", multi_model_dir) {
        if let Some(g) = load_display_info(bundle, &path, parameters, parts, param_by_id, part_by_id, snaps) {
            assets.gui = Some(g);
        }
    }

    // 3. Physics (.physics3.json)
    if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".physics3.json", multi_model_dir) {
        load_physics(bundle, &path, param_by_id, assets);
    }

    // 4. Pose (.pose3.json)
    if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".pose3.json", multi_model_dir) {
        load_pose(bundle, &path, part_by_id, assets);
    }

    // 5. UserData (.userdata3.json)
    if let Some(path) = pick_companion_json(&scoped, base_dir, moc_stem, ".userdata3.json", multi_model_dir) {
        load_userdata(bundle, &path, mesh_by_id, assets);
    }

    // 6. Expressions (*.exp3.json)
    let mut used_exp_ids: HashSet<String> = HashSet::new();
    for (idx, path) in scoped
        .iter()
        .filter(|f| {
            if !f.to_ascii_lowercase().ends_with(".exp3.json") {
                return false;
            }
            if !multi_model_dir {
                return true;
            }
            let file_base = f.rsplit('/').next().unwrap_or(f);
            let stem = strip_case_insensitive_suffix(file_base, ".exp3.json").unwrap_or(file_base);
            stem_matches_moc(stem, moc_stem)
        })
        .enumerate()
    {
        load_expression_entry(
            bundle,
            path,
            "",
            path,
            moc_stem,
            idx,
            param_by_id,
            &mut used_exp_ids,
            assets,
        );
    }

    // 7. Motions (*.motion3.json)
    let mut used_clip_ids: HashSet<String> = HashSet::new();
    for (idx, path) in scoped
        .iter()
        .filter(|f| {
            if !f.to_ascii_lowercase().ends_with(".motion3.json") {
                return false;
            }
            if !multi_model_dir {
                return true;
            }
            let file_base = f.rsplit('/').next().unwrap_or(f);
            let stem = strip_case_insensitive_suffix(file_base, ".motion3.json").unwrap_or(file_base);
            stem_matches_moc(stem, moc_stem)
        })
        .enumerate()
    {
        let file_base = path.rsplit('/').next().unwrap_or(path);
        let stem = strip_case_insensitive_suffix(file_base, ".motion3.json").unwrap_or(file_base);
        let group = if stem.to_ascii_lowercase().contains("idle")
            || path.to_ascii_lowercase().contains("/idle/")
        {
            "Idle".to_string()
        } else {
            String::new()
        };
        load_motion_entry(
            bundle,
            path,
            stem.to_string(),
            stem.to_string(),
            group,
            idx,
            None,
            None,
            "",
            param_by_id,
            part_by_id,
            &mut used_clip_ids,
            assets,
        );
    }
}
