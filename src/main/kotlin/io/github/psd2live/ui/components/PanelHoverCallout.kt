/** Non-focusable hover callout popup with directional arrow positioned beside a panel edge. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.ui.theme.LocalToolColors
import kotlin.math.roundToInt

/**
 * Unified non-focusable hover callout floating outside a panel's edge with a directional pointer arrow.
 *
 * Places itself to the right of the anchor container by default (flipping to the left when window space
 * is tight), clamps vertically within the window, and keeps the arrow aimed at [anchorYInAnchor].
 * Used by ArtMesh row previews, relation trace previews, and DrawOrder ruler previews so all three
 * share one chrome, arrow geometry, and placement behavior.
 */
@Composable
internal fun PanelHoverCallout(
	anchorYInAnchor: Float,
	gapPx: Int = 0,
	content: @Composable () -> Unit,
) {
	val colors = LocalToolColors.current
	var placedOnRight by remember { mutableStateOf(true) }
	var arrowYInPopup by remember { mutableStateOf(0f) }

	val positionProvider = remember(anchorYInAnchor, gapPx) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				val rightX = anchorBounds.right + gapPx
				val onRight = rightX + popupContentSize.width <= windowSize.width
				val x = if (onRight) {
					rightX
				} else {
					(anchorBounds.left - gapPx - popupContentSize.width).coerceAtLeast(0)
				}
				val desiredCenterY = anchorBounds.top + anchorYInAnchor
				val y = (desiredCenterY - popupContentSize.height / 2f).roundToInt()
					.coerceIn(8, (windowSize.height - popupContentSize.height - 8).coerceAtLeast(8))
				placedOnRight = onRight
				arrowYInPopup = (desiredCenterY - y).coerceIn(10f, (popupContentSize.height - 10f).coerceAtLeast(10f))
				return IntOffset(x, y)
			}
		}
	}

	Popup(
		popupPositionProvider = positionProvider,
		properties = PopupProperties(focusable = false, clippingEnabled = false),
	) {
		Box(
			modifier = Modifier
				.drawBehind {
					val arrowW = 8.dp.toPx()
					val halfArrow = 6.dp.toPx().coerceAtMost(size.height / 2f)
					val tipY = arrowYInPopup.coerceIn(halfArrow, (size.height - halfArrow).coerceAtLeast(halfArrow))
					val outline = Path().apply {
						if (placedOnRight) {
							moveTo(arrowW, 0f)
							lineTo(size.width, 0f)
							lineTo(size.width, size.height)
							lineTo(arrowW, size.height)
							lineTo(arrowW, tipY + halfArrow)
							lineTo(0f, tipY)
							lineTo(arrowW, tipY - halfArrow)
							close()
						} else {
							val bodyRight = size.width - arrowW
							moveTo(0f, 0f)
							lineTo(bodyRight, 0f)
							lineTo(bodyRight, tipY - halfArrow)
							lineTo(size.width, tipY)
							lineTo(bodyRight, tipY + halfArrow)
							lineTo(bodyRight, size.height)
							lineTo(0f, size.height)
							close()
						}
					}
					drawPath(outline, colors.panelBackground)
					drawPath(outline, colors.border, style = Stroke(1.dp.toPx()))
				}
				.padding(
					start = if (placedOnRight) 8.dp else 0.dp,
					end = if (placedOnRight) 0.dp else 8.dp,
				),
		) {
			content()
		}
	}
}
