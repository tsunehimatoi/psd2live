/** Pure hierarchy tree model: compacted chains, search filtering, flattening, and selection helpers. */
package io.github.psd2live.ui.views

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel

internal const val TREE_ROW_HEIGHT_DP = 20
internal const val TREE_INDENT_STEP_DP = 14
internal const val TREE_BASE_PADDING_DP = 4
/** Horizontal center of the type icon: 1.dp leading spacer + half of [TREE_ICON_SIZE_DP]. */
internal const val TREE_DOT_OFFSET_DP = 7
internal const val TREE_ICON_SIZE_DP = 12
internal const val TREE_CHEVRON_WIDTH_DP = 10

internal enum class HierarchyIconKind { WARP, ROTATION, BONE, SURFACE_SLICE }

internal fun deformerIconKind(deformer: Deformer): HierarchyIconKind =
	if (deformer is Deformer.Warp) HierarchyIconKind.WARP else HierarchyIconKind.ROTATION

internal data class CompactedDeformerChain(
	val deformers: List<Deformer>,
) {
	val head: Deformer get() = deformers.first()
	val tail: Deformer get() = deformers.last()
	val displayName: String get() = deformers.joinToString("\\") { it.name }
}

/** Effective parent after applying workspace reparent overrides (`null` = root). */
internal fun effectiveParent(id: String, defaultParent: String?, overrides: Map<String, String?>): String? =
	if (overrides.containsKey(id)) overrides[id] else defaultParent

/**
 * Precomputed hierarchy search filter.
 * - [query]: trimmed search text used for substring highlighting
 * - [matchedIds]: name matches
 * - [visibleIds]: matches + ancestors (path) + descendants of matches (context under a hit)
 * - [expandIds]: nodes that must be expanded so matches remain reachable
 */
internal data class HierarchySearchFilter(
	val active: Boolean,
	val query: String,
	val matchedIds: Set<String>,
	val visibleIds: Set<String>,
	val expandIds: Set<String>,
) {
	fun isVisible(id: String): Boolean = !active || id in visibleIds
	fun isMatch(id: String): Boolean = active && id in matchedIds
	fun isChainVisible(chain: CompactedDeformerChain): Boolean =
		!active || chain.deformers.any { it.id.raw in visibleIds }

	companion object {
		val Inactive = HierarchySearchFilter(
			active = false,
			query = "",
			matchedIds = emptySet(),
			visibleIds = emptySet(),
			expandIds = emptySet(),
		)
	}
}

internal fun buildHierarchyChildrenMaps(
	deformers: List<Deformer>,
	drawables: List<Drawable>,
	overrides: Map<String, String?>,
): Pair<Map<String?, List<Deformer>>, Map<String?, List<Drawable>>> {
	val deformerChildren = deformers.groupBy { d ->
		effectiveParent(d.id.raw, d.parent?.raw, overrides)
	}
	val drawableChildren = drawables.groupBy { d ->
		effectiveParent(d.id.raw, d.parentDeformerId?.raw, overrides)
	}
	return deformerChildren to drawableChildren
}

internal fun buildHierarchySearchFilter(
	queryRaw: String,
	deformers: List<Deformer>,
	drawables: List<Drawable>,
	deformerChildren: Map<String?, List<Deformer>>,
	drawableChildren: Map<String?, List<Drawable>>,
	overrides: Map<String, String?>,
	bones: List<Bone> = emptyList(),
	boneChildren: Map<String?, List<Bone>> = emptyMap(),
): HierarchySearchFilter {
	val query = queryRaw.trim()
	if (query.isEmpty()) return HierarchySearchFilter.Inactive

	val deformerById = deformers.associateBy { it.id.raw }
	val drawableById = drawables.associateBy { it.id.raw }
	val boneById = bones.associateBy { it.id.raw }

	val matched = linkedSetOf<String>()
	for (d in deformers) {
		if (d.name.contains(query, ignoreCase = true)) matched += d.id.raw
	}
	for (b in bones) {
		if (b.name.contains(query, ignoreCase = true)) matched += b.id.raw
	}
	for (d in drawables) {
		if (d.name.contains(query, ignoreCase = true)) matched += d.id.raw
	}
	if (matched.isEmpty()) {
		return HierarchySearchFilter(
			active = true,
			query = query,
			matchedIds = emptySet(),
			visibleIds = emptySet(),
			expandIds = emptySet(),
		)
	}

	fun parentOf(id: String): String? {
		deformerById[id]?.let { return effectiveParent(id, it.parent?.raw, overrides) }
		boneById[id]?.let { return it.parent }
		drawableById[id]?.let { return effectiveParent(id, it.parentDeformerId?.raw, overrides) }
		return null
	}

	val visible = matched.toMutableSet()
	val expand = linkedSetOf<String>()

	for (id in matched) {
		var parent = parentOf(id)
		val seen = mutableSetOf<String>()
		while (parent != null && seen.add(parent)) {
			visible += parent
			expand += parent
			parent = parentOf(parent)
		}
	}

	fun addDescendants(id: String) {
		for (child in deformerChildren[id].orEmpty()) {
			val childId = child.id.raw
			if (visible.add(childId)) addDescendants(childId)
		}
		for (child in boneChildren[id].orEmpty()) {
			val childId = child.id.raw
			if (visible.add(childId)) addDescendants(childId)
		}
		for (child in drawableChildren[id].orEmpty()) {
			visible += child.id.raw
		}
	}

	for (id in matched) {
		if (id in deformerById || id in boneById) {
			val hasKids = deformerChildren[id].orEmpty().isNotEmpty() ||
				boneChildren[id].orEmpty().isNotEmpty() ||
				drawableChildren[id].orEmpty().isNotEmpty()
			if (hasKids) expand += id
			addDescendants(id)
		}
	}

	return HierarchySearchFilter(
		active = true,
		query = query,
		matchedIds = matched,
		visibleIds = visible,
		expandIds = expand,
	)
}

internal fun resolveCompactedChain(
	start: Deformer,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	drawableChildrenMap: Map<String?, List<Drawable>>,
	boneChildrenMap: Map<String?, List<Bone>> = emptyMap(),
	compact: Boolean = true,
): CompactedDeformerChain {
	if (!compact) return CompactedDeformerChain(listOf(start))
	val list = mutableListOf(start)
	var current = start
	while (true) {
		val cDefs = deformerChildrenMap[current.id.raw].orEmpty()
		val cDraws = drawableChildrenMap[current.id.raw].orEmpty()
		val cBones = boneChildrenMap[current.id.raw].orEmpty()
		if (cDefs.size == 1 && cDraws.isEmpty() && cBones.isEmpty()) {
			val next = cDefs.first()
			list.add(next)
			current = next
		} else {
			break
		}
	}
	return CompactedDeformerChain(list)
}

/** Computes inverted mesh-layer selection within [orderedLayerIds]. */
internal fun invertHierarchyLayerSelection(
	orderedLayerIds: List<String>,
	currentSelectedIds: Set<String>,
): List<String> = orderedLayerIds.filter { it !in currentSelectedIds }

/** Steps to the previous (-1) or next (+1) item in [orderedIds] relative to [currentId]. */
internal fun stepHierarchyOrderedId(
	orderedIds: List<String>,
	currentId: String?,
	delta: Int,
): String? {
	if (orderedIds.isEmpty() || delta == 0) return null
	val idx = if (currentId == null) -1 else orderedIds.indexOf(currentId)
	val targetIdx = when {
		idx < 0 -> if (delta > 0) 0 else orderedIds.lastIndex
		else -> (idx + delta).coerceIn(0, orderedIds.lastIndex)
	}
	return orderedIds[targetIdx]
}

internal fun isDescendantOf(
	deformerId: String,
	potentialAncestorId: String,
	deformers: List<Deformer>,
	parentOverrides: Map<String, String?>,
): Boolean {
	var current: String? = deformerId
	val deformerById = deformers.associateBy { it.id.raw }
	val visited = mutableSetOf<String>()
	while (current != null) {
		if (current == potentialAncestorId) return true
		if (!visited.add(current)) break
		current = parentOverrides[current] ?: deformerById[current]?.parent?.raw
	}
	return false
}

/** Selection ID for a drawable row: its own layer ID unless it is a see-through copy. */
internal fun drawableSelectId(model: RigPreviewModel, drawable: Drawable): String {
	val dId = drawable.id.raw
	val isCopy = dId in model.rig.seeThroughCopies
	val ownLayerId = model.rig.ownLayerIdByDrawableId[dId]
	return (if (isCopy) null else ownLayerId) ?: dId
}

internal data class ItemLayoutInfo(
	val id: String,
	val targetId: String,
	/** Specific item to select on click (compact-chain segment or layer). */
	val selectId: String,
	val name: String,
	val isDeformer: Boolean,
	val currentParentId: String?,
	val top: Float,
	val bottom: Float,
	/** The rig object a drag reparents: a mesh row's drawable, whose ID can differ from its layer's. */
	val objectId: String = id,
	val isAttached: () -> Boolean = { true },
)

internal fun Collection<ItemLayoutInfo>.hierarchyRowAt(y: Float, includeRoot: Boolean = false): ItemLayoutInfo? =
	firstOrNull { (includeRoot || it.id != "ROOT") && y >= it.top && y < it.bottom && it.isAttached() }

internal fun selectHierarchyItem(
	viewModel: PSD2LiveViewModel,
	state: PSD2LiveState,
	item: ItemLayoutInfo,
	orderedLayers: List<String>,
	additive: Boolean,
	subtractive: Boolean,
	toggle: Boolean,
) {
	if (item.isDeformer) {
		if (additive || subtractive || toggle) return
		viewModel.selectDeformer(item.selectId.takeUnless { state.selectedDeformerId == it })
	} else when {
		subtractive -> viewModel.selectLayer(item.selectId, subtractive = true)
		additive -> viewModel.selectLayerRange(orderedLayers, item.selectId)
		toggle -> viewModel.toggleLayerSelection(item.selectId)
		state.selectedLayerId == item.selectId && state.selectedLayerIds.size <= 1 -> viewModel.selectLayer(null)
		else -> viewModel.selectLayer(item.selectId)
	}
}

internal sealed class HierarchyFlatRow {
	abstract val rowKey: String

	data class DeformerRow(
		override val rowKey: String,
		val chain: CompactedDeformerChain,
		val depth: Int,
		val isLastChild: Boolean,
		val ancestorHasNextSibling: List<Boolean>,
		val ancestorPathActive: List<Boolean>,
		val hasSelectedSiblingBelow: Boolean,
		val isExpanded: Boolean,
		val hasChildren: Boolean,
	) : HierarchyFlatRow()

	data class BoneRow(
		override val rowKey: String,
		val bone: Bone,
		val depth: Int,
		val isExpanded: Boolean,
		val hasChildren: Boolean,
	) : HierarchyFlatRow()

	data class DrawableRow(
		override val rowKey: String,
		val drawable: Drawable,
		val depth: Int,
		val isLastChild: Boolean,
		val ancestorHasNextSibling: List<Boolean>,
		val ancestorPathActive: List<Boolean>,
		val hasSelectedSiblingBelow: Boolean,
	) : HierarchyFlatRow()
}

internal data class HierarchyBoneRowSummary(
	val boneId: String,
	val depth: Int,
	val hasChildren: Boolean,
)

internal fun indexBoneChildrenByParent(
	bones: List<Bone>,
	knownDeformerIds: Set<String>,
): Map<String?, List<Bone>> {
	if (bones.isEmpty()) return emptyMap()
	val knownBoneIds = bones.mapTo(HashSet()) { it.id.raw }
	val map = LinkedHashMap<String?, MutableList<Bone>>()
	for (bone in bones) {
		val parentKey = bone.parent?.takeIf { it != bone.id.raw && (it in knownDeformerIds || it in knownBoneIds) }
		map.getOrPut(parentKey) { ArrayList() }.add(bone)
	}
	return map
}

internal fun flattenBoneSubtree(
	roots: List<Bone>,
	boneChildrenMap: Map<String?, List<Bone>>,
	expandedMap: Map<String, Boolean>,
	baseDepth: Int,
	isVisible: (String) -> Boolean = { true },
	visitedBones: MutableSet<String> = HashSet(),
): List<HierarchyBoneRowSummary> {
	val out = ArrayList<HierarchyBoneRowSummary>()
	fun visit(bone: Bone, depth: Int) {
		val bId = bone.id.raw
		if (!isVisible(bId) || !visitedBones.add(bId)) return
		val children = boneChildrenMap[bId].orEmpty()
		val visibleChildren = children.filter { isVisible(it.id.raw) }
		val hasChildren = children.isNotEmpty()
		val isExpanded = expandedMap[bId] != false
		out.add(HierarchyBoneRowSummary(boneId = bId, depth = depth, hasChildren = hasChildren))
		if (isExpanded && visibleChildren.isNotEmpty()) {
			for (child in visibleChildren) visit(child, depth + 1)
		}
	}
	for (root in roots) visit(root, baseDepth)
	return out
}

internal class HierarchyFlatData(
	val rows: List<HierarchyFlatRow>,
	val orderedMeshSelectIds: List<String>,
	val flatMeshObjectIds: List<String>,
	val drawableFlatIndexById: Map<String, Int>,
	val layoutStamp: Int,
)

internal fun buildHierarchyFlatData(
	rootChains: List<CompactedDeformerChain>,
	rootBones: List<Bone>,
	rootDrawables: List<Drawable>,
	childChainsByTailId: Map<String, List<CompactedDeformerChain>>,
	boneChildrenMap: Map<String?, List<Bone>>,
	drawableChildrenMap: Map<String?, List<Drawable>>,
	expandedMap: Map<String, Boolean>,
	managedBoneDeformers: Set<Any>,
	searchFilter: HierarchySearchFilter,
	selectedDeformerId: String?,
	selectedAncestorDeformerIds: Set<String>,
	selectedDrawableIds: Set<String>,
	model: RigPreviewModel,
): HierarchyFlatData {
	val rows = ArrayList<HierarchyFlatRow>(rootChains.size + rootBones.size + rootDrawables.size + 32)
	val orderedMeshSelectIds = ArrayList<String>()
	val seenSelectIds = HashSet<String>()
	val flatMeshObjectIds = ArrayList<String>()
	val drawableFlatIndexById = HashMap<String, Int>()
	val usedRowKeys = HashSet<String>()
	val visitedTails = HashSet<String>()
	val visitedBones = HashSet<String>()
	var stamp = 17

	fun uniqueKey(base: String): String {
		if (usedRowKeys.add(base)) return base
		var suffix = 2
		while (!usedRowKeys.add("$base#$suffix")) suffix++
		return "$base#$suffix"
	}

	lateinit var appendChainRef: (
		CompactedDeformerChain, Int, Boolean, List<Boolean>, List<Boolean>, Boolean,
	) -> Unit
	lateinit var appendDrawableRef: (
		Drawable, Int, Boolean, List<Boolean>, List<Boolean>, Boolean,
	) -> Unit

	fun appendBone(bone: Bone, depth: Int) {
		val bId = bone.id.raw
		if (searchFilter.active && !searchFilter.isVisible(bId)) return
		if (!visitedBones.add(bId)) return
		val childChains = childChainsByTailId[bId].orEmpty()
		val childBones = boneChildrenMap[bId].orEmpty()
		val childDrawables = drawableChildrenMap[bId].orEmpty()
		val hasChildren = childChains.isNotEmpty() || childBones.isNotEmpty() || childDrawables.isNotEmpty()
		val isExpanded = expandedMap[bId] ?: true
		val key = uniqueKey("bone:$bId")
		rows.add(
			HierarchyFlatRow.BoneRow(
				rowKey = key,
				bone = bone,
				depth = depth,
				isExpanded = isExpanded,
				hasChildren = hasChildren,
			),
		)
		stamp = stamp * 31 + key.hashCode() * 3 + (if (isExpanded) 1 else 0)
		if (isExpanded && hasChildren) {
			val visibleChildChains = if (searchFilter.active) childChains.filter { searchFilter.isChainVisible(it) } else childChains
			val visibleChildBones = if (searchFilter.active) childBones.filter { searchFilter.isVisible(it.id.raw) } else childBones
			val visibleChildDrawables = if (searchFilter.active) childDrawables.filter { searchFilter.isVisible(it.id.raw) } else childDrawables
			for ((cIndex, childChain) in visibleChildChains.withIndex()) {
				val isLast = cIndex == visibleChildChains.lastIndex && visibleChildBones.isEmpty() && visibleChildDrawables.isEmpty()
				appendChainRef(childChain, depth + 1, isLast, emptyList(), emptyList(), false)
			}
			for (child in visibleChildBones) appendBone(child, depth + 1)
			for ((dIndex, childDrawable) in visibleChildDrawables.withIndex()) {
				val isLast = dIndex == visibleChildDrawables.lastIndex
				appendDrawableRef(childDrawable, depth + 1, isLast, emptyList(), emptyList(), false)
			}
		}
	}

	fun appendDrawable(
		drawable: Drawable,
		depth: Int,
		isLastChild: Boolean,
		ancestorHasNextSibling: List<Boolean>,
		ancestorPathActive: List<Boolean>,
		hasSelectedSiblingBelow: Boolean,
	) {
		val dId = drawable.id.raw
		if (searchFilter.active && !searchFilter.isVisible(dId)) return
		val idx = rows.size
		val key = uniqueKey("draw:$dId")
		rows.add(
			HierarchyFlatRow.DrawableRow(
				rowKey = key,
				drawable = drawable,
				depth = depth,
				isLastChild = isLastChild,
				ancestorHasNextSibling = ancestorHasNextSibling,
				ancestorPathActive = ancestorPathActive,
				hasSelectedSiblingBelow = hasSelectedSiblingBelow,
			),
		)
		drawableFlatIndexById.putIfAbsent(dId, idx)
		flatMeshObjectIds.add(dId)
		val selectId = drawableSelectId(model, drawable)
		if (seenSelectIds.add(selectId)) orderedMeshSelectIds.add(selectId)
		stamp = stamp * 31 + key.hashCode()
	}

	fun appendChain(
		chain: CompactedDeformerChain,
		depth: Int,
		isLastChild: Boolean,
		ancestorHasNextSibling: List<Boolean>,
		ancestorPathActive: List<Boolean>,
		hasSelectedSiblingBelow: Boolean,
	) {
		if (!searchFilter.isChainVisible(chain)) return
		val headId = chain.head.id.raw
		val tailId = chain.tail.id.raw
		if (!visitedTails.add(tailId)) return
		val managed = managedBoneDeformers.isNotEmpty() && chain.deformers.any { (it.id as Any) in managedBoneDeformers }
		val isExpanded = expandedMap[headId] ?: (!managed || searchFilter.active)
		val childChains = childChainsByTailId[tailId].orEmpty()
		val childBones = chain.deformers.flatMap { boneChildrenMap[it.id.raw].orEmpty() }
		val childDrawables = drawableChildrenMap[tailId].orEmpty()
		val hasChildren = childChains.isNotEmpty() || childBones.isNotEmpty() || childDrawables.isNotEmpty()
		val key = uniqueKey("def:$headId:$tailId")
		rows.add(
			HierarchyFlatRow.DeformerRow(
				rowKey = key,
				chain = chain,
				depth = depth,
				isLastChild = isLastChild,
				ancestorHasNextSibling = ancestorHasNextSibling,
				ancestorPathActive = ancestorPathActive,
				hasSelectedSiblingBelow = hasSelectedSiblingBelow,
				isExpanded = isExpanded,
				hasChildren = hasChildren,
			),
		)
		stamp = stamp * 31 + key.hashCode() * 3 + (if (isExpanded) 1 else 0)

		if (isExpanded && hasChildren) {
			val visibleChildChains = if (searchFilter.active) {
				childChains.filter { searchFilter.isChainVisible(it) }
			} else {
				childChains
			}
			val visibleChildBones = if (searchFilter.active) {
				childBones.filter { searchFilter.isVisible(it.id.raw) }
			} else {
				childBones
			}
			val visibleChildDrawables = if (searchFilter.active) {
				childDrawables.filter { searchFilter.isVisible(it.id.raw) }
			} else {
				childDrawables
			}
			val chainOnPath = BooleanArray(visibleChildChains.size) { idx ->
				visibleChildChains[idx].deformers.any {
					it.id.raw == selectedDeformerId || it.id.raw in selectedAncestorDeformerIds
				}
			}
			val drawableOnPath = BooleanArray(visibleChildDrawables.size) { idx ->
				visibleChildDrawables[idx].id.raw in selectedDrawableIds
			}
			val anyDrawableOnPath = drawableOnPath.any { it }

			for ((cIndex, childChain) in visibleChildChains.withIndex()) {
				val isLast = (cIndex == visibleChildChains.lastIndex && visibleChildBones.isEmpty() && visibleChildDrawables.isEmpty())
				var laterSelected = anyDrawableOnPath
				if (!laterSelected) {
					for (k in (cIndex + 1) until chainOnPath.size) {
						if (chainOnPath[k]) {
							laterSelected = true
							break
						}
					}
				}
				val nextAncestors = ancestorHasNextSibling + (!isLast)
				val nextActivePath = ancestorPathActive + laterSelected
				appendChain(
					chain = childChain,
					depth = depth + 1,
					isLastChild = isLast,
					ancestorHasNextSibling = nextAncestors,
					ancestorPathActive = nextActivePath,
					hasSelectedSiblingBelow = laterSelected,
				)
			}
			for (childBone in visibleChildBones) {
				appendBone(childBone, depth + 1)
			}
			for ((dIndex, childDrawable) in visibleChildDrawables.withIndex()) {
				val isLast = (dIndex == visibleChildDrawables.lastIndex)
				var laterSelected = false
				for (k in (dIndex + 1) until drawableOnPath.size) {
					if (drawableOnPath[k]) {
						laterSelected = true
						break
					}
				}
				val nextAncestors = ancestorHasNextSibling + (!isLast)
				val nextActivePath = ancestorPathActive + laterSelected
				appendDrawable(
					drawable = childDrawable,
					depth = depth + 1,
					isLastChild = isLast,
					ancestorHasNextSibling = nextAncestors,
					ancestorPathActive = nextActivePath,
					hasSelectedSiblingBelow = laterSelected,
				)
			}
		}
	}

	appendChainRef = ::appendChain
	appendDrawableRef = ::appendDrawable

	val visibleRootChains = if (searchFilter.active) rootChains.filter { searchFilter.isChainVisible(it) } else rootChains
	val visibleRootBones = if (searchFilter.active) rootBones.filter { searchFilter.isVisible(it.id.raw) } else rootBones
	val visibleRootDrawables = if (searchFilter.active) rootDrawables.filter { searchFilter.isVisible(it.id.raw) } else rootDrawables
	for ((index, chain) in visibleRootChains.withIndex()) {
		val isLast = index == visibleRootChains.lastIndex && visibleRootBones.isEmpty() && visibleRootDrawables.isEmpty()
		appendChain(
			chain = chain,
			depth = 0,
			isLastChild = isLast,
			ancestorHasNextSibling = emptyList(),
			ancestorPathActive = emptyList(),
			hasSelectedSiblingBelow = false,
		)
	}
	for (bone in visibleRootBones) {
		appendBone(bone, depth = 0)
	}
	for ((index, drawable) in visibleRootDrawables.withIndex()) {
		val isLast = index == visibleRootDrawables.lastIndex
		appendDrawable(
			drawable = drawable,
			depth = 0,
			isLastChild = isLast,
			ancestorHasNextSibling = emptyList(),
			ancestorPathActive = emptyList(),
			hasSelectedSiblingBelow = false,
		)
	}

	return HierarchyFlatData(
		rows = rows,
		orderedMeshSelectIds = orderedMeshSelectIds,
		flatMeshObjectIds = flatMeshObjectIds,
		drawableFlatIndexById = drawableFlatIndexById,
		layoutStamp = stamp,
	)
}
