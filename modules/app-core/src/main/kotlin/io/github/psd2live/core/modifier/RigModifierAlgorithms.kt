/**
 * Builds modifier registries and evaluators bridging built-in and worker plugins with editable models.
 * Also applies and filters modifier override commands while preserving export-only [RigIR] sidecars.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.*
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.edit.withParametersSyncedFromTree
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Adapters for generators that already accept an authored model. Binding recipes need source-aware adapters. */
object RigModifierAlgorithms {
    private val emptyRegistry = RigModifierRegistry(emptyList())
    @Volatile private var catalog: Pair<Long, RigModifierRegistry>? = null
    val registry: RigModifierRegistry get() {
        val revision = ModifierPluginStore.shared.revision.value
        return catalog?.takeIf { it.first == revision }?.second ?: registryFor(null).also { catalog = revision to it }
    }

    private fun registryFor(source: RigModifierSource?, stack: RigModifierStack? = null,
                            workerSession: ModifierPluginWorkers.Session? = null,
                            overlayPackages: List<InstalledModifierPlugin> = emptyList()): RigModifierRegistry =
        RigBuildProfile.stage("modifier source registry") {
            val builtins = BuiltinModifierPlugins.definitions(source) + SkeletonSkinModifier.definition(source)
            val resolveRasters = source?.let { it::resolveRasters } ?: RigModifierRasterAssets::resolve
            // Current canonical packages use the in-process definitions. Explicit worker names and older package
            // digests still resolve through the catalog, including providers preserved by prefix application.
            val references = stack?.let {
                buildSet {
                    fun include(type: String, version: Int, plugin: ModifierPluginReference?) {
                        if (plugin == null || plugin == BuiltinModifierPlugins.reference(type, version)) return
                        // A same-version builtin whose JAR digest shifted across builds runs natively on
                        // the host builtin unless the project explicitly carries a trusted embedded copy.
                        if (BuiltinModifierPlugins.isSameVersionBuiltinReference(type, version, plugin) &&
                            ModifierPluginStore.shared.resolveEmbeddedPlugin(plugin)?.isRunnable != true) return
                        add(plugin)
                    }
                    it.instances.filterNot { entry -> entry.id in it.appliedNodes }
                        .forEach { entry -> include(entry.type, entry.version, entry.plugin) }
                    it.appliedCapabilities.filter { provider -> provider.provides == null }
                        .forEach { provider -> include(provider.type, provider.version, provider.plugin) }
                }
            }
            val referencePinsContext: (() -> ModifierAlgorithmContext)? = source?.let { src ->
                { RigReferencePinsCapture.capture(src.rawArtwork, src.config.referencePins) }
            }
            val sourceArtworkContext: (() -> ModifierAlgorithmContext)? = source?.let { src ->
                { src.sourceArtworkContext() }
            }
            val irSourceArtworkContext: ((RigIR) -> ModifierAlgorithmContext)? = source?.let { src ->
                { rig -> src.sourceArtworkContext(rig) }
            }
            val workers = if (references?.isEmpty() == true && overlayPackages.isEmpty()) emptyList() else ModifierPluginCatalog.definitions(
                captured = builtins, resolveRasters = resolveRasters, references = references, workerSession = workerSession,
                overlayPackages = overlayPackages, referencePinsContext = referencePinsContext,
                sourceArtworkContext = sourceArtworkContext, irSourceArtworkContext = irSourceArtworkContext)
            RigModifierRegistry(builtins + workers)
        }

    fun evaluator(source: RigModifierSource? = null, stack: RigModifierStack? = null,
                  rawSourceRotations: Boolean = false, workerSession: ModifierPluginWorkers.Session? = null,
                  overlayPackages: List<InstalledModifierPlugin> = emptyList()): RigModifierEvaluator {
        val protectedOpacity by lazy { MouthVisibilityCustomization.protectedTracks(source, stack) }
        return RigModifierEvaluator(
            when {
                stack?.instances?.isEmpty() == true -> emptyRegistry
                source == null && workerSession == null && overlayPackages.isEmpty() -> registry
                else -> registryFor(source, stack, workerSession, overlayPackages)
            },
            sourceTargetExists = { it.kind == "layer" && source?.hasLayer(it.id) == true },
            physicsOrder = source?.physicsOrder.orEmpty(),
            rawSourceRotations = rawSourceRotations,
            algorithmInstance = MouthVisibilityCustomization::algorithmInstance,
            customizeGenerated = { before, generated, instance -> MouthVisibilityCustomization.apply(source, before, generated, instance) },
            resolveRasters = source?.let { it::resolveRasters } ?: RigModifierRasterAssets::resolve) { rig, instance, commands ->
            var model = RigIrMapper.fromIr(rig)
            val issues = ArrayList<GeneratedOverrideIssue>()
            val parameterOverrides = HashSet<String>()
            for (command in commands) {
                if (GeneratedOverrides.isOverride(command)) {
                    val result = GeneratedOverrides.apply(model, command)
                    model = result.model
                    issues += result.issues
                } else if (command["op"]?.jsonPrimitive?.content == "structure" && command["generator"]?.jsonPrimitive?.content == "modifier:${instance.id}") {
                    val edit = command.getValue("edits").jsonArray.single().jsonObject
                    val kind = edit.getValue("kind").jsonPrimitive.content
                    val id = edit.getValue("id").jsonPrimitive.content
                    try {
                        model = io.github.psd2live.core.scene.SceneCommandApplier.apply(model, command)
                        if (kind == "parameter" && edit.getValue("action").jsonPrimitive.content == "update") parameterOverrides += id
                    } catch (_: IllegalArgumentException) {
                        issues += GeneratedOverrideIssue(GeneratedOverrideIssueKind.ORPHANED, "modifier:${instance.id}",
                            "$kind:$id", emptyMap(), 1, 1, GeneratedOverrideOrphanReason.SUPERSEDED)
                    }
                } else if (command["op"]?.jsonPrimitive?.content in setOf("parameter_keys", "delete") &&
                    command["generator"]?.jsonPrimitive?.content == "modifier:${instance.id}") {
                    val changed = try {
                        val edited = io.github.psd2live.core.scene.SceneCommandApplier.apply(model, command)
                        if (command["target"] == null && command["parameter"]?.jsonPrimitive?.content == ClosedMouthVisibility.PARAMETER.raw)
                            MouthVisibilityCustomization.keepOpacity(model, edited, protectedOpacity)
                        else edited
                    } catch (_: IllegalArgumentException) {
                        model
                    } catch (_: NoSuchElementException) {
                        model
                    }
                    val target = command["target"]?.jsonPrimitive?.content
                    val parameter = command.getValue("parameter").jsonPrimitive.content
                    if (changed === model) {
                        issues += GeneratedOverrideIssue(GeneratedOverrideIssueKind.ORPHANED, "modifier:${instance.id}",
                            target ?: "parameter:$parameter", emptyMap(), 1, 1, GeneratedOverrideOrphanReason.MISSING_KEYFORM)
                    } else if (target == null) parameterOverrides += parameter
                    model = changed
                } else model = io.github.psd2live.core.scene.SceneCommandApplier.apply(model, command)
            }
            val updated = rig.withPuppet(model)
            ModifierOverrideResult(updated, issues, updated.parameters.filter { it.id in parameterOverrides }.associateBy { it.id })
        }
    }

    /** Retains only override commands that apply without producing ORPHANED issues against [rig]. */
    fun filterValidOverrides(
        rig: RigIR,
        instance: RigModifierInstance,
        commands: List<JsonObject>,
        source: RigModifierSource? = null,
        stack: RigModifierStack? = null,
    ): List<JsonObject> {
        if (commands.isEmpty()) return emptyList()
        val protectedOpacity by lazy { MouthVisibilityCustomization.protectedTracks(source, stack) }
        var model = RigIrMapper.fromIr(rig)
        val retained = ArrayList<JsonObject>(commands.size)
        for (command in commands) {
            if (GeneratedOverrides.isOverride(command)) {
                val result = GeneratedOverrides.apply(model, command)
                if (result.issues.none { it.kind == GeneratedOverrideIssueKind.ORPHANED }) {
                    model = result.model
                    retained += command
                }
            } else if (command["op"]?.jsonPrimitive?.content == "structure" && command["generator"]?.jsonPrimitive?.content == "modifier:${instance.id}") {
                try {
                    model = io.github.psd2live.core.scene.SceneCommandApplier.apply(model, command)
                    retained += command
                } catch (_: IllegalArgumentException) {
                    // Drop superseded/orphaned structure edit
                }
            } else if (command["op"]?.jsonPrimitive?.content in setOf("parameter_keys", "delete") &&
                command["generator"]?.jsonPrimitive?.content == "modifier:${instance.id}") {
                val changed = try {
                    val edited = io.github.psd2live.core.scene.SceneCommandApplier.apply(model, command)
                    if (command["target"] == null && command["parameter"]?.jsonPrimitive?.content == ClosedMouthVisibility.PARAMETER.raw)
                        MouthVisibilityCustomization.keepOpacity(model, edited, protectedOpacity)
                    else edited
                } catch (_: IllegalArgumentException) {
                    model
                } catch (_: NoSuchElementException) {
                    model
                }
                if (changed !== model) {
                    model = changed
                    retained += command
                }
            } else {
                try {
                    model = io.github.psd2live.core.scene.SceneCommandApplier.apply(model, command)
                    retained += command
                } catch (_: IllegalArgumentException) {
                    // Drop unapplicable command
                }
            }
        }
        return retained
    }

    fun simulationOutputs(instance: RigModifierInstance, source: RigSimEdit): RigSimEdit =
        io.github.psd2live.algorithms.simulation.SimulationOutputs.outputs(instance, source)

}

/** Keep sidecars and export-only fields while replacing all fields owned by the editable puppet. */
fun RigIR.withPuppet(model: PuppetModel): RigIR = RigIrMapper.toIr(model.withParametersSyncedFromTree()).copy(
    textures = textures, physics = physics, clips = clips, parameterRoles = parameterRoles,
    restPose = restPose, advanced = advanced, hitAreas = hitAreas,
)
