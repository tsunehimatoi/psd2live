package io.github.psd2live.agent

import io.github.psd2live.application.*
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.util.Collections
import javax.imageio.ImageIO
import kotlin.test.*

class AgentProgressAndObserverTest {

    private fun writePng(dir: java.nio.file.Path, name: String): String {
        val file = dir.resolve(name)
        val img = BufferedImage(48, 48, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color(0x44, 0x99, 0x66, 0xFF)
        g.fillOval(4, 4, 40, 40)
        g.dispose()
        ImageIO.write(img, "png", file.toFile())
        return file.toAbsolutePath().toString()
    }

    @Test
    fun observerReceivesStartedProgressAndFinishedLifecycleCallbacks() = runBlocking {
        val temp = Files.createTempDirectory("observer-lifecycle-")
        try {
            val events = Collections.synchronizedList(mutableListOf<String>())
            val startedIds = Collections.synchronizedList(mutableListOf<String>())
            val finishedIds = Collections.synchronizedList(mutableListOf<String>())
            val progressReports = Collections.synchronizedList(mutableListOf<Triple<Float, String, Pair<Int?, Int?>>>())
            var startedBeforeHead: String? = null

            val observer = object : AgentCallObserver {
                override fun onCall(record: AgentCallRecord) {
                    events += "onCall:${record.operation}"
                }

                override fun onCallStarted(
                    callId: String,
                    tool: String,
                    operation: String,
                    request: JsonObject?,
                    beforeHistoryNodeId: String?,
                ) {
                    startedIds += callId
                    startedBeforeHead = beforeHistoryNodeId
                    events += "started:$operation"
                }

                override fun onCallProgress(
                    callId: String,
                    progress: Float,
                    message: String,
                    stepIndex: Int?,
                    stepTotal: Int?,
                ) {
                    progressReports += Triple(progress, message, stepIndex to stepTotal)
                    events += "progress:$progress"
                }

                override fun onCallFinished(callId: String, record: AgentCallRecord) {
                    finishedIds += callId
                    events += "finished:${record.operation}"
                    onCall(record)
                }
            }

            // Verify legacy SAM lambda syntax remains 100% source-compatible.
            val legacyCalls = mutableListOf<String>()
            val legacyObserver = AgentCallObserver { record -> legacyCalls += record.operation }
            assertNotNull(legacyObserver)

            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE, observer = observer)
                        val png = writePng(temp, "part.png")
                        val create = catalog.tools.getValue("project").handler(
                            buildJsonObject {
                                put("op", "create_artwork")
                                putJsonObject("request") {
                                    put("state", host.snapshot().state)
                                    put("width", 96)
                                    put("height", 96)
                                    putJsonArray("layers") {
                                        addJsonObject {
                                            put("name", "Part")
                                            put("path", png)
                                            put("x", 24)
                                            put("y", 24)
                                        }
                                    }
                                }
                            },
                        )
                        assertNotEquals(true, create.isError)
                        val state = create.structuredContent!!.getValue("data").jsonObject
                            .getValue("result").jsonObject.getValue("state").jsonPrimitive.content
                        val headBefore = host.snapshot().historyHeadNodeId

                        events.clear()
                        startedIds.clear()
                        finishedIds.clear()
                        progressReports.clear()

                        val batch = catalog.tools.getValue("workspace_apply_edits").handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("state", state)
                                    putJsonArray("edits") {
                                        addJsonObject {
                                            put("operation", "parameter_create")
                                            putJsonObject("request") {
                                                put("parameter_id", "ParamObsTest")
                                                put("name", "Obs Test")
                                                put("min", -1.0)
                                                put("max", 1.0)
                                                put("default", 0.0)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        assertNotEquals(true, batch.isError)
                        assertEquals(1, startedIds.size)
                        assertEquals(startedIds, finishedIds)
                        assertEquals(headBefore, startedBeforeHead)
                        assertTrue(events.first() == "started:workspace_apply_edits", "Expected started first, got $events")
                        assertTrue(events.last() == "onCall:workspace_apply_edits", "Expected onCall last, got $events")
                        assertTrue(progressReports.isNotEmpty(), "Expected progress callbacks during waited batch job")
                        assertTrue(progressReports.all { (p, msg, _) -> p in 0f..1f && msg.isNotBlank() })
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun mcpProgressTokenReceivesNotificationsProgressDuringWait() = runBlocking {
        val temp = Files.createTempDirectory("mcp-progress-")
        try {
            val sentNotifications = Collections.synchronizedList(mutableListOf<ProgressNotification>())
            val recordingClient = java.lang.reflect.Proxy.newProxyInstance(
                ClientConnection::class.java.classLoader,
                arrayOf(ClientConnection::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getSessionId" -> "progress-test-session"
                    "notification" -> {
                        val notif = args?.firstOrNull()
                        if (notif is ProgressNotification) {
                            sentNotifications += notif
                        }
                        Unit
                    }
                    else -> null
                }
            } as ClientConnection

            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val server = createAgentMcpServer(host, catalog)
                        val png = writePng(temp, "face.png")

                        val tool = server.tools.getValue("project")
                        val token = RequestId.StringId("tok-progress-42")
                        val callReq = CallToolRequest(
                            CallToolRequestParams(
                                name = "project",
                                arguments = buildJsonObject {
                                    put("op", "create_artwork")
                                    putJsonObject("request") {
                                        put("state", host.snapshot().state)
                                        put("width", 96)
                                        put("height", 96)
                                        putJsonArray("layers") {
                                            addJsonObject {
                                                put("name", "Face")
                                                put("path", png)
                                                put("x", 24)
                                                put("y", 24)
                                            }
                                        }
                                    }
                                },
                                meta = RequestMeta(buildJsonObject { put("progressToken", "tok-progress-42") }),
                            ),
                        )
                        val response = tool.handler(recordingClient, callReq)
                        assertNotEquals(true, response.isError, "Tool call failed: ${response.structuredContent}")
                        assertTrue(sentNotifications.isNotEmpty(), "Expected at least one MCP ProgressNotification")
                        assertTrue(sentNotifications.all { it.params.progressToken == token })
                        assertTrue(sentNotifications.all { it.params.total == 100.0 && it.params.progress in 0.0..100.0 })
                        assertTrue(sentNotifications.any { !it.params.message.isNullOrBlank() })
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun waitMsExpiryWhileRunningReturnsCurrentStepAndElapsedMs() = runBlocking {
        WorkspaceJobs().use { jobs ->
            val stepReported = CompletableDeferred<Unit>()
            val releaseJob = CompletableDeferred<Unit>()
            val started = jobs.start("workspace_apply_edits", "proj-1", "proj-1:1:1") {
                progress(
                    0.35f,
                    "Preparing and rebuilding edit 2/3: canvas_warp",
                    WorkspaceJobStep(index = 1, total = 3, operation = "canvas_warp", stage = "preparing"),
                )
                stepReported.complete(Unit)
                releaseJob.await()
                WorkspaceOperationOutput(buildJsonObject { put("ok", true) })
            }

            stepReported.await()
            val runningSnap = jobs.wait(started.id, timeoutMillis = 40)
            assertFalse(runningSnap.status.terminal)
            assertEquals(WorkspaceJobStatus.RUNNING, runningSnap.status)

            val json = runningSnap.toJson()
            assertEquals("running", json.getValue("status").jsonPrimitive.content)
            assertEquals(false, json.getValue("terminal").jsonPrimitive.boolean)
            assertTrue(json.getValue("elapsed_ms").jsonPrimitive.long >= 0L)
            val currentStep = json.getValue("current_step").jsonObject
            assertEquals(1, currentStep.getValue("index").jsonPrimitive.int)
            assertEquals(3, currentStep.getValue("total").jsonPrimitive.int)
            assertEquals("canvas_warp", currentStep.getValue("operation").jsonPrimitive.content)
            assertEquals("preparing", currentStep.getValue("stage").jsonPrimitive.content)

            // Snapshot must conform to the strict job snapshot schema.
            validateWorkspaceResult("workspace_apply_edits", WorkspaceJobResultSchemas.snapshot("workspace_apply_edits"), json)

            releaseJob.complete(Unit)
            val completedSnap = jobs.wait(started.id, timeoutMillis = 5_000)
            assertEquals(WorkspaceJobStatus.COMPLETED, completedSnap.status)
            assertNull(completedSnap.toJson()["current_step"])
        }
    }
}
