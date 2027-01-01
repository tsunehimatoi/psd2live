/**
 * Disk repository for workspace history, snapshots, rasters, assets, views, tasks, and recovery state.
 * Supports lazy loading from Project Format v3 archives and crash-safe WAL recovery.
 */
package io.github.psd2live.project

import io.github.psd2live.algorithms.simulation.SimBakeResult
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.RigObjects
import io.github.psd2live.history.WorkspaceHistoryNode
import io.github.psd2live.history.WorkspaceHistorySelection
import io.github.psd2live.history.WorkspaceHistoryState
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.awt.image.BufferedImage
import java.lang.ref.SoftReference
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.Base64
import java.util.IdentityHashMap
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Disk repository for Agent workspace state. History node, snapshot, raster and staged-asset files
 * are immutable/content-addressed. Only HEAD and the task checkpoint document are atomically replaced.
 */
class WorkspaceStore(
	val root: Path = defaultRoot(),
	/**
	 * A store whose raster files this one takes instead of encoding the pixels again: a save stages the live
	 * working store's PNG for every raster it already holds, linked (or copied with its attributes).
	 */
	internal val rasterSource: WorkspaceStore? = null,
) {
	private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
	/**
	 * Content-addressed files (snapshots, nodes, journal chunks, payloads, rasters) this store wrote or found. They
	 * never change or go away, so a commit stats only the files new to it instead of every node of the history.
	 */
	internal val stored: MutableSet<Path> = ConcurrentHashMap.newKeySet()
	@Volatile
	var v3Session: V3ArchiveSession? = null

	fun attachV3Session(session: V3ArchiveSession) {
		val previous = v3Session
		v3Session = session
		if (previous != null && previous !== session) {
			runQuietly { previous.close() }
		}
		// Rig objects and authored revisions of an archive are read lazily; every newly attached session
		// (open, save-over-open, repack/GC reattach) must be registered with RigObjects.
		MaterializedRigStore.adoptFromV3(session)
		RigObjects.addFolder(
			projectRoot(session.manifest.projectId).resolve(ProjectArchive.WORKING_RIG_OBJECTS),
		)
	}

	fun closeV3Session() {
		v3Session?.let { runQuietly { it.close() } }
		v3Session = null
	}

	/**
	 * Temporarily detaches an open v3 session targeting [target] while [block] replaces the archive on disk
	 * (required on Windows where an open ZipFile prevents atomic file replacement), then re-attaches it.
	 */
	fun <T> withDetachedV3Session(target: Path, block: () -> T): T {
		val normalized = target.toAbsolutePath().normalize()
		val existing = v3Session
		if (existing == null || existing.archivePath != normalized) return block()
		closeV3Session()
		return try {
			block()
		} finally {
			if (Files.isRegularFile(normalized)) {
				runBestEffort("WorkspaceStore.reattachV3Session") { attachV3Session(V3ArchiveSession.open(normalized)) }
			}
		}
	}

	internal fun isStored(path: Path): Boolean = path in stored || Files.isRegularFile(path).also { if (it) stored.add(path) }

    /**
     * Copies [projectId]'s auxiliary data to [target]. [viewImages] includes the PNG of every view the agent tools
     * rendered: nothing reads them back, and a long session left hundreds in each saved project, so saving leaves
     * them out. The views' spatial references stay, since assets placed from a view name it.
     */
    @Synchronized
    fun copyAuxiliary(projectId: String, target: Path, targetProjectId: String = projectId,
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
		RigObjects.addFolder(project.resolve(ProjectArchive.WORKING_RIG_OBJECTS))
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
	fun loadHistoryFromV3(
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
	fun recoverFromWal(projectId: String): Boolean {
		val project = projectRoot(projectId)
		val records = ProjectWal.readValidRecords(project)
		if (records.isEmpty()) return false
		val existingIds = LinkedHashSet<String>()
		val headFile = project.resolve("HEAD.json")
		if (Files.isRegularFile(headFile)) {
			var existingHead: JsonObject? = null
			runBestEffort("WorkspaceStore.readHeadForWal") { existingHead = readJson(headFile) }
			existingHead?.get("nodeOrder")?.jsonArray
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
			var currentHead: String? = null
			if (Files.isRegularFile(headFile)) {
				runBestEffort("WorkspaceStore.readCurrentHeadForWal") { currentHead = readJson(headFile).optionalString("headNodeId") }
			}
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

	fun encodeDocumentForV3(document: WorkspaceDocument, project: Path): JsonObject =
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
            asset.originalPng?.let { put("originalPng", Base64.getEncoder().encodeToString(it)) }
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
            originalPng = objectValue.optionalString("originalPng")?.let { Base64.getDecoder().decode(it) },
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
		val bounds = Bounds(rect.requiredFloat("left"), rect.requiredFloat("top"), rect.requiredFloat("right"), rect.requiredFloat("bottom"))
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
		fun bounds(name: String): Bounds {
			val value = metadata.requiredObject(name)
			return Bounds(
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
    fun persistRecoveryCheckpoint(projectId: String, history: WorkspaceHistoryState<WorkspaceDocument>,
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
    fun loadRecoveryCheckpoint(projectId: String): WorkspaceRecoveryCheckpoint? {
        val file = projectRoot(projectId).resolve("recovery.json")
        if (!Files.isRegularFile(file)) return null // Histories from before complete checkpoints remain readable.
        val value = readJson(file)
        require(value.requiredInt("version") == 1) { "Unsupported recovery checkpoint version" }
        return WorkspaceRecoveryCheckpoint(value.requiredString("loadingIdentity"), value.requiredString("state"),
            value.requiredString("historyHead"), value.getValue("presentation").jsonObject,
            value.getValue("auxiliary").jsonObject, value.optionalArray("tasks").map(::decodeTask))
    }

	private fun encodeDocument(document: WorkspaceDocument, project: Path): JsonObject =
		encodeDocumentImpl(this, document, project)

	private fun decodeDocument(
		rawValue: JsonObject,
		project: Path,
		rasterCache: MutableMap<String, ByteArray> = mutableMapOf(),
		bakes: MutableMap<JsonObject, SimBakeResult> = IdentityHashMap(),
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
		return decodeDocumentImpl(this, value, project, rasterCache, bakes)
	}

	internal fun persistRaster(project: Path, rgba: ByteArray, width: Int, height: Int): String =
		persistRasterImpl(this, project, rgba, width, height)

	internal fun persistPng(project: Path, pngBytes: ByteArray): String =
		persistPngImpl(this, project, pngBytes)

	internal fun loadPng(project: Path, hash: String): ByteArray =
		loadPngImpl(this, project, hash)

	internal fun loadRaster(project: Path, hash: String, width: Int, height: Int): ByteArray =
		loadRasterImpl(this, project, hash, width, height)

	private fun loadRasters(project: Path, snapshots: Collection<JsonObject>, loaded: Set<String> = emptySet()): Map<String, ByteArray> =
		loadRastersImpl(this, project, snapshots, loaded)

	fun projectRoot(projectId: String): Path {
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

	/** Whether two immutable files hold the same content; JSON compares objects so formatting does not matter. */
	private fun sameFileContent(a: Path, b: Path): Boolean =
		if (b.fileName.toString().endsWith(".json")) readJson(a) == readJson(b) else Files.mismatch(a, b) == -1L

	internal fun fileKey(value: String): String = sha256(value.encodeToByteArray())

	internal fun sha256(bytes: ByteArray): String = PackFileV3.sha256Hex(bytes)

	private fun JsonObjectBuilder.putBounds(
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
	class SharedContent {
		val chunks: MutableMap<String, List<JsonObject>> = SoftValueMap()
		val payloads: MutableMap<String, String> = SoftValueMap()
		val bakes: MutableMap<String, JsonObject> = SoftValueMap()
		/** Document nodes read from the archive mirror, by path. */
		val nodes: MutableMap<String, JsonObject> = SoftValueMap()
		/** One object per distinct bake written inline, as snapshots from before bakes were shared hold them. */
		val inlineBakes: MutableMap<JsonObject, JsonObject> = WeakKeySoftValueMap()
		/** Each bake object's decoded result, so revisions with one bake share it. */
		val bakeResults: MutableMap<JsonObject, SimBakeResult> = WeakKeySoftValueMap()
		/**
		 * One object per distinct entry: a journal's last chunk ends at its end, so a revision and the next one
		 * hold the same trailing entries in different chunks.
		 */
		val entries: MutableMap<JsonObject, JsonObject> = WeakKeySoftValueMap()
	}

	private class SoftValueMap<K, V : Any> : AbstractMutableMap<K, V>() {
		private val data = HashMap<K, SoftReference<V>>()

		override fun get(key: K): V? {
			val ref = data[key] ?: return null
			val value = ref.get()
			if (value == null) data.remove(key)
			return value
		}

		override fun put(key: K, value: V): V? = data.put(key, SoftReference(value))?.get()

		override fun remove(key: K): V? = data.remove(key)?.get()

		override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
			get() = throw UnsupportedOperationException("SoftValueMap does not support entry iteration")
	}

	private class WeakKeySoftValueMap<K, V : Any> : AbstractMutableMap<K, V>() {
		private val data = WeakHashMap<K, SoftReference<V>>()

		override fun get(key: K): V? {
			val ref = data[key] ?: return null
			val value = ref.get()
			if (value == null) data.remove(key)
			return value
		}

		override fun put(key: K, value: V): V? = data.put(key, SoftReference(value))?.get()

		override fun remove(key: K): V? = data.remove(key)?.get()

		override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
			get() = throw UnsupportedOperationException("WeakKeySoftValueMap does not support entry iteration")
	}

	companion object {
		const val STORE_VERSION = 1
		internal const val SIMULATIONS = "simulations"
		/** Key of a simulation's bake stored as a shared file: `{"$BAKE_REF": "<sha256>"}`. */
		const val BAKE_REF = "\$bake"
		/** Replacing a file retries for about half a second in all before the refusal is reported. */
		private const val REPLACE_ATTEMPTS = 10
		val CLEAN_SNAPSHOT_KEYS = cleanSnapshotKeys
		val CLEAN_RIG_KEYS = cleanRigKeys
		val CLEAN_LAYOUT_KEYS = cleanLayoutKeys

		fun detectLegacyKeys(snapshot: JsonObject): List<String> = detectLegacyKeysImpl(snapshot)

		/** [bake] packed ([PackedJson]) with the SHA-256 of those bytes, its file name. */
		fun packedBake(bake: JsonObject): Pair<String, ByteArray> = packedBakeImpl(bake)

		/** The bake a packed file holds, checked against its [hash]. */
		fun unpackBake(hash: String, bytes: ByteArray): JsonObject = unpackBakeImpl(hash, bytes)

		/** [simulations] with each bake replaced by `{"$BAKE_REF": hash}`, [write] given each bake's hash and bytes. */
		fun shareBakes(simulations: JsonArray, write: (String, ByteArray) -> Unit): JsonArray =
			shareBakesImpl(simulations, write)

		/**
		 * [simulations] with each bake reference replaced by the bake [read] gives for its hash, and each bake written
		 * inline by the one equal object [inline] holds.
		 */
		fun resolveBakes(simulations: JsonArray, inline: MutableMap<JsonObject, JsonObject>? = null, read: (String) -> JsonObject): JsonArray =
			resolveBakesImpl(simulations, inline, read)

		fun isBakeReference(value: JsonObject) = value.size == 1 && BAKE_REF in value

		/** The name of the snapshot file of the revision with [snapshotHash], without `.json`. */
		fun snapshotKey(snapshotHash: String): String = WorkspaceRevisions.sha256(snapshotHash.encodeToByteArray())

		/** The blob files under `blobs/` holding the rasters and raw PNG assets [snapshot] names. */
		fun rasterFiles(snapshot: JsonObject): Set<String> = rasterFilesImpl(snapshot)

		/** Replaces large simulation bakes with content-addressed file references under `history/bakes/`. */
		fun shareContent(value: JsonObject, write: (String, () -> ByteArray) -> Unit): JsonObject =
			shareContentImpl(value, write)

		/** Resolves shared simulation bake references in [snapshot]. */
		fun expandSnapshot(project: Path, snapshot: JsonObject, shared: SharedContent = SharedContent()): JsonObject =
			expandSnapshotImpl(project, snapshot, shared)

		/**
		 * [image]'s pixels as non-premultiplied RGBA bytes, exactly as [BufferedImage.getRGB] gives them. 8-bit
		 * sRGB interleaved rasters (what the PNG reader returns for RGB and RGBA files) and int ARGB images are read
		 * from their buffer directly; any other layout goes through `getRGB` a block of rows at a time.
		 */
		fun rgbaOf(image: BufferedImage): ByteArray = rgbaOfImpl(image)

		fun defaultRoot(): Path {
			System.getProperty("psd2live.agent.store")?.takeIf(String::isNotBlank)?.let { return Path.of(it) }
			val localAppData = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
			return if (localAppData != null) Path.of(localAppData, "PSD2Live", "agent-workspaces")
			else Path.of(System.getProperty("user.home"), ".psd2live", "agent-workspaces")
		}

		inline fun <reified T : Enum<T>> enumValue(raw: String): T =
			enumValues<T>().firstOrNull { it.name == raw } ?: invalid("enum value '$raw'")

		fun invalid(field: String): Nothing = throw IllegalArgumentException("Invalid workspace store field: $field")
	}
}
