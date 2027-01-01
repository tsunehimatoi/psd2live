/** Candidate workspace builder for the PSD import guide before publishing. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.RigLegacyBindings
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.project.OwnedProjectSource
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import io.github.psd2live.project.rawConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Parameter
import java.nio.file.Path
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** A candidate belongs to the import page until the ordinary source-install boundary publishes it. */
class WorkspacePsdGuide(
    val path: Path,
    val storeRoot: Path,
    val owned: OwnedProjectSource,
    val base: Candidate,
) {
    data class Candidate(val document: WorkspaceDocument, val model: RigPreviewModel)
    /** Immutable renderer inputs, independent of the currently installed project's views and pose. */
    class Preview(val model: RigPreviewModel, val bounds: Bounds, val visible: Set<String>)

    fun preview(candidate: Candidate): Preview = Preview(candidate.model, candidate.model.analysis.anchors.character,
        candidate.document.renderVisibleLayers(candidate.model))

    data class Turn(val instance: RigModifierInstance, val x: Parameter, val y: Parameter)
    data class GlobalMeshSettings(
        val mesh: MeshSettings,
        val alphaThreshold: Int,
        val alphaCoverage: Boolean,
        val units: MeshUnits,
        val trace: MeshTrace,
    )
    data class Split(val id: String, val names: List<String>, val sides: List<Side>) {
        fun operation() = WorkspaceDocumentOperation("source_split_components", buildJsonObject {
            put("layer_id", id)
            put("names", JsonArray(names.map(::JsonPrimitive)))
            put("sides", JsonArray(sides.map { JsonPrimitive(it.name.lowercase()) }))
        })
    }

    private val builder = WorkspacePreviewBuilder(deferRuntimeBundles = true)

    fun globalMeshSettings(candidate: Candidate): GlobalMeshSettings {
        val cfg = candidate.document.rawConfig()
        return GlobalMeshSettings(
            mesh = MeshSettings(
                outerMargin = cfg.meshOuterMargin,
                edgeMode = cfg.meshEdgeMode,
                edgeWidth = cfg.meshEdgeWidth,
                maxEdgeDistance = cfg.meshMaxEdgeDistance,
                interiorDensity = cfg.meshInteriorDensity,
                fillAlgorithm = cfg.meshFillAlgorithm,
                suppressBoundaryDiagonals = cfg.meshSuppressBoundaryDiagonals,
                fillParameters = cfg.meshFillParameters,
                wrap = cfg.meshWrap,
            ),
            alphaThreshold = cfg.alphaThreshold,
            alphaCoverage = cfg.meshAlphaCoverage,
            units = cfg.meshUnits,
            trace = cfg.meshTrace,
        )
    }

    fun layerMeshSettings(candidate: Candidate, layerId: String): MeshSettings {
        val layer = candidate.model.analysis.layers.firstOrNull { it.source.id.raw == layerId }
        val config = candidate.document.config()
        return if (layer != null) RigSourceMeasurements.meshSettings(layer, config).first
        else candidate.document.meshOverrides[layerId] ?: config.defaultMeshSettings(null)
    }

    fun hasCustomMeshSettings(candidate: Candidate): Boolean =
        candidate.document.meshOverrides.isNotEmpty() || globalMeshSettings(candidate) != globalMeshSettings(base)

    private fun globalMeshChanges(settings: GlobalMeshSettings): JsonObject = buildJsonObject {
        put("meshOuterMargin", settings.mesh.outerMargin)
        put("meshEdgeMode", settings.mesh.edgeMode.name)
        put("meshEdgeWidth", settings.mesh.edgeWidth)
        put("meshMaxEdgeDistance", settings.mesh.maxEdgeDistance)
        put("meshInteriorDensity", settings.mesh.interiorDensity)
        put("meshFillAlgorithm", settings.mesh.fillAlgorithm.name)
        put("meshSuppressBoundaryDiagonals", settings.mesh.suppressBoundaryDiagonals)
        put("meshFillParameters", WorkspaceSettingsCodec.encodeFillParameters(settings.mesh.fillParameters))
        put("meshWrap", settings.mesh.wrap)
        put("alphaThreshold", settings.alphaThreshold)
        put("meshAlphaCoverage", settings.alphaCoverage)
        put("meshUnits", settings.units.name)
        put("meshTrace", settings.trace.name)
    }

    suspend fun withGlobalMesh(candidate: Candidate, settings: GlobalMeshSettings): Candidate {
        val merged = mergeProjectSettings(candidate.document.settings, globalMeshChanges(settings))
        if (merged == candidate.document.settings) return candidate
        val document = candidate.document.copy(settings = merged)
        return Candidate(document, builder.build(document, candidate.model))
    }

    suspend fun withLayerMesh(candidate: Candidate, layerId: String, settings: MeshSettings?): Candidate {
        val document = if (settings == null) {
            WorkspaceDocumentEdits.mesh(candidate.document, candidate.model, layerId, changes = null, reset = true)
        } else {
            val fields = buildJsonObject {
                put("outerMargin", settings.outerMargin)
                put("edgeMode", settings.edgeMode.name)
                put("edgeWidth", settings.edgeWidth)
                put("maxEdgeDistance", settings.maxEdgeDistance)
                put("interiorDensity", settings.interiorDensity)
                put("fillAlgorithm", settings.fillAlgorithm.name)
                put("suppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
                put("fillParameters", WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
                put("wrap", settings.wrap)
                settings.alphaCoverage?.let { put("alphaCoverage", it) }
                settings.alphaThreshold?.let { put("alphaThreshold", it) }
            }
            WorkspaceDocumentEdits.mesh(candidate.document, candidate.model, layerId, changes = fields, reset = false)
        }
        if (document == candidate.document) return candidate
        return Candidate(document, builder.build(document, candidate.model))
    }

    suspend fun resetMesh(candidate: Candidate): Candidate {
        val merged = mergeProjectSettings(candidate.document.settings, globalMeshChanges(globalMeshSettings(base)))
        val document = candidate.document.copy(settings = merged, meshOverrides = emptyMap())
        if (document == candidate.document) return candidate
        return Candidate(document, builder.build(document, candidate.model))
    }

    /**
     * Re-applies [decisions] from [base] while carrying over any global or per-layer mesh customizations
     * present on [meshCandidate] so revisiting the Split step never drops user mesh tweaks.
     */
    suspend fun splitPreservingMesh(meshCandidate: Candidate, decisions: List<Split>): Candidate {
        val customGlobal = globalMeshSettings(meshCandidate) != globalMeshSettings(base)
        val overrides = meshCandidate.document.meshOverrides
        if (decisions.isEmpty() && !customGlobal && overrides.isEmpty()) return base
        val context = currentCoroutineContext()
        val splitDoc = runInterruptible(Dispatchers.Default) {
            decisions.fold(base.document) { document, decision ->
                WorkspacePartitionEdits.apply(decision.operation(), document, base.model,
                    WorkspaceRasterWork.Direct.cancellable(context), freshSource = true)
            }
        }
        val activeIds = splitDoc.source.layers.mapTo(HashSet()) { it.id.raw }
        val keptOverrides = overrides.filterKeys { it in activeIds }
        var document = splitDoc.copy(meshOverrides = keptOverrides)
        if (customGlobal) {
            document = document.copy(settings = mergeProjectSettings(document.settings, globalMeshChanges(globalMeshSettings(meshCandidate))))
        }
        if (document == meshCandidate.document) return meshCandidate
        return Candidate(document, builder.build(document, meshCandidate.model))
    }

    suspend fun splits(candidate: Candidate): Map<String, MeshComponentSplit.Plan> {
        val context = currentCoroutineContext()
        return runInterruptible(Dispatchers.Default) {
            candidate.model.analysis.layers.mapNotNull { layer ->
                context.ensureActive()
                val id = layer.source.id.raw
                WorkspacePartitionEdits.componentPlan(candidate.model, id, context::ensureActive)?.let { id to it }
            }.toMap()
        }
    }

    suspend fun defaultSplits(candidate: Candidate): List<Split> {
        val layersById = candidate.model.analysis.layers.associateBy { it.source.id.raw }
        val midlineX = candidate.model.analysis.anchors.faceCenterX
        return splits(candidate).map { (id, plan) ->
            val layer = layersById.getValue(id)
            defaultSplit(id, layer.source.name, plan, layer.semantic.side, midlineX)
        }
    }

    suspend fun split(candidate: Candidate, decisions: List<Split>): Candidate {
        val context = currentCoroutineContext()
        val document = runInterruptible(Dispatchers.Default) {
            decisions.fold(candidate.document) { document, decision ->
                WorkspacePartitionEdits.apply(decision.operation(), document, candidate.model,
                    WorkspaceRasterWork.Direct.cancellable(context), freshSource = true)
            }
        }
        return Candidate(document, builder.build(document, candidate.model))
    }

    suspend fun bindings(candidate: Candidate, overrides: Map<String, LayerClassificationOverride>): PsdGuideBindings.Result =
        runInterruptible(Dispatchers.Default) { PsdGuideBindings.inspect(candidate.model.analysis, overrides) }

    suspend fun preset(candidate: Candidate, bindings: PsdGuideBindings.Result, id: String, richness: String, skeleton: Boolean = false): Candidate {
        val classified = candidate.document.copy(layerOverrides = candidate.document.layerOverrides + bindings.overrides)
        val baseline = if (classified.layerOverrides == candidate.document.layerOverrides) candidate.model
            else builder.build(classified, candidate.model)
        val context = currentCoroutineContext()
        val document = runInterruptible(Dispatchers.Default) {
            WorkspacePresetSwitch.apply(classified, id, WorkspaceRasterWork.Direct.cancellable(context), baseline, richness, skeleton = skeleton)
        }
        return Candidate(document, builder.build(document, baseline))
    }

    fun turn(candidate: Candidate): Turn? {
        val active = candidate.model.modifierEvaluation?.entries.orEmpty()
            .filter { it.status == ModifierStatus.ACTIVE }.map { it.instance }
        val instance = active.lastOrNull { it.type == "face.depth-turn" }
            ?: active.lastOrNull { it.type == "face" && it.config["mode"]?.jsonPrimitive?.contentOrNull == "legacy" &&
                ModifierPartConfig.enabled(it.config, "depthTurn") }
            ?: active.lastOrNull { it.type == RigLegacyBindings.FITTED_FACE ||
                it.type == "face" && it.config["mode"]?.jsonPrimitive?.contentOrNull != "legacy" }
            ?: return null
        val parameters = candidate.model.rig.puppet.parameters.associateBy { it.id }
        return Turn(instance, parameters[StandardParameters.ANGLE_X] ?: return null, parameters[StandardParameters.ANGLE_Y] ?: return null)
    }

    fun turnValues(turn: Turn): Map<String, Float> {
        val instance = turn.instance
        val config = instance.config
        val sourceConfig = if (instance.type == "face" && config["mode"]?.jsonPrimitive?.contentOrNull == "legacy") {
            config["subConfigs"]?.jsonObject?.get("face.depth-turn")?.jsonObject ?: JsonObject(emptyMap())
        } else {
            config
        }
        val stored = sourceConfig["values"]?.jsonObject.orEmpty()
        return io.github.psd2live.document.settings.RigModules.FACE_DEPTH_TURN.knobs.associate { knob ->
            knob.id to (stored[knob.id]?.jsonPrimitive?.floatOrNull ?: knob.default)
        }
    }

    private fun turnRequest(turn: Turn, values: Map<String, Float>): JsonObject {
        val instance = turn.instance
        val config = instance.config
        fun updated(original: JsonObject) = JsonObject(original + ("values" to
            JsonObject(original["values"]?.jsonObject.orEmpty() + values.mapValues { JsonPrimitive(it.value) })))
        val next = if (instance.type == "face" && instance.config["mode"]?.jsonPrimitive?.contentOrNull == "legacy") {
            val type = "face.depth-turn"
            val children = config["subConfigs"]?.jsonObject.orEmpty()
            val child = children[type]?.jsonObject ?: JsonObject(emptyMap())
            JsonObject(config + ("subConfigs" to JsonObject(children + (type to updated(child)))))
        } else updated(config)
        return buildJsonObject {
            put("id", instance.id)
            put("type", instance.type)
            put("config", next)
        }
    }

    suspend fun withStyle(candidate: Candidate, turn: Turn, values: Map<String, Float>): Candidate {
        val context = currentCoroutineContext()
        val document = runInterruptible(Dispatchers.Default) {
            WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_update", turnRequest(turn, values)),
                candidate.document, candidate.model, WorkspaceRasterWork.Direct.cancellable(context))
        }
        val styled = Candidate(document, builder.build(document, candidate.model))
        if (turn(styled)?.instance?.id != turn.instance.id) {
            styled.model.modifierBuildOwner?.takeUnless { it.published || it === candidate.model.modifierBuildOwner }?.close()
            error("Head turn could not be generated")
        }
        return styled
    }

    suspend fun prepareStyle(candidate: Candidate, turn: Turn, values: Map<String, Float>): Preview =
        WorkspaceTurnStylePreview.modelSlots.withPermit {
            val model = WorkspaceDocumentCommands.buildTurnStyleStack(candidate.document, candidate.model,
                turnRequest(turn, values), shareOwner = false)
            try {
                val entry = model.modifierEvaluation?.entries?.firstOrNull { it.instance.id == turn.instance.id }
                require(entry?.status == ModifierStatus.ACTIVE) { entry?.error ?: "Head turn could not be generated" }
                // Keep the immutable render data; each static style build can release its worker immediately.
                Preview(model.copy(), candidate.model.analysis.anchors.face, candidate.document.renderVisibleLayers(model))
            } finally {
                model.modifierBuildOwner?.takeUnless { it.published }?.close()
            }
        }

    companion object {
        fun isPairedSkeletonArt(tag: SemanticTag, side: Side) = side == Side.NONE &&
            tag in setOf(SemanticTag.HANDWEAR, SemanticTag.LEGWEAR, SemanticTag.FOOTWEAR, SemanticTag.WINGS)

        fun defaultSplit(
            layerId: String,
            layerName: String,
            plan: MeshComponentSplit.Plan,
            sourceSide: Side = Side.NONE,
            midlineX: Float? = null,
        ): Split {
            val components = plan.components
            val count = components.size
            val leftRight = MeshComponentSplit.prefersLeftRight(plan, sourceSide, midlineX)
            val topBottom = !leftRight && MeshComponentSplit.prefersTopBottom(plan)
            val names = MutableList(count) { "" }
            val sides = MutableList(count) { Side.NONE }
            when {
                leftRight -> {
                    val suffixes = listOf("r", "l")
                    val lrSides = listOf(Side.RIGHT, Side.LEFT)
                    components.indices.sortedBy { components[it].centerX }.forEachIndexed { position, component ->
                        names[component] = "$layerName-${suffixes[position]}"
                        sides[component] = lrSides[position]
                    }
                }
                topBottom -> {
                    val suffixes = listOf("t", "b")
                    components.indices.sortedBy { components[it].centerY }.forEachIndexed { position, component ->
                        names[component] = "$layerName-${suffixes[position]}"
                    }
                }
                else -> {
                    for (i in 0 until count) {
                        names[i] = "$layerName-${i + 1}"
                    }
                }
            }
            return Split(layerId, names, sides)
        }
    }
}
