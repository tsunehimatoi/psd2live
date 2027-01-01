//! Native brow rigging handlers for shape, spring physics, and blink-coupled deformation.
//! Coordinates shared brow resolution helpers with shape, spring, and blink submodules.

mod resolve;
mod shape;
mod spring_blink;

pub use shape::handle_brow_shape;
pub use spring_blink::{handle_brow_blink, handle_brow_spring};
