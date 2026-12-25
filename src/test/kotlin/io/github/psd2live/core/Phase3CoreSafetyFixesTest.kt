package io.github.psd2live.core

import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimColliderMode
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.simulation.SimWallCollider
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceLayerInsertionEdits
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceSimulationEdits
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.core.sim.CollisionVertexPaint
import io.github.psd2live.core.sim.SimMeshCollisionPaint
import io.github.psd2live.core.sim.SimMeshTextureDirections
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimTriangleDirection
import io.github.psd2live.document.ModuleChoice
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigRecipe
import io.github.psd2live.document.WorkspaceSettingsCodec
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.rig.model.ArtSource
import io.github.psd2live.rig.model.ArtSourceId
import io.github.psd2live.rig.model.ArtSourceLayer
import io.github.psd2live.rig.model.AtlasPage
import io.github.psd2live.rig.model.AtlasPlacement
import io.github.psd2live.rig.model.AtlasTile
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.SourceLayerRef
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class Phase3CoreSafetyFixesTest {
	@TempDir lateinit var temp: Path

	private fun quadDrawable(id: String, x0: Float, y0: Float, x1: Float, y1: Float): Drawable {
		val positions = floatArrayOf(x0, y0, x1, y0, x1, y1, x0, y1)
		val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
		val indices = intArrayOf(0, 1, 2, 0, 2, 3)
		val tileId = PuppetSourceAtlas.tileIdFor("layer:$id", PuppetSourceAtlas.SOURCE_ID_RAW)
		return Drawable(
			id = DrawableId(id),
			name = id,
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(positions, uvs, indices),
			geometryGrid = null,
			drawOrder = 500f,
			atlasTileId = tileId,
			texturePage = 0,
		)
	}

	private fun puppetWithDrawables(vararg drawables: Drawable): PuppetModel {
		val tiles = drawables.map { d ->
			val layerKey = "layer:${d.id.raw}"
			AtlasTile(
				id = requireNotNull(d.atlasTileId),
				name = d.name,
				width = 100,
				height = 100,
				placement = AtlasPlacement(0, 0f, 0f, 1f, 1f, 0f),
				source = SourceLayerRef(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), layerKey, true),
			)
		}
		val layers = drawables.map { d ->
			ArtSourceLayer("layer:${d.id.raw}", d.name, "", 0, 0, 100, 100, true)
		}
		return PuppetModel(
			parameters = listOf(Parameter(ParameterId("ParamX"), "X", -1f, 0f, 1f)),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = drawables.toList(),
			rootChildren = drawables.map { OrgChild.Drawable(it.id) },
			rootPartId = null,
			canvasWidth = 256f,
			canvasHeight = 256f,
			atlas = PuppetAtlas(pages = listOf(AtlasPage(256, 256)), tiles = tiles),
			sources = listOf(ArtSource(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "src", null, "psd", layers = layers)),
		).withDerivedRenderRoot()
	}

	private fun meshGeometryOf(mesh: DrawableMesh): MeshGeometry =
		MeshGeometry(Floats.of(mesh.positions), Floats.of(mesh.uvs), Ints.of(mesh.indices))

	private fun triangleDirectionVector(positions: FloatArray, indices: IntArray, dir: SimTriangleDirection): Pair<Double, Double> {
		val a = indices[dir.triangle * 3]
		val b = indices[dir.triangle * 3 + 1]
		val c = indices[dir.triangle * 3 + 2]
		val e1x = positions[b * 2].toDouble() - positions[a * 2]
		val e1y = positions[b * 2 + 1].toDouble() - positions[a * 2 + 1]
		val e2x = positions[c * 2].toDouble() - positions[a * 2]
		val e2y = positions[c * 2 + 1].toDouble() - positions[a * 2 + 1]
		val dx = dir.u * e1x + dir.v * e2x
		val dy = dir.u * e1y + dir.v * e2y
		val len = hypot(dx, dy)
		return (dx / len) to (dy / len)
	}

	@Test
	fun sourcePartitionMigrateSimulationsRetargetsCollidersWallsCollisionPaintAndTextureDirections() {
		// Target quad: [0,0] -> [100,100] (vertices 0=(0,0), 1=(100,0), 2=(100,100), 3=(0,100))
		val skirt = quadDrawable("ArtMeshSkirt", 0f, 0f, 100f, 100f)
		val leg = quadDrawable("ArtMeshLeg", 0f, 0f, 100f, 100f)
		val puppet = puppetWithDrawables(skirt, leg)

		// Cut vertically down the middle x = 50: piece 0 is left half (x in 0..50), piece 1 is right half (x in 50..100).
		val leftPolygon = listOf(0.0 to -10.0, 50.0 to -10.0, 50.0 to 110.0, 0.0 to 110.0)
		val skirtMesh = requireNotNull(skirt.mesh)
		val skirtPlan = SourcePartitionGeometry.polygon(skirtMesh, skirtMesh.positions, leftPolygon)
		val legMesh = requireNotNull(leg.mesh)
		val legPlan = SourcePartitionGeometry.polygon(legMesh, legMesh.positions, leftPolygon)

		// Verify ownerByVertex puts vertices 0,3 on piece 0 (left) and vertices 1,2 on piece 1 (right).
		assertEquals(0, legPlan.ownerByVertex[0])
		assertEquals(1, legPlan.ownerByVertex[1])
		assertEquals(1, legPlan.ownerByVertex[2])
		assertEquals(0, legPlan.ownerByVertex[3])

		// 1. Target mesh split: collisionPaint + textureDirections
		val skirtTopo = SimTextureDirections.topology(meshGeometryOf(skirtMesh))
		// Triangle 0 = (0,1,2): e1=(100,0), e2=(100,100). (u=1, v=0) points along +X = (1, 0).
		// Triangle 1 = (0,2,3): e1=(100,100), e2=(0,100). (u=0, v=1) points along +Y = (0, 1).
		val skirtDir = SimMeshTextureDirections(
			mesh = "ArtMeshSkirt",
			topology = skirtTopo,
			triangles = listOf(
				SimTriangleDirection(0, 1f, 0f),
				SimTriangleDirection(1, 0f, 1f),
			),
		)
		val skirtPaint = SimMeshCollisionPaint(
			mesh = "ArtMeshSkirt",
			vertices = listOf(
				CollisionVertexPaint(0, CollisionVertexKind.DIRECTED, 1f, -1f, 0f, 0f, 0f),
				CollisionVertexPaint(3, CollisionVertexKind.DIRECTED, 1f, -1f, 0f, 0f, 1f),
				CollisionVertexPaint(1, CollisionVertexKind.SOLID, 0.8f, rx = 1f, ry = 0f),
			),
		)
		val simOnSkirt = RigSimEdit(
			id = "sim_skirt",
			name = "Skirt",
			kind = SimKind.CLOTH,
			targets = listOf("ArtMeshSkirt"),
			colliders = listOf(
				// Circle collider on left half of leg (v0)
				SimCollider(mesh = "ArtMeshLeg", a = 0, b = 0, radius = 12f, anchorAX = 0f, anchorAY = 0f, anchorBX = 0f, anchorBY = 0f),
				// Capsule collider entirely on right half of leg (v1..v2)
				SimCollider(mesh = "ArtMeshLeg", a = 1, b = 2, radius = 10f, mode = SimColliderMode.SIDE_ENVELOPE),
				// Cross-cut capsule spanning left (v0) to right (v1)
				SimCollider(mesh = "ArtMeshLeg", a = 0, b = 1, radius = 8f, offsetBX = 3f, offsetBY = -2f),
			),
			walls = listOf(
				// Anchored to right half of leg (v2)
				SimWallCollider(id = "wall_leg", mesh = "ArtMeshLeg", vertex = 2, points = listOf(0f, 0f, 10f, 0f), anchorX = 1f, anchorY = 1f),
				// World-space wall (mesh == null) must remain untouched
				SimWallCollider(id = "wall_world", mesh = null, points = listOf(-10f, 0f, 10f, 0f)),
			),
			collisionPaint = listOf(skirtPaint),
			textureDirections = listOf(skirtDir),
		)

		// Split target mesh ArtMeshSkirt -> ArtMeshSkirt_L, ArtMeshSkirt_R
		val afterTargetSplit = SourcePartitionJournal.migrateSimulations(
			RigEditOverlay(simEdits = listOf(simOnSkirt)),
			puppet,
			"ArtMeshSkirt",
			listOf("ArtMeshSkirt_L", "ArtMeshSkirt_R"),
			skirtPlan,
		)
		val sim1 = afterTargetSplit.simEdits.single()
		assertEquals(listOf("ArtMeshSkirt_L", "ArtMeshSkirt_R"), sim1.targets)

		// Both split pieces get explicit collisionPaint entries, with vertices mapped into piece vertex ranges.
		assertEquals(listOf("ArtMeshSkirt_L", "ArtMeshSkirt_R"), sim1.collisionPaint.map { it.mesh })
		val leftPaint = sim1.collisionPaint.single { it.mesh == "ArtMeshSkirt_L" }
		val rightPaint = sim1.collisionPaint.single { it.mesh == "ArtMeshSkirt_R" }
		assertTrue(leftPaint.vertices.any { it.vertex == skirtPlan.pieces[0].oldToNew[0] && it.kind == CollisionVertexKind.DIRECTED && it.dirX < -0.9f })
		assertTrue(leftPaint.vertices.any { it.vertex == skirtPlan.pieces[0].oldToNew[3] && it.kind == CollisionVertexKind.DIRECTED && it.dirX < -0.9f })
		assertTrue(rightPaint.vertices.any { it.vertex == skirtPlan.pieces[1].oldToNew[1] && it.kind == CollisionVertexKind.SOLID && abs(it.weight - 0.8f) < 1e-4f })
		assertTrue(leftPaint.vertices.all { it.vertex in 0 until skirtPlan.pieces[0].mesh.vertexCount })
		assertTrue(rightPaint.vertices.all { it.vertex in 0 until skirtPlan.pieces[1].mesh.vertexCount })

		// Both split pieces get updated textureDirections matching their new mesh topologies and geometric directions.
		assertEquals(setOf("ArtMeshSkirt_L", "ArtMeshSkirt_R"), sim1.textureDirections.map { it.mesh }.toSet())
		for ((pieceIdx, pieceId) in listOf("ArtMeshSkirt_L", "ArtMeshSkirt_R").withIndex()) {
			val pieceMesh = skirtPlan.pieces[pieceIdx].mesh
			val field = sim1.textureDirections.single { it.mesh == pieceId }
			assertEquals(SimTextureDirections.topology(meshGeometryOf(pieceMesh)), field.topology)
			assertTrue(field.triangles.isNotEmpty())
			for (dir in field.triangles) {
				val (dx, dy) = triangleDirectionVector(pieceMesh.positions, pieceMesh.indices, dir)
				// Every migrated direction must align with either +X (from tri 0) or +Y (from tri 1).
				val alignedX = abs(abs(dx) - 1.0) < 1e-3 && abs(dy) < 1e-3
				val alignedY = abs(dx) < 1e-3 && abs(abs(dy) - 1.0) < 1e-3
				assertTrue(alignedX || alignedY, "Unexpected migrated direction ($dx, $dy) on $pieceId tri ${dir.triangle}")
			}
		}

		// 2. Non-target obstacle mesh split: ArtMeshLeg -> ArtMeshLeg_L, ArtMeshLeg_R
		// Note: ArtMeshLeg is NOT in sim1.targets, so this verifies colliders & walls migrate even when source !in targets!
		val afterObstacleSplit = SourcePartitionJournal.migrateSimulations(
			afterTargetSplit,
			puppet,
			"ArtMeshLeg",
			listOf("ArtMeshLeg_L", "ArtMeshLeg_R"),
			legPlan,
		)
		val sim2 = afterObstacleSplit.simEdits.single()
		assertTrue(sim2.colliders.none { it.mesh == "ArtMeshLeg" }, "No collider should still reference removed source mesh")
		val circleCol = sim2.colliders[0]
		assertEquals("ArtMeshLeg_L", circleCol.mesh)
		assertEquals(legPlan.pieces[0].oldToNew[0], circleCol.a)
		assertEquals(circleCol.a, circleCol.b)

		val rightCapsule = sim2.colliders[1]
		assertEquals("ArtMeshLeg_R", rightCapsule.mesh)
		assertEquals(legPlan.pieces[1].oldToNew[1], rightCapsule.a)
		assertEquals(legPlan.pieces[1].oldToNew[2], rightCapsule.b)

		val crossCapsule = sim2.colliders[2]
		assertEquals("ArtMeshLeg_L", crossCapsule.mesh)
		assertEquals(legPlan.pieces[0].oldToNew[0], crossCapsule.a)
		assertTrue(crossCapsule.b in 0 until legPlan.pieces[0].mesh.vertexCount)
		// Verify cross-cut capsule preserves endpoint B's world position via offsetBX/offsetBY.
		val legWorld = RigDeformationEvaluator().evaluate(puppet, emptyMap()).worldPositions.getValue(DrawableId("ArtMeshLeg"))
		val piece0World = FloatArray(legPlan.pieces[0].sources.size * 2) { idx ->
			val axis = idx % 2
			when (val s = legPlan.pieces[0].sources[idx / 2]) {
				is io.github.psd2live.rig.edit.VertexSource.FromOld -> legWorld[s.oldIndex * 2 + axis]
				is io.github.psd2live.rig.edit.VertexSource.BarycentricOf ->
					legWorld[s.oldA * 2 + axis] * s.wa + legWorld[s.oldB * 2 + axis] * s.wb + legWorld[s.oldC * 2 + axis] * s.wc
				else -> error("unexpected")
			}
		}
		assertEquals(legWorld[1 * 2] + 3f, piece0World[crossCapsule.b * 2] + crossCapsule.offsetBX, 1e-3f)
		assertEquals(legWorld[1 * 2 + 1] - 2f, piece0World[crossCapsule.b * 2 + 1] + crossCapsule.offsetBY, 1e-3f)

		// Walls: mesh-anchored wall retargeted to ArtMeshLeg_R with mapped vertex; world wall unchanged.
		val legWall = sim2.walls.single { it.id == "wall_leg" }
		assertEquals("ArtMeshLeg_R", legWall.mesh)
		assertEquals(legPlan.pieces[1].oldToNew[2], legWall.vertex)
		val worldWall = sim2.walls.single { it.id == "wall_world" }
		assertEquals(null, worldWall.mesh)
		assertEquals(listOf(-10f, 0f, 10f, 0f), worldWall.points)
	}

	@Test
	fun workspaceSimulationEditsRejectsModelApplyPresetOnModifierStackDocuments() = runBlocking {
		val project = SyntheticProject(temp.resolve("sim-preset-guard"), 1, 64, 1)
		val legacyDoc = project.tree.head().snapshot
		val stackDoc = legacyDoc.copy(
			rigEdits = legacyDoc.rigEdits.copy(modifierStack = RigModifierStack().toJson()),
		)
		val preview = WorkspacePreviewBuilder().build(stackDoc)

		for (presetName in listOf("back_hair", "front_hair", "clothing", "auto_weights", "classic_front_hair", "classic_back_hair", "remove_clothing")) {
			val failure = assertFailsWith<IllegalArgumentException>("Expected $presetName to be rejected on modifier-stack document") {
				WorkspaceSimulationEdits.apply(
					WorkspaceDocumentOperation("model_apply_preset", buildJsonObject { put("preset", presetName) }),
					stackDoc,
					preview,
				)
			}
			assertTrue(
				failure.message.orEmpty().contains("modifier stack", ignoreCase = true) &&
					failure.message.orEmpty().contains("modifier", ignoreCase = true),
				"Expected actionable modifier-stack message for $presetName, got: ${failure.message}",
			)
		}

		// Direct helpers must also guard modifier-stack documents.
		assertFailsWith<IllegalArgumentException> { WorkspaceSimulationEdits.classicHair(stackDoc, front = true) }
		assertFailsWith<IllegalArgumentException> { WorkspaceSimulationEdits.removeClothing(stackDoc) }

		// Legacy (non-modifier-stack) documents remain unaffected.
		val classic = WorkspaceSimulationEdits.classicHair(legacyDoc, front = true, sway = false)
		assertEquals(false, classic.settings["hairSimulationFront"]?.jsonPrimitive?.content?.toBooleanStrict())
		assertEquals(false, classic.settings["physicsFrontHair"]?.jsonPrimitive?.content?.toBooleanStrict())
	}

	@Test
	fun workspaceLayerInsertionEditsFindsModifierOwnerForRotationAndWarpDeformerParents() = runBlocking {
		val project = SyntheticProject(temp.resolve("layer-insert-rot"), 1, 64, 1)
		val baseDoc = project.tree.head().snapshot
		val layerId = baseDoc.source.layers.single().id.raw
		val basePreview = WorkspacePreviewBuilder().build(baseDoc)

		val stack = RigModifierStack().add("rig.custom", 1, listOf(ModifierTarget("layer", layerId)), id = "m1")
		val docWithStack = baseDoc.copy(rigEdits = baseDoc.rigEdits.copy(modifierStack = stack.toJson()))

		// Modifier m1 adds a Rotation deformer "RotHead" and a Warp deformer "WarpHead" that do not exist in authored.rig.
		val rotDeformer = Deformer.Rotation(DeformerId("RotHead"), "RotHead", null, null, 0f, null)
		val warpDeformer = Deformer.Warp(DeformerId("WarpHead"), "WarpHead", null, null, 1, 1, true, null)
		val report = buildJsonObject {
			putJsonArray("entries") {
				addJsonObject {
					put("id", "m1")
					put("type", "rig.custom")
					put("version", 1)
					put("status", "active")
					putJsonArray("owned_keyforms") {}
					putJsonArray("contributions") {
						addJsonObject { put("kind", "deformer"); put("id", "RotHead"); put("change", "added") }
						addJsonObject { put("kind", "deformer"); put("id", "WarpHead"); put("change", "added") }
					}
				}
			}
		}

		// Test Rotation deformer parent: must attach bind override to modifier m1, NOT base authoring journal.
		val previewWithRot = basePreview.copy(
			rig = basePreview.rig.copy(
				puppet = basePreview.rig.puppet.copy(deformers = basePreview.rig.puppet.deformers + rotDeformer),
				modifierReport = report,
			),
		)
		val materializedRot = WorkspaceLayerInsertionEdits.materialize(docWithStack, previewWithRot, setOf(layerId), "RotHead") {}
		val rotStack = RigModifierStack.fromJson(requireNotNull(materializedRot.rigEdits.modifierStack))
		val rotOverrides = rotStack.overrides["m1"].orEmpty()
		assertEquals(1, rotOverrides.size, "Expected bind override attached to rotation deformer owner m1")
		val rotBind = rotOverrides.single().getValue("edits").jsonArray.single().jsonObject
		assertEquals("bind", rotBind.getValue("action").jsonPrimitive.content)
		assertEquals("RotHead", rotBind.getValue("parent_id").jsonPrimitive.content)
		assertEquals("canvas", rotBind.getValue("space").jsonPrimitive.content)

		// Test Warp deformer parent as well.
		val previewWithWarp = basePreview.copy(
			rig = basePreview.rig.copy(
				puppet = basePreview.rig.puppet.copy(deformers = basePreview.rig.puppet.deformers + warpDeformer),
				modifierReport = report,
			),
		)
		val materializedWarp = WorkspaceLayerInsertionEdits.materialize(docWithStack, previewWithWarp, setOf(layerId), "WarpHead") {}
		val warpStack = RigModifierStack.fromJson(requireNotNull(materializedWarp.rigEdits.modifierStack))
		val warpBind = warpStack.overrides["m1"].orEmpty().single().getValue("edits").jsonArray.single().jsonObject
		assertEquals("WarpHead", warpBind.getValue("parent_id").jsonPrimitive.content)
	}

	@Test
	fun rigEditOverlayStubToleranceCacheUsesIdentityNotStructuralEqualityAndFindDrawablePrefersExactMatch() {
		val oldDrawable = quadDrawable("ArtMeshOld", 0f, 0f, 64f, 64f)
		val partDrawable = quadDrawable("ArtMeshPart", 0f, 0f, 64f, 64f)
		// Base puppet has ArtMeshOld and ArtMeshPart's atlas tile, while ArtMeshPart itself is parked in PrimitiveSkins.
		val fullPuppet = puppetWithDrawables(oldDrawable, partDrawable)
		val basePuppet = fullPuppet.copy(
			drawables = listOf(oldDrawable),
			rootChildren = listOf(OrgChild.Drawable(oldDrawable.id)),
		).withDerivedRenderRoot()
		val partCanvasMesh = requireNotNull(partDrawable.mesh).let { DrawableMesh(it.positions, it.positions, it.indices) }
		val skins = PrimitiveSkins(drawables = mapOf(partDrawable.id to partDrawable.copy(mesh = partCanvasMesh)), glues = emptyList())

		// Entry 0: failing set on ArtMeshOld (wrong positionDeltas size).
		// Entry 1: v2 art_primitive superseding ArtMeshOld with ArtMeshPart.
		val failingSet = buildJsonObject {
			put("op", "set")
			put("target", "mesh:ArtMeshOld")
			put("key", buildJsonObject { put("ParamX", 1.0) })
			put("geometry", buildJsonObject { put("positionDeltas", JsonArray(List(40) { JsonPrimitive(1.0) })) })
		}
		val partMesh = requireNotNull(partDrawable.mesh)
		val v2Record = buildJsonObject {
			put("op", ArtPrimitiveV2.OP)
			put("v", ArtPrimitiveV2.VERSION_V2)
			put("origin", ArtPrimitiveV2.ORIGIN_SPLIT)
			put("texture_source_id", PuppetSourceAtlas.SOURCE_ID_RAW)
			putJsonArray("supersedes") { add(JsonPrimitive("ArtMeshOld")) }
			putJsonArray("supersedes_layers") { add(JsonPrimitive("layer:ArtMeshOld")) }
			putJsonObject("replace") { putJsonArray("ArtMeshOld") { add(JsonPrimitive("ArtMeshPart")) } }
			putJsonArray("primitives") {
				addJsonObject {
					put("id", "ArtMeshPart")
					put("layer_id", "layer:ArtMeshPart")
					put("source_id", PuppetSourceAtlas.SOURCE_ID_RAW)
					put("name", "ArtMeshPart")
					putJsonArray("source_bounds") { listOf(0f, 0f, 64f, 64f).forEach { add(JsonPrimitive(it)) } }
					putJsonArray("neutral_bounds") { listOf(0f, 0f, 64f, 64f).forEach { add(JsonPrimitive(it)) } }
					putJsonObject("classification") {
						put("type", "PRESET"); put("tag", "FRONT_HAIR"); put("side", "NONE")
						put("parameter", ""); put("switch", 0)
					}
					putJsonObject("mesh") {
						putJsonArray("canvas_positions") { partMesh.positions.forEach { add(JsonPrimitive(it)) } }
						putJsonArray("canvas_uvs") { partMesh.positions.forEach { add(JsonPrimitive(it)) } }
						putJsonArray("triangles") { partMesh.indices.forEach { add(JsonPrimitive(it)) } }
					}
					put("fixed_topology", false)
					putJsonArray("frozen_axes") {}
					putJsonObject("authored") {}
				}
			}
			putJsonObject("glues") {
				putJsonArray("replaced") {}
				putJsonArray("appended") {}
			}
		}

		// Use non-empty meshSeeds so LegacyUncheckpointedDriftIsolation is OFF: ONLY stubTolerance can recover entry 0!
		val dummySeed = buildJsonObject { put("id", "seed") }
		val overlayA = RigEditOverlay(meshSeeds = mapOf("dummy" to dummySeed), authoringJournal = listOf(failingSet, v2Record))
		// Structurally equal deserialized copy with distinct JsonObject instances (simulates reload/copy).
		val overlayB = RigEditOverlay(
			meshSeeds = mapOf("dummy" to Json.parseToJsonElement(dummySeed.toString()).jsonObject),
			authoringJournal = overlayA.authoringJournal.map { Json.parseToJsonElement(it.toString()).jsonObject },
		)
		assertEquals(overlayA, overlayB)
		assertNotSame(overlayA, overlayB)
		assertNotSame(overlayA.authoringJournal[0], overlayB.authoringJournal[0])

		// Populate stubToleranceCache with overlayA, then replay overlayB.
		// Previously WeakHashMap matched overlayB == overlayA and returned overlayA's IdentityHashMap,
		// causing stubTolerance[overlayB.authoringJournal[0]] to return null and throw!
		val outcomeA = overlayA.applyToReporting(basePuppet, skins)
		val outcomeB = overlayB.applyToReporting(basePuppet, skins)
		assertEquals(1, outcomeA.notes.size)
		assertFalse(outcomeA.notes.single().dataLost)
		assertEquals(1, outcomeB.notes.size)
		assertFalse(outcomeB.notes.single().dataLost)
		assertEquals(listOf("ArtMeshOld"), outcomeB.notes.single().targets)

		// Also check findDrawable prefers exact match over artmesh_ prefixed match.
		val prefixedFirst = quadDrawable("artmesh_Hair", 0f, 0f, 10f, 10f)
		val exactSecond = quadDrawable("Hair", 0f, 0f, 10f, 10f)
		val legacyOnly = quadDrawable("artmesh_Bangs", 0f, 0f, 10f, 10f)
		val lookupPuppet = puppetWithDrawables(prefixedFirst, exactSecond, legacyOnly)
		assertEquals(DrawableId("Hair"), lookupPuppet.findDrawable("Hair")?.id)
		assertEquals(DrawableId("artmesh_Hair"), lookupPuppet.findDrawable("artmesh_Hair")?.id)
		assertEquals(DrawableId("artmesh_Bangs"), lookupPuppet.findDrawable("Bangs")?.id)
	}

	@Test
	fun workspaceSettingsCodecPartialAtlasSizePreservesBaseRecipeWhileCompleteLegacySnapshotDecodesAsLegacy() {
		val customModernRecipe = RigRecipe(
			modern = true,
			modules = mapOf("face.depth-turn" to ModuleChoice(on = false)),
		)
		val modernBase = PipelineConfig(recipe = customModernRecipe)

		// Partial settings maps containing "atlasSize" MUST NOT reset base.recipe to RigRecipe.Legacy.
		val partialAtlasOnly = buildJsonObject { put("atlasSize", 4096) }
		val decodedFromDefault = WorkspaceSettingsCodec.decode(partialAtlasOnly)
		assertEquals(4096, decodedFromDefault.atlasSize)
		assertEquals(RigRecipe.Modern, decodedFromDefault.recipe)

		val decodedFromCustom = WorkspaceSettingsCodec.decode(partialAtlasOnly, modernBase)
		assertEquals(4096, decodedFromCustom.atlasSize)
		assertEquals(customModernRecipe, decodedFromCustom.recipe)

		val partialAtlasAndPadding = buildJsonObject {
			put("atlasSize", 2048)
			put("texturePadding", 4)
		}
		assertEquals(customModernRecipe, WorkspaceSettingsCodec.decode(partialAtlasAndPadding, modernBase).recipe)

		// Complete legacy v1 settings snapshot (all core v1 keys without "rig") MUST still decode as RigRecipe.Legacy.
		val completeModern = WorkspaceSettingsCodec.encode(PipelineConfig())
		val completeLegacy = JsonObject(completeModern - WorkspaceSettingsCodec.RIG)
		val decodedLegacy = WorkspaceSettingsCodec.decode(completeLegacy)
		assertEquals(RigRecipe.Legacy, decodedLegacy.recipe)
		assertEquals(completeLegacy, WorkspaceSettingsCodec.encode(decodedLegacy))

		// Explicit "rig": null still decodes as RigRecipe.Legacy even in a partial map.
		val explicitLegacy = buildJsonObject {
			put("atlasSize", 4096)
			put(WorkspaceSettingsCodec.RIG, JsonNull)
		}
		assertEquals(RigRecipe.Legacy, WorkspaceSettingsCodec.decode(explicitLegacy, modernBase).recipe)
	}
}
