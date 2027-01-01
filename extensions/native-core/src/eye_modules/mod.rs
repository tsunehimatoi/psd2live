//! Native eye modifier handlers (wide, smile, emotion, aftershock, gaze-lid, and brow-lid coupling).
//! Computes residual geometry, opacity channels, blend shapes, and physics bindings against RigIR object caches.

mod aftershock;
mod brow_lid_coupling;
mod context;
mod emotion;
mod gaze_lid;
mod smile;
mod wide;

pub use aftershock::handle_eye_aftershock;
pub use brow_lid_coupling::handle_brow_lid_coupling;
pub use emotion::handle_eye_emotion;
pub use gaze_lid::handle_eye_gaze_lid;
pub use smile::handle_eye_smile;
pub use wide::handle_eye_wide;
