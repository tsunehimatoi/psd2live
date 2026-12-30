package io.github.psd2live.project

import io.github.psd2live.document.RigModifierJson
import io.github.psd2live.document.RigObjects
import io.github.psd2live.document.scene.SceneStateCodec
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
 * Splits each clean single-source workspace snapshot into a hierarchy of content-addressed trees & blobs:
 * - Root Tree -> `document`, `source`, `layers`, `settings`, `layout`, `assets`, `scene`, `atlas`, `rig`
 * - `rig` Subtree -> `core`, `modifierStack` (split per instance), `landmarks`, `physics`,
 *   `swings`, `interiorEffects`, `hitAreas`, `clips`, `simulations` + `bakes`, and `extensions`.
 */
internal object MerkleTreeV3 {
	private val json = Json { ignoreUnknownKeys = true }

	private val sourceKeys = listOf("canvasWidth", "canvasHeight", "groups", "layers")
	private val layerKeys = listOf("layerVisibility", "layerOverrides", "parentOverrides", "meshOverrides")
	private val layoutParts = mapOf(
		WorkspaceLayoutCodec.LAYOUT to "layout",
		AssetPoolCodec.ASSETS to "assets",
	)
	private val clipKeys = setOf("motions", "motionSources", "motionPresets", "expressions", "pose")
	private val rigCoreKeys = setOf(
		"skeleton", "physicsDisabled", "physicsOrder", "physicsFps",
		"touchPolicies", "meshColliders", "colliders", "dynamicSurfaces", "logicGraph",
	)
	private val rigDedicatedKeys = setOf(
		"modifierStack", "physics", "swings", "interiorEffects",
		"hitAreas", "simulations", "landmarks",
	) + clipKeys

	private const val SIMULATIONS = "simulations"
	private const val BAKE_REF = WorkspaceStore.BAKE_REF
	internal const val LEGACY_SUBTREE_MARKER = "__legacy_subtree__"
	private val cleanRootTreeKeys = setOf("document", "settings", "source", "layout", "assets", "scene", "atlas", "layers", "rig")
	private val cleanRigTreeKeys = setOf("core", "modifierStack", "landmarks", "physics", "swings", "interiorEffects", "hitAreas", "clips", "simulations", "extensions")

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
		for ((key, kind) in layoutParts) {
			snapshot[key]?.let {
				rootEntries[kind] = putJsonBlob(kind, JsonObject(mapOf(key to it)))
				schemas[if (kind == "layout") ProjectSchemaRegistry.LAYOUT else ProjectSchemaRegistry.ASSETS] = 1
			}
		}

		(snapshot[SceneStateCodec.SCENE] as? JsonObject)?.let { sceneObj ->
			rootEntries[SceneStateCodec.SCENE] = writeSceneTree(sceneObj, store, commitOrder, capabilities)
			schemas[ProjectSchemaRegistry.SCENE] = 1
		}
		snapshot[AtlasStateCodec.ATLAS]?.let { atlasObj ->
			rootEntries[AtlasStateCodec.ATLAS] = putJsonBlob(
				AtlasStateCodec.ATLAS,
				JsonObject(mapOf(AtlasStateCodec.ATLAS to atlasObj)),
				preferBinaryFloat = true,
			)
			schemas[ProjectSchemaRegistry.ATLAS] = 1
		}

		// Fine-grained Rig subtree split
		(snapshot["rigEdits"] as? JsonObject)?.let { rig ->
			capabilities.add(ProjectCapabilities.TREE_RIG_SPLIT_V1)
			val rigEntries = LinkedHashMap<String, String>()

			val core = JsonObject(rig.filterKeys { it in rigCoreKeys })
			if (core.isNotEmpty()) {
				rigEntries["core"] = putJsonBlob("rig/core", core)
				schemas[ProjectSchemaRegistry.RIG_CORE] = 1
			}

			(rig["modifierStack"] as? JsonObject)?.let { stack ->
				pluginReferences.addAll(RigModifierJson.runtimePluginReferenceObjects(stack))
				rigEntries["modifierStack"] = writeModifierStackTree(stack, store, commitOrder, capabilities)
				schemas[ProjectSchemaRegistry.RIG_MODIFIERS] = 1
			}

			(rig["landmarks"] as? JsonObject)?.let { landmarks ->
				rigEntries["landmarks"] = putJsonBlob("rig/landmarks", landmarks, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_LANDMARKS] = 1
			}

			rig["physics"]?.let {
				rigEntries["physics"] = putJsonBlob("rig/physics", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_PHYSICS] = 1
			}
			rig["swings"]?.let {
				rigEntries["swings"] = putJsonBlob("rig/swings", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_SWINGS] = 1
			}
			rig["hitAreas"]?.let {
				rigEntries["hitAreas"] = putJsonBlob("rig/hitAreas", it)
				schemas[ProjectSchemaRegistry.RIG_HIT_AREAS] = 1
			}
			rig["interiorEffects"]?.let {
				rigEntries["interiorEffects"] = putJsonBlob("rig/interiorEffects", it, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_INTERIOR_EFFECTS] = 1
			}

			val clips = JsonObject(rig.filterKeys { it in clipKeys })
			if (clips.isNotEmpty()) {
				rigEntries["clips"] = putJsonBlob("rig/clips", clips, preferBinaryFloat = true)
				schemas[ProjectSchemaRegistry.RIG_CLIPS] = 1
			}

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

			val unknownRig = JsonObject(rig.filterKeys { it !in rigCoreKeys && it !in rigDedicatedKeys })
			if (unknownRig.isNotEmpty()) {
				rigEntries["extensions"] = putJsonBlob("rig/extensions", unknownRig)
			}

			rootEntries["rig"] = putTree("rig", rigEntries)
		}

		val knownTop = (sourceKeys + layerKeys + "settings" + layoutParts.keys + SceneStateCodec.SCENE + AtlasStateCodec.ATLAS + "rigEdits").toSet()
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

	private fun writeSceneTree(
		scene: JsonObject,
		store: V3ObjectStore,
		commitOrder: Int,
		capabilities: MutableSet<String>,
	): String {
		fun putSceneBlob(pathKey: String, value: JsonElement): String {
			val (enc, bytes) = ByteShuffleFloatCodec.encodeJson(value, preferBinaryFloat = true)
			if (enc == PackObjectEncoding.BINARY_FLOAT_JSON) {
				capabilities.add(ProjectCapabilities.BINARY_FLOAT_V1)
			}
			return store.put(PackObjectType.BLOB, enc, bytes, pathKey, commitOrder)
		}
		val entries = LinkedHashMap<String, String>()
		val splitKeys = setOf("meshes", "keyforms", "deformers")
		val meta = JsonObject(scene.filterKeys { it !in splitKeys })
		entries["__meta"] = putSceneBlob("scene/__meta", meta)
		(scene["deformers"] as? JsonArray)?.let {
			entries["deformers"] = putSceneBlob("scene/deformers", it)
		}
		(scene["keyforms"] as? JsonArray)?.let {
			entries["keyforms"] = putSceneBlob("scene/keyforms", it)
		}
		val meshOrder = ArrayList<String>()
		(scene["meshes"] as? JsonArray)?.let { meshes ->
			val meshEntries = LinkedHashMap<String, String>()
			meshes.forEachIndexed { idx, elem ->
				val rawId = (elem as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
				val key = if (rawId != null && rawId !in meshEntries) rawId else "#$idx"
				meshOrder.add(key)
				meshEntries[key] = putSceneBlob("scene/meshes/$key", elem)
			}
			val meshesTree = buildJsonObject {
				put("kind", "scene-meshes-tree")
				putJsonArray("order") { meshOrder.forEach { add(JsonPrimitive(it)) } }
				putJsonObject("entries") { meshEntries.toSortedMap().forEach { (k, v) -> put(k, v) } }
			}
			entries["meshes"] = store.put(
				PackObjectType.TREE,
				PackObjectEncoding.CANONICAL_JSON,
				meshesTree.toString().encodeToByteArray(),
				"scene/meshes",
				commitOrder,
			)
		}
		val sceneTree = buildJsonObject {
			put("kind", "scene-tree")
			putJsonObject("entries") { entries.toSortedMap().forEach { (k, v) -> put(k, v) } }
		}
		return store.put(
			PackObjectType.TREE,
			PackObjectEncoding.CANONICAL_JSON,
			sceneTree.toString().encodeToByteArray(),
			"scene",
			commitOrder,
		)
	}

	private fun readSceneTree(hash: String, store: V3ObjectStore): JsonObject {
		val obj = requireNotNull(store.get(hash)) { "Missing scene object: $hash" }
		val elem = ByteShuffleFloatCodec.decodeJson(obj.encoding, obj.bytes).jsonObject
		if (obj.type != PackObjectType.TREE || elem["kind"]?.jsonPrimitive?.contentOrNull != "scene-tree") {
			return elem
		}
		val entries = elem.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
		val result = LinkedHashMap<String, JsonElement>()
		entries["__meta"]?.let { result.putAll(readJsonObject(it, store)) }
		entries["deformers"]?.let { result["deformers"] = readJsonElement(it, store) }
		entries["meshes"]?.let { meshesHash ->
			val mTree = readJsonObject(meshesHash, store)
			require(mTree["kind"]?.jsonPrimitive?.contentOrNull == "scene-meshes-tree") { "Expected scene-meshes-tree: $meshesHash" }
			val order = mTree.getValue("order").jsonArray.map { it.jsonPrimitive.content }
			val mEntries = mTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
			result["meshes"] = JsonArray(order.map { key -> readJsonElement(mEntries.getValue(key), store) })
		}
		entries["keyforms"]?.let { result["keyforms"] = readJsonElement(it, store) }
		return JsonObject(result)
	}

	fun readSnapshot(rootTreeHash: String, store: V3ObjectStore): JsonObject {
		val rootTree = readJsonObject(rootTreeHash, store)
		require(rootTree["kind"]?.jsonPrimitive?.contentOrNull == "tree") { "Expected root tree object: $rootTreeHash" }
		val rootEntries = rootTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }

		val snapshot = LinkedHashMap<String, JsonElement>()
		rootEntries["document"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		rootEntries["settings"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		rootEntries["source"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		for (kind in layoutParts.values) {
			rootEntries[kind]?.let { snapshot.putAll(readJsonObject(it, store)) }
		}
		rootEntries[SceneStateCodec.SCENE]?.let { snapshot[SceneStateCodec.SCENE] = readSceneTree(it, store) }
		rootEntries[AtlasStateCodec.ATLAS]?.let { snapshot.putAll(readJsonObject(it, store)) }
		rootEntries["layers"]?.let { snapshot.putAll(readJsonObject(it, store)) }
		val unknownRootSubtrees = rootEntries.keys - cleanRootTreeKeys
		if (unknownRootSubtrees.isNotEmpty()) {
			snapshot[LEGACY_SUBTREE_MARKER] = JsonArray(unknownRootSubtrees.sorted().map(::JsonPrimitive))
		}

		rootEntries["rig"]?.let { rigHash ->
			val rigTree = readJsonObject(rigHash, store)
			require(rigTree["kind"]?.jsonPrimitive?.contentOrNull == "tree") { "Expected rig tree object: $rigHash" }
			val rigEntries = rigTree.getValue("entries").jsonObject.mapValues { it.value.jsonPrimitive.content }
			val rig = LinkedHashMap<String, JsonElement>()

			rigEntries["core"]?.let { rig.putAll(readJsonObject(it, store)) }
			rigEntries["modifierStack"]?.let { rig["modifierStack"] = readModifierStack(it, store) }
			rigEntries["landmarks"]?.let { rig["landmarks"] = readJsonElement(it, store) }
			rigEntries["physics"]?.let { rig["physics"] = readJsonElement(it, store) }
			rigEntries["swings"]?.let { rig["swings"] = readJsonElement(it, store) }
			rigEntries["interiorEffects"]?.let { rig["interiorEffects"] = readJsonElement(it, store) }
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

			rigEntries["extensions"]?.let { rig.putAll(readJsonObject(it, store)) }
			val unknownRigSubtrees = rigEntries.keys - cleanRigTreeKeys
			if (unknownRigSubtrees.isNotEmpty()) {
				rig[LEGACY_SUBTREE_MARKER] = JsonArray(unknownRigSubtrees.sorted().map(::JsonPrimitive))
			}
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
	 * - `first`: raster filenames under `assets/` (referenced by `source` and `assets`)
	 * - `second`: rig object SHA-256 hashes under `rig/objects/<hash>.bin`
	 */
	fun collectReachableExternalBlobs(
		rootTreeHashes: Collection<String>,
		store: V3ObjectStore,
	): Pair<Set<String>, Set<String>> {
		val rasterFiles = LinkedHashSet<String>()
		val seenRasterBlobs = HashSet<String>()
		val rasterSubtrees = listOf("source", "assets", "extensions")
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
		}
		return rasterFiles to emptySet()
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
