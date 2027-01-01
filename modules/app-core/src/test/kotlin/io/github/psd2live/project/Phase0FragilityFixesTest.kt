/**
 * Verifies v2-to-v3 legacy migration solidification, schema version governance,
 * deterministic revision hashing, atlas-repack-safe override bindings, and legacy key gates.
 */
package io.github.psd2live.project

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.*
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.Textures
import io.github.psd2live.migration.ProjectMigrationGateway
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.*

class Phase0FragilityFixesTest {
	@TempDir lateinit var temp: Path

	@Test fun legacyGatewayConvertsV2ArchiveIntoSolidifiedV3Scene() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("v2-seeds"), 1, 12, 1)
		val sourceArt = project.tree.head().snapshot.source
		val layer = sourceArt.layers.single()

		val archive = temp.resolve("seeded-v2.psd2live")
		val staging = Files.createTempDirectory(temp, "v2-fragility-stage-")
		try {
			val rgbaHash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val blobKey = WorkspaceRevisions.sha256(rgbaHash.encodeToByteArray())
			val png = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			val assetPath = staging.resolve("assets/$blobKey-${layer.raster.width}x${layer.raster.height}.png")
			Files.createDirectories(assetPath.parent)
			Files.write(assetPath, png)

			fun writeNode(folder: String, kind: String, value: JsonObject): String {
				val node = buildJsonObject {
					put("schema", 1)
					put("kind", kind)
					put("value", value)
				}
				val bytes = node.toString().encodeToByteArray()
				val hash = WorkspaceRevisions.sha256(bytes)
				val dst = staging.resolve("$folder/$hash.json")
				Files.createDirectories(dst.parent)
				Files.write(dst, bytes)
				return hash
			}

			val docHash = writeNode("document/nodes/document", "document", buildJsonObject { put("version", 1) })
			val settingsHash = writeNode("document/nodes/settings", "settings", buildJsonObject {
				putJsonObject("settings") { put("atlasSize", 64); put("meshSpacing", 8) }
			})
			val sourceHash = writeNode("document/nodes/source", "source", buildJsonObject {
				put("canvasWidth", sourceArt.widthPx)
				put("canvasHeight", sourceArt.heightPx)
				putJsonArray("groups") {}
				putJsonArray("layers") {
					addJsonObject {
						put("id", layer.id.raw)
						put("name", layer.name)
						put("groupPath", layer.groupPath)
						put("kind", layer.kind.name)
						put("visible", layer.visible)
						put("order", layer.order)
						put("left", layer.bounds.left)
						put("top", layer.bounds.top)
						put("width", layer.bounds.width)
						put("height", layer.bounds.height)
						put("opacity", layer.opacity)
						put("clipped", layer.clipped)
						put("blend", layer.blend.name)
						put("rasterWidth", layer.raster.width)
						put("rasterHeight", layer.raster.height)
						put("rgbaBlob", rgbaHash)
					}
				}
			})
			val rigHash = writeNode("document/nodes/rig", "rig", buildJsonObject {
				putJsonObject("rigEdits") {}
			})
			val headId = "node-v2-head"
			val snapHash = "snap-v2-head"
			val snapKey = WorkspaceStore.snapshotKey(snapHash)
			ProjectArchive.writeJson(staging.resolve("history/revisions/$snapKey.json"), buildJsonObject {
				put("schema", 1)
				putJsonObject("nodes") {
					put("document", docHash)
					put("settings", settingsHash)
					put("source", sourceHash)
					put("rig", rigHash)
				}
				putJsonArray("payloads") {}
				putJsonArray("bakes") {}
			})
			val nodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())
			ProjectArchive.writeJson(staging.resolve("history/nodes/$nodeKey.json"), buildJsonObject {
				put("id", headId)
				put("revisionId", snapHash)
				put("snapshotHash", snapHash)
				put("summary", "Capture v2")
				put("actor", "test")
				put("createdAt", Instant.EPOCH.toString())
			})
			ProjectArchive.writeJson(staging.resolve("history/HEAD.json"), buildJsonObject {
				put("version", 1)
				put("headNodeId", headId)
				putJsonArray("nodeOrder") { add(JsonPrimitive(headId)) }
			})
			Files.createDirectories(staging.resolve("source"))
			Files.write(staging.resolve("source/original.psd"), PsdWriter.write(sourceArt))
			ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
			ProjectArchive.write(staging, archive, SyntheticProject.PROJECT, version = ProjectArchive.LEGACY_V2_VERSION)
		} finally {
			staging.toFile().deleteRecursively()
		}

		assertEquals(ProjectArchive.LEGACY_V2_VERSION, ProjectFormatDetector.detect(archive)?.containerVersion)
		val converted = ProjectMigrationGateway.convertLegacyArchive(archive, keepBackup = false)
		assertTrue(converted.converted)
		assertEquals(ProjectArchive.LEGACY_V2_VERSION, converted.sourceContainerVersion)
		assertEquals(ProjectFormatV3.VERSION, ProjectFormatDetector.detect(archive)?.containerVersion)

		ProjectRepository().open(archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			val reopened = opened.history.head().snapshot
			assertEquals(1, reopened.scene.meshes.size, "Converted v3 archive must solidify scene meshes")
			assertTrue(reopened.scene.meshes.single().vertexCount >= 3)
		}
	}

	@Test fun versionGovernanceRejectsUnknownSubtreeSchemasAndAcceptsSsotSchemas() {
		val manifestWithSsot = ProjectManifestV3(
			projectId = "p1",
			requiredCapabilities = ProjectCapabilities.SUPPORTED_REQUIRED,
			optionalCapabilities = emptySet(),
			schemaRegistry = ProjectSchemaRegistry.MAX_SUPPORTED,
		)
		ProjectVersionGovernance.validate(manifestWithSsot)
		assertEquals(1, ProjectSchemaRegistry.MAX_SUPPORTED[ProjectSchemaRegistry.SCENE])
		assertEquals(1, ProjectSchemaRegistry.MAX_SUPPORTED[ProjectSchemaRegistry.ATLAS])
		assertEquals(1, ProjectSchemaRegistry.MAX_SUPPORTED[ProjectSchemaRegistry.ASSETS])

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

	@Test fun workspaceRevisionsRemainDeterministicAcrossOverlayUpdatesWithPrefixCache() {
		val project = SyntheticProject(temp.resolve("rev-cache"), 1, 12, 1)
		val base = project.tree.head().snapshot
		val hit1 = RigHitArea("Hit1", "Head", listOf("layer-0"))
		val hit2 = RigHitArea("Hit2", "Body", listOf("layer-0"))
		val doc1 = base.copy(rigEdits = base.rigEdits.copy(hitAreas = listOf(hit1)))
		val doc2 = base.copy(rigEdits = base.rigEdits.copy(hitAreas = listOf(hit1, hit2)))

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
		val smallAtlas = pipeline.buildPreview(
			source,
			PipelineConfig(
				atlasSize = 256,
				texturePadding = 2,
				meshSpacing = 8,
				atlas = io.github.psd2live.document.atlas.AtlasState(
					config = io.github.psd2live.document.atlas.AtlasPackConfig(pageSize = 256, safetyMarginPx = 2),
				),
			),
		)
		val largeAtlas = pipeline.buildPreview(
			source,
			PipelineConfig(
				atlasSize = 512,
				texturePadding = 12,
				meshSpacing = 8,
				atlas = io.github.psd2live.document.atlas.AtlasState(
					config = io.github.psd2live.document.atlas.AtlasPackConfig(pageSize = 512, safetyMarginPx = 12),
				),
			),
		)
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

	@Test fun workspaceStoreLegacyKeyGateRejectsRemovedMeshSeedsAndAuthoringJournal() {
		val legacySnapshot = buildJsonObject {
			putJsonObject("rigEdits") {
				putJsonArray("authoringJournal") {}
				putJsonObject("meshSeeds") {
					putJsonObject("face") { put("id", "ArtMeshFace") }
				}
			}
		}
		val reasons = WorkspaceStore.detectLegacyKeys(legacySnapshot)
		assertTrue(reasons.isNotEmpty(), "Legacy rig keys meshSeeds/authoringJournal must be flagged by detectLegacyKeys")
		assertTrue(reasons.any { "authoringJournal" in it && "meshSeeds" in it }, "Unexpected legacy reasons: $reasons")
	}
}
