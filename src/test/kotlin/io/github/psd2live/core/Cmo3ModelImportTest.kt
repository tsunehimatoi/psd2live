package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.document.*
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.rig.model.*
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasState

class Cmo3ModelImportTest {

	@Test
	fun physicsVerticalSourceRoundTripsThroughCmo3Import() {
		val parameters = listOf("ParamInX", "ParamInY", "ParamInAngle", "ParamOutX", "ParamOutY", "ParamOutAngle")
			.map { Parameter(ParameterId(it), it, -30f, 30f, 0f) }
		val mesh = DrawableMesh(
			floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val drawable = Drawable(DrawableId("ArtMesh0"), "Quad", null, BlendMode.Normal, emptyList(), mesh, null)
		val puppet = PuppetModel(
			parameters = parameters,
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(drawable),
			rootChildren = listOf(OrgChild.Drawable(drawable.id)),
			rootPartId = null,
			canvasWidth = 64f,
			canvasHeight = 64f,
		)
		val rgba = ByteArray(32 * 32 * 4) { 255.toByte() }
		val png = PngCodec.write(RasterImage(32, 32, rgba))
		val model = Cmo3Conversion.freshCmo3(
			RigIrMapper.toIr(puppet),
			listOf(Cmo3Conversion.AtlasPage(png, 32, 32)),
			mapOf("ArtMesh0" to 0),
			"Vertical Physics",
			0L,
			0,
		).model

		val expected = RigPhysicsEdit(
			id = "PhysicsXYZ",
			name = "Vertical Bounce",
			inputs = listOf(
				PhysicsInput("ParamInX", weight = 50f, type = PhysicsSourceType.X, reflect = false),
				PhysicsInput("ParamInY", weight = 75f, type = PhysicsSourceType.Y, reflect = true),
				PhysicsInput("ParamInAngle", weight = 100f, type = PhysicsSourceType.ANGLE, reflect = false),
			),
			outputs = listOf(
				PhysicsOutput("ParamOutX", vertex = 1, scale = 2.25f, weight = 80f, type = PhysicsSourceType.X, reflect = false),
				PhysicsOutput("ParamOutY", vertex = 1, scale = 3.75f, weight = 90f, type = PhysicsSourceType.Y, reflect = true),
				PhysicsOutput("ParamOutAngle", vertex = 1, scale = 4.5f, weight = 100f, type = PhysicsSourceType.ANGLE, reflect = false),
			),
			segments = listOf(PhysicsSegment(length = 10f, mobility = 0.9f, delay = 0.9f, acceleration = 1.2f)),
			normalization = PhysicsNormalization(-10f, 0f, 10f, -10f, 0f, 10f),
		)
		Cmo3PhysicsInjector.inject(model.root as CModelSource, listOf(expected))
		val bytes = Cmo3.write(model)

		val doc = Cmo3ModelImport.read(bytes)
		val imported = doc.physics.single()
		assertEquals(expected.id, imported.id)
		assertEquals(expected.name, imported.name)
		assertEquals(expected.inputs, imported.inputs)
		assertEquals(expected.outputs, imported.outputs)

		val lazy = Cmo3ModelImport.prepareLazyScene(bytes)
		val prepared = lazy.config.rigEdits.physicsEdits.single()
		assertEquals(expected.inputs, prepared.inputs)
		assertEquals(expected.outputs, prepared.outputs)
	}

	@Test
	fun layersRasterizesTexturedQuadWithoutSharedEdgeCracksOrBufferedImageDecode() {
		// 64x64 atlas with a 32x32 4-quadrant colored tile at [16, 48) x [16, 48).
		val atlasRgba = ByteArray(64 * 64 * 4)
		for (y in 16 until 48) {
			for (x in 16 until 48) {
				val (r, g, b, a) = when {
					x < 32 && y < 32 -> intArrayOf(220, 40, 30, 255)   // top-left: red
					x >= 32 && y < 32 -> intArrayOf(30, 200, 50, 255)  // top-right: green
					x < 32 && y >= 32 -> intArrayOf(40, 60, 230, 255)  // bottom-left: blue
					else -> intArrayOf(240, 210, 20, 180)              // bottom-right: semi-transparent yellow
				}
				val o = (y * 64 + x) * 4
				atlasRgba[o] = r.toByte()
				atlasRgba[o + 1] = g.toByte()
				atlasRgba[o + 2] = b.toByte()
				atlasRgba[o + 3] = a.toByte()
			}
		}
		// Encode via ImageIO to exercise PNG scanline filters (Sub/Up/Paeth) and ancillary chunks.
		val png = encodeWithImageIO(64, 64, atlasRgba)
		val page = AtlasPage.fromEncodedPng(png)
		val mesh = DrawableMesh(
			positions = floatArrayOf(10f, 20f, 42f, 20f, 42f, 52f, 10f, 52f),
			uvs = floatArrayOf(
				16f / 64f, 16f / 64f,
				48f / 64f, 16f / 64f,
				48f / 64f, 48f / 64f,
				16f / 64f, 48f / 64f,
			),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val drawable = Drawable(DrawableId("Quad0"), "Quad0", null, BlendMode.Normal, emptyList(), mesh, null)
		val doc = Cmo3ModelImport.Document(
			puppet = PuppetModel(emptyList(), emptyList(), emptyList(), listOf(drawable), listOf(OrgChild.Drawable(drawable.id)), null, canvasWidth = 64f, canvasHeight = 64f),
			atlas = PackedAtlas(listOf(page), emptyMap()),
			pages = mapOf("Quad0" to 0),
			physics = emptyList(),
			fps = null,
		)

		val layers = Cmo3ModelImport.layers(doc, mapOf("Quad0" to "layer_quad"))
		assertEquals(1, layers.size)
		assertFalse(page.hasDecodedImage, "layers() must not materialize or retain a BufferedImage on AtlasPage")

		val raster = layers.single().raster
		assertEquals(32, raster.width)
		assertEquals(32, raster.height)

		// Every pixel in the 32x32 quad (including along the shared diagonal x == y) must be populated with exact color.
		for (y in 0 until 32) {
			for (x in 0 until 32) {
				val (er, eg, eb, ea) = when {
					x < 16 && y < 16 -> intArrayOf(220, 40, 30, 255)
					x >= 16 && y < 16 -> intArrayOf(30, 200, 50, 255)
					x < 16 && y >= 16 -> intArrayOf(40, 60, 230, 255)
					else -> intArrayOf(240, 210, 20, 180)
				}
				val o = (y * 32 + x) * 4
				assertEquals(er, raster.rgba[o].toInt() and 0xFF, "R mismatch at ($x,$y)")
				assertEquals(eg, raster.rgba[o + 1].toInt() and 0xFF, "G mismatch at ($x,$y)")
				assertEquals(eb, raster.rgba[o + 2].toInt() and 0xFF, "B mismatch at ($x,$y)")
				assertEquals(ea, raster.rgba[o + 3].toInt() and 0xFF, "A mismatch at ($x,$y)")
			}
		}
	}

	@Test
	fun layersRasterizesSingleTriangleAndLeavesExteriorTransparent() {
		val atlasRgba = ByteArray(32 * 32 * 4)
		for (i in 0 until 32 * 32) {
			val o = i * 4
			atlasRgba[o] = 120.toByte()
			atlasRgba[o + 1] = 180.toByte()
			atlasRgba[o + 2] = 240.toByte()
			atlasRgba[o + 3] = 255.toByte()
		}
		val page = AtlasPage.fromEncodedPng(PngCodec.write(RasterImage(32, 32, atlasRgba)))
		// Right triangle covering upper-left half of [0, 20] x [0, 20]
		val mesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 20f, 0f, 0f, 20f),
			uvs = floatArrayOf(0f, 0f, 20f / 32f, 0f, 0f, 20f / 32f),
			indices = intArrayOf(0, 1, 2),
		)
		val drawable = Drawable(DrawableId("Tri0"), "Tri0", null, BlendMode.Normal, emptyList(), mesh, null)
		val doc = Cmo3ModelImport.Document(
			puppet = PuppetModel(emptyList(), emptyList(), emptyList(), listOf(drawable), listOf(OrgChild.Drawable(drawable.id)), null, canvasWidth = 32f, canvasHeight = 32f),
			atlas = PackedAtlas(listOf(page), emptyMap()),
			pages = mapOf("Tri0" to 0),
			physics = emptyList(),
			fps = null,
		)

		val raster = Cmo3ModelImport.layers(doc, mapOf("Tri0" to "layer_tri")).single().raster
		assertEquals(20, raster.width)
		assertEquals(20, raster.height)

		// Interior pixel (3, 3): strictly inside triangle (x + y < 20)
		val inside = (3 * 20 + 3) * 4
		assertEquals(120, raster.rgba[inside].toInt() and 0xFF)
		assertEquals(180, raster.rgba[inside + 1].toInt() and 0xFF)
		assertEquals(240, raster.rgba[inside + 2].toInt() and 0xFF)
		assertEquals(255, raster.rgba[inside + 3].toInt() and 0xFF)

		// Exterior pixel (17, 17): strictly outside triangle (x + y > 20)
		val outside = (17 * 20 + 17) * 4
		assertEquals(0, raster.rgba[outside + 3].toInt() and 0xFF)

		var opaqueCount = 0
		for (i in 0 until 20 * 20) {
			if ((raster.rgba[i * 4 + 3].toInt() and 0xFF) > 0) opaqueCount++
		}
		assertTrue(opaqueCount in 190..210, "Expected ~200 filled pixels in half of 20x20 square, got $opaqueCount")
	}

	@Test
	fun layersHandlesRotatedUvsAndPremultipliedAlphaEdgeFiltering() {
		// 16x16 atlas: left half opaque pure red (255,0,0,255), right half transparent black (0,0,0,0).
		val atlasRgba = ByteArray(16 * 16 * 4)
		for (y in 0 until 16) {
			for (x in 0 until 8) {
				val o = (y * 16 + x) * 4
				atlasRgba[o] = 255.toByte()
				atlasRgba[o + 3] = 255.toByte()
			}
		}
		val page = AtlasPage.fromEncodedPng(PngCodec.write(RasterImage(16, 16, atlasRgba)))
		// Map atlas rotated 90 degrees onto a 32x32 canvas (2x upscaled, forcing bilinear interpolation across alpha edge).
		// Canvas top-left (0,0) -> UV (0,1), top-right (32,0) -> UV (0,0), bottom-right (32,32) -> UV (1,0), bottom-left (0,32) -> UV (1,1).
		// Atlas left half (u < 0.5) maps to canvas top half (y < 16).
		val mesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 32f, 0f, 32f, 32f, 0f, 32f),
			uvs = floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f, 1f, 1f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val drawable = Drawable(DrawableId("Rot0"), "Rot0", null, BlendMode.Normal, emptyList(), mesh, null)
		// 1) Rotated 90-degree UV tile bounded by uvMaxTexelSpan (32x32 canvas -> 16x16 raster).
		val docBounded = Cmo3ModelImport.Document(
			puppet = PuppetModel(emptyList(), emptyList(), emptyList(), listOf(drawable), listOf(OrgChild.Drawable(drawable.id)), null, canvasWidth = 32f, canvasHeight = 32f),
			atlas = PackedAtlas(listOf(page), emptyMap()),
			pages = mapOf("Rot0" to 0),
			physics = emptyList(),
			fps = null,
		)
		val rasterBounded = Cmo3ModelImport.layers(docBounded, mapOf("Rot0" to "layer_rot")).single().raster
		assertEquals(16, rasterBounded.width)
		assertEquals(16, rasterBounded.height)

		val topOffset = (2 * 16 + 8) * 4
		assertEquals(255, rasterBounded.rgba[topOffset].toInt() and 0xFF)
		assertEquals(0, rasterBounded.rgba[topOffset + 1].toInt() and 0xFF)
		assertEquals(0, rasterBounded.rgba[topOffset + 2].toInt() and 0xFF)
		assertEquals(255, rasterBounded.rgba[topOffset + 3].toInt() and 0xFF)

		val botOffset = (13 * 16 + 8) * 4
		assertEquals(0, rasterBounded.rgba[botOffset + 3].toInt() and 0xFF)

		// 2) Density-scaled 32x32 raster over 16x16 atlas forces bilinear sampling across the opaque/transparent boundary.
		val docScaled = docBounded.copy(densityByDrawableId = mapOf("Rot0" to (1f to 1f)))
		val rasterScaled = Cmo3ModelImport.layers(docScaled, mapOf("Rot0" to "layer_rot")).single().raster
		assertEquals(32, rasterScaled.width)
		assertEquals(32, rasterScaled.height)

		var semiTransparentCount = 0
		for (i in 0 until rasterScaled.width * rasterScaled.height) {
			val a = rasterScaled.rgba[i * 4 + 3].toInt() and 0xFF
			if (a in 1..254) semiTransparentCount++
			if (a > 0) {
				val r = rasterScaled.rgba[i * 4].toInt() and 0xFF
				val g = rasterScaled.rgba[i * 4 + 1].toInt() and 0xFF
				val b = rasterScaled.rgba[i * 4 + 2].toInt() and 0xFF
				assertTrue(abs(255 - r) <= 1 && g == 0 && b == 0, "Premultiplied bilinear must preserve pure red at alpha=$a, got ($r,$g,$b)")
			}
		}
		assertTrue(semiTransparentCount > 0, "Expected bilinear semi-transparent transition pixels along alpha edge")
	}

	@Test
	fun layersDecodesRgbOpaquePngAndAlreadyDecodedAtlasPage() {
		// Color type 2 (RGB, no alpha channel) PNG encoded by ImageIO (TYPE_INT_RGB).
		val rgbImg = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB).apply {
			for (y in 0 until 16) for (x in 0 until 16) setRGB(x, y, 0x336699)
		}
		val rgbPng = ByteArrayOutputStream().also { ImageIO.write(rgbImg, "png", it) }.toByteArray()
		val pageRgb = AtlasPage.fromEncodedPng(rgbPng)

		// Already-decoded eager AtlasPage (BufferedImage only, no encoded bytes initially).
		val eagerImg = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB).apply {
			for (y in 0 until 16) for (x in 0 until 16) setRGB(x, y, 0xCC4488BB.toInt())
		}
		val pageEager = AtlasPage(eagerImg)

		val mesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f),
			uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val d0 = Drawable(DrawableId("D0"), "D0", null, BlendMode.Normal, emptyList(), mesh, null)
		val d1 = Drawable(DrawableId("D1"), "D1", null, BlendMode.Normal, emptyList(), mesh, null)
		val doc = Cmo3ModelImport.Document(
			puppet = PuppetModel(emptyList(), emptyList(), emptyList(), listOf(d0, d1), listOf(OrgChild.Drawable(d0.id), OrgChild.Drawable(d1.id)), null, canvasWidth = 16f, canvasHeight = 16f),
			atlas = PackedAtlas(listOf(pageRgb, pageEager), emptyMap()),
			pages = mapOf("D0" to 0, "D1" to 1),
			physics = emptyList(),
			fps = null,
		)

		val layers = Cmo3ModelImport.layers(doc, mapOf("D0" to "l0", "D1" to "l1"))
		assertEquals(2, layers.size)
		assertFalse(pageRgb.hasDecodedImage)
		assertFalse(pageEager.hasCanonicalPng)

		val p0 = (8 * 16 + 8) * 4
		assertEquals(0x33, layers[0].raster.rgba[p0].toInt() and 0xFF)
		assertEquals(0x66, layers[0].raster.rgba[p0 + 1].toInt() and 0xFF)
		assertEquals(0x99, layers[0].raster.rgba[p0 + 2].toInt() and 0xFF)
		assertEquals(0xFF, layers[0].raster.rgba[p0 + 3].toInt() and 0xFF)

		assertEquals(0x44, layers[1].raster.rgba[p0].toInt() and 0xFF)
		assertEquals(0x88, layers[1].raster.rgba[p0 + 1].toInt() and 0xFF)
		assertEquals(0xBB, layers[1].raster.rgba[p0 + 2].toInt() and 0xFF)
		assertEquals(0xCC, layers[1].raster.rgba[p0 + 3].toInt() and 0xFF)
	}

	@Test
	fun generationRestoredReenablesDefaultsWhileKeepingMeshSpacing() {
		val imported = PipelineConfig(
			atlas = AtlasState(mode = AtlasMode.EXTERNAL),
			generateDeformers = false,
			mouthOutlineEnabled = false,
			physicsFrontHair = false,
			motionIdle = false,
			meshSpacing = 52,
		)
		val restored = Cmo3ModelImport.generationRestored(imported)
		val defaults = PipelineConfig()
		assertEquals(defaults.generateDeformers, restored.generateDeformers)
		assertEquals(defaults.mouthOutlineEnabled, restored.mouthOutlineEnabled)
		assertEquals(defaults.physicsFrontHair, restored.physicsFrontHair)
		assertEquals(defaults.motionIdle, restored.motionIdle)
		assertEquals(52, restored.meshSpacing)
	}

	@Test
	fun sharedPhysicsIdsDisambiguateDeterministicallyThroughImportAndExport() {
		assertEquals(listOf("A", "A_2", "B", "A_3"), Cmo3ModelImport.uniqueIds(listOf("A", "A_2", "B", "A")))
		assertEquals(listOf("A", "A_3", "A_2"), Cmo3ModelImport.uniqueIds(listOf("A", "A", "A_2")))

		val parameters = listOf("ParamAngleX", "ParamHairFront", "ParamHairBack").map { Parameter(ParameterId(it), it, -30f, 30f, 0f) }
		val mesh = DrawableMesh(floatArrayOf(0f, 0f, 16f, 0f, 16f, 16f, 0f, 16f), floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), intArrayOf(0, 1, 2, 0, 2, 3))
		val drawable = Drawable(DrawableId("ArtMesh0"), "Square", null, BlendMode.Normal, emptyList(), mesh, null)
		val puppet = PuppetModel(parameters, emptyList(), emptyList(), listOf(drawable), listOf(OrgChild.Drawable(drawable.id)), null, canvasWidth = 16f, canvasHeight = 16f)
		val png = PngCodec.write(RasterImage(16, 16, ByteArray(16 * 16 * 4) { 255.toByte() }))
		val model = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(puppet), listOf(Cmo3Conversion.AtlasPage(png, 16, 16)), mapOf("ArtMesh0" to 0), "Shared IDs", 0L, 0).model
		Cmo3PhysicsInjector.inject(
			model.root as CModelSource,
			listOf(
				RigPhysicsEdit("PhysicsSetting1", "Hair front", listOf(PhysicsInput("ParamAngleX")), listOf(PhysicsOutput("ParamHairFront"))),
				RigPhysicsEdit("PhysicsSetting1", "Hair back", listOf(PhysicsInput("ParamAngleX")), listOf(PhysicsOutput("ParamHairBack"))),
			),
		)
		val bytes = Cmo3.write(model)
		val lazy = Cmo3ModelImport.prepareLazyScene(bytes, config = PipelineConfig(atlasSize = 64))
		val physics = lazy.config.rigEdits.physicsEdits
		assertEquals(listOf("PhysicsSetting1" to "Hair front", "PhysicsSetting1_2" to "Hair back"), physics.map { it.id to it.name })
		assertEquals(listOf(listOf("ParamHairFront"), listOf("ParamHairBack")), physics.map { it.outputParameters })
		assertEquals(physics, Cmo3ModelImport.read(bytes).physics, "reopened project reads the same IDs")
		val (preview, _) = PSD2LivePipeline().buildPreviewFromScene(
			lazy.assets, lazy.scene, lazy.atlas, lazy.config.rigEdits, lazy.config, source = lazy.source,
		)
		val ir = RigIrCompiler.compile(preview)
		assertEquals(listOf("PhysicsSetting1", "PhysicsSetting1_2"), ir.physics.groups.map { it.id }, "exports keep the IDs apart")
	}

	@Test
	fun lazySceneRoundTripPreservesCanvasMetricsExtensionsAndPartDrawOrderChannels() {
		val pNormal = Parameter(ParameterId("ParamMove"), "Move", -1f, 1f, 0f, ParameterKind.NORMAL, keys = listOf(-1f, 0f, 1f))
		val pBlend = Parameter(ParameterId("ParamShape"), "Shape", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE, keys = listOf(0f, 1f))
		val warp = Deformer.Warp(
			id = DeformerId("WarpA"),
			name = "WarpA",
			parent = null,
			partId = PartId("PartIso"),
			rows = 1,
			columns = 1,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), WarpLatticeForm(floatArrayOf(0f, 0f, 64f, 0f, 0f, 64f, 64f, 64f))))),
			multiplyColor = ColorRgb(0.8f, 0.7f, 0.6f),
			screenColor = ColorRgb(0.1f, 0.2f, 0.3f),
			isEnabled = false,
			blendShapes = listOf(
				BlendShapeBinding(
					parameterId = pBlend.id,
					keys = floatArrayOf(0f, 1f),
					neutralIndex = 0,
					forms = listOf(
						null,
						WarpForm(
							controlPoints = floatArrayOf(2f, 0f, 66f, 0f, 2f, 64f, 66f, 64f),
							opacity = 0.9f,
							multiplyColor = ColorRgb(0.8f, 0.7f, 0.6f),
							screenColor = ColorRgb(0.1f, 0.2f, 0.3f),
						),
					),
				),
			),
		)
		val meshA = DrawableMesh(
			floatArrayOf(8f, 8f, 40f, 8f, 40f, 40f, 8f, 40f),
			floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val drawable = Drawable(
			id = DrawableId("ArtMeshExt"),
			name = "ArtMeshExt",
			parentDeformerId = warp.id,
			blendMode = BlendMode.Additive,
			maskedBy = emptyList(),
			mesh = meshA,
			geometryGrid = KeyformGrid(
				axes = listOf(KeyformAxis(pNormal.id, floatArrayOf(-1f, 0f, 1f))),
				cells = listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-4f, 0f, -4f, 0f, -4f, 0f, -4f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(8))),
					KeyformCell(intArrayOf(2), MeshDeltaForm(floatArrayOf(4f, 0f, 4f, 0f, 4f, 0f, 4f, 0f))),
				),
			),
			drawOrder = 520f,
			opacity = 0.85f,
			multiplyColor = ColorRgb(0.9f, 0.5f, 0.4f),
			screenColor = ColorRgb(0.05f, 0.15f, 0.25f),
			alphaBlendMode = AlphaBlendMode.Atop,
			culling = true,
			blendShapes = listOf(
				BlendShapeBinding(
					parameterId = pBlend.id,
					keys = floatArrayOf(0f, 1f),
					neutralIndex = 0,
					forms = listOf(
						null,
						MeshForm(
							positionDeltas = floatArrayOf(0f, 3f, 0f, 3f, 0f, 3f, 0f, 3f),
							drawOrder = 410f,
							opacity = 0.7f,
							multiplyColor = ColorRgb(0.9f, 0.5f, 0.4f),
							screenColor = ColorRgb(0.05f, 0.15f, 0.25f),
						),
					),
				),
			),
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain(warp.id),
					weights = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					id = "Seam0",
				),
			),
		)
		val partDrawOrderGrid = KeyformGrid<ChannelValue>(
			axes = listOf(KeyformAxis(pNormal.id, floatArrayOf(-1f, 0f, 1f))),
			cells = listOf(
				KeyformCell(intArrayOf(0), ChannelValue.Scalar(450f)),
				KeyformCell(intArrayOf(1), ChannelValue.Scalar(510f)),
				KeyformCell(intArrayOf(2), ChannelValue.Scalar(580f)),
			),
		)
		val part = Part(
			id = PartId("PartIso"),
			name = "IsolatedPart",
			children = listOf(OrgChild.Drawable(drawable.id)),
			groupMode = PartGroupMode.Isolated,
			drawOrder = 510,
			channelGrids = ChannelGrids(mapOf(FormChannel.DRAW_ORDER to partDrawOrderGrid)),
			composite = PartComposite(
				blendMode = BlendMode.Multiply,
				opacity = 0.75f,
				multiplyColor = ColorRgb(0.95f, 0.85f, 0.75f),
			),
		)
		val puppet = PuppetModel(
			parameters = listOf(pNormal, pBlend),
			parts = listOf(part),
			deformers = listOf(warp),
			drawables = listOf(drawable),
			rootChildren = listOf(OrgChild.Part(part.id)),
			rootPartId = null,
			canvasWidth = 256f,
			canvasHeight = 320f,
			worldOriginX = 96f,
			worldOriginY = -140f,
			pixelsPerUnit = 100f,
			runtimeTarget = RuntimeTarget.Cubism50,
		).withDerivedRenderRoot()

		val pageAssetId = io.github.psd2live.document.asset.AssetId("page_0")
		val scene = io.github.psd2live.core.scene.SceneStateMapper.fromExternalPuppet(
			puppet = puppet,
			pageAssetIds = listOf(pageAssetId),
			pageIndexByDrawableId = mapOf(drawable.id.raw to 0),
			pageDimensions = listOf(64 to 64),
		)
		val roundTrippedScene = io.github.psd2live.document.scene.SceneStateCodec.decode(
			io.github.psd2live.document.scene.SceneStateCodec.encode(scene),
		)
		val restored = io.github.psd2live.core.scene.SceneStateMapper.toPuppetModel(roundTrippedScene)

		assertEquals(96f, restored.worldOriginX)
		assertEquals(-140f, restored.worldOriginY)
		assertEquals(100f, restored.pixelsPerUnit)
		assertEquals(listOf(-1f, 0f, 1f), restored.parameters.first { it.id == pNormal.id }.keys)
		assertEquals(listOf(0f, 1f), restored.parameters.first { it.id == pBlend.id }.keys)

		val restoredPart = restored.parts.single()
		assertEquals(PartGroupMode.Isolated, restoredPart.groupMode)
		assertEquals(510, restoredPart.drawOrder)
		assertEquals(part.composite, restoredPart.composite)
		val restoredDoGrid = restoredPart.channelGrids[FormChannel.DRAW_ORDER]
		assertTrue(restoredDoGrid != null && restoredDoGrid.cells.size == 3, "Part DRAW_ORDER channel must survive SceneState round-trip")

		val restoredWarp = restored.deformers.single() as Deformer.Warp
		assertEquals(warp.multiplyColor, restoredWarp.multiplyColor)
		assertEquals(warp.screenColor, restoredWarp.screenColor)
		assertFalse(restoredWarp.isEnabled)
		assertEquals(1, restoredWarp.blendShapes.size)

		val restoredMesh = restored.drawables.single()
		assertEquals(drawable.multiplyColor, restoredMesh.multiplyColor)
		assertEquals(drawable.screenColor, restoredMesh.screenColor)
		assertEquals(AlphaBlendMode.Atop, restoredMesh.alphaBlendMode)
		assertTrue(restoredMesh.culling)
		assertEquals(1, restoredMesh.blendShapes.size)
		assertEquals(410f, restoredMesh.blendShapes.single().forms[1]?.drawOrder)
		assertEquals(1, restoredMesh.influences.size)
		assertEquals("Seam0", restoredMesh.influences.single().id)
	}

	private fun encodeWithImageIO(width: Int, height: Int, rgba: ByteArray): ByteArray {
		val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
		for (y in 0 until height) {
			for (x in 0 until width) {
				val o = (y * width + x) * 4
				val r = rgba[o].toInt() and 0xFF
				val g = rgba[o + 1].toInt() and 0xFF
				val b = rgba[o + 2].toInt() and 0xFF
				val a = rgba[o + 3].toInt() and 0xFF
				img.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
			}
		}
		return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
	}
}
