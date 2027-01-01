/** Lowers RigIR parameters into MOC3 parameter records with version-gated type flags. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.targets.cubism.moc3.format.moc.MocParameter
import io.github.psd2live.targets.cubism.moc3.format.moc.ParameterType

internal fun lowerParameters(
	context: Moc3ExportContext,
	ids: Moc3ExportIds,
): List<MocParameter> {
	val version = context.version
	val plan = context.plan
	return plan.parameters.map { parameter ->
		MocParameter(
			id = ids.parameterId(parameter.id),
			minimumValue = parameter.min,
			maximumValue = parameter.max,
			defaultValue = parameter.default,
			type =
				when {
					version.byteValue < 4 -> null
					parameter.blend -> ParameterType.BLEND_SHAPE
					else -> ParameterType.NORMAL
				},
			repeats = parameter.repeat,
		)
	}
}
