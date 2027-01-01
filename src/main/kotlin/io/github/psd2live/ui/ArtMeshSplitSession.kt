/**
 * Compose-observable editing session for the pen-style ArtMesh split tool with local undo/redo and live previews.
 */
package io.github.psd2live.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import io.github.psd2live.core.ArtMeshSplitAnalysis
import io.github.psd2live.core.ArtMeshSplitEngine
import io.github.psd2live.core.SplitBezierAnchor
import io.github.psd2live.core.DetectedSplitRegion
import io.github.psd2live.core.SourcePartitionGeometry
import io.github.psd2live.core.SplitCutCurve
import io.github.psd2live.core.SplitMeshRebuildMode
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.transform
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Compose-observable session for the PS-pen-style ArtMesh Split tool.
 *
 * Manages multiple [SplitCutCurve]s, per-curve left/right feathering & overlap,
 * local undo/redo, live color-coded region overlay, and solo-piece feathered RGBA + mesh preview.
 */
class ArtMeshSplitSession(
    val drawableId: String,
    val layerId: String,
    val layerName: String,
    val sourceLayer: SourceLayer,
    val originalMesh: DrawableMesh,
    val canvasCoords: FloatArray,
    private val scope: CoroutineScope,
) {
    private data class Snapshot(val curves: List<SplitCutCurve>, val selectedCurveId: String?)

    private val history = ArrayList<Snapshot>().apply { add(Snapshot(emptyList(), null)) }
    private var historyIndex = 0
    private var nextCurveSeq = 1
    private var previewJob: Job? = null

    var curves by mutableStateOf<List<SplitCutCurve>>(emptyList())
        private set
    var selectedCurveId by mutableStateOf<String?>(null)
    /** True while actively appending anchors to [selectedCurveId] with the pen tool. */
    var drawingCurve by mutableStateOf(false)

    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set
    val isDirty: Boolean get() = curves.isNotEmpty()

    /** Quick color-coded region preview (similar to selection tinting). */
    var showRegionColors by mutableStateOf(true)
    /** When non-null, isolates and previews that single split ArtMesh with its true feather & overlap. */
    var soloRegionIndex by mutableStateOf<Int?>(null)
        private set
    /** When true, also overlays the resulting local-rebuilt mesh wireframe during preview. */
    var showPreviewMesh by mutableStateOf(false)
    /** Convenience toggle to link left & right feather/overlap sliders on the selected curve. */
    var linkLeftRight by mutableStateOf(false)

    /** Custom names per region index; defaults to `<layerName>_<index+1>`. */
    val customNames = mutableStateMapOf<Int, String>()

    // Preview outputs computed off the UI thread.
    var analysis by mutableStateOf<ArtMeshSplitAnalysis?>(null)
        private set
    var regions by mutableStateOf<List<DetectedSplitRegion>>(emptyList())
        private set
    var regionColorOverlay by mutableStateOf<ImageBitmap?>(null)
        private set
    var soloPieceImage by mutableStateOf<ImageBitmap?>(null)
        private set
    internal var previewMeshPlan by mutableStateOf<SourcePartitionGeometry.Plan?>(null)
        private set

    val layerTransform: LayerTransform = sourceLayer.transform
    val selectedCurve: SplitCutCurve? get() = curves.firstOrNull { it.id == selectedCurveId }

    fun pieceName(index: Int): String =
        customNames[index]?.takeIf { it.isNotBlank() }
            ?: regions.getOrNull(index)?.defaultName
            ?: "${layerName}_${index + 1}"

    fun setPieceName(index: Int, name: String) {
        customNames[index] = name
    }

    fun selectSoloRegion(index: Int?) {
        val next = index?.takeIf { it in regions.indices }
        if (soloRegionIndex == next) return
        soloRegionIndex = next
        refreshSoloAndMeshPreview()
    }

    fun togglePreviewMesh(enabled: Boolean) {
        if (showPreviewMesh == enabled) return
        showPreviewMesh = enabled
        refreshSoloAndMeshPreview()
    }

    private fun push(nextCurves: List<SplitCutCurve>, nextSelected: String? = selectedCurveId) {
        val snap = Snapshot(nextCurves, nextSelected)
        if (snap == history[historyIndex]) return
        while (history.lastIndex > historyIndex) history.removeAt(history.lastIndex)
        history.add(snap)
        if (history.size > 128) history.removeAt(0) else historyIndex++
        applySnapshot(snap)
    }

    /** Updates curves without pushing an undo step (e.g. during live handle drag); call [commitTransient] on release. */
    fun updateTransient(nextCurves: List<SplitCutCurve>, nextSelected: String? = selectedCurveId) {
        curves = nextCurves
        selectedCurveId = nextSelected
        schedulePreview()
    }

    fun commitTransient() {
        val snap = Snapshot(curves, selectedCurveId)
        if (snap == history[historyIndex]) return
        while (history.lastIndex > historyIndex) history.removeAt(history.lastIndex)
        history.add(snap)
        if (history.size > 128) history.removeAt(0) else historyIndex++
        canUndo = historyIndex > 0
        canRedo = historyIndex < history.lastIndex
    }

    private fun applySnapshot(snap: Snapshot) {
        curves = snap.curves
        selectedCurveId = snap.selectedCurveId
        canUndo = historyIndex > 0
        canRedo = historyIndex < history.lastIndex
        schedulePreview()
    }

    fun undo(): Boolean {
        if (!canUndo) return false
        historyIndex--
        drawingCurve = false
        applySnapshot(history[historyIndex])
        return true
    }

    fun redo(): Boolean {
        if (!canRedo) return false
        historyIndex++
        drawingCurve = false
        applySnapshot(history[historyIndex])
        return true
    }

    fun startNewCurve(firstAnchor: SplitBezierAnchor): String {
        val id = "cut_${nextCurveSeq++}"
        val curve = SplitCutCurve(id = id, anchors = listOf(firstAnchor))
        drawingCurve = true
        push(curves + curve, id)
        return id
    }

    fun appendAnchor(curveId: String, anchor: SplitBezierAnchor) {
        val next = curves.map { if (it.id == curveId) it.copy(anchors = it.anchors + anchor) else it }
        push(next, curveId)
    }

    fun closeCurve(curveId: String) {
        val next = curves.map { if (it.id == curveId && it.anchors.size >= 3) it.copy(closed = true) else it }
        drawingCurve = false
        push(next, curveId)
    }

    fun finishCurrentCurve() {
        drawingCurve = false
        // Drop degenerate 1-point curves on finish.
        val cleaned = curves.filter { it.anchors.size >= 2 }
        if (cleaned.size != curves.size) {
            push(cleaned, cleaned.lastOrNull()?.id)
        }
    }

    fun insertAnchorOnSegment(curveId: String, segmentIndex: Int, t: Float) {
        val next = curves.map { if (it.id == curveId) it.insertAnchorAt(segmentIndex, t) else it }
        push(next, curveId)
    }

    fun deleteAnchor(curveId: String, anchorIndex: Int) {
        val next = curves.mapNotNull { c ->
            if (c.id != curveId) c
            else if (anchorIndex !in c.anchors.indices) c
            else {
                val kept = c.anchors.filterIndexed { i, _ -> i != anchorIndex }
                if (kept.size < 2) null else c.copy(anchors = kept, closed = c.closed && kept.size >= 3)
            }
        }
        val sel = selectedCurveId?.takeIf { id -> next.any { it.id == id } } ?: next.lastOrNull()?.id
        if (sel == null) drawingCurve = false
        push(next, sel)
    }

    fun deleteSelectedCurve() {
        val id = selectedCurveId ?: return
        val next = curves.filterNot { it.id == id }
        drawingCurve = false
        push(next, next.lastOrNull()?.id)
    }

    fun reverseSelectedCurve() {
        val id = selectedCurveId ?: return
        val next = curves.map { if (it.id == id) it.reversed(swapParams = false) else it }
        push(next, id)
    }

    fun clearAllCurves() {
        if (curves.isEmpty()) return
        drawingCurve = false
        soloRegionIndex = null
        push(emptyList(), null)
    }

    fun setSelectedCurveParams(
        leftFeather: Float? = null,
        rightFeather: Float? = null,
        leftOverlap: Float? = null,
        rightOverlap: Float? = null,
        transient: Boolean = false,
    ) {
        val id = selectedCurveId ?: return
        val next = curves.map { c ->
            if (c.id != id) c else {
                val lf = (leftFeather ?: c.leftFeatherPx).coerceIn(0f, 128f)
                val rf = (rightFeather ?: if (linkLeftRight && leftFeather != null) lf else c.rightFeatherPx).coerceIn(0f, 128f)
                val lo = (leftOverlap ?: c.leftOverlapPx).coerceIn(0f, 128f)
                val ro = (rightOverlap ?: if (linkLeftRight && leftOverlap != null) lo else c.rightOverlapPx).coerceIn(0f, 128f)
                c.copy(leftFeatherPx = lf, rightFeatherPx = rf, leftOverlapPx = lo, rightOverlapPx = ro)
            }
        }
        if (transient) updateTransient(next, id) else push(next, id)
    }

    fun cancelPreview() {
        previewJob?.cancel()
    }

    private fun schedulePreview() {
        previewJob?.cancel()
        val currentCurves = curves.filter { it.anchors.size >= 2 }
        if (currentCurves.isEmpty()) {
            analysis = null
            regions = emptyList()
            regionColorOverlay = null
            soloPieceImage = null
            previewMeshPlan = null
            soloRegionIndex = null
            return
        }
        val solo = soloRegionIndex
        val needMesh = showPreviewMesh
        previewJob = scope.launch {
            val result = withContext(Dispatchers.Default) {
                val a = ArtMeshSplitEngine.analyze(sourceLayer, currentCurves, maxSide = 512)
                val overlay = a.buildColorOverlay().toImageBitmapFast()
                val soloImg = solo?.takeIf { it in a.regions.indices }?.let { a.renderSoloPiece(it).toImageBitmapFast() }
                val meshPlan = if (needMesh && a.regionCount >= 2) {
                    runCatching {
                        ArtMeshSplitEngine.buildPartitionPlan(originalMesh, canvasCoords, a, SplitMeshRebuildMode.LOCAL_REBUILD)
                    }.getOrNull()
                } else null
                Quadruple(a, overlay, soloImg, meshPlan)
            }
            analysis = result.first
            regions = result.first.regions
            regionColorOverlay = result.second
            if (soloRegionIndex != null && soloRegionIndex !in regions.indices) {
                soloRegionIndex = null
                soloPieceImage = null
            } else {
                soloPieceImage = result.third
            }
            previewMeshPlan = result.fourth
        }
    }

    private fun refreshSoloAndMeshPreview() {
        val currentAnalysis = analysis ?: return
        val solo = soloRegionIndex
        val needMesh = showPreviewMesh
        previewJob?.cancel()
        previewJob = scope.launch {
            val (soloImg, meshPlan) = withContext(Dispatchers.Default) {
                val img = solo?.takeIf { it in currentAnalysis.regions.indices }
                    ?.let { currentAnalysis.renderSoloPiece(it).toImageBitmapFast() }
                val plan = if (needMesh && currentAnalysis.regionCount >= 2) {
                    runCatching {
                        ArtMeshSplitEngine.buildPartitionPlan(
                            originalMesh, canvasCoords, currentAnalysis, SplitMeshRebuildMode.LOCAL_REBUILD,
                        )
                    }.getOrNull()
                } else null
                img to plan
            }
            soloPieceImage = soloImg
            previewMeshPlan = meshPlan
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
