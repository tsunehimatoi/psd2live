/**
 * End-to-end full-pipeline feature matrix regression tests for standard Cubism
 * and extended P2LRT rigs across export, round-trip, physics, and CPU/GPU rendering.
 */
package io.github.psd2live.core

import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceLayout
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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Corpus-representative, tightly coupled full-pipeline CI regression suites.
 *
 * 1. [standardCubismFullCorpusRepresentativeTest]: Standard Cubism (`cmo3` + `.psd2live` v3 +
 *    `moc3` V53/V42/V30 + `.p2lrt` + CPU/GPU) end-to-end parity comparing pre-CMO3 reference
 *    evaluation & pixels directly against post-round-trip MOC3 and P2LRT CPU/GPU (`scale=1` & `2`).
 * 2. [extendedP2lrtFullCorpusRepresentativeTest]: Extended `.p2lrt` (`.psd2live` v3 + `.p2lrt` +
 *    Kotlin IR vs Rust CPU/GPU) combining native `Bone` hierarchies inside `Warp`s, `SKIN_DQS`,
 *    `SKIN_LBS`, `WEIGHTED_SUM` + `IntensityModulator`, `SurfaceSlice` x nested `Isolated` groups,
 *    all 18x5 blend modes, multi-writer physics, `HitArea`, and adversarial viewports.
 */
class FullPipelineFeatureMatrixTest {
	@TempDir lateinit var tempDir: Path

	@Test
	fun standardCubismFullCorpusRepresentativeTest() {
		val runtime = FullPipelineTestFixtures.loadRuntime()
		val fx = FullPipelineTestFixtures.buildStandardCubismFixture()

		// Step 1: Fresh CMO3 (triggers Cmo3AtlasUndedup on shared UV slots) + Physics -> lazy import -> .psd2live v3 save/reopen
		val fresh = Cmo3Conversion.freshCmo3(fx.liftedIr, fx.cmo3Pages, fx.bindings, "std_corpus", 0L, 0).model
		Cmo3PhysicsInjector.inject(fresh.root as CModelSource, fx.physicsEdits, fps = 60)
		val cmo3Bytes = Cmo3.write(fresh)
		val cmo3Path = tempDir.resolve("std_corpus.cmo3").also { Files.write(it, cmo3Bytes) }

		val lazyImport = Cmo3ModelImport.prepareLazyScene(
			cmo3Bytes,
			folderName = "std_corpus.cmo3",
			sourceUri = "std_corpus.cmo3",
			config = PipelineConfig(hairSimulationFront = false, hairSimulationBack = false),
		)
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
		val (reopenedDoc, reopenedPreview) = FullPipelineTestFixtures.saveAndReopen(tempDir, doc, cmo3Path, "std_corpus")

		assertEquals(96f, reopenedDoc.scene.worldOriginX)
		assertEquals(-84f, reopenedDoc.scene.worldOriginY)
		assertEquals(120f, reopenedDoc.scene.pixelsPerUnit)
		assertEquals(listOf("PhysDup", "PhysDup_2", "PhysEmpty"), reopenedDoc.rigEdits.physicsEdits.map { it.id })
		assertFalse(reopenedPreview.rig.puppet.deformers.first { it.id == fx.defHiddenId }.isVisible, "Hidden deformer visibility must survive CMO3 + v3")
		assertTrue(reopenedPreview.rig.puppet.parameters.first { it.id == fx.pRepeatId }.repeat, "ParamRepeat must survive CMO3 + v3")

		// Step 2: Export MOC3 (V53), P2LRT, CMO3 — PLUS Cubism V42 & V30 downgrade checks on the exact same model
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
			val wrapPose = mapOf("ParamMove" to 0.35f, "ParamRepeat" to 12.5f, "ParamPhysOutY" to 4f)
			val eOrig = IrDeformationEvaluator.evaluate(fx.origIrWithAssets, wrapPose)
			val eVer = IrDeformationEvaluator.evaluate(rtVerIr, wrapPose)
			for (sid in seamMeshes) {
				val va = eOrig.worldPositions.getValue(sid)
				val vb = eVer.worldPositions.getValue(sid)
				for (i in va.indices) {
					assertTrue(abs(va[i] - vb[i]) < 2e-2f, "$ver repeat+seam vertex drift on $sid[$i]: orig=${va[i]} ver=${vb[i]}")
				}
			}
		}
		val zeroOffscreenIr = compiledIr.copy(parts = compiledIr.parts.map { it.copy(groupMode = GroupMode.PASS_THROUGH) })
		val (v53ZeroBytes, _) = Moc3Export.write(zeroOffscreenIr, MocVersion.V53)
		val v53ZeroDoc = Moc3.read(v53ZeroBytes)
		assertEquals(zeroOffscreenIr.parts.size, v53ZeroDoc.parts.size, "MOC3 V53 with 0 offscreens must round-trip cleanly")

		// Step 3: 60-Step Multi-Writer Physics Parity (Orig vs RT)
		val settledPhys = FullPipelineTestFixtures.runPhysicsParity(
			runtime, fx.origP2lrtBytes, exportedP2lrtBytes, listOf("ParamPhysOutX", "ParamPhysOutY", "ParamPhysOutA"),
		)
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

		runtime.load(fx.origP2lrtBytes).use { origRig ->
			runtime.load(exportedP2lrtBytes).use { rig ->
				val origIdxById = origRig.meshIds.withIndex().associate { it.value to it.index }
				val rustIdxById = rig.meshIds.withIndex().associate { it.value to it.index }
				val mulBuf = FloatArray(3)
				val scrBuf = FloatArray(3)
				for ((poseName, pose) in poses) {
					val evalOrig = IrDeformationEvaluator.evaluate(fx.origIrWithAssets, pose)
					val evalMoc = IrDeformationEvaluator.evaluate(exportedMoc, pose)
					origRig.set(pose)
					origRig.evaluate()
					rig.set(pose)
					rig.evaluate()
					for (mesh in fx.origIrWithAssets.meshes) {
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
						val oMul = evalOrig.multiplyColor[mesh.id] ?: Rgb.White
						val oScr = evalOrig.screenColor[mesh.id] ?: Rgb.Black
						assertTrue(
							abs(oMul.red - mulBuf[0]) < 1e-2f && abs(oMul.green - mulBuf[1]) < 1e-2f && abs(oMul.blue - mulBuf[2]) < 1e-2f &&
								abs(oScr.red - scrBuf[0]) < 1e-2f && abs(oScr.green - scrBuf[1]) < 1e-2f && abs(oScr.blue - scrBuf[2]) < 1e-2f,
							"Color mismatch pose=$poseName mesh=${mesh.id}",
						)
					}
					if (poseName == "repeat_wrap_pos") {
						assertEquals(440f, rig.drawOrder(rustIdxById.getValue("MeshFlipBlue")), "Separate BlendShape drawOrder flooring must match Cubism Core")
					}
				}
				val opLo = IrDeformationEvaluator.evaluate(exportedMoc, poses.first { it.first == "step_switch_lo" }.second).opacity.getValue("MeshHero")
				val opHi = IrDeformationEvaluator.evaluate(exportedMoc, poses.first { it.first == "step_switch_hi" }.second).opacity.getValue("MeshHero")
				assertTrue(opHi - opLo > 0.45f, "0.001 step-switch must survive CMO3+v3+MOC3: lo=$opLo hi=$opHi")
			}
		}

		// Step 5: End-to-End Pixel Parity (OrigCPU == RtCPU == SwGpu scale=1 & scale=2) across 4 Adversarial Viewports
		val viewports = listOf(
			Triple("fit", fx.canvasW to fx.canvasH, floatArrayOf(1f, 0f, 0f)),
			Triple("zoom_tl", 140 to 108, floatArrayOf(1.5f, -4f, -4f)),
			Triple("zoom_mid", 140 to 108, floatArrayOf(1.5f, -68f, -64f)),
			Triple("mask_corner", 128 to 104, floatArrayOf(1.6f, -44f, -46f)),
		)
		val renderPoses = poses.filter { it.first in setOf("rest", "min_zero_iso_and_oob", "max_extreme", "repeat_wrap_pos", "step_switch_hi", "collapsed_warp", "physics_driven") }
		FullPipelineTestFixtures.verifyOrigAndRtCpuGpuParity(runtime, fx.origP2lrtBytes, exportedP2lrtBytes, renderPoses, viewports) { poseName, gpu, vw, _ ->
			val fo = (62 * vw + 186) * 4
			if (poseName == "rest") {
				assertTrue((gpu[fo].toInt() and 0xFF) > 200 && (gpu[fo + 2].toInt() and 0xFF) < 80, "Rest must show RED on top")
			} else if (poseName == "max_extreme") {
				assertTrue((gpu[fo + 2].toInt() and 0xFF) > 200 && (gpu[fo].toInt() and 0xFF) < 80, "Extreme must flip BLUE on top")
			}
			val go = (58 * vw + 228) * 4
			assertEquals(0, gpu[go + 3].toInt() and 0xFF, "AdditivePremultiplied over alpha=0 must keep alpha=0")
			assertTrue((gpu[go].toInt() and 0xFF) > 80, "AdditivePremultiplied over alpha=0 must preserve premultiplied RGB glow")
			assertEquals(255, gpu[(90 * vw + 222) * 4 + 3].toInt() and 0xFF, "Front-facing culled mesh must draw")
			assertEquals(0, gpu[(90 * vw + 242) * 4 + 3].toInt() and 0xFF, "Back-facing culled mesh must be culled")
		}
	}

	@Test
	fun extendedP2lrtFullCorpusRepresentativeTest() {
		val runtime = FullPipelineTestFixtures.loadRuntime()
		val fx = FullPipelineTestFixtures.buildExtendedP2lrtFixture(tempDir)

		val (_, reopenedPreview) = FullPipelineTestFixtures.saveAndReopen(tempDir, fx.doc, fx.dummySource, "ext_corpus")
		assertEquals(2, reopenedPreview.rig.puppet.bones.size, "Bones must survive .psd2live v3 round-trip")
		assertEquals(4, reopenedPreview.rig.puppet.surfaceSlices.size, "SurfaceSlices must survive .psd2live v3 round-trip")

		val p2lrtDir = Files.createDirectories(tempDir.resolve("ext_out_p2lrt"))
		ExportService.writeStaged(reopenedPreview, P2lrtTarget, ExportOptions("model", settings = mapOf("advanced" to "false")), p2lrtDir)
		val rtP2lrtBytes = Files.readAllBytes(p2lrtDir.resolve("model.p2lrt"))
		val compiledIr = RigIrCompiler.compile(reopenedPreview)

		val settledPhys = FullPipelineTestFixtures.runPhysicsParity(
			runtime, fx.origP2lrtBytes, rtP2lrtBytes, listOf("ParamPhysOutX", "ParamPhysOutY", "ParamPhysOutA"),
		)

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

		val viewports = listOf(
			Triple("fit", fx.canvasW to fx.canvasH, floatArrayOf(1f, 0f, 0f)),
			Triple("zoom_tl", 140 to 108, floatArrayOf(1.5f, -4f, -4f)),
			Triple("zoom_mid", 140 to 108, floatArrayOf(1.5f, -68f, -54f)),
			Triple("mask_corner", 120 to 96, floatArrayOf(1.6f, -182f, -110f)),
		)
		val renderPoses = poses.filter { it.first in setOf("rest", "min_zero_iso_and_bone_oob", "max_extreme", "collapsed_warp", "physics_driven") }
		FullPipelineTestFixtures.verifyOrigAndRtCpuGpuParity(runtime, fx.origP2lrtBytes, rtP2lrtBytes, renderPoses, viewports) { poseName, gpu, vw, _ ->
			val go = (80 * vw + 220) * 4
			assertEquals(0, gpu[go + 3].toInt() and 0xFF, "Ext AdditivePremultiplied over alpha=0 must keep alpha=0 on $poseName")
			assertTrue((gpu[go].toInt() and 0xFF) > 80, "Ext AdditivePremultiplied over alpha=0 must preserve RGB glow on $poseName")
			if (poseName == "rest") {
				assertTrue((gpu[(78 * vw + 20) * 4 + 3].toInt() and 0xFF) > 150, "Standalone SurfaceSlice must draw")
				assertTrue((gpu[(78 * vw + 54) * 4 + 3].toInt() and 0xFF) in 100..160, "Slice-only isolated group must draw at ~50% opacity")
				assertTrue((gpu[(78 * vw + 88) * 4 + 3].toInt() and 0xFF) in 100..160, "Mixed isolated group must not clip SurfaceSlice")
				assertTrue((gpu[(146 * vw + 124) * 4 + 3].toInt() and 0xFF) in 100..160, "Mixed isolated group must draw distant plain mesh")
			}
		}
	}
}
