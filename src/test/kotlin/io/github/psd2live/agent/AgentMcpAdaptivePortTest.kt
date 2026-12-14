package io.github.psd2live.agent

import io.github.psd2live.application.AppInstanceRegistry
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.RunningInstanceInfo
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceOperations
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import kotlin.test.*

class AgentMcpAdaptivePortTest {
    @TempDir lateinit var temp: Path

    @Test fun fallsBackToNextAvailablePortWithoutChangingPreferredSetting() {
        val blocker = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val occupiedPort = blocker.localPort
        val token = AgentMcpCredentials.generateToken()
        var saved = AgentMcpSettings(enabled = true, port = occupiedPort, token = token)
        val settingsStore = object : AgentMcpSettingsStore {
            override fun load(): AgentMcpSettings = saved
            override fun save(settings: AgentMcpSettings) { saved = settings }
        }
        val presentation = HeadlessPresentation()
        val host = WorkspaceHost(presentation, temp.resolve("store"))
        presentation.attach(host)
        val registry = AppInstanceRegistry(directory = temp.resolve("instances"), currentInstanceId = "gui-test-1")
        registry.publish { it.copy(projectName = "Demo.psd2live") }
        val controller = AgentMcpController(host, store = settingsStore, instanceRegistry = registry)
        try {
            val status = controller.start()
            val running = assertIs<AgentMcpStatus.Running>(status)
            assertTrue(running.connection.portFallback, "Expected portFallback=true when preferred port is occupied")
            assertEquals(occupiedPort, running.connection.preferredPort)
            assertTrue(running.connection.port > occupiedPort)
            // Preferred port in settings store must remain untouched.
            assertEquals(occupiedPort, saved.port)
            assertEquals(occupiedPort, controller.settings.value.port)
        } finally {
            controller.close()
            registry.close()
            host.close()
            presentation.close()
            blocker.close()
        }
    }

    @Test fun workspaceListInstancesReturnsLiveRegistryEntries() = runBlocking {
        val presentation = HeadlessPresentation()
        val host = WorkspaceHost(presentation, temp.resolve("store2"))
        presentation.attach(host)
        val registry = AppInstanceRegistry(directory = temp.resolve("instances2"), currentInstanceId = "gui-self")
        registry.publish {
            it.copy(
                projectId = "p1",
                projectName = "ModelA.psd2live",
                mcpEndpoint = "http://127.0.0.1:23871/mcp",
                mcpProfile = "core",
            )
        }
        val operations = WorkspaceOperations(host, instanceRegistry = registry)
        try {
            val output = operations.registry.invoke(
                "workspace_list_instances",
                JsonObject(emptyMap()),
                io.github.psd2live.application.WorkspaceOperationContext(io.github.psd2live.project.MutationAuthor.AGENT),
            )
            val total = output.data.getValue("total").jsonPrimitive.int
            val list = output.data.getValue("instances").jsonArray
            assertEquals(1, total)
            assertEquals(1, list.size)
            val first = list[0].jsonObject
            assertEquals("gui-self", first.getValue("instance_id").jsonPrimitive.content)
            assertEquals("ModelA.psd2live", first.getValue("project_name").jsonPrimitive.content)
            assertEquals("http://127.0.0.1:23871/mcp", first.getValue("mcp_endpoint").jsonPrimitive.content)
        } finally {
            operations.close()
            registry.close()
            host.close()
            presentation.close()
        }
    }
}
