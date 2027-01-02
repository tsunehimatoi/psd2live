/**
 * Checks that every canvas painter clips by the same masks as the runtime, whichever evaluator posed the rig.
 */
package io.github.psd2live.render

import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.CubismRuntimeBundle
import io.github.psd2live.core.NativePreview
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.core.RigAnchors
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.sim.SimulatedFrame
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.SkiaRigPainter
import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.toRenderSnapshot
import io.github.psd2live.ui.views.DrawnGeometryMemo
import io.github.psd2live.ui.views.SimulationGhostMemo
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A red body over the whole canvas, masked by a green mesh on its left half. The mask covers that half while it is in
 * effect, hidden or not, and nothing once its key range, its deformer's or its part's leaves the pose out.
 */
class CanvasMaskEffectTest {
	private val parameter = ParameterId("T")
	private val maskId = DrawableId("mask")
	private val side = 16
	private val viewport = CanvasViewport(1.0, 0.0, 0.0, side.toFloat(), side.toFloat())

	/** [form] keyed only on the upper half of the parameter, so out of range at its default. */
	private fun <F> aboveDefault(form: F) = KeyformGrid(listOf(KeyformAxis(parameter, floatArrayOf(0.5f, 1f))),
		listOf(KeyformCell(intArrayOf(0), form), KeyformCell(intArrayOf(1), form)))

	private fun quad(x1: Float) = DrawableMesh(floatArrayOf(0f, 0f, x1, 0f, 0f, 16f, x1, 16f),
		floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), intArrayOf(0, 1, 2, 1, 3, 2))

	private class Case(val name: String, val covers: Boolean, val change: PuppetModel.() -> PuppetModel)

	private fun PuppetModel.mask(change: Drawable.() -> Drawable) = copy(drawables = drawables.map { if (it.id == maskId) it.change() else it })
	private fun PuppetModel.maskPart(change: Part.() -> Part) = copy(parts = parts.map { if (it.id.raw == "holder") it.change() else it })

	private val cases = listOf(
		Case("shown", true) { this },
		Case("transparent", true) { mask { copy(opacity = 0f) } },
		Case("hidden", true) { mask { copy(isVisible = false) } },
		Case("in a hidden part", true) { maskPart { copy(isVisible = false) } },
		Case("outside its keys", false) { mask { copy(geometryGrid = aboveDefault(MeshDeltaForm(FloatArray(8)))) } },
		Case("hidden and outside its keys", false) { mask { copy(isVisible = false, geometryGrid = aboveDefault(MeshDeltaForm(FloatArray(8)))) } },
		Case("outside its deformer's keys", false) {
			copy(deformers = listOf(Deformer.Rotation(DeformerId("D"), "D", null, null, 0f, aboveDefault(RotationPivotForm(0f, 0f, 0f, 1f)))))
				.mask { copy(parentDeformerId = DeformerId("D")) }
		},
		Case("outside its part's keys", false) { maskPart { outOfRange() } },
		Case("hidden and outside its part's keys", false) { mask { copy(isVisible = false) }.maskPart { outOfRange() } },
		Case("under a disabled bone", false) {
			copy(bones = listOf(Bone(BoneId("B"), "B", length = 4f, isEnabled = false))).mask { copy(parentDeformerId = DeformerId("B")) }
		},
	)

	private fun Part.outOfRange() = copy(channelGrids = ChannelGrids(mapOf(FormChannel.OPACITY to aboveDefault<ChannelValue>(ChannelValue.Scalar(1f)))))

	private fun model(case: Case, grouped: Boolean, inverted: Boolean): RigPreviewModel {
		val masks = listOf(maskId)
		val mask = Drawable(maskId, "Mask", null, BlendMode.Normal, emptyList(), quad(8f), null, drawOrder = 400f, texturePage = 1)
		val body = Drawable(DrawableId("body"), "Body", null, BlendMode.Normal, if (grouped) emptyList() else masks, quad(16f), null,
			drawOrder = 600f, texturePage = 0, invertMask = inverted && !grouped)
		val bodyPart = Part(PartId("bodies"), "Bodies", listOf(OrgChild.Drawable(body.id)), drawOrder = 600,
			groupMode = if (grouped) PartGroupMode.Isolated else PartGroupMode.PassThrough,
			composite = if (grouped) PartComposite(maskedBy = masks, invertMask = inverted) else PartComposite())
		val puppet = case.change(PuppetModel(listOf(Parameter(parameter, "T", 0f, 1f, 0f)),
			listOf(Part(PartId("holder"), "Holder", listOf(OrgChild.Drawable(mask.id))), bodyPart), emptyList(), listOf(mask, body),
			listOf(OrgChild.Part(PartId("holder")), OrgChild.Part(bodyPart.id)), null, canvasWidth = 16f, canvasHeight = 16f)).withDerivedRenderRoot()
		val pages = listOf(0xffff0000, 0xff00ff00).map { argb ->
			BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).apply { for (y in 0 until 4) for (x in 0 until 4) setRGB(x, y, argb.toInt()) }
		}
		val bounds = Bounds(0f, 0f, 16f, 16f)
		val analysis = PipelineAnalysis(WorkspaceSourceArt(16, 16, emptyList(), emptyList()), emptyList(),
			RigAnchors(bounds, bounds, bounds, 8f, 8f, 8f, 12f, 12f, 14f), emptyList(), pages.first())
		return RigPreviewModel(analysis, PackedAtlas(pages.map { AtlasPage(it) }, emptyMap()),
			BuiltRig(puppet, emptyMap(), emptyMap(), emptyMap(), 8f, 8f, 8f, 8f, emptyList()), PipelineConfig(),
			CubismRuntimeBundle.deferred { error("This fixture draws directly from its atlas") })
	}

	/** Whether the body shows at a pixel over the mask and at one beside it. */
	private fun shown(argb: (Int, Int) -> Int): Pair<Boolean, Boolean> {
		fun red(x: Int) = argb(x, 8).let { it ushr 24 > 200 && it shr 16 and 0xff > 200 && it shr 8 and 0xff < 50 }
		return red(4) to red(12)
	}

	private fun Bitmap.shown() = shown(::getColor)

	private fun java2d(model: RigPreviewModel, geometry: RigDeformedGeometry): Pair<Boolean, Boolean> {
		val image = BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB)
		val g = image.createGraphics()
		try { RigCanvasSupport.paintPuppet(g, model.rig.puppet, model.atlas.pages.map { it.image }, geometry, viewport) } finally { g.dispose() }
		return shown(image::getRGB)
	}

	private fun skia(model: RigPreviewModel, geometry: RigDeformedGeometry): Pair<Boolean, Boolean> =
		SkiaRigPainter(model.atlas, mipmaps = false).use { painter ->
			Surface.makeRasterN32Premul(side, side).use { surface ->
				painter.paint(surface.canvas, model, geometry, viewport)
				surface.makeImageSnapshot().use { Bitmap.makeFromImage(it).use { bitmap -> bitmap.shown() } }
			}
		}

	private fun native(renderer: NativeCanvasRenderer, view: String, model: RigPreviewModel, geometry: RigDeformedGeometry): Pair<Boolean, Boolean> {
		val plan = ArtworkDrawList.buildPlan(model, geometry, ArtworkOptions())
		return renderer.render(view, CanvasScene(side, side, viewport, model.toRenderSnapshot(), geometry, plan.draws, nodes = plan.nodes))
			.use { it.shown() }
	}

	private fun requireRuntime(): P2lRuntime {
		val runtime = P2lRuntime.load()?.takeIf { it.gpuSupported }
		if (runtime == null) {
			check(System.getenv("PSD2LIVE_NATIVE_REQUIRED") != "1") { "Native p2l_runtime is required" }
			assumeTrue(false, "Native p2l_runtime unavailable")
		}
		return checkNotNull(runtime)
	}

	private fun forEachModel(check: (String, RigPreviewModel, Pair<Boolean, Boolean>) -> Unit) {
		for (case in cases) for (grouped in listOf(false, true)) for (inverted in listOf(false, true)) {
			val expected = if (inverted) !case.covers to true else case.covers to false
			check("mask ${case.name}, grouped: $grouped, inverted: $inverted", model(case, grouped, inverted), expected)
		}
	}

	@Test fun softwarePaintersClipByTheMasksInEffect() = forEachModel { what, model, expected ->
		val geometry = RigCanvasSupport.evaluateExact(model)
		assertEquals(expected, java2d(model, geometry), "Java2D, $what")
		assertEquals(expected, skia(model, geometry), "Skia, $what")
	}

	@Test fun everyPainterClipsTheSameWithTheRuntimesPose() {
		requireRuntime().createSoftwareGpu().use { gpu ->
			NativeCanvasRenderer(gpu, mipmaps = false).use { renderer ->
				forEachModel { what, model, expected ->
					val posed = runtimePose(model, what)
					assertEquals(expected, java2d(model, posed), "Java2D, $what")
					assertEquals(expected, skia(model, posed), "Skia, $what")
					assertEquals(expected, native(renderer, what, model, posed), "GPU, $what")
					val exact = RigCanvasSupport.evaluateExact(model)
					assertEquals(expected, native(renderer, "$what, engine", model, exact), "GPU with the engine's pose, $what")
				}
			}
		}
	}

	@Test fun showingWithoutMasksFollowsTheSelectionAndReachesTheGroupsAroundIt() {
		for (case in listOf(cases.first(), cases.first { !it.covers })) for (grouped in listOf(false, true)) for (inverted in listOf(false, true)) {
			val model = model(case, grouped, inverted)
			val geometry = RigCanvasSupport.evaluateExact(model)
			val masked = if (inverted) !case.covers to true else case.covers to false
			for ((selection, whole) in listOf(null to true, setOf("body") to true, setOf("mask") to false)) {
				val what = "mask ${case.name}, grouped: $grouped, inverted: $inverted, selected: $selection"
				val expected = if (whole) true to true else masked
				val plan = ArtworkDrawList.buildPlan(model, geometry, ArtworkOptions(showUnmasked = true, highlightedLayerIds = selection))
				val body = plan.draws.firstOrNull { it.drawableId.raw == "body" }
				val group = plan.nodes.filterIsInstance<ArtworkNode.Group>().singleOrNull()
				if (whole) {
					assertEquals(emptyList(), assertNotNull(body, what).maskIds, what)
					if (grouped) assertEquals(emptyList(), assertNotNull(group, what).maskIds, what)
				}
				val shown = SkiaRigPainter(model.atlas, mipmaps = false).use { painter ->
					Surface.makeRasterN32Premul(side, side).use { surface ->
						painter.paint(surface.canvas, model, geometry, viewport, highlightedLayerIds = selection, showUnmasked = true)
						surface.makeImageSnapshot().use { Bitmap.makeFromImage(it).use { bitmap -> bitmap.shown() } }
					}
				}
				assertEquals(expected, shown, what)
			}
		}
	}

	/** The pose the native runtime gives [model]. */
	private fun runtimePose(model: RigPreviewModel, what: String): RigDeformedGeometry {
		NativePreview.evaluate(model, emptyMap())
		NativePreview.awaitIdle()
		return assertNotNull(NativePreview.evaluate(model, emptyMap(), allowSchedule = false), what)
	}

	@Test fun aSimulatedMaskClipsWhereTheSimulationPutsIt() {
		requireRuntime()
		for (hidden in listOf(false, true)) {
			val model = model(Case("simulated", true) { mask { copy(isVisible = !hidden) } }, grouped = false, inverted = false)
			// The engine's world space has y up; the mask moves from the left half to the right one.
			val moved = SimulatedFrame("sim", mapOf(maskId to floatArrayOf(8f, 0f, 16f, 0f, 8f, -16f, 16f, -16f)), 1)
			for ((by, pose) in listOf("engine" to RigCanvasSupport.evaluateExact(model), "runtime" to runtimePose(model, "hidden: $hidden"))) {
				val drawn = DrawnGeometryMemo().geometry(model, pose, emptyMap(), moved)
				assertEquals(false to true, skia(model, drawn), "drawn by $by, hidden: $hidden")
				assertEquals(false to true, skia(model, SimulationGhostMemo().geometry(pose, moved)), "ghost by $by, hidden: $hidden")
			}
		}
	}

	/** A mask without triangles or without its atlas page covers nothing, as one out of effect. */
	@Test fun masksWithNothingToDrawCoverNothing() {
		val noTriangles = Case("without triangles", false) { mask { copy(mesh = mesh!!.let { DrawableMesh(it.positions, it.uvs, IntArray(0)) }) } }
		val noPage = Case("without its page", false) { mask { copy(texturePage = 7) } }
		requireRuntime().createSoftwareGpu().use { gpu ->
			NativeCanvasRenderer(gpu, mipmaps = false).use { renderer ->
				for (case in listOf(noTriangles, noPage)) for (hidden in listOf(false, true)) for (grouped in listOf(false, true)) for (inverted in listOf(false, true)) {
					val model = model(Case(case.name, false) { case.change(this).mask { copy(isVisible = !hidden) } }, grouped, inverted)
					val geometry = RigCanvasSupport.evaluateExact(model)
					val what = "mask ${case.name}, hidden: $hidden, grouped: $grouped, inverted: $inverted"
					val expected = inverted to inverted
					assertEquals(expected, java2d(model, geometry), "Java2D, $what")
					assertEquals(expected, skia(model, geometry), "Skia, $what")
					assertEquals(expected, native(renderer, what, model, geometry), "GPU, $what")
				}
			}
		}
	}

	/** The export drops guide parts from every list of masks, so artwork they alone mask is whole there and here. */
	@Test fun masksInGuidePartsDoNotClip() {
		requireRuntime()
		for (nested in listOf(false, true)) for (hidden in listOf(false, true)) for (grouped in listOf(false, true)) for (inverted in listOf(false, true)) {
			val model = model(Case("in a guide part", false) {
				val guide = maskPart { if (nested) this else copy(isSketch = true) }.mask { copy(isVisible = !hidden) }
				if (!nested) guide else guide.copy(
					parts = guide.parts + Part(PartId("guide"), "Guide", listOf(OrgChild.Part(PartId("holder"))), isSketch = true),
					rootChildren = guide.rootChildren.map { if (it == OrgChild.Part(PartId("holder"))) OrgChild.Part(PartId("guide")) else it },
				)
			}, grouped, inverted)
			val what = "nested: $nested, hidden: $hidden, grouped: $grouped, inverted: $inverted"
			for (pose in listOf(RigCanvasSupport.evaluateExact(model), runtimePose(model, what))) {
				assertEquals(true to true, java2d(model, pose), "Java2D, $what")
				assertEquals(true to true, skia(model, pose), "Skia, $what")
			}
		}
	}

	/** Editing reuses the last geometry and poses only what changed, so a mask that changes has to come along. */
	@Test fun aMaskFollowsEditsOfTheModel() {
		fun PuppetModel.padded() = copy(drawables = drawables + (1..4).map {
			Drawable(DrawableId("pad$it"), "Pad", null, BlendMode.Normal, emptyList(), quad(0f), null, texturePage = 1, drawOrder = 100f)
		}).let { it.copy(rootChildren = it.rootChildren + (1..4).map { i -> OrgChild.Drawable(DrawableId("pad$i")) }) }.withDerivedRenderRoot()
		val base = model(Case("hidden", true) { mask { copy(isVisible = false) }.padded() }, grouped = false, inverted = false)
		fun RigPreviewModel.edited(change: PuppetModel.() -> PuppetModel) = copy(rig = rig.copy(puppet = rig.puppet.change().withDerivedRenderRoot()))
		fun check(what: String, model: RigPreviewModel, expected: Pair<Boolean, Boolean>) =
			assertEquals(expected, java2d(model, RigCanvasSupport.evaluate(model, transient = true)), what)

		check("a hidden mask", base, true to false)
		val unmasked = base.edited { copy(drawables = drawables.map { if (it.id.raw == "body") it.copy(maskedBy = emptyList()) else it }) }
		check("its mask removed", unmasked, true to true)
		check("masked again", unmasked.edited { copy(drawables = drawables.map { if (it.id.raw == "body") it.copy(maskedBy = listOf(maskId)) else it }) }, true to false)
		check("the mask widened", base.edited { mask { copy(mesh = quad(16f)) } }, true to true)
		check("the mask out of its keys", base.edited { mask { copy(geometryGrid = aboveDefault(MeshDeltaForm(FloatArray(8)))) } }, false to false)
		check("the mask shown", base.edited { mask { copy(isVisible = true) } }, true to false)
	}
}
