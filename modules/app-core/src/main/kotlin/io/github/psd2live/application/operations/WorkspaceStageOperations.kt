/** Registers the `stage_*` operations for managing interactive desktop companion stage windows. */
package io.github.psd2live.application

import io.github.psd2live.util.runBestEffort
import kotlinx.serialization.json.*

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
            requestSchema = stageSchema(emptyMap()),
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
            requestSchema = stageSchema(
                mapOf(
                    "include_closed" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "Include recently closed windows in the result (default: true).")
                    },
                ),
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
    val cameraSchema = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            put("zoom", buildJsonObject { put("type", "number"); put("minimum", 0.05); put("maximum", 32.0) })
            put("pan_x", buildJsonObject { put("type", "number") })
            put("pan_y", buildJsonObject { put("type", "number") })
            put("reset", buildJsonObject { put("type", "boolean") })
        }
    }
    val stageOpenRequestSchema = stageSchema(
        fields = linkedMapOf(
            "window_id" to buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", 64)
                put("description", "Logical window identifier (defaults to the module ID). Reusing a window_id updates that window in place; pass different window_ids to open multiple independent windows.")
            },
            "module" to buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(moduleIdChoices.map(::JsonPrimitive)))
                put("description", "Dock module ID to display in this window (e.g. 'preview', 'parameters', 'physics', 'history', 'atlas').")
            },
            "title" to buildJsonObject {
                put("type", "string")
                put("maxLength", 120)
                put("description", "Optional custom window title.")
            },
            "width" to buildJsonObject {
                put("type", "integer")
                put("minimum", StageModuleCatalog.MIN_WIDTH)
                put("maximum", StageModuleCatalog.MAX_WIDTH)
            },
            "height" to buildJsonObject {
                put("type", "integer")
                put("minimum", StageModuleCatalog.MIN_HEIGHT)
                put("maximum", StageModuleCatalog.MAX_HEIGHT)
            },
            "always_on_top" to buildJsonObject { put("type", "boolean") },
            "transparent" to buildJsonObject {
                put("type", "boolean")
                put("description", "Use a transparent backdrop when showing a preview canvas (default: false).")
            },
            "focus" to buildJsonObject {
                put("type", "boolean")
                put("description", "Raise and focus the window. Defaults to true on first open and false on in-place updates.")
            },
            "force_reopen" to buildJsonObject {
                put("type", "boolean")
                put("description", "If the user previously closed this window_id manually, reopen it only when force_reopen=true (default: false).")
            },
            "pose" to buildJsonObject {
                put("type", "object")
                putJsonObject("additionalProperties") { put("type", "number") }
                put("description", "Optional preview parameter values (parameter ID -> float) applied to the live preview session without mutating model history.")
            },
            "reset_pose" to buildJsonObject {
                put("type", "boolean")
                put("description", "Reset the live preview pose to parameter defaults before applying pose.")
            },
            "camera" to cameraSchema,
        ),
        required = listOf("module"),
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
        val moduleId = request.getValue("module").jsonPrimitive.content
        StageModuleCatalog.requireValidModule(moduleId)
        val windowId = request["window_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: moduleId
        val title = request["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val width = request["width"]?.jsonPrimitive?.intOrNull
        val height = request["height"]?.jsonPrimitive?.intOrNull
        val alwaysOnTop = request["always_on_top"]?.jsonPrimitive?.booleanOrNull ?: false
        val transparent = request["transparent"]?.jsonPrimitive?.booleanOrNull ?: false
        val focus = request["focus"]?.jsonPrimitive?.booleanOrNull
        val forceReopen = request["force_reopen"]?.jsonPrimitive?.booleanOrNull ?: false

        val poseMap = request["pose"]?.jsonObject?.mapValues { (_, v) -> v.jsonPrimitive.float }
        val resetPose = request["reset_pose"]?.jsonPrimitive?.booleanOrNull ?: false
        val cameraObj = request["camera"]?.jsonObject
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
            requestSchema = stageSchema(
                linkedMapOf(
                    "window_id" to buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("maxLength", 64)
                    },
                    "all" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "Close every open companion stage window.")
                    },
                ),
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
        val windowId = request["window_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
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
            requestSchema = stageSchema(
                linkedMapOf(
                    "visible" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "Whether the full main editor window should be visible.")
                    },
                    "focus" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "Raise and focus the main window when visible=true (default: true).")
                    },
                ),
                required = listOf("visible"),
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
        val visible = request.getValue("visible").jsonPrimitive.boolean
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

private fun stageSchema(fields: Map<String, JsonObject>, required: List<String> = emptyList()): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(fields))
    put("additionalProperties", false)
    put("required", JsonArray(required.map(::JsonPrimitive)))
}
