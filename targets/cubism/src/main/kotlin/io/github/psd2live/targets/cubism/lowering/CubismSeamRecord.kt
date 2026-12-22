package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.GluePair

/**
 * Cubism-private seam vertex pair record (confined to `:targets:cubism`).
 * Never persisted in core `RigIR` or `.p2lrt`.
 */
internal data class CubismSeamPair(
	val vertexA: Int,
	val vertexB: Int,
	val weightA: Float,
	val weightB: Float,
)

/**
 * Cubism-private seam record used strictly at the `.moc3`/`.cmo3` import/export boundary.
 */
internal data class CubismSeamRecord(
	val id: String?,
	val meshA: String,
	val meshB: String,
	val pairs: List<CubismSeamPair>,
	val channels: Channels = emptyMap(),
	val intensity: Float = 1f,
	val shapes: List<BlendBinding<Float>> = emptyList(),
) {
	companion object {
		fun fromLegacyGlue(glue: Glue): CubismSeamRecord = CubismSeamRecord(
			id = glue.id,
			meshA = glue.meshA,
			meshB = glue.meshB,
			pairs = glue.pairs.map { CubismSeamPair(it.a, it.b, it.weightA, it.weightB) },
			channels = glue.channels,
			intensity = glue.intensity,
		)
	}

	fun toLegacyGlue(): Glue = Glue(
		id = id,
		meshA = meshA,
		meshB = meshB,
		pairs = pairs.map { GluePair(it.vertexA, it.vertexB, it.weightA, it.weightB) },
		channels = channels,
		intensity = intensity,
	)

	fun intensityTrack() = channels[Channel.GLUE_INTENSITY]

	fun staticIntensityOrNull(): Float? =
		if (Channel.GLUE_INTENSITY in channels || shapes.isNotEmpty()) null else intensity
}
