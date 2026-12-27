package io.github.psd2live.core

import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceModelPresetEntry
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.WorkspacePresetSwitch
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceSettingsResultTypes
import io.github.psd2live.application.mergeProjectSettings
import io.github.psd2live.application.validateOperationSchema
import io.github.psd2live.core.legacy.LegacyUncheckpointedDriftIsolation
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.quality.GeneratedOverrideQuality
import io.github.psd2live.core.quality.GeneratedOverrideRule
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.WorkspaceSettingsCodec
import io.github.psd2live.document.WorkspaceSettingsSchema
import io.github.psd2live.format.compile.CapabilityProfile
import io.github.psd2live.format.compile.CapabilityScan
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.compile.Feature
import io.github.psd2live.format.compile.Handling
import io.github.psd2live.format.compile.PhysicsSupport
import io.github.psd2live.format.model.AdvancedIR
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.Curve
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput
import io.github.psd2live.format.model.PhysicsNormalization
import io.github.psd2live.format.model.PhysicsOutput
import io.github.psd2live.format.model.PhysicsSegment
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.rig.model.ArtSource
import io.github.psd2live.rig.model.ArtSourceId
import io.github.psd2live.rig.model.ArtSourceLayer
import io.github.psd2live.rig.model.AtlasPage
import io.github.psd2live.rig.model.AtlasPlacement
import io.github.psd2live.rig.model.AtlasTile
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.SourceLayerRef
import io.github.psd2live.rig.model.withDerivedRenderRoot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase3ArchitectureGovernanceTest {
	@TempDir lateinit var temp: Path

	companion object {
		private val sharedSingleLayerModel: RigPreviewModel by lazy {
			val dir = Files.createTempDirectory("phase3-arch-shared-")
			try {
				val project = SyntheticProject(dir, 1, 16, 1)
				val doc = project.tree.head().snapshot
				runBlocking { WorkspacePreviewBuilder().build(doc) }
			} finally {
				dir.toFile().deleteRecursively()
			}
		}
	}

	private fun singleMeshPuppet(meshId: String, vertexCount: Int): PuppetModel {
		val positions = FloatArray(vertexCount * 2) { idx -> (idx * 4).toFloat() }
		val uvs = FloatArray(vertexCount * 2) { 0.5f }
		val indices = intArrayOf(0, 1, 2)
		val tileId = PuppetSourceAtlas.tileIdFor("layer:$meshId", PuppetSourceAtlas.SOURCE_ID_RAW)
		val drawable = Drawable(
			id = DrawableId(meshId),
			name = meshId,
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(positions, uvs, indices),
			geometryGrid = null,
			drawOrder = 500f,
			atlasTileId = tileId,
			texturePage = 0,
		)
		val tile = AtlasTile(
			id = tileId,
			name = meshId,
			width = 64,
			height = 64,
			placement = AtlasPlacement(0, 0f, 0f, 1f, 1f, 0f),
			source = SourceLayerRef(ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW), "layer:$meshId", true),
		)
		return PuppetModel(
			parameters = listOf(io.github.psd2live.rig.model.Parameter(ParameterId("ParamX"), "X", -1f, 0f, 1f)),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(drawable),
			rootChildren = listOf(OrgChild.Drawable(drawable.id)),
			rootPartId = null,
			canvasWidth = 256f,
			canvasHeight = 256f,
			atlas = PuppetAtlas(pages = listOf(AtlasPage(256, 256)), tiles = listOf(tile)),
			sources = listOf(
				ArtSource(
					id = ArtSourceId(PuppetSourceAtlas.SOURCE_ID_RAW),
					name = "src",
					path = null,
					format = "psd",
					layers = listOf(ArtSourceLayer("layer:$meshId", meshId, "", 64, 64, 64, 64, true)),
				),
			),
		).withDerivedRenderRoot()
	}

	@Test
	fun wave3aSolidifiedOverlaysFailStrictlyWhileUnsolidifiedDriftEmitsWarningNeverInfo() {
		val puppet = singleMeshPuppet("ArtMeshHair", vertexCount = 12)
		val driftedSet = buildJsonObject {
			put("op", "set")
			put("target", "mesh:ArtMeshHair")
			put("key", buildJsonObject { put("ParamX", 1.0) })
			put("geometry", buildJsonObject { put("positionDeltas", JsonArray(List(40) { JsonPrimitive(1.0) })) })
		}

		// 1. Unsolidified legacy overlay: isolates drift and emits WARNING (never lies as INFO).
		val unsolidifiedOutcome = RigEditOverlay(authoringJournal = listOf(driftedSet)).applyToReporting(puppet)
		assertEquals(1, unsolidifiedOutcome.notes.size)
		val note = unsolidifiedOutcome.notes.single()
		assertTrue(note.dataLost)
		val report = GeneratedOverrideQuality.report(unsolidifiedOutcome.issues, unsolidifiedOutcome.notes)
		val finding = report.getValue("findings").jsonArray.single().jsonObject
		assertEquals(GeneratedOverrideRule.UNCHECKPOINTED_MESH_DRIFT_DROPPED.name, finding.getValue("code").jsonPrimitive.content)
		assertEquals("warning", finding.getValue("severity").jsonPrimitive.content)
		assertEquals("validity", finding.getValue("category").jsonPrimitive.content)

		// 2. Solidified modern overlay (non-empty meshSeeds): zero silent fallback, fails strictly!
		val dummySeed = buildJsonObject {
			put("id", "ArtMeshHair")
			put("layer_id", "layer:ArtMeshHair")
			put("source_id", PuppetSourceAtlas.SOURCE_ID_RAW)
			put("name", "ArtMeshHair")
			put("source_bounds", JsonArray(listOf(0f, 0f, 64f, 64f).map(::JsonPrimitive)))
			put("neutral_bounds", JsonArray(listOf(0f, 0f, 64f, 64f).map(::JsonPrimitive)))
			put("classification", buildJsonObject {
				put("type", "PRESET")
				put("tag", "FRONT_HAIR")
				put("side", "NONE")
			})
			put("mesh", buildJsonObject {
				put("canvas_positions", JsonArray(List(24) { JsonPrimitive(0f) }))
				put("canvas_uvs", JsonArray(List(24) { JsonPrimitive(0f) }))
				put("triangles", JsonArray(listOf(0, 1, 2).map(::JsonPrimitive)))
			})
			put("fixed_topology", false)
			put("frozen_axes", JsonArray(emptyList()))
			put("authored", buildJsonObject {})
		}
		val solidifiedOverlay = RigEditOverlay(
			meshSeeds = mapOf("layer:ArtMeshHair" to dummySeed),
			authoringJournal = listOf(driftedSet),
		)
		assertFailsWith<IllegalArgumentException> {
			solidifiedOverlay.applyToReporting(puppet)
		}
	}

	@Test
	fun wave3aMigrationGatewayCreatesBakBackupAndIsolatesReadOnlyInspection() {
		val archiveFile = temp.resolve("character.psd2live")
		ZipOutputStream(Files.newOutputStream(archiveFile)).use { zip ->
			zip.putNextEntry(ZipEntry("manifest.json"))
			zip.write("""{"format":"PSD2Live","containerVersion":3,"minReaderVersion":3,"projectId":"p1"}""".toByteArray(Charsets.UTF_8))
			zip.closeEntry()
		}
		val originalBytes = Files.readAllBytes(archiveFile)

		assertEquals(temp.resolve("character.bak.psd2live"), ProjectMigrationGateway.backupPathFor(archiveFile))

		// Path D: Read-only inspection leaves original file completely untouched and writes no .bak sibling.
		val readOnlyOut = ProjectMigrationGateway.prepareArchive(
			source = archiveFile,
			path = ProjectMigrationPath.READ_ONLY_INSPECT,
			keepBackup = true,
		)
		assertTrue(readOnlyOut.readOnly)
		assertNull(readOnlyOut.backupFile)
		assertNotEquals(archiveFile, readOnlyOut.targetFile)
		assertFalse(Files.exists(ProjectMigrationGateway.backupPathFor(archiveFile)))
		assertTrue(originalBytes.contentEquals(Files.readAllBytes(archiveFile)))

		// Path A: Lossless solidify creates canonical .bak.psd2live backup when keepBackup=true.
		val solidifyOut = ProjectMigrationGateway.prepareArchive(
			source = archiveFile,
			path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			keepBackup = true,
		)
		assertFalse(solidifyOut.readOnly)
		assertEquals(archiveFile, solidifyOut.targetFile)
		val bak = assertNotNull(solidifyOut.backupFile)
		assertTrue(Files.isRegularFile(bak))
		assertEquals("character.bak.psd2live", bak.fileName.toString())
	}

	@Test
	fun wave3aMigrationGatewayDetectsSolidificationPreviewsRecomputeAndSolidifiesAllPathsViaDocumentEdits() = runBlocking {
		val project = SyntheticProject(temp.resolve("migrate-doc"), layers = 2, size = 32, revisions = 1)
		val legacyDoc = project.tree.head().snapshot
		val legacyModel = WorkspacePreviewBuilder().build(legacyDoc)

		// Legacy document (modifierStack == null) and unsolidified v3 document (modifierStack != null, empty meshSeeds) both require solidification.
		assertTrue(ProjectMigrationGateway.requiresDocumentSolidification(legacyDoc))
		val unsolidifiedV3Doc = legacyDoc.copy(
			rigEdits = legacyDoc.rigEdits.copy(modifierStack = RigModifierStack().toJson()),
		)
		assertTrue(ProjectMigrationGateway.requiresDocumentSolidification(unsolidifiedV3Doc))
		assertFalse(
			ProjectMigrationGateway.requiresDocumentSolidification(
				legacyDoc.copy(layout = legacyDoc.layout.copy(generation = io.github.psd2live.project.WorkspaceGeneration.NotGenerated)),
			),
			"Ungenerated layout drafts must not prompt for solidification",
		)

		// Path B recompute preview returns real affected-layer count and modifier count.
		val preview = ProjectMigrationGateway.previewRecompute(legacyDoc, legacyModel)
		assertEquals(2, preview.affectedLayerIds.size)
		assertTrue(preview.droppedDriftCount >= 0)

		// Path D produces no document mutation operation and leaves the document untouched.
		assertNull(ProjectMigrationGateway.documentOperationFor(ProjectMigrationPath.READ_ONLY_INSPECT))
		assertEquals(legacyDoc, ProjectMigrationGateway.applyDocumentPath(legacyDoc, legacyModel, ProjectMigrationPath.READ_ONLY_INSPECT))

		// Paths A, B, and C route through WorkspaceDocumentEdits and guarantee solidified meshSeeds + splitDrawableIds + landmarks.
		for (path in listOf(
			ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			ProjectMigrationPath.RECOMPUTE_MODERN,
			ProjectMigrationPath.IMPORT_PURE_IR,
		)) {
			val op = assertNotNull(ProjectMigrationGateway.documentOperationFor(path))
			val migratedLegacy = WorkspaceDocumentEdits.apply(op, legacyDoc, legacyModel)
			assertNotNull(migratedLegacy.rigEdits.modifierStack, "$path must leave a non-null modifierStack")
			assertTrue(migratedLegacy.rigEdits.meshSeeds.isNotEmpty(), "$path must solidify meshSeeds")
			assertNotNull(migratedLegacy.rigEdits.landmarks, "$path must solidify landmarks")
			assertFalse(
				ProjectMigrationGateway.requiresDocumentSolidification(migratedLegacy),
				"$path output must satisfy requiresDocumentSolidification == false",
			)

			// Even an already-v3 document with modifierStack != null but empty meshSeeds gets solidified cleanly!
			val v3Model = WorkspacePreviewBuilder().build(unsolidifiedV3Doc)
			val migratedV3 = WorkspaceDocumentEdits.apply(op, unsolidifiedV3Doc, v3Model)
			assertTrue(migratedV3.rigEdits.meshSeeds.isNotEmpty(), "$path must solidify unsolidified v3 meshSeeds")
			assertNotNull(migratedV3.rigEdits.landmarks, "$path must solidify unsolidified v3 landmarks")
			assertFalse(ProjectMigrationGateway.requiresDocumentSolidification(migratedV3))
		}
	}

	@Test
	fun wave3bUnifiedSettingsSchemaValidatesAndRoundtripsAllRegisteredFields() {
		val initial = WorkspaceSettingsCodec.encode(PipelineConfig())
		validateOperationSchema(initial, WorkspaceSettingsResultTypes.settings, "settings")

		// Previously missing in WorkspaceSettingsEdits: hairSimulationFront, hairSimulationBack, drawOrderStep
		assertTrue("hairSimulationFront" in WorkspaceSettingsSchema.editableProjectSettingKeys)
		assertTrue("hairSimulationBack" in WorkspaceSettingsSchema.editableProjectSettingKeys)
		assertTrue("drawOrderStep" in WorkspaceSettingsSchema.editableProjectSettingKeys)

		val updated = mergeProjectSettings(
			initial,
			buildJsonObject {
				put("hairSimulationFront", true)
				put("hairSimulationBack", true)
				put("drawOrderStep", 25)
			},
		)
		assertTrue(updated.getValue("hairSimulationFront").jsonPrimitive.boolean)
		assertTrue(updated.getValue("hairSimulationBack").jsonPrimitive.boolean)
		assertEquals(25, updated.getValue("drawOrderStep").jsonPrimitive.int)
		validateOperationSchema(updated, WorkspaceSettingsResultTypes.settings, "settings")

		val decoded = WorkspaceSettingsCodec.decode(updated)
		assertTrue(decoded.hairSimulationFront)
		assertTrue(decoded.hairSimulationBack)
		assertEquals(25, decoded.drawOrderStep)

		assertFailsWith<IllegalArgumentException> {
			mergeProjectSettings(initial, buildJsonObject { put("drawOrderStep", 999) })
		}
	}

	@Test
	fun wave3bTypedPresetSwitchNeverCorruptsSchemaKeysOrDisplayNamesOnIdCollision() {
		val model = sharedSingleLayerModel
		val realMeshId = model.rig.puppet.drawables.single().id.raw
		val realMeshName = model.rig.puppet.drawables.single().name

		// Template uses a source mesh ID named "style" (colliding with shadow.world's "style" property & "CEL" enum!)
		// and "name" in targetNames. Typed structural remapping must NEVER corrupt JSON keys or non-reference strings.
		val collidingOldTarget = ModifierTarget("mesh", "style")
		val shadowWorldCfg = buildJsonObject {
			put("style", "CEL")
			put("colorMode", "CUSTOM")
			put("customColor", "style")
			put("intensity", 1.0)
		}
		val shadowCastCfg = buildJsonObject {
			put("name", "style")
			put("casters", JsonArray(listOf(JsonPrimitive("style"))))
			put("receivers", JsonArray(listOf(JsonPrimitive("style"))))
			put("placement", "BELOW_CASTER")
			put(
				"receiversByCaster",
				buildJsonObject {
					put("style", JsonArray(listOf(JsonPrimitive("style"))))
				},
			)
		}
		val template = RigModifierStack()
			.add("shadow.world", 1, listOf(collidingOldTarget), shadowWorldCfg, id = "m1")
			.add("shadow.cast", 1, listOf(collidingOldTarget), shadowCastCfg, id = "m2")

		val preset = WorkspaceModelPresetEntry(
			id = "p-collision",
			name = "Collision Test",
			stack = template.toJson(),
			targetNames = mapOf("style" to realMeshName),
		)
		val instantiated = WorkspacePresetSwitch.instantiate(preset, RigModifierStack(), model)

		val worldOut = instantiated.instances[0].config
		assertTrue("style" in worldOut, "Schema property key 'style' must never be renamed to target mesh ID: $worldOut")
		assertEquals("CEL", worldOut.getValue("style").jsonPrimitive.content)
		assertEquals("style", worldOut.getValue("customColor").jsonPrimitive.content, "Non-reference customColor string must stay untouched")

		val castOut = instantiated.instances[1].config
		assertEquals("style", castOut.getValue("name").jsonPrimitive.content, "Display name must never be ID-remapped")
		assertEquals(listOf(realMeshId), castOut.getValue("casters").jsonArray.map { it.jsonPrimitive.content })
		assertEquals(listOf(realMeshId), castOut.getValue("receivers").jsonArray.map { it.jsonPrimitive.content })
		val byCaster = castOut.getValue("receiversByCaster").jsonObject
		assertEquals(setOf(realMeshId), byCaster.keys)
		assertEquals(listOf(realMeshId), byCaster.getValue(realMeshId).jsonArray.map { it.jsonPrimitive.content })
	}

	@Test
	fun wave3cCapabilityScanDetectsMultiAxisChannelGridsAndMissingParameters() {
		val fourAxes = listOf(
			KeyAxis("P1", Floats.of(floatArrayOf(-1f, 1f))),
			KeyAxis("P2", Floats.of(floatArrayOf(-1f, 1f))),
			KeyAxis("P3", Floats.of(floatArrayOf(-1f, 1f))),
			KeyAxis("P4", Floats.of(floatArrayOf(-1f, 1f))),
		)
		val opacityGrid = KeyGrid<ChannelValue>(
			axes = fourAxes,
			cells = listOf(KeyCell(Ints.of(intArrayOf(0, 0, 0, 0)), ChannelValue.Scalar(1f))),
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = listOf(
				Parameter("P1", "P1", -1f, 1f, 0f),
				Parameter("P2", "P2", -1f, 1f, 0f),
				Parameter("P3", "P3", -1f, 1f, 0f),
				Parameter("P4", "P4", -1f, 1f, 0f),
			),
			parts = listOf(
				Part(
					id = "PartFace",
					name = "Face",
					children = emptyList(),
					channels = mapOf(Channel.OPACITY to opacityGrid),
				),
			),
			physics = Physics(
				groups = listOf(
					PhysicsGroup(
						id = "PhysHair",
						name = "Hair",
						inputs = listOf(PhysicsInput("ParamMissingInput", 100f, PhysicsSource.X, false)),
						outputs = listOf(PhysicsOutput("P1", 1, 1f, 100f, PhysicsSource.ANGLE, false)),
						segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1f)),
						normalization = PhysicsNormalization(-10f, 0f, 10f, -10f, 0f, 10f),
					),
				),
			),
			clips = listOf(
				Clip(
					id = "Idle",
					name = "Idle",
					group = "Idle",
					file = "Idle",
					duration = 1f,
					fps = 30f,
					loop = true,
					curves = listOf(Curve("ParamMissingCurve", 0f, 0f, emptyList())),
				),
			),
		)
		val cubismProfile = CapabilityProfile(
			warpLattice = true,
			parameterGrid = 3,
			blendShapes = true,
			timeline = true,
			physics = PhysicsSupport.PARAMETER_PENDULUM,
		)
		val losses = CapabilityScan.scan(ir, cubismProfile, ExportOptions("hero"))

		assertTrue(
			losses.any { it.objectId == "PartFace" && it.feature == Feature.PARAMETER_GRID && it.handling == Handling.APPROXIMATED },
			"Expected 4-axis part channel grid overflow loss, got: $losses",
		)
		assertTrue(
			losses.any { it.objectId == "PhysHair" && it.feature == Feature.PARAMETERS && it.handling == Handling.DROPPED },
			"Expected missing physics parameter loss, got: $losses",
		)
		assertTrue(
			losses.any { it.objectId == "Idle" && it.feature == Feature.PARAMETERS && it.handling == Handling.DROPPED },
			"Expected missing motion clip parameter loss, got: $losses",
		)
	}

	@Test
	fun presetSwitchPreservesNestedEyePartsGlueRolesOutputNamesAndGroups() {
		val model = sharedSingleLayerModel
		val realMeshId = model.rig.puppet.drawables.single().id.raw
		val realMeshName = model.rig.puppet.drawables.single().name
		val collidingOldTarget = ModifierTarget("mesh", "style")

		val scaffoldCfg = buildJsonObject {
			put("corrections", buildJsonObject {
				put("eyeParts", buildJsonObject {
					put("style", buildJsonObject {
						put("c0", buildJsonObject {
							put("sourceStamp", "style")
							put("side", "left")
							put("region", "style")
							put("primitive", "ellipse")
							put("contacts", JsonArray(listOf(buildJsonObject {
								put("region", "style")
								put("from", 0.1)
								put("to", 0.9)
								put("centre", JsonArray(listOf(JsonPrimitive(1.0), JsonPrimitive(2.0))))
							})))
						})
					})
				})
			})
		}
		val simCfg = buildJsonObject {
			put("id", "sim_hair")
			put("name", "style")
			put("kind", "hair")
			put("targets", JsonArray(listOf(JsonPrimitive("style"))))
			put("groups", buildJsonObject { put("pin", "style") })
			put("glue_roles", buildJsonObject { put("style|other_mesh", "pin") })
			put("output_names", buildJsonObject { put("modifier:m1:physics:0", "style") })
		}
		val template = RigModifierStack()
			.add("rig.scaffold", 1, listOf(collidingOldTarget), scaffoldCfg, id = "m1")
			.add("simulation", 1, listOf(collidingOldTarget), simCfg, id = "m2")
		val preset = WorkspaceModelPresetEntry(
			id = "p-nested",
			name = "Nested Maps Test",
			stack = template.toJson(),
			targetNames = mapOf("style" to realMeshName),
		)

		val instantiated = WorkspacePresetSwitch.instantiate(preset, RigModifierStack(), model)
		val eyePartsOut = instantiated.instances[0].config.getValue("corrections").jsonObject.getValue("eyeParts").jsonObject
		assertEquals(setOf(realMeshId), eyePartsOut.keys)
		val leaf = eyePartsOut.getValue(realMeshId).jsonObject.getValue("c0").jsonObject
		assertEquals("style", leaf.getValue("sourceStamp").jsonPrimitive.content)
		assertEquals("left", leaf.getValue("side").jsonPrimitive.content)
		assertEquals("style", leaf.getValue("region").jsonPrimitive.content)
		val contact = leaf.getValue("contacts").jsonArray.single().jsonObject
		assertEquals("style", contact.getValue("region").jsonPrimitive.content)
		assertTrue("from" in contact && "to" in contact && "centre" in contact)

		val simOut = instantiated.instances[1].config
		val groupsOut = simOut.getValue("groups").jsonObject
		assertEquals(setOf("pin"), groupsOut.keys)
		assertEquals("style", groupsOut.getValue("pin").jsonPrimitive.content)

		val glueRolesOut = simOut.getValue("glue_roles").jsonObject
		assertEquals(setOf("$realMeshId|other_mesh"), glueRolesOut.keys)
		assertEquals("pin", glueRolesOut.getValue("$realMeshId|other_mesh").jsonPrimitive.content)

		val outputNamesOut = simOut.getValue("output_names").jsonObject
		val newM1 = instantiated.instances[0].id
		assertEquals(setOf("modifier:$newM1:physics:0"), outputNamesOut.keys)
		assertEquals("style", outputNamesOut.getValue("modifier:$newM1:physics:0").jsonPrimitive.content)
	}

	@Test
	fun exportServiceLossLoopHandlesJsonNullBakeDisabledSimFailedSimAndVirtualBones() {
		val baseModel = sharedSingleLayerModel
		val meshId = baseModel.rig.puppet.drawables.single().id.raw
		val target = ModifierTarget("mesh", meshId)

		val stack = RigModifierStack(
			listOf(
				RigModifierInstance("sim-null-bake", "simulation", 1, listOf(target), config = buildJsonObject {
					put("enabled", true)
					put("bake", kotlinx.serialization.json.JsonNull)
				}),
				RigModifierInstance("sim-disabled", "simulation", 1, listOf(target), config = buildJsonObject {
					put("enabled", false)
					put("bake", kotlinx.serialization.json.JsonNull)
				}),
				RigModifierInstance("sim-failed", "simulation", 1, listOf(target), config = buildJsonObject {
					put("enabled", true)
				}),
			),
		)
		val report = buildJsonObject {
			put("entries", JsonArray(listOf(
				buildJsonObject { put("id", "sim-null-bake"); put("status", "active") },
				buildJsonObject { put("id", "sim-disabled"); put("status", "active") },
				buildJsonObject { put("id", "sim-failed"); put("status", "failed") },
			)))
		}
		val preview = baseModel.copy(
			config = baseModel.config.copy(rigEdits = baseModel.config.rigEdits.copy(modifierStack = stack.toJson())),
			rig = baseModel.rig.copy(modifierReport = report),
		)

		val modLosses = ExportService.modifierDiagnosticAndBakeLosses(preview, advancedRuntimeTarget = false)
		assertTrue(modLosses.any { it.objectId == "sim-null-bake" && it.feature == Feature.PHYSICS })
		assertFalse(modLosses.any { it.objectId == "sim-disabled" })
		assertEquals(1, modLosses.count { it.objectId == "sim-failed" })
		assertEquals(Feature.STRUCTURE, modLosses.single { it.objectId == "sim-failed" }.feature)

		val irWithVirtualBone = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = emptyList(),
			advanced = AdvancedIR(
				virtualBones = listOf(Deformer.Rotation(id = "vbone_1", name = "VBone", parent = null, part = null, baseAngle = 0f, pivot = null)),
			),
		)
		val boundaryLosses = ExportService.runtimeBoundaryLosses(irWithVirtualBone, advancedRuntimeTarget = false)
		assertEquals(1, boundaryLosses.size)
		assertEquals("vbone_1", boundaryLosses.single().objectId)
		assertEquals(Feature.BONES, boundaryLosses.single().feature)
	}

	@Test
	fun settingsSchemaRejectsStringifiedScalarsAndNonFiniteDecodeAndSyncsMcpInputSchema() {
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsSchema.validateChanges(buildJsonObject { put("meshOnly", "true") })
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsSchema.validateChanges(buildJsonObject { put("drawOrderStep", "25") })
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsSchema.validateChanges(buildJsonObject { put("headStrength", "1.5") })
		}
		assertFailsWith<IllegalArgumentException> {
			WorkspaceSettingsSchema.validateChanges(buildJsonObject { put("exportPixelsPerUnit", "100") })
		}

		val decodedInf = WorkspaceSettingsSchema.decodeScalars(
			buildJsonObject { put("exportPixelsPerUnit", "Infinity") },
			PipelineConfig(exportPixelsPerUnit = 100f),
		)
		assertNull(decodedInf.exportPixelsPerUnit)

		// Verify WorkspaceAuthoringOperations MCP settings_update schema covers every editable key in WorkspaceSettingsSchema.
		val stubWorkspace = java.lang.reflect.Proxy.newProxyInstance(
			io.github.psd2live.application.WorkspaceBackend::class.java.classLoader,
			arrayOf(io.github.psd2live.application.WorkspaceBackend::class.java),
		) { _, method, _ ->
			throw UnsupportedOperationException("Schema check must not invoke ${method.name}")
		} as io.github.psd2live.application.WorkspaceBackend
		val operations = WorkspaceOperations(stubWorkspace)
		try {
			val settingsDef = assertNotNull(operations.registry.definitions().firstOrNull { it.id == "settings_update" })
			val changeProps = settingsDef.requestSchema
				.getValue("properties").jsonObject
				.getValue("changes").jsonObject
				.getValue("properties").jsonObject
			val missing = WorkspaceSettingsSchema.editableProjectSettingKeys - changeProps.keys
			assertEquals(emptySet(), missing, "MCP settings_update schema must stay in sync with WorkspaceSettingsSchema")
		} finally {
			operations.close()
		}
	}

	@Test
	fun migrationGatewayHandlesP2lStaleBackupsUserActorCommitAndMalformedDriftRecovery() = runBlocking {
		assertEquals(temp.resolve("hero.bak.psd2live"), ProjectMigrationGateway.backupPathFor(temp.resolve("hero.p2l")))

		// Stale backup must never be silently reused when source content differs.
		val archiveFile = temp.resolve("stale-test.psd2live")
		ZipOutputStream(Files.newOutputStream(archiveFile)).use { zip ->
			zip.putNextEntry(ZipEntry("manifest.json"))
			zip.write("""{"format":"PSD2Live","containerVersion":3,"minReaderVersion":3,"projectId":"p-stale"}""".toByteArray(Charsets.UTF_8))
			zip.closeEntry()
		}
		val staleBak = temp.resolve("stale-test.bak.psd2live")
		Files.writeString(staleBak, "stale backup content")

		val res = ProjectMigrationGateway.prepareArchive(archiveFile, ProjectMigrationPath.LOSSLESS_SOLIDIFY, keepBackup = true)
		val createdBak = assertNotNull(res.backupFile)
		assertEquals("stale-test.bak2.psd2live", createdBak.fileName.toString())
		assertTrue(Files.readAllBytes(archiveFile).contentEquals(Files.readAllBytes(createdBak)))

		// Calling prepareArchive again with unchanged source reuses identical .bak2 cleanly instead of creating .bak3.
		val res2 = ProjectMigrationGateway.prepareArchive(archiveFile, ProjectMigrationPath.LOSSLESS_SOLIDIFY, keepBackup = true)
		assertEquals(createdBak, res2.backupFile)

		// applyArchiveDocumentPath solidifies unsolidified archive and records commit under MutationAuthor.USER.
		val project = SyntheticProject(temp.resolve("solidify-v3"), 1, 16, 1)
		val savedArchive = temp.resolve("solidify-v3.psd2live")
		val repo = ProjectRepository()
		repo.save(
			ProjectSaveCapture(
				projectId = "p-solid",
				history = project.tree.state(),
				presentation = buildJsonObject {},
				originalSource = null,
				store = project.store,
			),
			savedArchive,
		)
		val applied = ProjectMigrationGateway.applyArchiveDocumentPath(
			archivePath = savedArchive,
			path = ProjectMigrationPath.LOSSLESS_SOLIDIFY,
			repository = repo,
			author = MutationAuthor.USER,
		)
		assertTrue(applied)
		repo.open(savedArchive).use { opened ->
			val head = opened.history.head()
			assertEquals(MutationAuthor.USER.historyActor, head.node.actor)
			assertTrue(head.snapshot.rigEdits.meshSeeds.isNotEmpty())
			assertNotNull(head.snapshot.rigEdits.modifierStack)
		}

		// LegacyUncheckpointedDriftIsolation returns null cleanly on malformed "copy" commands.
		val puppet = singleMeshPuppet("ArtMeshHair", vertexCount = 4)
		val malformedCopy = buildJsonObject {
			put("op", "copy")
			put("target", "mesh:ArtMeshHair")
			put("from", buildJsonObject { put("ParamX", "not-a-float") })
			put("channels", JsonArray(listOf(JsonPrimitive(123))))
		}
		assertNull(
			LegacyUncheckpointedDriftIsolation.recoverJournalEntry(
				model = puppet,
				command = malformedCopy,
				skins = PrimitiveSkins(emptyMap(), emptyList()),
				failure = IllegalArgumentException("position deltas size mismatch"),
				index = 0,
				priorNotes = emptyList(),
			),
		)
	}
}
