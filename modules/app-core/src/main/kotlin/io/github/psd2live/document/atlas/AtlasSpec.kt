/** Authoritative texture atlas mode, packing configuration, island placements, and layout state. */
package io.github.psd2live.document.atlas

import io.github.psd2live.document.asset.AssetId

/** Authoritative operating mode of the texture atlas. */
enum class AtlasMode {
	/** Read-only external pages (e.g. freshly imported CMO3 before user takes over packing). */
	EXTERNAL,

	/** Automatic compact repacking via the single unified hollow-aware engine whenever effective silhouettes change. */
	AUTO,

	/** User-controlled layout: NEVER shuffles existing island placements unless explicitly requested. */
	MANUAL,
}

/** Allowed island rotation strategy during packing. */
enum class AtlasRotationMode {
	/** Upright 0° only. */
	NONE,

	/** Default: lossless 0° / 90° orthogonal rotation (exact pixel copy/transpose, zero resampling blur). */
	ORTHOGONAL_90,

	/** Opt-in: Convex Hull + Rotating Calipers OBB free-angle rotation for maximal area compactness. */
	FREE_ANGLE,
}

/**
 * Single authoritative configuration for the unified hollow-aware atlas packing engine.
 */
data class AtlasPackConfig(
	val pageSize: Int = 4096,
	val maxPages: Int = 8,
	/** Controllable safety margin around every ArtMesh island in texture pixels (0..32, default 2px). */
	val safetyMarginPx: Int = DEFAULT_SAFETY_MARGIN_PX,
	/** Extrude RGB from opaque edges into transparent safety-ring pixels to eliminate AA halo bleeding. */
	val bleedEdgeColors: Boolean = true,
	/** Rotation policy: default lossless 90°, opt-in free-angle OBB. */
	val rotationMode: AtlasRotationMode = AtlasRotationMode.ORTHOGONAL_90,
	/** Blender-style collapse of empty/transparent UVs (1x1) and uniform solid-color islands (shared swatch). */
	val compressUniformRegions: Boolean = true,
	/** Allow smaller islands to nest cleanly inside hollow interior cavities of larger ArtMeshes. */
	val allowHollowNesting: Boolean = true,
	/**
	 * Cubism-aware adaptive page sizing: automatically selects the smallest Cubism power-of-two page tier(s)
	 * (`256..pageSize`) and page count (`1..maxPages`) at full resolution and shrinks the tail page tightly.
	 * When false, every page uses fixed `pageSize × pageSize` dimensions.
	 */
	val shrinkTailPage: Boolean = true,
	/** Internal collision grid granularity in pixels (4px gives 128 KB L2-resident bitmask on 4096x4096). */
	val cellSizePx: Int = DEFAULT_CELL_SIZE_PX,
) {
	init {
		require(pageSize in MIN_PAGE_SIZE..MAX_PAGE_SIZE && (pageSize and (pageSize - 1)) == 0) {
			"pageSize must be a power of two in $MIN_PAGE_SIZE..$MAX_PAGE_SIZE: $pageSize"
		}
		require(maxPages in 1..MAX_PAGES_LIMIT) { "maxPages must be in 1..$MAX_PAGES_LIMIT: $maxPages" }
		require(safetyMarginPx in 0..MAX_SAFETY_MARGIN_PX) { "safetyMarginPx must be in 0..$MAX_SAFETY_MARGIN_PX: $safetyMarginPx" }
		require(cellSizePx in 1..16) { "cellSizePx must be in 1..16: $cellSizePx" }
	}

	companion object {
		const val MIN_PAGE_SIZE = 256
		const val MAX_PAGE_SIZE = 16384
		const val MAX_PAGES_LIMIT = 64
		const val DEFAULT_SAFETY_MARGIN_PX = 2
		const val MAX_SAFETY_MARGIN_PX = 32
		const val DEFAULT_CELL_SIZE_PX = 4

		/** Derives a valid [AtlasPackConfig] from scalar `atlasSize` and `texturePadding` settings. */
		fun fromLegacyScalars(
			rawPageSize: Int = 4096,
			rawSafetyMarginPx: Int = DEFAULT_SAFETY_MARGIN_PX,
		): AtlasPackConfig {
			val pageSize = generateSequence(MIN_PAGE_SIZE) { it * 2 }
				.firstOrNull { it >= rawPageSize || it >= MAX_PAGE_SIZE }
				?: MAX_PAGE_SIZE
			return AtlasPackConfig(
				pageSize = pageSize.coerceIn(MIN_PAGE_SIZE, MAX_PAGE_SIZE),
				safetyMarginPx = rawSafetyMarginPx.coerceIn(0, MAX_SAFETY_MARGIN_PX),
			)
		}
	}
}

/** Per-island density, lock, and shape override. */
data class AtlasIslandOverride(
	val density: Float = 1f,
	val locked: Boolean = false,
	val shaped: Boolean? = null,
) {
	init {
		require(density.isFinite() && density in 0.0625f..16f) { "Island density must be in 0.0625..16: $density" }
	}

	val isDefault: Boolean get() = density == 1f && !locked && shaped == null
}

/** Classification of a packed UV island. */
enum class AtlasIslandKind {
	/** Standard full-resolution textured UV island. */
	NORMAL,

	/** Blender-style collapsed 1x1 transparent dot for empty / fully transparent ArtMeshes. */
	EMPTY_COLLAPSED,

	/** Blender-style collapsed `(1 + 2 * safetyMarginPx)^2` shared swatch for uniform solid-color regions. */
	SOLID_COLLAPSED,
}

/** Pure geometric placement of one UV island on an atlas page (zero pixel bytes, zero Base64 footprints). */
data class AtlasIslandPlacement(
	val islandId: String,
	val assetId: AssetId,
	val meshIds: List<String>,
	val page: Int,
	/** Top-left pixel X of the island's core (unpadded) rotated bounding box on [page]. */
	val x: Int,
	/** Top-left pixel Y of the island's core (unpadded) rotated bounding box on [page]. */
	val y: Int,
	/** Width in texture pixels of the core rotated bounding box. */
	val width: Int,
	/** Height in texture pixels of the core rotated bounding box. */
	val height: Int,
	/** Source crop origin X inside the asset pixel grid. */
	val sourceX: Int,
	/** Source crop origin Y inside the asset pixel grid. */
	val sourceY: Int,
	/** Source crop width inside the asset pixel grid. */
	val sourceWidth: Int,
	/** Source crop height inside the asset pixel grid. */
	val sourceHeight: Int,
	/** Texture pixels per source asset pixel along the unrotated X axis. */
	val scaleX: Float,
	/** Texture pixels per source asset pixel along the unrotated Y axis. */
	val scaleY: Float,
	/** Clockwise rotation in degrees applied around the island's center (`0`, `90`, or OBB free angle). */
	val rotationDeg: Float = 0f,
	val kind: AtlasIslandKind = AtlasIslandKind.NORMAL,
	/** Packed straight RGBA (`0xRRGGBBAA`) when [kind] is [AtlasIslandKind.SOLID_COLLAPSED]. */
	val collapsedRgba: Int = 0,
	val safetyMarginPx: Int = AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX,
	/**
	 * Center offset `((minX + maxX) / 2, (minY + maxY) / 2)` of the tight rotated polygon bounding box relative
	 * to the rotated source crop center. Always `0f` for orthogonal `0°/90°/-90°/180°` placements, and preserves
	 * asymmetric polygons in `FREE_ANGLE` mode so zero vertices clip or project outside `[x..x+width, y..y+height]`.
	 */
	val rotatedOffsetX: Float = 0f,
	val rotatedOffsetY: Float = 0f,
	/** True when packed using mesh triangle footprint (`shape="mesh"`), false for bounding-rect (`shape="rect"`). */
	val shaped: Boolean = true,
) {
	/**
	 * Projects an asset pixel coordinate `(assetX, assetY)` into page pixel coordinates `(pageX, pageY)`.
	 * For collapsed islands, maps every vertex to the center of the collapsed dot/swatch so bilinear sampling
	 * always lands strictly inside the uniform texel regardless of mip level.
	 */
	fun assetPixelToPagePixel(assetX: Float, assetY: Float): FloatArray {
		val out = FloatArray(2)
		assetPixelToPagePixel(assetX, assetY, out)
		return out
	}

	/** Allocation-free overload writing `(pageX, pageY)` into `out[0..1]`. */
	fun assetPixelToPagePixel(assetX: Float, assetY: Float, out: FloatArray) {
		if (kind == AtlasIslandKind.EMPTY_COLLAPSED || kind == AtlasIslandKind.SOLID_COLLAPSED) {
			out[0] = x + width * 0.5f
			out[1] = y + height * 0.5f
			return
		}
		val lx = (assetX.toDouble() - sourceX.toDouble()) * scaleX.toDouble()
		val ly = (assetY.toDouble() - sourceY.toDouble()) * scaleY.toDouble()
		val scaledW = sourceWidth.toDouble() * scaleX.toDouble()
		val scaledH = sourceHeight.toDouble() * scaleY.toDouble()
		val dx = lx - scaledW * 0.5
		val dy = ly - scaledH * 0.5
		val normDeg = normalizeAngleDeg(rotationDeg)
		val rx: Double
		val ry: Double
		when (normDeg) {
			0f -> {
				rx = dx; ry = dy
			}
			90f -> {
				rx = -dy; ry = dx
			}
			-90f -> {
				rx = dy; ry = -dx
			}
			180f -> {
				rx = -dx; ry = -dy
			}
			else -> {
				val rad = Math.toRadians(normDeg.toDouble())
				val c = kotlin.math.cos(rad)
				val s = kotlin.math.sin(rad)
				rx = dx * c - dy * s
				ry = dx * s + dy * c
			}
		}
		out[0] = (x.toDouble() + width.toDouble() * 0.5 + rx - rotatedOffsetX.toDouble()).toFloat()
		out[1] = (y.toDouble() + height.toDouble() * 0.5 + ry - rotatedOffsetY.toDouble()).toFloat()
	}

	/**
	 * Exact inverse of [assetPixelToPagePixel]: maps a page pixel coordinate `(pageX, pageY)` back to
	 * asset pixel coordinates `(assetX, assetY)`. For collapsed islands returns the center of the source crop.
	 */
	fun pagePixelToAssetPixel(pageX: Float, pageY: Float): FloatArray {
		val out = FloatArray(2)
		pagePixelToAssetPixel(pageX, pageY, out)
		return out
	}

	/** Allocation-free inverse writing `(assetX, assetY)` into `out[0..1]`. */
	fun pagePixelToAssetPixel(pageX: Float, pageY: Float, out: FloatArray) {
		if (kind == AtlasIslandKind.EMPTY_COLLAPSED || kind == AtlasIslandKind.SOLID_COLLAPSED) {
			out[0] = sourceX + sourceWidth * 0.5f
			out[1] = sourceY + sourceHeight * 0.5f
			return
		}
		val rx = pageX.toDouble() - (x.toDouble() + width.toDouble() * 0.5) + rotatedOffsetX.toDouble()
		val ry = pageY.toDouble() - (y.toDouble() + height.toDouble() * 0.5) + rotatedOffsetY.toDouble()
		val normDeg = normalizeAngleDeg(rotationDeg)
		val dx: Double
		val dy: Double
		when (normDeg) {
			0f -> {
				dx = rx; dy = ry
			}
			90f -> {
				dx = ry; dy = -rx
			}
			-90f -> {
				dx = -ry; dy = rx
			}
			180f -> {
				dx = -rx; dy = -ry
			}
			else -> {
				val rad = Math.toRadians(normDeg.toDouble())
				val c = kotlin.math.cos(rad)
				val s = kotlin.math.sin(rad)
				dx = rx * c + ry * s
				dy = -rx * s + ry * c
			}
		}
		val sx = scaleX.toDouble()
		val sy = scaleY.toDouble()
		val scaledW = sourceWidth.toDouble() * sx
		val scaledH = sourceHeight.toDouble() * sy
		val invSx = if (kotlin.math.abs(sx) > 1e-8) 1.0 / sx else 0.0
		val invSy = if (kotlin.math.abs(sy) > 1e-8) 1.0 / sy else 0.0
		out[0] = (sourceX.toDouble() + (dx + scaledW * 0.5) * invSx).toFloat()
		out[1] = (sourceY.toDouble() + (dy + scaledH * 0.5) * invSy).toFloat()
	}

	companion object {
		fun normalizeAngleDeg(deg: Float): Float {
			if (!deg.isFinite()) return 0f
			var d = deg % 360f
			if (d <= -180f) d += 360f
			if (d > 180f) d -= 360f
			return when {
				kotlin.math.abs(d) < 1e-4f -> 0f
				kotlin.math.abs(d - 90f) < 1e-4f -> 90f
				kotlin.math.abs(d + 90f) < 1e-4f -> -90f
				kotlin.math.abs(kotlin.math.abs(d) - 180f) < 1e-4f -> 180f
				else -> d
			}
		}
	}
}

/** Dimension specification of one solved atlas page. */
data class AtlasPageSpec(
	val index: Int,
	val width: Int,
	val height: Int,
)

/** Targeted conflict notice when locked islands exceed page budget or collide in MANUAL mode. */
data class AtlasLockConflict(
	val islandId: String,
	val reason: String,
)

/** Pure geometric output of [io.github.psd2live.core.atlas.HollowBitmaskPacker]. */
data class AtlasLayoutPlan(
	val mode: AtlasMode,
	val config: AtlasPackConfig,
	val fit: Float,
	val pages: List<AtlasPageSpec>,
	val placements: Map<String, AtlasIslandPlacement>,
	val notices: List<String> = emptyList(),
	val lockedConflicts: List<AtlasLockConflict> = emptyList(),
) {
	/** Lookup placement for any ArtMesh ID (including shared or collapsed meshes). */
	private val placementByMeshId: Map<String, AtlasIslandPlacement> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		val map = LinkedHashMap<String, AtlasIslandPlacement>(placements.size * 2)
		for (p in placements.values) {
			for (mid in p.meshIds) map[mid] = p
		}
		map
	}

	fun placementForMesh(meshId: String): AtlasIslandPlacement? = placementByMeshId[meshId]

	companion object {
		val Empty = AtlasLayoutPlan(
			mode = AtlasMode.AUTO,
			config = AtlasPackConfig(),
			fit = 1f,
			pages = emptyList(),
			placements = emptyMap(),
		)
	}
}

/** Single authoritative atlas state on a document. */
data class AtlasState(
	val mode: AtlasMode = AtlasMode.AUTO,
	val config: AtlasPackConfig = AtlasPackConfig(),
	val overrides: Map<String, AtlasIslandOverride> = emptyMap(),
	val plan: AtlasLayoutPlan? = null,
)
