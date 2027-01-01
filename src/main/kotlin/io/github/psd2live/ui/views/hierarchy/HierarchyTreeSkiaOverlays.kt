/** Sparse Compose overlays (root drop banner, context menus, mask and draw-order popovers) for the hierarchy tree. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.DrawOrderPopover
import io.github.psd2live.ui.components.IconMoveToRoot
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.roundToInt

/** Drop-to-root banner shown exclusively while an active hierarchy drag is in progress. */
@Composable
internal fun HierarchyRootDropBanner(
	isRootTarget: Boolean,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier = modifier
			.fillMaxWidth()
			.padding(horizontal = 6.dp, vertical = 2.dp)
			.background(
				if (isRootTarget) colors.accent.copy(alpha = 0.28f) else colors.panelElevated.copy(alpha = 0.90f),
				RoundedCornerShape(3.dp),
			)
			.border(
				BorderStroke(1.2.dp, if (isRootTarget) colors.accent else colors.divider),
				RoundedCornerShape(3.dp),
			)
			.padding(horizontal = 8.dp, vertical = 3.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.SpaceBetween,
	) {
		Row(
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			IconMoveToRoot(
				modifier = Modifier.size(11.dp),
				tint = if (isRootTarget) colors.accent else colors.textMuted,
			)
			Text(
				text = if (isRootTarget) tr("canvas.hierarchy.dropToRoot") else tr("canvas.hierarchy.root"),
				style = typography.caption.copy(
					fontSize = 10.5.sp,
					fontWeight = if (isRootTarget) FontWeight.Bold else FontWeight.Medium,
				),
				color = if (isRootTarget) colors.accent else colors.textPrimary,
			)
		}
		if (isRootTarget) {
			Text(
				text = "↳ ${tr("canvas.hierarchy.moveToRoot")}",
				style = typography.caption.copy(
					fontSize = 9.5.sp,
					fontWeight = FontWeight.Bold,
				),
				color = colors.accent,
			)
		}
	}
}

/** Hosts at most one active context menu or popover over the Skia hierarchy tree viewport. */
@Composable
internal fun HierarchyTreeActiveOverlayHost(
	activeOverlay: ActiveTreeOverlay?,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	expandedMap: MutableMap<String, Boolean>,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	relations: HierarchyRelationIndex,
	relationUi: HierarchyRelationUiContext,
	editable: Boolean,
	modifierOwnership: HierarchyModifierOwnership,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)?,
	onUpdateOverlay: (ActiveTreeOverlay?) -> Unit,
) {
	when (val overlay = activeOverlay) {
		is ActiveTreeOverlay.ReferenceContextMenu -> {
			PressMenu(expanded = true, onDismissRequest = { onUpdateOverlay(null) }, press = overlay.offset) {
				ReferenceMenu(overlay.ref, state, viewModel) { onUpdateOverlay(null) }
			}
		}
		is ActiveTreeOverlay.DeformerContextMenu -> {
			val chain = overlay.row.chain
			val tailId = chain.tail.id.raw
			PressMenu(expanded = true, onDismissRequest = { onUpdateOverlay(null) }, press = overlay.offset) {
				DeformerMenu(
					deformer = overlay.focusDeformer,
					chainIds = chain.deformers.map { it.id.raw },
					state = state,
					viewModel = viewModel,
					close = { onUpdateOverlay(null) },
					expandBranch = {
						chain.deformers.forEach { expandedMap[it.id.raw] = true }
						fun expandRecursive(id: String) {
							expandedMap[id] = true
							deformerChildrenMap[id]?.forEach { expandRecursive(it.id.raw) }
						}
						expandRecursive(tailId)
					},
					collapseBranch = { chain.deformers.forEach { expandedMap[it.id.raw] = false } },
					onRequestCreate = onRequestCreate,
					modifierOwnership = modifierOwnership,
				)
			}
		}
		is ActiveTreeOverlay.DrawableContextMenu -> {
			PressMenu(expanded = true, onDismissRequest = { onUpdateOverlay(null) }, press = overlay.offset) {
				if (overlay.reference != null) {
					ReferenceMenu(overlay.reference, state, viewModel) { onUpdateOverlay(null) }
				} else {
					ArtMeshMenu(
						drawable = overlay.drawable,
						layerId = overlay.layerId,
						parentId = overlay.actualParentDeformer,
						state = state,
						viewModel = viewModel,
						close = { onUpdateOverlay(null) },
						onRequestCreate = onRequestCreate,
						selectionCount = overlay.selectionCount,
						onOpenMaskPopover = {
							onUpdateOverlay(ActiveTreeOverlay.MaskPopover(overlay.drawable, overlay.offset))
						},
						modifierOwnership = modifierOwnership,
					)
				}
			}
		}
		is ActiveTreeOverlay.MaskPopover -> {
			Popup(
				alignment = Alignment.TopStart,
				offset = IntOffset(overlay.offset.x.roundToInt().coerceAtLeast(8), overlay.offset.y.roundToInt().coerceAtLeast(8)),
				onDismissRequest = { onUpdateOverlay(null) },
				properties = PopupProperties(focusable = true),
			) {
				DrawableMaskPopover(
					drawable = overlay.drawable,
					binding = relations.maskBindingOf(overlay.drawable.id.raw),
					allDrawables = relationUi.allDrawables,
					relations = relations,
					editable = editable,
					onApplyMask = { maskId, replace, invert -> viewModel.applyClipMask(listOf(overlay.drawable.id.raw), maskId, replace, invert) },
					onRemoveMask = { maskId -> viewModel.removeClipMask(overlay.drawable.id.raw, maskId) },
					onSetInvert = { inv -> viewModel.setInvertMask(listOf(overlay.drawable.id.raw), inv) },
					onClearMasks = { viewModel.clearClipMasks(listOf(overlay.drawable.id.raw)) },
					onPickFromCanvas = { viewModel.beginClipMaskPick(overlay.drawable.id.raw) },
					onRevealDrawable = relationUi.onRevealDrawable,
					onDismiss = { onUpdateOverlay(null) },
				)
			}
		}
		is ActiveTreeOverlay.DrawOrderOverlay -> {
			val currentOrder = state.getEffectiveDrawOrder(overlay.drawable.id.raw, overlay.targetId, overlay.drawable.drawOrder)
			val isOverridden = overlay.targetId in state.drawOrderOverrides || overlay.drawable.id.raw in state.drawOrderOverrides
			DrawOrderPopover(
				targetId = overlay.targetId,
				targetName = overlay.drawable.name,
				currentOrder = currentOrder,
				defaultOrder = overlay.drawable.drawOrder,
				isOverridden = isOverridden,
				anchorOffset = overlay.offset,
				onApply = { next -> viewModel.setLayerDrawOrder(overlay.targetId, next) },
				onReset = { viewModel.resetLayerDrawOrder(overlay.targetId) },
				onDismiss = { onUpdateOverlay(null) },
			)
		}
		null -> Unit
	}
}
