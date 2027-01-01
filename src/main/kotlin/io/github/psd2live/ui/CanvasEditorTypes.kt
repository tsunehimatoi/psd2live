/**
 * Shared enums, data models, tool palettes, and geometry helpers for the canvas editor.
 */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.core.BrushFalloff
import io.github.psd2live.core.CanvasBrushPoint
import io.github.psd2live.core.CanvasDeformStroke
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.eval.DrawableSpaceMapping
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.VertexGroupKind
import io.github.psd2live.ui.state.ShortcutAction
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Canvas tools, each pointing at the shortcut action that activates it. */
/** Edit hierarchy / layer mode chosen in the top-right toolbar. */
enum class EditHierarchyMode {
    /** 选择: pick, move, scale and rotate whole objects. */
    SELECT,
    /** 变形: edit parameter deformation without touching topology (Level 1/2/3). */
    DEFORM,
    /** 编辑: change structure - topology, splitting and deformer creation. */
    EDIT,
    /** 模拟: simulation weight groups and cloth / hair setup on the selected meshes. */
    SIMULATE,
    /** 骨骼: pose the armature or reshape it. The skeleton is the target for as long as the mode lasts. */
    SKELETON,
    /** 绘画: raster repainting of one layer slice. */
    PAINT,
}

/** Persist the mode's intent so preview and history replay use identical UV semantics. */
internal fun canvasGeometryCommand(
    mode: EditHierarchyMode,
    kind: String,
    id: String,
    coordinate: Map<String, Float>,
    points: FloatArray,
    ctrl: Boolean = false,
): JsonObject = buildJsonObject {
    val editMesh = kind == "mesh" && mode == EditHierarchyMode.EDIT
    val editWarp = kind == "warp" && (mode == EditHierarchyMode.EDIT || ctrl)
    put("op", "canvas_geometry"); put("kind", kind); put("id", id)
    val emptyKey = editMesh || (kind == "warp" && mode == EditHierarchyMode.EDIT) || (editWarp && coordinate.isEmpty())
    put("key", JsonObject((if (emptyKey) emptyMap() else coordinate).mapValues { JsonPrimitive(it.value) }))
    if (editMesh || editWarp) put("pose", JsonObject(coordinate.mapValues { JsonPrimitive(it.value) }))
    put("preserve_image", editMesh || editWarp)
    if (editWarp) put("preserve_children", true)
    put("points", JsonArray(points.map(::JsonPrimitive)))
}

internal fun applyCanvasGeometryCommandDirect(
    model: PuppetModel,
    mode: EditHierarchyMode,
    kind: String,
    id: String,
    coordinate: Map<String, Float>,
    points: FloatArray,
    ctrl: Boolean = false,
    keepScale: Boolean = false,
): PuppetModel {
    val editMesh = kind == "mesh" && mode == EditHierarchyMode.EDIT
    val editWarp = kind == "warp" && (mode == EditHierarchyMode.EDIT || ctrl)
    val emptyKey = editMesh || (kind == "warp" && mode == EditHierarchyMode.EDIT) || (editWarp && coordinate.isEmpty())
    val key = if (emptyKey) emptyMap() else coordinate
    val explicitPose = if (editMesh || editWarp) coordinate else null
    return io.github.psd2live.core.CanvasEdits.applyGeometryDirect(
        model = model,
        kind = kind,
        id = id,
        key = key,
        explicitPose = explicitPose,
        points = points,
        keepScale = keepScale,
        preserveImage = editMesh || editWarp,
        preserveChildren = editWarp,
    )
}

/**
 * A mode the user asked for while nothing was selected, and the tool that request came with.
 *
 * The canvas stays in object mode until a part is picked, so the request is answered by the same gesture
 * that makes the pick: the click satisfying the prompt is the click the mode needed anyway, while entering
 * the mode early would leave every gesture in it without a target to act on.
 */
internal data class DeferredMode(val mode: EditHierarchyMode, val tool: CanvasTool? = null) {
    /**
     * The prompt this request shows, which names the kind of part the mode actually needs: painting
     * replaces one layer's pixels, so a deformer selection would leave it with nothing to paint.
     * Creation tools ask for a mesh (or deformer) rather than a hierarchy mode.
     */
    val promptKey: String get() = when {
        tool in CREATION_TOOLS -> "editor.creationSelectFirst"
        mode == EditHierarchyMode.PAINT -> "editor.mode.layerFirst"
        else -> "editor.mode.partFirst"
    }
}

/** The localized name of [mode], as the mode chips and the deferred-mode prompt spell it. */
internal fun modeLabel(mode: EditHierarchyMode): String = tr(
    when (mode) {
        EditHierarchyMode.SELECT -> "editor.mode.select"
        EditHierarchyMode.DEFORM -> "editor.mode.deform"
        EditHierarchyMode.EDIT -> "editor.mode.edit"
        EditHierarchyMode.SIMULATE -> "editor.mode.simulate"
        EditHierarchyMode.SKELETON -> "editor.mode.skeleton"
        EditHierarchyMode.PAINT -> "editor.mode.paint"
    }
)

/** Canvas tools, each pointing at the shortcut action that activates it. */
internal enum class CanvasTool(val action: ShortcutAction) {
    SELECT(ShortcutAction.TOOL_SELECT),
    TRANSFORM(ShortcutAction.TOOL_TRANSFORM),
    LASSO_SELECT(ShortcutAction.TOOL_LASSO_SELECT),
    BRUSH_SELECT(ShortcutAction.TOOL_BRUSH_SELECT),
    BRUSH(ShortcutAction.TOOL_BRUSH),
    SMOOTH(ShortcutAction.TOOL_SMOOTH),
    INFLATE(ShortcutAction.TOOL_INFLATE),
    SKELETON_POSE(ShortcutAction.TOOL_SKELETON_POSE),
    SKELETON_EDIT(ShortcutAction.TOOL_SKELETON_EDIT),
    CREATE_WARP(ShortcutAction.TOOL_CREATE_WARP),
    CREATE_ROTATION(ShortcutAction.TOOL_CREATE_ROTATION),
    CREATE_DEFORM_PATH(ShortcutAction.TOOL_CREATE_DEFORM_PATH),
    GLUE(ShortcutAction.TOOL_GLUE),
    /** Region subdivide: a radius brush over the mesh's edges. */
    SUBDIVIDE(ShortcutAction.TOOL_SUBDIVIDE),
    /**
     * Pure Add Vertex & Connect Edge tool: click empty/edge to place a vertex (dashed automatic fill),
     * chain or drag vertex→vertex / vertex→point to create a SOLID `User` edge, Ctrl+click dashed edge to lock SOLID.
     */
    MESH_POINT(ShortcutAction.TOOL_MESH_POINT),
    /** Dedicated Mesh Delete tool (Click delete or Eraser brush): deleting vertices instantly shows dashed auto-fill. */
    MESH_DELETE(ShortcutAction.TOOL_MESH_DELETE),
    /** Dedicated Crease Knife tool: multi-segment polyline cut producing SOLID `User` edges. */
    MESH_KNIFE(ShortcutAction.TOOL_KNIFE),
    /** PS-pen Bezier ArtMesh split tool: draws cut curves with per-line L/R feather & overlap and splits into multiple ArtMeshes. */
    ARTMESH_SPLIT(ShortcutAction.TOOL_ARTMESH_SPLIT),
    /** Paints a simulation vertex group (pin, stiffness, goal...) on the edited meshes. */
    WEIGHT_PAINT(ShortcutAction.TOOL_WEIGHT_PAINT),
    /** Drags a linear gradient into the same vertex group the weight brush paints. */
    WEIGHT_GRADIENT(ShortcutAction.TOOL_WEIGHT_GRADIENT),
    /** Edits capsule obstacles, ArtMesh openings, and freehand walls of a simulation body on the canvas. */
    SIM_OBSTACLE(ShortcutAction.TOOL_SIM_OBSTACLE),
    /** Paints per-vertex cloth/hair collision areas (solid, directed edge, or free overlap/opening) on canvas. */
    SIM_COLLISION_PAINT(ShortcutAction.TOOL_SIM_COLLISION_PAINT),
    /** Paints sparse per-triangle cloth grain texture directions (`texture_directions`) on the canvas. */
    SIM_TEXTURE_DIRECTION(ShortcutAction.TOOL_SIM_TEXTURE_DIRECTION),
    // Painting mode tools (L1)
    PAINT_BRUSH(ShortcutAction.TOOL_PAINT_BRUSH),
    PAINT_PENCIL(ShortcutAction.TOOL_PAINT_PENCIL),
    PAINT_ERASER(ShortcutAction.TOOL_PAINT_ERASER),
    PAINT_BUCKET(ShortcutAction.TOOL_PAINT_BUCKET),
    PAINT_EYEDROPPER(ShortcutAction.TOOL_PAINT_EYEDROPPER),
    /** Line, rectangle and ellipse: one tool with a [paintShape], not three tools. */
    PAINT_SHAPE(ShortcutAction.TOOL_PAINT_LINE),
    /**
     * Object-mode handles of the selected mesh's interior effect: its surface, propagation and guides ([InteriorCanvasTool]).
     * Object mode draws no mesh points, so the handles do not sit among vertices.
     */
    INTERIOR(ShortcutAction.TOOL_INTERIOR),
    /** The fitted features' handles - eye corners and lid middles, brow ends and arch, mouth corners and lip middles ([FeatureCanvasTool]). */
    FEATURE(ShortcutAction.TOOL_FEATURE),
    /** Marquee, lasso, polygon lasso and magic wand: one tool with a [paintSelectShape]. */
    PAINT_SELECT(ShortcutAction.TOOL_PAINT_SELECT),
    /** Drags a linear or radial gradient over the selection, or the whole layer. */
    PAINT_GRADIENT(ShortcutAction.TOOL_PAINT_GRADIENT),
    /** A tip that blurs what it passes over instead of painting. */
    PAINT_BLUR(ShortcutAction.TOOL_PAINT_BLUR),
    /** Free Transform of the selection's pixels, or the layer's, in a box of handles ([PaintTransformBox]). */
    PAINT_TRANSFORM(ShortcutAction.TOOL_PAINT_TRANSFORM),
}

internal enum class SelectionStyle { BOX, LASSO }

/** Operating mode for [CanvasTool.INFLATE]: fixed-point radial pin vs freehand stroke brush. */
internal enum class InflateMode { PIN, BRUSH }

/** Sub-modes of [CanvasTool.MESH_DELETE]: precision click deletion vs Cubism-style brush eraser. */
internal enum class MeshDeleteSubTool(val labelKey: String) {
    CLICK("editor.meshDelete.click"),
    ERASER("editor.meshDelete.eraser"),
}

/** Independent brush tuning preset domains so tuning one tool family never clobbers another. */
internal enum class BrushPresetDomain { DEFORM, WEIGHT, GLUE, SUBDIVIDE, MESH_DELETE }

internal data class BrushPresetValues(
    val radius: Float,
    val strength: Float,
    val hardness: Float,
    val brushShape: BrushShape,
    val brushFalloff: BrushFalloff,
    val brushAngle: Float,
)

internal fun brushPresetDomainOf(tool: CanvasTool): BrushPresetDomain? = when (tool) {
    CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE, CanvasTool.BRUSH_SELECT -> BrushPresetDomain.DEFORM
    CanvasTool.WEIGHT_PAINT, CanvasTool.WEIGHT_GRADIENT -> BrushPresetDomain.WEIGHT
    CanvasTool.GLUE -> BrushPresetDomain.GLUE
    CanvasTool.SUBDIVIDE -> BrushPresetDomain.SUBDIVIDE
    CanvasTool.MESH_DELETE -> BrushPresetDomain.MESH_DELETE
    else -> null
}

/** Interactive handle of the fixed-point radial Inflate/Deflate pin gizmo. */
internal enum class InflatePinHandle { NONE, CENTER, RADIUS_RING, STRENGTH_HANDLE }

internal enum class GlueSubTool { BRUSH, WEIGHT, REMERGE }

internal enum class SkeletonEditSubTool(val labelKey: String, val hintKey: String) {
    EDIT("skeleton.tool.edit", "skeleton.edit.hint"),
    NEW_BONE("skeleton.tool.new", "skeleton.tool.new.hint"),
    EXTRUDE("skeleton.tool.extrude", "skeleton.tool.extrude.hint"),
    BIND("skeleton.tool.bind", "skeleton.tool.bind.hint"),
    WEIGHTS("skeleton.tool.weights", "skeleton.tool.weights.hint");

    /** Whether the tool works on the bones' own geometry, so the inspector offers their numeric transforms. */
    val editsBones: Boolean get() = this != BIND && this != WEIGHTS
}

internal enum class SkeletonPoseSubTool(val labelKey: String) {
    AUTO("skeleton.pose.auto"), FK("skeleton.pose.fk"), IK("skeleton.pose.ik"),
}

internal enum class GlueWeightMode { BALANCE, A, B }

/** Source targeted by the unified Weight Binding brush/gradient workflow. */
internal enum class WeightBindingSourceKind(val apiName: String, val labelKey: String) {
    SIMULATION("simulation", "editor.weightBinding.sourceKind.simulation"),
    BONE("bone", "editor.weightBinding.sourceKind.bone"),
    DEFORMER_CHAIN("deformer_chain", "editor.weightBinding.sourceKind.deformer"),
}

/** Glue's sub-tools and weight sides with the labels every picker shows them under. */
internal val GLUE_SUB_TOOL_LABELS = listOf(
    GlueSubTool.BRUSH to "editor.glueBrush",
    GlueSubTool.WEIGHT to "editor.glueWeight",
    GlueSubTool.REMERGE to "editor.glueRemerge",
)

internal val GLUE_WEIGHT_MODE_LABELS = listOf(
    GlueWeightMode.BALANCE to "A:B",
    GlueWeightMode.A to "A",
    GlueWeightMode.B to "B",
)

internal val GlueColorA = androidx.compose.ui.graphics.Color(0xFF5B8DEF)
internal val GlueColorB = androidx.compose.ui.graphics.Color(0xFFE07A3D)

/** A glued point - one point two meshes share - wherever it is drawn. */
internal val GlueColorWeld = androidx.compose.ui.graphics.Color(0xFF4CC38A)

/** Colours of the meshes Edit holds at once, in selection order: the first two are glue sides A and B. */
internal val EditMeshPalette = listOf(
    GlueColorA,
    GlueColorB,
    androidx.compose.ui.graphics.Color(0xFFB07BE0),
    androidx.compose.ui.graphics.Color(0xFFD9B43A),
    androidx.compose.ui.graphics.Color(0xFF3FBCD6),
)

internal val SELECTION_TOOLS = setOf(
    CanvasTool.SELECT, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT
)

internal val DEFORM_BRUSH_TOOLS = setOf(
    CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE
)

internal val CREATION_TOOLS = setOf(
    CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION, CanvasTool.CREATE_DEFORM_PATH, CanvasTool.GLUE
)

/** Where a new Warp attaches in the deformer tree (Cubism "Add to"). */
internal enum class WarpAddTo {
    /** New Warp becomes parent of the selected meshes (default). */
    PARENT_OF_SELECTED,
    /** New Warp is created as child of the selected deformer; meshes are not remounted. */
    CHILD_OF_SELECTED_DEFORMER,
    /** New Warp's parent is [CanvasEditor.warpSpecifyParentId]; selected meshes remount under it. */
    SPECIFY_PARENT,
}

/** How Warp bounds are computed for "create from selection". */
internal enum class WarpSizeStrategy {
    /** Current-pose AABB of the selection, expanded 5%. */
    SELECTION_BOUNDS,
    /** Union of base + all keyform AABBs (Cubism "consider keyforms"). */
    KEYFORM_ENVELOPE,
    /** Same size as selection AABB, centered on the selection. */
    CENTER_ALIGN,
}

/** Blender-style add: new node above (parent) or below (child) the tree anchor. */
internal enum class CreateRelation {
    /** New deformer becomes parent of the anchor. */
    AS_PARENT,
    /** New deformer becomes child of the anchor (anchor must be a deformer). */
    AS_CHILD,
}

internal enum class CreatePlacementKind { WARP, ROTATION, PATH }

/** Which handle is being dragged while placing: the ghost box (see [CanvasEditor.placementBoxHandle]), or a Rotation's pivot or tip. */
internal enum class PlacementHandle { NONE, BOX, PIVOT, TIP }

/**
 * The handles of a Warp or Layer ghost: the Transform tool's box without the turn - a Warp is created from an
 * upright rectangle of its parent and an imported layer from an upright canvas rectangle, so neither can stand turned.
 */
internal val PLACEMENT_HANDLES = TransformHandles(rotates = false)

/**
 * An in-progress create: target and relation are fixed from the tree/toolbar; the artist places and
 * sizes a ghost on the canvas, then confirms. Nothing is written to the model until [CanvasEditor.confirmPlacement].
 *
 * Bounds / origin / tip are stored in the new deformer parent-local space — the units the
 * `canvas_create_warp` / `canvas_create_rotation` commands take. Screen is display-only via
 * [DrawableSpaceMapping.localToWorld]; commit copies these fields as-is (no camera-world round-trip).
 */
internal data class CreatePlacement(
    val kind: CreatePlacementKind,
    val relation: CreateRelation,
    /** "mesh", "deformer", or "layer" */
    val anchorKind: String,
    val anchorId: String,
    val anchorLabel: String,
    /** Drawable ids remounted under a new Warp/Rotation when applicable. */
    val meshIds: List<String>,
    /**
     * Parent deformer whose local frame owns [localX]-[tipY]; null = model root.
     * Matches the parent / mesh parent that [CanvasEdits] will assign.
     */
    val spaceParentId: String?,
    var name: String,
    var partId: String?,
    /** Parent-local AABB for Warp (mesh positions / lattice units). */
    var localX: Float,
    var localY: Float,
    var localW: Float,
    var localH: Float,
    /** Parent-local pivot and tip for Rotation. */
    var originX: Float = 0f,
    var originY: Float = 0f,
    var tipX: Float = 0f,
    var tipY: Float = 0f,
    /** Conversion division (Cubism) — lattice rows x cols. */
    var rows: Int = 5,
    var cols: Int = 5,
    /** Bezier edit division — Level-2 handle density. */
    var bezierRows: Int = 2,
    var bezierCols: Int = 2,
    /** The ghost box's anchor as a point of the box (see [TransformFrame.anchorUv]); null on its centre. */
    val anchor: Offset? = null,
)

internal val PAINT_TOOLS = setOf(
    CanvasTool.PAINT_BRUSH, CanvasTool.PAINT_PENCIL, CanvasTool.PAINT_ERASER,
    CanvasTool.PAINT_BUCKET, CanvasTool.PAINT_EYEDROPPER,
    CanvasTool.PAINT_SHAPE,
    CanvasTool.PAINT_SELECT, CanvasTool.PAINT_GRADIENT, CanvasTool.PAINT_BLUR, CanvasTool.PAINT_TRANSFORM,
)

/** The paint tools that stamp a tip: they are the ones with a size, a hardness and an opacity. */
internal val PAINT_BRUSH_TOOLS = setOf(
    CanvasTool.PAINT_BRUSH, CanvasTool.PAINT_PENCIL, CanvasTool.PAINT_ERASER, CanvasTool.PAINT_BLUR,
)

/** The topology actions the editor builds before sending, so a refusal reads as the op's own notice. */
internal val MANUAL_TOPOLOGY = setOf(
    "add_points", "insert_connected", "constrain_edge", "delete_edges", "release_edges", "retriangulate", "reconnect", "connect", "delete",
)

/** Above this many triangles the editor leaves the hand-placement pre-check to the reducer, off the UI thread. */
internal const val PREJUDGE_TRIANGLES = 3000

/**
 * Tools that edit points rather than whole objects.
 */
internal val VERTEX_TOOLS = setOf(
    CanvasTool.SELECT, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT,
    CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE,
)

/**
 * Every tool the left toolbar can show, in the order it shows them: each mode shows the tools of its palette, and
 * object mode the creation tools after them ([toolbarRows]).
 */
internal val TOOLBAR_TOOL_ORDER = listOf(
    CanvasTool.SELECT, CanvasTool.TRANSFORM, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT,
    CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE,
    CanvasTool.SKELETON_POSE, CanvasTool.SKELETON_EDIT,
    CanvasTool.MESH_POINT, CanvasTool.MESH_DELETE, CanvasTool.MESH_KNIFE,
    CanvasTool.SUBDIVIDE, CanvasTool.GLUE, CanvasTool.ARTMESH_SPLIT,
    CanvasTool.INTERIOR, CanvasTool.FEATURE,
    CanvasTool.WEIGHT_PAINT, CanvasTool.WEIGHT_GRADIENT, CanvasTool.SIM_OBSTACLE, CanvasTool.SIM_COLLISION_PAINT, CanvasTool.SIM_TEXTURE_DIRECTION,
    CanvasTool.PAINT_BRUSH, CanvasTool.PAINT_PENCIL, CanvasTool.PAINT_ERASER, CanvasTool.PAINT_BLUR,
    CanvasTool.PAINT_BUCKET, CanvasTool.PAINT_GRADIENT, CanvasTool.PAINT_EYEDROPPER,
    CanvasTool.PAINT_SHAPE, CanvasTool.PAINT_SELECT, CanvasTool.PAINT_TRANSFORM,
    CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION, CanvasTool.CREATE_DEFORM_PATH,
)

/** The rows of [mode]'s toolbar in the groups it separates with rules: the palette, then the creation tools where offered. */
internal fun toolbarRows(mode: EditHierarchyMode): List<List<CanvasTool>> =
    toolbarGroups(mode) + listOfNotNull(CREATE_GROUP_TOOLS.takeIf { createGroupOffered(mode) })

/**
 * The left toolbar's palette for [mode], in groups the toolbar separates with rules. The creation tools are not part
 * of it: they arm a placement rather than a mode's tool, and follow it in object mode ([toolbarRows]).
 */
internal fun toolbarGroups(mode: EditHierarchyMode): List<List<CanvasTool>> = when (mode) {
    EditHierarchyMode.SELECT, EditHierarchyMode.DEFORM -> listOf(
        listOf(CanvasTool.SELECT, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT),
        listOf(CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE),
        listOf(CanvasTool.INTERIOR, CanvasTool.FEATURE),
    )
    EditHierarchyMode.EDIT -> listOf(
        listOf(CanvasTool.SELECT, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT),
        listOf(CanvasTool.MESH_POINT, CanvasTool.MESH_DELETE, CanvasTool.MESH_KNIFE),
        listOf(CanvasTool.SUBDIVIDE, CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE),
        listOf(CanvasTool.ARTMESH_SPLIT, CanvasTool.GLUE),
    )
    EditHierarchyMode.SIMULATE -> listOf(
        listOf(CanvasTool.WEIGHT_PAINT, CanvasTool.WEIGHT_GRADIENT, CanvasTool.SIM_OBSTACLE, CanvasTool.SIM_COLLISION_PAINT, CanvasTool.SIM_TEXTURE_DIRECTION),
    )
    EditHierarchyMode.SKELETON -> listOf(
        listOf(CanvasTool.SKELETON_POSE, CanvasTool.SKELETON_EDIT),
    )
    EditHierarchyMode.PAINT -> listOf(
        listOf(CanvasTool.PAINT_BRUSH, CanvasTool.PAINT_PENCIL, CanvasTool.PAINT_ERASER, CanvasTool.PAINT_BLUR),
        listOf(CanvasTool.PAINT_BUCKET, CanvasTool.PAINT_GRADIENT, CanvasTool.PAINT_EYEDROPPER),
        listOf(CanvasTool.PAINT_SHAPE, CanvasTool.PAINT_SELECT, CanvasTool.PAINT_TRANSFORM),
    )
}

/** The toolbar's creation tools: each arms place-then-confirm on the part in hand, as the tree's Add menu does. */
internal val CREATE_GROUP_TOOLS = listOf(CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION, CanvasTool.CREATE_DEFORM_PATH)

/** The modes whose toolbar offers the Create group: unified Rig mode (DEFORM / legacy SELECT). */
internal fun createGroupOffered(mode: EditHierarchyMode): Boolean =
    mode == EditHierarchyMode.DEFORM || mode == EditHierarchyMode.SELECT

/** The simulation weight tools: both write the mesh's vertex group of the kind picked in the toolbar. */
internal val WEIGHT_TOOLS = setOf(CanvasTool.WEIGHT_PAINT, CanvasTool.WEIGHT_GRADIENT)

/**
 * The kinds the weight tools paint, in the order a simulation is usually set up. Wind moves nothing the
 * editor bakes or previews, so it is not offered.
 */
internal val PAINTED_GROUP_KINDS = listOf(
    VertexGroupKind.PIN, VertexGroupKind.STIFFNESS, VertexGroupKind.GOAL,
    VertexGroupKind.MASS, VertexGroupKind.DAMPING,
)

/** The two tools of Skeleton mode. */
internal val SKELETON_TOOLS = setOf(CanvasTool.SKELETON_POSE, CanvasTool.SKELETON_EDIT)

/**
 * The target kinds a point selection may be framed in.
 */
internal val POINT_BOX_KINDS = setOf("mesh", "warp")

/** Which brush parameter the Alt + right-drag gesture latched onto; null until the drag picks a direction. */
/**
 * Which parameter the Alt + right-drag gesture latched onto. The deform brushes retune radius,
 * hardness and angle; a paint tip has no angle, so its third axis is the opacity instead.
 */
internal enum class BrushAdjustAxis { RADIUS, HARDNESS, ANGLE, OPACITY }

internal data class CanvasTarget(
    val kind: String,
    val id: String,
    val geometry: RigGeometryTools.Geometry,
    val mapping: DrawableSpaceMapping,
    val indices: IntArray
) {
    val count get() = geometry.points.size / 2
}

/**
 * One node an object-mode click can pick: a drawable, or one of the deformers above it. Exactly one of
 * the two ids is set.
 */
internal data class HierarchyPick(
    val layerId: String? = null,
    val deformerId: String? = null,
)

/** One gesture owns its pose, parent mapping and history HEAD until release. */
/** The faces a topology op created, and which drawable they belong to. See [CanvasEditor.topologyFills]. */
internal data class TopologyFill(val drawableId: String, val triangles: Set<Int>)

/**
 * Two-level operation granularity inside Rig ([EditHierarchyMode.DEFORM]) mode:
 * - [OBJECT]: whole ArtMesh / Warp / Rotation selection and bounding-box transform.
 * - [ELEMENT]: in-place vertex / lattice / Bezier / path editing of the currently focused object
 *   for Keyform deformation (without entering Rest topology [EditHierarchyMode.EDIT]).
 */
internal enum class CanvasFocusLevel { OBJECT, ELEMENT }

/** Deterministic stage handled by [CanvasEditor.handleEscape]. */
internal enum class EscapeStage {
    CANCEL_GESTURE,
    CLEAR_VERTICES,
    EXIT_ELEMENT_FOCUS,
    EXIT_TO_DEFORM,
    CLEAR_OBJECTS,
    NONE,
}

/** Object kind displayed in the overlap Pick Menu and hover preview capsule. */
internal enum class PickCandidateKind { MESH, WARP, ROTATION }

/** One overlapping candidate listed in the Alt+Click Pick Menu. */
internal data class PickCandidate(
    val pick: HierarchyPick,
    val id: String,
    val name: String,
    val kind: PickCandidateKind,
    val depth: Int = 0,
)

/** Active floating Alt+Click Pick Menu state anchored at [screenPos]. */
internal data class PickMenuState(
    val screenPos: Offset,
    val candidates: List<PickCandidate>,
)

/** Transient pill feedback on canvas (e.g. Ctrl+Click penetration step `2/4: FrontHair`). */
internal data class CanvasTransientFeedback(
    val text: String,
    val screenPos: Offset? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

/** Threshold distinguishing a permanent short tap (< 220ms) from a spring-loaded hold (>= 220ms). */
internal const val SPRING_LOADED_THRESHOLD_MS = 220L

/** Shortcuts that support Photoshop/Blender-style spring-loaded temporary hold vs tap switch. */
internal val SPRING_LOADED_ACTIONS: Map<ShortcutAction, CanvasTool> = mapOf(
    ShortcutAction.TOOL_BRUSH to CanvasTool.BRUSH,
    ShortcutAction.TOOL_LASSO_SELECT to CanvasTool.LASSO_SELECT,
    ShortcutAction.TOOL_BRUSH_SELECT to CanvasTool.BRUSH_SELECT,
)

/**
 * Spring-loaded tool latch for B (Brush), L (Lasso), and W (Brush Select):
 * short tap (< [thresholdMs]) switches permanently; hold (>= [thresholdMs] or used mid-hold)
 * temporarily activates and restores the previous tool on key release.
 */
internal class SpringLoadedToolLatch(
    private val thresholdMs: Long = SPRING_LOADED_THRESHOLD_MS,
) {
    data class Active(
        val action: ShortcutAction,
        val previousTool: CanvasTool,
        val targetTool: CanvasTool,
        val pressedAtMs: Long,
        var usedDuringHold: Boolean = false,
    )

    var active: Active? = null
        private set

    fun onKeyDown(
        action: ShortcutAction,
        currentTool: CanvasTool,
        targetTool: CanvasTool,
        nowMs: Long,
    ): Boolean {
        if (active?.action == action) return false
        if (currentTool == targetTool) return false
        active = Active(
            action = action,
            previousTool = currentTool,
            targetTool = targetTool,
            pressedAtMs = nowMs,
        )
        return true
    }

    fun markUsed() {
        active?.usedDuringHold = true
    }

    fun onKeyUp(action: ShortcutAction, nowMs: Long): CanvasTool? {
        val current = active ?: return null
        if (current.action != action) return null
        active = null
        val heldMs = nowMs - current.pressedAtMs
        return if (heldMs >= thresholdMs || current.usedDuringHold) current.previousTool else null
    }

    fun clear() {
        active = null
    }
}

/** Tone for [CanvasEditor.statusBarMessage] in the app status bar. */
internal enum class CanvasStatusTone { NORMAL, WARNING, ERROR }

/** Text and tone the app status bar shows while an Edit tab is active. */
internal data class CanvasStatusMessage(val text: String, val tone: CanvasStatusTone)


/**
 * Soft selection's share of a move for each of [points] (on screen): 1 for the [picked] ones, and for the rest the
 * [falloff] of their distance to the nearest picked point over [radius], 0 beyond it.
 */
internal fun softSelectionWeights(points: List<Offset>, picked: Set<Int>, radius: Float, falloff: BrushFalloff): FloatArray {
    val anchors = picked.filter { it in points.indices }.map { points[it] }
    return FloatArray(points.size) { i ->
        if (i in picked) 1f
        else if (anchors.isEmpty() || radius <= 0f) 0f
        else {
            val distance = anchors.minOf { (it - points[i]).getDistance() }
            if (distance >= radius) 0f else brushWeight(distance, radius, 0f, falloff, i)
        }
    }
}

internal fun brushWeight(distance: Float, radius: Float, hardness: Float, falloff: BrushFalloff = BrushFalloff.SMOOTH, seed: Int = 0): Float {
    val x = ((distance / radius.coerceAtLeast(1f) - hardness) / (1f - hardness.coerceAtMost(0.95f))).coerceIn(0f, 1f)
    return falloff.weight(1f - x, seed)
}

/** Travel in raw px that equals one `]` press (one 1.2x step) in the Alt + right-drag radius gesture. */
internal const val BRUSH_RADIUS_STEP_PX = 12f

/** How near the first point, in screen pixels, a click closes the polygon lasso. */
internal const val POLYGON_CLOSE_PX = 8f

/** The most points a lasso selection request carries. */
internal const val LASSO_MAX_POINTS = 4096

/** How near, in screen pixels, a press must come to a free transform handle to take it. */
internal const val PAINT_TRANSFORM_HANDLE_PX = 8f

/** How far, in screen pixels, the quick selection brush moves before the stretch since the last piece is selected. */
internal const val QUICK_SELECT_STEP_PX = 12f

/** The brush size limit on documents smaller than this. */
internal const val MIN_BRUSH_SIZE_LIMIT = 512f

/** Vertical travel in raw px that spans the whole 0f..0.95f hardness range in the same gesture. */
internal const val BRUSH_HARDNESS_SPAN_PX = 200f

/** Drag distance before the gesture commits to radius or hardness; below it nothing is adjusted. */
internal const val BRUSH_AXIS_LOCK_PX = 12f

/** How many times larger one component of the drag must be than the other before it decides the axis. */
internal const val BRUSH_AXIS_DOMINANCE = 2f

/** Drag distance past which an ambiguous diagonal is settled by its larger component anyway. */
internal const val BRUSH_AXIS_FORCE_PX = 40f

/** How far from a vertex the weight readout still names it, in screen pixels. */
internal const val WEIGHT_READOUT_REACH_PX = 24f

/**
 * Radially pushes [point] away from the closest point on the stroke segment [from]→[to], by [amount] pixels.
 * Degenerate directions return [Offset.Zero] rather than a NaN — a NaN here would be committed to history.
 * The epsilon (instead of an exact zero test) also stops the sign from strobing as the cursor sweeps a vertex.
 */
internal fun inflateOffset(point: Offset, from: Offset, to: Offset, amount: Float): Offset {
    val result = CanvasDeformStroke.inflateOffset(CanvasBrushPoint(point.x, point.y), CanvasBrushPoint(from.x, from.y),
        CanvasBrushPoint(to.x, to.y), amount)
    return Offset(result.x, result.y)
}

internal fun distanceToSegment(p: Offset, a: Offset, b: Offset): Float {
    val d = b - a; val length = d.x * d.x + d.y * d.y
    val t = if (length < 1e-8f) 0f else (((p - a).x * d.x + (p - a).y * d.y) / length).coerceIn(0f, 1f)
    return (p - (a + d * t)).getDistance()
}

internal fun insidePolygon(p: Offset, polygon: List<Offset>): Boolean {
    var inside = false
    if (polygon.size < 3) return false
    var j = polygon.lastIndex
    for (i in polygon.indices) {
        val a = polygon[i]; val b = polygon[j]
        if ((a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) inside = !inside
        j = i
    }
    return inside
}

/**
 * Returns true if a mesh's screen-space [points] or bounding box intersect the [polygon] marquee.
 * For box marquee (`isLasso == false`), tests screen-space AABB overlap; for lasso, tests vertex inclusion
 * or polygon-center / bounding-box overlap.
 */
internal fun meshIntersectsMarquee(points: List<Offset>, polygon: List<Offset>, isLasso: Boolean): Boolean {
    if (points.isEmpty() || polygon.size < 3) return false
    var meshMinX = Float.MAX_VALUE; var meshMaxX = -Float.MAX_VALUE
    var meshMinY = Float.MAX_VALUE; var meshMaxY = -Float.MAX_VALUE
    for (p in points) {
        if (p.x < meshMinX) meshMinX = p.x; if (p.x > meshMaxX) meshMaxX = p.x
        if (p.y < meshMinY) meshMinY = p.y; if (p.y > meshMaxY) meshMaxY = p.y
    }
    var polyMinX = Float.MAX_VALUE; var polyMaxX = -Float.MAX_VALUE
    var polyMinY = Float.MAX_VALUE; var polyMaxY = -Float.MAX_VALUE
    for (p in polygon) {
        if (p.x < polyMinX) polyMinX = p.x; if (p.x > polyMaxX) polyMaxX = p.x
        if (p.y < polyMinY) polyMinY = p.y; if (p.y > polyMaxY) polyMaxY = p.y
    }
    if (meshMaxX < polyMinX || meshMinX > polyMaxX || meshMaxY < polyMinY || meshMinY > polyMaxY) return false
    if (!isLasso) return true
    if (points.any { insidePolygon(it, polygon) }) return true
    val center = Offset((meshMinX + meshMaxX) * 0.5f, (meshMinY + meshMaxY) * 0.5f)
    return insidePolygon(center, polygon)
}

/** Drag distance in pixels beyond which a press over another ArtMesh in edit mode becomes a vertex marquee. */
internal const val EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX = 5f

/** Maximum press-to-release duration (ms) for a brush tap to switch ArtMesh targets; holding longer stays on the current target. */
internal const val BRUSH_CLICK_MAX_MS = 260L
