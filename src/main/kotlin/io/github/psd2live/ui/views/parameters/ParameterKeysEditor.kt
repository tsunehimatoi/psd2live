/** Parameter key-stop editor with adaptive snap-step presets, undo/redo, and even distribution. */
package io.github.psd2live.ui.views
import io.github.psd2live.document.ParameterKind

import androidx.compose.foundation.layout.*
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconRedo
import io.github.psd2live.ui.components.IconUndo
import io.github.psd2live.ui.parameterKeyMarks
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.EPS_SPAN
import io.github.psd2live.rig.model.*
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

internal data class ParameterStepPreset(val value: Float, val label: String)

internal fun parseParameterStepInput(text: String): Float? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val slash = trimmed.indexOf('/')
    val parsed = if (slash > 0 && slash == trimmed.lastIndexOf('/') && slash < trimmed.lastIndex) {
        val num = trimmed.substring(0, slash).trim().toFloatOrNull()
        val den = trimmed.substring(slash + 1).trim().toFloatOrNull()
        if (num != null && den != null && den > 0f) num / den else null
    } else {
        trimmed.toFloatOrNull()
    }
    return parsed?.takeIf { it.isFinite() && it > 0f }
}

/**
 * Picks up to 4 practical snap-step presets tailored to `[min, max]`:
 * binary fractions (`1/8`, `1/4`, `1/2`, ...) for unit-scale ranges like `[-1, 1]` and `[0, 1]`,
 * clean angular divisors for `30°`/`60°`/`90°`/`180°`/`360°` spans, and a decimal ladder otherwise.
 */
internal fun adaptiveParameterStepPresets(min: Float, max: Float): List<ParameterStepPreset> {
    if (!min.isFinite() || !max.isFinite() || max <= min) {
        return listOf(
            ParameterStepPreset(0.125f, "1/8"),
            ParameterStepPreset(0.25f, "1/4"),
            ParameterStepPreset(0.5f, "1/2"),
            ParameterStepPreset(1f, "1"),
        )
    }
    val span = (max - min).toDouble()
    val halfSpan = span * 0.5
    fun approxInt(x: Double): Boolean = abs(x - round(x)) < 1e-4
    fun divides(total: Double, step: Double): Boolean = step > 0.0 && approxInt(total / step)
    fun decimal(value: Double): ParameterStepPreset = ParameterStepPreset(value.toFloat(), formatAxisValue(value.toFloat()))

    // Unit-scale ranges (e.g. [-1, 1], [0, 1], [0, 2], [0, 1.5]): 0.1 plus binary fractions 1/8, 1/4, 1/2 (, 1).
    if (span > 0.5 + 1e-4 && span <= 2.5 + 1e-4) {
        val unitPresets = listOf(
            ParameterStepPreset(0.1f, "0.1"),
            ParameterStepPreset(0.125f, "1/8"),
            ParameterStepPreset(0.25f, "1/4"),
            ParameterStepPreset(0.5f, "1/2"),
            ParameterStepPreset(1f, "1"),
        ).filter { it.value <= halfSpan + 1e-5 }
        if (unitPresets.isNotEmpty()) return unitPresets
    }

    // Angular / sexagesimal ranges (multiples of 30 such as [-30, 30], [-45, 45], [-90, 90], [0, 360], [-180, 180]).
    if (span >= 30.0 - 1e-4 && divides(span, 30.0)) {
        val exactAngular = when {
            abs(span - 30.0) < 1e-4 -> listOf(1.0, 5.0, 10.0, 15.0)
            abs(span - 60.0) < 1e-4 -> listOf(1.0, 5.0, 15.0, 30.0)
            abs(span - 90.0) < 1e-4 -> listOf(5.0, 15.0, 30.0, 45.0)
            abs(span - 180.0) < 1e-4 -> listOf(5.0, 15.0, 45.0, 90.0)
            abs(span - 360.0) < 1e-4 -> listOf(15.0, 30.0, 45.0, 90.0)
            else -> null
        }
        if (exactAngular != null) return exactAngular.map(::decimal)
    }

    // General decimal ladder for any other range ([-10, 10], [0, 100], [0, 5], [0, 0.5], custom ranges, etc.).
    val decade = 10.0.pow(floor(log10(span)))
    val mantissas = doubleArrayOf(1.0, 2.0, 2.5, 5.0)
    val rawCandidates = mutableListOf<Double>()
    for (scale in doubleArrayOf(decade * 0.01, decade * 0.1, decade)) {
        for (m in mantissas) {
            val s = m * scale
            if (s <= halfSpan + 1e-6 && s >= span / 40.0 - 1e-6 && (span < 0.002 || s >= 0.001 - 1e-6)) {
                rawCandidates += s
            }
        }
    }
    if (halfSpan >= 0.001 - 1e-6 && approxInt(halfSpan * 100.0)) {
        val cleanHalf = round(halfSpan * 100.0) / 100.0
        if (abs(cleanHalf - halfSpan) < 1e-5 && rawCandidates.none { abs(it - cleanHalf) < 1e-5 }) {
            rawCandidates += cleanHalf
        }
    }
    val candidates = rawCandidates
        .sorted()
        .fold(mutableListOf<Double>()) { acc, v ->
            if (acc.isEmpty() || abs(acc.last() - v) > 1e-6) acc.add(v)
            acc
        }
    if (candidates.size <= 4) {
        return (if (candidates.isNotEmpty()) candidates else listOf(halfSpan)).map(::decimal)
    }

    val targets = doubleArrayOf(span / 2.0, span / 4.0, span / 10.0, span / 20.0)
    val chosen = linkedSetOf<Double>()
    for (target in targets) {
        val spaced = candidates.filter { cand ->
            cand !in chosen && chosen.all { prev -> maxOf(prev / cand, cand / prev) >= 1.5 - 1e-4 }
        }
        val pool = spaced.ifEmpty { candidates.filter { it !in chosen } }
        val best = pool.minByOrNull { cand ->
            val logDist = abs(ln(cand / target))
            val divSpanBonus = if (divides(span, cand)) -0.18 else 0.0
            val divEndBonus = if (divides(min.toDouble(), cand) && divides(max.toDouble(), cand)) -0.12 else 0.0
            logDist + divSpanBonus + divEndBonus
        }
        if (best != null) chosen += best
    }
    return chosen.sorted().map(::decimal)
}

/** Parameter stops. Shapes are captured later, by deforming a component at one of these values. */
@Composable
internal fun ParameterKeysEditor(
    parameter: Parameter,
    model: PuppetModel,
    enabled: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onRange: (Float, Float, Float) -> Unit,
    onEdit: (JsonObject) -> Boolean,
) {
    val keys = remember(model, parameter.id, parameter.keys, parameter.kind) {
        val marks = model.parameterKeyMarks()[parameter.id]
        if (parameter.kind == ParameterKind.BLEND_SHAPE) marks?.blendKeys.orEmpty() else marks?.gridKeys.orEmpty()
    }
    var selected by remember(parameter.id) { mutableStateOf<Float?>(null) }
    var snapStep by remember(parameter.id) { mutableStateOf<Float?>(null) }
    var stepDraft by remember(parameter.id) { mutableStateOf("") }
    val presetSteps = remember(parameter.min, parameter.max) {
        adaptiveParameterStepPresets(parameter.min, parameter.max)
    }
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val writable = enabled
    LaunchedEffect(keys) {
        if (selected !in keys) selected = keys.minByOrNull { abs(it - (selected ?: parameter.default)) }
    }
    LaunchedEffect(parameter.min, parameter.max) {
        val current = snapStep
        if (current != null && parameter.max > parameter.min && current >= (parameter.max - parameter.min) - EPS_SPAN) {
            snapStep = null
            stepDraft = ""
        }
    }
    fun edit(action: String, values: List<Float>, from: Float? = null): Boolean = onEdit(buildJsonObject {
        put("op", "parameter_keys")
        put("parameter", parameter.id.raw)
        put("action", action)
        put("values", JsonArray(values.map(::JsonPrimitive)))
        from?.let { put("from", it) }
    })
    fun place(value: Float): Float = snapParameterValue(value, parameter.min, parameter.max, snapStep)
    fun applyStep(value: Float?) {
        snapStep = value?.takeIf { it.isFinite() && it > 0f }
        stepDraft = snapStep?.let(::formatAxisValue).orEmpty()
    }
    fun commitStepDraft() {
        applyStep(parseParameterStepInput(stepDraft))
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr("parameters.axisTitle"), style = typography.caption, color = colors.textMuted)
            Text(tr("parameters.keyCount", keys.size), style = typography.caption.copy(fontSize = 10.sp), color = colors.textDisabled)
            Spacer(Modifier.weight(1f))
            CompactIconButton(onUndo, enabled = writable && canUndo, tooltip = tr("parameters.undoPointEdit"), size = 18.dp) {
                IconUndo(modifier = Modifier.size(11.dp), tint = if (writable && canUndo) colors.textPrimary else colors.textDisabled)
            }
            CompactIconButton(onRedo, enabled = writable && canRedo, tooltip = tr("parameters.redoPointEdit"), size = 18.dp) {
                IconRedo(modifier = Modifier.size(11.dp), tint = if (writable && canRedo) colors.textPrimary else colors.textDisabled)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr("parameters.step"), style = typography.caption, color = colors.textMuted)
            for (preset in presetSteps) {
                val active = snapStep != null && abs(snapStep!! - preset.value) < 1e-5f
                CompactButton(
                    preset.label,
                    { applyStep(if (active) null else preset.value) },
                    enabled = writable,
                    isPrimary = active,
                    height = 18.dp,
                )
            }
            CompactTextField(
                stepDraft,
                { stepDraft = it },
                modifier = Modifier.width(48.dp),
                enabled = writable,
                isMono = true,
                height = 18.dp,
                onCommit = { commitStepDraft() },
                onEditEnd = { commitStepDraft() },
                onFocusLost = { commitStepDraft() },
                selectAllOnFocus = true,
                endEditOnSettle = false,
            )
            Spacer(Modifier.weight(1f))
            CompactButton(
                tr("parameters.distribute"),
                {
                    val next = evenlyDistributedKeys(parameter.min, parameter.max, keys.size.coerceAtLeast(2))
                    if (next.isNotEmpty() && edit("set", next)) selected = selected?.let { place(it) }
                },
                enabled = writable && parameter.max > parameter.min && keys.size >= 2,
                height = 18.dp,
            )
        }
        ParameterKeyAxis(
            keys, parameter.min, parameter.max, parameter.default, selected, writable, snapStep,
            onSelect = { selected = it },
            onAdd = { value ->
                val snapped = place(value)
                if (snapped.isFinite() && snapped in parameter.min..parameter.max && keys.none { abs(it - snapped) < EPS_SPAN }) {
                    if (edit("add", listOf(snapped))) selected = snapped
                }
            },
            onMove = { from, to ->
                val snapped = place(to)
                if (edit("move", listOf(snapped), from)) selected = snapped
            },
            onDelete = { edit("delete", listOf(it)) },
            onRange = onRange,
        )
        Text(
            tr(if (parameter.kind == ParameterKind.BLEND_SHAPE) "parameters.blendAxisHelp" else "parameters.axisHelp"),
            style = typography.caption.copy(fontSize = 10.sp),
            color = colors.textDisabled,
        )
    }
}
