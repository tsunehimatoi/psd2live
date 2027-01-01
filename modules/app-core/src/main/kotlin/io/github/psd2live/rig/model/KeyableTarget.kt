/** Keyform owner, channel target, and track reference descriptors for rig entities. */
package io.github.psd2live.rig.model

sealed interface KeyformOwner {
	data class Drawable(val id: DrawableId) : KeyformOwner
	data class Part(val id: PartId) : KeyformOwner
	data class Deformer(val id: DeformerId) : KeyformOwner
	data class Glue(val meshA: DrawableId, val meshB: DrawableId, val authoredId: String? = null) : KeyformOwner {
		fun matches(glue: io.github.psd2live.rig.model.Glue): Boolean = if (authoredId != null) glue.id == authoredId
			else glue.meshA == meshA && glue.meshB == meshB
	}
}

data class KeyableTarget(
	val owner: KeyformOwner,
	val channel: FormChannel,
)

sealed interface KeyformTrackRef {
	val owner: KeyformOwner

	data class Channel(val target: KeyableTarget) : KeyformTrackRef {
		override val owner: KeyformOwner get() = target.owner
	}

	data class Geometry(override val owner: KeyformOwner) : KeyformTrackRef
}

fun PuppetModel.channelGridsOf(owner: KeyformOwner): ChannelGrids? =
	when (owner) {
		is KeyformOwner.Drawable -> drawables.firstOrNull { it.id == owner.id }?.channelGrids
		is KeyformOwner.Part -> parts.firstOrNull { it.id == owner.id }?.channelGrids
		is KeyformOwner.Deformer -> deformers.firstOrNull { it.id == owner.id }?.channelGrids
		is KeyformOwner.Glue -> glues.firstOrNull { owner.matches(it) }?.channelGrids
	}
