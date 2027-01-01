/** History tree node cards, tooltips, zoom pill, actor badge, and small vector icons. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.HistoryAnnotation
import io.github.psd2live.project.WorkspaceHistoryNodeSnapshot
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.brackets
import io.github.psd2live.ui.components.copySheets
import io.github.psd2live.ui.components.document
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.frostedGlass
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.theme.selectOrOpen
import kotlin.math.roundToInt

/** How many steps of a merged run its card tooltip lists before it cuts off. */
private const val GROUP_TOOLTIP_ROWS = 8

/**
 * One card of the history tree: a single version in the full view, or a merged linear run in the
 * compact view. HEAD carries a highlight stripe down its left edge, the selected card takes the
 * selection color, and cards outside a search fade back.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HistoryNodeCard(
	group: HistoryNodeGroup,
	annotations: Map<String, HistoryAnnotation>,
	selected: Boolean,
	dimmed: Boolean,
	scale: Float,
	shape: Shape,
	onClick: () -> Unit,
	onDoubleClick: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val node = group.target
	val annotation = annotations[node.id]
	val isHead = group.isHead
	val isRun = group.size > 1
	// A hidden branch still drawn because "show hidden" is on reads as set aside.
	val fade = when {
		dimmed -> 0.35f
		group.nodes.any { annotations[it.id]?.hidden == true } -> 0.6f
		else -> 1f
	}
	val textScale = scale.coerceIn(0.6f, 1.4f)
	val stripe = (3 * scale.coerceIn(0.6f, 1.2f)).dp
	TooltipArea(
		tooltip = {
			if (isRun) GroupTooltip(group, annotations, hint = if (node.isHead) null else tr("history.hint.groupDoubleClick"))
			else NodeTooltip(node, annotation, hint = if (isHead) null else tr("history.hint.doubleClick"))
		},
		modifier = modifier,
		delayMillis = Motion.TooltipDelay,
	) {
		Box(
			modifier = Modifier
				.fillMaxSize()
				.clipShape(shape)
				.background(
					when {
						selected -> colors.selection
						hovered -> colors.controlHover
						else -> colors.panelBackground
					}.copy(alpha = fade)
				)
				.border(
					BorderStroke(
						if (selected || isHead) 1.5.dp else 1.dp,
						when {
							isHead -> colors.highlight
							selected -> colors.accent
							hovered -> colors.borderHover
							else -> colors.border
						}.copy(alpha = fade),
					),
					shape,
				)
				.drawBehind {
					if (isHead) drawRect(colors.highlight, size = Size(stripe.toPx(), size.height))
				}
				.hoverable(interaction)
				.selectOrOpen(true, onClick, onDoubleClick)
				.padding(start = stripe + (5 * scale).dp, end = (6 * scale).dp),
			contentAlignment = Alignment.CenterStart,
		) {
			val title = annotation?.title?.takeIf { it.isNotBlank() } ?: node.summary
			val titleColor = (if (selected) colors.selectionText else colors.textPrimary).copy(alpha = fade)
			val metaColor = colors.textMuted.copy(alpha = fade)
			if (scale < 0.55f) {
				// Zoomed far out only the title is legible.
				Text(
					text = title,
					style = typography.body.copy(fontSize = (11 * textScale).sp, fontWeight = FontWeight.Medium),
					color = titleColor,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
				return@Box
			}
			Column(verticalArrangement = Arrangement.spacedBy((2 * scale).dp)) {
				Row(verticalAlignment = Alignment.CenterVertically) {
					Text(
						text = title,
						style = typography.body.copy(
							fontSize = (11 * scale).sp,
							lineHeight = (13 * scale).sp,
							fontWeight = if (selected || isHead) FontWeight.SemiBold else FontWeight.Normal,
						),
						color = titleColor,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.weight(1f),
					)
					if (isRun) {
						Spacer(Modifier.width((4 * scale).dp))
						Text(
							text = "×${group.size}",
							style = typography.monoSmall.copy(fontSize = (9 * scale).sp, fontWeight = FontWeight.Bold),
							color = metaColor,
							maxLines = 1,
						)
					}
					if (isHead) {
						Spacer(Modifier.width((4 * scale).dp))
						Text(
							text = tr("history.head"),
							style = typography.monoSmall.copy(fontSize = (8.5 * scale).sp, fontWeight = FontWeight.Bold),
							color = colors.highlight,
						)
					}
				}
				Row(verticalAlignment = Alignment.CenterVertically) {
					ActorBadge(actor = node.actor, scale = scale, alpha = fade)
					Spacer(Modifier.width((5 * scale).dp))
					Text(
						text = shortTime(node.createdAt),
						style = typography.caption.copy(fontSize = (9.5 * scale).sp, lineHeight = (11 * scale).sp),
						color = metaColor,
						maxLines = 1,
						modifier = Modifier.weight(1f),
					)
					if (!annotation?.note.isNullOrBlank()) {
						IconNote(tint = metaColor, modifier = Modifier.size((10 * scale).dp))
						Spacer(Modifier.width((4 * scale).dp))
					}
					Text(
						text = "#${node.id.takeLast(6)}",
						style = typography.monoSmall.copy(fontSize = (9 * scale).sp, lineHeight = (11 * scale).sp),
						color = metaColor,
						maxLines = 1,
					)
				}
			}
		}
	}
}

/**
 * Everything a card or list row cuts short: the full title, the original summary behind a renamed
 * node, its note, who made it and when, and what clicking does.
 */
@Composable
internal fun NodeTooltip(node: WorkspaceHistoryNodeSnapshot, annotation: HistoryAnnotation?, hint: String?) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val customTitle = annotation?.title?.takeIf { it.isNotBlank() }
	val note = annotation?.note?.takeIf { it.isNotBlank() }
	Surface(
		color = colors.panelElevated,
		shape = RoundedCornerShape(3.dp),
		border = BorderStroke(1.dp, colors.border),
		elevation = 4.dp,
	) {
		Column(
			modifier = Modifier.widthIn(max = 280.dp).padding(horizontal = 8.dp, vertical = 6.dp),
			verticalArrangement = Arrangement.spacedBy(3.dp),
		) {
			Row(verticalAlignment = Alignment.CenterVertically) {
				Text(
					text = customTitle ?: node.summary,
					style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
					modifier = Modifier.weight(1f, fill = false),
				)
				if (node.isHead) {
					Spacer(Modifier.width(6.dp))
					Text(
						text = tr("history.head"),
						style = typography.monoSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
						color = colors.highlight,
					)
				}
			}
			if (customTitle != null) {
				Text(text = node.summary, style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
			}
			if (note != null) {
				Row(verticalAlignment = Alignment.Top) {
					IconNote(tint = colors.textMuted, modifier = Modifier.padding(top = 2.dp).size(10.dp))
					Spacer(Modifier.width(4.dp))
					Text(text = note, style = typography.caption.copy(fontSize = 10.sp), color = colors.textPrimary)
				}
			}
			Row(verticalAlignment = Alignment.CenterVertically) {
				ActorBadge(actor = node.actor)
				Spacer(Modifier.width(6.dp))
				Text(
					text = node.createdAt.take(19).replace('T', ' '),
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textMuted,
				)
				Spacer(Modifier.width(6.dp))
				Text(
					text = "#${node.id.takeLast(10)}",
					style = typography.monoSmall.copy(fontSize = 9.5.sp),
					color = colors.textMuted,
				)
			}
			if (hint != null) {
				Text(text = hint, style = typography.caption.copy(fontSize = 9.5.sp), color = colors.textDisabled)
			}
		}
	}
}

/**
 * The tooltip of a merged card. The card shows the end of its run, so the tooltip adds how many
 * steps the run holds, its time span and the first few steps themselves: the left operations list
 * is where a step inside the run is picked for checkout.
 */
@Composable
private fun GroupTooltip(group: HistoryNodeGroup, annotations: Map<String, HistoryAnnotation>, hint: String?) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val node = group.target
	val annotation = annotations[node.id]
	val customTitle = annotation?.title?.takeIf { it.isNotBlank() }
	val note = annotation?.note?.takeIf { it.isNotBlank() }
	Surface(
		color = colors.panelElevated,
		shape = RoundedCornerShape(3.dp),
		border = BorderStroke(1.dp, colors.border),
		elevation = 4.dp,
	) {
		Column(
			modifier = Modifier.widthIn(max = 300.dp).padding(horizontal = 8.dp, vertical = 6.dp),
			verticalArrangement = Arrangement.spacedBy(3.dp),
		) {
			Row(verticalAlignment = Alignment.CenterVertically) {
				Text(
					text = customTitle ?: node.summary,
					style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
					modifier = Modifier.weight(1f, fill = false),
				)
				if (group.isHead) {
					Spacer(Modifier.width(6.dp))
					Text(
						text = tr("history.head"),
						style = typography.monoSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
						color = colors.highlight,
					)
				}
			}
			if (customTitle != null) {
				Text(text = node.summary, style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
			}
			Row(verticalAlignment = Alignment.CenterVertically) {
				Text(
					text = tr("history.group.steps", group.size),
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textMuted,
				)
				Spacer(Modifier.width(6.dp))
				Text(
					text = "${shortTime(group.first.createdAt)} → ${shortTime(node.createdAt)}",
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textMuted,
					maxLines = 1,
				)
			}
			group.nodes.take(GROUP_TOOLTIP_ROWS).forEach { member ->
				Text(
					text = "· " + (annotations[member.id]?.title?.takeIf { it.isNotBlank() } ?: member.summary),
					style = typography.caption.copy(fontSize = 10.sp),
					color = if (member.isHead) colors.highlight else colors.textMuted,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
			if (group.size > GROUP_TOOLTIP_ROWS) {
				Text(text = "…", style = typography.caption.copy(fontSize = 10.sp), color = colors.textDisabled)
			}
			if (note != null) {
				Row(verticalAlignment = Alignment.Top) {
					IconNote(tint = colors.textMuted, modifier = Modifier.padding(top = 2.dp).size(10.dp))
					Spacer(Modifier.width(4.dp))
					Text(text = note, style = typography.caption.copy(fontSize = 10.sp), color = colors.textPrimary)
				}
			}
			Row(verticalAlignment = Alignment.CenterVertically) {
				ActorBadge(actor = node.actor)
				Spacer(Modifier.width(6.dp))
				Text(
					text = node.createdAt.take(19).replace('T', ' '),
					style = typography.caption.copy(fontSize = 10.sp),
					color = colors.textMuted,
				)
				Spacer(Modifier.width(6.dp))
				Text(
					text = "#${node.id.takeLast(10)}",
					style = typography.monoSmall.copy(fontSize = 9.5.sp),
					color = colors.textMuted,
				)
			}
			if (hint != null) {
				Text(text = hint, style = typography.caption.copy(fontSize = 9.5.sp), color = colors.textDisabled)
			}
		}
	}
}

/** Node count and zoom controls on a frosted pill, as the edit canvas shows its stats. */
@Composable
internal fun ZoomPill(
	nodeCount: Int,
	segmentCount: Int?,
	scale: Float,
	onZoomOut: () -> Unit,
	onZoomIn: () -> Unit,
	onReset: () -> Unit,
	onFit: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier = modifier
			.frostedGlass(shape = RoundedCornerShape(6.dp), elevation = 2.dp, alpha = 0.78f)
			.padding(horizontal = 3.dp, vertical = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Text(
			text = if (segmentCount == null) tr("history.nodeCount", nodeCount)
			else tr("history.nodeCount.compressed", nodeCount, segmentCount),
			style = typography.caption.copy(fontSize = 11.sp),
			color = colors.textMuted,
			modifier = Modifier.padding(horizontal = 5.dp),
		)
		PillSeparator()
		PillButton(tooltip = tr("history.zoomOut"), onClick = onZoomOut) { tint ->
			IconZoomStep(plus = false, tint = tint)
		}
		PillButton(tooltip = tr("history.resetView"), onClick = onReset, width = 40.dp) { tint ->
			Text(
				text = "${(scale * 100).roundToInt()}%",
				style = typography.caption.copy(fontSize = 11.sp),
				color = tint,
				textAlign = TextAlign.Center,
				maxLines = 1,
			)
		}
		PillButton(tooltip = tr("history.zoomIn"), onClick = onZoomIn) { tint ->
			IconZoomStep(plus = true, tint = tint)
		}
		PillSeparator()
		PillButton(tooltip = tr("history.fitView"), onClick = onFit) { tint -> IconFitView(tint = tint) }
	}
}

@Composable
private fun PillSeparator() {
	Box(
		Modifier
			.padding(horizontal = 2.dp)
			.width(1.dp)
			.height(12.dp)
			.background(LocalToolColors.current.divider),
	)
}

/** Borderless pill button; the tint brightens on hover like the log header icons. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PillButton(
	tooltip: String,
	onClick: () -> Unit,
	width: Dp = 20.dp,
	content: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	TooltipArea(tooltip = { ParameterTooltip(tooltip) }, delayMillis = Motion.TooltipDelay) {
		Box(
			modifier = Modifier
				.width(width)
				.height(20.dp)
				.background(if (hovered) colors.controlHover else Color.Transparent, RoundedCornerShape(3.dp))
				.hoverable(interaction)
				.clickable(interactionSource = interaction, indication = null, onClick = onClick)
				.handCursor(),
			contentAlignment = Alignment.Center,
		) {
			content(if (hovered) colors.textPrimary else colors.textMuted)
		}
	}
}

/** Actor chip in the theme's tag colors, shared with the log's source chips. */
@Composable
internal fun ActorBadge(actor: String, scale: Float = 1f, alpha: Float = 1f) {
	val colors = LocalToolColors.current
	val (bg, fg, label) = when (actor.lowercase()) {
		"agent" -> Triple(colors.tagAgent, colors.tagAgentText, "Agent")
		"user" -> Triple(colors.tagUser, colors.tagUserText, "User")
		else -> Triple(colors.tagSystem, colors.tagSystemText, "System")
	}
	Box(
		modifier = Modifier
			.background(bg.copy(alpha = bg.alpha * alpha), RoundedCornerShape((2 * scale).dp))
			.padding(horizontal = (4 * scale).dp),
	) {
		Text(
			text = label,
			style = LocalToolTypography.current.monoSmall.copy(
				fontSize = (8.5 * scale).sp,
				lineHeight = (12 * scale).sp,
				fontWeight = FontWeight.Bold,
			),
			color = fg.copy(alpha = alpha),
			maxLines = 1,
		)
	}
}

/** "2026-09-27T12:34:56Z" as "09-27 12:34", the part that tells nearby nodes apart. */
private fun shortTime(createdAt: String): String =
	createdAt.take(16).replace('T', ' ').let { if (it.length > 5 && it[4] == '-') it.drop(5) else it }

/** Three list lines with bullets: the operation list. */
@Composable
internal fun IconOperationList(tint: Color) = GridIcon(Modifier.size(12.dp), tint) {
	listOf(4f, 9f, 14f).forEach { y ->
		dot(2.8f, y, 1.4f)
		line(6.4f, y, 15.8f, y)
	}
}

/** Two ends pressed together with arrows between: the compact view merges the versions in between. */
@Composable
internal fun IconCompactHistory(tint: Color) = GridIcon(Modifier.size(12.dp), tint) {
	line(3.4f, 4f, 14.6f, 4f)
	line(3.4f, 14f, 14.6f, 14f)
	chevron(9f, 8.4f, 0f, 1f, 2.6f)
	chevron(9f, 9.6f, 0f, -1f, 2.6f)
}

@Composable
private fun IconZoomStep(plus: Boolean, tint: Color) = GridIcon(Modifier.size(9.dp), tint) {
	line(1.6f, 9f, 16.4f, 9f, 1.6f)
	if (plus) line(9f, 1.6f, 9f, 16.4f, 1.6f)
}

/** Four corner brackets: fit the whole tree in view. */
@Composable
private fun IconFitView(tint: Color) = GridIcon(Modifier.size(11.dp), tint) { brackets(1.8f, 1.8f, 16.2f, 16.2f, arm = 5f) }

/** A page with a folded corner and two lines: the node carries a note. */
@Composable
private fun IconNote(tint: Color, modifier: Modifier = Modifier.size(10.dp)) = GridIcon(modifier, tint) { document() }

/** Two overlapping sheets, as the log's copy button draws them. */
@Composable
internal fun IconCopy(tint: Color) = GridIcon(Modifier.size(10.dp), tint) { copySheets() }
