/** Pure candidate document edit dispatch across direct scene mutations and modifier-stack routing. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.application.atlas.WorkspaceTextureEdits
import io.github.psd2live.core.AppliedMotionRecords
import io.github.psd2live.core.AppliedPhysics
import io.github.psd2live.core.DocumentGenerators
import io.github.psd2live.core.GeneratedOverrides
import io.github.psd2live.core.GeneratedParameterAdoption
import io.github.psd2live.core.GeometryEditStages
import io.github.psd2live.core.LayerSemantic
import io.github.psd2live.core.ModelSidecars
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionLoops
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.PhysicsAuthoring
import io.github.psd2live.core.PhysicsCatalog
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.PhysicsGroup
import io.github.psd2live.core.PhysicsOrigin
import io.github.psd2live.core.PuppetSourceAtlas
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SkeletonAutoBuilder
import io.github.psd2live.core.SkeletonDraftEdits
import io.github.psd2live.core.SwingAuthoring
import io.github.psd2live.core.SwingCatalog
import io.github.psd2live.core.defaultMeshSettings
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigParameterEdit
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.config
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A request is a pure candidate edit; it has no paths, jobs, UI projection or history effects. */
data class WorkspaceDocumentOperation(val operation: String, val request: JsonObject, val alias: String? = null)

interface WorkspaceDocumentPort {
    suspend fun applyDocumentEdits(state: String, summary: String, edits: List<WorkspaceDocumentOperation>,
                                  author: MutationAuthor): WorkspaceMutationResult
    suspend fun previewDocumentEdits(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject
    /** [WorkspaceDocumentCommands.previewRegeneration] on the current workspace. */
    suspend fun previewRegeneration(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject
    /** Dry-run [edits] with full candidate preparation, variable resolution, and validation without committing. */
    suspend fun dryRunDocumentEdits(state: String, edits: List<WorkspaceDocumentOperation>): JsonObject =
        throw UnsupportedOperationException("dry_run is not supported by this WorkspaceDocumentPort")
}

object WorkspaceDocumentEdits {
    val supported: Set<String> = setOf("settings_update", "layer_classify", "layer_mesh_update",
        "parameter_create", "parameter_update", "parameter_delete", "rig_deform", "keyform_apply",
        "rig_edit_structure", "object_edit_appearance", "vertex_group_update", WorkspaceDrawOrderEdits.OP, WorkspaceRasterEdits.REBUILD_MESH, WorkspaceStructureMeshEdits.OP, WorkspaceMeshFillStrokeEdits.OP) + WorkspaceLayerTransform.supported +
        WorkspaceRasterCommands.supported + WorkspaceLayerEdits.supported + WorkspaceAssetLayerEdits.supported + WorkspacePartitionCommands.supported + WorkspaceGenerationUpdate.supported + WorkspaceWarpEdits.supported + WorkspaceWarpControlEdits.supported +
        setOf("auto", "put", "patch", "enable", "bone", "move", "bind", "remove", "delete").map { "skeleton_$it" } +
        setOf("put", "delete", "seed_builtin", "set_key", "delete_key", "remove_curve", "pose", "move_keys", "delete_keys", "paste_keys", "replace_keys", "preset", "create", "duplicate", "rename", "properties", "close_loop", "set_event", "delete_event").map { "motion_$it" } +
        setOf("warp", "rotation", "glue", "topology").map { "canvas_$it" } +
        setOf("put", "delete", "deform").map { "path_$it" } +
        setOf("swing_put", "swing_delete", "interior_put", "interior_delete") + WorkspacePhysicsEdits.batchable + WorkspaceSimulationEdits.supported + WorkspaceCanvasWeightEdits.supported + WorkspaceDeformPrimitiveEdits.supported + WorkspaceCanvasDeformEdits.supported + WorkspaceTextureEdits.supported +
        WorkspaceLayoutEdits.supported + WorkspaceMaterialEdits.supported + WorkspaceHitAreaEdits.supported + WorkspaceRuntimeExtensionEdits.supported + WorkspaceSidecarEdits.supported + WorkspaceObjectEdits.supported + WorkspaceModifierEdits.supported + WorkspaceShadowEdits.supported

    /**
     * [operation] on the complete editing document. Layout generation state only gates automatic semantic rigging;
     * every mesh, including one placed since the last generation, accepts the ordinary authoring commands.
     */
    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              simulationWork: WorkspaceSimulationWork = WorkspaceSimulationWork.Direct,
              physicsWork: WorkspacePhysicsWork = WorkspacePhysicsWork.Direct,
              rasterWork: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
              assetResources: WorkspaceAssetWorkflow? = null,
              draftInputs: WorkspaceModifierDraftInputs? = null,
              bakeSourceClipId: String? = null): WorkspaceDocument =
        WorkspaceReferenceMeshes.ensure(
            applyGenerated(operation, document, model, simulationWork, physicsWork, rasterWork, assetResources, draftInputs,
                bakeSourceClipId), model)

    private fun applyGenerated(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              simulationWork: WorkspaceSimulationWork, physicsWork: WorkspacePhysicsWork, rasterWork: WorkspaceRasterWork,
              assetResources: WorkspaceAssetWorkflow?, draftInputs: WorkspaceModifierDraftInputs?,
              bakeSourceClipId: String?): WorkspaceDocument {
        val request = operation.request
        WorkspacePartitionEdits.requireCurrentSplitReferences(document.rigEdits, model, request)
        // Every document operation, not only journal edits: a copy over the bangs is made anew on each build.
        refuseCopies(model, request)
        return when (operation.operation) {
            in WorkspaceModifierEdits.supported, "modifier_rebind" -> WorkspaceModifierEdits.apply(operation, document, model, rasterWork, draftInputs)
            WorkspaceDrawOrderEdits.OP -> WorkspaceDrawOrderEdits.apply(document, model, request)
            WorkspaceLayerTransform.OP -> WorkspaceLayerTransform.apply(document, model, request)
            WorkspaceRasterEdits.REBUILD_MESH -> WorkspaceRasterEdits.rebuildMesh(document, model, request.text("layer_id"), rasterWork)
            WorkspaceStructureMeshEdits.OP -> WorkspaceStructureMeshEdits.apply(document, model, request, rasterWork)
            WorkspaceMeshFillStrokeEdits.OP -> WorkspaceMeshFillStrokeEdits.apply(document, model, request, rasterWork)
            in WorkspaceTextureEdits.supported -> WorkspaceTextureEdits.apply(operation, document, model, rasterWork::checkpoint)
            in WorkspaceLayoutEdits.supported -> WorkspaceLayoutEdits.apply(operation, document, model, rasterWork)
            in WorkspaceMaterialEdits.supported -> WorkspaceMaterialEdits.apply(operation, document, model, rasterWork)
            in WorkspaceCanvasWeightEdits.supported -> WorkspaceCanvasWeightEdits.apply(operation, document, model)
            in WorkspaceDeformPrimitiveEdits.supported -> WorkspaceDeformPrimitiveEdits.apply(operation, document, model)
            in WorkspaceCanvasDeformEdits.supported -> WorkspaceCanvasDeformEdits.apply(operation, document, model)
            in WorkspaceWarpEdits.supported -> WorkspaceWarpEdits.apply(document, model, request)
            in WorkspaceWarpControlEdits.supported -> WorkspaceWarpControlEdits.apply(operation, document, model)
            in WorkspaceDepthSplitEdits.supported -> WorkspaceDepthSplitEdits.apply(operation, document, model, rasterWork)
            in WorkspacePartitionEdits.supported -> WorkspacePartitionEdits.apply(operation, document, model, rasterWork)
            in WorkspaceGenerationUpdate.supported -> WorkspaceGenerationUpdate.apply(operation, document, model, rasterWork)
            in WorkspaceLayerEdits.supported -> WorkspaceLayerEdits.apply(document, model, operation)
            in WorkspaceAssetLayerEdits.supported -> WorkspaceAssetLayerEdits.apply(document, model, operation, assetResources, rasterWork::checkpoint)
            in WorkspaceSimulationEdits.supported -> WorkspaceSimulationEdits.apply(operation, document, model, simulationWork).document
            in WorkspaceShadowEdits.supported -> WorkspaceShadowEdits.apply(operation, document, model, rasterWork)
            in WorkspaceHitAreaEdits.supported -> WorkspaceHitAreaEdits.apply(operation, document, model)
            in WorkspaceRuntimeExtensionEdits.supported -> WorkspaceRuntimeExtensionEdits.apply(operation, document, model)
            in WorkspaceSidecarEdits.supported -> WorkspaceSidecarEdits.apply(operation, document, model)
            in WorkspaceObjectEdits.supported -> WorkspaceObjectEdits.apply(operation, document, model)
            "settings_update" -> settings(document, model, request.reqObject("changes"))
            "layer_mesh_update" -> mesh(document, model, request.text("layer_id"), request.optObject("changes"),
                request.optBool("reset"))
            "layer_classify" -> {
                require(listOf("type", "role", "side", "parameter", "switch_id", "part").any { it in request }) { "Provide at least one classification field" }
                val id = request.text("layer_id")
                val current = WorkspaceLayoutEdits.classification(document, model, id)
                classify(document, model, id, LayerClassificationOverride(
                    request.optString("type")?.uppercase()?.let(LayerType::valueOf) ?: current.type,
                    request.optString("role")?.uppercase()?.let(SemanticTag::valueOf) ?: current.tag,
                    request.optString("side")?.uppercase()?.let(Side::valueOf) ?: current.side,
                    request.optString("parameter") ?: current.parameter,
                    request.optInt("switch_id") ?: current.switchId,
                    // part: a role word, none for no role, auto to let the analysis guess again.
                    when (val part = request.optString("part")) {
                        null -> document.layerOverrides[id]?.role
                        "auto" -> null
                        "none" -> PartRole.PLAIN
                        else -> requireNotNull(PartRole.ofWord(part)) { "Unknown part: $part" }
                    }))
            }
            "parameter_create", "parameter_update", "parameter_delete" -> parameter(document, model,
                operation.operation.removePrefix("parameter_"), request)
            "rig_deform" -> journal(document, model, JsonArray(request.reqArray("changes").map {
                JsonObject(it.jsonObject + ("op" to JsonPrimitive("deform"))) }))
            "keyform_apply" -> journal(document, model, request.reqArray("changes"))
            "rig_edit_structure", "object_edit_appearance" -> {
                val edits = request.reqArray("edits")
                if (operation.operation == "rig_edit_structure") require(edits.none {
                    it.jsonObject.optString("kind") == "parameter" &&
                        it.jsonObject.optString("action") in setOf("create", "update", "delete")
                }) { "Use parameter operations for parameter definitions" }
                journal(document, model, buildJsonArray { add(buildJsonObject { put("op", "structure"); put("edits", edits) }) })
            }
            "vertex_group_update" -> {
                val command = if (request.optBool("delete")) buildJsonObject {
                    put("op", "vertex_group_delete"); put("target", request.text("target")); put("name", request.text("name"))
                } else {
                    require("rule" in request) { "rule is required unless delete=true" }
                    JsonObject(request - "delete" + ("op" to JsonPrimitive("vertex_group_rule")))
                }
                journal(document, model, JsonArray(listOf(command)))
            }
            "interior_put" -> document.copy(rigEdits=io.github.psd2live.core.interior.NativeInteriorAuthoring.put(model,document.rigEdits,request))
            "interior_delete" -> document.copy(rigEdits=io.github.psd2live.core.interior.InteriorLifecycle.delete(model, document.rigEdits, request.text("target")))
            "swing_put" -> SwingAuthoring.request(request).let { swing(document, model.rig.puppet, it.edit, it.estimatePhysics) }
            "swing_delete" -> removeSwing(document, model, request.text("id"), request.optBool("bake"))
            in WorkspacePhysicsEdits.batchable -> WorkspacePhysicsEdits.apply(operation, document, model, physicsWork)
            "path_put", "path_delete", "path_deform" -> {
                val command = when (operation.operation) {
                    "path_put" -> WorkspacePathEdits.createPutCommand(model.rig.puppet, request).second
                    "path_delete" -> WorkspacePathEdits.createDeleteCommand(request).second
                    else -> WorkspacePathEdits.createDeformCommand(request)
                }
                journal(document, model, JsonArray(listOf(command)))
            }
            else -> when {
                operation.operation.startsWith("canvas_") -> {
                    val command = WorkspaceCanvasCommands.create(model.rig.puppet, operation.operation.removePrefix("canvas_"), request)
                    // A mesh already as Delaunay as it can be is no change, not a refusal.
                    if (operation.operation == "canvas_topology" && request.optString("action") == "retriangulate" &&
                        !WorkspaceMeshTopology.changes(model.rig.puppet, command)) document
                    else journal(document, model, JsonArray(listOf(command)))
                }
                operation.operation.startsWith("source_paint_") -> paint(document, model,
                    JsonObject(request + ("mode" to JsonPrimitive(operation.operation.removePrefix("source_paint_")))), rasterWork)
                operation.operation.startsWith("skeleton_") -> skeleton(document, model,
                    JsonObject(request + ("mode" to JsonPrimitive(operation.operation.removePrefix("skeleton_")))))
                operation.operation == "motion_preset" -> WorkspaceSkeletonMotionEdits.preset(document, request)
                operation.operation.startsWith("motion_") -> motion(document, model,
                    JsonObject(request + ("mode" to JsonPrimitive(operation.operation.removePrefix("motion_")))), bakeSourceClipId)
                else -> throw IllegalArgumentException("Operation cannot edit a document draft: ${operation.operation}")
            }
        }
    }

    /** Document-only view of [WorkspaceSettingsIntent]; draft commands also apply its authored-pose releases. */
    fun settings(document: WorkspaceDocument, model: RigPreviewModel, changes: JsonObject): WorkspaceDocument {
        val intent = WorkspaceSettingsIntent.parse(document, model, changes)
        val decodedAtlasConfig = WorkspaceSettingsCodec.atlasPackConfig(intent.settings)
        val nextAtlasConfig = if (decodedAtlasConfig.cellSizePx == document.atlas.config.cellSizePx) decodedAtlasConfig
            else decodedAtlasConfig.copy(cellSizePx = document.atlas.config.cellSizePx)
        val nextAtlas = if (document.atlas.config == nextAtlasConfig) document.atlas
            else document.atlas.copy(config = nextAtlasConfig)
        return applyRecipeSettings(document.copy(settings = intent.settings, atlas = nextAtlas), changes)
    }

    /**
     * Re-materializes authoritative [SceneState] when rig-recipe generation settings (`rig`) change on a
     * non-modifier, non-external scene-backed document so recipe switches take effect and survive reopen.
     */
    fun applyRecipeSettings(document: WorkspaceDocument, changes: JsonObject): WorkspaceDocument {
        if (document.scene.meshes.isEmpty() ||
            document.rigEdits.modifierStack != null ||
            document.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL ||
            WorkspaceSettingsCodec.RIG !in changes
        ) return document
        val backed = if (document.source.layers.isNotEmpty() && document.source !is io.github.psd2live.document.asset.AssetBackedSourceArt) {
            document.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
        } else document
        val rebuilt = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreview(backed.source, backed.config())
        val nextScene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
            rig = rebuilt.authored.rig,
            source = backed.source,
            assets = backed.assets,
            atlas = rebuilt.atlas,
        ).copy(references = backed.scene.references)
        return backed.withScene(nextScene)
    }

    /**
     * [document] with layer [id] classified as [classification]. A generated layer keeps the classification the rig was
     * generated with until the next generation: the new one waits in [WorkspaceGeneration.pendingClassifications]. A
     * layer the generators have not read yet takes it at once.
     */
    fun classify(document: WorkspaceDocument, model: RigPreviewModel, id: String, classification: LayerClassificationOverride): WorkspaceDocument {
        require(classification.switchId >= 0) { "switch_id must be nonnegative" }
        val layer = model.analysis.layers.firstOrNull { it.source.id.raw == id } ?: throw IllegalArgumentException("Layer not found: $id")
        // A role the user names must be the layer's; one left to the analysis matches whatever it guessed.
        fun matches(current: LayerSemantic) = current.type == classification.type && current.tag == classification.tag &&
            current.side == classification.side && current.parameter == classification.parameter && current.switchId == classification.switchId &&
            when (val role = classification.role) { null -> document.layerOverrides[id]?.role == null; PartRole.PLAIN -> current.role == null; else -> current.role == role }
        val generation = document.layout.generation
        if (!generation.generated || id in WorkspaceLayoutPreview.pendingIds(document)) {
            return if (matches(layer.semantic) && id !in generation.pendingClassifications) document
                else document.copy(layerOverrides = document.layerOverrides + (id to classification))
        }
        val waiting = if (matches(layer.semantic)) generation.pendingClassifications - id else generation.pendingClassifications + (id to classification)
        return if (waiting == generation.pendingClassifications) document
            else document.copy(layout = document.layout.copy(generation = generation.copy(pendingClassifications = waiting)))
    }

    fun mesh(document: WorkspaceDocument, model: RigPreviewModel, id: String, changes: JsonObject?, reset: Boolean): WorkspaceDocument {
        require(reset || changes?.isNotEmpty() == true) { "Provide layer mesh changes or reset" }
        require(document.source.layers.any { it.id.raw == id }) { "Layer not found: $id" }
        if (reset) {
            if (id !in document.meshOverrides) return document
            return document.copy(meshOverrides = document.meshOverrides - id)
        }
        val change = requireNotNull(changes)
        val allowed = setOf("outerMargin", "edgeMode", "edgeWidth", "maxEdgeDistance", "interiorDensity", "fillAlgorithm", "suppressBoundaryDiagonals", "fillParameters", "wrap", "alphaCoverage", "alphaThreshold")
        require(change.keys.all { it in allowed }) { "Unknown layer mesh setting" }
        val base = document.meshOverrides[id] ?: document.config().defaultMeshSettings(model.analysis.layers.firstOrNull { it.source.id.raw == id }?.semantic?.tag)
        fun number(key: String, fallback: Float, range: ClosedFloatingPointRange<Float>) = change.optFloat(key)
            ?.also { require(it.isFinite() && it in range) { "$key is outside its UI range" } } ?: fallback
        val alphaThreshold = change.optInt("alphaThreshold")
            ?.also { require(it in 0..255) { "alphaThreshold is outside its UI range" } } ?: base.alphaThreshold
        val settings = MeshSettings(number("outerMargin", base.outerMargin, 0f..32f),
            change.optString("edgeMode")?.let(MeshEdgeMode::valueOf) ?: base.edgeMode,
            number("edgeWidth", base.edgeWidth, 0.5f..32f), number("maxEdgeDistance", base.maxEdgeDistance, 1.5f..128f),
            number("interiorDensity", base.interiorDensity, 6f..256f),
            change.optString("fillAlgorithm")?.let(MeshFillAlgorithm::valueOf) ?: base.fillAlgorithm,
            change.optBool("suppressBoundaryDiagonals", default = base.suppressBoundaryDiagonals),
            change.optObject("fillParameters")?.let { WorkspaceSettingsCodec.mergeFillParameters(base.fillParameters, it) } ?: base.fillParameters,
            number("wrap", base.wrap, io.github.psd2live.core.MeshWrap.range),
            change.optBoolOrNull("alphaCoverage") ?: base.alphaCoverage,
            alphaThreshold)
        if (settings == base) return document
        return document.copy(meshOverrides = document.meshOverrides + (id to settings))
    }

    fun parameter(document: WorkspaceDocument, model: RigPreviewModel, mode: String, request: JsonObject): WorkspaceDocument {
        val id = request.text("parameter_id").trim()
        val current = model.rig.puppet.parameters.firstOrNull { it.id.raw == id }
        if (mode == "delete") {
            io.github.psd2live.core.RigRefusal.found(current != null, "parameter:$id") { "Parameter not found: $id" }
            // A generator's own parameter goes with the generator; once the user has taken it in, it is theirs to delete.
            if (id in GeneratedParameterAdoption.generated(model.rig.puppet, model.authored.rig.puppet))
                throw io.github.psd2live.core.RigRefusal(io.github.psd2live.core.RigRefusal.Code.OWNED_BY_GENERATOR, "$id belongs to a swing or simulation; remove that instead", "parameter:$id")
            if (isDirectSceneDocument(document) && document.scene.parameter(id) != null) {
                val res = io.github.psd2live.application.scene.SceneDeleteMutation.delete(
                    document,
                    document.scene,
                    listOf(io.github.psd2live.application.scene.SceneDeleteTarget.Parameter(id)),
                )
                return res.document.withScene(res.scene)
                    .withMotionClips { MotionClips.withoutParameter(it, id) }
                    .let { it.copy(rigEdits = ModelSidecars.withoutParameter(it.rigEdits, id)) }
            }
            return appendParameterCommand(document, model, mode, id).withMotionClips { MotionClips.withoutParameter(it, id) }
                .let { it.copy(rigEdits = ModelSidecars.withoutParameter(it.rigEdits, id)) }
        }
        if (mode == "create") {
            require(Regex("[A-Za-z][A-Za-z0-9_]{0,63}").matches(id)) { "New parameter ID must be 1-64 ASCII letters, digits, or underscores and start with a letter" }
            io.github.psd2live.core.RigRefusal.free(current == null, "parameter:$id") { "Parameter already exists: $id" }
        } else {
            require(mode == "update") { "Unknown parameter edit: $mode" }
            io.github.psd2live.core.RigRefusal.found(current != null, "parameter:$id") { "Parameter not found: $id" }
            require(listOf("name", "min", "max", "default", "kind", "repeat").any { it in request }) { "parameter_update requires at least one editable field" }
        }
        val kind = request.optString("kind")?.let { raw ->
            runCatching { ParameterKind.valueOf(raw.trim().uppercase()) }.getOrElse { throw IllegalArgumentException("Parameter kind must be normal or blend_shape") }
        } ?: current?.kind ?: ParameterKind.NORMAL
        val edit = RigParameterEdit(id, request.optString("name")?.trim() ?: requireNotNull(current).name,
            request.optFloat("min") ?: current?.min ?: if (kind == ParameterKind.BLEND_SHAPE) 0f else -1f,
            request.optFloat("max") ?: current?.max ?: 1f,
            request.optFloat("default") ?: current?.default ?: 0f, kind,
            request.optBool("repeat", default = current?.repeat ?: false),
            created = mode == "create")
        if (edit.repeat && id in io.github.psd2live.core.RigIrCompiler.effectParameterIds(model)) {
            throw IllegalArgumentException("Repeat cannot be enabled on EyeBlink or LipSync parameter $id")
        }
        if (edit.kind == ParameterKind.BLEND_SHAPE) {
            require(0f in edit.min..edit.max) { "Blend shape parameter $id range must include 0 (neutral base)" }
        }
        if (mode == "update" && current != null && current.min == edit.min &&
            current.max == edit.max && current.default == edit.default && current.kind == edit.kind && current.repeat == edit.repeat) {
            if (current.name == edit.name) return document
            if (document.rigEdits.modifierStack != null) return journal(document, model, buildJsonArray {
                addJsonObject {
                    put("op", "structure")
                    putJsonArray("edits") { addJsonObject {
                        put("action", "rename"); put("kind", "parameter"); put("id", id); put("name", edit.name)
                    } }
                }
            })
        }
        if (mode == "update" && current != null && document.rigEdits.modifierStack != null &&
            model.authored.rig.puppet.parameters.none { it.id.raw == id }) {
            require(edit.kind == current.kind && edit.repeat == current.repeat) {
                "A generated parameter keeps its kind and repeat mode"
            }
            return journal(document, model, buildJsonArray {
                addJsonObject {
                    put("op", "structure")
                    putJsonArray("edits") { addJsonObject {
                        put("action", "update"); put("kind", "parameter"); put("id", id); put("name", edit.name)
                        put("min", edit.min); put("max", edit.max); put("default", edit.default)
                    } }
                }
            })
        }
        return appendParameterCommand(document, model, mode, id, edit).withMotionClips { MotionClips.withParameterRange(it, id, edit.min, edit.max, edit.repeat) }
            .let { it.copy(rigEdits = ModelSidecars.withParameterRange(it.rigEdits, id, edit.min, edit.max)) }
    }

    /**
     * Motions keep playing within the axes they drive: a narrowed or deleted axis takes their keys with it, and the
     * expression entries on it likewise ([ModelSidecars]).
     */
    private fun WorkspaceDocument.withMotionClips(change: (List<MotionClip>) -> List<MotionClip>): WorkspaceDocument {
        val clips = change(rigEdits.motionClips)
        return if (clips == rigEdits.motionClips) this else copy(rigEdits = rigEdits.copy(motionClips = clips))
    }

    /**
     * Definitions must replay in authoring order: deleting an axis happens after its authored forms. A generated
     * parameter it changes is taken into the document first ([GeneratedParameterAdoption]).
     */
    private fun appendParameterCommand(document: WorkspaceDocument, model: RigPreviewModel, action: String, id: String,
                                       edit: RigParameterEdit? = null): WorkspaceDocument {
        val command = buildJsonObject {
            put("op", "structure")
            putJsonArray("edits") { add(buildJsonObject {
                put("action", action); put("kind", "parameter"); put("id", id)
                edit?.let {
                    put("name", it.name); put("min", it.min); put("max", it.max); put("default", it.default)
                    put("parameter_kind", it.kind.name); put("repeat", it.repeat)
                }
            }) }
        }
        return journal(document, model, JsonArray(listOf(command)))
    }

    private fun isDirectSceneDocument(document: WorkspaceDocument): Boolean {
        if (document.scene.meshes.isEmpty()) return false
        val stack = document.rigEdits.modifierStack
        val activeInstances = (stack?.get("instances") as? JsonArray)?.isNotEmpty() == true
        return !activeInstances
    }

    /**
     * Direct Immediate-Mode scene mutation path for SSOT documents: mutates [WorkspaceDocument.scene] directly
     * via [io.github.psd2live.core.scene.SceneMutations] / [io.github.psd2live.application.scene.SceneDeleteMutation].
     */
    private fun applyDirectSceneEdits(document: WorkspaceDocument, model: RigPreviewModel, edits: JsonArray): WorkspaceDocument {
        var curDoc = document
        var curScene = document.scene
        val clean = GeometryEditStages.clean(edits)
        val remaining = ArrayList<JsonObject>()
        for (raw in clean) {
            val cmd = raw.jsonObject
            val op = cmd.optString("op")
            if (op == "structure") {
                val structEdits = cmd.optArray("edits")?.map { it.jsonObject }.orEmpty()
                val nonDelete = ArrayList<JsonObject>()
                for (se in structEdits) {
                    if (se.optString("action") == "delete") {
                        val kind = se.optString("kind")
                        val id = se.optString("id") ?: continue
                        val modeStr = se.optString("mode")?.lowercase()
                        val target = when (kind) {
                            "warp", "rotation" -> io.github.psd2live.application.scene.SceneDeleteTarget.Deformer(
                                id,
                                if (modeStr == "delete_subtree") io.github.psd2live.application.scene.DeformerDeleteMode.DELETE_SUBTREE
                                else io.github.psd2live.application.scene.DeformerDeleteMode.REPARENT_CHILDREN,
                            )
                            "part" -> io.github.psd2live.application.scene.SceneDeleteTarget.Part(
                                id,
                                if (modeStr == "delete_subtree") io.github.psd2live.application.scene.PartDeleteMode.DELETE_SUBTREE
                                else io.github.psd2live.application.scene.PartDeleteMode.UNGROUP_KEEP_CHILDREN,
                            )
                            "parameter" -> if (curScene.parameter(id) != null) {
                                io.github.psd2live.application.scene.SceneDeleteTarget.Parameter(id)
                            } else null
                            else -> null
                        }
                        if (target != null) {
                            val deleted = io.github.psd2live.application.scene.SceneDeleteMutation.delete(curDoc, curScene, listOf(target))
                            curDoc = when (kind) {
                                "warp", "rotation" -> deleted.document.copy(rigEdits = SwingAuthoring.withoutTargets(deleted.document.rigEdits, setOf(id)))
                                "parameter" -> deleted.document
                                    .withMotionClips { MotionClips.withoutParameter(it, id) }
                                    .let { it.copy(rigEdits = ModelSidecars.withoutParameter(it.rigEdits, id)) }
                                else -> deleted.document
                            }
                            curScene = deleted.scene
                            continue
                        }
                    }
                    nonDelete += se
                }
                if (nonDelete.isNotEmpty()) {
                    remaining += buildJsonObject { put("op", "structure"); put("edits", JsonArray(nonDelete)) }
                }
                continue
            }
            if (op == "canvas_geometry" && remaining.isEmpty()) {
                val kind = cmd.optString("kind")
                val id = cmd.optString("id")
                val key = cmd.optObject("key")
                val isRest = key == null || key.isEmpty()
                val pose = cmd.optObject("pose")
                val hasPose = pose != null && pose.isNotEmpty()
                val preserveChildren = cmd["preserve_children"]?.jsonPrimitive?.booleanOrNull == true
                val preserveImage = cmd["preserve_image"]?.jsonPrimitive?.booleanOrNull
                val keepScale = cmd["keep_scale"]?.jsonPrimitive?.booleanOrNull == true
                val pts = cmd.optArray("points")?.map { it.jsonPrimitive.float }?.toFloatArray()
                if (isRest && !hasPose && !preserveChildren && id != null && pts != null) {
                    when (kind) {
                        "mesh" -> {
                            val meshNode = curScene.mesh(id)
                            if (meshNode != null &&
                                pts.size == meshNode.restPositions.size &&
                                !io.github.psd2live.core.scene.SceneMutations.hasMeshDeformsAtRest(curScene, id)
                            ) {
                                curScene = io.github.psd2live.core.scene.SceneMutations.editMeshVertices(
                                    scene = curScene,
                                    meshId = id,
                                    nextRestPositions = pts,
                                    preserveImage = preserveImage ?: true,
                                )
                                continue
                            }
                        }
                        "warp" -> {
                            val warpNode = curScene.deformer(id) as? io.github.psd2live.document.scene.WarpDeformerNode
                            if (warpNode != null &&
                                pts.size == warpNode.controlPoints.size &&
                                preserveImage != true &&
                                !io.github.psd2live.core.scene.SceneMutations.hasWarpBlendShapes(curScene, id) &&
                                io.github.psd2live.core.scene.SceneMutations.warpRestMatchesControlPoints(curScene, id, warpNode)
                            ) {
                                curScene = io.github.psd2live.core.scene.SceneMutations.editWarpControlPoints(curScene, id, pts)
                                continue
                            }
                        }
                        "rotation" -> {
                            if (curScene.deformer(id) is io.github.psd2live.document.scene.RotationDeformerNode &&
                                pts.size == 4 &&
                                !io.github.psd2live.core.scene.SceneMutations.hasBoundRotationKeyforms(curScene, id) &&
                                !io.github.psd2live.core.scene.SceneMutations.hasRotationBlendShapes(curScene, id)
                            ) {
                                curScene = io.github.psd2live.core.scene.SceneMutations.editRotationHandle(
                                    scene = curScene,
                                    deformerId = id,
                                    points = pts,
                                    keepScale = keepScale,
                                )
                                continue
                            }
                        }
                    }
                }
            }
            remaining += cmd
        }
        if (remaining.isNotEmpty()) {
            if (curDoc.source !is io.github.psd2live.document.asset.AssetBackedSourceArt && curDoc.source.layers.isNotEmpty()) {
                curDoc = curDoc.withIngestedAssets()
            }
            val sourceRig = model.authored.rig
            val refPuppet = sourceRig.puppet
            val usedAtlas = model.modifierAuthorAtlas ?: model.atlas
            val basePuppet = if (curScene.meshes.isNotEmpty()) {
                val raw = io.github.psd2live.core.scene.SceneStateMapper.toPuppetModel(curScene, curDoc.atlas.plan)
                val refTiles = refPuppet.atlas
                val refSources = refPuppet.sources
                val tileByDrawable = refPuppet.drawables.associate { it.id.raw to it.atlasTileId }
                val uvsByDrawable = if (curDoc.atlas.plan == null) {
                    refPuppet.drawables.mapNotNull { d -> d.mesh?.let { m -> d.id.raw to m.uvs } }.toMap()
                } else emptyMap()
                val tileIds = refTiles.tileById.keys
                val meshById = curScene.meshes.associateBy { it.id }
                raw.copy(
                    drawables = raw.drawables.map { d ->
                        val sceneMesh = meshById[d.id.raw]
                        val tid = d.atlasTileId
                            ?: tileByDrawable[d.id.raw]
                            ?: sceneMesh?.layerId?.let { lid -> PuppetSourceAtlas.tileIdFor(lid) }?.takeIf { it in tileIds }
                        val projectedUvs = if (curDoc.atlas.plan == null && sceneMesh != null) {
                            val placement = sceneMesh.layerId?.let(usedAtlas.placementByLayerId::get)
                            val page = placement?.let { usedAtlas.pages.getOrNull(it.page) }
                            if (placement != null && !placement.collapsed && page != null && page.width > 0 && page.height > 0) {
                                io.github.psd2live.core.scene.SceneStateMapper.projectAssetUvsToAtlas(
                                    sceneMesh.assetUvs,
                                    placement,
                                    page.width,
                                    page.height,
                                )
                            } else uvsByDrawable[d.id.raw]
                        } else null
                        val fixedMesh = if (projectedUvs != null && d.mesh != null && d.mesh.uvs.size == projectedUvs.size) {
                            io.github.psd2live.rig.model.DrawableMesh(d.mesh.positions, projectedUvs.copyOf(), d.mesh.indices, d.mesh.meshing)
                        } else d.mesh
                        d.copy(
                            atlasTileId = tid ?: d.atlasTileId,
                            mesh = fixedMesh,
                        )
                    },
                    atlas = if (raw.atlas.tiles.isEmpty()) refTiles else raw.atlas,
                    sources = raw.sources.ifEmpty { refSources },
                )
            } else {
                refPuppet
            }
            val deletedDeformers = SwingAuthoring.deletedDeformers(remaining)
            if (deletedDeformers.isNotEmpty()) {
                curDoc = curDoc.copy(rigEdits = SwingAuthoring.withoutTargets(curDoc.rigEdits, deletedDeformers))
            }
            val (updatedPuppet, _) = io.github.psd2live.core.scene.SceneCommandApplier.compile(basePuppet, JsonArray(remaining))
            val meshRenames = RigIdConversion.renames(remaining).of("mesh")
            val reverseMeshRenames = meshRenames.entries.associate { (from, to) -> to to from }
            val remappedLayers = if (meshRenames.isEmpty()) sourceRig.layerIdByDrawableId
            else sourceRig.layerIdByDrawableId.entries.associate { (k, v) -> (meshRenames[k] ?: k) to v }
            val remappedPages = if (meshRenames.isEmpty()) sourceRig.pageByDrawableId
            else sourceRig.pageByDrawableId.entries.associate { (k, v) -> (meshRenames[k] ?: k) to v }
            val remappedBounds = if (meshRenames.isEmpty()) sourceRig.sourceBoundsByDrawableId
            else sourceRig.sourceBoundsByDrawableId.entries.associate { (k, v) -> (meshRenames[k] ?: k) to v }
            val rebuiltRig = sourceRig.copy(
                puppet = updatedPuppet,
                layerIdByDrawableId = remappedLayers,
                pageByDrawableId = remappedPages,
                sourceBoundsByDrawableId = remappedBounds,
            )
            val mapped = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
                rig = rebuiltRig,
                source = curDoc.source,
                assets = curDoc.assets,
                atlas = model.modifierAuthorAtlas ?: model.atlas,
                plan = curDoc.atlas.plan,
            )
            // Preserve existing assetId, layerId, and assetUvs on every mesh whose vertex count did not change;
            // on topology changes for collapsed/external/non-layer meshes, interpolate om.assetUvs via barycentric binding.
            val oldMeshes = curScene.meshes.associateBy { it.id }
            val oldDeformers = curScene.deformers.associateBy { it.id }
            val baseDrawablesById = basePuppet.drawables.associateBy { it.id.raw }
            val updatedDrawablesById = updatedPuppet.drawables.associateBy { it.id.raw }
            val baseDeformersById = basePuppet.deformers.associateBy { it.id.raw }
            val updatedDeformersById = updatedPuppet.deformers.associateBy { it.id.raw }
            val sourceLayerIds = curDoc.source.layers.mapTo(HashSet()) { it.id.raw }
            val preservedDeformers = mapped.deformers.map { nd ->
                val od = oldDeformers[nd.id]
                if (od != null && baseDeformersById[nd.id] === updatedDeformersById[nd.id] && od == nd) od else nd
            }
            val preservedMeshes = mapped.meshes.map { nm ->
                val om = oldMeshes[nm.id] ?: reverseMeshRenames[nm.id]?.let(oldMeshes::get)
                if (om != null && om.id == nm.id && baseDrawablesById[nm.id] === updatedDrawablesById[nm.id] &&
                    om.vertexCount == nm.vertexCount &&
                    om.parentDeformerId == nm.parentDeformerId &&
                    om.partId == nm.partId &&
                    om.drawOrder == nm.drawOrder &&
                    om.opacity == nm.opacity &&
                    om.visible == nm.visible &&
                    om.locked == nm.locked &&
                    om.name == nm.name &&
                    om.maskedBy == nm.maskedBy &&
                    om.invertMask == nm.invertMask &&
                    om.blendMode == nm.blendMode &&
                    om.userData == nm.userData
                ) {
                    om
                } else if (om != null && om.vertexCount == nm.vertexCount) {
                    val baseMesh = (baseDrawablesById[nm.id] ?: reverseMeshRenames[nm.id]?.let(baseDrawablesById::get))?.mesh
                    val updMesh = updatedDrawablesById[nm.id]?.mesh
                    val uvsChanged = baseMesh != null && updMesh != null && !baseMesh.uvs.contentEquals(updMesh.uvs)
                    val nextAssetUvs = if (!uvsChanged) {
                        om.assetUvs
                    } else {
                        val islandPlacement = curDoc.atlas.plan?.placementForMesh(nm.id)
                            ?: reverseMeshRenames[nm.id]?.let { curDoc.atlas.plan?.placementForMesh(it) }
                        val usedNormalIsland = islandPlacement != null &&
                            islandPlacement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.NORMAL
                        val usedNormalLayer = islandPlacement == null &&
                            om.layerId != null &&
                            usedAtlas.placementByLayerId[om.layerId]?.collapsed == false
                        when {
                            baseMesh.uvs.contentEquals(om.assetUvs) -> updMesh.uvs.copyOf()
                            usedNormalIsland || usedNormalLayer -> nm.assetUvs
                            else -> {
                                val inv = RigGeometryTools.uvAffine(baseMesh.uvs, om.assetUvs)
                                if (inv != null) {
                                    FloatArray(updMesh.uvs.size).also { out ->
                                        var i = 0
                                        while (i + 1 < updMesh.uvs.size) {
                                            val u = updMesh.uvs[i]
                                            val v = updMesh.uvs[i + 1]
                                            out[i] = inv[0] * u + inv[1] * v + inv[4]
                                            out[i + 1] = inv[2] * u + inv[3] * v + inv[5]
                                            i += 2
                                        }
                                    }
                                } else nm.assetUvs
                            }
                        }
                    }
                    val candidate = nm.copy(assetId = om.assetId, layerId = om.layerId, assetUvs = nextAssetUvs)
                    if (candidate == om) om else candidate
                } else if (om != null) {
                    val islandPlacement = curDoc.atlas.plan?.placementForMesh(nm.id)
                    val isCollapsed = islandPlacement != null &&
                        islandPlacement.kind != io.github.psd2live.document.atlas.AtlasIslandKind.NORMAL
                    val missingSourceLayer = om.layerId == null || om.layerId !in sourceLayerIds
                    val reprojectedUvs = if ((isCollapsed || islandPlacement == null || missingSourceLayer) &&
                        om.vertexCount >= 3 && om.indices.size >= 3
                    ) {
                        val sources = io.github.psd2live.core.scene.SceneMutations.bindVertexSources(
                            om.restPositions,
                            om.indices,
                            nm.restPositions,
                        )
                        FloatArray(nm.restPositions.size).also { out ->
                            for (v in 0 until nm.vertexCount) {
                                when (val s = sources[v]) {
                                    is io.github.psd2live.rig.edit.VertexSource.FromOld -> {
                                        out[v * 2] = om.assetUvs[s.oldIndex * 2]
                                        out[v * 2 + 1] = om.assetUvs[s.oldIndex * 2 + 1]
                                    }
                                    is io.github.psd2live.rig.edit.VertexSource.BarycentricOf -> {
                                        out[v * 2] = om.assetUvs[s.oldA * 2] * s.wa + om.assetUvs[s.oldB * 2] * s.wb + om.assetUvs[s.oldC * 2] * s.wc
                                        out[v * 2 + 1] = om.assetUvs[s.oldA * 2 + 1] * s.wa + om.assetUvs[s.oldB * 2 + 1] * s.wb + om.assetUvs[s.oldC * 2 + 1] * s.wc
                                    }
                                    is io.github.psd2live.rig.edit.VertexSource.LerpOf -> {
                                        out[v * 2] = om.assetUvs[s.oldA * 2] * (1f - s.t) + om.assetUvs[s.oldB * 2] * s.t
                                        out[v * 2 + 1] = om.assetUvs[s.oldA * 2 + 1] * (1f - s.t) + om.assetUvs[s.oldB * 2 + 1] * s.t
                                    }
                                    is io.github.psd2live.rig.edit.VertexSource.AverageOf -> {
                                        val inv = 1f / s.oldIndices.size.coerceAtLeast(1)
                                        var u = 0f; var vv = 0f
                                        for (idx in s.oldIndices) { u += om.assetUvs[idx * 2]; vv += om.assetUvs[idx * 2 + 1] }
                                        out[v * 2] = u * inv; out[v * 2 + 1] = vv * inv
                                    }
                                    is io.github.psd2live.rig.edit.VertexSource.WeightedOf -> {
                                        var u = 0f; var vv = 0f
                                        for (k in s.indices.indices) {
                                            val idx = s.indices[k]; val w = s.weights[k]
                                            u += om.assetUvs[idx * 2] * w; vv += om.assetUvs[idx * 2 + 1] * w
                                        }
                                        out[v * 2] = u; out[v * 2 + 1] = vv
                                    }
                                }
                            }
                        }
                    } else nm.assetUvs
                    nm.copy(assetId = om.assetId, layerId = om.layerId, assetUvs = reprojectedUvs)
                } else nm
            }
            curScene = mapped.copy(
                deformers = preservedDeformers,
                meshes = preservedMeshes,
                layers = curScene.layers.ifEmpty { mapped.layers },
                references = curScene.references,
                hitAreas = curScene.hitAreas,
                motions = curScene.motions,
                physics = curScene.physics,
            )
        }
        val transitionAtlas = if (document.scene.meshes.isEmpty() && curScene.meshes.isNotEmpty() && curDoc.rigEdits.modifierStack != null) {
            WorkspaceModifierConversion.preserveAtlasState(
                curDoc,
                model.copy(atlas = model.modifierAuthorAtlas ?: model.atlas),
                curScene,
                curDoc.assets,
            )
        } else curDoc.atlas
        return curDoc.copy(atlas = transitionAtlas).withScene(curScene)
    }

    fun journal(document: WorkspaceDocument, model: RigPreviewModel, edits: JsonArray): WorkspaceDocument {
        refuseCopies(model, edits)
        val stage = GeometryEditStages.stage(edits)
        val clean = GeometryEditStages.clean(edits)
        val overlay = document.rigEdits
        if (isDirectSceneDocument(document) || overlay.modifierStack == null) {
            if (overlay.modifierStack == null && (overlay.swingEdits.isNotEmpty() || overlay.simEdits.isNotEmpty() || overlay.interiorEffects.isNotEmpty())) {
                val graph = DocumentGenerators.graph(overlay)
                val captured = GeneratedOverrides.capture(model.rig.puppet, overlay, clean, graph = graph)
                val (_, compiled) = io.github.psd2live.core.scene.SceneCommandApplier.compile(model.rig.puppet, captured)
                val journalOnly = GeneratedOverrides.journalOnly(model.rig.puppet, model.authored.rig.puppet, compiled)
                val owned = GeneratedOverrides.ownedWrites(
                    model.rig.puppet,
                    overlay,
                    journalOnly,
                    authored = model.authored.rig.puppet,
                    graph = graph,
                )
                val ownedList = owned.map { it.jsonObject }
                val overrides = ownedList.filter(GeneratedOverrides::isOverride)
                if (overrides.isNotEmpty()) {
                    val ordinary = ownedList.filterNot(GeneratedOverrides::isOverride)
                    var next = document.copy(rigEdits = overlay.copy(generatorOverrides = overlay.generatorOverrides + overrides))
                    next = if (ordinary.isNotEmpty()) {
                        applyDirectSceneEdits(next, model, JsonArray(ordinary))
                    } else if (next.scene.meshes.isEmpty()) {
                        val backed = if (next.source.layers.isNotEmpty() && next.source !is io.github.psd2live.document.asset.AssetBackedSourceArt) {
                            next.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
                        } else next
                        val initialScene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
                            rig = model.authored.rig,
                            source = backed.source,
                            assets = backed.assets,
                            atlas = model.atlas,
                        ).copy(references = backed.scene.references)
                        backed.withScene(initialScene)
                    } else next
                    return rebakeInteriors(next, model, clean.map { it.jsonObject })
                }
            }
            val direct = applyDirectSceneEdits(document, model, clean)
            return rebakeInteriors(direct, model, clean.map { it.jsonObject })
        }
        WorkspaceMeshPointEdits.record(document, model, edits)?.let { return it }
        val selected = GeometryEditStages.resolve(model, stage)
        val explicit = stage != "auto" && !(stage == "final" && model.modifierEvaluation == null)
        if (explicit) GeometryEditStages.validateExplicit(selected.puppet, clean)
        val recordedCommands = if (explicit && selected.generator == null) {
            io.github.psd2live.core.scene.SceneCommandApplier.compile(selected.puppet, clean).second
        } else {
            val graph = DocumentGenerators.graph(overlay, modifierReport = selected.report)
            val captured = GeneratedOverrides.capture(selected.puppet, overlay, clean, graph = graph, generatorOverride = selected.generator)
            val (_, compiled) = io.github.psd2live.core.scene.SceneCommandApplier.compile(selected.puppet, captured)
            val journalOnly = GeneratedOverrides.journalOnly(selected.puppet, model.authored.rig.puppet, compiled)
            GeneratedOverrides.ownedWrites(
                selected.puppet,
                overlay,
                journalOnly,
                authored = model.authored.rig.puppet,
                graph = graph,
                generatorOverride = selected.generator,
            )
        }
        val (updatedStack, ordinary) = routeModifierCommands(
            stack = RigModifierStack.fromJson(overlay.modifierStack),
            document = document,
            model = model,
            stage = stage,
            report = selected.report,
            recordedCommands = recordedCommands,
        )
        var next = document.copy(rigEdits = SwingAuthoring.withoutTargets(overlay.copy(modifierStack = updatedStack.toJson()), SwingAuthoring.deletedDeformers(ordinary)))
        if (ordinary.isNotEmpty()) {
            next = applyDirectSceneEdits(next, model, JsonArray(ordinary))
        }
        return rebakeInteriors(next, model, ordinary)
    }

    private fun modifierTargetFor(kind: String, id: String): ModifierTarget? = when (kind) {
        "mesh", "art_mesh", "ART_MESH" -> ModifierTarget("mesh", id)
        "warp", "rotation", "warp_deformer", "rotation_deformer", "deformer" -> ModifierTarget("deformer", id)
        "part", "PART" -> ModifierTarget("part", id)
        else -> null
    }

    private fun terminalTargetOf(command: JsonObject): ModifierTarget? {
        overrideTargetOf(command)?.let { (k, i) -> modifierTargetFor(k, i)?.let { return it } }
        val targetStr = command.optString("target")
        if (!targetStr.isNullOrBlank()) {
            val raw = targetStr.substringBefore(':', "")
            val id = targetStr.substringAfter(':', "")
            if (id.isNotBlank()) {
                modifierTargetFor(raw, id)?.let { return it }
            }
        }
        val destStr = command.optString("destination")
        if (!destStr.isNullOrBlank()) {
            val raw = destStr.substringBefore(':', "")
            val id = destStr.substringAfter(':', "")
            if (id.isNotBlank()) {
                modifierTargetFor(raw, id)?.let { return it }
            }
        }
        val meshId = command.optString("mesh_id")
        if (!meshId.isNullOrBlank()) return ModifierTarget("mesh", meshId)
        val kind = command.optString("kind")
        val id = command.optString("id")
        if (!kind.isNullOrBlank() && !id.isNullOrBlank()) {
            modifierTargetFor(kind, id)?.let { return it }
        }
        return null
    }

    private fun overrideTargetOf(command: JsonObject): Pair<String, String>? {
        if (GeneratedOverrides.isOverride(command)) {
            val t = command.optString("target") ?: return null
            val k = t.substringBefore(':', "")
            val i = t.substringAfter(':', "")
            return if (k.isNotEmpty() && i.isNotEmpty()) k to i else null
        }
        return when (command.optString("op")) {
            "canvas_geometry" -> {
                val raw = command.optString("kind") ?: return null
                val id = command.optString("id") ?: return null
                val norm = if (raw in setOf("warp", "rotation")) raw else "mesh"
                norm to id
            }
            io.github.psd2live.core.scene.SceneBezierEdits.OP -> command.optString("id")?.let { "warp" to it }
            "set" -> if ("geometry" !in command) null else {
                val t = command.optString("target") ?: return null
                val raw = t.substringBefore(':', "")
                val id = t.substringAfter(':', "")
                val norm = when (raw) {
                    "warp", "warp_deformer" -> "warp"
                    "rotation", "rotation_deformer" -> "rotation"
                    "mesh", "art_mesh" -> "mesh"
                    else -> return null
                }
                if (id.isEmpty()) null else norm to id
            }
            else -> null
        }
    }

    /**
     * Route compiled authoring commands onto their matching modifier stage or a terminal
     * [ModifierAuthorEdits] stage, keeping un-modified ordinary commands in the base journal.
     */
    private fun routeModifierCommands(
        stack: RigModifierStack,
        document: WorkspaceDocument,
        model: RigPreviewModel,
        stage: String,
        report: JsonObject?,
        recordedCommands: List<JsonObject>,
    ): Pair<RigModifierStack, List<JsonObject>> {
        var currentStack = stack
        val evaluation = if (stage == "auto") model.modifierEvaluation else null
        val finalIr = evaluation?.outputs?.lastOrNull()
        val finalPuppet = model.rig.puppet
        val stagePuppets = HashMap<Int, io.github.psd2live.rig.model.PuppetModel>()
        fun puppetAt(index: Int) = stagePuppets.getOrPut(index) {
            io.github.psd2live.rig.model.RigIrMapper.fromIr(requireNotNull(evaluation).outputs[index])
        }
        val autoGraph = if (stage == "auto") DocumentGenerators.graph(
            document.rigEdits, modifierReport = report,
        ) else null
        val ordinary = ArrayList<JsonObject>()
        val terminalCommands = ArrayList<JsonObject>()
        val terminalTargets = ArrayList<ModifierTarget>()
        val afterStageId = if (stage.startsWith("after:")) stage.removePrefix("after:") else null
        val explicitModifierStageId = if (stage.startsWith("modifier:")) stage.removePrefix("modifier:") else null
        val afterStageCommands = ArrayList<JsonObject>()
        val afterStageTargets = ArrayList<ModifierTarget>()
        val currentInstanceIds = currentStack.instances.mapTo(HashSet()) { it.id }

        fun findMatchingDownstreamStage(afterIndex: Int, command: JsonObject): String? {
            val eval = evaluation ?: return null
            val endIr = finalIr ?: return null
            val matchIndex = (afterIndex + 1..eval.entries.lastIndex).firstOrNull { j ->
                val cand = eval.entries[j]
                cand.status == io.github.psd2live.core.modifier.ModifierStatus.ACTIVE &&
                    cand.instance.id in currentInstanceIds &&
                    cand.instance.type !in setOf("physics", "motion") &&
                    GeneratedOverrides.stageMatchesOverride(puppetAt(j), eval.outputs[j], finalPuppet, endIr, command)
            } ?: return null
            return eval.entries[matchIndex].instance.id
        }

        for (command in recordedCommands) {
            val owner = command.optString("generator")
            // Explicit "modifier:<id>" attaches the compiled command directly as an override on <id>.
            if (explicitModifierStageId != null && explicitModifierStageId in currentInstanceIds) {
                val tagged = if (owner == stage) command else JsonObject(command + ("generator" to JsonPrimitive(stage)))
                currentStack = currentStack.withOverrides(
                    explicitModifierStageId,
                    currentStack.overrides[explicitModifierStageId].orEmpty() + tagged,
                )
                continue
            }
            // Explicit "after:<id>" routes into an explicit reorderable manual stage right after <id>,
            // keeping procedural modifiers free of hidden overrides.
            if (afterStageId != null && afterStageId in currentInstanceIds) {
                terminalTargetOf(command)?.let(afterStageTargets::add)
                afterStageCommands += command
                continue
            }
            // Explicit "final" stage always writes into the visible terminal manual-adjustment stage
            // when active modifiers exist, rather than attaching overrides to an unrelated trailing modifier.
            if (stage == "final" && currentStack.instances.any { it.enabled }) {
                terminalTargetOf(command)?.let(terminalTargets::add)
                terminalCommands += command
                continue
            }
            if (owner?.startsWith("modifier:") == true &&
                (GeneratedOverrides.isOverride(command) || command.optString("op") in setOf("structure", "parameter_keys", "delete"))) {
                val instance = owner.removePrefix("modifier:")
                if (evaluation != null && finalIr != null && GeneratedOverrides.isOverride(command)) {
                    val idx = evaluation.stack.instances.indexOfFirst { it.id == instance }
                    if (idx >= 0 && !GeneratedOverrides.stageMatchesOverride(puppetAt(idx), evaluation.outputs[idx], finalPuppet, finalIr, command)) {
                        val nextOwner = findMatchingDownstreamStage(idx, command)
                        if (nextOwner != null) {
                            val moved = JsonObject(command + ("generator" to JsonPrimitive("modifier:$nextOwner")))
                            currentStack = currentStack.withOverrides(nextOwner, currentStack.overrides[nextOwner].orEmpty() + moved)
                        } else {
                            overrideTargetOf(command)?.let { (k, i) -> modifierTargetFor(k, i)?.let(terminalTargets::add) }
                            terminalCommands += command
                        }
                        continue
                    }
                }
                currentStack = currentStack.withOverrides(instance, currentStack.overrides[instance].orEmpty() + command)
            } else {
                val gt = if (autoGraph != null) overrideTargetOf(command) else null
                val touched = gt != null && (
                    DocumentGenerators.owner(autoGraph!!, "object:${gt.first}:${gt.second}")?.id?.startsWith("modifier:") == true ||
                        DocumentGenerators.owner(autoGraph, DocumentGenerators.modifiedGeometry(gt.first, gt.second))?.id?.startsWith("modifier:") == true
                    )
                if (touched) {
                    val (kind, id) = requireNotNull(gt)
                    modifierTargetFor(kind, id)?.let(terminalTargets::add)
                    terminalCommands += command
                } else {
                    ordinary += command
                }
            }
        }
        if (afterStageId != null && afterStageCommands.isNotEmpty()) {
            val effectiveTargets = afterStageTargets.distinct().ifEmpty {
                currentStack.instances.firstOrNull { it.id == afterStageId }?.targets.orEmpty().ifEmpty {
                    listOfNotNull(
                        finalPuppet.drawables.firstOrNull { it.mesh != null }?.let { ModifierTarget("mesh", it.id.raw) }
                            ?: finalPuppet.deformers.firstOrNull()?.let { ModifierTarget("deformer", it.id.raw) }
                            ?: finalPuppet.parts.firstOrNull()?.let { ModifierTarget("part", it.id.raw) },
                    )
                }
            }
            val (updated, authorOwner) = ModifierAuthorEdits.ensureAfter(currentStack, afterStageId, effectiveTargets)
            currentStack = updated
            val rewritten = afterStageCommands.map { cmd ->
                if (GeneratedOverrides.isOverride(cmd) || cmd.optString("generator") == "modifier:$afterStageId") {
                    JsonObject(cmd + ("generator" to JsonPrimitive("modifier:$authorOwner")))
                } else cmd
            }
            currentStack = currentStack.withOverrides(authorOwner, currentStack.overrides[authorOwner].orEmpty() + rewritten)
        }
        if (terminalCommands.isNotEmpty()) {
            val effectiveTargets = terminalTargets.distinct().ifEmpty {
                listOfNotNull(
                    finalPuppet.drawables.firstOrNull { it.mesh != null }?.let { ModifierTarget("mesh", it.id.raw) }
                        ?: finalPuppet.deformers.firstOrNull()?.let { ModifierTarget("deformer", it.id.raw) }
                        ?: finalPuppet.parts.firstOrNull()?.let { ModifierTarget("part", it.id.raw) }
                        ?: currentStack.instances.firstNotNullOfOrNull { it.targets.firstOrNull() },
                )
            }
            val (updated, terminalOwner) = ModifierAuthorEdits.ensureTerminal(currentStack, effectiveTargets)
            currentStack = updated
            val rewritten = terminalCommands.map { cmd ->
                if (GeneratedOverrides.isOverride(cmd)) JsonObject(cmd + ("generator" to JsonPrimitive("modifier:$terminalOwner"))) else cmd
            }
            currentStack = currentStack.withOverrides(terminalOwner, currentStack.overrides[terminalOwner].orEmpty() + rewritten)
        }
        return currentStack to ordinary
    }

    /**
     * Edits that change a mesh carrying an interior effect - its topology or its rest shape, by any command that names
     * the mesh - bake the effect again on the edited mesh in the same step, as the structure rebuild does, so the point
     * tools work on interior meshes as on any other. Only effects that matched their mesh before the edit and no longer
     * match it after are baked; one already out of date stays as it was. A bake the new mesh cannot take (its area
     * checks, or another refusal the bake raises) does not refuse the edit: the effect keeps its recipe and reports the
     * mesh mismatch until it is baked again. Cancellation and programming errors are never swallowed.
     */
    private fun rebakeInteriors(document: WorkspaceDocument, model: RigPreviewModel, journal: List<JsonObject>): WorkspaceDocument {
        val effects = document.rigEdits.interiorEffects
        if (effects.isEmpty() || journal.isEmpty()) return document
        // A cheap filter first: only an effect whose mesh the batch names can have changed, so drags, weights and
        // deformer edits elsewhere never pay for the authored replay below.
        val named = journal.map { it.toString() }
        val candidates = effects.filter { effect -> named.any { "\"${effect.target}\"" in it || "\"mesh:${effect.target}\"" in it } }
        if (candidates.isEmpty()) return document
        val before = model.authored.rig.puppet
        fun stamp(puppet: io.github.psd2live.rig.model.PuppetModel, target: String) =
            puppet.drawables.firstOrNull { it.id.raw == target }?.mesh?.let(io.github.psd2live.core.interior.InteriorMeshStamp::of)
        val current = candidates.filter { stamp(before, it.target) == it.meshStamp }
        if (current.isEmpty()) return document
        val authored = if (document.scene.meshes.isNotEmpty()) {
            PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildPreviewFromScene(
                assets = document.assets,
                scene = document.scene,
                atlas = document.atlas,
                rigEdits = document.rigEdits,
                config = document.config(),
                source = document.source,
            ).first.authored.rig.puppet
        } else {
            model.authoredPuppet(document.rigEdits)
        }
        var overlay = document.rigEdits
        for (effect in current) {
            val stamped = stamp(authored, effect.target) ?: continue
            if (stamped == effect.meshStamp) continue
            overlay = try {
                io.github.psd2live.core.interior.NativeInteriorAuthoring.put(model, overlay, buildJsonObject { put("target", effect.target) }, authored)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (refused: IllegalArgumentException) {
                // The bake's own refusals (require / check / error): its area limits, a texture it cannot read.
                overlay
            } catch (refused: IllegalStateException) {
                overlay
            }
        }
        return document.copy(rigEdits = overlay)
    }

    /** The request fields that name a mesh to act on: an edited object's id, its masks and parent. */
    private val copyReferenceFields = setOf("layer_id", "layer_ids", "drawable_id", "mesh_id", "parent_deformer_id", "anchor_layer_id", "id", "ids", "masked_by", "mask_ids", "source", "sources", "target", "targets")

    /**
     * Refuses [edits] whose reference fields ([copyReferenceFields]) name a copy over the bangs the shown rig holds - as
     * an id, or as `<kind>:<id>` - with [WorkspaceGeneratedCopyEdit]: the authored rig has no such mesh, and the finished
     * one would make it anew. Names, search text and other free strings are not references.
     */
    fun refuseCopies(model: RigPreviewModel, edits: JsonElement) {
        val copies = model.rig.seeThroughCopies
        if (copies.isEmpty()) return
        fun visit(element: JsonElement, reference: Boolean) {
            when (element) {
                is JsonObject -> element.forEach { (key, child) -> visit(child, key in copyReferenceFields) }
                is JsonArray -> element.forEach { visit(it, reference) }
                is JsonPrimitive -> if (reference && element.isString) {
                    val text = element.content
                    val id = if (text in copies) text else text.substringAfter(':', "").takeIf { it in copies }
                    if (id != null) throw WorkspaceGeneratedCopyEdit(id, copies.getValue(id))
                }
            }
        }
        visit(edits, false)
    }

    fun paint(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject,
              work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): WorkspaceDocument {
        return WorkspaceRasterEdits.paint(document, model, request, work)
    }

    fun skeleton(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject): WorkspaceDocument {
        // Deleting drops the armature itself; auto or put can build a new one afterwards.
        if (request.text("mode") == "delete") {
            requireNotNull(document.rigEdits.skeleton) { "No skeleton to delete" }
            return document.copy(rigEdits = document.rigEdits.copy(skeleton = null))
        }
        // The automatic armature binds only what the bake can: meshes under the IDs the generated rig gives them.
        val spec = if (request.text("mode") == "patch") {
            val edits = request.reqArray("edits")
            require(edits.size in 1..128)
            val intents = edits.map { WorkspaceSkeletonPatchCodec.parse(it.jsonObject) }
            SkeletonDraftEdits.applyAll(requireNotNull(document.rigEdits.skeleton), model, intents).spec
        } else WorkspaceSkeletonMotionEdits.skeleton(document.rigEdits.skeleton, request) {
            SkeletonAutoBuilder.build(model.copy(config = model.config.copy(rigEdits = document.rigEdits)))
        }
        SkeletonDraftEdits.validated(spec, model.rig.puppet.drawables.mapTo(HashSet()) { it.id.raw })
        WorkspaceObjectEdits.refuseUnbakedBindings(spec, document.rigEdits.skeleton, document.rigEdits, model.rig, model.analysis)
        return document.copy(rigEdits = document.rigEdits.copy(skeleton = spec).withSkeletonNode())
    }

    private fun motion(document: WorkspaceDocument, model: RigPreviewModel, request: JsonObject,
               bakeSourceClipId: String? = null): WorkspaceDocument {
        val parameters = model.rig.puppet.parameters
        val ranges = parameters.associate { it.id.raw to (it.min..it.max) }
        val overlay = document.rigEdits
        val current = MotionCatalog.entries(overlay)
        val clips = WorkspaceSkeletonMotionEdits.motion(
            current, request, ranges, overlay.skeleton, overlay.motionPresets,
            MotionLoops.keyLimits(parameters), parameters, emptyMap(),
            reserveBuiltinNames = overlay.modifierStack == null)
        if (bakeSourceClipId != null) {
            require(request.optString("mode") == "put")
            val source = current.single { it.id == bakeSourceClipId }
            val baked = clips.last()
            require(current.none { it.id == baked.id }) { "Baking must add a new motion" }
            val next = MotionCatalog.replacing(overlay, clips)
            val stack = overlay.modifierStack?.let(RigModifierStack::fromJson)
            val materialized = materializedMotion(overlay, source, stack) ?: return document.copy(rigEdits = next)
            val written = AppliedMotionRecords.update(
                baked.copy(fileStem = MotionClips.exportStems(clips).getValue(baked.id)), source, materialized)
            return document.copy(rigEdits = next.copy(motionSources = next.motionSources +
                (baked.id to AppliedMotionRecords.source(baked, written))))
        }
        if (request.optString("mode") == "duplicate") {
            val stack = overlay.modifierStack?.let(RigModifierStack::fromJson)
            val owner = stack?.instances?.firstOrNull { it.id !in stack.appliedNodes && it.type == "motion" && it.outputId("motion") == request.optString("id") }
            if (owner != null) {
                val copy = clips.last()
                val next = stack.add("motion", owner.version, owner.targets, MotionClips.toJson(copy),
                    outputAliases = mapOf("motion" to copy.id))
                return document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
            }
            val sourceId = request.reqString("id")
            val record = current.single { it.id == sourceId }
            val appliedOwner = stack?.instances?.asReversed()?.firstOrNull { instance ->
                stack.appliedNodes[instance.id]?.authoredMotions.orEmpty().any { MotionClips.fromJson(it).id == sourceId }
            }
            if (appliedOwner != null) {
                val copy = clips.last().let { it.copy(fileStem = MotionClips.exportStems(clips).getValue(it.id)) }
                val node = stack.appliedNodes.getValue(appliedOwner.id).duplicateMotion(sourceId, copy)
                return document.copy(rigEdits = document.rigEdits.copy(modifierStack =
                    stack.copy(appliedNodes = stack.appliedNodes + (appliedOwner.id to node)).toJson()))
            }
            val materialized = materializedMotion(overlay, record, stack)
            if (materialized != null) {
                val copy = clips.last()
                val raw = materialized.copy(id = copy.id, name = copy.name, file = MotionClips.exportStems(clips).getValue(copy.id),
                    group = copy.exportGroup ?: if (copy.loop) "Idle" else copy.name)
                val next = MotionCatalog.replacing(overlay, clips.dropLast(1) + copy)
                return document.copy(rigEdits = next.copy(motionSources = next.motionSources +
                    (copy.id to AppliedMotionRecords.source(copy, raw))))
            }
        }
        return document.copy(rigEdits = MotionCatalog.replacing(overlay, clips))
    }

    private fun materializedMotion(overlay: RigEditOverlay, record: MotionClip, stack: RigModifierStack?) =
        stack?.instances?.asReversed()?.firstNotNullOfOrNull { instance ->
            stack.appliedNodes[instance.id]?.materializedMotions()?.firstOrNull { it.id == record.id }
        } ?: overlay.motionSources[record.id]?.let { AppliedMotionRecords.compile(record, it) }

    fun swing(document: WorkspaceDocument, puppet: io.github.psd2live.rig.model.PuppetModel, edit: RigSwingEdit, estimatePhysics: Boolean): WorkspaceDocument {
        document.rigEdits.modifierStack?.let { raw ->
            val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(raw)
            val owner = SwingCatalog.owner(document.rigEdits, edit.id)
            val source = if (estimatePhysics) SwingAuthoring.resized(puppet, edit) else edit
            val targets = source.targets.map { target ->
                owner?.targets?.firstOrNull { it.id == target }
                    ?: io.github.psd2live.core.modifier.ModifierTarget(if (puppet.deformers.any { it.id.raw == target }) "deformer" else "mesh", target)
            }
            val next = if (owner == null) {
                val chosenId = stack.peekNextId(source.id)
                stack.add("swing", 1, targets, source.toJson(), id = source.id,
                    outputAliases = SemanticOutputAliases.forSwing(chosenId, source))
            } else {
                stack.update(owner.id) { it.copy(targets = targets, config = JsonObject(it.config + source.toJson())) }
            }
            return document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
        }
        val overlay = SwingAuthoring.put(document.rigEdits, puppet, edit, estimatePhysics)
        val physics = overlay.swingEdits.single { it.id == edit.id }.hasPhysics
        return document.copy(rigEdits = overlay, settings = if (!physics) document.settings else
            JsonObject(document.settings + ("generatePhysics" to JsonPrimitive(true))))
    }

    fun removeSwing(document: WorkspaceDocument, model: RigPreviewModel, id: String, bake: Boolean): WorkspaceDocument {
        SwingCatalog.owner(document.rigEdits, id)?.let { owner ->
            require(!bake) { "Use modifier_apply to apply the prefix through this swing" }
            return WorkspaceModifierEdits.apply(WorkspaceDocumentOperation("modifier_remove",
                buildJsonObject { put("id", owner.id) }), document, model)
        }
        return document.copy(rigEdits = if (bake) SwingAuthoring.bake(document.rigEdits, model.rig.puppet, id, model.authored.rig.puppet)
            else SwingAuthoring.remove(document.rigEdits, id))
    }

    fun physicsCatalog(document: WorkspaceDocument, model: RigPreviewModel): List<PhysicsGroup> =
        PhysicsCatalog.groups(model, document.config())

    fun physics(document: WorkspaceDocument, model: RigPreviewModel, arguments: JsonObject): WorkspaceDocument {
        val id = arguments.text("id")
        require(physicsCatalog(document, model).none { it.id == id && it.origin == PhysicsOrigin.MODIFIER }) {
            "$id belongs to a modifier; use modifier_update or modifier_enable on its owner"
        }
        val request = PhysicsAuthoring.request(physicsCatalog(document, model), arguments,
            model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw })
        if (document.rigEdits.modifierStack != null && request.edit != null && AppliedPhysics.owner(document.rigEdits, id) == null) {
            val authored = model.authored.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }
            val generated = model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw } - authored
            require(request.edit.parameters.none { it in generated }) { "Generated parameter references belong in a physics modifier; use modifier_add or modifier_update" }
        }
        var overlay = document.rigEdits
        val settings = document.settings.toMutableMap()
        request.edit?.let { overlay = PhysicsAuthoring.put(overlay, it, request.generated) }
        request.enabled?.let { enabled ->
            val flag = mapOf(PhysicsGenerator.FRONT_HAIR_ID to "physicsFrontHair",
                PhysicsGenerator.BACK_HAIR_ID to "physicsBackHair", PhysicsGenerator.EYE_JELLY_ID to "physicsEyeJelly")[id]
            if (flag != null) settings[flag] = JsonPrimitive(enabled)
            else overlay = PhysicsAuthoring.setEnabled(overlay, id, enabled)
        }
        if (document.rigEdits.modifierStack == null && (request.edit != null || request.enabled == true)) settings["generatePhysics"] = JsonPrimitive(true)
        return document.copy(rigEdits = overlay, settings = JsonObject(settings))
    }

    fun removePhysics(document: WorkspaceDocument, model: RigPreviewModel, id: String): WorkspaceDocument {
        require(id.isNotBlank()) { "Physics group ID is required" }
        val group = physicsCatalog(document, model).firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Physics group not found: $id")
        require(group.origin != PhysicsOrigin.MODIFIER) { "$id belongs to a modifier; use modifier_enable or modifier_remove on its owner" }
        require(document.rigEdits.physicsEdits.any { it.id == id } || AppliedPhysics.owner(document.rigEdits, id) != null) {
            "$id is generated; physics_put enabled=false turns it off, or edit its source (swing, skeleton, preset setting)"
        }
        return document.copy(rigEdits = PhysicsAuthoring.remove(document.rigEdits, id, group.generated != null))
    }

    fun configurePhysics(document: WorkspaceDocument, model: RigPreviewModel, order: List<String>?, fps: Int?): WorkspaceDocument {
        require(order != null || fps != null) { "Give order or fps" }
        if (order != null && document.rigEdits.modifierStack != null) require(order.all { id -> document.rigEdits.physicsEdits.any { it.id == id } }) {
            "Generated physics order follows the modifier stack; use modifier_move"
        }
        var overlay = document.rigEdits
        order?.let { overlay = PhysicsAuthoring.order(overlay, physicsCatalog(document, model), it) }
        fps?.let { overlay = PhysicsAuthoring.setFps(overlay, it) }
        return document.copy(rigEdits = overlay)
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
}
