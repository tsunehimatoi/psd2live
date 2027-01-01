/** Excludes the working directory from Windows executable and DLL search orders during process startup. */
package io.github.psd2live

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets

/**
 * Windows searches the working directory for programs started by bare name (`powershell.exe`, `git`, `ffmpeg`) before the
 * PATH, and falls back to the working directory for `LoadLibrary` calls when a DLL is absent from system directories.
 * Opening a project by double-click makes its folder the working directory, so a program or DLL that came with someone
 * else's project could run instead.
 */
object WindowsProgramSearch {
	private const val VARIABLE = "NoDefaultCurrentDirectoryInExePath"
	private const val ERROR_ENVVAR_NOT_FOUND = 203

	/**
	 * Leaves the working directory out of both executable and DLL searches, for this process and those that inherit its
	 * environment. Entry points call it first, before any `System.getenv` call caches the process environment.
	 */
	fun excludeWorkingDirectory() {
		if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return
		val linker = Linker.nativeLinker()
		val captureLastError = Linker.Option.captureCallState("GetLastError")
		val lastErrorLayout = Linker.Option.captureStateLayout()
		val lastErrorHandle = lastErrorLayout.varHandle(
			java.lang.foreign.MemoryLayout.PathElement.groupElement("GetLastError"),
		)
		runCatching {
			Arena.ofConfined().use { arena ->
				val kernel32 = SymbolLookup.libraryLookup("kernel32", arena)
				runCatching {
					val getEnvironmentVariable = linker.downcallHandle(
						kernel32.find("GetEnvironmentVariableW").orElseThrow(),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
						captureLastError,
					)
					val name = arena.allocateFrom(VARIABLE, StandardCharsets.UTF_16LE)
					val callState = arena.allocate(lastErrorLayout)
					val len = getEnvironmentVariable.invokeExact(callState, name, MemorySegment.NULL, 0) as Int
					val lastError = lastErrorHandle.get(callState, 0L) as Int
					if (len == 0 && lastError == ERROR_ENVVAR_NOT_FOUND) {
						val setEnvironmentVariable = linker.downcallHandle(
							kernel32.find("SetEnvironmentVariableW").orElseThrow(),
							FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
						)
						val value = arena.allocateFrom("1", StandardCharsets.UTF_16LE)
						check((setEnvironmentVariable.invokeExact(name, value) as Int) != 0) { "SetEnvironmentVariableW failed" }
					}
				}.onFailure { System.err.println("Programs in the working directory are not excluded from the search: ${it.message}") }

				runCatching {
					// Calling SetDllDirectoryW with any non-null path removes the current working directory from the
					// default DLL search order. Keep a directory already configured by jpackage (runtime\bin) so AWT
					// and JDK native libraries can resolve sibling DLLs; otherwise point it at java.home\bin (or "").
					val getDllDirectory = linker.downcallHandle(
						kernel32.find("GetDllDirectoryW").orElseThrow(),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
					)
					val existingLen = getDllDirectory.invokeExact(0, MemorySegment.NULL) as Int
					if (existingLen <= 1) {
						val setDllDirectory = linker.downcallHandle(
							kernel32.find("SetDllDirectoryW").orElseThrow(),
							FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
						)
						val javaBin = System.getProperty("java.home")
							?.takeIf { it.isNotBlank() }
							?.let { java.nio.file.Path.of(it, "bin").toAbsolutePath().normalize() }
							?.takeIf { java.nio.file.Files.isDirectory(it) }
							?.toString()
							?: ""
						val dirSegment = arena.allocateFrom(javaBin, StandardCharsets.UTF_16LE)
						check((setDllDirectory.invokeExact(dirSegment) as Int) != 0) { "SetDllDirectoryW failed" }
					}
				}.onFailure { System.err.println("Libraries in the working directory are not excluded from the DLL search: ${it.message}") }
			}
		}.onFailure { System.err.println("Working directory search hardening failed: ${it.message}") }
	}
}
