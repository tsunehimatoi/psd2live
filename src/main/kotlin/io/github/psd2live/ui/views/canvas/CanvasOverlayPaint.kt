/**
 * Canvas overlays for Paint mode: floating session bar, shared-asset usage counting, selection
 * marching ants, free-transform handles, shape previews, brush tip rings, and eyedropper readouts.
 */
package io.github.psd2live.ui.views

import io.github.psd2live.document.*


import io.github.psd2live.document.CanvasViewport

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.*
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.texture.AccentButton
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import io.github.psd2live.ui.views.texture.FloatingBar
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Immediate-Mode floating paint status bar (replaces the old blocking SessionTopBar):
 * - Always shows active target + persistent "Shared · N" badge with one-click "Make Unique" button when shared;
 * - Provides compact inline undo/redo/apply controls (`rebuildMesh = false` by default — never silently rebuilds);
 * - Shows an inline overflow notice + one-click "Expand / Rebuild Mesh" button whenever off-EDT overflow
 *   detection reports pixels painted outside the current ArtMesh silhouette.
 */
@Composable
internal fun BoxScope.PaintSessionBar(editor: CanvasEditor, modeBarWidth: Int, endBarWidth: Int, focus: () -> Unit) {
    val session = editor.paintSession
    if (editor.hierarchyMode != EditHierarchyMode.PAINT || session == null) return
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val strokes = session.strokeRecords.size
    val step = session.currentStrokeIndex
    val canUndo = step > 0 && session.canUndo()
    val canRedo = step < strokes - 1 && session.canRedo()
    val dirty = session.isDirty
    val canApply = dirty && !editor.busy && !editor.paintWorking
    val keymap = editor.state.keymap
    val density = LocalDensity.current
    val materialId = session.materialId
        ?: editor.state.layerAssetIds[session.layerId]?.raw
        ?: editor.state.scene.layers.firstOrNull { it.id.raw == session.layerId }?.assetId?.raw
        ?: editor.state.scene.meshes.firstOrNull { it.layerId == session.layerId || it.id == session.layerId }?.assetId?.raw
    val sharedCount = countSharedAssetUsages(editor.state, materialId)
    val overflow = editor.state.paintOverflow?.takeIf { !session.paintsMaterial && it.layerId == session.layerId }
    val showBar = sharedCount > 1 || dirty || canRedo || overflow != null
    if (!showBar) return

    val startInset = with(density) { (modeBarWidth + 8.dp.roundToPx()).toDp() }
    val endInset = with(density) { if (endBarWidth > 0) (endBarWidth + 8.dp.roundToPx()).toDp() else 8.dp }
    FloatingBar(
        Modifier
            .align(Alignment.TopCenter)
            .padding(top = 8.dp, start = startInset, end = endInset),
    ) {
        if (sharedCount > 1) {
            Text(
                text = tr("editor.paint.sharedBadge", sharedCount),
                style = typography.captionSmall,
                color = colors.warning,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (!session.paintsMaterial) {
                BarChip(
                    label = tr("editor.paint.makeUnique"),
                    selected = false,
                    onClick = { makePaintSessionLayerUnique(editor, session.layerId); focus() },
                    enabled = !editor.busy && !editor.paintWorking,
                    tooltip = tr("editor.paint.makeUniqueHint"),
                )
            }
            if (dirty || canRedo || overflow != null) BarDivider()
        }
        if (dirty || canRedo) {
            BarChip(
                label = tr("editor.undo"),
                selected = false,
                onClick = { editor.undoPaint(); focus() },
                enabled = canUndo,
                tooltip = tr("editor.paint.undoHint", keymap.labelFor(ShortcutAction.UNDO)),
            )
            BarChip(
                label = tr("editor.redo"),
                selected = false,
                onClick = { editor.redoPaint(); focus() },
                enabled = canRedo,
                tooltip = tr("editor.paint.redoHint", keymap.labelFor(ShortcutAction.REDO)),
            )
            BarChip(
                label = tr("texture.session.discard"),
                selected = false,
                onClick = { editor.discardPaintSession(); focus() },
                enabled = dirty,
                tooltip = tr("editor.paint.discardHint"),
            )
            AccentButton(
                label = tr("texture.session.apply"),
                onClick = { editor.commitPaintSession(rebuildMesh = false); focus() },
                enabled = canApply,
                tooltip = tr("editor.paint.applyKeepMeshHint"),
            )
        }
        if (overflow != null) {
            if (dirty || canRedo) BarDivider()
            Text(
                text = tr("editor.paint.overflowShort", overflow.bounds.overflowPixelCount),
                style = typography.captionSmall,
                color = colors.warning,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            AccentButton(
                label = tr("editor.paint.expandRebuildMesh"),
                onClick = { editor.viewModel.expandRebuildOverflowMesh(session.layerId); focus() },
                enabled = !editor.busy && !editor.paintWorking,
                tooltip = tr("editor.paint.expandRebuildMeshHint"),
            )
        }
    }
}

/**
 * Counts distinct active scene usages of [assetIdRaw] across layers, ArtMeshes (both layered and unlayered),
 * reference overlays, and HD-derived assets — mirroring `AssetReferenceGraph` without double-counting a 1:1
 * layer + its own ArtMesh.
 */
internal fun countSharedAssetUsages(state: PSD2LiveState, assetIdRaw: String?): Int {
    if (assetIdRaw.isNullOrBlank()) return 1
    val assetId = AssetId(assetIdRaw)
    val layers = LinkedHashSet<String>()
    for ((layerId, aid) in state.layerAssetIds) {
        if (aid == assetId) layers += layerId
    }
    for (rec in state.scene.layers) {
        if (rec.assetId == assetId) layers += rec.id.raw
    }

    val refs = LinkedHashSet<String>()
    for (ref in state.scene.references) {
        if (ref.assetId == assetId) refs += ref.id
    }

    val drawables = LinkedHashSet<String>()
    val layerByDrawable = LinkedHashMap<String, String?>()
    for (mesh in state.scene.meshes) {
        if (mesh.assetId == assetId) {
            drawables += mesh.id
            layerByDrawable[mesh.id] = mesh.layerId
        }
    }
    val rig = state.previewModel?.rig
    if (rig != null) {
        for (drawable in rig.puppet.drawables) {
            val did = drawable.id.raw
            if (did in layerByDrawable) continue
            val ownerLayer = rig.layerIdByDrawableId[did] ?: continue
            if (ownerLayer in layers) {
                drawables += did
                layerByDrawable[did] = ownerLayer
            }
        }
    }

    val hdDerived = LinkedHashSet<AssetId>()
    for (asset in state.assets.assets) {
        if (asset.id != assetId && asset.hdOriginalAssetId == assetId) {
            hdDerived += asset.id
        }
    }

    val pairedCountByLayer = HashMap<String, Int>()
    var unlayeredCount = 0
    for (did in drawables) {
        val ownerLayer = layerByDrawable[did]
        if (ownerLayer != null && ownerLayer in layers) {
            pairedCountByLayer[ownerLayer] = (pairedCountByLayer[ownerLayer] ?: 0) + 1
        } else {
            unlayeredCount++
        }
    }
    val layerInstances = layers.sumOf { lid -> maxOf(1, pairedCountByLayer[lid] ?: 0) }
    return (layerInstances + unlayeredCount + refs.size + hdDerived.size).coerceAtLeast(1)
}

/**
 * Decouples [layerId] into its own unique image asset, committing any active paint transform or dirty paint
 * strokes first so user strokes are never lost when `unlinkMaterials` runs.
 */
internal fun makePaintSessionLayerUnique(editor: CanvasEditor, layerId: String) {
    if (editor.paintTransform != null) {
        editor.applyPaintTransform { makePaintSessionLayerUnique(editor, layerId) }
        return
    }
    val session = editor.paintSession
    if (session != null && session.layerId == layerId) {
        if (session.isDirty) {
            editor.finishPaintSession {
                editor.viewModel.scope.launch {
                    editor.viewModel.state.first { !it.workspaceEditBusy }
                    editor.viewModel.makeAssetUnique(listOf(layerId))
                }
            }
        } else {
            editor.finishPaintSession {
                editor.viewModel.makeAssetUnique(listOf(layerId))
            }
        }
    } else {
        editor.viewModel.makeAssetUnique(listOf(layerId))
    }
}

/** Past this many edge segments the selection shows as its bounding box rather than its marching ants. */
internal const val MAX_ANT_SEGMENTS = 200_000

/** Each selection outline as one path in canvas units, traced while that outline is the session's. */
internal val selectionPathCache = java.util.WeakHashMap<FloatArray, Pair<io.github.psd2live.document.LayerTransform, androidx.compose.ui.graphics.Path>>()

/**
 * The paint selection and the drafts of the tools that make one: the marching ants around what is selected, the
 * box, ellipse or lasso being drawn, the gradient being dragged and the axes a mirrored stroke is painted across.
 */
/**
 * A free transform in hand: the lifted pixels where the box puts them, and the box with its handles. The pixels go
 * from the lifted area of the raster, through the layer's frame and the box, onto the screen in one matrix.
 */
internal fun DrawScope.drawPaintTransform(editor: CanvasEditor, hand: CanvasEditor.PaintTransformInHand, viewport: CanvasViewport,
                                         colors: ToolColors) {
    val session = editor.paintSession ?: return
    val scale = viewport.scale.toFloat()
    val region = hand.region
    val raster = io.github.psd2live.document.LayerTransform(1f / session.scaleX, 0f, 0f, 1f / session.scaleY,
        session.originX + region.x / session.scaleX, session.originY + region.y / session.scaleY)
    val view = io.github.psd2live.document.LayerTransform(scale, 0f, 0f, scale, viewport.offsetX.toFloat(), viewport.offsetY.toFloat())
    val m = view.after(hand.box.transform.after(session.frame.after(raster)))
    val matrix = androidx.compose.ui.graphics.Matrix().apply {
        this[0, 0] = m.a; this[0, 1] = m.b; this[1, 0] = m.c; this[1, 1] = m.d; this[3, 0] = m.e; this[3, 1] = m.f
    }
    withTransform({ transform(matrix) }) { drawImage(hand.preview) }
    fun screen(p: Offset) = Offset(viewport.x(p.x).toFloat(), (viewport.offsetY + p.y * viewport.scale).toFloat())
    val corners = hand.box.corners.map(::screen)
    val outline = Path().apply {
        moveTo(corners[0].x, corners[0].y); corners.drop(1).forEach { lineTo(it.x, it.y) }; close()
    }
    drawPath(outline, Color.Black.copy(alpha = 0.7f), style = Stroke(3f))
    drawPath(outline, colors.accent, style = Stroke(1.2f))
    for (handle in PaintTransformBox.handlePoints) {
        val at = screen(hand.box.point(handle.x, handle.y))
        val half = 4f
        drawRect(Color.White, at - Offset(half, half), Size(half * 2, half * 2))
        drawRect(colors.accent, at - Offset(half, half), Size(half * 2, half * 2), style = Stroke(1.2f))
    }
    // The point it turns about.
    val center = screen(hand.box.center)
    drawCircle(Color.Black.copy(alpha = 0.7f), 3.5f, center, style = Stroke(2.5f))
    drawCircle(colors.accent, 3.5f, center, style = Stroke(1f))
}

internal fun DrawScope.drawPaintSelectionOverlays(editor: CanvasEditor, viewport: CanvasViewport, colors: ToolColors) {
    val session = editor.paintSession
    val scale = viewport.scale.toFloat()
    fun screen(p: Offset) = Offset(viewport.x(p.x).toFloat(), (viewport.offsetY + p.y * viewport.scale).toFloat())
    val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
    val offset = PathEffect.dashPathEffect(floatArrayOf(4f, 4f), 4f)
    // Two dashes out of step, black and white, read on any artwork.
    fun ants(path: androidx.compose.ui.graphics.Path) {
        drawPath(path, Color.Black.copy(alpha = 0.8f), style = Stroke(1f, pathEffect = dash))
        drawPath(path, Color.White.copy(alpha = 0.9f), style = Stroke(1f, pathEffect = offset))
    }
    if (session != null) {
        val outline = session.selectionOutline
        val bounds = session.selectionBounds
        val frame = session.frame
        // Raster pixels to canvas units, through the layer's own transform: where the canvas shows a raster point.
        fun shownX(x: Float, y: Float) = frame.x(session.originX + x / session.scaleX, session.originY + y / session.scaleY)
        fun shownY(x: Float, y: Float) = frame.y(session.originX + x / session.scaleX, session.originY + y / session.scaleY)
        val path: androidx.compose.ui.graphics.Path? = when {
            // An edge too long to trace every frame - a wand over noise - and a selection too faint to have one show
            // as the box they fill instead.
            bounds != null && (outline.isEmpty() || outline.size / 4 > MAX_ANT_SEGMENTS) ->
                selectionPathCache[outline]?.takeIf { it.first == frame }?.second ?: androidx.compose.ui.graphics.Path().also { box ->
                    val l = bounds.x.toFloat(); val t = bounds.y.toFloat()
                    val r = (bounds.x + bounds.width).toFloat(); val btm = (bounds.y + bounds.height).toFloat()
                    box.moveTo(shownX(l, t), shownY(l, t)); box.lineTo(shownX(r, t), shownY(r, t))
                    box.lineTo(shownX(r, btm), shownY(r, btm)); box.lineTo(shownX(l, btm), shownY(l, btm)); box.close()
                    selectionPathCache[outline] = frame to box
                }
            outline.isNotEmpty() -> selectionPathCache[outline]?.takeIf { it.first == frame }?.second ?: androidx.compose.ui.graphics.Path().also { edge ->
                for (i in outline.indices step 4) {
                    edge.moveTo(shownX(outline[i], outline[i + 1]), shownY(outline[i], outline[i + 1]))
                    edge.lineTo(shownX(outline[i + 2], outline[i + 3]), shownY(outline[i + 2], outline[i + 3]))
                }
                selectionPathCache[outline] = frame to edge
            }
            else -> null
        }
        // The path stays in canvas units and the view is applied to the drawing, so nothing is copied per frame; the
        // line and its dashes are divided by the scale to stay one screen pixel.
        // A selection being transformed moves with its pixels; its old outline would only mislead.
        if (path != null && editor.paintTransform == null) withTransform({
            translate(viewport.offsetX.toFloat(), viewport.offsetY.toFloat())
            scale(scale, scale, Offset.Zero)
        }) {
            val unit = 1f / scale
            drawPath(path, Color.Black.copy(alpha = 0.8f), style = Stroke(unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f * unit, 4f * unit))))
            drawPath(path, Color.White.copy(alpha = 0.9f), style = Stroke(unit, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f * unit, 4f * unit), 4f * unit)))
        }
        // The mirror axes run through the middle of the canvas.
        val symmetry = editor.paintSymmetry
        if (editor.paintBrushActive && symmetry != io.github.psd2live.core.PaintSymmetry.OFF) {
            val guide = colors.accent.copy(alpha = 0.55f)
            val w = session.canvasWidth.toFloat(); val h = session.canvasHeight.toFloat()
            if (symmetry.vertical) drawLine(guide, screen(Offset(w / 2f, 0f)), screen(Offset(w / 2f, h)), 1f, pathEffect = dash)
            if (symmetry.horizontal) drawLine(guide, screen(Offset(0f, h / 2f)), screen(Offset(w, h / 2f)), 1f, pathEffect = dash)
        }
    }
    editor.paintTransform?.let { drawPaintTransform(editor, it, viewport, colors) }
    // The quick selection brush: its ring under the pointer, sized in the layer's frame as the paint tips are.
    editor.cursor?.takeIf { editor.paintQuickSelectActive }?.let { cur ->
        val r = (editor.paintQuickSelectSize / editor.paintPixelsPerUnit / 2f * editor.paintShownScale * viewport.scale.toFloat()).coerceAtLeast(1f)
        drawCircle(Color.Black.copy(alpha = 0.7f), r, cur, style = Stroke(3f))
        drawCircle(Color.White.copy(alpha = 0.9f), r, cur, style = Stroke(1.2f))
    }
    // The lasso or polygon being drawn; the polygon's last side follows the pointer until the next click.
    val draft = editor.paintSelectDraft
    if (draft.isNotEmpty()) {
        val path = androidx.compose.ui.graphics.Path().apply {
            val first = screen(draft.first())
            moveTo(first.x, first.y)
            draft.drop(1).forEach { val p = screen(it); lineTo(p.x, p.y) }
            if (editor.paintSelectShape == PaintSelectShape.POLYGON) editor.cursor?.let { lineTo(it.x, it.y) }
        }
        ants(path)
        if (editor.paintSelectShape == PaintSelectShape.POLYGON) drawCircle(colors.accent, 3f, screen(draft.first()))
    }
    val s = editor.paintStrokeStart
    val c = editor.paintStrokeCurrent
    if (editor.isPainting && s != null && c != null) when (editor.tool) {
        CanvasTool.PAINT_SELECT -> if (editor.paintSelectShape == PaintSelectShape.RECTANGLE || editor.paintSelectShape == PaintSelectShape.ELLIPSE) {
            val topLeft = Offset(minOf(s.x, c.x), minOf(s.y, c.y))
            val size = Size(kotlin.math.abs(c.x - s.x), kotlin.math.abs(c.y - s.y))
            val path = androidx.compose.ui.graphics.Path().apply {
                if (editor.paintSelectShape == PaintSelectShape.RECTANGLE) addRect(androidx.compose.ui.geometry.Rect(topLeft, size))
                else addOval(androidx.compose.ui.geometry.Rect(topLeft, size))
            }
            ants(path)
        }
        CanvasTool.PAINT_GRADIENT -> {
            drawLine(Color.Black.copy(alpha = 0.7f), s, c, 3f, cap = StrokeCap.Round)
            drawLine(Color.White.copy(alpha = 0.9f), s, c, 1.2f, cap = StrokeCap.Round)
            drawCircle(editor.paintColor, 4f, s)
            drawCircle(Color.Black.copy(alpha = 0.7f), 4f, s, style = Stroke(1f))
            drawCircle(Color.Black.copy(alpha = 0.7f), 4f, c, style = Stroke(1f))
        }
        else -> Unit
    }
}

/**
 * What Paint mode draws over the canvas: the shape being dragged out, the tip under the pointer (ring, core and, while
 * it is retuned, its falloff), the colour-pick ring and the value Alt + right drag is moving. The canvas and the
 * material window both draw it, so a tip looks and reads the same in either.
 */
internal fun DrawScope.drawPaintOverlays(editor: CanvasEditor, viewport: CanvasViewport, colors: ToolColors,
                                         textMeasurer: androidx.compose.ui.text.TextMeasurer) {
    if (editor.hierarchyMode == EditHierarchyMode.PAINT) {
        drawPaintSelectionOverlays(editor, viewport, colors)
        // Dashed overflow bounds rectangle when painted pixels extend outside the active ArtMesh silhouette.
        val overflow = editor.state.paintOverflow
        val activeLayer = editor.paintSession?.takeUnless { it.paintsMaterial }?.layerId
        if (overflow != null && activeLayer != null && overflow.layerId == activeLayer) {
            val b = overflow.bounds
            val left = viewport.x(b.canvasLeft).toFloat()
            val top = (viewport.offsetY + b.canvasTop * viewport.scale).toFloat()
            val right = viewport.x(b.canvasRight).toFloat()
            val bottom = (viewport.offsetY + b.canvasBottom * viewport.scale).toFloat()
            val w = (right - left).coerceAtLeast(2f)
            val h = (bottom - top).coerceAtLeast(2f)
            drawRect(colors.warning.copy(alpha = 0.08f), Offset(left, top), Size(w, h))
            drawRect(
                color = colors.warning,
                topLeft = Offset(left, top),
                size = Size(w, h),
                style = Stroke(width = 1.5f, pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6f, 4f))),
            )
        }
    }
    // 3c. Paint mode: live stroke & shape preview while dragging
    if (editor.hierarchyMode == EditHierarchyMode.PAINT && editor.isPainting) {
        val col = editor.paintColor.copy(alpha = editor.paintOpacity)
        // The width the shape lands with, in the layer's frame, as the canvas shows it.
        val strokeWidth = ((editor.paintSize / editor.paintPixelsPerUnit).coerceIn(1f, 512f) * editor.paintShownScale * viewport.scale.toFloat()).coerceAtLeast(1f)

        // The tips draw nothing of their own: the pixels are already on the layer, with exactly the
        // hardness and opacity that were asked for, and anything laid over them would misreport
        // both. Only a shape - which lands when its second corner does - is previewed here.
        if (editor.tool == CanvasTool.PAINT_SHAPE && editor.paintStrokeStart != null && editor.paintStrokeCurrent != null) {
            val s = editor.paintStrokeStart!!
            val c = editor.paintStrokeCurrent!!
            val fill = editor.paintShapeFilled && editor.paintShape.canFill
            val frame = editor.paintSession?.frame ?: io.github.psd2live.document.LayerTransform.IDENTITY
            if (editor.paintShape != PaintShape.LINE && !frame.isIdentity && !frame.isAxisAligned) {
                // A turned layer takes the shape in its own frame, so the box turns with the layer: drawn there,
                // through the layer's transform and the viewport.
                val scale = viewport.scale.toFloat()
                val inverse = frame.inverse()
                fun inFrame(p: Offset): Offset {
                    val x = viewport.canvasX(p.x); val y = viewport.canvasY(p.y)
                    return Offset(inverse.x(x, y), inverse.y(x, y))
                }
                val p0 = inFrame(s); val p1 = inFrame(c)
                val matrix = androidx.compose.ui.graphics.Matrix().apply {
                    this[0, 0] = frame.a * scale; this[0, 1] = frame.b * scale
                    this[1, 0] = frame.c * scale; this[1, 1] = frame.d * scale
                    this[3, 0] = viewport.offsetX.toFloat() + frame.e * scale; this[3, 1] = viewport.offsetY.toFloat() + frame.f * scale
                }
                val unit = scale * kotlin.math.sqrt(kotlin.math.abs(frame.a * frame.d - frame.b * frame.c))
                val topLeft = Offset(minOf(p0.x, p1.x), minOf(p0.y, p1.y))
                val size = Size(maxOf(1f / unit, kotlin.math.abs(p1.x - p0.x)), maxOf(1f / unit, kotlin.math.abs(p1.y - p0.y)))
                val style = if (fill) androidx.compose.ui.graphics.drawscope.Fill else Stroke(strokeWidth / unit)
                withTransform({ transform(matrix) }) {
                    if (editor.paintShape == PaintShape.RECTANGLE) drawRect(col, topLeft, size, style = style)
                    else drawOval(col, topLeft, size, style = style)
                }
            } else when (editor.paintShape) {
                PaintShape.LINE -> {
                    drawLine(col, s, c, strokeWidth = strokeWidth, cap = StrokeCap.Round)
                }
                PaintShape.RECTANGLE -> {
                    val l = minOf(s.x, c.x)
                    val t = minOf(s.y, c.y)
                    val w = maxOf(1f, kotlin.math.abs(c.x - s.x))
                    val h = maxOf(1f, kotlin.math.abs(c.y - s.y))
                    if (fill) drawRect(col, Offset(l, t), Size(w, h))
                    else drawRect(col, Offset(l, t), Size(w, h), style = Stroke(strokeWidth))
                }
                PaintShape.ELLIPSE -> {
                    val l = minOf(s.x, c.x)
                    val t = minOf(s.y, c.y)
                    val w = maxOf(1f, kotlin.math.abs(c.x - s.x))
                    val h = maxOf(1f, kotlin.math.abs(c.y - s.y))
                    if (fill) drawOval(col, Offset(l, t), Size(w, h))
                    else drawOval(col, Offset(l, t), Size(w, h), style = Stroke(strokeWidth))
                }
            }
        }
    }

    // 3d. Paint mode: the tip under the cursor, Photoshop style - the outer ring is the brush, the
    // inner one the part of it that stays solid, and while the tip is being retuned the falloff
    // between them is painted out in the stroke's own colour and opacity.
    // While the pointer is the eyedropper, the pipette is the cursor, and the tip ring would only
    // argue with it about what a click will do.
    editor.cursor?.takeIf { editor.paintBrushActive && !editor.eyedropperArmed }?.let { cur ->
        // The tip is the one description of the mark: the ring is its radius, the inner circle its
        // core, and the falloff between them is the profile the stroke is rasterized with - so what
        // the cursor promises is what the pixels do. The eraser draws no colour of its own, so its
        // falloff is shown in the neutral ring colour instead.
        val tip = editor.paintTip()
        // The tip is sized in the layer's frame; the canvas shows that frame through the layer's transform.
        val scale = viewport.scale.toFloat() * editor.paintShownScale
        val r = (tip.radius * scale).coerceAtLeast(1f)
        val tint = if (editor.tool == CanvasTool.PAINT_ERASER) colors.textPrimary else editor.paintColor
        if (editor.adjustingBrush) {
            val samples = 24
            val stops = Array(samples + 1) { i ->
                val t = i / samples.toFloat()
                t to tint.copy(alpha = tip.alphaAt(t * tip.radius) * editor.paintOpacity * 0.55f)
            }
            drawCircle(
                brush = Brush.radialGradient(colorStops = stops, center = cur, radius = r),
                radius = r,
                center = cur,
            )
        }
        drawCircle(color = Color.Black.copy(alpha = 0.7f), radius = r, center = cur, style = Stroke(3f))
        drawCircle(color = tint.copy(alpha = 0.85f), radius = r, center = cur, style = Stroke(1.2f))
        val core = tip.core * scale
        if (tip.hardness < 1f && core > 1.5f) {
            drawCircle(color = colors.accent.copy(alpha = 0.6f), radius = core, center = cur, style = Stroke(1f))
        }
    }

    // 3d-bis. Picking a colour: the sampling ring, Photoshop's - the top half is what is under the
    // pointer, the bottom half the colour in hand, so a pick can be judged before it is taken. The
    // ring follows the pointer for the whole gesture, which is what makes an eyedropper usable at
    // all on art whose every pixel is a slightly different shade.
    editor.pickCursor()?.let { cur ->
        val sampled = editor.sampleColorAt(cur, viewport)
        // A ring, not a disc: the middle stays empty so the pixel being read is the one thing the
        // cursor never covers, and the two colours ride around it - what is under the pointer on the
        // top half, what is in hand on the bottom. Sized in dp, because the ring reads a pixel and is
        // sized for the eye rather than for the zoom (or for the display's density).
        val inner = 17.dp.toPx()
        val band = 5.dp.toPx()
        val middle = inner + band / 2f
        val box = Rect(cur - Offset(middle, middle), Size(middle * 2f, middle * 2f))
        fun halfRing(color: Color, startAngle: Float) = drawArc(
            color = color,
            startAngle = startAngle,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = box.topLeft,
            size = box.size,
            style = Stroke(band),
        )
        // The dark band underneath is the ring's own edging: half of what it reports can be the same
        // colour as the artwork it is lying on.
        drawCircle(color = Color.Black.copy(alpha = 0.8f), radius = middle, center = cur, style = Stroke(band + 2.5.dp.toPx()))
        if (sampled != null) halfRing(sampled, 180f)
        halfRing(editor.paintColor, 0f)

        val label = sampled?.let { it.toHex() } ?: tr("editor.paint.nothingToPick")
        val layout = textMeasurer.measure(
            text = label,
            style = TextStyle(color = colors.textPrimary, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
        )
        val origin = Offset(cur.x + middle + 6.dp.toPx(), cur.y - 12.dp.toPx())
        val extent = Size(layout.size.width + 12f, layout.size.height + 6f)
        drawRect(colors.panelElevated.copy(alpha = 0.94f), origin, extent)
        drawRect(colors.divider, origin, extent, style = Stroke(1f))
        drawText(layout, topLeft = Offset(origin.x + 6f, origin.y + 3f))
    }

    // 3e. The number the Alt + right-drag gesture is moving, next to the tip it is moving
    if (editor.adjustingBrush && editor.paintBrushActive && editor.cursor != null) {
        val cur = editor.cursor!!
        val readout = when (editor.brushAxis) {
            BrushAdjustAxis.RADIUS -> tr("editor.radius") to "${editor.paintSize.roundToInt()} px"
            BrushAdjustAxis.HARDNESS -> tr("editor.hardness") to "${(editor.paintHardness * 100f).roundToInt()} %"
            BrushAdjustAxis.OPACITY -> tr("editor.opacity") to "${(editor.paintOpacity * 100f).roundToInt()} %"
            else -> null
        }
        if (readout != null) {
            val layout = textMeasurer.measure(
                text = "${readout.first}  ${readout.second}",
                style = TextStyle(color = colors.textPrimary, fontSize = 11.sp),
            )
            val origin = Offset(cur.x + 16f, cur.y - 12f)
            val extent = Size(layout.size.width + 12f, layout.size.height + 6f)
            drawRect(colors.panelElevated.copy(alpha = 0.94f), origin, extent)
            drawRect(colors.divider, origin, extent, style = Stroke(1f))
            drawText(layout, topLeft = Offset(origin.x + 6f, origin.y + 3f))
        }
    }
}
