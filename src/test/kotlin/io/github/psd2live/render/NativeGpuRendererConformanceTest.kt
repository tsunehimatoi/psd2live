/**
 * End-to-end pixel-conformance tests for NativeCanvasRenderer and NativeP2lrtRenderer on p2l_runtime GpuEngine.
 */
package io.github.psd2live.render

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceShadowEdits
import io.github.psd2live.application.shadowPortrait
import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.eval.DeformedGeometry
import io.github.psd2live.rig.eval.PartRenderState
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.RenderDrawable
import io.github.psd2live.rig.model.RenderGroup
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.targets.runtime.P2lrt
import io.github.psd2live.ui.SkiaRigPainter
import io.github.psd2live.ui.build
import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.toRenderSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.Library
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.image.BufferedImage
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end pixel-conformance test suite driving [NativeCanvasRenderer] (`p2l_gpu_draw_canvas_scene`) and
 * [NativeP2lrtRenderer] (`p2l_gpu_draw_rig`) over real JDK 25 FFM against `p2l_runtime`'s unified `GpuEngine`
 * (the exact `LowOp` lowering shared by macOS Metal and Windows Direct3D 12).
 */
@org.junit.jupiter.api.Tag("integration")
class NativeGpuRendererConformanceTest {
	companion object {
		private val baseShadowModel: RigPreviewModel by lazy {
			runBlocking { WorkspacePreviewBuilder().build(shadowPortrait()) }
		}
		private val autoShadowedModel: RigPreviewModel by lazy {
			runBlocking {
				val builder = WorkspacePreviewBuilder()
				val doc = shadowPortrait()
				val shadowedDoc = WorkspaceShadowEdits.apply(
					WorkspaceDocumentOperation("shadow_auto_generate", buildJsonObject {}),
					doc,
					baseShadowModel,
				)
				builder.build(shadowedDoc)
			}
		}
	}
	private fun loadRuntimeOrSkip(): P2lRuntime {
		val requireNative = System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1"
		val runtime = P2lRuntime.load()
		if (runtime == null || !runtime.gpuSupported) {
			check(!requireNative) { "Native p2l_runtime with ABI 1.7 GPU support is required" }
			assumeTrue(false, "Native p2l_runtime ABI 1.7 unavailable; skipping conformance test")
		}
		return checkNotNull(runtime)
	}

	private fun solidPage(width: Int, height: Int, argb: Int): BufferedImage =
		BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
			for (y in 0 until height) for (x in 0 until width) setRGB(x, y, argb)
		}

	private fun gradientMaskPage(width: Int, height: Int): BufferedImage =
		BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
			val alphas = intArrayOf(0, 64, 128, 192, 255)
			for (y in 0 until height) {
				for (x in 0 until width) {
					val a = alphas[(x * alphas.size / width).coerceIn(0, alphas.lastIndex)]
					setRGB(x, y, (a shl 24) or 0x00FFFFFF)
				}
			}
		}

	private fun quadMesh(x0: Float, y0: Float, x1: Float, y1: Float): DrawableMesh = DrawableMesh(
		positions = floatArrayOf(x0, y0, x1, y0, x0, y1, x1, y1),
		uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
		indices = intArrayOf(0, 2, 1, 1, 2, 3),
	)

	private fun drawable(
		id: String,
		drawOrder: Float,
		page: Int,
		mesh: DrawableMesh,
		blendMode: BlendMode = BlendMode.Normal,
		alphaBlendMode: AlphaBlendMode = AlphaBlendMode.Over,
		maskedBy: List<DrawableId> = emptyList(),
		invertMask: Boolean = false,
		opacity: Float = 1f,
	): Drawable = Drawable(
		id = DrawableId(id),
		name = id,
		parentDeformerId = null,
		blendMode = blendMode,
		alphaBlendMode = alphaBlendMode,
		maskedBy = maskedBy,
		invertMask = invertMask,
		mesh = mesh,
		geometryGrid = null,
		drawOrder = drawOrder,
		opacity = opacity,
		texturePage = page,
	)

	private fun renderSkia(
		model: RigPreviewModel,
		geometry: RigDeformedGeometry,
		viewport: CanvasViewport,
		width: Int,
		height: Int,
		mipmaps: Boolean,
		options: ArtworkOptions = ArtworkOptions(),
	): Bitmap {
		val bitmap = Bitmap()
		bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
		Canvas(bitmap).use { canvas ->
			canvas.clear(0)
			SkiaRigPainter(model.atlas, mipmaps = mipmaps).use { painter ->
				painter.paint(
					canvas = canvas,
					model = model,
					geometry = geometry,
					viewport = viewport,
					draws = ArtworkDrawList.build(model, geometry, options),
					drawOrderOverrides = options.drawOrderOverrides,
				)
			}
		}
		bitmap.setImmutable()
		return bitmap
	}

	private fun assertBitmapsMatch(
		label: String,
		expected: Bitmap,
		actual: Bitmap,
		maxChannelDelta: Int = 3,
		maxOutlierFraction: Double = 0.0,
	) {
		assertEquals(expected.width, actual.width, "$label width")
		assertEquals(expected.height, actual.height, "$label height")
		var outliers = 0
		var worstDelta = 0
		var worstAt = ""
		fun premulChannel(argb: Int, shift: Int): Int {
			val alpha = argb ushr 24 and 0xFF
			val c = argb ushr shift and 0xFF
			return (c * alpha + 127) / 255
		}
		for (y in 0 until expected.height) {
			for (x in 0 until expected.width) {
				val e = expected.getColor(x, y)
				val a = actual.getColor(x, y)
				val da = abs((e ushr 24 and 0xFF) - (a ushr 24 and 0xFF))
				val dr = abs(premulChannel(e, 16) - premulChannel(a, 16))
				val dg = abs(premulChannel(e, 8) - premulChannel(a, 8))
				val db = abs(premulChannel(e, 0) - premulChannel(a, 0))
				val d = maxOf(da, dr, dg, db)
				if (d > maxChannelDelta) {
					outliers++
					if (d > worstDelta) {
						worstDelta = d
						worstAt = "($x,$y) expected=${"%08x".format(e)} actual=${"%08x".format(a)} delta=$d"
					}
				}
			}
		}
		val total = expected.width * expected.height
		val fraction = outliers.toDouble() / total.toDouble()
		assertTrue(
			fraction <= maxOutlierFraction,
			"$label mismatch: $outliers/$total pixels exceeded delta $maxChannelDelta (fraction=$fraction > $maxOutlierFraction); worst=$worstAt",
		)
	}

	@Test
	fun nativeCanvasRendererNestedMaskedAndBlendedGroupsMatchSkiaRigPainter() = runBlocking {
		val runtime = loadRuntimeOrSkip()
		val baseModel = baseShadowModel
		val width = 80
		val height = 80
		val viewport = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = width.toFloat(), canvasHeight = height.toFloat())

		val pages = listOf(
			solidPage(32, 32, 0xFF3A7BD5.toInt()),
			solidPage(32, 32, 0xFFE84855.toInt()),
			solidPage(32, 32, 0xFF2EC4B6.toInt()),
			solidPage(32, 32, 0xFFFFCA3A.toInt()),
			gradientMaskPage(32, 32),
		)
		val packedPages = pages.map { img -> AtlasPage(img, ByteArray(0)) }

		val dBg = drawable("bg", 10f, 0, quadMesh(0f, 0f, 80f, 80f))
		val dA = drawable("a", 20f, 1, quadMesh(10f, 10f, 50f, 50f))
		val dB = drawable("b", 30f, 2, quadMesh(30f, 20f, 70f, 60f))
		val dOverlay = drawable("ov", 40f, 3, quadMesh(25f, 25f, 65f, 65f), blendMode = BlendMode.Overlay)
		val dMask = drawable("mask", 5f, 4, quadMesh(0f, 0f, 80f, 80f), opacity = 0f)
		val dMaskedLeaf = drawable(
			"maskedLeaf",
			45f,
			2,
			quadMesh(15f, 45f, 75f, 75f),
			blendMode = BlendMode.ColorDodge,
			alphaBlendMode = AlphaBlendMode.Atop,
			maskedBy = listOf(dMask.id),
			opacity = 0.8f,
		)

		runtime.createSoftwareGpu().use { gpu ->
			NativeCanvasRenderer(gpu, mipmaps = false).use { renderer ->
				for (invert in listOf(false, true)) {
					val innerGroup = RenderGroup(
						partId = PartId("inner"),
						drawOrder = 30,
						children = listOf(RenderDrawable(dA.id), RenderDrawable(dB.id), RenderDrawable(dOverlay.id)),
						composite = PartComposite(
							blendMode = BlendMode.Screen,
							alphaBlendMode = AlphaBlendMode.Over,
							opacity = 0.72f,
							multiplyColor = ColorRgb(0.9f, 0.8f, 1.0f),
							screenColor = ColorRgb(0.05f, 0.1f, 0.0f),
						),
					)
					val outerGroup = RenderGroup(
						partId = PartId("outer"),
						drawOrder = 25,
						children = listOf(innerGroup),
						composite = PartComposite(
							blendMode = BlendMode.Multiply,
							alphaBlendMode = AlphaBlendMode.Over,
							maskedBy = listOf(dMask.id),
							invertMask = invert,
							opacity = 0.65f,
						),
					)
					val isolatedHalfGroup = RenderGroup(
						partId = PartId("half"),
						drawOrder = 50,
						children = listOf(RenderDrawable(dA.id), RenderDrawable(dMaskedLeaf.id)),
						composite = PartComposite(opacity = 0.5f),
					)
					val puppet = baseModel.rig.puppet.copy(
						drawables = listOf(dMask, dBg, dA, dB, dOverlay, dMaskedLeaf.copy(invertMask = invert)),
						renderRoot = RenderGroup(
							partId = null,
							drawOrder = 500,
							children = listOf(RenderDrawable(dBg.id), outerGroup, isolatedHalfGroup),
						),
					)
					val model = baseModel.copy(
						atlas = baseModel.atlas.copy(pages = packedPages),
						rig = baseModel.rig.copy(
							puppet = puppet,
							layerIdByDrawableId = emptyMap(),
							pageByDrawableId = puppet.drawables.associate { it.id.raw to it.texturePage },
						),
					)
					val rawEval = RigCanvasSupport.evaluateExact(model)
					val evaluated = DeformedGeometry(
						worldPositions = rawEval.worldPositions,
						drawOrder = rawEval.drawOrder,
						opacity = rawEval.opacity,
						multiplyColor = rawEval.multiplyColor,
						screenColor = rawEval.screenColor,
						partDrawOrders = rawEval.partDrawOrders,
						partCompositeStates = mapOf(
							PartId("half") to PartRenderState(
								opacity = 0.5f,
								multiplyColor = ColorRgb.MultiplyIdentity,
								screenColor = ColorRgb.ScreenIdentity,
							),
						),
					)
					val options = ArtworkOptions(
						tintLayerIds = setOf("a"),
						tintColor = 0xFFFF3388.toInt(),
						tintAlpha = 0.35f,
					)
					val plan = ArtworkDrawList.buildPlan(model, evaluated, options)
					val scene = CanvasScene(
						width = width,
						height = height,
						viewport = viewport,
						rig = model.toRenderSnapshot(),
						geometry = evaluated,
						draws = plan.draws,
						nodes = plan.nodes,
					)
					val nativeBitmap = renderer.render("native-grouped-$invert", scene)
					val skiaBitmap = renderSkia(model, evaluated, viewport, width, height, mipmaps = false, options = options)
					try {
						assertBitmapsMatch("NativeCanvasRenderer nested+masked+tinted (invert=$invert)", skiaBitmap, nativeBitmap, maxChannelDelta = 2)
					} finally {
						nativeBitmap.close()
						skiaBitmap.close()
					}
				}
			}
		}
	}

	@Test
	fun nativeCanvasRendererShadowPortraitAndZoomedOutMipmapsMatchSkiaRigPainter() = runBlocking {
		val runtime = loadRuntimeOrSkip()
		val shadowed = autoShadowedModel
		val geometry = RigCanvasSupport.evaluateExact(shadowed)
		val plan = ArtworkDrawList.buildPlan(shadowed, geometry, ArtworkOptions())

		runtime.createSoftwareGpu().use { gpu ->
			// 1:1 scale without mipmaps
			NativeCanvasRenderer(gpu, mipmaps = false).use { renderer ->
				val width = 240
				val height = 300
				val viewport = CanvasViewport(
					scale = 1.0,
					offsetX = 0.0,
					offsetY = 0.0,
					canvasWidth = shadowed.rig.puppet.canvasWidth,
					canvasHeight = shadowed.rig.puppet.canvasHeight,
				)
				val scene = CanvasScene(width, height, viewport, shadowed.toRenderSnapshot(), geometry, plan.draws, nodes = plan.nodes)
				val nativeBitmap = renderer.render("shadow-1x", scene)
				val skiaBitmap = renderSkia(shadowed, geometry, viewport, width, height, mipmaps = false)
				try {
					assertBitmapsMatch("NativeCanvasRenderer shadowPortrait 1x", skiaBitmap, nativeBitmap, maxChannelDelta = 4, maxOutlierFraction = 0.01)
				} finally {
					nativeBitmap.close()
					skiaBitmap.close()
				}
			}

			// Exact 0.25x (LOD 2.0) high-frequency checkerboard minification: trilinear mipmapping averages 1x1 black/white
			// texels to smooth 50% gray (127..128) without moire aliasing, matching SkiaRigPainter(mipmaps = true) within 2 LSB!
			NativeCanvasRenderer(gpu, mipmaps = true).use { renderer ->
				val checker = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB).apply {
					for (y in 0 until 64) for (x in 0 until 64) {
						setRGB(x, y, if (((x + y) and 1) == 0) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
					}
				}
				val checkerMesh = quadMesh(0f, 0f, 64f, 64f)
				val checkerDrawable = drawable("checker", 10f, 0, checkerMesh)
				val checkerPuppet = shadowed.rig.puppet.copy(
					drawables = listOf(checkerDrawable),
					renderRoot = RenderGroup(partId = null, drawOrder = 10, children = listOf(RenderDrawable(checkerDrawable.id))),
				)
				val checkerModel = shadowed.copy(
					atlas = shadowed.atlas.copy(pages = listOf(AtlasPage(checker, ByteArray(0)))),
					rig = shadowed.rig.copy(puppet = checkerPuppet, layerIdByDrawableId = emptyMap(), pageByDrawableId = mapOf("checker" to 0)),
				)
				val checkerGeom = RigCanvasSupport.evaluateExact(checkerModel)
				val checkerPlan = ArtworkDrawList.buildPlan(checkerModel, checkerGeom, ArtworkOptions())
				val checkerVp = CanvasViewport(scale = 0.25, offsetX = 0.0, offsetY = 0.0, canvasWidth = 16f, canvasHeight = 16f)
				val checkerScene = CanvasScene(16, 16, checkerVp, checkerModel.toRenderSnapshot(), checkerGeom, checkerPlan.draws, nodes = checkerPlan.nodes)
				val nativeChecker = renderer.render("checker-mip", checkerScene)
				val skiaChecker = renderSkia(checkerModel, checkerGeom, checkerVp, 16, 16, mipmaps = true)
				try {
					val center = nativeChecker.getColor(8, 8)
					assertTrue((center ushr 16 and 0xFF) in 126..129, "Expected mipmapped 0.25x checkerboard gray ~128, got ${center.toUInt().toString(16)}")
					assertBitmapsMatch("NativeCanvasRenderer 0.25x checkerboard mipmap", skiaChecker, nativeChecker, maxChannelDelta = 2)
				} finally {
					nativeChecker.close()
					skiaChecker.close()
				}

				// 0.35x zoomed-out portrait minification (allowing Skia CPU SkFDot6 1/64-px silhouette snapping on mesh perimeters)
				val width = 120
				val height = 150
				val viewport = CanvasViewport(
					scale = 0.35,
					offsetX = 12.0,
					offsetY = 10.0,
					canvasWidth = shadowed.rig.puppet.canvasWidth,
					canvasHeight = shadowed.rig.puppet.canvasHeight,
				)
				val scene = CanvasScene(width, height, viewport, shadowed.toRenderSnapshot(), geometry, plan.draws, nodes = plan.nodes)
				val nativeBitmap = renderer.render("shadow-mip", scene)
				val skiaBitmap = renderSkia(shadowed, geometry, viewport, width, height, mipmaps = true)
				try {
					assertBitmapsMatch("NativeCanvasRenderer shadowPortrait 0.35x trilinear mipmaps", skiaBitmap, nativeBitmap, maxChannelDelta = 8, maxOutlierFraction = 0.055)
				} finally {
					nativeBitmap.close()
					skiaBitmap.close()
				}
			}
		}
	}

	@Test
	fun nativeCanvasRendererIncrementalPaintOverlaysAtlasAndPageHandoff() {
		val runtime = loadRuntimeOrSkip()
		runtime.createSoftwareGpu().use { gpu ->
			NativeCanvasRenderer(gpu, mipmaps = true).use { renderer ->
				val pageImg = solidPage(16, 16, 0xFF102040.toInt())
				val quadDrawable = drawable("q", 10f, 0, quadMesh(0f, -48f, 48f, 0f))
				val snapshot = RenderRigSnapshot(listOf(pageImg), listOf(quadDrawable))
				val geom1 = DeformedGeometry(
					worldPositions = mapOf(quadDrawable.id to floatArrayOf(0f, -48f, 48f, -48f, 0f, 0f, 48f, 0f)),
					drawOrder = mapOf(quadDrawable.id to 10f),
					opacity = mapOf(quadDrawable.id to 1f),
				)
				val draws = listOf(ArtworkDraw(quadDrawable.id, page = 0, opacity = 1f, tintColor = 0, tintAlpha = 0f, maskIds = emptyList()))
				val viewport = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = 48f, canvasHeight = 48f)

				// Even-odd FillBatch: outer square [4..20, -20..-4] with inner hole [8..16, -16..-8]
				val outerSquare = floatArrayOf(4f, -4f, 20f, -4f, 20f, -20f, 4f, -20f)
				val innerHole = floatArrayOf(8f, -8f, 16f, -8f, 16f, -16f, 8f, -16f)
				// Translucent PolylineBatch with a right-angle join at (36, -12): once-stencil prevents joint double-darkening!
				val polyline = PolylineBatch(0x8000FF00.toInt(), width = 6f, points = floatArrayOf(26f, -12f, 36f, -12f, 36f, -24f), closed = false)
				val overlay = OverlayScene(
					listOf(
						FillBatch(0xFFFF0000.toInt(), listOf(outerSquare, innerHole)),
						polyline,
						LineBatch(0xFFFFFFFF.toInt(), 2f, floatArrayOf(2f, -44f, 46f, -44f)),
						PointBatch(0xFF00FFFF.toInt(), 0xFF000000.toInt(), 3f, 1f, floatArrayOf(40f, -36f)),
					),
				)

				// Live PaintScene session with two coalesced incremental sub-rect uploads
				val paintSession = Any()
				val patchA = ByteArray(4 * 4 * 4) { idx -> if (idx % 4 == 2 || idx % 4 == 3) 255.toByte() else 0 } // opaque blue at (24..28, 28..32)
				val patchB = ByteArray(4 * 4 * 4) { idx -> if (idx % 4 == 0 || idx % 4 == 1 || idx % 4 == 3) 255.toByte() else 0 } // opaque yellow at (28..32, 28..32)
				val paint1 = PaintScene(paintSession, 48, 48, listOf(PaintUpload(24, 28, 4, 4, patchA)))
				val paint2 = PaintScene(paintSession, 48, 48, listOf(PaintUpload(28, 28, 4, 4, patchB))).after(paint1)

				val scene = CanvasScene(48, 48, viewport, snapshot, geom1, draws, overlay = overlay, paint = paint2)
				renderer.render("edit-1", scene).use { bmp ->
					// Inside outer FillBatch ring (6, 6) -> pure red over dark blue
					assertEquals(0xFFFF0000.toInt(), bmp.getColor(6, 6))
					// Inside even-odd FillBatch hole (12, 12) -> untouched backdrop (0xFF102040)
					assertEquals(0xFF102040.toInt(), bmp.getColor(12, 12))
					// Polyline straight arm (30, 12) vs join vertex (36, 12): identical single-pass translucent blend!
					assertEquals(bmp.getColor(30, 12), bmp.getColor(36, 12), "Polyline join must not double-blend translucent alpha")
					// Coalesced PaintScene sub-rects at (26, 30) = blue (0xFF0000FF) and (30, 30) = yellow (0xFFFFFF00)
					assertEquals(0xFF0000FF.toInt(), bmp.getColor(26, 30))
					assertEquals(0xFFFFFF00.toInt(), bmp.getColor(30, 30))
				}
				assertEquals(1, renderer.pageTextureCount)

				// Verify in-frame page handoff preserves shared atlas texture across view replacement without freeing/re-uploading
				renderer.release("edit-1", handoffInFrame = true)
				assertTrue(renderer.hasPendingPageHandoff)
				assertEquals(1, renderer.pageTextureCount)
				renderer.render("edit-2", CanvasScene(48, 48, viewport, snapshot, geom1, draws)).close()
				renderer.finishPageHandoff()
				assertEquals(1, renderer.pageTextureCount)
				renderer.release("edit-2", handoffInFrame = false)
				assertEquals(0, renderer.pageTextureCount)

				// AtlasScene with straight-RGBA RasterTexture + clip rectangle
				val straightCyan = ByteArray(4 * 4 * 4)
				for (i in 0 until 16) {
					straightCyan[i * 4 + 1] = 200.toByte()
					straightCyan[i * 4 + 2] = 255.toByte()
					straightCyan[i * 4 + 3] = 128.toByte()
				}
				val atlasScene = AtlasScene(
					width = 32,
					height = 32,
					viewport = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = 32f, canvasHeight = 32f),
					overlay = OverlayScene(
						listOf(
							TextureQuad(
								texture = RasterTexture(4, 4, straightCyan),
								x0 = 0f, y0 = 0f, x1 = 32f, y1 = -32f,
								nearest = true,
								clip = floatArrayOf(4f, -20f, 20f, -4f),
							),
						),
					),
				)
				renderer.render("atlas-1", atlasScene).use { atlasBmp ->
					// Inside clip rect (10, 10): alpha ~ 128, non-zero cyan
					val inside = atlasBmp.getColor(10, 10)
					assertTrue((inside ushr 24 and 0xFF) in 126..130, "Expected clipped RasterTexture alpha ~128, got ${inside.toUInt().toString(16)}")
					// Outside clip rect (26, 26): completely clipped (transparent 0)
					assertEquals(0, atlasBmp.getColor(26, 26))
				}
			}
		}
	}

	@Test
	fun nativeP2lrtRendererMatchesRuntimeSoftwareReferenceAndSupportsSsaa2x() = runBlocking {
		val runtime = loadRuntimeOrSkip()
		val model = baseShadowModel
		val p2lrtBytes = P2lrt.write(RigIrCompiler.compile(model, simulations = false))
		val pages = model.atlas.pages.map { it.image }

		runtime.load(p2lrtBytes).use { rig ->
			rig.behaviors(0)
			rig.evaluate()

			// Supply the same atlas pages to `p2l_render` reference rasterizer for 1-to-1 comparison.
			pages.forEachIndexed { pageIdx, img ->
				val w = img.width
				val h = img.height
				val argb = img.getRGB(0, 0, w, h, null, 0, w)
				val rgba = ByteArray(w * h * 4)
				for (i in argb.indices) {
					val c = argb[i]
					rgba[i * 4] = (c ushr 16).toByte()
					rgba[i * 4 + 1] = (c ushr 8).toByte()
					rgba[i * 4 + 2] = c.toByte()
					rgba[i * 4 + 3] = (c ushr 24).toByte()
				}
				assertTrue(rig.setRenderTexture(pageIdx, rgba, w, h))
			}

			val width = 120
			val height = 148
			val (_, canvasH) = rig.canvas
			val scale = 0.9f * minOf(width, height) / canvasH.coerceAtLeast(1f)
			val offsetX = 8f
			val offsetY = 6f

			val refPremulRgba = ByteArray(width * height * 4)
			assertTrue(
				rig.render(
					rgba = refPremulRgba,
					width = width,
					height = height,
					transform = floatArrayOf(scale, 0f, 0f, scale, offsetX, offsetY),
					straight = false,
				),
			)
			val refBitmap = Bitmap().apply {
				allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
				installPixels(imageInfo, refPremulRgba, width * 4)
				setImmutable()
			}

			runtime.createSoftwareGpu().use { gpu ->
				NativeP2lrtRenderer(gpu).use { nativeP2lrt ->
					nativeP2lrt.setRig(rig, pages)
					val gpuBitmap = nativeP2lrt.render(rig, width, height, scale, offsetX, offsetY, TargetQuality.NONE)
					val ssaaBitmap = nativeP2lrt.render(rig, width, height, scale, offsetX, offsetY, TargetQuality(samples = 0, scale = 2))
					try {
						assertBitmapsMatch("NativeP2lrtRenderer vs p2l_render", refBitmap, gpuBitmap, maxChannelDelta = 6, maxOutlierFraction = 0.055)
						assertEquals(width, ssaaBitmap.width)
						assertEquals(height, ssaaBitmap.height)
						val nonEmpty = (0 until height).sumOf { y -> (0 until width).count { x -> (ssaaBitmap.getColor(x, y) ushr 24) != 0 } }
						assertTrue(nonEmpty > 400, "Expected SSAA 2x render to produce non-empty character pixels")
					} finally {
						gpuBitmap.close()
						ssaaBitmap.close()
						refBitmap.close()
					}
				}
			}
		}
	}

	@Test
	fun windowsDirect3D12SharedSkiaContextMultiFrameCompositingAndQualityTransitions() = runBlocking {
		assumeTrue(System.getProperty("os.name").orEmpty().lowercase().contains("win"), "Windows Direct3D 12 test")
		val runtime = loadRuntimeOrSkip()
		Library.load()

		val linker = Linker.nativeLinker()
		fun guid(arena: Arena, d1: Int, d2: Int, d3: Int, vararg d4: Int): MemorySegment {
			val g = arena.allocate(16)
			g.set(ValueLayout.JAVA_INT, 0, d1)
			g.set(ValueLayout.JAVA_SHORT, 4, d2.toShort())
			g.set(ValueLayout.JAVA_SHORT, 6, d3.toShort())
			for (i in 0 until 8) g.set(ValueLayout.JAVA_BYTE, (8 + i).toLong(), d4[i].toByte())
			return g
		}
		fun vtblSlot(comPtr: Long, slot: Int): MemorySegment {
			val obj = MemorySegment.ofAddress(comPtr).reinterpret(8)
			val vtbl = obj.get(ValueLayout.ADDRESS, 0).reinterpret((slot + 1L) * 8L)
			return vtbl.get(ValueLayout.ADDRESS, slot * 8L)
		}
		fun comRelease(comPtr: Long) {
			if (comPtr == 0L) return
			val rel = linker.downcallHandle(vtblSlot(comPtr, 2), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
			rel.invokeExact(MemorySegment.ofAddress(comPtr)) as Int
		}
		fun deviceRemovedReason(d3dDev: Long): Int {
			val fn = linker.downcallHandle(vtblSlot(d3dDev, 37), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
			return fn.invokeExact(MemorySegment.ofAddress(d3dDev)) as Int
		}

		Arena.ofConfined().use { arena ->
			val dxgi = SymbolLookup.libraryLookup("dxgi", arena)
			val d3d12 = SymbolLookup.libraryLookup("d3d12", arena)
			val createFactory = linker.downcallHandle(
				dxgi.find("CreateDXGIFactory1").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
			)
			val ppFactory = arena.allocate(ValueLayout.ADDRESS)
			val hrFactory = createFactory.invokeExact(
				guid(arena, 0x1bc6ea02, 0xef36, 0x464f, 0xbf, 0x0c, 0x21, 0xca, 0x39, 0xe5, 0x16, 0x8a),
				ppFactory,
			) as Int
			if (System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1") {
				assertEquals(0, hrFactory, "DXGI factory unavailable under PSD2LIVE_NATIVE_REQUIRED=1")
			} else {
				assumeTrue(hrFactory == 0, "DXGI factory unavailable")
			}
			val factoryPtr = ppFactory.get(ValueLayout.ADDRESS, 0).address()
			var adapterPtr = 0L
			var devicePtr = 0L
			var queuePtr = 0L
			try {
				val enumAdapters1 = linker.downcallHandle(
					vtblSlot(factoryPtr, 12),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
				)
				val createDev = linker.downcallHandle(
					d3d12.find("D3D12CreateDevice").orElseThrow(),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
				)
				val iidDev = guid(arena, 0x189819f1, 0x1db6, 0x4b57, 0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7)
				val ppAdapter = arena.allocate(ValueLayout.ADDRESS)
				val ppDev = arena.allocate(ValueLayout.ADDRESS)
				for (idx in 0 until 8) {
					val hrAd = enumAdapters1.invokeExact(MemorySegment.ofAddress(factoryPtr), idx, ppAdapter) as Int
					if (hrAd != 0) break
					val cand = ppAdapter.get(ValueLayout.ADDRESS, 0).address()
					val hrDev = createDev.invokeExact(MemorySegment.ofAddress(cand), 0xb000, iidDev, ppDev) as Int
					if (hrDev == 0 && ppDev.get(ValueLayout.ADDRESS, 0).address() != 0L) {
						adapterPtr = cand
						devicePtr = ppDev.get(ValueLayout.ADDRESS, 0).address()
						break
					}
					comRelease(cand)
				}
				if (System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1") {
					assertTrue(devicePtr != 0L, "No Direct3D 12 adapter available under PSD2LIVE_NATIVE_REQUIRED=1")
				} else {
					assumeTrue(devicePtr != 0L, "No Direct3D 12 adapter available")
				}

				val createQueue = linker.downcallHandle(
					vtblSlot(devicePtr, 8),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
				)
				val qDesc = arena.allocate(16)
				val ppQueue = arena.allocate(ValueLayout.ADDRESS)
				val hrQ = createQueue.invokeExact(
					MemorySegment.ofAddress(devicePtr),
					qDesc,
					guid(arena, 0x0ec870a6, 0x5d7e, 0x4c22, 0x8c, 0xfc, 0x5b, 0xaa, 0xe0, 0x76, 0x16, 0xed),
					ppQueue,
				) as Int
				assertEquals(0, hrQ, "CreateCommandQueue failed")
				queuePtr = ppQueue.get(ValueLayout.ADDRESS, 0).address()
				assertEquals(0, deviceRemovedReason(devicePtr), "Device must be healthy before Skia/p2l_gpu init")

				val model = baseShadowModel
				val baseGeometry = RigCanvasSupport.evaluateExact(model)
				val basePlan = ArtworkDrawList.buildPlan(model, baseGeometry, ArtworkOptions())
				val snapshot = model.toRenderSnapshot()
				val p2lrtBytes = P2lrt.write(RigIrCompiler.compile(model, simulations = false))
				val pages = model.atlas.pages.map { it.image }

				DirectContext.makeDirect3D(adapterPtr, devicePtr, queuePtr).use { skia ->
					val desktopHost = DesktopHostNative.load()
					if (System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1") {
						assertTrue(desktopHost != null, "Native psd2live_desktop_host required under PSD2LIVE_NATIVE_REQUIRED=1")
					}
					runtime.createD3d12Gpu(devicePtr, queuePtr).use { d3dGpu ->
						assertEquals(0, deviceRemovedReason(devicePtr), "Device must remain healthy after createD3d12Gpu")
						assertTrue(d3dGpu.adapterName.isNotBlank(), "Expected non-blank D3D12 adapter name")

						val d3dOverlay = desktopHost?.createD3d12Overlay(devicePtr, queuePtr)
						val winInfo = ImageInfo(160, 100, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
						val windowSurface = checkNotNull(Surface.makeRenderTarget(skia, false, winInfo)) {
							"Failed to create shared Skia D3D12 window surface"
						}
						val editTarget = GpuTarget(coreProfile = false, nativeDevice = d3dGpu, overlayRenderer = d3dOverlay)
						val previewTarget = GpuTarget(coreProfile = false, nativeDevice = d3dGpu)
						try {
							NativeCanvasRenderer(d3dGpu, mipmaps = true, overlayRenderer = d3dOverlay).use { canvasRenderer ->
								NativeP2lrtRenderer(d3dGpu).use { p2lrtRenderer ->
									runtime.load(p2lrtBytes).use { rig ->
										rig.behaviors(1)
										p2lrtRenderer.setRig(rig, pages)
										val (_, rigCanvasH) = rig.canvas
										val uiPaint = Paint().apply { color = 0xFF2B3442.toInt(); isAntiAlias = true }

										// 12 frames cover every quality transition (NONE -> MSAA4 -> SSAA2 -> NONE) plus target resize.
										for (frame in 0 until 12) {
											val quality = when ((frame / 3) % 4) {
												0 -> TargetQuality.NONE
												1 -> TargetQuality(samples = 4, scale = 1)
												2 -> TargetQuality(samples = 0, scale = 2)
												else -> TargetQuality.NONE
											}
											val editW = if (frame >= 9) 76 else 64
											val editH = if (frame >= 9) 92 else 80
											val shift = (frame % 7) * 0.5f
											val shiftedPositions = baseGeometry.worldPositions.mapValues { (_, arr) ->
												FloatArray(arr.size) { i -> if (i % 2 == 0) arr[i] + shift else arr[i] }
											}
											val geom = DeformedGeometry(
												worldPositions = shiftedPositions,
												drawOrder = baseGeometry.drawOrder,
												opacity = baseGeometry.opacity,
												multiplyColor = baseGeometry.multiplyColor,
												screenColor = baseGeometry.screenColor,
												partDrawOrders = baseGeometry.partDrawOrders,
											)
											val vp = CanvasViewport(
												scale = 0.25,
												offsetX = 2.0,
												offsetY = 2.0,
												canvasWidth = model.rig.puppet.canvasWidth,
												canvasHeight = model.rig.puppet.canvasHeight,
											)
											val scene = CanvasScene(
												width = editW,
												height = editH,
												viewport = vp,
												rig = snapshot,
												geometry = geom,
												draws = basePlan.draws,
												nodes = basePlan.nodes,
												overlay = if (d3dOverlay != null) {
													OverlayScene(listOf(LineBatch(0x80FFFFFF.toInt(), 1.5f, floatArrayOf(0f, 0f, 40f, -40f))))
												} else {
													OverlayScene.EMPTY
												},
											)
											val editFrame = checkNotNull(
												editTarget.render(skia, editW, editH, bottomUp = false, wanted = quality) { dt ->
													canvasRenderer.draw("d3d12-edit", scene, dt)
												},
											)

											rig.update(1f / 60f)
											val rigScale = 0.85f * 64f / rigCanvasH.coerceAtLeast(1f)
											val previewFrame = checkNotNull(
												previewTarget.render(skia, 64, 80, bottomUp = false, wanted = quality) { dt ->
													p2lrtRenderer.draw(rig, 64, 80, rigScale, 4f, 4f, dt.nativeTarget)
												},
											)

											// Composite onto Skia's D3D12 window surface alongside vector UI shapes (GrVertexChunk).
											val c = windowSurface.canvas
											c.clear(0xFF161A22.toInt())
											c.drawRRect(RRect.makeXYWH(2f, 2f, 156f, 96f, 6f), uiPaint)
											c.drawCircle(80f, 10f, 4f, uiPaint)
											c.drawImageRect(
												editFrame.image,
												Rect.makeWH(editFrame.width.toFloat(), editFrame.height.toFloat()),
												Rect.makeXYWH(4f, 6f, 70f, 88f),
											)
											c.drawImageRect(
												previewFrame.image,
												Rect.makeWH(previewFrame.width.toFloat(), previewFrame.height.toFloat()),
												Rect.makeXYWH(84f, 6f, 70f, 88f),
											)
											skia.flush()
											skia.submit(frame == 11)
											assertEquals(
												0,
												deviceRemovedReason(devicePtr),
												"D3D12 device removed on frame $frame (quality=$quality)",
											)
										}
										uiPaint.close()

										val (pw, ph, editPx) = checkNotNull(editTarget.pixels()) { "D3D12 GpuTarget.pixels() failed" }
										assertEquals(76, pw)
										assertEquals(92, ph)
										val nonZeroEdit = (0 until pw * ph).count { editPx[it * 4 + 3] != 0.toByte() }
										assertTrue(nonZeroEdit > 150, "Expected D3D12 editTarget readback to have rendered pixels ($nonZeroEdit)")

										val compBmp = Bitmap().apply { allocPixels(winInfo) }
										try {
											assertTrue(windowSurface.readPixels(compBmp, 0, 0), "Skia D3D12 windowSurface.readPixels failed")
											val variedPixels = (0 until 100).sumOf { y ->
												(0 until 160).count { x ->
													val c = compBmp.getColor(x, y)
													c != 0xFF161A22.toInt() && c != 0xFF2B3442.toInt()
												}
											}
											assertTrue(variedPixels > 300, "Expected composited Skia D3D12 surface to contain character pixels ($variedPixels)")
										} finally {
											compBmp.close()
										}
									}
								}
							}
						} finally {
							editTarget.dispose()
							previewTarget.dispose()
							d3dOverlay?.close()
							windowSurface.close()
							skia.flush()
							skia.submit(true)
						}
						assertEquals(0, deviceRemovedReason(devicePtr), "Device must remain healthy after target/renderer disposal")
					}
				}
				assertEquals(0, deviceRemovedReason(devicePtr), "Device must remain healthy after DirectContext/d3dGpu close")
			} finally {
				comRelease(queuePtr)
				comRelease(devicePtr)
				comRelease(adapterPtr)
				comRelease(factoryPtr)
			}
		}
	}

	@Test
	fun macOsMetalSharedSkiaContextMultiFrameCompositingAndQualityTransitions() = runBlocking {
		assumeTrue(System.getProperty("os.name").orEmpty().lowercase().contains("mac"), "macOS Metal test")
		val runtime = loadRuntimeOrSkip()
		Library.load()

		val linker = Linker.nativeLinker()
		Arena.ofConfined().use { arena ->
			val metalLib = SymbolLookup.libraryLookup("/System/Library/Frameworks/Metal.framework/Metal", arena)
			val objcLib = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", arena)
			val createDev = linker.downcallHandle(
				metalLib.find("MTLCreateSystemDefaultDevice").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.ADDRESS),
			)
			val selRegister = linker.downcallHandle(
				objcLib.find("sel_registerName").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
			)
			val msgSendPtr = linker.downcallHandle(
				objcLib.find("objc_msgSend").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
			)
			val msgSendVoid = linker.downcallHandle(
				objcLib.find("objc_msgSend").orElseThrow(),
				FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
			)

			val mtlDev = (createDev.invokeExact() as MemorySegment).address()
			if (System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1") {
				assertTrue(mtlDev != 0L, "MTLCreateSystemDefaultDevice returned null under PSD2LIVE_NATIVE_REQUIRED=1")
			} else {
				assumeTrue(mtlDev != 0L, "No Metal device available")
			}
			val selNewQueue = selRegister.invokeExact(arena.allocateFrom("newCommandQueue")) as MemorySegment
			val selRelease = selRegister.invokeExact(arena.allocateFrom("release")) as MemorySegment
			val mtlQueue = (msgSendPtr.invokeExact(MemorySegment.ofAddress(mtlDev), selNewQueue) as MemorySegment).address()
			assertTrue(mtlQueue != 0L, "Metal newCommandQueue returned null")

			try {
				val model = baseShadowModel
				val p2lrtBytes = P2lrt.write(RigIrCompiler.compile(model, simulations = false))
				val pages = model.atlas.pages.map { it.image }

				DirectContext.makeMetal(mtlDev, mtlQueue).use { skia ->
					runtime.createMetalGpu(mtlDev, mtlQueue).use { mtlGpu ->
						assertTrue(mtlGpu.adapterName.isNotBlank(), "Expected non-blank Metal adapter name")
						val winInfo = ImageInfo(160, 100, ColorType.BGRA_8888, ColorAlphaType.PREMUL)
						val windowSurface = checkNotNull(Surface.makeRenderTarget(skia, false, winInfo)) {
							"Failed to create shared Skia Metal window surface"
						}
						val previewTarget = GpuTarget(coreProfile = false, nativeDevice = mtlGpu)
						try {
							runtime.load(p2lrtBytes).use { rig ->
								rig.behaviors(0)
								rig.evaluate()
								val (_, rigCanvasH) = rig.canvas
								NativeP2lrtRenderer(mtlGpu).use { nativeP2lrt ->
									nativeP2lrt.setRig(rig, pages)
									val qualities = listOf(
										TargetQuality.NONE,
										TargetQuality(samples = 4, scale = 1),
										TargetQuality(samples = 0, scale = 2),
										TargetQuality.NONE,
									)
									val rigScale = 0.85f * 76f / rigCanvasH.coerceAtLeast(1f)
									for (frame in 0 until 8) {
										val quality = qualities[frame / 2]
										rig.update(1f / 60f)
										val frameImg = checkNotNull(
											previewTarget.render(skia, 76, 92, bottomUp = false, wanted = quality) { dt ->
												nativeP2lrt.draw(rig, 76, 92, rigScale, 4f, 4f, dt.nativeTarget)
											},
										) { "Metal NativeP2lrtRenderer.draw failed on frame $frame (quality=$quality)" }

										val c = windowSurface.canvas
										c.clear(0xFF161A22.toInt())
										c.drawImageRect(
											frameImg.image,
											Rect.makeWH(frameImg.width.toFloat(), frameImg.height.toFloat()),
											Rect.makeXYWH(4f, 4f, 76f, 92f),
										)
										skia.flush()
										skia.submit(frame == 7)
									}
									val (pw, ph, px) = checkNotNull(previewTarget.pixels()) { "Metal GpuTarget.pixels() failed" }
									assertEquals(76, pw)
									assertEquals(92, ph)
									val nonZero = (0 until pw * ph).count { px[it * 4 + 3] != 0.toByte() }
									assertTrue(nonZero > 150, "Expected Metal previewTarget readback to have rendered pixels ($nonZero)")
								}
							}
						} finally {
							previewTarget.dispose()
							windowSurface.close()
							skia.flush()
							skia.submit(true)
						}
					}
				}
			} finally {
				msgSendVoid.invokeExact(MemorySegment.ofAddress(mtlQueue), selRelease)
				msgSendVoid.invokeExact(MemorySegment.ofAddress(mtlDev), selRelease)
			}
		}
	}
}
