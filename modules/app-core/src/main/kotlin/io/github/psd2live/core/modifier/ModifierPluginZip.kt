/** Exports modifier plugin packages to ZIP archives with a portable dependency lock stored in the ZIP comment. */
package io.github.psd2live.core.modifier

import io.github.psd2live.core.applyTo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** The ZIP comment carries the portable dependency lock. Older installers ignore it. */
object ModifierPluginZip {
    private const val COMMENT_PREFIX = "PSD2Live package lock v1\n"
    private val codec = Json { encodeDefaults = true }

    @Serializable
    data class Lock(
        val reference: ModifierPluginReference,
        val dependencies: List<ModifierPluginReference>,
    ) {
        fun applyTo(entry: InstalledModifierPlugin): InstalledModifierPlugin {
            val pins = dependencies.associate { "${it.id}@${it.version}" to it.digest }
            require(pins.size == dependencies.size && pins == reference.dependencyDigests &&
                entry.reference.copy(dependencyDigests = pins) == reference) { "Plugin archive does not match its package lock" }
            return entry.copy(reference = reference, dependencyLock = dependencies)
        }
    }

    fun readLock(source: Path): Lock? {
        val comment = try {
            ZipFile(source.toFile(), Charsets.ISO_8859_1).use { it.comment }
        } catch (_: ZipException) {
            // Legacy installers accept streaming ZIPs without a central directory.
            null
        }
        return comment?.takeIf { it.startsWith(COMMENT_PREFIX) }?.let {
            // The comment is UTF-8; Latin-1 above lets archives with arbitrary legacy comments open.
            codec.decodeFromString(Lock.serializer(), it.removePrefix(COMMENT_PREFIX).toByteArray(Charsets.ISO_8859_1).decodeToString())
        }
    }

    fun write(entry: InstalledModifierPlugin, target: Path) {
        val checked = ModifierPluginStore.inspectPackageDirectory(entry.directory)
        val lock = Lock(entry.reference, entry.dependencyLock.orEmpty())
        lock.applyTo(checked)
        require(checked.manifest.dependencies.all { dependency -> lock.dependencies.any {
            it.id == dependency.id && dependency.version.accepts(it.version)
        } }) { "Build the artifact with its exact dependency lock before sharing it" }
        require(target.isAbsolute && target.fileName.toString().endsWith(".zip", ignoreCase = true)) {
            "Provide an absolute ZIP output path"
        }
        val destination = target.normalize()
        val outputDirectory = destination.parent.toRealPath()
        require(!outputDirectory.startsWith(entry.directory.parent.toRealPath())) { "Export outside the artifact directory" }
        val output = outputDirectory.resolve(destination.fileName)
        require(!Files.exists(output, NOFOLLOW_LINKS)) { "Plugin ZIP already exists: $destination" }
        val temporary = Files.createTempFile(outputDirectory, ".plugin-export-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(temporary).buffered()).use { zip ->
                zip.setComment(COMMENT_PREFIX + codec.encodeToString(Lock.serializer(), lock))
                val buffer = ByteArray(64 * 1024)
                for (name in listOf("plugin.json") + checked.manifest.files.keys.sorted()) {
                    val item = ZipEntry(name)
                    item.setTimeLocal(LocalDateTime.of(1980, 1, 1, 0, 0))
                    zip.putNextEntry(item)
                    Files.newInputStream(ModifierPluginStore.inside(entry.directory, name)).use { input ->
                        while (true) {
                            checkCancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            zip.write(buffer, 0, count)
                        }
                    }
                    zip.closeEntry()
                }
            }
            synchronized(this) {
                checkCancelled()
                Files.move(temporary, output)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("Plugin export cancelled")
    }
}
