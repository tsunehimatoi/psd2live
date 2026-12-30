package io.github.psd2live.project

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionData
import io.github.psd2live.algorithms.motion.MotionEvent
import io.github.psd2live.algorithms.motion.MotionParameterRange
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.algorithms.simulation.SimBakedAxis
import io.github.psd2live.algorithms.simulation.SimBakedMode
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.migration.ProjectMigrationGateway
import io.github.psd2live.migration.ProjectMigrationPath
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract tests for explicit one-shot conversion from legacy `.psd2live` formats (v1 and v2) to single-source v3
 * via [ProjectMigrationGateway]:
 * - v1 (`manifest.version == 1`: chunked journal, bakes, legacy rasters)
 * - v2 (`manifest.version == 2`: split nodes, clips, payloads, external bakes)
 * - Backup preservation (`keepBackup = true` -> `.bak.psd2live`) vs cleanup (`keepBackup = false`)
 * - Read-only inspection path (`ProjectMigrationPath.READ_ONLY_INSPECT`) leaves original untouched
 * - Zero corruption of original file on cancellation
 */
class ProjectMigrationContractTest {
	@TempDir
	lateinit var temp: Path

	companion object {
		private val sharedV2: Path by lazy {
			val root = Files.createTempDirectory("v2-migration-shared-")
			root.toFile().deleteOnExit()
			val target = root.resolve("v2-all-schemas.psd2live")
			buildLegacyV2Archive(root, target)
			target
		}

		private fun makeSharedBake(seed: Int): SimBakeResult {
			val random = Random(seed)
			val keys = floatArrayOf(-30f, 0f, 30f)
			val offsets = mapOf("mesh" to List(keys.size) { FloatArray(64) { if (it % 4 == 0) 0f else random.nextFloat() * seed } })
			return SimBakeResult.fromJson(
				SimBakeResult(
					"fp$seed",
					mapOf("mesh" to 32),
					emptyList(),
					listOf(SimBakedMode(SimBakedAxis("ParamSim", keys, offsets), 12f, 0.5f)),
				).toJson()
			)
		}

		private fun buildLegacyV2Archive(root: Path, target: Path) {
			val synth = SyntheticProject(root.resolve("v2-src"), layers = 2, size = 8, revisions = 1)
			val sourceArt = synth.tree.head().snapshot.source
			val staging = Files.createTempDirectory(root, "v2-stage-")
			try {
				val layerJson = buildJsonArray {
					for (layer in sourceArt.layers) {
						val rgbaHash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
						val key = WorkspaceRevisions.sha256(rgbaHash.encodeToByteArray())
						val png = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
						val dst = staging.resolve("assets/$key-${layer.raster.width}x${layer.raster.height}.png")
						Files.createDirectories(dst.parent)
						Files.write(dst, png)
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
				}

				fun writeNode(folder: String, kind: String, value: JsonElement): String {
					val obj = buildJsonObject {
						put("schema", 1)
						put("kind", kind)
						put("value", value)
					}
					val bytes = obj.toString().encodeToByteArray()
					val hash = WorkspaceRevisions.sha256(bytes)
					val file = staging.resolve("$folder/$hash.json")
					Files.createDirectories(file.parent)
					Files.write(file, bytes)
					return hash
				}

				val (bakeHash, bakeBytes) = WorkspaceStore.packedBake(makeSharedBake(9).toJson())
				val bakeFile = staging.resolve("${ProjectArchive.BAKES}/$bakeHash.bin")
				Files.createDirectories(bakeFile.parent)
				Files.write(bakeFile, bakeBytes)

				val largePayload = buildJsonObject {
					put("op", "vertex_edit")
					put("payload", "x".repeat(700))
				}
				val payloadHash = writeNode("document/nodes/payload", "payload", largePayload)

				val stack = RigModifierStack().add("physics", 1, listOf(ModifierTarget("mesh", "body")), id = "mod-1")
				val clip = MotionClip(
					id = "wave",
					name = "Wave",
					events = listOf(MotionEvent(0.5f, "peak")),
					fileStem = "wave_file",
					capturedRanges = mapOf("ParamAngleX" to MotionParameterRange(-10f, 10f)),
				)
				val sim = RigSimEdit("sim-v2", "Ribbon", SimKind.CLOTH, listOf("mesh"))
				val simWithBakeRef = JsonObject(sim.toJson() + ("bake" to buildJsonObject { put(WorkspaceStore.BAKE_REF, bakeHash) }))

				val docHash = writeNode("document/nodes/document", "document", buildJsonObject { put("version", 1) })
				val settingsHash = writeNode("document/nodes/settings", "settings", buildJsonObject {
					putJsonObject("settings") { putJsonObject("atlas") { put("size", 1024) } }
				})
				val sourceHash = writeNode("document/nodes/source", "source", buildJsonObject {
					put("canvasWidth", sourceArt.widthPx)
					put("canvasHeight", sourceArt.heightPx)
					putJsonArray("groups") {}
					put("layers", layerJson)
				})
				val layersHash = writeNode("document/nodes/layers", "layers", buildJsonObject {
					putJsonObject("layerVisibility") {}
					putJsonObject("layerOverrides") {}
					putJsonObject("parentOverrides") {}
					putJsonObject("meshOverrides") {}
				})
				val rigHash = writeNode("document/nodes/rig", "rig", buildJsonObject {
					putJsonObject("rigEdits") {
						put("modifierStack", stack.toJson())
						putJsonArray("hitAreas") { add(RigHitAreaSpec.toJson(RigHitArea("HitAreaHead", "Head", listOf("layer-0")))) }
						putJsonArray("simulations") { add(simWithBakeRef) }
					}
				})
				val journalHash = writeNode("document/nodes/journal", "journal", buildJsonObject {
					putJsonArray("entries") {
						addJsonObject { put("\$payload", payloadHash) }
					}
				})
				val clipsHash = writeNode("document/clips", "clips", buildJsonObject {
					putJsonArray("motions") { add(MotionData.toJson(clip)) }
					putJsonObject("motionSources") {
						putJsonObject("custom") { put("source", "encoded") }
					}
				})

				val headId = "node-v2-head"
				val snapHash = "snap-v2-all"
				val revIndex = buildJsonObject {
					put("schema", 4)
					putJsonObject("nodes") {
						put("document", docHash)
						put("settings", settingsHash)
						put("source", sourceHash)
						put("layers", layersHash)
						put("rig", rigHash)
						put("journal", journalHash)
					}
					put("clips", clipsHash)
					putJsonArray("payloads") { add(JsonPrimitive(payloadHash)) }
					putJsonArray("bakes") { add(JsonPrimitive(bakeHash)) }
				}
				val snapKey = WorkspaceStore.snapshotKey(snapHash)
				ProjectArchive.writeJson(staging.resolve("history/revisions/$snapKey.json"), revIndex)
				val nodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())
				ProjectArchive.writeJson(staging.resolve("history/nodes/$nodeKey.json"), buildJsonObject {
					put("id", headId)
					put("revisionId", snapHash)
					put("snapshotHash", snapHash)
					put("summary", "v2 full schema")
					put("actor", "user")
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
				ProjectArchive.write(staging, target, SyntheticProject.PROJECT, version = ProjectArchive.LEGACY_V2_VERSION)
			} finally {
				staging.toFile().deleteRecursively()
			}
		}
	}

	private fun copyLegacyV2Archive(target: Path) {
		Files.copy(sharedV2, target)
	}

	private fun createLegacyV1Archive(target: Path) {
		val project = SyntheticProject(temp.resolve("v1-src"), layers = 2, size = 8, revisions = 1)
		val sourceArt = project.tree.head().snapshot.source
		val staging = Files.createTempDirectory(temp, "v1-stage-")
		try {
			val wsDir = staging.resolve("workspace/${SyntheticProject.PROJECT}")
			val layerJson = buildJsonArray {
				for (layer in sourceArt.layers) {
					val rgbaHash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
					val key = WorkspaceRevisions.sha256(rgbaHash.encodeToByteArray())
					val png = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
					val dst = wsDir.resolve("blobs/$key-${layer.raster.width}x${layer.raster.height}.png")
					Files.createDirectories(dst.parent)
					Files.write(dst, png)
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
			}

			val chunkEntries = buildJsonArray {
				repeat(5) { i -> addJsonObject { put("op", "test_v1_edit"); put("step", i) } }
			}
			val chunkBytes = chunkEntries.toString().encodeToByteArray()
			val chunkKey = WorkspaceRevisions.sha256(chunkBytes)
			val chunkFile = wsDir.resolve("history/journal/$chunkKey.json")
			Files.createDirectories(chunkFile.parent)
			Files.write(chunkFile, chunkBytes)

			val (bakeHash, bakeBytes) = WorkspaceStore.packedBake(makeSharedBake(7).toJson())
			val bakeFile = wsDir.resolve("history/bakes/$bakeHash.bin")
			Files.createDirectories(bakeFile.parent)
			Files.write(bakeFile, bakeBytes)

			val sim = RigSimEdit("sim1", "Hair", SimKind.CLOTH, listOf("mesh"))
			val simWithBakeRef = JsonObject(sim.toJson() + ("bake" to buildJsonObject { put(WorkspaceStore.BAKE_REF, bakeHash) }))

			val snapshot = buildJsonObject {
				put("version", 1)
				put("canvasWidth", sourceArt.widthPx)
				put("canvasHeight", sourceArt.heightPx)
				putJsonArray("groups") {}
				put("layers", layerJson)
				putJsonObject("layerVisibility") {}
				putJsonObject("layerOverrides") {}
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
				putJsonObject("settings") {}
				putJsonObject("rigEdits") {
					putJsonObject("authoringJournal") {
						putJsonArray("chunks") { add(JsonPrimitive(chunkKey)) }
					}
					putJsonArray("simulations") { add(simWithBakeRef) }
					putJsonArray("hitAreas") { add(RigHitAreaSpec.toJson(RigHitArea("HitV1", "Body", listOf("layer-0")))) }
				}
			}

			val headId = "node-v1-head"
			val snapHash = "snap-v1-head"
			val snapKey = WorkspaceStore.snapshotKey(snapHash)
			ProjectArchive.writeJson(wsDir.resolve("history/snapshots/$snapKey.json"), snapshot)
			val nodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())
			ProjectArchive.writeJson(wsDir.resolve("history/nodes/$nodeKey.json"), buildJsonObject {
				put("id", headId)
				put("revisionId", snapHash)
				put("snapshotHash", snapHash)
				put("summary", "v1 full edit")
				put("actor", "user")
				put("createdAt", Instant.EPOCH.toString())
			})
			ProjectArchive.writeJson(wsDir.resolve("HEAD.json"), buildJsonObject {
				put("version", 1)
				put("headNodeId", headId)
				putJsonArray("nodeOrder") { add(JsonPrimitive(headId)) }
			})

			Files.createDirectories(staging.resolve("source"))
			Files.write(staging.resolve("source/original.psd"), PsdWriter.write(sourceArt))
			ProjectArchive.writeJson(staging.resolve("workspace.json"), JsonObject(emptyMap()))
			ProjectArchive.write(staging, target, SyntheticProject.PROJECT, version = 1)
		} finally {
			staging.toFile().deleteRecursively()
		}
	}

	@Test
	fun migratesLegacyV1LosslesslyWithBackupPreserved() = runBlocking<Unit> {
		val v1File = temp.resolve("legacy-one.psd2live")
		createLegacyV1Archive(v1File)
		val originalBytes = Files.readAllBytes(v1File)

		val detected = assertNotNull(ProjectFormatDetector.detect(v1File))
		assertEquals(1, detected.containerVersion)
		assertTrue(detected.isLegacy)

		val result = ProjectMigrationGateway.convertLegacyArchive(v1File, keepBackup = true)
		assertTrue(result.converted)
		assertEquals(1, result.sourceContainerVersion)
		val backup = assertNotNull(result.backupFile)
		assertEquals("legacy-one.bak.psd2live", backup.fileName.toString())
		assertContentEquals(originalBytes, Files.readAllBytes(backup))

		val afterDetect = assertNotNull(ProjectFormatDetector.detect(v1File))
		assertEquals(3, afterDetect.containerVersion)
		assertFalse(afterDetect.isLegacy)

		ProjectRepository().open(v1File, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			assertEquals(3, opened.formatVersion)
			val headDoc = opened.history.head().snapshot
			assertEquals(2, headDoc.source.layers.size)
			assertTrue(headDoc.scene.meshes.isNotEmpty())
			assertEquals(listOf("HitV1"), headDoc.rigEdits.hitAreas.map { it.id })
		}
	}

	@Test
	fun migratesLegacyV2WithBothBackupAndCleanupModes() = runBlocking<Unit> {
		val v2BackupFile = temp.resolve("legacy-two-keep.psd2live")
		copyLegacyV2Archive(v2BackupFile)
		val v2CleanupFile = temp.resolve("legacy-two-clean.psd2live")
		Files.copy(v2BackupFile, v2CleanupFile)

		// Mode 1: keepBackup = true (default)
		val resKeep = ProjectMigrationGateway.convertLegacyArchive(v2BackupFile, keepBackup = true)
		assertTrue(resKeep.converted)
		assertEquals(2, resKeep.sourceContainerVersion)
		assertNotNull(resKeep.backupFile)
		assertEquals("legacy-two-keep.bak.psd2live", resKeep.backupFile!!.fileName.toString())
		assertTrue(Files.isRegularFile(resKeep.backupFile!!))

		// Mode 2: keepBackup = false
		val resClean = ProjectMigrationGateway.convertLegacyArchive(v2CleanupFile, keepBackup = false)
		assertTrue(resClean.converted)
		assertEquals(2, resClean.sourceContainerVersion)
		assertNull(resClean.backupFile)
		assertFalse(Files.exists(temp.resolve("legacy-two-clean.bak.psd2live")))

		// Both converted v3 files open cleanly under strict REQUIRE_EXPLICIT_CONVERSION.
		for (migrated in listOf(v2BackupFile, v2CleanupFile)) {
			ProjectRepository().open(migrated, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
				assertEquals(3, opened.formatVersion)
				val headDoc = opened.history.head().snapshot
				assertEquals(2, headDoc.source.layers.size)
				assertTrue(headDoc.scene.meshes.isNotEmpty())
				assertEquals(listOf("HitAreaHead"), headDoc.rigEdits.hitAreas.map { it.id })
				assertEquals(listOf("wave"), headDoc.rigEdits.motionClips.map { it.id })
				assertTrue("custom" in headDoc.rigEdits.motionSources)
			}
		}
	}

	@Test
	fun cancelledOrReadOnlyMigrationLeavesOriginalUntouched() = runBlocking<Unit> {
		val v2File = temp.resolve("untouched.psd2live")
		copyLegacyV2Archive(v2File)
		val beforeBytes = Files.readAllBytes(v2File)

		assertFailsWith<CancellationException> {
			var checks = 0
			ProjectMigrationGateway.convertLegacyArchive(
				source = v2File,
				keepBackup = false,
				checkCancelled = {
					if (++checks >= 2) throw CancellationException("User cancelled migration")
				},
			)
		}

		// Original file is 100% untouched and still v2
		assertContentEquals(beforeBytes, Files.readAllBytes(v2File))
		assertEquals(2, ProjectFormatDetector.detect(v2File)?.containerVersion)

		// READ_ONLY_INSPECT converts into an isolated temp copy, leaving original file untouched on disk.
		val readOnlyResult = ProjectMigrationGateway.convertLegacyArchive(
			source = v2File,
			keepBackup = false,
			path = ProjectMigrationPath.READ_ONLY_INSPECT,
		)
		try {
			assertTrue(readOnlyResult.converted)
			assertNotEquals(v2File.toAbsolutePath().normalize(), readOnlyResult.targetFile.toAbsolutePath().normalize())
			assertContentEquals(beforeBytes, Files.readAllBytes(v2File))
			assertEquals(2, ProjectFormatDetector.detect(v2File)?.containerVersion)
			assertEquals(3, ProjectFormatDetector.detect(readOnlyResult.targetFile)?.containerVersion)
		} finally {
			readOnlyResult.targetFile.parent?.toFile()?.deleteRecursively()
		}
	}

	@Test
	fun repositoryOpenRejectsLegacyV2UntilExplicitGatewayConversion() = runBlocking<Unit> {
		val v2File = temp.resolve("open-migrate.psd2live")
		copyLegacyV2Archive(v2File)

		val rejected = assertFailsWith<LegacyProjectConversionRequiredException> {
			ProjectRepository().open(v2File, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		assertEquals(2, rejected.containerVersion)

		val prepared = ProjectMigrationGateway.prepareArchive(v2File, keepBackup = true)
		assertEquals(2, prepared.sourceContainerVersion)
		assertEquals(3, ProjectFormatDetector.detect(v2File)?.containerVersion)
		assertTrue(Files.isRegularFile(temp.resolve("open-migrate.bak.psd2live")))

		ProjectRepository().open(v2File, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			assertEquals(3, opened.formatVersion)
			assertTrue(opened.history.head().snapshot.scene.meshes.isNotEmpty())
		}
	}
}
