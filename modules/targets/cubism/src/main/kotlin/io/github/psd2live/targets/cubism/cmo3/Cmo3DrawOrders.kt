/** Renumbers fractional draw orders onto whole numbers in 0..1000 for CMO3 export. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * CMO3 stores draw orders as whole numbers, while the ruler and the inspector take fractions.
 * Renumbers every order through one increasing map onto whole numbers.
 */
internal object Cmo3DrawOrders {
	class Result(val ir: RigIR, val renumbered: List<String>)

	fun integral(ir: RigIR): Result {
		val values = sortedSetOf<Float>()
		for (mesh in ir.meshes) {
			values.add(mesh.drawOrder)
			values.addAll(keyed(mesh.channels))
			mesh.shapes.forEach { binding -> binding.shapes.forEach { form -> form?.let { values.add(it.drawOrder) } } }
		}
		for (part in ir.parts) {
			values.add(part.drawOrder.toFloat())
			values.addAll(keyed(part.channels))
			part.shapes.forEach { binding -> binding.shapes.forEach { form -> form?.let { values.add(it.drawOrder) } } }
		}
		if (values.all { it == floor(it) && it in 0f..1000f }) return Result(ir, emptyList())
		val map = renumbering(values.toList())

		val renumbered = ArrayList<String>()
		val meshes = ir.meshes.map { mesh ->
			val order = map.getValue(mesh.drawOrder)
			val channels = remap(mesh.channels, map)
			val shapes = mesh.shapes.map { binding ->
				remapForms(binding, map) { form, to ->
					if (form.drawOrder == to(form.drawOrder)) form
					else MeshShape(form.deltas, to(form.drawOrder), form.opacity, form.multiply, form.screen)
				}
			}
			if (order == mesh.drawOrder && channels === mesh.channels && shapes == mesh.shapes) mesh
			else mesh.copy(drawOrder = order, channels = channels, shapes = shapes).also { renumbered.add(mesh.name) }
		}
		val parts = ir.parts.map { part ->
			val order = map.getValue(part.drawOrder.toFloat()).toInt()
			val channels = remap(part.channels, map)
			val shapes = part.shapes.map { binding ->
				remapForms(binding, map) { form, to ->
					if (form.drawOrder == to(form.drawOrder)) form
					else PartShape(to(form.drawOrder), form.opacity, form.multiply, form.screen)
				}
			}
			if (order == part.drawOrder && channels === part.channels && shapes == part.shapes) part
			else part.copy(drawOrder = order, channels = channels, shapes = shapes).also { renumbered.add(part.name) }
		}
		return Result(ir.copy(meshes = meshes, parts = parts).withDerivedRenderRoot(), renumbered)
	}

	internal fun renumbering(sorted: List<Float>): Map<Float, Float> {
		fun preferred(value: Float) = if (value == floor(value)) value.toInt() else value.roundToInt()
		val mapped = IntArray(sorted.size)
		for ((index, value) in sorted.withIndex()) {
			val low = if (index == 0) 0 else mapped[index - 1] + 1
			val next = sorted.getOrNull(index + 1)?.let(::preferred)
			mapped[index] = if (value == floor(value)) maxOf(value.toInt(), low) else
				listOf(value.roundToInt(), floor(value).toInt(), ceil(value).toInt())
					.firstOrNull { it >= low && (next == null || it < next) } ?: maxOf(value.roundToInt(), low)
		}
		val whole = when {
			mapped.last() <= 1000 -> mapped.toList()
			sorted.size <= 1001 -> sorted.indices.toList()
			else -> sorted.map { it.roundToInt().coerceIn(0, 1000) }
		}
		return sorted.indices.associate { sorted[it] to whole[it].toFloat() }
	}

	private fun keyed(channels: Channels): List<Float> =
		channels[Channel.DRAW_ORDER]?.cells?.mapNotNull { (it.form as? ChannelValue.Scalar)?.value }.orEmpty()

	private fun remap(channels: Channels, map: Map<Float, Float>): Channels {
		val track = channels[Channel.DRAW_ORDER] ?: return channels
		if (track.cells.all { cell -> (cell.form as? ChannelValue.Scalar)?.let { map.getValue(it.value) == it.value } != false }) return channels
		val cells = track.cells.map { cell ->
			val scalar = cell.form as? ChannelValue.Scalar ?: return@map cell
			KeyCell<ChannelValue>(cell.coordinate, ChannelValue.Scalar(map.getValue(scalar.value)))
		}
		return channels + (Channel.DRAW_ORDER to KeyGrid(track.axes, cells))
	}

	private fun <T : Any> remapForms(
		binding: BlendBinding<T>,
		map: Map<Float, Float>,
		rewrite: (T, (Float) -> Float) -> T,
	): BlendBinding<T> {
		val forms = binding.shapes.map { form -> form?.let { rewrite(it, map::getValue) } }
		return if (forms.indices.all { forms[it] === binding.shapes[it] }) binding else binding.copy(shapes = forms)
	}
}
