/** Evaluates per-mesh multiply/screen colors and per-part composite values from [RigIR] channels. */
package io.github.psd2live.format.compile.render

import io.github.psd2live.format.model.*

/**
 * Multiply and screen colors of each mesh at a pose, and what each part's group composites with, evaluated
 * from the IR the way the editor evaluates channels: a keyed channel replaces the static value, interpolating
 * over its grid (values within 0.001 of a key take it, a missing cell of a sparse grid counts as zero), and
 * blend shapes move it toward their value by their weight from the value at the default pose.
 */
public class IrColors(private val ir: RigIR) {
	public class MeshColor(public val multiply: Rgb, public val screen: Rgb)

	/**
	 * A part at a pose: the draw order its group sorts by among its siblings (its draw-order channel and blend
	 * shapes over its static order), and the opacity (0..1), multiply and screen colors its isolated group
	 * composites with (the render group's channels over the group's composite; a part without an isolated
	 * group keeps its composite's statics).
	 */
	public class PartComposite(public val drawOrder: Float, public val opacity: Float, public val multiply: Rgb, public val screen: Rgb)

	private val parameters = ir.parameters.associateBy { it.id }

	/** The render group of each isolated part. */
	private val isolated: Map<String, RenderGroup> = HashMap<String, RenderGroup>().also { out ->
		fun walk(group: RenderGroup) {
			val part = group.part
			if (part != null && group.composite != null) out[part] = group
			for (child in group.children) if (child is RenderGroup) walk(child)
		}
		walk(ir.renderRoot)
	}

	private fun value(values: Map<String, Float>, id: String): Float {
		val p = parameters[id] ?: return 0f
		val v = values[id]?.takeIf { it.isFinite() } ?: p.default
		if (p.repeat && p.max > p.min && (v < p.min || v > p.max)) return ((v - p.min).mod(p.max - p.min)) + p.min
		return v.coerceIn(minOf(p.min, p.max), maxOf(p.min, p.max))
	}

	/** The bracketing keys of [keys] at [v] and the weight of the upper one; [snap] takes keys within 0.001. */
	private fun span(keys: Floats, v0: Float, snap: Boolean): Triple<Int, Int, Float> {
		var v = v0
		if (snap) for (i in 0 until keys.size) if (kotlin.math.abs(v - keys[i]) < 0.001f) { v = keys[i]; break }
		val last = keys.size - 1
		if (last == 0 || v <= keys[0]) return Triple(0, 0, 0f)
		if (v >= keys[last]) return Triple(last, last, 0f)
		var j = 0
		while (j + 1 < last && keys[j + 1] <= v) j++
		val width = keys[j + 1] - keys[j]
		return Triple(j, j + 1, if (width > 0f) (v - keys[j]) / width else 0f)
	}

	/** Calls [cell] with each cell [grid] mixes at [values] and its weight. */
	private inline fun mixed(grid: KeyGrid<ChannelValue>, values: Map<String, Float>, cell: (ChannelValue, Float) -> Unit) {
		if (grid.axes.isEmpty()) {
			grid.cells.firstOrNull()?.let { cell(it.form, 1f) }
			return
		}
		val spans = grid.axes.map { span(it.keys, value(values, it.parameter), snap = true) }
		val cells = grid.cells.associateBy { c -> (0 until c.coordinate.size).map { c.coordinate[it] } }
		for (corner in 0 until (1 shl spans.size)) {
			var weight = 1f
			val coordinate = ArrayList<Int>(spans.size)
			for ((i, s) in spans.withIndex()) {
				val upper = corner shr i and 1 == 1
				if (upper && s.first == s.second) { weight = 0f; break }
				weight *= if (upper) s.third else 1f - s.third
				coordinate += if (upper) s.second else s.first
			}
			if (weight <= 0f) continue
			cells[coordinate]?.let { cell(it.form, weight) }
		}
	}

	private fun color(grid: KeyGrid<ChannelValue>, values: Map<String, Float>): Rgb {
		var r = 0f; var g = 0f; var b = 0f
		mixed(grid, values) { form, weight ->
			(form as? ChannelValue.Color)?.color?.let { r += it.red * weight; g += it.green * weight; b += it.blue * weight }
		}
		return Rgb(r, g, b)
	}

	private fun scalar(grid: KeyGrid<ChannelValue>, values: Map<String, Float>): Float {
		var v = 0f
		mixed(grid, values) { form, weight -> (form as? ChannelValue.Scalar)?.let { v += it.value * weight } }
		return v
	}

	private fun base(mesh: Mesh, values: Map<String, Float>): MeshColor = MeshColor(
		mesh.channels[Channel.MULTIPLY_COLOR]?.let { color(it, values) } ?: mesh.multiply,
		mesh.channels[Channel.SCREEN_COLOR]?.let { color(it, values) } ?: mesh.screen)

	private fun limit(limit: BlendLimit, values: Map<String, Float>): Float {
		val x = value(values, limit.parameter)
		val points = limit.points
		if (points.isEmpty()) return 1f
		if (points.size == 1 || x <= points[0].value) return points[0].weight
		for (i in 1 until points.size) if (x <= points[i].value) {
			val (a, b) = points[i - 1] to points[i]
			val width = b.value - a.value
			return a.weight + (b.weight - a.weight) * (if (width > 0f) (x - a.value) / width else 1f)
		}
		return points.last().weight
	}

	/** Calls [shape] with each shape [binding] mixes at [values] and its weight, the binding's limits applied. */
	private inline fun <S> shapes(binding: BlendBinding<S>, values: Map<String, Float>, shape: (S, Float) -> Unit) {
		// Blend shapes interpolate between their keys without snapping; the neutral key adds nothing.
		val (lo, hi, t) = span(binding.keys, value(values, binding.parameter), snap = false)
		val factor = binding.limits.fold(1f) { acc, l -> minOf(acc, limit(l, values)) }
		for ((key, w) in listOf(lo to 1f - t, hi to t)) {
			if (w <= 0f || key == binding.neutralIndex) continue
			shape(binding.shapes[key] ?: continue, w * factor)
		}
	}

	/** Colors of every mesh and surface slice at [values]; parameters left out sit at their defaults. */
	public fun at(values: Map<String, Float>): Map<String, MeshColor> {
		val out = HashMap<String, MeshColor>(ir.meshes.size + ir.surfaceSlices.size)
		for (mesh in ir.meshes) {
			var color = base(mesh, values)
			if (mesh.shapes.isNotEmpty()) {
				val rest = base(mesh, emptyMap())
				val m = floatArrayOf(color.multiply.red, color.multiply.green, color.multiply.blue)
				val s = floatArrayOf(color.screen.red, color.screen.green, color.screen.blue)
				for (binding in mesh.shapes) shapes(binding, values) { shape, weight ->
					m[0] += (shape.multiply.red - rest.multiply.red) * weight; m[1] += (shape.multiply.green - rest.multiply.green) * weight; m[2] += (shape.multiply.blue - rest.multiply.blue) * weight
					s[0] += (shape.screen.red - rest.screen.red) * weight; s[1] += (shape.screen.green - rest.screen.green) * weight; s[2] += (shape.screen.blue - rest.screen.blue) * weight
				}
				color = MeshColor(Rgb(m[0].coerceIn(0f, 1f), m[1].coerceIn(0f, 1f), m[2].coerceIn(0f, 1f)),
					Rgb(s[0].coerceIn(0f, 1f), s[1].coerceIn(0f, 1f), s[2].coerceIn(0f, 1f)))
			}
			out[mesh.id] = color
		}
		for (slice in ir.surfaceSlices) {
			var mul = slice.channels[Channel.MULTIPLY_COLOR]?.let { color(it, values) } ?: slice.multiply
			var scr = slice.channels[Channel.SCREEN_COLOR]?.let { color(it, values) } ?: slice.screen
			if (slice.shapes.isNotEmpty()) {
				val restMul = slice.channels[Channel.MULTIPLY_COLOR]?.let { color(it, emptyMap()) } ?: slice.multiply
				val restScr = slice.channels[Channel.SCREEN_COLOR]?.let { color(it, emptyMap()) } ?: slice.screen
				val m = floatArrayOf(mul.red, mul.green, mul.blue)
				val s = floatArrayOf(scr.red, scr.green, scr.blue)
				for (binding in slice.shapes) shapes(binding, values) { shape, weight ->
					m[0] += (shape.multiply.red - restMul.red) * weight; m[1] += (shape.multiply.green - restMul.green) * weight; m[2] += (shape.multiply.blue - restMul.blue) * weight
					s[0] += (shape.screen.red - restScr.red) * weight; s[1] += (shape.screen.green - restScr.green) * weight; s[2] += (shape.screen.blue - restScr.blue) * weight
				}
				mul = Rgb(m[0].coerceIn(0f, 1f), m[1].coerceIn(0f, 1f), m[2].coerceIn(0f, 1f))
				scr = Rgb(s[0].coerceIn(0f, 1f), s[1].coerceIn(0f, 1f), s[2].coerceIn(0f, 1f))
			}
			out[slice.id] = MeshColor(mul, scr)
		}
		return out
	}

	private fun drawOrder(part: Part, values: Map<String, Float>): Float =
		part.channels[Channel.DRAW_ORDER]?.let { scalar(it, values) } ?: part.drawOrder.toFloat()

	/** Every part at [values] by its id; parameters left out sit at their defaults. */
	public fun parts(values: Map<String, Float>): Map<String, PartComposite> = ir.parts.associate { part ->
		val group = isolated[part.id]
		val composite = group?.composite ?: part.composite
		val channels = group?.channels.orEmpty()
		var order = drawOrder(part, values)
		var opacity = channels[Channel.OPACITY]?.let { scalar(it, values) } ?: composite.opacity
		var multiply = channels[Channel.MULTIPLY_COLOR]?.let { color(it, values) } ?: composite.multiply
		var screen = channels[Channel.SCREEN_COLOR]?.let { color(it, values) } ?: composite.screen
		if (part.shapes.isNotEmpty()) {
			val restOrder = drawOrder(part, emptyMap())
			val restOpacity = channels[Channel.OPACITY]?.let { scalar(it, emptyMap()) } ?: composite.opacity
			val restMul = channels[Channel.MULTIPLY_COLOR]?.let { color(it, emptyMap()) } ?: composite.multiply
			val restScr = channels[Channel.SCREEN_COLOR]?.let { color(it, emptyMap()) } ?: composite.screen
			var mr = multiply.red; var mg = multiply.green; var mb = multiply.blue
			var sr = screen.red; var sg = screen.green; var sb = screen.blue
			for (binding in part.shapes) shapes(binding, values) { shape, weight ->
				order += (shape.drawOrder - restOrder) * weight
				opacity += (shape.opacity - restOpacity) * weight
				mr += (shape.multiply.red - restMul.red) * weight; mg += (shape.multiply.green - restMul.green) * weight; mb += (shape.multiply.blue - restMul.blue) * weight
				sr += (shape.screen.red - restScr.red) * weight; sg += (shape.screen.green - restScr.green) * weight; sb += (shape.screen.blue - restScr.blue) * weight
			}
			multiply = Rgb(mr.coerceIn(0f, 1f), mg.coerceIn(0f, 1f), mb.coerceIn(0f, 1f))
			screen = Rgb(sr.coerceIn(0f, 1f), sg.coerceIn(0f, 1f), sb.coerceIn(0f, 1f))
		}
		part.id to PartComposite(
			order,
			opacity.coerceIn(0f, 1f),
			Rgb(multiply.red.coerceIn(0f, 1f), multiply.green.coerceIn(0f, 1f), multiply.blue.coerceIn(0f, 1f)),
			Rgb(screen.red.coerceIn(0f, 1f), screen.green.coerceIn(0f, 1f), screen.blue.coerceIn(0f, 1f)),
		)
	}
}
