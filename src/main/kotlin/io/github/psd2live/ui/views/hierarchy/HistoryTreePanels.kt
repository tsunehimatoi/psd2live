/** History tree node inspector card and operation-list sidebar panels. */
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.HistoryAnnotation
import io.github.psd2live.project.WorkspaceHistoryNodeSnapshot
import io.github.psd2live.ui.PaintSession
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

private val FORM_LABEL_WIDTH = 64.dp

/**
 * The selected node's details, annotation and checkout, on a floating card over the tree's
 * bottom-right corner. Rows follow the inspector's label-then-field form.
 */
@Composable
internal fun NodeInspector(
	node: WorkspaceHistoryNodeSnapshot,
	annotation: HistoryAnnotation,
	canCheckout: Boolean,
	onClose: () -> Unit,
	onApply: (title: String, note: String, hidden: Boolean) -> Unit,
	onCheckout: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var title by remember(node.id, annotation) { mutableStateOf(annotation.title) }
	var note by remember(node.id, annotation) { mutableStateOf(annotation.note) }
	var hidden by remember(node.id, annotation) { mutableStateOf(annotation.hidden) }
	val dirty = title != annotation.title || note != annotation.note || hidden != annotation.hidden
	val shape = RoundedCornerShape(4.dp)

	Column(
		modifier = modifier
			.width(248.dp)
			.heightIn(max = 400.dp)
			.background(colors.panelElevated, shape)
			.border(BorderStroke(1.dp, colors.border), shape),
	) {
		// Header: who made the node, what it did, and whether it is HEAD.
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(26.dp)
				.padding(start = 8.dp, end = 3.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			ActorBadge(actor = node.actor)
			Spacer(Modifier.width(6.dp))
			Text(
				text = node.summary,
				style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			if (node.isHead) {
				Spacer(Modifier.width(4.dp))
				Text(
					text = tr("history.head"),
					style = typography.monoSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
					color = colors.highlight,
				)
			}
			Spacer(Modifier.width(2.dp))
			CompactIconButton(onClick = onClose, size = 20.dp, tooltip = tr("workspace.close")) {
				IconClose(modifier = Modifier.size(8.dp), tint = colors.textMuted)
			}
		}
		Divider(color = colors.divider)

		Column(
			modifier = Modifier
				.fillMaxWidth()
				.verticalScroll(rememberScrollState())
				.padding(8.dp),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			DetailRow(label = tr("history.time"), value = node.createdAt.take(19).replace('T', ' '))
			DetailRow(label = tr("history.nodeId"), value = node.id) {
				val copy = StringSelection(node.id)
				Toolkit.getDefaultToolkit().systemClipboard.setContents(copy, copy)
			}
			DetailRow(label = tr("history.parentId"), value = node.parentId ?: "root")
			DetailRow(label = tr("history.revisionId"), value = node.revisionId.take(16))

			Divider(color = colors.divider, modifier = Modifier.padding(vertical = 2.dp))

			FormRow(tr("project.historyTitle")) {
				CompactTextField(
					value = title,
					onValueChange = { title = it },
					placeholder = node.summary,
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			FormRow(tr("project.historyNote")) {
				CompactTextField(
					value = note,
					onValueChange = { note = it },
					modifier = Modifier.fillMaxWidth(),
					height = 22.dp,
				)
			}
			CompactCheckbox(
				checked = hidden,
				onCheckedChange = { hidden = it },
				label = tr("project.historyHide"),
				modifier = Modifier.padding(start = FORM_LABEL_WIDTH),
			)
		}

		Divider(color = colors.divider)
		Row(
			modifier = Modifier.fillMaxWidth().padding(8.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			CompactButton(
				text = tr("project.historyApply"),
				onClick = { onApply(title, note, hidden) },
				enabled = dirty,
				height = 24.dp,
				modifier = Modifier.weight(1f),
			)
			if (node.isHead) {
				Text(
					text = tr("history.current"),
					style = typography.caption.copy(fontSize = 11.sp),
					color = colors.highlight,
					textAlign = TextAlign.Center,
					maxLines = 1,
					modifier = Modifier.weight(1f),
				)
			} else {
				CompactButton(
					text = tr("history.checkout"),
					onClick = onCheckout,
					enabled = canCheckout,
					isPrimary = true,
					height = 24.dp,
					modifier = Modifier.weight(1f),
				)
			}
		}
	}
}

/** The inspector's form row: an end-aligned label, then the control. */
@Composable
private fun FormRow(label: String, content: @Composable () -> Unit) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
		Text(
			text = label,
			style = typography.caption.copy(fontSize = 11.sp),
			color = colors.textPrimary,
			textAlign = TextAlign.End,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.width(FORM_LABEL_WIDTH).padding(end = 8.dp),
		)
		Box(Modifier.weight(1f)) { content() }
	}
}

/** A label and a monospaced value; with [onCopy] the value copies on click. */
@Composable
private fun DetailRow(label: String, value: String, onCopy: (() -> Unit)? = null) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
		Text(
			text = label,
			style = typography.caption.copy(fontSize = 11.sp),
			color = colors.textMuted,
			textAlign = TextAlign.End,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.width(FORM_LABEL_WIDTH).padding(end = 8.dp),
		)
		Text(
			text = value,
			style = typography.monoSmall.copy(fontSize = 10.sp),
			color = if (onCopy != null && hovered) colors.accent else colors.textPrimary,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f).then(
				if (onCopy == null) Modifier else Modifier
					.hoverable(interaction)
					.handCursor()
					.clickable(interactionSource = interaction, indication = null, onClick = onCopy)
			),
		)
		if (onCopy != null) {
			CompactIconButton(onClick = onCopy, size = 18.dp, tooltip = tr("history.copyId")) {
				IconCopy(tint = colors.textMuted)
			}
		}
	}
}

/**
 * Photoshop-style operation list: the chain that led to the current state, oldest first and the
 * current state last, scrolling to keep it in view. Clicking a row rewinds the workspace to it --
 * the same checkout the tree card's "restore" runs, without hunting for the card on the canvas.
 *
 * Rows past the current one are not listed: they belong to the redo side, which the tree's branches
 * and Ctrl+Y already cover, and mixing them in would make "before the current state" ambiguous.
 */
@Composable
internal fun OperationListSidebar(
	chain: List<WorkspaceHistoryNodeSnapshot>,
	annotations: Map<String, HistoryAnnotation>,
	enabled: Boolean,
	onCheckout: (String) -> Unit,
	paintSession: PaintSession? = null,
	onJumpToPaintStroke: ((Int) -> Unit)? = null,
	compressed: Boolean = false,
	groupOfNode: Map<String, String> = emptyMap(),
	selectedNodeId: String? = null,
) {
	val colors = LocalToolColors.current
	val listState = rememberLazyListState()
	val headId = chain.lastOrNull()?.id
	val selectedIndex = remember(chain, selectedNodeId) { chain.indexOfFirst { it.id == selectedNodeId } }
	// The newest operation is the one you step back from, so it stays in sight as the chain grows;
	// in the compact view a selected card also scrolls the list to the run it belongs to.
	val scrollTarget = if (compressed) selectedIndex.takeIf { it >= 0 } ?: chain.lastIndex else chain.lastIndex
	LaunchedEffect(headId, scrollTarget) {
		if (chain.isNotEmpty() && scrollTarget >= 0) listState.animateScrollToItem(scrollTarget)
	}

	Row(Modifier.fillMaxHeight()) {
		Column(
			modifier = Modifier
				.fillMaxHeight()
				.width(208.dp)
				.background(colors.panelBackground),
		) {
			SidebarHeader(title = tr("history.operations"), count = chain.size)

			if (paintSession != null) {
				SidebarHeader(
					title = tr("editor.paint.session", paintSession.layerName),
					trailing = tr("editor.paint.strokeCount", paintSession.strokeCount),
					accent = true,
				)
				LazyColumn(
					modifier = Modifier
						.fillMaxWidth()
						.heightIn(max = 160.dp),
				) {
					itemsIndexed(paintSession.strokeRecords) { idx, record ->
						ListRow(
							tooltip = { ParameterTooltip(record.name) },
							index = if (idx == 0) "•" else "$idx",
							title = record.name,
							current = idx == paintSession.currentStrokeIndex,
							future = idx > paintSession.currentStrokeIndex,
							enabled = enabled,
							onClick = { onJumpToPaintStroke?.invoke(idx) },
						)
					}
				}
				Divider(color = colors.divider)
			}

			LazyColumn(
				state = listState,
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth(),
			) {
				itemsIndexed(chain, key = { _, node -> node.id }) { index, node ->
					Column {
						// A ruled line marks where the tree's merged run ends and the next one begins.
						if (compressed && index > 0 && groupOfNode[chain[index - 1].id] != groupOfNode[node.id]) {
							Box(
								Modifier
									.fillMaxWidth()
									.padding(horizontal = 6.dp)
									.height(1.dp)
									.background(colors.divider),
							)
						}
						ListRow(
							tooltip = {
								NodeTooltip(node, annotations[node.id], hint = if (node.isHead) null else tr("history.hint.click"))
							},
							index = "${index + 1}",
							// The annotations are what the tree cards show, so a renamed node reads the same here.
							title = annotations[node.id]?.title?.takeIf { it.isNotBlank() } ?: node.summary,
							current = node.isHead,
							selected = node.id == selectedNodeId,
							enabled = enabled,
							onClick = { onCheckout(node.id) },
							trailing = { ActorBadge(actor = node.actor, scale = 0.85f) },
						)
					}
				}
			}
		}
		Box(Modifier.fillMaxHeight().width(1.dp).background(colors.divider))
	}
}

@Composable
private fun SidebarHeader(title: String, count: Int? = null, trailing: String? = count?.toString(), accent: Boolean = false) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height(24.dp)
			.background(if (accent) colors.accent.copy(alpha = 0.12f) else colors.panelElevated.copy(alpha = 0.55f))
			.padding(horizontal = 8.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Text(
			text = title,
			style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
			color = if (accent) colors.accent else colors.textPrimary,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		if (trailing != null) {
			Text(text = trailing, style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
		}
	}
}

/** A row of the operation or stroke list, drawn like the skeleton tree's rows. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListRow(
	tooltip: @Composable () -> Unit,
	index: String,
	title: String,
	current: Boolean,
	enabled: Boolean,
	onClick: () -> Unit,
	future: Boolean = false,
	selected: Boolean = false,
	trailing: (@Composable () -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val canRewind = enabled && !current

	TooltipArea(tooltip = tooltip, delayMillis = Motion.TooltipDelay) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.height(22.dp)
				.background(
					when {
						current -> colors.selection
						selected -> colors.selection.copy(alpha = 0.42f)
						hovered && canRewind -> colors.controlHover.copy(alpha = 0.3f)
						else -> Color.Transparent
					}
				)
				.hoverable(interaction)
				.handCursor(canRewind)
				.clickable(enabled = canRewind, interactionSource = interaction, indication = null, onClick = onClick)
				.padding(start = 6.dp, end = 6.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Text(
				text = index,
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = if (current) colors.selectionText else colors.textDisabled,
				textAlign = TextAlign.End,
				modifier = Modifier.width(20.dp).padding(end = 6.dp),
			)
			Text(
				text = title,
				style = typography.body.copy(
					fontSize = 11.sp,
					fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
				),
				color = when {
					current -> colors.selectionText
					future -> colors.textDisabled
					else -> colors.textPrimary
				},
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			if (trailing != null) {
				Spacer(Modifier.width(4.dp))
				trailing()
			}
		}
	}
}
