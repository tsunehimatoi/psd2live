package io.github.psd2live.project

import io.github.psd2live.document.RigObjects
import io.github.psd2live.history.WorkspaceHistoryState
import kotlinx.serialization.json.*
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.Path

/**
 * The authored rig of each revision a preview can build from without generating its base or replaying its journal,
 * keyed by revision id: those this process built (kept softly, the authored state derived from the build's sources on
 * first use) and those an opened archive stored.
 */
internal object MaterializedRigStore {
    const val FOLDER = "rig"
    private const val LIVE_CAPACITY = 48
    private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")

    private val logger = System.getLogger("io.github.psd2live.project.MaterializedRigStore")
    private val json = Json { ignoreUnknownKeys = true }

    /** Off with `-Dpsd2live.materializedRigs=false`: builds neither use nor record authored rigs, saves write none. */
    val enabled: Boolean get() = System.getProperty("psd2live.materializedRigs")?.equals("false", ignoreCase = true) != true

    /** A revision's authored rig and the binding key of the atlas it was bound to. */
    class Entry<T : Any>(val authored: T, val bindingKey: String)

    private class Live(
        val immediateBindingKey: () -> String?,
        val saveBindingKey: () -> String?,
        val authored: () -> Any,
        val encode: (Any, String) -> JsonObject,
    ) {
        @Volatile var index: JsonObject? = null
    }

    private class Stored(val index: JsonObject) {
        @Volatile var decoded: SoftReference<Entry<Any>>? = null
    }

    private val live = object : LinkedHashMap<String, SoftReference<Live>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SoftReference<Live>>?) = size > LIVE_CAPACITY
    }
    private val stored = HashMap<String, Stored>()

    /**
     * Records that [revision]'s preview was built cleanly. [immediateBindingKey] returns the atlas binding key
     * already known by sources; [saveBindingKey] computes it lazily on save if needed.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> remember(
        revision: String,
        immediateBindingKey: () -> String?,
        saveBindingKey: () -> String?,
        authored: () -> T,
        encode: (T, String) -> JsonObject,
    ) {
        if (!enabled) return
        synchronized(live) {
            live[key(revision)] = SoftReference(Live(immediateBindingKey, saveBindingKey, authored, encode as (Any, String) -> JsonObject))
        }
    }

    /** [revision]'s authored rig, built in this process or stored by an opened archive; null when neither has it. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> lookup(revision: String, decode: (JsonObject) -> Entry<T>): Entry<T>? {
        if (!enabled) return null
        synchronized(live) { live[key(revision)]?.get() }?.let { entry ->
            val bindingKey = entry.immediateBindingKey() ?: return@let
            return Entry(entry.authored() as T, bindingKey)
        }
        val entry = synchronized(stored) { stored[revision] } ?: return null
        entry.decoded?.get()?.let { return it as Entry<T> }
        return try {
            decode(entry.index).also { entry.decoded = SoftReference(it as Entry<Any>) }
        } catch (failure: Exception) {
            logger.log(System.Logger.Level.WARNING, "Stored authored rig of $revision not used", failure)
            synchronized(stored) { stored.remove(revision) }
            null
        }
    }

    /** Registers the rig objects and authored rigs an archive extracted to [root] holds. A damaged index is skipped. */
    fun adopt(root: Path) {
        val folder = root.resolve(FOLDER)
        RigObjects.addFolder(root.resolve(ProjectFormatV2.RIG_OBJECTS))
        if (!enabled || !Files.isDirectory(folder.resolve("revisions"))) return
        try {
            Files.list(folder.resolve("revisions")).use { files ->
                for (file in files) {
                    val name = file.fileName.toString()
                    if (!name.endsWith(".json") || !name.removeSuffix(".json").matches(SAFE_NAME)) continue
                    val index = json.parseToJsonElement(Files.readString(file)).jsonObject
                    synchronized(stored) { stored[name.removeSuffix(".json")] = Stored(index) }
                }
            }
        } catch (failure: Exception) {
            logger.log(System.Logger.Level.WARNING, "Stored authored rigs not read", failure)
        }
    }

    /**
     * Adopts rig objects and authored revisions directly from an open [V3ArchiveSession] without
     * extracting hundreds of `rig/` files to a temporary directory on open.
     */
    fun adoptFromV3(session: V3ArchiveSession) {
        val rigPrefix = "${ProjectFormatV2.RIG_OBJECTS}/"
        RigObjects.addSource(
            session,
            exists = { hash ->
                !session.isClosed && runCatching { session.hasEntry("$rigPrefix$hash.bin") }.getOrDefault(false)
            },
            reader = { hash ->
                if (session.isClosed) null
                else runCatching { session.readStoredOrEntryBytes("$rigPrefix$hash.bin") }.getOrNull()
            },
        )
        if (!enabled) return
        val prefix = "$FOLDER/revisions/"
        try {
            for (entryName in session.listEntriesWithPrefix(prefix)) {
                val fileName = entryName.removePrefix(prefix)
                if ('/' in fileName || !fileName.endsWith(".json")) continue
                val revision = fileName.removeSuffix(".json")
                if (!revision.matches(SAFE_NAME)) continue
                val bytes = session.readStoredOrEntryBytes(entryName) ?: continue
                val index = json.parseToJsonElement(bytes.decodeToString()).jsonObject
                synchronized(stored) { stored[revision] = Stored(index) }
            }
        } catch (failure: Exception) {
            logger.log(System.Logger.Level.WARNING, "Stored authored rigs not read from v3 session", failure)
        }
    }

    /** Writes into [root] the rig objects [history]'s checkpoints name and eligible authored revisions. */
    fun write(
        root: Path,
        history: WorkspaceHistoryState<WorkspaceDocument>,
        staged: Map<String, JsonObject> = emptyMap(),
        skipObjectHashes: Set<String> = emptySet(),
    ) {
        val objects = root.resolve(ProjectFormatV2.RIG_OBJECTS)
        fun index(selection: io.github.psd2live.history.WorkspaceHistorySelection<WorkspaceDocument>) =
            if (selection.isLoaded) null else staged[WorkspaceStore.snapshotKey(selection.node.snapshotHash)]
        val checkpoints = history.selections.map { selection ->
            index(selection)?.let { index -> index["rig"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty() }
                ?: RigObjects.checkpointHashes(selection.snapshot.rigEdits.authoringJournal)
        }
        val required = checkpoints.flatten()
        if (required.isNotEmpty()) RigObjects.writeTo(objects, required, skipObjectHashes)
        if (!enabled) return
        val parents = history.selections.mapNotNullTo(HashSet()) { it.node.parentId }
        val written = HashSet<String>()
        for ((selection, named) in history.selections.zip(checkpoints)) {
            if (selection.node.id != history.headNodeId && selection.node.id in parents && named.isNotEmpty()) continue
            val revision = if (index(selection) != null) selection.node.revisionId else WorkspaceRevisions.of(selection.snapshot)
            if (!revision.matches(SAFE_NAME) || !written.add(revision)) continue
            try {
                val index = synchronized(stored) { stored[revision] }?.index ?: liveIndex(revision) ?: continue
                RigObjects.writeTo(objects, RigObjects.materializedHashes(index), skipObjectHashes)
                Files.createDirectories(root.resolve("$FOLDER/revisions"))
                Files.writeString(root.resolve("$FOLDER/revisions/$revision.json"), index.toString())
            } catch (failure: Exception) {
                logger.log(System.Logger.Level.WARNING, "Authored rig of $revision not saved", failure)
            }
        }
    }

    /** Forgets every entry: for tests that need a cold store. */
    fun clear() {
        synchronized(live) { live.clear() }
        synchronized(stored) { stored.clear() }
    }

    private fun key(revision: String) = "$revision|${io.github.psd2live.i18n.I18n.currentLanguage.tag}"

    private fun liveIndex(revision: String): JsonObject? {
        val entry = synchronized(live) { live[key(revision)]?.get() ?: live.entries.firstOrNull { it.key.startsWith("$revision|") }?.value?.get() }
            ?: return null
        entry.index?.let { return it }
        val bindingKey = entry.immediateBindingKey() ?: entry.saveBindingKey() ?: return null
        return entry.encode(entry.authored(), bindingKey).also { entry.index = it }
    }
}
