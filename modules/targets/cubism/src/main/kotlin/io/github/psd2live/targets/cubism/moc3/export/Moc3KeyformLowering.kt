/** Interns MOC3 keyform bindings and provides helpers for lowering object keyform bundles. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.targets.cubism.KeyformBundle
import io.github.psd2live.targets.cubism.KeyformBundleResult
import io.github.psd2live.targets.cubism.OutOfSpanPolicy
import io.github.psd2live.targets.cubism.buildKeyformBundle
import io.github.psd2live.targets.cubism.internal.FormInterpolator
import io.github.psd2live.targets.cubism.moc3.format.model.KeyformBinding
import io.github.psd2live.targets.cubism.moc3.format.model.KeyformAxis as MocKeyformAxis
import io.github.psd2live.targets.cubism.moc3.format.model.Rgb as MocRgb

/** The keyform-binding pool a `.moc3` addresses every object's forms through, plus the per-object bundles. */
internal class Moc3KeyformPool(private val parameterIndexOf: (String) -> Int) {
	private val indexBySignature = LinkedHashMap<List<Pair<Int, List<Float>>>, Int>()
	private val bindings = ArrayList<KeyformBinding>()

	init {
		// Reserve index 0 for the static binding before anything else can claim it.
		intern(emptyList())
	}

	fun bindings(): List<KeyformBinding> = bindings.toList()

	fun indexOf(bundle: KeyformBundle): Int =
		intern(
			bundle.axes.map { axis -> parameterIndexOf(axis.parameter) to axis.keys.shared().toList() },
		)

	private fun intern(signature: List<Pair<Int, List<Float>>>): Int =
		indexBySignature.getOrPut(signature) {
			val index = bindings.size
			bindings.add(
				KeyformBinding(
					index,
					signature.map { (parameterIndex, keys) -> MocKeyformAxis(parameterIndex, keys.toFloatArray()) },
				),
			)
			index
		}
}

/** One object's lowered keyforms: the binding it points at and its dense cell list. */
internal class Moc3ObjectKeyforms(
	val bindingIndex: Int,
	val bundle: KeyformBundle,
) {
	val demotedChannels: List<Channel> get() = bundle.demotedChannels
}

/** Re-bundles one object and interns its binding. */
internal fun <TGeometry> lowerObjectKeyforms(
	pool: Moc3KeyformPool,
	geometryGrid: KeyGrid<TGeometry>?,
	geometryBlend: FormInterpolator<TGeometry>,
	channels: Channels,
	statics: Map<Channel, ChannelValue>,
	requireGeometry: Boolean,
): Moc3ObjectKeyforms? {
	val result =
		buildKeyformBundle(
			geometryGrid,
			geometryBlend,
			channels,
			statics,
			requireGeometry,
			OutOfSpanPolicy.DemoteChannel,
		)
	if (result !is KeyformBundleResult.Bundled) {
		return null
	}
	val bundle = result.bundle
	return Moc3ObjectKeyforms(pool.indexOf(bundle), bundle)
}

internal fun scalarOf(bundle: KeyformBundle, cellIndex: Int, channel: Channel, fallback: Float): Float =
	(bundle.cells.getOrNull(cellIndex)?.channels?.get(channel) as? ChannelValue.Scalar)?.value ?: fallback

internal fun flagOf(bundle: KeyformBundle, cellIndex: Int, channel: Channel, fallback: Boolean): Boolean =
	(bundle.cells.getOrNull(cellIndex)?.channels?.get(channel) as? ChannelValue.Flag)?.value ?: fallback

internal fun colorOf(
	bundle: KeyformBundle?,
	cellIndex: Int,
	channel: Channel,
	fallback: Rgb,
	enabled: Boolean,
): MocRgb? {
	if (!enabled) {
		return null
	}
	val value =
		(bundle?.cells?.getOrNull(cellIndex)?.channels?.get(channel) as? ChannelValue.Color)?.color ?: fallback
	return MocRgb(value.red, value.green, value.blue)
}
