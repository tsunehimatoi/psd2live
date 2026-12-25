package io.github.psd2live

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.charset.StandardCharsets

/**
 * Windows looks for a program started by its bare name (`powershell.exe`, `git`, `ffmpeg`) in the working directory before
 * the PATH. Opening a project by double-click makes its folder the working directory, so a program that came with someone
 * else's project would run instead of the installed one.
 */
internal object WindowsProgramSearch {
	private const val VARIABLE = "NoDefaultCurrentDirectoryInExePath"

	/** Leaves the working directory out of that search, for this process and those that inherit its environment. Entry points call it first. */
	fun excludeWorkingDirectory() {
		if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true) || System.getenv(VARIABLE) != null) return
		runCatching {
			Arena.ofConfined().use { arena ->
				val setEnvironmentVariable = Linker.nativeLinker().downcallHandle(
					SymbolLookup.libraryLookup("kernel32", arena).find("SetEnvironmentVariableW").orElseThrow(),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
				)
				val name = arena.allocateFrom(VARIABLE, StandardCharsets.UTF_16LE)
				val value = arena.allocateFrom("1", StandardCharsets.UTF_16LE)
				check((setEnvironmentVariable.invokeExact(name, value) as Int) != 0) { "SetEnvironmentVariableW failed" }
			}
		}.onFailure { System.err.println("Programs in the working directory are not excluded from the search: ${it.message}") }
	}
}
