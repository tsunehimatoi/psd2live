package io.github.psd2live.application

import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.view.ViewBox
import io.github.psd2live.codec.FormatRegistry
import io.github.psd2live.codec.image.RasterCodec
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.core.import.Cmo3ImportMode
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.import.LayerSizeBudget
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPixelData
import io.github.psd2live.document.storedCanvasRect
import org.lwjgl.stb.STBImage
import org.lwjgl.system.MemoryUtil
import java.awt.Component
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

/**
 * Reads files into materials: rasters (PNG, BMP, TIFF, WebP, JPEG), layered files (PSD, the images of a CMO3), vector
 * drawings (SVG) and folders of them. Pure reading: nothing is published until the materials are added to the document
 * ([WorkspaceMaterialEdits]).
 */
internal object WorkspaceMaterialFiles {
    const val MAX_PATHS = 64
    private const val MAX_FILES = 4096
    private const val MAX_BYTES = 256L * 1024 * 1024
    private const val MAX_DEPTH = 32
    /** The largest texture resolution a vector drawing renders at, per side. */
    const val MAX_VECTOR_SIDE = 4096
    val extensions = setOf("png", "bmp", "tif", "tiff", "webp", "jpg", "jpeg", "psd", "cmo3", "svg")
    /** What can be imported by name: [extensions], and a layout manifest or a zip holding one, which a folder's scan leaves out. */
    val fileExtensions = extensions + setOf("json", "zip")

    /** One asset read from a file: [folder] is the folder path under the import's destination, top first. */
    data class Entry(
        val name: String,
        val folder: List<String>,
        val kind: AssetKind,
        val raster: LayerRaster,
        val placement: LayerCanvasRect? = null,
        val svg: String? = null,
        val origin: String = "",
        val opacity: Float = 1f,
        val visible: Boolean = true,
        /** The index in [folder] of the folder that stands for the file the entry was read from (a PSD or CMO3), or -1. */
        val fileFolder: Int = -1,
        /** The canvas [placement] is on: the PSD's or CMO3's document size; 0 when unknown. */
        val placementWidth: Int = 0,
        val placementHeight: Int = 0,
        /** Semantic and user tags the item carries ([io.github.psd2live.core.LayerTags]). */
        val tags: Set<String> = emptySet(),
        /** Placed as a reference layer by default ([io.github.psd2live.document.asset.ImageAsset.defaultReference]). */
        val reference: Boolean = false,
        /** Explicit asset origin for [io.github.psd2live.document.asset.AssetPool]. */
        val assetOrigin: AssetOrigin = if (kind == AssetKind.VECTOR) AssetOrigin.HD_VECTOR else AssetOrigin.USER_IMPORT,
        /** Optional lazy pixel payload (e.g. [io.github.psd2live.document.asset.EncodedPngPixelData]). */
        val pixels: AssetPixelData? = null,
    )

    /**
     * The materials [paths] hold: a file gives its image, a PSD, CMO3 or layout manifest ([LayoutManifest], also inside
     * a zip) a folder of its layers, a folder a folder of its supported files. [cmo3Images]: read a CMO3's layered images
     * (its atlas pages when it has none); the whole model imports through `project_import_cmo3` instead.
     */
    fun read(paths: List<Path>, checkCancelled: () -> Unit = {}): List<Entry> {
        require(paths.size in 1..MAX_PATHS) { "Give 1..$MAX_PATHS paths" }
        require(paths.all { it.isAbsolute }) { "Paths must be absolute" }
        var files = 0
        var bytes = 0L
        fun file(path: Path, folder: List<String>): List<Entry> {
            checkCancelled()
            require(++files <= MAX_FILES) { "An import holds at most $MAX_FILES files" }
            val size = Files.size(path)
            bytes += size
            require(bytes <= MAX_BYTES) { "An import reads at most ${MAX_BYTES / (1024 * 1024)} MiB" }
            if (path.extension.lowercase() in setOf("json", "zip")) {
                val layout = LayoutManifest.read(path, checkCancelled)
                return LayoutManifest.materials(layout, folder + name(layout.name, "layout"), path.name).map { it.copy(fileFolder = folder.size) }
            }
            val data = Files.readAllBytes(path)
            val origin = path.name
            return when (path.extension.lowercase()) {
                "psd" -> layered(PsdReader.read(data), folder + name(path.nameWithoutExtension, "psd"), origin, checkCancelled, AssetOrigin.PSD_LAYER).map { it.copy(fileFolder = folder.size) }
                "cmo3" -> cmo3(data, folder + name(path.nameWithoutExtension, "cmo3"), origin, checkCancelled).map { it.copy(fileFolder = folder.size) }
                "svg" -> listOf(vector(data.decodeToString(), name(path.nameWithoutExtension, "svg"), folder, origin))
                else -> listOf(Entry(name(path.nameWithoutExtension, "image"), folder, AssetKind.BITMAP, bitmap(data, path.name), origin = origin, assetOrigin = AssetOrigin.USER_IMPORT))
            }
        }
        // A folder linked into itself is read once; hidden files and folders (.git, .DS_Store) are left out.
        val visited = HashSet<Path>()
        fun directory(path: Path, folder: List<String>): List<Entry> {
            checkCancelled()
            require(folder.size < MAX_DEPTH) { "An import nests folders at most $MAX_DEPTH deep" }
            if (!visited.add(path.toRealPath())) return emptyList()
            val here = folder + name(path.name, "folder")
            val children = Files.list(path).use { stream -> stream.toList() }
                .filterNot { it.name.startsWith(".") || runCatching { Files.isHidden(it) }.getOrDefault(false) }
                .sortedWith { a, b -> naturalOrder(a.name, b.name) }
            return children.flatMap { child ->
                when {
                    child.isDirectory() -> directory(child, here)
                    child.extension.lowercase() in extensions -> file(child, here)
                    else -> emptyList()
                }
            }
        }
        return paths.flatMap { path ->
            require(Files.exists(path)) { "File not found: $path" }
            if (path.isDirectory()) directory(path, emptyList())
            else {
                require(path.extension.lowercase() in extensions || LayoutManifest.matches(path)) { "Unsupported material file: ${path.name}" }
                file(path, emptyList())
            }
        }
    }

    /** File names in reading order, numbers by value: `arm2` before `arm10`, case aside. */
    fun naturalOrder(a: String, b: String): Int {
        val pattern = Regex("""\d+|\D+""")
        val left = pattern.findAll(a.lowercase()).map { it.value }.toList(); val right = pattern.findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(left.size, right.size)) {
            val x = left[i]; val y = right[i]
            val order = if (x[0].isDigit() && y[0].isDigit()) x.trimStart('0').length.compareTo(y.trimStart('0').length)
                .takeIf { it != 0 } ?: x.trimStart('0').compareTo(y.trimStart('0')) else x.compareTo(y)
            if (order != 0) return order
        }
        return left.size.compareTo(right.size).takeIf { it != 0 } ?: a.compareTo(b)
    }

    /** [bytes] decoded to straight-alpha RGBA: the built-in codecs, else LWJGL STB / ImageIO WebP fallback. */
    fun bitmap(bytes: ByteArray, name: String): LayerRaster {
        val codec = FormatRegistry.detect(bytes, name) as? RasterCodec
        val decoded = codec?.let { runCatching { it.read(bytes) }.getOrNull() }
        val raster = decoded?.let { LayerRaster(it.width, it.height, it.rgba) } ?: fallbackDecode(bytes, name)
        requireSize(raster.width, raster.height, name)
        return raster
    }

    private fun requireSize(width: Int, height: Int, name: String) {
        require(width > 0 && height > 0) { "Image has no pixels: $name" }
        require(width.toLong() * height <= LayerSizeBudget.MAX_PIXELS) { "Image exceeds ${LayerSizeBudget.MAX_PIXELS / (1024 * 1024)} megapixels: $name" }
    }

    private fun fallbackDecode(bytes: ByteArray, name: String): LayerRaster {
        try {
            stbDecode(bytes, name)?.let { return it }
        } catch (_: LinkageError) {
            // LWJGL is omitted in headless distributions; fall through to ImageIO/WebP.
        }
        webpDecode(bytes, name)?.let { return it }
        throw IllegalArgumentException("Unsupported image: $name")
    }

    private fun stbDecode(bytes: ByteArray, name: String): LayerRaster? {
        if (bytes.isEmpty()) return null
        val input = MemoryUtil.memAlloc(bytes.size)
        try {
            input.put(bytes)
            input.flip()
            val w = IntArray(1)
            val h = IntArray(1)
            val comp = IntArray(1)
            if (!STBImage.stbi_info_from_memory(input, w, h, comp)) return null
            requireSize(w[0], h[0], name)
            input.rewind()
            val pixels = STBImage.stbi_load_from_memory(input, w, h, comp, STBImage.STBI_rgb_alpha) ?: return null
            try {
                val width = w[0]
                val height = h[0]
                val rgba = ByteArray(width * height * 4)
                pixels.get(rgba)
                return LayerRaster(width, height, rgba)
            } finally {
                // stbi_image_free reads buffer.position(); rewind so it frees the base pointer.
                pixels.clear()
                STBImage.stbi_image_free(pixels)
            }
        } finally {
            input.clear()
            MemoryUtil.memFree(input)
        }
    }

    private fun webpDecode(bytes: ByteArray, name: String): LayerRaster? {
        val readers = ImageIO.getImageReadersByFormatName("webp")
        if (!readers.hasNext()) return null
        val reader = readers.next()
        return try {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
                if (stream == null) return null
                reader.input = stream
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                requireSize(width, height, name)
                val image = reader.read(0) ?: return null
                bufferedImageToRaster(image)
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            reader.dispose()
        }
    }

    /** Straight-alpha RGBA of [image]. */
    private fun bufferedImageToRaster(image: BufferedImage): LayerRaster {
        val width = image.width
        val height = image.height
        val argb = image.getRGB(0, 0, width, height, null, 0, width)
        val rgba = ByteArray(width * height * 4)
        for (i in argb.indices) {
            val p = argb[i]
            val offset = i * 4
            rgba[offset] = ((p ushr 16) and 0xFF).toByte()
            rgba[offset + 1] = ((p ushr 8) and 0xFF).toByte()
            rgba[offset + 2] = (p and 0xFF).toByte()
            rgba[offset + 3] = ((p ushr 24) and 0xFF).toByte()
        }
        return LayerRaster(width, height, rgba)
    }

    /** A layered file's layers as materials under [folder]: its groups as folders, each layer where the file placed it. */
    fun layered(
        art: SourceArt,
        folder: List<String>,
        origin: String,
        checkCancelled: () -> Unit = {},
        assetOrigin: AssetOrigin = AssetOrigin.PSD_LAYER,
    ): List<Entry> =
        art.layers.filter { it.raster.width > 0 && it.raster.height > 0 }.map { layer ->
            checkCancelled()
            val groups = layer.groupPath.split('/').filter { it.isNotEmpty() }.map { name(it, "group") }
            val hidden = groups.indices.any { depth -> art.groups.firstOrNull { it.path == groups.take(depth + 1).joinToString("/") }?.visible == false }
            Entry(name(layer.name, layer.id.raw), folder + groups, AssetKind.BITMAP, layer.raster,
                layer.storedCanvasRect ?: LayerCanvasRect.of(layer.bounds), origin = "$origin#${layer.id.raw}",
                opacity = layer.opacity, visible = layer.visible && !hidden, placementWidth = art.widthPx, placementHeight = art.heightPx,
                assetOrigin = assetOrigin)
        }

    /** [raw] as a material name: printable, at most 128 characters, [fallback] when nothing is left. */
    fun name(raw: String, fallback: String): String =
        raw.filterNot(Char::isISOControl).trim().take(128).trim().ifEmpty { fallback.filterNot(Char::isISOControl).take(128).ifEmpty { "material" } }

    /**
     * A CMO3's ArtMesh images as materials: each mesh's pixels as importing the model as a project gives its layers
     * ([Cmo3ModelImport]), so the library and the imported model hold the same images.
     */
    fun cmo3(bytes: ByteArray, folder: List<String>, origin: String, checkCancelled: () -> Unit = {}): List<Entry> {
        val prepared = Cmo3ModelImport.prepareLazyScene(
            bytes = bytes,
            folderName = origin,
            sourceUri = origin,
            config = PipelineConfig(),
        )
        checkCancelled()
        return layered(prepared.source, folder, origin, checkCancelled, AssetOrigin.CMO3_LAYER)
    }

    /** An SVG drawing as a vector material, normalised and rendered at its natural size. */
    fun vector(svg: String, name: String, folder: List<String> = emptyList(), origin: String = ""): Entry {
        val prepared = WorkspaceVectorDrawing.prepareExternal(svg)
        val placement = prepared.viewBox.takeIf { it.left != 0f || it.top != 0f }
        return Entry(name, folder, AssetKind.VECTOR,
            WorkspaceVectorDrawing.render(prepared.svg, null, prepared.naturalWidth, prepared.naturalHeight),
            placement = placement, svg = prepared.svg, origin = origin, assetOrigin = AssetOrigin.HD_VECTOR)
    }

    /** The size an SVG drawing asks for, in pixels, clamped to [MAX_VECTOR_SIDE]. */
    fun svgSize(svg: String): Pair<Int, Int> = WorkspaceVectorDrawing.prepareExternal(svg).let {
        it.naturalWidth to it.naturalHeight
    }

    /** [svg] rendered over [width] x [height] pixels, straight-alpha RGBA. */
    fun rasterize(svg: String, width: Int, height: Int): LayerRaster {
        require(width in 1..MAX_VECTOR_SIDE && height in 1..MAX_VECTOR_SIDE) { "Vector resolution must be 1..$MAX_VECTOR_SIDE per side" }
        val document = try {
            SVGLoader().load(ByteArrayInputStream(svg.encodeToByteArray()), null, LoaderContext.createDefault())
        } catch (e: Exception) {
            throw IllegalArgumentException("Not an SVG drawing: ${e.message}", e)
        } ?: throw IllegalArgumentException("Not an SVG drawing")
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            document.render(null as Component?, g, ViewBox(0f, 0f, width.toFloat(), height.toFloat()))
        } finally {
            g.dispose()
        }
        return bufferedImageToRaster(image)
    }
}
