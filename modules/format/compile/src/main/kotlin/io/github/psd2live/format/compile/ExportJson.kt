/**
 * Lightweight deterministic JSON AST and serializer shared by MIT export targets.
 */
package io.github.psd2live.format.compile

import java.math.BigDecimal
import kotlin.math.abs

/** A small JSON value tree with deterministic plain-decimal output for export documents. */
public sealed interface ExportJson {
	public data class Obj(public val entries: List<Pair<String, ExportJson>>) : ExportJson
	public data class Arr(public val items: List<ExportJson>) : ExportJson
	public data class Str(public val value: String) : ExportJson
	public data class Num(public val value: Number) : ExportJson
	public data class Bool(public val value: Boolean) : ExportJson
	public data object Null : ExportJson

	public fun write(out: StringBuilder) {
		when (this) {
			is Obj -> {
				out.append('{')
				entries.forEachIndexed { i, (key, value) ->
					if (i > 0) out.append(',')
					quote(key, out)
					out.append(':')
					value.write(out)
				}
				out.append('}')
			}
			is Arr -> {
				out.append('[')
				items.forEachIndexed { i, item ->
					if (i > 0) out.append(',')
					item.write(out)
				}
				out.append(']')
			}
			is Str -> quote(value, out)
			is Num -> out.append(number(value))
			is Bool -> out.append(value)
			Null -> out.append("null")
		}
	}

	public companion object {
		public fun obj(vararg entries: Pair<String, ExportJson>): Obj = Obj(entries.toList())
		public fun arr(items: List<ExportJson>): Arr = Arr(items)
		public fun floats(values: FloatArray): Arr = Arr(values.map { Num(it) })
		public fun vec(vararg values: Float): Arr = Arr(values.map { Num(it) })

		private fun number(value: Number): String = when (value) {
			is Float -> {
				require(value.isFinite()) { "Non-finite number in JSON output" }
				// Plain decimals: some readers reject exponents.
				if (value == value.toLong().toFloat() && abs(value) < 1e9f) value.toLong().toString()
				else BigDecimal(value.toString()).toPlainString()
			}
			is Double -> number(value.toFloat())
			else -> value.toString()
		}

		private fun quote(text: String, out: StringBuilder) {
			out.append('"')
			for (c in text) when (c) {
				'"' -> out.append("\\\"")
				'\\' -> out.append("\\\\")
				'\n' -> out.append("\\n")
				'\r' -> out.append("\\r")
				'\t' -> out.append("\\t")
				else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
			}
			out.append('"')
		}
	}
}
