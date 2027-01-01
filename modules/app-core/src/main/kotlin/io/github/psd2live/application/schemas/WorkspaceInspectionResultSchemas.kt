/** JSON result schemas for workspace inspection scopes and saved generation settings. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.core.*
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** Every inspect scope has a discriminator, including empty pages and an unloaded project. */
object WorkspaceInspectionResultSchemas {
    private val s = WorkspaceResultSchema
    private val identity = mapOf("state" to s.handle(), "project_id" to s.nullable(s.handle()), "history_node_id" to s.handle())
    private fun scoped(scope: String, fields: Map<String, JsonObject>, required: Set<String> = fields.keys) =
        s.obj(identity + mapOf("scope" to s.constant(scope)) + fields, setOf("state", "project_id", "scope") + required)
    private val axes = s.dictionary(s.array(s.number()))
    private val pathFields = mapOf("id" to s.handle(), "level" to s.integer(), "width" to s.number(), "hardness" to s.number(),
        "closed" to s.boolean(), "pointCount" to s.integer(0))
    private val meshStats = s.obj(mapOf(
        "vertices" to s.integer(0),
        "triangles" to s.integer(0),
        "outline_edges" to s.integer(0),
        "bounds" to s.vector(4),
        "texel_density" to s.number(),
        "overflow_pixels" to s.integer(1),
        "overflow_bounds" to s.vector(4),
    ), setOf("vertices", "triangles", "outline_edges", "bounds"))
    private val objectFields = mapOf("target" to s.handle(), "name" to s.string(), "parent" to s.handle(), "visible" to s.boolean(),
        "forms" to s.integer(0), "axes" to axes,
        "channels" to s.array(s.obj(mapOf("channel" to s.handle(), "value" to s.string(), "axes" to axes), setOf("channel", "value"))),
        "part" to s.handle(), "static" to s.obj(mapOf("opacity" to s.number(), "draw_order" to s.number(),
            "multiply_color" to s.vector(3), "screen_color" to s.vector(3),
            "blend_mode" to s.choices(*io.github.psd2live.rig.model.BlendMode.entries.map { it.name }.toTypedArray()),
            "masked_by" to s.array(s.handle()), "invert_mask" to s.boolean(), "culling" to s.boolean(),
            "selectable" to s.boolean(), "user_data" to s.string(), "quad" to s.boolean()), setOf("selectable")),
        "mesh_stats" to meshStats,
        "paths" to s.array(s.obj(pathFields), 1, Int.MAX_VALUE),
        "influences" to s.array(s.obj(mapOf(
            "id" to s.handle(),
            "source_kind" to s.choices("bone", "deformer_chain"),
            "source_id" to s.handle(),
            "blend_mode" to s.choices("weighted_sum", "skin_lbs", "skin_dqs"),
            "intensity" to s.number(),
            "weighted_vertices" to s.integer(0),
            "intensity_channels" to s.integer(0),
            "group_id" to s.handle(),
        ), setOf("source_kind", "blend_mode", "intensity", "weighted_vertices", "intensity_channels")), 1, Int.MAX_VALUE),
        "surface_slices" to s.array(s.obj(mapOf(
            "id" to s.handle(),
            "name" to s.string(),
            "triangles" to s.integer(0),
            "draw_order" to s.number(),
            "opacity" to s.number(),
            "visible" to s.boolean(),
        )), 1, Int.MAX_VALUE),
        "inherited" to s.array(s.obj(mapOf("target" to s.handle(), "name" to s.string(), "parameters" to s.array(s.handle())))))
    private val preview = s.obj(mapOf("values" to s.dictionary(s.number()), "locked" to s.array(s.handle())))
    private val shapeFields = mapOf("kind" to s.choices(*SwingKind.entries.map { it.name }.toTypedArray()),
        "parameters" to s.array(s.handle(), 1, RigSwingEdit.MAX_SEGMENTS), "magnitude" to s.number(), "lift" to s.number(),
        "softness" to s.number(), "zoom" to s.number(), "parallel" to s.number(), "flip" to s.constant(true),
        "physics" to s.nullable(s.obj(listOf("length", "mobility", "delay", "acceleration", "output_scale").associateWith { s.number() })))
    private val swingFields = mapOf("id" to s.handle(), "name" to s.handle(), "targets" to s.array(s.handle(), 1, Int.MAX_VALUE),
        "fulcrum" to s.choices(*SwingFulcrum.entries.map { it.name }.toTypedArray()), "preset" to s.choices(*SwingPreset.entries.map { it.name }.toTypedArray()),
        "tilt" to s.number(), "offset_along" to s.number(), "offset_across" to s.number(), "baked" to s.constant(true),
        "motions" to s.array(s.obj(shapeFields, shapeFields.keys - "flip"), 1, 2))
    val swing = s.obj(swingFields, setOf("id", "name", "targets", "fulcrum", "preset", "motions"))
    private val projectFields = mapOf("loaded" to s.boolean(), "busy" to s.boolean(), "canvas" to s.array(s.integer(1), 0, 2),
        "selection" to s.handle(), "layers" to s.integer(0), "parameters" to s.integer(0), "persistenceError" to s.string(),
        "quality" to s.obj(mapOf("overrides" to WorkspaceQualitySchemas.generatedOverrides, "regeneration" to WorkspaceQualitySchemas.regeneration,
            "skeleton" to WorkspaceQualitySchemas.skeleton)))
    private val objectRowFields = mapOf("target" to s.handle(), "name" to s.string(), "parentId" to s.nullable(s.handle()), "layerId" to s.handle())
    private val layer = s.obj(mapOf("id" to s.handle(), "name" to s.string(), "visible" to s.boolean(),
        "role" to s.choices(*SemanticTag.entries.map { it.name.lowercase() }.toTypedArray()),
        "side" to s.choices(*Side.entries.map { it.name.lowercase() }.toTypedArray()),
        "type" to s.choices(*LayerType.entries.map { it.name.lowercase() }.toTypedArray()), "parameter" to s.string(),
        "switch_id" to s.integer(), "mesh" to WorkspaceSettingsResultTypes.layerMesh, "bounds" to s.vector(4),
        "tags" to s.array(s.string()), "pending" to s.constant(true), "material_id" to s.handle()),
        setOf("id", "name", "visible", "role", "side", "type", "parameter", "switch_id", "mesh", "bounds", "tags"))
    private val parameter = s.obj(mapOf("id" to s.handle(), "name" to s.string(), "min" to s.number(), "max" to s.number(), "default" to s.number(), "repeat" to s.boolean()))
    private val group = s.obj(mapOf("target" to s.handle(), "name" to s.string(),
        "kind" to s.choices(*VertexGroupKind.entries.map { it.jsonName }.toTypedArray()), "vertices" to s.integer(0), "weighted" to s.integer(0), "max" to s.number()))
    private val modifierSummary = s.obj(mapOf(
        "id" to s.handle(), "type" to s.handle(), "name" to s.string(), "enabled" to s.boolean(),
        "applied" to s.boolean(), "status" to s.string(), "group" to s.handle(),
    ), setOf("id", "type", "enabled", "applied"))
    private val motionSummary = s.obj(mapOf(
        "id" to s.handle(), "name" to s.string(), "builtin" to s.string(), "duration" to s.number(),
        "fps" to s.number(), "loop" to s.boolean(), "enabled" to s.boolean(), "curves" to s.integer(0), "events" to s.integer(0),
    ), setOf("id", "name", "duration", "fps", "loop", "enabled", "curves", "events"))
    private val expressionSummary = s.obj(mapOf(
        "id" to s.handle(), "name" to s.string(), "fade_in" to s.number(), "fade_out" to s.number(), "entries" to s.integer(0),
    ))
    private val materialSummary = s.obj(mapOf(
        "id" to s.handle(), "name" to s.string(), "folder_id" to s.handle(),
        "kind" to s.choices("bitmap", "vector"),
        "origin" to s.choices(*io.github.psd2live.document.asset.AssetOrigin.entries.map { it.name.lowercase() }.toTypedArray()),
        "read_only" to s.boolean(),
        "width" to s.integer(0), "height" to s.integer(0), "references" to s.integer(0),
        "tags" to s.array(s.string()), "reference" to s.constant(true),
    ), setOf("id", "name", "kind", "origin", "read_only", "width", "height", "references", "tags"))
    private fun page(scope: String, item: JsonObject) = scoped(scope,
        mapOf("items" to s.array(item), "total" to s.integer(0), "next" to s.integer(1)), setOf("items", "total"))
    private val inspect = s.union(listOf(
        scoped("object", objectFields, setOf("target", "name", "visible", "channels", "inherited")),
        scoped("project", projectFields, setOf("loaded", "busy", "canvas", "layers", "parameters")),
        scoped("physics", mapOf("fps" to s.integer(), "groups" to s.array(WorkspacePhysicsResultTypes.group))),
        scoped("swings", mapOf("swings" to s.array(swing))),
        scoped("interiors", mapOf("effects" to s.array(WorkspaceInteriorSchemas.inspected))),
        scoped("simulations", mapOf("simulations" to s.array(WorkspaceSimulationResultSchemas.inspectedSimulation),
            "glues" to s.array(s.obj(mapOf("key" to s.handle(), "pairs" to s.integer(0)))))),
        scoped("settings", mapOf("settings" to WorkspaceSettingsResultTypes.settings)),
        scoped("preview", mapOf("preview" to preview)),
        scoped("surfaces", mapOf("surfaces" to s.array(WorkspaceRuntimeExtensionSchemas.surfaceItem))),
        scoped("touch_policies", mapOf("policies" to s.array(WorkspaceRuntimeExtensionSchemas.touchItem))),
        scoped("colliders", mapOf(
            "colliders" to s.array(WorkspaceRuntimeExtensionSchemas.colliderItem),
            "mesh_colliders" to s.array(WorkspaceRuntimeExtensionSchemas.meshColliderItem),
        )),
        scoped("logic_graph", mapOf("logic_graph" to s.obj(WorkspaceRuntimeExtensionSchemas.logicGraphData))),
        scoped("generation", mapOf("generated" to s.boolean(), "pending_layers" to s.array(s.handle()),
            "pending_classifications" to s.array(s.obj(mapOf("layer_id" to s.handle(),
                "role" to s.choices(*SemanticTag.entries.map { it.name.lowercase() }.toTypedArray()),
                "side" to s.choices(*Side.entries.map { it.name.lowercase() }.toTypedArray()),
                "type" to s.choices(*LayerType.entries.map { it.name.lowercase() }.toTypedArray()),
                "parameter" to s.string(), "switch_id" to s.integer(0)))),
            "refreshable" to s.array(s.handle()), "reference_layers" to s.array(s.handle())), setOf("generated")),
        page("objects", s.obj(objectRowFields, objectRowFields.keys - "layerId")), page("layers", layer), page("parameters", parameter),
        page("paths", s.obj(pathFields + ("target" to s.handle()))), page("vertex_groups", group),
        page("modifiers", modifierSummary), page("motions", motionSummary), page("expressions", expressionSummary), page("materials", materialSummary),
    ))
    fun forOperation(id: String): JsonObject? = if (id == "workspace_inspect") inspect else null
}

/** Canonical saved generation settings include defaults and document-owned mesh overrides. */
object WorkspaceSettingsResultTypes {
    private val s = WorkspaceResultSchema
    private val ratio = mapOf("edgeRatio" to s.number(), "gradation" to s.number())
    private val fill = s.obj(mapOf("poisson" to s.obj(ratio + ("jitter" to s.number())),
        "quadtree" to s.obj(ratio + ("angle" to s.number())), "fractal" to s.obj(ratio + ("angle" to s.number())),
        "paving" to s.obj(ratio + ("maxRows" to s.integer())),
        "streamline" to s.obj(mapOf("creaseSensitivity" to s.number(), "sharpAngle" to s.number(),
            "edgeBandStepRatio" to s.number(), "maxInteriorVertices" to s.integer()))))
    private val meshFields = mapOf("outerMargin" to s.number(), "edgeMode" to s.choices(*MeshEdgeMode.entries.map { it.name }.toTypedArray()),
        "edgeWidth" to s.number(), "maxEdgeDistance" to s.number(), "interiorDensity" to s.number(),
        "fillAlgorithm" to s.choices(*MeshFillAlgorithm.entries.map { it.name }.toTypedArray()),
        "suppressBoundaryDiagonals" to s.boolean(), "fillParameters" to fill, "wrap" to s.number(),
        "alphaCoverage" to s.boolean(), "alphaThreshold" to s.integer(0, 255))
    val layerMesh = s.obj(meshFields + ("overridden" to s.boolean()))
    /** A stored override leaves out a wrap of zero and inherited alphaCoverage / alphaThreshold. */
    private val storedMesh = s.obj(meshFields, meshFields.keys - "wrap" - "alphaCoverage" - "alphaThreshold")
    private val scalarSettingFields = io.github.psd2live.document.settings.WorkspaceSettingsSchema.pipelineScalars.associate { field ->
        field.key to when (field) {
            is io.github.psd2live.document.settings.WorkspaceSettingsSchema.BooleanField -> s.boolean()
            is io.github.psd2live.document.settings.WorkspaceSettingsSchema.IntField ->
                if (field.key == "drawOrderStep") s.integer(field.range.first, field.range.last) else s.integer()
            is io.github.psd2live.document.settings.WorkspaceSettingsSchema.FloatField -> s.number()
            is io.github.psd2live.document.settings.WorkspaceSettingsSchema.NullableIntField ->
                s.nullable(s.integer(field.range.first, field.range.last))
            is io.github.psd2live.document.settings.WorkspaceSettingsSchema.NullableFloatField -> s.nullable(s.number())
            is io.github.psd2live.document.settings.WorkspaceSettingsSchema.EnumField ->
                s.choices(*field.choices.toTypedArray())
        }
    }
    private val optionalScalarKeys = io.github.psd2live.document.settings.WorkspaceSettingsSchema.pipelineScalars
        .filter { it.omitWhenDefaultOnEncode }.mapTo(HashSet()) { it.key }
    private val atlasBudget = s.obj(mapOf(
        "pageSize" to s.integer(256, 16384),
        "maxPages" to s.integer(1, 64),
        "padding" to s.integer(0, 32),
        "safetyMarginPx" to s.integer(0, 32),
        "bleedEdgeColors" to s.boolean(),
        "rotationMode" to s.choices(*io.github.psd2live.document.atlas.AtlasRotationMode.entries.map { it.name }.toTypedArray()),
        "compressUniformRegions" to s.boolean(),
        "allowHollowNesting" to s.boolean(),
        "shrinkTailPage" to s.boolean(),
    ), setOf("pageSize", "maxPages", "padding"))
    private val settingFields = scalarSettingFields + mapOf(
        "meshFillParameters" to fill,
        "meshOverrides" to s.dictionary(storedMesh),
        "drawOrderOverrides" to s.dictionary(s.number()),
        "rigTuning" to s.obj(RigTuning.fields.associate { it.id to s.number() }),
        "mouthCurve" to s.array(s.obj(mapOf("x" to s.number(), "y" to s.number()))),
        "rig" to RigModuleSchemas.stored,
        WorkspaceSettingsCodec.ATLAS to atlasBudget,
    )
    /**
     * A canvas-traced project leaves the trace out, one without wrap the wrap, as projects saved before them did, and one
     * saved before rig modules the rig.
     */
    val settings = s.obj(settingFields, settingFields.keys - optionalScalarKeys - "rig" - WorkspaceSettingsCodec.ATLAS)
}
