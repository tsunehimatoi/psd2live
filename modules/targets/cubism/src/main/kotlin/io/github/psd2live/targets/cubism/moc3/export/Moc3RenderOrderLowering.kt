/** Lowers the RigIR render tree into flat MOC3 RenderOrderGroup records. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.RenderNode
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.moc3.format.model.RenderOrderChild
import io.github.psd2live.targets.cubism.moc3.format.model.RenderOrderGroup

internal fun lowerRenderOrder(ir: RigIR, plan: Moc3IndexPlan): List<RenderOrderGroup> {
	val groups = ArrayList<RenderOrderGroup>()

	fun allocate(group: RenderGroup): Int {
		val recordIndex = groups.size
		groups.add(RenderOrderGroup(emptyList()))
		val children = ArrayList<RenderOrderChild>(group.children.size)
		for (child: RenderNode in group.children) {
			when (child) {
				is RenderMesh -> {
					val drawableIndex = plan.drawableIndex(child.id)
					if (drawableIndex >= 0) {
						children.add(RenderOrderChild(kind = 0, index = drawableIndex, groupIndex = 0))
					}
				}
				is RenderGroup -> {
					val partIndex = plan.partIndex(child.part)
					if (partIndex >= 0) {
						val childRecord = allocate(child)
						children.add(RenderOrderChild(kind = 1, index = partIndex, groupIndex = childRecord))
					}
				}
			}
		}
		groups[recordIndex] = RenderOrderGroup(children)
		return recordIndex
	}

	allocate(ir.renderRoot)
	return groups
}
