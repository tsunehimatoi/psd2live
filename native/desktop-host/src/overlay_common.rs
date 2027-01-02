//! Shared validation, scratch-slice, and stencil-LRU helpers for native GPU overlay renderers.

use crate::overlay::{lower_overlay_commands, OverlayOp, OverlayScratch};
use std::collections::HashMap;

pub(crate) const MAX_CACHED_STENCILS: usize = 8;

#[cfg(any(target_os = "windows", target_os = "macos", target_os = "ios"))]
pub(crate) const PROGRAM_SOLID: u8 = 0;
#[cfg(any(target_os = "windows", target_os = "macos", target_os = "ios"))]
pub(crate) const PROGRAM_LINE: u8 = 1;
#[cfg(any(target_os = "windows", target_os = "macos", target_os = "ios"))]
pub(crate) const PROGRAM_POINT: u8 = 2;

#[inline]
pub(crate) fn once_flag(once_stencil: bool) -> f32 {
    if once_stencil {
        1.0
    } else {
        0.0
    }
}

#[inline]
fn valid_draw_target(handle: u64, cap_w: u32, cap_h: u32, log_w: u32, log_h: u32) -> bool {
    handle != 0
        && cap_w != 0
        && cap_h != 0
        && log_w != 0
        && log_h != 0
        && log_w <= cap_w
        && log_h <= cap_h
}

/// Validates target bounds and lowers `commands` into `ops`.
/// Returns `Some(result)` when the caller should return early, or `None` to proceed with drawing.
#[inline]
#[allow(clippy::too_many_arguments)]
pub(crate) fn validate_and_lower(
    handle: u64,
    cap_w: u32,
    cap_h: u32,
    log_w: u32,
    log_h: u32,
    commands: &[u32],
    scratch: &mut OverlayScratch,
    ops: &mut Vec<OverlayOp>,
) -> Option<bool> {
    if !valid_draw_target(handle, cap_w, cap_h, log_w, log_h) {
        return Some(false);
    }
    if !lower_overlay_commands(commands, scratch, ops) {
        return Some(false);
    }
    if ops.is_empty() {
        return Some(true);
    }
    None
}

/// Evicts and returns the least-recently-used cached stencil entry when at capacity.
#[inline]
pub(crate) fn lru_evict_if_full<V, F: Fn(&V) -> u64>(
    cache: &mut HashMap<(u32, u32), V>,
    last_used: F,
) -> Option<V> {
    if cache.len() < MAX_CACHED_STENCILS {
        return None;
    }
    let key = *cache.iter().min_by_key(|(_, v)| last_used(v))?.0;
    cache.remove(&key)
}

#[inline]
pub(crate) fn floats_as_bytes(floats: &[f32], offset: usize, count: usize) -> &[u8] {
    let slice = &floats[offset..offset + count];
    unsafe { std::slice::from_raw_parts(slice.as_ptr() as *const u8, std::mem::size_of_val(slice)) }
}

#[inline]
pub(crate) fn indices_as_bytes(indices: &[u32], offset: usize, count: usize) -> &[u8] {
    let slice = &indices[offset..offset + count];
    unsafe { std::slice::from_raw_parts(slice.as_ptr() as *const u8, std::mem::size_of_val(slice)) }
}
