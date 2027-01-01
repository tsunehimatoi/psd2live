/** Spawns a fresh PSD2Live GUI process using the native launcher or current JVM command line. */
package io.github.psd2live.ui.utils

import java.nio.file.Files
import java.nio.file.Path

/**
 * Spawns a fresh PSD2Live GUI process using either the packaged native launcher executable or the
 * current JVM command + classpath when running from source/Gradle.
 */
internal object AppLauncher {
    fun launchNewWindow(arguments: List<String> = emptyList()): Boolean {
        val command = buildCommand(arguments) ?: return false
        return runCatching {
            ProcessBuilder(command)
                .directory(Path.of(System.getProperty("user.dir")).toFile())
                .start()
            true
        }.getOrDefault(false)
    }

    internal fun buildCommand(extraArgs: List<String> = emptyList()): List<String>? {
        val currentExecutable = ProcessHandle.current().info().command().orElse(null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val exeName = Path.of(currentExecutable).fileName.toString().lowercase()
        val isJavaRuntime = exeName == "java" || exeName == "java.exe" || exeName == "javaw" || exeName == "javaw.exe"
        if (!isJavaRuntime) {
            return listOf(currentExecutable) + extraArgs
        }
        val classpath = System.getProperty("java.class.path").orEmpty()
        if (classpath.isBlank()) return null
        val cmd = ArrayList<String>()
        cmd += currentExecutable
        val resourcesDir = System.getProperty("compose.application.resources.dir")
        if (!resourcesDir.isNullOrBlank()) {
            cmd += "-Dcompose.application.resources.dir=$resourcesDir"
        }
        val appDir = System.getProperty("jpackage.app-path")
        if (!appDir.isNullOrBlank() && Files.isRegularFile(Path.of(appDir))) {
            return listOf(appDir) + extraArgs
        }
        cmd += "-cp"
        cmd += classpath
        cmd += "io.github.psd2live.MainKt"
        cmd += extraArgs
        return cmd
    }
}
