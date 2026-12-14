package io.github.psd2live.project

import io.github.psd2live.AppVersion
import io.github.psd2live.history.WorkspaceHistoryNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Project Format v3 container engine:
 * - Outer ZIP in `STORED` mode (zero double compression, O(1) seekable access).
 * - Seekable Zstd packfiles (`objects/pack/pack-*.p2lp` + `.p2li`).
 * - Fine-grained Merkle Tree snapshots + 64-entry chunked journal.
 * - Precomputed `history/index.p2li` and `refs/` for O(HEAD) cold open.
 * - Incremental save (reuses existing packfiles verbatim) + auto-repack when packCount > 8 or looseRatio > 20%.
 */
internal object ProjectFormatV3 {
	const val VERSION = ProjectManifestV3.CURRENT_CONTAINER_VERSION
	const val AUTO_REPACK_MAX_PACKS = 8
	const val AUTO_REPACK_MAX_LOOSE_RATIO = 0.20
	const val HISTORY_INDEX = "history/index.p2li"
	const val REFS_HEAD = "refs/HEAD"
	const val REFS_HEADS_PREFIX = "refs/heads/"
	const val REFS_TAGS_PREFIX = "refs/tags/"
	const val REFS_REFLOG = "refs/reflog.json"
	const val OBJECTS_PACK_PREFIX = "objects/pack/"
	const val OBJECTS_LOOSE_PREFIX = "objects/loose/"

	private val json = Json { ignoreUnknownKeys = true }
	private val prettyJson = Json { ignoreUnknownKeys = true; prettyPrint = true }

	data class CommitRecord(
		val id: String,
		val parentId: String?,
		val revisionId: String,
		val snapshotHash: String,
		val treeHash: String,
		val summary: String,
		val actor: String,
		val taskId: String?,
		val createdAt: String,
	) {
		fun toHistoryNode(): WorkspaceHistoryNode = WorkspaceHistoryNode(
			id = id,
			parentId = parentId,
			revisionId = revisionId,
			snapshotHash = snapshotHash,
			summary = summary,
			actor = actor,
			taskId = taskId,
			createdAt = Instant.parse(createdAt),
		)

		fun toJson(): JsonObject = buildJsonObject {
			put("id", id)
			parentId?.let { put("parentId", it) }
			put("revisionId", revisionId)
			put("snapshotHash", snapshotHash)
			put("treeHash", treeHash)
			put("summary", summary)
			put("actor", actor)
			taskId?.let { put("taskId", it) }
			put("createdAt", createdAt)
		}

		companion object {
			fun fromNode(node: WorkspaceHistoryNode, treeHash: String) = CommitRecord(
				id = node.id,
				parentId = node.parentId,
				revisionId = node.revisionId,
				snapshotHash = node.snapshotHash,
				treeHash = treeHash,
				summary = node.summary,
				actor = node.actor,
				taskId = node.taskId,
				createdAt = node.createdAt.toString(),
			)

			fun fromJson(obj: JsonObject) = CommitRecord(
				id = obj.getValue("id").jsonPrimitive.content,
				parentId = obj["parentId"]?.jsonPrimitive?.contentOrNull,
				revisionId = obj.getValue("revisionId").jsonPrimitive.content,
				snapshotHash = obj.getValue("snapshotHash").jsonPrimitive.content,
				treeHash = obj.getValue("treeHash").jsonPrimitive.content,
				summary = obj.getValue("summary").jsonPrimitive.content,
				actor = obj.getValue("actor").jsonPrimitive.content,
				taskId = obj["taskId"]?.jsonPrimitive?.contentOrNull,
				createdAt = obj.getValue("createdAt").jsonPrimitive.content,
			)
		}
	}

	/** An entry ready to be written into a v3 outer STORED ZIP archive. */
	sealed interface ArchiveSourceEntry {
		val name: String
		class Bytes(override val name: String, val data: ByteArray) : ArchiveSourceEntry
		class FilePath(override val name: String, val path: Path) : ArchiveSourceEntry
		class ZipCopy(
			override val name: String,
			val zip: ZipFile,
			val entryName: String,
			val sourceSession: V3ArchiveSession? = null,
		) : ArchiveSourceEntry
	}

	/**
	 * Writes a v3 `.psd2live` archive using `ZipWriter.STORED` for every entry (zero double compression),
	 * builds the v3 governance `manifest.json` with SHA-256 inventory, verifies the written archive, and
	 * atomically replaces [target].
	 */
	fun writeStoredArchive(
		target: Path,
		projectId: String,
		entries: List<ArchiveSourceEntry>,
		requiredCapabilities: Set<String>,
		optionalCapabilities: Set<String>,
		schemaRegistry: Map<String, Int>,
		pluginReferences: Collection<JsonObject> = emptyList(),
		verify: Boolean = true,
		progress: (Double) -> Unit = {},
		beforeReplace: () -> Unit = {},
	) {
		val destination = target.toAbsolutePath().normalize()
		Files.createDirectories(destination.parent)
		val temporary = Files.createTempFile(destination.parent, ".psd2live-v3-", ".tmp")
		val sorted = entries.filter { it.name != ProjectArchive.MANIFEST }.sortedBy { it.name }
		// Reject duplicate entry names up front
		val seenNames = HashSet<String>(sorted.size)
		for (e in sorted) require(seenNames.add(e.name)) { "Duplicate v3 archive entry: ${e.name}" }

		val totalEntries = sorted.size.coerceAtLeast(1).toDouble()
		try {
			val digests = LinkedHashMap<String, ProjectArchive.Digest>(sorted.size)
			val streamScratch = ByteArray(1 shl 18)
			lateinit var manifestBytes: ByteArray
			FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
				val zip = ZipWriter(channel)
				for ((idx, entry) in sorted.withIndex()) {
					val digest = when (entry) {
						is ArchiveSourceEntry.Bytes -> {
							val d = measureBytes(entry.data)
							zip.add(entry.name, ZipWriter.STORED, d.crc, d.size, ByteBuffer.wrap(entry.data))
							d
						}
						is ArchiveSourceEntry.FilePath -> {
							val size = Files.size(entry.path)
							lateinit var d: ProjectArchive.Digest
							zip.stream(entry.name, ZipWriter.STORED, size) { out ->
								d = Files.newInputStream(entry.path).use { input ->
									measureStream(input, Channels.newOutputStream(out), streamScratch)
								}
								d.crc
							}
							d
						}
						is ArchiveSourceEntry.ZipCopy -> {
							val ze = requireNotNull(entry.zip.getEntry(entry.entryName)) { "Missing source entry: ${entry.entryName}" }
							val size = ze.size
							val session = entry.sourceSession
							val stored = if (session != null && !session.isClosed) session.storedIndex.locate(entry.entryName) else null
							val knownSha = if (session != null) session.manifest.files[entry.entryName] else null
							if (stored != null && knownSha != null && ze.crc >= 0L && stored.second == size) {
								// Zero-copy transfer directly from source FileChannel to destination FileChannel.
								val sourceSession = requireNotNull(session)
								zip.stream(entry.name, ZipWriter.STORED, size) { out ->
									var pos = stored.first
									var remaining = size
									while (remaining > 0L) {
										val transferred = sourceSession.channel.transferTo(pos, remaining, out)
										if (transferred > 0L) {
											pos += transferred
											remaining -= transferred
											continue
										}
										// Some channels/platforms can report zero progress; finish by positional copy.
										val buffer = ByteBuffer.allocate(minOf(remaining, 1L shl 20).toInt())
										while (remaining > 0L) {
											buffer.clear()
											buffer.limit(minOf(remaining, buffer.capacity().toLong()).toInt())
											val read = sourceSession.channel.read(buffer, pos)
											if (read <= 0) throw IllegalStateException("Unexpected EOF transferring ${entry.entryName}")
											buffer.flip()
											while (buffer.hasRemaining()) out.write(buffer)
											pos += read
											remaining -= read
										}
									}
									ze.crc
								}
								ProjectArchive.Digest(knownSha, ze.crc, size)
							} else if (size >= 0) {
								lateinit var d: ProjectArchive.Digest
								zip.stream(entry.name, ZipWriter.STORED, size) { out ->
									d = entry.zip.getInputStream(ze).use { input ->
										measureStream(input, Channels.newOutputStream(out), streamScratch)
									}
									d.crc
								}
								d
							} else {
								val data = entry.zip.getInputStream(ze).use { it.readBytes() }
								val d = measureBytes(data)
								zip.add(entry.name, ZipWriter.STORED, d.crc, d.size, ByteBuffer.wrap(data))
								d
							}
						}
					}
					digests[entry.name] = digest
					progress(0.8 * (idx + 1) / totalEntries)
				}

				val manifest = ProjectManifestV3(
					projectId = projectId,
					writerAppVersion = AppVersion.value,
					requiredCapabilities = requiredCapabilities,
					optionalCapabilities = optionalCapabilities,
					schemaRegistry = schemaRegistry,
					pluginReferences = pluginReferences.toList(),
					files = digests.mapValues { it.value.sha256 },
				)
				manifestBytes = prettyJson.encodeToString(JsonElement.serializer(), manifest.toJson()).encodeToByteArray()
				val manifestDigest = measureBytes(manifestBytes)
				zip.add(ProjectArchive.MANIFEST, ZipWriter.STORED, manifestDigest.crc, manifestDigest.size, ByteBuffer.wrap(manifestBytes))
				zip.finish()
				channel.force(true)
			}

			if (verify) {
				ProjectArchive.verify(temporary, digests, manifestBytes) { _ ->
					progress(0.95)
				}
			}
			progress(1.0)
			beforeReplace()
			atomicMoveWithRetry(temporary, destination)
		} finally {
			Files.deleteIfExists(temporary)
		}
	}

	fun encodeHistoryIndex(records: List<CommitRecord>): ByteArray = buildJsonObject {
		put("version", 1)
		putJsonArray("commits") { records.forEach { add(it.toJson()) } }
	}.toString().encodeToByteArray()

	fun decodeHistoryIndex(bytes: ByteArray): List<CommitRecord> {
		val obj = json.parseToJsonElement(bytes.decodeToString()).jsonObject
		return obj.getValue("commits").jsonArray.map { CommitRecord.fromJson(it.jsonObject) }
	}

	fun encodeRefsEntries(refs: ProjectRefsState, nodeOrder: List<String>): List<ArchiveSourceEntry.Bytes> = buildList {
		add(ArchiveSourceEntry.Bytes(REFS_HEAD, buildJsonObject {
			put("version", 1)
			put("headNodeId", refs.headNodeId)
			refs.currentBranch?.let { put("currentBranch", it) }
			putJsonArray("nodeOrder") { nodeOrder.forEach { add(JsonPrimitive(it)) } }
		}.toString().encodeToByteArray()))
		for ((branch, nodeId) in refs.branches.toSortedMap()) {
			val safe = sanitizeRefName(branch)
			add(ArchiveSourceEntry.Bytes("$REFS_HEADS_PREFIX$safe.json", buildJsonObject {
				put("name", branch)
				put("nodeId", nodeId)
			}.toString().encodeToByteArray()))
		}
		for ((tag, nodeId) in refs.tags.toSortedMap()) {
			val safe = sanitizeRefName(tag)
			add(ArchiveSourceEntry.Bytes("$REFS_TAGS_PREFIX$safe.json", buildJsonObject {
				put("name", tag)
				put("nodeId", nodeId)
			}.toString().encodeToByteArray()))
		}
		if (refs.reflog.isNotEmpty()) {
			add(ArchiveSourceEntry.Bytes(REFS_REFLOG, buildJsonObject {
				putJsonArray("entries") {
					refs.reflog.forEach { e ->
						add(buildJsonObject {
							put("timestamp", e.timestamp)
							put("ref", e.ref)
							e.oldNodeId?.let { put("oldNodeId", it) }
							put("newNodeId", e.newNodeId)
							put("reason", e.reason)
						})
					}
				}
			}.toString().encodeToByteArray()))
		}
	}

	fun readRefs(zip: ZipFile): Pair<ProjectRefsState, List<String>> {
		val headEntry = requireNotNull(zip.getEntry(REFS_HEAD)) { "v3 archive is missing $REFS_HEAD" }
		val headObj = json.parseToJsonElement(zip.getInputStream(headEntry).use { it.readBytes().decodeToString() }).jsonObject
		val headNodeId = headObj.getValue("headNodeId").jsonPrimitive.content
		val currentBranch = headObj["currentBranch"]?.jsonPrimitive?.contentOrNull
		val nodeOrder = headObj["nodeOrder"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

		val branches = LinkedHashMap<String, String>()
		val tags = LinkedHashMap<String, String>()
		for (entry in zip.entries()) {
			if (entry.isDirectory) continue
			when {
				entry.name.startsWith(REFS_HEADS_PREFIX) && entry.name.endsWith(".json") -> {
					val obj = json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
					branches[obj.getValue("name").jsonPrimitive.content] = obj.getValue("nodeId").jsonPrimitive.content
				}
				entry.name.startsWith(REFS_TAGS_PREFIX) && entry.name.endsWith(".json") -> {
					val obj = json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
					tags[obj.getValue("name").jsonPrimitive.content] = obj.getValue("nodeId").jsonPrimitive.content
				}
			}
		}
		val reflog = zip.getEntry(REFS_REFLOG)?.let { entry ->
			val obj = json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
			obj["entries"]?.jsonArray?.map { elem ->
				val e = elem.jsonObject
				ProjectReflogEntry(
					timestamp = e.getValue("timestamp").jsonPrimitive.content,
					ref = e.getValue("ref").jsonPrimitive.content,
					oldNodeId = e["oldNodeId"]?.jsonPrimitive?.contentOrNull,
					newNodeId = e.getValue("newNodeId").jsonPrimitive.content,
					reason = e.getValue("reason").jsonPrimitive.content,
				)
			}.orEmpty()
		}.orEmpty()
		return ProjectRefsState(headNodeId, currentBranch, branches, tags, reflog) to nodeOrder
	}

	/** Inspects storage statistics of a v3 (or legacy) `.psd2live` archive without extracting it. */
	fun inspectStats(path: Path): ProjectStorageStats? = runCatching {
		if (!Files.isRegularFile(path)) return null
		val archiveSize = Files.size(path)
		ZipFile(path.toFile()).use { zip ->
			val manifestEntry = zip.getEntry(ProjectArchive.MANIFEST) ?: return null
			val manifest = zip.getInputStream(manifestEntry).use {
				json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
			}
			if (manifest["format"]?.jsonPrimitive?.contentOrNull != ProjectManifestV3.FORMAT_NAME) return null
			val containerVersion = manifest["containerVersion"]?.jsonPrimitive?.intOrNull
				?: manifest["version"]?.jsonPrimitive?.intOrNull
				?: return null
			if (containerVersion < VERSION) {
				var nodeCount = 0
				var historyBytes = 0L
				for (e in zip.entries()) {
					if (e.isDirectory) continue
					if (e.name.startsWith("history/nodes/") && e.name.endsWith(".json")) nodeCount++
					if (e.name.startsWith("history/") || e.name.startsWith("document/")) historyBytes += e.size.coerceAtLeast(0L)
				}
				return ProjectStorageStats(
					formatVersion = containerVersion,
					archiveSizeBytes = archiveSize,
					historyNodeCount = nodeCount,
					packCount = 0,
					looseObjectCount = 0,
					looseRatio = 0.0,
					totalObjectBytes = historyBytes,
					estimatedHistoryBytes = historyBytes,
					branchCount = 0,
					tagCount = 0,
				)
			}
			val commits = zip.getEntry(HISTORY_INDEX)?.let { e ->
				decodeHistoryIndex(zip.getInputStream(e).use { it.readBytes() })
			}.orEmpty()
			var packCount = 0
			var packBytes = 0L
			var looseCount = 0
			var looseBytes = 0L
			var branchCount = 0
			var tagCount = 0
			for (e in zip.entries()) {
				if (e.isDirectory) continue
				val sz = e.size.coerceAtLeast(0L)
				when {
					e.name.startsWith(OBJECTS_PACK_PREFIX) && e.name.endsWith(".p2lp") -> {
						packCount++
						packBytes += sz
					}
					e.name.startsWith(OBJECTS_PACK_PREFIX) && e.name.endsWith(".p2li") -> {
						packBytes += sz
					}
					e.name.startsWith(OBJECTS_LOOSE_PREFIX) -> {
						looseCount++
						looseBytes += sz
					}
					e.name.startsWith(REFS_HEADS_PREFIX) && e.name.endsWith(".json") -> branchCount++
					e.name.startsWith(REFS_TAGS_PREFIX) && e.name.endsWith(".json") -> tagCount++
				}
			}
			val totalObjBytes = packBytes + looseBytes
			val looseRatio = if (totalObjBytes > 0L) looseBytes.toDouble() / totalObjBytes.toDouble() else 0.0
			ProjectStorageStats(
				formatVersion = containerVersion,
				archiveSizeBytes = archiveSize,
				historyNodeCount = commits.size,
				packCount = packCount,
				looseObjectCount = looseCount,
				looseRatio = looseRatio,
				totalObjectBytes = totalObjBytes,
				estimatedHistoryBytes = totalObjBytes,
				branchCount = branchCount,
				tagCount = tagCount,
			)
		}
	}.getOrNull()

	/**
	 * Consolidates all packfiles and loose objects in a v3 archive into a single high-compression
	 * packfile (Zstd level 9). If [keepNodeIds] is non-null, prunes commits not in [keepNodeIds] and
	 * garbage-collects unreachable objects.
	 */
	fun repackOrGc(
		path: Path,
		keepNodeIds: Set<String>? = null,
		progress: (Double) -> Unit = {},
	): Pair<ProjectStorageStats, ProjectGcResult> {
		val beforeSize = Files.size(path)
		val session = V3ArchiveSession.open(path)
		val removedObjects: Int
		try {
			val allCommits = session.commits
			val keptCommits = if (keepNodeIds == null) allCommits else {
				val keptSet = keepNodeIds + session.refs.headNodeId
				val byId = allCommits.associateBy { it.id }
				val filtered = allCommits.filter { it.id in keptSet }
				val presentIds = filtered.map { it.id }.toSet()
				var rootId: String? = null
				filtered.map { commit ->
					var cursor = commit.parentId
					while (cursor != null && cursor !in presentIds) {
						cursor = byId[cursor]?.parentId
					}
					val adjustedParent = if (cursor == null) {
						if (rootId == null) {
							rootId = commit.id
							null
						} else {
							rootId
						}
					} else cursor
					if (adjustedParent == commit.parentId) commit else commit.copy(parentId = adjustedParent)
				}
			}
			require(keptCommits.isNotEmpty()) { "GC cannot prune all commits" }
			val keptTreeHashes = keptCommits.map { it.treeHash }.distinct()
			val reachableWithPaths = MerkleTreeV3.collectReachableWithPaths(keptTreeHashes, session.objectStore)
			val reachablePluginRefs = MerkleTreeV3.collectPluginReferences(keptTreeHashes, session.objectStore)
			progress(0.3)

			val reachablePluginSha256s = reachablePluginRefs.mapNotNull { ProjectEmbeddedPlugins.extractReferenceSha256(it) }.toSet()
			val reachablePluginIdVersions = reachablePluginRefs.mapNotNull { ref ->
				val id = ProjectEmbeddedPlugins.extractReferenceId(ref) ?: return@mapNotNull null
				val ver = ProjectEmbeddedPlugins.extractReferenceVersion(ref) ?: return@mapNotNull null
				id to ver
			}.toSet()
			val existingDescriptors = session.listEmbeddedPlugins()
			val keptDescriptors = existingDescriptors.filter { desc ->
				desc.sha256.lowercase() in reachablePluginSha256s ||
					(desc.pluginId to desc.version) in reachablePluginIdVersions
			}
			val keptPluginBlobPaths = LinkedHashSet<String>()
			for (desc in keptDescriptors) {
				val ep = desc.entryPath
				if (!ep.isNullOrBlank() && session.hasEntry(ep)) {
					keptPluginBlobPaths.add(ep)
				}
			}
			val existingPluginBlobCount = session.listEntriesWithPrefix(ProjectEmbeddedPlugins.PLUGINS_PREFIX)
				.count { it.endsWith(ProjectEmbeddedPlugins.PLUGIN_BLOB_EXTENSION) }
			val removedPluginBlobs = (existingPluginBlobCount - keptPluginBlobPaths.size).coerceAtLeast(0)

			val allExistingHashes = session.allObjectHashes()
			removedObjects = (allExistingHashes - reachableWithPaths.keys).size + removedPluginBlobs

			val inputs = ArrayList<PackObjectInput>(reachableWithPaths.size)
			for ((h, pathAndOrder) in reachableWithPaths) {
				val obj = session.objectStore.get(h) ?: continue
				inputs += PackObjectInput(
					hash = obj.hash,
					type = obj.type,
					encoding = obj.encoding,
					bytes = obj.bytes,
					pathKey = pathAndOrder.first,
					commitOrder = pathAndOrder.second,
				)
			}
			val packed = PackFileV3Writer.write(
				inputs,
				compressionLevel = ZstdFrameCodec.LEVEL_REPACK,
				frameTargetBytes = PackFileV3.REPACK_FRAME_TARGET_BYTES,
			)
			progress(0.6)

			val entries = ArrayList<ArchiveSourceEntry>()
			// Copy all non-pack, non-loose, non-history-index, non-refs, non-plugins entries verbatim
			val zip = session.zipFile
			for (ze in zip.entries()) {
				if (ze.isDirectory) continue
				val name = ze.name
				if (name == ProjectArchive.MANIFEST ||
					name == HISTORY_INDEX ||
					name == REFS_HEAD ||
					name.startsWith(OBJECTS_PACK_PREFIX) ||
					name.startsWith(OBJECTS_LOOSE_PREFIX) ||
					name.startsWith(REFS_HEADS_PREFIX) ||
					name.startsWith(REFS_TAGS_PREFIX) ||
					name == REFS_REFLOG ||
					name == ProjectEmbeddedPlugins.PLUGINS_INDEX ||
					(name.startsWith(ProjectEmbeddedPlugins.PLUGINS_PREFIX) && name.endsWith(ProjectEmbeddedPlugins.PLUGIN_BLOB_EXTENSION))
				) continue
				entries += ArchiveSourceEntry.ZipCopy(name, zip, name, session)
			}
			for (blobPath in keptPluginBlobPaths.sorted()) {
				entries += ArchiveSourceEntry.ZipCopy(blobPath, zip, blobPath, session)
			}
			if (keptDescriptors.isNotEmpty()) {
				entries += ArchiveSourceEntry.Bytes(
					ProjectEmbeddedPlugins.PLUGINS_INDEX,
					ProjectEmbeddedPlugins.encodeIndex(keptDescriptors),
				)
			}
			entries += ArchiveSourceEntry.Bytes("${OBJECTS_PACK_PREFIX}pack-${packed.packId}.p2lp", packed.packBytes)
			entries += ArchiveSourceEntry.Bytes("${OBJECTS_PACK_PREFIX}pack-${packed.packId}.p2li", packed.indexBytes)
			entries += ArchiveSourceEntry.Bytes(HISTORY_INDEX, encodeHistoryIndex(keptCommits))

			val keptIds = keptCommits.map { it.id }.toSet()
			val updatedRefs = session.refs.copy(
				branches = session.refs.branches.filterValues { it in keptIds },
				tags = session.refs.tags.filterValues { it in keptIds },
			)
			entries += encodeRefsEntries(updatedRefs, keptCommits.map { it.id })

			val reqCaps = LinkedHashSet(session.manifest.requiredCapabilities)
			reqCaps.remove(ProjectCapabilities.PACK_ZSTD_V1)
			reqCaps.remove(ProjectCapabilities.PACK_DEFLATE_V1)
			if (packed.usesZstd) reqCaps.add(ProjectCapabilities.PACK_ZSTD_V1)
			if (packed.usesDeflate) reqCaps.add(ProjectCapabilities.PACK_DEFLATE_V1)

			val optCaps = LinkedHashSet(session.manifest.optionalCapabilities)
			if (keptDescriptors.isNotEmpty()) {
				optCaps.add(ProjectCapabilities.EMBEDDED_PLUGINS_V1)
			} else {
				optCaps.remove(ProjectCapabilities.EMBEDDED_PLUGINS_V1)
			}

			// Write to a sibling temp file, verify, close session in beforeReplace, then atomically replace target (Windows lock safety).
			writeStoredArchive(
				target = path,
				projectId = session.manifest.projectId,
				entries = entries,
				requiredCapabilities = reqCaps,
				optionalCapabilities = optCaps,
				schemaRegistry = session.manifest.schemaRegistry,
				pluginReferences = reachablePluginRefs,
				progress = { p -> progress(0.6 + 0.4 * p) },
				beforeReplace = { session.close() },
			)
		} finally {
			runCatching { session.close() }
		}
		val afterSize = Files.size(path)
		val stats = requireNotNull(inspectStats(path)) { "Failed to inspect repacked archive" }
		val gcResult = ProjectGcResult(
			removedObjects = removedObjects,
			reclaimedBytes = (beforeSize - afterSize).coerceAtLeast(0L),
			beforeBytes = beforeSize,
			afterBytes = afterSize,
		)
		return stats to gcResult
	}

	internal fun sanitizeRefName(name: String): String =
		name.replace(Regex("[^A-Za-z0-9._/-]"), "_").trim('/')

	internal fun measureBytes(bytes: ByteArray): ProjectArchive.Digest {
		val crc = CRC32().apply { update(bytes) }.value
		val sha = PackFileV3.sha256Hex(bytes)
		return ProjectArchive.Digest(sha, crc, bytes.size.toLong())
	}

	private fun measureStream(input: java.io.InputStream, output: java.io.OutputStream, buf: ByteArray = ByteArray(1 shl 16)): ProjectArchive.Digest {
		val md = MessageDigest.getInstance("SHA-256")
		val crc = CRC32()
		var size = 0L
		while (true) {
			val n = input.read(buf)
			if (n < 0) break
			size += n
			md.update(buf, 0, n)
			crc.update(buf, 0, n)
			output.write(buf, 0, n)
		}
		return ProjectArchive.Digest(HexFormat.of().formatHex(md.digest()), crc.value, size)
	}

	internal fun atomicMoveWithRetry(from: Path, to: Path) {
		var attempt = 0
		while (true) {
			try {
				try {
					Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
				} catch (_: java.nio.file.AtomicMoveNotSupportedException) {
					Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
				}
				break
			} catch (denied: java.nio.file.AccessDeniedException) {
				if (++attempt >= 6) throw denied
				Thread.sleep(100L * attempt)
			}
		}
	}
}

/**
 * Lazy `ZipFile`-based read session for a Project Format v3 archive.
 * Does NOT extract the ZIP on open; reads only `manifest.json`, `refs/`, `history/index.p2li`,
 * and packfile `.p2li` indices. Historical snapshots, packfile frames, rasters, and rig objects
 * are fetched on demand.
 */
internal class V3ArchiveSession private constructor(
	val archivePath: Path,
	internal val zipFile: ZipFile,
	internal val channel: FileChannel,
	internal val storedIndex: ZipStoredEntryIndex,
	val manifest: ProjectManifestV3,
	val refs: ProjectRefsState,
	val nodeOrder: List<String>,
	val commits: List<ProjectFormatV3.CommitRecord>,
	private val packReaders: List<PackFileV3Reader>,
	val packEntryPairs: List<Pair<String, String>>,
) : AutoCloseable {
	private val commitById = commits.associateBy { it.id }
	private val treeBySnapshotHash = commits.associate { it.snapshotHash to it.treeHash }
	private val treeBySnapshotKey = commits.associate { WorkspaceStore.snapshotKey(it.snapshotHash) to it.treeHash }
	val objectStore: CompositeV3ObjectStore = CompositeV3ObjectStore(packReaders, ::readLooseObject)

	/** Creates a fresh overlay store reading from this session's packs without mutating [objectStore]. */
	fun createOverlayStore(): CompositeV3ObjectStore = CompositeV3ObjectStore(packReaders, ::readLooseObject)

	@Volatile
	private var closed = false
	private var cachedEmbeddedPlugins: List<EmbeddedPluginDescriptor>? = null

	val isClosed: Boolean get() = closed

	/**
	 * Lazily reads `plugins/index.json` (tiny metadata) on first call without reading any `.p2lplugin` blobs.
	 */
	@Synchronized
	fun listEmbeddedPlugins(): List<EmbeddedPluginDescriptor> {
		check(!closed) { "V3ArchiveSession is closed" }
		cachedEmbeddedPlugins?.let { return it }
		val entry = zipFile.getEntry(ProjectEmbeddedPlugins.PLUGINS_INDEX)
		val parsed = if (entry == null) {
			emptyList()
		} else {
			ProjectEmbeddedPlugins.decodeIndex(zipFile.getInputStream(entry).use { it.readBytes() })
		}
		cachedEmbeddedPlugins = parsed
		return parsed
	}

	@Synchronized
	fun findEmbeddedPlugin(pluginReference: JsonObject): EmbeddedPluginDescriptor? {
		val refSha = ProjectEmbeddedPlugins.extractReferenceSha256(pluginReference)
		val refId = ProjectEmbeddedPlugins.extractReferenceId(pluginReference)
		val refVersion = ProjectEmbeddedPlugins.extractReferenceVersion(pluginReference)
		val all = listEmbeddedPlugins()
		if (refSha != null) {
			all.firstOrNull { it.sha256.lowercase() == refSha }?.let { return it }
		}
		if (refId != null && refVersion != null) {
			all.firstOrNull { it.pluginId == refId && it.version == refVersion }?.let { return it }
		}
		return null
	}

	/** Reads an embedded plugin blob (`plugins/<sha256>.p2lplugin`) lazily on demand. */
	@Synchronized
	fun openEmbeddedPluginBytes(sha256: String): ByteArray? {
		check(!closed) { "V3ArchiveSession is closed" }
		val normalized = sha256.lowercase()
		if (!ProjectEmbeddedPlugins.isValidSha256(normalized)) return null
		val entryPath = ProjectEmbeddedPlugins.entryPathForSha256(normalized)
		return readEntryBytes(entryPath)
	}

	/** Extracts an embedded plugin blob (`plugins/<sha256>.p2lplugin`) to [target] lazily on demand. */
	@Synchronized
	fun extractEmbeddedPlugin(sha256: String, target: Path): Boolean {
		check(!closed) { "V3ArchiveSession is closed" }
		val normalized = sha256.lowercase()
		if (!ProjectEmbeddedPlugins.isValidSha256(normalized)) return false
		val entryPath = ProjectEmbeddedPlugins.entryPathForSha256(normalized)
		return copyEntryToFile(entryPath, target)
	}

	fun treeHashForSnapshotHash(snapshotHash: String): String? = treeBySnapshotHash[snapshotHash]
	fun treeHashForSnapshotKey(snapshotKey: String): String? = treeBySnapshotKey[snapshotKey]
	fun treeHashForNodeId(nodeId: String): String? = commitById[nodeId]?.treeHash

	@Synchronized
	fun readSnapshotByTreeHash(treeHash: String): JsonObject {
		check(!closed) { "V3ArchiveSession is closed" }
		return MerkleTreeV3.readSnapshot(treeHash, objectStore)
	}

	@Synchronized
	fun readSnapshotByKey(snapshotKey: String): JsonObject? {
		check(!closed) { "V3ArchiveSession is closed" }
		val treeHash = treeBySnapshotKey[snapshotKey] ?: return null
		return MerkleTreeV3.readSnapshot(treeHash, objectStore)
	}

	/**
	 * Lock-free exact-size read for `STORED` entries via positional `FileChannel.read` (`pread`),
	 * falling back to synchronized `ZipFile` streaming only for compressed entries.
	 */
	fun readStoredOrEntryBytes(entryName: String): ByteArray? {
		check(!closed) { "V3ArchiveSession is closed" }
		storedIndex.readBytes(entryName)?.let { return it }
		return readEntryBytes(entryName)
	}

	@Synchronized
	fun readEntryBytes(entryName: String): ByteArray? {
		check(!closed) { "V3ArchiveSession is closed" }
		val entry = zipFile.getEntry(entryName) ?: return null
		return zipFile.getInputStream(entry).use { it.readBytes() }
	}

	@Synchronized
	fun copyEntryToFile(entryName: String, dst: Path): Boolean {
		check(!closed) { "V3ArchiveSession is closed" }
		val entry = zipFile.getEntry(entryName) ?: return false
		Files.createDirectories(dst.parent)
		zipFile.getInputStream(entry).use { input ->
			Files.copy(input, dst, StandardCopyOption.REPLACE_EXISTING)
		}
		return true
	}

	@Synchronized
	fun hasEntry(entryName: String): Boolean {
		check(!closed) { "V3ArchiveSession is closed" }
		return zipFile.getEntry(entryName) != null
	}

	@Synchronized
	fun listEntriesWithPrefix(prefix: String): List<String> {
		check(!closed) { "V3ArchiveSession is closed" }
		val out = ArrayList<String>()
		for (e in zipFile.entries()) {
			if (!e.isDirectory && e.name.startsWith(prefix)) out.add(e.name)
		}
		return out
	}

	@Synchronized
	fun diffNodes(baseNodeId: String, tipNodeId: String): MerkleTreeDiff? {
		check(!closed) { "V3ArchiveSession is closed" }
		val baseTree = commitById[baseNodeId]?.treeHash ?: return null
		val tipTree = commitById[tipNodeId]?.treeHash ?: return null
		return MerkleTreeV3.diffTrees(baseTree, tipTree, objectStore)
	}

	@Synchronized
	fun allObjectHashes(): Set<String> {
		val all = LinkedHashSet<String>()
		for (reader in packReaders) all.addAll(reader.index.allHashes())
		for (e in zipFile.entries()) {
			if (!e.isDirectory && e.name.startsWith(ProjectFormatV3.OBJECTS_LOOSE_PREFIX) && e.name.endsWith(".p2lo")) {
				val hash = e.name.substringAfterLast('/').removeSuffix(".p2lo")
				if (hash.length == 64) all.add(hash)
			}
		}
		return all
	}

	fun storageStats(): ProjectStorageStats? = ProjectFormatV3.inspectStats(archivePath)

	private fun readLooseObject(hash: String): V3Object? {
		if (hash.length != 64) return null
		val name = "${ProjectFormatV3.OBJECTS_LOOSE_PREFIX}${hash.substring(0, 2)}/$hash.p2lo"
		val bytes = readEntryBytes(name) ?: return null
		if (bytes.size < 6) return null
		val hdr = ByteBuffer.wrap(bytes, 0, 6).order(java.nio.ByteOrder.BIG_ENDIAN)
		val type = PackObjectType.fromCode(hdr.get())
		val enc = PackObjectEncoding.fromCode(hdr.get())
		val len = hdr.int
		require(len + 6 == bytes.size) { "Corrupt loose object: $hash" }
		return V3Object(hash, type, enc, bytes.copyOfRange(6, bytes.size))
	}

	@Synchronized
	override fun close() {
		if (closed) return
		closed = true
		io.github.psd2live.document.RigObjects.removeSource(this)
		packReaders.forEach { runCatching { it.close() } }
		runCatching { channel.close() }
		runCatching { zipFile.close() }
	}

	companion object {
		private val json = Json { ignoreUnknownKeys = true }

		fun open(path: Path): V3ArchiveSession = open(path, null, null)

		fun open(
			path: Path,
			preopenedZip: ZipFile?,
			preopenedManifestJson: JsonObject?,
		): V3ArchiveSession {
			val normalized = path.toAbsolutePath().normalize()
			val zip = preopenedZip ?: ZipFile(normalized.toFile())
			var channel: FileChannel? = null
			val readers = ArrayList<PackFileV3Reader>()
			try {
				val manifestJson = preopenedManifestJson ?: run {
					val manifestEntry = requireNotNull(zip.getEntry(ProjectArchive.MANIFEST)) { "Missing manifest.json" }
					json.parseToJsonElement(zip.getInputStream(manifestEntry).use { it.readBytes().decodeToString() }).jsonObject
				}
				val manifest = ProjectManifestV3.fromJson(manifestJson)
				ProjectVersionGovernance.validate(manifest)

				// Validate entry inventory completeness (fast metadata check, no full read!).
				// Non-authoritative cache/ entries may be deleted externally without invalidating the archive.
				val entryNames = HashSet<String>()
				for (e in zip.entries()) {
					if (!e.isDirectory && e.name != ProjectArchive.MANIFEST) entryNames.add(e.name)
				}
				val authoritativeActual = entryNames.filterNotTo(HashSet()) { it.startsWith("cache/") }
				val authoritativeManifest = manifest.files.keys.filterNotTo(HashSet()) { it.startsWith("cache/") }
				require(authoritativeActual == authoritativeManifest) { "Project v3 inventory mismatch" }

				val (refs, nodeOrder) = ProjectFormatV3.readRefs(zip)
				val indexEntry = requireNotNull(zip.getEntry(ProjectFormatV3.HISTORY_INDEX)) { "Missing ${ProjectFormatV3.HISTORY_INDEX}" }
				val commits = ProjectFormatV3.decodeHistoryIndex(zip.getInputStream(indexEntry).use { it.readBytes() })

				channel = FileChannel.open(normalized, StandardOpenOption.READ)
				val storedIndex = ZipStoredEntryLocator.buildIndex(channel)

				val packPairs = ArrayList<Pair<String, String>>()
				val packEntries = entryNames.filter { it.startsWith(ProjectFormatV3.OBJECTS_PACK_PREFIX) && it.endsWith(".p2lp") }.sorted()
				for (packName in packEntries) {
					val idxName = packName.removeSuffix(".p2lp") + ".p2li"
					packPairs += packName to idxName
					readers += PackFileV3Reader.fromZip(zip, channel, storedIndex, packName, idxName)
				}

				return V3ArchiveSession(normalized, zip, channel, storedIndex, manifest, refs, nodeOrder, commits, readers, packPairs)
			} catch (failure: Throwable) {
				readers.forEach { runCatching { it.close() } }
				runCatching { channel?.close() }
				runCatching { zip.close() }
				throw failure
			}
		}
	}
}

/**
 * Crash-safe Write-Ahead Log (`refs/WAL`) for the local working store.
 * Every commit appends one CRC32-verified NDJSON line; on abnormal termination, recovery replays
 * all valid records and ignores any half-written trailing line.
 */
internal object ProjectWal {
	const val RELATIVE_PATH = "refs/WAL"
	private val json = Json { ignoreUnknownKeys = true }

	data class WalRecord(
		val headNodeId: String,
		val nodeId: String,
		val parentId: String?,
		val revisionId: String,
		val snapshotHash: String,
		val summary: String,
		val actor: String,
		val taskId: String?,
		val createdAt: String,
	)

	fun append(projectDir: Path, record: WalRecord) {
		val walPath = projectDir.resolve(RELATIVE_PATH)
		Files.createDirectories(walPath.parent)
		val payload = buildJsonObject {
			put("headNodeId", record.headNodeId)
			put("nodeId", record.nodeId)
			record.parentId?.let { put("parentId", it) }
			put("revisionId", record.revisionId)
			put("snapshotHash", record.snapshotHash)
			put("summary", record.summary)
			put("actor", record.actor)
			record.taskId?.let { put("taskId", it) }
			put("createdAt", record.createdAt)
		}.toString()
		val crc = CRC32().apply { update(payload.encodeToByteArray()) }.value
		val line = "$crc|$payload\n"
		Files.writeString(
			walPath,
			line,
			StandardOpenOption.CREATE,
			StandardOpenOption.APPEND,
			StandardOpenOption.WRITE,
		)
	}

	fun readValidRecords(projectDir: Path): List<WalRecord> {
		val walPath = projectDir.resolve(RELATIVE_PATH)
		if (!Files.isRegularFile(walPath)) return emptyList()
		val allBytes = Files.readAllBytes(walPath)
		val records = ArrayList<WalRecord>()
		var lineStart = 0
		val decoder = Charsets.UTF_8.newDecoder()
			.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
			.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
		while (lineStart < allBytes.size) {
			var lineEnd = lineStart
			while (lineEnd < allBytes.size && allBytes[lineEnd] != '\n'.code.toByte()) {
				lineEnd++
			}
			val nextStart = if (lineEnd < allBytes.size) lineEnd + 1 else allBytes.size
			if (lineEnd > lineStart && allBytes[lineEnd - 1] == '\r'.code.toByte()) {
				lineEnd--
			}
			val lineLen = lineEnd - lineStart
			if (lineLen == 0) {
				lineStart = nextStart
				continue
			}
			var sep = -1
			for (i in lineStart until lineEnd) {
				if (allBytes[i] == '|'.code.toByte()) {
					sep = i
					break
				}
			}
			if (sep <= lineStart) break // Truncated crash line
			val expectedCrc = runCatching {
				String(allBytes, lineStart, sep - lineStart, Charsets.US_ASCII).toLong()
			}.getOrNull() ?: break
			val payloadOffset = sep + 1
			val payloadLen = lineEnd - payloadOffset
			val actualCrc = CRC32().apply { update(allBytes, payloadOffset, payloadLen) }.value
			if (actualCrc != expectedCrc) break // Corrupt/partial trailing line (including truncated multi-byte UTF-8)
			val payload = runCatching {
				decoder.reset()
				decoder.decode(ByteBuffer.wrap(allBytes, payloadOffset, payloadLen)).toString()
			}.getOrNull() ?: break
			val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: break
			records += WalRecord(
				headNodeId = obj["headNodeId"]?.jsonPrimitive?.contentOrNull ?: break,
				nodeId = obj["nodeId"]?.jsonPrimitive?.contentOrNull ?: break,
				parentId = obj["parentId"]?.jsonPrimitive?.contentOrNull,
				revisionId = obj["revisionId"]?.jsonPrimitive?.contentOrNull ?: break,
				snapshotHash = obj["snapshotHash"]?.jsonPrimitive?.contentOrNull ?: break,
				summary = obj["summary"]?.jsonPrimitive?.contentOrNull ?: break,
				actor = obj["actor"]?.jsonPrimitive?.contentOrNull ?: break,
				taskId = obj["taskId"]?.jsonPrimitive?.contentOrNull,
				createdAt = obj["createdAt"]?.jsonPrimitive?.contentOrNull ?: break,
			)
			lineStart = nextStart
		}
		return records
	}

	fun truncate(projectDir: Path) {
		Files.deleteIfExists(projectDir.resolve(RELATIVE_PATH))
	}
}
