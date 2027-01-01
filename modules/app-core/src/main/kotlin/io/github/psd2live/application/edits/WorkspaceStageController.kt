/** Neutral companion stage window catalog, descriptors, and controller interface. */
package io.github.psd2live.application

/** Functional grouping for dock modules that can be popped out into a companion stage window. */
enum class StageModuleCategory(val key: String) {
    CANVAS("canvas"),
    TREE("tree"),
    RIGGING("rigging"),
    MOTION_PHYSICS("motion_physics"),
    TEXTURE_LAYOUT("texture_layout"),
    DIAGNOSTICS("diagnostics"),
}

/** Static descriptor of a Dock module that can be hosted inside a companion stage window. */
data class StageModuleDescriptor(
    val id: String,
    val category: StageModuleCategory,
    val requiresGpu: Boolean,
    val defaultWidth: Int,
    val defaultHeight: Int,
    val description: String,
)

/**
 * Authoritative catalog of Dock modules that can be popped out by ID into independent interactive companion windows.
 * Stays in the neutral `application` layer with zero Compose/UI references.
 */
object StageModuleCatalog {
    val modules: List<StageModuleDescriptor> = listOf(
        StageModuleDescriptor(
            id = "preview",
            category = StageModuleCategory.CANVAS,
            requiresGpu = true,
            defaultWidth = 680,
            defaultHeight = 780,
            description = "Interactive real-time model preview canvas (zoom, pan, gaze/mouse tracking, physics & pose inspection).",
        ),
        StageModuleDescriptor(
            id = "canvas",
            category = StageModuleCategory.CANVAS,
            requiresGpu = true,
            defaultWidth = 860,
            defaultHeight = 720,
            description = "Primary model editing canvas.",
        ),
        StageModuleDescriptor(
            id = "hierarchy",
            category = StageModuleCategory.TREE,
            requiresGpu = false,
            defaultWidth = 360,
            defaultHeight = 640,
            description = "Model hierarchy tree (parts, deformers, ArtMeshes, visibility and draw order).",
        ),
        StageModuleDescriptor(
            id = "skeleton",
            category = StageModuleCategory.TREE,
            requiresGpu = false,
            defaultWidth = 360,
            defaultHeight = 640,
            description = "Authored skeleton bone tree, IK chains and bone weights.",
        ),
        StageModuleDescriptor(
            id = "layers",
            category = StageModuleCategory.TREE,
            requiresGpu = false,
            defaultWidth = 440,
            defaultHeight = 620,
            description = "Source PSD / layout layer table with tags and draw-order inspection.",
        ),
        StageModuleDescriptor(
            id = "history",
            category = StageModuleCategory.TREE,
            requiresGpu = false,
            defaultWidth = 560,
            defaultHeight = 620,
            description = "Branching undo/redo history tree with checkout and revision comparison.",
        ),
        StageModuleDescriptor(
            id = "parameters",
            category = StageModuleCategory.RIGGING,
            requiresGpu = false,
            defaultWidth = 380,
            defaultHeight = 720,
            description = "Interactive parameter sliders, keyform markers and named pose snapshots.",
        ),
        StageModuleDescriptor(
            id = "inspector",
            category = StageModuleCategory.RIGGING,
            requiresGpu = false,
            defaultWidth = 380,
            defaultHeight = 640,
            description = "Selected object properties, deformer bounds, hit areas and modifier stack.",
        ),
        StageModuleDescriptor(
            id = "tools",
            category = StageModuleCategory.RIGGING,
            requiresGpu = false,
            defaultWidth = 360,
            defaultHeight = 560,
            description = "Active canvas tool options and brush/deform parameters.",
        ),
        StageModuleDescriptor(
            id = "mesh",
            category = StageModuleCategory.RIGGING,
            requiresGpu = false,
            defaultWidth = 380,
            defaultHeight = 640,
            description = "ArtMesh triangulation, density, contour and mesh editing controls.",
        ),
        StageModuleDescriptor(
            id = "settings",
            category = StageModuleCategory.RIGGING,
            requiresGpu = false,
            defaultWidth = 400,
            defaultHeight = 640,
            description = "Model generation presets and rig pipeline configuration.",
        ),
        StageModuleDescriptor(
            id = "animation",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 420,
            defaultHeight = 640,
            description = "Motion clips, expression controls, pose groups and playback preview.",
        ),
        StageModuleDescriptor(
            id = "animationEditor",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 880,
            defaultHeight = 420,
            description = "Keyframe timeline and curve editor for motion clips.",
        ),
        StageModuleDescriptor(
            id = "physics",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 460,
            defaultHeight = 700,
            description = "Pendulum physics groups, live response graph and physics presets.",
        ),
        StageModuleDescriptor(
            id = "simulation",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 460,
            defaultHeight = 680,
            description = "2D hair/cloth simulation setup, obstacles and bake controls.",
        ),
        StageModuleDescriptor(
            id = "interior",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 420,
            defaultHeight = 640,
            description = "Interior mouth/eye cavity masking and parallax controls.",
        ),
        StageModuleDescriptor(
            id = "shadow",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 420,
            defaultHeight = 640,
            description = "Dynamic shadow projection and interactive light sphere control.",
        ),
        StageModuleDescriptor(
            id = "logicGraph",
            category = StageModuleCategory.MOTION_PHYSICS,
            requiresGpu = false,
            defaultWidth = 900,
            defaultHeight = 620,
            description = "Visual AOT logic graph and state-machine editor.",
        ),
        StageModuleDescriptor(
            id = "atlas",
            category = StageModuleCategory.TEXTURE_LAYOUT,
            requiresGpu = true,
            defaultWidth = 760,
            defaultHeight = 680,
            description = "Interactive GPU texture atlas page viewer and UV layout.",
        ),
        StageModuleDescriptor(
            id = "texture",
            category = StageModuleCategory.TEXTURE_LAYOUT,
            requiresGpu = false,
            defaultWidth = 420,
            defaultHeight = 640,
            description = "Per-layer texture resolution, padding and atlas inspector.",
        ),
        StageModuleDescriptor(
            id = "materials",
            category = StageModuleCategory.TEXTURE_LAYOUT,
            requiresGpu = false,
            defaultWidth = 420,
            defaultHeight = 640,
            description = "Layout project material library and layer placement browser.",
        ),
        StageModuleDescriptor(
            id = "log",
            category = StageModuleCategory.DIAGNOSTICS,
            requiresGpu = false,
            defaultWidth = 760,
            defaultHeight = 360,
            description = "Live workspace, pipeline and agent MCP activity log.",
        ),
    )

    private val byId: Map<String, StageModuleDescriptor> = modules.associateBy { it.id }

    val ids: Set<String> = byId.keys

    fun find(id: String): StageModuleDescriptor? = byId[id]

    fun requireValidModule(id: String): StageModuleDescriptor =
        byId[id] ?: throw IllegalArgumentException(
            "Unknown stage module ID '$id'. Valid IDs: ${modules.joinToString(", ") { it.id }}",
        )

    const val MIN_WIDTH = 280
    const val MAX_WIDTH = 3840
    const val MIN_HEIGHT = 220
    const val MAX_HEIGHT = 2160
}

/** Declarative request to create or update a named single-module companion stage window. */
data class StageWindowSpec(
    val windowId: String,
    val module: String,
    val title: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val alwaysOnTop: Boolean = false,
    val transparent: Boolean = false,
    /** Null means focus on initial creation and refresh silently on in-place update. */
    val focus: Boolean? = null,
    val forceReopen: Boolean = false,
)

/** Live or recently closed state of a named companion stage window. */
data class StageWindowSnapshot(
    val windowId: String,
    val module: String,
    val title: String,
    val width: Int,
    val height: Int,
    val alwaysOnTop: Boolean,
    val transparent: Boolean,
    val open: Boolean,
    val closedBy: String?,
    val updatedAt: Long,
)

/** Visibility and focus state of the full desktop main editor window. */
data class StageMainWindowState(
    val visible: Boolean,
    val focused: Boolean,
)

/** Result of an idempotent [WorkspaceStageController.openWindow] call. */
data class StageOpenResult(
    val window: StageWindowSnapshot,
    val created: Boolean,
    val reopened: Boolean,
    val skippedUserClosed: Boolean,
)

/** Result of [WorkspaceStageController.closeWindow]. */
data class StageCloseResult(
    val closedIds: List<String>,
    val openCount: Int,
)

/** Optional camera framing applied when opening or updating a preview/canvas stage window. */
data class StageCameraTarget(
    val zoom: Float? = null,
    val panX: Float? = null,
    val panY: Float? = null,
    val reset: Boolean = false,
)

/**
 * Neutral desktop stage window controller implemented by the UI layer and injected into [WorkspaceOperations].
 * Pure headless hosts leave this null so `stage_*` degrades cleanly without importing Compose or AWT.
 */
interface WorkspaceStageController {
    val available: Boolean get() = true

    fun mainWindowState(): StageMainWindowState

    fun setMainWindow(visible: Boolean, focus: Boolean = true): StageMainWindowState

    fun listWindows(): List<StageWindowSnapshot>

    fun openWindow(spec: StageWindowSpec): StageOpenResult

    fun closeWindow(windowId: String? = null, closeAll: Boolean = false): StageCloseResult

    fun applyPreviewContext(
        pose: Map<String, Float>? = null,
        resetPose: Boolean = false,
        camera: StageCameraTarget? = null,
    ) = Unit
}
