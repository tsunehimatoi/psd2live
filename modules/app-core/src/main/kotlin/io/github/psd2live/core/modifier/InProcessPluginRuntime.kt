/** Unified in-process thin-JAR plugin runtime with shadow-copied classloader isolation. */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithm.worker.AlgorithmResultValidation
import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.CancellationException

/**
 * Unified in-process thin-JAR runtime for all plugins declaring `runtimeMode = "jvm-inprocess-v1"`
 * (both official bundled packages and third-party packages).
 *
 * Each immutable [ModifierPluginReference] (`id`, `version`, `digest`) is shadow-copied into a
 * per-load temporary directory (so original plugin JARs and `libs` JARs are never file-locked on
 * Windows) and loaded in its own child-first [URLClassLoader] that delegates parent-first ONLY for
 * the frozen host ABI packages. Invocation passes [RigIR], [ModifierAlgorithmContext], and
 * [ModifierModelChanges] directly by memory reference with zero IPC and zero serialization overhead.
 */
class InProcessPluginRuntime(
    private val maxLoadedPlugins: Int = DEFAULT_MAX_LOADED_PLUGINS,
    private val parentClassLoader: ClassLoader = InProcessPluginRuntime::class.java.classLoader,
    private val shadowBaseDir: Path? = null,
) : ModifierPluginRuntimeBackend {
    init {
        require(maxLoadedPlugins > 0) { "maxLoadedPlugins must be positive" }
    }

    override val runtimeMode: String = RUNTIME_MODE

    companion object {
        const val RUNTIME_MODE = "jvm-inprocess-v1"
        private const val DEFAULT_MAX_LOADED_PLUGINS = 64

        /**
         * Frozen platform and neutral-IR package prefixes delegated parent-first for type identity
         * across the plugin boundary. Plugin-shared `:algorithm-api` contracts are matched by exact
         * class name via [HOST_ABI_EXACT_CLASSES] instead of broad package prefixes so host-internal
         * or plugin-owned classes under the same package never split classloader identity.
         */
        val HOST_ABI_PREFIXES = listOf(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "kotlin.",
            "kotlinx.serialization.",
            "kotlinx.coroutines.",
            "io.github.psd2live.format.model.",
            "io.github.psd2live.format.eval.",
            "io.github.psd2live.format.compile.",
        )

        private const val ALGORITHM_API_INDEX_RESOURCE = "/META-INF/psd2live/algorithm-api-classes.txt"

        /** Exact compiled class names belonging to `:algorithm-api` (frozen host ABI). */
        val HOST_ABI_EXACT_CLASSES: Set<String> by lazy { loadAlgorithmApiClasses() }

        private fun loadAlgorithmApiClasses(): Set<String> {
            val fromIndex = InProcessModifierModule::class.java
                .getResourceAsStream(ALGORITHM_API_INDEX_RESOURCE)
                ?.bufferedReader(Charsets.UTF_8)
                ?.useLines { lines -> lines.map(String::trim).filter(String::isNotEmpty).toHashSet() }
            if (!fromIndex.isNullOrEmpty()) return fromIndex

            val location = InProcessModifierModule::class.java.protectionDomain?.codeSource?.location
            if (location != null) {
                val path = runCatching { Path.of(location.toURI()) }.getOrNull()
                if (path != null && Files.isDirectory(path)) {
                    val discovered = HashSet<String>()
                    Files.walk(path).use { stream ->
                        stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                            .forEach { file ->
                                val rel = path.relativize(file).toString().replace('\\', '/')
                                discovered += rel.removeSuffix(".class").replace('/', '.')
                            }
                    }
                    if (discovered.isNotEmpty()) return discovered
                } else if (path != null && Files.isRegularFile(path) &&
                    path.fileName.toString().startsWith("algorithm-api") &&
                    path.fileName.toString().endsWith(".jar", ignoreCase = true)
                ) {
                    val discovered = HashSet<String>()
                    java.util.jar.JarFile(path.toFile()).use { jar ->
                        val entries = jar.entries()
                        while (entries.hasMoreElements()) {
                            val name = entries.nextElement().name
                            if (name.endsWith(".class")) {
                                discovered += name.removeSuffix(".class").replace('/', '.')
                            }
                        }
                    }
                    if (discovered.isNotEmpty()) return discovered
                }
            }
            error("Unable to resolve :algorithm-api host ABI class index ($ALGORITHM_API_INDEX_RESOURCE)")
        }

        val shared: InProcessPluginRuntime by lazy {
            InProcessPluginRuntime().also { runtime ->
                Runtime.getRuntime().addShutdownHook(Thread {
                    runQuietly { runtime.close() }
                })
            }
        }

        fun isInProcess(manifest: ModifierPluginManifest): Boolean = manifest.runtimeMode == RUNTIME_MODE

        fun isHostAbiClass(name: String): Boolean =
            HOST_ABI_PREFIXES.any { name.startsWith(it) } || name in HOST_ABI_EXACT_CLASSES

        private fun typedWrites(writes: Set<String>): Set<String> =
            writes + listOfNotNull("restPose".takeIf { "rest_pose" in writes }, "hitArea".takeIf { "hit_areas" in writes })
    }

    /**
     * Child-first [URLClassLoader] isolating plugin classes and private `libs` JAR dependencies per
     * `(pluginId, version, digest)` while sharing only the frozen host ABI packages.
     *
     * All JAR URLs point into [shadowDirectory] so original plugin files are never locked on Windows.
     */
    class PluginClassLoader(
        urls: Array<URL>,
        parent: ClassLoader,
        val shadowDirectory: Path,
    ) : URLClassLoader(urls, parent) {
        @Volatile var isClosed: Boolean = false
            private set

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(getClassLoadingLock(name)) {
                val alreadyLoaded = findLoadedClass(name)
                if (alreadyLoaded != null) {
                    if (resolve) resolveClass(alreadyLoaded)
                    return alreadyLoaded
                }
                val clazz = if (isHostAbiClass(name)) {
                    parent.loadClass(name)
                } else {
                    try {
                        findClass(name)
                    } catch (missing: ClassNotFoundException) {
                        if (name.startsWith("io.github.psd2live.")) {
                            throw ClassNotFoundException("Plugin classloader blocked access to host-internal class: $name", missing)
                        }
                        parent.loadClass(name)
                    }
                }
                if (resolve) resolveClass(clazz)
                return clazz
            }
        }

        override fun getResource(name: String): URL? = findResource(name) ?: parent.getResource(name)

        override fun getResources(name: String): Enumeration<URL> {
            val combined = ArrayList<URL>()
            val childResources = findResources(name)
            while (childResources.hasMoreElements()) {
                combined += childResources.nextElement()
            }
            val parentResources = parent.getResources(name)
            while (parentResources.hasMoreElements()) {
                combined += parentResources.nextElement()
            }
            return Collections.enumeration(combined)
        }

        override fun close() {
            isClosed = true
            super.close()
        }
    }

    private data class ReadResult(
        val algorithm: ModifierPluginAlgorithm,
        val instance: RigModifierInstance,
        val context: ModifierAlgorithmContext,
        val reads: ModifierReadSet,
        val changes: ModifierModelChanges,
    )

    private class LoadedPlugin(
        val reference: ModifierPluginReference,
        val classLoader: PluginClassLoader,
        val module: InProcessModifierModule,
    ) {
        var activeCount: Int = 0
        var pendingClose: Boolean = false
        private val readLock = Any()
        private val readResults = object : LinkedHashMap<String, ReadResult>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReadResult>?): Boolean = size > 256
        }

        fun getCachedRead(instanceId: String): ReadResult? = synchronized(readLock) { readResults[instanceId] }
        fun putCachedRead(instanceId: String, result: ReadResult) = synchronized(readLock) { readResults[instanceId] = result }
        fun removeCachedRead(instanceId: String) = synchronized(readLock) { readResults.remove(instanceId) }
        fun clearReadCache() = synchronized(readLock) { readResults.clear() }
    }

    private val lock = Any()
    private val cache = LinkedHashMap<ModifierPluginReference, LoadedPlugin>(16, 0.75f, true)
    @Volatile private var closed = false

    fun loadedReferences(): Set<ModifierPluginReference> = synchronized(lock) { cache.keys.toSet() }

    fun classLoaderFor(reference: ModifierPluginReference): PluginClassLoader? =
        synchronized(lock) { cache[reference]?.classLoader }

    fun shadowDirectoryFor(reference: ModifierPluginReference): Path? =
        synchronized(lock) { cache[reference]?.classLoader?.shadowDirectory }

    override fun releaseCaches() {
        val entries = synchronized(lock) { cache.values.toList() }
        entries.forEach { it.clearReadCache() }
    }

    fun unload(reference: ModifierPluginReference): Boolean {
        val toClose = synchronized(lock) {
            val removed = cache.remove(reference) ?: return false
            removed.clearReadCache()
            if (removed.activeCount == 0) removed else {
                removed.pendingClose = true
                null
            }
        }
        toClose?.let { closeLoaderQuietly(it.classLoader) }
        return true
    }

    override fun evict(reference: ModifierPluginReference) {
        unload(reference)
    }

    override fun evictByPluginId(pluginId: String): Int {
        val toClose = ArrayList<PluginClassLoader>()
        val evictedCount = synchronized(lock) {
            val matchingKeys = cache.keys.filter { it.id == pluginId }
            for (key in matchingKeys) {
                val removed = cache.remove(key) ?: continue
                removed.clearReadCache()
                if (removed.activeCount == 0) {
                    toClose += removed.classLoader
                } else {
                    removed.pendingClose = true
                }
            }
            matchingKeys.size
        }
        toClose.forEach(::closeLoaderQuietly)
        return evictedCount
    }

    /**
     * Hot-reloads an in-process plugin by evicting any previously loaded classloaders for its
     * `pluginId` and eagerly loading a fresh shadow-copied [PluginClassLoader] for [entry].
     */
    fun hotReload(
        entry: InstalledModifierPlugin,
        store: ModifierPluginStore = ModifierPluginStore.shared,
    ): Boolean {
        require(isInProcess(entry.manifest)) {
            "Plugin ${entry.reference.id}@${entry.reference.version} does not declare runtimeMode=$RUNTIME_MODE"
        }
        check(!closed) { "InProcessPluginRuntime is closed" }
        evictByPluginId(entry.reference.id)
        val fresh = RigBuildProfile.stage("plugin inprocess hot-reload") { loadPlugin(entry, store) }
        val toClose = ArrayList<PluginClassLoader>()
        val installed = synchronized(lock) {
            if (closed) {
                toClose += fresh.classLoader
                false
            } else {
                val previous = cache.put(entry.reference, fresh)
                if (previous != null) {
                    previous.clearReadCache()
                    if (previous.activeCount == 0) {
                        toClose += previous.classLoader
                    } else {
                        previous.pendingClose = true
                    }
                }
                evictOverflowLocked(toClose)
                true
            }
        }
        toClose.forEach(::closeLoaderQuietly)
        return installed
    }

    fun reload(
        reference: ModifierPluginReference,
        store: ModifierPluginStore = ModifierPluginStore.shared,
    ): Boolean {
        val entry = store.findRunnable(reference) ?: return false
        if (!isInProcess(entry.manifest)) return false
        return hotReload(entry, store)
    }

    override fun close() {
        val toClose = synchronized(lock) {
            if (closed) return
            closed = true
            val list = ArrayList<PluginClassLoader>()
            for (loaded in cache.values) {
                if (loaded.activeCount == 0) {
                    list += loaded.classLoader
                } else {
                    loaded.pendingClose = true
                }
            }
            cache.clear()
            list
        }
        toClose.forEach(::closeLoaderQuietly)
    }

    override fun evaluate(
        entry: InstalledModifierPlugin,
        algorithm: ModifierPluginAlgorithm,
        rig: RigIR,
        instance: RigModifierInstance,
        checkpoint: () -> Unit,
        store: ModifierPluginStore,
        timeoutMillis: Long,
        context: ModifierAlgorithmContext,
        declaredParameters: List<Parameter>,
        resolveRasters: ModifierRasterResolver,
        session: ModifierPluginWorkers.Session?,
        executionGeneration: Long,
    ): RigIR = evaluate(
        entry = entry,
        algorithm = algorithm,
        rig = rig,
        instance = instance,
        checkpoint = checkpoint,
        store = store,
        context = context,
        declaredParameters = declaredParameters,
        resolveRasters = resolveRasters,
    )

    fun evaluate(
        entry: InstalledModifierPlugin,
        algorithm: ModifierPluginAlgorithm,
        rig: RigIR,
        instance: RigModifierInstance,
        checkpoint: () -> Unit,
        store: ModifierPluginStore = ModifierPluginStore.shared,
        context: ModifierAlgorithmContext = ModifierAlgorithmContext.Empty,
        declaredParameters: List<Parameter> = emptyList(),
        resolveRasters: ModifierRasterResolver = RigModifierRasterAssets::resolve,
    ): RigIR {
        require(isInProcess(entry.manifest)) {
            "Plugin ${entry.reference.id}@${entry.reference.version} does not declare runtimeMode=$RUNTIME_MODE"
        }
        check(!closed) { "InProcessPluginRuntime is closed" }
        store.requireAvailable(entry.reference)
        checkpoint()

        val loaded = acquire(entry, store)
        val previousTccl = Thread.currentThread().contextClassLoader
        try {
            val input = ModifierInputCache.project(rig, algorithm.reads + algorithm.writes)
            require(context.upstream.isEmpty() || algorithm.contextVersion >= 2) {
                "Plugin does not support upstream capability inputs"
            }

            val previousRead = loaded.getCachedRead(instance.id)
            if (previousRead != null &&
                previousRead.algorithm == algorithm &&
                previousRead.instance == instance &&
                previousRead.context == context &&
                previousRead.reads.matches(input, context)
            ) {
                previousRead.changes.requireWrites(typedWrites(algorithm.writes))
                val replayed = try {
                    previousRead.changes.applyWithResources(rig, checkpoint, resolveRasters)
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (replayed != null) {
                    AlgorithmResultValidation.validate(replayed)
                    val validated = ModifierPluginOutput.validate(rig, replayed, instance, algorithm, declaredParameters)
                    store.requireAvailable(entry.reference)
                    checkpoint()
                    RigBuildProfile.count("plugin inprocess read cache hits")
                    return validated
                }
            }
            if (previousRead != null) loaded.removeCachedRead(instance.id)

            val invocationInstance = instance.copy(type = algorithm.type)
            val plugin = requireNotNull(loaded.module.resolve(algorithm.type, instance.version)) {
                "Plugin ${entry.reference.id}@${entry.reference.version} did not resolve ${algorithm.type}@${instance.version}"
            }

            Thread.currentThread().contextClassLoader = loaded.classLoader
            RigBuildProfile.count("plugin inprocess evaluations")
            var capturedReads: ModifierReadSet? = null
            var capturedChanges: ModifierModelChanges? = null
            val output = RigBuildProfile.stage("plugin inprocess evaluate") {
                when (plugin) {
                    is ReadingModifierAlgorithmPlugin -> {
                        val view = ModifierEvaluationInput(input, context)
                        val changes = plugin.changes(view, invocationInstance, checkpoint)
                        changes.requireWrites(typedWrites(algorithm.writes))
                        capturedReads = view.reads()
                        capturedChanges = changes
                        changes.applyWithResources(rig, checkpoint, resolveRasters)
                    }
                    is ChangingModifierAlgorithmPlugin -> {
                        val changes = plugin.changes(input, invocationInstance, context, checkpoint)
                        changes.requireWrites(typedWrites(algorithm.writes))
                        changes.applyWithResources(rig, checkpoint, resolveRasters)
                    }
                    is ContextualModifierAlgorithmPlugin -> {
                        val projected = plugin.evaluate(input, invocationInstance, context, checkpoint)
                        ModifierInputCache.Patch(input, projected).apply(rig)
                    }
                    else -> {
                        val projected = plugin.evaluate(input, invocationInstance, checkpoint)
                        ModifierInputCache.Patch(input, projected).apply(rig)
                    }
                }
            }
            AlgorithmResultValidation.validate(output)
            val validated = ModifierPluginOutput.validate(rig, output, instance, algorithm, declaredParameters)
            store.requireAvailable(entry.reference)
            checkpoint()
            if (capturedReads != null && capturedChanges != null) {
                loaded.putCachedRead(
                    instance.id,
                    ReadResult(algorithm, instance, context, capturedReads, capturedChanges),
                )
            }
            return validated
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("In-process plugin evaluation interrupted").apply { initCause(interrupted) }
        } catch (linkage: LinkageError) {
            throw IllegalStateException(
                "In-process plugin ${entry.reference.id}@${entry.reference.version} is binary-incompatible with host ABI: ${linkage.message ?: linkage.javaClass.simpleName}",
                linkage,
            )
        } finally {
            Thread.currentThread().contextClassLoader = previousTccl
            release(loaded)
        }
    }

    private fun acquire(entry: InstalledModifierPlugin, store: ModifierPluginStore): LoadedPlugin {
        synchronized(lock) {
            check(!closed) { "InProcessPluginRuntime is closed" }
            val existing = cache[entry.reference]
            if (existing != null && !existing.pendingClose && !existing.classLoader.isClosed) {
                existing.activeCount++
                return existing
            }
        }

        val fresh = RigBuildProfile.stage("plugin inprocess load") { loadPlugin(entry, store) }
        val evictedToClose = ArrayList<PluginClassLoader>()
        val chosen = synchronized(lock) {
            if (closed) {
                evictedToClose += fresh.classLoader
                null
            } else {
                val existing = cache[entry.reference]
                if (existing != null && !existing.pendingClose && !existing.classLoader.isClosed) {
                    evictedToClose += fresh.classLoader
                    existing.activeCount++
                    existing
                } else {
                    fresh.activeCount = 1
                    cache[entry.reference] = fresh
                    evictOverflowLocked(evictedToClose)
                    fresh
                }
            }
        }
        evictedToClose.forEach(::closeLoaderQuietly)
        return chosen ?: throw CancellationException("InProcessPluginRuntime closed while loading ${entry.reference.id}")
    }

    private fun release(loaded: LoadedPlugin) {
        val shouldClose = synchronized(lock) {
            loaded.activeCount--
            loaded.pendingClose && loaded.activeCount == 0
        }
        if (shouldClose) closeLoaderQuietly(loaded.classLoader)
    }

    private fun evictOverflowLocked(toClose: MutableList<PluginClassLoader>) {
        if (cache.size <= maxLoadedPlugins) return
        val iterator = cache.entries.iterator()
        while (cache.size > maxLoadedPlugins && iterator.hasNext()) {
            val candidate = iterator.next().value
            if (candidate.activeCount == 0) {
                iterator.remove()
                toClose += candidate.classLoader
            }
        }
    }

    private fun loadPlugin(entry: InstalledModifierPlugin, store: ModifierPluginStore): LoadedPlugin {
        val verified = store.workerPackage(entry.reference)
        val entrypoint = requireNotNull(verified.manifest.entrypointClass?.takeIf { it.isNotBlank() }) {
            "In-process plugin ${verified.reference.id}@${verified.reference.version} is missing entrypointClass"
        }
        val shadowDir = createShadowDirectory()
        var loader: PluginClassLoader? = null
        try {
            val urls = copyJarsToShadow(verified, store, shadowDir)
            require(urls.isNotEmpty()) {
                "In-process plugin ${verified.reference.id}@${verified.reference.version} contains no JAR files"
            }
            loader = PluginClassLoader(urls.toTypedArray(), parentClassLoader, shadowDir)
            val clazz = loader.loadClass(entrypoint)
            require(InProcessModifierModule::class.java.isAssignableFrom(clazz)) {
                "Entrypoint $entrypoint does not implement ${InProcessModifierModule::class.java.name}"
            }
            val module = instantiateModule(clazz)
            return LoadedPlugin(verified.reference, loader, module)
        } catch (failure: Throwable) {
            if (loader != null) {
                closeLoaderQuietly(loader)
            } else {
                runBestEffort("InProcessPluginRuntime.deleteShadowDir") { ModifierPluginStore.deleteTree(shadowDir) }
            }
            if (failure is LinkageError) {
                throw IllegalStateException(
                    "In-process plugin ${verified.reference.id}@${verified.reference.version} failed ABI linkage while loading: ${failure.message ?: failure.javaClass.simpleName}",
                    failure,
                )
            }
            throw failure
        }
    }

    private fun createShadowDirectory(): Path = if (shadowBaseDir != null) {
        Files.createDirectories(shadowBaseDir)
        Files.createTempDirectory(shadowBaseDir, "shadow-")
    } else {
        Files.createTempDirectory("psd2live-plugin-shadow-")
    }

    private fun orderedJarPaths(manifest: ModifierPluginManifest): List<String> {
        val declaredLibs = manifest.libs.distinct()
        val declaredLibSet = declaredLibs.toSet()
        val primaryJars = manifest.files.keys
            .filter { it.endsWith(".jar", ignoreCase = true) && it !in declaredLibSet }
            .sorted()
        return primaryJars + declaredLibs
    }

    private fun copyPackageJarsToShadow(
        pkg: InstalledModifierPlugin,
        targetRoot: Path,
        urls: MutableList<URL>,
    ) {
        for (rel in orderedJarPaths(pkg.manifest)) {
            val source = ModifierPluginStore.inside(pkg.directory, rel)
            val target = ModifierPluginStore.inside(targetRoot, rel)
            Files.createDirectories(target.parent)
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
            urls += target.toUri().toURL()
        }
    }

    private fun copyJarsToShadow(
        verified: InstalledModifierPlugin,
        store: ModifierPluginStore,
        shadowDir: Path,
    ): List<URL> {
        val urls = ArrayList<URL>()
        copyPackageJarsToShadow(verified, Files.createDirectories(shadowDir.resolve("pkg")), urls)
        val deps = store.resolution(verified.reference).dependencies
        for (depRef in deps) {
            val depPkg = store.findRunnable(depRef) ?: continue
            if (isInProcess(depPkg.manifest)) {
                val verifiedDep = store.workerPackage(depRef)
                val depShadowRoot = Files.createDirectories(shadowDir.resolve("deps").resolve(depRef.digest))
                copyPackageJarsToShadow(verifiedDep, depShadowRoot, urls)
            }
        }
        return urls
    }

    private fun instantiateModule(clazz: Class<*>): InProcessModifierModule {
        val instanceField = runCatching { clazz.getField("INSTANCE") }.getOrNull()
        if (instanceField != null &&
            java.lang.reflect.Modifier.isStatic(instanceField.modifiers) &&
            clazz.isAssignableFrom(instanceField.type)
        ) {
            return instanceField.get(null) as InProcessModifierModule
        }
        val ctor = clazz.getDeclaredConstructor()
        ctor.isAccessible = true
        return ctor.newInstance() as InProcessModifierModule
    }

    private fun closeLoaderQuietly(loader: PluginClassLoader) {
        loader.closeQuietly()
        runBestEffort("InProcessPluginRuntime.deleteShadowDir") { ModifierPluginStore.deleteTree(loader.shadowDirectory) }
    }
}
