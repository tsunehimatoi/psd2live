/**
 * Verifies GPU/hardware output parsing across Windows, macOS, and Linux,
 * model/tile recommendation tiers, and live probe logging.
 */
package io.github.psd2live.application.assetbridge

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardwareDetectorTest {
    @Test
    fun parsesWindowsCimJsonAndPrefersDiscreteGpuOverSoftwareAndIntegrated() {
        val raw = """
            [
              {"Name":"Microsoft Basic Display Adapter","AdapterRAM":0,"AdapterCompatibility":"(Standard display types)"},
              {"Name":"Intel(R) UHD Graphics 770","AdapterRAM":1073741824,"AdapterCompatibility":"Intel Corporation"},
              {"Name":"NVIDIA GeForce RTX 4070","AdapterRAM":12884901888,"AdapterCompatibility":"NVIDIA"}
            ]
        """.trimIndent()
        val adapters = HardwareDetector.parseWindowsGpuJson(raw)
        assertEquals(3, adapters.size)
        val best = HardwareDetector.selectBestAdapter(adapters)!!
        assertEquals("NVIDIA GeForce RTX 4070", best.name)
        assertEquals("NVIDIA", best.vendor)
        assertEquals(12288, best.vramMb)
        assertTrue(best.isDiscrete)

        val (modelId, tile) = HardwareDetector.recommendFor(best.vramMb, best.isDiscrete, best.vendor, "windows")
        assertEquals("realesrgan-x4plus-anime", modelId)
        assertEquals(0, tile)
    }

    @Test
    fun parsesMacOsSystemProfilerForAppleSiliconAndDiscreteGpus() {
        val appleSample = """
            Graphics/Displays:

                Apple M3 Max:
                  Chipset Model: Apple M3 Max
                  Type: GPU
                  Bus: Built-In
                  Vendor: Apple (0x106b)
                  Metal Support: Metal 3
        """.trimIndent()
        val appleGpus = HardwareDetector.parseMacOsProfilerOutput(appleSample, systemUnifiedMemoryMb = 32768)
        assertEquals(1, appleGpus.size)
        assertEquals("Apple", appleGpus[0].vendor)
        assertEquals(24576, appleGpus[0].vramMb)
        val (recModel, recTile) = HardwareDetector.recommendFor(appleGpus[0].vramMb, appleGpus[0].isDiscrete, appleGpus[0].vendor, "macos")
        assertEquals("realesrgan-x4plus-anime", recModel)
        assertEquals(0, recTile)

        val amdSample = """
            AMD Radeon Pro 5500M:
              Chipset Model: AMD Radeon Pro 5500M
              Vendor: AMD
              VRAM (Total): 4 GB
        """.trimIndent()
        val amdGpus = HardwareDetector.parseMacOsProfilerOutput(amdSample)
        assertEquals(1, amdGpus.size)
        assertEquals(4096, amdGpus[0].vramMb)
        assertTrue(amdGpus[0].isDiscrete)
        val (amdModel, amdTile) = HardwareDetector.recommendFor(amdGpus[0].vramMb, amdGpus[0].isDiscrete, amdGpus[0].vendor, "macos")
        assertEquals("realesrgan-x4plus-anime", amdModel)
        assertEquals(256, amdTile)
    }

    @Test
    fun parsesLinuxLspciAndNvidiaSmiOutputs() {
        val lspci = """
            00:02.0 VGA compatible controller: Intel Corporation AlderLake-S GT1 (rev 0c)
            01:00.0 VGA compatible controller: NVIDIA Corporation AD104 [GeForce RTX 4070 Ti] (rev a1)
        """.trimIndent()
        val parsed = HardwareDetector.parseLinuxLspciOutput(lspci, fallbackVramMb = 12288)
        assertEquals(2, parsed.size)
        val best = HardwareDetector.selectBestAdapter(parsed)!!
        assertEquals("NVIDIA", best.vendor)
        assertTrue(best.isDiscrete)

        val smi = "NVIDIA GeForce RTX 3060, 12288\n"
        val smiParsed = HardwareDetector.parseNvidiaSmiOutput(smi)
        assertEquals(1, smiParsed.size)
        assertEquals(12288, smiParsed[0].vramMb)
    }

    @Test
    fun recommendationTiersFallbackCleanlyForLowVramAndNoGpu() {
        val (midModel, midTile) = HardwareDetector.recommendFor(vramMb = 2048, hasDiscreteGpu = true, gpuVendor = "NVIDIA", os = "windows")
        assertEquals("realesr-animevideov3", midModel)
        assertEquals(128, midTile)

        val (lowModel, lowTile) = HardwareDetector.recommendFor(vramMb = 512, hasDiscreteGpu = false, gpuVendor = "Intel", os = "windows")
        assertEquals("waifu2x-upconv7-anime", lowModel)
        assertEquals(64, lowTile)

        assertFalse(HardwareDetector.isDiscreteGpu("Microsoft Basic Render Driver", "Software", 0))
    }

    @org.junit.jupiter.api.Tag("integration")
    @Test
    fun liveDetectReturnsValidProfileAndEmitsSanitizedLogs() = runBlocking {
        val logs = mutableListOf<BridgeLogEntry>()
        val profile = HardwareDetector.detect(onLog = { logs += it })
        assertTrue(profile.os.isNotBlank())
        assertTrue(profile.arch.isNotBlank())
        assertTrue(profile.cpuCores >= 1)
        assertTrue(profile.summaryText.isNotBlank())
        assertTrue(profile.recommendedModelId in AssetRuntimeInstaller.loadBundledManifest().models.map { it.id })
        assertTrue(logs.size >= 2, "Expected probe start and result log entries")
    }
}
