package io.github.psd2live.project

import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.*
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class Phase0FragilityFixesTest {
	@TempDir lateinit var temp: Path

	@Test fun legacyMigratorPreservesV2MeshSeedsIntoV3() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("v2-seeds"), 1, 12, 1)
		val baseDoc = project.tree.head().snapshot
		val baseConfig = PipelineConfig(atlasSize = 64, meshSpacing = 8)
		val built = PSD2LivePipeline().buildPreview(baseDoc.source, baseConfig)
		val seeds = RigMeshSeed.captureNeutral(built, baseConfig)
		assertTrue(seeds.isNotEmpty(), "Expected at least one captured neutral mesh seed")

		val docWithSeeds = baseDoc.copy(
			settings = WorkspaceSettingsCodec.encode(baseConfig),
			rigEdits = baseDoc.rigEdits.copy(meshSeeds = seeds),
		)
		val rev = WorkspaceRevisions.of(docWithSeeds)
		project.tree.commit(project.tree.head().node.id, docWithSeeds, rev, rev, "Capture mesh seeds", "test")
		project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())

		val archive = temp.resolve("seeded-v2.psd2live")
		ProjectRepository(targetFormatVersion = ProjectFormatV2.VERSION).save(project.capture(), archive)
		assertEquals(ProjectFormatV2.VERSION, ProjectFormatDetector.detect(archive)?.containerVersion)

		val migrated = LegacyProjectMigrator.migrate(archive, LegacyMigrationOptions(keepBackup = false))
		assertEquals(ProjectFormatV2.VERSION, migrated.sourceVersion)
		assertEquals(ProjectFormatV3.VERSION, ProjectFormatDetector.detect(archive)?.containerVersion)

		ProjectRepository().open(archive).use { opened ->
			assertEquals(seeds, opened.history.head().snapshot.rigEdits.meshSeeds)
		}
	}

	@Test fun versionGovernanceRejectsUnknownSubtreeSchemasAndAcceptsMeshSeeds() {
		val manifestWithSeeds = ProjectManifestV3(
			projectId = "p1",
			requiredCapabilities = ProjectCapabilities.SUPPORTED_REQUIRED,
			optionalCapabilities = emptySet(),
			schemaRegistry = ProjectSchemaRegistry.MAX_SUPPORTED,
		)
		ProjectVersionGovernance.validate(manifestWithSeeds)
		assertEquals(1, ProjectSchemaRegistry.MAX_SUPPORTED[ProjectSchemaRegistry.RIG_MESH_SEEDS])

		val manifestWithUnknown = ProjectManifestV3(
			projectId = "p2",
			requiredCapabilities = ProjectCapabilities.SUPPORTED_REQUIRED,
			optionalCapabilities = emptySet(),
			schemaRegistry = mapOf("rig.futureSubtree" to 1),
		)
		assertFailsWith<UnsupportedProjectFormatException> {
			ProjectVersionGovernance.validate(manifestWithUnknown)
		}
	}

	@Test fun workspaceRevisionsRemainDeterministicAcrossJournalAppendsWithOverlayPartsCache() {
		val project = SyntheticProject(temp.resolve("rev-cache"), 1, 12, 1)
		val base = project.tree.head().snapshot
		val entry1 = buildJsonObject { put("op", "structure"); putJsonArray("edits") {} }
		val entry2 = buildJsonObject { put("op", "structure"); putJsonArray("edits") { add(buildJsonObject { put("action", "noop") }) } }
		val doc1 = base.copy(rigEdits = base.rigEdits.copy(authoringJournal = listOf(entry1)))
		val doc2 = base.copy(rigEdits = base.rigEdits.copy(authoringJournal = listOf(entry1, entry2)))

		val rev1a = WorkspaceRevisions.of(doc1)
		val rev2a = WorkspaceRevisions.of(doc2)
		val rev1b = WorkspaceRevisions.of(doc1.copy(rigEdits = doc1.rigEdits.copy()))
		val rev2b = WorkspaceRevisions.of(doc2.copy(rigEdits = doc2.rigEdits.copy()))
		assertEquals(rev1a, rev1b)
		assertEquals(rev2a, rev2b)
		assertNotEquals(rev1a, rev2a)
	}

	@Test fun generatedOverrideGeometryBindingSurvivesAtlasRepackAndDetectsRemesh() {
		val project = SyntheticProject(temp.resolve("override-repack"), 2, 16, 1)
		val source = project.tree.head().snapshot.source
		val pipeline = PSD2LivePipeline()
		val smallAtlas = pipeline.buildPreview(source, PipelineConfig(atlasSize = 64, texturePadding = 2, meshSpacing = 8))
		val largeAtlas = pipeline.buildPreview(source, PipelineConfig(atlasSize = 256, texturePadding = 24, meshSpacing = 8))
		val meshId = smallAtlas.rig.puppet.drawables.first().id.raw

		// Verify packed atlas UVs actually shifted across atlas repack
		val uvsSmall = smallAtlas.rig.puppet.drawables.first { it.id.raw == meshId }.mesh!!.uvs
		val uvsLarge = largeAtlas.rig.puppet.drawables.first { it.id.raw == meshId }.mesh!!.uvs
		assertFalse(uvsSmall.contentEquals(uvsLarge), "Atlas UVs should differ across atlas repack")

		val hashSmall = GeneratedOverrides.geometryBinding(smallAtlas.rig.puppet, "mesh", meshId)
		val hashLarge = GeneratedOverrides.geometryBinding(largeAtlas.rig.puppet, "mesh", meshId)
		assertEquals(hashSmall, hashLarge, "Atlas repack must not invalidate geometryBinding")
		assertTrue(GeneratedOverrides.matchesGeometryBinding(largeAtlas.rig.puppet, "mesh", meshId, hashSmall))

		// Flipping a triangle index must invalidate the binding
		val flipped = largeAtlas.rig.puppet.copy(
			drawables = largeAtlas.rig.puppet.drawables.map { d ->
				if (d.id.raw != meshId) d else {
					val m = d.mesh!!
					val idx = m.indices.copyOf()
					val tmp = idx[1]; idx[1] = idx[2]; idx[2] = tmp
					d.copy(mesh = io.github.psd2live.rig.model.DrawableMesh(m.positions, m.uvs, idx))
				}
			},
		)
		assertFalse(GeneratedOverrides.matchesGeometryBinding(flipped, "mesh", meshId, hashSmall))
	}

	@Test fun modifierEvaluatorPenetratesTexturesPagesThroughReusedStrippedStagesToDownstreamModifiers() {
		val page = TexturePage(16, 16, Bytes.of(byteArrayOf(1, 2, 3, 4)))
		val mesh = io.github.psd2live.format.model.Mesh(
			id = "MeshA",
			name = "Mesh A",
			parent = null,
			geometry = io.github.psd2live.format.model.MeshGeometry(
				positions = io.github.psd2live.format.model.Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = io.github.psd2live.format.model.Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = io.github.psd2live.format.model.Ints.values(0, 1, 2),
			),
			offsets = null,
			page = 0,
		)
		val baseIr = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("ParamA", "A", -1f, 1f, 0f)),
			meshes = listOf(mesh),
			textures = Textures(pages = listOf(page)),
		)
		val strippedIr = baseIr.copy(textures = baseIr.textures.copy(pages = emptyList()))

		val seenPagesByStage2 = ArrayList<Int>()
		val registry = RigModifierRegistry(
			listOf(
				RigModifierDefinition(
					type = "test.stage1",
					version = 1,
					plugin = ModifierAlgorithmPlugin { input, _, _ -> input },
				),
				RigModifierDefinition(
					type = "test.stage2",
					version = 1,
					plugin = ModifierAlgorithmPlugin { input, _, _ ->
						seenPagesByStage2 += input.textures.pages.size
						input
					},
				),
			)
		)
		val evaluator = RigModifierEvaluator(registry)
		val target = listOf(ModifierTarget("mesh", "MeshA"))
		val cachedStack = RigModifierStack()
			.add("test.stage1", 1, target, id = "m1")
			.add("test.stage2", 1, target, id = "m2", config = buildJsonObject { put("k", 1) })
		val editedStack = cachedStack.update("m2") { it.copy(config = buildJsonObject { put("k", 2) }) }

		val cache = RigModifierEvaluationCache()
		cache.snapshot = RigModifierEvaluationCache.Snapshot(
			context = "ctx" to false,
			authored = strippedIr,
			stack = cachedStack,
			entries = cachedStack.instances.map { ModifierEvaluation(it, ModifierStatus.ACTIVE) },
			outputs = listOf(strippedIr, strippedIr),
			capabilities = cachedStack.instances.associate { it.id to ModifierCapability(it.type, it.version, it.targets, id = it.id) },
			plugins = ModifierPluginStore.shared.revision.value,
			generatedOutputs = listOf(strippedIr, strippedIr),
		)

		val result = evaluator.evaluate(baseIr, editedStack, cache, context = "ctx")
		assertEquals(listOf(1), seenPagesByStage2)
		assertEquals(listOf(page), result.rig.textures.pages)
		assertTrue(cache.snapshot!!.outputs.all { it.textures.pages == listOf(page) })
	}

	@Test fun v2JoinAndMigratorRejectFutureNodeSchemasOnMeshSeedsAndJournal() {
		val snapshot = buildJsonObject {
			putJsonObject("rigEdits") {
				putJsonArray("authoringJournal") {}
				putJsonObject("meshSeeds") {
					putJsonObject("face") { put("id", "ArtMeshFace") }
				}
			}
		}
		val v2Root = temp.resolve("v2-schema-gate")
		val index = ProjectFormatV2.split(v2Root, snapshot)
		val tamperedNode = buildJsonObject {
			put("schema", 2)
			put("kind", "mesh-seeds")
			putJsonObject("value") { putJsonObject("meshSeeds") {} }
		}.toString().encodeToByteArray()
		val tamperedHash = WorkspaceRevisions.sha256(tamperedNode)
		java.nio.file.Files.write(v2Root.resolve("document/nodes/mesh-seeds/$tamperedHash.json"), tamperedNode)

		val tamperedIndex = JsonObject(
			index + ("nodes" to JsonObject(index.getValue("nodes").jsonObject + ("mesh-seeds" to JsonPrimitive(tamperedHash))))
		)
		assertFailsWith<IllegalArgumentException> {
			ProjectFormatV2.join(v2Root, tamperedIndex)
		}
	}
}
