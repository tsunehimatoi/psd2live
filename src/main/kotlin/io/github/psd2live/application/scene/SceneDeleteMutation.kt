package io.github.psd2live.application.scene

import io.github.psd2live.application.asset.AssetReferenceGraph
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.scene.DeformerNode
import io.github.psd2live.document.scene.RotationDeformerNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.WarpDeformerNode
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.eval.rotationXform
import io.github.psd2live.rig.eval.warpApply
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.flagAt
import io.github.psd2live.rig.model.rotationFormAt
import io.github.psd2live.rig.model.warpControlPointsAt
import kotlinx.serialization.json.JsonObject

/** Explicit strategy when deleting a Warp or Rotation deformer that has child deformers or ArtMeshes. */
enum class DeformerDeleteMode {
	/** Remove only the deformer shell and safely reparent its direct children to its parent deformer while preserving world pose. */
	REPARENT_CHILDREN,

	/** Recursively true-delete the deformer, all descendant deformers, and all child ArtMeshes. */
	DELETE_SUBTREE,
}

/** Explicit strategy when deleting a Part folder in the hierarchy. */
enum class PartDeleteMode {
	/** Dissolve the Part group and lift its direct children to the parent Part (or root). */
	UNGROUP_KEEP_CHILDREN,

	/** Recursively true-delete the Part, all child Parts, and all contained deformers & ArtMeshes. */
	DELETE_SUBTREE,
}

/** Target descriptor for unified true deletion across all 8 object types. */
sealed interface SceneDeleteTarget {
	data class Mesh(val meshId: String, val deleteOrphanAsset: Boolean = false) : SceneDeleteTarget
	data class Deformer(val deformerId: String, val mode: DeformerDeleteMode = DeformerDeleteMode.REPARENT_CHILDREN) : SceneDeleteTarget
	data class Part(val partId: String, val mode: PartDeleteMode = PartDeleteMode.UNGROUP_KEEP_CHILDREN) : SceneDeleteTarget
	data class CanvasLayer(val layerId: String, val deleteOrphanAsset: Boolean = false) : SceneDeleteTarget
	data class Reference(val referenceId: String) : SceneDeleteTarget
	data class Asset(val assetId: AssetId, val cascade: Boolean = false) : SceneDeleteTarget
	data class AssetFolder(val folderId: String, val cascade: Boolean = false) : SceneDeleteTarget
	data class Parameter(val parameterId: String) : SceneDeleteTarget
}

/** Result of an immediate-mode true deletion, reporting every entity removed with zero soft-delete ghosts. */
data class SceneDeleteResult(
	val document: WorkspaceDocument,
	val scene: SceneState,
	val deletedMeshIds: Set<String> = emptySet(),
	val deletedDeformerIds: Set<String> = emptySet(),
	val deletedPartIds: Set<String> = emptySet(),
	val removedLayerIds: Set<String> = emptySet(),
	val deletedReferenceIds: Set<String> = emptySet(),
	val deletedAssetIds: Set<AssetId> = emptySet(),
	val removedParameterIds: Set<String> = emptySet(),
)

/**
 * Unified Immediate-Mode true deletion across all 8 object types:
 * ArtMesh, Warp/Rotation Deformer (`REPARENT_CHILDREN` with world-pose preservation vs `DELETE_SUBTREE`),
 * Part (`UNGROUP_KEEP_CHILDREN` vs `DELETE_SUBTREE`), CanvasLayer, Reference, ImageAsset / AssetFolder
 * (ref-checked or atomic `cascade`), and Parameter (#117 rest-geometry preservation).
 *
 * Enforces:
 * - Zero soft-delete ghosts.
 * - Deleting an original layer NEVER deletes copied ArtMeshes that merely share its `assetId`.
 * - Deleting an ArtMesh cleans up all dangling masks, glues, deform paths, vertex groups, keyforms, hitAreas,
 *   `drawOrderOverrides`, and 1:1 unshared layer.
 * - Deleting an asset either enforces [AssetReferenceGraph] ref-checks or cascades atomically to every reference.
 */
internal object SceneDeleteMutation {
	fun delete(
		document: WorkspaceDocument,
		scene: SceneState,
		targets: List<SceneDeleteTarget>,
	): SceneDeleteResult {
		var curDoc = document
		var curScene = scene
		val deletedMeshes = LinkedHashSet<String>()
		val deletedDeformers = LinkedHashSet<String>()
		val deletedParts = LinkedHashSet<String>()
		val deletedLayers = LinkedHashSet<String>()
		val deletedRefs = LinkedHashSet<String>()
		val deletedAssets = LinkedHashSet<AssetId>()
		val deletedParams = LinkedHashSet<String>()

		for (target in targets) {
			when (target) {
				is SceneDeleteTarget.Mesh -> {
					val mesh = curScene.mesh(target.meshId) ?: continue
					curScene = curScene.removeMeshes(setOf(mesh.id))
					deletedMeshes += mesh.id
					val layerId = mesh.layerId
					// Only delete the 1:1 source layer if NO other surviving mesh still owns that exact layerId.
					val removedLayerSet = LinkedHashSet<String>()
					if (layerId != null && curScene.meshes.none { it.layerId == layerId }) {
						val removed = removeCanvasLayers(curDoc, setOf(layerId))
						curDoc = removed.first
						removedLayerSet += removed.second
						deletedLayers += removed.second
						if (curScene.layers.isNotEmpty()) {
							curScene = curScene.copy(layers = curScene.layers.filterNot { it.id.raw == layerId })
						}
					}
					curDoc = pruneDeletedMeshesFromDocument(curDoc, setOf(mesh.id), removedLayerSet)
					if (target.deleteOrphanAsset && isAssetUnused(curDoc, curScene, mesh.assetId)) {
						curDoc = removeAssetsDirectly(curDoc, setOf(mesh.assetId))
						deletedAssets += mesh.assetId
					}
				}

				is SceneDeleteTarget.Deformer -> {
					val deformer = curScene.deformer(target.deformerId) ?: continue
					when (target.mode) {
						DeformerDeleteMode.REPARENT_CHILDREN -> {
							curScene = reparentChildrenAndDeleteDeformer(curScene, deformer)
							deletedDeformers += deformer.id
						}

						DeformerDeleteMode.DELETE_SUBTREE -> {
							val subDeformers = curScene.deformerSubtreeIds(deformer.id)
							val subMeshes = curScene.meshes.filter { it.parentDeformerId in subDeformers }.mapTo(LinkedHashSet()) { it.id }
							val candidateLayers = curScene.meshes.filter { it.id in subMeshes }.mapNotNullTo(LinkedHashSet()) { it.layerId }
							curScene = curScene.removeMeshes(subMeshes).let { s ->
								s.copy(
									deformers = s.deformers.filterNot { it.id in subDeformers },
									keyforms = s.keyforms.filterNot {
										(it.targetKind == SceneKeyformTargetKind.WARP || it.targetKind == SceneKeyformTargetKind.ROTATION) &&
											it.targetId in subDeformers
									},
								)
							}
							deletedDeformers += subDeformers
							deletedMeshes += subMeshes
							val orphanLayers = candidateLayers.filterTo(LinkedHashSet()) { lid -> curScene.meshes.none { it.layerId == lid } }
							val removedLayerSet = LinkedHashSet<String>()
							if (orphanLayers.isNotEmpty()) {
								val removed = removeCanvasLayers(curDoc, orphanLayers)
								curDoc = removed.first
								removedLayerSet += removed.second
								deletedLayers += removed.second
								if (curScene.layers.isNotEmpty()) {
									curScene = curScene.copy(layers = curScene.layers.filterNot { it.id.raw in orphanLayers })
								}
							}
							curDoc = pruneDeletedMeshesFromDocument(curDoc, subMeshes, removedLayerSet)
						}
					}
				}

				is SceneDeleteTarget.Part -> {
					val part = curScene.part(target.partId) ?: continue
					when (target.mode) {
						PartDeleteMode.UNGROUP_KEEP_CHILDREN -> {
							val parentPartId = part.parentPartId
							val lifted = part.children
							fun replacePartRef(children: List<SceneChildRef>): List<SceneChildRef> = buildList {
								for (c in children) {
									if (c is SceneChildRef.PartRef && c.id == part.id) addAll(lifted)
									else add(c)
								}
							}
							val nextParts = curScene.parts.filterNot { it.id == part.id }.map { p ->
								val nextParent = if (p.parentPartId == part.id) parentPartId else p.parentPartId
								val nextChildren = if (p.id == parentPartId) replacePartRef(p.children) else p.children
								p.copy(parentPartId = nextParent, children = nextChildren)
							}
							val nextRoot = if (parentPartId == null) replacePartRef(curScene.rootChildren) else curScene.rootChildren
							val nextDeformers = curScene.deformers.map { d ->
								if (d.partId == part.id) d.withPart(parentPartId) else d
							}
							val nextMeshes = curScene.meshes.map { m ->
								if (m.partId == part.id) m.copy(partId = parentPartId) else m
							}
							val nextKeyforms = curScene.keyforms.filterNot {
								it.targetKind == SceneKeyformTargetKind.PART && it.targetId == part.id
							}
							curScene = curScene.copy(
								parts = nextParts,
								rootChildren = nextRoot,
								deformers = nextDeformers,
								meshes = nextMeshes,
								keyforms = nextKeyforms,
							)
							deletedParts += part.id
						}

						PartDeleteMode.DELETE_SUBTREE -> {
							val subParts = curScene.partSubtreeIds(part.id)
							val subDeformerRoots = curScene.deformers.filter { it.partId in subParts }.map { it.id }
							val subDeformers = LinkedHashSet<String>()
							for (d in subDeformerRoots) subDeformers += curScene.deformerSubtreeIds(d)
							val subMeshes = curScene.meshes.filter { it.partId in subParts || it.parentDeformerId in subDeformers }
								.mapTo(LinkedHashSet()) { it.id }
							val candidateLayers = curScene.meshes.filter { it.id in subMeshes }.mapNotNullTo(LinkedHashSet()) { it.layerId }
							curScene = curScene.removeMeshes(subMeshes).let { s ->
								s.copy(
									parts = s.parts.filterNot { it.id in subParts }.map { p ->
										p.copy(children = p.children.filterNot { it is SceneChildRef.PartRef && it.id in subParts })
									},
									rootChildren = s.rootChildren.filterNot { it is SceneChildRef.PartRef && it.id in subParts },
									deformers = s.deformers.filterNot { it.id in subDeformers },
									keyforms = s.keyforms.filterNot {
										(it.targetKind == SceneKeyformTargetKind.PART && it.targetId in subParts) ||
											((it.targetKind == SceneKeyformTargetKind.WARP || it.targetKind == SceneKeyformTargetKind.ROTATION) &&
												it.targetId in subDeformers)
									},
								)
							}
							deletedParts += subParts
							deletedDeformers += subDeformers
							deletedMeshes += subMeshes
							val orphanLayers = candidateLayers.filterTo(LinkedHashSet()) { lid -> curScene.meshes.none { it.layerId == lid } }
							val removedLayerSet = LinkedHashSet<String>()
							if (orphanLayers.isNotEmpty()) {
								val removed = removeCanvasLayers(curDoc, orphanLayers)
								curDoc = removed.first
								removedLayerSet += removed.second
								deletedLayers += removed.second
								if (curScene.layers.isNotEmpty()) {
									curScene = curScene.copy(layers = curScene.layers.filterNot { it.id.raw in orphanLayers })
								}
							}
							curDoc = pruneDeletedMeshesFromDocument(curDoc, subMeshes, removedLayerSet)
						}
					}
				}

				is SceneDeleteTarget.CanvasLayer -> {
					val assetId = curDoc.assetIdOfLayer(target.layerId)
						?: curScene.layer(target.layerId)?.assetId
					// Remove ONLY the primary mesh owned by this exact layerId; NEVER delete pasted copies!
					// If any legacy secondary mesh shares the same layerId, detach its layerId rather than deleting it.
					val matchingMeshes = curScene.meshes.filter { it.layerId == target.layerId }
					val ownedMeshes = matchingMeshes.firstOrNull()?.let { linkedSetOf(it.id) } ?: LinkedHashSet()
					val detachedCopyIds = matchingMeshes.drop(1).mapTo(HashSet()) { it.id }
					if (ownedMeshes.isNotEmpty()) {
						curScene = curScene.removeMeshes(ownedMeshes)
						deletedMeshes += ownedMeshes
					}
					if (detachedCopyIds.isNotEmpty()) {
						curScene = curScene.copy(
							meshes = curScene.meshes.map { m -> if (m.id in detachedCopyIds) m.copy(layerId = null) else m },
						)
					}
					val removed = removeCanvasLayers(curDoc, setOf(target.layerId))
					curDoc = removed.first
					deletedLayers += removed.second
					if (curScene.layers.isNotEmpty()) {
						curScene = curScene.copy(layers = curScene.layers.filterNot { it.id.raw == target.layerId })
					}
					curDoc = pruneDeletedMeshesFromDocument(curDoc, ownedMeshes, removed.second)
					if (target.deleteOrphanAsset && assetId != null && isAssetUnused(curDoc, curScene, assetId)) {
						curDoc = removeAssetsDirectly(curDoc, setOf(assetId))
						deletedAssets += assetId
					}
				}

				is SceneDeleteTarget.Reference -> {
					val hadDocRef = curDoc.layout.references.any { it.id == target.referenceId }
					val hadSceneRef = curScene.references.any { it.id == target.referenceId }
					if (hadDocRef) {
						curDoc = curDoc.copy(
							layout = curDoc.layout.copy(
								references = curDoc.layout.references.filterNot { it.id == target.referenceId },
							),
						)
					}
					if (hadSceneRef) {
						curScene = curScene.copy(references = curScene.references.filterNot { it.id == target.referenceId })
					}
					if (hadDocRef || hadSceneRef) deletedRefs += target.referenceId
				}

				is SceneDeleteTarget.Asset -> {
					val asset = curDoc.assets.asset(target.assetId) ?: continue
					require(!asset.isReadOnly) { "Generated asset ${asset.id.raw} is read-only" }
					val result = deleteAssetsAndFolders(
						document = curDoc,
						scene = curScene,
						assetIds = setOf(target.assetId),
						folderIds = emptySet(),
						cascade = target.cascade,
						label = "Asset ${target.assetId.raw}",
					)
					curDoc = result.document
					curScene = result.scene
					deletedMeshes += result.deletedMeshIds
					deletedLayers += result.removedLayerIds
					deletedRefs += result.deletedReferenceIds
					deletedAssets += result.deletedAssetIds
				}

				is SceneDeleteTarget.AssetFolder -> {
					val folder = curDoc.assets.folder(target.folderId) ?: continue
					require(!folder.systemReadOnly) { "Generated folder ${folder.id} is read-only" }
					val subFolders = curDoc.assets.subtree(folder.id)
					val subAssets = curDoc.assets.assets.filter { it.folderId in subFolders }.mapTo(LinkedHashSet()) { it.id }
					for (aid in subAssets) {
						val a = curDoc.assets.asset(aid)
						require(a == null || !a.isReadOnly) { "Generated asset ${aid.raw} is read-only" }
					}
					val result = deleteAssetsAndFolders(
						document = curDoc,
						scene = curScene,
						assetIds = subAssets,
						folderIds = subFolders,
						cascade = target.cascade,
						label = "Folder ${folder.id}",
					)
					curDoc = result.document
					curScene = result.scene
					deletedMeshes += result.deletedMeshIds
					deletedLayers += result.removedLayerIds
					deletedRefs += result.deletedReferenceIds
					deletedAssets += result.deletedAssetIds
				}

				is SceneDeleteTarget.Parameter -> {
					if (curScene.parameter(target.parameterId) == null) continue
					curScene = deleteParameterPreservingGeometryAndChannels(curScene, target.parameterId)
					val nextLayout = if (curDoc.layout.referencePins.isEmpty()) curDoc.layout else {
						val keptPins = curDoc.layout.referencePins.mapValues { (_, pins) ->
							pins.mapNotNull { pin -> (pin - target.parameterId).takeIf { it.isNotEmpty() } }
						}.filterValues { it.isNotEmpty() }
						if (keptPins == curDoc.layout.referencePins) curDoc.layout
						else curDoc.layout.copy(referencePins = keptPins)
					}
					val nextRig = curDoc.rigEdits.let { rig ->
						val nextExpr = rig.expressions?.map { ex ->
							val kept = ex.entries.filterNot { it.parameterId == target.parameterId }
							if (kept.size == ex.entries.size) ex else ex.copy(entries = kept)
						}
						val nextClips = MotionClips.withoutParameter(rig.motionClips, target.parameterId)
						val nextPhys = rig.physicsEdits.map { ph ->
							val keptIn = ph.inputs.filterNot { it.parameter == target.parameterId }
							val keptOut = ph.outputs.filterNot { it.parameter == target.parameterId }
							if (keptIn.size == ph.inputs.size && keptOut.size == ph.outputs.size) ph
							else ph.copy(inputs = keptIn, outputs = keptOut)
						}.filterNot { it.outputs.isEmpty() }
						rig.copy(expressions = nextExpr, motionClips = nextClips, physicsEdits = nextPhys)
					}
					curDoc = if (nextLayout === curDoc.layout && nextRig == curDoc.rigEdits) curDoc
					else curDoc.copy(layout = nextLayout, rigEdits = nextRig)
					deletedParams += target.parameterId
				}
			}
		}

		return SceneDeleteResult(
			document = curDoc,
			scene = curScene,
			deletedMeshIds = deletedMeshes,
			deletedDeformerIds = deletedDeformers,
			deletedPartIds = deletedParts,
			removedLayerIds = deletedLayers,
			deletedReferenceIds = deletedRefs,
			deletedAssetIds = deletedAssets,
			removedParameterIds = deletedParams,
		)
	}

	/**
	 * Deletes [parameterId] from [scene] while preserving the #117 invariants via [withParameterDeleted]:
	 * - Interpolates multi-axis grids at `param.default` (instead of picking nearest key).
	 * - Retains 0-axis constant geometry/transforms on Warp, Rotation, and non-zero ArtMesh.
	 * - Lifts collapsed channel values (`opacity`, `drawOrder`, `multiplyColor`, `screenColor`, `flipX`, `flipY`, `glueIntensity`)
	 *   onto static node fields and `rigir_ext:`.
	 * - Remaps `bezierControlsByKey` on Warp deformers and strips blend-shape bindings on [parameterId].
	 */
	private fun deleteParameterPreservingGeometryAndChannels(scene: SceneState, parameterId: String): SceneState {
		val puppet = SceneStateMapper.toPuppetModel(scene)
		val collapsed = puppet.withParameterDeleted(ParameterId(parameterId))
		val defaultByParamId = collapsed.parameters.associate { it.id to it.default }
		val deformersById = collapsed.deformers.associateBy { it.id.raw }
		val drawablesById = collapsed.drawables.associateBy { it.id.raw }
		val gluesById = collapsed.glues.associateBy { it.id }
		val nextKeyforms = ArrayList<SceneKeyformEntry>()

		for (part in collapsed.parts) {
			SceneStateMapper.appendChannelKeyforms(nextKeyforms, SceneKeyformTargetKind.PART, part.id.raw, part.channelGrids)
		}

		val nextDeformers = scene.deformers.map { node ->
			val updated = deformersById[node.id]
			when (node) {
				is WarpDeformerNode -> {
					val w = updated as? Deformer.Warp ?: return@map node
					val restPoints = w.geometryGrid?.let { SceneStateMapper.restCellOf(it, defaultByParamId) }?.form?.controlPoints
						?: node.controlPoints
					w.geometryGrid?.let { grid ->
						if (grid.axes.isNotEmpty()) {
							for (cell in grid.cells) {
								val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
								nextKeyforms += SceneKeyformEntry(
									targetKind = SceneKeyformTargetKind.WARP,
									targetId = node.id,
									coordinate = coord,
									controlPoints = cell.form.controlPoints.copyOf(),
								)
							}
						}
					}
					SceneStateMapper.appendChannelKeyforms(nextKeyforms, SceneKeyformTargetKind.WARP, node.id, w.channelGrids)
					node.copy(
						controlPoints = restPoints.copyOf(),
						opacity = w.opacity,
						bezierControlsByKey = w.bezierControlsByKey,
					)
				}

				is RotationDeformerNode -> {
					val r = updated as? Deformer.Rotation ?: return@map node
					val rest = r.geometryGrid?.let { SceneStateMapper.restCellOf(it, defaultByParamId) }?.form
					r.geometryGrid?.let { grid ->
						if (grid.axes.isNotEmpty()) {
							for (cell in grid.cells) {
								val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
								nextKeyforms += SceneKeyformEntry(
									targetKind = SceneKeyformTargetKind.ROTATION,
									targetId = node.id,
									coordinate = coord,
									originX = cell.form.originX,
									originY = cell.form.originY,
									angle = cell.form.angle,
									scale = cell.form.scale,
								)
							}
						}
					}
					SceneStateMapper.appendChannelKeyforms(nextKeyforms, SceneKeyformTargetKind.ROTATION, node.id, r.channelGrids)
					node.copy(
						originX = rest?.originX ?: node.originX,
						originY = rest?.originY ?: node.originY,
						angle = rest?.angle ?: node.angle,
						scale = rest?.scale ?: node.scale,
						opacity = r.opacity,
						flipX = r.flipX,
						flipY = r.flipY,
					)
				}
			}
		}

		val nextMeshes = scene.meshes.map { mesh ->
			val d = drawablesById[mesh.id] ?: return@map mesh
			d.geometryGrid?.let { grid ->
				for (cell in grid.cells) {
					val coord = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()
					nextKeyforms += SceneKeyformEntry(
						targetKind = SceneKeyformTargetKind.MESH,
						targetId = mesh.id,
						coordinate = coord,
						vertexDeltas = cell.form.positionDeltas.copyOf(),
					)
				}
			}
			SceneStateMapper.appendChannelKeyforms(nextKeyforms, SceneKeyformTargetKind.MESH, mesh.id, d.channelGrids)
			mesh.copy(drawOrder = d.drawOrder, opacity = d.opacity)
		}

		val nextGlues = scene.glues.map { glue ->
			val g = gluesById[glue.id] ?: return@map glue
			SceneStateMapper.appendChannelKeyforms(nextKeyforms, SceneKeyformTargetKind.GLUE, glue.id, g.channelGrids)
			glue.copy(intensity = g.intensity)
		}

		val existingVirtualBones = SceneStateMapper.decodeRigExtensions(scene.authoredVirtualBones)?.second.orEmpty()
		val nextAuthoredVirtualBones = SceneStateMapper.encodeRigExtensions(collapsed, existingVirtualBones)

		return scene.copy(
			parameters = scene.parameters.filterNot { it.id == parameterId },
			deformers = nextDeformers,
			meshes = nextMeshes,
			glues = nextGlues,
			keyforms = nextKeyforms,
			parameterTree = pruneParameterTree(scene.parameterTree, parameterId),
			parameterLinks = scene.parameterLinks.filterNot {
				it.horizontal == parameterId || it.vertical == parameterId
			},
			authoredParameterRoles = scene.authoredParameterRoles.mapNotNull { role ->
				val kept = role.parameters.filterNot { it == parameterId }
				if (kept.size == role.parameters.size) role
				else if (kept.isEmpty()) null
				else role.copy(parameters = kept)
			},
			authoredRestPose = scene.authoredRestPose - parameterId,
			authoredVirtualBones = nextAuthoredVirtualBones,
			motions = MotionClips.withoutParameter(scene.motions, parameterId),
			physics = scene.physics.filterNot { ph ->
				ph.inputs.any { it.parameter == parameterId } &&
					ph.inputs.all { it.parameter == parameterId }
			}.map { ph ->
				val keptIn = ph.inputs.filterNot { it.parameter == parameterId }
				val keptOut = ph.outputs.filterNot { it.parameter == parameterId }
				if (keptIn.size == ph.inputs.size && keptOut.size == ph.outputs.size) ph
				else ph.copy(inputs = keptIn, outputs = keptOut)
			},
		)
	}

	private fun interface LocalPointMap {
		fun map(x: Float, y: Float, out: FloatArray)
	}

	/**
	 * Shell-deletes [deformer] and reparents all direct child deformers and ArtMeshes to `deformer.parentDeformerId`,
	 * transforming child control points, rotation pivots, mesh rest positions, and keyform deltas through [deformer]'s
	 * rest transform (matching `DeformerCascade` / `StructureEditor.withDeformerDeleted`) so every child preserves
	 * its exact runtime world pose while leaving pure channel-only keyforms untouched.
	 */
	private fun reparentChildrenAndDeleteDeformer(scene: SceneState, deformer: DeformerNode): SceneState {
		val grandParent = deformer.parentDeformerId
		val hasParentKeyforms = scene.keyforms.any {
			(it.targetKind == SceneKeyformTargetKind.WARP || it.targetKind == SceneKeyformTargetKind.ROTATION) &&
				it.targetId == deformer.id
		}
		val sampledParent: Deformer? = if (!hasParentKeyforms) null else {
			SceneStateMapper.toPuppetModel(scene).deformers.firstOrNull { it.id.raw == deformer.id }
		}
		val defaults = scene.parameters.associate { ParameterId(it.id) to it.default }
		val defaultValue: (ParameterId) -> Float = { defaults[it] ?: 0f }

		val deletedRotation = deformer as? RotationDeformerNode
		val parentRotSample = (sampledParent as? Deformer.Rotation)
		val restRotPivot = parentRotSample?.let { rotationFormAt(it.geometryGrid, defaultValue) }
		val parentFlipX = parentRotSample?.channelGrids?.flagAt(FormChannel.FLIP_X, parentRotSample.flipX, defaultValue)
			?: deletedRotation?.flipX ?: false
		val parentFlipY = parentRotSample?.channelGrids?.flagAt(FormChannel.FLIP_Y, parentRotSample.flipY, defaultValue)
			?: deletedRotation?.flipY ?: false
		val parentScale = restRotPivot?.scale ?: deletedRotation?.scale ?: 1f
		val parentBaseAndRestAngle = if (deletedRotation != null) {
			deletedRotation.baseAngle + (restRotPivot?.angle ?: deletedRotation.angle)
		} else 0f
		val parentHeadingOffset = if (deletedRotation != null) {
			parentBaseAndRestAngle + (if (parentFlipY) 180f else 0f) + (if (parentScale < 0f) 180f else 0f)
		} else 0f
		val mapper = when (deformer) {
			is WarpDeformerNode -> {
				val sampledCp = (sampledParent as? Deformer.Warp)?.let { warpControlPointsAt(it.geometryGrid, defaultValue) }
				val cp = sampledCp ?: deformer.controlPoints
				val expected = (deformer.rows + 1) * (deformer.columns + 1) * 2
				if (deformer.rows < 1 || deformer.columns < 1 || cp.size < expected) null
				else {
					val cols = deformer.columns
					val rows = deformer.rows
					val bilinear = deformer.isQuadTransform
					LocalPointMap { x, y, out -> warpApply(cp, cols, rows, bilinear, x, y, out, 0) }
				}
			}

			is RotationDeformerNode -> {
				val ox = restRotPivot?.originX ?: deformer.originX
				val oy = restRotPivot?.originY ?: deformer.originY
				val xform = rotationXform(
					angleDegrees = parentBaseAndRestAngle,
					scale = parentScale,
					flipX = parentFlipX,
					flipY = parentFlipY,
					ox = ox,
					oy = oy,
				)
				LocalPointMap { x, y, out -> xform.apply(x, y, out, 0) }
			}
		}

		val childWarpIds = HashSet<String>()
		val childRotOld = HashMap<String, RotationDeformerNode>()
		val childMeshOldBase = HashMap<String, FloatArray>()

		val nextDeformers = scene.deformers
			.filterNot { it.id == deformer.id }
			.map { child ->
				if (child.parentDeformerId != deformer.id) child
				else if (mapper == null) child.withParent(grandParent)
				else when (child) {
					is WarpDeformerNode -> {
						childWarpIds += child.id
						child.copy(
							parentDeformerId = grandParent,
							controlPoints = mapInterleaved(child.controlPoints, mapper),
						)
					}

					is RotationDeformerNode -> {
						childRotOld[child.id] = child
						val scratch = FloatArray(2)
						mapper.map(child.originX, child.originY, scratch)
						child.copy(
							parentDeformerId = grandParent,
							originX = scratch[0],
							originY = scratch[1],
							baseAngle = child.baseAngle + parentHeadingOffset,
							scale = child.scale * parentScale,
						)
					}
				}
			}

		val nextMeshes = scene.meshes.map { mesh ->
			if (mesh.parentDeformerId != deformer.id) mesh
			else if (mapper == null) mesh.copy(parentDeformerId = grandParent)
			else {
				childMeshOldBase[mesh.id] = mesh.restPositions
				mesh.copy(
					parentDeformerId = grandParent,
					restPositions = mapInterleaved(mesh.restPositions, mapper),
				)
			}
		}

		val nextKeyforms = scene.keyforms.mapNotNull { kf ->
			if ((kf.targetKind == SceneKeyformTargetKind.WARP || kf.targetKind == SceneKeyformTargetKind.ROTATION) &&
				kf.targetId == deformer.id
			) {
				return@mapNotNull null
			}
			if (mapper == null) return@mapNotNull kf
			when (kf.targetKind) {
				SceneKeyformTargetKind.WARP -> {
					if (kf.targetId in childWarpIds && kf.controlPoints != null) {
						kf.copy(controlPoints = mapInterleaved(kf.controlPoints, mapper))
					} else kf
				}

				SceneKeyformTargetKind.ROTATION -> {
					val oldRot = childRotOld[kf.targetId]
					if (oldRot != null) {
						val hasGeometry = kf.originX != null || kf.originY != null || kf.angle != null || kf.scale != null
						if (!hasGeometry) {
							kf
						} else {
							val scratch = FloatArray(2)
							mapper.map(kf.originX ?: oldRot.originX, kf.originY ?: oldRot.originY, scratch)
							kf.copy(
								originX = scratch[0],
								originY = scratch[1],
								angle = kf.angle ?: oldRot.angle,
								scale = (kf.scale ?: oldRot.scale) * parentScale,
							)
						}
					} else kf
				}

				SceneKeyformTargetKind.MESH -> {
					val oldBase = childMeshOldBase[kf.targetId]
					if (oldBase != null && kf.vertexDeltas != null) {
						kf.copy(vertexDeltas = mapDeltas(oldBase, kf.vertexDeltas, mapper))
					} else kf
				}

				SceneKeyformTargetKind.PART, SceneKeyformTargetKind.GLUE -> kf
			}
		}

		return scene.copy(deformers = nextDeformers, meshes = nextMeshes, keyforms = nextKeyforms)
	}

	private fun mapInterleaved(points: FloatArray, mapper: LocalPointMap): FloatArray {
		val out = FloatArray(points.size)
		val scratch = FloatArray(2)
		val count = points.size / 2
		for (i in 0 until count) {
			mapper.map(points[i * 2], points[i * 2 + 1], scratch)
			out[i * 2] = scratch[0]
			out[i * 2 + 1] = scratch[1]
		}
		return out
	}

	private fun mapDeltas(base: FloatArray, deltas: FloatArray, mapper: LocalPointMap): FloatArray {
		val out = FloatArray(deltas.size)
		val scratchBase = FloatArray(2)
		val scratchAbs = FloatArray(2)
		val count = minOf(base.size, deltas.size) / 2
		for (i in 0 until count) {
			val bx = base[i * 2]
			val by = base[i * 2 + 1]
			mapper.map(bx, by, scratchBase)
			mapper.map(bx + deltas[i * 2], by + deltas[i * 2 + 1], scratchAbs)
			out[i * 2] = scratchAbs[0] - scratchBase[0]
			out[i * 2 + 1] = scratchAbs[1] - scratchBase[1]
		}
		return out
	}

	private fun deleteAssetsAndFolders(
		document: WorkspaceDocument,
		scene: SceneState,
		assetIds: Set<AssetId>,
		folderIds: Set<String>,
		cascade: Boolean,
		label: String,
	): SceneDeleteResult {
		val graph = AssetReferenceGraph.build(document, scene = scene)
		val meshesUsing = assetIds.flatMapTo(LinkedHashSet()) { aid -> scene.meshesUsingAsset(aid).map { it.id } }
		val layersUsing = assetIds.flatMapTo(LinkedHashSet()) { graph.layersUsing(it) }
		val refsUsing = assetIds.flatMapTo(LinkedHashSet()) { graph.referencesUsing(it) }
		val externalHdDerived = assetIds.flatMapTo(LinkedHashSet()) { aid ->
			graph.hdDerivedUsing(aid).filter { it !in assetIds }
		}

		if (!cascade && (meshesUsing.isNotEmpty() || layersUsing.isNotEmpty() || refsUsing.isNotEmpty() || externalHdDerived.isNotEmpty())) {
			val blockers = buildList {
				if (layersUsing.isNotEmpty()) add("layers: ${layersUsing.joinToString()}")
				if (meshesUsing.isNotEmpty()) add("meshes: ${meshesUsing.joinToString()}")
				if (refsUsing.isNotEmpty()) add("references: ${refsUsing.joinToString()}")
				if (externalHdDerived.isNotEmpty()) add("hdAssets: ${externalHdDerived.joinToString { it.raw }}")
			}.joinToString("; ")
			throw IllegalArgumentException("$label is still referenced ($blockers); pass cascade=true to delete all references")
		}

		val rawIds = assetIds.mapTo(HashSet()) { it.raw }
		var nextScene = if (meshesUsing.isNotEmpty()) scene.removeMeshes(meshesUsing) else scene
		if (nextScene.layers.isNotEmpty() && layersUsing.isNotEmpty()) {
			nextScene = nextScene.copy(layers = nextScene.layers.filterNot { it.id.raw in layersUsing })
		}
		if (nextScene.references.isNotEmpty() && (refsUsing.isNotEmpty() || assetIds.isNotEmpty())) {
			nextScene = nextScene.copy(references = nextScene.references.filterNot { it.id in refsUsing || it.assetId in assetIds })
		}

		var nextDoc = document
		val removedLayers = if (layersUsing.isNotEmpty()) {
			val removed = removeCanvasLayers(nextDoc, layersUsing)
			nextDoc = removed.first
			removed.second
		} else emptySet()

		if (refsUsing.isNotEmpty() || nextDoc.layout.references.any { it.materialId in rawIds }) {
			nextDoc = nextDoc.copy(
				layout = nextDoc.layout.copy(
					references = nextDoc.layout.references.filterNot { it.id in refsUsing || it.materialId in rawIds },
				),
			)
		}

		// Clean any remaining AssetBackedSourceArt records referencing deleted assets, then drop assets & folders.
		var nextPool = nextDoc.assets.removeFolders(folderIds).removeAssets(assetIds)
		if (externalHdDerived.isNotEmpty()) {
			for (derivedId in externalHdDerived) {
				if (nextPool.asset(derivedId) != null) {
					nextPool = nextPool.updateAsset(derivedId) { it.copy(hdOriginalAssetId = null) }
				}
			}
		}
		val nextSource = when (val src = nextDoc.source) {
			is AssetBackedSourceArt -> {
				val kept = src.records.filterNot { it.assetId in assetIds }
				AssetBackedSourceArt(
					widthPx = src.widthPx,
					heightPx = src.heightPx,
					assets = nextPool,
					records = kept,
					groups = src.groups,
					spatialMetadataByLayerId = src.spatialMetadataByLayerId.filterKeys { lid -> kept.any { it.id.raw == lid } },
				).withNormalizedOrders()
			}
			else -> src
		}
		val remainingLayerIds = nextSource.layers.mapTo(HashSet()) { it.id.raw }
		nextDoc = nextDoc.copy(
			source = nextSource,
			assets = nextPool,
			layout = nextDoc.layout.retaining(remainingLayerIds),
		)
		nextDoc = pruneDeletedMeshesFromDocument(nextDoc, meshesUsing, removedLayers)

		return SceneDeleteResult(
			document = nextDoc,
			scene = nextScene,
			deletedMeshIds = meshesUsing,
			removedLayerIds = layersUsing,
			deletedReferenceIds = refsUsing,
			deletedAssetIds = assetIds,
		)
	}

	private fun pruneParameterTree(
		nodes: List<io.github.psd2live.document.scene.SceneParameterTreeNode>,
		parameterId: String,
	): List<io.github.psd2live.document.scene.SceneParameterTreeNode> = nodes.mapNotNull { node ->
		when (node) {
			is io.github.psd2live.document.scene.SceneParameterTreeNode.ParamRef ->
				if (node.id == parameterId) null else node
			is io.github.psd2live.document.scene.SceneParameterTreeNode.GroupNode ->
				node.copy(children = pruneParameterTree(node.children, parameterId))
		}
	}

	/**
	 * Strips deleted mesh & layer IDs from `document.rigEdits` (`hitAreas`, `touchPolicies`,
	 * `meshColliders`, `colliders`, `dynamicSurfaces`) and `document.atlas.overrides` / `document.settings["drawOrderOverrides"]`
	 * so true deletion leaves zero stale references.
	 */
	private fun pruneDeletedMeshesFromDocument(
		document: WorkspaceDocument,
		removedMeshIds: Set<String>,
		removedLayerIds: Set<String>,
	): WorkspaceDocument {
		if (removedMeshIds.isEmpty() && removedLayerIds.isEmpty()) return document
		val rigEdits = document.rigEdits
		val nextHitAreas = if (removedMeshIds.isEmpty()) rigEdits.hitAreas
		else RigHitAreaSpec.replaceMeshes(rigEdits.hitAreas, removedMeshIds.associateWith { emptyList() })
		val nextTouchPolicies = if (removedMeshIds.isEmpty()) rigEdits.touchPolicies else rigEdits.touchPolicies - removedMeshIds
		val nextMeshColliders = if (removedMeshIds.isEmpty()) rigEdits.meshColliders
		else rigEdits.meshColliders.filterNot { it.meshId in removedMeshIds }
		val nextColliders = if (removedMeshIds.isEmpty()) rigEdits.colliders
		else rigEdits.colliders.filterNot { it.meshId in removedMeshIds }
		val nextSurfaces = if (removedMeshIds.isEmpty()) rigEdits.dynamicSurfaces
		else rigEdits.dynamicSurfaces.filterNot { it.meshId in removedMeshIds }
		val nextRigEdits = if (
			nextHitAreas === rigEdits.hitAreas &&
			nextTouchPolicies.size == rigEdits.touchPolicies.size &&
			nextMeshColliders.size == rigEdits.meshColliders.size &&
			nextColliders.size == rigEdits.colliders.size &&
			nextSurfaces.size == rigEdits.dynamicSurfaces.size
		) rigEdits else rigEdits.copy(
			hitAreas = nextHitAreas,
			touchPolicies = nextTouchPolicies,
			meshColliders = nextMeshColliders,
			colliders = nextColliders,
			dynamicSurfaces = nextSurfaces,
		)

		val allRemovedDrawOrderKeys = removedMeshIds + removedLayerIds
		val existingDrawOrders = document.settings["drawOrderOverrides"] as? JsonObject
		val nextSettings = if (existingDrawOrders == null || existingDrawOrders.keys.none { it in allRemovedDrawOrderKeys }) {
			document.settings
		} else {
			val filteredOverrides = existingDrawOrders.filterKeys { it !in allRemovedDrawOrderKeys }
			val nextMap = LinkedHashMap(document.settings)
			if (filteredOverrides.isEmpty()) nextMap.remove("drawOrderOverrides")
			else nextMap["drawOrderOverrides"] = JsonObject(filteredOverrides)
			JsonObject(nextMap)
		}

		val nextAtlas = if (document.atlas.overrides.keys.none { it in allRemovedDrawOrderKeys }) {
			document.atlas
		} else {
			document.atlas.copy(overrides = document.atlas.overrides - allRemovedDrawOrderKeys)
		}

		return if (nextRigEdits === rigEdits && nextSettings === document.settings && nextAtlas === document.atlas) document
		else document.copy(rigEdits = nextRigEdits, settings = nextSettings, atlas = nextAtlas)
	}

	internal fun removeCanvasLayers(document: WorkspaceDocument, layerIds: Set<String>): Pair<WorkspaceDocument, Set<String>> {
		val existing = document.source.layers.mapTo(HashSet()) { it.id.raw }
		val removing = layerIds.filterTo(LinkedHashSet()) { it in existing }
		if (removing.isEmpty()) return document to emptySet()
		val nextSource = when (val src = document.source) {
			is AssetBackedSourceArt -> src.withRecords(src.records.filterNot { it.id.raw in removing }).withNormalizedOrders()
			else -> {
				val kept = src.layers.filterNot { it.id.raw in removing }
				WorkspaceSourceArt(
					src.widthPx,
					src.heightPx,
					kept.mapIndexed { idx, layer -> WorkspaceSourceLayer.copyOf(layer, kept.lastIndex - idx) },
					src.groups,
				)
			}
		}
		val remainingIds = nextSource.layers.mapTo(HashSet()) { it.id.raw }
		val nextDoc = document.copy(
			source = nextSource,
			layerVisibility = document.layerVisibility - removing,
			layerOverrides = document.layerOverrides - removing,
			parentOverrides = document.parentOverrides - removing,
			meshOverrides = document.meshOverrides - removing,
			layout = document.layout.retaining(remainingIds),
		)
		return nextDoc to removing
	}

	private fun isAssetUnused(document: WorkspaceDocument, scene: SceneState, assetId: AssetId): Boolean =
		AssetReferenceGraph.build(document, scene = scene).refCount(assetId) == 0

	private fun removeAssetsDirectly(document: WorkspaceDocument, assetIds: Set<AssetId>): WorkspaceDocument {
		val nextAssets: AssetPool = document.assets.removeAssets(assetIds)
		return document.withAssets(nextAssets)
	}
}
