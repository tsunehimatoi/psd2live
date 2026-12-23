package io.github.psd2live.project

import io.github.psd2live.history.WorkspaceHistoryNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.zip.ZipFile

/**
 * Streaming, low-memory lossless migrator from ALL legacy `.psd2live` formats to Project Format v3:
 * - v1 (`manifest.version == 1`: inline/chunked journal, inline/external bakes, CMO3 payloads, `workspace/<id>/` layout)
 * - v2 (`manifest.version == 2`: ALL `REVISION_SCHEMA` 1..4 and `NODE_SCHEMA` 1..8)
 *
 * Pipeline:
 * 1. Detect format and validate legacy archive.
 * 2. Stream revisions in topological order (decoding 1 revision at a time into MerkleTreeV3 + PackFileV3).
 * 3. Write temporary v3 archive (outer ZIP STORED + Zstd Seekable packfile).
 * 4. Verify SHA-256 inventory + reopen v3 + verify HEAD (and root/sampled) snapshot logical equivalence.
 * 5. Atomically commit:
 *    - `keepBackup = true` (default): preserves original as `<stem>.v{1,2}.psd2live` once, then replaces target.
 *    - `keepBackup = false`: replaces target ONLY after full verification succeeds.
 *    - On failure/cancellation: temporary file is deleted and original file is 100% untouched.
 */
internal object LegacyProjectMigrator {
	private val json = Json { ignoreUnknownKeys = true }
	private val HASH = Regex("[0-9a-f]{64}")

	fun migrate(
		source: Path,
		options: LegacyMigrationOptions = LegacyMigrationOptions(),
		progress: (Double) -> Unit = {},
		checkCancelled: () -> Unit = {},
	): LegacyMigrationResult {
		val target = source.toAbsolutePath().normalize()
		require(Files.isRegularFile(target)) { "Legacy project file does not exist: $target" }
		val oldSize = Files.size(target)
		val detected = ProjectFormatDetector.detect(target)
			?: throw IllegalArgumentException("Not a readable PSD2Live project archive: $target")
		if (detected.containerVersion == ProjectFormatV3.VERSION) {
			val (headId, count) = V3ArchiveSession.open(target).use { it.refs.headNodeId to it.commits.size }
			return LegacyMigrationResult(
				sourceVersion = ProjectFormatV3.VERSION,
				targetFile = target,
				backupFile = null,
				headNodeId = headId,
				migratedRevisionCount = count,
				oldSizeBytes = oldSize,
				newSizeBytes = oldSize,
			)
		}
		require(detected.containerVersion in setOf(1, ProjectFormatV2.VERSION)) {
			"Unsupported legacy project version: ${detected.containerVersion}"
		}

		val tempV3 = Files.createTempFile(target.parent, ".psd2live-migrate-v3-", ".tmp")
		var headSnapshotForVerify: JsonObject? = null
		var rootSnapshotForVerify: JsonObject? = null
		var headNodeId = ""
		var rootNodeId = ""
		var expectedCommits: List<ProjectFormatV3.CommitRecord> = emptyList()

		try {
			ZipFile(target.toFile()).use { zip ->
				checkCancelled()
				val manifestEntry = requireNotNull(zip.getEntry(ProjectArchive.MANIFEST)) { "Missing manifest.json" }
				val manifest = json.parseToJsonElement(zip.getInputStream(manifestEntry).use { it.readBytes().decodeToString() }).jsonObject
				val projectId = manifest.getValue("projectId").jsonPrimitive.content
				val version = manifest.getValue("version").jsonPrimitive.int

				val v3Store = InMemoryV3ObjectStore()
				val allCapabilities = LinkedHashSet<String>()
				val allSchemas = LinkedHashMap<String, Int>()
				val allPluginRefs = LinkedHashSet<JsonObject>()
				val treeBySnapshotHash = LinkedHashMap<String, String>()
				val entries = ArrayList<ProjectFormatV3.ArchiveSourceEntry>()

				val (nodes, nodeOrder, loadedHeadId) = when (version) {
					1 -> readV1HistoryMeta(zip, projectId)
					ProjectFormatV2.VERSION -> readV2HistoryMeta(zip)
					else -> throw IllegalArgumentException("Unsupported legacy version: $version")
				}
				headNodeId = loadedHeadId
				rootNodeId = nodes.firstOrNull { it.parentId == null }?.id ?: nodes.first().id
				val topoNodes = topologicalOrder(nodes)
				val totalSteps = topoNodes.size.coerceAtLeast(1).toDouble()

				when (version) {
					1 -> {
						val prefix = "workspace/$projectId/"
						val chunkCache = HashMap<String, java.lang.ref.SoftReference<List<JsonObject>>>()
						val payloadCache = HashMap<String, java.lang.ref.SoftReference<String>>()
						val bakeCache = HashMap<String, java.lang.ref.SoftReference<JsonObject>>()
						val headHash = nodes.first { it.id == headNodeId }.snapshotHash
						val rootHash = nodes.first { it.id == rootNodeId }.snapshotHash

						topoNodes.forEachIndexed { idx, node ->
							checkCancelled()
							if (node.snapshotHash !in treeBySnapshotHash) {
								val key = WorkspaceStore.snapshotKey(node.snapshotHash)
								val expanded = readV1Snapshot(zip, prefix, key, chunkCache, payloadCache, bakeCache)
								val written = MerkleTreeV3.writeSnapshot(expanded, v3Store, commitOrder = idx)
								treeBySnapshotHash[node.snapshotHash] = written.rootTreeHash
								allCapabilities.addAll(written.usedCapabilities)
								allSchemas.putAll(written.usedSchemas)
								allPluginRefs.addAll(written.pluginReferences)
								if (node.snapshotHash == headHash) headSnapshotForVerify = expanded
								if (node.snapshotHash == rootHash) rootSnapshotForVerify = expanded
							}
							progress(0.55 * (idx + 1) / totalSteps)
						}
						collectV1AssetEntries(zip, projectId, entries)
					}
					ProjectFormatV2.VERSION -> {
						val revEntries = HashMap<String, JsonObject>()
						val remaining = HashMap<String, Int>()
						val uniqueKeys = topoNodes.map { WorkspaceStore.snapshotKey(it.snapshotHash) }.distinct()
						for (key in uniqueKeys) {
							val revEntry = requireNotNull(zip.getEntry("history/revisions/$key.json")) {
								"Missing v2 revision index: $key"
							}
							val revJson = json.parseToJsonElement(zip.getInputStream(revEntry).use { it.readBytes().decodeToString() }).jsonObject
							revEntries[key] = revJson
							for (cacheKey in ProjectFormatV2.cacheKeysOf(revJson)) {
								remaining[cacheKey] = (remaining[cacheKey] ?: 0) + 1
							}
						}
						val softCache = ProjectFormatV2.SoftNodeCache(remaining)
						val headHash = nodes.first { it.id == headNodeId }.snapshotHash
						val rootHash = nodes.first { it.id == rootNodeId }.snapshotHash

						topoNodes.forEachIndexed { idx, node ->
							checkCancelled()
							if (node.snapshotHash !in treeBySnapshotHash) {
								val key = WorkspaceStore.snapshotKey(node.snapshotHash)
								val revIndex = revEntries.getValue(key)
								val keysToRelease = ProjectFormatV2.cacheKeysOf(revIndex)
								try {
									val snapshot = joinV2FromZip(zip, revIndex, softCache)
									val written = MerkleTreeV3.writeSnapshot(snapshot, v3Store, commitOrder = idx)
									treeBySnapshotHash[node.snapshotHash] = written.rootTreeHash
									allCapabilities.addAll(written.usedCapabilities)
									allSchemas.putAll(written.usedSchemas)
									allPluginRefs.addAll(written.pluginReferences)
									if (node.snapshotHash == headHash) headSnapshotForVerify = snapshot
									if (node.snapshotHash == rootHash) rootSnapshotForVerify = snapshot
								} finally {
									softCache.release(keysToRelease)
								}
							}
							progress(0.55 * (idx + 1) / totalSteps)
						}
						collectV2AssetEntries(zip, entries)
					}
				}

				checkCancelled()
				// Build commit records in original node order
				val byId = nodes.associateBy { it.id }
				val orderedIds = if (nodeOrder.isNotEmpty() && nodeOrder.size == nodes.size) nodeOrder else nodes.map { it.id }
				expectedCommits = orderedIds.map { id ->
					val n = byId.getValue(id)
					ProjectFormatV3.CommitRecord.fromNode(n, treeBySnapshotHash.getValue(n.snapshotHash))
				}

				// Pack all v3 objects into a single high-compression Seekable Zstd packfile, then release uncompressed store from RAM.
				val packed = PackFileV3Writer.write(
					v3Store.allInputs(),
					compressionLevel = ZstdFrameCodec.LEVEL_REPACK,
					frameTargetBytes = PackFileV3.REPACK_FRAME_TARGET_BYTES,
				)
				v3Store.clear()
				if (packed.usesZstd) allCapabilities.add(ProjectCapabilities.PACK_ZSTD_V1)
				if (packed.usesDeflate) allCapabilities.add(ProjectCapabilities.PACK_DEFLATE_V1)

				val seenEntryNames = HashSet<String>(entries.size + 16)
				val dedupedEntries = ArrayList<ProjectFormatV3.ArchiveSourceEntry>(entries.size + 16)
				fun addEntry(entry: ProjectFormatV3.ArchiveSourceEntry) {
					if (seenEntryNames.add(entry.name)) dedupedEntries += entry
				}
				entries.forEach(::addEntry)
				addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${packed.packId}.p2lp", packed.packBytes))
				addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${packed.packId}.p2li", packed.indexBytes))
				addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes(ProjectFormatV3.HISTORY_INDEX, ProjectFormatV3.encodeHistoryIndex(expectedCommits)))
				ProjectFormatV3.encodeRefsEntries(ProjectRefsState(headNodeId = headNodeId), orderedIds).forEach(::addEntry)
				addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes(
					"README.txt",
					"PSD2Live project v3. Unencrypted STORED ZIP container with Seekable Zstd packfiles (objects/pack/), fine-grained Merkle Tree snapshots, and 3-layer version governance in manifest.json.\n".encodeToByteArray(),
				))

				val optionalCaps = LinkedHashSet<String>().apply {
					add(ProjectCapabilities.INDEX_HISTORY_V1)
					if (dedupedEntries.any { it.name.startsWith("${ProjectHeadCache.FOLDER}/") }) add(ProjectCapabilities.CACHE_HEAD_V1)
				}

				checkCancelled()
				ProjectFormatV3.writeStoredArchive(
					target = tempV3,
					projectId = projectId,
					entries = dedupedEntries,
					requiredCapabilities = allCapabilities,
					optionalCapabilities = optionalCaps,
					schemaRegistry = allSchemas,
					pluginReferences = allPluginRefs,
					verify = false, // verifyMigratedArchive performs full SHA-256 + logical equivalence check right below
					progress = { p -> progress(0.55 + 0.30 * p) },
				)
			}

			// Step 4: Verify temporary v3 archive SHA-256 + HEAD & root logical equivalence!
			checkCancelled()
			verifyMigratedArchive(
				tempV3 = tempV3,
				expectedHeadNodeId = headNodeId,
				expectedRootNodeId = rootNodeId,
				expectedCommits = expectedCommits,
				expectedHeadSnapshot = requireNotNull(headSnapshotForVerify) { "HEAD snapshot missing during migration" },
				expectedRootSnapshot = rootSnapshotForVerify,
			)
			progress(0.95)

			// Step 5: Atomic commit (backup if requested, then atomic replace)
			checkCancelled()
			val backupFile = if (options.keepBackup) createLegacyBackup(target, detected.containerVersion) else null
			ProjectFormatV3.atomicMoveWithRetry(tempV3, target)
			progress(1.0)

			return LegacyMigrationResult(
				sourceVersion = detected.containerVersion,
				targetFile = target,
				backupFile = backupFile,
				headNodeId = headNodeId,
				migratedRevisionCount = expectedCommits.size,
				oldSizeBytes = oldSize,
				newSizeBytes = Files.size(target),
			)
		} finally {
			Files.deleteIfExists(tempV3)
		}
	}

	private fun createLegacyBackup(target: Path, legacyVersion: Int): Path {
		val name = target.fileName.toString()
		val stem = if (name.endsWith(".psd2live", ignoreCase = true)) name.dropLast(".psd2live".length) else name
		val backup = target.resolveSibling("$stem.v$legacyVersion.psd2live")
		if (!Files.exists(backup)) {
			val tempBackup = Files.createTempFile(target.parent, ".psd2live-backup-", ".tmp")
			try {
				ProjectArchive.copyKeepingTime(target, tempBackup, StandardCopyOption.REPLACE_EXISTING)
				ProjectFormatV3.atomicMoveWithRetry(tempBackup, backup)
			} finally {
				Files.deleteIfExists(tempBackup)
			}
		}
		return backup
	}

	private fun verifyMigratedArchive(
		tempV3: Path,
		expectedHeadNodeId: String,
		expectedRootNodeId: String,
		expectedCommits: List<ProjectFormatV3.CommitRecord>,
		expectedHeadSnapshot: JsonObject,
		expectedRootSnapshot: JsonObject?,
	) {
		V3ArchiveSession.open(tempV3).use { session ->
			// Verify SHA-256 of every entry against manifest.files
			for ((name, expectedSha) in session.manifest.files) {
				val entry = requireNotNull(session.zipFile.getEntry(name)) { "Verification failed: missing entry $name" }
				val actualSha = session.zipFile.getInputStream(entry).use { input ->
					val md = MessageDigest.getInstance("SHA-256")
					val buf = ByteArray(1 shl 16)
					while (true) {
						val n = input.read(buf)
						if (n < 0) break
						md.update(buf, 0, n)
					}
					HexFormat.of().formatHex(md.digest())
				}
				require(actualSha == expectedSha) { "Verification failed: SHA-256 mismatch for $name" }
			}
			require(session.refs.headNodeId == expectedHeadNodeId) { "Verification failed: HEAD node ID mismatch" }
			require(session.commits.size == expectedCommits.size) { "Verification failed: commit count mismatch" }
			for ((a, b) in session.commits.zip(expectedCommits)) {
				require(a == b) { "Verification failed: commit metadata mismatch for ${b.id}" }
			}
			val headTree = requireNotNull(session.treeHashForNodeId(expectedHeadNodeId)) { "Verification failed: missing HEAD tree" }
			val actualHead = session.readSnapshotByTreeHash(headTree)
			require(actualHead == expectedHeadSnapshot) { "Verification failed: HEAD snapshot logical equivalence check failed" }

			if (expectedRootSnapshot != null && expectedRootNodeId != expectedHeadNodeId) {
				val rootTree = requireNotNull(session.treeHashForNodeId(expectedRootNodeId)) { "Verification failed: missing root tree" }
				val actualRoot = session.readSnapshotByTreeHash(rootTree)
				require(actualRoot == expectedRootSnapshot) { "Verification failed: root snapshot logical equivalence check failed" }
			}
		}
	}

	// --- v1 streaming readers ---

	private fun readV1HistoryMeta(zip: ZipFile, projectId: String): Triple<List<WorkspaceHistoryNode>, List<String>, String> {
		val prefix = "workspace/$projectId/"
		val headEntry = requireNotNull(zip.getEntry("${prefix}HEAD.json")) { "v1 archive missing HEAD.json" }
		val headJson = json.parseToJsonElement(zip.getInputStream(headEntry).use { it.readBytes().decodeToString() }).jsonObject
		val headId = headJson.getValue("headNodeId").jsonPrimitive.content
		val nodeOrder = headJson["nodeOrder"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
		val nodes = ArrayList<WorkspaceHistoryNode>()
		val nodesPrefix = "${prefix}history/nodes/"
		for (e in zip.entries()) {
			if (!e.isDirectory && e.name.startsWith(nodesPrefix) && e.name.endsWith(".json")) {
				val obj = json.parseToJsonElement(zip.getInputStream(e).use { it.readBytes().decodeToString() }).jsonObject
				nodes += decodeHistoryNode(obj)
			}
		}
		require(nodes.isNotEmpty()) { "v1 archive has no history nodes" }
		nodes.sortWith(compareBy<WorkspaceHistoryNode> { it.createdAt }.thenBy { it.id })
		return Triple(nodes, nodeOrder, headId)
	}

	private fun readV1Snapshot(
		zip: ZipFile,
		prefix: String,
		key: String,
		chunkCache: MutableMap<String, java.lang.ref.SoftReference<List<JsonObject>>>,
		payloadCache: MutableMap<String, java.lang.ref.SoftReference<String>>,
		bakeCache: MutableMap<String, java.lang.ref.SoftReference<JsonObject>>,
	): JsonObject {
		val snapEntry = requireNotNull(zip.getEntry("${prefix}history/snapshots/$key.json")) {
			"v1 archive missing snapshot: $key"
		}
		val raw = json.parseToJsonElement(zip.getInputStream(snapEntry).use { it.readBytes().decodeToString() }).jsonObject
		val rig = raw["rigEdits"] as? JsonObject ?: return raw
		val changes = LinkedHashMap<String, JsonElement>()

		(rig["authoringJournal"] as? JsonObject)?.let { ref ->
			val keys = ref.getValue("chunks").jsonArray.map { it.jsonPrimitive.content }
			val entries = keys.flatMap { chunkKey ->
				chunkCache[chunkKey]?.get() ?: run {
					require(chunkKey.matches(HASH)) { "Invalid v1 journal chunk reference" }
					val ce = requireNotNull(zip.getEntry("${prefix}history/journal/$chunkKey.json")) {
						"v1 archive missing journal chunk: $chunkKey"
					}
					val chunk = json.parseToJsonElement(zip.getInputStream(ce).use { it.readBytes().decodeToString() })
						.jsonArray.map { it.jsonObject }
					require(WorkspaceStore.journalChunkKey(chunk) == chunkKey) { "v1 journal chunk checksum mismatch: $chunkKey" }
					chunkCache[chunkKey] = java.lang.ref.SoftReference(chunk)
					chunk
				}
			}
			require(entries.size == ref["count"]?.jsonPrimitive?.intOrNull) { "v1 journal entry count mismatch" }
			changes["authoringJournal"] = JsonArray(entries)
		}

		(rig["importedCmo3"] as? JsonObject)?.let { ref ->
			val hash = ref.getValue("payload").jsonPrimitive.content
			val text = payloadCache[hash]?.get() ?: run {
				require(hash.matches(HASH)) { "Invalid v1 payload reference" }
				val pe = requireNotNull(zip.getEntry("${prefix}history/payloads/$hash.txt")) {
					"v1 archive missing payload: $hash"
				}
				val bytes = zip.getInputStream(pe).use { it.readBytes() }
				require(WorkspaceRevisions.sha256(bytes) == hash) { "v1 payload checksum mismatch: $hash" }
				bytes.decodeToString().also { payloadCache[hash] = java.lang.ref.SoftReference(it) }
			}
			changes["importedCmo3"] = JsonPrimitive(text)
		}

		(rig["simulations"] as? JsonArray)?.let { sims ->
			val resolved = WorkspaceStore.resolveBakes(sims) { hash ->
				bakeCache[hash]?.get() ?: run {
					val be = requireNotNull(zip.getEntry("${prefix}history/bakes/$hash.bin")) {
						"v1 archive missing bake: $hash"
					}
					val bytes = zip.getInputStream(be).use { it.readBytes() }
					WorkspaceStore.unpackBake(hash, bytes).also { bakeCache[hash] = java.lang.ref.SoftReference(it) }
				}
			}
			if (resolved !== sims) changes["simulations"] = resolved
		}

		if (changes.isEmpty()) return raw
		return JsonObject(raw + ("rigEdits" to JsonObject(rig + changes)))
	}

	private fun collectV1AssetEntries(zip: ZipFile, projectId: String, entries: MutableList<ProjectFormatV3.ArchiveSourceEntry>) {
		val wsPrefix = "workspace/$projectId/"
		val auxFolders = setOf("assets/", "views/", "view-images/", "workflow/")
		for (ze in zip.entries()) {
			if (ze.isDirectory) continue
			val name = ze.name
			when {
				name == ProjectArchive.MANIFEST || name == "README.txt" -> continue
				name.startsWith("${wsPrefix}HEAD.json") || name.startsWith("${wsPrefix}history/") -> continue
				name.startsWith("${wsPrefix}blobs/") -> {
					val rel = name.removePrefix("${wsPrefix}blobs/")
					entries += ProjectFormatV3.ArchiveSourceEntry.ZipCopy("assets/$rel", zip, name)
				}
				name.startsWith("${wsPrefix}${ProjectFormatV2.WORKING_RIG_OBJECTS}/") -> {
					val rel = name.removePrefix("${wsPrefix}${ProjectFormatV2.WORKING_RIG_OBJECTS}/")
					entries += ProjectFormatV3.ArchiveSourceEntry.ZipCopy("${ProjectFormatV2.RIG_OBJECTS}/$rel", zip, name)
				}
				name == "${wsPrefix}tasks.json" -> {
					entries += ProjectFormatV3.ArchiveSourceEntry.ZipCopy("auxiliary/tasks.json", zip, name)
				}
				name.startsWith(wsPrefix) -> {
					val rel = name.removePrefix(wsPrefix)
					if (auxFolders.any { rel.startsWith(it) }) {
						entries += ProjectFormatV3.ArchiveSourceEntry.ZipCopy("auxiliary/$rel", zip, name)
					}
				}
				else -> {
					// source/*, workspace.json, images/*, thumbnail.png, cache/*, rig/*
					entries += ProjectFormatV3.ArchiveSourceEntry.ZipCopy(name, zip, name)
				}
			}
		}
	}

	// --- v2 streaming readers (REVISION_SCHEMA 1..4, NODE_SCHEMA 1..8) ---

	private fun readV2HistoryMeta(zip: ZipFile): Triple<List<WorkspaceHistoryNode>, List<String>, String> {
		val headEntry = requireNotNull(zip.getEntry("history/HEAD.json")) { "v2 archive missing history/HEAD.json" }
		val headJson = json.parseToJsonElement(zip.getInputStream(headEntry).use { it.readBytes().decodeToString() }).jsonObject
		val headId = headJson.getValue("headNodeId").jsonPrimitive.content
		val nodeOrder = headJson["nodeOrder"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
		val nodes = ArrayList<WorkspaceHistoryNode>()
		for (e in zip.entries()) {
			if (!e.isDirectory && e.name.startsWith("history/nodes/") && e.name.endsWith(".json")) {
				val obj = json.parseToJsonElement(zip.getInputStream(e).use { it.readBytes().decodeToString() }).jsonObject
				nodes += decodeHistoryNode(obj)
			}
		}
		require(nodes.isNotEmpty()) { "v2 archive has no history nodes" }
		nodes.sortWith(compareBy<WorkspaceHistoryNode> { it.createdAt }.thenBy { it.id })
		return Triple(nodes, nodeOrder, headId)
	}

	private fun joinV2FromZip(zip: ZipFile, index: JsonObject, cache: MutableMap<String, JsonObject>): JsonObject {
		val schema = index["schema"]?.jsonPrimitive?.intOrNull
		require(schema in ProjectFormatV2.REVISION_SCHEMA..ProjectFormatV2.REVISION_SCHEMA_BAKES) {
			"Unsupported v2 revision schema: $schema"
		}
		val nodes = index.getValue("nodes").jsonObject.mapValues { it.value.jsonPrimitive.content }
		val sourceParts = mapOf("generationSource" to "generation-source", "meshSource" to "mesh-source", "placementSource" to "placement-source")
		val layoutParts = mapOf(WorkspaceLayoutCodec.LAYOUT to "layout", WorkspaceLayoutCodec.MATERIALS to "materials")
		val allowedKinds = (listOf("source", "layers", "settings", "rig", "journal", ProjectFormatV2.MESH_SEEDS_NODE, "document") + sourceParts.values + layoutParts.values).toSet()
		val unknown = nodes.keys - allowedKinds
		require(unknown.isEmpty()) { "Unsupported v2 document nodes: $unknown" }

		val payloads = index["payloads"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
		require(if (schema!! >= ProjectFormatV2.REVISION_SCHEMA_RIG) true else (schema == ProjectFormatV2.REVISION_SCHEMA_PAYLOADS) == payloads.isNotEmpty()) {
			"Payloads need revision schema ${ProjectFormatV2.REVISION_SCHEMA_PAYLOADS}"
		}
		val rigObjects = index["rig"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
		require(if (schema == ProjectFormatV2.REVISION_SCHEMA_BAKES) true else (schema == ProjectFormatV2.REVISION_SCHEMA_RIG) == rigObjects.isNotEmpty()) {
			"Rig objects need revision schema ${ProjectFormatV2.REVISION_SCHEMA_RIG}"
		}
		val bakes = index["bakes"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
		require((schema == ProjectFormatV2.REVISION_SCHEMA_BAKES) == bakes.isNotEmpty()) {
			"Bakes need revision schema ${ProjectFormatV2.REVISION_SCHEMA_BAKES}"
		}
		for (hash in rigObjects) {
			require(hash.matches(HASH)) { "Invalid rig object name: $hash" }
			require(zip.getEntry("${ProjectFormatV2.RIG_OBJECTS}/$hash.bin") != null) { "Missing v2 rig object: $hash" }
		}

		fun readNodeZip(folder: String, hash: String): JsonObject {
			require(hash.matches(HASH)) { "Invalid v2 node hash: $hash" }
			val entryName = "$folder/$hash.json"
			val entry = requireNotNull(zip.getEntry(entryName)) { "Missing v2 node: $entryName" }
			val bytes = zip.getInputStream(entry).use { it.readBytes() }
			require(WorkspaceRevisions.sha256(bytes) == hash) { "v2 node checksum mismatch: $entryName" }
			return json.parseToJsonElement(bytes.decodeToString()).jsonObject
		}

		fun load(folder: String, kind: String, hash: String): JsonObject {
			val value = cache.getOrPut("$folder/$hash") { readNodeZip(folder, hash) }
			val newest = when (kind) {
				"rig" -> ProjectFormatV2.NODE_SCHEMA_MODIFIERS
				"settings" -> ProjectFormatV2.NODE_SCHEMA_EYE_PARTS
				"clips" -> ProjectFormatV2.NODE_SCHEMA_MOTION_SOURCES
				"layout" -> ProjectFormatV2.NODE_SCHEMA_HD_CANDIDATES
				"materials" -> ProjectFormatV2.NODE_SCHEMA_HD
				else -> ProjectFormatV2.NODE_SCHEMA_LAYOUT
			}
			require(value["schema"]?.jsonPrimitive?.intOrNull in ProjectFormatV2.NODE_SCHEMA..newest &&
				value["kind"]?.jsonPrimitive?.contentOrNull == kind) {
				"Unsupported v2 document node: $kind $hash"
			}
			return value
		}

		fun resolvePayload(command: JsonElement): JsonElement {
			val reference = (command as? JsonObject)?.takeIf { it.size == 1 }?.get(ProjectFormatV2.PAYLOAD_REF) ?: return command
			val hash = reference.jsonPrimitive.content
			require(hash in payloads) { "Journal names payload not in revision: $hash" }
			return cache.getOrPut("document/nodes/${ProjectFormatV2.PAYLOAD}/$hash") {
				readNodeZip("document/nodes/${ProjectFormatV2.PAYLOAD}", hash)
			}.let { node ->
				require(node["schema"]?.jsonPrimitive?.intOrNull == ProjectFormatV2.NODE_SCHEMA &&
					node["kind"]?.jsonPrimitive?.contentOrNull == ProjectFormatV2.PAYLOAD) {
					"Unsupported payload node: $hash"
				}
				node.getValue("value")
			}
		}

		fun value(kind: String) = nodes[kind]?.let { load("document/nodes/$kind", kind, it).getValue("value").jsonObject }
		val snapshot = LinkedHashMap<String, JsonElement>()
		value("document")?.let(snapshot::putAll)
		for (kind in listOf("settings", "source")) value(kind)?.let(snapshot::putAll)
		for (kind in sourceParts.values) value(kind)?.let(snapshot::putAll)
		for (kind in layoutParts.values) value(kind)?.let(snapshot::putAll)
		value("layers")?.let(snapshot::putAll)

		val rig = value("rig")?.getValue("rigEdits")?.jsonObject
		if (rig != null) {
			val edits = LinkedHashMap<String, JsonElement>(rig)
			(rig["simulations"] as? JsonArray)?.let { sims ->
				edits["simulations"] = WorkspaceStore.resolveBakes(sims) { hash ->
					require(hash in bakes) { "Rig names bake not in revision: $hash" }
					cache.getOrPut("${ProjectFormatV2.BAKES}/$hash") {
						val be = requireNotNull(zip.getEntry("${ProjectFormatV2.BAKES}/$hash.bin")) { "Missing v2 bake: $hash" }
						WorkspaceStore.unpackBake(hash, zip.getInputStream(be).use { it.readBytes() })
					}
				}
			}
			val authored = value("journal")?.getValue("entries")?.jsonArray?.let { entries ->
				if (payloads.isEmpty()) entries else JsonArray(entries.map(::resolvePayload))
			}
			val generated = index["overrides"]?.jsonPrimitive?.content?.let {
				load("document/overrides", "overrides", it).getValue("entries").jsonArray
			}
			if (authored != null || generated != null) {
				val placed = generated.orEmpty().associate {
					it.jsonObject.getValue("index").jsonPrimitive.int to it.jsonObject.getValue("command")
				}
				val size = authored.orEmpty().size + generated.orEmpty().size
				require(placed.size == generated.orEmpty().size && placed.keys.all { it in 0 until size }) {
					"Invalid override positions"
				}
				val remaining = authored.orEmpty().iterator()
				edits["authoringJournal"] = JsonArray(List(size) { i -> placed[i] ?: remaining.next() })
			}
			value(ProjectFormatV2.MESH_SEEDS_NODE)?.get(ProjectFormatV2.MESH_SEEDS)?.let {
				edits[ProjectFormatV2.MESH_SEEDS] = it
			}
			index["clips"]?.jsonPrimitive?.content?.let {
				edits.putAll(load("document/clips", "clips", it).getValue("value").jsonObject)
			}
			snapshot["rigEdits"] = JsonObject(edits)
		} else {
			require(nodes["journal"] == null && nodes[ProjectFormatV2.MESH_SEEDS_NODE] == null && index["overrides"] == null && index["clips"] == null) {
				"Journal without rig definitions"
			}
		}
		return JsonObject(snapshot)
	}

	private fun collectV2AssetEntries(zip: ZipFile, entries: MutableList<ProjectFormatV3.ArchiveSourceEntry>) {
		for (ze in zip.entries()) {
			if (ze.isDirectory) continue
			val name = ze.name
			if (name == ProjectArchive.MANIFEST ||
				name == "README.txt" ||
				name.startsWith("history/") ||
				name.startsWith("document/")
			) continue
			entries += ProjectFormatV3.ArchiveSourceEntry.ZipCopy(name, zip, name)
		}
	}

	private fun decodeHistoryNode(obj: JsonObject) = WorkspaceHistoryNode(
		id = obj.getValue("id").jsonPrimitive.content,
		parentId = obj["parentId"]?.jsonPrimitive?.contentOrNull,
		revisionId = obj.getValue("revisionId").jsonPrimitive.content,
		snapshotHash = obj.getValue("snapshotHash").jsonPrimitive.content,
		summary = obj.getValue("summary").jsonPrimitive.content,
		actor = obj.getValue("actor").jsonPrimitive.content,
		taskId = obj["taskId"]?.jsonPrimitive?.contentOrNull,
		createdAt = Instant.parse(obj.getValue("createdAt").jsonPrimitive.content),
	)

	private fun topologicalOrder(nodes: List<WorkspaceHistoryNode>): List<WorkspaceHistoryNode> {
		val children = HashMap<String?, MutableList<WorkspaceHistoryNode>>()
		for (n in nodes) children.getOrPut(n.parentId) { ArrayList() }.add(n)
		val out = ArrayList<WorkspaceHistoryNode>(nodes.size)
		val queue = ArrayDeque<WorkspaceHistoryNode>()
		children[null]?.forEach(queue::add)
		val visited = HashSet<String>()
		while (queue.isNotEmpty()) {
			val cur = queue.removeFirst()
			if (!visited.add(cur.id)) continue
			out += cur
			children[cur.id]?.forEach(queue::add)
		}
		for (n in nodes) if (visited.add(n.id)) out += n
		return out
	}
}
