/**
 * Project Format v3 storage inspection, packfile repack/GC, and disposable cache pruning.
 */
package io.github.psd2live.project

import io.github.psd2live.document.RigObjects
import io.github.psd2live.project.ProjectFormatV3.ArchiveSourceEntry
import io.github.psd2live.project.ProjectFormatV3.HISTORY_INDEX
import io.github.psd2live.project.ProjectFormatV3.OBJECTS_LOOSE_PREFIX
import io.github.psd2live.project.ProjectFormatV3.OBJECTS_PACK_PREFIX
import io.github.psd2live.project.ProjectFormatV3.REFS_HEAD
import io.github.psd2live.project.ProjectFormatV3.REFS_HEADS_PREFIX
import io.github.psd2live.project.ProjectFormatV3.REFS_REFLOG
import io.github.psd2live.project.ProjectFormatV3.REFS_TAGS_PREFIX
import io.github.psd2live.project.ProjectFormatV3.VERSION
import io.github.psd2live.project.ProjectFormatV3.copyCommittedPrefixToTempFile
import io.github.psd2live.project.ProjectFormatV3.encodeHistoryIndex
import io.github.psd2live.project.ProjectFormatV3.encodeRefsEntries
import io.github.psd2live.project.ProjectFormatV3.findCommittedArchiveEndReadOnly
import io.github.psd2live.project.ProjectFormatV3.withArchiveReadLock
import io.github.psd2live.project.ProjectFormatV3.writeStoredArchive
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

internal fun inspectV3Stats(path: Path): ProjectStorageStats? = runCatching {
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
					v3Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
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
						runCatching { v3Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()?.let { idx ->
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
			tempCopy?.let { runQuietly { Files.deleteIfExists(it) } }
		}
	}
}.getOrNull()

internal fun repackOrGcV3(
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
				runCatching { v3Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()?.let { idx ->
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
		session.closeQuietly()
	}
	val afterSize = Files.size(path)
	val stats = requireNotNull(inspectV3Stats(path)) { "Failed to inspect repacked archive" }
	val gcResult = ProjectGcResult(
		removedObjects = removedObjects,
		reclaimedBytes = (beforeSize - afterSize).coerceAtLeast(0L),
		beforeBytes = beforeSize,
		afterBytes = afterSize,
	)
	return stats to gcResult
}

internal fun clearV3Cache(path: Path, progress: (Double) -> Unit = {}): ProjectStorageStats {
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
		session.closeQuietly()
	}
	return requireNotNull(inspectV3Stats(path)) { "Failed to inspect archive after clearing cache" }
}
