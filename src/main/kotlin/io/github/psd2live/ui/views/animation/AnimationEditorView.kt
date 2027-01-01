/**
 * Animation timeline editor view supporting dopesheet and curve editing modes,
 * track aids, markers, onion-skin controls, and GPU-composited live playback.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionHandle
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionLoops
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.ui.CanvasAidOptions
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactMenuDivider
import io.github.psd2live.ui.components.CompactMenuItem
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.CompactToggleChip
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconAutoKey
import io.github.psd2live.ui.components.IconBookmark
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconCloseLoop
import io.github.psd2live.ui.components.IconMarker
import io.github.psd2live.ui.components.IconPause
import io.github.psd2live.ui.components.IconPlay
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconShy
import io.github.psd2live.ui.components.IconTrajectory
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.TreeContextMenu
import io.github.psd2live.ui.parameterKeyMarks
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.MotionEditorState
import io.github.psd2live.ui.state.MotionEditorView
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.views.texture.FloatingMenu
import java.awt.Cursor
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.skia.Rect as SkiaRect

private const val MOTION_CLIP_FIELD = "motion-clip-field"
private val timelineHolePanelSeq = AtomicLong(0L)

/** One choice in the editor's motion picker: a generated motion or a user clip, by the id the editor opens. */
private data class MotionChoice(val clipId: String?, val label: String)

/**
 * The animation editor: a timeline of the clip the animation panel opened, one track per parameter, edited
 * as a dopesheet or as curves. The playhead poses the preview canvas.
 */
@Composable
internal fun AnimationEditorView(state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	val colors = LocalToolColors.current
	val editor = viewModel.motionEditor
	val clip = viewModel.editingMotionClip(state)
	val puppet = state.previewModel?.rig?.puppet
	val parameters = puppet?.parameters.orEmpty()
	val keyMarks = remember(puppet) { puppet?.parameterKeyMarks().orEmpty() }
	val windowGpu = rememberWindowGpu()
	val compositedPanel = windowGpu != null && windowGpu.composited.value
	val holePrefix = remember { "anim@${timelineHolePanelSeq.incrementAndGet()}" }
	DisposableEffect(viewModel, compositedPanel) {
		if (!compositedPanel) onDispose {}
		else {
			val release = viewModel.registerCompositedTimelinePanel()
			onDispose(release)
		}
	}

	Column(Modifier.fillMaxSize().background(colors.panelBackground)) {
		EditorToolbar(state, viewModel, clip, windowGpu, holePrefix)
		if (clip == null) {
			EmptyEditor(viewModel, hasModel = state.previewModel != null)
			return@Column
		}
		val aids = viewModel.openMotionAids(state)
		val bookmarks = state.timelineAids.bookmarks
		// The tracks shown: shy ones hidden while Hide Shy is on, only bookmarked ones while Bookmarks is.
		val rows = remember(clip, aids.shy, bookmarks, editor.hideShy, editor.bookmarksOnly) {
			clip.curves.filter { curve ->
				!(editor.hideShy && curve.parameterId in aids.shy) && (!editor.bookmarksOnly || curve.parameterId in bookmarks)
			}
		}
		val seams = remember(clip, parameters) { if (clip.loop) MotionLoops.seams(clip, parameters) else emptySet() }
		val trackScroll = rememberScrollState()
		var trackWidth by remember { mutableStateOf(200f) }
		val density = LocalDensity.current
		Row(Modifier.weight(1f).fillMaxWidth()) {
			TrackList(viewModel, clip, rows, aids, bookmarks.toSet(), seams, parameters, keyMarks, trackScroll, windowGpu, holePrefix, Modifier.width(trackWidth.dp).fillMaxHeight())
			Box(
				Modifier.width(4.dp).fillMaxHeight().background(colors.divider)
					.pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)))
					.pointerInput(Unit) {
						detectDragGestures { change, drag ->
							change.consume()
							trackWidth = (trackWidth + with(density) { drag.x.toDp().value }).coerceIn(120f, 420f)
						}
					},
			)
			Timeline(viewModel, clip, rows, aids, seams, parameters, keyMarks, trackScroll, windowGpu, holePrefix, Modifier.weight(1f).fillMaxHeight())
		}
		KeyInspector(viewModel, clip, parameters, state.keymap)
		// An undo can leave the selection pointing at keys that are gone.
		LaunchedEffect(clip) {
			val live = editor.selection.filterTo(HashSet()) { ref ->
				clip.curve(ref.parameterId)?.keys?.any(ref::matches) == true
			}
			if (live.size != editor.selection.size) editor.selection = live
			if (editor.livePlayhead > clip.duration) editor.playhead = clip.duration
		}
	}
}

@Composable
private fun EditorToolbar(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	clip: MotionClip?,
	windowGpu: WindowGpu?,
	holePrefix: String,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val editor = viewModel.motionEditor
	val clips = MotionCatalog.entries(state.rigEdits)
	val skeleton = state.rigEdits.skeleton
	val presets = state.rigEdits.motionPresets
	val basic = state.rigEdits.modifierStack == null && state.motionBasic
	val skeletonPresets = state.rigEdits.modifierStack == null && state.motionSkeleton
	val choices = remember(clips, skeleton, presets, basic, skeletonPresets) {
		val builtins = MotionClips.BUILTIN_NAMES.filter { name ->
			presets[name]?.deleted != true && (if (MotionClips.isSkeletonPreset(name)) skeletonPresets else basic) &&
				(MotionClips.overrideOf(clips, name) != null || MotionClips.builtinTracks(name, skeleton).isNotEmpty())
		}.map { name ->
			val edited = MotionClips.overrideOf(clips, name) != null
			MotionChoice(MotionEditorState.presetClipId(name), builtinMotionTitle(name) + if (edited) " •" else "")
		}
		val custom = clips.filter { it.builtin == null }.map { MotionChoice(it.id, it.name) }
		listOf(MotionChoice(null, tr("animation.editor.pick"))) + builtins + custom
	}
	val selected = choices.firstOrNull { clip != null && it.clipId == editor.clipId } ?: choices.first()

	// Too many controls to fold away: a narrow editor scrolls its toolbar sideways.
	PanelToolbar {
		Row(
			Modifier.weight(1f).horizontalScroll(rememberScrollState()),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(3.dp),
		) {
			CompactDropdown(
				items = choices,
				selectedItem = selected,
				onItemSelected = { choice -> choice.clipId?.let { viewModel.openMotionInEditor(it) } },
				itemLabel = { it.label },
				itemEnabled = { it.clipId != null },
				modifier = Modifier.width(150.dp),
				height = 22.dp,
			)
			CompactIconButton(onClick = { viewModel.createMotionClip() }, tooltip = tr("animation.new"), size = 22.dp) {
				IconAdd(modifier = Modifier.size(10.dp), tint = colors.textPrimary)
			}
			PanelToolbarSeparator()
			val enabled = clip != null
			CompactIconButton(
				onClick = { viewModel.stopMotionEditorPlayback() },
				enabled = enabled,
				tooltip = tr("animation.editor.toStart"),
				size = 22.dp,
			) { IconReset(modifier = Modifier.size(11.dp), tint = colors.textPrimary) }
			CompactIconButton(
				onClick = { viewModel.setMotionEditorPlaying(!editor.playing) },
				enabled = enabled,
				tooltip = tr(if (editor.playing) "animation.pause" else "animation.play"),
				size = 22.dp,
			) {
				if (editor.playing) IconPause(modifier = Modifier.size(11.dp), tint = colors.textPrimary)
				else IconPlay(modifier = Modifier.size(11.dp), tint = colors.accent)
			}
			if (clip == null) {
				PanelToolbarSeparator()
				OnionSkinControl(state, viewModel, null)
				return@Row
			}
			if ((editor.playing || editor.scrubbing) && windowGpu != null && windowGpu.composited.value) {
				LivePlayheadSpinnerBox(
					readPlayhead = { editor.livePlayhead },
					duration = clip.duration,
					step = 1f / clip.fps,
					gpu = windowGpu,
					viewId = "$holePrefix:playhead",
					onPauseAndSeek = { target ->
						viewModel.setMotionEditorPlaying(false)
						target?.let(viewModel::setMotionPlayhead)
					},
				)
			} else {
				CompactNumberSpinner(
					value = editor.playhead.toDouble(),
					onValueChange = { viewModel.setMotionPlayhead(it.toFloat()) },
					min = 0.0,
					max = clip.duration.toDouble(),
					step = 1.0 / clip.fps,
					decimals = 2,
					unit = "s",
					height = 22.dp,
					modifier = Modifier.width(72.dp),
				)
			}
			Text("/", color = colors.textMuted, style = typography.caption)
			ToolbarLabel(tr("animation.duration"))
			CompactNumberSpinner(
				value = clip.duration.toDouble(),
				onValueChange = { value -> viewModel.updateMotionClipProperties(clip.id) { it.copy(duration = value.toFloat().coerceIn(0.1f, 600f)) } },
				min = 0.1,
				max = 600.0,
				step = 0.1,
				decimals = 2,
				unit = "s",
				height = 22.dp,
				modifier = Modifier.width(72.dp),
				onEditStart = { viewModel.beginEditorField(MOTION_CLIP_FIELD) },
				onEditEnd = { viewModel.endEditorField(MOTION_CLIP_FIELD) },
			)
			ToolbarLabel("FPS")
			CompactNumberSpinner(
				value = clip.fps.toDouble(),
				onValueChange = { value -> viewModel.updateMotionClipProperties(clip.id) { it.copy(fps = value.toFloat().coerceIn(1f, 120f)) } },
				min = 1.0,
				max = 120.0,
				step = 1.0,
				height = 22.dp,
				modifier = Modifier.width(52.dp),
				onEditStart = { viewModel.beginEditorField(MOTION_CLIP_FIELD) },
				onEditEnd = { viewModel.endEditorField(MOTION_CLIP_FIELD) },
			)
			CompactToggleChip(
				text = tr("animation.loop"),
				selected = clip.loop,
				onToggle = { viewModel.updateMotionClipProperties(clip.id) { it.copy(loop = !it.loop) } },
				height = 22.dp,
			)
			CompactToggleChip(
				text = tr("animation.editor.snap"),
				selected = editor.snapToFrames,
				onToggle = { editor.snapToFrames = !editor.snapToFrames },
				height = 22.dp,
			)
			CompactToggleChip(
				text = tr("animation.editor.autoKey"),
				selected = editor.autoKey,
				onToggle = { viewModel.toggleMotionAutoKey() },
				leadingIcon = {
					IconAutoKey(
						modifier = Modifier.size(11.dp),
						active = editor.autoKey,
						tint = if (editor.autoKey) Color(0xFFE05252) else colors.textMuted,
					)
				},
				showCheckWhenSelected = false,
				tooltip = tr("animation.editor.autoKeyTooltip"),
				height = 22.dp,
			)
			PanelToolbarSeparator()
			AddTrackButton(viewModel, clip, state)
			InsertSavedSkeletonPoseMenu(viewModel, state)
			CompactButton(
				text = tr("animation.editor.keyPose"),
				onClick = { viewModel.keyCurrentPose() },
				enabled = clip.curves.isNotEmpty(),
				height = 22.dp,
			)
			PanelToolbarSeparator()
			CompactToggleChip(
				text = tr("animation.editor.dopesheet"),
				selected = editor.view == MotionEditorView.DOPESHEET,
				onToggle = { editor.view = MotionEditorView.DOPESHEET },
				showCheckWhenSelected = false,
				height = 22.dp,
			)
			CompactToggleChip(
				text = tr("animation.editor.curves"),
				selected = editor.view == MotionEditorView.CURVES,
				onToggle = { editor.view = MotionEditorView.CURVES },
				showCheckWhenSelected = false,
				height = 22.dp,
			)
			PanelToolbarSeparator()
			TimelineAidControls(viewModel, clip, state)
			AuthoringToolsButton(viewModel, clip)
			PanelToolbarSeparator()
			OnionSkinControl(state, viewModel, clip)
		}
	}
}

/**
 * The onion skin of the edit canvas the editor works with ([PSD2LiveViewModel.aidCanvas]): its switch, saying what
 * the ghosts show, and its settings beside it. With [clip] open they are its frames around the playhead; otherwise
 * the keys of the parameter being edited around its value.
 */
@Composable
private fun OnionSkinControl(state: PSD2LiveState, viewModel: PSD2LiveViewModel, clip: MotionClip?) {
	val colors = LocalToolColors.current
	val canvas = viewModel.aidCanvas(state)
	val aids = canvas?.view?.aids ?: CanvasAidOptions()
	val on = canvas != null && aids.onionSkin
	val parameter = canvas?.let { viewModel.canvasEditorFor(it.id).parameter }
	val source = when {
		canvas == null -> tr("canvas.aids.onion.noCanvas")
		clip != null -> tr("canvas.aids.onion.frames", clip.name)
		parameter != null -> tr(
			"canvas.aids.onion.keys",
			state.previewModel?.rig?.puppet?.parameters?.firstOrNull { it.id.raw == parameter }?.name ?: parameter,
		)
		else -> tr("canvas.aids.onion.none")
	}
	val shortcut = state.keymap.labelFor(ShortcutAction.TOGGLE_ONION_SKIN)
	var menu by remember { mutableStateOf(false) }
	Row(verticalAlignment = Alignment.CenterVertically) {
		CompactToggleChip(
			text = tr("canvas.aids.onion"),
			selected = on,
			onToggle = { viewModel.setOnionSkin { it.copy(onionSkin = !it.onionSkin) } },
			enabled = canvas != null,
			leadingIcon = { IconOnionSkin(if (on) colors.accent else colors.textMuted) },
			showCheckWhenSelected = false,
			tooltip = if (shortcut != null) "$source ($shortcut)" else source,
			height = 22.dp,
		)
		Box {
			CompactIconButton(onClick = { menu = !menu }, enabled = canvas != null, tooltip = tr("canvas.aids.onion.settings"), size = 22.dp) {
				IconChevron(expanded = true, modifier = Modifier.size(10.dp))
			}
			FloatingMenu(expanded = menu, onDismiss = { menu = false }, width = 260.dp) {
				OnionSkinMenuContent(aids, { updated -> viewModel.setOnionSkin { updated } }, source)
			}
		}
	}
}

@Composable
internal fun ToolbarLabel(text: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Text(text, color = colors.textMuted, style = typography.caption.copy(fontSize = 10.sp), maxLines = 1)
}

/** A parameter picker for a new track, filtered as the user types. */
@Composable
private fun AddTrackButton(viewModel: PSD2LiveViewModel, clip: MotionClip, state: PSD2LiveState) {
	val colors = LocalToolColors.current
	var open by remember { mutableStateOf(false) }
	var query by remember { mutableStateOf("") }
	val parameters = state.previewModel?.rig?.puppet?.parameters.orEmpty()
	Box {
		CompactButton(
			text = tr("animation.editor.addTrack"),
			onClick = { open = true; query = "" },
			enabled = parameters.isNotEmpty(),
			leadingIcon = { IconAdd(modifier = Modifier.size(10.dp), tint = colors.textPrimary) },
			height = 22.dp,
		)
		TreeContextMenu(expanded = open, onDismissRequest = { open = false }, minWidth = 220.dp, maxWidth = 300.dp) {
			CompactTextField(
				value = query,
				onValueChange = { query = it },
				placeholder = tr("animation.editor.searchParameter"),
				modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
				height = 22.dp,
			)
			val used = clip.curves.mapTo(HashSet()) { it.parameterId }
			val bookmarks = state.timelineAids.bookmarks.toSet()
			// Bookmarked parameters lead the list.
			val matches = parameters.filter { parameter ->
				parameter.id.raw !in used && (query.isBlank() ||
					parameter.id.raw.contains(query, ignoreCase = true) || parameter.name.contains(query, ignoreCase = true))
			}.sortedBy { it.id.raw !in bookmarks }
			Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
				val unusedBookmarks = parameters.filter { it.id.raw in bookmarks && it.id.raw !in used }.map { it.id.raw }
				if (query.isBlank() && unusedBookmarks.isNotEmpty()) {
					CompactMenuItem(
						text = tr("animation.editor.addBookmarked", unusedBookmarks.size),
						onClick = {
							open = false
							viewModel.addMotionCurves(unusedBookmarks)
						},
					)
				}
				if (matches.isEmpty()) {
					Text(
						tr("animation.editor.noParameter"),
						color = colors.textMuted,
						fontSize = 10.sp,
						modifier = Modifier.padding(8.dp),
					)
				}
				for (parameter in matches) {
					CompactMenuItem(
						text = (if (parameter.id.raw in bookmarks) "★ " else "") + parameter.name.ifBlank { parameter.id.raw },
						trailingText = parameter.id.raw.takeIf { it != parameter.name },
						onClick = {
							open = false
							viewModel.addMotionCurve(parameter.id.raw)
						},
					)
				}
			}
		}
	}
}

@Composable
private fun EmptyEditor(viewModel: PSD2LiveViewModel, hasModel: Boolean) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
		Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
			Text(
				tr(if (hasModel) "animation.editor.empty" else "animation.editor.noModel"),
				color = colors.textMuted,
				style = typography.caption.copy(fontSize = 11.sp),
			)
			if (hasModel) {
				Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					CompactButton(text = tr("animation.new"), onClick = { viewModel.createMotionClip() }, isPrimary = true, height = 24.dp)
					CompactButton(text = tr("animation.controller.open"), onClick = { viewModel.openControllerRecorderDialog() }, height = 24.dp)
					CompactButton(text = tr("animation.template.applyMenu"), onClick = { viewModel.openApplyTemplateDialog() }, height = 24.dp)
					CompactButton(text = tr("animation.lipSync.menu"), onClick = { viewModel.openBakeLipSyncDialog() }, height = 24.dp)
				}
			}
		}
	}
}

/** The toolbar's timeline aids: hide shy tracks, bookmarks only, the trajectory, a marker and closing the loop. */
@Composable
private fun TimelineAidControls(viewModel: PSD2LiveViewModel, clip: MotionClip?, state: PSD2LiveState) {
	val colors = LocalToolColors.current
	val editor = viewModel.motionEditor
	val enabled = clip != null
	val keymap = state.keymap
	fun hint(text: String, action: ShortcutAction) = keymap.labelFor(action)?.let { "$text ($it)" } ?: text
	CompactToggleChip(
		text = tr("animation.editor.hideShy"),
		selected = editor.hideShy,
		onToggle = { editor.hideShy = !editor.hideShy },
		enabled = enabled,
		leadingIcon = { IconShy(true, tint = if (editor.hideShy) colors.accent else colors.textMuted) },
		showCheckWhenSelected = false,
		tooltip = hint(tr("animation.editor.hideShyTooltip"), ShortcutAction.MOTION_HIDE_SHY),
		height = 22.dp,
	)
	CompactToggleChip(
		text = tr("animation.editor.bookmarksOnly"),
		selected = editor.bookmarksOnly,
		onToggle = { editor.bookmarksOnly = !editor.bookmarksOnly },
		enabled = enabled,
		leadingIcon = { IconBookmark(true, tint = if (editor.bookmarksOnly) colors.accent else colors.textMuted) },
		showCheckWhenSelected = false,
		tooltip = tr("animation.editor.bookmarksOnlyTooltip"),
		height = 22.dp,
	)
	CompactToggleChip(
		text = tr("animation.editor.trajectory"),
		selected = editor.showTrajectory,
		onToggle = { editor.showTrajectory = !editor.showTrajectory },
		enabled = enabled,
		leadingIcon = { IconTrajectory(tint = if (editor.showTrajectory) colors.accent else colors.textMuted) },
		showCheckWhenSelected = false,
		tooltip = tr("animation.editor.trajectoryTooltip"),
		height = 22.dp,
	)
	CompactIconButton(
		onClick = { viewModel.addMotionMarker() },
		enabled = enabled,
		tooltip = hint(tr("animation.editor.addMarker"), ShortcutAction.MOTION_ADD_MARKER),
		size = 22.dp,
	) { IconMarker(tint = colors.textPrimary) }
	CompactIconButton(
		onClick = { viewModel.closeMotionLoop() },
		enabled = enabled && clip.curves.isNotEmpty(),
		tooltip = hint(tr("animation.editor.closeLoopTooltip"), ShortcutAction.MOTION_CLOSE_LOOP),
		size = 22.dp,
	) { IconCloseLoop(tint = colors.textPrimary) }
}

/** The selected keys' time, value and interpolation, or a hint when nothing is selected. */
@Composable
private fun KeyInspector(
	viewModel: PSD2LiveViewModel,
	clip: MotionClip,
	parameters: List<Parameter>,
	keymap: Keymap,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val editor = viewModel.motionEditor
	val keys = clip.curves.flatMap { curve ->
		curve.keys.filter { key -> editor.selection.any { it.parameterId == curve.parameterId && it.matches(key) } }.map { curve.parameterId to it }
	}
	Row(
		Modifier.fillMaxWidth().height(28.dp).background(colors.panelElevated)
			.border(BorderStroke(0.5.dp, colors.divider))
			.horizontalScroll(rememberScrollState())
			.padding(horizontal = 8.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(6.dp),
	) {
		if (keys.isEmpty()) {
			Text(expandShortcutMarkup(tr("animation.editor.hint"), keymap), color = colors.textMuted, style = typography.caption.copy(fontSize = 10.sp), maxLines = 1)
			return@Row
		}
		val interpolations = MotionInterpolation.entries
		val common = keys.map { it.second.interpolation }.distinct().singleOrNull()
		if (keys.size == 1) {
			val (parameterId, key) = keys.single()
			val parameter = parameters.firstOrNull { it.id.raw == parameterId }
			Text(
				parameter?.name?.ifBlank { null } ?: parameterId,
				color = colors.textPrimary,
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				maxLines = 1,
			)
			ToolbarLabel(tr("animation.editor.time"))
			CompactNumberSpinner(
				value = key.time.toDouble(),
				onValueChange = { value -> viewModel.stageMotionKeyField { _, k -> k.copy(time = value.toFloat()) } },
				min = 0.0,
				max = clip.duration.toDouble(),
				step = 1.0 / clip.fps,
				decimals = 3,
				unit = "s",
				height = 22.dp,
				modifier = Modifier.width(80.dp),
				onEditEnd = viewModel::commitMotionKeyField,
			)
			ToolbarLabel(tr("animation.editor.value"))
			val span = parameter?.let { it.max - it.min } ?: 1f
			CompactNumberSpinner(
				value = key.value.toDouble(),
				onValueChange = { value -> viewModel.stageMotionKeyField { _, k -> k.copy(value = value.toFloat()) } },
				// A repeating parameter's keys may run turns past its range.
				min = (parameter?.let { MotionLoops.keyLimits(it).start } ?: -100000f).toDouble(),
				max = (parameter?.let { MotionLoops.keyLimits(it).endInclusive } ?: 100000f).toDouble(),
				step = if (span > 5f) 1.0 else 0.05,
				decimals = if (span > 5f) 1 else 2,
				height = 22.dp,
				modifier = Modifier.width(80.dp),
				onEditEnd = viewModel::commitMotionKeyField,
			)
		} else {
			Text(tr("animation.editor.selectedKeys", keys.size), color = colors.textPrimary, style = typography.caption.copy(fontSize = 10.5.sp))
		}
		ToolbarLabel(tr("animation.editor.interpolation"))
		CompactDropdown(
			items = listOf<MotionInterpolation?>(null) + interpolations,
			selectedItem = common,
			onItemSelected = { chosen -> if (chosen != null) viewModel.updateSelectedMotionKeys { _, k -> k.copy(interpolation = chosen) } },
			itemLabel = { it?.let { value -> tr("animation.interp.${value.name.lowercase()}") } ?: tr("animation.editor.mixed") },
			itemEnabled = { it != null },
			modifier = Modifier.width(110.dp),
			height = 22.dp,
		)
		if (keys.any { it.second.interpolation == MotionInterpolation.BEZIER }) {
			CompactButton(
				text = tr("animation.editor.resetHandles"),
				onClick = { viewModel.updateSelectedMotionKeys { _, k -> k.copy(outHandle = MotionHandle(), inHandle = MotionHandle()) } },
				height = 22.dp,
			)
		}
		CompactButton(text = tr("animation.editor.deleteKeys"), onClick = { viewModel.deleteSelectedMotionKeys() }, danger = true, height = 22.dp)
		Spacer(Modifier.width(4.dp))
	}
}

@Composable
private fun AuthoringToolsButton(viewModel: PSD2LiveViewModel, clip: MotionClip) {
	var open by remember { mutableStateOf(false) }
	Box {
		CompactButton(text = tr("animation.authoring.menu"), onClick = { open = true }, height = 22.dp)
		TreeContextMenu(expanded = open, onDismissRequest = { open = false }) {
			CompactMenuItem(
				tr("animation.controller.open"),
				onClick = { open = false; viewModel.openControllerRecorderDialog() },
			)
			CompactMenuItem(
				tr("animation.template.saveAction"),
				onClick = { open = false; viewModel.saveClipAsTemplate(clip) },
			)
			CompactMenuItem(
				tr("animation.template.applyMenu"),
				onClick = { open = false; viewModel.openApplyTemplateDialog() },
			)
			CompactMenuDivider()
			CompactMenuItem(
				tr("animation.bakePhysics.menu"),
				enabled = viewModel.canBakePhysics(clip),
				onClick = { open = false; viewModel.openBakePhysicsDialog(clip) },
			)
			CompactMenuItem(
				tr("animation.lipSync.menu"),
				onClick = { open = false; viewModel.openBakeLipSyncDialog() },
			)
		}
	}
}

@Composable
private fun LivePlayheadSpinnerBox(
	readPlayhead: () -> Float,
	duration: Float,
	step: Float,
	gpu: WindowGpu,
	viewId: String,
	onPauseAndSeek: (Float?) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val resources = remember { MonoValueSkiaResources(fontSizeSp = 11f) }
	val inputBgArgb = colors.inputBackground.toSkiaArgb()
	val textColorArgb = colors.textPrimary.toSkiaArgb()
	Row(
		modifier = Modifier
			.width(72.dp)
			.height(22.dp)
			.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
			.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(Corners.Control))
			.clickable { onPauseAndSeek(null) },
		verticalAlignment = Alignment.CenterVertically,
	) {
		LiveCompositedHole(
			modifier = Modifier.weight(1f).fillMaxHeight().padding(horizontal = 2.dp, vertical = 2.dp),
			gpu = gpu,
			viewId = viewId,
			enabled = true,
			closeables = resources,
			onFallbackDraw = {
				drawIntoCanvas { canvas ->
					resources.painter.draw(canvas.skiaCanvas, readPlayhead(), textColorArgb, 2f * density, size.width, size.height, density, fontScale)
				}
			},
			onSkiaDraw = { canvas, w, h, d, fs ->
				resources.bgPaint.color = inputBgArgb
				canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
				resources.painter.draw(canvas, readPlayhead(), textColorArgb, 2f * d, w, h, d, fs)
			},
		)
		Text(
			text = "s",
			style = typography.caption.copy(fontSize = 10.sp),
			color = colors.textMuted,
			modifier = Modifier.padding(end = 4.dp),
		)
		Column(
			modifier = Modifier
				.fillMaxHeight()
				.width(14.dp)
				.border(BorderStroke(1.dp, colors.border)),
		) {
			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth()
					.background(colors.controlBackground)
					.clickable { onPauseAndSeek((readPlayhead() + step).coerceIn(0f, duration)) },
				contentAlignment = Alignment.Center,
			) {
				IconChevron(expanded = false, modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth()
					.background(colors.controlBackground)
					.clickable { onPauseAndSeek((readPlayhead() - step).coerceIn(0f, duration)) },
				contentAlignment = Alignment.Center,
			) {
				IconChevron(expanded = true, modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
		}
	}
}
