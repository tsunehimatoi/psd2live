package io.github.psd2live.project

import io.github.psd2live.document.RigObjects
import io.github.psd2live.history.WorkspaceHistoryState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import java.util.zip.ZipFile

/** Serializes saves, while model edits may continue against the next workspace revision. */
internal class ProjectRepository(
	/** Whether saves add the optional head cache ([ProjectHeadCache]); opens always read a valid one. */
	private val writeHeadCache: Boolean = true,
	private val writeArchive: ((Path, Path, String) -> Unit)? = null,
	/** Target format version for saves (defaults to Project Format v3). */
	private val targetFormatVersion: Int = ProjectFormatV3.VERSION,
	/** Optional callback resolving plugin references into packages for v3 embedding. */
	private val pluginPackageResolver: PluginPackageResolver = PluginPackageResolver.NONE,
	/** Maximum plugin package size (bytes) eligible for embedding in v3 archives. */
	private val maxEmbeddedPluginBytes: Long = ProjectEmbeddedPlugins.DEFAULT_MAX_EMBED_BYTES,
) {
	private val saves = Mutex()
	private val json = Json { ignoreUnknownKeys = true }

	suspend fun save(
		capture: ProjectSaveCapture,
		path: Path,
		progress: ProjectProgress = ProjectProgress.NONE,
		refs: ProjectRefsState? = null,
		onCommitted: () -> Unit = {},
	): String {
		if (writeArchive != null || targetFormatVersion == ProjectFormatV2.VERSION) {
			return saveV2(capture, path, progress, onCommitted)
		}
		return saveV3(capture, path, progress, refs, onCommitted)
	}

	/**
	 * Saves a shallow v3 copy containing only [keepNodeIds] (always including HEAD).
	 * Pruned parent links are detached cleanly so the resulting archive is a valid self-contained v3 project.
	 */
	private fun filterHistoryState(
		history: WorkspaceHistoryState<WorkspaceDocument>,
		keepNodeIds: Set<String>,
	): WorkspaceHistoryState<WorkspaceDocument> {
		val keptIds = keepNodeIds + history.headNodeId
		val byId = history.selections.associateBy { it.node.id }
		val filtered = history.selections.filter { it.node.id in keptIds }
		require(filtered.isNotEmpty()) { "Filtered save must keep at least HEAD" }
		val presentIds = filtered.mapTo(HashSet()) { it.node.id }
		var rootAssigned = false
		var rootId: String? = null
		val remapped = filtered.map { sel ->
			var cursor = sel.node.parentId
			while (cursor != null && cursor !in presentIds) {
				cursor = byId[cursor]?.node?.parentId
			}
			val adjustedParent = if (cursor == null) {
				if (!rootAssigned) {
					rootAssigned = true
					rootId = sel.node.id
					null
				} else {
					rootId
				}
			} else cursor
			if (adjustedParent == sel.node.parentId) sel else sel.copy(node = sel.node.copy(parentId = adjustedParent))
		}
		return WorkspaceHistoryState(history.headNodeId, remapped)
	}

	suspend fun saveShallow(
		capture: ProjectSaveCapture,
		path: Path,
		keepNodeIds: Set<String> = setOf(capture.history.headNodeId),
		progress: ProjectProgress = ProjectProgress.NONE,
	): String {
		val shallowState = filterHistoryState(capture.history, keepNodeIds)
		return saveV3(
			capture = capture.copy(history = shallowState, persistFullHistory = true),
			path = path,
			progress = progress,
			refs = ProjectRefsState(headNodeId = capture.history.headNodeId),
			onCommitted = {},
			forceFreshPack = true,
		)
	}

	fun inspectStats(path: Path): ProjectStorageStats? = ProjectFormatV3.inspectStats(path)

	suspend fun repack(path: Path, progress: (Double) -> Unit = {}): ProjectStorageStats = saves.withLock {
		withContext(Dispatchers.IO) {
			ProjectFormatV3.repackOrGc(path, keepNodeIds = null, progress = progress).first
		}
	}

	suspend fun gc(path: Path, reachableNodeIds: Set<String>, progress: (Double) -> Unit = {}): ProjectGcResult = saves.withLock {
		withContext(Dispatchers.IO) {
			ProjectFormatV3.repackOrGc(path, keepNodeIds = reachableNodeIds, progress = progress).second
		}
	}

	suspend fun clearCache(path: Path, progress: (Double) -> Unit = {}): ProjectStorageStats = saves.withLock {
		withContext(Dispatchers.IO) {
			ProjectFormatV3.clearCache(path, progress = progress)
		}
	}

	private suspend fun saveV3(
		capture: ProjectSaveCapture,
		path: Path,
		progress: ProjectProgress,
		refs: ProjectRefsState?,
		onCommitted: () -> Unit,
		forceFreshPack: Boolean = false,
	): String {
		val caller = kotlinx.coroutines.currentCoroutineContext()
		var staging: Path? = null
		try {
			return saves.withLock {
				val root = withContext(Dispatchers.IO) {
					Files.createTempDirectory("psd2live-project-").also { staging = it }
				}
				withContext(Dispatchers.IO) {
					fun staged(step: Int) = progress.report(ProjectStage.STAGING, step / 6.0)
					staged(0)

					val destination = path.toAbsolutePath().normalize()
					val existingSession = if (!forceFreshPack) capture.store.v3Session?.takeIf { !it.isClosed } else null
					val canReuseSession = existingSession != null && existingSession.manifest.projectId == capture.projectId
					val replacingOpenArchive = existingSession != null && existingSession.archivePath == destination

					val stagingStore = WorkspaceStore(root.resolve("workspace"), rasterSource = capture.store)
					val stagingProject = stagingStore.projectRoot(capture.projectId)

					val overlayStore: V3ObjectStore = if (canReuseSession) {
						existingSession!!.createOverlayStore()
					} else {
						InMemoryV3ObjectStore()
					}

					val baseRefs = refs ?: (if (canReuseSession) existingSession!!.refs.copy(headNodeId = capture.history.headNodeId) else ProjectRefsState(headNodeId = capture.history.headNodeId))
					val effectiveHistory = if (capture.persistFullHistory) {
						capture.history
					} else {
						val milestoneKeepIds = buildSet {
							add(capture.history.headNodeId)
							capture.history.selections.firstOrNull { it.node.parentId == null }?.node?.id?.let(::add)
							addAll(baseRefs.branches.values)
							addAll(baseRefs.tags.values)
						}
						filterHistoryState(capture.history, milestoneKeepIds)
					}
					val keptNodeIds = effectiveHistory.selections.mapTo(HashSet()) { it.node.id }
					val effectiveRefs = baseRefs.copy(
						branches = baseRefs.branches.filterValues { it in keptNodeIds },
						tags = baseRefs.tags.filterValues { it in keptNodeIds },
					)

					val requiredCaps = LinkedHashSet<String>()
					val schemaRegistry = LinkedHashMap<String, Int>()
					if (canReuseSession) {
						requiredCaps.addAll(existingSession!!.manifest.requiredCapabilities)
						schemaRegistry.putAll(existingSession.manifest.schemaRegistry)
					}

					val treeBySnapshotHash = LinkedHashMap<String, String>()
					val newRigObjectHashes = LinkedHashSet<String>()
					val commitRecords = ArrayList<ProjectFormatV3.CommitRecord>(effectiveHistory.selections.size)

					effectiveHistory.selections.forEachIndexed { idx, selection ->
						val snapHash = selection.node.snapshotHash
						val existingTree = if (canReuseSession) existingSession!!.treeHashForSnapshotHash(snapHash) else null
						val treeHash = existingTree ?: treeBySnapshotHash.getOrPut(snapHash) {
							val doc = selection.snapshot
							newRigObjectHashes.addAll(RigObjects.checkpointHashes(doc.rigEdits.authoringJournal))
							val encoded = stagingStore.encodeDocumentForV3(doc, stagingProject)
							val written = MerkleTreeV3.writeSnapshot(encoded, overlayStore, commitOrder = idx)
							requiredCaps.addAll(written.usedCapabilities)
							schemaRegistry.putAll(written.usedSchemas)
							written.rootTreeHash
						}
						commitRecords += ProjectFormatV3.CommitRecord.fromNode(selection.node, treeHash)
					}
					val keptTreeHashes = commitRecords.map { it.treeHash }.distinct()
					val keptRevisionIds = commitRecords.mapTo(HashSet()) { it.revisionId }
					val pluginRefs = LinkedHashSet(MerkleTreeV3.collectPluginReferences(keptTreeHashes, overlayStore))
					val (reachableRasters, checkpointRigObjects) = MerkleTreeV3.collectReachableExternalBlobs(keptTreeHashes, overlayStore)
					val reachableRigObjects = LinkedHashSet(checkpointRigObjects).apply { addAll(newRigObjectHashes) }
					staged(1)

					// Auxiliary data, spatial metadata, tasks
					capture.store.copyAuxiliary(
						capture.projectId,
						stagingProject,
						capture.assetCatalog,
						viewImages = false,
					)
					capture.spatial.forEach { (id, spatial) -> stagingStore.persistSpatial(capture.projectId, id, spatial) }
					stagingStore.persistTasks(capture.projectId, capture.tasks)
					staged(2)

					// Original source (avoid redundant 25MB+ copy to staging dir when already on disk or in existing v3 archive)
					val original = capture.originalSource
					val sourceEntryName: String
					val sourceArchiveEntry: ProjectFormatV3.ArchiveSourceEntry
					if (original == null) {
						Files.createDirectories(root.resolve("source"))
						val source = capture.history.selections.single { it.node.parentId == null }.snapshot.source
						sourceEntryName = "source/original.psd"
						val stagedSource = root.resolve(sourceEntryName)
						Files.write(stagedSource, io.github.psd2live.codec.psd.PsdWriter.write(source))
						sourceArchiveEntry = ProjectFormatV3.ArchiveSourceEntry.FilePath(sourceEntryName, stagedSource)
					} else {
						require(Files.isRegularFile(original)) { "Original source is unavailable: $original" }
						sourceEntryName = if (original.fileName.toString().endsWith(".cmo3", true)) "source/original.cmo3" else "source/original.psd"
						val expectedSha = capture.auxiliary[OwnedProjectSource.KEY]?.jsonObject?.get("sha256")?.jsonPrimitive?.content
						val actualSha = if (expectedSha != null) {
							val measured = ProjectArchive.Digests.of(sourceEntryName, original).sha256
							require(measured == expectedSha) {
								"Owned original source bytes no longer match their descriptor"
							}
							measured
						} else if (canReuseSession && existingSession.hasEntry(sourceEntryName) &&
							existingSession.storedIndex.meta(sourceEntryName)?.size == Files.size(original)
						) {
							ProjectArchive.Digests.of(sourceEntryName, original).sha256
						} else {
							null
						}
						sourceArchiveEntry = if (canReuseSession && existingSession.hasEntry(sourceEntryName) &&
							actualSha != null && existingSession.manifest.files[sourceEntryName] == actualSha
						) {
							ProjectFormatV3.ArchiveSourceEntry.ZipCopy(sourceEntryName, existingSession.zipFile, sourceEntryName, existingSession)
						} else {
							ProjectFormatV3.ArchiveSourceEntry.FilePath(sourceEntryName, original)
						}
					}

					// workspace.json + log images
					val entries = ArrayList<ProjectFormatV3.ArchiveSourceEntry>()
					val addedEntryNames = HashSet<String>()
					fun addEntry(entry: ProjectFormatV3.ArchiveSourceEntry) {
						if (addedEntryNames.add(entry.name)) entries += entry
					}

					val ui = capture.presentation.toMutableMap()
					capture.auxiliary["assetCatalog"]?.let { ui["assetCatalog"] = it }
					capture.auxiliary[OwnedProjectSource.KEY]?.let { ui[OwnedProjectSource.KEY] = it }
					ui["logEntries"] = JsonArray(ui["logEntries"]?.jsonArray.orEmpty().map { entry ->
						val log = entry.jsonObject.toMutableMap()
						log.remove("image")?.jsonPrimitive?.content?.let { encoded ->
							val bytes = java.util.Base64.getDecoder().decode(encoded)
							val hash = PackFileV3.sha256Hex(bytes)
							val imagePath = "images/$hash.png"
							addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes(imagePath, bytes))
							log["imagePath"] = JsonPrimitive(imagePath)
						}
						JsonObject(log)
					})
					val uiBytes = ProjectArchive.json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), JsonObject(ui)).encodeToByteArray()
					addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("workspace.json", uiBytes))
					addEntry(sourceArchiveEntry)
					staged(3)

					// Determine reachable materialized rig revisions & objects before deciding auto-repack
					var droppedExistingEntries = false
					val rigRevisionsPrefix = "${MaterializedRigStore.FOLDER}/revisions/"
					if (canReuseSession) {
						if (existingSession!!.commits.any { it.id !in keptNodeIds }) droppedExistingEntries = true
						val reachablePluginShas = pluginRefs.mapNotNull { ProjectEmbeddedPlugins.extractReferenceSha256(it) }.toSet()
						val reachablePluginIdVers = pluginRefs.mapNotNull { ref ->
							val id = ProjectEmbeddedPlugins.extractReferenceId(ref) ?: return@mapNotNull null
							val ver = ProjectEmbeddedPlugins.extractReferenceVersion(ref) ?: return@mapNotNull null
							id to ver
						}.toSet()
						if (existingSession.listEmbeddedPlugins().any { desc ->
							desc.sha256.lowercase() !in reachablePluginShas && (desc.pluginId to desc.version) !in reachablePluginIdVers
						}) {
							droppedExistingEntries = true
						}
						for (revEntry in existingSession.listEntriesWithPrefix(rigRevisionsPrefix)) {
							val fileName = revEntry.removePrefix(rigRevisionsPrefix)
							if ('/' in fileName || !fileName.endsWith(".json")) continue
							val rev = fileName.removeSuffix(".json")
							if (rev in keptRevisionIds) {
								runCatching { existingSession.readStoredOrEntryBytes(revEntry) }.getOrNull()?.let { bytes ->
									runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()?.let { idx ->
										reachableRigObjects.addAll(RigObjects.materializedHashes(idx))
									}
								}
							} else {
								droppedExistingEntries = true
							}
						}
						for (assetEntry in existingSession.listEntriesWithPrefix("assets/")) {
							if (assetEntry.removePrefix("assets/") !in reachableRasters) droppedExistingEntries = true
						}
					}

					// Assets (reuse reachable existing session assets in-place first, then add newly staged reachable blobs)
					if (canReuseSession) {
						for (assetEntry in existingSession!!.listEntriesWithPrefix("assets/")) {
							if (assetEntry.removePrefix("assets/") in reachableRasters) {
								addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(assetEntry, existingSession.zipFile, assetEntry, existingSession))
							}
						}
					}
					val stagedBlobs = stagingProject.resolve("blobs")
					if (Files.isDirectory(stagedBlobs)) {
						Files.walk(stagedBlobs).use { paths ->
							paths.filter(Files::isRegularFile).forEach { file ->
								val rel = stagedBlobs.relativize(file).toString().replace('\\', '/')
								if (rel in reachableRasters) {
									addEntry(ProjectFormatV3.ArchiveSourceEntry.FilePath("assets/$rel", file))
								}
							}
						}
					}

					// Auxiliary files
					for (folder in listOf("assets", "views", "view-images", "workflow")) {
						val dir = stagingProject.resolve(folder)
						if (Files.isDirectory(dir)) {
							Files.walk(dir).use { paths ->
								paths.filter(Files::isRegularFile).forEach { file ->
									val rel = dir.relativize(file).toString().replace('\\', '/')
									addEntry(ProjectFormatV3.ArchiveSourceEntry.FilePath("auxiliary/$folder/$rel", file))
								}
							}
						}
					}
					val tasksFile = stagingProject.resolve("tasks.json")
					if (Files.isRegularFile(tasksFile)) {
						addEntry(ProjectFormatV3.ArchiveSourceEntry.FilePath("auxiliary/tasks.json", tasksFile))
					}

					// Rig objects & materialized rigs (strictly filtered to reachable revisions & object hashes)
					val existingSessionRigObjects = HashSet<String>()
					if (canReuseSession) {
						val prefix = "${ProjectFormatV2.RIG_OBJECTS}/"
						for (rigEntry in existingSession!!.listEntriesWithPrefix(prefix)) {
							val fileName = rigEntry.removePrefix(prefix)
							if (fileName.endsWith(".bin") && '/' !in fileName) {
								existingSessionRigObjects.add(fileName.removeSuffix(".bin"))
							}
						}
					}
					// Only invoke MaterializedRigStore for loaded selections in effectiveHistory (avoid forcing lazy history loads!)
					val loadedSelections = effectiveHistory.selections.filter { it.isLoaded }
					if (loadedSelections.isNotEmpty()) {
						val loadedState = WorkspaceHistoryState(
							headNodeId = effectiveHistory.headNodeId,
							selections = loadedSelections,
						)
						MaterializedRigStore.write(root, loadedState, emptyMap(), skipObjectHashes = existingSessionRigObjects)
					}
					val stagedRevisionsDir = root.resolve("${MaterializedRigStore.FOLDER}/revisions")
					if (Files.isDirectory(stagedRevisionsDir)) {
						Files.list(stagedRevisionsDir).use { files ->
							files.filter(Files::isRegularFile).forEach { file ->
								runCatching { json.parseToJsonElement(Files.readString(file)).jsonObject }.getOrNull()?.let { idx ->
									reachableRigObjects.addAll(RigObjects.materializedHashes(idx))
								}
							}
						}
					}
					val reusedRigObjectHashes = HashSet<String>()
					if (canReuseSession) {
						for (revEntry in existingSession!!.listEntriesWithPrefix(rigRevisionsPrefix)) {
							val fileName = revEntry.removePrefix(rigRevisionsPrefix)
							if ('/' !in fileName && fileName.endsWith(".json") && fileName.removeSuffix(".json") in keptRevisionIds) {
								addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(revEntry, existingSession.zipFile, revEntry, existingSession))
							}
						}
						val prefix = "${ProjectFormatV2.RIG_OBJECTS}/"
						for (rigEntry in existingSession.listEntriesWithPrefix(prefix)) {
							val fileName = rigEntry.removePrefix(prefix)
							if (fileName.endsWith(".bin") && '/' !in fileName) {
								val hash = fileName.removeSuffix(".bin")
								if (hash in reachableRigObjects) {
									addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(rigEntry, existingSession.zipFile, rigEntry, existingSession))
									reusedRigObjectHashes.add(hash)
								} else {
									droppedExistingEntries = true
								}
							} else {
								addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(rigEntry, existingSession.zipFile, rigEntry, existingSession))
							}
						}
					}
					if (newRigObjectHashes.isNotEmpty()) {
						RigObjects.writeTo(
							root.resolve(ProjectFormatV2.RIG_OBJECTS),
							newRigObjectHashes.filter { it in reachableRigObjects },
							reusedRigObjectHashes,
						)
					}
					val rigDir = root.resolve(MaterializedRigStore.FOLDER)
					if (Files.isDirectory(rigDir)) {
						Files.walk(rigDir).use { paths ->
							paths.filter(Files::isRegularFile).forEach { file ->
								val rel = rigDir.relativize(file).toString().replace('\\', '/')
								addEntry(ProjectFormatV3.ArchiveSourceEntry.FilePath("${MaterializedRigStore.FOLDER}/$rel", file))
							}
						}
					}

					// Packfiles: incremental reuse or auto-repack (force repack when entries/commits were pruned)
					var needsAutoRepack = false
					if (canReuseSession) {
						val composite = overlayStore as CompositeV3ObjectStore
						val pending = composite.pendingInputs()
						val existingPackCount = existingSession!!.packEntryPairs.size
						val projectedPackCount = existingPackCount + if (pending.isNotEmpty()) 1 else 0
						needsAutoRepack = droppedExistingEntries || projectedPackCount > ProjectFormatV3.AUTO_REPACK_MAX_PACKS

						if (needsAutoRepack) {
							val reachableWithPaths = MerkleTreeV3.collectReachableWithPaths(keptTreeHashes, composite)
							val allInputs = ArrayList<PackObjectInput>(reachableWithPaths.size)
							for ((h, pathAndOrder) in reachableWithPaths) {
								val obj = composite.get(h) ?: continue
								allInputs += PackObjectInput(
									hash = obj.hash,
									type = obj.type,
									encoding = obj.encoding,
									bytes = obj.bytes,
									pathKey = pathAndOrder.first,
									commitOrder = pathAndOrder.second,
								)
							}
							val repacked = PackFileV3Writer.write(
								allInputs,
								compressionLevel = ZstdFrameCodec.LEVEL_REPACK,
								frameTargetBytes = PackFileV3.REPACK_FRAME_TARGET_BYTES,
							)
							requiredCaps.remove(ProjectCapabilities.PACK_ZSTD_V1)
							requiredCaps.remove(ProjectCapabilities.PACK_DEFLATE_V1)
							if (repacked.usesZstd) requiredCaps.add(ProjectCapabilities.PACK_ZSTD_V1)
							if (repacked.usesDeflate) requiredCaps.add(ProjectCapabilities.PACK_DEFLATE_V1)
							addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${repacked.packId}.p2lp", repacked.packBytes))
							addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${repacked.packId}.p2li", repacked.indexBytes))
						} else {
							// Reuse existing packfiles verbatim (zero re-compression!)
							for ((packName, idxName) in existingSession.packEntryPairs) {
								addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(packName, existingSession.zipFile, packName, existingSession))
								addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(idxName, existingSession.zipFile, idxName, existingSession))
							}
							if (pending.isNotEmpty()) {
								val delta = PackFileV3Writer.write(pending, compressionLevel = ZstdFrameCodec.LEVEL_INCREMENTAL)
								if (delta.usesZstd) requiredCaps.add(ProjectCapabilities.PACK_ZSTD_V1)
								if (delta.usesDeflate) requiredCaps.add(ProjectCapabilities.PACK_DEFLATE_V1)
								addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${delta.packId}.p2lp", delta.packBytes))
								addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${delta.packId}.p2li", delta.indexBytes))
							}
						}
					} else {
						val reachableWithPaths = MerkleTreeV3.collectReachableWithPaths(keptTreeHashes, overlayStore)
						val allInputs = ArrayList<PackObjectInput>(reachableWithPaths.size)
						for ((h, pathAndOrder) in reachableWithPaths) {
							val obj = overlayStore.get(h) ?: continue
							allInputs += PackObjectInput(
								hash = obj.hash,
								type = obj.type,
								encoding = obj.encoding,
								bytes = obj.bytes,
								pathKey = pathAndOrder.first,
								commitOrder = pathAndOrder.second,
							)
						}
						val packed = PackFileV3Writer.write(allInputs, compressionLevel = ZstdFrameCodec.LEVEL_INCREMENTAL)
						if (packed.usesZstd) requiredCaps.add(ProjectCapabilities.PACK_ZSTD_V1)
						if (packed.usesDeflate) requiredCaps.add(ProjectCapabilities.PACK_DEFLATE_V1)
						addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${packed.packId}.p2lp", packed.packBytes))
						addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes("${ProjectFormatV3.OBJECTS_PACK_PREFIX}pack-${packed.packId}.p2li", packed.indexBytes))
					}

					// History index & refs
					addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes(ProjectFormatV3.HISTORY_INDEX, ProjectFormatV3.encodeHistoryIndex(commitRecords)))
					for (refEntry in ProjectFormatV3.encodeRefsEntries(effectiveRefs, commitRecords.map { it.id })) {
						addEntry(refEntry)
					}
					staged(5)

					// Optional Head Cache, Embedded Plugins & Thumbnail
					val optionalCaps = LinkedHashSet<String>().apply {
						add(ProjectCapabilities.INDEX_HISTORY_V1)
						if (effectiveRefs.branches.isNotEmpty() || effectiveRefs.tags.isNotEmpty() || effectiveRefs.reflog.isNotEmpty()) {
							add(ProjectCapabilities.REFS_GIT_V1)
						}
					}

					// Project-bundled lightweight plugins (`plugins/index.json` + deduplicated `plugins/<sha256>.p2lplugin`)
					val sourceSession = capture.store.v3Session?.takeIf { !it.isClosed && it.manifest.projectId == capture.projectId }
					if (pluginRefs.isNotEmpty()) {
						val descriptorsByKey = LinkedHashMap<Triple<String, String, String>, EmbeddedPluginDescriptor>()
						for (ref in pluginRefs) {
							val resolved = pluginPackageResolver.resolve(ref)
							if (resolved != null) {
								val normalizedSha = resolved.sha256.lowercase()
								val eligible = ProjectEmbeddedPlugins.shouldEmbedBlob(
									sizeBytes = resolved.sizeBytes,
									embedPolicy = resolved.embedPolicy,
									maxEmbedBytes = maxEmbeddedPluginBytes,
								) && ProjectEmbeddedPlugins.isValidSha256(normalizedSha)
								var effectiveEntryPath: String? = null
								var effectiveSizeBytes = resolved.sizeBytes
								if (eligible) {
									val candidateEntryPath = ProjectEmbeddedPlugins.entryPathForSha256(normalizedSha)
									when {
										candidateEntryPath in addedEntryNames -> {
											effectiveEntryPath = candidateEntryPath
										}
										sourceSession != null && sourceSession.hasEntry(candidateEntryPath) -> {
											addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(candidateEntryPath, sourceSession.zipFile, candidateEntryPath, sourceSession))
											effectiveEntryPath = candidateEntryPath
										}
										resolved.packagePath != null && Files.isRegularFile(resolved.packagePath) -> {
											val actualSize = Files.size(resolved.packagePath)
											effectiveSizeBytes = actualSize
											if (actualSize <= maxEmbeddedPluginBytes) {
												addEntry(ProjectFormatV3.ArchiveSourceEntry.FilePath(candidateEntryPath, resolved.packagePath))
												effectiveEntryPath = candidateEntryPath
											}
										}
										resolved.packageBytes != null -> {
											val bytes = resolved.packageBytes.invoke()
											effectiveSizeBytes = bytes.size.toLong()
											if (effectiveSizeBytes <= maxEmbeddedPluginBytes) {
												addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes(candidateEntryPath, bytes))
												effectiveEntryPath = candidateEntryPath
											}
										}
									}
								}
								val descriptor = EmbeddedPluginDescriptor(
									pluginId = resolved.pluginId,
									version = resolved.version,
									sha256 = normalizedSha,
									entryPath = effectiveEntryPath,
									sizeBytes = effectiveSizeBytes,
									embedPolicy = resolved.embedPolicy.wireValue,
									externalArtifacts = resolved.externalArtifacts,
								)
								descriptorsByKey.putIfAbsent(Triple(descriptor.pluginId, descriptor.version, descriptor.sha256), descriptor)
							} else {
								val existingDesc = sourceSession?.findEmbeddedPlugin(ref)
								if (existingDesc != null) {
									val ep = existingDesc.entryPath
									val reusedEntryPath = if (!ep.isNullOrBlank() && sourceSession.hasEntry(ep)) {
										addEntry(ProjectFormatV3.ArchiveSourceEntry.ZipCopy(ep, sourceSession.zipFile, ep, sourceSession))
										ep
									} else {
										null
									}
									val descriptor = existingDesc.copy(entryPath = reusedEntryPath)
									descriptorsByKey.putIfAbsent(Triple(descriptor.pluginId, descriptor.version, descriptor.sha256), descriptor)
								}
							}
						}
						if (descriptorsByKey.isNotEmpty()) {
							addEntry(
								ProjectFormatV3.ArchiveSourceEntry.Bytes(
									ProjectEmbeddedPlugins.PLUGINS_INDEX,
									ProjectEmbeddedPlugins.encodeIndex(descriptorsByKey.values),
								)
							)
							optionalCaps.add(ProjectCapabilities.EMBEDDED_PLUGINS_V1)
						}
					}
					if (writeHeadCache) {
						capture.history.selections.firstOrNull { it.node.id == capture.history.headNodeId }?.let { head ->
							if (ProjectHeadCache.write(root, head.snapshot, ProjectHeadCache.Key(head.node.revisionId))) {
								optionalCaps.add(ProjectCapabilities.CACHE_HEAD_V1)
								val cacheDir = root.resolve(ProjectHeadCache.FOLDER)
								if (Files.isDirectory(cacheDir)) {
									Files.walk(cacheDir).use { paths ->
										paths.filter(Files::isRegularFile).forEach { file ->
											val rel = cacheDir.relativize(file).toString().replace('\\', '/')
											addEntry(ProjectFormatV3.ArchiveSourceEntry.FilePath("${ProjectHeadCache.FOLDER}/$rel", file))
										}
									}
								}
							}
						}
					}
					capture.thumbnail?.let { addEntry(ProjectFormatV3.ArchiveSourceEntry.Bytes(ProjectThumbnail.ENTRY, it)) }
					addEntry(
						ProjectFormatV3.ArchiveSourceEntry.Bytes(
							"README.txt",
							"PSD2Live project v3. Unencrypted STORED ZIP container with Seekable Zstd packfiles (objects/pack/), fine-grained Merkle Tree snapshots, and 3-layer version governance in manifest.json.\n".encodeToByteArray(),
						)
					)
					staged(6)
					caller.ensureActive()

					// If replacing the currently open v3 archive: prefer O(delta) Append-Only ZIP when eligible
					// (zero copy of unchanged entries, bounded dead space); fall back to full rewrite on repack/compaction.
					if (replacingOpenArchive) {
						val useAppendOnly = canReuseSession && !needsAutoRepack &&
							ProjectFormatV3.canAppendInPlace(existingSession, entries)
						var sessionClosedForReplace = false
						try {
							if (useAppendOnly) {
								ProjectFormatV3.appendStoredArchive(
									target = destination,
									projectId = capture.projectId,
									existingSession = existingSession,
									entries = entries,
									requiredCapabilities = requiredCaps,
									optionalCapabilities = optionalCaps,
									schemaRegistry = schemaRegistry,
									pluginReferences = pluginRefs,
									progress = { progress.report(ProjectStage.PACKING, it) },
									beforeAppend = {
										caller.ensureActive()
										existingSession.close()
										sessionClosedForReplace = true
									},
								)
							} else {
								ProjectFormatV3.writeStoredArchive(
									target = destination,
									projectId = capture.projectId,
									entries = entries,
									requiredCapabilities = requiredCaps,
									optionalCapabilities = optionalCaps,
									schemaRegistry = schemaRegistry,
									pluginReferences = pluginRefs,
									progress = { progress.report(ProjectStage.PACKING, it) },
									beforeReplace = {
										caller.ensureActive()
										existingSession.close()
										sessionClosedForReplace = true
									},
								)
							}
							capture.store.attachV3Session(V3ArchiveSession.open(destination))
						} catch (failure: Throwable) {
							if (sessionClosedForReplace) {
								if (Files.isRegularFile(destination)) {
									runCatching { capture.store.attachV3Session(V3ArchiveSession.open(destination)) }
										.onFailure { capture.store.closeV3Session() }
								} else {
									capture.store.closeV3Session()
								}
							}
							throw failure
						}
					} else {
						ProjectFormatV3.writeStoredArchive(
							target = destination,
							projectId = capture.projectId,
							entries = entries,
							requiredCapabilities = requiredCaps,
							optionalCapabilities = optionalCaps,
							schemaRegistry = schemaRegistry,
							pluginReferences = pluginRefs,
							progress = { progress.report(ProjectStage.PACKING, it) },
							beforeReplace = {
								caller.ensureActive()
								ProjectFormatV2.backupV1(destination)
							},
						)
					}
					ProjectWal.truncate(capture.store.projectRoot(capture.projectId))
					onCommitted()
				}
				capture.history.headNodeId
			}
		} finally {
			staging?.let { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { ProjectArchive.deleteTemporaryDirectory(it) } }
		}
	}

	private suspend fun saveV2(
		capture: ProjectSaveCapture,
		path: Path,
		progress: ProjectProgress,
		onCommitted: () -> Unit,
	): String {
		val caller = kotlinx.coroutines.currentCoroutineContext()
		var staging: Path? = null
		try {
			return saves.withLock {
				val root = withContext(Dispatchers.IO) {
					Files.createTempDirectory("psd2live-project-").also { staging = it }
				}
				withContext(Dispatchers.IO) {
					fun staged(step: Int) = progress.report(ProjectStage.STAGING, step / 6.0)
					staged(0)
					val store = WorkspaceStore(root.resolve("workspace"), rasterSource = capture.store)
					val live = capture.store.projectRoot(capture.projectId)
					val mirror = ArchiveMirror(live.resolve(ArchiveMirror.FOLDER))
					val mirrored = mirror.stage(
						capture.history.selections.map { WorkspaceStore.snapshotKey(it.node.snapshotHash) }.distinct(),
						root,
						live.resolve("blobs"),
						store.projectRoot(capture.projectId).resolve("blobs"),
					)
					val packed = store.packHistory(capture.projectId, capture.history, root, mirrored.keys)
					packed.forEach { (key, revision) -> mirror.record(key, revision.index, root, revision.rasters) }
					staged(1)
					capture.store.copyAuxiliary(
						capture.projectId,
						root.resolve("workspace").resolve(capture.projectId),
						capture.assetCatalog,
						viewImages = false,
					)
					capture.spatial.forEach { (id, spatial) -> store.persistSpatial(capture.projectId, id, spatial) }
					store.persistTasks(capture.projectId, capture.tasks)
					staged(2)
					Files.createDirectories(root.resolve("source"))
					val original = capture.originalSource
					if (original == null) {
						val source = capture.history.selections.single { it.node.parentId == null }.snapshot.source
						Files.write(root.resolve("source/original.psd"), io.github.psd2live.codec.psd.PsdWriter.write(source))
					} else {
						require(Files.isRegularFile(original)) { "Original source is unavailable: $original" }
						val sourceName = if (original.fileName.toString().endsWith(".cmo3", true)) "original.cmo3" else "original.psd"
						ProjectArchive.copyKeepingTime(original, root.resolve("source/$sourceName"))
						capture.auxiliary[OwnedProjectSource.KEY]?.jsonObject?.get("sha256")?.jsonPrimitive?.content?.let { expected ->
							require(ProjectArchive.Digests.of("source/$sourceName", root.resolve("source/$sourceName")).sha256 == expected) {
								"Owned original source bytes no longer match their descriptor"
							}
						}
					}
					val ui = capture.presentation.toMutableMap()
					capture.auxiliary["assetCatalog"]?.let { ui["assetCatalog"] = it }
					capture.auxiliary[OwnedProjectSource.KEY]?.let { ui[OwnedProjectSource.KEY] = it }
					ui["logEntries"] = JsonArray(ui["logEntries"]?.jsonArray.orEmpty().map { entry ->
						val log = entry.jsonObject.toMutableMap()
						log.remove("image")?.jsonPrimitive?.content?.let { encoded ->
							val bytes = java.util.Base64.getDecoder().decode(encoded)
							val hash = PackFileV3.sha256Hex(bytes)
							val imagePath = "images/$hash.png"
							Files.createDirectories(root.resolve("images")); Files.write(root.resolve(imagePath), bytes)
							log["imagePath"] = JsonPrimitive(imagePath)
						}
						JsonObject(log)
					})
					ProjectArchive.writeJson(root.resolve("workspace.json"), JsonObject(ui))
					staged(3)
					ProjectFormatV2.pack(root, capture.projectId)
					staged(4)
					MaterializedRigStore.write(root, capture.history, mirrored)
					staged(5)
					if (writeHeadCache) capture.history.selections.firstOrNull { it.node.id == capture.history.headNodeId }?.let { head ->
						ProjectHeadCache.write(root, head.snapshot, ProjectHeadCache.Key(head.node.revisionId))
					}
					capture.thumbnail?.let { Files.write(root.resolve(ProjectThumbnail.ENTRY), it) }
					Files.writeString(
						root.resolve("README.txt"),
						"PSD2Live project v2. Unencrypted ZIP. manifest.json inventories SHA-256 checksums.\n",
					)
					staged(6)
					caller.ensureActive()
					if (writeArchive != null) writeArchive.invoke(root, path, capture.projectId)
					else ProjectArchive.write(
						root,
						path,
						capture.projectId,
						progress = { progress.report(ProjectStage.PACKING, it) },
					) {
						caller.ensureActive()
						ProjectFormatV2.backupV1(path)
					}
					onCommitted()
				}
				capture.history.headNodeId
			}
		} finally {
			staging?.let { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { ProjectArchive.deleteTemporaryDirectory(it) } }
		}
	}

	suspend fun open(
		path: Path,
		migrationPolicy: LegacyMigrationPolicy = LegacyMigrationPolicy.COMPATIBILITY_ONLY,
		progress: ProjectProgress = ProjectProgress.NONE,
	): OpenedProject = saves.withLock {
		val normalized = path.toAbsolutePath().normalize()
		// Probe the archive once; recover any interrupted append first, then hand open ZipFile + manifest to openV3.
		val probe: Triple<Int, ZipFile, JsonObject>? = withContext(Dispatchers.IO) {
			if (!Files.isRegularFile(normalized)) return@withContext null
			ProjectFormatV3.recoverInterruptedAppendIfNeeded(normalized)
			val zip = runCatching { ZipFile(normalized.toFile()) }.getOrNull() ?: return@withContext null
			val parsed = runCatching {
				val entry = zip.getEntry(ProjectArchive.MANIFEST) ?: return@runCatching null
				val manifest = zip.getInputStream(entry).use {
					json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
				}
				if (manifest["format"]?.jsonPrimitive?.contentOrNull != ProjectManifestV3.FORMAT_NAME) return@runCatching null
				val version = manifest["containerVersion"]?.jsonPrimitive?.intOrNull
					?: manifest["version"]?.jsonPrimitive?.intOrNull
					?: return@runCatching null
				version to manifest
			}.getOrNull()
			if (parsed == null) {
				runCatching { zip.close() }
				null
			} else {
				Triple(parsed.first, zip, parsed.second)
			}
		}
		if (probe != null && probe.first >= ProjectFormatV3.VERSION) {
			return@withLock openV3(normalized, progress, preopenedZip = probe.second, preopenedManifestJson = probe.third)
		}
		val legacyVersion = probe?.first
		probe?.second?.let { runCatching { it.close() } }
		if (legacyVersion != null && legacyVersion < ProjectFormatV3.VERSION && migrationPolicy is LegacyMigrationPolicy.MIGRATE_TO_V3) {
			withContext(Dispatchers.IO) {
				LegacyProjectMigrator.migrate(
					source = normalized,
					options = LegacyMigrationOptions(keepBackup = migrationPolicy.keepBackup),
					progress = { progress.report(ProjectStage.EXTRACTING, it * 0.5) },
				)
			}
			return@withLock openV3(normalized, progress)
		}
		openLegacy(normalized, progress)
	}

	private suspend fun openV3(
		path: Path,
		progress: ProjectProgress,
		preopenedZip: ZipFile? = null,
		preopenedManifestJson: JsonObject? = null,
	): OpenedProject {
		var tempRoot: Path? = null
		var session: V3ArchiveSession? = null
		try {
			return withContext(Dispatchers.IO) {
				progress.report(ProjectStage.EXTRACTING, 0.0)
				val v3 = V3ArchiveSession.open(path, preopenedZip, preopenedManifestJson).also { session = it }
				val root = Files.createTempDirectory("psd2live-project-").toAbsolutePath().normalize().also { tempRoot = it }
				val id = v3.manifest.projectId
				val store = WorkspaceStore(root.resolve("workspace"))
				val projectDir = store.projectRoot(id)

				// Extract ONLY source (streamed directly into OwnedProjectSource — single disk write, no duplicate copy),
				// lightweight auxiliary metadata, and optional head cache.
				// Never extract packfiles, raster assets, rig/ objects, or embedded plugin blobs on open!
				val (sourceEntry, sourceFormat) = when {
					v3.hasEntry("source/original.cmo3") -> "source/original.cmo3" to "cmo3"
					v3.hasEntry("source/original.psd") -> "source/original.psd" to "psd"
					else -> throw IllegalArgumentException("Project has no original source")
				}
				// Overlap disk extraction (source + auxiliary + head cache) with CPU-heavy HEAD raster decoding!
				val extractionJob = async(Dispatchers.IO) {
					val owned = v3.zipFile.getInputStream(v3.zipFile.getEntry(sourceEntry)).use { input ->
						OwnedProjectSource.captureStream(store.root, sourceFormat, input)
					}
					for (auxEntry in v3.listEntriesWithPrefix("auxiliary/")) {
						val rel = auxEntry.removePrefix("auxiliary/")
						val dst = projectDir.resolve(rel).normalize()
						require(dst.startsWith(projectDir)) { "Auxiliary entry escapes project" }
						v3.copyEntryToFile(auxEntry, dst)
					}
					for (entryName in v3.listEntriesWithPrefix("${ProjectHeadCache.FOLDER}/")) {
						val dst = root.resolve(entryName).normalize()
						require(dst.startsWith(root)) { "Entry escapes project root: $entryName" }
						v3.copyEntryToFile(entryName, dst)
					}
					owned
				}

				progress.report(ProjectStage.EXTRACTING, 0.5)

				// Load history lazily (only HEAD snapshot + its rasters are decoded on open, lock-free via FileChannel!)
				val tree = store.loadHistoryFromV3(id, v3)
				val owned = extractionJob.await()
				val sourceFile = owned.path
				progress.report(ProjectStage.EXTRACTING, 1.0)
				progress.report(ProjectStage.READING, 0.0)
				progress.report(ProjectStage.READING, 0.6)

				// Seed optional head cache (non-authoritative)
				ProjectHeadCache.seed(root, ProjectHeadCache.Key(tree.head().node.revisionId))

				val uiBytes = requireNotNull(v3.readStoredOrEntryBytes("workspace.json")) { "Missing workspace.json" }
				val ui = json.parseToJsonElement(uiBytes.decodeToString()).jsonObject.toMutableMap()
				ui["logEntries"] = JsonArray(ui["logEntries"]?.jsonArray.orEmpty().map { entry ->
					val log = entry.jsonObject.toMutableMap()
					log.remove("imagePath")?.jsonPrimitive?.content?.let { name ->
						require(!Path.of(name).isAbsolute && !name.contains("..")) { "Invalid log image reference" }
						val imgBytes = requireNotNull(v3.readStoredOrEntryBytes(name)) { "Missing log image: $name" }
						log["image"] = JsonPrimitive(java.util.Base64.getEncoder().encodeToString(imgBytes))
					}
					JsonObject(log)
				})

				ui[OwnedProjectSource.KEY]?.let { require(it == owned.descriptor) { "Original source descriptor does not match the archived bytes" } }
				ui[OwnedProjectSource.KEY] = owned.descriptor
				store.validateAssetCatalog(id, WorkspaceAssetCatalog.read(JsonObject(ui)) ?: store.existingAssetCatalog(id))
				progress.report(ProjectStage.READING, 1.0)

				OpenedProject(
					projectId = id,
					file = path,
					directory = root,
					source = sourceFile,
					presentation = JsonObject(ui),
					history = tree,
					store = store,
					formatVersion = v3.manifest.containerVersion,
					pluginReferences = v3.manifest.pluginReferences.toSet(),
					refs = v3.refs,
					v3Session = v3,
				)
			}
		} catch (failure: Throwable) {
			runCatching { session?.close() }
			if (session == null) runCatching { preopenedZip?.close() }
			tempRoot?.let { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { ProjectArchive.deleteTemporaryDirectory(it) } }
			throw failure
		}
	}

	private suspend fun openLegacy(path: Path, progress: ProjectProgress): OpenedProject {
		var extracted: Path? = null
		try {
			return withContext(Dispatchers.IO) {
				progress.report(ProjectStage.EXTRACTING, 0.0)
				val root = ProjectArchive.extract(path) { progress.report(ProjectStage.EXTRACTING, it) }.also { extracted = it }
				progress.report(ProjectStage.READING, 0.0)
				val manifest = ProjectArchive.readJson(root.resolve("manifest.json"))
				val id = manifest.getValue("projectId").jsonPrimitive.content
				val version = manifest.getValue("version").jsonPrimitive.int
				val packedReferences = if (version == ProjectFormatV2.VERSION) ProjectFormatV2.unpack(root, id) else null
				val store = WorkspaceStore(root.resolve("workspace"))
				progress.report(ProjectStage.READING, 0.3)
				val tree = withContext(Dispatchers.IO) { store.loadHistory(id) ?: error("Project has no history") }
				val pluginReferences = packedReferences ?: store.legacyPluginReferences(id, tree.nodes().map { it.snapshotHash })
				progress.report(ProjectStage.READING, 0.7)
				ProjectHeadCache.seed(root, ProjectHeadCache.Key(tree.head().node.revisionId))
				MaterializedRigStore.adopt(root)
				val ui = ProjectArchive.readJson(root.resolve("workspace.json")).toMutableMap()
				ui["logEntries"] = JsonArray(ui["logEntries"]?.jsonArray.orEmpty().map { entry ->
					val log = entry.jsonObject.toMutableMap()
					log.remove("imagePath")?.jsonPrimitive?.content?.let { name ->
						val image = root.resolve(name).normalize()
						require(!Path.of(name).isAbsolute && image.startsWith(root) && Files.isRegularFile(image)) { "Invalid log image reference" }
						log["image"] = JsonPrimitive(java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(image)))
					}
					JsonObject(log)
				})
				val source = root.resolve("source/original.cmo3").takeIf(Files::isRegularFile) ?: root.resolve("source/original.psd")
				require(Files.isRegularFile(source)) { "Project has no original source" }
				val owned = OwnedProjectSource.capture(store.root, source)
				ui[OwnedProjectSource.KEY]?.let { require(it == owned.descriptor) { "Original source descriptor does not match the archived bytes" } }
				ui[OwnedProjectSource.KEY] = owned.descriptor
				store.validateAssetCatalog(id, WorkspaceAssetCatalog.read(JsonObject(ui)) ?: store.existingAssetCatalog(id))
				progress.report(ProjectStage.READING, 1.0)
				OpenedProject(
					projectId = id,
					file = path,
					directory = root,
					source = source,
					presentation = JsonObject(ui),
					history = tree,
					store = store,
					formatVersion = version,
					pluginReferences = pluginReferences,
					refs = ProjectRefsState(headNodeId = tree.head().node.id),
				)
			}
		} catch (failure: Throwable) {
			extracted?.let { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { ProjectArchive.deleteTemporaryDirectory(it) } }
			throw failure
		}
	}
}

/** What a save or an open is doing; a stage runs once, in this order within a save or an open. */
internal enum class ProjectStage {
	/** Save: writing the history, assets and caches into a staging directory. */
	STAGING,
	/** Save: packing the staging directory into the archive and reading it back. */
	PACKING,
	/** Open: unpacking and checking the archive. */
	EXTRACTING,
	/** Open: reading the history and the caches out of the unpacked archive. */
	READING,
}

/** Sees each [ProjectStage] and the share of it done, from 0 to 1, on the thread doing the work. */
internal fun interface ProjectProgress {
	fun report(stage: ProjectStage, fraction: Double)

	companion object {
		val NONE = ProjectProgress { _, _ -> }
	}
}

/** A save reads one captured history and presentation, never a live UI object. */
internal data class ProjectSaveCapture(
	val projectId: String,
	val history: WorkspaceHistoryState<WorkspaceDocument>,
	val presentation: JsonObject,
	val originalSource: Path?,
	val store: WorkspaceStore,
	val spatial: Map<String, WorkspaceViewSpatialMetadata> = emptyMap(),
	val tasks: List<WorkspaceTaskSnapshot> = emptyList(),
	val auxiliary: JsonObject = JsonObject(emptyMap()),
	/** The PNG written as [ProjectThumbnail.ENTRY]; null leaves the archive without one. */
	val thumbnail: ByteArray? = null,
	/** When false (default), persists only milestones (HEAD + root + tags + branches) while keeping full Session Undo in memory. */
	val persistFullHistory: Boolean = false,
) {
	val assetCatalog = WorkspaceAssetCatalog.read(auxiliary) ?: store.existingAssetCatalog(projectId)
}

/** Extraction stays owned until a workspace adopts it; failed opens always clean up. */
internal class OpenedProject(
	val projectId: String,
	val file: Path,
	private val directory: Path,
	val source: Path,
	val presentation: JsonObject,
	val history: io.github.psd2live.history.WorkspaceHistoryTree<WorkspaceDocument>,
	val store: WorkspaceStore,
	/** The archive's format version (1, 2, or 3). */
	val formatVersion: Int = ProjectFormatV3.VERSION,
	val pluginReferences: Set<JsonObject> = emptySet(),
	val refs: ProjectRefsState = ProjectRefsState(headNodeId = history.head().node.id),
	private val v3Session: V3ArchiveSession? = null,
) : AutoCloseable {
	private var owned = true

	val storageStats: ProjectStorageStats? get() = v3Session?.storageStats() ?: ProjectFormatV3.inspectStats(file)

	fun diffNodes(baseNodeId: String, tipNodeId: String): MerkleTreeDiff? =
		v3Session?.diffNodes(baseNodeId, tipNodeId)

	fun listEmbeddedPlugins(): List<EmbeddedPluginDescriptor> =
		v3Session?.listEmbeddedPlugins().orEmpty()

	fun openEmbeddedPluginBytes(sha256: String): ByteArray? =
		v3Session?.openEmbeddedPluginBytes(sha256)

	fun extractEmbeddedPlugin(sha256: String, target: Path): Boolean =
		v3Session?.extractEmbeddedPlugin(sha256, target) ?: false

	fun transferDirectory(): Path {
		check(owned) { "Project directory ownership already transferred" }
		owned = false
		return directory
	}

	override fun close() {
		if (owned) {
			runCatching { v3Session?.close() }
			store.closeV3Session()
			ProjectArchive.deleteTemporaryDirectory(directory)
			owned = false
		}
	}
}
