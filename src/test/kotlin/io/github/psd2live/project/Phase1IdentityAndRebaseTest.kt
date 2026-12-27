package io.github.psd2live.project

import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.algorithms.simulation.GlueRole
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakedAxis
import io.github.psd2live.algorithms.simulation.SimBakedMode
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimInputRange
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.simulation.SimWallCollider
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingMotion
import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDraftRebase
import io.github.psd2live.application.WorkspaceInitialHair
import io.github.psd2live.application.WorkspaceInitialPreset
import io.github.psd2live.application.WorkspaceObjectEdits
import io.github.psd2live.application.WorkspacePresetInitialization
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRasterWork
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.BakedWeightInput
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.core.sim.CollisionVertexPaint
import io.github.psd2live.core.sim.SimMeshCollisionPaint
import io.github.psd2live.document.*
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class Phase1IdentityAndRebaseTest {

	private fun threeHairFixture(): Pair<WorkspaceDocument, RigPreviewModel> {
		val base = Characters.figure(physics = false)
		val hairTemplate = base.source.layers.first { it.name == "front_hair" }
		fun cloneLayer(rawId: String, layerName: String, layerOrder: Int): SourceLayer = object : SourceLayer by hairTemplate {
			override val id: LayerId = LayerId(rawId)
			override val name: String = layerName
			override val order: Int = layerOrder
		}
		val extra2 = cloneLayer("front_hair_2", "front_hair_2", hairTemplate.order + 1)
		val extra3 = cloneLayer("front_hair_3", "front_hair_3", hairTemplate.order + 2)
		val nextLayers = base.source.layers + listOf(extra2, extra3)
		val nextSource = object : SourceArt by base.source {
			override val layers: List<SourceLayer> = nextLayers
		}
		val hairOverride = LayerClassificationOverride(LayerType.PRESET, SemanticTag.FRONT_HAIR, Side.NONE, "", 0)
		val rawDoc = base.copy(
			source = nextSource,
			layerOverrides = base.layerOverrides + mapOf(
				hairTemplate.id.raw to hairOverride,
				"front_hair_2" to hairOverride,
				"front_hair_3" to hairOverride,
			),
			rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()),
		)
		val choices = WorkspaceInitialPreset(
			clothing = false,
			motionBasic = false,
			motionSkeleton = false,
			frontHair = WorkspaceInitialHair.OFF,
			backHair = WorkspaceInitialHair.OFF,
		)
		return WorkspacePresetInitialization.prepare(rawDoc, WorkspaceRasterWork.Direct, choices)
	}

	@Test
	fun stableDrawableIdsSurviveSiblingDeletionAndReclassification() = runBlocking {
		val (initialDoc, initialModel) = threeHairFixture()
		val layersByName = initialDoc.source.layers.associateBy { it.name }
		val hair1Id = layersByName.getValue("front_hair").id.raw
		val hair2Id = layersByName.getValue("front_hair_2").id.raw
		val hair3Id = layersByName.getValue("front_hair_3").id.raw

		// 1. splitDrawableIds must be locked immediately alongside meshSeeds.
		assertEquals(initialDoc.rigEdits.meshSeeds.keys, initialDoc.rigEdits.splitDrawableIds.keys)
		val hair1Mesh = initialDoc.rigEdits.splitDrawableIds.getValue(hair1Id)
		val hair2Mesh = initialDoc.rigEdits.splitDrawableIds.getValue(hair2Id)
		val hair3Mesh = initialDoc.rigEdits.splitDrawableIds.getValue(hair3Id)
		assertNotEquals(hair1Mesh, hair2Mesh)
		assertNotEquals(hair2Mesh, hair3Mesh)

		// 2. Even if splitDrawableIds were cleared (simulating a Phase-0 archive), deleting front_hair
		// must NOT renumber front_hair_2 or front_hair_3.
		val unpinnedDoc = initialDoc.copy(rigEdits = initialDoc.rigEdits.copy(splitDrawableIds = emptyMap()))
		val pipeline = PSD2LivePipeline()
		val previewBuilder = WorkspacePreviewBuilder()
		val afterDelete = WorkspaceDocumentEdits.apply(
			WorkspaceDocumentOperation("layer_delete", buildJsonObject { put("layer_id", hair1Id) }),
			unpinnedDoc,
			initialModel,
		).let { previewBuilder.normalizeMeshEdits(it, initialModel) }
		val rebuiltAfterDelete = pipeline.buildPreview(afterDelete.source, afterDelete.config())

		assertEquals(hair2Mesh, rebuiltAfterDelete.rig.ownLayerIdByDrawableId.entries.single { it.value == hair2Id }.key)
		assertEquals(hair3Mesh, rebuiltAfterDelete.rig.ownLayerIdByDrawableId.entries.single { it.value == hair3Id }.key)
		assertFalse(hair1Id in afterDelete.rigEdits.meshSeeds)

		// 3. Reclassifying front_hair_2 to HEADWEAR and rebuilding must also keep hair2Mesh and hair3Mesh intact.
		val reclassified = afterDelete.copy(
			layerOverrides = afterDelete.layerOverrides + (hair2Id to LayerClassificationOverride(
				LayerType.PRESET, SemanticTag.HEADWEAR, Side.NONE, "", 0
			))
		).let { previewBuilder.normalizeMeshEdits(it, rebuiltAfterDelete) }
		val rebuiltAfterRetag = pipeline.buildPreview(reclassified.source, reclassified.config())
		assertEquals(hair2Mesh, rebuiltAfterRetag.rig.ownLayerIdByDrawableId.entries.single { it.value == hair2Id }.key)
		assertEquals(hair3Mesh, rebuiltAfterRetag.rig.ownLayerIdByDrawableId.entries.single { it.value == hair3Id }.key)
	}

	@Test
	fun fineGrainedDraftRebaseMergesOverlaySubfieldsAndRejectsRewrittenTargetJournal() {
		val firstMesh = "ArtMeshFirst"
		val firstLayer = "layer_a"
		val secondLayer = "layer_b"
		val base = WorkspaceDocument(
			source = WorkspaceSourceArt(16, 16, emptyList(), emptyList()),
			layerVisibility = emptyMap(),
			deletedLayerIds = emptySet(),
			layerOverrides = emptyMap(),
			parentOverrides = emptyMap(),
			rigEdits = RigEditOverlay(
				authoringJournal = listOf(buildJsonObject { put("command", "base") }),
			),
		)

		// Draft edits touchPolicies, colliders, deletedLayerIds, and appends "draft" to journal.
		val draft = base.copy(
			deletedLayerIds = setOf(firstLayer),
			rigEdits = base.rigEdits.copy(
				authoringJournal = base.rigEdits.authoringJournal + buildJsonObject { put("command", "draft") },
				touchPolicies = mapOf(firstMesh to TouchPolicy.OCCLUDER),
				colliders = listOf(RigCollider(id = "col_head", meshId = firstMesh, radiusA = 12f)),
			),
		)
		// Commit edits physicsEdits, deletedLayerIds (different layer), and appends "agent" to journal.
		val physics = PhysicsGenerator.presetRules(
			PhysicsGenerator.Presets(true, false, false),
			setOf("ParamAngleX", "ParamAngleZ", "ParamHairFront"),
		).first().copy(id = "phys_hair")
		val next = base.copy(
			deletedLayerIds = setOf(secondLayer),
			rigEdits = base.rigEdits.copy(
				authoringJournal = base.rigEdits.authoringJournal + buildJsonObject { put("command", "agent") },
				physicsEdits = listOf(physics),
			),
		)

		val merged = WorkspaceDraftRebase.rebase(base, draft, next)
		assertTrue(merged.clean, "Disjoint RigEditOverlay and deletedLayerIds edits must merge cleanly: ${merged.conflicts}")
		assertEquals(setOf(secondLayer, firstLayer), merged.document.deletedLayerIds)
		assertEquals(mapOf(firstMesh to TouchPolicy.OCCLUDER), merged.document.rigEdits.touchPolicies)
		assertEquals(listOf("col_head"), merged.document.rigEdits.colliders.map { it.id })
		assertEquals(listOf("phys_hair"), merged.document.rigEdits.physicsEdits.map { it.id })
		assertEquals(
			listOf("base", "agent", "draft"),
			merged.document.rigEdits.authoringJournal.map { it.getValue("command").jsonPrimitive.content },
		)

		// If the committed document rewrote authoringJournal (e.g., checkpoint/reset), draft's journal append must NOT
		// silently concatenate onto the rewritten journal, while non-conflicting overlay subfields still carry over!
		val nextRewrittenJournal = next.copy(
			rigEdits = next.rigEdits.copy(authoringJournal = listOf(buildJsonObject { put("command", "checkpoint") }))
		)
		val partial = WorkspaceDraftRebase.rebase(base, draft, nextRewrittenJournal)
		assertEquals(listOf("rigEdits"), partial.conflicts)
		assertEquals(
			listOf("checkpoint"),
			partial.document.rigEdits.authoringJournal.map { it.getValue("command").jsonPrimitive.content },
		)
		assertEquals(mapOf(firstMesh to TouchPolicy.OCCLUDER), partial.document.rigEdits.touchPolicies)
	}

	@Test
	fun unifiedIdConversionForwardsAllSideTablesAndModifierConfigs() {
		val doc = Characters.figure(physics = false)
		val model = PSD2LivePipeline().buildPreview(doc.source, doc.config())
		val drawables = model.authored.rig.puppet.drawables
		assertTrue(drawables.size >= 3)
		val oldMesh = drawables[1].id.raw
		val colliderMesh = drawables[0].id.raw
		val firstDeformer = model.authored.rig.puppet.deformers.first()
		val oldDeformer = firstDeformer.id.raw
		val deformerKind = if (firstDeformer is io.github.psd2live.rig.model.Deformer.Warp) "warp" else "rotation"
		val oldParam = model.authored.rig.puppet.parameters.first().id.raw

		val newMesh = "ArtMeshCustomHair"
		val newColliderMesh = "ArtMeshCustomHead"
		val newDeformer = "DeformCustomRoot"
		val newParam = "ParamCustomDrive"

		val sampleInput = PhysicsGenerator.presetRules(
			PhysicsGenerator.Presets(true, false, false),
			setOf("ParamAngleX", "ParamAngleZ", "ParamHairFront"),
		).first().inputs.first().copy(parameter = oldParam)

		val simBake = SimBakeResult(
			fingerprint = "fp1",
			vertexCounts = mapOf(oldMesh to 4),
			statics = listOf(SimBakedAxis(oldParam, floatArrayOf(-1f, 1f), mapOf(oldMesh to listOf(FloatArray(8), FloatArray(8))))),
			modes = listOf(SimBakedMode(SimBakedAxis("ParamSim1", floatArrayOf(-1f, 1f), mapOf(oldMesh to listOf(FloatArray(8), FloatArray(8)))), 2f, 0.8f)),
		)
		val simEdit = RigSimEdit(
			id = "sim_hair",
			name = "Hair Sim",
			kind = SimKind.HAIR,
			targets = listOf(oldMesh),
			glueRoles = mapOf((if (oldMesh <= colliderMesh) "$oldMesh|$colliderMesh" else "$colliderMesh|$oldMesh") to GlueRole.PIN),
			inputs = listOf(sampleInput),
			inputRanges = mapOf(oldParam to SimInputRange(-15f, 15f)),
			staticInputs = listOf(oldParam),
			forcedInputs = listOf(oldParam),
			colliders = listOf(SimCollider(mesh = colliderMesh, a = 0, radius = 10f)),
			collisionPaint = listOf(SimMeshCollisionPaint(oldMesh, listOf(CollisionVertexPaint(0, CollisionVertexKind.SOLID, 1f)))),
			walls = listOf(SimWallCollider(id = "wall1", mesh = colliderMesh, vertex = 0, points = listOf(0f, 0f, 10f, 10f))),
			bake = simBake,
		)
		val stack = RigModifierStack()
			.add("simulation", 1, listOf(ModifierTarget("mesh", oldMesh)), simEdit.toJson())
			.let { st ->
				val instId = st.instances.single().id
				st.copy(
					instances = st.instances.map { it.copy(parameterProviders = mapOf(oldParam to "upstream")) },
					pendingWeightEdits = mapOf(instId to listOf(BakedWeightInput(oldMesh, "pin", 0, "PIN", listOf(1f)))),
				)
			}

		val richDoc = doc.copy(
			parentOverrides = mapOf(doc.source.layers.first().id.raw to oldDeformer),
			rigEdits = doc.rigEdits.copy(
				parameterEdits = listOf(RigParameterEdit(oldParam, "Drive", -30f, 30f, 0f)),
				keyformSetEdits = listOf(
					RigKeyformSetEdit(
						target = RigTargetRef(RigTargetKind.ART_MESH, oldMesh),
						coordinate = mapOf(oldParam to 10f),
						channels = RigKeyformChannelsEdit(opacity = 0.8f),
					)
				),
				warpEdits = listOf(RigWarpEdit("WarpChild1", "Child", oldDeformer, listOf(oldMesh))),
				swingEdits = listOf(
					RigSwingEdit(
						id = "sw1",
						name = "Swing",
						targets = listOf(oldDeformer),
						motions = listOf(SwingMotion(SwingKind.LATERAL, listOf(oldParam))),
					)
				),
				simEdits = listOf(simEdit),
				hitAreas = listOf(RigHitArea("HitHair", "Hair", listOf(oldMesh))),
				touchPolicies = mapOf(oldMesh to TouchPolicy.INTERACTIVE),
				meshColliders = listOf(RigMeshCollider(meshId = colliderMesh, openEdges = listOf(0, 1))),
				dynamicSurfaces = listOf(RigDynamicSurface(id = "surf1", meshId = oldMesh)),
				colliders = listOf(
					RigCollider(id = "c_mesh", meshId = colliderMesh, radiusA = 8f),
					RigCollider(id = "c_def", deformerId = oldDeformer, radiusA = 8f),
				),
				logicGraph = RigLogicGraphEdit(
					script = "float x = $oldParam * 0.5;",
					nodes = listOf(RigLogicNode("n1", "param_in", config = mapOf("parameter" to oldParam), defaults = mapOf(oldParam to 0f))),
				),
				modifierStack = stack.toJson(),
			),
		)

		val converted = WorkspaceObjectEdits.convert(
			richDoc,
			model,
			listOf(
				RigIdConversion.Rename("mesh", oldMesh, newMesh),
				RigIdConversion.Rename("mesh", colliderMesh, newColliderMesh),
				RigIdConversion.Rename(deformerKind, oldDeformer, newDeformer),
				RigIdConversion.Rename("parameter", oldParam, newParam),
			),
		)

		assertEquals(newDeformer, converted.parentOverrides.values.single())
		val ov = converted.rigEdits
		assertEquals(listOf(newParam), ov.parameterEdits.map { it.id })
		assertEquals(newMesh, ov.keyformSetEdits.single().target.id)
		assertEquals(setOf(newParam), ov.keyformSetEdits.single().coordinate.keys)
		assertEquals(newDeformer, ov.warpEdits.single().parentId)
		assertEquals(listOf(newMesh), ov.warpEdits.single().meshIds)
		assertEquals(listOf(newDeformer), ov.swingEdits.single().targets)
		assertEquals(listOf(newParam), ov.swingEdits.single().parameterIds)
		assertEquals(listOf(newMesh), ov.hitAreas.single().meshes)
		assertEquals(mapOf(newMesh to TouchPolicy.INTERACTIVE), ov.touchPolicies)
		assertEquals(newColliderMesh, ov.meshColliders.single().meshId)
		assertEquals(newMesh, ov.dynamicSurfaces.single().meshId)
		assertEquals(newColliderMesh, ov.colliders.first { it.id == "c_mesh" }.meshId)
		assertEquals(newDeformer, ov.colliders.first { it.id == "c_def" }.deformerId)
		assertEquals("float x = $newParam * 0.5;", ov.logicGraph!!.script)
		assertEquals(newParam, ov.logicGraph!!.nodes.single().config["parameter"])
		assertEquals(setOf(newParam), ov.logicGraph!!.nodes.single().defaults.keys)

		val fwdSim = ov.simEdits.single()
		assertEquals(listOf(newMesh), fwdSim.targets)
		val expectedGlueKey = if (newMesh <= newColliderMesh) "$newMesh|$newColliderMesh" else "$newColliderMesh|$newMesh"
		assertEquals(setOf(expectedGlueKey), fwdSim.glueRoles.keys)
		assertEquals(listOf(newParam), fwdSim.inputs.map { it.parameter })
		assertEquals(setOf(newParam), fwdSim.inputRanges.keys)
		assertEquals(listOf(newParam), fwdSim.staticInputs)
		assertEquals(listOf(newParam), fwdSim.forcedInputs)
		assertEquals(newColliderMesh, fwdSim.colliders.single().mesh)
		assertEquals(newMesh, fwdSim.collisionPaint.single().mesh)
		assertEquals(newColliderMesh, fwdSim.walls.single().mesh)
		assertEquals(setOf(newMesh), fwdSim.bake!!.vertexCounts.keys)
		assertEquals(newParam, fwdSim.bake!!.statics.single().parameter)
		assertEquals(setOf(newMesh), fwdSim.bake!!.statics.single().offsets.keys)
		assertEquals(setOf(newMesh), fwdSim.bake!!.modes.single().axis.offsets.keys)

		val fwdStack = RigModifierStack.fromJson(ov.modifierStack!!)
		val fwdInst = fwdStack.instances.single()
		assertEquals(listOf(ModifierTarget("mesh", newMesh)), fwdInst.targets)
		assertEquals(setOf(newParam), fwdInst.parameterProviders.keys)
		assertEquals(newMesh, fwdStack.pendingWeightEdits.values.single().single().mesh)
		val stackSim = RigSimEdit.fromJson(fwdInst.config)
		assertEquals(listOf(newMesh), stackSim.targets)
		assertEquals(newColliderMesh, stackSim.walls.single().mesh)
		assertEquals(newMesh, stackSim.collisionPaint.single().mesh)
		assertEquals(listOf(newParam), stackSim.inputs.map { it.parameter })

		// Canonical revision hashing must match reference byte-for-byte on the rich document too!
		assertEquals(WorkspaceRevisions.reference(converted), WorkspaceRevisions.of(converted))
	}
}
