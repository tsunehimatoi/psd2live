package io.github.psd2live.application.assetbridge

import io.github.psd2live.application.assetbridge.providers.BuiltInNcnnProvider
import io.github.psd2live.application.assetbridge.providers.ComfyUiProvider
import io.github.psd2live.application.assetbridge.providers.DashScopeProvider
import io.github.psd2live.application.assetbridge.providers.ExternalHttpBridgeProvider
import io.github.psd2live.application.assetbridge.providers.GeminiNanoBananaProvider
import io.github.psd2live.application.assetbridge.providers.GenericCliProvider
import io.github.psd2live.application.assetbridge.providers.OpenAiCompatProvider
import io.github.psd2live.application.assetbridge.providers.ServerlessQueueProvider
import io.github.psd2live.application.assetbridge.providers.VolcengineArkProvider

/**
 * Curated descriptor for a single model option under a specific [ImageBridgeProvider],
 * linking `Provider -> Model -> Alpha / Matting` capabilities for both UI and backend validation.
 */
data class BridgeModelDescriptor(
    val providerId: String,
    val modelId: String,
    val displayNameKey: String,
    val descriptionKey: String,
    val supportedScales: List<Int>,
    val supportsNativeRgba: Boolean,
    val defaultMattingId: String,
    val runtimeId: String? = null,
    val supportsDenoise: Boolean = false,
    val isCustomEntry: Boolean = false,
) {
    val defaultMattingMethod: MattingMethod
        get() = MattingMethod.fromId(defaultMattingId)
            ?: if (supportsNativeRgba) MattingMethod.NATIVE_RGBA else MattingMethod.ALPHA_SPLIT_BLEED
}

/**
 * Unified `Provider -> Model -> Alpha / Matting` catalog covering all 9 Asset Bridge providers.
 */
object ModelCatalog {
    private val descriptors: List<BridgeModelDescriptor> = listOf(
        // 1. Built-in Local NCNN-Vulkan (8 curated MIT/BSD-3 models; RGB super-res + lossless alpha split)
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "realesrgan-x4plus-anime",
            displayNameKey = "enhance.model.realesrganAnime",
            descriptionKey = "enhance.model.realesrganAnime.desc",
            supportedScales = listOf(2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "realesrgan-ncnn",
            supportsDenoise = false,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "realesrgan-x4plus",
            displayNameKey = "enhance.model.realesrganGeneral",
            descriptionKey = "enhance.model.realesrganGeneral.desc",
            supportedScales = listOf(2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "realesrgan-ncnn",
            supportsDenoise = false,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "realesr-animevideov3",
            displayNameKey = "enhance.model.realesrAnimeVideo",
            descriptionKey = "enhance.model.realesrAnimeVideo.desc",
            supportedScales = listOf(2, 3, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "realesrgan-ncnn",
            supportsDenoise = false,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "realcugan-se",
            displayNameKey = "enhance.model.realcuganSe",
            descriptionKey = "enhance.model.realcuganSe.desc",
            supportedScales = listOf(2, 3, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "realcugan-ncnn",
            supportsDenoise = true,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "realcugan-pro",
            displayNameKey = "enhance.model.realcuganPro",
            descriptionKey = "enhance.model.realcuganPro.desc",
            supportedScales = listOf(2, 3),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "realcugan-ncnn",
            supportsDenoise = true,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "realcugan-nose",
            displayNameKey = "enhance.model.realcuganNose",
            descriptionKey = "enhance.model.realcuganNose.desc",
            supportedScales = listOf(2),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "realcugan-ncnn",
            supportsDenoise = false,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "waifu2x-cunet",
            displayNameKey = "enhance.model.waifu2xCunet",
            descriptionKey = "enhance.model.waifu2xCunet.desc",
            supportedScales = listOf(1, 2),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "waifu2x-ncnn",
            supportsDenoise = true,
        ),
        BridgeModelDescriptor(
            providerId = BuiltInNcnnProvider.ID,
            modelId = "waifu2x-upconv7-anime",
            displayNameKey = "enhance.model.waifu2xUpconv7",
            descriptionKey = "enhance.model.waifu2xUpconv7.desc",
            supportedScales = listOf(1, 2),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            runtimeId = "waifu2x-ncnn",
            supportsDenoise = true,
        ),

        // 2. ComfyUI (Local / LAN)
        BridgeModelDescriptor(
            providerId = ComfyUiProvider.ID,
            modelId = "seedvr2",
            displayNameKey = "enhance.model.comfySeedvr2",
            descriptionKey = "enhance.model.comfySeedvr2.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
        ),
        BridgeModelDescriptor(
            providerId = ComfyUiProvider.ID,
            modelId = "spandrel_anime",
            displayNameKey = "enhance.model.comfySpandrelAnime",
            descriptionKey = "enhance.model.comfySpandrelAnime.desc",
            supportedScales = listOf(2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
        ),
        BridgeModelDescriptor(
            providerId = ComfyUiProvider.ID,
            modelId = "custom_workflow",
            displayNameKey = "enhance.model.comfyCustomWorkflow",
            descriptionKey = "enhance.model.comfyCustomWorkflow.desc",
            supportedScales = listOf(1, 2, 3, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            isCustomEntry = true,
        ),

        // 3. Google Gemini / Nano Banana
        BridgeModelDescriptor(
            providerId = GeminiNanoBananaProvider.ID,
            modelId = "gemini-nano-banana-3",
            displayNameKey = "enhance.model.geminiNanoBanana3",
            descriptionKey = "enhance.model.geminiNanoBanana3.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),
        BridgeModelDescriptor(
            providerId = GeminiNanoBananaProvider.ID,
            modelId = "custom",
            displayNameKey = "enhance.model.custom",
            descriptionKey = "enhance.model.custom.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
            isCustomEntry = true,
        ),

        // 4. OpenAI / Compatible Relays
        BridgeModelDescriptor(
            providerId = OpenAiCompatProvider.ID,
            modelId = "gpt-image-1.5",
            displayNameKey = "enhance.model.gptImage15",
            descriptionKey = "enhance.model.gptImage15.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),
        BridgeModelDescriptor(
            providerId = OpenAiCompatProvider.ID,
            modelId = "gpt-image-1",
            displayNameKey = "enhance.model.gptImage1",
            descriptionKey = "enhance.model.gptImage1.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),
        BridgeModelDescriptor(
            providerId = OpenAiCompatProvider.ID,
            modelId = "gpt-image-1-mini",
            displayNameKey = "enhance.model.gptImage1Mini",
            descriptionKey = "enhance.model.gptImage1Mini.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),
        BridgeModelDescriptor(
            providerId = OpenAiCompatProvider.ID,
            modelId = "custom",
            displayNameKey = "enhance.model.custom",
            descriptionKey = "enhance.model.custom.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
            isCustomEntry = true,
        ),

        // 5. Alibaba Cloud DashScope
        BridgeModelDescriptor(
            providerId = DashScopeProvider.ID,
            modelId = "wanx2.1-imageedit",
            displayNameKey = "enhance.model.wanx21SuperRes",
            descriptionKey = "enhance.model.wanx21SuperRes.desc",
            supportedScales = listOf(1, 2, 3, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
        ),
        BridgeModelDescriptor(
            providerId = DashScopeProvider.ID,
            modelId = "qwen-image-edit",
            displayNameKey = "enhance.model.qwenImageEdit",
            descriptionKey = "enhance.model.qwenImageEdit.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.CHROMA_KEY_DESPILL.id,
        ),
        BridgeModelDescriptor(
            providerId = DashScopeProvider.ID,
            modelId = "qwen-image-2.0-pro",
            displayNameKey = "enhance.model.qwenImage20Pro",
            descriptionKey = "enhance.model.qwenImage20Pro.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.CHROMA_KEY_DESPILL.id,
        ),
        BridgeModelDescriptor(
            providerId = DashScopeProvider.ID,
            modelId = "qwen-image-layered",
            displayNameKey = "enhance.model.qwenImageLayered",
            descriptionKey = "enhance.model.qwenImageLayered.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),

        // 6. Volcengine Ark / BytePlus
        BridgeModelDescriptor(
            providerId = VolcengineArkProvider.ID,
            modelId = "seedream-5-5-261028",
            displayNameKey = "enhance.model.seedream55",
            descriptionKey = "enhance.model.seedream55.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),
        BridgeModelDescriptor(
            providerId = VolcengineArkProvider.ID,
            modelId = "seedream-5-0-pro-260628",
            displayNameKey = "enhance.model.seedream50Pro",
            descriptionKey = "enhance.model.seedream50Pro.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.CHROMA_KEY_DESPILL.id,
        ),
        BridgeModelDescriptor(
            providerId = VolcengineArkProvider.ID,
            modelId = "doubao-seededit-3-0-i2i-250628",
            displayNameKey = "enhance.model.doubaoSeededit30",
            descriptionKey = "enhance.model.doubaoSeededit30.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.CHROMA_KEY_DESPILL.id,
        ),
        BridgeModelDescriptor(
            providerId = VolcengineArkProvider.ID,
            modelId = "custom",
            displayNameKey = "enhance.model.custom",
            descriptionKey = "enhance.model.custom.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.CHROMA_KEY_DESPILL.id,
            isCustomEntry = true,
        ),

        // 7. Serverless GPU Queue (fal.ai / Replicate / RunningHub)
        BridgeModelDescriptor(
            providerId = ServerlessQueueProvider.ID,
            modelId = "seedvr2-cloud",
            displayNameKey = "enhance.model.serverlessSeedvr2",
            descriptionKey = "enhance.model.serverlessSeedvr2.desc",
            supportedScales = listOf(1, 2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
        ),
        BridgeModelDescriptor(
            providerId = ServerlessQueueProvider.ID,
            modelId = "supir-upscale",
            displayNameKey = "enhance.model.serverlessSupir",
            descriptionKey = "enhance.model.serverlessSupir.desc",
            supportedScales = listOf(2, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
        ),
        BridgeModelDescriptor(
            providerId = ServerlessQueueProvider.ID,
            modelId = "custom",
            displayNameKey = "enhance.model.custom",
            descriptionKey = "enhance.model.custom.desc",
            supportedScales = listOf(1, 2, 3, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            isCustomEntry = true,
        ),

        // 8. Generic Local CLI
        BridgeModelDescriptor(
            providerId = GenericCliProvider.ID,
            modelId = "custom_cli",
            displayNameKey = "enhance.model.genericCli",
            descriptionKey = "enhance.model.genericCli.desc",
            supportedScales = listOf(1, 2, 3, 4),
            supportsNativeRgba = false,
            defaultMattingId = MattingMethod.ALPHA_SPLIT_BLEED.id,
            isCustomEntry = true,
        ),

        // 9. External HTTP Bridge
        BridgeModelDescriptor(
            providerId = ExternalHttpBridgeProvider.ID,
            modelId = "default_bridge",
            displayNameKey = "enhance.model.externalHttpDefault",
            descriptionKey = "enhance.model.externalHttpDefault.desc",
            supportedScales = listOf(1, 2, 3, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
        ),
        BridgeModelDescriptor(
            providerId = ExternalHttpBridgeProvider.ID,
            modelId = "custom",
            displayNameKey = "enhance.model.custom",
            descriptionKey = "enhance.model.custom.desc",
            supportedScales = listOf(1, 2, 3, 4),
            supportsNativeRgba = true,
            defaultMattingId = MattingMethod.NATIVE_RGBA.id,
            isCustomEntry = true,
        ),
    )

    private val byProvider: Map<String, List<BridgeModelDescriptor>> = descriptors.groupBy { it.providerId }

    fun all(): List<BridgeModelDescriptor> = descriptors

    fun forProvider(providerId: String): List<BridgeModelDescriptor> = byProvider[providerId].orEmpty()

    fun find(providerId: String, modelId: String): BridgeModelDescriptor? =
        byProvider[providerId]?.firstOrNull { it.modelId.equals(modelId, ignoreCase = true) }

    fun findByModelId(modelId: String): BridgeModelDescriptor? =
        descriptors.firstOrNull { it.modelId.equals(modelId, ignoreCase = true) }

    fun defaultForProvider(providerId: String): BridgeModelDescriptor? =
        byProvider[providerId]?.firstOrNull()

    fun providerIds(): Set<String> = byProvider.keys

    /** Returns the curated [MattingMethod] list applicable to [model]. */
    fun availableMattingMethods(model: BridgeModelDescriptor?): List<MattingMethod> =
        MattingMethod.applicableFor(supportsNativeRgba = model?.supportsNativeRgba ?: false)
}
