package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.psd2live.core.*
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.*
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.transform
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.edit.MeshShapes
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.eval.*
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import kotlin.math.*
import io.github.psd2live.ui.CanvasEditor.KeyformClip
import io.github.psd2live.ui.CanvasEditor.KeyformMirrorAction
import io.github.psd2live.ui.CanvasEditor.KeyformMirrorPlan
import io.github.psd2live.ui.CanvasEditor.KeyformPasteOptions
import io.github.psd2live.ui.CanvasEditor.KeyformToolAction

internal fun CanvasEditor.coordinate(t: CanvasTarget) = canvasDeformationCoordinate(model, t.geometry.axes, pose, deformationParameters)

/** Only structural mesh editing moves UVs; deformation writes the current pose. */
internal fun CanvasEditor.geometryCommand(t: CanvasTarget, points: FloatArray, ctrl: Boolean = false) =
    canvasGeometryCommand(hierarchyMode, t.kind, t.id, coordinate(t), points, ctrl)

internal fun CanvasEditor.applyGeometryCommandDirect(
    source: PuppetModel,
    t: CanvasTarget,
    points: FloatArray,
    ctrl: Boolean = false,
    keepScale: Boolean = false,
) : PuppetModel = applyCanvasGeometryCommandDirect(
    model = source,
    mode = hierarchyMode,
    kind = t.kind,
    id = t.id,
    coordinate = coordinate(t),
    points = points,
    ctrl = ctrl,
    keepScale = keepScale,
)

internal fun CanvasEditor.commitImpl(command: JsonObject) {
    commitBatch(listOf(command))
}

/** The layers a Select-mode box drag moves as wholes, and the canvas transform it applies to all of them. */
internal class LayerMove(val layerIds: List<String>, val transform: io.github.psd2live.document.LayerTransform)

internal class PendingLayerMoveArgs(
    val targets: List<CanvasTarget>,
    val worlds: List<FloatArray>,
    val movedSets: List<Set<Int>>,
)

/**
 * The whole-layer move a box drag makes, or null when it moves anything else: every mesh of each layer it touches,
 * all their points, at rest. Such a drag is a [io.github.psd2live.application.WorkspaceLayerTransform] - the meshes
 * move and the layer remembers where its pixels now show, so painting follows - rather than a bare mesh edit.
 */
internal fun CanvasEditor.wholeLayerTransform(targets: List<CanvasTarget>, worlds: List<FloatArray>, movedSets: List<Set<Int>>) : LayerMove? {
    if (targets.isEmpty() || targets.any { it.kind != "mesh" }) return null
    if (targets.indices.any { movedSets[it].size != targets[it].count || targets[it].count < 3 }) return null
    val model = state.previewModel ?: return null
    val atRest = model.rig.puppet.parameters.all { p -> abs((pose[p.id.raw] ?: p.default) - p.default) < 1e-4f }
    if (!atRest) return null
    val layerOf = model.rig.layerIdByDrawableId
    val layers = targets.map { layerOf[it.id] ?: return null }.distinct()
    val sourceLayerIds = model.analysis.source.layers.mapTo(HashSet()) { it.id.raw }
    if (layers.any { it !in sourceLayerIds }) return null
    val ids = targets.mapTo(HashSet()) { it.id }
    if (layers.any { layer -> layerOf.any { (mesh, owner) -> owner == layer && mesh !in ids } }) return null
    // Canvas points (y down) before and after the drag, fitted with one affine map without boxing.
    var totalFloats = 0
    for (item in targets) totalFloats += item.geometry.points.size
    val before = FloatArray(totalFloats)
    val after = FloatArray(totalFloats)
    var out = 0
    for (index in targets.indices) {
        val item = targets[index]
        val start = item.mapping.localToWorld(item.geometry.points)
        val end = worlds[index]
        var i = 0
        while (i + 1 < start.size) {
            before[out] = start[i]
            before[out + 1] = -start[i + 1]
            after[out] = end[i]
            after[out + 1] = -end[i + 1]
            out += 2
            i += 2
        }
    }
    val fit = io.github.psd2live.core.AffineFit.fit(before, after) ?: return null
    val transform = runCatching { io.github.psd2live.document.LayerTransform.of(fit.toList()) }.getOrNull() ?: return null
    return LayerMove(layers, transform)
}

/** Commits a whole-layer move; an edit the workspace refuses leaves the layers where they were, with its reason. */
internal fun CanvasEditor.commitLayerTransform(
    move: LayerMove,
    onSuccess: (() -> Unit)? = null,
    onFailure: (() -> Unit)? = null,
) : Boolean {
    if (!editable) { preview = null; endTransformBox(); return false }
    val expected = gestureState ?: viewModel.currentWorkspaceState() ?: run { preview = null; endTransformBox(); return false }
    val names = move.layerIds.map { id -> state.previewModel?.analysis?.source?.layers?.singleOrNull { it.id.raw == id }?.name ?: id }
    val operations = move.layerIds.map { id ->
        io.github.psd2live.application.WorkspaceDocumentOperation(io.github.psd2live.application.WorkspaceLayerTransform.OP, buildJsonObject {
            put("layer_id", id); put("matrix", JsonArray(move.transform.toList().map(::JsonPrimitive)))
        })
    }
    busy = true; error = null
    viewModel.saveDocumentEdits(expected, tr("editor.layerTransformed", names.joinToString(", ")), operations) { failure ->
        busy = false
        preview = null; pending = null; gestureState = null; endTransformBox()
        if (failure != null) {
            error = failure
            onFailure?.invoke()
        } else {
            onSuccess?.invoke()
        }
    }
    return true
}

/** Returns false when the edit never reached history, so the caller can drop its preview. */
internal fun CanvasEditor.commitBatch(
    commands: List<JsonObject>,
    onSuccess: (() -> Unit)? = null,
    onFailure: (() -> Unit)? = null,
) : Boolean {
    // The provisional fill describes faces of the mesh as it stands; after any commit those indices
    // may mean something else, so it lives exactly as long as the op that set it. topology() sets it
    // after calling through here, which is why clearing on the way in is enough.
    topologyFills = null
    if (!editable) { endTransformBox(); return false }
    val expected = gestureState ?: viewModel.currentWorkspaceState()
    if (expected == null) { endTransformBox(); return false }
    try {
        val result = SceneCommandApplier.compile(requireNotNull(editSource), JsonArray(commands))
        // A gesture that ends where it started compiles to nothing: dragging a vertex back onto
        // itself, or a numeric transform applied with its identity values. Dispatching that would ask
        // the workspace for an edit that cannot change anything, so drop it here and let the caller's
        // `false` clear the preview. This is also what keeps the gesture from flipping canvasEditBusy
        // and queueing a pointless save.
        if (result.second.isEmpty()) { preview = null; pending = null; gestureState = null; endTransformBox(); return false }
        preview = result.first; busy = true; error = null
        // The pending edit is only settled here, so this is where the box a drag was holding gives
        // way to one computed from what the model actually became.
        viewModel.saveAuthoringEdits(expected, JsonArray(result.second.map { editStageCommand(it) })) { failure ->
            busy = false; preview = null; pending = null; gestureState = null; error = failure
            endTransformBox()
            if (failure == null) advanceAfterStageCursor()
            if (failure == null) onSuccess?.invoke() else onFailure?.invoke()
            if (failure == null) commands.lastOrNull { it["op"]?.jsonPrimitive?.content in setOf("canvas_create_warp", "canvas_create_rotation") }?.let {
                finishCreateSession(it.getValue("id").jsonPrimitive.content)
            }
        }
    } catch (e: Exception) {
        error = e.message; preview = null; pending = null; gestureState = null; endTransformBox()
        onFailure?.invoke()
    }
    return true
}

/**
 * What [action] would mirror on the objects in hand - the target and every other selected layer's mesh - at the key
 * each is edited at, or null when it has nothing to mirror. Cheap enough for a menu to ask on every frame: it only
 * names the commands; [mirrorKeyform] compiles them.
 */
internal fun CanvasEditor.keyformMirrorPlanImpl(action: KeyformMirrorAction) : KeyformMirrorPlan? {
    if (hierarchyMode != EditHierarchyMode.DEFORM) return null
    val source = editSource ?: return null
    val primary = target(source) ?: return null
    val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
    val targets = (listOf(primary) + if (primary.kind == "mesh") layers.mapNotNull { target(source, it, null)?.takeIf { t -> t.kind == "mesh" } } else emptyList())
        .distinctBy { it.id }
    val parameters = source.parameters.associateBy { it.id.raw }
    val reflect = source.parameters.filter { KeyformMirror.reflects(source, it) }.mapTo(HashSet()) { it.id.raw }
    val pose = pose
    fun Map<String, Float>.json() = JsonObject(mapValues { JsonPrimitive(it.value) })
    fun same(a: Map<String, Float>, b: Map<String, Float>) = a.keys == b.keys && a.all { (id, v) -> abs(v - b.getValue(id)) <= io.github.psd2live.rig.model.EPS_KEY }
    val commands = mutableListOf<JsonObject>()
    val partners = mutableListOf<String>()
    var shows: Map<String, Float>? = null
    var keyLabel = ""
    for (target in targets) {
        val axes = target.geometry.axes.mapTo(LinkedHashSet()) { it.parameterId.raw }
        val key = canvasDeformationCoordinate(source, target.geometry.axes, pose, deformationParameters)
        // Mirrors read ordinary keyforms; a key on a blend shape, or none at all, has nothing for them.
        if (key.isEmpty() || key.keys.any { parameters[it]?.kind != ParameterKind.NORMAL }) continue
        fun mirror(fields: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("op", KeyformMirror.OP); put("target", "${target.kind}:${target.id}"); fields() }
        val partner = if (action == KeyformMirrorAction.TO_OPPOSITE_OBJECT || action == KeyformMirrorAction.ALL_KEYS_TO_OBJECT)
            (if (target.kind == "mesh") boneMirrorDrawables()[target.id] else null)
                ?: KeyformMirror.counterpart(source, RigTargetRef(RigTargetKind.fromString(target.kind), target.id))?.id
        else null
        when (action) {
            KeyformMirrorAction.TO_OPPOSITE_KEY, KeyformMirrorAction.FROM_OPPOSITE_KEY -> {
                val opposite = runCatching { KeyformMirror.mirroredKey(source, key, axes, reflect) }.getOrNull() ?: continue
                if (same(opposite, key)) continue
                val (from, to) = if (action == KeyformMirrorAction.TO_OPPOSITE_KEY) key to opposite else opposite to key
                commands += mirror { put("from", from.json()); put("key", to.json()) }
                if (action == KeyformMirrorAction.TO_OPPOSITE_KEY) shows = opposite
                keyLabel = describeKey(source, opposite.filter { (id, v) -> key[id]?.let { abs(it - v) > io.github.psd2live.rig.model.EPS_KEY } != false })
            }
            KeyformMirrorAction.IN_PLACE -> commands += mirror { put("from", key.json()); put("key", key.json()) }
            KeyformMirrorAction.TO_OPPOSITE_OBJECT -> {
                if (partner == null) continue
                val partnerAxes = RigGeometryTools.geometry(source, target.kind, partner, emptyMap()).axes.mapTo(HashSet()) { it.parameterId.raw }
                val opposite = runCatching { KeyformMirror.mirroredKey(source, key, partnerAxes, reflect) }.getOrNull() ?: continue
                commands += mirror { put("destination", "${target.kind}:$partner"); put("from", key.json()) }
                partners += partner
                if (opposite.any { (id, v) -> abs((pose[id] ?: parameters.getValue(id).default) - v) > io.github.psd2live.rig.model.EPS_KEY }) shows = opposite
            }
            KeyformMirrorAction.ALL_KEYS -> {
                if (axes.none { it in reflect }) continue
                commands += mirror { put("all_keys", true); put("side", KeyformMirror.sideOf(source, key, reflect) ?: "positive") }
            }
            KeyformMirrorAction.ALL_KEYS_TO_OBJECT -> {
                if (partner == null || axes.isEmpty()) continue
                commands += mirror { put("destination", "${target.kind}:$partner"); put("all_keys", true) }
                partners += partner
            }
        }
    }
    if (commands.isEmpty()) return null
    val label = when (action) {
        KeyformMirrorAction.TO_OPPOSITE_KEY, KeyformMirrorAction.FROM_OPPOSITE_KEY -> keyLabel
        KeyformMirrorAction.TO_OPPOSITE_OBJECT, KeyformMirrorAction.ALL_KEYS_TO_OBJECT -> partners.singleOrNull()?.let { id ->
            source.drawables.firstOrNull { it.id.raw == id }?.name ?: source.deformers.firstOrNull { it.id.raw == id }?.name ?: id
        } ?: tr("editor.mirror.objects", partners.size)
        else -> ""
    }
    return KeyformMirrorPlan(commands, label, shows)
}

/** [key]'s parameters by name with their values, as a menu row names a key. */
internal fun CanvasEditor.describeKey(model: PuppetModel, key: Map<String, Float>) : String = key.entries.joinToString(", ") { (id, value) ->
    val name = model.parameters.firstOrNull { it.id.raw == id }?.name?.ifBlank { null } ?: id
    "$name ${if (value == round(value)) value.toInt().toString() else "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')}"
}

/**
 * Runs [action] as one history step. Each object's mirror is tried alone first and left out when it has nothing to
 * write (a key with no opposite, a source without keys), so one such object does not stop the rest; then the pose
 * moves to the key written, so the canvas shows the result.
 */
internal fun CanvasEditor.mirrorKeyformImpl(action: KeyformMirrorAction) {
    val plan = keyformMirrorPlan(action) ?: return
    val source = editSource ?: return
    var failure: String? = null
    val commands = plan.commands.filter { command ->
        runCatching { KeyformMirror.compile(source, command).isNotEmpty() }.onFailure { failure = it.message }.getOrDefault(false)
    }
    if (commands.isEmpty()) { error = failure ?: tr("editor.mirror.nothing"); return }
    val shows = plan.shows
    val committed = commitBatch(commands) {
        if (shows != null) viewModel.setParameterValues(shows.mapKeys { ParameterId(it.key) })
    }
    if (!committed && error == null) error = tr("editor.mirror.nothing")
}

internal fun CanvasEditor.syncKeyformClipboardFromShared() {
    val envelope = io.github.psd2live.project.CrossProjectClipboard.shared.readLatestKeyformClip() ?: return
    if (envelope.meta.clipId == lastSyncedKeyformClipId) return
    lastSyncedKeyformClipId = envelope.meta.clipId
    val crossProject = envelope.meta.sourceProjectId != state.projectId
    val decoded = runCatching {
        envelope.payload["clips"]?.jsonArray.orEmpty().map { el ->
            val obj = el.jsonObject
            val snap = KeyformTools.decodeSnapshot(obj.getValue("snapshot").jsonObject)
            val key = obj["key"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.float }
            val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: snap.id
            KeyformClip(snap, key, label, fromCrossProject = crossProject)
        }
    }.getOrNull() ?: return
    if (decoded.isNotEmpty()) keyformClipboard = decoded
}

/**
 * The objects in hand that have keyforms - the target, then each other selected layer's mesh - each with the key
 * the canvas shows it at; empty outside Deform.
 */
internal fun CanvasEditor.keyformTargets() : List<Pair<CanvasTarget, Map<String, Float>>> {
    if (hierarchyMode != EditHierarchyMode.DEFORM) return emptyList()
    val source = editSource ?: return emptyList()
    val primary = target(source)?.takeIf { it.kind in setOf("mesh", "warp", "rotation") } ?: return emptyList()
    val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
    val others = if (primary.kind == "mesh") layers.mapNotNull { target(source, it, null)?.takeIf { t -> t.kind == "mesh" } } else emptyList()
    return (listOf(primary) + others).distinctBy { it.id }.map { it to canvasDeformationCoordinate(source, it.geometry.axes, pose, deformationParameters) }
}

/** The target in hand that has keyforms, with the key the canvas shows it at; null outside Deform. */
internal fun CanvasEditor.keyformTarget() : Pair<CanvasTarget, Map<String, Float>>? = keyformTargets().firstOrNull()

/** Whether [key] is one of [t]'s keyforms: no new axis, every value one of the axis's keys. */
internal fun CanvasEditor.onKey(t: CanvasTarget, key: Map<String, Float>) : Boolean {
    val axes = t.geometry.axes
    if (axes.isEmpty() || key.keys != axes.mapTo(HashSet()) { it.parameterId.raw }) return false
    return axes.all { axis -> axis.keys.any { abs(it - key.getValue(axis.parameterId.raw)) <= io.github.psd2live.rig.model.EPS_KEY } }
}

/** [keyformTarget] when its key is one of the target's keyforms. */
internal fun CanvasEditor.keyedTarget() : Pair<CanvasTarget, Map<String, Float>>? = keyformTarget()?.takeIf { (t, key) -> onKey(t, key) }

/**
 * Why the shape rows of the keyform menu are off for the target in hand, or null when they are not: it binds no
 * parameter yet, or the parameters are between its keys.
 */
internal fun CanvasEditor.keyformOffKeyNoteImpl() : String? {
    val (t, key) = keyformTarget() ?: return null
    return when {
        t.geometry.axes.isEmpty() -> tr("editor.keyform.unbound")
        !onKey(t, key) -> tr("editor.keyform.offKey")
        else -> null
    }
}

/** True when the current Rig target has bound parameters and the pose sits between keys. */
internal fun CanvasEditor.isTargetOffKeyImpl() : Boolean {
    if (!isRigMode) return false
    val (t, key) = keyformTarget() ?: return false
    return t.geometry.axes.isNotEmpty() && !onKey(t, key)
}

/** Snaps the selected Rig target's parameters to the nearest keyframe coordinate. */
internal fun CanvasEditor.snapSelectedTargetToNearestKeyImpl() {
    val t = selectionTarget() ?: return
    snapEditToNearestKeys(t.kind, t.id) {}
}

/** Ancestor deformer IDs from the current selection target upward toward the root. */
internal fun CanvasEditor.ancestorDeformersOfTarget() : List<String> {
    val t = selectionTarget() ?: return emptyList()
    val byId = model.deformers.associateBy { it.id }
    val start = when (t.kind) {
        "mesh" -> model.drawables.firstOrNull { it.id.raw == t.id }?.parentDeformerId
        else -> byId[DeformerId(t.id)]?.parent
    }
    val out = ArrayList<String>()
    var cur = start
    var guard = model.deformers.size
    while (cur != null && guard-- > 0) {
        out += cur.raw
        cur = byId[cur]?.parent
    }
    return out
}

/** The points a keyform tool keeps to: the picked ones, but none of a warp's without the vertex level or of a rotation. */
internal fun CanvasEditor.keyformPoints(t: CanvasTarget) : Set<Int> =
    if (t.kind == "rotation" || (t.kind == "warp" && 1 !in editLevels)) emptySet() else vertices

/**
 * The ordinary parameters the key in hand sits between two keys of, which [KeyformToolAction.INTERPOLATE] can run
 * along; a blend shape's keys are not interpolated between.
 */
internal fun CanvasEditor.keyformInterpolationAxesImpl() : List<String> {
    val (t, key) = keyedTarget() ?: return emptyList()
    val source = editSource ?: return emptyList()
    return t.geometry.axes.filter { axis ->
        val value = key.getValue(axis.parameterId.raw)
        source.parameters.firstOrNull { it.id == axis.parameterId }?.kind == ParameterKind.NORMAL &&
            axis.keys.any { it < value - io.github.psd2live.rig.model.EPS_KEY } && axis.keys.any { it > value + io.github.psd2live.rig.model.EPS_KEY }
    }.map { it.parameterId.raw }
}

/** An object's display name. */
internal fun CanvasEditor.objectLabelImpl(id: String) : String = (preview ?: editSource)?.let { source ->
    source.drawables.firstOrNull { it.id.raw == id }?.name ?: source.deformers.firstOrNull { it.id.raw == id }?.name
} ?: id

/** Copies the shape and look of each object in hand at the key the canvas shows it at, for [KeyformToolAction.PASTE]. */
internal fun CanvasEditor.copyKeyformImpl() {
    val source = editSource ?: return
    val clips = keyformTargets().mapNotNull { (t, key) ->
        val snapshot = runCatching { KeyformTools.snapshot(source, "${t.kind}:${t.id}", key) }.getOrNull() ?: return@mapNotNull null
        val name = objectLabel(t.id)
        KeyformClip(snapshot, key, if (key.isEmpty()) name else "$name · ${describeKey(source, key)}")
    }
    keyformClipboard = clips
    if (clips.isNotEmpty()) {
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("clips", kotlinx.serialization.json.JsonArray(clips.map { clip ->
                kotlinx.serialization.json.buildJsonObject {
                    put("snapshot", KeyformTools.encodeSnapshot(clip.snapshot))
                    put("key", kotlinx.serialization.json.JsonObject(clip.key.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
                    put("label", kotlinx.serialization.json.JsonPrimitive(clip.label))
                }
            }))
        }
        runCatching {
            val meta = io.github.psd2live.project.CrossProjectClipboard.shared.writeKeyformClip(state.projectId, payload)
            lastSyncedKeyformClipId = meta.clipId
        }
    }
}

/** What the paste row names: the one copied shape, or how many there are. */
internal fun CanvasEditor.keyformClipboardLabelImpl() : String {
    syncKeyformClipboardFromShared()
    return keyformClipboard.singleOrNull()?.label
        ?: if (keyformClipboard.isEmpty()) "…" else tr("editor.keyform.shapes", keyformClipboard.size)
}

/** The objects in hand a paste can write to now: those whose key the canvas shows is one of their keyforms. */
internal fun CanvasEditor.keyformPasteDestinationsImpl() : List<String> {
    syncKeyformClipboardFromShared()
    return keyformTargets().filter { (t, key) -> onKey(t, key) }.map { it.first.id }
}

/**
 * Whether [clip] can be pasted onto [destination] with [channels]: its shape only onto the same object or one of its
 * kind with the same points under the same parent ([KeyformTools.misfit]); a draw order only onto a mesh.
 */
internal fun CanvasEditor.keyformPasteFitsImpl(clip: KeyformClip, destination: String, channels: Set<String>) : Boolean {
    val source = editSource ?: return false
    val t = keyformTargets().firstOrNull { it.first.id == destination }?.first ?: return false
    if ("geometry" in channels && KeyformTools.misfit(source, clip.snapshot, "${t.kind}:${t.id}", crossProject = clip.fromCrossProject) != null) return false
    return "drawOrder" !in channels || t.kind == "mesh"
}

/**
 * Each copied shape with the object in hand it pastes onto: itself when it is in hand, else the next one not yet
 * taken that it fits ([keyformPasteFits]); null leaves a shape out.
 */
internal fun CanvasEditor.keyformPastePairsImpl(channels: Set<String>) : List<Pair<KeyformClip, String?>> {
    syncKeyformClipboardFromShared()
    val free = keyformPasteDestinations().toMutableList()
    val own = keyformClipboard.map { clip -> clip.id.takeIf { it in free && keyformPasteFits(clip, it, channels) } }
    own.filterNotNull().forEach { free -= it }
    return keyformClipboard.zip(own).map { (clip, mine) ->
        clip to (mine ?: free.firstOrNull { keyformPasteFits(clip, it, channels) }?.also { free -= it })
    }
}

/**
 * The `set`s [pairs] paste with [options], each computed from the model as it is before any of them, so pasting A
 * onto B and B onto A swaps them; empty when none can be written.
 */
internal fun CanvasEditor.keyformPasteCommandsImpl(pairs: List<Pair<KeyformClip, String?>>, options: KeyformPasteOptions) : List<JsonObject> {
    if (options.channels.isEmpty()) return emptyList()
    val source = editSource ?: return emptyList()
    val targets = keyformTargets().filter { (t, key) -> onKey(t, key) }.associateBy { it.first.id }
    val primary = keyformTarget()?.first?.id
    var problem: String? = null
    val commands = pairs.flatMap { (clip, destination) ->
        val (t, key) = targets[destination] ?: return@flatMap emptyList()
        if (!keyformPasteFits(clip, t.id, options.channels)) return@flatMap emptyList()
        val points = if (t.id == primary && "geometry" in options.channels) keyformPoints(t).takeIf { it.isNotEmpty() } else null
        runCatching {
            KeyformTools.paste(source, clip.snapshot, "${t.kind}:${t.id}", key, points, options.ratio, options.flip, options.channels.toList())
        }.getOrElse { problem = it.message; emptyList() }
    }
    if (keyformPasteProblem != problem) keyformPasteProblem = problem
    return commands
}

/**
 * The commands [action] runs on the keys in hand, or empty when it cannot: the pose is off the target's keys, a
 * reset to rest asks it of a deformer, there is nothing on both sides to interpolate from ([parameter] names the
 * axis), nothing copied fits, or the target has no keyforms to restore.
 */
internal fun CanvasEditor.keyformToolCommandsImpl(action: KeyformToolAction, parameter: String?) : List<JsonObject> {
    if (action == KeyformToolAction.PASTE) return keyformPasteCommands()
    if (action == KeyformToolAction.RESTORE) {
        val (t, _) = keyformTarget() ?: return emptyList()
        if (t.geometry.axes.isEmpty()) return emptyList()
        return listOf(buildJsonObject { put("op", KeyformTools.RESET); put("target", "${t.kind}:${t.id}"); put("all_keys", true) })
    }
    val (t, key) = keyedTarget() ?: return emptyList()
    when (action) {
        KeyformToolAction.RESET_REST -> if (t.kind != "mesh") return emptyList()
        KeyformToolAction.INTERPOLATE -> if (parameter !in keyformInterpolationAxes()) return emptyList()
        else -> Unit
    }
    val points = keyformPoints(t)
    return listOf(buildJsonObject {
        if (action == KeyformToolAction.INTERPOLATE) {
            put("op", KeyformTools.INTERPOLATE); put("target", "${t.kind}:${t.id}"); put("parameter", parameter!!)
        } else {
            put("op", KeyformTools.RESET); put("target", "${t.kind}:${t.id}")
            put("to", if (action == KeyformToolAction.RESET_REST) "rest" else "default")
        }
        put("key", JsonObject(key.mapValues { JsonPrimitive(it.value) }))
        if (points.isNotEmpty()) put("vertices", JsonArray(points.sorted().map(::JsonPrimitive)))
    })
}

/** Runs [commands] as one history step; says so when they would change nothing. */
internal fun CanvasEditor.runKeyformCommandsImpl(commands: List<JsonObject>) {
    if (!editable || commands.isEmpty()) return
    val committed = commitBatch(commands)
    if (!committed && error == null) error = tr("editor.keyform.nothing")
}

/** Each parameter the keyforms of [targets] sit on, with its key values. */
internal fun CanvasEditor.multiKeyAxesImpl(targets: List<String>) : Map<String, List<Float>> {
    val source = editSource ?: return emptyMap()
    val axes = LinkedHashMap<String, MutableSet<Float>>()
    for (ref in targets) for (key in KeyformTools.keyformKeys(source, SceneCommandApplier.target(source, ref)))
        for ((id, value) in key) axes.getOrPut(id) { sortedSetOf() } += value
    return axes.mapValues { it.value.toList() }
}

/** How many keyforms of [targets] lie in [ranges] (per parameter, the values allowed). */
internal fun CanvasEditor.multiKeyCountImpl(targets: List<String>, ranges: Map<String, Set<Float>>) : Int {
    val source = editSource ?: return 0
    return targets.sumOf { ref ->
        KeyformTools.keyformKeys(source, SceneCommandApplier.target(source, ref)).count { key ->
            ranges.all { (id, values) -> key[id]?.let { k -> values.any { abs(it - k) <= io.github.psd2live.rig.model.EPS_KEY } } ?: true }
        }
    }
}


/**
 * Deform's temporary deform tool: a disposable lattice over the picked points (or the whole object) whose control
 * points carry those points by bilinear interpolation, as a temporary warp does in Live2D editors. Nothing of the
 * lattice is kept: each drag of one of its points moves the carried points from where they show at the press by
 * the lattice's own move - so an undo, another key or another author's edit in between is never written back - and
 * commits that ordinary geometry edit, one history step. The lattice was laid at [key] on workspace [state]; a
 * press after either changed lays it again over what the canvas shows. Enter, Esc, Done, another target or leaving
 * Deform ends it. [uv] is each carried point's place in the box the lattice was laid as.
 */
// ─── Unified Modeless Transform-Warp Cage ──────────────────────────────────
