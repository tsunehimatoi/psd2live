package io.github.psd2live.core.modifier

import io.github.psd2live.algorithm.worker.AlgorithmResultValidation
import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import java.net.URL
import java.net.URLClassLoader
import java.util.concurrent.CancellationException

/**
 * Unified in-process thin-JAR runtime for all plugins declaring `runtimeMode = "jvm-inprocess-v1"`
 * (both official bundled packages and third-party packages).
 *
 * Each immutable [ModifierPluginReference] (`id`, `version`, `digest`) is loaded in its own
 * child-first [URLClassLoader] that delegates parent-first ONLY for the frozen host ABI packages.
 * Invocation passes [RigIR], [ModifierAlgorithmContext], and [ModifierModelChanges] directly by
 * memory reference with zero IPC and zero serialization overhead.
 */
internal class InProcessPluginRuntime(
    private val maxLoadedPlugins: Int = DEFAULT_MAX_LOADED_PLUGINS,
    private val parentClassLoader: ClassLoader = InProcessPluginRuntime::class.java.classLoader,
) : AutoCloseable {
    init {
        require(maxLoadedPlugins > 0) { "maxLoadedPlugins must be positive" }
    }

    companion object {
        const val RUNTIME_MODE = "jvm-inprocess-v1"
        const val LEGACY_WORKER_MODE = "jvm-worker"
        private const val DEFAULT_MAX_LOADED_PLUGINS = 64

        /** Frozen host ABI package prefixes delegated parent-first for type identity across the boundary. */
        internal val HOST_ABI_PREFIXES = listOf(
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
            "io.github.psd2live.core.modifier.",
            "io.github.psd2live.algorithms.physics.",
        )

        val shared: InProcessPluginRuntime by lazy {
            InProcessPluginRuntime().also { runtime ->
                Runtime.getRuntime().addShutdownHook(Thread {
                    runCatching { runtime.close() }
                })
            }
        }

        fun isInProcess(manifest: ModifierPluginManifest): Boolean = manifest.runtimeMode == RUNTIME_MODE

        internal fun isHostAbiClass(name: String): Boolean = HOST_ABI_PREFIXES.any { name.startsWith(it) }

        private fun typedWrites(writes: Set<String>): Set<String> =
            writes + listOfNotNull("restPose".takeIf { "rest_pose" in writes }, "hitArea".takeIf { "hit_areas" in writes })
    }

    /**
     * Child-first [URLClassLoader] isolating plugin classes and private dependencies per
     * `(pluginId, version, digest)` while sharing only the frozen host ABI packages.
     */
    internal class PluginClassLoader(
        urls: Array<URL>,
        parent: ClassLoader,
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
                    } catch (_: ClassNotFoundException) {
                        parent.loadClass(name)
                    }
                }
                if (resolve) resolveClass(clazz)
                return clazz
            }
        }

        override fun getResource(name: String): URL? = findResource(name) ?: parent.getResource(name)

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

    internal fun loadedReferences(): Set<ModifierPluginReference> = synchronized(lock) { cache.keys.toSet() }

    internal fun classLoaderFor(reference: ModifierPluginReference): PluginClassLoader? =
        synchronized(lock) { cache[reference]?.classLoader }

    fun releaseCaches() {
        val entries = synchronized(lock) { cache.values.toList() }
        entries.forEach { it.clearReadCache() }
    }

    fun evict(reference: ModifierPluginReference) {
        val toClose = synchronized(lock) {
            val removed = cache.remove(reference) ?: return
            if (removed.activeCount == 0) removed else {
                removed.pendingClose = true
                null
            }
        }
        toClose?.let { closeLoaderQuietly(it.classLoader) }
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
                    ReadResult(algorithm, instance, context, capturedReads!!, capturedChanges!!),
                )
            }
            return validated
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("In-process plugin evaluation interrupted").apply { initCause(interrupted) }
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
        val urls = collectJarUrls(verified, store)
        require(urls.isNotEmpty()) {
            "In-process plugin ${verified.reference.id}@${verified.reference.version} contains no JAR files"
        }
        val loader = PluginClassLoader(urls.toTypedArray(), parentClassLoader)
        try {
            val clazz = loader.loadClass(entrypoint)
            require(InProcessModifierModule::class.java.isAssignableFrom(clazz)) {
                "Entrypoint $entrypoint does not implement ${InProcessModifierModule::class.java.name}"
            }
            val module = instantiateModule(clazz)
            return LoadedPlugin(verified.reference, loader, module)
        } catch (failure: Throwable) {
            closeLoaderQuietly(loader)
            throw failure
        }
    }

    private fun collectJarUrls(verified: InstalledModifierPlugin, store: ModifierPluginStore): List<URL> {
        val urls = ArrayList<URL>()
        verified.manifest.files.keys
            .filter { it.endsWith(".jar", ignoreCase = true) }
            .sorted()
            .forEach { rel ->
                urls += ModifierPluginStore.inside(verified.directory, rel).toUri().toURL()
            }
        val deps = store.resolution(verified.reference).dependencies
        for (depRef in deps) {
            val depPkg = store.findRunnable(depRef) ?: continue
            if (isInProcess(depPkg.manifest)) {
                val verifiedDep = store.workerPackage(depRef)
                verifiedDep.manifest.files.keys
                    .filter { it.endsWith(".jar", ignoreCase = true) }
                    .sorted()
                    .forEach { rel ->
                        urls += ModifierPluginStore.inside(verifiedDep.directory, rel).toUri().toURL()
                    }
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
        runCatching { loader.close() }
    }
}
