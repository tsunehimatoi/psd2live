/**
 * Blend shape binding and weight-limit data models for parameterized rig forms.
 */
package io.github.psd2live.rig.model

data class BlendWeightLimitPoint(
	val value: Float,
	val weight: Float,
)

data class BlendWeightLimit(
	val parameterId: ParameterId,
	val points: List<BlendWeightLimitPoint>,
)

data class BlendShapeBinding<TForm : Any>(
	val parameterId: ParameterId,
	val keys: FloatArray,
	val neutralIndex: Int,
	val forms: List<TForm?>,
	val limits: List<BlendWeightLimit> = emptyList(),
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is BlendShapeBinding<*>) return false
		return parameterId == other.parameterId &&
			keys.contentEquals(other.keys) &&
			neutralIndex == other.neutralIndex &&
			forms == other.forms &&
			limits == other.limits
	}

	override fun hashCode(): Int {
		var hash = parameterId.hashCode()
		hash = 31 * hash + keys.contentHashCode()
		hash = 31 * hash + neutralIndex
		hash = 31 * hash + forms.hashCode()
		hash = 31 * hash + limits.hashCode()
		return hash
	}
}
