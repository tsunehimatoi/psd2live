//! Bundle and filesystem asset resolution for Cubism models:
//! - `QDPREVIEW` binary bundles (`b"QDPREVIEW"`, version 1)
//! - `.zip` archives (`PK\x03\x04`, Stored and Deflate entries via `miniz_oxide`)
//! - Disk `.model3.json`, `.moc3` or model directory trees (including `runtime/*.model3.json` layouts
//!   referencing sibling `../textures/` or `../motions/` directories).
//! MIT License.

use crate::cubism::json::JsonValue;
use std::collections::{HashMap, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};

const MAX_BUNDLE_BYTES: usize = 512 * 1024 * 1024;
const MAX_DIR_SCAN_DEPTH: usize = 4;
const MAX_DIR_SCAN_ENTRIES: usize = 4096;
const MAX_PARENT_ASCENT: usize = 1;

pub const QDPREVIEW_MAGIC: &[u8; 9] = b"QDPREVIEW";
pub const ZIP_MAGIC: &[u8; 4] = b"PK\x03\x04";
pub const MOC3_MAGIC: &[u8; 4] = b"MOC3";

/// Normalizes a relative asset path (`\` -> `/`, collapses `.` and `..`) without escaping the bundle root.
pub fn normalize_rel_path(raw: &str) -> Result<String, String> {
    if raw.starts_with('/') || raw.starts_with('\\') || raw.contains('\0') || raw.contains(':') {
        return Err(format!("Asset path `{raw}` must be relative to the model root"));
    }
    let mut parts: Vec<&str> = Vec::new();
    let normalized = raw.replace('\\', "/");
    for seg in normalized.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                if parts.pop().is_none() {
                    return Err(format!("Asset path `{raw}` escapes the model root"));
                }
            }
            other => parts.push(other),
        }
    }
    let joined = parts.join("/");
    if !joined.is_empty()
        && !Path::new(&joined)
            .components()
            .all(|c| matches!(c, std::path::Component::Normal(_)))
    {
        return Err(format!("Asset path `{raw}` contains invalid path components"));
    }
    Ok(joined)
}

pub fn join_rel(base_dir: &str, child: &str) -> Result<String, String> {
    if base_dir.is_empty() {
        normalize_rel_path(child)
    } else {
        normalize_rel_path(&format!("{base_dir}/{child}"))
    }
}

pub fn parent_rel(path: &str) -> &str {
    path.rfind('/').map_or("", |idx| &path[..idx])
}

/// Abstract virtual filesystem for reading a `.model3.json` manifest and its companion assets.
pub enum Bundle {
    Memory {
        manifest_path: Option<String>,
        files: HashMap<String, Vec<u8>>,
        lower_index: HashMap<String, String>,
    },
    Disk {
        root_dir: PathBuf,
        entry_file: PathBuf,
    },
}

impl Bundle {
    pub fn from_memory_map(manifest_path: Option<String>, raw_files: Vec<(String, Vec<u8>)>) -> Result<Self, String> {
        let mut files = HashMap::with_capacity(raw_files.len());
        let mut lower_index = HashMap::with_capacity(raw_files.len());
        for (path, data) in raw_files {
            let norm = normalize_rel_path(&path)?;
            if !norm.is_empty() {
                lower_index.insert(norm.to_ascii_lowercase(), norm.clone());
                files.insert(norm, data);
            }
        }
        let manifest_path = match manifest_path {
            Some(m) if !m.is_empty() => Some(normalize_rel_path(&m)?),
            _ => None,
        };
        Ok(Bundle::Memory { manifest_path, files, lower_index })
    }

    pub fn from_qdpreview(bytes: &[u8]) -> Result<Self, String> {
        if bytes.len() < 21 || &bytes[..9] != QDPREVIEW_MAGIC {
            return Err("Not a QDPREVIEW bundle".to_string());
        }
        let mut at = 9usize;
        let u32_at = |pos: usize| -> Result<u32, String> {
            let s = bytes.get(pos..pos + 4).ok_or_else(|| "Truncated QDPREVIEW header".to_string())?;
            Ok(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
        };
        let u64_at = |pos: usize| -> Result<u64, String> {
            let s = bytes.get(pos..pos + 8).ok_or_else(|| "Truncated QDPREVIEW entry".to_string())?;
            Ok(u64::from_le_bytes([s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7]]))
        };
        let version = u32_at(at)?;
        at += 4;
        if version != 1 {
            return Err(format!("Unsupported QDPREVIEW version {version}"));
        }
        let manifest_len = u32_at(at)? as usize;
        at += 4;
        let asset_count = u32_at(at)? as usize;
        at += 4;
        let manifest_end = at.checked_add(manifest_len).ok_or_else(|| "Truncated QDPREVIEW manifest path".to_string())?;
        let manifest_bytes = bytes
            .get(at..manifest_end)
            .ok_or_else(|| "Truncated QDPREVIEW manifest path".to_string())?;
        at = manifest_end;
        let manifest_path = std::str::from_utf8(manifest_bytes)
            .map_err(|e| format!("Invalid UTF-8 in QDPREVIEW manifest path: {e}"))?
            .to_string();

        if asset_count > 65536 {
            return Err("QDPREVIEW asset count exceeds safety limit".to_string());
        }
        let mut total = 0usize;
        let mut files = Vec::with_capacity(asset_count);
        for _ in 0..asset_count {
            let path_len = u32_at(at)? as usize;
            at = at.checked_add(4).ok_or_else(|| "Truncated QDPREVIEW entry".to_string())?;
            let payload_len_u64 = u64_at(at)?;
            at = at.checked_add(8).ok_or_else(|| "Truncated QDPREVIEW entry".to_string())?;
            let payload_len = usize::try_from(payload_len_u64)
                .map_err(|_| "QDPREVIEW payload too large".to_string())?;
            total = total.saturating_add(payload_len);
            if total > MAX_BUNDLE_BYTES {
                return Err("QDPREVIEW bundle exceeds memory limit".to_string());
            }
            let path_end = at.checked_add(path_len).ok_or_else(|| "Truncated QDPREVIEW asset path".to_string())?;
            let path_bytes = bytes
                .get(at..path_end)
                .ok_or_else(|| "Truncated QDPREVIEW asset path".to_string())?;
            at = path_end;
            let payload_end = at.checked_add(payload_len).ok_or_else(|| "Truncated QDPREVIEW asset payload".to_string())?;
            let payload = bytes
                .get(at..payload_end)
                .ok_or_else(|| "Truncated QDPREVIEW asset payload".to_string())?;
            at = payload_end;
            let path = std::str::from_utf8(path_bytes)
                .map_err(|e| format!("Invalid UTF-8 in QDPREVIEW asset path: {e}"))?
                .to_string();
            files.push((path, payload.to_vec()));
        }
        Self::from_memory_map(Some(manifest_path), files)
    }

    pub fn from_zip(bytes: &[u8]) -> Result<Self, String> {
        if bytes.len() < 22 || &bytes[..4] != ZIP_MAGIC {
            return Err("Not a ZIP archive".to_string());
        }
        // Locate End of Central Directory (EOCD) signature 0x06054b50 within the last 65557 bytes.
        let search_start = bytes.len().saturating_sub(65557);
        let mut eocd = None;
        for i in (search_start..=bytes.len() - 22).rev() {
            if &bytes[i..i + 4] == b"PK\x05\x06" {
                eocd = Some(i);
                break;
            }
        }
        let eocd = eocd.ok_or_else(|| "ZIP archive is missing End of Central Directory".to_string())?;
        let u16_at = |pos: usize| -> Result<u16, String> {
            let s = bytes.get(pos..pos + 2).ok_or_else(|| "Truncated ZIP structure".to_string())?;
            Ok(u16::from_le_bytes([s[0], s[1]]))
        };
        let u32_at = |pos: usize| -> Result<u32, String> {
            let s = bytes.get(pos..pos + 4).ok_or_else(|| "Truncated ZIP structure".to_string())?;
            Ok(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
        };
        let count = u16_at(eocd + 10)? as usize;
        let cd_offset = u32_at(eocd + 16)? as usize;
        let mut at = cd_offset;
        let mut total_uncompressed = 0usize;
        let mut files = Vec::with_capacity(count);
        for _ in 0..count {
            let sig_end = at.checked_add(4).ok_or_else(|| "Corrupt ZIP Central Directory entry".to_string())?;
            if bytes.get(at..sig_end) != Some(b"PK\x01\x02") {
                return Err("Corrupt ZIP Central Directory entry".to_string());
            }
            let method = u16_at(at.checked_add(10).ok_or_else(|| "Truncated ZIP structure".to_string())?)?;
            let comp_size = u32_at(at.checked_add(20).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let uncomp_size = u32_at(at.checked_add(24).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let name_len = u16_at(at.checked_add(28).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let extra_len = u16_at(at.checked_add(30).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let comment_len = u16_at(at.checked_add(32).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let local_offset = u32_at(at.checked_add(42).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let name_start = at.checked_add(46).ok_or_else(|| "Truncated ZIP entry filename".to_string())?;
            let name_end = name_start.checked_add(name_len).ok_or_else(|| "Truncated ZIP entry filename".to_string())?;
            let name_bytes = bytes
                .get(name_start..name_end)
                .ok_or_else(|| "Truncated ZIP entry filename".to_string())?;
            at = name_end
                .checked_add(extra_len)
                .and_then(|v| v.checked_add(comment_len))
                .ok_or_else(|| "Truncated ZIP structure".to_string())?;

            let raw_name = String::from_utf8_lossy(name_bytes).into_owned();
            if raw_name.ends_with('/') || raw_name.ends_with('\\') {
                continue;
            }
            let Ok(clean_name) = normalize_rel_path(&raw_name) else {
                continue;
            };
            if clean_name.is_empty() {
                continue;
            }
            let local_sig_end = local_offset.checked_add(4).ok_or_else(|| format!("Corrupt ZIP local header for `{clean_name}`"))?;
            if bytes.get(local_offset..local_sig_end) != Some(ZIP_MAGIC) {
                return Err(format!("Corrupt ZIP local header for `{clean_name}`"));
            }
            let local_name_len = u16_at(local_offset.checked_add(26).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let local_extra_len = u16_at(local_offset.checked_add(28).ok_or_else(|| "Truncated ZIP structure".to_string())?)? as usize;
            let data_start = local_offset
                .checked_add(30)
                .and_then(|v| v.checked_add(local_name_len))
                .and_then(|v| v.checked_add(local_extra_len))
                .ok_or_else(|| format!("Truncated ZIP payload for `{clean_name}`"))?;
            let data_end = data_start
                .checked_add(comp_size)
                .ok_or_else(|| format!("Truncated ZIP payload for `{clean_name}`"))?;
            let comp_data = bytes
                .get(data_start..data_end)
                .ok_or_else(|| format!("Truncated ZIP payload for `{clean_name}`"))?;

            if method == 0 && comp_size != uncomp_size {
                return Err(format!("Stored ZIP entry `{clean_name}` has mismatched sizes"));
            }
            let remaining = MAX_BUNDLE_BYTES.saturating_sub(total_uncompressed);
            if uncomp_size > remaining || (method == 0 && comp_size > remaining) {
                return Err("ZIP archive uncompressed size exceeds memory limit".to_string());
            }
            let limit = uncomp_size.saturating_add(64).min(remaining);
            let data = match method {
                0 => comp_data.to_vec(),
                8 => miniz_oxide::inflate::decompress_to_vec_with_limit(comp_data, limit)
                    .map_err(|_| format!("Failed to inflate ZIP entry `{clean_name}`"))?,
                other => return Err(format!("Unsupported ZIP compression method {other} on `{clean_name}`")),
            };
            total_uncompressed = total_uncompressed.saturating_add(data.len());
            if total_uncompressed > MAX_BUNDLE_BYTES {
                return Err("ZIP archive uncompressed size exceeds memory limit".to_string());
            }
            files.push((clean_name, data));
        }
        Self::from_memory_map(None, files)
    }

    pub fn from_disk(path: &Path) -> Result<Self, String> {
        if !path.exists() {
            return Err(format!("File or directory does not exist: `{}`", path.display()));
        }
        if path.is_dir() {
            let abs_dir = absolutize_path(path);
            let entry = find_entry_in_dir(&abs_dir)?;
            let root_dir = infer_manifest_package_root(&entry, &abs_dir);
            Ok(Bundle::Disk { root_dir, entry_file: entry })
        } else {
            let abs_entry = absolutize_path(path);
            let initial_root = abs_entry
                .parent()
                .map(Path::to_path_buf)
                .unwrap_or_else(|| PathBuf::from("."));
            let root_dir = infer_manifest_package_root(&abs_entry, &initial_root);
            Ok(Bundle::Disk { root_dir, entry_file: abs_entry })
        }
    }

    /// Finds the primary entry relative path inside a bundle (`.p2lrt`, `.model3.json`, or `.moc3`).
    pub fn primary_entry(&self) -> Result<(String, Vec<u8>), String> {
        match self {
            Bundle::Memory { manifest_path, files, lower_index } => {
                if let Some(m) = manifest_path {
                    if let Some(bytes) = self.read(m) {
                        return Ok((m.clone(), bytes));
                    }
                }
                let mut keys: Vec<&String> = files.keys().collect();
                keys.sort();
                // Prefer .model3.json (shortest path first), then .p2lrt, then .moc3.
                if let Some(k) = keys
                    .iter()
                    .filter(|k| k.to_ascii_lowercase().ends_with(".model3.json"))
                    .min_by_key(|k| (k.matches('/').count(), k.len()))
                {
                    return Ok(((*k).clone(), files[*k].clone()));
                }
                if let Some(k) = keys.iter().find(|k| k.to_ascii_lowercase().ends_with(".p2lrt")) {
                    return Ok(((*k).clone(), files[*k].clone()));
                }
                if let Some(k) = keys.iter().find(|k| k.to_ascii_lowercase().ends_with(".moc3")) {
                    return Ok(((*k).clone(), files[*k].clone()));
                }
                let _ = lower_index;
                Err("Bundle contains no .model3.json, .p2lrt or .moc3 file".to_string())
            }
            Bundle::Disk { root_dir, entry_file } => {
                let bytes = fs::read(entry_file)
                    .map_err(|e| format!("Failed to read `{}`: {e}", entry_file.display()))?;
                let rel = entry_file
                    .strip_prefix(root_dir)
                    .unwrap_or(entry_file.as_path())
                    .to_string_lossy()
                    .replace('\\', "/");
                Ok((rel, bytes))
            }
        }
    }

    pub fn read(&self, rel_path: &str) -> Option<Vec<u8>> {
        let norm = normalize_rel_path(rel_path).ok()?;
        match self {
            Bundle::Memory { files, lower_index, .. } => files
                .get(&norm)
                .or_else(|| lower_index.get(&norm.to_ascii_lowercase()).and_then(|k| files.get(k)))
                .cloned(),
            Bundle::Disk { root_dir, .. } => {
                if norm.is_empty() {
                    return None;
                }
                let canon_root = fs::canonicalize(root_dir).ok()?;
                let canon_full = fs::canonicalize(canon_root.join(&norm)).ok()?;
                if !canon_full.starts_with(&canon_root) {
                    return None;
                }
                fs::read(&canon_full).ok()
            }
        }
    }

    /// Lists all normalized relative file paths contained in this bundle (sorted deterministically).
    pub fn list_files(&self) -> Vec<String> {
        match self {
            Bundle::Memory { files, .. } => {
                let mut keys: Vec<String> = files.keys().cloned().collect();
                keys.sort();
                keys
            }
            Bundle::Disk { root_dir, .. } => scan_dir_rel_files(root_dir),
        }
    }

    /// Given a `.moc3` file on disk, looks for a sibling (or parent-directory) `.model3.json`
    /// manifest whose `FileReferences.Moc` points to this `.moc3`.
    pub fn find_manifest_for_moc(moc_path: &Path) -> Option<PathBuf> {
        let abs_moc = absolutize_path(moc_path);
        let moc_dir = abs_moc.parent()?;
        let moc_file_name = abs_moc.file_name()?.to_string_lossy().to_ascii_lowercase();
        let moc_stem = moc_file_name.strip_suffix(".moc3").unwrap_or(&moc_file_name);

        // Search the .moc3 directory first, then one parent level up (e.g. `moc/model.moc3` + `model.model3.json`).
        let mut search_dirs = vec![moc_dir.to_path_buf()];
        if let Some(parent) = moc_dir.parent() {
            if !parent.as_os_str().is_empty() && parent != moc_dir {
                search_dirs.push(parent.to_path_buf());
            }
        }

        let mut fallback: Option<PathBuf> = None;
        for (dir_rank, dir) in search_dirs.iter().enumerate() {
            let Ok(rd) = fs::read_dir(dir) else { continue };
            let mut manifests: Vec<PathBuf> = rd
                .flatten()
                .map(|e| e.path())
                .filter(|p| {
                    p.is_file()
                        && p.file_name()
                            .is_some_and(|n| n.to_string_lossy().to_ascii_lowercase().ends_with(".model3.json"))
                })
                .collect();
            manifests.sort();

            for cand in manifests {
                let Ok(bytes) = fs::read(&cand) else { continue };
                let Ok(json) = JsonValue::parse(&bytes) else { continue };
                let Some(moc_rel) = json.get("FileReferences").and_then(|f| f.str_field("Moc")) else {
                    continue;
                };
                if moc_rel.starts_with('/') || moc_rel.starts_with('\\') || moc_rel.contains(':') || moc_rel.contains('\0') {
                    continue;
                }
                let cand_dir = cand.parent().unwrap_or(dir);
                let resolved = absolutize_path(&cand_dir.join(moc_rel.replace('\\', "/")));
                if resolved == abs_moc {
                    let cand_stem_match = dir_rank == 0
                        && cand
                            .file_name()
                            .map(|n| n.to_string_lossy().to_ascii_lowercase())
                            .and_then(|s| s.strip_suffix(".model3.json").map(|st| st == moc_stem))
                            .unwrap_or(false);
                    if cand_stem_match {
                        return Some(cand);
                    }
                    if fallback.is_none() {
                        fallback = Some(cand);
                    }
                }
            }
            if fallback.is_some() {
                return fallback;
            }
        }
        fallback
    }
}

fn scan_dir_rel_files(root: &Path) -> Vec<String> {
    let mut out = Vec::new();
    let mut queue: VecDeque<(PathBuf, usize)> = VecDeque::new();
    queue.push_back((root.to_path_buf(), 0));
    let mut scanned = 0usize;

    while let Some((current, depth)) = queue.pop_front() {
        let Ok(rd) = fs::read_dir(&current) else { continue };
        let mut subdirs = Vec::new();
        for entry in rd.flatten() {
            if scanned >= MAX_DIR_SCAN_ENTRIES {
                break;
            }
            scanned += 1;
            let path = entry.path();
            let Some(name_os) = path.file_name() else { continue };
            let name = name_os.to_string_lossy();
            if name.starts_with('.') || name == "__MACOSX" || name == "node_modules" {
                continue;
            }
            let Ok(ft) = entry.file_type() else { continue };
            if ft.is_file() || (ft.is_symlink() && path.is_file()) {
                if let Ok(rel) = path.strip_prefix(root) {
                    let rel_str = rel.to_string_lossy().replace('\\', "/");
                    if !rel_str.is_empty() {
                        out.push(rel_str);
                    }
                }
            } else if depth < MAX_DIR_SCAN_DEPTH && ft.is_dir() {
                subdirs.push(path);
            }
        }
        subdirs.sort();
        for sub in subdirs {
            queue.push_back((sub, depth + 1));
        }
        if scanned >= MAX_DIR_SCAN_ENTRIES {
            break;
        }
    }
    out.sort();
    out
}

fn absolutize_path(path: &Path) -> PathBuf {
    fs::canonicalize(path).unwrap_or_else(|_| {
        if path.is_absolute() {
            path.to_path_buf()
        } else {
            std::env::current_dir().map_or_else(|_| path.to_path_buf(), |cwd| cwd.join(path))
        }
    })
}

/// Computes how many parent directory levels (`..`) a relative asset path ascends above its starting base directory.
fn required_parent_ascent(raw: &str) -> usize {
    let mut depth: isize = 0;
    let mut min_depth: isize = 0;
    let normalized = raw.replace('\\', "/");
    for seg in normalized.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                depth -= 1;
                if depth < min_depth {
                    min_depth = depth;
                }
            }
            _ => depth += 1,
        }
    }
    (-min_depth).max(0) as usize
}

/// If `entry_file` is a `.model3.json` stored inside a subfolder (such as `runtime/foo.model3.json`) that
/// references sibling assets via `../textures/...` or `../motions/...`, widens `initial_root` upward by the
/// minimum ancestor depth required to keep all `FileReferences` inside `root_dir` (capped at `MAX_PARENT_ASCENT`).
fn infer_manifest_package_root(entry_file: &Path, initial_root: &Path) -> PathBuf {
    let is_manifest = entry_file
        .file_name()
        .is_some_and(|n| n.to_string_lossy().to_ascii_lowercase().ends_with(".model3.json"));
    if !is_manifest {
        return initial_root.to_path_buf();
    }
    let Ok(bytes) = fs::read(entry_file) else {
        return initial_root.to_path_buf();
    };
    let Ok(json) = JsonValue::parse(&bytes) else {
        return initial_root.to_path_buf();
    };
    let Some(refs) = json.get("FileReferences") else {
        return initial_root.to_path_buf();
    };

    let mut max_ascent_from_entry = 0usize;
    let mut observe = |rel: &str| {
        if rel.starts_with('/') || rel.starts_with('\\') || rel.contains(':') || rel.contains('\0') {
            return;
        }
        max_ascent_from_entry = max_ascent_from_entry.max(required_parent_ascent(rel));
    };

    for field in ["Moc", "DisplayInfo", "Physics", "Pose", "UserData"] {
        if let Some(rel) = refs.str_field(field) {
            observe(rel);
        }
    }
    if let Some(arr) = refs.get("Textures").and_then(JsonValue::as_array) {
        for item in arr {
            if let Some(rel) = item.as_str() {
                observe(rel);
            }
        }
    }
    if let Some(arr) = refs.get("Expressions").and_then(JsonValue::as_array) {
        for item in arr {
            if let Some(rel) = item.str_field("File") {
                observe(rel);
            }
        }
    }
    if let Some(obj) = refs.get("Motions").and_then(JsonValue::as_object) {
        for (_, group_val) in obj {
            if let Some(arr) = group_val.as_array() {
                for item in arr {
                    if let Some(rel) = item.str_field("File") {
                        observe(rel);
                    }
                }
            }
        }
    }

    let entry_dir = entry_file.parent().unwrap_or(initial_root);
    let already_above = entry_dir
        .strip_prefix(initial_root)
        .ok()
        .map_or(0, |rel| rel.components().count());
    let extra_up = max_ascent_from_entry.saturating_sub(already_above).min(MAX_PARENT_ASCENT);
    let mut root = initial_root.to_path_buf();
    for _ in 0..extra_up {
        if let Some(parent) = root.parent() {
            if !parent.as_os_str().is_empty() && !is_disallowed_package_root(parent) {
                root = parent.to_path_buf();
            }
        }
    }
    root
}

/// Refuses to widen a model root into filesystem roots, user home directories, or shared inbox folders.
fn is_disallowed_package_root(dir: &Path) -> bool {
    if dir.parent().is_none() {
        return true;
    }
    if let Some(name) = dir.file_name().and_then(|n| n.to_str()) {
        let lower = name.to_ascii_lowercase();
        if matches!(lower.as_str(), "downloads" | "desktop" | "documents" | "users" | "home" | "tmp" | "temp") {
            return true;
        }
    }
    let canon_dir = fs::canonicalize(dir).unwrap_or_else(|_| dir.to_path_buf());
    for var in ["HOME", "USERPROFILE"] {
        if let Some(home) = std::env::var_os(var) {
            let canon_home = fs::canonicalize(Path::new(&home)).unwrap_or_else(|_| PathBuf::from(&home));
            if canon_dir == canon_home {
                return true;
            }
        }
    }
    false
}

fn find_entry_in_dir(dir: &Path) -> Result<PathBuf, String> {
    let mut queue: VecDeque<(PathBuf, usize)> = VecDeque::new();
    queue.push_back((dir.to_path_buf(), 0));
    let mut scanned = 0usize;
    let mut candidates: Vec<(usize, String, PathBuf)> = Vec::new();

    while let Some((current, depth)) = queue.pop_front() {
        let entries = if depth == 0 {
            fs::read_dir(&current).map_err(|e| format!("Failed to list `{}`: {e}", current.display()))?
        } else {
            let Ok(rd) = fs::read_dir(&current) else { continue };
            rd
        };
        let mut subdirs = Vec::new();
        for entry in entries.flatten() {
            if scanned >= MAX_DIR_SCAN_ENTRIES {
                break;
            }
            scanned += 1;
            let path = entry.path();
            let Some(name_os) = path.file_name() else { continue };
            let name = name_os.to_string_lossy();
            if name.starts_with('.') || name == "__MACOSX" || name == "node_modules" {
                continue;
            }
            if path.is_file() {
                let lower = name.to_ascii_lowercase();
                if lower.ends_with(".model3.json") || lower.ends_with(".p2lrt") || lower.ends_with(".moc3") {
                    let rel = path
                        .strip_prefix(dir)
                        .unwrap_or(&path)
                        .to_string_lossy()
                        .replace('\\', "/");
                    candidates.push((depth, rel, path));
                }
            } else if depth < MAX_DIR_SCAN_DEPTH && path.is_dir() {
                subdirs.push(path);
            }
        }
        subdirs.sort();
        for sub in subdirs {
            queue.push_back((sub, depth + 1));
        }
        if scanned >= MAX_DIR_SCAN_ENTRIES {
            break;
        }
    }

    for suffix in [".model3.json", ".p2lrt", ".moc3"] {
        if let Some((_, _, best)) = candidates
            .iter()
            .filter(|(_, rel, _)| rel.to_ascii_lowercase().ends_with(suffix))
            .min_by(|(d1, r1, _), (d2, r2, _)| (d1, r1.len(), r1).cmp(&(d2, r2.len(), r2)))
        {
            return Ok(best.clone());
        }
    }
    Err(format!("No .model3.json, .p2lrt or .moc3 file found in `{}`", dir.display()))
}
