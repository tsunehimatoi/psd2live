package io.github.psd2live.project

import io.github.psd2live.AppVersion
import io.github.psd2live.document.RigObjects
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
import java.nio.ByteOrder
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
	const val AUTO_COMPACT_MAX_DEAD_RATIO = 0.20
	const val AUTO_COMPACT_MIN_DEAD_BYTES = 1L * 1024 * 1024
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
	private val archivePathLocks = Array(64) { java.util.concurrent.locks.ReentrantReadWriteLock() }

	private fun archiveLockFor(path: Path): java.util.concurrent.locks.ReentrantReadWriteLock {
		val normalized = path.toAbsolutePath().normalize()
		val slot = (normalized.hashCode() and Int.MAX_VALUE) % archivePathLocks.size
		return archivePathLocks[slot]
	}

	internal inline fun <T> withArchiveWriteLock(path: Path, block: () -> T): T {
		val lock = archiveLockFor(path).writeLock()
		lock.lock()
		try {
			return block()
		} finally {
			lock.unlock()
		}
	}

	internal inline fun <T> withArchiveReadLock(path: Path, block: () -> T): T {
		val lock = archiveLockFor(path).readLock()
		lock.lock()
		try {
			return block()
		} finally {
			lock.unlock()
		}
	}

	internal fun appendJournalPath(archivePath: Path): Path {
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
	): Boolean {
		if (existingSession.isClosed || !Files.isRegularFile(existingSession.archivePath)) return false
		val prevSize = runCatching { Files.size(existingSession.archivePath) }.getOrDefault(0L)
		if (prevSize < 22L) return false

		var liveBytes = 0L
		var newAppendBytes = 0L
		for (entry in entries) {
			if (entry.name == ProjectArchive.MANIFEST) continue
			when (entry) {
				is ArchiveSourceEntry.ZipCopy -> {
					if (entry.sourceSession !== existingSession || entry.entryName != entry.name) return false
					val meta = existingSession.storedIndex.meta(entry.entryName) ?: return false
					if (existingSession.manifest.files[entry.entryName] == null) return false
					liveBytes += meta.size + 30L + entry.name.encodeToByteArray().size
				}
				is ArchiveSourceEntry.Bytes -> {
					val entrySize = entry.data.size.toLong()
					val headerSize = 30L + entry.name.encodeToByteArray().size
					liveBytes += entrySize + headerSize
					val meta = existingSession.storedIndex.meta(entry.name)
					val existingSha = existingSession.manifest.files[entry.name]
					val canReuse = meta != null && existingSha != null && meta.size == entrySize &&
						measureBytes(entry.data).let { it.sha256 == existingSha && it.crc == meta.crc }
					if (!canReuse) {
						newAppendBytes += entrySize + headerSize
					}
				}
				is ArchiveSourceEntry.FilePath -> {
					val entrySize = runCatching { Files.size(entry.path) }.getOrDefault(0L)
					val headerSize = 30L + entry.name.encodeToByteArray().size
					liveBytes += entrySize + headerSize
					newAppendBytes += entrySize + headerSize
				}
			}
		}
		// Account for manifest.json + Central Directory + EOCD overhead
		val estimatedMetaOverhead = (entries.size + 1) * 160L + 4096L
		liveBytes += estimatedMetaOverhead
		val projectedSize = prevSize + newAppendBytes + estimatedMetaOverhead
		val deadBytes = (projectedSize - liveBytes).coerceAtLeast(0L)
		if (deadBytes < minDeadBytes) return true
		val deadRatio = if (projectedSize > 0L) deadBytes.toDouble() / projectedSize.toDouble() else 0.0
		return deadRatio <= maxDeadRatio
	}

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
	) {
		val destination = target.toAbsolutePath().normalize()
		require(destination == existingSession.archivePath) {
			"Append-only save target must match open session archive"
		}
		val sorted = entries.filter { it.name != ProjectArchive.MANIFEST }.sortedBy { it.name }
		val seenNames = HashSet<String>(sorted.size)
		for (e in sorted) require(seenNames.add(e.name)) { "Duplicate v3 archive entry: ${e.name}" }

		// Snapshot existing entry metadata in memory before beforeAppend() closes existingSession.
		val existingMeta = HashMap<String, StoredZipEntryMeta>(existingSession.storedIndex.entryNames.size)
		for (name in existingSession.storedIndex.entryNames) {
			existingSession.storedIndex.meta(name)?.let { existingMeta[name] = it }
		}
		val existingShas = HashMap<String, String>(existingSession.manifest.files)

		// Pre-measure Bytes entries so unchanged ones can be reused in-place.
		val premeasuredBytes = HashMap<String, ProjectArchive.Digest>()
		for (entry in sorted) {
			if (entry is ArchiveSourceEntry.Bytes) {
				premeasuredBytes[entry.name] = measureBytes(entry.data)
			}
		}

		withArchiveWriteLock(destination) {
			beforeAppend()

			val prevSize = Files.size(destination)
			require(prevSize >= 22L) { "Cannot append to truncated archive: $destination" }
			val tailLen = minOf(prevSize, 64L).toInt()
			val prevTail = ByteArray(tailLen)
			FileChannel.open(destination, StandardOpenOption.READ).use { ch ->
				ZipStoredEntryLocator.readFully(ch, prevSize - tailLen, prevTail)
			}
			val prevTailCrc = CRC32().apply { update(prevTail) }.value
			val journalPath = appendJournalPath(destination)
			val journalBytes = buildJsonObject {
				put("version", 1)
				put("prevSize", prevSize)
				put("tailLen", tailLen)
				put("prevTailCrc", prevTailCrc)
			}.toString().encodeToByteArray()
			FileChannel.open(
				journalPath,
				StandardOpenOption.CREATE,
				StandardOpenOption.TRUNCATE_EXISTING,
				StandardOpenOption.WRITE,
			).use { jch ->
				val buf = ByteBuffer.wrap(journalBytes)
				while (buf.hasRemaining()) jch.write(buf)
				jch.force(true)
			}

			val totalEntries = sorted.size.coerceAtLeast(1).toDouble()
			val streamScratch = ByteArray(1 shl 18)
			try {
				val digests = LinkedHashMap<String, ProjectArchive.Digest>(sorted.size)
				val appendedDigests = LinkedHashMap<String, ProjectArchive.Digest>()
				val reusedMeta = HashMap<String, StoredZipEntryMeta>()
				lateinit var manifestBytes: ByteArray
				lateinit var manifestDigest: ProjectArchive.Digest

				FileChannel.open(destination, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
					channel.position(prevSize)
					val zip = ZipWriter(channel)
					for ((idx, entry) in sorted.withIndex()) {
						val digest = when (entry) {
							is ArchiveSourceEntry.ZipCopy -> {
								val meta = requireNotNull(existingMeta[entry.entryName]) {
									"Missing stored metadata for reused entry: ${entry.entryName}"
								}
								val knownSha = requireNotNull(existingShas[entry.entryName]) {
									"Missing manifest digest for reused entry: ${entry.entryName}"
								}
								zip.addExisting(entry.name, ZipWriter.STORED, meta.crc, meta.size, meta.size, meta.localOffset)
								reusedMeta[entry.name] = meta
								ProjectArchive.Digest(knownSha, meta.crc, meta.size)
							}
							is ArchiveSourceEntry.Bytes -> {
								val d = premeasuredBytes.getValue(entry.name)
								val meta = existingMeta[entry.name]
								val knownSha = existingShas[entry.name]
								if (meta != null && knownSha == d.sha256 && meta.size == d.size && meta.crc == d.crc) {
									zip.addExisting(entry.name, ZipWriter.STORED, meta.crc, meta.size, meta.size, meta.localOffset)
									reusedMeta[entry.name] = meta
								} else {
									zip.add(entry.name, ZipWriter.STORED, d.crc, d.size, ByteBuffer.wrap(entry.data))
									appendedDigests[entry.name] = d
								}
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
								appendedDigests[entry.name] = d
								d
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
					manifestDigest = measureBytes(manifestBytes)
					zip.add(ProjectArchive.MANIFEST, ZipWriter.STORED, manifestDigest.crc, manifestDigest.size, ByteBuffer.wrap(manifestBytes))
					appendedDigests[ProjectArchive.MANIFEST] = manifestDigest
					zip.finish()
					channel.force(true)

					if (verify) {
						verifyAppendedArchive(channel, prevSize, digests, reusedMeta, appendedDigests, manifestBytes)
						progress(0.95)
					}
				}
				Files.deleteIfExists(journalPath)
				progress(1.0)
			} catch (failure: Throwable) {
				val rolledBack = runCatching {
					FileChannel.open(destination, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
						if (ch.size() > prevSize) {
							ch.truncate(prevSize)
							ch.force(true)
						}
					}
				}.isSuccess
				if (rolledBack) {
					runCatching { Files.deleteIfExists(journalPath) }
				}
				throw failure
			}
		}
	}

	private fun verifyAppendedArchive(
		channel: FileChannel,
		prevSize: Long,
		allDigests: Map<String, ProjectArchive.Digest>,
		reusedMeta: Map<String, StoredZipEntryMeta>,
		appendedDigests: Map<String, ProjectArchive.Digest>,
		expectedManifestBytes: ByteArray,
	) {
		val index = ZipStoredEntryLocator.buildIndex(channel)
		val expectedNames = HashSet<String>(allDigests.size + 1).apply {
			addAll(allDigests.keys)
			add(ProjectArchive.MANIFEST)
		}
		require(index.entryNames == expectedNames) {
			"Appended v3 archive inventory mismatch: expected ${expectedNames.size} entries, got ${index.entryNames.size}"
		}
		for ((name, expectedMeta) in reusedMeta) {
			val actualMeta = requireNotNull(index.meta(name)) { "Missing reused entry in CD: $name" }
			require(
				actualMeta.localOffset == expectedMeta.localOffset &&
					actualMeta.size == expectedMeta.size &&
					actualMeta.crc == expectedMeta.crc
			) {
				"Reused entry CD metadata mismatch for $name"
			}
		}
		val buf = ByteArray(1 shl 16)
		for ((name, expectedDigest) in appendedDigests) {
			val actualMeta = requireNotNull(index.meta(name)) { "Missing appended entry in CD: $name" }
			require(actualMeta.localOffset >= prevSize) { "Appended entry $name has unexpected offset ${actualMeta.localOffset} < $prevSize" }
			require(actualMeta.size == expectedDigest.size && actualMeta.crc == expectedDigest.crc) {
				"Appended entry CD metadata mismatch for $name"
			}
			val (dataOffset, size) = requireNotNull(index.locate(name)) { "Cannot locate appended entry: $name" }
			require(size == expectedDigest.size) { "Appended entry size mismatch for $name" }
			val md = MessageDigest.getInstance("SHA-256")
			val crc = CRC32()
			var remaining = size
			var pos = dataOffset
			while (remaining > 0L) {
				val chunk = minOf(remaining, buf.size.toLong()).toInt()
				val bb = ByteBuffer.wrap(buf, 0, chunk)
				while (bb.hasRemaining()) {
					val n = channel.read(bb, pos)
					if (n <= 0) throw IllegalStateException("Unexpected EOF verifying appended entry $name")
					pos += n
				}
				md.update(buf, 0, chunk)
				crc.update(buf, 0, chunk)
				remaining -= chunk
			}
			val actualSha = HexFormat.of().formatHex(md.digest())
			require(actualSha == expectedDigest.sha256 && crc.value == expectedDigest.crc) {
				"Appended entry checksum mismatch for $name"
			}
		}
		val actualManifest = requireNotNull(index.readBytes(ProjectArchive.MANIFEST)) { "Missing manifest.json after append" }
		require(actualManifest.contentEquals(expectedManifestBytes)) { "Manifest bytes mismatch after append" }
	}

	/**
	 * Resolves the effective committed end offset of an archive strictly read-only, without acquiring a write
	 * lock, truncating [path], or deleting its sibling `.p2l-append-journal`.
	 * Returns `null` when the archive is already valid at EOF or no earlier committed boundary exists.
	 */
	internal fun findCommittedArchiveEndReadOnly(path: Path): Long? = withArchiveReadLock(path) {
		val normalized = path.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) return@withArchiveReadLock null
		val currentSize = Files.size(normalized)
		val journalPath = appendJournalPath(normalized)
		if (Files.isRegularFile(journalPath)) {
			val parsed = runCatching {
				val obj = json.parseToJsonElement(Files.readString(journalPath)).jsonObject
				val prevSize = obj.getValue("prevSize").jsonPrimitive.content.toLong()
				val tailLen = obj.getValue("tailLen").jsonPrimitive.int
				val prevTailCrc = obj.getValue("prevTailCrc").jsonPrimitive.content.toLong()
				Triple(prevSize, tailLen, prevTailCrc)
			}.getOrNull()
			if (parsed != null) {
				val (prevSize, tailLen, prevTailCrc) = parsed
				if (currentSize > prevSize && prevSize >= 22L && tailLen in 1..64 && prevSize >= tailLen) {
					val tail = ByteArray(tailLen)
					FileChannel.open(normalized, StandardOpenOption.READ).use { ch ->
						ZipStoredEntryLocator.readFully(ch, prevSize - tailLen, tail)
					}
					val actualCrc = CRC32().apply { update(tail) }.value
					if (actualCrc == prevTailCrc) {
						return@withArchiveReadLock prevSize
					}
				}
			}
		}
		if (runCatching { ZipFile(normalized.toFile()).use { true } }.getOrDefault(false)) {
			return@withArchiveReadLock null
		}
		findLastValidArchiveEnd(normalized)?.takeIf { it < currentSize }
	}

	/**
	 * Reads `manifest.json` bytes strictly read-only without mutating [path] or deleting any append journal,
	 * even when an interrupted append left uncommitted trailing bytes past the last committed EOCD.
	 */
	internal fun readManifestBytesReadOnly(path: Path): ByteArray? = withArchiveReadLock(path) {
		val normalized = path.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) return@withArchiveReadLock null
		val committedEnd = findCommittedArchiveEndReadOnly(normalized)
		if (committedEnd == null) {
			return@withArchiveReadLock runCatching {
				ZipFile(normalized.toFile()).use { zip ->
					val entry = zip.getEntry(ProjectArchive.MANIFEST) ?: return@use null
					zip.getInputStream(entry).use { it.readBytes() }
				}
			}.getOrNull()
		}
		readZipEntryAtEndReadOnly(normalized, committedEnd, ProjectArchive.MANIFEST)
	}

	/**
	 * Copies the committed prefix `[0, committedEnd)` of [path] into an isolated temporary file in the system
	 * temp directory so read-only inspection can open it with `ZipFile`/`V3ArchiveSession` without mutating
	 * [path], its parent directory, or any sibling `.p2l-append-journal`. Caller is responsible for deletion.
	 */
	internal fun copyCommittedPrefixToTempFile(path: Path, committedEnd: Long): Path = withArchiveReadLock(path) {
		val normalized = path.toAbsolutePath().normalize()
		val tempFile = Files.createTempFile("psd2live-ro-prefix-", ".psd2live")
		try {
			FileChannel.open(normalized, StandardOpenOption.READ).use { src ->
				FileChannel.open(
					tempFile,
					StandardOpenOption.WRITE,
					StandardOpenOption.TRUNCATE_EXISTING,
				).use { dst ->
					var pos = 0L
					var remaining = minOf(committedEnd, src.size())
					val buf = ByteBuffer.allocate(1 shl 18)
					while (remaining > 0L) {
						buf.clear()
						buf.limit(minOf(remaining, buf.capacity().toLong()).toInt())
						val read = src.read(buf, pos)
						if (read <= 0) break
						buf.flip()
						while (buf.hasRemaining()) dst.write(buf)
						pos += read
						remaining -= read
					}
				}
			}
			tempFile
		} catch (failure: Throwable) {
			runCatching { Files.deleteIfExists(tempFile) }
			throw failure
		}
	}

	private fun readZipEntryAtEndReadOnly(path: Path, logicalEnd: Long, entryName: String): ByteArray? = runCatching {
		if (logicalEnd < 22L) return@runCatching null
		FileChannel.open(path, StandardOpenOption.READ).use { ch ->
			val end = minOf(logicalEnd, ch.size())
			if (end < 22L) return@use null
			val searchLen = minOf(end, 65535L + 22L).toInt()
			val tailBuf = ByteArray(searchLen)
			ZipStoredEntryLocator.readFully(ch, end - searchLen, tailBuf)
			var eocdRel = -1
			for (i in searchLen - 22 downTo 0) {
				if (tailBuf[i] == 0x50.toByte() && tailBuf[i + 1] == 0x4b.toByte() &&
					tailBuf[i + 2] == 0x05.toByte() && tailBuf[i + 3] == 0x06.toByte()
				) {
					val commentLen = ByteBuffer.wrap(tailBuf, i + 20, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
					if (i + 22 + commentLen == searchLen) {
						eocdRel = i
						break
					}
				}
			}
			if (eocdRel < 0) return@use null
			val eocdPos = end - searchLen + eocdRel
			val eocd = ByteBuffer.wrap(tailBuf, eocdRel, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
			var entryCount = eocd.getShort(10).toLong() and 0xFFFFL
			var cdSize = eocd.getInt(12).toLong() and 0xFFFFFFFFL
			var cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL
			if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || entryCount == 0xFFFFL) {
				if (eocdPos < 20L) return@use null
				val loc = ByteArray(20)
				ZipStoredEntryLocator.readFully(ch, eocdPos - 20L, loc)
				val locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
				if (locBuf.int != 0x07064b50) return@use null
				locBuf.int
				val z64Offset = locBuf.long
				if (z64Offset < 0L || z64Offset + 56L > eocdPos - 20L) return@use null
				val z64 = ByteArray(56)
				ZipStoredEntryLocator.readFully(ch, z64Offset, z64)
				val z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
				if (z64Buf.int != 0x06064b50) return@use null
				z64Buf.position(32)
				entryCount = z64Buf.long
				cdSize = z64Buf.long
				cdOffset = z64Buf.long
			}
			if (entryCount <= 0L || cdSize <= 0L || cdSize > 128L * 1024 * 1024 || cdOffset < 0L || cdOffset + cdSize > eocdPos) {
				return@use null
			}
			val cdBytes = ByteArray(cdSize.toInt())
			ZipStoredEntryLocator.readFully(ch, cdOffset, cdBytes)
			val cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
			while (cd.remaining() >= 46) {
				if (cd.int != 0x02014b50) return@use null
				cd.position(cd.position() + 6)
				val method = cd.short.toInt() and 0xFFFF
				cd.position(cd.position() + 8)
				val compSize32 = cd.int.toLong() and 0xFFFFFFFFL
				val uncompSize32 = cd.int.toLong() and 0xFFFFFFFFL
				val nameLen = cd.short.toInt() and 0xFFFF
				val extraLen = cd.short.toInt() and 0xFFFF
				val commentLen = cd.short.toInt() and 0xFFFF
				cd.position(cd.position() + 8)
				val localOffset32 = cd.int.toLong() and 0xFFFFFFFFL
				if (cd.remaining() < nameLen + extraLen + commentLen) return@use null
				val nameBytes = ByteArray(nameLen).also(cd::get)
				val extraBytes = ByteArray(extraLen).also(cd::get)
				cd.position(cd.position() + commentLen)
				if (nameBytes.decodeToString() != entryName) continue
				var uncompSize = uncompSize32
				var compSize = compSize32
				var localOffset = localOffset32
				if (uncompSize32 == 0xFFFFFFFFL || compSize32 == 0xFFFFFFFFL || localOffset32 == 0xFFFFFFFFL) {
					val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
					while (eb.remaining() >= 4) {
						val tag = eb.short.toInt() and 0xFFFF
						val esz = eb.short.toInt() and 0xFFFF
						if (tag == 1 && eb.remaining() >= esz) {
							val limitEnd = eb.position() + esz
							if (uncompSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) uncompSize = eb.long
							if (compSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) compSize = eb.long
							if (localOffset32 == 0xFFFFFFFFL && eb.remaining() >= 8) localOffset = eb.long
							eb.position(limitEnd)
						} else {
							eb.position((eb.position() + esz).coerceAtMost(eb.limit()))
						}
					}
				}
				if (localOffset < 0L || compSize < 0L || compSize > 64L * 1024 * 1024 || uncompSize < 0L || uncompSize > 64L * 1024 * 1024) {
					return@use null
				}
				val localHdr = ByteArray(30)
				ZipStoredEntryLocator.readFully(ch, localOffset, localHdr)
				val lh = ByteBuffer.wrap(localHdr).order(ByteOrder.LITTLE_ENDIAN)
				if (lh.int != 0x04034b50) return@use null
				lh.position(26)
				val lNameLen = lh.short.toInt() and 0xFFFF
				val lExtraLen = lh.short.toInt() and 0xFFFF
				val dataOffset = localOffset + 30L + lNameLen + lExtraLen
				if (dataOffset + compSize > cdOffset) return@use null
				val payload = ByteArray(compSize.toInt())
				ZipStoredEntryLocator.readFully(ch, dataOffset, payload)
				return@use when (method) {
					java.util.zip.ZipEntry.STORED -> payload
					java.util.zip.ZipEntry.DEFLATED -> {
						val inflater = java.util.zip.Inflater(true)
						try {
							java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(payload), inflater).use { it.readBytes() }
						} finally {
							inflater.end()
						}
					}
					else -> null
				}
			}
			null
		}
	}.getOrNull()

	/**
	 * Recovers an archive left with partial trailing bytes after an interrupted Append-Only ZIP save.
	 * Uses the sibling `.p2l-append-journal` for O(1) rollback when present, and falls back to scanning
	 * backwards for the last valid PSD2Live EOCD/Central Directory when no journal exists.
	 * Returns `true` if the archive was truncated back to its previous committed state.
	 */
	fun recoverInterruptedAppendIfNeeded(path: Path): Boolean = withArchiveWriteLock(path) {
		val normalized = path.toAbsolutePath().normalize()
		if (!Files.isRegularFile(normalized)) return@withArchiveWriteLock false
		val journalPath = appendJournalPath(normalized)
		if (Files.isRegularFile(journalPath)) {
			val parsed = runCatching {
				val obj = json.parseToJsonElement(Files.readString(journalPath)).jsonObject
				val prevSize = obj.getValue("prevSize").jsonPrimitive.content.toLong()
				val tailLen = obj.getValue("tailLen").jsonPrimitive.int
				val prevTailCrc = obj.getValue("prevTailCrc").jsonPrimitive.content.toLong()
				Triple(prevSize, tailLen, prevTailCrc)
			}.getOrNull()
			if (parsed != null) {
				val (prevSize, tailLen, prevTailCrc) = parsed
				val currentSize = Files.size(normalized)
				if (currentSize > prevSize && prevSize >= 22L && tailLen in 1..64 && prevSize >= tailLen) {
					val tail = ByteArray(tailLen)
					FileChannel.open(normalized, StandardOpenOption.READ).use { ch ->
						ZipStoredEntryLocator.readFully(ch, prevSize - tailLen, tail)
					}
					val actualCrc = CRC32().apply { update(tail) }.value
					if (actualCrc == prevTailCrc) {
						FileChannel.open(normalized, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
							ch.truncate(prevSize)
							ch.force(true)
						}
						Files.deleteIfExists(journalPath)
						return@withArchiveWriteLock true
					}
				} else if (currentSize == prevSize) {
					Files.deleteIfExists(journalPath)
					return@withArchiveWriteLock false
				}
			}
			// Clean up stale/unparseable journal only if archive already opens cleanly as a ZIP.
			if (runCatching { ZipFile(normalized.toFile()).use { it.getEntry(ProjectArchive.MANIFEST) != null } }.getOrDefault(false)) {
				Files.deleteIfExists(journalPath)
				return@withArchiveWriteLock false
			}
		}

		// Fast path: archive already opens cleanly as a ZIP.
		if (runCatching { ZipFile(normalized.toFile()).use { true } }.getOrDefault(false)) {
			return@withArchiveWriteLock false
		}

		// Self-contained fallback: scan backwards from EOF (up to 64 MiB) for the last valid PSD2Live EOCD.
		val validEnd = findLastValidArchiveEnd(normalized) ?: return@withArchiveWriteLock false
		if (validEnd >= Files.size(normalized)) return@withArchiveWriteLock false
		FileChannel.open(normalized, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
			ch.truncate(validEnd)
			ch.force(true)
		}
		Files.deleteIfExists(journalPath)
		true
	}

	private fun findLastValidArchiveEnd(path: Path, maxScanBytes: Long = 64L * 1024 * 1024): Long? {
		FileChannel.open(path, StandardOpenOption.READ).use { ch ->
			val fileSize = ch.size()
			if (fileSize < 22L) return null
			val minScanPos = (fileSize - maxScanBytes).coerceAtLeast(0L)
			val chunkSize = 256 * 1024
			var windowEnd = fileSize
			while (windowEnd > minScanPos) {
				val windowStart = (windowEnd - chunkSize).coerceAtLeast(minScanPos)
				val len = (windowEnd - windowStart).toInt()
				val buf = ByteArray(len)
				ZipStoredEntryLocator.readFully(ch, windowStart, buf)
				for (i in len - 22 downTo 0) {
					if (buf[i] == 0x50.toByte() && buf[i + 1] == 0x4b.toByte() &&
						buf[i + 2] == 0x05.toByte() && buf[i + 3] == 0x06.toByte()
					) {
						val eocd = ByteBuffer.wrap(buf, i, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
						val commentLen = eocd.getShort(20).toInt() and 0xFFFF
						if (commentLen != 0) continue
						val eocdPos = windowStart + i
						val candidateEnd = eocdPos + 22L
						if (candidateEnd >= fileSize) continue
						if (isValidPsd2LiveEocd(ch, eocdPos, eocd)) {
							return candidateEnd
						}
					}
				}
				if (windowStart == minScanPos) break
				windowEnd = (windowStart + 21L).coerceAtMost(windowEnd - 1L)
			}
			return null
		}
	}

	private fun isValidPsd2LiveEocd(ch: FileChannel, eocdPos: Long, eocd: ByteBuffer): Boolean {
		var entryCount = eocd.getShort(10).toLong() and 0xFFFFL
		var cdSize = eocd.getInt(12).toLong() and 0xFFFFFFFFL
		var cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL
		if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || entryCount == 0xFFFFL) {
			if (eocdPos < 20L) return false
			val loc = ByteArray(20)
			ZipStoredEntryLocator.readFully(ch, eocdPos - 20L, loc)
			val locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
			if (locBuf.int != 0x07064b50) return false
			locBuf.int
			val z64Offset = locBuf.long
			if (z64Offset < 0L || z64Offset + 56L > eocdPos - 20L) return false
			val z64 = ByteArray(56)
			ZipStoredEntryLocator.readFully(ch, z64Offset, z64)
			val z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
			if (z64Buf.int != 0x06064b50) return false
			z64Buf.position(32)
			entryCount = z64Buf.long
			cdSize = z64Buf.long
			cdOffset = z64Buf.long
		}
		if (entryCount <= 0L || cdSize <= 0L || cdSize > 128L * 1024 * 1024 || cdOffset < 0L || cdOffset + cdSize > eocdPos) {
			return false
		}
		val cdBytes = ByteArray(cdSize.toInt())
		ZipStoredEntryLocator.readFully(ch, cdOffset, cdBytes)
		val cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
		var parsedEntries = 0L
		var manifestLocalOffset = -1L
		var manifestSize = -1L
		while (cd.remaining() >= 46) {
			if (cd.int != 0x02014b50) return false
			cd.position(cd.position() + 6)
			val method = cd.short.toInt() and 0xFFFF
			cd.position(cd.position() + 8)
			val compSize32 = cd.int.toLong() and 0xFFFFFFFFL
			val uncompSize32 = cd.int.toLong() and 0xFFFFFFFFL
			val nameLen = cd.short.toInt() and 0xFFFF
			val extraLen = cd.short.toInt() and 0xFFFF
			val commentLen = cd.short.toInt() and 0xFFFF
			cd.position(cd.position() + 8)
			val localOffset32 = cd.int.toLong() and 0xFFFFFFFFL
			if (cd.remaining() < nameLen + extraLen + commentLen) return false
			val nameBytes = ByteArray(nameLen).also(cd::get)
			val extraBytes = ByteArray(extraLen).also(cd::get)
			cd.position(cd.position() + commentLen)
			parsedEntries++
			if (method == java.util.zip.ZipEntry.STORED && nameBytes.decodeToString() == ProjectArchive.MANIFEST) {
				var sz = uncompSize32
				var off = localOffset32
				if (uncompSize32 == 0xFFFFFFFFL || compSize32 == 0xFFFFFFFFL || localOffset32 == 0xFFFFFFFFL) {
					val eb = ByteBuffer.wrap(extraBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
					while (eb.remaining() >= 4) {
						val tag = eb.short.toInt() and 0xFFFF
						val esz = eb.short.toInt() and 0xFFFF
						if (tag == 1 && eb.remaining() >= esz) {
							val end = eb.position() + esz
							if (uncompSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) sz = eb.long
							if (compSize32 == 0xFFFFFFFFL && eb.remaining() >= 8) eb.long
							if (localOffset32 == 0xFFFFFFFFL && eb.remaining() >= 8) off = eb.long
							eb.position(end)
						} else {
							eb.position((eb.position() + esz).coerceAtMost(eb.limit()))
						}
					}
				}
				manifestLocalOffset = off
				manifestSize = sz
			}
		}
		if (parsedEntries != entryCount || manifestLocalOffset < 0L || manifestSize <= 0L || manifestSize > 16L * 1024 * 1024) {
			return false
		}
		val localHdr = ByteArray(30)
		ZipStoredEntryLocator.readFully(ch, manifestLocalOffset, localHdr)
		val lh = ByteBuffer.wrap(localHdr).order(java.nio.ByteOrder.LITTLE_ENDIAN)
		if (lh.int != 0x04034b50) return false
		lh.position(26)
		val lNameLen = lh.short.toInt() and 0xFFFF
		val lExtraLen = lh.short.toInt() and 0xFFFF
		val dataOffset = manifestLocalOffset + 30L + lNameLen + lExtraLen
		if (dataOffset + manifestSize > cdOffset) return false
		val manifestBytes = ByteArray(manifestSize.toInt())
		ZipStoredEntryLocator.readFully(ch, dataOffset, manifestBytes)
		return runCatching {
			val obj = json.parseToJsonElement(manifestBytes.decodeToString()).jsonObject
			obj["format"]?.jsonPrimitive?.contentOrNull == ProjectManifestV3.FORMAT_NAME
		}.getOrDefault(false)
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

	/** Inspects storage statistics of a v3 (or legacy) `.psd2live` archive without mutating or extracting it. */
	fun inspectStats(path: Path): ProjectStorageStats? = runCatching {
		withArchiveReadLock(path) {
			if (!Files.isRegularFile(path)) return@withArchiveReadLock null
			val archiveSize = Files.size(path)
			val committedEnd = findCommittedArchiveEndReadOnly(path)
			val tempCopy = committedEnd?.let { copyCommittedPrefixToTempFile(path, it) }
			val readPath = tempCopy ?: path
			try {
			ZipFile(readPath.toFile()).use { zip ->
				val manifestEntry = zip.getEntry(ProjectArchive.MANIFEST) ?: return@withArchiveReadLock null
				val manifest = zip.getInputStream(manifestEntry).use {
					json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
				}
				if (manifest["format"]?.jsonPrimitive?.contentOrNull != ProjectManifestV3.FORMAT_NAME) return@withArchiveReadLock null
				val containerVersion = manifest["containerVersion"]?.jsonPrimitive?.intOrNull
					?: manifest["version"]?.jsonPrimitive?.intOrNull
					?: return@withArchiveReadLock null
				if (containerVersion < VERSION) {
					var nodeCount = 0
					var historyBytes = 0L
					for (e in zip.entries()) {
						if (e.isDirectory) continue
						if (e.name.startsWith("history/nodes/") && e.name.endsWith(".json")) nodeCount++
						if (e.name.startsWith("history/") || e.name.startsWith("document/")) historyBytes += e.size.coerceAtLeast(0L)
					}
					return@withArchiveReadLock ProjectStorageStats(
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
			}
			V3ArchiveSession.open(
				readPath,
				preopenedZip = null,
				preopenedManifestJson = null,
				recover = false,
				allowRetiredLegacySchemas = true,
			).use { session ->
			val commits = session.commits
			val headCommit = commits.firstOrNull { it.id == session.refs.headNodeId } ?: commits.lastOrNull()
			val (headRasters, headCheckpointRigObjects) = if (headCommit != null) {
				MerkleTreeV3.collectReachableExternalBlobs(listOf(headCommit.treeHash), session.objectStore)
			} else {
				emptySet<String>() to emptySet()
			}
			val headRigObjects = LinkedHashSet(headCheckpointRigObjects)
			if (headCommit != null) {
				val revEntry = "${MaterializedRigStore.FOLDER}/revisions/${headCommit.revisionId}.json"
				runCatching { session.readStoredOrEntryBytes(revEntry) }.getOrNull()?.let { bytes ->
					runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()?.let { idx ->
						headRigObjects.addAll(RigObjects.materializedHashes(idx))
					}
				}
			}
			var packCount = 0
			var packBytes = 0L
			var looseCount = 0
			var looseBytes = 0L
			var branchCount = 0
			var tagCount = 0
			var headStateBytes = 0L
			var embeddedPluginBytes = 0L
			var embeddedPluginCount = 0
			var refsAndHistoryMetaBytes = 0L
			var historicalRasterCount = 0
			var historicalRasterBytes = 0L
			var historicalRigBytes = 0L
			var cacheBytes = 0L
			var cacheEntryCount = 0
			val rigObjectsPrefix = "${ProjectArchive.RIG_OBJECTS}/"
			val rigRevisionsPrefix = "${MaterializedRigStore.FOLDER}/revisions/"
			val cachePrefix = "cache/"
			for (e in session.zipFile.entries()) {
				if (e.isDirectory) continue
				val sz = e.size.coerceAtLeast(0L)
				val name = e.name
				when {
					name.startsWith(OBJECTS_PACK_PREFIX) && name.endsWith(".p2lp") -> {
						packCount++
						packBytes += sz
					}
					name.startsWith(OBJECTS_PACK_PREFIX) && name.endsWith(".p2li") -> {
						packBytes += sz
					}
					name.startsWith(OBJECTS_LOOSE_PREFIX) -> {
						looseCount++
						looseBytes += sz
					}
					name.startsWith(REFS_HEADS_PREFIX) && name.endsWith(".json") -> {
						branchCount++
						refsAndHistoryMetaBytes += sz
					}
					name.startsWith(REFS_TAGS_PREFIX) && name.endsWith(".json") -> {
						tagCount++
						refsAndHistoryMetaBytes += sz
					}
					name.startsWith("history/") || name.startsWith("refs/") -> {
						refsAndHistoryMetaBytes += sz
					}
					name.startsWith(ProjectEmbeddedPlugins.PLUGINS_PREFIX) -> {
						embeddedPluginBytes += sz
						if (name.endsWith(ProjectEmbeddedPlugins.PLUGIN_BLOB_EXTENSION)) embeddedPluginCount++
					}
					name.startsWith(cachePrefix) -> {
						cacheBytes += sz
						cacheEntryCount++
					}
					name.startsWith("assets/") -> {
						val rel = name.removePrefix("assets/")
						if (headCommit == null || rel in headRasters) {
							headStateBytes += sz
						} else {
							historicalRasterCount++
							historicalRasterBytes += sz
						}
					}
					name.startsWith(rigObjectsPrefix) -> {
						val file = name.removePrefix(rigObjectsPrefix)
						if (headCommit != null && file.endsWith(".bin") && '/' !in file && file.removeSuffix(".bin") !in headRigObjects) {
							historicalRigBytes += sz
						} else {
							headStateBytes += sz
						}
					}
					name.startsWith(rigRevisionsPrefix) -> {
						val file = name.removePrefix(rigRevisionsPrefix)
						if (headCommit != null && file.endsWith(".json") && '/' !in file && file.removeSuffix(".json") != headCommit.revisionId) {
							historicalRigBytes += sz
						} else {
							headStateBytes += sz
						}
					}
					else -> {
						headStateBytes += sz
					}
				}
			}
			val totalObjBytes = packBytes + looseBytes
			val persistedHistoryBytes = totalObjBytes + refsAndHistoryMetaBytes + historicalRasterBytes + historicalRigBytes
			val looseRatio = if (totalObjBytes > 0L) looseBytes.toDouble() / totalObjBytes.toDouble() else 0.0
			val milestoneIds = buildSet {
				session.refs.headNodeId.takeIf { it.isNotBlank() }?.let(::add)
				commits.firstOrNull { it.parentId == null }?.id?.let(::add)
				addAll(session.refs.branches.values)
				addAll(session.refs.tags.values)
			}
			ProjectStorageStats(
				formatVersion = session.manifest.containerVersion,
				archiveSizeBytes = archiveSize,
				historyNodeCount = commits.size,
				packCount = packCount,
				looseObjectCount = looseCount,
				looseRatio = looseRatio,
				totalObjectBytes = totalObjBytes,
				estimatedHistoryBytes = persistedHistoryBytes,
				branchCount = branchCount,
				tagCount = tagCount,
				headStateBytes = headStateBytes,
				embeddedPluginBytes = embeddedPluginBytes,
				embeddedPluginCount = embeddedPluginCount,
				persistedHistoryBytes = persistedHistoryBytes,
				historicalRasterCount = historicalRasterCount,
				historicalRasterBytes = historicalRasterBytes,
				milestoneCount = milestoneIds.size.coerceAtLeast(1),
				cacheBytes = cacheBytes,
				cacheEntryCount = cacheEntryCount,
			)
			}
			} finally {
				tempCopy?.let { runCatching { Files.deleteIfExists(it) } }
			}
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
			val keptRevisionIds = keptCommits.mapTo(HashSet()) { it.revisionId }
			val reachableWithPaths = MerkleTreeV3.collectReachableWithPaths(keptTreeHashes, session.objectStore)
			val reachablePluginRefs = MerkleTreeV3.collectPluginReferences(keptTreeHashes, session.objectStore)
			val (reachableRasters, checkpointRigObjects) = MerkleTreeV3.collectReachableExternalBlobs(keptTreeHashes, session.objectStore)
			val reachableRigObjects = LinkedHashSet(checkpointRigObjects)
			val rigRevisionsPrefix = "${MaterializedRigStore.FOLDER}/revisions/"
			for (entryName in session.listEntriesWithPrefix(rigRevisionsPrefix)) {
				val fileName = entryName.removePrefix(rigRevisionsPrefix)
				if ('/' in fileName || !fileName.endsWith(".json")) continue
				val rev = fileName.removeSuffix(".json")
				if (rev !in keptRevisionIds) continue
				runCatching { session.readStoredOrEntryBytes(entryName) }.getOrNull()?.let { bytes ->
					runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()?.let { idx ->
						reachableRigObjects.addAll(RigObjects.materializedHashes(idx))
					}
				}
			}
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
			var removedExternalBlobs = 0
			val rigObjectsPrefix = "${ProjectArchive.RIG_OBJECTS}/"
			// Copy reachable non-pack, non-loose, non-history-index, non-refs, non-plugins entries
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
				if (name.startsWith("assets/")) {
					val rel = name.removePrefix("assets/")
					if (rel !in reachableRasters) {
						removedExternalBlobs++
						continue
					}
				}
				if (name.startsWith(rigRevisionsPrefix)) {
					val file = name.removePrefix(rigRevisionsPrefix)
					if (file.endsWith(".json") && '/' !in file && file.removeSuffix(".json") !in keptRevisionIds) {
						removedExternalBlobs++
						continue
					}
				}
				if (name.startsWith(rigObjectsPrefix)) {
					val file = name.removePrefix(rigObjectsPrefix)
					if (file.endsWith(".bin") && '/' !in file && file.removeSuffix(".bin") !in reachableRigObjects) {
						removedExternalBlobs++
						continue
					}
				}
				entries += ArchiveSourceEntry.ZipCopy(name, zip, name, session)
			}
			val allExistingHashes = session.allObjectHashes()
			removedObjects = (allExistingHashes - reachableWithPaths.keys).size + removedPluginBlobs + removedExternalBlobs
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

	/**
	 * Strips disposable acceleration caches (`cache/`) from a v3 archive without touching authored state,
	 * embedded plugins, or persisted history.
	 */
	fun clearCache(path: Path, progress: (Double) -> Unit = {}): ProjectStorageStats {
		val session = V3ArchiveSession.open(path)
		try {
			val cachePrefix = "cache/"
			val entries = ArrayList<ArchiveSourceEntry>()
			val zip = session.zipFile
			for (ze in zip.entries()) {
				if (ze.isDirectory) continue
				val name = ze.name
				if (name == ProjectArchive.MANIFEST || name.startsWith(cachePrefix)) continue
				entries += ArchiveSourceEntry.ZipCopy(name, zip, name, session)
			}
			val optCaps = LinkedHashSet(session.manifest.optionalCapabilities).apply {
				remove(ProjectCapabilities.CACHE_HEAD_V1)
			}
			writeStoredArchive(
				target = path,
				projectId = session.manifest.projectId,
				entries = entries,
				requiredCapabilities = session.manifest.requiredCapabilities,
				optionalCapabilities = optCaps,
				schemaRegistry = session.manifest.schemaRegistry,
				pluginReferences = session.manifest.pluginReferences,
				progress = progress,
				beforeReplace = { session.close() },
			)
		} finally {
			runCatching { session.close() }
		}
		return requireNotNull(inspectStats(path)) { "Failed to inspect archive after clearing cache" }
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

		fun open(path: Path): V3ArchiveSession = open(path, null, null, recover = true, allowRetiredLegacySchemas = false)

		fun open(
			path: Path,
			preopenedZip: ZipFile?,
			preopenedManifestJson: JsonObject?,
			recover: Boolean = true,
			allowRetiredLegacySchemas: Boolean = false,
		): V3ArchiveSession {
			val normalized = path.toAbsolutePath().normalize()
			if (recover && preopenedZip == null) {
				ProjectFormatV3.recoverInterruptedAppendIfNeeded(normalized)
			}
			val zip = preopenedZip ?: ZipFile(normalized.toFile())
			var channel: FileChannel? = null
			val readers = ArrayList<PackFileV3Reader>()
			try {
				val manifestJson = preopenedManifestJson ?: run {
					val manifestEntry = requireNotNull(zip.getEntry(ProjectArchive.MANIFEST)) { "Missing manifest.json" }
					json.parseToJsonElement(zip.getInputStream(manifestEntry).use { it.readBytes().decodeToString() }).jsonObject
				}
				val manifest = ProjectManifestV3.fromJson(manifestJson)
				ProjectVersionGovernance.validate(
					manifest = manifest,
					allowRetiredLegacySchemas = allowRetiredLegacySchemas,
					archivePath = normalized,
				)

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
