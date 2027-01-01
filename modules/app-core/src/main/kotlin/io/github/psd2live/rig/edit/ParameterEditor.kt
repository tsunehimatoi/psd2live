/** Immutable editing helpers for rig parameters, groups, links, keys, and bezier control keys. */
package io.github.psd2live.rig.edit

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.scene.SceneBezierControls
import io.github.psd2live.rig.model.*
import kotlin.math.abs

fun PuppetModel.freshParameterId(): ParameterId {
	val existing = parameters.map { parameter -> parameter.id }.toSet()
	if (ParameterId("Param") !in existing) {
		return ParameterId("Param")
	}
	var suffix = 2
	while (ParameterId("Param$suffix") in existing) {
		suffix++
	}
	return ParameterId("Param$suffix")
}

fun PuppetModel.materializedParameterTree(): List<ParameterNode> {
	if (parameterTree.isEmpty()) {
		return parameters.map { parameter -> ParameterNode.Param(parameter.id) }
	}
	val placed = flattenParamIds(parameterTree).toSet()
	val unplaced = parameters.filter { parameter -> parameter.id !in placed }
	return if (unplaced.isEmpty()) parameterTree else parameterTree + unplaced.map { parameter -> ParameterNode.Param(parameter.id) }
}

fun PuppetModel.withParameterCreated(
	newId: ParameterId,
	name: String,
	kind: ParameterKind = ParameterKind.NORMAL,
): PuppetModel {
	if (parameters.any { parameter -> parameter.id == newId }) {
		return this
	}
	val newParameter = if (kind == ParameterKind.BLEND_SHAPE) {
		Parameter(newId, name, min = 0f, max = 1f, default = 0f, kind = kind, keys = listOf(0f, 1f))
	} else {
		Parameter(newId, name, min = -1f, max = 1f, default = 0f, kind = kind)
	}
	val newLeaf = ParameterNode.Param(newId)
	return copy(
		parameters = parameters + newParameter,
		parameterTree = listOf(newLeaf) + materializedParameterTree(),
	)
}

fun PuppetModel.withParameterRenamed(id: ParameterId, newName: String): PuppetModel {
	val trimmed = newName.trim()
	if (trimmed.isEmpty()) {
		return this
	}
	var changed = false
	val newParameters =
		parameters.map { parameter ->
			if (parameter.id == id && parameter.name != trimmed) {
				changed = true
				parameter.copy(name = trimmed)
			} else {
				parameter
			}
		}
	return if (changed) {
		copy(parameters = newParameters)
	} else {
		this
	}
}

fun PuppetModel.withParameterDeleted(id: ParameterId): PuppetModel =
	withoutParameter(id).let { if (it === this) this else it.withDerivedRenderRoot() }

fun PuppetModel.withParametersDeleted(ids: Iterable<ParameterId>, checkpoint: () -> Unit = {}): PuppetModel {
	var current = this
	for (id in ids) {
		checkpoint()
		current = current.withoutParameter(id)
	}
	checkpoint()
	return if (current === this) this else current.withDerivedRenderRoot()
}

private fun PuppetModel.withoutParameter(id: ParameterId): PuppetModel {
	val deleted = parameters.firstOrNull { parameter -> parameter.id == id } ?: return this
	val keepValue = deleted.default
	val newDrawables =
		drawables.map { drawable ->
			val collapsed =
				drawable.geometryGrid?.let { grid ->
					val next = grid.withAxisCollapsedRetainingConstant(id, keepValue, MeshDeltaInterpolator)
					if (next === grid) grid else next.nullIfZeroConstant()
				}
			val scrubbed = drawable.channelGrids.withAxisCollapsedLifting(id, keepValue)
			if (collapsed === drawable.geometryGrid && scrubbed.channelGrids === drawable.channelGrids) {
				drawable
			} else {
				drawable.copy(
					geometryGrid = collapsed,
					channelGrids = scrubbed.channelGrids,
					drawOrder = scrubbed.lifted.scalarOr(FormChannel.DRAW_ORDER, drawable.drawOrder),
					opacity = scrubbed.lifted.scalarOr(FormChannel.OPACITY, drawable.opacity),
					multiplyColor = scrubbed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, drawable.multiplyColor),
					screenColor = scrubbed.lifted.colorOr(FormChannel.SCREEN_COLOR, drawable.screenColor),
				)
			}
		}
	val newDeformers =
		deformers.map { deformer ->
			val scrubbed = deformer.channelGrids.withAxisCollapsedLifting(id, keepValue)
			when (deformer) {
				is Deformer.Warp -> {
					val sliceValue = deformer.geometryGrid?.collapseSliceValue(id, keepValue) ?: keepValue
					val collapsed = deformer.geometryGrid?.withAxisCollapsedRetainingConstant(id, keepValue, WarpLatticeInterpolator)
					val remappedBezier = remapBezierControlsOnAxisCollapse(deformer.bezierControlsByKey, id.raw, sliceValue)
					if (collapsed === deformer.geometryGrid &&
						scrubbed.channelGrids === deformer.channelGrids &&
						remappedBezier === deformer.bezierControlsByKey
					) {
						deformer
					} else {
						deformer.copy(
							geometryGrid = collapsed,
							channelGrids = scrubbed.channelGrids,
							opacity = scrubbed.lifted.scalarOr(FormChannel.OPACITY, deformer.opacity),
							multiplyColor = scrubbed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, deformer.multiplyColor),
							screenColor = scrubbed.lifted.colorOr(FormChannel.SCREEN_COLOR, deformer.screenColor),
							bezierControlsByKey = remappedBezier,
						)
					}
				}

				is Deformer.Rotation -> {
					val collapsed = deformer.geometryGrid?.withAxisCollapsedRetainingConstant(id, keepValue, RotationPivotInterpolator)
					if (collapsed === deformer.geometryGrid && scrubbed.channelGrids === deformer.channelGrids) {
						deformer
					} else {
						deformer.copy(
							geometryGrid = collapsed,
							channelGrids = scrubbed.channelGrids,
							opacity = scrubbed.lifted.scalarOr(FormChannel.OPACITY, deformer.opacity),
							multiplyColor = scrubbed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, deformer.multiplyColor),
							screenColor = scrubbed.lifted.colorOr(FormChannel.SCREEN_COLOR, deformer.screenColor),
							flipX = scrubbed.lifted.flagOr(FormChannel.FLIP_X, deformer.flipX),
							flipY = scrubbed.lifted.flagOr(FormChannel.FLIP_Y, deformer.flipY),
						)
					}
				}
			}
		}
	val newParts =
		parts.map { part ->
			val scrubbed = part.channelGrids.withAxisCollapsedLifting(id, keepValue)
			if (scrubbed.channelGrids === part.channelGrids) {
				part
			} else {
				part.copy(
					channelGrids = scrubbed.withFractionalDrawOrderKept().channelGrids,
					drawOrder = scrubbed.lifted.integralDrawOrderOrNull() ?: part.drawOrder,
					composite =
						part.composite.copy(
							opacity = scrubbed.lifted.scalarOr(FormChannel.OPACITY, part.composite.opacity),
							multiplyColor = scrubbed.lifted.colorOr(FormChannel.MULTIPLY_COLOR, part.composite.multiplyColor),
							screenColor = scrubbed.lifted.colorOr(FormChannel.SCREEN_COLOR, part.composite.screenColor),
						),
				)
			}
		}
	val newGlues =
		glues.map { glue ->
			val scrubbed = glue.channelGrids.withAxisCollapsedLifting(id, keepValue)
			if (scrubbed.channelGrids === glue.channelGrids) {
				glue
			} else {
				glue.copy(
					channelGrids = scrubbed.channelGrids,
					intensity = scrubbed.lifted.scalarOr(FormChannel.GLUE_INTENSITY, glue.intensity),
				)
			}
		}
	return copy(
		parameters = parameters.filterNot { parameter -> parameter.id == id },
		parameterLinks = parameterLinks.filterNot { link -> link.horizontal == id || link.vertical == id },
		parameterTree = removeParameterLeaf(parameterTree, id),
		drawables = newDrawables,
		deformers = newDeformers,
		parts = newParts,
		glues = newGlues,
	).withoutBlendParameter(id)
}

private fun removeParameterLeaf(nodes: List<ParameterNode>, id: ParameterId): List<ParameterNode> =
	nodes.mapNotNull { node ->
		when (node) {
			is ParameterNode.Param -> if (node.id == id) null else node
			is ParameterNode.Group -> node.copy(children = removeParameterLeaf(node.children, id))
		}
	}

fun PuppetModel.withParameterRange(id: ParameterId, min: Float, default: Float, max: Float): PuppetModel {
	val low = minOf(min, max)
	val high = maxOf(min, max)
	val clampedDefault = default.coerceIn(low, high)
	val updated =
		parameters.map { parameter ->
			if (parameter.id == id) {
				val clipped = parameter.keys?.filter { it in low..high }
				val keys = if (clipped == null || clipped.size == parameter.keys.size) parameter.keys else clipped
				parameter.copy(min = low, max = high, default = clampedDefault, keys = keys)
			} else {
				parameter
			}
		}
	if (updated == parameters) {
		return this
	}
	return copy(parameters = updated)
}

fun PuppetModel.withParameterKeys(id: ParameterId, keys: List<Float>): PuppetModel {
	val parameter = parameters.find { it.id == id } ?: return this
	val normalized = keys.distinct().sorted()
	require(normalized.all { it.isFinite() && it in parameter.min..parameter.max }) {
		"Keys must be finite and within the parameter range"
	}
	require(normalized.zipWithNext().all { (a, b) -> b - a >= EPS_SPAN }) { "Keys must remain distinct" }
	if (parameter.keys == normalized) return this
	return copy(parameters = parameters.map { if (it.id == id) it.copy(keys = normalized) else it })
}

fun PuppetModel.withParameterLink(horizontal: ParameterId, vertical: ParameterId, linked: Boolean): PuppetModel {
	if (linked) {
		if (horizontal == vertical) {
			return this
		}
		val known = parameters.filter { parameter -> parameter.id == horizontal || parameter.id == vertical }
		if (known.size != 2) {
			return this
		}
		if (known.any { it.kind == ParameterKind.BLEND_SHAPE }) {
			return this
		}
		val linkedMembers = parameterLinks.flatMap { link -> listOf(link.horizontal, link.vertical) }.toSet()
		if (horizontal in linkedMembers || vertical in linkedMembers) {
			return this
		}
		return copy(parameterLinks = parameterLinks + ParameterLink(horizontal, vertical))
			.withLinkedPairAdjacent(horizontal, vertical)
	}
	val remaining = parameterLinks.filterNot { link -> link.horizontal == horizontal && link.vertical == vertical }
	if (remaining.size == parameterLinks.size) {
		return this
	}
	return copy(parameterLinks = remaining)
}

sealed interface ParameterPanelRef {
	data class Param(val id: ParameterId) : ParameterPanelRef
	data class Group(val id: ParameterGroupId) : ParameterPanelRef
}

fun PuppetModel.freshParameterGroupId(): ParameterGroupId {
	val existing = collectGroupIds(materializedParameterTree())
	if (ParameterGroupId("ParamGroup") !in existing) {
		return ParameterGroupId("ParamGroup")
	}
	var suffix = 2
	while (ParameterGroupId("ParamGroup$suffix") in existing) {
		suffix++
	}
	return ParameterGroupId("ParamGroup$suffix")
}

fun PuppetModel.withParameterGroupCreated(
	id: ParameterGroupId,
	name: String,
	parentId: ParameterGroupId? = null,
	before: ParameterPanelRef? = null,
	initiallyOpen: Boolean = true,
): PuppetModel {
	val trimmed = name.trim()
	if (trimmed.isEmpty()) {
		return this
	}
	val tree = materializedParameterTree()
	if (id in collectGroupIds(tree)) {
		return this
	}
	if (parentId != null && findGroup(tree, parentId) == null) {
		return this
	}
	val fresh = ParameterNode.Group(id, trimmed, initiallyOpen, emptyList())
	val nextTree = insertNode(tree, ParameterPanelRef.Group(id), fresh, parentId, before) ?: return this
	return copy(parameterTree = nextTree).withParametersSyncedFromTree()
}

fun PuppetModel.withParameterGroupRenamed(id: ParameterGroupId, newName: String): PuppetModel {
	val trimmed = newName.trim()
	if (trimmed.isEmpty()) {
		return this
	}
	var changed = false
	fun rewrite(nodes: List<ParameterNode>): List<ParameterNode> =
		nodes.map { node ->
			when (node) {
				is ParameterNode.Param -> node
				is ParameterNode.Group -> {
					val children = rewrite(node.children)
					if (node.id == id && node.name != trimmed) {
						changed = true
						node.copy(name = trimmed, children = children)
					} else if (children !== node.children) {
						node.copy(children = children)
					} else {
						node
					}
				}
			}
		}
	val nextTree = rewrite(materializedParameterTree())
	return if (changed) copy(parameterTree = nextTree) else this
}

fun PuppetModel.withParameterGroupDeleted(id: ParameterGroupId): PuppetModel {
	var changed = false
	fun rewrite(nodes: List<ParameterNode>): List<ParameterNode> {
		val result = ArrayList<ParameterNode>(nodes.size)
		for (node in nodes) {
			when (node) {
				is ParameterNode.Param -> result.add(node)
				is ParameterNode.Group -> {
					if (node.id == id) {
						changed = true
						result.addAll(node.children)
					} else {
						val children = rewrite(node.children)
						result.add(if (children !== node.children) node.copy(children = children) else node)
					}
				}
			}
		}
		return if (changed || result.size != nodes.size) result else nodes
	}
	val nextTree = rewrite(materializedParameterTree())
	return if (changed) copy(parameterTree = nextTree).withParametersSyncedFromTree() else this
}

fun PuppetModel.withParameterGroupOpen(id: ParameterGroupId, open: Boolean): PuppetModel {
	var changed = false
	fun rewrite(nodes: List<ParameterNode>): List<ParameterNode> =
		nodes.map { node ->
			when (node) {
				is ParameterNode.Param -> node
				is ParameterNode.Group -> {
					val children = rewrite(node.children)
					if (node.id == id && node.initiallyOpen != open) {
						changed = true
						node.copy(initiallyOpen = open, children = children)
					} else if (children !== node.children) {
						node.copy(children = children)
					} else {
						node
					}
				}
			}
		}
	val nextTree = rewrite(materializedParameterTree())
	return if (changed) copy(parameterTree = nextTree) else this
}

fun PuppetModel.withParameterGroupLabelColor(
	id: ParameterGroupId,
	color: ParameterLabelColor,
): PuppetModel {
	var changed = false
	fun rewrite(nodes: List<ParameterNode>): List<ParameterNode> =
		nodes.map { node ->
			when (node) {
				is ParameterNode.Param -> node
				is ParameterNode.Group -> {
					val children = rewrite(node.children)
					if (node.id == id && node.labelColor != color) {
						changed = true
						node.copy(labelColor = color, children = children)
					} else if (children !== node.children) {
						node.copy(children = children)
					} else {
						node
					}
				}
			}
		}
	val nextTree = rewrite(materializedParameterTree())
	return if (changed) copy(parameterTree = nextTree) else this
}

fun PuppetModel.withParameterPanelNodeMoved(
	node: ParameterPanelRef,
	parentId: ParameterGroupId?,
	before: ParameterPanelRef?,
): PuppetModel {
	val tree = materializedParameterTree()
	val extracted = extractNode(tree, node) ?: return this
	if (parentId != null && findGroup(extracted.tree, parentId) == null) {
		return this
	}
	if (node is ParameterPanelRef.Group && parentId != null && parentId in groupSelfAndDescendants(extracted.node as ParameterNode.Group)) {
		return this
	}
	if (before == node) {
		return this
	}
	val nextTree = insertNode(extracted.tree, node, extracted.node, parentId, before) ?: return this
	if (nextTree == tree) {
		return this
	}
	var next = copy(parameterTree = nextTree).withParametersSyncedFromTree()
	if (node is ParameterPanelRef.Param) {
		val link = next.parameterLinks.firstOrNull { it.horizontal == node.id || it.vertical == node.id }
		if (link != null && !next.isLinkedPairAdjacent(link.horizontal, link.vertical)) {
			next = next.placeLinkedPairAdjacent(link.horizontal, link.vertical)
		}
	}
	return next
}

fun PuppetModel.withLinkedPairAdjacent(horizontal: ParameterId, vertical: ParameterId): PuppetModel =
	placeLinkedPairAdjacent(horizontal, vertical)

private fun PuppetModel.isLinkedPairAdjacent(horizontal: ParameterId, vertical: ParameterId): Boolean {
	val tree = materializedParameterTree()
	val parent = parentOf(tree, ParameterPanelRef.Param(horizontal))
	if (parent != parentOf(tree, ParameterPanelRef.Param(vertical))) {
		return false
	}
	val siblings = childrenOf(tree, parent)
	val horizontalIndex = siblings.indexOfFirst { it.matches(ParameterPanelRef.Param(horizontal)) }
	return horizontalIndex >= 0 &&
		siblings.getOrNull(horizontalIndex + 1)?.matches(ParameterPanelRef.Param(vertical)) == true
}

private fun PuppetModel.placeLinkedPairAdjacent(horizontal: ParameterId, vertical: ParameterId): PuppetModel {
	if (horizontal == vertical) {
		return this
	}
	val tree = materializedParameterTree()
	val horizontalParent = parentOf(tree, ParameterPanelRef.Param(horizontal))
	val siblings = childrenOf(tree, horizontalParent)
	val horizontalIndex = siblings.indexOfFirst { it.matches(ParameterPanelRef.Param(horizontal)) }
	if (horizontalIndex < 0) {
		return this
	}
	if (siblings.getOrNull(horizontalIndex + 1)?.matches(ParameterPanelRef.Param(vertical)) == true) {
		return withParametersSyncedFromTree()
	}
	val before = siblings.getOrNull(horizontalIndex + 1)?.toRef()
		?.takeUnless { it == ParameterPanelRef.Param(vertical) }
	val extracted = extractNode(tree, ParameterPanelRef.Param(vertical)) ?: return this
	val nextTree = insertNode(extracted.tree, ParameterPanelRef.Param(vertical), extracted.node, horizontalParent, before)
		?: return this
	if (nextTree == tree) {
		return withParametersSyncedFromTree()
	}
	return copy(parameterTree = nextTree).withParametersSyncedFromTree()
}

fun PuppetModel.withParametersSyncedFromTree(): PuppetModel {
	val order = flattenParamIds(materializedParameterTree())
	if (order.isEmpty()) {
		return this
	}
	val byId = parameters.associateBy { it.id }
	val ordered = order.mapNotNull { byId[it] }
	val seen = order.toSet()
	val missing = parameters.filter { it.id !in seen }
	val next = ordered + missing
	return if (next.map { it.id } == parameters.map { it.id }) this else copy(parameters = next)
}

private data class ExtractedNode(val tree: List<ParameterNode>, val node: ParameterNode)

private fun extractNode(nodes: List<ParameterNode>, ref: ParameterPanelRef): ExtractedNode? {
	fun walk(list: List<ParameterNode>): Pair<List<ParameterNode>, ParameterNode?>? {
		val result = ArrayList<ParameterNode>(list.size)
		var found: ParameterNode? = null
		for (node in list) {
			when {
				found == null && node.matches(ref) -> found = node
				node is ParameterNode.Group -> {
					val nested = walk(node.children)
					if (nested != null) {
						found = nested.second
						result.add(node.copy(children = nested.first))
					} else {
						result.add(node)
					}
				}
				else -> result.add(node)
			}
		}
		return if (found != null) result to found else null
	}
	val walked = walk(nodes) ?: return null
	return ExtractedNode(walked.first, walked.second!!)
}

private fun insertNode(
	nodes: List<ParameterNode>,
	ref: ParameterPanelRef,
	node: ParameterNode,
	parentId: ParameterGroupId?,
	before: ParameterPanelRef?,
): List<ParameterNode>? {
	if (parentId == null) {
		return nodes.withInsertedBefore(node, before)
	}
	var inserted = false
	fun rewrite(list: List<ParameterNode>): List<ParameterNode> =
		list.map { child ->
			when (child) {
				is ParameterNode.Param -> child
				is ParameterNode.Group -> {
					if (child.id == parentId) {
						inserted = true
						child.copy(children = child.children.withInsertedBefore(node, before))
					} else {
						child.copy(children = rewrite(child.children))
					}
				}
			}
		}
	val next = rewrite(nodes)
	return if (inserted) next else null
}

private fun List<ParameterNode>.withInsertedBefore(node: ParameterNode, before: ParameterPanelRef?): List<ParameterNode> {
	val result = toMutableList()
	val insertAt = before?.let { target -> result.indexOfFirst { it.matches(target) } }?.takeIf { it >= 0 } ?: result.size
	result.add(insertAt, node)
	return result
}

private fun ParameterNode.matches(ref: ParameterPanelRef): Boolean =
	when (this) {
		is ParameterNode.Param -> ref is ParameterPanelRef.Param && id == ref.id
		is ParameterNode.Group -> ref is ParameterPanelRef.Group && id == ref.id
	}

private fun ParameterNode.toRef(): ParameterPanelRef =
	when (this) {
		is ParameterNode.Param -> ParameterPanelRef.Param(id)
		is ParameterNode.Group -> ParameterPanelRef.Group(id)
	}

private fun collectGroupIds(nodes: List<ParameterNode>): Set<ParameterGroupId> {
	val ids = HashSet<ParameterGroupId>()
	fun walk(list: List<ParameterNode>) {
		for (node in list) {
			if (node is ParameterNode.Group) {
				ids.add(node.id)
				walk(node.children)
			}
		}
	}
	walk(nodes)
	return ids
}

private fun findGroup(nodes: List<ParameterNode>, id: ParameterGroupId): ParameterNode.Group? {
	for (node in nodes) {
		if (node is ParameterNode.Group) {
			if (node.id == id) {
				return node
			}
			findGroup(node.children, id)?.let { return it }
		}
	}
	return null
}

private fun groupSelfAndDescendants(group: ParameterNode.Group): Set<ParameterGroupId> {
	val ids = HashSet<ParameterGroupId>()
	fun walk(node: ParameterNode.Group) {
		ids.add(node.id)
		for (child in node.children) {
			if (child is ParameterNode.Group) {
				walk(child)
			}
		}
	}
	walk(group)
	return ids
}

private fun parentOf(nodes: List<ParameterNode>, ref: ParameterPanelRef): ParameterGroupId? {
	fun walk(list: List<ParameterNode>, parent: ParameterGroupId?): ParameterGroupId? {
		for (node in list) {
			if (node.matches(ref)) {
				return parent
			}
			if (node is ParameterNode.Group) {
				walk(node.children, node.id)?.let { return it }
			}
		}
		return null
	}
	return walk(nodes, null)
}

private fun childrenOf(nodes: List<ParameterNode>, parentId: ParameterGroupId?): List<ParameterNode> {
	if (parentId == null) {
		return nodes
	}
	return findGroup(nodes, parentId)?.children.orEmpty()
}

fun canonicalBezierCoordinateKey(coordinate: Map<String, Float>): String =
	coordinate.toSortedMap().entries.joinToString(",") { (k, v) -> "$k=${if (v == 0f) 0f else v}" }

fun parseBezierCoordinateKey(rawKey: String): Map<String, Float>? {
	if (rawKey.isEmpty()) return emptyMap()
	val out = LinkedHashMap<String, Float>()
	for (part in rawKey.split(',')) {
		val idx = part.indexOf('=')
		if (idx <= 0) return null
		val key = part.substring(0, idx)
		val value = part.substring(idx + 1).toFloatOrNull() ?: return null
		out[key] = if (value == 0f) 0f else value
	}
	return out
}

fun <TForm> KeyformGrid<TForm>.collapseSliceValue(parameterId: ParameterId, keepKeyValue: Float): Float {
	val axisIndex = axisIndexOf(parameterId)
	if (axisIndex < 0) return keepKeyValue
	val keys = axes[axisIndex].keys
	if (keys.isEmpty()) return keepKeyValue
	val exactOrClamped =
		!isDense ||
			keys.size < 2 ||
			!keepKeyValue.isFinite() ||
			keyIndexAt(parameterId, keepKeyValue) >= 0 ||
			keepKeyValue <= keys.first() + EPS_KEY ||
			keepKeyValue >= keys.last() - EPS_KEY
	if (!exactOrClamped) return keepKeyValue
	var bestIndex = 0
	var bestDist = abs(keys[0] - keepKeyValue)
	for (i in 1 until keys.size) {
		val dist = abs(keys[i] - keepKeyValue)
		if (dist < bestDist) {
			bestDist = dist
			bestIndex = i
		}
	}
	return keys[bestIndex]
}

fun remapBezierControlsOnAxisCollapse(
	controlsByKey: Map<String, SceneBezierControls>,
	parameterId: String,
	keepValue: Float,
): Map<String, SceneBezierControls> {
	if (controlsByKey.isEmpty()) return controlsByKey
	var touched = false
	val untouched = LinkedHashMap<String, SceneBezierControls>(controlsByKey.size)
	val remappedFromParam = LinkedHashMap<String, SceneBezierControls>()
	for ((rawKey, ctrl) in controlsByKey) {
		val parsed = parseBezierCoordinateKey(rawKey)
		if (parsed == null) {
			untouched[rawKey] = ctrl
			continue
		}
		val paramVal = parsed[parameterId]
		if (paramVal == null) {
			val normKey = canonicalBezierCoordinateKey(parsed)
			if (normKey != rawKey) touched = true
			untouched[normKey] = ctrl
		} else {
			touched = true
			if (abs(paramVal - keepValue) < EPS_KEY) {
				val stripped = canonicalBezierCoordinateKey(parsed - parameterId)
				remappedFromParam[stripped] = ctrl
			}
		}
	}
	if (!touched) return controlsByKey
	untouched.putAll(remappedFromParam)
	return untouched
}

fun pruneBezierControlsForRemovedKey(
	controlsByKey: Map<String, SceneBezierControls>,
	parameterId: String,
	removedKeyValue: Float,
): Map<String, SceneBezierControls> {
	if (controlsByKey.isEmpty()) return controlsByKey
	var removedAny = false
	val kept = LinkedHashMap<String, SceneBezierControls>(controlsByKey.size)
	for ((rawKey, ctrl) in controlsByKey) {
		val parsed = parseBezierCoordinateKey(rawKey)
		val paramVal = parsed?.get(parameterId)
		if (paramVal != null && abs(paramVal - removedKeyValue) < EPS_KEY) {
			removedAny = true
		} else {
			kept[rawKey] = ctrl
		}
	}
	return if (removedAny) kept else controlsByKey
}

fun flattenParamIds(nodes: List<ParameterNode>): List<ParameterId> {
	val ids = ArrayList<ParameterId>()
	fun walk(list: List<ParameterNode>) {
		for (node in list) {
			when (node) {
				is ParameterNode.Param -> ids.add(node.id)
				is ParameterNode.Group -> walk(node.children)
			}
		}
	}
	walk(nodes)
	return ids
}
