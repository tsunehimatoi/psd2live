package io.github.psd2live.application

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardWatchEventKinds
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Metadata published by each running PSD2Live process in `~/.psd2live/instances/<instanceId>.json`. */
data class RunningInstanceInfo(
    val instanceId: String,
    val pid: Long,
    val startInstant: String,
    val kind: String = KIND_GUI,
    val ipcPort: Int? = null,
    val ipcToken: String? = null,
    val mcpEndpoint: String? = null,
    val mcpProfile: String? = null,
    val projectId: String? = null,
    val projectName: String? = null,
    val projectFile: String? = null,
    val dirty: Boolean = false,
    val startedAt: Long = System.currentTimeMillis(),
    val lastActiveAt: Long = System.currentTimeMillis(),
    val isCurrent: Boolean = false,
) {
    val mcpPort: Int?
        get() = mcpEndpoint?.let { runCatching { java.net.URI(it).port.takeIf { p -> p > 0 } }.getOrNull() }

    companion object {
        const val KIND_GUI = "gui"
        const val KIND_HEADLESS = "headless"
    }
}

/**
 * Cross-process registry of running PSD2Live instances under `~/.psd2live/instances/`.
 *
 * Every live instance publishes its own `<instanceId>.json` (owner-only permissions) and updates it whenever
 * its open project, MCP endpoint, or focus timestamp changes. Stale entries whose PID/startInstant is no
 * longer alive are automatically pruned on scan.
 */
class AppInstanceRegistry(
    val directory: Path = defaultDirectory(),
    val currentInstanceId: String = newInstanceId(),
    private val kind: String = RunningInstanceInfo.KIND_GUI,
    private val isProcessAlive: (Long, String) -> Boolean = Companion::defaultIsProcessAlive,
) : AutoCloseable {
    private val process = ProcessHandle.current()
    private val pid = process.pid()
    private val startInstant = process.info().startInstant().orElse(Instant.EPOCH).toString()
    private val startedAt = System.currentTimeMillis()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var currentSnapshot = RunningInstanceInfo(
        instanceId = currentInstanceId,
        pid = pid,
        startInstant = startInstant,
        kind = kind,
        startedAt = startedAt,
        lastActiveAt = startedAt,
        isCurrent = true,
    )

    private val _instances = MutableStateFlow<List<RunningInstanceInfo>>(emptyList())
    val instances: StateFlow<List<RunningInstanceInfo>> = _instances.asStateFlow()

    private val file: Path = directory.resolve("$currentInstanceId.json")
    private var watchJob: Job? = null

    @Synchronized
    fun publish(transform: (RunningInstanceInfo) -> RunningInstanceInfo = { it }) {
        if (closed.get()) return
        val next = transform(currentSnapshot).copy(
            instanceId = currentInstanceId,
            pid = pid,
            startInstant = startInstant,
            kind = kind,
            startedAt = startedAt,
            isCurrent = true,
        )
        currentSnapshot = next
        runCatching { writeRecord(file, next) }
        refresh()
    }

    fun markActive() {
        publish { it.copy(lastActiveAt = System.currentTimeMillis()) }
    }

    fun updateMcp(endpoint: String?, profile: String?) {
        publish { it.copy(mcpEndpoint = endpoint, mcpProfile = profile) }
    }

    fun updateProject(projectId: String?, projectName: String?, projectFile: String?, dirty: Boolean) {
        publish {
            it.copy(
                projectId = projectId,
                projectName = projectName,
                projectFile = projectFile,
                dirty = dirty,
            )
        }
    }

    fun updateIpc(port: Int?, token: String?) {
        publish { it.copy(ipcPort = port, ipcToken = token) }
    }

    /** Lists all currently alive instances (pruning dead entries), sorted with most recently active first. */
    fun listLiveInstances(): List<RunningInstanceInfo> {
        if (!Files.isDirectory(directory)) return if (closed.get()) emptyList() else listOf(currentSnapshot)
        val live = ArrayList<RunningInstanceInfo>()
        runCatching {
            Files.list(directory).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }.forEach { entry ->
                    val parsed = readRecord(entry)
                    if (parsed == null) {
                        runCatching { Files.deleteIfExists(entry) }
                        return@forEach
                    }
                    val alive = parsed.instanceId == currentInstanceId && !closed.get() ||
                        isProcessAlive(parsed.pid, parsed.startInstant)
                    if (alive) {
                        live += parsed.copy(isCurrent = parsed.instanceId == currentInstanceId)
                    } else {
                        runCatching { Files.deleteIfExists(entry) }
                        runCatching { Files.deleteIfExists(directory.resolve("${parsed.instanceId}.lock")) }
                    }
                }
            }
        }
        return live.sortedWith(compareByDescending<RunningInstanceInfo> { it.isCurrent }.thenByDescending { it.lastActiveAt })
    }

    /** Refreshes the reactive [instances] StateFlow immediately. */
    fun refresh(): List<RunningInstanceInfo> {
        val live = listLiveInstances()
        _instances.value = live
        return live
    }

    /** True if [instanceId] belongs to a currently live registered instance. */
    fun isInstanceAlive(instanceId: String): Boolean {
        if (instanceId == currentInstanceId && !closed.get()) return true
        val entry = directory.resolve("$instanceId.json")
        val parsed = readRecord(entry) ?: return false
        return isProcessAlive(parsed.pid, parsed.startInstant)
    }

    /** Returns another live instance that currently has [projectFile] open, or null if none. */
    fun findInstanceHoldingProject(projectFile: Path): RunningInstanceInfo? {
        val targetKey = normalizePathKey(projectFile)
        return listLiveInstances().firstOrNull { instance ->
            !instance.isCurrent &&
                instance.projectFile != null &&
                normalizePathKey(Path.of(instance.projectFile)) == targetKey
        }
    }

    /** Starts watching [directory] for peer instance updates until [close] or [scope] cancellation. */
    fun startWatching(scope: CoroutineScope) {
        if (watchJob != null) return
        Files.createDirectories(directory)
        refresh()
        watchJob = scope.launch(Dispatchers.IO) {
            val watchService = runCatching {
                FileSystems.getDefault().newWatchService().also { ws ->
                    directory.register(
                        ws,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_DELETE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                    )
                }
            }.getOrNull()
            try {
                while (isActive && !closed.get()) {
                    if (watchService != null) {
                        val key = runCatching { watchService.poll(2, TimeUnit.SECONDS) }.getOrNull()
                        if (key != null) {
                            key.pollEvents()
                            key.reset()
                            delay(100)
                        }
                    } else {
                        delay(2_000)
                    }
                    refresh()
                }
            } finally {
                runCatching { watchService?.close() }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        watchJob?.cancel()
        watchJob = null
        runCatching { Files.deleteIfExists(file) }
    }

    private fun writeRecord(target: Path, info: RunningInstanceInfo) {
        Files.createDirectories(directory)
        val payload = encodeRecord(info).toString()
        val temp = Files.createTempFile(directory, ".inst-", ".tmp")
        try {
            restrictPermissions(temp)
            Files.writeString(temp, payload, Charsets.UTF_8)
            retryWindowsMove(temp, target)
            restrictPermissions(target)
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(temp) }
            throw t
        }
    }

    private fun retryWindowsMove(source: Path, target: Path) {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val delays = longArrayOf(15L, 30L, 60L, 100L)
        var attempt = 0
        while (true) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (failure: java.nio.file.FileSystemException) {
                if (!isWindows || attempt >= delays.size) throw failure
                Thread.sleep(delays[attempt++])
            }
        }
    }

    companion object {
        fun defaultDirectory(): Path = Path.of(System.getProperty("user.home"), ".psd2live", "instances")

        fun newInstanceId(kind: String = RunningInstanceInfo.KIND_GUI): String {
            val pid = ProcessHandle.current().pid()
            val start = ProcessHandle.current().info().startInstant().orElseGet(Instant::now).toEpochMilli()
            return "$kind-$pid-$start"
        }

        internal fun defaultIsProcessAlive(pid: Long, startInstant: String): Boolean {
            if (pid <= 0L) return false
            val handle = ProcessHandle.of(pid).orElse(null) ?: return false
            if (!handle.isAlive) return false
            val actualStart = handle.info().startInstant().orElse(Instant.EPOCH).toString()
            return startInstant.isBlank() || actualStart == startInstant || startInstant == Instant.EPOCH.toString()
        }

        internal fun normalizePathKey(path: Path): String {
            val normalized = runCatching { path.toAbsolutePath().normalize().toString() }.getOrElse { path.toString() }
            return if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
                normalized.lowercase()
            } else {
                normalized
            }
        }

        internal fun encodeRecord(info: RunningInstanceInfo): JsonObject = buildJsonObject {
            put("version", 1)
            put("instanceId", info.instanceId)
            put("pid", info.pid)
            put("startInstant", info.startInstant)
            put("kind", info.kind)
            info.ipcPort?.let { put("ipcPort", it) }
            info.ipcToken?.let { put("ipcToken", it) }
            info.mcpEndpoint?.let { put("mcpEndpoint", it) }
            info.mcpProfile?.let { put("mcpProfile", it) }
            info.projectId?.let { put("projectId", it) }
            info.projectName?.let { put("projectName", it) }
            info.projectFile?.let { put("projectFile", it) }
            put("dirty", info.dirty)
            put("startedAt", info.startedAt)
            put("lastActiveAt", info.lastActiveAt)
        }

        internal fun readRecord(path: Path): RunningInstanceInfo? = runCatching {
            val json = Json.parseToJsonElement(Files.readString(path, Charsets.UTF_8)).jsonObject
            RunningInstanceInfo(
                instanceId = json.getValue("instanceId").jsonPrimitive.content,
                pid = json.getValue("pid").jsonPrimitive.longOrNull ?: return null,
                startInstant = json["startInstant"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                kind = json["kind"]?.jsonPrimitive?.contentOrNull ?: RunningInstanceInfo.KIND_GUI,
                ipcPort = json["ipcPort"]?.jsonPrimitive?.intOrNull,
                ipcToken = json["ipcToken"]?.jsonPrimitive?.contentOrNull,
                mcpEndpoint = json["mcpEndpoint"]?.jsonPrimitive?.contentOrNull,
                mcpProfile = json["mcpProfile"]?.jsonPrimitive?.contentOrNull,
                projectId = json["projectId"]?.jsonPrimitive?.contentOrNull,
                projectName = json["projectName"]?.jsonPrimitive?.contentOrNull,
                projectFile = json["projectFile"]?.jsonPrimitive?.contentOrNull,
                dirty = json["dirty"]?.jsonPrimitive?.booleanOrNull ?: false,
                startedAt = json["startedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                lastActiveAt = json["lastActiveAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.getOrNull()

        private fun restrictPermissions(path: Path) {
            val posix = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
            if (posix != null) {
                runCatching { posix.setPermissions(PosixFilePermissions.fromString("rw-------")) }
                return
            }
            val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
            if (acl != null) {
                runCatching {
                    val entry = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(acl.owner)
                        .setPermissions(AclEntryPermission.values().toSet())
                        .build()
                    acl.acl = listOf(entry)
                }
            }
        }
    }
}
