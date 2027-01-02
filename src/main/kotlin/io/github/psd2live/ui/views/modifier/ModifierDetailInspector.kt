/** Renders modifier detail inspection sections: info tab, dependencies, source values, contributions, and numeric inputs. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.core.Physics3Json
import io.github.psd2live.core.modifier.BendAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierPluginCatalog
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ModifierPluginVersionRange
import io.github.psd2live.core.modifier.PluginDevArtifactStore
import io.github.psd2live.core.modifier.RigLegacyBindings
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigSourceModifiers
import io.github.psd2live.core.modifier.capability
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactDropdownRow
import io.github.psd2live.ui.components.CompactFieldHint
import io.github.psd2live.ui.components.CompactFormRow
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.CompactToggleRow
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.ModifierConflict
import io.github.psd2live.ui.state.ModifierConflictAnalysis
import io.github.psd2live.ui.state.ModifierConflictSeverity
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import java.util.concurrent.CancellationException
import kotlin.math.round
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private fun formatVersionRange(range: ModifierPluginVersionRange): String = when {
    range.exact != null -> "= ${range.exact}"
    range.minimum != null && range.maximum != null -> ">= ${range.minimum}, < ${range.maximum}"
    range.minimum != null -> ">= ${range.minimum}"
    range.maximum != null -> "< ${range.maximum}"
    else -> "*"
}

@Composable
internal fun ModifierInfoTab(
    instance: RigModifierInstance,
    stack: RigModifierStack,
    reports: Map<String, JsonObject>,
    report: JsonObject?,
    status: String,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val pluginRevision by ModifierPluginStore.shared.revision.collectAsState()
    val (installedPlugin, algorithm, resolution) = remember(
        instance.id,
        instance.type,
        instance.version,
        instance.plugin,
        pluginRevision,
    ) {
        val store = ModifierPluginStore.shared
        val packages = store.runnablePackages()
        val devArtifact = instance.plugin?.let(PluginDevArtifactStore::resolve)
        val installed = instance.plugin?.let { ref -> packages.firstOrNull { it.reference == ref } }
            ?: ModifierPluginCatalog.algorithm(instance.type, instance.version, store)?.first
            ?: ModifierPluginCatalog.algorithm(instance.type, store = store)?.first
        val alg = (installed?.manifest ?: devArtifact?.manifest)?.algorithms?.firstOrNull {
            it.version == instance.version && (it.type == instance.type || instance.type in it.aliases)
        } ?: ModifierPluginCatalog.algorithm(instance.type, instance.version, store)?.second
            ?: ModifierPluginCatalog.algorithm(instance.type, store = store)?.second
        val res = (instance.plugin ?: installed?.reference)?.let { store.resolution(it) }
        Triple(installed, alg, res)
    }

    val pluginId = instance.plugin?.id ?: installedPlugin?.reference?.id
    val pluginVersion = instance.plugin?.version ?: installedPlugin?.reference?.version
    val isBuiltin = pluginId == null || pluginId.startsWith("builtin.")
    val isEmbedded = remember(instance.plugin, pluginRevision) {
        instance.plugin?.let { ModifierPluginStore.shared.resolveEmbeddedPlugin(it)?.isRunnable == true } == true
    }
    val description = modifierDescription(instance.type, instance.config["id"]?.jsonPrimitive?.contentOrNull)

    RememberedModifierSection(
        stateKey = "${instance.id}:info:plugin",
        title = tr("modifier.info.plugin"),
        defaultExpanded = true,
    ) {
        CompactFormRow(tr("modifier.info.status")) {
            ModifierStatusBadge(status)
        }
        CompactFormRow(tr("modifier.info.source")) {
            Text(
                text = tr(
                    when {
                        isEmbedded -> "modifier.info.source.embedded"
                        isBuiltin -> "modifier.info.source.builtin"
                        else -> "modifier.info.source.external"
                    },
                ),
                style = typography.caption,
                color = colors.textPrimary,
            )
        }
        if (installedPlugin != null && !isBuiltin) {
            CompactFormRow(tr("modifier.info.plugin")) {
                Text(
                    text = installedPlugin.manifest.name,
                    style = typography.caption,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (pluginId != null) {
            CompactFormRow(tr("modifier.info.pluginId")) {
                Text(
                    text = pluginId,
                    style = typography.caption,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (pluginVersion != null) {
            CompactFormRow(tr("modifier.info.pluginVersion")) {
                Text(
                    text = pluginVersion,
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        CompactFormRow(tr("modifier.info.algorithmVersion")) {
            Text(
                text = "v${instance.version}",
                style = typography.caption,
                color = colors.textPrimary,
            )
        }
        if (description != null) {
            CompactFieldHint(description)
        }
    }

    val pluginDeps = installedPlugin?.manifest?.dependencies.orEmpty()
    val missingDeps = report?.get("missing_dependencies")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val requires = algorithm?.requires.orEmpty()
    val provides = algorithm?.provides.orEmpty()
    val resolutionIssues = resolution?.issues.orEmpty()

    RememberedModifierSection(
        stateKey = "${instance.id}:info:dependencies",
        title = tr("modifier.info.dependencies"),
        defaultExpanded = true,
    ) {
        for (dep in pluginDeps) {
            CompactFormRow(dep.id) {
                Text(
                    text = formatVersionRange(dep.version),
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        for (issue in resolutionIssues) {
            CompactFieldHint(issue, warning = true)
        }
        if (requires.isNotEmpty()) {
            CompactFormRow(tr("modifier.info.requires")) {
                Text(
                    text = requires.joinToString(),
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        if (provides.isNotEmpty()) {
            CompactFormRow(tr("modifier.info.provides")) {
                Text(
                    text = provides.joinToString(),
                    style = typography.caption,
                    color = colors.textMuted,
                )
            }
        }
        if (missingDeps.isNotEmpty()) {
            CompactFieldHint(tr("modifier.dependencies", missingDeps.joinToString()), warning = true)
        }
        if (pluginDeps.isEmpty() && requires.isEmpty() && provides.isEmpty() && missingDeps.isEmpty() && resolutionIssues.isEmpty()) {
            Text(
                text = tr("modifier.info.noDependencies"),
                style = typography.caption,
                color = colors.textMuted,
            )
        }
    }

    val stackConflict = remember(stack, reports, instance.id) {
        ModifierConflictAnalysis.stackConflicts(stack, reports)[instance.id] ?: ModifierConflict.NONE
    }
    val declaredConflicts = installedPlugin?.manifest?.conflicts.orEmpty()
    val overrideIssues = report?.get("override_issues")?.jsonArray.orEmpty().mapNotNull {
        it.jsonObject["message"]?.jsonPrimitive?.contentOrNull ?: it.jsonObject["kind"]?.jsonPrimitive?.contentOrNull
    }

    RememberedModifierSection(
        stateKey = "${instance.id}:info:conflicts",
        title = tr("modifier.info.conflicts"),
        defaultExpanded = true,
    ) {
        if (stackConflict.severity != ModifierConflictSeverity.NONE) {
            val conflictText = stackConflict.messageKey?.let { tr(it) } ?: tr("modifier.status.$status")
            Text(
                text = conflictText,
                style = typography.caption,
                color = if (stackConflict.severity == ModifierConflictSeverity.HARD) colors.error else colors.warning,
            )
        }
        for (conflict in declaredConflicts) {
            CompactFormRow(conflict.id) {
                Text(
                    text = formatVersionRange(conflict.version),
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        for (issue in overrideIssues) {
            CompactFieldHint(issue, warning = true)
        }
        if (stackConflict.severity == ModifierConflictSeverity.NONE && declaredConflicts.isEmpty() && overrideIssues.isEmpty()) {
            Text(
                text = tr("modifier.info.noConflicts"),
                style = typography.caption,
                color = colors.textMuted,
            )
        }
    }
}

@Composable
internal fun ModifierDependencies(instance: RigModifierInstance, stack: RigModifierStack, enabled: Boolean, vm: PSD2LiveViewModel) {
    val spec = RigLegacyBindings.find(instance.type) ?: return
    val capabilities = stack.appliedCapabilities + stack.instances.take(stack.index(instance.id)).map { it.capability() }
    val providers = try {
        RigLegacyBindings.providers(instance)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return
    }
    for ((type, selected) in providers) {
        val candidates = capabilities.filter { cap -> RigModifierAlgorithms.registry.provides(cap, type) && cap.id != null && instance.targets.all { it in cap.targets } &&
            (type == RigSourceModifiers.SCAFFOLD || cap.config["scaffold"] == instance.config["scaffold"]) }
        val ids = (listOf(selected) + candidates.mapNotNull { it.id }).distinct()
        CompactDropdownRow(
            label = modifierName(type),
            options = ids,
            selected = selected,
            onSelected = { next ->
                if (next != selected) {
                    val field = when (type) { RigSourceModifiers.SCAFFOLD -> "scaffold"; spec.module?.base -> "base"; else -> "dependencies" }
                    val value = if (field == "dependencies") JsonObject(instance.config[field]?.jsonObject.orEmpty() + (type to JsonPrimitive(next))) else JsonPrimitive(next)
                    vm.editModifier("modifier_update", buildJsonObject { put("id", instance.id); put("type", instance.type); put("config", JsonObject(instance.config + (field to value))) })
                }
            },
            itemLabel = { id ->
                if (candidates.none { it.id == id }) tr("modifier.provider.missing", id) else stack.instances.firstOrNull { it.id == id }?.let { provider ->
                    provider.config["name"]?.jsonPrimitive?.contentOrNull ?: "${modifierName(provider.type)} · ${stack.index(id) + 1}"
                } ?: modifierName(type)
            },
            enabled = enabled,
            itemEnabled = { id -> candidates.any { it.id == id } },
            height = 20.dp,
        )
    }
}

@Composable
internal fun ModifierModulePhysicsValues(instance: RigModifierInstance, report: JsonObject?, state: PSD2LiveState, enabled: Boolean, vm: PSD2LiveViewModel) {
    val hasPhysics = RigLegacyBindings.find(instance.type)?.hasPhysics == true ||
        instance.type in setOf(RigSourceModifiers.EYE, RigSourceModifiers.BROW, RigSourceModifiers.BODY, RigSourceModifiers.HAIR)
    if (!hasPhysics || report?.get("status")?.jsonPrimitive?.content != "active") return
    val rig = state.previewModel?.rig?.modifierOutput ?: return
    val groups = rig.physics.groups.associateBy { it.id }
    val candidates = report.getValue("contributions").jsonArray.mapNotNull { raw ->
        val item = raw.jsonObject
        val slot = item["physics_slot"]?.jsonPrimitive?.content ?: return@mapNotNull null
        val group = groups[item.getValue("id").jsonPrimitive.content] ?: return@mapNotNull null
        slot to group
    }
    RememberedModifierSection(
        stateKey = "${instance.id}:modulePhysics",
        title = tr("swing.physics"),
        defaultExpanded = false,
        summary = tr("modifier.count", candidates.size),
    ) {
        candidates.forEach { (slot, actual) ->
            RememberedModifierSection(
                stateKey = "${instance.id}:modulePhysics:$slot",
                title = actual.name,
                defaultExpanded = true,
                level = 1,
            ) {
                ModifierNativeValues("physics", Physics3Json.setting(actual).toJson(), state, enabled, vm,
                    editName = actual.id == instance.outputId("physics:$slot"), instanceId = "${instance.id}:physics:$slot") { next, expected, done ->
                    val overrides = JsonObject(instance.config["physics"]?.jsonObject.orEmpty() + (slot to next))
                    vm.editModifier("modifier_update", buildJsonObject { put("id", instance.id); put("type", instance.type)
                        put("config", JsonObject(instance.config + ("physics" to overrides))) }, expected, done)
                }
            }
        }
    }
}

@Composable
internal fun ModifierSourceValues(
    instance: RigModifierInstance,
    state: PSD2LiveState,
    enabled: Boolean,
    vm: PSD2LiveViewModel,
    onUpdateCode: (RigModifierInstance) -> Unit,
) {
    if (instance.plugin?.let { !it.id.startsWith("builtin.") } == true) {
        RememberedModifierSection(
            stateKey = "${instance.id}:plugin",
            title = modifierName(instance.type),
            defaultExpanded = true,
        ) {
            ModifierPluginValues(instance, enabled, vm)
            Spacer(Modifier.height(6.dp))
            CompactButton(
                text = tr("modifier.plugin.updateCode"),
                onClick = { onUpdateCode(instance) },
                enabled = enabled,
                height = 22.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }
    if (instance.type == BendAlgorithmPlugin.TYPE) {
        RememberedModifierSection(stateKey = "${instance.id}:geometry", title = modifierName(instance.type), defaultExpanded = true) {
            ModifierPluginValues(instance, enabled, vm)
        }
        return
    }
    if (instance.type == RigSourceModifiers.SCAFFOLD) {
        RememberedModifierSection(
            stateKey = "${instance.id}:scaffold",
            title = tr("modifier.scaffold"),
            defaultExpanded = true,
        ) {
            CompactToggleRow(
                label = tr("model.deformer.featureDisplacement"),
                checked = instance.config["featureDisplacement"]?.jsonPrimitive?.booleanOrNull == true,
                onCheckedChange = { value ->
                    vm.editModifier("modifier_update", buildJsonObject {
                        put("id", instance.id); put("type", instance.type)
                        put("config", JsonObject(instance.config + ("featureDisplacement" to JsonPrimitive(value))))
                    })
                },
                labelWidth = 110.dp,
                enabled = enabled,
            )
            for ((key, label) in listOf("frontHairSway" to "modifier.frontHairSway", "backHairSway" to "modifier.backHairSway")) {
                CompactToggleRow(
                    label = tr(label),
                    checked = instance.config[key]?.jsonPrimitive?.booleanOrNull != false,
                    onCheckedChange = { value ->
                        vm.editModifier("modifier_update", buildJsonObject {
                            put("id", instance.id); put("type", instance.type)
                            put("config", JsonObject(instance.config + (key to JsonPrimitive(value))))
                        })
                    },
                    labelWidth = 110.dp,
                    enabled = enabled,
                )
            }
        }
        return
    }
    if (instance.type in setOf(RigSourceModifiers.EYE, RigSourceModifiers.BROW, RigSourceModifiers.MOUTH, RigSourceModifiers.FACE, RigSourceModifiers.BODY, RigSourceModifiers.HAIR)) {
        ModifierPartValues(instance, state, enabled, vm)
        return
    }
    if (RigLegacyBindings.find(instance.type) != null) {
        RememberedModifierSection(
            stateKey = "${instance.id}:binding",
            title = modifierName(instance.type),
            defaultExpanded = true,
        ) {
            ModifierBindingValues(instance, enabled, vm) { config ->
                WorkspaceDocumentOperation("modifier_update", buildJsonObject {
                    put("id", instance.id); put("type", instance.type); put("config", config)
                })
            }
            if (instance.type == "mouth/fitted") ClosedMouthVisibilitySection(instance, state, enabled, vm) { config, expected, done ->
                vm.editModifier("modifier_update", buildJsonObject { put("id", instance.id); put("type", instance.type); put("config", config) }, expected, done)
            }
        }
    }
}

@Composable
internal fun ModifierBehaviorPreview(type: String, version: Int? = null) {
    val algorithm = remember(type, version) {
        (version?.let { ModifierPluginCatalog.algorithm(type, it) } ?: ModifierPluginCatalog.algorithm(type))?.second
    } ?: return
    if (algorithm.creates.isEmpty() && algorithm.modifies.isEmpty()) return
    val colors = LocalToolColors.current
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (algorithm.creates.isNotEmpty()) {
            Text(tr("modifier.behavior.creates", algorithm.creates.joinToString()), color = colors.textMuted,
                style = LocalToolTypography.current.caption)
        }
        if (algorithm.modifies.isNotEmpty()) {
            Text(tr("modifier.behavior.modifies", algorithm.modifies.joinToString()), color = colors.textMuted,
                style = LocalToolTypography.current.caption)
        }
    }
}

internal fun unit(unit: RigTuning.Unit): String = when (unit) {
    RigTuning.Unit.DEGREES -> "°"
    RigTuning.Unit.PERCENT -> "%"
    RigTuning.Unit.TORSO_LENGTHS -> tr("settings.unit.x")
    RigTuning.Unit.PIXELS -> tr("settings.unit.px")
}

/** Keep each continuous field local; submit its final value once against the state captured on press/focus. */
@Composable
internal fun ModifierNumber(label: String, value: Float, range: ClosedFloatingPointRange<Float>, unit: String, enabled: Boolean,
                           vm: PSD2LiveViewModel, integer: Boolean = false, commit: (Float, String?, (String?) -> Unit) -> Unit) {
    var draft by remember { mutableFloatStateOf(value) }
    var editing by remember { mutableStateOf(false) }
    val actualValue by rememberUpdatedState(value)
    var expected by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(value) { if (!editing) draft = value }
    val start = { if (!editing) { editing = true; expected = vm.modifierEditState() } }
    val finish = { if (editing) { editing = false; if (draft != value) commit(draft, expected) { if (!editing) draft = actualValue } } }
    CompactFormRow(label, spacing = Spacing.Gap) {
        CompactSlider(draft, { draft = if (integer) round(it) else it }, start, finish, valueRange = range, enabled = enabled, modifier = Modifier.weight(1f))
        CompactNumberSpinner(draft.toDouble(), { draft = if (integer) round(it).toFloat() else it.toFloat() }, min = range.start.toDouble(), max = range.endInclusive.toDouble(),
            decimals = if (integer || unit == "%") 0 else 2, unit = unit, enabled = enabled, height = 20.dp, modifier = Modifier.width(68.dp), onEditStart = start, onEditEnd = finish)
    }
}

@Composable
internal fun ModifierContributions(report: JsonObject, state: PSD2LiveState, vm: PSD2LiveViewModel) {
    val colors = LocalToolColors.current
    val reportId = report.getValue("id").jsonPrimitive.content
    val contentNames = remember(state.previewModel?.rig?.puppet) {
        ModifierContentNameIndex(state.previewModel?.rig?.puppet)
    }
    val groupedContributions = remember(report) {
        report.getValue("contributions").jsonArray.map { it.jsonObject }
            .groupBy { it.getValue("kind").jsonPrimitive.content }
    }
    for ((kind, items) in groupedContributions) {
        RememberedModifierSection(
            stateKey = "$reportId:contrib:$kind",
            title = tr("modifier.kind.$kind"),
            defaultExpanded = false,
            summary = tr("modifier.count", items.size),
        ) {
            items.forEach { item ->
                val id = item.getValue("id").jsonPrimitive.content
                val mask = item["mask"]?.jsonObject
                val target = mask?.getValue("target")?.jsonPrimitive?.content
                val label = if (mask != null) tr("modifier.relation.mask", item["name"]?.jsonPrimitive?.content ?: contentNames.nameOf("mesh", target!!))
                    else item["name"]?.jsonPrimitive?.content ?: contentNames.nameOf(kind, id)
                val present = if (mask != null) contentNames.exists("mesh", target!!)
                    else contentNames.exists(kind, id)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                    Text(tr("modifier.change.${item.getValue("change").jsonPrimitive.content}"), color = colors.textMuted, style = LocalToolTypography.current.caption)
                    if (present) CompactButton(label, { vm.locateModifierContent(if (mask != null) "mesh" else kind, target ?: id) }, height = 20.dp, modifier = Modifier.weight(1f))
                    else Text(label, color = colors.textPrimary, style = LocalToolTypography.current.caption, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (mask != null) Column(Modifier.fillMaxWidth().padding(start = Spacing.Margin), verticalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                    for (stage in listOf("before", "after")) {
                        val sources = mask.getValue(stage).jsonArray.map { it.jsonPrimitive.content }
                        Text(tr("modifier.relation.$stage") + if (mask.getValue(stage + "_inverted").jsonPrimitive.boolean) " · " + tr("inspector.invertMask") else "",
                            color = colors.textMuted, style = LocalToolTypography.current.caption)
                        if (sources.isEmpty()) Text(tr("modifier.relation.none"), color = colors.textMuted, style = LocalToolTypography.current.caption)
                        sources.forEach { source ->
                            if (state.previewModel?.rig?.puppet?.drawables?.any { it.id.raw == source } == true)
                                CompactButton(contentName(state, "mesh", source), { vm.locateModifierContent("mesh", source) }, height = 20.dp)
                            else Text(source, color = colors.textPrimary, style = LocalToolTypography.current.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
    val forms = report.getValue("owned_keyforms").jsonArray
    if (forms.isNotEmpty()) {
        RememberedModifierSection(
            stateKey = "$reportId:keyforms",
            title = tr("modifier.keyforms"),
            defaultExpanded = false,
            summary = tr("modifier.count", forms.size),
        ) {
            forms.forEach { element ->
                val form = element.jsonObject
                val kind = form.getValue("kind").jsonPrimitive.content
                val id = form.getValue("id").jsonPrimitive.content
                CompactButton("${form["object_name"]?.jsonPrimitive?.content ?: contentName(state, kind, id)} · ${form["parameter_name"]?.jsonPrimitive?.content ?: contentName(state, "parameter", form.getValue("parameter").jsonPrimitive.content)}" +
                    (form["key"]?.jsonObject?.let { key -> " · " + key.entries.joinToString { (parameter, value) -> contentName(state, "parameter", parameter) + ": " + value.jsonPrimitive.content } } ?: "") +
                    (form["channel"]?.let { channel ->
                        val name = when (val raw = channel.jsonPrimitive.content) { "draw_order" -> "drawOrder"; "multiply_color" -> "multiplyColor"; "screen_color" -> "screenColor"; else -> raw }
                        " · ${tr("keyform.channel.$name")}"
                    } ?: ""), { vm.locateModifierContent(kind, id) }, height = 20.dp, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    val overrideIssues = report.getValue("override_issues").jsonArray
    if (overrideIssues.isNotEmpty()) {
        ModifierCard {
            overrideIssues.forEach { raw ->
                val issue = raw.jsonObject
                Text(tr("modifier.override.${issue.getValue("kind").jsonPrimitive.content}", issue.getValue("target").jsonPrimitive.content), color = colors.warning, style = LocalToolTypography.current.caption)
            }
        }
    }
}
