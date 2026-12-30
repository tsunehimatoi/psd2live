package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.inset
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
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.utils.toSkiaImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.VertexMode
import java.lang.ref.SoftReference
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
	var measuredPx by remember { mutableIntStateOf(0) }

	val requestedPx = if (size != null) {
		with(density) { (size - contentPadding * 2).coerceAtLeast(1.dp).toPx() }.roundToInt().coerceAtLeast(1)
	} else {
		val padPx = with(density) { (contentPadding * 2).toPx() }.roundToInt()
		(measuredPx - padPx).coerceAtLeast(0)
	}
	val tier = if (requestedPx > 0) ArtMeshThumbnailCache.tier(requestedPx) else 0

	val request = remember(model, drawable, tier) {
		if (model != null && drawable != null && tier > 0) {
			ArtMeshThumbnailCache.buildRequest(model, drawable, tier)
		} else {
			null
		}
	}

	val immediate = remember(request) {
		when {
			model == null || drawable == null -> ArtMeshThumbState.Empty
			tier == 0 -> ArtMeshThumbState.Loading
			request == null -> ArtMeshThumbState.Empty
			else -> ArtMeshThumbnailCache.peek(request)
		}
	}

	val thumbState by produceState(initialValue = immediate, key1 = request) {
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

	private class PageSkia(val image: SkiaImage, val shader: SkiaShader)

	private class PageEntry {
		private val skiaLock = Any()
		@Volatile
		private var skiaRef: SoftReference<PageSkia>? = null
		val inFlight = ConcurrentHashMap<ThumbKey, CompletableDeferred<ArtMeshThumbOutcome>>()

		fun getOrCreateSkia(page: AtlasPage): PageSkia {
			skiaRef?.get()?.let { return it }
			synchronized(skiaLock) {
				skiaRef?.get()?.let { return it }
				val image = page.image.toSkiaImage()
				val sampling = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)
				val shader = image.makeShader(
					org.jetbrains.skia.FilterTileMode.CLAMP,
					org.jetbrains.skia.FilterTileMode.CLAMP,
					sampling,
					null,
				)
				return PageSkia(image, shader).also { skiaRef = SoftReference(it) }
			}
		}
	}

	private class PuppetEntry(private val puppet: PuppetModel) {
		val drawableById: Map<String, Drawable> by lazy(LazyThreadSafetyMode.PUBLICATION) {
			puppet.drawables.associateBy { it.id.raw }
		}
		private val deformerById: Map<DeformerId, Deformer> by lazy(LazyThreadSafetyMode.PUBLICATION) {
			puppet.deformers.associateBy { it.id }
		}
		private val chainSigCache = ConcurrentHashMap<DeformerId, Int>()
		private val restLock = Any()
		@Volatile
		private var restPositions: Map<DrawableId, FloatArray>? = null

		fun deformerChainSignature(parentId: DeformerId?): Int {
			if (parentId == null) return 0
			chainSigCache[parentId]?.let { return it }
			var sig = 1
			var cur: DeformerId? = parentId
			var hops = 0
			while (cur != null && hops < 64) {
				val def = deformerById[cur] ?: break
				sig = sig * 31 + System.identityHashCode(def)
				cur = def.parent
				hops++
			}
			chainSigCache[parentId] = sig
			return sig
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

	fun buildRequest(model: RigPreviewModel, drawable: Drawable, tier: Int): Request? {
		val mesh = drawable.mesh ?: return null
		if (mesh.uvs.isEmpty() || mesh.vertexCount == 0) return null
		val page = resolvePage(model, drawable) ?: return null
		val pEntry = puppetEntry(model.rig.puppet)
		val base = BaseKey(
			drawableId = drawable.id.raw,
			meshFingerprint = meshFingerprint(mesh),
			deformerChainSignature = pEntry.deformerChainSignature(drawable.parentDeformerId),
		)
		return Request(model, drawable, page, ThumbKey(base, tier))
	}

	fun cachedExact(request: Request): ArtMeshThumbOutcome? {
		val gk = globalKey(request.page, request.key)
		synchronized(lruLock) { lru[gk]?.outcome }?.let { return it }
		return null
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

	/** Synchronous render entry point for tests and background workers. */
	internal fun renderSynchronously(request: Request): ArtMeshThumbOutcome {
		cachedExact(request)?.let { return it }
		val mesh = request.drawable.mesh ?: return ArtMeshThumbOutcome.Empty
		if (mesh.uvs.isEmpty() || mesh.vertexCount == 0) return ArtMeshThumbOutcome.Empty

		val pEntry = pageEntry(request.page)
		val pageSkia = pEntry.getOrCreateSkia(request.page)
		val pageW = pageSkia.image.width.toFloat()
		val pageH = pageSkia.image.height.toFloat()
		if (pageW <= 0f || pageH <= 0f) return ArtMeshThumbOutcome.Empty

		val worldPositions = puppetEntry(request.model.rig.puppet).restWorldPositions()[request.drawable.id]
		val outcome = if (
			worldPositions != null &&
			worldPositions.size == mesh.positions.size &&
			mesh.indices.size >= 3
		) {
			renderMeshTriangles(mesh, worldPositions, pageSkia, pageW, pageH, request.key.tier)
		} else {
			renderFallbackRegion(request.model, request.drawable, mesh, pageSkia, request.key.tier)
		}
		putCached(request.page, request.key, outcome)
		return outcome
	}

	internal fun clearForTesting() {
		synchronized(lruLock) {
			lru.clear()
			lruBytes = 0L
		}
		synchronized(pageLock) { pageCache.clear() }
		synchronized(puppetLock) { puppetCache.clear() }
	}

	internal fun cachedEntryCountForTesting(): Int = synchronized(lruLock) { lru.size }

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

	private fun meshFingerprint(mesh: DrawableMesh): Long {
		var h = System.identityHashCode(mesh).toLong()
		h = h * 31L + mesh.positions.size
		h = h * 31L + mesh.uvs.size
		h = h * 31L + mesh.indices.size
		if (mesh.positions.isNotEmpty()) {
			h = h * 31L + mesh.positions[0].toBits()
			h = h * 31L + mesh.positions[mesh.positions.size / 2].toBits()
			h = h * 31L + mesh.positions[mesh.positions.lastIndex].toBits()
		}
		if (mesh.uvs.isNotEmpty()) {
			h = h * 31L + mesh.uvs[0].toBits()
			h = h * 31L + mesh.uvs[mesh.uvs.lastIndex].toBits()
		}
		return h
	}

	private fun renderMeshTriangles(
		mesh: DrawableMesh,
		worldPositions: FloatArray,
		pageSkia: PageSkia,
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

		// Expand UV texel coordinates once (shared across pass 1 and optional sparse-trim pass 2).
		val validCount = mesh.indices.size
		val texCoords = FloatArray(validCount * 2)
		for (k in 0 until validCount) {
			val vIdx = mesh.indices[k].coerceIn(0, vertexCount - 1)
			texCoords[k * 2] = mesh.uvs[vIdx * 2] * pageW
			texCoords[k * 2 + 1] = mesh.uvs[vIdx * 2 + 1] * pageH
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
					paint.shader = pageSkia.shader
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
		model: RigPreviewModel,
		drawable: Drawable,
		mesh: DrawableMesh,
		pageSkia: PageSkia,
		tier: Int,
	): ArtMeshThumbOutcome {
		val pageW = pageSkia.image.width
		val pageH = pageSkia.image.height
		val layerId = model.rig.layerIdByDrawableId[drawable.id.raw]
		val placement = layerId?.let { model.atlas.placementByLayerId[it] }?.takeIf { it.rotation == 0f }
		var uMin = Float.POSITIVE_INFINITY
		var uMax = Float.NEGATIVE_INFINITY
		var vMin = Float.POSITIVE_INFINITY
		var vMax = Float.NEGATIVE_INFINITY
		var i = 0
		while (i + 1 < mesh.uvs.size) {
			val u = mesh.uvs[i]
			val v = mesh.uvs[i + 1]
			if (u < uMin) uMin = u
			if (u > uMax) uMax = u
			if (v < vMin) vMin = v
			if (v > vMax) vMax = v
			i += 2
		}
		val left = (placement?.x ?: floor(uMin * pageW).toInt()).coerceIn(0, pageW)
		val top = (placement?.y ?: floor(vMin * pageH).toInt()).coerceIn(0, pageH)
		val right = (placement?.let { it.x + it.width } ?: ceil(uMax * pageW).toInt()).coerceIn(left, pageW)
		val bottom = (placement?.let { it.y + it.height } ?: ceil(vMax * pageH).toInt()).coerceIn(top, pageH)
		val srcW = right - left
		val srcH = bottom - top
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
					pageSkia.image,
					SkiaRect.makeXYWH(left.toFloat(), top.toFloat(), srcW.toFloat(), srcH.toFloat()),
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
