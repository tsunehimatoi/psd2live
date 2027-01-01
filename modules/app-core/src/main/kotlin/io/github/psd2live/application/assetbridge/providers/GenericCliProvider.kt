/**
 * Generic local CLI image bridge adapter driven by an explicit `argv` template.
 * Invokes `ProcessBuilder` directly without shell expansion and rejects control characters.
 */
package io.github.psd2live.application.assetbridge.providers

import io.github.psd2live.application.assetbridge.AlphaHandlingMode
import io.github.psd2live.application.assetbridge.AlphaSafePipeline
import io.github.psd2live.application.assetbridge.AssetBridgeConstants
import io.github.psd2live.application.assetbridge.AssetBridgeException
import io.github.psd2live.application.assetbridge.AssetBridgeImageIo
import io.github.psd2live.application.assetbridge.AssetTaskKind
import io.github.psd2live.application.assetbridge.BridgeCapabilities
import io.github.psd2live.application.assetbridge.BridgeItemInput
import io.github.psd2live.application.assetbridge.BridgeItemOutput
import io.github.psd2live.application.assetbridge.ExecutionMode
import io.github.psd2live.application.assetbridge.ImageBridgeProvider
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.bool
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.int
import io.github.psd2live.application.assetbridge.providers.ProviderHttpSupport.str
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Safe generic local CLI adapter driven by an explicit `argv` template
 * (`{input}`, `{output}`, `{scale}`, `{model}`, `{width}`, `{height}`, `{prompt}`).
 *
 * Strictly invokes `ProcessBuilder(List<String>)` with zero shell invocation and rejects
 * any control characters (`\u0000`, `\r`, `\n`) in executable or argument tokens.
 */
class GenericCliProvider : ImageBridgeProvider {
    override val id: String = ID
    override val isLocal: Boolean = true
    override val capabilities: BridgeCapabilities = BridgeCapabilities(
        supportedTasks = setOf(AssetTaskKind.UPSCALE, AssetTaskKind.VECTORIZE),
        supportedScales = setOf(1, 2, 3, 4),
        supportsCustomPrompt = true,
        nativeAlpha = false,
        executionMode = ExecutionMode.LOCAL_CLI,
        maxInputSide = 4096,
        maxOutputPixels = AssetBridgeConstants.MAX_OUTPUT_PIXELS,
        defaultAlphaMode = AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED,
    )

    override fun validateConfig(config: JsonObject): List<String> {
        val errors = mutableListOf<String>()
        val exe = config.str("executable")
        if (exe.isNullOrBlank()) {
            errors += "executable is required for generic_cli"
        } else if (exe.any { it == '\u0000' || it == '\r' || it == '\n' }) {
            errors += "executable contains forbidden control characters"
        }
        val args = parseArgsTemplate(config)
        if (args.isEmpty()) {
            errors += "argsTemplate must be a non-empty JSON string array containing {input} and {output}"
        } else {
            if (args.any { arg -> arg.any { it == '\u0000' || it == '\r' || it == '\n' } }) {
                errors += "argsTemplate contains forbidden control characters"
            }
            if (args.none { "{input}" in it } || args.none { "{output}" in it }) {
                errors += "argsTemplate must reference both {input} and {output}"
            }
        }
        return errors
    }

    override suspend fun testConnection(config: JsonObject): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val validation = validateConfig(config)
            if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))
            val exe = config.str("executable")!!
            val exePath = Path.of(exe)
            if (exePath.isAbsolute && !exePath.isRegularFile()) {
                throw AssetBridgeException("Executable file does not exist: $exePath")
            }
            "CLI configured: $exe"
        }
    }

    override suspend fun execute(
        input: BridgeItemInput,
        config: JsonObject,
        onProgress: (Float, String) -> Unit,
        checkpoint: () -> Unit,
    ): BridgeItemOutput = withContext(Dispatchers.IO) {
        checkpoint()
        val validation = validateConfig(config)
        if (validation.isNotEmpty()) throw AssetBridgeException(validation.joinToString("; "))

        val exe = config.str("executable")!!
        val argsTemplate = parseArgsTemplate(config)
        val model = config.str("model").orEmpty()
        val workingDir = config.str("workingDir")?.let(Path::of)
        val timeoutSeconds = config.int("timeoutSeconds", 300).coerceIn(5, 3600).toLong()
        val nativeAlpha = config.bool("nativeAlpha", false)
        val autoAlign = config.bool("autoCorrectSmallDrift", false)

        val alphaMode = input.alphaMode
            ?: config.str("alphaMode")?.let { runCatching { AlphaHandlingMode.valueOf(it) }.getOrNull() }
            ?: if (nativeAlpha) AlphaHandlingMode.NATIVE_RGBA else AlphaHandlingMode.SPLIT_RGB_ALPHA_BLEED

        val prepared = AlphaSafePipeline.prepareInput(input.raster, alphaMode, checkpoint = checkpoint)
        val workDir = Files.createTempDirectory(AssetBridgeConstants.TEMP_DIR_PREFIX)
        try {
            val inFile = workDir.resolve("input.png").toAbsolutePath()
            val outFile = workDir.resolve("output.png").toAbsolutePath()
            Files.write(inFile, AssetBridgeImageIo.encodePng(prepared.providerRaster))

            val promptText = (input.prompt ?: config.str("prompt").orEmpty())
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\u0000', ' ')
            val replacements = mapOf(
                "{input}" to inFile.toString(),
                "{output}" to outFile.toString(),
                "{scale}" to input.targetScale.toString(),
                "{model}" to model,
                "{width}" to input.resolvedTargetWidth.toString(),
                "{height}" to input.resolvedTargetHeight.toString(),
                "{prompt}" to promptText,
            )

            val argv = buildList {
                add(exe)
                for (token in argsTemplate) {
                    var resolved = token
                    for ((placeholder, value) in replacements) {
                        resolved = resolved.replace(placeholder, value)
                    }
                    add(resolved)
                }
            }
            ProviderHttpSupport.validateArgvNoControlChars(argv)

            onProgress(0.15f, "Running CLI ${Path.of(exe).fileName}")
            val pb = ProcessBuilder(argv)
            if (workingDir != null && workingDir.isDirectory()) {
                pb.directory(workingDir.toFile())
            }
            val process = pb.start()
            val stderrBuf = StringBuilder()
            val stdoutBuf = StringBuilder()
            val outThread = Thread {
                runQuietly {
                    process.inputStream.bufferedReader().use { r ->
                        r.forEachLine { line -> if (stdoutBuf.length < 16_384) stdoutBuf.appendLine(line) }
                    }
                }
            }.apply { isDaemon = true; start() }
            val errThread = Thread {
                runQuietly {
                    process.errorStream.bufferedReader().use { r ->
                        r.forEachLine { line -> if (stderrBuf.length < 16_384) stderrBuf.appendLine(line) }
                    }
                }
            }.apply { isDaemon = true; start() }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            try {
                while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    checkpoint()
                    if (System.nanoTime() > deadline) {
                        process.destroyForcibly()
                        throw AssetBridgeException("CLI process timed out after ${timeoutSeconds}s", retryable = true)
                    }
                }
            } catch (t: Throwable) {
                if (process.isAlive) process.destroyForcibly()
                throw t
            } finally {
                outThread.join(500)
                errThread.join(500)
            }

            val code = process.exitValue()
            if (code != 0) {
                val msg = stderrBuf.toString().ifBlank { stdoutBuf.toString() }.trim().take(400)
                throw AssetBridgeException("CLI process exited with code $code: $msg")
            }
            if (!outFile.isRegularFile()) {
                throw AssetBridgeException("CLI process succeeded (exit 0) but did not create output file: $outFile")
            }

            onProgress(0.85f, "Finalizing CLI output")
            val rawOut = AssetBridgeImageIo.decodeImage(Files.readAllBytes(outFile))
            val finalized = AlphaSafePipeline.finalizeOutput(
                prepared = prepared,
                sourceOriginal = input.raster,
                rawOutput = rawOut,
                targetWidth = input.resolvedTargetWidth,
                targetHeight = input.resolvedTargetHeight,
                autoCorrectSmallDrift = autoAlign,
                checkpoint = checkpoint,
            )
            onProgress(1.0f, "Complete")
            BridgeItemOutput(
                raster = finalized.raster,
                providerMeta = buildJsonObject {
                    put("executable", exe)
                    if (model.isNotBlank()) put("model", model)
                },
                warnings = finalized.warnings,
                alignmentDriftPx = finalized.alignment.maxDriftPx,
                alignmentIoU = finalized.alignment.silhouetteIoU,
            )
        } finally {
            deleteRecursively(workDir)
        }
    }

    private fun parseArgsTemplate(config: JsonObject): List<String> {
        val arr = config["argsTemplate"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { it.jsonPrimitive.contentOrNull }
    }

    private fun deleteRecursively(dir: Path) {
        if (!dir.exists()) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
        }
    }

    companion object {
        const val ID = "generic_cli"
    }
}
