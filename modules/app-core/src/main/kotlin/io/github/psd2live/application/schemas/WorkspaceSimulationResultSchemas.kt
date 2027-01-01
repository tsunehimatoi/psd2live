/** JSON schemas for simulation edits, bakes, checks, and physics result types. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.physics.PhysicsSourceType
import io.github.psd2live.algorithms.simulation.GlueRole
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimColliderMode
import io.github.psd2live.algorithms.simulation.SimInputCheck
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.simulation.VertexGroupKind
import io.github.psd2live.core.PhysicsOrigin
import io.github.psd2live.core.modifier.RigSimulationWeights
import io.github.psd2live.core.sim.ClothFit
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.core.sim.SimBaker
import io.github.psd2live.core.sim.SimCollisionPaint
import io.github.psd2live.core.sim.SimTextureDirections
import kotlinx.serialization.json.JsonObject

/** Small simulation diagnostics, without serialized vertex arrays or materialized bake keyforms. */
object WorkspaceSimulationResultSchemas {
    private val s = WorkspaceResultSchema
    private val positiveNumber = schemaNumber(exclusiveMinimum = 0.0)
    val textureDirections = s.array(s.obj(mapOf(
        "mesh" to s.handle(), "topology" to s.handle(),
        "triangles" to s.array(s.obj(mapOf("triangle" to s.integer(0), "u" to s.number(), "v" to s.number())),
            0, SimTextureDirections.MAX_TRIANGLES),
    )), 0, SimTextureDirections.MAX_MESHES)
    val obstacle = s.obj(mapOf(
        "mesh" to s.handle(),
        "a" to s.integer(0),
        "b" to s.integer(0),
        "radius" to positiveNumber,
        "radius_b" to positiveNumber,
        "friction" to s.number(0, 1),
        "mode" to s.choices(*SimColliderMode.entries.map { it.jsonName }.toTypedArray()),
        "offset_ax" to s.number(),
        "offset_ay" to s.number(),
        "offset_bx" to s.number(),
        "offset_by" to s.number(),
        "stiffness" to s.number(0.05, 1),
        "restitution" to s.number(0, 1),
        "normal_angle" to s.number(),
        "open_arc_start" to s.number(),
        "open_arc_sweep" to s.number(0, 360),
        "inside" to s.boolean(),
        "anchor_ax" to s.number(),
        "anchor_ay" to s.number(),
        "anchor_bx" to s.number(),
        "anchor_by" to s.number(),
    ), setOf("mesh", "a", "radius"))
    val obstacles = s.array(obstacle)
    private val collisionPaintVertex = s.obj(mapOf(
        "v" to s.integer(0),
        "k" to s.choices(*CollisionVertexKind.entries.map { it.jsonName }.toTypedArray()),
        "w" to s.number(0, 1),
        "dx" to s.number(),
        "dy" to s.number(),
        "rx" to s.number(),
        "ry" to s.number(),
    ), setOf("v", "k"))
    val collisionPaint = s.array(s.obj(mapOf(
        "mesh" to s.handle(),
        "vertices" to s.array(collisionPaintVertex, 0, SimCollisionPaint.MAX_VERTICES),
    )), 0, SimCollisionPaint.MAX_MESHES)
    val wall = s.obj(mapOf(
        "id" to s.handle(),
        "mesh" to s.handle(),
        "vertex" to s.integer(0),
        "anchor_x" to s.number(),
        "anchor_y" to s.number(),
        "points" to s.array(s.number(), 4, Int.MAX_VALUE),
        "open_segments" to s.array(s.integer(0)),
        "two_sided" to s.boolean(),
        "flip_normal" to s.boolean(),
        "friction" to s.number(0, 1),
        "stiffness" to s.number(0.05, 1),
        "restitution" to s.number(0, 1),
    ), setOf("id", "points"))
    val walls = s.array(wall)
    val automaticWeight = s.obj(mapOf(
        "op" to s.constant("vertex_group_put"),
        "target" to s.handle(),
        "name" to s.handle(),
        "kind" to s.choices("pin", "mass", "wind"),
        "weights" to s.array(s.number(0, 1)),
        RigSimulationWeights.REST_POSITIONS_KEY to s.array(s.number(0, 1)),
    ), setOf("op", "target", "name", "kind", "weights"))
    val motion = s.choices("sway", "turn", "compression", "follow_through")
    private val summaryFields = linkedMapOf(
        "modes" to s.array(s.obj(mapOf("parameter" to s.handle(), "amplitude_px" to s.number(), "energy" to s.number(),
            "motion" to motion), setOf("parameter", "amplitude_px", "energy"))),
        "keys" to s.integer(2), "pendulum" to s.handle(), "segments" to s.integer(1),
        "own_pendulums" to s.array(s.handle(), 1, Int.MAX_VALUE), "static_inputs" to s.array(s.handle(), 1, Int.MAX_VALUE),
    ) + listOf("fit_r2", "error_p95_px", "parameter_peak", "clipped_frames", "jerk_ratio").associateWith { s.number() }
        .plus(linkedMapOf(
            "inputs" to s.array(s.obj(mapOf("parameter" to s.handle(), "motion_px" to s.number(), "rigid" to s.boolean(),
                "group" to s.choices(SimInputCheck.SIDEWAYS, SimInputCheck.VERTICAL), "dropped" to s.constant(true), "forced" to s.constant(true)),
                setOf("parameter", "motion_px", "rigid")), 1, Int.MAX_VALUE),
            "visual" to s.array(WorkspaceSimulationChecks.motion, 1, Int.MAX_VALUE),
            "method" to s.choices(*SimBaker.Method.entries.map { it.name.lowercase() }.toTypedArray())))
    private val summaryRequired = setOf("modes", "fit_r2", "error_p95_px", "parameter_peak", "clipped_frames", "jerk_ratio")
    val bakeSummary = s.obj(summaryFields, summaryRequired)
    private val compactFields = WorkspaceAuthoringResultSchemas.compactFields
    private val compactRequired = s.identity.keys
    private val put = s.union(listOf(
        s.obj(compactFields, compactRequired),
        s.obj(compactFields + ("bake" to bakeSummary), compactRequired + "bake"),
        s.obj(compactFields + ("bake_error" to s.string()), compactRequired + "bake_error"),
    ))
    private val bake = s.obj(compactFields + summaryFields, compactRequired + summaryRequired)
    private val garmentFields = mapOf("garment" to s.choices(*ClothFit.Wear.entries.map { it.jsonName }.toTypedArray()),
        "decided_by" to s.choices("name", "silhouette"), "waist" to s.number(), "crotch" to s.number(), "hem" to s.number(),
        "loose" to s.number(0, 1), "hang_from" to s.number(), "simulated" to s.boolean())
    private val garments = s.dictionary(s.obj(garmentFields, setOf("garment", "loose", "simulated")))
    private val preset = s.union(listOf(s.obj(compactFields, compactRequired),
        s.obj(compactFields + mapOf("simulations" to s.array(s.handle()), "garments" to garments,
            "bakes" to s.dictionary(s.union(listOf(bakeSummary, s.obj(mapOf("error" to s.string()))))), "warnings" to s.array(s.string())),
            compactRequired + setOf("simulations", "bakes"))))
    private val reportFields = mapOf("id" to s.handle(), "particles" to s.integer(0), "pinned" to s.integer(0),
        "calibration_residual_px" to s.number(), "rest_drift_px" to s.number(), "max_stretch_percent" to s.number(),
        "phases" to s.array(s.union(listOf(
            s.obj(mapOf("input" to s.handle(), "type" to s.choices("x", "y", "angle"), "peak_px" to s.number(), "after_release_px" to s.number())),
            s.obj(mapOf("input" to s.constant("wind"), "peak_px" to s.number(), "after_release_px" to s.number())),
        ))),
        "notes" to s.array(s.string(), 1, Int.MAX_VALUE))
    private val report = s.obj(reportFields, reportFields.keys - "notes")
    private val material = s.obj(listOf("mass", "stretch", "bend", "damping", "goal", "slack", "area", "anisotropy").associateWith { s.number() })
    private val output = s.obj(mapOf(
        "id" to s.handle(),
        "range" to s.number(RigSimEdit.OUTPUT_RANGES.start, RigSimEdit.OUTPUT_RANGES.endInclusive),
        "gain" to s.number(RigSimEdit.OUTPUT_GAINS.start, RigSimEdit.OUTPUT_GAINS.endInclusive),
    ), emptySet())
    /** Single authoritative field table for [RigSimEdit.toJson], shared by modifier stack and workspace inspection. */
    val editFields: Map<String, JsonObject> = linkedMapOf(
        "id" to s.handle(),
        "name" to s.handle(),
        "kind" to s.choices(*SimKind.entries.map { it.jsonName }.toTypedArray()),
        "targets" to s.array(s.handle(), 1, 4096),
        "material" to material,
        "groups" to s.obj(VertexGroupKind.entries.associate { it.jsonName to s.string() }, emptySet()),
        "glue_roles" to s.dictionary(s.choices(*GlueRole.entries.map { it.jsonName }.toTypedArray())),
        "inputs" to s.array(WorkspacePhysicsResultTypes.input),
        "input_ranges" to s.dictionary(s.vector(2)),
        "enabled" to s.boolean(),
        "modes" to s.integer(1, RigSimEdit.MAX_MODES),
        "vertical" to s.boolean(),
        "static_inputs" to s.array(s.handle(), 0, RigSimEdit.MAX_STATIC_INPUTS),
        "keys" to s.integer(RigSimEdit.KEY_COUNTS.first, RigSimEdit.KEY_COUNTS.last),
        "blend_shapes" to s.boolean(),
        "auto_bake" to s.boolean(),
        "exaggeration" to s.number(RigSimEdit.EXAGGERATIONS.start, RigSimEdit.EXAGGERATIONS.endInclusive),
        "output_names" to s.dictionary(s.handle()),
        "outputs" to s.dictionary(output),
        "obstacles" to obstacles,
        "force_inputs" to s.array(s.handle()),
        "training_clips" to s.dictionary(s.number(0, 1)),
        SimTextureDirections.FIELD to textureDirections,
        SimCollisionPaint.FIELD to collisionPaint,
        "walls" to walls,
    )
    val editRequired: Set<String> = setOf("id", "name", "kind", "targets", "material", "inputs")
    private val inspectedFields = editFields + ("texture_direction_topology" to s.dictionary(s.handle()))
    val inspectedSimulation = s.union(listOf(s.obj(inspectedFields, editRequired),
        s.obj(inspectedFields + mapOf("bake" to bakeSummary, "bake_stale" to s.boolean()), editRequired + "bake")))

    fun forOperation(id: String): JsonObject? = when (id) {
        "simulation_put" -> put
        "simulation_bake" -> bake
        "simulation_simulate" -> report
        "simulation_compare" -> s.obj(mapOf("id" to s.handle(), "motions" to s.array(WorkspaceSimulationChecks.motion, 1, Int.MAX_VALUE)))
        "model_apply_preset" -> preset
        else -> null
    }
}

/** What a viewer sees of a baked simulation against its reference over one motion ([SimVisualCheck]). */
object WorkspaceSimulationChecks {
    private val s = WorkspaceResultSchema
    val metrics = s.obj(listOf("dir", "sign", "amp", "reach", "lag_ms", "settle", "overshoot", "jitter", "rough", "clipped", "stalled",
        "shorten", "static_px", "static_share", "r2", "p95_px", "sim_px").associateWith { s.number() }, emptySet())
    val motion = s.obj(mapOf("motion" to s.string(), "metrics" to metrics))
}

object WorkspacePhysicsResultTypes {
    private val s = WorkspaceResultSchema
    private val type = s.choices(*PhysicsSourceType.entries.map { it.name.lowercase() }.toTypedArray())
    val input = s.obj(mapOf("parameter" to s.handle(), "weight" to s.number(), "type" to type, "reflect" to s.boolean()),
        setOf("parameter", "weight", "type"))
    val output = s.obj(mapOf("parameter" to s.handle(), "vertex" to s.integer(1), "scale" to s.number(), "weight" to s.number(),
        "type" to type, "reflect" to s.boolean()), setOf("parameter", "vertex", "scale"))
    val segment = s.obj(mapOf("length" to s.number(0), "mobility" to s.number(0, 1), "delay" to s.number(0), "acceleration" to s.number(0)))
    private val range = s.obj(listOf("min", "default", "max").associateWith { s.number() })
    val normalization = s.obj(mapOf("position" to range, "angle" to range))
    private val editFields = mapOf("id" to s.handle(), "name" to s.handle(), "inputs" to s.array(input), "outputs" to s.array(output),
        "segments" to s.array(segment), "normalization" to normalization)
    private val editRequired = setOf("id", "name", "inputs", "outputs", "segments")
    /** Single authoritative [RigPhysicsEdit.toJson] schema, shared by modifier stack and physics inspection. */
    val edit = s.obj(editFields, editRequired)
    val group = s.obj(editFields + mapOf(
        "origin" to s.choices(*PhysicsOrigin.entries.map { it.name.lowercase() }.toTypedArray()), "enabled" to s.boolean(),
        "overridden" to s.constant(true), "active" to s.boolean(), "issue" to s.string(), "replaced_by" to s.handle()),
        editRequired + setOf("origin", "enabled", "active"))
}
