/**
 * End-to-end full-pipeline feature matrix regression tests for standard Cubism
 * and extended P2LRT rigs across export, round-trip, physics, and CPU/GPU rendering.
 */
package io.github.psd2live.core

import io.github.psd2live.algorithms.physics.PhysicsInput
import io.github.psd2live.algorithms.physics.PhysicsNormalization
import io.github.psd2live.algorithms.physics.PhysicsOutput
import io.github.psd2live.algorithms.physics.PhysicsSegment
import io.github.psd2live.algorithms.physics.PhysicsSourceType
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.art.SourceLayerKind
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.EncodedPngPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasPageSpec
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput as IrPhysicsInput
import io.github.psd2live.format.model.PhysicsNormalization as IrPhysicsNormalization
import io.github.psd2live.format.model.PhysicsOutput as IrPhysicsOutput
import io.github.psd2live.format.model.PhysicsSegment as IrPhysicsSegment
import io.github.psd2live.format.model.PhysicsSource as IrPhysicsSource
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.rig.model.AlphaBlendMode
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.BlendWeightLimit
import io.github.psd2live.rig.model.BlendWeightLimitPoint
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.GluePair
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.IntensityModulator
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterLink
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.Part
import io.github.psd2live.rig.model.PartComposite
import io.github.psd2live.rig.model.PartForm
import io.github.psd2live.rig.model.PartGroupMode
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationForm
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.targets.runtime.P2lrtTarget
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Corpus-representative, tightly coupled full-pipeline CI regression suites.
 *
 * Instead of isolated single-feature toy tests, each mode builds ONE deeply coupled rig where
 * deformers, seams/glues, masks, blend modes, isolated offscreen groups, physics, repeat/blend
 * parameters, step-switch keyforms, and shared atlas slots interact simultaneously so that any
 * subtle regression amplifies into an immediate geometry, physics, or pixel failure:
 *
 * 1. [standardCubismFullCorpusRepresentativeTest]: Standard Cubism (`cmo3` + `.psd2live` v3 +
 *    `moc3` V53/V42/V30 + `.p2lrt` + CPU/GPU) end-to-end parity comparing pre-CMO3 reference
 *    evaluation & pixels directly against post-round-trip MOC3 and P2LRT CPU/GPU (`scale=1` & `2`).
 * 2. [extendedP2lrtFullCorpusRepresentativeTest]: Extended `.p2lrt` (`.psd2live` v3 + `.p2lrt` +
 *    Kotlin IR vs Rust CPU/GPU) combining native `Bone` hierarchies inside `Warp`s, `SKIN_DQS`
 *    (overweight), `SKIN_LBS`, `WEIGHTED_SUM` + `IntensityModulator`, dynamically deformed
 *    `SurfaceSlice` x nested `Isolated` groups (`maskedBy` + `maskedByParts`), all 18x5 blend
 *    modes, multi-writer physics, `HitArea`, and adversarial viewports.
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

	/** Rich 64x64 atlas page with distinct per-texel colors and full opacity in interior [2..62] + edge alpha ramp. */
	private fun atlasGradientPage(size: Int = 64): Pair<ByteArray, ByteArray> {
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) {
			for (x in 0 until size) {
				val o = (y * size + x) * 4
				val edge = x < 1 || y < 1 || x >= size - 1 || y >= size - 1
				val a = if (edge && (x + y) % 3 == 0) 200 else 255
				rgba[o] = (24 + (x * 215) / (size - 1)).coerceIn(0, 255).toByte()
				rgba[o + 1] = (32 + (y * 205) / (size - 1)).coerceIn(0, 255).toByte()
				rgba[o + 2] = (235 - ((x + y) * 180) / (2 * (size - 1))).coerceIn(0, 255).toByte()
				rgba[o + 3] = a.toByte()
			}
		}
		return PngCodec.write(RasterImage(size, size, rgba)) to rgba
	}

	private fun solidPage(r: Int, g: Int, b: Int, a: Int = 255, size: Int = 32): Pair<ByteArray, ByteArray> {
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

	private fun quadMesh(
		x: Float,
		y: Float,
		w: Float,
		h: Float,
		u0: Float = 0f,
		v0: Float = 0f,
		u1: Float = 1f,
		v1: Float = 1f,
		backFacing: Boolean = false,
	): DrawableMesh =
		DrawableMesh(
			positions = floatArrayOf(x, y, x + w, y, x, y + h, x + w, y + h),
			uvs = floatArrayOf(u0, v0, u1, v0, u0, v1, u1, v1),
			indices = if (backFacing) intArrayOf(0, 2, 1, 1, 2, 3) else intArrayOf(0, 1, 2, 1, 3, 2),
		)

	private fun toIrPhysics(edits: List<RigPhysicsEdit>, fps: Float): Physics =
		Physics(
			fps = fps,
			groups = edits.mapIndexed { idx, e ->
				PhysicsGroup(
					id = if (idx == 0 || edits.subList(0, idx).none { it.id == e.id }) e.id else "${e.id}_${idx + 1}",
					name = e.name,
					inputs = e.inputs.map { inp ->
						IrPhysicsInput(
							parameter = inp.parameter,
							weight = inp.weight,
							source = when (inp.type) {
								PhysicsSourceType.X -> IrPhysicsSource.X
								PhysicsSourceType.Y -> IrPhysicsSource.Y
								PhysicsSourceType.ANGLE -> IrPhysicsSource.ANGLE
							},
							reflect = inp.reflect,
						)
					},
					outputs = e.outputs.map { out ->
						IrPhysicsOutput(
							parameter = out.parameter,
							vertex = out.vertex,
							scale = out.scale,
							weight = out.weight,
							source = when (out.type) {
								PhysicsSourceType.X -> IrPhysicsSource.X
								PhysicsSourceType.Y -> IrPhysicsSource.Y
								PhysicsSourceType.ANGLE -> IrPhysicsSource.ANGLE
							},
							reflect = out.reflect,
						)
					},
					segments = e.segments.map { seg -> IrPhysicsSegment(seg.length, seg.mobility, seg.delay, seg.acceleration) },
					normalization = IrPhysicsNormalization(
						positionMin = e.normalization.positionMin,
						positionDefault = e.normalization.positionDefault,
						positionMax = e.normalization.positionMax,
						angleMin = e.normalization.angleMin,
						angleDefault = e.normalization.angleDefault,
						angleMax = e.normalization.angleMax,
					),
				)
			},
		)

	private fun compileP2lrtDirect(ir: io.github.psd2live.format.model.RigIR): ByteArray {
		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(P2lrtTarget, ir, ExportOptions("direct", settings = mapOf("advanced" to "false"))) { name, bytes ->
			files[name] = bytes
		}
		return checkNotNull(files["direct.p2lrt"]) { "P2lrtTarget did not emit direct.p2lrt" }
	}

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
			runQuietly { reopened.store.closeV3Session() }
			runQuietly { reopened.transferDirectory().toFile().deleteRecursively() }
		}
	}

	private fun runPhysicsParity(
		runtime: P2lRuntime,
		origP2lrt: ByteArray,
		rtP2lrt: ByteArray,
		outputParamIds: List<String>,
		steps: Int = 60,
		dt: Float = 1f / 60f,
	): Map<String, Float> {
		runtime.load(origP2lrt).use { origRig ->
			runtime.load(rtP2lrt).use { rtRig ->
				origRig.resetPhysics()
				rtRig.resetPhysics()
				val origIdx = origRig.parameterIds.withIndex().associate { it.value to it.index }
				val rtIdx = rtRig.parameterIds.withIndex().associate { it.value to it.index }
				val origCur = FloatArray(origRig.parameterIds.size)
				val rtCur = FloatArray(rtRig.parameterIds.size)
				for (step in 0 until steps) {
					val t = step * dt
					val pose = mapOf(
						"ParamMove" to sin(t * 7.5f),
						"ParamRepeat" to ((t * 9.0f) % 10f),
					)
					origRig.set(pose)
					rtRig.set(pose)
					origRig.update(dt)
					rtRig.update(dt)
					if (step == 14 || step == 29 || step == 44 || step == steps - 1) {
						origRig.copyCurrentInto(origCur)
						rtRig.copyCurrentInto(rtCur)
						for (pid in outputParamIds) {
							val ov = origCur[origIdx.getValue(pid)]
							val rv = rtCur[rtIdx.getValue(pid)]
							assertTrue(
								abs(ov - rv) < 1e-4f,
								"Physics drift on $pid at step $step: orig=$ov rt=$rv",
							)
						}
					}
				}
				rtRig.copyCurrentInto(rtCur)
				return outputParamIds.associateWith { pid -> rtCur[rtIdx.getValue(pid)] }
			}
		}
	}

	private fun assertImageMatch(
		label: String,
		expected: ByteArray,
		actual: ByteArray,
		width: Int,
		height: Int,
		maxAllowedChannelDiff: Int,
		maxGt32Pct: Float = 0.0f,
	) {
		var maxDiff = 0
		var gt32 = 0
		var worst = ""
		val total = width * height
		for (y in 0 until height) {
			for (x in 0 until width) {
				val o = (y * width + x) * 4
				var pixMax = 0
				for (c in 0 until 4) {
					val d = abs((expected[o + c].toInt() and 0xFF) - (actual[o + c].toInt() and 0xFF))
					if (d > pixMax) pixMax = d
					if (d > maxDiff) {
						maxDiff = d
						worst = "($x,$y) ch=$c exp=${expected[o + c].toInt() and 0xFF} act=${actual[o + c].toInt() and 0xFF}"
					}
				}
				if (pixMax > 32) gt32++
			}
		}
		val gt32Pct = gt32 * 100f / total
		assertTrue(
			maxDiff <= maxAllowedChannelDiff && gt32Pct <= maxGt32Pct,
			"$label mismatch: maxDiff=$maxDiff (limit $maxAllowedChannelDiff), gt32=${"%.3f".format(gt32Pct)}% (limit $maxGt32Pct%) at $worst",
		)
	}

	private fun verifyOrigAndRtCpuGpuParity(
		runtime: P2lRuntime,
		origP2lrt: ByteArray,
		rtP2lrt: ByteArray,
		poses: List<Pair<String, Map<String, Float>>>,
		viewports: List<Triple<String, Pair<Int, Int>, FloatArray>>,
		extraFitChecks: (poseName: String, gpuPremul: ByteArray, vw: Int, vh: Int) -> Unit = { _, _, _, _ -> },
	) {
		runtime.load(origP2lrt).use { origRig ->
			runtime.load(rtP2lrt).use { rtRig ->
				runtime.createSoftwareGpu().use { gpu ->
					val texIds = IntArray(rtRig.textureCount) { p ->
						val png = checkNotNull(rtRig.texturePng(p)) { "Missing embedded PNG for page $p" }
						val img = PngCodec.read(png)
						gpu.uploadTexture(
							img.rgba,
							img.width,
							img.height,
							format = P2lRuntime.GPU_PIXEL_RGBA8_STRAIGHT,
							mipmaps = false,
							filtering = P2lRuntime.GPU_FILTER_BILINEAR,
						)
					}
					gpu.createTarget().use { target ->
						for ((poseName, pose) in poses) {
							origRig.set(pose)
							origRig.evaluate()
							rtRig.set(pose)
							rtRig.evaluate()
							for ((vpName, dims, vpParams) in viewports) {
								val (vw, vh) = dims
								val (scale, ox, oy) = vpParams
								val origCpu = ByteArray(vw * vh * 4)
								val rtCpu = ByteArray(vw * vh * 4)
								assertTrue(origRig.render(origCpu, vw, vh, transform = floatArrayOf(scale, 0f, 0f, scale, ox, oy), straight = false))
								assertTrue(rtRig.render(rtCpu, vw, vh, transform = floatArrayOf(scale, 0f, 0f, scale, ox, oy), straight = false))
								// End-to-end visual fidelity across CMO3/AtlasUndedup/ProjectV3/MOC3/P2LRT!
								assertImageMatch("OrigCPU vs RtCPU pose=$poseName vp=$vpName", origCpu, rtCpu, vw, vh, maxAllowedChannelDiff = 4, maxGt32Pct = 0.0f)

								// GPU scale=1 must match CPU reference tightly across all viewports (incl. mask_corner!)
								assertNotNull(target.ensure(vw, vh, samples = 0, scale = 1))
								assertTrue(gpu.drawRig(target, rtRig, texIds, vw, vh, scale, ox, oy))
								val gpu1 = checkNotNull(target.readPixels(vw, vh))
								assertImageMatch("RtCPU vs SwGpu(s1) pose=$poseName vp=$vpName", rtCpu, gpu1, vw, vh, maxAllowedChannelDiff = 2, maxGt32Pct = 0.0f)
								if (vpName == "fit") extraFitChecks(poseName, gpu1, vw, vh)

								// Also check SSAA scale=2 on fit & mask_corner against exact 2x2 box-downsampled CPU reference!
								if (vpName == "fit" || vpName == "mask_corner") {
									val sw = vw * 2
									val sh = vh * 2
									val hiCpu = ByteArray(sw * sh * 4)
									assertTrue(rtRig.render(hiCpu, sw, sh, transform = floatArrayOf(scale * 2f, 0f, 0f, scale * 2f, ox * 2f, oy * 2f), straight = false))
									val downCpu = ByteArray(vw * vh * 4)
									for (y in 0 until vh) {
										for (x in 0 until vw) {
											val lo = (y * vw + x) * 4
											for (c in 0 until 4) {
												val sum =
													(hiCpu[((y * 2) * sw + (x * 2)) * 4 + c].toInt() and 0xFF) +
														(hiCpu[((y * 2) * sw + (x * 2 + 1)) * 4 + c].toInt() and 0xFF) +
														(hiCpu[((y * 2 + 1) * sw + (x * 2)) * 4 + c].toInt() and 0xFF) +
														(hiCpu[((y * 2 + 1) * sw + (x * 2 + 1)) * 4 + c].toInt() and 0xFF)
												downCpu[lo + c] = ((sum + 2) / 4).toByte()
											}
										}
									}
									assertNotNull(target.ensure(vw, vh, samples = 0, scale = 2))
									assertTrue(gpu.drawRig(target, rtRig, texIds, vw, vh, scale, ox, oy))
									val gpu2 = checkNotNull(target.readPixels(vw, vh))
									assertImageMatch("RtCPU(2x2) vs SwGpu(s2) pose=$poseName vp=$vpName", downCpu, gpu2, vw, vh, maxAllowedChannelDiff = 2, maxGt32Pct = 0.0f)
								}
							}
						}
					}
					texIds.forEach(gpu::freeTexture)
				}
			}
		}
	}

	@Test
	fun standardCubismFullCorpusRepresentativeTest() {
		val runtime = loadRuntime()
		val canvasW = 256
		val canvasH = 192
		val (pngAtlas, _) = atlasGradientPage(64)
		val (pngWarm, _) = solidPage(230, 56, 44, size = 32)
		val (pngCool, _) = solidPage(42, 92, 236, size = 32)
		val (pngGreen, _) = solidPage(48, 198, 92, size = 32)
		val (pngGlow, _) = solidPage(255, 165, 42, size = 32)
		val cmo3Pages = listOf(
			Cmo3Conversion.AtlasPage(pngAtlas, 64, 64),
			Cmo3Conversion.AtlasPage(pngWarm, 32, 32),
			Cmo3Conversion.AtlasPage(pngCool, 32, 32),
			Cmo3Conversion.AtlasPage(pngGreen, 32, 32),
			Cmo3Conversion.AtlasPage(pngGlow, 32, 32),
		)

		// Interlocking parameters covering every Cubism corpus pattern:
		// - 0.001 step-switch keys + negative zero (-0.0f) on ParamMove
		// - Repeat wrapping parameter (must survive V30, V42, V50, and V53!)
		// - BlendShape parameter + BlendWeightLimit with duplicate knots + Part gating axis
		// - Collapse parameter driving a zero-area parent Warp -> child Rotation
		// - Multi-writer Physics outputs (X, Y, Angle) feeding directly back into deformers & seams!
		val pMove = Parameter(ParameterId("ParamMove"), "Move", -1f, 1f, 0f, ParameterKind.NORMAL, keys = listOf(-1f, -0.0f, 0.499f, 0.500f, 1f))
		val pRepeat = Parameter(ParameterId("ParamRepeat"), "Repeat", 0f, 10f, 0f, ParameterKind.NORMAL, repeat = true)
		val pBlend = Parameter(ParameterId("ParamBlend"), "Blend", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE, keys = listOf(0f, 1f))
		val pLimit = Parameter(ParameterId("ParamLimit"), "Limit", 0f, 1f, 1f, ParameterKind.NORMAL)
		val pCollapse = Parameter(ParameterId("ParamCollapse"), "Collapse", 0f, 1f, 0f, ParameterKind.NORMAL)
		val pPhysOutX = Parameter(ParameterId("ParamPhysOutX"), "PhysOutX", -30f, 30f, 0f)
		val pPhysOutY = Parameter(ParameterId("ParamPhysOutY"), "PhysOutY", -30f, 30f, 0f)
		val pPhysOutA = Parameter(ParameterId("ParamPhysOutA"), "PhysOutA", -30f, 30f, 0f)

		// Coupled deformer tree:
		// 1. WarpOuter (bicubic, 0.001 step-switch, unclamped plain opacity >1.0 cascade, multiply/screen)
		//    -> RotHero (owned by PartGated for cross-part keyform-range gating, driven by ParamRepeat + ParamPhysOutA, baseAngle, flipX, BlendShape)
		//    -> WarpBilinear (driven by ParamMove + ParamPhysOutX)
		val warpOuter = Deformer.Warp(
			id = DeformerId("WarpOuter"),
			name = "WarpOuter",
			parent = null,
			partId = PartId("PartMain"),
			rows = 1,
			columns = 1,
			isQuadTransform = false,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, -0.0f, 0.499f, 0.500f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(4f, 4f, 92f, 4f, 4f, 88f, 92f, 88f))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(8f, 8f, 96f, 8f, 8f, 92f, 96f, 92f))),
					KeyformCell(intArrayOf(2), WarpLatticeForm(floatArrayOf(9f, 8f, 97f, 8f, 9f, 92f, 97f, 92f))),
					KeyformCell(intArrayOf(3), WarpLatticeForm(floatArrayOf(15f, 12f, 103f, 12f, 15f, 96f, 103f, 96f))),
					KeyformCell(intArrayOf(4), WarpLatticeForm(floatArrayOf(18f, 14f, 108f, 14f, 18f, 98f, 108f, 98f))),
				),
			),
			opacity = 1.4f, // Unclamped plain deformer opacity cascade (>1.0)
			multiplyColor = ColorRgb(0.96f, 0.9f, 0.92f),
			screenColor = ColorRgb(0.02f, 0.04f, 0.03f),
		)
		val rotHero = Deformer.Rotation(
			id = DeformerId("RotHero"),
			name = "RotHero",
			parent = warpOuter.id,
			partId = PartId("PartGated"), // Owning part has partial keyform range [0.2..1.0] -> cross-part gating!
			baseAngle = 12f,
			geometryGrid = KeyformGrid(
				listOf(
					KeyformAxis(pRepeat.id, floatArrayOf(0f, 5f, 10f)),
					KeyformAxis(pPhysOutA.id, floatArrayOf(-30f, 0f, 30f)),
				),
				listOf(
					KeyformCell(intArrayOf(0, 0), RotationPivotForm(0.45f, 0.45f, -18f, 0.95f)),
					KeyformCell(intArrayOf(0, 1), RotationPivotForm(0.50f, 0.50f, 0f, 1.0f)),
					KeyformCell(intArrayOf(0, 2), RotationPivotForm(0.55f, 0.50f, 18f, 1.04f)),
					KeyformCell(intArrayOf(1, 0), RotationPivotForm(0.48f, 0.46f, 8f, 1.02f)),
					KeyformCell(intArrayOf(1, 1), RotationPivotForm(0.52f, 0.52f, 22f, 1.06f)),
					KeyformCell(intArrayOf(1, 2), RotationPivotForm(0.56f, 0.54f, 36f, 1.08f)),
					KeyformCell(intArrayOf(2, 0), RotationPivotForm(0.45f, 0.45f, -18f, 0.95f)),
					KeyformCell(intArrayOf(2, 1), RotationPivotForm(0.50f, 0.50f, 0f, 1.0f)),
					KeyformCell(intArrayOf(2, 2), RotationPivotForm(0.55f, 0.50f, 18f, 1.04f)),
				),
			),
			opacity = 0.65f,
			multiplyColor = ColorRgb(0.92f, 0.96f, 0.88f),
			blendShapes = listOf(
				BlendShapeBinding(
					pBlend.id, floatArrayOf(0f, 1f), 0,
					listOf(null, RotationForm(0.53f, 0.51f, 9f, 1.03f, false, false, 0.9f, ColorRgb(0.9f, 0.92f, 0.95f), ColorRgb(0.03f, 0.02f, 0.04f))),
				),
			),
		)
		// 2. Collapsed zero-area Warp -> child Rotation (must NOT add spurious +90 deg rotation!)
		val warpCollapse = Deformer.Warp(
			id = DeformerId("WarpCollapse"),
			name = "WarpCollapse",
			parent = null,
			partId = PartId("PartMain"),
			rows = 1,
			columns = 1,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pCollapse.id, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(108f, 8f, 148f, 8f, 108f, 48f, 148f, 48f))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(128f, 28f, 128f, 28f, 128f, 28f, 128f, 28f))),
				),
			),
		)
		val rotUnderCollapsed = Deformer.Rotation(
			id = DeformerId("RotUnderCollapsed"),
			name = "RotUnderCollapsed",
			parent = warpCollapse.id,
			partId = PartId("PartMain"),
			baseAngle = 0f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0.5f, 0.5f, -10f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0.5f, 0.5f, 10f, 1f)),
				),
			),
		)
		// 3. Hidden deformer (isVisible = false must survive CMO3 round-trip)
		val defHidden = Deformer.Rotation(
			id = DeformerId("DefHidden"),
			name = "DefHidden",
			parent = null,
			partId = PartId("PartMain"),
			baseAngle = 0f,
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(12f, 12f, 0f, 1f)))),
			isVisible = false,
		)
		// 4. Five opposing rotation deformers driven by ParamMove + ParamRepeat + ParamPhysOutY for the
		//    chained static + dynamic + 100%-replacement transitive seam network!
		fun seamRot(id: String, ox: Float, oy: Float, dAng: Float, param: Parameter): Deformer.Rotation =
			Deformer.Rotation(
				id = DeformerId(id),
				name = id,
				parent = null,
				partId = PartId("PartMain"),
				baseAngle = 0f,
				geometryGrid = KeyformGrid(
					listOf(KeyformAxis(param.id, floatArrayOf(param.min, param.max))),
					listOf(
						KeyformCell(intArrayOf(0), RotationPivotForm(ox, oy, -dAng, 1f)),
						KeyformCell(intArrayOf(1), RotationPivotForm(ox + 3f, oy - 2f, dAng, 1.04f)),
					),
				),
			)
		val rotAnchor = seamRot("RotAnchor", 112f, 78f, 16f, pMove)
		val rotMid = seamRot("RotMid", 122f, 78f, -12f, pRepeat)
		val rotSideA = seamRot("RotSideA", 132f, 78f, 14f, pMove)
		val rotSideB = seamRot("RotSideB", 142f, 78f, -18f, pPhysOutY)
		val rotCap = seamRot("RotCap", 152f, 78f, 20f, pMove)
		val rotCoincA = seamRot("RotCoincA", 190f, 140f, 15f, pMove)
		val rotCoincB = seamRot("RotCoincB", 206f, 140f, -15f, pPhysOutX)

		// === Coupled Drawables ===
		// A. Cmo3AtlasUndedup torture: 3 large overlapping meshes share the EXACT SAME small interior sub-rect UV
		//    [12.1..23.9, 12.1..23.9] on page 0 (64x64 opaque gradient) at different canvas positions, stretched
		//    large across the viewport! Any missing 1px bilinear border halo explodes Orig vs RT pixel diff!
		val sharedInteriorU0 = 12.1f / 64f
		val sharedInteriorU1 = 23.9f / 64f
		val mUndedupBase = Drawable(
			id = DrawableId("MeshUndedupBase"), name = "UndedupBase", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(4f, 4f, 52f, 44f, sharedInteriorU0, sharedInteriorU0, sharedInteriorU1, sharedInteriorU1),
			geometryGrid = null, drawOrder = 120f, texturePage = 0,
		)
		val mUndedupStretched = Drawable(
			id = DrawableId("MeshUndedupStretched"), name = "UndedupStretched", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(16f, 108f, 92f, 72f, sharedInteriorU0, sharedInteriorU0, sharedInteriorU1, sharedInteriorU1),
			geometryGrid = null, drawOrder = 125f, texturePage = 0,
		)
		val mUndedupAdd = Drawable(
			id = DrawableId("MeshUndedupAdd"), name = "UndedupAdd", parentDeformerId = null,
			blendMode = BlendMode.AdditivePremultiplied, maskedBy = emptyList(),
			mesh = quadMesh(64f, 114f, 56f, 52f, sharedInteriorU0, sharedInteriorU0, sharedInteriorU1, sharedInteriorU1),
			geometryGrid = null, drawOrder = 128f, opacity = 0.65f, texturePage = 0,
		)
		// Plus 2 meshes sharing a page-edge UV slot [0.0..10.0/64] to stress CLAMP_TO_EDGE halo replication
		val mUndedupEdgeA = Drawable(
			id = DrawableId("MeshUndedupEdgeA"), name = "UndedupEdgeA", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(166f, 6f, 26f, 24f, 0f, 0f, 10f / 64f, 10f / 64f),
			geometryGrid = null, drawOrder = 130f, texturePage = 0,
		)
		val mUndedupEdgeB = Drawable(
			id = DrawableId("MeshUndedupEdgeB"), name = "UndedupEdgeB", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(202f, 6f, 36f, 30f, 0f, 0f, 10f / 64f, 10f / 64f),
			geometryGrid = null, drawOrder = 131f, texturePage = 0,
		)

		// B. Hero mesh inside WarpOuter -> RotHero (cross-part gated, repeat + physics + 0.001 step-switch opacity!)
		val mHero = Drawable(
			id = DrawableId("MeshHero"), name = "Hero", parentDeformerId = rotHero.id,
			blendMode = BlendMode.Normal, maskedBy = listOf(DrawableId("MeshSharedMask")),
			mesh = quadMesh(-18f, -18f, 36f, 36f),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-2f, 0f, -2f, 0f, -2f, 0f, -2f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(8))),
					KeyformCell(intArrayOf(2), MeshDeltaForm(floatArrayOf(2f, 1f, 2f, 1f, 2f, 1f, 2f, 1f))),
				),
			),
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0.499f, 0.500f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.9f)),
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.35f)),
							KeyformCell(intArrayOf(2), ChannelValue.Scalar(1.0f)),
							KeyformCell(intArrayOf(3), ChannelValue.Scalar(1.0f)),
						),
					),
				),
			),
			drawOrder = 350f, opacity = 0.95f,
			multiplyColor = ColorRgb(0.88f, 0.92f, 1f), screenColor = ColorRgb(0.04f, 0.02f, 0.06f),
			texturePage = 0, userData = "hero-meta",
		)
		// C. Collapsed-warp child mesh
		val mCollapsedChild = Drawable(
			id = DrawableId("MeshCollapsedChild"), name = "CollapsedChild", parentDeformerId = rotUnderCollapsed.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-10f, -10f, 20f, 20f), geometryGrid = null, drawOrder = 360f, texturePage = 3,
		)
		// D. Shared-mask pair straddling top-left corner of mask_corner viewport (PR #121!) + inverted + culled mask
		val mSharedMask = Drawable(DrawableId("MeshSharedMask"), "SharedMask", null, BlendMode.Normal, emptyList(), quadMesh(24f, 24f, 130f, 110f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mMaskCull = Drawable(DrawableId("MeshMaskCull"), "MaskCull", null, BlendMode.Normal, emptyList(), quadMesh(20f, 20f, 140f, 120f, backFacing = true), null, drawOrder = 200f, culling = true, isVisible = false, texturePage = 1)
		// First masked mesh in renderOrder straddles the (28, 30) corner of mask_corner viewport!
		val mSharedMaskedCorner = Drawable(
			id = DrawableId("MeshSharedMaskedCorner"), name = "SharedMaskedCorner", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = listOf(mSharedMask.id, mMaskCull.id),
			mesh = quadMesh(16f, 18f, 28f, 26f), geometryGrid = null, drawOrder = 340f, texturePage = 1,
		)
		// Second masked mesh using the EXACT same mask set sits deeper inside the viewport!
		val mSharedMaskedInner = Drawable(
			id = DrawableId("MeshSharedMaskedInner"), name = "SharedMaskedInner", parentDeformerId = rotHero.id,
			blendMode = BlendMode.Normal, maskedBy = listOf(mSharedMask.id, mMaskCull.id),
			mesh = quadMesh(-10f, -8f, 24f, 22f), geometryGrid = null, drawOrder = 355f, texturePage = 2,
		)
		val mMaskedInverted = Drawable(
			id = DrawableId("MeshMaskedInverted"), name = "MaskedInverted", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = listOf(mSharedMask.id),
			mesh = quadMesh(140f, 120f, 36f, 34f), geometryGrid = null, drawOrder = 358f, invertMask = true, texturePage = 3,
		)

		// E. 5-mesh chained static + dynamic + 100%-replacement transitive seam hub,
		//    PLUS masked & blended seam meshes so seam drift amplifies visually!
		fun seamMesh(id: String, rot: Deformer.Rotation, drawOrder: Float, page: Int, blend: BlendMode = BlendMode.Normal, masks: List<DrawableId> = emptyList()) =
			Drawable(
				id = DrawableId(id), name = id, parentDeformerId = rot.id,
				blendMode = blend, maskedBy = masks,
				mesh = quadMesh(-12f, -12f, 24f, 24f), geometryGrid = null, drawOrder = drawOrder, texturePage = page,
			)
		val mSeamAnchor = seamMesh("MeshSeamAnchor", rotAnchor, 310f, 1)
		val mSeamMid = seamMesh("MeshSeamMid", rotMid, 312f, 2, masks = listOf(mSharedMask.id))
		val mSeamSideA = seamMesh("MeshSeamSideA", rotSideA, 314f, 3)
		val mSeamSideB = seamMesh("MeshSeamSideB", rotSideB, 316f, 1)
		val mSeamCap = seamMesh("MeshSeamCap", rotCap, 318f, 2, blend = BlendMode.Multiply)

		// F. Hidden/ineligible glue partner with non-zero opacity/drawOrder BlendShape (Cluster 5A & 5D)
		val mHiddenPartner = Drawable(
			id = DrawableId("MeshHiddenPartner"), name = "HiddenPartner", parentDeformerId = rotSideB.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-10f, -10f, 20f, 20f), geometryGrid = null, drawOrder = 319f, isVisible = false, texturePage = 1,
			blendShapes = listOf(
				BlendShapeBinding(pBlend.id, floatArrayOf(0f, 1f), 0, listOf(null, MeshForm(FloatArray(8), drawOrder = 550f, opacity = 1f, multiplyColor = ColorRgb.MultiplyIdentity, screenColor = ColorRgb.ScreenIdentity))),
			),
		)
		val mHiddenSeamHost = Drawable(
			id = DrawableId("MeshHiddenSeamHost"), name = "HiddenSeamHost", parentDeformerId = rotSideA.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-10f, -10f, 20f, 20f), geometryGrid = null, drawOrder = 320f, texturePage = 3,
		)

		// G. Coincident-vertex meshes with distinct keyform offsets glued together (Cluster 5B)
		val mCoincA = Drawable(
			id = DrawableId("MeshCoincA"), name = "CoincA", parentDeformerId = rotCoincA.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			// Vertices 0 and 1 share identical rest position (0, 0), distinguished ONLY by offsets!
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 0f, 0f, 16f, 0f, 16f, 16f),
				uvs = floatArrayOf(0f, 0f, 0.5f, 0f, 1f, 0f, 1f, 1f),
				indices = intArrayOf(0, 2, 3, 1, 2, 3),
			),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-5f, 0f, 5f, 0f, 0f, 0f, 0f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(floatArrayOf(5f, 0f, -5f, 0f, 0f, 0f, 0f, 0f))),
				),
			),
			drawOrder = 325f, texturePage = 1,
		)
		val mCoincB = Drawable(
			id = DrawableId("MeshCoincB"), name = "CoincB", parentDeformerId = rotCoincB.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0f, 0f, 0f, 0f, 16f, 0f, 16f, 16f),
				uvs = floatArrayOf(0f, 0f, 0.5f, 0f, 1f, 0f, 1f, 1f),
				indices = intArrayOf(0, 2, 3, 1, 2, 3),
			),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-3f, 2f, 3f, -2f, 0f, 0f, 0f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(floatArrayOf(3f, -2f, -3f, 2f, 0f, 0f, 0f, 0f))),
				),
			),
			drawOrder = 326f, texturePage = 2,
		)

		// H. DrawOrder flip with fractional separate flooring + duplicate BlendWeightLimit knots + premultiplied glow over alpha=0 + culling
		val mFlipRed = Drawable(DrawableId("MeshFlipRed"), "FlipRed", null, BlendMode.Normal, emptyList(), quadMesh(168f, 44f, 36f, 36f), null, drawOrder = 400f, texturePage = 1)
		val mFlipBlue = Drawable(
			id = DrawableId("MeshFlipBlue"), name = "FlipBlue", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(168f, 44f, 36f, 36f), geometryGrid = null, drawOrder = 390f, texturePage = 2,
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.DRAW_ORDER to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(389f)),
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(391f)),
						),
					),
				),
			),
			blendShapes = listOf(
				BlendShapeBinding(
					parameterId = pBlend.id, keys = floatArrayOf(0f, 1f), neutralIndex = 0,
					forms = listOf(null, MeshForm(FloatArray(8), drawOrder = 491f, opacity = 1f, multiplyColor = ColorRgb.MultiplyIdentity, screenColor = ColorRgb.ScreenIdentity)),
					limits = listOf(
						// Duplicate knot at 0.5f tests left-to-right knot tie-breaking!
						BlendWeightLimit(pLimit.id, listOf(BlendWeightLimitPoint(0f, 0f), BlendWeightLimitPoint(0.5f, 0.5f), BlendWeightLimitPoint(0.5f, 0.5f), BlendWeightLimitPoint(1f, 1f))),
					),
				),
			),
		)
		val mGlow = Drawable(
			id = DrawableId("MeshGlow"), name = "Glow", parentDeformerId = null,
			blendMode = BlendMode.AdditivePremultiplied, maskedBy = emptyList(),
			mesh = quadMesh(214f, 44f, 28f, 28f), geometryGrid = null, drawOrder = 410f, opacity = 0.85f, texturePage = 4,
		)
		val mCullFront = Drawable(DrawableId("MeshCullFront"), "CullFront", null, BlendMode.Normal, emptyList(), quadMesh(214f, 82f, 16f, 18f, backFacing = false), null, drawOrder = 415f, culling = true, texturePage = 3)
		val mCullBack = Drawable(DrawableId("MeshCullBack"), "CullBack", null, BlendMode.Normal, emptyList(), quadMesh(234f, 82f, 16f, 18f, backFacing = true), null, drawOrder = 415f, culling = true, texturePage = 1)

		// I. Nested Isolated Offscreen Groups (Cubism 5.3):
		//    PartIsoOuter (animated OPACITY hitting 0.0 at ParamMove=-1 for zero-opacity culling + animated DRAW_ORDER
		//                  for Section 160 OFFSCREEN_BY_PART_ALIAS + Multiply + mask) -> PartIsoInner (Additive + deformed mesh!)
		val mIsoMask = Drawable(DrawableId("MeshIsoMask"), "IsoMask", null, BlendMode.Normal, emptyList(), quadMesh(180f, 108f, 52f, 50f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mIsoOuterChild = Drawable(DrawableId("MeshIsoOuterChild"), "IsoOuterChild", null, BlendMode.Normal, emptyList(), quadMesh(176f, 106f, 44f, 44f), null, drawOrder = 500f, texturePage = 3)
		val mIsoInnerChild = Drawable(DrawableId("MeshIsoInnerChild"), "IsoInnerChild", rotAnchor.id, BlendMode.Normal, emptyList(), quadMesh(66f, 34f, 28f, 28f), null, drawOrder = 505f, texturePage = 4)

		val partGated = Part(
			id = PartId("PartGated"), name = "Gated", children = emptyList(),
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
						// Partial keyform axis [0.2..1.0] on ParamLimit -> OOB at ParamLimit=0.0 cascades to RotHero!
						listOf(KeyformAxis(pLimit.id, floatArrayOf(0.2f, 1.0f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.8f)),
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(1.0f)),
						),
					),
				),
			),
		)
		val partMain = Part(
			id = PartId("PartMain"), name = "Main",
			children = listOf(
				mUndedupBase, mUndedupStretched, mUndedupAdd, mUndedupEdgeA, mUndedupEdgeB,
				mHero, mCollapsedChild, mSharedMask, mMaskCull, mSharedMaskedCorner, mSharedMaskedInner, mMaskedInverted,
				mSeamAnchor, mSeamMid, mSeamSideA, mSeamSideB, mSeamCap,
				mHiddenPartner, mHiddenSeamHost, mCoincA, mCoincB,
				mFlipRed, mFlipBlue, mGlow, mCullFront, mCullBack, mIsoMask,
			).map { OrgChild.Drawable(it.id) },
		)
		val partIsoInner = Part(
			id = PartId("PartIsoInner"), name = "IsoInner",
			children = listOf(OrgChild.Drawable(mIsoInnerChild.id)),
			groupMode = PartGroupMode.Isolated, drawOrder = 508,
			composite = PartComposite(blendMode = BlendMode.Additive, opacity = 0.8f),
		)
		val partIsoOuter = Part(
			id = PartId("PartIsoOuter"), name = "IsoOuter",
			children = listOf(OrgChild.Drawable(mIsoOuterChild.id), OrgChild.Part(partIsoInner.id)),
			groupMode = PartGroupMode.Isolated, drawOrder = 515,
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.0f)), // Zero-opacity isolated group culling!
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.75f)),
							KeyformCell(intArrayOf(2), ChannelValue.Scalar(1.0f)),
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
				maskedBy = listOf(mIsoMask.id),
				opacity = 0.85f,
				multiplyColor = ColorRgb(0.95f, 0.86f, 0.82f),
				screenColor = ColorRgb(0.02f, 0.04f, 0.05f),
			),
		)

		val dynGlueGrid = ChannelGrids(
			mapOf(
				FormChannel.GLUE_INTENSITY to KeyformGrid<ChannelValue>(
					listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
					listOf(
						KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.25f)),
						KeyformCell(intArrayOf(1), ChannelValue.Scalar(1.0f)),
					),
				),
			),
		)
		val glues = listOf(
			// Chained static + 100%-replacement + dynamic seams
			Glue(mSeamAnchor.id, mSeamMid.id, listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0f, 1f)), id = "SeamAnchorMid"),
			Glue(mSeamSideA.id, mSeamMid.id, listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0.5f, 0.5f)), id = "SeamSideAMid"),
			Glue(mSeamSideB.id, mSeamMid.id, listOf(GluePair(0, 0, 1f, 0f), GluePair(1, 1, 1f, 0f)), id = "SeamSideBMid"),
			Glue(mSeamCap.id, mSeamMid.id, listOf(GluePair(0, 0, 1f, 0f), GluePair(1, 1, 1f, 0f)), channelGrids = dynGlueGrid, id = "SeamCapMid"),
			// Hidden-partner seam (Cluster 5A/5D)
			Glue(mHiddenSeamHost.id, mHiddenPartner.id, listOf(GluePair(0, 0, 0.4f, 0.6f), GluePair(2, 2, 0.5f, 0.5f)), id = "SeamHidden"),
			// Coincident-vertex seam (Cluster 5B)
			Glue(mCoincA.id, mCoincB.id, listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0.5f, 0.5f)), id = "SeamCoinc"),
		)

		val rawPuppet = PuppetModel(
			parameters = listOf(pMove, pRepeat, pBlend, pLimit, pCollapse, pPhysOutX, pPhysOutY, pPhysOutA),
			parts = listOf(partGated, partMain, partIsoOuter, partIsoInner),
			deformers = listOf(warpOuter, rotHero, warpCollapse, rotUnderCollapsed, defHidden, rotAnchor, rotMid, rotSideA, rotSideB, rotCap, rotCoincA, rotCoincB),
			drawables = listOf(
				mUndedupBase, mUndedupStretched, mUndedupAdd, mUndedupEdgeA, mUndedupEdgeB,
				mHero, mCollapsedChild, mSharedMask, mMaskCull, mSharedMaskedCorner, mSharedMaskedInner, mMaskedInverted,
				mSeamAnchor, mSeamMid, mSeamSideA, mSeamSideB, mSeamCap,
				mHiddenPartner, mHiddenSeamHost, mCoincA, mCoincB,
				mFlipRed, mFlipBlue, mGlow, mCullFront, mCullBack, mIsoMask, mIsoOuterChild, mIsoInnerChild,
			),
			rootChildren = listOf(OrgChild.Part(partGated.id), OrgChild.Part(partMain.id), OrgChild.Part(partIsoOuter.id)),
			rootPartId = null,
			glues = glues,
			parameterLinks = listOf(ParameterLink(pMove.id, pRepeat.id)),
			parameterTree = listOf(ParameterNode.Group(ParameterGroupId("GrpMain"), "Main", true, listOf(ParameterNode.Param(pMove.id), ParameterNode.Param(pRepeat.id), ParameterNode.Param(pBlend.id)))),
			canvasWidth = canvasW.toFloat(),
			canvasHeight = canvasH.toFloat(),
			worldOriginX = 96f,
			worldOriginY = -84f,
			pixelsPerUnit = 120f,
			runtimeTarget = RuntimeTarget.Cubism53,
		).withDerivedRenderRoot()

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
			// Multi-writer duplicate-ID group sharing ParamPhysOutA (Cluster 6A)
			RigPhysicsEdit(
				id = "PhysDup", name = "HairSecondary",
				inputs = listOf(PhysicsInput("ParamMove", 100f, PhysicsSourceType.ANGLE, false)),
				outputs = listOf(PhysicsOutput("ParamPhysOutA", 1, 2.0f, 50f, PhysicsSourceType.ANGLE, false)),
				segments = listOf(PhysicsSegment(12f, 0.85f, 0.9f, 1.1f)),
			),
			// Empty-input physics group (Wave-3 non-blocking contract)
			RigPhysicsEdit(
				id = "PhysEmpty", name = "EmptyInput",
				inputs = emptyList(),
				outputs = listOf(PhysicsOutput("ParamPhysOutX", 1, 1.0f, 10f, PhysicsSourceType.X, false)),
				segments = listOf(PhysicsSegment(8f, 0.9f, 0.9f, 1.0f)),
			),
		)

		val liftedIr = RigIrMapper.toIr(rawPuppet)
		val bindings = liftedIr.meshes.associate { it.id to it.page.coerceAtLeast(0) }
		val origIrWithAssets = liftedIr.copy(
			textures = Textures(pages = cmo3Pages.map { TexturePage(it.width, it.height, Bytes.of(it.pngBytes)) }, bindings = bindings),
			physics = toIrPhysics(physicsEdits, fps = 60f),
		)
		val origP2lrtBytes = compileP2lrtDirect(origIrWithAssets)

		// Step 1: Fresh CMO3 (triggers Cmo3AtlasUndedup on shared UV slots!) + Physics -> lazy import -> .psd2live v3 save/reopen
		val fresh = Cmo3Conversion.freshCmo3(liftedIr, cmo3Pages, bindings, "std_corpus", 0L, 0).model
		Cmo3PhysicsInjector.inject(fresh.root as CModelSource, physicsEdits, fps = 60)
		val cmo3Bytes = Cmo3.write(fresh)
		val cmo3Path = tempDir.resolve("std_corpus.cmo3").also { Files.write(it, cmo3Bytes) }

		val lazyImport = Cmo3ModelImport.prepareLazyScene(cmo3Bytes, folderName = "std_corpus.cmo3", sourceUri = "std_corpus.cmo3", config = PipelineConfig(hairSimulationFront = false, hairSimulationBack = false))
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
		val (reopenedDoc, reopenedPreview) = saveAndReopen(doc, cmo3Path, "std_corpus")

		// Verify critical structural invariants survived SceneState -> .psd2live v3
		assertEquals(96f, reopenedDoc.scene.worldOriginX)
		assertEquals(-84f, reopenedDoc.scene.worldOriginY)
		assertEquals(120f, reopenedDoc.scene.pixelsPerUnit)
		assertEquals(listOf("PhysDup", "PhysDup_2", "PhysEmpty"), reopenedDoc.rigEdits.physicsEdits.map { it.id })
		assertFalse(reopenedPreview.rig.puppet.deformers.first { it.id == defHidden.id }.isVisible, "Hidden deformer visibility must survive CMO3 + v3")
		assertTrue(reopenedPreview.rig.puppet.parameters.first { it.id == pRepeat.id }.repeat, "ParamRepeat must survive CMO3 + v3")

		// Step 2: Export MOC3 (V53), P2LRT, CMO3 — PLUS Cubism V42 & V30 downgrade checks on the exact same model!
		val mocDir = Files.createDirectories(tempDir.resolve("std_moc3"))
		val p2lrtDir = Files.createDirectories(tempDir.resolve("std_p2lrt"))
		val cmo3OutDir = Files.createDirectories(tempDir.resolve("std_cmo3"))
		ExportService.writeStaged(reopenedPreview, Moc3Target, ExportService.options(Moc3Target, "model", reopenedPreview.config), mocDir)
		ExportService.writeStaged(reopenedPreview, P2lrtTarget, ExportOptions("model", settings = mapOf("advanced" to "false")), p2lrtDir)
		ExportService.writeStaged(reopenedPreview, Cmo3Target(), ExportOptions("model"), cmo3OutDir)

		val exportedMoc = Moc3Import.fromMocDocument(Moc3.read(Files.readAllBytes(mocDir.resolve("model.moc3"))), null)
		val exportedP2lrtBytes = Files.readAllBytes(p2lrtDir.resolve("model.p2lrt"))
		val reimportedCmo3 = Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(cmo3OutDir.resolve("model.cmo3"))).root as CModelSource)
		assertEquals(120f, exportedMoc.canvas.pixelsPerUnit)
		assertEquals(120f, reimportedCmo3.canvas.pixelsPerUnit)
		assertTrue(exportedMoc.parameters.first { it.id == "ParamRepeat" }.repeat, "ParamRepeat must survive MOC3 V53")

		// Cross-version downgrade check (V42 & V30): ParameterRepeat & transitive seams must survive without proxy bloat!
		val compiledIr = RigIrCompiler.compile(reopenedPreview)
		for (ver in listOf(MocVersion.V42, MocVersion.V30)) {
			val (bytes, _) = Moc3Export.write(compiledIr, ver)
			val rtVerIr = Moc3Import.fromMocDocument(Moc3.read(bytes), null)
			assertTrue(rtVerIr.parameters.first { it.id == "ParamRepeat" }.repeat, "ParamRepeat must NOT be stripped on $ver")
			val seamMeshes = setOf("MeshSeamAnchor", "MeshSeamMid", "MeshSeamSideA", "MeshSeamSideB", "MeshSeamCap")
			for (sid in seamMeshes) {
				val m = rtVerIr.meshes.first { it.id == sid }
				assertTrue(m.offsets?.axes.orEmpty().isEmpty(), "$ver must reconstruct transitive seam $sid without keyform bake fallback")
			}
			// Verify wrap pose on downgraded MOC3 matches Orig IR for ParamRepeat-driven seam mesh!
			val wrapPose = mapOf("ParamMove" to 0.35f, "ParamRepeat" to 12.5f, "ParamPhysOutY" to 4f)
			val eOrig = IrDeformationEvaluator.evaluate(origIrWithAssets, wrapPose)
			val eVer = IrDeformationEvaluator.evaluate(rtVerIr, wrapPose)
			for (sid in seamMeshes) {
				val va = eOrig.worldPositions.getValue(sid)
				val vb = eVer.worldPositions.getValue(sid)
				for (i in va.indices) {
					assertTrue(abs(va[i] - vb[i]) < 2e-2f, "$ver repeat+seam vertex drift on $sid[$i]: orig=${va[i]} ver=${vb[i]}")
				}
			}
		}
		// Companion V53 0-offscreen check (Cluster 1: Sections 152/160 must still be emitted when offscreens is empty)
		val zeroOffscreenIr = compiledIr.copy(parts = compiledIr.parts.map { it.copy(groupMode = io.github.psd2live.format.model.GroupMode.PASS_THROUGH) })
		val (v53ZeroBytes, _) = Moc3Export.write(zeroOffscreenIr, MocVersion.V53)
		val v53ZeroDoc = Moc3.read(v53ZeroBytes)
		assertEquals(zeroOffscreenIr.parts.size, v53ZeroDoc.parts.size, "MOC3 V53 with 0 offscreens must round-trip cleanly")

		// Step 3: 60-Step Multi-Writer Physics Parity (Orig vs RT) — feed settled outputs directly into rig poses!
		val settledPhys = runPhysicsParity(runtime, origP2lrtBytes, exportedP2lrtBytes, listOf("ParamPhysOutX", "ParamPhysOutY", "ParamPhysOutA"))
		assertTrue(settledPhys.values.any { abs(it) > 1e-2f }, "Physics must produce non-trivial motion, got $settledPhys")

		// Step 4: Dense Coupled Multi-Pose 3-Way Evaluation Parity (Orig IR == MOC3 V53 == RT P2LRT)
		val poses = listOf(
			"rest" to mapOf("ParamMove" to 0f, "ParamRepeat" to 0f, "ParamBlend" to 0f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"min_zero_iso_and_oob" to mapOf("ParamMove" to -1f, "ParamRepeat" to 0f, "ParamBlend" to 0f, "ParamLimit" to 0f, "ParamCollapse" to 0f),
			"max_extreme" to mapOf("ParamMove" to 1f, "ParamRepeat" to 8.5f, "ParamBlend" to 1f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"repeat_wrap_pos" to mapOf("ParamMove" to 0.37f, "ParamRepeat" to 12.5f, "ParamBlend" to 0.63f, "ParamLimit" to 0.8f, "ParamCollapse" to 0f),
			"repeat_wrap_neg" to mapOf("ParamMove" to -0.42f, "ParamRepeat" to -3.5f, "ParamBlend" to 0.45f, "ParamLimit" to 0.9f, "ParamCollapse" to 0f),
			"step_switch_lo" to mapOf("ParamMove" to 0.499f, "ParamRepeat" to 3.2f, "ParamBlend" to 0.25f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"step_switch_hi" to mapOf("ParamMove" to 0.500f, "ParamRepeat" to 3.2f, "ParamBlend" to 0.25f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"collapsed_warp" to mapOf("ParamMove" to 0.25f, "ParamRepeat" to 4.0f, "ParamBlend" to 0.5f, "ParamLimit" to 1f, "ParamCollapse" to 1f),
			"physics_driven" to (mapOf("ParamMove" to 0.55f, "ParamRepeat" to 14.2f, "ParamBlend" to 0.72f, "ParamLimit" to 0.85f, "ParamCollapse" to 0f) + settledPhys),
			"off_keyform_mix" to mapOf("ParamMove" to -0.17f, "ParamRepeat" to 6.83f, "ParamBlend" to 0.81f, "ParamLimit" to 0.61f, "ParamCollapse" to 0.4f, "ParamPhysOutX" to 11.3f, "ParamPhysOutY" to -9.7f, "ParamPhysOutA" to 14.2f),
		)

		runtime.load(origP2lrtBytes).use { origRig ->
			runtime.load(exportedP2lrtBytes).use { rig ->
				val origIdxById = origRig.meshIds.withIndex().associate { it.value to it.index }
				val rustIdxById = rig.meshIds.withIndex().associate { it.value to it.index }
				val mulBuf = FloatArray(3)
				val scrBuf = FloatArray(3)
				for ((poseName, pose) in poses) {
					val evalOrig = IrDeformationEvaluator.evaluate(origIrWithAssets, pose)
					val evalMoc = IrDeformationEvaluator.evaluate(exportedMoc, pose)
					origRig.set(pose)
					origRig.evaluate()
					rig.set(pose)
					rig.evaluate()
					for (mesh in origIrWithAssets.meshes) {
						if (!mesh.visible) continue
						val origV = evalOrig.worldPositions.getValue(mesh.id)
						val mocV = evalMoc.worldPositions.getValue(mesh.id)
						val oIdx = origIdxById.getValue(mesh.id)
						val rIdx = rustIdxById.getValue(mesh.id)
						val rustV = rig.vertices(rIdx)
						assertEquals(origV.size, mocV.size, "pose=$poseName mesh=${mesh.id} moc vcount")
						assertEquals(origV.size, rustV.size, "pose=$poseName mesh=${mesh.id} rust vcount")
						for (v in 0 until origV.size / 2) {
							val ox = origV[v * 2]; val oy = origV[v * 2 + 1]
							val mx = mocV[v * 2]; val my = mocV[v * 2 + 1]
							val rx = rustV[v * 2]; val ry = -rustV[v * 2 + 1]
							assertTrue(abs(ox - mx) < 2e-2f && abs(oy - my) < 2e-2f, "Orig vs MOC3 vertex mismatch pose=$poseName mesh=${mesh.id} v=$v orig=($ox,$oy) moc=($mx,$my)")
							assertTrue(abs(ox - rx) < 2e-2f && abs(oy - ry) < 2e-2f, "Orig vs P2LRT vertex mismatch pose=$poseName mesh=${mesh.id} v=$v orig=($ox,$oy) rust=($rx,$ry)")
						}
						val origOp = evalOrig.opacity.getValue(mesh.id)
						val mocOp = evalMoc.opacity.getValue(mesh.id)
						val rustOp = rig.opacity(rIdx)
						assertTrue(abs(origOp - mocOp) < 1e-3f && abs(origOp - rustOp) < 1e-3f, "Opacity mismatch pose=$poseName mesh=${mesh.id}: orig=$origOp moc=$mocOp rust=$rustOp")
						val origDo = evalOrig.drawOrder.getValue(mesh.id)
						val mocDo = evalMoc.drawOrder.getValue(mesh.id)
						val origRustDo = origRig.drawOrder(oIdx)
						val rustDo = rig.drawOrder(rIdx)
						assertTrue(abs(origDo - mocDo) < 1e-2f, "Orig vs MOC3 DrawOrder mismatch pose=$poseName mesh=${mesh.id}: orig=$origDo moc=$mocDo")
						assertTrue(abs(origRustDo - rustDo) < 1e-2f, "Orig vs RT P2LRT DrawOrder mismatch pose=$poseName mesh=${mesh.id}: origRust=$origRustDo rtRust=$rustDo")
						rig.colors(rIdx, mulBuf, scrBuf)
						val oMul = evalOrig.multiplyColor[mesh.id] ?: io.github.psd2live.format.model.Rgb.White
						val oScr = evalOrig.screenColor[mesh.id] ?: io.github.psd2live.format.model.Rgb.Black
						assertTrue(
							abs(oMul.red - mulBuf[0]) < 1e-2f && abs(oMul.green - mulBuf[1]) < 1e-2f && abs(oMul.blue - mulBuf[2]) < 1e-2f &&
								abs(oScr.red - scrBuf[0]) < 1e-2f && abs(oScr.green - scrBuf[1]) < 1e-2f && abs(oScr.blue - scrBuf[2]) < 1e-2f,
							"Color mismatch pose=$poseName mesh=${mesh.id}",
						)
					}
					if (poseName == "repeat_wrap_pos") {
						// Wave-4 separate integer flooring: floor(390.37+0.001) + floor(50.904+0.001) == 440, NOT 441!
						assertEquals(440f, rig.drawOrder(rustIdxById.getValue("MeshFlipBlue")), "Separate BlendShape drawOrder flooring must match Cubism Core")
					}
				}
				// Verify 0.001 step switch actually switched MeshHero opacity sharply between 0.499 and 0.500!
				val opLo = IrDeformationEvaluator.evaluate(exportedMoc, poses.first { it.first == "step_switch_lo" }.second).opacity.getValue("MeshHero")
				val opHi = IrDeformationEvaluator.evaluate(exportedMoc, poses.first { it.first == "step_switch_hi" }.second).opacity.getValue("MeshHero")
				assertTrue(opHi - opLo > 0.45f, "0.001 step-switch must survive CMO3+v3+MOC3: lo=$opLo hi=$opHi")
			}
		}

		// Step 5: End-to-End Pixel Parity (OrigCPU == RtCPU == SwGpu scale=1 & scale=2) across 4 Adversarial Viewports
		// Note: mask_corner shifts (-28, -30) so MeshSharedMaskedCorner straddles (0, 0) while MeshSharedMaskedInner & MeshHero remain in frame!
		val viewports = listOf(
			Triple("fit", canvasW to canvasH, floatArrayOf(1f, 0f, 0f)),
			Triple("zoom_tl", 140 to 108, floatArrayOf(1.5f, -4f, -4f)),
			Triple("zoom_mid", 140 to 108, floatArrayOf(1.5f, -68f, -64f)),
			Triple("mask_corner", 128 to 104, floatArrayOf(1.6f, -44f, -46f)),
		)
		val renderPoses = poses.filter { it.first in setOf("rest", "min_zero_iso_and_oob", "max_extreme", "repeat_wrap_pos", "step_switch_hi", "collapsed_warp", "physics_driven") }
		verifyOrigAndRtCpuGpuParity(runtime, origP2lrtBytes, exportedP2lrtBytes, renderPoses, viewports) { poseName, gpu, vw, _ ->
			// DrawOrder flip with fractional flooring at (186, 62)
			val fo = (62 * vw + 186) * 4
			if (poseName == "rest") {
				assertTrue((gpu[fo].toInt() and 0xFF) > 200 && (gpu[fo + 2].toInt() and 0xFF) < 80, "Rest must show RED on top")
			} else if (poseName == "max_extreme") {
				assertTrue((gpu[fo + 2].toInt() and 0xFF) > 200 && (gpu[fo].toInt() and 0xFF) < 80, "Extreme must flip BLUE on top")
			}
			// Premultiplied Cubism Additive glow over alpha=0 transparent canvas at (228, 58)
			val go = (58 * vw + 228) * 4
			assertEquals(0, gpu[go + 3].toInt() and 0xFF, "AdditivePremultiplied over alpha=0 must keep alpha=0")
			assertTrue((gpu[go].toInt() and 0xFF) > 80, "AdditivePremultiplied over alpha=0 must preserve premultiplied RGB glow")
			// Back-face culling check
			assertEquals(255, gpu[(90 * vw + 222) * 4 + 3].toInt() and 0xFF, "Front-facing culled mesh must draw")
			assertEquals(0, gpu[(90 * vw + 242) * 4 + 3].toInt() and 0xFF, "Back-facing culled mesh must be culled")
		}
	}

	@Test
	fun extendedP2lrtFullCorpusRepresentativeTest() {
		val runtime = loadRuntime()
		val canvasW = 256
		val canvasH = 192
		val (pngAtlas, _) = atlasGradientPage(64)
		val (pngWarm, _) = solidPage(230, 56, 44, size = 32)
		val (pngCool, _) = solidPage(42, 92, 236, size = 32)
		val (pngGreen, _) = solidPage(48, 198, 92, size = 32)
		val (pngGlow, _) = solidPage(255, 165, 42, size = 32)
		val pagePngs = listOf(
			Triple(64, 64, pngAtlas),
			Triple(32, 32, pngWarm),
			Triple(32, 32, pngCool),
			Triple(32, 32, pngGreen),
			Triple(32, 32, pngGlow),
		)

		val pMove = Parameter(ParameterId("ParamMove"), "Move", -1f, 1f, 0f, keys = listOf(-1f, 0f, 0.499f, 0.500f, 1f))
		val pRepeat = Parameter(ParameterId("ParamRepeat"), "Repeat", 0f, 10f, 0f, repeat = true)
		val pBlend = Parameter(ParameterId("ParamBlend"), "Blend", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE)
		val pLimit = Parameter(ParameterId("ParamLimit"), "Limit", 0f, 1f, 1f)
		val pCollapse = Parameter(ParameterId("ParamCollapse"), "Collapse", 0f, 1f, 0f)
		val pPhysOutX = Parameter(ParameterId("ParamPhysOutX"), "PhysOutX", -30f, 30f, 0f)
		val pPhysOutY = Parameter(ParameterId("ParamPhysOutY"), "PhysOutY", -30f, 30f, 0f)
		val pPhysOutA = Parameter(ParameterId("ParamPhysOutA"), "PhysOutA", -30f, 30f, 0f)

		// Warp -> BoneRoot -> BoneTip (cross-space Warp-parented Bone hierarchy with BlendShape + cross-part gating!)
		val warpHost = Deformer.Warp(
			id = DeformerId("WarpHost"), name = "WarpHost", parent = null, partId = PartId("PartRoot"),
			rows = 1, columns = 1, isQuadTransform = true,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0.499f, 0.500f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(0f, 0f, 256f, 0f, 0f, 192f, 256f, 192f))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(1f, 1f, 257f, 1f, 1f, 193f, 257f, 193f))),
					KeyformCell(intArrayOf(2), WarpLatticeForm(floatArrayOf(3f, 2f, 259f, 2f, 3f, 194f, 259f, 194f))),
					KeyformCell(intArrayOf(3), WarpLatticeForm(floatArrayOf(4f, 2f, 260f, 2f, 4f, 194f, 260f, 194f))),
				),
			),
		)
		val warpCollapse = Deformer.Warp(
			id = DeformerId("WarpCollapse"), name = "WarpCollapse", parent = null, partId = PartId("PartRoot"),
			rows = 1, columns = 1, isQuadTransform = true,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pCollapse.id, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(190f, 130f, 230f, 130f, 190f, 170f, 230f, 170f))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(210f, 150f, 210f, 150f, 210f, 150f, 210f, 150f))),
				),
			),
		)
		val rotCollapsed = Deformer.Rotation(
			id = DeformerId("RotCollapsed"), name = "RotCollapsed", parent = warpCollapse.id, partId = PartId("PartRoot"),
			baseAngle = 0f,
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(0.5f, 0.5f, 0f, 1f)))),
		)
		val rotInfluencer = Deformer.Rotation(
			id = DeformerId("RotInfluencer"), name = "RotInfluencer", parent = null, partId = PartId("PartRoot"),
			baseAngle = 0f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pRepeat.id, floatArrayOf(0f, 5f, 10f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(150f, 96f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(154f, 98f, 16f, 1.05f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(150f, 96f, 0f, 1f)),
				),
			),
		)
		val boneRoot = Bone(
			id = BoneId("BoneRoot"), name = "Root", parent = warpHost.id.raw, partId = PartId("PartRoot"),
			restX = 0.5f, restY = 0.5f, restAngle = 0f, length = 0.12f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pPhysOutA.id, floatArrayOf(-30f, 0f, 30f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0.5f, 0.5f, -15f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0.5f, 0.5f, 0f, 1f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(0.5f, 0.5f, 15f, 1.03f)),
				),
			),
			blendShapes = listOf(
				BlendShapeBinding(pBlend.id, floatArrayOf(0f, 1f), 0, listOf(null, RotationForm(0.51f, 0.5f, 6f, 1.01f, false, false, 1f, ColorRgb.MultiplyIdentity, ColorRgb.ScreenIdentity))),
			),
		)
		val boneTip = Bone(
			id = BoneId("BoneTip"), name = "Tip", parent = boneRoot.id.raw, partId = PartId("PartBoneGated"),
			restX = 0.12f, restY = 0f, restAngle = 0f, length = 0.10f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0.12f, 0f, -18f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0.12f, 0f, 22f, 1f)),
				),
			),
		)

		// Dynamically Bone + Warp + WEIGHTED_SUM deformed HostMesh carrying ALL 4 SurfaceSlice cases (PR #122!)
		val hostQuads = listOf(
			floatArrayOf(6f, 64f, 28f, 28f),    // Slice 0: standalone culled with sliceShapes
			floatArrayOf(40f, 64f, 28f, 28f),   // Slice 1: slice-only Isolated group
			floatArrayOf(74f, 64f, 28f, 28f),   // Slice 2: slice + distant plain mesh Isolated group
			floatArrayOf(12f, 114f, 40f, 40f),  // Slice 3: nested 2-level Isolated group (maskedBy + maskedByParts + invert)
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
			influences = listOf(
				// Overweight SKIN_DQS (sum = 1.4 > 1.0) tests DQS scale normalization directly on moving slice vertices!
				DeformInfluence(InfluenceSource.Bone(boneRoot.id), FloatArray(16) { 0.8f }, InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(InfluenceSource.Bone(boneTip.id), FloatArray(16) { 0.6f }, InfluenceBlendMode.SKIN_DQS),
			),
		)
		fun sIdx(qi: Int): IntArray {
			val b = qi * 4
			return intArrayOf(b, b + 1, b + 2, b + 1, b + 3, b + 2)
		}
		val sliceStandalone = SurfaceSlice(
			id = DrawableId("SliceStandalone"), name = "SliceStandalone", meshId = hostMesh.id,
			indices = sIdx(0), culling = true, drawOrder = 210f, texturePage = 1,
			blendShapes = listOf(
				BlendShapeBinding(pBlend.id, floatArrayOf(0f, 1f), 0, listOf(null, PartForm(215f, 0.72f, ColorRgb(0.82f, 1f, 0.9f), ColorRgb(0.05f, 0f, 0.08f)))),
			),
		)
		val sliceOnlyIso = SurfaceSlice(id = DrawableId("SliceOnlyIso"), name = "SliceOnlyIso", meshId = hostMesh.id, indices = sIdx(1), drawOrder = 220f, texturePage = 2)
		val sliceMixedIso = SurfaceSlice(id = DrawableId("SliceMixedIso"), name = "SliceMixedIso", meshId = hostMesh.id, indices = sIdx(2), drawOrder = 230f, texturePage = 3)
		val sliceNestedIso = SurfaceSlice(id = DrawableId("SliceNestedIso"), name = "SliceNestedIso", meshId = hostMesh.id, indices = sIdx(3), drawOrder = 250f, texturePage = 1)

		// All 18 ColorBlend x 5 AlphaBlend modes (90 coupled blend cells in top strip y=2..50!)
		val blendMeshes = ArrayList<Drawable>()
		for (cb in BlendMode.entries) {
			for (ab in AlphaBlendMode.entries) {
				val bx = 2f + cb.ordinal * 14f
				val by = 2f + ab.ordinal * 10f
				blendMeshes += Drawable(
					DrawableId("BmBg_${cb.ordinal}_${ab.ordinal}"), "BmBg", null, BlendMode.Normal, emptyList(),
					quadMesh(bx, by, 12f, 8f, 0.1f, 0.4f, 0.5f, 0.9f), null, drawOrder = 80f, texturePage = 0,
				)
				blendMeshes += Drawable(
					DrawableId("BmTop_${cb.ordinal}_${ab.ordinal}"), "BmTop", null, cb, emptyList(),
					quadMesh(bx + 1.5f, by + 1.2f, 9.2f, 6.2f, 0.5f, 0.1f, 0.95f, 0.65f), null,
					drawOrder = 85f, alphaBlendMode = ab, texturePage = 0,
				)
			}
		}

		// Coupled extended hero meshes: SKIN_LBS + WEIGHTED_SUM + IntensityModulator (base+track+blendShape + OOB clamp)
		// + shared-mask corner pair (PR #121!) + premultiplied ADD glow over alpha=0 + collapsed warp child!
		val mPlainDistant = Drawable(DrawableId("PlainDistant"), "PlainDistant", null, BlendMode.Normal, emptyList(), quadMesh(112f, 134f, 24f, 24f), null, drawOrder = 231f, texturePage = 1)
		val mBgNested = Drawable(DrawableId("BgNested"), "BgNested", null, BlendMode.Normal, emptyList(), quadMesh(6f, 108f, 88f, 56f), null, drawOrder = 240f, texturePage = 0)
		val mMaskNested = Drawable(DrawableId("MaskNested"), "MaskNested", null, BlendMode.Normal, emptyList(), quadMesh(10f, 110f, 52f, 50f), null, drawOrder = 241f, isVisible = false, texturePage = 0)
		val mPartMaskLeaf = Drawable(DrawableId("PartMaskLeaf"), "PartMaskLeaf", null, BlendMode.Normal, emptyList(), quadMesh(28f, 122f, 22f, 26f), null, drawOrder = 242f, texturePage = 3)
		val mSharedMaskExt = Drawable(DrawableId("SharedMaskExt"), "SharedMaskExt", null, BlendMode.Normal, emptyList(), quadMesh(108f, 64f, 86f, 62f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mSharedCornerExt = Drawable(DrawableId("SharedCornerExt"), "SharedCornerExt", null, BlendMode.Normal, listOf(mSharedMaskExt.id), quadMesh(104f, 60f, 28f, 26f), null, drawOrder = 290f, texturePage = 1)
		val mSkinnedLbsMod = Drawable(
			id = DrawableId("SkinnedLbsMod"), name = "SkinnedLbsMod", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = listOf(mSharedMaskExt.id),
			mesh = quadMesh(132f, 70f, 44f, 38f), geometryGrid = null, drawOrder = 300f, texturePage = 2, userData = "ext-hero",
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone(boneRoot.id), floatArrayOf(0.6f, 0.4f, 0.6f, 0.4f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(
					InfluenceSource.DeformerChain(rotInfluencer.id),
					floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f),
					InfluenceBlendMode.WEIGHTED_SUM,
					sourceRestPositions = floatArrayOf(-18f, -26f, 26f, -26f, -18f, 12f, 26f, 12f),
					intensityModulators = listOf(
						IntensityModulator(
							base = 0.6f,
							track = KeyformGrid<ChannelValue>(
								listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
								listOf(KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.3f)), KeyformCell(intArrayOf(1), ChannelValue.Scalar(1.2f))),
							),
						),
					),
				),
			),
		)
		val mGlowExt = Drawable(DrawableId("GlowExt"), "GlowExt", null, BlendMode.AdditivePremultiplied, emptyList(), quadMesh(206f, 66f, 28f, 28f), null, drawOrder = 310f, opacity = 0.85f, texturePage = 4)
		val mCollapsedExt = Drawable(DrawableId("CollapsedExt"), "CollapsedExt", rotCollapsed.id, BlendMode.Normal, emptyList(), quadMesh(-10f, -10f, 20f, 20f), null, drawOrder = 315f, texturePage = 3)

		val partBoneGated = Part(
			id = PartId("PartBoneGated"), name = "BoneGated", children = emptyList(),
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pLimit.id, floatArrayOf(0.2f, 1.0f))),
						listOf(KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.75f)), KeyformCell(intArrayOf(1), ChannelValue.Scalar(1f))),
					),
				),
			),
		)
		val partRoot = Part(
			id = PartId("PartRoot"), name = "Root",
			children = (blendMeshes.map { it.id } + listOf(hostMesh.id, sliceStandalone.id, mBgNested.id, mMaskNested.id, mSharedMaskExt.id, mSharedCornerExt.id, mSkinnedLbsMod.id, mGlowExt.id, mCollapsedExt.id)).map(OrgChild::Drawable),
		)
		val compHalf = PartComposite(opacity = 0.5f)
		val partSliceOnly = Part(PartId("PartSliceOnly"), "SliceOnly", listOf(OrgChild.Drawable(sliceOnlyIso.id)), groupMode = PartGroupMode.Isolated, drawOrder = 220, composite = compHalf)
		val partSliceMixed = Part(PartId("PartSliceMixed"), "SliceMixed", listOf(OrgChild.Drawable(sliceMixedIso.id), OrgChild.Drawable(mPlainDistant.id)), groupMode = PartGroupMode.Isolated, drawOrder = 230, composite = compHalf)
		val partMaskSrc = Part(PartId("PartMaskSrc"), "MaskSrc", listOf(OrgChild.Drawable(mPartMaskLeaf.id)), groupMode = PartGroupMode.Isolated, drawOrder = 242, composite = PartComposite(blendMode = BlendMode.Screen, opacity = 0.7f))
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
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 0f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.0f)), // Zero-opacity isolated group culling!
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.65f)),
							KeyformCell(intArrayOf(2), ChannelValue.Scalar(0.95f)),
						),
					),
					FormChannel.DRAW_ORDER to KeyformGrid<ChannelValue>(
						listOf(KeyformAxis(pMove.id, floatArrayOf(-1f, 1f))),
						listOf(KeyformCell(intArrayOf(0), ChannelValue.Scalar(248f)), KeyformCell(intArrayOf(1), ChannelValue.Scalar(275f))),
					),
				),
			),
			composite = PartComposite(blendMode = BlendMode.Overlay, alphaBlendMode = AlphaBlendMode.Atop, maskedBy = listOf(mMaskNested.id), opacity = 0.85f),
		)

		val allDrawables = blendMeshes + listOf(hostMesh, mPlainDistant, mBgNested, mMaskNested, mPartMaskLeaf, mSharedMaskExt, mSharedCornerExt, mSkinnedLbsMod, mGlowExt, mCollapsedExt)
		val puppet = PuppetModel(
			parameters = listOf(pMove, pRepeat, pBlend, pLimit, pCollapse, pPhysOutX, pPhysOutY, pPhysOutA),
			parts = listOf(partBoneGated, partRoot, partSliceOnly, partSliceMixed, partMaskSrc, partInner, partOuter),
			deformers = listOf(warpHost, warpCollapse, rotCollapsed, rotInfluencer),
			drawables = allDrawables,
			rootChildren = listOf(partBoneGated, partRoot, partSliceOnly, partSliceMixed, partMaskSrc, partOuter).map { OrgChild.Part(it.id) },
			rootPartId = null,
			canvasWidth = canvasW.toFloat(),
			canvasHeight = canvasH.toFloat(),
			worldOriginX = canvasW * 0.5f,
			worldOriginY = -canvasH * 0.5f,
			bones = listOf(boneRoot, boneTip),
			surfaceSlices = listOf(sliceStandalone, sliceOnlyIso, sliceMixedIso, sliceNestedIso),
		).withDerivedRenderRoot()

		val physicsEdits = listOf(
			RigPhysicsEdit(
				id = "ExtPhys", name = "ExtBonePhys",
				inputs = listOf(
					PhysicsInput("ParamMove", 60f, PhysicsSourceType.X, false),
					PhysicsInput("ParamMove", 40f, PhysicsSourceType.Y, true),
					PhysicsInput("ParamRepeat", 80f, PhysicsSourceType.ANGLE, false),
				),
				outputs = listOf(
					PhysicsOutput("ParamPhysOutX", 1, 2.0f, 80f, PhysicsSourceType.X, false),
					PhysicsOutput("ParamPhysOutY", 1, 2.5f, 80f, PhysicsSourceType.Y, false),
					PhysicsOutput("ParamPhysOutA", 1, 5.0f, 100f, PhysicsSourceType.ANGLE, false),
				),
				segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
			),
		)

		// Package into (AssetPool, SceneState, AtlasState) -> .psd2live v3 save/reopen -> P2LRT export!
		val folder = AssetFolder(id = "ext_folder", name = "ext", parentId = null, origin = "ext")
		val pngDecoder: (ByteArray) -> LayerRaster = { png -> PngCodec.read(png).let { LayerRaster(it.width, it.height, it.rgba) } }
		val pageAssetIds = pagePngs.indices.map { AssetId("ext_page_$it") }
		val imageAssets = pagePngs.mapIndexed { idx, (_, _, png) ->
			ImageAsset(pageAssetIds[idx], "page_$idx", folder.id, AssetKind.BITMAP, AssetOrigin.CMO3_LAYER, EncodedPngPixelData(png, pngDecoder), sourceUri = "ext")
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
		).copy(hitAreas = listOf(RigHitArea("HitExtHero", "ExtHero", listOf(mSkinnedLbsMod.id.raw))))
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
			rigEdits = RigEditOverlay(
				physicsEdits = physicsEdits,
				physicsOrder = physicsEdits.map { it.id },
				physicsFps = 60,
				hitAreas = baseScene.hitAreas,
			),
			settings = WorkspaceSettingsCodec.encode(cfg),
			meshOverrides = emptyMap(),
			layout = WorkspaceLayout.Empty,
			assets = pool,
			scene = baseScene,
			atlas = atlasState,
		)

		val directIr = RigIrMapper.toIr(puppet).copy(
			textures = Textures(
				pages = pagePngs.map { (w, h, png) -> TexturePage(w, h, Bytes.of(png)) },
				bindings = puppet.drawables.associate { it.id.raw to it.texturePage } + puppet.surfaceSlices.associate { it.id.raw to it.texturePage },
			),
			physics = toIrPhysics(physicsEdits, fps = 60f),
		)
		val origP2lrtBytes = compileP2lrtDirect(directIr)

		val dummySource = tempDir.resolve("ext_dummy.png").also { Files.write(it, pngAtlas) }
		val (_, reopenedPreview) = saveAndReopen(doc, dummySource, "ext_corpus")
		assertEquals(2, reopenedPreview.rig.puppet.bones.size, "Bones must survive .psd2live v3 round-trip")
		assertEquals(4, reopenedPreview.rig.puppet.surfaceSlices.size, "SurfaceSlices must survive .psd2live v3 round-trip")

		val p2lrtDir = Files.createDirectories(tempDir.resolve("ext_out_p2lrt"))
		ExportService.writeStaged(reopenedPreview, P2lrtTarget, ExportOptions("model", settings = mapOf("advanced" to "false")), p2lrtDir)
		val rtP2lrtBytes = Files.readAllBytes(p2lrtDir.resolve("model.p2lrt"))
		val compiledIr = RigIrCompiler.compile(reopenedPreview)

		val settledPhys = runPhysicsParity(runtime, origP2lrtBytes, rtP2lrtBytes, listOf("ParamPhysOutX", "ParamPhysOutY", "ParamPhysOutA"))

		val poses = listOf(
			"rest" to mapOf("ParamMove" to 0f, "ParamRepeat" to 0f, "ParamBlend" to 0f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"min_zero_iso_and_bone_oob" to mapOf("ParamMove" to -1f, "ParamRepeat" to 0f, "ParamBlend" to 0f, "ParamLimit" to 0f, "ParamCollapse" to 0f),
			"max_extreme" to mapOf("ParamMove" to 1f, "ParamRepeat" to 8.5f, "ParamBlend" to 1f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"repeat_wrap_neg" to mapOf("ParamMove" to 0.3f, "ParamRepeat" to -2.5f, "ParamBlend" to 0.55f, "ParamLimit" to 0.8f, "ParamCollapse" to 0f),
			"step_switch_lo" to mapOf("ParamMove" to 0.499f, "ParamRepeat" to 5.0f, "ParamBlend" to 0.4f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"step_switch_hi" to mapOf("ParamMove" to 0.500f, "ParamRepeat" to 5.0f, "ParamBlend" to 0.4f, "ParamLimit" to 1f, "ParamCollapse" to 0f),
			"collapsed_warp" to mapOf("ParamMove" to 0.2f, "ParamRepeat" to 3.0f, "ParamBlend" to 0.5f, "ParamLimit" to 1f, "ParamCollapse" to 1f),
			"physics_driven" to (mapOf("ParamMove" to 0.6f, "ParamRepeat" to 13.5f, "ParamBlend" to 0.8f, "ParamLimit" to 0.9f, "ParamCollapse" to 0f) + settledPhys),
		)

		// Kotlin IrDeformationEvaluator == Rust P2LRT eval across Bones + SKIN_DQS + SKIN_LBS + WEIGHTED_SUM + SurfaceSlices
		runtime.load(rtP2lrtBytes).use { rig ->
			val rustIdxById = rig.meshIds.withIndex().associate { it.value to it.index }
			for ((poseName, pose) in poses) {
				val kPose = IrDeformationEvaluator.evaluate(compiledIr, pose)
				rig.set(pose)
				rig.evaluate()
				for ((id, rIdx) in rustIdxById) {
					val kV = kPose.worldPositions[id] ?: continue
					val rV = rig.vertices(rIdx)
					assertEquals(kV.size, rV.size, "pose=$poseName id=$id vcount")
					for (v in 0 until kV.size / 2) {
						val kx = kV[v * 2]; val ky = -kV[v * 2 + 1]
						assertTrue(abs(rV[v * 2] - kx) < 2e-2f && abs(rV[v * 2 + 1] - ky) < 2e-2f, "Eval mismatch pose=$poseName id=$id v=$v")
					}
					val kOp = kPose.opacity[id] ?: continue
					assertTrue(abs(kOp - rig.opacity(rIdx)) < 1e-3f, "Opacity mismatch pose=$poseName id=$id: k=$kOp r=${rig.opacity(rIdx)}")
				}
			}
			rig.set(poses.first().second)
			rig.evaluate()
			val heroV = rig.vertices(rustIdxById.getValue("SkinnedLbsMod"))
			val hx = (0 until heroV.size step 2).map { heroV[it] }.average().toFloat()
			val hy = (1 until heroV.size step 2).map { heroV[it] }.average().toFloat()
			val hit = rig.hitTestEx(hx, hy, 0)
			assertTrue(hit.hit && hit.hitAreaId == "HitExtHero", "Expected HitExtHero hit area at ($hx, $hy), got $hit")
		}

		// Multi-Viewport OrigCPU == RtCPU == SwGpu (scale=1 & scale=2) across all 18x5 blends + SurfaceSlices + mask_corner!
		val viewports = listOf(
			Triple("fit", canvasW to canvasH, floatArrayOf(1f, 0f, 0f)),
			Triple("zoom_tl", 140 to 108, floatArrayOf(1.5f, -4f, -4f)),
			Triple("zoom_mid", 140 to 108, floatArrayOf(1.5f, -68f, -54f)),
			Triple("mask_corner", 120 to 96, floatArrayOf(1.6f, -182f, -110f)),
		)
		val renderPoses = poses.filter { it.first in setOf("rest", "min_zero_iso_and_bone_oob", "max_extreme", "collapsed_warp", "physics_driven") }
		verifyOrigAndRtCpuGpuParity(runtime, origP2lrtBytes, rtP2lrtBytes, renderPoses, viewports) { poseName, gpu, vw, _ ->
			// Premultiplied glow over alpha=0 transparent canvas at (220, 80)
			val go = (80 * vw + 220) * 4
			assertEquals(0, gpu[go + 3].toInt() and 0xFF, "Ext AdditivePremultiplied over alpha=0 must keep alpha=0 on $poseName")
			assertTrue((gpu[go].toInt() and 0xFF) > 80, "Ext AdditivePremultiplied over alpha=0 must preserve RGB glow on $poseName")
			// PR #122 SurfaceSlice isolated groups must draw on rest!
			if (poseName == "rest") {
				assertTrue((gpu[(78 * vw + 20) * 4 + 3].toInt() and 0xFF) > 150, "Standalone SurfaceSlice must draw")
				assertTrue((gpu[(78 * vw + 54) * 4 + 3].toInt() and 0xFF) in 100..160, "Slice-only isolated group must draw at ~50% opacity")
				assertTrue((gpu[(78 * vw + 88) * 4 + 3].toInt() and 0xFF) in 100..160, "Mixed isolated group must not clip SurfaceSlice")
				assertTrue((gpu[(146 * vw + 124) * 4 + 3].toInt() and 0xFF) in 100..160, "Mixed isolated group must draw distant plain mesh")
			}
		}
	}
}
