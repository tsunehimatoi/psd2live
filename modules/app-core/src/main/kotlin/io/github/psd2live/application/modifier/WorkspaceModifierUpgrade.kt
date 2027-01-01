/** Detects modifier plugin upgrades, rebinds candidate stacks, and validates upgraded nodes after rebuild. */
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

data class ModifierUpgradeCandidate(
    val instanceId: String,
    val type: String,
    val currentRef: ModifierPluginReference,
    val latestRef: ModifierPluginReference,
)

/** Explicit detection, candidate rebinding, and post-rebuild validation for modifier plugin upgrades. */
object WorkspaceModifierUpgrade {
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
            if (!isUpgrade(instance, current, latest.reference, store)) return@mapNotNull null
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
            val evaluator = io.github.psd2live.core.modifier.RigModifierAlgorithms.evaluator()
            return candidates.fold(stack) { acc, candidate ->
                val instance = acc.instances[acc.index(candidate.instanceId)]
                val pkg = runnable.firstOrNull { it.reference == candidate.latestRef }
                    ?: store.findRunnable(candidate.latestRef)
                    ?: return@fold acc
                val targetAlgVersion = matchingAlgorithm(pkg, instance)?.version ?: instance.version
                val rebound = acc.rebind(instance.id, candidate.latestRef, targetAlgVersion)
                if (runCatching { evaluator.validateOrder(rebound) }.isSuccess) {
                    rebound
                } else {
                    relocateAfterRequiredProviders(rebound, instance.id, evaluator)
                        ?.takeIf { runCatching { evaluator.validateOrder(it) }.isSuccess }
                        ?: acc
                }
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
            if (!isUpgrade(instance, current, latest.reference, store)) return stack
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
    ) = validateUpgrade(before, null, candidate, model, isUpgradeAll = false)

    fun validateUpgrade(
        before: WorkspaceDocument,
        beforeModel: RigPreviewModel?,
        candidate: WorkspaceDocument,
        model: RigPreviewModel,
        isUpgradeAll: Boolean = false,
    ) {
        val beforeStack = before.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return
        val afterStack = candidate.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return
        val beforeById = beforeStack.instances.associateBy { it.id }
        val upgradedIds = afterStack.instances.filter { after ->
            val prev = beforeById[after.id]
            prev != null && (prev.plugin != after.plugin || prev.version != after.version)
        }.mapTo(HashSet()) { it.id }
        if (upgradedIds.isEmpty()) return
        val beforeEntries = beforeModel?.modifierEvaluation?.entries.orEmpty().associateBy { it.instance.id }
        val afterEntries = model.modifierEvaluation?.entries.orEmpty().associateBy { it.instance.id }
        for (id in upgradedIds) {
            val instance = afterStack.instances.firstOrNull { it.id == id } ?: continue
            if (!instance.enabled) continue
            val entry = afterEntries[id] ?: continue
            if (entry.status == ModifierStatus.ACTIVE) continue
            val prevStatus = beforeEntries[id]?.status
            // Do not reject an upgrade batch because of a pre-existing broken/missing modifier
            // (e.g. a deleted target layer or missing parameter). Always reject regressions of
            // previously active modifiers.
            if (prevStatus != null && prevStatus != ModifierStatus.ACTIVE) {
                if (isUpgradeAll || prevStatus != ModifierStatus.MISSING_PLUGIN || entry.status == ModifierStatus.MISSING_DEPENDENCY) {
                    continue
                }
            }
            throw IllegalArgumentException(
                "Upgrading modifier $id failed (${entry.status.name.lowercase()}): ${entry.error ?: entry.missingDependencies.joinToString()}",
            )
        }
    }

    private fun relocateAfterRequiredProviders(
        stack: RigModifierStack,
        instanceId: String,
        evaluator: io.github.psd2live.core.modifier.RigModifierEvaluator,
    ): RigModifierStack? {
        val registry = io.github.psd2live.core.modifier.RigModifierAlgorithms.registry
        val idx = stack.index(instanceId)
        val instance = stack.instances[idx]
        val definition = registry.definitionOrNull(instance) ?: return null
        if (definition.requires.isEmpty()) return null
        val providers = runCatching { definition.providers(instance) }.getOrDefault(emptyMap())
        var requiredAfterIndex = idx
        for (req in definition.requires) {
            val explicitProvider = providers[req]
            for (target in instance.targets) {
                val earlier = stack.appliedCapabilities.any {
                    registry.provides(it, req) && target in it.targets && (explicitProvider == null || it.id == explicitProvider)
                } || stack.instances.take(idx).any { cand ->
                    cand.enabled && target in cand.targets && (explicitProvider == null || cand.id == explicitProvider) &&
                        (stack.appliedNodes[cand.id]?.capability?.let { registry.provides(it, req) } ?: registry.provides(cand, req))
                }
                if (earlier) continue
                val laterIdx = stack.instances.indexOfLast { cand ->
                    cand.enabled && cand.id != instanceId && target in cand.targets &&
                        (explicitProvider == null || cand.id == explicitProvider) &&
                        (stack.appliedNodes[cand.id]?.capability?.let { registry.provides(it, req) } ?: registry.provides(cand, req))
                }
                if (laterIdx > requiredAfterIndex) requiredAfterIndex = laterIdx
            }
        }
        if (requiredAfterIndex <= idx) return null
        val moved = stack.move(instanceId, requiredAfterIndex)
        return moved.takeIf { runCatching { evaluator.validateOrder(it) }.isSuccess }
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
        instance: RigModifierInstance,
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
            // Same semantic version: build-digest differences alone are never upgrades;
            // only offer rebinding when the current reference is actually unavailable.
            else -> !io.github.psd2live.core.modifier.ModifierPluginCatalog.available(instance, store)
        }
    }
}
