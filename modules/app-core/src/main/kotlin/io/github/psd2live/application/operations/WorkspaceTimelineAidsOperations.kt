/** Operations, codecs, and ID helpers for motion editor timeline aids and canvas ruler guides. */
package io.github.psd2live.application

import io.github.psd2live.project.CanvasGuide
import io.github.psd2live.project.TimelineAids
import io.github.psd2live.project.TimelineAidsCodec
import io.github.psd2live.project.TimelineAidsEdit
import io.github.psd2live.project.TimelineAidsEdits
import io.github.psd2live.project.TimelineMarker
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The motion editor's timeline aids: parameter bookmarks, and per motion shy tracks, frozen tracks and markers. They
 * are saved project data on the auxiliary CAS - no rig history node, no export - shared by the editor and agents.
 */
fun registerTimelineAidsOperations(registry: WorkspaceOperationRegistry, port: WorkspaceAuxiliaryPort) {
    fun register(id: String, description: String, fields: Map<String, JsonObject>, required: List<String>,
                 kind: WorkspaceOperationKind = WorkspaceOperationKind.SESSION, action: (JsonObject) -> JsonObject) {
        val schema = WorkspaceResultSchema.obj(fields, required.toSet())
        registry.register(WorkspaceOperationDefinition(id, description, schema, kind,
            resultSchema = WorkspaceTimelineAidsResultSchemas.forOperation(id))) { request, _ -> WorkspaceOperationOutput(action(request)) }
    }
    fun WorkspaceAuxiliarySnapshot.result() = buildJsonObject {
        put("project_id", projectId); put("state", state); put("history_node_id", historyNodeId)
    }
    fun edit(request: JsonObject, edit: TimelineAidsEdit) =
        port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.EditTimeline(edit))

    register("timeline_aids_get", "Read the motion editor's timeline aids: bookmarked parameters, and for each motion (by editor clip ID - a generated motion is preset:<Name>) its shy tracks, frozen tracks with the value they hold, and markers. clip_id narrows clips to one motion.",
        mapOf("clip_id" to schemaNonEmptyString()), emptyList(), WorkspaceOperationKind.QUERY) { request ->
        val captured = port.savedProjectData()
        val aids = captured.data.timelineAids.let { all ->
            request.optString("clip_id")?.let { id -> all.copy(clips = all.clips.filterKeys { it == id }) } ?: all
        }
        JsonObject(captured.result() + TimelineAidsCodec.encode(aids))
    }
    register("timeline_bookmark_set", "Bookmark a parameter, or remove its bookmark. Bookmarked parameters lead the motion editor's track picker and can be the only tracks it shows. Saved with the project; no history node.",
        mapOf("state" to schemaNonEmptyString(), "parameter" to schemaNonEmptyString(), "bookmarked" to schemaBool()), listOf("state", "parameter", "bookmarked")) { request ->
        edit(request, TimelineAidsEdit.Bookmark(request.reqString("parameter"), request.reqBool("bookmarked"))).result()
    }
    register("timeline_shy_set", "Mark a motion's track shy, or not: the editor hides shy tracks while Hide shy is on. The track still plays and exports. Saved with the project; no history node.",
        mapOf("state" to schemaNonEmptyString(), "clip_id" to schemaNonEmptyString(), "parameter" to schemaNonEmptyString(), "shy" to schemaBool()), listOf("state", "clip_id", "parameter", "shy")) { request ->
        edit(request, TimelineAidsEdit.Shy(request.reqString("clip_id"), request.reqString("parameter"), request.reqBool("shy"))).result()
    }
    register("timeline_freeze_set", "Freeze a motion's track at value, or thaw it (frozen=false). While frozen, playing or scrubbing that motion in the editor holds the parameter at the value and the editor locks the track's keys; the keys themselves and the export are unchanged. value is required to freeze and must lie in the parameter's range (any finite value for a repeating parameter). Saved with the project; no history node.",
        mapOf("state" to schemaNonEmptyString(), "clip_id" to schemaNonEmptyString(), "parameter" to schemaNonEmptyString(), "frozen" to schemaBool(), "value" to schemaNumber()),
        listOf("state", "clip_id", "parameter", "frozen")) { request ->
        val frozen = request.reqBool("frozen")
        val value = request.optFloat("value")
        require(!frozen || value != null) { "value is required to freeze a track" }
        edit(request, TimelineAidsEdit.Freeze(request.reqString("clip_id"), request.reqString("parameter"), if (frozen) value else null)).result()
    }
    register("timeline_marker_put", "Add a marker to a motion's timeline, or replace the one with id: a time in seconds, an optional one-line label (at most 64 characters) and colour 0..7. Without id the marker gets the next marker_<n>. Markers are cues for timing; they are not motion3 events and never export. Saved with the project; no history node.",
        mapOf("state" to schemaNonEmptyString(), "clip_id" to schemaNonEmptyString(), "id" to schemaNonEmptyString(), "time" to WorkspaceResultSchema.number(0),
            "label" to schemaString(maxLength = TimelineAidsEdits.MAX_LABEL),
            "color" to schemaInt(minimum = 0, maximum = TimelineAidsEdits.COLORS - 1)),
        listOf("state", "clip_id", "time")) { request ->
        val clipId = request.reqString("clip_id")
        val id = request.optString("id") ?: TimelineAidsEdits.nextMarkerId(port.savedProjectData().data.timelineAids.clip(clipId))
        val marker = TimelineMarker(id, request.reqFloat("time"), request.optString("label").orEmpty(), request.optInt("color") ?: 0)
        val next = edit(request, TimelineAidsEdit.PutMarker(clipId, marker))
        val stored = next.data.timelineAids.clip(clipId).markers.single { it.id == id }
        JsonObject(next.result() + ("marker" to buildJsonObject {
            put("id", stored.id); put("time", stored.time); put("label", stored.label); put("color", stored.color)
        }))
    }
    register("canvas_guides_get", "Read the edit canvases' ruler guides: each with its id, axis (x: a vertical line at x = position, y: a horizontal one at y = position) and position in canvas pixels. Drawing help only; the rig and its exports never see them.",
        emptyMap(), emptyList(), WorkspaceOperationKind.QUERY) { _ ->
        val captured = port.savedProjectData()
        JsonObject(captured.result() + ("guides" to WorkspaceCanvasGuides.encode(captured.data.canvasGuides)))
    }
    register("canvas_guides_set", "Replace the edit canvases' ruler guides (empty clears them), as dragging, adding or clearing guides on the rulers does: each {axis: x or y, position in canvas pixels, optional id}; a guide without id gets the next guide_<n>. At most ${WorkspaceAuxiliaryEdits.MAX_CANVAS_GUIDES}. Canvas snapping uses them. Saved with the project; no history node.",
        mapOf("state" to schemaNonEmptyString(), "guides" to schemaArray(schemaObject(required = listOf("axis", "position")) {
            put("id", schemaNonEmptyString())
            put("axis", schemaEnum(listOf("x", "y")))
            put("position", schemaNumber())
        }, maxItems = WorkspaceAuxiliaryEdits.MAX_CANVAS_GUIDES)), listOf("state", "guides")) { request ->
        val next = port.editSavedProjectData(request.reqString("state"), WorkspaceAuxiliaryEdit.SetCanvasGuides(
            WorkspaceCanvasGuides.decode(request.reqArray("guides"))))
        JsonObject(next.result() + ("guides" to WorkspaceCanvasGuides.encode(next.data.canvasGuides)))
    }
    register("timeline_marker_delete", "Delete a motion's timeline marker. Saved with the project; no history node.",
        mapOf("state" to schemaNonEmptyString(), "clip_id" to schemaNonEmptyString(), "id" to schemaNonEmptyString()), listOf("state", "clip_id", "id")) { request ->
        edit(request, TimelineAidsEdit.DeleteMarker(request.reqString("clip_id"), request.reqString("id"))).result()
    }
}

/** Ruler guides as agents read and write them: a vertical guide is axis x, as the project stores it. */
object WorkspaceCanvasGuides {
    fun encode(guides: List<CanvasGuide>) = JsonArray(guides.map { guide -> buildJsonObject {
        put("id", guide.id); put("axis", if (guide.vertical) "x" else "y"); put("position", guide.position)
    } })

    /** [items] as guides, those without an id numbered after the highest guide_<n> given. */
    fun decode(items: JsonArray): List<CanvasGuide> {
        val given = items.mapNotNull { it.jsonObject.optString("id") }
        var next = (given.filter { it.startsWith("guide_") }.mapNotNull { it.removePrefix("guide_").toIntOrNull() }.maxOrNull() ?: 0) + 1
        return items.map { item ->
            val guide = item.jsonObject
            val id = guide.optString("id") ?: generateSequence { "guide_${next++}" }.first { it !in given }
            CanvasGuide(id, guide.reqString("axis") == "x", guide.reqFloat("position"))
        }
    }
}

object WorkspaceTimelineAidsResultSchemas {
    private val s = WorkspaceResultSchema
    private val marker = s.obj(mapOf("id" to s.handle(), "time" to s.number(0), "label" to s.string(),
        "color" to s.integer(0, TimelineAidsEdits.COLORS - 1)))
    private val clip = s.obj(mapOf("shy" to s.array(s.handle()), "frozen" to s.dictionary(s.number()), "markers" to s.array(marker)))

    fun forOperation(id: String): JsonObject = when (id) {
        "timeline_aids_get" -> s.obj(s.identity + mapOf("bookmarks" to s.array(s.handle()), "clips" to s.dictionary(clip)))
        "timeline_marker_put" -> s.obj(s.identity + ("marker" to marker))
        "canvas_guides_get", "canvas_guides_set" -> s.obj(s.identity + ("guides" to s.array(s.obj(mapOf("id" to s.handle(),
            "axis" to s.choices("x", "y"), "position" to s.number())), 0, WorkspaceAuxiliaryEdits.MAX_CANVAS_GUIDES)))
        "timeline_bookmark_set", "timeline_shy_set", "timeline_freeze_set", "timeline_marker_delete" -> s.obj(s.identity)
        else -> error("Timeline aid operation has no result schema: $id")
    }
}

/**
 * New motion IDs chosen before an edit is recorded, so replay reads them from the request: a deleted motion's ID
 * stays taken while its timeline aids remain, and a new motion never inherits its frozen, shy or marked tracks.
 */
object WorkspaceMotionIds {
    private val fields = mapOf("motion_create" to "id", "motion_duplicate" to "new_id", "motion_seed_builtin" to "id")

    fun chosen(edit: WorkspaceDocumentOperation, clips: List<io.github.psd2live.algorithms.motion.MotionClip>, aids: TimelineAids) =
        chosen(listOf(edit), clips, aids).single()

    fun chosen(edits: List<WorkspaceDocumentOperation>, clips: List<io.github.psd2live.algorithms.motion.MotionClip>, aids: TimelineAids):
        List<WorkspaceDocumentOperation> {
        if (edits.none { it.operation in fields }) return edits
        val reserved = HashSet(aids.clips.keys)
        return edits.map { edit ->
            val field = fields[edit.operation] ?: return@map edit
            edit.request[field]?.let { reserved += it.jsonPrimitive.content; return@map edit }
            val id = io.github.psd2live.core.MotionClips.newId(clips, reserved).also { reserved += it }
            edit.copy(request = JsonObject(edit.request + (field to JsonPrimitive(id))))
        }
    }
}
