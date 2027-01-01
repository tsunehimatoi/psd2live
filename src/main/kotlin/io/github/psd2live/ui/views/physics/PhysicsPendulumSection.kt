/**
 * Pendulum segment selector bar and dynamics sliders (length, shakiness, reaction, settling).
 */
package io.github.psd2live.ui.views.physics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.algorithms.physics.PhysicsSegment
import io.github.psd2live.algorithms.physics.RigPhysicsEdit
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactToggleChip
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.views.IconArrowVertical
import io.github.psd2live.ui.theme.LocalToolColors

/**
 * Which pendulum the sliders edit (all or one), and the pendulum list itself: add one below the selected
 * (or at the tip), remove the selected (or the last), move the selected up or down.
 */
@Composable
internal fun SegmentBar(
	count: Int,
	selected: Int?,
	onSelect: (Int?) -> Unit,
	onAdd: () -> Unit,
	onRemove: () -> Unit,
	onMove: (Int) -> Unit,
) {
	val colors = LocalToolColors.current
	@Composable
	fun Action(tooltip: String, enabled: Boolean, onClick: () -> Unit, icon: @Composable () -> Unit) =
		CompactIconButton(onClick = onClick, size = 20.dp, enabled = enabled, tooltip = tooltip, content = icon)
	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
		FieldLabel(tr("physics.segments"), width = 76, tooltip = tr("physics.segments.tip"))
		CompactToggleChip(tr("physics.segments.all"), selected == null, { onSelect(null) }, showCheckWhenSelected = false, height = 20.dp)
		if (count <= 6) {
			for (i in 0 until count) {
				CompactToggleChip("${i + 1}", selected == i, { onSelect(i) }, showCheckWhenSelected = false, height = 20.dp)
			}
		} else {
			CompactDropdown((0 until count).toList(), selected ?: 0, { onSelect(it) }, itemLabel = { "${it + 1}" },
				modifier = Modifier.width(48.dp), height = 20.dp)
		}
		Spacer(Modifier.weight(1f))
		Action(tr("physics.moveSegmentUp"), selected != null && selected > 0, { onMove(-1) }) { IconArrowVertical(up = true, tint = colors.textMuted) }
		Action(tr("physics.moveSegmentDown"), selected != null && selected < count - 1, { onMove(1) }) { IconArrowVertical(up = false, tint = colors.textMuted) }
		Action(tr("physics.addSegment"), count < RigPhysicsEdit.MAX_SEGMENTS, onAdd) { IconAdd(modifier = Modifier.size(10.dp), tint = colors.textPrimary) }
		Action(tr("physics.removeSegment"), count > 1, onRemove) { IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted) }
	}
}

/** Length, shakiness, reaction and settling of the chosen segment, or of every segment at once. */
@Composable
internal fun DynamicsSliders(
	runtime: PendulumRuntime,
	setting: RigPhysicsEdit,
	segment: Int?,
	commitSetting: (RigPhysicsEdit) -> Unit,
) {
	fun current(): RigPhysicsEdit = runtime.currentSetting(setting)
	fun shown(s: RigPhysicsEdit): PhysicsSegment = segment?.let { s.segments.getOrNull(it) } ?: s.segments.firstOrNull() ?: PhysicsSegment()
	val baseShown = shown(setting)
	fun startDraft() = runtime.beginDraft(current())
	fun finishDraft() = runtime.finishDraft(commitSetting)
	fun setSegment(change: (PhysicsSegment) -> PhysicsSegment) {
		runtime.updateDraft { s ->
			s.copy(segments = s.segments.mapIndexed { i, g -> if (segment == null || segment == i) change(g) else g })
		}
	}
	if (segment == null) {
		SliderRow(
			title = tr("physics.totalLength"),
			value = setting.totalLength,
			range = 0.5f..60f,
			format = "%.1f",
			runtime = runtime,
			liveValue = { current().totalLength },
			onDragStart = ::startDraft,
			onDragChange = { v -> runtime.updateDraft { it.withTotalLength(v) } },
			onDragFinish = ::finishDraft,
		)
	} else {
		SliderRow(
			title = tr("physics.length"),
			value = baseShown.length,
			range = 0.2f..30f,
			format = "%.1f",
			runtime = runtime,
			liveValue = { shown(current()).length },
			onDragStart = ::startDraft,
			onDragChange = { v -> setSegment { it.copy(length = v) } },
			onDragFinish = ::finishDraft,
		)
	}
	SliderRow(
		title = tr("physics.shakiness"),
		value = baseShown.mobility,
		range = 0f..1f,
		runtime = runtime,
		liveValue = { shown(current()).mobility },
		onDragStart = ::startDraft,
		onDragChange = { v -> setSegment { it.copy(mobility = v) } },
		onDragFinish = ::finishDraft,
	)
	SliderRow(
		title = tr("physics.reactionSpeed"),
		value = baseShown.delay,
		range = 0.05f..3f,
		runtime = runtime,
		liveValue = { shown(current()).delay },
		onDragStart = ::startDraft,
		onDragChange = { v -> setSegment { it.copy(delay = v) } },
		onDragFinish = ::finishDraft,
	)
	SliderRow(
		title = tr("physics.convergenceSpeed"),
		value = baseShown.acceleration,
		range = 0f..5f,
		runtime = runtime,
		liveValue = { shown(current()).acceleration },
		onDragStart = ::startDraft,
		onDragChange = { v -> setSegment { it.copy(acceleration = v) } },
		onDragFinish = ::finishDraft,
	)
}
