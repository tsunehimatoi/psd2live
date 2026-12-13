package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.InstalledModifierPlugin
import io.github.psd2live.core.modifier.ModifierPluginAlgorithm
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ModifierPluginVersion
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal data class ModifierUpgradeCandidate(
    val instanceId: String,
    val type: String,
    val currentRef: ModifierPluginReference,
    val latestRef: ModifierPluginReference,
)

/** Explicit detection, candidate rebinding, and post-rebuild validation for modifier plugin upgrades. */
internal object WorkspaceModifierUpgrade {
    const val OPERATION = "modifier_upgrade"

    fun detect(
        stack: RigModifierStack,
        store: ModifierPluginStore = ModifierPluginStore.shared,
    ): List<ModifierUpgradeCandidate> {
        val runnable = store.runnablePackages()
        return stack.instances.mapNotNull { instance ->
            if (instance.id in stack.appliedNodes) return@mapNotNull null
            val current = instance.plugin ?: return@mapNotNull null
            val latest = findLatestRunnable(instance, current, runnable, store) ?: return@mapNotNull null
            if (!isUpgrade(current, latest.reference, store)) return@mapNotNull null
            ModifierUpgradeCandidate(
                instanceId = instance.id,
                type = instance.type,
                currentRef = current,
                latestRef = latest.reference,
            )
        }
    }

    fun apply(
        stack: RigModifierStack,
        request: JsonObject,
        store: ModifierPluginStore = ModifierPluginStore.shared,
    ): RigModifierStack {
        val upgradeAll = request["upgrade_all"]?.jsonPrimitive?.booleanOrNull == true
        if (upgradeAll) {
            require("instance_id" !in request && "target_version" !in request) {
                "modifier_upgrade with upgrade_all=true cannot also specify instance_id or target_version"
            }
            val candidates = detect(stack, store)
            if (candidates.isEmpty()) return stack
            val runnable = store.runnablePackages()
            return candidates.fold(stack) { acc, candidate ->
                val instance = acc.instances[acc.index(candidate.instanceId)]
                val pkg = runnable.firstOrNull { it.reference == candidate.latestRef }
                    ?: store.findRunnable(candidate.latestRef)
                    ?: error("Target plugin package is not runnable: ${candidate.latestRef.id}@${candidate.latestRef.version}")
                val targetAlgVersion = matchingAlgorithm(pkg, instance)?.version ?: instance.version
                acc.rebind(instance.id, candidate.latestRef, targetAlgVersion)
            }
        }
        val instanceId = requireNotNull(request["instance_id"]?.jsonPrimitive?.contentOrNull) {
            "modifier_upgrade requires either instance_id or upgrade_all=true"
        }
        require(instanceId !in stack.appliedNodes) {
            "Applied modifier $instanceId has no running algorithm to upgrade"
        }
        val instance = stack.instances[stack.index(instanceId)]
        val current = requireNotNull(instance.plugin) {
            "Modifier $instanceId has no pinned plugin reference to upgrade"
        }
        val targetVersion = request["target_version"]?.jsonPrimitive?.contentOrNull
        val runnable = store.runnablePackages()
        val targetPkg = if (targetVersion != null) {
            val parsedTarget = ModifierPluginVersion.parse(targetVersion, legacy = true)
            val matching = runnable.filter { pkg ->
                pkg.reference.id == current.id &&
                    matchingAlgorithm(pkg, instance) != null &&
                    store.resolution(pkg.reference).available &&
                    (pkg.reference.version == targetVersion ||
                        ModifierPluginVersion.parse(pkg.reference.version, legacy = true) == parsedTarget)
            }
            requireNotNull(
                matching.maxWithOrNull(
                    compareBy<InstalledModifierPlugin> { if (it.reference == BuiltinModifierPlugins.entry(current.id)?.reference) 1 else 0 }
                        .thenBy { if (it.reference.version == targetVersion) 1 else 0 }
                        .thenBy { matchingAlgorithm(it, instance)?.version ?: 0 },
                ),
            ) { "No available runnable version $targetVersion for plugin ${current.id}" }
        } else {
            val latest = findLatestRunnable(instance, current, runnable, store) ?: return stack
            if (!isUpgrade(current, latest.reference, store)) return stack
            latest
        }
        if (targetPkg.reference == current) return stack
        val targetAlgVersion = matchingAlgorithm(targetPkg, instance)?.version ?: instance.version
        return stack.rebind(instance.id, targetPkg.reference, targetAlgVersion)
    }

    fun validateUpgrade(
        before: WorkspaceDocument,
        candidate: WorkspaceDocument,
        model: RigPreviewModel,
    ) {
        val beforeStack = before.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return
        val afterStack = candidate.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return
        val beforeById = beforeStack.instances.associateBy { it.id }
        val upgradedIds = afterStack.instances.filter { after ->
            val prev = beforeById[after.id]
            prev != null && (prev.plugin != after.plugin || prev.version != after.version)
        }.mapTo(HashSet()) { it.id }
        if (upgradedIds.isEmpty()) return
        val afterEntries = model.modifierEvaluation?.entries.orEmpty().associateBy { it.instance.id }
        for (id in upgradedIds) {
            val instance = afterStack.instances.firstOrNull { it.id == id } ?: continue
            if (!instance.enabled) continue
            val entry = afterEntries[id]
            if (entry != null && entry.status != ModifierStatus.ACTIVE) {
                throw IllegalArgumentException(
                    "Upgrading modifier $id failed (${entry.status.name.lowercase()}): ${entry.error ?: entry.missingDependencies.joinToString()}",
                )
            }
        }
    }

    private fun matchingAlgorithm(pkg: InstalledModifierPlugin, instance: RigModifierInstance): ModifierPluginAlgorithm? =
        pkg.manifest.algorithms
            .filter { alg -> alg.type == instance.type || instance.type in alg.aliases }
            .maxByOrNull { it.version }

    private fun findLatestRunnable(
        instance: RigModifierInstance,
        current: ModifierPluginReference,
        runnable: List<InstalledModifierPlugin>,
        store: ModifierPluginStore,
    ): InstalledModifierPlugin? = runnable
        .filter { pkg ->
            pkg.reference.id == current.id &&
                matchingAlgorithm(pkg, instance) != null &&
                store.resolution(pkg.reference).available
        }
        .maxWithOrNull(
            compareBy<InstalledModifierPlugin> { ModifierPluginVersion.parse(it.reference.version, legacy = true) }
                .thenBy { if (it.reference == BuiltinModifierPlugins.entry(current.id)?.reference) 1 else 0 }
                .thenBy { matchingAlgorithm(it, instance)?.version ?: 0 },
        )

    private fun isUpgrade(
        current: ModifierPluginReference,
        candidate: ModifierPluginReference,
        store: ModifierPluginStore,
    ): Boolean {
        if (candidate == current) return false
        val cmp = ModifierPluginVersion.parse(candidate.version, legacy = true)
            .compareTo(ModifierPluginVersion.parse(current.version, legacy = true))
        return when {
            cmp > 0 -> true
            cmp < 0 -> false
            else -> candidate == BuiltinModifierPlugins.entry(current.id)?.reference || store.findRunnable(current) == null
        }
    }
}
