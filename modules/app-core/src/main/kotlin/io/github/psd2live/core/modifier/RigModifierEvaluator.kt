/**
 * Registry, evaluation cache, and ordered/DAG-parallel evaluator for rig modifier stacks.
 * Supports dependency validation, failure isolation, override replay, and prefix/node application.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithm.worker.AlgorithmResultValidation
import io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.core.GeneratedOverrideIssue
import io.github.psd2live.core.RigBuildProfile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import java.util.concurrent.atomic.AtomicBoolean

/** An adapter for a version of an existing algorithm; it receives the actual preceding result. */
data class RigModifierDefinition(
    val type: String,
    val version: Int,
    val requires: Set<String> = emptySet(),
    val exclusiveFamily: String? = null,
    val role: ModifierRole = ModifierRole.infer(type, requires, exclusiveFamily),
    val parameters: (RigModifierInstance) -> List<Parameter> = { emptyList() },
    val validate: (RigIR, RigModifierInstance) -> Unit = { _, _ -> },
    val composableKinds: Set<String> = emptySet(),
    val providers: (RigModifierInstance) -> Map<String, String> = { emptyMap() },
    val appliedConfig: (RigModifierInstance) -> JsonObject = { JsonObject(emptyMap()) },
    /** Explicit composable transformations, distinct from reusing an unchanged standard definition. */
    val resolveParameter: (RigModifierInstance, Parameter, Parameter) -> Parameter? = { _, _, _ -> null },
    val references: (RigIR, RigIR, RigModifierInstance) -> List<ModifierContribution> = { _, _, _ -> emptyList() },
    val motionInputs: (RigModifierInstance) -> Set<String> = { emptySet() },
    val motionOutputs: (RigModifierInstance) -> Set<String> = { emptySet() },
    val provides: Set<String> = emptySet(),
    val plugin: ModifierAlgorithmPlugin,
    val pluginReference: ModifierPluginReference? = null,
    val defaultSelection: Boolean = true,
    /** Null keeps source-aware algorithms on the conservative ordered-prefix cache. */
    val cacheReads: Set<String>? = null,
    /** Required for direct-output plugins; checked before any change is applied. */
    val changeWrites: Set<String>? = null,
    /** Optional explicit component read/write domains for DAG parallel scheduling. */
    val dagReads: Set<String>? = null,
    val dagWrites: Set<String>? = null,
    val upstreamInputs: Boolean = false,
    val authorContext: (RigModifierInstance) -> ModifierAlgorithmContext = { ModifierAlgorithmContext.Empty },
    val workerAuthorContext: ((RigModifierInstance) -> ModifierAlgorithmContext)? = null,
    val irAuthorContext: ((RigIR, RigModifierInstance) -> ModifierAlgorithmContext)? = null,
    val workerIrAuthorContext: ((RigIR, RigModifierInstance) -> ModifierAlgorithmContext)? = null,
) {
    val optionalUpstream: Set<String> get() = (plugin as? ModifierOptionalUpstream)?.optionalUpstream.orEmpty()
    val explicitVersion: Boolean get() = type == (plugin as? ModifierVersionSelection)?.canonicalOptInType
}

/** Optional capabilities are passed to a contextual plugin when active, without blocking evaluation. */
interface ModifierOptionalUpstream {
    val optionalUpstream: Set<String>
}

/** A published version can require explicit selection under its canonical type. */
interface ModifierVersionSelection {
    val canonicalOptInType: String?
}

class RigModifierRegistry(definitions: List<RigModifierDefinition>) {
    private val entries = definitions.associateBy { Triple(it.type, it.version, it.pluginReference) }
    private val defaults by lazy { definitions.filter { it.defaultSelection && !it.explicitVersion }.groupBy { it.type }
        .mapValues { (_, candidates) -> candidates.maxBy { it.version } } }

    init {
        require(entries.size == definitions.size) { "Duplicate modifier algorithm version" }
        require(definitions.all { it.type.isNotBlank() && it.version > 0 }) { "Invalid modifier definition" }
        val graph = HashMap<String, MutableSet<String>>()
        for (definition in definitions) {
            for (provided in definition.provides + definition.type)
                graph.getOrPut(provided) { LinkedHashSet() }.addAll(definition.requires)
        }
        val known = graph.keys
        require(definitions.filter { it.pluginReference == null }.all { it.requires.all(known::contains) }) { "Unknown modifier dependency" }
        val visiting = HashSet<String>()
        val visited = HashSet<String>()
        fun visit(type: String) {
            if (type in visited) return
            require(visiting.add(type)) { "Cyclic modifier dependency: $type" }
            graph.getValue(type).forEach { if (it in known) visit(it) }
            visiting.remove(type)
            visited.add(type)
        }
        known.forEach(::visit)
    }

    fun definition(instance: RigModifierInstance): RigModifierDefinition = requireNotNull(definitionOrNull(instance)) {
        "Unsupported modifier algorithm: ${instance.type}@${instance.version}"
    }

    fun definitionOrNull(instance: RigModifierInstance): RigModifierDefinition? =
        definition(instance.type, instance.version, instance.plugin)

    private fun definition(type: String, version: Int, plugin: ModifierPluginReference?): RigModifierDefinition? {
        // A retained exact package wins over the compatibility mapping for unretained legacy records.
        if (plugin != null && plugin != BuiltinModifierPlugins.reference(type, version))
            entries[Triple(type, version, plugin)]?.let { return it }
        val resolvedVersion = BuiltinModifierPlugins.resolveVersion(type, version, plugin)
        val canonical = BuiltinModifierPlugins.reference(type, resolvedVersion)
        val historicalBuiltin = plugin != null && BuiltinModifierPlugins.isHistoricalBuiltinReference(type, version, plugin)
        val sameVersionBuiltin = plugin != null && BuiltinModifierPlugins.isSameVersionBuiltinReference(type, version, plugin)
        if (plugin != null && (plugin == canonical || historicalBuiltin || sameVersionBuiltin || plugin.id == "builtin")) {
            entries[Triple(type, resolvedVersion, null)]?.let { return it }
        }
        return entries[Triple(type, resolvedVersion, plugin)]
    }

    fun provides(instance: RigModifierInstance, required: String): Boolean = instance.type == required ||
        required in definition(instance.type, instance.version, instance.plugin)?.provides.orEmpty()

    fun provides(capability: ModifierCapability, required: String): Boolean = capability.type == required ||
        required in (capability.provides ?: definition(capability.type, capability.version, capability.plugin)?.provides.orEmpty())

    val definitions: List<RigModifierDefinition> get() = entries.values.toList()

    fun defaultDefinition(type: String): RigModifierDefinition? = defaults[type]

    fun storedType(type: String): String = (defaults[type]?.plugin as? ModifierVersionSelection)?.canonicalOptInType ?: type
}

enum class ModifierStatus { ACTIVE, DISABLED, FAILED, MISSING_DEPENDENCY, MISSING_PLUGIN }
/** Identifies the failed instance for callers that explicitly request strict evaluation. */
class ModifierEvaluationFailure(val instanceId: String, cause: Exception) :
    IllegalArgumentException(cause.message, cause)
enum class ModifierChange { ADDED, MODIFIED, REMOVED, REUSED }
data class ModifierMaskRelation(val target: String, val before: List<String>, val after: List<String>,
    val beforeInverted: Boolean, val afterInverted: Boolean)
data class ModifierContribution(val kind: String, val id: String, val change: ModifierChange, val mask: ModifierMaskRelation? = null, val physicsSlot: String? = null)
data class ModifierKeyform(val kind: String, val id: String, val parameter: String, val channel: String? = null, val key: Map<String, Float>? = null)
data class ModifierOverrideResult(
    val rig: RigIR,
    val issues: List<GeneratedOverrideIssue> = emptyList(),
    val parameterOverrides: Map<String, Parameter> = emptyMap(),
)
data class ModifierEvaluation(
    val instance: RigModifierInstance,
    val status: ModifierStatus,
    val missingDependencies: Set<String> = emptySet(),
    val contributions: List<ModifierContribution> = emptyList(),
    val ownedKeyforms: List<ModifierKeyform> = emptyList(),
    val overrideIssues: List<GeneratedOverrideIssue> = emptyList(),
    val error: String? = null,
    val errorDetails: String? = null,
    val algorithmWrites: List<ModifierWrite>? = null,
)
data class RigModifierResult(val rig: RigIR, val entries: List<ModifierEvaluation>)
data class AppliedModifierPrefix(val authored: RigIR, val stack: RigModifierStack, val result: RigModifierResult)

/** One completed evaluation per pipeline. Cancelled or strictly rejected candidates never replace it. */
class RigModifierEvaluationCache {
    data class Snapshot(val context: Any, val authored: RigIR, val stack: RigModifierStack,
                        val entries: List<ModifierEvaluation>, val outputs: List<RigIR>, val plugins: Long = ModifierPluginStore.shared.revision.value,
                        val algorithms: Map<String, ModifierInputCache.Entry> = emptyMap(),
                        val authorContexts: Map<String, ModifierAlgorithmContext> = emptyMap(),
                        val readAlgorithms: Map<String, ModifierInputCache.ReadEntry> = emptyMap(),
                        /** Immutable caller provenance; never part of the evaluator's semantic cache key. */
                        val buildInputs: Any? = null,
                        val capabilities: Map<String, ModifierCapability> = emptyMap(),
                        val simulationBakes: Map<String, BakedSimulationReplay> = emptyMap(),
                        /** Pre-override normalized output per stage, enabling O(1) override edits without re-running algorithms. */
                        val generatedOutputs: List<RigIR?> = emptyList())
    @Volatile var snapshot: Snapshot? = null
}

/**
 * Ordered, side-effect-free evaluation. The host owns cancellation, persistence, CAS and history. No adapter result
 * escapes until all adapters and overrides have succeeded. An override replayer must likewise be a pure function.
 */
class RigModifierEvaluator(
    private val registry: RigModifierRegistry,
    private val sourceTargetExists: (ModifierTarget) -> Boolean = { false },
    private val physicsOrder: List<String> = emptyList(),
    private val resolveRasters: ModifierRasterResolver = RigModifierRasterAssets::resolve,
    private val rawSourceRotations: Boolean = false,
    /** Host settings must not change the input contract of archived algorithms. */
    private val algorithmInstance: (RigModifierInstance) -> RigModifierInstance = { it },
    private val customizeGenerated: (RigIR, RigIR, RigModifierInstance) -> RigIR = { _, generated, _ -> generated },
    private val parallelExecution: Boolean = true,
    private val applyOverrides: (RigIR, RigModifierInstance, List<JsonObject>) -> ModifierOverrideResult = { rig, _, edits ->
        require(edits.isEmpty()) { "This evaluator has no override replayer" }; ModifierOverrideResult(rig)
    },
) {
    private sealed class WavePrecomputed(val base: RigIR) {
        class Reading(
            base: RigIR,
            val instance: RigModifierInstance,
            val plugin: ReadingModifierAlgorithmPlugin,
            val context: ModifierAlgorithmContext,
            val reads: ModifierReadSet,
            val changes: ModifierModelChanges,
        ) : WavePrecomputed(base)

        class Changing(
            base: RigIR,
            val changes: ModifierModelChanges,
        ) : WavePrecomputed(base)

        class Full(
            base: RigIR,
            val output: RigIR,
        ) : WavePrecomputed(base)

        class Failed(
            base: RigIR,
            val failure: Exception,
        ) : WavePrecomputed(base)
    }

    private data class WaveCandidate(
        val index: Int,
        val instance: RigModifierInstance,
        val definition: RigModifierDefinition,
        val invocation: RigModifierInstance,
        val authorContext: ModifierAlgorithmContext,
    )

    fun planWaves(stack: RigModifierStack, startIndex: Int = 0): ModifierDagPlan =
        ModifierDagScheduler.planWaves(stack, resolveDefinitions(stack), registry, startIndex)
    fun evaluate(authored: RigIR, stack: RigModifierStack,
                 cache: RigModifierEvaluationCache? = null, context: Any = Unit,
                 reuseCapturedAuthorInputs: Boolean = false,
                 isolateFailures: Boolean = false,
                 onProgress: (Int, Int) -> Unit = { _, _ -> },
                 checkpoint: () -> Unit = {}): RigModifierResult = ModifierReadAhead().use {
        evaluate(authored, stack, cache, context to isolateFailures, reuseCapturedAuthorInputs, isolateFailures, it, onProgress, checkpoint)
    }

    private fun sameAuthoredIr(saved: RigIR, current: RigIR): Boolean =
        saved == current || (saved.textures.pages.isEmpty() && current.textures.pages.isNotEmpty() &&
            saved == current.copy(textures = current.textures.copy(pages = emptyList())))

    private fun rehydrateTextures(ir: RigIR, authored: RigIR): RigIR =
        if (ir.textures.pages.isEmpty() && authored.textures.pages.isNotEmpty()) {
            ir.copy(textures = ir.textures.copy(pages = authored.textures.pages))
        } else ir

    // Reuse captures only when the caller's context keys all author inputs outside the evaluated prefix.
    private fun evaluate(authored: RigIR, stack: RigModifierStack, cache: RigModifierEvaluationCache?, context: Any,
                         reuseCapturedAuthorInputs: Boolean,
                         isolateFailures: Boolean,
                         ahead: ModifierReadAhead,
                         onProgress: (Int, Int) -> Unit,
                         checkpoint: () -> Unit): RigModifierResult {
        val pluginRevision = ModifierPluginStore.shared.revision.value
        val definitions = resolveDefinitions(stack)
        if (!isolateFailures) validateOrder(stack, definitions)
        var current = authored
        val available = stack.appliedCapabilities.toMutableList()
        val availableTargetSets = stack.appliedCapabilities.mapTo(ArrayList(available.size + stack.instances.size)) { it.targets.toHashSet() }
        val instanceTargetSets = Array(stack.instances.size) { stack.instances[it].targets.toHashSet() }
        fun hasCapabilityForAllTargets(type: String, provider: String?, targets: List<ModifierTarget>): Boolean {
            if (targets.isEmpty()) return true
            val matching = ArrayList<Int>()
            for (ai in available.indices) {
                val cap = available[ai]
                if (registry.provides(cap, type) && (provider == null || cap.id == provider)) matching += ai
            }
            if (matching.isEmpty()) return false
            for (target in targets) {
                var covered = false
                for (mi in matching) {
                    if (target in availableTargetSets[mi]) {
                        covered = true
                        break
                    }
                }
                if (!covered) return false
            }
            return true
        }
        fun overlapsTargets(availableIndex: Int, targetSet: Set<ModifierTarget>): Boolean {
            val capSet = availableTargetSets[availableIndex]
            return if (capSet.size <= targetSet.size) capSet.any { it in targetSet } else targetSet.any { it in capSet }
        }
        val entries = ArrayList<ModifierEvaluation>()
        val exclusive = HashMap<Pair<String, ModifierTarget>, Pair<String, String>>()
        val writers = HashMap<Pair<String, String>, Pair<String, RigModifierDefinition>>()
        val previous = cache?.snapshot?.takeIf { it.plugins == pluginRevision }
        val saved = previous?.takeIf { it.context == context && sameAuthoredIr(it.authored, authored) &&
            it.stack.appliedCapabilities == stack.appliedCapabilities &&
            it.stack.appliedChannels == stack.appliedChannels &&
            it.stack.appliedSourceBounds == stack.appliedSourceBounds &&
            it.stack.appliedLayers == stack.appliedLayers }
        val authorContexts = HashMap<String, ModifierAlgorithmContext>()
        val authorContextInputs = HashMap<String, RigIR>()
        fun capture(stageIr: RigIR, instance: RigModifierInstance): ModifierAlgorithmContext {
            if (authorContextInputs[instance.id] === stageIr) {
                authorContexts[instance.id]?.let { return it }
            }
            checkpoint()
            val def = requireNotNull(definitions[stack.index(instance.id)])
            val base = def.irAuthorContext?.invoke(stageIr, instance) ?: def.authorContext(instance)
            val resolved = if (instance.type == ShadowAlgorithmPlugin.TYPE_CAST || instance.type == ShadowAlgorithmPlugin.TYPE_FORM) {
                val world = stack.instances.lastOrNull { it.enabled && it.type == ShadowAlgorithmPlugin.TYPE_WORLD }
                if (world != null) ModifierAlgorithmContext(
                    kotlinx.serialization.json.JsonObject(
                        base.values + (io.github.psd2live.algorithms.shadow.ShadowWorldConfig.CONTEXT_KEY to world.config)
                    ),
                    base.resources,
                    base.upstream,
                ) else base
            } else base
            authorContextInputs[instance.id] = stageIr
            authorContexts[instance.id] = resolved
            return resolved
        }
        fun sameAuthorContext(stageIr: RigIR, instance: RigModifierInstance): Boolean = try {
            saved?.authorContexts?.get(instance.id)?.let { it == capture(stageIr, instance) } ?: true
        } catch (failure: Exception) {
            if (!isolateFailures || failure is java.util.concurrent.CancellationException ||
                failure is InterruptedException || Thread.currentThread().isInterrupted) throw failure
            // Re-evaluate inside the instance boundary so a broken capture is reported locally.
            false
        }
        val reuse = saved?.stack?.instances?.zip(stack.instances)?.withIndex()?.takeWhile { (idx, pair) ->
            val (a, b) = pair
            val stageInput = if (idx == 0) authored else rehydrateTextures(saved.outputs[idx - 1], authored)
            saved.stack.pendingWeightEdits[a.id] == stack.pendingWeightEdits[b.id] &&
                a == b && saved.stack.overrides[a.id].orEmpty() == stack.overrides[b.id].orEmpty() &&
                saved.stack.appliedNodes[a.id] == stack.appliedNodes[b.id] &&
                saved.stack.retryRevisions[a.id] == stack.retryRevisions[b.id] &&
                saved.stack.initializationFailures[a.id] == stack.initializationFailures[b.id] &&
                ((reuseCapturedAuthorInputs && b.type != SkeletonSkinModifier.TYPE) || sameAuthorContext(stageInput, b))
        }?.size ?: 0
        val outputs = ArrayList<RigIR>()
        val generatedOutputs = ArrayList<RigIR?>()
        val instanceIds = stack.instances.mapTo(HashSet()) { it.id }
        val simulationBakes = saved?.simulationBakes.orEmpty().filterKeys { it in instanceIds }.toMutableMap()
        val algorithmCache = saved?.algorithms.orEmpty().filterKeys { it in instanceIds }.toMutableMap()
        // Tracked changes are checked against their actual reads and write preconditions.
        val readCache = previous?.readAlgorithms.orEmpty().filterKeys { it in instanceIds }.toMutableMap()
        var unavailableUpstream: String? = null
        val totalInstances = stack.instances.size
        val dagPlan = if (parallelExecution && totalInstances - reuse > 1) {
            ModifierDagScheduler.planWaves(stack, definitions, registry, reuse)
        } else null
        val wavePrecomputed = HashMap<Int, WavePrecomputed>()
        val dispatchedWaves = HashSet<Int>()

        fun dispatchWaveIfEligible(startIndex: Int) {
            val plan = dagPlan ?: return
            if (unavailableUpstream != null) return
            val waveLevel = plan.waveByIndex[startIndex] ?: return
            if (!dispatchedWaves.add(waveLevel)) return
            val wave = plan.waves.firstOrNull { it.level == waveLevel } ?: return
            val waveIndices = wave.indices.filter { it >= startIndex && it >= reuse }
            if (waveIndices.size < 2) return

            val waveBase = current
            val candidates = ArrayList<WaveCandidate>(waveIndices.size)
            for (idx in waveIndices) {
                val candInstance = stack.instances[idx]
                val candDef = definitions[idx] ?: continue
                if (!candInstance.enabled) continue
                if (idx in wavePrecomputed) continue
                val candBakedWeights = stack.pendingWeightEdits[candInstance.id].orEmpty().takeIf {
                    candInstance.type == "simulation" && candInstance.id !in stack.appliedNodes
                }.orEmpty()
                if (candBakedWeights.isNotEmpty()) continue

                // Pre-check dependencies & validation on caller thread so failing nodes stay isolated.
                val selectedProviders = runCatching { candDef.providers(candInstance) }.getOrNull() ?: continue
                val missingDep = candDef.requires.any { req ->
                    !hasCapabilityForAllTargets(req, selectedProviders[req], candInstance.targets)
                } || selectedProviders.any { (type, prov) ->
                    type !in candDef.requires && available.none { it.id == prov && registry.provides(it, type) }
                } || candInstance.parameterProviders.any { (param, prov) ->
                    available.none { it.id == prov } || waveBase.parameters.none { it.id == param }
                } || runCatching { candDef.motionInputs(candInstance) }.getOrNull()
                    ?.any { id -> waveBase.clips.none { it.id == id } } != false
                if (missingDep) continue

                if (runCatching { validateTargets(waveBase, candInstance); candDef.validate(waveBase, candInstance) }.isFailure) {
                    continue
                }

                val candCaptured = runCatching { capture(waveBase, candInstance) }.getOrNull() ?: continue
                val candAuthorContext = if (candDef.upstreamInputs || candDef.plugin is ReadingModifierAlgorithmPlugin) {
                    val candTargetSet = instanceTargetSets[idx]
                    val capabilities = (candDef.requires + candDef.optionalUpstream).sorted().flatMap { required ->
                        val providerId = selectedProviders[required]
                        buildList {
                            for (ai in available.indices) {
                                val cap = available[ai]
                                if (registry.provides(cap, required) &&
                                    (providerId == null || cap.id == providerId) &&
                                    overlapsTargets(ai, candTargetSet)
                                ) {
                                    add(ModifierUpstreamCapability(required, cap.type, cap.version, cap.targets, cap.id, cap.config, cap.outputAliases, cap.plugin))
                                }
                            }
                        }
                    }
                    candCaptured.withUpstream(capabilities)
                } else candCaptured

                // Skip nodes that are already warm in algorithmCache or readCache.
                val candInputKey = if (candDef.plugin is ReadingModifierAlgorithmPlugin) null else
                    candDef.cacheReads?.let { ModifierInputCache.input(waveBase, it) to candAuthorContext }
                if (candInputKey != null && algorithmCache[candInstance.id]?.let { it.instance == candInstance && it.input == candInputKey } == true) {
                    continue
                }
                if (candDef.plugin is ReadingModifierAlgorithmPlugin &&
                    readCache[candInstance.id]?.let {
                        it.instance == candInstance && it.plugin === candDef.plugin &&
                            it.context == candAuthorContext && it.reads.matches(waveBase, candAuthorContext)
                    } == true
                ) {
                    continue
                }

                val invocation = RigModifierInput.workerInstance(waveBase, algorithmInstance(candInstance))
                candidates += WaveCandidate(idx, candInstance, candDef, invocation, candAuthorContext)
            }

            if (candidates.size < 2) return
            checkpoint()
            val ownerThread = Thread.currentThread()
            val cancelled = AtomicBoolean(false)
            val tasks = candidates.map { cand ->
                RigBuildProfile.propagate<Pair<Int, WavePrecomputed>> {
                    val taskCheckpoint: () -> Unit = {
                        if (cancelled.get() || ownerThread.isInterrupted || Thread.currentThread().isInterrupted) {
                            throw java.util.concurrent.CancellationException("Modifier wave evaluation cancelled")
                        }
                        checkpoint()
                    }
                    try {
                        taskCheckpoint()
                        val outcome = when (val plugin = cand.definition.plugin) {
                            is ReadingModifierAlgorithmPlugin -> {
                                val view = ModifierEvaluationInput(waveBase, cand.authorContext)
                                val changes = plugin.changes(view, cand.invocation, taskCheckpoint)
                                WavePrecomputed.Reading(waveBase, cand.instance, plugin, cand.authorContext, view.reads(), changes)
                            }
                            is ChangingModifierAlgorithmPlugin -> {
                                val changes = plugin.changes(waveBase, cand.invocation, cand.authorContext, taskCheckpoint)
                                WavePrecomputed.Changing(waveBase, changes)
                            }
                            is ContextualModifierAlgorithmPlugin -> {
                                val rawOut = plugin.evaluate(waveBase, cand.invocation, cand.authorContext, taskCheckpoint)
                                WavePrecomputed.Full(waveBase, rawOut)
                            }
                            else -> {
                                val rawOut = plugin.evaluate(waveBase, cand.invocation, taskCheckpoint)
                                WavePrecomputed.Full(waveBase, rawOut)
                            }
                        }
                        cand.index to outcome
                    } catch (cancellation: java.util.concurrent.CancellationException) {
                        cancelled.set(true)
                        throw cancellation
                    } catch (interrupted: InterruptedException) {
                        cancelled.set(true)
                        Thread.currentThread().interrupt()
                        throw java.util.concurrent.CancellationException("Modifier wave evaluation interrupted").apply {
                            initCause(interrupted)
                        }
                    } catch (failure: Exception) {
                        cand.index to WavePrecomputed.Failed(waveBase, failure)
                    }
                }
            }
            val results = arrayOfNulls<Pair<Int, WavePrecomputed>>(tasks.size)
            val nextSlot = AtomicInteger(0)
            val failureRef = AtomicReference<Throwable?>(null)
            fun drainWave() {
                while (!cancelled.get()) {
                    val slot = nextSlot.getAndIncrement()
                    if (slot >= tasks.size) break
                    try {
                        results[slot] = tasks[slot]()
                    } catch (failure: Throwable) {
                        cancelled.set(true)
                        failureRef.compareAndSet(null, failure)
                        break
                    }
                }
            }
            val helperCount = minOf(tasks.size - 1, WAVE_WORKERS)
            val helpers = ArrayList<CompletableFuture<Void>>(helperCount)
            for (h in 0 until helperCount) {
                helpers += CompletableFuture.runAsync({ drainWave() }, waveWorkers)
            }
            try {
                drainWave()
                for (helper in helpers) {
                    try {
                        helper.get()
                    } catch (failure: ExecutionException) {
                        cancelled.set(true)
                        failureRef.compareAndSet(null, failure.cause ?: failure)
                    }
                }
            } catch (interrupted: InterruptedException) {
                cancelled.set(true)
                helpers.forEach { it.cancel(true) }
                Thread.currentThread().interrupt()
                throw java.util.concurrent.CancellationException("Modifier wave evaluation interrupted").apply {
                    initCause(interrupted)
                }
            } finally {
                if (cancelled.get()) helpers.forEach { it.cancel(true) }
            }
            failureRef.get()?.let { throw it }
            for (entry in results) {
                val (idx, precomputed) = requireNotNull(entry)
                wavePrecomputed[idx] = precomputed
            }
        }

        for ((index, instance) in stack.instances.withIndex()) {
            onProgress(index, totalInstances)
            checkpoint()
            if (index >= reuse) dispatchWaveIfEligible(index)
            val definition = definitions[index]
            if (definition == null) {
                entries += ModifierEvaluation(instance, if (instance.enabled) ModifierStatus.MISSING_PLUGIN else ModifierStatus.DISABLED)
                if (instance.enabled && !isolateFailures) unavailableUpstream = instance.id
                generatedOutputs += null
                outputs += current
                continue
            }
            if (unavailableUpstream != null) {
                entries += ModifierEvaluation(instance, if (instance.enabled) ModifierStatus.MISSING_DEPENDENCY else ModifierStatus.DISABLED,
                    missingDependencies = if (instance.enabled) setOf("plugin:$unavailableUpstream") else emptySet())
                generatedOutputs += null
                outputs += current
                continue
            }
            if (index < reuse) {
                RigBuildProfile.count("modifier cache hits")
                val entry = saved!!.entries[index]
                if (reuseCapturedAuthorInputs) saved.authorContexts[instance.id]?.let {
                    authorContexts[instance.id] = it
                    if (it != ModifierAlgorithmContext.Empty) RigBuildProfile.count("modifier author context cache hits")
                }
                current = rehydrateTextures(saved.outputs[index], authored)
                entries += entry
                generatedOutputs += saved.generatedOutputs.getOrNull(index)?.let { rehydrateTextures(it, authored) }
                outputs += current
                if (entry.status == ModifierStatus.ACTIVE) {
                    definition.exclusiveFamily?.let { family -> instance.targets.forEach { exclusive[family to it] = instance.id to instance.type } }
                    (entry.algorithmWrites ?: entry.contributions.filter { it.change != ModifierChange.REUSED }
                        .map { ModifierWrite(it.kind, it.id) }).forEach {
                        writers[it.kind to it.id] = instance.id to definition
                    }
                    val savedCap = saved.capabilities.getValue(instance.id)
                    available += savedCap
                    availableTargetSets += savedCap.targets.toHashSet()
                }
                continue
            }
            if (!instance.enabled) {
                val failure = stack.initializationFailures[instance.id]
                entries += ModifierEvaluation(instance, if (failure == null) ModifierStatus.DISABLED else ModifierStatus.FAILED,
                    error = failure)
                generatedOutputs += null
                outputs += current
                continue
            }
            val beforeEntry = current
            val beforeExclusive = exclusive.toMap()
            val beforeWriters = writers.toMap()
            try {
                val selectedProviders = definition.providers(instance)
                val missing = definition.requires.filterTo(linkedSetOf()) { type ->
                    !hasCapabilityForAllTargets(type, selectedProviders[type], instance.targets)
                }
                for ((type, provider) in selectedProviders) {
                    if (type !in definition.requires && available.none { it.id == provider && registry.provides(it, type) })
                        missing += "$type@$provider"
                }
                for ((parameter, provider) in instance.parameterProviders) {
                    if (available.none { it.id == provider } || current.parameters.none { it.id == parameter }) {
                        missing += "parameter:$parameter@$provider"
                    }
                }
                definition.motionInputs(instance).filter { id -> current.clips.none { it.id == id } }
                    .forEach { missing += "motion:$it" }
                if (missing.isNotEmpty()) {
                    entries += ModifierEvaluation(instance, ModifierStatus.MISSING_DEPENDENCY, missing)
                    generatedOutputs += null
                    outputs += current
                    continue
                }
                definition.exclusiveFamily?.let { family -> instance.targets.forEach { target ->
                    val previous = exclusive.put(family to target, instance.id to instance.type)
                    require(previous == null) {
                        "Modifiers ${previous?.first} (${previous?.second}) and ${instance.id} (${instance.type}) are mutually exclusive on ${target.id} (family $family)"
                    }
                } }
                validateTargets(current, instance)
                RigBuildProfile.modifierStage("validation", instance.type) { definition.validate(current, instance) }
                val declared = RigBuildProfile.modifierStage("parameters", instance.type) { definition.parameters(instance) }
                require(declared.map { it.id }.distinct().size == declared.size) { "${instance.id} declares duplicate parameters" }
                val existing = current.parameters.associateBy { it.id }
                val resolved = declared.associate { parameter ->
                    val before = existing[parameter.id]
                    val desired = if (before == null || compatible(before, parameter)) parameter
                        else definition.resolveParameter(instance, before, parameter)
                    require(desired != null && desired.id == parameter.id) { "${instance.id}: incompatible parameter ${parameter.id}" }
                    parameter.id to desired
                }
                val bakedWeights = stack.pendingWeightEdits[instance.id].orEmpty().takeIf {
                    instance.type == "simulation" && instance.id !in stack.appliedNodes
                }.orEmpty()
                val before = if (bakedWeights.isEmpty()) current else {
                    requireNotNull(BakedWeightInput.replayInput(current, instance, bakedWeights)) {
                        "Simulation inputs changed; use Bake to update the saved simulation"
                    }
                }
                val savedGenerated = if (index == reuse && saved != null && index < saved.stack.instances.size) {
                    val prevInstance = saved.stack.instances[index]
                    saved.generatedOutputs.getOrNull(index)?.takeIf {
                        saved.entries.getOrNull(index)?.status == ModifierStatus.ACTIVE &&
                            prevInstance == instance &&
                            saved.stack.pendingWeightEdits[prevInstance.id] == stack.pendingWeightEdits[instance.id] &&
                            saved.stack.appliedNodes[prevInstance.id] == stack.appliedNodes[instance.id] &&
                            saved.stack.retryRevisions[prevInstance.id] == stack.retryRevisions[instance.id] &&
                            saved.stack.initializationFailures[prevInstance.id] == stack.initializationFailures[instance.id] &&
                            ((reuseCapturedAuthorInputs && instance.type != SkeletonSkinModifier.TYPE) || sameAuthorContext(before, instance))
                    }
                } else null
                val generated: RigIR = if (savedGenerated != null) {
                    wavePrecomputed.remove(index)
                    io.github.psd2live.core.RigBuildProfile.count("modifier cache hits")
                    if (reuseCapturedAuthorInputs) saved!!.authorContexts[instance.id]?.let {
                        authorContexts[instance.id] = it
                        if (it != ModifierAlgorithmContext.Empty) RigBuildProfile.count("modifier author context cache hits")
                    }
                    savedGenerated
                } else run {
                    io.github.psd2live.core.RigBuildProfile.count("modifier cache misses")
                val capturedContext = RigBuildProfile.modifierStage("input", instance.type) { capture(before, instance) }
                val authorContext = if (definition.upstreamInputs || definition.plugin is ReadingModifierAlgorithmPlugin) {
                    val providers = definition.providers(instance)
                    val targetSet = instanceTargetSets[index]
                    val capabilities = (definition.requires + definition.optionalUpstream).sorted().flatMap { required ->
                        val providerId = providers[required]
                        buildList {
                            for (ai in available.indices) {
                                val cap = available[ai]
                                if (registry.provides(cap, required) &&
                                    (providerId == null || cap.id == providerId) &&
                                    overlapsTargets(ai, targetSet)
                                ) {
                                    add(ModifierUpstreamCapability(required, cap.type, cap.version, cap.targets, cap.id, cap.config, cap.outputAliases, cap.plugin))
                                }
                            }
                        }
                    }
                    capturedContext.withUpstream(capabilities)
                } else capturedContext
                val inputKey = if (definition.plugin is ReadingModifierAlgorithmPlugin) null else
                    definition.cacheReads?.let { ModifierInputCache.input(before, it) to authorContext }
                val cached = algorithmCache[instance.id]?.takeIf { it.instance == instance && it.input == inputKey }
                val reuseBake = instance.id !in stack.appliedNodes && bakedWeights.isEmpty() && BakedSimulationReplay.eligible(instance) &&
                    saved?.stack?.retryRevisions?.get(instance.id) == stack.retryRevisions[instance.id]
                val replay = if (reuseBake && RigModifierInput.isSkinStamp(instance.inputFingerprint))
                    simulationBakes[instance.id]?.replay(before, instance, authorContext) else null
                val evaluated = if (replay != null) {
                    RigBuildProfile.count("simulation: baked response reused")
                    replay
                } else if (cached != null) {
                    io.github.psd2live.core.RigBuildProfile.count("modifier dependency cache hits")
                    cached.patch.apply(before)
                } else RigBuildProfile.modifierStage("evaluate", instance.type) {
                    val precomputed = wavePrecomputed.remove(index)
                    val fromWave: RigIR? = when (precomputed) {
                        is WavePrecomputed.Failed -> {
                            if (before == precomputed.base) throw precomputed.failure
                            null
                        }
                        is WavePrecomputed.Reading -> {
                            if (precomputed.instance == instance &&
                                precomputed.plugin === definition.plugin &&
                                precomputed.context == authorContext &&
                                precomputed.reads.matches(before, authorContext)
                            ) {
                                precomputed.changes.requireWrites(requireNotNull(definition.changeWrites) { "${instance.type}: missing change write contract" })
                                try {
                                    precomputed.changes.applyWithResources(before, checkpoint, resolveRasters).also {
                                        RigBuildProfile.count("modifier dag parallel evaluations")
                                        readCache[instance.id] = ModifierInputCache.ReadEntry(
                                            instance, precomputed.plugin, authorContext, precomputed.reads, precomputed.changes,
                                        )
                                    }
                                } catch (_: IllegalArgumentException) {
                                    null
                                }
                            } else null
                        }
                        is WavePrecomputed.Changing -> {
                            precomputed.changes.requireWrites(requireNotNull(definition.changeWrites) { "${instance.type}: missing change write contract" })
                            try {
                                precomputed.changes.applyWithResources(before, checkpoint, resolveRasters).also {
                                    RigBuildProfile.count("modifier dag parallel evaluations")
                                }
                            } catch (_: IllegalArgumentException) {
                                null
                            }
                        }
                        is WavePrecomputed.Full -> {
                            ModifierDagMerge.mergeIfDisjoint(precomputed.base, before, precomputed.output)?.also {
                                RigBuildProfile.count("modifier dag parallel evaluations")
                            }
                        }
                        null -> null
                    }
                    if (fromWave != null) {
                        fromWave
                    } else {
                        val invocation = RigModifierInput.workerInstance(before, algorithmInstance(instance))
                        val plugin = definition.plugin
                        when (plugin) {
                            is ReadingModifierAlgorithmPlugin -> {
                                val speculative = ahead.take(index)
                                val cachedRead = (speculative ?: readCache[instance.id])?.takeIf {
                                    it.instance == instance && it.plugin === plugin && it.context == authorContext && it.reads.matches(before, authorContext)
                                }
                                val reused = cachedRead?.let {
                                    it.changes.requireWrites(requireNotNull(definition.changeWrites) { "${instance.type}: missing change write contract" })
                                    // Writes have their own preconditions even when a plugin did not read that object.
                                    try { it.changes.applyWithResources(before, checkpoint, resolveRasters) } catch (_: IllegalArgumentException) { null }
                                }
                                if (reused != null) {
                                    if (speculative != null && cachedRead === speculative) {
                                        RigBuildProfile.count("modifier parallel evaluations")
                                        readCache[instance.id] = speculative
                                    } else RigBuildProfile.count("modifier read cache hits")
                                    reused
                                } else {
                                    val next = stack.instances.getOrNull(index + 1)
                                    val nextDefinition = definitions.getOrNull(index + 1)
                                    val nextPlugin = nextDefinition?.plugin as? ReadingModifierAlgorithmPlugin
                                    if (next != null && next.enabled && nextDefinition != null && nextPlugin != null &&
                                        nextDefinition.requires.isEmpty() && nextDefinition.optionalUpstream.isEmpty() &&
                                        nextDefinition.exclusiveFamily == null && next.id !in readCache &&
                                        physicsOrder.isEmpty() && stack.overrides[instance.id].isNullOrEmpty() &&
                                        ahead.canOverlap(definition, nextDefinition) &&
                                        next.parameterProviders.all { (parameter, provider) ->
                                            available.any { it.id == provider } && parameter in existing
                                        }) {
                                        // Source capture stays on the caller. A rejected probe is validated in stack order.
                                        val nextContext = try {
                                            if (nextDefinition.motionInputs(next).all { id -> before.clips.any { it.id == id } })
                                                capture(before, next).withUpstream(emptyList())
                                            else null
                                        } catch (_: IllegalArgumentException) { null }
                                        if (nextContext != null && algorithmInstance(next) == next) ahead.start(index + 1, next, nextPlugin, before, nextContext)
                                    }
                                    val view = ModifierEvaluationInput(before, authorContext)
                                    val changes = plugin.changes(view, invocation, checkpoint)
                                    changes.requireWrites(requireNotNull(definition.changeWrites) { "${instance.type}: missing change write contract" })
                                    changes.applyWithResources(before, checkpoint, resolveRasters).also {
                                        readCache[instance.id] = ModifierInputCache.ReadEntry(instance, plugin, authorContext, view.reads(), changes)
                                    }
                                }
                            }
                            is ChangingModifierAlgorithmPlugin -> plugin.changes(before, invocation, authorContext, checkpoint).also {
                                it.requireWrites(requireNotNull(definition.changeWrites) { "${instance.type}: missing change write contract" })
                            }.applyWithResources(before, checkpoint, resolveRasters)
                            is ContextualModifierAlgorithmPlugin -> plugin.evaluate(before, invocation, authorContext, checkpoint)
                            else -> plugin.evaluate(before, invocation, checkpoint)
                        }
                    }
                }
                // Both caches retain raw changes. Derived parameter order must be recomputed from the
                // actual prefix rather than replayed as an algorithm-owned replacement of all parameters.
                val raw = if (rawSourceRotations && cached == null && replay == null)
                    RawSourceRotationTransfer.apply(before, evaluated, instance, authorContext) else evaluated
                // Keep the worker's generated defaults while showing the author's current weight groups.
                if (reuseBake) simulationBakes[instance.id] = BakedSimulationReplay(instance, authorContext, before, raw)
                else simulationBakes.remove(instance.id)
                val visible = if (bakedWeights.isEmpty()) raw else {
                    val live = current.authoring.vertexGroups
                    val keys = live.mapTo(HashSet()) { it.mesh to it.name }
                    raw.copy(authoring = raw.authoring.copy(vertexGroups = live + raw.authoring.vertexGroups.filterNot { (it.mesh to it.name) in keys }))
                }
                // Applied nodes already include the host customization.
                val generatedResult = normalizeResult(if (instance.id in stack.appliedNodes) visible else customizeGenerated(before, visible, instance))
                if (inputKey != null && cached == null) algorithmCache[instance.id] = ModifierInputCache.Entry(instance, inputKey, ModifierInputCache.Patch(before, raw))
                checkpoint()
                validateParameters(before, generatedResult, instance, resolved)
                declared.forEach { parameter ->
                    val actual = generatedResult.parameters.singleOrNull { it.id == parameter.id }
                    require(actual != null && compatible(actual, resolved.getValue(parameter.id))) { "${instance.id} did not produce parameter ${parameter.id}" }
                }
                generatedResult
                }
                val overrides = stack.overrides[instance.id].orEmpty()
                val overridden = if (overrides.isEmpty()) ModifierOverrideResult(generated) else
                    io.github.psd2live.core.RigBuildProfile.stage("modifier overrides") { applyOverrides(generated, instance, overrides) }
                current = (if (overrides.isEmpty()) overridden.rig else normalizeResult(overridden.rig)).let { output ->
                    if (physicsOrder.isEmpty()) output else output.copy(physics = output.physics.copy(
                        groups = io.github.psd2live.core.PhysicsCatalog.ordered(output.physics.groups, physicsOrder) { it.id }))
                }
                // Global deformation stops may be owned by a later writer, while overrides must not
                // change the range/kind/repeat of a parameter provided upstream (comparing against
                // this stage's validated generated definition so legitimate wideners like eye.wide pass).
                val generatedParameters = generated.parameters.associateBy { it.id }
                require(overridden.parameterOverrides.all { (id, parameter) ->
                    if (id !in existing) true
                    else {
                        val expected = generatedParameters[id] ?: existing.getValue(id)
                        parameter.copy(keys = expected.keys) == expected
                    }
                }) {
                    "${instance.id} cannot override the range of a parameter provided upstream"
                }
                validateParameters(generated, current, instance, overridden.parameterOverrides)
                val contributions = contributions(before, current) + definition.references(before, current, instance) + declared.filter { it.id in existing && compatible(existing.getValue(it.id), current.parameters.single { actual -> actual.id == it.id }) }.map {
                    ModifierContribution("parameter", it.id, ModifierChange.REUSED)
                }
                val algorithmWrites = stack.appliedNodes[instance.id]?.algorithmWrites
                    ?: contributions(before, generated).filter { it.change != ModifierChange.REUSED }
                        .map { ModifierWrite(it.kind, it.id) }
                for (contribution in algorithmWrites) {
                    val key = contribution.kind to contribution.id
                    val previous = writers[key]
                    require(previous == null || contribution.kind in definition.composableKinds && contribution.kind in previous.second.composableKinds) {
                        "${previous?.first} and ${instance.id} have incompatible writes to ${contribution.kind} ${contribution.id}"
                    }
                    writers[key] = instance.id to definition
                }
                val keyforms = io.github.psd2live.core.RigBuildProfile.stage("modifier keyform ownership") {
                    ownedKeyforms(before, if (instance.type == ModifierAuthorEdits.TYPE && instance.id in stack.appliedNodes) current else generated)
                }
                val capability = stack.appliedNodes[instance.id]?.capability ?: instance.capability(definition.appliedConfig(instance), definition.provides)
                entries += ModifierEvaluation(instance, ModifierStatus.ACTIVE, contributions = contributions,
                    ownedKeyforms = keyforms, overrideIssues = overridden.issues, algorithmWrites = algorithmWrites)
                available += capability
                availableTargetSets += capability.targets.toHashSet()
                generatedOutputs += generated
                outputs += current
            } catch (failure: Exception) {
                if (failure is java.util.concurrent.CancellationException || failure is InterruptedException ||
                    Thread.currentThread().isInterrupted) throw failure
                if (!isolateFailures) throw ModifierEvaluationFailure(instance.id, failure)
                // No write, ownership reservation, or speculative cache result from a failed
                // instance may leak into independent consumers later in the stack.
                current = beforeEntry
                exclusive.clear(); exclusive.putAll(beforeExclusive)
                writers.clear(); writers.putAll(beforeWriters)
                algorithmCache.remove(instance.id)
                simulationBakes.remove(instance.id)
                readCache.remove(instance.id)
                authorContexts.remove(instance.id)
                entries += ModifierEvaluation(instance, ModifierStatus.FAILED,
                    error = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName,
                    errorDetails = failure.stackTraceToString())
                generatedOutputs += null
                outputs += current
            }
        }
        checkpoint()
        require(pluginRevision == ModifierPluginStore.shared.revision.value) { "Algorithm plugins changed during evaluation; retry the edit" }
        cache?.snapshot = RigModifierEvaluationCache.Snapshot(context, authored, stack, entries, outputs, pluginRevision, algorithmCache, authorContexts, readCache,
            capabilities = available.mapNotNull { capability -> capability.id?.let { it to capability } }.toMap(),
            simulationBakes = simulationBakes, generatedOutputs = generatedOutputs)
        return RigModifierResult(current, entries)
    }

    /** A dependency supplied only below its consumer is an invalid order, never an invitation to sort silently. */
    fun validateOrder(stack: RigModifierStack) = validateOrder(stack, resolveDefinitions(stack))

    private fun resolveDefinitions(stack: RigModifierStack) = stack.instances.map { instance ->
        stack.appliedNodes[instance.id]?.definition(instance) ?: registry.definitionOrNull(instance)?.takeIf {
            ModifierPluginCatalog.available(instance.type, instance.version, instance.plugin)
        }
    }

    private fun validateOrder(stack: RigModifierStack, definitions: List<RigModifierDefinition?>) {
        val instances = stack.instances
        require(instances.count { it.type == SkeletonSkinModifier.TYPE && it.enabled } <= 1) {
            "The document skeleton can have only one active skin modifier"
        }
        // Missing plugins still occupy an enabled position, so they count for explicit provider order.
        val lastEnabled = HashMap<String, Int>(instances.size)
        for ((index, instance) in instances.withIndex()) if (instance.enabled) lastEnabled[instance.id] = index
        val motionOutputs = HashMap<Int, Set<String>>()
        val appliedTargetSets = stack.appliedCapabilities.map { it.targets.toHashSet() }
        val instanceTargetSets = Array(instances.size) { instances[it].targets.toHashSet() }
        for ((index, instance) in instances.withIndex()) {
            val definition = definitions[index] ?: continue
            if (!instance.enabled) continue
            val motionInputs = definition.motionInputs(instance)
            if (motionInputs.isNotEmpty()) for (laterIndex in index + 1..instances.lastIndex) {
                val producer = definitions[laterIndex] ?: continue
                val later = instances[laterIndex]
                if (!later.enabled) continue
                val outputs = motionOutputs.getOrPut(laterIndex) { producer.motionOutputs(later) }
                val conflicts = motionInputs.intersect(outputs)
                require(conflicts.isEmpty()) { "${instance.id} must follow ${later.id} for motions ${conflicts.joinToString()}" }
            }
            for ((parameter, provider) in instance.parameterProviders) {
                require(provider != instance.id && (lastEnabled[provider] ?: -1) <= index) {
                    "${instance.id} must follow $provider for parameter $parameter"
                }
            }
            for (command in stack.overrides[instance.id].orEmpty()) {
                for (provider in command["providers"]?.jsonArray.orEmpty()) {
                    val id = provider.jsonPrimitive.content
                    require((lastEnabled[id] ?: -1) <= index) {
                        "${instance.id} must follow $id for its generated-content override"
                    }
                }
            }
            if (definition.requires.isNotEmpty()) {
                val providers = definition.providers(instance)
                for (type in definition.requires) {
                    val provider = providers[type]
                    fun provides(candidate: RigModifierInstance) = stack.appliedNodes[candidate.id]?.capability?.let { registry.provides(it, type) }
                        ?: registry.provides(candidate, type)
                    val earlierApplied = ArrayList<Int>()
                    for (ai in stack.appliedCapabilities.indices) {
                        val cap = stack.appliedCapabilities[ai]
                        if (registry.provides(cap, type) && (provider == null || cap.id == provider)) earlierApplied += ai
                    }
                    val earlierPrefix = ArrayList<Int>()
                    for (pi in 0 until index) {
                        val cand = instances[pi]
                        if (cand.enabled && provides(cand) && (provider == null || cand.id == provider)) earlierPrefix += pi
                    }
                    val laterSuffix = ArrayList<Int>()
                    for (si in index + 1 until instances.size) {
                        val cand = instances[si]
                        if (cand.enabled && provides(cand) && (provider == null || cand.id == provider)) laterSuffix += si
                    }
                    if (laterSuffix.isEmpty()) continue
                    for (target in instance.targets) {
                        var earlier = false
                        for (ai in earlierApplied) {
                            if (target in appliedTargetSets[ai]) { earlier = true; break }
                        }
                        if (!earlier) {
                            for (pi in earlierPrefix) {
                                if (target in instanceTargetSets[pi]) { earlier = true; break }
                            }
                        }
                        if (earlier) continue
                        var later = false
                        for (si in laterSuffix) {
                            if (target in instanceTargetSets[si]) { later = true; break }
                        }
                        require(!later) { "${instance.id} must follow ${provider ?: type} ($type) on ${target.id}" }
                    }
                }
            }
        }
    }

    /**
     * Consume the complete prefix, including disabled entries, into ordinary content. Re-evaluation of the suffix is
     * checked for equality before returning the candidate. Providers must encode any durable dependency in their IR
     * output: an instance's identity is not required after its output has been applied.
     */
    fun applyThrough(authored: RigIR, stack: RigModifierStack, id: String, checkpoint: () -> Unit = {}): AppliedModifierPrefix {
        val end = stack.index(id) + 1
        val complete = evaluate(authored, stack, checkpoint = checkpoint)
        val plan = ModifierApplyPlan.prepare(stack, id, complete.report().getValue("entries").jsonArray
            .associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }, registry)
        require(plan.getValue("can_apply").jsonPrimitive.boolean) {
            "Cannot apply modifiers: ${plan.getValue("blockers")}. Resolve missing dependencies or authored corrections first."
        }
        val prefix = evaluate(authored, stack.prefix(end), checkpoint = checkpoint)
        require(prefix.entries.none { it.status in setOf(ModifierStatus.FAILED, ModifierStatus.MISSING_DEPENDENCY, ModifierStatus.MISSING_PLUGIN) }) { "Cannot apply a prefix with failed or missing dependencies or plugins" }
        require(prefix.entries.none { it.overrideIssues.any { issue -> issue.kind == io.github.psd2live.core.GeneratedOverrideIssueKind.ORPHANED } }) {
            "Cannot apply a prefix with overrides that no longer match their generated content"
        }
        val consumed = stack.instances.take(end).mapTo(HashSet()) { it.id }
        val remainingInstances = stack.instances.drop(end)
        val capabilities = prefix.entries.filter { it.status == ModifierStatus.ACTIVE }.map {
            stack.appliedNodes[it.instance.id]?.capability ?: registry.definition(it.instance).let { definition ->
                it.instance.capability(definition.appliedConfig(it.instance), definition.provides)
            }
        }
        val remainingAppliedNodes = stack.appliedNodes - consumed
        val remainingOverrides = if (remainingInstances.isEmpty()) emptyMap() else stack.overrides - consumed
        val remainingRetiredIds = if (remainingInstances.isEmpty()) emptySet() else stack.retiredIds + consumed
        val candidateCapabilities = (stack.appliedCapabilities + capabilities).distinct()
        val remainingCapabilities = if (remainingInstances.isEmpty()) {
            emptyList()
        } else {
            pruneAppliedCapabilities(candidateCapabilities, remainingInstances, remainingAppliedNodes, remainingOverrides)
        }
        val remaining = stack.copy(
            instances = remainingInstances,
            overrides = remainingOverrides,
            appliedNodes = remainingAppliedNodes,
            pendingWeightEdits = stack.pendingWeightEdits - consumed,
            initializationFailures = stack.initializationFailures - consumed,
            retryRevisions = stack.retryRevisions - consumed,
            appliedSourceBounds = if (remainingInstances.isEmpty()) emptyMap() else appliedSourceBounds(authored, prefix.rig, stack),
            appliedLayers = if (remainingInstances.isEmpty()) emptySet()
                else stack.appliedLayers + (sourceLayers(prefix.rig) - sourceLayers(authored)),
            organization = if (remainingInstances.isEmpty()) null else stack.organization?.filter { it.name != null || it.id !in consumed },
            retiredIds = remainingRetiredIds,
            appliedCapabilities = remainingCapabilities,
            appliedChannels = if (remainingInstances.isEmpty()) emptyMap() else appliedChannels(authored, prefix.rig, stack),
        )
        val result = evaluate(prefix.rig, remaining, checkpoint = checkpoint)
        require(result.entries.none { entry -> entry.instance.enabled &&
            (entry.status != ModifierStatus.ACTIVE || entry.overrideIssues.any {
                it.kind == io.github.psd2live.core.GeneratedOverrideIssueKind.ORPHANED
            }) }) { "Applying this prefix would invalidate retained modifiers or their authored corrections" }
        require(complete.rig == result.rig) { "Applying this prefix would change the remaining modifiers' result" }
        return AppliedModifierPrefix(prefix.rig, remaining, result)
    }

    /** Mesh tracks in [applied] that the artist does not own: written by this prefix, or by one applied before it. */
    private fun appliedChannels(authored: RigIR, applied: RigIR, stack: RigModifierStack): Map<String, Set<Channel>> {
        val own = authored.meshes.associate { it.id to it.channels.keys - stack.appliedChannels[it.id].orEmpty() }
        return applied.meshes.associate { it.id to it.channels.keys - own[it.id].orEmpty() }.filterValues { it.isNotEmpty() }
    }

    /** Rest bounds from before any apply, for the meshes whose bounds in [applied] differ from them. */
    private fun appliedSourceBounds(authored: RigIR, applied: RigIR, stack: RigModifierStack): Map<String, ModifierSourceBounds> {
        // Source captures measure ordinary meshes at the parameter defaults, so an applied rest pose stays out here too.
        fun bounds(rig: RigIR) = MetaRigLandmarksExtractor.meshWorldBounds(rig.copy(restPose = emptyMap()))
        val source = bounds(authored).mapValues { (_, rect) -> ModifierSourceBounds(rect.left, rect.top, rect.right, rect.bottom) } +
            stack.appliedSourceBounds
        return bounds(applied).mapNotNull { (id, rect) ->
            source[id]?.takeUnless { MetaRigLandmarksExtractor.sameRect(LandmarkRect(it.left, it.top, it.right, it.bottom), rect) }
                ?.let { id to it }
        }.toMap()
    }

    private fun sourceLayers(rig: RigIR): Set<String> = rig.authoring.sources.flatMapTo(LinkedHashSet()) { file -> file.layers.map { it.key } }

    /** Retains only capabilities actually required or optionally consumed by [remainingInstances] or their overrides. */
    private fun pruneAppliedCapabilities(
        capabilities: List<ModifierCapability>,
        remainingInstances: List<RigModifierInstance>,
        remainingAppliedNodes: Map<String, AppliedModifierNode>,
        remainingOverrides: Map<String, List<JsonObject>>,
    ): List<ModifierCapability> {
        if (capabilities.isEmpty() || remainingInstances.isEmpty()) return emptyList()
        val needed = LinkedHashSet<ModifierCapability>()
        for (instance in remainingInstances) {
            val definition = remainingAppliedNodes[instance.id]?.definition(instance) ?: registry.definitionOrNull(instance)
                ?: return capabilities
            val explicitProviders = runCatching { definition.providers(instance) }.getOrElse { return capabilities }
            for (req in definition.requires + definition.optionalUpstream) {
                val provId = explicitProviders[req]
                for (cap in capabilities) {
                    if (registry.provides(cap, req) &&
                        cap.targets.any { it in instance.targets } &&
                        (provId == null || cap.id == provId)
                    ) {
                        needed += cap
                    }
                }
            }
            for ((type, provId) in explicitProviders) {
                for (cap in capabilities) {
                    if (cap.id == provId && registry.provides(cap, type)) {
                        needed += cap
                    }
                }
            }
            for ((_, provId) in instance.parameterProviders) {
                for (cap in capabilities) {
                    if (cap.id == provId) needed += cap
                }
            }
            for (command in remainingOverrides[instance.id].orEmpty()) {
                for (prov in command["providers"]?.jsonArray.orEmpty()) {
                    val provId = prov.jsonPrimitive.contentOrNull ?: continue
                    for (cap in capabilities) {
                        if (cap.id == provId) needed += cap
                    }
                }
            }
        }
        return capabilities.filter { it in needed }
    }

    /** Freeze one stage without moving it in front of its ancestors. Full-result equality remains mandatory. */
    fun applySelected(authored: RigIR, stack: RigModifierStack, id: String, checkpoint: () -> Unit = {}): RigModifierStack {
        require(id !in stack.appliedNodes) { "This content is already applied" }
        val index = stack.index(id)
        val instance = stack.instances[index]
        require(instance.enabled) { "Enable the selected modifier before applying its output" }
        val cache = RigModifierEvaluationCache()
        val complete = evaluate(authored, stack, cache, checkpoint = checkpoint)
        require(complete.entries.all { !it.instance.enabled || it.status == ModifierStatus.ACTIVE && it.overrideIssues.none {
            issue -> issue.kind == io.github.psd2live.core.GeneratedOverrideIssueKind.ORPHANED
        } }) { "Resolve failed dependencies and unmatched authored edits before applying" }
        val snapshot = requireNotNull(cache.snapshot)
        val definition = registry.definition(instance)
        val input = if (index == 0) authored else snapshot.outputs[index - 1]
        val output = snapshot.outputs[index]
        val readKeys = snapshot.readAlgorithms[id]?.reads?.keys?.filter { it.section !in setOf("context", "upstream") }
        val node = AppliedModifierNode(AppliedModifierNode.encode(input), AppliedModifierNode.encode(output),
            snapshot.capabilities.getValue(id), definition.requires, definition.providers(instance),
            definition.composableKinds, definition.exclusiveFamily, readKeys,
            motionInputs = definition.motionInputs(instance), motionOutputs = definition.motionOutputs(instance),
            algorithmWrites = snapshot.entries[index].algorithmWrites,
            physicsValidationOnly = definition.plugin is io.github.psd2live.algorithms.physics.PendulumAlgorithm,
            patchInputs = snapshot.entries[index].contributions.filter { it.change in setOf(ModifierChange.MODIFIED, ModifierChange.REMOVED) }
                .map { ModifierWrite(it.kind, it.id) }.distinct())
            .captureMotion(instance).capturePhysics()
        val candidate = stack.copy(
            appliedNodes = stack.appliedNodes + (id to node),
            overrides = stack.overrides - id,
            pendingWeightEdits = stack.pendingWeightEdits - id,
            initializationFailures = stack.initializationFailures - id,
            retryRevisions = stack.retryRevisions - id,
        )
        val verified = evaluate(authored, candidate, checkpoint = checkpoint)
        require(verified.rig == complete.rig && verified.entries.all { !it.instance.enabled || it.status == ModifierStatus.ACTIVE }) {
            "Applying the selected modifier would change the retained result"
        }
        return candidate
    }

    private fun compatible(a: Parameter, b: Parameter) =
        a.min == b.min && a.max == b.max && a.default == b.default && a.blend == b.blend && a.repeat == b.repeat && a.keys == b.keys

    private fun validateParameters(before: RigIR, after: RigIR, instance: RigModifierInstance, resolved: Map<String, Parameter> = emptyMap()) {
        require(after.parameters.map { it.id }.distinct().size == after.parameters.size) { "${instance.id} produced duplicate parameter IDs" }
        val previous = before.parameters.associateBy { it.id }
        after.parameters.forEach { parameter -> previous[parameter.id]?.let {
            require(compatible(it, parameter) || resolved[parameter.id]?.let { expected -> compatible(expected, parameter) } == true) { "${instance.id} changed shared parameter ${parameter.id}" }
        } }
    }

    private fun normalizeResult(rig: RigIR): RigIR {
        // Validate before indexing the parameter list: normalization must never hide duplicate IDs
        // or dangling tree entries. Reordering an already valid list preserves these invariants.
        AlgorithmResultValidation.validate(rig)
        return syncParametersFromTree(rig)
    }

    private fun syncParametersFromTree(rig: RigIR): RigIR {
        if (rig.parameterTree.isEmpty()) return rig
        val order = ArrayList<String>(rig.parameters.size)
        fun walk(nodes: List<io.github.psd2live.format.model.ParameterNode>) {
            for (node in nodes) when (node) {
                is io.github.psd2live.format.model.ParameterNode.Param -> order += node.id
                is io.github.psd2live.format.model.ParameterNode.Group -> walk(node.children)
            }
        }
        walk(rig.parameterTree)
        if (order.isEmpty()) return rig
        val byId = rig.parameters.associateBy { it.id }
        val seen = order.toHashSet()
        val next = order.map(byId::getValue) + rig.parameters.filter { it.id !in seen }
        return if (next.map { it.id } == rig.parameters.map { it.id }) rig else rig.copy(parameters = next)
    }

    private fun validateTargets(rig: RigIR, instance: RigModifierInstance) {
        // This legacy anchor only makes the world settings instance serializable; it supplies no geometry.
        if (instance.type == ShadowAlgorithmPlugin.TYPE_WORLD && instance.plugin == null) return
        val kindCounts = instance.targets.groupingBy { it.kind }.eachCount()
        val idsByKind = HashMap<String, Set<String>>()
        fun <T> contains(target: ModifierTarget, values: List<T>, id: (T) -> String): Boolean {
            if (kindCounts.getValue(target.kind) == 1) return values.any { id(it) == target.id }
            // Index only the current rig, and only when this kind is reached in target order.
            return target.id in idsByKind.getOrPut(target.kind) { values.mapTo(HashSet(), id) }
        }
        for (target in instance.targets) {
            val present = when (target.kind) {
                "mesh" -> contains(target, rig.meshes) { it.id }
                "deformer" -> contains(target, rig.deformers) { it.id }
                "part" -> contains(target, rig.parts) { it.id }
                "layer" -> sourceTargetExists(target)
                else -> false
            }
            require(present) { "${instance.id}: missing ${target.kind} ${target.id}" }
        }
    }

    private fun ownedKeyforms(before: RigIR, after: RigIR): List<ModifierKeyform> = buildList {
        fun <F> forms(kind: String, id: String, previous: io.github.psd2live.format.model.KeyGrid<F>?,
                      next: io.github.psd2live.format.model.KeyGrid<F>?, channel: String? = null) {
            if (next == null || previous == next) return
            val oldAxes = previous?.axes.orEmpty().associateBy { it.parameter }
            val addedAxes = if (oldAxes.keys != next.axes.mapTo(HashSet()) { it.parameter }) {
                next.axes.filter { it.parameter !in oldAxes }.also { added ->
                    added.forEach { add(ModifierKeyform(kind, id, it.parameter, channel)) }
                }
            } else emptyList()
            if (addedAxes.isNotEmpty() && oldAxes.isEmpty()) return
            val addedAxisIds = if (addedAxes.isEmpty()) emptySet() else addedAxes.mapTo(HashSet()) { it.parameter }
            val addedDefaults = if (addedAxisIds.isEmpty()) emptyMap()
                else after.parameters.filter { it.id in addedAxisIds }.associate { it.id to it.default }
            // Ownership follows every actual write, including changes on an existing axis or rest cell.
            fun coordinate(axes: List<io.github.psd2live.format.model.KeyAxis>, cell: io.github.psd2live.format.model.KeyCell<F>) =
                axes.mapIndexed { index, axis -> axis.parameter to axis.keys[cell.coordinate[index]] }.toMap()
            val previousCells = previous?.cells.orEmpty().associateBy { coordinate(previous!!.axes, it) }
            for (cell in next.cells) {
                val key = coordinate(next.axes, cell)
                if (addedAxisIds.any { param ->
                        val defaultValue = addedDefaults[param] ?: return@any true
                        kotlin.math.abs((key[param] ?: defaultValue) - defaultValue) > io.github.psd2live.rig.model.EPS_KEY
                    }) continue
                val projectedKey = if (addedAxisIds.isEmpty()) key else key - addedAxisIds
                if (previousCells[projectedKey]?.form == cell.form) continue
                val changedAxis = next.axes.firstOrNull { axis ->
                    axis.parameter !in addedAxisIds && (oldAxes[axis.parameter]?.keys.let { old ->
                        old == null || (0 until old.size).none { old[it] == key[axis.parameter] }
                    })
                } ?: next.axes.firstOrNull { it.parameter !in addedAxisIds } ?: next.axes.firstOrNull()
                add(ModifierKeyform(kind, id, changedAxis?.parameter.orEmpty(), channel, key))
            }
        }

        fun channels(kind: String, id: String, previous: io.github.psd2live.format.model.Channels, next: io.github.psd2live.format.model.Channels) {
            if (previous === next) return
            for ((channel, grid) in next) forms(kind, id, previous[channel], grid, channel.name.lowercase())
        }
        fun <F> shapes(kind: String, id: String, previous: List<io.github.psd2live.format.model.BlendBinding<F>>,
                       next: List<io.github.psd2live.format.model.BlendBinding<F>>) {
            if (previous === next || next.isEmpty()) return
            val oldByParam = previous.associateBy { it.parameter }
            for (binding in next) {
                if (oldByParam[binding.parameter] == binding) continue
                add(ModifierKeyform(kind, id, binding.parameter))
            }
        }
        if (before.deformers !== after.deformers) {
            val rotations = before.deformers.filterIsInstance<Deformer.Rotation>().associateBy { it.id }
            for (rotation in after.deformers.filterIsInstance<Deformer.Rotation>()) {
                val previous = rotations[rotation.id]
                if (previous === rotation) continue
                forms("rotation", rotation.id, previous?.pivot, rotation.pivot)
                channels("rotation", rotation.id, previous?.channels.orEmpty(), rotation.channels)
                shapes("rotation", rotation.id, previous?.shapes.orEmpty(), rotation.shapes)
            }
            val warps = before.deformers.filterIsInstance<Deformer.Warp>().associateBy { it.id }
            for (warp in after.deformers.filterIsInstance<Deformer.Warp>()) {
                val previous = warps[warp.id]
                if (previous === warp) continue
                forms("warp", warp.id, previous?.lattice, warp.lattice)
                channels("warp", warp.id, previous?.channels.orEmpty(), warp.channels)
                shapes("warp", warp.id, previous?.shapes.orEmpty(), warp.shapes)
            }
        }
        if (before.meshes !== after.meshes) {
            val meshes = before.meshes.associateBy { it.id }
            for (mesh in after.meshes) {
                val previous = meshes[mesh.id]
                if (previous === mesh) continue
                forms("mesh", mesh.id, previous?.offsets, mesh.offsets)
                channels("mesh", mesh.id, previous?.channels.orEmpty(), mesh.channels)
                shapes("mesh", mesh.id, previous?.shapes.orEmpty(), mesh.shapes)
            }
        }
    }

    companion object {
    /** True when [id] has no unapplied upstream instances (e.g. index 0) and can be cleanly prefix-applied into Base IR. */
    fun canPromoteSelectedToPrefix(stack: RigModifierStack, id: String): Boolean {
        val index = stack.index(id)
        if (id in stack.appliedNodes) return false
        if (!stack.instances[index].enabled) return false
        return stack.instances.take(index).all { stack.isLockedApplied(it.id) }
    }

    private val WAVE_WORKERS: Int get() = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 12)
    private val waveWorkers: ThreadPoolExecutor = ThreadPoolExecutor(
        WAVE_WORKERS,
        WAVE_WORKERS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { task ->
        Thread(task, "psd2live-modifier-wave").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun contributions(before: RigIR, after: RigIR): List<ModifierContribution> = buildList {
        fun <T> compareIndexed(kind: String, a: Map<String, T>, b: Map<String, T>) {
            for ((id, value) in b) when {
                id !in a -> add(ModifierContribution(kind, id, ModifierChange.ADDED))
                a[id] != value -> add(ModifierContribution(kind, id, ModifierChange.MODIFIED))
            }
            for (id in a.keys) if (id !in b) add(ModifierContribution(kind, id, ModifierChange.REMOVED))
        }
        fun <T> compare(kind: String, left: List<T>, right: List<T>, key: (T) -> String) {
            if (left === right) return
            val a = left.associateBy(key); val b = right.associateBy(key)
            require(a.size == left.size && b.size == right.size) { "Duplicate $kind IDs in modifier output" }
            compareIndexed(kind, a, b)
        }
        compare("parameter", before.parameters, after.parameters) { it.id }
        compare("part", before.parts, after.parts) { it.id }
        compare("deformer", before.deformers, after.deformers) { it.id }
        if (before.meshes !== after.meshes) {
            val previousMeshes = before.meshes.associateBy { it.id }
            val nextMeshes = after.meshes.associateBy { it.id }
            require(previousMeshes.size == before.meshes.size && nextMeshes.size == after.meshes.size) {
                "Duplicate mesh IDs in modifier output"
            }
            compareIndexed("mesh", previousMeshes, nextMeshes)
            for (id in previousMeshes.keys + nextMeshes.keys) {
                val previous = previousMeshes[id]; val next = nextMeshes[id]
                val oldMasks = previous?.maskedBy.orEmpty(); val newMasks = next?.maskedBy.orEmpty()
                val oldInverted = previous?.invertMask == true; val newInverted = next?.invertMask == true
                if (oldMasks != newMasks || oldInverted != newInverted) {
                    val change = when { oldMasks.isEmpty() && newMasks.isNotEmpty() -> ModifierChange.ADDED
                        newMasks.isEmpty() && oldMasks.isNotEmpty() -> ModifierChange.REMOVED
                        else -> ModifierChange.MODIFIED }
                    add(ModifierContribution("relations", "mask:$id", change,
                        ModifierMaskRelation(id, oldMasks, newMasks, oldInverted, newInverted)))
                }
            }
        }
        compare("glue", before.glues, after.glues) { it.id ?: "${it.meshA.length}:${it.meshA}${it.meshB}" }
        compare("bone", before.bones, after.bones) { it.id }
        compare("surfaceSlice", before.surfaceSlices, after.surfaceSlices) { it.id }
        compare("physics", before.physics.groups, after.physics.groups) { it.id }
        compare("motion", before.clips, after.clips) { it.id }
        if (before.parameterLinks != after.parameterLinks) add(ModifierContribution("relations", "parameter-links", ModifierChange.MODIFIED))
        if (before.parameterRoles != after.parameterRoles) add(ModifierContribution("relations", "parameter-roles", ModifierChange.MODIFIED))
        if (before.rootChildren != after.rootChildren) add(ModifierContribution("hierarchy", "root", ModifierChange.MODIFIED))
        if (before.parameterTree != after.parameterTree) add(ModifierContribution("hierarchy", "parameters", ModifierChange.MODIFIED))
    }
    }
}
