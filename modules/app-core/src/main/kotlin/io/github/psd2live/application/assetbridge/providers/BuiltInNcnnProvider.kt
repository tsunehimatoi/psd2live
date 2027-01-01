/**
 * Local NCNN-Vulkan super-resolution provider supporting Real-ESRGAN, Real-CUGAN, and waifu2x.
 * Handles automatic tile-size fallback on VRAM allocation failures and process cleanup on cancel.
 */
package io.github.psd2live.application.assetbridge.providers

import io.github.psd2live.application.assetbridge.AlphaHandlingMode
import io.github.psd2live.application.assetbridge.AlphaSafePipeline
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.AssetBridgeException
import io.github.psd2live.application.assetbridge.AssetBridgeImageIo
import io.github.psd2live.application.assetbridge.AssetRuntimeInstaller
import io.github.psd2live.application.assetbridge.AssetTaskKind
import io.github.psd2live.application.assetbridge.BridgeCapabilities
import io.github.psd2live.application.assetbridge.BridgeItemInput
import io.github.psd2live.application.assetbridge.BridgeItemOutput
import io.github.psd2live.application.assetbridge.ExecutionMode
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.ModelEntry
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.bool
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.int
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.str
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.math.abs

/**
 * Local zero-dependency NCNN-Vulkan super-resolution provider supporting all 3 MIT/BSD-3 engines:
 * `realesrgan-ncnn-vulkan`, `realcugan-ncnn-vulkan`, and `waifu2x-ncnn-vulkan`.
 *
 * Executes strictly via `ProcessBuilder(List<String>)` without shell expansion, automatically retries
 * smaller Vulkan tile sizes (`0 -> 256 -> 128 -> 64`) on VRAM allocation failure, and immediately
 * terminates the child process and cleans temporary directories on cancellation.
 */
class BuiltInNcnnProvider(
    private val installer: AssetRuntimeInstaller = AssetRuntimeInstaller(),
) : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = true
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(AssetTaskKind.UPSCALE),
        supportedScales = setOf(1, 2, 3, 4),
        supportsCustomPrompt = false,
        nativeAlpha = false,
        executionMode = ExecutionMode.LOCAL_CLI,
        maxInputSide = 4096,
        maxOutputPixels = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        defaultAlphaMode = AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED,
    )

    override fun validateConfig(config: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        val runtimeId = resolveRuntimeId(config)
        val executableOverride = config.str("executablePath")?.let(Path::of)
        if (executableOverride != null) {
            if (!executableOverride.isRegularFile()) {
                errors += "NCNN executable not found: $executableOverride"
            }
        } else if (runtimeId !in installer.manifest.runtimes) {
            errors += "Unknown NCNN runtimeId: $runtimeId"
        }
        val tileSize = config.int("tileSize", 0)
        if (tileSize != 0 && tileSize < 32) {
            errors += "tileSize must be 0 (auto) or >= 32"
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val runtimeId = resolveRuntimeId(config)
            val exe = resolveExecutable(config, runtimeId)
                ?: throw AssetBridgeException("NCNN runtime '$runtimeId' is not installed yet")
            val modelId = config.str("modelId") ?: defaultModelFor(runtimeId)
            val modelDir = resolveModelDir(config, modelId)
            val modelNote = if (modelDir != null) ", models=${modelDir.fileName}" else ""
            "Ready: ${exe.fileName}$modelNote"
        }
    }

    override suspend fun execute(
        input: BridgeItemInput,
        config: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): BridgeItemOutput = withContext(Dispatchers.IO) {
        checkpoint()
        val runtimeId = resolveRuntimeId(config)
        val modelId = config.str("modelId") ?: defaultModelFor(runtimeId)
        val exe = resolveExecutable(config, runtimeId)
            ?: throw AssetBridgeException("NCNN runtime '$runtimeId' is not installed")
        val modelDir = resolveModelDir(config, modelId)
        val modelMeta = installer.manifest.models.firstOrNull { it.id == modelId }
        val modelName = config.str("modelName") ?: modelMeta?.modelName ?: modelId
        val engineKind = classifyEngine(runtimeId)
        val requestedDenoise = config.int("denoiseLevel", 0)
        val effectiveDenoise = snapDenoiseLevel(requestedDenoise, modelMeta)
        val gpuId = config.str("gpuId")
        val tta = config.bool("tta", false)
        val timeoutSeconds = config.int("timeoutSeconds", 300).coerceIn(10, 3600).toLong()
        val requestedTile = config.int("tileSize", 0)

        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val runScale = chooseNcnnScale(input.targetScale, modelMeta?.nativeScale, modelMeta?.scales)
        val tileFallbackOrder = buildTileFallbackChain(requestedTile)

        val workDir = Files.createTempDirectory(AssetBridgeConstants.TEMP_DIR_PREFIX)
        try {
            val inFile = workDir.resolve("input.png")
            val outFile = workDir.resolve("output.png")
            Files.write(inFile, AssetBridgeImageIo.encodePng(prepared.providerRaster))

            var usedTile = requestedTile
            var lastStderr = ""
            var succeeded = false

            for ((attemptIdx, tileSize) in tileFallbackOrder.withIndex()) {
                checkpoint()
                runQuietly { Files.deleteIfExists(outFile) }
                val progressBase = 0.1f + 0.15f * attemptIdx
                onProgress(
                    progressBase.coerceAtMost(0.5f),
                    if (attemptIdx == 0) "Running $modelName (${runScale}x)" else "Retrying $modelName with tile=$tileSize",
                )
                val argv = buildArgv(
                    exe = exe,
                    inFile = inFile,
                    outFile = outFile,
                    scale = runScale,
                    tileSize = tileSize,
                    modelDir = modelDir,
                    modelName = modelName,
                    engineKind = engineKind,
                    denoiseLevel = effectiveDenoise,
                    gpuId = gpuId,
                    tta = tta,
                )
                ProviderHttpSupport.validateArgvNoControlChars(argv)
                val result = runProcess(argv, exe.parent, timeoutSeconds, checkpoint)
                if (result.exitCode == 0 && outFile.isRegularFile()) {
                    usedTile = tileSize
                    succeeded = true
                    break
                }
                lastStderr = result.stderr.ifBlank { result.stdout }
                val canRetryOom = attemptIdx < tileFallbackOrder.lastIndex && isVramOrTileFailure(lastStderr, result.exitCode)
                if (!canRetryOom) {
                    throw AssetBridgeException(
                        "NCNN process failed (exit ${result.exitCode}): ${lastStderr.take(400)}",
                        retryable = false,
                    )
                }
            }

            if (!succeeded || !outFile.isRegularFile()) {
                throw AssetBridgeException("NCNN failed across all tile fallback sizes: ${lastStderr.take(400)}")
            }

            onProgress(0.85f, "Finalizing straight alpha")
            val rawOut = AssetBridgeImageIo.decodeImage(Files.readAllBytes(outFile))
            val finalized = AlphaSafePipeline.finalizeOutput(
                prepared = prepared,
                sourceOriginal = input.raster,
                rawOutput = rawOut,
                targetWidth = input.resolvedTargetWidth,
                targetHeight = input.resolvedTargetHeight,
                autoCorrectSmallDrift = false,
                checkpoint = checkpoint,
            )
            onProgress(1.0f, "Complete")
            BridgeItemOutput(
                raster = finalized.raster,
                providerMeta = buildJsonObject {
                    put("runtimeId", runtimeId)
                    put("modelId", modelId)
                    put("ncnnScale", runScale)
                    put("usedTileSize", usedTile)
                    if (engineKind != NcnnEngineKind.REALESRGAN) {
                        put("denoiseLevel", effectiveDenoise)
                    }
                },
                warnings = finalized.warnings,
                alignmentDriftPx = finalized.alignment.maxDriftPx,
                alignmentIoU = finalized.alignment.silhouetteIoU,
            )
        } finally {
            deleteRecursively(workDir)
        }
    }

    enum class NcnnEngineKind {
        REALESRGAN,
        REALCUGAN,
        WAIFU2X,
    }

    fun classifyEngine(runtimeId: String): NcnnEngineKind = when {
        runtimeId.contains("realcugan", ignoreCase = true) -> NcnnEngineKind.REALCUGAN
        runtimeId.contains("waifu2x", ignoreCase = true) -> NcnnEngineKind.WAIFU2X
        else -> NcnnEngineKind.REALESRGAN
    }

    /** Resolves runtimeId automatically from modelId when present in the manifest, preventing model/runtime mismatch. */
    fun resolveRuntimeId(config: JsonObject): String {
        val explicitRuntime = config.str("runtimeId")
        val modelId = config.str("modelId")
        val modelRuntime = modelId?.let(installer::runtimeIdForModel)
        return modelRuntime ?: explicitRuntime ?: DEFAULT_RUNTIME_ID
    }

    private fun resolveExecutable(config: JsonObject, runtimeId: String): Path? {
        config.str("executablePath")?.let { p ->
            val path = Path.of(p)
            if (path.isRegularFile()) return path
        }
        return installer.executablePath(runtimeId)
    }

    private fun resolveModelDir(config: JsonObject, modelId: String): Path? {
        config.str("modelDir")?.let { p ->
            val path = Path.of(p)
            if (path.isDirectory()) return path
        }
        return installer.modelDirectory(modelId)
    }

    private fun defaultModelFor(runtimeId: String): String = when (classifyEngine(runtimeId)) {
        NcnnEngineKind.REALCUGAN -> "realcugan-se"
        NcnnEngineKind.WAIFU2X -> "waifu2x-cunet"
        NcnnEngineKind.REALESRGAN -> "realesrgan-x4plus-anime"
    }

    fun snapDenoiseLevel(requested: Int, modelMeta: ModelEntry?): Int {
        val clamped = requested.coerceIn(-1, 3)
        val allowed = modelMeta?.supportedDenoiseLevels
        if (allowed.isNullOrEmpty()) return clamped
        if (clamped in allowed) return clamped
        return allowed.minByOrNull { abs(it - clamped) } ?: clamped
    }

    fun chooseNcnnScale(requestedScale: Int, nativeScale: Int?, supportedScales: List<Int>?): Int {
        val req = requestedScale.coerceIn(1, 4)
        if (supportedScales != null && supportedScales.isNotEmpty()) {
            if (req !in supportedScales) {
                return (nativeScale ?: supportedScales.max()).coerceIn(1, 4)
            }
            if (nativeScale == 4 && req == 2 && 3 !in supportedScales) {
                // Models like realesrgan-x4plus-anime / realesrgan-x4plus only ship 4x weights;
                // run natively at 4x and Lanczos-3 downsample to exact 2x in finalizeOutput.
                return 4
            }
            return req
        }
        return (nativeScale ?: req).coerceIn(1, 4)
    }

    fun buildTileFallbackChain(initialTile: Int): List<Int> {
        val chain = mutableListOf(initialTile)
        for (fallback in listOf(256, 128, 64)) {
            if (initialTile == 0 || fallback < initialTile) {
                chain += fallback
            }
        }
        return chain.distinct()
    }

    fun buildArgv(
        exe: Path,
        inFile: Path,
        outFile: Path,
        scale: Int,
        tileSize: Int,
        modelDir: Path?,
        modelName: String,
        engineKind: NcnnEngineKind,
        denoiseLevel: Int,
        gpuId: String?,
        tta: Boolean,
    ): List<String> = buildList {
        add(exe.toAbsolutePath().toString())
        add("-i"); add(inFile.toAbsolutePath().toString())
        add("-o"); add(outFile.toAbsolutePath().toString())
        add("-s"); add(scale.toString())
        add("-t"); add(tileSize.toString())
        if (modelDir != null) {
            add("-m"); add(modelDir.toAbsolutePath().toString())
        }
        when (engineKind) {
            NcnnEngineKind.REALESRGAN -> {
                add("-n"); add(modelName)
            }
            NcnnEngineKind.REALCUGAN, NcnnEngineKind.WAIFU2X -> {
                add("-n"); add(denoiseLevel.toString())
            }
        }
        if (!gpuId.isNullOrBlank()) {
            add("-g"); add(gpuId)
        }
        if (tta) {
            add("-x")
        }
        add("-f"); add("png")
    }

    private fun isVramOrTileFailure(output: String, exitCode: Int): Boolean {
        if (exitCode == 0) return false
        val lower = output.lowercase()
        return "vkallocatememory" in lower ||
            "out of memory" in lower ||
            "oom" in lower ||
            "vulkan" in lower ||
            "memory" in lower ||
            "tile" in lower ||
            exitCode == -1073741819 || // Windows access violation often seen on Vulkan OOM
            exitCode == 137
    }

    private data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runProcess(
        argv: List<String>,
        workingDir: Path?,
        timeoutSeconds: Long,
        checkpoint: () -> Unit,
    ): ProcessResult {
        val pb = ProcessBuilder(argv)
        if (workingDir != null && workingDir.isDirectory()) {
            pb.directory(workingDir.toFile())
        }
        val process = pb.start()
        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()
        val outThread = Thread {
            runQuietly {
                process.inputStream.bufferedReader().use { reader ->
                    reader.forEachLine { line -> if (stdoutBuf.length < 16_384) stdoutBuf.appendLine(line) }
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runQuietly {
                process.errorStream.bufferedReader().use { reader ->
                    reader.forEachLine { line -> if (stderrBuf.length < 16_384) stderrBuf.appendLine(line) }
                }
            }
        }.apply { isDaemon = true; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        try {
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                checkpoint()
                if (System.nanoTime() > deadline) {
                    process.destroyForcibly()
                    throw AssetBridgeException("NCNN process timed out after ${timeoutSeconds}s", retryable = true)
                }
            }
        } catch (t: Throwable) {
            if (process.isAlive) process.destroyForcibly()
            throw t
        } finally {
            outThread.join(500)
            errThread.join(500)
        }
        return ProcessResult(process.exitValue(), stdoutBuf.toString().trim(), stderrBuf.toString().trim())
    }

    private fun deleteRecursively(dir: Path) {
        if (!dir.exists()) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
        }
    }

    companion object {
        const val ID = "builtin_ncnn"
        const val DEFAULT_RUNTIME_ID = "realesrgan-ncnn"
    }
}
