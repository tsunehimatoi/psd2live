package io.github.psd2live.project

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.psd.PsdWriter
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.migration.ProjectMigrationGateway
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies legacy v2 archive detection, strict rejection under [LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION],
 * read-only legacy inspection, and explicit one-shot conversion to single-source v3 via [ProjectMigrationGateway]
 * using raw ZIP/JSON v2 fixtures.
 */
class ProjectFormatV2SchemaTest {
	@TempDir
	lateinit var temp: Path

	@Test
	fun rawV2ArchiveIsDetectedRejectedUnderExplicitPolicyAndConvertedViaGateway() = runBlocking<Unit> {
		val v2Archive = temp.resolve("legacy-schema-v2.psd2live")
		val swingPlugin = ModifierPluginReference("example.swing", "1.2.0", "1".repeat(64))
		val stack = RigModifierStack()
			.add("swing", 1, listOf(ModifierTarget("mesh", "body")), id = "spring", plugin = swingPlugin)
			.update("spring") { it.copy(enabled = false) }
		val motion = buildJsonObject {
			put("id", "wave")
			put("name", "Wave")
			putJsonArray("events") {
				addJsonObject { put("time", 0.5); put("value", "peak") }
			}
		}
		val expressions = buildJsonArray {
			addJsonObject {
				put("id", "joy")
				put("name", "Joy")
				putJsonArray("entries") {}
			}
		}
		val pose = buildJsonObject {
			put("fade_in", 0.5)
			putJsonArray("groups") {
				addJsonArray { addJsonObject { put("part", "PartArmA") } }
			}
		}
		val motionSources = buildJsonObject {
			putJsonObject("custom") { put("source", "encoded") }
		}

		writeRawV2Archive(
			target = v2Archive,
			projectId = "v2-schema-proj",
			layoutNode = buildJsonObject {
				putJsonObject("layout") {
					putJsonObject("generation") { put("generated", true) }
					putJsonObject("layerTags") { putJsonArray("layer-0") { add(JsonPrimitive("hero")) } }
					putJsonArray("referenceLayerIds") { add(JsonPrimitive("layer-ref")) }
					putJsonObject("referencePins") {
						putJsonObject("layer-ref") { put("ParamAngleX", 15f) }
					}
					putJsonArray("layerMaterials") {
						addJsonObject { put("layerId", "layer-0"); put("materialId", "mat-0") }
					}
				}
			},
			materialsNode = buildJsonObject {
				putJsonObject("materials") {
					putJsonArray("folders") {
						addJsonObject { put("id", "folder-1"); put("name", "Folder") }
					}
					putJsonArray("items") {}
				}
			},
			rigNode = buildJsonObject {
				putJsonObject("rigEdits") {
					put("modifierStack", stack.toJson())
				}
			},
			clipsValue = buildJsonObject {
				putJsonArray("motions") { add(motion) }
				put("expressions", expressions)
				put("pose", pose)
				put("motionSources", motionSources)
			},
			journalEntries = buildJsonArray {
				addJsonObject { put("op", "test_noop") }
			},
		)

		// 1. Format detector and gateway detect legacy v2 container.
		val detected = assertNotNull(ProjectFormatDetector.detect(v2Archive))
		assertEquals(ProjectArchive.LEGACY_V2_VERSION, detected.containerVersion)
		assertTrue(detected.isLegacy)
		assertEquals(2, ProjectMigrationGateway.detectLegacyContainerVersion(v2Archive))

		// 2. ProjectRepository.open strictly rejects v2 under REQUIRE_EXPLICIT_CONVERSION.
		val rejected = assertFailsWith<LegacyProjectConversionRequiredException> {
			ProjectRepository().open(v2Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION)
		}
		assertEquals(2, rejected.containerVersion)
		assertTrue("container_v2" in rejected.reasons)

		// 3. Read-only inspection identifies container v2 and legacy schema fields without modifying the file.
		val bytesBeforeInspect = Files.readAllBytes(v2Archive)
		val report = ProjectMigrationGateway.inspectLegacyArchive(v2Archive)
		assertTrue(report.needsConversion)
		assertEquals(2, report.containerVersion)
		assertTrue("container_v2" in report.reasons)
		assertTrue("legacy_materials" in report.reasons)
		assertTrue("legacy_authoring_journal" in report.reasons)
		assertTrue(bytesBeforeInspect.contentEquals(Files.readAllBytes(v2Archive)))

		// 4. Explicit conversion migrates v2 to clean single-source v3 with backup preserved.
		val conversion = ProjectMigrationGateway.convertLegacyArchive(v2Archive, keepBackup = true)
		assertTrue(conversion.converted)
		assertEquals(2, conversion.sourceContainerVersion)
		val backup = assertNotNull(conversion.backupFile)
		assertTrue(Files.isRegularFile(backup))
		assertTrue(bytesBeforeInspect.contentEquals(Files.readAllBytes(backup)))

		val afterDetect = assertNotNull(ProjectFormatDetector.detect(v2Archive))
		assertEquals(ProjectFormatV3.VERSION, afterDetect.containerVersion)
		assertFalse(afterDetect.isLegacy)

		// 5. Converted v3 archive opens cleanly under strict REQUIRE_EXPLICIT_CONVERSION with sidecars & layout intact.
		ProjectRepository().open(v2Archive, LegacyMigrationPolicy.REQUIRE_EXPLICIT_CONVERSION).use { opened ->
			assertEquals(ProjectFormatV3.VERSION, opened.formatVersion)
			val doc = opened.history.head().snapshot
			assertTrue(doc.scene.meshes.isNotEmpty(), "Converted v3 archive must have solidified authoritative scene meshes")
			assertEquals(setOf("hero"), doc.layout.layerTags["layer-0"])
			assertEquals(listOf("wave"), doc.rigEdits.motionClips.map { it.id })
			assertEquals(1, doc.rigEdits.motionClips.single().events.size)
			assertEquals(listOf("joy"), doc.rigEdits.expressions.orEmpty().map { it.id })
			assertNotNull(doc.rigEdits.pose)
			assertEquals(motionSources["custom"], doc.rigEdits.motionSources["custom"])
		}
	}

	private fun writeRawV2Archive(
		target: Path,
		projectId: String,
		layoutNode: JsonObject,
		materialsNode: JsonObject,
		rigNode: JsonObject,
		clipsValue: JsonObject,
		journalEntries: JsonArray,
	) {
		val staging = Files.createTempDirectory(temp, "raw-v2-stage-")
		try {
			val synth = SyntheticProject(temp.resolve("raw-v2-src-${System.nanoTime()}"), layers = 1, size = 8, revisions = 1)
			val sourceArt = synth.tree.head().snapshot.source
			val layer = sourceArt.layers.single()
			val rgbaHash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
			val blobKey = WorkspaceRevisions.sha256(rgbaHash.encodeToByteArray())
			val pngBytes = PngCodec.write(RasterImage(layer.raster.width, layer.raster.height, layer.raster.rgba))
			val assetFile = staging.resolve("assets/$blobKey-${layer.raster.width}x${layer.raster.height}.png")
			Files.createDirectories(assetFile.parent)
			Files.write(assetFile, pngBytes)

			fun writeContentNode(folder: String, kind: String, value: JsonElement): String {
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

			val docHash = writeContentNode("document/nodes/document", "document", buildJsonObject { put("version", 1) })
			val settingsHash = writeContentNode("document/nodes/settings", "settings", buildJsonObject {
				putJsonObject("settings") { put("atlasSize", 64) }
			})
			val sourceHash = writeContentNode("document/nodes/source", "source", buildJsonObject {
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
			val layersHash = writeContentNode("document/nodes/layers", "layers", buildJsonObject {
				putJsonObject("layerVisibility") {}
				putJsonObject("layerOverrides") {}
				putJsonObject("parentOverrides") {}
				putJsonObject("meshOverrides") {}
			})
			val layoutHash = writeContentNode("document/nodes/layout", "layout", layoutNode)
			val materialsHash = writeContentNode("document/nodes/materials", "materials", materialsNode)
			val rigHash = writeContentNode("document/nodes/rig", "rig", rigNode)
			val journalHash = writeContentNode("document/nodes/journal", "journal", buildJsonObject {
				put("entries", journalEntries)
			})
			val clipsHash = writeContentNode("document/clips", "clips", clipsValue)

			val headId = "node-v2-head"
			val snapHash = "snap-v2-head"
			val revIndex = buildJsonObject {
				put("schema", 1)
				putJsonObject("nodes") {
					put("document", docHash)
					put("settings", settingsHash)
					put("source", sourceHash)
					put("layers", layersHash)
					put("layout", layoutHash)
					put("materials", materialsHash)
					put("rig", rigHash)
					put("journal", journalHash)
				}
				put("clips", clipsHash)
				putJsonArray("payloads") {}
				putJsonArray("bakes") {}
			}
			val snapKey = WorkspaceStore.snapshotKey(snapHash)
			ProjectArchive.writeJson(staging.resolve("history/revisions/$snapKey.json"), revIndex)

			val nodeKey = WorkspaceRevisions.sha256(headId.encodeToByteArray())
			ProjectArchive.writeJson(staging.resolve("history/nodes/$nodeKey.json"), buildJsonObject {
				put("id", headId)
				put("revisionId", snapHash)
				put("snapshotHash", snapHash)
				put("summary", "Legacy v2 head")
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
			ProjectArchive.write(staging, target, projectId, version = ProjectArchive.LEGACY_V2_VERSION)
		} finally {
			staging.toFile().deleteRecursively()
		}
	}
}
