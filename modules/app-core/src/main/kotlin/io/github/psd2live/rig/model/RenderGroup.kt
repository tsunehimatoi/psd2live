/** Render tree node types (RenderNode, RenderDrawable, RenderGroup) used for ordered draw traversal. */
package io.github.psd2live.rig.model

sealed interface RenderNode

data class RenderDrawable(val id: DrawableId) : RenderNode

data class RenderGroup(
	val partId: PartId?,
	val drawOrder: Int,
	val children: List<RenderNode>,
	val channelGrids: ChannelGrids = ChannelGrids.Empty,
	val composite: PartComposite? = null,
) : RenderNode
