/** Hardware GPU enumeration and per-application GPU selection for Linux (DRM/PRIME) and Windows (DXGI). */
package io.github.psd2live.render

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * A graphics card the system shows (Linux: a DRM card on a PCI bus; Windows: a hardware DXGI adapter).
 *
 * @property id      The card identifier (Linux PCI address such as `0000:01:00.0`, or Windows `Vendor&Device&SubSys`).
 * @property name    The card's marketing name.
 * @property vendor  The PCI vendor ID, as `0x10de`.
 * @property driver  The kernel driver bound to it (`i915`, `amdgpu`, `nvidia`, …), empty when unknown.
 * @property primary Whether the firmware/OS treats it as the default display adapter.
 */
data class GpuDevice(val id: String, val name: String, val vendor: String, val driver: String, val primary: Boolean) {
	/** Mesa's name for the card in `DRI_PRIME`. */
	val primeTag: String get() = "pci-" + id.replace(':', '_').replace('.', '_')

	val integrated: Boolean get() = vendor == INTEL

	companion object {
		const val INTEL = "0x8086"
		const val NVIDIA = "0x10de"
		const val AMD = "0x1002"
	}
}

/** The cards a program can be sent to, and how each system is told which one draws PSD2Live. */
object GraphicsDevices {
	private val listed: List<GpuDevice> by lazy {
		when {
			GraphicsSettings.isLinux -> linuxDevices(File("/sys/class/drm"), names = true)
			GraphicsSettings.isWindows -> windowsDevices()
			else -> emptyList()
		}
	}

	/** The hardware graphics cards available to choose from on Linux and Windows. */
	fun list(): List<GpuDevice> = listed

	/** Enumerates hardware DXGI adapters on Windows via JDK FFM (`dxgi.dll`). */
	internal fun windowsDevices(): List<GpuDevice> {
		if (!GraphicsSettings.isWindows) return emptyList()
		return runCatching { WindowsDxgi.enumerateAdapters() }.getOrDefault(emptyList())
	}

	/** Linux cards under [drm] (`/sys/class/drm`), named by `lspci` when [names]. */
	internal fun linuxDevices(drm: File, names: Boolean): List<GpuDevice> {
		val cards = drm.listFiles { file -> CARD.matches(file.name) }.orEmpty().sortedBy { it.name.removePrefix("card").toIntOrNull() ?: 0 }
		return cards.mapNotNull { card ->
			val device = File(card, "device")
			val address = runCatching { device.canonicalFile.name }.getOrNull()?.takeIf { PCI_ADDRESS.matches(it) } ?: return@mapNotNull null
			val vendor = read(File(device, "vendor")) ?: ""
			val driver = runCatching { File(device, "driver").canonicalFile.name }.getOrNull()?.takeIf { File(device, "driver").exists() } ?: ""
			val primary = read(File(device, "boot_vga")) == "1"
			val name = (if (names) lspciName(address) else null) ?: "${vendorName(vendor)} ($address)"
			GpuDevice(address, name, vendor, driver, primary)
		}.distinctBy { it.id }
	}

	/**
	 * The variables that send OpenGL to the card [choice] names among [devices]: NVIDIA's PRIME render offload for its
	 * own driver, Mesa's `DRI_PRIME` for the others. Empty when the system's card is the one chosen.
	 */
	fun linuxEnvironment(choice: GpuChoice, devices: List<GpuDevice>): Map<String, String> {
		val target = when (choice) {
			GpuChoice.Auto -> null
			is GpuChoice.Device -> devices.firstOrNull { it.id == choice.id }
			GpuChoice.HighPerformance -> devices.filter { !it.primary && !it.integrated }.minByOrNull { if (it.vendor == GpuDevice.NVIDIA || it.vendor == GpuDevice.AMD) 0 else 1 }
			GpuChoice.PowerSaving -> devices.firstOrNull { it.integrated } ?: devices.firstOrNull { it.primary }
		}
		if (target == null || target.primary) return emptyMap()
		return if (target.driver == "nvidia") mapOf("__NV_PRIME_RENDER_OFFLOAD" to "1", "__GLX_VENDOR_LIBRARY_NAME" to "nvidia")
		else mapOf("DRI_PRIME" to target.primeTag)
	}

	/** The value of Windows' per-program graphics preference for [choice]; null leaves the choice to the system. */
	fun windowsPreference(choice: GpuChoice): String? = windowsPreference(choice, listed)

	/** The value of Windows' per-program graphics preference for [choice] against [devices]. */
	fun windowsPreference(choice: GpuChoice, devices: List<GpuDevice>): String? =
		windowsPreference(choice, devices, windowsBuildNumber)

	/**
	 * The value of Windows' per-program graphics preference for [choice] against [devices] on [windowsBuild].
	 * Windows 11 (build >= 22000) requires `GpuPreference=1073741824` (`0x40000000`) alongside `SpecificAdapter`
	 * so the OS honors the adapter; Windows 10 ignores `SpecificAdapter` and falls back to tier 1/2.
	 */
	internal fun windowsPreference(choice: GpuChoice, devices: List<GpuDevice>, windowsBuild: Int): String? = when (choice) {
		GpuChoice.Auto -> null
		GpuChoice.PowerSaving -> "GpuPreference=1;"
		GpuChoice.HighPerformance -> "GpuPreference=2;"
		is GpuChoice.Device -> {
			if (windowsBuild >= WINDOWS_11_BUILD) {
				"SpecificAdapter=${choice.id};GpuPreference=$GPU_PREFERENCE_SPECIFIC_ADAPTER;"
			} else {
				val device = devices.firstOrNull { it.id.equals(choice.id, ignoreCase = true) }
				val tier = if (device?.integrated == true) 1 else 2
				"GpuPreference=$tier;"
			}
		}
	}

	private const val WINDOWS_11_BUILD = 22000
	private const val GPU_PREFERENCE_SPECIFIC_ADAPTER = 1073741824 // 0x40000000

	private val windowsBuildNumber: Int by lazy {
		if (!GraphicsSettings.isWindows) return@lazy 0
		val build = runCatching {
			val ntdll = SymbolLookup.libraryLookup("ntdll", Arena.global())
			val sym = ntdll.find("RtlGetVersion").orElse(null) ?: return@runCatching 0
			val handle = Linker.nativeLinker().downcallHandle(
				sym,
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
			)
			Arena.ofConfined().use { arena ->
				val info = arena.allocate(276L, 4L) // sizeof(RTL_OSVERSIONINFOW)
				info.set(ValueLayout.JAVA_INT, 0L, 276)
				if ((handle.invokeExact(info) as Int) == 0) info.get(ValueLayout.JAVA_INT, 12L) else 0
			}
		}.getOrDefault(0)
		when {
			build > 0 -> build
			System.getProperty("os.name").orEmpty().contains("windows 11", ignoreCase = true) -> WINDOWS_11_BUILD
			else -> 0
		}
	}

	/** The executable Windows keys its per-program graphics preference by (`PSD2Live.exe` or `java.exe`). */
	fun windowsLauncher(): String? {
		if (!GraphicsSettings.isWindows) return null
		return ProcessHandle.current().info().command().orElse(null)
			?.takeIf { it.endsWith(".exe", ignoreCase = true) }
	}

	/**
	 * Writes [choice] as Windows' graphics preference for the current executable (the same setting as
	 * Settings > Display > Graphics) directly via FFM (`advapi32.dll`), read by the driver on next launch.
	 */
	fun applyWindowsPreference(choice: GpuChoice): Boolean {
		val launcher = windowsLauncher() ?: return false
		val value = windowsPreference(choice, list())
		return runCatching { WindowsRegistry.setGpuPreference(launcher, value) }.getOrDefault(false)
	}

	private val CARD = Regex("card\\d+")
	private val PCI_ADDRESS = Regex("[0-9a-fA-F]{4}:[0-9a-fA-F]{2}:[0-9a-fA-F]{2}\\.[0-9a-fA-F]")

	private fun read(file: File): String? = runCatching { file.readText().trim() }.getOrNull()

	private fun vendorName(vendor: String) = when (vendor) {
		GpuDevice.INTEL -> "Intel"
		GpuDevice.NVIDIA -> "NVIDIA"
		GpuDevice.AMD -> "AMD"
		else -> vendor.ifEmpty { "GPU" }
	}

	/** `lspci -mm`'s vendor and device names for [address]; null without `lspci`. */
	private fun lspciName(address: String): String? = runCatching {
		val process = ProcessBuilder("lspci", "-mm", "-s", address).redirectErrorStream(true).start()
		val output = process.inputStream.bufferedReader().readText()
		if (!process.waitFor(2, TimeUnit.SECONDS)) { process.destroy(); return null }
		lspciDeviceName(output)
	}.getOrNull()

	/** The vendor and device of one `lspci -mm` line: `01:00.0 "VGA compatible controller" "NVIDIA Corporation" "AD104 [GeForce RTX 4070]" …`. */
	internal fun lspciDeviceName(line: String): String? {
		val fields = Regex("\"([^\"]*)\"").findAll(line).map { it.groupValues[1] }.toList()
		if (fields.size < 3) return null
		val vendor = fields[1].removeSuffix(" Corporation").removeSuffix(", Inc.").removeSuffix(" Inc.")
		// Most names carry the marketing name in brackets after the chip's.
		val device = Regex("\\[([^\\]]+)]").find(fields[2])?.groupValues?.get(1) ?: fields[2]
		return "$vendor $device".trim()
	}

	/** JDK 25 FFM bridge to `dxgi.dll` for enumerating hardware GPUs on Windows without spawning processes. */
	private object WindowsDxgi {
		private const val DXGI_ERROR_NOT_FOUND = 0x887A0002.toInt()
		private const val DXGI_ADAPTER_FLAG_SOFTWARE = 2
		private const val VTABLE_RELEASE = 2L
		private const val VTABLE_GET_DESC1 = 10L
		private const val VTABLE_ENUM_ADAPTERS1 = 12L
		private const val DESC1_SIZE = 312L

		private val linker = Linker.nativeLinker()
		private val createFactory1 = runCatching {
			val dxgi = SymbolLookup.libraryLookup("dxgi", Arena.global())
			linker.downcallHandle(
				dxgi.find("CreateDXGIFactory1").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
			)
		}.getOrNull()

		fun enumerateAdapters(): List<GpuDevice> {
			val createFn = createFactory1 ?: return emptyList()
			return Arena.ofConfined().use { arena ->
				// IID_IDXGIFactory1 = {770aae78-f26f-4dba-a829-253c83d1b387}
				val iid = arena.allocate(16L, 4L).apply {
					set(ValueLayout.JAVA_INT, 0L, 0x770AAE78)
					set(ValueLayout.JAVA_SHORT, 4L, 0xF26F.toShort())
					set(ValueLayout.JAVA_SHORT, 6L, 0x4DBA.toShort())
					val d4 = byteArrayOf(0xA8.toByte(), 0x29, 0x25, 0x3C, 0x83.toByte(), 0xD1.toByte(), 0xB3.toByte(), 0x87.toByte())
					for (i in d4.indices) set(ValueLayout.JAVA_BYTE, 8L + i, d4[i])
				}
				val factoryOut = arena.allocate(ValueLayout.ADDRESS)
				if ((createFn.invokeExact(iid, factoryOut) as Int) != 0) return@use emptyList()
				val factory = factoryOut.get(ValueLayout.ADDRESS, 0L)
				if (factory == MemorySegment.NULL) return@use emptyList()
				val ptrSize = ValueLayout.ADDRESS.byteSize()
				val factoryVtable = factory.reinterpret(ptrSize).get(ValueLayout.ADDRESS, 0L).reinterpret((VTABLE_ENUM_ADAPTERS1 + 1L) * ptrSize)
				val releaseFactory = linker.downcallHandle(factoryVtable.get(ValueLayout.ADDRESS, VTABLE_RELEASE * ptrSize), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
				val enumAdapters1 = linker.downcallHandle(
					factoryVtable.get(ValueLayout.ADDRESS, VTABLE_ENUM_ADAPTERS1 * ptrSize),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
				)
				val adapterOut = arena.allocate(ValueLayout.ADDRESS)
				val desc = arena.allocate(DESC1_SIZE, 8L)
				val result = ArrayList<GpuDevice>()
				try {
					var index = 0
					while (true) {
						val hr = enumAdapters1.invokeExact(factory, index, adapterOut) as Int
						if (hr == DXGI_ERROR_NOT_FOUND || hr != 0) break
						val adapter = adapterOut.get(ValueLayout.ADDRESS, 0L)
						if (adapter != MemorySegment.NULL) {
							val adapterVtable = adapter.reinterpret(ptrSize).get(ValueLayout.ADDRESS, 0L).reinterpret((VTABLE_GET_DESC1 + 1L) * ptrSize)
							val releaseAdapter = linker.downcallHandle(adapterVtable.get(ValueLayout.ADDRESS, VTABLE_RELEASE * ptrSize), FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
							val getDesc1 = linker.downcallHandle(
								adapterVtable.get(ValueLayout.ADDRESS, VTABLE_GET_DESC1 * ptrSize),
								FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
							)
							try {
								if ((getDesc1.invokeExact(adapter, desc) as Int) == 0) {
									val flags = desc.get(ValueLayout.JAVA_INT, 304L)
									if ((flags and DXGI_ADAPTER_FLAG_SOFTWARE) == 0) {
										val descBytes = ByteArray(256)
										MemorySegment.copy(desc, ValueLayout.JAVA_BYTE, 0L, descBytes, 0, 256)
										val name = String(descBytes, StandardCharsets.UTF_16LE).substringBefore('\u0000').trim()
										val vendorId = desc.get(ValueLayout.JAVA_INT, 256L)
										val deviceId = desc.get(ValueLayout.JAVA_INT, 260L)
										val subSysId = desc.get(ValueLayout.JAVA_INT, 264L)
										val id = "%04X&%04X&%08X".format(Locale.ROOT, vendorId, deviceId, subSysId)
										val vendor = "0x%04x".format(Locale.ROOT, vendorId)
										if (name.isNotEmpty()) {
											result += GpuDevice(id = id, name = name, vendor = vendor, driver = "", primary = result.isEmpty())
										}
									}
								}
							} finally {
								releaseAdapter.invokeExact(adapter) as Int
							}
						}
						index++
					}
				} finally {
					releaseFactory.invokeExact(factory) as Int
				}
				result.distinctBy { it.id }
			}
		}
	}

	/** JDK 25 FFM bridge to `advapi32.dll` for updating `HKCU\Software\Microsoft\DirectX\UserGpuPreferences`. */
	private object WindowsRegistry {
		private const val HKEY_CURRENT_USER = 0x80000001.toInt().toLong()
		private const val KEY_SET_VALUE = 0x0002
		private const val REG_SZ = 1
		private const val ERROR_SUCCESS = 0
		private const val ERROR_FILE_NOT_FOUND = 2
		private const val SUBKEY = "Software\\Microsoft\\DirectX\\UserGpuPreferences"

		private val linker = Linker.nativeLinker()
		private val advapi32 = runCatching { SymbolLookup.libraryLookup("advapi32", Arena.global()) }.getOrNull()

		private val regCreateKeyExW = advapi32?.find("RegCreateKeyExW")?.map {
			linker.downcallHandle(
				it,
				FunctionDescriptor.of(
					ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
					ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
				),
			)
		}?.orElse(null)

		private val regSetValueExW = advapi32?.find("RegSetValueExW")?.map {
			linker.downcallHandle(
				it,
				FunctionDescriptor.of(
					ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
				),
			)
		}?.orElse(null)

		private val regDeleteValueW = advapi32?.find("RegDeleteValueW")?.map {
			linker.downcallHandle(
				it,
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
			)
		}?.orElse(null)

		private val regCloseKey = advapi32?.find("RegCloseKey")?.map {
			linker.downcallHandle(it, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
		}?.orElse(null)

		private fun Arena.allocUtf16(text: String): MemorySegment {
			val bytes = (text + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
			return allocateFrom(ValueLayout.JAVA_BYTE, *bytes)
		}

		fun setGpuPreference(executablePath: String, value: String?): Boolean {
			val createFn = regCreateKeyExW ?: return false
			val setFn = regSetValueExW ?: return false
			val delFn = regDeleteValueW ?: return false
			val closeFn = regCloseKey ?: return false
			return Arena.ofConfined().use { arena ->
				val hKeyOut = arena.allocate(ValueLayout.ADDRESS)
				val subKeySeg = arena.allocUtf16(SUBKEY)
				val openRc = createFn.invokeExact(
					MemorySegment.ofAddress(HKEY_CURRENT_USER),
					subKeySeg,
					0,
					MemorySegment.NULL,
					0,
					KEY_SET_VALUE,
					MemorySegment.NULL,
					hKeyOut,
					MemorySegment.NULL,
				) as Int
				if (openRc != ERROR_SUCCESS) return@use false
				val hKey = hKeyOut.get(ValueLayout.ADDRESS, 0L)
				try {
					val nameSeg = arena.allocUtf16(executablePath)
					if (value != null) {
						val dataSeg = arena.allocUtf16(value)
						(setFn.invokeExact(hKey, nameSeg, 0, REG_SZ, dataSeg, dataSeg.byteSize().toInt()) as Int) == ERROR_SUCCESS
					} else {
						val delRc = delFn.invokeExact(hKey, nameSeg) as Int
						delRc == ERROR_SUCCESS || delRc == ERROR_FILE_NOT_FOUND
					}
				} finally {
					closeFn.invokeExact(hKey) as Int
				}
			}
		}
	}
}
