/** Imports MOC3 render-order groups into RigIR render trees and drawable panel indices. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.RenderNode
import io.github.psd2live.format.model.RigIR

internal fun importRenderRoot(context: Moc3ImportContext): RenderGroup? {
	val mocDocument = context.mocDocument
	if (mocDocument.renderOrderGroups.isEmpty()) {
		return null
	}
	val visitedGroups = HashSet<Int>()

	fun childrenOf(groupIndex: Int): List<RenderNode> {
		val group = mocDocument.renderOrderGroups.getOrNull(groupIndex) ?: return emptyList()
		if (!visitedGroups.add(groupIndex)) {
			return emptyList()
		}
		return group.children.mapNotNull { child ->
			when (child.kind) {
				0 -> context.drawableIdsByFileIndex.getOrNull(child.index)?.let(::RenderMesh)
				1 -> {
					val part = mocDocument.parts.getOrNull(child.index) ?: return@mapNotNull null
					val partId = context.partIds.getOrNull(child.index) ?: return@mapNotNull null
					RenderGroup(
						part = partId,
						drawOrder = partStaticDrawOrder(context, part),
						children = childrenOf(child.groupIndex),
						channels = partChannelsOf(context, part, child.index),
						composite = partCompositeOf(context, part, child.index),
					)
				}
				else -> null
			}
		}
	}

	val root = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, childrenOf(0))
	val placedLeaves = ArrayList<String>()
	collectRenderLeaves(root, placedLeaves)
	val placedDrawableIds = placedLeaves.toHashSet()
	val missingLeaves =
		context.drawableIdsByFileIndex.filter { drawableId -> drawableId !in placedDrawableIds }.map(::RenderMesh)
	return if (missingLeaves.isEmpty()) {
		root
	} else {
		root.copy(children = root.children + missingLeaves)
	}
}

internal fun panelIndexesFrom(renderRoot: RenderGroup?): Map<String, Int> =
	buildMap {
		if (renderRoot != null) {
			val leaves = ArrayList<String>()
			collectRenderLeaves(renderRoot, leaves)
			leaves.asReversed().forEachIndexed { panelIndex, drawableId ->
				if (drawableId !in this) {
					put(drawableId, panelIndex)
				}
			}
		}
	}

private fun collectRenderLeaves(
	node: RenderNode,
	into: ArrayList<String>,
) {
	when (node) {
		is RenderMesh -> into.add(node.id)
		is RenderGroup -> node.children.forEach { child -> collectRenderLeaves(child, into) }
	}
}
