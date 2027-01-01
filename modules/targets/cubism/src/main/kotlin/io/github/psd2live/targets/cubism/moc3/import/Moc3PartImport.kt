/** Imports MOC3 parts, hierarchy ordering, offscreen composites, channels, and blend shapes. */
package io.github.psd2live.targets.cubism.moc3.import

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.alphaBlendOfPacked
import io.github.psd2live.targets.cubism.colorBlendOfPacked
import io.github.psd2live.targets.cubism.internal.BundledPartForm
import io.github.psd2live.targets.cubism.internal.asChannelTrack
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.moc3.format.moc.ConstantFlag
import io.github.psd2live.targets.cubism.moc3.format.model.BlendShapeTarget
import io.github.psd2live.targets.cubism.moc3.format.model.Part as MocPart

internal class Moc3ImportedParts(
	val records: List<Part>,
	val rootChildren: List<ChildRef>,
)

internal fun importParts(
	context: Moc3ImportContext,
	panelIndexByDrawable: Map<String, Int>,
): Moc3ImportedParts {
	val mocDocument = context.mocDocument
	val partIds = context.partIds
	val drawableIdsByFileIndex = context.drawableIdsByFileIndex
	val partCount = mocDocument.parts.size
	val drawOrderGroupPartIndices = drawOrderGroupPartIndices(context)

	val rangedParentIndices =
		IntArray(partCount) { partIndex ->
			val parentIndex = mocDocument.parts[partIndex].parentPartIndex
			if (parentIndex in 0 until partCount && parentIndex != partIndex) parentIndex else -1
		}

	fun reachesRoot(startIndex: Int): Boolean {
		var currentIndex = rangedParentIndices[startIndex]
		var steps = 0
		while (currentIndex != -1) {
			if (steps > partCount) {
				return false
			}
			steps++
			currentIndex = rangedParentIndices[currentIndex]
		}
		return true
	}

	val normalizedParentIndices =
		IntArray(partCount) { partIndex ->
			if (reachesRoot(partIndex)) rangedParentIndices[partIndex] else -1
		}

	val childPartIndices = HashMap<Int, MutableList<Int>>()
	val childDrawableIndices = HashMap<Int, MutableList<Int>>()
	mocDocument.parts.forEachIndexed { partIndex, _ ->
		childPartIndices.getOrPut(normalizedParentIndices[partIndex], ::mutableListOf).add(partIndex)
	}
	mocDocument.artMeshes.forEachIndexed { drawableIndex, artMesh ->
		val parentIndex = if (artMesh.parentPartIndex in 0 until partCount) artMesh.parentPartIndex else -1
		childDrawableIndices.getOrPut(parentIndex, ::mutableListOf).add(drawableIndex)
	}

	val partPanelIndexCache = HashMap<Int, Int>()

	fun partPanelIndex(partIndex: Int): Int {
		partPanelIndexCache[partIndex]?.let { cachedIndex ->
			return cachedIndex
		}
		partPanelIndexCache[partIndex] = Int.MAX_VALUE
		var minimumIndex = Int.MAX_VALUE
		for (drawableIndex in childDrawableIndices[partIndex].orEmpty()) {
			val panelIndex = panelIndexByDrawable[drawableIdsByFileIndex[drawableIndex]] ?: Int.MAX_VALUE
			if (panelIndex < minimumIndex) {
				minimumIndex = panelIndex
			}
		}
		for (childPartIndex in childPartIndices[partIndex].orEmpty()) {
			val panelIndex = partPanelIndex(childPartIndex)
			if (panelIndex < minimumIndex) {
				minimumIndex = panelIndex
			}
		}
		partPanelIndexCache[partIndex] = minimumIndex
		return minimumIndex
	}

	fun childrenOf(parentIndex: Int): List<ChildRef> {
		data class ChildEntry(val child: ChildRef, val panelIndex: Int)

		val entries = ArrayList<ChildEntry>()
		for (childPartIndex in childPartIndices[parentIndex].orEmpty()) {
			entries.add(ChildEntry(ChildRef.PartRef(partIds[childPartIndex]), partPanelIndex(childPartIndex)))
		}
		for (drawableIndex in childDrawableIndices[parentIndex].orEmpty()) {
			val drawableId = drawableIdsByFileIndex[drawableIndex]
			entries.add(
				ChildEntry(
					ChildRef.MeshRef(drawableId),
					panelIndexByDrawable[drawableId] ?: Int.MAX_VALUE,
				),
			)
		}
		return entries.sortedBy { entry -> entry.panelIndex }.map { entry -> entry.child }
	}

	val parts =
		mocDocument.parts.mapIndexed { partIndex, source ->
			val offscreenComposite = partCompositeOf(context, source, partIndex)
			val partChannels = partChannelsOf(context, source, partIndex)
			Part(
				id = partIds[partIndex],
				name = context.partNameById[source.id] ?: source.id,
				children = childrenOf(partIndex),
				visible = source.isVisible,
				sketch = false,
				selectable = true,
				groupMode =
					when {
						offscreenComposite != null -> GroupMode.ISOLATED
						partIndex in drawOrderGroupPartIndices -> GroupMode.GROUPED
						else -> GroupMode.PASS_THROUGH
					},
				drawOrder = partStaticDrawOrder(context, source),
				channels = partChannels,
				composite = offscreenComposite ?: Composite(),
				shapes = partBlendShapesOfBound(context, source, partIndex, partChannels),
			)
		}
	return Moc3ImportedParts(parts, childrenOf(-1))
}

internal fun partStaticDrawOrder(
	context: Moc3ImportContext,
	source: MocPart,
): Int {
	val binding = if (source.keyformBindingIndex > 0) context.bindingOf(source.keyformBindingIndex) else null
	val defaultCell = defaultCellIndexOf(context, binding)
	val drawOrder =
		source.drawOrderKeyforms.getOrElse(defaultCell) {
			source.drawOrderKeyforms.firstOrNull() ?: RigIR.DEFAULT_DRAW_ORDER.toFloat()
		}
	return (drawOrder + 0.001f).toInt()
}

internal fun partCompositeOf(
	context: Moc3ImportContext,
	source: MocPart,
	partIndex: Int,
): Composite? {
	val offscreen = context.offscreenByPartIndex[partIndex] ?: return null
	val staticKeyform = offscreen.keyforms.firstOrNull()
	return Composite(
		blend = colorBlendOfPacked(offscreen.blendMode),
		alphaBlend = alphaBlendOfPacked(offscreen.blendMode),
		maskedBy =
			offscreen.maskIndices.toList()
				.mapNotNull { maskIndex -> context.drawableIdsByFileIndex.getOrNull(maskIndex) },
		invertMask = offscreen.constantFlags and ConstantFlag.IS_INVERTED_MASK != 0,
		opacity = staticKeyform?.opacity ?: 1f,
		multiply = colorRgbOf(staticKeyform?.multiplyColor) ?: Rgb.White,
		screen = colorRgbOf(staticKeyform?.screenColor) ?: Rgb.Black,
	)
}

internal fun partChannelsOf(
	context: Moc3ImportContext,
	source: MocPart,
	partIndex: Int,
): Channels {
	if (source.keyformBindingIndex <= 0) {
		return emptyMap()
	}
	val offscreenKeyforms = context.offscreenByPartIndex[partIndex]?.keyforms
	val bundled =
		gridOf(context, context.bindingOf(source.keyformBindingIndex)) { gridIndex ->
			source.drawOrderKeyforms.getOrNull(gridIndex)?.let { drawOrder ->
				val offscreenKeyform = offscreenKeyforms?.getOrNull(gridIndex)
				BundledPartForm(
					drawOrder = drawOrder,
					opacity = offscreenKeyform?.opacity ?: 1f,
					multiply = colorRgbOf(offscreenKeyform?.multiplyColor) ?: Rgb.White,
					screen = colorRgbOf(offscreenKeyform?.screenColor) ?: Rgb.Black,
				)
			}
		} ?: return emptyMap()
	return channelsOf(
		Channel.DRAW_ORDER to bundled.asChannelTrack { form -> ChannelValue.Scalar(form.drawOrder) },
		Channel.OPACITY to bundled.asChannelTrack { form -> ChannelValue.Scalar(form.opacity) },
		Channel.MULTIPLY_COLOR to bundled.asChannelTrack { form -> ChannelValue.Color(form.multiply) },
		Channel.SCREEN_COLOR to bundled.asChannelTrack { form -> ChannelValue.Color(form.screen) },
	)
}

private fun partBlendShapesOfBound(
	context: Moc3ImportContext,
	source: MocPart,
	partIndex: Int,
	channelGrids: Channels,
): List<BlendBinding<PartShape>> {
	val records = context.blendRecordsByTarget[BlendShapeTarget.PART to partIndex].orEmpty()
	if (records.isEmpty()) {
		return emptyList()
	}
	return partBlendShapesOf(context, partStaticDrawOrder(context, source).toFloat(), channelGrids, records)
}

private fun drawOrderGroupPartIndices(context: Moc3ImportContext): Set<Int> =
	buildSet {
		for (group in context.mocDocument.renderOrderGroups) {
			for (child in group.children) {
				if (child.kind == 1) {
					add(child.index)
				}
			}
		}
	}
