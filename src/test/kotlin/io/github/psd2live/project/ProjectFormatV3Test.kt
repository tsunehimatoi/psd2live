package io.github.psd2live.project

import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.RigObjects
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProjectFormatV3Test {
	@TempDir
	lateinit var temp: Path

	@Test
	fun outerZipUsesStoredModeAndLazyOpenLoadsOnlyHead() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("lazy"), layers = 4, size = 16, revisions = 10)
		val archive = temp.resolve("lazy.psd2live")
		ProjectRepository(writeHeadCache = false).save(project.capture().copy(persistFullHistory = true), archive)

		// Verify outer ZIP uses STORED mode for every entry (zero double compression)
		ZipFile(archive.toFile()).use { zip ->
			val entries = zip.entries().toList()
			assertTrue(entries.isNotEmpty())
			for (e in entries) {
				assertEquals(ZipEntry.STORED, e.method, "Expected STORED entry for ${e.name}")
			}
		}

		// Detect format as v3
		val detected = assertNotNull(ProjectFormatDetector.detect(archive))
		assertEquals(3, detected.containerVersion)
		assertFalse(detected.isLegacy)

		// Lazy open loads ONLY HEAD, not historical revisions
		ProjectRepository().open(archive).use { opened ->
			assertEquals(3, opened.formatVersion)
			assertEquals(10, opened.history.selections().size)
			val loadedBefore = opened.history.selections().count { it.isLoaded }
			assertEquals(1, loadedBefore, "Lazy v3 open must decode only HEAD, not all 10 revisions")

			// On-demand read of historical revisions matches original revisions bit-for-bit
			for ((expected, actual) in project.tree.selections().zip(opened.history.selections())) {
				assertEquals(expected.node.id, actual.node.id)
				assertEquals(expected.node.revisionId, WorkspaceRevisions.of(actual.snapshot))
			}
		}
	}

	@Test
	fun merkleTreeSplitsRigSubNodesAndDiffSkipsUnchangedSubtrees() {
		val store = InMemoryV3ObjectStore()
		val targets = listOf(ModifierTarget("mesh", "body"))
		val stack1 = RigModifierStack().add("physics", 1, targets, id = "phys-1").add("swing", 1, targets, id = "swing-1")
		val stack2 = stack1.update("swing-1") { it.copy(enabled = false) }

		fun snap(stack: RigModifierStack, physicsCount: Int) = buildJsonObject {
			put("version", 1)
			put("canvasWidth", 512)
			put("canvasHeight", 512)
			putJsonArray("groups") {}
			putJsonArray("layers") {}
			putJsonObject("settings") { put("preset", "modern") }
			putJsonObject("rigEdits") {
				put("importedCmo3", "base64-cmo3-payload-".repeat(200))
				put("modifierStack", stack.toJson())
				putJsonArray("physics") {
					repeat(physicsCount) { i -> add(buildJsonObject { put("id", "p$i") }) }
				}
				putJsonArray("warps") { add(buildJsonObject { put("id", "w1") }) }
				putJsonArray("swings") { add(buildJsonObject { put("id", "s1") }) }
				putJsonArray("hitAreas") { add(buildJsonObject { put("id", "h1") }) }
				putJsonArray("keyformSets") {
					add(buildJsonObject {
						putJsonArray("positionDeltas") { repeat(32) { add(JsonPrimitive(it * 0.25f)) } }
					})
				}
				putJsonArray("authoringJournal") {
					repeat(5) { i -> add(buildJsonObject { put("op", "edit"); put("i", i) }) }
				}
			}
		}

		val s1 = snap(stack1, 1)
		val s2 = snap(stack2, 1)
		val s3 = snap(stack2, 2)

		val w1 = MerkleTreeV3.writeSnapshot(s1, store, commitOrder = 0)
		val countAfter1 = store.size()
		val w2 = MerkleTreeV3.writeSnapshot(s2, store, commitOrder = 1)
		val addedForModifierToggle = store.size() - countAfter1
		val w3 = MerkleTreeV3.writeSnapshot(s3, store, commitOrder = 2)

		// Round-trip lossless
		assertEquals(s1, MerkleTreeV3.readSnapshot(w1.rootTreeHash, store))
		assertEquals(s2, MerkleTreeV3.readSnapshot(w2.rootTreeHash, store))
		assertEquals(s3, MerkleTreeV3.readSnapshot(w3.rootTreeHash, store))

		// Toggling 1 modifier only creates ~4 tiny objects (instance blob, modifierStack tree, rig tree, root tree)
		assertTrue(addedForModifierToggle <= 4, "Expected <= 4 new objects when toggling 1 modifier, got $addedForModifierToggle")

		// Merkle diff between s1 and s2 reports ONLY the modified modifier instance
		val diff12 = MerkleTreeV3.diffTrees(w1.rootTreeHash, w2.rootTreeHash, store)
		assertEquals(listOf("rig/modifierStack/instance/swing-1"), diff12.modifiedPaths)
		assertTrue(diff12.unchangedSubtreeCount >= 10, "Expected unchanged subtrees skipped: ${diff12.unchangedSubtreeCount}")

		// Merkle diff between s2 and s3 reports ONLY rig/physics
		val diff23 = MerkleTreeV3.diffTrees(w2.rootTreeHash, w3.rootTreeHash, store)
		assertEquals(listOf("rig/physics"), diff23.modifiedPaths)
	}

	@Test
	fun chunkedJournalEliminatesQuadraticGrowthAndPreservesOverrideOrder() {
		val store = InMemoryV3ObjectStore()
		fun makeJournal(count: Int): JsonArray = buildJsonArray {
			for (i in 0 until count) {
				if (i == 10 || i == 70) {
					add(buildJsonObject {
						put("op", "generated_override")
						put("indexTag", i)
						putJsonArray("values") { repeat(16) { add(JsonPrimitive(it * 0.5f)) } }
					})
				} else {
					add(buildJsonObject { put("op", "mesh_edit"); put("seq", i) })
				}
			}
		}

		val snap130 = buildJsonObject {
			put("version", 1)
			putJsonObject("rigEdits") { put("authoringJournal", makeJournal(130)) }
		}
		val snap131 = buildJsonObject {
			put("version", 1)
			putJsonObject("rigEdits") { put("authoringJournal", makeJournal(131)) }
		}

		val w130 = MerkleTreeV3.writeSnapshot(snap130, store, commitOrder = 0)
		val objectsAfter130 = store.size()
		val w131 = MerkleTreeV3.writeSnapshot(snap131, store, commitOrder = 1)
		val newObjectsForAppend = store.size() - objectsAfter130

		// 130 entries = 2 generated_override + 128 authored = 2 full 64-entry chunks.
		// Appending 1 entry (129 authored) creates ONLY 1 new tail chunk + journal tree + rig tree + root tree = 4 objects!
		assertEquals(4, newObjectsForAppend, "Appending 1 journal entry should reuse all prior 64-entry chunks")
		assertTrue(ProjectCapabilities.JOURNAL_CHUNKED_V1 in w131.usedCapabilities)

		// Lossless round-trip with exact generated_override positions preserved
		assertEquals(snap130, MerkleTreeV3.readSnapshot(w130.rootTreeHash, store))
		assertEquals(snap131, MerkleTreeV3.readSnapshot(w131.rootTreeHash, store))
	}

	@Test
	fun versionGovernanceStrictlyRejectsUnknownRequiredCapabilitiesAndIgnoresUnknownOptional() {
		val baseManifest = ProjectManifestV3(
			projectId = "gov-test",
			requiredCapabilities = setOf(ProjectCapabilities.PACK_ZSTD_V1, ProjectCapabilities.TREE_RIG_SPLIT_V1),
			optionalCapabilities = setOf(ProjectCapabilities.INDEX_HISTORY_V1, "future.preview-accel.v99"),
			schemaRegistry = mapOf(ProjectSchemaRegistry.DOCUMENT to 1, ProjectSchemaRegistry.RIG_MODIFIERS to 1),
		)
		// Unknown optional capability is safely ignored
		ProjectVersionGovernance.validate(baseManifest)

		// Unknown required capability is strictly rejected
		val unknownReq = baseManifest.copy(requiredCapabilities = baseManifest.requiredCapabilities + "rig.quantum-cloth.v2")
		val exCap = assertFailsWith<UnsupportedProjectFormatException> {
			ProjectVersionGovernance.validate(unknownReq)
		}
		assertEquals(setOf("rig.quantum-cloth.v2"), exCap.missingCapabilities)

		// Newer minReaderVersion is strictly rejected
		val newerReader = baseManifest.copy(containerVersion = 4, minReaderVersion = 4)
		assertFailsWith<UnsupportedProjectFormatException> {
			ProjectVersionGovernance.validate(newerReader)
		}

		// Newer subtree schema in schemaRegistry is strictly rejected
		val newerSchema = baseManifest.copy(schemaRegistry = mapOf(ProjectSchemaRegistry.RIG_MODIFIERS to 99))
		val exSchema = assertFailsWith<UnsupportedProjectFormatException> {
			ProjectVersionGovernance.validate(newerSchema)
		}
		assertEquals(mapOf(ProjectSchemaRegistry.RIG_MODIFIERS to 99), exSchema.unsupportedSchemas)
	}

	@Test
	fun incrementalSaveReusesPacksAndAutoRepacksAboveThreshold() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("inc"), layers = 2, size = 8, revisions = 2)
		val archive = temp.resolve("inc.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture().copy(persistFullHistory = true), archive)
		assertEquals(1, repo.inspectStats(archive)!!.packCount)

		// Open v3, commit & save incrementally — packs should grow 1 -> 2 -> ... -> 8 -> auto-repack to 1 on step 8!
		repo.open(archive).use { opened ->
			var sawMultiplePacks = false
			for (step in 1..8) {
				val head = opened.history.head()
				val nextDoc = head.snapshot.copy(
					settings = buildJsonObject { put("step", step) }
				)
				val rev = WorkspaceRevisions.of(nextDoc)
				opened.history.commit(head.node.id, nextDoc, rev, rev, "Step $step", "user")
				repo.save(
					ProjectSaveCapture(
						opened.projectId,
						opened.history.state(),
						opened.presentation,
						opened.source,
						opened.store,
						persistFullHistory = true,
					),
					archive,
					refs = ProjectRefsState(
						headNodeId = opened.history.head().node.id,
						currentBranch = "main",
						branches = mapOf("main" to opened.history.head().node.id),
						tags = mapOf("v1" to opened.history.nodes().first().id),
					),
				)
				val stats = repo.inspectStats(archive)!!
				if (stats.packCount >= 2) sawMultiplePacks = true
				assertTrue(stats.packCount <= ProjectFormatV3.AUTO_REPACK_MAX_PACKS, "Pack count exceeded threshold: ${stats.packCount}")
			}
			assertTrue(sawMultiplePacks, "Expected incremental saves to append delta packs before auto-repack")
			// On step 8 (projected 9 > 8), auto-repack consolidated back to 1 pack!
			val finalStats = repo.inspectStats(archive)!!
			assertEquals(1, finalStats.packCount)
			assertEquals(1, finalStats.branchCount)
			assertEquals(1, finalStats.tagCount)
		}

		// Reopen and verify refs, diffNodes, gc, and saveShallow
		repo.open(archive).use { reopened ->
			assertEquals(10, reopened.history.nodes().size)
			assertEquals("main", reopened.refs.currentBranch)
			assertEquals(reopened.history.head().node.id, reopened.refs.branches["main"])
			assertEquals(reopened.history.nodes().first().id, reopened.refs.tags["v1"])

			val diff = reopened.diffNodes(reopened.history.nodes().first().id, reopened.history.head().node.id)
			assertNotNull(diff)
			assertTrue("settings" in diff.modifiedPaths || "settings" in diff.addedPaths)

			// Shallow save keeping only HEAD
			val shallowFile = temp.resolve("shallow.psd2live")
			repo.saveShallow(
				ProjectSaveCapture(reopened.projectId, reopened.history.state(), reopened.presentation, reopened.source, reopened.store),
				shallowFile,
			)
			repo.open(shallowFile).use { shallow ->
				assertEquals(1, shallow.history.nodes().size)
				assertEquals(reopened.history.head().node.revisionId, WorkspaceRevisions.of(shallow.history.head().snapshot))
			}
		}

		// GC pruning all intermediate nodes except root & head
		val allIds = repo.open(archive).use { it.history.nodes().map { n -> n.id } }
		val gcResult = repo.gc(archive, setOf(allIds.first(), allIds.last()))
		assertTrue(gcResult.removedObjects > 0, "Expected GC to remove unreachable objects")
		repo.open(archive).use { afterGc ->
			assertEquals(2, afterGc.history.nodes().size)
		}
	}

	@Test
	fun crashSafeWalRecoversHeadAndIgnoresCorruptTrailingLine() {
		val project = SyntheticProject(temp.resolve("wal"), layers = 1, size = 8, revisions = 3)
		val projectDir = project.store.projectRoot(SyntheticProject.PROJECT)
		val expectedHead = project.tree.head().node.id

		// Simulate crash: corrupt HEAD.json to point to root, and append a truncated line to refs/WAL
		val rootId = project.tree.nodes().first().id
		Files.writeString(
			projectDir.resolve("HEAD.json"),
			"""{"version":1,"headNodeId":"$rootId","nodeOrder":["$rootId"]}""",
		)
		Files.writeString(
			projectDir.resolve(ProjectWal.RELATIVE_PATH),
			"999999|{\"truncated\":true\n",
			StandardOpenOption.APPEND,
		)

		val freshStore = WorkspaceStore(project.store.root)
		assertTrue(freshStore.recoverFromWal(SyntheticProject.PROJECT))
		val recoveredTree = assertNotNull(freshStore.loadHistory(SyntheticProject.PROJECT))
		assertEquals(expectedHead, recoveredTree.head().node.id)
		assertNotEquals(rootId, recoveredTree.head().node.id)
	}

	@Test
	fun walRecoveryHandlesTruncatedMultiByteUtf8TrailingLine() {
		val project = SyntheticProject(temp.resolve("wal-utf8"), layers = 1, size = 8, revisions = 2)
		val projectDir = project.store.projectRoot(SyntheticProject.PROJECT)
		val headNode = project.tree.head().node
		// Append a valid CJK summary record followed by a half-written 3-byte UTF-8 character (0xE4, 0xB8)
		ProjectWal.append(
			projectDir,
			ProjectWal.WalRecord(
				headNodeId = headNode.id,
				nodeId = headNode.id,
				parentId = headNode.parentId,
				revisionId = headNode.revisionId,
				snapshotHash = headNode.snapshotHash,
				summary = "中文コミットテスト",
				actor = "user",
				taskId = null,
				createdAt = headNode.createdAt.toString(),
			),
		)
		val walPath = projectDir.resolve(ProjectWal.RELATIVE_PATH)
		val truncatedBytes = "12345|{\"summary\":\"".encodeToByteArray() + byteArrayOf(0xE4.toByte(), 0xB8.toByte())
		Files.write(walPath, truncatedBytes, StandardOpenOption.APPEND)

		val validRecords = ProjectWal.readValidRecords(projectDir)
		assertTrue(validRecords.isNotEmpty(), "Valid WAL records before truncated UTF-8 line must be recovered")
		assertEquals("中文コミットテスト", validRecords.last().summary)
	}

	@Test
	fun modifierStackBinaryFloatRecordsBinaryFloatCapability() {
		val store = InMemoryV3ObjectStore()
		val snap = buildJsonObject {
			put("version", 1)
			putJsonObject("rigEdits") {
				putJsonObject("modifierStack") {
					put("schema", 1)
					putJsonArray("instances") {
						add(buildJsonObject {
							put("id", "mesh-mod-1")
							putJsonArray("weights") { repeat(16) { add(JsonPrimitive(it * 0.125f)) } }
						})
					}
				}
			}
		}
		val written = MerkleTreeV3.writeSnapshot(snap, store, commitOrder = 0)
		assertTrue(
			ProjectCapabilities.BINARY_FLOAT_V1 in written.usedCapabilities,
			"BINARY_FLOAT_V1 must be recorded when a modifierStack instance uses binary float encoding",
		)
		assertEquals(snap, MerkleTreeV3.readSnapshot(written.rootTreeHash, store))
	}

	@Test
	fun v3LazyOpenDoesNotExtractPackfilesOrRastersToDisk() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("no-extract"), layers = 3, size = 16, revisions = 5)
		val archive = temp.resolve("no-extract.psd2live")
		ProjectRepository(writeHeadCache = false).save(project.capture().copy(persistFullHistory = true), archive)

		ProjectRepository().open(archive).use { opened ->
			val extractedRoot = opened.store.root.parent
			val extractedFiles = Files.walk(extractedRoot).use { paths ->
				paths.filter(Files::isRegularFile).map { extractedRoot.relativize(it).toString().replace('\\', '/') }.toList()
			}
			assertTrue(extractedFiles.none { it.endsWith(".p2lp") || it.endsWith(".p2li") }, "Packfiles must never be extracted on lazy open: $extractedFiles")
			assertTrue(extractedFiles.none { it.contains("/blobs/") && it.endsWith(".png") }, "Raster PNGs must never be extracted on lazy open: $extractedFiles")
			assertEquals(1, opened.history.selections().count { it.isLoaded }, "Only HEAD must be decoded on lazy open")
		}
	}

	@Test
	fun attachingReplacementV3SessionKeepsRigObjectsReadable() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("attach-rigs"), layers = 1, size = 8, revisions = 2)
		val original = temp.resolve("attach-source.psd2live")
		ProjectRepository(writeHeadCache = false).save(project.capture(), original)

		val manifest = ZipFile(original.toFile()).use { zip ->
			val entry = requireNotNull(zip.getEntry(ProjectArchive.MANIFEST))
			ProjectManifestV3.fromJson(
				Json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
			)
		}
		val entries = ArrayList<ProjectFormatV3.ArchiveSourceEntry>()
		ZipFile(original.toFile()).use { zip ->
			for (entry in zip.entries()) {
				if (entry.name == ProjectArchive.MANIFEST) continue
				entries += ProjectFormatV3.ArchiveSourceEntry.Bytes(entry.name, zip.getInputStream(entry).use { it.readBytes() })
			}
		}
		val rigBytes = ByteArray(64) { (it * 37 + 11).toByte() }
		val rigHash = PackFileV3.sha256Hex(rigBytes)
		entries += ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV2.RIG_OBJECTS}/$rigHash.bin", rigBytes)
		val archive = temp.resolve("with-rig.psd2live")
		ProjectFormatV3.writeStoredArchive(
			target = archive,
			projectId = manifest.projectId,
			entries = entries,
			requiredCapabilities = manifest.requiredCapabilities,
			optionalCapabilities = manifest.optionalCapabilities,
			schemaRegistry = manifest.schemaRegistry,
			pluginReferences = manifest.pluginReferences,
		)

		val store = WorkspaceStore(temp.resolve("attach-store"))
		val first = V3ArchiveSession.open(archive)
		store.attachV3Session(first)
		assertContentEquals(rigBytes, RigObjects.get(rigHash))

		// Replacing the open session (as a save-over-open or repack does) must transfer the lazy rig objects source.
		val second = V3ArchiveSession.open(archive)
		store.attachV3Session(second)
		assertTrue(first.isClosed)
		assertContentEquals(rigBytes, RigObjects.get(rigHash))

		// Objects persisted to the working store's rig folder stay readable after the archive closes.
		val workingObjects = store.projectRoot(manifest.projectId).resolve(ProjectFormatV2.WORKING_RIG_OBJECTS)
		Files.createDirectories(workingObjects)
		Files.write(workingObjects.resolve("$rigHash.bin"), rigBytes)
		store.closeV3Session()
		assertContentEquals(rigBytes, RigObjects.get(rigHash))
	}

	@Test
	fun appendOnlyIncrementalSavePreservesPrefixBytesAndUnchangedOffsets() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("append-only"), layers = 3, size = 16, revisions = 2)
		val archive = temp.resolve("append-only.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture().copy(persistFullHistory = true), archive)

		val prefixBefore = Files.readAllBytes(archive)
		val offsetsBefore = java.nio.channels.FileChannel.open(archive, StandardOpenOption.READ).use { ch ->
			val idx = ZipStoredEntryLocator.buildIndex(ch)
			idx.entryNames.associateWith { idx.meta(it)!! }
		}
		val originalSourceMeta = assertNotNull(offsetsBefore["source/original.psd"])
		val initialPackEntry = offsetsBefore.keys.first { it.startsWith(ProjectFormatV3.OBJECTS_PACK_PREFIX) && it.endsWith(".p2lp") }
		val initialPackMeta = assertNotNull(offsetsBefore[initialPackEntry])

		// Open, commit one new revision, and save back to the same archive (triggers Append-Only ZIP path).
		repo.open(archive).use { opened ->
			val head = opened.history.head()
			val nextDoc = head.snapshot.copy(settings = buildJsonObject { put("appendStep", 1) })
			val rev = WorkspaceRevisions.of(nextDoc)
			opened.history.commit(head.node.id, nextDoc, rev, rev, "Append step 1", "user")
			repo.save(
				ProjectSaveCapture(
					opened.projectId,
					opened.history.state(),
					opened.presentation,
					opened.source,
					opened.store,
					persistFullHistory = true,
				),
				archive,
			)
		}

		// No crash journal left behind.
		assertFalse(Files.exists(ProjectFormatV3.appendJournalPath(archive)))

		// File grew strictly by appending after previous EOF; all previous bytes are untouched bit-for-bit.
		val bytesAfter = Files.readAllBytes(archive)
		assertTrue(bytesAfter.size > prefixBefore.size, "Expected append-only save to grow archive past previous EOF")
		assertContentEquals(prefixBefore, bytesAfter.copyOfRange(0, prefixBefore.size))

		// Reused entries keep their exact original local header offsets in the new Central Directory.
		val offsetsAfter = java.nio.channels.FileChannel.open(archive, StandardOpenOption.READ).use { ch ->
			val idx = ZipStoredEntryLocator.buildIndex(ch)
			idx.entryNames.associateWith { idx.meta(it)!! }
		}
		assertEquals(originalSourceMeta, offsetsAfter["source/original.psd"])
		assertEquals(initialPackMeta, offsetsAfter[initialPackEntry])

		// Standard ZipFile reads the appended archive cleanly with all entries STORED.
		ZipFile(archive.toFile()).use { zip ->
			for (e in zip.entries()) {
				assertEquals(ZipEntry.STORED, e.method, "Expected STORED entry for ${e.name}")
			}
		}

		// Reopen decodes all 3 revisions cleanly.
		repo.open(archive).use { reopened ->
			assertEquals(3, reopened.history.nodes().size)
			assertEquals(1, reopened.history.head().snapshot.settings["appendStep"]?.toString()?.toInt())
		}
	}

	@Test
	fun crashRecoveryTruncatesInterruptedAppendUsingJournal() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("recover-journal"), layers = 2, size = 8, revisions = 2)
		val archive = temp.resolve("recover-journal.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture(), archive)

		val committedBytes = Files.readAllBytes(archive)
		val tailLen = minOf(committedBytes.size, 64)
		val tailCrc = java.util.zip.CRC32().apply {
			update(committedBytes, committedBytes.size - tailLen, tailLen)
		}.value

		// Simulate power loss mid-append: journal exists + 4 KiB of half-written trailing garbage.
		val journalPath = ProjectFormatV3.appendJournalPath(archive)
		Files.writeString(
			journalPath,
			buildJsonObject {
				put("version", 1)
				put("prevSize", committedBytes.size.toLong())
				put("tailLen", tailLen)
				put("prevTailCrc", tailCrc)
			}.toString(),
		)
		val partialGarbage = ByteArray(4096) { (it * 13 + 7).toByte() }
		Files.write(archive, partialGarbage, StandardOpenOption.APPEND)

		// Opening recovers automatically, truncates back to committedSize, and removes the journal.
		repo.open(archive).use { reopened ->
			assertEquals(2, reopened.history.nodes().size)
		}
		assertFalse(Files.exists(journalPath))
		assertContentEquals(committedBytes, Files.readAllBytes(archive))
	}

	@Test
	fun crashRecoveryTruncatesTrailingGarbageWithoutJournalSidecar() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("recover-tail"), layers = 2, size = 8, revisions = 2)
		val archive = temp.resolve("recover-tail.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture(), archive)

		val committedBytes = Files.readAllBytes(archive)
		// Append 128 KiB (> 64 KiB ZIP EOCD comment window) without any journal sidecar.
		val garbage = ByteArray(128 * 1024) { (it * 29 + 3).toByte() }
		Files.write(archive, garbage, StandardOpenOption.APPEND)
		assertFailsWith<Exception> { ZipFile(archive.toFile()).use { } }

		// ProjectRepository.open detects the broken EOCD, scans back to the last valid PSD2Live EOCD, and recovers.
		repo.open(archive).use { reopened ->
			assertEquals(2, reopened.history.nodes().size)
		}
		assertContentEquals(committedBytes, Files.readAllBytes(archive))
	}

	@Test
	fun appendInPlaceTriggersCompactionWhenDeadSpaceExceedsThreshold() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("compact-dead"), layers = 2, size = 8, revisions = 2)
		val archive = temp.resolve("compact-dead.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture(), archive)

		V3ArchiveSession.open(archive).use { session ->
			// Passing a single small entry means almost the entire existing archive would become dead space.
			val tinyEntries = listOf(ProjectFormatV3.ArchiveSourceEntry.Bytes("workspace.json", "{}".encodeToByteArray()))
			assertFalse(
				ProjectFormatV3.canAppendInPlace(
					existingSession = session,
					entries = tinyEntries,
					maxDeadRatio = 0.20,
					minDeadBytes = 1024L,
				),
				"Expected dead space ratio check to reject append-only and trigger clean compaction",
			)
		}
	}

	@Test
	fun concurrentInspectStatsDuringAppendNeverTruncatesArchive() = runBlocking<Unit> {
		val project = SyntheticProject(temp.resolve("concurrent-inspect"), layers = 2, size = 16, revisions = 2)
		val archive = temp.resolve("concurrent-inspect.psd2live")
		val repo = ProjectRepository(writeHeadCache = false)
		repo.save(project.capture().copy(persistFullHistory = true), archive)

		val stop = java.util.concurrent.atomic.AtomicBoolean(false)
		val inspectSuccesses = java.util.concurrent.atomic.AtomicInteger(0)
		val reader = Thread {
			while (!stop.get()) {
				val stats = ProjectFormatV3.inspectStats(archive)
				if (stats != null) inspectSuccesses.incrementAndGet()
			}
		}.apply { isDaemon = true; start() }

		try {
			repo.open(archive).use { opened ->
				repeat(8) { step ->
					val head = opened.history.head()
					val nextDoc = head.snapshot.copy(
						settings = buildJsonObject {
							head.snapshot.settings.forEach { (k, v) -> put(k, v) }
							put("concurrent_step", step)
						},
					)
					val rev = WorkspaceRevisions.of(nextDoc)
					opened.history.commit(head.node.id, nextDoc, rev, rev, "step-$step", "test")
					repo.save(
						ProjectSaveCapture(
							opened.projectId,
							opened.history.state(),
							opened.presentation,
							opened.source,
							opened.store,
							persistFullHistory = true,
						),
						archive,
					)
				}
			}
		} finally {
			stop.set(true)
			reader.join(5_000L)
		}

		assertTrue(inspectSuccesses.get() > 0, "Expected concurrent inspectStats calls to observe valid archive stats")
		repo.open(archive).use { reopened ->
			assertEquals(10, reopened.history.nodes().size)
		}
	}
}
