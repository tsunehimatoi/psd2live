/** Unified catalog resolving installed modifier plugin definitions and availability. */
package io.github.psd2live.core.modifier

/** All catalog consumers use the same installed package snapshot. */
object ModifierPluginCatalog {
    fun definitions(store: ModifierPluginStore = ModifierPluginStore.shared,
                    captured: List<RigModifierDefinition> = emptyList(),
                    resolveRasters: ModifierRasterResolver = RigModifierRasterAssets::resolve,
                    references: Set<ModifierPluginReference>? = null,
                    workerSession: ModifierPluginWorkers.Session? = null,
                    overlayPackages: List<InstalledModifierPlugin> = emptyList(),
                    referencePinsContext: (() -> ModifierAlgorithmContext)? = null,
                    sourceArtworkContext: (() -> ModifierAlgorithmContext)? = null,
                    irSourceArtworkContext: ((io.github.psd2live.format.model.RigIR) -> ModifierAlgorithmContext)? = null): List<RigModifierDefinition> {
        val defaults = store.defaultPackages().mapTo(HashSet()) { it.reference }
        val devResolved = if (references == null) emptyList() else references.mapNotNull { store.findRunnable(it) }
        val candidates = (overlayPackages + devResolved + store.runnablePackages()).distinctBy { it.reference }
        return candidates
        .filter { references == null || it.reference in references }.flatMap { entry ->
        val isBuiltin = entry.reference.id.startsWith("builtin.")
        entry.manifest.algorithms.flatMap { algorithm ->
            val types = if (isBuiltin) (algorithm.aliases + algorithm.type) else listOf(algorithm.type)
            types.map { type ->
            // Builtins match legacy aliases directly; standalone packages match only an explicit authorContext contract.
            val adapter = captured.singleOrNull {
                it.version == algorithm.version && it.plugin is ContextualModifierAlgorithmPlugin && if (isBuiltin) {
                    it.type in algorithm.aliases && (type == algorithm.type || it.type == type)
                } else {
                    algorithm.authorContext != null && it.type == algorithm.authorContext
                }
            }
            if (adapter != null) {
                fun native(instance: RigModifierInstance): RigModifierInstance {
                    // Reject only consumers of this exact package. An unused incompatible historical
                    // version must not prevent unrelated projects from constructing their registry.
                    require(adapter.requires == algorithm.requires &&
                        adapter.exclusiveFamily == algorithm.exclusiveFamily &&
                        adapter.composableKinds == algorithm.composableKinds && adapter.provides == algorithm.provides &&
                        (isBuiltin || adapter.changeWrites?.let { allowed -> algorithm.writes.all { it in allowed } } != false)) {
                        "Source adapter contract mismatch: $type (${entry.reference.id}@${entry.reference.version})"
                    }
                    return instance.copy(type = adapter.type)
                }
                fun adaptedParameters(instance: RigModifierInstance): List<io.github.psd2live.format.model.Parameter> {
                    val base = adapter.parameters(instance)
                    val manifestRanges = algorithm.parameters.associateBy { it.id }
                    return base.map { param ->
                        val declared = manifestRanges[param.id]
                        if (declared != null) param.copy(min = declared.min, max = declared.max, default = declared.default)
                        else param
                    }
                }
                val worker = object : ContextualModifierAlgorithmPlugin, ModifierOptionalUpstream, ModifierVersionSelection {
                    override val optionalUpstream = adapter.optionalUpstream
                    override val canonicalOptInType = (adapter.plugin as? ModifierVersionSelection)?.canonicalOptInType

                    override fun evaluate(input: io.github.psd2live.format.model.RigIR, instance: RigModifierInstance,
                                          context: ModifierAlgorithmContext, checkpoint: () -> Unit): io.github.psd2live.format.model.RigIR {
                        val nativeInstance = native(instance)
                        val declared = (adaptedParameters(nativeInstance) +
                            ReleasedBindingCompatibility.workerParameters(entry.reference, nativeInstance, context, checkpoint))
                            .distinctBy { it.id }
                        return ModifierPluginWorkers.evaluate(entry, algorithm, input, instance, checkpoint, store,
                            context = context, resolveRasters = resolveRasters, declaredParameters = declared, session = workerSession)
                    }
                }
                adapter.copy(type = type, pluginReference = entry.reference, plugin = worker,
                    parameters = { adaptedParameters(native(it)) },
                    authorContext = { (adapter.workerAuthorContext ?: adapter.authorContext)(native(it)) },
                    irAuthorContext = (adapter.workerIrAuthorContext ?: adapter.irAuthorContext)?.let { fn ->
                        { rig, it -> fn(rig, native(it)) }
                    },
                    validate = { rig, instance -> adapter.validate(rig, native(instance)) },
                    providers = { adapter.providers(native(it)) },
                    resolveParameter = { instance, before, declared -> adapter.resolveParameter(native(instance), before, declared) },
                    references = { before, after, instance -> adapter.references(before, after, native(instance)) },
                    cacheReads = algorithm.reads + algorithm.writes,
                    dagReads = algorithm.reads,
                    dagWrites = algorithm.writes,
                    upstreamInputs = algorithm.contextVersion >= 2)
            } else {
                val worker = object : ContextualModifierAlgorithmPlugin {
                    override fun evaluate(input: io.github.psd2live.format.model.RigIR, instance: RigModifierInstance,
                                          context: ModifierAlgorithmContext, checkpoint: () -> Unit): io.github.psd2live.format.model.RigIR =
                        ModifierPluginWorkers.evaluate(entry, algorithm, input, instance, checkpoint, store, context = context,
                            resolveRasters = resolveRasters, session = workerSession)
                }
                val standaloneAuthorCtx: (RigModifierInstance) -> ModifierAlgorithmContext = when {
                    algorithm.authorContext == RigReferencePinsCapture.SCHEMA && referencePinsContext != null ->
                        ({ _: RigModifierInstance -> referencePinsContext() })
                    algorithm.authorContext == SourceArtworkAbiV1.SCHEMA && sourceArtworkContext != null ->
                        ({ _: RigModifierInstance -> sourceArtworkContext() })
                    else -> ({ _: RigModifierInstance -> ModifierAlgorithmContext.Empty })
                }
                val standaloneIrAuthorCtx: ((io.github.psd2live.format.model.RigIR, RigModifierInstance) -> ModifierAlgorithmContext)? = when {
                    algorithm.authorContext == SourceArtworkAbiV1.SCHEMA && irSourceArtworkContext != null ->
                        ({ rig: io.github.psd2live.format.model.RigIR, _: RigModifierInstance -> irSourceArtworkContext(rig) })
                    else -> null
                }
                RigModifierDefinition(type, algorithm.version, requires = algorithm.requires, provides = algorithm.provides,
                references = { before, after, _ -> ModifierPluginOutput.sidecars(before, after) },
                parameters = { algorithm.parameters.map { it.definition() } },
                exclusiveFamily = algorithm.exclusiveFamily, composableKinds = algorithm.composableKinds,
                validate = { _, instance ->
                    require(instance.targets.all { it.kind in algorithm.targets }) { "Unsupported plugin target" }
                    ModifierPluginSchema.validate(instance.config, algorithm.configSchema)
                },
                pluginReference = entry.reference, plugin = worker, cacheReads = algorithm.reads + algorithm.writes,
                dagReads = algorithm.reads, dagWrites = algorithm.writes,
                upstreamInputs = algorithm.contextVersion >= 2, authorContext = standaloneAuthorCtx,
                irAuthorContext = standaloneIrAuthorCtx)
            }
        }.map { it.copy(defaultSelection = entry.reference in defaults) } }
    }
    }

    fun available(instance: RigModifierInstance, store: ModifierPluginStore = ModifierPluginStore.shared,
                  overlayPackages: List<InstalledModifierPlugin> = emptyList()): Boolean {
        if (instance.plugin == null && instance.type == SkeletonSkinModifier.TYPE && instance.version == 1) return true
        val resolvedVersion = BuiltinModifierPlugins.resolveVersion(instance.type, instance.version, instance.plugin)
        val builtin = BuiltinModifierPlugins.reference(instance.type, resolvedVersion)
        val plugin = instance.plugin
        val sameVersionBuiltin = plugin != null &&
            BuiltinModifierPlugins.isSameVersionBuiltinReference(instance.type, instance.version, plugin)
        plugin?.let { exact ->
            if (!sameVersionBuiltin || store.resolveEmbeddedPlugin(exact)?.isRunnable == true) {
                val matched = overlayPackages.firstOrNull { it.reference == exact }
                    ?: store.packages().firstOrNull { it.reference == exact }
                    ?: store.findRunnable(exact)
                if (matched != null && matched.manifest.algorithms.any { algorithm ->
                        algorithm.version == instance.version && (algorithm.type == instance.type || instance.type in algorithm.aliases)
                    }) return store.resolution(exact, overlayPackages).available
            }
        }
        val reference = instance.plugin ?: builtin ?: return false
        val isBuiltin = reference == builtin || sameVersionBuiltin || BuiltinModifierPlugins.matches(instance)
        if (!isBuiltin) {
            val manifest = (overlayPackages.firstOrNull { it.reference == reference }
                ?: store.packages().firstOrNull { it.reference == reference }
                ?: store.findRunnable(reference))?.manifest ?: return false
            if (manifest.algorithms.none {
                    it.version == instance.version && (it.type == instance.type || instance.type in it.aliases)
                }) return false
        }
        return store.resolution(if (isBuiltin) (builtin ?: reference) else reference, overlayPackages).available
    }

    fun available(type: String, version: Int, plugin: ModifierPluginReference? = null,
                  store: ModifierPluginStore = ModifierPluginStore.shared,
                  overlayPackages: List<InstalledModifierPlugin> = emptyList()): Boolean {
        if (plugin == null && type == SkeletonSkinModifier.TYPE && version == 1) return true
        val sameVersionBuiltin = plugin != null && BuiltinModifierPlugins.isSameVersionBuiltinReference(type, version, plugin)
        if (plugin != null && (!sameVersionBuiltin || store.resolveEmbeddedPlugin(plugin)?.isRunnable == true)) {
            val entry = overlayPackages.firstOrNull { it.reference == plugin }
                ?: store.packages().firstOrNull { it.reference == plugin }
                ?: store.findRunnable(plugin)
            if (entry != null) {
                if (entry.manifest.algorithms.any { it.version == version && (it.type == type || type in it.aliases) })
                    return store.resolution(plugin, overlayPackages).available
                if (!BuiltinModifierPlugins.isHistoricalBuiltinReference(type, version, plugin)) return false
            }
        }
        val resolvedVersion = BuiltinModifierPlugins.resolveVersion(type, version, plugin)
        val builtin = BuiltinModifierPlugins.reference(type, resolvedVersion)
        val reference = plugin?.takeUnless {
            it.id == "builtin" || BuiltinModifierPlugins.isHistoricalBuiltinReference(type, version, it) || sameVersionBuiltin
        } ?: builtin
        return reference?.let { store.resolution(it, overlayPackages).available } ?: store.builtinsEnabled()
    }

    fun algorithm(type: String, version: Int? = null, store: ModifierPluginStore = ModifierPluginStore.shared): Pair<InstalledModifierPlugin, ModifierPluginAlgorithm>? {
        return store.defaultPackages().asSequence().flatMap { entry ->
            val matching = entry.manifest.algorithms.filter { it.type == type && (version == null || it.version == version) }
            if (matching.isEmpty() || !store.resolution(entry.reference).available) emptySequence()
            else matching.asSequence().map { entry to it }
        }.maxWithOrNull(compareBy<Pair<InstalledModifierPlugin, ModifierPluginAlgorithm>> { it.second.version }
            .thenBy { ModifierPluginVersion.parse(it.first.reference.version, legacy = true) })
    }

    fun embeddedStatus(
        reference: ModifierPluginReference,
        store: ModifierPluginStore = ModifierPluginStore.shared,
        provider: EmbeddedPluginProvider? = null,
    ): EmbeddedPluginResolution? = store.resolveEmbeddedPlugin(reference, provider)

    fun missingInstances(stack: RigModifierStack, store: ModifierPluginStore = ModifierPluginStore.shared): List<RigModifierInstance> =
        stack.instances.filter { it.enabled && it.id !in stack.appliedNodes && !available(it, store) }

    fun requireAvailable(stack: RigModifierStack) {
        val missing = missingInstances(stack)
        require(missing.isEmpty()) { "Missing or disabled algorithm plugins: ${missing.joinToString { "${it.id} (${it.type}@${it.version})" }}" }
    }
}
