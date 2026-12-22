package io.github.psd2live.ui.views

import io.github.psd2live.core.ArtPrimitiveJournal
import io.github.psd2live.core.DepthSplit
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.SurfaceSlice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal data class MaskBinding(val maskIds: List<String>, val invert: Boolean)

internal data class MaskedMember(val drawableId: String, val invert: Boolean)

internal data class DepthSplitPair(
	val backDrawableId: String,
	val frontDrawableId: String,
	val glueId: String?,
) {
	fun otherOf(drawableId: String): String? = when (drawableId) {
		backDrawableId -> frontDrawableId
		frontDrawableId -> backDrawableId
		else -> null
	}

	fun isFront(drawableId: String): Boolean = drawableId == frontDrawableId
}

internal data class GlueLink(
	val glueId: String?,
	val meshA: String,
	val meshB: String,
	val pairCount: Int,
	val intensity: Float,
	val isDepthWeld: Boolean,
) {
	fun otherOf(drawableId: String): String? = when (drawableId) {
		meshA -> meshB
		meshB -> meshA
		else -> null
	}
}

internal data class SurfaceSliceLink(
	val sliceId: String,
	val name: String,
	val hostMeshId: String,
	val triangleCount: Int,
	val drawOrder: Float,
)

internal data class InfluenceLink(
	val influenceId: String?,
	val meshId: String,
	val sourceKind: String,
	val sourceId: String?,
	val blendMode: InfluenceBlendMode,
	val weightedVertices: Int,
	val intensity: Float,
	val channelCount: Int,
	val groupId: String?,
)

internal data class RelationHighlight(
	val maskSources: Set<String> = emptySet(),
	val invertedMaskSources: Set<String> = emptySet(),
	val maskedTargets: Set<String> = emptySet(),
	val invertedMaskedTargets: Set<String> = emptySet(),
	val depthPeers: Set<String> = emptySet(),
	val gluePeers: Set<String> = emptySet(),
) {
	val isEmpty: Boolean
		get() = maskSources.isEmpty() && invertedMaskSources.isEmpty() &&
			maskedTargets.isEmpty() && invertedMaskedTargets.isEmpty() &&
			depthPeers.isEmpty() && gluePeers.isEmpty()

	val allMaskSources: Set<String> get() = maskSources + invertedMaskSources
	val allMaskedTargets: Set<String> get() = maskedTargets + invertedMaskedTargets
	val allRelated: Set<String> get() = maskSources + invertedMaskSources + maskedTargets + invertedMaskedTargets + depthPeers + gluePeers

	companion object {
		val Empty = RelationHighlight()
	}
}

/**
 * Pure, read-only index of cross-hierarchy relationships (clipping/inverted masks, depth splits and Glues)
 * computed from the current [RigPreviewModel] without altering the underlying deformer hierarchy.
 */
internal class HierarchyRelationIndex(
	val drawableNameById: Map<String, String>,
	val masksByTarget: Map<String, MaskBinding>,
	val targetsByMask: Map<String, List<MaskedMember>>,
	val depthSplits: List<DepthSplitPair>,
	val depthSplitByDrawable: Map<String, DepthSplitPair>,
	val glues: List<GlueLink>,
	val standaloneGlues: List<GlueLink>,
	val gluesByDrawable: Map<String, List<GlueLink>>,
	val seeThroughCopyToOriginal: Map<String, String>,
	val seeThroughOriginals: Set<String>,
	val surfaceSlicesByHost: Map<String, List<SurfaceSliceLink>> = emptyMap(),
	val surfaceSliceById: Map<String, SurfaceSliceLink> = emptyMap(),
	val influencesByDrawable: Map<String, List<InfluenceLink>> = emptyMap(),
	val drawablesByInfluenceGroup: Map<String, List<String>> = emptyMap(),
) {
	val hasAnyRelations: Boolean
		get() = masksByTarget.isNotEmpty() || depthSplits.isNotEmpty() || standaloneGlues.isNotEmpty() ||
			surfaceSliceById.isNotEmpty() || influencesByDrawable.isNotEmpty()

	fun surfaceSlicesOf(hostMeshId: String): List<SurfaceSliceLink> = surfaceSlicesByHost[hostMeshId].orEmpty()

	fun influencesOf(drawableId: String): List<InfluenceLink> = influencesByDrawable[drawableId].orEmpty()

	fun isSeeThroughCopy(drawableId: String): Boolean = drawableId in seeThroughCopyToOriginal

	fun isSeeThroughOriginal(drawableId: String): Boolean = drawableId in seeThroughOriginals

	fun nameOf(drawableId: String): String = drawableNameById[drawableId] ?: drawableId

	fun maskBindingOf(drawableId: String): MaskBinding? = masksByTarget[drawableId]

	fun maskedMembersOf(maskDrawableId: String): List<MaskedMember> = targetsByMask[maskDrawableId].orEmpty()

	fun depthSplitOf(drawableId: String): DepthSplitPair? = depthSplitByDrawable[drawableId]

	fun gluesOf(drawableId: String): List<GlueLink> = gluesByDrawable[drawableId].orEmpty()

	/**
	 * Returns true if adding [maskId] as a mask of [targetId] would create a direct or indirect mask cycle
	 * (including self-masking).
	 */
	fun wouldCreateMaskCycle(targetId: String, maskId: String): Boolean {
		if (targetId == maskId) return true
		val visited = HashSet<String>()
		val queue = ArrayDeque<String>()
		queue.add(maskId)
		while (queue.isNotEmpty()) {
			val current = queue.removeFirst()
			if (!visited.add(current)) continue
			val nextMasks = masksByTarget[current]?.maskIds.orEmpty()
			for (next in nextMasks) {
				if (next == targetId) return true
				if (next !in visited) queue.add(next)
			}
		}
		return false
	}

	/** Computes all direct relationship peers for the given focused (selected or hovered) drawable IDs. */
	fun highlightsFor(focalDrawableIds: Set<String>): RelationHighlight {
		if (focalDrawableIds.isEmpty()) return RelationHighlight.Empty
		val maskSources = LinkedHashSet<String>()
		val invertedMaskSources = LinkedHashSet<String>()
		val maskedTargets = LinkedHashSet<String>()
		val invertedMaskedTargets = LinkedHashSet<String>()
		val depthPeers = LinkedHashSet<String>()
		val gluePeers = LinkedHashSet<String>()

		for (id in focalDrawableIds) {
			masksByTarget[id]?.let { binding ->
				val bucket = if (binding.invert) invertedMaskSources else maskSources
				for (m in binding.maskIds) if (m !in focalDrawableIds) bucket += m
			}
			for (member in targetsByMask[id].orEmpty()) {
				if (member.drawableId !in focalDrawableIds) {
					if (member.invert) invertedMaskedTargets += member.drawableId
					else maskedTargets += member.drawableId
				}
			}
			depthSplitByDrawable[id]?.otherOf(id)?.let { peer ->
				if (peer !in focalDrawableIds) depthPeers += peer
			}
			for (glue in gluesByDrawable[id].orEmpty()) {
				glue.otherOf(id)?.let { peer ->
					if (peer !in focalDrawableIds) gluePeers += peer
				}
			}
			for (slice in surfaceSlicesByHost[id].orEmpty()) {
				if (slice.sliceId !in focalDrawableIds) depthPeers += slice.sliceId
			}
			surfaceSliceById[id]?.hostMeshId?.let { host ->
				if (host !in focalDrawableIds) depthPeers += host
			}
			for (infl in influencesByDrawable[id].orEmpty()) {
				val gid = infl.groupId ?: continue
				for (peer in drawablesByInfluenceGroup[gid].orEmpty()) {
					if (peer !in focalDrawableIds) gluePeers += peer
				}
			}
		}

		return RelationHighlight(
			maskSources = maskSources,
			invertedMaskSources = invertedMaskSources,
			maskedTargets = maskedTargets,
			invertedMaskedTargets = invertedMaskedTargets,
			depthPeers = depthPeers,
			gluePeers = gluePeers,
		)
	}

	companion object {
		val Empty = HierarchyRelationIndex(
			drawableNameById = emptyMap(),
			masksByTarget = emptyMap(),
			targetsByMask = emptyMap(),
			depthSplits = emptyList(),
			depthSplitByDrawable = emptyMap(),
			glues = emptyList(),
			standaloneGlues = emptyList(),
			gluesByDrawable = emptyMap(),
			seeThroughCopyToOriginal = emptyMap(),
			seeThroughOriginals = emptySet(),
		)

		fun build(model: RigPreviewModel): HierarchyRelationIndex {
			val puppet = model.rig.puppet
			val presentIds = puppet.drawables.mapTo(HashSet()) { it.id.raw } +
				puppet.surfaceSlices.mapTo(HashSet()) { it.id.raw }
			val depthPairs = extractDepthSplitPairs(model, presentIds)
			return build(
				drawables = puppet.drawables,
				glues = puppet.glues,
				depthPairs = depthPairs,
				knownSeeThroughCopies = model.rig.seeThroughCopies,
				knownSeeThroughWindows = model.rig.seeThroughWindows.keys,
				surfaceSlices = puppet.surfaceSlices,
			) { drawable ->
				val authored = model.rig.authoredMasksOf(drawable)
				authored.maskedBy.map { it.raw } to authored.invertMask
			}
		}

		fun build(
			drawables: List<Drawable>,
			glues: List<Glue>,
			depthPairs: List<DepthSplitPair>,
			knownSeeThroughCopies: Map<String, String> = emptyMap(),
			knownSeeThroughWindows: Set<String> = emptySet(),
			surfaceSlices: List<SurfaceSlice> = emptyList(),
			authoredMasks: (Drawable) -> Pair<List<String>, Boolean> = { d -> d.maskedBy.map { it.raw } to d.invertMask },
		): HierarchyRelationIndex {
			val presentIds = drawables.mapTo(LinkedHashSet()) { it.id.raw }
			val nameById = drawables.associate { it.id.raw to it.name } +
				surfaceSlices.associate { it.id.raw to it.name }
			val byId = drawables.associateBy { it.id.raw }

			// Detect both legacy and modifier-generated see-through copies and windowed originals so their
			// internal runtime mask plumbing never pollutes user-facing clipping topology.
			val seeThroughCopies = LinkedHashMap<String, String>()
			val seeThroughOriginals = LinkedHashSet<String>()
			for ((copyId, origId) in knownSeeThroughCopies) {
				if (copyId in presentIds && origId in presentIds) {
					seeThroughCopies[copyId] = origId
					seeThroughOriginals += origId
				}
			}
			for (winId in knownSeeThroughWindows) {
				if (winId in presentIds) seeThroughOriginals += winId
			}
			val byName = drawables.groupBy { it.name }
			for (d in drawables) {
				val id = d.id.raw
				if (id in seeThroughCopies) continue
				if (id.endsWith(SeeThroughLayers.SUFFIX)) {
					val origId = id.removeSuffix(SeeThroughLayers.SUFFIX)
					if (origId in byId) {
						seeThroughCopies[id] = origId
						seeThroughOriginals += origId
						continue
					}
				}
				// Modifier-generated see-through copy: named `tr("model.drawable.seeThrough", orig.name)` with matching masks
				if (d.maskedBy.isNotEmpty() && !d.invertMask) {
					for (candidate in drawables) {
						if (candidate.id == d.id) continue
						if (d.name == tr("model.drawable.seeThrough", candidate.name)) {
							seeThroughCopies[id] = candidate.id.raw
							if (candidate.invertMask && candidate.maskedBy == d.maskedBy) {
								seeThroughOriginals += candidate.id.raw
							}
							break
						}
					}
				}
			}
			// Suppress unused local if needed
			byName.size

			val masksByTarget = LinkedHashMap<String, MaskBinding>()
			val targetsByMaskMut = LinkedHashMap<String, MutableList<MaskedMember>>()

			for (drawable in drawables) {
				val id = drawable.id.raw
				if (id in seeThroughCopies) continue
				val (rawMasks, invert) = authoredMasks(drawable)
				if (id in seeThroughOriginals && invert) continue
				val validMasks = rawMasks.filter { it in presentIds && it != id && it !in seeThroughCopies }.distinct()
				if (validMasks.isEmpty()) continue
				masksByTarget[id] = MaskBinding(validMasks, invert)
				for (maskId in validMasks) {
					targetsByMaskMut.getOrPut(maskId) { mutableListOf() }.add(MaskedMember(id, invert))
				}
			}

			val validDepthSplits = depthPairs.filter {
				it.backDrawableId in presentIds &&
					it.frontDrawableId in presentIds &&
					it.backDrawableId != it.frontDrawableId
			}.distinctBy { it.backDrawableId to it.frontDrawableId }

			val depthByDrawable = LinkedHashMap<String, DepthSplitPair>()
			val depthGlueIds = HashSet<String>()
			val depthEndpoints = HashSet<Pair<String, String>>()
			for (pair in validDepthSplits) {
				depthByDrawable[pair.backDrawableId] = pair
				depthByDrawable[pair.frontDrawableId] = pair
				pair.glueId?.let { depthGlueIds += it }
				depthEndpoints += (pair.backDrawableId to pair.frontDrawableId)
				depthEndpoints += (pair.frontDrawableId to pair.backDrawableId)
			}

			val allGlues = ArrayList<GlueLink>(glues.size)
			val standaloneGlues = ArrayList<GlueLink>()
			val gluesByDrawableMut = LinkedHashMap<String, MutableList<GlueLink>>()

			for (glue in glues) {
				val a = glue.meshA.raw
				val b = glue.meshB.raw
				if (a !in presentIds || b !in presentIds || a == b) continue
				val isDepthWeld = (glue.id != null && glue.id in depthGlueIds) ||
					((a to b) in depthEndpoints && glue.pairs.isNotEmpty() && glue.pairs.all { it.weightA == 0f && it.weightB == 1f })
				val link = GlueLink(
					glueId = glue.id,
					meshA = a,
					meshB = b,
					pairCount = glue.pairs.size,
					intensity = glue.intensity,
					isDepthWeld = isDepthWeld,
				)
				allGlues += link
				if (!isDepthWeld) {
					standaloneGlues += link
					gluesByDrawableMut.getOrPut(a) { mutableListOf() }.add(link)
					gluesByDrawableMut.getOrPut(b) { mutableListOf() }.add(link)
				}
			}

			val slicesByHostMut = LinkedHashMap<String, MutableList<SurfaceSliceLink>>()
			val sliceByIdMut = LinkedHashMap<String, SurfaceSliceLink>()
			for (slice in surfaceSlices) {
				val hostId = slice.meshId.raw
				if (hostId !in presentIds) continue
				val link = SurfaceSliceLink(
					sliceId = slice.id.raw,
					name = slice.name,
					hostMeshId = hostId,
					triangleCount = slice.indices.size / 3,
					drawOrder = slice.drawOrder,
				)
				slicesByHostMut.getOrPut(hostId) { mutableListOf() }.add(link)
				sliceByIdMut[slice.id.raw] = link
			}

			val influencesByDrawableMut = LinkedHashMap<String, List<InfluenceLink>>()
			val drawablesByGroupMut = LinkedHashMap<String, MutableList<String>>()
			for (d in drawables) {
				if (d.influences.isEmpty()) continue
				val id = d.id.raw
				val links = d.influences.map { infl ->
					val (kind, srcId) = when (val s = infl.source) {
						is InfluenceSource.Bone -> "bone" to s.boneId.raw
						is InfluenceSource.DeformerChain -> "deformer_chain" to s.deformerId?.raw
					}
					infl.groupId?.let { gid ->
						drawablesByGroupMut.getOrPut(gid) { mutableListOf() }.add(id)
					}
					InfluenceLink(
						influenceId = infl.id,
						meshId = id,
						sourceKind = kind,
						sourceId = srcId,
						blendMode = infl.blendMode,
						weightedVertices = infl.weights.count { kotlin.math.abs(it) > 1e-5f },
						intensity = infl.intensity,
						channelCount = infl.intensityChannels.size,
						groupId = infl.groupId,
					)
				}
				influencesByDrawableMut[id] = links
			}

			return HierarchyRelationIndex(
				drawableNameById = nameById,
				masksByTarget = masksByTarget,
				targetsByMask = targetsByMaskMut.mapValues { it.value.toList() },
				depthSplits = validDepthSplits,
				depthSplitByDrawable = depthByDrawable,
				glues = allGlues,
				standaloneGlues = standaloneGlues,
				gluesByDrawable = gluesByDrawableMut.mapValues { it.value.toList() },
				seeThroughCopyToOriginal = seeThroughCopies,
				seeThroughOriginals = seeThroughOriginals,
				surfaceSlicesByHost = slicesByHostMut.mapValues { it.value.toList() },
				surfaceSliceById = sliceByIdMut,
				influencesByDrawable = influencesByDrawableMut,
				drawablesByInfluenceGroup = drawablesByGroupMut.mapValues { it.value.distinct() },
			)
		}

		private fun extractDepthSplitPairs(model: RigPreviewModel, presentIds: Set<String>): List<DepthSplitPair> {
			val pairs = mutableListOf<DepthSplitPair>()
			val drawableByOwnLayer = model.rig.ownLayerIdByDrawableId.entries.associate { it.value to it.key }
			val drawableByLayer = model.rig.layerIdByDrawableId.entries.associate { it.value to it.key }
			val glueById = model.rig.puppet.glues.mapNotNull { g -> g.id?.let { it to g } }.toMap()

			for (entry in model.config.rigEdits.authoringJournal) {
				when (entry["op"]?.jsonPrimitive?.contentOrNull) {
					DepthSplit.OP -> {
						val backId = entry["source"]?.jsonPrimitive?.contentOrNull ?: continue
						val frontId = entry["id"]?.jsonPrimitive?.contentOrNull ?: continue
						val glueId = entry["glue_id"]?.jsonPrimitive?.contentOrNull
						if (backId in presentIds && frontId in presentIds) {
							pairs += DepthSplitPair(backId, frontId, glueId)
						}
					}
					ArtPrimitiveJournal.OP -> {
						val depth = entry["depth"] as? JsonObject ?: continue
						val glueId = depth["glue_id"]?.jsonPrimitive?.contentOrNull
						val backLayer = depth["back"]?.jsonPrimitive?.contentOrNull
						val frontLayer = depth["front"]?.jsonPrimitive?.contentOrNull
						val weld = glueId?.let(glueById::get)
						val backId = weld?.meshA?.raw ?: backLayer?.let { drawableByOwnLayer[it] ?: drawableByLayer[it] }
						val frontId = weld?.meshB?.raw ?: frontLayer?.let { drawableByOwnLayer[it] ?: drawableByLayer[it] }
						if (backId != null && frontId != null && backId in presentIds && frontId in presentIds) {
							pairs += DepthSplitPair(backId, frontId, glueId)
						}
					}
				}
			}
			return pairs
		}
	}
}
