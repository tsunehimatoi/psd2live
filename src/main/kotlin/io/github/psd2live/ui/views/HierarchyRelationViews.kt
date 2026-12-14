package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.components.AppMenuHeader
import io.github.psd2live.ui.components.AppMenuItem
import io.github.psd2live.ui.components.AppMenuPanel
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.ICON_FINE
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import kotlin.math.abs

// -----------------------------------------------------------------------------
// 18-unit grid IconPen icons for masks, glues, depth splits and view modes
// -----------------------------------------------------------------------------

/** PS-inspired bent clipping arrow entering a target mask. */
@Composable
internal fun IconClipMask(modifier: Modifier = Modifier.size(12.dp), tint: Color = LocalToolColors.current.accent) {
	GridIcon(modifier, tint) {
		outline(path {
			m(4f, 3.5f)
			l(4f, 11.5f)
			l(13.5f, 11.5f)
		})
		chevron(14f, 11.5f, 1f, 0f, length = 3.2f)
	}
}

/** Inverted mask: bent clipping arrow paired with a cutout hollow ring (visible outside the mask). */
@Composable
internal fun IconInvertMask(modifier: Modifier = Modifier.size(12.dp), tint: Color = LocalToolColors.current.warning) {
	GridIcon(modifier, tint) {
		outline(path {
			m(3.5f, 3.5f)
			l(3.5f, 11f)
			l(8.5f, 11f)
		})
		ring(12.5f, 11f, 3.3f)
		line(10.3f, 13.2f, 14.7f, 8.8f, width = ICON_FINE)
	}
}

/** Mask source container: dashed containment frame indicating other drawables clip to this mesh. */
@Composable
internal fun IconMaskSource(modifier: Modifier = Modifier.size(12.dp), tint: Color = LocalToolColors.current.accent) {
	GridIcon(modifier, tint) {
		box(3f, 3f, 12f, 12f, r = 2f, dash = floatArrayOf(2.6f, 2f))
		fillBox(6.2f, 6.2f, 5.6f, 5.6f, r = 1f, tint = soft)
		box(6.2f, 6.2f, 5.6f, 5.6f, r = 1f, width = ICON_FINE)
	}
}

/** Glue link: two interlocked rings welded together. */
@Composable
internal fun IconGlueLink(modifier: Modifier = Modifier.size(12.dp), tint: Color = LocalToolColors.current.textMuted) {
	GridIcon(modifier, tint) {
		ring(6.5f, 9f, 3.6f)
		ring(11.5f, 9f, 3.6f)
	}
}

/** Depth split: front and back stacked slices sandwiching middle layers. */
@Composable
internal fun IconDepthSplit(modifier: Modifier = Modifier.size(12.dp), tint: Color = LocalToolColors.current.textMuted) {
	GridIcon(modifier, tint) {
		panel(3f, 3f, 9f, 5.5f, r = 1f, width = ICON_FINE)
		panel(6f, 9.5f, 9f, 5.5f, r = 1f, width = ICON_FINE)
	}
}

/** Icon for each of the three hierarchy tree view modes. */
@Composable
internal fun IconHierarchyViewMode(mode: HierarchyViewMode, tint: Color, modifier: Modifier = Modifier.size(13.dp)) {
	GridIcon(modifier, tint) {
		when (mode) {
			HierarchyViewMode.NATIVE -> {
				// Clean plain tree
				line(3f, 4.5f, 14.5f, 4.5f)
				line(6f, 9f, 14.5f, 9f)
				line(6f, 13.5f, 14.5f, 13.5f)
				line(3.5f, 6.5f, 3.5f, 13.5f, width = ICON_FINE)
			}
			HierarchyViewMode.HYBRID -> {
				// Tree on left + relation arc on right
				line(2.5f, 4.5f, 10.5f, 4.5f)
				line(5f, 9f, 10.5f, 9f)
				line(5f, 13.5f, 10.5f, 13.5f)
				outline(path {
					m(12.5f, 4.5f)
					q(16.5f, 9f, 12.5f, 13.5f)
				}, width = ICON_FINE)
			}
			HierarchyViewMode.COMPACT -> {
				// Smart grouped container box
				panel(2.5f, 3f, 13f, 6.5f, r = 1.2f, width = ICON_FINE)
				line(5f, 6.2f, 13f, 6.2f, width = ICON_FINE)
				panel(4.5f, 11.5f, 11f, 3.8f, r = 1f, width = ICON_FINE)
			}
		}
	}
}

// -----------------------------------------------------------------------------
// Toolbar 3-state view mode switcher
// -----------------------------------------------------------------------------

@Composable
internal fun HierarchyViewModeButton(
	mode: HierarchyViewMode,
	onChange: (HierarchyViewMode) -> Unit,
) {
	val colors = LocalToolColors.current
	var open by remember { mutableStateOf(false) }
	val tooltip = "${tr("canvas.hierarchy.viewMode")}: ${tr(mode.labelKey)}"
	Box(contentAlignment = Alignment.Center) {
		PanelToolButton(
			label = tr("canvas.hierarchy.viewMode"),
			showLabel = false,
			onClick = { open = !open },
			enabled = true,
			active = open,
			tooltip = tooltip,
		) {
			IconHierarchyViewMode(
				mode = mode,
				tint = if (mode == HierarchyViewMode.NATIVE) colors.textMuted else colors.accent,
			)
		}
		if (open) {
			Popup(
				alignment = Alignment.BottomEnd,
				offset = IntOffset(0, 4),
				onDismissRequest = { open = false },
				properties = PopupProperties(focusable = true),
			) {
				AppMenuPanel(Modifier.widthIn(min = 210.dp, max = 280.dp)) {
					AppMenuHeader(tr("canvas.hierarchy.viewMode"))
					for (option in HierarchyViewMode.entries) {
						AppMenuItem(
							text = tr(option.labelKey),
							icon = { tint -> IconHierarchyViewMode(option, tint) },
							isChecked = option == mode,
							onClick = {
								onChange(option)
								open = false
							},
						)
					}
					AppMenuHeader(tr(mode.descKey))
				}
			}
		}
	}
}

// -----------------------------------------------------------------------------
// Drag-drop prompt menu when target drawable already has masks
// -----------------------------------------------------------------------------

internal data class PendingClipDrop(
	val targetDrawableIds: List<String>,
	val targetDisplayName: String,
	val maskDrawableId: String,
	val maskDisplayName: String,
	val dropOffset: Offset,
)

@Composable
internal fun ClipDropChoiceMenu(
	pending: PendingClipDrop,
	onApply: (replace: Boolean, invert: Boolean) -> Unit,
	onDismiss: () -> Unit,
) {
	val rows = listOf<Triple<Boolean, Boolean, @Composable () -> Unit>>(
		Triple(false, false) {
			FloatingMenuSection(tr("canvas.hierarchy.maskDropTitle", pending.targetDisplayName, pending.maskDisplayName))
		},
		Triple(true, false) {
			FloatingMenuRow(
				label = tr("canvas.hierarchy.maskDropAppend"),
				onClick = { onApply(false, false) },
				icon = { IconClipMask(Modifier.size(12.dp), it) },
			)
		},
		Triple(true, false) {
			FloatingMenuRow(
				label = tr("canvas.hierarchy.maskDropReplace"),
				onClick = { onApply(true, false) },
				icon = { IconClipMask(Modifier.size(12.dp), it) },
			)
		},
		Triple(true, false) {
			FloatingMenuRow(
				label = tr("canvas.hierarchy.maskDropAppendInvert"),
				onClick = { onApply(false, true) },
				icon = { IconInvertMask(Modifier.size(12.dp), it) },
			)
		},
		Triple(true, false) {
			FloatingMenuRow(
				label = tr("canvas.hierarchy.maskDropReplaceInvert"),
				onClick = { onApply(true, true) },
				icon = { IconInvertMask(Modifier.size(12.dp), it) },
			)
		},
	)
	PressMenu(expanded = true, onDismissRequest = onDismiss, press = pending.dropOffset) {
		GlidingColumn(Modifier.width(248.dp), rows.size, { rows[it].first }, dangers = { rows[it].second }) {
			rows[it].third()
		}
	}
}

// -----------------------------------------------------------------------------
// Inline quick mask popover (on a masked drawable) & members popover (on a mask source)
// -----------------------------------------------------------------------------

@Composable
internal fun DrawableMaskPopover(
	drawable: Drawable,
	binding: MaskBinding?,
	allDrawables: List<Drawable>,
	relations: HierarchyRelationIndex,
	editable: Boolean,
	onApplyMask: (maskId: String, replace: Boolean, invert: Boolean?) -> Unit,
	onRemoveMask: (maskId: String) -> Unit,
	onSetInvert: (Boolean) -> Unit,
	onClearMasks: () -> Unit,
	onPickFromCanvas: () -> Unit,
	onRevealDrawable: (String) -> Unit,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var filter by remember { mutableStateOf("") }
	val currentMaskIds = binding?.maskIds.orEmpty()
	val inverted = binding?.invert == true

	AppMenuPanel(Modifier.width(268.dp).padding(6.dp)) {
		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			// Header
			Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
				Text(
					text = tr("canvas.hierarchy.maskPopoverTitle", drawable.name),
					style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				if (currentMaskIds.isNotEmpty() && editable) {
					Text(
						text = tr("canvas.hierarchy.maskClear"),
						style = typography.caption.copy(fontSize = 10.sp),
						color = colors.error,
						modifier = Modifier
							.handCursor()
							.clickable {
								onClearMasks()
								onDismiss()
							}
							.padding(horizontal = 4.dp, vertical = 2.dp),
					)
				}
			}

			// Mode segmented switch: Clip (inside) vs Invert (outside)
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.background(colors.controlBackground, RoundedCornerShape(4.dp))
					.border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(4.dp))
					.padding(2.dp),
				horizontalArrangement = Arrangement.spacedBy(2.dp),
			) {
				MaskModeSegment(
					label = tr("canvas.hierarchy.maskModeNormal"),
					selected = !inverted,
					enabled = editable && currentMaskIds.isNotEmpty(),
					accent = colors.accent,
					modifier = Modifier.weight(1f),
					onClick = { onSetInvert(false) },
				)
				MaskModeSegment(
					label = tr("canvas.hierarchy.maskModeInvert"),
					selected = inverted,
					enabled = editable && currentMaskIds.isNotEmpty(),
					accent = colors.warning,
					modifier = Modifier.weight(1f),
					onClick = { onSetInvert(true) },
				)
			}

			// Current masks list
			if (currentMaskIds.isNotEmpty()) {
				Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
					for (maskId in currentMaskIds) {
						Row(
							modifier = Modifier
								.fillMaxWidth()
								.background(colors.panelElevated, RoundedCornerShape(3.dp))
								.padding(horizontal = 6.dp, vertical = 3.dp),
							verticalAlignment = Alignment.CenterVertically,
							horizontalArrangement = Arrangement.spacedBy(6.dp),
						) {
							IconMaskSource(
								modifier = Modifier.size(11.dp),
								tint = if (inverted) colors.warning else colors.accent,
							)
							Text(
								text = relations.nameOf(maskId),
								style = typography.body.copy(fontSize = 11.sp),
								color = colors.textPrimary,
								maxLines = 1,
								overflow = TextOverflow.Ellipsis,
								modifier = Modifier
									.weight(1f)
									.handCursor()
									.clickable {
										onRevealDrawable(maskId)
										onDismiss()
									},
							)
							if (editable) {
								Box(
									modifier = Modifier
										.size(16.dp)
										.handCursor()
										.clickable { onRemoveMask(maskId) },
									contentAlignment = Alignment.Center,
								) {
									IconClose(Modifier.size(9.dp), colors.textMuted)
								}
							}
						}
					}
				}
			}

			// Add mask picker
			if (editable) {
				Row(
					modifier = Modifier.fillMaxWidth(),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(4.dp),
				) {
					CompactTextField(
						value = filter,
						onValueChange = { filter = it },
						placeholder = tr("canvas.hierarchy.maskSearchPlaceholder"),
						modifier = Modifier.weight(1f),
						height = 22.dp,
					)
					CompactButton(
						text = tr("canvas.hierarchy.maskPickCanvas"),
						onClick = {
							onDismiss()
							onPickFromCanvas()
						},
						height = 22.dp,
					)
				}
				val candidates = remember(allDrawables, drawable.id, currentMaskIds, filter) {
					val q = filter.trim()
					allDrawables.filter { d ->
						d.id != drawable.id &&
							d.mesh != null &&
							!relations.wouldCreateMaskCycle(drawable.id.raw, d.id.raw) &&
							(q.isEmpty() || d.name.contains(q, ignoreCase = true) || d.id.raw.contains(q, ignoreCase = true))
					}
				}
				Column(
					modifier = Modifier
						.fillMaxWidth()
						.heightIn(max = 170.dp)
						.verticalScroll(rememberScrollState()),
				) {
					for (cand in candidates) {
						val checked = cand.id.raw in currentMaskIds
						AppMenuItem(
							text = cand.name,
							isChecked = checked,
							onClick = {
								if (checked) onRemoveMask(cand.id.raw)
								else onApplyMask(cand.id.raw, false, null)
							},
						)
					}
				}
			}
		}
	}
}

@Composable
internal fun MaskSourceMembersPopover(
	maskDrawable: Drawable,
	members: List<MaskedMember>,
	allDrawables: List<Drawable>,
	relations: HierarchyRelationIndex,
	editable: Boolean,
	onAddMember: (targetDrawableId: String) -> Unit,
	onRemoveMember: (targetDrawableId: String) -> Unit,
	onRevealDrawable: (String) -> Unit,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var filter by remember { mutableStateOf("") }
	val memberIds = remember(members) { members.mapTo(HashSet()) { it.drawableId } }

	AppMenuPanel(Modifier.width(268.dp).padding(6.dp)) {
		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			Text(
				text = tr("canvas.hierarchy.maskMembersTitle", maskDrawable.name, members.size),
				style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
			if (members.isNotEmpty()) {
				Column(
					modifier = Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState()),
					verticalArrangement = Arrangement.spacedBy(2.dp),
				) {
					for (member in members) {
						Row(
							modifier = Modifier
								.fillMaxWidth()
								.background(colors.panelElevated, RoundedCornerShape(3.dp))
								.padding(horizontal = 6.dp, vertical = 3.dp),
							verticalAlignment = Alignment.CenterVertically,
							horizontalArrangement = Arrangement.spacedBy(6.dp),
						) {
							if (member.invert) IconInvertMask(Modifier.size(11.dp), colors.warning)
							else IconClipMask(Modifier.size(11.dp), colors.accent)
							Text(
								text = relations.nameOf(member.drawableId),
								style = typography.body.copy(fontSize = 11.sp),
								color = colors.textPrimary,
								maxLines = 1,
								overflow = TextOverflow.Ellipsis,
								modifier = Modifier
									.weight(1f)
									.handCursor()
									.clickable {
										onRevealDrawable(member.drawableId)
										onDismiss()
									},
							)
							if (editable) {
								Box(
									modifier = Modifier
										.size(16.dp)
										.handCursor()
										.clickable { onRemoveMember(member.drawableId) },
									contentAlignment = Alignment.Center,
								) {
									IconClose(Modifier.size(9.dp), colors.textMuted)
								}
							}
						}
					}
				}
			}
			if (editable) {
				CompactTextField(
					value = filter,
					onValueChange = { filter = it },
					placeholder = tr("canvas.hierarchy.maskAddMemberPlaceholder"),
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
				val candidates = remember(allDrawables, maskDrawable.id, memberIds, filter) {
					val q = filter.trim()
					allDrawables.filter { d ->
						d.id != maskDrawable.id &&
							d.mesh != null &&
							d.id.raw !in memberIds &&
							!relations.wouldCreateMaskCycle(d.id.raw, maskDrawable.id.raw) &&
							(q.isEmpty() || d.name.contains(q, ignoreCase = true))
					}
				}
				Column(
					modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp).verticalScroll(rememberScrollState()),
				) {
					for (cand in candidates) {
						AppMenuItem(
							text = cand.name,
							onClick = { onAddMember(cand.id.raw) },
						)
					}
				}
			}
		}
	}
}

@Composable
private fun MaskModeSegment(
	label: String,
	selected: Boolean,
	enabled: Boolean,
	accent: Color,
	modifier: Modifier = Modifier,
	onClick: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Box(
		modifier = modifier
			.background(if (selected) accent.copy(alpha = 0.20f) else Color.Transparent, RoundedCornerShape(3.dp))
			.then(if (enabled) Modifier.handCursor().clickable(onClick = onClick) else Modifier)
			.padding(horizontal = 6.dp, vertical = 3.dp),
		contentAlignment = Alignment.Center,
	) {
		Text(
			text = label,
			style = typography.caption.copy(
				fontSize = 10.sp,
				fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
			),
			color = when {
				!enabled -> colors.textDisabled
				selected -> accent
				else -> colors.textMuted
			},
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
		)
	}
}

// -----------------------------------------------------------------------------
// Native-mode external relations drawer (Glues & Depth Splits outside the tree)
// -----------------------------------------------------------------------------

@Composable
internal fun HierarchyExternalRelationsDrawer(
	relations: HierarchyRelationIndex,
	selectedDrawableIds: Set<String>,
	onSelectDrawables: (List<String>) -> Unit,
	modifier: Modifier = Modifier,
) {
	val hasGlues = relations.standaloneGlues.isNotEmpty()
	val hasDepthSplits = relations.depthSplits.isNotEmpty()
	if (!hasGlues && !hasDepthSplits) return

	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var expanded by remember { mutableStateOf(true) }

	Column(
		modifier = modifier
			.fillMaxWidth()
			.background(colors.panelElevated.copy(alpha = 0.55f))
			.border(BorderStroke(1.dp, colors.divider)),
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(22.dp)
				.handCursor()
				.clickable { expanded = !expanded }
				.padding(horizontal = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(5.dp),
		) {
			IconChevron(expanded = expanded, modifier = Modifier.size(9.dp), tint = colors.textMuted)
			IconGlueLink(Modifier.size(11.dp), colors.textMuted)
			Text(
				text = tr(
					"canvas.hierarchy.externalRelationsHeader",
					relations.standaloneGlues.size,
					relations.depthSplits.size,
				),
				style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
				color = colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
		}
		if (expanded) {
			Column(
				modifier = Modifier
					.fillMaxWidth()
					.heightIn(max = 124.dp)
					.verticalScroll(rememberScrollState())
					.padding(horizontal = 4.dp, vertical = 2.dp),
				verticalArrangement = Arrangement.spacedBy(1.dp),
			) {
				for (glue in relations.standaloneGlues) {
					val active = glue.meshA in selectedDrawableIds || glue.meshB in selectedDrawableIds
					Row(
						modifier = Modifier
							.fillMaxWidth()
							.height(19.dp)
							.background(
								if (active) colors.selection.copy(alpha = 0.65f) else Color.Transparent,
								RoundedCornerShape(3.dp),
							)
							.handCursor()
							.clickable { onSelectDrawables(listOf(glue.meshA, glue.meshB)) }
							.padding(horizontal = 6.dp),
						verticalAlignment = Alignment.CenterVertically,
						horizontalArrangement = Arrangement.spacedBy(5.dp),
					) {
						IconGlueLink(
							Modifier.size(10.dp),
							if (active) colors.selectionText else colors.accent.copy(alpha = 0.8f),
						)
						Text(
							text = "${relations.nameOf(glue.meshA)} ↔ ${relations.nameOf(glue.meshB)}",
							style = typography.caption.copy(fontSize = 10.5.sp),
							color = if (active) colors.selectionText else colors.textPrimary,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
							modifier = Modifier.weight(1f),
						)
						Text(
							text = tr("canvas.hierarchy.gluePairsShort", glue.pairCount),
							style = typography.caption.copy(fontSize = 9.5.sp),
							color = if (active) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
							maxLines = 1,
						)
					}
				}
				for (pair in relations.depthSplits) {
					val active = pair.backDrawableId in selectedDrawableIds || pair.frontDrawableId in selectedDrawableIds
					Row(
						modifier = Modifier
							.fillMaxWidth()
							.height(19.dp)
							.background(
								if (active) colors.selection.copy(alpha = 0.65f) else Color.Transparent,
								RoundedCornerShape(3.dp),
							)
							.handCursor()
							.clickable { onSelectDrawables(listOf(pair.backDrawableId, pair.frontDrawableId)) }
							.padding(horizontal = 6.dp),
						verticalAlignment = Alignment.CenterVertically,
						horizontalArrangement = Arrangement.spacedBy(5.dp),
					) {
						IconDepthSplit(
							Modifier.size(10.dp),
							if (active) colors.selectionText else colors.warning.copy(alpha = 0.85f),
						)
						Text(
							text = "${relations.nameOf(pair.backDrawableId)} ↔ ${relations.nameOf(pair.frontDrawableId)}",
							style = typography.caption.copy(fontSize = 10.5.sp),
							color = if (active) colors.selectionText else colors.textPrimary,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
							modifier = Modifier.weight(1f),
						)
						Text(
							text = tr("canvas.hierarchy.depthSplitBadge"),
							style = typography.caption.copy(fontSize = 9.5.sp),
							color = if (active) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
							maxLines = 1,
						)
					}
				}
			}
		}
	}
}

// -----------------------------------------------------------------------------
// Hybrid-mode right-side relation gutter (curves connecting visible rows)
// -----------------------------------------------------------------------------

@Composable
internal fun HierarchyRelationGutter(
	relations: HierarchyRelationIndex,
	rowMidYByDrawableId: Map<String, Float>,
	focalDrawableIds: Set<String>,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val hasFocus = focalDrawableIds.isNotEmpty()
	val maskColor = colors.accent
	val invertColor = colors.warning
	val glueColor = colors.highlight
	val depthColor = colors.warning

	Canvas(modifier = modifier.width(24.dp).fillMaxHeight()) {
		if (rowMidYByDrawableId.isEmpty()) return@Canvas
		val xEdge = 2f
		val maxDepthX = size.width - 3f

		fun drawArc(y1: Float, y2: Float, color: Color, active: Boolean, dashed: Boolean, arrowToY2: Boolean, laneOffset: Float) {
			if (y1 < -20f && y2 < -20f) return
			if (y1 > size.height + 20f && y2 > size.height + 20f) return
			val alpha = when {
				active -> 0.92f
				hasFocus -> 0.12f
				else -> 0.30f
			}
			val strokeW = if (active) 1.6f else 1.0f
			val span = abs(y2 - y1)
			val bulge = (6f + (span * 0.08f).coerceAtMost(10f) + laneOffset).coerceAtMost(maxDepthX - xEdge)
			val cx = xEdge + bulge
			val path = Path().apply {
				moveTo(xEdge, y1)
				cubicTo(cx, y1, cx, y2, xEdge, y2)
			}
			drawPath(
				path = path,
				color = color.copy(alpha = alpha),
				style = Stroke(
					width = strokeW,
					cap = StrokeCap.Round,
					pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4f, 3f)) else null,
				),
			)
			if (arrowToY2) {
				val arrowLen = if (active) 3.8f else 2.8f
				val head = Path().apply {
					moveTo(xEdge + arrowLen, y2 - arrowLen * 0.65f)
					lineTo(xEdge, y2)
					lineTo(xEdge + arrowLen, y2 + arrowLen * 0.65f)
				}
				drawPath(head, color.copy(alpha = alpha), style = Stroke(width = strokeW, cap = StrokeCap.Round))
			}
		}

		// 1. Depth-split pairs (tightest inner lane)
		for (pair in relations.depthSplits) {
			val yBack = rowMidYByDrawableId[pair.backDrawableId] ?: continue
			val yFront = rowMidYByDrawableId[pair.frontDrawableId] ?: continue
			val active = pair.backDrawableId in focalDrawableIds || pair.frontDrawableId in focalDrawableIds
			drawArc(yBack, yFront, depthColor, active, dashed = false, arrowToY2 = false, laneOffset = 0f)
		}

		// 2. Standalone Glues (middle lane)
		for (glue in relations.standaloneGlues) {
			val yA = rowMidYByDrawableId[glue.meshA] ?: continue
			val yB = rowMidYByDrawableId[glue.meshB] ?: continue
			val active = glue.meshA in focalDrawableIds || glue.meshB in focalDrawableIds
			drawArc(yA, yB, glueColor, active, dashed = true, arrowToY2 = false, laneOffset = 3f)
		}

		// 3. Clipping / Inverted Masks (outer lane, arrow pointing to mask source)
		for ((targetId, binding) in relations.masksByTarget) {
			val yTarget = rowMidYByDrawableId[targetId] ?: continue
			for (maskId in binding.maskIds) {
				val yMask = rowMidYByDrawableId[maskId] ?: continue
				val active = targetId in focalDrawableIds || maskId in focalDrawableIds
				drawArc(
					y1 = yTarget,
					y2 = yMask,
					color = if (binding.invert) invertColor else maskColor,
					active = active,
					dashed = binding.invert,
					arrowToY2 = true,
					laneOffset = 6f,
				)
			}
		}
	}
}

/** Compact inline badge used in HYBRID and COMPACT hierarchy rows. */
@Composable
internal fun HierarchyRelationPill(
	text: String,
	tint: Color,
	background: Color,
	tooltip: String? = null,
	onClick: (() -> Unit)? = null,
	leadingIcon: (@Composable (Color) -> Unit)? = null,
) {
	val typography = LocalToolTypography.current
	val chip: @Composable () -> Unit = {
		Row(
			modifier = Modifier
				.background(background, RoundedCornerShape(3.dp))
				.then(if (onClick != null) Modifier.handCursor().clickable(onClick = onClick) else Modifier)
				.padding(horizontal = 4.dp, vertical = 1.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(3.dp),
		) {
			if (leadingIcon != null) leadingIcon(tint)
			Text(
				text = text,
				style = typography.caption.copy(fontSize = 9.5.sp),
				color = tint,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.widthIn(max = 78.dp),
			)
		}
	}
	if (tooltip != null) HierarchyTooltip(tooltip) { chip() } else chip()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HierarchyTooltip(text: String, content: @Composable () -> Unit) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	TooltipArea(
		tooltip = {
			Surface(
				color = colors.panelElevated,
				shape = RoundedCornerShape(Corners.Control),
				border = BorderStroke(1.dp, colors.border),
				elevation = 4.dp,
			) {
				Text(
					text = text,
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textPrimary,
					modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
				)
			}
		},
		delayMillis = Motion.TooltipDelay,
		content = content,
	)
}

/** Shared view-layer relation context passed down the hierarchy tree without bloating item signatures. */
internal data class HierarchyRelationUiContext(
	val viewMode: HierarchyViewMode,
	val relations: HierarchyRelationIndex,
	val highlight: RelationHighlight,
	val compactExpandedMap: MutableMap<String, Boolean>,
	val rowMidYByDrawableId: MutableMap<String, Float>,
	val allDrawables: List<Drawable>,
	val drawableById: Map<String, Drawable>,
	val deformerNameById: Map<String, String>,
	val onRevealDrawable: (String) -> Unit,
) {
	fun isHoistedInCompact(drawableId: String): Boolean {
		if (viewMode != HierarchyViewMode.COMPACT) return false
		if (relations.compactMaskHostOf(drawableId) != null) return true
		val depth = relations.depthSplitOf(drawableId)
		return depth != null && depth.isFront(drawableId) && depth.backDrawableId in drawableById
	}
}

