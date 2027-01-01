/** Pure candidate edits and patch codec for skeleton and motion commands. */
package io.github.psd2live.application


import io.github.psd2live.document.BoneEnd
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.core.MotionClips
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionEvent
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.algorithms.motion.MotionKey
import io.github.psd2live.core.MotionKeyEdits
import io.github.psd2live.core.MotionKeyRef
import io.github.psd2live.core.MotionPresets
import io.github.psd2live.document.settings.MotionPresetSettings
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.core.SkeletonDraftEdits
import io.github.psd2live.document.SkeletonSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

/** Pure candidate edits shared by application commands. The runtime command boundary owns persistence. */
object WorkspaceSkeletonMotionEdits {
    fun skeleton(current: SkeletonSpec?, request: JsonObject, proposal: () -> SkeletonSpec): SkeletonSpec {
        val mode = request.reqString("mode")
        val spec = when (mode) {
            "auto" -> proposal().copy(enabled = true)
            "put" -> SkeletonSpec.fromJson(request.reqObject("spec"))
            "enable" -> requireNotNull(current) { "Create a skeleton before changing its enabled state" }
                .copy(enabled = request.reqBool("enabled"))
            "bone" -> {
                val before = requireNotNull(current) { "Create a skeleton before editing bones" }
                val input = request.reqObject("bone")
                val id = input.reqString("id")
                val fields = before.bone(id)?.toJson()?.let { JsonObject(it + input) } ?: input
                before.withBone(SkeletonBone.fromJson(fields))
            }
            "move" -> {
                val before = requireNotNull(current) { "Create a skeleton before moving joints" }
                val id = request.reqString("bone_id")
                require(before.bone(id) != null) { "Bone not found: $id" }
                val end = BoneEnd.valueOf(request.reqString("end").uppercase())
                val point = request.reqArray("point")
                before.withJointMoved(id, end, point[0].jsonPrimitive.float, point[1].jsonPrimitive.float)
            }
            "bind" -> {
                val before = requireNotNull(current) { "Create a skeleton before binding meshes" }
                before.withDrawableBound(request.reqString("drawable_id"), request.optString("bone_id"))
            }
            "remove" -> {
                val before = requireNotNull(current) { "Create a skeleton before removing bones" }
                val id = request.reqString("bone_id")
                val bone = requireNotNull(before.bone(id)) { "Bone not found: $id" }
                require(bone.role.limb) { "Body and anchor bones cannot be removed" }
                before.withoutBone(id)
            }
            else -> error("Unknown skeleton mode: $mode")
        }
        return SkeletonDraftEdits.validated(spec)
    }

    fun motion(
        current: List<MotionClip>,
        request: JsonObject,
        ranges: Map<String, ClosedFloatingPointRange<Float>>,
        skeleton: SkeletonSpec?,
        presets: Map<String, MotionPresetSettings> = emptyMap(),
        /** The values keys may hold: [ranges], widened for repeating parameters. */
        limits: Map<String, ClosedFloatingPointRange<Float>> = ranges,
        parameters: List<io.github.psd2live.rig.model.Parameter> = emptyList(),
        renames: Map<String, String> = emptyMap(),
        reserveBuiltinNames: Boolean = true,
    ): List<MotionClip> {
        val mode = request.reqString("mode")
        val next = when (mode) {
            "create" -> {
                val id = request.optString("id") ?: MotionClips.newId(current)
                require(current.none { it.id == id }) { "Motion ID already exists" }
                val builtin = request.optString("from_builtin")
                require(builtin == null || builtin in MotionClips.BUILTIN_NAMES) { "Unknown generated motion" }
                val source = builtin?.let { MotionClips.overrideOf(current, it) ?: MotionPresets.clip(id, it, skeleton,
                    (presets[it] ?: MotionPresetSettings()).copy(deleted = false), renames) }
                val name = request.optString("name") ?: builtin ?: "New motion"
                val clip = source?.copy(id = id, name = MotionClips.uniqueName(current, name), builtin = null, enabled = true, fileStem = null)
                    ?: MotionClip(id, MotionClips.uniqueName(current, name))
                current + clip
            }
            "duplicate" -> {
                val source = requireClip(current, request.reqString("id"))
                val id = request.optString("new_id") ?: MotionClips.newId(current)
                require(current.none { it.id == id }) { "Motion ID already exists" }
                current + source.copy(id = id, name = MotionClips.uniqueName(current, source.name), builtin = null, fileStem = null)
            }
            "rename" -> {
                val source = requireClip(current, request.reqString("id"))
                require(source.builtin == null) { "Generated motion names cannot be changed" }
                val name = request.reqString("name").trim()
                require(name.isNotEmpty() && name.none(Char::isISOControl)) { "Invalid motion name" }
                current.map { if (it.id == source.id) it.copy(name = MotionClips.uniqueName(current.filterNot { other -> other.id == source.id }, name)) else it }
            }
            "properties" -> {
                val source = requireClip(current, request.reqString("id"))
                require(listOf("loop", "duration", "fps", "fade_in", "fade_out", "enabled").any { it in request }) { "Provide a motion property" }
                val duration = request.optFloat("duration") ?: source.duration
                val updated = source.copy(loop = request.optBoolOrNull("loop") ?: source.loop,
                    duration = duration, fps = request.optFloat("fps") ?: source.fps,
                    fadeIn = request.optFloat("fade_in") ?: source.fadeIn,
                    fadeOut = request.optFloat("fade_out") ?: source.fadeOut,
                    enabled = request.optBoolOrNull("enabled") ?: source.enabled)
                    .let { if (duration != source.duration) MotionKeyEdits.withDuration(it.copy(duration = source.duration), duration) else it }
                current.map { if (it.id == source.id) updated else it }
            }
            "put" -> {
                val fields = request.reqObject("clip")
                val parsed = MotionClips.fromJson(fields)
                val clip = if ("file" in fields) parsed else parsed.copy(fileStem = current.singleOrNull { it.id == parsed.id }?.fileStem)
                current.filterNot { it.id == clip.id } + clip
            }
            "delete" -> {
                val id = request.reqString("id")
                require(current.any { it.id == id }) { "Motion not found: $id" }
                current.filterNot { it.id == id }
            }
            "seed_builtin" -> {
                val name = request.reqString("builtin")
                require(name in MotionClips.BUILTIN_NAMES) { "Unknown built-in motion: $name" }
                if (current.any { it.builtin == name }) current else {
                    val tracks = MotionClips.builtinTracks(name, skeleton)
                    require(tracks.isNotEmpty()) {
                        // Every built-in but Blink, Nod and Shake moves bones.
                        if (skeleton == null || skeleton.bones.isEmpty() || !skeleton.enabled)
                            "Built-in motion $name moves the skeleton, and this model has none enabled; create one first with skeleton_auto"
                        else "Built-in motion $name has no tracks for this model: its skeleton lacks the bones $name moves"
                    }
                    current + MotionClips.fromTracks(
                        id = request.optString("id") ?: MotionClips.newId(current),
                        name = name, builtin = name, loop = MotionClips.isLoopBuiltin(name), tracks = tracks,
                        duration = MotionClips.builtinDuration(name, tracks),
                    )
                }
            }
            "set_key" -> {
                val clip = requireClip(current, request.reqString("id"))
                val parameter = request.reqString("parameter")
                val key = parseKey(request.reqObject("key"))
                val curve = clip.curve(parameter)
                val replacement = MotionCurve(parameter, MotionClips.normalized(curve?.keys.orEmpty() + key))
                val updated = clip.copy(curves = if (curve == null) clip.curves + replacement
                    else clip.curves.map { if (it.parameterId == parameter) replacement else it })
                current.map { if (it.id == clip.id) updated else it }
            }
            "delete_key" -> {
                val clip = requireClip(current, request.reqString("id"))
                val parameter = request.reqString("parameter")
                val time = request.reqFloat("time")
                val curve = requireNotNull(clip.curve(parameter)) { "Motion curve not found: $parameter" }
                require(curve.keys.any { abs(it.time - time) < MotionClips.TIME_EPSILON }) { "Motion key not found at $time" }
                val kept = curve.keys.filterNot { abs(it.time - time) < MotionClips.TIME_EPSILON }
                val updated = clip.copy(curves = clip.curves.filterNot { it.parameterId == parameter } +
                    if (kept.isEmpty()) emptyList() else listOf(MotionCurve(parameter, kept)))
                current.map { if (it.id == clip.id) updated else it }
            }
            "set_event" -> {
                val clip = requireClip(current, request.reqString("id"))
                val event = MotionEvent(request.reqFloat("time"), request.reqString("value"))
                require(event.value.isNotEmpty()) { "An event needs a value" }
                require(event.time <= clip.duration + MotionClips.TIME_EPSILON) { "Event time must lie within the clip" }
                // Moving an event takes it from its old time first; one at the new time is replaced.
                val from = request.optFloat("from_time")
                require(from == null || clip.events.any { abs(it.time - from) < MotionClips.TIME_EPSILON }) { "Motion event not found at $from" }
                val kept = if (from == null) clip.events else clip.events.filterNot { abs(it.time - from) < MotionClips.TIME_EPSILON }
                current.map { if (it.id == clip.id) clip.copy(events = MotionClips.normalizedEvents(kept + event.copy(time = event.time.coerceAtMost(clip.duration)))) else it }
            }
            "delete_event" -> {
                val clip = requireClip(current, request.reqString("id"))
                val time = request.reqFloat("time")
                require(clip.events.any { abs(it.time - time) < MotionClips.TIME_EPSILON }) { "Motion event not found at $time" }
                current.map { if (it.id == clip.id) clip.copy(events = clip.events.filterNot { e -> abs(e.time - time) < MotionClips.TIME_EPSILON }) else it }
            }
            "remove_curve" -> {
                val clip = requireClip(current, request.reqString("id"))
                val parameter = request.reqString("parameter")
                require(clip.curve(parameter) != null) { "Motion curve not found: $parameter" }
                current.map { if (it.id == clip.id) clip.copy(curves = clip.curves.filterNot { c -> c.parameterId == parameter }) else it }
            }
            "pose", "move_keys", "delete_keys", "paste_keys", "replace_keys" -> {
                val clip = requireClip(current, request.reqString("id"))
                val selection = request.optArray("selection").orEmpty().mapTo(linkedSetOf()) {
                    val key = it.jsonObject
                    MotionKeyRef(key.reqString("parameter"), key.reqFloat("time"))
                }
                require(selection.all { ref -> clip.curve(ref.parameterId)?.keys?.any(ref::matches) == true }) { "Motion selection contains a missing key" }
                val next = when (mode) {
                    "pose" -> MotionKeyEdits.pose(clip, request.reqObject("values").mapValues { it.value.jsonPrimitive.float },
                        request.reqFloat("time"))
                    "move_keys" -> MotionKeyEdits.move(clip, selection, request.reqFloat("dt"),
                        request.optFloat("dv") ?: 0f, ranges, request.optBool("normalized"), limits).first
                    "delete_keys" -> MotionKeyEdits.delete(clip, selection)
                    "paste_keys" -> MotionKeyEdits.paste(clip, request.reqArray("keys").map {
                        val key = it.jsonObject; key.reqString("parameter") to parseKey(key.reqObject("key"))
                    }, request.reqFloat("time")).first
                    else -> {
                        val replacements = request.reqArray("keys").map {
                            val input = it.jsonObject
                            MotionKeyRef(input.reqString("parameter"), input.reqFloat("from_time")) to parseKey(input.reqObject("key"))
                        }
                        require(replacements.map { it.first }.distinct().size == replacements.size) { "Duplicate key replacements" }
                        require(replacements.all { (ref, _) -> clip.curve(ref.parameterId)?.keys?.any(ref::matches) == true }) { "Missing key replacement" }
                        MotionKeyEdits.mapKeys(clip, replacements.mapTo(linkedSetOf()) { it.first }) { parameter, key ->
                            replacements.first { (ref, _) -> ref.parameterId == parameter && ref.matches(key) }.second
                        }
                    }
                }
                current.map { if (it.id == clip.id) next else it }
            }
            "close_loop" -> {
                val clip = requireClip(current, request.reqString("id"))
                val chosen = request.optStringList("parameters")?.toCollection(LinkedHashSet())
                chosen?.forEach { require(clip.curve(it) != null) { "Motion curve not found: $it" } }
                val closed = io.github.psd2live.core.MotionLoops.closeLoop(clip, parameters, chosen)
                current.map { if (it.id == clip.id) closed else it }
            }
            else -> error("Unknown motion mode: $mode")
        }
        return validated(next, limits, reserveBuiltinNames)
    }

    /** Generated-motion knobs and lifecycle share the same candidate as timeline edits. */
    fun preset(document: io.github.psd2live.project.WorkspaceDocument, request: JsonObject): io.github.psd2live.project.WorkspaceDocument {
        val name = request.reqString("builtin")
        require(name in MotionClips.BUILTIN_NAMES) { "Unknown generated motion: $name" }
        val existing = document.rigEdits.motionPresets[name] ?: MotionPresetSettings()
        val action = request.reqString("action")
        val next = when (action) {
            "update" -> {
                val values = request.optObject("values").orEmpty().mapValues { it.value.jsonPrimitive.float }
                val knobs = MotionPresets.knobs(name).associateBy { it.id }
                require(values.all { (id, value) -> knobs[id]?.let { value.isFinite() && value in it.min..it.max } == true }) { "Unknown or out-of-range motion knob" }
                existing.copy(values = (existing.values + values).filter { (id, value) -> value != knobs.getValue(id).default },
                    disabled = request.optBoolOrNull("disabled") ?: existing.disabled)
            }
            "reset" -> existing.copy(values = emptyMap())
            "delete" -> MotionPresetSettings(deleted = true)
            "restore" -> MotionPresetSettings()
            else -> error("Unknown preset action")
        }
        val presets = (document.rigEdits.motionPresets + (name to next)).filterValues { !it.isDefault }
        val clips = if (action in setOf("reset", "delete")) document.rigEdits.motionClips.filterNot { it.builtin == name }
            else document.rigEdits.motionClips
        return document.copy(rigEdits = document.rigEdits.copy(motionPresets = presets, motionClips = clips))
    }

    /**
     * [next] once every clip is known to fit the model's parameters and the limits a request may not pass. [ranges] are
     * the values a key may hold ([io.github.psd2live.core.MotionLoops.keyLimits]).
     */
    fun validated(next: List<MotionClip>, ranges: Map<String, ClosedFloatingPointRange<Float>>, reserveBuiltinNames: Boolean = true): List<MotionClip> {
        require(next.map { it.id }.distinct().size == next.size) { "Duplicate motion IDs" }
        require(next.mapNotNull { it.builtin }.distinct().size == next.count { it.builtin != null }) { "Duplicate built-in override" }
        require(next.map { it.name.lowercase() }.distinct().size == next.size) { "Duplicate motion names" }
        next.forEach { clip ->
            require(clip.builtin == null || clip.builtin in MotionClips.BUILTIN_NAMES) { "Unknown built-in override: ${clip.builtin}" }
            require(!reserveBuiltinNames || clip.builtin != null || MotionClips.BUILTIN_NAMES.none { it.equals(clip.name, ignoreCase = true) }) {
                "Custom motion name conflicts with a generated motion: ${clip.name}"
            }
            require(clip.curves.size <= 256) { "A motion may contain at most 256 curves" }
            clip.curves.forEach { curve ->
                val range = requireNotNull(ranges[curve.parameterId]) { "Unknown motion parameter: ${curve.parameterId}" }
                require(curve.keys.size <= 4096) { "A motion curve may contain at most 4096 keys" }
                require(curve.keys.all { it.time in 0f..clip.duration && it.value in range }) {
                    "Motion keys for ${curve.parameterId} must lie within the clip and parameter ranges"
                }
                require(curve.keys.all { it.outHandle.x in 0f..1f && it.inHandle.x in 0f..1f }) {
                    "Motion handle time fractions must be between 0 and 1"
                }
            }
        }
        return next
    }

    private fun requireClip(clips: List<MotionClip>, id: String): MotionClip =
        requireNotNull(clips.firstOrNull { it.id == id }) { "Motion not found: $id" }

    private fun parseKey(value: JsonObject): MotionKey {
        fun handle(name: String) = value.optArray(name)?.let { MotionHandle(it[0].jsonPrimitive.float, it[1].jsonPrimitive.float) }
            ?: MotionHandle()
        val interpolation = value.optString("interpolation")?.let(MotionInterpolation::valueOf)
            ?: MotionInterpolation.BEZIER
        return MotionKey(value.reqFloat("time"), value.reqFloat("value"),
            interpolation, handle("out"), handle("in"))
    }
}

/** Pure JSON schema & intent decoder for immediate-mode `skeleton_patch` operations (no session wall). */
object WorkspaceSkeletonPatchCodec {
    private val s = WorkspaceResultSchema
    private val bones = s.array(s.handle(), 1, SkeletonDraftEdits.MAX_BONES)
    private fun intent(kind: String, fields: Map<String, JsonObject> = emptyMap(), required: Set<String> = fields.keys) =
        s.obj(fields + ("kind" to s.constant(kind)), required + "kind")
    private val transferFields = mapOf(
        "source_id" to s.handle(),
        "target_id" to s.handle(),
        "mode" to s.choices(*io.github.psd2live.core.SkeletonWeightTransferMode.entries.map { it.name }.toTypedArray()),
        "tolerance" to s.number(0, 4096),
        "mirror" to s.boolean(),
        "mapping" to s.dictionary(s.handle()),
    )
    val intents = s.union(
        listOf(
            intent("transform", mapOf("bone_ids" to bones, "dx" to s.number(), "dy" to s.number(), "degrees" to s.number(-3600, 3600),
                "scale" to schemaNumber(exclusiveMinimum = 0.0, maximum = 1000.0),
                "descendants" to s.boolean(), "symmetric" to s.boolean()), setOf("bone_ids")),
            intent("move_joint", mapOf("bone_id" to s.handle(), "end" to s.choices("head", "tail"), "point" to s.vector(2),
                "symmetric" to s.boolean()), setOf("bone_id", "end", "point")),
            intent("duplicate", mapOf("bone_ids" to bones, "descendants" to s.boolean(), "transfer_bindings" to s.boolean(),
                "mirror" to s.boolean(), "suffix" to s.string()), setOf("bone_ids")),
            intent("subdivide", mapOf("bone_id" to s.handle(), "segments" to s.integer(2, 16))),
            intent("dissolve", mapOf("bone_id" to s.handle())),
            intent("chain", mapOf("role" to s.choices(io.github.psd2live.document.BoneRole.TAIL.name, io.github.psd2live.document.BoneRole.WING.name), "enabled" to s.boolean())),
            intent("create_bone", mapOf("head" to s.vector(2), "tail" to s.vector(2), "parent_id" to s.handle()), setOf("head", "tail")),
            intent("remove_bone", mapOf("bone_id" to s.handle())),
            intent("rename", mapOf("bone_id" to s.handle(), "name" to s.handle())),
            intent("parent", mapOf("bone_id" to s.handle(), "parent_id" to s.handle(), "connect" to s.boolean()), setOf("bone_id")),
            intent("blend_width", mapOf("bone_id" to s.handle(), "width" to s.number(0)), setOf("bone_id")),
            intent("flex", mapOf("bone_ids" to bones, "enabled" to s.boolean())),
            intent("straighten", mapOf("bone_id" to s.handle(), "enabled" to s.boolean(), "pose_name" to s.string()), setOf("bone_id")),
            intent("limits", mapOf("bone_id" to s.handle(), "min" to s.number(-180, 0), "max" to s.number(0, 180))),
            intent("ik", mapOf("bone_id" to s.handle(), "settings" to s.obj(mapOf("chainLength" to s.integer(1, 32),
                "iterations" to s.integer(1, 256), "tolerancePx" to s.number(0.001, 10), "bendDirection" to s.integer(-1, 1)), emptySet()))),
            intent("bind", mapOf("drawable_ids" to schemaArray(s.handle(), 1, 256, uniqueItems = true),
                "bone_id" to s.handle()), setOf("drawable_ids")),
            intent("symmetry_axis", mapOf("x" to s.number())),
            intent("enabled", mapOf("enabled" to s.boolean())),
            intent("paint_weights", mapOf("drawable_id" to s.handle(), "bone_id" to s.handle(), "points" to s.array(s.vector(2), 1, 512),
                "radius" to schemaNumber(exclusiveMinimum = 0.0, maximum = 4096.0),
                "strength" to s.number(0, 1), "mode" to s.choices(*io.github.psd2live.core.SkeletonWeightBrushMode.entries.map { it.name }.toTypedArray()),
                "replace_value" to s.number(0, 1)), setOf("drawable_id", "bone_id", "points", "radius", "strength", "mode")),
            intent("cleanup_weights", mapOf("drawable_id" to s.handle(), "influences" to s.integer(1, 2), "cutoff" to s.number(0, 1)), setOf("drawable_id")),
            intent("clear_weights", mapOf("drawable_id" to s.handle())),
            intent("transfer_weights", transferFields, setOf("source_id", "target_id", "mode")),
        ),
    )

    fun parse(input: JsonObject): io.github.psd2live.core.SkeletonDraftIntent {
        fun point(key: String) = input.reqArray(key).let { it[0].jsonPrimitive.float to it[1].jsonPrimitive.float }
        fun ids(key: String) = input.reqStringList(key).toCollection(linkedSetOf())
        return when (val kind = input.reqString("kind")) {
            "transform" -> io.github.psd2live.core.SkeletonDraftIntent.Transform(ids("bone_ids"), input.optFloat("dx") ?: 0f,
                input.optFloat("dy") ?: 0f, input.optFloat("degrees") ?: 0f,
                input.optFloat("scale") ?: 1f, input.optBool("descendants"), input.optBool("symmetric"))
            "move_joint" -> point("point").let { (x, y) ->
                io.github.psd2live.core.SkeletonDraftIntent.MoveJoint(input.reqString("bone_id"), BoneEnd.valueOf(input.reqString("end").uppercase()), x, y, input.optBool("symmetric"))
            }
            "duplicate" -> io.github.psd2live.core.SkeletonDraftIntent.Duplicate(ids("bone_ids"), input.optBool("descendants"), input.optBool("transfer_bindings"), input.optBool("mirror"),
                input.optString("suffix"))
            "subdivide" -> io.github.psd2live.core.SkeletonDraftIntent.Subdivide(input.reqString("bone_id"), input.reqInt("segments"))
            "dissolve" -> io.github.psd2live.core.SkeletonDraftIntent.Dissolve(input.reqString("bone_id"))
            "chain" -> io.github.psd2live.core.SkeletonDraftIntent.OptionalChain(io.github.psd2live.document.BoneRole.valueOf(input.reqString("role")), input.optBool("enabled"))
            "create_bone" -> point("head").let { (hx, hy) -> point("tail").let { (tx, ty) ->
                io.github.psd2live.core.SkeletonDraftIntent.CreateBone(hx, hy, tx, ty, input.optString("parent_id"))
            } }
            "remove_bone" -> io.github.psd2live.core.SkeletonDraftIntent.RemoveBone(input.reqString("bone_id"))
            "rename" -> io.github.psd2live.core.SkeletonDraftIntent.Rename(input.reqString("bone_id"), input.reqString("name"))
            "parent" -> io.github.psd2live.core.SkeletonDraftIntent.Parent(input.reqString("bone_id"), input.optString("parent_id"), input.optBool("connect"))
            "blend_width" -> io.github.psd2live.core.SkeletonDraftIntent.BlendWidth(input.reqString("bone_id"), input.optFloat("width"))
            "flex" -> io.github.psd2live.core.SkeletonDraftIntent.Flex(ids("bone_ids"), input.optBool("enabled"))
            "straighten" -> io.github.psd2live.core.SkeletonDraftIntent.Straighten(input.reqString("bone_id"), input.optBool("enabled", default = true),
                input.optString("pose_name"))
            "limits" -> io.github.psd2live.core.SkeletonDraftIntent.Limits(input.reqString("bone_id"), input.reqFloat("min"), input.reqFloat("max"))
            "ik" -> io.github.psd2live.core.SkeletonDraftIntent.Ik(input.reqString("bone_id"), io.github.psd2live.document.SkeletonIkSettings.fromJson(input.reqObject("settings")))
            "bind" -> io.github.psd2live.core.SkeletonDraftIntent.Bind(ids("drawable_ids"), input.optString("bone_id"))
            "symmetry_axis" -> io.github.psd2live.core.SkeletonDraftIntent.SymmetryAxis(input.reqFloat("x"))
            "enabled" -> io.github.psd2live.core.SkeletonDraftIntent.Enabled(input.optBool("enabled"))
            "paint_weights" -> io.github.psd2live.core.SkeletonDraftIntent.PaintWeights(input.reqString("drawable_id"), input.reqString("bone_id"),
                input.reqArray("points").map { p -> p.jsonArray.let { it[0].jsonPrimitive.float to it[1].jsonPrimitive.float } },
                input.reqFloat("radius"), input.reqFloat("strength"), io.github.psd2live.core.SkeletonWeightBrushMode.valueOf(input.reqString("mode")),
                input.optFloat("replace_value") ?: 1f)
            "cleanup_weights" -> io.github.psd2live.core.SkeletonDraftIntent.CleanupWeights(input.reqString("drawable_id"), input.optInt("influences") ?: 2,
                input.optFloat("cutoff") ?: 0.001f)
            "clear_weights" -> io.github.psd2live.core.SkeletonDraftIntent.ClearWeights(input.reqString("drawable_id"))
            "transfer_weights" -> io.github.psd2live.core.SkeletonDraftIntent.TransferWeights(
                input.reqString("source_id"), input.reqString("target_id"), io.github.psd2live.core.SkeletonWeightTransferMode.valueOf(input.reqString("mode")),
                input.optFloat("tolerance") ?: 10f, input.optBool("mirror"),
                input.optObject("mapping").orEmpty().mapValues { it.value.jsonPrimitive.content },
            )
            else -> throw IllegalArgumentException("Unknown skeleton patch edit: $kind")
        }
    }
}
