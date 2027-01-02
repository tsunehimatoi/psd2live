/** IR GeometryEvaluator wrapping RigDeformationEvaluator for deformation-baking export targets. */
package io.github.psd2live.core

import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.ParameterId

/** The engine's CPU evaluator over an IR rig, for targets that bake deformation. */
object IrGeometryEvaluator : GeometryEvaluator {
	override fun open(ir: RigIR): GeometrySession {
		val puppet = RigIrMapper.fromIr(ir)
		val evaluator = RigDeformationEvaluator()
		return object : GeometrySession {
			override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
				val geometry = evaluator.evaluate(puppet, parameters.mapKeys { ParameterId(it.key) })
				// The evaluator's world space negates canvas y.
				return PoseGeometry(
					geometry.worldPositions.entries.associate { (id, points) -> id.raw to FloatArray(points.size) { if (it % 2 == 0) points[it] else -points[it] } },
					geometry.opacity.mapKeys { it.key.raw }, geometry.drawOrder.mapKeys { it.key.raw },
					inactive = geometry.inactive.mapTo(HashSet()) { it.raw })
			}
			override fun close() {}
		}
	}
}
