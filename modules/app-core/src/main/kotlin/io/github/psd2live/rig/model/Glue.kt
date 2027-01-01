/** Glue binding model linking paired vertices between two drawable meshes. */
package io.github.psd2live.rig.model

class GluePair(
	val indexA: Int,
	val indexB: Int,
	val weightA: Float,
	val weightB: Float,
)

class Glue(
	val meshA: DrawableId,
	val meshB: DrawableId,
	val pairs: List<GluePair>,
	val channelGrids: ChannelGrids = ChannelGrids.Empty,
	val intensity: Float = 1f,
	val id: String? = null,
) {
	fun copy(
		meshA: DrawableId = this.meshA,
		meshB: DrawableId = this.meshB,
		pairs: List<GluePair> = this.pairs,
		channelGrids: ChannelGrids = this.channelGrids,
		intensity: Float = this.intensity,
		id: String? = this.id,
	): Glue = Glue(meshA, meshB, pairs, channelGrids, intensity, id)
}
