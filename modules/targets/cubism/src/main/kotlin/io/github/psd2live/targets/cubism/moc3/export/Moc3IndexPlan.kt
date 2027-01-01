/** Resolves parent-first ordering and table indices for MOC3 parts, deformers, drawables, and parameters. */
package io.github.psd2live.targets.cubism.moc3.export

import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.RigIR

/** Every ordering and index decision an export makes, resolved ONCE. */
public class Moc3IndexPlan private constructor(
	public val parts: List<Part>,
	public val deformers: List<Deformer>,
	public val drawables: List<Mesh>,
	public val parameters: List<Parameter>,
	private val partIndexById: Map<String, Int>,
	private val deformerIndexById: Map<String, Int>,
	private val drawableIndexById: Map<String, Int>,
	private val parameterIndexById: Map<String, Int>,
) {
	public fun partIndex(id: String?): Int = id?.let { partIndexById[it] } ?: -1

	public fun deformerIndex(id: String?): Int = id?.let { deformerIndexById[it] } ?: -1

	public fun drawableIndex(id: String?): Int = id?.let { drawableIndexById[it] } ?: -1

	public fun parameterIndex(id: String?): Int = id?.let { parameterIndexById[it] } ?: -1

	public companion object {
		public fun of(
			ir: RigIR,
			exportableDrawables: List<Mesh> = ir.meshes,
			exportableParts: Set<String> = ir.parts.mapTo(HashSet()) { part -> part.id },
		): Moc3IndexPlan {
			val orderedParts = partsParentFirst(ir).filter { part -> part.id in exportableParts }
			val orderedDeformers = deformersParentFirst(ir.deformers)
			return Moc3IndexPlan(
				parts = orderedParts,
				deformers = orderedDeformers,
				drawables = exportableDrawables,
				parameters = ir.parameters,
				partIndexById = orderedParts.withIndex().associate { (index, part) -> part.id to index },
				deformerIndexById = orderedDeformers.withIndex().associate { (index, deformer) -> deformer.id to index },
				drawableIndexById = exportableDrawables.withIndex().associate { (index, drawable) -> drawable.id to index },
				parameterIndexById = ir.parameters.withIndex().associate { (index, parameter) -> parameter.id to index },
			)
		}

		private fun partsParentFirst(ir: RigIR): List<Part> {
			val partById = ir.parts.associateBy { part -> part.id }
			val ordered = ArrayList<Part>(ir.parts.size)
			val visited = HashSet<String>()

			fun walk(children: List<ChildRef>) {
				for (child in children) {
					if (child !is ChildRef.PartRef) {
						continue
					}
					val part = partById[child.id] ?: continue
					if (!visited.add(part.id)) {
						continue
					}
					ordered.add(part)
					walk(part.children)
				}
			}
			walk(ir.rootChildren)
			for (part in ir.parts) {
				if (visited.add(part.id)) {
					ordered.add(part)
				}
			}
			return ordered
		}

		private fun deformersParentFirst(deformers: List<Deformer>): List<Deformer> {
			val byId = deformers.associateBy { deformer -> deformer.id }
			val childrenByParent = deformers.groupBy { deformer -> deformer.parent }
			val ordered = ArrayList<Deformer>(deformers.size)
			val visited = HashSet<String>()

			fun walk(deformer: Deformer) {
				if (!visited.add(deformer.id)) {
					return
				}
				ordered.add(deformer)
				childrenByParent[deformer.id]?.forEach(::walk)
			}
			for (deformer in deformers) {
				if (deformer.parent == null || byId[deformer.parent] == null) {
					walk(deformer)
				}
			}
			for (deformer in deformers) {
				walk(deformer)
			}
			return ordered
		}
	}
}
