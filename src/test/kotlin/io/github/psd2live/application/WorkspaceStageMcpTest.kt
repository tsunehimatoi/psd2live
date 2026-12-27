package io.github.psd2live.application

import io.github.psd2live.McpTargetResolver
import io.github.psd2live.ServerCli
import io.github.psd2live.agent.AGENT_TOOL_FAMILIES
import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolShape
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceStageMcpTest {

    private class FakeStageController(initialMainVisible: Boolean = false) : WorkspaceStageController {
        private var mainVisible = initialMainVisible
        private var mainFocused = initialMainVisible
        private val windows = LinkedHashMap<String, StageWindowSnapshot>()
        var lastCamera: StageCameraTarget? = null

        override fun mainWindowState(): StageMainWindowState = StageMainWindowState(mainVisible, mainFocused)

        override fun setMainWindow(visible: Boolean, focus: Boolean): StageMainWindowState {
            mainVisible = visible
            mainFocused = visible && focus
            return mainWindowState()
        }

        override fun listWindows(): List<StageWindowSnapshot> = windows.values.toList()

        override fun openWindow(spec: StageWindowSpec): StageOpenResult {
            val descriptor = StageModuleCatalog.requireValidModule(spec.module)
            val existing = windows[spec.windowId]
            if (existing != null && !existing.open && existing.closedBy == "user" && !spec.forceReopen) {
                return StageOpenResult(existing, created = false, reopened = false, skippedUserClosed = true)
            }
            val snap = StageWindowSnapshot(
                windowId = spec.windowId,
                module = spec.module,
                title = spec.title ?: spec.module,
                width = spec.width ?: descriptor.defaultWidth,
                height = spec.height ?: descriptor.defaultHeight,
                alwaysOnTop = spec.alwaysOnTop,
                transparent = spec.transparent,
                open = true,
                closedBy = null,
                updatedAt = System.currentTimeMillis(),
            )
            windows[spec.windowId] = snap
            return StageOpenResult(
                window = snap,
                created = existing == null,
                reopened = existing != null && !existing.open,
                skippedUserClosed = false,
            )
        }

        override fun closeWindow(windowId: String?, closeAll: Boolean): StageCloseResult {
            val targets = when {
                closeAll -> windows.values.filter { it.open }.map { it.windowId }
                windowId != null -> listOfNotNull(windows[windowId]?.takeIf { it.open }?.windowId)
                else -> emptyList()
            }
            val closed = mutableListOf<String>()
            for (id in targets) {
                val cur = windows[id] ?: continue
                windows[id] = cur.copy(open = false, closedBy = "agent")
                closed += id
            }
            return StageCloseResult(closed, windows.values.count { it.open })
        }

        override fun applyPreviewContext(
            pose: Map<String, Float>?,
            resetPose: Boolean,
            camera: StageCameraTarget?,
        ) {
            lastCamera = camera
        }

        fun simulateUserClose(windowId: String) {
            val cur = windows[windowId] ?: return
            windows[windowId] = cur.copy(open = false, closedBy = "user")
        }
    }

    @Test
    fun headlessInstanceReportsStageUnavailableCleanly() = runBlocking {
        val temp = Files.createTempDirectory("stage-headless-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, shape = AgentToolShape.GROUPED)
                        assertNotNull(AGENT_TOOL_FAMILIES.firstOrNull { it.name == "stage" })
                        assertTrue("stage" in catalog.tools)

                        val capRes = catalog.tools.getValue("workspace_capabilities").handler(
                            buildJsonObject { putJsonObject("request") {} },
                        )
                        assertNotEquals(true, capRes.isError)
                        assertEquals(
                            false,
                            capRes.structuredContent!!.getValue("data").jsonObject.getValue("stage_windows").jsonPrimitive.boolean,
                        )

                        val catRes = catalog.tools.getValue("stage").handler(
                            buildJsonObject {
                                put("op", "catalog")
                                putJsonObject("request") {}
                            },
                        )
                        assertNotEquals(true, catRes.isError)
                        val catData = catRes.structuredContent!!.getValue("data").jsonObject
                        assertEquals(false, catData.getValue("available").jsonPrimitive.boolean)
                        assertTrue(catData.getValue("modules").jsonArray.size >= 20)

                        val openRes = catalog.tools.getValue("stage").handler(
                            buildJsonObject {
                                put("op", "open")
                                putJsonObject("request") {
                                    put("module", "preview")
                                }
                            },
                        )
                        assertEquals(true, openRes.isError)
                        val err = openRes.structuredContent!!.getValue("error").jsonObject
                        assertEquals("stage_unavailable", err.getValue("code").jsonPrimitive.content)
                        assertTrue(err.getValue("recovery_hint").jsonPrimitive.content.contains("companion"))
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun companionStageOpenMultipleWindowsUserDismissAndMainWindowWork() = runBlocking {
        val temp = Files.createTempDirectory("stage-companion-")
        try {
            val fake = FakeStageController(initialMainVisible = false)
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(
                        host,
                        captureDirectory = temp.resolve("captures"),
                        stageController = fake,
                    ).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, shape = AgentToolShape.GROUPED)
                        val stageTool = catalog.tools.getValue("stage")

                        val capRes = catalog.tools.getValue("workspace_capabilities").handler(
                            buildJsonObject { putJsonObject("request") {} },
                        )
                        assertEquals(
                            true,
                            capRes.structuredContent!!.getValue("data").jsonObject.getValue("stage_windows").jsonPrimitive.boolean,
                        )

                        // Open independent preview window with camera framing
                        val openPreview = stageTool.handler(
                            buildJsonObject {
                                put("op", "open")
                                putJsonObject("request") {
                                    put("module", "preview")
                                    putJsonObject("camera") {
                                        put("zoom", 1.8)
                                        put("pan_x", 0.0)
                                        put("pan_y", -40.0)
                                    }
                                }
                            },
                        )
                        assertNotEquals(true, openPreview.isError, openPreview.structuredContent.toString())
                        val openData = openPreview.structuredContent!!.getValue("data").jsonObject
                        assertEquals(true, openData.getValue("created").jsonPrimitive.boolean)
                        assertEquals("preview", openData.getValue("window").jsonObject.getValue("window_id").jsonPrimitive.content)
                        assertEquals(1.8f, fake.lastCamera?.zoom)

                        // Open a second independent window for parameters
                        val openParams = stageTool.handler(
                            buildJsonObject {
                                put("op", "open")
                                putJsonObject("request") {
                                    put("module", "parameters")
                                }
                            },
                        )
                        assertNotEquals(true, openParams.isError)

                        // In-place update with same window_id switches module cleanly
                        val updateRes = stageTool.handler(
                            buildJsonObject {
                                put("op", "open")
                                putJsonObject("request") {
                                    put("window_id", "parameters")
                                    put("module", "physics")
                                }
                            },
                        )
                        assertNotEquals(true, updateRes.isError)
                        assertEquals(false, updateRes.structuredContent!!.getValue("data").jsonObject.getValue("created").jsonPrimitive.boolean)

                        // User manually dismisses window -> subsequent open without force_reopen respects user choice
                        fake.simulateUserClose("parameters")
                        val politeRes = stageTool.handler(
                            buildJsonObject {
                                put("op", "open")
                                putJsonObject("request") {
                                    put("window_id", "parameters")
                                    put("module", "physics")
                                }
                            },
                        )
                        assertNotEquals(true, politeRes.isError)
                        assertEquals(true, politeRes.structuredContent!!.getValue("data").jsonObject.getValue("skipped_user_closed").jsonPrimitive.boolean)

                        // Explicit force_reopen reopens it
                        val reopenRes = stageTool.handler(
                            buildJsonObject {
                                put("op", "open")
                                putJsonObject("request") {
                                    put("window_id", "parameters")
                                    put("module", "physics")
                                    put("force_reopen", true)
                                }
                            },
                        )
                        assertNotEquals(true, reopenRes.isError)
                        assertEquals(true, reopenRes.structuredContent!!.getValue("data").jsonObject.getValue("reopened").jsonPrimitive.boolean)

                        // Toggle main editor window on and off
                        val showMain = stageTool.handler(
                            buildJsonObject {
                                put("op", "main_window")
                                putJsonObject("request") { put("visible", true) }
                            },
                        )
                        assertNotEquals(true, showMain.isError)
                        assertEquals(true, showMain.structuredContent!!.getValue("data").jsonObject.getValue("visible").jsonPrimitive.boolean)

                        val closeAll = stageTool.handler(
                            buildJsonObject {
                                put("op", "close")
                                putJsonObject("request") { put("all", true) }
                            },
                        )
                        assertNotEquals(true, closeAll.isError)
                        assertEquals(0, closeAll.structuredContent!!.getValue("data").jsonObject.getValue("open_count").jsonPrimitive.int)
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun serverCliCompanionFlagsAndInstancePriorityWork() {
        val opts = assertNotNull(
            ServerCli.parseStartOptions(listOf("--daemon", "--companion", "--port", "24123", "--shape", "grouped")),
        )
        assertTrue(opts.daemon)
        assertTrue(opts.companion)
        assertEquals(24123, opts.port)

        val args = ServerCli.buildMcpArgs(opts, includeTokenArg = false)
        assertEquals("companion", args.first())

        val companionCmd = ServerCli.buildDaemonCommand(args, companion = true)
        assertFalse("-Djava.awt.headless=true" in companionCmd)
        assertTrue("io.github.psd2live.MainKt" in companionCmd)

        val headlessCmd = ServerCli.buildDaemonCommand(listOf("mcp"), companion = false)
        assertTrue("-Djava.awt.headless=true" in headlessCmd)
        assertTrue("io.github.psd2live.HeadlessMainKt" in headlessCmd)

        val headlessA = RunningInstanceInfo("h1", 101, "2026-01-01T00:00:00Z", RunningInstanceInfo.KIND_HEADLESS, mcpEndpoint = "http://127.0.0.1:23871/mcp", lastActiveAt = 10)
        val headlessB = RunningInstanceInfo("h2", 102, "2026-01-01T00:00:00Z", RunningInstanceInfo.KIND_HEADLESS, mcpEndpoint = "http://127.0.0.1:23872/mcp", lastActiveAt = 20)
        val companion = RunningInstanceInfo("c1", 103, "2026-01-01T00:00:00Z", RunningInstanceInfo.KIND_COMPANION, mcpEndpoint = "http://127.0.0.1:23873/mcp", lastActiveAt = 5)
        val gui = RunningInstanceInfo("g1", 104, "2026-01-01T00:00:00Z", RunningInstanceInfo.KIND_GUI, mcpEndpoint = "http://127.0.0.1:23874/mcp", lastActiveAt = 1)

        assertEquals("c1", McpTargetResolver.selectInstance(listOf(headlessA, headlessB, companion))?.instanceId)
        assertEquals("g1", McpTargetResolver.selectInstance(listOf(headlessA, companion, gui))?.instanceId)
    }
}
