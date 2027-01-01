/**
 * Shared fixture builders and CPU/GPU parity helpers for full-pipeline feature matrix tests.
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
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput as IrPhysicsInput
import io.github.psd2live.format.model.PhysicsNormalization as IrPhysicsNormalization
import io.github.psd2live.format.model.PhysicsOutput as IrPhysicsOutput
import io.github.psd2live.format.model.PhysicsSegment as IrPhysicsSegment
import io.github.psd2live.format.model.PhysicsSource as IrPhysicsSource
import io.github.psd2live.format.model.RigIR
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
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.runtime.P2lrtTarget
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal object FullPipelineTestFixtures {
	data class StandardCubismFixture(
		val canvasW: Int,
		val canvasH: Int,
		val cmo3Pages: List<Cmo3Conversion.AtlasPage>,
		val physicsEdits: List<RigPhysicsEdit>,
		val liftedIr: RigIR,
		val bindings: Map<String, Int>,
		val origIrWithAssets: RigIR,
		val origP2lrtBytes: ByteArray,
		val defHiddenId: DeformerId,
		val pRepeatId: ParameterId,
	)

	data class ExtendedP2lrtFixture(
		val canvasW: Int,
		val canvasH: Int,
		val doc: WorkspaceDocument,
		val dummySource: Path,
		val origP2lrtBytes: ByteArray,
	)

	fun loadRuntime(): P2lRuntime {
		val requireNative = System.getenv("PSD2LIVE_NATIVE_REQUIRED") == "1"
		val rt = P2lRuntime.load()
		if (rt == null || !rt.gpuSupported) {
			check(!requireNative) { "Native p2l_runtime with GPU support is required" }
			assumeTrue(false, "Native p2l_runtime GPU support unavailable")
		}
		return checkNotNull(rt)
	}

	/** Rich 64x64 atlas page with distinct per-texel colors and full opacity in interior [2..62] + edge alpha ramp. */
	fun atlasGradientPage(size: Int = 64): Pair<ByteArray, ByteArray> {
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

	fun solidPage(r: Int, g: Int, b: Int, a: Int = 255, size: Int = 32): Pair<ByteArray, ByteArray> {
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

	fun quadMesh(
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

	fun toIrPhysics(edits: List<RigPhysicsEdit>, fps: Float): Physics =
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

	fun compileP2lrtDirect(ir: RigIR): ByteArray {
		val files = LinkedHashMap<String, ByteArray>()
		Compiler.export(P2lrtTarget, ir, ExportOptions("direct", settings = mapOf("advanced" to "false"))) { name, bytes ->
			files[name] = bytes
		}
		return checkNotNull(files["direct.p2lrt"]) { "P2lrtTarget did not emit direct.p2lrt" }
	}

	fun saveAndReopen(
		tempDir: Path,
		document: WorkspaceDocument,
		originalSource: Path,
		projectId: String,
	): Pair<WorkspaceDocument, RigPreviewModel> = runBlocking {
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

	fun runPhysicsParity(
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

	fun assertImageMatch(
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

	fun verifyOrigAndRtCpuGpuParity(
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
								assertImageMatch("OrigCPU vs RtCPU pose=$poseName vp=$vpName", origCpu, rtCpu, vw, vh, maxAllowedChannelDiff = 4, maxGt32Pct = 0.0f)

								assertNotNull(target.ensure(vw, vh, samples = 0, scale = 1))
								assertTrue(gpu.drawRig(target, rtRig, texIds, vw, vh, scale, ox, oy))
								val gpu1 = checkNotNull(target.readPixels(vw, vh))
								assertImageMatch("RtCPU vs SwGpu(s1) pose=$poseName vp=$vpName", rtCpu, gpu1, vw, vh, maxAllowedChannelDiff = 2, maxGt32Pct = 0.0f)
								if (vpName == "fit") extraFitChecks(poseName, gpu1, vw, vh)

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

	fun buildStandardCubismFixture(): StandardCubismFixture {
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

		val pMove = Parameter(ParameterId("ParamMove"), "Move", -1f, 1f, 0f, ParameterKind.NORMAL, keys = listOf(-1f, -0.0f, 0.499f, 0.500f, 1f))
		val pRepeat = Parameter(ParameterId("ParamRepeat"), "Repeat", 0f, 10f, 0f, ParameterKind.NORMAL, repeat = true)
		val pBlend = Parameter(ParameterId("ParamBlend"), "Blend", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE, keys = listOf(0f, 1f))
		val pLimit = Parameter(ParameterId("ParamLimit"), "Limit", 0f, 1f, 1f, ParameterKind.NORMAL)
		val pCollapse = Parameter(ParameterId("ParamCollapse"), "Collapse", 0f, 1f, 0f, ParameterKind.NORMAL)
		val pPhysOutX = Parameter(ParameterId("ParamPhysOutX"), "PhysOutX", -30f, 30f, 0f)
		val pPhysOutY = Parameter(ParameterId("ParamPhysOutY"), "PhysOutY", -30f, 30f, 0f)
		val pPhysOutA = Parameter(ParameterId("ParamPhysOutA"), "PhysOutA", -30f, 30f, 0f)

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
			opacity = 1.4f,
			multiplyColor = ColorRgb(0.96f, 0.9f, 0.92f),
			screenColor = ColorRgb(0.02f, 0.04f, 0.03f),
		)
		val rotHero = Deformer.Rotation(
			id = DeformerId("RotHero"),
			name = "RotHero",
			parent = warpOuter.id,
			partId = PartId("PartGated"),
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
		val defHidden = Deformer.Rotation(
			id = DeformerId("DefHidden"),
			name = "DefHidden",
			parent = null,
			partId = PartId("PartMain"),
			baseAngle = 0f,
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(12f, 12f, 0f, 1f)))),
			isVisible = false,
		)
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
		val mCollapsedChild = Drawable(
			id = DrawableId("MeshCollapsedChild"), name = "CollapsedChild", parentDeformerId = rotUnderCollapsed.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
			mesh = quadMesh(-10f, -10f, 20f, 20f), geometryGrid = null, drawOrder = 360f, texturePage = 3,
		)
		val mSharedMask = Drawable(DrawableId("MeshSharedMask"), "SharedMask", null, BlendMode.Normal, emptyList(), quadMesh(24f, 24f, 130f, 110f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mMaskCull = Drawable(DrawableId("MeshMaskCull"), "MaskCull", null, BlendMode.Normal, emptyList(), quadMesh(20f, 20f, 140f, 120f, backFacing = true), null, drawOrder = 200f, culling = true, isVisible = false, texturePage = 1)
		val mSharedMaskedCorner = Drawable(
			id = DrawableId("MeshSharedMaskedCorner"), name = "SharedMaskedCorner", parentDeformerId = null,
			blendMode = BlendMode.Normal, maskedBy = listOf(mSharedMask.id, mMaskCull.id),
			mesh = quadMesh(16f, 18f, 28f, 26f), geometryGrid = null, drawOrder = 340f, texturePage = 1,
		)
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
		val mCoincA = Drawable(
			id = DrawableId("MeshCoincA"), name = "CoincA", parentDeformerId = rotCoincA.id,
			blendMode = BlendMode.Normal, maskedBy = emptyList(),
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
		val mIsoMask = Drawable(DrawableId("MeshIsoMask"), "IsoMask", null, BlendMode.Normal, emptyList(), quadMesh(180f, 108f, 52f, 50f), null, drawOrder = 200f, isVisible = false, texturePage = 0)
		val mIsoOuterChild = Drawable(DrawableId("MeshIsoOuterChild"), "IsoOuterChild", null, BlendMode.Normal, emptyList(), quadMesh(176f, 106f, 44f, 44f), null, drawOrder = 500f, texturePage = 3)
		val mIsoInnerChild = Drawable(DrawableId("MeshIsoInnerChild"), "IsoInnerChild", rotAnchor.id, BlendMode.Normal, emptyList(), quadMesh(66f, 34f, 28f, 28f), null, drawOrder = 505f, texturePage = 4)

		val partGated = Part(
			id = PartId("PartGated"), name = "Gated", children = emptyList(),
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid<ChannelValue>(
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
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.0f)),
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
			Glue(mSeamAnchor.id, mSeamMid.id, listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0f, 1f)), id = "SeamAnchorMid"),
			Glue(mSeamSideA.id, mSeamMid.id, listOf(GluePair(0, 0, 0.5f, 0.5f), GluePair(1, 1, 0.5f, 0.5f)), id = "SeamSideAMid"),
			Glue(mSeamSideB.id, mSeamMid.id, listOf(GluePair(0, 0, 1f, 0f), GluePair(1, 1, 1f, 0f)), id = "SeamSideBMid"),
			Glue(mSeamCap.id, mSeamMid.id, listOf(GluePair(0, 0, 1f, 0f), GluePair(1, 1, 1f, 0f)), channelGrids = dynGlueGrid, id = "SeamCapMid"),
			Glue(mHiddenSeamHost.id, mHiddenPartner.id, listOf(GluePair(0, 0, 0.4f, 0.6f), GluePair(2, 2, 0.5f, 0.5f)), id = "SeamHidden"),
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
			RigPhysicsEdit(
				id = "PhysDup", name = "HairSecondary",
				inputs = listOf(PhysicsInput("ParamMove", 100f, PhysicsSourceType.ANGLE, false)),
				outputs = listOf(PhysicsOutput("ParamPhysOutA", 1, 2.0f, 50f, PhysicsSourceType.ANGLE, false)),
				segments = listOf(PhysicsSegment(12f, 0.85f, 0.9f, 1.1f)),
			),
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

		return StandardCubismFixture(
			canvasW = canvasW,
			canvasH = canvasH,
			cmo3Pages = cmo3Pages,
			physicsEdits = physicsEdits,
			liftedIr = liftedIr,
			bindings = bindings,
			origIrWithAssets = origIrWithAssets,
			origP2lrtBytes = origP2lrtBytes,
			defHiddenId = defHidden.id,
			pRepeatId = pRepeat.id,
		)
	}

	fun buildExtendedP2lrtFixture(tempDir: Path): ExtendedP2lrtFixture {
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

		val hostQuads = listOf(
			floatArrayOf(6f, 64f, 28f, 28f),
			floatArrayOf(40f, 64f, 28f, 28f),
			floatArrayOf(74f, 64f, 28f, 28f),
			floatArrayOf(12f, 114f, 40f, 40f),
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
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.0f)),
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

		return ExtendedP2lrtFixture(canvasW, canvasH, doc, dummySource, origP2lrtBytes)
	}
}
