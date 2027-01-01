/** Non-blocking cross-platform GPU/CPU hardware detector for NCNN-Vulkan defaults. */
package io.github.psd2live.application.assetbridge

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/**
 * Snapshot of the local machine's compute hardware and recommended local NCNN upscaling defaults.
 */
data class HardwareProfile(
    val os: String,
    val arch: String,
    val gpuName: String,
    val gpuVendor: String,
    val vramMb: Int,
    val hasDiscreteGpu: Boolean,
    val cpuCores: Int,
    val recommendedModelId: String,
    val recommendedTileSize: Int,
    val summaryText: String,
    val vulkanLikelyAvailable: Boolean = hasDiscreteGpu || vramMb > 0,
)

/** Parsed GPU adapter candidate discovered during hardware probing. */
data class DetectedGpuAdapter(
    val name: String,
    val vendor: String,
    val vramMb: Int,
    val isDiscrete: Boolean,
)

/**
 * Non-blocking cross-platform hardware detector for local NCNN-Vulkan model & tile size recommendation.
 *
 * Probes OS/architecture, CPU cores, GPU adapter/vendor/VRAM via native OS tools
 * (Windows PowerShell/CIM `Win32_VideoController`, macOS `system_profiler SPDisplaysDataType`,
 * Linux `lspci`), and Vulkan readiness hints without blocking the UI thread.
 */
object HardwareDetector {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val PROBE_TIMEOUT_MS = 3_500L

    /** Runs a non-blocking hardware probe on [Dispatchers.IO], emitting sanitized step logs to [onLog]. */
    suspend fun detect(
        onLog: (BridgeLogEntry) -> Unit = {},
    ): HardwareProfile = withContext(Dispatchers.IO) {
        val osRaw = System.getProperty("os.name").orEmpty().ifBlank { "Unknown OS" }
        val archRaw = System.getProperty("os.arch").orEmpty().ifBlank { "unknown" }
        val osNormalized = normalizeOs(osRaw)
        val archNormalized = normalizeArch(archRaw)
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

        onLog(BridgeLogEntry.info("Probing local hardware ($osNormalized / $archNormalized, $cpuCores CPU cores)..."))

        val adapters = when (osNormalized) {
            "windows" -> probeWindowsGpus(onLog)
            "macos" -> probeMacOsGpus(onLog)
            else -> probeLinuxGpus(onLog)
        }

        val best = selectBestAdapter(adapters)
        val gpuName = best?.name ?: "Unknown / CPU Fallback"
        val gpuVendor = best?.vendor ?: "Unknown"
        val vramMb = best?.vramMb ?: 0
        val hasDiscreteGpu = best?.isDiscrete ?: false
        val vulkanHint = detectVulkanHint(osNormalized, best)
        val (recModelId, recTileSize) = recommendFor(
            vramMb = vramMb,
            hasDiscreteGpu = hasDiscreteGpu,
            gpuVendor = gpuVendor,
            os = osNormalized,
        )
        val summary = buildSummaryText(
            os = osNormalized,
            arch = archNormalized,
            gpuName = gpuName,
            vramMb = vramMb,
            cpuCores = cpuCores,
            vulkanLikelyAvailable = vulkanHint,
            recommendedModelId = recModelId,
            recommendedTileSize = recTileSize,
        )

        val profile = HardwareProfile(
            os = osNormalized,
            arch = archNormalized,
            gpuName = gpuName,
            gpuVendor = gpuVendor,
            vramMb = vramMb,
            hasDiscreteGpu = hasDiscreteGpu,
            cpuCores = cpuCores,
            recommendedModelId = recModelId,
            recommendedTileSize = recTileSize,
            summaryText = summary,
            vulkanLikelyAvailable = vulkanHint,
        )

        if (best != null) {
            onLog(
                BridgeLogEntry.success(
                    "Detected GPU: $gpuName ($gpuVendor${if (vramMb > 0) ", ${formatVram(vramMb)}" else ""}) -> recommended $recModelId (tile=$recTileSize)",
                ),
            )
        } else {
            onLog(
                BridgeLogEntry.warn(
                    "No dedicated GPU detected; defaulting to lightweight $recModelId (tile=$recTileSize)",
                ),
            )
        }
        profile
    }

    fun normalizeOs(osName: String): String {
        val lower = osName.lowercase()
        return when {
            "win" in lower -> "windows"
            "mac" in lower || "darwin" in lower -> "macos"
            "linux" in lower -> "linux"
            else -> lower.ifBlank { "unknown" }
        }
    }

    fun normalizeArch(osArch: String): String {
        val lower = osArch.lowercase()
        return when {
            lower == "amd64" || lower == "x86_64" -> "x86_64"
            lower.startsWith("aarch64") || lower.startsWith("arm64") -> "arm64"
            else -> lower.ifBlank { "unknown" }
        }
    }

    /** Recommends `(modelId, tileSize)` based on detected GPU class and VRAM budget. */
    fun recommendFor(
        vramMb: Int,
        hasDiscreteGpu: Boolean,
        gpuVendor: String,
        os: String,
    ): Pair<String, Int> {
        val isAppleSilicon = os == "macos" && gpuVendor.equals("Apple", ignoreCase = true)
        return when {
            hasDiscreteGpu && vramMb >= 6144 -> "realesrgan-x4plus-anime" to 0
            isAppleSilicon && vramMb >= 12288 -> "realesrgan-x4plus-anime" to 0
            hasDiscreteGpu && vramMb >= 3072 -> "realesrgan-x4plus-anime" to 256
            isAppleSilicon -> "realesrgan-x4plus-anime" to 256
            hasDiscreteGpu && vramMb >= 1536 -> "realesr-animevideov3" to 128
            vramMb >= 2048 -> "realesr-animevideov3" to 128
            else -> "waifu2x-upconv7-anime" to 64
        }
    }

    fun buildSummaryText(
        os: String,
        arch: String,
        gpuName: String,
        vramMb: Int,
        cpuCores: Int,
        vulkanLikelyAvailable: Boolean,
        recommendedModelId: String,
        recommendedTileSize: Int,
    ): String {
        val vramPart = if (vramMb > 0) " (${formatVram(vramMb)})" else ""
        val vulkanPart = if (vulkanLikelyAvailable) "Vulkan" else "CPU/Software"
        val tilePart = if (recommendedTileSize == 0) "auto" else "${recommendedTileSize}px"
        return "$gpuName$vramPart | $cpuCores cores | $os/$arch | $vulkanPart -> $recommendedModelId (tile: $tilePart)"
    }

    fun selectBestAdapter(adapters: List<DetectedGpuAdapter>): DetectedGpuAdapter? {
        if (adapters.isEmpty()) return null
        return adapters
            .filterNot { isSoftwareAdapter(it.name) }
            .ifEmpty { adapters }
            .maxWithOrNull(
                compareBy<DetectedGpuAdapter> { it.isDiscrete }
                    .thenBy { it.vramMb }
                    .thenBy { vendorPriority(it.vendor) },
            )
    }

    private fun vendorPriority(vendor: String): Int = when (vendor.lowercase()) {
        "nvidia" -> 4
        "amd" -> 3
        "apple" -> 3
        "intel" -> 2
        else -> 1
    }

    fun classifyVendor(name: String, rawVendor: String = ""): String {
        val combined = "$name $rawVendor".lowercase()
        return when {
            "nvidia" in combined || "geforce" in combined || "rtx" in combined || "gtx" in combined || "quadro" in combined -> "NVIDIA"
            "amd" in combined || "radeon" in combined || "ati " in combined || "advanced micro devices" in combined -> "AMD"
            "apple" in combined -> "Apple"
            "intel" in combined || "iris" in combined || "uhd" in combined || "arc" in combined -> "Intel"
            "microsoft" in combined || "basic render" in combined || "llvmpipe" in combined || "vmware" in combined || "virtualbox" in combined -> "Software"
            else -> rawVendor.trim().ifBlank { "Unknown" }
        }
    }

    fun isDiscreteGpu(name: String, vendor: String, vramMb: Int): Boolean {
        val lower = name.lowercase()
        if (isSoftwareAdapter(name)) return false
        return when (vendor.lowercase()) {
            "nvidia" -> true
            "amd" -> !("radeon(tm) graphics" in lower && vramMb <= 1024) &&
                !("vega 3" in lower || "vega 6" in lower || "vega 7" in lower || "vega 8" in lower)
            "intel" -> "arc" in lower
            "apple" -> false // Unified memory SoC GPU (handled specially in recommendFor)
            else -> vramMb >= 2048
        }
    }

    private fun isSoftwareAdapter(name: String): Boolean {
        val lower = name.lowercase()
        return "microsoft basic" in lower ||
            "remote display" in lower ||
            "parsec" in lower ||
            "virtual" in lower ||
            "llvmpipe" in lower ||
            "swiftshader" in lower ||
            "citrix" in lower ||
            "oray" in lower ||
            "sunlogin" in lower ||
            "idd sample" in lower
    }

    private fun probeWindowsGpus(onLog: (BridgeLogEntry) -> Unit): List<DetectedGpuAdapter> {
        // Query Win32_VideoController and enrich with 64-bit registry qwMemorySize to avoid the 4 GiB UInt32 cap.
        val script = """
            ${'$'}ErrorActionPreference = 'SilentlyContinue'
            ${'$'}regMap = @{}
            Get-ItemProperty 'HKLM:\SYSTEM\ControlSet001\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}\0*' | ForEach-Object {
                if (${'$'}_.DriverDesc -and ${'$'}_.'HardwareInformation.qwMemorySize') {
                    ${'$'}regMap[${'$'}_.DriverDesc.Trim()] = [int64]${'$'}_.'HardwareInformation.qwMemorySize'
                }
            }
            ${'$'}gpus = Get-CimInstance Win32_VideoController | ForEach-Object {
                ${'$'}n = (${'$'}_.Name | Out-String).Trim()
                ${'$'}ram = [int64]${'$'}_.AdapterRAM
                if (${'$'}regMap.ContainsKey(${'$'}n) -and ${'$'}regMap[${'$'}n] -gt ${'$'}ram) { ${'$'}ram = ${'$'}regMap[${'$'}n] }
                [PSCustomObject]@{ Name = ${'$'}n; AdapterRAM = ${'$'}ram; AdapterCompatibility = ${'$'}_.AdapterCompatibility }
            }
            ${'$'}gpus | ConvertTo-Json -Compress
        """.trimIndent()
        val out = runProbeCommand(
            listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script),
        )
        if (out.isNullOrBlank()) {
            onLog(BridgeLogEntry.warn("Windows Win32_VideoController probe returned no output"))
            return emptyList()
        }
        return parseWindowsGpuJson(out)
    }

    fun parseWindowsGpuJson(rawJson: String): List<DetectedGpuAdapter> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return emptyList()
        val items: List<JsonObject> = when (element) {
            is JsonArray -> element.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(element)
            else -> emptyList()
        }
        return items.mapNotNull { obj ->
            val name = obj["Name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            val compat = obj["AdapterCompatibility"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val ramBytes = obj["AdapterRAM"]?.jsonPrimitive?.longOrNull ?: 0L
            val vramMb = if (ramBytes > 0L) (ramBytes / (1024L * 1024L)).toInt().coerceAtLeast(0) else 0
            val vendor = classifyVendor(name, compat)
            DetectedGpuAdapter(
                name = name,
                vendor = vendor,
                vramMb = vramMb,
                isDiscrete = isDiscreteGpu(name, vendor, vramMb),
            )
        }
    }

    private fun probeMacOsGpus(onLog: (BridgeLogEntry) -> Unit): List<DetectedGpuAdapter> {
        val out = runProbeCommand(listOf("system_profiler", "SPDisplaysDataType"))
        if (out.isNullOrBlank()) {
            onLog(BridgeLogEntry.warn("macOS system_profiler probe returned no output"))
            return emptyList()
        }
        val sysMemMb = runProbeCommand(listOf("sysctl", "-n", "hw.memsize"))
            ?.trim()?.toLongOrNull()?.let { (it / (1024L * 1024L)).toInt() } ?: 0
        return parseMacOsProfilerOutput(out, systemUnifiedMemoryMb = sysMemMb)
    }

    fun parseMacOsProfilerOutput(
        output: String,
        systemUnifiedMemoryMb: Int = 0,
    ): List<DetectedGpuAdapter> {
        val results = mutableListOf<DetectedGpuAdapter>()
        var currentName: String? = null
        var currentVendor = ""
        var currentVramMb = 0

        fun flush() {
            val name = currentName?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val vendor = classifyVendor(name, currentVendor)
            val resolvedVram = if (currentVramMb > 0) {
                currentVramMb
            } else if (vendor.equals("Apple", ignoreCase = true) && systemUnifiedMemoryMb > 0) {
                // Apple Silicon shares unified memory; allocate ~75% as practical Metal/MoltenVK budget
                (systemUnifiedMemoryMb * 3) / 4
            } else {
                0
            }
            results += DetectedGpuAdapter(
                name = name,
                vendor = vendor,
                vramMb = resolvedVram,
                isDiscrete = isDiscreteGpu(name, vendor, resolvedVram),
            )
        }

        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("Chipset Model:", ignoreCase = true) -> {
                    flush()
                    currentName = line.substringAfter(':').trim()
                    currentVendor = ""
                    currentVramMb = 0
                }
                line.startsWith("Vendor:", ignoreCase = true) -> {
                    currentVendor = line.substringAfter(':').trim()
                }
                line.startsWith("VRAM", ignoreCase = true) && ':' in line -> {
                    currentVramMb = parseMemoryStringToMb(line.substringAfter(':').trim())
                }
            }
        }
        flush()
        return results
    }

    private fun probeLinuxGpus(onLog: (BridgeLogEntry) -> Unit): List<DetectedGpuAdapter> {
        // Optional fast path: nvidia-smi reports exact VRAM in MiB when NVIDIA drivers are present
        val nvidiaOut = runProbeCommand(
            listOf("nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"),
        )
        val nvidiaAdapters = parseNvidiaSmiOutput(nvidiaOut.orEmpty())
        if (nvidiaAdapters.isNotEmpty()) return nvidiaAdapters

        val lspciOut = runProbeCommand(listOf("lspci"))
        if (lspciOut.isNullOrBlank()) {
            onLog(BridgeLogEntry.warn("Linux lspci probe returned no output"))
            return emptyList()
        }
        val drmVramMb = readLinuxDrmVramMb()
        return parseLinuxLspciOutput(lspciOut, fallbackVramMb = drmVramMb)
    }

    fun parseNvidiaSmiOutput(output: String): List<DetectedGpuAdapter> {
        return output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && ',' in it }
            .mapNotNull { line ->
                val parts = line.split(',', limit = 2)
                val name = parts[0].trim()
                val vram = parts[1].trim().toDoubleOrNull()?.toInt() ?: 0
                if (name.isEmpty()) null
                else DetectedGpuAdapter(
                    name = name,
                    vendor = "NVIDIA",
                    vramMb = vram,
                    isDiscrete = !isSoftwareAdapter(name),
                )
            }
            .toList()
    }

    fun parseLinuxLspciOutput(
        output: String,
        fallbackVramMb: Int = 0,
    ): List<DetectedGpuAdapter> {
        val gpuPattern = Regex("""(?i)(?:VGA compatible controller|3D controller|Display controller):\s*(.+)""")
        return output.lineSequence().mapNotNull { line ->
            val match = gpuPattern.find(line) ?: return@mapNotNull null
            val rawName = match.groupValues[1].trim().replace(Regex("""\s*\(rev [^)]+\)\s*$"""), "")
            val vendor = classifyVendor(rawName)
            val discrete = isDiscreteGpu(rawName, vendor, fallbackVramMb)
            val vram = if (discrete && fallbackVramMb > 0) fallbackVramMb else 0
            DetectedGpuAdapter(
                name = rawName,
                vendor = vendor,
                vramMb = vram,
                isDiscrete = discrete,
            )
        }.toList()
    }

    private fun readLinuxDrmVramMb(): Int {
        val drmRoot = Path.of("/sys/class/drm")
        if (!drmRoot.isDirectory()) return 0
        var bestMb = 0
        runBestEffort("HardwareDetector.readLinuxDrmVramMb") {
            Files.list(drmRoot).use { stream ->
                stream.forEach { card ->
                    val vramFile = card.resolve("device").resolve("mem_info_vram_total")
                    if (vramFile.exists()) {
                        val bytes = runCatching { Files.readString(vramFile).trim().toLong() }.getOrDefault(0L)
                        val mb = (bytes / (1024L * 1024L)).toInt()
                        if (mb > bestMb) bestMb = mb
                    }
                }
            }
        }
        return bestMb
    }

    private fun detectVulkanHint(os: String, adapter: DetectedGpuAdapter?): Boolean {
        if (adapter == null || isSoftwareAdapter(adapter.name)) return false
        return when (os) {
            "windows" -> {
                val sysRoot = System.getenv("SystemRoot") ?: "C:\\Windows"
                val dll = Path.of(sysRoot, "System32", "vulkan-1.dll")
                dll.exists() || adapter.isDiscrete || adapter.vendor in setOf("NVIDIA", "AMD", "Intel")
            }
            "macos" -> true // NCNN-Vulkan macOS builds bundle MoltenVK over Metal
            else -> {
                val hasIcd = Path.of("/usr/share/vulkan/icd.d").isDirectory() ||
                    Path.of("/etc/vulkan/icd.d").isDirectory()
                hasIcd || adapter.isDiscrete || adapter.vendor in setOf("NVIDIA", "AMD", "Intel")
            }
        }
    }

    fun parseMemoryStringToMb(text: String): Int {
        val match = Regex("""(\d+(?:\.\d+)?)\s*(GB|GiB|MB|MiB)""", RegexOption.IGNORE_CASE).find(text) ?: return 0
        val value = match.groupValues[1].toDoubleOrNull() ?: return 0
        val unit = match.groupValues[2].uppercase()
        return when {
            unit.startsWith("G") -> (value * 1024.0).toInt()
            else -> value.toInt()
        }
    }

    private fun formatVram(vramMb: Int): String =
        if (vramMb >= 1024) String.format("%.1f GB VRAM", vramMb / 1024.0) else "$vramMb MB VRAM"

    private fun runProbeCommand(argv: List<String>): String? {
        return runCatching {
            val pb = ProcessBuilder(argv)
            pb.redirectErrorStream(false)
            val process = pb.start()
            val outBuf = StringBuilder()
            val reader = Thread {
                runQuietly {
                    process.inputStream.bufferedReader().use { r ->
                        r.forEachLine { line ->
                            if (outBuf.length < 65_536) outBuf.appendLine(line)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return null
            }
            reader.join(500)
            if (process.exitValue() == 0) outBuf.toString().trim() else null
        }.getOrNull()
    }
}
