/** Rendering helpers, viewport math, onion-skin tints, and wireframe/selection visibility rules for the canvas. */
package io.github.psd2live.ui.views

import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.toRenderSnapshot


import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.render.GpuFrame
import io.github.psd2live.render.CanvasScene
import io.github.psd2live.ui.utils.toImageBitmapFast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.*
import io.github.psd2live.ui.CanvasFocusLevel
import io.github.psd2live.ui.EditHierarchyMode
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.ui.state.CanvasBackgroundKind
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.MeshWireframeScope
import io.github.psd2live.rig.model.RigDeformedGeometry
import java.awt.Cursor
import java.awt.image.BufferedImage

/** Pointer travel, in dp, that a zoom drag counts as one wheel notch. */
internal const val ZOOM_DRAG_NOTCH_PX = 24f

/** Isolates hover cursor changes into a thin composition scope so cursor transitions never recompose the canvas. */
@Composable
internal fun CanvasCursorHost(
	cursorState: State<Cursor>,
	modifier: Modifier = Modifier,
	content: @Composable BoxScope.() -> Unit,
) {
	Box(
		modifier = modifier.pointerHoverIcon(PointerIcon(cursorState.value)),
		content = content,
	)
}

/** Draws a 1-physical-pixel canvas boundary aligned to `+0.5f` pixel centers so HiDPI scaling never smears it across 2-3 rows. */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCrispCanvasBoundary(vp: CanvasViewport) {
	val x0 = kotlin.math.round(vp.offsetX).toFloat()
	val y0 = kotlin.math.round(vp.offsetY).toFloat()
	val x1 = kotlin.math.round(vp.offsetX + vp.canvasWidth * vp.scale).toFloat()
	val y1 = kotlin.math.round(vp.offsetY + vp.canvasHeight * vp.scale).toFloat()
	drawRect(
		color = Color(198, 205, 216, 105),
		topLeft = Offset(x0 + 0.5f, y0 + 0.5f),
		size = Size((x1 - x0 - 1f).coerceAtLeast(1f), (y1 - y0 - 1f).coerceAtLeast(1f)),
		style = Stroke(width = 1f),
	)
}

/** How strongly the reference simulation shows over the export. */
internal const val SIMULATION_GHOST_ALPHA = 0.55f

internal val TransparentCanvasFill = Color(0f, 0f, 0f, 1f / 255f)

/** How long the camera must rest before a wheel zoom is written into the document. */
internal const val CAMERA_PERSIST_DELAY_MILLIS = 250L

internal fun opaqueColor(rgb: Int): Color = Color(0xFF000000L or (rgb.toLong() and 0xFFFFFF))

internal fun createCheckerboardBrush(light: Color, dark: Color, cellSize: Int = 14): Brush {
	val tileSize = cellSize * 2
	val tile = BufferedImage(tileSize, tileSize, BufferedImage.TYPE_INT_ARGB)
	val graphics = tile.createGraphics()
	try {
		graphics.color = java.awt.Color(light.toArgb(), true)
		graphics.fillRect(0, 0, tileSize, tileSize)
		graphics.color = java.awt.Color(dark.toArgb(), true)
		graphics.fillRect(cellSize, 0, cellSize, cellSize)
		graphics.fillRect(0, cellSize, cellSize, cellSize)
	} finally {
		graphics.dispose()
	}
	return RepeatedImageBrush(tile.toImageBitmapFast())
}

internal class RepeatedImageBrush(private val image: ImageBitmap) : ShaderBrush() {
	override fun createShader(size: Size): Shader = ImageShader(
		image = image,
		tileModeX = TileMode.Repeated,
		tileModeY = TileMode.Repeated,
	)
}

/** Fills the canvas background (cached checkerboard, solid fill, or click-absorbing transparent fill). */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCanvasBackground(
	kind: CanvasBackgroundKind,
	checkerboardBrush: Brush,
	solidBackground: Color,
) {
	when (kind) {
		CanvasBackgroundKind.CHECKER -> drawRect(brush = checkerboardBrush)
		CanvasBackgroundKind.SOLID -> drawRect(color = solidBackground)
		// Src overwrites chrome underneath without fully zero alpha so Windows does not pass clicks through.
		CanvasBackgroundKind.TRANSPARENT -> drawRect(color = TransparentCanvasFill, blendMode = BlendMode.Src)
	}
}

/** Draws a faded (and optionally tinted) flattened rig ghost via GPU or software `saveLayer`. */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFadedRigGhost(
	gpuReady: Boolean,
	awtWindow: java.awt.Window?,
	cacheKey: String,
	model: RigPreviewModel,
	geometry: RigDeformedGeometry,
	viewport: CanvasViewport,
	width: Int,
	height: Int,
	options: ArtworkOptions,
	editingPainter: io.github.psd2live.ui.SkiaRigPainter?,
	drawOrderOverrides: Map<String, Float>,
	alpha: Float,
	tint: Color? = null,
) {
	if (gpuReady) {
		CanvasGpu.draw(
			awtWindow,
			cacheKey,
			listOf(IdentityKey(model.rig.puppet), IdentityKey(model.atlas), IdentityKey(geometry), viewport, width, height, options),
		) {
			ArtworkDrawList.buildPlan(model, geometry, options).let { plan ->
				CanvasScene(width, height, viewport, model.toRenderSnapshot(), geometry, plan.draws, nodes = plan.nodes)
			}
		}?.let { drawGpuFrame(it, alpha = alpha, tint = tint) }
	} else if (editingPainter != null) {
		drawIntoCanvas { target ->
			org.jetbrains.skia.Paint().use { fade ->
				fade.setAlphaf(alpha)
				if (tint != null) fade.colorFilter = onionTintFilter(tint)
				val canvas = target.skiaCanvas
				val saved = canvas.saveLayer(org.jetbrains.skia.Rect.makeWH(width.toFloat(), height.toFloat()), fade)
				try {
					editingPainter.paint(
						canvas,
						model,
						geometry,
						viewport,
						visibleLayerIds = options.visibleLayerIds,
						drawOrderOverrides = drawOrderOverrides,
					)
				} finally {
					canvas.restoreToCount(saved)
				}
			}
		}
	}
}

internal fun descendantLayerIds(model: RigPreviewModel, deformerId: String, parentOverrides: Map<String, String?>): Set<String> {
	val layerByDrawable = model.rig.layerIdByDrawableId

	val targetDeformers = mutableSetOf(deformerId)
	var changed = true
	while (changed) {
		changed = false
		for (def in model.rig.puppet.deformers) {
			val defId = def.id.raw
			if (defId !in targetDeformers) {
				val p = parentOverrides[defId] ?: def.parent?.raw
				if (p in targetDeformers) {
					targetDeformers.add(defId)
					changed = true
				}
			}
		}
	}

	val result = mutableSetOf<String>()
	for (drawable in model.rig.puppet.drawables) {
		val drawId = drawable.id.raw
		val p = parentOverrides[drawId] ?: drawable.parentDeformerId?.raw
		if (p in targetDeformers) {
			val layerId = layerByDrawable[drawId]
			if (layerId != null) result.add(layerId)
		}
	}
	return result
}

internal fun computeEditorViewport(model: RigPreviewModel, size: IntSize, zoom: Double, panX: Double, panY: Double, margin: Int=34): CanvasViewport {
    val width=model.analysis.source.widthPx.toFloat().coerceAtLeast(1f)
    val height=model.analysis.source.heightPx.toFloat().coerceAtLeast(1f)
    val fit=minOf((size.width-margin*2).coerceAtLeast(1)/width.toDouble(),(size.height-margin*2).coerceAtLeast(1)/height.toDouble())
    val scale=fit*zoom
    return CanvasViewport(scale,(size.width-width*scale)*0.5+panX,(size.height-height*scale)*0.5+panY,width,height)
}

/** An onion-skin ghost's colour: [tint] laid over the artwork's own colours, its coverage kept. */
internal fun onionTintFilter(tint: Color): org.jetbrains.skia.ColorFilter =
	org.jetbrains.skia.ColorFilter.makeBlend(tint.copy(alpha = ONION_TINT).toArgb(), org.jetbrains.skia.BlendMode.SRC_ATOP)

/** How much of its colour an onion-skin ghost takes over the artwork's. */
internal const val ONION_TINT = 0.6f

/**
 * Draws a GPU frame at the origin: the top-left [GpuFrame.width] × [GpuFrame.height] texels of its texture, faded
 * to [alpha] and, for an onion-skin ghost, washed with [tint].
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGpuFrame(frame: GpuFrame, alpha: Float = 1f, tint: Color? = null, presentationOrigin: Offset? = null) {
	drawIntoCanvas { canvas ->
		val rect = org.jetbrains.skia.Rect.makeWH(frame.width.toFloat(), frame.height.toFloat())
		val paint = if (alpha < 1f || tint != null) org.jetbrains.skia.Paint().apply {
			setAlphaf(alpha)
			if (tint != null) colorFilter = onionTintFilter(tint)
		} else null
		try {
			canvas.skiaCanvas.drawImageRect(frame.image, rect, rect, org.jetbrains.skia.SamplingMode.DEFAULT, paint, true)
            io.github.psd2live.render.WindowFramePresentation.consume(frame, presentationOrigin?.x, presentationOrigin?.y)
		} finally {
			paint?.close()
		}
	}
}

internal fun combineLiveVersions(a: Long, b: Long, c: Long): Long =
	(a * 31L + b) * 31L + c

internal fun combineLiveVersions(a: Long, b: Long, c: Long, d: Long): Long =
	((a * 31L + b) * 31L + c) * 31L + d

internal fun combineLiveVersions(a: Long, b: Long, c: Long, d: Long, e: Long): Long =
	(((a * 31L + b) * 31L + c) * 31L + d) * 31L + e

internal val MODIFIER_ID_SUFFIX_REGEX = Regex("\\s*\\[modifier:[^\\]]*]\\s*")

internal fun sanitizeDeformerLabel(name: String, maxChars: Int = 24): String {
	val cleaned = MODIFIER_ID_SUFFIX_REGEX.replace(name, " ").trim().ifEmpty { name.trim() }
	return if (cleaned.length <= maxChars) cleaned else cleaned.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
}

/**
 * Controls whether read-only Preview Mesh wireframes (for non-edited / object-level / hovered meshes)
 * render on the edit canvas. Requires [showPreviewMesh] == true (default OFF) and [scope] != OFF.
 */
internal fun shouldRenderPreviewMeshWireframe(
	hierarchyMode: EditHierarchyMode,
	showPreviewMesh: Boolean,
	scope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
): Boolean {
	if (!showPreviewMesh || scope == MeshWireframeScope.OFF) return false
	return when (hierarchyMode) {
		EditHierarchyMode.DEFORM,
		EditHierarchyMode.SELECT,
		EditHierarchyMode.EDIT,
		EditHierarchyMode.SIMULATE -> true
		else -> false
	}
}

/**
 * Controls whether editable ArtMesh wireframes & vertices render in [CanvasEditorOverlay] for the
 * actively focused mesh(es) in Element Focus, Rest Mesh EDIT, or SIMULATE mode.
 * Respects [showEditMesh] (default ON, toggleable OFF when the user wants a clean view while editing).
 */
internal fun shouldRenderEditMeshWireframe(
	hierarchyMode: EditHierarchyMode,
	focusLevel: CanvasFocusLevel,
	showEditMesh: Boolean,
	scope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
): Boolean {
	if (!showEditMesh) return false
	if (hierarchyMode == EditHierarchyMode.EDIT) return true
	if (scope == MeshWireframeScope.OFF) return false
	return when (hierarchyMode) {
		EditHierarchyMode.SIMULATE -> true
		EditHierarchyMode.DEFORM -> focusLevel == CanvasFocusLevel.ELEMENT
		else -> false
	}
}

/**
 * Resolves whether any ArtMesh wireframe renders for the active mode given both purpose-based toggles
 * ([showPreviewMesh] for read-only reference wireframes, [showEditMesh] for actively edited meshes).
 */
internal fun shouldRenderMeshWireframe(
	hierarchyMode: EditHierarchyMode,
	focusLevel: CanvasFocusLevel,
	showPreviewMesh: Boolean,
	showEditMesh: Boolean,
	scope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
): Boolean = shouldRenderPreviewMeshWireframe(hierarchyMode, showPreviewMesh, scope) ||
	shouldRenderEditMeshWireframe(hierarchyMode, focusLevel, showEditMesh, scope)

/**
 * Resolves the complete set of selected layer IDs for highlight/solo/dim/bounds feedback so
 * multi-selection always highlights EVERY selected object instead of only the primary [selectedLayerId].
 */
internal fun effectiveSelectedLayerIds(
	allowSelectionChrome: Boolean,
	mode: CanvasMode,
	editorObjectMode: Boolean,
	editorObjects: Set<String>,
	selectedLayerId: String?,
	selectedLayerIds: Set<String>,
): Set<String> {
	if (!allowSelectionChrome) return emptySet()
	if (mode == CanvasMode.EDIT && editorObjectMode && editorObjects.isNotEmpty()) return editorObjects
	if (selectedLayerIds.isNotEmpty()) return selectedLayerIds
	if (selectedLayerId != null) return setOf(selectedLayerId)
	return emptySet()
}
