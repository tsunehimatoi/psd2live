/**
 * Project Format v3 STORED-ZIP container engine, archive locking, refs/history codecs, and delegators.
 */
package io.github.psd2live.project

import io.github.psd2live.AppVersion
import io.github.psd2live.history.WorkspaceHistoryNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.CRC32
import java.util.zip.ZipFile

internal val v3Json: Json = Json { ignoreUnknownKeys = true }
internal val v3PrettyJson: Json = Json { ignoreUnknownKeys = true; prettyPrint = true }

/**
 * Project Format v3 container engine:
 * - Outer ZIP in `STORED` mode (zero double compression, O(1) seekable access).
 * - Seekable Zstd packfiles (`objects/pack/pack-*.p2lp` + `.p2li`).
 * - Fine-grained Merkle Tree snapshots + 64-entry chunked journal.
 * - Precomputed `history/index.p2li` and `refs/` for O(HEAD) cold open.
 * - Incremental save (reuses existing packfiles verbatim) + auto-repack when packCount > 8 or looseRatio > 20%.
 */
object ProjectFormatV3 {
	const val VERSION = ProjectManifestV3.CURRENT_CONTAINER_VERSION
	const val AUTO_REPACK_MAX_PACKS = 8
	const val AUTO_COMPACT_MAX_DEAD_RATIO = 0.20
	const val AUTO_COMPACT_MIN_DEAD_BYTES = 1L * 1024 * 1024
	const val HISTORY_INDEX = "history/index.p2li"
	const val REFS_HEAD = "refs/HEAD"
	const val REFS_HEADS_PREFIX = "refs/heads/"
	const val REFS_TAGS_PREFIX = "refs/tags/"
	const val REFS_REFLOG = "refs/reflog.json"
	const val OBJECTS_PACK_PREFIX = "objects/pack/"
	const val OBJECTS_LOOSE_PREFIX = "objects/loose/"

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
				manifestBytes = v3PrettyJson.encodeToString(JsonElement.serializer(), manifest.toJson()).encodeToByteArray()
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
			withArchiveWriteLock(destination) {
				beforeReplace()
				atomicMoveWithRetry(temporary, destination)
			}
		} finally {
			Files.deleteIfExists(temporary)
		}
	}

	/**
	 * Fixed-size striped read/write locks keyed by normalized archive path so concurrent read-only
	 * inspections (`inspectStats`) never race with or truncate an active in-place append or atomic replace.
	 */
	private val archivePathLocks = Array(64) { ReentrantReadWriteLock() }

	fun archiveLockFor(path: Path): ReentrantReadWriteLock {
		val normalized = path.toAbsolutePath().normalize()
		val slot = (normalized.hashCode() and Int.MAX_VALUE) % archivePathLocks.size
		return archivePathLocks[slot]
	}

	inline fun <T> withArchiveWriteLock(path: Path, block: () -> T): T {
		val lock = archiveLockFor(path).writeLock()
		lock.lock()
		try {
			return block()
		} finally {
			lock.unlock()
		}
	}

	inline fun <T> withArchiveReadLock(path: Path, block: () -> T): T {
		val lock = archiveLockFor(path).readLock()
		lock.lock()
		try {
			return block()
		} finally {
			lock.unlock()
		}
	}

	fun appendJournalPath(archivePath: Path): Path {
		val normalized = archivePath.toAbsolutePath().normalize()
		return normalized.resolveSibling(".${normalized.fileName}.p2l-append-journal")
	}

	/**
	 * Determines whether an incremental save to [existingSession]'s archive can append directly to the
	 * tail of the existing `STORED` ZIP (O(delta) write, zero copy of unchanged entries) while keeping
	 * dead space within compaction bounds.
	 */
	fun canAppendInPlace(
		existingSession: V3ArchiveSession,
		entries: List<ArchiveSourceEntry>,
		maxDeadRatio: Double = AUTO_COMPACT_MAX_DEAD_RATIO,
		minDeadBytes: Long = AUTO_COMPACT_MIN_DEAD_BYTES,
	): Boolean = canAppendV3InPlace(existingSession, entries, maxDeadRatio, minDeadBytes)

	/**
	 * Performs an O(delta) Append-Only ZIP incremental save on [target]:
	 * - Unchanged `STORED` entries remain untouched at their existing byte offsets (zero copy).
	 * - New and modified entries are appended after the previous EOF, followed by a new `manifest.json`,
	 *   a complete new Central Directory referencing both reused and appended entries, and a new EOCD.
	 * - Never overwrites any previously committed bytes; a sibling crash-recovery journal (plus EOCD
	 *   tail-scan fallback) truncates interrupted appends cleanly back to the previous valid ZIP.
	 */
	fun appendStoredArchive(
		target: Path,
		projectId: String,
		existingSession: V3ArchiveSession,
		entries: List<ArchiveSourceEntry>,
		requiredCapabilities: Set<String>,
		optionalCapabilities: Set<String>,
		schemaRegistry: Map<String, Int>,
		pluginReferences: Collection<JsonObject> = emptyList(),
		verify: Boolean = true,
		progress: (Double) -> Unit = {},
		beforeAppend: () -> Unit = {},
	) = appendV3StoredArchive(
		target = target,
		projectId = projectId,
		existingSession = existingSession,
		entries = entries,
		requiredCapabilities = requiredCapabilities,
		optionalCapabilities = optionalCapabilities,
		schemaRegistry = schemaRegistry,
		pluginReferences = pluginReferences,
		verify = verify,
		progress = progress,
		beforeAppend = beforeAppend,
	)

	/**
	 * Resolves the effective committed end offset of an archive strictly read-only, without acquiring a write
	 * lock, truncating [path], or deleting its sibling `.p2l-append-journal`.
	 * Returns `null` when the archive is already valid at EOF or no earlier committed boundary exists.
	 */
	fun findCommittedArchiveEndReadOnly(path: Path): Long? = findCommittedV3ArchiveEndReadOnly(path)

	/**
	 * Reads `manifest.json` bytes strictly read-only without mutating [path] or deleting any append journal,
	 * even when an interrupted append left uncommitted trailing bytes past the last committed EOCD.
	 */
	fun readManifestBytesReadOnly(path: Path): ByteArray? = readV3ManifestBytesReadOnly(path)

	/**
	 * Copies the committed prefix `[0, committedEnd)` of [path] into an isolated temporary file in the system
	 * temp directory so read-only inspection can open it with `ZipFile`/`V3ArchiveSession` without mutating
	 * [path], its parent directory, or any sibling `.p2l-append-journal`. Caller is responsible for deletion.
	 */
	fun copyCommittedPrefixToTempFile(path: Path, committedEnd: Long): Path =
		copyV3CommittedPrefixToTempFile(path, committedEnd)

	/**
	 * Recovers an archive left with partial trailing bytes after an interrupted Append-Only ZIP save.
	 * Uses the sibling `.p2l-append-journal` for O(1) rollback when present, and falls back to scanning
	 * backwards for the last valid PSD2Live EOCD/Central Directory when no journal exists.
	 * Returns `true` if the archive was truncated back to its previous committed state.
	 */
	fun recoverInterruptedAppendIfNeeded(path: Path): Boolean = recoverInterruptedV3AppendIfNeeded(path)

	fun encodeHistoryIndex(records: List<CommitRecord>): ByteArray = buildJsonObject {
		put("version", 1)
		putJsonArray("commits") { records.forEach { add(it.toJson()) } }
	}.toString().encodeToByteArray()

	fun decodeHistoryIndex(bytes: ByteArray): List<CommitRecord> {
		val obj = v3Json.parseToJsonElement(bytes.decodeToString()).jsonObject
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
		val headObj = v3Json.parseToJsonElement(zip.getInputStream(headEntry).use { it.readBytes().decodeToString() }).jsonObject
		val headNodeId = headObj.getValue("headNodeId").jsonPrimitive.content
		val currentBranch = headObj["currentBranch"]?.jsonPrimitive?.contentOrNull
		val nodeOrder = headObj["nodeOrder"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

		val branches = LinkedHashMap<String, String>()
		val tags = LinkedHashMap<String, String>()
		for (entry in zip.entries()) {
			if (entry.isDirectory) continue
			when {
				entry.name.startsWith(REFS_HEADS_PREFIX) && entry.name.endsWith(".json") -> {
					val obj = v3Json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
					branches[obj.getValue("name").jsonPrimitive.content] = obj.getValue("nodeId").jsonPrimitive.content
				}
				entry.name.startsWith(REFS_TAGS_PREFIX) && entry.name.endsWith(".json") -> {
					val obj = v3Json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
					tags[obj.getValue("name").jsonPrimitive.content] = obj.getValue("nodeId").jsonPrimitive.content
				}
			}
		}
		val reflog = zip.getEntry(REFS_REFLOG)?.let { entry ->
			val obj = v3Json.parseToJsonElement(zip.getInputStream(entry).use { it.readBytes().decodeToString() }).jsonObject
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

	/** Inspects storage statistics of a v3 (or legacy) `.psd2live` archive without mutating or extracting it. */
	fun inspectStats(path: Path): ProjectStorageStats? = inspectV3Stats(path)

	/**
	 * Consolidates all packfiles and loose objects in a v3 archive into a single high-compression
	 * packfile (Zstd level 9). If [keepNodeIds] is non-null, prunes commits not in [keepNodeIds] and
	 * garbage-collects unreachable objects.
	 */
	fun repackOrGc(
		path: Path,
		keepNodeIds: Set<String>? = null,
		progress: (Double) -> Unit = {},
	): Pair<ProjectStorageStats, ProjectGcResult> = repackOrGcV3(path, keepNodeIds, progress)

	/**
	 * Strips disposable acceleration caches (`cache/`) from a v3 archive without touching authored state,
	 * embedded plugins, or persisted history.
	 */
	fun clearCache(path: Path, progress: (Double) -> Unit = {}): ProjectStorageStats = clearV3Cache(path, progress)

	fun sanitizeRefName(name: String): String =
		name.replace(Regex("[^A-Za-z0-9._/-]"), "_").trim('/')

	fun measureBytes(bytes: ByteArray): ProjectArchive.Digest {
		val crc = CRC32().apply { update(bytes) }.value
		val sha = PackFileV3.sha256Hex(bytes)
		return ProjectArchive.Digest(sha, crc, bytes.size.toLong())
	}

	internal fun measureStream(input: InputStream, output: OutputStream, buf: ByteArray = ByteArray(1 shl 16)): ProjectArchive.Digest {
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

	fun atomicMoveWithRetry(from: Path, to: Path) {
		var attempt = 0
		while (true) {
			try {
				try {
					Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
				} catch (_: AtomicMoveNotSupportedException) {
					Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
				}
				break
			} catch (denied: AccessDeniedException) {
				if (++attempt >= 6) throw denied
				Thread.sleep(100L * attempt)
			}
		}
	}
}
