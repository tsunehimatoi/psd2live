/** Conservative DAG wave scheduler and deterministic 3-way merge for modifier stacks. */
package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** One wave of independent modifier stack indices that may execute in parallel. */
data class ModifierDagWave(
    val level: Int,
    val indices: List<Int>,
)

/** Deterministic DAG wave partition for a modifier stack suffix. */
data class ModifierDagPlan(
    val waves: List<ModifierDagWave>,
    /** For each stack index in the planned range, the set of earlier stack indices it depends on. */
    val dependencies: Map<Int, Set<Int>>,
) {
    val waveByIndex: Map<Int, Int> = buildMap {
        for (wave in waves) {
            for (idx in wave.indices) put(idx, wave.level)
        }
    }
}

/**
 * Analyzes modifier `requires`, `writes`, `targets`, parameters, and exclusive families to partition
 * a modifier stack into deterministic DAG wave levels.
 *
 * Conflict detection is strictly conservative: whenever targets, shared parameters, exclusive
 * families, or read/write domains overlap — or whenever a modifier lacks explicit disjoint metadata —
 * a dependency edge is inserted to preserve serial order.
 */
object ModifierDagScheduler {
    /** Domains scoped to individual target object IDs (safe to parallelize across disjoint targets). */
    private val targetScopedDomains = setOf("mesh", "deformer", "part")

    private data class NodeInfo(
        val index: Int,
        val instance: RigModifierInstance,
        val definition: RigModifierDefinition?,
        val enabled: Boolean,
        val targets: Set<ModifierTarget>,
        val requires: Set<String>,
        val optionalUpstream: Set<String>,
        val selectedProviders: Map<String, String>,
        val parameterProviders: Map<String, String>,
        val motionInputs: Set<String>,
        val motionOutputs: Set<String>,
        val overrideProviders: Set<String>,
        val declaredParameters: Set<String>,
        val exclusiveFamily: String?,
        val reads: Set<String>?,
        val writes: Set<String>?,
        val hasOverrides: Boolean,
        val hasPendingWeights: Boolean,
    )

    fun planWaves(
        stack: RigModifierStack,
        definitions: List<RigModifierDefinition?>,
        registry: RigModifierRegistry,
        startIndex: Int = 0,
    ): ModifierDagPlan {
        val count = stack.instances.size
        if (startIndex >= count) return ModifierDagPlan(emptyList(), emptyMap())

        val nodes = ArrayList<NodeInfo>(count - startIndex)
        for (index in startIndex until count) {
            val instance = stack.instances[index]
            val definition = definitions[index]
            val enabled = instance.enabled && definition != null
            val selectedProviders = if (enabled) {
                runCatching { definition.providers(instance) }.getOrDefault(emptyMap())
            } else emptyMap()
            val motionInputs = if (enabled) {
                runCatching { definition.motionInputs(instance) }.getOrDefault(emptySet())
            } else emptySet()
            val motionOutputs = if (enabled) {
                runCatching { definition.motionOutputs(instance) }.getOrDefault(emptySet())
            } else emptySet()
            val overrideProviders = stack.overrides[instance.id].orEmpty().flatMapTo(HashSet()) { cmd ->
                cmd["providers"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            }
            val declaredParameters = if (enabled) {
                runCatching { definition.parameters(instance).mapTo(HashSet()) { it.id } }.getOrDefault(emptySet())
            } else emptySet()
            val writes = definition?.dagWrites ?: definition?.changeWrites
            val reads = definition?.dagReads ?: definition?.cacheReads

            nodes += NodeInfo(
                index = index,
                instance = instance,
                definition = definition,
                enabled = enabled,
                targets = instance.targets.toSet(),
                requires = definition?.requires.orEmpty(),
                optionalUpstream = definition?.optionalUpstream.orEmpty(),
                selectedProviders = selectedProviders,
                parameterProviders = instance.parameterProviders,
                motionInputs = motionInputs,
                motionOutputs = motionOutputs,
                overrideProviders = overrideProviders,
                declaredParameters = declaredParameters,
                exclusiveFamily = definition?.exclusiveFamily,
                reads = reads,
                writes = writes,
                hasOverrides = stack.overrides[instance.id].orEmpty().isNotEmpty(),
                hasPendingWeights = stack.pendingWeightEdits[instance.id].orEmpty().isNotEmpty(),
            )
        }

        val deps = LinkedHashMap<Int, Set<Int>>(nodes.size)
        val waveOf = HashMap<Int, Int>(nodes.size)

        for (pos in nodes.indices) {
            val current = nodes[pos]
            val nodeDeps = LinkedHashSet<Int>()
            var level = 0
            if (current.enabled) {
                for (prevPos in 0 until pos) {
                    val earlier = nodes[prevPos]
                    if (!earlier.enabled) continue
                    if (conflicts(earlier, current, registry)) {
                        nodeDeps += earlier.index
                        val candidateLevel = (waveOf[earlier.index] ?: 0) + 1
                        if (candidateLevel > level) level = candidateLevel
                    }
                }
            }
            deps[current.index] = nodeDeps
            waveOf[current.index] = level
        }

        val grouped = LinkedHashMap<Int, MutableList<Int>>()
        for (node in nodes) {
            val level = waveOf.getValue(node.index)
            grouped.getOrPut(level) { ArrayList() }.add(node.index)
        }
        val waves = grouped.entries
            .sortedBy { it.key }
            .map { (level, indices) -> ModifierDagWave(level, indices.sorted()) }

        return ModifierDagPlan(waves, deps)
    }

    private fun conflicts(earlier: NodeInfo, later: NodeInfo, registry: RigModifierRegistry): Boolean {
        // 1. Explicit capability requirements (required or optional upstream).
        for (cap in later.requires + later.optionalUpstream) {
            if (registry.provides(earlier.instance, cap)) return true
        }
        // 2. Explicit provider, parameter-provider, or override-provider references.
        val earlierId = earlier.instance.id
        if (earlierId in later.selectedProviders.values) return true
        if (earlierId in later.parameterProviders.values) return true
        if (earlierId in later.overrideProviders) return true
        // 3. Motion input/output dependency.
        if (later.motionInputs.any { it in earlier.motionOutputs }) return true
        // 4. Exclusive family overlap.
        if (later.exclusiveFamily != null && later.exclusiveFamily == earlier.exclusiveFamily &&
            later.targets.any { it in earlier.targets }
        ) return true
        // 5. Shared declared parameter IDs.
        if (later.declaredParameters.any { it in earlier.declaredParameters }) return true
        // 6. Overlapping targets (conservative: any shared mesh/deformer/part/layer target serializes).
        if (later.targets.any { it in earlier.targets }) return true
        // 7. Overrides or pending weight edits serialize conservatively.
        if (earlier.hasOverrides || later.hasOverrides || earlier.hasPendingWeights || later.hasPendingWeights) return true

        // 8. Conservative domain/metadata conflict detection.
        val earlierWrites = earlier.writes
        val laterWrites = later.writes
        if (earlierWrites == null || laterWrites == null || earlierWrites.isEmpty() || laterWrites.isEmpty()) {
            return true
        }
        if ("*" in earlierWrites || "*" in laterWrites) return true

        val earlierReads = earlier.reads
        val laterReads = later.reads
        val domainsCompletelyDisjoint =
            earlierWrites.none { it in laterWrites } &&
                (laterReads != null && "*" !in laterReads && earlierWrites.none { it in laterReads }) &&
                (earlierReads != null && "*" !in earlierReads && laterWrites.none { it in earlierReads })

        if (domainsCompletelyDisjoint) return false

        // Both modifiers only write target-scoped domains (mesh/deformer/part) and have disjoint non-empty targets.
        val bothTargetScoped =
            earlier.targets.isNotEmpty() &&
                later.targets.isNotEmpty() &&
                earlierWrites.all { it in targetScopedDomains } &&
                laterWrites.all { it in targetScopedDomains }

        if (bothTargetScoped) return false

        // Otherwise, global domains or unknown reads may overlap — serialize conservatively.
        return true
    }
}

/**
 * Deterministic 3-way object-level merge for parallel wave outputs.
 *
 * Returns `null` if `base -> current` and `base -> candidate` touch any overlapping scalar field
 * or keyed object ID, signaling the evaluator to fall back to serial evaluation on `current` so
 * the final `RigIR` is always 100% bit-identical to serial execution.
 */
object ModifierDagMerge {
    fun mergeIfDisjoint(base: RigIR, current: RigIR, candidate: RigIR): RigIR? {
        if (current == base) return candidate
        if (candidate == base) return current

        fun <T> mergeScalar(b: T, cur: T, cand: T): Pair<Boolean, T> {
            val curChanged = cur != b
            val candChanged = cand != b
            if (curChanged && candChanged && cur != cand) return false to cur
            return true to (if (candChanged) cand else cur)
        }

        val (okCanvas, canvas) = mergeScalar(base.canvas, current.canvas, candidate.canvas)
        if (!okCanvas) return null
        val (okLinks, parameterLinks) = mergeScalar(base.parameterLinks, current.parameterLinks, candidate.parameterLinks)
        if (!okLinks) return null
        val (okTree, parameterTree) = mergeScalar(base.parameterTree, current.parameterTree, candidate.parameterTree)
        if (!okTree) return null
        val (okRoles, parameterRoles) = mergeScalar(base.parameterRoles, current.parameterRoles, candidate.parameterRoles)
        if (!okRoles) return null
        val (okRootChildren, rootChildren) = mergeScalar(base.rootChildren, current.rootChildren, candidate.rootChildren)
        if (!okRootChildren) return null
        val (okRootPart, rootPart) = mergeScalar(base.rootPart, current.rootPart, candidate.rootPart)
        if (!okRootPart) return null
        val (okRenderRoot, renderRoot) = mergeScalar(base.renderRoot, current.renderRoot, candidate.renderRoot)
        if (!okRenderRoot) return null
        val (okTextures, textures) = mergeScalar(base.textures, current.textures, candidate.textures)
        if (!okTextures) return null
        val (okRestPose, restPose) = mergeScalar(base.restPose, current.restPose, candidate.restPose)
        if (!okRestPose) return null
        val (okAuthoring, authoring) = mergeScalar(base.authoring, current.authoring, candidate.authoring)
        if (!okAuthoring) return null
        val (okAdvanced, advanced) = mergeScalar(base.advanced, current.advanced, candidate.advanced)
        if (!okAdvanced) return null
        val (okHitAreas, hitAreas) = mergeScalar(base.hitAreas, current.hitAreas, candidate.hitAreas)
        if (!okHitAreas) return null
        val (okFps, physicsFps) = mergeScalar(base.physics.fps, current.physics.fps, candidate.physics.fps)
        if (!okFps) return null
        val (okGravityX, gravityX) = mergeScalar(base.physics.gravityX, current.physics.gravityX, candidate.physics.gravityX)
        if (!okGravityX) return null
        val (okGravityY, gravityY) = mergeScalar(base.physics.gravityY, current.physics.gravityY, candidate.physics.gravityY)
        if (!okGravityY) return null
        val (okWindX, windX) = mergeScalar(base.physics.windX, current.physics.windX, candidate.physics.windX)
        if (!okWindX) return null
        val (okWindY, windY) = mergeScalar(base.physics.windY, current.physics.windY, candidate.physics.windY)
        if (!okWindY) return null

        val parameters = mergeKeyedList(base.parameters, current.parameters, candidate.parameters, Parameter::id) ?: return null
        val meshes = mergeKeyedList(base.meshes, current.meshes, candidate.meshes, Mesh::id) ?: return null
        val deformers = mergeKeyedList(base.deformers, current.deformers, candidate.deformers, Deformer::id) ?: return null
        val parts = mergeKeyedList(base.parts, current.parts, candidate.parts, Part::id) ?: return null
        val physicsGroups = mergeKeyedList(base.physics.groups, current.physics.groups, candidate.physics.groups, PhysicsGroup::id) ?: return null
        val clips = mergeKeyedList(base.clips, current.clips, candidate.clips, Clip::id) ?: return null
        val glues = mergeKeyedList(base.glues, current.glues, candidate.glues) { it.id ?: "${it.meshA.length}:${it.meshA}${it.meshB}" } ?: return null
        val bones = mergeKeyedList(base.bones, current.bones, candidate.bones, Bone::id) ?: return null
        val surfaceSlices = mergeKeyedList(base.surfaceSlices, current.surfaceSlices, candidate.surfaceSlices, SurfaceSlice::id) ?: return null

        return current.copy(
            canvas = canvas,
            parameters = parameters,
            parameterLinks = parameterLinks,
            parameterTree = parameterTree,
            parameterRoles = parameterRoles,
            parts = parts,
            rootChildren = rootChildren,
            rootPart = rootPart,
            deformers = deformers,
            meshes = meshes,
            glues = glues,
            bones = bones,
            surfaceSlices = surfaceSlices,
            renderRoot = renderRoot,
            textures = textures,
            physics = current.physics.copy(
                fps = physicsFps,
                groups = physicsGroups,
                gravityX = gravityX,
                gravityY = gravityY,
                windX = windX,
                windY = windY,
            ),
            clips = clips,
            restPose = restPose,
            authoring = authoring,
            advanced = advanced,
            hitAreas = hitAreas,
        )
    }

    private fun <T> mergeKeyedList(
        base: List<T>,
        current: List<T>,
        candidate: List<T>,
        keyOf: (T) -> String,
    ): List<T>? {
        if (candidate == base) return current
        if (current == base) return candidate

        val baseById = base.associateBy(keyOf)
        val curById = current.associateBy(keyOf)
        val candById = candidate.associateBy(keyOf)
        if (baseById.size != base.size || curById.size != current.size || candById.size != candidate.size) return null

        // Check whether either branch reordered retained base elements.
        val baseIds = base.map(keyOf)
        val curRetainedOrder = current.map(keyOf).filter { it in baseById }
        val candRetainedOrder = candidate.map(keyOf).filter { it in baseById }
        val curExpectedOrder = baseIds.filter { it in curById }
        val candExpectedOrder = baseIds.filter { it in candById }
        if (curRetainedOrder != curExpectedOrder || candRetainedOrder != candExpectedOrder) return null

        val curTouched = HashSet<String>()
        for ((id, item) in curById) {
            if (baseById[id] != item) curTouched += id
        }
        for (id in baseById.keys) {
            if (id !in curById) curTouched += id
        }

        val candUpdated = HashMap<String, T>()
        val candRemoved = HashSet<String>()
        val candAdded = ArrayList<T>()
        for (item in candidate) {
            val id = keyOf(item)
            val prev = baseById[id]
            when {
                prev == null -> {
                    if (id in curTouched || id in curById) return null
                    candAdded += item
                }
                prev != item -> {
                    if (id in curTouched) return null
                    candUpdated[id] = item
                }
            }
        }
        for (id in baseById.keys) {
            if (id !in candById) {
                if (id in curTouched) return null
                candRemoved += id
            }
        }

        val merged = ArrayList<T>(current.size + candAdded.size)
        for (item in current) {
            val id = keyOf(item)
            if (id in candRemoved) continue
            merged += candUpdated[id] ?: item
        }
        merged += candAdded
        return merged
    }
}
