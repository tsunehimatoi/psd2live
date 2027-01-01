/**
 * Example changing-algorithm plugin worker that curls target mesh vertices.
 */
package custom.ribbon

import io.github.psd2live.algorithm.worker.AlgorithmWorker
import io.github.psd2live.core.modifier.ChangingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.sin

object PluginWorker {
    // Change to -1.0, rebuild and swap to curl the free end the other way.
    private const val DIRECTION = 1.0

    @JvmStatic
    fun main(args: Array<String>) {
        val plugin = object : ChangingModifierAlgorithmPlugin {
            override fun changes(
                input: RigIR,
                instance: RigModifierInstance,
                context: ModifierAlgorithmContext,
                checkpoint: () -> Unit,
            ): ModifierModelChanges {
                val bend = instance.config.getValue("bend").jsonPrimitive.double
                val lift = instance.config.getValue("lift").jsonPrimitive.double
                val targets = instance.targets.mapTo(HashSet()) { it.id }
                val updates = input.meshes.filter { it.id in targets }.mapNotNull { mesh ->
                    checkpoint()
                    val geometry = mesh.geometry ?: return@mapNotNull null
                    val points = geometry.positions.toArray()
                    val vertices = points.indices.step(2)
                    val left = vertices.minOfOrNull { points[it].toDouble() } ?: return@mapNotNull null
                    val top = vertices.minOf { points[it + 1].toDouble() }
                    val width = vertices.maxOf { points[it].toDouble() } - left
                    val height = vertices.maxOf { points[it + 1].toDouble() } - top
                    if (width <= 0 || height <= 0 || bend == 0.0 && lift == 0.0) return@mapNotNull null
                    for (i in vertices) {
                        checkpoint()
                        val u = (points[i] - left) / width
                        val t = (points[i + 1] - top) / height
                        val weight = t * t
                        points[i] = (points[i] + DIRECTION * bend * height * weight).toFloat()
                        points[i + 1] = (points[i + 1] - lift * minOf(width, height) * weight * sin(PI * u)).toFloat()
                    }
                    ModifierObjectUpdate(mesh, mesh.copy(geometry = geometry.copy(positions = Floats.wrap(points))))
                }
                return ModifierModelChanges(meshes = ModifierObjectChanges(updated = updates))
            }
        }
        AlgorithmWorker.run(mapOf(("custom.ribbon/curl" to 1) to plugin))
    }
}
