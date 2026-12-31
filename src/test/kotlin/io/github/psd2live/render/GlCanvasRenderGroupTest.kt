package io.github.psd2live.render

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceShadowEdits
import io.github.psd2live.application.shadowPortrait
import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.RigCanvasSupport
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
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.lwjgl.glfw.GLFW.GLFW_CONTEXT_VERSION_MAJOR
import org.lwjgl.glfw.GLFW.GLFW_CONTEXT_VERSION_MINOR
import org.lwjgl.glfw.GLFW.GLFW_FALSE
import org.lwjgl.glfw.GLFW.GLFW_OPENGL_CORE_PROFILE
import org.lwjgl.glfw.GLFW.GLFW_OPENGL_PROFILE
import org.lwjgl.glfw.GLFW.GLFW_VISIBLE
import org.lwjgl.glfw.GLFW.glfwCreateWindow
import org.lwjgl.glfw.GLFW.glfwDefaultWindowHints
import org.lwjgl.glfw.GLFW.glfwDestroyWindow
import org.lwjgl.glfw.GLFW.glfwInit
import org.lwjgl.glfw.GLFW.glfwMakeContextCurrent
import org.lwjgl.glfw.GLFW.glfwTerminate
import org.lwjgl.glfw.GLFW.glfwWindowHint
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import java.awt.image.BufferedImage
import kotlin.math.abs
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class GlCanvasRenderGroupTest {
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
	private fun <T> withHeadlessGl(block: (P2lRuntime.GpuDevice, NativeCanvasRenderer) -> T): T {
		val requireGl = System.getenv("PSD2LIVE_REQUIRE_GL_TEST") == "1"
		val requireNative = System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1"
		val runtime = P2lRuntime.load()?.takeIf { it.gpuSupported }
		if (runtime == null) {
			check(!requireNative && !requireGl) { "Native p2l_runtime with GPU support is required" }
			assumeTrue(false, "Native p2l_runtime with GPU support unavailable")
		}
		val initialized = runCatching { glfwInit() }.getOrElse { failure ->
			if (requireGl) throw failure
			assumeTrue(false, "GLFW unavailable in this test environment: ${failure.message}")
			false
		}
		if (!initialized) {
			check(!requireGl) { "GLFW initialization failed" }
			assumeTrue(false, "GLFW display unavailable in headless environment")
		}
		try {
			glfwDefaultWindowHints()
			glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE)
			glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3)
			glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3)
			glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE)
			val window = glfwCreateWindow(128, 128, "GlCanvasRenderGroupTest", 0L, 0L)
			if (window == 0L) {
				check(!requireGl) { "OpenGL 3.3 Core context unavailable" }
				assumeTrue(false, "OpenGL 3.3 Core context unavailable in this environment")
			}
			try {
				glfwMakeContextCurrent(window)
				GL.createCapabilities()
				return checkNotNull(runtime).createOpenGlGpu(isGles = false).use { gpu ->
					NativeCanvasRenderer(gpu, mipmaps = false).use { renderer ->
						block(gpu, renderer)
					}
				}
			} finally {
				glfwDestroyWindow(window)
				GL.setCapabilities(null)
			}
		} finally {
			glfwTerminate()
		}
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
		opacity: Float = 1f,
	): Drawable = Drawable(
		id = DrawableId(id),
		name = id,
		parentDeformerId = null,
		blendMode = blendMode,
		maskedBy = emptyList(),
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
		options: ArtworkOptions = ArtworkOptions(),
	): Bitmap {
		val bitmap = Bitmap()
		bitmap.allocPixels(ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
		Canvas(bitmap).use { canvas ->
			canvas.clear(0)
			SkiaRigPainter(model.atlas, mipmaps = false).use { painter ->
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
						worstAt = "($x,$y) skia=${"%08x".format(e)} gl=${"%08x".format(a)} delta=$d"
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
	fun renderGroupsAndAutoShadowMatchSkiaRigPainter() = runBlocking {
		val baseModel = baseShadowModel
		val width = 80
		val height = 80
		val viewport = CanvasViewport(scale = 1.0, offsetX = 0.0, offsetY = 0.0, canvasWidth = width.toFloat(), canvasHeight = height.toFloat())

		val pages = listOf(
			solidPage(32, 32, 0xFF3A7BD5.toInt()), // 0: backdrop blue
			solidPage(32, 32, 0xFFE84855.toInt()), // 1: red
			solidPage(32, 32, 0xFF2EC4B6.toInt()), // 2: teal
			solidPage(32, 32, 0xFFFFCA3A.toInt()), // 3: yellow
			gradientMaskPage(32, 32),              // 4: 5-band alpha mask
		)
		val packedPages = pages.map { img -> AtlasPage(img, ByteArray(0)) }

		val dBg = drawable("bg", 10f, 0, quadMesh(0f, 0f, 80f, 80f))
		val dA = drawable("a", 20f, 1, quadMesh(10f, 10f, 50f, 50f))
		val dB = drawable("b", 30f, 2, quadMesh(30f, 20f, 70f, 60f))
		val dOverlay = drawable("ov", 40f, 3, quadMesh(25f, 25f, 65f, 65f), blendMode = BlendMode.Overlay)
		val dMask = drawable("mask", 5f, 4, quadMesh(0f, 0f, 80f, 80f), opacity = 0f)

		val shadowed = autoShadowedModel
		assertTrue(RigCanvasSupport.hasRenderGroups(shadowed.rig.puppet), "Auto shadow portrait must have RenderGroups")
		val shadowW = 160
		val shadowH = 200
		val shadowVp = CanvasViewport(
			scale = 0.6667,
			offsetX = 0.0,
			offsetY = 0.0,
			canvasWidth = shadowed.rig.puppet.canvasWidth,
			canvasHeight = shadowed.rig.puppet.canvasHeight,
		)
		val shadowGeom = RigCanvasSupport.evaluateExact(shadowed)
		val shadowPlan = ArtworkDrawList.buildPlan(shadowed, shadowGeom, ArtworkOptions())

		withHeadlessGl { gpu, renderer ->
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
					children = listOf(RenderDrawable(dA.id), RenderDrawable(dB.id)),
					composite = PartComposite(opacity = 0.5f),
				)
				val puppet = baseModel.rig.puppet.copy(
					drawables = listOf(dMask, dBg, dA, dB, dOverlay),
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
				val plan = ArtworkDrawList.buildPlan(model, evaluated, ArtworkOptions())
				assertTrue(plan.nodes.any { it is ArtworkNode.Group }, "Expected grouped ArtworkNode tree")

				val scene = CanvasScene(
					width = width,
					height = height,
					viewport = viewport,
					rig = model.toRenderSnapshot(),
					geometry = evaluated,
					draws = plan.draws,
					nodes = plan.nodes,
				)
				val glBitmap = renderer.render("grouped-$invert", scene)
				val skiaBitmap = renderSkia(model, evaluated, viewport, width, height)
				try {
					assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "OpenGL error after grouped render (invert=$invert)")
					assertBitmapsMatch("nested+masked RenderGroup (invert=$invert)", skiaBitmap, glBitmap, maxChannelDelta = 3)
				} finally {
					glBitmap.close()
					skiaBitmap.close()
				}
			}

			val shadowScene = CanvasScene(
				width = shadowW,
				height = shadowH,
				viewport = shadowVp,
				rig = shadowed.toRenderSnapshot(),
				geometry = shadowGeom,
				draws = shadowPlan.draws,
				nodes = shadowPlan.nodes,
			)
			val glShadow = renderer.render("shadow-portrait", shadowScene)
			val skiaShadow = renderSkia(shadowed, shadowGeom, shadowVp, shadowW, shadowH)
			try {
				assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "OpenGL error after shadow portrait render")
				assertBitmapsMatch("shadowPortrait RenderGroups", skiaShadow, glShadow, maxChannelDelta = 5, maxOutlierFraction = 0.02)
			} finally {
				glShadow.close()
				skiaShadow.close()
			}

			// Verify zero-readback GpuTarget + Skia DirectContext.makeGL() wrapping of Rust OpenGlBackend resolve FBO
			// (matching top-left origin orientation with zero vertical flip and zero double-free on teardown).
			DirectContext.makeGL().use { skia ->
				val target = GpuTarget(coreProfile = true, nativeDevice = gpu)
				val skiaShadowRef = renderSkia(shadowed, shadowGeom, shadowVp, shadowW, shadowH)
				val outBmp = Bitmap().apply { allocPixels(ImageInfo(shadowW, shadowH, ColorType.RGBA_8888, ColorAlphaType.PREMUL)) }
				try {
					val frame = checkNotNull(target.render(skia, shadowW, shadowH, bottomUp = false, wanted = TargetQuality.NONE) { dt ->
						renderer.draw("shadow-skia-gl", shadowScene, dt)
					})
					val errAfterTarget = GL11.glGetError()
					val nativePx = checkNotNull(target.pixels()) { "OpenGL native target pixels() returned null" }
					val nativeOpaqueCount = (3 until nativePx.third.size step 4).count { (nativePx.third[it].toInt() and 0xFF) > 0 }
					assertTrue(nativeOpaqueCount > 1000, "Native OpenGL target had too few drawn pixels ($nativeOpaqueCount), glErr=0x${errAfterTarget.toString(16)}")
					skia.resetGLAll()
					val readSurface = checkNotNull(Surface.makeRenderTarget(skia, false, ImageInfo(shadowW, shadowH, ColorType.RGBA_8888, ColorAlphaType.PREMUL)))
					var clearProbePx = 0
					var snapDirectOpaque = -1
					try {
						// Probe whether Skia GL clear+readPixels works at all on this driver.
						readSurface.canvas.clear(0xFF123456.toInt())
						skia.flush()
						skia.submit(true)
						val probeBmp = Bitmap().apply { allocPixels(ImageInfo(4, 4, ColorType.RGBA_8888, ColorAlphaType.PREMUL)) }
						try {
							if (readSurface.readPixels(probeBmp, 0, 0)) clearProbePx = probeBmp.getColor(0, 0)
						} finally {
							probeBmp.close()
						}
						// Probe reading frame.image directly via Skia DirectContext.
						val snapBmp = Bitmap().apply { allocPixels(ImageInfo(shadowW, shadowH, ColorType.RGBA_8888, ColorAlphaType.PREMUL)) }
						try {
							if (frame.image.readPixels(skia, snapBmp, 0, 0)) {
								var cnt = 0
								for (py in 0 until shadowH) for (px in 0 until shadowW) {
									if ((snapBmp.getColor(px, py) ushr 24 and 0xFF) > 0) cnt++
								}
								snapDirectOpaque = cnt
							}
						} finally {
							snapBmp.close()
						}
						readSurface.canvas.clear(0)
						readSurface.canvas.drawImageRect(
							frame.image,
							Rect.makeWH(frame.width.toFloat(), frame.height.toFloat()),
							Rect.makeWH(shadowW.toFloat(), shadowH.toFloat()),
						)
						skia.flush()
						skia.submit(true)
						assertTrue(readSurface.readPixels(outBmp, 0, 0), "Skia OpenGL readPixels failed")
					} finally {
						readSurface.close()
					}
					val errAfterRead = GL11.glGetError()
					val glRenderer = runCatching { GL11.glGetString(GL11.GL_RENDERER) }.getOrNull()
					val glVersion = runCatching { GL11.glGetString(GL11.GL_VERSION) }.getOrNull()
					assertBitmapsMatch(
						"GpuTarget+Skia OpenGL shadowPortrait (nativeOpaque=$nativeOpaqueCount snapDirect=$snapDirectOpaque clearProbe=0x${clearProbePx.toUInt().toString(16)} err1=0x${errAfterTarget.toString(16)} err2=0x${errAfterRead.toString(16)} gl='$glRenderer' '$glVersion')",
						skiaShadowRef,
						outBmp,
						maxChannelDelta = 5,
						maxOutlierFraction = 0.02,
					)
				} finally {
					outBmp.close()
					skiaShadowRef.close()
					target.dispose()
					skia.flush()
				}
			}
		}
	}
}
