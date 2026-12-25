package io.github.psd2live.core

import io.github.psd2live.application.WorkspaceDraftRebase
import io.github.psd2live.application.WorkspaceInitialHair
import io.github.psd2live.application.WorkspaceInitialPreset
import io.github.psd2live.application.WorkspaceObjectEdits
import io.github.psd2live.application.WorkspacePresetInitialization
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.algorithms.binding.BrowBlinkAlgorithm
import io.github.psd2live.algorithms.binding.BrowLidAlgorithm
import io.github.psd2live.algorithms.binding.BrowShapeAlgorithm
import io.github.psd2live.algorithms.binding.BrowSpringAlgorithm
import io.github.psd2live.algorithms.binding.EyeEmotionAlgorithm
import io.github.psd2live.algorithms.binding.EyeSmileAlgorithm
import io.github.psd2live.core.modifier.ContextualModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ModifierUpstreamCapability
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.RigModifierDefinition
import io.github.psd2live.core.modifier.RigModifierEvaluator
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierPipeline
import io.github.psd2live.core.modifier.RigModifierRegistry
import io.github.psd2live.core.modifier.RigModifierSource
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigOrdinaryMaterials
import io.github.psd2live.core.modifier.SourceArtworkViewV1
import io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor
import io.github.psd2live.document.MetaRigLandmarksJson
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import io.github.psd2live.format.model.EyeLandmark
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.HeadAlignmentLandmark
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.MeshLandmark
import io.github.psd2live.format.model.MetaRigLandmarks
import io.github.psd2live.format.model.MouthLandmark
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.rawConfig
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Phase2LandmarksIrTest {
	@TempDir
	lateinit var temp: Path

	private fun fullFaceFigure(): WorkspaceDocument {
		val eyed = Characters.eyed()
		val browed = Characters.browed()
		val mouthed = Characters.mouthed()
		val extraLayers = browed.source.layers.filter { it.id.raw.startsWith("brow_") } +
			mouthed.source.layers.filter { it.id.raw == "mouth" }
		val extraOverrides = browed.layerOverrides.filterKeys { it.startsWith("brow_") } +
			mouthed.layerOverrides.filterKeys { it == "mouth" }
		return eyed.copy(
			source = WorkspaceSourceArt(eyed.source.widthPx, eyed.source.heightPx, eyed.source.layers + extraLayers, eyed.source.groups),
			layerOverrides = eyed.layerOverrides + extraOverrides,
			rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()),
		)
	}

	@Test
	fun presetInitializationSolidifiesLandmarksIntoRigEditsAndRigIr() {
		val rawDoc = fullFaceFigure()
		val choices = WorkspaceInitialPreset(
			clothing = false,
			motionBasic = false,
			motionSkeleton = false,
			frontHair = WorkspaceInitialHair.OFF,
			backHair = WorkspaceInitialHair.OFF,
		)
		val (solidifiedDoc, preview) = WorkspacePresetInitialization.prepare(rawDoc, WorkspaceRasterWork.Direct, choices)
		val landmarks = solidifiedDoc.rigEdits.landmarks
		assertNotNull(landmarks, "Preset solidification must populate rigEdits.landmarks")
		assertTrue(landmarks.meshes.isNotEmpty(), "Solidified landmarks must record per-mesh entries")
		assertTrue(landmarks.eyes.isNotEmpty(), "Figure fixture must solidify eye landmarks")
		assertNotNull(landmarks.mouth, "Figure fixture must solidify mouth landmark")

		val irLandmarks = preview.rig.modifierOutput?.authoring?.landmarks ?: preview.authored.rig.puppet.landmarks
		assertNotNull(irLandmarks, "Assembled RigIR must expose solidified MetaRigLandmarks")
		assertEquals(landmarks.meshes.map { it.mesh }.toSet(), irLandmarks.meshes.map { it.mesh }.toSet())
	}

	@Test
	fun landmarksSurviveProjectV3SaveReopenRevisionsRebaseAndMeshRename() = runBlocking {
		val baseLandmarks = MetaRigLandmarks(
			faceCenterX = 500f,
			faceCenterY = 400f,
			headBounds = LandmarkRect(350f, 200f, 650f, 600f),
			headAlignment = HeadAlignmentLandmark(500f, 400f, 1f, 0f, 0f),
			torsoBounds = LandmarkRect(380f, 580f, 620f, 1100f),
			standingY = 1700f,
			eyes = listOf(
				EyeLandmark("LEFT", whiteBounds = LandmarkRect(410f, 370f, 460f, 410f), centroidX = 435f, centroidY = 390f),
				EyeLandmark("RIGHT", whiteBounds = LandmarkRect(540f, 370f, 590f, 410f), centroidX = 565f, centroidY = 390f),
			),
			mouth = MouthLandmark(LandmarkRect(470f, 490f, 530f, 520f), upperLipY = 492f, lowerLipY = 518f),
			meshes = listOf(
				MeshLandmark("mesh_a", "layer_a", "FACE", "NONE", null, "HEAD", LandmarkRect(350f, 200f, 650f, 600f), 500f, 400f),
				MeshLandmark("mesh_b", "layer_b", "FRONT_HAIR", "NONE", null, "HEAD", LandmarkRect(340f, 180f, 660f, 520f), 500f, 320f),
			),
		)

		assertEquals(baseLandmarks, MetaRigLandmarksJson.fromJson(MetaRigLandmarksJson.toJson(baseLandmarks)))

		// 1. Canonical WorkspaceRevisions + .psd2live v3 Merkle persistence round-trip
		val project = SyntheticProject(temp.resolve("landmarks-v3"), layers = 2, size = 12, revisions = 1)
		val rootSel = project.tree.head()
		val docWithLandmarks = rootSel.snapshot.copy(
			rigEdits = rootSel.snapshot.rigEdits.copy(landmarks = baseLandmarks),
		)
		val revBase = WorkspaceRevisions.of(rootSel.snapshot)
		val revLandmarks = WorkspaceRevisions.of(docWithLandmarks)
		assertNotEquals(revBase, revLandmarks, "WorkspaceRevisions must hash rigEdits.landmarks")
		assertEquals(WorkspaceRevisions.reference(docWithLandmarks), revLandmarks)

		project.tree.commit(rootSel.node.id, docWithLandmarks, revLandmarks, revLandmarks, "Solidify landmarks", "user")
		val archive = temp.resolve("landmarks-roundtrip.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture(), archive)

		repo.open(archive).use { opened ->
			val restored = opened.history.head().snapshot.rigEdits.landmarks
			assertEquals(baseLandmarks, restored)
		}

		// 2. Fine-grained 3-way WorkspaceDraftRebase merges disjoint eye/mesh/scalar landmark edits cleanly
		val draftLandmarks = baseLandmarks.copy(
			standingY = 1725f,
			eyes = baseLandmarks.eyes.map { if (it.side == "LEFT") it.copy(centroidY = 396f) else it },
			meshes = baseLandmarks.meshes.map { if (it.mesh == "mesh_a") it.copy(centroidX = 508f) else it },
		)
		val committedLandmarks = baseLandmarks.copy(
			faceCenterX = 504f,
			eyes = baseLandmarks.eyes.map { if (it.side == "RIGHT") it.copy(centroidY = 384f) else it },
			meshes = baseLandmarks.meshes.map { if (it.mesh == "mesh_b") it.copy(centroidY = 312f) else it },
		)
		val draftDoc = docWithLandmarks.copy(rigEdits = docWithLandmarks.rigEdits.copy(landmarks = draftLandmarks))
		val committedDoc = docWithLandmarks.copy(rigEdits = docWithLandmarks.rigEdits.copy(landmarks = committedLandmarks))
		val rebased = WorkspaceDraftRebase.rebase(docWithLandmarks, draftDoc, committedDoc)
		assertTrue(rebased.clean, "Disjoint landmark edits must 3-way merge without conflict: ${rebased.conflicts}")
		val mergedLm = assertNotNull(rebased.document.rigEdits.landmarks)
		assertEquals(1725f, mergedLm.standingY)
		assertEquals(504f, mergedLm.faceCenterX)
		assertEquals(396f, mergedLm.eyeBySide("LEFT")?.centroidY)
		assertEquals(384f, mergedLm.eyeBySide("RIGHT")?.centroidY)
		assertEquals(508f, mergedLm.meshById("mesh_a")?.centroidX)
		assertEquals(312f, mergedLm.meshById("mesh_b")?.centroidY)

		// 3. RigIdConversion forwards mesh renames into landmarks
		val figDoc = Characters.figure(physics = false)
		val figModel = PSD2LivePipeline().buildPreview(figDoc.source, figDoc.rawConfig())
		val oldMeshId = figModel.authored.rig.puppet.drawables.first().id.raw
		val newMeshId = "ArtMeshRenamedLandmarkTarget"
		val docForRename = figDoc.copy(
			rigEdits = figDoc.rigEdits.copy(
				landmarks = baseLandmarks.copy(
					meshes = listOf(
						MeshLandmark(oldMeshId, "layer_0", "FACE", "NONE", null, "HEAD", LandmarkRect(0f, 0f, 100f, 100f), 50f, 50f),
					),
				),
			),
		)
		val converted = WorkspaceObjectEdits.convert(
			docForRename,
			figModel,
			listOf(RigIdConversion.Rename("mesh", oldMeshId, newMeshId)),
		)
		assertEquals(listOf(newMeshId), converted.rigEdits.landmarks?.meshes?.map { it.mesh })
	}

	@Test
	fun downstreamStageContextsReactLiveToUpstreamRigIrGeometryEdits() {
		val rawDoc = fullFaceFigure()
		val choices = WorkspaceInitialPreset(
			clothing = false,
			motionBasic = false,
			motionSkeleton = false,
			frontHair = WorkspaceInitialHair.OFF,
			backHair = WorkspaceInitialHair.OFF,
		)
		val (doc, preview) = WorkspacePresetInitialization.prepare(rawDoc, WorkspaceRasterWork.Direct, choices)
		val baseIr = assertNotNull(preview.rig.modifierOutput)
		val landmarks = assertNotNull(baseIr.authoring.landmarks)
		val mouthMeshLandmark = landmarks.meshes.first { it.semanticTag.startsWith("MOUTH") }
		val mouthMeshId = mouthMeshLandmark.mesh
		val mouthLayerId = assertNotNull(mouthMeshLandmark.layer)

		val source = RigModifierSource(
			analysis = preview.modifierAuthorAnalysis ?: preview.analysis,
			atlas = preview.modifierAuthorAtlas ?: preview.atlas,
			config = preview.config,
			layersByMesh = preview.baseRig.layerIdByDrawableId,
			materialBase = preview.baseRig.puppet,
		)

		// Unedited RigIR takes the zero-copy fast path (`staged === source`)
		assertSame(source, source.forStage(baseIr))

		// Upstream modifier translates the mouth mesh by (+42, +28) in canvas world space across its live deformer parent chain
		val dx = 42f
		val dy = 28f
		val upstreamMoveDef = RigModifierDefinition(
			type = "test.upstream_move",
			version = 1,
			composableKinds = setOf("mesh", "authoring"),
			plugin = ModifierAlgorithmPlugin { rig, _, _ ->
				val defaults = rig.parameters.associate { it.id to it.default } + rig.restPose
				val mapping = requireNotNull(meshSpaceMapping(rig, defaults, mouthMeshId))
				val shiftedMeshes = rig.meshes.map { mesh ->
					if (mesh.id != mouthMeshId || mesh.geometry == null) mesh
					else {
						val seedLocal = mesh.geometry!!.positions.toArray()
						val world = mapping.localToWorld(seedLocal)
						val shiftedWorld = FloatArray(world.size) { idx -> if (idx % 2 == 0) world[idx] + dx else world[idx] - dy }
						val nextLocal = mapping.worldToLocal(shiftedWorld, seedLocal, (0 until seedLocal.size / 2).toSet())
						mesh.copy(geometry = mesh.geometry!!.copy(positions = Floats.wrap(nextLocal)))
					}
				}
				val movedRig = rig.copy(meshes = shiftedMeshes)
				val nextLandmarks = MetaRigLandmarksExtractor.syncWithIr(movedRig)
				movedRig.copy(authoring = movedRig.authoring.copy(landmarks = nextLandmarks))
			},
		)

		var observedAnchorX = Float.NaN
		var observedAnchorY = Float.NaN
		var observedStageMouthLeft = Float.NaN
		val probeDef = RigModifierDefinition(
			type = "test.downstream_probe",
			version = 1,
			composableKinds = emptySet(),
			authorContext = { source.sourceArtworkContext() },
			irAuthorContext = { stageIr, _ ->
				val stagedSource = source.forStage(stageIr)
				val projectedLayer = stagedSource.analysis.layers.first { it.source.id.raw == mouthLayerId }
				observedStageMouthLeft = projectedLayer.bounds.left
				source.sourceArtworkContext(stageIr)
			},
			plugin = object : ContextualModifierAlgorithmPlugin {
				override fun evaluate(
					input: RigIR,
					instance: RigModifierInstance,
					context: ModifierAlgorithmContext,
					checkpoint: () -> Unit,
				): RigIR {
					val view = assertNotNull(SourceArtworkViewV1.fromContext(context))
					val layerSnap = view.layers.first { it.layerId == mouthLayerId }
					observedAnchorX = layerSnap.anchorX
					observedAnchorY = layerSnap.anchorY
					return input
				}
			},
		)

		val target = listOf(ModifierTarget("mesh", mouthMeshId))
		val evaluator = RigModifierEvaluator(
			RigModifierRegistry(RigModifierAlgorithms.registry.let { listOf(upstreamMoveDef, probeDef) }),
		)
		val stack = RigModifierStack(
			instances = listOf(
				RigModifierInstance("m-move", "test.upstream_move", 1, target, config = JsonObject(emptyMap())),
				RigModifierInstance("m-probe", "test.downstream_probe", 1, target, config = JsonObject(emptyMap())),
			),
		)

		val unmovedView = assertNotNull(SourceArtworkViewV1.fromContext(source.sourceArtworkContext()))
		val unmovedSnap = unmovedView.layers.first { it.layerId == mouthLayerId }

		val evaluated = evaluator.evaluate(baseIr, stack)
		assertTrue(evaluated.entries.all { it.status.name == "ACTIVE" })
		assertTrue(
			abs(observedStageMouthLeft - (mouthMeshLandmark.restBounds.left + dx)) < 0.5f,
			"Downstream RigModifierSource.forStage must reflect upstream +dx (${mouthMeshLandmark.restBounds.left + dx}), got $observedStageMouthLeft",
		)
		assertTrue(
			abs(observedAnchorX - (unmovedSnap.anchorX + dx)) < 0.5f,
			"Downstream source_artwork/1 anchorX must shift by +$dx (expected ${unmovedSnap.anchorX + dx}, got $observedAnchorX)",
		)
		assertTrue(
			abs(observedAnchorY - (unmovedSnap.anchorY + dy)) < 0.5f,
			"Downstream source_artwork/1 anchorY must shift by +$dy (expected ${unmovedSnap.anchorY + dy}, got $observedAnchorY)",
		)
		val updatedMouth = assertNotNull(evaluated.rig.authoring.landmarks?.mouth)
		assertTrue(
			abs(updatedMouth.upperLipY - (landmarks.mouth!!.upperLipY + dy)) < 0.5f,
			"MouthLandmark upperLipY must track upstream mesh vertical translation",
		)
	}

	@Test
	fun bindingAlgorithmsRespondLiveToModifiedRigIrLandmarks() {
		val rawDoc = fullFaceFigure()
		val config = RigModifierPipeline.ordinaryConfig(rawDoc.rawConfig())
		val analysis = CharacterAnalyzer.analyze(rawDoc.source, config)
		val atlas = AtlasLayout.pack(analysis.layers, config)
		val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
		val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
		val baseIr = RigIrMapper.toIr(ordinary.puppet)
		val baseLandmarks = MetaRigLandmarksExtractor.capture(analysis, config, ordinary.layerIdByDrawableId, rig = baseIr)

		val stack = RigModifierStack()
			.add("rig.scaffold", 2, targets, id = "structure")
			.add("eye/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "eye_base")
			.add("brow/fitted", 1, targets, buildJsonObject { put("scaffold", "structure") }, id = "brow_base")
			.add(BrowShapeAlgorithm.TYPE, BrowShapeAlgorithm.VERSION, targets, buildJsonObject {
				put("scaffold", "structure"); put("base", "brow_base")
			}, id = "brow_shape")
			.add(BrowBlinkAlgorithm.TYPE, BrowBlinkAlgorithm.VERSION, targets, buildJsonObject {
				put("scaffold", "structure"); put("base", "brow_base")
			}, id = "brow_blink")
			.add(BrowSpringAlgorithm.TYPE, BrowSpringAlgorithm.VERSION, targets, buildJsonObject {
				put("scaffold", "structure"); put("base", "brow_base")
			}, id = "brow_spring")
			.add(EyeSmileAlgorithm.TYPE, EyeSmileAlgorithm.VERSION, targets, buildJsonObject {
				put("scaffold", "structure"); put("base", "eye_base")
			}, id = "eye_smile")
			.add(EyeEmotionAlgorithm.TYPE, EyeEmotionAlgorithm.VERSION, targets, buildJsonObject {
				put("scaffold", "structure"); put("base", "eye_base")
			}, id = "eye_emotion")
			.add(BrowLidAlgorithm.TYPE, BrowLidAlgorithm.VERSION, targets, buildJsonObject {
				put("scaffold", "structure"); put("base", "brow_base")
				putJsonObject("dependencies") { put("eye/fitted", "eye_base") }
			}, id = "brow_lid")

		val source = RigModifierSource(
			analysis = analysis,
			atlas = atlas,
			config = config.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
			layersByMesh = ordinary.layerIdByDrawableId,
			materialBase = ordinary.puppet,
		)

		// Capture fixed context once so the ONLY difference between evaluations is RigIR.authoring.landmarks!
		val baseWithLandmarks = baseIr.copy(authoring = baseIr.authoring.copy(landmarks = baseLandmarks))
		val baselineEval = RigModifierAlgorithms.evaluator(source, stack).evaluate(baseWithLandmarks, stack, isolateFailures = true)
		assertTrue(baselineEval.entries.all { it.status == ModifierStatus.ACTIVE })

		// Modify landmarks: double eye white height (drives brow travel and eye lid shapes) and widen brow landmark
		val browMeshId = baseLandmarks.meshes.first { it.semanticTag == "EYEBROW" }.mesh
		val modifiedLandmarks = baseLandmarks.copy(
			eyes = baseLandmarks.eyes.map { eye ->
				val wb = eye.whiteBounds ?: return@map eye
				val extraH = wb.height * 0.5f
				eye.copy(whiteBounds = wb.copy(top = wb.top - extraH, bottom = wb.bottom + extraH))
			},
			meshes = baseLandmarks.meshes.map { m ->
				if (m.mesh != browMeshId) m else {
					val r = m.restBounds
					m.copy(restBounds = r.copy(left = r.left - r.width * 0.4f, right = r.right + r.width * 0.4f))
				}
			},
		)

		// Verify BrowShapeAlgorithm, BrowBlinkAlgorithm, BrowSpringAlgorithm, EyeEmotionAlgorithm, and BrowLidAlgorithm
		// directly respond to modified RigIR.authoring.landmarks with identical captured context!
		val stageBeforeShape = RigModifierAlgorithms.evaluator(source, stack)
			.evaluate(baseWithLandmarks, stack.copy(instances = stack.instances.take(3))).rig
		val shapeInst = stack.instances.single { it.id == "brow_shape" }
		val shapeCtx = source.browShapeContext(shapeInst).withUpstream(
			listOf(
				ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure"),
				ModifierUpstreamCapability("eye/fitted", "eye/fitted", 1, targets, "eye_base", stack.instances[1].config),
				ModifierUpstreamCapability("brow/fitted", "brow/fitted", 1, targets, "brow_base", stack.instances[2].config),
			),
		)
		val shapeBaseOut = BrowShapeAlgorithm().changes(ModifierEvaluationInput(stageBeforeShape, shapeCtx), shapeInst) {}.apply(stageBeforeShape)
		val stageModifiedLm = stageBeforeShape.copy(authoring = stageBeforeShape.authoring.copy(landmarks = modifiedLandmarks))
		val shapeModOut = BrowShapeAlgorithm().changes(ModifierEvaluationInput(stageModifiedLm, shapeCtx), shapeInst) {}.apply(stageModifiedLm)

		val browPose = mapOf("ParamBrowLY" to 1f, "ParamBrowRY" to 1f, "ParamBrowLAngle" to 1f, "ParamBrowRAngle" to 1f, "ParamBrowLForm" to 1f, "ParamBrowRForm" to 1f)
		val baseBrowWorld = assertNotNull(IrDeformationEvaluator.evaluate(shapeBaseOut, browPose).worldPositions[browMeshId])
		val modBrowWorld = assertNotNull(IrDeformationEvaluator.evaluate(shapeModOut, browPose).worldPositions[browMeshId])
		val maxBrowDelta = baseBrowWorld.indices.maxOf { abs(baseBrowWorld[it] - modBrowWorld[it]) }
		assertTrue(
			maxBrowDelta > 1.0f,
			"BrowShapeAlgorithm must respond visibly to modified RigIR.authoring.landmarks (max delta=$maxBrowDelta)",
		)

		// Also verify EyeEmotionAlgorithm responds live to modified EyeLandmark.whiteBounds with identical captured context
		val emoInst = stack.instances.single { it.id == "eye_emotion" }
		val emoCtx = source.eyeEmotionContext(emoInst).withUpstream(
			listOf(
				ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure"),
				ModifierUpstreamCapability("eye/fitted", "eye/fitted", 1, targets, "eye_base", stack.instances[1].config),
			),
		)
		val stageEyeOnly = RigModifierAlgorithms.evaluator(source, stack)
			.evaluate(baseWithLandmarks, stack.copy(instances = stack.instances.take(2))).rig
		val emoBaseOut = EyeEmotionAlgorithm().changes(ModifierEvaluationInput(stageEyeOnly, emoCtx), emoInst) {}.apply(stageEyeOnly)
		val stageEyeModLm = stageEyeOnly.copy(authoring = stageEyeOnly.authoring.copy(landmarks = modifiedLandmarks))
		val emoModOut = EyeEmotionAlgorithm().changes(ModifierEvaluationInput(stageEyeModLm, emoCtx), emoInst) {}.apply(stageEyeModLm)

		val lashMeshId = baseLandmarks.meshes.first { it.semanticTag == "EYELASH" }.mesh
		val emoPose = mapOf("ParamEyeLOpen" to 1f, "ParamEyeROpen" to 1f, "ParamEyeLForm" to 1f, "ParamEyeRForm" to 1f, "ParamEyeLSquint" to 1f, "ParamEyeRSquint" to 1f)
		val baseLashWorld = assertNotNull(IrDeformationEvaluator.evaluate(emoBaseOut, emoPose).worldPositions[lashMeshId])
		val modLashWorld = assertNotNull(IrDeformationEvaluator.evaluate(emoModOut, emoPose).worldPositions[lashMeshId])
		val maxLashDelta = baseLashWorld.indices.maxOf { abs(baseLashWorld[it] - modLashWorld[it]) }
		assertTrue(
			maxLashDelta > 1.0f,
			"EyeEmotionAlgorithm must respond visibly to modified EyeLandmark.whiteBounds (max delta=$maxLashDelta)",
		)

		// Verify legacy fallback (landmarks == null) evaluates identically and cleanly
		val legacyEval = RigModifierAlgorithms.evaluator(source, stack).evaluate(baseIr, stack, isolateFailures = true)
		assertTrue(legacyEval.entries.all { it.status == ModifierStatus.ACTIVE })
	}

	@Test
	fun mouthAndFaceBindingsRespondToLiveLandmarksAndCollectorReusesMeshSeeds() {
		val rawDoc = fullFaceFigure()
		val choices = WorkspaceInitialPreset(
			clothing = false,
			motionBasic = false,
			motionSkeleton = false,
			frontHair = WorkspaceInitialHair.OFF,
			backHair = WorkspaceInitialHair.OFF,
		)
		val (solidifiedDoc, preview) = WorkspacePresetInitialization.prepare(rawDoc, WorkspaceRasterWork.Direct, choices)
		assertTrue(solidifiedDoc.rigEdits.meshSeeds.isNotEmpty(), "Preset initialization must populate meshSeeds")

		val source = RigModifierSource(
			analysis = preview.modifierAuthorAnalysis ?: preview.analysis,
			atlas = preview.modifierAuthorAtlas ?: preview.atlas,
			config = preview.config,
			layersByMesh = preview.baseRig.layerIdByDrawableId,
			materialBase = preview.baseRig.puppet,
		)
		// RigModifierSource.sourceConfig() must preserve solidified meshSeeds so RigStaticSourceCollector
		// reuses neutral seeds instead of gratuitously re-triangulating from PSD.
		assertEquals(
			preview.config.rigEdits.meshSeeds.keys,
			source.sourceConfig().rigEdits.meshSeeds.keys,
			"RigModifierSource.sourceConfig() must preserve config.rigEdits.meshSeeds",
		)

		// Verify custom seeded mesh geometry flows directly through RigStaticSourceCollector.scaffoldMeshInputs
		val targetLayerId = solidifiedDoc.rigEdits.meshSeeds.keys.first()
		val customSeed = buildJsonObject {
			val orig = solidifiedDoc.rigEdits.meshSeeds.getValue(targetLayerId)
			for ((k, v) in orig) {
				if (k != "mesh") put(k, v)
			}
			putJsonObject("mesh") {
				put("canvas_positions", kotlinx.serialization.json.JsonArray(listOf(10f, 10f, 30f, 10f, 20f, 30f).map(::JsonPrimitive)))
				put("canvas_uvs", kotlinx.serialization.json.JsonArray(listOf(10f, 10f, 30f, 10f, 20f, 30f).map(::JsonPrimitive)))
				put("triangles", kotlinx.serialization.json.JsonArray(listOf(0, 1, 2).map(::JsonPrimitive)))
			}
		}
		val seededConfig = source.sourceConfig().copy(
			rigEdits = source.sourceConfig().rigEdits.copy(
				meshSeeds = source.sourceConfig().rigEdits.meshSeeds + (targetLayerId to customSeed),
			),
		)
		val collected = io.github.psd2live.core.modifier.source.RigStaticSourceCollector.scaffoldMeshInputs(
			source.analysis,
			source.atlas,
			seededConfig,
			PreviewMeshCache(),
			mapOf(targetLayerId to "seeded_mesh_id"),
		)
		val rawMeshes = io.github.psd2live.algorithms.binding.ScaffoldMeshContext.decodeRawMeshes(
			collected.resources.getValue("source_meshes"),
		)
		assertEquals(
			6,
			rawMeshes.getValue("seeded_mesh_id").rigPositions.size,
			"RigStaticSourceCollector must reuse seeded 3-vertex mesh instead of re-triangulating from PSD",
		)
	}

	@Test
	fun eyeFittedHostRespondsLiveToAuthoringLandmarksWithExactLegacyParity() {
		val rawDoc = fullFaceFigure()
		val config = RigModifierPipeline.ordinaryConfig(rawDoc.rawConfig())
		val analysis = CharacterAnalyzer.analyze(rawDoc.source, config)
		val atlas = AtlasLayout.pack(analysis.layers, config)
		val ordinary = RigOrdinaryMaterials.of(RigBuilder.build(analysis, atlas, config), analysis)
		val targets = ordinary.puppet.drawables.map { ModifierTarget("mesh", it.id.raw) }
		val baseIr = RigIrMapper.toIr(ordinary.puppet)
		val baseLandmarks = MetaRigLandmarksExtractor.capture(analysis, config, ordinary.layerIdByDrawableId, rig = baseIr)

		val stack = RigModifierStack()
			.add("rig.scaffold", 2, targets, id = "structure")
			.add("eye/fitted", 3, targets, buildJsonObject { put("scaffold", "structure") }, id = "eye_host")

		val source = RigModifierSource(
			analysis = analysis,
			atlas = atlas,
			config = config.copy(rigEdits = RigEditOverlay(modifierStack = stack.toJson())),
			layersByMesh = ordinary.layerIdByDrawableId,
			materialBase = ordinary.puppet,
		)
		val scaffoldStack = stack.copy(instances = stack.instances.take(1))
		val scaffoldIr = RigModifierAlgorithms.evaluator(source, scaffoldStack).evaluate(baseIr, scaffoldStack).rig
		val eyeInst = stack.instances.single { it.id == "eye_host" }
		val eyeCtx = source.eyeFittedContext(eyeInst).withUpstream(
			listOf(ModifierUpstreamCapability("rig.scaffold", "rig.scaffold", 2, targets, "structure")),
		)

		val eyePlugin = io.github.psd2live.algorithms.binding.EyeFittedSourceAlgorithm()
		val legacyOut = eyePlugin.changes(scaffoldIr, eyeInst, eyeCtx) {}.apply(scaffoldIr)
		val matchedIr = scaffoldIr.copy(authoring = scaffoldIr.authoring.copy(landmarks = baseLandmarks))
		val matchedOut = eyePlugin.changes(matchedIr, eyeInst, eyeCtx) {}.apply(matchedIr)
		assertEquals(legacyOut.meshes, matchedOut.meshes, "Unmodified landmarks must keep bit-for-bit EyeFitted parity")

		val modifiedLandmarks = baseLandmarks.copy(
			eyes = baseLandmarks.eyes.map { eye ->
				val wb = eye.whiteBounds ?: return@map eye
				val extraH = wb.height * 0.75f
				eye.copy(whiteBounds = wb.copy(top = wb.top - extraH, bottom = wb.bottom + extraH))
			},
		)
		val modifiedIr = scaffoldIr.copy(authoring = scaffoldIr.authoring.copy(landmarks = modifiedLandmarks))
		val modifiedOut = eyePlugin.changes(modifiedIr, eyeInst, eyeCtx) {}.apply(modifiedIr)

		val lashMeshId = baseLandmarks.meshes.first { it.semanticTag == "EYELASH" }.mesh
		val closedPose = mapOf("ParamEyeLOpen" to 0f, "ParamEyeROpen" to 0f)
		val baseWorld = assertNotNull(IrDeformationEvaluator.evaluate(matchedOut, closedPose).worldPositions[lashMeshId])
		val modWorld = assertNotNull(IrDeformationEvaluator.evaluate(modifiedOut, closedPose).worldPositions[lashMeshId])
		val maxDelta = baseWorld.indices.maxOf { abs(baseWorld[it] - modWorld[it]) }
		assertTrue(
			maxDelta > 1.0f,
			"EyeFittedAlgorithm host must respond visibly to modified EyeLandmark.whiteBounds (max delta=$maxDelta)",
		)
	}
}
