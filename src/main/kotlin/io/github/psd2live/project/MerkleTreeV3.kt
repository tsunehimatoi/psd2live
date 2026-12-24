package io.github.psd2live.project

import io.github.psd2live.document.RigModifierJson
import io.github.psd2live.document.RigObjects
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Content-addressed object store used by [MerkleTreeV3]. */
internal interface V3ObjectStore {
	fun put(
		type: PackObjectType,
		encoding: PackObjectEncoding,
		bytes: ByteArray,
		pathKey: String = "",
		commitOrder: Int = 0,
	): String

	fun get(hash: String): V3Object?
	fun has(hash: String): Boolean
}

internal class InMemoryV3ObjectStore : V3ObjectStore {
	private val objects = LinkedHashMap<String, PackObjectInput>()

	override fun put(
		type: PackObjectType,
		encoding: PackObjectEncoding,
		bytes: ByteArray,
		pathKey: String,
		commitOrder: Int,
	): String {
		val hash = computeObjectHash(type, encoding, bytes)
		objects.putIfAbsent(hash, PackObjectInput(hash, type, encoding, bytes, pathKey, commitOrder))
		return hash
	}

	override fun get(hash: String): V3Object? = objects[hash]?.let { V3Object(it.hash, it.type, it.encoding, it.bytes) }
	override fun has(hash: String): Boolean = hash in objects
	fun allInputs(): List<PackObjectInput> = objects.values.toList()
	fun size(): Int = objects.size
	fun clear() = objects.clear()

	companion object {
		fun computeObjectHash(type: PackObjectType, encoding: PackObjectEncoding, bytes: ByteArray): String {
			val md = PackFileV3.threadLocalSha256()
			md.update(type.code)
			md.update(encoding.code)
			md.update(bytes)
			return java.util.HexFormat.of().formatHex(md.digest())
		}
	}
}

/**
 * Layered store: reads from pending writes -> loose overlay -> packfile readers (newest first).
 * Writes only new objects (not already present in any existing pack) into [pending].
 */
internal class CompositeV3ObjectStore(
	private val packs: List<PackFileV3Reader> = emptyList(),
	private val looseLoader: ((String) -> V3Object?)? = null,
) : V3ObjectStore {
	private val pending = LinkedHashMap<String, PackObjectInput>()

	override fun put(
		type: PackObjectType,
		encoding: PackObjectEncoding,
		bytes: ByteArray,
		pathKey: String,
		commitOrder: Int,
	): String {
		val hash = InMemoryV3ObjectStore.computeObjectHash(type, encoding, bytes)
		if (hash !in pending && !hasInBacking(hash)) {
			pending[hash] = PackObjectInput(hash, type, encoding, bytes, pathKey, commitOrder)
		}
		return hash
	}

	override fun get(hash: String): V3Object? {
		pending[hash]?.let { return V3Object(it.hash, it.type, it.encoding, it.bytes) }
		looseLoader?.invoke(hash)?.let { return it }
		for (i in packs.indices.reversed()) {
			packs[i].readObject(hash)?.let { return it }
		}
		return null
	}

	override fun has(hash: String): Boolean = hash in pending || hasInBacking(hash)

	private fun hasInBacking(hash: String): Boolean {
		for (i in packs.indices.reversed()) {
			if (packs[i].has(hash)) return true
		}
		return looseLoader?.invoke(hash) != null
	}

	fun pendingInputs(): List<PackObjectInput> = pending.values.toList()
	fun pendingCount(): Int = pending.size
	fun clearPending() = pending.clear()
}

/**
 * Fine-grained Merkle Tree for Project Format v3.
 *
 * Splits each workspace snapshot into a hierarchy of content-addressed trees & blobs:
 * - Root Tree -> `document`, `source`, extra sources, `layers`, `settings`, `layout`, `materials`, `rig`
 * - `rig` Subtree -> `core`, `importedCmo3`, `modifierStack` (split per instance), `physics`, `warps`,
 *   `swings`, `interiorEffects`, `keyformSetEdits`, `hitAreas`, `clips`, `simulations` + `bakes`,
 *   `journal` (persistent 64-entry chunks), `overrides`, and `extensions` (unknown-key passthrough).
 */
internal object MerkleTreeV3 {
	const val JOURNAL_CHUNK_SIZE = 64

	private val json = Json { ignoreUnknownKeys = true }

	private val sourceKeys = listOf("canvasWidth", "canvasHeight", "groups", "layers")
	private val layerKeys = listOf("layerVisibility", "deletedLayerIds", "layerOverrides", "parentOverrides", "meshOverrides", "textureOverrides")
	private val sourceParts = mapOf("generationSource" to "generation-source", "meshSource" to "mesh-source", "placementSource" to "placement-source")
	private val layoutParts = mapOf(WorkspaceLayoutCodec.LAYOUT to "layout", WorkspaceLayoutCodec.MATERIALS to "materials")
	private val clipKeys = setOf("motions", "motionSources", "motionPresets", "expressions", "pose")
	private val rigCoreKeys = setOf(
		"importedLayerIds", "skeleton", "assetLayers", "calibrationLayerIds", "splitBaselineLayerIds",
		"splitDrawableIds", "structure", "parameters", "deletedParameterIds", "keyformDeletes",
		"keyformCopies", "physicsDisabled", "physicsOrder", "physicsFps",
	)
	private val rigDedicatedKeys = setOf(
		"importedCmo3", "modifierStack", "physics", "warps", "swings", "interiorEffects",
		"keyformSets", "hitAreas", "simulations", "authoringJournal", "meshSeeds", "landmarks",
	) + clipKeys

	private const val JOURNAL = "authoringJournal"
	private const val SIMULATIONS = "simulations"
	private const val OVERRIDE = "generated_override"
	private const val BAKE_REF = WorkspaceStore.BAKE_REF

	data class WrittenTree(
		val rootTreeHash: String,
		val usedCapabilities: Set<String>,
		val usedSchemas: Map<String, Int>,
		val pluginReferences: Set<JsonObject>,
		val rasterFiles: Set<String>,
	)

	fun writeSnapshot(snapshot: JsonObject, store: V3ObjectStore, commitOrder: Int = 0): WrittenTree {
		val capabilities = LinkedHashSet<String>()
		val schemas = LinkedHashMap<String, Int>()
		val pluginReferences = LinkedHashSet<JsonObject>()
		val rootEntries = LinkedHashMap<String, String>()

		fun putJsonBlob(pathKey: String, value: JsonElement, preferBinaryFloat: Boolean = false, type: PackObjectType = PackObjectType.BLOB): String {
			val (encoding, bytes) = ByteShuffleFloatCodec.encodeJson(value, preferBinaryFloat)
			if (encoding == PackObjectEncoding.BINARY_FLOAT_JSON) {
				capabilities.add(ProjectCapabilities.BINARY_FLOAT_V1)
			}
			return store.put(type, encoding, bytes, pathKey, commitOrder)
		}

		fun putTree(pathKey: String, entries: Map<String, String>, meta: Map<String, JsonElement> = emptyMap()): String {
			val treeObj = buildJsonObject {
				put("kind", "tree")
				putJsonObject("entries") {
					entries.toSortedMap().forEach { (k, v) -> put(k, v) }
				}
				if (meta.isNotEmpty()) {
					putJsonObject("meta") { meta.toSortedMap().forEach { (k, v) -> put(k, v) } }
				}
			}
			val bytes = treeObj.toString().encodeToByteArray()
			return store.put(PackObjectType.TREE, PackObjectEncoding.CANONICAL_JSON, bytes, pathKey, commitOrder)
		}

		fun subset(keys: List<String>) = JsonObject(snapshot.filterKeys { it in keys })

		subset(sourceKeys).takeIf { it.isNotEmpty() }?.let {
			rootEntries["source"] = putJsonBlob("source", it, preferBinaryFloat = true)
			schemas[ProjectSchemaRegistry.SOURCE] = 1
		}
		subset(layerKeys).takeIf { it.isNotEmpty() }?.let {
			rootEntries["layers"] = putJsonBlob("layers", it, preferBinaryFloat = true)
			schemas[ProjectSchemaRegistry.LAYERS] = 1
		}
		snapshot["settings"]?.let {
			rootEntries["settings"] = putJsonBlob("settings", JsonObject(mapOf("settings" to it)))
			schemas[ProjectSchemaRegistry.SETTINGS] = 1
		}
		for ((key, kind) in sourceParts) {
			snapshot[key]?.let {
				rootEntries[kind] = putJsonBlob(kind, JsonObject(mapOf(key to it)))
				schemas[ProjectSchemaRegistry.SOURCE] = 1
			}
		}
		for ((key, kind) in layoutParts) {
			snapshot[key]?.let {
				rootEntries[kind] = putJsonBlob(kind, JsonObject(mapOf(key to it)))
				schemas[if (kind == "layout") ProjectSchemaRegistry.LAYOUT else ProjectSchemaRegistry.MATERIALS] = 1
			}
		}

		// Fine-grained Rig subtree split
		(snapshot["rigEdits"] as? JsonObject)?.let { rig ->
			capabilities.add(ProjectCapabilities.TREE_RIG_SPLIT_V1)
			val rigEntries = LinkedHashMap<String, String>()

			// 1. Core scalar/small rig fields
			val core = JsonObject(rig.filterKeys { it in rigCoreKeys })
			if (core.isNotEmpty()) {
				rigEntries["core"] = putJsonBlob("rig/core", core)
				schemas[ProjectSchemaRegistry.RIG_CORE] = 1
			}

			// 2. importedCmo3
			rig["importedCmo3"]?.let { cmo3 ->
				rigEntries["importedCmo3"] = putJsonBlob("rig/importedCmo3", cmo3)
				schemas[ProjectSchemaRegistry.RIG_IMPORTED_CMO3] = 1
			}

			// 3. modifierStack (split by modifier instance ID)
			(rig["modifierStack"] as? JsonObject)?.let { stack ->
				pluginReferences.addAll(RigModifierJson.runtimePluginReferenceObjects(stack))
				rigEntries["modifierStack"] = writeModifierStackTree(stack, store, commitOrder, capabilities)
				schemas[ProjectSchemaRegistry.RIG_MODIFIERS] = 1
			}

			// 3b. meshSeeds (split per layer ID with binary float encoding)
			(rig["meshSeeds"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { seeds ->
				val seedEntries = LinkedHashMap<String, String>()
				for (layerId in seeds.keys.sorted()) {
					seedEntries[layerId] = putJsonBlob("rig/meshSeeds/$layerId", seeds.getValue(layerId), preferBinaryFloat = true)
				}
				rigEntries["meshSeeds"] = putTree("rig/meshSeeds", seedEntries)
				schemas[ProjectSchemaRegistry.RIG_MESH_SEEDS] = 1
			}
			(rig["landmarks"] as? JsonObject)?.let { landmarks ->
				rigEntries["landmarks"] = putJsonBlob("rig/landmarks", landmarks, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_LANDMARKS] = 1
			}

			// 4. physics, warps, swings, hitAreas (float arrays auto-shuffled when present)
			rig["physics"]?.let {
				rigEntries["physics"] = putJsonBlob("rig/physics", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_PHYSICS] = 1
			}
			rig["warps"]?.let {
				rigEntries["warps"] = putJsonBlob("rig/warps", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_WARPS] = 1
			}
			rig["swings"]?.let {
				rigEntries["swings"] = putJsonBlob("rig/swings", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_SWINGS] = 1
			}
			rig["hitAreas"]?.let {
				rigEntries["hitAreas"] = putJsonBlob("rig/hitAreas", it)
				schemas[ProjectSchemaRegistry.RIG_HIT_AREAS] = 1
			}

			// 5. Numeric-heavy rig sub-nodes: interiorEffects & keyformSetEdits (binary float encoded)
			rig["interiorEffects"]?.let {
				rigEntries["interiorEffects"] = putJsonBlob("rig/interiorEffects", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_INTERIOR_EFFECTS] = 1
			}
			rig["keyformSets"]?.let {
				rigEntries["keyformSetEdits"] = putJsonBlob("rig/keyformSetEdits", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_KEYFORMS] = 1
			}

			// 6. clips (motions, motionSources, motionPresets, expressions, pose)
			val clips = JsonObject(rig.filterKeys { it in clipKeys })
			if (clips.isNotEmpty()) {
				rigEntries["clips"] = putJsonBlob("rig/clips", clips, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_CLIPS] = 1
			}

			// 7. simulations + independent content-addressed bakes
			(rig[SIMULATIONS] as? JsonArray)?.let { simulations ->
				val sharedSims = buildJsonArray {
					for (simElem in simulations) {
						val simObj = simElem as? JsonObject
						val bake = simObj?.get("bake") as? JsonObject
						if (bake == null) {
							add(simElem)
						} else {
							val bakeHash = putJsonBlob("rig/bakes", bake, preferBinaryFloat = true, type = PackObjectType.BAKE)
							add(JsonObject(simObj + ("bake" to buildJsonObject { put(BAKE_REF, bakeHash) })))
						}
					}
				}
				rigEntries["simulations"] = putJsonBlob("rig/simulations", sharedSims)
				schemas[ProjectSchemaRegistry.RIG_SIMULATIONS] = 1
			}

			// 8. authoringJournal -> persistent 64-entry chunks + separate overrides blob
			(rig[JOURNAL] as? JsonArray)?.let { journal ->
				val (generated, authored) = journal.withIndex().partition { (_, command) ->
					(command as? JsonObject)?.get("op")?.jsonPrimitive?.contentOrNull == OVERRIDE
				}
				val authoredEntries = authored.map { it.value }
				if (authoredEntries.isNotEmpty() || generated.isEmpty()) {
					capabilities.add(ProjectCapabilities.JOURNAL_CHUNKED_V1)
					val chunkHashes = ArrayList<String>()
					var i = 0
					while (i < authoredEntries.size) {
						val end = minOf(i + JOURNAL_CHUNK_SIZE, authoredEntries.size)
						val chunkArray = JsonArray(authoredEntries.subList(i, end))
						val chunkHash = putJsonBlob(
							pathKey = "rig/journal/chunk-${chunkHashes.size}",
							value = chunkArray,
							preferBinaryFloat = true,
							type = PackObjectType.JOURNAL_CHUNK,
						)
						chunkHashes.add(chunkHash)
						i = end
					}
					val journalIndex = buildJsonObject {
						put("kind", "journal-tree")
						put("chunkSize", JOURNAL_CHUNK_SIZE)
						put("count", authoredEntries.size)
						putJsonArray("chunks") { chunkHashes.forEach { add(JsonPrimitive(it)) } }
					}
					rigEntries["journal"] = store.put(
						PackObjectType.TREE,
						PackObjectEncoding.CANONICAL_JSON,
						journalIndex.toString().encodeToByteArray(),
						"rig/journal",
						commitOrder,
					)
					schemas[ProjectSchemaRegistry.RIG_JOURNAL] = 1
				}
				if (generated.isNotEmpty()) {
					val overridesJson = buildJsonObject {
						putJsonArray("entries") {
							generated.forEach { (index, command) ->
								add(buildJsonObject {
									put("index", index)
									put("command", command)
								})
							}
						}
					}
					rigEntries["overrides"] = putJsonBlob("rig/overrides", overridesJson, preferBinaryFloat = true)
					schemas[ProjectSchemaRegistry.RIG_OVERRIDES] = 1
				}
			}

			// 9. Unknown/extension keys inside rigEdits (passthrough preservation)
			val unknownRig = JsonObject(rig.filterKeys { it !in rigCoreKeys && it !in rigDedicatedKeys })
			if (unknownRig.isNotEmpty()) {
				rigEntries["extensions"] = putJsonBlob("rig/extensions", unknownRig)
			}

			rootEntries["rig"] = putTree("rig", rigEntries)
		}

		// Remaining top-level document keys
		val knownTop = (sourceKeys + layerKeys + "settings" + sourceParts.keys + layoutParts.keys + "rigEdits").toSet()
		val docRest = JsonObject(snapshot.filterKeys { it !in knownTop })
		if (docRest.isNotEmpty()) {
			rootEntries["document"] = putJsonBlob("document", docRest)
			schemas[ProjectSchemaRegistry.DOCUMENT] = 1
		}

		val rootTreeHash = putTree("", rootEntries)
		return WrittenTree(
			rootTreeHash = rootTreeHash,
			usedCapabilities = capabilities,
			usedSchemas = schemas,
			pluginReferences = pluginReferences,
			rasterFiles = WorkspaceStore.rasterFiles(snapshot),
		)
	}

	private fun writeModifierStackTree(
		stack: JsonObject,
		store: V3ObjectStore,
		commitOrder: Int,
		capabilities: MutableSet<String>,
	): String {
		val instancesKey = when {
			stack["instances"] is JsonArray -> "instances"
			stack["modifiers"] is JsonArray -> "modifiers"
			else -> null
		}
		if (instancesKey == null) {
			val (enc, bytes) = ByteShuffleFloatCodec.encodeJson(stack, preferBinaryFloat = true)
			if (enc == PackObjectEncoding.BINARY_FLOAT_JSON) {
				capabilities.add(ProjectCapabilities.BINARY_FLOAT_V1)
			}
			return store.put(PackObjectType.BLOB, enc, bytes, "rig/modifierStack", commitOrder)
		}
		val instances = stack.getValue(instancesKey).jsonArray
		val entries = LinkedHashMap<String, String>()
		val meta = JsonObject(stack.filterKeys { it != instancesKey })
		entries["__meta"] = store.put(
			PackObjectType.BLOB,
			PackObjectEncoding.CANONICAL_JSON,
			meta.toString().encodeToByteArray(),
			"rig/modifierStack/__meta",
			commitOrder,
		)
		val instanceOrder = ArrayList<String>(instances.size)
		instances.forEachIndexed { idx, elem ->
			val rawId = (elem as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
			val key = if (rawId != null && "instance/$rawId" !in entries) "instance/$rawId" else "instance/#$idx"
			instanceOrder.add(key)
			val (enc, bytes) = ByteShuffleFloatCodec.encodeJson(elem, preferBinaryFloat = true)
			if (enc == PackObjectEncoding.BINARY_FLOAT_JSON) {
				capabilities.add(ProjectCapabilities.BINARY_FLOAT_V1)
			}
			entries[key] = store.put(PackObjectType.BLOB, enc, bytes, "rig/modifierStack/$key", commitOrder)
		}
		val keyOrder = stack.keys.toList()
		val treeObj = buildJsonObject {
			put("kind", "modifier-stack-tree")
			put("instancesKey", instancesKey)
			putJsonArray("keyOrder") { keyOrder.forEach { add(JsonPrimitive(it)) } }
			putJsonArray("order") { instanceOrder.forEach { add(JsonPrimitive(it)) } }
			putJsonObject("entries") { entries.toSortedMap().forEach { (k, v) -> put(k, v) } }
		}
		return store.put(
			PackObjectType.TREE,
			PackObjectEncoding.CANONICAL_JSON,
			treeObj.toString().encodeToByteArray(),
			"rig/modifierStack",
			commitOrder,
		)
	}

	fun readSnapshot(rootTreeHash: String, store: V3ObjectStore): JsonObject {
		val rootTree = readJsonObject(rootTreeHash, store)
		require(rootTree["kind"]?.jsonPrimitive?.contentOrNull == "tree") { "Expected root tree object: $rootTreeHash" }
		val rootEntries = rootTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }

		val snapshot = LinkedHashMap<String, JsonElement>()
		rootEntries["document"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		rootEntries["settings"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		rootEntries["source"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		for (kind in sourceParts.values) {
			rootEntries[kind]?.let { snapshot.putAll(readJsonObject(it, store)) }
		}
		for (kind in layoutParts.values) {
			rootEntries[kind]?.let { snapshot.putAll(readJsonObject(it, store)) }
		}
		rootEntries["layers"]?.let { snapshot.putAll(readJsonObject(it, store)) }

		rootEntries["rig"]?.let { rigHash ->
			val rigTree = readJsonObject(rigHash, store)
			require(rigTree["kind"]?.jsonPrimitive?.contentOrNull == "tree") { "Expected rig tree object: $rigHash" }
			val rigEntries = rigTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
			val rig = LinkedHashMap<String, JsonElement>()

			rigEntries["core"]?.let { rig.putAll(readJsonObject(it, store)) }
			rigEntries["importedCmo3"]?.let { rig["importedCmo3"] = readJsonElement(it, store) }
			rigEntries["modifierStack"]?.let { rig["modifierStack"] = readModifierStack(it, store) }
			rigEntries["meshSeeds"]?.let { seedsHash ->
				val seedsTree = readJsonObject(seedsHash, store)
				require(seedsTree["kind"]?.jsonPrimitive?.contentOrNull == "tree") { "Expected meshSeeds tree object: $seedsHash" }
				val entries = seedsTree.getValue("entries").jsonObject
				val map = LinkedHashMap<String, JsonElement>(entries.size)
				for ((layerId, hashElem) in entries) {
					map[layerId] = readJsonObject(hashElem.jsonPrimitive.content, store)
				}
				rig["meshSeeds"] = JsonObject(map)
			}
			rigEntries["landmarks"]?.let { rig["landmarks"] = readJsonElement(it, store) }
			rigEntries["physics"]?.let { rig["physics"] = readJsonElement(it, store) }
			rigEntries["warps"]?.let { rig["warps"] = readJsonElement(it, store) }
			rigEntries["swings"]?.let { rig["swings"] = readJsonElement(it, store) }
			rigEntries["interiorEffects"]?.let { rig["interiorEffects"] = readJsonElement(it, store) }
			rigEntries["keyformSetEdits"]?.let { rig["keyformSets"] = readJsonElement(it, store) }
			rigEntries["hitAreas"]?.let { rig["hitAreas"] = readJsonElement(it, store) }
			rigEntries["clips"]?.let { rig.putAll(readJsonObject(it, store)) }

			rigEntries["simulations"]?.let { simsHash ->
				val sims = readJsonElement(simsHash, store).jsonArray
				val resolved = buildJsonArray {
					for (elem in sims) {
						val obj = elem as? JsonObject
						val bakeRef = (obj?.get("bake") as? JsonObject)?.takeIf { it.size == 1 && BAKE_REF in it }
						if (bakeRef == null) {
							add(elem)
						} else {
							val bakeHash = bakeRef.getValue(BAKE_REF).jsonPrimitive.content
							val bake = readJsonObject(bakeHash, store)
							add(JsonObject(obj + ("bake" to bake)))
						}
					}
				}
				rig[SIMULATIONS] = resolved
			}

			val authored: List<JsonElement>? = rigEntries["journal"]?.let { journalHash ->
				val jTree = readJsonObject(journalHash, store)
				require(jTree["kind"]?.jsonPrimitive?.contentOrNull == "journal-tree") { "Expected journal-tree: $journalHash" }
				val expectedCount = jTree.getValue("count").jsonPrimitive.int
				val chunks = jTree.getValue("chunks").jsonArray.map { it.jsonPrimitive.content }
				val list = ArrayList<JsonElement>(expectedCount)
				for (chunkHash in chunks) {
					val chunkArr = readJsonElement(chunkHash, store).jsonArray
					list.addAll(chunkArr)
				}
				require(list.size == expectedCount) { "Journal chunk entry count mismatch: expected $expectedCount, got ${list.size}" }
				list
			}
			val generated: List<JsonObject>? = rigEntries["overrides"]?.let { ovHash ->
				readJsonObject(ovHash, store).getValue("entries").jsonArray.map { it.jsonObject }
			}
			if (authored != null || generated != null) {
				val placed = generated.orEmpty().associate {
					it.getValue("index").jsonPrimitive.int to it.getValue("command")
				}
				val size = authored.orEmpty().size + generated.orEmpty().size
				require(placed.size == generated.orEmpty().size && placed.keys.all { it in 0 until size }) {
					"Invalid override positions in v3 journal"
				}
				val iter = authored.orEmpty().iterator()
				rig[JOURNAL] = JsonArray(List(size) { idx -> placed[idx] ?: iter.next() })
			}

			rigEntries["extensions"]?.let { rig.putAll(readJsonObject(it, store)) }
			snapshot["rigEdits"] = JsonObject(rig)
		}

		return JsonObject(snapshot)
	}

	private fun readModifierStack(hash: String, store: V3ObjectStore): JsonObject {
		val obj = requireNotNull(store.get(hash)) { "Missing modifierStack object: $hash" }
		val elem = ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes).jsonObject
		if (obj.type != PackObjectType.TREE || elem["kind"]?.jsonPrimitive?.contentOrNull != "modifier-stack-tree") {
			return elem
		}
		val instancesKey = elem.getValue("instancesKey").jsonPrimitive.content
		val entries = elem.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
		val order = elem.getValue("order").jsonArray.map { it.jsonPrimitive.content }
		val keyOrder = elem["keyOrder"]?.jsonArray?.map { it.jsonPrimitive.content }
		val meta = entries["__meta"]?.let { readJsonObject(it, store) } ?: JsonObject(emptyMap())
		val list = order.map { key ->
			val h = requireNotNull(entries[key]) { "Missing modifier instance entry: $key" }
			readJsonElement(h, store)
		}
		val instancesArray = JsonArray(list)
		val result = LinkedHashMap<String, JsonElement>()
		if (keyOrder != null) {
			for (k in keyOrder) {
				if (k == instancesKey) result[k] = instancesArray
				else meta[k]?.let { result[k] = it }
			}
			for ((k, v) in meta) if (k !in result) result[k] = v
			if (instancesKey !in result) result[instancesKey] = instancesArray
		} else {
			result.putAll(meta)
			result[instancesKey] = instancesArray
		}
		return JsonObject(result)
	}

	/**
	 * Fast Merkle Tree diff between two root tree hashes.
	 * Skips any subtree whose SHA-256 is identical without reading its children.
	 */
	fun diffTrees(baseTreeHash: String, tipTreeHash: String, store: V3ObjectStore): MerkleTreeDiff {
		val added = ArrayList<String>()
		val removed = ArrayList<String>()
		val modified = ArrayList<String>()
		var unchanged = 0

		fun walk(prefix: String, baseHash: String?, tipHash: String?) {
			if (baseHash == tipHash) {
				if (baseHash != null) unchanged++
				return
			}
			if (baseHash == null && tipHash != null) {
				added.add(prefix)
				return
			}
			if (baseHash != null && tipHash == null) {
				removed.add(prefix)
				return
			}
			val baseObj = store.get(baseHash!!)
			val tipObj = store.get(tipHash!!)
			if (baseObj?.type == PackObjectType.TREE && tipObj?.type == PackObjectType.TREE) {
				val baseJson = ByteShuffleFloatCodec.decodeJson(baseObj.encoding, baseObj.bytes).jsonObject
				val tipJson = ByteShuffleFloatCodec.decodeJson(tipObj.encoding, tipObj.bytes).jsonObject
				val baseEntries = (baseJson["entries"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }
				val tipEntries = (tipJson["entries"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }
				if (baseEntries != null && tipEntries != null) {
					val allKeys = (baseEntries.keys + tipEntries.keys).sorted()
					for (k in allKeys) {
						val childPath = if (prefix.isEmpty()) k else "$prefix/$k"
						walk(childPath, baseEntries[k], tipEntries[k])
					}
					return
				}
			}
			modified.add(prefix)
		}

		walk("", baseTreeHash, tipTreeHash)
		return MerkleTreeDiff(added, removed, modified, unchanged)
	}

	/**
	 * Collects every object hash reachable from [rootTreeHashes] along with its Merkle `(pathKey, commitOrder)`
	 * so repack/GC preserves cross-object compression grouping by `(type, pathKey, commitOrder)`.
	 * Only inspects `rig/simulations` blobs for `$bake` references instead of decoding every JSON blob.
	 */
	fun collectReachableWithPaths(rootTreeHashes: Collection<String>, store: V3ObjectStore): Map<String, Pair<String, Int>> {
		val visited = LinkedHashMap<String, Pair<String, Int>>()
		data class Visit(val hash: String, val pathKey: String, val commitOrder: Int)
		val queue = ArrayDeque<Visit>()
		rootTreeHashes.forEachIndexed { commitIdx, rootHash ->
			if (rootHash !in visited) {
				visited[rootHash] = "" to commitIdx
				queue.add(Visit(rootHash, "", commitIdx))
			}
		}

		while (queue.isNotEmpty()) {
			val (hash, pathKey, commitOrder) = queue.removeFirst()
			val obj = store.get(hash) ?: continue
			if (obj.type == PackObjectType.TREE) {
				val treeJson = ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes).jsonObject
				(treeJson["entries"] as? JsonObject)?.forEach { (key, v) ->
					val child = v.jsonPrimitive.content
					val childPath = if (pathKey.isEmpty()) key else "$pathKey/$key"
					if (child !in visited) {
						visited[child] = childPath to commitOrder
						queue.add(Visit(child, childPath, commitOrder))
					}
				}
				(treeJson["chunks"] as? JsonArray)?.forEachIndexed { chunkIdx, v ->
					val child = v.jsonPrimitive.content
					val childPath = "$pathKey/chunk-$chunkIdx"
					if (child !in visited) {
						visited[child] = childPath to commitOrder
						queue.add(Visit(child, childPath, commitOrder))
					}
				}
			} else if (obj.type == PackObjectType.BLOB && pathKey == "rig/simulations") {
				// Simulations blob may reference BAKE objects via {"$bake": "<sha256>"}
				runCatching { ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes) }.getOrNull()?.let { elem ->
					collectBakeRefs(elem) { bakeHash ->
						if (bakeHash !in visited) {
							visited[bakeHash] = "rig/bakes" to commitOrder
							queue.add(Visit(bakeHash, "rig/bakes", commitOrder))
						}
					}
				}
			}
		}
		return visited
	}

	/** Collects every object hash reachable from [rootTreeHashes] (for GC / repack). */
	fun collectReachableObjects(rootTreeHashes: Collection<String>, store: V3ObjectStore): Set<String> =
		collectReachableWithPaths(rootTreeHashes, store).keys

	/**
	 * Collects all plugin reference objects referenced by `rig/modifierStack` across [rootTreeHashes]
	 * without decoding full snapshots.
	 */
	fun collectPluginReferences(rootTreeHashes: Collection<String>, store: V3ObjectStore): Set<JsonObject> {
		val refs = LinkedHashSet<JsonObject>()
		val seenRigTrees = HashSet<String>()
		val seenModifierStacks = HashSet<String>()
		for (rootHash in rootTreeHashes.distinct()) {
			val rootObj = store.get(rootHash) ?: continue
			if (rootObj.type != PackObjectType.TREE) continue
			val rootTree = runCatching { ByteShuffleFloatCodec.decodeJson(rootObj.encoding, rootObj.bytes).jsonObject }.getOrNull() ?: continue
			val rigHash = (rootTree["entries"] as? JsonObject)?.get("rig")?.jsonPrimitive?.contentOrNull ?: continue
			if (!seenRigTrees.add(rigHash)) continue
			val rigObj = store.get(rigHash) ?: continue
			if (rigObj.type != PackObjectType.TREE) continue
			val rigTree = runCatching { ByteShuffleFloatCodec.decodeJson(rigObj.encoding, rigObj.bytes).jsonObject }.getOrNull() ?: continue
			val stackHash = (rigTree["entries"] as? JsonObject)?.get("modifierStack")?.jsonPrimitive?.contentOrNull ?: continue
			if (!seenModifierStacks.add(stackHash)) continue
			runCatching { readModifierStack(stackHash, store) }.getOrNull()?.let { stack ->
				refs.addAll(RigModifierJson.runtimePluginReferenceObjects(stack))
			}
		}
		return refs
	}

	/**
	 * Collects all external ZIP archive blobs reachable from [rootTreeHashes]:
	 * - `first`: raster filenames under `assets/` (referenced by `source`, `*-source`, and `materials`)
	 * - `second`: rig checkpoint object SHA-256 hashes under `rig/objects/<hash>.bin`
	 */
	fun collectReachableExternalBlobs(
		rootTreeHashes: Collection<String>,
		store: V3ObjectStore,
	): Pair<Set<String>, Set<String>> {
		val rasterFiles = LinkedHashSet<String>()
		val rigObjectHashes = LinkedHashSet<String>()
		val seenRasterBlobs = HashSet<String>()
		val seenRigTrees = HashSet<String>()
		val seenJournalTrees = HashSet<String>()
		val seenJournalChunks = HashSet<String>()
		val seenOverrides = HashSet<String>()
		val rasterSubtrees = listOf("source", "generation-source", "mesh-source", "placement-source", "materials", "extensions")
		for (rootHash in rootTreeHashes.distinct()) {
			val rootObj = store.get(rootHash) ?: continue
			if (rootObj.type != PackObjectType.TREE) continue
			val rootTree = runCatching { ByteShuffleFloatCodec.decodeJson(rootObj.encoding, rootObj.bytes).jsonObject }.getOrNull() ?: continue
			val rootEntries = rootTree["entries"] as? JsonObject ?: continue
			for (key in rasterSubtrees) {
				val blobHash = rootEntries[key]?.jsonPrimitive?.contentOrNull ?: continue
				if (!seenRasterBlobs.add(blobHash)) continue
				runCatching { readJsonObject(blobHash, store) }.getOrNull()?.let { blob ->
					rasterFiles.addAll(WorkspaceStore.rasterFiles(blob))
				}
			}
			val rigHash = rootEntries["rig"]?.jsonPrimitive?.contentOrNull ?: continue
			if (!seenRigTrees.add(rigHash)) continue
			val rigObj = store.get(rigHash) ?: continue
			if (rigObj.type != PackObjectType.TREE) continue
			val rigTree = runCatching { ByteShuffleFloatCodec.decodeJson(rigObj.encoding, rigObj.bytes).jsonObject }.getOrNull() ?: continue
			val rigEntries = rigTree["entries"] as? JsonObject ?: continue
			rigEntries["journal"]?.jsonPrimitive?.contentOrNull?.let { journalHash ->
				if (seenJournalTrees.add(journalHash)) {
					runCatching { readJsonElement(journalHash, store) }.getOrNull()?.let { elem ->
						if (elem is JsonObject && elem["kind"]?.jsonPrimitive?.contentOrNull == "journal-tree") {
							for (chunkElem in (elem["chunks"] as? JsonArray).orEmpty()) {
								val chunkHash = chunkElem.jsonPrimitive.contentOrNull ?: continue
								if (!seenJournalChunks.add(chunkHash)) continue
								runCatching { readJsonElement(chunkHash, store) }.getOrNull()?.let { chunk ->
									val list = (chunk as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
									rigObjectHashes.addAll(RigObjects.checkpointHashes(list))
								}
							}
						} else if (elem is JsonArray) {
							rigObjectHashes.addAll(RigObjects.checkpointHashes(elem.mapNotNull { it as? JsonObject }))
						}
					}
				}
			}
			rigEntries["overrides"]?.jsonPrimitive?.contentOrNull?.let { ovHash ->
				if (seenOverrides.add(ovHash)) {
					runCatching { readJsonObject(ovHash, store) }.getOrNull()?.let { ovObj ->
						val commands = (ovObj["entries"] as? JsonArray).orEmpty()
							.mapNotNull { (it as? JsonObject)?.get("command") as? JsonObject }
						rigObjectHashes.addAll(RigObjects.checkpointHashes(commands))
					}
				}
			}
		}
		return rasterFiles to rigObjectHashes
	}

	private fun collectBakeRefs(elem: JsonElement, onHash: (String) -> Unit) {
		when (elem) {
			is JsonObject -> {
				if (elem.size == 1 && BAKE_REF in elem) {
					elem.getValue(BAKE_REF).jsonPrimitive.contentOrNull?.let(onHash)
				} else {
					elem.values.forEach { collectBakeRefs(it, onHash) }
				}
			}
			is JsonArray -> elem.forEach { collectBakeRefs(it, onHash) }
			else -> Unit
		}
	}

	private fun readJsonElement(hash: String, store: V3ObjectStore): JsonElement {
		val obj = requireNotNull(store.get(hash)) { "Missing v3 object: $hash" }
		return ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes)
	}

	private fun readJsonObject(hash: String, store: V3ObjectStore): JsonObject =
		readJsonElement(hash, store).jsonObject
}
