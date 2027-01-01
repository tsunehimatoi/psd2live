/**
 * Track list pane for the animation editor showing parameter tracks,
 * keyframe tick marks, live numeric readouts, and per-track aid toggles.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.algorithms.motion.MotionClip
import io.github.psd2live.algorithms.motion.MotionCurve
import io.github.psd2live.algorithms.motion.MotionInterpolation
import io.github.psd2live.core.MotionClips
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MotionTimelineAids
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.MotionTimelineGeometry
import io.github.psd2live.ui.ParameterKeyMarks
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.IconBookmark
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconFreeze
import io.github.psd2live.ui.components.IconShy
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import org.jetbrains.skia.Rect as SkiaRect

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TrackList(
	viewModel: PSD2LiveViewModel,
	clip: MotionClip,
	rows: List<MotionCurve>,
	aids: MotionTimelineAids,
	bookmarks: Set<String>,
	seams: Set<String>,
	parameters: List<Parameter>,
	keyMarks: Map<ParameterId, ParameterKeyMarks>,
	scroll: ScrollState,
	windowGpu: WindowGpu?,
	holePrefix: String,
	modifier: Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val editor = viewModel.motionEditor
	val byId = parameters.associateBy { it.id.raw }
	Column(modifier.background(colors.panelBackground)) {
		Row(
			Modifier.fillMaxWidth().height(RULER_HEIGHT).background(colors.panelElevated).padding(horizontal = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Text(
				tr("animation.editor.tracks", clip.curves.size) +
					(clip.curves.size - rows.size).takeIf { it > 0 }?.let { " · " + tr("animation.editor.hiddenTracks", it) }.orEmpty(),
				color = colors.textMuted,
				style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			if (editor.focusedCurve != null) {
				Text(
					tr("animation.editor.showAll"),
					color = colors.accent,
					style = typography.caption.copy(fontSize = 10.sp),
					modifier = Modifier.clickable { viewModel.focusMotionCurve(null) },
				)
			}
		}
		Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
			val colorIndex = clip.curves.withIndex().associate { it.value.parameterId to it.index }
			rows.forEachIndexed { row, curve ->
				TrackRow(
					viewModel, clip, curve, row, colorIndex[curve.parameterId] ?: row, byId[curve.parameterId],
					keyMarks[ParameterId(curve.parameterId)]?.allKeys.orEmpty(),
					TrackAids(curve.parameterId in bookmarks, curve.parameterId in aids.shy, aids.frozen[curve.parameterId], curve.parameterId in seams),
					windowGpu, holePrefix,
				)
			}
			if (clip.curves.isEmpty()) {
				Text(
					tr("animation.editor.noTracks"),
					color = colors.textMuted,
					style = typography.caption.copy(fontSize = 10.sp),
					modifier = Modifier.padding(8.dp),
				)
			}
		}
	}
}

/** What the timeline aids say about one track. */
private data class TrackAids(val bookmarked: Boolean, val shy: Boolean, val frozen: Float?, val seam: Boolean)

@Composable
private fun TrackRow(
	viewModel: PSD2LiveViewModel,
	clip: MotionClip,
	curve: MotionCurve,
	row: Int,
	index: Int,
	parameter: Parameter?,
	marks: List<Float>,
	trackAids: TrackAids,
	windowGpu: WindowGpu?,
	holePrefix: String,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val editor = viewModel.motionEditor
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val focused = editor.focusedCurve == curve.parameterId
	val hasSelection = editor.selection.any { it.parameterId == curve.parameterId }
	val rowTint = when {
		focused -> colors.selection
		hasSelection -> colors.accent.copy(alpha = 0.08f)
		hovered -> colors.controlHover.copy(alpha = 0.5f)
		row % 2 == 1 -> colors.windowBackground.copy(alpha = 0.25f)
		else -> Color.Transparent
	}
	val rowBgArgb = compositeOverArgb(rowTint.toSkiaArgb(), colors.panelBackground.toSkiaArgb())
	Row(
		Modifier.fillMaxWidth().height(ROW_HEIGHT)
			.background(rowTint)
			.hoverable(interaction)
			.clickable(interactionSource = interaction, indication = null) {
				viewModel.focusMotionCurve(if (focused) null else curve.parameterId)
			}
			.padding(start = 6.dp, end = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(5.dp),
	) {
		Box(Modifier.size(7.dp).clip(CircleShape).background(motionCurveColor(index)))
		if (parameter != null && marks.isNotEmpty()) Canvas(Modifier.width(36.dp).height(12.dp)) {
			drawLine(colors.textMuted, Offset(0f, size.height / 2), Offset(size.width, size.height / 2))
			for (value in marks) {
				val x = MotionTimelineGeometry.normalize(value, parameter.min..parameter.max) * size.width
				drawLine(motionCurveColor(index), Offset(x, 1f), Offset(x, size.height - 1f), 1.5f)
			}
		}
		Text(
			parameter?.name?.ifBlank { null } ?: curve.parameterId,
			color = when {
				parameter == null -> colors.warning
				focused -> colors.selectionText
				trackAids.frozen != null -> colors.textMuted
				else -> colors.textPrimary
			},
			style = typography.caption.copy(fontSize = 10.5.sp),
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		if (windowGpu != null && windowGpu.composited.value) {
			val resources = remember { MonoValueSkiaResources(fontSizeSp = 9.5f) }
			val latestCurve by rememberUpdatedState(curve)
			val latestClip by rememberUpdatedState(clip)
			val latestFrozen by rememberUpdatedState(trackAids.frozen)
			val textColorArgb = (if (trackAids.seam) colors.warning else colors.textMuted).toSkiaArgb()
			LiveCompositedHole(
				modifier = Modifier.width(38.dp).height(16.dp),
				gpu = windowGpu,
				viewId = "$holePrefix:trackval:${curve.parameterId}",
				enabled = true,
				closeables = resources,
				onFallbackDraw = {
					drawIntoCanvas { canvas ->
						val activeClip = editor.effectiveClip(latestClip)
						val activeCurve = if (activeClip === latestClip) latestCurve else activeClip.curve(latestCurve.parameterId) ?: latestCurve
						val v = latestFrozen ?: MotionClips.sample(activeCurve, editor.livePlayhead.coerceIn(0f, activeClip.duration))
						resources.painter.draw(canvas.skiaCanvas, v, textColorArgb, 0f, size.width, size.height, density, fontScale)
					}
				},
				onSkiaDraw = { canvas, w, h, d, fs ->
					resources.bgPaint.color = rowBgArgb
					canvas.drawRect(SkiaRect.makeWH(w, h), resources.bgPaint)
					val activeClip = editor.effectiveClip(latestClip)
					val activeCurve = if (activeClip === latestClip) latestCurve else activeClip.curve(latestCurve.parameterId) ?: latestCurve
					val v = latestFrozen ?: MotionClips.sample(activeCurve, editor.livePlayhead.coerceIn(0f, activeClip.duration))
					resources.painter.draw(canvas, v, textColorArgb, 0f, w, h, d, fs)
				},
			)
		} else {
			Text(
				"%.2f".format(trackAids.frozen ?: MotionClips.sample(curve, editor.playhead.coerceIn(0f, clip.duration))),
				color = if (trackAids.seam) colors.warning else colors.textMuted,
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				maxLines = 1,
			)
		}
		CompactIconButton(
			onClick = { viewModel.toggleMotionBookmark(curve.parameterId) },
			tooltip = tr(if (trackAids.bookmarked) "animation.editor.unbookmark" else "animation.editor.bookmark"),
			size = 16.dp,
		) { IconBookmark(trackAids.bookmarked, tint = if (trackAids.bookmarked) colors.accent else colors.textMuted) }
		CompactIconButton(
			onClick = { viewModel.toggleMotionShy(curve.parameterId) },
			tooltip = tr(if (trackAids.shy) "animation.editor.unshy" else "animation.editor.shy"),
			size = 16.dp,
		) { IconShy(trackAids.shy, tint = if (trackAids.shy) colors.accent else colors.textMuted) }
		CompactIconButton(
			onClick = { viewModel.toggleMotionFreeze(curve.parameterId) },
			tooltip = trackAids.frozen?.let { tr("animation.editor.thaw") + " · " + tr("animation.editor.frozen", "%.2f".format(it)) }
				?: tr("animation.editor.freeze"),
			size = 16.dp,
		) { IconFreeze(trackAids.frozen != null, tint = if (trackAids.frozen != null) colors.accent else colors.textMuted) }
		// Key the curve at the playhead with its current value.
		CompactIconButton(
			onClick = { viewModel.setMotionKey(curve.parameterId, editor.livePlayhead) },
			enabled = trackAids.frozen == null,
			tooltip = tr("animation.editor.addKey"),
			size = 18.dp,
		) { KeyGlyph(MotionInterpolation.BEZIER, colors.textMuted, 7.dp) }
		CompactIconButton(
			onClick = { viewModel.removeMotionCurve(curve.parameterId) },
			tooltip = tr("animation.editor.removeTrack"),
			size = 18.dp,
		) { IconClose(modifier = Modifier.size(9.dp), tint = if (hovered) colors.textPrimary else colors.textMuted) }
	}
}

@Composable
private fun KeyGlyph(interpolation: MotionInterpolation, tint: Color, size: Dp) {
	Canvas(Modifier.size(size)) { drawKey(interpolation, center, this.size.minDimension / 2f, tint, null) }
}
