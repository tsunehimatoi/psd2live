/** Manages installed, bundled, and embedded modifier algorithm plugins, including verification and trust gating. */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.applyTo
import io.github.psd2live.core.RigBuildProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences
import java.util.zip.ZipInputStream

data class InstalledModifierPlugin(val manifest: ModifierPluginManifest, val reference: ModifierPluginReference,
    val directory: Path, val enabled: Boolean, val gitCommit: String? = null,
    val dependencyLock: List<ModifierPluginReference>? = null)

/** Project-scoped source of embedded `.p2lplugin` packages addressed by SHA-256 digest. */
interface EmbeddedPluginProvider {
    fun hasEmbeddedPlugin(sha256: String): Boolean
    fun extractEmbeddedPlugin(sha256: String, target: Path): Boolean
}

/** Result of resolving a project-scoped embedded plugin on demand, gated by [PluginTrustRegistry]. */
data class EmbeddedPluginResolution(
    val reference: ModifierPluginReference,
    val trustStatus: PluginTrustStatus,
    val materializedDirectory: Path?,
    val entry: InstalledModifierPlugin?,
) {
    val isRunnable: Boolean get() = trustStatus.allowsExecution && entry != null
}

/** Installation never executes package code. Payloads are immutable, and references pin their complete contents. */
class ModifierPluginStore(val root: Path, private val preferences: Preferences,
                                   private val bundledWorkers: Boolean = false,
                                   private val devArtifactResolver: (ModifierPluginReference) -> InstalledModifierPlugin? = PluginDevArtifactStore::resolve,
                                   val trustRegistry: PluginTrustRegistry = PluginTrustRegistry.shared,
                                   private val inProcessRuntime: InProcessPluginRuntime = InProcessPluginRuntime.shared) {
    companion object {
        val shared by lazy {
            val prefs = AppPreferences.userRoot().node("io.github.psd2live.settings/algorithm-plugins")
            ModifierPluginStore(Path.of(prefs.get("directory", Path.of(System.getProperty("user.home"), ".psd2live", "plugins").toString())), prefs,
                bundledWorkers = true)
        }
        val platform: String get() {
            val os = System.getProperty("os.name").lowercase().let { when { "win" in it -> "windows"; "mac" in it -> "macos"; else -> "linux" } }
            val arch = System.getProperty("os.arch").lowercase().let { when (it) { "amd64", "x86_64" -> "x86_64"; "arm64", "aarch64" -> "aarch64"; else -> it } }
            return "$os-$arch"
        }
        fun hash(bytes: ByteArray): String = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun hash(path: Path): String = io.github.psd2live.core.RigBuildProfile.stage("plugin payload verification") {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var bytes = 0L
            Files.newInputStream(path).use { input ->
                while (true) {
                    checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count
                    require(bytes <= MAX_BYTES) { "Plugin payload exceeds size limit" }
                    digest.update(buffer, 0, count)
                }
            }
            java.util.HexFormat.of().formatHex(digest.digest())
        }
        private val token = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
        private val digest = Regex("[a-f0-9]{64}")
        private val codec = Json { encodeDefaults = true }
        private const val MAX_BYTES = 512L * 1024 * 1024
        private const val CATALOG_CACHE_FILE = ".catalog-cache.json"
        private const val CATALOG_CACHE_VERSION = 1
        private const val RACY_STAT_WINDOW_MILLIS = 2_000L
        private fun checkCancelled() { if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("Plugin operation cancelled") }
        val ALLOWED_PYTHON_FLAGS: Set<String> = setOf("-u", "-B", "-E", "-I", "-s", "-S", "-O")
        fun resolvePlatformCommand(manifest: ModifierPluginManifest, targetPlatform: String = platform): List<String>? =
            manifest.commands[targetPlatform] ?: manifest.commands["jvm"] ?: manifest.commands["python"]
        fun validateCommandEntrypoint(command: List<String>, files: Map<String, String>) {
            when (command.first()) {
                "\$JAVA" -> require(command.size == 3 && command[1] == "-jar" && command[2] in files) {
                    "JVM plugins must specify \$JAVA -jar payload.jar"
                }
                "\$PYTHON" -> {
                    val scriptIndex = (1 until command.size).firstOrNull { command[it] !in ALLOWED_PYTHON_FLAGS }
                    require(scriptIndex != null && command[scriptIndex] in files) {
                        "Python plugins must specify \$PYTHON [flags] <packaged-script>"
                    }
                }
                else -> require(command.first() in files) { "Plugin executable must be packaged" }
            }
        }
        fun inside(root: Path, relative: String): Path {
            require(relative.isNotBlank() && !relative.contains('\\') && !relative.contains(':')) { "Invalid plugin path: $relative" }
            val path = root.resolve(relative).normalize()
            require(!Path.of(relative).isAbsolute && path.startsWith(root) && path != root) { "Plugin path escapes package" }
            return path
        }
        fun deleteTree(path: Path) {
            if (!Files.exists(path, NOFOLLOW_LINKS)) return
            val isWindows = platform.startsWith("windows")
            val retryDelaysMs = longArrayOf(20L, 40L, 60L, 100L, 150L, 200L, 250L, 300L)
            Files.walk(path).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach { entry ->
                var attempt = 0
                while (true) {
                    try {
                        Files.deleteIfExists(entry)
                        break
                    } catch (failure: java.nio.file.FileSystemException) {
                        // Git marks object files read-only on Windows. Never follow links while clearing that attribute.
                        val attributes = if (Files.isSymbolicLink(entry)) null else
                            Files.getFileAttributeView(entry, java.nio.file.attribute.DosFileAttributeView::class.java, NOFOLLOW_LINKS)
                        if (attributes?.readAttributes()?.isReadOnly == true) {
                            attributes.setReadOnly(false)
                            try { Files.deleteIfExists(entry); break } catch (_: java.nio.file.FileSystemException) {}
                        }
                        // On Windows, a freshly terminated worker binary or JAR can remain briefly locked by the OS or AV scanner.
                        if (!isWindows || attempt >= retryDelaysMs.size) throw failure
                        try { Thread.sleep(retryDelaysMs[attempt++]) }
                        catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
                    }
                }
            } }
        }
        fun inspectPackageDirectory(directory: Path, commit: String? = null,
                                             enabledForDigest: (String) -> Boolean = { true }): InstalledModifierPlugin {
            require(Files.size(directory.resolve("plugin.json")) <= 1024 * 1024) { "Plugin manifest is too large" }
            val bytes = Files.readAllBytes(directory.resolve("plugin.json"))
            require(bytes.size <= 1024 * 1024) { "Plugin manifest is too large" }
            val manifest = codec.decodeFromString(ModifierPluginManifest.serializer(), bytes.decodeToString())
            require(manifest.id != "builtin") { "The aggregate bundled identity is reserved" }
            require(manifest.protocol in 1..2 && token.matches(manifest.id) && manifest.version.length <= 128) { "Unsupported plugin manifest" }
            ModifierPluginVersion.parse(manifest.version, legacy = true)
            for (relation in manifest.dependencies + manifest.conflicts) {
                require(token.matches(relation.id) && relation.id != manifest.id) { "Invalid plugin relationship: ${relation.id}" }
                relation.version.validate()
            }
            require(manifest.dependencies.map { it.id }.distinct().size == manifest.dependencies.size) { "Duplicate package dependency" }
            require(manifest.name.isNotBlank() && manifest.algorithms.size in 1..128) { "A plugin must describe its algorithms" }
            require(manifest.algorithms.map { it.type to it.version }.distinct().size == manifest.algorithms.size) { "Duplicate plugin algorithm" }
            val entryKeys = manifest.algorithms.flatMap { algorithm ->
                (algorithm.aliases + algorithm.type).map { it to algorithm.version }
            }
            require(entryKeys.distinct().size == entryKeys.size) { "Duplicate plugin algorithm alias" }
            manifest.algorithms.forEach {
                require(it.contextVersion in 1..2) { "Unsupported algorithm context version" }
                require(it.provides.size <= 128 && it.provides.all { name -> name.isNotBlank() && name.length <= 256 && name.none(Char::isISOControl) }) { "Invalid provided capabilities" }
                it.authorContext?.let { ctx -> require(ctx.isNotBlank() && ctx.length <= 256 && ctx.none(Char::isISOControl)) { "Invalid authorContext contract" } }
                require(it.aliases.all { alias -> manifest.id == "builtin." + java.util.HexFormat.of().formatHex(alias.encodeToByteArray()) + ".v${it.version}" }) { "Only a matching bundled package may declare a legacy type" }
                require(!manifest.id.startsWith("builtin.") || it.aliases.size == 1) { "Bundled archives require a stable algorithm alias" }
                require(it.type.startsWith("${manifest.id}/") && it.version > 0 && it.name.isNotBlank()) { "Algorithm type must belong to its plugin namespace" }
                require(it.targets.isNotEmpty() && it.targets.all { kind -> kind in setOf("mesh", "deformer", "part", "layer") }) { "Invalid algorithm targets" }
                require((it.reads + it.writes + it.composableKinds).all { kind -> kind in ModifierPluginOutput.components }) { "Unknown plugin model component" }
                require("*" !in it.creates && "*" !in it.modifies) { "Wildcard '*' is forbidden in creates/modifies declarations" }
                require((it.creates + it.modifies).all { token ->
                    token.isNotBlank() && token.length <= 128 && token.none(Char::isISOControl)
                }) { "Invalid plugin creates/modifies declaration" }
                require(it.derivedOutputs.size <= 128 && it.derivedOutputs.distinct().size == it.derivedOutputs.size &&
                    it.derivedOutputs.all { rule -> rule.kind in setOf("mesh", "deformer", "part", "parameter", "physics", "motion", "glue", "bone", "surfaceSlice") &&
                        (rule.kind in it.writes || "*" in it.writes) }) { "Invalid derived output rules" }
                ModifierPluginSchema.check(it.configSchema)
                ModifierPluginSchema.validate(it.defaults, it.configSchema)
                require(it.parameters.map { p -> p.id }.distinct().size == it.parameters.size && it.parameters.all { p ->
                    p.id.isNotBlank() && p.name.isNotBlank() && p.min.isFinite() && p.max.isFinite() && p.default.isFinite() && p.min < p.max && p.default in p.min..p.max
                }) { "Invalid plugin parameter definitions" }
            }
            val isInProcess = InProcessPluginRuntime.isInProcess(manifest)
            val isWasm = WasmPluginRuntime.isWasm(manifest)
            val isExternalService = ExternalServicePluginRuntime.isExternalService(manifest)
            require(manifest.runtimeMode == null || manifest.runtimeMode in ModifierPluginRuntimeModes.supported) {
                "Unsupported plugin runtimeMode: ${manifest.runtimeMode}"
            }
            require(manifest.embedPolicy in PluginEmbedPolicy.supported) {
                "Unsupported plugin embedPolicy: ${manifest.embedPolicy}"
            }
            require(manifest.libs.size <= 256 && manifest.libs.distinct().size == manifest.libs.size) {
                "Invalid or duplicate plugin libs declaration"
            }
            manifest.libs.forEach { lib ->
                inside(directory, lib)
                require(lib.endsWith(".jar", ignoreCase = true)) {
                    "Plugin lib must be a JAR file: $lib"
                }
                require(lib in manifest.files) {
                    "Plugin lib must be listed in manifest files: $lib"
                }
            }
            require(manifest.externalArtifacts.size <= 128 &&
                manifest.externalArtifacts.map { it.artifactId }.distinct().size == manifest.externalArtifacts.size) {
                "Invalid or duplicate externalArtifacts declaration"
            }
            val command = resolvePlatformCommand(manifest)
            when {
                isInProcess -> {
                    val entryClass = manifest.entrypointClass
                    require(!entryClass.isNullOrBlank() && entryClass.length <= 256 && entryClass.none(Char::isISOControl)) {
                        "In-process plugin requires a valid entrypointClass"
                    }
                    require(manifest.files.keys.any { it.endsWith(".jar", ignoreCase = true) }) {
                        "In-process plugin must package at least one JAR file"
                    }
                    if (command != null) {
                        require(command.isNotEmpty() && command.size <= 64) { "Invalid plugin command" }
                    }
                }
                isWasm -> {
                    manifest.wasmModule?.let { rel ->
                        inside(directory, rel)
                        require(rel.endsWith(".wasm", ignoreCase = true)) {
                            "WASM plugin wasmModule must be a .wasm file: $rel"
                        }
                        require(rel in manifest.files) {
                            "WASM plugin wasmModule must be listed in manifest files: $rel"
                        }
                    }
                    WasmPluginRuntime.resolveWasmRelativePath(manifest)
                    if (command != null) {
                        require(command.isNotEmpty() && command.size <= 64) { "Invalid plugin command" }
                    }
                }
                isExternalService -> {
                    requireNotNull(command) { "External service plugin has no runtime command for $platform" }
                    require(command.isNotEmpty() && command.size <= 64) { "Invalid plugin command" }
                }
                else -> {
                    requireNotNull(command) { "Plugin has no runtime for $platform" }
                    require(command.isNotEmpty() && command.size <= 64) { "Invalid plugin command" }
                }
            }
            require(manifest.files.size in 1..10000) { "Plugin payload is empty or too large" }
            var size = 0L
            val hashes = StringBuilder(hash(bytes))
            manifest.files.toSortedMap().forEach { (name, expected) ->
                checkCancelled()
                val path = inside(directory, name)
                require(digest.matches(expected) && Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)) { "Missing plugin payload: $name" }
                size += Files.size(path); require(size <= MAX_BYTES) { "Plugin payload exceeds size limit" }
                require(hash(path) == expected) { "Plugin checksum mismatch: $name" }
                hashes.append('\n').append(name).append(':').append(expected)
            }
            Files.walk(directory).use { paths -> paths.forEach { path ->
                require(!Files.isSymbolicLink(path)) { "Plugin symlinks are not supported" }
                val relative = directory.relativize(path).toString().replace('\\', '/')
                if (Files.isRegularFile(path)) require(relative in manifest.files || relative in setOf("plugin.json", ".origin", ".dependencies")) { "Unlisted plugin payload: $relative" }
            } }
            if (command != null) {
                validateCommandEntrypoint(command, manifest.files)
            }
            val identity = ModifierPluginReference(manifest.id, manifest.version, hash(hashes.toString().encodeToByteArray()))
            return InstalledModifierPlugin(manifest, identity, directory, enabledForDigest(identity.digest), commit)
        }
    }

    private val lock = Any()
    private val archiveLock = Any()
    @Volatile private var builtinEnabled = preferences.getBoolean("builtins", true)
    @Volatile private var builtinOverrides = preferences.keys().filter { it.startsWith("builtin.") }
        .associateWith { preferences.getBoolean(it, builtinEnabled) }
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val loadProblems = ArrayList<String>()
    private var installed: List<InstalledModifierPlugin> = load()
    private val embeddedProviders = LinkedHashMap<String, EmbeddedPluginProvider>()
    private val materializedEmbedded = LinkedHashMap<String, InstalledModifierPlugin>()
    private data class CatalogSnapshot(val revision: Long, val packages: List<InstalledModifierPlugin>,
                                       val resolutions: MutableMap<ModifierPluginReference, ModifierPluginResolution> = LinkedHashMap())
    private var catalogSnapshot: CatalogSnapshot? = null
    private val shippedWorkers by lazy {
        if (bundledWorkers) BundledAlgorithmArtifacts.artifacts.map { artifact ->
            InstalledModifierPlugin(artifact.manifest, artifact.reference, root.resolve(artifact.reference.digest), enabled = true)
        } else emptyList()
    }

    fun snapshot(): List<InstalledModifierPlugin> = synchronized(lock) { installed.toList() }
    fun runnablePackages(): List<InstalledModifierPlugin> = synchronized(lock) {
        (shippedWorkers + installed).distinctBy { it.reference }
    }
    fun findRunnable(reference: ModifierPluginReference): InstalledModifierPlugin? =
        runnablePackages().firstOrNull { it.reference == reference }
            ?: devArtifactResolver(reference)
            ?: resolveEmbeddedPlugin(reference)?.takeIf { it.isRunnable }?.entry

    fun registerProjectEmbeddedProvider(
        projectId: String,
        provider: EmbeddedPluginProvider,
        notify: Boolean = true,
    ) = synchronized(lock) {
        require(projectId.isNotBlank()) { "Project ID must not be blank" }
        embeddedProviders[projectId] = provider
        catalogSnapshot = null
        if (notify) changes.value++
    }

    fun unregisterProjectEmbeddedProvider(
        projectId: String,
        notify: Boolean = true,
    ) = synchronized(lock) {
        if (embeddedProviders.remove(projectId) != null) {
            catalogSnapshot = null
            if (notify) changes.value++
        }
    }

    /**
     * Resolves a project-scoped embedded plugin by `reference.digest` (SHA-256) on demand.
     *
     * Extraction and manifest verification NEVER execute plugin code. If [trustRegistry] evaluates
     * the plugin as [PluginTrustStatus.UNTRUSTED], the returned [EmbeddedPluginResolution] surfaces
     * it as materialized-only (`entry = null`, `isRunnable = false`) until the user trusts its SHA-256.
     */
    fun resolveEmbeddedPlugin(
        reference: ModifierPluginReference,
        provider: EmbeddedPluginProvider? = null,
    ): EmbeddedPluginResolution? {
        val sha256 = reference.digest.lowercase()
        if (!digest.matches(sha256)) return null
        val checked = synchronized(lock) {
            materializedEmbedded[sha256]?.takeIf {
                it.reference.id == reference.id &&
                    it.reference.version == reference.version &&
                    Files.isDirectory(it.directory)
            }
        } ?: materializeEmbeddedPlugin(reference, sha256, provider) ?: return null

        val trustStatus = trustRegistry.evaluateTrust(
            pluginId = checked.reference.id,
            version = checked.reference.version,
            sha256 = checked.reference.digest,
            isDevLocal = false,
        )
        return if (trustStatus.allowsExecution) {
            EmbeddedPluginResolution(
                reference = checked.reference,
                trustStatus = trustStatus,
                materializedDirectory = checked.directory,
                entry = checked,
            )
        } else {
            EmbeddedPluginResolution(
                reference = checked.reference,
                trustStatus = PluginTrustStatus.UNTRUSTED,
                materializedDirectory = checked.directory,
                entry = null,
            )
        }
    }

    fun trustEmbeddedPlugin(
        sha256: String,
        pluginId: String? = null,
        version: String? = null,
    ): UserTrustedPluginRecord {
        val record = trustRegistry.trustBySha256(sha256, pluginId, version)
        synchronized(lock) {
            catalogSnapshot = null
            changes.value++
        }
        return record
    }

    fun revokeEmbeddedPluginTrust(sha256: String): Boolean {
        val normalized = sha256.lowercase()
        val revoked = trustRegistry.revokeTrust(normalized)
        val affectedRef = synchronized(lock) {
            catalogSnapshot = null
            changes.value++
            materializedEmbedded[normalized]?.reference
        }
        if (affectedRef != null) {
            inProcessRuntime.evict(affectedRef)
            ModifierPluginWorkers.stop(affectedRef)
        }
        inProcessRuntime.releaseCaches()
        return revoked
    }

    private fun materializeEmbeddedPlugin(
        reference: ModifierPluginReference,
        sha256: String,
        explicitProvider: EmbeddedPluginProvider?,
    ): InstalledModifierPlugin? {
        val embeddedRoot = root.resolve(".embedded")
        val targetDir = embeddedRoot.resolve(sha256)
        if (Files.isDirectory(targetDir) && Files.isRegularFile(targetDir.resolve("plugin.json"))) {
            val existing = runCatching { inspectDirectory(targetDir, null) }.getOrNull()
            if (existing != null &&
                existing.reference.digest == sha256 &&
                existing.reference.id == reference.id &&
                existing.reference.version == reference.version
            ) {
                val matched = existing.copy(
                    reference = existing.reference.copy(dependencyDigests = reference.dependencyDigests),
                )
                synchronized(lock) { materializedEmbedded[sha256] = matched }
                return matched
            }
        }
        val activeProvider = explicitProvider ?: synchronized(lock) {
            embeddedProviders.values.firstOrNull { it.hasEmbeddedPlugin(sha256) }
        } ?: return null
        if (!activeProvider.hasEmbeddedPlugin(sha256)) return null

        Files.createDirectories(embeddedRoot)
        val staging = Files.createTempDirectory(embeddedRoot, ".materialize-")
        try {
            val archiveFile = staging.resolve("package.p2lplugin")
            if (!activeProvider.extractEmbeddedPlugin(sha256, archiveFile)) return null
            val packageDir = Files.createDirectory(staging.resolve("package"))
            unzip(archiveFile, packageDir)
            val packageLock = ModifierPluginZip.readLock(archiveFile)
            val inspected = inspectDirectory(packageDir, null)
            val checked = packageLock?.applyTo(inspected) ?: inspected
            require(checked.reference.digest == sha256) {
                "Embedded plugin digest mismatch: expected $sha256, got ${checked.reference.digest}"
            }
            require(checked.reference.id == reference.id && checked.reference.version == reference.version) {
                "Embedded plugin identity mismatch: expected ${reference.id}@${reference.version}"
            }
            if (reference.dependencyDigests.isNotEmpty() && checked.reference.dependencyDigests.isNotEmpty()) {
                require(checked.reference.dependencyDigests == reference.dependencyDigests) {
                    "Embedded plugin dependency digests mismatch for ${reference.id}@${reference.version}"
                }
            }
            synchronized(lock) {
                if (!Files.isDirectory(targetDir)) {
                    movePackage(packageDir, targetDir)
                }
                val materialized = checked.copy(
                    directory = targetDir,
                    reference = if (checked.reference.dependencyDigests.isNotEmpty()) checked.reference
                    else checked.reference.copy(dependencyDigests = reference.dependencyDigests),
                )
                materializedEmbedded[sha256] = materialized
                return materialized
            }
        } finally {
            runQuietly { deleteTree(staging) }
        }
    }

    /** Historical contents remain runnable only by exact reference, never as a new instance's default. */
    fun defaultPackages(): List<InstalledModifierPlugin> = runnablePackages().filter { entry ->
        !entry.reference.id.startsWith("builtin.") || entry.reference == BuiltinModifierPlugins.entry(entry.reference.id)?.reference
    }

    fun retainBundledReferences(references: Collection<ModifierPluginReference>) {
        val artifacts = unretainedBundles(references)
        if (artifacts.isEmpty()) return
        synchronized(archiveLock) { BundledAlgorithmArtifacts.retain(this, artifacts) }
    }

    /** Archive immutable payloads while the candidate evaluates, and join before returning its result. */
    fun <T> withArchivedBundles(references: Collection<ModifierPluginReference>, evaluate: () -> T): T {
        val artifacts = unretainedBundles(references)
        if (artifacts.isEmpty()) return evaluate()
        val archive = FutureTask {
            synchronized(archiveLock) {
                checkCancelled()
                BundledAlgorithmArtifacts.retain(this, artifacts)
            }
        }
        Thread.ofVirtual().name("psd2live-plugin-archive").start(archive)
        try {
            val result = evaluate()
            RigBuildProfile.stage("plugin load: wait for bundled archive") {
                try { archive.get() }
                catch (failure: ExecutionException) { throw failure.cause ?: failure }
            }
            return result
        } finally {
            archive.cancel(true)
        }
    }

    private fun unretainedBundles(references: Collection<ModifierPluginReference>): List<BundledAlgorithmArtifacts.Artifact> {
        if (!bundledWorkers || references.isEmpty()) return emptyList()
        val requested = references.toSet()
        val retained = synchronized(lock) { installed.mapTo(HashSet()) { it.reference } }
        return BundledAlgorithmArtifacts.artifacts.filter { it.reference in requested && it.reference !in retained }
    }
    private fun catalog(): CatalogSnapshot {
        catalogSnapshot?.takeIf { it.revision == changes.value }?.let { return it }
        val packages = (BuiltinModifierPlugins.packages(this) + installed.map { entry ->
            if (entry.reference.id.startsWith("builtin.")) entry.copy(enabled = entry.enabled && builtinEnabled(entry.reference.id)) else entry
        }).distinctBy { it.reference }
        return CatalogSnapshot(changes.value, packages).also { catalogSnapshot = it }
    }
    fun packages(): List<InstalledModifierPlugin> = synchronized(lock) { catalog().packages }
    fun resolution(reference: ModifierPluginReference, overlayPackages: List<InstalledModifierPlugin> = emptyList()): ModifierPluginResolution = synchronized(lock) {
        val snapshot = catalog()
        if (overlayPackages.isEmpty()) {
            snapshot.resolutions[reference]?.let {
                io.github.psd2live.core.RigBuildProfile.count("plugin dependency cache hits")
                return@synchronized it
            }
        }
        val devEntry = if (snapshot.packages.any { it.reference == reference }) null else devArtifactResolver(reference)
        val embeddedEntry = if (snapshot.packages.any { it.reference == reference } || devEntry != null) {
            null
        } else {
            resolveEmbeddedPlugin(reference)?.takeIf { it.isRunnable }?.entry
        }
        val candidates = if (overlayPackages.isEmpty() && devEntry == null && embeddedEntry == null) {
            snapshot.packages
        } else {
            (snapshot.packages + overlayPackages + listOfNotNull(devEntry, embeddedEntry)).distinctBy { it.reference }
        }
        val result = ModifierPluginDependencies.resolve(reference, candidates)
        if (overlayPackages.isEmpty() && devEntry == null && embeddedEntry == null) {
            // Queries may include missing historical references; bound these as well as installed packages.
            if (snapshot.resolutions.size >= 256) snapshot.resolutions.remove(snapshot.resolutions.keys.first())
            snapshot.resolutions[reference] = result
        }
        io.github.psd2live.core.RigBuildProfile.count("plugin dependency resolutions")
        result
    }
    fun problems(): List<String> = synchronized(lock) { loadProblems.toList() }
    fun <T> withRevision(expected: Long, action: () -> T): T = synchronized(lock) {
        require(changes.value == expected) { "Algorithm plugins changed while preparing the model; retry the operation" }
        action()
    }
    fun verify(reference: ModifierPluginReference) = synchronized(lock) {
        val entry = installed.singleOrNull { it.reference == reference && it.enabled }
            ?: devArtifactResolver(reference)
            ?: resolveEmbeddedPlugin(reference)?.takeIf { it.isRunnable }?.entry
            ?: throw NoSuchElementException("Plugin reference is not installed, enabled, or trusted: ${reference.id}@${reference.version}")
        val inspected = inspectDirectory(entry.directory, entry.gitCommit).reference
        if (reference.dependencyDigests.isNotEmpty() && inspected.dependencyDigests.isNotEmpty()) {
            require(inspected.dependencyDigests == reference.dependencyDigests) { "Plugin dependency digests changed after installation" }
        }
        require(inspected.copy(dependencyDigests = reference.dependencyDigests) == reference) { "Plugin contents changed after installation" }
        entry
    }
    fun workerPackage(reference: ModifierPluginReference): InstalledModifierPlugin {
        retainBundledReferences(listOf(reference))
        return verify(reference)
    }
    fun builtinsEnabled() = builtinEnabled
    fun builtinEnabled(id: String): Boolean = builtinOverrides[id] ?: builtinEnabled
    fun setBuiltinEnabled(reference: ModifierPluginReference, enabled: Boolean) = synchronized(lock) {
        require(BuiltinModifierPlugins.entry(reference.id)?.reference == reference) { "Bundled plugin version is unavailable" }
        if (enabled) {
            val resolution = ModifierPluginDependencies.resolve(reference, packages().map { if (it.reference == reference) it.copy(enabled = true) else it })
            require(resolution.available) { resolution.issues.joinToString("; ") }
        } else {
            stopAffected(reference)
            installed.filter { it.reference.id == reference.id && it.reference != reference }.forEach { stopAffected(it.reference) }
        }
        val before = preferences.get(reference.id, null)
        try { preferences.putBoolean(reference.id, enabled); preferences.flush() }
        catch (failure: Exception) {
            if (before == null) preferences.remove(reference.id) else preferences.put(reference.id, before)
            throw failure
        }
        builtinOverrides = builtinOverrides + (reference.id to enabled)
        changes.value++
    }
    fun setBuiltinsEnabled(enabled: Boolean) = synchronized(lock) {
        if (enabled) {
            val candidates = packages().map { if (it.reference.id.startsWith("builtin.")) it.copy(enabled = true) else it }
            BuiltinModifierPlugins.entries.forEach { entry ->
                val resolution = ModifierPluginDependencies.resolve(entry.reference, candidates)
                require(resolution.available) { resolution.issues.joinToString("; ") }
            }
        } else installed.filter { entry -> entry.reference.id.startsWith("builtin.") || resolution(entry.reference).dependencies.any { it.id.startsWith("builtin.") } }
            .forEach { ModifierPluginWorkers.stop(it.reference) }
        val previous = BuiltinModifierPlugins.entries.associate { it.reference.id to preferences.get(it.reference.id, null) }
        try {
            previous.keys.forEach { preferences.remove(it) }
            preferences.putBoolean("builtins", enabled); preferences.flush()
        } catch (failure: Exception) {
            previous.forEach { (id, value) -> if (value == null) preferences.remove(id) else preferences.put(id, value) }
            preferences.putBoolean("builtins", builtinEnabled); throw failure
        }
        builtinEnabled = enabled
        builtinOverrides = emptyMap()
        changes.value++
    }

    fun inspect(source: String, ref: String? = null): InstalledModifierPlugin = stage(source, ref) { checked ->
        checked.also { checkDependencies(runnablePackages() + it) }
    }

    fun install(source: String, ref: String? = null): InstalledModifierPlugin = stage(source, ref) { checked ->
        synchronized(archiveLock) { publish(checked) }
    }

    /** The bundled copier already wrote into an isolated directory on the store's volume. */
    fun installBundled(directory: Path, expected: ModifierPluginReference): InstalledModifierPlugin {
        require(directory.parent == root && directory.fileName.toString().startsWith(".bundled-"))
        require(listOf(".dependencies", ".origin").none { Files.exists(directory.resolve(it), NOFOLLOW_LINKS) }) {
            "Bundled plugin archives must not contain installation metadata"
        }
        val checked = inspectDirectory(directory, null)
        require(checked.reference == expected) { "Bundled algorithm checksum mismatch: ${expected.id}" }
        return publish(checked, archiveOnly = bundledWorkers)
    }

    private fun publish(checked: InstalledModifierPlugin, archiveOnly: Boolean = false): InstalledModifierPlugin = synchronized(lock) {
        checkCancelled()
        checkDependencies(runnablePackages() + checked)
        installed.firstOrNull { it.reference.digest == checked.reference.digest }?.let {
            require(checked.dependencyLock == null || it.reference == checked.reference) {
                "This plugin payload is already installed with a different dependency lock"
            }
            return@synchronized it
        }
        // Bundled rebuilds retain every immutable digest. Only explicit uninstall may remove history.
        if (!archiveOnly && !checked.reference.id.startsWith("builtin.")) {
            require(installed.none { it.reference.id == checked.reference.id && it.reference.version == checked.reference.version }) {
                "This plugin version is already installed with different contents; use a new package version"
            }
        }
        require(installed.none { it.reference.id != checked.reference.id && it.manifest.algorithms.any { old -> checked.manifest.algorithms.any { it.type == old.type } } }) {
            "Another plugin owns this algorithm type"
        }
        // A shipped package can be archived for a disabled historical instance even while activation would conflict.
        val dependencies = if (archiveOnly && checked.manifest.dependencies.isEmpty()) emptyList() else {
            val resolution = ModifierPluginDependencies.resolve(checked.reference,
                packages().filterNot { it.reference == checked.reference } + checked)
            require(resolution.available) { resolution.issues.joinToString("; ") }
            require(checked.dependencyLock == null || resolution.dependencies.toSet() == checked.dependencyLock.toSet()) {
                "Installed dependencies do not match the plugin archive lock"
            }
            if (!archiveOnly) retainBundledReferences(resolution.dependencies)
            resolution.dependencies
        }
        Files.writeString(checked.directory.resolve(".dependencies"), codec.encodeToString(kotlinx.serialization.builtins.ListSerializer(ModifierPluginReference.serializer()), dependencies))
        val destination = root.resolve(checked.reference.digest)
        if (Files.exists(destination)) {
            // A damaged installation is not active. Retain it outside the catalog until cleanup succeeds.
            val damaged = root.resolve(".damaged-${checked.reference.digest}-${System.nanoTime()}")
            movePackage(destination, damaged)
            runBestEffort("ModifierPluginStore.deleteDamagedPackage") { deleteTree(damaged) }
        }
        movePackage(checked.directory, destination)
        val result = checked.copy(directory = destination, dependencyLock = dependencies, reference = checked.reference.copy(
            dependencyDigests = dependencies.associate { "${it.id}@${it.version}" to it.digest }))
        installed = installed + result
        catalogSnapshot = null
        loadProblems.removeAll { it.startsWith(checked.reference.digest + ":") }
        // The same exact reference was already in the catalog. Archiving its bytes cannot invalidate a candidate.
        if (!archiveOnly) {
            inProcessRuntime.evict(result.reference)
            inProcessRuntime.releaseCaches()
            changes.value++
        }
        result
    }

    fun setEnabled(reference: ModifierPluginReference, enabled: Boolean) = synchronized(lock) {
        val entry = installed.single { it.reference == reference }
        if (enabled) {
            val resolution = ModifierPluginDependencies.resolve(reference, packages().map { if (it.reference == reference) it.copy(enabled = true) else it })
            require(resolution.available) { resolution.issues.joinToString("; ") }
        }
        preferences.putBoolean(reference.digest, enabled); preferences.flush()
        stopAffected(reference)
        installed = installed.map { if (it == entry) it.copy(enabled = enabled) else it }
        catalogSnapshot = null
        changes.value++
    }

    fun uninstall(reference: ModifierPluginReference) = synchronized(lock) {
        val entry = installed.single { it.reference == reference }
        stopAffected(reference)
        val trash = root.resolve(".removed-${reference.digest}-${System.nanoTime()}")
        movePackage(entry.directory, trash)
        installed = installed - entry
        preferences.remove(reference.digest)
        catalogSnapshot = null
        changes.value++
        runCatching { deleteTree(trash) }
    }

    /**
     * Reloads installed plugin metadata from disk, evicts affected in-process classloaders and
     * caches, and bumps [revision].
     */
    fun reload(pluginId: String? = null) {
        val toStop = synchronized(lock) {
            val affected = if (pluginId == null) installed else installed.filter { it.reference.id == pluginId }
            loadProblems.clear()
            installed = load()
            catalogSnapshot = null
            changes.value++
            affected.map { it.reference }
        }
        if (pluginId != null) {
            inProcessRuntime.evictByPluginId(pluginId)
        } else {
            toStop.forEach { inProcessRuntime.evict(it) }
        }
        toStop.forEach { ModifierPluginWorkers.stop(it) }
        inProcessRuntime.releaseCaches()
    }

    /**
     * Explicit hot-reload hook for Dev Mode plugins: evicts affected classloaders and worker
     * caches and bumps [revision] so downstream consumers pick up the refreshed code.
     */
    fun notifyDevReload(pluginId: String, reference: ModifierPluginReference? = null) {
        if (reference != null) {
            inProcessRuntime.evict(reference)
            ModifierPluginWorkers.stop(reference)
        }
        inProcessRuntime.evictByPluginId(pluginId)
        inProcessRuntime.releaseCaches()
        synchronized(lock) {
            catalogSnapshot = null
            changes.value++
        }
    }

    /** Windows scanners can briefly retain a package directory handle. Publish catalog changes only after rename. */
    private fun movePackage(source: Path, destination: Path) {
        for (attempt in 0..6) {
            checkCancelled()
            try { Files.move(source, destination, ATOMIC_MOVE); return }
            catch (failure: java.nio.file.FileSystemException) {
                if (!platform.startsWith("windows-") || attempt == 6) throw failure
                Thread.sleep(10L shl attempt)
            }
        }
    }

    private fun stopAffected(reference: ModifierPluginReference) {
        val affected = installed.filter {
            it.reference == reference || reference in it.dependencyLock.orEmpty() ||
                reference in ModifierPluginDependencies.resolve(it.reference, packages()).dependencies
        }
        affected.forEach {
            inProcessRuntime.evict(it.reference)
            ModifierPluginWorkers.stop(it.reference)
        }
        inProcessRuntime.releaseCaches()
    }

    fun requireAvailable(reference: ModifierPluginReference) = synchronized(lock) {
        val result = resolution(reference)
        require(result.available) { result.issues.joinToString("; ") }
    }

    private fun checkDependencies(packages: List<InstalledModifierPlugin>) {
        val dependencies = packages.flatMap { it.manifest.algorithms }.flatMap { algorithm ->
            (algorithm.aliases + algorithm.type).map { it to algorithm.requires }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, versions) -> versions.flatten().toSet() }
        val visited = HashSet<String>()
        val visiting = HashSet<String>()
        fun visit(type: String) {
            if (type in visited || type !in dependencies) return
            require(visiting.add(type)) { "Plugin dependency cycle: $type" }
            dependencies.getValue(type).forEach(::visit)
            visiting.remove(type); visited += type
        }
        dependencies.keys.forEach(::visit)
    }

    private data class CachedFileStat(val size: Long, val mtimeMillis: Long)
    private data class CatalogStatCache(val writtenAtMillis: Long, val entries: Map<String, Map<String, CachedFileStat>>)
    private data class LoadedPlugin(
        val path: Path,
        val result: Result<InstalledModifierPlugin>,
        val stats: Map<String, CachedFileStat>?,
        val fromCache: Boolean,
    )

    private fun readStatCache(): CatalogStatCache? {
        val file = root.resolve(CATALOG_CACHE_FILE)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        return runCatching {
            val obj = codec.parseToJsonElement(Files.readString(file)).jsonObject
            if (obj["version"]?.jsonPrimitive?.intOrNull != CATALOG_CACHE_VERSION) return null
            if (obj["platform"]?.jsonPrimitive?.contentOrNull != platform) return null
            val writtenAt = obj["writtenAtMillis"]?.jsonPrimitive?.longOrNull ?: return null
            val entriesObj = obj["entries"]?.jsonObject ?: return null
            val entries = HashMap<String, Map<String, CachedFileStat>>(entriesObj.size)
            for ((digestKey, filesEl) in entriesObj) {
                val filesObj = filesEl.jsonObject
                val files = HashMap<String, CachedFileStat>(filesObj.size)
                for ((rel, statEl) in filesObj) {
                    val arr = statEl.jsonArray
                    if (arr.size != 2) return null
                    files[rel] = CachedFileStat(arr[0].jsonPrimitive.long, arr[1].jsonPrimitive.long)
                }
                entries[digestKey] = files
            }
            CatalogStatCache(writtenAt, entries)
        }.getOrNull()
    }

    private fun writeStatCache(entries: Map<String, Map<String, CachedFileStat>>) {
        runBestEffort("ModifierPluginStore.writeStatCache") {
            if (!Files.isDirectory(root)) return
            val now = System.currentTimeMillis()
            val payload = buildJsonObject {
                put("version", CATALOG_CACHE_VERSION)
                put("platform", platform)
                put("writtenAtMillis", now)
                put("entries", buildJsonObject {
                    for ((digestKey, files) in entries.toSortedMap()) {
                        put(digestKey, buildJsonObject {
                            for ((rel, stat) in files.toSortedMap()) {
                                put(rel, JsonArray(listOf(JsonPrimitive(stat.size), JsonPrimitive(stat.mtimeMillis))))
                            }
                        })
                    }
                })
            }.toString()
            val temp = Files.createTempFile(root, ".catalog-cache-", ".tmp")
            try {
                Files.writeString(temp, payload)
                try { Files.move(temp, root.resolve(CATALOG_CACHE_FILE), ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temp, root.resolve(CATALOG_CACHE_FILE), REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    private fun collectDirectoryStats(directory: Path): Map<String, CachedFileStat>? {
        val stats = HashMap<String, CachedFileStat>()
        var valid = true
        Files.walk(directory).use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (attrs.isSymbolicLink) { valid = false; break }
                if (attrs.isRegularFile) {
                    val relative = directory.relativize(path).toString().replace('\\', '/')
                    stats[relative] = CachedFileStat(attrs.size(), attrs.lastModifiedTime().toMillis())
                }
            }
        }
        return if (valid) stats else null
    }

    private fun readInstalledFast(path: Path, cache: CatalogStatCache): LoadedPlugin? {
        val digestName = path.fileName.toString()
        val cachedFiles = cache.entries[digestName] ?: return null
        val safeCutoff = cache.writtenAtMillis - RACY_STAT_WINDOW_MILLIS
        val actualStats = runCatching { collectDirectoryStats(path) }.getOrNull() ?: return null
        if (actualStats.size != cachedFiles.size) return null
        for ((rel, expected) in cachedFiles) {
            val actual = actualStats[rel] ?: return null
            if (actual.size != expected.size || actual.mtimeMillis != expected.mtimeMillis) return null
            if (actual.mtimeMillis >= safeCutoff) return null
        }
        return try {
            val manifestFile = path.resolve("plugin.json")
            val manifestBytes = Files.readAllBytes(manifestFile)
            if (manifestBytes.size > 1024 * 1024) return null
            val manifest = codec.decodeFromString(ModifierPluginManifest.serializer(), manifestBytes.decodeToString())
            val expectedMeta = setOf("plugin.json", ".origin", ".dependencies")
            for (rel in actualStats.keys) {
                if (rel !in manifest.files && rel !in expectedMeta) return null
            }
            if (!manifest.files.keys.all { it in actualStats }) return null
            val hashes = StringBuilder(hash(manifestBytes))
            manifest.files.toSortedMap().forEach { (name, expected) ->
                hashes.append('\n').append(name).append(':').append(expected)
            }
            val baseDigest = hash(hashes.toString().encodeToByteArray())
            if (baseDigest != digestName) return null
            val commit = path.resolve(".origin").takeIf(Files::exists)?.let(Files::readString)
            val dependencies = path.resolve(".dependencies").takeIf(Files::exists)?.let {
                require(Files.size(it) <= 1024 * 1024) { "Dependency lock is too large" }
                codec.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ModifierPluginReference.serializer()), Files.readString(it))
            }
            val reference = ModifierPluginReference(
                manifest.id,
                manifest.version,
                baseDigest,
                dependencies.orEmpty().associate { "${it.id}@${it.version}" to it.digest },
            )
            val entry = InstalledModifierPlugin(
                manifest = manifest,
                reference = reference,
                directory = path,
                enabled = preferences.getBoolean(baseDigest, true),
                gitCommit = commit,
                dependencyLock = dependencies,
            )
            LoadedPlugin(path, Result.success(entry), actualStats, fromCache = true)
        } catch (_: Exception) {
            null
        }
    }

    private fun load(): List<InstalledModifierPlugin> = RigBuildProfile.stage("plugin load: installed catalog") {
        if (!Files.isDirectory(root)) return emptyList()
        val paths = Files.list(root).use { paths -> paths.filter { digest.matches(it.fileName.toString()) }.toList() }
        if (paths.isEmpty()) return emptyList()
        val statCache = readStatCache()
        fun loadOne(path: Path): LoadedPlugin {
            if (statCache != null) {
                readInstalledFast(path, statCache)?.let { return it }
            }
            val result = readInstalled(path)
            val stats = if (result.isSuccess) runCatching { collectDirectoryStats(path) }.getOrNull() else null
            return LoadedPlugin(path, result, stats, fromCache = false)
        }
        val threads = minOf(paths.size, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
        val loaded = if (threads < 2) paths.map(::loadOne) else {
            val pool = Executors.newFixedThreadPool(threads) { task -> Thread(task, "psd2live-plugin-load").apply { isDaemon = true } }
            try {
                pool.invokeAll(paths.map { path -> Callable { loadOne(path) } }).map { future ->
                    try { future.get() } catch (failure: ExecutionException) { throw failure.cause ?: failure }
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Plugin catalog loading cancelled").apply { initCause(interrupted) }
            } finally {
                pool.shutdownNow()
            }
        }
        val nextCache = HashMap<String, Map<String, CachedFileStat>>(loaded.size)
        var dirty = statCache == null
        val plugins = loaded.mapNotNull { item ->
            item.result.fold(
                onSuccess = { plugin ->
                    if (!item.fromCache) dirty = true
                    item.stats?.let { nextCache[plugin.reference.digest] = it }
                    plugin
                },
                onFailure = { failure ->
                    dirty = true
                    loadProblems += "${item.path.fileName}: ${failure.message}"
                    null
                },
            )
        }
        if (statCache != null && statCache.entries.keys != nextCache.keys) dirty = true
        if (dirty && nextCache.isNotEmpty()) writeStatCache(nextCache)
        plugins
    }

    private fun readInstalled(path: Path): Result<InstalledModifierPlugin> = try {
        val entry = inspectDirectory(path, path.resolve(".origin").takeIf(Files::exists)?.let(Files::readString))
        val dependencies = path.resolve(".dependencies").takeIf(Files::exists)?.let {
            require(Files.size(it) <= 1024 * 1024) { "Dependency lock is too large" }
            codec.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ModifierPluginReference.serializer()), Files.readString(it))
        }
        val reference = entry.reference.copy(dependencyDigests = dependencies.orEmpty().associate { "${it.id}@${it.version}" to it.digest })
        require(reference.digest == path.fileName.toString()) { "Installed plugin contents changed: ${reference.id}" }
        Result.success(entry.copy(reference = reference, dependencyLock = dependencies))
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        checkCancelled()
        Result.failure(failure)
    }

    private fun inspectDirectory(directory: Path, commit: String?): InstalledModifierPlugin =
        inspectPackageDirectory(directory, commit) { digest -> preferences.getBoolean(digest, true) }

    private fun <T> stage(source: String, ref: String?, action: (InstalledModifierPlugin) -> T): T {
        Files.createDirectories(root)
        val temporary = Files.createTempDirectory(root, ".install-")
        val packageDir = Files.createDirectory(temporary.resolve("package"))
        try {
            var commit: String? = null
            var packageLock: ModifierPluginZip.Lock? = null
            if (source.startsWith("https://") || source.startsWith("ssh://") || source.startsWith("git://")) {
                require(source.none { it.isISOControl() || it.isWhitespace() }) { "Invalid Git source URL" }
                val uri = runCatching { java.net.URI(source) }.getOrNull()
                    ?: throw IllegalArgumentException("Invalid Git source URL")
                val host = uri.host?.trim().orEmpty()
                require(host.isNotEmpty() && !host.startsWith("-")) { "Invalid Git source host" }
                if (source.startsWith("git://")) {
                    val isLoopback = host.equals("localhost", ignoreCase = true) || host == "127.0.0.1" || host == "::1" || host == "[::1]"
                    require(isLoopback) { "Plaintext git:// sources are not allowed for remote repositories; use https:// or ssh://" }
                }
                require(ref == null || ref.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9/._-]{0,200}"))) { "Invalid Git ref" }
                val repository = Files.createDirectory(temporary.resolve("repository"))
                git(listOf("init"), repository)
                git(listOf("remote", "add", "origin", "--", source), repository)
                git(listOf("fetch", "--depth", "1", "origin", ref ?: "HEAD"), repository)
                git(listOf("checkout", "--detach", "FETCH_HEAD"), repository)
                commit = git(listOf("rev-parse", "HEAD"), repository).trim()
                copyPackage(repository, packageDir, skipGit = true)
            } else {
                require(ref == null) { "A ref is only valid for Git sources" }
                val path = Path.of(source)
                require(path.isAbsolute) { "Provide an absolute package path" }
                if (Files.isDirectory(path)) copyPackage(path, packageDir) else {
                    unzip(path, packageDir)
                    packageLock = ModifierPluginZip.readLock(path)
                }
            }
            require(!Files.exists(packageDir.resolve(".dependencies"))) { "Dependency locks are generated by the host, not supplied by packages" }
            require(!Files.exists(packageDir.resolve(".origin"))) { "Git provenance is generated by the host, not supplied by packages" }
            if (commit != null) Files.writeString(packageDir.resolve(".origin"), commit)
            checkCancelled()
            val checked = inspectDirectory(packageDir, commit)
            return action(packageLock?.applyTo(checked) ?: checked)
        } finally { deleteTree(temporary) }
    }

    private fun copyPackage(source: Path, destination: Path, skipGit: Boolean = false) {
        var size = 0L
        var count = 0
        Files.walk(source).use { paths -> paths.forEach { path ->
            checkCancelled()
            val name = source.relativize(path).toString().replace('\\', '/')
            if (name.isEmpty() || skipGit && (name == ".git" || name.startsWith(".git/"))) return@forEach
            require(++count <= 10000) { "Too many plugin files" }
            require(!Files.isSymbolicLink(path)) { "Plugin symlinks are not supported" }
            val target = inside(destination, name)
            if (Files.isDirectory(path)) Files.createDirectories(target) else {
                size += Files.size(path); require(size <= MAX_BYTES) { "Plugin payload exceeds size limit" }
                Files.createDirectories(target.parent); Files.copy(path, target)
                if (Files.isExecutable(path)) target.toFile().setExecutable(true)
            }
        } }
    }

    private fun unzip(source: Path, destination: Path) {
        var total = 0L; var count = 0
        ZipInputStream(Files.newInputStream(source)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= 10000) { "Too many plugin files" }
                val target = inside(destination, entry.name.trimEnd('/'))
                if (entry.isDirectory) Files.createDirectories(target) else {
                    Files.createDirectories(target.parent)
                    require(!Files.exists(target)) { "Duplicate plugin archive entry" }
                    Files.newOutputStream(target).use { out ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            checkCancelled(); val length = zip.read(buffer); if (length < 0) break
                            total += length; require(total <= MAX_BYTES) { "Plugin archive exceeds size limit" }
                            out.write(buffer, 0, length)
                        }
                    }
                    target.toFile().setExecutable(true, true)
                }
            }
        }
    }

    private fun git(arguments: List<String>, directory: Path): String {
        val output = Files.createTempFile(root, ".git-log-", ".txt")
        val process = try {
            ProcessBuilder(listOf("git", "-c", "core.hooksPath=", "-c", "protocol.file.allow=never") + arguments)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).apply {
                    environment()["GIT_TERMINAL_PROMPT"] = "0"
                    environment()["GCM_INTERACTIVE"] = "Never"
                    environment()["SSH_ASKPASS_REQUIRE"] = "never"
                    environment()["LC_ALL"] = "C"
                }.start()
        } catch (failure: java.io.IOException) {
            Files.deleteIfExists(output)
            throw IllegalStateException("Could not start Git. Install Git and put it on the application's PATH.", failure)
        }
        try {
            process.outputStream.close()
            require(process.waitFor(120, TimeUnit.SECONDS)) { "Git plugin download timed out" }
            require(process.exitValue() == 0) {
                val diagnostics = Files.newInputStream(output).use { it.readNBytes(64 * 1024).decodeToString() }.lowercase()
                // Git helpers may print credentials or private repository URLs. Report only fixed hints.
                when {
                    "host key verification failed" in diagnostics ->
                        "SSH host key verification failed. Verify the host fingerprint and add it to the application's SSH known_hosts."
                    "certificate" in diagnostics ->
                        "HTTPS certificate verification failed. Check the application's Git trust configuration."
                    "publickey" in diagnostics || "permission denied" in diagnostics && "ssh" in diagnostics ->
                        "SSH authentication failed. Check the SSH identity or SSH_AUTH_SOCK inherited by the application."
                    "authentication failed" in diagnostics || "terminal prompts disabled" in diagnostics ||
                        "could not read username" in diagnostics || "could not read password" in diagnostics ->
                        "HTTPS authentication failed. Configure a noninteractive Git credential helper for the application."
                    "couldn't find remote ref" in diagnostics || "not our ref" in diagnostics ->
                        "Git ref was not found. Check the branch, tag or full commit ID."
                    else -> "Git plugin download failed (exit ${process.exitValue()}). Check the repository URL, access and Git configuration."
                }
            }
            return Files.readString(output)
        } finally {
            val interrupted = Thread.interrupted()
            try {
                if (process.isAlive) {
                    val children = process.descendants().toList()
                    children.forEach { it.destroyForcibly() }; process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                    children.forEach { runQuietly { it.onExit().get(5, TimeUnit.SECONDS) } }
                }
                Files.deleteIfExists(output)
            } finally { if (interrupted) Thread.currentThread().interrupt() }
        }
    }
}
