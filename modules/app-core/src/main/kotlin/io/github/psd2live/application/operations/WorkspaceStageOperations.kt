/** Registers the `stage_*` operations for managing interactive desktop companion stage windows. */
package io.github.psd2live.application

import io.github.psd2live.util.runBestEffort
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Registers the `stage_*` operations for managing interactive desktop companion windows hosting any Dock module. */
fun registerStageOperations(
    registry: WorkspaceOperationRegistry,
    workspace: WorkspaceBackend,
    stageController: WorkspaceStageController?,
) {
    val s = WorkspaceResultSchema
    val moduleIdChoices = StageModuleCatalog.modules.map { it.id }.toTypedArray()
    val moduleDescriptorSchema = s.obj(
        linkedMapOf(
            "id" to s.choices(*moduleIdChoices),
            "category" to s.choices(*StageModuleCategory.entries.map { it.key }.toTypedArray()),
            "requires_gpu" to s.boolean(),
            "default_width" to s.integer(1),
            "default_height" to s.integer(1),
            "description" to s.string(),
        ),
    )
    val windowSnapshotSchema = s.obj(
        linkedMapOf(
            "window_id" to s.handle(),
            "module" to s.choices(*moduleIdChoices),
            "title" to s.string(),
            "width" to s.integer(1),
            "height" to s.integer(1),
            "always_on_top" to s.boolean(),
            "transparent" to s.boolean(),
            "open" to s.boolean(),
            "closed_by" to s.nullable(s.choices("user", "agent")),
            "updated_at" to s.integer(0),
        ),
    )

    fun StageWindowSnapshot.toJson(): JsonObject = buildJsonObject {
        put("window_id", windowId)
        put("module", module)
        put("title", title)
        put("width", width)
        put("height", height)
        put("always_on_top", alwaysOnTop)
        put("transparent", transparent)
        put("open", open)
        put("closed_by", closedBy?.let(::JsonPrimitive) ?: JsonNull)
        put("updated_at", updatedAt)
    }

    fun requireStage(operation: String): WorkspaceStageController =
        stageController?.takeIf { it.available } ?: throw WorkspaceStageUnavailableException(operation)

    // 1. stage_catalog
    registry.register(
        WorkspaceOperationDefinition(
            id = "stage_catalog",
            description = "List all Dock module IDs that can be popped out into independent interactive companion stage windows (such as 'preview', 'parameters', 'physics', 'animation', 'history', 'atlas', etc.), along with whether desktop stage windows are available on this instance.",
            requestSchema = s.obj(emptyMap()),
            kind = WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = s.obj(
                linkedMapOf(
                    "available" to s.boolean(),
                    "main_window_visible" to s.boolean(),
                    "open_window_count" to s.integer(0),
                    "modules" to s.array(moduleDescriptorSchema),
                ),
            ),
            capability = OperationCapability.CORE,
        ),
    ) { _, _ ->
        val controller = stageController?.takeIf { it.available }
        val mainVisible = controller?.mainWindowState()?.visible ?: false
        val openCount = controller?.listWindows()?.count { it.open } ?: 0
        WorkspaceOperationOutput(
            buildJsonObject {
                put("available", controller != null)
                put("main_window_visible", mainVisible)
                put("open_window_count", openCount)
                putJsonArray("modules") {
                    StageModuleCatalog.modules.forEach { mod ->
                        add(
                            buildJsonObject {
                                put("id", mod.id)
                                put("category", mod.category.key)
                                put("requires_gpu", mod.requiresGpu)
                                put("default_width", mod.defaultWidth)
                                put("default_height", mod.defaultHeight)
                                put("description", mod.description)
                            },
                        )
                    }
                }
            },
        )
    }

    // 2. stage_list
    registry.register(
        WorkspaceOperationDefinition(
            id = "stage_list",
            description = "List currently open and recently closed companion stage windows on this desktop instance, including whether a window was dismissed by the user (closed_by='user').",
            requestSchema = s.obj(
                mapOf("include_closed" to schemaBool("Include recently closed windows in the result (default: true).")),
                emptySet(),
            ),
            kind = WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = s.obj(
                linkedMapOf(
                    "available" to s.boolean(),
                    "main_window_visible" to s.boolean(),
                    "windows" to s.array(windowSnapshotSchema),
                    "open_count" to s.integer(0),
                ),
            ),
            capability = OperationCapability.CORE,
        ),
    ) { request, _ ->
        val includeClosed = request["include_closed"]?.jsonPrimitive?.booleanOrNull ?: true
        val controller = stageController?.takeIf { it.available }
        val all = controller?.listWindows().orEmpty()
        val filtered = if (includeClosed) all else all.filter { it.open }
        WorkspaceOperationOutput(
            buildJsonObject {
                put("available", controller != null)
                put("main_window_visible", controller?.mainWindowState()?.visible ?: false)
                putJsonArray("windows") { filtered.forEach { add(it.toJson()) } }
                put("open_count", all.count { it.open })
            },
        )
    }

    // 3. stage_open
    val cameraSchema = schemaObject {
        put("zoom", schemaNumber(minimum = 0.05, maximum = 32.0))
        put("pan_x", schemaNumber())
        put("pan_y", schemaNumber())
        put("reset", schemaBool())
    }
    val stageOpenRequestSchema = s.obj(
        linkedMapOf(
            "window_id" to schemaString(minLength = 1, maxLength = 64, description = "Logical window identifier (defaults to the module ID). Reusing a window_id updates that window in place; pass different window_ids to open multiple independent windows."),
            "module" to schemaEnum(moduleIdChoices.toList(), "Dock module ID to display in this window (e.g. 'preview', 'parameters', 'physics', 'history', 'atlas')."),
            "title" to schemaString(maxLength = 120, description = "Optional custom window title."),
            "width" to schemaInt(minimum = StageModuleCatalog.MIN_WIDTH, maximum = StageModuleCatalog.MAX_WIDTH),
            "height" to schemaInt(minimum = StageModuleCatalog.MIN_HEIGHT, maximum = StageModuleCatalog.MAX_HEIGHT),
            "always_on_top" to schemaBool(),
            "transparent" to schemaBool("Use a transparent backdrop when showing a preview canvas (default: false)."),
            "focus" to schemaBool("Raise and focus the window. Defaults to true on first open and false on in-place updates."),
            "force_reopen" to schemaBool("If the user previously closed this window_id manually, reopen it only when force_reopen=true (default: false)."),
            "pose" to schemaMap(schemaNumber(), description = "Optional preview parameter values (parameter ID -> float) applied to the live preview session without mutating model history."),
            "reset_pose" to schemaBool("Reset the live preview pose to parameter defaults before applying pose."),
            "camera" to cameraSchema,
        ),
        required = setOf("module"),
    )

    registry.register(
        WorkspaceOperationDefinition(
            id = "stage_open",
            description = "Open or update an independent interactive desktop companion window hosting one Dock module by ID (e.g. 'preview', 'parameters', 'physics', 'history', 'atlas'). Open additional modules as separate windows by using distinct window_ids. Respects user-dismissed windows unless force_reopen=true.",
            requestSchema = stageOpenRequestSchema,
            kind = WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = s.obj(
                linkedMapOf(
                    "window" to windowSnapshotSchema,
                    "created" to s.boolean(),
                    "reopened" to s.boolean(),
                    "skipped_user_closed" to s.boolean(),
                ),
            ),
            capability = OperationCapability.CORE,
        ),
    ) { request, _ ->
        val controller = requireStage("stage_open")
        val moduleId = request.reqString("module")
        StageModuleCatalog.requireValidModule(moduleId)
        val windowId = request.optString("window_id")?.trim()?.takeIf { it.isNotEmpty() } ?: moduleId
        val title = request.optString("title")?.trim()?.takeIf { it.isNotEmpty() }
        val width = request["width"]?.jsonPrimitive?.intOrNull
        val height = request["height"]?.jsonPrimitive?.intOrNull
        val alwaysOnTop = request["always_on_top"]?.jsonPrimitive?.booleanOrNull ?: false
        val transparent = request["transparent"]?.jsonPrimitive?.booleanOrNull ?: false
        val focus = request["focus"]?.jsonPrimitive?.booleanOrNull
        val forceReopen = request["force_reopen"]?.jsonPrimitive?.booleanOrNull ?: false

        val poseMap = request.optObject("pose")?.mapValues { (_, v) -> v.jsonPrimitive.float }
        val resetPose = request["reset_pose"]?.jsonPrimitive?.booleanOrNull ?: false
        val cameraObj = request.optObject("camera")
        val camera = cameraObj?.let { obj ->
            StageCameraTarget(
                zoom = obj["zoom"]?.jsonPrimitive?.floatOrNull,
                panX = obj["pan_x"]?.jsonPrimitive?.floatOrNull,
                panY = obj["pan_y"]?.jsonPrimitive?.floatOrNull,
                reset = obj["reset"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }

        val spec = StageWindowSpec(
            windowId = windowId,
            module = moduleId,
            title = title,
            width = width,
            height = height,
            alwaysOnTop = alwaysOnTop,
            transparent = transparent,
            focus = focus,
            forceReopen = forceReopen,
        )
        val result = controller.openWindow(spec)

        if (!result.skippedUserClosed && (poseMap != null || resetPose || camera != null)) {
            if (poseMap != null || resetPose) {
                runBestEffort("stage_open.applyPose") {
                    val currentState = workspace.snapshot().state
                    if (currentState.isNotEmpty()) {
                        if (resetPose) {
                            workspace.setPreviewSession(buildJsonObject {
                                put("state", currentState)
                                put("reset", true)
                            })
                        }
                        if (!poseMap.isNullOrEmpty()) {
                            val freshState = workspace.snapshot().state.ifEmpty { currentState }
                            workspace.setPreviewSession(buildJsonObject {
                                put("state", freshState)
                                putJsonObject("values") {
                                    poseMap.forEach { (id, v) -> put(id, v) }
                                }
                            })
                        }
                    }
                }
            }
            controller.applyPreviewContext(pose = poseMap, resetPose = resetPose, camera = camera)
        }

        WorkspaceOperationOutput(
            buildJsonObject {
                put("window", result.window.toJson())
                put("created", result.created)
                put("reopened", result.reopened)
                put("skipped_user_closed", result.skippedUserClosed)
            },
        )
    }

    // 4. stage_close
    registry.register(
        WorkspaceOperationDefinition(
            id = "stage_close",
            description = "Close one companion stage window by window_id, or close all open companion stage windows when all=true.",
            requestSchema = s.obj(
                linkedMapOf(
                    "window_id" to schemaString(minLength = 1, maxLength = 64),
                    "all" to schemaBool("Close every open companion stage window."),
                ),
                emptySet(),
            ),
            kind = WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = s.obj(
                linkedMapOf(
                    "closed_ids" to s.array(s.handle()),
                    "open_count" to s.integer(0),
                ),
            ),
            capability = OperationCapability.CORE,
        ),
    ) { request, _ ->
        val controller = requireStage("stage_close")
        val windowId = request.optString("window_id")?.trim()?.takeIf { it.isNotEmpty() }
        val closeAll = request["all"]?.jsonPrimitive?.booleanOrNull ?: (windowId == null)
        val result = controller.closeWindow(windowId = windowId, closeAll = closeAll)
        WorkspaceOperationOutput(
            buildJsonObject {
                put("closed_ids", JsonArray(result.closedIds.map(::JsonPrimitive)))
                put("open_count", result.openCount)
            },
        )
    }

    // 5. stage_main_window
    registry.register(
        WorkspaceOperationDefinition(
            id = "stage_main_window",
            description = "Show, hide, or focus the full desktop PSD2Live main editor window. Allows seamless transition between lightweight companion mode and full DCC editing.",
            requestSchema = s.obj(
                linkedMapOf(
                    "visible" to schemaBool("Whether the full main editor window should be visible."),
                    "focus" to schemaBool("Raise and focus the main window when visible=true (default: true)."),
                ),
                required = setOf("visible"),
            ),
            kind = WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = s.obj(
                linkedMapOf(
                    "visible" to s.boolean(),
                    "focused" to s.boolean(),
                ),
            ),
            capability = OperationCapability.CORE,
        ),
    ) { request, _ ->
        val controller = requireStage("stage_main_window")
        val visible = request.reqBool("visible")
        val focus = request["focus"]?.jsonPrimitive?.booleanOrNull ?: true
        val state = controller.setMainWindow(visible = visible, focus = focus)
        WorkspaceOperationOutput(
            buildJsonObject {
                put("visible", state.visible)
                put("focused", state.focused)
            },
        )
    }
}
