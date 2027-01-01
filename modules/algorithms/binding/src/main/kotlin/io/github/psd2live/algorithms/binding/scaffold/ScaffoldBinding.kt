/** Applies deterministic binding scaffold hierarchies and parent rebinds onto a `RigIR` model. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.eval.withOrgChildMoved
import io.github.psd2live.format.model.*

/** Builds deterministic binding hierarchy from captured static source frames. */
object ScaffoldBinding {
    interface Source {
        fun scaffoldFor(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): RigIR
        fun originalMaterial(actual: Mesh, desired: Mesh): Boolean
    }

    /** Read-only source adapter for callers that captured their templates and ordinary material meshes. */
    class CapturedSource(templates: Map<String, RigIR>, materials: List<Mesh>) : Source {
        private val templates = templates.toMap()
        private val materials = materials.associateBy { it.id }
        override fun scaffoldFor(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): RigIR {
            checkpoint()
            return templates[target.id] ?: error("Missing captured scaffold for ${target.id}")
        }
        override fun originalMaterial(actual: Mesh, desired: Mesh) =
            isOriginalMaterial(actual, desired, materials[actual.id])
    }

    /** Exact untouched material can use the source frame without inverse coordinate transport. */
    fun isOriginalMaterial(actual: Mesh, desired: Mesh, original: Mesh?): Boolean {
        val mesh = actual.geometry ?: return false
        val base = original?.geometry ?: return false
        val native = desired.geometry ?: return false
        return actual.parent == null && isZeroGrid(actual.offsets) && actual.shapes.isEmpty() &&
            mesh.positions.shared().contentEquals(base.positions.shared()) &&
            mesh.uvs.shared().contentEquals(base.uvs.shared()) &&
            mesh.indices.shared().contentEquals(base.indices.shared()) &&
            uvsMatch(mesh.uvs.shared(), native.uvs.shared()) &&
            mesh.indices.shared().contentEquals(native.indices.shared())
    }

    private fun isZeroGrid(grid: KeyGrid<MeshOffsets>?): Boolean =
        grid == null || (grid.axes.isEmpty() && grid.cells.singleOrNull()?.form?.deltas?.shared()?.all { it == 0f } == true)

    private fun uvsMatch(a: FloatArray, b: FloatArray): Boolean =
        a.size == b.size && a.indices.all { kotlin.math.abs(a[it] - b[it]) <= 1e-4f }

    fun deformerId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean = instance.type == "rig.scaffold" && instance.version >= 2) =
        instance.outputAliases["shared/deformer:$canonical"] ?: instance.outputId(if (shared) "shared/deformer:$canonical" else "$mesh/deformer:$canonical")
    fun partId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean = instance.type == "rig.scaffold" && instance.version >= 2) =
        instance.outputAliases["shared/part:$canonical"] ?: instance.outputId(if (shared) "shared/part:$canonical" else "$mesh/part:$canonical")

    fun apply(input: RigIR, instance: RigModifierInstance, source: Source, checkpoint: () -> Unit): RigIR =
        bind(input, instance, source, checkpoint, null)

    fun applyChanges(input: RigIR, instance: RigModifierInstance, source: Source, checkpoint: () -> Unit): ModifierModelChanges =
        ScaffoldChanges.build(input, instance, checkpoint) { model, writes ->
            bind(model, instance, source, checkpoint, writes)
        }

    /** A deformer binding must keep the source visibility or whole-group alpha on the drawing. */
    private fun sourceGroupMeshes(model: RigIR): Set<String> = buildSet {
        val parts = model.parts.associateBy { it.id }
        val visited = HashSet<String>()
        fun preserve(part: Part) {
            if (!visited.add(part.id)) return
            for (child in part.children) when (child) {
                is ChildRef.MeshRef -> add(child.id)
                is ChildRef.PartRef -> parts[child.id]?.let(::preserve)
            }
        }
        model.parts.filter { it.id.startsWith("source-group:") && (it.groupMode == GroupMode.ISOLATED || !it.visible) }.forEach(::preserve)
    }

    private fun bind(
        input: RigIR, instance: RigModifierInstance, source: Source, checkpoint: () -> Unit,
        writes: ScaffoldChanges.Writes?,
    ): RigIR {
        var current = input
        if (instance.version >= 2) {
            val parents = instance.targets.map { target -> current.meshes.single { it.id == target.id }.parent }.distinct()
            require(parents.size == 1) { "A shared binding hierarchy requires targets in the same authored frame" }
        }
        val emittedDeformers = HashSet<String>()
        val emittedParts = HashSet<String>()
        val sourceGroupMeshes = sourceGroupMeshes(input)
        val sharedTemplate = if (instance.outputAliases.keys.any { it.startsWith("shared/deformer:") })
            source.scaffoldFor(instance, instance.targets.first(), checkpoint) else null
        for (target in instance.targets) {
            checkpoint()
            val template = source.scaffoldFor(instance, target, checkpoint)
            val deformers = template.deformers.associateBy { it.id }
            val partParents = template.parts.flatMap { part -> part.children.filterIsInstance<ChildRef.PartRef>().map { it.id to part.id } }.toMap()
            val meshId = target.id
            val actual = current.meshes.single { it.id == meshId }
            val upstreamParent = actual.parent
            val desired = requireNotNull(template.meshes.singleOrNull { it.id == meshId }) { "No binding scaffold for ${target.id}" }
            val branch = LinkedHashSet<String>()
            var ancestor = desired.parent
            while (ancestor != null) {
                require(branch.add(ancestor)) { "Cyclic source binding scaffold" }
                ancestor = deformers.getValue(ancestor).parent
            }
            require(branch.isNotEmpty()) { "The source layer has no binding hierarchy: ${target.id}" }
            val orgParent = template.parts.singleOrNull { ChildRef.MeshRef(meshId) in it.children }?.id
            val partBranch = LinkedHashSet<String>()
            for (start in branch.mapNotNull { deformers.getValue(it).part } + listOfNotNull(orgParent)) {
                var part: String? = start
                val seen = HashSet<String>()
                while (part != null) {
                    require(seen.add(part)) { "Cyclic source part hierarchy" }
                    partBranch += part
                    part = partParents[part]
                }
            }
            if (sharedTemplate != null) partBranch += template.parts.filter {
                "shared/part:${it.id}" in instance.outputAliases
            }.map { it.id }
            val remap = ModelIdRemap(
                deformers = branch.associateWith { deformerId(instance, target.id, it) },
                parts = partBranch.associateWith { partId(instance, target.id, it) })
            val clonedDeformers = template.deformers.filter { it.id in branch }.map { original ->
                val cloned = remap.deformer(original)
                if (original.parent != null || upstreamParent == null) cloned else {
                    require(cloned is Deformer.Warp) { "The binding scaffold root must be a Warp" }
                    val grid = requireNotNull(cloned.lattice)
                    require(grid.axes.isEmpty() && grid.cells.size == 1) { "The binding scaffold must be static" }
                    val points = grid.cells.single().form.points.shared()
                    val carried = BindingFrames.pointsInParent(current, actual, points, upstreamParent, instance.outputId("$meshId/frame"), checkpoint)
                    cloned.copy(parent = upstreamParent, lattice = KeyGrid.single(latticePoints(carried)))
                }
            }
            val clonedParts = template.parts.filter { it.id in partBranch }.map { original ->
                remap.part(original.copy(children = original.children.filter { it is ChildRef.PartRef && it.id in partBranch }))
            }
            require(clonedDeformers.all { added -> current.deformers.none { it.id == added.id } ||
                added.id in emittedDeformers && current.deformers.single { it.id == added.id } == added }) { "Binding scaffold output ID collision: ${instance.id}" }
            require(clonedParts.all { added -> current.parts.none { it.id == added.id } || added.id in emittedParts &&
                current.parts.single { it.id == added.id }.copy(children = emptyList()) == added.copy(children = emptyList()) }) { "Binding scaffold part ID collision: ${instance.id}" }
            val newDeformers = clonedDeformers.filter { emittedDeformers.add(it.id) }
            val newParts = clonedParts.filter { emittedParts.add(it.id) }
            val sharedParts = clonedParts.associateBy { it.id }
            val parts = current.parts.map { part -> sharedParts[part.id]?.let { next ->
                part.copy(children = (part.children + next.children).distinct())
            } ?: part }
            current = current.copy(deformers = current.deformers + newDeformers, parts = parts + newParts,
                rootChildren = (current.rootChildren + partBranch.filter { partParents[it] !in partBranch }.map { ChildRef.PartRef(remap.part(it)) }).distinct())
                .withDerivedRenderRoot()
            val destination = remap.deformer(requireNotNull(desired.parent))
            current = if (source.originalMaterial(actual, desired)) current.copy(meshes = current.meshes.map {
                if (it.id == meshId) it.copy(parent = destination, geometry = desired.geometry, offsets = desired.offsets) else it
            }) else {
                val rebound = current.copy(meshes = current.meshes.map {
                    if (it.id == meshId) it.copy(parent = destination) else it
                }).withDerivedRenderRoot()
                if (actual.parent != destination) BindingFrames.carriedToParent(current, rebound, meshId, checkpoint) else rebound
            }
            writes?.meshes?.add(meshId)
            if (orgParent != null && meshId !in sourceGroupMeshes) {
                val child = ChildRef.MeshRef(meshId)
                if (writes != null) {
                    // Moving the target detaches every existing membership before attaching to the new part.
                    for (part in current.parts) {
                        if (part.id !in emittedParts && child in part.children) writes.updatedParts += part.id
                    }
                }
                current = current.withOrgChildMoved(child, remap.part(orgParent), null)
            }
        }
        if (sharedTemplate != null) {
            val mesh = instance.targets.first().id
            val remap = ModelIdRemap(parts = sharedTemplate.parts.associate {
                it.id to partId(instance, mesh, it.id)
            })
            val desiredParts = sharedTemplate.parts.map(remap::part).associateBy { it.id }
            val deformerOrder = instance.targets.flatMap { target -> sharedTemplate.deformers.mapIndexed { index, value ->
                deformerId(instance, target.id, value.id) to index
            } }.toMap()
            fun ordered(children: List<ChildRef>, desired: List<ChildRef>) =
                children.filter { it !in desired } + desired.filter { it in children }
            current = current.copy(
                deformers = current.deformers.filter { it.id !in emittedDeformers } +
                    current.deformers.filter { it.id in emittedDeformers }.sortedBy { deformerOrder.getValue(it.id) },
                parts = current.parts.map { part -> desiredParts[part.id]?.let {
                    val children = ordered(part.children, it.children)
                    if (children != part.children && part.id !in emittedParts) writes?.updatedParts?.add(part.id)
                    part.copy(children = children)
                } ?: part },
                rootChildren = ordered(current.rootChildren, sharedTemplate.rootChildren.map(remap::child)),
            )
        }
        writes?.addedParts?.addAll(emittedParts)
        writes?.addedDeformers?.addAll(emittedDeformers)
        checkpoint()
        return current.withDerivedRenderRoot()
    }
}
