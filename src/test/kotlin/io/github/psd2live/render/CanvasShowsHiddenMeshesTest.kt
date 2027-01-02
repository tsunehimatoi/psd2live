/**
 * Checks that every canvas painter shows a mesh its model hides once the canvas asks for it, whichever evaluator posed the rig.
 */
package io.github.psd2live.render

import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.CubismRuntimeBundle
import io.github.psd2live.core.NativePreview
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.RigAnchors
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigHitAreas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.SkiaRigPainter
import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.toRenderSnapshot
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Two red meshes on the left half of the canvas that always show, and a green one on the right half that the model hides. */
class CanvasShowsHiddenMeshesTest {
	private val side = 16
	private val viewport = CanvasViewport(1.0, 0.0, 0.0, side.toFloat(), side.toFloat())
	private val always = DrawableId("always")
	private val hidden = DrawableId("hidden")
	private val beside = DrawableId("beside")
	private val parameter = ParameterId("T")

	private fun model(ownFlag: Boolean, partVisible: Boolean, isolated: Boolean): RigPreviewModel {
		fun quad(id: DrawableId, x: Float, page: Int, visible: Boolean) = Drawable(id, id.raw, null, BlendMode.Normal, emptyList(),
			DrawableMesh(floatArrayOf(x, 0f, x + 8f, 0f, x, 16f, x + 8f, 16f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), intArrayOf(0, 1, 2, 1, 3, 2)),
			null, texturePage = page, isVisible = visible)
		val part = Part(PartId("part"), "Part", listOf(OrgChild.Drawable(hidden)), isVisible = partVisible,
			groupMode = if (isolated) PartGroupMode.Isolated else PartGroupMode.PassThrough)
		val puppet = PuppetModel(listOf(Parameter(parameter, "T", 0f, 1f, 0f)), listOf(part), emptyList(),
			listOf(quad(always, 0f, 0, true), quad(beside, 0f, 0, true), quad(hidden, 8f, 1, ownFlag)),
			listOf(OrgChild.Drawable(always), OrgChild.Drawable(beside), OrgChild.Part(part.id)), null, canvasWidth = 16f, canvasHeight = 16f).withDerivedRenderRoot()
		val pages = listOf(0xffff0000, 0xff00ff00).map { argb ->
			BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).apply { for (y in 0 until 4) for (x in 0 until 4) setRGB(x, y, argb.toInt()) }
		}
		val bounds = Bounds(0f, 0f, 16f, 16f)
		val analysis = PipelineAnalysis(WorkspaceSourceArt(16, 16, emptyList(), emptyList()), emptyList(),
			RigAnchors(bounds, bounds, bounds, 8f, 8f, 8f, 12f, 12f, 14f), emptyList(), pages.first())
		return RigPreviewModel(analysis, PackedAtlas(pages.map { AtlasPage(it) }, emptyMap()),
			BuiltRig(puppet, puppet.drawables.associate { it.id.raw to it.texturePage }, emptyMap(), puppet.drawables.associate { it.id.raw to it.id.raw }, 8f, 8f, 8f, 8f, emptyList()),
			PipelineConfig(), CubismRuntimeBundle.deferred { error("This fixture draws directly from its atlas") })
	}

	private fun forEachModel(check: (String, RigPreviewModel) -> Unit) {
		for (isolated in listOf(false, true)) {
			check("hidden itself, isolated: $isolated", model(ownFlag = false, partVisible = true, isolated))
			check("in a hidden part, isolated: $isolated", model(ownFlag = true, partVisible = false, isolated))
		}
	}

	/** Whether the left and the right half are drawn, each in the colour of its mesh. */
	private fun shown(argb: (Int, Int) -> Int): Pair<Boolean, Boolean> {
		fun solid(x: Int, shift: Int) = argb(x, 8).let { it ushr 24 > 200 && it shr shift and 0xff > 200 }
		return solid(4, 16) to solid(12, 8)
	}

	private fun java2d(model: RigPreviewModel, geometry: RigDeformedGeometry, options: ArtworkOptions): Pair<Boolean, Boolean> {
		val image = BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB)
		val g = image.createGraphics()
		try { RigCanvasSupport.paintTexturedRig(g, model, geometry, viewport, visibleLayerIds = options.visibleLayerIds) } finally { g.dispose() }
		return shown(image::getRGB)
	}

	private fun skia(model: RigPreviewModel, geometry: RigDeformedGeometry, options: ArtworkOptions): Pair<Boolean, Boolean> =
		SkiaRigPainter(model.atlas, mipmaps = false).use { painter ->
			Surface.makeRasterN32Premul(side, side).use { surface ->
				painter.paint(surface.canvas, model, geometry, viewport, visibleLayerIds = options.visibleLayerIds)
				surface.makeImageSnapshot().use { Bitmap.makeFromImage(it).use { bitmap -> shown(bitmap::getColor) } }
			}
		}

	private fun gpu(renderer: NativeCanvasRenderer, view: String, model: RigPreviewModel, geometry: RigDeformedGeometry, options: ArtworkOptions): Pair<Boolean, Boolean> {
		val plan = ArtworkDrawList.buildPlan(model, geometry, options)
		return renderer.render(view, CanvasScene(side, side, viewport, model.toRenderSnapshot(), geometry, plan.draws, nodes = plan.nodes))
			.use { shown(it::getColor) }
	}

	private fun requireRuntime(gpu: Boolean): P2lRuntime {
		val runtime = P2lRuntime.load()?.takeIf { !gpu || it.gpuSupported }
		if (runtime == null) {
			check(System.getenv("PSD2LIVE_NATIVE_REQUIRED") != "1") { "Native p2l_runtime is required" }
			assumeTrue(false, "Native p2l_runtime unavailable")
		}
		return checkNotNull(runtime)
	}

	/** [model] as the canvas poses it once the runtime has compiled it, which takes over from the engine. */
	private fun posedByTheRuntime(model: RigPreviewModel): RigDeformedGeometry {
		NativePreview.evaluate(model, emptyMap())
		NativePreview.awaitIdle()
		return assertNotNull(NativePreview.evaluate(model, emptyMap(), allowSchedule = false))
	}

	private val both = ArtworkOptions(visibleLayerIds = setOf("always", "hidden"))
	private val one = ArtworkOptions(visibleLayerIds = setOf("always"))

	@Test
	fun theCanvasShowsAMeshTheModelHides() {
		requireRuntime(gpu = false)
		forEachModel { name, model ->
			for ((evaluator, geometry) in mapOf("engine" to RigCanvasSupport.evaluateExact(model), "runtime" to posedByTheRuntime(model))) {
				assertEquals(true to true, java2d(model, geometry, both), "Java2D, $evaluator, $name")
				assertEquals(true to true, skia(model, geometry, both), "Skia, $evaluator, $name")
				assertEquals(true to false, java2d(model, geometry, one), "Java2D, $evaluator, not asked for, $name")
				assertEquals(true to false, skia(model, geometry, one), "Skia, $evaluator, not asked for, $name")
			}
		}
	}

	@Test
	fun theGpuCanvasShowsAMeshTheModelHides() {
		requireRuntime(gpu = true).createSoftwareGpu().use { device ->
			NativeCanvasRenderer(device, mipmaps = false).use { renderer ->
				forEachModel { name, model ->
					val geometry = posedByTheRuntime(model)
					assertEquals(true to true, gpu(renderer, "both $name", model, geometry, both), name)
					assertEquals(true to false, gpu(renderer, "one $name", model, geometry, one), "not asked for, $name")
				}
			}
		}
	}

	/** A copy has no layer a canvas could ask for, and a hit area is tested as the runtime does: both go by the model. */
	@Test
	fun whatTheModelHidesStaysOutWhereNoLayerAsksForIt() {
		requireRuntime(gpu = false)
		forEachModel { name, model ->
			val copy = model.copy(rig = model.rig.copy(layerIdByDrawableId = model.rig.layerIdByDrawableId - "hidden"))
			val area = RigHitArea("area", "Area", listOf("hidden"))
			for ((evaluator, geometry) in mapOf("engine" to RigCanvasSupport.evaluateExact(copy), "runtime" to posedByTheRuntime(copy))) {
				assertEquals(true to false, skia(copy, geometry, one), "$evaluator, $name")
				assertNull(RigHitAreas.areaAt(listOf(area), copy.rig.puppet, geometry, 12f, -8f), "hit, $evaluator, $name")
			}
			val shown = model(ownFlag = true, partVisible = true, isolated = false)
			assertEquals(area, RigHitAreas.areaAt(listOf(area), shown.rig.puppet, posedByTheRuntime(shown), 12f, -8f), "a mesh the model shows")
		}
	}

	/** While a mesh is dragged only what changed is posed again, on top of the last pose. */
	@Test
	fun editingAHiddenMeshKeepsItPosed() = forEachModel { name, model ->
		RigCanvasSupport.evaluate(model)
		val puppet = model.rig.puppet
		val moved = model.copy(rig = model.rig.copy(puppet = puppet.copy(drawables = puppet.drawables.map { drawable ->
			if (drawable.id != hidden) drawable else drawable.copy(mesh = drawable.mesh!!.let { mesh ->
				DrawableMesh(FloatArray(mesh.positions.size) { mesh.positions[it] + 1f }, mesh.uvs, mesh.indices)
			})
		})))
		val posed = RigCanvasSupport.evaluate(moved, transient = true)
		assertEquals(RigCanvasSupport.evaluateExact(moved).worldPositions[hidden]?.toList(), posed.worldPositions[hidden]?.toList(), name)
	}
}
