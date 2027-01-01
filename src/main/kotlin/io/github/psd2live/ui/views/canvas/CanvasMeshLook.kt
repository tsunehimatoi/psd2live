/**
 * Shared visual tokens and draw helpers for editable mesh wires, vertex handles, reach rings, and structure previews.
 */
package io.github.psd2live.ui.views

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/*
 * The canvas's one look for geometry being edited: mesh vertices, warp control points, the wires between them.
 * Every mode and tool draws its editable points and edges through these, so a vertex looks and answers the same
 * wherever it is, and each colour keeps one meaning:
 *
 * - structure: the light neutral [MeshLook.Structure] - or, while several meshes are held at once, each mesh's own
 *   colour, so they never read as one;
 * - selected: the accent, larger, cased in white over a dark rim, so it holds on art of the accent's own hue;
 * - hovered: a white ring round the point (a white fill when it is not selected), the thing a click would take;
 * - reach: a fine ring in the tool's colour round the point, larger and firmer the more the brush would move it -
 *   the brush's hover preview, and its falloff while a stroke is in hand;
 * - data (weights, glue sides) washes the artwork under the wires, it does not recolour the structure.
 *
 * What a point is shows in its shape, not its colour: a mesh vertex is round, a warp control point square, a
 * glued point a diamond. Points appear only where they can be picked; the passive mesh channel draws wires alone.
 */
internal object MeshLook {
	/** The structure's tone when one mesh (or one lattice) is edited. */
	val Structure = Color(0xFFE6EBF2)

	/** The dark edge under every wire and point, so they read over light and dark art alike. */
	val Halo = Color(0xFF0C0D10).copy(alpha = 0.55f)

	const val WIRE = 1f
	const val WIRE_SELECTED = 2.2f
	const val WIRE_ALPHA = 0.62f
	const val HALO_EXTRA = 1.6f

	const val POINT = 2.4f
	const val POINT_SELECTED = 3.6f
	const val POINT_HOVERED = 3.2f
	const val HOVER_RING = 7.4f
	const val HALO_RIM = 1.3f
	/** The white casing of a selected point, between its dark rim and its accent core. */
	const val CASING = 1.4f

	/** The reach ring's radius just inside the brush's edge and at a full dab. */
	const val REACH_MIN = 3f
	const val REACH_MAX = 8f

	/** The tone brushes that move points ring their reach in. */
	val Reach = Color(0xFFFF5A4E)

	/** Semantic role tones for mesh inspection (boundary contour, multi-layer edge bands, structure backbone, muted fill). */
	val BoundaryEdge = Color(0xFF2B6CFF)
	val EdgeBandEdge = Color(0xFF5A9BFF)
	val StructureEdge = Color(0xFF39D353)
	val StructureVertex = Color(0xFF56F070)
	val FillEdge = Color(0xFF8CA6C8)
	val BoundaryVertex = Color(0xFFFFCF33)
	val FillVertex = Color(0xFFB8C7DC)
}

internal enum class HandleShape { ROUND, SQUARE }

/** Wires as point pairs ([PointMode.Lines]): the halo, then the line. [width] is the line's own. */
internal fun DrawScope.drawMeshWires(segments: List<Offset>, tone: Color, width: Float = MeshLook.WIRE, alpha: Float = MeshLook.WIRE_ALPHA) {
	if (segments.isEmpty()) return
	drawPoints(segments, PointMode.Lines, MeshLook.Halo, width + MeshLook.HALO_EXTRA)
	drawPoints(segments, PointMode.Lines, tone.copy(alpha = tone.alpha * alpha), width)
}

/** The selected wires: the accent cased in white over the halo, so they hold on art of the accent's hue. */
internal fun DrawScope.drawSelectedWires(segments: List<Offset>, accent: Color) {
	if (segments.isEmpty()) return
	drawPoints(segments, PointMode.Lines, MeshLook.Halo, MeshLook.WIRE_SELECTED + 2.6f)
	drawPoints(segments, PointMode.Lines, Color.White, MeshLook.WIRE_SELECTED + 1.2f)
	drawPoints(segments, PointMode.Lines, accent, MeshLook.WIRE_SELECTED)
}

/**
 * Cubism-aligned dashed wires for unclosed/dangling edges and live pending connections:
 * drawn as one Path with a dark halo underneath so dashes read cleanly over any artwork.
 */
internal fun DrawScope.drawMeshDashedWires(
	segments: List<Offset>,
	tone: Color,
	width: Float = 1.4f,
	dashOn: Float = 6f,
	dashOff: Float = 4f,
	alpha: Float = 0.92f,
) {
	if (segments.size < 2) return
	val path = Path()
	var i = 0
	while (i + 1 < segments.size) {
		path.moveTo(segments[i].x, segments[i].y)
		path.lineTo(segments[i + 1].x, segments[i + 1].y)
		i += 2
	}
	val dash = PathEffect.dashPathEffect(floatArrayOf(dashOn, dashOff), 0f)
	drawPath(path, MeshLook.Halo.copy(alpha = 0.65f), style = Stroke(width + MeshLook.HALO_EXTRA, pathEffect = dash))
	drawPath(path, tone.copy(alpha = tone.alpha * alpha), style = Stroke(width, pathEffect = dash))
}

/** One editable point in the state it is in. [tone] is the structure's; [accent] the selection's. */
internal fun DrawScope.drawMeshHandle(
	center: Offset,
	tone: Color,
	accent: Color,
	selected: Boolean = false,
	hovered: Boolean = false,
	shape: HandleShape = HandleShape.ROUND,
) {
	val r = when {
		selected -> MeshLook.POINT_SELECTED
		hovered -> MeshLook.POINT_HOVERED
		else -> MeshLook.POINT
	}
	if (hovered) {
		drawCircle(MeshLook.Halo, MeshLook.HOVER_RING, center, style = Stroke(3.4f))
		drawCircle(Color.White, MeshLook.HOVER_RING, center, style = Stroke(1.6f))
	}
	val fill = when {
		selected -> accent
		hovered -> Color.White
		else -> tone
	}
	val haloR = r + MeshLook.HALO_RIM + if (selected) MeshLook.CASING else 0f
	val haloColor = MeshLook.Halo.copy(alpha = 0.8f)
	when (shape) {
		HandleShape.ROUND -> {
			drawCircle(haloColor, haloR, center)
			if (selected) drawCircle(Color.White, r + MeshLook.CASING, center)
			drawCircle(fill, r, center)
		}
		HandleShape.SQUARE -> {
			drawRect(haloColor, Offset(center.x - haloR, center.y - haloR), Size(haloR * 2f, haloR * 2f))
			if (selected) {
				val casingR = r + MeshLook.CASING
				drawRect(Color.White, Offset(center.x - casingR, center.y - casingR), Size(casingR * 2f, casingR * 2f))
			}
			drawRect(fill, Offset(center.x - r, center.y - r), Size(r * 2f, r * 2f))
		}
	}
}

/**
 * Batched round mesh vertex handles using `PointMode.Points` + `StrokeCap.Round`: pixel-identical to per-vertex
 * `drawCircle` calls while reducing thousands of Skia ops per frame to 2–3 GPU point-batch draws.
 */
internal fun DrawScope.drawMeshHandlesRoundBatch(
	unselected: List<Offset>,
	selected: List<Offset>,
	tone: Color,
	accent: Color,
	elementStyle: Boolean,
) {
	if (unselected.isNotEmpty()) {
		if (elementStyle) {
			val r = MeshLook.POINT + 0.6f
			val ringPath = Path()
			for (i in unselected.indices) {
				val p = unselected[i]
				ringPath.addOval(androidx.compose.ui.geometry.Rect(p.x - r, p.y - r, p.x + r, p.y + r))
			}
			drawPath(ringPath, MeshLook.Halo.copy(alpha = 0.72f), style = Stroke(3.0f))
			drawPath(ringPath, tone, style = Stroke(1.4f))
		} else {
			val r = MeshLook.POINT
			drawPoints(unselected, PointMode.Points, MeshLook.Halo.copy(alpha = 0.8f), (r + MeshLook.HALO_RIM) * 2f, StrokeCap.Round)
			drawPoints(unselected, PointMode.Points, tone, r * 2f, StrokeCap.Round)
		}
	}
	if (selected.isNotEmpty()) {
		val r = MeshLook.POINT_SELECTED
		val outerR = r + MeshLook.CASING + MeshLook.HALO_RIM
		val casingR = r + MeshLook.CASING
		val haloAlpha = if (elementStyle) 0.85f else 0.8f
		drawPoints(selected, PointMode.Points, MeshLook.Halo.copy(alpha = haloAlpha), outerR * 2f, StrokeCap.Round)
		drawPoints(selected, PointMode.Points, Color.White, casingR * 2f, StrokeCap.Round)
		drawPoints(selected, PointMode.Points, accent, r * 2f, StrokeCap.Round)
	}
}

/** How far a brush would move the point at [center], [reach] 0..1: a ring in [tint] that grows and firms with it. */
internal fun DrawScope.drawReachRing(center: Offset, reach: Float, tint: Color) {
	if (reach <= 0.001f) return
	// Size carries the reach, so a falloff reads as rings swelling towards the centre; the line stays fine.
	val r = MeshLook.REACH_MIN + reach * (MeshLook.REACH_MAX - MeshLook.REACH_MIN)
	drawCircle(Color.Black.copy(alpha = 0.45f * reach), r, center, style = Stroke(2.4f))
	drawCircle(tint.copy(alpha = 0.35f + 0.65f * reach), r, center, style = Stroke(1.2f))
}

/** A filled triangle of the face selection, in the accent. */
internal fun DrawScope.drawSelectedFace(a: Offset, b: Offset, c: Offset, accent: Color) {
	drawPath(Path().apply { moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); close() }, accent.copy(alpha = 0.24f))
}

/** Tones of the lines a structure remesh follows, over any art: creases warm, shading cool, patterns neutral. */
internal object StructureLook {
	val Fold = Color(0xFFFF8A3D)
	val Shade = Color(0xFF5CC8FF)
	val Pattern = Color(0xFFD7B8FF)
	const val LINE = 2f
	/** A line the mesh does not follow (too short, or crowded out by a stronger one). */
	const val UNFOLLOWED_ALPHA = 0.4f
	const val WIRE_ALPHA = 0.32f
}

/**
 * What a structure remesh would build, from [io.github.psd2live.ui.state.StructureMeshController.Preview]: the new
 * mesh faintly, and over it each line found in its kind's tone, a banded crease drawn wider.
 */
internal fun DrawScope.drawStructurePreview(preview: io.github.psd2live.ui.state.StructureMeshController.Preview,
                                           screen: (Float, Float) -> Offset) {
	val wires = ArrayList<Offset>(preview.wires.size / 2)
	for (i in 0 until preview.wires.size / 2) wires += screen(preview.wires[i * 2], preview.wires[i * 2 + 1])
	drawMeshWires(wires, MeshLook.Structure, alpha = StructureLook.WIRE_ALPHA)
	for (line in preview.lines) {
		val tone = when (line.kind) {
			io.github.psd2live.document.interior.StructureKind.FOLD -> StructureLook.Fold
			io.github.psd2live.document.interior.StructureKind.SHADE -> StructureLook.Shade
			io.github.psd2live.document.interior.StructureKind.PATTERN -> StructureLook.Pattern
		}
		val points = (0 until line.points.size / 2).map { screen(line.points[it * 2], line.points[it * 2 + 1]) }
		if (points.size < 2) continue
		val width = if (line.banded) StructureLook.LINE * 1.6f else StructureLook.LINE
		val alpha = if (line.followed) 1f else StructureLook.UNFOLLOWED_ALPHA
		drawPoints(points, PointMode.Polygon, MeshLook.Halo.copy(alpha = MeshLook.Halo.alpha * alpha), width + MeshLook.HALO_EXTRA, StrokeCap.Round)
		drawPoints(points, PointMode.Polygon, tone.copy(alpha = alpha), width, StrokeCap.Round)
	}
}
