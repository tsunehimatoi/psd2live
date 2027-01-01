/**
 * Shared dock panel chrome: responsive wrapping toolbar with foldable search, tool buttons/switches, section rows, and dividers.
 */
package io.github.psd2live.ui.views

import io.github.psd2live.ui.theme.Corners
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.LayoutScopeMarker
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconCollapseAll
import io.github.psd2live.ui.components.IconExpandAll
import io.github.psd2live.ui.components.IconEye
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.util.runQuietly
import kotlin.math.roundToInt

/*
 * Panel toolbars. Every dock panel opens with one 28dp strip: 22dp controls 3dp apart on the elevated
 * panel color, a divider under it. Left to right:
 *   search - create and other primary actions - | filters and switches - (spacer) -
 *   show preview, expand all, collapse all, reset (always last).
 * A panel too narrow for them all folds the search into an icon, then wraps the rest onto further rows. A search
 * in use there takes a row of its own above the controls.
 * Actions are tinted textPrimary, view and navigation buttons textMuted, anything switched on accent.
 * Commit buttons (cancel, done, apply) stay in the panel's footer.
 */

/** Height of a toolbar row's controls. */
internal val PanelToolHeight = 22.dp

internal val PanelToolLabelGap = 8.dp

/** Between a toolbar's controls, and between its rows. */
private val PanelToolGap = 3.dp

private val PanelToolIconSize = 12.dp
private val PanelToolPadding = 5.dp

/** The space around a toolbar's rows. */
private val PanelToolbarPadding = 4.dp

/** Below this toolbar width the search field folds into an icon, or sooner when the controls beside it need the room. */
private val PanelSearchDockWidth = 240.dp

/** A docked search field takes this share of the toolbar, within [PanelSearchFieldWidths]. */
private const val PanelSearchFieldShare = 0.4f
private val PanelSearchFieldWidths = 120.dp..220.dp

/** A content-fitted search field is never narrower than this, nor wider than [PanelSearchFitShare] of the toolbar. */
private val PanelSearchFitMin = 96.dp
private const val PanelSearchFitShare = 0.5f
/** The field's padding, search icon and clear button around its text. */
private val PanelSearchChrome = 52.dp

/**
 * The search a [PanelToolbar] puts first. With [fitContent] a docked field is as wide as its query, or its placeholder
 * while empty, so the controls beside it keep the rest of the row.
 */
internal class PanelSearch(
	val query: String,
	val onQueryChange: (String) -> Unit,
	val placeholder: String,
	val fitContent: Boolean = false,
)

/**
 * Where a toolbar's search field and labels find room, in pixels. The controls count as measured, without labels:
 * sizes round to whole pixels one by one, so a sum of dp is off by up to a control's width at a scale such as 125%.
 */
private data class PanelToolbarRoom(
	val hasSearch: Boolean,
	val gap: Int,
	val iconWidth: Int,
	val dockWidth: Int,
	val fieldWidths: IntRange,
	val fieldShare: Float,
	val labelWidths: List<Int>,
	val reserved: Int,
) {
	/** The docked field's width in a toolbar [width] wide beside [controls], or null where the search folds. */
	fun field(width: Int, controls: Int): Int? {
		val room = width - controls - gap - reserved
		if (!hasSearch || width < dockWidth || room < fieldWidths.first) return null
		return minOf((width * fieldShare).toInt(), room).coerceIn(fieldWidths)
	}

	/** How many labels fit there, the first ones first. A search [open] while folded leaves the controls their own row. */
	fun labels(width: Int, controls: Int, open: Boolean): Int {
		val search = when {
			!hasSearch -> 0
			else -> field(width, controls)?.plus(gap) ?: if (open) 0 else iconWidth + gap
		}
		var room = width - controls - reserved - search
		return labelWidths.indexOfFirst { label -> room -= label; room < 0 }.let { if (it < 0) labelWidths.size else it }
	}
}

/** What a [PanelToolbar] measured last: its composition and its labels follow from it. */
private class PanelToolbarState {
	var width by mutableIntStateOf(0)

	/** The controls on one row, without their labels and the search. */
	var controls by mutableIntStateOf(0)

	/** How much wider the labels make the controls right now, one sliding in included. Kept by the labels as they are measured. */
	var labels = 0

	/** Whether the toolbar has been on screen: labels slide in from then on. */
	var opened = false
}

private val LocalPanelToolbarState = staticCompositionLocalOf<PanelToolbarState?> { null }

/**
 * A panel's toolbar. [content] is told how many of [labels] fit beside its controls, for [PanelToolButton]'s
 * showLabel; [reservedWidth] is kept for weighted content, which measures nothing by itself. Controls that do not
 * fit even without labels wrap onto another row. [secondary] rows sit under it on the same background.
 *
 * A wide panel keeps the search field open, at a width that leaves the controls their row; a narrow one shows a
 * search icon. The field it opens takes a row above the controls until Escape or its clear button closes it. A
 * query keeps it open.
 */
@Composable
internal fun PanelToolbar(
	modifier: Modifier = Modifier,
	labels: List<String> = emptyList(),
	search: PanelSearch? = null,
	reservedWidth: Dp = 0.dp,
	secondary: (@Composable ColumnScope.() -> Unit)? = null,
	content: @Composable PanelToolbarScope.(labelsShown: Int) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val density = LocalDensity.current
	val textMeasurer = rememberTextMeasurer()
	val fitText = search?.takeIf { it.fitContent }?.let { it.query.ifEmpty { it.placeholder } }
	val fitTextWidth = if (fitText == null) 0
	else remember(fitText, typography.body, density) { textMeasurer.measure(fitText, typography.body).size.width }
	val labelStyle = typography.caption.copy(fontSize = 10.5.sp)
	val labelTextWidths = remember(labels, labelStyle, density) { labels.map { textMeasurer.measure(it, labelStyle).size.width } }
	val room = with(density) {
		PanelToolbarRoom(
			hasSearch = search != null,
			gap = PanelToolGap.roundToPx(),
			iconWidth = PanelToolHeight.roundToPx(),
			dockWidth = PanelSearchDockWidth.roundToPx(),
			fieldWidths = if (fitText == null) PanelSearchFieldWidths.start.roundToPx()..PanelSearchFieldWidths.endInclusive.roundToPx()
			else PanelSearchFitMin.roundToPx().let { it..maxOf(it, fitTextWidth + PanelSearchChrome.roundToPx()) },
			fieldShare = if (fitText == null) PanelSearchFieldShare else PanelSearchFitShare,
			labelWidths = labelTextWidths.map { it + PanelToolLabelGap.roundToPx() },
			reserved = reservedWidth.roundToPx(),
		)
	}
	val state = remember { PanelToolbarState() }
	LaunchedEffect(state) {
		repeat(2) { withFrameNanos { } }
		state.opened = true
	}
	var searchOpened by remember { mutableStateOf(false) }
	// A field in use as the toolbar folds stays open like one opened there, also while it is empty: folding it away on
	// the press that takes its focus would move the controls out from under the pointer.
	var searchFocused by remember { mutableStateOf(false) }
	val searchOpen = search != null && (searchOpened || searchFocused || search.query.isNotEmpty())
	// The toolbar measures itself and recomposes only as the field or a label comes or goes: resizing a panel by a
	// pixel neither recomposes its controls nor invokes SubcomposeLayout (BoxWithConstraints).
	val docked by remember(room, state) { derivedStateOf { room.field(state.width, state.controls) != null } }
	val labelsShown by remember(room, state, searchOpen) { derivedStateOf { room.labels(state.width, state.controls, searchOpen) } }
	if (search != null && searchFocused && !docked) SideEffect { searchOpened = true }
	Column(Modifier.fillMaxWidth()) {
		Column(
			modifier = modifier
				.fillMaxWidth()
				.background(colors.panelElevated)
				.padding(horizontal = PanelToolbarPadding, vertical = 3.dp),
			verticalArrangement = Arrangement.spacedBy(PanelToolGap),
		) {
			CompositionLocalProvider(LocalPanelToolbarState provides state) {
				Layout(
					modifier = Modifier.fillMaxWidth(),
					measurePolicy = PanelToolbarMeasurePolicy(state, room, searchOpen, labelsShown),
					content = {
						// One field for both places, so that it keeps its focus as the panel crosses from one to the other.
						if (search != null && (docked || searchOpen)) PanelSearchField(
							search = search,
							focusOnShow = searchOpened,
							showClose = !docked || search.query.isNotEmpty(),
							onFocus = { searchFocused = it },
							onClose = {
								search.onQueryChange("")
								searchOpened = false
								searchFocused = false
							},
							modifier = Modifier.layoutId(PanelToolbarSearch.FIELD),
						) else if (search != null) Box(Modifier.layoutId(PanelToolbarSearch.ICON)) {
							PanelIconButton(onClick = { searchOpened = true }, tooltip = search.placeholder) {
								IconSearch(tint = colors.textMuted)
							}
						}
						PanelToolbarScope.content(labelsShown)
					},
				)
			}
			secondary?.invoke(this)
		}
		Divider(color = colors.divider)
	}
}

/** What a [PanelToolbar]'s controls can ask of the row they land on. */
@LayoutScopeMarker
internal object PanelToolbarScope {
	/** Takes [weight]'s share of what the other controls on its row leave, down to nothing; without [fill], at most that. */
	fun Modifier.weight(weight: Float, fill: Boolean = true): Modifier = layoutId(PanelToolbarWeight(weight, fill))
}

private data class PanelToolbarWeight(val weight: Float, val fill: Boolean)

private object PanelToolbarSeparatorId

private enum class PanelToolbarSearch { FIELD, ICON }

/**
 * Lays a toolbar's controls out as a row does, after the search, and wraps the ones that do not fit onto rows of the
 * same height. The width for the search follows from [room] in the same pass, even where the composition still holds
 * the field for the icon or the other way round. [labels] that no longer fit are gone a frame later; until then
 * nothing wraps because of them.
 */
private class PanelToolbarMeasurePolicy(
	private val state: PanelToolbarState,
	private val room: PanelToolbarRoom,
	private val searchOpen: Boolean,
	private val labels: Int,
) : MeasurePolicy {
	override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
		val gap = room.gap
		val rowHeight = PanelToolHeight.roundToPx()
		val bounded = constraints.hasBoundedWidth
		val maxWidth = if (bounded) constraints.maxWidth else Int.MAX_VALUE
		val weighted = measurables.map { it.layoutId as? PanelToolbarWeight }
		val placeables = arrayOfNulls<Placeable>(measurables.size)
		val free = Constraints(maxWidth = constraints.maxWidth, maxHeight = rowHeight)
		val search = measurables.indexOfFirst { it.layoutId is PanelToolbarSearch }
		val widths = IntArray(measurables.size) { index ->
			if (index == search || weighted[index] != null) 0
			else measurables[index].measure(free).also { placeables[index] = it }.width
		}
		val controls = measurables.indices.filter { it != search }
		fun rowsOf(items: List<Int>, width: Int) =
			panelToolbarRows(items, widths, { measurables[it].layoutId === PanelToolbarSeparatorId }, gap, width)
		fun widthOf(row: List<Int>) = row.sumOf { widths[it] } + gap * (row.size - 1)

		val controlsWidth = (rowsOf(controls, Int.MAX_VALUE).firstOrNull()?.let(::widthOf) ?: 0) - state.labels
		if (bounded) {
			state.width = maxWidth
			state.controls = controlsWidth
		}
		val field = room.field(maxWidth, controlsWidth)
		val searchRow = search >= 0 && searchOpen && field == null && bounded
		if (search >= 0) {
			widths[search] = if (searchRow) maxWidth else field ?: room.iconWidth
			placeables[search] = measurables[search].measure(
				if (measurables[search].layoutId == PanelToolbarSearch.FIELD) free.copy(minWidth = widths[search], maxWidth = widths[search])
				else free,
			)
		}
		val wrapWidth = if (labels <= room.labels(maxWidth, controlsWidth, searchOpen)) maxWidth else Int.MAX_VALUE
		val rows = if (searchRow) listOf(listOf(search)) + rowsOf(controls, wrapWidth) else rowsOf(measurables.indices.toList(), wrapWidth)
		for (row in rows) {
			var weightLeft = row.sumOf { (weighted[it]?.weight ?: 0f).toDouble() }.toFloat()
			var spare = if (bounded) (maxWidth - widthOf(row)).coerceAtLeast(0) else 0
			for (index in row) {
				val share = weighted[index] ?: continue
				val width = (spare * (share.weight / weightLeft)).roundToInt().coerceIn(0, spare)
				val placeable = measurables[index].measure(free.copy(minWidth = if (share.fill) width else 0, maxWidth = width))
				placeables[index] = placeable
				widths[index] = placeable.width
				spare -= width
				weightLeft -= share.weight
			}
		}
		val height = rowHeight * maxOf(rows.size, 1) + gap * maxOf(rows.size - 1, 0)
		return layout(if (bounded) maxWidth else rows.maxOfOrNull(::widthOf) ?: 0, height) {
			rows.forEachIndexed { rowIndex, row ->
				var x = 0
				for (index in row) {
					val placeable = placeables[index]
					placeable?.placeRelative(x, rowIndex * (rowHeight + gap) + (rowHeight - placeable.height) / 2)
					x += widths[index] + gap
				}
			}
		}
	}
}

/**
 * Breaks a toolbar's [items] into rows no wider than [maxWidth], by their [widths]. An item of no width, such as a
 * weighted spacer, stays on the row it follows. A [separator] only stands between two controls of one row: one that
 * would open or close a row is left out.
 */
internal fun panelToolbarRows(items: List<Int>, widths: IntArray, separator: (Int) -> Boolean, gap: Int, maxWidth: Int): List<List<Int>> {
	val rows = mutableListOf<MutableList<Int>>()
	var used = 0
	// A separator and its place in the row, until a control follows it there.
	var pending: Pair<Int, Int>? = null
	for (item in items) {
		val row = rows.lastOrNull()
		if (separator(item)) {
			if (row != null) pending = item to row.size
			continue
		}
		val before = pending
		val lead = if (row == null) 0 else gap + if (before != null) widths[before.first] + gap else 0
		when {
			row == null || (widths[item] > 0 && used + lead + widths[item] > maxWidth) -> {
				rows += mutableListOf(item)
				used = widths[item]
				pending = null
			}
			widths[item] == 0 -> {
				row += item
				used += gap
			}
			else -> {
				if (before != null) row.add(before.second, before.first)
				row += item
				used += lead + widths[item]
				pending = null
			}
		}
	}
	return rows
}

@Composable
private fun PanelSearchField(
	search: PanelSearch,
	focusOnShow: Boolean,
	showClose: Boolean,
	onFocus: (Boolean) -> Unit,
	onClose: () -> Unit,
	modifier: Modifier,
) {
	val colors = LocalToolColors.current
	val focus = remember { FocusRequester() }
	if (focusOnShow) LaunchedEffect(Unit) { runQuietly { focus.requestFocus() } }
	CompactTextField(
		value = search.query,
		onValueChange = {
			// Closing a docked field leaves it focused, and typing opens it again.
			onFocus(true)
			search.onQueryChange(it)
		},
		placeholder = search.placeholder,
		leadingIcon = { IconSearch(tint = colors.textMuted) },
		trailingIcon = if (!showClose) null else {
			{
				CompactIconButton(onClick = onClose, tooltip = tr("parameters.clearSearch"), size = 16.dp) {
					IconClose(modifier = Modifier.size(8.dp), tint = colors.textMuted)
				}
			}
		},
		modifier = modifier
			.focusRequester(focus)
			.onFocusChanged { onFocus(it.hasFocus) }
			.onPreviewKeyEvent { event ->
				if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
					onClose()
					true
				} else false
			},
		height = PanelToolHeight,
	)
}

/** A toolbar's icon-only button. */
@Composable
internal fun PanelIconButton(
	onClick: () -> Unit,
	tooltip: String,
	enabled: Boolean = true,
	icon: @Composable () -> Unit,
) {
	CompactIconButton(onClick = onClick, enabled = enabled, size = PanelToolHeight, tooltip = tooltip, content = icon)
}

/** Expand all and collapse all, the pair before a toolbar's reset. */
@Composable
internal fun PanelExpandCollapseButtons(
	onExpandAll: () -> Unit,
	onCollapseAll: () -> Unit,
	enabled: Boolean = true,
) {
	val colors = LocalToolColors.current
	PanelIconButton(onClick = onExpandAll, enabled = enabled, tooltip = tr("canvas.hierarchy.expandAll")) {
		IconExpandAll(modifier = Modifier.size(11.dp), tint = colors.textMuted)
	}
	PanelIconButton(onClick = onCollapseAll, enabled = enabled, tooltip = tr("canvas.hierarchy.collapseAll")) {
		IconCollapseAll(modifier = Modifier.size(11.dp), tint = colors.textMuted)
	}
}

/** The reset at a toolbar's right end. */
@Composable
internal fun PanelResetButton(onClick: () -> Unit, tooltip: String, enabled: Boolean = true) {
	PanelIconButton(onClick = onClick, enabled = enabled, tooltip = tooltip) {
		IconReset(modifier = Modifier.size(11.dp), tint = LocalToolColors.current.textPrimary)
	}
}

/** Opens a preview canvas, for panels that act on the previewed model, while none is open. */
@Composable
internal fun PanelShowPreviewButton(state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	if (state.previewLive) return
	PanelIconButton(onClick = { viewModel.ensurePreviewCanvas(focus = true) }, tooltip = tr("window.showPreview")) {
		IconEye(visible = true, modifier = Modifier.size(12.dp), tint = LocalToolColors.current.textMuted)
	}
}

/** Muted one-line text in a toolbar: a canvas name, a count, a status. */
@Composable
internal fun PanelToolbarText(
	text: String,
	modifier: Modifier = Modifier,
	color: Color = LocalToolColors.current.textMuted,
	textAlign: TextAlign? = null,
) {
	Text(
		text = text,
		style = LocalToolTypography.current.caption.copy(fontSize = 10.5.sp),
		color = color,
		textAlign = textAlign,
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
		modifier = modifier,
	)
}

/** A toolbar's title, for panels that show one thing: the selection, the tool, the mesh. */
@Composable
internal fun PanelToolbarTitle(text: String, modifier: Modifier = Modifier) {
	Text(
		text = text,
		style = LocalToolTypography.current.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
		color = LocalToolColors.current.textPrimary,
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
		modifier = modifier,
	)
}

/** Icon button that slides its text label in beside the icon when the toolbar has room. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PanelToolButton(
	label: String,
	showLabel: Boolean,
	onClick: () -> Unit,
	enabled: Boolean,
	tooltip: String,
	active: Boolean = false,
	icon: @Composable () -> Unit,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val pressed by interaction.collectIsPressedAsState()
	TooltipArea(tooltip = { ParameterTooltip(tooltip) }, delayMillis = Motion.TooltipDelay) {
		Row(
			modifier = Modifier
				.height(PanelToolHeight)
				.widthIn(min = PanelToolHeight)
				.background(
					when {
						!enabled -> Color.Transparent
						pressed -> colors.controlActive
						hovered -> colors.controlHover
						else -> colors.controlBackground
					},
					RoundedCornerShape(Corners.Control),
				)
				.border(
					BorderStroke(1.dp, if (active) colors.accent else if (hovered && enabled) colors.borderHover else colors.border),
					RoundedCornerShape(Corners.Control),
				)
				.hoverable(interaction)
				.clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
				.handCursor(enabled)
				.padding(horizontal = PanelToolPadding),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Box(Modifier.size(PanelToolIconSize), contentAlignment = Alignment.Center) { icon() }
			PanelToolLabel(
				label,
				shown = showLabel,
				color = when {
					!enabled -> colors.textDisabled
					active -> colors.accent
					else -> colors.textPrimary
				},
				// At some scales the icon and its padding round to less than the button's minimum, which the label fills first.
				spare = { PanelToolHeight.roundToPx() - PanelToolIconSize.roundToPx() - 2 * PanelToolPadding.roundToPx() },
			)
		}
	}
}

/**
 * A toolbar control's label. It slides in when room appears, though not as the toolbar opens, and goes at once: the
 * toolbar has no room left for it by then. [spare] is what its control has left inside without widening.
 */
@Composable
private fun PanelToolLabel(label: String, shown: Boolean, color: Color, spare: Density.() -> Int = { 0 }) {
	if (!shown) return
	val toolbar = LocalPanelToolbarState.current
	val visible = remember { MutableTransitionState(toolbar?.opened != true).apply { targetState = true } }
	val taken = remember { IntArray(1) }
	DisposableEffect(toolbar) {
		onDispose {
			toolbar?.run { labels -= taken[0] }
			taken[0] = 0
		}
	}
	AnimatedVisibility(
		visible,
		modifier = Modifier.layout { measurable, constraints ->
			val placeable = measurable.measure(constraints)
			val widens = (placeable.width - spare().coerceAtLeast(0)).coerceAtLeast(0)
			toolbar?.run { labels += widens - taken[0] }
			taken[0] = widens
			layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
		},
		enter = expandHorizontally(tween(Motion.Fold)) + fadeIn(tween(Motion.Fold)),
	) {
		Text(
			text = label,
			style = LocalToolTypography.current.caption.copy(fontSize = 10.5.sp),
			color = color,
			maxLines = 1,
			softWrap = false,
			modifier = Modifier.padding(start = 4.dp),
		)
	}
}

/**
 * Toolbar switch: a sliding track that shows [checked] at a glance, with [label] - which may name the
 * current state - slid in beside it when the toolbar has room.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PanelToolSwitch(
	label: String,
	showLabel: Boolean,
	checked: Boolean,
	onCheckedChange: (Boolean) -> Unit,
	enabled: Boolean,
	tooltip: String,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val thumb by animateDpAsState(if (checked) 10.dp else 2.dp, tween(Motion.Fade))
	val track by animateColorAsState(
		when {
			!enabled -> colors.border.copy(alpha = 0.4f)
			checked -> colors.accent
			else -> colors.border
		},
		tween(Motion.Fade),
	)
	TooltipArea(tooltip = { ParameterTooltip(tooltip) }, delayMillis = Motion.TooltipDelay) {
		Row(
			modifier = Modifier
				.height(PanelToolHeight)
				.background(if (hovered && enabled) colors.controlHover else Color.Transparent, RoundedCornerShape(Corners.Control))
				.hoverable(interaction)
				.clickable(enabled = enabled, interactionSource = interaction, indication = null) { onCheckedChange(!checked) }
				.handCursor(enabled)
				.padding(horizontal = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Box(Modifier.size(width = 20.dp, height = 12.dp).background(track, RoundedCornerShape(6.dp))) {
				Box(
					Modifier
						.offset(x = thumb, y = 2.dp)
						.size(8.dp)
						.background(if (enabled) colors.controlThumb else colors.textDisabled, CircleShape),
				)
			}
			PanelToolLabel(
				label,
				shown = showLabel,
				color = when {
					!enabled -> colors.textDisabled
					checked -> colors.accent
					else -> colors.textPrimary
				},
			)
		}
	}
}

@Composable
internal fun PanelToolbarSeparator() {
	Box(
		Modifier
			.layoutId(PanelToolbarSeparatorId)
			.padding(horizontal = 2.dp)
			.width(1.dp)
			.height(14.dp)
			.background(LocalToolColors.current.divider),
	)
}

/** Collapsible folder-style header row, as the parameters panel draws its folders. */
@Composable
internal fun PanelSectionRow(
	title: String,
	open: Boolean,
	onToggle: () -> Unit,
	modifier: Modifier = Modifier,
	count: Int? = null,
	icon: (@Composable () -> Unit)? = { IconFolder(tint = LocalToolColors.current.accent, modifier = Modifier.size(12.dp)) },
	trailing: (@Composable RowScope.() -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	Row(
		modifier = modifier
			.fillMaxWidth()
			.background(if (hovered) colors.controlHover.copy(alpha = 0.55f) else colors.panelElevated.copy(alpha = 0.55f))
			.hoverable(interaction)
			.handCursor()
			.clickable(interactionSource = interaction, indication = null, onClick = onToggle)
			.padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		IconChevron(expanded = open, tint = colors.textMuted, modifier = Modifier.size(10.dp))
		Spacer(Modifier.width(4.dp))
		if (icon != null) {
			icon()
			Spacer(Modifier.width(4.dp))
		}
		Text(
			text = title,
			style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
			color = colors.textPrimary,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		if (count != null) Text(text = "$count", style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
		trailing?.invoke(this)
	}
}

/** A chevron turned to point up or down, for move-up and move-down buttons. */
@Composable
internal fun IconArrowVertical(up: Boolean, tint: Color, modifier: Modifier = Modifier.size(11.dp)) {
	IconChevron(expanded = true, tint = tint, modifier = if (up) modifier.rotate(180f) else modifier)
}

/** The dock divider, shared by panel interiors. Dragging changes layout immediately, without animation. */
@Composable
internal fun Modifier.panelDivider(horizontal: Boolean, highlighted: Boolean = false, onResize: (Float) -> Unit): Modifier {
    val colors = LocalToolColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var resizing by remember { mutableStateOf(false) }
    val resize by androidx.compose.runtime.rememberUpdatedState(onResize)
    val batchKey = remember { Any() }
    DisposableEffect(batchKey) {
        onDispose { io.github.psd2live.render.FrameInputBatcher.cancelKey(batchKey) }
    }
    return background(colors.windowBackground).hoverable(interaction)
        .pointerHoverIcon(androidx.compose.ui.input.pointer.PointerIcon(java.awt.Cursor.getPredefinedCursor(
            if (horizontal) java.awt.Cursor.E_RESIZE_CURSOR else java.awt.Cursor.N_RESIZE_CURSOR)))
        .drawBehind {
            val color = if (hovered || resizing || highlighted) colors.accent else colors.windowBackground
            if (horizontal) drawLine(color, androidx.compose.ui.geometry.Offset(size.width / 2, 0f),
                androidx.compose.ui.geometry.Offset(size.width / 2, size.height), 1.dp.toPx())
            else drawLine(color, androidx.compose.ui.geometry.Offset(0f, size.height / 2),
                androidx.compose.ui.geometry.Offset(size.width, size.height / 2), 1.dp.toPx())
        }.pointerInput(horizontal) {
            detectDragGestures(
                onDragStart = { resizing = true },
                onDragEnd = {
                    io.github.psd2live.render.FrameInputBatcher.flushKey(batchKey)
                    resizing = false
                },
                onDragCancel = {
                    io.github.psd2live.render.FrameInputBatcher.flushKey(batchKey)
                    resizing = false
                },
            ) { change, delta ->
                change.consume()
                val d = if (horizontal) delta.x else delta.y
                io.github.psd2live.render.FrameInputBatcher.accumulateDelta(batchKey, d) { total ->
                    resize(total)
                }
            }
        }
}
