/** Asynchronous DPI-aware ArtMesh preview and icon components with GPU/CPU thumbnail caching. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.AtlasPage
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.render.GpuThumbKey
import io.github.psd2live.render.GpuThumbRequest
import io.github.psd2live.render.GpuThumbSlot
import io.github.psd2live.render.GpuThumbnailService
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.VertexMode
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.jetbrains.skia.Bitmap as SkiaBitmap
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.Paint as SkiaPaint
import org.jetbrains.skia.Rect as SkiaRect
import org.jetbrains.skia.Shader as SkiaShader

private val GPU_THUMB_MIPMAP_SAMPLING = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)
private val gpuThumbnailBatchVersion = mutableIntStateOf(0)
private val onComposeGpuThumbnailBatchReady: () -> Unit = {
	gpuThumbnailBatchVersion.intValue = gpuThumbnailBatchVersion.intValue + 1
}

/** Backdrop style painted behind a transparent ArtMesh preview. */
internal enum class ArtMeshPreviewBackdrop {
	/** Repeating theme checkerboard (`checkerLight` / `checkerDark`). */
	Checkerboard,

	/** Solid dark checkerboard tone (`checkerDark`). */
	Solid,

	/** No backdrop fill. */
	None,
}

/**
 * Unified, high-performance, DPI-aware ArtMesh preview component.
 *
 * Renders the true textured ArtMesh (actual triangles, UVs, and upright rest-pose geometry —
 * automatically handling rotated atlas tiles, split ArtMeshes, and imported models) asynchronously
 * off the UI thread. Rendered thumbnails are shared in a byte-budgeted LRU cache keyed by immutable
 * [AtlasPage] identity and mesh/deformer fingerprints, and automatically quantized to physical-pixel
 * resolution tiers driven by [LocalDensity].
 *
 * Falls back cleanly to the standard wireframe glyph ([meshPatch]) when [drawable] has no mesh, no
 * texture page, or no visible pixels.
 */
@Composable
internal fun ArtMeshPreview(
	model: RigPreviewModel?,
	drawable: Drawable?,
	modifier: Modifier = Modifier,
	size: Dp? = null,
	backdrop: ArtMeshPreviewBackdrop = ArtMeshPreviewBackdrop.Checkerboard,
	contentPadding: Dp = 1.dp,
	shape: Shape = RoundedCornerShape(2.dp),
	border: BorderStroke? = null,
	alpha: Float = 1f,
	fallbackTint: Color = LocalToolColors.current.textMuted,
	fallbackIconFraction: Float = 0.72f,
	contentDescription: String? = drawable?.name,
) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val softwareCanvas by io.github.psd2live.ui.state.AppSettings.softwareCanvasFlow.collectAsState()
	val windowGpu = io.github.psd2live.ui.views.rememberWindowGpu()?.takeIf { GpuThumbnailService.isEnabled(it) }
	var measuredPx by remember { mutableIntStateOf(0) }

	val requestedPx = if (size != null) {
		with(density) { (size - contentPadding * 2).coerceAtLeast(1.dp).toPx() }.roundToInt().coerceAtLeast(1)
	} else {
		val padPx = with(density) { (contentPadding * 2).toPx() }.roundToInt()
		(measuredPx - padPx).coerceAtLeast(0)
	}
	val useGpuAtlas = !softwareCanvas && !io.github.psd2live.render.CanvasGpu.failed && windowGpu != null && requestedPx in 1..(GpuThumbnailService.SLOT_PX + 32)
	val tier = if (requestedPx > 0) ArtMeshThumbnailCache.tier(requestedPx) else 0

	val gpuKey = remember(model, drawable, useGpuAtlas) {
		if (useGpuAtlas && model != null && drawable != null) {
			ArtMeshThumbnailCache.buildGpuKey(model, drawable)
		} else null
	}
	val gpuSlot: GpuThumbSlot? = if (windowGpu != null && gpuKey != null) {
		// Read the single shared batch version only while our slot is not yet populated so once ready,
		// unrelated thumbnail batches never recompose already-settled rows.
		GpuThumbnailService.peek(windowGpu, gpuKey) ?: run {
			@Suppress("UNUSED_VARIABLE")
			val batchTick = gpuThumbnailBatchVersion.intValue
			GpuThumbnailService.peek(windowGpu, gpuKey)
		}
	} else null

	LaunchedEffect(windowGpu, gpuKey, model, drawable) {
		if (windowGpu != null && gpuKey != null && model != null && drawable != null) {
			if (GpuThumbnailService.peek(windowGpu, gpuKey) != null) return@LaunchedEffect
			val req = withContext(Dispatchers.Default) {
				ArtMeshThumbnailCache.buildGpuRequest(model, drawable, gpuKey)
			} ?: return@LaunchedEffect
			GpuThumbnailService.request(windowGpu, req, onComposeGpuThumbnailBatchReady)
		}
	}

	val request = remember(model, drawable, tier, useGpuAtlas) {
		if (!useGpuAtlas && model != null && drawable != null && tier > 0) {
			ArtMeshThumbnailCache.buildRequest(model, drawable, tier)
		} else {
			null
		}
	}

	val immediate = remember(request, useGpuAtlas, gpuSlot) {
		when {
			useGpuAtlas -> if (gpuSlot != null) ArtMeshThumbState.Loading else ArtMeshThumbState.Loading
			model == null || drawable == null -> ArtMeshThumbState.Empty
			tier == 0 -> ArtMeshThumbState.Loading
			request == null -> ArtMeshThumbState.Empty
			else -> ArtMeshThumbnailCache.peek(request)
		}
	}

	val thumbState by produceState(initialValue = immediate, key1 = request, key2 = useGpuAtlas) {
		if (useGpuAtlas) {
			value = if (model != null && drawable != null && gpuKey != null) ArtMeshThumbState.Loading else ArtMeshThumbState.Empty
			return@produceState
		}
		val req = request
		if (req == null) {
			value = if (model != null && drawable != null && tier == 0) ArtMeshThumbState.Loading else ArtMeshThumbState.Empty
			return@produceState
		}
		when (val exact = ArtMeshThumbnailCache.cachedExact(req)) {
			is ArtMeshThumbOutcome.Ready -> {
				value = ArtMeshThumbState.Ready(exact.image)
				return@produceState
			}
			ArtMeshThumbOutcome.Empty -> {
				value = ArtMeshThumbState.Empty
				return@produceState
			}
			null -> Unit
		}
		// Keep any already-rendered tier visible while upgrading to the requested DPI tier.
		val fallback = ArtMeshThumbnailCache.bestCachedImage(req)
		value = if (fallback != null) ArtMeshThumbState.Ready(fallback) else ArtMeshThumbState.Loading
		value = when (val rendered = ArtMeshThumbnailCache.getOrRender(req)) {
			is ArtMeshThumbOutcome.Ready -> ArtMeshThumbState.Ready(rendered.image)
			ArtMeshThumbOutcome.Empty -> ArtMeshThumbState.Empty
		}
	}

	val sizedModifier = if (size != null) modifier.size(size) else modifier.onSizeChanged { measuredPx = maxOf(it.width, it.height) }
	val gpuDrawPaint = remember { SkiaPaint().apply { isAntiAlias = true } }
	DisposableEffect(gpuDrawPaint) { onDispose { gpuDrawPaint.close() } }
	val framedModifier = sizedModifier
		.clip(shape)
		.then(if (border != null) Modifier.border(border, shape) else Modifier)
		.then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier)

	Spacer(
		framedModifier.drawWithCache {
			val padPx = contentPadding.toPx().coerceAtLeast(0f)
			val checkerBrush = if (backdrop == ArtMeshPreviewBackdrop.Checkerboard && this.size.minDimension > 0f) {
				val minDimDp = this.size.minDimension / this.density
				val cellPx = when {
					minDimDp <= 32f -> (this.size.minDimension / 4f).roundToInt().coerceAtLeast(2)
					else -> 6.dp.toPx().roundToInt().coerceAtLeast(3)
				}
				ArtMeshCheckerBrushCache.get(cellPx, colors.checkerLight, colors.checkerDark)
			} else {
				null
			}
			onDrawBehind {
				if (this.size.width <= 0f || this.size.height <= 0f) return@onDrawBehind
				if (gpuSlot != null && !gpuSlot.image.isClosed) {
					drawBackdrop(backdrop, checkerBrush, colors.checkerDark)
					val availW = (this.size.width - padPx * 2f).coerceAtLeast(1f)
					val availH = (this.size.height - padPx * 2f).coerceAtLeast(1f)
					val scale = minOf(availW / gpuSlot.srcWidth.coerceAtLeast(1f), availH / gpuSlot.srcHeight.coerceAtLeast(1f))
					val dstW = (gpuSlot.srcWidth * scale).coerceAtLeast(1f)
					val dstH = (gpuSlot.srcHeight * scale).coerceAtLeast(1f)
					val dstL = (this.size.width - dstW) * 0.5f
					val dstT = (this.size.height - dstH) * 0.5f
					drawIntoCanvas { canvas ->
						gpuDrawPaint.alpha = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
						canvas.skiaCanvas.drawImageRect(
							gpuSlot.image,
							SkiaRect.makeXYWH(gpuSlot.srcLeft, gpuSlot.srcTop, gpuSlot.srcWidth, gpuSlot.srcHeight),
							SkiaRect.makeXYWH(dstL, dstT, dstW, dstH),
							GPU_THUMB_MIPMAP_SAMPLING,
							gpuDrawPaint,
							true,
						)
					}
					return@onDrawBehind
				}
				when (val state = thumbState) {
					is ArtMeshThumbState.Ready -> {
						drawBackdrop(backdrop, checkerBrush, colors.checkerDark)
						val availW = (this.size.width - padPx * 2f).coerceAtLeast(1f)
						val availH = (this.size.height - padPx * 2f).coerceAtLeast(1f)
						val img = state.image
						val scale = minOf(availW / img.width.coerceAtLeast(1), availH / img.height.coerceAtLeast(1))
						val dstW = (img.width * scale).roundToInt().coerceAtLeast(1)
						val dstH = (img.height * scale).roundToInt().coerceAtLeast(1)
						drawImage(
							image = img,
							dstOffset = IntOffset(
								((this.size.width - dstW) / 2f).roundToInt(),
								((this.size.height - dstH) / 2f).roundToInt(),
							),
							dstSize = IntSize(dstW, dstH),
							alpha = alpha,
							filterQuality = FilterQuality.Medium,
						)
					}

					ArtMeshThumbState.Loading -> {
						drawBackdrop(backdrop, checkerBrush, colors.checkerDark)
					}

					ArtMeshThumbState.Empty -> {
						when (backdrop) {
							ArtMeshPreviewBackdrop.Checkerboard, ArtMeshPreviewBackdrop.Solid ->
								drawRect(colors.panelElevated)
							ArtMeshPreviewBackdrop.None -> Unit
						}
						val fraction = fallbackIconFraction.coerceIn(0.2f, 1f)
						val dx = this.size.width * (1f - fraction) * 0.5f
						val dy = this.size.height * (1f - fraction) * 0.5f
						inset(dx, dy, dx, dy) {
							drawGridIcon(fallbackTint.copy(alpha = fallbackTint.alpha * alpha)) { meshPatch() }
						}
					}
				}
			}
		},
	)
}

/** Overload resolving [drawableId] in O(1) via [ArtMeshThumbnailCache.findDrawable]. */
@Composable
internal fun ArtMeshPreview(
	model: RigPreviewModel?,
	drawableId: String?,
	modifier: Modifier = Modifier,
	size: Dp? = null,
	backdrop: ArtMeshPreviewBackdrop = ArtMeshPreviewBackdrop.Checkerboard,
	contentPadding: Dp = 1.dp,
	shape: Shape = RoundedCornerShape(2.dp),
	border: BorderStroke? = null,
	alpha: Float = 1f,
	fallbackTint: Color = LocalToolColors.current.textMuted,
	fallbackIconFraction: Float = 0.72f,
	contentDescription: String? = null,
) {
	val drawable = remember(model, drawableId) {
		if (model != null && drawableId != null) ArtMeshThumbnailCache.findDrawable(model, drawableId) else null
	}
	ArtMeshPreview(
		model = model,
		drawable = drawable,
		modifier = modifier,
		size = size,
		backdrop = backdrop,
		contentPadding = contentPadding,
		shape = shape,
		border = border,
		alpha = alpha,
		fallbackTint = fallbackTint,
		fallbackIconFraction = fallbackIconFraction,
		contentDescription = contentDescription ?: drawable?.name,
	)
}

/**
 * Standard compact ArtMesh icon used in hierarchy rows, skeleton rows, breadcrumbs, pick menus,
 * and parameter owner popups. Displays the real ArtMesh preview on a framed theme checkerboard so
 * both white highlights and dark line art stay legible across every theme and DPI scale.
 */
@Composable
internal fun ArtMeshIcon(
	model: RigPreviewModel?,
	drawable: Drawable?,
	modifier: Modifier = Modifier,
	size: Dp = 14.dp,
	borderColor: Color? = null,
	selected: Boolean = false,
	alpha: Float = 1f,
	fallbackTint: Color = LocalToolColors.current.textMuted,
) {
	val colors = LocalToolColors.current
	val shape = if (size <= 16.dp) RoundedCornerShape(2.dp) else RoundedCornerShape(Corners.Control)
	val resolvedBorder = borderColor ?: if (selected) {
		colors.accent.copy(alpha = 0.70f)
	} else {
		colors.border.copy(alpha = 0.58f)
	}
	ArtMeshPreview(
		model = model,
		drawable = drawable,
		modifier = modifier,
		size = size,
		backdrop = ArtMeshPreviewBackdrop.Checkerboard,
		contentPadding = if (size <= 16.dp) 0.5.dp else 1.dp,
		shape = shape,
		border = BorderStroke(0.5.dp, resolvedBorder),
		alpha = alpha,
		fallbackTint = fallbackTint,
		fallbackIconFraction = if (size <= 16.dp) 0.78f else 0.62f,
		contentDescription = null,
	)
}

/** Overload of [ArtMeshIcon] resolving [drawableId] in O(1). */
@Composable
internal fun ArtMeshIcon(
	model: RigPreviewModel?,
	drawableId: String?,
	modifier: Modifier = Modifier,
	size: Dp = 14.dp,
	borderColor: Color? = null,
	selected: Boolean = false,
	alpha: Float = 1f,
	fallbackTint: Color = LocalToolColors.current.textMuted,
) {
	val drawable = remember(model, drawableId) {
		if (model != null && drawableId != null) ArtMeshThumbnailCache.findDrawable(model, drawableId) else null
	}
	ArtMeshIcon(
		model = model,
		drawable = drawable,
		modifier = modifier,
		size = size,
		borderColor = borderColor,
		selected = selected,
		alpha = alpha,
		fallbackTint = fallbackTint,
	)
}

private fun DrawScope.drawBackdrop(
	backdrop: ArtMeshPreviewBackdrop,
	checkerBrush: ShaderBrush?,
	solidColor: Color,
) {
	when (backdrop) {
		ArtMeshPreviewBackdrop.Checkerboard -> {
			if (checkerBrush != null) drawRect(checkerBrush) else drawRect(solidColor)
		}
		ArtMeshPreviewBackdrop.Solid -> drawRect(solidColor)
		ArtMeshPreviewBackdrop.None -> Unit
	}
}

internal sealed interface ArtMeshThumbState {
	data object Loading : ArtMeshThumbState
	data object Empty : ArtMeshThumbState
	data class Ready(val image: ImageBitmap) : ArtMeshThumbState
}

internal sealed interface ArtMeshThumbOutcome {
	data object Empty : ArtMeshThumbOutcome
	data class Ready(val image: ImageBitmap) : ArtMeshThumbOutcome
}

private object ArtMeshCheckerBrushCache {
	private data class Key(val cellPx: Int, val light: Color, val dark: Color)

	private val lock = Any()
	private val cache = object : LinkedHashMap<Key, ShaderBrush>(16, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ShaderBrush>?): Boolean = size > 24
	}

	fun get(cellPx: Int, light: Color, dark: Color): ShaderBrush {
		val key = Key(cellPx, light, dark)
		synchronized(lock) { cache[key] }?.let { return it }
		val tile = ImageBitmap(cellPx * 2, cellPx * 2)
		androidx.compose.ui.graphics.Canvas(tile).apply {
			val paint = androidx.compose.ui.graphics.Paint()
			val c = cellPx.toFloat()
			val c2 = c * 2f
			paint.color = dark
			drawRect(0f, 0f, c2, c2, paint)
			paint.color = light
			drawRect(c, 0f, c2, c, paint)
			drawRect(0f, c, c, c2, paint)
		}
		val brush = ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
		synchronized(lock) { cache[key] = brush }
		return brush
	}
}

/**
 * Shared asynchronous renderer and cache for ArtMesh thumbnails.
 *
 * Performance & memory invariants:
 * - Never decodes [AtlasPage.image] or runs Skia rasterization on the UI thread.
 * - Converts each immutable [AtlasPage] to a mipmapped Skia [SkiaImage] + [SkiaShader] at most once
 *   (held via [SoftReference] inside a [WeakHashMap] keyed by [AtlasPage], so old atlases release cleanly).
 * - Evaluates rest-pose world positions at most once per [PuppetModel] (including hidden parts/deformers/meshes),
 *   held in a [WeakHashMap] keyed by [PuppetModel].
 * - Stores rendered [ImageBitmap] thumbnails in a byte-budgeted LRU (32 MB cap) so hundreds of small icons
 *   stay resident permanently while large hover previews evict cleanly without starving icons.
 * - Deduplicates concurrent in-flight renders for identical keys across panels.
 */
internal object ArtMeshThumbnailCache {
	private val TIERS = intArrayOf(32, 64, 128, 256, 512)
	private const val MAX_CACHE_BYTES: Long = 32L * 1024L * 1024L
	private const val ALPHA_TRIM_THRESHOLD = 2

	@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
	private val renderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(4))

	internal data class BaseKey(
		val drawableId: String,
		val meshFingerprint: Long,
		val deformerChainSignature: Int,
	)

	internal data class ThumbKey(
		val base: BaseKey,
		val tier: Int,
	)

	internal class Request(
		val model: RigPreviewModel,
		val drawable: Drawable,
		val page: AtlasPage,
		val key: ThumbKey,
	) {
		override fun equals(other: Any?): Boolean =
			this === other || (other is Request && page === other.page && key == other.key)

		override fun hashCode(): Int = 31 * System.identityHashCode(page) + key.hashCode()
	}

	/** What the cache held at one moment: the [exact] outcome, or else another tier to show until it is rendered. */
	internal class Lookup(val exact: ArtMeshThumbOutcome?, val fallback: ImageBitmap?) {
		val image: ImageBitmap? get() = if (exact != null) (exact as? ArtMeshThumbOutcome.Ready)?.image else fallback
	}

	private class PageEntry {
		val inFlight = ConcurrentHashMap<ThumbKey, CompletableDeferred<ArtMeshThumbOutcome>>()
	}

	private class SubCropSkia(
		val image: SkiaImage,
		val shader: SkiaShader,
		val offsetX: Int,
		val offsetY: Int,
	) : AutoCloseable {
		override fun close() {
			shader.close()
			image.close()
		}
	}

	/**
	 * Extracts ONLY the tight UV pixel sub-rectangle of [mesh] directly from [pageImage] into a tiny
	 * premultiplied Skia image (typically tens of KB instead of copying an entire 64 MB 4096x4096 page).
	 */
	private fun extractTightUvSubCrop(pageImage: BufferedImage, mesh: DrawableMesh): SubCropSkia? {
		val pageW = pageImage.width
		val pageH = pageImage.height
		if (pageW <= 0 || pageH <= 0) return null
		var uMin = Float.POSITIVE_INFINITY
		var uMax = Float.NEGATIVE_INFINITY
		var vMin = Float.POSITIVE_INFINITY
		var vMax = Float.NEGATIVE_INFINITY
		val uvs = mesh.uvs
		var i = 0
		while (i + 1 < uvs.size) {
			val u = uvs[i]
			val v = uvs[i + 1]
			if (u.isFinite() && v.isFinite()) {
				if (u < uMin) uMin = u
				if (u > uMax) uMax = u
				if (v < vMin) vMin = v
				if (v > vMax) vMax = v
			}
			i += 2
		}
		if (!uMin.isFinite() || !vMin.isFinite()) return null
		val pad = 2
		val x0 = (floor(uMin * pageW).toInt() - pad).coerceIn(0, pageW - 1)
		val y0 = (floor(vMin * pageH).toInt() - pad).coerceIn(0, pageH - 1)
		val x1 = (ceil(uMax * pageW).toInt() + pad).coerceIn(x0 + 1, pageW)
		val y1 = (ceil(vMax * pageH).toInt() + pad).coerceIn(y0 + 1, pageH)
		val w = x1 - x0
		val h = y1 - y0
		val pixels = ByteArray(w * h * 4)
		val srcInts = (pageImage.raster.dataBuffer as? DataBufferInt)?.data
		val isPremul = pageImage.type == BufferedImage.TYPE_INT_ARGB_PRE
		if (srcInts != null && srcInts.size >= pageW * pageH &&
			(pageImage.type == BufferedImage.TYPE_INT_ARGB || isPremul)
		) {
			var dst = 0
			for (row in 0 until h) {
				val srcRow = (y0 + row) * pageW + x0
				for (col in 0 until w) {
					val argb = srcInts[srcRow + col]
					val a = (argb ushr 24) and 0xFF
					if (a == 0) {
						dst += 4
					} else if (a == 255 || isPremul) {
						pixels[dst++] = ((argb ushr 16) and 0xFF).toByte()
						pixels[dst++] = ((argb ushr 8) and 0xFF).toByte()
						pixels[dst++] = (argb and 0xFF).toByte()
						pixels[dst++] = a.toByte()
					} else {
						val r = (((argb ushr 16) and 0xFF) * a + 127) / 255
						val g = (((argb ushr 8) and 0xFF) * a + 127) / 255
						val b = ((argb and 0xFF) * a + 127) / 255
						pixels[dst++] = r.toByte()
						pixels[dst++] = g.toByte()
						pixels[dst++] = b.toByte()
						pixels[dst++] = a.toByte()
					}
				}
			}
		} else {
			val rowBuf = IntArray(w)
			var dst = 0
			for (row in 0 until h) {
				pageImage.getRGB(x0, y0 + row, w, 1, rowBuf, 0, w)
				for (col in 0 until w) {
					val argb = rowBuf[col]
					val a = (argb ushr 24) and 0xFF
					if (a == 0) {
						dst += 4
					} else if (a == 255) {
						pixels[dst++] = ((argb ushr 16) and 0xFF).toByte()
						pixels[dst++] = ((argb ushr 8) and 0xFF).toByte()
						pixels[dst++] = (argb and 0xFF).toByte()
						pixels[dst++] = 255.toByte()
					} else {
						val r = (((argb ushr 16) and 0xFF) * a + 127) / 255
						val g = (((argb ushr 8) and 0xFF) * a + 127) / 255
						val b = ((argb and 0xFF) * a + 127) / 255
						pixels[dst++] = r.toByte()
						pixels[dst++] = g.toByte()
						pixels[dst++] = b.toByte()
						pixels[dst++] = a.toByte()
					}
				}
			}
		}
		val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
		val image = SkiaImage.makeRaster(info, pixels, w * 4)
		val sampling = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)
		val shader = image.makeShader(
			org.jetbrains.skia.FilterTileMode.CLAMP,
			org.jetbrains.skia.FilterTileMode.CLAMP,
			sampling,
			null,
		)
		return SubCropSkia(image, shader, x0, y0)
	}

	private class PuppetEntry(private val puppet: PuppetModel) {
		val drawableById: Map<String, Drawable> by lazy(LazyThreadSafetyMode.PUBLICATION) {
			puppet.drawables.associateBy { it.id.raw }
		}
		private val deformerById: Map<DeformerId, Deformer> by lazy(LazyThreadSafetyMode.PUBLICATION) {
			puppet.deformers.associateBy { it.id }
		}
		private val deformerSelfHashCache = ConcurrentHashMap<DeformerId, Int>()
		private val chainSigCache = ConcurrentHashMap<DeformerId, Int>()
		private val meshFingerprintCache = ConcurrentHashMap<DrawableId, Long>()
		private val restLock = Any()
		@Volatile
		private var restPositions: Map<DrawableId, FloatArray>? = null

		private fun deformerContentHash(def: Deformer): Int {
			deformerSelfHashCache[def.id]?.let { return it }
			var h = def.id.raw.hashCode()
			h = 31 * h + (def.parent?.raw?.hashCode() ?: 0)
			h = 31 * h + if (def.isEnabled) 1 else 0
			when (def) {
				is Deformer.Warp -> {
					h = 31 * h + 1
					h = 31 * h + def.rows
					h = 31 * h + def.columns
					h = 31 * h + if (def.isQuadTransform) 1 else 0
					h = 31 * h + def.bezierRows
					h = 31 * h + def.bezierColumns
					val grid = def.geometryGrid
					if (grid != null) {
						h = 31 * h + grid.axes.size
						for (axis in grid.axes) {
							h = 31 * h + axis.parameterId.raw.hashCode()
							h = 31 * h + floatArrayContentHash(axis.keys)
						}
						h = 31 * h + grid.cells.size
						for (cell in grid.cells) {
							h = 31 * h + cell.coordinate.contentHashCode()
							h = 31 * h + floatArrayContentHash(cell.form.controlPoints)
						}
					}
				}
				is Deformer.Rotation -> {
					h = 31 * h + 2
					h = 31 * h + canonicalFloatBits(def.baseAngle)
					h = 31 * h + if (def.flipX) 1 else 0
					h = 31 * h + if (def.flipY) 1 else 0
					val grid = def.geometryGrid
					if (grid != null) {
						h = 31 * h + grid.axes.size
						for (axis in grid.axes) {
							h = 31 * h + axis.parameterId.raw.hashCode()
							h = 31 * h + floatArrayContentHash(axis.keys)
						}
						h = 31 * h + grid.cells.size
						for (cell in grid.cells) {
							h = 31 * h + cell.coordinate.contentHashCode()
							h = 31 * h + canonicalFloatBits(cell.form.originX)
							h = 31 * h + canonicalFloatBits(cell.form.originY)
							h = 31 * h + canonicalFloatBits(cell.form.angle)
							h = 31 * h + canonicalFloatBits(cell.form.scale)
						}
					}
				}
			}
			deformerSelfHashCache[def.id] = h
			return h
		}

		fun deformerChainSignature(parentId: DeformerId?): Int {
			if (parentId == null) return 0
			chainSigCache[parentId]?.let { return it }
			var sig = 1
			var cur: DeformerId? = parentId
			var hops = 0
			while (cur != null && hops < 64) {
				val def = deformerById[cur] ?: break
				sig = sig * 31 + deformerContentHash(def)
				cur = def.parent
				hops++
			}
			chainSigCache[parentId] = sig
			return sig
		}

		fun meshFingerprint(drawable: Drawable, mesh: DrawableMesh): Long {
			meshFingerprintCache[drawable.id]?.let { return it }
			val fp = computeMeshContentFingerprint(mesh, drawable.geometryGrid)
			meshFingerprintCache[drawable.id] = fp
			return fp
		}

		fun restWorldPositions(): Map<DrawableId, FloatArray> {
			restPositions?.let { return it }
			synchronized(restLock) {
				restPositions?.let { return it }
				// Force every part, deformer, and drawable visible so hidden ArtMeshes still receive
				// exact upright rest-pose world coordinates for their icons and previews.
				val evaluable = if (
					puppet.drawables.any { !it.isVisible } ||
					puppet.parts.any { !it.isVisible } ||
					puppet.deformers.any { !it.isVisible }
				) {
					puppet.copy(
						parts = puppet.parts.map { if (it.isVisible) it else it.copy(isVisible = true) },
						deformers = puppet.deformers.map { d ->
							when (d) {
								is Deformer.Warp -> if (d.isVisible) d else d.copy(isVisible = true)
								is Deformer.Rotation -> if (d.isVisible) d else d.copy(isVisible = true)
							}
						},
						drawables = puppet.drawables.map { if (it.isVisible) it else it.copy(isVisible = true) },
					)
				} else {
					puppet
				}
				return RigDeformationEvaluator().evaluate(evaluable, emptyMap()).worldPositions.also {
					restPositions = it
				}
			}
		}
	}

	private data class GlobalKey(
		val pageIdentity: Int,
		val pageContentKey: String,
		val pageRef: java.lang.ref.WeakReference<AtlasPage>,
		val thumbKey: ThumbKey,
	) {
		override fun equals(other: Any?): Boolean {
			if (this === other) return true
			if (other !is GlobalKey) return false
			if (thumbKey != other.thumbKey) return false
			if (pageContentKey.isNotEmpty() && other.pageContentKey.isNotEmpty()) {
				return pageContentKey == other.pageContentKey
			}
			if (pageIdentity != other.pageIdentity) return false
			val p1 = pageRef.get()
			val p2 = other.pageRef.get()
			return p1 != null && p1 === p2
		}

		override fun hashCode(): Int {
			val pk = if (pageContentKey.isNotEmpty()) pageContentKey.hashCode() else pageIdentity
			return 31 * pk + thumbKey.hashCode()
		}
	}

	private class CacheSlot(
		val outcome: ArtMeshThumbOutcome,
		val bytes: Long,
	)

	private val puppetLock = Any()
	private val puppetCache = WeakHashMap<PuppetModel, PuppetEntry>()

	private val pageLock = Any()
	private val pageCache = WeakHashMap<AtlasPage, PageEntry>()

	private val lruLock = Any()
	private val lru = LinkedHashMap<GlobalKey, CacheSlot>(256, 0.75f, true)
	private var lruBytes: Long = 0L

	/** Quantizes a physical pixel size [px] into the smallest crisp resolution tier >= [px]. */
	fun tier(px: Int): Int {
		if (px <= 0) return TIERS.first()
		for (t in TIERS) {
			if (t >= px) return t
		}
		return TIERS.last()
	}

	/** O(1) drawable lookup by raw ID, cached per [PuppetModel]. */
	fun findDrawable(model: RigPreviewModel, drawableId: String): Drawable? =
		puppetEntry(model.rig.puppet).drawableById[drawableId]

	fun buildGpuKey(model: RigPreviewModel, drawable: Drawable): GpuThumbKey? {
		val mesh = drawable.mesh ?: return null
		if (mesh.uvs.isEmpty() || mesh.vertexCount == 0 || mesh.indices.size < 3) return null
		val page = resolvePage(model, drawable) ?: return null
		val pEntry = puppetEntry(model.rig.puppet)
		return GpuThumbKey(
			pageIdentity = System.identityHashCode(page),
			pageContentKey = page.contentKey,
			drawableId = drawable.id.raw,
			meshFingerprint = pEntry.meshFingerprint(drawable, mesh),
			deformerChainSignature = pEntry.deformerChainSignature(drawable.parentDeformerId),
		)
	}

	fun buildGpuRequest(model: RigPreviewModel, drawable: Drawable, key: GpuThumbKey): GpuThumbRequest? {
		val mesh = drawable.mesh ?: return null
		val page = resolvePage(model, drawable) ?: return null
		val worldPositions = puppetEntry(model.rig.puppet).restWorldPositions()[drawable.id]
			?: mesh.positions
		if (worldPositions.size < mesh.vertexCount * 2) return null
		return GpuThumbRequest(key, page.image, drawable, worldPositions)
	}

	fun buildRequest(model: RigPreviewModel, drawable: Drawable, tier: Int): Request? {
		val mesh = drawable.mesh ?: return null
		if (mesh.uvs.isEmpty() || mesh.vertexCount == 0) return null
		val page = resolvePage(model, drawable) ?: return null
		val pEntry = puppetEntry(model.rig.puppet)
		val base = BaseKey(
			drawableId = drawable.id.raw,
			meshFingerprint = pEntry.meshFingerprint(drawable, mesh),
			deformerChainSignature = pEntry.deformerChainSignature(drawable.parentDeformerId),
		)
		return Request(model, drawable, page, ThumbKey(base, tier))
	}

	fun cachedExact(request: Request): ArtMeshThumbOutcome? {
		val gk = globalKey(request.page, request.key)
		synchronized(lruLock) { lru[gk]?.outcome }?.let { return it }
		return null
	}

	/**
	 * Reads the exact outcome and the fallback under one lock. In two separate reads a render can finish in between,
	 * and the exact thumbnail then comes back as a fallback.
	 */
	fun lookup(request: Request): Lookup = synchronized(lruLock) {
		val exact = cachedExact(request)
		Lookup(exact, if (exact == null) bestCachedImage(request) else null)
	}

	fun bestCachedImage(request: Request): ImageBitmap? {
		val requestedTier = request.key.tier
		val base = request.key.base
		synchronized(lruLock) {
			// Prefer the exact tier, then the smallest higher tier, then the largest lower tier.
			var bestHigher: ImageBitmap? = null
			for (t in TIERS) {
				if (t < requestedTier) continue
				val hit = lru[globalKey(request.page, ThumbKey(base, t))]?.outcome as? ArtMeshThumbOutcome.Ready
				if (hit != null) {
					bestHigher = hit.image
					break
				}
			}
			if (bestHigher != null) return bestHigher
			for (i in TIERS.lastIndex downTo 0) {
				val t = TIERS[i]
				if (t >= requestedTier) continue
				val hit = lru[globalKey(request.page, ThumbKey(base, t))]?.outcome as? ArtMeshThumbOutcome.Ready
				if (hit != null) return hit.image
			}
			return null
		}
	}

	fun peek(request: Request): ArtMeshThumbState = when (val exact = cachedExact(request)) {
		is ArtMeshThumbOutcome.Ready -> ArtMeshThumbState.Ready(exact.image)
		ArtMeshThumbOutcome.Empty -> ArtMeshThumbState.Empty
		null -> bestCachedImage(request)?.let { ArtMeshThumbState.Ready(it) } ?: ArtMeshThumbState.Loading
	}

	suspend fun getOrRender(request: Request): ArtMeshThumbOutcome {
		cachedExact(request)?.let { return it }
		val entry = pageEntry(request.page)
		val created = CompletableDeferred<ArtMeshThumbOutcome>()
		val existing = entry.inFlight.putIfAbsent(request.key, created)
		if (existing != null) return existing.await()

		renderScope.launch {
			try {
				val outcome = runCatching { renderSynchronously(request) }.getOrElse { ArtMeshThumbOutcome.Empty }
				putCached(request.page, request.key, outcome)
				created.complete(outcome)
			} catch (t: Throwable) {
				created.complete(ArtMeshThumbOutcome.Empty)
			} finally {
				entry.inFlight.remove(request.key, created)
			}
		}
		return created.await()
	}

	/** Synchronous render entry point for tests and background CPU fallback (zero 64MB full-page copy). */
	internal fun renderSynchronously(request: Request): ArtMeshThumbOutcome {
		cachedExact(request)?.let { return it }
		val mesh = request.drawable.mesh ?: return ArtMeshThumbOutcome.Empty
		if (mesh.uvs.isEmpty() || mesh.vertexCount == 0) return ArtMeshThumbOutcome.Empty

		val pageImage = request.page.image
		val pageW = pageImage.width.toFloat()
		val pageH = pageImage.height.toFloat()
		if (pageW <= 0f || pageH <= 0f) return ArtMeshThumbOutcome.Empty

		val worldPositions = puppetEntry(request.model.rig.puppet).restWorldPositions()[request.drawable.id]
		val outcome = extractTightUvSubCrop(pageImage, mesh)?.use { subCrop ->
			if (
				worldPositions != null &&
				worldPositions.size == mesh.positions.size &&
				mesh.indices.size >= 3
			) {
				renderMeshTriangles(mesh, worldPositions, subCrop, pageW, pageH, request.key.tier)
			} else {
				renderFallbackRegion(subCrop, request.key.tier)
			}
		} ?: ArtMeshThumbOutcome.Empty
		putCached(request.page, request.key, outcome)
		return outcome
	}

	internal fun clearForTesting() {
		GpuThumbnailService.clearForTesting()
		synchronized(lruLock) {
			lru.clear()
			lruBytes = 0L
		}
		synchronized(pageLock) { pageCache.clear() }
		synchronized(puppetLock) { puppetCache.clear() }
	}

	private fun puppetEntry(puppet: PuppetModel): PuppetEntry = synchronized(puppetLock) {
		puppetCache.getOrPut(puppet) { PuppetEntry(puppet) }
	}

	private fun pageEntry(page: AtlasPage): PageEntry = synchronized(pageLock) {
		pageCache.getOrPut(page) { PageEntry() }
	}

	private fun globalKey(page: AtlasPage, key: ThumbKey): GlobalKey =
		GlobalKey(System.identityHashCode(page), page.contentKey, java.lang.ref.WeakReference(page), key)

	private fun putCached(page: AtlasPage, key: ThumbKey, outcome: ArtMeshThumbOutcome) {
		val bytes = when (outcome) {
			is ArtMeshThumbOutcome.Ready -> outcome.image.width.toLong() * outcome.image.height.toLong() * 4L
			ArtMeshThumbOutcome.Empty -> 0L
		}
		val gk = globalKey(page, key)
		synchronized(lruLock) {
			// Evict stale entries whose AtlasPage was garbage collected.
			val iter = lru.entries.iterator()
			while (iter.hasNext()) {
				val e = iter.next()
				if (e.key.pageRef.get() == null) {
					lruBytes -= e.value.bytes
					iter.remove()
				}
			}
			lru.remove(gk)?.let { lruBytes -= it.bytes }
			lru[gk] = CacheSlot(outcome, bytes)
			lruBytes += bytes
			val evict = lru.entries.iterator()
			while (lruBytes > MAX_CACHE_BYTES && lru.size > 1 && evict.hasNext()) {
				val oldest = evict.next()
				lruBytes -= oldest.value.bytes
				evict.remove()
			}
		}
	}

	private fun resolvePage(model: RigPreviewModel, drawable: Drawable): AtlasPage? {
		val layerId = model.rig.layerIdByDrawableId[drawable.id.raw]
		val packed = layerId?.let { model.atlas.placementByLayerId[it] }
		val pageIndex = model.rig.pageByDrawableId[drawable.id.raw]
			?: drawable.texturePage.takeIf { it >= 0 }
			?: packed?.page
			?: return null
		return model.atlas.pages.getOrNull(pageIndex)
	}

	private fun canonicalFloatBits(v: Float): Int = if (v == 0f) 0 else v.toBits()

	private fun floatArrayContentHash(values: FloatArray): Int {
		var h = values.size
		for (v in values) {
			h = 31 * h + canonicalFloatBits(v)
		}
		return h
	}

	private fun computeMeshContentFingerprint(
		mesh: DrawableMesh,
		geometryGrid: io.github.psd2live.rig.model.KeyformGrid<io.github.psd2live.rig.model.MeshDeltaForm>?,
	): Long {
		var h = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
		fun mix(value: Int) {
			h = (h xor value.toLong()) * 0x100000001b3L
		}
		mix(mesh.positions.size)
		for (v in mesh.positions) mix(canonicalFloatBits(v))
		mix(mesh.uvs.size)
		for (v in mesh.uvs) mix(canonicalFloatBits(v))
		mix(mesh.indices.size)
		for (idx in mesh.indices) mix(idx)
		if (geometryGrid != null) {
			mix(geometryGrid.axes.size)
			for (axis in geometryGrid.axes) {
				mix(axis.parameterId.raw.hashCode())
				mix(floatArrayContentHash(axis.keys))
			}
			mix(geometryGrid.cells.size)
			for (cell in geometryGrid.cells) {
				mix(cell.coordinate.contentHashCode())
				mix(floatArrayContentHash(cell.form.positionDeltas))
			}
		}
		return h
	}

	private fun renderMeshTriangles(
		mesh: DrawableMesh,
		worldPositions: FloatArray,
		subCrop: SubCropSkia,
		pageW: Float,
		pageH: Float,
		tier: Int,
	): ArtMeshThumbOutcome {
		var minX = Float.POSITIVE_INFINITY
		var maxX = Float.NEGATIVE_INFINITY
		var minY = Float.POSITIVE_INFINITY
		var maxY = Float.NEGATIVE_INFINITY
		val vertexCount = mesh.vertexCount
		for (idx in mesh.indices) {
			if (idx < 0 || idx >= vertexCount) continue
			val x = worldPositions[idx * 2]
			val y = worldPositions[idx * 2 + 1]
			if (!x.isFinite() || !y.isFinite()) continue
			if (x < minX) minX = x
			if (x > maxX) maxX = x
			if (y < minY) minY = y
			if (y > maxY) maxY = y
		}
		val spanX = maxX - minX
		val spanY = maxY - minY
		if (!spanX.isFinite() || !spanY.isFinite() || spanX <= 1e-4f || spanY <= 1e-4f) {
			return ArtMeshThumbOutcome.Empty
		}

		// Expand UV texel coordinates relative to the tight sub-crop origin (zero 64MB full-page copy).
		val validCount = mesh.indices.size
		val texCoords = FloatArray(validCount * 2)
		val offX = subCrop.offsetX.toFloat()
		val offY = subCrop.offsetY.toFloat()
		for (k in 0 until validCount) {
			val vIdx = mesh.indices[k].coerceIn(0, vertexCount - 1)
			texCoords[k * 2] = mesh.uvs[vIdx * 2] * pageW - offX
			texCoords[k * 2 + 1] = mesh.uvs[vIdx * 2 + 1] * pageH - offY
		}

		fun rasterizeWorldRect(rx0: Float, rx1: Float, ry0: Float, ry1: Float, targetSide: Int): SkiaBitmap? {
			val wSpan = (rx1 - rx0).coerceAtLeast(1e-4f)
			val hSpan = (ry1 - ry0).coerceAtLeast(1e-4f)
			val scale = targetSide.toFloat() / maxOf(wSpan, hSpan)
			val outW = (wSpan * scale).roundToInt().coerceIn(1, targetSide)
			val outH = (hSpan * scale).roundToInt().coerceIn(1, targetSide)
			val screenPositions = FloatArray(validCount * 2)
			for (k in 0 until validCount) {
				val vIdx = mesh.indices[k].coerceIn(0, vertexCount - 1)
				screenPositions[k * 2] = (worldPositions[vIdx * 2] - rx0) * scale
				// World space is Y-up (see CanvasViewport.yFromWorld); Skia bitmap is Y-down.
				screenPositions[k * 2 + 1] = (ry1 - worldPositions[vIdx * 2 + 1]) * scale
			}
			val bitmap = SkiaBitmap()
			bitmap.allocPixels(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
			SkiaCanvas(bitmap).use { canvas ->
				canvas.clear(0)
				SkiaPaint().use { paint ->
					paint.isAntiAlias = true
					paint.shader = subCrop.shader
					canvas.drawVertices(
						VertexMode.TRIANGLES,
						screenPositions,
						null,
						texCoords,
						null,
						BlendMode.MODULATE,
						paint,
					)
				}
			}
			return bitmap
		}

		var pass1 = rasterizeWorldRect(minX, maxX, minY, maxY, tier) ?: return ArtMeshThumbOutcome.Empty
		var pixels = pass1.readPixels() ?: run {
			pass1.close()
			return ArtMeshThumbOutcome.Empty
		}
		var bounds = findOpaqueBounds(pixels, pass1.width, pass1.height)
		// If a tiny thin stroke missed at tier 32, probe once at 64 before declaring empty.
		if (bounds == null && tier < 64) {
			pass1.close()
			pass1 = rasterizeWorldRect(minX, maxX, minY, maxY, 64) ?: return ArtMeshThumbOutcome.Empty
			pixels = pass1.readPixels() ?: run {
				pass1.close()
				return ArtMeshThumbOutcome.Empty
			}
			bounds = findOpaqueBounds(pixels, pass1.width, pass1.height)
		}
		if (bounds == null) {
			pass1.close()
			return ArtMeshThumbOutcome.Empty
		}

		val opaqueW = bounds.right - bounds.left + 1
		val opaqueH = bounds.bottom - bounds.top + 1
		val sparse = (opaqueW < pass1.width || opaqueH < pass1.height) &&
			maxOf(opaqueW, opaqueH) < (tier * 0.65f).roundToInt()

		if (sparse) {
			// Re-render zoomed into the opaque sub-rect so sparse meshes (e.g. small eye highlights on
			// large quads) render at full DPI sharpness instead of upscaling a tiny crop.
			val pad = 1f
			val u0 = ((bounds.left - pad) / pass1.width.toFloat()).coerceIn(0f, 1f)
			val u1 = ((bounds.right + 1f + pad) / pass1.width.toFloat()).coerceIn(u0, 1f)
			val v0 = ((bounds.top - pad) / pass1.height.toFloat()).coerceIn(0f, 1f)
			val v1 = ((bounds.bottom + 1f + pad) / pass1.height.toFloat()).coerceIn(v0, 1f)
			val subX0 = minX + u0 * spanX
			val subX1 = minX + u1 * spanX
			// Note Y-up: top of bitmap (v0) corresponds to maxY, bottom (v1) corresponds to minY.
			val subY1 = maxY - v0 * spanY
			val subY0 = maxY - v1 * spanY
			pass1.close()
			val pass2 = rasterizeWorldRect(subX0, subX1, subY0, subY1, tier) ?: return ArtMeshThumbOutcome.Empty
			return finalizeTrimmed(pass2)
		}

		return finalizeTrimmed(pass1, pixels, bounds)
	}

	private fun renderFallbackRegion(
		subCrop: SubCropSkia,
		tier: Int,
	): ArtMeshThumbOutcome {
		val srcW = subCrop.image.width
		val srcH = subCrop.image.height
		if (srcW <= 0 || srcH <= 0) return ArtMeshThumbOutcome.Empty

		val scale = minOf(1f, tier.toFloat() / maxOf(srcW, srcH))
		val outW = (srcW * scale).roundToInt().coerceIn(1, tier)
		val outH = (srcH * scale).roundToInt().coerceIn(1, tier)
		val bitmap = SkiaBitmap()
		bitmap.allocPixels(ImageInfo(outW, outH, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
		SkiaCanvas(bitmap).use { canvas ->
			canvas.clear(0)
			SkiaPaint().use { paint ->
				paint.isAntiAlias = true
				canvas.drawImageRect(
					subCrop.image,
					SkiaRect.makeWH(srcW.toFloat(), srcH.toFloat()),
					SkiaRect.makeWH(outW.toFloat(), outH.toFloat()),
					FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR),
					paint,
					true,
				)
			}
		}
		return finalizeTrimmed(bitmap)
	}

	private data class PixelBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

	private fun findOpaqueBounds(rgba: ByteArray, width: Int, height: Int): PixelBounds? {
		var left = width
		var top = height
		var right = -1
		var bottom = -1
		var anyLeft = width
		var anyTop = height
		var anyRight = -1
		var anyBottom = -1
		for (y in 0 until height) {
			val rowOffset = y * width * 4
			for (x in 0 until width) {
				val a = rgba[rowOffset + x * 4 + 3].toInt() and 0xFF
				if (a > 0) {
					if (x < anyLeft) anyLeft = x
					if (x > anyRight) anyRight = x
					if (y < anyTop) anyTop = y
					if (y > anyBottom) anyBottom = y
					if (a > ALPHA_TRIM_THRESHOLD) {
						if (x < left) left = x
						if (x > right) right = x
						if (y < top) top = y
						if (y > bottom) bottom = y
					}
				}
			}
		}
		return when {
			right >= left && bottom >= top -> PixelBounds(left, top, right, bottom)
			anyRight >= anyLeft && anyBottom >= anyTop -> PixelBounds(anyLeft, anyTop, anyRight, anyBottom)
			else -> null
		}
	}

	private fun finalizeTrimmed(
		bitmap: SkiaBitmap,
		preReadPixels: ByteArray? = null,
		precomputedBounds: PixelBounds? = null,
	): ArtMeshThumbOutcome {
		val pixels = preReadPixels ?: bitmap.readPixels() ?: run {
			bitmap.close()
			return ArtMeshThumbOutcome.Empty
		}
		val bounds = precomputedBounds ?: findOpaqueBounds(pixels, bitmap.width, bitmap.height) ?: run {
			bitmap.close()
			return ArtMeshThumbOutcome.Empty
		}
		val cropW = bounds.right - bounds.left + 1
		val cropH = bounds.bottom - bounds.top + 1
		if (cropW == bitmap.width && cropH == bitmap.height) {
			bitmap.setImmutable()
			return ArtMeshThumbOutcome.Ready(bitmap.asComposeImageBitmap())
		}
		val cropped = ByteArray(cropW * cropH * 4)
		val stride = bitmap.width * 4
		val rowBytes = cropW * 4
		val srcXBytes = bounds.left * 4
		for (row in 0 until cropH) {
			System.arraycopy(pixels, (bounds.top + row) * stride + srcXBytes, cropped, row * rowBytes, rowBytes)
		}
		bitmap.close()
		val out = SkiaBitmap().apply {
			allocPixels(ImageInfo(cropW, cropH, ColorType.RGBA_8888, ColorAlphaType.PREMUL))
			installPixels(cropped)
			setImmutable()
		}
		return ArtMeshThumbOutcome.Ready(out.asComposeImageBitmap())
	}
}
