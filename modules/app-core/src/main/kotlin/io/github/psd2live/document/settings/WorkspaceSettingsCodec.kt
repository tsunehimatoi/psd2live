/** JSON codecs and partial-merge helpers for workspace pipeline, rig, atlas, and history settings. */
package io.github.psd2live.document.settings
import kotlinx.serialization.json.*
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.MeshFillParameters
import io.github.psd2live.document.MeshFillRanges
import io.github.psd2live.document.MeshWrapRange
import io.github.psd2live.document.MouthCurve
import io.github.psd2live.document.MouthCurvePoint
import io.github.psd2live.document.PipelineConfig

/** Domain setting codecs; independent of Compose state and the MCP transport. */
object WorkspaceSettingsCodec {
    private val fillJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun encodeFillParameters(value: MeshFillParameters): JsonElement =
        fillJson.encodeToJsonElement(value)

    /** Missing groups or fields keep their defaults; a malformed value falls back to [fallback]. */
    fun decodeFillParameters(
        value: JsonElement?, fallback: MeshFillParameters = MeshFillParameters(),
    ): MeshFillParameters =
        value?.let { runCatching { fillJson.decodeFromJsonElement<MeshFillParameters>(it) }.getOrNull() }
            ?: fallback

    /** Applies per-group [changes] onto [base]; omitted groups and fields keep their values. Rejects unknown or out-of-range fields. */
    fun mergeFillParameters(
        base: MeshFillParameters, changes: JsonObject,
    ): MeshFillParameters {
        val current = encodeFillParameters(base).jsonObject
        val merged = buildJsonObject {
            current.forEach { (group, fields) -> put(group, fields) }
            changes.forEach { (group, fields) ->
                val known = requireNotNull(current[group]?.jsonObject) { "Unknown fill parameter group: $group" }
                val update = runCatching { fields.jsonObject }.getOrNull() ?: error("$group must be an object")
                require(update.keys.all { it in known }) { "Unknown $group parameter: ${update.keys - known.keys}" }
                require(update.values.all { (it as? JsonPrimitive)?.doubleOrNull?.isFinite() == true }) { "$group parameters must be numbers" }
                put(group, JsonObject(known + update))
            }
        }
        val result = fillJson.decodeFromJsonElement<MeshFillParameters>(merged)
        val r = MeshFillRanges
        fun check(name: String, value: Float, range: ClosedFloatingPointRange<Float>) =
            require(value in range) { "$name is outside its UI range $range" }
        listOf("poisson" to result.poisson.edgeRatio, "quadtree" to result.quadtree.edgeRatio,
            "fractal" to result.fractal.edgeRatio, "paving" to result.paving.edgeRatio)
            .forEach { (group, value) -> check("$group.edgeRatio", value, r.edgeRatio) }
        listOf("poisson" to result.poisson.gradation, "quadtree" to result.quadtree.gradation,
            "fractal" to result.fractal.gradation, "paving" to result.paving.gradation)
            .forEach { (group, value) -> check("$group.gradation", value, r.gradation) }
        check("poisson.jitter", result.poisson.jitter, r.jitter)
        check("quadtree.angle", result.quadtree.angle, r.angle)
        check("fractal.angle", result.fractal.angle, r.angle)
        require(result.paving.maxRows in r.maxRows) { "paving.maxRows is outside its UI range ${r.maxRows}" }
        check("streamline.creaseSensitivity", result.streamline.creaseSensitivity, r.creaseSensitivity)
        check("streamline.sharpAngle", result.streamline.sharpAngle, r.sharpAngle)
        check("streamline.edgeBandStepRatio", result.streamline.edgeBandStepRatio, r.edgeBandStepRatio)
        require(result.streamline.maxInteriorVertices in r.maxInteriorVertices) {
            "streamline.maxInteriorVertices is outside its UI range ${r.maxInteriorVertices}"
        }
        return result
    }

    fun encodeRigTuning(value: RigTuning): JsonObject = buildJsonObject {
        value.toMap().forEach { (id, v) -> put(id, v) }
    }

    /** Missing or unknown values keep [fallback]'s; every value is clamped to its range. */
    fun decodeRigTuning(
        value: JsonElement?, fallback: RigTuning = RigTuning(),
    ): RigTuning {
        val obj = (value as? JsonObject) ?: return fallback
        return RigTuning.fromMap(
            obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.floatOrNull?.let { k to it } }.toMap(), fallback)
    }

    /** Applies [changes] onto [base]; omitted values keep theirs. Rejects unknown, non-numeric or out-of-range values. */
    fun mergeRigTuning(
        base: RigTuning, changes: JsonObject,
    ): RigTuning = changes.entries.fold(base) { tuning, (id, value) ->
        val field = requireNotNull(RigTuning.fieldById[id]) { "Unknown rigTuning value: $id" }
        val number = (value as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() } ?: error("rigTuning.$id must be a number")
        require(number in field.range) { "rigTuning.$id is outside its UI range ${field.range}" }
        field.set(tuning, number)
    }

    /** Settings key of the rig recipe ([RigRecipe]); absent in a project saved before it, which reads as legacy. */
    const val RIG = "rig"

    /** The stored form of a modern [value]: the bases and modules it changed. A legacy recipe has none ([encode] leaves the key out). */
    fun encodeRecipe(value: RigRecipe): JsonObject = buildJsonObject {
        val recipe = value.normalized()
        if (recipe.bases.isNotEmpty()) putJsonObject("bases") {
            recipe.bases.forEach { (area, choice) ->
                putJsonObject(area) {
                    put("base", choice.base); put("version", choice.version)
                    if (choice.values.isNotEmpty()) putJsonObject("values") { choice.values.forEach { (id, v) -> put(id, v) } }
                }
            }
        }
        if (recipe.modules.isNotEmpty()) putJsonObject("modules") {
            recipe.modules.forEach { (id, choice) ->
                putJsonObject(id) {
                    choice.on?.let { put("on", it) }
                    put("version", choice.version)
                    if (choice.values.isNotEmpty()) putJsonObject("values") { choice.values.forEach { (knob, v) -> put(knob, v) } }
                }
            }
        }
        if (recipe.moves.isNotEmpty()) putJsonObject("moves") {
            recipe.moves.forEach { (feature, handles) ->
                putJsonObject(feature) { handles.forEach { (handle, move) -> put(handle, buildJsonArray { add(move.dx); add(move.dy) }) } }
            }
        }
        if (recipe.eyeParts.isNotEmpty()) putJsonObject("eyeParts") {
            recipe.eyeParts.forEach { (layer, parts) -> putJsonObject(layer) {
                parts.forEach { (id, part) -> put(id, EyePartOverrideCodec.encode(part)) }
            } }
        }
    }

    private fun move(value: JsonElement?): FeatureMove? = (value as? JsonArray)?.takeIf { it.size == 2 }?.let { pair ->
        val dx = (pair[0] as? JsonPrimitive)?.floatOrNull; val dy = (pair[1] as? JsonPrimitive)?.floatOrNull
        if (dx == null || dy == null || !dx.isFinite() || !dy.isFinite()) null else FeatureMove(dx, dy)
    }

    private fun numbers(value: JsonElement?): Map<String, Float> =
        (value as? JsonObject).orEmpty().mapNotNull { (k, v) -> (v as? JsonPrimitive)?.floatOrNull?.let { k to it } }.toMap()

    /** A stored recipe; areas, bases, modules and values this version does not know are skipped, so a later project still opens. */
    fun decodeRecipe(value: JsonElement?): RigRecipe {
        val obj = value as? JsonObject ?: return RigRecipe.Legacy
        val bases = (obj["bases"] as? JsonObject).orEmpty().mapNotNull { (area, entry) ->
            val choice = entry as? JsonObject ?: return@mapNotNull null
            val base = (choice["base"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            area to BaseChoice(base, (choice["version"] as? JsonPrimitive)?.intOrNull ?: 1, numbers(choice["values"]))
        }.toMap()
        val modules = (obj["modules"] as? JsonObject).orEmpty().mapNotNull { (id, entry) ->
            val choice = entry as? JsonObject ?: return@mapNotNull null
            id to ModuleChoice((choice["on"] as? JsonPrimitive)?.booleanOrNull,
                (choice["version"] as? JsonPrimitive)?.intOrNull ?: 1, numbers(choice["values"]))
        }.toMap()
        val moves = (obj["moves"] as? JsonObject).orEmpty().mapValues { (_, handles) ->
            (handles as? JsonObject).orEmpty().mapNotNull { (handle, v) -> move(v)?.let { handle to it } }.toMap()
        }
        val eyeParts = (obj["eyeParts"] as? JsonObject).orEmpty().mapValues { (_, parts) ->
            (parts as? JsonObject).orEmpty().mapNotNull { (id, entry) ->
                runCatching { EyePartOverrideCodec.decode(entry.jsonObject) }.getOrNull()?.let { id to it }
            }.toMap()
        }
        return RigRecipe(true, bases, modules, moves, eyeParts).normalized()
    }

    private fun JsonElement?.objectOrEmpty(what: String): JsonObject = when (this) {
        null, JsonNull -> JsonObject(emptyMap())
        is JsonObject -> this
        else -> error("$what must be an object")
    }

    /**
     * Applies a `rig` change onto [base]: null returns the project to the legacy recipe; an object upgrades a legacy
     * project and then sets, per area of `bases`, its base and values (null back to the default), and per module of
     * `modules` whether it is `on` and its values (null back to on at the defaults). Values of a kept base or module
     * merge with the ones it had. A module standing for an older setting ([RigModule.setting])
     * is switched through that setting: its `on` comes back in the second value, keyed by the setting. Rejects unknown
     * areas, bases, modules and values, values outside their ranges, and values for a setting's module.
     */
    fun mergeRecipe(
        base: RigRecipe, changes: JsonElement,
    ): Pair<RigRecipe, Map<String, Boolean>> {
        if (changes == JsonNull) return RigRecipe.Legacy to emptyMap()
        val obj = changes as? JsonObject ?: error("rig must be an object or null")
        require(obj.keys.all { it in setOf("bases", "modules", "moves", "eyeParts") }) { "rig takes bases, modules, moves and eyeParts" }
        val start = if (base.modern) base else RigRecipe.Modern
        val bases = start.bases.toMutableMap()
        val modules = start.modules.toMutableMap()
        val settings = LinkedHashMap<String, Boolean>()
        fun values(where: String, entry: JsonObject, knob: (String) -> RecipeKnob?) =
            (entry["values"] as? JsonObject).orEmpty().mapValues { (knobId, v) ->
                val descriptor = requireNotNull(knob(knobId)) { "Unknown value of $where: $knobId" }
                val number = (v as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() } ?: error("$where.values.$knobId must be a number")
                require(number in descriptor.range) { "$where.values.$knobId is outside its UI range ${descriptor.range}" }
                number
            }
        obj["bases"].objectOrEmpty("rig.bases").forEach { (areaId, entry) ->
            val area = requireNotNull(RigModules.area(areaId)) { "Unknown rig area: $areaId" }
            if (entry == JsonNull) { bases -= areaId; return@forEach }
            val choice = entry as? JsonObject ?: error("rig.bases.$areaId must be an object or null")
            require(choice.keys.all { it == "base" || it == "version" || it == "values" }) { "rig.bases.$areaId takes base, version and values" }
            val id = (choice["base"] as? JsonPrimitive)?.contentOrNull ?: start.base(areaId).id
            val chosen = requireNotNull(area.bases.firstOrNull { it.id == id }) { "Unknown base for $areaId: $id" }
            val kept = bases[areaId]?.takeIf { it.base == id }?.values.orEmpty()
            bases[areaId] = BaseChoice(id, chosen.version, kept + values("rig.bases.$areaId", choice, chosen::knob))
        }
        obj["modules"].objectOrEmpty("rig.modules").forEach { (id, entry) ->
            val module = requireNotNull(RigModules.module(id)) { "Unknown rig module: $id" }
            if (entry == JsonNull) {
                val setting = module.setting
                if (setting != null) settings[setting] = true else modules.remove(id)
                return@forEach
            }
            val choice = entry as? JsonObject ?: error("rig.modules.$id must be an object or null")
            require(choice.keys.all { it == "on" || it == "version" || it == "values" }) { "rig.modules.$id takes on, version and values" }
            val on = choice["on"]?.let { (it as? JsonPrimitive)?.booleanOrNull ?: error("rig.modules.$id.on must be a boolean") }
            val setting = module.setting
            if (setting != null) {
                require("values" !in choice) { "$id has no values" }
                if (on != null) settings[setting] = on
                return@forEach
            }
            val kept = modules[id]
            modules[id] = ModuleChoice(on ?: kept?.on, module.version,
                kept?.values.orEmpty() + values("rig.modules.$id", choice, module::knob))
        }
        // Moved feature handles: [dx, dy] canvas pixels replaces a handle's move, null returns it (or a whole feature) to the fit.
        val moves = start.moves.mapValues { it.value.toMutableMap() }.toMutableMap()
        obj["moves"].objectOrEmpty("rig.moves").forEach { (feature, entry) ->
            require(feature in FeatureHandles.features) { "Unknown feature: $feature" }
            if (entry == JsonNull) { moves -= feature; return@forEach }
            val handles = entry as? JsonObject ?: error("rig.moves.$feature must be an object or null")
            val current = moves.getOrPut(feature) { mutableMapOf() }
            handles.forEach { (handle, v) ->
                require(FeatureHandles.known(feature, handle)) { "Unknown handle of $feature: $handle" }
                if (v == JsonNull) current -= handle else current[handle] = move(v) ?: error("rig.moves.$feature.$handle must be [dx, dy] or null")
            }
        }
        val eyeParts = obj["eyeParts"]?.let { EyePartOverrideCodec.merge(start.eyeParts, it) } ?: start.eyeParts
        return RigRecipe(true, bases, modules, moves, eyeParts).normalized() to settings
    }

    fun decodeMouthCurve(value: JsonElement?): MouthCurve? = runCatching {
        MouthCurve(value!!.jsonArray.map { p ->
            MouthCurvePoint(p.jsonObject.getValue("x").jsonPrimitive.float,
                p.jsonObject.getValue("y").jsonPrimitive.float)
        })
    }.getOrNull()

    /** Settings key of the optional atlas budget; absent keeps the legacy atlasSize/texturePadding behaviour. */
    const val ATLAS = "atlas"

    /** Settings key of the optional history compaction settings; absent keeps defaults for backward compatibility. */
    const val HISTORY_COMPACTION = "historyCompaction"

    fun encodeHistoryCompaction(value: HistoryCompactionSettings): JsonObject = buildJsonObject {
        put("historyCompactionEnabled", value.historyCompactionEnabled)
        put("historyStepThreshold", value.historyStepThreshold)
        put("historySizeThresholdMb", value.historySizeThresholdMb)
        put("historyHotKeepSteps", value.historyHotKeepSteps)
        put("historyReflogRetentionDays", value.historyReflogRetentionDays)
    }

    /**
     * Decode [HistoryCompactionSettings] from either top-level keys or a nested [HISTORY_COMPACTION] object.
     * Missing or malformed fields keep [fallback]'s values so older settings JSON always decodes cleanly.
     */
    fun decodeHistoryCompaction(
        settings: JsonObject?,
        fallback: HistoryCompactionSettings = HistoryCompactionSettings.Default,
    ): HistoryCompactionSettings {
        if (settings == null) return fallback
        val nested = settings[HISTORY_COMPACTION] as? JsonObject
        fun bool(key: String, default: Boolean): Boolean =
            (settings[key] as? JsonPrimitive)?.booleanOrNull
                ?: (nested?.get(key) as? JsonPrimitive)?.booleanOrNull
                ?: default
        fun intIn(key: String, range: IntRange, default: Int): Int {
            val raw = (settings[key] as? JsonPrimitive)?.intOrNull
                ?: (nested?.get(key) as? JsonPrimitive)?.intOrNull
                ?: return default
            return raw.coerceIn(range)
        }
        return HistoryCompactionSettings(
            historyCompactionEnabled = bool("historyCompactionEnabled", fallback.historyCompactionEnabled),
            historyStepThreshold = intIn("historyStepThreshold", HistoryCompactionSettings.STEP_THRESHOLD_RANGE, fallback.historyStepThreshold),
            historySizeThresholdMb = intIn("historySizeThresholdMb", HistoryCompactionSettings.SIZE_THRESHOLD_MB_RANGE, fallback.historySizeThresholdMb),
            historyHotKeepSteps = intIn("historyHotKeepSteps", HistoryCompactionSettings.HOT_KEEP_STEPS_RANGE, fallback.historyHotKeepSteps),
            historyReflogRetentionDays = intIn("historyReflogRetentionDays", HistoryCompactionSettings.REFLOG_RETENTION_DAYS_RANGE, fallback.historyReflogRetentionDays),
        )
    }

    /** Applies [changes] onto [base]; omitted fields keep their values. Rejects unknown, wrong-type, or out-of-range fields. */
    fun mergeHistoryCompaction(
        base: HistoryCompactionSettings,
        changes: JsonObject,
    ): HistoryCompactionSettings {
        val allowed = setOf(
            "historyCompactionEnabled",
            "historyStepThreshold",
            "historySizeThresholdMb",
            "historyHotKeepSteps",
            "historyReflogRetentionDays",
        )
        require(changes.keys.all { it in allowed }) { "Unknown historyCompaction setting: ${changes.keys - allowed}" }
        val enabled = changes["historyCompactionEnabled"]?.let { raw ->
            (raw as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: throw IllegalArgumentException("historyCompactionEnabled must be a boolean")
        } ?: base.historyCompactionEnabled
        fun intField(key: String, range: IntRange, current: Int): Int {
            val raw = changes[key] ?: return current
            val num = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
                ?.takeIf { it.isFinite() && it % 1.0 == 0.0 && it >= Int.MIN_VALUE.toDouble() && it <= Int.MAX_VALUE.toDouble() }
                ?.toInt()
                ?: throw IllegalArgumentException("$key must be an integer")
            require(num in range) { "$key is outside its valid range $range" }
            return num
        }
        return HistoryCompactionSettings(
            historyCompactionEnabled = enabled,
            historyStepThreshold = intField("historyStepThreshold", HistoryCompactionSettings.STEP_THRESHOLD_RANGE, base.historyStepThreshold),
            historySizeThresholdMb = intField("historySizeThresholdMb", HistoryCompactionSettings.SIZE_THRESHOLD_MB_RANGE, base.historySizeThresholdMb),
            historyHotKeepSteps = intField("historyHotKeepSteps", HistoryCompactionSettings.HOT_KEEP_STEPS_RANGE, base.historyHotKeepSteps),
            historyReflogRetentionDays = intField("historyReflogRetentionDays", HistoryCompactionSettings.REFLOG_RETENTION_DAYS_RANGE, base.historyReflogRetentionDays),
        )
    }

    private val atlasPageSizes = (8..14).mapTo(LinkedHashSet()) { 1 shl it }
    private val atlasAllowedKeys = setOf(
        "pageSize",
        "maxPages",
        "padding",
        "safetyMarginPx",
        "bleedEdgeColors",
        "rotationMode",
        "compressUniformRegions",
        "allowHollowNesting",
        "shrinkTailPage",
    )

    fun encodeAtlasConfig(value: AtlasPackConfig): JsonObject = buildJsonObject {
        put("pageSize", value.pageSize)
        put("maxPages", value.maxPages)
        put("padding", value.safetyMarginPx)
        put("safetyMarginPx", value.safetyMarginPx)
        put("bleedEdgeColors", value.bleedEdgeColors)
        put("rotationMode", value.rotationMode.name)
        put("compressUniformRegions", value.compressUniformRegions)
        put("allowHollowNesting", value.allowHollowNesting)
        put("shrinkTailPage", value.shrinkTailPage)
    }

    /** Validates a `settings_update` patch for the nested `atlas` object (or null to clear). */
    fun validateAtlasChanges(value: JsonElement) {
        if (value == JsonNull) return
        val obj = value as? JsonObject ?: throw IllegalArgumentException("atlas must be an object or null")
        mergeAtlasConfig(AtlasPackConfig(), obj)
    }

    /** Applies partial [changes] onto [base]; rejects unknown, wrong-type, conflicting, or out-of-range fields. */
    fun mergeAtlasConfig(base: AtlasPackConfig, changes: JsonObject): AtlasPackConfig {
        require(changes.keys.all { it in atlasAllowedKeys }) {
            "Unknown atlas setting: ${changes.keys - atlasAllowedKeys}"
        }
        fun intField(key: String): Int? {
            val raw = changes[key] ?: return null
            val num = (raw as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
                ?.takeIf { it.isFinite() && it % 1.0 == 0.0 && it >= Int.MIN_VALUE.toDouble() && it <= Int.MAX_VALUE.toDouble() }
                ?.toInt()
                ?: throw IllegalArgumentException("atlas.$key must be an integer")
            return num
        }
        fun boolField(key: String, current: Boolean): Boolean {
            val raw = changes[key] ?: return current
            return (raw as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: throw IllegalArgumentException("atlas.$key must be a boolean")
        }
        val pageSize = intField("pageSize")?.also {
            require(it in atlasPageSizes) { "atlas.pageSize must be a power of two in 256..16384" }
        } ?: base.pageSize
        val maxPages = intField("maxPages")?.also {
            require(it in 1..64) { "atlas.maxPages must lie in 1..64" }
        } ?: base.maxPages
        val safetyMargin = intField("safetyMarginPx")?.also {
            require(it in 0..32) { "atlas.safetyMarginPx must lie in 0..32" }
        }
        val paddingAlias = intField("padding")?.also {
            require(it in 0..32) { "atlas.padding must lie in 0..32" }
        }
        if (safetyMargin != null && paddingAlias != null) {
            require(safetyMargin == paddingAlias) { "atlas.safetyMarginPx and atlas.padding conflict ($safetyMargin vs $paddingAlias)" }
        }
        val effectiveMargin = safetyMargin ?: paddingAlias ?: base.safetyMarginPx
        val rotationMode = changes["rotationMode"]?.let { raw ->
            val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: throw IllegalArgumentException("atlas.rotationMode must be a string")
            AtlasRotationMode.entries.firstOrNull { it.name.equals(text, ignoreCase = true) }
                ?: throw IllegalArgumentException("Invalid atlas rotationMode: $text")
        } ?: base.rotationMode
        return base.copy(
            pageSize = pageSize,
            maxPages = maxPages,
            safetyMarginPx = effectiveMargin,
            bleedEdgeColors = boolField("bleedEdgeColors", base.bleedEdgeColors),
            rotationMode = rotationMode,
            compressUniformRegions = boolField("compressUniformRegions", base.compressUniformRegions),
            allowHollowNesting = boolField("allowHollowNesting", base.allowHollowNesting),
            shrinkTailPage = boolField("shrinkTailPage", base.shrinkTailPage),
        )
    }

    /** The stored atlas pack config, or null when [settings] has none. */
    fun decodeAtlasConfig(settings: JsonObject): AtlasPackConfig? {
        val value = settings[ATLAS] as? JsonObject ?: return null
        fun int(name: String) = value[name]?.let { it.jsonPrimitive.intOrNull ?: throw IllegalArgumentException("Invalid atlas $name") }
        fun bool(name: String, default: Boolean) = value[name]?.let { it.jsonPrimitive.booleanOrNull ?: throw IllegalArgumentException("Invalid atlas $name") } ?: default
        val rot = value["rotationMode"]?.jsonPrimitive?.contentOrNull?.let { raw ->
            AtlasRotationMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: throw IllegalArgumentException("Invalid atlas rotationMode: $raw")
        } ?: AtlasRotationMode.ORTHOGONAL_90
        val fallback = fallbackAtlasConfig(settings)
        val rawPageSize = int("pageSize") ?: fallback.pageSize
        val pageSize = generateSequence(AtlasPackConfig.MIN_PAGE_SIZE) { it * 2 }
            .firstOrNull { it >= rawPageSize || it >= AtlasPackConfig.MAX_PAGE_SIZE }
            ?: AtlasPackConfig.MAX_PAGE_SIZE
        val margin = (int("safetyMarginPx") ?: int("padding") ?: fallback.safetyMarginPx)
            .coerceIn(0, AtlasPackConfig.MAX_SAFETY_MARGIN_PX)
        return AtlasPackConfig(
            pageSize = pageSize.coerceIn(AtlasPackConfig.MIN_PAGE_SIZE, AtlasPackConfig.MAX_PAGE_SIZE),
            maxPages = (int("maxPages") ?: fallback.maxPages).coerceIn(1, AtlasPackConfig.MAX_PAGES_LIMIT),
            safetyMarginPx = margin,
            bleedEdgeColors = bool("bleedEdgeColors", true),
            rotationMode = rot,
            compressUniformRegions = bool("compressUniformRegions", true),
            allowHollowNesting = bool("allowHollowNesting", true),
            shrinkTailPage = bool("shrinkTailPage", true),
        )
    }

    /** Effective [AtlasPackConfig] derived from [settings] (nested `atlas` object or top-level scalar defaults). */
    fun atlasPackConfig(settings: JsonObject): AtlasPackConfig = decodeAtlasConfig(settings) ?: fallbackAtlasConfig(settings)

    private fun fallbackAtlasConfig(settings: JsonObject): AtlasPackConfig {
        val defaults = PipelineConfig()
        val rawPageSize = settings["atlasSize"]?.jsonPrimitive?.intOrNull ?: defaults.atlasSize
        val margin = settings["texturePadding"]?.jsonPrimitive?.intOrNull ?: defaults.texturePadding
        return AtlasPackConfig.fromLegacyScalars(rawPageSize, margin)
    }

    fun encode(config: PipelineConfig): JsonObject = buildJsonObject {
        fun scalar(key: String) = WorkspaceSettingsSchema.putEncodedScalar(this, config, key)
        listOf(
            "atlasSize", "meshSpacing", "meshUnits", "meshTrace", "meshAlphaCoverage", "meshWrap",
            "meshOuterMargin", "meshEdgeMode", "meshEdgeWidth", "meshMaxEdgeDistance", "meshInteriorDensity",
            "meshFillAlgorithm", "meshSuppressBoundaryDiagonals",
        ).forEach(::scalar)
        put("meshFillParameters", encodeFillParameters(config.meshFillParameters))
        putJsonObject("meshOverrides") {
            config.meshOverrides.toSortedMap().forEach { (k, v) ->
                put(k, buildJsonObject {
                    put("outerMargin", v.outerMargin)
                    put("edgeMode", v.edgeMode.name)
                    put("edgeWidth", v.edgeWidth)
                    put("maxEdgeDistance", v.maxEdgeDistance)
                    put("interiorDensity", v.interiorDensity)
                    put("fillAlgorithm", v.fillAlgorithm.name)
                    put("suppressBoundaryDiagonals", v.suppressBoundaryDiagonals)
                    put("fillParameters", encodeFillParameters(v.fillParameters))
                    if (v.wrap != 0f) put("wrap", v.wrap)
                    v.alphaCoverage?.let { put("alphaCoverage", it) }
                    v.alphaThreshold?.let { put("alphaThreshold", it) }
                })
            }
        }
        putJsonObject("drawOrderOverrides") { config.drawOrderOverrides.toSortedMap().forEach { (k, v) -> put(k, v) } }
        listOf("drawOrderStep", "texturePadding", "alphaThreshold", "headStrength", "bodyStrength").forEach(::scalar)
        put("rigTuning", encodeRigTuning(config.rigTuning))
        // Absent means the legacy recipe, so the settings of projects saved before it keep their exact text.
        if (config.recipe.modern) put(RIG, encodeRecipe(config.recipe))
        val effectiveAtlasConfig = if (config.atlas.config == AtlasPackConfig() &&
            (config.atlasSize != 4096 || config.texturePadding != AtlasPackConfig.DEFAULT_SAFETY_MARGIN_PX)
        ) {
            AtlasPackConfig.fromLegacyScalars(config.atlasSize, config.texturePadding)
        } else config.atlas.config
        put(ATLAS, encodeAtlasConfig(effectiveAtlasConfig))
        listOf("meshOnly", "generateDeformers", "featureDisplacementEnabled", "mouthOutlineEnabled", "mouthShape").forEach(::scalar)
        putJsonArray("mouthCurve") { config.mouthCurve.points.forEach { p ->
            add(buildJsonObject { put("x", p.x); put("y", p.y) })
        } }
        listOf(
            "mouthColor", "mouthThickness",
            "seeThroughBrows", "seeThroughEyes", "seeThroughOpacity",
            "exportMotions", "motionBasic", "motionIdle", "motionBlink", "motionNod", "motionShake", "motionSkeleton",
            "generatePhysics", "physicsFrontHair", "physicsBackHair", "physicsEyeJelly",
            "hairSimulationFront", "hairSimulationBack",
            "exportCmo3", "exportMoc3", "exportJson", "exportCan3", "runtimeTarget",
            "exportHiddenParts", "exportHiddenDrawables", "exportGuideImageParts",
            "exportIncludePhysics", "exportIncludeUserData", "exportIncludeDisplayInfo", "exportPixelsPerUnit",
        ).forEach(::scalar)
    }

    /** A stored [MeshSettings.wrap]: absent or invalid is no wrap. */
    fun decodeWrap(value: JsonElement?): Float = (value as? JsonPrimitive)?.floatOrNull
        ?.takeIf { it.isFinite() }?.coerceIn(MeshWrapRange) ?: 0f

    /**
     * Core v1 snapshot keys always emitted together by [encode]. A complete pre-recipe v1 snapshot contains all of
     * these without [RIG]; a partial settings patch (such as `{"atlasSize": 4096}`) keeps `base.recipe` instead of
     * resetting it to [RigRecipe.Legacy].
     */
    private val LEGACY_SNAPSHOT_KEYS = setOf(
        "atlasSize", "meshSpacing", "texturePadding", "alphaThreshold", "meshOnly", "generateDeformers",
    )

    private fun isCompleteLegacySnapshot(value: JsonObject): Boolean =
        LEGACY_SNAPSHOT_KEYS.all { it in value }

    /** Decode workspace setting fields via [WorkspaceSettingsSchema] without constructing UI state. */
    fun decode(value: JsonObject, base: PipelineConfig = PipelineConfig()): PipelineConfig =
        WorkspaceSettingsSchema.decodeScalars(value, base).copy(
            drawOrderOverrides = value["drawOrderOverrides"]?.jsonObject?.mapValues { it.value.jsonPrimitive.float.coerceIn(0f, 1000f) } ?: base.drawOrderOverrides,
            meshFillParameters = decodeFillParameters(value["meshFillParameters"], base.meshFillParameters),
            rigTuning = decodeRigTuning(value["rigTuning"] ?: value["bodyTuning"], base.rigTuning),
            recipe = if (RIG in value) decodeRecipe(value[RIG])
                else if (isCompleteLegacySnapshot(value)) RigRecipe.Legacy else base.recipe,
            mouthCurve = decodeMouthCurve(value["mouthCurve"]) ?: base.mouthCurve,
            atlas = if (ATLAS in value) {
                decodeAtlasConfig(value)?.let { base.atlas.copy(config = it) } ?: base.atlas
            } else if ("atlasSize" in value || "texturePadding" in value) {
                base.atlas.copy(config = fallbackAtlasConfig(value))
            } else base.atlas,
        )
}
