/**
 * Verifies embedded plugin deduplication, embed-policy enforcement, lazy on-demand
 * extraction, GC/shallow pruning, and single-copy PSD preservation in v3 archives.
 */
package io.github.psd2live.project

import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@org.junit.jupiter.api.Tag("integration")
class ProjectEmbeddedPluginsTest {
	@TempDir
	lateinit var temp: Path

	private fun modifierStackWithPlugins(vararg plugins: Triple<String, String, String>): JsonObject {
		var stack = RigModifierStack()
		val targets = listOf(ModifierTarget("mesh", "body"))
		plugins.forEachIndexed { idx, _ ->
			stack = stack.add("physics", 1, targets, id = "mod-$idx")
		}
		val withPlugins = stack.copy(
			instances = stack.instances.mapIndexed { idx, instance ->
				val (id, version, sha256) = plugins[idx]
				instance.copy(plugin = ModifierPluginReference(id, version, sha256))
			}
		)
		return withPlugins.toJson()
	}

	@Test
	fun v3WriteAndIncrementalSaveDeduplicateStoredPluginBlobs() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("dedup"), layers = 2, size = 8, revisions = 1)
		val blobA = "lightweight-plugin-a-payload".repeat(32).encodeToByteArray()
		val shaA = PackFileV3.sha256Hex(blobA)
		val blobB = "lightweight-plugin-b-payload".repeat(16).encodeToByteArray()
		val shaB = PackFileV3.sha256Hex(blobB)

		// Commit 1 references plugin A twice (two instances sharing same sha256)
		val head0 = project.tree.head()
		val doc1 = head0.snapshot.copy(
			rigEdits = head0.snapshot.rigEdits.copy(
				modifierStack = modifierStackWithPlugins(
					Triple("com.example.pluginA", "1.0.0", shaA),
					Triple("com.example.pluginA", "1.0.0", shaA),
				)
			)
		)
		val rev1 = WorkspaceRevisions.of(doc1)
		project.tree.commit(head0.node.id, doc1, rev1, rev1, "Add plugin A", "user")

		val resolver = PluginPackageResolver { ref ->
			when (ProjectEmbeddedPlugins.extractReferenceSha256(ref)) {
				shaA -> ResolvedPluginPackage(
					pluginId = "com.example.pluginA",
					version = "1.0.0",
					sha256 = shaA,
					sizeBytes = blobA.size.toLong(),
					embedPolicy = ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT,
					packageBytes = { blobA },
				)
				shaB -> ResolvedPluginPackage(
					pluginId = "com.example.pluginB",
					version = "2.1.0",
					sha256 = shaB,
					sizeBytes = blobB.size.toLong(),
					embedPolicy = ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT,
					packageBytes = { blobB },
				)
				else -> null
			}
		}

		val archive = temp.resolve("dedup.psd2live")
		val repo = ProjectRepository(writeHeadCache = false, pluginPackageResolver = resolver)
		repo.save(project.capture(), archive)

		// Verify STORED entry, deduplication, and optional capability
		ZipFile(archive.toFile()).use { zip ->
			val pluginEntries = zip.entries().toList().filter { it.name.startsWith(ProjectEmbeddedPlugins.PLUGINS_PREFIX) }
			assertEquals(
				setOf(ProjectEmbeddedPlugins.PLUGINS_INDEX, ProjectEmbeddedPlugins.entryPathForSha256(shaA)),
				pluginEntries.map { it.name }.toSet(),
			)
			for (e in pluginEntries) {
				assertEquals(ZipEntry.STORED, e.method, "Plugin entry ${e.name} must be STORED")
			}
		}
		val detected = assertNotNull(ProjectFormatDetector.detect(archive))
		assertTrue(ProjectCapabilities.EMBEDDED_PLUGINS_V1 in detected.optionalCapabilities)
		assertFalse(ProjectCapabilities.EMBEDDED_PLUGINS_V1 in detected.requiredCapabilities)

		// Incremental save adding plugin B reuses plugin A verbatim without duplicating
		repo.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			val cur = opened.history.head()
			val doc2 = cur.snapshot.copy(
				rigEdits = cur.snapshot.rigEdits.copy(
					modifierStack = modifierStackWithPlugins(
						Triple("com.example.pluginA", "1.0.0", shaA),
						Triple("com.example.pluginB", "2.1.0", shaB),
					)
				)
			)
			val rev2 = WorkspaceRevisions.of(doc2)
			opened.history.commit(cur.node.id, doc2, rev2, rev2, "Add plugin B", "user")
			repo.save(
				ProjectSaveCapture(opened.projectId, opened.history.state(), opened.presentation, opened.source, opened.store),
				archive,
			)
		}

		ZipFile(archive.toFile()).use { zip ->
			val pluginBlobs = zip.entries().toList()
				.filter { it.name.startsWith(ProjectEmbeddedPlugins.PLUGINS_PREFIX) && it.name.endsWith(ProjectEmbeddedPlugins.PLUGIN_BLOB_EXTENSION) }
			assertEquals(
				setOf(ProjectEmbeddedPlugins.entryPathForSha256(shaA), ProjectEmbeddedPlugins.entryPathForSha256(shaB)),
				pluginBlobs.map { it.name }.toSet(),
			)
			pluginBlobs.forEach { assertEquals(ZipEntry.STORED, it.method) }
		}

		repo.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { reopened ->
			val list = reopened.listEmbeddedPlugins()
			assertEquals(2, list.size)
			assertContentEquals(blobA, reopened.openEmbeddedPluginBytes(shaA))
			assertContentEquals(blobB, reopened.openEmbeddedPluginBytes(shaB))
		}
	}

	@Test
	fun externalOnlyAndOversizedPluginsNeverEmbedBlobsButPreserveExternalArtifacts() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("ext"), layers = 1, size = 8, revisions = 1)
		val shaExternal = PackFileV3.sha256Hex("external-plugin".encodeToByteArray())
		val shaOversized = PackFileV3.sha256Hex("oversized-plugin".encodeToByteArray())
		val shaSmall = PackFileV3.sha256Hex("small-plugin".encodeToByteArray())
		val smallBytes = "small-plugin-bytes".encodeToByteArray()

		val externalBytesRead = AtomicBoolean(false)
		val oversizedBytesRead = AtomicBoolean(false)

		val head0 = project.tree.head()
		val doc1 = head0.snapshot.copy(
			rigEdits = head0.snapshot.rigEdits.copy(
				modifierStack = modifierStackWithPlugins(
					Triple("com.example.external", "1.0.0", shaExternal),
					Triple("com.example.oversized", "1.0.0", shaOversized),
					Triple("com.example.small", "1.0.0", shaSmall),
				)
			)
		)
		val rev1 = WorkspaceRevisions.of(doc1)
		project.tree.commit(head0.node.id, doc1, rev1, rev1, "Mixed plugins", "user")

		val externalRef = ExternalPluginArtifactRef(
			artifactId = "onnx-model-v1",
			sha256 = PackFileV3.sha256Hex("weights".encodeToByteArray()),
			sourceRef = "https://models.example.invalid/onnx-model-v1.bin",
			sizeBytes = 250L * 1024L * 1024L,
			kind = "neural-weights",
		)
		val oversizedRef = ExternalPluginArtifactRef(
			artifactId = "native-runtime",
			sha256 = PackFileV3.sha256Hex("runtime".encodeToByteArray()),
			sourceRef = "https://releases.example.invalid/runtime.tar.zst",
			sizeBytes = 20L * 1024L * 1024L,
			kind = "native-binary",
		)

		val resolver = PluginPackageResolver { ref ->
			when (ProjectEmbeddedPlugins.extractReferenceSha256(ref)) {
				shaExternal -> ResolvedPluginPackage(
					pluginId = "com.example.external",
					version = "1.0.0",
					sha256 = shaExternal,
					sizeBytes = 1024L,
					embedPolicy = ProjectPluginEmbedPolicy.EXTERNAL_ONLY,
					externalArtifacts = listOf(externalRef),
					packageBytes = {
						externalBytesRead.set(true)
						ByteArray(1024)
					},
				)
				shaOversized -> ResolvedPluginPackage(
					pluginId = "com.example.oversized",
					version = "1.0.0",
					sha256 = shaOversized,
					sizeBytes = ProjectEmbeddedPlugins.DEFAULT_MAX_EMBED_BYTES + 1L,
					embedPolicy = ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT,
					externalArtifacts = listOf(oversizedRef),
					packageBytes = {
						oversizedBytesRead.set(true)
						ByteArray(16)
					},
				)
				shaSmall -> ResolvedPluginPackage(
					pluginId = "com.example.small",
					version = "1.0.0",
					sha256 = shaSmall,
					sizeBytes = smallBytes.size.toLong(),
					embedPolicy = ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT,
					packageBytes = { smallBytes },
				)
				else -> null
			}
		}

		val archive = temp.resolve("ext.psd2live")
		ProjectRepository(writeHeadCache = false, pluginPackageResolver = resolver).save(project.capture(), archive)

		assertFalse(externalBytesRead.get(), "external-only plugin bytes must never be read")
		assertFalse(oversizedBytesRead.get(), "oversized (>10 MB) plugin bytes must never be read")

		ZipFile(archive.toFile()).use { zip ->
			assertNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaExternal)))
			assertNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaOversized)))
			assertNotNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaSmall)))
		}

		ProjectRepository().open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			val byId = opened.listEmbeddedPlugins().associateBy { it.pluginId }
			assertEquals(3, byId.size)

			val ext = assertNotNull(byId["com.example.external"])
			assertFalse(ext.isEmbedded)
			assertNull(ext.entryPath)
			assertEquals(ProjectPluginEmbedPolicy.EXTERNAL_ONLY.wireValue, ext.embedPolicy)
			assertEquals(listOf(externalRef), ext.externalArtifacts)
			assertNull(opened.openEmbeddedPluginBytes(shaExternal))

			val big = assertNotNull(byId["com.example.oversized"])
			assertFalse(big.isEmbedded)
			assertNull(big.entryPath)
			assertEquals(ProjectEmbeddedPlugins.DEFAULT_MAX_EMBED_BYTES + 1L, big.sizeBytes)
			assertEquals(listOf(oversizedRef), big.externalArtifacts)
			assertNull(opened.openEmbeddedPluginBytes(shaOversized))

			val small = assertNotNull(byId["com.example.small"])
			assertTrue(small.isEmbedded)
			assertEquals(ProjectEmbeddedPlugins.entryPathForSha256(shaSmall), small.entryPath)
			assertContentEquals(smallBytes, opened.openEmbeddedPluginBytes(shaSmall))
		}
	}

	@Test
	fun lazyOpenDoesNotExtractPluginBlobsAndExtractsOnDemand() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("lazy-plug"), layers = 2, size = 8, revisions = 1)
		val payload = ByteArray(4096) { (it * 31).toByte() }
		val sha = PackFileV3.sha256Hex(payload)

		val head0 = project.tree.head()
		val doc1 = head0.snapshot.copy(
			rigEdits = head0.snapshot.rigEdits.copy(
				modifierStack = modifierStackWithPlugins(Triple("com.example.lazy", "1.2.3", sha))
			)
		)
		val rev1 = WorkspaceRevisions.of(doc1)
		project.tree.commit(head0.node.id, doc1, rev1, rev1, "Lazy plugin", "user")

		val resolver = PluginPackageResolver {
			ResolvedPluginPackage(
				pluginId = "com.example.lazy",
				version = "1.2.3",
				sha256 = sha,
				sizeBytes = payload.size.toLong(),
				packageBytes = { payload },
			)
		}

		val archive = temp.resolve("lazy-plug.psd2live")
		ProjectRepository(writeHeadCache = false, pluginPackageResolver = resolver).save(project.capture(), archive)

		ProjectRepository().open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			val extractedRoot = opened.store.root.parent
			val extractedFiles = Files.walk(extractedRoot).use { paths ->
				paths.filter(Files::isRegularFile).map { extractedRoot.relativize(it).toString().replace('\\', '/') }.toList()
			}
			assertTrue(
				extractedFiles.none { it.endsWith(ProjectEmbeddedPlugins.PLUGIN_BLOB_EXTENSION) || it.startsWith("plugins/") },
				"Plugin blobs must never be extracted eagerly on v3 open: $extractedFiles",
			)

			// On-demand read via openEmbeddedPluginBytes & extractEmbeddedPlugin
			val descriptors = opened.listEmbeddedPlugins()
			assertEquals(1, descriptors.size)
			assertContentEquals(payload, opened.openEmbeddedPluginBytes(sha))

			val targetFile = temp.resolve("extracted/plugin.p2lplugin")
			assertTrue(opened.extractEmbeddedPlugin(sha, targetFile))
			assertContentEquals(payload, Files.readAllBytes(targetFile))

			// Unknown or invalid SHA returns null / false cleanly
			assertNull(opened.openEmbeddedPluginBytes("not-a-sha"))
			assertFalse(opened.extractEmbeddedPlugin("not-a-sha", temp.resolve("nope.p2lplugin")))
		}
	}

	@Test
	fun gcAndShallowSavePruneUnreachableEmbeddedPluginsAndKeepReachableOnes() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("gc-plug"), layers = 1, size = 8, revisions = 1)
		val blobOld = "old-commit-only-plugin".repeat(16).encodeToByteArray()
		val shaOld = PackFileV3.sha256Hex(blobOld)
		val blobHead = "head-commit-plugin".repeat(16).encodeToByteArray()
		val shaHead = PackFileV3.sha256Hex(blobHead)

		val rootNode = project.tree.head()
		val docOld = rootNode.snapshot.copy(
			rigEdits = rootNode.snapshot.rigEdits.copy(
				modifierStack = modifierStackWithPlugins(Triple("com.example.old", "1.0.0", shaOld))
			)
		)
		val revOld = WorkspaceRevisions.of(docOld)
		val oldNode = project.tree.commit(rootNode.node.id, docOld, revOld, revOld, "Old plugin", "user").node

		val docHead = docOld.copy(
			rigEdits = docOld.rigEdits.copy(
				modifierStack = modifierStackWithPlugins(Triple("com.example.head", "2.0.0", shaHead))
			)
		)
		val revHead = WorkspaceRevisions.of(docHead)
		val headNode = project.tree.commit(oldNode.id, docHead, revHead, revHead, "Replace with head plugin", "user").node

		val resolver = PluginPackageResolver { ref ->
			when (ProjectEmbeddedPlugins.extractReferenceSha256(ref)) {
				shaOld -> ResolvedPluginPackage("com.example.old", "1.0.0", shaOld, blobOld.size.toLong(), packageBytes = { blobOld })
				shaHead -> ResolvedPluginPackage("com.example.head", "2.0.0", shaHead, blobHead.size.toLong(), packageBytes = { blobHead })
				else -> null
			}
		}

		val archive = temp.resolve("gc-plug.psd2live")
		val repo = ProjectRepository(writeHeadCache = false, pluginPackageResolver = resolver)
		repo.save(project.capture().copy(persistFullHistory = true), archive)

		// Both plugins present initially
		repo.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			assertEquals(setOf("com.example.old", "com.example.head"), opened.listEmbeddedPlugins().map { it.pluginId }.toSet())

			// 1. Shallow save keeping only HEAD prunes com.example.old and keeps com.example.head (even without resolver!)
			val shallowArchive = temp.resolve("shallow-plug.psd2live")
			ProjectRepository(writeHeadCache = false).saveShallow(
				ProjectSaveCapture(opened.projectId, opened.history.state(), opened.presentation, opened.source, opened.store),
				shallowArchive,
				keepNodeIds = setOf(headNode.id),
			)
			ZipFile(shallowArchive.toFile()).use { zip ->
				assertNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaOld)), "Shallow save must prune unreachable old plugin")
				assertNotNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaHead)), "Shallow save must keep reachable head plugin")
			}
			ProjectRepository().open(shallowArchive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { shallow ->
				assertEquals(listOf("com.example.head"), shallow.listEmbeddedPlugins().map { it.pluginId })
				assertContentEquals(blobHead, shallow.openEmbeddedPluginBytes(shaHead))
			}
		}

		// 2. GC keeping only root + head prunes oldNode and its unreachable plugin blob
		val gcResult = repo.gc(archive, setOf(rootNode.node.id, headNode.id))
		assertTrue(gcResult.removedObjects > 0)
		ZipFile(archive.toFile()).use { zip ->
			assertNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaOld)), "GC must prune unreachable plugin blob")
			assertNotNull(zip.getEntry(ProjectEmbeddedPlugins.entryPathForSha256(shaHead)), "GC must retain reachable plugin blob")
		}
		repo.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { afterGc ->
			assertEquals(listOf("com.example.head"), afterGc.listEmbeddedPlugins().map { it.pluginId })
			assertContentEquals(blobHead, afterGc.openEmbeddedPluginBytes(shaHead))
			assertNull(afterGc.openEmbeddedPluginBytes(shaOld))
		}
	}

	@Test
	fun openV3EliminatesDuplicateOriginalPsdCopyAndPreservesOwnedSource() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("single-copy"), layers = 3, size = 16, revisions = 2)
		val archive = temp.resolve("single-copy.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture(), archive)

		val expectedPsdBytes = ZipFile(archive.toFile()).use { zip ->
			zip.getInputStream(zip.getEntry("source/original.psd")).use { it.readBytes() }
		}

		val tempRootForCleanupCheck: Path
		repo.open(archive, LegacyMigrationPolicy.COMPATIBILITY_ONLY).use { opened ->
			val extractedRoot = opened.store.root.parent
			tempRootForCleanupCheck = extractedRoot

			// There must be NO duplicate source/original.psd alongside workspace/sources/<sha256>.psd
			assertFalse(
				Files.exists(extractedRoot.resolve("source/original.psd")),
				"openV3 must not leave a duplicate source/original.psd copy on disk",
			)
			val psdFiles = Files.walk(extractedRoot).use { paths ->
				paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".psd", ignoreCase = true) }.toList()
			}
			assertEquals(1, psdFiles.size, "Expected exactly 1 PSD file on disk after openV3, found: $psdFiles")

			val resolvedOwned = OwnedProjectSource.resolve(opened.store.root, opened.presentation)
			assertEquals(resolvedOwned, opened.source)
			assertEquals(psdFiles.single(), opened.source)
			assertContentEquals(expectedPsdBytes, Files.readAllBytes(opened.source))

			// Re-saving from the opened project works cleanly using opened.source
			val resaved = temp.resolve("resaved.psd2live")
			repo.save(
				ProjectSaveCapture(opened.projectId, opened.history.state(), opened.presentation, opened.source, opened.store),
				resaved,
			)
			val resavedPsdBytes = ZipFile(resaved.toFile()).use { zip ->
				zip.getInputStream(zip.getEntry("source/original.psd")).use { it.readBytes() }
			}
			assertContentEquals(expectedPsdBytes, resavedPsdBytes)
		}

		assertFalse(Files.exists(tempRootForCleanupCheck), "Closing OpenedProject must clean up its temp directory")
	}
}
