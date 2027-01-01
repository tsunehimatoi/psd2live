package io.github.psd2live.ui

import io.github.psd2live.document.*
import io.github.psd2live.core.RigInformationOverlay

import io.github.psd2live.core.RigCanvasSupport

import io.github.psd2live.document.CanvasViewport

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.psd2live.core.*
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.transform
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshShapes
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.eval.*
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.*
import java.awt.image.BufferedImage
import kotlin.math.*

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
private val MANUAL_TOPOLOGY = setOf(
    "add_points", "insert_connected", "constrain_edge", "delete_edges", "release_edges", "retriangulate", "reconnect", "connect", "delete",
)

/** Above this many triangles the editor leaves the hand-placement pre-check to the reducer, off the UI thread. */
private const val PREJUDGE_TRIANGLES = 3000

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

internal class CanvasEditor(
    val viewModel: PSD2LiveViewModel,
    private val workspaceId: String = viewModel.state.value.activeWorkspace.id,
    private val canvasId: String = viewModel.state.value.activeCanvas.id,
) {
	/**
	 * The skeleton is a target of its own, like a drawable or a deformer: Object mode picks it and Skeleton
	 * mode poses or reshapes it. It is kept on this canvas rather than in the document selection because
	 * the armature is one per project; picking a layer or deformer anywhere drops it.
	 */
	var skeletonSelected by mutableStateOf(false)
		private set

    /**
     * Monotonic version counter bumped only when live artwork/puppet/hover-tint visuals change
     * (e.g. [preview], [gesturePuppet], [hoveredLayerId], [hoveredDeformerId]), keeping cursor/overlay-only
     * motion from re-recording the artwork pass.
     */
    @Volatile var artDrawVersion: Long = 0L
        private set

    /**
     * Monotonic version counter bumped on every live overlay or artwork visual change (cursor, marquee,
     * transform box drag bounds/angle, skeleton handles, plus every [artDrawVersion] bump).
     */
    @Volatile var overlayDrawVersion: Long = 0L
        private set

    /** True while the owning canvas viewport is actively rendering through [CompositedCanvas] on the GPU. */
    @Volatile internal var canvasComposited: Boolean = false
    /** True while an active non-composited Compose viewport drives [onFrameBegin] via [observeLiveDrawFallback]. */
    @Volatile internal var hasFallbackFrameDriver: Boolean = false

    private val liveDrawFallbackTick = mutableIntStateOf(0)
    @Volatile private var suppressLiveRedrawRequest = false
    @Volatile private var batchingOverlayDepth = 0
    @Volatile private var batchedOverlayDirty = false
    @Volatile private var batchedArtDirty = false

    @Volatile private var hoverEvaluatedThisFrame = false
    @Volatile private var hasPendingHoverState = false
    @Volatile private var pendingHoverPos: Offset = Offset.Zero
    @Volatile private var pendingHoverViewport: CanvasViewport? = null
    @Volatile private var pendingHoverCtrl: Boolean = false
    @Volatile private var pendingHoverShift: Boolean = false
    @Volatile private var flushingHover = false

    internal val hasCoalescedHover: Boolean get() = hasPendingHoverState
    internal var onHoverFlushed: (() -> Unit)? = null

    /** Observed inside non-composited fallback draws so software/headless rendering tracks live edits. */
    internal fun observeLiveDrawFallback(): Int = liveDrawFallbackTick.intValue

    private fun requestLiveRedraw() {
        if (suppressLiveRedrawRequest) return
        if (canvasComposited && io.github.psd2live.render.SkiaGpu.hasActiveCompositor()) {
            io.github.psd2live.render.SkiaGpu.requestAllRedraws()
        } else {
            liveDrawFallbackTick.intValue++
        }
    }

    private inline fun batchLiveNotifications(inFrameRender: Boolean = false, block: () -> Unit) {
        val prevSuppress = suppressLiveRedrawRequest
        if (inFrameRender) suppressLiveRedrawRequest = true
        batchingOverlayDepth++
        try {
            block()
        } finally {
            batchingOverlayDepth--
            if (batchingOverlayDepth == 0) {
                val artDirty = batchedArtDirty
                val overlayDirty = batchedOverlayDirty
                batchedArtDirty = false
                batchedOverlayDirty = false
                if (artDirty) {
                    artDrawVersion++
                    overlayDrawVersion++
                    requestLiveRedraw()
                } else if (overlayDirty) {
                    overlayDrawVersion++
                    requestLiveRedraw()
                }
            }
            suppressLiveRedrawRequest = prevSuppress
        }
    }

    internal fun notifyArtDraw() {
        if (batchingOverlayDepth > 0) {
            batchedArtDirty = true
            return
        }
        artDrawVersion++
        overlayDrawVersion++
        requestLiveRedraw()
    }

    internal fun notifyOverlayDraw() {
        if (batchingOverlayDepth > 0) {
            batchedOverlayDirty = true
            return
        }
        overlayDrawVersion++
        requestLiveRedraw()
    }

    /**
     * Called once per rendered frame before evaluating [artDrawVersion] / [overlayDrawVersion] so intra-frame
     * pointer hover samples coalesce to at most one hit-test per frame with zero 1-frame visual lag.
     */
    @Volatile private var dragEvaluatedThisFrame = false
    @Volatile private var hasPendingDragState = false
    @Volatile private var pendingDragPos: Offset = Offset.Zero
    @Volatile private var pendingDragViewport: CanvasViewport? = null
    @Volatile private var pendingDragShift = false
    @Volatile private var pendingDragAlt = false
    @Volatile private var pendingDragCtrl = false
    private var flushingDrag = false

    private fun canCoalesceActiveDrag(shift: Boolean): Boolean {
        val hasDriver = (canvasComposited && io.github.psd2live.render.SkiaGpu.hasActiveCompositor()) || hasFallbackFrameDriver
        if (!hasDriver) return false
        if (!dragging || busy || !moved) return false
        val stroke = meshStroke
        if (stroke != null) {
            return stroke.request.action == CanvasDeformStroke.Action.BRUSH ||
                stroke.request.action == CanvasDeformStroke.Action.SMOOTH ||
                stroke.request.action == CanvasDeformStroke.Action.INFLATE
        }
        if (swingHandle != null || interiorTool.dragging || featureTool.dragging ||
            simObstacleTool.dragging || simCollisionPaintTool.dragging || simTextureDirectionTool.dragging ||
            anchorDragging ||
            tool == CanvasTool.ARTMESH_SPLIT || subdividing ||
            glueStroking || weightStroking || isPainting || brushSelecting ||
            marquee.isNotEmpty() ||
            placementHandle != PlacementHandle.NONE
        ) {
            return false
        }
        return boxDrag || cageDragging || tool == CanvasTool.SELECT ||
            activeBezierAnchor != null || activeBezierHandle != null ||
            poseDrag != null || pathDragging
    }

    internal fun flushPendingDrag(inFrameRender: Boolean = false) {
        if (!hasPendingDragState || flushingDrag) return
        val vp = pendingDragViewport
        val pos = pendingDragPos
        val shift = pendingDragShift
        val alt = pendingDragAlt
        val ctrl = pendingDragCtrl
        hasPendingDragState = false
        pendingDragViewport = null
        if (vp == null) return
        val prevSuppress = suppressLiveRedrawRequest
        if (inFrameRender) suppressLiveRedrawRequest = true
        flushingDrag = true
        try {
            move(pos, vp, shift, alt, ctrl)
        } finally {
            flushingDrag = false
            suppressLiveRedrawRequest = prevSuppress
        }
    }

    private fun clearPendingDrag() {
        hasPendingDragState = false
        pendingDragViewport = null
        dragEvaluatedThisFrame = false
    }

    internal fun onFrameBegin() {
        hoverEvaluatedThisFrame = false
        dragEvaluatedThisFrame = false
        if (hasPendingHoverState) {
            flushPendingHover(inFrameRender = true)
            onHoverFlushed?.invoke()
        }
        if (hasPendingDragState) {
            flushPendingDrag(inFrameRender = true)
        }
    }

    internal fun flushPendingHover(inFrameRender: Boolean = false) {
        if (!hasPendingHoverState || flushingHover) return
        val vp = pendingHoverViewport
        val pos = pendingHoverPos
        val ctrl = pendingHoverCtrl
        val shift = pendingHoverShift
        hasPendingHoverState = false
        pendingHoverViewport = null
        if (vp == null) return
        flushingHover = true
        try {
            applyHoverNow(pos, vp, ctrl, shift, inFrameRender = inFrameRender)
        } finally {
            flushingHover = false
        }
    }

    private var skeletonEditing by mutableStateOf(false)
    internal var skeletonGestureActive by mutableStateOf(false)
        private set
    internal val skeletonGestureSpecChannel = kotlinx.coroutines.channels.Channel<io.github.psd2live.document.SkeletonSpec?>(
        kotlinx.coroutines.channels.Channel.CONFLATED,
    )
    @Volatile private var gestureSpecBacking: io.github.psd2live.document.SkeletonSpec? = null
    internal var gestureSpec: io.github.psd2live.document.SkeletonSpec?
        get() = gestureSpecBacking
        private set(value) {
            if (gestureSpecBacking !== value) {
                gestureSpecBacking = value
                skeletonGestureSpecChannel.trySend(value)
                notifyOverlayDraw()
            }
        }
    @Volatile private var gesturePuppetBacking: PuppetModel? = null
    internal var gesturePuppet: PuppetModel?
        get() = gesturePuppetBacking
        set(value) {
            if (gesturePuppetBacking !== value) {
                gesturePuppetBacking = value
                notifyArtDraw()
            }
        }
    private var skeletonGestureState: String? = null
    val skeletonDraft get() = if (skeletonEditing) gestureSpec ?: committedSkeleton else null

	private val boneSelection = BoneSelection()
	val selectedBoneIds: Set<String> get() = boneSelection.ids
	val selectedBoneId: String? get() = boneSelection.primary
	var skeletonEditSubTool by mutableStateOf(SkeletonEditSubTool.EDIT)
	var skeletonPoseSubTool by mutableStateOf(SkeletonPoseSubTool.AUTO)
	var transformBoneDescendants by mutableStateOf(false)
	var editBonesSymmetrically by mutableStateOf(false)
	var transferCopiedBoneBindings by mutableStateOf(false)
	var pendingSkeletonDrawableIds by mutableStateOf<Set<String>>(emptySet())
		private set
	var skeletonWeightDrawableId by mutableStateOf<String?>(null)
		private set
	var skeletonWeightSourceId by mutableStateOf<String?>(null)
	var skeletonWeightBrushMode by mutableStateOf(io.github.psd2live.core.SkeletonWeightBrushMode.ADD)
	var skeletonWeightRadius by mutableStateOf(40f)
	var skeletonWeightStrength by mutableStateOf(0.2f)
	var skeletonWeightReplaceValue by mutableStateOf(1f)
	var skeletonWeightInfluences by mutableStateOf(2)
	var skeletonWeightCutoff by mutableStateOf(0.001f)
	var skeletonWeightTransferMode by mutableStateOf(io.github.psd2live.core.SkeletonWeightTransferMode.INTERPOLATE)
	var skeletonWeightTransferTolerance by mutableStateOf(10f)
	var mirrorSkeletonWeights by mutableStateOf(false)
	var skeletonWeightBoneMapping by mutableStateOf<Map<String, String>>(emptyMap())
		private set

	/** The armature the panels show: the edit in progress, else the authored one. */
	val currentSkeleton: io.github.psd2live.document.SkeletonSpec? get() = skeletonDraft ?: committedSkeleton

	/** The authored armature, enabled or not, once it has bones. */
	val committedSkeleton: io.github.psd2live.document.SkeletonSpec?
		get() = state.rigEdits.skeleton?.takeIf { it.bones.isNotEmpty() }
			?: state.previewModel?.config?.rigEdits?.skeleton?.takeIf { it.bones.isNotEmpty() }

	/** Makes the skeleton the target, dropping any layer or deformer selection, and keeps the current mode if it still applies. */
	fun selectSkeleton(boneId: String? = null) {
		if (!takeSkeleton(boneId)) return
		settleModeOnTarget()
	}

	/**
	 * The target half of [selectSkeleton], without re-fitting the mode: entering Skeleton mode does that itself.
	 * Skeleton mode may also take the skeleton before there is one, [allowEmpty], and offers to create it.
	 */
	private fun takeSkeleton(boneId: String? = null, allowEmpty: Boolean = false): Boolean {
		val spec = committedSkeleton
		if (spec == null && !allowEmpty) return false
		if (!skeletonSelected) {
			skeletonSelected = true
			objects = emptySet()
			selection = emptyMap()
			viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
				it.copy(selectedLayerId = null, selectedLayerIds = emptySet(), selectedDeformerId = null)
			}
		}
		boneSelection.set((skeletonDraft ?: spec)?.let { s -> boneId?.takeIf { s.bone(it) != null } ?: selectedBoneId?.takeIf { s.bone(it) != null }
			?: s.bones.firstOrNull { !it.role.anchor }?.id })
		return true
	}

	/** Drops the skeleton target; an open edit is kept, not thrown away. */
	fun deselectSkeleton() {
		if (!skeletonSelected) return
		commitSkeletonDraft()
		skeletonSelected = false
		settleModeOnTarget()
	}

	/** Enters Skeleton mode on the Edit tool; without an armature the canvas offers to create one instead. */
	fun beginSkeletonEdit() {
		if (busy) return
		if (placement != null) cancelPlacement()
		skeletonEntrySerial++
		enterSkeletonMode(CanvasTool.SKELETON_EDIT)
	}

	/** An armature is being proposed and written; the create button waits for it. */
	var skeletonCreating by mutableStateOf(false)
		private set

	/** Proposes an armature from the layers' tags and opens it in the Edit tool; an existing one is just opened. */
	fun createSkeleton() {
		if (busy || skeletonCreating) return
		if (placement != null) cancelPlacement()
		ensureSkeleton { takeSkeleton(allowEmpty = true); enterSkeletonMode(CanvasTool.SKELETON_EDIT) }
	}

	/**
	 * Removes the whole armature as one history entry, dropping an open edit. Skeleton mode stays, now offering
	 * to create a new armature.
	 */
	fun deleteSkeleton() {
		if (busy || committedSkeleton == null) return
		skeletonEntrySerial++
		endSkeletonGesture(false)
		skeletonEditing = false
		boneSelection.set(null)
		pendingSkeletonDrawableIds = emptySet()
		skeletonWeightDrawableId = null
		if (hierarchyMode != EditHierarchyMode.SKELETON) skeletonSelected = false
		else if (tool == CanvasTool.SKELETON_POSE) tool = CanvasTool.SKELETON_EDIT
		error = null
		clearHover()
		viewModel.deleteSkeleton { failure -> if (failure != null) error = failure }
	}

	/** Enters Skeleton mode on the Pose tool, which turns the bones of an enabled armature. */
	fun beginSkeletonPose() {
		if (busy) return
		skeletonEntrySerial++
		if (committedSkeleton?.enabled != true) { error = tr("skeleton.pose.none"); return }
		enterSkeletonMode(CanvasTool.SKELETON_POSE)
	}

	/** Proposes an armature from the layers' tags when the project has none yet. */
	private var skeletonEntrySerial = 0L

	private fun ensureSkeleton(onReady: () -> Unit) {
		val serial = ++skeletonEntrySerial
		if (committedSkeleton != null) { onReady(); return }
		val started = viewModel.uiState.value
		val expected = viewModel.currentWorkspaceState() ?: return
		val spec = state.previewModel?.let { io.github.psd2live.core.SkeletonAutoBuilder.build(it) } ?: return
		if (spec.bones.isEmpty()) { error = tr("skeleton.create.empty"); return }
		skeletonCreating = true
		viewModel.setSkeleton(spec.copy(enabled = true), expected) { failure ->
			skeletonCreating = false
			val current = viewModel.uiState.value
			if (serial != skeletonEntrySerial || current.projectId != started.projectId ||
				current.projectOpenGeneration != started.projectOpenGeneration || current.activeWorkspace.id != workspaceId ||
				current.workspaces.none { it.id == workspaceId && it.canvases.any { canvas -> canvas.id == canvasId } }) return@setSkeleton
			if (failure != null) error = failure
			else if (committedSkeleton != null) onReady()
		}
	}

	private fun enterSkeletonMode(next: CanvasTool) {
		if (hierarchyMode != EditHierarchyMode.SKELETON) {
			modeBeforeSkeleton = hierarchyMode
			enterMode(EditHierarchyMode.SKELETON)
		}
		if (hierarchyMode == EditHierarchyMode.SKELETON) switchSkeletonTool(next)
	}

	/**
	 * Moves between the two Skeleton tools. The Edit tool works on a draft of the armature on the rest pose;
	 * going back to Pose writes the draft back, the way leaving the mode does.
	 */
	private fun switchSkeletonTool(next: CanvasTool) {
		error = null
		if (next == CanvasTool.SKELETON_POSE) {
			if (committedSkeleton?.enabled != true) { error = tr("skeleton.pose.none"); return }
			commitSkeletonDraft()
			tool = next
		} else {
			tool = CanvasTool.SKELETON_EDIT
			if (skeletonDraft == null) openSkeletonDraft()
		}
		clearHover()
	}

	/** The mode Skeleton mode was entered from, where cancelling an edit of a disabled armature returns. */
	private var modeBeforeSkeleton: EditHierarchyMode? = null

    private fun openSkeletonDraft() {
        val spec = committedSkeleton ?: return
        skeletonEditing = true
        pendingSkeletonDrawableIds = emptySet()
        if (selectedBoneId?.let(spec::bone) == null) boneSelection.set(spec.bones.firstOrNull { !it.role.anchor }?.id)
    }

    fun beginSkeletonGesture() {
        if (state.workspaceEditBusy || skeletonGestureState != null) return
        skeletonGestureState = viewModel.currentWorkspaceState()
        gestureSpec = committedSkeleton
        skeletonGestureActive = true
    }

    fun endSkeletonGesture(commit: Boolean) {
        val expected = skeletonGestureState ?: return
        val candidate = gestureSpec
        gestureSpec = null
        gesturePuppet = null
        skeletonGestureState = null
        skeletonGestureActive = false
        if (commit && candidate != null && candidate != committedSkeleton)
            viewModel.setSkeleton(candidate, expected) { failure -> if (failure != null) error = failure }
    }

    private fun editSkeletonDraft(vararg intents: SkeletonDraftIntent): io.github.psd2live.core.SkeletonDraftResult? {
        val spec = skeletonDraft ?: return null
        val preview = state.previewModel ?: return null
        if (state.workspaceEditBusy) return null
        return try {
            io.github.psd2live.core.SkeletonDraftEdits.applyAll(spec, preview, intents.toList()).also { result ->
                if (skeletonGestureState != null) gestureSpec = result.spec
                else if (result.spec != spec) viewModel.setSkeleton(result.spec) { failure -> if (failure != null) error = failure }
            }
        } catch (failure: IllegalArgumentException) {
            error = failure.message
            null
        }
    }

    fun commitSkeletonDraft() {
        endSkeletonGesture(true)
        skeletonEditing = false
    }

	/** Ends the edit, keeping it: on to posing when the armature is enabled, else back where the mode was entered from. */
	fun finishSkeletonEdit() {
		val enabled = skeletonDraft?.enabled ?: return
		commitSkeletonDraft()
		leaveSkeletonEdit(enabled)
	}

	/** Ends the edit and throws it away. */
	fun cancelSkeletonEdit() {
		if (skeletonDraft == null) return
		endSkeletonGesture(false)
		skeletonEditing = false
		leaveSkeletonEdit(committedSkeleton?.enabled == true)
	}

	private fun leaveSkeletonEdit(enabled: Boolean) {
		// The commit may still be landing, so the draft's own flag decides rather than the committed armature.
		if (enabled) { error = null; tool = CanvasTool.SKELETON_POSE; clearHover() }
		else setHierarchyMode(modeBeforeSkeleton?.takeIf { it != EditHierarchyMode.SKELETON } ?: EditHierarchyMode.SELECT)
	}

	/**
	 * Turns the skeleton off or back on. The bones are kept either way, so turning it back on loses nothing. While
	 * the Edit tool is open the flag belongs to its draft, which commits it with the rest of the edit.
	 */
	fun setSkeletonEnabled(enabled: Boolean) {
		if (skeletonEditing) { editSkeletonDraft(SkeletonDraftIntent.Enabled(enabled)); return }
		val committed = committedSkeleton ?: return
		if (committed.enabled != enabled) viewModel.setSkeleton(committed.copy(enabled = enabled))
	}

	fun selectBone(id: String?, additive: Boolean = false) {
		if (!additive || id == null) boneSelection.set(id) else boneSelection.toggle(id)
	}

	fun selectBones(ids: Set<String>, additive: Boolean = false) {
		val valid = ids.filterTo(linkedSetOf()) { skeletonDraft?.bone(it) != null }
		boneSelection.setAll(valid, additive)
	}

	fun transformSelectedBones(dx: Float = 0f, dy: Float = 0f, degrees: Float = 0f, scale: Float = 1f) {
		if (skeletonDraft == null) return
		editSkeletonDraft(SkeletonDraftIntent.Transform(selectedBoneIds, dx, dy, degrees, scale, transformBoneDescendants, editBonesSymmetrically))
	}

	fun selectSkeletonBindingDrawables(ids: Set<String>, additive: Boolean = false) {
		pendingSkeletonDrawableIds = if (additive) pendingSkeletonDrawableIds + ids else ids
	}

	fun toggleSkeletonBindingDrawable(id: String) {
		pendingSkeletonDrawableIds = if (id in pendingSkeletonDrawableIds) pendingSkeletonDrawableIds - id else pendingSkeletonDrawableIds + id
	}

	fun applySkeletonBindingBatch(unbind: Boolean = false) {
		if (skeletonDraft == null) return
		val bone = if (unbind) null else selectedBoneId ?: return
		val valid = model.drawables.map { it.id.raw }.toSet()
		editSkeletonDraft(SkeletonDraftIntent.Bind(pendingSkeletonDrawableIds.intersect(valid), bone))
		pendingSkeletonDrawableIds = emptySet()
	}

	fun selectSkeletonWeightDrawable(id: String?) {
		skeletonWeightDrawableId = id
		skeletonWeightBoneMapping = emptyMap()
	}

	fun activeSkeletonWeights(): io.github.psd2live.document.SkeletonWeightMap? = skeletonDraft?.let { spec ->
		skeletonWeightDrawableId?.let { io.github.psd2live.core.SkeletonManualWeights.capture(spec, model, it) }
	}

	fun prepareSkeletonWeightStroke(): Boolean {
		val spec = skeletonDraft ?: return false
		val id = skeletonWeightDrawableId ?: return false
		val bone = selectedBoneId ?: return false
		if (bone !in io.github.psd2live.core.SkeletonManualWeights.treeIds(spec, id)) return false
		// A stroke starts from the mesh's current weights, resampled once.
		return editSkeletonDraft(SkeletonDraftIntent.PaintWeights(id, bone, emptyList(), skeletonWeightRadius, skeletonWeightStrength,
			skeletonWeightBrushMode, skeletonWeightReplaceValue, capture = true)) != null
	}

	fun paintSkeletonWeights(pos: Offset, viewport: CanvasViewport) {
		val spec = skeletonDraft ?: return
		val id = skeletonWeightDrawableId ?: return
		val bone = selectedBoneId ?: return
		if (bone !in io.github.psd2live.core.SkeletonManualWeights.treeIds(spec, id) || spec.manualWeights[id] == null) return
		val target = meshTarget(model, id) ?: return
		val rest = spec.manualWeights.getValue(id).positions.toFloatArray()
		if (rest.size != target.geometry.points.size || target.indices.isEmpty()) return
		val point = DeformPathTools.bind(target.geometry.points, target.indices, viewport.canvasX(pos.x), viewport.canvasY(pos.y)).position(rest)
		editSkeletonDraft(SkeletonDraftIntent.PaintWeights(id, bone, listOf(point),
			skeletonWeightRadius, skeletonWeightStrength, skeletonWeightBrushMode, skeletonWeightReplaceValue, capture = false))
	}

    fun gradientSkeletonWeights(start: Offset, end: Offset, viewport: CanvasViewport,
                                initial: io.github.psd2live.document.SkeletonSpec) {
        val id = skeletonWeightDrawableId ?: return
        val bone = selectedBoneId ?: return
        val map = initial.manualWeights[id] ?: return
        val target = meshTarget(model, id) ?: return
        val points = target.geometry.points
        if (points.size != map.positions.size) return
        val surface = map.weights.indices.map { v -> CanvasBrushPoint(points[v * 2], points[v * 2 + 1]) }
        fun point(p: Offset) = CanvasBrushPoint(viewport.canvasX(p.x), viewport.canvasY(p.y))
        val reach = CanvasWeightAuthoring.gradient(surface, point(start), point(end))
        val base = FloatArray(map.weights.size) { map.weights[it][bone] ?: 0f }
        val values = CanvasWeightAuthoring.apply(base, reach, CanvasWeightAuthoring.Mode.SET, skeletonWeightReplaceValue)
        val weights = SkeletonManualWeights.replaceChannel(initial, map, bone, values.toList())
        editSkeletonDraft(SkeletonDraftIntent.Restore(initial.withManualWeights(id, weights)))
    }

	fun cleanupSkeletonWeights() {
		if (skeletonDraft == null || activeSkeletonWeights() == null) return
		editSkeletonDraft(SkeletonDraftIntent.CleanupWeights(skeletonWeightDrawableId ?: return, skeletonWeightInfluences, skeletonWeightCutoff))
	}

	fun resetSkeletonWeights() { skeletonWeightDrawableId?.let { id -> if (skeletonDraft != null) editSkeletonDraft(SkeletonDraftIntent.ClearWeights(id)) } }

	fun setSkeletonWeightBoneMapping(source: String, target: String) { skeletonWeightBoneMapping = skeletonWeightBoneMapping + (source to target) }

	fun effectiveSkeletonWeightBoneMapping(): Map<String, String> {
		val spec = skeletonDraft ?: return emptyMap()
		return SkeletonDraftEdits.weightMapping(spec, skeletonWeightSourceId ?: return emptyMap(), skeletonWeightDrawableId ?: return emptyMap(),
			skeletonWeightBoneMapping, mirrorSkeletonWeights)
	}

	private fun skeletonWeightTransfer(): SkeletonDraftIntent.TransferWeights? = SkeletonDraftIntent.TransferWeights(
		skeletonWeightSourceId ?: return null, skeletonWeightDrawableId ?: return null, skeletonWeightTransferMode,
		skeletonWeightTransferTolerance, mirrorSkeletonWeights, skeletonWeightBoneMapping)

	/** What the transfer would write, computed by the session on its own model, as the apply will be. */
	fun skeletonWeightTransferPreview(): io.github.psd2live.core.SkeletonManualWeights.Transfer? {
		val spec = skeletonDraft ?: return null
		val preview = state.previewModel ?: return null
		val transfer = skeletonWeightTransfer() ?: return null
		return runCatching { io.github.psd2live.core.SkeletonDraftEdits.transfer(spec, preview, transfer) }.getOrNull()
	}

	fun applySkeletonWeightTransfer() {
		if (skeletonDraft == null) return
		editSkeletonDraft(skeletonWeightTransfer() ?: return)
	}

	fun setBoneSymmetryAxis(x: Float) { if (x.isFinite() && skeletonDraft != null) editSkeletonDraft(SkeletonDraftIntent.SymmetryAxis(x)) }

	/** Match opposite-side layers only when their semantic/name match identifies one drawable. */
	fun boneMirrorDrawables(): Map<String, String> = state.previewModel?.let(SkeletonDraftEdits::mirrorDrawables).orEmpty()

	fun duplicateSelectedBones(mirror: Boolean = false) {
		if (skeletonDraft == null || selectedBoneIds.isEmpty()) return
		val result = editSkeletonDraft(SkeletonDraftIntent.Duplicate(selectedBoneIds, transformBoneDescendants, transferCopiedBoneBindings,
			mirror, tr(if (mirror) "skeleton.structure.mirrorSuffix" else "skeleton.structure.copySuffix"))) ?: return
		selectBones(result.selected.orEmpty())
	}

	fun subdivideSelectedBone(segments: Int) {
		if (skeletonDraft == null) return
		val result = editSkeletonDraft(SkeletonDraftIntent.Subdivide(selectedBoneId ?: return, segments)) ?: return
		selectBones(result.selected.orEmpty())
	}

	fun dissolveSelectedBone() {
		val draft = skeletonDraft ?: return
		val id = selectedBoneId ?: return
		if (!io.github.psd2live.core.SkeletonAuthoring.canDissolve(draft, id)) return
		val result = editSkeletonDraft(SkeletonDraftIntent.Dissolve(id)) ?: return
		selectBones(result.selected.orEmpty())
	}

	fun renameBone(id: String, name: String) {
		if (name.isBlank() || name.any(Char::isISOControl) || skeletonDraft?.bone(id) == null) return
		editSkeletonDraft(SkeletonDraftIntent.Rename(id, name))
	}

	fun setSelectedBoneParent(parentId: String?, connect: Boolean = false) {
		if (skeletonDraft == null) return
		editSkeletonDraft(SkeletonDraftIntent.Parent(selectedBoneId ?: return, parentId, connect))
	}

	fun moveBoneJoint(id: String, end: io.github.psd2live.document.BoneEnd, x: Float, y: Float) {
		if (skeletonDraft?.bone(id) == null) return
		editSkeletonDraft(SkeletonDraftIntent.MoveJoint(id, end, x, y, editBonesSymmetrically)) ?: return
		boneSelection.set(id)
	}

	/** Half width of the selected bone's joint blend band in canvas pixels; null returns it to automatic. */
	fun setBoneBlendWidth(width: Float?) {
		val draft = skeletonDraft ?: return
		val bone = draft.bone(selectedBoneId ?: return) ?: return
		editSkeletonDraft(SkeletonDraftIntent.BlendWidth(bone.id, width))
	}

	/** Makes the selected bones flexible chain segments, or rigid again. */
	fun setBonesFlex(enabled: Boolean) {
		val draft = skeletonDraft ?: return
		val ids = selectedBoneIds.filter { draft.bone(it)?.let { b -> b.role.limb } == true }.toSet()
		if (ids.isEmpty()) return
		editSkeletonDraft(SkeletonDraftIntent.Flex(ids, enabled))
	}

	/** Straightens the selected bone's flexible chain, or bends it back to the drawing. */
	fun straightenSelectedChain(enabled: Boolean) {
		val draft = skeletonDraft ?: return
		val bone = draft.bone(selectedBoneId ?: return)?.takeIf { it.flex } ?: return
		editSkeletonDraft(SkeletonDraftIntent.Straighten(bone.id, enabled))
	}

	/** The selected bone's joint limits in parameter degrees; each is kept on its own side of rest. */
	fun setBoneLimits(min: Float, max: Float) {
		val draft = skeletonDraft ?: return
		val bone = draft.bone(selectedBoneId ?: return) ?: return
		editSkeletonDraft(SkeletonDraftIntent.Limits(bone.id, min, max))
	}

	/** The skeleton the rig was built with, which is what the pose tool drives. */
	val bakedSkeleton: io.github.psd2live.document.SkeletonSpec?
		get() = (ikTargetPoseDraft ?: state.previewModel?.config?.rigEdits?.skeleton)?.takeIf { it.enabled }

	/** Bone under the pointer while the pose tool is armed, and the bone being dragged. */
	@Volatile private var poseHoverBacking: BoneHit? = null
	var poseHover: BoneHit?
		get() { flushPendingHover(); return poseHoverBacking }
		set(value) { if (poseHoverBacking != value) { poseHoverBacking = value; notifyOverlayDraw() } }
	var poseDrag by mutableStateOf<BoneHit?>(null)
	private var draggingIkTargetId: String? = null
	private var ikTargetDragOrigin: io.github.psd2live.document.SkeletonSpec? = null
	private var ikTargetDragValues: Map<ParameterId, Float>? = null
	private var ikTargetPoseDraft: io.github.psd2live.document.SkeletonSpec? = null

	/** Whether the pose tool shades each skinned mesh by the bones it follows. */
	var showSkeletonWeights by mutableStateOf(false)

	private var posedCache: Triple<PuppetModel, Map<ParameterId, Float>, List<PosedBone>>? = null
	private var posedCacheSpec: io.github.psd2live.document.SkeletonSpec? = null

	/** The bones where the current pose holds them, cached per model and pose: hover asks on every move. */
	fun posedBones(): List<PosedBone> {
		val puppet = model
		val values = viewModel.parameterScrubPose(state, state.parameterValues)
		posedCache?.let { (m, v, bones) -> if (m === puppet && v == values && posedCacheSpec === bakedSkeleton) return bones }
		return SkeletonPoseTool.posed(puppet, bakedSkeleton, values).also { posedCache = Triple(puppet, values, it); posedCacheSpec = bakedSkeleton }
	}

	fun beginPose(pos: Offset, viewport: CanvasViewport): Boolean {
		val targets = bakedSkeleton?.ikTargets.orEmpty()
		val target = targets.entries.firstOrNull { (_, t) -> t.enabled &&
			(Offset(viewport.x(t.x).toFloat(), (viewport.offsetY + t.y * viewport.scale).toFloat()) - pos).getDistance() <= 10f }
		if (target != null) {
			draggingIkTargetId = target.key; ikTargetDragOrigin = committedSkeleton
			ikTargetDragValues = state.parameterValues
			poseDrag = BoneHit(target.key, true); boneSelection.set(target.key)
			viewModel.beginParameterScrub(); return true
		}
		poseDrag = SkeletonPoseTool.hit(posedBones(), pos, viewport)
		poseDrag?.let { boneSelection.set(it.boneId) }
		if (poseDrag != null) viewModel.beginParameterScrub()
		return poseDrag != null
	}

	fun dragPose(pos: Offset, viewport: CanvasViewport, ik: Boolean) {
		draggingIkTargetId?.let { id ->
			val next = (ikTargetDragOrigin ?: return).withIkTarget(id, io.github.psd2live.document.SkeletonIkTarget(viewport.canvasX(pos.x), viewport.canvasY(pos.y)))
			ikTargetPoseDraft = next
			viewModel.setParameterValues(io.github.psd2live.core.SkeletonPoseSolver.solveTargets(model, next, viewModel.parameterScrubPose(state, state.parameterValues)))
			return
		}
		val hit = poseDrag ?: return
		val spec = bakedSkeleton ?: return
		val effectiveIk = skeletonPoseSubTool == SkeletonPoseSubTool.IK ||
			(skeletonPoseSubTool == SkeletonPoseSubTool.AUTO && (hit.tip || ik))
		viewModel.poseGestureTarget(hit.boneId, viewport.canvasX(pos.x), viewport.canvasY(pos.y), effectiveIk)
		val values = SkeletonPoseTool.drag(spec, posedBones(), hit, viewport.canvasX(pos.x), viewport.canvasY(pos.y), viewModel.parameterScrubPose(state, state.parameterValues),
			ik = ik, mode = skeletonPoseSubTool)
		if (values.isNotEmpty()) viewModel.setParameterValues(values)
	}

	fun endPose() {
		if (poseDrag != null) {
			poseDrag = null
			val targetId = draggingIkTargetId
			val target = targetId?.let { (ikTargetPoseDraft ?: ikTargetDragOrigin)?.ikTargets?.get(it) }
			draggingIkTargetId = null; ikTargetDragOrigin = null; ikTargetDragValues = null; ikTargetPoseDraft = null
			if (targetId != null) viewModel.endIkTargetScrub(targetId, target) else viewModel.endParameterScrub()
		}
	}

	/** The pose tool is armed and has a baked skeleton to drive. */
	fun posing(): Boolean = tool == CanvasTool.SKELETON_POSE && skeletonSelected &&
		hierarchyMode == EditHierarchyMode.SKELETON && bakedSkeleton != null

    fun inlinePoseAvailable(): Boolean = state.showSkeleton && bakedSkeleton != null && isRigMode

	fun hoverPose(pos: Offset, viewport: CanvasViewport) {
		poseHover = SkeletonPoseTool.hit(posedBones(), pos, viewport)
	}

	/** The bone under [pos] that an Object mode click would pick; a hidden armature picks nothing. */
	private fun objectModeBoneHit(pos: Offset, viewport: CanvasViewport): BoneHit? =
		bakedSkeleton?.takeIf { state.showSkeleton }?.let { SkeletonPoseTool.hit(posedBones(), pos, viewport) }

	/** Every bone and leg pose back at rest. */
	fun resetSkeletonPose() {
		viewModel.setParameterValues(SkeletonPoseTool.rest(bakedSkeleton))
	}

	fun saveSkeletonPose(name: String) {
		if (name.isBlank() || name.any(Char::isISOControl)) return
		val spec = committedSkeleton ?: return
		val values = model.parameters.associate { p -> p.id.raw to (state.parameterValues[p.id] ?: p.default).coerceIn(p.min, p.max) }
		viewModel.setSkeletonPoseMetadata(spec.withSavedPose(name, values))
	}

	fun applySavedSkeletonPose(name: String) {
		val saved = committedSkeleton?.savedPoses?.get(name) ?: return
		viewModel.setParameterValues(model.parameters.mapNotNull { p -> saved[p.id.raw]?.let { p.id to it.coerceIn(p.min, p.max) } }.toMap())
	}

	fun deleteSavedSkeletonPose(name: String) {
		val spec = committedSkeleton ?: return
		viewModel.setSkeletonPoseMetadata(spec.withoutSavedPose(name))
	}

	fun setSelectedBoneIk(settings: io.github.psd2live.document.SkeletonIkSettings) {
		val spec = skeletonDraft ?: committedSkeleton ?: return
		val bone = spec.bone(selectedBoneId ?: return) ?: return
		if (skeletonDraft != null) editSkeletonDraft(SkeletonDraftIntent.Ik(bone.id, settings)) else {
			viewModel.editBoneIk(bone.id, settings)
		}
	}

	fun pinSelectedBone() {
		val posed = posedBones().firstOrNull { it.bone.id == selectedBoneId } ?: return
		updateIkTarget(posed.bone.id, io.github.psd2live.document.SkeletonIkTarget(posed.tailX, posed.tailY))
	}

	fun updateIkTarget(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) {
		if (committedSkeleton == null) return
		viewModel.editIkTarget(id, target)
	}

	fun bindDrawableToSelectedBone(drawableId: String) {
		if (skeletonDraft == null) return
		editSkeletonDraft(SkeletonDraftIntent.Bind(setOf(drawableId), selectedBoneId))
	}

	fun unbindSkeletonDrawable(drawableId: String) {
		if (skeletonDraft == null) return
		editSkeletonDraft(SkeletonDraftIntent.Bind(setOf(drawableId), null))
	}

	fun addBone() {
		val draft = skeletonDraft ?: return
		val parent = draft.bone(selectedBoneId ?: return) ?: return
		createBone(parent.tailX, parent.tailY, parent.tailX, parent.tailY + 60f, parent.id)
	}

	/** Creation stays in the edit draft, sharing its finish/cancel and history behavior. */
	fun createBone(headX: Float, headY: Float, tailX: Float, tailY: Float, parentId: String? = null) {
		if (skeletonDraft == null) return
		val result = editSkeletonDraft(SkeletonDraftIntent.CreateBone(headX, headY, tailX, tailY, parentId)) ?: return
		result.selected?.singleOrNull()?.let { boneSelection.set(it) }
	}

	fun removeSelectedBone() {
		val draft = skeletonDraft ?: return
		val bone = draft.bone(selectedBoneId ?: return) ?: return
		if (bone.role.anchor || bone.role.body) return
		editSkeletonDraft(SkeletonDraftIntent.RemoveBone(bone.id)) ?: return
		boneSelection.set(bone.parentId)
	}

	fun setOptionalSkeletonChain(role: io.github.psd2live.document.BoneRole, enabled: Boolean) {
		require(role == io.github.psd2live.document.BoneRole.TAIL || role == io.github.psd2live.document.BoneRole.WING)
		if (skeletonDraft == null) return
		val result = editSkeletonDraft(SkeletonDraftIntent.OptionalChain(role, enabled)) ?: return
		if (selectedBoneId != null && result.spec.bone(selectedBoneId!!) == null) boneSelection.set(io.github.psd2live.document.SkeletonSpec.LOWER_BODY_ID)
	}
    val state: PSD2LiveState
        get() = viewModel.uiState.value.forCanvas(canvasId, workspaceId, CanvasMode.EDIT)
    internal fun selectLayer(id: String?) {
		if (id != null && viewModel.tryApplyClipMaskPick(id)) return
        endTemporaryWarp()
        viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
            it.copy(
                selectedReferenceId = null,
                selectedLayerId = id,
                selectedLayerIds = if (id == null) emptySet() else objects.takeIf { id in it } ?: setOf(id),
                selectedDeformerId = if (id != null) null else it.selectedDeformerId,
            )
        }
        viewModel.noteSelectionAnchor(id)
        ensureValidElementFocus()
    }
    private fun selectDeformer(id: String?) {
        endTemporaryWarp()
        viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
            it.copy(selectedDeformerId = id, selectedLayerId = if (id != null) null else it.selectedLayerId,
                selectedLayerIds = if (id != null) emptySet() else it.selectedLayerIds)
        }
        ensureValidElementFocus()
    }
    // Hover is an input-frame detail. Keeping it non-snapshot on this editor prevents a mouse move in one
    // canvas from emitting a document-wide state update or recomposing the viewport.
    @Volatile private var hoveredLayerIdBacking: String? = null
    var hoveredLayerId: String?
        get() { flushPendingHover(); return hoveredLayerIdBacking }
        private set(value) { hoveredLayerIdBacking = value }
    @Volatile private var hoveredDeformerIdBacking: String? = null
    var hoveredDeformerId: String?
        get() { flushPendingHover(); return hoveredDeformerIdBacking }
        private set(value) { hoveredDeformerIdBacking = value }

    private fun setHoveredItem(layerId: String?, deformerId: String?) {
        var changed = false
        if (hoveredLayerIdBacking != layerId) { hoveredLayerIdBacking = layerId; changed = true }
        if (hoveredDeformerIdBacking != deformerId) { hoveredDeformerIdBacking = deformerId; changed = true }
        if (changed) notifyArtDraw()
    }
    var viewport: CanvasViewport? = null
    var tool by mutableStateOf(CanvasTool.SELECT)

    // Top-right Hierarchy & Level state
    private var hierarchyModeState by mutableStateOf(EditHierarchyMode.DEFORM)

    /** True when the canvas is in the unified Rig workspace (DEFORM, or legacy SELECT alias). */
    val isRigMode: Boolean
        get() = hierarchyModeState == EditHierarchyMode.DEFORM || hierarchyModeState == EditHierarchyMode.SELECT

    /** Every mode change, whichever path makes it, brings up that mode's own display toggles. */
    var hierarchyMode: EditHierarchyMode
        get() = hierarchyModeState
        set(value) {
            val normalized = if (value == EditHierarchyMode.SELECT) EditHierarchyMode.DEFORM else value
            if (normalized == hierarchyModeState) return
            hierarchyModeState = normalized
            focusLevel = CanvasFocusLevel.OBJECT
            dismissPickMenu()
            if (normalized != EditHierarchyMode.DEFORM) lastWorkMode = normalized
            viewModel.switchHierarchyModeView(normalized, canvasId, workspaceId)
        }

    /** Two-level focus granularity inside Rig (DEFORM) mode: Object Focus vs Element Focus. */
    var focusLevel by mutableStateOf(CanvasFocusLevel.OBJECT)
        private set

    /** True when editing vertices/handles/paths in-place in Rig (DEFORM) mode without entering Rest EDIT mode. */
    val inElementFocus: Boolean
        get() = isRigMode && focusLevel == CanvasFocusLevel.ELEMENT

    /** True when operating on whole ArtMeshes / Warps / Rotations in Rig (DEFORM) mode. */
    val inObjectFocus: Boolean
        get() = isRigMode && focusLevel == CanvasFocusLevel.OBJECT

    /** Floating Alt+Click overlap Pick Menu state, null when closed. */
    var pickMenu by mutableStateOf<PickMenuState?>(null)
        private set

    /** Candidate currently hovered inside [pickMenu], driving live canvas outline preview. */
    private var pickMenuHoveredState by mutableStateOf<HierarchyPick?>(null)
    var pickMenuHovered: HierarchyPick?
        get() = pickMenuHoveredState
        set(value) {
            if (pickMenuHoveredState != value) {
                pickMenuHoveredState = value
                notifyOverlayDraw()
            }
        }

    /** Transient pill feedback on canvas (e.g. Ctrl+Click penetrate step `2/4: FrontHair`). */
    var transientFeedback by mutableStateOf<CanvasTransientFeedback?>(null)
        private set

    private var lastCtrlPickPos: Offset? = null
    private var lastCtrlPickIndex: Int = -1
    private var lastCtrlPickCandidates: List<String> = emptyList()

    internal val springLatch = SpringLoadedToolLatch()
    private var pendingSpringRestoreTool: CanvasTool? = null

    fun enterElementFocus(): Boolean {
        if (!isRigMode) return false
        val t = target() ?: return false
        if (t.kind != "mesh" && t.kind != "warp") return false
        if (focusLevel == CanvasFocusLevel.ELEMENT) return true
        dismissPickMenu()
        focusLevel = CanvasFocusLevel.ELEMENT
        hoveredPick = null
        isHoveringObject = false
        setHoveredItem(null, null)
        notifyOverlayDraw()
        return true
    }

    fun exitElementFocus(): Boolean {
        if (focusLevel == CanvasFocusLevel.OBJECT) return false
        focusLevel = CanvasFocusLevel.OBJECT
        selection = emptyMap()
        selectedEdges = emptySet()
        selectedFaces = emptySet()
        activePath = null
        pathPoint = -1
        pathDragging = false
        frameAngle = 0f
        transformAnchor = null
        clearHover()
        notifyOverlayDraw()
        return true
    }

    /**
     * Invariant guard: [focusLevel] must never stay stuck in [CanvasFocusLevel.ELEMENT] when the
     * selected target is null, non-editable (no model / generating / analyzing), a skeleton,
     * a rotation deformer, or outside Rig mode.
     *
     * Transient busy states (such as committing a parameter scrub/switch or an async edit) must
     * never kick the user out of Element Focus.
     */
    internal fun ensureValidElementFocus(): Boolean {
        if (focusLevel != CanvasFocusLevel.ELEMENT) return false
        if (!isRigMode || skeletonSelected || editSource == null || state.isGenerating || state.isAnalyzing) {
            return exitElementFocus()
        }
        val t = target()
        if (t == null || (t.kind != "mesh" && t.kind != "warp")) {
            return exitElementFocus()
        }
        return false
    }

    /**
     * Tab toggle: in DEFORM mode toggles Object Focus <-> Element Focus on the selected object;
     * from non-default modes returns cleanly to DEFORM Object Focus.
     */
    fun toggleFocusLevel(): Boolean {
        if (busy) return false
        dismissPickMenu()
        if (!isRigMode) {
            setHierarchyMode(EditHierarchyMode.DEFORM)
            return true
        }
        return if (inElementFocus) {
            exitElementFocus()
        } else {
            enterElementFocus()
        }
    }

    fun dismissPickMenu() {
        if (pickMenu != null || pickMenuHoveredState != null) {
            pickMenu = null
            pickMenuHovered = null
        }
    }

    fun selectPickCandidate(candidate: PickCandidate) {
        deselectSkeleton()
        selection = emptyMap()
        selectedEdges = emptySet()
        selectedFaces = emptySet()
        applyObjectPick(candidate.pick, null)
        dismissPickMenu()
    }

    fun clearTransientFeedback() {
        transientFeedback = null
    }

    fun showTransientFeedback(text: String, screenPos: Offset? = null, nowMs: Long = System.currentTimeMillis()) {
        transientFeedback = CanvasTransientFeedback(text = text, screenPos = screenPos, timestampMs = nowMs)
    }

    fun onSpringLoadedKeyDown(action: ShortcutAction, nowMs: Long = System.currentTimeMillis()): Boolean {
        val targetTool = SPRING_LOADED_ACTIONS[action] ?: return false
        if (busy) return false
        val latched = springLatch.onKeyDown(action, tool, targetTool, nowMs)
        if (latched) {
            pendingSpringRestoreTool = null
            activateTool(targetTool)
            return true
        }
        return false
    }

    fun onSpringLoadedKeyUp(action: ShortcutAction, nowMs: Long = System.currentTimeMillis()): Boolean {
        val restore = springLatch.onKeyUp(action, nowMs) ?: return false
        if (inGesture) {
            pendingSpringRestoreTool = restore
        } else {
            activateTool(restore)
        }
        return true
    }

    fun clearSpringLatch() {
        springLatch.clear()
        pendingSpringRestoreTool = null
    }

    /**
     * 5-stage deterministic Escape chain:
     * 1) Cancel active pick menu / drag / path / knife / placement / swing / tempWarp / session
     * 2) Clear vertex selection in Element Focus (or Rest Edit mode)
     * 3) Exit Element Focus back to Object Focus
     * 4) Exit non-default mode (EDIT / SIMULATE / SKELETON / PAINT) back to DEFORM
     * 5) Clear object selection
     */
    fun handleEscape(): EscapeStage {
        if (busy) return EscapeStage.NONE
        // Stage 1: active pick menu, session, or live gesture
        if (pickMenu != null) {
            dismissPickMenu()
            return EscapeStage.CANCEL_GESTURE
        }
        if (viewModel.swingSession != null) {
            viewModel.endSwing()
            return EscapeStage.CANCEL_GESTURE
        }
        if (tool == CanvasTool.INTERIOR && cancelInterior()) return EscapeStage.CANCEL_GESTURE
        if (tool == CanvasTool.FEATURE && cancelFeature()) return EscapeStage.CANCEL_GESTURE
        if (tool == CanvasTool.SIM_OBSTACLE && cancelSimObstacle()) return EscapeStage.CANCEL_GESTURE
        if (tool == CanvasTool.SIM_COLLISION_PAINT && cancelSimCollisionPaint()) return EscapeStage.CANCEL_GESTURE
        if (tool == CanvasTool.SIM_TEXTURE_DIRECTION && cancelSimTextureDirection()) return EscapeStage.CANCEL_GESTURE
        if (placement != null) {
            cancelPlacement()
            return EscapeStage.CANCEL_GESTURE
        }
        if (hasActiveInflatePin) {
            cancelInflatePin()
            return EscapeStage.CANCEL_GESTURE
        }
        if (tool == CanvasTool.MESH_POINT && (meshAddChainVertex != null || meshAddDragStartVertex != null)) {
            meshAddChainVertex = null
            meshAddChainDrawableId = null
            meshAddDragStartVertex = null
            meshAddDragCurrent = null
            meshAddPreviewBlocked = false
            notifyOverlayDraw()
            return EscapeStage.CANCEL_GESTURE
        }
        val hasActiveDraftOrGesture = inGesture || adjustingBrush || drawingPath ||
            draft.isNotEmpty() || knifeDraft.isNotEmpty() || marquee.isNotEmpty() ||
            poseDrag != null || paintTransform != null || paintSelectDraft.isNotEmpty() ||
            splitDragState != null || (splitSession?.drawingCurve == true) || deferredMode != null
        if (hasActiveDraftOrGesture) {
            deferredMode = null
            cancel()
            return EscapeStage.CANCEL_GESTURE
        }
        if (drawsTransformBox && transformCage?.isModified == true) {
            resetTransformCage()
            return EscapeStage.CANCEL_GESTURE
        }
        // Stage 2: clear vertex / edge / face / path selection in Element Focus or Edit mode
        val hasElementSelection = selection.values.any { it.isNotEmpty() } ||
            selectedEdges.isNotEmpty() || selectedFaces.isNotEmpty() || activePath != null
        if ((inElementFocus || hierarchyMode == EditHierarchyMode.EDIT) && hasElementSelection) {
            selection = emptyMap()
            selectedEdges = emptySet()
            selectedFaces = emptySet()
            activePath = null
            pathPoint = -1
            pathDragging = false
            frameAngle = 0f
            transformAnchor = null
            notifyOverlayDraw()
            return EscapeStage.CLEAR_VERTICES
        }
        // Stage 3: exit Element Focus back to Object Focus
        if (inElementFocus) {
            exitElementFocus()
            return EscapeStage.EXIT_ELEMENT_FOCUS
        }
        // Stage 4: exit non-default mode back to DEFORM
        if (!isRigMode) {
            setHierarchyMode(EditHierarchyMode.DEFORM)
            return EscapeStage.EXIT_TO_DEFORM
        }
        // Stage 5: clear object selection
        if (objects.isNotEmpty() || state.selectedLayerId != null || state.selectedDeformerId != null || skeletonSelected) {
            deselectSkeleton()
            selection = emptyMap()
            selectedEdges = emptySet()
            selectedFaces = emptySet()
            objects = emptySet()
            selectLayer(null)
            selectDeformer(null)
            frameAngle = 0f
            transformAnchor = null
            notifyOverlayDraw()
            return EscapeStage.CLEAR_OBJECTS
        }
        return EscapeStage.NONE
    }
    /** A warp's deform levels switched on, at least one: 1 its lattice points, 2 its Bezier anchors and handles over them. */
    var editLevels by mutableStateOf(setOf(2))
        private set

    /** The mode Tab returns to from Rig mode: the last non-Rig mode the canvas was in or asked for. */
    private var lastWorkMode = EditHierarchyMode.EDIT

    /**
     * The mode the user asked for that has no part to work on yet, waiting for the pick that gives it
     * one. Null whenever the canvas is in the mode it is showing.
     */
    var deferredMode by mutableStateOf<DeferredMode?>(null)
        private set

    /** What the status bar says while a request waits: it names the mode, so the click that put it there is not lost. */
    val deferredModePrompt: String?
        get() = deferredMode?.let { deferred ->
            if (deferred.tool in CREATION_TOOLS) tr(deferred.promptKey)
            else tr(deferred.promptKey, modeLabel(deferred.mode))
        }

    /**
     * Selection count, tool gesture shortcuts, waiting prompts and submit errors for the app status bar.
     * A waiting mode's prompt is read from the request itself rather than from [error], which any tool
     * press clears: the request stands until a pick answers it, and so has to the line asking for one.
     */
    fun statusBarMessage(
        selectedLayerId: String? = state.selectedLayerId,
        selectedDeformerId: String? = state.selectedDeformerId,
    ): CanvasStatusMessage {
        val waiting = deferredModePrompt
        error?.let { return CanvasStatusMessage(it, CanvasStatusTone.ERROR) }
        waiting?.let { return CanvasStatusMessage(it, CanvasStatusTone.WARNING) }
        if (busy) return CanvasStatusMessage(tr("editor.saving"), CanvasStatusTone.NORMAL)
        // Status bar is always composed; model may still be absent before any PSD is loaded. The document's puppet, not
        // the drag's preview: the hint depends only on what is selected, and reading the preview recomposes every frame.
        val source = editSource
        val target = source?.let { target(it, selectedLayerId, selectedDeformerId) }
        val hintKey = when {
            tool == CanvasTool.MESH_POINT -> "editor.meshPointHint"
            tool == CanvasTool.MESH_DELETE -> if (meshDeleteSubTool == MeshDeleteSubTool.ERASER) "editor.meshDelete.eraserHint" else "editor.meshDelete.clickHint"
            tool == CanvasTool.MESH_KNIFE -> "editor.knifeGestureHint"
            tool == CanvasTool.ARTMESH_SPLIT -> if (splitSession?.selectedCurve == null) "editor.split.drawHint" else "editor.split.hint"
            tool == CanvasTool.SUBDIVIDE -> "editor.subdivideHint"
            tool == CanvasTool.SELECT && target?.kind == "rotation" -> "editor.rotationGestureHint"
            tool == CanvasTool.CREATE_DEFORM_PATH -> "editor.pathHint"
            tool == CanvasTool.INFLATE -> if (inflateMode == InflateMode.BRUSH && isRigMode) "editor.brush.switchTargetHint" else "editor.inflateHint"
            tool in DEFORM_BRUSH_TOOLS && isRigMode -> "editor.brush.switchTargetHint"
            tool == CanvasTool.WEIGHT_PAINT -> "editor.weightHint"
            tool == CanvasTool.WEIGHT_GRADIENT -> "editor.weightGradientHint"
            tool == CanvasTool.SKELETON_EDIT -> skeletonEditSubTool.hintKey
            tool == CanvasTool.PAINT_TRANSFORM -> if (paintTransform == null) "editor.paintTransform.start" else "editor.paintTransform.hint"
            hierarchyMode == EditHierarchyMode.PAINT -> "editor.paintHint"
            hierarchyMode == EditHierarchyMode.SELECT && tool == CanvasTool.SELECT -> "editor.objectHint"
            hierarchyMode == EditHierarchyMode.EDIT && tool == CanvasTool.SELECT &&
                target?.kind == "mesh" &&
                source.deformPaths.any { it.drawableId.raw == target.id && it.editLevel == pathLevel } ->
                "editor.pathBindHint"
            // drawsTransformBox reads model via target(); only evaluate once a puppet exists.
            tool == CanvasTool.TRANSFORM -> "editor.transformHint"
            tool == CanvasTool.CREATE_WARP -> if (placement != null) "editor.placementDragHint" else "editor.createWarpHint"
            tool == CanvasTool.CREATE_ROTATION -> if (placement != null) "editor.placementRotationHint" else "editor.createRotationHint"
            else -> "editor.hint"
        }
        val glueCount = if (tool == CanvasTool.GLUE) glueMeshCount() else -1
        val hint = when {
            tool == CanvasTool.INTERIOR -> interiorTool.hint()
            tool == CanvasTool.FEATURE -> featureTool.hint()
            tool == CanvasTool.SIM_OBSTACLE -> simObstacleTool.hint()
            tool == CanvasTool.SIM_COLLISION_PAINT -> simCollisionPaintTool.hint()
            tool == CanvasTool.SIM_TEXTURE_DIRECTION -> simTextureDirectionTool.hint()
            tool == CanvasTool.GLUE && glueCount == 2 -> tr("editor.glueReadyHint")
            tool == CanvasTool.GLUE -> tr("editor.glueNeedTwo", glueCount)
            else -> tr(hintKey)
        }.let { expandShortcutMarkup(it, state.keymap) }
        val text = tr("editor.selectionCount", objects.size, vertices.size) + "   ·   " + hint
        val tone = if (tool == CanvasTool.GLUE && glueCount != 2) CanvasStatusTone.WARNING else CanvasStatusTone.NORMAL
        return CanvasStatusMessage(text, tone)
    }

    // Painting system state (L1)
    var paintColor by mutableStateOf(androidx.compose.ui.graphics.Color.Black)
    var paintSecondaryColor by mutableStateOf(androidx.compose.ui.graphics.Color.White)
    var paintBrushSize by mutableStateOf(16f)
    var paintPencilSize by mutableStateOf(4f)
    var paintEraserSize by mutableStateOf(24f)
    /** The line width of the shape tool; its own, so drawing a thin outline leaves the brush tip as it was. */
    var paintShapeSize by mutableStateOf(16f)
    var paintBlurSize by mutableStateOf(32f)
    /** The quick selection brush's size; its own, since it is sized to the region being picked rather than to a mark. */
    var paintQuickSelectSize by mutableStateOf(24f)

    /** The open document's longest side in pixels; 0 with nothing open. */
    val documentLongSide: Int
        get() = state.let { it.analysis ?: it.previewModel?.analysis }?.source?.let { maxOf(it.widthPx, it.heightPx) } ?: 0

    /**
     * The largest size any brush takes: never below [MIN_BRUSH_SIZE_LIMIT], and otherwise the document's longest
     * side, since a brush wider than the document has nothing more to cover - counted in the painted layer's own
     * pixels while painting one denser than the canvas.
     */
    val brushSizeLimit: Float
        get() = maxOf(MIN_BRUSH_SIZE_LIMIT, documentLongSide * (if (hierarchyMode == EditHierarchyMode.PAINT) paintPixelsPerShownUnit.coerceAtLeast(1f) else 1f))

    /**
     * How much larger brushes start on this document: 1 up to [io.github.psd2live.core.MeshResolution.REFERENCE_SIDE],
     * in proportion above it, so a default stroke covers the same share of a large document as of a small one.
     */
    val brushScale: Float
        get() = (documentLongSide.toFloat() / io.github.psd2live.core.MeshResolution.REFERENCE_SIDE).coerceAtLeast(1f)

    private var brushScaleApplied = 1f

    /**
     * Scales every brush size - paint, pencil, eraser, the deform and weight brushes - by the change in [brushScale]
     * since the last call, so the defaults suit a newly opened document and sizes the user picked keep their share
     * of it. Nothing happens with no document open.
     */
    fun fitBrushesToDocument() {
        if (documentLongSide <= 0) return
        val scale = brushScale
        if (scale == brushScaleApplied) return
        val k = scale / brushScaleApplied
        val limit = brushSizeLimit
        paintBrushSize = (paintBrushSize * k).coerceIn(1f, limit)
        paintPencilSize = (paintPencilSize * k).coerceIn(1f, limit)
        paintEraserSize = (paintEraserSize * k).coerceIn(1f, limit)
        paintShapeSize = (paintShapeSize * k).coerceIn(1f, limit)
        paintBlurSize = (paintBlurSize * k).coerceIn(1f, limit)
        paintQuickSelectSize = (paintQuickSelectSize * k).coerceIn(1f, limit)
        radius = (radius * k).coerceIn(1f, limit)
        skeletonWeightRadius = (skeletonWeightRadius * k).coerceIn(1f, limit)
        brushScaleApplied = scale
    }

    /** Edge softness of the paint and erase tips: 1 is a pen, 0 fades the whole tip to nothing. */
    var paintHardness by mutableStateOf(0.85f)

    /** The size the active paint tool draws at: pencil, eraser and shapes each keep their own. */
    var paintSize: Float
        get() = when (tool) {
            CanvasTool.PAINT_PENCIL -> paintPencilSize
            CanvasTool.PAINT_ERASER -> paintEraserSize
            CanvasTool.PAINT_SHAPE -> paintShapeSize
            CanvasTool.PAINT_BLUR -> paintBlurSize
            CanvasTool.PAINT_SELECT -> paintQuickSelectSize
            else -> paintBrushSize
        }
        set(value) {
            when (tool) {
                CanvasTool.PAINT_PENCIL -> paintPencilSize = value
                CanvasTool.PAINT_ERASER -> paintEraserSize = value
                CanvasTool.PAINT_SHAPE -> paintShapeSize = value
                CanvasTool.PAINT_BLUR -> paintBlurSize = value
                CanvasTool.PAINT_SELECT -> paintQuickSelectSize = value
                else -> paintBrushSize = value
            }
        }

    /**
     * The painted layer's own pixels per unit of its frame - the unit strokes are handed to the session in. Paint sizes
     * count those pixels, so a brush of 16 px paints 16 of the layer's pixels; 1 with no paint session.
     */
    val paintPixelsPerUnit: Float
        get() = paintSession?.let { sqrt(it.scaleX * it.scaleY) }?.takeIf { it.isFinite() && it > 0f } ?: 1f

    /**
     * Canvas units per unit of the painted layer's frame as the canvas shows it: the scale of the layer's transform,
     * which the tip ring and shape previews are drawn through. 1 with no paint session or an unscaled layer.
     */
    val paintShownScale: Float
        get() = paintSession?.frame?.let { sqrt(abs(it.a * it.d - it.b * it.c)) }?.takeIf { it.isFinite() && it > 0f } ?: 1f

    /** The painted layer's pixels per canvas unit as shown: how large a pixel of it looks against the canvas. */
    val paintPixelsPerShownUnit: Float
        get() = paintPixelsPerUnit / paintShownScale

    /** [paintPixelsPerShownUnit] the paint sizes were last chosen at: 1, the canvas, until a layer is painted. */
    private var paintSizeDensity = 1f

    /**
     * Converts every paint size to the layer just taken up so the tip keeps the size it had on screen: a layer with
     * ten pixels to each canvas unit takes ten times the pixels, so a brush picked on the canvas does not arrive as a
     * speck. The sizes stay in the layer's pixels and the readouts say so.
     */
    private fun keepPaintSizesOnScreen() {
        val density = paintPixelsPerShownUnit
        if (abs(density - paintSizeDensity) <= 1e-3f * paintSizeDensity) return
        val k = density / paintSizeDensity
        val limit = brushSizeLimit
        paintBrushSize = (paintBrushSize * k).coerceIn(1f, limit)
        paintPencilSize = (paintPencilSize * k).coerceIn(1f, limit)
        paintEraserSize = (paintEraserSize * k).coerceIn(1f, limit)
        paintShapeSize = (paintShapeSize * k).coerceIn(1f, limit)
        paintBlurSize = (paintBlurSize * k).coerceIn(1f, limit)
        paintQuickSelectSize = (paintQuickSelectSize * k).coerceIn(1f, limit)
        paintSizeDensity = density
    }

    /** Whether the active tool stamps the paint tip, which is what the brush keys and HUD act on. */
    val paintBrushActive: Boolean
        get() = hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_BRUSH_TOOLS

    /** Whether the selection tool is the quick selection brush, whose ring the canvas shows under the pointer. */
    val paintQuickSelectActive: Boolean
        get() = hierarchyMode == EditHierarchyMode.PAINT && tool == CanvasTool.PAINT_SELECT && paintSelectShape == PaintSelectShape.QUICK

    /**
     * The tip the active paint tool draws with: the tool's own size, the shared hardness - and, for the
     * pencil, a hard edge with no blending, which is what makes it a pencil.
     *
     * The tip is the one description of the mark, so the overlay previews it from the same profile the
     * stroke is rasterized with.
     */
    fun paintTip(): LayerPaintEngine.Tip = LayerPaintEngine.Tip(
        radius = paintSize / paintPixelsPerUnit / 2f,
        hardness = if (tool == CanvasTool.PAINT_PENCIL) 1f else paintHardness,
        antialias = tool != CanvasTool.PAINT_PENCIL,
        minRadius = 0.5f / paintPixelsPerUnit,
    )
    var paintOpacity by mutableStateOf(1f)
    var paintTolerance by mutableStateOf(32)
    var paintShapeFilled by mutableStateOf(false)

    // Painting assists and the tools after the shape (selection, gradient, blur).
    /** The stroke stabilizer's level, 0 off ([io.github.psd2live.core.PaintStabilizer]). */
    var paintStabilizer by mutableStateOf(0)
    /** Lock transparency: the tools colour only what is already painted, and the eraser paints the background colour. */
    var paintLockAlpha by mutableStateOf(false)
    /** The axes the brush tools mirror their strokes across, through the middle of the canvas. */
    var paintSymmetry by mutableStateOf(io.github.psd2live.core.PaintSymmetry.OFF)
    /** Off makes the bucket and the wand take every pixel of the colour, joined to the click or not. */
    var paintContiguous by mutableStateOf(true)
    /** The selection tool's face; changing it drops a polygon or lasso half drawn with the previous one. */
    var paintSelectShape: PaintSelectShape
        get() = paintSelectShapeState
        set(value) { if (value != paintSelectShapeState) paintSelectDraft = emptyList(); paintSelectShapeState = value }
    private var paintSelectShapeState by mutableStateOf(PaintSelectShape.RECTANGLE)
    var paintSelectOp by mutableStateOf(io.github.psd2live.core.PaintSelectionOp.REPLACE)
    /** The radius the Feather action softens the selection's edge over, in the layer's pixels. */
    var paintFeather by mutableStateOf(4f)
    /** How far Expand and Contract move the selection's edge, in the layer's pixels. */
    var paintSelectGrow by mutableStateOf(4f)
    var paintGradientRadial by mutableStateOf(false)
    var paintGradientEnd by mutableStateOf(PaintGradientEnd.BACKGROUND)
    /** How far the blur tip moves a pixel towards the blur under it, 0..1. */
    var paintBlurStrength by mutableStateOf(0.5f)
    /** The lasso or polygon outline being drawn, in canvas units; empty when none is. */
    var paintSelectDraft by mutableStateOf<List<Offset>>(emptyList())
        private set
    /** Where the last brush stroke ended, in canvas units: a Shift + click draws a straight line on from there. */
    private var paintLastEnd: Offset? = null
    private var paintStabilizerInHand: io.github.psd2live.core.PaintStabilizer? = null

    /**
     * Whether a fill, gradient, clear or selection change is being worked out off the UI thread: they can cover the
     * whole layer, so they run on [Dispatchers.Default] one after another, and the paint tools, undo and apply wait.
     */
    val paintWorking: Boolean get() = paintPending > 0
    private var paintPending by mutableStateOf(0)
    internal val paintWork = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    /** The session's background edits; cancelled with the session, a fresh one for the next. */
    private var paintSessionWork = kotlinx.coroutines.SupervisorJob(paintWork.coroutineContext[kotlinx.coroutines.Job])
    private var paintJob: kotlinx.coroutines.Job? = null

    /**
     * Queues [block] - one session edit - behind the ones already running in the background; a failure lands in
     * [error] as any canvas failure does. Nothing queued runs once the session has ended.
     */
    private fun paintInBackground(block: () -> Unit) {
        val work = paintSessionWork
        val previous = paintJob
        paintPending++
        paintJob = kotlinx.coroutines.CoroutineScope(work + kotlinx.coroutines.Dispatchers.Default).launch {
            val failure = try {
                previous?.join()
                ensureActive()
                block(); null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                null
            } catch (failure: Exception) {
                failure
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.Main) {
                // A session ended meanwhile has already let go of its count and its errors.
                if (work === paintSessionWork) {
                    paintPending--
                    failure?.let { error = it.message?.takeIf(String::isNotBlank) ?: "Failed requirement." }
                }
            }
        }
    }

    /**
     * Ends the paint session through [end] once its background edits are done: right away when none runs, else
     * after the one running has landed - off the UI thread, which would otherwise wait on the session's lock - with
     * the ones still queued dropped. The editor lets go of the session at once either way.
     */
    private fun retirePaintSession(end: (PaintSession) -> Unit) {
        val session = paintSession ?: return
        retirePaintSession(session, end)
    }

    private fun retirePaintSession(session: PaintSession, end: (PaintSession) -> Unit) {
        val work = paintSessionWork
        paintSessionWork = kotlinx.coroutines.SupervisorJob(paintWork.coroutineContext[kotlinx.coroutines.Job])
        paintJob = null
        paintPending = 0
        work.cancel()
        if (work.children.all { it.isCompleted }) { end(session); return }
        paintWork.launch {
            work.join()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { end(session) }
        }
    }

    /** Which of the shape tool's three faces is in hand. Its keys arm both the shape and the tool. */
    var paintShape by mutableStateOf(PaintShape.LINE)
        private set

    /** Takes [shape] in hand. The tool follows, so a shape's chord is enough to start drawing with it. */
    fun selectPaintShape(shape: PaintShape) {
        paintShape = shape
        activateTool(CanvasTool.PAINT_SHAPE)
    }

    /** Steps through the shapes, the way `Alt+B` steps through the deform brush's three. */
    fun cyclePaintShape() {
        val shapes = PaintShape.entries
        selectPaintShape(shapes[(paintShape.ordinal + 1) % shapes.size])
    }

    /** Puts the background colour in hand and the foreground into the background's place. */
    fun swapPaintColors() {
        val previous = paintColor
        paintColor = paintSecondaryColor
        paintSecondaryColor = previous
    }

    /** Black in hand and white behind it, as Photoshop's default colours. */
    fun resetPaintColors() {
        paintColor = androidx.compose.ui.graphics.Color.Black
        paintSecondaryColor = androidx.compose.ui.graphics.Color.White
    }

    var isPainting by mutableStateOf(false)
    /** True while the pointer is picking a colour rather than drawing one: the eyedropper's own
     *  gesture, or an Alt + left press over any paint tool. */
    var isSampling by mutableStateOf(false)

    /**
     * True while Alt is held. The pointer reports its modifiers only when it moves, so the key itself
     * latches this - it is what the eyedropper pointer follows, and a pointer that waited for the mouse
     * to twitch would not be there when the artist looks for it. Pointer events then correct it, since a
     * release that lands outside the canvas never reaches the key handler.
     */
    internal var altHeldVersion by mutableIntStateOf(0)
        private set
    @Volatile private var altHeldBacking: Boolean = false
    var altHeld: Boolean
        get() = altHeldBacking
        set(value) {
            if (altHeldBacking != value) {
                altHeldBacking = value
                altHeldVersion++
                notifyOverlayDraw()
            }
        }
    var paintStrokeStart by mutableStateOf<Offset?>(null)
    var paintStrokeCurrent by mutableStateOf<Offset?>(null)

    var paintSession by mutableStateOf<PaintSession?>(null)
    /** Where the live paint gesture was last seen: the far end of the segment still to be drawn. */
    private var lastPaintPoint: Offset? = null

    // Level 2 Bezier Deformer state
    var bezierState by mutableStateOf<BezierDeformerState?>(null)
    /** Persistently selected Level-2 Bezier anchor whose tangent handles stay visible and clickable after release. */
    var selectedBezierAnchor by mutableStateOf<Pair<Int, Int>?>(null)
    var activeBezierAnchor by mutableStateOf<Pair<Int, Int>?>(null)
    var activeBezierHandle by mutableStateOf<Triple<Int, Int, BezierHandleDir>?>(null)
    private var activeBezierHandleStart: Offset? = null
    @Volatile private var hoveredBezierAnchorBacking: Pair<Int, Int>? = null
    var hoveredBezierAnchor: Pair<Int, Int>?
        get() { flushPendingHover(); return hoveredBezierAnchorBacking }
        set(value) { if (hoveredBezierAnchorBacking != value) { hoveredBezierAnchorBacking = value; notifyOverlayDraw() } }
    @Volatile private var hoveredBezierHandleBacking: Triple<Int, Int, BezierHandleDir>? = null
    var hoveredBezierHandle: Triple<Int, Int, BezierHandleDir>?
        get() { flushPendingHover(); return hoveredBezierHandleBacking }
        set(value) { if (hoveredBezierHandleBacking != value) { hoveredBezierHandleBacking = value; notifyOverlayDraw() } }
    /** Hover-corridor anchor kept alive while the pointer travels from an anchor along its handle stems. */
    @Volatile private var stickyBezierHoverAnchorBacking: Pair<Int, Int>? = null
    var stickyBezierHoverAnchor: Pair<Int, Int>?
        get() { flushPendingHover(); return stickyBezierHoverAnchorBacking }
        set(value) { if (stickyBezierHoverAnchorBacking != value) { stickyBezierHoverAnchorBacking = value; notifyOverlayDraw() } }

    /** Anchors whose tangent handles should be rendered and prioritized for hit-testing right now. */
    internal fun revealedBezierAnchors(): Set<Pair<Int, Int>> = buildSet {
        selectedBezierAnchor?.let(::add)
        activeBezierAnchor?.let(::add)
        activeBezierHandle?.let { add(it.first to it.second) }
        hoveredBezierAnchor?.let(::add)
        hoveredBezierHandle?.let { add(it.first to it.second) }
        stickyBezierHoverAnchor?.let(::add)
    }

    var warpCreateGridRows by mutableStateOf(5)
    var warpCreateGridCols by mutableStateOf(5)
    var warpCreateBezierRows by mutableStateOf(2)
    var warpCreateBezierCols by mutableStateOf(2)
    var warpAddTo by mutableStateOf(WarpAddTo.PARENT_OF_SELECTED)
    var warpSizeStrategy by mutableStateOf(WarpSizeStrategy.SELECTION_BOUNDS)
    /** Explicit part for the next Warp/Rotation; null means inherit from the primary mesh. */
    var warpCreatePartId by mutableStateOf<String?>(null)
    /** Parent deformer id when [warpAddTo] is [WarpAddTo.SPECIFY_PARENT]. */
    var warpSpecifyParentId by mutableStateOf<String?>(null)
    /** Keep the create tool armed after a successful commit (Cubism sequential create). */
    var sequentialCreate by mutableStateOf(false)
    /**
     * Mode to restore when a create session ends. Set when arming a creation tool; cleared on cancel
     * or after a successful create that leaves the session.
     */
    private var createSessionReturnMode: EditHierarchyMode? = null
    /** Active Blender-style place-then-confirm session; null when not placing. */
    var placement by mutableStateOf<CreatePlacement?>(null)
        private set
    var placementHandle by mutableStateOf(PlacementHandle.NONE)
        private set
    /** The box handle a [PlacementHandle.BOX] drag holds. */
    private var placementBoxHandle = BoundingHandle.NONE
    /** The ghost box handle under the pointer, or the one a drag holds. */
    @Volatile private var placementHoverBacking: BoundingHandle = BoundingHandle.NONE
    var placementHover: BoundingHandle
        get() { flushPendingHover(); return placementHoverBacking }
        private set(value) { if (placementHoverBacking != value) { placementHoverBacking = value; notifyOverlayDraw() } }
    private var placementDragStart: Offset? = null
    private var placementDragSnapshot: CreatePlacement? = null
    var glueDistance by mutableStateOf(6f)
    /** When true, mesh A and mesh B are swapped relative to selection order. */
    var glueSwapped by mutableStateOf(false)
    var glueSubTool by mutableStateOf(GlueSubTool.BRUSH)
    var glueWeightMode by mutableStateOf(GlueWeightMode.BALANCE)
    var glueStrokeA by mutableStateOf<Set<Int>>(emptySet())
    var glueStrokeB by mutableStateOf<Set<Int>>(emptySet())
    private var glueStroking = false
    private var glueErasing = false

    /** The kind of vertex group the weight brush paints; each mesh has one group of each kind. */
    var weightGroupKind by mutableStateOf(VertexGroupKind.PIN)
    /** Unified Weight Binding source kind: simulation group, native Bone, or DeformerChain influence. */
    var weightBindingSourceKind by mutableStateOf(WeightBindingSourceKind.SIMULATION)
    /** Source ID when painting a Bone or DeformerChain influence (null = canvas root for DeformerChain). */
    var weightBindingSourceId by mutableStateOf<String?>(null)
    /** Optional specific DeformInfluence ID being painted. */
    var weightBindingInfluenceId by mutableStateOf<String?>(null)
    /** Blend mode used when creating/painting a DeformInfluence. */
    var weightInfluenceBlendMode by mutableStateOf(InfluenceBlendMode.WEIGHTED_SUM)
    /** Base intensity (0..1) used when creating/painting a DeformInfluence. */
    var weightInfluenceIntensity by mutableStateOf(1f)
    /** Cross-Layer Sync (Seam Sync): paint the exact same spatial weight field across overlapping meshes in one stroke. */
    var weightSyncCrossLayer by mutableStateOf(false)
    /** How strokes and gradients combine with the group; Alt swaps adding and subtracting for one stroke. */
    var weightPaintMode by mutableStateOf(WeightPaintMode.ADD)
    private var weightStroking = false
    /** The mode the stroke in hand runs in, Alt included; the options bar keeps showing [weightPaintMode]. */
    var weightStrokeMode by mutableStateOf(WeightPaintMode.ADD)
        private set
    /** Per edited mesh, the strongest reach the current stroke or gradient has at each vertex. */
    var weightStroke by mutableStateOf<Map<String, FloatArray>>(emptyMap())
        private set
    /** Alt as of the last pointer move, so the brush ring shows a subtracting stroke before it starts. */
    @Volatile private var weightAltHeldBacking: Boolean = false
    private var weightAltHeld: Boolean
        get() = weightAltHeldBacking
        set(value) { if (weightAltHeldBacking != value) { weightAltHeldBacking = value; notifyOverlayDraw() } }

    /** The mode the stroke in hand runs in, or the one a press right now would start. */
    fun weightStrokeModeShown(): WeightPaintMode =
        if (weightStroking) weightStrokeMode else WeightPaint.effective(weightPaintMode, weightAltHeld)

    /** The gradient being dragged, in screen space: start and end. */
    var weightGradient by mutableStateOf<Pair<Offset, Offset>?>(null)
        private set
    var brushSelecting by mutableStateOf(false)

    /**
     * The vertex selection of every edited target, keyed by target id: the drawable id for a mesh, the
     * deformer id for a lattice or a rotation. Edit mode edits all selected meshes at once, so one map
     * holds them all, glued points always whole (see [WeldGroups]). Outside Edit it only ever holds
     * the primary target.
     */
    var selection by mutableStateOf<Map<String, Set<Int>>>(emptyMap())

    /** The primary target's slice of [selection] - all the single-target tools ever need. */
    /**
     * The id of the target the selection is kept under: from the document's puppet ([selectionTarget]), so reading
     * [vertices] (the status bar does) does not read a drag's preview; the preview only for what exists in it alone.
     */
    private fun selectionTargetId(): String? = (selectionTarget() ?: target())?.id

    var vertices: Set<Int>
        get() = selectionTargetId()?.let { selection[it] }.orEmpty()
        set(value) {
            val id = selectionTargetId()
            val rest = if (hierarchyMode == EditHierarchyMode.EDIT) selection else emptyMap()
            selection = when {
                id == null -> emptyMap()
                value.isEmpty() -> rest - id
                else -> rest + (id to value)
            }
        }
    var radius by mutableStateOf(48f)

    /**
     * Deform's soft selection: a drag or transform of picked points also carries the points around them, each by the
     * [brushFalloff] share of the move its own place would make, out to [softRadius] canvas units from the nearest
     * picked point. It shapes the points of one edit; the committed command is the ordinary geometry it computes.
     */
    var softSelection by mutableStateOf(false)
    var softRadius by mutableStateOf(64f)
    var strength by mutableStateOf(0.5f)
    var hardness by mutableStateOf(0.35f)
    var brushShape by mutableStateOf(BrushShape.CIRCLE)
    var brushAngle by mutableStateOf(0f)
    var brushAspect by mutableStateOf(1f)
    /** How the deform brushes fade from core to rim. */
    var brushFalloff by mutableStateOf(BrushFalloff.SMOOTH)
    /** Independent per-domain brush presets so tuning Deform / Weight / Glue / Subdivide / Mesh Delete stay isolated. */
    private val brushPresetsByDomain = mutableMapOf<BrushPresetDomain, BrushPresetValues>()
    private var activeBrushPresetDomain: BrushPresetDomain = BrushPresetDomain.DEFORM

    private fun switchBrushPresetDomain(nextTool: CanvasTool) {
        val nextDomain = brushPresetDomainOf(nextTool) ?: return
        if (nextDomain == activeBrushPresetDomain) return
        brushPresetsByDomain[activeBrushPresetDomain] = BrushPresetValues(
            radius = radius,
            strength = strength,
            hardness = hardness,
            brushShape = brushShape,
            brushFalloff = brushFalloff,
            brushAngle = brushAngle,
        )
        activeBrushPresetDomain = nextDomain
        val saved = brushPresetsByDomain[nextDomain] ?: when (nextDomain) {
            BrushPresetDomain.DEFORM -> BrushPresetValues(48f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
            BrushPresetDomain.WEIGHT -> BrushPresetValues(40f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
            BrushPresetDomain.GLUE -> BrushPresetValues(40f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
            BrushPresetDomain.SUBDIVIDE -> BrushPresetValues(36f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
            BrushPresetDomain.MESH_DELETE -> BrushPresetValues(28f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
        }
        radius = saved.radius
        strength = saved.strength
        hardness = saved.hardness
        brushShape = saved.brushShape
        brushFalloff = saved.brushFalloff
        brushAngle = saved.brushAngle
    }
    /** The deform brushes only reach what is joined by edges to the part under the pointer. */
    var connectedOnly by mutableStateOf(false)
    /** Persistent direction toggle for the inflate brush; flipped by the options-bar chip and live Alt. */
    var inflateInvert by mutableStateOf(false)
    /** Operating mode for [CanvasTool.INFLATE]: [InflateMode.PIN] (fixed-point radial) or [InflateMode.BRUSH] (stroke). */
    var inflateMode by mutableStateOf(InflateMode.BRUSH)
    /** Fixed center point of the active [InflateMode.PIN] session in canvas coordinates (y-down), or null if unplanted. */
    var inflatePinCenter by mutableStateOf<Offset?>(null)
        private set
    /** Radius of the active [InflateMode.PIN] session in canvas pixels; synced with [radius] when planting a new pin. */
    var inflatePinRadius by mutableStateOf(60f)
        private set
    /** Signed strength of the active [InflateMode.PIN] session in `-1.0f..1.0f` (positive = inflate, negative = deflate). */
    var inflatePinStrength by mutableStateOf(0.35f)
        private set
    internal var inflatePinDragHandle by mutableStateOf(InflatePinHandle.NONE)
        private set
    @Volatile private var hoveredInflatePinHandleBacking: InflatePinHandle = InflatePinHandle.NONE
    internal var hoveredInflatePinHandle: InflatePinHandle
        get() { flushPendingHover(); return hoveredInflatePinHandleBacking }
        set(value) { if (hoveredInflatePinHandleBacking != value) { hoveredInflatePinHandleBacking = value; notifyOverlayDraw() } }
    private var inflatePinSource: PuppetModel? = null
    private var inflatePinWorkspaceState: String? = null
    private var inflatePinTargets: List<CanvasTarget> = emptyList()
    private var inflatePinPose: Map<String, Float> = emptyMap()
    private var inflatePinPendingCommands: List<JsonObject> = emptyList()
    private var inflatePinDragStartPos: Offset = Offset.Zero
    private var inflatePinDragStartStrength: Float = 0f
    private var inflatePinDragStartCenter: Offset = Offset.Zero

    val hasActiveInflatePin: Boolean
        get() = inflatePinCenter != null && inflatePinSource != null
    /** Live feedback only: the direction the next stroke would take right now. */
    @Volatile private var shrinksBacking: Boolean = false
    var shrinks: Boolean
        get() = shrinksBacking
        set(value) { if (shrinksBacking != value) { shrinksBacking = value; notifyOverlayDraw() } }
    /** True while Alt + right-drag is retuning the brush; the overlay keys its HUD and feather fill off it. */
    var adjustingBrush by mutableStateOf(false)
        private set
    /** Which parameter the live adjustment latched onto; null until the drag clears the lock threshold. */
    var brushAxis by mutableStateOf<BrushAdjustAxis?>(null)
        private set
    var pathWidth by mutableStateOf(DeformPath.DEFAULT_WIDTH)
    var pathLevel by mutableStateOf(2)
    var pathHardness by mutableStateOf(DeformPath.DEFAULT_HARDNESS)
    var pathClosed by mutableStateOf(false)
    var activePath by mutableStateOf<String?>(null)
    var pathPoint by mutableStateOf(-1)
    /** Path-handle hover index; kept separate from [hoveredVertex] so mesh points are not lit by accident. */
    @Volatile private var hoveredPathPointBacking: Int? = null
    var hoveredPathPoint: Int?
        get() { flushPendingHover(); return hoveredPathPointBacking }
        set(value) { if (hoveredPathPointBacking != value) { hoveredPathPointBacking = value; notifyOverlayDraw() } }
    /** True only while the current gesture began on a path control point — not while a path point is merely selected. */
    private var pathDragging = false
    var drawingPath by mutableStateOf(false)
    var draftPathId by mutableStateOf<String?>(null)
    var draft by mutableStateOf(emptyList<Pair<Float, Float>>())
    /** Whether the Edit overlay renders cursor-following visuals (brush ring, hover pill, drag readout, etc.). */
    private fun overlayTracksCursor(): Boolean {
        if (dragging || adjustingBrush || drawingPath || knifing || pointing) return true
        if (hierarchyMode == EditHierarchyMode.PAINT) return true
        if (tool == CanvasTool.BRUSH_SELECT || tool == CanvasTool.GLUE || tool == CanvasTool.WEIGHT_PAINT ||
            tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.ARTMESH_SPLIT ||
            tool == CanvasTool.SIM_COLLISION_PAINT || tool == CanvasTool.SIM_TEXTURE_DIRECTION
        ) return true
        if (inObjectFocus && (hoveredLayerIdBacking != null || hoveredDeformerIdBacking != null) && pickMenu == null) return true
        if (hoveredHandleBacking != BoundingHandle.NONE || hoveredCageHandleBacking != CageHandle.None) return true
        return false
    }

    @Volatile private var cursorBacking: Offset? = null
    var cursor: Offset?
        get() = cursorBacking
        set(value) {
            if (cursorBacking != value) {
                cursorBacking = value
                notifyOverlayDraw()
            }
        }
    @Volatile private var marqueeBacking: List<Offset> = emptyList()
    internal var hasMarquee by mutableStateOf(false)
        private set
    var marquee: List<Offset>
        get() = marqueeBacking
        set(value) {
            if (marqueeBacking != value) {
                marqueeBacking = value
                val nonEmpty = value.isNotEmpty()
                if (hasMarquee != nonEmpty) hasMarquee = nonEmpty
                notifyOverlayDraw()
            }
        }
    @Volatile private var previewModelState: PuppetModel? = null

    /**
     * What the canvas shows while an edit is pending. Every tool's preview passes through here: the copies over the
     * bangs are made anew from their originals as the preview has them ([SeeThroughLayers.refresh]), as the commit will.
     */
    var preview: PuppetModel?
        get() = previewModelState
        set(value) {
            val next = value?.let { io.github.psd2live.core.SeeThroughLayers.refresh(it, state.previewModel) }
            if (previewModelState !== next) {
                previewModelState = next
                notifyArtDraw()
            }
        }
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var space by mutableStateOf(false)
    var axis by mutableStateOf<String?>(null)
    private var deformationParameters by mutableStateOf<List<String>>(emptyList())
    var snapDeformationToKeys by mutableStateOf(true)
    var geometryEditStage by mutableStateOf("final")
        private set
    private var capturedEditStage: String? = null
    private var stageSourceOwner: RigPreviewModel? = null
    private var stageSourceKey: String? = null
    private var stageSourcePuppet: PuppetModel? = null
    private val effectiveEditStage get() = if (hierarchyMode == EditHierarchyMode.DEFORM) capturedEditStage ?: geometryEditStage else "auto"
    private val previewEditStage get() = if (hierarchyMode == EditHierarchyMode.PAINT) "final" else capturedEditStage ?: geometryEditStage
    internal val editSource: PuppetModel?
        get() {
            val current = state.previewModel ?: return null
            val stage = effectiveEditStage
            if (stage == "auto" || stage == "final") return current.rig.puppet
            if (stageSourceOwner !== current || stageSourceKey != stage) {
                stageSourceOwner = current; stageSourceKey = stage
                stageSourcePuppet = runCatching { GeometryEditStages.resolve(current, stage).puppet }.getOrNull()
            }
            return stageSourcePuppet
        }
    /** Static edit-stage puppet (non-live); reflects the stack cursor across Edit/Deform/Select modes. */
    internal val stagePuppet: PuppetModel?
        get() {
            val current = state.previewModel ?: return null
            val stage = previewEditStage
            if (stage == "auto" || stage == "final") return null
            if (stageSourceOwner !== current || stageSourceKey != stage) {
                stageSourceOwner = current; stageSourceKey = stage
                stageSourcePuppet = runCatching { GeometryEditStages.resolve(current, stage).puppet }.getOrNull()
            }
            return stageSourcePuppet
        }
    /** The renderer and tools use the same selected stage, including while no gesture is active. */
    val displayPuppet: PuppetModel? get() { flushPendingDrag(); return gesturePuppet ?: preview ?: stagePuppet }
    fun geometryEditStages(): List<String> = if (state.previewModel?.modifierEvaluation == null) listOf("final") else
        listOf("base") + state.previewModel!!.modifierEvaluation!!.entries
            .filter { it.status == io.github.psd2live.core.modifier.ModifierStatus.ACTIVE }
            .map { entry ->
                if (entry.instance.type == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE) "modifier:${entry.instance.id}"
                else "after:${entry.instance.id}"
            } +
            listOf("final")
    private fun stageInstanceId(stage: String): String? = when {
        stage.startsWith("modifier:") -> stage.removePrefix("modifier:")
        stage.startsWith("after:") -> stage.removePrefix("after:")
        else -> null
    }
    fun geometryEditStageLabel(stage: String): String {
        val id = stageInstanceId(stage) ?: return tr("editor.deformation.stage.$stage")
        val entry = state.previewModel?.modifierEvaluation?.entries?.firstOrNull { it.instance.id == id }
        val name = entry?.instance?.config?.get("name")?.jsonPrimitive?.contentOrNull
            ?: entry?.instance?.type?.let { if (it == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE) tr("modifier.authorEdits") else io.github.psd2live.ui.views.modifierName(it) }
            ?: stage
        return if (entry?.instance?.type == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE) name
        else tr("editor.deformation.stage.after", name, id)
    }
    fun geometryEditStageDescription(stage: String): String {
        val id = stageInstanceId(stage) ?: return tr("editor.deformation.stage.$stage.desc")
        val entry = state.previewModel?.modifierEvaluation?.entries?.firstOrNull { it.instance.id == id }
        val name = entry?.instance?.config?.get("name")?.jsonPrimitive?.contentOrNull
            ?: entry?.instance?.type?.let { if (it == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE) tr("modifier.authorEdits") else io.github.psd2live.ui.views.modifierName(it) }
            ?: stage
        return tr("editor.deformation.stage.after.desc", name, id)
    }
    fun changeGeometryEditStage(stage: String) {
        if (busy || dragging) return
        val normalized = if (stage == "auto") "final" else stage
        try {
            if (normalized != "final" || state.previewModel?.modifierEvaluation != null) {
                GeometryEditStages.resolve(requireNotNull(state.previewModel), normalized)
            }
            cancel(); geometryEditStage = normalized
            vertices = emptySet(); selectedEdges = emptySet(); selectedFaces = emptySet()
            error = null
        } catch (failure: IllegalArgumentException) { error = failure.message }
    }
    /** When editing at `after:<id>`, advance the stack cursor onto the newly created/updated manual stage right after `<id>`. */
    private fun advanceAfterStageCursor() {
        if (!geometryEditStage.startsWith("after:")) return
        val afterId = geometryEditStage.removePrefix("after:")
        val stack = state.previewModel?.modifierEvaluation?.stack ?: return
        val idx = stack.instances.indexOfFirst { it.id == afterId }
        val next = stack.instances.getOrNull(idx + 1) ?: return
        if (next.type == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE && next.enabled) {
            geometryEditStage = "modifier:${next.id}"
        }
    }
    private fun editStageCommand(command: JsonObject): JsonObject {
        val op = command["op"]?.jsonPrimitive?.contentOrNull
        val stageForOp = when {
            hierarchyMode == EditHierarchyMode.DEFORM -> capturedEditStage ?: geometryEditStage
            hierarchyMode == EditHierarchyMode.SELECT &&
                op in setOf("canvas_geometry", "set", SceneBezierEdits.OP) ->
                capturedEditStage ?: geometryEditStage
            else -> "auto"
        }
        return GeometryEditStages.withStage(GeometryEditIntent.withMode(command, capturedCorrectionMode ?: geometryCorrectionMode), stageForOp)
    }
    private fun snapEditToNearestKeys(kind: String, id: String, onReady: () -> Unit): Boolean =
        snapEditTargetsToNearestKeys(listOf(kind to id), onReady)
    private fun snapEditTargetsToNearestKeys(targets: List<Pair<String, String>>, onReady: () -> Unit): Boolean {
        val source = editSource ?: return true
        val targetAxes = targets.flatMap { (kind, id) -> source.keyformAxesFor(kind, id) }
        val parameterAxes = source.parameterKeyMarks().mapNotNull { (parameterId, marks) ->
            val keys = marks.allKeys
            if (keys.isEmpty()) null else KeyformAxis(parameterId, keys.toFloatArray())
        }
        return viewModel.snapAxesToNearestKeysOnModel(targetAxes + parameterAxes, source, onReady)
    }
    var geometryCorrectionMode by mutableStateOf("delta")
    private var capturedCorrectionMode: String? = null
    var parameter: String?
        get() = deformationParameters.firstOrNull()
        set(value) { deformationParameters = listOfNotNull(value) }

    internal fun selectDeformationParameters(ids: Collection<ParameterId>) {
        if (ids.size == 1) {
            val single = ids.first().raw
            if (deformationParameters.size == 1 && deformationParameters[0] == single) return
        }
        val next = ids.map { it.raw }.distinct()
        if (deformationParameters != next) deformationParameters = next
    }

    /** The parameters the panel last set, the first of them [parameter]. */
    internal fun deformationParameterIds(): List<String> = deformationParameters

    /**
     * Draws a screen point to the canvas's grid and guides, or null while snapping is off. The viewport sets it;
     * a drag applies it to the grabbed point, not the pointer, so the point itself lands on the line.
     */
    internal var snapScreenPoint: ((Offset) -> Offset)? = null
    /** Where the point a drag grabbed sat on screen at the press, found on the drag's first move. */
    private var snapAnchor: Offset? = null

    /** The drag's pointer moved so that the grabbed point, not the pointer, meets the line it is drawn to. */
    private fun snappedDrag(pos: Offset, t: CanvasTarget, viewport: CanvasViewport): Offset {
        val snap = snapScreenPoint ?: return pos
        // Only a move snaps: a rotate or scale handle turned by a point's offset would jump in angle or size.
        if (boxDrag && activeHandle != BoundingHandle.NONE && activeHandle != BoundingHandle.BODY) return pos
        val anchor = snapAnchor ?: run {
            val candidates = if (boxDrag) initialScreenPoints.flatMapIndexed { item, points ->
                val indices = dragIndices.getOrElse(item) { points.indices.toSet() }
                points.filterIndexed { i, _ -> i in indices }
            } else screen(t.geometry.points, t, viewport).filterIndexed { i, _ -> i in vertices }
            (candidates.minByOrNull { (it - start).getDistance() } ?: start).also { snapAnchor = it }
        }
        return start + (snap(anchor + (pos - start)) - anchor)
    }

    /** With [shift], the drag keeps only the larger of its two screen components, as Cubism's Shift drag does. */
    private fun straightened(pos: Offset, shift: Boolean): Offset {
        if (!shift) return pos
        val d = pos - start
        return if (abs(d.x) >= abs(d.y)) Offset(pos.x, start.y) else Offset(start.x, pos.y)
    }

    /** Whether the pointer is over one of the editor's own handles, which a press takes before a guide. */
    internal fun hoversHandle(): Boolean = hoveredVertex != null || hoveredMeshVertex != null || hoveredPathPoint != null ||
        hoveredHandle != BoundingHandle.NONE || hoveredCageHandle != CageHandle.None ||
        hoveredBezierAnchor != null || hoveredBezierHandle != null ||
        swingHover != null || placementHover != BoundingHandle.NONE
    private var activeElementMode by mutableStateOf(0)
    var elementMode: Int
        get() = activeElementMode
        set(value) {
            if (activeElementMode != value) { selectedEdges = emptySet(); selectedFaces = emptySet() }
            activeElementMode = value.coerceIn(0, 2)
        }
    /** Whether the mode picks a mesh's points by vertex, edge or face ([elementMode]): Deform and Edit alike. */
    fun pointElementModes(): Boolean = hierarchyMode == EditHierarchyMode.EDIT || hierarchyMode == EditHierarchyMode.DEFORM

    var selectedEdges by mutableStateOf<Set<MeshElement.Edge>>(emptySet())
    var selectedFaces by mutableStateOf<Set<Int>>(emptySet())

    /**
     * The faces the last topology op created, drawn faintly so a provisional patch reads as a patch.
     * Session-only and never persisted: "this is provisional" is a statement about the editing session,
     * not about the document. Dropped by the next commit or cancel, because after either the indices may
     * no longer mean what they meant.
     */
    var topologyFills by mutableStateOf<TopologyFill?>(null)

    /** The knife's anchors, in click order. Empty when no cut is being drawn. */
    var knifeDraft by mutableStateOf<List<MeshRefinementOps.KnifeAnchor>>(emptyList())

    /** The drawable [knifeDraft] belongs to, so switching targets drops a cut that could not apply. */
    private var knifeDrawableId: String? = null

    /**
     * What the open Warp/Rotation placement, knife cut and path were started on. Their later inputs and confirm
     * are read against this capture, so an edit made elsewhere meanwhile is a conflict, not a reinterpretation.
     */
    private var placementInput: CanvasInputBuffer<Unit, DrawableSpaceMapping>? = null
    private var knifeInput: CanvasInputBuffer<MeshRefinementOps.KnifeAnchor, CanvasTarget>? = null
    private var pathInput: CanvasInputBuffer<Pair<Float, Float>, CanvasTarget>? = null

    private fun draftScope() = viewModel.uiState.value.let {
        CanvasDraftScope(it.projectId, it.projectOpenGeneration, it.activeWorkspace.id, canvasId)
    }

    private fun <I, F> startInput(targetId: String, frame: F, inputs: List<I>): CanvasInputBuffer<I, F>? {
        val expected = viewModel.currentWorkspaceState() ?: return null
        val source = state.previewModel ?: return null
        return CanvasInputBuffer(expected, draftScope(), source, state.parameterValues.toMap(), targetId, frame, inputs)
    }

    /** The only say the artist has over snapping: how close, in screen pixels, counts as "on" a vertex or an
     *  edge. Snapping itself is not optional - outside this radius a click always drops a new point. */
    var knifeSnapRadius by mutableStateOf(10f)

    /** Where the next click would land: the snapped vertex or edge, or the pointer itself. */
    @Volatile private var knifeHoverBacking: Offset? = null
    var knifeHover: Offset?
        get() { flushPendingHover(); return knifeHoverBacking }
        set(value) { if (knifeHoverBacking != value) { knifeHoverBacking = value; notifyOverlayDraw() } }

    /** "vertex" or "edge" while [knifeHover] sits on a snap target, null while it is a free point. */
    @Volatile private var knifeSnapKindBacking: String? = null
    var knifeSnapKind: String?
        get() { flushPendingHover(); return knifeSnapKindBacking }
        set(value) { if (knifeSnapKindBacking != value) { knifeSnapKindBacking = value; notifyOverlayDraw() } }

    /** Legacy face accessor synced with [CanvasTool.MESH_POINT] vs [CanvasTool.MESH_KNIFE]. */
    var meshPointMode by mutableStateOf(MeshPointMode.POINT)
        private set

    /** Activates either [CanvasTool.MESH_POINT] (Add/Connect) or [CanvasTool.MESH_KNIFE] (Knife Cut). */
    fun selectMeshPointMode(mode: MeshPointMode) {
        meshPointMode = mode
        activateTool(if (mode == MeshPointMode.LINE) CanvasTool.MESH_KNIFE else CanvasTool.MESH_POINT)
    }

    /** Whether the dedicated Crease Knife tool is in hand. */
    val knifing: Boolean get() = tool == CanvasTool.MESH_KNIFE

    /** Whether the dedicated Add Vertex & Connect Edge tool is in hand. */
    private val pointing: Boolean get() = tool == CanvasTool.MESH_POINT

    /** Active chain anchor vertex in [CanvasTool.MESH_POINT]; Esc clears it without leaving the tool. */
    var meshAddChainVertex by mutableStateOf<Int?>(null)
    private var meshAddChainDrawableId: String? = null
    /** When true, clicking empty canvas / another vertex in [CanvasTool.MESH_POINT] auto-connects from [meshAddChainVertex] as a SOLID edge. */
    var meshAddAutoChain by mutableStateOf(true)
    /** Start vertex while dragging a live SOLID edge from an existing vertex in [CanvasTool.MESH_POINT]. */
    var meshAddDragStartVertex by mutableStateOf<Int?>(null)
        private set
    @Volatile private var meshAddDragCurrentBacking: Offset? = null
    var meshAddDragCurrent: Offset?
        get() { flushPendingHover(); return meshAddDragCurrentBacking }
        set(value) { if (meshAddDragCurrentBacking != value) { meshAddDragCurrentBacking = value; notifyOverlayDraw() } }
    @Volatile private var meshAddPreviewBlockedBacking: Boolean = false
    var meshAddPreviewBlocked: Boolean
        get() { flushPendingHover(); return meshAddPreviewBlockedBacking }
        set(value) { if (meshAddPreviewBlockedBacking != value) { meshAddPreviewBlockedBacking = value; notifyOverlayDraw() } }
    @Volatile private var meshAddHoveredEdgeBacking: MeshElement.Edge? = null
    var meshAddHoveredEdge: MeshElement.Edge?
        get() { flushPendingHover(); return meshAddHoveredEdgeBacking }
        set(value) { if (meshAddHoveredEdgeBacking != value) { meshAddHoveredEdgeBacking = value; notifyOverlayDraw() } }
    private var meshAddPressPos: Offset = Offset.Zero
    private var meshAddPressShift: Boolean = false
    private var meshAddPressCtrl: Boolean = false
    private var meshAddDragMoved: Boolean = false

    /** Dedicated Mesh Delete sub-mode (Click Delete vs Eraser Brush). */
    var meshDeleteSubTool by mutableStateOf(MeshDeleteSubTool.CLICK)
    @Volatile private var meshDeleteHoveredVertexBacking: Int? = null
    var meshDeleteHoveredVertex: Int?
        get() { flushPendingHover(); return meshDeleteHoveredVertexBacking }
        set(value) { if (meshDeleteHoveredVertexBacking != value) { meshDeleteHoveredVertexBacking = value; notifyOverlayDraw() } }
    @Volatile private var meshDeleteHoveredEdgeBacking: MeshElement.Edge? = null
    var meshDeleteHoveredEdge: MeshElement.Edge?
        get() { flushPendingHover(); return meshDeleteHoveredEdgeBacking }
        set(value) { if (meshDeleteHoveredEdgeBacking != value) { meshDeleteHoveredEdgeBacking = value; notifyOverlayDraw() } }
    @Volatile private var meshDeleteHoveredEdgeRoleBacking: MeshEdgeRole? = null
    var meshDeleteHoveredEdgeRole: MeshEdgeRole?
        get() { flushPendingHover(); return meshDeleteHoveredEdgeRoleBacking }
        set(value) { if (meshDeleteHoveredEdgeRoleBacking != value) { meshDeleteHoveredEdgeRoleBacking = value; notifyOverlayDraw() } }
    @Volatile private var meshEraserVerticesBacking: Set<Int> = emptySet()
    var meshEraserVertices: Set<Int>
        get() { flushPendingHover(); return meshEraserVerticesBacking }
        set(value) { if (meshEraserVerticesBacking != value) { meshEraserVerticesBacking = value; notifyOverlayDraw() } }
    @Volatile private var meshEraserEdgesBacking: Set<MeshElement.Edge> = emptySet()
    var meshEraserEdges: Set<MeshElement.Edge>
        get() { flushPendingHover(); return meshEraserEdgesBacking }
        set(value) { if (meshEraserEdgesBacking != value) { meshEraserEdgesBacking = value; notifyOverlayDraw() } }
    private var meshErasing = false
    private var meshDeleteClickPending = false
    private var meshDeletePressPos: Offset = Offset.Zero
    private var meshDeletePressVertex: Int? = null
    private var meshDeletePressEdge: MeshElement.Edge? = null

    fun undoDraftPoint() {
        if (busy) return
        if (knifing) {
            knifeInput?.dropLast()
            knifeDraft = knifeDraft.dropLast(1)
            if (knifeDraft.isEmpty()) knifeInput = null
        } else if (drawingPath) {
            pathInput?.dropLast()
            draft = draft.dropLast(1)
            if (draft.isEmpty()) pathInput = null
        }
        error = null
    }

    /** PS-pen-style ArtMesh Bezier split session (active when using [CanvasTool.ARTMESH_SPLIT]). */
    var splitSession by mutableStateOf<ArtMeshSplitSession?>(null)
    internal var splitDragState by mutableStateOf<SplitPenDrag?>(null)
    @Volatile private var splitHoverScreenBacking: Offset? = null
    internal var splitHoverScreen: Offset?
        get() { flushPendingHover(); return splitHoverScreenBacking }
        set(value) { if (splitHoverScreenBacking != value) { splitHoverScreenBacking = value; notifyOverlayDraw() } }
    @Volatile private var splitHoverTargetBacking: SplitPenHit? = null
    internal var splitHoverTarget: SplitPenHit?
        get() { flushPendingHover(); return splitHoverTargetBacking }
        set(value) { if (splitHoverTargetBacking != value) { splitHoverTargetBacking = value; notifyOverlayDraw() } }
    internal var splitLastAltHeld = false

    /** Canvas pixels between the vertices one point-tool stroke lays; a click lays one. */
    var pointSpacing by mutableStateOf(24f)

    /** Whether the point tool repeats each add, vertex delete and edge delete at its mirror image across the mesh's vertical centre. */
    var pointMirror by mutableStateOf(false)

    /** The vertices the subdivide brush is currently covering; the stroke's union, not the last radius. */
    @Volatile private var subdivideEdgesBacking: Set<MeshElement.Edge> = emptySet()
    var subdivideEdges: Set<MeshElement.Edge>
        get() { flushPendingHover(); return subdivideEdgesBacking }
        set(value) { if (subdivideEdgesBacking != value) { subdivideEdgesBacking = value; notifyOverlayDraw() } }
    private var subdividing = false
    /** True when operating on whole selected objects rather than a vertex subset. */
    val objectMode get() = isRigMode && focusLevel == CanvasFocusLevel.OBJECT
    var objects: Set<String>
        get() = state.selectedLayerIds.ifEmpty { setOfNotNull(state.selectedLayerId) }
        set(value) {
            val ordered = LinkedHashSet(value)
            if (objects == ordered && state.selectedReferenceId == null && (ordered.isEmpty() || state.selectedDeformerId == null)) return
            glueSwapped = false
            viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) { current ->
                current.copy(
                    selectedReferenceId = null,
                    selectedLayerIds = ordered,
                    selectedLayerId = current.selectedLayerId?.takeIf { it in ordered } ?: ordered.lastOrNull(),
                    selectedDeformerId = if (ordered.isNotEmpty()) null else current.selectedDeformerId,
                )
            }
            if (ordered.isEmpty()) ensureValidElementFocus()
        }
    var selectionStyle by mutableStateOf(SelectionStyle.BOX)

    // Visual feedback & hover state (non-snapshot: read directly by CompositedCanvas overlay & cursor resolver)
    @Volatile private var hoveredVertexBacking: Int? = null
    var hoveredVertex: Int?
        get() { flushPendingHover(); return hoveredVertexBacking }
        set(value) { if (hoveredVertexBacking != value) { hoveredVertexBacking = value; notifyOverlayDraw() } }
    @Volatile private var hoveredHandleBacking: BoundingHandle = BoundingHandle.NONE
    var hoveredHandle: BoundingHandle
        get() { flushPendingHover(); return hoveredHandleBacking }
        set(value) { if (hoveredHandleBacking != value) { hoveredHandleBacking = value; notifyOverlayDraw() } }
    @Volatile private var hoveredCageHandleBacking: CageHandle = CageHandle.None
    var hoveredCageHandle: CageHandle
        get() { flushPendingHover(); return hoveredCageHandleBacking }
        set(value) { if (hoveredCageHandleBacking != value) { hoveredCageHandleBacking = value; notifyOverlayDraw() } }
    @Volatile private var stickyCageAnchorBacking: Pair<Int, Int>? = null
    var selectedCageAnchor by mutableStateOf<Pair<Int, Int>?>(null)
    var activeCageHandle: CageHandle = CageHandle.None
        private set
    @Volatile private var isHoveringObjectBacking: Boolean = false
    var isHoveringObject: Boolean
        get() { flushPendingHover(); return isHoveringObjectBacking }
        set(value) { isHoveringObjectBacking = value }
    /** What object mode would pick at the pointer right now; drives the colour annotation and its HUD. */
    @Volatile private var hoveredPickBacking: HierarchyPick? = null
    var hoveredPick: HierarchyPick?
        get() { flushPendingHover(); return hoveredPickBacking }
        set(value) { if (hoveredPickBacking != value) { hoveredPickBacking = value; notifyOverlayDraw() } }
    var activeHandle by mutableStateOf(BoundingHandle.NONE)
    var dragStartPos by mutableStateOf(Offset.Zero)
    var initialBounds by mutableStateOf<BoundingBox?>(null)
    /** True while the live gesture is a box drag, as opposed to a pick, a marquee or a brush stroke. */
    private var boxDrag = false
    /**
     * The points each target's box drag moves, frozen at press. Index-aligned with [objectTargets]: the
     * whole geometry for the object tools and for a rotation deformer, the vertex selection otherwise.
     */
    private var dragIndices = emptyList<Set<Int>>()
    /** The box a drag is currently showing, in frame coordinates. Null except while a gesture is live. */
    @Volatile private var currentDragBoundsBacking: BoundingBox? = null
    var currentDragBounds: BoundingBox?
        get() = currentDragBoundsBacking
        set(value) {
            if (currentDragBoundsBacking != value) {
                currentDragBoundsBacking = value
                notifyOverlayDraw()
            }
        }

    /**
     * The transform frame's orientation in degrees. The box is a rectangle *inside* this frame rather
     * than a fresh axis-aligned hull of the selection — which is what lets rotate, then move, then scale
     * read as one continuous Photoshop-style transform instead of three that each reset the box.
     *
     * Its lifetime is the tool session: switching tools (which cancels) or Escape resets it to
     * axis-aligned. Picking another object, and a gesture committing, do not.
     */
    @Volatile private var frameAngleBacking: Float = 0f
    var frameAngle: Float
        get() = frameAngleBacking
        private set(value) {
            if (frameAngleBacking != value) {
                frameAngleBacking = value
                notifyOverlayDraw()
            }
        }

    /** The frame orientation and pivot frozen at press, so a drag is measured against one frame. */
    private var frameAngleAtPress = 0f
    private var framePivotAtPress = Offset.Zero

    /**
     * The anchor the box turns about and an Alt scale grows from, as a point of the box ([TransformFrame.anchorUv]),
     * with the selection it was placed on. Null, or another selection, leaves it on the pivot. Like [frameAngle] it
     * lasts for the tool session; being a point of the box, it rides along through every gesture.
     */
    private var transformAnchor by mutableStateOf<Pair<Any, Offset>?>(null)
    /** The anchor as a point of the box at press, and where it was on the screen, so a drag's box carries it along. */
    private var anchorUvAtPress = Offset(0.5f, 0.5f)
    private var frameAnchorAtPress = Offset.Zero
    /** True while the live gesture drags the anchor. */
    private var anchorDragging = false

    /** What the anchor belongs to: a different selection drops it back on the pivot. */
    private fun anchorKey(): Any = listOf(objectMode, objects, state.selectedLayerId, state.selectedDeformerId, selection, vertices)

    private fun currentAnchor(): Offset? = transformAnchor?.takeIf { it.first == anchorKey() }?.second

    /**
     * The layer SELECT picked on press. A marquee started on top of an object is still a marquee, so a
     * release that catches nothing has to fall back to this rather than replace the pick with the empty
     * set — a plain click jitters a few raw pixels, which is enough to count as a drag.
     */
    private var pressedObject: String? = null
    private var objectMarquee = false
    /**
     * Deferred in-edit ArtMesh pick when a press in Element Focus / EDIT mode misses edited mesh
     * vertices/edges/faces and lands on another ArtMesh. Cleared if the pointer drags past the
     * drag threshold (becoming a pure vertex marquee); executed on release if it was a genuine click.
     */
    private data class PendingEditObjectPick(
        /** Target ArtMesh layer to switch/add/remove, or null when this pending click is an empty-canvas click. */
        val layerId: String?,
        val shift: Boolean,
        val alt: Boolean,
        val startPos: Offset,
        val pressedAtMs: Long = 0L,
    )
    private var pendingEditObjectPick: PendingEditObjectPick? = null
    /**
     * Deferred ArtMesh pick for brush tools (deform / weight brushes): a quick short-click on another
     * ArtMesh switches target in-place (matching Select), while holding longer than [BRUSH_CLICK_MAX_MS]
     * or dragging past [EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX] stays on the current target(s) and sculpts.
     */
    private var pendingBrushObjectPick: PendingEditObjectPick? = null
    private var pendingBrushUsesEditMeshes = false
    internal var gestureClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    private var initialScreenPoints = emptyList<List<Offset>>()

    /** Per target of a box drag, how far each point follows the picked ones under soft selection; null without it. */
    private var softWeightsAtPress = emptyList<FloatArray?>()
    private var objectTargets = emptyList<CanvasTarget>()
    private var pendingObjectsBacking: List<JsonObject> = emptyList()
    private var pendingObjectsSupplier: (() -> List<JsonObject>)? = null
    private var pendingObjects: List<JsonObject>
        get() = pendingObjectsSupplier?.invoke()?.also { pendingObjectsBacking = it; pendingObjectsSupplier = null } ?: pendingObjectsBacking
        set(value) { pendingObjectsBacking = value; pendingObjectsSupplier = null }
    /** The rectangle an object-mode box drag moves a file-imported layer to, when the drag only moves and scales it. */
    private var start = Offset.Zero
    private var previous = Offset.Zero
    internal var targetAtPress: CanvasTarget? = null
    private var original: PuppetModel? = null

    private var pendingBacking: JsonObject? = null
    private var pendingSupplier: (() -> JsonObject)? = null
    private var pending: JsonObject?
        get() = pendingBacking ?: pendingSupplier?.invoke()?.also { pendingBacking = it; pendingSupplier = null }
        set(value) { pendingBacking = value; pendingSupplier = null }
    /** Shared by geometry editing tools; retained until the document transaction commits or cancels. */
    internal var capturedEditPose: Map<ParameterId, Float>? by mutableStateOf<Map<ParameterId, Float>?>(null)
        private set
    private var gestureState: String? = null
        set(value) {
            field = value
            if (value == null) { capturedEditPose = null; capturedCorrectionMode = null; capturedEditStage = null }
        }
    private var moved = false
    private var additive = false
    private var subtractive = false
    /** Inflate direction is latched here on press so a stroke never flips sign mid-drag. */
    private var shrinkAtPress = false
    /** Alt + right-drag latches its anchor and the pre-drag brush values here, so Alt can be released mid-drag. */
    private var brushAnchor = Offset.Zero
    private var brushRadiusAtStart = 48f
    private var brushHardnessAtStart = 0.35f
    private var brushAngleAtStart = 0f
    private var paintSizeAtStart = 16f
    private var paintHardnessAtStart = 0.85f
    private var paintOpacityAtStart = 1f
    /** Which colour a live pick is filling in, latched at the press so Alt can be let go mid-scrub. */
    private var samplingSecondary = false
    /** When the painted bitmap was last republished, in [System.nanoTime] units. */
    private var lastPaintBitmapAt = 0L
    /** State, so chrome that lasts only as long as the gesture (the drag guide) leaves on the release itself. */
    private var draggingState by mutableStateOf(false)
    internal var dragging: Boolean
        get() = draggingState
        set(value) {
            if (value && !draggingState && hierarchyMode == EditHierarchyMode.DEFORM && !posing() && capturedEditPose == null) {
                capturedEditPose = pose.mapKeys { ParameterId(it.key) }.toMap()
                capturedCorrectionMode = geometryCorrectionMode
                capturedEditStage = geometryEditStage
            }
            draggingState = value
        }
    private var ctrlAtPress = false

    /** Active brush deformation vertex weights [0f..1f] for target points; non-null while a brush stroke is live. */
    @Volatile private var activeBrushWeightsBacking: FloatArray? = null
    var activeBrushWeights: FloatArray?
        get() = activeBrushWeightsBacking
        set(value) { if (activeBrushWeightsBacking !== value) { activeBrushWeightsBacking = value; notifyOverlayDraw() } }
    /** Screen position where the active brush stroke was pressed. */
    @Volatile private var activeBrushCenterBacking: Offset? = null
    var activeBrushCenter: Offset?
        get() = activeBrushCenterBacking
        set(value) { if (activeBrushCenterBacking != value) { activeBrushCenterBacking = value; notifyOverlayDraw() } }

    fun cycleBrushShape() {
        val entries = BrushShape.entries
        val next = (brushShape.ordinal + 1) % entries.size
        brushShape = entries[next]
    }
    /** Deformer worlds, O(1) lookup indices, and targets of one puppet at one pose. */
    private class TargetCache(
        val source: PuppetModel,
        val pose: Map<ParameterId, Float>,
        val worlds: Map<DeformerId, DeformerWorld>,
        val ownLayerIdMap: Map<String, String>,
        reusedDeformersById: Map<String, Deformer>? = null,
    ) {
        val deformersById: Map<String, Deformer> = reusedDeformersById ?: source.deformers.associateBy { it.id.raw }
        val drawablesByOwnLayerId: Map<String, Drawable> by lazy(LazyThreadSafetyMode.NONE) {
            buildMap(source.drawables.size) {
                for (d in source.drawables) {
                    val layer = ownLayerIdMap[d.id.raw] ?: continue
                    if (!containsKey(layer)) put(layer, d)
                }
            }
        }
        fun drawableForOwnLayer(layerId: String): Drawable? {
            val drawables = source.drawables
            if (drawables.size <= 64) {
                for (i in drawables.indices) {
                    val d = drawables[i]
                    if (ownLayerIdMap[d.id.raw] == layerId) return d
                }
                return null
            }
            return drawablesByOwnLayerId[layerId]
        }
        val sanitizedPoseMap: Map<String, Float> by lazy(LazyThreadSafetyMode.NONE) {
            if (pose.isEmpty()) emptyMap()
            else {
                val byId = source.parameters.associateBy { it.id }
                val out = LinkedHashMap<String, Float>(pose.size)
                for ((id, value) in pose) {
                    val parameter = byId[id] ?: continue
                    val finite = if (value.isFinite()) value else parameter.default
                    out[id.raw] = finite.coerceIn(parameter.min, parameter.max)
                }
                out
            }
        }
        val targets = HashMap<String, CanvasTarget>()
    }

    /**
     * The last two puppets' [TargetCache]s. A drag asks for targets of both its preview and the document's puppet in
     * every frame (tool options, keyform targets): with one slot each call threw the other's worlds and geometry away.
     */
    private val targetCaches = ArrayDeque<TargetCache>(2)

    private fun samePose(a: Map<ParameterId, Float>, b: Map<ParameterId, Float>): Boolean =
        a === b || a == b

    private fun targetCache(source: PuppetModel, ownLayerIdMap: Map<String, String> = state.previewModel?.rig?.ownLayerIdByDrawableId.orEmpty()): TargetCache {
        val rawPose = viewModel.canvasPose(state)
        targetCaches.firstOrNull {
            it.source === source && it.ownLayerIdMap === ownLayerIdMap && samePose(it.pose, rawPose)
        }?.let { return it }
        // Mesh-only drag previews share the exact `source.deformers` list reference, so reuse deformer world matrices.
        val reusableWorlds = targetCaches.firstOrNull {
            it.source.deformers === source.deformers && samePose(it.pose, rawPose)
        }?.worlds
        val reusableDeformersById = targetCaches.firstOrNull {
            it.source.deformers === source.deformers
        }?.deformersById
        val worlds = reusableWorlds ?: run {
            val defaults = source.parameters.associate { it.id to it.default }
            buildRigDeformerWorlds(source.deformers, { p -> rawPose[p] ?: defaults[p] ?: 0f }, { defaults[it] ?: 0f })
        }
        val made = TargetCache(source, rawPose, worlds, ownLayerIdMap, reusedDeformersById = reusableDeformersById)
        targetCaches.removeAll { it.source === source }
        if (targetCaches.size >= 2) targetCaches.removeFirst()
        targetCaches.addLast(made)
        return made
    }

    val inGesture get() = dragging
    val model get() = preview ?: requireNotNull(editSource)
    val pose get() = viewModel.canvasPose(state).mapKeys { it.key.raw }

    /** Whether the Select tool renders and hit-tests the interactive TransformBox (Photoshop "Show Transform Controls"). */
    var showTransformControls by mutableStateOf(true)

    /** Unified Arrow tool (and legacy TRANSFORM alias) owns the TransformBox whenever enabled and objects or >=2 vertices are selected. */
    val drawsTransformBox get() =
        showTransformControls &&
            (tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM) &&
            (hierarchyMode == EditHierarchyMode.DEFORM || hierarchyMode == EditHierarchyMode.SELECT || hierarchyMode == EditHierarchyMode.EDIT) &&
            selectionHasExtent

    /**
     * Whether the selection spans enough to be scaled or turned, which is what both the transform box and
     * the numeric scale / rotate rows need.
     *
     * A rotation deformer always does — it turns about its origin, which is an axis point rather than the
     * selection's own centre. A point selection needs two points that are not on the same spot: one point
     * has no extent of its own, so the only thing it can do is move. The box agrees by construction —
     * `frameOf` answers null for the same selection, which is what keeps the handles off a lone point.
     */
    private var cachedExtentModel: PuppetModel? = null
    private var cachedExtentObjectMode: Boolean = false
    private var cachedExtentHierarchyMode: EditHierarchyMode? = null
    private var cachedExtentSelectedLayerId: String? = null
    private var cachedExtentSelectedDeformerId: String? = null
    private var cachedExtentObjects: Set<String>? = null
    private var cachedExtentSelection: Map<String, Set<Int>>? = null
    private var cachedExtentVertices: Set<Int>? = null
    private var cachedExtentFocusLevel: CanvasFocusLevel? = null
    private var cachedExtentElementMode: Int = -1
    private var cachedExtentWeightSync: Boolean = false
    private var cachedExtentValue: Boolean = false

    val selectionHasExtent: Boolean
        get() {
            val activeModel = preview ?: editSource ?: return false
            val curState = state
            val curObjMode = objectMode
            val curHMode = hierarchyMode
            val curLayerId = curState.selectedLayerId
            val curDefId = curState.selectedDeformerId
            val curObjects = objects
            val curSelection = selection
            val curVertices = vertices
            val curFocus = focusLevel
            val curElemMode = elementMode
            val curWeightSync = weightSyncCrossLayer
            if (cachedExtentModel === activeModel &&
                cachedExtentObjectMode == curObjMode &&
                cachedExtentHierarchyMode == curHMode &&
                cachedExtentSelectedLayerId == curLayerId &&
                cachedExtentSelectedDeformerId == curDefId &&
                cachedExtentObjects === curObjects &&
                cachedExtentSelection === curSelection &&
                cachedExtentVertices === curVertices &&
                cachedExtentFocusLevel == curFocus &&
                cachedExtentElementMode == curElemMode &&
                cachedExtentWeightSync == curWeightSync
            ) {
                return cachedExtentValue
            }
            val result = computeSelectionHasExtent(activeModel, curObjMode, curHMode)
            cachedExtentModel = activeModel
            cachedExtentObjectMode = curObjMode
            cachedExtentHierarchyMode = curHMode
            cachedExtentSelectedLayerId = curLayerId
            cachedExtentSelectedDeformerId = curDefId
            cachedExtentObjects = curObjects
            cachedExtentSelection = curSelection
            cachedExtentVertices = curVertices
            cachedExtentFocusLevel = curFocus
            cachedExtentElementMode = curElemMode
            cachedExtentWeightSync = curWeightSync
            cachedExtentValue = result
            return result
        }

    private fun computeSelectionHasExtent(
        activeModel: PuppetModel,
        curObjMode: Boolean,
        curHMode: EditHierarchyMode,
    ): Boolean {
        if (curObjMode) {
            val targets = transformTargets(activeModel)
            if (targets.isEmpty()) return false
            // A lone rotation deformer uses its pivot/tip arrow rather than a rectangular box.
            if (targets.size == 1 && targets[0].kind == "rotation") return false
            return true
        }
        if (curHMode != EditHierarchyMode.DEFORM && curHMode != EditHierarchyMode.EDIT) return false
        if (editsMeshes()) {
            var firstX = Float.NaN
            var firstY = Float.NaN
            for (t in weightBindingMeshTargets()) {
                val pts = t.geometry.points
                val sel = selection[t.id] ?: continue
                for (idx in sel) {
                    if (idx !in 0 until t.count) continue
                    val x = pts[idx * 2]; val y = pts[idx * 2 + 1]
                    if (firstX.isNaN()) { firstX = x; firstY = y }
                    else if (x != firstX || y != firstY) return true
                }
            }
            return false
        }
        val t = target() ?: return false
        if (t.kind == "rotation") return true
        if (t.kind !in POINT_BOX_KINDS) return false
        val points = t.geometry.points
        var firstX = Float.NaN
        var firstY = Float.NaN
        for (idx in vertices) {
            if (idx !in 0 until t.count) continue
            val x = points[idx * 2]; val y = points[idx * 2 + 1]
            if (firstX.isNaN()) { firstX = x; firstY = y }
            else if (x != firstX || y != firstY) return true
        }
        return false
    }

    /**
     * Whether the shared Precise Transform controls have something to act on.
     */
    val hasTransformSelection: Boolean
        get() {
            if (objectMode) return transformTargets(model).isNotEmpty()
            if (hierarchyMode !in setOf(EditHierarchyMode.DEFORM, EditHierarchyMode.EDIT)) return false
            if (editsMeshes()) return selection.values.any { it.isNotEmpty() }
            val t = target() ?: return false
            return t.kind == "rotation" || vertices.any { it in 0 until t.count }
        }
    val editable get() = editSource != null && !busy && !state.workspaceEditBusy && !state.isGenerating && !state.isAnalyzing && state.historySnapshot != null

    /**
     * The selection's target on the document's puppet, without the gesture in progress: for what shows what is selected
     * (status bar, tool options), which then does not read the preview a drag replaces every frame and recompose with it.
     */
    fun selectionTarget(
        layerId: String? = state.selectedLayerId,
        deformerId: String? = state.selectedDeformerId,
    ): CanvasTarget? = target(editSource, layerId, deformerId)

    fun target(source: PuppetModel? = preview ?: editSource, layerId: String? = state.selectedLayerId, deformerId: String? = state.selectedDeformerId): CanvasTarget? {
        // Panels can be composed before a project is loaded or while it is closing.
        val resolvedSource = source ?: return null
        val currentState = state
        val rig = currentState.previewModel?.rig ?: return null
        if (deformerId == null && layerId == null) return null
        val cache = targetCache(resolvedSource, rig.ownLayerIdByDrawableId)
        val deformer = if (deformerId != null) cache.deformersById[deformerId] else null
        val drawable = if (deformer == null && layerId != null) cache.drawableForOwnLayer(layerId) else null
        val kind: String; val id: String; val parent: DeformerId?; val indices: IntArray
        val drawableMesh = drawable?.mesh
        if (deformer is Deformer.Warp) {
            if (!deformer.isSelectable || !deformer.isVisible || currentState.deformerVisibility[deformer.id.raw] == false) return null
            kind = "warp"; id = deformer.id.raw; parent = deformer.parent
            indices = IntArray(0)
        } else if (deformer is Deformer.Rotation) {
            if (!deformer.isSelectable || !deformer.isVisible || currentState.deformerVisibility[deformer.id.raw] == false) return null
            kind = "rotation"; id = deformer.id.raw; parent = deformer.parent; indices = IntArray(0)
        } else if (drawable != null && drawableMesh != null) {
            if (layerId !in currentState.effectiveVisibleLayerIds || !drawable.isSelectable) return null
            kind = "mesh"; id = drawable.id.raw; parent = drawable.parentDeformerId; indices = drawableMesh.indices
        } else return null
        val worlds = cache.worlds
        if (parent != null && worlds[parent] == null) return null
        return try {
            cache.targets.getOrPut("$kind:$id") {
                CanvasTarget(
                    kind, id,
                    RigGeometryTools.geometry(resolvedSource, kind, id, cache.sanitizedPoseMap),
                    DrawableSpaceMapping(parent?.let { worlds[it] }),
                    indices,
                )
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            null
        }
    }

    fun screen(local: FloatArray, target: CanvasTarget, viewport: CanvasViewport): List<Offset> {
        if (target.kind == "rotation" && local.size == 4) {
            val projection = rotationProjection(local[0], local[1], viewport, target.mapping)
            return listOf(projection.toScreen(Offset(local[0], local[1])), projection.toScreen(Offset(local[2], local[3])))
        }
        val world = target.mapping.localToWorld(local)
        return (world.indices step 2).map { Offset(viewport.x(world[it]).toFloat(), viewport.yFromWorld(world[it + 1]).toFloat()) }
    }

    /** Use the same parent-local endpoints for placement, drawing, hit-testing and dragging. */
    fun rotationGuideScreen(t: CanvasTarget, viewport: CanvasViewport): List<Offset> {
        if (t.kind != "rotation") return emptyList()
        return screen(t.geometry.points, t, viewport)
    }

    fun local(point: Offset, target: CanvasTarget, viewport: CanvasViewport, seed: Pair<Float, Float> = 0.5f to 0.5f): Pair<Float, Float> {
        if (target.kind == "rotation") {
            val base = target.geometry.points
            val result = rotationProjection(base[0], base[1], viewport, target.mapping).toLocal(point)
            return result.x to result.y
        }
        val world = floatArrayOf(((point.x - viewport.offsetX) / viewport.scale).toFloat(), -((point.y - viewport.offsetY) / viewport.scale).toFloat())
        // Reach-uncapped inverse: the damped worldToLocal clamps steps at 0.5 UV and, when seeded at
        // the cage centre, never reaches a corner — Bezier/placement tips then collapse inward.
        val seedLocal = floatArrayOf(seed.first, seed.second)
        val result = target.mapping.worldToLocalLinearized(world, seedLocal, world, setOf(0))
        return result[0] to result[1]
    }

    fun paths() = model.deformPaths.filter { it.drawableId.raw == target()?.id && it.editLevel == pathLevel }
    fun selectedPath() = paths().firstOrNull { it.id == activePath }

    /** Nearest path control point under the pointer, within [radius] screen px. */
    private fun pathControlHit(
        pos: Offset,
        t: CanvasTarget,
        viewport: CanvasViewport,
        radius: Float = 10f,
        onlyActive: Boolean = false,
    ): Pair<DeformPath, Int>? {
        val candidates = if (onlyActive) paths().filter { it.id == activePath } else paths()
        return candidates.flatMap { path ->
            screen(
                DeformPathTools.positions(path, t.geometry.points).flatMap { listOf(it.first, it.second) }.toFloatArray(),
                t,
                viewport,
            ).mapIndexed { i, p -> Triple(path, i, (p - pos).getDistance()) }
        }.filter { it.third <= radius }.minByOrNull { it.third }?.let { it.first to it.second }
    }

    /** Nearest path whose sampled curve is under the pointer. */
    private fun pathCurveHit(
        pos: Offset,
        t: CanvasTarget,
        viewport: CanvasViewport,
        radius: Float = 9f,
    ): DeformPath? = paths().mapNotNull { path ->
        val points = DeformPathTools.positions(path, t.geometry.points)
        val curve = DeformPathTools.curve(points, path.points.map { it.corner }, path.closed)
        val scr = screen(curve.flatMap { listOf(it.first, it.second) }.toFloatArray(), t, viewport)
        val dist = scr.zipWithNext().minOfOrNull { (a, b) -> distanceToSegment(pos, a, b) } ?: Float.MAX_VALUE
        if (dist < radius) path to dist else null
    }.minByOrNull { it.second }?.first

    /**
     * Starts a path-point drag, or selects / Ctrl-inserts on the curve.
     * Returns true when the pointer was over a path so the caller should not fall through to object/mesh picks.
     */
    private fun beginPathInteraction(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, ctrl: Boolean): Boolean {
        val hit = pathControlHit(pos, t, viewport)
        if (hit != null) {
            activePath = hit.first.id
            pathPoint = hit.second
            clearMeshElementSelection()
            targetAtPress = t
            original = model
            pathDragging = true
            dragging = true
            return true
        }
        val curveHit = pathCurveHit(pos, t, viewport) ?: return false
        activePath = curveHit.id
        pathPoint = -1
        pathDragging = false
        clearMeshElementSelection()
        if (ctrl) {
            val points = DeformPathTools.positions(curveHit, t.geometry.points)
            val screens = screen(points.flatMap { listOf(it.first, it.second) }.toFloatArray(), t, viewport)
            val segment = (0 until if (curveHit.closed) points.size else points.size - 1)
                .minByOrNull { i -> distanceToSegment(pos, screens[i], screens[(i + 1) % points.size]) } ?: 0
            val point = local(pos, t, viewport, points[segment])
            val bound = DeformPathTools.bind(t.geometry.points, t.indices, point.first, point.second)
            changePath { it.copy(points = it.points.take(segment + 1) + bound + it.points.drop(segment + 1)) }
            pathPoint = segment + 1
        }
        return true
    }

    /** Ends a path-handle gesture without dropping the selected path / point highlight. */
    private fun endPathDrag() {
        pathDragging = false
    }

    /** Clears path point selection so mesh edits cannot drag a lingering path handle. */
    private fun clearPathPointSelection() {
        pathDragging = false
        pathPoint = -1
    }

    /**
     * Binding edit lives in EDIT; deformation lives in DEFORM.
     * SELECT never edits path handles — object mode only picks whole parts.
     */
    private fun pathPointsInteractive(): Boolean {
        val t = target() ?: return false
        return t.kind == "mesh" && paths().isNotEmpty() && (
            tool == CanvasTool.CREATE_DEFORM_PATH ||
                hierarchyMode == EditHierarchyMode.DEFORM ||
                hierarchyMode == EditHierarchyMode.EDIT
            )
    }

    private fun clearMeshElementSelection() {
        selection = emptyMap()
        selectedEdges = emptySet()
        selectedFaces = emptySet()
    }

    /**
     * Drops index selections the document no longer has. A commit from another canvas, an undo or a
     * panel can change the mesh this canvas was editing.
     */
    fun reconcileWithDocument() {
        if (busy || dragging) return
        val validStage = geometryEditStage in geometryEditStages() ||
            (geometryEditStage.startsWith("modifier:") && "after:${geometryEditStage.removePrefix("modifier:")}" in geometryEditStages()) ||
            (geometryEditStage.startsWith("after:") && "modifier:${geometryEditStage.removePrefix("after:")}" in geometryEditStages())
        if (!validStage) {
            geometryEditStage = "final"; error = tr("editor.deformation.stage.unavailable")
        }
        val layerIds = state.previewModel?.analysis?.layers?.mapTo(HashSet()) { it.source.id.raw }
        if (layerIds != null) {
            val nextObjects = objects.filterTo(LinkedHashSet()) { it in layerIds }
            if (nextObjects.size != objects.size) objects = nextObjects
        }
        val paths = editSource?.deformPaths?.mapTo(HashSet()) { it.id }
        if (paths != null && activePath != null && activePath !in paths) {
            activePath = null
            pathPoint = -1
        }
        val t = target()
        val counts = (preview ?: editSource)?.drawables.orEmpty()
            .associate { it.id.raw to (it.mesh?.vertexCount ?: 0) }
        val nextSelection = selection.mapValues { (id, set) ->
            val count = if (id == t?.id) t.count else counts[id] ?: 0
            set.filterTo(LinkedHashSet()) { it in 0 until count }
        }.filterValues { it.isNotEmpty() }
        if (nextSelection != selection) selection = nextSelection
        val faces = (t?.indices?.size ?: 0) / 3
        val nextFaces = selectedFaces.filterTo(LinkedHashSet()) { it in 0 until faces }
        if (nextFaces.size != selectedFaces.size) selectedFaces = nextFaces
        if (t == null || t.kind != "mesh") {
            if (selectedEdges.isNotEmpty()) selectedEdges = emptySet()
            ensureValidElementFocus()
            return
        }
        val live = MeshTopology.uniqueEdges(t.indices)
        val nextEdges = selectedEdges.filterTo(LinkedHashSet()) { it in live }
        if (nextEdges.size != selectedEdges.size) selectedEdges = nextEdges
        ensureValidElementFocus()
    }
    private fun coordinate(t: CanvasTarget) = canvasDeformationCoordinate(model, t.geometry.axes, pose, deformationParameters)

    /** Only structural mesh editing moves UVs; deformation writes the current pose. */
    private fun geometryCommand(t: CanvasTarget, points: FloatArray, ctrl: Boolean = false) =
        canvasGeometryCommand(hierarchyMode, t.kind, t.id, coordinate(t), points, ctrl)

    private fun applyGeometryCommandDirect(
        source: PuppetModel,
        t: CanvasTarget,
        points: FloatArray,
        ctrl: Boolean = false,
        keepScale: Boolean = false,
    ): PuppetModel = applyCanvasGeometryCommandDirect(
        model = source,
        mode = hierarchyMode,
        kind = t.kind,
        id = t.id,
        coordinate = coordinate(t),
        points = points,
        ctrl = ctrl,
        keepScale = keepScale,
    )

    fun targetLayerId(t: CanvasTarget? = target(deformerId = null)): String? {
        if (t == null) return state.selectedLayerId
        val preview = state.previewModel ?: return state.selectedLayerId
        return preview.rig.layerIdByDrawableId[t.id] ?: state.selectedLayerId ?: t.id
    }

    fun paintTarget(pos: Offset? = null, viewport: CanvasViewport? = null): CanvasTarget? {
        val t = target(deformerId = null)
        if (t != null && t.kind == "mesh") return t
        if (pos != null && viewport != null) {
            val hit = pickLayer(pos, viewport)
            if (hit != null) {
                selectLayer(hit)
                return target(layerId = hit, deformerId = null)
            }
        }
        val layerId = state.selectedLayerId ?: return null
        return target(layerId = layerId, deformerId = null)
    }

    fun startPaintSession(layerId: String? = null, forceReload: Boolean = false): PaintSession? {
        val t = paintTarget()
        val targetLid = layerId ?: targetLayerId(t) ?: state.selectedLayerId ?: return null
        val currentSession = paintSession
        if (!forceReload && currentSession != null && currentSession.layerId == targetLid) {
            return currentSession
        }
        if (currentSession != null) {
            if (!forceReload && currentSession.layerId != targetLid && currentSession.isDirty) {
                finishPaintSession {
                    if (hierarchyMode == EditHierarchyMode.PAINT) {
                        startPaintSession(targetLid, forceReload = true)
                    }
                }
                return null
            }
            closePaintSession()
        }
        // The session paints in the layer's own frame; the canvas shows it where the layer was moved, scaled or turned to.
        val frame = state.previewModel?.analysis?.source?.layers?.singleOrNull { it.id.raw == targetLid }?.transform
            ?: io.github.psd2live.document.LayerTransform.IDENTITY
        val newSession = viewModel.beginPaintSession(targetLid)?.also { it.frame = frame } ?: return null
        paintSession = newSession
        keepPaintSizesOnScreen()
        return newSession
    }

    fun ensurePaintSession(layerId: String? = null): PaintSession? =
        startPaintSession(layerId, forceReload = false)

    fun canUndoPaint(layerId: String? = targetLayerId(paintTarget())): Boolean =
        paintSession?.canUndo() == true

    fun canRedoPaint(layerId: String? = targetLayerId(paintTarget())): Boolean =
        paintSession?.canRedo() == true

    fun undoPaint(layerId: String = targetLayerId(paintTarget()) ?: "") {
        // Undo during a free transform takes the transform back, as Photoshop's does.
        if (paintTransform != null) { cancelPaintTransform(); return }
        if (paintWorking) return
        val session = paintSession ?: return
        session.undo()
    }

    fun redoPaint(layerId: String = targetLayerId(paintTarget()) ?: "") {
        if (paintWorking || paintTransformInFlight) return
        val session = paintSession ?: return
        session.redo()
    }

    fun jumpToPaintStroke(index: Int) {
        if (paintWorking || paintTransformInFlight) return
        val session = paintSession ?: return
        session.jumpToStroke(index)
    }

    /**
     * Lets go of the paint session without discarding a commit under way. Called from a commit's thread too, it runs
     * on the UI thread, where the session and its background edits are kept - and only if that session is still in hand.
     */
    fun resetPaintSession() {
        if (!java.awt.EventQueue.isDispatchThread()) {
            val session = paintSession
            java.awt.EventQueue.invokeLater { if (paintSession === session) resetPaintSession() }
            return
        }
        retirePaintSession { it.dismiss() }
        paintSession = null
        dropPaintTransformState()
        isPainting = false
        paintStrokeStart = null
        paintStrokeCurrent = null
        paintLastEnd = null
        paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf()
    }

    /** Drops the session's strokes and paints on: a fresh session on the same target - a layer, or a material. */
    fun discardPaintSession() {
        val layerId = paintSession?.layerId ?: return
        closePaintSession()
        paintSession = startPaintSession(layerId, forceReload = true)
    }

    /** Drops the session's strokes and closes it, for explicit Discard or when already clean. */
    fun closePaintSession() {
        if (paintSession == null) return
        retirePaintSession { it.discard() }
        paintSession = null
        dropPaintTransformState()
        isPainting = false
        paintStrokeStart = null
        paintStrokeCurrent = null
        paintLastEnd = null
        paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf()
    }

    /**
     * Auto-applies any uncommitted paint strokes into undo history before closing the session
     * (matching MaterialEditorWindow), or cleanly closes when no strokes were drawn.
     * Never silently rebuilds mesh topology (`rebuildMesh = false`); overflow is checked off-EDT.
     */
    fun finishPaintSession(onCommitted: (() -> Unit)? = null) {
        if (paintTransform != null) cancelPaintTransform(now = true)
        val session = paintSession ?: run { onCommitted?.invoke(); return }
        if (!session.isDirty) {
            closePaintSession()
            onCommitted?.invoke()
            return
        }
        val rebuild = false
        val layerId = session.layerId
        val isMaterial = session.paintsMaterial
        val summary = tr("editor.paint.commitSummary", session.layerName)
        paintSession = null
        dropPaintTransformState()
        isPainting = false
        paintStrokeStart = null
        paintStrokeCurrent = null
        paintLastEnd = null
        paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf()
        retirePaintSession(session) { retired ->
            retired.beginCommit()
            viewModel.paint.savePaintSession(
                session = retired,
                rebuildMesh = rebuild,
                preserveSourceRaster = false,
                summary = summary,
                onCommitted = {
                    if (!isMaterial) viewModel.detectPaintOverflowAsync(layerId)
                    onCommitted?.invoke()
                },
                onFailed = {
                    if (paintSession == null) paintSession = retired
                },
            )
        }
    }

    fun clearCurrentLayerPaint() {
        if (paintTransformInFlight) return
        val session = paintSession ?: ensurePaintSession() ?: return
        val name = tr("editor.paint.strokeClear")
        paintInBackground { session.clear(name) }
    }

    /** Samples the dominant opaque color from the active paint session's working image. */
    fun samplePaintDominantColor(): Int? {
        if (paintWorking || isPainting || paintTransformInFlight) return null
        val session = paintSession ?: return null
        return io.github.psd2live.core.MeshSolidFillStroke.sampleDominantColor(session.workingImage)
    }

    /** Applies smooth Bezier solid fill & edge stroke to the current paint layer (or selection) as one undoable paint stroke. */
    fun applyContourFillStroke(options: io.github.psd2live.core.MeshFillStrokeOptions, expectedSession: PaintSession? = null) {
        if (!editable || paintTransformInFlight || isPainting || paintWorking) return
        if (expectedSession != null && paintSession !== expectedSession) return
        val session = paintSession ?: ensurePaintSession() ?: return
        val lockAlpha = paintLockAlpha
        val name = tr("paint.fillStroke.strokeName")
        paintInBackground { session.contourFillStroke(options, name, lockAlpha) }
    }

    /** Opens the Paint-mode dialog for smooth Bezier solid fill & edge stroke. */
    fun openContourFillStrokeDialog() {
        viewModel.requestPaintFillStroke(this)
    }

    val canRebuildPaintMesh: Boolean
        get() {
            val session = paintSession ?: return false
            val preview = state.previewModel ?: return false
            if (session.paintsMaterial) return false
            val layer = preview.analysis.source.layers.singleOrNull { it.id.raw == session.layerId } ?: return false
            return !DepthSplit.isFrontLayer(preview, layer.id.raw)
        }

    fun commitPaintSession(rebuildMesh: Boolean = false) {
        // A transform in hand lands first; the commit follows once it has.
        if (paintTransform != null) { applyPaintTransform { commitPaintSession(rebuildMesh) }; return }
        if (paintWorking) return
        val session = paintSession ?: return
        if (!session.isDirty) return
        val willRebuild = rebuildMesh && canRebuildPaintMesh
        session.beginCommit()
        viewModel.savePaintSession(session, willRebuild, false, tr("editor.paint.commitSummary", session.layerName)) {
            paintSession = startPaintSession(session.layerId, forceReload = true)
            isPainting = false
            paintStrokeStart = null
            paintStrokeCurrent = null
            if (!willRebuild && !session.paintsMaterial) {
                viewModel.detectPaintOverflowAsync(session.layerId)
            }
        }
    }

    fun screenToCanvasPixel(pos: Offset, viewport: CanvasViewport): Pair<Int, Int>? {
        val session = paintSession ?: return null
        val (fx, fy) = session.toFrame(viewport.canvasX(pos.x).toFloat(), viewport.canvasY(pos.y).toFloat())
        val cx = kotlin.math.floor(fx).toInt()
        val cy = kotlin.math.floor(fy).toInt()
        if (cx !in 0 until session.canvasWidth || cy !in 0 until session.canvasHeight) return null
        return cx to cy
    }

    /**
     * The colour of the layer's pixel under [pos], or null when the pointer is off the layer's raster or
     * over nothing painted there.
     *
     * The eyedropper picks with this, and so does the cursor's sampling ring - one answer to "what is
     * under the pointer", so the ring cannot report a colour the pick would not take.
     */
    fun sampleColorAt(pos: Offset, viewport: CanvasViewport): androidx.compose.ui.graphics.Color? {
        val session = paintSession ?: return null
        val pixel = screenToCanvasPixel(pos, viewport) ?: return null
        val argb = session.sample(pixel.first, pixel.second)
        if (((argb ushr 24) and 0xFF) == 0) return null
        return androidx.compose.ui.graphics.Color(
            red = ((argb ushr 16) and 0xFF) / 255f,
            green = ((argb ushr 8) and 0xFF) / 255f,
            blue = (argb and 0xFF) / 255f,
            alpha = ((argb ushr 24) and 0xFF) / 255f,
        )
    }

    /**
     * Whether the pointer is the eyedropper right now, Photoshop's way: the eyedropper tool always is,
     * and Alt turns any paint tool into one for as long as it is held - so the pointer shows the pipette
     * and a left click takes a colour without leaving the brush. A stroke already under way stays a
     * stroke, and Alt + right-drag is the tip being retuned, which shows the tip instead.
     */
    val eyedropperArmed: Boolean
        get() = hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_TOOLS && !adjustingBrush &&
            (tool == CanvasTool.PAINT_EYEDROPPER || isSampling || (altHeld && !dragging && tool != CanvasTool.PAINT_SELECT))

    /**
     * Where the sampling ring belongs, or null when no pick is under way. The ring is the pick in
     * progress, as in Photoshop: it appears with the button and follows the pointer until the button
     * comes up, while an armed eyedropper is shown by the pointer itself.
     */
    fun pickCursor(): Offset? = cursor?.takeIf {
        hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_TOOLS && isSampling
    }

    /** Takes the colour under [pos]: the foreground, or the secondary colour when [secondary]. */
    fun pickColorAt(pos: Offset, viewport: CanvasViewport, secondary: Boolean = false) {
        val sampled = sampleColorAt(pos, viewport) ?: return
        if (secondary) paintSecondaryColor = sampled else paintColor = sampled
    }

    /**
     * Where the pointer is on the layer's raster, in the float the tip is stamped at: a stroke belongs
     * between two pixels, not on one of them, and rounding here would make a slow drag step.
     */
    private fun screenToCanvasPoint(pos: Offset, viewport: CanvasViewport): Pair<Float, Float>? {
        val session = paintSession ?: return null
        return session.toFrame(viewport.canvasX(pos.x).toFloat(), viewport.canvasY(pos.y).toFloat())
    }

    /**
     * Applies the segment the pointer just covered, the way every paint program does: the layer holds
     * the result while the gesture is still running, so hardness and opacity are visible as they are
     * being dragged rather than one release later, and the canvas shows the mark itself instead of an
     * overlay standing in for it.
     *
     * The stroke's coverage says what the stroke looks like; the layer is then rebuilt over the pixels
     * this segment has just claimed, out of the pixels the stroke started from. Two things follow: the
     * mark reaches nowhere the tip did not, and the work is proportional to the segment rather than to
     * the stroke drawn so far.
     */
    private fun applyLiveSegment(from: Offset, to: Offset, erase: Boolean) {
        val vp = viewport ?: return
        paintCanvasSegment(canvasPoint(from, vp), canvasPoint(to, vp), erase)
    }

    /** [pos] on the canvas as shown, in canvas units: before the painted layer's own transform. */
    private fun canvasPoint(pos: Offset, viewport: CanvasViewport) = Offset(viewport.canvasX(pos.x), viewport.canvasY(pos.y))

    /** A canvas point on screen. */
    private fun screenPoint(p: Offset, viewport: CanvasViewport) =
        Offset(viewport.x(p.x).toFloat(), (viewport.offsetY + p.y * viewport.scale).toFloat())

    /**
     * One segment of the live stroke between two canvas points, and its mirror images when [paintSymmetry] is on:
     * the images share the stroke's coverage, so where they overlap they land once, like a stroke crossing itself.
     * The axes run through the middle of the canvas, where a character's face usually is.
     */
    private fun paintCanvasSegment(from: Offset, to: Offset, erase: Boolean) {
        val session = paintSession ?: return
        val tip = paintTip()
        val ax = session.canvasWidth / 2f
        val ay = session.canvasHeight / 2f
        val starts = paintSymmetry.images(from.x, from.y, ax, ay)
        val ends = paintSymmetry.images(to.x, to.y, ax, ay)
        // Lock transparency turns the eraser into the background colour, as in Photoshop.
        val color = if (erase && paintLockAlpha) paintSecondaryColor else paintColor
        val erasing = erase && !paintLockAlpha
        for (i in starts.indices) {
            val (x0, y0) = session.toFrame(starts[i].first, starts[i].second)
            val (x1, y1) = session.toFrame(ends[i].first, ends[i].second)
            // Nothing new under the segment - a stroke doubling back over itself - is nothing to redraw.
            if (tool == CanvasTool.PAINT_BLUR) session.blurSegment(x0, y0, x1, y1, tip, paintBlurStrength)
            else session.segment(x0, y0, x1, y1, tip, color, paintOpacity, erasing, paintLockAlpha)
        }
        paintLastEnd = to
        refreshPaintPreview()
    }

    /** The operation a selection gesture takes: Photoshop's Shift adds, Alt subtracts, both intersect. */
    private fun paintSelectOpFor(shift: Boolean, alt: Boolean) = when {
        shift && alt -> io.github.psd2live.core.PaintSelectionOp.INTERSECT
        shift -> io.github.psd2live.core.PaintSelectionOp.ADD
        alt -> io.github.psd2live.core.PaintSelectionOp.SUBTRACT
        else -> paintSelectOp
    }
    private var paintSelectOpInHand = io.github.psd2live.core.PaintSelectionOp.REPLACE

    /** Changes the paint session's selection; [mode] and the fields [build] adds are one selection request. */
    private fun paintSelect(mode: String, op: io.github.psd2live.core.PaintSelectionOp? = null, build: JsonObjectBuilder.() -> Unit = {}) {
        if (paintTransformInFlight) return
        val session = paintSession ?: ensurePaintSession() ?: return
        if (isPainting && tool != CanvasTool.PAINT_SELECT) return
        val request = buildJsonObject {
            put("mode", mode)
            op?.let { put("op", it.name.lowercase()) }
            build()
        }
        // The wand, a feather or a combination walks the whole raster.
        paintInBackground { session.select(request) }
    }

    /** [points] as a lasso request's points, thinned to what a lasso takes. */
    private fun lassoPoints(session: PaintSession, points: List<Offset>): JsonArray =
        JsonArray(io.github.psd2live.core.thinOutline(points.map { it.x to it.y }, LASSO_MAX_POINTS, 0.5f)
            .map { (x, y) -> framePoint(session, Offset(x, y)) })

    /** A canvas point in the painted layer's frame, as a JSON point of a session request. */
    private fun framePoint(session: PaintSession, p: Offset): JsonArray =
        session.toFrame(p.x, p.y).let { (x, y) -> JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y))) }

    fun selectAllPaint() = paintSelect("all")
    fun deselectPaint() = paintSelect("none")
    fun invertPaintSelection() { if (paintHasSelection) paintSelect("invert") }
    fun featherPaintSelection() = paintSelect("feather") { put("radius", (paintFeather / paintPixelsPerUnit).coerceIn(0.5f, 256f)) }
    /** Grows the selection's edge outwards by [paintSelectGrow], or draws it in by that with [contract]. */
    fun growPaintSelection(contract: Boolean = false) {
        if (paintHasSelection) paintSelect(if (contract) "contract" else "expand") {
            put("radius", (paintSelectGrow / paintPixelsPerUnit).coerceIn(0.5f, 256f))
        }
    }
    /** Selects the layer's pixels by their opacity, Photoshop's Ctrl + click on the thumbnail. */
    fun selectOpaquePaint(op: io.github.psd2live.core.PaintSelectionOp = io.github.psd2live.core.PaintSelectionOp.REPLACE) =
        paintSelect("opaque", op)
    val paintHasSelection: Boolean get() = paintSession?.hasSelection == true

    /** Fills the selection, or the whole layer without one, with the foreground colour - the background one for [secondary]. */
    fun fillPaintSelection(secondary: Boolean = false) {
        if (paintTransformInFlight) return
        val session = paintSession ?: ensurePaintSession() ?: return
        if (isPainting) return
        val color = if (secondary) paintSecondaryColor else paintColor
        val opacity = paintOpacity; val lockAlpha = paintLockAlpha; val name = tr("editor.paint.strokeFillSelection")
        paintInBackground { session.fill(color, opacity, name, lockAlpha) }
    }

    /** Clears what the selection holds, the way Delete does in Photoshop; without a selection there is nothing to clear. */
    fun deletePaintSelection() {
        if (paintTransformInFlight) return
        val session = paintSession ?: return
        if (isPainting || !session.hasSelection) return
        val name = tr("editor.paint.strokeDeleteSelection")
        paintInBackground { session.clear(name) }
    }

    /** Delete in Paint: the last point of a polygon being clicked out, else what the selection holds. */
    fun deleteInPaint() {
        val draft = paintSelectDraft
        if (draft.isNotEmpty()) paintSelectDraft = draft.dropLast(1) else deletePaintSelection()
    }

    /** Lock transparency on or off, the "/" key of Photoshop. */
    fun togglePaintLockAlpha() { paintLockAlpha = !paintLockAlpha }

    /** Runs the paint-only keys the canvas and the material window share; false for any other action. */
    fun paintShortcut(action: ShortcutAction): Boolean {
        when (action) {
            ShortcutAction.TOOL_PAINT_SELECT -> activateTool(CanvasTool.PAINT_SELECT)
            ShortcutAction.TOOL_PAINT_GRADIENT -> activateTool(CanvasTool.PAINT_GRADIENT)
            ShortcutAction.TOOL_PAINT_BLUR -> activateTool(CanvasTool.PAINT_BLUR)
            ShortcutAction.TOOL_PAINT_TRANSFORM -> activateTool(CanvasTool.PAINT_TRANSFORM)
            ShortcutAction.PAINT_DESELECT -> deselectPaint()
            ShortcutAction.PAINT_FILL_SELECTION -> fillPaintSelection()
            ShortcutAction.PAINT_RESET_COLORS -> resetPaintColors()
            ShortcutAction.PAINT_LOCK_ALPHA -> togglePaintLockAlpha()
            else -> return false
        }
        return true
    }

    /** A press of the selection tool: the wand selects at once, the polygon takes a point, the rest start a drag. */
    private fun pressPaintSelect(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean) {
        val session = paintSession ?: return
        val here = canvasPoint(pos, viewport)
        when (paintSelectShape) {
            PaintSelectShape.WAND -> {
                paintSelect("wand", paintSelectOpFor(shift, alt)) {
                    put("point", framePoint(session, here)); put("tolerance", paintTolerance); put("contiguous", paintContiguous)
                }
                isPainting = false
                dragging = false
            }
            PaintSelectShape.POLYGON -> {
                val draft = paintSelectDraft
                val first = draft.firstOrNull()
                if (draft.isEmpty()) paintSelectOpInHand = paintSelectOpFor(shift, alt)
                // A click back on the first point closes the outline.
                if (first != null && draft.size >= 3 && (screenPoint(first, viewport) - pos).getDistance() <= POLYGON_CLOSE_PX) finishPaintPolygon()
                else paintSelectDraft = draft + here
                isPainting = false
                dragging = false
            }
            PaintSelectShape.LASSO -> {
                paintSelectOpInHand = paintSelectOpFor(shift, alt)
                paintSelectDraft = listOf(here)
            }
            PaintSelectShape.RECTANGLE, PaintSelectShape.ELLIPSE -> paintSelectOpInHand = paintSelectOpFor(shift, alt)
            PaintSelectShape.QUICK -> {
                // Every stroke adds to what the last one picked, as Photoshop's quick selection switches to Add after
                // its first: a new selection starts from Ctrl+D. Alt takes away, Shift + Alt intersects the stroke.
                paintSelectOpInHand = paintSelectOpFor(shift, alt).let {
                    if (it == io.github.psd2live.core.PaintSelectionOp.REPLACE) io.github.psd2live.core.PaintSelectionOp.ADD else it
                }
                paintQuickStroke = mutableListOf(here)
                paintQuickLanded = 0
                landPaintQuickSelect(viewport, final = false)
            }
        }
    }

    /** The quick selection stroke in hand, in canvas units; empty when none is. */
    private var paintQuickStroke: MutableList<Offset> = mutableListOf()
    /** How many points of [paintQuickStroke] have been sent to the session; the next piece starts at the last of them. */
    private var paintQuickLanded = 0

    /**
     * Sends the part of the quick selection stroke not yet selected, so the selection grows under the brush as it moves:
     * once it has moved [QUICK_SELECT_STEP_PX] on screen and no earlier piece is still being worked out, or all of it
     * when the stroke ends ([final]). An intersection only makes sense for the stroke as a whole, so it waits for the end.
     */
    private fun landPaintQuickSelect(viewport: CanvasViewport, final: Boolean) {
        val session = paintSession ?: return
        val stroke = paintQuickStroke
        val from = (paintQuickLanded - 1).coerceAtLeast(0)
        if (stroke.isEmpty() || (paintQuickLanded > 0 && from >= stroke.size - 1)) return
        val op = paintSelectOpInHand
        val intersect = op == io.github.psd2live.core.PaintSelectionOp.INTERSECT
        if (!final) {
            if (intersect || paintWorking) return
            if (paintQuickLanded > 0 && (screenPoint(stroke.last(), viewport) - screenPoint(stroke[from], viewport)).getDistance() < QUICK_SELECT_STEP_PX) return
        }
        val piece = if (intersect) stroke.toList() else stroke.subList(from, stroke.size).toList()
        paintQuickLanded = stroke.size
        val radius = (paintQuickSelectSize / paintPixelsPerUnit / 2f).coerceIn(0.5f, 512f)
        paintSelect("quick", op) {
            put("points", lassoPoints(session, piece)); put("radius", radius); put("tolerance", paintTolerance)
        }
    }

    /** The lasso follows the drag, a point every couple of screen pixels. */
    private fun movePaintSelect(pos: Offset, viewport: CanvasViewport) {
        if (paintSelectShape == PaintSelectShape.QUICK && paintQuickStroke.isNotEmpty()) {
            if ((screenPoint(paintQuickStroke.last(), viewport) - pos).getDistance() >= 2f) paintQuickStroke.add(canvasPoint(pos, viewport))
            landPaintQuickSelect(viewport, final = false)
            return
        }
        if (paintSelectShape != PaintSelectShape.LASSO) return
        val draft = paintSelectDraft
        val last = draft.lastOrNull()
        if (last == null || (screenPoint(last, viewport) - pos).getDistance() >= 2f) paintSelectDraft = draft + canvasPoint(pos, viewport)
    }

    /** Closes the polygon being clicked out into a selection; fewer than three points select nothing. */
    fun finishPaintPolygon(): Boolean {
        val draft = paintSelectDraft
        if (draft.isEmpty()) return false
        paintSelectDraft = emptyList()
        val session = paintSession ?: return true
        if (draft.size >= 3) paintSelect("lasso", paintSelectOpInHand) { put("points", lassoPoints(session, draft)) }
        return true
    }

    /** Ends a selection drag: the box, the ellipse or the lasso becomes the selection; a bare click drops it. */
    private fun releasePaintSelect(viewport: CanvasViewport) {
        val session = paintSession ?: return
        val s = paintStrokeStart
        val c = paintStrokeCurrent
        val replacing = paintSelectOpInHand == io.github.psd2live.core.PaintSelectionOp.REPLACE
        when (paintSelectShape) {
            PaintSelectShape.RECTANGLE, PaintSelectShape.ELLIPSE -> if (s != null && c != null) {
                // A click without a drag deselects, as in Photoshop - unless it was meant to add or take away.
                val a = canvasPoint(s, viewport)
                val b = canvasPoint(c, viewport)
                val rectangle = paintSelectShape == PaintSelectShape.RECTANGLE
                if ((c - s).getDistance() < 2f) { if (replacing) deselectPaint() }
                // On a turned or slanted layer the box drawn on the canvas is not a box of the layer's own frame: its
                // outline goes over as a polygon - four corners, or the ellipse traced at 64 points.
                else if (!session.frame.isAxisAligned) {
                    val outline = if (rectangle) listOf(a, Offset(b.x, a.y), b, Offset(a.x, b.y)) else {
                        val cx = (a.x + b.x) / 2f; val cy = (a.y + b.y) / 2f
                        val rx = kotlin.math.abs(b.x - a.x) / 2f; val ry = kotlin.math.abs(b.y - a.y) / 2f
                        (0 until 64).map { i -> val t = i * 2.0 * PI / 64; Offset(cx + rx * cos(t).toFloat(), cy + ry * sin(t).toFloat()) }
                    }
                    paintSelect("lasso", paintSelectOpInHand) { put("points", lassoPoints(session, outline)) }
                }
                else paintSelect(if (rectangle) "rectangle" else "ellipse", paintSelectOpInHand) {
                    put("from", framePoint(session, a)); put("to", framePoint(session, b))
                }
            }
            PaintSelectShape.LASSO -> {
                val draft = paintSelectDraft
                paintSelectDraft = emptyList()
                if (draft.size >= 3) paintSelect("lasso", paintSelectOpInHand) { put("points", lassoPoints(session, draft)) }
                else if (replacing) deselectPaint()
            }
            PaintSelectShape.QUICK -> {
                landPaintQuickSelect(viewport, final = true)
                paintQuickStroke = mutableListOf()
                paintQuickLanded = 0
            }
            else -> Unit
        }
    }

    /** A free transform in hand: the box over the lifted pixels, where they sat on the raster, and how they look. */
    internal class PaintTransformInHand(val box: PaintTransformBox, val region: java.awt.Rectangle,
        val preview: androidx.compose.ui.graphics.ImageBitmap)

    /** The free transform in hand, or null; its pixels are off the raster ([PaintSession.lift]) meanwhile. */
    var paintTransform by mutableStateOf<PaintTransformInHand?>(null)
        private set
    /** Smooth (bilinear) resampling for a transform; off keeps hard pixels, for pixel art. */
    var paintTransformSmooth by mutableStateOf(true)
    /** Whether a lift is being worked out: the box arrives when it has. */
    private var paintTransformLifting by mutableStateOf(false)
    /** Bumped whenever a transform is dropped, so a lift arriving after is put back rather than shown. */
    private var paintTransformSerial = 0
    private var paintTransformHandle: PaintTransformBox.Handle? = null
    private var paintTransformStart = io.github.psd2live.document.LayerTransform.IDENTITY
    private var paintTransformFrom = Offset.Zero

    /** Whether a free transform is in hand or on its way: the other paint commands wait for it to be applied or cancelled. */
    val paintTransformInFlight: Boolean get() = paintTransform != null || paintTransformLifting

    /**
     * Lifts the selection's pixels - the layer's, without one - into a free transform box. Nothing happens on a layer
     * with nothing on it, which the bar says.
     */
    fun beginPaintTransform() {
        if (paintTransformInFlight || isPainting) return
        val session = paintSession ?: ensurePaintSession() ?: return
        val serial = paintTransformSerial
        paintTransformLifting = true
        paintInBackground {
            var lift: PaintLift? = null
            var answered = false
            try { lift = session.lift(); answered = true } finally {
                val taken = lift
                val preview = taken?.let { lifted ->
                    BufferedImage(lifted.region.width, lifted.region.height, BufferedImage.TYPE_INT_ARGB).also {
                        it.setRGB(0, 0, lifted.region.width, lifted.region.height, lifted.pixels, 0, lifted.region.width)
                    }.toImageBitmapFast()
                }
                java.awt.EventQueue.invokeLater {
                    paintTransformLifting = false
                    when {
                        // A failed lift has said why already; one with nothing to take says so here.
                        taken == null || preview == null -> if (answered && serial == paintTransformSerial) error = tr("editor.paintTransform.nothing")
                        serial != paintTransformSerial || paintSession !== session -> paintInBackground { session.abandonStroke() }
                        else -> paintTransform = PaintTransformInHand(paintTransformBox(session, taken.region), taken.region, preview)
                    }
                }
            }
        }
    }

    /** The box over raster [region] of [session], as the canvas shows it through the layer's transform. */
    private fun paintTransformBox(session: PaintSession, region: java.awt.Rectangle): PaintTransformBox {
        fun shown(x: Int, y: Int): Offset {
            val fx = session.originX + x / session.scaleX; val fy = session.originY + y / session.scaleY
            return Offset(session.frame.x(fx, fy), session.frame.y(fx, fy))
        }
        val origin = shown(region.x, region.y)
        return PaintTransformBox(origin, shown(region.x + region.width, region.y) - origin, shown(region.x, region.y + region.height) - origin)
    }

    /**
     * Lays the transformed pixels down as one stroke - Enter, or picking another tool - and runs [then] once they are.
     * A box never moved puts the pixels back as they were and records nothing.
     */
    fun applyPaintTransform(then: () -> Unit = {}) {
        val hand = paintTransform ?: return
        val session = paintSession ?: return
        paintTransform = null
        paintTransformHandle = null
        isPainting = false
        val shown = hand.box.transform
        // The box moved the pixels as the canvas shows them; the session takes the same move in the layer's own frame.
        val frame = session.frame
        val matrix = frame.inverse().after(shown.after(frame))
        val name = tr("editor.paint.strokeTransform"); val smooth = paintTransformSmooth
        paintInBackground {
            if (shown.isIdentity) session.abandonStroke() else session.transform(matrix, smooth, name)
            java.awt.EventQueue.invokeLater(then)
        }
    }

    /**
     * Puts the lifted pixels back where they were: Esc, or undo while transforming. [now] does it before returning
     * rather than after the edits queued, for a window closing on the session.
     */
    fun cancelPaintTransform(now: Boolean = false) {
        if (!paintTransformInFlight) return
        val session = paintSession
        paintTransformSerial++
        val hand = paintTransform
        paintTransform = null
        paintTransformHandle = null
        if (hand == null || session == null) return
        if (now) session.abandonStroke() else paintInBackground { session.abandonStroke() }
    }

    /** Forgets a transform whose session has gone: the session's end already put its pixels back. */
    private fun dropPaintTransformState() {
        paintTransformSerial++
        paintTransform = null
        paintTransformHandle = null
    }

    /** A press of the transform tool: a handle, the inside or the outside of the box; without a box, one is lifted. */
    private fun pressPaintTransform(pos: Offset, viewport: CanvasViewport) {
        val hand = paintTransform
        if (hand == null) {
            isPainting = false; dragging = false
            beginPaintTransform()
            return
        }
        val here = canvasPoint(pos, viewport)
        paintTransformHandle = hand.box.hit(here, PAINT_TRANSFORM_HANDLE_PX / viewport.scale.toFloat())
        paintTransformStart = hand.box.transform
        paintTransformFrom = here
    }

    /** Drags the box: Shift frees a corner's proportions and steps a turn by 15°, Alt scales about the middle. */
    private fun movePaintTransform(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean) {
        val hand = paintTransform ?: return
        val handle = paintTransformHandle ?: return
        hand.box.transform = hand.box.dragged(handle, paintTransformStart, paintTransformFrom, canvasPoint(pos, viewport),
            free = shift, fromCenter = alt, snap = shift)
    }

    /** Lands the gradient dragged from [paintStrokeStart] to [paintStrokeCurrent]. */
    private fun releasePaintGradient(viewport: CanvasViewport) {
        val session = paintSession ?: return
        val s = paintStrokeStart ?: return
        val c = paintStrokeCurrent ?: return
        if ((c - s).getDistance() < 2f) return
        val from = canvasPoint(s, viewport)
        val to = canvasPoint(c, viewport)
        val (x0, y0) = session.toFrame(from.x, from.y)
        val (x1, y1) = session.toFrame(to.x, to.y)
        val start = paintColor
        val end = if (paintGradientEnd == PaintGradientEnd.TRANSPARENT) paintColor.copy(alpha = 0f) else paintSecondaryColor
        val radial = paintGradientRadial; val opacity = paintOpacity; val lockAlpha = paintLockAlpha
        val name = tr("editor.paint.strokeGradient")
        paintInBackground { session.gradient(x0, y0, x1, y1, start, end, radial, opacity, name, lockAlpha) }
    }

    /** Repaints the preview at most every ~40 ms: a gesture fires far more moves than frames. */
    private fun refreshPaintPreview() {
        val now = System.nanoTime()
        if (lastPaintBitmapAt != 0L && now - lastPaintBitmapAt < 40_000_000L) return
        lastPaintBitmapAt = now
        paintSession?.refreshPreview()
    }

    fun cancel() {
        clearPendingDrag()
        dismissPickMenu()
        skeletonEntrySerial++
        if (busy) return
        val restoredCageAngle = if (cageDragging || cageAnchorDragging) cageAtPress?.frameAngleDeg else null
        if (cageDragging) {
            transformCage = cageAtPress
            clearCageDragState()
        } else if (cageAnchorDragging) {
            transformCage = cageAtPress
            cageAnchorDragging = false
            activeCageHandle = CageHandle.None
            cageAtPress = null
        }
        autoFittedCage = null
        if (poseDrag != null) {
            poseDrag = null; draggingIkTargetId = null; ikTargetDragOrigin = null; ikTargetDragValues = null; ikTargetPoseDraft = null
            viewModel.cancelParameterScrub()
        }
        cancelPaintTransform()
        // Every tip edits pixels as it goes, so an abandoned gesture has to give them back.
        val session = paintSession
        if (isPainting && session != null && tool != CanvasTool.PAINT_TRANSFORM) {
            session.abandonStroke()
            session.refreshPreview()
        }
        endBrushAdjust(cancel = true)
        clearInflatePinState()
        preview = null; pending = null; dragging = false; targetAtPress = null; original = null; topologyFills = null
        swingHandle = null
        interiorTool.cancel()
        featureTool.cancel()
        simObstacleTool.cancel()
        simCollisionPaintTool.cancel()
        simTextureDirectionTool.cancel()
        knifeDraft = emptyList(); knifeDrawableId = null; subdividing = false; subdivideEdges = emptySet()
        knifeHover = null; knifeSnapKind = null
        meshAddChainVertex = null; meshAddChainDrawableId = null; meshAddDragStartVertex = null; meshAddDragCurrent = null
        meshAddPreviewBlocked = false; meshAddHoveredEdge = null; meshAddDragMoved = false
        meshErasing = false; meshDeleteClickPending = false
        meshDeletePressVertex = null; meshDeletePressEdge = null
        meshDeleteHoveredVertex = null; meshDeleteHoveredEdge = null; meshDeleteHoveredEdgeRole = null
        meshEraserVertices = emptySet(); meshEraserEdges = emptySet()
        splitDragState = null
        splitSession?.finishCurrentCurve()
        placementInput = null; knifeInput = null; pathInput = null
        placement = null; placementHandle = PlacementHandle.NONE; placementDragStart = null; placementDragSnapshot = null
        glueStroking = false
        weightStroking = false
        weightStroke = emptyMap()
        weightGradient = null
        weightStrokePose = null
        weightStrokePoints.clear()
        glueStrokeA = emptySet()
        glueStrokeB = emptySet()
        poseDrag = null
        activeBezierAnchor = null; activeBezierHandle = null; activeBezierHandleStart = null
        selectedBezierAnchor = null; stickyBezierHoverAnchor = null
        activeBrushWeights = null; activeBrushCenter = null; endMeshStroke()
        marquee = emptyList(); pendingEditObjectPick = null; pendingBrushObjectPick = null; pendingBrushUsesEditMeshes = false; draft = emptyList(); draftPathId = null; drawingPath = false
        pathDragging = false
        axis = null; gestureState = null; objectTargets = emptyList(); pendingObjects = emptyList()
        activeHandle = BoundingHandle.NONE
        initialBounds = null
        boxDrag = false; dragIndices = emptyList(); softWeightsAtPress = emptyList()
        endTransformBox()
        anchorDragging = false
        isPainting = false; isSampling = false; paintStrokeStart = null; paintStrokeCurrent = null
        paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf(); paintStabilizerInHand = null
        // The frame belongs to the tool session, so cancelling is the only thing that drops it, anchor and all.
        frameAngle = restoredCageAngle ?: 0f
        transformAnchor = null
        initialScreenPoints = emptyList()
    }

    fun resetSelection() {
        if (!busy) cancel()
        selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
        activePath = null; pathPoint = -1; pathDragging = false
    }

    /**
     * Arms [next]. Creation tools ride the create strip and do not switch [hierarchyMode] (except
     * leaving paint). Other tools whose mode palette does not offer them still enter their mode first.
     */
    fun activateTool(next: CanvasTool) {
        if (busy) return
        val resolved = if (next == CanvasTool.TRANSFORM) {
            if (hierarchyMode == EditHierarchyMode.PAINT) CanvasTool.PAINT_TRANSFORM else CanvasTool.SELECT
        } else next
        skeletonEntrySerial++
        endTemporarySelection()
        if (resolved in CREATION_TOOLS) {
            activateCreationTool(resolved)
            return
        }
        createSessionReturnMode = null
        if (resolved in SKELETON_TOOLS) {
            // The skeleton tools are how the skeleton is reached, so arming one enters Skeleton mode on it.
            if (resolved == CanvasTool.SKELETON_EDIT) beginSkeletonEdit() else beginSkeletonPose()
            return
        }
        if (resolved !in palette()) {
            val mode = modeForTool(resolved)
            if (skeletonSelected) deselectSkeleton()
            if (!hasPartFor(mode)) { deferMode(mode, resolved); return }
            enterMode(mode)
        }
        // Another tool puts a free transform in hand down where it is, as Photoshop's Apply does.
        if (resolved != CanvasTool.PAINT_TRANSFORM) applyPaintTransform()
        cancel()
        switchBrushPresetDomain(resolved)
        tool = resolved
        if (resolved == CanvasTool.MESH_POINT) meshPointMode = MeshPointMode.POINT
        else if (resolved == CanvasTool.MESH_KNIFE) meshPointMode = MeshPointMode.LINE
        error = null
        // Warp Level 2 + Level 1 coexistence: activating a deform brush or vertex marquee on a Level-2-only Warp
        // automatically enables Level 1 so the user can sculpt/select lattice vertices immediately.
        if (isRigMode && target()?.kind == "warp" && 1 !in editLevels &&
            (resolved in DEFORM_BRUSH_TOOLS || resolved == CanvasTool.LASSO_SELECT || resolved == CanvasTool.BRUSH_SELECT)
        ) {
            switchEditLevels(editLevels + 1)
        }
        if (resolved == CanvasTool.PAINT_TRANSFORM && hierarchyMode == EditHierarchyMode.PAINT) beginPaintTransform()
        if (resolved == CanvasTool.LASSO_SELECT) selectionStyle = SelectionStyle.LASSO
        else if (resolved == CanvasTool.SELECT) selectionStyle = SelectionStyle.BOX
        clearHover()
    }

    /**
     * Arms a creation tool. With a valid selection, enters place-then-confirm; otherwise waits for a pick.
     */
    private fun activateCreationTool(next: CanvasTool) {
        // Creation works on drawables and deformers; the skeleton target gives way, keeping its edit.
        if (skeletonSelected) deselectSkeleton()
        if (hierarchyMode == EditHierarchyMode.PAINT) {
            leavePaintForCreation()
        }
        if (next == CanvasTool.GLUE) {
            if (createSessionReturnMode == null) createSessionReturnMode = hierarchyMode
            cancel()
            deferredMode = null
            tool = next
            error = null
            clearHover()
            return
        }
        if (next == CanvasTool.CREATE_DEFORM_PATH) {
            if (target()?.kind != "mesh") {
                deferCreation(next)
                return
            }
            beginPlacement(
                kind = CreatePlacementKind.PATH,
                relation = CreateRelation.AS_CHILD,
                anchorKind = "mesh",
                anchorId = target()!!.id,
                anchorLabel = model.drawables.firstOrNull { it.id.raw == target()!!.id }?.name ?: target()!!.id,
                meshIds = listOf(target()!!.id),
            )
            return
        }
        val meshTarget = target()?.takeIf { it.kind == "mesh" }
        val deformerId = state.selectedDeformerId
        when {
            next == CanvasTool.CREATE_WARP && warpAddTo == WarpAddTo.CHILD_OF_SELECTED_DEFORMER && deformerId != null -> {
                val d = model.deformers.firstOrNull { it.id.raw == deformerId } ?: run { deferCreation(next); return }
                beginPlacement(CreatePlacementKind.WARP, CreateRelation.AS_CHILD, "deformer", d.id.raw, d.name, emptyList())
            }
            meshTarget != null -> {
                val kind = if (next == CanvasTool.CREATE_ROTATION) CreatePlacementKind.ROTATION else CreatePlacementKind.WARP
                val name = model.drawables.firstOrNull { it.id.raw == meshTarget.id }?.name ?: meshTarget.id
                val meshes = objects.mapNotNull { target(model, it, null)?.takeIf { t -> t.kind == "mesh" }?.id }
                    .ifEmpty { listOf(meshTarget.id) }
                beginPlacement(kind, CreateRelation.AS_PARENT, "mesh", meshTarget.id, name, meshes)
            }
            deformerId != null && next == CanvasTool.CREATE_WARP -> {
                val d = model.deformers.firstOrNull { it.id.raw == deformerId } ?: run { deferCreation(next); return }
                beginPlacement(CreatePlacementKind.WARP, CreateRelation.AS_CHILD, "deformer", d.id.raw, d.name, emptyList())
            }
            else -> deferCreation(next)
        }
    }

    /**
     * Starts place-then-confirm from the hierarchy tree (Blender-style Add Parent / Add Child).
     * [anchorId] is a drawable id when [anchorIsDeformer] is false, else a deformer id.
     */
    fun beginTreeCreate(
        kind: CreatePlacementKind,
        relation: CreateRelation,
        anchorIsDeformer: Boolean,
        anchorId: String,
    ) {
        if (busy || !editable) return
        if (hierarchyMode == EditHierarchyMode.PAINT) leavePaintForCreation()
        if (anchorIsDeformer) {
            val d = model.deformers.firstOrNull { it.id.raw == anchorId } ?: return
            selectDeformer(anchorId)
            when (kind) {
                CreatePlacementKind.PATH -> return // paths attach via other entry points
                CreatePlacementKind.WARP -> {
                    val meshes = if (relation == CreateRelation.AS_PARENT) {
                        descendantMeshIds(anchorId)
                    } else {
                        model.drawables.filter { it.parentDeformerId?.raw == anchorId }.map { it.id.raw }
                    }
                    beginPlacement(kind, relation, "deformer", anchorId, d.name, meshes)
                }
                CreatePlacementKind.ROTATION -> {
                    // Remount the deformer itself; descendant meshes are listed for scope preview only.
                    val meshes = descendantMeshIds(anchorId)
                    beginPlacement(kind, CreateRelation.AS_PARENT, "deformer", anchorId, d.name, meshes)
                }
            }
        } else {
            val drawable = model.drawables.firstOrNull { it.id.raw == anchorId } ?: return
            val layer = state.previewModel?.rig?.layerIdByDrawableId?.get(drawable.id.raw)
            if (layer != null) selectLayer(layer)
            when (kind) {
                CreatePlacementKind.PATH -> beginPlacement(
                    CreatePlacementKind.PATH, CreateRelation.AS_CHILD, "mesh", drawable.id.raw, drawable.name, listOf(drawable.id.raw),
                )
                CreatePlacementKind.WARP, CreatePlacementKind.ROTATION -> {
                    beginPlacement(kind, CreateRelation.AS_PARENT, "mesh", drawable.id.raw, drawable.name, listOf(drawable.id.raw))
                }
            }
        }
    }

    /**
     * Selects an imported image for the transform tool in object mode: the import is committed with its mesh, and moving,
     * scaling or rotating it is the same mesh edit as for any object.
     */
    fun selectImportedLayer(layerId: String) {
        cancel()
        deferredMode = null
        hierarchyMode = EditHierarchyMode.DEFORM
        tool = CanvasTool.SELECT
        selectLayer(layerId)
        error = null
        clearHover()
    }

    private fun descendantMeshIds(deformerId: String): List<String> {
        val byParent = model.deformers.groupBy { it.parent?.raw }
        val under = mutableSetOf<String>()
        fun walk(id: String) {
            under.add(id)
            byParent[id].orEmpty().forEach { walk(it.id.raw) }
        }
        walk(deformerId)
        return model.drawables.filter { it.parentDeformerId?.raw in under }.map { it.id.raw }
    }

    private fun beginPlacement(
        kind: CreatePlacementKind,
        relation: CreateRelation,
        anchorKind: String,
        anchorId: String,
        anchorLabel: String,
        meshIds: List<String>,
    ) {
        if (createSessionReturnMode == null) createSessionReturnMode = hierarchyMode
        cancelKeepingReturnMode()
        deferredMode = null
        placementInput = null; pathInput = null
        val spaceParentId = resolvePlacementSpaceParent(relation, anchorKind, anchorId, meshIds)
        val local = placementLocalBounds(meshIds, anchorKind, anchorId, spaceParentId)
        val cx = local[0] + local[2] / 2f
        val cy = local[1] + local[3] / 2f
        val parentIsWarp = spaceParentId != null &&
            model.deformers.any { it.id.raw == spaceParentId && it is Deformer.Warp }
        // Handle lengths are model units even when the pivot is in a warp's UV space.
        val tipLen = if (parentIsWarp) 100f else max(local[2], local[3]) * 0.35f + 40f
        val name = when (kind) {
            CreatePlacementKind.WARP -> tr("editor.defaultWarpName", anchorLabel)
            CreatePlacementKind.ROTATION -> tr("editor.defaultRotationName", anchorLabel)
            CreatePlacementKind.PATH -> anchorLabel
        }
        val part = warpCreatePartId
            ?: meshIds.firstOrNull()?.let { model.partByDrawable()[DrawableId(it)]?.raw }
            ?: (anchorKind == "deformer").takeIf { it }?.let {
                model.deformers.firstOrNull { d -> d.id.raw == anchorId }?.partId?.raw
            }
        placement = CreatePlacement(
            kind = kind,
            relation = relation,
            anchorKind = anchorKind,
            anchorId = anchorId,
            anchorLabel = anchorLabel,
            meshIds = meshIds,
            spaceParentId = spaceParentId,
            name = name,
            partId = part,
            localX = local[0],
            localY = local[1],
            localW = local[2].coerceAtLeast(1e-3f),
            localH = local[3].coerceAtLeast(1e-3f),
            originX = cx,
            originY = cy,
            tipX = cx + tipLen,
            tipY = cy,
            rows = warpCreateGridRows,
            cols = warpCreateGridCols,
            bezierRows = warpCreateBezierRows,
            bezierCols = warpCreateBezierCols,
        )
        if (kind == CreatePlacementKind.WARP || kind == CreatePlacementKind.ROTATION) {
            placementInput = startInput(anchorId, placementMapping(spaceParentId), emptyList<Unit>())
        }
        tool = when (kind) {
            CreatePlacementKind.WARP -> CanvasTool.CREATE_WARP
            CreatePlacementKind.ROTATION -> CanvasTool.CREATE_ROTATION
            CreatePlacementKind.PATH -> CanvasTool.CREATE_DEFORM_PATH
        }
        if (kind == CreatePlacementKind.PATH) {
            drawingPath = true
            draft = emptyList()
            draftPathId = null
            pathClosed = false
        }
        error = null
        clearHover()
    }

    /** Parent id the new deformer will live under — same rules as [commitPlacedWarp] / [CanvasEdits]. */
    private fun resolvePlacementSpaceParent(
        relation: CreateRelation,
        anchorKind: String,
        anchorId: String,
        meshIds: List<String>,
    ): String? = when {
        relation == CreateRelation.AS_CHILD && anchorKind == "deformer" -> anchorId
        relation == CreateRelation.AS_PARENT && anchorKind == "deformer" ->
            model.deformers.firstOrNull { it.id.raw == anchorId }?.parent?.raw
        else -> meshIds.firstOrNull()?.let { mid ->
            model.drawables.firstOrNull { it.id.raw == mid }?.parentDeformerId?.raw
        }
    }

    /**
     * Parent-local AABB [x,y,w,h] for the placement ghost.
     * Uses mesh / deformer geometry points directly — same source as create-from-selection —
     * never camera-world envelopes.
     */
    private fun placementLocalBounds(
        meshIds: List<String>,
        anchorKind: String,
        anchorId: String,
        spaceParentId: String?,
    ): FloatArray {
        val pts = mutableListOf<Float>()
        for (id in meshIds) {
            val layer = state.previewModel?.rig?.layerIdByDrawableId?.get(id) ?: continue
            val t = target(model, layer, null) ?: continue
            pts.addAll(t.geometry.points.toList())
        }
        if (pts.isEmpty() && anchorKind == "deformer") {
            if (spaceParentId == anchorId) {
                // Empty child under [anchorId]: cover the parent's local domain.
                val parent = model.deformers.firstOrNull { it.id.raw == anchorId }
                return when (parent) {
                    is Deformer.Warp -> floatArrayOf(-0.05f, -0.05f, 1.1f, 1.1f)
                    is Deformer.Rotation -> floatArrayOf(-55f, -55f, 110f, 110f)
                    null -> floatArrayOf(-50f, -50f, 100f, 100f)
                }
            }
            val t = target(model, null, anchorId)
            if (t != null) pts.addAll(t.geometry.points.toList())
        }
        if (pts.size < 4) {
            val underWarp = spaceParentId != null &&
                model.deformers.any { it.id.raw == spaceParentId && it is Deformer.Warp }
            return if (underWarp) floatArrayOf(-0.05f, -0.05f, 1.1f, 1.1f)
            else floatArrayOf(-50f, -50f, 100f, 100f)
        }
        val b = RigGeometryTools.bounds(pts.toFloatArray())
        return floatArrayOf(
            b[0] - b[2] * 0.05f,
            b[1] - b[3] * 0.05f,
            b[2] * 1.1f,
            b[3] * 1.1f,
        )
    }

    private fun cancelKeepingReturnMode() {
        val keep = createSessionReturnMode
        cancel()
        createSessionReturnMode = keep
    }

    fun updatePlacementName(name: String) { placement = placement?.copy(name = name) }
    fun updatePlacementPart(partId: String?) { placement = placement?.copy(partId = partId) }
    fun updatePlacementGrid(rows: Int, cols: Int) {
        placement = placement?.copy(rows = rows.coerceIn(1, 32), cols = cols.coerceIn(1, 32))
        warpCreateGridRows = rows.coerceIn(1, 32)
        warpCreateGridCols = cols.coerceIn(1, 32)
    }
    fun updatePlacementBezier(rows: Int, cols: Int) {
        placement = placement?.copy(bezierRows = rows.coerceIn(1, 16), bezierCols = cols.coerceIn(1, 16))
        warpCreateBezierRows = rows.coerceIn(1, 16)
        warpCreateBezierCols = cols.coerceIn(1, 16)
    }

    fun updatePlacementRotationDirection(deg: Float) {
        val p = placement?.takeIf { it.kind == CreatePlacementKind.ROTATION } ?: return
        val parentIsWarp = p.spaceParentId != null &&
            model.deformers.any { it.id.raw == p.spaceParentId && it is Deformer.Warp }
        val minLen = if (parentIsWarp) 0.05f else 20f
        val len = hypot(p.tipX - p.originX, p.tipY - p.originY).coerceAtLeast(minLen)
        val rad = Math.toRadians(deg.toDouble())
        placement = p.copy(
            tipX = p.originX + (len * cos(rad)).toFloat(),
            tipY = p.originY + (len * sin(rad)).toFloat(),
        )
    }

    fun cancelPlacement() = clearPlacementUi()

    private fun clearPlacementUi() {
        placement = null
        placementInput = null; pathInput = null
        placementHandle = PlacementHandle.NONE
        placementDragStart = null
        placementDragSnapshot = null
        drawingPath = false
        draft = emptyList()
        val returnMode = createSessionReturnMode
        createSessionReturnMode = null
        if (returnMode != null && returnMode != hierarchyMode && returnMode != EditHierarchyMode.PAINT) {
            hierarchyMode = returnMode
        }
        tool = CanvasTool.SELECT
        clearHover()
    }

    /** Commits the placed ghost into the model. */
    fun confirmPlacement() {
        val p = placement ?: return
        if (!editable || busy) return
        when (p.kind) {
            CreatePlacementKind.PATH -> {
                if (draft.size >= 2) finishPath()
                else error = tr("editor.placementPathNeedPoints")
                return
            }
            CreatePlacementKind.WARP -> commitPlacedWarp(p)
            CreatePlacementKind.ROTATION -> commitPlacedRotation(p)
        }
    }

    /** A new deformer's ID made from what creates it (StableIds): the same gesture on the same rig names the same object. */
    private fun newDeformerId(prefix: String, vararg inputs: Any?): String =
        StableIds.fresh(StableIds.stem(prefix, *inputs)) { id -> model.deformers.any { it.id.raw == id } }

    private fun commitPlacedWarp(p: CreatePlacement) {
        val id = newDeformerId("Warp_", p)
        val cmd = buildJsonObject {
            put("op", "canvas_create_warp")
            put("id", id)
            put("name", p.name)
            put("rows", p.rows)
            put("columns", p.cols)
            if (p.partId != null) put("part_id", p.partId!!)
            // Bounds already parent-local, as the command takes them.
            put("bounds", buildJsonObject {
                put("x", p.localX); put("y", p.localY); put("w", p.localW); put("h", p.localH)
            })
            when {
                p.relation == CreateRelation.AS_CHILD && p.anchorKind == "deformer" && p.meshIds.isEmpty() -> {
                    put("add_to", "child_of_deformer")
                    put("parent_id", p.anchorId)
                    put("meshes", JsonArray(emptyList()))
                }
                p.relation == CreateRelation.AS_PARENT && p.anchorKind == "deformer" -> {
                    put("add_to", "parent_of_deformer")
                    put("deformer_id", p.anchorId)
                    put("meshes", JsonArray(p.meshIds.map(::JsonPrimitive)))
                }
                else -> {
                    put("add_to", "parent_of_selected")
                    put("meshes", JsonArray(p.meshIds.map(::JsonPrimitive)))
                }
            }
        }
        val input = placementInput ?: return
        val controls = try {
            SceneBezierEdits.prepare(CanvasEdits.apply(input.model.rig.puppet, cmd), "divisions", buildJsonObject {
                put("target", "warp:$id"); put("rows", p.bezierRows); put("columns", p.bezierCols)
            })
        } catch (failure: Exception) { error = failure.message; return }
        commitPlacedInput(input, listOf(cmd, controls), id)
    }

    private fun commitPlacedRotation(p: CreatePlacement) {
        val id = newDeformerId("Rotation_", p)
        val angleDeg = Math.toDegrees(
            atan2((p.tipY - p.originY).toDouble(), (p.tipX - p.originX).toDouble()),
        ).toFloat()
        val cmd = buildJsonObject {
            put("op", "canvas_create_rotation")
            put("preservePose", true)
            put("id", id)
            put("name", p.name)
            if (p.partId != null) put("part_id", p.partId!!)
            // Origin already parent-local — same as create-from-selection.
            put("origin", JsonArray(listOf(p.originX, p.originY).map(::JsonPrimitive)))
            put("angle", angleDeg)
            put("handle_length", hypot(p.tipX - p.originX, p.tipY - p.originY).coerceAtLeast(1e-4f))
            when {
                p.relation == CreateRelation.AS_PARENT && p.anchorKind == "deformer" -> {
                    put("add_to", "parent_of_deformer")
                    put("deformer_id", p.anchorId)
                }
                else -> {
                    require(p.meshIds.isNotEmpty()) { "Rotation needs meshes" }
                    put("add_to", "parent_of_selected")
                    put("meshes", JsonArray(p.meshIds.map(::JsonPrimitive)))
                }
            }
        }
        commitPlacedInput(placementInput ?: return, listOf(cmd), id)
    }

    /** The ghost stays up until the write lands, so a refused one can be adjusted or cancelled. */
    private fun commitPlacedInput(input: CanvasInputBuffer<Unit, DrawableSpaceMapping>, commands: List<JsonObject>, id: String) {
        commitInput(input, commands) {
            if (placementInput === input) { placementInput = null; placement = null }
            finishCreateSession(id)
        }
    }

    /** Confirms a multi-input draft against its own start; a refused write leaves the draft open for Esc. */
    private fun <I, F> commitInput(input: CanvasInputBuffer<I, F>, commands: List<JsonObject>, onSuccess: () -> Unit) {
        topologyFills = null
        if (!editable || !input.open) return
        when (val submit = input.submit(draftScope(), JsonArray(commands))) {
            is CanvasDraftSubmit.Rejected -> error = submit.failure
            CanvasDraftSubmit.Unchanged -> onSuccess()
            is CanvasDraftSubmit.Write -> {
                preview = submit.preview; busy = true; error = null
                viewModel.saveAuthoringEdits(submit.state, submit.edits) { failure ->
                    busy = false; preview = null; error = failure
                    if (input.settle(failure)) onSuccess()
                }
            }
        }
    }

    /** Mapping for [CreatePlacement.spaceParentId]; root uses identity (model with camera Y-flip). */
    private fun placementMapping(spaceParentId: String?): DrawableSpaceMapping {
        placementInput?.takeIf { placement?.spaceParentId == spaceParentId }?.let { return it.frame }
        if (spaceParentId == null) return DrawableSpaceMapping(null)
        val world = targetCache(model).worlds[DeformerId(spaceParentId)]
            ?: error("Parent deformer world unavailable: $spaceParentId")
        return DrawableSpaceMapping(world)
    }

    private fun placementLocalToScreen(
        lx: Float,
        ly: Float,
        viewport: CanvasViewport,
        mapping: DrawableSpaceMapping,
    ): Offset {
        val w = mapping.localToWorld(floatArrayOf(lx, ly))
        return Offset(viewport.x(w[0]).toFloat(), viewport.yFromWorld(w[1]).toFloat())
    }

    private fun rotationProjection(ox: Float, oy: Float, viewport: CanvasViewport, mapping: DrawableSpaceMapping) =
        RotationGuideProjection(Offset(ox, oy), mapping) { x, y ->
            Offset(viewport.x(x).toFloat(), viewport.yFromWorld(y).toFloat())
        }

    private fun placementScreenToLocal(
        point: Offset,
        viewport: CanvasViewport,
        mapping: DrawableSpaceMapping,
        seed: Pair<Float, Float>,
    ): Pair<Float, Float> {
        val world = floatArrayOf(
            ((point.x - viewport.offsetX) / viewport.scale).toFloat(),
            -((point.y - viewport.offsetY) / viewport.scale).toFloat(),
        )
        val out = mapping.worldToLocalLinearized(world, floatArrayOf(seed.first, seed.second), world, setOf(0))
        return out[0] to out[1]
    }

    /** Screen AABB of the four projected parent-local corners (display / hit-test only). */
    fun placementScreenRect(viewport: CanvasViewport): Rect? {
        val p = placement ?: return null
        return when (p.kind) {
            CreatePlacementKind.WARP -> placementScreenRectOf(p, viewport)
            else -> null
        }
    }

    private fun placementScreenRectOf(p: CreatePlacement, viewport: CanvasViewport): Rect? {
        if (p.kind != CreatePlacementKind.WARP) return null
        val mapping = placementMapping(p.spaceParentId)
        val corners = listOf(
            p.localX to p.localY,
            p.localX + p.localW to p.localY,
            p.localX to p.localY + p.localH,
            p.localX + p.localW to p.localY + p.localH,
        ).map { (lx, ly) -> placementLocalToScreen(lx, ly, viewport, mapping) }
        return Rect(
            corners.minOf { it.x },
            corners.minOf { it.y },
            corners.maxOf { it.x },
            corners.maxOf { it.y },
        )
    }

    fun placementPivotScreen(viewport: CanvasViewport): Pair<Offset, Offset>? {
        val p = placement?.takeIf { it.kind == CreatePlacementKind.ROTATION } ?: return null
        val mapping = placementMapping(p.spaceParentId)
        val projection = rotationProjection(p.originX, p.originY, viewport, mapping)
        return projection.toScreen(Offset(p.originX, p.originY)) to
            projection.toScreen(Offset(p.tipX, p.tipY))
    }

    /** The Warp ghost as a transform box: upright, centred on its rectangle, with its anchor. */
    fun placementFrame(viewport: CanvasViewport): TransformFrame? = placement?.let { placementFrameOf(it, viewport) }

    private fun placementFrameOf(p: CreatePlacement, viewport: CanvasViewport): TransformFrame? {
        val r = placementScreenRectOf(p, viewport) ?: return null
        return TransformFrame(BoundingBox(r.left, r.top, r.right, r.bottom), r.center, 0f).withAnchor(p.anchor)
    }

    private fun hitPlacementHandle(pos: Offset, viewport: CanvasViewport): PlacementHandle {
        val p = placement ?: return PlacementHandle.NONE
        when (p.kind) {
            CreatePlacementKind.WARP -> {
                val frame = placementFrameOf(p, viewport) ?: return PlacementHandle.NONE
                placementBoxHandle = transformHandleAt(pos, frame, PLACEMENT_HANDLES)
                return if (placementBoxHandle == BoundingHandle.NONE) PlacementHandle.NONE else PlacementHandle.BOX
            }
            CreatePlacementKind.ROTATION -> {
                val pivots = placementPivotScreen(viewport) ?: return PlacementHandle.NONE
                val (pivot, tip) = pivots
                if ((pos - tip).getDistance() <= 10f) return PlacementHandle.TIP
                if ((pos - pivot).getDistance() <= 10f) return PlacementHandle.PIVOT
                return PlacementHandle.NONE
            }
            CreatePlacementKind.PATH -> return PlacementHandle.NONE
        }
    }

    /**
     * Drag edits parent-local state. The ghost box drags as the Transform tool's box does - its corners and edges
     * scale (Shift keeps the aspect, Alt grows from the anchor) and its anchor moves - on the screen rectangle, which
     * a Warp then inverts with corner-matched seeds (same reach-uncapped inverse as [local]); body/tip move via
     * local deltas.
     */
    private fun applyPlacementDrag(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean) {
        val start = placementDragStart ?: return
        val snap = placementDragSnapshot ?: return
        val p = placement ?: return
        val mapping = placementMapping(snap.spaceParentId)
        if (placementHandle == PlacementHandle.BOX && placementBoxHandle != BoundingHandle.BODY) {
            val frame = placementFrameOf(snap, viewport) ?: return
            if (placementBoxHandle == BoundingHandle.ANCHOR) {
                placement = p.copy(anchor = frame.anchorDraggedTo(pos))
                return
            }
            val box = TransformDrag(placementBoxHandle, frame.bounds, frame.pivot, 0f, start, frame.anchor)
                .apply(pos, null, shift, alt).bounds
            when (p.kind) {
                CreatePlacementKind.WARP -> {
                    val local = screenAabbToLocalBounds(Rect(box.minX, box.minY, box.maxX, box.maxY), viewport, snap, mapping)
                    placement = p.copy(localX = local[0], localY = local[1], localW = local[2], localH = local[3])
                }
                else -> {}
            }
            return
        }
        when (p.kind) {
            CreatePlacementKind.WARP -> {
                val seed = (snap.localX + snap.localW / 2f) to (snap.localY + snap.localH / 2f)
                val a = placementScreenToLocal(start, viewport, mapping, seed)
                val b = placementScreenToLocal(pos, viewport, mapping, seed)
                placement = p.copy(
                    localX = snap.localX + (b.first - a.first),
                    localY = snap.localY + (b.second - a.second),
                )
            }
            CreatePlacementKind.ROTATION -> {
                when (placementHandle) {
                    PlacementHandle.PIVOT -> {
                        val seed = snap.originX to snap.originY
                        val a = placementScreenToLocal(start, viewport, mapping, seed)
                        val b = placementScreenToLocal(pos, viewport, mapping, seed)
                        val rdx = b.first - a.first
                        val rdy = b.second - a.second
                        placement = p.copy(
                            originX = snap.originX + rdx, originY = snap.originY + rdy,
                            tipX = snap.tipX + rdx, tipY = snap.tipY + rdy,
                        )
                    }
                    PlacementHandle.TIP -> {
                        val projection = rotationProjection(snap.originX, snap.originY, viewport, mapping)
                        val tip = if (shift) {
                            val screenOrigin = projection.toScreen(Offset(snap.originX, snap.originY))
                            val screenTip = projection.toScreen(Offset(snap.tipX, snap.tipY))
                            val screenLen = (screenTip - screenOrigin).getDistance().coerceAtLeast(1e-4f)
                            val tipScreen = CanvasGestureGeometry.direction(screenOrigin, pos, screenLen, snap = true)
                            projection.toLocal(tipScreen)
                        } else {
                            projection.toLocal(pos)
                        }
                        placement = p.copy(tipX = tip.x, tipY = tip.y)
                    }
                    else -> {}
                }
            }
            CreatePlacementKind.PATH -> {}
        }
    }

    /** Invert a screen AABB into parent-local bounds, seeding each corner from the nearest snap corner. */
    private fun screenAabbToLocalBounds(
        rect: Rect,
        viewport: CanvasViewport,
        snap: CreatePlacement,
        mapping: DrawableSpaceMapping,
    ): FloatArray {
        val localCorners = listOf(
            snap.localX to snap.localY,
            snap.localX + snap.localW to snap.localY,
            snap.localX to snap.localY + snap.localH,
            snap.localX + snap.localW to snap.localY + snap.localH,
        )
        val projected = localCorners.map { (lx, ly) ->
            placementLocalToScreen(lx, ly, viewport, mapping) to (lx to ly)
        }
        val screenCorners = listOf(
            Offset(rect.left, rect.top),
            Offset(rect.right, rect.top),
            Offset(rect.left, rect.bottom),
            Offset(rect.right, rect.bottom),
        )
        val locals = screenCorners.map { sc ->
            val seed = projected.minBy { (proj, _) -> (proj - sc).getDistance() }.second
            placementScreenToLocal(sc, viewport, mapping, seed)
        }
        val xs = locals.map { it.first }
        val ys = locals.map { it.second }
        val x = xs.min()
        val y = ys.min()
        return floatArrayOf(
            x,
            y,
            (xs.max() - x).coerceAtLeast(1e-6f),
            (ys.max() - y).coerceAtLeast(1e-6f),
        )
    }

    /** Exit paint into Rig mode so a creation tool can be armed without losing uncommitted strokes. */
    private fun leavePaintForCreation() {
        deferredMode = null
        cancel()
        finishPaintSession()
        hierarchyMode = EditHierarchyMode.DEFORM
        selection = emptyMap()
        clearHover()
    }

    /** Wait in Rig mode for a mesh pick, then re-arm [tool]. */
    private fun deferCreation(tool: CanvasTool) {
        val request = DeferredMode(EditHierarchyMode.DEFORM, tool)
        if (!isRigMode) {
            deferredMode = null
            cancel()
            hierarchyMode = EditHierarchyMode.DEFORM
            selection = emptyMap()
            clearHover()
        } else {
            cancel()
        }
        this.tool = CanvasTool.SELECT
        deferredMode = request
    }

    /**
     * A mode nothing is selected for is asked for, not entered: the request is remembered and the canvas
     * stays in Rig mode, which is the mode that can answer the prompt it raises.
     */
    @JvmName("changeHierarchyMode")
    fun setHierarchyMode(next: EditHierarchyMode) {
        if (busy) return
        val normalized = if (next == EditHierarchyMode.SELECT) EditHierarchyMode.DEFORM else next
        if (normalized != EditHierarchyMode.DEFORM) {
            exitElementFocus()
            lastWorkMode = normalized
            endTemporaryWarp()
        }
        if (normalized != EditHierarchyMode.SKELETON) skeletonEntrySerial++
        endTemporarySelection()
        if (normalized == EditHierarchyMode.SKELETON) {
            if (hierarchyMode == EditHierarchyMode.SKELETON) return
            if (placement != null) cancelPlacement()
            // Without an armature the mode waits on the canvas's create button rather than proposing one.
            enterSkeletonMode(if (committedSkeleton?.enabled == true) CanvasTool.SKELETON_POSE else CanvasTool.SKELETON_EDIT)
            return
        }
        if (!hasPartFor(normalized)) { deferMode(normalized, null); return }
        enterMode(normalized)
    }

    private data class TemporarySelection(
        val mode: EditHierarchyMode,
        val tool: CanvasTool,
        val selection: Map<String, Set<Int>>,
        val objects: Set<String>,
        val layerId: String?,
        val deformerId: String?,
        val skeleton: Boolean,
        val deferred: DeferredMode?,
    )

    private var temporarySelection: TemporarySelection? = null
    internal val temporarilySelecting get() = temporarySelection != null

    /** Suspend the mode without ending paint or skeleton drafts. Key repeat must not overwrite it. */
    internal fun beginTemporarySelection(): Boolean {
        if (temporarilySelecting) return true
        if (busy || inGesture || adjustingBrush || drawingPath || placement != null || state.previewModel == null) return false
        temporarySelection = TemporarySelection(hierarchyMode, tool, selection, objects,
            state.selectedLayerId, state.selectedDeformerId, skeletonSelected, deferredMode)
        deferredMode = null
        hierarchyMode = EditHierarchyMode.DEFORM
        tool = CanvasTool.SELECT
        selection = emptyMap()
        clearHover()
        return true
    }

    /** Keep the new object pick, restoring the old mode and tool whenever the new target supports them. */
    internal fun endTemporarySelection() {
        val previous = temporarySelection ?: return
        temporarySelection = null
        if (inGesture) cancel()
        val sameTarget = objects == previous.objects && state.selectedLayerId == previous.layerId &&
            state.selectedDeformerId == previous.deformerId && skeletonSelected == previous.skeleton
        hierarchyMode = previous.mode
        tool = previous.tool
        selection = if (sameTarget) previous.selection else emptyMap()
        deferredMode = previous.deferred
        if (previous.mode == EditHierarchyMode.SKELETON && !skeletonSelected) {
            if (takeSkeleton(allowEmpty = true)) switchSkeletonTool(previous.tool)
            else hierarchyMode = EditHierarchyMode.DEFORM
        }
        if (previous.deferred != null) {
            resolveDeferredMode()
        } else if (!hasPartFor(previous.mode)) {
            deferMode(previous.mode, previous.tool)
        } else if (previous.mode == EditHierarchyMode.PAINT) {
            startPaintSession(forceReload = false)
        }
        clearHover()
    }

    internal fun toggleQuickPreview() {
        if (busy || inGesture || adjustingBrush || drawingPath || placement != null) return
        endTemporarySelection()
        val current = viewModel.uiState.value.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return
        showCanvasMode(if (current.mode == CanvasMode.PREVIEW) CanvasMode.EDIT else CanvasMode.PREVIEW)
        viewModel.requestCanvasFocus(canvasId)
    }

    /** Switches this canvas between editing and preview, as the canvas mode menu's Preview row does. */
    fun showCanvasMode(mode: CanvasMode) {
        if (busy) return
        viewModel.setCanvasMode(canvasId, mode)
    }

    /** The left toolbar's tools for the current mode. */
    fun palette(): List<CanvasTool> = toolbarGroups(hierarchyMode).flatten()

    /**
     * Re-fits the mode to a target that changed kind — the skeleton picked, or dropped for a layer. The
     * mode stays if it still has something to act on, and falls back to Object mode otherwise.
     */
    private fun settleModeOnTarget() {
        if (busy) return
        // Skeleton mode is the skeleton as the target; once something else is picked, it has nothing left to do.
        if (hierarchyMode == EditHierarchyMode.SKELETON && !skeletonSelected) { enterMode(EditHierarchyMode.DEFORM); return }
        if (!hasPartFor(hierarchyMode)) { enterMode(EditHierarchyMode.DEFORM); return }
        if (tool !in palette()) {
            cancel()
            tool = palette().first()
        }
    }

    /**
     * Whether [mode] has the part it works on.
     *
     * Unified Rig mode (DEFORM / legacy SELECT) works with or without a selection — it never bounces to a deferred
     * mode. Other specialized modes wait for a compatible part.
     */
    private fun hasPartFor(mode: EditHierarchyMode): Boolean = when {
        mode == EditHierarchyMode.SELECT || mode == EditHierarchyMode.DEFORM -> true
        // Skeleton mode brings its own target, offering to create an armature when there is none.
        mode == EditHierarchyMode.SKELETON -> state.previewModel != null
        // With the skeleton picked there is no drawable for the other modes to work on.
        skeletonSelected -> false
        // No rig, no part: the canvas that would pick one is not there either, and there is no model for
        // [target] to read. The request waits, which is what it does anyway.
        state.previewModel == null -> false
        // Paint repaints one layer's pixels. A deformer is a target these modes can edit but not paint, and
        // entering paint mode on one would leave the session and the tools alike with nothing to draw on.
        mode == EditHierarchyMode.PAINT -> target(deformerId = null)?.kind == "mesh"
        // Vertex groups live on meshes; capsule obstacles can also be edited whenever a simulation exists.
        mode == EditHierarchyMode.SIMULATE -> target()?.kind == "mesh" || io.github.psd2live.core.sim.SimulationCatalog.entries(state.rigEdits).isNotEmpty()
        else -> target() != null
    }

    /**
     * The mode a tool belongs to when the current palette does not offer it.
     * Creation tools are handled separately and never force Edit.
     */
    internal fun modeForTool(tool: CanvasTool): EditHierarchyMode = when {
        tool == CanvasTool.TRANSFORM || tool == CanvasTool.INTERIOR || tool == CanvasTool.FEATURE -> EditHierarchyMode.DEFORM
        tool in SKELETON_TOOLS -> EditHierarchyMode.SKELETON
        tool in PAINT_TOOLS -> EditHierarchyMode.PAINT
        tool in WEIGHT_TOOLS || tool == CanvasTool.SIM_OBSTACLE || tool == CanvasTool.SIM_COLLISION_PAINT || tool == CanvasTool.SIM_TEXTURE_DIRECTION -> EditHierarchyMode.SIMULATE
        tool == CanvasTool.SUBDIVIDE || tool == CanvasTool.MESH_POINT || tool == CanvasTool.MESH_DELETE || tool == CanvasTool.MESH_KNIFE || tool == CanvasTool.ARTMESH_SPLIT -> EditHierarchyMode.EDIT
        else -> EditHierarchyMode.DEFORM
    }

    /**
     * Remembers [next] for the first part the user selects, and puts Rig mode in force to make that
     * selection: Rig mode is the one that picks, so the request waits in the mode that answers it.
     */
    private fun deferMode(next: EditHierarchyMode, tool: CanvasTool?) {
        val request = DeferredMode(next, tool)
        enterMode(EditHierarchyMode.DEFORM)
        deferredMode = request
    }

    /**
     * Enters the mode a request was waiting for, now that its part is selected.
     */
    fun resolveDeferredMode() {
        val request = deferredMode ?: return
        if (busy) return
        if (request.tool in CREATION_TOOLS) {
            if (request.tool == CanvasTool.GLUE) {
                deferredMode = null
                activateCreationTool(request.tool)
                return
            }
            if (request.tool == CanvasTool.CREATE_WARP && warpAddTo == WarpAddTo.CHILD_OF_SELECTED_DEFORMER) {
                if (state.selectedDeformerId == null) return
                deferredMode = null
                activateCreationTool(request.tool)
                return
            }
            if (target()?.kind != "mesh") return
            deferredMode = null
            activateCreationTool(request.tool!!)
            return
        }
        if (!hasPartFor(request.mode)) return
        enterMode(request.mode)
        request.tool?.let { activateTool(it) }
    }

    /**
     * Puts [next] in force. Creation tools are disarmed when the mode changes — they belong to the
     * create session, not to a hierarchy mode.
     */
    private fun enterMode(next: EditHierarchyMode) {
        if (busy) return
        val normalized = if (next == EditHierarchyMode.SELECT) EditHierarchyMode.DEFORM else next
        deferredMode = null
        createSessionReturnMode = null
        cancel()
        val prev = hierarchyMode
        // Leaving Skeleton mode keeps an open edit, and gives the skeleton up as the target unless the mode
        // gone to is Rig mode, which can hold it - when there is one. Entering it takes the skeleton.
        if (normalized != EditHierarchyMode.SKELETON) {
            commitSkeletonDraft()
            if (skeletonSelected && (normalized != EditHierarchyMode.DEFORM || committedSkeleton == null)) skeletonSelected = false
        } else if (!takeSkeleton(allowEmpty = true)) {
            return
        }
        hierarchyMode = normalized
        // Edit and Rig (DEFORM) modes both support multi-mesh selections; other modes keep the primary's slice alone.
        if (normalized != EditHierarchyMode.EDIT && normalized != EditHierarchyMode.DEFORM) {
            selection = target()?.id?.let { id -> selection.filterKeys { it == id } }.orEmpty()
        }
        if (prev == EditHierarchyMode.PAINT && normalized != EditHierarchyMode.PAINT) {
            finishPaintSession()
        }
        if (normalized == EditHierarchyMode.PAINT) {
            startPaintSession(forceReload = true)
        } else if (normalized == EditHierarchyMode.DEFORM) {
            if (2 in editLevels) ensureBezierState()
        }
        if (tool !in palette()) {
            tool = if (normalized == EditHierarchyMode.SKELETON && committedSkeleton?.enabled != true) CanvasTool.SKELETON_EDIT else palette().first()
        }
        if (normalized == EditHierarchyMode.SKELETON && tool == CanvasTool.SKELETON_EDIT && skeletonDraft == null) openSkeletonDraft()
        clearHover()
    }

    /**
     * Whether the deform levels apply to the target in hand: only a warp has a lattice of its own for each, its grid
     * points at level 1 and its Bezier handles over them at level 2, either alone or both together; everything else
     * deforms alike at any.
     */
    fun deformLevelsShown(): Boolean = hierarchyMode == EditHierarchyMode.DEFORM && target()?.kind == "warp"

    /** Switches to [level] alone, as the number keys do. */
    fun setEditLevel(level: Int) = switchEditLevels(setOf(level))

    /** Switches [level] on or off beside the other, as its button does; the last one on stays on. */
    fun toggleEditLevel(level: Int) = switchEditLevels(if (level in editLevels) editLevels - level else editLevels + level)

    private fun switchEditLevels(levels: Set<Int>) {
        if (levels.isEmpty()) return
        editLevels = levels
        // The lattice's points take no edits without the vertex level, so a selection of them would only be moved by
        // the transform box unseen.
        if (1 !in levels && target()?.kind == "warp") selection = emptyMap()
        if (2 in levels && hierarchyMode == EditHierarchyMode.DEFORM) {
            ensureBezierState()
        }
        clearHover()
    }

    val warpBezierDivisions: Map<String, Pair<Int, Int>> get() = SceneBezierEdits.divisionsMap(model)
    private var bezierTargetId: String? = null
    private var bezierSourcePoints: FloatArray? = null
    private var bezierResidual = FloatArray(0)

    private fun bezierRequest(t: CanvasTarget) = buildJsonObject {
        put("target", "warp:${t.id}")
        put("coordinate", buildJsonObject { coordinate(t).forEach { (id, value) -> put(id, value) } })
        put("pose", buildJsonObject { pose.forEach { (id, value) -> put(id, value) } })
    }

    fun setBezierDivisionsLive(token: String, rows: Int, columns: Int) {
        val t = target()?.takeIf { it.kind == "warp" } ?: return
        viewModel.applyWarpControlField(token, "warp_bezier_divisions", JsonObject(bezierRequest(t) + buildJsonObject {
            put("rows", rows); put("columns", columns)
        }))
    }

    fun ensureBezierState() {
        val t = target()
        if (t != null && t.kind == "warp") {
            val warp = model.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id }
            if (warp != null) {
                val rows = warp.rows
                val cols = warp.columns
                val (bRows, bCols) = warpBezierDivisions[t.id] ?: (2 to 2)
                val cur = bezierState
                if (cur == null || bezierTargetId != t.id || cur.bezierRows != bRows || cur.bezierCols != bCols ||
                    (!dragging && !busy && bezierSourcePoints?.contentEquals(t.geometry.points) != true)) {
                    val targetChanged = bezierTargetId != t.id
                    val controls = SceneBezierEdits.read(model, t.id, coordinate(t), pose)
                    bezierState = controls.state
                    bezierResidual = controls.residual
                    bezierTargetId = t.id
                    bezierSourcePoints = t.geometry.points.copyOf()
                    if (targetChanged || selectedBezierAnchor !in controls.state.anchors) {
                        selectedBezierAnchor = null
                    }
                    if (targetChanged || stickyBezierHoverAnchorBacking !in controls.state.anchors) {
                        stickyBezierHoverAnchorBacking = null
                    }
                }
            }
        } else {
            bezierState = null
            selectedBezierAnchor = null
            stickyBezierHoverAnchorBacking = null
        }
    }

	/** Refit Level-2 Bezier anchors and handles from the current warp lattice and persist the sampled result. */
	fun resetBezierControlPoints() {
		val t = target() ?: return
		if (t.kind != "warp" || !editable || busy) return
		val warp = model.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id } ?: return
		clearHover()
		commit(SceneBezierEdits.prepare(model, "reset", bezierRequest(t)))
	}

    fun clearHover() {
        hasPendingHoverState = false
        pendingHoverViewport = null
        batchLiveNotifications {
            cursor = null
            interiorTool.clearHover()
            featureTool.clearHover()
            simObstacleTool.clearHover()
            simCollisionPaintTool.clearHover()
            simTextureDirectionTool.clearHover()
            altHeld = false
            hoveredVertex = null; hoveredMeshVertex = null
            hoveredPathPoint = null
            hoveredHandle = BoundingHandle.NONE
            hoveredCageHandle = CageHandle.None
            stickyCageAnchorBacking = null
            meshDeleteHoveredVertex = null; meshDeleteHoveredEdge = null; meshDeleteHoveredEdgeRole = null
            meshAddHoveredEdge = null; meshAddPreviewBlocked = false
            placementHover = BoundingHandle.NONE
            hoveredBezierAnchor = null
            hoveredBezierHandle = null
            stickyBezierHoverAnchor = null
            poseHover = null
            isHoveringObject = false
            // The hierarchy panel publishes the same pair from its own hover, so only retract a highlight
            // this editor actually put up — a tool switch must not blink out the panel's.
            if (hoveredPickBacking != null) setHoveredItem(null, null)
            hoveredPick = null
            shrinks = inflateInvert
        }
    }

    /**
     * What a live box drag is doing, for the readout beside the pointer: how far it has turned, how much it has
     * scaled each side by, or how far it has moved in canvas pixels. Null outside a box drag that has moved.
     */
    fun transformReadout(viewport: CanvasViewport): String? {
        if (cageDragging && moved) return cageReadout
        if (!boxDrag || !moved || (tool != CanvasTool.TRANSFORM && tool != CanvasTool.SELECT)) return null
        val b0 = initialBounds ?: return null
        val b = currentDragBounds ?: return null
        return when {
            activeHandle == BoundingHandle.ROTATE -> {
                val turned = ((frameAngle - frameAngleAtPress) % 360f + 540f) % 360f - 180f
                String.format(java.util.Locale.ROOT, "%+.1f°", turned)
            }
            activeHandle.scales -> {
                fun percent(now: Float, was: Float) = if (was <= 1e-3f) 100f else now / was * 100f
                String.format(java.util.Locale.ROOT, "%.0f%% × %.0f%%", percent(b.width, b0.width), percent(b.height, b0.height))
            }
            activeHandle == BoundingHandle.BODY -> {
                // The box travels in the frame; turned back out of it, that is the screen move the points made.
                val travel = Offset(b.minX - b0.minX, b.minY - b0.minY).rotateVector(frameAngleAtPress) / viewport.scale.toFloat()
                String.format(java.util.Locale.ROOT, "Δ %.1f, %.1f", travel.x, travel.y)
            }
            else -> null
        }
    }

    /**
     * The frame the transform box lives in: the box itself, in frame coordinates, and the screen pivot
     * the frame turns about.
     *
     * Everything downstream works in these coordinates, so an oriented box needs no special case — it is
     * always an axis-aligned rectangle in a frame that happens to be turned.
     *
     * Not gated on `dragging`: a transform drag keeps its own box past the mouse-up, until the commit it
     * produced resolves. See endTransformBox.
     */
    fun transformFrame(viewport: CanvasViewport): TransformFrame? {
        if (tool != CanvasTool.SELECT && tool != CanvasTool.TRANSFORM) return null
        if (hierarchyMode !in setOf(EditHierarchyMode.DEFORM, EditHierarchyMode.SELECT, EditHierarchyMode.EDIT)) return null
        val bounds = currentDragBounds
        if (bounds != null) return TransformFrame(bounds, framePivotAtPress, frameAngle).withAnchor(anchorUvAtPress)
        return selectionFrame(viewport)?.withAnchor(currentAnchor())
    }

    /**
     * The frame the selected points (or whole selected objects in Rig mode) make, in the tool's own frame orientation.
     *
     * The frame hugs exactly the selected vertices rather than the whole mesh they belong to, which is
     * what lets a box around three points of a cheek read as those three points.
     */
    private fun selectionFrame(viewport: CanvasViewport): TransformFrame? {
        if (objectMode) {
            val targets = transformTargets(model)
            if (targets.isEmpty() || (targets.size == 1 && targets[0].kind == "rotation")) return null
            val points = targets.flatMap { screen(it.geometry.points, it, viewport) }
            return frameOf(points, points.indices.toSet(), frameAngle)
        }
        if (editsMeshes()) {
            // One box around the selected points of every edited mesh. A glued point is one point, so
            // it counts once: a lone glued point has no box, exactly like a lone vertex, instead of a
            // hair-thin box whose scale handles sit on the point and tear its two sides apart.
            val welds = weldGroups()
            val seen = HashSet<MeshVertex>()
            val points = editScreens(viewport).flatMap { (t, screen) ->
                selection[t.id].orEmpty().mapNotNull { index ->
                    screen.getOrNull(index)?.takeIf { seen.add(welds.members(MeshVertex(t.id, index)).first()) }
                }
            }
            return frameOf(points, points.indices.toSet(), frameAngle)
        }
        val t = target() ?: return null
        if (t.kind !in POINT_BOX_KINDS) return null
        if (vertices.isEmpty()) return null
        return frameOf(screen(t.geometry.points, t, viewport), vertices, frameAngle)
    }

    /**
     * The points a transform gesture on [t] moves: the vertex selection for a mesh or a warp lattice,
     * and for a rotation deformer — whose two axis points are the whole deformer — everything.
     *
     * Deliberately *not* "empty selection means everything": an empty selection means nothing to move,
     * not the whole mesh. That fallback would move artwork nobody asked to move.
     */
    private fun gestureIndices(t: CanvasTarget): Set<Int> =
        if (objectMode || t.kind == "rotation") (0 until t.count).toSet()
        else selection[t.id].orEmpty().filter { it in 0 until t.count }.toSet()

    private var cachedGeometrySource: PuppetModel? = null
    private var cachedGeometryPose = emptyMap<ParameterId, Float>()
    private var cachedGeometry: RigDeformedGeometry? = null

    /** Bounds of [cachedGeometry]'s drawables; the hover asks for them on every pointer move. */
    private var cachedBoundsGeometry: RigDeformedGeometry? = null
    private var cachedBounds = emptyMap<String, Bounds>()

    private var cachedCornersPoints: Map<String, FloatArray>? = null
    private var cachedCornersViewport: CanvasViewport? = null
    private var cachedCorners = emptyMap<String, java.awt.geom.Area>()

    private var cachedPickableCornersPoints: Map<String, FloatArray>? = null
    private var cachedPickableCornersViewport: CanvasViewport? = null
    private var cachedPickableCorners = emptyMap<String, java.awt.geom.Area>()

    private var warpOutlineSource: PuppetModel? = null
    private var warpOutlinePose = emptyMap<ParameterId, Float>()
    private var warpOutlineIds = emptySet<String>()
    private var warpOutlinePoints = emptyMap<String, FloatArray>()

    /** The rig the canvas is drawing right now: the gesture's preview when one is live, else the rig. */
    private val drawnPreview: RigPreviewModel?
        get() = state.previewModel?.let { source -> displayPuppet?.let { source.copy(rig = source.rig.copy(puppet = it)) } ?: source }

    /**
     * The pose, evaluated once per (rig, pose) rather than once per caller.
     *
     * Hit-testing wants the same deformation more than once on a single pointer move, and a full CPU
     * evaluation is far too much to run per caller. Keyed on the puppet the canvas is actually drawing,
     * so a gesture's preview is what gets measured, exactly as the painter measures it.
     */
    internal fun evaluatedGeometry(): RigDeformedGeometry? {
        val drawn = drawnPreview ?: return null
        val pose = viewModel.canvasPose(state)
        if (cachedGeometrySource !== drawn.rig.puppet || cachedGeometryPose != pose) {
            cachedGeometrySource = drawn.rig.puppet
            cachedGeometryPose = pose
            cachedGeometry = RigCanvasSupport.evaluate(drawn, pose, transient = displayPuppet != null)
        }
        return cachedGeometry
    }

    /** Layers under [pos], in the order a Ctrl-click cycles them. Empty when nothing is pickable. */
    internal fun layerCandidates(pos: Offset, viewport: CanvasViewport): List<String> {
        val source = state.previewModel ?: return emptyList()
        val geometry = evaluatedGeometry() ?: return emptyList()
        if (cachedBoundsGeometry !== geometry) {
            cachedBounds = RigCanvasSupport.boundsByDrawable(geometry)
            cachedBoundsGeometry = geometry
        }
        val visibleIds = if (state.pinnedAwayReferenceIds.isEmpty()) {
            state.effectiveVisibleLayerIds
        } else {
            state.effectiveVisibleLayerIds - state.pinnedAwayReferenceIds
        }
        return RigCanvasSupport.hitLayers(
            source,
            cachedBounds,
            viewport.canvasX(pos.x.toInt()),
            viewport.canvasY(pos.y.toInt()),
            // Reference layers pinned to another keyform are not on the canvas to pick.
            visibleIds,
            geometry,
            state.drawOrderOverrides
        ).filter { target(source.rig.puppet, it, null) != null }
    }

    /**
     * The corner mark of each warp the canvas is drawing a guide for, by deformer id, in screen space,
     * in the order they are painted.
     *
     * Read by the pick. The painting does not come through here — [RigInformationOverlay] draws the mark
     * inside the very loop that draws the lattice, off the very points it draws it with, which is what
     * makes the mark part of the deformer instead of a layer sitting on top of it. This is the same
     * geometry, asked for by the same rule and fetched from the same probe, so the two cannot disagree
     * about where a mark is or whether there is one.
     */
    fun deformerCorners(viewport: CanvasViewport): Map<String, java.awt.geom.Area> {
        val source = drawnPreview?.rig?.puppet ?: return emptyMap()
        val ids = activeWarpIds()
        if (ids.isEmpty()) return emptyMap()
        // The marks are constructive Areas, rebuilt only when the lattices or the camera move, not per hover.
        val points = warpOutlinePoints(source, ids)
        if (cachedCornersPoints !== points || cachedCornersViewport != viewport) {
            cachedCorners = RigCanvasSupport.deformerCorners(RigCanvasSupport.deformerOutlines(source, points), viewport)
            cachedCornersPoints = points
            cachedCornersViewport = viewport
        }
        return cachedCorners
    }

    /**
     * The warps the canvas is drawing guides for right now.
     *
     * This rule used to live in the viewport, which was enough while the viewport was the only thing
     * that cared. The corner marks care too, and a mark that outlives the deformer it belongs to is
     * exactly what a second copy of this rule produces — so it lives here, where the painter and the
     * pick both ask it and cannot get different answers.
     *
     * A selected mesh shows none of them, a selected deformer shows itself and everything under it,
     * and with nothing selected the whole rig shows unless the tab asked for the selection only. The
     * channel as a whole stays off unless the tab wants it or a warp is involved, so an untouched rig
     * in a tab without the option stays as clean as it was.
     */
    fun activeWarpIds(canvasState: PSD2LiveState = state): Set<String> {
        if (skeletonSelected) return emptySet()
        val preview = drawnPreview ?: return emptySet()
        val ids = visibleCanvasGuideIds(preview, canvasState, warp = true)
        // Deform and Edit draw the warp in hand on the overlay, as editable points; the guide's copy of it would
        // lie under those in other colours and sizes.
        val held = target()?.takeIf { it.kind == "warp" && (hierarchyMode == EditHierarchyMode.DEFORM || hierarchyMode == EditHierarchyMode.EDIT) }
        return if (held != null) ids - held.id else ids
    }

    /**
     * The rotations the canvas is drawing global guides for right now.
     * [TabViewOptions.showRotation] owns the channel — hierarchy mode only seeds presets, never forces.
     */
    fun activeRotationIds(canvasState: PSD2LiveState = state): Set<String> {
        if (skeletonSelected) return emptySet()
        val preview = drawnPreview ?: return emptySet()
        return visibleCanvasGuideIds(preview, canvasState, warp = false)
    }

    /**
     * Each shown warp's lattice in canvas space, fetched through the same probe the lattice channel
     * draws from — so a mark is placed off the very geometry the deformer is drawn with, rather than off
     * a second opinion about it.
     *
     * Cached against the pose and the shown set, because the probe evaluates a deformation per warp and
     * the pointer asks on every move.
     */
    private fun warpOutlinePoints(source: PuppetModel, ids: Set<String>): Map<String, FloatArray> {
        val shownPose = viewModel.canvasPose(state)
        if (warpOutlineSource !== source || warpOutlinePose != shownPose || warpOutlineIds != ids) {
            warpOutlineSource = source
            warpOutlinePose = shownPose
            warpOutlineIds = ids
            warpOutlinePoints = RigInformationOverlay.warpPoints(source, shownPose, ids)
        }
        return warpOutlinePoints
    }

    /**
     * The deformer whose corner mark is under [pos], or null when the pointer is between them.
     *
     * No ordering to it: each mark is only the band of it that is not covered by a smaller one, so the
     * bands do not overlap and whichever contains the pointer is the one the artist is pointing at —
     * which is the same thing as the one they can see.
     */
    private fun badgeAt(pos: Offset, viewport: CanvasViewport): String? =
        deformerCorners(viewport).entries.firstOrNull { it.value.contains(pos.x.toDouble(), pos.y.toDouble()) }?.key

    private var cachedPickableWarpsSource: PuppetModel? = null
    private var cachedPickableWarpsVisibility: Map<String, Boolean>? = null
    private var cachedPickableWarps: Set<String> = emptySet()
    private var cachedPickableRotationsSource: PuppetModel? = null
    private var cachedPickableRotationsVisibility: Map<String, Boolean>? = null
    private var cachedPickableRotations: Set<String> = emptySet()
    private var cachedHitNeedlesSource: PuppetModel? = null
    private var cachedHitNeedlesPose: Map<ParameterId, Float>? = null
    private var cachedHitNeedlesViewport: CanvasViewport? = null
    private var cachedHitNeedlesIds: Set<String> = emptySet()
    private var cachedHitNeedles: List<RigInformationOverlay.RotationNeedle> = emptyList()

    /**
     * Visible warp deformers that can be directly picked on canvas when `showWarp` is ON,
     * including when nothing is currently selected.
     */
    private fun pickableVisibleWarpIds(): Set<String> {
        if (skeletonSelected || !state.showWarp) return emptySet()
        val active = activeWarpIds()
        if (active.isNotEmpty()) return active
        if (state.selectedLayerId == null && state.selectedDeformerId == null && objects.isEmpty()) {
            val source = drawnPreview?.rig?.puppet ?: return emptySet()
            val vis = state.deformerVisibility
            if (cachedPickableWarpsSource === source && cachedPickableWarpsVisibility === vis) {
                return cachedPickableWarps
            }
            val result = source.deformers
                .filterIsInstance<Deformer.Warp>()
                .map { it.id.raw }
                .filterTo(LinkedHashSet()) { state.isDeformerVisible(it) && target(source, null, it) != null }
            cachedPickableWarpsSource = source
            cachedPickableWarpsVisibility = vis
            cachedPickableWarps = result
            return result
        }
        return emptySet()
    }

    /**
     * Visible rotation deformers that can be directly picked on canvas when `showRotation` is ON,
     * including when nothing is currently selected.
     */
    private fun pickableVisibleRotationIds(): Set<String> {
        if (skeletonSelected || !state.showRotation) return emptySet()
        val active = activeRotationIds()
        if (active.isNotEmpty()) return active
        if (state.selectedLayerId == null && state.selectedDeformerId == null && objects.isEmpty()) {
            val source = drawnPreview?.rig?.puppet ?: return emptySet()
            val vis = state.deformerVisibility
            if (cachedPickableRotationsSource === source && cachedPickableRotationsVisibility === vis) {
                return cachedPickableRotations
            }
            val result = source.deformers
                .filterIsInstance<Deformer.Rotation>()
                .map { it.id.raw }
                .filterTo(LinkedHashSet()) { state.isDeformerVisible(it) && target(source, null, it) != null }
            cachedPickableRotationsSource = source
            cachedPickableRotationsVisibility = vis
            cachedPickableRotations = result
            return result
        }
        return emptySet()
    }

    /**
     * Direct hit-test against visible deformer badges, rotation pivots/arms, and warp outlines.
     * Works even when nothing is currently selected as long as deformer guides are visible.
     */
    internal fun deformerHitAt(pos: Offset, viewport: CanvasViewport): String? {
        badgeAt(pos, viewport)?.let { return it }
        val source = drawnPreview?.rig?.puppet ?: return null
        val warpIds = pickableVisibleWarpIds()
        if (warpIds.isNotEmpty()) {
            val points = warpOutlinePoints(source, warpIds)
            val corners = if (cachedCornersPoints === points && cachedCornersViewport == viewport) {
                cachedCorners
            } else if (cachedPickableCornersPoints === points && cachedPickableCornersViewport == viewport) {
                cachedPickableCorners
            } else {
                RigCanvasSupport.deformerCorners(RigCanvasSupport.deformerOutlines(source, points), viewport).also {
                    cachedPickableCorners = it
                    cachedPickableCornersPoints = points
                    cachedPickableCornersViewport = viewport
                }
            }
            corners.entries.firstOrNull { it.value.contains(pos.x.toDouble(), pos.y.toDouble()) }?.key?.let { return it }

            var bestWarpId: String? = null
            var bestArea = Float.MAX_VALUE
            for (warp in source.deformers.filterIsInstance<Deformer.Warp>()) {
                val id = warp.id.raw
                if (id !in warpIds) continue
                val pts = points[id] ?: continue
                val cols = warp.columns + 1
                val rows = warp.rows + 1
                if (pts.size < rows * cols * 2) continue
                fun screenPt(r: Int, c: Int): Offset {
                    val idx = (r * cols + c) * 2
                    return Offset(viewport.x(pts[idx]).toFloat(), viewport.yFromWorld(pts[idx + 1]).toFloat())
                }
                var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
                var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                var hitOutline = false
                // Check perimeter segments (top, bottom, left, right edges of the warp lattice).
                for (c in 0 until cols - 1) {
                    val t0 = screenPt(0, c); val t1 = screenPt(0, c + 1)
                    val b0 = screenPt(rows - 1, c); val b1 = screenPt(rows - 1, c + 1)
                    if (distanceToSegment(pos, t0, t1) <= 8f || distanceToSegment(pos, b0, b1) <= 8f) hitOutline = true
                }
                for (r in 0 until rows - 1) {
                    val l0 = screenPt(r, 0); val l1 = screenPt(r + 1, 0)
                    val r0 = screenPt(r, cols - 1); val r1 = screenPt(r + 1, cols - 1)
                    if (distanceToSegment(pos, l0, l1) <= 8f || distanceToSegment(pos, r0, r1) <= 8f) hitOutline = true
                }
                if (hitOutline) {
                    for (i in 0 until rows * cols) {
                        val sx = viewport.x(pts[i * 2]).toFloat()
                        val sy = viewport.yFromWorld(pts[i * 2 + 1]).toFloat()
                        if (sx < minX) minX = sx; if (sx > maxX) maxX = sx
                        if (sy < minY) minY = sy; if (sy > maxY) maxY = sy
                    }
                    val area = (maxX - minX) * (maxY - minY)
                    if (area < bestArea) {
                        bestArea = area
                        bestWarpId = id
                    }
                }
            }
            if (bestWarpId != null) return bestWarpId
        }
        val rotationIds = pickableVisibleRotationIds()
        if (rotationIds.isNotEmpty()) {
            val shownPose = viewModel.canvasPose(state)
            val needles = if (
                cachedHitNeedlesSource === source &&
                cachedHitNeedlesPose == shownPose &&
                cachedHitNeedlesViewport == viewport &&
                cachedHitNeedlesIds == rotationIds
            ) {
                cachedHitNeedles
            } else {
                RigInformationOverlay.rotationNeedles(
                    source, shownPose, viewport, rotationIds,
                    state.selectedDeformerId, null, dimUnselected = false,
                ).also {
                    cachedHitNeedlesSource = source
                    cachedHitNeedlesPose = shownPose
                    cachedHitNeedlesViewport = viewport
                    cachedHitNeedlesIds = rotationIds
                    cachedHitNeedles = it
                }
            }
            for (needle in needles) {
                val pivot = Offset(needle.pivot.x, needle.pivot.y)
                val tip = Offset(needle.tip.x, needle.tip.y)
                if ((pos - pivot).getDistance() <= 11f || distanceToSegment(pos, pivot, tip) <= 8f) {
                    return needle.rotation.id.raw
                }
            }
        }
        return null
    }

    fun updateHover(pos: Offset, viewport: CanvasViewport, ctrl: Boolean = false, shift: Boolean = false) {
        if (dragging) {
            cursor = pos
            hasPendingHoverState = false
            pendingHoverViewport = null
            return
        }
        val hasCoalescingDriver = (canvasComposited && io.github.psd2live.render.SkiaGpu.hasActiveCompositor()) || hasFallbackFrameDriver
        if (hasCoalescingDriver) {
            val movedCursor = cursorBacking != pos
            cursorBacking = pos
            pendingHoverPos = pos
            pendingHoverViewport = viewport
            pendingHoverCtrl = ctrl
            pendingHoverShift = shift
            hasPendingHoverState = true
            // Always wake the next frame so onFrameBegin() flushes pendingHoverPos (never deadlocks when
            // moving from empty space onto an object) while coalescing 240Hz/1000Hz pointer storms to 1 hit-test/frame.
            if (movedCursor && overlayTracksCursor()) notifyOverlayDraw() else requestLiveRedraw()
            return
        }
        val movedCursor = cursorBacking != pos
        cursorBacking = pos
        hasPendingHoverState = false
        pendingHoverViewport = null
        hoverEvaluatedThisFrame = true
        applyHoverNow(pos, viewport, ctrl, shift, inFrameRender = false)
        if (movedCursor && overlayTracksCursor()) notifyOverlayDraw()
    }

    private fun applyHoverNow(
        pos: Offset,
        viewport: CanvasViewport,
        ctrl: Boolean,
        shift: Boolean,
        inFrameRender: Boolean,
    ) = batchLiveNotifications(inFrameRender = inFrameRender) {
        val prevBezierAnchor = hoveredBezierAnchorBacking
        val prevBezierHandle = hoveredBezierHandleBacking
        val prevStickyBezierAnchor = stickyBezierHoverAnchorBacking
        val prevVertex = hoveredVertexBacking
        val prevMeshVertex = hoveredMeshVertexBacking
        val prevPathPoint = hoveredPathPointBacking
        val prevHandle = hoveredHandleBacking
        val prevCageHandle = hoveredCageHandleBacking
        val prevStickyCageAnchor = stickyCageAnchorBacking
        val prevPick = hoveredPickBacking
        val prevSwing = swingHoverBacking
        val prevPlacement = placementHoverBacking
        val prevInflatePinHandle = hoveredInflatePinHandleBacking
        try {
            runHoverHitTests(pos, viewport, ctrl, shift)
        } finally {
            if (hoveredBezierAnchorBacking != prevBezierAnchor ||
                hoveredBezierHandleBacking != prevBezierHandle ||
                stickyBezierHoverAnchorBacking != prevStickyBezierAnchor ||
                hoveredVertexBacking != prevVertex ||
                hoveredMeshVertexBacking != prevMeshVertex ||
                hoveredPathPointBacking != prevPathPoint ||
                hoveredHandleBacking != prevHandle ||
                hoveredCageHandleBacking != prevCageHandle ||
                stickyCageAnchorBacking != prevStickyCageAnchor ||
                hoveredPickBacking != prevPick ||
                swingHoverBacking != prevSwing ||
                placementHoverBacking != prevPlacement ||
                hoveredInflatePinHandleBacking != prevInflatePinHandle
            ) {
                notifyOverlayDraw()
            }
        }
    }

    private fun runHoverHitTests(pos: Offset, viewport: CanvasViewport, ctrl: Boolean, shift: Boolean) {
        if (knifing) {
            target()?.takeIf { it.kind == "mesh" }?.let { knifeAnchor(pos, it, viewport, shift) }
        }
        if (pointing && !dragging) {
            target()?.takeIf { it.kind == "mesh" }?.let { hoverMeshAdd(pos, it, viewport) }
        }
        if (tool == CanvasTool.MESH_DELETE && !dragging) {
            target()?.takeIf { it.kind == "mesh" }?.let { hoverMeshDelete(pos, it, viewport) }
        }
        if (tool == CanvasTool.ARTMESH_SPLIT && !dragging) {
            hoverArtMeshSplit(pos, viewport)
        }
        if (tool == CanvasTool.SUBDIVIDE && !dragging) {
            subdivideEdges = target()?.takeIf { it.kind == "mesh" }?.let { edgesWithin(pos, pos, it, viewport) }.orEmpty()
        }
        if (dragging) return
        if (posing()) {
            hoverPose(pos, viewport)
            return
        }
        if (tool == CanvasTool.INTERIOR) {
            interiorTool.hover(pos, viewport)
            return
        }
        if (tool == CanvasTool.FEATURE) {
            featureTool.hover(pos, viewport)
            return
        }
        if (tool == CanvasTool.SIM_OBSTACLE) {
            simObstacleTool.hover(pos, viewport)
            return
        }
        if (tool == CanvasTool.SIM_COLLISION_PAINT) {
            simCollisionPaintTool.hover(pos)
            return
        }
        if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) {
            simTextureDirectionTool.hover(pos)
            return
        }
        hoveredBezierAnchorBacking = null
        hoveredBezierHandleBacking = null
        val prevStickyForBezier = stickyBezierHoverAnchorBacking
        stickyBezierHoverAnchorBacking = null
        hoveredVertexBacking = null; hoveredMeshVertexBacking = null
        hoveredPathPointBacking = null
        hoveredHandleBacking = BoundingHandle.NONE
        hoveredCageHandleBacking = CageHandle.None
        val prevStickyCage = stickyCageAnchorBacking
        stickyCageAnchorBacking = null
        hoveredInflatePinHandleBacking = InflatePinHandle.NONE
        isHoveringObjectBacking = false
        hoveredPickBacking = null
        if (tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN && hasActiveInflatePin) {
            hoveredInflatePinHandle = hitTestInflatePinHandle(pos, viewport)
            return
        }
        // A swing session locks the canvas, so nothing under the cursor is advertised as pickable.
        val swing = viewModel.swingSession
        if (swing != null) {
            setHoveredItem(null, null)
            swingHover = swingHandle ?: if (swing.busy) null else hitSwingHandle(pos, viewport)
            return
        }
        swingHover = null

        // A Warp or Layer ghost owns the canvas while it is placed, as its press does.
        placementHover = BoundingHandle.NONE
        placement?.takeIf { it.kind == CreatePlacementKind.WARP }?.let { p ->
            placementHover = placementFrameOf(p, viewport)?.let { transformHandleAt(pos, it, PLACEMENT_HANDLES) } ?: BoundingHandle.NONE
            return
        }

        if (tool in CREATION_TOOLS) {
            if (tool == CanvasTool.GLUE) {
                // The glue brush works on the edit set; hovering it must not advertise object picks.
            } else if (tool == CanvasTool.CREATE_DEFORM_PATH) {
                val t = target()
                if (t != null && t.kind == "mesh") {
                    hoveredPathPoint = pathControlHit(pos, t, viewport)?.second
                }
            }
            return
        }

        if (tool == CanvasTool.TRANSFORM) {
            val cage = activeTransformCage()
            if (cage != null) {
                val hit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = true)
                hoveredCageHandle = hit
                if (hit != CageHandle.None || (!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT)) return
            } else {
                val frame = transformFrame(viewport)
                hoveredHandle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                if (hoveredHandle != BoundingHandle.NONE || (!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT)) return
            }
        }

        // Unified Rig mode (DEFORM / legacy SELECT): cleanly separated into Object Focus vs Element Focus.
        // Skeleton bones never steal normal hover/clicks in Rig mode (Alt+Left-drag inline pose handles bones).
        if (isRigMode) {
            val t = target()
            if (inElementFocus) {
                // Element Focus: highlight only the hovered vertex/handle without flashing the whole object frame.
                setHoveredItem(null, null)
                if (t != null && t.kind == "warp") {
                    if (2 in editLevels) {
                        val (bestHandle, bestAnchor) = hitTestBezier(pos, t, viewport, prevStickyForBezier)
                        if (bestHandle != null) {
                            hoveredBezierHandle = bestHandle
                            stickyBezierHoverAnchor = bestHandle.first to bestHandle.second
                            return
                        }
                        if (bestAnchor != null) {
                            hoveredBezierAnchor = bestAnchor
                            stickyBezierHoverAnchor = bestAnchor
                            return
                        }
                        if (prevStickyForBezier != null && isInBezierHandleCorridor(pos, prevStickyForBezier, t, viewport)) {
                            stickyBezierHoverAnchor = prevStickyForBezier
                        }
                    }
                    if (drawsTransformBox) {
                        val frame = transformFrame(viewport)
                        val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                        if (handle != BoundingHandle.NONE && handle != BoundingHandle.BODY) {
                            hoveredHandle = handle
                            return
                        }
                    }
                    if (1 in editLevels) {
                        updatePointHover(pos, viewport, t)
                        if (hoveredVertex != null) return
                    }
                    if (drawsTransformBox) {
                        val frame = transformFrame(viewport)
                        val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                        if (handle != BoundingHandle.NONE) {
                            hoveredHandle = handle
                            return
                        }
                    }
                } else if (t != null && t.kind == "mesh") {
                    if (tool !in DEFORM_BRUSH_TOOLS && paths().isNotEmpty()) {
                        val hit = pathControlHit(pos, t, viewport, onlyActive = activePath != null)
                            ?: pathControlHit(pos, t, viewport, onlyActive = false)
                        if (hit != null) {
                            hoveredPathPoint = hit.second
                            return
                        }
                    }
                    if (drawsTransformBox) {
                        val cage = activeTransformCage()
                        if (cage != null) {
                            val hit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = false)
                            if (hit != CageHandle.None) {
                                hoveredCageHandle = hit
                                return
                            }
                        } else {
                            val frame = transformFrame(viewport)
                            val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                            if (handle != BoundingHandle.NONE && handle != BoundingHandle.BODY) {
                                hoveredHandle = handle
                                return
                            }
                        }
                    }
                    updatePointHover(pos, viewport, t)
                    if (tool !in DEFORM_BRUSH_TOOLS && (hoveredVertex != null || hoveredMeshVertex != null)) return
                    if (drawsTransformBox) {
                        val cage = activeTransformCage()
                        if (cage != null) {
                            val hit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = true)
                            if (hit != CageHandle.None) {
                                hoveredCageHandle = hit
                                return
                            }
                        } else {
                            val frame = transformFrame(viewport)
                            val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                            if (handle != BoundingHandle.NONE) {
                                hoveredHandle = handle
                                return
                            }
                        }
                    }
                    if (tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM || tool in DEFORM_BRUSH_TOOLS) {
                        hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                            hoveredPick = HierarchyPick(layerId = other)
                            isHoveringObject = true
                            if (tool !in DEFORM_BRUSH_TOOLS) setHoveredItem(other, null)
                        }
                    }
                } else if (t != null && t.kind == "rotation") {
                    updatePointHover(pos, viewport, t)
                }
                if (tool in DEFORM_BRUSH_TOOLS && hoveredPick == null && hoveredHandle == BoundingHandle.NONE) {
                    hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                        hoveredPick = HierarchyPick(layerId = other)
                        isHoveringObject = true
                    }
                }
                return
            }

            // Object Focus: TransformCage / TransformBox handles and body own hover on the selected object; outside it, preview hovered object.
            if (tool == CanvasTool.SELECT && drawsTransformBox) {
                val cage = activeTransformCage()
                if (cage != null) {
                    val hit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = true)
                    if (hit != CageHandle.None) {
                        hoveredCageHandle = hit
                        return
                    }
                } else {
                    val frame = transformFrame(viewport)
                    val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                    if (handle != BoundingHandle.NONE) {
                        hoveredHandle = handle
                        return
                    }
                }
            }
            if (t != null && t.kind == "rotation") {
                updatePointHover(pos, viewport, t)
                if (hoveredVertex != null) return
            }
            if (tool == CanvasTool.SELECT) {
                val pick = objectPick(pos, viewport, ctrl)
                hoveredPick = pick
                isHoveringObject = pick != null
                setHoveredItem(pick?.layerId, pick?.deformerId)
            } else if (tool in DEFORM_BRUSH_TOOLS) {
                if (t != null) updatePointHover(pos, viewport, t)
                hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                    hoveredPick = HierarchyPick(layerId = other)
                    isHoveringObject = true
                }
            } else if (tool in SELECTION_TOOLS) {
                val hit = layerCandidates(pos, viewport).firstOrNull()
                isHoveringObject = hit != null
                setHoveredItem(hit, null)
            } else if (t != null) {
                updatePointHover(pos, viewport, t)
            }
            return
        }

        if (hierarchyMode == EditHierarchyMode.SIMULATE && tool in WEIGHT_TOOLS) {
            hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                hoveredPick = HierarchyPick(layerId = other)
                isHoveringObject = true
            }
            return
        }
        if (hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_BRUSH_TOOLS) {
            hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                hoveredPick = HierarchyPick(layerId = other)
                isHoveringObject = true
            }
            return
        }

        val t = target() ?: return

        if (hierarchyMode == EditHierarchyMode.EDIT) {
            if (t.kind == "mesh" && tool !in DEFORM_BRUSH_TOOLS && paths().isNotEmpty()) {
                val hit = pathControlHit(pos, t, viewport, onlyActive = activePath != null)
                    ?: pathControlHit(pos, t, viewport, onlyActive = false)
                if (hit != null) {
                    hoveredPathPoint = hit.second
                    return
                }
            }
            if (drawsTransformBox) {
                val cage = activeTransformCage()
                if (cage != null) {
                    val ringHit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = false)
                    if (ringHit != CageHandle.None) {
                        hoveredCageHandle = ringHit
                        return
                    }
                }
            }
            updatePointHover(pos, viewport, t)
            if (drawsTransformBox && hoveredVertex == null && hoveredMeshVertex == null && hoveredHandle == BoundingHandle.NONE) {
                val cage = activeTransformCage()
                if (cage != null) {
                    val bodyHit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = true)
                    if (bodyHit != CageHandle.None) {
                        hoveredCageHandle = bodyHit
                        return
                    }
                }
            }
            if (t.kind == "mesh" && (
                ((tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM) &&
                    hoveredVertex == null && hoveredMeshVertex == null && hoveredHandle == BoundingHandle.NONE && hoveredCageHandle == CageHandle.None) ||
                tool in DEFORM_BRUSH_TOOLS
            )) {
                hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                    hoveredPick = HierarchyPick(layerId = other)
                    isHoveringObject = true
                    if (tool !in DEFORM_BRUSH_TOOLS) setHoveredItem(other, null)
                }
            }
        }
    }

    /**
     * Fresh hit-test for Level-2 Warp Bezier handles and anchors at [pos].
     *
     * Only tangent handles belonging to currently revealed anchors (selected, active, or within the hover
     * corridor) are hit-tested so clicks always match visible handles and never grab invisible ones.
     */
    internal fun hitTestBezier(
        pos: Offset,
        t: CanvasTarget,
        viewport: CanvasViewport,
        extraRevealedAnchor: Pair<Int, Int>? = null,
    ): Pair<Triple<Int, Int, BezierHandleDir>?, Pair<Int, Int>?> {
        ensureBezierState()
        val bState = bezierState ?: return null to null
        val revealed = buildSet {
            selectedBezierAnchor?.let(::add)
            activeBezierAnchor?.let(::add)
            activeBezierHandle?.let { add(it.first to it.second) }
            hoveredBezierAnchorBacking?.let(::add)
            hoveredBezierHandleBacking?.let { add(it.first to it.second) }
            stickyBezierHoverAnchorBacking?.let(::add)
            extraRevealedAnchor?.let(::add)
        }
        var bestHandleDist = Float.MAX_VALUE
        var bestHandle: Triple<Int, Int, BezierHandleDir>? = null
        if (revealed.isNotEmpty()) {
            bState.handles.forEach { (key, handle) ->
                if ((key.first to key.second) !in revealed) return@forEach
                val sp = screen(floatArrayOf(handle.x, handle.y), t, viewport).firstOrNull() ?: return@forEach
                val dist = (sp - pos).getDistance()
                if (dist <= 11f && dist < bestHandleDist) {
                    bestHandleDist = dist
                    bestHandle = key
                }
            }
            if (bestHandle != null) return bestHandle to null
        }

        var bestAnchorDist = Float.MAX_VALUE
        var bestAnchor: Pair<Int, Int>? = null
        bState.anchors.forEach { (key, anchor) ->
            val sp = screen(floatArrayOf(anchor.x, anchor.y), t, viewport).firstOrNull() ?: return@forEach
            val dist = (sp - pos).getDistance()
            if (dist <= 11f && dist < bestAnchorDist) {
                bestAnchorDist = dist
                bestAnchor = key
            }
        }
        return null to bestAnchor
    }

    /**
     * Keeps hover-revealed tangent handles alive while the pointer moves off [anchor] along one of its
     * handle stems toward the handle diamond, so hovering an anchor and sliding to its handle never drops it.
     */
    internal fun isInBezierHandleCorridor(
        pos: Offset,
        anchor: Pair<Int, Int>,
        t: CanvasTarget,
        viewport: CanvasViewport,
    ): Boolean {
        val bState = bezierState ?: return false
        val anchorPt = bState.anchors[anchor] ?: return false
        val ap = screen(floatArrayOf(anchorPt.x, anchorPt.y), t, viewport).firstOrNull() ?: return false
        if ((pos - ap).getDistance() <= 24f) return true
        for ((key, handle) in bState.handles) {
            if (key.first != anchor.first || key.second != anchor.second) continue
            val hp = screen(floatArrayOf(handle.x, handle.y), t, viewport).firstOrNull() ?: continue
            if (pointToSegmentDistance(pos, ap, hp) <= 24f) return true
        }
        return false
    }

    private fun pointToSegmentDistance(p: Offset, a: Offset, b: Offset): Float {
        val ab = b - a
        val lenSq = ab.x * ab.x + ab.y * ab.y
        if (lenSq <= 1e-6f) return (p - a).getDistance()
        val u = (((p.x - a.x) * ab.x + (p.y - a.y) * ab.y) / lenSq).coerceIn(0f, 1f)
        val proj = Offset(a.x + ab.x * u, a.y + ab.y * u)
        return (p - proj).getDistance()
    }

    /**
     * Hover for the two point tools: the box's handle ring first, then the nearest point.
     *
     * The ring wins because it is drawn on top of the artwork — a point sitting under a handle would
     * otherwise fight the grab the pointer is visibly over. The frame is built from the points already
     * screened here rather than from [transformFrame], which would screen them a second time on every
     * pointer move.
     */
    private fun updatePointHover(pos: Offset, viewport: CanvasViewport, t: CanvasTarget?) {
        val usesCage = drawsTransformBox && activeTransformCage() != null
        if (editsMeshes()) {
            val frame = if (usesCage) null else transformFrame(viewport)
            hoveredHandle = frame?.let { transformRingAt(pos, it) } ?: BoundingHandle.NONE
            val hit = if (hoveredHandle != BoundingHandle.NONE) null else pickEditVertex(pos, viewport)
            hoveredMeshVertex = hit
            hoveredVertex = hit?.takeIf { it.mesh == t?.id }?.index
            return
        }
        hoveredMeshVertex = null
        val points = if (t != null) screen(t.geometry.points, t, viewport) else emptyList()
        // A rotation deformer never gets a box, so its points are screened for the vertex hover alone.
        val frame = if (usesCage) null else transformFrame(viewport)
        hoveredHandle = frame?.let { transformRingAt(pos, it) } ?: BoundingHandle.NONE
        hoveredVertex = if (hoveredHandle != BoundingHandle.NONE || points.isEmpty()) null
        else points.indices.minByOrNull { (points[it] - pos).getDistance() }?.takeIf { (points[it] - pos).getDistance() <= 10f }
    }

    /** The pointer the canvas should show right now, derived from the tool and what is under it. */
    fun activeCursor(): java.awt.Cursor {
        flushPendingHover()
        val arrow = java.awt.Cursor.getDefaultCursor()
        val hand = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        val cross = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.CROSSHAIR_CURSOR)
        val move = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.MOVE_CURSOR)
        if (space) return if (dragging) move else hand
        // A swing session locks the canvas to its handles, so the tool's own pointer never applies.
        if (viewModel.swingSession != null) return if (swingHandle != null || swingHover != null) hand else arrow
        if (tool == CanvasTool.INTERIOR) return if (interiorTool.cursorHand()) hand else cross
        if (tool == CanvasTool.FEATURE) return if (featureTool.cursorHand()) hand else cross
        if (tool == CanvasTool.SIM_OBSTACLE) return if (simObstacleTool.cursorHand()) hand else cross
        if (tool == CanvasTool.SIM_COLLISION_PAINT) return cross
        if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) return cross
        if (eyedropperArmed) return CanvasCursors.eyedropper
        // The selection and the gradient are drawn point to point, so they aim with a cross.
        if (hierarchyMode == EditHierarchyMode.PAINT && (tool == CanvasTool.PAINT_SELECT || tool == CanvasTool.PAINT_GRADIENT)) return cross
        if (dragging) {
            if (placementHandle == PlacementHandle.BOX) return CanvasCursors.transform(placementBoxHandle, 0f)
            if (marquee.isNotEmpty()) return cross
            if (tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.BRUSH_SELECT || tool == CanvasTool.SUBDIVIDE || knifing) return cross
            if (cageDragging || cageAnchorDragging) return CanvasCursors.cage(activeCageHandle, transformCage?.frameAngleDeg ?: frameAngle)
            if (boxDrag || anchorDragging) return CanvasCursors.transform(activeHandle, frameAngle)
            if (activeBezierAnchor != null || activeBezierHandle != null || poseDrag != null) return hand
            return move
        }
        if (placementHover != BoundingHandle.NONE) return CanvasCursors.transform(placementHover, 0f)
        if (tool in CREATION_TOOLS) {
            return if (tool == CanvasTool.GLUE) hand else cross
        }
        if (tool == CanvasTool.BRUSH_SELECT || tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.SUBDIVIDE || knifing || tool == CanvasTool.MESH_DELETE) return cross
        // Pure Add/Connect tool always aims with a crisp crosshair (never pretends to be a grab arrow).
        if (pointing) return cross
        if (tool == CanvasTool.LASSO_SELECT) return cross
        // Painting gets no crosshair: the cursor is exactly where the tip ring already is, and a cross
        // over the pixels being judged is worse than no mark at all.

        if (hoveredBezierHandle != null || hoveredBezierAnchor != null || poseHover != null) return hand
        if (hoveredCageHandle != CageHandle.None) return CanvasCursors.cage(hoveredCageHandle, transformCage?.frameAngleDeg ?: frameAngle)
        if (hoveredHandle != BoundingHandle.NONE) return CanvasCursors.transform(hoveredHandle, frameAngle)
        if (hoveredVertex != null || hoveredMeshVertex != null || hoveredPathPoint != null) return hand

        if (isRigMode) {
            if (tool == CanvasTool.SELECT) return if (isHoveringObject) hand else arrow
        } else {
            if (tool == CanvasTool.SELECT) return arrow
        }
        return arrow
    }

    fun commit(command: JsonObject) {
        commitBatch(listOf(command))
    }

    /** The layers a Select-mode box drag moves as wholes, and the canvas transform it applies to all of them. */
    private class LayerMove(val layerIds: List<String>, val transform: io.github.psd2live.document.LayerTransform)
    private class PendingLayerMoveArgs(
        val targets: List<CanvasTarget>,
        val worlds: List<FloatArray>,
        val movedSets: List<Set<Int>>,
    )
    private var pendingLayers: LayerMove? = null
    private var pendingLayerArgs: PendingLayerMoveArgs? = null

    /**
     * The whole-layer move a box drag makes, or null when it moves anything else: every mesh of each layer it touches,
     * all their points, at rest. Such a drag is a [io.github.psd2live.application.WorkspaceLayerTransform] - the meshes
     * move and the layer remembers where its pixels now show, so painting follows - rather than a bare mesh edit.
     */
    private fun wholeLayerTransform(targets: List<CanvasTarget>, worlds: List<FloatArray>, movedSets: List<Set<Int>>): LayerMove? {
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
    private fun commitLayerTransform(
        move: LayerMove,
        onSuccess: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null,
    ): Boolean {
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
    private fun commitBatch(
        commands: List<JsonObject>,
        onSuccess: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null,
    ): Boolean {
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

    /** A keyform mirror the deform menu can run (see [KeyformMirror]). */
    enum class KeyformMirrorAction {
        /** The key in hand reflected onto the opposite key: a head turned one way made from the other. */
        TO_OPPOSITE_KEY,
        /** The opposite key reflected onto the key in hand. */
        FROM_OPPOSITE_KEY,
        /** The key in hand reflected onto the opposite-side object at its mirrored key: the right eye from the left. */
        TO_OPPOSITE_OBJECT,
        /** The key in hand flipped left to right about the object's own center. */
        IN_PLACE,
        /** Every key on the side the pose is on reflected onto the other side. */
        ALL_KEYS,
        /** Every key reflected onto the opposite-side object. */
        ALL_KEYS_TO_OBJECT,
    }

    /** The mirror commands of one action, what its label names, and the pose that shows what it writes (null stays). */
    internal class KeyformMirrorPlan(val commands: List<JsonObject>, val label: String, val shows: Map<String, Float>?)

    /**
     * What [action] would mirror on the objects in hand - the target and every other selected layer's mesh - at the key
     * each is edited at, or null when it has nothing to mirror. Cheap enough for a menu to ask on every frame: it only
     * names the commands; [mirrorKeyform] compiles them.
     */
    internal fun keyformMirrorPlan(action: KeyformMirrorAction): KeyformMirrorPlan? {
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
    private fun describeKey(model: PuppetModel, key: Map<String, Float>): String = key.entries.joinToString(", ") { (id, value) ->
        val name = model.parameters.firstOrNull { it.id.raw == id }?.name?.ifBlank { null } ?: id
        "$name ${if (value == round(value)) value.toInt().toString() else "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')}"
    }

    /**
     * Runs [action] as one history step. Each object's mirror is tried alone first and left out when it has nothing to
     * write (a key with no opposite, a source without keys), so one such object does not stop the rest; then the pose
     * moves to the key written, so the canvas shows the result.
     */
    fun mirrorKeyform(action: KeyformMirrorAction) {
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

    /**
     * A keyform copied in Deform: what it was copied from, taken when copied ([KeyformTools.Snapshot] - so a paste
     * writes what was copied, however the source changes after), the key it was copied at and what the paste rows
     * name it.
     */
    internal class KeyformClip(
        val snapshot: KeyformTools.Snapshot,
        val key: Map<String, Float>,
        val label: String,
        val fromCrossProject: Boolean = false,
    ) {
        val kind: String get() = snapshot.kind
        val id: String get() = snapshot.id
    }

    /** What a paste writes: one clip per object copied together. */
    var keyformClipboard by mutableStateOf<List<KeyformClip>>(emptyList())
    private var lastSyncedKeyformClipId: String? = null

    internal fun syncKeyformClipboardFromShared() {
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

    /** A keyform tool the deform menu runs on the keys in hand (see [KeyformTools]). */
    enum class KeyformToolAction { RESET_DEFAULT, RESET_REST, INTERPOLATE, PASTE, RESTORE }

    /** How a paste writes: what it carries, how far it moves the key toward the copied values, and a flip. */
    internal data class KeyformPasteOptions(
        val channels: Set<String> = setOf("geometry"),
        val ratio: Float = 1f,
        val flip: String? = null,
    )

    /**
     * The objects in hand that have keyforms - the target, then each other selected layer's mesh - each with the key
     * the canvas shows it at; empty outside Deform.
     */
    private fun keyformTargets(): List<Pair<CanvasTarget, Map<String, Float>>> {
        if (hierarchyMode != EditHierarchyMode.DEFORM) return emptyList()
        val source = editSource ?: return emptyList()
        val primary = target(source)?.takeIf { it.kind in setOf("mesh", "warp", "rotation") } ?: return emptyList()
        val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
        val others = if (primary.kind == "mesh") layers.mapNotNull { target(source, it, null)?.takeIf { t -> t.kind == "mesh" } } else emptyList()
        return (listOf(primary) + others).distinctBy { it.id }.map { it to canvasDeformationCoordinate(source, it.geometry.axes, pose, deformationParameters) }
    }

    /** The target in hand that has keyforms, with the key the canvas shows it at; null outside Deform. */
    private fun keyformTarget(): Pair<CanvasTarget, Map<String, Float>>? = keyformTargets().firstOrNull()

    /** Whether [key] is one of [t]'s keyforms: no new axis, every value one of the axis's keys. */
    private fun onKey(t: CanvasTarget, key: Map<String, Float>): Boolean {
        val axes = t.geometry.axes
        if (axes.isEmpty() || key.keys != axes.mapTo(HashSet()) { it.parameterId.raw }) return false
        return axes.all { axis -> axis.keys.any { abs(it - key.getValue(axis.parameterId.raw)) <= io.github.psd2live.rig.model.EPS_KEY } }
    }

    /** [keyformTarget] when its key is one of the target's keyforms. */
    private fun keyedTarget(): Pair<CanvasTarget, Map<String, Float>>? = keyformTarget()?.takeIf { (t, key) -> onKey(t, key) }

    /**
     * Why the shape rows of the keyform menu are off for the target in hand, or null when they are not: it binds no
     * parameter yet, or the parameters are between its keys.
     */
    fun keyformOffKeyNote(): String? {
        val (t, key) = keyformTarget() ?: return null
        return when {
            t.geometry.axes.isEmpty() -> tr("editor.keyform.unbound")
            !onKey(t, key) -> tr("editor.keyform.offKey")
            else -> null
        }
    }

    /** True when the current Rig target has bound parameters and the pose sits between keys. */
    fun isTargetOffKey(): Boolean {
        if (!isRigMode) return false
        val (t, key) = keyformTarget() ?: return false
        return t.geometry.axes.isNotEmpty() && !onKey(t, key)
    }

    /** Snaps the selected Rig target's parameters to the nearest keyframe coordinate. */
    fun snapSelectedTargetToNearestKey() {
        val t = selectionTarget() ?: return
        snapEditToNearestKeys(t.kind, t.id) {}
    }

    /** Ancestor deformer IDs from the current selection target upward toward the root. */
    fun ancestorDeformersOfTarget(): List<String> {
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
    private fun keyformPoints(t: CanvasTarget): Set<Int> =
        if (t.kind == "rotation" || (t.kind == "warp" && 1 !in editLevels)) emptySet() else vertices

    /** How many points the keyform tools would keep to: 0 when they write the whole shape. */
    fun keyformPointCount(): Int = keyformTarget()?.first?.let { keyformPoints(it).size } ?: 0

    /**
     * The ordinary parameters the key in hand sits between two keys of, which [KeyformToolAction.INTERPOLATE] can run
     * along; a blend shape's keys are not interpolated between.
     */
    fun keyformInterpolationAxes(): List<String> {
        val (t, key) = keyedTarget() ?: return emptyList()
        val source = editSource ?: return emptyList()
        return t.geometry.axes.filter { axis ->
            val value = key.getValue(axis.parameterId.raw)
            source.parameters.firstOrNull { it.id == axis.parameterId }?.kind == ParameterKind.NORMAL &&
                axis.keys.any { it < value - io.github.psd2live.rig.model.EPS_KEY } && axis.keys.any { it > value + io.github.psd2live.rig.model.EPS_KEY }
        }.map { it.parameterId.raw }
    }

    /** A parameter's display name. */
    fun parameterLabel(id: String): String = (preview ?: editSource)?.parameters?.firstOrNull { it.id.raw == id }?.name?.ifBlank { null } ?: id

    /** An object's display name. */
    fun objectLabel(id: String): String = (preview ?: editSource)?.let { source ->
        source.drawables.firstOrNull { it.id.raw == id }?.name ?: source.deformers.firstOrNull { it.id.raw == id }?.name
    } ?: id

    fun canCopyKeyform(): Boolean = keyformTarget() != null

    /** Copies the shape and look of each object in hand at the key the canvas shows it at, for [KeyformToolAction.PASTE]. */
    fun copyKeyform() {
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
    fun keyformClipboardLabel(): String {
        syncKeyformClipboardFromShared()
        return keyformClipboard.singleOrNull()?.label
            ?: if (keyformClipboard.isEmpty()) "…" else tr("editor.keyform.shapes", keyformClipboard.size)
    }

    /** The objects in hand a paste can write to now: those whose key the canvas shows is one of their keyforms. */
    fun keyformPasteDestinations(): List<String> {
        syncKeyformClipboardFromShared()
        return keyformTargets().filter { (t, key) -> onKey(t, key) }.map { it.first.id }
    }

    /**
     * Whether [clip] can be pasted onto [destination] with [channels]: its shape only onto the same object or one of its
     * kind with the same points under the same parent ([KeyformTools.misfit]); a draw order only onto a mesh.
     */
    fun keyformPasteFits(clip: KeyformClip, destination: String, channels: Set<String> = setOf("geometry")): Boolean {
        val source = editSource ?: return false
        val t = keyformTargets().firstOrNull { it.first.id == destination }?.first ?: return false
        if ("geometry" in channels && KeyformTools.misfit(source, clip.snapshot, "${t.kind}:${t.id}", crossProject = clip.fromCrossProject) != null) return false
        return "drawOrder" !in channels || t.kind == "mesh"
    }

    /**
     * Each copied shape with the object in hand it pastes onto: itself when it is in hand, else the next one not yet
     * taken that it fits ([keyformPasteFits]); null leaves a shape out.
     */
    fun keyformPastePairs(channels: Set<String> = setOf("geometry")): List<Pair<KeyformClip, String?>> {
        syncKeyformClipboardFromShared()
        val free = keyformPasteDestinations().toMutableList()
        val own = keyformClipboard.map { clip -> clip.id.takeIf { it in free && keyformPasteFits(clip, it, channels) } }
        own.filterNotNull().forEach { free -= it }
        return keyformClipboard.zip(own).map { (clip, mine) ->
            clip to (mine ?: free.firstOrNull { keyformPasteFits(clip, it, channels) }?.also { free -= it })
        }
    }

    /** Why the last paste wrote less than asked, for the paste dialog; null when it wrote everything. */
    var keyformPasteProblem by mutableStateOf<String?>(null)
        private set

    /**
     * The `set`s [pairs] paste with [options], each computed from the model as it is before any of them, so pasting A
     * onto B and B onto A swaps them; empty when none can be written.
     */
    internal fun keyformPasteCommands(pairs: List<Pair<KeyformClip, String?>> = keyformPastePairs(),
                                      options: KeyformPasteOptions = KeyformPasteOptions()): List<JsonObject> {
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
    internal fun keyformToolCommands(action: KeyformToolAction, parameter: String? = null): List<JsonObject> {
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
    internal fun runKeyformCommands(commands: List<JsonObject>) {
        if (!editable || commands.isEmpty()) return
        val committed = commitBatch(commands)
        if (!committed && error == null) error = tr("editor.keyform.nothing")
    }

    /** Runs [action] as one history step. */
    fun runKeyformTool(action: KeyformToolAction, parameter: String? = null) = runKeyformCommands(keyformToolCommands(action, parameter))

    /** The objects in hand multi-key editing reaches, as `kind:id` references. */
    fun multiKeyTargets(): List<String> = keyformTargets().map { "${it.first.kind}:${it.first.id}" }

    /** Each parameter the keyforms of [targets] sit on, with its key values. */
    fun multiKeyAxes(targets: List<String> = multiKeyTargets()): Map<String, List<Float>> {
        val source = editSource ?: return emptyMap()
        val axes = LinkedHashMap<String, MutableSet<Float>>()
        for (ref in targets) for (key in KeyformTools.keyformKeys(source, SceneCommandApplier.target(source, ref)))
            for ((id, value) in key) axes.getOrPut(id) { sortedSetOf() } += value
        return axes.mapValues { it.value.toList() }
    }

    /** How many keyforms of [targets] lie in [ranges] (per parameter, the values allowed). */
    fun multiKeyCount(targets: List<String>, ranges: Map<String, Set<Float>>): Int {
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

    /** Subdivision count (N×N bicubic Bezier patches) of the unified Transform-Warp Cage. Default 2×2. */
    var transformCageDivisions by mutableStateOf(2)

    /** Ephemeral UI projection of the active Transform-Warp Cage (never persisted in scene/v3). */
    var transformCage by mutableStateOf<TransformCage?>(null)
        private set

    private var cageDragging = false
    private var cageAnchorDragging = false
    private var cageCommitInFlight = false
    private var autoFittedCage: TransformCage? = null
    private var cageAtPress: TransformCage? = null
    private var cageTargetsAtPress: List<CanvasTarget> = emptyList()
    private var cagePressWorlds: Map<String, FloatArray> = emptyMap()
    private var cagePendingLayerArgs: PendingLayerMoveArgs? = null
    private var cageReadout: String? = null

    /** Whether the current tool, mode, and selection support the unified Transform-Warp Cage (read-only, composition-safe). */
    fun supportsTransformCage(source: PuppetModel? = editSource ?: preview): Boolean {
        if (!drawsTransformBox || source == null) return false
        val targets = peekTransformTargets(source)
        if (targets.isEmpty()) return false
        if (targets.any { it.kind == "rotation" }) return false
        if (inElementFocus && targets.size == 1 && targets[0].kind == "warp" && 2 in editLevels) return false
        return true
    }

    /** Returns the live unified Transform-Warp Cage without mutating Compose snapshot state during draw/composition. */
    internal fun activeTransformCage(
        source: PuppetModel? = if (cageDragging || cageCommitInFlight) original ?: editSource ?: preview else editSource ?: preview,
    ): TransformCage? {
        if (cageDragging || cageAnchorDragging || cageCommitInFlight) return transformCage
        if (!supportsTransformCage(source) || source == null) return null
        val targets = peekTransformTargets(source)
        val targetIds = targets.mapTo(HashSet()) { it.id }
        val carriedByTarget = targets.associate { it.id to gestureIndices(it) }
        val keys = targets.associate { t ->
            t.id to canvasDeformationCoordinate(source, t.geometry.axes, pose, deformationParameters)
        }
        val wsState = viewModel.currentWorkspaceState()
        val n = transformCageDivisions.coerceIn(1, 4)
        fun matches(c: TransformCage?): Boolean = c != null &&
            c.targetIds == targetIds &&
            c.carriedByTarget == carriedByTarget &&
            c.rows == n &&
            c.cols == n &&
            c.keys == keys &&
            c.workspaceState == wsState
        if (matches(transformCage)) return transformCage
        if (matches(autoFittedCage)) return autoFittedCage
        val worldsByTarget = targets.associate { it.id to it.mapping.localToWorld(it.geometry.points) }
        val fitted = TransformCage.fit(
            targetIds = targetIds,
            worldsByTarget = worldsByTarget,
            carriedByTarget = carriedByTarget,
            keys = keys,
            workspaceState = wsState,
            divisions = n,
            frameAngleDeg = 0f,
            anchorUv = null,
        )
        autoFittedCage = fitted
        return fitted
    }

    /** Resets a bent or rotated Transform-Warp Cage back to a fresh upright rectangle without altering geometry. */
    fun resetTransformCage() {
        transformCage = null
        autoFittedCage = null
        selectedCageAnchor = null
        stickyCageAnchorBacking = null
        hoveredCageHandle = CageHandle.None
        frameAngle = 0f
        transformAnchor = null
        notifyOverlayDraw()
    }

    /** Changes the Bezier subdivision grid (1×1 .. 4×4) and re-fits cleanly around the current geometry. */
    fun changeTransformCageDivisions(n: Int) {
        val clamped = n.coerceIn(1, 4)
        if (transformCageDivisions == clamped) return
        transformCageDivisions = clamped
        transformCage = null
        autoFittedCage = null
        selectedCageAnchor = null
        stickyCageAnchorBacking = null
        notifyOverlayDraw()
    }

    /** Anchors whose Bezier tangent diamonds are currently revealed (WYSIWYG for both drawing and hit-testing). */
    internal fun revealedCageAnchors(extraSticky: Pair<Int, Int>? = null): Set<Pair<Int, Int>> = buildSet {
        selectedCageAnchor?.let(::add)
        (activeCageHandle as? CageHandle.BezierAnchor)?.let { add(it.row to it.col) }
        (activeCageHandle as? CageHandle.BezierTangent)?.let { add(it.row to it.col) }
        (hoveredCageHandleBacking as? CageHandle.BezierAnchor)?.let { add(it.row to it.col) }
        (hoveredCageHandleBacking as? CageHandle.BezierTangent)?.let { add(it.row to it.col) }
        stickyCageAnchorBacking?.let(::add)
        extraSticky?.let(::add)
    }

    private fun hitTestTransformCage(
        pos: Offset,
        viewport: CanvasViewport,
        cage: TransformCage,
        prevSticky: Pair<Int, Int>?,
        includeBody: Boolean,
    ): CageHandle {
        val corridorSticky = prevSticky?.takeIf { cage.isInTangentCorridor(pos, it, viewport) }
        val revealed = revealedCageAnchors(corridorSticky)
        val hit = cage.hitTest(pos, viewport, revealed, includeBody = includeBody)
        stickyCageAnchorBacking = when (hit) {
            is CageHandle.BezierAnchor -> hit.row to hit.col
            is CageHandle.BezierTangent -> hit.row to hit.col
            else -> corridorSticky
        }
        return hit
    }

    private fun beginCageDrag(
        source: PuppetModel,
        targets: List<CanvasTarget>,
        cage: TransformCage,
        handle: CageHandle,
        pos: Offset,
        viewport: CanvasViewport,
    ) {
        activeCageHandle = handle
        hoveredCageHandle = handle
        cageAtPress = cage
        transformCage = cage
        cageTargetsAtPress = targets
        cagePressWorlds = targets.associate { it.id to it.mapping.localToWorld(it.geometry.points) }
        cagePendingLayerArgs = null
        cageReadout = null
        cageDragging = true
        dragging = true
        original = source
        targetAtPress = targets.firstOrNull()
        objectTargets = targets
        softWeightsAtPress = if (softSelectionActive()) targets.map { t ->
            val carried = cage.carriedByTarget[t.id].orEmpty()
            softSelectionWeights(screen(t.geometry.points, t, viewport), carried, (softRadius * viewport.scale).toFloat(), brushFalloff)
        } else emptyList()
        if (handle is CageHandle.BezierAnchor) {
            selectedCageAnchor = handle.row to handle.col
            stickyCageAnchorBacking = handle.row to handle.col
        } else if (handle is CageHandle.BezierTangent) {
            selectedCageAnchor = handle.row to handle.col
            stickyCageAnchorBacking = handle.row to handle.col
        } else {
            selectedCageAnchor = null
            stickyCageAnchorBacking = null
        }
        frameAngle = cage.frameAngleDeg
        cursor = pos
    }

    private fun moveCageDrag(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) {
        val pressCage = cageAtPress ?: return
        val targets = cageTargetsAtPress
        val source = original ?: return
        if (targets.isEmpty()) return
        try {
            val pointer = if (activeCageHandle == CageHandle.Body) snappedDrag(pos, targets.first(), viewport) else pos
            if (shift && activeCageHandle == CageHandle.Body) {
                if (axis == null && (pointer - start).getDistance() > 4f) {
                    axis = if (abs(pointer.x - start.x) >= abs(pointer.y - start.y)) "x" else "y"
                }
            } else {
                axis = null
            }
            val outcome = pressCage.applyDrag(activeCageHandle, start, pointer, viewport, axis, shift, alt, ctrl)
            transformCage = outcome.cage
            cageReadout = outcome.readout
            frameAngle = outcome.cage.frameAngleDeg
            val editing = editsMeshGeometry()
            val worlds = ArrayList<FloatArray>(targets.size)
            val movedSets = ArrayList<MutableSet<Int>>(targets.size)
            for (idx in targets.indices) {
                val t = targets[idx]
                val pressWorld = cagePressWorlds[t.id] ?: t.mapping.localToWorld(t.geometry.points)
                val carried = pressCage.carriedByTarget[t.id].orEmpty()
                val nextWorld = pressCage.deformWorldPoints(pressCage, t.id, pressWorld, outcome, viewport)
                val movedVerts = LinkedHashSet(carried)
                softWeightsAtPress.getOrNull(idx)?.let { weights ->
                    for (i in 0 until t.count) {
                        val w = weights.getOrElse(i) { 0f }
                        if (i in carried || w <= 0f || i * 2 + 1 >= pressWorld.size) continue
                        val px = pressWorld[i * 2]; val py = pressWorld[i * 2 + 1]
                        val (fx, fy) = pressCage.deformSoftWorldPoint(px, py, outcome, viewport)
                        nextWorld[i * 2] = px + (fx - px) * w
                        nextWorld[i * 2 + 1] = py + (fy - py) * w
                        movedVerts += i
                    }
                }
                worlds += nextWorld
                movedSets += movedVerts
            }
            if (editing) keepWeldsTogether(targets, worlds, movedSets)
            val cmds = ArrayList<JsonObject>(targets.size)
            var nextPreview = source
            val effectiveCtrl = ctrl && activeCageHandle !is CageHandle.Edge
            for (idx in targets.indices) {
                val t = targets[idx]
                val localPts = t.mapping.worldToLocal(worlds[idx], t.geometry.points, movedSets[idx])
                cmds += geometryCommand(t, localPts, effectiveCtrl)
                nextPreview = applyGeometryCommandDirect(nextPreview, t, localPts, ctrl = effectiveCtrl)
            }
            preview = nextPreview
            pendingObjects = cmds
            pending = cmds.singleOrNull()
            cagePendingLayerArgs = if (objectMode && !editing && !outcome.cage.warped) {
                PendingLayerMoveArgs(targets, worlds, movedSets)
            } else null
        } catch (failure: Exception) {
            error = failure.message
        }
    }

    private fun clearCageDragState() {
        cageDragging = false
        cageAnchorDragging = false
        activeCageHandle = CageHandle.None
        cageAtPress = null
        cageTargetsAtPress = emptyList()
        cagePressWorlds = emptyMap()
        cagePendingLayerArgs = null
        cageReadout = null
        softWeightsAtPress = emptyList()
        axis = null
    }

    private fun releaseCageDrag() {
        val restore = cageAtPress
        val cmds = pendingObjects.ifEmpty { listOfNotNull(pending) }
        val deferredLayerArgs = cagePendingLayerArgs
        val didMove = moved
        clearCageDragState()
        dragging = false
        ctrlAtPress = false
        pending = null
        pendingObjects = emptyList()
        objectTargets = emptyList()
        targetAtPress = null
        original = null
        if (!didMove || cmds.isEmpty()) {
            transformCage = restore
            preview = null
            gestureState = null
            return
        }
        val layers = deferredLayerArgs?.let { wholeLayerTransform(it.targets, it.worlds, it.movedSets) }
        cageCommitInFlight = true
        val onCommitSuccess: () -> Unit = {
            cageCommitInFlight = false
            transformCage = transformCage?.copy(workspaceState = viewModel.currentWorkspaceState())
        }
        val onCommitFailure: () -> Unit = {
            cageCommitInFlight = false
            transformCage = restore
        }
        val committed = if (layers != null) {
            commitLayerTransform(layers, onSuccess = onCommitSuccess, onFailure = onCommitFailure)
        } else {
            commitBatch(commands = cmds, onSuccess = onCommitSuccess, onFailure = onCommitFailure)
        }
        if (!committed) {
            cageCommitInFlight = false
            transformCage = restore
            preview = null
            gestureState = null
        }
    }

    // Lightweight compatibility adapters for existing tests and shortcuts.
    fun canBeginTemporaryWarp(): Boolean = isRigMode && (editSource ?: preview)?.let { transformTargets(it).isNotEmpty() } == true

    fun beginTemporaryWarp(carried: Map<String, Collection<Int>>? = null) {
        if (!canBeginTemporaryWarp()) return
        showTransformControls = true
        if (transformCageDivisions < 2) transformCageDivisions = 2
        if (carried != null) {
            val source = editSource ?: return
            val targets = transformTargets(source)
            val carriedMap = targets.associate { t ->
                val picked = carried[t.id].orEmpty().filterTo(LinkedHashSet()) { it in 0 until t.count }
                t.id to picked.ifEmpty { (0 until t.count).toSet() }
            }
            val worldsByTarget = targets.associate { it.id to it.mapping.localToWorld(it.geometry.points) }
            val keys = targets.associate { t ->
                t.id to canvasDeformationCoordinate(source, t.geometry.axes, pose, deformationParameters)
            }
            transformCage = TransformCage.fit(
                targetIds = targets.mapTo(HashSet()) { it.id },
                worldsByTarget = worldsByTarget,
                carriedByTarget = carriedMap,
                keys = keys,
                workspaceState = viewModel.currentWorkspaceState(),
                divisions = transformCageDivisions,
            )
        } else {
            transformCage = null
            activeTransformCage()
        }
    }

    fun endTemporaryWarp() = resetTransformCage()

    fun temporaryWarpScreen(viewport: CanvasViewport): List<Offset> =
        activeTransformCage()?.anchorScreenList(viewport).orEmpty()

    /** Whether a drag of picked points carries the points around them: Deform's point tools with [softSelection] on. */
    fun softSelectionActive(): Boolean = softSelection && hierarchyMode == EditHierarchyMode.DEFORM &&
        (tool in SELECTION_TOOLS || tool == CanvasTool.TRANSFORM) &&
        // A warp's lattice points are what it picks only with the vertex level on; its Bezier handles take no soft drag.
        target()?.let { it.kind != "warp" || 1 in editLevels } != false

    private var softReachKey: List<Any?>? = null
    private var softReach: Map<String, FloatArray> = emptyMap()

    /**
     * How far each point would follow the picked ones, by target id, for the overlay's reach rings: the weights the drag
     * in hand uses, else those a drag would. Kept while nothing it reads changes, as the overlay asks on every frame.
     */
    fun softSelectionReach(viewport: CanvasViewport): Map<String, FloatArray> {
        if (!softSelectionActive()) return emptyMap()
        if ((boxDrag || cageDragging) && softWeightsAtPress.isNotEmpty()) return objectTargets.zip(softWeightsAtPress).mapNotNull { (t, w) -> w?.let { t.id to it } }.toMap()
        val t = target()?.takeIf { it.kind != "rotation" } ?: return emptyMap()
        val picked = vertices
        if (picked.isEmpty()) return emptyMap()
        val key = listOf(editSource, pose, viewport, softRadius, brushFalloff, picked, t.id, editLevels)
        if (key != softReachKey) {
            softReach = mapOf(t.id to softSelectionWeights(screen(t.geometry.points, t, viewport), picked, (softRadius * viewport.scale).toFloat(), brushFalloff))
            softReachKey = key
        }
        return softReach
    }

    /**
     * Runs a topology op on the mesh selection.
     *
     * The selection afterwards is "what the op made", which the op knows and the journal does not carry -
     * a [io.github.psd2live.rig.edit.TopologyOpResult] has no way back through a persisted JSON command. So the op is
     * built here first, against the same mesh the reducer will read, and its result picks the selection
     * and marks the provisional fill. It is a pure function, so the answer the reducer computes is the
     * same one; see CanvasTopology.
     */
    fun topology(action: String, picked: Set<Int>? = null, edges: Set<MeshElement.Edge> = emptySet(),
                 anchors: List<MeshRefinementOps.KnifeAnchor> = emptyList(), select: Set<Int>? = null) {
        val t = target() ?: return
        if (t.kind != "mesh" || !editable) return
        gestureState = null
        // Vertex-wise actions run on every edited mesh with a selection, as one history step. Merge and
        // connect join vertices of one mesh, and brushed edges belong to the primary, so those stay there.
        if (picked == null && editsMeshes() && edges.isEmpty() &&
            action in setOf("delete", "duplicate", "subdivide", "split")
        ) {
            val meshes = editMeshTargets().filter { selection[it.id].orEmpty().isNotEmpty() }
            if (meshes.size > 1 || meshes.singleOrNull()?.id?.let { it != t.id } == true) {
                commitBatch(meshes.map { mesh ->
                    buildJsonObject {
                        put("op", "canvas_topology"); put("id", mesh.id); put("action", action)
                        put("vertices", JsonArray(selection.getValue(mesh.id).sorted().map(::JsonPrimitive)))
                    }
                }) {
                    selection = emptyMap()
                    selectedEdges = emptySet(); selectedFaces = emptySet(); topologyFills = null
                }
                return
            }
        }
        val selected = picked ?: vertices
        val chosenEdges = if (edges.isNotEmpty()) edges else if (action == "delete_edges") {
            // Only edges picked as edges: a vertex or face selection does not name the edges to delete.
            if (elementMode == 1) selectedEdges else emptySet()
        } else if (action in setOf("subdivide", "split")) {
            when (elementMode) {
                1 -> selectedEdges
                2 -> selectedFaces.flatMapTo(LinkedHashSet()) { face ->
                    if (face in 0 until t.indices.size / 3) MeshTopology.edgesOfTriangle(t.indices, face) else emptyList()
                }
                else -> emptySet()
            }
        } else emptySet()
        // Against state.previewModel, which is what commitBatch compiles against - not `model`, which
        // prefers the in-flight `preview` and would disagree with the reducer mid-drag.
        val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
        // The pre-check runs here, on the UI thread, so a mesh too large to answer at once skips it: the reducer still
        // refuses what does not apply, and the selection afterwards is simply empty.
        val source = editSource
        val prejudged = mesh != null && (action !in MANUAL_TOPOLOGY || mesh.triangleCount <= PREJUDGE_TRIANGLES)
        val outcome = if (!prejudged || mesh == null) null else runCatching {
            CanvasTopology.build(mesh, action, selected, anchors, chosenEdges) { source?.let { CanvasTopology.shapes(it, DrawableId(t.id)) } ?: MeshShapes() }
        }.getOrNull()
        // Refused before it is sent, so the notice names the op instead of the reducer's failure.
        if (prejudged && outcome == null && action in MANUAL_TOPOLOGY) {
            error = tr(CanvasTopology.refusalKey(requireNotNull(mesh), action, selected))
            return
        }
        commitBatch(listOf(buildJsonObject { put("op", "canvas_topology"); put("id", t.id); put("action", action); put("vertices", JsonArray(selected.map(::JsonPrimitive)))
            if (chosenEdges.isNotEmpty()) put("edges", JsonArray(chosenEdges.map { JsonArray(listOf(JsonPrimitive(it.endpointLow), JsonPrimitive(it.endpointHigh))) }))
            if (anchors.isNotEmpty()) put("anchors", CanvasTopology.encodeAnchors(anchors)) })) {
            vertices = select ?: CanvasTopology.selectedVertices(outcome)
            selectedEdges = emptySet(); selectedFaces = emptySet()
            topologyFills = null
        }
    }

    /** Where a point-tool press lands: on a vertex, on an edge (with its rest-space point), or free in rest space. */
    private sealed interface PointSpot {
        data class Vertex(val index: Int) : PointSpot
        data class Edge(val edge: MeshElement.Edge, val rest: MeshRefinementOps.KnifeAnchor.AtPoint) : PointSpot
        data class Free(val rest: MeshRefinementOps.KnifeAnchor.AtPoint) : PointSpot
    }

    /**
     * Resolves [pos] for the point tool through the knife's screen-space snap: a vertex within [knifeSnapRadius] wins,
     * then an edge, else a free point. Points are journalled in the rest mesh's space, so a point placed while a pose
     * is shown lands where it was clicked at that pose. [hover] also moves the snap marker.
     */
    private fun pointSpot(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, hover: Boolean = false): PointSpot {
        val points = screen(t.geometry.points, t, viewport)
        val geometry = t.geometry.base
        fun mark(at: Offset, kind: String?) { if (hover) { knifeHover = at; knifeSnapKind = kind } }
        val nearest = points.indices.minByOrNull { (points[it] - pos).getDistance() }
        if (nearest != null && (points[nearest] - pos).getDistance() <= knifeSnapRadius) {
            mark(points[nearest], "vertex")
            return PointSpot.Vertex(nearest)
        }
        val edge = MeshTopology.uniqueEdges(t.indices).map { edge ->
            val a = points[edge.endpointLow]; val b = points[edge.endpointHigh]
            val fraction = CanvasGestureGeometry.project(pos, a, b)
            Triple(edge, fraction, a + (b - a) * fraction)
        }.minByOrNull { (it.third - pos).getDistance() }
        if (edge != null && (edge.third - pos).getDistance() <= knifeSnapRadius) {
            mark(edge.third, "edge")
            val a = edge.first.endpointLow * 2; val b = edge.first.endpointHigh * 2
            return PointSpot.Edge(edge.first, MeshRefinementOps.KnifeAnchor.AtPoint(
                geometry[a] + (geometry[b] - geometry[a]) * edge.second, geometry[a + 1] + (geometry[b + 1] - geometry[a + 1]) * edge.second))
        }
        mark(pos, null)
        val (x, y) = local(pos, t, viewport)
        val rest = runCatching { DeformPathTools.bind(t.geometry.points, t.indices, x, y).position(t.geometry.base) }.getOrElse { x to y }
        return PointSpot.Free(MeshRefinementOps.KnifeAnchor.AtPoint(rest.first, rest.second))
    }

    /** [pos] reflected across the vertical centre line of the mesh as it is shown, for the point tool's mirror option. */
    private fun mirrored(pos: Offset, t: CanvasTarget, viewport: CanvasViewport): Offset {
        val points = screen(t.geometry.points, t, viewport)
        val axis = ((points.minOfOrNull { it.x } ?: pos.x) + (points.maxOfOrNull { it.x } ?: pos.x)) / 2f
        return Offset(2f * axis - pos.x, pos.y)
    }

    private fun wouldCrossSolidEdge(mesh: DrawableMesh, t: CanvasTarget, viewport: CanvasViewport, fromVertex: Int, toScreen: Offset): Boolean {
        val pts = screen(t.geometry.points, t, viewport)
        val a = pts.getOrNull(fromVertex) ?: return false
        val roles = MeshMeshingOps.classifyEdges(mesh.indices, mesh.meshing)
        fun orient(p: Offset, q: Offset, r: Offset): Float = (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
        for ((edge, role) in roles) {
            if (role != MeshEdgeRole.BOUNDARY && role != MeshEdgeRole.USER) continue
            if (edge.endpointLow == fromVertex || edge.endpointHigh == fromVertex) continue
            val c = pts.getOrNull(edge.endpointLow) ?: continue
            val d = pts.getOrNull(edge.endpointHigh) ?: continue
            val o1 = orient(a, toScreen, c); val o2 = orient(a, toScreen, d)
            val o3 = orient(c, d, a); val o4 = orient(c, d, toScreen)
            if (((o1 > 1e-3f && o2 < -1e-3f) || (o1 < -1e-3f && o2 > 1e-3f)) &&
                ((o3 > 1e-3f && o4 < -1e-3f) || (o3 < -1e-3f && o4 > 1e-3f))
            ) return true
        }
        return false
    }

    private fun hoverMeshAdd(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) {
        val spot = pointSpot(pos, t, viewport, hover = true)
        meshAddHoveredEdge = (spot as? PointSpot.Edge)?.edge
        val activeChain = if (meshAddChainDrawableId == t.id) meshAddChainVertex else null
        val origin = meshAddDragStartVertex ?: if (meshAddAutoChain) activeChain else null
        val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
        val hoverPt = knifeHover ?: pos
        meshAddPreviewBlocked = origin != null && mesh != null && origin in 0 until mesh.vertexCount &&
            (spot !is PointSpot.Vertex || spot.index != origin) &&
            wouldCrossSolidEdge(mesh, t, viewport, origin, hoverPt)
    }

    private fun hoverMeshDelete(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) {
        val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
        if (meshDeleteSubTool == MeshDeleteSubTool.ERASER) {
            meshDeleteHoveredVertex = null; meshDeleteHoveredEdge = null; meshDeleteHoveredEdgeRole = null
            val r = (radius * viewport.scale).toFloat()
            val pts = screen(t.geometry.points, t, viewport)
            meshEraserVertices = pts.indices.filterTo(LinkedHashSet()) { (pts[it] - pos).getDistance() <= r }
            val roles = mesh?.let { MeshMeshingOps.classifyEdges(it.indices, it.meshing) }.orEmpty()
            meshEraserEdges = edgesWithin(pos, pos, t, viewport).filterTo(LinkedHashSet()) { e ->
                val role = roles[e]
                role == MeshEdgeRole.USER || role == MeshEdgeRole.SUPPORT || role == MeshEdgeRole.BOUNDARY
            }
            return
        }
        meshEraserVertices = emptySet(); meshEraserEdges = emptySet()
        val spot = pointSpot(pos, t, viewport, hover = true)
        when (spot) {
            is PointSpot.Vertex -> {
                meshDeleteHoveredVertex = spot.index
                meshDeleteHoveredEdge = null
                meshDeleteHoveredEdgeRole = null
            }
            is PointSpot.Edge -> {
                meshDeleteHoveredVertex = null
                meshDeleteHoveredEdge = spot.edge
                meshDeleteHoveredEdgeRole = mesh?.let { MeshMeshingOps.classifyEdges(it.indices, it.meshing)[spot.edge] }
            }
            is PointSpot.Free -> {
                meshDeleteHoveredVertex = null
                meshDeleteHoveredEdge = null
                meshDeleteHoveredEdgeRole = null
            }
        }
    }

    /** Auto-Reconnect: preserves Boundary + all User solid edges and retriangulates Automatic edges cleanly. */
    fun reconnectMesh() {
        topology("reconnect", picked = emptySet())
    }

    private fun pressMeshPoint(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) {
        val spot = pointSpot(pos, t, viewport)
        val twin = if (pointMirror) pointSpot(mirrored(pos, t, viewport), t, viewport) else null
        val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
        // Validate stale chain vertex index / drawable switch against current mesh.
        if (meshAddChainDrawableId != t.id || (mesh != null && meshAddChainVertex != null && meshAddChainVertex!! !in 0 until mesh.vertexCount)) {
            meshAddChainVertex = null
            meshAddChainDrawableId = null
        }
        when {
            // Alt+Click: quick Cubism-style delete without leaving Add/Connect tool.
            alt && spot is PointSpot.Vertex -> {
                val removed = setOf(spot.index) + setOfNotNull((twin as? PointSpot.Vertex)?.index)
                meshAddChainVertex = null
                meshAddChainDrawableId = null
                topology("delete", picked = removed)
            }
            alt && spot is PointSpot.Edge -> {
                val edges = setOf(spot.edge) + setOfNotNull((twin as? PointSpot.Edge)?.edge)
                topology("release_edges", picked = emptySet(), edges = edges)
            }
            alt -> Unit
            // Ctrl+Click on an existing edge: lock DASHED automatic edge straight into a SOLID User edge.
            ctrl && spot is PointSpot.Edge -> {
                topology("constrain_edge", picked = setOf(spot.edge.endpointLow, spot.edge.endpointHigh), select = emptySet())
            }
            // Press on an existing vertex: start live edge-drag (or click to chain/anchor on release).
            spot is PointSpot.Vertex -> {
                meshAddDragStartVertex = spot.index
                meshAddDragCurrent = pos
                meshAddPressPos = pos
                meshAddPressShift = shift
                meshAddPressCtrl = ctrl
                meshAddDragMoved = false
                targetAtPress = t; original = model; dragging = true
                vertices = setOf(spot.index)
                selectedEdges = emptySet(); selectedFaces = emptySet()
            }
            // Click on an existing edge or open canvas: either chain from meshAddChainVertex or place standalone vertex.
            else -> {
                val chainFrom = if (!ctrl && meshAddAutoChain) meshAddChainVertex else null
                val restPt = when (spot) {
                    is PointSpot.Edge -> spot.rest
                    is PointSpot.Free -> spot.rest
                    is PointSpot.Vertex -> return
                }
                if (chainFrom != null && !pointMirror) {
                    val keepHub = shift
                    val outcome = mesh?.let { runCatching {
                        CanvasTopology.build(it, "insert_connected", setOf(chainFrom), listOf(restPt)) {
                            editSource?.let { s -> CanvasTopology.shapes(s, DrawableId(t.id)) } ?: MeshShapes()
                        }
                    }.getOrNull() }
                    val newV = outcome?.newElements?.filterIsInstance<MeshElement.Vertex>()?.firstOrNull()?.index
                    topology("insert_connected", picked = setOf(chainFrom), anchors = listOf(restPt), select = newV?.let(::setOf))
                    if (newV != null) {
                        meshAddChainVertex = if (keepHub) chainFrom else newV
                        meshAddChainDrawableId = t.id
                    }
                } else {
                    val twinAnchor = when (twin) {
                        is PointSpot.Edge -> twin.rest
                        is PointSpot.Free -> twin.rest
                        else -> null
                    }
                    val anchors = listOfNotNull(restPt, twinAnchor)
                    val outcome = mesh?.let { runCatching {
                        CanvasTopology.build(it, "add_points", emptySet(), anchors) {
                            editSource?.let { s -> CanvasTopology.shapes(s, DrawableId(t.id)) } ?: MeshShapes()
                        }
                    }.getOrNull() }
                    val newV = outcome?.newElements?.filterIsInstance<MeshElement.Vertex>()?.firstOrNull()?.index
                    topology("add_points", picked = emptySet(), anchors = anchors, select = newV?.let(::setOf))
                    if (newV != null) {
                        meshAddChainVertex = newV
                        meshAddChainDrawableId = t.id
                    }
                }
            }
        }
    }

    private fun releaseMeshAdd(viewport: CanvasViewport) {
        val startV = meshAddDragStartVertex ?: return
        val endPos = meshAddDragCurrent ?: meshAddPressPos
        val movedDrag = meshAddDragMoved
        val shift = meshAddPressShift
        val ctrl = meshAddPressCtrl
        val t = targetAtPress ?: target()
        meshAddDragStartVertex = null
        meshAddDragCurrent = null
        meshAddPreviewBlocked = false
        meshAddDragMoved = false
        dragging = false
        targetAtPress = null; original = null
        if (t == null || t.kind != "mesh" || !editable) return

        val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
        if (!movedDrag) {
            // Clicked vertex `startV` without dragging: chain-connect if auto-chain active, else set chain start.
            val prev = if (meshAddChainDrawableId == t.id) meshAddChainVertex else null
            if (!ctrl && meshAddAutoChain && prev != null && prev != startV) {
                topology("constrain_edge", picked = setOf(prev, startV), select = setOf(if (shift) prev else startV))
                meshAddChainVertex = if (shift) prev else startV
                meshAddChainDrawableId = t.id
            } else {
                meshAddChainVertex = startV
                meshAddChainDrawableId = t.id
                vertices = setOf(startV)
            }
            return
        }

        // Dragged from vertex `startV` to `endPos`: establish a SOLID User edge!
        val endSpot = pointSpot(endPos, t, viewport)
        when (endSpot) {
            is PointSpot.Vertex -> {
                if (endSpot.index == startV) return
                topology("constrain_edge", picked = setOf(startV, endSpot.index), select = setOf(if (shift) startV else endSpot.index))
                meshAddChainVertex = if (shift) startV else endSpot.index
                meshAddChainDrawableId = t.id
            }
            is PointSpot.Edge, is PointSpot.Free -> {
                val restPt = if (endSpot is PointSpot.Edge) endSpot.rest else (endSpot as PointSpot.Free).rest
                val outcome = mesh?.let { runCatching {
                    CanvasTopology.build(it, "insert_connected", setOf(startV), listOf(restPt)) {
                        editSource?.let { s -> CanvasTopology.shapes(s, DrawableId(t.id)) } ?: MeshShapes()
                    }
                }.getOrNull() }
                val newV = outcome?.newElements?.filterIsInstance<MeshElement.Vertex>()?.firstOrNull()?.index
                topology("insert_connected", picked = setOf(startV), anchors = listOf(restPt), select = newV?.let(::setOf))
                if (newV != null) {
                    meshAddChainVertex = if (shift) startV else newV
                    meshAddChainDrawableId = t.id
                }
            }
        }
    }

    private fun pressMeshDelete(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) {
        val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh ?: return
        if (meshDeleteSubTool == MeshDeleteSubTool.ERASER) {
            targetAtPress = t; original = model; dragging = true; meshErasing = true
            val r = (radius * viewport.scale).toFloat()
            val pts = screen(t.geometry.points, t, viewport)
            meshEraserVertices = pts.indices.filterTo(LinkedHashSet()) { (pts[it] - pos).getDistance() <= r }
            val roles = MeshMeshingOps.classifyEdges(mesh.indices, mesh.meshing)
            meshEraserEdges = edgesWithin(pos, pos, t, viewport).filterTo(LinkedHashSet()) { e ->
                val role = roles[e]
                role == MeshEdgeRole.USER || role == MeshEdgeRole.SUPPORT || role == MeshEdgeRole.BOUNDARY
            }
            return
        }
        val spot = pointSpot(pos, t, viewport)
        meshDeletePressPos = pos
        meshDeleteClickPending = true
        meshDeletePressVertex = (spot as? PointSpot.Vertex)?.index
        meshDeletePressEdge = (spot as? PointSpot.Edge)?.edge
        targetAtPress = t; original = model; dragging = true
    }

    private fun releaseMeshDelete(viewport: CanvasViewport) {
        val t = targetAtPress ?: target()
        if (meshErasing) {
            meshErasing = false; dragging = false
            val verts = meshEraserVertices
            val edges = meshEraserEdges
            meshEraserVertices = emptySet(); meshEraserEdges = emptySet()
            targetAtPress = null; original = null
            if (t == null || !editable) return
            if (verts.isNotEmpty()) topology("delete", picked = verts)
            else if (edges.isNotEmpty()) topology("release_edges", picked = emptySet(), edges = edges)
            return
        }
        if (meshDeleteClickPending) {
            meshDeleteClickPending = false; dragging = false
            val v = meshDeletePressVertex
            val e = meshDeletePressEdge
            val pressPos = meshDeletePressPos
            val movedTooFar = (cursor?.let { (it - pressPos).getDistance() > 3f } ?: false)
            meshDeletePressVertex = null; meshDeletePressEdge = null
            targetAtPress = null; original = null
            if (movedTooFar || t == null || t.kind != "mesh" || !editable) return
            val twin = if (pointMirror) pointSpot(mirrored(pressPos, t, viewport), t, viewport) else null
            when {
                v != null -> {
                    val removed = setOf(v) + setOfNotNull((twin as? PointSpot.Vertex)?.index)
                    topology("delete", picked = removed)
                }
                e != null -> {
                    val released = setOf(e) + setOfNotNull((twin as? PointSpot.Edge)?.edge)
                    topology("release_edges", picked = emptySet(), edges = released)
                }
            }
        }
    }

    /** Deletes what the selection holds in Edit mode: the selected edges in edge mode, otherwise the selected vertices. */
    fun deleteMeshSelection() {
        if (elementMode == 1 && selectedEdges.isNotEmpty()) topology("delete_edges", picked = emptySet(), edges = selectedEdges)
        else topology("delete")
    }

    /** Selects the target mesh's outline vertices, or with [inner] every vertex off the outline. */
    fun selectOutline(inner: Boolean = false) {
        val t = target()?.takeIf { it.kind == "mesh" } ?: return
        val outline = MeshManualOps.outlineVertices(t.indices)
        vertices = if (inner) (0 until t.geometry.base.size / 2).filterTo(LinkedHashSet()) { it !in outline } else outline
        selectedEdges = emptySet(); selectedFaces = emptySet()
    }

    /** Commits the knife polyline. All or nothing - see [MeshRefinementOps.knifeCut]. */
    fun finishKnife() {
        val t = target() ?: return
        val input = knifeInput ?: return
        if (!editable || t.kind != "mesh" || t.id != knifeDrawableId || input.targetId != t.id || input.inputs.size < 2) return
        val anchors = input.inputs
        // The anchors were resolved against the mesh the first click saw, so the cut is built on that one too.
        val mesh = input.model.rig.puppet.drawables.firstOrNull { it.id.raw == t.id }?.mesh
        val outcome = mesh?.let { runCatching { CanvasTopology.build(it, "knife", emptySet(), anchors) }.getOrNull() }
        if (outcome == null) {
            error = tr("editor.knifeCannotConnect")
            return
        }
        commitInput(input, listOf(buildJsonObject {
            put("op", "canvas_topology"); put("id", t.id); put("action", "knife")
            put("vertices", JsonArray(emptyList()))
            put("anchors", CanvasTopology.encodeAnchors(anchors))
        })) {
            if (knifeInput === input) knifeInput = null
            knifeDraft = emptyList()
            vertices = CanvasTopology.selectedVertices(outcome)
            selectedEdges = emptySet(); selectedFaces = emptySet()
            topologyFills = null
        }
    }

    /**
     * Resolve both hover and press through the same screen-space snap, then store mesh-space anchors.
     *
     * Snapping is not optional: a vertex within [knifeSnapRadius] wins, then an edge, and anything further
     * away lands as a new free point. Edges take the point on them under the pointer - never their midpoint.
     * [bypass] is the Shift escape hatch, for the free point that has to sit on top of a vertex.
     */
    private fun knifeAnchor(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, bypass: Boolean = false): MeshRefinementOps.KnifeAnchor {
        val points = screen(t.geometry.points, t, viewport)
        knifeSnapKind = null
        knifeHover = pos
        if (!bypass) {
            val nearest = points.indices.minByOrNull { (points[it] - pos).getDistance() }
            if (nearest != null && (points[nearest] - pos).getDistance() <= knifeSnapRadius) {
                knifeHover = points[nearest]; knifeSnapKind = "vertex"
                return MeshRefinementOps.KnifeAnchor.AtVertex(nearest)
            }
            val edge = MeshTopology.uniqueEdges(t.indices).map { edge ->
                val a = points[edge.endpointLow]; val b = points[edge.endpointHigh]
                val fraction = CanvasGestureGeometry.project(pos, a, b)
                Triple(edge, fraction, a + (b - a) * fraction)
            }.minByOrNull { (it.third - pos).getDistance() }
            if (edge != null && (edge.third - pos).getDistance() <= knifeSnapRadius) {
                knifeHover = edge.third; knifeSnapKind = "edge"
                val a = edge.first.endpointLow * 2; val b = edge.first.endpointHigh * 2
                val geometry = t.geometry.base
                // Journal anchors are in rest-mesh space, even while a parameter pose is displayed.
                return MeshRefinementOps.KnifeAnchor.AtPoint(
                    geometry[a] + (geometry[b] - geometry[a]) * edge.second,
                    geometry[a + 1] + (geometry[b + 1] - geometry[a + 1]) * edge.second)
            }
        }
        val (x, y) = local(pos, t, viewport)
        val rest = runCatching {
            DeformPathTools.bind(t.geometry.points, t.indices, x, y).position(t.geometry.base)
        }.getOrElse { x to y }
        return MeshRefinementOps.KnifeAnchor.AtPoint(rest.first, rest.second)
    }

    fun knifeAnchorScreen(anchor: MeshRefinementOps.KnifeAnchor, t: CanvasTarget, viewport: CanvasViewport): Offset? =
        when (anchor) {
            is MeshRefinementOps.KnifeAnchor.AtVertex -> screen(t.geometry.points, t, viewport).getOrNull(anchor.index)
            is MeshRefinementOps.KnifeAnchor.AtPoint -> {
                val posed = runCatching {
                    DeformPathTools.bind(t.geometry.base, t.indices, anchor.x, anchor.y).position(t.geometry.points)
                }.getOrElse { anchor.x to anchor.y }
                screen(floatArrayOf(posed.first, posed.second), t, viewport).firstOrNull()
            }
        }

    /** The target's vertices inside the brush radius, in screen space. */
    private fun edgesWithin(start: Offset, end: Offset, t: CanvasTarget, viewport: CanvasViewport): Set<MeshElement.Edge> {
        val r = (radius * viewport.scale).toFloat()
        val points = screen(t.geometry.points, t, viewport)
        return MeshTopology.uniqueEdges(t.indices).filterTo(LinkedHashSet()) { edge ->
            CanvasGestureGeometry.segmentDistance(start, end, points[edge.endpointLow], points[edge.endpointHigh]) <= r
        }
    }

    fun finishPath() {
        val t = target() ?: return
        if (draft.size < 2 || t.kind != "mesh") return
        val input = pathInput ?: return
        val frame = input.frame
        try {
            val previous = input.model.rig.puppet.deformPaths.firstOrNull { it.id == draftPathId }
            val points = input.inputs.mapIndexed { i, p -> DeformPathTools.bind(frame.geometry.points, frame.indices, p.first, p.second, previous?.points?.getOrNull(i)?.corner ?: false) }
            val path = previous?.copy(points = points, closed = if (previous.closed) previous.closed else pathClosed)
                ?: DeformPath(
                    StableIds.fresh(StableIds.stem("path_", frame.id, input.inputs)) { id -> input.model.rig.puppet.deformPaths.any { it.id == id } },
                    DrawableId(frame.id),
                    points,
                    pathWidth,
                    hardness = pathHardness,
                    closed = pathClosed && points.size >= 3,
                    editLevel = pathLevel,
                )
            commitInput(input, listOf(SceneCommandApplier.encodeDeformPath(path))) {
                if (pathInput === input) pathInput = null
                activePath = path.id; drawingPath = false; draft = emptyList()
                placement = null
                // After binding, enter EDIT so dragging control points rebinds without deforming.
                createSessionReturnMode = null
                hierarchyMode = EditHierarchyMode.EDIT
                tool = CanvasTool.SELECT
                pathClosed = false
                clearHover()
            }
        } catch (e: Exception) { error = e.message }
    }

    fun changePath(update: (DeformPath) -> DeformPath) {
        try { selectedPath()?.let { gestureState = null; commit(SceneCommandApplier.encodeDeformPath(update(it))) } }
        catch (failure: IllegalArgumentException) { error = failure.message }
    }

    fun extendPath() {
        val t = target() ?: return; val path = selectedPath() ?: return
        if (path.closed) return
        draft = DeformPathTools.positions(path, t.geometry.points); draftPathId = path.id; drawingPath = true; tool = CanvasTool.CREATE_DEFORM_PATH
        pathInput = startInput(t.id, t, draft)
    }

    fun preciseTransform(vp: CanvasViewport? = null, first: Float, second: Float = 0f, scaleMode: Boolean = false, rotateMode: Boolean = false) {
        if (!editable) return
        val viewport = vp ?: this.viewport ?: return
        val targets = transformTargets(model)
        val indexSets = targets.map { gestureIndices(it) }
        val chosen = targets.flatMapIndexed { k, item -> screen(item.geometry.points, item, viewport).filterIndexed { i, _ -> i in indexSets[k] } }
        if (chosen.isEmpty()) return
        // The same anchor the transform box uses, so the panel and a canvas drag turn and scale about one point.
        // A rotation deformer is the exception: it turns about its origin, which is its first axis point.
        val center = when {
            targets.size == 1 && targets[0].kind == "rotation" -> screen(targets[0].geometry.points, targets[0], viewport)[0]
            else -> currentAnchor()?.let { uv -> selectionFrame(viewport)?.withAnchor(uv)?.anchor } ?: selectionPivot(chosen)
        }
        val worlds = targets.map { it.mapping.localToWorld(it.geometry.points) }
        val movedSets = targets.mapIndexed { itemIndex, item ->
            val indices = indexSets[itemIndex]
            val world = worlds[itemIndex]
            screen(item.geometry.points, item, viewport).forEachIndexed { i, p ->
                if (i in indices) {
                    val d = p - center
                    val destination = when {
                        rotateMode -> { val a = first * PI.toFloat() / 180f; center + Offset(d.x * cos(a) - d.y * sin(a), d.x * sin(a) + d.y * cos(a)) }
                        scaleMode -> center + d * (first / 100f).coerceAtLeast(0.001f)
                        else -> p + Offset(first, second) * viewport.scale.toFloat()
                    }
                    world[i * 2] = ((destination.x - viewport.offsetX) / viewport.scale).toFloat()
                    world[i * 2 + 1] = -((destination.y - viewport.offsetY) / viewport.scale).toFloat()
                }
            }
            indices.toHashSet()
        }
        if (editsMeshGeometry()) keepWeldsTogether(targets, worlds, movedSets)
        val commands = targets.mapIndexed { itemIndex, item ->
            geometryCommand(item, item.mapping.worldToLocal(worlds[itemIndex], item.geometry.points, movedSets[itemIndex]))
        }
        gestureState = null; commitBatch(commands)
    }

    fun deletePathPoint() {
        val p = selectedPath() ?: return
        if (pathPoint >= 0 && p.points.size > 2) changePath { it.copy(points = it.points.filterIndexed { i, _ -> i != pathPoint }) }
        else { gestureState = null; commit(buildJsonObject { put("op", "path_delete"); put("id", p.id) }); activePath = null }
        pathPoint = -1
    }

    fun selectAll(invert: Boolean = false) {
        // Paint selects pixels: Ctrl+A takes the whole layer, Ctrl+I turns the selection inside out.
        if (hierarchyMode == EditHierarchyMode.PAINT) {
            if (invert) invertPaintSelection() else selectAllPaint()
            return
        }
        if (objectMode) {
            objects = state.effectiveVisibleLayerIds.filter { (!invert || it !in objects) && target(model, it, null) != null }.toSet()
            selectLayer(objects.lastOrNull())
        } else if (editsMeshes()) {
            val all = editMeshTargets().associate { t ->
                t.id to (0 until t.count).filterTo(LinkedHashSet()) { !invert || it !in selection[t.id].orEmpty() }
            }
            selection = weldGroups().expand(all).filterValues { it.isNotEmpty() }
        } else target()?.let { t ->
            if (pointElementModes() && t.kind == "mesh" && elementMode == 1) {
                selectedEdges = MeshTopology.uniqueEdges(t.indices).filterTo(LinkedHashSet()) { !invert || it !in selectedEdges }
                vertices = selectedEdges.flatMapTo(LinkedHashSet()) { listOf(it.endpointLow, it.endpointHigh) }
            } else if (pointElementModes() && t.kind == "mesh" && elementMode == 2) {
                selectedFaces = (0 until t.indices.size / 3).filterTo(LinkedHashSet()) { !invert || it !in selectedFaces }
                vertices = selectedFaces.flatMapTo(LinkedHashSet()) { MeshTopology.verticesOfTriangle(t.indices, it) }
            } else {
                vertices = (0 until t.count).filter { !invert || it !in vertices }.toSet()
            }
        }
    }

    fun selectLinked() {
        if (editsMeshes()) {
            // Linked reaches across glue: a glued point joins the pieces of both meshes it sits on.
            val targets = editMeshTargets().associateBy { it.id }
            val adjacency = targets.mapValues { (_, t) -> MeshTopology.buildVertexAdjacency(t.count, t.indices) }
            var current = weldGroups().expand(selection)
            while (true) {
                val grown = current.mapValues { (id, set) ->
                    val links = adjacency[id] ?: return@mapValues set
                    set.flatMapTo(LinkedHashSet()) { MeshTopology.connectedVertices(links, it) }
                }
                val next = weldGroups().expand(grown)
                if (next == current) break
                current = next
            }
            selection = current.filterValues { it.isNotEmpty() }
            return
        }
        val t = target() ?: return; if (t.indices.isEmpty()) return
        val adjacency = MeshTopology.buildVertexAdjacency(t.count, t.indices)
        vertices = vertices.flatMap { MeshTopology.connectedVertices(adjacency, it) }.toSet()
    }

    /** The interior tool's handles, guides and the line being drawn. */
    val interiorTool = InteriorCanvasTool(this)

    /** The feature tool's handles on the fitted eyes, brows and mouth. */
    val featureTool = FeatureCanvasTool(this)

    /** The simulation obstacle tool: capsule colliders riding non-target meshes. */
    val simObstacleTool = io.github.psd2live.ui.simulation.SimulationObstacleTool(this)

    /** Esc with the simulation obstacle tool: cancels an in-progress drag without committing, or clears selection. */
    fun cancelSimObstacle(): Boolean = simObstacleTool.cancel().also { if (it) dragging = false }

    /** Paints per-vertex cloth/hair collision behavior (solid, directed keep-out edge, or free overlap/opening). */
    val simCollisionPaintTool = io.github.psd2live.ui.simulation.SimulationCollisionPaintTool(this)

    /** Esc with the collision paint brush: cancels an active stroke without committing. */
    fun cancelSimCollisionPaint(): Boolean = simCollisionPaintTool.cancel().also { if (it) dragging = false }

    /** The simulation texture-direction brush: paints cloth grain axes per triangle. */
    val simTextureDirectionTool = io.github.psd2live.ui.simulation.SimulationTextureDirectionTool(this)

    /** Esc with the texture-direction brush: cancels an active stroke without committing. */
    fun cancelSimTextureDirection(): Boolean = simTextureDirectionTool.cancel().also { if (it) dragging = false }

    /** Esc with the feature tool: drops the handle held, leaving its move as it was. */
    fun cancelFeature(): Boolean = featureTool.cancel().also { if (it) dragging = false }

    /** Esc with the interior tool: its own gesture steps back first, without ending the audition the way [cancel] does. */
    fun cancelInterior(): Boolean = interiorTool.cancel().also { if (it) dragging = false }

    /** The swing handle under a drag; the swing session itself lives on the view model. */
    var swingHandle by mutableStateOf<io.github.psd2live.core.SwingGizmo.Handle?>(null)
        private set

    /** The swing handle under the pointer; drives handle highlight and cursor without Compose Snapshot churn. */
    @Volatile private var swingHoverBacking: io.github.psd2live.core.SwingGizmo.Handle? = null
    var swingHover: io.github.psd2live.core.SwingGizmo.Handle?
        get() { flushPendingHover(); return swingHoverBacking }
        private set(value) { if (swingHoverBacking != value) { swingHoverBacking = value; notifyOverlayDraw() } }

    /** Whether a swing handle is being dragged; its preview updates must not read as the document changing. */
    val swingDragging: Boolean get() = swingHandle != null

    /** A canvas-pixel point (Y down, as the deformer cascade outputs) on screen. */
    fun swingScreen(point: Pair<Float, Float>, viewport: CanvasViewport) =
        Offset(viewport.x(point.first).toFloat(), (viewport.offsetY + point.second * viewport.scale).toFloat())

    /** The swing handles on screen, in hit priority: the tip, middle and corners sit above the pivots. */
    fun swingHandles(viewport: CanvasViewport): List<Pair<io.github.psd2live.core.SwingGizmo.Handle, Offset>> {
        val gizmo = viewModel.swingSession?.gizmo ?: return emptyList()
        return gizmo.handles().entries.sortedBy { if (it.key.name.startsWith("PIVOT")) 1 else 0 }
            .map { it.key to swingScreen(it.value, viewport) }
    }

    private fun hitSwingHandle(pos: Offset, viewport: CanvasViewport) =
        swingHandles(viewport).firstOrNull { (it.second - pos).getDistance() <= 10f }?.first

    private fun dragSwing(handle: io.github.psd2live.core.SwingGizmo.Handle, pos: Offset, viewport: CanvasViewport) {
        val gizmo = viewModel.swingSession?.gizmo ?: return
        viewModel.updateSwingSettings(gizmo.drag(handle, viewport.canvasX(pos.x) to viewport.canvasY(pos.y)))
    }

    /** The selection as swing targets: its meshes and Warps. */
    fun swingTargets(): List<String> {
        val t = target() ?: return emptyList()
        return objects.mapNotNull { target(model, it, null) }.ifEmpty { listOf(t) }
            .filter { it.kind == "mesh" || it.kind == "warp" }.map { it.id }.distinct()
    }

    /**
     * After a successful Warp/Rotation create: select the new deformer and either stay armed
     * (sequential) or restore the mode the create session started from.
     */
    private fun finishCreateSession(newDeformerId: String) {
        selection = emptyMap()
        selectDeformer(newDeformerId)
        if (sequentialCreate) {
            // Stay on the create tool; keep return mode for a later exit.
            return
        }
        val returnMode = createSessionReturnMode
        createSessionReturnMode = null
        if (returnMode != null && returnMode != hierarchyMode && returnMode != EditHierarchyMode.PAINT) {
            deferredMode = null
            hierarchyMode = returnMode
            if (returnMode == EditHierarchyMode.DEFORM) {
                if (2 in editLevels) ensureBezierState()
            }
        }
        tool = CanvasTool.SELECT
        clearHover()
    }

    /** True when the selection's shared parent is already a Warp (grid density is parent-aligned). */
    fun warpCreateParentIsWarp(): Boolean {
        val meshes = selectedCreateMeshIds()
        if (meshes.isEmpty()) return false
        val parents = model.drawables.filter { it.id.raw in meshes }.map { it.parentDeformerId }.distinct()
        if (parents.size != 1) return false
        val parent = parents.first() ?: return false
        return model.deformers.any { it.id == parent && it is Deformer.Warp }
    }

    /** Deformer and drawable ids affected by the current rotation create (scope preview). */
    fun rotationScopeIds(): Pair<Set<String>, Set<String>> {
        val place = placement?.takeIf { it.kind == CreatePlacementKind.ROTATION }
        if (place != null) {
            return when {
                place.anchorKind == "deformer" -> {
                    val under = mutableSetOf(place.anchorId)
                    val byParent = model.deformers.groupBy { it.parent?.raw }
                    val stack = ArrayDeque(listOf(place.anchorId))
                    while (stack.isNotEmpty()) {
                        val id = stack.removeFirst()
                        byParent[id].orEmpty().forEach { child ->
                            if (under.add(child.id.raw)) stack.add(child.id.raw)
                        }
                    }
                    under to model.drawables.filter { it.parentDeformerId?.raw in under }.map { it.id.raw }.toSet()
                }
                else -> emptySet<String>() to place.meshIds.toSet()
            }
        }
        val selected = selectedCreateMeshIds()
        if (selected.isEmpty()) return emptySet<String>() to emptySet()
        return emptySet<String>() to selected
    }

    private fun selectedCreateMeshIds(): Set<String> {
        val fromObjects = objects.mapNotNull { target(model, it, null)?.takeIf { t -> t.kind == "mesh" }?.id }
        if (fromObjects.isNotEmpty()) return fromObjects.toSet()
        return listOfNotNull(target()?.takeIf { it.kind == "mesh" }?.id).toSet()
    }

    /** Drawable ids of the selected art meshes, in the order they were selected. */
    fun selectedMeshIds(): List<String> {
        val ordered = LinkedHashSet(objects)
        state.selectedLayerId?.let(ordered::add)
        return ordered.mapNotNull { meshDrawableId(it) }.distinct()
    }

    private fun meshDrawableId(layerOrDrawableId: String): String? {
        val puppet = preview ?: editSource ?: return null
        val rig = state.previewModel?.rig ?: return null
        val byLayer = puppet.drawables.firstOrNull { rig.ownLayerIdByDrawableId[it.id.raw] == layerOrDrawableId && it.mesh != null }
        if (byLayer != null) return byLayer.id.raw
        return puppet.drawables.firstOrNull { it.id.raw == layerOrDrawableId && it.mesh != null }?.id?.raw
    }

    // ---- The Edit session: every selected mesh is edited at once ----

    /**
     * The meshes Edit / Simulate / Element Focus is editing: every selected layer that resolves to a mesh,
     * primary included, in selection order. Empty outside those modes, and when the primary target is a deformer.
     */
    fun editMeshTargets(source: PuppetModel? = preview ?: editSource): List<CanvasTarget> {
        if (hierarchyMode != EditHierarchyMode.EDIT && hierarchyMode != EditHierarchyMode.SIMULATE && !inElementFocus) return emptyList()
        val primary = target(source) ?: return emptyList()
        if (primary.kind != "mesh") return emptyList()
        val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
        val found = layers.mapNotNull { layer -> target(source, layer, null)?.takeIf { it.kind == "mesh" } }.distinctBy { it.id }
        return found.ifEmpty { listOf(primary) }
    }

    /** Active layer IDs currently in the ArtMesh edit set (empty when a deformer is the active target). */
    internal fun activeEditMeshLayerIds(): LinkedHashSet<String> {
        if (state.selectedDeformerId != null) return LinkedHashSet()
        return LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
    }

    /** Topmost non-edited ArtMesh under [pos], or null. */
    private fun hoveredOtherArtMeshLayer(pos: Offset, viewport: CanvasViewport): String? {
        val editedLayers = activeEditMeshLayerIds()
        val topLayer = layerCandidates(pos, viewport).firstOrNull() ?: return null
        if (topLayer in editedLayers && state.selectedDeformerId == null) return null
        return topLayer.takeIf { target(model, it, null)?.kind == "mesh" }
    }

    /**
     * True when [pos] is genuinely over empty canvas — hitting no ArtMesh, no deformer badge/outline,
     * and (when a Warp Deformer is focused) outside that warp's screen-space bounds.
     */
    private fun isEmptyCanvasAt(pos: Offset, viewport: CanvasViewport): Boolean {
        if (layerCandidates(pos, viewport).isNotEmpty()) return false
        if (deformerHitAt(pos, viewport) != null) return false
        val current = target()
        if (current != null && current.kind == "warp") {
            val pts = screen(current.geometry.points, current, viewport)
            if (pts.isNotEmpty()) {
                var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
                var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
                for (p in pts) {
                    if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
                    if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
                }
                if (pos.x in (minX - 8f)..(maxX + 8f) && pos.y in (minY - 8f)..(maxY + 8f)) return false
            }
        }
        return true
    }

    /**
     * Unified single-click empty-canvas escalation shared by Select and Deform Brush tools:
     * - Level 2 (Element Focus in DEFORM, or EDIT mesh mode) -> exit back to Level 1 (DEFORM Object Focus).
     * - Level 1 (Object Focus) -> clear active object/deformer selection.
     */
    private fun applyEmptyCanvasClick() {
        when {
            inElementFocus -> exitElementFocus()
            hierarchyMode == EditHierarchyMode.EDIT -> setHierarchyMode(EditHierarchyMode.DEFORM)
            inObjectFocus -> {
                deselectSkeleton()
                selection = emptyMap()
                selectedEdges = emptySet()
                selectedFaces = emptySet()
                activePath = null
                pathPoint = -1
                pathDragging = false
                frameAngle = 0f
                transformAnchor = null
                objects = emptySet()
                selectLayer(null)
                selectDeformer(null)
                hoveredPick = null
                notifyOverlayDraw()
            }
        }
    }

    /**
     * Resolves whether a press with a deform/weight brush landed on empty canvas (to exit edit mode or
     * clear Level-1 selection on short click) or on another ArtMesh (or an already-selected ArtMesh under
     * Alt when >1 mesh is active). Deferred until pointer release: a quick short-click executes the pick,
     * while holding longer than [BRUSH_CLICK_MAX_MS] or dragging past [EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX]
     * keeps sculpting the current target(s) without switching or exiting.
     */
    private fun resolvePendingBrushArtMeshPick(
        pos: Offset,
        viewport: CanvasViewport,
        shift: Boolean,
        alt: Boolean,
        ctrl: Boolean,
    ): PendingEditObjectPick? {
        if (ctrl) return null
        val isDeformBrush = tool in DEFORM_BRUSH_TOOLS && !(tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN)
        val isWeightBrush = hierarchyMode == EditHierarchyMode.SIMULATE && tool in WEIGHT_TOOLS
        if (!isDeformBrush && !isWeightBrush) return null
        val now = gestureClockMs()
        val candidates = layerCandidates(pos, viewport)
        if (candidates.isEmpty()) {
            return if (isDeformBrush && !shift && !alt && isEmptyCanvasAt(pos, viewport)) {
                PendingEditObjectPick(layerId = null, shift = false, alt = false, startPos = pos, pressedAtMs = now)
            } else null
        }
        val editedLayers = activeEditMeshLayerIds()
        val topLayer = candidates.first()
        val topIsMesh = target(model, topLayer, null)?.kind == "mesh"

        // Shift + Click: add another ArtMesh to the active brush edit set in-place.
        if (shift && !alt) {
            return if (topIsMesh && (topLayer !in editedLayers || state.selectedDeformerId != null)) {
                PendingEditObjectPick(topLayer, shift = true, alt = false, startPos = pos, pressedAtMs = now)
            } else null
        }

        // Alt + Click: remove an already-edited ArtMesh when >1 mesh is in the active set.
        if (alt && !shift) {
            if (editedLayers.size > 1) {
                val toRemove = candidates.firstOrNull { it in editedLayers }
                if (toRemove != null) {
                    return PendingEditObjectPick(toRemove, shift = false, alt = true, startPos = pos, pressedAtMs = now)
                }
            }
            return null
        }

        // Plain Click: switch to a different ArtMesh in-place without leaving brush mode.
        if (!shift && !alt && topIsMesh && (topLayer !in editedLayers || state.selectedDeformerId != null)) {
            return PendingEditObjectPick(topLayer, shift = false, alt = false, startPos = pos, pressedAtMs = now)
        }
        return null
    }

    /** Executes a deferred short-click ArtMesh or empty-canvas pick for brush tools. */
    private fun applyPendingBrushArtMeshPick(pending: PendingEditObjectPick) {
        val layerId = pending.layerId
        if (layerId == null) {
            applyEmptyCanvasClick()
            return
        }
        val editedLayers = activeEditMeshLayerIds()
        when {
            pending.shift && !pending.alt -> {
                if (layerId !in editedLayers || state.selectedDeformerId != null) {
                    deselectSkeleton()
                    objects = if (editedLayers.isEmpty()) setOf(layerId) else editedLayers + layerId
                    hoveredPick = null
                    notifyOverlayDraw()
                }
            }
            pending.alt && !pending.shift -> {
                if (editedLayers.size > 1 && layerId in editedLayers) {
                    val removedDrawableId = target(model, layerId, null)?.id
                    if (removedDrawableId != null && removedDrawableId in selection) {
                        selection = selection - removedDrawableId
                    }
                    if (state.selectedLayerId == layerId) {
                        selectedEdges = emptySet()
                        selectedFaces = emptySet()
                        activePath = null
                        pathPoint = -1
                        pathDragging = false
                    }
                    objects = editedLayers - layerId
                    hoveredPick = null
                    notifyOverlayDraw()
                }
            }
            !pending.shift && !pending.alt -> {
                if (layerId !in editedLayers || state.selectedDeformerId != null) {
                    deselectSkeleton()
                    selection = emptyMap()
                    selectedEdges = emptySet()
                    selectedFaces = emptySet()
                    activePath = null
                    pathPoint = -1
                    pathDragging = false
                    frameAngle = 0f
                    transformAnchor = null
                    objects = setOf(layerId)
                    hoveredPick = null
                    notifyOverlayDraw()
                }
            }
        }
    }

    /** Starts a deform brush stroke that was deferred while testing for a short-click ArtMesh switch. */
    private fun startDeferredDeformStroke(
        startPos: Offset,
        viewport: CanvasViewport,
        shift: Boolean,
        alt: Boolean,
        ctrl: Boolean,
    ): Boolean {
        val source = editSource ?: run {
            dragging = false; targetAtPress = null; original = null; gestureState = null
            return false
        }
        if (pendingBrushUsesEditMeshes) {
            val targets = editMeshTargets(source)
            if (targets.isEmpty()) {
                dragging = false; targetAtPress = null; original = null; gestureState = null
                return false
            }
            if (isRigMode && snapDeformationToKeys &&
                snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                    if (dragging && tool in DEFORM_BRUSH_TOOLS && meshStroke == null) {
                        val latest = editSource ?: return@snapEditTargetsToNearestKeys
                        try { beginMeshStroke(startPos, viewport, latest) } catch (failure: Exception) {
                            endMeshStroke(); dragging = false; preview = null; gestureState = null
                            targetAtPress = null; original = null; error = failure.message
                        }
                    }
                }
            ) return false
            return try {
                beginMeshStroke(startPos, viewport, source)
                true
            } catch (failure: Exception) {
                endMeshStroke(); dragging = false; preview = null; gestureState = null
                targetAtPress = null; original = null; error = failure.message
                false
            }
        }
        val editTarget = target(source) ?: run {
            dragging = false; targetAtPress = null; original = null; gestureState = null
            return false
        }
        val brushTargets = deformBrushTargets(source).ifEmpty { listOf(editTarget) }
        if (brushTargets.size == 1 && brushTargets[0].kind == "rotation") {
            dragging = false; activeBrushCenter = null; targetAtPress = null; original = null; gestureState = null
            error = io.github.psd2live.i18n.tr("editor.rotationBrush")
            return false
        }
        if (isRigMode && snapDeformationToKeys &&
            snapEditTargetsToNearestKeys(brushTargets.map { it.kind to it.id }) {
                if (dragging && tool in DEFORM_BRUSH_TOOLS && meshStroke == null) {
                    val latest = editSource ?: return@snapEditTargetsToNearestKeys
                    val latestTargets = deformBrushTargets(latest).ifEmpty { listOfNotNull(target(latest)) }
                    if (latestTargets.isEmpty()) return@snapEditTargetsToNearestKeys
                    targetAtPress = latestTargets.first()
                    try { beginDeformStroke(startPos, viewport, latest, latestTargets, latestTargets.size > 1) } catch (failure: Exception) {
                        endMeshStroke(); dragging = false; preview = null; gestureState = null
                        targetAtPress = null; original = null; error = failure.message
                    }
                }
            }
        ) return false
        targetAtPress = brushTargets.first()
        return try {
            beginDeformStroke(startPos, viewport, source, brushTargets, brushTargets.size > 1)
            true
        } catch (failure: Exception) {
            endMeshStroke(); dragging = false; preview = null; gestureState = null
            targetAtPress = null; original = null; error = failure.message
            false
        }
    }

    /**
     * Resolves whether a press in Element Focus or EDIT mode (that missed vertices/edges/faces of
     * the currently edited mesh(es)) landed on another ArtMesh (or an already-edited ArtMesh under
     * Alt when >1 mesh is edited).
     *
     * Does NOT mutate selection on pointer-down: the pick is deferred until pointer-release if the
     * user does not drag past [EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX], so dragging always performs a
     * vertex marquee on the currently edited mesh(es) without switching to background parts.
     */
    private fun resolvePendingInEditArtMeshPick(
        pos: Offset,
        viewport: CanvasViewport,
        shift: Boolean,
        alt: Boolean,
        ctrl: Boolean,
    ): PendingEditObjectPick? {
        if (ctrl || (!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT)) return null
        if (tool != CanvasTool.SELECT && tool != CanvasTool.TRANSFORM) return null
        val candidates = layerCandidates(pos, viewport)
        if (candidates.isEmpty()) {
            return if (!shift && !alt && isEmptyCanvasAt(pos, viewport)) {
                PendingEditObjectPick(layerId = null, shift = false, alt = false, startPos = pos)
            } else null
        }
        val editedLayers = activeEditMeshLayerIds()
        if (editedLayers.isEmpty() || target()?.kind != "mesh") return null
        val topLayer = candidates.first()
        val topIsMesh = target(model, topLayer, null)?.kind == "mesh"

        // Shift + Click: add another ArtMesh to the active edited mesh set in-place.
        if (shift && !alt) {
            return if (topLayer !in editedLayers && topIsMesh) {
                PendingEditObjectPick(topLayer, shift = true, alt = false, startPos = pos)
            } else null
        }

        // Alt + Click: remove an already-edited ArtMesh when >1 mesh is in the edit set.
        if (alt && !shift) {
            if (editedLayers.size > 1) {
                val toRemove = candidates.firstOrNull { it in editedLayers }
                if (toRemove != null) {
                    return PendingEditObjectPick(toRemove, shift = false, alt = true, startPos = pos)
                }
            }
            return null
        }

        // Plain Click: switch to a non-edited ArtMesh in-place without exiting edit mode.
        if (!shift && !alt && topLayer !in editedLayers && topIsMesh) {
            return PendingEditObjectPick(topLayer, shift = false, alt = false, startPos = pos)
        }
        return null
    }

    /** Executes a deferred in-edit ArtMesh or empty-canvas click action on pointer release when no drag occurred. */
    private fun applyPendingInEditArtMeshPick(pending: PendingEditObjectPick) {
        val layerId = pending.layerId
        if (layerId == null) {
            applyEmptyCanvasClick()
            return
        }
        val editedLayers = activeEditMeshLayerIds()
        if (editedLayers.isEmpty() || target()?.kind != "mesh") return
        when {
            pending.shift && !pending.alt -> {
                if (layerId !in editedLayers) {
                    objects = editedLayers + layerId
                    hoveredPick = null
                    notifyOverlayDraw()
                }
            }
            pending.alt && !pending.shift -> {
                if (editedLayers.size > 1 && layerId in editedLayers) {
                    val removedDrawableId = target(model, layerId, null)?.id
                    if (removedDrawableId != null && removedDrawableId in selection) {
                        selection = selection - removedDrawableId
                    }
                    if (state.selectedLayerId == layerId) {
                        selectedEdges = emptySet()
                        selectedFaces = emptySet()
                        activePath = null
                        pathPoint = -1
                        pathDragging = false
                    }
                    objects = editedLayers - layerId
                    hoveredPick = null
                    notifyOverlayDraw()
                }
            }
            !pending.shift && !pending.alt -> {
                if (layerId !in editedLayers) {
                    selection = emptyMap()
                    selectedEdges = emptySet()
                    selectedFaces = emptySet()
                    activePath = null
                    pathPoint = -1
                    pathDragging = false
                    frameAngle = 0f
                    transformAnchor = null
                    objects = setOf(layerId)
                    hoveredPick = null
                    notifyOverlayDraw()
                }
            }
        }
    }

    /**
     * Whether the point tools act on the whole edit set. Edge and face modes stay on the primary mesh:
     * an edge or a face never spans two meshes.
     */
    fun editsMeshes(): Boolean =
        (hierarchyMode == EditHierarchyMode.EDIT || (inElementFocus && objects.size > 1)) && elementMode == 0 && target()?.kind == "mesh"

    /**
     * Whether a gesture edits rest meshes, whatever the element mode. Every such gesture moves a glued
     * point as the one point it is: edge and face picks stay on the primary mesh, but what they move
     * still carries the glued partners along.
     */
    private fun editsMeshGeometry(): Boolean =
        hierarchyMode == EditHierarchyMode.EDIT && target()?.kind == "mesh"

    /** A mesh target for [drawableId], edited set or not; null when it is hidden or has no mesh. */
    private fun meshTarget(source: PuppetModel?, drawableId: String): CanvasTarget? {
        val layer = layerIdForDrawable(drawableId) ?: return null
        return target(source, layer, null)?.takeIf { it.kind == "mesh" && it.id == drawableId }
    }

    private var weldSource: List<io.github.psd2live.rig.model.Glue>? = null
    private var weldCached = WeldGroups.EMPTY

    /** The model's glued points, one group per point. */
    fun weldGroups(): WeldGroups {
        val source = preview ?: editSource ?: return WeldGroups.EMPTY
        if (weldSource !== source.glues) {
            val counts = source.drawables.associate { it.id.raw to (it.mesh?.vertexCount ?: 0) }
            weldCached = WeldGroups.of(source.glues) { it.index in 0 until (counts[it.mesh] ?: 0) }
            weldSource = source.glues
        }
        return weldCached
    }

    /** [found] merged into the selection the way a click or a marquee merges it, glued points whole. */
    private fun mergedSelection(found: Map<String, Set<Int>>, add: Boolean, subtract: Boolean): Map<String, Set<Int>> {
        val welds = weldGroups()
        val grown = welds.expand(found)
        val next = when {
            subtract -> selection.mapValues { (id, set) -> set - grown[id].orEmpty() }
            add -> (selection.keys + grown.keys).associateWith { selection[it].orEmpty() + grown[it].orEmpty() }
            else -> grown
        }
        return welds.expand(next).filterValues { it.isNotEmpty() }
    }

    /** The screen points of every edited mesh, keyed by drawable id, for picking and marquees. */
    private fun editScreens(viewport: CanvasViewport): List<Pair<CanvasTarget, List<Offset>>> =
        editMeshTargets().map { it to screen(it.geometry.points, it, viewport) }

    /** The edited vertex nearest [pos] within [reach] screen pixels. The primary mesh wins a tie. */
    private fun pickEditVertex(pos: Offset, viewport: CanvasViewport, reach: Float = 10f): MeshVertex? {
        val primary = target()?.id
        val nearest = editScreens(viewport).mapNotNull { (t, points) ->
            points.indices.minByOrNull { (points[it] - pos).getDistance() }
                ?.let { i -> Triple(t.id, i, (points[i] - pos).getDistance()) }
                ?.takeIf { it.third <= reach }
        }
        val closest = nearest.minByOrNull { it.third } ?: return null
        // Overlapping meshes put points on top of each other; the one on the primary mesh wins a near tie.
        val chosen = nearest.firstOrNull { it.first == primary && it.third <= closest.third + 0.5f } ?: closest
        return MeshVertex(chosen.first, chosen.second)
    }

    /** Every edited vertex whose screen point [inside] accepts, per mesh. */
    private fun editVerticesWhere(viewport: CanvasViewport, inside: (Offset) -> Boolean): Map<String, Set<Int>> =
        editScreens(viewport).associate { (t, points) -> t.id to points.indices.filterTo(LinkedHashSet()) { inside(points[it]) } }
            .filterValues { it.isNotEmpty() }

    /**
     * Moves the primary to [drawableId]'s layer within the same edit set. The vertex selection stays: the
     * set did not change, only which mesh the single-mesh tools (knife, paths, edges) act on.
     */
    private fun makePrimary(drawableId: String) {
        val layer = layerIdForDrawable(drawableId) ?: return
        if (state.selectedLayerId == layer || layer !in objects) return
        viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) { it.copy(selectedLayerId = layer) }
    }

    /** The glued point [vertex] belongs to is hovered, picked and moved as one. */
    @Volatile private var hoveredMeshVertexBacking: MeshVertex? = null
    var hoveredMeshVertex: MeshVertex?
        get() { flushPendingHover(); return hoveredMeshVertexBacking }
        set(value) { if (hoveredMeshVertexBacking != value) { hoveredMeshVertexBacking = value; notifyOverlayDraw() } }

    private var meshStroke: CanvasDeformStroke.Session? = null

    /** Live deform-brush weights of each edited mesh, for the overlay's wash. */
    @Volatile private var activeMeshBrushWeightsBacking: Map<String, FloatArray> = emptyMap()
    var activeMeshBrushWeights: Map<String, FloatArray>
        get() = activeMeshBrushWeightsBacking
        set(value) {
            if (activeMeshBrushWeightsBacking !== value && !(activeMeshBrushWeightsBacking.isEmpty() && value.isEmpty())) {
                activeMeshBrushWeightsBacking = value
                notifyOverlayDraw()
            }
        }

    /** Transform selections also include the unselected members of their welded points. */
    private fun strokeTargets(source: PuppetModel?): List<CanvasTarget> {
        val edited = editMeshTargets(source)
        val ids = edited.mapTo(LinkedHashSet()) { it.id }
        val partners = LinkedHashSet<String>()
        for (group in weldGroups().groups) {
            if (group.none { it.mesh in ids }) continue
            group.forEach { if (it.mesh !in ids) partners += it.mesh }
        }
        return edited + partners.mapNotNull { meshTarget(source, it) }
    }

    private fun keepWeldsTogether(targets: List<CanvasTarget>, worlds: List<FloatArray>, moved: List<MutableSet<Int>>) =
        CanvasDeformStroke.keepWeldsTogether(targets.map { it.id }, targets.map { it.count }, worlds, moved, model.glues)

    /** Freeze canvas pose, destination coordinates and vertex selection independently of the viewport. */
    private fun deformStrokeRequest(source: PuppetModel, targets: List<CanvasTarget>, editedSet: Boolean): CanvasDeformStroke.Request {
        val capturedPose = pose.toMap()
        val selected = editedSet && selection.values.any { it.isNotEmpty() }
        return CanvasDeformStroke.Request(
            CanvasDeformStroke.Action.valueOf(tool.name),
            if (hierarchyMode == EditHierarchyMode.EDIT) CanvasDeformStroke.Mode.EDIT else CanvasDeformStroke.Mode.DEFORM,
            targets.map { target ->
                val geometry = RigGeometryTools.geometry(source, target.kind, target.id, capturedPose)
                val key = canvasDeformationCoordinate(source, geometry.axes, capturedPose, deformationParameters)
                val allowed = if (editedSet) (if (selected) selection[target.id].orEmpty().toSet() else null)
                    else vertices.takeIf { it.isNotEmpty() }?.toSet()
                CanvasDeformStroke.Target(target.kind, target.id, key, allowed)
            }, capturedPose, weightTip(), strength, connectedOnly, shrinkAtPress)
    }

    /** All mesh targets that a deform brush (`BRUSH`, `SMOOTH`, `INFLATE`) acts on simultaneously. */
    internal fun deformBrushTargets(source: PuppetModel = preview ?: editSource ?: model): List<CanvasTarget> {
        if (editsMeshes()) return editMeshTargets(source)
        if (isRigMode && state.selectedDeformerId == null && objects.size > 1) {
            val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
            val multi = layers.mapNotNull { target(source, it, null)?.takeIf { t -> t.kind == "mesh" } }.distinctBy { it.id }
            if (multi.isNotEmpty()) return multi
        }
        return listOfNotNull(target(source)?.takeIf { it.kind != "rotation" })
    }

    fun brushPreviewWeights(viewport: CanvasViewport): Map<String, FloatArray> {
        val center = cursor ?: return emptyMap()
        val source = editSource ?: return emptyMap()
        val targets = deformBrushTargets(source)
        val edited = editsMeshes() || targets.size > 1
        if (targets.isEmpty() || tool !in DEFORM_BRUSH_TOOLS) return emptyMap()
        return try {
            CanvasDeformStroke.begin(source, deformStrokeRequest(source, targets, edited),
                CanvasDeformStroke.Sample(weightCanvasPoint(center, viewport))).weights.mapKeys { it.key.substringAfter(':') }
        } catch (_: IllegalArgumentException) { emptyMap() }
    }

    /** A brush weight [w] as the share of a full dab it is, 0..1, for the reach rings. */
    fun reachShown(w: Float): Float = if (w <= 0.0001f) 0f else if (strength > 0.001f) (w / strength).coerceIn(0f, 1f) else w.coerceIn(0f, 1f)

    private var hoverReachKey: List<Any?>? = null
    private var hoverReach: Map<String, FloatArray> = emptyMap()

    /**
     * What a deform brush pressed at the pointer would move, for the hover preview, by target id: nothing while a
     * stroke is in hand or the tip is being retuned, which show their own. Kept while nothing it reads changes, as
     * the overlay asks on every frame.
     */
    fun brushHoverReach(viewport: CanvasViewport): Map<String, FloatArray> {
        if (tool !in DEFORM_BRUSH_TOOLS || (tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN) || dragging || adjustingBrush || meshStroke != null || cursor == null) return emptyMap()
        val key = listOf(cursor, viewport, editSource, pose, radius, hardness, brushShape, brushAngle,
            brushAspect, brushFalloff, strength, connectedOnly, tool, hierarchyMode, focusLevel, objects, selection, vertices, target()?.id)
        if (key != hoverReachKey) {
            hoverReach = runCatching { brushPreviewWeights(viewport) }.getOrDefault(emptyMap()).filterValues { w -> w.any { it > 0.0001f } }
            hoverReachKey = key
        }
        return hoverReach
    }

    private fun beginDeformStroke(pos: Offset, viewport: CanvasViewport, source: PuppetModel, targets: List<CanvasTarget>, editedSet: Boolean) {
        val session = CanvasDeformStroke.begin(source, deformStrokeRequest(source, targets, editedSet),
            CanvasDeformStroke.Sample(weightCanvasPoint(pos, viewport)))
        meshStroke = session
        activeMeshBrushWeights = if ((editedSet || targets.size > 1) && tool == CanvasTool.BRUSH) session.weights.mapKeys { it.key.substringAfter(':') } else emptyMap()
        activeBrushWeights = if (!editedSet && targets.size == 1 && tool == CanvasTool.BRUSH) session.weights[targets.first().let { "${it.kind}:${it.id}" }] else null
        activeBrushCenter = pos
        original = source
        dragging = true
    }

    private fun beginMeshStroke(pos: Offset, viewport: CanvasViewport, source: PuppetModel) =
        beginDeformStroke(pos, viewport, source, editMeshTargets(source), true)

    private fun moveMeshStroke(pos: Offset, viewport: CanvasViewport, shift: Boolean, ctrl: Boolean) {
        val session = meshStroke ?: return
        preview = session.stepLive(CanvasDeformStroke.Sample(weightCanvasPoint(pos, viewport),
            smooth = session.request.action == CanvasDeformStroke.Action.BRUSH && shift, preserveChildren = ctrl))
        previous = pos
    }

    private fun finishDeformStroke() {
        val session = meshStroke ?: return
        val expected = gestureState
        val changed = moved && session.commands.isNotEmpty() && session.capturedSamples().size > 1
        meshStroke = null; dragging = false; ctrlAtPress = false
        activeMeshBrushWeights = emptyMap(); activeBrushWeights = null; activeBrushCenter = null
        pending = null; pendingObjects = emptyList(); objectTargets = emptyList(); targetAtPress = null; original = null
        if (!changed || expected == null) {
            session.cancel(); preview = null; gestureState = null; endTransformBox()
            return
        }
        val operation = io.github.psd2live.application.WorkspaceCanvasDeformEdits.operation(session, capturedCorrectionMode ?: geometryCorrectionMode, effectiveEditStage)
        busy = true; error = null
        viewModel.saveDocumentEdits(expected, "Deformed canvas geometry", listOf(operation)) { failure ->
            busy = false; preview = null; gestureState = null; error = failure
            if (failure == null) advanceAfterStageCursor()
            endTransformBox()
        }
    }

    private fun endMeshStroke() {
        meshStroke?.cancel(); meshStroke = null
        activeMeshBrushWeights = emptyMap()
    }

    // ─── Inflate/Deflate Fixed-Point Radial Pin (InflateMode.PIN) ───────────────

    fun selectInflateMode(mode: InflateMode) {
        if (inflateMode == mode) return
        if (hasActiveInflatePin) cancelInflatePin()
        inflateMode = mode
        if (mode == InflateMode.PIN) {
            inflatePinRadius = radius.coerceIn(10f, brushSizeLimit)
        }
        notifyOverlayDraw()
    }

    fun updateInflatePinRadius(value: Float) {
        val clamped = value.coerceIn(10f, brushSizeLimit)
        inflatePinRadius = clamped
        radius = clamped
        if (hasActiveInflatePin) updateInflatePinPreview() else notifyOverlayDraw()
    }

    fun updateInflatePinStrength(value: Float) {
        inflatePinStrength = value.coerceIn(-1f, 1f)
        if (hasActiveInflatePin) updateInflatePinPreview() else notifyOverlayDraw()
    }

    fun inflatePinScreenCenter(viewport: CanvasViewport): Offset? {
        val c = inflatePinCenter ?: return null
        return Offset(
            (c.x * viewport.scale + viewport.offsetX).toFloat(),
            (c.y * viewport.scale + viewport.offsetY).toFloat(),
        )
    }

    fun inflatePinStrengthHandleScreen(viewport: CanvasViewport): Offset? {
        val sc = inflatePinScreenCenter(viewport) ?: return null
        val sr = (inflatePinRadius * viewport.scale).toFloat()
        return Offset(sc.x, sc.y - sr)
    }

    internal fun hitTestInflatePinHandle(pos: Offset, viewport: CanvasViewport): InflatePinHandle {
        if (!hasActiveInflatePin) return InflatePinHandle.NONE
        val sc = inflatePinScreenCenter(viewport) ?: return InflatePinHandle.NONE
        val sr = (inflatePinRadius * viewport.scale).toFloat()
        val strengthHandle = Offset(sc.x, sc.y - sr)
        if ((pos - strengthHandle).getDistance() <= 11f) return InflatePinHandle.STRENGTH_HANDLE
        if ((pos - sc).getDistance() <= 10f) return InflatePinHandle.CENTER
        val dist = (pos - sc).getDistance()
        if (abs(dist - sr) <= 9f) return InflatePinHandle.RADIUS_RING
        return InflatePinHandle.NONE
    }

    private fun clearInflatePinState() {
        inflatePinCenter = null
        inflatePinDragHandle = InflatePinHandle.NONE
        hoveredInflatePinHandleBacking = InflatePinHandle.NONE
        inflatePinSource = null
        inflatePinWorkspaceState = null
        inflatePinTargets = emptyList()
        inflatePinPose = emptyMap()
        inflatePinPendingCommands = emptyList()
    }

    private fun plantInflatePin(pos: Offset, viewport: CanvasViewport, alt: Boolean) {
        val source = editSource ?: return
        val targets = deformBrushTargets(source)
        if (targets.isEmpty()) return
        if (targets.size == 1 && targets[0].kind == "rotation") {
            error = io.github.psd2live.i18n.tr("editor.rotationBrush")
            return
        }
        val canvasPoint = weightCanvasPoint(pos, viewport)
        inflatePinSource = source
        inflatePinWorkspaceState = viewModel.currentWorkspaceState()
        inflatePinTargets = targets
        inflatePinPose = pose.toMap()
        inflatePinCenter = Offset(canvasPoint.x, canvasPoint.y)
        inflatePinRadius = radius.coerceIn(10f, brushSizeLimit)
        val sign = if (inflateInvert xor alt) -1f else 1f
        val mag = abs(inflatePinStrength).takeIf { it > 0.05f } ?: 0.35f
        inflatePinStrength = (mag * sign).coerceIn(-1f, 1f)
        inflatePinDragHandle = InflatePinHandle.STRENGTH_HANDLE
        inflatePinDragStartPos = pos
        inflatePinDragStartStrength = inflatePinStrength
        inflatePinDragStartCenter = Offset(canvasPoint.x, canvasPoint.y)
        dragging = true
        updateInflatePinPreview()
    }

    private fun pressInflatePin(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean): Boolean {
        if (hasActiveInflatePin) {
            val handle = hitTestInflatePinHandle(pos, viewport)
            if (handle != InflatePinHandle.NONE) {
                inflatePinDragHandle = handle
                inflatePinDragStartPos = pos
                inflatePinDragStartStrength = inflatePinStrength
                inflatePinDragStartCenter = inflatePinCenter ?: Offset.Zero
                dragging = true
                return true
            }
            if (inflatePinPendingCommands.isEmpty()) {
                cancelInflatePin()
                plantInflatePin(pos, viewport, alt)
            } else {
                confirmInflatePin {
                    plantInflatePin(pos, viewport, alt)
                    dragging = false
                    inflatePinDragHandle = InflatePinHandle.NONE
                }
            }
            return true
        }
        val source = editSource ?: return true
        val targets = deformBrushTargets(source)
        if (targets.isNotEmpty() && isRigMode && snapDeformationToKeys &&
            snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                press(pos, viewport, shift, alt, ctrl)
            }
        ) return true
        plantInflatePin(pos, viewport, alt)
        return true
    }

    private fun dragInflatePin(pos: Offset, viewport: CanvasViewport) {
        val sc = inflatePinScreenCenter(viewport) ?: return
        when (inflatePinDragHandle) {
            InflatePinHandle.RADIUS_RING -> {
                val newRadius = ((pos - sc).getDistance() / viewport.scale).toFloat().coerceIn(10f, brushSizeLimit)
                inflatePinRadius = newRadius
                radius = newRadius
                updateInflatePinPreview()
            }
            InflatePinHandle.STRENGTH_HANDLE -> {
                val dy = inflatePinDragStartPos.y - pos.y
                val dx = pos.x - inflatePinDragStartPos.x
                val deltaPx = if (abs(dy) >= abs(dx)) dy else dx
                inflatePinStrength = (inflatePinDragStartStrength + deltaPx / 120f).coerceIn(-1f, 1f)
                updateInflatePinPreview()
            }
            InflatePinHandle.CENTER -> {
                val cur = weightCanvasPoint(pos, viewport)
                val startCanvas = weightCanvasPoint(inflatePinDragStartPos, viewport)
                inflatePinCenter = Offset(
                    inflatePinDragStartCenter.x + (cur.x - startCanvas.x),
                    inflatePinDragStartCenter.y + (cur.y - startCanvas.y),
                )
                updateInflatePinPreview()
            }
            InflatePinHandle.NONE -> Unit
        }
    }

    private fun updateInflatePinPreview() {
        val source = inflatePinSource ?: return
        val center = inflatePinCenter ?: return
        val targets = inflatePinTargets
        if (targets.isEmpty()) return
        val r = inflatePinRadius.coerceAtLeast(1f)
        val s = inflatePinStrength.coerceIn(-1f, 1f)
        if (abs(s) < 1e-4f) {
            inflatePinPendingCommands = emptyList()
            preview = null
            notifyOverlayDraw()
            return
        }
        val mode = if (hierarchyMode == EditHierarchyMode.EDIT) CanvasDeformStroke.Mode.EDIT else CanvasDeformStroke.Mode.DEFORM
        val hasSelection = selection.values.any { it.isNotEmpty() }
        val bases = targets.map { it.geometry.points }
        val worlds = targets.indices.map { targets[it].mapping.localToWorld(bases[it]) }
        val moved = targets.map { HashSet<Int>() }

        for (ti in targets.indices) {
            val target = targets[ti]
            val allowed = if (hasSelection) selection[target.id].orEmpty() else null
            val world = worlds[ti]
            for (i in 0 until target.count) {
                if (allowed != null && i !in allowed) continue
                val px = world[i * 2]
                val py = -world[i * 2 + 1]
                val dx = px - center.x
                val dy = py - center.y
                val dist = hypot(dx, dy)
                if (dist >= r || dist < 1e-4f) continue
                val falloff = brushWeight(dist, r, hardness = 0f, falloff = brushFalloff, seed = i)
                val factor = s * falloff * 0.65f
                world[i * 2] = px + dx * factor
                world[i * 2 + 1] = -(py + dy * factor)
                moved[ti] += i
            }
        }
        keepWeldsTogether(targets, worlds, moved)

        var nextPreview = source
        val commands = ArrayList<JsonObject>(targets.size)
        for (ti in targets.indices) {
            if (moved[ti].isEmpty()) continue
            val target = targets[ti]
            val local = target.mapping.worldToLocal(worlds[ti], bases[ti], moved[ti])
            if (!local.all(Float::isFinite)) continue
            val key = if (mode == CanvasDeformStroke.Mode.EDIT) emptyMap()
                else canvasDeformationCoordinate(source, target.geometry.axes, inflatePinPose, deformationParameters)
            val strokeTarget = CanvasDeformStroke.Target(target.kind, target.id, key)
            commands += CanvasDeformStroke.command(mode, strokeTarget, inflatePinPose, local, preserveChildren = false)
            val editMesh = target.kind == "mesh" && mode == CanvasDeformStroke.Mode.EDIT
            val editWarp = target.kind == "warp" && mode == CanvasDeformStroke.Mode.EDIT
            nextPreview = CanvasEdits.applyGeometryDirect(
                model = nextPreview,
                kind = target.kind,
                id = target.id,
                key = key,
                explicitPose = inflatePinPose,
                points = local,
                preserveImage = editMesh || editWarp,
                preserveChildren = editWarp,
            )
        }
        inflatePinPendingCommands = commands
        preview = if (commands.isEmpty()) null else nextPreview
        notifyOverlayDraw()
    }

    /** Commits the active [InflateMode.PIN] deformation as one undoable history edit. */
    fun confirmInflatePin(onDone: (() -> Unit)? = null): Boolean {
        if (!hasActiveInflatePin) return false
        val commands = inflatePinPendingCommands
        val expected = inflatePinWorkspaceState
        clearInflatePinState()
        dragging = false
        if (commands.isEmpty()) {
            preview = null
            gestureState = null
            notifyOverlayDraw()
            onDone?.invoke()
            return true
        }
        gestureState = expected
        val committed = commitBatch(commands, onSuccess = onDone)
        if (!committed) {
            preview = null
            gestureState = null
            onDone?.invoke()
        }
        return true
    }

    /** Cancels the active [InflateMode.PIN] session and restores original geometry without mutating history. */
    fun cancelInflatePin(): Boolean {
        if (!hasActiveInflatePin) return false
        clearInflatePinState()
        preview = null
        pending = null
        gestureState = null
        dragging = false
        notifyOverlayDraw()
        return true
    }

    fun glueMeshCount(): Int = selectedMeshIds().size

    /**
     * The two meshes glue will bind. The primary (last selected) mesh is B unless [glueSwapped].
     * Null unless the selection is exactly two art meshes.
     */
    fun glueMeshPair(): Pair<String, String>? {
        val meshes = selectedMeshIds()
        if (meshes.size != 2) return null
        val (first, second) = meshes
        return if (glueSwapped) second to first else first to second
    }

    fun glueAlreadyBound(): Boolean {
        val (meshA, meshB) = glueMeshPair() ?: return false
        return model.glues.any { glue ->
            (glue.meshA.raw == meshA && glue.meshB.raw == meshB) ||
                (glue.meshA.raw == meshB && glue.meshB.raw == meshA)
        }
    }

    fun meshLabel(drawableId: String): String =
        model.drawables.firstOrNull { it.id.raw == drawableId }?.name ?: drawableId

    fun swapGlueEnds() {
        if (glueMeshPair() == null) return
        glueSwapped = !glueSwapped
    }

    /**
     * Enter / Create glue: welds the two outlines wherever they overlap or come within the matching
     * distance. Existing pairs are kept, so this also extends an existing glue.
     */
    fun applyGlue() {
        val pair = glueMeshPair()
        if (pair == null) {
            error = tr("editor.glueNeedTwo", glueMeshCount())
            return
        }
        if (gluePreviewPoints().isEmpty()) {
            error = tr("editor.glueNoPairs")
            return
        }
        error = null
        // Welds are made where the meshes rest; the preview the user confirmed is shown there first.
        if (viewModel.snapPoseToDefaults { applyGlue() }) return
        commitGlueEdit("brush", glueOutline(pair.first), glueOutline(pair.second))
    }

    /** Ctrl+G in edit mode: glue the vertices selected on the primary mesh to the other mesh. */
    fun glueSelectedVertices() {
        if (hierarchyMode != EditHierarchyMode.EDIT) return
        val pair = glueMeshPair()
        if (pair == null) {
            error = tr("editor.glueNeedTwo", glueMeshCount())
            return
        }
        // Both meshes are edited together, so the selection on either side takes part.
        val hitsA = selection[pair.first].orEmpty()
        val hitsB = selection[pair.second].orEmpty()
        if (hitsA.isEmpty() && hitsB.isEmpty()) {
            error = tr("editor.glueNoVertexSelection")
            return
        }
        if (viewModel.snapPoseToDefaults { glueSelectedVertices() }) return
        commitGlueEdit("brush", hitsA, hitsB)
    }

    /** Drops every pair and welds both outlines again from scratch. */
    fun remergeGlue() {
        if (glueMeshPair() == null) {
            error = tr("editor.glueNeedTwo", glueMeshCount())
            return
        }
        error = null
        if (viewModel.snapPoseToDefaults { remergeGlue() }) return
        commitGlueEdit("remerge", emptySet(), emptySet())
    }

    private fun commitGlueEdit(action: String, hitsA: Set<Int>, hitsB: Set<Int>) {
        val (a, b) = glueMeshPair() ?: return
        val existingId = model.glues.firstOrNull { glue ->
            (glue.meshA.raw == a && glue.meshB.raw == b) || (glue.meshA.raw == b && glue.meshB.raw == a)
        }?.id
        val delta = (if (glueErasing) -1f else 1f) * strength.coerceIn(0.05f, 1f)
        val mode = when (glueWeightMode) {
            GlueWeightMode.A -> "a"
            GlueWeightMode.B -> "b"
            GlueWeightMode.BALANCE -> "balance"
        }
        val cmd = buildJsonObject {
            // A new Glue is named by the edit from its mesh pair (WorkspaceCanvasWeightEdits).
            existingId?.let { put("id", it) }
            put("action", action)
            put("mesh_a", a)
            put("mesh_b", b)
            put("distance", glueDistance)
            put("weight_mode", mode)
            put("delta", delta)
            put("hits_a", JsonArray(hitsA.sorted().map(::JsonPrimitive)))
            put("hits_b", JsonArray(hitsB.sorted().map(::JsonPrimitive)))
        }
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation("canvas_glue_edit", cmd))
    }

    private fun commitWeightOperation(operation: io.github.psd2live.application.WorkspaceDocumentOperation, localPreview: PuppetModel? = null) {
        if (!editable) return
        val expected = gestureState ?: viewModel.currentWorkspaceState() ?: return
        val base = editSource ?: return
        val generation = state.projectOpenGeneration
        try {
            val isPrimitive = operation.operation in io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.supported
            preview = localPreview ?: if (!isPrimitive) SceneCommandApplier.compile(base,
                io.github.psd2live.application.WorkspaceCanvasWeightEdits.commands(base, operation)).first else base
            busy = true; error = null
            val submitted = if (operation.operation == "vertex_group_paint") operation.copy(request =
                JsonObject(operation.request + ("auto_bake" to JsonPrimitive(viewModel.simulationAutoBake.value)))) else operation
            viewModel.saveDocumentEdits(expected, "Edited canvas weights", listOf(submitted)) { failure ->
                if (state.projectOpenGeneration != generation) return@saveDocumentEdits
                busy = false; preview = null; pending = null; gestureState = null; error = failure
                endTransformBox()
            }
        } catch (failure: Exception) {
            error = failure.message; preview = null; pending = null; gestureState = null; endTransformBox()
        }
    }

    private fun glueOutline(drawableId: String): Set<Int> {
        val mesh = model.drawables.firstOrNull { it.id.raw == drawableId }?.mesh ?: return emptySet()
        return io.github.psd2live.core.outlineVertices(mesh.indices, mesh.vertexCount)
    }

    /** Per-vertex weld weight of one mesh, for the texture wash. Null when the mesh is not glued. */
    fun glueWeights(drawableId: String): FloatArray? {
        val id = io.github.psd2live.rig.model.DrawableId(drawableId)
        if (model.glues.none { it.meshA == id || it.meshB == id }) return null
        val mesh = model.drawables.firstOrNull { it.id == id }?.mesh ?: return null
        return io.github.psd2live.core.glueVertexWeights(model, id, mesh.vertexCount)
    }

    fun glueRoleColor(drawableId: String): androidx.compose.ui.graphics.Color? = when (drawableId) {
        glueMeshPair()?.first -> GlueColorA
        glueMeshPair()?.second -> GlueColorB
        else -> null
    }

    /**
     * Each edited mesh's own colour while Edit holds more than one, so overlapping meshes never read as
     * one; glued points take [GlueColorWeld], a third colour. Empty for a single mesh, which keeps the
     * accent. The first two follow the glue sides A and B, swap included.
     */
    fun editMeshColors(): Map<String, androidx.compose.ui.graphics.Color> {
        val meshes = editMeshTargets()
        if (meshes.size < 2) return emptyMap()
        val pair = glueMeshPair()
        return meshes.withIndex().associate { (index, t) ->
            t.id to (glueRoleColor(t.id).takeIf { pair != null } ?: EditMeshPalette[index % EditMeshPalette.size])
        }
    }

    internal fun layerIdForDrawable(drawableId: String): String? =
        state.previewModel?.rig?.layerIdByDrawableId[drawableId]

    /** [drawableId]'s group of the brushed kind: the first one, as the simulation reads it. */
    private fun paintedGroup(drawableId: String): VertexGroup? =
        model.vertexGroups.firstOrNull { it.drawableId.raw == drawableId && it.kind == weightGroupKind }

    /** The name [drawableId]'s group of the brushed kind has, or gets: the kind's own, numbered past other kinds' groups. */
    private fun paintedGroupName(drawableId: String): String = paintedGroup(drawableId)?.name ?: run {
        val taken = model.vertexGroups.filter { it.drawableId.raw == drawableId }.mapTo(HashSet()) { it.name }
        val stem = weightGroupKind.jsonName
        if (stem !in taken) stem else generateSequence(2) { it + 1 }.map { "$stem$it" }.first { it !in taken }
    }

    /** Active mesh targets for Weight Binding: single/selected meshes, plus overlapping meshes when Cross-Layer Sync is on. */
    fun weightBindingMeshTargets(): List<CanvasTarget> {
        val base = editMeshTargets()
        if (!weightSyncCrossLayer || base.isEmpty()) return base
        val primary = base.first()
        val overlappingIds = io.github.psd2live.application.WorkspaceDeformPrimitiveEdits
            .findOverlappingMeshes(model, DrawableId(primary.id), weightPose(model))
        val byId = LinkedHashMap<String, CanvasTarget>()
        for (t in base) byId[t.id] = t
        for (id in overlappingIds) {
            if (id.raw in byId) continue
            val layerId = layerIdForDrawable(id.raw) ?: id.raw
            target(model, layerId, null)?.takeIf { it.kind == "mesh" }?.let { byId[it.id] = it }
        }
        return byId.values.toList()
    }

    /** Switch directly into unified Weight Binding targeting a Bone, DeformerChain, or Simulation group. */
    fun openUnifiedWeightBinding(
        drawableId: String? = null,
        sourceKind: WeightBindingSourceKind = WeightBindingSourceKind.DEFORMER_CHAIN,
        sourceId: String? = null,
        influenceId: String? = null,
        crossLayerSync: Boolean = weightSyncCrossLayer,
    ) {
        if (drawableId != null) {
            val layerId = layerIdForDrawable(drawableId) ?: drawableId
            selectLayer(layerId)
        }
        weightBindingSourceKind = sourceKind
        weightBindingSourceId = sourceId
        weightBindingInfluenceId = influenceId
        weightInfluenceBlendMode = if (sourceKind == WeightBindingSourceKind.BONE) InfluenceBlendMode.SKIN_DQS else InfluenceBlendMode.WEIGHTED_SUM
        weightSyncCrossLayer = crossLayerSync
        setHierarchyMode(EditHierarchyMode.SIMULATE)
        tool = CanvasTool.WEIGHT_PAINT
    }

    /** Remove a DeformInfluence from [drawableId]. */
    fun removeMeshInfluence(drawableId: String, influenceId: String?, sourceKind: WeightBindingSourceKind, sourceId: String?) {
        val req = buildJsonObject {
            put("mesh_id", drawableId)
            if (influenceId != null) put("id", influenceId)
            put("source_kind", sourceKind.apiName)
            if (sourceId != null) put("source_id", sourceId) else put("source_id", JsonNull)
        }
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
            io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_DELETE,
            req,
        ))
    }

    private fun activeInfluenceSource(): InfluenceSource? = when (weightBindingSourceKind) {
        WeightBindingSourceKind.SIMULATION -> null
        WeightBindingSourceKind.BONE -> weightBindingSourceId?.let { InfluenceSource.Bone(BoneId(it)) }
        WeightBindingSourceKind.DEFORMER_CHAIN -> InfluenceSource.DeformerChain(weightBindingSourceId?.let(::DeformerId))
    }

    /** [drawableId]'s current weights in the active Weight Binding target (simulation group or DeformInfluence). */
    fun vertexGroupWeights(drawableId: String): FloatArray? {
        val drawable = model.drawables.firstOrNull { it.id.raw == drawableId } ?: return null
        val mesh = drawable.mesh ?: return null
        if (weightBindingSourceKind == WeightBindingSourceKind.SIMULATION) {
            return paintedGroup(drawableId)?.weights?.takeIf { it.size == mesh.vertexCount }
        }
        val source = activeInfluenceSource() ?: return null
        val influence = drawable.influences.firstOrNull { infl ->
            (weightBindingInfluenceId != null && infl.id == weightBindingInfluenceId) || infl.source == source
        } ?: return null
        return io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.existingDenseWeights(influence, mesh.vertexCount)
    }

    /** What [drawableId]'s group or influence becomes when the current stroke or gradient is released. */
    fun paintedWeights(drawableId: String): FloatArray? {
        val reach = weightStroke[drawableId] ?: return vertexGroupWeights(drawableId)
        val base = vertexGroupWeights(drawableId) ?: FloatArray(reach.size)
        val neighbors = if (weightStrokeMode == WeightPaintMode.SMOOTH) {
            weightBindingMeshTargets().firstOrNull { it.id == drawableId }?.let(::neighbors)
        } else null
        return WeightPaint.apply(base, reach, weightStrokeMode, strength, neighbors)
    }

    /** The weight brush's tip, in screen pixels. */
    private fun weightTip() = io.github.psd2live.core.CanvasBrushTip(radius, hardness,
        io.github.psd2live.core.CanvasBrushShape.valueOf(brushShape.name), brushAngle, brushAspect,
        io.github.psd2live.core.CanvasBrushFalloff.valueOf(brushFalloff.name))

    private fun weightCanvasPoint(pos: Offset, viewport: CanvasViewport) =
        io.github.psd2live.core.CanvasBrushPoint(viewport.canvasX(pos.x), viewport.canvasY(pos.y))

    private val weightStrokePoints = mutableListOf<io.github.psd2live.core.CanvasBrushPoint>()
    private var weightStrokePose: Map<String, Float>? = null
    private fun weightPose(source: PuppetModel): Map<String, Float> = weightStrokePose ?: pose.mapNotNull { (id, value) ->
        source.parameters.firstOrNull { it.id.raw == id }?.let {
            id to (if (value.isFinite()) value else it.default).coerceIn(it.min, it.max)
        }
    }.toMap()

    /** How strongly a dab from [from] to [to] reaches each vertex of each active Weight Binding mesh. */
    private fun weightReach(from: Offset, to: Offset, viewport: CanvasViewport): Map<String, FloatArray> {
        val targets = weightBindingMeshTargets()
        if (targets.isEmpty()) return emptyMap()
        val source = preview ?: editSource ?: return emptyMap()
        val surfaces = io.github.psd2live.core.CanvasWeightAuthoring.surfaces(source,
            targets.map { DrawableId(it.id) }, weightPose(source), connectedOnly)
        val reached = io.github.psd2live.core.canvasBrushWeights(surfaces, weightCanvasPoint(from, viewport),
            weightCanvasPoint(to, viewport), weightTip(), connectedOnly)
        return targets.indices.associate { targets[it].id to reached[it] }
    }

    /**
     * What a press at the pointer would reach right now, for the hover preview. Nothing while a stroke or a
     * gradient is in hand: those show their own result.
     */
    fun weightBrushPreview(viewport: CanvasViewport): Map<String, FloatArray> {
        if (tool != CanvasTool.WEIGHT_PAINT || weightStroking || weightGradient != null) return emptyMap()
        val center = cursor ?: return emptyMap()
        return weightReach(center, center, viewport).filterValues { w -> w.any { it > 0.0001f } }
    }

    /** The vertex nearest the pointer on the edited meshes and its weight, for the readout beside the cursor. */
    fun weightUnderCursor(viewport: CanvasViewport): Pair<Offset, Float>? {
        val center = cursor ?: return null
        var best: Pair<Offset, Float>? = null
        var bestDistance = WEIGHT_READOUT_REACH_PX
        for (t in weightBindingMeshTargets()) {
            val weights = paintedWeights(t.id)
            val points = screen(t.geometry.points, t, viewport)
            for (i in points.indices) {
                val d = (points[i] - center).getDistance()
                if (d < bestDistance) {
                    bestDistance = d
                    best = points[i] to (weights?.getOrNull(i) ?: 0f)
                }
            }
        }
        return best
    }

    private fun beginWeightTool(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean): Boolean {
        if (editMeshTargets().isEmpty()) {
            error = tr("editor.weightNeedMesh")
            return true
        }
        weightStrokeMode = WeightPaint.effective(weightPaintMode, alt)
        weightStroke = emptyMap()
        weightStrokePoints.clear()
        weightStrokePose = null
        weightStrokePose = weightPose(model).toMap()
        weightStroking = true
        dragging = true
        if (tool == CanvasTool.WEIGHT_GRADIENT) {
            weightGradient = pos to pos
            pendingBrushObjectPick = resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
        } else {
            accumulateWeightStroke(pos, pos, viewport)
            pendingBrushObjectPick = if (weightStroke.isEmpty()) {
                resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
            } else null
        }
        return true
    }

    private fun dragWeightTool(from: Offset, to: Offset, viewport: CanvasViewport) {
        val gradient = weightGradient
        if (gradient == null) {
            accumulateWeightStroke(from, to, viewport)
            return
        }
        weightGradient = gradient.first to to
        val targets = weightBindingMeshTargets()
        val source = preview ?: editSource ?: return
        val surfaces = io.github.psd2live.core.CanvasWeightAuthoring.surfaces(source,
            targets.map { DrawableId(it.id) }, weightPose(source), connected = false)
        weightStroke = targets.indices.associate { at ->
            targets[at].id to io.github.psd2live.core.CanvasWeightAuthoring.gradient(
                surfaces[at].points,
                weightCanvasPoint(gradient.first, viewport), weightCanvasPoint(to, viewport))
        }
    }

    private fun accumulateWeightStroke(from: Offset, to: Offset, viewport: CanvasViewport) {
        if (weightStrokePoints.isEmpty()) weightStrokePoints += weightCanvasPoint(from, viewport)
        val nextPoint = weightCanvasPoint(to, viewport)
        if (weightStrokePoints.size == 1 || weightStrokePoints.last() != nextPoint) weightStrokePoints += nextPoint
        val reached = weightReach(from, to, viewport)
        val next = weightStroke.toMutableMap()
        for ((id, w) in reached) {
            if (w.none { it > 0f }) continue
            val merged = next[id]?.copyOf() ?: FloatArray(w.size)
            for (i in 0 until minOf(merged.size, w.size)) merged[i] = maxOf(merged[i], w[i])
            next[id] = merged
        }
        weightStroke = next
    }

    private fun commitWeightStroke() {
        val targets = weightBindingMeshTargets().map { it.id }
        val vp = viewport ?: return
        val gradient = weightGradient
        val points = weightStrokePoints.toList()
        val strokePose = weightPose(model)
        fun point(p: io.github.psd2live.core.CanvasBrushPoint) = JsonArray(listOf(JsonPrimitive(p.x), JsonPrimitive(p.y)))
        if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
            val request = buildJsonObject {
                put("action", if (gradient == null) "brush" else "gradient")
                put("targets", JsonArray(targets.map(::JsonPrimitive)))
                put("source_kind", weightBindingSourceKind.apiName)
                if (weightBindingSourceId != null) put("source_id", weightBindingSourceId!!) else put("source_id", JsonNull)
                weightBindingInfluenceId?.let { put("influence_id", it) }
                put("blend_mode", weightInfluenceBlendMode.name.lowercase())
                put("intensity", weightInfluenceIntensity.coerceIn(0f, 1f))
                put("cross_layer_sync", weightSyncCrossLayer)
                put("mode", weightStrokeMode.name.lowercase()); put("strength", strength)
                put("pose", JsonObject(strokePose.mapValues { JsonPrimitive(it.value) }))
                if (gradient == null) {
                    val (field, batches) = io.github.psd2live.core.CanvasWeightStroke.encode(points)
                    put(field, batches); put("radius", radius); put("hardness", hardness)
                    put("shape", brushShape.name.lowercase()); put("angle", brushAngle); put("aspect", brushAspect)
                    put("falloff", brushFalloff.name.lowercase()); put("connected_only", connectedOnly)
                } else {
                    put("from", point(weightCanvasPoint(gradient.first, vp)))
                    put("to", point(weightCanvasPoint(gradient.second, vp)))
                }
            }
            weightStroke = emptyMap()
            weightGradient = null
            weightStrokePoints.clear()
            weightStrokePose = null
            if (targets.isEmpty() || (gradient == null && points.isEmpty())) return
            commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
                io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject { put("edit", request) },
            ))
            return
        }
        val request = buildJsonObject {
            put("action", if (gradient == null) "brush" else "gradient")
            put("targets", JsonArray(targets.map(::JsonPrimitive))); put("kind", weightGroupKind.jsonName)
            put("mode", weightStrokeMode.name.lowercase()); put("strength", strength)
            put("pose", JsonObject(strokePose.mapValues { JsonPrimitive(it.value) }))
            if (gradient == null) {
                val (field, batches) = io.github.psd2live.core.CanvasWeightStroke.encode(points)
                put(field, batches); put("radius", radius); put("hardness", hardness)
                put("shape", brushShape.name.lowercase()); put("angle", brushAngle); put("aspect", brushAspect)
                put("falloff", brushFalloff.name.lowercase()); put("connected_only", connectedOnly)
            } else { put("from", point(weightCanvasPoint(gradient.first, vp))); put("to", point(weightCanvasPoint(gradient.second, vp))) }
        }
        // The live gesture already computed coverage. Keep its materialized preview while the
        // background transaction validates/replays the request against the captured workspace state.
        val local = targets.fold(model) { current, id ->
            val values = paintedWeights(id) ?: return@fold current
            if (paintedGroup(id) == null && values.none { it > 0f }) return@fold current
            val group = VertexGroup(paintedGroupName(id), DrawableId(id), weightGroupKind, values)
            SceneCommandApplier.applyVertexGroup(current, SceneCommandApplier.encodeVertexGroup(group))
        }
        weightStroke = emptyMap()
        weightGradient = null
        weightStrokePoints.clear()
        weightStrokePose = null
        if (targets.isEmpty() || (gradient == null && points.isEmpty())) return
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation("vertex_group_paint", buildJsonObject { put("edit", request) }), local)
    }

    /** Fills or clears the brushed group or influence on every active Weight Binding mesh at once. */
    fun fillVertexGroup(value: Float) {
        val targets = weightBindingMeshTargets()
        if (targets.isEmpty()) return
        if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
            commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
                io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    put("edit", buildJsonObject {
                        put("action", if (value <= 0f) "clear" else "fill")
                        if (value > 0f) put("value", value.coerceIn(0f, 1f))
                        put("targets", JsonArray(targets.map { JsonPrimitive(it.id) }))
                        put("source_kind", weightBindingSourceKind.apiName)
                        if (weightBindingSourceId != null) put("source_id", weightBindingSourceId!!) else put("source_id", JsonNull)
                        weightBindingInfluenceId?.let { put("influence_id", it) }
                        put("blend_mode", weightInfluenceBlendMode.name.lowercase())
                        put("intensity", weightInfluenceIntensity.coerceIn(0f, 1f))
                        put("cross_layer_sync", weightSyncCrossLayer)
                    })
                },
            ))
            return
        }
        val commands = targets.mapNotNull { t ->
            val mesh = model.drawables.firstOrNull { it.id.raw == t.id }?.mesh ?: return@mapNotNull null
            SceneCommandApplier.encodeVertexGroup(VertexGroup(paintedGroupName(t.id), DrawableId(t.id), weightGroupKind, FloatArray(mesh.vertexCount) { value.coerceIn(0f, 1f) }))
        }
        if (commands.isEmpty()) return
        gestureState = null
        commitBatch(commands)
    }

    /** Flips the brushed group or influence (w -> 1 - w) on every active Weight Binding mesh that has it. */
    fun invertVertexGroup() {
        val targets = weightBindingMeshTargets().map { it.id }
        if (targets.isEmpty()) return
        if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
            commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
                io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
                buildJsonObject {
                    put("edit", buildJsonObject {
                        put("action", "invert")
                        put("targets", JsonArray(targets.map(::JsonPrimitive)))
                        put("source_kind", weightBindingSourceKind.apiName)
                        if (weightBindingSourceId != null) put("source_id", weightBindingSourceId!!) else put("source_id", JsonNull)
                        weightBindingInfluenceId?.let { put("influence_id", it) }
                        put("cross_layer_sync", weightSyncCrossLayer)
                    })
                },
            ))
            return
        }
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation("vertex_group_paint", buildJsonObject { put("edit", buildJsonObject {
            put("action", "invert"); put("targets", JsonArray(targets.map(::JsonPrimitive))); put("kind", weightGroupKind.jsonName)
        }) }))
    }

    /** Removes the brushed group or influence from every active Weight Binding mesh that has it. */
    fun deleteVertexGroup() {
        val targets = weightBindingMeshTargets()
        if (targets.isEmpty()) return
        if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
            for (t in targets) {
                removeMeshInfluence(t.id, weightBindingInfluenceId, weightBindingSourceKind, weightBindingSourceId)
            }
            return
        }
        val commands = targets.mapNotNull { t -> paintedGroup(t.id)?.let { SceneCommandApplier.deleteVertexGroup(t.id, it.name) } }
        if (commands.isEmpty()) return
        gestureState = null
        commitBatch(commands)
    }

    private fun accumulateGlueHits(from: Offset, to: Offset, viewport: CanvasViewport) {
        val pair = glueMeshPair() ?: return
        val radius = (radius * viewport.scale).toFloat()
        fun hits(drawableId: String): Set<Int> {
            val layerId = layerIdForDrawable(drawableId) ?: return emptySet()
            val item = target(model, layerId, null) ?: return emptySet()
            return screen(item.geometry.points, item, viewport).mapIndexedNotNull { index, point ->
                if (distanceToSegment(point, from, to) <= radius) index else null
            }.toSet()
        }
        glueStrokeA = glueStrokeA + hits(pair.first)
        glueStrokeB = glueStrokeB + hits(pair.second)
    }

    private var gluePreviewKey: String? = null
    private var gluePreviewCached: List<Pair<Float, Float>> = emptyList()

    /**
     * World points where Create glue would weld the two outlines, from the same planner the reducer
     * runs. Each direction is planned against the current meshes, so the count is a close preview
     * rather than an exact one.
     */
    fun gluePreviewPoints(): List<Pair<Float, Float>> {
        val pair = glueMeshPair() ?: return emptyList()
        val geometry = evaluatedGeometry() ?: return emptyList()
        val key = "${pair.first}|${pair.second}|$glueDistance|${cachedGeometrySource?.hashCode()}|${cachedGeometryPose.hashCode()}|${model.glues.hashCode()}"
        if (key == gluePreviewKey) return gluePreviewCached
        val idA = io.github.psd2live.rig.model.DrawableId(pair.first)
        val idB = io.github.psd2live.rig.model.DrawableId(pair.second)
        val a = geometry.worldPositions[idA] ?: return emptyList()
        val b = geometry.worldPositions[idB] ?: return emptyList()
        val meshA = model.drawables.firstOrNull { it.id == idA }?.mesh ?: return emptyList()
        val meshB = model.drawables.firstOrNull { it.id == idB }?.mesh ?: return emptyList()
        val glue = model.glues.firstOrNull { (it.meshA == idA && it.meshB == idB) || (it.meshA == idB && it.meshB == idA) }
        val usedA = glue?.pairs?.mapTo(HashSet()) { if (glue.meshA == idA) it.indexA else it.indexB }.orEmpty()
        val usedB = glue?.pairs?.mapTo(HashSet()) { if (glue.meshA == idA) it.indexB else it.indexA }.orEmpty()
        val fromA = io.github.psd2live.core.planGlueWelds(
            a, glueOutline(pair.first) - usedA, b, meshB.indices, glueDistance, usedB,
        )
        val fromB = io.github.psd2live.core.planGlueWelds(
            b, glueOutline(pair.second) - usedB - fromA.mapNotNull { it.existing }.toSet(), a, meshA.indices,
            glueDistance, usedA + fromA.map { it.seed },
        )
        val points = (fromA + fromB).map { it.x to it.y }
        gluePreviewKey = key
        gluePreviewCached = points
        return points
    }

    fun gluePreviewMarks(viewport: CanvasViewport): List<Offset> =
        gluePreviewPoints().map { (x, y) -> Offset(viewport.x(x).toFloat(), viewport.yFromWorld(y).toFloat()) }

    /**
     * The layer a click at [pos] picks. Clicking a stack walks it one layer per click — the same rule
     * [RigCanvasSupport.hitLayer] applies in the preview tab — so the layer under the pointer can be
     * reached without naming it in the hierarchy first. Null when nothing pickable is there.
     */
    private fun pickLayer(pos: Offset, viewport: CanvasViewport): String? =
        RigCanvasSupport.nextLayer(layerCandidates(pos, viewport), state.selectedLayerId)

	fun pickSkeletonDrawable(pos: Offset, viewport: CanvasViewport): String? {
		val layerId = pickLayer(pos, viewport) ?: return null
		val preview = state.previewModel ?: return null
		val geometry = RigCanvasSupport.evaluate(preview)
		val x = viewport.canvasX(pos.x); val y = -viewport.canvasY(pos.y)
		return preview.rig.puppet.drawables.asReversed().firstOrNull { drawable ->
			if ((preview.rig.layerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw) != layerId) return@firstOrNull false
			val positions = geometry.worldPositions[drawable.id] ?: return@firstOrNull false
			val indices = drawable.mesh?.indices ?: return@firstOrNull false
			fun cross(a: Int, b: Int) = (positions[b * 2] - positions[a * 2]) * (y - positions[a * 2 + 1]) -
				(positions[b * 2 + 1] - positions[a * 2 + 1]) * (x - positions[a * 2])
			indices.indices.step(3).any { i ->
				val a = indices[i]; val b = indices[i + 1]; val c = indices[i + 2]
				val ab = cross(a, b); val bc = cross(b, c); val ca = cross(c, a)
				(ab >= 0f && bc >= 0f && ca >= 0f) || (ab <= 0f && bc <= 0f && ca <= 0f)
			}
		}?.id?.raw
	}

    /**
     * Every node a Ctrl-click cycles at [pos], in click order: each layer under the cursor followed by
     * the deformers above it, innermost first, then on to the next layer in the stack.
     *
     * An ancestor is visited once however many layers sit under it, so two braids sharing a head
     * rotation step through that rotation together instead of meeting it twice. Deformers that are
     * hidden, locked or missing from the rig are left out — [target] is the single definition of
     * "pickable" and asking it is what keeps the ring from offering a step that selects nothing.
     */
    private fun hierarchyRing(pos: Offset, viewport: CanvasViewport): List<HierarchyPick> {
        val preview = state.previewModel ?: return emptyList()
        val source = preview.rig.puppet
        val ring = mutableListOf<HierarchyPick>()
        val seen = mutableSetOf<String>()
        layerCandidates(pos, viewport).forEach { layerId ->
            val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == layerId }
            if (drawable != null && seen.add("mesh:$layerId")) ring += HierarchyPick(layerId = layerId)
            var parent = drawable?.parentDeformerId
            while (parent != null) {
                val id = parent.raw

                if (!seen.add("deformer:$id")) break
                val deformer = source.deformers.firstOrNull { it.id == parent } ?: break
                if (target(source, null, id) == null) break
                ring += HierarchyPick(deformerId = id)
                parent = deformer.parent
            }
        }
        return ring
    }

    /**
     * What a click at [pos] picks.
     *
     * Plain click (`ctrl = false`) is deterministic and always picks the topmost hit (corner badge
     * or topmost ArtMesh in draw order) — never accidentally cycling/penetrating behind it.
     * `Ctrl+Click` penetrates TransformBox/parents directly to ArtMeshes and steps through overlapping
     * candidates.
     */
    fun objectPick(pos: Offset, viewport: CanvasViewport, ctrl: Boolean): HierarchyPick? {
        if (!ctrl) {
            deformerHitAt(pos, viewport)?.let { return HierarchyPick(deformerId = it) }
            val topLayer = layerCandidates(pos, viewport).firstOrNull()
            return topLayer?.let { HierarchyPick(layerId = it) }
        }
        val ring = hierarchyRing(pos, viewport)
        if (ring.isEmpty()) {
            deformerHitAt(pos, viewport)?.let { return HierarchyPick(deformerId = it) }
            return null
        }
        val layers = ring.mapNotNull { it.layerId }
        if (layers.isNotEmpty()) {
            val current = if (state.selectedDeformerId == null) layers.indexOf(state.selectedLayerId) else -1
            val nextLayer = if (current < 0) layers.first() else layers[(current + 1) % layers.size]
            return HierarchyPick(layerId = nextLayer)
        }
        val current = ring.indexOfFirst { it.deformerId != null && it.deformerId == state.selectedDeformerId }
        return if (current < 0) ring.first() else ring[(current + 1) % ring.size]
    }

    /**
     * Overlapping ArtMeshes & their parent Warps/Rotations under [pos] in draw order,
     * used by the Alt+Click floating Pick Menu.
     */
    internal fun pickCandidatesAt(pos: Offset, viewport: CanvasViewport): List<PickCandidate> {
        val preview = state.previewModel ?: return emptyList()
        val source = preview.rig.puppet
        val out = mutableListOf<PickCandidate>()
        val seen = mutableSetOf<String>()

        deformerHitAt(pos, viewport)?.let { id ->
            val deformer = source.deformers.firstOrNull { it.id.raw == id }
            if (deformer != null && target(source, null, id) != null && seen.add("deformer:$id")) {
                out += PickCandidate(
                    pick = HierarchyPick(deformerId = id),
                    id = id,
                    name = deformer.name.ifBlank { id },
                    kind = if (deformer is Deformer.Rotation) PickCandidateKind.ROTATION else PickCandidateKind.WARP,
                    depth = 0,
                )
            }
        }

        layerCandidates(pos, viewport).forEach { layerId ->
            val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == layerId }
            if (drawable != null && seen.add("mesh:$layerId")) {
                out += PickCandidate(
                    pick = HierarchyPick(layerId = layerId),
                    id = layerId,
                    name = drawable.name.ifBlank { layerId },
                    kind = PickCandidateKind.MESH,
                    depth = 0,
                )
            }
            var parent = drawable?.parentDeformerId
            var depth = 1
            while (parent != null) {
                val id = parent.raw
                if (!seen.add("deformer:$id")) break
                val deformer = source.deformers.firstOrNull { it.id == parent } ?: break
                if (target(source, null, id) == null) break
                out += PickCandidate(
                    pick = HierarchyPick(deformerId = id),
                    id = id,
                    name = deformer.name.ifBlank { id },
                    kind = if (deformer is Deformer.Rotation) PickCandidateKind.ROTATION else PickCandidateKind.WARP,
                    depth = depth,
                )
                parent = deformer.parent
                depth++
            }
        }
        return out
    }

    /** Opens the floating Alt+Click Pick Menu if any overlapping ArtMesh/deformer is under [pos]. */
    internal fun openPickMenuAt(pos: Offset, viewport: CanvasViewport): Boolean {
        val candidates = pickCandidatesAt(pos, viewport)
        if (candidates.isEmpty()) {
            dismissPickMenu()
            return false
        }
        pickMenu = PickMenuState(screenPos = pos, candidates = candidates)
        pickMenuHovered = null
        return true
    }

    /**
     * Ctrl+Click penetration: bypasses TransformBox and parent deformers directly to ArtMeshes under [pos],
     * stepping through overlapping candidates on repeated Ctrl+Clicks at the same spot and emitting
     * transient pill feedback (e.g. `2/4: FrontHair`).
     */
    internal fun ctrlPenetratePick(pos: Offset, viewport: CanvasViewport, nowMs: Long = System.currentTimeMillis()): Boolean {
        val layers = layerCandidates(pos, viewport)
        if (layers.isEmpty()) {
            lastCtrlPickPos = null
            lastCtrlPickIndex = -1
            lastCtrlPickCandidates = emptyList()
            return false
        }
        val sameSpot = lastCtrlPickPos != null &&
            (pos - lastCtrlPickPos!!).getDistance() <= 10f &&
            lastCtrlPickCandidates == layers
        val nextIndex = if (sameSpot) {
            (lastCtrlPickIndex + 1) % layers.size
        } else if (state.selectedDeformerId == null && state.selectedLayerId == layers[0] && layers.size > 1) {
            1
        } else {
            0
        }
        lastCtrlPickPos = pos
        lastCtrlPickIndex = nextIndex
        lastCtrlPickCandidates = layers

        val chosenLayerId = layers[nextIndex]
        deselectSkeleton()
        selection = emptyMap()
        selectedEdges = emptySet()
        selectedFaces = emptySet()
        objects = setOf(chosenLayerId)
        if (state.selectedLayerId != chosenLayerId || state.selectedDeformerId != null) {
            selectLayer(chosenLayerId)
        }
        val displayName = displayNameForPick(HierarchyPick(layerId = chosenLayerId)) ?: chosenLayerId
        showTransientFeedback("${nextIndex + 1}/${layers.size}: $displayName", screenPos = pos, nowMs = nowMs)
        return true
    }

    internal fun displayNameForPick(pick: HierarchyPick): String? {
        val preview = state.previewModel ?: return null
        val source = preview.rig.puppet
        pick.deformerId?.let { id ->
            return source.deformers.firstOrNull { it.id.raw == id }?.name?.ifBlank { id } ?: id
        }
        pick.layerId?.let { id ->
            val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == id }
            return drawable?.name?.ifBlank { id } ?: id
        }
        return null
    }

    internal fun hoveredObjectInfo(): Pair<String, PickCandidateKind>? {
        val pick = pickMenuHovered ?: hoveredPick ?: return null
        val preview = state.previewModel ?: return null
        val source = preview.rig.puppet
        pick.deformerId?.let { id ->
            val deformer = source.deformers.firstOrNull { it.id.raw == id } ?: return null
            val kind = if (deformer is Deformer.Rotation) PickCandidateKind.ROTATION else PickCandidateKind.WARP
            return (deformer.name.ifBlank { id }) to kind
        }
        pick.layerId?.let { id ->
            val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == id }
            return (drawable?.name?.ifBlank { id } ?: id) to PickCandidateKind.MESH
        }
        return null
    }

    /**
     * Selects [pick]; [add] is true for Shift (toggle add/remove), false for Alt (remove), null to replace.
     *
     * Picking a deformer drops the layer set: the two are different kinds of target, and holding both
     * would leave the canvas framing one while the hierarchy panel listed the other.
     */
    private fun applyObjectPick(pick: HierarchyPick, add: Boolean?) {
        val layer = pick.layerId
        if (layer == null) {
            val deformerId = pick.deformerId
            if ((add == true || add == false) && state.selectedDeformerId == deformerId) {
                selectDeformer(null)
            } else {
                objects = emptySet()
                if (state.selectedDeformerId != deformerId) selectDeformer(deformerId)
            }
            return
        }
        val next = when (add) {
            true -> if (layer in objects) objects - layer else objects + layer
            false -> objects - layer
            null -> if (layer in objects && objects.size == 1) objects else setOf(layer)
        }
        objects = next
        if (next.isEmpty()) {
            selectLayer(null)
        } else if (add == true && layer in next) {
            selectLayer(layer)
        } else if (state.selectedLayerId !in next || state.selectedDeformerId != null) {
            selectLayer(next.lastOrNull())
        }
    }

    /**
     * Drops the box a transform drag built.
     *
     * The drag state outlives [release] on purpose. Committing is asynchronous, so clearing it on mouse-up
     * made the box snap to the axis-aligned hull of the already-rotated geometry while the edit was still
     * in flight — the box moved before the artwork it frames had anything to do with the commit. It now
     * holds the gesture's own result and gives way only once the edit lands, or once it is clear none will.
     */
    private fun endTransformBox() {
        currentDragBounds = null
    }

    /** Read-only transform target resolution safe to call during composition and overlay drawing. */
    private fun peekTransformTargets(source: PuppetModel): List<CanvasTarget> {
        if (objectMode) {
            if (state.selectedDeformerId != null) return listOfNotNull(target(source))
            val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
            return layers.mapNotNull { target(source, it, null) }.distinctBy { it.id }.ifEmpty { listOfNotNull(target(source)) }
        }
        if (editsMeshGeometry()) {
            val expanded = weldGroups().expand(selection).filterValues { it.isNotEmpty() }
            return strokeTargets(source).filter { expanded[it.id].orEmpty().isNotEmpty() }
        }
        if (editsMeshes()) {
            return editMeshTargets(source).filter { selection[it.id].orEmpty().isNotEmpty() }
        }
        return listOfNotNull(target(source))
    }

    /**
     * What a transform gesture edits: in Edit, every mesh with selected points - glue partners included,
     * so a glued point moves on both sides - and otherwise the one mesh or deformer the point tools are
     * working on. Object mode transforms every point of the selected layers or deformer.
     */
    internal fun transformTargets(source: PuppetModel): List<CanvasTarget> {
        if (objectMode) {
            if (state.selectedDeformerId != null) return listOfNotNull(target(source))
            val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
            return layers.mapNotNull { target(source, it, null) }.distinctBy { it.id }.ifEmpty { listOfNotNull(target(source)) }
        }
        if (editsMeshGeometry()) {
            // A gesture starts here, so this is where a selection made in edge or face mode - which only
            // names the primary's vertices - is completed with the glued partners it moves.
            selection = weldGroups().expand(selection).filterValues { it.isNotEmpty() }
            return strokeTargets(source).filter { selection[it.id].orEmpty().isNotEmpty() }
        }
        if (editsMeshes()) {
            return editMeshTargets(source).filter { selection[it.id].orEmpty().isNotEmpty() }
        }
        return listOfNotNull(target(source))
    }

    /**
     * Freezes the pose a transform gesture is about to edit. The handle grab and the body move both
     * start here and differ only in the handle they latch.
     */
    private fun beginTransformDrag(source: PuppetModel, targets: List<CanvasTarget>, handle: BoundingHandle, frame: TransformFrame?, viewport: CanvasViewport) {
        val bounds = frame?.bounds
        val pivot = frame?.pivot ?: Offset.Zero
        activeHandle = handle
        original = source
        objectTargets = targets
        targetAtPress = targets.firstOrNull()
        initialBounds = bounds
        // Every point of every target, indexed by vertex index; [dragIndices] picks the ones that move.
        initialScreenPoints = targets.map { screen(it.geometry.points, it, viewport) }
        dragIndices = targets.map { gestureIndices(it) }
        softWeightsAtPress = if (softSelectionActive()) targets.indices.map { i ->
            softSelectionWeights(initialScreenPoints[i], dragIndices[i], (softRadius * viewport.scale).toFloat(), brushFalloff)
        } else emptyList()
        currentDragBounds = bounds
        frameAngleAtPress = frame?.angleDeg ?: frameAngle
        framePivotAtPress = pivot
        anchorUvAtPress = frame?.anchorUv ?: Offset(0.5f, 0.5f)
        frameAnchorAtPress = frame?.anchor ?: pivot
        boxDrag = true
        dragging = true
    }

    /**
     * Runs standard Object Focus selection/marquee logic (pick topmost object/deformer, Shift+click
     * multi-select, Alt+click subtract, or empty-space deselect + marquee) when an edit-required tool
     * is used outside Element/Edit state or without a valid target.
     */
    private fun pressFallbackObjectSelection(
        pos: Offset,
        viewport: CanvasViewport,
        shift: Boolean,
        alt: Boolean,
        ctrl: Boolean,
        style: SelectionStyle = SelectionStyle.BOX,
    ): Boolean {
        selectionStyle = style
        val pick = objectPick(pos, viewport, ctrl)
        pressedObject = pick?.layerId
        if (pick != null || (!shift && !alt)) deselectSkeleton()
        if (pick != null) {
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            applyObjectPick(pick, when { alt -> false; shift -> true; else -> null })
        } else if (!shift && !alt) {
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            objects = emptySet()
            selectLayer(null)
            selectDeformer(null)
        }
        objectMarquee = true
        marquee = listOf(pos, pos)
        dragging = true
        return true
    }

    fun press(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean = false): Boolean {
        flushPendingHover()
        dismissPickMenu()
        springLatch.markUsed()
        if (adjustingBrush) endBrushAdjust(cancel = false)
        if (!editable) return true
        if (space) return false
        if (viewModel.isSnappingParameters) return true
        this.viewport = viewport
        error = null; gestureState = viewModel.currentWorkspaceState(); start = pos; previous = pos; dragStartPos = pos; snapAnchor = null
        moved = false; additive = shift; subtractive = alt; pressedObject = null; objectMarquee = false
        pendingEditObjectPick = null; pendingBrushObjectPick = null; pendingBrushUsesEditMeshes = false
        ctrlAtPress = ctrl

        // Place-then-confirm sessions own the canvas until Confirm/Esc (Warp / Rotation / Layer).
        val activePlacement = placement
        if (activePlacement != null && activePlacement.kind != CreatePlacementKind.PATH) {
            val handle = hitPlacementHandle(pos, viewport)
            if (handle != PlacementHandle.NONE) {
                placementHandle = handle
                placementDragStart = pos
                placementDragSnapshot = activePlacement.copy()
                dragging = true
            }
            return true
        }

        // A swing session owns the canvas until Apply/Esc: a press off its handles does nothing, so a
        // near miss cannot select or drag another object. More targets are registered from the tree.
        val swing = viewModel.swingSession
        if (swing != null) {
            val handle = if (swing.busy) null else hitSwingHandle(pos, viewport)
            if (handle != null) {
                if (handle.name.startsWith("PIVOT")) dragSwing(handle, pos, viewport)
                else { swingHandle = handle; dragging = true }
            }
            return true
        }

        // The interior tool's handles and guides own its presses, and a press on its mesh or empty canvas starts a fold
        // line. A press on another object picks it, as object mode does, so the handles move to it.
        // The feature tool's handles own their presses; a press elsewhere does nothing.
        if (tool == CanvasTool.FEATURE) {
            if (featureTool.press(pos, viewport, alt)) {
                dragging = featureTool.dragging
                return true
            }
            val pick = objectPick(pos, viewport, ctrl = false)
            if (pick != null) {
                deselectSkeleton()
                applyObjectPick(pick, null)
            }
            return true
        }
        if (tool == CanvasTool.SIM_OBSTACLE) {
            dragging = simObstacleTool.press(pos, viewport, shift, alt) && simObstacleTool.dragging
            return true
        }
        if (tool == CanvasTool.SIM_COLLISION_PAINT) {
            dragging = simCollisionPaintTool.press(pos, viewport, alt) && simCollisionPaintTool.dragging
            return true
        }
        if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) {
            dragging = simTextureDirectionTool.press(pos, viewport, alt) && simTextureDirectionTool.dragging
            return true
        }
        if (tool == CanvasTool.INTERIOR) {
            if (interiorTool.press(pos, viewport, ctrl, alt)) {
                dragging = interiorTool.dragging
                return true
            }
            val pick = objectPick(pos, viewport, ctrl = false)
            if (pick == null) { error = interiorTool.missing(); return true }
            deselectSkeleton()
            applyObjectPick(pick, null)
            return true
        }
        // 0. The pose tool turns bones; a press off every bone does nothing, so a stray click cannot
        //    select or move points while the tool is armed.
        if (alt && inlinePoseAvailable() && beginPose(pos, viewport)) { dragging = true; return true }
        if (posing()) {
            if (beginPose(pos, viewport)) dragging = true
            return true
        }

        // 0. Paint Mode (L1 raster paint engine). Paint has no select/transform tool — anything else
        //    that somehow stays armed is a no-op rather than falling into point-edit gestures.
        if (hierarchyMode == EditHierarchyMode.PAINT) {
            if (tool !in PAINT_TOOLS || paintWorking) return true
            val layerId = paintSession?.layerId ?: state.selectedLayerId ?: targetLayerId(paintTarget()) ?: return true
            val session = ensurePaintSession(layerId) ?: return true
            val t = target(layerId = layerId, deformerId = null) ?: paintTarget()

            targetAtPress = t
            original = model
            dragging = true
            isPainting = true
            paintStrokeStart = pos
            paintStrokeCurrent = pos
            lastPaintPoint = pos

            val canvasPos = screenToCanvasPixel(pos, viewport)
            // Set on every press, so a pick whose release never arrived cannot turn the next stroke into one.
            isSampling = false

            when {
                // Picking a colour rather than drawing one: the eyedropper's own gesture, and what Alt
                // does to every paint tool. The pick follows the pointer for as long as the button is
                // down, so a colour can be scrubbed for instead of guessed at in one click.
                tool == CanvasTool.PAINT_TRANSFORM -> pressPaintTransform(pos, viewport)
                tool == CanvasTool.PAINT_EYEDROPPER || (alt && tool != CanvasTool.PAINT_SELECT) -> {
                    isSampling = true
                    // Alt means two different things here, as it does in Photoshop: on the eyedropper it
                    // fills in the secondary colour, while Alt over any other tool is the eyedropper
                    // itself, and that one picks into the foreground.
                    samplingSecondary = alt && tool == CanvasTool.PAINT_EYEDROPPER
                    pickColorAt(pos, viewport, secondary = samplingSecondary)
                }
                tool == CanvasTool.PAINT_BUCKET -> {
                    if (canvasPos != null) {
                        val color = paintColor; val tolerance = paintTolerance; val name = tr("editor.paint.strokeFill")
                        val contiguous = paintContiguous; val lockAlpha = paintLockAlpha
                        paintInBackground { session.bucket(canvasPos.first, canvasPos.second, color, tolerance, name, contiguous, lockAlpha) }
                    }
                    isPainting = false
                    dragging = false
                }
                tool in PAINT_BRUSH_TOOLS -> {
                    // The tip paints as the pointer moves, the way every paint program does: what the
                    // canvas shows is the mark itself, not a stroke standing in for it. The bitmap is
                    // republished on the press whatever the throttle says: the first touch of a stroke
                    // is the one the user is watching for.
                    session.beginStroke()
                    lastPaintBitmapAt = 0L
                    paintStabilizerInHand = io.github.psd2live.core.PaintStabilizer(paintStabilizer).also { it.add(pos.x, pos.y) }
                    // Shift + click goes on in a straight line from where the last stroke ended, as in Photoshop.
                    val lineFrom = paintLastEnd.takeIf { shift }
                    if (lineFrom != null) paintCanvasSegment(lineFrom, canvasPoint(pos, viewport), erase = tool == CanvasTool.PAINT_ERASER)
                    else applyLiveSegment(pos, pos, erase = tool == CanvasTool.PAINT_ERASER)
                }
                tool == CanvasTool.PAINT_SELECT -> pressPaintSelect(pos, viewport, shift, alt)
                else -> {
                    // The shape tool: the live gesture is previewed on the overlay and lands on release,
                    // because a shape is committed when its second corner is.
                }
            }
            return true
        }

        // Creation: place-then-confirm ghost already handled above; path points still start here.
        if (tool in setOf(CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION) && placement != null) {
            return true
        }
        if (tool in setOf(CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION, CanvasTool.CREATE_DEFORM_PATH) &&
            target()?.kind != "mesh" && placement == null) {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        if (tool in WEIGHT_TOOLS) {
            if (hierarchyMode != EditHierarchyMode.SIMULATE || editMeshTargets().isEmpty()) {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            return beginWeightTool(pos, viewport, shift, alt, ctrl)
        }
        if (tool == CanvasTool.GLUE) {
            if (glueMeshPair() == null) {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            // A weld is made where the meshes rest, as Cubism's glue: the pose goes back to its defaults first, so the
            // stroke picks the vertices it welds. Weights and ungluing change only pairs and work at any pose.
            val welds = glueSubTool == GlueSubTool.REMERGE || glueSubTool == GlueSubTool.BRUSH && !alt
            if (welds && viewModel.snapPoseToDefaults { press(pos, viewport, shift, alt, ctrl) }) return true
            glueErasing = alt
            glueStrokeA = emptySet()
            glueStrokeB = emptySet()
            glueStroking = true
            dragging = true
            accumulateGlueHits(pos, pos, viewport)
            return true
        }
        if (tool == CanvasTool.CREATE_DEFORM_PATH) {
            val t = target()
            if (t != null && t.kind == "mesh") {
                if (drawingPath) {
                    // Every point is read through the target the path started on, which is what it binds to.
                    val input = pathInput
                    val point = local(pos, input?.frame ?: t, viewport, draft.lastOrNull() ?: (0.5f to 0.5f))
                    if (input == null) pathInput = startInput(t.id, t, draft + point) else if (!input.append(point)) return true
                    draft = draft + point
                    return true
                }
                if (beginPathInteraction(pos, t, viewport, ctrl)) return true
                activePath = null
                pathPoint = -1
                drawingPath = true
                draftPathId = null
                draft = listOf(local(pos, t, viewport))
                pathInput = startInput(t.id, t, draft)
                return true
            }
            return true
        }

        // 1b. The point tool's line is a click gesture, not a drag: each press drops one anchor and the polyline
        //     is committed with Enter. It never sets `dragging`, so no stray move can commit anything.
        if (knifing) {
            val t = target()
            if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            if (t.id != knifeDrawableId) {
                knifeDraft = emptyList(); knifeInput = null
                knifeDrawableId = t.id
            }
            // Later clicks snap to the mesh the first one did, so every vertex index names the same mesh.
            val input = knifeInput
            val anchor = knifeAnchor(pos, input?.frame ?: t, viewport, shift)
            if (anchor != knifeDraft.lastOrNull()) {
                if (input == null) knifeInput = startInput(t.id, t, listOf(anchor)) else if (!input.append(anchor)) return true
                knifeDraft = knifeDraft + anchor
            }
            return true
        }

        // 1c. Pure Add Vertex & Connect Edge tool.
        if (pointing) {
            val t = target()
            if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            if (editable) pressMeshPoint(pos, t, viewport, shift, alt, ctrl)
            return true
        }

        // 1c'. Dedicated Mesh Delete / Eraser tool.
        if (tool == CanvasTool.MESH_DELETE) {
            val t = target()
            if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            if (editable) pressMeshDelete(pos, t, viewport)
            return true
        }

        // 1d. PS-pen-style ArtMesh Bezier split session.
        if (tool == CanvasTool.ARTMESH_SPLIT) {
            if (hierarchyMode != EditHierarchyMode.EDIT || target()?.kind != "mesh") {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            if (editable) pressArtMeshSplit(pos, viewport, shift, alt)
            return true
        }

        // 2. Level 2 Bezier Deformer in Element Focus (DEFORM mode) — fresh hit-test at press position.
        if (inElementFocus && 2 in editLevels) {
            val t = target()
            if (t != null && t.kind == "warp") {
                val (hitHandle, hitAnchor) = hitTestBezier(pos, t, viewport)
                if (hitHandle != null || hitAnchor != null) {
                    hoveredBezierHandle = hitHandle
                    hoveredBezierAnchor = hitAnchor
                    if (snapDeformationToKeys && snapEditToNearestKeys(t.kind, t.id) { press(pos, viewport, shift, alt, ctrl) }) return true
                    if (hitHandle != null) {
                        selectedBezierAnchor = hitHandle.first to hitHandle.second
                        stickyBezierHoverAnchor = hitHandle.first to hitHandle.second
                        activeBezierHandle = hitHandle
                        activeBezierHandleStart = bezierState?.handles?.get(hitHandle)?.let { screen(floatArrayOf(it.x, it.y), t, viewport)[0] }
                        targetAtPress = t
                        original = model
                        dragging = true
                        return true
                    }
                    if (hitAnchor != null) {
                        selectedBezierAnchor = hitAnchor
                        stickyBezierHoverAnchor = hitAnchor
                        activeBezierAnchor = hitAnchor
                        targetAtPress = t
                        original = model
                        dragging = true
                        return true
                    }
                } else {
                    selectedBezierAnchor = null
                    stickyBezierHoverAnchor = null
                    hoveredBezierAnchor = null
                    hoveredBezierHandle = null
                }
            }
        }
        // Warp Level 2 + Level 1 coexistence: activating/using deform brushes or vertex marquee on a Level-2-only
        // Warp automatically enables Level 1 instead of silently no-oping.
        if (isRigMode && target()?.kind == "warp" && 1 !in editLevels &&
            (tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.LASSO_SELECT || tool == CanvasTool.BRUSH_SELECT)
        ) {
            switchEditLevels(editLevels + 1)
        }

        // 2b. A visible deformer badge/outline picks the deformer it belongs to in Object Focus (never jumps objects in Element Focus).
        if (tool in SELECTION_TOOLS && !inElementFocus && !(ctrl && isRigMode) && !(alt && inObjectFocus) && editMeshTargets().size < 2) {
            deformerHitAt(pos, viewport)?.let { id ->
                deselectSkeleton()
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                applyObjectPick(HierarchyPick(deformerId = id), if (shift) true else null)
                return true
            }
        }

        // 2c. The subdivide brush. It takes every edge whose two ends fall inside the radius, which is
        //     the same rule the panel button uses, so the two entry points cannot disagree. The mesh is
        //     frozen for the whole stroke - re-splitting an already-split edge would split the halves
        //     again - so the drag only accumulates a vertex set and the op runs once on release.
        if (tool == CanvasTool.SUBDIVIDE) {
            val t = target()
            if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            targetAtPress = t; original = model; dragging = true; subdividing = true
            subdivideEdges = edgesWithin(pos, pos, t, viewport)
            return true
        }

        // 3. Brush Select
        if (tool == CanvasTool.BRUSH_SELECT) {
            if ((!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT) || (target() == null && !editsMeshes())) {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
            brushSelecting = true
            dragging = true
            val t = target()
            if (editsMeshes()) {
                val r = (radius * viewport.scale).toFloat()
                selection = mergedSelection(editVerticesWhere(viewport) { (it - pos).getDistance() <= r }, add = !alt, subtract = alt)
            } else if (isRigMode && state.selectedDeformerId == null && objects.size > 1 && elementMode == 0 && t?.kind == "mesh") {
                val r = (radius * viewport.scale).toFloat()
                val multiTargets = deformBrushTargets(model)
                val found = multiTargets.associate { mt ->
                    val pts = screen(mt.geometry.points, mt, viewport)
                    mt.id to pts.indices.filterTo(LinkedHashSet()) { (pts[it] - pos).getDistance() <= r }
                }.filterValues { it.isNotEmpty() }
                selection = mergedSelection(found, add = !alt, subtract = alt)
                if (selection.values.any { it.isNotEmpty() } && !inElementFocus) {
                    enterElementFocus()
                }
            } else if (t != null) {
                val points = screen(t.geometry.points, t, viewport)
                val r = (radius * viewport.scale).toFloat()
                val hits = points.indices.filter { (points[it] - pos).getDistance() <= r }.toSet()
                vertices = if (alt) vertices - hits else vertices + hits
                if (isRigMode && vertices.isNotEmpty() && !inElementFocus) {
                    enterElementFocus()
                }
            }
            return true
        }

        // 4. Lasso Select. Box selection is not a tool of its own: a drag on canvas that finds nothing
        //    to pick *is* a box marquee, so SELECT starts one further down instead.
        if (tool == CanvasTool.LASSO_SELECT) {
            if ((!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT) || (target() == null && !editsMeshes())) {
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl, style = SelectionStyle.LASSO)
            }
            selectionStyle = SelectionStyle.LASSO
            marquee = listOf(pos, pos)
            dragging = true
            return true
        }

        // Path handles: EDIT rebinds, Element Focus DEFORM deforms — skipped in Object Focus so whole-object TransformBox is never stolen.
        if ((inElementFocus || hierarchyMode == EditHierarchyMode.EDIT) && tool !in DEFORM_BRUSH_TOOLS) {
            val pathTarget = target()?.takeIf { it.kind == "mesh" && paths().isNotEmpty() }
            if (pathTarget != null) {
                if (isRigMode && snapDeformationToKeys) {
                    if (snapEditToNearestKeys(pathTarget.kind, pathTarget.id) {
                        press(pos, viewport, shift, alt, ctrl)
                    }) return true
                }
                if (beginPathInteraction(pos, pathTarget, viewport, ctrl)) return true
            }
        }

        val selects = tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM

        // Pre-probe active TransformCage handle so only handles that actually consume each modifier
        // (Ctrl+Edge shear, Alt+Edge symmetric scale, Alt+Tangent cusp break) take priority over Object Focus picking.
        val activeCageAtPress = if (selects && drawsTransformBox) activeTransformCage() else null
        val cageHitAtPress = activeCageAtPress?.hitTest(pos, viewport, revealedCageAnchors(), includeBody = true) ?: CageHandle.None
        val cageOwnsAlt = cageHitAtPress is CageHandle.Edge || cageHitAtPress is CageHandle.BezierTangent
        val cageOwnsCtrl = cageHitAtPress is CageHandle.Edge

        // Explicit Overlap Picking in Object Focus (yields only to TransformCage handles that consume Alt/Ctrl):
        // - Alt + Primary Click over overlapping ArtMeshes/deformers opens the lightweight floating Pick Menu.
        //   On empty canvas, Alt + Drag falls through to subtractive object marquee!
        // - Ctrl + Primary Click penetrates TransformBox/parents directly to ArtMeshes and steps through overlapping candidates.
        if (inObjectFocus && selects && !cageOwnsAlt && alt && !shift && !ctrl) {
            if (openPickMenuAt(pos, viewport)) return true
        }
        if (inObjectFocus && selects && !cageOwnsCtrl && ctrl && !shift && !alt) {
            ctrlPenetratePick(pos, viewport)
            return true
        }

        // Unified Arrow / Transform tool: whenever TransformBox is visible, its unified TransformCage handles
        // (whole-box move/rotate, single-edge translate/scale/shear, and live Bezier anchors/tangents) or rigid
        // TransformBox (for Rotation Deformers) are directly draggable.
        if (selects && drawsTransformBox) {
            val cage = activeCageAtPress
            if (cage != null) {
                val hit = cageHitAtPress
                if (hit != CageHandle.None) {
                    val elementVertexOverride = !inObjectFocus && (shift || alt) && target()?.let { t ->
                        screen(t.geometry.points, t, viewport).any { (it - pos).getDistance() < 10f }
                    } == true
                    val objectAnchorOverride = inObjectFocus && hit == CageHandle.Anchor && (shift || alt || ctrl)
                    if (!elementVertexOverride && !objectAnchorOverride) {
                        if (hit == CageHandle.Anchor) {
                            activeCageHandle = CageHandle.Anchor
                            cageAtPress = cage
                            transformCage = cage
                            cageAnchorDragging = true
                            dragging = true
                            return true
                        }
                        val bodyPassThrough = hit == CageHandle.Body && (shift || alt || ctrl)
                        val hitUsesShift = hit == CageHandle.Rotate || hit is CageHandle.Edge ||
                            (hit is CageHandle.BezierAnchor && cage.isCorner(hit.row, hit.col))
                        val pickedLayerForShift = if (inObjectFocus && shift && !alt && !ctrl) {
                            objectPick(pos, viewport, ctrl = false)?.layerId
                        } else null
                        val objectShiftPickPassThrough = pickedLayerForShift != null &&
                            (!hitUsesShift || pickedLayerForShift !in objects || objects.size > 1)
                        if (!bodyPassThrough && !objectShiftPickPassThrough) {
                            val source = editSource ?: return true
                            val targets = transformTargets(source)
                            if (targets.isNotEmpty()) {
                                if (isRigMode && snapDeformationToKeys &&
                                    snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                                        press(pos, viewport, shift, alt, ctrl)
                                    }) return true
                                beginCageDrag(source, targets, cage, hit, pos, viewport)
                                return true
                            }
                        }
                    }
                }
            } else {
                val frame = transformFrame(viewport)
                val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
                if (handle != BoundingHandle.NONE) {
                    val elementVertexOverride = !inObjectFocus && (shift || alt) && target()?.let { t ->
                        screen(t.geometry.points, t, viewport).any { (it - pos).getDistance() < 10f }
                    } == true
                    val objectAnchorOverride = inObjectFocus && handle == BoundingHandle.ANCHOR && (shift || alt || ctrl)
                    if (!elementVertexOverride && !objectAnchorOverride) {
                        if (handle == BoundingHandle.ANCHOR) {
                            activeHandle = handle
                            anchorDragging = true
                            dragging = true
                            return true
                        }
                        val bodyPassThrough = handle == BoundingHandle.BODY && (shift || alt || ctrl)
                        val objectShiftPickPassThrough = inObjectFocus && shift && !alt && !ctrl &&
                            objectPick(pos, viewport, ctrl = false)?.layerId != null
                        if (!bodyPassThrough && !objectShiftPickPassThrough) {
                            val source = editSource ?: return true
                            val targets = transformTargets(source)
                            if (targets.isNotEmpty()) {
                                if (isRigMode && snapDeformationToKeys &&
                                    snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                                        press(pos, viewport, shift, alt, ctrl)
                                    }) return true
                                beginTransformDrag(source, targets, handle, frame, viewport)
                                return true
                            }
                        }
                    }
                }
            }
        }

        // Object Focus object pick & marquee: clicks outside TransformBox (or Shift on body) pick the topmost
        // object/deformer in 1 click, or deselect/marquee on empty space. When TransformBox is hidden (Photoshop
        // "Show Transform Controls" off), dragging directly on the already-selected object's body still moves it.
        if (inObjectFocus && selects) {
            val activeTarget = target()
            val hitsDirectPoint = activeTarget?.kind == "rotation" &&
                screen(activeTarget.geometry.points, activeTarget, viewport).any { (it - pos).getDistance() < 10f }
            if (!hitsDirectPoint) {
                if (!showTransformControls && !shift && !alt && !ctrl && selectionHasExtent) {
                    val pick = objectPick(pos, viewport, ctrl = false)
                    val hitSelected = pick != null && (
                        (pick.layerId != null && pick.layerId in objects && state.selectedDeformerId == null) ||
                            (pick.deformerId != null && pick.deformerId == state.selectedDeformerId)
                        )
                    if (hitSelected) {
                        val source = editSource ?: return true
                        val targets = transformTargets(source)
                        val frame = transformFrame(viewport)
                        if (targets.isNotEmpty() && frame != null) {
                            if (isRigMode && snapDeformationToKeys &&
                                snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                                    press(pos, viewport, shift, alt, ctrl)
                                }) return true
                            beginTransformDrag(source, targets, BoundingHandle.BODY, frame, viewport)
                            return true
                        }
                    }
                }
                return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
            }
        }

        if (tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN) {
            clearPathPointSelection()
            return pressInflatePin(pos, viewport, shift, alt, ctrl)
        }

        if (editsMeshes() && (selects || tool in DEFORM_BRUSH_TOOLS)) {
            clearPathPointSelection()
            return pressEditMeshes(pos, viewport, shift, alt, ctrl)
        }

        val editTarget = target() ?: return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        // Mesh / topology gestures are separate from path handles — drop any lingering path-point grab.
        clearPathPointSelection()
        val brush = tool in DEFORM_BRUSH_TOOLS
        if (brush) {
            val brushPick = resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
            if (brushPick != null) {
                pendingBrushObjectPick = brushPick
                pendingBrushUsesEditMeshes = false
                targetAtPress = editTarget
                original = model
                dragging = true
                shrinkAtPress = inflateInvert xor alt
                activeBrushCenter = pos
                return true
            }
            val brushTargets = deformBrushTargets(model).ifEmpty { listOf(editTarget) }
            if (isRigMode && snapDeformationToKeys) {
                if (snapEditTargetsToNearestKeys(brushTargets.map { it.kind to it.id }) {
                    press(pos, viewport, shift, alt, ctrl)
                }) return true
            }
            targetAtPress = brushTargets.first(); original = model; dragging = true
            shrinkAtPress = inflateInvert xor alt
            if (brushTargets.size == 1 && brushTargets[0].kind == "rotation") {
                dragging = false; error = io.github.psd2live.i18n.tr("editor.rotationBrush"); return true
            }
            try { beginDeformStroke(pos, viewport, model, brushTargets, brushTargets.size > 1) }
            catch (failure: Exception) {
                endMeshStroke(); dragging = false; preview = null; gestureState = null
                targetAtPress = null; original = null; error = failure.message
            }
            return true
        }
        if (isRigMode && selects && snapDeformationToKeys) {
            if (snapEditToNearestKeys(editTarget.kind, editTarget.id) {
                press(pos, viewport, shift, alt, ctrl)
            }) return true
        }
        targetAtPress = editTarget; original = model; dragging = true
        val points = screen(editTarget.geometry.points, editTarget, viewport)

        var picked = points.indices.filter { (points[it] - pos).getDistance() < 10f }.minByOrNull { (points[it] - pos).getDistance() }?.let { setOf(it) }.orEmpty()
        var pickedEdge: MeshElement.Edge? = null
        var pickedFace: Int? = null
        if (pointElementModes() && editTarget.kind == "mesh") {
            when (elementMode) {
                1 -> {
                    pickedEdge = MeshTopology.uniqueEdges(editTarget.indices).minByOrNull { edge -> distanceToSegment(pos, points[edge.endpointLow], points[edge.endpointHigh]) }
                        ?.takeIf { distanceToSegment(pos, points[it.endpointLow], points[it.endpointHigh]) < 8f }
                    picked = pickedEdge?.let { setOf(it.endpointLow, it.endpointHigh) }.orEmpty()
                }
                2 -> {
                    pickedFace = (0 until editTarget.indices.size / 3).firstOrNull { face ->
                        insidePolygon(pos, (0..2).map { points[editTarget.indices[face * 3 + it]] })
                    }
                    picked = pickedFace?.let { MeshTopology.verticesOfTriangle(editTarget.indices, it) }.orEmpty()
                }
            }
        }

        var toggledOff = false
        if (picked.isNotEmpty()) {
            if (pickedEdge != null) {
                toggledOff = shift && pickedEdge in selectedEdges
                selectedEdges = when { alt || toggledOff -> selectedEdges - pickedEdge; shift -> selectedEdges + pickedEdge; else -> setOf(pickedEdge) }
                vertices = selectedEdges.flatMapTo(LinkedHashSet()) { listOf(it.endpointLow, it.endpointHigh) }
            } else if (pickedFace != null) {
                toggledOff = shift && pickedFace in selectedFaces
                selectedFaces = when { alt || toggledOff -> selectedFaces - pickedFace; shift -> selectedFaces + pickedFace; else -> setOf(pickedFace) }
                vertices = selectedFaces.flatMapTo(LinkedHashSet()) { MeshTopology.verticesOfTriangle(editTarget.indices, it) }
            } else {
                toggledOff = shift && picked.all { it in vertices }
                vertices = when {
                    alt || toggledOff -> vertices - picked
                    shift -> vertices + picked
                    picked.all { it in vertices } -> vertices
                    else -> picked
                }
            }
        } else {
            val pendingPick = resolvePendingInEditArtMeshPick(pos, viewport, shift, alt, ctrl)
            pendingEditObjectPick = pendingPick
            marquee = listOf(pos, pos)
            if (pendingPick == null && !shift && !alt) {
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            }
        }
        if (editTarget.kind == "rotation") vertices = if (picked == setOf(1)) setOf(1) else setOf(0, 1)
        if ((alt || toggledOff) && picked.isNotEmpty() && editTarget.kind != "rotation") dragging = false
        // Edge and face picks on a rest mesh drag through the transform gesture too, which is what moves
        // the glued partners of the vertices they cover instead of tearing them off.
        if (selects && picked.isNotEmpty() && !alt && editsMeshGeometry()) {
            val source = editSource ?: return true
            beginTransformDrag(source, transformTargets(source), BoundingHandle.BODY, transformFrame(viewport), viewport)
        }
        return true
    }

    /**
     * A press of the select tool or a deform brush while Edit holds its mesh set. Points of every edited
     * mesh are picked alike, and a glued point is always picked, framed and moved as one.
     */
    private fun pressEditMeshes(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean = false): Boolean {
        val source = editSource ?: return true
        if (tool in DEFORM_BRUSH_TOOLS) {
            val brushPick = resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
            if (brushPick != null) {
                pendingBrushObjectPick = brushPick
                pendingBrushUsesEditMeshes = true
                original = source
                dragging = true
                shrinkAtPress = inflateInvert xor alt
                activeBrushCenter = pos
                return true
            }
            val targets = editMeshTargets(source)
            if (isRigMode && snapDeformationToKeys &&
                snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                    press(pos, viewport, shift, alt, ctrl)
                }
            ) return true
            shrinkAtPress = inflateInvert xor alt
            try { beginMeshStroke(pos, viewport, source) } catch (failure: Exception) {
                endMeshStroke(); dragging = false; preview = null; gestureState = null
                targetAtPress = null; original = null; error = failure.message
            }
            return true
        }
        val picked = pickEditVertex(pos, viewport)
        val pickedSelected = picked != null &&
            weldGroups().members(picked).all { it.index in selection[it.mesh].orEmpty() }
        if (pickedSelected && !shift && !alt) {
            val targets = transformTargets(source)
            if (isRigMode && snapDeformationToKeys &&
                snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                    press(pos, viewport, shift, alt, ctrl)
                }
            ) return true
            beginTransformDrag(source, targets, BoundingHandle.BODY, selectionFrame(viewport), viewport)
            return true
        }
        if (picked == null) {
            val pendingPick = resolvePendingInEditArtMeshPick(pos, viewport, shift, alt, ctrl)
            pendingEditObjectPick = pendingPick
            marquee = listOf(pos, pos)
            if (pendingPick == null && !shift && !alt) selection = emptyMap()
            original = model
            dragging = true
            return true
        }
        selection = mergedSelection(mapOf(picked.mesh to setOf(picked.index)), add = shift, subtract = alt)
        if (alt) return true
        makePrimary(picked.mesh)
        val targets = transformTargets(source)
        if (isRigMode && snapDeformationToKeys &&
            snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                press(pos, viewport, shift, alt, ctrl)
            }
        ) return true
        // A press on a point grabs it straight away, as it does on a single mesh.
        beginTransformDrag(source, targets, BoundingHandle.BODY, selectionFrame(viewport), viewport)
        return true
    }

    fun move(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean = false, ctrl: Boolean = false) {
        val effectiveCtrl = ctrl || ctrlAtPress
        this.viewport = viewport
        updateHover(pos, viewport, ctrl, shift)
        shrinks = if (dragging && tool == CanvasTool.INFLATE) shrinkAtPress else inflateInvert xor alt
        weightAltHeld = alt
        if (!dragging || busy) return
        swingHandle?.let { handle -> dragSwing(handle, pos, viewport); previous = pos; return }
        if (interiorTool.dragging) { interiorTool.move(pos, viewport); previous = pos; return }
        if (featureTool.dragging) { featureTool.move(pos, viewport); previous = pos; return }
        if (simObstacleTool.dragging) { simObstacleTool.move(pos, viewport, shift); previous = pos; return }
        if (simCollisionPaintTool.dragging) { simCollisionPaintTool.move(pos, viewport); previous = pos; return }
        if (simTextureDirectionTool.dragging) { simTextureDirectionTool.move(pos, viewport); previous = pos; return }
        val pendingPick = pendingEditObjectPick
        if (pendingPick != null) {
            if ((pos - pendingPick.startPos).getDistance() <= EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX) {
                return
            }
            // Dragging past threshold commits to a pure vertex marquee on the currently edited mesh(es).
            pendingEditObjectPick = null
            if (!additive && !subtractive) {
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            }
        }
        val pendingBrush = pendingBrushObjectPick
        if (pendingBrush != null) {
            val dist = (pos - pendingBrush.startPos).getDistance()
            val timedOut = gestureClockMs() - pendingBrush.pressedAtMs > BRUSH_CLICK_MAX_MS
            if (dist <= EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX && !timedOut) {
                return
            }
            // Past click threshold or hold duration: stay on current target(s) and sculpt normally.
            pendingBrushObjectPick = null
            if (tool in DEFORM_BRUSH_TOOLS && meshStroke == null) {
                if (!startDeferredDeformStroke(pendingBrush.startPos, viewport, shift, alt, effectiveCtrl)) {
                    pendingBrushUsesEditMeshes = false
                    return
                }
            }
            pendingBrushUsesEditMeshes = false
        }
        if (tool in DEFORM_BRUSH_TOOLS && meshStroke == null && !cageDragging && !cageAnchorDragging && !boxDrag &&
            inflatePinDragHandle == InflatePinHandle.NONE && poseDrag == null
        ) {
            return
        }
        moved = moved || (pos - start).getDistance() > 2f
        if (!moved) return
        if (!flushingDrag && canCoalesceActiveDrag(shift)) {
            pendingDragPos = pos
            pendingDragViewport = viewport
            pendingDragShift = shift
            pendingDragAlt = alt
            pendingDragCtrl = ctrl
            hasPendingDragState = true
            requestLiveRedraw()
            return
        } else if (!flushingDrag) {
            hasPendingDragState = false
            pendingDragViewport = null
        }

        if (cageAnchorDragging) {
            cageAtPress?.let { base ->
                transformCage = base.withAnchorDraggedTo(pos, viewport)
                notifyOverlayDraw()
            }
            previous = pos
            return
        }

        if (cageDragging) {
            moveCageDrag(pos, viewport, shift, alt, effectiveCtrl)
            previous = pos
            return
        }

        if (inflatePinDragHandle != InflatePinHandle.NONE) {
            dragInflatePin(pos, viewport)
            previous = pos
            return
        }

        if (poseDrag != null) {
            dragPose(pos, viewport, ik = shift)
            previous = pos
            return
        }

        if (anchorDragging) {
            selectionFrame(viewport)?.let { frame ->
                transformAnchor = frame.anchorDraggedTo(pos)?.let { anchorKey() to it }
            }
            return
        }

        if (tool == CanvasTool.ARTMESH_SPLIT && dragArtMeshSplit(pos, viewport, altHeld)) {
            previous = pos
            return
        }
        if (meshAddDragStartVertex != null) {
            meshAddDragCurrent = pos
            if ((pos - meshAddPressPos).getDistance() >= 4f) meshAddDragMoved = true
            targetAtPress?.let { t -> hoverMeshAdd(pos, t, viewport) }
            previous = pos
            return
        }
        if (meshErasing) {
            targetAtPress?.let { t ->
                val r = (radius * viewport.scale).toFloat()
                val pts = screen(t.geometry.points, t, viewport)
                val hitVerts = pts.indices.filterTo(LinkedHashSet()) { idx ->
                    val frac = CanvasGestureGeometry.project(pts[idx], previous, pos)
                    (pts[idx] - (previous + (pos - previous) * frac)).getDistance() <= r
                }
                meshEraserVertices = meshEraserVertices + hitVerts
                val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
                val roles = mesh?.let { MeshMeshingOps.classifyEdges(it.indices, it.meshing) }.orEmpty()
                val hitEdges = edgesWithin(previous, pos, t, viewport).filterTo(LinkedHashSet()) { e ->
                    val role = roles[e]
                    role == MeshEdgeRole.USER || role == MeshEdgeRole.SUPPORT || role == MeshEdgeRole.BOUNDARY
                }
                meshEraserEdges = meshEraserEdges + hitEdges
            }
            previous = pos
            return
        }
        if (meshDeleteClickPending) {
            cursor = pos
            previous = pos
            return
        }

        if (subdividing) {
            targetAtPress?.let { t -> subdivideEdges = subdivideEdges + edgesWithin(previous, pos, t, viewport) }
            previous = pos
            return
        }

        if (glueStroking) {
            accumulateGlueHits(previous, pos, viewport)
            previous = pos
            return
        }

        if (weightStroking) {
            cursor = pos
            dragWeightTool(previous, pos, viewport)
            previous = pos
            return
        }

        if (hierarchyMode == EditHierarchyMode.PAINT && isPainting) {
            paintStrokeCurrent = pos
            // A pick scrubs: the colour follows the pointer for as long as the button is held.
            if (isSampling) {
                pickColorAt(pos, viewport, secondary = samplingSecondary)
            } else if (tool in PAINT_BRUSH_TOOLS) {
                // The stabilizer's tip trails the pointer; with it off the tip is the pointer.
                val tipAt = paintStabilizerInHand?.add(pos.x, pos.y)?.let { Offset(it.first, it.second) } ?: pos
                applyLiveSegment(lastPaintPoint ?: tipAt, tipAt, erase = tool == CanvasTool.PAINT_ERASER)
                lastPaintPoint = tipAt
            } else if (tool == CanvasTool.PAINT_SELECT) {
                movePaintSelect(pos, viewport)
            } else if (tool == CanvasTool.PAINT_TRANSFORM) {
                movePaintTransform(pos, viewport, shift, alt)
            }
            return
        }

        if (placement != null && placementHandle != PlacementHandle.NONE && placementDragStart != null && placementDragSnapshot != null) {
            applyPlacementDrag(pos, viewport, shift, alt)
            return
        }

        if (activeBezierHandle != null) {
            val (br, bc, dir) = activeBezierHandle!!
            val t = targetAtPress ?: return; val source = original ?: return
            val handleStart = activeBezierHandleStart ?: start
            val (lx, ly) = local(handleStart + (straightened(pos, shift) - start), t, viewport)
            bezierState?.moveHandle(br, bc, dir, lx, ly, smooth = !alt)
            val warp = source.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id } ?: return
            val evaluated = bezierState?.evaluateLattice(warp.rows, warp.columns)?.also { points ->
                require(points.size == bezierResidual.size); for (index in points.indices) points[index] += bezierResidual[index]
            } ?: return
            // Keep the authored handles when this lattice is committed. Reconstructing them
            // from sampled anchors would straighten the curves before the next gesture.
            bezierSourcePoints = evaluated.copyOf()
            val cmd = SceneBezierEdits.materialize(source, t.id, coordinate(t), pose,
                SceneBezierEdits.Controls(requireNotNull(bezierState), bezierResidual), preserveChildren = effectiveCtrl)
            preview = SceneCommandApplier.apply(source, cmd); pending = cmd; previous = pos
            return
        }

        if (activeBezierAnchor != null) {
            val (br, bc) = activeBezierAnchor!!
            val t = targetAtPress ?: return; val source = original ?: return
            val at = straightened(pos, shift)
            val (lx, ly) = local(at, t, viewport)
            val (prevLx, prevLy) = local(previous, t, viewport)
            bezierState?.moveAnchor(br, bc, lx - prevLx, ly - prevLy)
            val warp = source.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id } ?: return
            val evaluated = bezierState?.evaluateLattice(warp.rows, warp.columns)?.also { points ->
                require(points.size == bezierResidual.size); for (index in points.indices) points[index] += bezierResidual[index]
            } ?: return
            bezierSourcePoints = evaluated.copyOf()
            val cmd = SceneBezierEdits.materialize(source, t.id, coordinate(t), pose,
                SceneBezierEdits.Controls(requireNotNull(bezierState), bezierResidual), preserveChildren = effectiveCtrl)
            // The anchor moves by steps from the last point, so that point is the straightened one.
            preview = SceneCommandApplier.apply(source, cmd); pending = cmd; previous = at
            return
        }

        if (tool == CanvasTool.BRUSH_SELECT && editsMeshes()) {
            val r = (radius * viewport.scale).toFloat()
            val from = previous
            val hits = editVerticesWhere(viewport) { (it - pos).getDistance() <= r || distanceToSegment(it, from, pos) <= r }
            selection = mergedSelection(hits, add = !alt, subtract = alt)
            previous = pos
            return
        }

        if (tool == CanvasTool.BRUSH_SELECT) {
            val t = target() ?: return
            val points = screen(t.geometry.points, t, viewport)
            val r = (radius * viewport.scale).toFloat()
            val hits = points.indices.filter { (points[it] - pos).getDistance() <= r || distanceToSegment(points[it], previous, pos) <= r }.toSet()
            vertices = if (alt) vertices - hits else vertices + hits
            previous = pos
            return
        }

        if (marquee.isNotEmpty()) {
            marquee = if (selectionStyle == SelectionStyle.LASSO) marquee + pos else listOf(start, pos)
            return
        }

        if (meshStroke != null) {
            try { moveMeshStroke(pos, viewport, shift, effectiveCtrl) } catch (failure: Exception) {
                endMeshStroke(); dragging = false; preview = null; pending = null; pendingObjects = emptyList()
                targetAtPress = null; original = null; gestureState = null; error = failure.message
            }
            return
        }

        val t = targetAtPress ?: return; val source = original ?: return
        // Shift keeps a move straight; a box's scale and a rotation's arm already give it a meaning of their own.
        val straight = shift && if (boxDrag) activeHandle == BoundingHandle.BODY else !(t.kind == "rotation" && vertices == setOf(1))
        @Suppress("NAME_SHADOWING") val pos = snappedDrag(pos, t, viewport).let { if (straight) straightened(it, true) else it }

        try {
            if (boxDrag) {
                val targets = objectTargets.ifEmpty { listOfNotNull(t) }
                if (targets.isEmpty() || initialScreenPoints.size != targets.size) return
                val editing = editsMeshGeometry()
                // A selection that spans one point - a vertex, or a glued point - has no box; it is dragged
                // directly, which is only meaningful for the Edit / multi-mesh Element point tools.
                val b0 = initialBounds
                if (b0 == null && !editing && !editsMeshes()) return
                val result = b0?.let {
                    TransformDrag(activeHandle, it, framePivotAtPress, frameAngleAtPress, start, frameAnchorAtPress).apply(pos, axis, shift, alt)
                }
                if (result != null) {
                    currentDragBounds = result.bounds
                    frameAngle = result.frameAngle
                }
                val delta = pos - start
                val worlds = targets.map { it.mapping.localToWorld(it.geometry.points) }
                val movedSets = targets.mapIndexed { itemIndex, item ->
                    val indices = dragIndices.getOrElse(itemIndex) { (0 until item.count).toSet() }
                    val world = worlds[itemIndex]
                    val pressPoints = initialScreenPoints[itemIndex]
                    val moved = HashSet<Int>()
                    for (i in indices) {
                        if (i !in pressPoints.indices) continue
                        val dest = result?.destination(pressPoints[i]) ?: (pressPoints[i] + delta)
                        world[i * 2] = ((dest.x - viewport.offsetX) / viewport.scale).toFloat()
                        world[i * 2 + 1] = -((dest.y - viewport.offsetY) / viewport.scale).toFloat()
                        moved += i
                    }
                    // Soft selection: each point around the picked ones takes its share of the move its own place makes.
                    softWeightsAtPress.getOrNull(itemIndex)?.let { weights ->
                        for (i in pressPoints.indices) {
                            val w = weights.getOrElse(i) { 0f }
                            if (i in indices || w <= 0f) continue
                            val full = result?.destination(pressPoints[i]) ?: (pressPoints[i] + delta)
                            val dest = pressPoints[i] + (full - pressPoints[i]) * w
                            world[i * 2] = ((dest.x - viewport.offsetX) / viewport.scale).toFloat()
                            world[i * 2 + 1] = -((dest.y - viewport.offsetY) / viewport.scale).toFloat()
                            moved += i
                        }
                    }
                    moved
                }
                // A glued point is one point: all of its members land on one spot, whatever the gesture.
                if (editing) keepWeldsTogether(targets, worlds, movedSets)
                val localPointsList = targets.mapIndexed { itemIndex, item ->
                    item.mapping.worldToLocalLinearized(worlds[itemIndex], item.geometry.points, item.geometry.points, movedSets[itemIndex])
                }
                val frozenCtrl = effectiveCtrl
                pendingObjectsBacking = emptyList()
                pendingObjectsSupplier = {
                    targets.mapIndexed { itemIndex, item -> geometryCommand(item, localPointsList[itemIndex], frozenCtrl) }
                }
                pendingLayers = null
                pendingLayerArgs = if (objectMode && !editing) PendingLayerMoveArgs(targets, worlds, movedSets) else null
                var nextPreview = source
                for (itemIndex in targets.indices) {
                    nextPreview = applyGeometryCommandDirect(nextPreview, targets[itemIndex], localPointsList[itemIndex], ctrl = frozenCtrl)
                }
                preview = nextPreview
                return
            }

            if (pathDragging && activePath != null && pathPoint >= 0 && pathPointsInteractive()) {
                val path = source.deformPaths.firstOrNull { it.id == activePath }
                if (path != null && pathPoint in path.points.indices) {
                    val seed = DeformPathTools.positions(path, t.geometry.points)[pathPoint]
                    val dest = local(pos, t, viewport, seed)
                    if (hierarchyMode == EditHierarchyMode.DEFORM) {
                        val points = DeformPathTools.positions(path, t.geometry.points).toMutableList()
                        points[pathPoint] = dest
                        val cmd = geometryCommand(t, DeformPathTools.deform(t.geometry.points, source.deformPaths, path.id, points, io.github.psd2live.rig.model.deformPathCanvasScaleRig(source, source.drawables.single { it.id == path.drawableId })))
                        preview = SceneCommandApplier.apply(source, cmd)
                        pending = cmd
                    } else {
                        // EDIT / create: rebind control point only — mesh geometry stays put.
                        val corner = path.points[pathPoint].corner
                        val rebound = DeformPathTools.bind(t.geometry.points, t.indices, dest.first, dest.second, corner)
                        val updated = path.copy(
                            points = path.points.mapIndexed { i, p -> if (i == pathPoint) rebound else p },
                        )
                        val cmd = SceneCommandApplier.encodeDeformPath(updated)
                        preview = SceneCommandApplier.apply(source, cmd)
                        pending = cmd
                    }
                    previous = pos
                    return
                }
            }

            if (t.kind == "rotation" && 0 in vertices) {
                // The pivot is parent-local, but the arm is a rigid model-unit offset.
                // Translating both as warp UV points changes the arm's angle and length.
                val base = t.geometry.points
                val pivot = screen(base, t, viewport)[0] + (pos - start)
                val moved = placementScreenToLocal(pivot, viewport, t.mapping, base[0] to base[1])
                val dx = moved.first - base[0]
                val dy = moved.second - base[1]
                val pts = floatArrayOf(moved.first, moved.second, base[2] + dx, base[3] + dy)
                pendingBacking = null
                pendingSupplier = { geometryCommand(t, pts) }
                preview = applyGeometryCommandDirect(source, t, pts); previous = pos
                return
            }

            if (t.kind == "rotation" && vertices == setOf(1)) {
                val base = t.geometry.points
                val origin = Offset(base[0], base[1])
                val arm = Offset(base[2], base[3])
                val pointer = local(pos, t, viewport, base[2] to base[3]).let { Offset(it.first, it.second) }
                val endpoint = if (alt) {
                    origin + (arm - origin) * ((pointer - origin).getDistance().coerceAtLeast(1e-4f) / (arm - origin).getDistance().coerceAtLeast(1e-4f))
                } else CanvasGestureGeometry.direction(origin, pointer, (arm - origin).getDistance(), shift)
                if ((endpoint - origin).getDistance() < 1e-5f) return
                val pts = floatArrayOf(origin.x, origin.y, endpoint.x, endpoint.y)
                val keepScale = !alt
                pendingBacking = null
                pendingSupplier = {
                    if (!keepScale) geometryCommand(t, pts)
                    else JsonObject(geometryCommand(t, pts) + ("keep_scale" to JsonPrimitive(true)))
                }
                preview = applyGeometryCommandDirect(source, t, pts, keepScale = keepScale); previous = pos
                return
            }

            // Brush gestures use the captured neutral session above. This is the select-tool translation.
            val base = t.geometry.points
            val points = screen(base, t, viewport); val world = t.mapping.localToWorld(base)
            val picked = vertices.filter { it in points.indices }.toSet()
            val delta = pos - start
            if (picked.isEmpty()) { previous = pos; return }
            // Soft selection carries the points around the picked ones by their share of the move.
            val weights = if (softSelectionActive()) softSelectionWeights(points, picked, (softRadius * viewport.scale).toFloat(), brushFalloff) else null
            val affected = if (weights == null) picked else points.indices.filterTo(HashSet()) { weights[it] > 0f }
            for (i in affected) {
                val destination = points[i] + delta * (weights?.get(i) ?: 1f)
                world[i * 2] = ((destination.x - viewport.offsetX) / viewport.scale).toFloat()
                world[i * 2 + 1] = -((destination.y - viewport.offsetY) / viewport.scale).toFloat()
            }
            val localPts = t.mapping.worldToLocal(world, base, affected)
            val frozenCtrl = effectiveCtrl
            pendingBacking = null
            pendingSupplier = { geometryCommand(t, localPts, frozenCtrl) }
            preview = applyGeometryCommandDirect(source, t, localPts, ctrl = frozenCtrl); previous = pos
        } catch (e: Exception) { error = e.message }
    }

    fun release() {
        try { releaseGesture() }
        finally {
            if (!busy) { capturedEditPose = null; capturedCorrectionMode = null; capturedEditStage = null }
            val restore = pendingSpringRestoreTool
            if (restore != null && !dragging) {
                pendingSpringRestoreTool = null
                activateTool(restore)
            }
        }
    }

    private fun releaseGesture() {
        flushPendingDrag()
        dragEvaluatedThisFrame = false
        if (!dragging) return
        if (anchorDragging) {
            anchorDragging = false
            dragging = false
            activeHandle = BoundingHandle.NONE
            return
        }
        if (cageAnchorDragging) {
            cageAnchorDragging = false
            dragging = false
            activeCageHandle = CageHandle.None
            cageAtPress = null
            return
        }
        if (cageDragging) {
            releaseCageDrag()
            return
        }
        if (inflatePinDragHandle != InflatePinHandle.NONE) {
            inflatePinDragHandle = InflatePinHandle.NONE
            dragging = false
            return
        }
        if (swingHandle != null) {
            swingHover = swingHandle
            swingHandle = null
            dragging = false
            return
        }
        if (interiorTool.dragging) {
            interiorTool.release()
            dragging = false
            return
        }
        if (featureTool.dragging) {
            featureTool.release()
            dragging = false
            return
        }
        if (simObstacleTool.dragging) {
            simObstacleTool.release()
            dragging = false
            return
        }
        if (simCollisionPaintTool.dragging) {
            simCollisionPaintTool.release()
            dragging = false
            return
        }
        if (simTextureDirectionTool.dragging) {
            simTextureDirectionTool.release()
            dragging = false
            return
        }
        if (poseDrag != null) {
            endPose()
            dragging = false
            return
        }
        if (tool == CanvasTool.ARTMESH_SPLIT && releaseArtMeshSplit()) {
            return
        }
        if (meshAddDragStartVertex != null) {
            viewport?.let { releaseMeshAdd(it) } ?: cancel()
            return
        }
        if (meshErasing || meshDeleteClickPending) {
            viewport?.let { releaseMeshDelete(it) } ?: cancel()
            return
        }

        if (subdividing) {
            subdividing = false
            dragging = false
            val covered = subdivideEdges
            subdivideEdges = emptySet()
            targetAtPress = null; original = null
            if (covered.isNotEmpty()) topology("subdivide", edges = covered)
            return
        }

        if (weightStroking) {
            val pendingBrush = pendingBrushObjectPick
            pendingBrushObjectPick = null
            pendingBrushUsesEditMeshes = false
            weightStroking = false
            dragging = false
            if (pendingBrush != null && !moved && weightStroke.isEmpty()) {
                val isShortClick = gestureClockMs() - pendingBrush.pressedAtMs <= BRUSH_CLICK_MAX_MS
                weightStroke = emptyMap()
                weightGradient = null
                weightStrokePose = null
                weightStrokePoints.clear()
                if (isShortClick) applyPendingBrushArtMeshPick(pendingBrush)
                return
            }
            commitWeightStroke()
            return
        }

        if (glueStroking) {
            glueStroking = false
            dragging = false
            val hitsA = glueStrokeA
            val hitsB = glueStrokeB
            glueStrokeA = emptySet()
            glueStrokeB = emptySet()
            if (hitsA.isEmpty() && hitsB.isEmpty()) return
            // Weights and ungluing only touch pairs that exist; without a glue there is nothing to do.
            val onlyPairs = glueSubTool == GlueSubTool.WEIGHT || (glueSubTool == GlueSubTool.BRUSH && glueErasing)
            if (onlyPairs && !glueAlreadyBound()) return
            when (glueSubTool) {
                GlueSubTool.WEIGHT -> commitGlueEdit("weights", hitsA, hitsB)
                GlueSubTool.REMERGE -> commitGlueEdit("remerge", hitsA, hitsB)
                GlueSubTool.BRUSH -> commitGlueEdit(if (glueErasing) "unglue" else "brush", hitsA, hitsB)
            }
            return
        }

        if (hierarchyMode == EditHierarchyMode.PAINT && isPainting) {
            val session = paintSession
            val vp = viewport

            // The gesture ends here whatever landing it throws: the error is shown and the tool is free again.
            try { if (session != null && vp != null) {
                val clip = java.awt.Rectangle(0, 0, session.docWidth, session.docHeight)
                when {
                    isSampling -> Unit // a pick draws nothing, so there is no stroke to record
                    tool in PAINT_BRUSH_TOOLS -> {
                        // The pixels are already on the layer: this is what makes the gesture one
                        // stroke in the history rather than one per segment.
                        val toolName = when (tool) {
                            CanvasTool.PAINT_ERASER -> tr("editor.paint.strokeEraser")
                            CanvasTool.PAINT_PENCIL -> tr("editor.paint.strokePencil")
                            CanvasTool.PAINT_BLUR -> tr("editor.paint.strokeBlur")
                            else -> tr("editor.paint.strokeBrush")
                        }
                        // The stabilized tip catches up with where the pointer came up.
                        paintStabilizerInHand?.finish()?.forEach { (x, y) ->
                            val tipAt = Offset(x, y)
                            applyLiveSegment(lastPaintPoint ?: tipAt, tipAt, erase = tool == CanvasTool.PAINT_ERASER)
                            lastPaintPoint = tipAt
                        }
                        paintStabilizerInHand = null
                        session.recordStroke(toolName)
                    }
                    tool == CanvasTool.PAINT_SELECT -> releasePaintSelect(vp)
                    tool == CanvasTool.PAINT_TRANSFORM -> paintTransformHandle = null
                    tool == CanvasTool.PAINT_GRADIENT -> releasePaintGradient(vp)
                    tool == CanvasTool.PAINT_SHAPE -> {
                        val s = paintStrokeStart
                        val c = paintStrokeCurrent
                        // The corners are in canvas space and not clipped to the layer: a shape dragged
                        // off the edge is still the shape the artist drew, and the raster trims it.
                        val p0 = if (s != null) screenToCanvasPoint(s, vp) else null
                        val p1 = if (c != null) screenToCanvasPoint(c, vp) else null
                        val shape = paintShape
                        if (p0 != null && p1 != null) {
                            val x0 = floor(p0.first).toInt()
                            val y0 = floor(p0.second).toInt()
                            val x1 = floor(p1.first).toInt()
                            val y1 = floor(p1.second).toInt()
                            val shapeStrokeWidth = (paintSize / paintPixelsPerUnit).coerceIn(1f, 512f)
                            session.shape(x0, y0, x1, y1, shape, paintColor, paintOpacity,
                                shapeStrokeWidth, paintShapeFilled && shape.canFill, tr(shape.strokeLabelKey), paintLockAlpha)
                        }
                    }
                    else -> {}
                }
            } } finally {
                isSampling = false
                isPainting = false
                paintStrokeStart = null
                paintStrokeCurrent = null
                paintStabilizerInHand = null
                dragging = false
                targetAtPress = null
                original = null
            }
            return
        }

        val pendingBrush = pendingBrushObjectPick
        if (pendingBrush != null) {
            pendingBrushObjectPick = null
            pendingBrushUsesEditMeshes = false
            val isShortClick = !moved && gestureClockMs() - pendingBrush.pressedAtMs <= BRUSH_CLICK_MAX_MS
            dragging = false; ctrlAtPress = false
            activeBrushWeights = null; activeBrushCenter = null; endMeshStroke()
            pending = null; pendingObjects = emptyList(); objectTargets = emptyList()
            targetAtPress = null; original = null; preview = null; gestureState = null
            endTransformBox()
            if (isShortClick) applyPendingBrushArtMeshPick(pendingBrush)
            return
        }

        if (meshStroke != null) { finishDeformStroke(); return }

        dragging = false; ctrlAtPress = false; axis = null; activeHandle = BoundingHandle.NONE
        initialBounds = null
        initialScreenPoints = emptyList()
        boxDrag = false; dragIndices = emptyList(); softWeightsAtPress = emptyList()
        activeBrushWeights = null; activeBrushCenter = null; endMeshStroke()
        endPathDrag()

        if (placementHandle != PlacementHandle.NONE) {
            placementHandle = PlacementHandle.NONE
            placementDragStart = null
            placementDragSnapshot = null
            return
        }

        if (activeBezierAnchor != null || activeBezierHandle != null) {
            activeBezierAnchor = null
            activeBezierHandle = null
            activeBezierHandleStart = null
            val cmd = pending
            if (moved && cmd != null) {
                commit(cmd)
            } else {
                preview = null; gestureState = null
            }
            pending = null; targetAtPress = null; original = null
            return
        }

        if (brushSelecting) {
            brushSelecting = false
            return
        }

        val pendingPick = pendingEditObjectPick
        if (pendingPick != null) {
            pendingEditObjectPick = null
            marquee = emptyList()
            targetAtPress = null
            original = null
            gestureState = null
            if (!moved) {
                applyPendingInEditArtMeshPick(pendingPick)
            }
            endTransformBox()
            return
        }

        if (marquee.isNotEmpty()) { endTransformBox(); return }

        val cmd = pending
        val deferredArgs = pendingLayerArgs; pendingLayerArgs = null
        val layers = pendingLayers ?: deferredArgs?.let { wholeLayerTransform(it.targets, it.worlds, it.movedSets) }
        pendingLayers = null
        if (moved && layers != null) commitLayerTransform(layers)
        else if (moved && pendingObjects.isNotEmpty()) { if (!commitBatch(pendingObjects)) preview = null }
        else if (moved && cmd != null) { if (!commitBatch(listOf(cmd))) preview = null }
        else { preview = null; gestureState = null; endTransformBox() }
        pendingObjects = emptyList(); objectTargets = emptyList()
        pending = null; targetAtPress = null; original = null
    }

    /**
     * Starts the Photoshop-style Alt + right-drag brush gesture. Returns false when the active tool has no brush
     * parameters, so the caller leaves the event unhandled. Both values are recomputed from the press anchor on
     * every move, so dragging past a clamp and back re-enters smoothly instead of sticking.
     */
    fun beginBrushAdjust(pos: Offset, shift: Boolean = false): Boolean {
        if (adjustingBrush || dragging) return false
        val painting = paintBrushActive
        val meshEraser = tool == CanvasTool.MESH_DELETE && meshDeleteSubTool == MeshDeleteSubTool.ERASER
        if (!painting && !meshEraser && tool != CanvasTool.BRUSH && tool != CanvasTool.SMOOTH && tool != CanvasTool.INFLATE &&
            tool != CanvasTool.SUBDIVIDE && tool != CanvasTool.BRUSH_SELECT && tool != CanvasTool.GLUE &&
            tool != CanvasTool.WEIGHT_PAINT && tool != CanvasTool.SIM_COLLISION_PAINT && tool != CanvasTool.SIM_TEXTURE_DIRECTION
        ) return false
        adjustingBrush = true
        brushAxis = when {
            // A paint tip has no angle, so Shift latches its third parameter - the opacity - instead,
            // which is the same pairing Photoshop uses for its Shift + right-drag.
            painting && shift -> BrushAdjustAxis.OPACITY
            painting -> null
            meshEraser -> BrushAdjustAxis.RADIUS
            tool == CanvasTool.SUBDIVIDE || tool == CanvasTool.BRUSH_SELECT || tool == CanvasTool.GLUE ||
                tool == CanvasTool.SIM_COLLISION_PAINT || tool == CanvasTool.SIM_TEXTURE_DIRECTION -> null
            shift && brushShape != BrushShape.CIRCLE -> BrushAdjustAxis.ANGLE
            else -> null
        }
        brushAnchor = pos
        brushRadiusAtStart = when (tool) {
            CanvasTool.SIM_COLLISION_PAINT -> simCollisionPaintTool.brushRadius
            CanvasTool.SIM_TEXTURE_DIRECTION -> simTextureDirectionTool.brushRadius
            else -> radius
        }
        brushHardnessAtStart = if (tool == CanvasTool.SIM_COLLISION_PAINT) simCollisionPaintTool.brushStrength else hardness
        brushAngleAtStart = brushAngle
        paintSizeAtStart = paintSize
        paintHardnessAtStart = paintHardness
        paintOpacityAtStart = paintOpacity
        // Freeze the outline at the press point, and pin the ring colour with it: the viewport stops calling
        // move() for the duration, so nothing else refreshes either. The size change is then judged against
        // fixed artwork instead of an outline sliding along under the cursor.
        cursor = pos
        shrinks = inflateInvert
        return true
    }

    /**
     * Applies the drag to whichever parameter the gesture latched onto. The axis is decided once, from the
     * first movement past [BRUSH_AXIS_LOCK_PX], so radius and hardness are never adjusted together and a
     * mostly-horizontal drag cannot nudge hardness by accident.
     */
    fun updateBrushAdjust(pos: Offset) {
        if (!adjustingBrush) return
        val dx = pos.x - brushAnchor.x
        val dy = pos.y - brushAnchor.y
        if (brushAxis == null) {
            val ax = abs(dx); val ay = abs(dy)
            val travel = max(ax, ay)
            if (travel < BRUSH_AXIS_LOCK_PX) return
            // A diagonal start waits until one direction clearly dominates; only a long diagonal drag is
            // settled by the larger component.
            val clear = ax >= ay * BRUSH_AXIS_DOMINANCE || ay >= ax * BRUSH_AXIS_DOMINANCE
            if (!clear && travel < BRUSH_AXIS_FORCE_PX) return
            brushAxis = if (ax >= ay) BrushAdjustAxis.RADIUS else BrushAdjustAxis.HARDNESS
            // The adjustment starts from where the axis was decided, so the travel spent deciding does not
            // land as a jump.
            brushAnchor = pos
            return
        }
        if (paintBrushActive) {
            when (brushAxis) {
                BrushAdjustAxis.RADIUS -> paintSize = (paintSizeAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(1f, brushSizeLimit)
                BrushAdjustAxis.HARDNESS -> paintHardness = (paintHardnessAtStart + dy / BRUSH_HARDNESS_SPAN_PX).coerceIn(0f, 1f)
                BrushAdjustAxis.OPACITY -> paintOpacity = (paintOpacityAtStart + dy / BRUSH_HARDNESS_SPAN_PX).coerceIn(0.01f, 1f)
                BrushAdjustAxis.ANGLE, null -> Unit
            }
            return
        }
        if (tool == CanvasTool.SIM_COLLISION_PAINT) {
            when (brushAxis) {
                BrushAdjustAxis.RADIUS -> {
                    simCollisionPaintTool.brushRadius = (brushRadiusAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(8f, 180f)
                    simCollisionPaintTool.hover(cursor ?: brushAnchor)
                }
                BrushAdjustAxis.HARDNESS -> {
                    simCollisionPaintTool.brushStrength = (brushHardnessAtStart + dy / BRUSH_HARDNESS_SPAN_PX).coerceIn(0.05f, 1f)
                }
                else -> Unit
            }
            return
        }
        if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) {
            if (brushAxis == BrushAdjustAxis.RADIUS) {
                simTextureDirectionTool.brushRadius = (brushRadiusAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(8f, 180f)
                simTextureDirectionTool.hover(cursor ?: brushAnchor)
            }
            return
        }
        when (brushAxis) {
            BrushAdjustAxis.RADIUS -> radius = (brushRadiusAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(4f, brushSizeLimit)
            BrushAdjustAxis.HARDNESS -> hardness = (brushHardnessAtStart + dy / BRUSH_HARDNESS_SPAN_PX * 0.95f).coerceIn(0f, 0.95f)
            BrushAdjustAxis.ANGLE -> brushAngle = (brushAngleAtStart + dx * 0.75f).mod(360f)
            BrushAdjustAxis.OPACITY, null -> Unit
        }
    }

    /** Ends the gesture; [cancel] restores the values captured at press (Esc, tool switch, focus loss). */
    fun endBrushAdjust(cancel: Boolean) {
        if (!adjustingBrush) return
        adjustingBrush = false
        brushAxis = null
        if (cancel) {
            when (tool) {
                CanvasTool.SIM_COLLISION_PAINT -> {
                    simCollisionPaintTool.brushRadius = brushRadiusAtStart
                    simCollisionPaintTool.brushStrength = brushHardnessAtStart
                }
                CanvasTool.SIM_TEXTURE_DIRECTION -> simTextureDirectionTool.brushRadius = brushRadiusAtStart
                else -> {
                    radius = brushRadiusAtStart
                    hardness = brushHardnessAtStart
                    brushAngle = brushAngleAtStart
                }
            }
            paintSize = paintSizeAtStart
            paintHardness = paintHardnessAtStart
            paintOpacity = paintOpacityAtStart
        }
    }

    /**
     * Zero-friction double-click handler on the main canvas:
     * - Editing states (Element Focus in DEFORM, or Mesh Topology EDIT mode) when not actively mid-polyline:
     *   double-clicking ANYWHERE on the canvas (on-object, on another object, or on empty space) immediately
     *   exits back to Object Focus (`DEFORM + OBJECT`).
     * - Rig (DEFORM) Object Focus + ArtMesh/Warp -> enter Element Focus on that object in-place (stays in DEFORM
     *   for Keyform editing, NEVER switches to EDIT Rest topology).
     * - SIMULATE / PAINT + another ArtMesh -> switch target in-place (topmost hit only, no cycling);
     *   PAINT / SKELETON + empty canvas -> return to DEFORM Object Focus.
     */
    fun doubleClick(pos: Offset, viewport: CanvasViewport): Boolean {
        if (!editable || busy || space || viewModel.isSnappingParameters) return false
        if (placement != null || viewModel.swingSession != null) return false
        val midPolyline = drawingPath || draft.isNotEmpty() || knifeDraft.isNotEmpty() ||
            splitDragState != null || splitSession?.drawingCurve == true
        if (midPolyline) return false
        this.viewport = viewport
        dismissPickMenu()

        // Double-clicking the TransformCage pivot anchor resets it back to the cage centroid.
        if (drawsTransformBox) {
            val cage = activeTransformCage()
            if (cage != null && cage.hitTest(pos, viewport, revealedCageAnchors(), includeBody = false) == CageHandle.Anchor) {
                transformCage = cage.copy(anchorWorld = cage.pivotWorld)
                notifyOverlayDraw()
                return true
            }
        }

        // Always use the topmost candidate (never RigCanvasSupport.nextLayer) so double-click NEVER penetrates or cycles.
        val topLayerId = layerCandidates(pos, viewport).firstOrNull()
            ?.takeIf { target(model, it, null)?.kind == "mesh" }

        // Deform brushes in Rig mode (Object or Element Focus): double-clicking another ArtMesh switches target in-place
        // without exiting Element Focus or dropping the brush!
        if (isRigMode && tool in DEFORM_BRUSH_TOOLS && topLayerId != null) {
            val isDifferent = topLayerId != state.selectedLayerId || state.selectedDeformerId != null
            if (isDifferent) {
                deselectSkeleton()
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                objects = setOf(topLayerId)
                selectLayer(topLayerId)
                return true
            }
        }

        if (inElementFocus) {
            return exitElementFocus()
        }
        if (hierarchyMode == EditHierarchyMode.EDIT) {
            setHierarchyMode(EditHierarchyMode.DEFORM)
            return true
        }

        if (tool in CREATION_TOOLS && tool != CanvasTool.GLUE) return false

        if (isRigMode && inObjectFocus) {
            val badgeId = deformerHitAt(pos, viewport)
            if (badgeId != null && target(model, null, badgeId)?.kind == "warp") {
                deselectSkeleton()
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                applyObjectPick(HierarchyPick(deformerId = badgeId), null)
                return enterElementFocus()
            }
            val current = target()
            if (current?.kind == "warp") {
                val frame = transformFrame(viewport)
                val insideWarp = frame != null && transformHandleAt(pos, frame) != BoundingHandle.NONE
                if (insideWarp) {
                    selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                    return enterElementFocus()
                }
            }
            if (topLayerId != null) {
                deselectSkeleton()
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                objects = setOf(topLayerId)
                selectLayer(topLayerId)
                return enterElementFocus()
            }
            return false
        }

        val inInPlaceSwitchMode = hierarchyMode == EditHierarchyMode.SIMULATE ||
            hierarchyMode == EditHierarchyMode.PAINT

        if (inInPlaceSwitchMode && topLayerId != null) {
            val isDifferentTarget = topLayerId != state.selectedLayerId || state.selectedDeformerId != null
            if (isDifferentTarget) {
                deselectSkeleton()
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                objects = setOf(topLayerId)
                selectLayer(topLayerId)
                if (hierarchyMode == EditHierarchyMode.PAINT) {
                    ensurePaintSession(topLayerId)
                }
                return true
            }
            return false
        }

        if (topLayerId == null && (hierarchyMode == EditHierarchyMode.PAINT || hierarchyMode == EditHierarchyMode.SKELETON)) {
            if (hierarchyMode == EditHierarchyMode.SKELETON && objectModeBoneHit(pos, viewport) != null) {
                return false
            }
            setHierarchyMode(EditHierarchyMode.DEFORM)
            return true
        }
        return false
    }

    fun finishSelection(viewport: CanvasViewport) {
        val pendingPick = pendingEditObjectPick
        if (pendingPick != null) {
            pendingEditObjectPick = null
            marquee = emptyList()
            targetAtPress = null
            original = null
            gestureState = null
            if (!moved) applyPendingInEditArtMeshPick(pendingPick)
            return
        }
        if (marquee.isEmpty()) return
        // Object marquee picks on press, so a marquee that never moved — a click, jitter included — is
        // already resolved and must not be re-derived here. Re-deriving it from a zero-area polygon
        // finds nothing and would blank the very selection the press just made, deformers especially,
        // which the marquee has no way to express at all.
        val pickingObjects = objectMarquee
        objectMarquee = false
        if (pickingObjects && !moved) {
            pressedObject = null; marquee = emptyList(); original = null; gestureState = null; return
        }
        val polygon = if (selectionStyle == SelectionStyle.LASSO) marquee else listOf(marquee.first(), Offset(marquee.last().x, marquee.first().y), marquee.last(), Offset(marquee.first().x, marquee.last().y))
        if (pickingObjects) {
            val isLasso = selectionStyle == SelectionStyle.LASSO
            val found = state.effectiveVisibleLayerIds.filter { id ->
                target(model, id, null)?.let { item ->
                    meshIntersectsMarquee(screen(item.geometry.points, item, viewport), polygon, isLasso)
                } == true
            }.toSet()
            objects = when {
                subtractive -> objects - found
                additive -> objects + found
                found.isEmpty() && pressedObject != null -> objects
                else -> found
            }
            if (objects.isEmpty()) selectLayer(null) else selectLayer(objects.lastOrNull())
            pressedObject = null; marquee = emptyList(); original = null; gestureState = null; return
        }
        if (editsMeshes()) {
            val found = editVerticesWhere(viewport) { insidePolygon(it, polygon) }
            selection = mergedSelection(found, add = additive, subtract = subtractive)
            selectedEdges = emptySet(); selectedFaces = emptySet()
            pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null
            return
        }
        if (isRigMode && state.selectedDeformerId == null && objects.size > 1 && elementMode == 0 && target()?.kind == "mesh") {
            val found = deformBrushTargets(model).associate { mt ->
                val pts = screen(mt.geometry.points, mt, viewport)
                mt.id to pts.indices.filterTo(LinkedHashSet()) { insidePolygon(pts[it], polygon) }
            }.filterValues { it.isNotEmpty() }
            selection = mergedSelection(found, add = additive, subtract = subtractive)
            selectedEdges = emptySet(); selectedFaces = emptySet()
            if (selection.values.any { it.isNotEmpty() } && !inElementFocus) {
                enterElementFocus()
            }
            pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null
            return
        }
        val t = targetAtPress ?: target() ?: run {
            pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null; return
        }
        val found = screen(t.geometry.points, t, viewport).mapIndexedNotNull { i, p -> if (insidePolygon(p, polygon)) i else null }.toSet()
        vertices = when { subtractive -> vertices - found; additive -> vertices + found; else -> found }
        if (isRigMode && vertices.isNotEmpty() && !inElementFocus) {
            enterElementFocus()
        }
        selectedEdges = if (elementMode == 1) MeshTopology.edgesWithBothEndpointsSelected(t.indices, vertices) else emptySet()
        selectedFaces = if (elementMode == 2) MeshTopology.facesWithAllVerticesSelected(t.indices, vertices).mapTo(LinkedHashSet()) { it.triangleIndex } else emptySet()
        pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null
    }

    private fun neighbors(t: CanvasTarget): List<IntArray> = if (t.kind == "mesh") MeshTopology.buildVertexAdjacency(t.count, t.indices) else {
        val columns = t.geometry.columns!! + 1
        (0 until t.count).map { i -> listOfNotNull(if (i % columns > 0) i - 1 else null, if (i % columns < columns - 1) i + 1 else null, if (i >= columns) i - columns else null, if (i + columns < t.count) i + columns else null).toIntArray() }
    }
}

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
private const val BRUSH_RADIUS_STEP_PX = 12f

/** How near the first point, in screen pixels, a click closes the polygon lasso. */
private const val POLYGON_CLOSE_PX = 8f

/** The most points a lasso selection request carries. */
private const val LASSO_MAX_POINTS = 4096

/** How near, in screen pixels, a press must come to a free transform handle to take it. */
private const val PAINT_TRANSFORM_HANDLE_PX = 8f

/** How far, in screen pixels, the quick selection brush moves before the stretch since the last piece is selected. */
private const val QUICK_SELECT_STEP_PX = 12f

/** The brush size limit on documents smaller than this. */
private const val MIN_BRUSH_SIZE_LIMIT = 512f

/** Vertical travel in raw px that spans the whole 0f..0.95f hardness range in the same gesture. */
private const val BRUSH_HARDNESS_SPAN_PX = 200f

/** Drag distance before the gesture commits to radius or hardness; below it nothing is adjusted. */
private const val BRUSH_AXIS_LOCK_PX = 12f

/** How many times larger one component of the drag must be than the other before it decides the axis. */
private const val BRUSH_AXIS_DOMINANCE = 2f

/** Drag distance past which an ambiguous diagonal is settled by its larger component anyway. */
private const val BRUSH_AXIS_FORCE_PX = 40f

/** How far from a vertex the weight readout still names it, in screen pixels. */
private const val WEIGHT_READOUT_REACH_PX = 24f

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
