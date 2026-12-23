package io.github.psd2live.core

import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.quality.GeneratedOverrideQuality
import io.github.psd2live.document.*
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.rig.model.*
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class MeshTopologyDriftReplayTest {
	@TempDir lateinit var temp: Path

	private fun quadMesh(left: Float = 100f, top: Float = 100f, right: Float = 200f, bottom: Float = 140f): DrawableMesh =
		DrawableMesh(
			positions = floatArrayOf(left, top, right, top, right, bottom, left, bottom),
			uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)

	private fun modelWithMeshes(vararg specs: Pair<String, Int>): PuppetModel {
		val drawables = specs.mapIndexed { idx, (id, vertexCount) ->
			val positions = FloatArray(vertexCount * 2) { i ->
				val v = i / 2
				if (i % 2 == 0) 100f + (v % 10) * 10f else 100f + (v / 10) * 10f
			}
			val uvs = FloatArray(vertexCount * 2) { i ->
				val v = i / 2
				if (i % 2 == 0) (v % 10) / 10f else (v / 10) / 10f
			}
			val triCount = (vertexCount - 2).coerceAtLeast(1)
			val indices = IntArray(triCount * 3) { k ->
				when (k % 3) {
					0 -> 0
					1 -> (k / 3 + 1).coerceAtMost(vertexCount - 1)
					else -> (k / 3 + 2).coerceAtMost(vertexCount - 1)
				}
			}
			val tileId = PuppetSourceAtlas.tileIdFor("layer:$id", PuppetSourceAtlas.SOURCE_ID_RAW)
			Drawable(
				id = DrawableId(id),
				name = id,
				parentDeformerId = null,
				blendMode = BlendMode.Normal,
				maskedBy = emptyList(),
				mesh = DrawableMesh(positions, uvs, indices),
				geometryGrid = null,
				drawOrder = 500f + idx,
				atlasTileId = tileId,
				texturePage = 0,
			)
		}
		val tiles = drawables.map { d ->
			AtlasTile(
				id = d.atlasTileId!!,
				name = d.name,
				width = 100,
				height = 100,
				placement = AtlasPlacement(0, 0f, 0f, 1f, 1f, 0f),
				source = SourceLayerRef(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "layer:${d.id.raw}", true),
			)
		}
		return PuppetModel(
			parameters = listOf(Parameter(ParameterId("ParamBodyAngleX"), "Body X", -10f, 0f, 10f)),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = drawables,
			rootChildren = drawables.map { OrgChild.Drawable(it.id) },
			rootPartId = null,
			canvasWidth = 512f,
			canvasHeight = 512f,
			atlas = PuppetAtlas(pages = listOf(AtlasPage(256, 256)), tiles = tiles),
			sources = listOf(ArtSource(
				id = ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW),
				name = "source",
				path = null,
				format = "psd",
				layers = drawables.map { ArtSourceLayer("layer:${it.id.raw}", it.name, "", 100, 100, 100, 100, true) },
			)),
		).withDerivedRenderRoot()
	}

	@Test fun skeletonTopologyLockCoversKeyformSetLegacyEditsAndDownstreamOverrides() {
		val base = modelWithMeshes("ArtMeshLegwearL" to 90, "ArtMeshLegwearR" to 90, "ArtMeshTop" to 40)
		val spec = SkeletonSpec(bones = listOf(
			SkeletonBone("lower", "Lower", null, BoneRole.LOWER_BODY, Side.NONE, 200f, 200f, 200f, 260f, listOf("ArtMeshTop")),
			SkeletonBone("thighL", "Thigh L", "lower", BoneRole.THIGH, Side.LEFT, 210f, 260f, 210f, 340f, listOf("ArtMeshLegwearL")),
			SkeletonBone("calfL", "Calf L", "thighL", BoneRole.SHIN, Side.LEFT, 210f, 340f, 210f, 410f),
			SkeletonBone("thighR", "Thigh R", "lower", BoneRole.THIGH, Side.RIGHT, 190f, 260f, 190f, 340f, listOf("ArtMeshLegwearR")),
			SkeletonBone("calfR", "Calf R", "thighR", BoneRole.SHIN, Side.RIGHT, 190f, 340f, 190f, 410f),
		))
		val setCmd = buildJsonObject {
			put("op", "set")
			put("target", "mesh:ArtMeshLegwearL")
			put("key", buildJsonObject { put("ParamBodyAngleX", 10.0) })
			put("geometry", buildJsonObject { put("positionDeltas", JsonArray(List(180) { JsonPrimitive(0.0) })) })
		}
		val legacyEdit = RigKeyformSetEdit(
			target = RigTargetRef(RigTargetKind.ART_MESH, "ArtMeshLegwearR"),
			coordinate = mapOf("ParamBodyAngleX" to 10f),
			geometry = RigKeyformGeometryEdit(positionDeltas = List(180) { 0f }),
		)
		val overlay = RigEditOverlay(
			skeleton = spec,
			authoringJournal = listOf(setCmd),
			keyformSetEdits = listOf(legacyEdit),
		)

		val counts = SkeletonCanvasSkin.addressedCounts(overlay)
		assertEquals(setOf(90), counts["ArtMeshLegwearL"])
		assertEquals(setOf(90), counts["ArtMeshLegwearR"])

		val locked = SkeletonCanvasSkin.lockedTopology(base, overlay, placed = emptySet())
		assertTrue("ArtMeshLegwearL" in locked, "Journal op=set must lock bound limb mesh topology: $locked")
		assertTrue("ArtMeshLegwearR" in locked, "Legacy keyformSetEdits must lock bound limb mesh topology: $locked")

		// Downstream modifier-stack override passed via extraCommands must also lock topology.
		val extraOnlyOverlay = RigEditOverlay(skeleton = spec)
		val lockedViaExtra = SkeletonCanvasSkin.lockedTopology(base, extraOnlyOverlay, placed = emptySet(), extraCommands = listOf(setCmd))
		assertTrue("ArtMeshLegwearL" in lockedViaExtra, "Downstream modifier override must lock bound limb mesh topology: $lockedViaExtra")
	}

	@Test fun uncheckpointedReplayRecoversMeshVertexCountDriftAndPreservesChannels() {
		val base = modelWithMeshes("ArtMeshLegwearL" to 101, "ArtMeshSource" to 90)
		// Give ArtMeshSource a geometry cell at ParamBodyAngleX=10 with 90*2=180 deltas and opacity 0.6.
		val seeded = applyKeyformSet(
			base,
			RigKeyformSetEdit(
				target = RigTargetRef(RigTargetKind.ART_MESH, "ArtMeshSource"),
				coordinate = mapOf("ParamBodyAngleX" to 10f),
				geometry = RigKeyformGeometryEdit(positionDeltas = List(180) { 0.5f }),
				channels = RigKeyformChannelsEdit(opacity = 0.6f),
			),
		)
		val mismatchedJournalSet = buildJsonObject {
			put("op", "set")
			put("target", "mesh:ArtMeshLegwearL")
			put("key", buildJsonObject { put("ParamBodyAngleX", 10.0) })
			put("geometry", buildJsonObject { put("positionDeltas", JsonArray(List(180) { JsonPrimitive(1.0) })) })
			put("channels", buildJsonObject { put("opacity", 0.5) })
		}
		val mismatchedCopy = buildJsonObject {
			put("op", "copy")
			put("target", "mesh:ArtMeshSource")
			put("destination", "mesh:ArtMeshLegwearL")
			put("from", buildJsonObject { put("ParamBodyAngleX", 10.0) })
			put("key", buildJsonObject { put("ParamBodyAngleX", -10.0) })
		}
		val mismatchedCanvasGeometry = buildJsonObject {
			put("op", "canvas_geometry")
			put("kind", "mesh")
			put("id", "ArtMeshLegwearL")
			put("key", buildJsonObject { put("ParamBodyAngleX", 10.0) })
			put("points", JsonArray(List(180) { JsonPrimitive(0.0) }))
		}
		val mismatchedVertexGroup = buildJsonObject {
			put("op", VertexGroupJournal.PUT)
			put("id", "vg_leg")
			put("name", "Leg")
			put("target", "mesh:ArtMeshLegwearL")
			put("weights", JsonArray(List(90) { JsonPrimitive(1.0) }))
		}
		val legacyMismatchedSet = RigKeyformSetEdit(
			target = RigTargetRef(RigTargetKind.ART_MESH, "ArtMeshLegwearL"),
			coordinate = mapOf("ParamBodyAngleX" to 0f),
			geometry = RigKeyformGeometryEdit(positionDeltas = List(180) { 0.25f }),
			channels = RigKeyformChannelsEdit(opacity = 0.4f),
		)
		val overlay = RigEditOverlay(
			keyformSetEdits = listOf(legacyMismatchedSet),
			authoringJournal = listOf(mismatchedJournalSet, mismatchedCopy, mismatchedCanvasGeometry, mismatchedVertexGroup),
		)

		val outcome = overlay.applyToReporting(seeded)
		val leg = outcome.model.drawables.single { it.id.raw == "ArtMeshLegwearL" }
		val opacityGrid = requireNotNull(leg.channelGrids[FormChannel.OPACITY]) { "Non-geometry opacity channel must be preserved" }
		val opacityAt10 = (findCellAtCoordinate(opacityGrid, mapOf("ParamBodyAngleX" to 10f))?.form as? ChannelValue.Scalar)?.value
		val opacityAt0 = (findCellAtCoordinate(opacityGrid, mapOf("ParamBodyAngleX" to 0f))?.form as? ChannelValue.Scalar)?.value
		val opacityAtNeg10 = (findCellAtCoordinate(opacityGrid, mapOf("ParamBodyAngleX" to -10f))?.form as? ChannelValue.Scalar)?.value
		assertEquals(0.5f, opacityAt10)
		assertEquals(0.4f, opacityAt0)
		assertEquals(0.6f, opacityAtNeg10)

		assertEquals(5, outcome.notes.size, "Expected 5 superseded notes, got: ${outcome.notes}")
		assertTrue(outcome.notes.all { it.index >= 0 }, "Schema requires non-negative indices: ${outcome.notes}")
		assertTrue(outcome.notes.all { it.targets == listOf("ArtMeshLegwearL") }, "Unexpected targets: ${outcome.notes}")

		val report = GeneratedOverrideQuality.report(outcome.issues, outcome.notes)
		assertEquals(5, report.getValue("findings").jsonArray.size)
	}

	@Test fun strictValidationStillFailsOnLiveCompileDirectApplyAndPostCheckpointReplay() {
		val base = modelWithMeshes("ArtMeshLegwearL" to 101)
		val mismatchedSetCmd = buildJsonObject {
			put("op", "set")
			put("target", "mesh:ArtMeshLegwearL")
			put("key", buildJsonObject { put("ParamBodyAngleX", 10.0) })
			put("geometry", buildJsonObject { put("positionDeltas", JsonArray(List(180) { JsonPrimitive(0.0) })) })
		}

		// Live compile must remain strict.
		val compileError = assertFailsWith<IllegalArgumentException> {
			RigAuthoringJournal.compile(base, JsonArray(listOf(mismatchedSetCmd)))
		}
		assertTrue(compileError.message?.contains("position deltas size mismatch") == true)

		// Direct applyKeyformSet must remain strict.
		val directError = assertFailsWith<IllegalArgumentException> {
			applyKeyformSet(
				base,
				RigKeyformSetEdit(
					target = RigTargetRef(RigTargetKind.ART_MESH, "ArtMeshLegwearL"),
					coordinate = mapOf("ParamBodyAngleX" to 10f),
					geometry = RigKeyformGeometryEdit(positionDeltas = List(180) { 0f }),
				),
			)
		}
		assertTrue(directError.message?.contains("position deltas size mismatch") == true)

		// Post-checkpoint replay must remain strict.
		val built = BuiltRig(
			puppet = base,
			pageByDrawableId = emptyMap(),
			sourceBoundsByDrawableId = emptyMap(),
			layerIdByDrawableId = emptyMap(),
			faceCenterX = 0f,
			faceCenterY = 0f,
			faceRadiusX = 0f,
			faceRadiusY = 0f,
			warnings = emptyList(),
		)
		val checkpoint = RigCheckpoint.encode(AuthoredRig(built, emptyList()), "test-binding-key")
		val checkpointedOverlay = RigEditOverlay(authoringJournal = listOf(checkpoint, mismatchedSetCmd))
		val postCheckpointError = assertFailsWith<IllegalArgumentException> {
			checkpointedOverlay.applyToReporting(base)
		}
		assertTrue(postCheckpointError.message?.contains("position deltas size mismatch") == true)

		// Uncheckpointed canvas_geometry with explicit mesh_baseline must remain strict.
		val baselinedCanvasGeometry = buildJsonObject {
			put("op", "canvas_geometry")
			put("kind", "mesh")
			put("id", "ArtMeshLegwearL")
			put("key", buildJsonObject { put("ParamBodyAngleX", 10.0) })
			put("mesh_baseline", "present")
			put("points", JsonArray(List(180) { JsonPrimitive(0.0) }))
		}
		assertFailsWith<RuntimeException> {
			RigEditOverlay(authoringJournal = listOf(baselinedCanvasGeometry)).applyToReporting(base)
		}
	}

	@Test fun materializedPreviewPreservesStoredTopologyWhenSeeThroughRulesAreMissing() {
		val doc = Characters.eyed(legacyEyes = true)
		val config = WorkspaceSettingsCodec.decode(doc.settings).copy(
			layerOverrides = doc.layerOverrides,
			rigEdits = doc.rigEdits,
			seeThroughEyes = true,
		)
		val pipeline = PSD2LivePipeline()
		val built = pipeline.buildPreview(doc.source, config)
		val bindingKey = requireNotNull(built.sources.bindingKey ?: pipeline.bindingKey(doc.source, config))

		val stored = MaterializedRigCodec.encode(built.authored, bindingKey)
		val olderHeader = JsonObject(stored.header - "see_through_rules")
		val decoded = MaterializedRigCodec.decode(olderHeader, stored.objects)
		assertNull(decoded.authored.rig.seeThrough, "Codec keeps legacy missing see_through_rules as null")

		val restored = pipeline.materializedPreview(doc.source, config, decoded.authored, decoded.bindingKey)
		assertNotNull(restored, "materializedPreview must not discard stored authored rig when only see_through_rules is absent")
		assertEquals(
			built.authored.rig.puppet.drawables.associate { it.id.raw to it.mesh?.vertexCount },
			restored.authored.rig.puppet.drawables.associate { it.id.raw to it.mesh?.vertexCount },
		)
		assertTrue(restored.rig.seeThrough.orEmpty().isNotEmpty(), "See-through candidates must be recomputed from stored puppet")
		assertTrue(restored.rig.seeThroughWindows.isNotEmpty(), "See-through windows must still be applied")
	}

	@Test fun modifierStackMeshSettingsChangeMigratesOrdinaryKeyformSetWithoutMismatch() = runBlocking {
		val project = SyntheticProject(temp.resolve("mod-mesh-settings"), 1, 96, 1)
		val baseDoc = project.tree.head().snapshot
		val baseConfig = PipelineConfig(
			atlasSize = 256,
			meshMaxEdgeDistance = 32f,
			meshInteriorDensity = 32f,
			rigEdits = RigEditOverlay(
				parameterEdits = listOf(RigParameterEdit("ParamMove", "Move", -1f, 1f, 0f, created = true)),
				modifierStack = RigModifierStack().toJson(),
			),
		)
		val builder = WorkspacePreviewBuilder(modifierCachesEnabled = false)
		val initialDoc = baseDoc.copy(settings = WorkspaceSettingsCodec.encode(baseConfig), rigEdits = baseConfig.rigEdits)
		val initialPreview = builder.build(initialDoc)
		val drawable = initialPreview.rig.puppet.drawables.single()
		val initialCount = requireNotNull(drawable.mesh).vertexCount

		val setCmd = buildJsonObject {
			put("op", "set")
			put("target", "mesh:${drawable.id.raw}")
			put("key", buildJsonObject { put("ParamMove", 1.0) })
			put("geometry", buildJsonObject { put("positionDeltas", JsonArray(List(initialCount * 2) { JsonPrimitive(2.0) })) })
		}
		val stack = RigModifierStack().add("motion", 1, listOf(ModifierTarget("mesh", drawable.id.raw)), buildJsonObject {
			put("id", "m1"); put("name", "M1"); put("duration", 1.0); putJsonArray("curves") {}
		})
		val editedConfig = baseConfig.copy(
			rigEdits = baseConfig.rigEdits.copy(
				authoringJournal = listOf(setCmd),
				modifierStack = stack.toJson(),
			),
		)
		val editedDoc = initialDoc.copy(settings = WorkspaceSettingsCodec.encode(editedConfig), rigEdits = editedConfig.rigEdits)
		val current = builder.build(editedDoc)

		val denserConfig = editedConfig.copy(meshMaxEdgeDistance = 10f, meshInteriorDensity = 10f)
		val denserDoc = editedDoc.copy(settings = WorkspaceSettingsCodec.encode(denserConfig), rigEdits = denserConfig.rigEdits)
		val normalized = builder.normalizeMeshEdits(denserDoc, current)
		val rebuilt = builder.build(normalized)
		val rebuiltDrawable = rebuilt.rig.puppet.drawables.single { it.id == drawable.id }
		val rebuiltMesh = requireNotNull(rebuiltDrawable.mesh)
		assertTrue(rebuiltMesh.vertexCount > initialCount,
			"Mesh settings change must rebuild denser mesh (before=$initialCount, after=${rebuiltMesh.vertexCount})")
		assertTrue(rebuilt.rig.supersededEntryNotes.isEmpty(),
			"Migrated keyform must replay cleanly without superseded notes: ${rebuilt.rig.supersededEntryNotes}")
		val migratedCell = rebuiltDrawable.geometryGrid?.let { findCellAtCoordinate(it, mapOf("ParamMove" to 1f)) }
		assertNotNull(migratedCell, "Migrated keyform geometry cell must be preserved")
		assertEquals(rebuiltMesh.vertexCount * 2, migratedCell.form.positionDeltas.size)
	}
}
