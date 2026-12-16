//! The PSD2Live runtime: plays `.p2lrt` rigs compiled by PSD2Live and, when compiled with the
//! `cubism-host` feature and supplied with a user-installed `Live2DCubismCore`, Cubism `.moc3` /
//! `.model3.json` models through the same unified C ABI.
//!
//! [`Rig::read`] loads a `.p2lrt` rig; [`Evaluator::evaluate`] deforms it at parameter values into
//! per-mesh vertices in canvas pixels. The C ABI in [`ffi`] wraps both formats uniformly.

pub mod advanced;
pub mod behavior;
pub mod clip;
pub mod container;
#[cfg(feature = "cubism-host")]
pub mod cubism;
pub mod eval;
pub mod expression;
pub mod ffi;
pub mod gl_shader;
pub mod gpu;
pub mod graph;
pub mod hit;
pub mod host;
pub mod mesh_collider;
pub mod physics;
pub mod png;
pub mod pose;
pub mod render;
pub mod rig;
pub mod sim;
pub mod surface;
pub mod warp;

pub use eval::{render_order, Evaluator, Pose, Transform};
pub use physics::Physics;
pub use rig::{Error, Rig};

#[cfg(test)]
mod tests;
#[cfg(test)]
mod format_tests;
#[cfg(test)]
mod advanced_tests;
