package io.github.psd2live.application.clipboard

import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.application.scene.DeformerDeleteMode
import io.github.psd2live.application.scene.PartDeleteMode
import io.github.psd2live.application.scene.SceneDeleteMutation
import io.github.psd2live.application.scene.SceneDeleteTarget
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetFolder
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.asset.SceneLayerRecord
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.DeformerNode
import io.github.psd2live.document.scene.PartNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneDeformPathNode
import io.github.psd2live.document.scene.SceneGlueNode
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneParameterNode
import io.github.psd2live.document.scene.SceneReferenceNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.project.LayoutReference
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.SurfaceSlice

/** Target selector for unified Copy / Cut operations across all 8 object types. */
sealed interface ClipboardSelection {
	data class Mesh(val meshId: String) : ClipboardSelection
	data class Deformer(val deformerId: String) : ClipboardSelection
	data class Part(val partId: String) : ClipboardSelection
	data class CanvasLayer(val layerId: String) : ClipboardSelection
	data class Reference(val referenceId: String) : ClipboardSelection
	data class Asset(val assetId: AssetId) : ClipboardSelection
	data class AssetFolder(val folderId: String) : ClipboardSelection
	data class Parameter(val parameterId: String) : ClipboardSelection
}

/**
 * Self-contained immutable subgraph snapshot held on the unified clipboard.
 *
 * Unlike ID-only clipboards, every entity, full subtree, 1:1 CanvasLayer, internal relationship
 * (parent/part/mask/glue/path/vertexGroup/keyform), referenced parameter definitions, and referenced
 * [ImageAsset] payload is captured at Copy/Cut time so:
 * - Cut (`Ctrl+X`) + Paste (`Ctrl+V`) ALWAYS restores 100% of the subtree & 1:1 layer even after true deletion.
 * - Same-project Paste shares existing [AssetId]s (0 new assets, 0 duplicate atlas islands).
 * - Cross-project Paste deduplicates assets by canonical RGBA SHA-256 and preserves full parameter metadata.
 */
data class UnifiedClipboardSnapshot(
	val sourceProjectId: String?,
	val isCut: Boolean,
	val selections: List<ClipboardSelection>,
	val parts: List<PartNode> = emptyList(),
	val deformers: List<DeformerNode> = emptyList(),
	val meshes: List<ArtMeshNode> = emptyList(),
	val layers: List<SceneLayerRecord> = emptyList(),
	val references: List<LayoutReference> = emptyList(),
	val parameters: List<SceneParameterNode> = emptyList(),
	val keyforms: List<SceneKeyformEntry> = emptyList(),
	val glues: List<SceneGlueNode> = emptyList(),
	val deformPaths: List<SceneDeformPathNode> = emptyList(),
	val vertexGroups: List<SceneVertexGroupNode> = emptyList(),
	val folders: List<AssetFolder> = emptyList(),
	val explicitAssets: List<ImageAsset> = emptyList(),
	val embeddedAssets: Map<AssetId, ImageAsset> = emptyMap(),
	val embeddedParameters: Map<String, SceneParameterNode> = emptyMap(),
	val rigExtensions: List<String> = emptyList(),
) {
	val isEmpty: Boolean
		get() = parts.isEmpty() && deformers.isEmpty() && meshes.isEmpty() && layers.isEmpty() &&
			references.isEmpty() && parameters.isEmpty() && folders.isEmpty() && explicitAssets.isEmpty()
}

/** Result of [UnifiedClipboardEngine.cut]. */
data class UnifiedCutResult(
	val snapshot: UnifiedClipboardSnapshot,
	val document: WorkspaceDocument,
	val scene: SceneState,
)

/** Result of [UnifiedClipboardEngine.paste]. */
data class UnifiedPasteResult(
	val document: WorkspaceDocument,
	val scene: SceneState,
	val pastedMeshIds: Map<String, String> = emptyMap(),
	val pastedDeformerIds: Map<String, String> = emptyMap(),
	val pastedPartIds: Map<String, String> = emptyMap(),
	val pastedLayerIds: Map<String, String> = emptyMap(),
	val pastedReferenceIds: Map<String, String> = emptyMap(),
	val pastedAssetIds: Map<AssetId, AssetId> = emptyMap(),
	val pastedFolderIds: Map<String, String> = emptyMap(),
	val pastedParameterIds: Map<String, String> = emptyMap(),
	val autoCreatedParameterIds: Set<String> = emptySet(),
)

/**
 * Single Immediate-Mode Copy / Cut / Paste engine serving both in-project and cross-project transfers across
 * all 8 object types with deterministic IDs, zero pixel duplication on same-project paste, and canonical
 * RGBA SHA-256 asset deduplication on cross-project paste.
 */
internal class UnifiedClipboardEngine {
	companion object {
		/** Creates a new [UnifiedClipboardEngine] instance. */
		fun create(): UnifiedClipboardEngine = UnifiedClipboardEngine()

		/**
		 * Shared canonical RGBA SHA-256 asset deduplication & deterministic import helper used by both
		 * [UnifiedClipboardEngine] and cross-project paste flows so identical pixels are never duplicated
		 * (even when the target pool holds lazy [io.github.psd2live.document.asset.EncodedPngPixelData]).
		 */
		fun resolveOrImportBitmapAsset(
			pool: AssetPool,
			name: String,
			pixels: DirectRasterPixelData,
			defaultPlacement: LayerCanvasRect?,
			origin: AssetOrigin = AssetOrigin.USER_IMPORT,
			sourceUri: String? = null,
		): Pair<AssetPool, AssetId> {
			val existing = pool.findByContentHash(
				sha256 = pixels.sha256,
				kind = AssetKind.BITMAP,
				width = pixels.width,
				height = pixels.height,
			)
			if (existing != null) return pool to existing.id
			val taken = pool.assets.mapTo(HashSet()) { it.id.raw }
			val fresh = AssetId(StableIds.fresh("asset_${pixels.sha256.take(12)}") { it in taken })
			val nextPool = pool.putAsset(
				ImageAsset(
					id = fresh,
					name = name,
					folderId = null,
					kind = AssetKind.BITMAP,
					origin = origin,
					pixels = pixels,
					defaultPlacement = defaultPlacement,
					sourceUri = sourceUri ?: "",
				),
			)
			return nextPool to fresh
		}
	}

	@Volatile
	private var currentSnapshot: UnifiedClipboardSnapshot? = null

	fun latest(): UnifiedClipboardSnapshot? = currentSnapshot
	fun clear() { currentSnapshot = null }
	fun install(snapshot: UnifiedClipboardSnapshot) { currentSnapshot = snapshot }

	/** Captures a self-contained subgraph snapshot for [selections] and stores it on the clipboard. */
	fun copy(
		projectId: String?,
		document: WorkspaceDocument,
		scene: SceneState,
		selections: List<ClipboardSelection>,
	): UnifiedClipboardSnapshot {
		val snapshot = extract(projectId, document, scene, selections, isCut = false)
		currentSnapshot = snapshot
		return snapshot
	}

	/**
	 * Captures a self-contained subgraph snapshot FIRST, then true-deletes the selected objects from
	 * `(document, scene)`. Subsequent [paste] restores the complete subtree & 1:1 layers cleanly.
	 */
	fun cut(
		projectId: String?,
		document: WorkspaceDocument,
		scene: SceneState,
		selections: List<ClipboardSelection>,
	): UnifiedCutResult {
		val snapshot = extract(projectId, document, scene, selections, isCut = true)
		val deleteTargets = selections.map { sel ->
			when (sel) {
				is ClipboardSelection.Mesh -> SceneDeleteTarget.Mesh(sel.meshId)
				is ClipboardSelection.Deformer -> SceneDeleteTarget.Deformer(sel.deformerId, DeformerDeleteMode.DELETE_SUBTREE)
				is ClipboardSelection.Part -> SceneDeleteTarget.Part(sel.partId, PartDeleteMode.DELETE_SUBTREE)
				is ClipboardSelection.CanvasLayer -> SceneDeleteTarget.CanvasLayer(sel.layerId)
				is ClipboardSelection.Reference -> SceneDeleteTarget.Reference(sel.referenceId)
				is ClipboardSelection.Asset -> SceneDeleteTarget.Asset(sel.assetId, cascade = true)
				is ClipboardSelection.AssetFolder -> SceneDeleteTarget.AssetFolder(sel.folderId, cascade = true)
				is ClipboardSelection.Parameter -> SceneDeleteTarget.Parameter(sel.parameterId)
			}
		}
		val deleted = SceneDeleteMutation.delete(document, scene, deleteTargets)
		currentSnapshot = snapshot
		return UnifiedCutResult(snapshot, deleted.document, deleted.scene)
	}

	/**
	 * Pastes [snapshot] (defaults to [latest]) into `(targetDocument, targetScene)` with deterministic IDs:
	 * - Same-project paste reuses existing [AssetId]s (0 new assets, 0 duplicate atlas islands).
	 * - Cross-project paste deduplicates referenced AND explicit assets by canonical RGBA SHA-256.
	 * - Restores/clones 1:1 `CanvasLayer` records for pasted ArtMeshes so `AssetReferenceGraph` tracks them accurately.
	 * - Honors explicit [targetPartId], [targetParentDeformerId], and [targetFolderId] when supplied.
	 * - Preserves full `[min, max, default, repeat, kind, name]` metadata when auto-creating missing parameters.
	 * - Remaps keyform coordinate parameter keys whenever a Parameter is renamed on paste.
	 */
	fun paste(
		targetProjectId: String?,
		targetDocument: WorkspaceDocument,
		targetScene: SceneState,
		snapshot: UnifiedClipboardSnapshot = requireNotNull(currentSnapshot) { "Clipboard is empty" },
		targetParentDeformerId: String? = null,
		targetPartId: String? = null,
		targetFolderId: String? = null,
		pinnedIds: Map<String, String> = emptyMap(),
	): UnifiedPasteResult {
		require(!snapshot.isEmpty) { "Clipboard snapshot is empty" }
		val sameProject = targetProjectId != null && targetProjectId == snapshot.sourceProjectId
		var pool = targetDocument.assets
		val folderIdMap = LinkedHashMap<String, String>()
		val assetIdMap = LinkedHashMap<AssetId, AssetId>()

		val takenFolderIds = pool.folders.mapTo(HashSet()) { it.id }
		val takenAssetIds = pool.assets.mapTo(HashSet()) { it.id.raw }

		// 1. Resolve folders & explicit asset copies/moves.
		val snapshotFolderIds = snapshot.folders.mapTo(HashSet()) { it.id }
		for (folder in snapshot.folders) {
			val nextId = if (snapshot.isCut && folder.id !in takenFolderIds) folder.id
			else StableIds.fresh("${folder.id}_copy") { it in takenFolderIds }
			takenFolderIds += nextId
			folderIdMap[folder.id] = nextId
		}
		for (folder in snapshot.folders) {
			val mappedParent = when {
				folder.parentId != null && folder.parentId in snapshotFolderIds -> folderIdMap.getValue(folder.parentId)
				targetFolderId != null -> targetFolderId
				else -> folder.parentId?.takeIf { pool.folder(it) != null }
			}
			pool = pool.putFolder(folder.copy(id = folderIdMap.getValue(folder.id), parentId = mappedParent))
		}

		for (asset in snapshot.explicitAssets) {
			val mappedFolder = when {
				asset.folderId != null && asset.folderId in folderIdMap -> folderIdMap.getValue(asset.folderId)
				targetFolderId != null -> targetFolderId
				else -> asset.folderId?.takeIf { pool.folder(it) != null }
			}
			// Cross-project paste ALWAYS deduplicates by canonical RGBA SHA-256 (both Copy and Cut).
			if (!sameProject) {
				val existing = pool.findByContentHash(
					sha256 = asset.pixels.sha256,
					kind = asset.kind,
					width = asset.width,
					height = asset.height,
				)
				if (existing != null) {
					assetIdMap[asset.id] = existing.id
					continue
				}
			}
			val nextId = AssetId(
				if (snapshot.isCut && asset.id.raw !in takenAssetIds) asset.id.raw
				else StableIds.fresh("${asset.id.raw}_copy") { it in takenAssetIds },
			)
			takenAssetIds += nextId.raw
			assetIdMap[asset.id] = nextId
			pool = pool.putAsset(
				asset.copy(
					id = nextId,
					folderId = mappedFolder,
					origin = if (sameProject) asset.origin else AssetOrigin.USER_IMPORT,
				),
			)
		}

		// 2. Resolve embedded assets referenced by pasted meshes / layers / references:
		//    - Same project: ALWAYS share existing AssetId if still present (0 new assets!).
		//    - Cross project (or after Cut deleted the asset): deduplicate by canonical RGBA SHA-256 first, else import once.
		fun resolveReferencedAsset(oldId: AssetId): AssetId {
			assetIdMap[oldId]?.let { return it }
			if (sameProject && pool.asset(oldId) != null) {
				assetIdMap[oldId] = oldId
				return oldId
			}
			val embedded = snapshot.embeddedAssets[oldId]
				?: return oldId.also { assetIdMap[oldId] = oldId }
			val deduped = pool.findByContentHash(
				sha256 = embedded.pixels.sha256,
				kind = embedded.kind,
				width = embedded.width,
				height = embedded.height,
			)
			if (deduped != null) {
				assetIdMap[oldId] = deduped.id
				return deduped.id
			}
			val nextId = AssetId(
				if (oldId.raw !in takenAssetIds) oldId.raw
				else StableIds.fresh("${oldId.raw}_imp") { it in takenAssetIds },
			)
			takenAssetIds += nextId.raw
			val nextFolder = embedded.folderId?.takeIf { pool.folder(it) != null }
			pool = pool.putAsset(
				embedded.copy(
					id = nextId,
					folderId = nextFolder,
					origin = if (sameProject) embedded.origin else AssetOrigin.USER_IMPORT,
				),
			)
			assetIdMap[oldId] = nextId
			return nextId
		}

		// 3. Allocate deterministic IDs for Parts, Deformers, Meshes, Layers, References, Parameters.
		val takenPartIds = targetScene.parts.mapTo(HashSet()) { it.id }
		val takenDeformerIds = targetScene.deformers.mapTo(HashSet()) { it.id }
		val takenMeshIds = targetScene.meshes.mapTo(HashSet()) { it.id }
		val takenLayerIds = targetDocument.source.layers.mapTo(HashSet()) { it.id.raw }.apply {
			targetScene.layers.mapTo(this) { it.id.raw }
		}
		val takenRefIds = targetDocument.layout.references.mapTo(HashSet()) { it.id }.apply {
			targetScene.references.mapTo(this) { it.id }
		}
		val takenParamIds = targetScene.parameters.mapTo(HashSet()) { it.id }
		val takenPathIds = targetScene.deformPaths.mapTo(HashSet()) { it.id }
		val takenGlueIds = targetScene.glues.mapTo(HashSet()) { it.id }

		fun allocId(kinds: List<String>, oldId: String, taken: MutableSet<String>): String {
			val pinned = kinds.firstNotNullOfOrNull { k -> pinnedIds["$k:$oldId"] } ?: pinnedIds[oldId]
			val chosen = if (pinned != null && pinned.isNotBlank() && pinned !in taken) {
				pinned
			} else if (snapshot.isCut && oldId !in taken) {
				oldId
			} else {
				StableIds.fresh("${oldId}_copy") { it in taken }
			}
			taken += chosen
			return chosen
		}

		val partIdMap = snapshot.parts.associate { it.id to allocId(listOf("part"), it.id, takenPartIds) }
		val deformerIdMap = snapshot.deformers.associate { def ->
			val kind = if (def is WarpDeformerNode) "warp" else "rotation"
			def.id to allocId(listOf(kind, "deformer"), def.id, takenDeformerIds)
		}
		val meshIdMap = snapshot.meshes.associate { it.id to allocId(listOf("mesh"), it.id, takenMeshIds) }
		val layerIdMap = snapshot.layers.associate { it.id.raw to allocId(listOf("layer"), it.id.raw, takenLayerIds) }
		val refIdMap = snapshot.references.associate { it.id to allocId(listOf("reference"), it.id, takenRefIds) }
		val paramIdMap = snapshot.parameters.associate { it.id to allocId(listOf("parameter"), it.id, takenParamIds) }

		// 4. Rebuild remapped Parts, Deformers, Meshes, Keyforms, Glues, DeformPaths, VertexGroups.
		val existingDeformerIds = targetScene.deformers.mapTo(HashSet()) { it.id }
		val existingPartIds = targetScene.parts.mapTo(HashSet()) { it.id }

		val newParts = snapshot.parts.map { part ->
			val parentPart = part.parentPartId?.let { partIdMap[it] }
				?: targetPartId
				?: part.parentPartId?.takeIf { it in existingPartIds }
			part.copy(
				id = partIdMap.getValue(part.id),
				parentPartId = parentPart,
				children = part.children.mapNotNull { child ->
					when (child) {
						is SceneChildRef.PartRef -> partIdMap[child.id]?.let(SceneChildRef::PartRef)
						is SceneChildRef.MeshRef -> meshIdMap[child.id]?.let(SceneChildRef::MeshRef)
					}
				},
			)
		}

		val newDeformers = snapshot.deformers.map { def ->
			val nextParent = def.parentDeformerId?.let { deformerIdMap[it] }
				?: targetParentDeformerId
				?: def.parentDeformerId?.takeIf { it in existingDeformerIds }
			val nextPart = def.partId?.let { partIdMap[it] }
				?: targetPartId
				?: def.partId?.takeIf { it in existingPartIds }
			val newId = deformerIdMap.getValue(def.id)
			when (def) {
				is WarpDeformerNode ->
					def.copy(id = newId, parentDeformerId = nextParent, partId = nextPart, controlPoints = def.controlPoints.copyOf())
				is RotationDeformerNode ->
					def.copy(id = newId, parentDeformerId = nextParent, partId = nextPart)
			}
		}

		val newMeshes = snapshot.meshes.map { mesh ->
			val resolvedAssetId = resolveReferencedAsset(mesh.assetId)
			val nextParent = mesh.parentDeformerId?.let { deformerIdMap[it] }
				?: targetParentDeformerId
				?: mesh.parentDeformerId?.takeIf { it in existingDeformerIds }
			val nextPart = mesh.partId?.let { partIdMap[it] }
				?: targetPartId
				?: mesh.partId?.takeIf { it in existingPartIds }
			val nextLayerId = mesh.layerId?.let { lid -> layerIdMap[lid] }
			mesh.copy(
				id = meshIdMap.getValue(mesh.id),
				assetId = resolvedAssetId,
				layerId = nextLayerId,
				restPositions = mesh.restPositions.copyOf(),
				assetUvs = mesh.assetUvs.copyOf(),
				indices = mesh.indices.copyOf(),
				parentDeformerId = nextParent,
				partId = nextPart,
				maskedBy = mesh.maskedBy.mapNotNull { m -> meshIdMap[m] ?: m.takeIf { targetScene.mesh(it) != null } },
			)
		}

		// Attach pasted root parts & meshes into their target Part or rootChildren.
		val newPartIdSet = partIdMap.values.toSet()
		val updatedTargetParts = targetScene.parts.map { p ->
			val extra = ArrayList<SceneChildRef>()
			for (np in newParts) if (np.parentPartId == p.id) extra += SceneChildRef.PartRef(np.id)
			for (nm in newMeshes) if (nm.partId == p.id) extra += SceneChildRef.MeshRef(nm.id)
			if (extra.isEmpty()) p else p.copy(children = p.children + extra)
		} + newParts

		val allPartIdsAfter = updatedTargetParts.mapTo(HashSet()) { it.id }
		val nextRootChildren = targetScene.rootChildren +
			newParts.filter { it.parentPartId == null || it.parentPartId !in allPartIdsAfter }
				.map { SceneChildRef.PartRef(it.id) } +
			newMeshes.filter { it.partId == null || (it.partId !in newPartIdSet && it.partId !in existingPartIds) }
				.map { SceneChildRef.MeshRef(it.id) }

		val glueIdMap = LinkedHashMap<String, String>()
		val newGlues = snapshot.glues.mapNotNull { glue ->
			val a = meshIdMap[glue.meshA] ?: return@mapNotNull null
			val b = meshIdMap[glue.meshB] ?: return@mapNotNull null
			val nextId = allocId(listOf("glue"), glue.id, takenGlueIds)
			glueIdMap[glue.id] = nextId
			glue.copy(id = nextId, meshA = a, meshB = b)
		}

		// Remap keyforms (including coordinate parameter IDs through paramIdMap!) and auto-create missing parameters
		// while preserving full [min, max, default, repeat, kind, name] metadata from embeddedParameters.
		val newKeyforms = snapshot.keyforms.mapNotNull { kf ->
			val newTargetId = when (kf.targetKind) {
				SceneKeyformTargetKind.MESH -> meshIdMap[kf.targetId]
				SceneKeyformTargetKind.WARP, SceneKeyformTargetKind.ROTATION -> deformerIdMap[kf.targetId]
				SceneKeyformTargetKind.PART -> partIdMap[kf.targetId]
				SceneKeyformTargetKind.GLUE -> glueIdMap[kf.targetId]
			} ?: return@mapNotNull null
			val remappedCoordinate = LinkedHashMap<String, Float>(kf.coordinate.size)
			for ((pid, value) in kf.coordinate) {
				remappedCoordinate[paramIdMap[pid] ?: pid] = value
			}
			kf.copy(
				targetId = newTargetId,
				coordinate = remappedCoordinate,
				vertexDeltas = kf.vertexDeltas?.copyOf(),
				controlPoints = kf.controlPoints?.copyOf(),
			)
		}

		val explicitNewParams = snapshot.parameters.map { it.copy(id = paramIdMap.getValue(it.id)) }
		val allExistingParams = (targetScene.parameters + explicitNewParams).mapTo(HashSet()) { it.id }
		val autoCreatedParamIds = LinkedHashSet<String>()
		val autoCreatedParams = ArrayList<SceneParameterNode>()
		for (kf in newKeyforms) {
			for ((pid, value) in kf.coordinate) {
				if (pid !in allExistingParams && autoCreatedParamIds.add(pid)) {
					val embedded = snapshot.embeddedParameters[pid]
					autoCreatedParams += if (embedded != null) {
						val minV = minOf(embedded.min, value)
						val maxV = maxOf(embedded.max, value)
						embedded.copy(
							id = pid,
							min = minV,
							max = maxV,
							default = embedded.default.coerceIn(minV, maxV),
						)
					} else {
						val minV = minOf(-1f, value)
						val maxV = maxOf(1f, value)
						SceneParameterNode(pid, pid, minV, maxV, 0f.coerceIn(minV, maxV))
					}
				}
			}
		}

		val newPaths = snapshot.deformPaths.mapNotNull { path ->
			val m = meshIdMap[path.meshId] ?: return@mapNotNull null
			path.copy(id = allocId(listOf("path"), path.id, takenPathIds), meshId = m)
		}

		val newGroups = snapshot.vertexGroups.mapNotNull { grp ->
			val m = meshIdMap[grp.meshId] ?: return@mapNotNull null
			grp.copy(meshId = m, weights = grp.weights.copyOf())
		}

		val (nextAuthoredVirtualBones, extraExtParamIds) = mergeRigExtensionsOnPaste(
			targetScene = targetScene,
			snapshotExtensions = snapshot.rigExtensions,
			partIdMap = partIdMap,
			deformerIdMap = deformerIdMap,
			meshIdMap = meshIdMap,
			paramIdMap = paramIdMap,
			existingDeformerIds = existingDeformerIds,
			existingPartIds = existingPartIds,
			targetPartId = targetPartId,
			takenMeshIds = takenMeshIds,
			allocId = ::allocId,
		)
		for (pid in extraExtParamIds) {
			if (pid !in allExistingParams && autoCreatedParamIds.add(pid)) {
				val embedded = snapshot.embeddedParameters[pid]
				autoCreatedParams += embedded?.copy(id = pid) ?: SceneParameterNode(pid, pid, -1f, 1f, 0f)
			}
		}

		// 5. Append pasted CanvasLayers & References to targetDocument (backed directly by shared AssetIds in pool!).
		val newLayerRecords = snapshot.layers.map { rec ->
			val aid = resolveReferencedAsset(rec.assetId)
			rec.copy(
				id = LayerId(layerIdMap.getValue(rec.id.raw)),
				assetId = aid,
			)
		}
		val newRefs = snapshot.references.map { ref ->
			val aid = resolveReferencedAsset(AssetId(ref.materialId))
			ref.copy(id = refIdMap.getValue(ref.id), materialId = aid.raw)
		}
		val newSceneRefs = newRefs.map { ref ->
			SceneReferenceNode(
				id = ref.id,
				assetId = AssetId(ref.materialId),
				rect = ref.rect,
				opacity = ref.opacity,
				visible = ref.visible,
				rotation = ref.rotation,
				locked = ref.locked,
				under = ref.under,
				pins = ref.pins,
			)
		}

		val addedParams = explicitNewParams + autoCreatedParams
		val nextParamTree = if (targetScene.parameterTree.isEmpty() || addedParams.isEmpty()) {
			targetScene.parameterTree
		} else {
			val inTree = HashSet<String>()
			fun collect(nodes: List<io.github.psd2live.document.scene.SceneParameterTreeNode>) {
				for (n in nodes) when (n) {
					is io.github.psd2live.document.scene.SceneParameterTreeNode.ParamRef -> inTree += n.id
					is io.github.psd2live.document.scene.SceneParameterTreeNode.GroupNode -> collect(n.children)
				}
			}
			collect(targetScene.parameterTree)
			val extras = addedParams.filterNot { it.id in inTree }
				.map { io.github.psd2live.document.scene.SceneParameterTreeNode.ParamRef(it.id) }
			if (extras.isEmpty()) targetScene.parameterTree else targetScene.parameterTree + extras
		}

		val nextScene = targetScene.copy(
			parts = updatedTargetParts,
			deformers = targetScene.deformers + newDeformers,
			meshes = targetScene.meshes + newMeshes,
			rootChildren = nextRootChildren,
			parameters = targetScene.parameters + addedParams,
			parameterTree = nextParamTree,
			keyforms = targetScene.keyforms + newKeyforms,
			glues = targetScene.glues + newGlues,
			deformPaths = targetScene.deformPaths + newPaths,
			vertexGroups = targetScene.vertexGroups + newGroups,
			layers = if (targetScene.layers.isEmpty() && newLayerRecords.isEmpty()) targetScene.layers else targetScene.layers + newLayerRecords,
			references = if (targetScene.references.isEmpty() && newSceneRefs.isEmpty()) targetScene.references else targetScene.references + newSceneRefs,
			authoredVirtualBones = nextAuthoredVirtualBones,
		)

		var nextDoc = targetDocument.withAssets(pool)
		if (newLayerRecords.isNotEmpty()) {
			if (nextDoc.source !is AssetBackedSourceArt) {
				nextDoc = nextDoc.withIngestedAssets()
				pool = nextDoc.assets
			}
			val backed = nextDoc.source as AssetBackedSourceArt
			val appended = backed.withAppendedRecords(newLayerRecords, nextAssets = pool).withNormalizedOrders()
			nextDoc = nextDoc.copy(
				source = appended,
				assets = pool,
				layerVisibility = nextDoc.layerVisibility + newLayerRecords.associate { it.id.raw to it.visible },
			)
		}
		if (newRefs.isNotEmpty()) {
			nextDoc = nextDoc.copy(layout = nextDoc.layout.copy(references = nextDoc.layout.references + newRefs))
		}

		return UnifiedPasteResult(
			document = nextDoc,
			scene = nextScene,
			pastedMeshIds = meshIdMap,
			pastedDeformerIds = deformerIdMap,
			pastedPartIds = partIdMap,
			pastedLayerIds = layerIdMap,
			pastedReferenceIds = refIdMap,
			pastedAssetIds = assetIdMap,
			pastedFolderIds = folderIdMap,
			pastedParameterIds = paramIdMap,
			autoCreatedParameterIds = autoCreatedParamIds,
		)
	}

	private fun extract(
		projectId: String?,
		document: WorkspaceDocument,
		scene: SceneState,
		selections: List<ClipboardSelection>,
		isCut: Boolean,
	): UnifiedClipboardSnapshot {
		val partIds = LinkedHashSet<String>()
		val deformerIds = LinkedHashSet<String>()
		val meshIds = LinkedHashSet<String>()
		val layerIds = LinkedHashSet<String>()
		val refIds = LinkedHashSet<String>()
		val paramIds = LinkedHashSet<String>()
		val folderIds = LinkedHashSet<String>()
		val explicitAssetIds = LinkedHashSet<AssetId>()

		for (sel in selections) {
			when (sel) {
				is ClipboardSelection.Part -> partIds += scene.partSubtreeIds(sel.partId)
				is ClipboardSelection.Deformer -> deformerIds += scene.deformerSubtreeIds(sel.deformerId)
				is ClipboardSelection.Mesh -> if (scene.mesh(sel.meshId) != null) meshIds += sel.meshId
				is ClipboardSelection.CanvasLayer -> layerIds += sel.layerId
				is ClipboardSelection.Reference -> refIds += sel.referenceId
				is ClipboardSelection.Parameter -> paramIds += sel.parameterId
				is ClipboardSelection.AssetFolder -> folderIds += document.assets.subtree(sel.folderId)
				is ClipboardSelection.Asset -> if (document.assets.asset(sel.assetId) != null) explicitAssetIds += sel.assetId
			}
		}

		for (a in document.assets.assets) {
			if (a.folderId in folderIds) explicitAssetIds += a.id
		}

		// When cutting, capture every dependent entity that SceneDeleteMutation.delete will remove so
		// Cut + Paste is 100% lossless across CanvasLayer, Asset, and AssetFolder selections.
		if (isCut) {
			if (explicitAssetIds.isNotEmpty()) {
				val graph = AssetReferenceGraph.build(document, scene = scene)
				for (aid in explicitAssetIds) {
					for (m in scene.meshesUsingAsset(aid)) meshIds += m.id
					layerIds += graph.layersUsing(aid)
					refIds += graph.referencesUsing(aid)
				}
			}
			if (layerIds.isNotEmpty()) {
				for (lid in layerIds) {
					scene.meshes.firstOrNull { it.layerId == lid }?.let { meshIds += it.id }
				}
			}
		}

		// Transitive closure: Parts pull in their deformers & meshes; Deformers pull in descendant deformers & child meshes.
		for (d in scene.deformers) {
			if (d.partId in partIds) deformerIds += scene.deformerSubtreeIds(d.id)
		}
		for (m in scene.meshes) {
			if (m.partId in partIds || m.parentDeformerId in deformerIds) meshIds += m.id
		}

		val parts = scene.parts.filter { it.id in partIds }
		val deformers = scene.deformers.filter { it.id in deformerIds }
		val meshes = scene.meshes.filter { it.id in meshIds }

		// Capture 1:1 CanvasLayer records for all selected/subtree ArtMeshes so Copy/Cut/Paste retains their
		// SceneLayerRecord and AssetReferenceGraph always tracks the pasted mesh's asset accurately.
		for (m in meshes) {
			m.layerId?.let { layerIds += it }
		}

		val backed = document.source as? AssetBackedSourceArt
		val sourceLayersById = document.source.layers.associateBy { it.id.raw }
		val layers = layerIds.mapNotNull { lid ->
			backed?.record(lid)
				?: scene.layer(lid)
				?: sourceLayersById[lid]?.let { srcLayer ->
					val aid = document.assetIdOfLayer(lid)
						?: meshes.firstOrNull { it.layerId == lid }?.assetId
					aid?.let { SceneLayerRecord.of(srcLayer, it) }
				}
		}
		val refsById = LinkedHashMap<String, LayoutReference>()
		for (ref in document.layout.references) {
			if (ref.id in refIds) refsById[ref.id] = ref
		}
		for (ref in scene.references) {
			if (ref.id in refIds && ref.id !in refsById) {
				refsById[ref.id] = LayoutReference(
					materialId = ref.assetId.raw,
					rect = ref.rect,
					opacity = ref.opacity,
					visible = ref.visible,
					id = ref.id,
					rotation = ref.rotation,
					locked = ref.locked,
					under = ref.under,
					pins = ref.pins,
				)
			}
		}
		val refs = refsById.values.toList()
		val params = scene.parameters.filter { it.id in paramIds }
		val folders = document.assets.folders.filter { it.id in folderIds }
		val explicitAssets = document.assets.assets.filter { it.id in explicitAssetIds }

		val glues = scene.glues.filter { it.meshA in meshIds && it.meshB in meshIds }
		val glueIds = glues.mapTo(HashSet()) { it.id }
		val keyforms = scene.keyforms.filter { kf ->
			when (kf.targetKind) {
				SceneKeyformTargetKind.MESH -> kf.targetId in meshIds
				SceneKeyformTargetKind.WARP, SceneKeyformTargetKind.ROTATION -> kf.targetId in deformerIds
				SceneKeyformTargetKind.PART -> kf.targetId in partIds
				SceneKeyformTargetKind.GLUE -> kf.targetId in glueIds
			}
		}
		val paths = scene.deformPaths.filter { it.meshId in meshIds }
		val groups = scene.vertexGroups.filter { it.meshId in meshIds }

		val embedded = LinkedHashMap<AssetId, ImageAsset>()
		fun embed(aid: AssetId) {
			if (aid !in embedded) document.assets.asset(aid)?.let { embedded[aid] = it }
		}
		meshes.forEach { embed(it.assetId) }
		layers.forEach { embed(it.assetId) }
		refs.forEach { embed(AssetId(it.materialId)) }

		val embeddedParameters = LinkedHashMap<String, SceneParameterNode>()
		for (kf in keyforms) {
			for (pid in kf.coordinate.keys) {
				if (pid !in embeddedParameters) {
					scene.parameter(pid)?.let { embeddedParameters[pid] = it }
				}
			}
		}

		val (rigExtensions, extParamIds) = extractRigExtensions(
			scene = scene,
			partIds = partIds,
			deformerIds = deformerIds,
			meshIds = meshIds,
			paramIds = paramIds,
		)
		for (pid in extParamIds) {
			if (pid !in embeddedParameters) {
				scene.parameter(pid)?.let { embeddedParameters[pid] = it }
			}
		}

		return UnifiedClipboardSnapshot(
			sourceProjectId = projectId,
			isCut = isCut,
			selections = selections,
			parts = parts,
			deformers = deformers,
			meshes = meshes,
			layers = layers,
			references = refs,
			parameters = params,
			keyforms = keyforms,
			glues = glues,
			deformPaths = paths,
			vertexGroups = groups,
			folders = folders,
			explicitAssets = explicitAssets,
			embeddedAssets = embedded,
			embeddedParameters = embeddedParameters,
			rigExtensions = rigExtensions,
		)
	}

	private fun extractRigExtensions(
		scene: SceneState,
		partIds: Set<String>,
		deformerIds: Set<String>,
		meshIds: Set<String>,
		paramIds: Set<String>,
	): Pair<List<String>, Set<String>> {
		if (scene.authoredVirtualBones.isEmpty()) return emptyList<String>() to emptySet()
		val extPuppet = SceneStateMapper.decodeRigExtensions(scene.authoredVirtualBones)?.first
			?: return emptyList<String>() to emptySet()
		val extParts = extPuppet.parts.filter { it.id.raw in partIds }
		val extDeformers = extPuppet.deformers.filter { it.id.raw in deformerIds }
		val extDrawables = extPuppet.drawables.filter { it.id.raw in meshIds }
		val extSlices = extPuppet.surfaceSlices.filter { it.meshId.raw in meshIds }
		val referencedParamIds = LinkedHashSet<String>()
		fun recordBlendParams(bindings: List<BlendShapeBinding<*>>) {
			for (b in bindings) referencedParamIds += b.parameterId.raw
		}
		fun recordGridParams(grid: KeyformGrid<*>?) {
			if (grid != null) for (axis in grid.axes) referencedParamIds += axis.parameterId.raw
		}
		fun recordChannelParams(channels: ChannelGrids) {
			for (g in channels.gridsByChannel.values) recordGridParams(g)
		}
		for (p in extParts) recordBlendParams(p.blendShapes)
		for (d in extDeformers) when (d) {
			is Deformer.Warp -> recordBlendParams(d.blendShapes)
			is Deformer.Rotation -> recordBlendParams(d.blendShapes)
		}
		for (m in extDrawables) {
			recordBlendParams(m.blendShapes)
			for (inf in m.influences) {
				recordGridParams(inf.localOffsets)
				recordBlendParams(inf.localShapes)
				for (ch in inf.intensityChannels) recordGridParams(ch)
				for (mod in inf.intensityModulators) {
					recordGridParams(mod.track)
					recordBlendParams(mod.shapes)
				}
			}
		}
		for (s in extSlices) {
			recordChannelParams(s.channelGrids)
			recordBlendParams(s.blendShapes)
		}
		val extParams = extPuppet.parameters.filter { it.id.raw in paramIds || it.id.raw in referencedParamIds }
		if (extParts.isEmpty() && extDeformers.isEmpty() && extDrawables.isEmpty() &&
			extSlices.isEmpty() && extParams.none { it.keys != null }
		) {
			return emptyList<String>() to referencedParamIds
		}
		val minimal = PuppetModel(
			parameters = extParams,
			parts = extParts,
			deformers = extDeformers,
			drawables = extDrawables,
			rootChildren = emptyList(),
			rootPartId = null,
			surfaceSlices = extSlices,
			canvasWidth = extPuppet.canvasWidth,
			canvasHeight = extPuppet.canvasHeight,
			worldOriginX = extPuppet.worldOriginX,
			worldOriginY = extPuppet.worldOriginY,
			pixelsPerUnit = extPuppet.pixelsPerUnit,
		)
		return SceneStateMapper.encodeRigExtensions(minimal, emptyList()) to referencedParamIds
	}

	private fun mergeRigExtensionsOnPaste(
		targetScene: SceneState,
		snapshotExtensions: List<String>,
		partIdMap: Map<String, String>,
		deformerIdMap: Map<String, String>,
		meshIdMap: Map<String, String>,
		paramIdMap: Map<String, String>,
		existingDeformerIds: Set<String>,
		existingPartIds: Set<String>,
		targetPartId: String?,
		takenMeshIds: Set<String>,
		allocId: (List<String>, String, MutableSet<String>) -> String,
	): Pair<List<String>, Set<String>> {
		if (snapshotExtensions.isEmpty()) return targetScene.authoredVirtualBones to emptySet()
		val srcExt = SceneStateMapper.decodeRigExtensions(snapshotExtensions)?.first
			?: return targetScene.authoredVirtualBones to emptySet()
		val targetPair = SceneStateMapper.decodeRigExtensions(targetScene.authoredVirtualBones)
		val targetExt = targetPair?.first
		val targetVirtualBones = targetPair?.second.orEmpty()
		val referencedParamIds = LinkedHashSet<String>()

		fun remapParamId(pid: ParameterId): ParameterId {
			val mapped = paramIdMap[pid.raw] ?: pid.raw
			referencedParamIds += mapped
			return ParameterId(mapped)
		}
		fun <T : Any> remapBlends(list: List<BlendShapeBinding<T>>): List<BlendShapeBinding<T>> =
			list.map { it.copy(parameterId = remapParamId(it.parameterId)) }
		fun <TForm> remapGrid(grid: KeyformGrid<TForm>?): KeyformGrid<TForm>? = grid?.let { g ->
			KeyformGrid(g.axes.map { KeyformAxis(remapParamId(it.parameterId), it.keys) }, g.cells)
		}
		fun remapChannels(channels: ChannelGrids): ChannelGrids =
			if (channels.isEmpty) channels
			else ChannelGrids(channels.gridsByChannel.mapValues { (_, g) -> requireNotNull(remapGrid(g)) })
		fun remapInfluence(inf: DeformInfluence): DeformInfluence {
			val nextSource = when (val s = inf.source) {
				is InfluenceSource.Bone -> s
				is InfluenceSource.DeformerChain -> InfluenceSource.DeformerChain(
					s.deformerId?.raw?.let { old ->
						deformerIdMap[old] ?: old.takeIf { it in existingDeformerIds }
					}?.let(::DeformerId),
				)
			}
			return inf.copy(
				source = nextSource,
				intensityChannels = inf.intensityChannels.mapNotNull(::remapGrid),
				intensityModulators = inf.intensityModulators.map { mod ->
					mod.copy(track = remapGrid(mod.track), shapes = remapBlends(mod.shapes))
				},
				localOffsets = remapGrid(inf.localOffsets),
				localShapes = remapBlends(inf.localShapes),
			)
		}

		val remappedParts = srcExt.parts.mapNotNull { part ->
			val newId = partIdMap[part.id.raw] ?: return@mapNotNull null
			part.copy(id = PartId(newId), blendShapes = remapBlends(part.blendShapes))
		}
		val remappedDeformers = srcExt.deformers.mapNotNull { def ->
			val newId = deformerIdMap[def.id.raw] ?: return@mapNotNull null
			val nextParent = def.parent?.raw?.let { deformerIdMap[it] ?: it.takeIf { id -> id in existingDeformerIds } }?.let(::DeformerId)
			val nextPart = def.partId?.raw?.let { partIdMap[it] ?: targetPartId ?: it.takeIf { id -> id in existingPartIds } }?.let(::PartId)
			when (def) {
				is Deformer.Warp -> def.copy(
					id = DeformerId(newId),
					parent = nextParent,
					partId = nextPart,
					blendShapes = remapBlends(def.blendShapes),
				)
				is Deformer.Rotation -> def.copy(
					id = DeformerId(newId),
					parent = nextParent,
					partId = nextPart,
					blendShapes = remapBlends(def.blendShapes),
				)
			}
		}
		val remappedDrawables = srcExt.drawables.mapNotNull { d ->
			val newId = meshIdMap[d.id.raw] ?: return@mapNotNull null
			val nextParent = d.parentDeformerId?.raw?.let { deformerIdMap[it] ?: it.takeIf { id -> id in existingDeformerIds } }?.let(::DeformerId)
			val nextTex = d.textureSourceId?.raw?.let { meshIdMap[it] ?: it.takeIf { id -> targetScene.mesh(id) != null } }?.let(::DrawableId)
			d.copy(
				id = DrawableId(newId),
				parentDeformerId = nextParent,
				blendShapes = remapBlends(d.blendShapes),
				influences = d.influences.map(::remapInfluence),
				textureSourceId = nextTex,
			)
		}
		val takenSliceIds = HashSet<String>(takenMeshIds).apply {
			targetExt?.surfaceSlices?.mapTo(this) { it.id.raw }
		}
		val remappedSlices = srcExt.surfaceSlices.mapNotNull { s ->
			val hostMeshId = meshIdMap[s.meshId.raw] ?: return@mapNotNull null
			val newSliceId = allocId(listOf("slice", "mesh"), s.id.raw, takenSliceIds)
			val nextPart = s.partId?.raw?.let { partIdMap[it] ?: targetPartId ?: it.takeIf { id -> id in existingPartIds } }?.let(::PartId)
			val nextMasks = s.maskedBy.mapNotNull { m ->
				(meshIdMap[m.raw] ?: m.raw.takeIf { targetScene.mesh(it) != null })?.let(::DrawableId)
			}
			val nextTex = s.textureSourceId?.raw?.let { meshIdMap[it] ?: it.takeIf { id -> targetScene.mesh(id) != null } }?.let(::DrawableId)
			SurfaceSlice(
				id = DrawableId(newSliceId),
				name = s.name,
				meshId = DrawableId(hostMeshId),
				indices = s.indices.copyOf(),
				uvs = s.uvs?.copyOf(),
				partId = nextPart,
				blendMode = s.blendMode,
				alphaBlendMode = s.alphaBlendMode,
				maskedBy = nextMasks,
				invertMask = s.invertMask,
				channelGrids = remapChannels(s.channelGrids),
				drawOrder = s.drawOrder,
				opacity = s.opacity,
				multiplyColor = s.multiplyColor,
				screenColor = s.screenColor,
				culling = s.culling,
				isVisible = s.isVisible,
				isSelectable = s.isSelectable,
				textureSourceId = nextTex,
				texturePage = s.texturePage,
				atlasTileId = s.atlasTileId,
				blendShapes = remapBlends(s.blendShapes),
				userData = s.userData,
			)
		}
		val remappedParams = srcExt.parameters.mapNotNull { p ->
			val newId = paramIdMap[p.id.raw] ?: p.id.raw
			if (p.keys == null && newId !in referencedParamIds) null
			else p.copy(id = ParameterId(newId))
		}

		if (remappedParts.isEmpty() && remappedDeformers.isEmpty() && remappedDrawables.isEmpty() &&
			remappedSlices.isEmpty() && remappedParams.none { it.keys != null }
		) {
			return targetScene.authoredVirtualBones to referencedParamIds
		}

		val existingParamsById = LinkedHashMap<ParameterId, io.github.psd2live.rig.model.Parameter>()
		targetExt?.parameters?.forEach { existingParamsById[it.id] = it }
		for (p in remappedParams) {
			val prev = existingParamsById[p.id]
			if (prev == null || (prev.keys == null && p.keys != null)) {
				existingParamsById[p.id] = p
			}
		}
		val mergedParts = LinkedHashMap<PartId, io.github.psd2live.rig.model.Part>().apply {
			targetExt?.parts?.forEach { put(it.id, it) }
			remappedParts.forEach { put(it.id, it) }
		}.values.toList()
		val mergedDeformers = LinkedHashMap<DeformerId, Deformer>().apply {
			targetExt?.deformers?.forEach { put(it.id, it) }
			remappedDeformers.forEach { put(it.id, it) }
		}.values.toList()
		val mergedDrawables = LinkedHashMap<DrawableId, io.github.psd2live.rig.model.Drawable>().apply {
			targetExt?.drawables?.forEach { put(it.id, it) }
			remappedDrawables.forEach { put(it.id, it) }
		}.values.toList()
		val mergedSlices = LinkedHashMap<DrawableId, SurfaceSlice>().apply {
			targetExt?.surfaceSlices?.forEach { put(it.id, it) }
			remappedSlices.forEach { put(it.id, it) }
		}.values.toList()

		val mergedPuppet = PuppetModel(
			parameters = existingParamsById.values.toList(),
			parts = mergedParts,
			deformers = mergedDeformers,
			drawables = mergedDrawables,
			rootChildren = emptyList(),
			rootPartId = null,
			bones = targetExt?.bones.orEmpty(),
			surfaceSlices = mergedSlices,
			canvasWidth = targetExt?.canvasWidth ?: targetScene.canvasWidth.toFloat(),
			canvasHeight = targetExt?.canvasHeight ?: targetScene.canvasHeight.toFloat(),
			worldOriginX = targetExt?.worldOriginX ?: (targetScene.worldOriginX ?: (targetScene.canvasWidth * 0.5f)),
			worldOriginY = targetExt?.worldOriginY ?: (targetScene.worldOriginY ?: (-targetScene.canvasHeight * 0.5f)),
			pixelsPerUnit = targetExt?.pixelsPerUnit ?: targetScene.pixelsPerUnit,
			rendersFromSourceLayers = targetExt?.rendersFromSourceLayers ?: false,
			landmarks = targetExt?.landmarks,
		)
		return SceneStateMapper.encodeRigExtensions(mergedPuppet, targetVirtualBones) to referencedParamIds
	}
}
