/** Manages immutable SHA-256-addressed original PSD/CMO3 source files owned by a workspace. */
package io.github.psd2live.project

import kotlinx.serialization.json.*
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Immutable import bytes owned by the workspace; external paths are presentation/provenance only. */
data class OwnedProjectSource(val path: Path, val descriptor: JsonObject) {
    val auxiliary: JsonObject get() = buildJsonObject { put(KEY, descriptor) }

    companion object {
        const val KEY = "originalSource"
        private val SUPPORTED_FORMATS = setOf("psd", "cmo3")

        fun capture(root: Path, input: Path): OwnedProjectSource {
            val format = input.fileName.toString().substringAfterLast('.').lowercase()
            require(input.isAbsolute && Files.isRegularFile(input) && format in SUPPORTED_FORMATS) {
                "Provide an absolute PSD or CMO3 source path"
            }
            return Files.newInputStream(input).use { source ->
                captureStream(root, format, source)
            }
        }

        /**
         * Streams [input] directly into the workspace's `sources/` directory in a single pass,
         * computing SHA-256 on the fly and atomically committing to `<sha256>.<format>`.
         */
        fun captureStream(root: Path, format: String, input: InputStream): OwnedProjectSource {
            val normalizedFormat = format.lowercase()
            require(normalizedFormat in SUPPORTED_FORMATS) {
                "Unsupported original source format: $format"
            }
            val directory = root.toAbsolutePath().normalize().resolve("sources")
            Files.createDirectories(directory)
            val temporary = Files.createTempFile(directory, "import-", ".$normalizedFormat")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newOutputStream(temporary).use { target ->
                    val bytes = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        digest.update(bytes, 0, count)
                        target.write(bytes, 0, count)
                    }
                }
                val hash = WorkspaceRevisions.hex(digest.digest())
                val owned = directory.resolve("$hash.$normalizedFormat")
                if (!Files.isRegularFile(owned)) {
                    moveIntoPlace(temporary, owned)
                }
                val descriptor = buildJsonObject { put("format", normalizedFormat); put("sha256", hash) }
                return OwnedProjectSource(owned, descriptor)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }

        /**
         * Adopts an already-extracted temporary source file [input] into `sources/<sha256>.<format>`
         * without a redundant disk copy (moves atomically when on the same filesystem, falling back
         * to copy + delete across filesystems). Always removes [input] if it is not the final [owned] path.
         */
        fun adopt(root: Path, input: Path, expectedSha256: String? = null): OwnedProjectSource {
            val normalizedInput = input.toAbsolutePath().normalize()
            val format = normalizedInput.fileName.toString().substringAfterLast('.').lowercase()
            require(input.isAbsolute && Files.isRegularFile(normalizedInput) && format in SUPPORTED_FORMATS) {
                "Provide an absolute PSD or CMO3 source path"
            }
            val directory = root.toAbsolutePath().normalize().resolve("sources")
            Files.createDirectories(directory)
            val hash = hashFile(normalizedInput)
            if (expectedSha256 != null) {
                require(hash == expectedSha256.lowercase()) {
                    "Adopted original source bytes do not match expected SHA-256"
                }
            }
            val owned = directory.resolve("$hash.$format").toAbsolutePath().normalize()
            if (normalizedInput != owned) {
                if (Files.isRegularFile(owned)) {
                    Files.deleteIfExists(normalizedInput)
                } else {
                    try {
                        moveIntoPlace(normalizedInput, owned)
                    } catch (_: IOException) {
                        // Cross-filesystem move fallback: copy to sibling temp in target directory, then move.
                        val temp = Files.createTempFile(directory, "adopt-", ".$format")
                        try {
                            Files.copy(normalizedInput, temp, StandardCopyOption.REPLACE_EXISTING)
                            if (!Files.isRegularFile(owned)) moveIntoPlace(temp, owned)
                        } finally {
                            Files.deleteIfExists(temp)
                        }
                        Files.deleteIfExists(normalizedInput)
                    }
                }
            }
            val descriptor = buildJsonObject { put("format", format); put("sha256", hash) }
            return OwnedProjectSource(owned, descriptor)
        }

        private fun hashFile(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { source ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    val count = source.read(bytes)
                    if (count < 0) break
                    digest.update(bytes, 0, count)
                }
            }
            return WorkspaceRevisions.hex(digest.digest())
        }

        private fun moveIntoPlace(source: Path, target: Path) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: FileAlreadyExistsException) {
                // Concurrent or duplicate content-addressed write; keep existing immutable file.
            } catch (_: AtomicMoveNotSupportedException) {
                try {
                    Files.move(source, target)
                } catch (_: FileAlreadyExistsException) {
                    // Keep existing immutable file.
                }
            }
        }

        fun resolve(root: Path, auxiliary: JsonObject): Path? {
            val value = auxiliary[KEY] as? JsonObject ?: return null
            val format = value.getValue("format").jsonPrimitive.content
            val hash = value.getValue("sha256").jsonPrimitive.content
            require(format in SUPPORTED_FORMATS && hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid original source descriptor" }
            return root.toAbsolutePath().normalize().resolve("sources/$hash.$format").also {
                require(Files.isRegularFile(it)) { "Owned original source is unavailable: $it" }
            }
        }
    }
}
