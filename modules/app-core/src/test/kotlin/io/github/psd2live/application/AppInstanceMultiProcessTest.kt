/** Tests multi-process instance locking, peer registry pruning, loopback focus IPC, and crash recovery isolation. */
package io.github.psd2live.application

import io.github.psd2live.AppInstanceLock
import io.github.psd2live.UserData
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class AppInstanceMultiProcessTest {
    @TempDir lateinit var temp: Path

    @Test fun multipleInstancesAcquireIndependentLocksAndBlockUserDataClear() {
        val store = Files.createDirectories(temp.resolve("store"))
        val cache = Files.createDirectories(temp.resolve("cache"))
        val lock1 = assertNotNull(AppInstanceLock.acquireInstance(store, "gui-1001-1"))
        val lock2 = assertNotNull(AppInstanceLock.acquireInstance(store, "gui-1002-2"))
        try {
            assertTrue(AppInstanceLock.hasAnyLiveInstance(store))
            assertFalse(UserData(store, listOf(cache)) {}.clear())
        } finally {
            lock1.close()
            lock2.close()
        }
        assertFalse(AppInstanceLock.hasAnyLiveInstance(store))
    }

    @Test fun registryTracksLivePeersPrunesDeadOnesAndDetectsProjectConflicts() {
        val dir = temp.resolve("instances")
        val aliveIds = mutableSetOf(1001L, 2002L)
        val regA = AppInstanceRegistry(
            directory = dir,
            currentInstanceId = "gui-1001-a",
            isProcessAlive = { pid, _ -> pid in aliveIds },
        )
        val regB = AppInstanceRegistry(
            directory = dir,
            currentInstanceId = "gui-2002-b",
            isProcessAlive = { pid, _ -> pid in aliveIds },
        )
        try {
            val sharedProject = temp.resolve("Hero.psd2live").toAbsolutePath().normalize()
            regA.publish {
                it.copy(
                    pid = 1001L,
                    projectId = "proj-a",
                    projectName = "Hero.psd2live",
                    projectFile = sharedProject.toString(),
                    mcpEndpoint = "http://127.0.0.1:23871/mcp",
                )
            }
            // Write a peer record with explicit peer PID (since publish uses current PID)
            val peerInfo = RunningInstanceInfo(
                instanceId = "gui-1001-peer",
                pid = 1001L,
                startInstant = "s1",
                projectId = "proj-a",
                projectName = "Hero.psd2live",
                projectFile = sharedProject.toString(),
                mcpEndpoint = "http://127.0.0.1:23871/mcp",
            )
            Files.writeString(dir.resolve("gui-1001-peer.json"), AppInstanceRegistry.encodeRecord(peerInfo).toString())
            val deadInfo = RunningInstanceInfo(
                instanceId = "gui-9999-dead",
                pid = 9999L,
                startInstant = "s9",
                projectFile = sharedProject.toString(),
            )
            Files.writeString(dir.resolve("gui-9999-dead.json"), AppInstanceRegistry.encodeRecord(deadInfo).toString())

            val live = regB.listLiveInstances()
            assertTrue(live.any { it.instanceId == "gui-1001-peer" })
            assertTrue(live.none { it.instanceId == "gui-9999-dead" })
            assertFalse(Files.exists(dir.resolve("gui-9999-dead.json")))

            val holder = regB.findInstanceHoldingProject(sharedProject)
            assertNotNull(holder)
            assertEquals("gui-1001-peer", holder.instanceId)
        } finally {
            regA.close()
            regB.close()
        }
    }

    @Test fun loopbackFocusIpcAuthenticatesAndInvokesCallback() {
        val focused = CountDownLatch(1)
        val server = InstanceIpcServer(onFocusRequested = { focused.countDown() })
        server.use {
            val port = it.start()
            assertTrue(port > 0)
            val validInfo = RunningInstanceInfo(
                instanceId = "gui-test",
                pid = ProcessHandle.current().pid(),
                startInstant = "",
                ipcPort = port,
                ipcToken = it.token,
            )
            assertTrue(InstanceIpcClient.ping(validInfo))
            assertTrue(InstanceIpcClient.requestFocus(validInfo))
            assertTrue(focused.await(2, TimeUnit.SECONDS))

            val badTokenInfo = validInfo.copy(ipcToken = "wrong-token")
            assertFalse(InstanceIpcClient.requestFocus(badTokenInfo))
        }
    }

    @Test fun sessionRecoveryIsolatesPerInstanceAndIgnoresLivePeers() {
        val store = Files.createDirectories(temp.resolve("store"))
        val projA = Files.createDirectories(store.resolve("proj-a"))
        Files.writeString(projA.resolve("HEAD.json"), "{}")
        val projDead = Files.createDirectories(store.resolve("proj-dead"))
        Files.writeString(projDead.resolve("HEAD.json"), "{}")

        val aliveInstances = mutableSetOf("inst-a", "inst-b")
        val recA = SessionRecovery(store, instanceId = "inst-a", isInstanceAlive = { it in aliveInstances })
        val recB = SessionRecovery(store, instanceId = "inst-b", isInstanceAlive = { it in aliveInstances })
        val recDead = SessionRecovery(store, instanceId = "inst-dead", isInstanceAlive = { it in aliveInstances })

        recA.record(SessionRecovery.Session(store, "proj-a", null, "a.psd", "Project A"))
        // While inst-a is alive, inst-b must NOT offer inst-a's active session for crash recovery.
        assertNull(recB.pendingForRecovery())

        // A crashed instance's marker IS offered for recovery, and forgetting it removes only that marker.
        recDead.record(SessionRecovery.Session(store, "proj-dead", null, "dead.psd", "Crashed Project"))
        val offered = assertNotNull(recB.pendingForRecovery())
        assertEquals("proj-dead", offered.projectId)
        recB.forget(offered)
        assertNull(recB.pendingForRecovery())
        // inst-a's active marker is still untouched.
        assertNotNull(recA.pending())
    }
}
