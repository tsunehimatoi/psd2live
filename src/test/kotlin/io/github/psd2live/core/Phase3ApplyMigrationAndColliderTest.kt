package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierEdits
import io.github.psd2live.application.WorkspacePresetSwitch
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.core.modifier.ModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierCapability
import io.github.psd2live.core.modifier.ModifierPanelNode
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierDefinition
import io.github.psd2live.core.modifier.RigModifierEvaluator
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierRegistry
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigMeshCollider
import io.github.psd2live.document.RigParameterEdit
import io.github.psd2live.document.RigRecipe
import io.github.psd2live.document.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.compile.Handling
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.compile.RigIrObjects
import io.github.psd2live.format.model.AdvancedIR
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshColliderIR
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SimBends
import io.github.psd2live.format.model.SimLongRange
import io.github.psd2live.format.model.SimParticles
import io.github.psd2live.format.model.SimStretch
import io.github.psd2live.format.model.SimTarget
import io.github.psd2live.format.model.SimTriangles
import io.github.psd2live.format.model.SimWelds
import io.github.psd2live.format.model.SimulationIR
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase3ApplyMigrationAndColliderTest {
	@TempDir lateinit var temp: Path

	@Test
	fun applyThroughToEndClearsAllGhostStateAndPrefixPrunesUnneededCapabilities() {
		val target = ModifierTarget("part", "body")
		val baseIr = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = emptyList(),
			parts = listOf(Part("body", "Body", emptyList(), drawOrder = 10)),
		)
		val unusedDef = RigModifierDefinition(
			type = "custom.unused",
			version = 1,
			provides = setOf("unused_cap"),
			composableKinds = setOf("part"),
			plugin = ModifierAlgorithmPlugin { rig, _, _ ->
				rig.copy(parts = rig.parts.map { it.copy(drawOrder = it.drawOrder + 1) })
			},
		)
		val neededDef = RigModifierDefinition(
			type = "custom.needed",
			version = 1,
			provides = setOf("needed_cap"),
			composableKinds = setOf("part"),
			plugin = ModifierAlgorithmPlugin { rig, _, _ ->
				rig.copy(parts = rig.parts.map { it.copy(drawOrder = it.drawOrder + 5) })
			},
		)
		val consumerDef = RigModifierDefinition(
			type = "custom.consumer",
			version = 1,
			requires = setOf("needed_cap"),
			composableKinds = setOf("part"),
			plugin = ModifierAlgorithmPlugin { rig, _, _ ->
				rig.copy(parts = rig.parts.map { it.copy(drawOrder = it.drawOrder * 2) })
			},
		)
		val evaluator = RigModifierEvaluator(RigModifierRegistry(listOf(unusedDef, neededDef, consumerDef)))
		val stack = RigModifierStack(
			instances = listOf(
				RigModifierInstance("m-unused", "custom.unused", 1, listOf(target)),
				RigModifierInstance("m-needed", "custom.needed", 1, listOf(target)),
				RigModifierInstance("m-consumer", "custom.consumer", 1, listOf(target)),
			),
			retiredIds = setOf("m-old-removed"),
			overrides = mapOf("m-old-removed" to listOf(buildJsonObject { put("op", "dormant") })),
			organization = listOf(
				ModifierPanelNode(id = "folder/main", name = "Main"),
				ModifierPanelNode(id = "m-unused", parent = "folder/main"),
				ModifierPanelNode(id = "m-needed", parent = "folder/main"),
				ModifierPanelNode(id = "m-consumer", parent = "folder/main"),
			),
		)

		val expectedIr = evaluator.evaluate(baseIr, stack).rig

		// 1. Prefix apply through m-needed: m-unused capability is pruned; m-needed capability is retained for m-consumer.
		val partial = evaluator.applyThrough(baseIr, stack, "m-needed")
		assertEquals(listOf("m-consumer"), partial.stack.instances.map { it.id })
		assertEquals(listOf("m-needed"), partial.stack.appliedCapabilities.map { it.id })
		assertEquals(expectedIr, partial.result.rig)

		// 2. Apply All (through last instance m-consumer): zero ghost state remains on empty stack.
		val full = evaluator.applyThrough(partial.authored, partial.stack, "m-consumer")
		assertTrue(full.stack.instances.isEmpty())
		assertTrue(full.stack.retiredIds.isEmpty(), "Full apply must clear retiredIds")
		assertTrue(full.stack.appliedCapabilities.isEmpty(), "Full apply must clear appliedCapabilities")
		assertTrue(full.stack.appliedNodes.isEmpty(), "Full apply must clear appliedNodes")
		assertTrue(full.stack.overrides.isEmpty(), "Full apply must clear dormant overrides")
		assertNull(full.stack.organization, "Full apply must clear empty organization tree")
		assertEquals(expectedIr, full.authored)
		assertEquals(expectedIr, full.result.rig)
	}

	@Test
	fun applySelectedPromotesIndexZeroAndKeepsAppliedNodesOnlyWhenUpstreamExistsAndAllowsPresetSwitchAfterFullApply() = runBlocking {
		val project = SyntheticProject(temp.resolve("clean-apply-switch"), layers = 2, size = 32, revisions = 1)
		val param = RigParameterEdit("ParamInput", "Input", -1f, 1f, 0f, created = true)
		val baseConfig = PipelineConfig(
			atlasSize = 128,
			meshSpacing = 12,
			rigEdits = RigEditOverlay(
				parameterEdits = listOf(param),
				modifierStack = RigModifierStack().toJson(),
			),
		)
		val baseDoc = project.tree.head().snapshot.copy(
			settings = WorkspaceSettingsCodec.encode(baseConfig),
			rigEdits = baseConfig.rigEdits,
		)
		val builder = WorkspacePreviewBuilder()
		val baseModel = builder.build(baseDoc)
		val meshId = baseModel.rig.puppet.drawables.first().id.raw
		val target = ModifierTarget("mesh", meshId)

		fun motionClip(id: String, name: String, value: Float) = MotionClip(
			id = id,
			name = name,
			loop = false,
			duration = 1f,
			fps = 30f,
			curves = listOf(MotionCurve("ParamInput", listOf(MotionKey(0f, value)))),
		)

		val twoStageStack = RigModifierStack()
			.add("motion", 1, listOf(target), MotionClips.toJson(motionClip("c1", "Clip 1", 0.25f)), id = "m1")
			.add("motion", 1, listOf(target), MotionClips.toJson(motionClip("c2", "Clip 2", 0.75f)), id = "m2")
		val docTwo = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(modifierStack = twoStageStack.toJson()))
		val modelTwo = builder.build(docTwo)
		val expectedIr = RigIrCompiler.compile(modelTwo)

		// 1. scope="selected" on index 1 (unapplied m1 precedes m2): MUST keep m2 in appliedNodes.
		val selectedSecond = WorkspaceModifierEdits.apply(
			WorkspaceDocumentOperation("modifier_apply", buildJsonObject { put("id", "m2"); put("scope", "selected") }),
			docTwo,
			modelTwo,
		)
		val stackAfterSecond = RigModifierStack.fromJson(requireNotNull(selectedSecond.rigEdits.modifierStack))
		assertEquals(listOf("m1", "m2"), stackAfterSecond.instances.map { it.id })
		assertEquals(setOf("m2"), stackAfterSecond.appliedNodes.keys)
		assertEquals(expectedIr, RigIrCompiler.compile(builder.build(selectedSecond)))

		// 2. scope="selected" on index 0 (m1 has no unapplied upstream): promotes to clean prefix apply!
		val modelAfterSecond = builder.build(selectedSecond)
		val selectedFirst = WorkspaceModifierEdits.apply(
			WorkspaceDocumentOperation("modifier_apply", buildJsonObject { put("id", "m1"); put("scope", "selected") }),
			selectedSecond,
			modelAfterSecond,
		)
		val stackAfterFirst = RigModifierStack.fromJson(requireNotNull(selectedFirst.rigEdits.modifierStack))
		assertEquals(listOf("m2"), stackAfterFirst.instances.map { it.id })
		assertEquals(setOf("m2"), stackAfterFirst.appliedNodes.keys)
		assertEquals(expectedIr, RigIrCompiler.compile(builder.build(selectedFirst)))

		// 3. Apply remaining m2 via prefix -> full Apply clears retiredIds & appliedCapabilities cleanly.
		val modelAfterFirst = builder.build(selectedFirst)
		val fullyApplied = WorkspaceModifierEdits.apply(
			WorkspaceDocumentOperation("modifier_apply", buildJsonObject { put("id", "m2"); put("scope", "prefix") }),
			selectedFirst,
			modelAfterFirst,
		)
		val emptyStack = RigModifierStack.fromJson(requireNotNull(fullyApplied.rigEdits.modifierStack))
		assertTrue(emptyStack.instances.isEmpty())
		assertTrue(emptyStack.appliedNodes.isEmpty())
		assertTrue(emptyStack.retiredIds.isEmpty())
		assertTrue(emptyStack.appliedCapabilities.isEmpty())
		assertEquals(expectedIr, RigIrCompiler.compile(builder.build(fullyApplied)))

		// 4. Preset switch succeeds cleanly after full Apply with zero orphaned appliedCapabilities.
		val modelFull = builder.build(fullyApplied)
		val switchedModern = WorkspacePresetSwitch.apply(fullyApplied, "modern", WorkspaceRasterWork.Direct, modelFull)
		val switchedStack = RigModifierStack.fromJson(requireNotNull(switchedModern.rigEdits.modifierStack))
		assertTrue(switchedStack.instances.isNotEmpty())
		assertTrue(switchedStack.appliedCapabilities.isEmpty())

		// 5. Switching to "empty" or "modern" from a legacy pre-fix empty stack with stale appliedCapabilities cleans them.
		val staleEmpty = fullyApplied.copy(
			rigEdits = fullyApplied.rigEdits.copy(
				modifierStack = RigModifierStack(
					appliedCapabilities = listOf(ModifierCapability("motion", 1, listOf(target), id = "stale")),
				).toJson(),
			),
		)
		val cleanedEmpty = WorkspacePresetSwitch.apply(staleEmpty, "empty", WorkspaceRasterWork.Direct, modelFull)
		val cleanedStack = RigModifierStack.fromJson(requireNotNull(cleanedEmpty.rigEdits.modifierStack))
		assertTrue(cleanedStack.appliedCapabilities.isEmpty())
		assertTrue(cleanedStack.retiredIds.isEmpty())
		val switchedFromStale = WorkspacePresetSwitch.apply(staleEmpty, "modern", WorkspaceRasterWork.Direct, modelFull)
		assertTrue(RigModifierStack.fromJson(requireNotNull(switchedFromStale.rigEdits.modifierStack)).appliedCapabilities.isEmpty())
	}

	@Test
	fun pathAPreservesOldMeshVerticesWhilePathBRecomputesModernMeshesResamplesWeightsAndRefreshesLandmarks() = runBlocking {
		val project = SyntheticProject(temp.resolve("path-a-vs-path-b"), layers = 2, size = 48, revisions = 1)
		val initialDoc = project.tree.head().snapshot
		val builder = WorkspacePreviewBuilder()

		// Build an unsolidified v3 project whose current model was built with coarse legacy mesh settings.
		val firstLayerId = initialDoc.source.layers.first().id.raw
		val coarseOverlay = RigEditOverlay(modifierStack = RigModifierStack().toJson())
		val coarseMeshOverrides = mapOf(firstLayerId to MeshSettings(maxEdgeDistance = 48f, interiorDensity = 96f))
		val coarseConfig = PipelineConfig(
			atlasSize = 256,
			recipe = RigRecipe.Legacy,
			meshOverrides = coarseMeshOverrides,
			rigEdits = coarseOverlay,
		)
		val coarseDoc = initialDoc.copy(
			settings = WorkspaceSettingsCodec.encode(coarseConfig),
			meshOverrides = coarseMeshOverrides,
			rigEdits = coarseOverlay,
		)
		val coarseModel = builder.build(coarseDoc)
		val firstDrawable = coarseModel.baseRig.puppet.drawables.single {
			coarseModel.baseRig.ownLayerIdByDrawableId[it.id.raw] == firstLayerId
		}
		val oldMesh = requireNotNull(firstDrawable.mesh)
		val oldVertexCount = oldMesh.vertexCount

		// Attach a per-vertex weight group authored against the old coarse mesh topology.
		val oldWeights = FloatArray(oldVertexCount) { idx -> if (idx == 0) 1f else 0.25f }
		val weightEntry = VertexGroupJournal.encode(
			VertexGroup(name = "Pin", drawableId = DrawableId(firstDrawable.id.raw), kind = VertexGroupKind.PIN, weights = oldWeights),
		)

		// Now open the unsolidified v3 document under current finer mesh generation settings.
		val unsolidifiedV3 = coarseDoc.copy(
			meshOverrides = mapOf(firstLayerId to MeshSettings(maxEdgeDistance = 8f, interiorDensity = 12f)),
			rigEdits = coarseDoc.rigEdits.copy(
				authoringJournal = listOf(weightEntry),
				meshSeeds = emptyMap(),
				landmarks = null,
			),
		)
		assertTrue(ProjectMigrationGateway.requiresDocumentSolidification(unsolidifiedV3))

		// Preview recompute detects mesh geometry changes on v3 unsolidified document.
		val recomputePreview = ProjectMigrationGateway.previewRecompute(unsolidifiedV3, coarseModel)
		assertFalse(recomputePreview.exactMatch)
		assertTrue("meshes" in recomputePreview.changedFields)

		// Path A (lossless_solidify): preserves the exact old coarse mesh vertices from coarseModel!
		val pathADoc = ProjectMigrationGateway.applyDocumentPath(
			unsolidifiedV3,
			coarseModel,
			ProjectMigrationPath.LOSSLESS_SOLIDIFY,
		)
		assertFalse(ProjectMigrationGateway.requiresDocumentSolidification(pathADoc))
		val pathASeed = requireNotNull(pathADoc.rigEdits.meshSeeds[firstLayerId])
		val pathAPositions = pathASeed.getValue("mesh").jsonObject.getValue("canvas_positions").jsonArray
		val pathATriangles = pathASeed.getValue("mesh").jsonObject.getValue("triangles").jsonArray.map { it.jsonPrimitive.int }
		assertEquals(oldVertexCount * 2, pathAPositions.size, "Path A must preserve exact old coarse vertex count")
		assertEquals(oldMesh.indices.toList(), pathATriangles, "Path A must preserve exact old coarse triangles")
		assertNotNull(pathADoc.rigEdits.landmarks)

		// Path B (recompute_modern): recomputes fresh mesh vertices under current modern rules, resamples weights, refreshes landmarks!
		val pathBDoc = ProjectMigrationGateway.applyDocumentPath(
			unsolidifiedV3,
			coarseModel,
			ProjectMigrationPath.RECOMPUTE_MODERN,
		)
		assertFalse(ProjectMigrationGateway.requiresDocumentSolidification(pathBDoc))
		assertTrue(pathBDoc.config().recipe.modern, "Path B must adopt modern recipe rules")
		val pathBSeed = requireNotNull(pathBDoc.rigEdits.meshSeeds[firstLayerId])
		val pathBPositions = pathBSeed.getValue("mesh").jsonObject.getValue("canvas_positions").jsonArray
		val newVertexCount = pathBPositions.size / 2
		assertNotEquals(
			pathAPositions,
			pathBPositions,
			"Path B must genuinely recompute mesh vertices under current settings instead of reusing old vertices",
		)
		assertTrue(newVertexCount > oldVertexCount, "Finer MeshSettings (maxEdgeDistance=8) should produce more vertices ($newVertexCount) than coarse 48 ($oldVertexCount)")

		// Verify weights were spatially resampled by MeshSpatialResampler to match the recomputed vertex count.
		val resampledEntry = pathBDoc.rigEdits.authoringJournal.single {
			it["op"]?.jsonPrimitive?.content == VertexGroupJournal.PUT
		}
		val resampledWeights = resampledEntry.getValue("weights").jsonArray.map { it.jsonPrimitive.float }
		assertEquals(newVertexCount, resampledWeights.size, "Path B must spatially resample vertex weights to recomputed topology")
		assertTrue(resampledWeights.any { it > 0.5f }, "Resampled weights must preserve spatial pin distribution")

		// Verify MetaRigLandmarks were refreshed from the recomputed geometry.
		val pathBLandmarks = assertNotNull(pathBDoc.rigEdits.landmarks)
		assertTrue(pathBLandmarks.meshes.any { it.mesh == firstDrawable.id.raw })
	}

	@Test
	fun meshColliderLifts32BitSimMaskLimitTo64BitAndPreservesExplicitSimIdsAndAccurateLossReporting() {
		fun emptySim(id: String) = SimulationIR(
			id = id,
			fps = 60f,
			substeps = 1,
			gravityX = 0f,
			gravityY = -9.8f,
			windX = 0f,
			windY = 0f,
			pinCompliance = 0f,
			targets = listOf(SimTarget("m0", 3)),
			particles = SimParticles(
				Floats.values(0f, 1f, 1f), Floats.values(0f, 0f, 0f), Floats.values(0f, 0f, 0f),
				Floats.values(1f, 0f, 0f), Floats.values(0f, 0f, 0f), Floats.values(0f, 0f, 0f),
				Floats.values(0f, 0f, 0f), listOf("", "", ""), Ints.values(0, 0, 0),
			),
			stretch = SimStretch(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			triangles = SimTriangles(Ints.Empty, Ints.Empty, Ints.Empty, Floats.Empty),
			bends = SimBends(Ints.Empty, Ints.Empty, Floats.Empty),
			welds = SimWelds(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			longRange = SimLongRange(Ints.Empty, Ints.Empty, Floats.Empty),
			parameters = emptyList(),
			physicsGroups = emptyList(),
			statics = emptyList(),
		)

		val mesh = Mesh(
			id = "m0",
			name = "Mesh0",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 5f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = null,
		)
		val baseIr = RigIR(canvas = Canvas(100f, 100f), parameters = emptyList(), meshes = listOf(mesh))

		// 1. 40 simulations: bits 0, 31, 32, 39 are ALL set without truncating at bit 31, and 0 overflow losses!
		val sims40 = List(40) { i -> emptySim("sim_$i") }
		val cfg40 = PipelineConfig(
			rigEdits = RigEditOverlay(
				meshColliders = listOf(
					RigMeshCollider(meshId = "m0", simIds = listOf("sim_0", "sim_31", "sim_32", "sim_39")),
				),
			),
		)
		val adv40 = RigIrCompiler.applyRuntimeExtensions(
			base = baseIr,
			config = cfg40,
			meshOnly = false,
			advanced = AdvancedIR(simulations = sims40),
		)
		val col40 = adv40.meshColliders.single()
		val expectedMask40 = (1L shl 0) or (1L shl 31) or (1L shl 32) or (1L shl 39)
		assertEquals(expectedMask40, col40.simMask, "Must map simulations at indices 32..63 into 64-bit simMask without truncating at bit 31")
		assertEquals(listOf("sim_0", "sim_31", "sim_32", "sim_39"), col40.simIds)
		assertEquals(emptyList(), ExportService.runtimeBoundaryLosses(baseIr.copy(advanced = adv40), advancedRuntimeTarget = true))

		// Binary round-trip of the 40-sim IR preserves 64-bit simMask and simIds losslessly.
		val ir40 = baseIr.copy(advanced = adv40)
		assertEquals(ir40, RigIrBinary.decode(RigIrBinary.encode(ir40)))
		assertEquals(ir40, RigIrObjects.join(RigIrObjects.split(ir40)))

		// 2. 70 simulations: simIds still preserves indices >= 64 losslessly, and ExportService only flags overflow beyond 64.
		val sims70 = List(70) { i -> emptySim("sim_$i") }
		val cfg70 = PipelineConfig(
			rigEdits = RigEditOverlay(
				meshColliders = listOf(
					RigMeshCollider(meshId = "m0", simIds = listOf("sim_63", "sim_65", "sim_69")),
				),
			),
		)
		val adv70 = RigIrCompiler.applyRuntimeExtensions(
			base = baseIr,
			config = cfg70,
			meshOnly = false,
			advanced = AdvancedIR(simulations = sims70),
		)
		val col70 = adv70.meshColliders.single()
		assertEquals(1L shl 63, col70.simMask)
		assertEquals(listOf("sim_63", "sim_65", "sim_69"), col70.simIds)
		val losses70 = ExportService.runtimeBoundaryLosses(baseIr.copy(advanced = adv70), advancedRuntimeTarget = true)
		assertEquals(6, losses70.size, "Only simulations beyond 64 should report bitmask ceiling loss")
		assertEquals((64..69).map { "sim_$it" }, losses70.map { it.objectId })
		assertTrue(losses70.all { it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED })

		// 3. Legacy 32-bit widening never sign-extends bit 31 while keeping -1 as all-sims (-1L).
		assertEquals(-1L, MeshColliderIR.widenLegacySimMask(-1))
		assertEquals(1L shl 31, MeshColliderIR.widenLegacySimMask(1 shl 31))
		assertEquals(0L, MeshColliderIR.widenLegacySimMask(0))
	}
}
