/**
 * Review stage view and before/after comparator canvas for inspecting enhanced textures before
 * committing them in one atomic history step.
 */
package io.github.psd2live.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.EnhanceExecutionItemResult
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.EnhanceBackdropMode
import io.github.psd2live.ui.state.EnhanceCompareMode
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.state.TextureEnhanceUiState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.utils.rgbaImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Cursor
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun ColumnScope.ReviewStageView(
	ui: TextureEnhanceUiState,
	controller: TextureEnhanceController,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var compareMode by remember { mutableStateOf(EnhanceCompareMode.SPLIT) }
	var backdropMode by remember { mutableStateOf(EnhanceBackdropMode.CHECKERBOARD) }
	var splitFraction by remember { mutableStateOf(0.5f) }
	var zoom by remember { mutableStateOf(1f) }

	val selectedResult = ui.results.firstOrNull { it.planItem.itemKey == ui.selectedReviewKey }
		?: ui.results.firstOrNull()

	if (ui.commitError != null) {
		InlineBanner(text = ui.commitError, color = colors.error, container = colors.errorContainer)
	}

	Row(
		modifier = Modifier.weight(1f).fillMaxWidth(),
		horizontalArrangement = Arrangement.spacedBy(10.dp),
	) {
		// Left list of processed items
		Column(
			modifier = Modifier
				.width(280.dp)
				.fillMaxHeight()
				.background(colors.panelElevated, RoundedCornerShape(Corners.Control))
				.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
		) {
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.background(colors.windowBackground.copy(alpha = 0.55f))
					.padding(horizontal = 8.dp, vertical = 5.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					tr("enhance.review.listTitle", ui.results.size),
					style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
				)
			}
			Divider(color = colors.divider, thickness = 1.dp)

			LazyColumn(modifier = Modifier.fillMaxSize()) {
				items(ui.results, key = { it.planItem.itemKey }) { result ->
					val isSelected = result.planItem.itemKey == selectedResult?.planItem?.itemKey
					val hasDrift = result.output?.warnings?.contains(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT) == true
					ReviewItemRow(
						result = result,
						selected = isSelected,
						hasDrift = hasDrift,
						applyChecked = result.planItem.itemKey in ui.applyItemKeys,
						rebuildMeshChecked = result.planItem.itemKey in ui.rebuildMeshItemKeys,
						onSelect = { controller.selectReviewItem(result.planItem.itemKey) },
						onToggleApply = { controller.setReviewItemApply(result.planItem.itemKey, it) },
						onToggleRebuildMesh = { controller.setReviewItemRebuildMesh(result.planItem.itemKey, it) },
					)
					Divider(color = colors.divider.copy(alpha = 0.45f), thickness = 0.5.dp)
				}
			}
		}

		// Right comparator canvas + controls
		Column(
			modifier = Modifier.weight(1f).fillMaxHeight(),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactToggleChip(
					text = tr("enhance.compare.split"),
					selected = compareMode == EnhanceCompareMode.SPLIT,
					onToggle = { compareMode = EnhanceCompareMode.SPLIT },
					showCheckWhenSelected = false,
				)
				CompactToggleChip(
					text = tr("enhance.compare.sideBySide"),
					selected = compareMode == EnhanceCompareMode.SIDE_BY_SIDE,
					onToggle = { compareMode = EnhanceCompareMode.SIDE_BY_SIDE },
					showCheckWhenSelected = false,
				)
				Spacer(Modifier.width(4.dp))
				CompactToggleChip(
					text = tr("enhance.backdrop.checker"),
					selected = backdropMode == EnhanceBackdropMode.CHECKERBOARD,
					onToggle = { backdropMode = EnhanceBackdropMode.CHECKERBOARD },
					showCheckWhenSelected = false,
				)
				CompactToggleChip(
					text = tr("enhance.backdrop.black"),
					selected = backdropMode == EnhanceBackdropMode.BLACK,
					onToggle = { backdropMode = EnhanceBackdropMode.BLACK },
					showCheckWhenSelected = false,
				)
				CompactToggleChip(
					text = tr("enhance.backdrop.white"),
					selected = backdropMode == EnhanceBackdropMode.WHITE,
					onToggle = { backdropMode = EnhanceBackdropMode.WHITE },
					showCheckWhenSelected = false,
				)
				Spacer(Modifier.weight(1f))
				for (z in listOf(1f, 2f, 4f)) {
					CompactToggleChip(
						text = if (z == 1f) tr("enhance.compare.fit") else "${z.toInt()}×",
						selected = zoom == z,
						onToggle = { zoom = z },
						showCheckWhenSelected = false,
					)
				}
			}

			Box(
				modifier = Modifier
					.weight(1f)
					.fillMaxWidth()
					.clip(RoundedCornerShape(Corners.Control))
					.border(1.dp, colors.border, RoundedCornerShape(Corners.Control)),
			) {
				val beforeRaster = selectedResult?.planItem?.raster
				val afterRaster = selectedResult?.output?.raster
				if (beforeRaster != null && afterRaster != null) {
					BeforeAfterComparatorCanvas(
						before = beforeRaster,
						after = afterRaster,
						compareMode = compareMode,
						backdropMode = backdropMode,
						splitFraction = splitFraction,
						zoom = zoom,
						onSplitChange = { splitFraction = it },
						modifier = Modifier.fillMaxSize(),
					)
				} else {
					Box(
						Modifier.fillMaxSize().background(colors.inputBackground),
						contentAlignment = Alignment.Center,
					) {
						Text(
							text = selectedResult?.error ?: tr("enhance.review.noPreview"),
							style = typography.caption,
							color = if (selectedResult?.error != null) colors.error else colors.textMuted,
						)
					}
				}
			}

			selectedResult?.output?.let { out ->
				val hasDrift = AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT in out.warnings
				Row(
					modifier = Modifier.fillMaxWidth(),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(10.dp),
				) {
					Text(
						text = "${selectedResult.planItem.displayName}: ${selectedResult.planItem.sourceWidth}×${selectedResult.planItem.sourceHeight} → ${out.raster.width}×${out.raster.height}",
						style = typography.monoSmall.copy(fontSize = 10.5.sp),
						color = colors.textPrimary,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.weight(1f),
					)
					Text(
						text = tr(
							"enhance.review.alignmentMetrics",
							"%.1f".format(out.alignmentDriftPx),
							"%.2f".format(out.alignmentIoU),
						),
						style = typography.monoSmall.copy(fontSize = 10.sp),
						color = if (hasDrift) colors.warning else colors.textMuted,
					)
				}
			}
		}
	}
}

@Composable
private fun ReviewItemRow(
	result: EnhanceExecutionItemResult,
	selected: Boolean,
	hasDrift: Boolean,
	applyChecked: Boolean,
	rebuildMeshChecked: Boolean,
	onSelect: () -> Unit,
	onToggleApply: (Boolean) -> Unit,
	onToggleRebuildMesh: (Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Column(
		modifier = Modifier
			.fillMaxWidth()
			.background(if (selected) colors.selection else Color.Transparent)
			.handCursor()
			.clickable(onClick = onSelect)
			.padding(horizontal = 8.dp, vertical = 6.dp),
		verticalArrangement = Arrangement.spacedBy(3.dp),
	) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = result.planItem.displayName,
				style = typography.body.copy(fontSize = 11.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
				color = if (selected) colors.selectionText else colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			if (hasDrift) {
				StatusPill(AssetBridgeConstants.WARNING_ALIGNMENT_DRIFT, colors.warning, colors.warning.copy(alpha = 0.18f))
			} else if (result.output?.cacheHit == true) {
				StatusPill(tr("enhance.badge.cached"), colors.highlight, colors.highlightContainer)
			}
		}
		val out = result.output
		if (result.succeeded && out != null) {
			Text(
				text = "${result.planItem.sourceWidth}×${result.planItem.sourceHeight} → ${out.raster.width}×${out.raster.height}",
				style = typography.monoSmall.copy(fontSize = 10.sp),
				color = colors.textMuted,
			)
			Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
				CompactCheckbox(
					checked = applyChecked,
					onCheckedChange = onToggleApply,
					label = tr("enhance.review.applyItem"),
				)
				CompactCheckbox(
					checked = rebuildMeshChecked,
					onCheckedChange = onToggleRebuildMesh,
					enabled = applyChecked,
					label = tr("enhance.review.rebuildMesh"),
				)
			}
		} else {
			Text(
				text = result.error ?: tr("enhance.review.failed"),
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.error,
				maxLines = 2,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

@Composable
private fun BeforeAfterComparatorCanvas(
	before: LayerRaster,
	after: LayerRaster,
	compareMode: EnhanceCompareMode,
	backdropMode: EnhanceBackdropMode,
	splitFraction: Float,
	zoom: Float,
	onSplitChange: (Float) -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val beforeBmp by produceState<ImageBitmap?>(null, before) {
		value = withContext(Dispatchers.Default) { rgbaImageBitmap(before.width, before.height, before.rgba) }
	}
	val afterBmp by produceState<ImageBitmap?>(null, after) {
		value = withContext(Dispatchers.Default) { rgbaImageBitmap(after.width, after.height, after.rgba) }
	}
	var pan by remember(before, after, zoom) { mutableStateOf(Offset.Zero) }
	val splitState = remember { mutableStateOf(splitFraction) }
	splitState.value = splitFraction

	Box(modifier = modifier) {
		Canvas(
			modifier = Modifier
				.fillMaxSize()
				.pointerHoverIcon(
					if (compareMode == EnhanceCompareMode.SPLIT) {
						PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR))
					} else {
						PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR))
					},
				)
				.pointerInput(compareMode, zoom) {
					detectDragGestures { change, dragAmount ->
						change.consume()
						if (compareMode == EnhanceCompareMode.SPLIT && size.width > 0) {
							val next = (change.position.x / size.width.toFloat()).coerceIn(0.02f, 0.98f)
							onSplitChange(next)
						} else if (zoom > 1f) {
							pan += dragAmount
						}
					}
				},
		) {
			drawComparatorBackdrop(backdropMode, colors.checkerLight, colors.checkerDark)
			val b = beforeBmp
			val a = afterBmp
			if (b == null || a == null) return@Canvas

			val pad = 16.dp.toPx()
			if (compareMode == EnhanceCompareMode.SPLIT) {
				val availW = (size.width - pad * 2f).coerceAtLeast(1f)
				val availH = (size.height - pad * 2f).coerceAtLeast(1f)
				val fitScale = min(availW / a.width.toFloat(), availH / a.height.toFloat()) * zoom
				val drawW = (a.width * fitScale).roundToInt().coerceAtLeast(1)
				val drawH = (a.height * fitScale).roundToInt().coerceAtLeast(1)
				val dstX = ((size.width - drawW) / 2f + pan.x).roundToInt()
				val dstY = ((size.height - drawH) / 2f + pan.y).roundToInt()
				val splitX = (size.width * splitState.value).coerceIn(0f, size.width)

				clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
					drawImage(
						image = b,
						dstOffset = IntOffset(dstX, dstY),
						dstSize = IntSize(drawW, drawH),
						filterQuality = FilterQuality.None,
					)
				}
				clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
					drawImage(
						image = a,
						dstOffset = IntOffset(dstX, dstY),
						dstSize = IntSize(drawW, drawH),
						filterQuality = if (zoom >= 2f) FilterQuality.None else FilterQuality.Low,
					)
				}
				drawLine(
					color = colors.accent,
					start = Offset(splitX, 0f),
					end = Offset(splitX, size.height),
					strokeWidth = 2.dp.toPx(),
				)
				val handleRadius = 8.dp.toPx()
				drawCircle(
					color = colors.accent,
					radius = handleRadius,
					center = Offset(splitX, size.height / 2f),
				)
				drawCircle(
					color = colors.accentText,
					radius = handleRadius * 0.42f,
					center = Offset(splitX, size.height / 2f),
				)
			} else {
				val halfW = size.width / 2f
				val availW = (halfW - pad * 1.5f).coerceAtLeast(1f)
				val availH = (size.height - pad * 2f).coerceAtLeast(1f)
				val fitScale = min(availW / a.width.toFloat(), availH / a.height.toFloat()) * zoom
				val drawW = (a.width * fitScale).roundToInt().coerceAtLeast(1)
				val drawH = (a.height * fitScale).roundToInt().coerceAtLeast(1)
				val y = ((size.height - drawH) / 2f + pan.y).roundToInt()

				clipRect(0f, 0f, halfW, size.height) {
					val lx = ((halfW - drawW) / 2f + pan.x).roundToInt()
					drawImage(b, dstOffset = IntOffset(lx, y), dstSize = IntSize(drawW, drawH), filterQuality = FilterQuality.None)
				}
				clipRect(halfW, 0f, size.width, size.height) {
					val rx = (halfW + (halfW - drawW) / 2f + pan.x).roundToInt()
					drawImage(a, dstOffset = IntOffset(rx, y), dstSize = IntSize(drawW, drawH), filterQuality = FilterQuality.Low)
				}
				drawLine(colors.divider, Offset(halfW, 0f), Offset(halfW, size.height), strokeWidth = 1.dp.toPx())
			}
		}

		ComparatorTag(tr("enhance.compare.before"), Modifier.align(Alignment.TopStart).padding(8.dp))
		ComparatorTag(tr("enhance.compare.after"), Modifier.align(Alignment.TopEnd).padding(8.dp))
	}
}

private fun DrawScope.drawComparatorBackdrop(mode: EnhanceBackdropMode, checkerLight: Color, checkerDark: Color) {
	when (mode) {
		EnhanceBackdropMode.BLACK -> drawRect(Color.Black)
		EnhanceBackdropMode.WHITE -> drawRect(Color.White)
		EnhanceBackdropMode.CHECKERBOARD -> {
			drawRect(checkerLight)
			val cell = 10.dp.toPx().coerceAtLeast(4f)
			var y = 0f
			var row = 0
			while (y < size.height) {
				var x = if (row % 2 == 0) 0f else cell
				while (x < size.width) {
					drawRect(
						color = checkerDark,
						topLeft = Offset(x, y),
						size = Size(minOf(cell, size.width - x), minOf(cell, size.height - y)),
					)
					x += cell * 2f
				}
				y += cell
				row++
			}
		}
	}
}

@Composable
private fun ComparatorTag(text: String, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	Box(
		modifier = modifier
			.clip(RoundedCornerShape(Corners.Control))
			.background(colors.panelBackground.copy(alpha = 0.85f))
			.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
			.padding(horizontal = 6.dp, vertical = 2.dp),
	) {
		Text(text, style = typography.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold), color = colors.textPrimary)
	}
}
