/** Applies binding algorithm transitions onto the preceding RigIR while preserving authored residuals. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.*
import io.github.psd2live.algorithms.binding.BindingFrames.reparent
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.rotationFormAt
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.eval.withParameterRange
import io.github.psd2live.format.model.*

/** Applies a source algorithm transition onto the actual preceding rig, preserving authored residuals. */
object BindingMerge {
    /** Candidate-scoped read-only inputs; implementations must not access live project/UI state or publish edits. */
    interface Source {
        fun provider(instance: RigModifierInstance): RigModifierInstance
        fun transition(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): Pair<RigIR, RigIR>
        fun resolveParameter(instance: RigModifierInstance, before: Parameter, declared: Parameter): Parameter?
        fun static(model: RigIR): RigIR
        fun onlyMasksChange(before: RigIR, after: RigIR, target: ModifierTarget, branch: Set<String>): Boolean
        fun deformerIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): Map<String, String>
        fun partIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): Map<String, String>
        fun requiredParts(model: RigIR, target: ModifierTarget): Set<String>
        fun partId(instance: RigModifierInstance, mesh: String, canonical: String,
                   shared: Boolean = instance.type == "rig.scaffold" && instance.version >= 2): String
        fun vertexSources(from: RigIR, original: Mesh, to: RigIR, target: Mesh, checkpoint: () -> Unit): List<VertexSource>
    }

    fun apply(input: RigIR, instance: RigModifierInstance, source: Source, checkpoint: () -> Unit): RigIR {
        val provider = source.provider(instance)
        var current = input
        val updatedDeformers = LinkedHashMap<String, Deformer>()
        val addedDeformers = HashSet<String>()
        val obsoleteCarriers = LinkedHashSet<String>()
        val addedParts = HashSet<String>()
        val preserveSourceOrder = instance.outputAliases.keys.any { it.startsWith("parameter-folder:") }

        // O(1) index caches over current RigIR collections, refreshed only when identity changes.
        val meshIndexById = HashMap<String, Int>(current.meshes.size * 2).also { map ->
            current.meshes.forEachIndexed { idx, mesh -> map[mesh.id] = idx }
        }
        require(meshIndexById.size == current.meshes.size) { "${instance.id}: duplicate current drawable IDs" }
        var cachedDeformersRef: List<Deformer>? = null
        var cachedDeformerById = HashMap<String, Deformer>()
        var cachedDeformerIndexById = HashMap<String, Int>()
        fun currentDeformerById(): HashMap<String, Deformer> {
            if (cachedDeformersRef !== current.deformers) {
                cachedDeformersRef = current.deformers
                cachedDeformerById = HashMap(current.deformers.size * 2)
                cachedDeformerIndexById = HashMap(current.deformers.size * 2)
                current.deformers.forEachIndexed { idx, d ->
                    cachedDeformerById[d.id] = d
                    cachedDeformerIndexById[d.id] = idx
                }
                require(cachedDeformerById.size == current.deformers.size) { "${instance.id}: duplicate current deformer IDs" }
            }
            return cachedDeformerById
        }
        var cachedParamsRef: List<Parameter>? = null
        var cachedParamsById = HashMap<String, Parameter>()
        var cachedDefaults = HashMap<String, Float>()
        fun ensureParamCaches() {
            if (cachedParamsRef !== current.parameters) {
                cachedParamsRef = current.parameters
                cachedParamsById = HashMap(current.parameters.size * 2)
                cachedDefaults = HashMap(current.parameters.size * 2)
                for (p in current.parameters) {
                    cachedParamsById[p.id] = p
                    cachedDefaults[p.id] = p.default
                }
            }
        }
        fun replaceMeshAt(rig: RigIR, idx: Int, mesh: Mesh): RigIR {
            val next = ArrayList<Mesh>(rig.meshes)
            next[idx] = mesh
            return rig.copy(meshes = next)
        }
        fun replaceDeformerAt(rig: RigIR, id: String, deformer: Deformer): RigIR {
            currentDeformerById()
            val idx = cachedDeformerIndexById[id] ?: return rig
            val next = ArrayList<Deformer>(rig.deformers)
            next[idx] = deformer
            val updated = rig.copy(deformers = next)
            if (rig.deformers === cachedDeformersRef && deformer.id == id) {
                cachedDeformersRef = updated.deformers
                cachedDeformerById[id] = deformer
            }
            return updated
        }

        for (target in instance.targets) {
            checkpoint()
            val (previous, desired) = source.transition(instance, target, checkpoint)
            ensureParamCaches()
            for (definition in desired.parameters) {
                val before = cachedParamsById[definition.id] ?: continue
                val resolved = source.resolveParameter(instance, before, definition) ?: continue
                current = current.withParameterRange(resolved.id, resolved.min, resolved.default, resolved.max)
            }
            ensureParamCaches()
            val additions = desired.parameters.filter { parameter -> parameter.id !in cachedParamsById }
            if (additions.isNotEmpty() || desired.parameterTree.isNotEmpty() || (current.parameterTree.isEmpty() && current.parameters.isNotEmpty())) {
                val folders = LinkedHashSet<String>()
                fun collect(nodes: List<ParameterNode>) { nodes.filterIsInstance<ParameterNode.Group>().forEach { folders += it.id; collect(it.children) } }
                collect(desired.parameterTree)
                val treeIds = ModelIdRemap(groups = folders.associateWith { ModifierParameterGroups.resolveId(instance, it) })
                val nextTree = appendTree(current, desired.parameterTree.map(treeIds::node), additions.mapTo(HashSet()) { it.id }, preserveSourceOrder)
                if (additions.isNotEmpty() || nextTree != current.parameterTree) {
                    current = current.copy(parameters = if (additions.isEmpty()) current.parameters else current.parameters + additions,
                        parameterTree = nextTree)
                }
            }
            val links = desired.parameterLinks.filter { it !in previous.parameterLinks && it !in current.parameterLinks }
            if (links.isNotEmpty() || preserveSourceOrder) {
                for (link in links) require(current.parameterLinks.none { existing ->
                    existing.horizontal == link.horizontal || existing.vertical == link.horizontal ||
                        existing.horizontal == link.vertical || existing.vertical == link.vertical
                }) { "${instance.id}: incompatible parameter link for ${link.horizontal} and ${link.vertical}" }
                val combinedLinks = if (links.isEmpty()) current.parameterLinks else current.parameterLinks + links
                val nextLinks = if (preserveSourceOrder) sourceOrder(combinedLinks, desired.parameterLinks) { it } else combinedLinks
                if (nextLinks != current.parameterLinks) {
                    current = current.copy(parameterLinks = nextLinks)
                }
            }
            ensureParamCaches()
            val defaults = cachedDefaults
            val oldProjection by lazy(LazyThreadSafetyMode.NONE) { previous.copy(parameters = desired.parameters, deformers = source.static(previous).deformers) }
            val nextProjection by lazy(LazyThreadSafetyMode.NONE) { desired.copy(deformers = source.static(desired).deformers) }
            val previousById = previous.deformers.associateBy { it.id }
            val desiredById = desired.deformers.associateBy { it.id }
            val id = target.id
            val meshIdx = requireNotNull(meshIndexById[id]) { "${instance.id}: missing current drawable $id" }
            val sample = current.meshes[meshIdx]
            val prevMesh = requireNotNull(previous.meshes.singleOrNull { it.id == id }) { "${instance.id}: missing previous drawable $id" }
            val nextMesh = requireNotNull(desired.meshes.singleOrNull { it.id == id }) { "${instance.id}: missing desired drawable $id" }
            val branch = LinkedHashSet<String>()
            var parent = prevMesh.parent
            while (parent != null) {
                require(branch.add(parent)) { "Cyclic binding hierarchy" }
                parent = previousById.getValue(parent).parent
            }
            val desiredBranch = ArrayList<String>()
            var nextParent = nextMesh.parent
            while (nextParent != null) {
                require(nextParent !in desiredBranch) { "Cyclic generated binding hierarchy" }
                desiredBranch += nextParent
                nextParent = desiredById.getValue(nextParent).parent
            }
            if (desiredBranch == branch.toList() && source.onlyMasksChange(previous, desired, target, branch)) {
                val masks = masks(sample, prevMesh, nextMesh, instance)
                if (sample.maskedBy != masks.first || sample.invertMask != masks.second)
                    current = replaceMeshAt(current, meshIdx, sample.copy(maskedBy = masks.first, invertMask = masks.second))
                continue
            }
            val mapped = source.deformerIds(instance, target, checkpoint)
            val currentDefMap = currentDeformerById()
            val nativeGeometry = sameMeshGeometry(sample, prevMesh) &&
                sample.parent == prevMesh.parent?.let(mapped::getValue) &&
                branch.all { canonical ->
                    val mappedId = mapped.getValue(canonical)
                    val actual = updatedDeformers[mappedId] ?: currentDefMap[mappedId]
                    actual != null && actual == ModelIdRemap(deformers = mapped).deformer(previousById.getValue(canonical)).let {
                        // Part ownership does not change the coordinate frame.
                        when (it) {
                            is Deformer.Warp -> it.copy(part = actual.part)
                            is Deformer.Rotation -> it.copy(part = actual.part)
                        }
                    }
                }
            val common = branch.toList().asReversed().zip(desiredBranch.asReversed()).takeWhile { (prevId, nextId) ->
                prevId == nextId && mapped[prevId] in currentDefMap
            }.map { it.first }.asReversed()
            val unmaterialized = branch.filterTo(HashSet()) { it in desiredBranch && mapped[it] !in currentDefMap }
            val added = desiredBranch.dropLast(common.size)
            val removed = branch - common.toSet() - unmaterialized
            require(added.none { it in branch && it !in unmaterialized }) { "${instance.id}: incompatible binding branch order" }
            val anchor = common.firstOrNull()?.let(mapped::getValue)
            val partIds = if (removed.isNotEmpty() || added.isNotEmpty()) source.partIds(instance, target, checkpoint) else emptyMap()
            val remap = ModelIdRemap(deformers = mapped, parts = partIds)
            // Bypass an unchanged obsolete native carrier. Keeping it in the evaluation path can distort the
            // new lattice at non-neutral poses. An authored residual, including a wrapper, stays in the path.
            val bypass = removed.isNotEmpty() && sample.parent == branch.firstOrNull()?.let(mapped::getValue) && removed.all { canonical ->
                val expected = remap.deformer(previousById.getValue(canonical))
                val actual = currentDefMap[expected.id]
                actual != null && actual == expected
            }
            if (bypass) obsoleteCarriers += removed.map(mapped::getValue)
            if (added.isNotEmpty() || bypass) {
                val beforeInsertion = current
                val actualParent = if (bypass) anchor else sample.parent
                val requiredParts = source.requiredParts(desired, target)
                for (part in requiredParts) {
                    val generated = source.partId(instance, target.id, part)
                    require(remap.part(part) != generated || current.parts.none { it.id == generated } || generated in addedParts ||
                        provider.outputAliases["shared/part:$part"] == generated) {
                        "${instance.id}: generated part ID collision $generated"
                    }
                }
                val missingParts = desired.parts.filter { it.id in requiredParts && current.parts.none { actual -> actual.id == remap.part(it.id) } }
                addedParts += missingParts.map { remap.part(it.id) }
                val partParents = desired.parts.flatMap { part -> part.children.filterIsInstance<ChildRef.PartRef>().map { it.id to part.id } }.toMap()
                current = current.copy(parts = current.parts + missingParts.map { remap.part(it.copy(children = emptyList())) })
                for (part in missingParts) {
                    val child = ChildRef.PartRef(remap.part(part.id))
                    val parentPart = partParents[part.id]?.let(remap::part)
                    current = if (parentPart == null) current.copy(rootChildren = current.rootChildren + child)
                    else current.copy(parts = current.parts.map { if (it.id == parentPart && child !in it.children) it.copy(children = it.children + child) else it })
                }
                for (canonical in added.asReversed()) {
                    checkpoint()
                    val original = desiredById.getValue(canonical)
                    var cloned = remap.deformer(original)
                    if (cloned.id in addedDeformers) {
                        require(currentDeformerById()[cloned.id] == cloned) { "${instance.id}: incompatible shared carrier ${cloned.id}" }
                        continue
                    }
                    require(cloned.id !in currentDeformerById()) { "${instance.id}: generated carrier ID collision ${cloned.id}" }
                    require(cloned.part == null || current.parts.any { it.id == cloned.part }) { "${instance.id}: missing generated carrier part" }
                    if (original.parent?.let(mapped::getValue) == anchor && actualParent != anchor) {
                        require(cloned is Deformer.Warp) { "A generated carrier under an authored frame must be a Warp" }
                        cloned = reparent(current, sample, cloned, anchor, actualParent, instance.outputId("${target.id}/carrier-frame"), checkpoint)
                    }
                    val prevDeformers = current.deformers
                    val nextDeformers = prevDeformers + cloned
                    current = current.copy(deformers = nextDeformers)
                    if (cachedDeformersRef === prevDeformers) {
                        cachedDeformersRef = current.deformers
                        cachedDeformerById[cloned.id] = cloned
                        cachedDeformerIndexById[cloned.id] = nextDeformers.size - 1
                    }
                    addedDeformers += cloned.id
                }
                val destination = desiredBranch.firstOrNull()?.let(mapped::getValue)
                current = replaceMeshAt(current, meshIdx, current.meshes[meshIdx].copy(parent = destination))
                if (!nativeGeometry) current = carry(beforeInsertion, current, id, instance, checkpoint)
            }
            val previousFrame = if (nativeGeometry) current else current.copy(deformers = current.deformers.map { updatedDeformers[it.id] ?: it })
            for (canonical in branch) {
                checkpoint()
                if (bypass && canonical in removed) continue
                val liveId = mapped.getValue(canonical)
                if (liveId in updatedDeformers) continue
                val actual = requireNotNull(currentDeformerById()[liveId]) { "${instance.id}: scaffold object $liveId is missing" }
                updatedDeformers[liveId] = actual
                var before = previousById.getValue(canonical)
                var after = desiredById[canonical] ?: requireNotNull(source.static(previous).deformers.singleOrNull { it.id == canonical }) {
                    "${instance.id}: missing static deformer $canonical"
                }
                val originalParent = before.parent
                val anchor = originalParent?.let(mapped::getValue)
                val carriedParent = actual.parent != anchor
                if (carriedParent) {
                    require(before is Deformer.Warp && after is Deformer.Warp) { "A binding in an authored frame must be a Warp" }
                    before = reparent(current, sample, before, anchor, actual.parent, instance.outputId("${target.id}/frame"), checkpoint)
                    after = reparent(current, sample, after, anchor, actual.parent, instance.outputId("${target.id}/frame"), checkpoint)
                }
                fun channels(value: Deformer) = sample.copy(channels = value.channels,
                    opacity = value.opacity, multiply = value.multiply, screen = value.screen)
                val tracks = channelDelta(current, channels(actual), channels(before), channels(after), checkpoint)
                var replacement = when {
                    actual is Deformer.Warp && before is Deformer.Warp && after is Deformer.Warp -> actual.copy(
                        lattice = warpDelta(actual.lattice, before.lattice, after.lattice, defaults, checkpoint), channels = tracks)
                    actual is Deformer.Rotation && before is Deformer.Rotation && after is Deformer.Rotation -> actual.copy(
                        pivot = rotationDelta(actual.pivot, before.pivot, after.pivot, defaults, checkpoint), channels = tracks)
                    else -> error("${instance.id}: scaffold kind changed on ${actual.id}")
                }
                if (actual is Deformer.Warp && before is Deformer.Warp && after is Deformer.Warp && replacement is Deformer.Warp) {
                    val expected = remap.deformer(before) as Deformer.Warp
                    val untouched = !carriedParent && actual.copy(part = expected.part) == expected
                    val merged = if (untouched) after.shapes else WarpBlendResidual.warp(current,
                        if (carriedParent) current else oldProjection,
                        if (carriedParent) current else if (canonical in removed) oldProjection else nextProjection,
                        actual, before, after, replacement, instance.outputId("${target.id}/warp-morph:$canonical"), checkpoint)
                    val dimensionsChanged = before.rows != after.rows || before.columns != after.columns || before.bilinear != after.bilinear
                    require(!dimensionsChanged || actual.rows == before.rows && actual.columns == before.columns && actual.bilinear == before.bilinear) {
                        "${instance.id}: incompatible authored lattice dimensions on ${actual.id}"
                    }
                    replacement = replacement.copy(shapes = merged,
                        rows = if (dimensionsChanged) after.rows else actual.rows,
                        columns = if (dimensionsChanged) after.columns else actual.columns,
                        bilinear = if (dimensionsChanged) after.bilinear else actual.bilinear)
                }
                current = replaceDeformerAt(current, liveId, replacement)
            }
            // Fitting may change a neutral parent frame even when its ID stays. Re-express the authored geometry
            // in that new frame before adding the local algorithm correction, as ordinary canvas-space rebinding does.
            if (!nativeGeometry) current = carry(previousFrame, current, id, instance, checkpoint)
            // Parent motion remains in deformers. Only local mesh corrections are transferred through the native
            // residual mapper, against static projections, so no ancestor's motion is counted a second time.
            val actual = current.meshes[meshIdx]
            if (nativeGeometry) {
                val channels = channelDelta(current, actual, prevMesh, nextMesh, checkpoint)
                val masks = masks(actual, prevMesh, nextMesh, instance)
                val updatedMesh = actual.copy(geometry = nextMesh.geometry, offsets = nextMesh.offsets, shapes = nextMesh.shapes, channels = channels,
                    maskedBy = masks.first, invertMask = masks.second)
                if (updatedMesh != actual) {
                    current = replaceMeshAt(current, meshIdx, updatedMesh)
                }
                continue
            }
            val oldSources = source.vertexSources(oldProjection, prevMesh, current, actual, checkpoint)
            val nextSources = source.vertexSources(nextProjection, nextMesh, current, actual, checkpoint)
            val geometry = GeometryResidual.geometry(current, oldProjection, nextProjection, id, oldSources, nextSources, checkpoint)
            val channels = channelDelta(current, actual, prevMesh, nextMesh, checkpoint)
            val masks = masks(actual, prevMesh, nextMesh, instance)
            val updated = replaceMeshAt(current, meshIdx, actual.copy(offsets = geometry, channels = channels,
                maskedBy = masks.first, invertMask = masks.second))
            val blends = MeshBlendResidual.merge(current, updated, oldProjection, nextProjection, id, oldSources, nextSources, checkpoint)
            current = replaceMeshAt(updated, meshIdx, updated.meshes[meshIdx].copy(shapes = blends))
        }
        // A replaced, unchanged carrier has no contribution once its last child has moved.
        // Keep it when another drawable or deformer still uses it.
        do {
            val unused = obsoleteCarriers.filterTo(HashSet()) { candidate ->
                current.meshes.none { it.parent == candidate } && current.deformers.none { it.parent == candidate }
            }
            if (unused.isEmpty()) break
            current = current.copy(deformers = current.deformers.filterNot { it.id in unused })
            obsoleteCarriers.removeAll(unused)
        } while (obsoleteCarriers.isNotEmpty())
        if (preserveSourceOrder) {
            val target = instance.targets.first()
            val native = source.transition(instance, target, checkpoint).second
            val ids = source.deformerIds(instance, target, checkpoint)
            val previous = source.transition(instance, target, checkpoint).first
            val remap = ModelIdRemap(deformers = ids, parts = native.parts.associate {
                it.id to source.partId(provider, target.id, it.id)
            })
            val used = HashSet<String>()
            val parents = native.deformers.associate { it.id to it.parent }
            for (mesh in native.meshes) {
                var parent = mesh.parent
                while (parent != null && used.add(parent)) parent = parents[parent]
            }
            // Native templates also contain editable empty carriers. Keep their transitions without inventing children.
            for (deformer in native.deformers.filter { it.id !in used }) {
                val desired = remap.deformer(deformer)
                val existing = current.deformers.singleOrNull { it.id == desired.id }
                val before = previous.deformers.singleOrNull { it.id == deformer.id }?.let(remap::deformer)
                if (existing == null) current = current.copy(deformers = current.deformers + desired)
                else if (before != null && existing == before)
                    current = current.copy(deformers = current.deformers.map { if (it.id == desired.id) desired else it })
            }
            val actual = current.deformers.associateBy { it.id }
            val order = native.deformers.mapNotNull { actual[ids[it.id]] }
            current = current.copy(deformers = sourceOrder(current.deformers, order) { it.id })
        }
        checkpoint()
        return current.withDerivedRenderRoot()
    }

    private fun carry(before: RigIR, after: RigIR, id: String, instance: RigModifierInstance, checkpoint: () -> Unit): RigIR {
        fun frame(model: RigIR): List<Deformer> {
            val nodes = model.deformers.associateBy { it.id }
            val path = ArrayList<Deformer>()
            var parent = model.meshes.single { it.id == id }.parent
            while (parent != null) {
                val node = nodes.getValue(parent)
                require(path.none { it.id == node.id }) { "Cyclic binding hierarchy" }
                path += node
                parent = node.parent
            }
            return path
        }
        // An unchanged frame needs no inverse. Fitted lattices can have ambiguous inverses outside their bounds.
        if (frame(before) == frame(after) && before.parameters == after.parameters) return after
        return try { BindingFrames.carriedToParent(before, after, id, checkpoint) }
        catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("${instance.type} (${instance.id}), $id: ${failure.message}", failure)
        }
    }

    private fun masks(actual: Mesh, before: Mesh, after: Mesh, instance: RigModifierInstance): Pair<List<String>, Boolean> {
        val old = before.maskedBy to before.invertMask
        val next = after.maskedBy to after.invertMask
        val authored = actual.maskedBy to actual.invertMask
        if (old == next) return authored
        require(authored == old || authored == next) { "${instance.id}: incompatible authored masks on ${actual.id}" }
        return next
    }

    private fun value(grid: KeyGrid<*>, pose: Map<String, Float>, defaults: Map<String, Float>, id: String): Float {
        val axis = grid.axes.single { it.parameter == id }
        val keys = axis.keys.shared()
        return (pose[id] ?: defaults[id] ?: 0f).coerceIn(keys.first(), keys.last())
    }

    private fun delta(actual: Float, before: Float, after: Float) = when {
        before == after -> actual
        actual == before -> after
        else -> actual + (after - before)
    }

    private fun sameMeshGeometry(actual: Mesh, expected: Mesh): Boolean =
        actual.geometry != null && actual.geometry == expected.geometry && actual.offsets == expected.offsets && actual.shapes == expected.shapes

    private fun channelDelta(model: RigIR, actual: Mesh, before: Mesh, after: Mesh, checkpoint: () -> Unit): Channels {
        fun same(a: Mesh, b: Mesh): Boolean = a.drawOrder == b.drawOrder && a.opacity == b.opacity &&
            a.multiply == b.multiply && a.screen == b.screen && a.channels == b.channels
        if (same(actual, before)) return after.channels
        if (same(before, after)) return actual.channels
        return GeometryResidual.channels(model, actual, before, after, checkpoint)
    }

    internal fun warpDelta(actual: KeyGrid<LatticePoints>?, before: KeyGrid<LatticePoints>?, after: KeyGrid<LatticePoints>?,
                          defaults: Map<String, Float>, checkpoint: () -> Unit): KeyGrid<LatticePoints> {
        require(actual != null && before != null && after != null) { "Binding needs complete Warp lattices" }
        if (actual == before) return after
        if (before == after) return actual
        val axes = BindingAxes.unionAxes(actual.axes + before.axes + after.axes)
        return KeyGrid(axes, BindingAxes.coordinates(axes).map { coordinate ->
            checkpoint()
            val pose = BindingAxes.key(axes, coordinate)
            fun sample(grid: KeyGrid<LatticePoints>) = requireNotNull(warpControlPointsAt(grid) { value(grid, pose, defaults, it) })
            val a = sample(actual); val b = sample(before); val c = sample(after)
            require(a.size == b.size && b.size == c.size) { "Binding cannot combine different lattice dimensions" }
            KeyCell(coordinate, latticePoints(FloatArray(a.size) { delta(a[it], b[it], c[it]) }))
        })
    }

    private fun rotationDelta(actual: KeyGrid<Pivot>?, before: KeyGrid<Pivot>?, after: KeyGrid<Pivot>?,
                              defaults: Map<String, Float>, checkpoint: () -> Unit): KeyGrid<Pivot> {
        require(actual != null && before != null && after != null) { "Binding needs complete rotation pivots" }
        if (actual == before) return after
        if (before == after) return actual
        val axes = BindingAxes.unionAxes(actual.axes + before.axes + after.axes)
        return KeyGrid(axes, BindingAxes.coordinates(axes).map { coordinate ->
            checkpoint()
            val pose = BindingAxes.key(axes, coordinate)
            fun sample(grid: KeyGrid<Pivot>) = requireNotNull(rotationFormAt(grid) { value(grid, pose, defaults, it) })
            val a = sample(actual); val b = sample(before); val c = sample(after)
            KeyCell(coordinate, Pivot(delta(a.x, b.x, c.x), delta(a.y, b.y, c.y),
                delta(a.angle, b.angle, c.angle), delta(a.scale, b.scale, c.scale)))
        })
    }

    /** Reorder source-owned entries in their existing slots, leaving authored entries in place. */
    private fun <T, K> sourceOrder(actual: List<T>, desired: List<T>, key: (T) -> K): List<T> {
        val ranks = desired.mapIndexed { index, entry -> key(entry) to index }.toMap()
        val ordered = actual.filter { key(it) in ranks }.sortedBy { ranks.getValue(key(it)) }.iterator()
        return actual.map { if (key(it) in ranks) ordered.next() else it }
    }

    internal fun insertGroup(tree: List<ParameterNode>, group: ParameterNode.Group): List<ParameterNode> {
        val rank = ModifierParameterGroups.canonicalRank(group.id) ?: return tree + group
        val index = tree.indexOfFirst { node ->
            node is ParameterNode.Group && (ModifierParameterGroups.canonicalRank(node.id)?.let { it > rank } == true)
        }
        return if (index < 0) tree + group else tree.toMutableList().apply { add(index, group) }
    }

    internal fun appendTree(model: RigIR, desired: List<ParameterNode>, added: Set<String>, preserveSourceOrder: Boolean): List<ParameterNode> {
        val existing = model.parameterTree.ifEmpty { model.parameters.filter { it.id !in added }.map { ParameterNode.Param(it.id) } }
        fun groups(nodes: List<ParameterNode>): Set<String> = nodes.filterIsInstance<ParameterNode.Group>().flatMapTo(HashSet()) { listOf(it.id) + groups(it.children) }
        val present = groups(existing)
        val templates = HashMap<String, ParameterNode.Group>()
        fun collect(nodes: List<ParameterNode>) { nodes.filterIsInstance<ParameterNode.Group>().forEach { templates[it.id] = it; collect(it.children) } }
        collect(desired)
        fun extra(nodes: List<ParameterNode>): List<ParameterNode> = nodes.mapNotNull { node -> when (node) {
            is ParameterNode.Param -> node.takeIf { it.id in added }
            is ParameterNode.Group -> if (node.id in present) null else node.copy(children = extra(node.children)).takeIf { preserveSourceOrder || it.children.isNotEmpty() }
        } }
        fun ordered(nodes: List<ParameterNode>, template: List<ParameterNode>) =
            if (!preserveSourceOrder) nodes else sourceOrder(nodes, template) { node -> when (node) {
                is ParameterNode.Param -> "parameter:${node.id}"
                is ParameterNode.Group -> "group:${node.id}"
            } }
        fun update(nodes: List<ParameterNode>): List<ParameterNode> = nodes.map { node -> when (node) {
            is ParameterNode.Param -> node
            is ParameterNode.Group -> node.copy(children = ordered(update(node.children) + extra(templates[node.id]?.children.orEmpty()), templates[node.id]?.children.orEmpty()))
        } }
        val updated = update(existing)
        val additions = extra(desired)
        if (preserveSourceOrder) return ordered(updated + additions, desired)
        return additions.fold(updated) { acc, node ->
            when (node) {
                is ParameterNode.Group -> insertGroup(acc, node)
                is ParameterNode.Param -> acc + node
            }
        }
    }
}
