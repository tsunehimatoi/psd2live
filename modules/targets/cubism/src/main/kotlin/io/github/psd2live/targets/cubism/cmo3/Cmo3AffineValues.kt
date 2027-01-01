/** Helpers for converting CAffine instances to and from 6-element FloatArrays. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.targets.cubism.cmo3.format.model.type.CAffine

internal fun CAffine.toAffineArray(): FloatArray = floatArrayOf(m00, m01, m02, m10, m11, m12)

internal fun CAffine.setFromAffineArray(values: FloatArray) {
	m00 = values[0]
	m01 = values[1]
	m02 = values[2]
	m10 = values[3]
	m11 = values[4]
	m12 = values[5]
}

internal fun affineOf(values: FloatArray): CAffine = CAffine().apply { setFromAffineArray(values) }

internal fun CAffine.copyAffine(): CAffine = affineOf(toAffineArray())
