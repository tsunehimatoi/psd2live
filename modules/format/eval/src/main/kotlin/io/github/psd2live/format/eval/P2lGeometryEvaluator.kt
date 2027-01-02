/** Service-loaded RigIR encoder contract and native runtime geometry evaluator implementation. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.compile.GeometryEvaluator
import io.github.psd2live.format.compile.GeometrySession
import io.github.psd2live.format.compile.PoseGeometry
import io.github.psd2live.format.model.RigIR
import java.util.ServiceLoader

/** Encodes a [RigIR] to `.p2lrt` bytes for [P2lRuntime.load]; provided by `:targets:runtime` via [ServiceLoader]. */
public fun interface RuntimeRigEncoder {
	public fun encode(ir: RigIR): ByteArray
}

/** Deforms rigs with the native runtime, as a target bakes them; poses match the editor's evaluator. */
public class NativeGeometryEvaluator(private val runtime: P2lRuntime) : GeometryEvaluator {
	override fun open(ir: RigIR): GeometrySession {
		val rig = runtime.load(ir)
		val defaults = FloatArray(ir.parameters.size) { ir.parameters[it].default }
		val index = rig.parameterIds.withIndex().associate { it.value to it.index }
		return object : GeometrySession {
			override fun evaluate(parameters: Map<String, Float>): PoseGeometry {
				val values = defaults.copyOf()
				for ((id, v) in parameters) index[id]?.let { values[it] = v }
				rig.values = values
				rig.evaluate()
				val ids = rig.meshIds
				val multiply = HashMap<String, FloatArray>()
				val screen = HashMap<String, FloatArray>()
				for (i in ids.indices) {
					val m = FloatArray(3)
					val s = FloatArray(3)
					rig.colors(i, m, s)
					if (m[0] != 1f || m[1] != 1f || m[2] != 1f) multiply[ids[i]] = m
					if (s[0] != 0f || s[1] != 0f || s[2] != 0f) screen[ids[i]] = s
				}
				return PoseGeometry(
					ids.indices.associate { ids[it] to rig.vertices(it) },
					ids.indices.associate { ids[it] to rig.opacity(it) },
					ids.indices.associate { ids[it] to rig.drawOrder(it) },
					multiply,
					screen,
					ids.indices.filter(rig::isInactive).mapTo(HashSet()) { ids[it] },
				)
			}

			override fun close() = rig.close()
		}
	}
}
