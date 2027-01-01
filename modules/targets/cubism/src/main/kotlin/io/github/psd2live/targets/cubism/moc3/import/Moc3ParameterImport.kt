/** Imports MOC3 parameters, combined parameter links, and cdi3 parameter group trees into RigIR. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterLink
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.targets.cubism.moc3.format.moc.ParameterType

internal fun importParameters(context: Moc3ImportContext): List<Parameter> =
	context.mocDocument.parameters.mapIndexed { parameterIndex, source ->
		Parameter(
			id = context.parameterIds[parameterIndex],
			name = context.parameterNameById[source.id] ?: source.id,
			min = source.minimumValue,
			max = source.maximumValue,
			default = source.defaultValue,
			blend = source.type == ParameterType.BLEND_SHAPE,
			repeat = source.repeats,
		)
	}

internal fun importParameterLinks(context: Moc3ImportContext): List<ParameterLink> {
	val knownParameterIds = context.parameterIds.toSet()
	return context.displayInfo?.combinedParameters.orEmpty().mapNotNull { pair ->
		val horizontalId = pair.getOrNull(0) ?: return@mapNotNull null
		val verticalId = pair.getOrNull(1) ?: return@mapNotNull null
		if (pair.size == 2 && horizontalId in knownParameterIds && verticalId in knownParameterIds) {
			ParameterLink(horizontalId, verticalId)
		} else {
			null
		}
	}
}

internal fun importParameterTree(context: Moc3ImportContext): List<ParameterNode> {
	val displayInfo = context.displayInfo ?: return emptyList()
	val parameterIds = context.parameterIds
	val knownParameterIds = parameterIds.toSet()
	val groupsByParent = displayInfo.parameterGroups.groupBy { group -> group.groupId }
	val groupIds = displayInfo.parameterGroups.mapTo(HashSet()) { group -> group.id }
	val parametersByGroup =
		displayInfo.parameters
			.filter { parameter -> parameter.id in knownParameterIds }
			.groupBy { parameter -> if (parameter.groupId in groupIds) parameter.groupId else "" }
	val visited = HashSet<String>()

	fun childrenOf(ownerGroupId: String): List<ParameterNode> =
		buildList {
			for (parameter in parametersByGroup[ownerGroupId].orEmpty()) {
				add(ParameterNode.Param(parameter.id))
			}
			for (group in groupsByParent[ownerGroupId].orEmpty()) {
				if (!visited.add(group.id)) {
					continue
				}
				add(
					ParameterNode.Group(
						id = group.id,
						name = group.name,
						open = true,
						children = childrenOf(group.id),
					),
				)
			}
		}

	val tree = childrenOf("")

	val placedParameterIds =
		buildSet {
			fun walk(nodes: List<ParameterNode>) {
				for (node in nodes) {
					when (node) {
						is ParameterNode.Param -> add(node.id)
						is ParameterNode.Group -> walk(node.children)
					}
				}
			}
			walk(tree)
		}
	val unplaced = parameterIds.filter { parameterId -> parameterId !in placedParameterIds }
	return tree + unplaced.map { parameterId -> ParameterNode.Param(parameterId) }
}
