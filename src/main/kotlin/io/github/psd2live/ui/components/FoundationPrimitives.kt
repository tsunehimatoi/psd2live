/** Lightweight Foundation-backed Text, Divider, Surface, and progress indicator primitives. */
package io.github.psd2live.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography

/**
 * Lightweight Foundation-backed primitives replacing `androidx.compose.material` so the app does
 * not pull in the Material library. Styled through [LocalToolColors] and [LocalToolTypography].
 */
@Composable
fun Text(
	text: String,
	modifier: Modifier = Modifier,
	color: Color = Color.Unspecified,
	fontSize: TextUnit = TextUnit.Unspecified,
	fontStyle: FontStyle? = null,
	fontWeight: FontWeight? = null,
	fontFamily: FontFamily? = null,
	letterSpacing: TextUnit = TextUnit.Unspecified,
	textDecoration: TextDecoration? = null,
	textAlign: TextAlign? = null,
	lineHeight: TextUnit = TextUnit.Unspecified,
	overflow: TextOverflow = TextOverflow.Clip,
	softWrap: Boolean = true,
	maxLines: Int = Int.MAX_VALUE,
	minLines: Int = 1,
	onTextLayout: ((TextLayoutResult) -> Unit)? = null,
	style: TextStyle = LocalToolTypography.current.body,
) {
	val resolvedColor = color.takeOrElse {
		style.color.takeOrElse { LocalToolColors.current.textPrimary }
	}
	val mergedStyle = style.merge(
		TextStyle(
			color = resolvedColor,
			fontSize = fontSize,
			fontWeight = fontWeight,
			textAlign = textAlign ?: TextAlign.Unspecified,
			lineHeight = lineHeight,
			fontFamily = fontFamily,
			textDecoration = textDecoration,
			fontStyle = fontStyle,
			letterSpacing = letterSpacing,
		),
	)
	BasicText(
		text = text,
		modifier = modifier,
		style = mergedStyle,
		onTextLayout = onTextLayout,
		overflow = overflow,
		softWrap = softWrap,
		maxLines = maxLines,
		minLines = minLines,
	)
}

@Composable
fun Text(
	text: AnnotatedString,
	modifier: Modifier = Modifier,
	color: Color = Color.Unspecified,
	fontSize: TextUnit = TextUnit.Unspecified,
	fontStyle: FontStyle? = null,
	fontWeight: FontWeight? = null,
	fontFamily: FontFamily? = null,
	letterSpacing: TextUnit = TextUnit.Unspecified,
	textDecoration: TextDecoration? = null,
	textAlign: TextAlign? = null,
	lineHeight: TextUnit = TextUnit.Unspecified,
	overflow: TextOverflow = TextOverflow.Clip,
	softWrap: Boolean = true,
	maxLines: Int = Int.MAX_VALUE,
	minLines: Int = 1,
	onTextLayout: (TextLayoutResult) -> Unit = {},
	style: TextStyle = LocalToolTypography.current.body,
) {
	val resolvedColor = color.takeOrElse {
		style.color.takeOrElse { LocalToolColors.current.textPrimary }
	}
	val mergedStyle = style.merge(
		TextStyle(
			color = resolvedColor,
			fontSize = fontSize,
			fontWeight = fontWeight,
			textAlign = textAlign ?: TextAlign.Unspecified,
			lineHeight = lineHeight,
			fontFamily = fontFamily,
			textDecoration = textDecoration,
			fontStyle = fontStyle,
			letterSpacing = letterSpacing,
		),
	)
	BasicText(
		text = text,
		modifier = modifier,
		style = mergedStyle,
		onTextLayout = onTextLayout,
		overflow = overflow,
		softWrap = softWrap,
		maxLines = maxLines,
		minLines = minLines,
	)
}

@Composable
fun Divider(
	modifier: Modifier = Modifier,
	color: Color = LocalToolColors.current.divider,
	thickness: Dp = 1.dp,
	startIndent: Dp = 0.dp,
) {
	val indentMod = if (startIndent != 0.dp) Modifier.padding(start = startIndent) else Modifier
	Box(
		modifier
			.then(indentMod)
			.fillMaxWidth()
			.height(thickness)
			.background(color),
	)
}

@Composable
fun Surface(
	modifier: Modifier = Modifier,
	shape: Shape = RectangleShape,
	color: Color = LocalToolColors.current.panelBackground,
	contentColor: Color = LocalToolColors.current.textPrimary,
	border: BorderStroke? = null,
	elevation: Dp = 0.dp,
	content: @Composable () -> Unit,
) {
	Box(
		modifier = modifier
			.then(if (elevation > 0.dp) Modifier.shadow(elevation, shape, clip = false) else Modifier)
			.background(color = color, shape = shape)
			.then(if (border != null) Modifier.border(border, shape) else Modifier)
			.clip(shape),
		propagateMinConstraints = true,
	) {
		content()
	}
}

@Composable
fun LinearProgressIndicator(
	progress: Float,
	modifier: Modifier = Modifier,
	color: Color = LocalToolColors.current.accent,
	backgroundColor: Color = LocalToolColors.current.controlBackground,
	strokeCap: StrokeCap = StrokeCap.Butt,
) {
	val fraction = progress.coerceIn(0f, 1f)
	Canvas(modifier.height(4.dp)) {
		val y = size.height / 2f
		drawLine(
			color = backgroundColor,
			start = Offset(0f, y),
			end = Offset(size.width, y),
			strokeWidth = size.height,
			cap = strokeCap,
		)
		if (fraction > 0f) {
			drawLine(
				color = color,
				start = Offset(0f, y),
				end = Offset(size.width * fraction, y),
				strokeWidth = size.height,
				cap = strokeCap,
			)
		}
	}
}

@Composable
fun LinearProgressIndicator(
	modifier: Modifier = Modifier,
	color: Color = LocalToolColors.current.accent,
	backgroundColor: Color = LocalToolColors.current.controlBackground,
	strokeCap: StrokeCap = StrokeCap.Butt,
) {
	val transition = rememberInfiniteTransition()
	val phase by transition.animateFloat(
		initialValue = 0f,
		targetValue = 1f,
		animationSpec = infiniteRepeatable(
			animation = tween(durationMillis = 1200, easing = LinearEasing),
			repeatMode = RepeatMode.Restart,
		),
	)
	Canvas(modifier.height(4.dp)) {
		val y = size.height / 2f
		drawLine(
			color = backgroundColor,
			start = Offset(0f, y),
			end = Offset(size.width, y),
			strokeWidth = size.height,
			cap = strokeCap,
		)
		val barWidth = size.width * 0.35f
		val travel = size.width + barWidth
		val head = phase * travel
		val startX = (head - barWidth).coerceIn(0f, size.width)
		val endX = head.coerceIn(0f, size.width)
		if (endX > startX) {
			drawLine(
				color = color,
				start = Offset(startX, y),
				end = Offset(endX, y),
				strokeWidth = size.height,
				cap = strokeCap,
			)
		}
	}
}

@Composable
fun CircularProgressIndicator(
	modifier: Modifier = Modifier,
	color: Color = LocalToolColors.current.accent,
	strokeWidth: Dp = 2.dp,
) {
	val transition = rememberInfiniteTransition()
	val angle by transition.animateFloat(
		initialValue = 0f,
		targetValue = 360f,
		animationSpec = infiniteRepeatable(
			animation = tween(durationMillis = 900, easing = LinearEasing),
			repeatMode = RepeatMode.Restart,
		),
	)
	Canvas(modifier.size(16.dp)) {
		val strokePx = strokeWidth.toPx()
		val inset = strokePx / 2f
		drawArc(
			color = color,
			startAngle = angle,
			sweepAngle = 270f,
			useCenter = false,
			topLeft = Offset(inset, inset),
			size = Size(size.width - strokePx, size.height - strokePx),
			style = Stroke(width = strokePx, cap = StrokeCap.Round),
		)
	}
}
