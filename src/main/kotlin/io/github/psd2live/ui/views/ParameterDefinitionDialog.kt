package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.psd2live.core.ParameterKeyEdits
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.componentsForParameter
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.ModalPanel
import io.github.psd2live.ui.components.ModalTone
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.InlineEditorRegions
import io.github.psd2live.ui.components.LocalInlineEditorRegions
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import io.github.psd2live.rig.edit.freshParameterId
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.edit.withParameterRenamed
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.document.ParameterKind

/** The state a definition dialog opens in: editing the parameter, duplicating it, or confirming its deletion. */
internal enum class ParameterDefinitionInitialAction { PROPERTIES, COPY, DELETE }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterDefinitionDialog(
    parameter: Parameter?,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    parentGroupId: String? = null,
    lockValue: Float? = null,
    initialAction: ParameterDefinitionInitialAction = ParameterDefinitionInitialAction.PROPERTIES,
    onDismiss: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val focusManager = LocalFocusManager.current
    val previewModel = remember { state.previewModel }
    val baseModel = remember { previewModel?.rig?.puppet }
    val effectParamIds = remember(previewModel) { previewModel?.let(RigIrCompiler::effectParameterIds).orEmpty() }
    val expectedState = remember { viewModel.currentWorkspaceState() }
    val copiesOnOpen = parameter != null && initialAction == ParameterDefinitionInitialAction.COPY
    var copying by remember { mutableStateOf(copiesOnOpen) }
    val creating = parameter == null || copying
    val isGeneratedLocked = remember(creating, parameter, state.rigEdits.modifierStack, previewModel) {
        !creating && parameter != null && state.rigEdits.modifierStack != null &&
            previewModel?.authored?.rig?.puppet?.parameters?.none { it.id == parameter.id } == true
    }
    val hasExistingBindings = remember(creating, parameter, baseModel) {
        !creating && parameter != null && baseModel != null &&
            baseModel.componentsForParameter(parameter.id).isNotEmpty()
    }
    val canChangeKind = creating || (!isGeneratedLocked && !hasExistingBindings)
    var id by remember { mutableStateOf(when {
        copiesOnOpen -> baseModel?.freshParameterId()?.raw.orEmpty()
        else -> parameter?.id?.raw ?: baseModel?.freshParameterId()?.raw.orEmpty()
    }) }
    var name by remember { mutableStateOf(when {
        copiesOnOpen -> tr("parameters.copyName", parameter.name)
        else -> parameter?.name ?: tr("parameters.newName")
    }) }
    var min by remember { mutableStateOf((parameter?.min ?: -1f).toString()) }
    var default by remember { mutableStateOf((parameter?.default ?: 0f).toString()) }
    var max by remember { mutableStateOf((parameter?.max ?: 1f).toString()) }
    var kind by remember { mutableStateOf(parameter?.kind ?: ParameterKind.NORMAL) }
    var repeat by remember { mutableStateOf(parameter?.repeat ?: false) }
    val repeatBlockedByRole = id.trim() in effectParamIds
    val canChangeRepeat = !isGeneratedLocked && !repeatBlockedByRole
    var deleting by remember { mutableStateOf(parameter != null && initialAction == ParameterDefinitionInitialAction.DELETE) }
    var failure by remember { mutableStateOf<String?>(null) }
    var keyEdits by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var undone by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    val low = min.toFloatOrNull()
    val neutral = default.toFloatOrNull()
    val high = max.toFloatOrNull()
    val blendRangeMissingZero = kind == ParameterKind.BLEND_SHAPE && low != null && high != null &&
        low.isFinite() && high.isFinite() && low < high && 0f !in low..high
    val valid = id.isNotBlank() && name.isNotBlank() &&
        (!creating || baseModel?.parameters.orEmpty().none { it.id.raw == id.trim() }) &&
        low != null && neutral != null && high != null && low.isFinite() && neutral.isFinite() && high.isFinite() &&
        low < high && neutral in low..high && !blendRangeMissingZero
    val normalizedKeyEdits = keyEdits.map { JsonObject(it + ("parameter" to JsonPrimitive(id.trim()))) }
    val staged = remember(baseModel, id, name, low, neutral, high, valid, keyEdits, creating, kind, repeat) {
        runCatching {
            check(valid)
            val base = requireNotNull(baseModel)
            val paramId = ParameterId(id.trim())
            val definition = if (creating) base.withParameterCreated(paramId, name.trim(), kind)
            else base.withParameterRenamed(paramId, name.trim())
            val ranged = definition.withParameterRange(paramId, low, neutral, high).let { m ->
                m.copy(parameters = m.parameters.map { p ->
                    if (p.id == paramId) {
                        val seededKeys = if (kind == ParameterKind.BLEND_SHAPE && p.keys.isNullOrEmpty()) {
                            listOf(0f, if (high > 0f) high else low).distinct().sorted()
                        } else p.keys
                        p.copy(kind = kind, repeat = repeat && !repeatBlockedByRole, keys = seededKeys)
                    } else p
                })
            }
            normalizedKeyEdits.fold(ranged, ParameterKeyEdits::apply)
        }
    }
    val fallback = remember(baseModel, parameter?.id, keyEdits) {
        val base = baseModel ?: return@remember null
        val existing = parameter ?: return@remember null
        if (keyEdits.isEmpty()) base else runCatching {
            keyEdits.map { JsonObject(it + ("parameter" to JsonPrimitive(existing.id.raw))) }
                .fold(base, ParameterKeyEdits::apply)
        }.getOrNull() ?: base
    }
    val draftModel = staged.getOrNull()
    val axisModel = draftModel ?: if (creating) null else fallback
    val axisParameter = when {
        draftModel != null -> draftModel.parameters.find { it.id.raw == id.trim() }
        else -> axisModel?.parameters?.find { it.id == parameter?.id }
    }
    val busy = state.canvasEditBusy
    // The footer's Copy button and a menu row that duplicates the parameter enter the same state: a fresh ID and
    // the source name, leaving bindings and forms behind (the dialog's copy flow).
    fun startCopy() {
        val source = parameter ?: return
        copying = true
        deleting = false
        keyEdits = emptyList()
        undone = emptyList()
        failure = null
        id = baseModel?.freshParameterId()?.raw.orEmpty()
        name = tr("parameters.copyName", source.name)
    }
    fun submit(action: String) {
        // Flush any open inline editors before reading dialog state.
        focusManager.clearFocus(force = true)
        failure = null
        viewModel.saveParameterDefinition(
            action,
            id.trim(),
            name.trim(),
            low ?: 0f,
            neutral ?: 0f,
            high ?: 1f,
            parameterKind = kind,
            repeat = repeat && !repeatBlockedByRole,
            keyEdits = if (action == "delete") emptyList() else normalizedKeyEdits,
            expectedState = expectedState,
            parentGroupId = if (creating) parentGroupId else null,
        ) { if (it == null) onDismiss() else failure = it }
    }
    val editorRegions = remember { InlineEditorRegions() }
    val focusState = rememberUpdatedState(focusManager)
    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        CompositionLocalProvider(LocalInlineEditorRegions provides editorRegions) {
            ModalPanel(
                modifier = Modifier
                    .width(440.dp)
                    .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) {
                        editorRegions.pressedInside = false
                    }
                    .onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Final) {
                        if (!editorRegions.pressedInside) focusState.value.clearFocus(force = true)
                    },
                title = tr(when {
                    deleting -> "parameters.delete"
                    copying -> "parameters.duplicate"
                    parameter == null -> "parameters.create"
                    else -> "parameters.properties"
                }),
                tone = if (deleting) ModalTone.WARNING else ModalTone.NONE,
                onDismiss = { if (deleting) deleting = false else onDismiss() },
                dismissible = !busy,
                scrollable = false,
                bodySpacing = 8.dp,
                footerStart = {
                    if (!creating && !deleting) {
                        CompactButton(tr("parameters.delete"), { deleting = true }, enabled = !busy, danger = true)
                        CompactButton(tr("parameters.copy"), { startCopy() }, enabled = !busy)
                    }
                },
                footer = {
                    CompactButton(tr("parameters.cancel"), { if (deleting) deleting = false else onDismiss() }, enabled = !busy)
                    CompactButton(
                        tr(if (deleting) "parameters.delete" else "parameters.save"),
                        { submit(if (deleting) "delete" else if (creating) "create" else "update") },
                        enabled = !busy && (deleting || (valid && staged.isSuccess)),
                        isPrimary = !deleting,
                        danger = deleting,
                    )
                },
            ) {
                if (deleting) {
                    Text(
                        tr("parameters.deleteWarning", parameter?.name.orEmpty()),
                        style = typography.body,
                        color = colors.textPrimary,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DefinitionField("ID", id, creating && !busy) { id = it }
                        DefinitionField(tr("parameters.fieldName"), name, !busy) { name = it }
                    }
                    if (parameter != null && !copying) {
                        // Locking pins the preview value only; it is not part of the definition.
                        CompactCheckbox(
                            checked = parameter.id in state.lockedParameters,
                            onCheckedChange = { viewModel.toggleParameterLock(parameter.id, lockValue) },
                            label = tr("parameters.lock"),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompactButton(tr("parameters.kindNormal"), {
                            if (kind != ParameterKind.NORMAL) {
                                kind = ParameterKind.NORMAL
                                keyEdits = emptyList()
                                undone = emptyList()
                                failure = null
                            }
                        }, enabled = !busy && canChangeKind, isPrimary = kind == ParameterKind.NORMAL, height = 22.dp)
                        CompactButton(tr("parameters.kindBlend"), {
                            if (kind != ParameterKind.BLEND_SHAPE) {
                                kind = ParameterKind.BLEND_SHAPE
                                keyEdits = emptyList()
                                undone = emptyList()
                                failure = null
                                if ((low == -1f && high == 1f && neutral == 0f) ||
                                    (low != null && high != null && 0f !in low..high)
                                ) {
                                    min = "0"
                                    default = "0"
                                    max = "1"
                                }
                            }
                        }, enabled = !busy && canChangeKind, isPrimary = kind == ParameterKind.BLEND_SHAPE, height = 22.dp)
                    }
                    if (!canChangeKind && !creating) {
                        Text(tr("parameters.kindLockedHint"), style = typography.caption, color = colors.textMuted)
                    }
                    // Part of the definition: the value wraps, and motions may key it turns past its range.
                    CompactCheckbox(
                        checked = repeat && !repeatBlockedByRole,
                        onCheckedChange = { repeat = it },
                        label = tr("parameters.repeat"),
                        enabled = !busy && canChangeRepeat,
                    )
                    if (repeatBlockedByRole) {
                        Text(tr("parameters.repeatRoleBlockedHint"), style = typography.caption, color = colors.textMuted)
                    } else if (repeat) {
                        // A target that cannot carry the setting drops it on export: the hint warns then.
                        val carried = baseModel?.runtimeTarget?.supports(io.github.psd2live.document.RuntimeFeature.ParameterRepeat) != false
                        Text(tr("parameters.repeatHint"), style = typography.caption, color = if (carried) colors.textMuted else colors.warning)
                    }
                    if (copying) {
                        Text(tr("parameters.duplicateHint"), style = typography.caption, color = colors.textMuted)
                    }
                    if (blendRangeMissingZero) {
                        Text(tr("parameters.blendRangeRequiresZero"), style = typography.caption, color = colors.error)
                    } else if (!valid) {
                        Text(tr("parameters.invalidDefinition"), style = typography.caption, color = colors.error)
                    }
                    if (axisModel != null && axisParameter != null) {
                        ParameterKeysEditor(
                            parameter = axisParameter,
                            model = axisModel,
                            enabled = !busy && valid && staged.isSuccess,
                            canUndo = keyEdits.isNotEmpty(),
                            canRedo = undone.isNotEmpty(),
                            onUndo = {
                                if (keyEdits.isNotEmpty()) {
                                    undone = undone + keyEdits.last()
                                    keyEdits = keyEdits.dropLast(1)
                                    failure = null
                                }
                            },
                            onRedo = {
                                if (undone.isNotEmpty()) {
                                    keyEdits = keyEdits + undone.last()
                                    undone = undone.dropLast(1)
                                    failure = null
                                }
                            },
                            onRange = { nextMin, nextDefault, nextMax ->
                                min = formatAxisValue(nextMin)
                                default = formatAxisValue(nextDefault)
                                max = formatAxisValue(nextMax)
                            },
                        ) { command ->
                            try {
                                require(keyEdits.size < 127) { tr("parameters.axisEditLimit") }
                                val next = ParameterKeyEdits.apply(draftModel ?: axisModel, command)
                                if (next === (draftModel ?: axisModel)) return@ParameterKeysEditor false
                                keyEdits = keyEdits + command
                                undone = emptyList()
                                failure = null
                                true
                            } catch (error: IllegalArgumentException) {
                                failure = error.message
                                false
                            } catch (error: IllegalStateException) {
                                failure = error.message
                                false
                            }
                        }
                    }
                    if (valid && staged.isFailure) {
                        Text(staged.exceptionOrNull()?.message.orEmpty(), style = typography.caption, color = colors.error)
                    }
                }
                failure?.let { Text(it, style = typography.caption, color = colors.error) }
            }
        }
    }
}

@Composable
private fun RowScope.DefinitionField(label: String, value: String, enabled: Boolean, onValue: (String) -> Unit) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = typography.caption, color = colors.textMuted)
        CompactTextField(value, onValue, modifier = Modifier.fillMaxWidth(), enabled = enabled, height = 22.dp)
    }
}
