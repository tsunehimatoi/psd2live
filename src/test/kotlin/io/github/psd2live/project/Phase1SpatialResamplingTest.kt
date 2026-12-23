package io.github.psd2live.project

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.application.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.sim.*
import io.github.psd2live.document.*
import io.github.psd2live.rig.model.BoneId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.test.*

class Phase1SpatialResamplingTest {

	@Test
	fun remeshingTargetAndColliderMeshesResamplesAllThirteenSpatialStructuresLosslessly() = runBlocking {
		val rawFigure = Characters.figure(physics = false)
		val source = rawFigure.copy(rigEdits = RigEditOverlay(modifierStack = RigModifierStack().toJson()))
		val choices = WorkspaceInitialPreset(
			clothing = false,
			motionBasic = false,
			motionSkeleton = false,
			frontHair = WorkspaceInitialHair.OFF,
			backHair = WorkspaceInitialHair.OFF,
		)
		val (baseDoc, baseModel) = WorkspacePresetInitialization.prepare(source, WorkspaceRasterWork.Direct, choices)
		val layersByName = baseDoc.source.layers.associateBy { it.name }
		val skirtLayerId = layersByName.getValue("skirt").id.raw
		val legLayerId = layersByName.getValue("leg_l").id.raw
		val skirtMeshId = baseDoc.rigEdits.splitDrawableIds.getValue(skirtLayerId)
		val legMeshId = baseDoc.rigEdits.splitDrawableIds.getValue(legLayerId)

		val canvasPuppet = restMeshesToCanvasSpaceRig(baseModel.rig.puppet)
		val oldSkirtMesh = requireNotNull(canvasPuppet.drawables.single { it.id.raw == skirtMeshId }.mesh)
		val oldLegMesh = requireNotNull(canvasPuppet.drawables.single { it.id.raw == legMeshId }.mesh)
		val oldSkirtCount = oldSkirtMesh.vertexCount
		val oldLegCount = oldLegMesh.vertexCount
		assertTrue(oldSkirtCount >= 6 && oldLegCount >= 6)

		// Pick top-most and bottom-most vertices on leg for capsule endpoints.
		val legVarA = (0 until oldLegCount).minBy { oldLegMesh.positions[it * 2 + 1] }
		val legVarB = (0 until oldLegCount).maxBy { oldLegMesh.positions[it * 2 + 1] }
		val oldLegAx = oldLegMesh.positions[legVarA * 2]
		val oldLegAy = oldLegMesh.positions[legVarA * 2 + 1]
		val oldLegBx = oldLegMesh.positions[legVarB * 2]
		val oldLegBy = oldLegMesh.positions[legVarB * 2 + 1]

		// 1. Standalone RigCollider (canvas-space Y-down offsets) + RigMeshCollider.openEdges (top boundary edges).
		val legBoundary = MeshSpatialResampler.boundaryEdges(oldLegMesh.indices)
		val legBoundaryCount = legBoundary.size / 2
		assertTrue(legBoundaryCount >= 3)
		val topEdgeIndices = (0 until legBoundaryCount).sortedBy { e ->
			val u = legBoundary[e * 2]; val v = legBoundary[e * 2 + 1]
			0.5f * (oldLegMesh.positions[u * 2 + 1] + oldLegMesh.positions[v * 2 + 1])
		}.take(1)

		var doc = WorkspaceRuntimeExtensionEdits.apply(
			WorkspaceDocumentOperation("collider_put", buildJsonObject {
				put("id", "col_leg")
				put("mesh", "mesh:$legMeshId")
				put("vertex_a", legVarA)
				put("vertex_b", legVarB)
				put("ax", 3.5f); put("ay", -4.0f)
				put("bx", -2.0f); put("by", 5.5f)
				put("radius_a", 12f); put("radius_b", 10f)
				put("capsule", true)
			}),
			baseDoc,
			baseModel,
		)
		doc = WorkspaceRuntimeExtensionEdits.apply(
			WorkspaceDocumentOperation(WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_PUT, buildJsonObject {
				put("mesh", "mesh:$legMeshId")
				putJsonArray("open_edges") { topEdgeIndices.forEach { add(it) } }
			}),
			doc,
			baseModel,
		)
		val initialCol = doc.rigEdits.colliders.single()
		assertNotNull(initialCol.anchorAX)
		val initialMc = doc.rigEdits.meshColliders.single()
		assertTrue(initialMc.openEdgeAnchors.size == 4)

		// 2. Skeleton manualWeights on skirtMeshId (top -> 1.0, bottom -> 0.0).
		val minSkirtY = (0 until oldSkirtCount).minOf { oldSkirtMesh.positions[it * 2 + 1] }
		val maxSkirtY = (0 until oldSkirtCount).maxOf { oldSkirtMesh.positions[it * 2 + 1] }
		val spanSkirtY = (maxSkirtY - minSkirtY).coerceAtLeast(1f)
		fun verticalWeight(y: Float) = (1f - (y - minSkirtY) / spanSkirtY).coerceIn(0f, 1f)
		val manualBoneWeights = FloatArray(oldSkirtCount) { v -> verticalWeight(oldSkirtMesh.positions[v * 2 + 1]) }
		val skeleton = SkeletonSpec(
			bones = listOf(
				SkeletonBone("upper_body", "Upper Body", null, BoneRole.UPPER_BODY, headX = 210f, headY = 235f, tailX = 210f, tailY = 140f),
				SkeletonBone("lower_body", "Lower Body", null, BoneRole.LOWER_BODY, headX = 210f, headY = 235f, tailX = 210f, tailY = 300f, drawableIds = listOf(skirtMeshId)),
			),
			manualWeights = mapOf(
				skirtMeshId to SkeletonWeightMap.fromBoneGroups(
					oldSkirtMesh.positions.toList(),
					oldSkirtMesh.indices.toList(),
					skirtMeshId,
					listOf(io.github.psd2live.format.model.VertexGroup("lower_body", skirtMeshId, "bone", io.github.psd2live.format.model.Floats.wrap(manualBoneWeights))),
				)
			),
		)

		// 3. Simulation edit + modifierStack simulation instance (SimCollider world Y-up, SimWallCollider world Y-up,
		//    SimCollisionPaint with rx/ry, SimBakeResult, automatic_weights, and pendingWeightEdits BakedWeightInput).
		val skirtPaint = SimCollisionPaint.presetSkirtSides(skirtMeshId, oldSkirtMesh.positions, oldSkirtMesh.indices)
		assertTrue(skirtPaint.vertices.isNotEmpty() && skirtPaint.vertices.all { it.rx != null && it.ry != null })
		val simCollider = SimCollider(
			mesh = legMeshId,
			a = legVarA,
			b = legVarB,
			radius = 11f,
			radiusB = 9f,
			offsetAX = 2.0f,
			offsetAY = 6.0f,
			offsetBX = -1.5f,
			offsetBY = -3.0f,
		)
		val simWall = SimWallCollider(
			id = "hem_wall",
			mesh = legMeshId,
			vertex = legVarA,
			points = listOf(-10f, 5f, 10f, -5f),
		)
		val simBake = SimBakeResult(
			fingerprint = "fp_spatial",
			vertexCounts = mapOf(skirtMeshId to oldSkirtCount),
			statics = emptyList(),
			modes = listOf(
				SimBakedMode(
					SimBakedAxis(
						"ParamSkirtSim1",
						floatArrayOf(-1f, 0f, 1f),
						mapOf(
							skirtMeshId to listOf(
								FloatArray(oldSkirtCount * 2) { idx -> if (idx % 2 == 0) -4f else 0f },
								FloatArray(oldSkirtCount * 2),
								FloatArray(oldSkirtCount * 2) { idx -> if (idx % 2 == 0) 4f else 0f },
							)
						),
					),
					4f,
					0.9f,
				)
			),
		)
		val simEdit = RigSimEdit(
			id = "sim_skirt",
			name = "Skirt",
			kind = SimKind.CLOTH,
			targets = listOf(skirtMeshId),
			colliders = listOf(simCollider),
			collisionPaint = listOf(skirtPaint),
			walls = listOf(simWall),
			bake = simBake,
		)
		val autoWeightsNorm = RigSimulationWeights.normalizedRestPositions(oldSkirtMesh.positions)
		val simConfigWithAuto = JsonObject(
			simEdit.toJson() + (
				"automatic_weights" to buildJsonArray {
					addJsonObject {
						put("op", "vertex_group_put")
						put("target", "mesh:$skirtMeshId")
						put("name", "auto_pin")
						put("kind", "pin")
						putJsonArray("weights") { manualBoneWeights.forEach { add(it) } }
						putJsonArray(RigSimulationWeights.REST_POSITIONS_KEY) { autoWeightsNorm.forEach { add(it) } }
					}
				}
			)
		)
		var stack = RigModifierStack.fromJson(requireNotNull(doc.rigEdits.modifierStack))
			.add("simulation", 1, listOf(ModifierTarget("mesh", skirtMeshId)), simConfigWithAuto)
		val simInstId = stack.instances.last().id
		stack = stack.copy(
			pendingWeightEdits = mapOf(
				simInstId to listOf(
					BakedWeightInput(
						mesh = skirtMeshId,
						name = "pin",
						index = 0,
						kind = "pin",
						weights = manualBoneWeights.toList(),
						restPositions = autoWeightsNorm.toList(),
					)
				)
			)
		)

		// 4. Authoring journal entries with rest_positions: VertexGroupJournal + DeformInfluenceJournal (dense & sparse).
		val vgEntry = VertexGroupJournal.encode(
			io.github.psd2live.rig.model.VertexGroup("skirt_pin", DrawableId(skirtMeshId), io.github.psd2live.rig.model.VertexGroupKind.PIN, manualBoneWeights),
			oldSkirtMesh.positions,
		)
		val denseInfEntry = DeformInfluenceJournal.encodePut(
			meshId = skirtMeshId,
			source = InfluenceSource.DeformerChain(null),
			weights = manualBoneWeights,
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			id = "inf_dense",
			meshPositions = oldSkirtMesh.positions,
		)
		val sparseIdx = intArrayOf(0, oldSkirtCount / 2, oldSkirtCount - 1).distinct().toIntArray()
		val sparseInfEntry = DeformInfluenceJournal.encodePut(
			meshId = skirtMeshId,
			source = InfluenceSource.Bone(BoneId("bone_sparse")),
			weights = FloatArray(sparseIdx.size) { 0.75f },
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			id = "inf_sparse",
			vertexIndices = sparseIdx,
			meshPositions = oldSkirtMesh.positions,
		)

		doc = doc.copy(
			rigEdits = doc.rigEdits.copy(
				skeleton = skeleton,
				modifierStack = stack.toJson(),
				authoringJournal = listOf(vgEntry, denseInfEntry, sparseInfEntry),
			)
		)
		val pipeline = PSD2LivePipeline()
		val beforeRemeshModel = pipeline.buildPreview(doc.source, doc.config())

		// 5. Remesh BOTH skirt (much coarser -> fewer vertices!) and leg_l (much coarser -> fewer vertices!)
		// via explicit layer_mesh_update + WorkspacePreviewBuilder.normalizeMeshEdits.
		val coarseChanges = buildJsonObject {
			put("maxEdgeDistance", 64f)
			put("interiorDensity", 96f)
			put("edgeWidth", 12f)
		}
		val previewBuilder = WorkspacePreviewBuilder()
		val afterSkirtEdit = WorkspaceDocumentEdits.mesh(doc, beforeRemeshModel, skirtLayerId, coarseChanges, reset = false)
		val afterBothEdits = WorkspaceDocumentEdits.mesh(afterSkirtEdit, beforeRemeshModel, legLayerId, coarseChanges, reset = false)
		val normalizedDoc = previewBuilder.normalizeMeshEdits(afterBothEdits, beforeRemeshModel)
		val rebuiltModel = pipeline.buildPreview(normalizedDoc.source, normalizedDoc.config())

		val newCanvasPuppet = restMeshesToCanvasSpaceRig(rebuiltModel.rig.puppet)
		val newSkirtMesh = requireNotNull(newCanvasPuppet.drawables.single { it.id.raw == skirtMeshId }.mesh)
		val newLegMesh = requireNotNull(newCanvasPuppet.drawables.single { it.id.raw == legMeshId }.mesh)
		assertNotEquals(oldSkirtCount, newSkirtMesh.vertexCount, "Skirt mesh topology must have changed")
		assertNotEquals(oldLegCount, newLegMesh.vertexCount, "Leg mesh topology must have changed")

		val ov = normalizedDoc.rigEdits

		// Verify 1: RigCollider exact canvas-space endpoint preservation & non-dropped compilation!
		val newCol = ov.colliders.single()
		assertTrue(newCol.vertexA in 0 until newLegMesh.vertexCount)
		assertTrue(newCol.vertexB in 0 until newLegMesh.vertexCount)
		val expectedCanvasAx = oldLegAx + 3.5f
		val expectedCanvasAy = oldLegAy - 4.0f
		val expectedCanvasBx = oldLegBx - 2.0f
		val expectedCanvasBy = oldLegBy + 5.5f
		assertEquals(expectedCanvasAx, newLegMesh.positions[newCol.vertexA * 2] + newCol.ax, 1e-3f)
		assertEquals(expectedCanvasAy, newLegMesh.positions[newCol.vertexA * 2 + 1] + newCol.ay, 1e-3f)
		assertEquals(expectedCanvasBx, newLegMesh.positions[newCol.vertexB * 2] + newCol.bx, 1e-3f)
		assertEquals(expectedCanvasBy, newLegMesh.positions[newCol.vertexB * 2 + 1] + newCol.by, 1e-3f)
		val compiledIr = RigIrCompiler.compile(rebuiltModel)
		assertTrue(compiledIr.advanced!!.colliders.any { it.id == "col_leg" }, "Remeshed RigCollider must never be dropped during IR compilation")

		// Verify 2: RigMeshCollider.openEdges remapped to valid top boundary edges!
		val newMc = ov.meshColliders.single()
		val newLegBoundary = MeshSpatialResampler.boundaryEdges(newLegMesh.indices)
		val newLegBoundaryCount = newLegBoundary.size / 2
		assertTrue(newMc.openEdges.isNotEmpty() && newMc.openEdges.all { it in 0 until newLegBoundaryCount })
		val newLegNorm = RigSimulationWeights.normalizedRestPositions(newLegMesh.positions)
		for (e in newMc.openEdges) {
			val u = newLegBoundary[e * 2]; val v = newLegBoundary[e * 2 + 1]
			val midNormY = 0.5f * (newLegNorm[u * 2 + 1] + newLegNorm[v * 2 + 1])
			assertTrue(midNormY < 0.35f, "Open boundary edge must remain anchored at the top opening (midNormY=$midNormY)")
		}

		// Verify 3: Skeleton manualWeights resampled to newSkirtMesh.vertexCount!
		val newWeightMap = assertNotNull(ov.skeleton?.manualWeights?.get(skirtMeshId))
		assertEquals(newSkirtMesh.vertexCount * 2, newWeightMap.positions.size)
		val topNewSkirtV = (0 until newSkirtMesh.vertexCount).minBy { newSkirtMesh.positions[it * 2 + 1] }
		val botNewSkirtV = (0 until newSkirtMesh.vertexCount).maxBy { newSkirtMesh.positions[it * 2 + 1] }
		assertTrue((newWeightMap.weights[topNewSkirtV]["lower_body"] ?: 0f) > 0.75f)
		assertTrue((newWeightMap.weights[botNewSkirtV]["lower_body"] ?: 0f) < 0.25f)

		// Verify 4 & 5: RigModifierStack simulation (SimCollider Y-up, SimWallCollider Y-up, SimCollisionPaint,
		// SimBakeResult, automatic_weights, pendingWeightEdits BakedWeightInput) + standalone RigSimEdit resampling!
		val newStack = RigModifierStack.fromJson(requireNotNull(ov.modifierStack))
		val newPending = newStack.pendingWeightEdits.getValue(simInstId).single()
		assertEquals(newSkirtMesh.vertexCount, newPending.weights.size)
		assertEquals(newSkirtMesh.vertexCount * 2, newPending.restPositions.size)
		val newSimInst = newStack.instances.single { it.id == simInstId }
		val autoArr = newSimInst.config.getValue("automatic_weights").jsonArray
		assertEquals(newSkirtMesh.vertexCount, autoArr.single().jsonObject.getValue("weights").jsonArray.size)

		val newSim = RigSimEdit.fromJson(newSimInst.config)
		val newSimCol = newSim.colliders.single()
		assertTrue(newSimCol.a in 0 until newLegMesh.vertexCount && newSimCol.b in 0 until newLegMesh.vertexCount)
		// World Y-up formula from SimExport: canvasX = vx + offsetX, canvasY = vy - offsetY.
		assertEquals(oldLegAx + 2.0f, newLegMesh.positions[newSimCol.a * 2] + newSimCol.offsetAX, 1e-3f)
		assertEquals(oldLegAy - 6.0f, newLegMesh.positions[newSimCol.a * 2 + 1] - newSimCol.offsetAY, 1e-3f)
		assertEquals(oldLegBx - 1.5f, newLegMesh.positions[newSimCol.b * 2] + newSimCol.offsetBX, 1e-3f)
		assertEquals(oldLegBy - (-3.0f), newLegMesh.positions[newSimCol.b * 2 + 1] - newSimCol.offsetBY, 1e-3f)

		val newWall = newSim.walls.single()
		assertTrue(newWall.vertex in 0 until newLegMesh.vertexCount)
		assertEquals(oldLegAx - 10f, newLegMesh.positions[newWall.vertex * 2] + newWall.points[0], 1e-3f)
		assertEquals(oldLegAy - 5f, newLegMesh.positions[newWall.vertex * 2 + 1] - newWall.points[1], 1e-3f)

		val newPaint = newSim.collisionPaint.single()
		assertTrue(newPaint.vertices.isNotEmpty() && newPaint.vertices.all { it.vertex in 0 until newSkirtMesh.vertexCount })
		assertTrue(newPaint.vertices.any { it.dirX < -0.5f } && newPaint.vertices.any { it.dirX > 0.5f })

		val newBake = assertNotNull(newSim.bake)
		assertEquals(newSkirtMesh.vertexCount, newBake.vertexCounts[skirtMeshId])
		assertEquals(newSkirtMesh.vertexCount * 2, newBake.modes.single().axis.offsets.getValue(skirtMeshId).first().size)

		// Also verify legacy RigEditOverlay.simEdits resampling matches identically.
		val legacyTransitions = MeshSpatialResampler.transitionsBetween(beforeRemeshModel.rig.puppet, rebuiltModel.rig.puppet)
		val resampledLegacySim = MeshSpatialResampler.resampleOverlay(RigEditOverlay(simEdits = listOf(simEdit)), legacyTransitions).simEdits.single()
		assertEquals(newSim.colliders, resampledLegacySim.colliders)
		assertEquals(newSim.walls, resampledLegacySim.walls)
		assertEquals(newSim.collisionPaint, resampledLegacySim.collisionPaint)

		// Verify 6: Rebuilt puppet's VertexGroup and DeformInfluences replayed cleanly onto newSkirtMesh!
		val rebuiltVg = rebuiltModel.rig.puppet.vertexGroups.single { it.drawableId.raw == skirtMeshId && it.name == "skirt_pin" }
		assertEquals(newSkirtMesh.vertexCount, rebuiltVg.weights.size)
		val rebuiltSkirtDrawable = rebuiltModel.rig.puppet.drawables.single { it.id.raw == skirtMeshId }
		assertTrue(rebuiltSkirtDrawable.influences.any { it.id == "inf_dense" })
		assertTrue(rebuiltSkirtDrawable.influences.any { it.id == "inf_sparse" })
	}
}
