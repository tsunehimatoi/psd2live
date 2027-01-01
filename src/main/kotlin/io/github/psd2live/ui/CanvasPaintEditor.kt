package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.psd2live.core.*
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.*
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.transform
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.edit.MeshShapes
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.eval.*
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import kotlin.math.*
import io.github.psd2live.ui.CanvasEditor.PaintTransformInHand

/**
 * Converts every paint size to the layer just taken up so the tip keeps the size it had on screen: a layer with
 * ten pixels to each canvas unit takes ten times the pixels, so a brush picked on the canvas does not arrive as a
 * speck. The sizes stay in the layer's pixels and the readouts say so.
 */
internal fun CanvasEditor.keepPaintSizesOnScreen() {
    val density = paintPixelsPerShownUnit
    if (abs(density - paintSizeDensity) <= 1e-3f * paintSizeDensity) return
    val k = density / paintSizeDensity
    val limit = brushSizeLimit
    paintBrushSize = (paintBrushSize * k).coerceIn(1f, limit)
    paintPencilSize = (paintPencilSize * k).coerceIn(1f, limit)
    paintEraserSize = (paintEraserSize * k).coerceIn(1f, limit)
    paintShapeSize = (paintShapeSize * k).coerceIn(1f, limit)
    paintBlurSize = (paintBlurSize * k).coerceIn(1f, limit)
    paintQuickSelectSize = (paintQuickSelectSize * k).coerceIn(1f, limit)
    paintSizeDensity = density
}

/**
 * The tip the active paint tool draws with: the tool's own size, the shared hardness - and, for the
 * pencil, a hard edge with no blending, which is what makes it a pencil.
 *
 * The tip is the one description of the mark, so the overlay previews it from the same profile the
 * stroke is rasterized with.
 */
internal fun CanvasEditor.paintTipImpl() : LayerPaintEngine.Tip = LayerPaintEngine.Tip(
    radius = paintSize / paintPixelsPerUnit / 2f,
    hardness = if (tool == CanvasTool.PAINT_PENCIL) 1f else paintHardness,
    antialias = tool != CanvasTool.PAINT_PENCIL,
    minRadius = 0.5f / paintPixelsPerUnit,
)

/**
 * Queues [block] - one session edit - behind the ones already running in the background; a failure lands in
 * [error] as any canvas failure does. Nothing queued runs once the session has ended.
 */
internal fun CanvasEditor.paintInBackground(block: () -> Unit) {
    val work = paintSessionWork
    val previous = paintJob
    paintPending++
    paintJob = kotlinx.coroutines.CoroutineScope(work + kotlinx.coroutines.Dispatchers.Default).launch {
        val failure = try {
            previous?.join()
            ensureActive()
            block(); null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            null
        } catch (failure: Exception) {
            failure
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.Main) {
            // A session ended meanwhile has already let go of its count and its errors.
            if (work === paintSessionWork) {
                paintPending--
                failure?.let { error = it.message?.takeIf(String::isNotBlank) ?: "Failed requirement." }
            }
        }
    }
}

/**
 * Ends the paint session through [end] once its background edits are done: right away when none runs, else
 * after the one running has landed - off the UI thread, which would otherwise wait on the session's lock - with
 * the ones still queued dropped. The editor lets go of the session at once either way.
 */
internal fun CanvasEditor.retirePaintSession(end: (PaintSession) -> Unit) {
    val session = paintSession ?: return
    retirePaintSession(session, end)
}

internal fun CanvasEditor.retirePaintSession(session: PaintSession, end: (PaintSession) -> Unit) {
    val work = paintSessionWork
    paintSessionWork = kotlinx.coroutines.SupervisorJob(paintWork.coroutineContext[kotlinx.coroutines.Job])
    paintJob = null
    paintPending = 0
    work.cancel()
    if (work.children.all { it.isCompleted }) { end(session); return }
    paintWork.launch {
        work.join()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { end(session) }
    }
}

/** Takes [shape] in hand. The tool follows, so a shape's chord is enough to start drawing with it. */
internal fun CanvasEditor.selectPaintShapeImpl(shape: PaintShape) {
    paintShape = shape
    activateTool(CanvasTool.PAINT_SHAPE)
}

/** Steps through the shapes, the way `Alt+B` steps through the deform brush's three. */
internal fun CanvasEditor.cyclePaintShapeImpl() {
    val shapes = PaintShape.entries
    selectPaintShape(shapes[(paintShape.ordinal + 1) % shapes.size])
}

/** Puts the background colour in hand and the foreground into the background's place. */
internal fun CanvasEditor.swapPaintColorsImpl() {
    val previous = paintColor
    paintColor = paintSecondaryColor
    paintSecondaryColor = previous
}

/** Black in hand and white behind it, as Photoshop's default colours. */
internal fun CanvasEditor.resetPaintColorsImpl() {
    paintColor = androidx.compose.ui.graphics.Color.Black
    paintSecondaryColor = androidx.compose.ui.graphics.Color.White
}

internal fun CanvasEditor.targetLayerIdImpl(t: CanvasTarget?) : String? {
    if (t == null) return state.selectedLayerId
    val preview = state.previewModel ?: return state.selectedLayerId
    return preview.rig.layerIdByDrawableId[t.id] ?: state.selectedLayerId ?: t.id
}

internal fun CanvasEditor.paintTargetImpl(pos: Offset?, viewport: CanvasViewport?) : CanvasTarget? {
    val t = target(deformerId = null)
    if (t != null && t.kind == "mesh") return t
    if (pos != null && viewport != null) {
        val hit = pickLayer(pos, viewport)
        if (hit != null) {
            selectLayer(hit)
            return target(layerId = hit, deformerId = null)
        }
    }
    val layerId = state.selectedLayerId ?: return null
    return target(layerId = layerId, deformerId = null)
}

internal fun CanvasEditor.startPaintSessionImpl(layerId: String?, forceReload: Boolean) : PaintSession? {
    val t = paintTarget()
    val targetLid = layerId ?: targetLayerId(t) ?: state.selectedLayerId ?: return null
    val currentSession = paintSession
    if (!forceReload && currentSession != null && currentSession.layerId == targetLid) {
        return currentSession
    }
    if (currentSession != null) {
        if (!forceReload && currentSession.layerId != targetLid && currentSession.isDirty) {
            finishPaintSession {
                if (hierarchyMode == EditHierarchyMode.PAINT) {
                    startPaintSession(targetLid, forceReload = true)
                }
            }
            return null
        }
        closePaintSession()
    }
    // The session paints in the layer's own frame; the canvas shows it where the layer was moved, scaled or turned to.
    val frame = state.previewModel?.analysis?.source?.layers?.singleOrNull { it.id.raw == targetLid }?.transform
        ?: io.github.psd2live.document.LayerTransform.IDENTITY
    val newSession = viewModel.beginPaintSession(targetLid)?.also { it.frame = frame } ?: return null
    paintSession = newSession
    keepPaintSizesOnScreen()
    return newSession
}

internal fun CanvasEditor.undoPaintImpl(layerId: String) {
    // Undo during a free transform takes the transform back, as Photoshop's does.
    if (paintTransform != null) { cancelPaintTransform(); return }
    if (paintWorking) return
    val session = paintSession ?: return
    session.undo()
}

internal fun CanvasEditor.redoPaintImpl(layerId: String) {
    if (paintWorking || paintTransformInFlight) return
    val session = paintSession ?: return
    session.redo()
}

internal fun CanvasEditor.jumpToPaintStrokeImpl(index: Int) {
    if (paintWorking || paintTransformInFlight) return
    val session = paintSession ?: return
    session.jumpToStroke(index)
}

/**
 * Lets go of the paint session without discarding a commit under way. Called from a commit's thread too, it runs
 * on the UI thread, where the session and its background edits are kept - and only if that session is still in hand.
 */
internal fun CanvasEditor.resetPaintSessionImpl() {
    if (!java.awt.EventQueue.isDispatchThread()) {
        val session = paintSession
        java.awt.EventQueue.invokeLater { if (paintSession === session) resetPaintSession() }
        return
    }
    retirePaintSession { it.dismiss() }
    paintSession = null
    dropPaintTransformState()
    isPainting = false
    paintStrokeStart = null
    paintStrokeCurrent = null
    paintLastEnd = null
    paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf()
}

/** Drops the session's strokes and paints on: a fresh session on the same target - a layer, or a material. */
internal fun CanvasEditor.discardPaintSessionImpl() {
    val layerId = paintSession?.layerId ?: return
    closePaintSession()
    paintSession = startPaintSession(layerId, forceReload = true)
}

/** Drops the session's strokes and closes it, for explicit Discard or when already clean. */
internal fun CanvasEditor.closePaintSessionImpl() {
    if (paintSession == null) return
    retirePaintSession { it.discard() }
    paintSession = null
    dropPaintTransformState()
    isPainting = false
    paintStrokeStart = null
    paintStrokeCurrent = null
    paintLastEnd = null
    paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf()
}

/**
 * Auto-applies any uncommitted paint strokes into undo history before closing the session
 * (matching MaterialEditorWindow), or cleanly closes when no strokes were drawn.
 * Never silently rebuilds mesh topology (`rebuildMesh = false`); overflow is checked off-EDT.
 */
internal fun CanvasEditor.finishPaintSessionImpl(onCommitted: (() -> Unit)? = null) {
    if (paintTransform != null) cancelPaintTransform(now = true)
    val session = paintSession ?: run { onCommitted?.invoke(); return }
    if (!session.isDirty) {
        closePaintSession()
        onCommitted?.invoke()
        return
    }
    val rebuild = false
    val layerId = session.layerId
    val isMaterial = session.paintsMaterial
    val summary = tr("editor.paint.commitSummary", session.layerName)
    paintSession = null
    dropPaintTransformState()
    isPainting = false
    paintStrokeStart = null
    paintStrokeCurrent = null
    paintLastEnd = null
    paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf()
    retirePaintSession(session) { retired ->
        retired.beginCommit()
        viewModel.paint.savePaintSession(
            session = retired,
            rebuildMesh = rebuild,
            preserveSourceRaster = false,
            summary = summary,
            onCommitted = {
                if (!isMaterial) viewModel.detectPaintOverflowAsync(layerId)
                onCommitted?.invoke()
            },
            onFailed = {
                if (paintSession == null) paintSession = retired
            },
        )
    }
}

internal fun CanvasEditor.clearCurrentLayerPaintImpl() {
    if (paintTransformInFlight) return
    val session = paintSession ?: ensurePaintSession() ?: return
    val name = tr("editor.paint.strokeClear")
    paintInBackground { session.clear(name) }
}

/** Samples the dominant opaque color from the active paint session's working image. */
internal fun CanvasEditor.samplePaintDominantColorImpl() : Int? {
    if (paintWorking || isPainting || paintTransformInFlight) return null
    val session = paintSession ?: return null
    return io.github.psd2live.core.MeshSolidFillStroke.sampleDominantColor(session.workingImage)
}

/** Applies smooth Bezier solid fill & edge stroke to the current paint layer (or selection) as one undoable paint stroke. */
internal fun CanvasEditor.applyContourFillStrokeImpl(options: io.github.psd2live.core.MeshFillStrokeOptions, expectedSession: PaintSession?) {
    if (!editable || paintTransformInFlight || isPainting || paintWorking) return
    if (expectedSession != null && paintSession !== expectedSession) return
    val session = paintSession ?: ensurePaintSession() ?: return
    val lockAlpha = paintLockAlpha
    val name = tr("paint.fillStroke.strokeName")
    paintInBackground { session.contourFillStroke(options, name, lockAlpha) }
}

/** Opens the Paint-mode dialog for smooth Bezier solid fill & edge stroke. */
internal fun CanvasEditor.openContourFillStrokeDialogImpl() {
    viewModel.requestPaintFillStroke(this)
}

internal fun CanvasEditor.commitPaintSessionImpl(rebuildMesh: Boolean) {
    // A transform in hand lands first; the commit follows once it has.
    if (paintTransform != null) { applyPaintTransform { commitPaintSession(rebuildMesh) }; return }
    if (paintWorking) return
    val session = paintSession ?: return
    if (!session.isDirty) return
    val willRebuild = rebuildMesh && canRebuildPaintMesh
    session.beginCommit()
    viewModel.savePaintSession(session, willRebuild, false, tr("editor.paint.commitSummary", session.layerName)) {
        paintSession = startPaintSession(session.layerId, forceReload = true)
        isPainting = false
        paintStrokeStart = null
        paintStrokeCurrent = null
        if (!willRebuild && !session.paintsMaterial) {
            viewModel.detectPaintOverflowAsync(session.layerId)
        }
    }
}

internal fun CanvasEditor.screenToCanvasPixel(pos: Offset, viewport: CanvasViewport) : Pair<Int, Int>? {
    val session = paintSession ?: return null
    val (fx, fy) = session.toFrame(viewport.canvasX(pos.x).toFloat(), viewport.canvasY(pos.y).toFloat())
    val cx = kotlin.math.floor(fx).toInt()
    val cy = kotlin.math.floor(fy).toInt()
    if (cx !in 0 until session.canvasWidth || cy !in 0 until session.canvasHeight) return null
    return cx to cy
}

/**
 * The colour of the layer's pixel under [pos], or null when the pointer is off the layer's raster or
 * over nothing painted there.
 *
 * The eyedropper picks with this, and so does the cursor's sampling ring - one answer to "what is
 * under the pointer", so the ring cannot report a colour the pick would not take.
 */
internal fun CanvasEditor.sampleColorAtImpl(pos: Offset, viewport: CanvasViewport) : androidx.compose.ui.graphics.Color? {
    val session = paintSession ?: return null
    val pixel = screenToCanvasPixel(pos, viewport) ?: return null
    val argb = session.sample(pixel.first, pixel.second)
    if (((argb ushr 24) and 0xFF) == 0) return null
    return androidx.compose.ui.graphics.Color(
        red = ((argb ushr 16) and 0xFF) / 255f,
        green = ((argb ushr 8) and 0xFF) / 255f,
        blue = (argb and 0xFF) / 255f,
        alpha = ((argb ushr 24) and 0xFF) / 255f,
    )
}

/**
 * Where the sampling ring belongs, or null when no pick is under way. The ring is the pick in
 * progress, as in Photoshop: it appears with the button and follows the pointer until the button
 * comes up, while an armed eyedropper is shown by the pointer itself.
 */
internal fun CanvasEditor.pickCursorImpl() : Offset? = cursor?.takeIf {
    hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_TOOLS && isSampling
}

/** Takes the colour under [pos]: the foreground, or the secondary colour when [secondary]. */
internal fun CanvasEditor.pickColorAt(pos: Offset, viewport: CanvasViewport, secondary: Boolean = false) {
    val sampled = sampleColorAt(pos, viewport) ?: return
    if (secondary) paintSecondaryColor = sampled else paintColor = sampled
}

/**
 * Where the pointer is on the layer's raster, in the float the tip is stamped at: a stroke belongs
 * between two pixels, not on one of them, and rounding here would make a slow drag step.
 */
internal fun CanvasEditor.screenToCanvasPoint(pos: Offset, viewport: CanvasViewport) : Pair<Float, Float>? {
    val session = paintSession ?: return null
    return session.toFrame(viewport.canvasX(pos.x).toFloat(), viewport.canvasY(pos.y).toFloat())
}

/**
 * Applies the segment the pointer just covered, the way every paint program does: the layer holds
 * the result while the gesture is still running, so hardness and opacity are visible as they are
 * being dragged rather than one release later, and the canvas shows the mark itself instead of an
 * overlay standing in for it.
 *
 * The stroke's coverage says what the stroke looks like; the layer is then rebuilt over the pixels
 * this segment has just claimed, out of the pixels the stroke started from. Two things follow: the
 * mark reaches nowhere the tip did not, and the work is proportional to the segment rather than to
 * the stroke drawn so far.
 */
internal fun CanvasEditor.applyLiveSegment(from: Offset, to: Offset, erase: Boolean) {
    val vp = viewport ?: return
    paintCanvasSegment(canvasPoint(from, vp), canvasPoint(to, vp), erase)
}

/** [pos] on the canvas as shown, in canvas units: before the painted layer's own transform. */
internal fun CanvasEditor.canvasPoint(pos: Offset, viewport: CanvasViewport) = Offset(viewport.canvasX(pos.x), viewport.canvasY(pos.y))

/** A canvas point on screen. */
internal fun CanvasEditor.screenPoint(p: Offset, viewport: CanvasViewport) =
    Offset(viewport.x(p.x).toFloat(), (viewport.offsetY + p.y * viewport.scale).toFloat())

/**
 * One segment of the live stroke between two canvas points, and its mirror images when [paintSymmetry] is on:
 * the images share the stroke's coverage, so where they overlap they land once, like a stroke crossing itself.
 * The axes run through the middle of the canvas, where a character's face usually is.
 */
internal fun CanvasEditor.paintCanvasSegment(from: Offset, to: Offset, erase: Boolean) {
    val session = paintSession ?: return
    val tip = paintTip()
    val ax = session.canvasWidth / 2f
    val ay = session.canvasHeight / 2f
    val starts = paintSymmetry.images(from.x, from.y, ax, ay)
    val ends = paintSymmetry.images(to.x, to.y, ax, ay)
    // Lock transparency turns the eraser into the background colour, as in Photoshop.
    val color = if (erase && paintLockAlpha) paintSecondaryColor else paintColor
    val erasing = erase && !paintLockAlpha
    for (i in starts.indices) {
        val (x0, y0) = session.toFrame(starts[i].first, starts[i].second)
        val (x1, y1) = session.toFrame(ends[i].first, ends[i].second)
        // Nothing new under the segment - a stroke doubling back over itself - is nothing to redraw.
        if (tool == CanvasTool.PAINT_BLUR) session.blurSegment(x0, y0, x1, y1, tip, paintBlurStrength)
        else session.segment(x0, y0, x1, y1, tip, color, paintOpacity, erasing, paintLockAlpha)
    }
    paintLastEnd = to
    refreshPaintPreview()
}

/** The operation a selection gesture takes: Photoshop's Shift adds, Alt subtracts, both intersect. */
internal fun CanvasEditor.paintSelectOpFor(shift: Boolean, alt: Boolean) = when {
    shift && alt -> io.github.psd2live.core.PaintSelectionOp.INTERSECT
    shift -> io.github.psd2live.core.PaintSelectionOp.ADD
    alt -> io.github.psd2live.core.PaintSelectionOp.SUBTRACT
    else -> paintSelectOp
}

/** Changes the paint session's selection; [mode] and the fields [build] adds are one selection request. */
internal fun CanvasEditor.paintSelect(mode: String, op: io.github.psd2live.core.PaintSelectionOp? = null, build: JsonObjectBuilder.() -> Unit = {}) {
    if (paintTransformInFlight) return
    val session = paintSession ?: ensurePaintSession() ?: return
    if (isPainting && tool != CanvasTool.PAINT_SELECT) return
    val request = buildJsonObject {
        put("mode", mode)
        op?.let { put("op", it.name.lowercase()) }
        build()
    }
    // The wand, a feather or a combination walks the whole raster.
    paintInBackground { session.select(request) }
}

/** [points] as a lasso request's points, thinned to what a lasso takes. */
internal fun CanvasEditor.lassoPoints(session: PaintSession, points: List<Offset>) : JsonArray =
    JsonArray(io.github.psd2live.core.thinOutline(points.map { it.x to it.y }, LASSO_MAX_POINTS, 0.5f)
        .map { (x, y) -> framePoint(session, Offset(x, y)) })

/** A canvas point in the painted layer's frame, as a JSON point of a session request. */
internal fun CanvasEditor.framePoint(session: PaintSession, p: Offset) : JsonArray =
    session.toFrame(p.x, p.y).let { (x, y) -> JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y))) }

/** Grows the selection's edge outwards by [paintSelectGrow], or draws it in by that with [contract]. */
internal fun CanvasEditor.growPaintSelectionImpl(contract: Boolean) {
    if (paintHasSelection) paintSelect(if (contract) "contract" else "expand") {
        put("radius", (paintSelectGrow / paintPixelsPerUnit).coerceIn(0.5f, 256f))
    }
}

/** Fills the selection, or the whole layer without one, with the foreground colour - the background one for [secondary]. */
internal fun CanvasEditor.fillPaintSelectionImpl(secondary: Boolean) {
    if (paintTransformInFlight) return
    val session = paintSession ?: ensurePaintSession() ?: return
    if (isPainting) return
    val color = if (secondary) paintSecondaryColor else paintColor
    val opacity = paintOpacity; val lockAlpha = paintLockAlpha; val name = tr("editor.paint.strokeFillSelection")
    paintInBackground { session.fill(color, opacity, name, lockAlpha) }
}

/** Clears what the selection holds, the way Delete does in Photoshop; without a selection there is nothing to clear. */
internal fun CanvasEditor.deletePaintSelectionImpl() {
    if (paintTransformInFlight) return
    val session = paintSession ?: return
    if (isPainting || !session.hasSelection) return
    val name = tr("editor.paint.strokeDeleteSelection")
    paintInBackground { session.clear(name) }
}

/** Delete in Paint: the last point of a polygon being clicked out, else what the selection holds. */
internal fun CanvasEditor.deleteInPaintImpl() {
    val draft = paintSelectDraft
    if (draft.isNotEmpty()) paintSelectDraft = draft.dropLast(1) else deletePaintSelection()
}

/** Lock transparency on or off, the "/" key of Photoshop. */
internal fun CanvasEditor.togglePaintLockAlpha() { paintLockAlpha = !paintLockAlpha }

/** Runs the paint-only keys the canvas and the material window share; false for any other action. */
internal fun CanvasEditor.paintShortcutImpl(action: ShortcutAction) : Boolean {
    when (action) {
        ShortcutAction.TOOL_PAINT_SELECT -> activateTool(CanvasTool.PAINT_SELECT)
        ShortcutAction.TOOL_PAINT_GRADIENT -> activateTool(CanvasTool.PAINT_GRADIENT)
        ShortcutAction.TOOL_PAINT_BLUR -> activateTool(CanvasTool.PAINT_BLUR)
        ShortcutAction.TOOL_PAINT_TRANSFORM -> activateTool(CanvasTool.PAINT_TRANSFORM)
        ShortcutAction.PAINT_DESELECT -> deselectPaint()
        ShortcutAction.PAINT_FILL_SELECTION -> fillPaintSelection()
        ShortcutAction.PAINT_RESET_COLORS -> resetPaintColors()
        ShortcutAction.PAINT_LOCK_ALPHA -> togglePaintLockAlpha()
        else -> return false
    }
    return true
}

/** A press of the selection tool: the wand selects at once, the polygon takes a point, the rest start a drag. */
internal fun CanvasEditor.pressPaintSelect(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean) {
    val session = paintSession ?: return
    val here = canvasPoint(pos, viewport)
    when (paintSelectShape) {
        PaintSelectShape.WAND -> {
            paintSelect("wand", paintSelectOpFor(shift, alt)) {
                put("point", framePoint(session, here)); put("tolerance", paintTolerance); put("contiguous", paintContiguous)
            }
            isPainting = false
            dragging = false
        }
        PaintSelectShape.POLYGON -> {
            val draft = paintSelectDraft
            val first = draft.firstOrNull()
            if (draft.isEmpty()) paintSelectOpInHand = paintSelectOpFor(shift, alt)
            // A click back on the first point closes the outline.
            if (first != null && draft.size >= 3 && (screenPoint(first, viewport) - pos).getDistance() <= POLYGON_CLOSE_PX) finishPaintPolygon()
            else paintSelectDraft = draft + here
            isPainting = false
            dragging = false
        }
        PaintSelectShape.LASSO -> {
            paintSelectOpInHand = paintSelectOpFor(shift, alt)
            paintSelectDraft = listOf(here)
        }
        PaintSelectShape.RECTANGLE, PaintSelectShape.ELLIPSE -> paintSelectOpInHand = paintSelectOpFor(shift, alt)
        PaintSelectShape.QUICK -> {
            // Every stroke adds to what the last one picked, as Photoshop's quick selection switches to Add after
            // its first: a new selection starts from Ctrl+D. Alt takes away, Shift + Alt intersects the stroke.
            paintSelectOpInHand = paintSelectOpFor(shift, alt).let {
                if (it == io.github.psd2live.core.PaintSelectionOp.REPLACE) io.github.psd2live.core.PaintSelectionOp.ADD else it
            }
            paintQuickStroke = mutableListOf(here)
            paintQuickLanded = 0
            landPaintQuickSelect(viewport, final = false)
        }
    }
}

/**
 * Sends the part of the quick selection stroke not yet selected, so the selection grows under the brush as it moves:
 * once it has moved [QUICK_SELECT_STEP_PX] on screen and no earlier piece is still being worked out, or all of it
 * when the stroke ends ([final]). An intersection only makes sense for the stroke as a whole, so it waits for the end.
 */
internal fun CanvasEditor.landPaintQuickSelect(viewport: CanvasViewport, final: Boolean) {
    val session = paintSession ?: return
    val stroke = paintQuickStroke
    val from = (paintQuickLanded - 1).coerceAtLeast(0)
    if (stroke.isEmpty() || (paintQuickLanded > 0 && from >= stroke.size - 1)) return
    val op = paintSelectOpInHand
    val intersect = op == io.github.psd2live.core.PaintSelectionOp.INTERSECT
    if (!final) {
        if (intersect || paintWorking) return
        if (paintQuickLanded > 0 && (screenPoint(stroke.last(), viewport) - screenPoint(stroke[from], viewport)).getDistance() < QUICK_SELECT_STEP_PX) return
    }
    val piece = if (intersect) stroke.toList() else stroke.subList(from, stroke.size).toList()
    paintQuickLanded = stroke.size
    val radius = (paintQuickSelectSize / paintPixelsPerUnit / 2f).coerceIn(0.5f, 512f)
    paintSelect("quick", op) {
        put("points", lassoPoints(session, piece)); put("radius", radius); put("tolerance", paintTolerance)
    }
}

/** The lasso follows the drag, a point every couple of screen pixels. */
internal fun CanvasEditor.movePaintSelect(pos: Offset, viewport: CanvasViewport) {
    if (paintSelectShape == PaintSelectShape.QUICK && paintQuickStroke.isNotEmpty()) {
        if ((screenPoint(paintQuickStroke.last(), viewport) - pos).getDistance() >= 2f) paintQuickStroke.add(canvasPoint(pos, viewport))
        landPaintQuickSelect(viewport, final = false)
        return
    }
    if (paintSelectShape != PaintSelectShape.LASSO) return
    val draft = paintSelectDraft
    val last = draft.lastOrNull()
    if (last == null || (screenPoint(last, viewport) - pos).getDistance() >= 2f) paintSelectDraft = draft + canvasPoint(pos, viewport)
}

/** Closes the polygon being clicked out into a selection; fewer than three points select nothing. */
internal fun CanvasEditor.finishPaintPolygonImpl() : Boolean {
    val draft = paintSelectDraft
    if (draft.isEmpty()) return false
    paintSelectDraft = emptyList()
    val session = paintSession ?: return true
    if (draft.size >= 3) paintSelect("lasso", paintSelectOpInHand) { put("points", lassoPoints(session, draft)) }
    return true
}

/** Ends a selection drag: the box, the ellipse or the lasso becomes the selection; a bare click drops it. */
internal fun CanvasEditor.releasePaintSelect(viewport: CanvasViewport) {
    val session = paintSession ?: return
    val s = paintStrokeStart
    val c = paintStrokeCurrent
    val replacing = paintSelectOpInHand == io.github.psd2live.core.PaintSelectionOp.REPLACE
    when (paintSelectShape) {
        PaintSelectShape.RECTANGLE, PaintSelectShape.ELLIPSE -> if (s != null && c != null) {
            // A click without a drag deselects, as in Photoshop - unless it was meant to add or take away.
            val a = canvasPoint(s, viewport)
            val b = canvasPoint(c, viewport)
            val rectangle = paintSelectShape == PaintSelectShape.RECTANGLE
            if ((c - s).getDistance() < 2f) { if (replacing) deselectPaint() }
            // On a turned or slanted layer the box drawn on the canvas is not a box of the layer's own frame: its
            // outline goes over as a polygon - four corners, or the ellipse traced at 64 points.
            else if (!session.frame.isAxisAligned) {
                val outline = if (rectangle) listOf(a, Offset(b.x, a.y), b, Offset(a.x, b.y)) else {
                    val cx = (a.x + b.x) / 2f; val cy = (a.y + b.y) / 2f
                    val rx = kotlin.math.abs(b.x - a.x) / 2f; val ry = kotlin.math.abs(b.y - a.y) / 2f
                    (0 until 64).map { i -> val t = i * 2.0 * PI / 64; Offset(cx + rx * cos(t).toFloat(), cy + ry * sin(t).toFloat()) }
                }
                paintSelect("lasso", paintSelectOpInHand) { put("points", lassoPoints(session, outline)) }
            }
            else paintSelect(if (rectangle) "rectangle" else "ellipse", paintSelectOpInHand) {
                put("from", framePoint(session, a)); put("to", framePoint(session, b))
            }
        }
        PaintSelectShape.LASSO -> {
            val draft = paintSelectDraft
            paintSelectDraft = emptyList()
            if (draft.size >= 3) paintSelect("lasso", paintSelectOpInHand) { put("points", lassoPoints(session, draft)) }
            else if (replacing) deselectPaint()
        }
        PaintSelectShape.QUICK -> {
            landPaintQuickSelect(viewport, final = true)
            paintQuickStroke = mutableListOf()
            paintQuickLanded = 0
        }
        else -> Unit
    }
}

/**
 * Lifts the selection's pixels - the layer's, without one - into a free transform box. Nothing happens on a layer
 * with nothing on it, which the bar says.
 */
internal fun CanvasEditor.beginPaintTransform() {
    if (paintTransformInFlight || isPainting) return
    val session = paintSession ?: ensurePaintSession() ?: return
    val serial = paintTransformSerial
    paintTransformLifting = true
    paintInBackground {
        var lift: PaintLift? = null
        var answered = false
        try { lift = session.lift(); answered = true } finally {
            val taken = lift
            val preview = taken?.let { lifted ->
                BufferedImage(lifted.region.width, lifted.region.height, BufferedImage.TYPE_INT_ARGB).also {
                    it.setRGB(0, 0, lifted.region.width, lifted.region.height, lifted.pixels, 0, lifted.region.width)
                }.toImageBitmapFast()
            }
            java.awt.EventQueue.invokeLater {
                paintTransformLifting = false
                when {
                    // A failed lift has said why already; one with nothing to take says so here.
                    taken == null || preview == null -> if (answered && serial == paintTransformSerial) error = tr("editor.paintTransform.nothing")
                    serial != paintTransformSerial || paintSession !== session -> paintInBackground { session.abandonStroke() }
                    else -> paintTransform = PaintTransformInHand(paintTransformBox(session, taken.region), taken.region, preview)
                }
            }
        }
    }
}

/** The box over raster [region] of [session], as the canvas shows it through the layer's transform. */
internal fun CanvasEditor.paintTransformBox(session: PaintSession, region: java.awt.Rectangle) : PaintTransformBox {
    fun shown(x: Int, y: Int): Offset {
        val fx = session.originX + x / session.scaleX; val fy = session.originY + y / session.scaleY
        return Offset(session.frame.x(fx, fy), session.frame.y(fx, fy))
    }
    val origin = shown(region.x, region.y)
    return PaintTransformBox(origin, shown(region.x + region.width, region.y) - origin, shown(region.x, region.y + region.height) - origin)
}

/**
 * Lays the transformed pixels down as one stroke - Enter, or picking another tool - and runs [then] once they are.
 * A box never moved puts the pixels back as they were and records nothing.
 */
internal fun CanvasEditor.applyPaintTransformImpl(then: () -> Unit = {}) {
    val hand = paintTransform ?: return
    val session = paintSession ?: return
    paintTransform = null
    paintTransformHandle = null
    isPainting = false
    val shown = hand.box.transform
    // The box moved the pixels as the canvas shows them; the session takes the same move in the layer's own frame.
    val frame = session.frame
    val matrix = frame.inverse().after(shown.after(frame))
    val name = tr("editor.paint.strokeTransform"); val smooth = paintTransformSmooth
    paintInBackground {
        if (shown.isIdentity) session.abandonStroke() else session.transform(matrix, smooth, name)
        java.awt.EventQueue.invokeLater(then)
    }
}

/**
 * Puts the lifted pixels back where they were: Esc, or undo while transforming. [now] does it before returning
 * rather than after the edits queued, for a window closing on the session.
 */
internal fun CanvasEditor.cancelPaintTransformImpl(now: Boolean) {
    if (!paintTransformInFlight) return
    val session = paintSession
    paintTransformSerial++
    val hand = paintTransform
    paintTransform = null
    paintTransformHandle = null
    if (hand == null || session == null) return
    if (now) session.abandonStroke() else paintInBackground { session.abandonStroke() }
}

/** Forgets a transform whose session has gone: the session's end already put its pixels back. */
internal fun CanvasEditor.dropPaintTransformState() {
    paintTransformSerial++
    paintTransform = null
    paintTransformHandle = null
}

/** A press of the transform tool: a handle, the inside or the outside of the box; without a box, one is lifted. */
internal fun CanvasEditor.pressPaintTransform(pos: Offset, viewport: CanvasViewport) {
    val hand = paintTransform
    if (hand == null) {
        isPainting = false; dragging = false
        beginPaintTransform()
        return
    }
    val here = canvasPoint(pos, viewport)
    paintTransformHandle = hand.box.hit(here, PAINT_TRANSFORM_HANDLE_PX / viewport.scale.toFloat())
    paintTransformStart = hand.box.transform
    paintTransformFrom = here
}

/** Drags the box: Shift frees a corner's proportions and steps a turn by 15°, Alt scales about the middle. */
internal fun CanvasEditor.movePaintTransform(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean) {
    val hand = paintTransform ?: return
    val handle = paintTransformHandle ?: return
    hand.box.transform = hand.box.dragged(handle, paintTransformStart, paintTransformFrom, canvasPoint(pos, viewport),
        free = shift, fromCenter = alt, snap = shift)
}

/** Lands the gradient dragged from [paintStrokeStart] to [paintStrokeCurrent]. */
internal fun CanvasEditor.releasePaintGradient(viewport: CanvasViewport) {
    val session = paintSession ?: return
    val s = paintStrokeStart ?: return
    val c = paintStrokeCurrent ?: return
    if ((c - s).getDistance() < 2f) return
    val from = canvasPoint(s, viewport)
    val to = canvasPoint(c, viewport)
    val (x0, y0) = session.toFrame(from.x, from.y)
    val (x1, y1) = session.toFrame(to.x, to.y)
    val start = paintColor
    val end = if (paintGradientEnd == PaintGradientEnd.TRANSPARENT) paintColor.copy(alpha = 0f) else paintSecondaryColor
    val radial = paintGradientRadial; val opacity = paintOpacity; val lockAlpha = paintLockAlpha
    val name = tr("editor.paint.strokeGradient")
    paintInBackground { session.gradient(x0, y0, x1, y1, start, end, radial, opacity, name, lockAlpha) }
}

/** Repaints the preview at most every ~40 ms: a gesture fires far more moves than frames. */
internal fun CanvasEditor.refreshPaintPreview() {
    val now = System.nanoTime()
    if (lastPaintBitmapAt != 0L && now - lastPaintBitmapAt < 40_000_000L) return
    lastPaintBitmapAt = now
    paintSession?.refreshPreview()
}
