/** 18-grid compact vector icons for editor toolbars, hierarchy rows, and pipeline controls. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import io.github.psd2live.ui.theme.LocalToolColors

/** An eye, open when [visible]; struck through when hidden. */
@Composable
fun IconEye(
	visible: Boolean,
	modifier: Modifier = Modifier.size(16.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	val eye = path {
		m(1.8f, 9f)
		c(4.2f, 4.2f, 13.8f, 4.2f, 16.2f, 9f)
		c(13.8f, 13.8f, 4.2f, 13.8f, 1.8f, 9f)
		z()
	}
	if (visible) {
		shape(eye)
		ring(9f, 9f, 2.6f)
		dot(9f, 9f, 1.1f)
	} else {
		// The slash cuts a gap through the eye so it reads at small sizes.
		behind(path { m(1.6f, 4.4f); l(13.6f, 16.4f); l(16.4f, 13.6f); l(4.4f, 1.6f); z() }) { outline(eye) }
		line(3f, 3f, 15f, 15f)
	}
}

/** Play: a rounded triangle. */
@Composable
fun IconPlay(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	val play = path { m(5.2f, 3.4f); l(14.8f, 9f); l(5.2f, 14.6f); z() }
	fill(play)
	outline(play)
}

/** Pause: two rounded bars. */
@Composable
fun IconPause(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	fillBox(4.4f, 3.4f, 3.4f, 11.2f, 1f)
	fillBox(10.2f, 3.4f, 3.4f, 11.2f, 1f)
}

/** Reset: a turn back round to the start. */
@Composable
fun IconReset(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	arcArrow(9f, 9.4f, 6.2f, 180f, -125f, head = 3.2f)
}

/** Curved back arrow for undo. */
@Composable
fun IconUndo(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { undoArrow() }

/** Curved forward arrow for redo: [IconUndo] mirrored. */
@Composable
fun IconRedo(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { mirrored { undoArrow() } }

/** Blender-style auto-keying: a record dot, red while it records. */
@Composable
fun IconAutoKey(
	modifier: Modifier = Modifier.size(12.dp),
	active: Boolean = false,
	tint: Color = LocalToolColors.current.textPrimary,
) {
	val record = LocalToolColors.current.error
	GridIcon(modifier, tint) {
		ring(9f, 9f, 6.8f)
		if (active) dot(9f, 9f, 4.2f, tone(record)) else dot(9f, 9f, 2.6f)
	}
}

/** A padlock, its shackle closed when [locked]. */
@Composable
fun IconLock(
	locked: Boolean,
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) {
	// The keyhole is punched in the panel colour the icon sits on.
	val keyhole = LocalToolColors.current.panelBackground
	GridIcon(modifier, tint) {
		if (locked) {
			outline(path { m(5.8f, 8.2f); l(5.8f, 6f); c(5.8f, 1.8f, 12.2f, 1.8f, 12.2f, 6f); l(12.2f, 8.2f) })
			fillBox(3.4f, 8f, 11.2f, 8f, 1.6f)
			dot(9f, 11.4f, 1.3f, keyhole)
			line(9f, 11.6f, 9f, 13.4f, tint = keyhole)
		} else {
			outline(path { m(5.8f, 8.2f); l(5.8f, 5.4f); c(5.8f, 1.4f, 11.6f, 1f, 12.2f, 4.6f) })
			panel(3.4f, 8f, 11.2f, 8f, 1.6f)
		}
	}
}

/** The pointer, filled while the model follows it. */
@Composable
fun IconMouse(
	active: Boolean,
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	val arrow = path {
		m(4.5f, 2.5f); l(4.5f, 14.5f); l(7.6f, 11.8f); l(9.5f, 16f); l(11.6f, 15.1f); l(9.7f, 10.9f); l(13.8f, 10.8f); z()
	}
	shape(arrow, body = if (active) color else soft)
}

/** Physics: a swinging pendulum, its bob filled while physics runs. */
@Composable
fun IconPhysics(
	active: Boolean,
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	// The swing it came from.
	arc(9f, 2.8f, 11.6f, 98f, 30f, width = ICON_FINE, tint = color.copy(alpha = color.alpha * 0.55f))
	line(4.6f, 2.8f, 13.4f, 2.8f)
	line(9f, 2.8f, 11.8f, 11.2f)
	dot(12.6f, 13.4f, 2.6f, if (active) color else soft)
	ring(12.6f, 13.4f, 2.6f)
}

/** A magnifying glass. */
@Composable
fun IconSearch(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	ring(7.8f, 7.8f, 5.2f)
	line(11.7f, 11.7f, 15.6f, 15.6f, width = 1.8f)
}

/**
 * "文 / A" translation glyph marking the language choice: "文" at top-left, "A" at bottom-right.
 */
@Composable
fun IconLanguage(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	line(5.4f, 1.8f, 5.4f, 3.4f)
	line(1.8f, 3.6f, 9.0f, 3.6f)
	outline(path { m(7.4f, 3.6f); q(6.2f, 7.6f, 2.0f, 9.8f) })
	outline(path { m(3.4f, 4.8f); q(5.4f, 7.6f, 8.8f, 9.6f) })
	outline(path { m(9.4f, 16.0f); l(12.7f, 8.2f); l(16.0f, 16.0f) })
	line(10.6f, 13.5f, 14.8f, 13.5f)
}

/** Parameter chain with rounded links and clear negative space at small sizes. */
@Composable
fun IconParameterLink(
	linked: Boolean,
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) {
	// Fixed viewports keep the rings proportional even in a square icon slot.
	// Upper-right and lower-left rings cross at (4.5, 10) and (7.5, 14).
	// Alternate the interrupted strand at each crossing to show an interlocking weave.
	val upperLink = remember {
		Path().apply {
			moveTo(4.5f, 8.2f)
			lineTo(4.5f, 3.5f)
			cubicTo(4.5f, 2.4f, 5.4f, 1.5f, 6.5f, 1.5f)
			lineTo(8.5f, 1.5f)
			cubicTo(9.6f, 1.5f, 10.5f, 2.4f, 10.5f, 3.5f)
			lineTo(10.5f, 12f)
			cubicTo(10.5f, 13.1f, 9.6f, 14f, 8.5f, 14f)
			lineTo(6.5f, 14f)
			cubicTo(5.4f, 14f, 4.5f, 13.1f, 4.5f, 12f)
			lineTo(4.5f, 11.8f)
		}
	}
	val lowerLink = remember {
		Path().apply {
			moveTo(7.5f, 15.8f)
			lineTo(7.5f, 20.5f)
			cubicTo(7.5f, 21.6f, 6.6f, 22.5f, 5.5f, 22.5f)
			lineTo(3.5f, 22.5f)
			cubicTo(2.4f, 22.5f, 1.5f, 21.6f, 1.5f, 20.5f)
			lineTo(1.5f, 12f)
			cubicTo(1.5f, 10.9f, 2.4f, 10f, 3.5f, 10f)
			lineTo(5.5f, 10f)
			cubicTo(6.6f, 10f, 7.5f, 10.9f, 7.5f, 12f)
			lineTo(7.5f, 12.2f)
		}
	}
	val openLink = remember {
		Path().apply {
			moveTo(2.5f, 9f)
			lineTo(2.5f, 5f)
			cubicTo(2.5f, 3.1f, 4.1f, 1.5f, 6f, 1.5f)
			cubicTo(7.9f, 1.5f, 9.5f, 3.1f, 9.5f, 5f)
			lineTo(9.5f, 11f)
			cubicTo(9.5f, 12.9f, 7.9f, 14.5f, 6f, 14.5f)
			cubicTo(5.2f, 14.5f, 4.5f, 14.2f, 3.9f, 13.7f)
		}
	}
	Canvas(modifier = modifier) {
		val viewportHeight = if (linked) 24f else 16f
		val scale = minOf(size.width / 12f, size.height / viewportHeight)
		withTransform({
			translate((size.width - 12f * scale) / 2f, (size.height - viewportHeight * scale) / 2f)
			scale(scale, scale, pivot = Offset.Zero)
		}) {
			val stroke = Stroke(width = 1.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
			if (linked) {
				drawPath(upperLink, tint, style = stroke)
				drawPath(lowerLink, tint, style = stroke)
			} else {
				drawPath(openLink, tint, style = stroke)
			}
		}
	}
}

/** Circular dial icon beside the link pin for toggling a repeating parameter between linear and ring modes. */
@Composable
fun IconParameterRing(
	active: Boolean,
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	ring(9f, 9.5f, 5.2f, width = if (active) 1.75f else 1.4f)
	dot(9f, 4.3f, if (active) 2.2f else 1.7f)
	if (active) {
		line(9f, 9.5f, 9f, 6.2f, width = 1.4f)
		dot(9f, 9.5f, 1.1f)
	}
}

/** Plus: add. */
@Composable
fun IconAdd(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	line(9f, 2f, 9f, 16f, 1.6f)
	line(2f, 9f, 16f, 9f, 1.6f)
}

/** A camera: a saved snapshot of the current pose. */
@Composable
fun IconSnapshot(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	shape(path {
		m(1.8f, 6.6f); q(1.8f, 5.2f, 3.2f, 5.2f); l(5.4f, 5.2f); l(6.8f, 3f); l(11.2f, 3f); l(12.6f, 5.2f)
		l(14.8f, 5.2f); q(16.2f, 5.2f, 16.2f, 6.6f); l(16.2f, 13.6f); q(16.2f, 15f, 14.8f, 15f)
		l(3.2f, 15f); q(1.8f, 15f, 1.8f, 13.6f); z()
	})
	ring(9f, 10f, 2.9f)
}

/** A folder: a project, a part. */
@Composable
fun IconFolder(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { folder() }

/** A Photoshop PSD file: folded document with the "Ps" monogram. */
@Composable
fun IconPsd(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { psdFile() }

/** A Live2D Cubism CMO3 file: notched tapered badge with folded ribbon wings. */
@Composable
fun IconCmo3(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { cmo3File() }

/** A disclosure chevron, pointing down when [expanded] and right when not. */
@Composable
fun IconChevron(
	expanded: Boolean,
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	if (expanded) outline(path { m(4.2f, 6.6f); l(9f, 11.4f); l(13.8f, 6.6f) }, 1.6f)
	else outline(path { m(6.6f, 4.2f); l(11.4f, 9f); l(6.6f, 13.8f) }, 1.6f)
}

/** A check mark. */
@Composable
fun IconCheck(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = Color.White,
) = GridIcon(modifier, tint) { checkMark() }

/** A cross: close, remove. */
@Composable
fun IconClose(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { cross(reach = 7f, width = 1.5f) }

/** Circle with a lowercase “i” — toggle for optional help captions. */
@Composable
fun IconInfo(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	ring(9f, 9f, 7.6f)
	dot(9f, 5.4f, 1.2f)
	line(9f, 8.4f, 9f, 13f, 1.5f)
}

/** A deform path, its middle anchor in the highlight colour the canvas draws a selected point in. */
@Composable
fun IconDeformPath(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) {
	val highlight = LocalToolColors.current.highlight
	GridIcon(modifier, tint) { deformPath(anchor = tone(highlight)) }
}

/** The skeleton overlay: one bone, as the icon is too small to read a chain. */
@Composable
fun IconSkeleton(
	modifier: Modifier = Modifier.size(14.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = IconBone(modifier, tint)

/** A single bone, drawn like the canvas bones: the bone tree rows and the skeleton overlay. */
@Composable
fun IconBone(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
	kind: BoneKind = BoneKind.LIMB,
) {
	Canvas(modifier = modifier) {
		drawSingleBoneIcon(tint, kind)
	}
}

/** A push pin, tilted as if stuck in: filled while [pinned], outlined while free to pin. */
@Composable
fun IconPin(
	pinned: Boolean,
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	turned(40f) {
		val head = path { m(6.2f, 2.2f); l(11.8f, 2.2f); l(10.8f, 3.8f); l(10.8f, 7.6f); l(13.4f, 10.4f); l(4.6f, 10.4f); l(7.2f, 7.6f); l(7.2f, 3.8f); z() }
		if (pinned) fill(head) else outline(head)
		line(9f, 10.4f, 9f, 16.2f)
	}
}

/** Pipeline edit-stage cursor: a downward playhead pointer above a horizontal stage cutoff line. */
@Composable
fun IconStageCursor(
	active: Boolean,
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	val head = path {
		m(4.6f, 2.8f)
		l(13.4f, 2.8f)
		l(13.4f, 6.4f)
		l(9f, 11.0f)
		l(4.6f, 6.4f)
		z()
	}
	if (active) {
		fill(head)
		outline(head, ICON_FINE)
	} else {
		outline(head)
	}
	line(2.8f, 14.6f, 15.2f, 14.6f, width = if (active) 1.6f else ICON_LINE)
}

/** Manual sculpting / authored overrides indicator: a diagonal stylus nib. */
@Composable
fun IconManualEdits(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	shape(path {
		m(12.2f, 2.8f)
		l(15.2f, 5.8f)
		l(6.8f, 14.2f)
		l(3.0f, 15.0f)
		l(3.8f, 11.2f)
		z()
	})
	line(10.4f, 4.6f, 13.4f, 7.6f, width = ICON_FINE)
}

/** Compact directional dependency arrow: up for upstream provider, down for downstream consumer. */
@Composable
fun IconFlowDirection(
	upstream: Boolean,
	modifier: Modifier = Modifier.size(11.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	if (upstream) {
		line(9f, 14.4f, 9f, 4.0f)
		chevron(9f, 4.0f, 0f, -1f, 3.8f)
	} else {
		line(9f, 3.6f, 9f, 14.0f)
		chevron(9f, 14.0f, 0f, 1f, 3.8f)
	}
}

/** Pipeline terminal marker: hollow diamond for base model input, checked frame for final output. */
@Composable
fun IconPipelineTerminal(
	isEnd: Boolean,
	modifier: Modifier = Modifier.size(11.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	if (!isEnd) {
		shape(path { m(9f, 3.0f); l(15.0f, 9.0f); l(9f, 15.0f); l(3.0f, 9.0f); z() })
	} else {
		panel(2.8f, 2.8f, 12.4f, 12.4f, 2.4f)
		outline(path { m(5.8f, 9.2f); l(8.0f, 11.4f); l(12.2f, 6.8f) }, 1.5f)
	}
}

/** A bin: delete. */
@Composable
fun IconTrash(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) { trashCan() }

/** Rotation deformer: a pivot, its handle and the turn it gives, as the toolbar draws it. */
@Composable
fun IconRotationDeformer(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) { rotationDeformer() }

/** Six-dot grip used as a drag handle (e.g. parameter-panel reorder). */
@Composable
fun IconDragHandle(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textMuted,
) = GridIcon(modifier, tint) {
	for (x in floatArrayOf(6.4f, 11.6f)) for (y in floatArrayOf(4f, 9f, 14f)) dot(x, y, 1.4f)
}

/** Move / float an item to the armature root. */
@Composable
fun IconMoveToRoot(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	line(3f, 3f, 15f, 3f)
	line(9f, 6.4f, 9f, 15.6f)
	chevron(9f, 6.4f, 0f, -1f, 3.8f)
}

/** Expand a tree branch: the stem with its children out. */
@Composable
fun IconExpandBranch(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	outline(path { m(4f, 3.4f); l(4f, 14f); l(11.4f, 14f) })
	line(4f, 9f, 11.4f, 9f)
	dot(13.4f, 9f, 2f)
	dot(13.4f, 14f, 2f)
	dot(4f, 3.4f, 2f)
}

/** Collapse a tree branch: the stem with its children folded into one box. */
@Composable
fun IconCollapseBranch(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	line(4f, 3.4f, 4f, 9f)
	line(4f, 9f, 9.6f, 9f)
	dot(4f, 3.4f, 2f)
	panel(9.6f, 6.4f, 6f, 5.2f, 1f)
}

/** Expand all items in tree hierarchy (chevrons pointing outward). */
@Composable
fun IconExpandAll(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	outline(path { m(4f, 7.2f); l(9f, 2.6f); l(14f, 7.2f) }, 1.6f)
	outline(path { m(4f, 10.8f); l(9f, 15.4f); l(14f, 10.8f) }, 1.6f)
}

/** Collapse all items in tree hierarchy (chevrons pointing inward). */
@Composable
fun IconCollapseAll(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	outline(path { m(4f, 2.6f); l(9f, 7.2f); l(14f, 2.6f) }, 1.6f)
	outline(path { m(4f, 15.4f); l(9f, 10.8f); l(14f, 15.4f) }, 1.6f)
}

/** Draw order: a stack of layers. */
@Composable
fun IconDrawOrder(
	modifier: Modifier = Modifier.size(12.dp),
	tint: Color = LocalToolColors.current.textPrimary,
) = GridIcon(modifier, tint) {
	outline(path { m(2f, 12.2f); l(9f, 15.8f); l(16f, 12.2f) })
	outline(path { m(2f, 9f); l(9f, 12.6f); l(16f, 9f) })
	shape(path { m(9f, 2.2f); l(16f, 5.8f); l(9f, 9.4f); l(2f, 5.8f); z() })
}
