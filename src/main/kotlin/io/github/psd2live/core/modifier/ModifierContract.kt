package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.core.MotionClips
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Explicit three-tier modifier taxonomy defined by the ADR Phase 2 Wave 2C architecture contract:
 * - [SCAFFOLD_AND_HOST]: Establishes coordinate frames, base deformers, and primary part axes.
 * - [HOST_ADDON]: Attaches to a host/scaffold via explicit [RigModifierDefinition.requires] and optionalUpstream DAG edges.
 * - [EFFECT_MODIFIER]: Pure RigIR -> RigIR effect stage freely reorderable anywhere its target and parameter inputs exist.
 */
internal enum class ModifierRole(val wire: String) {
    SCAFFOLD_AND_HOST("scaffold_and_host"),
    HOST_ADDON("host_addon"),
    EFFECT_MODIFIER("effect_modifier");

    companion object {
        private val HOST_CAPABILITIES = setOf(
            "face/fitted", "face/legacy",
            "eye/fitted", "eye/legacy",
            "brow/fitted", "brow/legacy",
            "mouth/fitted", "mouth/legacy",
            "hair/chains", "hair/legacy",
            "body/legacy",
            "face", "eye", "brow", "mouth", "hair", "body",
        )

        fun fromWireOrNull(wire: String?): ModifierRole? = entries.firstOrNull { it.wire == wire }

        fun infer(
            type: String,
            requires: Set<String> = emptySet(),
            exclusiveFamily: String? = null,
        ): ModifierRole {
            if (type == ModifierAuthorEdits.TYPE) return EFFECT_MODIFIER
            if (type == RigSourceModifiers.SCAFFOLD ||
                type == SkeletonSkinModifier.TYPE ||
                type in RigSourceModifiers.PART_TYPES ||
                exclusiveFamily?.startsWith("base:") == true ||
                RigLegacyBindings.find(type)?.isBase == true
            ) {
                return SCAFFOLD_AND_HOST
            }
            if (RigLegacyBindings.find(type) != null ||
                RigSourceModifiers.SCAFFOLD in requires ||
                requires.any { it in HOST_CAPABILITIES }
            ) {
                return HOST_ADDON
            }
            return EFFECT_MODIFIER
        }

        fun forInstance(
            instance: RigModifierInstance,
            stack: RigModifierStack? = null,
            registry: RigModifierRegistry = RigModifierAlgorithms.registry,
        ): ModifierRole {
            if (instance.type == ModifierAuthorEdits.TYPE) return EFFECT_MODIFIER
            val def = stack?.appliedNodes?.get(instance.id)?.definition(instance)
                ?: registry.definitionOrNull(instance)
            return def?.role ?: infer(instance.type)
        }
    }
}

internal enum class ModifierCapabilityState {
    ACTIVE,
    APPLIED,
    DISABLED_UPSTREAM,
    ORDERED_AFTER,
    MISSING,
}

internal data class ModifierCapabilityInput(
    val capability: String,
    val optional: Boolean,
    val providerId: String?,
    val state: ModifierCapabilityState,
)

internal data class ModifierParameterInput(
    val parameterId: String,
    val providerId: String?,
)

internal data class ModifierInputContract(
    val role: ModifierRole,
    val targets: List<ModifierTarget>,
    val requiredCapabilities: List<ModifierCapabilityInput>,
    val activeOptionalCapabilities: List<ModifierCapabilityInput>,
    val inputParameters: List<ModifierParameterInput>,
    val usesLandmarks: Boolean,
    val motionInputs: List<String>,
)

internal data class ModifierContractEntity(
    val kind: String,
    val id: String,
    val name: String?,
    val change: String,
)

internal data class ModifierOutputContract(
    val parameters: List<ModifierContractEntity>,
    val deformers: List<ModifierContractEntity>,
    val meshes: List<ModifierContractEntity>,
    val parts: List<ModifierContractEntity>,
    val physicsGroups: List<ModifierContractEntity>,
    val motionClips: List<ModifierContractEntity>,
    val relationsAndMasks: List<ModifierContractEntity>,
    val ownedKeyformsCount: Int,
    val totalContributions: Int,
)

internal data class ModifierStackRelations(
    val upstreamProviders: Set<String> = emptySet(),
    val downstreamConsumers: Set<String> = emptySet(),
) {
    companion object {
        val Empty = ModifierStackRelations()
    }
}

internal enum class ModifierMoveViolationKind {
    CONSUMER_BEFORE_PROVIDER,
    PROVIDER_AFTER_CONSUMER,
}

internal data class ModifierMoveViolation(
    val kind: ModifierMoveViolationKind,
    val movingId: String,
    val relatedId: String,
    val detail: String,
)

internal enum class ModifierDiagnosticSeverity {
    ERROR,
    WARNING,
}

internal enum class ModifierDiagnosticKind {
    DISABLED_UPSTREAM,
    INVERTED_ORDER,
    STALE_PROVIDER_BINDING,
    MISSING_DEPENDENCY,
    ORPHANED_OVERRIDES,
    CONFLICTING_OVERRIDES,
    LEGACY_OVERRIDES,
    MISSING_PLUGIN,
    EVALUATION_FAILED,
}

internal sealed interface ModifierFixAction {
    data class EnableUpstream(
        val providerIds: List<String>,
        val moveInstanceId: String? = null,
        val moveDestinationIndex: Int? = null,
    ) : ModifierFixAction

    data class MoveAfterDependencies(
        val instanceId: String,
        val destinationIndex: Int,
        val providerIds: List<String>,
    ) : ModifierFixAction

    data class RebindProviders(
        val instanceId: String,
        val type: String,
        val updatedConfig: JsonObject,
        val providerIds: List<String>,
    ) : ModifierFixAction

    data class PruneOrphanedOverrides(
        val instanceId: String,
        val orphanedCount: Int,
    ) : ModifierFixAction

    data class ExtractManualOverrides(
        val instanceId: String,
        val commandCount: Int,
    ) : ModifierFixAction

    data class RetryEvaluation(
        val instanceId: String,
    ) : ModifierFixAction
}

internal data class ModifierDiagnostic(
    val severity: ModifierDiagnosticSeverity,
    val kind: ModifierDiagnosticKind,
    val relatedIds: List<String> = emptyList(),
    val capabilities: List<String> = emptyList(),
    val count: Int = 0,
    val sanitizedDetail: String? = null,
    val fixes: List<ModifierFixAction> = emptyList(),
)

internal data class ModifierContractSnapshot(
    val instanceId: String,
    val role: ModifierRole,
    val inputs: ModifierInputContract,
    val outputs: ModifierOutputContract,
    val relations: ModifierStackRelations,
    val diagnostics: List<ModifierDiagnostic>,
)

/**
 * Pure white-box contract analyzer for modifier inputs, outputs, upstream/downstream dependency highlighting,
 * interactive drag-order pre-checks, and structured one-click repair diagnostics.
 */
internal object ModifierContractAnalysis {

    fun inspect(
        stack: RigModifierStack,
        instanceId: String,
        reports: Map<String, JsonObject>,
        registry: RigModifierRegistry = RigModifierAlgorithms.registry,
    ): ModifierContractSnapshot? {
        val index = stack.instances.indexOfFirst { it.id == instanceId }
        if (index < 0) return null
        val instance = stack.instances[index]
        val role = ModifierRole.forInstance(instance, stack, registry)
        val definition = resolveDefinition(stack, instance, registry)
        val allEdges = computeUpstreamMap(stack, reports, registry)
        val relations = relationsFromEdges(instanceId, allEdges)
        val inputs = buildInputs(stack, index, instance, role, definition, reports, registry)
        val outputs = buildOutputs(reports[instanceId])
        val diagnostics = buildDiagnostics(stack, index, instance, definition, inputs, reports[instanceId], registry)
        return ModifierContractSnapshot(
            instanceId = instanceId,
            role = role,
            inputs = inputs,
            outputs = outputs,
            relations = relations,
            diagnostics = diagnostics,
        )
    }

    fun relations(
        stack: RigModifierStack,
        reports: Map<String, JsonObject>,
        selectedId: String?,
        registry: RigModifierRegistry = RigModifierAlgorithms.registry,
    ): ModifierStackRelations {
        if (selectedId == null || stack.instances.none { it.id == selectedId }) {
            return ModifierStackRelations.Empty
        }
        return relationsFromEdges(selectedId, computeUpstreamMap(stack, reports, registry))
    }

    /**
     * Checks whether moving [movingId] to [destinationIndex] (index in the resulting instances list)
     * violates any upstream provider or downstream consumer dependency edge.
     */
    fun validateMove(
        stack: RigModifierStack,
        movingId: String,
        destinationIndex: Int,
        reports: Map<String, JsonObject> = emptyMap(),
        registry: RigModifierRegistry = RigModifierAlgorithms.registry,
    ): ModifierMoveViolation? {
        val currentIndex = stack.instances.indexOfFirst { it.id == movingId }
        if (currentIndex < 0 || destinationIndex !in stack.instances.indices || currentIndex == destinationIndex) {
            return null
        }
        if (stack.isLockedApplied(movingId)) {
            return ModifierMoveViolation(
                kind = ModifierMoveViolationKind.CONSUMER_BEFORE_PROVIDER,
                movingId = movingId,
                relatedId = movingId,
                detail = "applied",
            )
        }
        val candidate = stack.move(movingId, destinationIndex)
        val posById = candidate.instances.withIndex().associate { it.value.id to it.index }
        val movedPos = posById.getValue(movingId)

        // Check every enabled consumer in candidate order against its required providers.
        val creatorByEntity = entityCreators(stack, reports)
        for ((idx, consumer) in candidate.instances.withIndex()) {
            if (!consumer.enabled) continue
            val def = resolveDefinition(candidate, consumer, registry)
            val explicitProviders = if (def != null) runCatching { def.providers(consumer) }.getOrDefault(emptyMap()) else emptyMap()

            // 1. Explicit and required capability providers.
            if (def != null) {
                for (req in def.requires) {
                    val explicitId = explicitProviders[req]
                    for (target in consumer.targets) {
                        val appliedSatisfies = candidate.appliedCapabilities.any { cap ->
                            registry.provides(cap, req) && target in cap.targets && (explicitId == null || cap.id == explicitId)
                        }
                        if (appliedSatisfies) continue
                        val earlier = candidate.instances.subList(0, idx).any { prev ->
                            prev.enabled && instanceProvides(candidate, prev, req, registry) &&
                                target in prev.targets && (explicitId == null || prev.id == explicitId)
                        }
                        if (!earlier) {
                            val laterProvider = candidate.instances.subList(idx + 1, candidate.instances.size).firstOrNull { later ->
                                later.enabled && instanceProvides(candidate, later, req, registry) &&
                                    target in later.targets && (explicitId == null || later.id == explicitId)
                            }
                            if (laterProvider != null) {
                                return violationForPair(movingId, movedPos, consumer.id, idx, laterProvider.id, posById.getValue(laterProvider.id), req)
                            }
                        }
                    }
                }
            }

            // 2. Parameter providers.
            for ((param, providerId) in consumer.parameterProviders) {
                val providerPos = posById[providerId] ?: continue
                if (candidate.instances[providerPos].enabled && providerPos > idx) {
                    return violationForPair(movingId, movedPos, consumer.id, idx, providerId, providerPos, param)
                }
            }

            // 3. Motion clip dependencies.
            val motionIn = if (def != null) runCatching { def.motionInputs(consumer) }.getOrDefault(emptySet()) else emptySet()
            if (motionIn.isNotEmpty()) {
                for (laterIdx in idx + 1..candidate.instances.lastIndex) {
                    val later = candidate.instances[laterIdx]
                    if (!later.enabled) continue
                    val laterDef = resolveDefinition(candidate, later, registry) ?: continue
                    val overlap = motionIn.intersect(runCatching { laterDef.motionOutputs(later) }.getOrDefault(emptySet()))
                    if (overlap.isNotEmpty()) {
                        return violationForPair(movingId, movedPos, consumer.id, idx, later.id, laterIdx, overlap.first())
                    }
                }
            }

            // 4. Generated-override & manual-edit stage creators.
            for (cmd in candidate.overrides[consumer.id].orEmpty()) {
                for (prov in cmd["providers"]?.jsonArray.orEmpty()) {
                    val pid = prov.jsonPrimitive.contentOrNull ?: continue
                    val pPos = posById[pid] ?: continue
                    if (candidate.instances[pPos].enabled && pPos > idx) {
                        return violationForPair(movingId, movedPos, consumer.id, idx, pid, pPos, "override")
                    }
                }
            }
            if (consumer.type == ModifierAuthorEdits.TYPE) {
                for (entity in authorReferencedEntities(consumer, candidate.overrides[consumer.id].orEmpty())) {
                    val creatorId = creatorByEntity[entity] ?: continue
                    val creatorPos = posById[creatorId] ?: continue
                    if (candidate.instances[creatorPos].enabled && creatorPos > idx) {
                        return violationForPair(movingId, movedPos, consumer.id, idx, creatorId, creatorPos, "${entity.first}:${entity.second}")
                    }
                }
            }
        }
        return null
    }

    /** Sanitizes raw runtime exceptions into concise, non-stacktrace diagnostic summaries. */
    fun sanitizeErrorDetail(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val firstLine = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("at ") }
            ?: return null
        val stripped = firstLine
            .replace(Regex("^[a-zA-Z0-9_.]+Exception:\\s*"), "")
            .replace(Regex("^[a-zA-Z0-9_.]+Error:\\s*"), "")
            .trim()
        return stripped.takeIf { it.isNotEmpty() }?.take(180)
    }

    private fun violationForPair(
        movingId: String,
        movedPos: Int,
        consumerId: String,
        consumerPos: Int,
        providerId: String,
        providerPos: Int,
        detail: String,
    ): ModifierMoveViolation =
        if (movingId == consumerId || movedPos == consumerPos) {
            ModifierMoveViolation(
                kind = ModifierMoveViolationKind.CONSUMER_BEFORE_PROVIDER,
                movingId = movingId,
                relatedId = providerId,
                detail = detail,
            )
        } else {
            ModifierMoveViolation(
                kind = ModifierMoveViolationKind.PROVIDER_AFTER_CONSUMER,
                movingId = movingId,
                relatedId = consumerId,
                detail = detail,
            )
        }

    private fun relationsFromEdges(
        selectedId: String,
        upstreamById: Map<String, Set<String>>,
    ): ModifierStackRelations {
        val upstream = upstreamById[selectedId].orEmpty()
        val downstream = LinkedHashSet<String>()
        for ((consumerId, providers) in upstreamById) {
            if (consumerId != selectedId && selectedId in providers) {
                downstream += consumerId
            }
        }
        return ModifierStackRelations(
            upstreamProviders = upstream,
            downstreamConsumers = downstream,
        )
    }

    private fun computeUpstreamMap(
        stack: RigModifierStack,
        reports: Map<String, JsonObject>,
        registry: RigModifierRegistry,
    ): Map<String, Set<String>> {
        val instanceIds = stack.instances.mapTo(HashSet()) { it.id }
        val creatorByEntity = entityCreators(stack, reports)
        val paramProducerById = parameterCreators(stack, reports)
        val result = LinkedHashMap<String, Set<String>>(stack.instances.size)

        for ((index, instance) in stack.instances.withIndex()) {
            val providers = LinkedHashSet<String>()
            val def = resolveDefinition(stack, instance, registry)
            val prefix = stack.instances.subList(0, index)
            val explicit = if (def != null) runCatching { def.providers(instance) }.getOrDefault(emptyMap()) else emptyMap()
            for (pid in explicit.values) {
                if (pid in instanceIds && pid != instance.id) providers += pid
            }
            if (def != null) {
                val targetSet = instance.targets.toSet()
                val scaffoldId = instance.config["scaffold"]?.jsonPrimitive?.contentOrNull
                for (req in def.requires) {
                    val explicitId = explicit[req]
                    prefix.lastOrNull { prev ->
                        prev.enabled && instanceProvides(stack, prev, req, registry) &&
                            (targetSet.isEmpty() || prev.targets.any(targetSet::contains)) &&
                            (explicitId == null || prev.id == explicitId)
                    }?.let { providers += it.id }
                }
                for (opt in def.optionalUpstream) {
                    prefix.filter { prev ->
                        prev.enabled && instanceProvides(stack, prev, opt, registry) &&
                            (scaffoldId != null && prev.config["scaffold"]?.jsonPrimitive?.contentOrNull == scaffoldId ||
                                prev.targets.any(targetSet::contains))
                    }.forEach { providers += it.id }
                }
                val motionIn = runCatching { def.motionInputs(instance) }.getOrDefault(emptySet())
                if (motionIn.isNotEmpty()) {
                    for (prev in prefix) {
                        if (!prev.enabled) continue
                        val prevDef = resolveDefinition(stack, prev, registry) ?: continue
                        val motionOut = runCatching { prevDef.motionOutputs(prev) }.getOrDefault(emptySet())
                        if (motionOut.any(motionIn::contains)) providers += prev.id
                    }
                }
            }
            for (pid in instance.parameterProviders.values) {
                if (pid in instanceIds && pid != instance.id) providers += pid
            }
            for (paramId in extractConfigInputParameters(instance)) {
                val explicitPid = instance.parameterProviders[paramId]
                if (explicitPid != null && explicitPid in instanceIds && explicitPid != instance.id) {
                    providers += explicitPid
                } else {
                    val prod = paramProducerById[paramId]
                    if (prod != null && prod != instance.id && prefix.any { it.id == prod }) {
                        providers += prod
                    }
                }
            }
            for (cmd in stack.overrides[instance.id].orEmpty()) {
                for (p in cmd["providers"]?.jsonArray.orEmpty()) {
                    val pid = p.jsonPrimitive.contentOrNull ?: continue
                    if (pid in instanceIds && pid != instance.id) providers += pid
                }
            }
            if (instance.type == ModifierAuthorEdits.TYPE) {
                for (entity in authorReferencedEntities(instance, stack.overrides[instance.id].orEmpty())) {
                    val creator = creatorByEntity[entity]
                    if (creator != null && creator != instance.id && prefix.any { it.id == creator }) {
                        providers += creator
                    }
                }
            }
            result[instance.id] = providers
        }
        return result
    }

    private fun buildInputs(
        stack: RigModifierStack,
        index: Int,
        instance: RigModifierInstance,
        role: ModifierRole,
        definition: RigModifierDefinition?,
        reports: Map<String, JsonObject>,
        registry: RigModifierRegistry,
    ): ModifierInputContract {
        val prefix = stack.instances.subList(0, index)
        val suffix = stack.instances.subList(index + 1, stack.instances.size)
        val explicit = if (definition != null) runCatching { definition.providers(instance) }.getOrDefault(emptyMap()) else emptyMap()
        val targetSet = instance.targets.toSet()
        val scaffoldId = instance.config["scaffold"]?.jsonPrimitive?.contentOrNull

        val required = definition?.requires.orEmpty().sorted().map { cap ->
            val explicitId = explicit[cap]
            val appliedMatch = stack.appliedCapabilities.firstOrNull { applied ->
                registry.provides(applied, cap) &&
                    (targetSet.isEmpty() || instance.targets.all { it in applied.targets }) &&
                    (explicitId == null || applied.id == explicitId)
            }
            if (appliedMatch != null) {
                ModifierCapabilityInput(cap, optional = false, providerId = appliedMatch.id, state = ModifierCapabilityState.APPLIED)
            } else {
                val activeUpstream = prefix.lastOrNull { prev ->
                    prev.enabled && instanceProvides(stack, prev, cap, registry) &&
                        (targetSet.isEmpty() || prev.targets.any(targetSet::contains)) &&
                        (explicitId == null || prev.id == explicitId)
                }
                if (activeUpstream != null && (targetSet.isEmpty() || instance.targets.all { t ->
                        prefix.any { p -> p.enabled && instanceProvides(stack, p, cap, registry) && t in p.targets && (explicitId == null || p.id == explicitId) } ||
                            stack.appliedCapabilities.any { a -> registry.provides(a, cap) && t in a.targets && (explicitId == null || a.id == explicitId) }
                    })
                ) {
                    ModifierCapabilityInput(cap, optional = false, providerId = activeUpstream.id, state = ModifierCapabilityState.ACTIVE)
                } else {
                    val disabledUpstream = prefix.lastOrNull { prev ->
                        !prev.enabled && instanceProvides(stack, prev, cap, registry) &&
                            (targetSet.isEmpty() || prev.targets.any(targetSet::contains)) &&
                            (explicitId == null || prev.id == explicitId)
                    }
                    val laterMatch = suffix.firstOrNull { later ->
                        instanceProvides(stack, later, cap, registry) &&
                            (targetSet.isEmpty() || later.targets.any(targetSet::contains)) &&
                            (explicitId == null || later.id == explicitId)
                    }
                    when {
                        disabledUpstream != null -> ModifierCapabilityInput(
                            cap, optional = false, providerId = disabledUpstream.id, state = ModifierCapabilityState.DISABLED_UPSTREAM,
                        )
                        laterMatch != null -> ModifierCapabilityInput(
                            cap, optional = false, providerId = laterMatch.id, state = ModifierCapabilityState.ORDERED_AFTER,
                        )
                        else -> ModifierCapabilityInput(
                            cap, optional = false, providerId = explicitId, state = ModifierCapabilityState.MISSING,
                        )
                    }
                }
            }
        }

        val activeOptional = definition?.optionalUpstream.orEmpty().sorted().mapNotNull { cap ->
            val upstream = prefix.lastOrNull { prev ->
                prev.enabled && instanceProvides(stack, prev, cap, registry) &&
                    (scaffoldId != null && prev.config["scaffold"]?.jsonPrimitive?.contentOrNull == scaffoldId ||
                        prev.targets.any(targetSet::contains))
            }
            if (upstream != null) {
                ModifierCapabilityInput(cap, optional = true, providerId = upstream.id, state = ModifierCapabilityState.ACTIVE)
            } else {
                val applied = stack.appliedCapabilities.lastOrNull { a ->
                    registry.provides(a, cap) &&
                        (scaffoldId != null && a.config["scaffold"]?.jsonPrimitive?.contentOrNull == scaffoldId ||
                            a.targets.any(targetSet::contains))
                }
                applied?.let {
                    ModifierCapabilityInput(cap, optional = true, providerId = it.id, state = ModifierCapabilityState.APPLIED)
                }
            }
        }

        val paramCreators = parameterCreators(stack, reports)
        val paramIds = (instance.parameterProviders.keys + extractConfigInputParameters(instance)).distinct()
        val inputParameters = paramIds.map { paramId ->
            val pid = instance.parameterProviders[paramId]
                ?: paramCreators[paramId]?.takeIf { creator -> prefix.any { it.id == creator } }
            ModifierParameterInput(paramId, pid)
        }

        val usesLandmarks = role != ModifierRole.EFFECT_MODIFIER ||
            instance.type == RigSourceModifiers.SCAFFOLD ||
            instance.type in RigSourceModifiers.PART_TYPES ||
            RigLegacyBindings.find(instance.type) != null
        val motionInputs = if (definition != null) {
            runCatching { definition.motionInputs(instance) }.getOrDefault(emptySet()).sorted()
        } else {
            emptyList()
        }

        return ModifierInputContract(
            role = role,
            targets = instance.targets,
            requiredCapabilities = required,
            activeOptionalCapabilities = activeOptional,
            inputParameters = inputParameters,
            usesLandmarks = usesLandmarks,
            motionInputs = motionInputs,
        )
    }

    private fun buildOutputs(report: JsonObject?): ModifierOutputContract {
        if (report == null) {
            return ModifierOutputContract(
                parameters = emptyList(),
                deformers = emptyList(),
                meshes = emptyList(),
                parts = emptyList(),
                physicsGroups = emptyList(),
                motionClips = emptyList(),
                relationsAndMasks = emptyList(),
                ownedKeyformsCount = 0,
                totalContributions = 0,
            )
        }
        val parameters = ArrayList<ModifierContractEntity>()
        val deformers = ArrayList<ModifierContractEntity>()
        val meshes = ArrayList<ModifierContractEntity>()
        val parts = ArrayList<ModifierContractEntity>()
        val physicsGroups = ArrayList<ModifierContractEntity>()
        val motionClips = ArrayList<ModifierContractEntity>()
        val relationsAndMasks = ArrayList<ModifierContractEntity>()

        val contributions = report["contributions"]?.jsonArray.orEmpty()
        for (raw in contributions) {
            val item = raw.jsonObject
            val kind = item["kind"]?.jsonPrimitive?.contentOrNull ?: continue
            val id = item["id"]?.jsonPrimitive?.contentOrNull ?: continue
            val change = item["change"]?.jsonPrimitive?.contentOrNull ?: "modified"
            val name = item["name"]?.jsonPrimitive?.contentOrNull
            val maskTarget = item["mask"]?.jsonObject?.get("target")?.jsonPrimitive?.contentOrNull
            val entity = ModifierContractEntity(
                kind = if (maskTarget != null) "mesh" else kind,
                id = maskTarget ?: id,
                name = name,
                change = change,
            )
            if (maskTarget != null) {
                relationsAndMasks += entity
                continue
            }
            when (kind) {
                "parameter" -> parameters += entity
                "deformer", "warp", "rotation" -> deformers += entity
                "mesh" -> meshes += entity
                "part" -> parts += entity
                "physics" -> physicsGroups += entity
                "motion" -> motionClips += entity
                else -> relationsAndMasks += entity
            }
        }
        val keyformsCount = report["owned_keyforms"]?.jsonArray?.size ?: 0
        return ModifierOutputContract(
            parameters = parameters,
            deformers = deformers,
            meshes = meshes,
            parts = parts,
            physicsGroups = physicsGroups,
            motionClips = motionClips,
            relationsAndMasks = relationsAndMasks,
            ownedKeyformsCount = keyformsCount,
            totalContributions = contributions.size,
        )
    }

    private fun buildDiagnostics(
        stack: RigModifierStack,
        index: Int,
        instance: RigModifierInstance,
        definition: RigModifierDefinition?,
        inputs: ModifierInputContract,
        report: JsonObject?,
        registry: RigModifierRegistry,
    ): List<ModifierDiagnostic> {
        val diagnostics = ArrayList<ModifierDiagnostic>()
        val status = report?.get("status")?.jsonPrimitive?.contentOrNull
        val prefix = stack.instances.subList(0, index)
        val suffix = stack.instances.subList(index + 1, stack.instances.size)
        val isLocked = stack.isLockedApplied(instance.id)

        // 1. Missing plugin diagnostic.
        if (status == "missing_plugin") {
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.MISSING_PLUGIN,
            )
        }

        // 2. Dependency & ordering diagnostics (disabled upstream, inverted order, stale provider binding, missing capability).
        val disabledProviders = LinkedHashSet<String>()
        val disabledCaps = LinkedHashSet<String>()
        val laterProviders = LinkedHashSet<String>()
        val laterCaps = LinkedHashSet<String>()
        val missingCaps = LinkedHashSet<String>()

        for (req in inputs.requiredCapabilities) {
            when (req.state) {
                ModifierCapabilityState.ACTIVE, ModifierCapabilityState.APPLIED -> Unit
                ModifierCapabilityState.DISABLED_UPSTREAM -> {
                    req.providerId?.let(disabledProviders::add)
                    disabledCaps += req.capability
                }
                ModifierCapabilityState.ORDERED_AFTER -> {
                    req.providerId?.let(laterProviders::add)
                    laterCaps += req.capability
                }
                ModifierCapabilityState.MISSING -> {
                    missingCaps += req.capability
                }
            }
        }

        // Also inspect report missing_dependencies if any were reported by the evaluator.
        val reportedMissing = report?.get("missing_dependencies")?.jsonArray.orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }
        for (cap in reportedMissing) {
            if (cap in disabledCaps || cap in laterCaps || cap in missingCaps) continue
            val targetSet = instance.targets.toSet()
            val dis = prefix.lastOrNull { !it.enabled && instanceProvides(stack, it, cap, registry) && (targetSet.isEmpty() || it.targets.any(targetSet::contains)) }
            val lat = suffix.firstOrNull { instanceProvides(stack, it, cap, registry) && (targetSet.isEmpty() || it.targets.any(targetSet::contains)) }
            when {
                dis != null -> {
                    disabledProviders += dis.id
                    disabledCaps += cap
                }
                lat != null -> {
                    laterProviders += lat.id
                    laterCaps += cap
                }
                else -> missingCaps += cap
            }
        }

        // Check if missingCaps can actually be repaired by rebinding a stale explicit provider ID to an active upstream candidate!
        val rebindFix = if (!isLocked && missingCaps.isNotEmpty()) {
            computeRebindFix(stack, index, instance, missingCaps, registry)
        } else null

        if (disabledProviders.isNotEmpty()) {
            val fixes = if (!isLocked) {
                listOf(ModifierFixAction.EnableUpstream(providerIds = disabledProviders.toList()))
            } else emptyList()
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.DISABLED_UPSTREAM,
                relatedIds = disabledProviders.toList(),
                capabilities = disabledCaps.toList(),
                fixes = fixes,
            )
        }

        if (laterProviders.isNotEmpty()) {
            val latestPos = laterProviders.mapNotNull { pid ->
                stack.instances.indexOfFirst { it.id == pid }.takeIf { it >= 0 }
            }.maxOrNull()
            val disabledInLater = laterProviders.filter { pid ->
                stack.instances.firstOrNull { it.id == pid }?.enabled == false
            }
            val fixes = buildList {
                if (!isLocked && latestPos != null && latestPos > index) {
                    if (disabledInLater.isNotEmpty()) {
                        add(
                            ModifierFixAction.EnableUpstream(
                                providerIds = disabledInLater,
                                moveInstanceId = instance.id,
                                moveDestinationIndex = latestPos,
                            ),
                        )
                    } else {
                        add(
                            ModifierFixAction.MoveAfterDependencies(
                                instanceId = instance.id,
                                destinationIndex = latestPos,
                                providerIds = laterProviders.toList(),
                            ),
                        )
                    }
                }
            }
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.INVERTED_ORDER,
                relatedIds = laterProviders.toList(),
                capabilities = laterCaps.toList(),
                fixes = fixes,
            )
        }

        if (rebindFix != null) {
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.STALE_PROVIDER_BINDING,
                relatedIds = rebindFix.providerIds,
                capabilities = missingCaps.toList(),
                fixes = listOf(rebindFix),
            )
        } else if (missingCaps.isNotEmpty() || (status == "missing_dependency" && disabledProviders.isEmpty() && laterProviders.isEmpty())) {
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.MISSING_DEPENDENCY,
                capabilities = missingCaps.ifEmpty { reportedMissing }.toList(),
            )
        }

        // 3. Override issues (orphaned vs conflict) & legacy attached overrides.
        val overrideIssues = report?.get("override_issues")?.jsonArray.orEmpty().map { it.jsonObject }
        val orphanedCount = overrideIssues.count { it["kind"]?.jsonPrimitive?.contentOrNull == "orphaned" }
        val conflictCount = overrideIssues.count { it["kind"]?.jsonPrimitive?.contentOrNull == "conflict" }
        val rawOverrides = stack.overrides[instance.id].orEmpty()

        if (orphanedCount > 0) {
            val fixes = buildList {
                if (!isLocked && rawOverrides.isNotEmpty()) {
                    add(ModifierFixAction.PruneOrphanedOverrides(instance.id, orphanedCount))
                    if (instance.type != ModifierAuthorEdits.TYPE && rawOverrides.size > orphanedCount) {
                        add(ModifierFixAction.ExtractManualOverrides(instance.id, rawOverrides.size))
                    }
                }
            }
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.ORPHANED_OVERRIDES,
                count = orphanedCount,
                fixes = fixes,
            )
        } else if (conflictCount > 0) {
            val fixes = if (!isLocked && instance.type != ModifierAuthorEdits.TYPE && rawOverrides.isNotEmpty()) {
                listOf(ModifierFixAction.ExtractManualOverrides(instance.id, rawOverrides.size))
            } else emptyList()
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.WARNING,
                kind = ModifierDiagnosticKind.CONFLICTING_OVERRIDES,
                count = conflictCount,
                fixes = fixes,
            )
        } else if (!isLocked && instance.type != ModifierAuthorEdits.TYPE && rawOverrides.isNotEmpty()) {
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.WARNING,
                kind = ModifierDiagnosticKind.LEGACY_OVERRIDES,
                count = rawOverrides.size,
                fixes = listOf(ModifierFixAction.ExtractManualOverrides(instance.id, rawOverrides.size)),
            )
        }

        // 4. Runtime failure diagnostic (translated cleanly without raw exception class dumps).
        val rawFailure = report?.get("error")?.jsonPrimitive?.contentOrNull ?: stack.initializationFailures[instance.id]
        if ((status == "failed" || rawFailure != null) &&
            diagnostics.none { it.kind == ModifierDiagnosticKind.STALE_PROVIDER_BINDING || it.kind == ModifierDiagnosticKind.INVERTED_ORDER || it.kind == ModifierDiagnosticKind.DISABLED_UPSTREAM }
        ) {
            val fixes = if (!isLocked && instance.enabled) {
                listOf(ModifierFixAction.RetryEvaluation(instance.id))
            } else emptyList()
            diagnostics += ModifierDiagnostic(
                severity = ModifierDiagnosticSeverity.ERROR,
                kind = ModifierDiagnosticKind.EVALUATION_FAILED,
                sanitizedDetail = sanitizeErrorDetail(rawFailure),
                fixes = fixes,
            )
        }

        return diagnostics
    }

    private fun computeRebindFix(
        stack: RigModifierStack,
        index: Int,
        instance: RigModifierInstance,
        missingCaps: Set<String>,
        registry: RigModifierRegistry,
    ): ModifierFixAction.RebindProviders? {
        val spec = RigLegacyBindings.find(instance.type)
        val isPart = instance.type in RigSourceModifiers.PART_TYPES
        if (spec == null && !isPart) return null

        val available = stack.appliedCapabilities +
            stack.instances.subList(0, index).filter { it.enabled }.map { it.capability() }
        var nextConfig = instance.config
        val reboundIds = ArrayList<String>()

        fun candidateFor(cap: String, scaffoldFilter: JsonObject?): String? =
            available.lastOrNull { cand ->
                cand.id != null &&
                    registry.provides(cand, cap) &&
                    instance.targets.all { it in cand.targets } &&
                    (cap == RigSourceModifiers.SCAFFOLD || scaffoldFilter == null || cand.config["scaffold"] == scaffoldFilter["scaffold"])
            }?.id

        if (RigSourceModifiers.SCAFFOLD in missingCaps || instance.config["scaffold"] == null) {
            val newScaffold = candidateFor(RigSourceModifiers.SCAFFOLD, null)
            if (newScaffold != null && newScaffold != instance.config["scaffold"]?.jsonPrimitive?.contentOrNull) {
                nextConfig = JsonObject(nextConfig + ("scaffold" to JsonPrimitive(newScaffold)))
                reboundIds += newScaffold
            }
        }
        if (spec != null) {
            val baseCap = spec.module?.base
            if (baseCap != null && (baseCap in missingCaps || nextConfig["base"] == null)) {
                val newBase = candidateFor(baseCap, nextConfig)
                if (newBase != null && newBase != nextConfig["base"]?.jsonPrimitive?.contentOrNull) {
                    nextConfig = JsonObject(nextConfig + ("base" to JsonPrimitive(newBase)))
                    reboundIds += newBase
                }
            }
            if (spec.related.isNotEmpty()) {
                val currentDeps = nextConfig["dependencies"]?.jsonObject.orEmpty().toMutableMap()
                var depChanged = false
                for (rel in spec.related) {
                    val curId = currentDeps[rel]?.jsonPrimitive?.contentOrNull
                    val curValid = curId != null && available.any { it.id == curId && registry.provides(it, rel) }
                    if (!curValid) {
                        val replacement = candidateFor(rel, nextConfig)
                        if (replacement != null) {
                            currentDeps[rel] = JsonPrimitive(replacement)
                            reboundIds += replacement
                            depChanged = true
                        }
                    }
                }
                if (depChanged) {
                    nextConfig = JsonObject(nextConfig + ("dependencies" to JsonObject(currentDeps)))
                }
            }
        }
        return if (reboundIds.isNotEmpty() && nextConfig != instance.config) {
            ModifierFixAction.RebindProviders(
                instanceId = instance.id,
                type = instance.type,
                updatedConfig = nextConfig,
                providerIds = reboundIds.distinct(),
            )
        } else null
    }

    private fun resolveDefinition(
        stack: RigModifierStack,
        instance: RigModifierInstance,
        registry: RigModifierRegistry,
    ): RigModifierDefinition? =
        stack.appliedNodes[instance.id]?.definition(instance) ?: registry.definitionOrNull(instance)

    private fun instanceProvides(
        stack: RigModifierStack,
        instance: RigModifierInstance,
        capability: String,
        registry: RigModifierRegistry,
    ): Boolean =
        stack.appliedNodes[instance.id]?.capability?.let { registry.provides(it, capability) }
            ?: registry.provides(instance, capability)

    private fun extractConfigInputParameters(instance: RigModifierInstance): List<String> = when (instance.type) {
        "physics" -> runCatching { RigPhysicsEdit.fromJson(instance.config).inputs.map { it.parameter } }.getOrDefault(emptyList())
        "swing" -> runCatching { RigSwingEdit.fromJson(instance.config).parameterIds }.getOrDefault(emptyList())
        "simulation" -> runCatching {
            val sim = RigSimEdit.fromJson(instance.config)
            (sim.inputs.map { it.parameter } + sim.staticInputs.orEmpty() + sim.forcedInputs).distinct()
        }.getOrDefault(emptyList())
        "motion" -> runCatching { MotionClips.fromJson(instance.config).curves.map { it.parameterId } }.getOrDefault(emptyList())
        else -> emptyList()
    }.distinct()

    private fun entityCreators(
        stack: RigModifierStack,
        reports: Map<String, JsonObject>,
    ): Map<Pair<String, String>, String> {
        val creators = HashMap<Pair<String, String>, String>()
        for (inst in stack.instances) {
            val report = reports[inst.id] ?: continue
            for (raw in report["contributions"]?.jsonArray.orEmpty()) {
                val obj = raw.jsonObject
                if (obj["change"]?.jsonPrimitive?.contentOrNull != "added") continue
                val kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: continue
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                creators.putIfAbsent(kind to id, inst.id)
            }
        }
        return creators
    }

    private fun parameterCreators(
        stack: RigModifierStack,
        reports: Map<String, JsonObject>,
    ): Map<String, String> {
        val creators = HashMap<String, String>()
        for (inst in stack.instances) {
            if (!inst.enabled) continue
            val report = reports[inst.id] ?: continue
            for (raw in report["contributions"]?.jsonArray.orEmpty()) {
                val obj = raw.jsonObject
                if (obj["kind"]?.jsonPrimitive?.contentOrNull != "parameter") continue
                if (obj["change"]?.jsonPrimitive?.contentOrNull !in setOf("added", "modified")) continue
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                creators[id] = inst.id
            }
        }
        return creators
    }

    private fun authorReferencedEntities(
        instance: RigModifierInstance,
        commands: List<JsonObject>,
    ): Set<Pair<String, String>> {
        val referenced = LinkedHashSet<Pair<String, String>>()
        for (t in instance.targets) referenced += t.kind to t.id
        for (cmd in commands) {
            cmd["mesh_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "mesh" to it }
            cmd["deformer_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "deformer" to it }
            cmd["parameter_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "parameter" to it }
            cmd["part_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "part" to it }
            cmd["bone_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "bone" to it }
            cmd["target"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                when {
                    raw.startsWith("mesh:") -> referenced += "mesh" to raw.removePrefix("mesh:")
                    raw.startsWith("deformer:") -> referenced += "deformer" to raw.removePrefix("deformer:")
                    raw.startsWith("warp:") -> referenced += "deformer" to raw.removePrefix("warp:")
                    raw.startsWith("rotation:") -> referenced += "deformer" to raw.removePrefix("rotation:")
                    raw.startsWith("parameter:") -> referenced += "parameter" to raw.removePrefix("parameter:")
                    raw.startsWith("part:") -> referenced += "part" to raw.removePrefix("part:")
                    raw.startsWith("bone:") -> referenced += "bone" to raw.removePrefix("bone:")
                }
            }
        }
        return referenced
    }
}
