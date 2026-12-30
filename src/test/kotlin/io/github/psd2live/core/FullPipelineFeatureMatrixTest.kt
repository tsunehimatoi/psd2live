package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.*
import io.github.psd2live.document.art.*
import io.github.psd2live.document.asset.*
import io.github.psd2live.document.atlas.*
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.FrameSpec
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.compile.render.IrColors
import io.github.psd2live.format.compile.render.SoftwareRasterizer
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.*
import io.github.psd2live.rig.model.*
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.targets.runtime.P2lrtTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full-pipeline, error-amplifying CI showcase tests exercising the entire authoring, `.psd2live` v3
 * persistence, export, evaluation, and CPU/GPU rendering stack end-to-end:
 *
 * 1. [cubism5FullPipelineRoundTripAndGpuParity]: Cubism 5.0 full-feature rig through
 *    `PuppetModel -> freshCmo3 -> Cmo3ModelImport.prepareLazyScene -> .psd2live v3 save/open ->
 *    WorkspacePreviewBuilder -> Moc3Target + P2lrtTarget + Cmo3Target -> multi-pose eval parity
 *    (Orig IR == Reimported MOC3 == Rust P2LRT) + multi-viewport CPU/GPU pixel parity`.
 * 2. [extendedP2lrtFullPipelineThroughProjectV3AndGpuParity]: Extended `.p2lrt` features (`Bone`
 *    hierarchy, `SKIN_DQS`/`SKIN_LBS`/`WEIGHTED_SUM` + `IntensityModulator`, `SurfaceSlice` alone /
 *    mixed / nested in `Isolated` offscreen groups, `maskedByParts`, `HitArea`) through
 *    `SceneState -> .psd2live v3 save/open -> WorkspacePreviewBuilder -> P2lrtTarget -> Rust eval
 *    + multi-viewport CPU/GPU pixel parity`.
 */
class FullPipelineFeatureMatrixTest {
	@TempDir lateinit var tempDir: Path

	private fun loadRuntime(): P2lRuntime {
		val requireNative = System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1"
		val rt = P2lRuntime.load()
		if (rt == null || !rt.gpuSupported) {
			check(!requireNative) { "Native p2l_runtime with GPU support is required" }
			assumeTrue(false, "Native p2l_runtime GPU support unavailable")
		}
		return checkNotNull(rt)
	}

	private fun solidPage(r: Int, g: Int, b: Int, a: Int = 255, size: Int = 16): Pair<ByteArray, ByteArray> {
		val rgba = ByteArray(size * size * 4)
		var i = 0
		while (i < rgba.size) {
			rgba[i] = r.toByte()
			rgba[i + 1] = g.toByte()
			rgba[i + 2] = b.toByte()
			rgba[i + 3] = a.toByte()
			i += 4
		}
		return PngCodec.write(RasterImage(size, size, rgba)) to rgba
	}

	private fun gradientPage(size: Int = 32): Pair<ByteArray, ByteArray> {
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) {
			for (x in 0 until size) {
				val o = (y * size + x) * 4
				val a = if (x < 2 && y < 2) 0 else (64 + (x + y) * 3).coerceAtMost(255)
				rgba[o] = (20 + x * 7).coerceAtMost(255).toByte()
				rgba[o + 1] = (30 + y * 7).coerceAtMost(255).toByte()
				rgba[o + 2] = (240 - x * 6).coerceAtLeast(0).toByte()
				rgba[o + 3] = a.toByte()
			}
		}
		return PngCodec.write(RasterImage(size, size, rgba)) to rgba
	}

	private fun quadMesh(x: Float, y: Float, w: Float, h: Float, backFacing: Boolean = false): DrawableMesh =
		DrawableMesh(
			positions = floatArrayOf(x, y, x + w, y, x, y + h, x + w, y + h),
			uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
			indices = if (backFacing) intArrayOf(0, 2, 1, 1, 2, 3) else intArrayOf(0, 1, 2, 1, 3, 2),
		)

	private fun saveAndReopen(document: WorkspaceDocument, originalSource: Path, projectId: String): Pair<WorkspaceDocument, RigPreviewModel> = runBlocking {
		val rev = WorkspaceRevisions.of(document)
		val history = WorkspaceHistoryTree(document, rev, rev).state()
		val store = WorkspaceStore(tempDir.resolve("store_$projectId"))
		val archive = tempDir.resolve("$projectId.psd2live")
		ProjectRepository(writeHeadCache = false).save(
			ProjectSaveCapture(
				projectId = projectId,
				history = history,
				presentation = JsonObject(emptyMap()),
				originalSource = originalSource,
				store = store,
				auxiliary = JsonObject(emptyMap()),
			),
			archive,
		)
		val reopened = ProjectRepository().open(archive)
		try {
			val headDoc = reopened.history.head().snapshot
			val preview = WorkspacePreviewBuilder(deferRuntimeBundles = true).build(headDoc)
			headDoc to preview
		} finally {
			runCatching { reopened.store.closeV3Session() }
			runCatching { reopened.transferDirectory().toFile().deleteRecursively() }
		}
	}

	private fun verifyCpuAndGpuParity(
		runtime: P2lRuntime,
		p2lrtBytes: ByteArray,
		pageRgbas: List<Triple<Int, Int, ByteArray>>,
		canvasW: Int,
		canvasH: Int,
		poses: List<Pair<String, Map<String, Float>>>,
		viewports: List<Triple<String, Pair<Int, Int>, FloatArray>>,
		extraFitChecks: (poseName: String, gpuPremul: ByteArray, vw: Int, vh: Int) -> Unit = { _, _, _, _ -> },
	) {
		runtime.load(p2lrtBytes).use { rig ->
			runtime.createSoftwareGpu().use { gpu ->
				// Decode embedded PNG pages directly from the exported .p2lrt so CPU and GPU sample identical pages
				// even after CMO3 atlas packing/reordering.
				val texIds = if (rig.textureCount > 0) {
					IntArray(rig.textureCount) { p ->
						val png = checkNotNull(rig.texturePng(p)) { "Missing embedded PNG for page $p" }
						val img = PngCodec.read(png)
						gpu.uploadTexture(img.rgba, img.width, img.height, format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT, mipmaps = false, filtering = P2lRuntime.GPU_FILTER_BILINEAR)
					}
				} else {
					pageRgbas.map { (pw, ph, rgba) ->
						gpu.uploadTexture(rgba, pw, ph, format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT, mipmaps = false, filtering = P2lRuntime.GPU_FILTER_BILINEAR)
					}.toIntArray()
				}
				gpu.createTarget().use { target ->
					for ((poseName, pose) in poses) {
						rig.set(pose)
						rig.evaluate()
						for ((vpName, dims, vpParams) in viewports) {
							val (vw, vh) = dims
							val (scale, ox, oy) = vpParams
							val cpuPremul = ByteArray(vw * vh * 4)
							assertTrue(rig.render(cpuPremul, vw, vh, transform = floatArrayOf(scale, 0f, 0f, scale, ox, oy), straight = false))
							assertNotNull(target.ensure(vw, vh, samples = 0, scale = 1))
							assertTrue(gpu.drawRig(target, rig, texIds, vw, vh, scale, ox, oy))
							val gpuPremul = checkNotNull(target.readPixels(vw, vh))
							var maxDiff = 0
							var worst = ""
							for (y in 0 until vh) {
								for (x in 0 until vw) {
									val o = (y * vw + x) * 4
									for (c in 0 until 4) {
										val d = abs((cpuPremul[o + c].toInt() and 0xFF) - (gpuPremul[o + c].toInt() and 0xFF))
										if (d > maxDiff) {
											maxDiff = d
											worst = "($x,$y) ch=$c cpu=${cpuPremul[o + c].toInt() and 0xFF} gpu=${gpuPremul[o + c].toInt() and 0xFF}"
										}
									}
								}
							}
							assertTrue(maxDiff <= 2, "GPU vs CPU mismatch on pose=$poseName vp=$vpName: maxDiff=$maxDiff at $worst")
							if (vpName == "fit") extraFitChecks(poseName, gpuPremul, vw, vh)
						}
					}
				}
				texIds.forEach(gpu::freeTexture)
			}
		}
	}

	@Test
	fun cubism5FullPipelineRoundTripAndGpuParity() {
		val runtime = loadRuntime()
		val canvasW = 240
		val canvasH = 160
		val (pngGrad, rgbaGrad) = gradientPage(32)
		val (pngRed, rgbaRed) = solidPage(230, 50, 40)
		val (pngBlue, rgbaBlue) = solidPage(40, 90, 235)
		val (pngGreen, rgbaGreen) = solidPage(50, 200, 90)
		val (pngGlow, rgbaGlow) = solidPage(255, 160, 40)

		val cmo3Pages = listOf(
			Cmo3Conversion.AtlasPage(pngGrad, 32, 32),
			Cmo3Conversion.AtlasPage(pngRed, 16, 16),
			Cmo3Conversion.AtlasPage(pngBlue, 16, 16),
			Cmo3Conversion.AtlasPage(pngGreen, 16, 16),
			Cmo3Conversion.AtlasPage(pngGlow, 16, 16),
		)
		val pageRgbas = listOf(
			Triple(32, 32, rgbaGrad),
			Triple(16, 16, rgbaRed),
			Triple(16, 16, rgbaBlue),
			Triple(16, 16, rgbaGreen),
			Triple(16, 16, rgbaGlow),
		)

		// Parameters covering normal + keys, blend + keys, repeat-wrapping, and limit parameter.
		val pMove = Parameter(ParameterId("ParamMove"), "Move", -1f, 1f, 0f, ParameterKind.NORMAL, keys = listOf(-1f, 0f, 1f))
		val pBlend = Parameter(ParameterId("ParamBlend"), "Blend", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE, keys = listOf(0f, 1f))
		val pLimit = Parameter(ParameterId("ParamLimit"), "Limit", 0f, 1f, 1f, ParameterKind.NORMAL)
		val pRepeat = Parameter(ParameterId("ParamRepeat"), "Repeat", 0f, 10f, 0f, ParameterKind.NORMAL, repeat = true)
		val pPhysOutX = Parameter(ParameterId("ParamPhysOutX"), "PhysOutX", -30f, 30f, 0f)
		val pPhysOutY = Parameter(ParameterId("ParamPhysOutY"), "PhysOutY", -30f, 30f, 0f)
		val pPhysOutA = Parameter(ParameterId("ParamPhysOutA"), "PhysOutA", -30f, 30f, 0f)

		// Nested Deformers: bicubic Warp -> Rotation (baseAngle, flip, colors, blendShape) -> bilinear Warp
		val warpOuter = Deformer.Warp(
			id = DeformerId("WarpOuter"),
			name = "WarpOuter",
			parent = null,
			partId = PartId("PartMain"),
			rows = 1,
			columns = 1,
			isQuadTransform = false,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, -0.0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(6f, 6f, 70f, 6f, 6f, 70f, 70f, 70f))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(8f, 8f, 72f, 8f, 8f, 72f, 72f, 72f))),
					KeyformCell(intArrayOf(2), WarpLatticeForm(floatArrayOf(12f, 10f, 78f, 10f, 12f, 74f, 78f, 74f))),
				),
			),
			multiplyColor = ColorRgb(0.95f, 0.85f, 0.9f),
			screenColor = ColorRgb(0.02f, 0.05f, 0.04f),
			blendShapes = listOf(
				BlendShapeBinding(
					pBlend.id, floatArrayOf(0f, 1f), 0,
					listOf(
						null,
						WarpForm(
							controlPoints = floatArrayOf(10f, 10f, 74f, 10f, 10f, 74f, 74f, 74f),
							opacity = 0.9f,
							multiplyColor = ColorRgb(0.9f, 0.8f, 0.95f),
							screenColor = ColorRgb(0.05f, 0.05f, 0.05f),
						),
					),
				),
			),
		)
		val rotChild = Deformer.Rotation(
			id = DeformerId("RotChild"),
			name = "RotChild",
			parent = warpOuter.id,
			partId = PartId("PartMain"),
			baseAngle = 10f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0.5f, 0.5f, -12f, 0.95f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0.5f, 0.5f, 0f, 1f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(0.5f, 0.5f, 18f, 1.08f)),
				),
			),
			multiplyColor = ColorRgb(0.9f, 0.95f, 0.85f),
			blendShapes = listOf(
				BlendShapeBinding(
					pBlend.id, floatArrayOf(0f, 1f), 0,
					listOf(
						null,
						RotationForm(0.52f, 0.52f, 8f, 1.02f, false, false, 1f, ColorRgb(0.9f, 0.95f, 0.85f), ColorRgb.ScreenIdentity),
					),
				),
			),
		)
		val rotSeamL = Deformer.Rotation(
			id = DeformerId("RotSeamL"), name = "RotSeamL", parent = null, partId = PartId("PartMain"), baseAngle = 0f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(92f, 36f, -15f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(92f, 36f, 0f, 1f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(92f, 36f, 15f, 1f)),
				),
			),
		)
		val rotSeamR = Deformer.Rotation(
			id = DeformerId("RotSeamR"), name = "RotSeamR", parent = null, partId = PartId("PartMain"), baseAngle = 0f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(136f, 36f, 15f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(136f, 36f, 0f, 1f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(136f, 36f, -15f, 1f)),
				),
			),
		)

		// Zone A: Nested deformer mesh (in RotChild local space)
		val mNested = Drawable(
			id = DrawableId("MeshNested"), name = "MeshNested", parentDeformerId = rotChild.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-16f, -16f, 32f, 32f),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-2f, 0f, -2f, 0f, -2f, 0f, -2f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(8))),
					KeyformCell(intArrayOf(2), MeshDeltaForm(floatArrayOf(2f, 1f, 2f, 1f, 2f, 1f, 2f, 1f))),
				),
			),
			drawOrder = 300f, opacity = 0.9f,
			multiplyColor = ColorRgb(0.85f, 0.9f, 1f), screenColor = ColorRgb(0.05f, 0.02f, 0.08f),
			texturePage = 0, userData = "nested-meta",
		)

		// Zone B: Opposing deformers stitched by Glue/Seam (lifted into influences)
		val mSeamL = Drawable(
			id = DrawableId("MeshSeamL"), name = "MeshSeamL", parentDeformerId = rotSeamL.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-14f, -14f, 28f, 28f), geometryGrid = null, drawOrder = 310f, texturePage = 1,
		)
		val mSeamR = Drawable(
			id = DrawableId("MeshSeamR"), name = "MeshSeamR", parentDeformerId = rotSeamR.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-14f, -14f, 28f, 28f), geometryGrid = null, drawOrder = 311f, texturePage = 2,
		)

		// Zone C: Error-amplifying Cubism 5.0 BlendShape DrawOrder Flip (Red 400 vs Blue 390 -> 490) + BlendWeightLimit
		val mFlipRed = Drawable(
			id = DrawableId("MeshFlipRed"), name = "MeshFlipRed", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(166f, 14f, 34f, 34f), geometryGrid = null, drawOrder = 400f, texturePage = 1,
		)
		val mFlipBlue = Drawable(
			id = DrawableId("MeshFlipBlue"), name = "MeshFlipBlue", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(166f, 14f, 34f, 34f), geometryGrid = null, drawOrder = 390f, texturePage = 2,
			blendShapes = listOf(
				BlendShapeBinding(
					parameterId = pBlend.id, keys = floatArrayOf(0f, 1f), neutralIndex = 0,
					forms = listOf(
						null,
						MeshForm(FloatArray(8), drawOrder = 490f, opacity = 1f, multiplyColor = ColorRgb.MultiplyIdentity, screenColor = ColorRgb.ScreenIdentity),
					),
					limits = listOf(
						BlendWeightLimit(pLimit.id, listOf(BlendWeightLimitPoint(0f, 0f), BlendWeightLimitPoint(1f, 1f))),
					),
				),
			),
		)

		// Zone D: Premultiplied Cubism Additive over alpha=0 transparent canvas
		val mGlow = Drawable(
			id = DrawableId("MeshGlow"), name = "MeshGlow", parentDeformerId = null,
			blendMode = BlendMode.AdditivePremultiplied, maskedBy = emptyList(),
			mesh = quadMesh(10f, 92f, 24f, 24f), geometryGrid = null, drawOrder = 410f, opacity = 0.85f, texturePage = 4,
		)

		// Zone E: Disjoint masks + back-facing culled mask + invertMask + front/back culling
		val mMaskL = Drawable(DrawableId("MeshMaskL"), "MeshMaskL", null, BlendMode.Normal, emptyList(), quadMesh(48f, 90f, 26f, 44f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mMaskR = Drawable(DrawableId("MeshMaskR"), "MeshMaskR", null, BlendMode.Normal, emptyList(), quadMesh(92f, 90f, 26f, 44f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mMaskCull = Drawable(DrawableId("MeshMaskCull"), "MeshMaskCull", null, BlendMode.Normal, emptyList(), quadMesh(46f, 88f, 74f, 48f, backFacing = true), null, drawOrder = 200f, culling = true, isVisible = false, texturePage = 1)
		val mMaskedL = Drawable(DrawableId("MeshMaskedL"), "MeshMaskedL", null, BlendMode.Normal, listOf(mMaskL.id, mMaskCull.id), quadMesh(46f, 88f, 34f, 48f), null, drawOrder = 420f, texturePage = 1)
		val mMaskedRInv = Drawable(DrawableId("MeshMaskedRInv"), "MeshMaskedRInv", null, BlendMode.Normal, listOf(mMaskR.id, mMaskCull.id), quadMesh(86f, 88f, 36f, 48f), null, drawOrder = 425f, invertMask = true, texturePage = 2)
		val mCullFront = Drawable(DrawableId("MeshCullFront"), "MeshCullFront", null, BlendMode.Normal, emptyList(), quadMesh(132f, 94f, 16f, 20f, backFacing = false), null, drawOrder = 430f, culling = true, texturePage = 3)
		val mCullBack = Drawable(DrawableId("MeshCullBack"), "MeshCullBack", null, BlendMode.Normal, emptyList(), quadMesh(152f, 94f, 16f, 20f, backFacing = true), null, drawOrder = 430f, culling = true, texturePage = 1)

		// Zone F: Isolated offscreen Part with animated DRAW_ORDER + OPACITY channels + PartComposite
		val mIsoChild = Drawable(
			id = DrawableId("MeshIsoChild"), name = "MeshIsoChild", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(182f, 90f, 38f, 38f), geometryGrid = null, drawOrder = 500f, texturePage = 3,
		)
		val partMain = Part(
			id = PartId("PartMain"), name = "Main",
			children = listOf(mNested, mSeamL, mSeamR, mFlipRed, mFlipBlue, mGlow, mMaskL, mMaskR, mMaskCull, mMaskedL, mMaskedRInv, mCullFront, mCullBack).map { OrgChild.Drawable(it.id) },
		)
		val partIso = Part(
			id = PartId("PartIso"), name = "Isolated",
			children = listOf(OrgChild.Drawable(mIsoChild.id)),
			groupMode = PartGroupMode.Isolated,
			drawOrder = 515,
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.4f)),
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.75f)),
							KeyformCell(intArrayOf(2), ChannelValue.Scalar(1f)),
						),
					),
					FormChannel.DRAW_ORDER to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(460f)),
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(515f)),
							KeyformCell(intArrayOf(2), ChannelValue.Scalar(590f)),
						),
					),
				),
			),
			composite = PartComposite(
				blendMode = BlendMode.Multiply,
				opacity = 0.75f,
				multiplyColor = ColorRgb(0.95f, 0.85f, 0.8f),
				screenColor = ColorRgb(0.02f, 0.04f, 0.06f),
			),
		)

		val rawPuppet = PuppetModel(
			parameters = listOf(pMove, pBlend, pLimit, pRepeat, pPhysOutX, pPhysOutY, pPhysOutA),
			parts = listOf(partMain, partIso),
			deformers = listOf(warpOuter, rotChild, rotSeamL, rotSeamR),
			drawables = listOf(mNested, mSeamL, mSeamR, mFlipRed, mFlipBlue, mGlow, mMaskL, mMaskR, mMaskCull, mMaskedL, mMaskedRInv, mCullFront, mCullBack, mIsoChild),
			rootChildren = listOf(OrgChild.Part(partMain.id), OrgChild.Part(partIso.id)),
			rootPartId = null,
			glues = listOf(Glue(DrawableId("MeshSeamL"), DrawableId("MeshSeamR"), listOf(GluePair(1, 0, 0.6f, 0.4f), GluePair(3, 2, 0.4f, 0.6f)), id = "SeamLR")),
			parameterLinks = listOf(ParameterLink(pMove.id, pRepeat.id)),
			parameterTree = listOf(ParameterNode.Group(ParameterGroupId("GrpMain"), "Main", true, listOf(ParameterNode.Param(pMove.id), ParameterNode.Param(pBlend.id)))),
			canvasWidth = canvasW.toFloat(),
			canvasHeight = canvasH.toFloat(),
			worldOriginX = 92f,
			worldOriginY = -114f,
			pixelsPerUnit = 120f,
			runtimeTarget = RuntimeTarget.Cubism53,
		).withDerivedRenderRoot()

		val liftedIr = RigIrMapper.toIr(rawPuppet)
		val bindings = liftedIr.meshes.associate { it.id to it.page.coerceAtLeast(0) }

		// Step 1: Write fresh CMO3 with multi-axis X/Y/Angle physics + duplicate IDs
		val fresh = Cmo3Conversion.freshCmo3(liftedIr, cmo3Pages, bindings, "full_c5", 0L, 0).model
		val physicsEdits = listOf(
			RigPhysicsEdit(
				id = "PhysDup", name = "HairXYZ",
				inputs = listOf(
					PhysicsInput("ParamMove", 50f, PhysicsSourceType.X, false),
					PhysicsInput("ParamMove", 75f, PhysicsSourceType.Y, true),
					PhysicsInput("ParamRepeat", 100f, PhysicsSourceType.ANGLE, false),
				),
				outputs = listOf(
					PhysicsOutput("ParamPhysOutX", 1, 2.25f, 80f, PhysicsSourceType.X, false),
					PhysicsOutput("ParamPhysOutY", 1, 3.5f, 90f, PhysicsSourceType.Y, true),
					PhysicsOutput("ParamPhysOutA", 1, 4.5f, 100f, PhysicsSourceType.ANGLE, false),
				),
				segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
				normalization = PhysicsNormalization(-10f, 0f, 10f, -10f, 0f, 10f),
			),
			RigPhysicsEdit(
				id = "PhysDup", name = "HairSecondary",
				inputs = listOf(PhysicsInput("ParamMove", 100f, PhysicsSourceType.ANGLE, false)),
				outputs = listOf(PhysicsOutput("ParamPhysOutA", 1, 2.0f, 50f, PhysicsSourceType.ANGLE, false)),
				segments = listOf(PhysicsSegment(12f, 0.85f, 0.9f, 1.1f)),
			),
		)
		Cmo3PhysicsInjector.inject(fresh.root as CModelSource, physicsEdits, fps = 60)
		val cmo3Path = tempDir.resolve("full_c5.cmo3")
		val cmo3Bytes = Cmo3.write(fresh)
		Files.write(cmo3Path, cmo3Bytes)

		// Step 2: Import via single-source lazy CMO3 -> WorkspaceDocument -> .psd2live v3 save/reopen -> preview
		val lazyImport = Cmo3ModelImport.prepareLazyScene(cmo3Bytes, folderName = "full_c5.cmo3", sourceUri = "full_c5.cmo3", config = PipelineConfig(hairSimulationFront = false, hairSimulationBack = false))
		val doc = WorkspaceDocument(
			source = lazyImport.source.withAssets(lazyImport.assets),
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay(
				physicsEdits = lazyImport.physics,
				physicsOrder = lazyImport.physics.map { it.id },
				physicsFps = lazyImport.fps ?: RigEditOverlay.UNLIMITED_FPS,
				modifierStack = RigModifierStack().toJson(),
			),
			settings = WorkspaceSettingsCodec.encode(lazyImport.config),
			meshOverrides = emptyMap(),
			layout = WorkspaceLayout.Empty,
			assets = lazyImport.assets,
			scene = lazyImport.scene,
			atlas = lazyImport.atlas,
		)
		val (reopenedDoc, reopenedPreview) = saveAndReopen(doc, cmo3Path, "full_c5")

		// Verify SceneState & PuppetModel round-trip fidelity
		assertEquals(92f, reopenedDoc.scene.worldOriginX)
		assertEquals(-114f, reopenedDoc.scene.worldOriginY)
		assertEquals(120f, reopenedDoc.scene.pixelsPerUnit)
		assertEquals(listOf("PhysDup", "PhysDup_2"), reopenedDoc.rigEdits.physicsEdits.map { it.id })
		val rtPuppet = reopenedPreview.rig.puppet
		assertEquals(92f, rtPuppet.worldOriginX)
		assertEquals(-114f, rtPuppet.worldOriginY)
		assertEquals(120f, rtPuppet.pixelsPerUnit)
		assertEquals(ParameterKind.BLEND_SHAPE, rtPuppet.parameters.first { it.id == pBlend.id }.kind)
		assertTrue(rtPuppet.parameters.first { it.id == pRepeat.id }.repeat)
		val rtIso = rtPuppet.parts.first { it.id == partIso.id }
		assertEquals(PartGroupMode.Isolated, rtIso.groupMode)
		val rtDoGrid = assertNotNull(rtIso.channelGrids[FormChannel.DRAW_ORDER], "Part DRAW_ORDER channel must survive .psd2live v3 round-trip")
		assertEquals(listOf(460f, 515f, 590f), rtDoGrid.cells.map { (it.form as ChannelValue.Scalar).value })
		assertEquals(490f, rtPuppet.drawables.first { it.id == mFlipBlue.id }.blendShapes.single().forms[1]?.drawOrder)
		assertTrue(rtPuppet.drawables.first { it.id == mSeamL.id }.influences.isNotEmpty(), "Seam influence must survive .psd2live v3 round-trip")

		// Step 3: Export ALL THREE targets (MOC3, P2LRT, CMO3)
		val mocDir = Files.createDirectories(tempDir.resolve("out_moc3"))
		val p2lrtDir = Files.createDirectories(tempDir.resolve("out_p2lrt"))
		val cmo3OutDir = Files.createDirectories(tempDir.resolve("out_cmo3"))
		ExportService.writeStaged(reopenedPreview, Moc3Target, ExportService.options(Moc3Target, "model", reopenedPreview.config), mocDir)
		ExportService.writeStaged(reopenedPreview, P2lrtTarget, ExportOptions("model", settings = mapOf("advanced" to "false")), p2lrtDir)
		ExportService.writeStaged(reopenedPreview, Cmo3Target(), ExportOptions("model"), cmo3OutDir)

		val exportedMoc = Moc3Import.fromMocDocument(Moc3.read(Files.readAllBytes(mocDir.resolve("model.moc3"))), null)
		val exportedP2lrtBytes = Files.readAllBytes(p2lrtDir.resolve("model.p2lrt"))
		val reimportedCmo3 = Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(cmo3OutDir.resolve("model.cmo3"))).root as CModelSource)
		assertEquals(120f, exportedMoc.canvas.pixelsPerUnit)
		assertEquals(120f, reimportedCmo3.canvas.pixelsPerUnit)
		assertEquals(92f, exportedMoc.canvas.originX)
		assertEquals(-114f, exportedMoc.canvas.originY)

		// Step 4: 3-Way Evaluation Parity (Original lifted IR == Exported MOC3 == Exported Rust P2LRT)
		val poses = listOf(
			"rest" to mapOf("ParamMove" to 0f, "ParamBlend" to 0f, "ParamLimit" to 1f, "ParamRepeat" to 0f),
			"mid" to mapOf("ParamMove" to 0.45f, "ParamBlend" to 0.6f, "ParamLimit" to 0.7f, "ParamRepeat" to 12.5f),
			"extreme" to mapOf("ParamMove" to 1f, "ParamBlend" to 1f, "ParamLimit" to 1f, "ParamRepeat" to 8f),
		)
		val compiledIr = RigIrCompiler.compile(reopenedPreview)
		runtime.load(exportedP2lrtBytes).use { rig ->
			val rustIdxById = rig.meshIds.withIndex().associate { it.value to it.index }
			for ((poseName, pose) in poses) {
				val evalOrig = IrDeformationEvaluator.evaluate(liftedIr, pose)
				val evalMoc = IrDeformationEvaluator.evaluate(exportedMoc, pose)
				rig.set(pose)
				rig.evaluate()
				for (mesh in liftedIr.meshes) {
					if (!mesh.visible) continue
					val origV = evalOrig.worldPositions.getValue(mesh.id)
					val mocV = evalMoc.worldPositions.getValue(mesh.id)
					val rIdx = rustIdxById.getValue(mesh.id)
					val rustV = rig.vertices(rIdx)
					assertEquals(origV.size, mocV.size, "pose=$poseName mesh=${mesh.id} moc vertex count")
					assertEquals(origV.size, rustV.size, "pose=$poseName mesh=${mesh.id} rust vertex count")
					for (v in 0 until origV.size / 2) {
						val ox = origV[v * 2]; val oy = origV[v * 2 + 1]
						val mx = mocV[v * 2]; val my = mocV[v * 2 + 1]
						val rx = rustV[v * 2]; val ry = -rustV[v * 2 + 1]
						assertTrue(abs(ox - mx) < 1e-2f && abs(oy - my) < 1e-2f, "Orig vs MOC3 vertex mismatch pose=$poseName mesh=${mesh.id} v=$v orig=($ox,$oy) moc=($mx,$my)")
						assertTrue(abs(ox - rx) < 1e-2f && abs(oy - ry) < 1e-2f, "Orig vs P2LRT vertex mismatch pose=$poseName mesh=${mesh.id} v=$v orig=($ox,$oy) rust=($rx,$ry)")
					}
					val origOp = evalOrig.opacity.getValue(mesh.id)
					val mocOp = evalMoc.opacity.getValue(mesh.id)
					val rustOp = rig.opacity(rIdx)
					assertTrue(abs(origOp - mocOp) < 1e-3f && abs(origOp - rustOp) < 1e-3f, "Opacity mismatch pose=$poseName mesh=${mesh.id}: orig=$origOp moc=$mocOp rust=$rustOp")
					val origDo = evalOrig.drawOrder.getValue(mesh.id)
					val mocDo = evalMoc.drawOrder.getValue(mesh.id)
					val rustDo = rig.drawOrder(rIdx)
					assertTrue(abs(origDo - mocDo) < 1e-2f && abs(origDo - rustDo) < 1e-2f, "DrawOrder mismatch pose=$poseName mesh=${mesh.id}: orig=$origDo moc=$mocDo rust=$rustDo")
				}
			}
		}

		// Step 5: Multi-Viewport CPU vs GPU Visual Parity + Error-Amplifying Pixel Assertions
		val viewports = listOf(
			Triple("fit", canvasW to canvasH, floatArrayOf(1f, 0f, 0f)),
			Triple("zoom_tl", 140 to 100, floatArrayOf(1.5f, -4f, -4f)),
			Triple("zoom_mid", 140 to 100, floatArrayOf(1.6f, -70f, -50f)),
			Triple("mask_corner", 110 to 90, floatArrayOf(1.7f, -95f, -150f)),
		)
		verifyCpuAndGpuParity(runtime, exportedP2lrtBytes, pageRgbas, canvasW, canvasH, poses, viewports) { poseName, gpu, vw, _ ->
			// 1. Error-amplifying draw-order flip at (183, 31): Red at rest -> Blue at extreme!
			val fo = (31 * vw + 183) * 4
			if (poseName == "rest") {
				assertTrue((gpu[fo].toInt() and 0xFF) > 200 && (gpu[fo + 2].toInt() and 0xFF) < 80, "Rest pose must show RED on top")
			} else if (poseName == "extreme") {
				assertTrue((gpu[fo + 2].toInt() and 0xFF) > 200 && (gpu[fo].toInt() and 0xFF) < 80, "Extreme pose must flip BLUE on top via Cubism 5.0 BlendShape drawOrder")
			}
			// 2. Premultiplied Cubism Additive over alpha=0 transparent canvas at (22, 104)
			val go = (104 * vw + 22) * 4
			assertEquals(0, gpu[go + 3].toInt() and 0xFF, "AdditivePremultiplied over alpha=0 must keep alpha=0")
			assertTrue((gpu[go].toInt() and 0xFF) > 80, "AdditivePremultiplied over alpha=0 must preserve premultiplied RGB glow")
			// 3. Front-facing culled mesh draws; back-facing culled mesh is culled
			assertEquals(255, gpu[(104 * vw + 140) * 4 + 3].toInt() and 0xFF, "Front-facing culled mesh must draw")
			assertEquals(0, gpu[(104 * vw + 160) * 4 + 3].toInt() and 0xFF, "Back-facing culled mesh must be culled")
		}
		assertTrue(compiledIr.physics.groups.size == 2, "Compiled IR must retain both disambiguated physics groups")
	}

	@Test
	fun extendedP2lrtFullPipelineThroughProjectV3AndGpuParity() {
		val runtime = loadRuntime()
		val canvasW = 200
		val canvasH = 140
		val (pngGrad, rgbaGrad) = gradientPage(32)
		val (pngRed, rgbaRed) = solidPage(230, 50, 40)
		val (pngBlue, rgbaBlue) = solidPage(40, 90, 235)
		val (pngGreen, rgbaGreen) = solidPage(50, 200, 90)
		val pagePngs = listOf(Triple(32, 32, pngGrad), Triple(16, 16, pngRed), Triple(16, 16, pngBlue), Triple(16, 16, pngGreen))
		val pageRgbas = listOf(Triple(32, 32, rgbaGrad), Triple(16, 16, rgbaRed), Triple(16, 16, rgbaBlue), Triple(16, 16, rgbaGreen))

		val pAnim = Parameter(ParameterId("ParamAnim"), "Anim", 0f, 1f, 0f, keys = listOf(0f, 0.5f, 1f))
		val pBlend = Parameter(ParameterId("ParamBlend"), "Blend", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE)

		// Bone hierarchy driving SKIN_DQS + SKIN_LBS meshes
		val boneRoot = Bone(
			id = BoneId("BoneRoot"), name = "Root", parent = null, partId = null,
			restX = 140f, restY = 40f, restAngle = 0f, length = 26f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pAnim.id, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(140f, 40f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(144f, 42f, 20f, 1.05f)),
				),
			),
		)
		val boneTip = Bone(
			id = BoneId("BoneTip"), name = "Tip", parent = "BoneRoot", partId = null,
			restX = 26f, restY = 0f, restAngle = 0f, length = 20f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pAnim.id, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(26f, 0f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(26f, 0f, -25f, 1f)),
				),
			),
		)

		// Hidden host mesh with 4 quads for 4 SurfaceSlices (standalone, slice-only iso, slice+plain iso, nested masked iso)
		val hostQuads = listOf(
			floatArrayOf(6f, 10f, 26f, 26f),
			floatArrayOf(38f, 10f, 26f, 26f),
			floatArrayOf(70f, 10f, 26f, 26f),
			floatArrayOf(12f, 70f, 36f, 36f),
		)
		val hPos = FloatArray(hostQuads.size * 8)
		val hUv = FloatArray(hostQuads.size * 8)
		val hIdx = IntArray(hostQuads.size * 6)
		for ((qi, q) in hostQuads.withIndex()) {
			val (qx, qy, qw, qh) = q
			val v = qi * 4
			hPos[v * 2 + 0] = qx; hPos[v * 2 + 1] = qy
			hPos[v * 2 + 2] = qx + qw; hPos[v * 2 + 3] = qy
			hPos[v * 2 + 4] = qx; hPos[v * 2 + 5] = qy + qh
			hPos[v * 2 + 6] = qx + qw; hPos[v * 2 + 7] = qy + qh
			hUv[v * 2 + 0] = 0f; hUv[v * 2 + 1] = 0f
			hUv[v * 2 + 2] = 1f; hUv[v * 2 + 3] = 0f
			hUv[v * 2 + 4] = 0f; hUv[v * 2 + 5] = 1f
			hUv[v * 2 + 6] = 1f; hUv[v * 2 + 7] = 1f
			hIdx[qi * 6 + 0] = v; hIdx[qi * 6 + 1] = v + 1; hIdx[qi * 6 + 2] = v + 2
			hIdx[qi * 6 + 3] = v + 1; hIdx[qi * 6 + 4] = v + 3; hIdx[qi * 6 + 5] = v + 2
		}
		val hostMesh = Drawable(
			id = DrawableId("HostMesh"), name = "HostMesh", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = DrawableMesh(hPos, hUv, hIdx), geometryGrid = null,
			drawOrder = 100f, opacity = 0f, texturePage = 0,
		)
		fun sIdx(qi: Int): IntArray {
			val b = qi * 4
			return intArrayOf(b, b + 1, b + 2, b + 1, b + 3, b + 2)
		}
		val sliceStandalone = SurfaceSlice(
			id = DrawableId("SliceStandalone"), name = "SliceStandalone", meshId = hostMesh.id,
			indices = sIdx(0), culling = true, drawOrder = 210f, texturePage = 1,
			blendShapes = listOf(
				BlendShapeBinding(pBlend.id, floatArrayOf(0f, 1f), 0, listOf(null, PartForm(215f, 0.7f, ColorRgb(0.8f, 1f, 0.9f), ColorRgb(0.05f, 0f, 0.1f)))),
			),
		)
		val sliceOnlyIso = SurfaceSlice(id = DrawableId("SliceOnlyIso"), name = "SliceOnlyIso", meshId = hostMesh.id, indices = sIdx(1), drawOrder = 220f, texturePage = 2)
		val sliceMixedIso = SurfaceSlice(id = DrawableId("SliceMixedIso"), name = "SliceMixedIso", meshId = hostMesh.id, indices = sIdx(2), drawOrder = 230f, texturePage = 3)
		val sliceNestedIso = SurfaceSlice(id = DrawableId("SliceNestedIso"), name = "SliceNestedIso", meshId = hostMesh.id, indices = sIdx(3), drawOrder = 250f, texturePage = 1)

		val plainDistant = Drawable(DrawableId("PlainDistant"), "PlainDistant", null, BlendMode.Normal, emptyList(), quadMesh(104f, 82f, 22f, 22f), null, drawOrder = 231f, texturePage = 1)
		val bgNested = Drawable(DrawableId("BgNested"), "BgNested", null, BlendMode.Normal, emptyList(), quadMesh(6f, 64f, 84f, 52f), null, drawOrder = 240f, texturePage = 0)
		val maskNested = Drawable(DrawableId("MaskNested"), "MaskNested", null, BlendMode.Normal, emptyList(), quadMesh(10f, 66f, 44f, 46f), null, drawOrder = 241f, isVisible = false, texturePage = 0)
		val partMaskLeaf = Drawable(DrawableId("PartMaskLeaf"), "PartMaskLeaf", null, BlendMode.Normal, emptyList(), quadMesh(28f, 78f, 20f, 24f), null, drawOrder = 242f, texturePage = 3)
		val skinnedDqs = Drawable(
			id = DrawableId("SkinnedDqs"), name = "SkinnedDqs", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(136f, 24f, 38f, 34f), geometryGrid = null, drawOrder = 300f, texturePage = 2,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone(boneRoot.id), floatArrayOf(0.7f, 0.3f, 0.7f, 0.3f), InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(
					InfluenceSource.Bone(boneTip.id), floatArrayOf(0.3f, 0.7f, 0.3f, 0.7f), InfluenceBlendMode.SKIN_DQS,
					intensityModulators = listOf(
						IntensityModulator(
							base = 0.5f,
							track = KeyformGrid<ChannelValue>(
								listOf(KeyformAxis(pAnim.id, floatArrayOf(0f, 1f))),
								listOf(KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.4f)), KeyformCell(intArrayOf(1), ChannelValue.Scalar(1f))),
							),
						),
					),
				),
			),
		)

		val compHalf = PartComposite(opacity = 0.5f)
		val partRoot = Part(PartId("PartRoot"), "Root", listOf(hostMesh.id, sliceStandalone.id, bgNested.id, maskNested.id, skinnedDqs.id).map(OrgChild::Drawable))
		val partSliceOnly = Part(PartId("PartSliceOnly"), "SliceOnly", listOf(OrgChild.Drawable(sliceOnlyIso.id)), groupMode = PartGroupMode.Isolated, drawOrder = 220, composite = compHalf)
		val partSliceMixed = Part(PartId("PartSliceMixed"), "SliceMixed", listOf(OrgChild.Drawable(sliceMixedIso.id), OrgChild.Drawable(plainDistant.id)), groupMode = PartGroupMode.Isolated, drawOrder = 230, composite = compHalf)
		val partMaskSrc = Part(PartId("PartMaskSrc"), "MaskSrc", listOf(OrgChild.Drawable(partMaskLeaf.id)), groupMode = PartGroupMode.Isolated, drawOrder = 242, composite = PartComposite(blendMode = BlendMode.Screen, opacity = 0.7f))
		val partInner = Part(
			PartId("PartInner"), "Inner", listOf(OrgChild.Drawable(sliceNestedIso.id)),
			groupMode = PartGroupMode.Isolated, drawOrder = 250,
			composite = PartComposite(blendMode = BlendMode.Multiply, maskedByParts = listOf(partMaskSrc.id), invertMask = true, opacity = 0.85f),
		)
		val partOuter = Part(
			PartId("PartOuter"), "Outer", listOf(OrgChild.Part(partInner.id)),
			groupMode = PartGroupMode.Isolated, drawOrder = 255,
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pAnim.id, floatArrayOf(0f, 1f))),
						listOf(KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.55f)), KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.95f))),
					),
				),
			),
			composite = PartComposite(blendMode = BlendMode.Overlay, alphaBlendMode = AlphaBlendMode.Atop, maskedBy = listOf(maskNested.id), opacity = 0.8f),
		)

		val puppet = PuppetModel(
			parameters = listOf(pAnim, pBlend),
			parts = listOf(partRoot, partSliceOnly, partSliceMixed, partMaskSrc, partInner, partOuter),
			deformers = emptyList(),
			drawables = listOf(hostMesh, plainDistant, bgNested, maskNested, partMaskLeaf, skinnedDqs),
			rootChildren = listOf(partRoot, partSliceOnly, partSliceMixed, partMaskSrc, partOuter).map { OrgChild.Part(it.id) },
			rootPartId = null,
			canvasWidth = canvasW.toFloat(),
			canvasHeight = canvasH.toFloat(),
			worldOriginX = canvasW * 0.5f,
			worldOriginY = -canvasH * 0.5f,
			bones = listOf(boneRoot, boneTip),
			surfaceSlices = listOf(sliceStandalone, sliceOnlyIso, sliceMixedIso, sliceNestedIso),
		).withDerivedRenderRoot()

		// Package directly into (AssetPool, SceneState, AtlasState) -> .psd2live v3 save/open -> P2LRT export!
		val folder = AssetFolder(id = "ext_folder", name = "ext", parentId = null, origin = "ext")
		val pngDecoder: (ByteArray) -> LayerRaster = { png -> PngCodec.read(png).let { LayerRaster(it.width, it.height, it.rgba) } }
		val pageAssetIds = pagePngs.indices.map { AssetId("ext_page_$it") }
		val imageAssets = pagePngs.mapIndexed { idx, (_, _, png) ->
			ImageAsset(
				id = pageAssetIds[idx],
				name = "page_$idx",
				folderId = folder.id,
				kind = AssetKind.BITMAP,
				origin = AssetOrigin.CMO3_LAYER,
				pixels = EncodedPngPixelData(png, pngDecoder),
				sourceUri = "ext",
			)
		}
		val layerRecords = pagePngs.mapIndexed { idx, (w, h, _) ->
			SceneLayerRecord(LayerId(pageAssetIds[idx].raw), pageAssetIds[idx], "page_$idx", "ext", SourceLayerKind.Raster, true, idx, LayerBounds(0, 0, w, h))
		}
		val pool = AssetPool(listOf(folder), imageAssets)
		val baseScene = SceneStateMapper.fromExternalPuppet(
			puppet = puppet,
			pageAssetIds = pageAssetIds,
			pageIndexByDrawableId = puppet.drawables.associate { it.id.raw to it.texturePage },
			pageDimensions = pagePngs.map { it.first to it.second },
			layers = layerRecords,
		).copy(hitAreas = listOf(RigHitArea("HitSkinned", "Skinned", listOf(skinnedDqs.id.raw))))
		val pageSpecs = pagePngs.mapIndexed { i, (w, h, _) -> AtlasPageSpec(i, w, h) }
		val placements = pageSpecs.associate { spec ->
			val islandId = "ext_island_${spec.index}"
			islandId to AtlasIslandPlacement(
				islandId = islandId, assetId = pageAssetIds[spec.index],
				meshIds = puppet.drawables.filter { it.texturePage == spec.index }.map { it.id.raw },
				page = spec.index, x = 0, y = 0, width = spec.width, height = spec.height,
				sourceX = 0, sourceY = 0, sourceWidth = spec.width, sourceHeight = spec.height,
				scaleX = 1f, scaleY = 1f,
			)
		}
		val atlasState = AtlasState(
			mode = AtlasMode.EXTERNAL,
			config = AtlasPackConfig(pageSize = 256),
			plan = AtlasLayoutPlan(AtlasMode.EXTERNAL, AtlasPackConfig(pageSize = 256), 1f, pageSpecs, placements),
		)
		val srcArt = AssetBackedSourceArt(canvasW, canvasH, pool, layerRecords, emptyList())
		val cfg = PipelineConfig(atlas = atlasState, generateDeformers = false, mouthOutlineEnabled = false, hairSimulationFront = false, hairSimulationBack = false)
		val doc = WorkspaceDocument(
			source = srcArt,
			layerVisibility = emptyMap(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay(hitAreas = baseScene.hitAreas),
			settings = WorkspaceSettingsCodec.encode(cfg),
			meshOverrides = emptyMap(),
			layout = WorkspaceLayout.Empty,
			assets = pool,
			scene = baseScene,
			atlas = atlasState,
		)
		val dummySource = tempDir.resolve("ext_dummy.png").also { Files.write(it, pngGrad) }
		val (_, reopenedPreview) = saveAndReopen(doc, dummySource, "ext_p2lrt")

		// Verify extended entities survived .psd2live v3 save/reopen
		assertEquals(listOf(0f, 0.5f, 1f), reopenedPreview.rig.puppet.parameters.first { it.id == pAnim.id }.keys)
		assertEquals(2, reopenedPreview.rig.puppet.bones.size, "Bones must survive .psd2live v3 round-trip")
		assertEquals(4, reopenedPreview.rig.puppet.surfaceSlices.size, "SurfaceSlices must survive .psd2live v3 round-trip")

		val p2lrtDir = Files.createDirectories(tempDir.resolve("ext_out_p2lrt"))
		ExportService.writeStaged(reopenedPreview, P2lrtTarget, ExportOptions("model", settings = mapOf("advanced" to "false")), p2lrtDir)
		val p2lrtBytes = Files.readAllBytes(p2lrtDir.resolve("model.p2lrt"))
		val compiledIr = RigIrCompiler.compile(reopenedPreview)

		val poses = listOf(
			"rest" to mapOf("ParamAnim" to 0f, "ParamBlend" to 0f),
			"mid" to mapOf("ParamAnim" to 0.5f, "ParamBlend" to 0.6f),
			"extreme" to mapOf("ParamAnim" to 1f, "ParamBlend" to 1f),
		)

		// Verify Kotlin IrDeformationEvaluator == Rust P2LRT eval across Bones + SKIN_DQS + SurfaceSlices
		runtime.load(p2lrtBytes).use { rig ->
			val rustIdxById = rig.meshIds.withIndex().associate { it.value to it.index }
			for ((poseName, pose) in poses) {
				val kPose = IrDeformationEvaluator.evaluate(compiledIr, pose)
				rig.set(pose)
				rig.evaluate()
				for ((id, rIdx) in rustIdxById) {
					val kV = kPose.worldPositions[id] ?: continue
					val rV = rig.vertices(rIdx)
					assertEquals(kV.size, rV.size, "pose=$poseName id=$id vertex count")
					for (v in 0 until kV.size / 2) {
						val kx = kV[v * 2]; val ky = -kV[v * 2 + 1]
						assertTrue(abs(rV[v * 2] - kx) < 1e-2f && abs(rV[v * 2 + 1] - ky) < 1e-2f, "Eval mismatch pose=$poseName id=$id v=$v")
					}
				}
			}
			// HitArea round-tripped through SceneState -> .psd2live v3 -> P2LRT
			rig.set(mapOf("ParamAnim" to 0f, "ParamBlend" to 0f))
			rig.evaluate()
			val hit = rig.hitTestEx(155f, 40f, 0)
			assertTrue(hit.hit && hit.hitAreaId == "HitSkinned", "Expected HitSkinned hit area, got $hit")
		}

		// Verify Multi-Viewport CPU == GPU parity AND PR #122 SurfaceSlice isolated-group coverage!
		val viewports = listOf(
			Triple("fit", canvasW to canvasH, floatArrayOf(1f, 0f, 0f)),
			Triple("zoom_tl", 120 to 90, floatArrayOf(1.6f, -4f, -4f)),
			Triple("zoom_mid", 120 to 90, floatArrayOf(1.6f, -50f, -45f)),
			Triple("mask_corner", 100 to 80, floatArrayOf(1.8f, -14f, -116f)),
		)
		verifyCpuAndGpuParity(runtime, p2lrtBytes, pageRgbas, canvasW, canvasH, poses, viewports) { poseName, gpu, vw, _ ->
			// Standalone culled SurfaceSlice draws
			assertTrue((gpu[(22 * vw + 18) * 4 + 3].toInt() and 0xFF) > 150, "Standalone SurfaceSlice must draw on pose=$poseName")
			// PR #122 Case 1: Slice-only isolated group draws at ~50% opacity
			assertTrue((gpu[(22 * vw + 50) * 4 + 3].toInt() and 0xFF) in 100..160, "Slice-only isolated group must draw at ~50% opacity on pose=$poseName")
			// PR #122 Case 2: Slice + distant plain mesh isolated group draws BOTH regions
			assertTrue((gpu[(22 * vw + 82) * 4 + 3].toInt() and 0xFF) in 100..160, "Mixed isolated group must not clip SurfaceSlice on pose=$poseName")
			assertTrue((gpu[(92 * vw + 114) * 4 + 3].toInt() and 0xFF) in 100..160, "Mixed isolated group must draw distant plain mesh on pose=$poseName")
		}
	}
}
