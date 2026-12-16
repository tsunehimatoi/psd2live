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
import org.jetbrains.skia.ImageInfo
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end pixel-conformance test suite driving [NativeCanvasRenderer] (`p2l_gpu_draw_canvas_scene`) and
 * [NativeP2lrtRenderer] (`p2l_gpu_draw_rig`) over real JDK 25 FFM against `p2l_runtime`'s unified `GpuEngine`
 * (the exact `LowOp` lowering shared by macOS Metal and Windows Direct3D 12).
 */
class NativeGpuRendererConformanceTest {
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
		val baseModel = WorkspacePreviewBuilder().build(shadowPortrait())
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
		val builder = WorkspacePreviewBuilder()
		val doc = shadowPortrait()
		val initial = builder.build(doc)
		val shadowedDoc = WorkspaceShadowEdits.apply(
			WorkspaceDocumentOperation("shadow_auto_generate", buildJsonObject {}),
			doc,
			initial,
		)
		val shadowed = builder.build(shadowedDoc)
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
					assertBitmapsMatch("NativeCanvasRenderer shadowPortrait 0.35x trilinear mipmaps", skiaBitmap, nativeBitmap, maxChannelDelta = 8, maxOutlierFraction = 0.04)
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
		val model = WorkspacePreviewBuilder().build(shadowPortrait())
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

			val width = 180
			val height = 220
			val (_, canvasH) = rig.canvas
			val scale = 0.9f * minOf(width, height) / canvasH.coerceAtLeast(1f)
			val offsetX = 12f
			val offsetY = 10f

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
						// At 0.9x minification, NativeP2lrtRenderer samples trilinear mipmaps while p2l_render samples mip 0,
						// so interior solid regions match within <= 2 LSB and fine hair-outline edges stay closely bounded.
						assertBitmapsMatch("NativeP2lrtRenderer vs p2l_render", refBitmap, gpuBitmap, maxChannelDelta = 6, maxOutlierFraction = 0.03)
						assertEquals(width, ssaaBitmap.width)
						assertEquals(height, ssaaBitmap.height)
						val nonEmpty = (0 until height).sumOf { y -> (0 until width).count { x -> (ssaaBitmap.getColor(x, y) ushr 24) != 0 } }
						assertTrue(nonEmpty > 1000, "Expected SSAA 2x render to produce non-empty character pixels")
					} finally {
						gpuBitmap.close()
						ssaaBitmap.close()
						refBitmap.close()
					}
				}
			}
		}
	}
}
