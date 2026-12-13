package io.github.psd2live.ui.views

import io.github.psd2live.core.finish
import io.github.psd2live.core.idRenames
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.MotionTemplate
import io.github.psd2live.core.ParameterControlTarget
import io.github.psd2live.core.ParameterController
import io.github.psd2live.core.ParameterMotionRecording
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.ModalDialogFrame
import io.github.psd2live.ui.components.ModalTone
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.utils.NativeFilePicker
import kotlinx.coroutines.delay
import io.github.psd2live.rig.model.Parameter
import org.jetbrains.skia.Font as SkiaFont
import org.jetbrains.skia.FontEdging as SkiaFontEdging
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.PaintMode as SkiaPaintMode
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.TextLine as SkiaTextLine
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

internal object AnimationAuthoringDefaults {
	fun defaultControllerAxes(
		parameters: List<Parameter>,
		idRenames: Map<String, String> = emptyMap(),
	): Pair<List<ParameterControlTarget>, List<ParameterControlTarget>> {
		if (parameters.isEmpty()) return emptyList<ParameterControlTarget>() to emptyList()
		val byId = parameters.associateBy { it.id.raw }
		fun resolve(standard: String): Parameter? = (idRenames[standard] ?: standard).let(byId::get)
		fun targetOf(p: Parameter) = ParameterControlTarget(p.id.raw, p.min, p.default, p.max)

		val horizontal = resolve("ParamAngleX") ?: parameters.first()
		val vertical = resolve("ParamAngleY")?.takeIf { it.id != horizontal.id }
			?: parameters.firstOrNull { it.id != horizontal.id }
		return listOf(targetOf(horizontal)) to listOfNotNull(vertical?.let(::targetOf))
	}

	fun buildTemplateTargetMapping(
		template: MotionTemplate,
		parameters: List<Parameter>,
		idRenames: Map<String, String> = emptyMap(),
	): Map<String, String> {
		val ids = parameters.mapTo(HashSet()) { it.id.raw }
		return template.parameterIds.associateWith { src ->
			when {
				src in ids -> src
				idRenames[src] in ids -> idRenames.getValue(src)
				else -> parameters.firstOrNull()?.id?.raw ?: src
			}
		}
	}

	fun defaultLipSyncParameterId(
		parameters: List<Parameter>,
		idRenames: Map<String, String> = emptyMap(),
	): String? {
		val eligible = parameters.filter { !it.repeat && it.min < it.max }
		if (eligible.isEmpty()) return null
		val renamed = idRenames["ParamMouthOpenY"] ?: "ParamMouthOpenY"
		return eligible.firstOrNull { it.id.raw == renamed }?.id?.raw
			?: eligible.firstOrNull {
				it.id.raw.contains("mouth", ignoreCase = true) || it.name.contains("mouth", ignoreCase = true)
			}?.id?.raw
			?: eligible.first().id.raw
	}
}

@Composable
internal fun AnimationAuthoringDialogHost(state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	when (val modal = viewModel.animationAuthoringModal) {
		null -> Unit
		is PSD2LiveViewModel.AnimationAuthoringModal.ControllerRecorder ->
			ControllerRecorderDialog(state, viewModel) { viewModel.closeAnimationAuthoringModal() }
		is PSD2LiveViewModel.AnimationAuthoringModal.ApplyTemplate ->
			ApplyTemplateDialog(state, viewModel, modal.template, modal.fileName) { viewModel.closeAnimationAuthoringModal() }
		is PSD2LiveViewModel.AnimationAuthoringModal.BakePhysics ->
			BakePhysicsDialog(viewModel, modal.source) { viewModel.closeAnimationAuthoringModal() }
		is PSD2LiveViewModel.AnimationAuthoringModal.BakeLipSync ->
			BakeLipSyncDialog(state, viewModel) { viewModel.closeAnimationAuthoringModal() }
	}
}

@Composable
private fun ControllerRecorderDialog(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val parameters = state.previewModel?.rig?.puppet?.parameters.orEmpty()
	val paramById = remember(parameters) { parameters.associateBy { it.id.raw } }
	val initialAxes = remember(parameters, state.rigEdits.idRenames.parameters) {
		AnimationAuthoringDefaults.defaultControllerAxes(parameters, state.rigEdits.idRenames.parameters)
	}

	var horizontalTargets by remember { mutableStateOf(initialAxes.first) }
	var verticalTargets by remember { mutableStateOf(initialAxes.second) }
	val live = remember { ControllerPadLiveState() }
	var clipName by remember { mutableStateOf(tr("animation.controller.defaultTakeName")) }
	var fps by remember { mutableStateOf(30) }
	var recording by remember { mutableStateOf<ParameterMotionRecording?>(null) }
	var recordingStartNanos by remember { mutableStateOf(0L) }
	var errorText by remember { mutableStateOf<String?>(null) }
	var busy by remember { mutableStateOf(false) }
	val windowGpu = rememberWindowGpu()
	val compositedPad = windowGpu != null && windowGpu.composited.value
	val holePrefix = remember { "~ctrlpad@${controllerPadHoleSeq.incrementAndGet()}" }

	val activeController = remember(horizontalTargets, verticalTargets) {
		runCatching {
			if (horizontalTargets.isEmpty() && verticalTargets.isEmpty()) null
			else ParameterController(horizontalTargets, verticalTargets)
		}.getOrNull()
	}
	val latestController by rememberUpdatedState(activeController)
	val latestRecording by rememberUpdatedState(recording)
	val latestRecordingStartNanos by rememberUpdatedState(recordingStartNanos)
	val latestComposited by rememberUpdatedState(compositedPad)

	DisposableEffect(Unit) {
		onDispose {
			if (live.padScrubbing) {
				live.padScrubbing = false
				viewModel.endParameterScrub()
			}
		}
	}

	fun drivePad(nx: Float, ny: Float) {
		val cx = nx.coerceIn(-1f, 1f)
		val cy = ny.coerceIn(-1f, 1f)
		live.padX = cx
		live.padY = cy
		val ctrl = latestController
		if (ctrl != null) {
			viewModel.previewControllerPose(ctrl, cx, cy)
			val rec = latestRecording
			if (rec != null) {
				val t = ((System.nanoTime() - latestRecordingStartNanos) / 1_000_000_000.0).toFloat()
					.coerceIn(0f, rec.maxDuration)
				runCatching {
					val posed = ctrl.pose(cx, cy, parameters)
					rec.sample(t, posed)
					live.elapsedSeconds = max(live.elapsedSeconds, t)
					live.sampleCount++
					if (errorText != null) errorText = null
				}.onFailure { errorText = it.message }
			}
		}
		live.notifyChanged(windowGpu, latestComposited)
	}

	LaunchedEffect(recording, windowGpu, compositedPad) {
		val rec = recording ?: return@LaunchedEffect
		live.recordingActive = true
		live.notifyChanged(windowGpu, compositedPad)
		try {
			while (recording === rec) {
				val now = ((System.nanoTime() - recordingStartNanos) / 1_000_000_000.0).toFloat()
				live.elapsedSeconds = now.coerceAtMost(rec.maxDuration)
				live.notifyChanged(windowGpu, compositedPad)
				if (now >= rec.maxDuration) break
				if (compositedPad && windowGpu != null) windowGpu.awaitFrame() else delay(16L)
			}
		} finally {
			live.recordingActive = false
			live.notifyChanged(windowGpu, compositedPad)
		}
	}

	fun toggleRecording() {
		errorText = null
		if (recording == null) {
			val ctrl = activeController ?: run {
				errorText = tr("animation.controller.needTarget")
				return
			}
			val next = try {
				ParameterMotionRecording(parameters, fps)
			} catch (failure: Exception) {
				errorText = failure.message
				return
			}
			recordingStartNanos = System.nanoTime()
			live.elapsedSeconds = 0f
			live.sampleCount = 0
			live.recordingActive = true
			recording = next
			val posed = runCatching { ctrl.pose(live.padX, live.padY, parameters) }.getOrNull()
			if (posed != null) {
				runCatching {
					next.sample(0f, posed)
					live.sampleCount++
				}.onFailure { errorText = it.message }
			}
			viewModel.previewControllerPose(ctrl, live.padX, live.padY)
			live.notifyChanged(windowGpu, compositedPad)
		} else {
			val rec = recording ?: return
			val duration = max(live.elapsedSeconds, 1f / fps).coerceIn(1f / fps, rec.maxDuration)
			val id = viewModel.nextGeneratedMotionId()
			val name = viewModel.uniqueGeneratedMotionName(clipName.ifBlank { tr("animation.controller.defaultTakeName") })
			val built = try {
				rec.finish(id, name, duration)
			} catch (failure: Exception) {
				recording = null
				live.recordingActive = false
				errorText = failure.message ?: tr("animation.controller.noChanges")
				return
			}
			busy = true
			recording = null
			live.recordingActive = false
			viewModel.commitGeneratedMotionClip(built) { failure ->
				busy = false
				if (failure == null) onDismiss() else errorText = failure
			}
		}
	}

	ModalDialogFrame(
		width = 560.dp,
		title = tr("animation.controller.title"),
		subtitle = tr("animation.controller.subtitle"),
		onDismiss = { if (!busy) onDismiss() },
		dismissible = !busy,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss, enabled = !busy)
			CompactButton(
				text = if (recording == null) tr("animation.controller.startRecord") else tr("animation.controller.stopAndSave"),
				isPrimary = true,
				enabled = !busy && activeController != null,
				onClick = ::toggleRecording,
			)
		},
	) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(tr("animation.controller.clipName"), style = typography.caption, color = colors.textMuted)
			CompactTextField(clipName, { clipName = it }, Modifier.weight(1f), enabled = recording == null && !busy, height = 24.dp)
			Text("FPS", style = typography.caption, color = colors.textMuted)
			CompactNumberSpinner(fps.toDouble(), { fps = it.toInt().coerceIn(1, 120) }, min = 1.0, max = 120.0, step = 1.0,
				decimals = 0, enabled = recording == null && !busy, modifier = Modifier.width(64.dp), height = 24.dp)
		}

		Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
			Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
				val padColor = colors.panelElevated
				val borderColor = if (recording != null) colors.error else colors.border
				val padModifier = Modifier
					.size(190.dp)
					.clip(RoundedCornerShape(6.dp))
					.background(padColor)
					.border(1.5.dp, borderColor, RoundedCornerShape(6.dp))
					.pointerInput(parameters, horizontalTargets, verticalTargets) {
						detectTapGestures(onDoubleTap = { drivePad(0f, 0f) })
					}
					.pointerInput(parameters, horizontalTargets, verticalTargets) {
						detectDragGestures(
							onDragStart = { at ->
								if (!live.padScrubbing) {
									live.padScrubbing = true
									viewModel.beginParameterScrub()
								}
								val nx = (at.x / size.width * 2f - 1f)
								val ny = (1f - at.y / size.height * 2f)
								drivePad(nx, ny)
							},
							onDrag = { change, _ ->
								change.consume()
								val nx = (change.position.x / size.width * 2f - 1f)
								val ny = (1f - change.position.y / size.height * 2f)
								drivePad(nx, ny)
							},
							onDragEnd = {
								if (live.padScrubbing) {
									live.padScrubbing = false
									viewModel.endParameterScrub()
								}
							},
							onDragCancel = {
								if (live.padScrubbing) {
									live.padScrubbing = false
									viewModel.cancelParameterScrub()
								}
							},
						)
					}
				Box(padModifier) {
					val padBgArgb = padColor.toSkiaArgb()
					val dividerArgb = colors.divider.toSkiaArgb()
					val accentArgb = colors.accent.toSkiaArgb()
					val recDotArgb = 0xFFE05252.toInt()
					if (compositedPad && windowGpu != null) {
						val padRes = remember { ControllerPadSkiaResources() }
						fun paintPad(canvas: org.jetbrains.skia.Canvas, w: Float, h: Float, d: Float, fillBg: Boolean) {
							if (fillBg) {
								padRes.fillPaint.color = padBgArgb
								canvas.drawRect(SkiaRect.makeWH(w, h), padRes.fillPaint)
							}
							val cx = w * 0.5f
							val cy = h * 0.5f
							padRes.strokePaint.color = dividerArgb
							padRes.strokePaint.strokeWidth = 1f
							canvas.drawLine(cx, 0f, cx, h, padRes.strokePaint)
							canvas.drawLine(0f, cy, w, cy, padRes.strokePaint)
							val px = ((live.padX + 1f) * 0.5f) * w
							val py = ((1f - live.padY) * 0.5f) * h
							val r = 7f * d
							padRes.fillPaint.color = if (live.recordingActive) recDotArgb else accentArgb
							canvas.drawCircle(px, py, r, padRes.fillPaint)
							padRes.strokePaint.color = 0xFFFFFFFF.toInt()
							padRes.strokePaint.strokeWidth = 1.5f * d
							canvas.drawCircle(px, py, r, padRes.strokePaint)
						}
						LiveCompositedHole(
							modifier = Modifier.matchParentSize().padding(2.dp),
							gpu = windowGpu,
							viewId = "$holePrefix:pad",
							enabled = true,
							order = 10,
							closeables = padRes,
							onFallbackDraw = {
								val tick = live.fallbackVersion
								if (tick < 0L) return@LiveCompositedHole
								drawIntoCanvas { c -> paintPad(c.nativeCanvas, size.width, size.height, density, fillBg = false) }
							},
							onSkiaDraw = { c, w, h, d, _ -> paintPad(c, w, h, d, fillBg = true) },
						)
					} else {
						Canvas(Modifier.matchParentSize()) {
							val tick = live.fallbackVersion
							if (tick < 0L) return@Canvas
							val cx = size.width * 0.5f
							val cy = size.height * 0.5f
							drawLine(colors.divider, Offset(cx, 0f), Offset(cx, size.height), 1f)
							drawLine(colors.divider, Offset(0f, cy), Offset(size.width, cy), 1f)
							val px = ((live.padX + 1f) * 0.5f) * size.width
							val py = ((1f - live.padY) * 0.5f) * size.height
							drawCircle(if (recording != null) Color(0xFFE05252) else colors.accent, radius = 7.dp.toPx(), center = Offset(px, py))
							drawCircle(Color.White, radius = 7.dp.toPx(), center = Offset(px, py), style = Stroke(1.5.dp.toPx()))
						}
					}
				}
				if (compositedPad && windowGpu != null) {
					val readoutRes = remember { ControllerReadoutSkiaResources() }
					val bgArgb = colors.panelElevated.toSkiaArgb()
					val textArgb = (if (recording != null) colors.error else colors.textMuted).toSkiaArgb()
					LiveCompositedHole(
						modifier = Modifier.width(190.dp).height(16.dp),
						gpu = windowGpu,
						viewId = "$holePrefix:readout",
						enabled = true,
						order = 10,
						closeables = readoutRes,
						onFallbackDraw = {
							val tick = live.fallbackVersion
							if (tick < 0L) return@LiveCompositedHole
							drawIntoCanvas { c ->
								readoutRes.draw(c.nativeCanvas, live.formatReadout(), textArgb, bgArgb, size.width, size.height, density, fontScale, fillBg = false)
							}
						},
						onSkiaDraw = { c, w, h, d, fs ->
							readoutRes.draw(c, live.formatReadout(), textArgb, bgArgb, w, h, d, fs, fillBg = true)
						},
					)
				} else {
					val tick = live.fallbackVersion
					if (tick >= 0L) {
						Text(
							live.formatReadout(),
							style = typography.monoSmall,
							color = if (recording != null) colors.error else colors.textMuted,
						)
					}
				}
				CompactButton(tr("animation.controller.center"), onClick = { drivePad(0f, 0f) }, enabled = !busy, height = 22.dp)
			}

			Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
				ControllerAxisTargetSection(
					title = tr("animation.controller.horizontal"),
					targets = horizontalTargets,
					otherAxisIds = verticalTargets.mapTo(HashSet()) { it.parameterId },
					parameters = parameters,
					paramById = paramById,
					enabled = recording == null && !busy,
					onUpdate = { horizontalTargets = it },
				)
				ControllerAxisTargetSection(
					title = tr("animation.controller.vertical"),
					targets = verticalTargets,
					otherAxisIds = horizontalTargets.mapTo(HashSet()) { it.parameterId },
					parameters = parameters,
					paramById = paramById,
					enabled = recording == null && !busy,
					onUpdate = { verticalTargets = it },
				)
			}
		}

		if (errorText != null) {
			Text(errorText.orEmpty(), style = typography.caption, color = colors.error)
		}
	}
}

@Composable
private fun ControllerAxisTargetSection(
	title: String,
	targets: List<ParameterControlTarget>,
	otherAxisIds: Set<String>,
	parameters: List<Parameter>,
	paramById: Map<String, Parameter>,
	enabled: Boolean,
	onUpdate: (List<ParameterControlTarget>) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val used = targets.mapTo(HashSet()) { it.parameterId } + otherAxisIds
	val available = parameters.filter { it.id.raw !in used }
	Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
		Text(title, style = typography.caption.copy(fontWeight = FontWeight.SemiBold), color = colors.textPrimary)
		targets.forEachIndexed { idx, target ->
			val param = paramById[target.parameterId]
			val min = param?.min?.toDouble() ?: -1000.0
			val max = param?.max?.toDouble() ?: 1000.0
			Column(
				Modifier.fillMaxWidth().background(colors.panelElevated, RoundedCornerShape(4.dp)).padding(6.dp),
				verticalArrangement = Arrangement.spacedBy(4.dp),
			) {
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
					Text(param?.name?.ifBlank { null } ?: target.parameterId, style = typography.caption,
						color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
					CompactIconButton(onClick = { onUpdate(targets.filterIndexed { i, _ -> i != idx }) },
						enabled = enabled, size = 18.dp) { IconClose(modifier = Modifier.size(10.dp), tint = colors.textMuted) }
				}
				Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
					Text("-", style = typography.caption, color = colors.textMuted)
					CompactNumberSpinner(target.negative.toDouble(), { v ->
						onUpdate(targets.mapIndexed { i, old -> if (i == idx) old.copy(negative = v.toFloat()) else old })
					}, min = min, max = max, step = 1.0, decimals = 1, enabled = enabled, modifier = Modifier.weight(1f), height = 20.dp)
					Text("0", style = typography.caption, color = colors.textMuted)
					CompactNumberSpinner(target.center.toDouble(), { v ->
						onUpdate(targets.mapIndexed { i, old -> if (i == idx) old.copy(center = v.toFloat()) else old })
					}, min = min, max = max, step = 1.0, decimals = 1, enabled = enabled, modifier = Modifier.weight(1f), height = 20.dp)
					Text("+", style = typography.caption, color = colors.textMuted)
					CompactNumberSpinner(target.positive.toDouble(), { v ->
						onUpdate(targets.mapIndexed { i, old -> if (i == idx) old.copy(positive = v.toFloat()) else old })
					}, min = min, max = max, step = 1.0, decimals = 1, enabled = enabled, modifier = Modifier.weight(1f), height = 20.dp)
				}
			}
		}
		if (available.isNotEmpty()) {
			CompactDropdown(
				items = listOf<String?>(null) + available.map { it.id.raw },
				selectedItem = null,
				onItemSelected = { id ->
					val p = id?.let(paramById::get) ?: return@CompactDropdown
					onUpdate(targets + ParameterControlTarget(p.id.raw, p.min, p.default, p.max))
				},
				itemLabel = { id -> id?.let { "${paramById[it]?.name ?: it} ($it)" } ?: tr("animation.controller.addTarget") },
				enabled = enabled,
				modifier = Modifier.fillMaxWidth(),
				height = 22.dp,
			)
		}
	}
}

@Composable
private fun ApplyTemplateDialog(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	template: MotionTemplate,
	fileName: String,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val parameters = state.previewModel?.rig?.puppet?.parameters.orEmpty()
	val paramById = remember(parameters) { parameters.associateBy { it.id.raw } }
	var clipName by remember(template) { mutableStateOf(template.name) }
	var mappings by remember(template, parameters) {
		mutableStateOf(AnimationAuthoringDefaults.buildTemplateTargetMapping(template, parameters, state.rigEdits.idRenames.parameters))
	}
	var errorText by remember { mutableStateOf<String?>(null) }
	var busy by remember { mutableStateOf(false) }

	ModalDialogFrame(
		width = 480.dp,
		title = tr("animation.template.applyTitle"),
		subtitle = fileName,
		onDismiss = { if (!busy) onDismiss() },
		dismissible = !busy,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss, enabled = !busy)
			CompactButton(
				text = tr("animation.template.applyAction"),
				isPrimary = true,
				enabled = !busy && parameters.isNotEmpty(),
				onClick = {
					busy = true
					errorText = null
					viewModel.applyMotionTemplate(template, clipName, mappings) { failure ->
						busy = false
						if (failure == null) onDismiss() else errorText = failure
					}
				},
			)
		},
	) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(tr("animation.controller.clipName"), style = typography.caption, color = colors.textMuted)
			CompactTextField(clipName, { clipName = it }, Modifier.weight(1f), enabled = !busy, height = 24.dp)
		}
		Text(tr("animation.template.mappingHint"), style = typography.caption, color = colors.textMuted)
		for (sourceId in template.parameterIds.sorted()) {
			val selected = mappings[sourceId]
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
				Text(sourceId, style = typography.monoSmall, color = colors.textPrimary, modifier = Modifier.weight(1f),
					maxLines = 1, overflow = TextOverflow.Ellipsis)
				Text("→", style = typography.caption, color = colors.textMuted)
				CompactDropdown(
					items = parameters.map { it.id.raw },
					selectedItem = selected ?: parameters.firstOrNull()?.id?.raw,
					onItemSelected = { next -> if (next != null) mappings = mappings + (sourceId to next) },
					itemLabel = { id -> "${paramById[id]?.name ?: id} ($id)" },
					enabled = !busy && parameters.isNotEmpty(),
					modifier = Modifier.weight(1.3f),
					height = 24.dp,
					menuMaxHeight = 320.dp,
				)
			}
		}
		if (errorText != null) Text(errorText.orEmpty(), style = typography.caption, color = colors.error)
	}
}

@Composable
private fun BakePhysicsDialog(
	viewModel: PSD2LiveViewModel,
	source: io.github.psd2live.algorithms.motion.MotionClip,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var fps by remember { mutableStateOf(60) }
	var tailSeconds by remember { mutableStateOf(0.5f) }
	var errorText by remember { mutableStateOf<String?>(null) }
	var busy by remember { mutableStateOf(false) }

	ModalDialogFrame(
		width = 400.dp,
		title = tr("animation.bakePhysics.title"),
		subtitle = source.name,
		onDismiss = {
			if (busy) viewModel.cancelMotionBake()
			onDismiss()
		},
		dismissible = !busy,
		footer = {
			CompactButton(tr("action.cancel"), onClick = {
				if (busy) viewModel.cancelMotionBake()
				onDismiss()
			})
			CompactButton(
				text = tr("animation.bakePhysics.action"),
				isPrimary = true,
				enabled = !busy,
				onClick = {
					busy = true
					errorText = null
					viewModel.bakePhysicsToMotion(source, fps, tailSeconds) { failure ->
						busy = false
						if (failure == null) onDismiss() else errorText = failure
					}
				},
			)
		},
	) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text("FPS", style = typography.caption, color = colors.textMuted, modifier = Modifier.weight(1f))
			CompactNumberSpinner(fps.toDouble(), { fps = it.toInt().coerceIn(1, 120) }, min = 1.0, max = 120.0,
				step = 1.0, decimals = 0, enabled = !busy, modifier = Modifier.width(88.dp), height = 24.dp)
		}
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(tr("animation.bakePhysics.tail"), style = typography.caption, color = colors.textMuted, modifier = Modifier.weight(1f))
			CompactNumberSpinner(tailSeconds.toDouble(), { tailSeconds = it.toFloat().coerceIn(0f, 30f) },
				min = 0.0, max = 30.0, step = 0.25, decimals = 2, unit = "s", enabled = !busy, modifier = Modifier.width(88.dp), height = 24.dp)
		}
		Text(tr("animation.bakePhysics.hint"), style = typography.caption, color = colors.textMuted)
		if (errorText != null) Text(errorText.orEmpty(), style = typography.caption, color = colors.error)
	}
}

@Composable
private fun BakeLipSyncDialog(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val parameters = state.previewModel?.rig?.puppet?.parameters.orEmpty()
	val eligible = remember(parameters) { parameters.filter { !it.repeat && it.min < it.max } }
	val paramById = remember(eligible) { eligible.associateBy { it.id.raw } }
	var wavPath by remember { mutableStateOf<String?>(null) }
	var parameterId by remember(eligible) {
		mutableStateOf(AnimationAuthoringDefaults.defaultLipSyncParameterId(parameters, state.rigEdits.idRenames.parameters))
	}
	var fps by remember { mutableStateOf(30) }
	var gain by remember { mutableStateOf(3f) }
	var errorText by remember { mutableStateOf<String?>(null) }
	var busy by remember { mutableStateOf(false) }

	ModalDialogFrame(
		width = 440.dp,
		title = tr("animation.lipSync.title"),
		onDismiss = {
			if (busy) viewModel.cancelMotionBake()
			onDismiss()
		},
		dismissible = !busy,
		footer = {
			CompactButton(tr("action.cancel"), onClick = {
				if (busy) viewModel.cancelMotionBake()
				onDismiss()
			})
			CompactButton(
				text = tr("animation.lipSync.action"),
				isPrimary = true,
				enabled = !busy && wavPath != null && parameterId != null,
				onClick = {
					val chosenWav = wavPath ?: return@CompactButton
					val chosenParam = parameterId ?: return@CompactButton
					busy = true
					errorText = null
					viewModel.bakeLipSyncToMotion(Path.of(chosenWav), chosenParam, fps, gain) { failure ->
						busy = false
						if (failure == null) onDismiss() else errorText = failure
					}
				},
			)
		},
	) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			Text(
				wavPath ?: tr("animation.lipSync.noFile"),
				style = typography.caption,
				color = if (wavPath != null) colors.textPrimary else colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			CompactButton(tr("animation.lipSync.browse"), enabled = !busy, onClick = {
				NativeFilePicker.chooseAudioWavFile()?.let { wavPath = it; errorText = null }
			}, height = 24.dp)
		}
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(tr("animation.lipSync.parameter"), style = typography.caption, color = colors.textMuted, modifier = Modifier.width(84.dp))
			CompactDropdown(
				items = eligible.map { it.id.raw },
				selectedItem = parameterId,
				onItemSelected = { parameterId = it },
				itemLabel = { id -> "${paramById[id]?.name ?: id} ($id)" },
				enabled = !busy && eligible.isNotEmpty(),
				modifier = Modifier.weight(1f),
				height = 24.dp,
			)
		}
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
			Text("FPS", style = typography.caption, color = colors.textMuted)
			CompactNumberSpinner(fps.toDouble(), { fps = it.toInt().coerceIn(1, 120) }, min = 1.0, max = 120.0,
				step = 1.0, decimals = 0, enabled = !busy, modifier = Modifier.weight(1f), height = 24.dp)
			Text(tr("animation.lipSync.gain"), style = typography.caption, color = colors.textMuted)
			CompactNumberSpinner(gain.toDouble(), { gain = it.toFloat().coerceIn(0.1f, 50f) }, min = 0.1, max = 50.0,
				step = 0.5, decimals = 1, enabled = !busy, modifier = Modifier.weight(1f), height = 24.dp)
		}
		if (errorText != null) Text(errorText.orEmpty(), style = typography.caption, color = colors.error)
	}
}

private val controllerPadHoleSeq = AtomicLong(0L)

private class ControllerPadLiveState {
	@Volatile var padX: Float = 0f
	@Volatile var padY: Float = 0f
	@Volatile var elapsedSeconds: Float = 0f
	@Volatile var sampleCount: Int = 0
	@Volatile var recordingActive: Boolean = false
	@Volatile var padScrubbing: Boolean = false
	var fallbackVersion: Long by mutableLongStateOf(0L)
		private set

	fun notifyChanged(gpu: WindowGpu?, composited: Boolean) {
		if (composited && gpu != null) gpu.requestRedraw()
		else fallbackVersion++
	}

	fun formatReadout(): String =
		String.format(Locale.US, "X %.2f  Y %.2f  ·  %.2fs (%d)", padX, padY, elapsedSeconds, sampleCount)
}

private class ControllerPadSkiaResources : AutoCloseable {
	val fillPaint = SkiaPaint().apply { isAntiAlias = true }
	val strokePaint = SkiaPaint().apply {
		isAntiAlias = true
		mode = SkiaPaintMode.STROKE
	}

	override fun close() {
		fillPaint.close()
		strokePaint.close()
	}
}

private class ControllerReadoutSkiaResources : AutoCloseable {
	private val bgPaint = SkiaPaint().apply { isAntiAlias = false }
	private val textPaint = SkiaPaint().apply { isAntiAlias = true }
	private var font: SkiaFont? = null
	private var fontSizePx: Float = -1f
	private var baselineOffset: Float = 0f
	private var lastText: String? = null
	private var textLine: SkiaTextLine? = null

	fun draw(
		canvas: org.jetbrains.skia.Canvas,
		text: String,
		colorArgb: Int,
		bgArgb: Int,
		width: Float,
		height: Float,
		density: Float,
		fontScale: Float,
		fillBg: Boolean,
	) {
		if (fillBg) {
			bgPaint.color = bgArgb
			canvas.drawRect(SkiaRect.makeWH(width, height), bgPaint)
		}
		val targetPx = 10f * density * fontScale
		val f = ensureFont(targetPx)
		if (text != lastText || textLine == null) {
			textLine?.close()
			textLine = SkiaTextLine.make(text, f)
			lastText = text
		}
		val line = textLine ?: return
		textPaint.color = colorArgb
		val x = ((width - line.width) * 0.5f).coerceAtLeast(0f)
		val y = height * 0.5f + baselineOffset
		canvas.drawTextLine(line, x, y, textPaint)
	}

	private fun ensureFont(sizePx: Float): SkiaFont {
		val existing = font
		if (existing != null && abs(sizePx - fontSizePx) < 0.05f) return existing
		existing?.close()
		val created = SkiaFont(LiveSkiaFonts.monospaceTypeface, sizePx).apply {
			edging = SkiaFontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		font = created
		fontSizePx = sizePx
		textLine?.close()
		textLine = null
		lastText = null
		return created
	}

	override fun close() {
		textLine?.close()
		textLine = null
		font?.close()
		font = null
		textPaint.close()
		bgPaint.close()
	}
}
