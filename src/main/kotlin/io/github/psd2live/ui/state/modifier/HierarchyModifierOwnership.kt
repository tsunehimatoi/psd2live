/** Indexes modifier-generated deformers and meshes to guard against unsupported base-rig edits. */
package io.github.psd2live.ui.state

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Identifies the active modifier that generated a hierarchy deformer or mesh. */
internal data class ModifierObjectOwner(
	val instanceId: String?,
	val displayName: String,
	val isSeeThroughCopy: Boolean = false,
	val originalDrawableId: String? = null,
)

/**
 * Authoritative UI index of hierarchy objects (deformers and meshes) synthesized by active modifiers
 * (such as `modifier:<id>:*` deformers and `ArtSeeThrough_*` see-through copies).
 *
 * Because these objects do not exist on the base rig before modifiers run, structural base-rig edits
 * (reparenting, deleting, cutting, clipping, or parenting new items under them) must be blocked with a
 * prompt to apply the owning modifier first.
 */
internal class HierarchyModifierOwnership(
	private val deformerOwners: Map<String, ModifierObjectOwner>,
	private val meshOwners: Map<String, ModifierObjectOwner>,
) {
	fun ownerOfDeformer(deformerId: String): ModifierObjectOwner? = deformerOwners[deformerId]
	fun ownerOfMesh(drawableId: String): ModifierObjectOwner? = meshOwners[drawableId]
	fun ownerOfAny(objectId: String): ModifierObjectOwner? = deformerOwners[objectId] ?: meshOwners[objectId]
	fun isModifierGeneratedDeformer(deformerId: String): Boolean = deformerId in deformerOwners
	fun isModifierGeneratedMesh(drawableId: String): Boolean = drawableId in meshOwners
	fun isModifierGenerated(objectId: String): Boolean = objectId in deformerOwners || objectId in meshOwners

	/**
	 * Resolves the nearest non-modifier ancestor deformer ID for insertion/creation operations,
	 * returning null (root) if all ancestors are modifier-generated.
	 */
	fun nearestEditableParent(
		parentId: String?,
		deformerParentById: Map<String, String?>,
	): String? {
		var cur = parentId
		val seen = HashSet<String>()
		while (cur != null && seen.add(cur)) {
			if (cur !in deformerOwners) return cur
			cur = deformerParentById[cur]
		}
		return null
	}

	companion object {
		val Empty = HierarchyModifierOwnership(emptyMap(), emptyMap())

		fun build(model: RigPreviewModel): HierarchyModifierOwnership =
			build(
				deformers = model.rig.puppet.deformers,
				drawables = model.rig.puppet.drawables,
				modifierReport = model.rig.modifierReport,
				seeThroughCopies = model.rig.seeThroughCopies,
			)

		internal fun build(
			deformers: List<Deformer>,
			drawables: List<Drawable>,
			modifierReport: JsonObject?,
			seeThroughCopies: Map<String, String> = emptyMap(),
		): HierarchyModifierOwnership {
			val deformerOwners = LinkedHashMap<String, ModifierObjectOwner>()
			val meshOwners = LinkedHashMap<String, ModifierObjectOwner>()
			val nameByInstanceId = LinkedHashMap<String, String>()
			val activeInstanceIds = HashSet<String>()
			var seeThroughInstance: Pair<String, String>? = null
			val drawableById = drawables.associateBy { it.id.raw }

			val entries = modifierReport?.get("entries") as? JsonArray
			if (entries != null) {
				for (raw in entries) {
					val entry = raw as? JsonObject ?: continue
					val instanceId = entry["id"]?.jsonPrimitive?.contentOrNull ?: continue
					val type = entry["type"]?.jsonPrimitive?.contentOrNull
					val displayName = entry["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
						?: type
						?: instanceId
					nameByInstanceId[instanceId] = displayName
					val status = entry["status"]?.jsonPrimitive?.contentOrNull
					if (status != "active") continue
					activeInstanceIds += instanceId
					val isSeeThroughType = type?.contains("see", ignoreCase = true) == true
					if (isSeeThroughType && seeThroughInstance == null) {
						seeThroughInstance = instanceId to displayName
					}
					val contributions = entry["contributions"] as? JsonArray ?: continue
					for (rawContribution in contributions) {
						val contrib = rawContribution as? JsonObject ?: continue
						if (contrib["change"]?.jsonPrimitive?.contentOrNull != "added") continue
						val kind = contrib["kind"]?.jsonPrimitive?.contentOrNull ?: continue
						val targetId = contrib["id"]?.jsonPrimitive?.contentOrNull ?: continue
						when (kind) {
							"deformer" -> deformerOwners[targetId] = ModifierObjectOwner(instanceId, displayName)
							"mesh" -> {
								val orig = seeThroughCopies[targetId]
									?: drawableById[targetId]?.textureSourceId?.raw
								val isCopy = targetId in seeThroughCopies || (isSeeThroughType && orig != null)
								meshOwners[targetId] = ModifierObjectOwner(
									instanceId = instanceId,
									displayName = displayName,
									isSeeThroughCopy = isCopy,
									originalDrawableId = orig,
								)
							}
						}
					}
				}
			}

			// Fallback for objects carrying `modifier:<instanceId>:*` ONLY while `<instanceId>` is still active.
			// Applied/baked modifiers preserve their deterministic IDs in SceneState, so retired IDs are ordinary editable objects.
			if (activeInstanceIds.isNotEmpty()) {
				for (deformer in deformers) {
					val id = deformer.id.raw
					if (id in deformerOwners || !id.startsWith("modifier:")) continue
					val instanceId = id.removePrefix("modifier:").substringBefore(':').takeIf { it.isNotBlank() }
					if (instanceId != null && instanceId in activeInstanceIds) {
						val displayName = nameByInstanceId[instanceId] ?: instanceId
						deformerOwners[id] = ModifierObjectOwner(instanceId, displayName)
					}
				}
				for (drawable in drawables) {
					val id = drawable.id.raw
					if (id in meshOwners || !id.startsWith("modifier:")) continue
					val instanceId = id.removePrefix("modifier:").substringBefore(':').takeIf { it.isNotBlank() }
					if (instanceId != null && instanceId in activeInstanceIds) {
						val displayName = nameByInstanceId[instanceId] ?: instanceId
						meshOwners[id] = ModifierObjectOwner(instanceId, displayName)
					}
				}
			}

			// Legacy pipeline-generated see-through copies (non-modifier mode) remain non-editable copies.
			for ((copyId, originalId) in seeThroughCopies) {
				if (copyId in meshOwners) continue
				meshOwners[copyId] = ModifierObjectOwner(
					instanceId = seeThroughInstance?.first,
					displayName = seeThroughInstance?.second ?: "See-Through",
					isSeeThroughCopy = true,
					originalDrawableId = originalId,
				)
			}

			return HierarchyModifierOwnership(deformerOwners, meshOwners)
		}
	}
}
