package io.github.psd2live.document.asset

import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.art.LayerRaster
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat

/** Stable identifier of one unique image or vector asset in [AssetPool]. */
@JvmInline
value class AssetId(val raw: String)

/** Whether an asset is natively pixel-based or rendered from an editable vector drawing. */
enum class AssetKind {
	BITMAP,
	VECTOR,
}

/**
 * Transparent origin of every image asset in [AssetPool].
 * Every image in a project (including imported CMO3 pages and modifier-derived textures) carries an explicit
 * origin and is surfaced visibly in the Asset Library rather than hidden in black-box pixel pools.
 */
enum class AssetOrigin {
	USER_IMPORT,
	PSD_LAYER,
	CMO3_LAYER,
	PAINTED,
	MODIFIER_DERIVED,
	HD_VECTOR,
}

/**
 * Immutable pixel payload backing an [ImageAsset].
 *
 * Implementations may hold already-decoded straight RGBA8888 pixels ([DirectRasterPixelData]) or lazily
 * decoded encoded PNG bytes ([EncodedPngPixelData]) so multi-page external imports (e.g. unpacked CMO3 files)
 * never eagerly decode every page on open.
 */
interface AssetPixelData {
	val width: Int
	val height: Int
	/** Canonical content SHA-256 of straight RGBA8888 pixels (`"RGBA" + width + height + rgba`). */
	val sha256: String
	val hasDecodedRaster: Boolean
	/** True when [sha256] is available without triggering a lazy PNG decode. */
	val hasCanonicalSha256: Boolean get() = hasDecodedRaster
	/** Returns the canonical RGBA SHA-256 if already known without decoding, else null. */
	val canonicalSha256OrNull: String? get() = if (hasCanonicalSha256) sha256 else null
	fun decodeRaster(): LayerRaster
	fun encodedPngOrNull(): ByteArray?

	/** Structural identity check used by O(1) structural-sharing comparisons without deep array scans. */
	fun samePixelsAs(other: AssetPixelData): Boolean =
		this === other || (width == other.width && height == other.height && sha256 == other.sha256)
}

/** Already-decoded straight RGBA8888 pixel buffer with lazily computed SHA-256 content digest. */
class DirectRasterPixelData(
	val raster: LayerRaster,
	precomputedSha256: String? = null,
) : AssetPixelData {
	init {
		require(raster.width > 0 && raster.height > 0) {
			"Asset raster dimensions must be positive: ${raster.width}x${raster.height}"
		}
		require(raster.rgba.size.toLong() == raster.width.toLong() * raster.height * 4L) {
			"Asset raster byte length ${raster.rgba.size} does not match ${raster.width}x${raster.height}x4"
		}
	}

	override val width: Int get() = raster.width
	override val height: Int get() = raster.height
	override val hasDecodedRaster: Boolean get() = true
	override val hasCanonicalSha256: Boolean get() = true

	override val sha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
		precomputedSha256 ?: AssetPixelDigests.sha256Rgba(raster.width, raster.height, raster.rgba)
	}

	override val canonicalSha256OrNull: String get() = sha256

	override fun decodeRaster(): LayerRaster = raster
	override fun encodedPngOrNull(): ByteArray? = null

	override fun equals(other: Any?): Boolean = other is AssetPixelData && samePixelsAs(other)
	override fun hashCode(): Int = 31 * width + height
}

/**
 * Bounded byte-budgeted LRU cache keeping recently decoded [EncodedPngPixelData] rasters strongly resident
 * (avoiding `SoftReference` GC thrashing loops on active images) while capping total decoded heap memory.
 */
object DecodedRasterCache {
	class Entry(val raster: LayerRaster, val canonicalSha256: String)

	private val MAX_BYTES: Long = (Runtime.getRuntime().maxMemory() / 6L)
		.coerceIn(128L * 1024L * 1024L, 512L * 1024L * 1024L)
	private val lock = Any()
	private val entries = LinkedHashMap<String, Entry>(32, 0.75f, true)
	private var currentBytes: Long = 0L

	fun get(key: String): Entry? = synchronized(lock) { entries[key] }

	fun put(key: String, raster: LayerRaster, canonicalSha256: String) {
		val cost = raster.rgba.size.toLong()
		if (cost > MAX_BYTES) return
		synchronized(lock) {
			entries.remove(key)?.let { currentBytes -= it.raster.rgba.size.toLong() }
			entries[key] = Entry(raster, canonicalSha256)
			currentBytes += cost
			val it = entries.entries.iterator()
			while (currentBytes > MAX_BYTES && it.hasNext()) {
				val eldest = it.next()
				currentBytes -= eldest.value.raster.rgba.size.toLong()
				it.remove()
			}
		}
	}

	fun clear() = synchronized(lock) {
		entries.clear()
		currentBytes = 0L
	}
}

/**
 * Lazily decoded PNG payload whose dimensions come directly from the 24-byte PNG IHDR header.
 * Keeps multi-page imported assets transparent in [AssetPool] without decoding pixels until actually read.
 *
 * [sha256] ALWAYS produces the exact same canonical RGBA8888 content digest as [DirectRasterPixelData].
 * Pass [canonicalSha256] (persisted by the project codec on save) so SHA-256 deduplication matches
 * without decoding the PNG; when absent, [sha256] lazily decodes and caches the canonical RGBA digest.
 */
class EncodedPngPixelData(
	private val pngBytes: ByteArray,
	private val decoder: (ByteArray) -> LayerRaster,
	canonicalSha256: String? = null,
) : AssetPixelData {
	override val width: Int
	override val height: Int

	@Volatile
	private var cachedCanonicalSha256: String? = canonicalSha256

	@Volatile
	private var decodedOnThisInstance: Boolean = false

	init {
		val (w, h) = readPngDimensions(pngBytes)
		width = w
		height = h
	}

	override val hasDecodedRaster: Boolean
		get() = decodedOnThisInstance

	override val hasCanonicalSha256: Boolean
		get() = cachedCanonicalSha256 != null

	override val canonicalSha256OrNull: String?
		get() = cachedCanonicalSha256

	/** Content hash of the raw encoded PNG byte stream (does not decode pixels). */
	val pngSha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
		AssetPixelDigests.sha256EncodedPng(pngBytes)
	}

	override val sha256: String
		get() {
			cachedCanonicalSha256?.let { return it }
			val decoded = decodeRaster()
			val digest = AssetPixelDigests.sha256Rgba(decoded.width, decoded.height, decoded.rgba)
			cachedCanonicalSha256 = digest
			return digest
		}

	override fun decodeRaster(): LayerRaster {
		decodedOnThisInstance = true
		val key = pngSha256
		DecodedRasterCache.get(key)?.let { cached ->
			if (cachedCanonicalSha256 == null) {
				cachedCanonicalSha256 = cached.canonicalSha256
			}
			return cached.raster
		}
		val decoded = decoder(pngBytes)
		require(decoded.width == width && decoded.height == height) {
			"Decoded PNG dimensions ${decoded.width}x${decoded.height} do not match header ${width}x${height}"
		}
		val canonical = cachedCanonicalSha256
			?: AssetPixelDigests.sha256Rgba(decoded.width, decoded.height, decoded.rgba)
		cachedCanonicalSha256 = canonical
		DecodedRasterCache.put(key, decoded, canonical)
		return decoded
	}

	override fun encodedPngOrNull(): ByteArray = pngBytes

	override fun samePixelsAs(other: AssetPixelData): Boolean {
		if (this === other) return true
		if (width != other.width || height != other.height) return false
		if (other is EncodedPngPixelData && cachedCanonicalSha256 == null && other.cachedCanonicalSha256 == null) {
			if (pngBytes.contentEquals(other.pngBytes)) return true
		}
		return sha256 == other.sha256
	}

	override fun equals(other: Any?): Boolean = other is AssetPixelData && samePixelsAs(other)
	override fun hashCode(): Int = 31 * width + height

	companion object {
		private val PNG_SIGNATURE = byteArrayOf(
			0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
		)

		fun readPngDimensions(bytes: ByteArray): Pair<Int, Int> {
			require(bytes.size >= 24) { "Encoded PNG is too short: ${bytes.size} bytes" }
			for (i in PNG_SIGNATURE.indices) {
				require(bytes[i] == PNG_SIGNATURE[i]) { "Invalid PNG signature" }
			}
			require(bytes[12] == 'I'.code.toByte() && bytes[13] == 'H'.code.toByte() &&
				bytes[14] == 'D'.code.toByte() && bytes[15] == 'R'.code.toByte()) {
				"PNG missing leading IHDR chunk"
			}
			val buf = ByteBuffer.wrap(bytes)
			val w = buf.getInt(16)
			val h = buf.getInt(20)
			require(w > 0 && h > 0) { "PNG has non-positive dimensions: ${w}x${h}" }
			return w to h
		}
	}
}

/** Deterministic SHA-256 helpers shared by [AssetPixelData] implementations. */
object AssetPixelDigests {
	private val hex = HexFormat.of()

	fun sha256Rgba(width: Int, height: Int, rgba: ByteArray): String {
		val md = MessageDigest.getInstance("SHA-256")
		val header = ByteBuffer.allocate(12).put("RGBA".toByteArray(Charsets.US_ASCII)).putInt(width).putInt(height).array()
		md.update(header)
		md.update(rgba)
		return hex.formatHex(md.digest())
	}

	fun sha256EncodedPng(pngBytes: ByteArray): String {
		val md = MessageDigest.getInstance("SHA-256")
		md.update("PNG0".toByteArray(Charsets.US_ASCII))
		md.update(pngBytes)
		return hex.formatHex(md.digest())
	}
}

/** Organizational folder inside [AssetPool]. */
data class AssetFolder(
	val id: String,
	val name: String,
	val parentId: String?,
	val tags: Set<String> = emptySet(),
	val origin: String = "",
	val systemReadOnly: Boolean = false,
)

/**
 * Single authoritative image or vector asset in a project.
 *
 * Canvas layers, reference images, and ArtMeshes reference this asset solely by [id] rather than owning
 * duplicated pixel buffers.
 */
data class ImageAsset(
	val id: AssetId,
	val name: String,
	val folderId: String?,
	val kind: AssetKind,
	val origin: AssetOrigin,
	val pixels: AssetPixelData,
	val svg: String? = null,
	val hdOriginal: AssetPixelData? = null,
	val hdOriginalAssetId: AssetId? = null,
	val defaultPlacement: LayerCanvasRect? = null,
	val placementWidth: Int = 0,
	val placementHeight: Int = 0,
	val tags: Set<String> = emptySet(),
	val sourceUri: String = "",
	val opacity: Float = 1f,
	val visible: Boolean = true,
	val defaultReference: Boolean = false,
	/** True only for transient runtime-projected preview textures (never persisted or stripped from durable assets). */
	val ephemeralPreview: Boolean = false,
) {
	init {
		require(id.raw.isNotEmpty()) { "AssetId must not be empty" }
		require(kind != AssetKind.VECTOR || svg != null) { "A vector asset must retain its SVG source" }
	}

	/** Convenience accessor to the decoded RGBA8888 pixels. */
	val raster: LayerRaster get() = pixels.decodeRaster()
	val width: Int get() = pixels.width
	val height: Int get() = pixels.height
	val isReadOnly: Boolean get() = origin == AssetOrigin.MODIFIER_DERIVED
}

/**
 * The single authoritative pool of all images and vector drawings in a workspace document.
 *
 * Immutable and structurally shared across history commits: mutating one asset replaces only that entry
 * while every untouched [ImageAsset] keeps its exact object identity.
 */
data class AssetPool(
	val folders: List<AssetFolder> = emptyList(),
	val assets: List<ImageAsset> = emptyList(),
) {
	private val folderById: Map<String, AssetFolder> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		folders.associateBy { it.id }
	}
	private val assetById: Map<AssetId, ImageAsset> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		assets.associateBy { it.id }
	}

	val isEmpty: Boolean get() = folders.isEmpty() && assets.isEmpty()

	fun folder(id: String): AssetFolder? = folderById[id]
	fun asset(id: AssetId): ImageAsset? = assetById[id]
	fun asset(rawId: String): ImageAsset? = assetById[AssetId(rawId)]
	fun require(id: AssetId): ImageAsset = assetById[id] ?: throw IllegalArgumentException("Asset not found: ${id.raw}")

	/**
	 * Returns the first existing asset of [kind] with identical canonical RGBA content digest [sha256],
	 * for SHA-256 deduplication across decoded rasters and lazily encoded PNGs.
	 *
	 * Checks already-hashed assets first and filters by optional [width]/[height] so unrelated lazy PNG pages
	 * (e.g. unpacked CMO3 sheets) are never eagerly decoded during deduplication.
	 */
	fun findByContentHash(
		sha256: String,
		kind: AssetKind = AssetKind.BITMAP,
		width: Int? = null,
		height: Int? = null,
		includeReadOnly: Boolean = false,
		includeEphemeralPreview: Boolean = false,
	): ImageAsset? {
		var pendingLazy: MutableList<ImageAsset>? = null
		for (asset in assets) {
			if (asset.kind != kind) continue
			if (!includeEphemeralPreview && asset.ephemeralPreview) continue
			if (!includeReadOnly && asset.isReadOnly) continue
			if (width != null && asset.width != width) continue
			if (height != null && asset.height != height) continue
			if (asset.pixels.hasCanonicalSha256) {
				if (asset.pixels.sha256 == sha256) return asset
			} else {
				if (pendingLazy == null) pendingLazy = ArrayList()
				pendingLazy.add(asset)
			}
		}
		if (pendingLazy != null) {
			for (asset in pendingLazy) {
				if (asset.pixels.sha256 == sha256) return asset
			}
		}
		return null
	}

	fun ancestry(folderId: String?): List<AssetFolder> =
		generateSequence(folderId?.let(::folder)) { it.parentId?.let(::folder) }.toList()

	fun subtree(folderId: String): Set<String> {
		val children = folders.groupBy { it.parentId }
		val out = LinkedHashSet<String>()
		fun visit(id: String) {
			if (out.add(id)) children[id]?.forEach { visit(it.id) }
		}
		visit(folderId)
		return out
	}

	fun path(folderId: String?): List<String> = ancestry(folderId).reversed().map { it.name }

	/** Appends [asset] or replaces the existing entry with the same [ImageAsset.id] in place. */
	fun putAsset(asset: ImageAsset): AssetPool {
		val index = assets.indexOfFirst { it.id == asset.id }
		val next = if (index < 0) assets + asset else assets.toMutableList().also { it[index] = asset }
		return copy(assets = next)
	}

	/** Inserts [asset] right after [afterId] (or appends at the end if [afterId] is null or absent). */
	fun insertAssetAfter(afterId: AssetId?, asset: ImageAsset): AssetPool {
		val existingIdx = assets.indexOfFirst { it.id == asset.id }
		if (existingIdx >= 0) return putAsset(asset)
		val at = afterId?.let { target -> assets.indexOfFirst { it.id == target } } ?: -1
		val next = assets.toMutableList()
		if (at >= 0) next.add(at + 1, asset) else next.add(asset)
		return copy(assets = next)
	}

	/** Transforms the existing asset [id] in place. */
	fun updateAsset(id: AssetId, transform: (ImageAsset) -> ImageAsset): AssetPool {
		val current = require(id)
		val updated = transform(current)
		return if (updated == current) this else putAsset(updated)
	}

	/** Replaces the pixel payload of [id] in place (preserving display order and metadata). */
	fun updatePixels(
		id: AssetId,
		nextPixels: AssetPixelData,
		origin: AssetOrigin? = null,
		clearVector: Boolean = true,
	): AssetPool {
		val current = require(id)
		val updated = current.copy(
			pixels = nextPixels,
			kind = if (clearVector) AssetKind.BITMAP else current.kind,
			svg = if (clearVector) null else current.svg,
			origin = origin ?: current.origin,
		)
		return if (updated == current) this else putAsset(updated)
	}

	fun removeAssets(ids: Set<AssetId>): AssetPool {
		if (ids.isEmpty() || assets.none { it.id in ids }) return this
		return copy(assets = assets.filterNot { it.id in ids })
	}

	fun putFolder(folder: AssetFolder): AssetPool {
		val index = folders.indexOfFirst { it.id == folder.id }
		val next = if (index < 0) folders + folder else folders.toMutableList().also { it[index] = folder }
		return copy(folders = next)
	}

	fun updateFolder(id: String, transform: (AssetFolder) -> AssetFolder): AssetPool {
		val current = folder(id) ?: throw IllegalArgumentException("Asset folder not found: $id")
		val updated = transform(current)
		return if (updated == current) this else putFolder(updated)
	}

	fun removeFolders(ids: Set<String>): AssetPool {
		if (ids.isEmpty() || folders.none { it.id in ids }) return this
		return copy(folders = folders.filterNot { it.id in ids })
	}

	/** User-owned assets excluding read-only modifier-derived entries. */
	fun userAssets(): List<ImageAsset> = assets.filter { it.origin != AssetOrigin.MODIFIER_DERIVED }

	/** Read-only assets produced transparently by rig modifiers (surfaced in the system `Generated` folder). */
	fun modifierDerivedAssets(): List<ImageAsset> = assets.filter { it.origin == AssetOrigin.MODIFIER_DERIVED }

	/** Lazily backed CMO3 page/layer assets stored directly in this pool without duplicate raw rasters. */
	fun cmo3Assets(): List<ImageAsset> = assets.filter { it.origin == AssetOrigin.CMO3_LAYER }

	/** Resolves the original HD raster asset referenced by [asset.hdOriginalAssetId], if present in this pool. */
	fun hdOriginalAsset(asset: ImageAsset): ImageAsset? = asset.hdOriginalAssetId?.let(::asset)

	/** Returns all assets in this pool whose [ImageAsset.hdOriginalAssetId] points to [hdAssetId]. */
	fun assetsReferencingHdOriginal(hdAssetId: AssetId): List<ImageAsset> =
		assets.filter { it.hdOriginalAssetId == hdAssetId }

	/**
	 * Upserts durable persisted [AssetOrigin.MODIFIER_DERIVED] assets (`ephemeralPreview = false`) into the system
	 * [GENERATED_FOLDER_ID] folder, replacing any existing entry with the same [AssetId] in place and preserving all
	 * other assets without creating duplicate [AssetId] entries.
	 */
	fun withDurableModifierDerivedAssets(derived: List<ImageAsset>): AssetPool {
		if (derived.isEmpty()) return this
		val normalizedById = LinkedHashMap<AssetId, ImageAsset>(derived.size)
		for (item in derived) {
			normalizedById[item.id] = item.copy(
				folderId = GENERATED_FOLDER_ID,
				origin = AssetOrigin.MODIFIER_DERIVED,
				ephemeralPreview = false,
			)
		}
		val nextAssets = ArrayList<ImageAsset>(assets.size + normalizedById.size)
		val seenIds = HashSet<AssetId>(assets.size + normalizedById.size)
		for (existing in assets) {
			if (!seenIds.add(existing.id)) continue
			nextAssets += normalizedById.remove(existing.id) ?: existing
		}
		for (added in normalizedById.values) {
			if (seenIds.add(added.id)) nextAssets += added
		}
		val nextFolders = if (folders.any { it.id == GENERATED_FOLDER_ID }) folders else {
			folders + AssetFolder(
				id = GENERATED_FOLDER_ID,
				name = GENERATED_FOLDER_NAME,
				parentId = null,
				systemReadOnly = true,
			)
		}
		return AssetPool(nextFolders, nextAssets)
	}

	/**
	 * Synchronizes transparent read-only ephemeral modifier preview textures into the system [GENERATED_FOLDER_ID]
	 * folder, replacing ONLY previous [ImageAsset.ephemeralPreview] entries while preserving durable persisted
	 * [AssetOrigin.MODIFIER_DERIVED] assets referenced by `SceneState.meshes` and preventing duplicate [AssetId]s.
	 */
	fun withModifierDerivedAssets(derived: List<ImageAsset>): AssetPool {
		val baseAssets = assets.filterNot { it.ephemeralPreview }
		val hasDurableGenerated = baseAssets.any { it.folderId == GENERATED_FOLDER_ID }
		val baseFolders = if (hasDurableGenerated) folders else folders.filterNot { it.id == GENERATED_FOLDER_ID }
		if (derived.isEmpty()) {
			return if (baseAssets.size == assets.size && baseFolders.size == folders.size) this
			else AssetPool(baseFolders, baseAssets)
		}
		val baseIds = baseAssets.mapTo(HashSet()) { it.id }
		val deduped = LinkedHashMap<AssetId, ImageAsset>(derived.size)
		for (item in derived) {
			if (item.id in baseIds) continue
			deduped[item.id] = item.copy(
				folderId = GENERATED_FOLDER_ID,
				origin = AssetOrigin.MODIFIER_DERIVED,
				ephemeralPreview = true,
			)
		}
		if (deduped.isEmpty()) {
			return if (baseAssets.size == assets.size && baseFolders.size == folders.size) this
			else AssetPool(baseFolders, baseAssets)
		}
		val nextFolders = if (baseFolders.any { it.id == GENERATED_FOLDER_ID }) baseFolders else {
			baseFolders + AssetFolder(
				id = GENERATED_FOLDER_ID,
				name = GENERATED_FOLDER_NAME,
				parentId = null,
				systemReadOnly = true,
			)
		}
		return AssetPool(nextFolders, baseAssets + deduped.values)
	}

	/** Removes ONLY ephemeral UI preview projections, preserving all durable persisted assets. */
	fun withoutEphemeralPreviewAssets(): AssetPool = withModifierDerivedAssets(emptyList())

	companion object {
		const val GENERATED_FOLDER_ID = "folder_system_generated"
		const val GENERATED_FOLDER_NAME = "Generated"
		val Empty = AssetPool()
	}
}
