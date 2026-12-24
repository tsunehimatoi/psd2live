package io.github.psd2live.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.prefs.AbstractPreferences
import java.util.prefs.BackingStoreException
import java.util.prefs.Preferences

/**
 * Central access point for PSD2Live user preferences.
 *
 * Preferences are persisted in a single UTF-8 JSON file (`preferences.json`) rather than relying on
 * platform Java Preferences (such as the Windows Registry `HKCU\Software\JavaSoft\Prefs`).
 *
 * Resolution order:
 * 1. Explicit file or directory override via JVM property (`psd2live.prefs.file` / `psd2live.prefs.dir`)
 *    or environment variable (`PSD2LIVE_PREFS_FILE` / `PSD2LIVE_PREFS_DIR`). Never reads legacy Java Preferences.
 * 2. Portable sidecar file (`<install-dir>/preferences.json`) when running from a packaged launcher
 *    (`jpackage.app-path`) and that file already exists. Never reads legacy Java Preferences.
 * 3. Custom `java.util.prefs.PreferencesFactory` (such as `MemoryPreferencesFactory` in automated tests)
 *    when explicitly set via JVM system property, keeping tests isolated in memory.
 * 4. Default user preferences file at `<user.home>/.psd2live/preferences.json`. On the very first run
 *    (when the file does not exist yet), attempts a one-time best-effort migration of existing PSD2Live
 *    nodes from legacy Java Preferences; any `SecurityException` or access failure is safely ignored.
 * 5. Process-local in-memory fallback if the chosen file location cannot be created or written, so the
 *    application still starts cleanly with default values.
 */
object AppPreferences {
	const val PROP_PREFS_FILE = "psd2live.prefs.file"
	const val PROP_PREFS_DIR = "psd2live.prefs.dir"
	const val ENV_PREFS_FILE = "PSD2LIVE_PREFS_FILE"
	const val ENV_PREFS_DIR = "PSD2LIVE_PREFS_DIR"
	const val DEFAULT_FILE_NAME = "preferences.json"

	private const val PREFS_FACTORY_PROP = "java.util.prefs.PreferencesFactory"
	private const val JPACKAGE_APP_PATH_PROP = "jpackage.app-path"

	enum class BackendKind {
		FILE,
		PLATFORM,
		MEMORY,
	}

	data class BackendInfo(
		val kind: BackendKind,
		val file: Path? = null,
		val migratedFromLegacy: Boolean = false,
		val fallbackReason: String? = null,
	)

	internal data class ResolvedBackend(
		val root: Preferences,
		val info: BackendInfo,
		val fileStore: FilePreferencesStore? = null,
	)

	private val resolved: ResolvedBackend by lazy {
		resolveBackend(
			prefsFileOverride = firstNonBlank(System.getProperty(PROP_PREFS_FILE), System.getenv(ENV_PREFS_FILE)),
			prefsDirOverride = firstNonBlank(System.getProperty(PROP_PREFS_DIR), System.getenv(ENV_PREFS_DIR)),
			jpackageAppPath = System.getProperty(JPACKAGE_APP_PATH_PROP)?.takeIf(String::isNotBlank),
			customPreferencesFactory = System.getProperty(PREFS_FACTORY_PROP)?.takeIf(String::isNotBlank),
			defaultFile = defaultUserPreferencesFile(),
			legacyRootProvider = { Preferences.userRoot() },
		)
	}

	fun userRoot(): Preferences = resolved.root

	fun userNodeForPackage(clazz: Class<*>): Preferences {
		require(!clazz.isArray) { "Arrays have no associated preferences node." }
		val name = clazz.name
		val lastDot = name.lastIndexOf('.')
		val path = if (lastDot < 0) "<unnamed>" else name.substring(0, lastDot).replace('.', '/')
		return userRoot().node(path)
	}

	fun backendInfo(): BackendInfo = resolved.info

	fun storageFile(): Path? = resolved.info.file

	fun storageLocationDescription(
		osName: String = System.getProperty("os.name").orEmpty(),
		memoryLabel: String = "In-memory (temporary)",
	): String = describeStorageLocation(resolved.info, osName, memoryLabel)

	internal fun describeStorageLocation(
		info: BackendInfo,
		osName: String = System.getProperty("os.name").orEmpty(),
		memoryLabel: String = "In-memory (temporary)",
	): String = when (info.kind) {
		BackendKind.FILE -> info.file?.toString() ?: DEFAULT_FILE_NAME
		BackendKind.MEMORY -> memoryLabel
		BackendKind.PLATFORM -> {
			val os = osName.lowercase()
			when {
				os.contains("win") -> "HKEY_CURRENT_USER\\Software\\JavaSoft\\Prefs"
				os.contains("mac") -> "~/Library/Preferences/com.apple.java.util.prefs.plist"
				else -> "~/.java/.userPrefs"
			}
		}
	}

	fun flushAll() {
		runCatching { resolved.fileStore?.flushIfDirty() }
		runCatching { resolved.root.flush() }
	}

	/**
	 * Clears all PSD2Live preference nodes (`io/github/psd2live` and `io.github.psd2live.*`) from the
	 * active backend, deletes the active `preferences.json` file if file-backed, and best-effort clears
	 * any legacy Java Preferences nodes without failing when platform preferences are inaccessible.
	 */
	fun clearPsd2LiveNodes() {
		runCatching { clearNodesOn(userRoot()) }
		resolved.fileStore?.let { store ->
			runCatching { store.deleteBackingFile() }
		}
		if (resolved.info.kind != BackendKind.PLATFORM) {
			runCatching { clearNodesOn(Preferences.userRoot()) }
		}
	}

	internal fun clearNodesOn(root: Preferences) {
		if (root.nodeExists("io/github/psd2live")) root.node("io/github/psd2live").removeNode()
		root.childrenNames()
			.filter { it == "io.github.psd2live" || it.startsWith("io.github.psd2live.") }
			.forEach { root.node(it).removeNode() }
		root.flush()
	}

	internal fun resolveBackend(
		prefsFileOverride: String? = null,
		prefsDirOverride: String? = null,
		jpackageAppPath: String? = null,
		customPreferencesFactory: String? = null,
		defaultFile: Path? = defaultUserPreferencesFile(),
		legacyRootProvider: () -> Preferences = { Preferences.userRoot() },
		logger: (String) -> Unit = { System.err.println(it) },
	): ResolvedBackend {
		// 1. Explicit file/dir override: isolated, never touches legacy Java Preferences.
		val explicitFile = explicitPreferencesFile(prefsFileOverride, prefsDirOverride)
		if (explicitFile != null) {
			return openFileOrMemory(explicitFile, migrateFromLegacy = false, legacyRootProvider = legacyRootProvider, logger = logger)
		}

		// 2. Portable sidecar preferences.json next to packaged launcher: isolated, self-contained.
		val portableSidecar = portableSidecarFile(jpackageAppPath)
		if (portableSidecar != null) {
			return openFileOrMemory(portableSidecar, migrateFromLegacy = false, legacyRootProvider = legacyRootProvider, logger = logger)
		}

		// 3. Explicit PreferencesFactory (e.g. MemoryPreferencesFactory in Gradle test JVMs).
		if (!customPreferencesFactory.isNullOrBlank()) {
			val factoryAttempt = runCatching { legacyRootProvider() }
			if (factoryAttempt.isSuccess) {
				return ResolvedBackend(
					root = factoryAttempt.getOrThrow(),
					info = BackendInfo(BackendKind.PLATFORM),
				)
			}
			val reason = formatReason(factoryAttempt.exceptionOrNull())
			logger("Configured PreferencesFactory '$customPreferencesFactory' unavailable ($reason); using temporary in-memory preferences.")
			return ResolvedBackend(
				root = createMemoryRoot(),
				info = BackendInfo(BackendKind.MEMORY, fallbackReason = reason),
			)
		}

		// 4. Default ~/.psd2live/preferences.json with one-time best-effort migration from legacy Java Preferences.
		if (defaultFile != null) {
			return openFileOrMemory(defaultFile, migrateFromLegacy = true, legacyRootProvider = legacyRootProvider, logger = logger)
		}

		logger("User home directory unavailable; using temporary in-memory preferences.")
		return ResolvedBackend(
			root = createMemoryRoot(),
			info = BackendInfo(BackendKind.MEMORY, fallbackReason = "user.home unavailable"),
		)
	}

	internal fun createFileRoot(file: Path): Preferences {
		val normalized = file.toAbsolutePath().normalize()
		val store = FilePreferencesStore(normalized)
		store.verifyWritable()
		return store.root
	}

	internal fun createMemoryRoot(): Preferences = MemoryPreferencesNode(null, "")

	private fun openFileOrMemory(
		file: Path,
		migrateFromLegacy: Boolean,
		legacyRootProvider: () -> Preferences,
		logger: (String) -> Unit,
	): ResolvedBackend {
		val normalized = file.toAbsolutePath().normalize()
		val attempt = runCatching {
			val existedBefore = Files.isRegularFile(normalized)
			val store = FilePreferencesStore(normalized)
			store.verifyWritable()
			var migrated = false
			if (migrateFromLegacy && !existedBefore) {
				migrated = migrateLegacyPreferencesInto(store, legacyRootProvider, logger)
				// Persist immediately (even if empty) so subsequent launches never touch legacy Java Preferences.
				store.persistInitialFile()
			}
			ResolvedBackend(
				root = store.root,
				info = BackendInfo(BackendKind.FILE, file = normalized, migratedFromLegacy = migrated),
				fileStore = store,
			)
		}
		if (attempt.isSuccess) return attempt.getOrThrow()

		val reason = formatReason(attempt.exceptionOrNull())
		logger("Preferences file '$normalized' unavailable ($reason); using temporary in-memory preferences.")
		return ResolvedBackend(
			root = createMemoryRoot(),
			info = BackendInfo(BackendKind.MEMORY, fallbackReason = reason),
		)
	}

	/**
	 * Copies PSD2Live's legacy Java Preferences subtrees (`io/github/psd2live` and `io.github.psd2live*`)
	 * into [store]. Never modifies or deletes legacy entries, and safely ignores `SecurityException` or
	 * any other failure when the platform preference store is inaccessible.
	 */
	internal fun migrateLegacyPreferencesInto(
		store: FilePreferencesStore,
		legacyRootProvider: () -> Preferences = { Preferences.userRoot() },
		logger: (String) -> Unit = { System.err.println(it) },
	): Boolean {
		val legacyRoot = runCatching { legacyRootProvider() }.onFailure { failure ->
			logger("Skipping legacy Java Preferences migration (${formatReason(failure)}).")
		}.getOrNull() ?: return false

		val imported = LinkedHashMap<String, MutableMap<String, String>>()
		var hadAccessFailure = false

		fun copySubtree(node: Preferences) {
			val path = FilePreferencesStore.normalizePath(node.absolutePath())
			val map = imported.getOrPut(path) { LinkedHashMap() }
			for (key in node.keys()) {
				val value = node.get(key, null)
				if (value != null) map[key] = value
			}
			for (childName in node.childrenNames()) {
				runCatching { copySubtree(node.node(childName)) }.onFailure { hadAccessFailure = true }
			}
		}

		runCatching {
			if (legacyRoot.nodeExists("io/github/psd2live")) {
				copySubtree(legacyRoot.node("io/github/psd2live"))
			}
		}.onFailure { failure ->
			hadAccessFailure = true
			logger("Skipping legacy package preferences migration (${formatReason(failure)}).")
		}

		runCatching {
			val rootChildren = legacyRoot.childrenNames()
				.filter { it == "io.github.psd2live" || it.startsWith("io.github.psd2live.") }
			for (child in rootChildren) {
				runCatching { copySubtree(legacyRoot.node(child)) }.onFailure { hadAccessFailure = true }
			}
		}.onFailure { failure ->
			hadAccessFailure = true
			logger("Skipping legacy settings preferences migration (${formatReason(failure)}).")
		}

		if (imported.isEmpty()) {
			if (hadAccessFailure) {
				logger("Legacy Java Preferences could not be read; starting with default preferences.")
			}
			return false
		}
		store.importNodes(imported)
		return true
	}

	private fun explicitPreferencesFile(fileOverride: String?, dirOverride: String?): Path? {
		fileOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
			return Path.of(raw).toAbsolutePath().normalize()
		}
		dirOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
			return Path.of(raw).resolve(DEFAULT_FILE_NAME).toAbsolutePath().normalize()
		}
		return null
	}

	private fun portableSidecarFile(jpackageAppPath: String?): Path? {
		if (jpackageAppPath.isNullOrBlank()) return null
		val appDir = runCatching { Path.of(jpackageAppPath).toAbsolutePath().parent }.getOrNull() ?: return null
		val candidate = appDir.resolve(DEFAULT_FILE_NAME).normalize()
		return candidate.takeIf { runCatching { Files.isRegularFile(it) }.getOrDefault(false) }
	}

	private fun defaultUserPreferencesFile(): Path? =
		System.getProperty("user.home")?.trim()?.takeIf { it.isNotEmpty() }?.let { home ->
			Path.of(home, ".psd2live", DEFAULT_FILE_NAME).toAbsolutePath().normalize()
		}

	private fun firstNonBlank(vararg values: String?): String? =
		values.firstOrNull { !it.isNullOrBlank() }?.trim()

	private fun formatReason(error: Throwable?): String {
		if (error == null) return "unknown error"
		val message = error.message?.trim().orEmpty()
		return if (message.isEmpty()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $message"
	}
}

/**
 * Thread-safe, multi-process-safe JSON-file-backed implementation of [Preferences].
 *
 * Concurrency & locking:
 * - In-process lock ordering invariant: [AbstractPreferences.lock] is always acquired before
 *   [FilePreferencesStore.lock], and [FilePreferencesStore] never calls back into [AbstractPreferences]
 *   while holding its lock.
 * - Cross-process safety: writes track key/node-level deltas (`pendingMutations`). On [flush], the store
 *   acquires an advisory lock on `<file>.lock`, reloads the latest JSON from disk, replays its pending
 *   deltas on top, and atomically replaces `<file>`, so concurrent PSD2Live instances modifying different
 *   keys never clobber one another.
 */
internal class FilePreferencesStore(val file: Path) {
	private sealed interface Mutation {
		data class Put(val path: String, val key: String, val value: String) : Mutation
		data class RemoveKey(val path: String, val key: String) : Mutation
		data class EnsureNode(val path: String) : Mutation
		data class RemoveNode(val path: String) : Mutation
	}

	private val lock = Any()
	private val nodes = HashMap<String, MutableMap<String, String>>().apply {
		put("/", HashMap())
	}
	private val pendingMutations = ArrayList<Mutation>()
	private var dirty = false
	private val flushScheduled = AtomicBoolean(false)

	val root: Preferences = Node(null, "")

	init {
		loadFromDisk()
		registerForShutdown(this)
	}

	fun verifyWritable() {
		val parent = file.parent ?: throw IOException("Preferences path has no parent directory: $file")
		Files.createDirectories(parent)
		if (Files.isDirectory(file)) {
			throw IOException("Preferences path is a directory: $file")
		}
		if (Files.exists(file) && !Files.isWritable(file)) {
			throw IOException("Preferences file is not writable: $file")
		}
		val probe = parent.resolve(".${file.fileName}.${ProcessHandle.current().pid()}.${tempCounter.incrementAndGet()}.probe")
		try {
			Files.writeString(probe, "", StandardCharsets.UTF_8)
		} finally {
			runCatching { Files.deleteIfExists(probe) }
		}
	}

	/** Seeds the store with migrated nodes before first persistence. */
	fun importNodes(imported: Map<String, Map<String, String>>) {
		synchronized(lock) {
			for ((rawPath, entries) in imported) {
				val path = normalizePath(rawPath)
				applyMutationLocked(nodes, Mutation.EnsureNode(path))
				pendingMutations.add(Mutation.EnsureNode(path))
				for ((key, value) in entries) {
					val mutation = Mutation.Put(path, key, value)
					applyMutationLocked(nodes, mutation)
					pendingMutations.add(mutation)
				}
			}
			dirty = true
		}
	}

	/** Writes the initial file immediately so first-run migration is recorded on disk. */
	fun persistInitialFile() {
		synchronized(lock) {
			flushScheduled.set(false)
			withFileLock {
				val merged = readNodesFromDisk() ?: deepCopy(nodes)
				if (pendingMutations.isNotEmpty()) {
					for (mutation in pendingMutations) {
						applyMutationLocked(merged, mutation)
					}
					pendingMutations.clear()
				}
				nodes.clear()
				nodes.putAll(merged)
				writeSnapshotLocked(nodes)
				dirty = false
			}
		}
	}

	fun flush() {
		synchronized(lock) {
			flushScheduled.set(false)
			if (!dirty && pendingMutations.isEmpty() && Files.isRegularFile(file)) return
			flushLocked()
		}
	}

	fun flushIfDirty() {
		synchronized(lock) {
			flushScheduled.set(false)
			if (!dirty && pendingMutations.isEmpty()) return
			flushLocked()
		}
	}

	fun sync() {
		synchronized(lock) {
			flushScheduled.set(false)
			withFileLock {
				val diskNodes = readNodesFromDisk()
				if (pendingMutations.isNotEmpty() || dirty) {
					val merged = diskNodes ?: deepCopy(nodes)
					for (mutation in pendingMutations) {
						applyMutationLocked(merged, mutation)
					}
					pendingMutations.clear()
					nodes.clear()
					nodes.putAll(merged)
					writeSnapshotLocked(nodes)
					dirty = false
				} else if (diskNodes != null) {
					nodes.clear()
					nodes.putAll(diskNodes)
				}
			}
		}
	}

	fun deleteBackingFile() {
		synchronized(lock) {
			flushScheduled.set(false)
			nodes.clear()
			nodes["/"] = HashMap()
			pendingMutations.clear()
			dirty = false
			runCatching { Files.deleteIfExists(file) }
			runCatching { Files.deleteIfExists(lockFilePath()) }
		}
	}

	private fun flushLocked() {
		withFileLock {
			val base = readNodesFromDisk() ?: deepCopy(nodes)
			for (mutation in pendingMutations) {
				applyMutationLocked(base, mutation)
			}
			pendingMutations.clear()
			nodes.clear()
			nodes.putAll(base)
			writeSnapshotLocked(nodes)
			dirty = false
		}
	}

	private fun loadFromDisk() {
		synchronized(lock) {
			val loaded = readNodesFromDisk() ?: return
			nodes.clear()
			nodes.putAll(loaded)
		}
	}

	private fun readNodesFromDisk(): HashMap<String, MutableMap<String, String>>? {
		if (!Files.isRegularFile(file)) return null
		val parsed = runCatching {
			val raw = Files.readString(file, StandardCharsets.UTF_8)
			if (raw.isBlank()) return HashMap<String, MutableMap<String, String>>().apply { put("/", HashMap()) }
			Json.parseToJsonElement(raw).jsonObject
		}.onFailure { failure ->
			System.err.println("Ignoring unreadable preferences file '$file': ${failure.message}")
		}.getOrNull() ?: return null

		val rawNodes = parsed["nodes"] as? JsonObject ?: return null
		val result = HashMap<String, MutableMap<String, String>>()
		result["/"] = HashMap()
		for ((rawPath, element) in rawNodes) {
			val obj = element as? JsonObject ?: continue
			val normalized = normalizePath(rawPath)
			ensureNodePath(result, normalized)
			val map = result.getValue(normalized)
			for ((key, value) in obj) {
				val primitive = value as? JsonPrimitive ?: continue
				if (primitive.isString) {
					map[key] = primitive.content
				}
			}
		}
		return result
	}

	private fun writeSnapshotLocked(targetNodes: Map<String, Map<String, String>>) {
		val parent = file.parent ?: throw IOException("Preferences path has no parent directory: $file")
		Files.createDirectories(parent)
		val payload = serialize(targetNodes)
		val tmp = parent.resolve("${file.fileName}.${ProcessHandle.current().pid()}.${tempCounter.incrementAndGet()}.tmp")
		try {
			Files.writeString(tmp, payload, StandardCharsets.UTF_8)
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
			} catch (_: AtomicMoveNotSupportedException) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
			} catch (_: IOException) {
				// Windows may briefly block ATOMIC_MOVE when another handle scans the file; retry standard replace.
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
			}
		} catch (failure: Exception) {
			runCatching { Files.deleteIfExists(tmp) }
			throw failure
		}
	}

	private fun lockFilePath(): Path = file.resolveSibling("${file.fileName}.lock")

	private fun <T> withFileLock(block: () -> T): T {
		val lockPath = lockFilePath()
		val jvmLock = inProcessLocks.computeIfAbsent(lockPath) { ReentrantLock() }
		jvmLock.lock()
		try {
			val parent = file.parent
			if (parent != null) runCatching { Files.createDirectories(parent) }
			val channel = runCatching {
				FileChannel.open(
					lockPath,
					StandardOpenOption.CREATE,
					StandardOpenOption.WRITE,
				)
			}.getOrNull()
			if (channel == null) return block()
			return channel.use { ch ->
				val fileLock = runCatching { ch.lock() }.getOrNull()
				try {
					block()
				} finally {
					runCatching { fileLock?.release() }
				}
			}
		} finally {
			jvmLock.unlock()
		}
	}

	private fun serialize(targetNodes: Map<String, Map<String, String>>): String {
		val sortedNodes = TreeMap<String, TreeMap<String, String>>()
		for ((path, values) in targetNodes) {
			sortedNodes[path] = TreeMap(values)
		}
		val jsonObject = buildJsonObject {
			put("version", JsonPrimitive(SCHEMA_VERSION))
			put("nodes", buildJsonObject {
				for ((path, values) in sortedNodes) {
					put(path, buildJsonObject {
						for ((key, value) in values) {
							put(key, JsonPrimitive(value))
						}
					})
				}
			})
		}
		return prettyJson.encodeToString(JsonObject.serializer(), jsonObject)
	}

	private fun applyMutationLocked(target: MutableMap<String, MutableMap<String, String>>, mutation: Mutation) {
		when (mutation) {
			is Mutation.Put -> {
				ensureNodePath(target, mutation.path)
				target.getValue(mutation.path)[mutation.key] = mutation.value
			}
			is Mutation.RemoveKey -> {
				target[mutation.path]?.remove(mutation.key)
			}
			is Mutation.EnsureNode -> {
				ensureNodePath(target, mutation.path)
			}
			is Mutation.RemoveNode -> {
				if (mutation.path != "/") {
					val prefix = "${mutation.path}/"
					target.keys.removeIf { it == mutation.path || it.startsWith(prefix) }
				}
			}
		}
	}

	private fun recordMutationLocked(mutation: Mutation) {
		applyMutationLocked(nodes, mutation)
		pendingMutations.add(mutation)
		dirty = true
		if (flushScheduled.compareAndSet(false, true)) {
			scheduler.schedule({
				runCatching { flushIfDirty() }
			}, AUTO_FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
		}
	}

	private fun getValue(path: String, key: String): String? = synchronized(lock) {
		nodes[path]?.get(key)
	}

	private fun putValue(path: String, key: String, value: String) = synchronized(lock) {
		val existing = nodes[path]?.get(key)
		if (existing != value || !nodes.containsKey(path)) {
			recordMutationLocked(Mutation.Put(path, key, value))
		}
	}

	private fun removeValue(path: String, key: String) = synchronized(lock) {
		if (nodes[path]?.containsKey(key) == true) {
			recordMutationLocked(Mutation.RemoveKey(path, key))
		}
	}

	private fun keysOf(path: String): Array<String> = synchronized(lock) {
		nodes[path]?.keys?.toTypedArray() ?: emptyArray()
	}

	private fun childrenOf(path: String): Array<String> = synchronized(lock) {
		val prefix = if (path == "/") "/" else "$path/"
		val children = LinkedHashSet<String>()
		for (candidate in nodes.keys) {
			if (candidate.length <= prefix.length || !candidate.startsWith(prefix)) continue
			val rest = candidate.substring(prefix.length)
			val slash = rest.indexOf('/')
			val direct = if (slash < 0) rest else rest.substring(0, slash)
			if (direct.isNotEmpty()) children.add(direct)
		}
		children.toTypedArray()
	}

	private fun ensureChild(path: String) = synchronized(lock) {
		if (!nodes.containsKey(path)) {
			recordMutationLocked(Mutation.EnsureNode(path))
		}
	}

	private fun removeSubtree(path: String) = synchronized(lock) {
		if (path == "/") return@synchronized
		val prefix = "$path/"
		if (nodes.keys.any { it == path || it.startsWith(prefix) }) {
			recordMutationLocked(Mutation.RemoveNode(path))
		}
	}

	private inner class Node(parent: Node?, name: String) : AbstractPreferences(parent, name) {
		private val path: String = absolutePath()

		override fun putSpi(key: String, value: String) {
			putValue(path, key, value)
		}

		override fun getSpi(key: String): String? = getValue(path, key)

		override fun removeSpi(key: String) {
			removeValue(path, key)
		}

		override fun removeNodeSpi() {
			removeSubtree(path)
		}

		override fun keysSpi(): Array<String> = keysOf(path)

		override fun childrenNamesSpi(): Array<String> = childrenOf(path)

		override fun childSpi(name: String): AbstractPreferences {
			val childPath = if (path == "/") "/$name" else "$path/$name"
			ensureChild(childPath)
			return Node(this, name)
		}

		override fun syncSpi() {
			try {
				this@FilePreferencesStore.sync()
			} catch (failure: Exception) {
				throw BackingStoreException(failure)
			}
		}

		override fun flushSpi() {
			try {
				this@FilePreferencesStore.flush()
			} catch (failure: Exception) {
				throw BackingStoreException(failure)
			}
		}
	}

	companion object {
		private const val SCHEMA_VERSION = 1
		private const val AUTO_FLUSH_DELAY_MS = 200L
		private val tempCounter = AtomicLong(0L)
		private val prettyJson = Json { prettyPrint = true }
		private val inProcessLocks = ConcurrentHashMap<Path, ReentrantLock>()
		private val liveStores = CopyOnWriteArrayList<WeakReference<FilePreferencesStore>>()
		private val shutdownHookRegistered = AtomicBoolean(false)

		private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
			Thread(runnable, "psd2live-prefs-flush").apply { isDaemon = true }
		}

		private fun ensureNodePath(target: MutableMap<String, MutableMap<String, String>>, path: String) {
			if (path == "/") {
				target.putIfAbsent("/", HashMap())
				return
			}
			target.putIfAbsent("/", HashMap())
			var index = 1
			while (index <= path.length) {
				val slash = path.indexOf('/', index)
				val prefix = if (slash < 0) path else path.substring(0, slash)
				target.putIfAbsent(prefix, HashMap())
				if (slash < 0) break
				index = slash + 1
			}
		}

		private fun deepCopy(source: Map<String, Map<String, String>>): HashMap<String, MutableMap<String, String>> {
			val copy = HashMap<String, MutableMap<String, String>>(source.size + 1)
			for ((path, entries) in source) {
				copy[path] = HashMap(entries)
			}
			copy.putIfAbsent("/", HashMap())
			return copy
		}

		private fun registerForShutdown(store: FilePreferencesStore) {
			liveStores.removeIf { it.get() == null }
			liveStores.add(WeakReference(store))
			if (shutdownHookRegistered.compareAndSet(false, true)) {
				runCatching {
					Runtime.getRuntime().addShutdownHook(Thread({
						for (ref in liveStores) {
							runCatching { ref.get()?.flushIfDirty() }
						}
					}, "psd2live-prefs-shutdown-flush"))
				}
			}
		}

		internal fun normalizePath(raw: String): String {
			val trimmed = raw.trim()
			if (trimmed.isEmpty() || trimmed == "/") return "/"
			val prefixed = if (trimmed.startsWith('/')) trimmed else "/$trimmed"
			return prefixed.trimEnd('/').ifEmpty { "/" }
		}
	}
}

private class MemoryPreferencesNode(parent: MemoryPreferencesNode?, name: String) : AbstractPreferences(parent, name) {
	private val values = HashMap<String, String>()
	private val children = HashMap<String, MemoryPreferencesNode>()

	override fun putSpi(key: String, value: String) {
		values[key] = value
	}

	override fun getSpi(key: String): String? = values[key]

	override fun removeSpi(key: String) {
		values.remove(key)
	}

	override fun removeNodeSpi() {
		(parent() as? MemoryPreferencesNode)?.children?.remove(name())
	}

	override fun keysSpi(): Array<String> = values.keys.toTypedArray()

	override fun childrenNamesSpi(): Array<String> = children.keys.toTypedArray()

	override fun childSpi(name: String): AbstractPreferences =
		children.getOrPut(name) { MemoryPreferencesNode(this, name) }

	override fun syncSpi() {}

	override fun flushSpi() {}
}
