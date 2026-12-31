package io.github.psd2live.project

import io.github.psd2live.document.*
import io.github.psd2live.util.IdentityWeakCache
import io.github.psd2live.history.WorkspaceHistoryNode
import io.github.psd2live.history.WorkspaceHistorySelection
import io.github.psd2live.history.WorkspaceHistoryState
import io.github.psd2live.history.WorkspaceHistoryTree
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.lang.ref.SoftReference
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceGroup
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.ParameterKind
import java.io.ByteArrayOutputStream
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import io.github.psd2live.document.settings.MotionPresetSettings

/**
 * Disk repository for Agent workspace state. History node, snapshot, raster and staged-asset files
 * are immutable/content-addressed. Only HEAD and the task checkpoint document are atomically replaced.
 */
internal class WorkspaceStore(
	internal val root: Path = defaultRoot(),
	/**
	 * A store whose raster files this one takes instead of encoding the pixels again: a save stages the live
	 * working store's PNG for every raster it already holds, linked (or copied with its attributes).
	 */
	private val rasterSource: WorkspaceStore? = null,
) {
	private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
	/**
	 * Content-addressed files (snapshots, nodes, journal chunks, payloads, rasters) this store wrote or found. They
	 * never change or go away, so a commit stats only the files new to it instead of every node of the history.
	 */
	private val stored: MutableSet<Path> = java.util.concurrent.ConcurrentHashMap.newKeySet()
	@Volatile
	internal var v3Session: V3ArchiveSession? = null

	internal fun attachV3Session(session: V3ArchiveSession) {
		val previous = v3Session
		v3Session = session
		if (previous != null && previous !== session) {
			runCatching { previous.close() }
		}
		// Rig objects and authored revisions of an archive are read lazily; every newly attached session
		// (open, save-over-open, repack/GC reattach) must be registered with RigObjects.
		MaterializedRigStore.adoptFromV3(session)
		io.github.psd2live.document.RigObjects.addFolder(
			projectRoot(session.manifest.projectId).resolve(ProjectArchive.WORKING_RIG_OBJECTS),
		)
	}

	internal fun closeV3Session() {
		v3Session?.let { runCatching { it.close() } }
		v3Session = null
	}

	/**
	 * Temporarily detaches an open v3 session targeting [target] while [block] replaces the archive on disk
	 * (required on Windows where an open ZipFile prevents atomic file replacement), then re-attaches it.
	 */
	internal fun <T> withDetachedV3Session(target: Path, block: () -> T): T {
		val normalized = target.toAbsolutePath().normalize()
		val existing = v3Session
		if (existing == null || existing.archivePath != normalized) return block()
		closeV3Session()
		return try {
			block()
		} finally {
			if (Files.isRegularFile(normalized)) {
				runCatching { attachV3Session(V3ArchiveSession.open(normalized)) }
			}
		}
	}

	private fun isStored(path: Path): Boolean = path in stored || Files.isRegularFile(path).also { if (it) stored.add(path) }

    /**
     * Copies [projectId]'s auxiliary data to [target]. [viewImages] includes the PNG of every view the agent tools
     * rendered: nothing reads them back, and a long session left hundreds in each saved project, so saving leaves
     * them out. The views' spatial references stay, since assets placed from a view name it.
     */
    @Synchronized
    internal fun copyAuxiliary(projectId: String, target: Path, targetProjectId: String = projectId,
                               viewImages: Boolean = true) {
        val source = projectRoot(projectId)
        for (folder in listOf("assets", "views", "view-images", "workflow")) {
            if (folder == "view-images" && !viewImages) continue
            val directory = source.resolve(folder)
            if (!Files.isDirectory(directory)) continue
            Files.walk(directory).use { paths -> paths.filter(Files::isRegularFile).forEach { file ->
                val destination = target.resolve(source.relativize(file))
                Files.createDirectories(destination.parent)
                if (folder == "workflow" && targetProjectId != projectId) {
                    ProjectArchive.writeJson(destination, JsonObject(readJson(file) + ("project_id" to JsonPrimitive(targetProjectId))))
                } else ProjectArchive.copyKeepingTime(file, destination, StandardCopyOption.REPLACE_EXISTING)
            } }
        }
        // Staged assets' rasters as PNG, including assets not yet used by a layer: the stored PNG when there is
        // one, else (a legacy .rgba.gz blob) encoded from the pixels.
        val assets = source.resolve("assets")
        if (Files.isDirectory(assets)) Files.list(assets).use { paths -> paths.filter(Files::isRegularFile).forEach { file ->
            val metadata = readJson(file)
            val id = metadata.requiredString("id")
            val name = rasterFileName(metadata.requiredString("rgbaBlob"), metadata.requiredInt("pixelWidth"), metadata.requiredInt("pixelHeight"))
            if (linkRaster(source.resolve("blobs").resolve(name), target.resolve("blobs").resolve(name))) return@forEach
            val asset = loadAsset(projectId, id)!!
            persistRaster(target, asset.rgba, asset.public.pixelWidth, asset.public.pixelHeight)
        } }
    }

	@Synchronized
	fun loadHistory(
		projectId: String,
		snapshotUpgrader: (JsonObject) -> JsonObject = { it },
	): WorkspaceHistoryTree<WorkspaceDocument>? {
		val project = projectRoot(projectId)
		val headFile = project.resolve("HEAD.json")
		val nodesDirectory = project.resolve("history/nodes")
		if (!Files.isRegularFile(headFile) || !Files.isDirectory(nodesDirectory)) return null
		io.github.psd2live.document.RigObjects.addFolder(project.resolve(ProjectArchive.WORKING_RIG_OBJECTS))
		val headDocument = readJson(headFile)
        val headId = headDocument.requiredString("headNodeId")
		val nodeFiles = Files.list(nodesDirectory).use { stream ->
			stream.filter(Files::isRegularFile).sorted().toList()
		}
		if (nodeFiles.isEmpty()) return null
		val nodes = nodeFiles.map { nodeFile ->
			val nodeJson = readJson(nodeFile)
			WorkspaceHistoryNode(
				id = nodeJson.requiredString("id"),
				parentId = nodeJson.optionalString("parentId"),
				revisionId = nodeJson.requiredString("revisionId"),
				snapshotHash = nodeJson.requiredString("snapshotHash"),
				summary = nodeJson.requiredString("summary"),
				actor = nodeJson.requiredString("actor"),
				taskId = nodeJson.optionalString("taskId"),
				createdAt = Instant.parse(nodeJson.requiredString("createdAt")),
			)
		}.sortedWith(compareBy<WorkspaceHistoryNode> { it.createdAt }.thenBy { it.id })
		for (node in nodes) require(hasSnapshot(project, fileKey(node.snapshotHash))) { "History snapshot is missing for ${node.id}" }
		// Each revision is read when first used: opening reads the head, not the whole history. Revisions read
		// later share the journal entries, bakes and rasters read before them.
		val shared = SharedContent()
		val rasters = HashMap<String, ByteArray>()
		val documents = HashMap<String, Lazy<WorkspaceDocument>>()
		val selections = nodes.map { node ->
			val document = documents.getOrPut(node.snapshotHash) {
				lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
					synchronized(shared) {
						val snapshot = readSnapshot(project, fileKey(node.snapshotHash), shared)
						rasters.putAll(loadRasters(project, listOf(snapshot), rasters.keys))
						decodeDocument(snapshot, project, rasters, shared.bakeResults, snapshotUpgrader)
					}
				}
			}
			WorkspaceHistorySelection.lazy(node) { document.value }
		}
		val order = headDocument["nodeOrder"]?.jsonArray?.map { it.jsonPrimitive.content }
        val ordered = if (order != null) {
            require(order.size == selections.size && order.toSet() == selections.map { it.node.id }.toSet()) { "Invalid history node order" }
            val byId = selections.associateBy { it.node.id }; order.map { byId.getValue(it) }
        } else selections
        return WorkspaceHistoryTree.restore(ordered, headId).also { it.head().snapshot }
	}

	/**
	 * Loads a Project Format v3 history lazily from [session] without extracting the archive.
	 * Only the HEAD revision is decoded on open; historical revisions load on demand from packfiles.
	 */
	@Synchronized
	internal fun loadHistoryFromV3(
		projectId: String,
		session: V3ArchiveSession,
		snapshotUpgrader: (JsonObject) -> JsonObject = { it },
	): WorkspaceHistoryTree<WorkspaceDocument> {
		attachV3Session(session)
		val project = projectRoot(projectId)
		val commits = session.commits
		require(commits.isNotEmpty()) { "v3 project has no history" }
		val shared = SharedContent()
		val rasterCache = HashMap<String, SoftReference<ByteArray>>()
		val documents = HashMap<String, Lazy<WorkspaceDocument>>()
		val selections = commits.map { commit ->
			val node = commit.toHistoryNode()
			val document = documents.getOrPut(commit.snapshotHash) {
				lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
					synchronized(shared) {
						val snapshot = session.readSnapshotByTreeHash(commit.treeHash)
						val liveRasters = HashMap<String, ByteArray>()
						val iter = rasterCache.entries.iterator()
						while (iter.hasNext()) {
							val entry = iter.next()
							val bytes = entry.value.get()
							if (bytes != null) liveRasters[entry.key] = bytes else iter.remove()
						}
						val newlyLoaded = loadRasters(project, listOf(snapshot), liveRasters.keys)
						for ((k, v) in newlyLoaded) {
							liveRasters[k] = v
							rasterCache[k] = SoftReference(v)
						}
						decodeDocument(snapshot, project, liveRasters, shared.bakeResults, snapshotUpgrader)
					}
				}
			}
			WorkspaceHistorySelection.lazy(node) { document.value }
		}
		val order = session.nodeOrder
		val ordered = if (order.size == selections.size && order.toSet() == selections.map { it.node.id }.toSet()) {
			val byId = selections.associateBy { it.node.id }
			order.map { byId.getValue(it) }
		} else selections
		return WorkspaceHistoryTree.restore(ordered, session.refs.headNodeId).also { it.head().snapshot }
	}

	/** Replays valid crash-safe WAL records to recover HEAD and node metadata after an abnormal exit. */
	@Synchronized
	internal fun recoverFromWal(projectId: String): Boolean {
		val project = projectRoot(projectId)
		val records = ProjectWal.readValidRecords(project)
		if (records.isEmpty()) return false
		val existingIds = LinkedHashSet<String>()
		val headFile = project.resolve("HEAD.json")
		if (Files.isRegularFile(headFile)) {
			runCatching { readJson(headFile) }.getOrNull()?.get("nodeOrder")?.jsonArray
				?.mapNotNull { it.jsonPrimitive.contentOrNull }?.let { existingIds.addAll(it) }
		}
		var recovered = false
		var lastHead: String? = null
		for (rec in records) {
			val snapKey = fileKey(rec.snapshotHash)
			if (!hasSnapshot(project, snapKey)) continue
			val nodePath = project.resolve("history/nodes/${fileKey(rec.nodeId)}.json")
			if (!Files.isRegularFile(nodePath)) {
				val node = WorkspaceHistoryNode(
					id = rec.nodeId,
					parentId = rec.parentId,
					revisionId = rec.revisionId,
					snapshotHash = rec.snapshotHash,
					summary = rec.summary,
					actor = rec.actor,
					taskId = rec.taskId,
					createdAt = Instant.parse(rec.createdAt),
				)
				writeImmutable(nodePath, encodeNode(node).toString().encodeToByteArray())
				stored.add(nodePath)
				recovered = true
			}
			existingIds.add(rec.nodeId)
			lastHead = rec.headNodeId
		}
		if (lastHead != null) {
			val nodesDir = project.resolve("history/nodes")
			if (Files.isDirectory(nodesDir)) {
				val diskNodes = Files.list(nodesDir).use { s ->
					s.filter(Files::isRegularFile).map { readJson(it) }.toList()
				}.sortedWith(compareBy<JsonObject> { Instant.parse(it.requiredString("createdAt")) }.thenBy { it.requiredString("id") })
				val diskIds = diskNodes.map { it.requiredString("id") }.toSet()
				existingIds.retainAll(diskIds)
				for (n in diskNodes) existingIds.add(n.requiredString("id"))
			}
			val currentHead = if (Files.isRegularFile(headFile)) {
				runCatching { readJson(headFile).optionalString("headNodeId") }.getOrNull()
			} else null
			if (currentHead != lastHead || recovered) {
				writeAtomic(
					headFile,
					buildJsonObject {
						put("version", STORE_VERSION)
						put("headNodeId", lastHead)
						putJsonArray("nodeOrder") { existingIds.forEach { add(JsonPrimitive(it)) } }
					}.toString().encodeToByteArray(),
				)
				return true
			}
		}
		return recovered
	}

	internal fun encodeDocumentForV3(document: WorkspaceDocument, project: Path): JsonObject =
		encodeDocument(document, project)

	/** Whether revision [key]'s snapshot is stored: as a snapshot file or in a v3 session. */
	private fun hasSnapshot(project: Path, key: String): Boolean =
		isStored(project.resolve("history/snapshots/$key.json")) ||
			v3Session?.treeHashForSnapshotKey(key) != null

	/** Revision [key]'s self-contained snapshot, from its snapshot file or v3 session. */
	private fun readSnapshot(project: Path, key: String, shared: SharedContent): JsonObject {
		val file = project.resolve("history/snapshots/$key.json")
		if (Files.isRegularFile(file)) return expandSnapshot(project, readJson(file), shared)
		return requireNotNull(v3Session?.readSnapshotByKey(key)) { "Missing snapshot: $key" }
	}

	internal fun legacyPluginReferences(projectId: String, snapshotHashes: Collection<String>): Set<JsonObject> = buildSet {
		val snapshots = projectRoot(projectId).resolve("history/snapshots")
		for (hash in snapshotHashes.toSet()) {
			val file = snapshots.resolve("${fileKey(hash)}.json")
			if (!Files.isRegularFile(file)) continue
			val stack = ((readJson(file)["rigEdits"] as? JsonObject)?.get("modifierStack") as? JsonObject) ?: continue
			addAll(RigModifierJson.pluginReferenceObjects(stack))
		}
	}

	private data class HistoryPersistKey(
		val projectId: String,
		val headNodeId: String,
		val nodeKeys: List<Pair<String, String>>,
	)

	private var lastPersistedHistoryKey: HistoryPersistKey? = null

	private fun historyPersistKey(projectId: String, state: WorkspaceHistoryState<WorkspaceDocument>): HistoryPersistKey =
		HistoryPersistKey(
			projectId = projectId,
			headNodeId = state.headNodeId,
			nodeKeys = state.selections.map { it.node.id to it.node.snapshotHash },
		)

	/** Writes [state]'s history nodes, HEAD and the snapshot of each revision this store does not have. */
	@Synchronized
	fun persistHistory(projectId: String, state: WorkspaceHistoryState<WorkspaceDocument>) {
		val project = projectRoot(projectId)
		if (!Files.isDirectory(project.resolve("history"))) stored.removeIf { it.startsWith(project) }
		for (selection in state.selections) {
			val nodePath = project.resolve("history/nodes/${fileKey(selection.node.id)}.json")
			if (nodePath in stored) continue
			val snapshotPath = project.resolve("history/snapshots/${fileKey(selection.node.snapshotHash)}.json")
			val key = fileKey(selection.node.snapshotHash)
			if (!hasSnapshot(project, key)) {
				val snapshotBytes = shareContent(encodeDocument(selection.snapshot, project), project).toString().encodeToByteArray()
				writeAtomic(snapshotPath, snapshotBytes, replace = false, pretty = false)
				stored.add(snapshotPath)
			}
			if (!isStored(nodePath)) writeImmutable(nodePath, encodeNode(selection.node).toString().encodeToByteArray())
			stored.add(nodePath)
		}
		writeAtomic(
			project.resolve("HEAD.json"),
			buildJsonObject {
				put("version", STORE_VERSION)
				put("headNodeId", state.headNodeId)
                putJsonArray("nodeOrder") { state.selections.forEach { add(JsonPrimitive(it.node.id)) } }
			}.toString().encodeToByteArray(),
		)
		state.selections.firstOrNull { it.node.id == state.headNodeId }?.node?.let { headNode ->
			ProjectWal.append(
				project,
				ProjectWal.WalRecord(
					headNodeId = state.headNodeId,
					nodeId = headNode.id,
					parentId = headNode.parentId,
					revisionId = headNode.revisionId,
					snapshotHash = headNode.snapshotHash,
					summary = headNode.summary,
					actor = headNode.actor,
					taskId = headNode.taskId,
					createdAt = headNode.createdAt.toString(),
				),
			)
		}
		lastPersistedHistoryKey = historyPersistKey(projectId, state)
	}

	@Synchronized
    fun persistWorkflow(projectId: String, id: String, value: JsonObject) {
        writeImmutable(projectRoot(projectId).resolve("workflow/${fileKey(id)}.json"), value.toString().encodeToByteArray())
    }

    @Synchronized
    fun loadWorkflow(projectId: String, id: String): JsonObject {
        val path = projectRoot(projectId).resolve("workflow/${fileKey(id)}.json")
        require(Files.isRegularFile(path)) { "Workflow record not found: $id" }
        return readJson(path).also { require(it.requiredString("id") == id) }
    }

    @Synchronized
    fun registrationsForAsset(projectId: String, assetId: String): List<JsonObject> {
        val directory=projectRoot(projectId).resolve("workflow")
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { paths -> paths.filter(Files::isRegularFile).sorted().map { readJson(it) }
            .filter { it.optionalString("kind")=="registration" && it.optionalString("asset_id")==assetId }.toList() }
    }

    @Synchronized
	fun persistAsset(projectId: String, asset: WorkspacePngAsset) {
		val project = projectRoot(projectId)
		val blobHash = persistRaster(project, asset.rgba, asset.public.pixelWidth, asset.public.pixelHeight)
		val value = asset.public
		val metadata = buildJsonObject {
			put("version", STORE_VERSION)
			put("id", value.id)
			put("sha256", value.sha256)
            put("details", value.details)
            asset.originalPng?.let { put("originalPng", java.util.Base64.getEncoder().encodeToString(it)) }
			put("pixelWidth", value.pixelWidth)
			put("pixelHeight", value.pixelHeight)
			put("rgbaBlob", blobHash)
			put("coordinateSpace", value.placement.coordinateSpace)
			put("sourceViewId", value.placement.sourceViewId)
			putBounds("canvasRect", value.placement.canvasRect.left, value.placement.canvasRect.top, value.placement.canvasRect.right, value.placement.canvasRect.bottom)
		}
		writeImmutable(project.resolve("assets/${fileKey(value.id)}.json"), metadata.toString().encodeToByteArray())
	}

	@Synchronized
	fun loadAsset(projectId: String, assetId: String): WorkspacePngAsset? {
		val project = projectRoot(projectId)
		val (objectValue, public) = assetMetadata(project, assetId) ?: return null
		return WorkspacePngAsset(
			public = public,
			rgba = loadRaster(project, objectValue.requiredString("rgbaBlob"), public.pixelWidth, public.pixelHeight),
            originalPng = objectValue.optionalString("originalPng")?.let { java.util.Base64.getDecoder().decode(it) },
		)
	}

	/** [assetId]'s stored metadata and public description, without its raster; null when it is not stored. */
	private fun assetMetadata(project: Path, assetId: String): Pair<JsonObject, WorkspaceImportedPngAsset>? {
		val file = project.resolve("assets/${fileKey(assetId)}.json")
		if (!Files.isRegularFile(file)) return null
		val objectValue = readJson(file)
		require(objectValue.requiredString("id") == assetId) { "Stored asset identity mismatch" }
		val width = objectValue.requiredInt("pixelWidth")
		val height = objectValue.requiredInt("pixelHeight")
		val rect = objectValue.requiredObject("canvasRect")
		val bounds = io.github.psd2live.document.Bounds(rect.requiredFloat("left"), rect.requiredFloat("top"), rect.requiredFloat("right"), rect.requiredFloat("bottom"))
		val placement = WorkspaceCanvasPlacement(
			coordinateSpace = objectValue.requiredString("coordinateSpace"),
			canvasRect = bounds,
			imagePixelWidth = width,
			imagePixelHeight = height,
			canvasUnitsPerPixelX = bounds.width / width,
			canvasUnitsPerPixelY = bounds.height / height,
			sourceViewId = objectValue.requiredString("sourceViewId"),
		)
		return objectValue to WorkspaceImportedPngAsset(assetId, objectValue.requiredString("sha256"), width, height, placement,
			objectValue["details"] as? JsonObject ?: JsonObject(emptyMap()))
	}

	@Synchronized
	fun persistView(projectId: String, view: WorkspaceRenderedView) {
        persistSpatial(projectId, view.viewId, view.spatial)
        val project = projectRoot(projectId)
        val hash = sha256(view.png)
        writeImmutable(project.resolve("view-images/$hash.png"), view.png)
        writeImmutable(project.resolve("view-images/${fileKey(view.viewId)}.json"), buildJsonObject {
            put("viewId", view.viewId); put("image", "$hash.png");put("revisionId",view.revisionId)
            putJsonObject("parameters") { view.appliedParameters.forEach { (id,value)->put(id,value) } }
            putJsonArray("annotatedDeformerIds") { view.annotatedDeformerIds.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("annotatedLayerIds") { view.annotatedLayerIds.forEach { add(JsonPrimitive(it)) } }
            put("pointIndices",view.pointIndices)
        }.toString().encodeToByteArray())
    }

    @Synchronized
    fun persistSpatial(projectId: String, viewId: String, spatial: WorkspaceViewSpatialMetadata) {
		val project = projectRoot(projectId)
		val metadata = buildJsonObject {
			put("version", STORE_VERSION)
			put("viewId", viewId)
			put("coordinateSpace", spatial.coordinateSpace)
			put("pixelWidth", spatial.pixelWidth)
			put("pixelHeight", spatial.pixelHeight)
			put("canvasWidth", spatial.canvasWidth)
			put("canvasHeight", spatial.canvasHeight)
			putBounds("requestedViewRect", spatial.requestedViewRect.left, spatial.requestedViewRect.top, spatial.requestedViewRect.right, spatial.requestedViewRect.bottom)
			putBounds("viewRect", spatial.viewRect.left, spatial.viewRect.top, spatial.viewRect.right, spatial.viewRect.bottom)
			spatial.focusRect?.let { putBounds("focusRect", it.left, it.top, it.right, it.bottom) }
			putJsonArray("focusLayerIds") { spatial.focusLayerIds.forEach { add(JsonPrimitive(it)) } }
			spatial.objectScale?.let { put("objectScale", it) }
			put("canvasUnitsPerPixelX", spatial.canvasUnitsPerPixelX)
			put("canvasUnitsPerPixelY", spatial.canvasUnitsPerPixelY)
		}
		writeImmutable(project.resolve("views/${fileKey(viewId)}.json"), metadata.toString().encodeToByteArray())
	}

	@Synchronized
	fun loadSpatial(projectId: String, viewId: String): WorkspaceViewSpatialMetadata? {
		val file = projectRoot(projectId).resolve("views/${fileKey(viewId)}.json")
		if (!Files.isRegularFile(file)) return null
		val metadata = readJson(file)
		require(metadata.requiredString("viewId") == viewId) { "Stored View identity mismatch" }
		fun bounds(name: String): io.github.psd2live.document.Bounds {
			val value = metadata.requiredObject(name)
			return io.github.psd2live.document.Bounds(
				value.requiredFloat("left"),
				value.requiredFloat("top"),
				value.requiredFloat("right"),
				value.requiredFloat("bottom"),
			)
		}
		return WorkspaceViewSpatialMetadata(
			coordinateSpace = metadata.requiredString("coordinateSpace"),
			pixelWidth = metadata.requiredInt("pixelWidth"),
			pixelHeight = metadata.requiredInt("pixelHeight"),
			canvasWidth = metadata.requiredFloat("canvasWidth"),
			canvasHeight = metadata.requiredFloat("canvasHeight"),
			requestedViewRect = bounds("requestedViewRect"),
			viewRect = bounds("viewRect"),
			focusRect = metadata["focusRect"]?.let { bounds("focusRect") },
			focusLayerIds = metadata.optionalArray("focusLayerIds").map { it.jsonPrimitive.content },
			objectScale = metadata["objectScale"]?.jsonPrimitive?.floatOrNull,
			canvasUnitsPerPixelX = metadata.requiredFloat("canvasUnitsPerPixelX"),
			canvasUnitsPerPixelY = metadata.requiredFloat("canvasUnitsPerPixelY"),
		)
	}

	@Synchronized
	fun persistTasks(projectId: String, tasks: List<WorkspaceTaskSnapshot>) {
		val project = projectRoot(projectId)
		writeAtomic(project.resolve("tasks.json"), buildJsonObject {
			put("version", STORE_VERSION)
			putJsonArray("tasks") { tasks.forEach { add(encodeTask(it)) } }
		}.toString().encodeToByteArray())
	}

	@Synchronized
	fun loadTasks(projectId: String): List<WorkspaceTaskSnapshot> {
		val file = projectRoot(projectId).resolve("tasks.json")
		if (!Files.isRegularFile(file)) return emptyList()
		return readJson(file).optionalArray("tasks").map(::decodeTask)
	}

    /** Publish the checkpoint only after every historical node it references is on disk. */
    @Synchronized
    internal fun persistRecoveryCheckpoint(projectId: String, history: WorkspaceHistoryState<WorkspaceDocument>,
                                           checkpoint: WorkspaceRecoveryCheckpoint) {
        require(history.headNodeId == checkpoint.historyHead) { "Recovery checkpoint belongs to another history HEAD" }
        val headFile = projectRoot(projectId).resolve("HEAD.json")
        if (lastPersistedHistoryKey != historyPersistKey(projectId, history) || !Files.isRegularFile(headFile)) {
            persistHistory(projectId, history)
        }
        writeAtomic(projectRoot(projectId).resolve("recovery.json"), buildJsonObject {
            put("version", 1)
            put("loadingIdentity", checkpoint.loadingIdentity)
            put("state", checkpoint.state)
            put("historyHead", checkpoint.historyHead)
            put("presentation", checkpoint.presentation)
            put("auxiliary", checkpoint.auxiliary)
            putJsonArray("tasks") { checkpoint.tasks.forEach { add(encodeTask(it)) } }
        }.toString().encodeToByteArray())
    }

    @Synchronized
    internal fun loadRecoveryCheckpoint(projectId: String): WorkspaceRecoveryCheckpoint? {
        val file = projectRoot(projectId).resolve("recovery.json")
        if (!Files.isRegularFile(file)) return null // Histories from before complete checkpoints remain readable.
        val value = readJson(file)
        require(value.requiredInt("version") == 1) { "Unsupported recovery checkpoint version" }
        return WorkspaceRecoveryCheckpoint(value.requiredString("loadingIdentity"), value.requiredString("state"),
            value.requiredString("historyHead"), value.getValue("presentation").jsonObject,
            value.getValue("auxiliary").jsonObject, value.optionalArray("tasks").map(::decodeTask))
    }

	private fun encodeDocument(document: WorkspaceDocument, project: Path): JsonObject = buildJsonObject {
		put("settings", document.settings)
		put("version", STORE_VERSION)
		encodeSource(document.source, project, document.assets).forEach { (key, value) -> put(key, value) }
		putJsonObject("layerVisibility") { document.layerVisibility.toSortedMap().forEach { (id, visible) -> put(id, visible) } }
		putJsonObject("layerOverrides") {
			document.layerOverrides.toSortedMap().forEach { (id, override) ->
				put(id, buildJsonObject {
					put("type", override.type.name)
					put("tag", override.tag.name)
					put("side", override.side.name)
					put("parameter", override.parameter)
					put("switchId", override.switchId)
					override.role?.let { put("part", it.name) }
				})
			}
		}
		putJsonObject("parentOverrides") {
			document.parentOverrides.toSortedMap().forEach { (id, parent) ->
				if (parent == null) put(id, JsonNull) else put(id, parent)
			}
		}
		putJsonObject("meshOverrides") {
			document.meshOverrides.toSortedMap().forEach { (id, s) ->
				put(id, buildJsonObject {
					put("outerMargin", s.outerMargin)
					put("edgeMode", s.edgeMode.name)
					put("edgeWidth", s.edgeWidth)
					put("maxEdgeDistance", s.maxEdgeDistance)
					put("interiorDensity", s.interiorDensity)
					put("fillAlgorithm", s.fillAlgorithm.name)
					put("suppressBoundaryDiagonals", s.suppressBoundaryDiagonals)
					put("fillParameters", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeFillParameters(s.fillParameters))
					if (s.wrap != 0f) put("wrap", s.wrap)
					s.alphaCoverage?.let { put("alphaCoverage", it) }
					s.alphaThreshold?.let { put("alphaThreshold", it) }
				})
			}
		}
		WorkspaceLayoutCodec.encodeLayout(document.layout)?.let { put(WorkspaceLayoutCodec.LAYOUT, it) }
		AssetPoolCodec.encode(
			pool = document.assets,
			rgbaRef = { persistRaster(project, it.rgba, it.width, it.height) },
			pngRef = { persistPng(project, it) },
			computeCanonicalSha256 = document.atlas.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL,
		)?.let { put(AssetPoolCodec.ASSETS, it) }
		if (document.scene != io.github.psd2live.document.scene.SceneState.Empty) {
			put(
				io.github.psd2live.document.scene.SceneStateCodec.SCENE,
				io.github.psd2live.document.scene.SceneStateCodec.encode(
					scene = document.scene,
					encodeMotion = io.github.psd2live.algorithms.motion.MotionData::toJson,
					encodePhysics = io.github.psd2live.algorithms.physics.RigPhysicsEdit::toJson,
				),
			)
		}
		AtlasStateCodec.encode(document.atlas)?.let { put(AtlasStateCodec.ATLAS, it) }
		putJsonObject("rigEdits") {
			document.rigEdits.modifierStack?.let { put("modifierStack", it) }
			put("skeleton", document.rigEdits.skeleton?.toJson() ?: JsonNull)
			putJsonArray("physics") { document.rigEdits.physicsEdits.forEach { add(it.toJson()) } }
			if (document.rigEdits.disabledPhysicsIds.isNotEmpty()) putJsonArray("physicsDisabled") { document.rigEdits.disabledPhysicsIds.sorted().forEach { add(JsonPrimitive(it)) } }
			if (document.rigEdits.physicsOrder.isNotEmpty()) putJsonArray("physicsOrder") { document.rigEdits.physicsOrder.forEach { add(JsonPrimitive(it)) } }
			if (document.rigEdits.physicsFps != io.github.psd2live.document.RigEditOverlay.DEFAULT_PHYSICS_FPS) put("physicsFps", document.rigEdits.physicsFps)
			if (document.rigEdits.interiorEffects.isNotEmpty()) putJsonArray("interiorEffects") { document.rigEdits.interiorEffects.forEach { add(it.toJson()) } }
			putJsonArray("swings") { document.rigEdits.swingEdits.forEach { add(it.toJson()) } }
			putJsonArray("motions") { document.rigEdits.motionClips.forEach { add(io.github.psd2live.algorithms.motion.MotionData.toJson(it)) } }
			if (document.rigEdits.motionSources.isNotEmpty()) put("motionSources", JsonObject(document.rigEdits.motionSources))
			if (document.rigEdits.motionPresets.isNotEmpty()) put("motionPresets", MotionPresetSettings.toJson(document.rigEdits.motionPresets))
			document.rigEdits.expressions?.let { expressions -> putJsonArray("expressions") { expressions.forEach { add(ModelSidecarSpecs.toJson(it)) } } }
			document.rigEdits.pose?.let { put("pose", ModelSidecarSpecs.toJson(it)) }
			if (document.rigEdits.simEdits.isNotEmpty()) putJsonArray("simulations") { document.rigEdits.simEdits.forEach { add(encodeSimulation(it)) } }
			if (document.rigEdits.hitAreas.isNotEmpty()) putJsonArray("hitAreas") { document.rigEdits.hitAreas.forEach { add(RigHitAreaSpec.toJson(it)) } }
			if (document.rigEdits.touchPolicies.isNotEmpty()) put("touchPolicies", JsonObject(document.rigEdits.touchPolicies.mapValues { JsonPrimitive(it.value) }))
			if (document.rigEdits.meshColliders.isNotEmpty()) putJsonArray("meshColliders") { document.rigEdits.meshColliders.forEach { add(RuntimeExtensionSpecs.meshColliderToJson(it)) } }
			if (document.rigEdits.colliders.isNotEmpty()) putJsonArray("colliders") { document.rigEdits.colliders.forEach { add(RuntimeExtensionSpecs.colliderToJson(it)) } }
			if (document.rigEdits.dynamicSurfaces.isNotEmpty()) putJsonArray("dynamicSurfaces") { document.rigEdits.dynamicSurfaces.forEach { add(RuntimeExtensionSpecs.surfaceToJson(it)) } }
			document.rigEdits.logicGraph?.takeIf { !it.isEmpty }?.let { put("logicGraph", RuntimeExtensionSpecs.logicGraphToJson(it)) }
			document.rigEdits.landmarks?.let { put("landmarks", io.github.psd2live.document.MetaRigLandmarksJson.toJson(it)) }
			if (document.rigEdits.generatorOverrides.isNotEmpty()) putJsonArray("generatorOverrides") { document.rigEdits.generatorOverrides.forEach { add(it) } }
		}
	}

	private fun decodeDocument(
		rawValue: JsonObject,
		project: Path,
		rasterCache: MutableMap<String, ByteArray> = mutableMapOf(),
		bakes: MutableMap<JsonObject, io.github.psd2live.algorithms.simulation.SimBakeResult> = java.util.IdentityHashMap(),
		snapshotUpgrader: (JsonObject) -> JsonObject = { it },
	): WorkspaceDocument {
		val value = snapshotUpgrader(rawValue)
		val legacyReasons = detectLegacyKeys(value)
		if (legacyReasons.isNotEmpty()) {
			throw LegacyProjectConversionRequiredException(
				archivePath = project,
				containerVersion = ProjectFormatV3.VERSION,
				reasons = legacyReasons,
			)
		}
		val assets = AssetPoolCodec.decode(
			value = value[AssetPoolCodec.ASSETS]?.jsonObject,
			rasterOf = { hash, width, height -> rasterCache.getOrPut(hash) { loadRaster(project, hash, width, height) } },
			pngOf = { hash -> loadPng(project, hash) },
			pngDecoder = { pngBytes ->
				val img = io.github.psd2live.codec.image.PngCodec.read(pngBytes)
				LayerRaster(img.width, img.height, img.rgba)
			},
		)
		val layout = WorkspaceLayoutCodec.decode(value[WorkspaceLayoutCodec.LAYOUT]?.jsonObject)
		val source = decodeSource(value, project, rasterCache, assets, layout.referenceLayerIds)
		val overrides = value.optionalObject("layerOverrides").mapValues { (_, element) ->
			val override = element.jsonObject
			LayerClassificationOverride(
				type = enumValue(override.requiredString("type")),
				tag = enumValue(override.requiredString("tag")),
				side = enumValue(override.requiredString("side")),
				parameter = override.requiredString("parameter"),
				switchId = override.requiredInt("switchId"),
				role = override["part"]?.jsonPrimitive?.contentOrNull?.let { name -> PartRole.entries.firstOrNull { it.name == name } },
			)
		}
		val rigEditObject = value.optionalObject("rigEdits")
		val rigEdits = RigEditOverlay(
			skeleton = when (val skeleton = rigEditObject["skeleton"]) {
				null -> SkeletonSpec.Disabled
				JsonNull -> null
				else -> SkeletonSpec.fromJson(skeleton.jsonObject)
			},
			physicsEdits = rigEditObject.optionalArray("physics").map { io.github.psd2live.algorithms.physics.RigPhysicsEdit.fromJson(it.jsonObject) },
			disabledPhysicsIds = rigEditObject.optionalArray("physicsDisabled").map { it.jsonPrimitive.content }.toSet(),
			physicsOrder = rigEditObject.optionalArray("physicsOrder").map { it.jsonPrimitive.content },
			physicsFps = rigEditObject["physicsFps"]?.jsonPrimitive?.intOrNull ?: io.github.psd2live.document.RigEditOverlay.DEFAULT_PHYSICS_FPS,
			interiorEffects = rigEditObject.optionalArray("interiorEffects").map { io.github.psd2live.document.interior.NativeInteriorEffect.fromJson(it.jsonObject) },
			swingEdits = rigEditObject.optionalArray("swings").map { io.github.psd2live.algorithms.swing.RigSwingEdit.fromJson(it.jsonObject) },
			motionClips = rigEditObject.optionalArray("motions").map { io.github.psd2live.algorithms.motion.MotionData.fromJson(it.jsonObject) },
			motionSources = rigEditObject["motionSources"]?.jsonObject?.mapValues { it.value.jsonObject }.orEmpty(),
			motionPresets = MotionPresetSettings.fromJson(rigEditObject["motionPresets"]?.jsonObject),
			expressions = rigEditObject["expressions"]?.jsonArray?.map { ModelSidecarSpecs.fromJson(it.jsonObject) },
			pose = rigEditObject["pose"]?.jsonObject?.let(ModelSidecarSpecs::fromPoseJson),
			modifierStack = rigEditObject["modifierStack"]?.jsonObject,
			simEdits = rigEditObject.optionalArray("simulations").map { decodeSimulation(it.jsonObject, bakes) },
			hitAreas = rigEditObject.optionalArray("hitAreas").map { RigHitAreaSpec.fromJson(it.jsonObject) },
			touchPolicies = rigEditObject["touchPolicies"]?.jsonObject?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 }.orEmpty(),
			meshColliders = rigEditObject.optionalArray("meshColliders").map { RuntimeExtensionSpecs.meshColliderFromJson(it.jsonObject) },
			colliders = rigEditObject.optionalArray("colliders").map { RuntimeExtensionSpecs.colliderFromJson(it.jsonObject) },
			dynamicSurfaces = rigEditObject.optionalArray("dynamicSurfaces").map { RuntimeExtensionSpecs.surfaceFromJson(it.jsonObject) },
			logicGraph = rigEditObject["logicGraph"]?.jsonObject?.let(RuntimeExtensionSpecs::logicGraphFromJson),
			landmarks = rigEditObject["landmarks"]?.jsonObject?.let(io.github.psd2live.document.MetaRigLandmarksJson::fromJson),
			generatorOverrides = rigEditObject.optionalArray("generatorOverrides").map { it.jsonObject },
		).withSkeletonNode()
		val meshOverrides = value.optionalObject("meshOverrides").mapValues { (_, element) ->
			val obj = element.jsonObject
			io.github.psd2live.document.MeshSettings(
				outerMargin = obj["outerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f,
				edgeMode = obj["edgeMode"]?.jsonPrimitive?.contentOrNull?.let {
					runCatching { io.github.psd2live.document.MeshEdgeMode.valueOf(it) }.getOrNull()
				} ?: if (obj["innerMarginEnabled"]?.jsonPrimitive?.booleanOrNull == true)
					io.github.psd2live.document.MeshEdgeMode.DOUBLE else io.github.psd2live.document.MeshEdgeMode.SINGLE,
				edgeWidth = obj["edgeWidth"]?.jsonPrimitive?.floatOrNull
					?: ((obj["outerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f) +
						(obj["innerMargin"]?.jsonPrimitive?.floatOrNull ?: 2.0f)),
				maxEdgeDistance = obj["maxEdgeDistance"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
				interiorDensity = obj["interiorDensity"]?.jsonPrimitive?.floatOrNull ?: 48.0f,
				fillAlgorithm = obj["fillAlgorithm"]?.jsonPrimitive?.contentOrNull
					?.let { runCatching { io.github.psd2live.document.MeshFillAlgorithm.valueOf(it) }.getOrNull() }
					?: io.github.psd2live.document.MeshFillAlgorithm.GRADED_POISSON,
				suppressBoundaryDiagonals = obj["suppressBoundaryDiagonals"]?.jsonPrimitive?.booleanOrNull ?: false,
				fillParameters = io.github.psd2live.document.settings.WorkspaceSettingsCodec.decodeFillParameters(obj["fillParameters"]),
				wrap = io.github.psd2live.document.settings.WorkspaceSettingsCodec.decodeWrap(obj["wrap"]),
				alphaCoverage = obj["alphaCoverage"]?.jsonPrimitive?.booleanOrNull,
				alphaThreshold = obj["alphaThreshold"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 255),
			)
		}
		val scene = io.github.psd2live.document.scene.SceneStateCodec.decode(
			value = value[io.github.psd2live.document.scene.SceneStateCodec.SCENE]?.jsonObject,
			decodeMotion = { io.github.psd2live.algorithms.motion.MotionData.fromJson(it.jsonObject) },
			decodePhysics = { io.github.psd2live.algorithms.physics.RigPhysicsEdit.fromJson(it.jsonObject) },
		)
		val atlas = AtlasStateCodec.decode(value[AtlasStateCodec.ATLAS]?.jsonObject)
		return WorkspaceDocument(
			source = source,
			layerVisibility = value.optionalObject("layerVisibility").mapValues { it.value.jsonPrimitive.booleanOrNull ?: invalid("layerVisibility.${it.key}") },
			layerOverrides = overrides,
			parentOverrides = value.optionalObject("parentOverrides").mapValues { it.value.jsonPrimitive.contentOrNull },
			rigEdits = rigEdits,
			settings = value["settings"] as? JsonObject ?: JsonObject(emptyMap()),
			meshOverrides = meshOverrides,
			layout = layout,
			assets = assets,
			scene = scene,
			atlas = atlas,
		)
	}

	private fun encodeSource(
		source: SourceArt,
		project: Path,
		assets: io.github.psd2live.document.asset.AssetPool? = null,
	): JsonObject = buildJsonObject {
		put("canvasWidth", source.widthPx)
		put("canvasHeight", source.heightPx)
		putJsonArray("groups") {
			source.groups.forEach { group ->
				add(buildJsonObject {
					put("path", group.path)
					put("name", group.name)
					put("visible", group.visible)
					put("opacity", group.opacity)
					put("clipped", group.clipped)
					put("blend", group.blend.name)
					put("passThrough", group.passThrough)
				})
			}
		}
		fun canReferenceAsset(layer: SourceLayer): io.github.psd2live.document.asset.AssetBackedSourceLayer? {
			if (assets == null) return null
			val backed = layer as? io.github.psd2live.document.asset.AssetBackedSourceLayer ?: return null
			val live = assets.asset(backed.assetId) ?: return null
			return if (live.pixels.width == backed.pixels.width && live.pixels.height == backed.pixels.height &&
				live.pixels.samePixelsAs(backed.pixels)) backed else null
		}
		val unbacked = source.layers.filter { canReferenceAsset(it) == null }
		if (unbacked.size >= 4) {
			val distinct = LinkedHashMap<String, LayerRaster>()
			unbacked.forEach { layer ->
				val hash = WorkspaceRevisions.rasterDigest(layer.raster.rgba)
				distinct.putIfAbsent(hash, layer.raster)
			}
			if (distinct.size >= 2) {
				distinct.values.toList().parallelStream().forEach { r ->
					persistRaster(project, r.rgba, r.width, r.height)
				}
			}
		}
		putJsonArray("layers") {
			source.layers.forEach { layer ->
				val workspaceLayer = layer as? WorkspaceSourceMetadata
				val backed = canReferenceAsset(layer)
				add(buildJsonObject {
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
					put("channelRed", layer.channelMask.red)
					put("channelGreen", layer.channelMask.green)
					put("channelBlue", layer.channelMask.blue)
					put("channelAlpha", layer.channelMask.alpha)
					if (backed != null) {
						put("assetId", backed.assetId.raw)
					} else {
						val blobHash = persistRaster(project, layer.raster.rgba, layer.raster.width, layer.raster.height)
						put("rasterWidth", layer.raster.width)
						put("rasterHeight", layer.raster.height)
						put("rgbaBlob", blobHash)
					}
					if (!layer.idIsStable) put("idIsStable", false)
					put("derived", workspaceLayer?.derived == true)
					workspaceLayer?.sourceAssetId?.let { put("sourceAssetId", it) }
					workspaceLayer?.sourceSpatialReferenceId?.let { put("sourceSpatialReferenceId", it) }
					layer.storedCanvasRect?.let { rect ->
						putJsonArray("rect") { add(JsonPrimitive(rect.left)); add(JsonPrimitive(rect.top)); add(JsonPrimitive(rect.width)); add(JsonPrimitive(rect.height)) }
					}
					layer.transform.takeUnless { it.isIdentity }?.let { transform ->
						putJsonArray("transform") { transform.toList().forEach { add(JsonPrimitive(it)) } }
					}
				})
			}
		}
	}

	private fun decodeSource(
		value: JsonObject,
		project: Path,
		rasterCache: MutableMap<String, ByteArray>,
		assets: io.github.psd2live.document.asset.AssetPool = io.github.psd2live.document.asset.AssetPool.Empty,
		referenceLayerIds: Set<String> = emptySet(),
	): SourceArt {
		val groups: List<SourceGroup> = value.optionalArray("groups").map { element ->
			val group = element.jsonObject
			WorkspaceSourceGroup(
				path = group.requiredString("path"),
				name = group.requiredString("name"),
				visible = group.requiredBoolean("visible"),
				opacity = group.requiredFloat("opacity"),
				clipped = group.requiredBoolean("clipped"),
				blend = enumValue(group.requiredString("blend")),
				passThrough = group.requiredBoolean("passThrough"),
			)
		}
		val rawLayers = value.optionalArray("layers").map { it.jsonObject }
		val allAssetBacked = rawLayers.all { layer ->
			val aid = layer.optionalString("assetId")
			aid != null && assets.asset(aid) != null
		}
		if (allAssetBacked) {
			val spatial = LinkedHashMap<String, Pair<String?, String?>>()
			val records = rawLayers.map { layer ->
				val id = LayerId(layer.requiredString("id"))
				val assetId = io.github.psd2live.document.asset.AssetId(layer.requiredString("assetId"))
				val srcAsset = layer.optionalString("sourceAssetId")
				val srcSpatial = layer.optionalString("sourceSpatialReferenceId")
				if (srcAsset != null || srcSpatial != null) spatial[id.raw] = srcAsset to srcSpatial
				io.github.psd2live.document.asset.SceneLayerRecord(
					id = id,
					assetId = assetId,
					name = layer.requiredString("name"),
					groupPath = layer.requiredString("groupPath"),
					kind = enumValue(layer.requiredString("kind")),
					visible = layer.requiredBoolean("visible"),
					order = layer.requiredInt("order"),
					bounds = LayerBounds(layer.requiredInt("left"), layer.requiredInt("top"), layer.requiredInt("width"), layer.requiredInt("height")),
					opacity = layer.requiredFloat("opacity"),
					clipped = layer.requiredBoolean("clipped"),
					blend = enumValue(layer.requiredString("blend")),
					channelMask = ChannelMask(
						red = layer.requiredBoolean("channelRed"),
						green = layer.requiredBoolean("channelGreen"),
						blue = layer.requiredBoolean("channelBlue"),
						alpha = layer.requiredBoolean("channelAlpha"),
					),
					rect = layer["rect"]?.let { element ->
						val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: invalid("rect") }
						if (values.size != 4) invalid("rect")
						LayerCanvasRect(values[0], values[1], values[2], values[3])
					},
					layerTransform = layer["transform"]?.let { element ->
						val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: invalid("transform") }
						runCatching { LayerTransform.of(values) }.getOrElse { invalid("transform") }.takeUnless { it.isIdentity }
					},
					idIsStable = layer["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
					derived = layer.requiredBoolean("derived"),
					role = if (id.raw in referenceLayerIds) io.github.psd2live.document.asset.SceneLayerRole.REFERENCE_IN_STACK
						else io.github.psd2live.document.asset.SceneLayerRole.MODEL,
				)
			}
			return io.github.psd2live.document.asset.AssetBackedSourceArt(
				widthPx = value.requiredInt("canvasWidth"),
				heightPx = value.requiredInt("canvasHeight"),
				assets = assets,
				records = records,
				groups = groups,
				spatialMetadataByLayerId = spatial,
			)
		}
		val layers: List<SourceLayer> = rawLayers.map { layer ->
			val assetId = layer.optionalString("assetId")?.let { io.github.psd2live.document.asset.AssetId(it) }
			val asset = assetId?.let(assets::asset)
			val rect = layer["rect"]?.let { element ->
				val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: invalid("rect") }
				if (values.size != 4) invalid("rect")
				LayerCanvasRect(values[0], values[1], values[2], values[3])
			}
			val xf = layer["transform"]?.let { element ->
				val values = element.jsonArray.map { it.jsonPrimitive.floatOrNull ?: invalid("transform") }
				runCatching { LayerTransform.of(values) }.getOrElse { invalid("transform") }.takeUnless { it.isIdentity }
			}
			if (asset != null) {
				val id = LayerId(layer.requiredString("id"))
				io.github.psd2live.document.asset.AssetBackedSourceLayer(
					record = io.github.psd2live.document.asset.SceneLayerRecord(
						id = id,
						assetId = asset.id,
						name = layer.requiredString("name"),
						groupPath = layer.requiredString("groupPath"),
						kind = enumValue(layer.requiredString("kind")),
						visible = layer.requiredBoolean("visible"),
						order = layer.requiredInt("order"),
						bounds = LayerBounds(layer.requiredInt("left"), layer.requiredInt("top"), layer.requiredInt("width"), layer.requiredInt("height")),
						opacity = layer.requiredFloat("opacity"),
						clipped = layer.requiredBoolean("clipped"),
						blend = enumValue(layer.requiredString("blend")),
						channelMask = ChannelMask(
							red = layer.requiredBoolean("channelRed"),
							green = layer.requiredBoolean("channelGreen"),
							blue = layer.requiredBoolean("channelBlue"),
							alpha = layer.requiredBoolean("channelAlpha"),
						),
						rect = rect,
						layerTransform = xf,
						idIsStable = layer["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
						derived = layer.requiredBoolean("derived"),
						role = if (id.raw in referenceLayerIds) io.github.psd2live.document.asset.SceneLayerRole.REFERENCE_IN_STACK
							else io.github.psd2live.document.asset.SceneLayerRole.MODEL,
					),
					pixels = asset.pixels,
					sourceAssetId = layer.optionalString("sourceAssetId"),
					sourceSpatialReferenceId = layer.optionalString("sourceSpatialReferenceId"),
				)
			} else {
				val rasterWidth = layer.requiredInt("rasterWidth")
				val rasterHeight = layer.requiredInt("rasterHeight")
				val blobHash = layer.requiredString("rgbaBlob")
				WorkspaceSourceLayer(
					id = LayerId(layer.requiredString("id")),
					idIsStable = layer["idIsStable"]?.jsonPrimitive?.booleanOrNull ?: true,
					name = layer.requiredString("name"),
					groupPath = layer.requiredString("groupPath"),
					kind = enumValue(layer.requiredString("kind")),
					visible = layer.requiredBoolean("visible"),
					order = layer.requiredInt("order"),
					bounds = LayerBounds(layer.requiredInt("left"), layer.requiredInt("top"), layer.requiredInt("width"), layer.requiredInt("height")),
					opacity = layer.requiredFloat("opacity"),
					clipped = layer.requiredBoolean("clipped"),
					blend = enumValue(layer.requiredString("blend")),
					channelMask = ChannelMask(
						red = layer.requiredBoolean("channelRed"),
						green = layer.requiredBoolean("channelGreen"),
						blue = layer.requiredBoolean("channelBlue"),
						alpha = layer.requiredBoolean("channelAlpha"),
					),
					raster = LayerRaster(
						rasterWidth,
						rasterHeight,
						rasterCache.getOrPut(blobHash) { loadRaster(project, blobHash, rasterWidth, rasterHeight) },
					),
					sourceAssetId = layer.optionalString("sourceAssetId"),
					sourceSpatialReferenceId = layer.optionalString("sourceSpatialReferenceId"),
					derived = layer.requiredBoolean("derived"),
					rect = rect,
					layerTransform = xf,
				)
			}
		}
		return WorkspaceSourceArt(value.requiredInt("canvasWidth"), value.requiredInt("canvasHeight"), layers, groups)
	}

	private fun encodeNode(node: WorkspaceHistoryNode): JsonObject = buildJsonObject {
		put("version", STORE_VERSION)
		put("id", node.id)
		node.parentId?.let { put("parentId", it) }
		put("revisionId", node.revisionId)
		put("snapshotHash", node.snapshotHash)
		put("summary", node.summary)
		put("actor", node.actor)
		node.taskId?.let { put("taskId", it) }
		put("createdAt", node.createdAt.toString())
	}

	private fun encodeTask(task: WorkspaceTaskSnapshot): JsonObject = buildJsonObject {
		put("id", task.id)
		put("objective", task.objective)
		putJsonArray("plan") { task.plan.forEach { add(JsonPrimitive(it)) } }
		put("status", task.status.name)
		task.currentStep?.let { put("currentStep", it) }
		put("progress", task.progress)
		put("inputRevisionId", task.inputRevisionId)
		put("inputHistoryHeadNodeId", task.inputHistoryHeadNodeId)
		put("createdAt", task.createdAt)
		put("updatedAt", task.updatedAt)
		putJsonArray("artifactIds") { task.artifactIds.forEach { add(JsonPrimitive(it)) } }
		putJsonArray("events") {
			task.events.forEach { event ->
				add(buildJsonObject {
					put("sequence", event.sequence)
					put("createdAt", event.createdAt)
					put("status", event.status.name)
					put("message", event.message)
					putJsonArray("artifactIds") { event.artifactIds.forEach { add(JsonPrimitive(it)) } }
				})
			}
		}
	}

	private fun decodeTask(element: JsonElement): WorkspaceTaskSnapshot {
		val task = element.jsonObject
		return WorkspaceTaskSnapshot(
			id = task.requiredString("id"),
			objective = task.requiredString("objective"),
			plan = task.optionalArray("plan").map { it.jsonPrimitive.content },
			status = enumValue(task.requiredString("status")),
			currentStep = task["currentStep"]?.jsonPrimitive?.intOrNull,
			progress = task.requiredFloat("progress"),
			inputRevisionId = task.requiredString("inputRevisionId"),
			inputHistoryHeadNodeId = task.requiredString("inputHistoryHeadNodeId"),
			createdAt = task.requiredString("createdAt"),
			updatedAt = task.requiredString("updatedAt"),
			artifactIds = task.optionalArray("artifactIds").map { it.jsonPrimitive.content },
			events = task.optionalArray("events").map { eventElement ->
				val event = eventElement.jsonObject
				WorkspaceTaskEventSnapshot(
					sequence = event.requiredLong("sequence"),
					createdAt = event.requiredString("createdAt"),
					status = enumValue(event.requiredString("status")),
					message = event.requiredString("message"),
					artifactIds = event.optionalArray("artifactIds").map { it.jsonPrimitive.content },
				)
			},
		)
	}

	private fun persistRaster(project: Path, rgba: ByteArray, width: Int, height: Int): String {
		require(width >= 0 && height >= 0) { "Raster dimensions must not be negative" }
		require(rgba.size == Math.multiplyExact(Math.multiplyExact(width, height), 4)) { "Raster dimensions do not match pixel data" }
		val hash = WorkspaceRevisions.rasterDigest(rgba)
        // PNG cannot represent an empty PSD layer. Keep its dimensions in the document and its empty
        // pixels in the existing raw blob format, which also survives staging and v2 archive packing.
        if (rgba.isEmpty()) {
            val path = project.resolve("blobs/${fileKey(hash)}.rgba.gz")
            if (!isStored(path)) {
                val bytes = ByteArrayOutputStream().use { out ->
                    GZIPOutputStream(out).use { it.write(rgba) }; out.toByteArray()
                }
                writeImmutable(path, bytes)
                stored.add(path)
            }
            return hash
        }
        val name = rasterFileName(hash, width, height)
        val path = project.resolve("blobs/$name")
        if (isStored(path)) return hash
        val existing = rasterSource?.projectRoot(project.fileName.toString())?.resolve("blobs/$name")
        if (existing != null && linkRaster(existing, path)) { stored.add(path); return hash }
        val bytes = io.github.psd2live.codec.image.PngCodec.write(
            io.github.psd2live.document.art.RasterImage(width, height, rgba),
            compressionLevel = java.util.zip.Deflater.BEST_SPEED,
        )
        writeImmutable(path, bytes)
		stored.add(path)
		return hash
	}

	private fun rasterFileName(hash: String, width: Int, height: Int) = "${fileKey(hash)}-${width}x${height}.png"

	private fun pngFileName(hash: String) = "${fileKey(hash)}.raw.png"

	private fun persistPng(project: Path, pngBytes: ByteArray): String {
		val hash = WorkspaceRevisions.sha256(pngBytes)
		val name = pngFileName(hash)
		val path = project.resolve("blobs/$name")
		if (isStored(path)) return hash
		val existing = rasterSource?.projectRoot(project.fileName.toString())?.resolve("blobs/$name")
		if (existing != null && linkRaster(existing, path)) { stored.add(path); return hash }
		writeImmutable(path, pngBytes)
		stored.add(path)
		return hash
	}

	private fun loadPng(project: Path, hash: String): ByteArray {
		val name = pngFileName(hash)
		val file = project.resolve("blobs/$name")
		val bytes = when {
			Files.isRegularFile(file) -> Files.readAllBytes(file)
			else -> v3Session?.readStoredOrEntryBytes("assets/$name")
		} ?: throw IllegalStateException("Stored PNG asset blob is missing: $hash")
		require(sha256(bytes) == hash) { "Stored PNG asset hash mismatch: $hash" }
		return bytes
	}

	/**
	 * Gives [target] the immutable raster file [source] when there is one: a hard link, or where links are not
	 * possible a copy that keeps its attributes, so the archive writer knows the file's digest
	 * ([ProjectArchive.Digests]). False when [source] is missing; true when [target] exists already.
	 */
	private fun linkRaster(source: Path, target: Path): Boolean {
		if (Files.isRegularFile(target)) return true
		if (!Files.isRegularFile(source)) return false
		Files.createDirectories(target.parent)
		try { Files.createLink(target, source) }
		catch (_: java.nio.file.FileAlreadyExistsException) {}
		catch (_: Exception) {
			val temporary = target.resolveSibling(".${target.fileName}.${UUID.randomUUID()}.tmp")
			try {
				ProjectArchive.copyKeepingTime(source, temporary)
				try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE) }
				catch (_: java.nio.file.FileAlreadyExistsException) {}
				catch (_: AtomicMoveNotSupportedException) { if (!Files.exists(target)) Files.move(temporary, target) }
			} finally { Files.deleteIfExists(temporary) }
		}
		return true
	}

	private fun loadRaster(project: Path, hash: String, width: Int, height: Int): ByteArray {
		require(width >= 0 && height >= 0) { "Stored raster dimensions must not be negative" }
		val expected = Math.multiplyExact(Math.multiplyExact(width, height), 4)
		val pngName = "${fileKey(hash)}-${width}x${height}.png"
		val png = project.resolve("blobs/$pngName")
        val pngBytes: ByteArray? = when {
            Files.isRegularFile(png) -> Files.readAllBytes(png)
            else -> v3Session?.readStoredOrEntryBytes("assets/$pngName")
        }
        if (pngBytes != null) {
            // The store's own RGBA PNGs decode directly with L1-cache streaming SHA-256; anything else falls back to ImageIO.
            val md = PackFileV3.threadLocalSha256()
            PngRgbaDecoder.decodeWithDigest(pngBytes, width, height, md)?.let { bytes ->
                if (java.util.HexFormat.of().formatHex(md.digest()) == hash) return verifiedRaster(bytes, hash)
            }
            val image = javax.imageio.ImageIO.read(javax.imageio.stream.MemoryCacheImageInputStream(java.io.ByteArrayInputStream(pngBytes))) ?: error("Invalid PNG: $hash")
            require(image.width == width && image.height == height) { "Raster dimensions mismatch" }
            val bytes = rgbaOf(image)
            require(sha256(bytes) == hash) { "Stored raster hash mismatch: $hash" }
            return verifiedRaster(bytes, hash)
        }
        val gzName = "${fileKey(hash)}.rgba.gz"
        val file = project.resolve("blobs/$gzName")
        val gzBytes: ByteArray? = when {
            Files.isRegularFile(file) -> Files.readAllBytes(file)
            else -> v3Session?.readStoredOrEntryBytes("assets/$gzName")
        }
		require(gzBytes != null) { "Stored raster blob is missing: $hash" }
		val rgba = GZIPInputStream(java.io.ByteArrayInputStream(gzBytes)).use { input -> input.readNBytes(expected + 1) }
		require(rgba.size == expected) { "Stored raster length mismatch for $hash" }
		require(sha256(rgba) == hash) { "Stored raster hash mismatch for $hash" }
		return verifiedRaster(rgba, hash)
	}

	/**
	 * Every distinct raster the [snapshots]' sources name, by digest, decoded on several threads: each blob is an
	 * independent immutable file. Threads are bounded by the cores and by the heap the decodes hold at once (a
	 * file's bytes and its pixels). The first failure, in snapshot order, is thrown.
	 */
	private fun loadRasters(project: Path, snapshots: Collection<JsonObject>, loaded: Set<String> = emptySet()): Map<String, ByteArray> {
		class Blob(val hash: String, val width: Int, val height: Int)
		val blobs = LinkedHashMap<String, Blob>()
		for (snapshot in snapshots) for ((hash, width, height) in rasterRefs(snapshot)) if (hash !in loaded) blobs.getOrPut(hash) { Blob(hash, width, height) }
		if (blobs.isEmpty()) return emptyMap()
		val largest = blobs.values.maxOf { it.width.toLong() * it.height * 4 }
		val threads = minOf(Runtime.getRuntime().availableProcessors().toLong(), 16L, blobs.size.toLong(),
			Runtime.getRuntime().maxMemory() / 3 / maxOf(1L, largest * 2)).toInt().coerceAtLeast(1)
		if (threads == 1) return blobs.mapValues { (_, blob) -> loadRaster(project, blob.hash, blob.width, blob.height) }
		// Schedule largest rasters first (LPT) so one huge upscaled layer doesn't trail at the end on a single core.
		val orderedBlobs = blobs.values.sortedByDescending { it.width.toLong() * it.height }
		val pool = java.util.concurrent.Executors.newFixedThreadPool(threads) { task -> Thread(task, "psd2live-raster-load").apply { isDaemon = true } }
		try {
			val futures = LinkedHashMap<String, java.util.concurrent.Future<ByteArray>>(orderedBlobs.size)
			for (blob in orderedBlobs) {
				futures[blob.hash] = pool.submit<ByteArray> { loadRaster(project, blob.hash, blob.width, blob.height) }
			}
			return blobs.keys.associateWith { hash ->
				val future = futures.getValue(hash)
				try { future.get() } catch (failure: java.util.concurrent.ExecutionException) {
					futures.values.forEach { it.cancel(true) }
					throw failure.cause ?: failure
				} catch (interrupted: InterruptedException) {
					futures.values.forEach { it.cancel(true) }
					Thread.currentThread().interrupt()
					throw interrupted
				}
			}
		} finally {
			pool.shutdownNow()
		}
	}

	/** The raster digest is the SHA-256 just checked: the revision and rig-stage memos take it instead of hashing again. */
	private fun verifiedRaster(rgba: ByteArray, hash: String): ByteArray {
		WorkspaceRevisions.seedRasterDigest(rgba, hash)
		io.github.psd2live.document.RasterDigest.seed(rgba, hash)
		return rgba
	}

	/**
	 * [assetId]'s metadata as [loadAsset] reads it, checking that its raster file is there without decoding it;
	 * null when the asset is not stored. The raster's pixels are checked against their digest when loaded.
	 */
	private fun storedAsset(project: Path, assetId: String): WorkspaceImportedPngAsset? {
		val (metadata, public) = assetMetadata(project, assetId) ?: return null
		val hash = metadata.requiredString("rgbaBlob")
		require(public.pixelWidth > 0 && public.pixelHeight > 0) { "Stored raster dimensions must be positive" }
		val blobs = project.resolve("blobs")
		val pngName = rasterFileName(hash, public.pixelWidth, public.pixelHeight)
		val gzName = "${fileKey(hash)}.rgba.gz"
		require(Files.isRegularFile(blobs.resolve(pngName)) ||
			Files.isRegularFile(blobs.resolve(gzName)) ||
			v3Session?.hasEntry("assets/$pngName") == true ||
			v3Session?.hasEntry("assets/$gzName") == true) { "Stored raster blob is missing: $hash" }
		return public
	}

	internal fun projectRoot(projectId: String): Path {
		require(projectId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "Invalid project ID" }
		val normalizedRoot = root.toAbsolutePath().normalize()
		return normalizedRoot.resolve(projectId).normalize().also { path ->
			require(path.startsWith(normalizedRoot)) { "Project store path escapes its root" }
		}
	}

	private fun readJson(path: Path): JsonObject = json.parseToJsonElement(Files.readString(path)).jsonObject

	private fun writeImmutable(path: Path, bytes: ByteArray) {
		if (Files.isRegularFile(path)) {
			val same = if (path.fileName.toString().endsWith(".json")) readJson(path) == json.parseToJsonElement(bytes.decodeToString()) else Files.readAllBytes(path).contentEquals(bytes)
            require(same) { "Immutable workspace record changed: ${path.fileName}" }
			return
		}
		writeAtomic(path, bytes, replace = false)
	}

	/** [edit] as stored; a bake already written keeps its JSON object, so sharing it finds the file it made. */
	private fun encodeSimulation(edit: io.github.psd2live.algorithms.simulation.RigSimEdit): JsonObject {
		val bake = edit.bake ?: return edit.toJson()
		// The bake is the edit's last field.
		return JsonObject(edit.copy(bake = null).toJson() + ("bake" to storedBakeJson(bake)))
	}

	/** [value] as an edit; revisions loaded together hold one bake object per bake ([bakes], by JSON object). */
	private fun decodeSimulation(value: JsonObject, bakes: MutableMap<JsonObject, io.github.psd2live.algorithms.simulation.SimBakeResult>): io.github.psd2live.algorithms.simulation.RigSimEdit {
		val bake = value["bake"] as? JsonObject ?: return io.github.psd2live.algorithms.simulation.RigSimEdit.fromJson(value)
		val edit = io.github.psd2live.algorithms.simulation.RigSimEdit.fromJson(JsonObject(value - "bake"))
		// Saving the bake again writes the JSON it was read from.
		val result = bakes.getOrPut(bake) { io.github.psd2live.algorithms.simulation.SimBakeResult.fromJson(bake).also { bakeJson.put(it, SoftReference(bake)) } }
		return edit.copy(bake = result)
	}

	/** [WorkspaceStore.shareContent] into [project], writing each shared file this store does not have yet. */
	private fun shareContent(value: JsonObject, project: Path): JsonObject = shareContent(value) { relative, bytes ->
		val path = project.resolve(relative)
		if (!isStored(path)) { writeAtomic(path, bytes(), replace = false, pretty = false); stored.add(path) }
	}

	private fun writeAtomic(path: Path, bytes: ByteArray, replace: Boolean = true, pretty: Boolean = true) {
		Files.createDirectories(path.parent)
		val temporary = path.parent.resolve(".${path.fileName}.${UUID.randomUUID()}.tmp")
		try {
			val output = if (pretty && path.fileName.toString().endsWith(".json")) json.encodeToString(JsonElement.serializer(), json.parseToJsonElement(bytes.decodeToString())).encodeToByteArray() else bytes
            Files.write(temporary, output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
			if (!replace) {
				publishNoReplace(temporary, path)
				return
			}
			val options = arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
			// Windows refuses to replace a file another process (a scanner or indexer) holds open for a moment.
			var attempt = 0
			while (true) {
				try {
					try {
						Files.move(temporary, path, *options)
					} catch (_: AtomicMoveNotSupportedException) {
						Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
					}
					break
				} catch (error: AccessDeniedException) {
					if (++attempt >= REPLACE_ATTEMPTS) throw error
					Thread.sleep(10L * attempt)
				}
			}
		} finally {
			Files.deleteIfExists(temporary)
		}
	}

	/**
	 * Publishes [temporary] at [path] without replacing a file that is already there. [StandardCopyOption.ATOMIC_MOVE]
	 * alone is rename(2) on POSIX and would silently replace it; a hard link fails when the target exists on every
	 * platform that has links, with a verified move as the fallback.
	 */
	private fun publishNoReplace(temporary: Path, path: Path) {
		try {
			Files.createLink(path, temporary)
			return
		} catch (_: FileAlreadyExistsException) {
		} catch (_: UnsupportedOperationException) {
		} catch (_: FileSystemException) {
		}
		if (Files.exists(path)) {
			require(sameFileContent(temporary, path)) { "Immutable file content changed: ${path.fileName}" }
			return
		}
		try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE) }
		catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, path) }
	}

	/** [source] into [target] without replacing what is there; true when this call created [target]. */
	private fun publishImmutable(source: Path, target: Path, acceptExisting: Boolean): Boolean {
		if (Files.exists(target)) {
			if (!acceptExisting) require(sameFileContent(source, target)) { "Immutable asset content changed" }
			Files.delete(source)
			return false
		}
		try {
			Files.createLink(target, source)
			Files.delete(source)
			return true
		} catch (_: FileAlreadyExistsException) {
		} catch (_: UnsupportedOperationException) {
		} catch (_: FileSystemException) {
		}
		if (Files.exists(target)) {
			if (!acceptExisting) require(sameFileContent(source, target)) { "Immutable asset content changed" }
			Files.delete(source)
			return false
		}
		try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE) }
		catch (_: AtomicMoveNotSupportedException) { Files.move(source, target) }
		return true
	}

	/** Whether two immutable files hold the same content; JSON compares objects so formatting does not matter. */
	private fun sameFileContent(a: Path, b: Path): Boolean =
		if (b.fileName.toString().endsWith(".json")) readJson(a) == readJson(b) else Files.mismatch(a, b) == -1L

	private fun fileKey(value: String): String = sha256(value.encodeToByteArray())

	private fun sha256(bytes: ByteArray): String = PackFileV3.sha256Hex(bytes)

	private fun kotlinx.serialization.json.JsonObjectBuilder.putBounds(
		name: String,
		left: Float,
		top: Float,
		right: Float,
		bottom: Float,
	) = putJsonObject(name) {
		put("left", left)
		put("top", top)
		put("right", right)
		put("bottom", bottom)
	}

	/**
	 * Chunks, nodes and payloads read while loading one history, shared by the snapshots that name them.
	 * Uses soft/weak references so navigating or saving a large history does not pin every historical
	 * snapshot's JSON tree in heap until OOM.
	 */
	internal class SharedContent {
		val chunks: MutableMap<String, List<JsonObject>> = SoftValueMap()
		val payloads: MutableMap<String, String> = SoftValueMap()
		val bakes: MutableMap<String, JsonObject> = SoftValueMap()
		/** Document nodes read from the archive mirror, by path. */
		val nodes: MutableMap<String, JsonObject> = SoftValueMap()
		/** One object per distinct bake written inline, as snapshots from before bakes were shared hold them. */
		val inlineBakes: MutableMap<JsonObject, JsonObject> = WeakKeySoftValueMap()
		/** Each bake object's decoded result, so revisions with one bake share it. */
		val bakeResults: MutableMap<JsonObject, io.github.psd2live.algorithms.simulation.SimBakeResult> = WeakKeySoftValueMap()
		/**
		 * One object per distinct entry: a journal's last chunk ends at its end, so a revision and the next one
		 * hold the same trailing entries in different chunks.
		 */
		val entries: MutableMap<JsonObject, JsonObject> = WeakKeySoftValueMap()
	}

	private class SoftValueMap<K, V : Any> : AbstractMutableMap<K, V>() {
		private val data = HashMap<K, java.lang.ref.SoftReference<V>>()

		override fun get(key: K): V? {
			val ref = data[key] ?: return null
			val value = ref.get()
			if (value == null) data.remove(key)
			return value
		}

		override fun put(key: K, value: V): V? = data.put(key, java.lang.ref.SoftReference(value))?.get()

		override fun remove(key: K): V? = data.remove(key)?.get()

		override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
			get() = throw UnsupportedOperationException("SoftValueMap does not support entry iteration")
	}

	private class WeakKeySoftValueMap<K, V : Any> : AbstractMutableMap<K, V>() {
		private val data = java.util.WeakHashMap<K, java.lang.ref.SoftReference<V>>()

		override fun get(key: K): V? {
			val ref = data[key] ?: return null
			val value = ref.get()
			if (value == null) data.remove(key)
			return value
		}

		override fun put(key: K, value: V): V? = data.put(key, java.lang.ref.SoftReference(value))?.get()

		override fun remove(key: K): V? = data.remove(key)?.get()

		override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
			get() = throw UnsupportedOperationException("WeakKeySoftValueMap does not support entry iteration")
	}

	companion object {
		const val STORE_VERSION = 1
		private const val SIMULATIONS = "simulations"
		/** Key of a simulation's bake stored as a shared file: `{"$BAKE_REF": "<sha256>"}`. */
		internal const val BAKE_REF = "\$bake"
		/** Replacing a file retries for about half a second in all before the refusal is reported. */
		private const val REPLACE_ATTEMPTS = 10
		internal val CLEAN_SNAPSHOT_KEYS = setOf(
			"version", "settings", "canvasWidth", "canvasHeight", "groups", "layers",
			"layerVisibility", "layerOverrides", "parentOverrides", "meshOverrides",
			WorkspaceLayoutCodec.LAYOUT, AssetPoolCodec.ASSETS,
			io.github.psd2live.document.scene.SceneStateCodec.SCENE,
			AtlasStateCodec.ATLAS, "rigEdits",
		)
		internal val CLEAN_RIG_KEYS = setOf(
			"skeleton", "physics", "physicsDisabled", "physicsOrder", "physicsFps",
			"swings", "motions", "motionSources", "motionPresets", "simulations",
			"interiorEffects", "hitAreas", "expressions", "pose", "modifierStack",
			"touchPolicies", "meshColliders", "colliders", "dynamicSurfaces", "logicGraph", "landmarks",
			"generatorOverrides",
		)
		internal val CLEAN_LAYOUT_KEYS = setOf(
			"layerTags", "generation", "reference", "references", "referenceLayerIds",
			"referencePins", "drawingKit", "drawings", "hdCandidates", "hdReports", "hdDiagnostics",
		)

		internal fun detectLegacyKeys(snapshot: JsonObject): List<String> {
			val reasons = LinkedHashSet<String>()
			if (MerkleTreeV3.LEGACY_SUBTREE_MARKER in snapshot) reasons += "legacy_merkle_subtree"
			val unknownRoot = snapshot.keys - CLEAN_SNAPSHOT_KEYS
			if (unknownRoot.isNotEmpty()) reasons += "legacy_root_keys:${unknownRoot.sorted().joinToString(",")}"
			val rig = snapshot["rigEdits"] as? JsonObject
			if (rig != null) {
				if (MerkleTreeV3.LEGACY_SUBTREE_MARKER in rig) reasons += "legacy_rig_subtree"
				val unknownRig = rig.keys - CLEAN_RIG_KEYS - MerkleTreeV3.LEGACY_SUBTREE_MARKER
				if (unknownRig.isNotEmpty()) reasons += "legacy_rig_keys:${unknownRig.sorted().joinToString(",")}"
			}
			val layout = snapshot[WorkspaceLayoutCodec.LAYOUT] as? JsonObject
			if (layout != null) {
				val unknownLayout = layout.keys - CLEAN_LAYOUT_KEYS
				if (unknownLayout.isNotEmpty()) reasons += "legacy_layout_keys:${unknownLayout.sorted().joinToString(",")}"
			}
			return reasons.toList()
		}

		/** Each bake's packed bytes and their hash, by the identity of its JSON object. */
		private val packedBakes = IdentityWeakCache<JsonObject, Pair<String, ByteArray>>()
		/** Each bake's JSON as last stored, while memory allows, so encoding a commit does not write its numbers out again. */
		private val bakeJson = IdentityWeakCache<io.github.psd2live.algorithms.simulation.SimBakeResult, SoftReference<JsonObject>>()

		private fun storedBakeJson(bake: io.github.psd2live.algorithms.simulation.SimBakeResult): JsonObject =
			bakeJson.getOrPut(bake) { SoftReference(bake.toJson()) }.get() ?: bake.toJson().also { bakeJson.put(bake, SoftReference(it)) }

		/** [bake] packed ([PackedJson]) with the SHA-256 of those bytes, its file name. */
		internal fun packedBake(bake: JsonObject): Pair<String, ByteArray> = packedBakes.getOrPut(bake) {
			val bytes = PackedJson.encode(bake)
			WorkspaceRevisions.sha256(bytes) to bytes
		}

		/** The bake a packed file holds, checked against its [hash]. */
		internal fun unpackBake(hash: String, bytes: ByteArray): JsonObject {
			require(WorkspaceRevisions.sha256(bytes) == hash) { "Bake checksum mismatch: $hash" }
			return PackedJson.decode(bytes).jsonObject
		}

		/** [simulations] with each bake replaced by `{"$BAKE_REF": hash}`, [write] given each bake's hash and bytes. */
		internal fun shareBakes(simulations: JsonArray, write: (String, ByteArray) -> Unit): JsonArray {
			var changed = false
			val shared = simulations.map { simulation ->
				val bake = (simulation as? JsonObject)?.get("bake") as? JsonObject
				if (bake == null || isBakeReference(bake)) simulation
				else {
					val (hash, bytes) = packedBake(bake)
					write(hash, bytes)
					changed = true
					JsonObject(simulation.jsonObject + ("bake" to buildJsonObject { put(BAKE_REF, hash) }))
				}
			}
			return if (changed) JsonArray(shared) else simulations
		}

		/**
		 * [simulations] with each bake reference replaced by the bake [read] gives for its hash, and each bake written
		 * inline by the one equal object [inline] holds.
		 */
		internal fun resolveBakes(simulations: JsonArray, inline: MutableMap<JsonObject, JsonObject>? = null, read: (String) -> JsonObject): JsonArray {
			var changed = false
			val resolved = simulations.map { simulation ->
				val bake = (simulation as? JsonObject)?.get("bake") as? JsonObject
				val reference = bake?.takeIf(::isBakeReference)
				if (bake == null) simulation
				else if (reference == null) {
					val shared = inline?.getOrPut(bake) { bake } ?: bake
					if (shared !== bake) { changed = true; JsonObject(simulation.jsonObject + ("bake" to shared)) } else simulation
				} else {
					val hash = reference.getValue(BAKE_REF).jsonPrimitive.content
					require(hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid bake reference" }
					changed = true
					JsonObject(simulation.jsonObject + ("bake" to read(hash)))
				}
			}
			return if (changed) JsonArray(resolved) else simulations
		}

		internal fun isBakeReference(value: JsonObject) = value.size == 1 && BAKE_REF in value

		/** The name of the snapshot file of the revision with [snapshotHash], without `.json`. */
		internal fun snapshotKey(snapshotHash: String): String = WorkspaceRevisions.sha256(snapshotHash.encodeToByteArray())

		/** The rasters (digest, width, height) [snapshot]'s source art and asset pool name. */
		private fun rasterRefs(snapshot: JsonObject): List<Triple<String, Int, Int>> = buildList {
			for (element in snapshot.optionalArray("layers")) {
				val layer = element as? JsonObject ?: continue
				val hash = layer.optionalString("rgbaBlob") ?: continue
				val width = layer["rasterWidth"]?.jsonPrimitive?.intOrNull ?: continue
				val height = layer["rasterHeight"]?.jsonPrimitive?.intOrNull ?: continue
				add(Triple(hash, width, height))
			}
			addAll(AssetPoolCodec.rasterRefs(snapshot[AssetPoolCodec.ASSETS] as? JsonObject))
		}

		/** The blob files under `blobs/` holding the rasters and raw PNG assets [snapshot] names. */
		internal fun rasterFiles(snapshot: JsonObject): Set<String> = buildSet {
			for ((hash, width, height) in rasterRefs(snapshot)) {
				val key = WorkspaceRevisions.sha256(hash.encodeToByteArray())
				add(if (width <= 0 || height <= 0) "$key.rgba.gz" else "$key-${width}x${height}.png")
			}
			for (pngHash in AssetPoolCodec.pngRefs(snapshot[AssetPoolCodec.ASSETS] as? JsonObject)) {
				val key = WorkspaceRevisions.sha256(pngHash.encodeToByteArray())
				add("$key.raw.png")
			}
		}

		/** Replaces large simulation bakes with content-addressed file references under `history/bakes/`. */
		internal fun shareContent(value: JsonObject, write: (String, () -> ByteArray) -> Unit): JsonObject {
			val rig = value["rigEdits"]?.jsonObject ?: return value
			val simulations = rig[SIMULATIONS] as? JsonArray ?: return value
			val shared = shareBakes(simulations) { hash, bytes -> write("history/bakes/$hash.bin") { bytes } }
			if (shared === simulations) return value
			return JsonObject(value + ("rigEdits" to JsonObject(rig + (SIMULATIONS to shared))))
		}

		/** Resolves shared simulation bake references in [snapshot]. */
		internal fun expandSnapshot(project: Path, snapshot: JsonObject, shared: SharedContent = SharedContent()): JsonObject {
			val rig = snapshot["rigEdits"] as? JsonObject ?: return snapshot
			val simulations = rig[SIMULATIONS] as? JsonArray ?: return snapshot
			val resolved = resolveBakes(simulations, shared.inlineBakes) { hash ->
				shared.bakes.getOrPut(hash) {
					val file = project.resolve("history/bakes/$hash.bin")
					require(Files.isRegularFile(file)) { "Bake is missing: $hash" }
					unpackBake(hash, Files.readAllBytes(file))
				}
			}
			if (resolved === simulations) return snapshot
			return JsonObject(snapshot + ("rigEdits" to JsonObject(rig + (SIMULATIONS to resolved))))
		}

		/**
		 * [image]'s pixels as non-premultiplied RGBA bytes, exactly as [BufferedImage.getRGB] gives them. 8-bit
		 * sRGB interleaved rasters (what the PNG reader returns for RGB and RGBA files) and int ARGB images are read
		 * from their buffer directly; any other layout goes through `getRGB` a block of rows at a time.
		 */
		internal fun rgbaOf(image: java.awt.image.BufferedImage): ByteArray {
			val width = image.width
			val height = image.height
			val out = ByteArray(Math.multiplyExact(Math.multiplyExact(width, height), 4))
			if (copyInterleaved(image, out) || copyIntArgb(image, out)) return out
			val rows = maxOf(1, 65536 / maxOf(1, width))
			val argb = IntArray(width * minOf(rows, height))
			var y = 0
			while (y < height) {
				val count = minOf(rows, height - y)
				image.getRGB(0, y, width, count, argb, 0, width)
				var o = y * width * 4
				for (i in 0 until width * count) {
					val pixel = argb[i]
					out[o] = (pixel ushr 16).toByte(); out[o + 1] = (pixel ushr 8).toByte()
					out[o + 2] = pixel.toByte(); out[o + 3] = (pixel ushr 24).toByte()
					o += 4
				}
				y += count
			}
			return out
		}

		/** An 8-bit sRGB RGB or non-premultiplied RGBA image with one interleaved byte buffer, copied into [out]. */
		private fun copyInterleaved(image: java.awt.image.BufferedImage, out: ByteArray): Boolean {
			val model = image.colorModel as? java.awt.image.ComponentColorModel ?: return false
			val raster = image.raster
			val sample = raster.sampleModel as? java.awt.image.PixelInterleavedSampleModel ?: return false
			val buffer = raster.dataBuffer as? java.awt.image.DataBufferByte ?: return false
			val bands = sample.numBands
			val alpha = model.hasAlpha()
			if (!model.colorSpace.isCS_sRGB || model.isAlphaPremultiplied || bands != (if (alpha) 4 else 3) ||
				model.componentSize.any { it != 8 } || buffer.numBanks != 1 || raster.parent != null ||
				raster.sampleModelTranslateX != 0 || raster.sampleModelTranslateY != 0) return false
			val stride = sample.scanlineStride
			val step = sample.pixelStride
			val offsets = sample.bandOffsets
			val base = buffer.offset
			val data = buffer.data
			val r = offsets[0]; val g = offsets[1]; val b = offsets[2]; val a = if (alpha) offsets[3] else -1
			var o = 0
			for (y in 0 until image.height) {
				var i = base + y * stride
				for (x in 0 until image.width) {
					out[o] = data[i + r]; out[o + 1] = data[i + g]; out[o + 2] = data[i + b]
					out[o + 3] = if (a >= 0) data[i + a] else -1
					o += 4; i += step
				}
			}
			return true
		}

		/** A `TYPE_INT_ARGB` image with one int buffer, copied into [out]. */
		private fun copyIntArgb(image: java.awt.image.BufferedImage, out: ByteArray): Boolean {
			if (image.type != java.awt.image.BufferedImage.TYPE_INT_ARGB) return false
			val raster = image.raster
			val sample = raster.sampleModel as? java.awt.image.SinglePixelPackedSampleModel ?: return false
			val buffer = raster.dataBuffer as? java.awt.image.DataBufferInt ?: return false
			if (buffer.numBanks != 1 || raster.parent != null || raster.sampleModelTranslateX != 0 || raster.sampleModelTranslateY != 0) return false
			val data = buffer.data
			var o = 0
			for (y in 0 until image.height) {
				var i = buffer.offset + y * sample.scanlineStride
				for (x in 0 until image.width) {
					val pixel = data[i++]
					out[o] = (pixel ushr 16).toByte(); out[o + 1] = (pixel ushr 8).toByte()
					out[o + 2] = pixel.toByte(); out[o + 3] = (pixel ushr 24).toByte()
					o += 4
				}
			}
			return true
		}

		fun defaultRoot(): Path {
			System.getProperty("psd2live.agent.store")?.takeIf(String::isNotBlank)?.let { return Path.of(it) }
			val localAppData = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
			return if (localAppData != null) Path.of(localAppData, "PSD2Live", "agent-workspaces")
			else Path.of(System.getProperty("user.home"), ".psd2live", "agent-workspaces")
		}

		inline fun <reified T : Enum<T>> enumValue(raw: String): T =
			runCatching { enumValueOf<T>(raw) }.getOrElse { invalid("enum value '$raw'") }

		fun invalid(field: String): Nothing = throw IllegalArgumentException("Invalid workspace store field: $field")
	}
}

internal data class WorkspaceSourceGroup(
	override val path: String,
	override val name: String,
	override val visible: Boolean,
	override val opacity: Float,
	override val clipped: Boolean,
	override val blend: LayerBlend,
	override val passThrough: Boolean,
) : SourceGroup

private fun JsonObject.requiredString(name: String): String = this[name]?.jsonPrimitive?.contentOrNull ?: WorkspaceStore.invalid(name)
private fun JsonObject.optionalString(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull
private fun JsonObject.requiredInt(name: String): Int = this[name]?.jsonPrimitive?.intOrNull ?: WorkspaceStore.invalid(name)
private fun JsonObject.requiredLong(name: String): Long = this[name]?.jsonPrimitive?.longOrNull ?: WorkspaceStore.invalid(name)
private fun JsonObject.requiredFloat(name: String): Float = this[name]?.jsonPrimitive?.floatOrNull ?: WorkspaceStore.invalid(name)
private fun JsonObject.requiredBoolean(name: String): Boolean = this[name]?.jsonPrimitive?.booleanOrNull ?: WorkspaceStore.invalid(name)
private fun JsonObject.requiredObject(name: String): JsonObject = this[name]?.jsonObject ?: WorkspaceStore.invalid(name)
private fun JsonObject.optionalObject(name: String): JsonObject = this[name]?.jsonObject ?: JsonObject(emptyMap())
private fun JsonObject.optionalArray(name: String): JsonArray = this[name]?.jsonArray ?: JsonArray(emptyList())
private fun JsonObject.optionalFloat(name: String): Float? = this[name]?.jsonPrimitive?.floatOrNull
private fun JsonObject.optionalBoolean(name: String): Boolean? = this[name]?.jsonPrimitive?.booleanOrNull
