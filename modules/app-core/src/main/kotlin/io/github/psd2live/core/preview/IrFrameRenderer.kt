/** IR FrameRenderer combining CPU geometry evaluation, pendulum physics, and software rasterization. */
package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.format.compile.FrameRenderer
import io.github.psd2live.format.compile.FrameSession
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.compile.PlacedRaster
import io.github.psd2live.format.compile.RasterImage
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.compile.render.IrColors
import io.github.psd2live.format.compile.render.SoftwareRasterizer

/**
 * Renders the IR for raster exports: geometry from the engine's CPU evaluator, colors from the IR, pixels
 * from the software rasterizer (texture-alpha masks, multiply and screen colors, every color and alpha blend mode,
 * isolated parts as layers), and the editor's pendulum physics stepped between frames.
 */
object IrFrameRenderer : FrameRenderer {
	override fun open(ir: RigIR, physics: Boolean): FrameSession {
		val rasterizer = SoftwareRasterizer(ir, AtlasPagePng::pixelsOf)
		val colors = IrColors(ir)
		val geometry = IrGeometryEvaluator.open(ir)
		val engine = if (!physics || ir.physics.groups.isEmpty()) null else PhysicsEngine(
			ir.physics.groups.map { group -> RigPhysicsEdit(group.id, group.name,
				group.inputs.map { PhysicsInput(it.parameter, it.weight, type(it.source), it.reflect) },
				group.outputs.map { PhysicsOutput(it.parameter, it.vertex, it.scale, it.weight, type(it.source), it.reflect) },
				group.segments.map { PhysicsSegment(it.length, it.mobility, it.delay, it.acceleration) },
				group.normalization.let { PhysicsNormalization(it.positionMin, it.positionDefault, it.positionMax, it.angleMin, it.angleDefault, it.angleMax) }) },
			ir.parameters.associate { it.id to PhysicsEngine.Range(it.min, it.max, it.default) }, ir.physics.fps?.takeIf { it > 0f })
		return object : FrameSession {
			override val simulatesPhysics: Boolean = engine != null

			override fun render(parameters: Map<String, Float>, deltaSeconds: Float, frame: FrameSpec, meshes: Set<String>?): RasterImage {
				val values = parameters + engine?.step(parameters, deltaSeconds).orEmpty()
				return rasterizer.render(geometry.evaluate(values), colors.at(values), frame, meshes, colors.parts(values))
			}

			// The pose is evaluated once; each mesh is drawn over its own reach, in parallel.
			override fun renderEach(parameters: Map<String, Float>, frame: FrameSpec, meshes: List<String>): List<PlacedRaster?> {
				val values = parameters + engine?.step(parameters, 0f).orEmpty()
				return rasterizer.renderMeshes(geometry.evaluate(values), colors.at(values), frame, meshes, colors.parts(values))
			}

			// Physics and geometry step in frame order; the frames are then drawn in parallel.
			override fun renderSequence(frames: List<Pair<Map<String, Float>, Float>>, frame: FrameSpec): List<RasterImage> {
				val values = frames.map { (parameters, delta) -> parameters + engine?.step(parameters, delta).orEmpty() }
				return rasterizer.renderFrames(values.map { geometry.evaluate(it) to colors.at(it) }, frame, values.map(colors::parts))
			}

			override fun close() = geometry.close()
		}
	}

	private fun type(source: PhysicsSource) = when (source) {
		PhysicsSource.X -> PhysicsSourceType.X
		PhysicsSource.Y -> PhysicsSourceType.Y
		PhysicsSource.ANGLE -> PhysicsSourceType.ANGLE
	}
}
