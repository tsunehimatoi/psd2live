/** Alpha preservation and external matting method definitions for asset enhancement. */
package io.github.psd2live.application.assetbridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Alpha preservation & external matting methods selectable in the `Provider -> Model -> Alpha / Matting` flow.
 */
enum class MattingMethod(
    val id: String,
    val displayNameKey: String,
    val descriptionKey: String,
    val requiresExternalConfig: Boolean,
    val applicableToNativeRgbaOnly: Boolean,
) {
    /** Model natively outputs Straight RGBA transparent pixels. */
    NATIVE_RGBA(
        id = "native_rgba",
        displayNameKey = "enhance.matting.nativeRgba",
        descriptionKey = "enhance.matting.nativeRgba.desc",
        requiresExternalConfig = false,
        applicableToNativeRgbaOnly = true,
    ),

    /** Bleed RGB into transparent pixels, upscale RGB, and resample original alpha losslessly on JVM. */
    ALPHA_SPLIT_BLEED(
        id = "alpha_split",
        displayNameKey = "enhance.matting.alphaSplit",
        descriptionKey = "enhance.matting.alphaSplit.desc",
        requiresExternalConfig = false,
        applicableToNativeRgbaOnly = false,
    ),

    /** Re-apply the resampled original alpha mask onto the provider's enhanced RGB pixels. */
    MASK_REAPPLY(
        id = "mask_reapply",
        displayNameKey = "enhance.matting.maskReapply",
        descriptionKey = "enhance.matting.maskReapply.desc",
        requiresExternalConfig = false,
        applicableToNativeRgbaOnly = false,
    ),

    /** Composite on a contrasting solid chroma key before inference, then key & despill fringe colors. */
    CHROMA_KEY_DESPILL(
        id = "chroma_key",
        displayNameKey = "enhance.matting.chromaKey",
        descriptionKey = "enhance.matting.chromaKey.desc",
        requiresExternalConfig = false,
        applicableToNativeRgbaOnly = false,
    ),

    /** Run ComfyUI BiRefNet matting on the provider's RGB output to extract a clean alpha matte. */
    EXTERNAL_COMFY_BIREFNET(
        id = "comfy_birefnet",
        displayNameKey = "enhance.matting.comfyBirefnet",
        descriptionKey = "enhance.matting.comfyBirefnet.desc",
        requiresExternalConfig = true,
        applicableToNativeRgbaOnly = false,
    ),

    /** Run ComfyUI RMBG-2.0 matting on the provider's RGB output to extract a clean alpha matte. */
    EXTERNAL_COMFY_RMBG2(
        id = "comfy_rmbg2",
        displayNameKey = "enhance.matting.comfyRmbg2",
        descriptionKey = "enhance.matting.comfyRmbg2.desc",
        requiresExternalConfig = true,
        applicableToNativeRgbaOnly = false,
    ),

    /** Call an external HTTP matting endpoint (`POST /matting` or configured URL) returning RGBA or grayscale alpha. */
    EXTERNAL_HTTP_MATTING(
        id = "external_http_matting",
        displayNameKey = "enhance.matting.http",
        descriptionKey = "enhance.matting.http.desc",
        requiresExternalConfig = true,
        applicableToNativeRgbaOnly = false,
    ),

    /** Invoke a local CLI matting tool (`{input}` / `{output}`) returning RGBA or grayscale alpha. */
    EXTERNAL_CLI_MATTING(
        id = "external_cli_matting",
        displayNameKey = "enhance.matting.cli",
        descriptionKey = "enhance.matting.cli.desc",
        requiresExternalConfig = true,
        applicableToNativeRgbaOnly = false,
    );

    val isExternal: Boolean get() = requiresExternalConfig

    /**
     * Maps this [MattingMethod] to the primary provider's [AlphaHandlingMode].
     *
     * For external matting methods, returns [AlphaHandlingMode.NATIVE_RGBA] so the primary provider
     * does not discard newly enhanced RGB fringe pixels under the old alpha mask before the matting
     * model extracts the real alpha matte.
     */
    fun toPrimaryAlphaHandlingMode(): AlphaHandlingMode = when (this) {
        NATIVE_RGBA -> AlphaHandlingMode.NATIVE_RGBA
        ALPHA_SPLIT_BLEED -> AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED
        MASK_REAPPLY -> AlphaHandlingMode.MASK_REAPPLY
        CHROMA_KEY_DESPILL -> AlphaHandlingMode.CHROMA_KEY_DESPILL
        EXTERNAL_COMFY_BIREFNET,
        EXTERNAL_COMFY_RMBG2,
        EXTERNAL_HTTP_MATTING,
        EXTERNAL_CLI_MATTING -> AlphaHandlingMode.NATIVE_RGBA
    }

    companion object {
        fun all(): List<MattingMethod> = entries

        fun fromId(raw: String?): MattingMethod? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            return entries.firstOrNull {
                it.id.equals(trimmed, ignoreCase = true) || it.name.equals(trimmed, ignoreCase = true)
            }
        }

        fun fromAlphaHandlingMode(mode: AlphaHandlingMode): MattingMethod = when (mode) {
            AlphaHandlingMode.NATIVE_RGBA -> NATIVE_RGBA
            AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED -> ALPHA_SPLIT_BLEED
            AlphaHandlingMode.MASK_REAPPLY -> MASK_REAPPLY
            AlphaHandlingMode.CHROMA_KEY_DESPILL -> CHROMA_KEY_DESPILL
        }

        /** Returns matting methods applicable given whether the chosen model supports native RGBA. */
        fun applicableFor(supportsNativeRgba: Boolean): List<MattingMethod> =
            entries.filter { !it.applicableToNativeRgbaOnly || supportsNativeRgba }

        /** Resolves an optional [MattingMethod] configured inside a provider profile's [config]. */
        fun resolveFromConfig(config: JsonObject): MattingMethod? {
            val nested = (config["matting"] as? JsonObject)?.get("method")?.jsonPrimitive?.contentOrNull
            val direct = config["mattingMethod"]?.jsonPrimitive?.contentOrNull
            return fromId(direct ?: nested)
        }
    }
}
