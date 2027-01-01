/**
 * Core contracts, models, constants, secret redaction, and image IO helpers for the asset bridge.
 */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.codec.FormatRegistry
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.codec.image.RasterCodec
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.RasterImage
import kotlinx.serialization.json.JsonObject
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.security.MessageDigest
import javax.imageio.ImageIO

/** High-level asset processing tasks supported by image bridge providers. */
enum class AssetTaskKind {
    /** In-place texture super-resolution / enhancement. */
    UPSCALE,

    /** Localized repaint / variant generation / occluded-region inpainting. */
    EDIT_INPAINT,

    /** Multi-layer RGBA decomposition from a flat illustration. */
    DECOMPOSE_LAYERS,

    /** Bitmap-to-SVG vectorization. */
    VECTORIZE,
}

/** Strategy for preserving clean straight-alpha edges across external image backends. */
enum class AlphaHandlingMode {
    /** Provider natively supports true transparent RGBA output. */
    NATIVE_RGBA,

    /** Bleed RGB into transparent pixels, send opaque RGB to provider, and scale alpha cleanly on JVM. */
    SPLIT_RGB_ALPHA_BLEED,

    /** Composite over an automatically chosen contrasting solid background, then key and despill the output. */
    CHROMA_KEY_DESPILL,

    /** Reuse and cleanly resample the original alpha mask onto the provider's RGB output. */
    MASK_REAPPLY,
}

/** Wire/process execution protocol used by a bridge provider. */
enum class ExecutionMode {
    LOCAL_CLI,
    HTTP_SYNC,
    HTTP_ASYNC_POLL,
    COMFY_WS,
}

/** Static capability declaration advertised by an [ImageBridgeProvider]. */
data class BridgeCapabilities(
    val supportedTasks: Set<AssetTaskKind>,
    val supportedScales: Set<Int> = setOf(1, 2, 4),
    val supportsCustomPrompt: Boolean = false,
    val nativeAlpha: Boolean = false,
    val executionMode: ExecutionMode,
    val maxInputSide: Int = 4096,
    val maxOutputPixels: Long = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
    val defaultAlphaMode: AlphaHandlingMode =
        if (nativeAlpha) AlphaHandlingMode.NATIVE_RGBA else AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED,
)

/** Single layer/material processing request passed to an [ImageBridgeProvider]. */
data class BridgeItemInput(
    val itemKey: String,
    val displayName: String,
    val raster: LayerRaster,
    val targetScale: Int = 2,
    val targetWidth: Int? = null,
    val targetHeight: Int? = null,
    val task: AssetTaskKind = AssetTaskKind.UPSCALE,
    val alphaMode: AlphaHandlingMode? = null,
    val prompt: String? = null,
    val contextPng: ByteArray? = null,
    val maskPng: ByteArray? = null,
) {
    val resolvedTargetWidth: Int
        get() = (targetWidth ?: (raster.width * targetScale.coerceAtLeast(1))).coerceAtLeast(1)

    val resolvedTargetHeight: Int
        get() = (targetHeight ?: (raster.height * targetScale.coerceAtLeast(1))).coerceAtLeast(1)
}

/** Result returned by an [ImageBridgeProvider], guaranteed to be Straight RGBA8 with zeroed transparent RGB. */
data class BridgeItemOutput(
    val raster: LayerRaster,
    val providerMeta: JsonObject? = null,
    val warnings: List<String> = emptyList(),
    val alignmentDriftPx: Float = 0f,
    val alignmentIoU: Float = 1f,
    val cacheHit: Boolean = false,
)

/**
 * Unified adapter contract for local CLI, ComfyUI, cloud API, and external HTTP image bridges.
 *
 * Implementations must remain free of UI/Compose dependencies, respect [checkpoint] for timely cancellation,
 * and never persist credentials into project documents or logs.
 */
interface ImageBridgeProvider {
    val id: String
    val isLocal: Boolean
    val capabilities: BridgeCapabilities

    /** Returns validation error messages for [config], or an empty list when valid. */
    fun validateConfig(config: JsonObject): List<String>

    /** Verifies connectivity/availability using [config] and returns a concise status message on success. */
    suspend fun testConnection(config: JsonObject): Result<String>

    /** Executes one item enhancement/edit request and returns a Straight RGBA8 [BridgeItemOutput]. */
    suspend fun execute(
        input: BridgeItemInput,
        config: JsonObject,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        checkpoint: () -> Unit = {},
    ): BridgeItemOutput
}

/** Severity level for live operational logs surfaced to the Asset Bridge UI. */
enum class BridgeLogLevel {
    INFO,
    SUCCESS,
    WARN,
    ERROR,
}

/**
 * One sanitized timestamped log entry emitted by hardware detection, runtime installation,
 * or batch asset execution.
 */
data class BridgeLogEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val level: BridgeLogLevel,
    val message: String,
) {
    /** Returns a copy whose message is guaranteed to be redacted by [AssetBridgeSecrets.redact]. */
    fun sanitized(): BridgeLogEntry = copy(message = AssetBridgeSecrets.redact(message))

    companion object {
        fun info(message: String, timestampMs: Long = System.currentTimeMillis()): BridgeLogEntry =
            BridgeLogEntry(timestampMs, BridgeLogLevel.INFO, AssetBridgeSecrets.redact(message))

        fun success(message: String, timestampMs: Long = System.currentTimeMillis()): BridgeLogEntry =
            BridgeLogEntry(timestampMs, BridgeLogLevel.SUCCESS, AssetBridgeSecrets.redact(message))

        fun warn(message: String, timestampMs: Long = System.currentTimeMillis()): BridgeLogEntry =
            BridgeLogEntry(timestampMs, BridgeLogLevel.WARN, AssetBridgeSecrets.redact(message))

        fun error(message: String, timestampMs: Long = System.currentTimeMillis()): BridgeLogEntry =
            BridgeLogEntry(timestampMs, BridgeLogLevel.ERROR, AssetBridgeSecrets.redact(message))
    }
}

/** Structured error thrown by asset bridge components, with retryability and HTTP status metadata. */
class AssetBridgeException(
    message: String,
    val retryable: Boolean = false,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : RuntimeException(AssetBridgeSecrets.redact(message), cause)

/** Shared constants and path conventions for the asset bridge subsystem. */
object AssetBridgeConstants {
    /** Hard per-texture pixel budget matching PSD2Live layer/material replacement limits (16 MP). */
    const val MAX_OUTPUT_PIXELS: Long = 16L * 1024 * 1024

    /** Prefix for temporary working directories cleaned up on completion or crash recovery. */
    const val TEMP_DIR_PREFIX: String = "psd2live-asset-bridge-"

    /** Warning code emitted when generative output drifts relative to the source silhouette. */
    const val WARNING_ALIGNMENT_DRIFT: String = "ALIGNMENT_DRIFT"

    /** Default upscale prompt used by generative APIs when the user leaves the prompt blank. */
    const val DEFAULT_UPSCALE_PROMPT: String =
        "Upscale and sharpen this 2D anime Live2D character part with clean lineart and crisp shading. " +
            "Strictly preserve exact silhouette, proportions, framing, pose, colors, and style without adding or removing elements. " +
            "Keep the background transparent."

    fun defaultAppDataDir(): Path = Path.of(System.getProperty("user.home"), ".psd2live")

    fun defaultRuntimeDir(): Path = defaultAppDataDir().resolve("runtime").resolve("upscale-ncnn")

    fun defaultCacheDir(): Path = defaultAppDataDir().resolve("cache").resolve("asset-bridge")

    fun defaultProfilesPath(): Path = defaultAppDataDir().resolve("asset-bridge-profiles.json")
}

/** Redacts sensitive header values and credentials before logging or surfacing errors. */
object AssetBridgeSecrets {
    private val bearerPattern = Regex("""(?i)\b(Bearer|Key)\s+[A-Za-z0-9._\-+/=]{6,}""")
    private val headerPattern = Regex(
        """(?i)(authorization|x-goog-api-key|x-api-key|api[-_]?key|token)\s*[:=]\s*("[^"]*"|'[^']*'|[^\s,;]+)""",
    )

    fun redact(text: String): String {
        val step1 = bearerPattern.replace(text) { m -> "${m.groupValues[1]} <redacted>" }
        return headerPattern.replace(step1) { m -> "${m.groupValues[1]}=<redacted>" }
    }

    fun isSecretKey(key: String): Boolean {
        val lower = key.lowercase()
        return "key" in lower || "token" in lower || "secret" in lower || "authorization" in lower || "password" in lower
    }
}

/** Pure-JVM image encoding/decoding helpers preserving Straight RGBA8 semantics. */
object AssetBridgeImageIo {
    fun encodePng(raster: LayerRaster): ByteArray {
        require(raster.width > 0 && raster.height > 0) { "Raster dimensions must be positive" }
        require(raster.rgba.size == raster.width * raster.height * 4) { "Invalid RGBA buffer size" }
        return PngCodec.write(RasterImage(raster.width, raster.height, raster.rgba))
    }

    fun encodeGrayscaleAlphaPng(alpha: ByteArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0 && alpha.size == width * height) { "Invalid alpha channel size" }
        val rgba = ByteArray(width * height * 4)
        for (i in 0 until width * height) {
            val v = alpha[i]
            val o = i * 4
            rgba[o] = v
            rgba[o + 1] = v
            rgba[o + 2] = v
            rgba[o + 3] = 0xFF.toByte()
        }
        return PngCodec.write(RasterImage(width, height, rgba))
    }

    /** Decodes PNG, WebP, JPEG, BMP, or TIFF bytes into Straight RGBA8 [LayerRaster]. */
    fun decodeImage(bytes: ByteArray): LayerRaster {
        require(bytes.isNotEmpty()) { "Empty image payload" }
        if (PngCodec.matches(bytes)) {
            val decoded = PngCodec.read(bytes)
            return LayerRaster(decoded.width, decoded.height, decoded.rgba)
        }
        val codec = FormatRegistry.detect(bytes) as? RasterCodec
        if (codec != null) {
            val decoded = codec.read(bytes)
            return LayerRaster(decoded.width, decoded.height, decoded.rgba)
        }
        val image = ImageIO.read(ByteArrayInputStream(bytes))
            ?: throw AssetBridgeException("Unsupported or corrupted image payload (${bytes.size} bytes)")
        return fromBufferedImage(image)
    }

    fun fromBufferedImage(image: BufferedImage): LayerRaster {
        val w = image.width
        val h = image.height
        val rgba = ByteArray(w * h * 4)
        val hasAlpha = image.colorModel.hasAlpha()
        val premultiplied = hasAlpha && image.colorModel.isAlphaPremultiplied
        val argb = IntArray(w * h)
        image.getRGB(0, 0, w, h, argb, 0, w)
        for (i in argb.indices) {
            val px = argb[i]
            val a = if (hasAlpha) (px ushr 24) and 0xFF else 0xFF
            var r = (px ushr 16) and 0xFF
            var g = (px ushr 8) and 0xFF
            var b = px and 0xFF
            if (a == 0) {
                r = 0; g = 0; b = 0
            } else if (premultiplied && a < 255) {
                r = ((r * 255 + a / 2) / a).coerceIn(0, 255)
                g = ((g * 255 + a / 2) / a).coerceIn(0, 255)
                b = ((b * 255 + a / 2) / a).coerceIn(0, 255)
            }
            val o = i * 4
            rgba[o] = r.toByte()
            rgba[o + 1] = g.toByte()
            rgba[o + 2] = b.toByte()
            rgba[o + 3] = a.toByte()
        }
        return LayerRaster(w, h, rgba)
    }

    fun sha256Hex(vararg parts: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) digest.update(part)
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
