package io.github.psd2live.document

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stored rig objects (`RigIrObjects`) by the SHA-256 of their bytes: those this process made, held in memory
 * until a folder that is read back holds them, and those folders hold. A project's working store and an opened
 * archive register their object folders; a save copies what its revisions reference.
 */
internal object RigObjects {
    private class Source(
        val owner: Any,
        val exists: (String) -> Boolean,
        val read: (String) -> ByteArray?,
    )

    private val HASH = Regex("[0-9a-f]{64}")
    private val held = ConcurrentHashMap<String, ByteArray>()
    private val folders = CopyOnWriteArrayList<Path>()
    private val sources = CopyOnWriteArrayList<Source>()

    /** Holds [bytes] and returns their hash. */
    fun put(bytes: ByteArray): String = sha256(bytes).also { held.putIfAbsent(it, bytes) }

    /** The object [hash] names, checked against it; [IOException] when no holder has it. */
    fun get(hash: String): ByteArray {
        require(hash.matches(HASH)) { "Invalid rig object name" }
        held[hash]?.let { return it }
        for (folder in folders) {
            val path = folder.resolve("$hash.bin")
            if (!Files.isRegularFile(path)) continue
            val bytes = Files.readAllBytes(path)
            if (sha256(bytes) != hash) throw IOException("Rig object checksum mismatch: $hash")
            return bytes
        }
        for (source in sources) {
            val bytes = runCatching { source.read(hash) }.getOrNull() ?: continue
            if (sha256(bytes) != hash) throw IOException("Rig object checksum mismatch: $hash")
            return bytes
        }
        throw IOException("Rig object is missing: $hash")
    }

    fun has(hash: String): Boolean =
        hash.matches(HASH) && (held.containsKey(hash) ||
            folders.any { Files.isRegularFile(it.resolve("$hash.bin")) } ||
            sources.any { runCatching { it.exists(hash) }.getOrDefault(false) })

    /** Reads objects from [folder] too (an archive's or a working store's object folder). */
    fun addFolder(folder: Path) {
        val normalized = folder.toAbsolutePath().normalize()
        if (normalized !in folders) folders.add(0, normalized)
    }

    /** Registers a lazy on-demand byte source (e.g. an open v3 archive session) without extracting objects to disk. */
    fun addSource(owner: Any, reader: (String) -> ByteArray?) {
        addSource(owner, { hash -> runCatching { reader(hash) != null }.getOrDefault(false) }, reader)
    }

    /**
     * Registers a lazy on-demand byte source with a metadata-only existence probe, so [has] does not read a
     * whole object just to answer.
     */
    fun addSource(owner: Any, exists: (String) -> Boolean, reader: (String) -> ByteArray?) {
        val source = Source(owner, exists, reader)
        sources.removeIf { it.owner === owner }
        sources.add(0, source)
    }

    /** Unregisters a lazy byte source when its owner closes. */
    fun removeSource(owner: Any) {
        sources.removeIf { it.owner === owner }
    }

    /**
     * Writes the objects [hashes] name into [folder], linking or copying those another folder has. Objects held in
     * memory that [folder] - a registered folder - now holds are let go.
     */
    fun writeTo(folder: Path, hashes: Collection<String>, skipHashes: Set<String> = emptySet()) {
        val needed = if (skipHashes.isEmpty()) hashes.toSet() else hashes.filterTo(LinkedHashSet()) { it !in skipHashes }
        if (needed.isEmpty()) return
        Files.createDirectories(folder)
        val registered = folder.toAbsolutePath().normalize() in folders
        for (hash in needed) {
            require(hash.matches(HASH)) { "Invalid rig object name" }
            val target = folder.resolve("$hash.bin")
            if (!Files.exists(target)) {
                val bytes = held[hash]
                if (bytes != null) Files.write(target, bytes) else {
                    val source = folders.map { it.resolve("$hash.bin") }.firstOrNull { it != target && Files.isRegularFile(it) }
                    if (source != null) {
                        try { Files.createLink(target, source) } catch (_: Exception) { Files.copy(source, target) }
                    } else {
                        val lazyBytes = sources.firstNotNullOfOrNull { source -> runCatching { source.read(hash) }.getOrNull() }
                            ?: throw IOException("Rig object is missing: $hash")
                        Files.write(target, lazyBytes)
                    }
                }
            }
            if (registered) held.remove(hash)
        }
    }

    /** Forgets held objects and folders: for tests that need a cold process. */
    fun clear() {
        held.clear()
        folders.clear()
        sources.clear()
    }

    /** Every object hash a materialized rig [index] names. */
    fun materializedHashes(index: JsonObject): List<String> = listOf(index.getValue("frame").jsonPrimitive.content) +
        index.getValue("deformers").jsonArray.map { it.jsonPrimitive.content } +
        index.getValue("meshes").jsonArray.map { it.jsonPrimitive.content }

    /** Every object hash the `rig_checkpoint` records in [journal] name. */
    fun checkpointHashes(journal: List<JsonObject>): List<String> =
        journal.filter { it["op"]?.jsonPrimitive?.contentOrNull == "rig_checkpoint" }.flatMap { record ->
            materializedHashes(record.getValue("authored").jsonObject) +
                (record["generated"] as? JsonObject)?.let(::materializedHashes).orEmpty()
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
