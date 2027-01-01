/** Parameter metadata, hierarchy nodes, label colors, and 1D keyform value containers. */
package io.github.psd2live.rig.model

import io.github.psd2live.document.ParameterKind

data class Parameter(
	val id: ParameterId,
	val name: String,
	val min: Float,
	val max: Float,
	val default: Float,
	val kind: ParameterKind = ParameterKind.NORMAL,
	val repeat: Boolean = false,
	val keys: List<Float>? = null,
)

data class ParameterLink(
	val horizontal: ParameterId,
	val vertical: ParameterId,
)

sealed interface ParameterNode {
	data class Param(val id: ParameterId) : ParameterNode

	data class Group(
		val id: ParameterGroupId,
		val name: String,
		val initiallyOpen: Boolean,
		val children: List<ParameterNode>,
		val labelColor: ParameterLabelColor = ParameterLabelColor.None,
	) : ParameterNode
}

sealed interface ParameterLabelColor {
	data object None : ParameterLabelColor

	data class Preset(val kind: Kind) : ParameterLabelColor {
		enum class Kind(val cmo3Name: String, val swatchArgb: Int) {
			RED("RED", 0xFFFFB3B3.toInt()),
			ORANGE("ORANGE", 0xFFFFD0A0.toInt()),
			YELLOW("YELLOW", 0xFFFFF0A0.toInt()),
			GREEN("GREEN", 0xFFB8E6B8.toInt()),
			BLUE("BLUE", 0xFFB3D4FF.toInt()),
			PURPLE("PURPLE", 0xFFD9C2F0.toInt()),
		}
	}

	data class Custom(val argb: Int) : ParameterLabelColor

	fun displayArgb(): Int? = when (this) {
		None -> null
		is Preset -> kind.swatchArgb
		is Custom -> argb or 0xFF000000.toInt()
	}
}

data class Keyform(
	val atValue: Float,
	val delta: FloatArray,
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is Keyform) return false
		return atValue == other.atValue && delta.contentEquals(other.delta)
	}

	override fun hashCode(): Int = 31 * atValue.hashCode() + delta.contentHashCode()
}
