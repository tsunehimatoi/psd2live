/** Launches detached Windows daemon processes via Win32 `CreateProcessW` with job-object breakaway support. */
package io.github.psd2live

import io.github.psd2live.util.runQuietly
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Locale

/**
 * Launches a detached background daemon process on Windows using Win32 `CreateProcessW` with
 * `CREATE_BREAKAWAY_FROM_JOB | DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP` so the daemon survives
 * parent shell / Job Object teardown whenever the parent Job Object permits breakaway.
 */
object WindowsDetachedProcess {
	private const val GENERIC_READ = 0x80000000.toInt()
	private const val FILE_APPEND_DATA = 0x00000004
	private const val FILE_SHARE_READ = 0x00000001
	private const val FILE_SHARE_WRITE = 0x00000002
	private const val FILE_SHARE_DELETE = 0x00000004
	private const val OPEN_EXISTING = 3
	private const val OPEN_ALWAYS = 4
	private const val FILE_ATTRIBUTE_NORMAL = 0x00000080
	private const val STARTF_USESTDHANDLES = 0x00000100

	private const val DETACHED_PROCESS = 0x00000008
	private const val CREATE_NEW_PROCESS_GROUP = 0x00000200
	private const val CREATE_UNICODE_ENVIRONMENT = 0x00000400
	private const val CREATE_BREAKAWAY_FROM_JOB = 0x01000000
	private const val ERROR_ACCESS_DENIED = 5
	private const val INVALID_HANDLE_VALUE = -1L

	data class LaunchResult(
		val pid: Long,
		val detachedFromJob: Boolean,
		val breakawayDenied: Boolean,
	)

	fun isSupported(): Boolean {
		val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
		if (!os.contains("win")) return false
		val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
		return arch.contains("64")
	}

	/**
	 * Quotes one argument according to Windows `CommandLineToArgvW` / C runtime parsing rules.
	 */
	fun quoteArgument(arg: String): String {
		if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '"' }) {
			return arg
		}
		val sb = StringBuilder(arg.length + 2)
		sb.append('"')
		var backslashes = 0
		for (ch in arg) {
			when (ch) {
				'\\' -> backslashes++
				'"' -> {
					repeat(backslashes * 2 + 1) { sb.append('\\') }
					sb.append('"')
					backslashes = 0
				}
				else -> {
					repeat(backslashes) { sb.append('\\') }
					sb.append(ch)
					backslashes = 0
				}
			}
		}
		repeat(backslashes * 2) { sb.append('\\') }
		sb.append('"')
		return sb.toString()
	}

	fun buildCommandLine(command: List<String>): String =
		command.joinToString(" ", transform = ::quoteArgument)

	fun buildUnicodeEnvironmentBlock(baseEnv: Map<String, String>, extraEnv: Map<String, String>): ByteArray {
		val merged = LinkedHashMap<String, String>(baseEnv.size + extraEnv.size)
		merged.putAll(baseEnv)
		merged.putAll(extraEnv)
		val sorted = merged.entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.key })
		val sb = StringBuilder()
		for ((k, v) in sorted) {
			sb.append(k).append('=').append(v).append('\u0000')
		}
		sb.append('\u0000')
		return sb.toString().toByteArray(StandardCharsets.UTF_16LE)
	}

	/**
	 * Attempts to launch [command] detached on Windows, redirecting stdout/stderr to [logFile].
	 * Returns `null` if native FFM invocation is unavailable or fails, allowing callers to fall back to [ProcessBuilder].
	 */
	fun launch(
		command: List<String>,
		logFile: Path,
		extraEnv: Map<String, String> = emptyMap(),
	): LaunchResult? {
		if (!isSupported()) return null
		return runCatching { launchNative(command, logFile, extraEnv) }.getOrNull()
	}

	private fun launchNative(
		command: List<String>,
		logFile: Path,
		extraEnv: Map<String, String>,
	): LaunchResult? {
		val linker = Linker.nativeLinker()
		val captureOption = Linker.Option.captureCallState("GetLastError")
		val captureLayout = Linker.Option.captureStateLayout()
		val getLastErrorHandle = captureLayout.varHandle(
			java.lang.foreign.MemoryLayout.PathElement.groupElement("GetLastError"),
		)

		Arena.ofConfined().use { arena ->
			val kernel32 = SymbolLookup.libraryLookup("kernel32.dll", arena)

			val createFileW = linker.downcallHandle(
				kernel32.find("CreateFileW").orElseThrow(),
				FunctionDescriptor.of(
					ValueLayout.ADDRESS, // HANDLE
					ValueLayout.ADDRESS, // lpFileName
					ValueLayout.JAVA_INT, // dwDesiredAccess
					ValueLayout.JAVA_INT, // dwShareMode
					ValueLayout.ADDRESS, // lpSecurityAttributes
					ValueLayout.JAVA_INT, // dwCreationDisposition
					ValueLayout.JAVA_INT, // dwFlagsAndAttributes
					ValueLayout.ADDRESS, // hTemplateFile
				),
			)

			val createProcessW = linker.downcallHandle(
				kernel32.find("CreateProcessW").orElseThrow(),
				FunctionDescriptor.of(
					ValueLayout.JAVA_INT, // BOOL
					ValueLayout.ADDRESS, // lpApplicationName
					ValueLayout.ADDRESS, // lpCommandLine
					ValueLayout.ADDRESS, // lpProcessAttributes
					ValueLayout.ADDRESS, // lpThreadAttributes
					ValueLayout.JAVA_INT, // bInheritHandles
					ValueLayout.JAVA_INT, // dwCreationFlags
					ValueLayout.ADDRESS, // lpEnvironment
					ValueLayout.ADDRESS, // lpCurrentDirectory
					ValueLayout.ADDRESS, // lpStartupInfo
					ValueLayout.ADDRESS, // lpProcessInformation
				),
				captureOption,
			)

			val closeHandle = linker.downcallHandle(
				kernel32.find("CloseHandle").orElseThrow(),
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
			)

			fun allocUtf16Z(text: String): MemorySegment {
				val bytes = (text + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
				val seg = arena.allocate(bytes.size.toLong(), 2)
				MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, bytes.size)
				return seg
			}

			// SECURITY_ATTRIBUTES (64-bit: 24 bytes) with bInheritHandle = TRUE
			val sa = arena.allocate(24L, 8)
			sa.fill(0)
			sa.set(ValueLayout.JAVA_INT, 0L, 24)
			sa.set(ValueLayout.JAVA_INT, 16L, 1)

			val logPathSeg = allocUtf16Z(logFile.toAbsolutePath().toString())
			val logHandle = createFileW.invokeExact(
				logPathSeg,
				FILE_APPEND_DATA,
				FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE,
				sa,
				OPEN_ALWAYS,
				FILE_ATTRIBUTE_NORMAL,
				MemorySegment.NULL,
			) as MemorySegment
			if (logHandle.address() == INVALID_HANDLE_VALUE) return null

			val nulPathSeg = allocUtf16Z("NUL")
			val nulHandle = createFileW.invokeExact(
				nulPathSeg,
				GENERIC_READ,
				FILE_SHARE_READ or FILE_SHARE_WRITE,
				sa,
				OPEN_EXISTING,
				FILE_ATTRIBUTE_NORMAL,
				MemorySegment.NULL,
			) as MemorySegment

			try {
				// STARTUPINFOW (64-bit: 104 bytes)
				val startupInfo = arena.allocate(104L, 8)
				startupInfo.fill(0)
				startupInfo.set(ValueLayout.JAVA_INT, 0L, 104)
				startupInfo.set(ValueLayout.JAVA_INT, 60L, STARTF_USESTDHANDLES)
				startupInfo.set(ValueLayout.ADDRESS, 80L, if (nulHandle.address() != INVALID_HANDLE_VALUE) nulHandle else MemorySegment.NULL)
				startupInfo.set(ValueLayout.ADDRESS, 88L, logHandle)
				startupInfo.set(ValueLayout.ADDRESS, 96L, logHandle)

				val processInfo = arena.allocate(24L, 8)
				val callState = arena.allocate(captureLayout)

				val envSegment = if (extraEnv.isEmpty()) {
					MemorySegment.NULL
				} else {
					val envBytes = buildUnicodeEnvironmentBlock(System.getenv(), extraEnv)
					arena.allocate(envBytes.size.toLong(), 2).also { seg ->
						MemorySegment.copy(envBytes, 0, seg, ValueLayout.JAVA_BYTE, 0, envBytes.size)
					}
				}

				val cmdLine = buildCommandLine(command)
				val baseFlags = DETACHED_PROCESS or CREATE_NEW_PROCESS_GROUP or
					if (extraEnv.isNotEmpty()) CREATE_UNICODE_ENVIRONMENT else 0

				fun tryCreate(flags: Int): Pair<Boolean, Int> {
					processInfo.fill(0)
					callState.fill(0)
					val cmdSeg = allocUtf16Z(cmdLine)
					val ok = (createProcessW.invokeExact(
						callState,
						MemorySegment.NULL,
						cmdSeg,
						MemorySegment.NULL,
						MemorySegment.NULL,
						1, // bInheritHandles = TRUE
						flags,
						envSegment,
						MemorySegment.NULL,
						startupInfo,
						processInfo,
					) as Int) != 0
					val err = (getLastErrorHandle.get(callState, 0L) as Int)
					return ok to err
				}

				var detachedFromJob = true
				var breakawayDenied = false
				val (firstOk, firstErr) = tryCreate(baseFlags or CREATE_BREAKAWAY_FROM_JOB)
				val created = if (firstOk) {
					true
				} else {
					detachedFromJob = false
					breakawayDenied = (firstErr == ERROR_ACCESS_DENIED)
					tryCreate(baseFlags).first
				}
				if (!created) return null

				val hProcess = processInfo.get(ValueLayout.ADDRESS, 0L)
				val hThread = processInfo.get(ValueLayout.ADDRESS, 8L)
				val pid = Integer.toUnsignedLong(processInfo.get(ValueLayout.JAVA_INT, 16L))
				runQuietly { closeHandle.invokeExact(hThread) as Int }
				runQuietly { closeHandle.invokeExact(hProcess) as Int }
				return LaunchResult(pid = pid, detachedFromJob = detachedFromJob, breakawayDenied = breakawayDenied)
			} finally {
				runQuietly { closeHandle.invokeExact(logHandle) as Int }
				if (nulHandle.address() != INVALID_HANDLE_VALUE) {
					runQuietly { closeHandle.invokeExact(nulHandle) as Int }
				}
			}
		}
	}
}
