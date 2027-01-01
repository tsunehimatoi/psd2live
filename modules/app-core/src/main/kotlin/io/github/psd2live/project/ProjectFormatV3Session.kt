/**
 * Lazy ZipFile read session for Project Format v3 archives and crash-safe commit WAL.
 */
package io.github.psd2live.project

import io.github.psd2live.document.RigObjects
import io.github.psd2live.util.closeQuietly
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Lazy `ZipFile`-based read session for a Project Format v3 archive.
 * Does NOT extract the ZIP on open; reads only `manifest.json`, `refs/`, `history/index.p2li`,
 * and packfile `.p2li` indices. Historical snapshots, packfile frames, rasters, and rig objects
 * are fetched on demand.
 */
class V3ArchiveSession private constructor(
	val archivePath: Path,
	val zipFile: ZipFile,
	val channel: FileChannel,
	val storedIndex: ZipStoredEntryIndex,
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
		val hdr = ByteBuffer.wrap(bytes, 0, 6).order(ByteOrder.BIG_ENDIAN)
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
		RigObjects.removeSource(this)
		packReaders.forEach { it.closeQuietly() }
		channel.closeQuietly()
		zipFile.closeQuietly()
	}

	companion object {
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
					v3Json.parseToJsonElement(zip.getInputStream(manifestEntry).use { it.readBytes().decodeToString() }).jsonObject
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
				readers.forEach { it.closeQuietly() }
				channel.closeQuietly()
				zip.closeQuietly()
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
object ProjectWal {
	const val RELATIVE_PATH = "refs/WAL"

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
			.onMalformedInput(CodingErrorAction.REPORT)
			.onUnmappableCharacter(CodingErrorAction.REPORT)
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
			val obj = runCatching { v3Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: break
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
