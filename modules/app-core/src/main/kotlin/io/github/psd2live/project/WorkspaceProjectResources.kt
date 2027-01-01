/** Tracks explicitly adopted temp archive directories and safely reclaims orphans from dead processes. */
package io.github.psd2live.project

import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Registry of explicitly adopted archive directories; never scans or deletes arbitrary temp directories. */
class WorkspaceProjectResources(
    private val root: Path,
    private val instanceId: String? = null,
) {
    private val file: Path = if (instanceId != null) root.resolve("project-resources-$instanceId.json") else root.resolve("project-resources.json")
    private val temporaryRoot = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
    private val process = ProcessHandle.current()
    private val owner = "${process.pid()}|${process.info().startInstant().orElse(null)}"

    fun isManagedDirectory(path: Path): Boolean = path.isAbsolute && path.normalize().parent == temporaryRoot &&
        path.fileName.toString().startsWith("psd2live-project-")

    @Synchronized
    fun adopt(path: Path) {
        require(isManagedDirectory(path) && Files.isDirectory(path)) { "Only owned archive extraction directories can be registered" }
        val records = read(file).filterNot { it.getValue("path").jsonPrimitive.content == path.toString() }
        write(file, records + buildJsonObject { put("path", path.toString()); put("owner", owner) })
    }

    @Synchronized
    fun release(path: Path) {
        require(isManagedDirectory(path)) { "Archive resource is outside the managed temporary directory" }
        ProjectArchive.deleteTemporaryDirectory(path)
        write(file, read(file).filterNot { it.getValue("path").jsonPrimitive.content == path.toString() })
    }

    @Synchronized
    fun reclaimOrphans(recoveryRoot: Path?) {
        reclaimOrphans(if (recoveryRoot != null) setOf(recoveryRoot) else emptySet())
    }

    @Synchronized
    fun reclaimOrphans(protectedRoots: Set<Path>) {
        val manifests = discoverManifestFiles()
        for (manifest in manifests) {
            val records = runCatching { read(manifest) }.getOrNull() ?: continue
            var anyAliveOther = false
            val kept = records.filter { record ->
                val path = Path.of(record.getValue("path").jsonPrimitive.content).normalize()
                val resourceOwner = record.getValue("owner").jsonPrimitive.content
                val pid = resourceOwner.substringBefore('|').toLongOrNull()?.takeIf { it > 0 }
                val alive = pid?.let { ProcessHandle.of(it).orElse(null) }?.let {
                    it.isAlive && "$pid|${it.info().startInstant().orElse(null)}" == resourceOwner
                } == true
                if (alive && resourceOwner != owner) anyAliveOther = true
                if (!isManagedDirectory(path) || alive || protectedRoots.any { it.startsWith(path) }) true
                else {
                    ProjectArchive.deleteTemporaryDirectory(path)
                    false
                }
            }
            if (manifest == file) {
                if (Files.isRegularFile(manifest)) write(manifest, kept)
            } else if (!anyAliveOther) {
                if (kept.isEmpty()) runQuietly { Files.deleteIfExists(manifest) }
                else runBestEffort("WorkspaceProjectResources.rewriteManifest") { write(manifest, kept) }
            }
        }
    }

    private fun discoverManifestFiles(): List<Path> {
        if (!Files.isDirectory(root)) return if (Files.isRegularFile(file)) listOf(file) else emptyList()
        return runCatching {
            Files.list(root).use { stream ->
                stream.filter {
                    val name = it.fileName.toString()
                    Files.isRegularFile(it) && (name == "project-resources.json" || (name.startsWith("project-resources-") && name.endsWith(".json")))
                }.toList()
            }
        }.getOrDefault(if (Files.isRegularFile(file)) listOf(file) else emptyList())
    }

    private fun read(target: Path): List<JsonObject> = if (!Files.isRegularFile(target)) emptyList()
        else ProjectArchive.readJson(target).getValue("directories").jsonArray.map { it.jsonObject }

    private fun write(target: Path, records: List<JsonObject>) {
        Files.createDirectories(root)
        val temporary = Files.createTempFile(root, "resources-", ".tmp")
        try {
            Files.writeString(temporary, buildJsonObject {
                put("version", 1); put("directories", JsonArray(records))
            }.toString())
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary) }
    }
}
