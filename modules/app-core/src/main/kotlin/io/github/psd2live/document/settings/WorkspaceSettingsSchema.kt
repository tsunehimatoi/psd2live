/** Declarative scalar and complex setting schema registry for PipelineConfig JSON serialization. */
package io.github.psd2live.document.settings
import kotlinx.serialization.json.*
import io.github.psd2live.document.LEGACY_DRAW_ORDER_STEP
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshTrace
import io.github.psd2live.document.MeshUnits
import io.github.psd2live.document.MeshWrapRange
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.document.SeeThroughDefaults

/**
 * Single authoritative declarative schema registry for [PipelineConfig] and [HistoryCompactionSettings] JSON fields.
 *
 * Converges `WorkspaceSettingsCodec`, `WorkspaceSettingsEdits`, and `WorkspaceSettingsResultTypes` onto one
 * field-descriptor table so adding or updating a workspace setting never drifts across separate hand-maintained maps.
 */
object WorkspaceSettingsSchema {

	sealed class ScalarField(val key: String, val omitWhenDefaultOnEncode: Boolean = false) {
		abstract fun validate(value: JsonElement)
	}

	class BooleanField(
		key: String,
		omitWhenDefaultOnEncode: Boolean = false,
		val get: ((PipelineConfig) -> Boolean)? = null,
		val decodeFallback: ((JsonObject, PipelineConfig) -> Boolean)? = null,
		val set: ((PipelineConfig, Boolean) -> PipelineConfig)? = null,
	) : ScalarField(key, omitWhenDefaultOnEncode) {
		override fun validate(value: JsonElement) {
			val prim = value as? JsonPrimitive
			val ok = prim != null && !prim.isString && prim.booleanOrNull != null
			require(ok) { "$key must be boolean" }
		}
	}

	class IntField(
		key: String,
		val range: IntRange,
		val get: ((PipelineConfig) -> Int)? = null,
		val decodeFallback: ((JsonObject, PipelineConfig) -> Int)? = null,
		val coerceOnDecode: Boolean = false,
		val set: ((PipelineConfig, Int) -> PipelineConfig)? = null,
	) : ScalarField(key) {
		val doubleRange: ClosedFloatingPointRange<Double> = range.first.toDouble()..range.last.toDouble()

		override fun validate(value: JsonElement) {
			val prim = value as? JsonPrimitive
			val numeric = prim?.takeUnless { it.isString }?.doubleOrNull
			require(numeric != null && numeric.isFinite() && numeric in doubleRange) { "$key is outside its UI range" }
			require(numeric % 1.0 == 0.0) { "$key must be an integer" }
		}
	}

	class FloatField(
		key: String,
		val range: ClosedFloatingPointRange<Double>,
		omitWhenDefaultOnEncode: Boolean = false,
		val defaultFloat: Float = 0f,
		val get: ((PipelineConfig) -> Float)? = null,
		val customDecode: ((JsonObject, PipelineConfig) -> Float)? = null,
		val coerceRange: ClosedFloatingPointRange<Float>? = null,
		val set: ((PipelineConfig, Float) -> PipelineConfig)? = null,
	) : ScalarField(key, omitWhenDefaultOnEncode) {
		override fun validate(value: JsonElement) {
			val prim = value as? JsonPrimitive
			val numeric = prim?.takeUnless { it.isString }?.doubleOrNull
			require(numeric != null && numeric.isFinite() && numeric in range) { "$key is outside its UI range" }
		}
	}

	class NullableIntField(
		key: String,
		val range: IntRange,
		val invalidMessage: String,
		val get: (PipelineConfig) -> Int?,
		val set: (PipelineConfig, Int?) -> PipelineConfig,
	) : ScalarField(key) {
		override fun validate(value: JsonElement) {
			val prim = value as? JsonPrimitive
			val ok = value == JsonNull || (prim != null && !prim.isString && prim.intOrNull?.let { it in range } == true)
			require(ok) { invalidMessage }
		}
	}

	class NullableFloatField(
		key: String,
		val range: ClosedFloatingPointRange<Double>,
		val get: (PipelineConfig) -> Float?,
		val set: (PipelineConfig, Float?) -> PipelineConfig,
	) : ScalarField(key) {
		override fun validate(value: JsonElement) {
			if (value == JsonNull) return
			val prim = value as? JsonPrimitive
			val numeric = prim?.takeUnless { it.isString }?.doubleOrNull
			require(numeric != null && numeric.isFinite() && numeric in range) { "$key is outside its UI range" }
		}
	}

	class EnumField(
		key: String,
		val choices: List<String>,
		val invalidMessage: String,
		omitWhenDefaultOnEncode: Boolean = false,
		val defaultChoice: String? = null,
		val get: (PipelineConfig) -> String,
		val decodeFallback: ((JsonObject, PipelineConfig) -> String)? = null,
		val set: (PipelineConfig, String) -> PipelineConfig,
	) : ScalarField(key, omitWhenDefaultOnEncode) {
		private val choiceSet = choices.toSet()

		override fun validate(value: JsonElement) {
			val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
			require(text != null && text in choiceSet) { invalidMessage }
		}
	}

	val MOUTH_SHAPES: List<String> = listOf("flat", "smile", "w", "custom")

	/** Ordered scalar fields bound directly to [PipelineConfig]. */
	val pipelineScalars: List<ScalarField> = listOf(
		IntField("atlasSize", 256..16384, get = { it.atlasSize }, set = { c, v -> c.copy(atlasSize = v) }),
		IntField("meshSpacing", 16..128, get = { it.meshSpacing }, set = { c, v -> c.copy(meshSpacing = v) }),
		EnumField(
			key = "meshUnits",
			choices = MeshUnits.entries.map { it.name },
			invalidMessage = "Unknown mesh units",
			get = { it.meshUnits.name },
			decodeFallback = { raw, base -> if ("meshSpacing" in raw) MeshUnits.PIXELS.name else base.meshUnits.name },
			set = { c, v -> c.copy(meshUnits = MeshUnits.valueOf(v)) },
		),
		EnumField(
			key = "meshTrace",
			choices = MeshTrace.entries.map { it.name },
			invalidMessage = "Unknown mesh trace",
			omitWhenDefaultOnEncode = true,
			defaultChoice = MeshTrace.CANVAS.name,
			get = { it.meshTrace.name },
			decodeFallback = { raw, base -> if ("meshSpacing" in raw) MeshTrace.CANVAS.name else base.meshTrace.name },
			set = { c, v -> c.copy(meshTrace = MeshTrace.valueOf(v)) },
		),
		BooleanField(
			key = "meshAlphaCoverage",
			omitWhenDefaultOnEncode = true,
			get = { it.meshAlphaCoverage },
			decodeFallback = { raw, base -> if ("meshSpacing" in raw) false else base.meshAlphaCoverage },
			set = { c, v -> c.copy(meshAlphaCoverage = v) },
		),
		FloatField(
			key = "meshWrap",
			range = 0.0..MeshWrapRange.endInclusive.toDouble(),
			omitWhenDefaultOnEncode = true,
			defaultFloat = 0f,
			get = { it.meshWrap },
			customDecode = { raw, base ->
				raw["meshWrap"]?.let(WorkspaceSettingsCodec::decodeWrap)
					?: if ("meshSpacing" in raw) 0f else base.meshWrap
			},
			set = { c, v -> c.copy(meshWrap = v) },
		),
		FloatField("meshOuterMargin", 0.0..32.0, get = { it.meshOuterMargin }, set = { c, v -> c.copy(meshOuterMargin = v) }),
		EnumField(
			key = "meshEdgeMode",
			choices = MeshEdgeMode.entries.map { it.name },
			invalidMessage = "Unknown mesh edge mode",
			get = { it.meshEdgeMode.name },
			set = { c, v -> c.copy(meshEdgeMode = MeshEdgeMode.valueOf(v)) },
		),
		FloatField(
			key = "meshEdgeWidth",
			range = 0.5..32.0,
			get = { it.meshEdgeWidth },
			customDecode = { raw, base ->
				raw["meshEdgeWidth"]?.jsonPrimitive?.floatOrNull
					?: raw["meshInnerMargin"]?.jsonPrimitive?.floatOrNull?.let {
						(raw["meshOuterMargin"]?.jsonPrimitive?.floatOrNull ?: base.meshOuterMargin) + it
					}
					?: base.meshEdgeWidth
			},
			set = { c, v -> c.copy(meshEdgeWidth = v) },
		),
		FloatField("meshMaxEdgeDistance", 1.5..128.0, get = { it.meshMaxEdgeDistance }, set = { c, v -> c.copy(meshMaxEdgeDistance = v) }),
		FloatField("meshInteriorDensity", 6.0..256.0, get = { it.meshInteriorDensity }, set = { c, v -> c.copy(meshInteriorDensity = v) }),
		EnumField(
			key = "meshFillAlgorithm",
			choices = MeshFillAlgorithm.entries.map { it.name },
			invalidMessage = "Unknown mesh fill algorithm",
			get = { it.meshFillAlgorithm.name },
			set = { c, v -> c.copy(meshFillAlgorithm = MeshFillAlgorithm.valueOf(v)) },
		),
		BooleanField("meshSuppressBoundaryDiagonals", get = { it.meshSuppressBoundaryDiagonals }, set = { c, v -> c.copy(meshSuppressBoundaryDiagonals = v) }),
		IntField(
			key = "drawOrderStep",
			range = 1..100,
			get = { it.drawOrderStep },
			decodeFallback = { raw, base -> if ("atlasSize" in raw) LEGACY_DRAW_ORDER_STEP else base.drawOrderStep },
			coerceOnDecode = true,
			set = { c, v -> c.copy(drawOrderStep = v) },
		),
		IntField("texturePadding", 0..32, get = { it.texturePadding }, set = { c, v -> c.copy(texturePadding = v) }),
		IntField("alphaThreshold", 0..255, get = { it.alphaThreshold }, set = { c, v -> c.copy(alphaThreshold = v) }),
		FloatField("headStrength", 0.0..4.0, get = { it.headTurnStrength }, set = { c, v -> c.copy(headTurnStrength = v) }),
		FloatField("bodyStrength", 0.0..4.0, get = { it.bodyStrength }, set = { c, v -> c.copy(bodyStrength = v) }),
		BooleanField("meshOnly", get = { it.meshOnly }, set = { c, v -> c.copy(meshOnly = v) }),
		BooleanField("generateDeformers", get = { it.generateDeformers }, set = { c, v -> c.copy(generateDeformers = v) }),
		BooleanField("featureDisplacementEnabled", get = { it.featureDisplacementEnabled }, set = { c, v -> c.copy(featureDisplacementEnabled = v) }),
		BooleanField("mouthOutlineEnabled", get = { it.mouthOutlineEnabled }, set = { c, v -> c.copy(mouthOutlineEnabled = v) }),
		EnumField(
			key = "mouthShape",
			choices = MOUTH_SHAPES,
			invalidMessage = "Unknown mouth shape",
			get = { it.mouthShape },
			set = { c, v -> c.copy(mouthShape = v) },
		),
		NullableIntField(
			key = "mouthColor",
			range = 0..0xFFFFFF,
			invalidMessage = "mouthColor must be RGB or null",
			get = { it.mouthColor },
			set = { c, v -> c.copy(mouthColor = v) },
		),
		FloatField("mouthThickness", 0.5..8.0, get = { it.mouthThickness }, set = { c, v -> c.copy(mouthThickness = v) }),
		BooleanField(
			key = "seeThroughBrows",
			get = { it.seeThroughBrows },
			decodeFallback = { raw, base -> if ("atlasSize" in raw) false else base.seeThroughBrows },
			set = { c, v -> c.copy(seeThroughBrows = v) },
		),
		BooleanField(
			key = "seeThroughEyes",
			get = { it.seeThroughEyes },
			decodeFallback = { raw, base -> if ("atlasSize" in raw) false else base.seeThroughEyes },
			set = { c, v -> c.copy(seeThroughEyes = v) },
		),
		FloatField(
			key = "seeThroughOpacity",
			range = 0.0..1.0,
			get = { it.seeThroughOpacity },
			coerceRange = SeeThroughDefaults.OPACITY_RANGE,
			set = { c, v -> c.copy(seeThroughOpacity = v) },
		),
		BooleanField("exportMotions", get = { it.exportMotions }, set = { c, v -> c.copy(exportMotions = v) }),
		BooleanField("motionBasic", get = { it.motionBasic }, set = { c, v -> c.copy(motionBasic = v) }),
		BooleanField("motionIdle", get = { it.motionIdle }, set = { c, v -> c.copy(motionIdle = v) }),
		BooleanField("motionBlink", get = { it.motionBlink }, set = { c, v -> c.copy(motionBlink = v) }),
		BooleanField("motionNod", get = { it.motionNod }, set = { c, v -> c.copy(motionNod = v) }),
		BooleanField("motionShake", get = { it.motionShake }, set = { c, v -> c.copy(motionShake = v) }),
		BooleanField("motionSkeleton", get = { it.motionSkeleton }, set = { c, v -> c.copy(motionSkeleton = v) }),
		BooleanField("generatePhysics", get = { it.generatePhysics }, set = { c, v -> c.copy(generatePhysics = v) }),
		BooleanField("physicsFrontHair", get = { it.physicsFrontHair }, set = { c, v -> c.copy(physicsFrontHair = v) }),
		BooleanField("physicsBackHair", get = { it.physicsBackHair }, set = { c, v -> c.copy(physicsBackHair = v) }),
		BooleanField("physicsEyeJelly", get = { it.physicsEyeJelly }, set = { c, v -> c.copy(physicsEyeJelly = v) }),
		BooleanField("hairSimulationFront", get = { it.hairSimulationFront }, set = { c, v -> c.copy(hairSimulationFront = v) }),
		BooleanField("hairSimulationBack", get = { it.hairSimulationBack }, set = { c, v -> c.copy(hairSimulationBack = v) }),
		BooleanField("exportCmo3", get = { it.exportCmo3 }, set = { c, v -> c.copy(exportCmo3 = v) }),
		BooleanField("exportMoc3", get = { it.exportMoc3 }, set = { c, v -> c.copy(exportMoc3 = v) }),
		BooleanField("exportJson", get = { it.exportJson }, set = { c, v -> c.copy(exportJson = v) }),
		BooleanField("exportCan3", get = { it.exportCan3 }, set = { c, v -> c.copy(exportCan3 = v) }),
		EnumField(
			key = "runtimeTarget",
			choices = RuntimeTarget.entries.map { it.name },
			invalidMessage = "Unknown runtime target",
			get = { it.runtimeTarget.name },
			set = { c, v -> c.copy(runtimeTarget = RuntimeTarget.valueOf(v)) },
		),
		BooleanField("exportHiddenParts", get = { it.exportHiddenParts }, set = { c, v -> c.copy(exportHiddenParts = v) }),
		BooleanField("exportHiddenDrawables", get = { it.exportHiddenDrawables }, set = { c, v -> c.copy(exportHiddenDrawables = v) }),
		BooleanField("exportGuideImageParts", get = { it.exportGuideImageParts }, set = { c, v -> c.copy(exportGuideImageParts = v) }),
		BooleanField("exportIncludePhysics", get = { it.exportIncludePhysics }, set = { c, v -> c.copy(exportIncludePhysics = v) }),
		BooleanField("exportIncludeUserData", get = { it.exportIncludeUserData }, set = { c, v -> c.copy(exportIncludeUserData = v) }),
		BooleanField("exportIncludeDisplayInfo", get = { it.exportIncludeDisplayInfo }, set = { c, v -> c.copy(exportIncludeDisplayInfo = v) }),
		NullableFloatField("exportPixelsPerUnit", 1.0..1000000.0, get = { it.exportPixelsPerUnit }, set = { c, v -> c.copy(exportPixelsPerUnit = v) }),
	)

	/** Top-level history compaction scalar fields accepted in project settings edits. */
	val historyCompactionScalars: List<ScalarField> = listOf(
		BooleanField("historyCompactionEnabled"),
		IntField("historyStepThreshold", HistoryCompactionSettings.STEP_THRESHOLD_RANGE),
		IntField("historySizeThresholdMb", HistoryCompactionSettings.SIZE_THRESHOLD_MB_RANGE),
		IntField("historyHotKeepSteps", HistoryCompactionSettings.HOT_KEEP_STEPS_RANGE),
		IntField("historyReflogRetentionDays", HistoryCompactionSettings.REFLOG_RETENTION_DAYS_RANGE),
	)

	val historyCompactionTopKeys: Set<String> = historyCompactionScalars.mapTo(LinkedHashSet()) { it.key }

	private val allScalars: List<ScalarField> = pipelineScalars + historyCompactionScalars
	val scalarByKey: Map<String, ScalarField> = allScalars.associateBy { it.key }
	private val pipelineScalarByKey: Map<String, ScalarField> = pipelineScalars.associateBy { it.key }

	/** Complex object/array setting keys validated through dedicated nested codecs. */
	val complexSettingKeys: Set<String> = setOf(
		"meshFillParameters",
		"rigTuning",
		"mouthCurve",
		WorkspaceSettingsCodec.RIG,
		WorkspaceSettingsCodec.ATLAS,
		WorkspaceSettingsCodec.HISTORY_COMPACTION,
	)

	/** Complete set of writable project setting keys accepted by `workspace_settings`. */
	val editableProjectSettingKeys: Set<String> = scalarByKey.keys + complexSettingKeys

	fun putEncodedScalar(builder: JsonObjectBuilder, config: PipelineConfig, key: String) {
		when (val field = requireNotNull(pipelineScalarByKey[key]) { "Unregistered PipelineConfig scalar: $key" }) {
			is BooleanField -> {
				val v = requireNotNull(field.get)(config)
				if (!field.omitWhenDefaultOnEncode || v) builder.put(key, v)
			}
			is IntField -> builder.put(key, requireNotNull(field.get)(config))
			is FloatField -> {
				val v = requireNotNull(field.get)(config)
				if (!field.omitWhenDefaultOnEncode || v != field.defaultFloat) builder.put(key, v)
			}
			is NullableIntField -> builder.put(key, field.get(config)?.let(::JsonPrimitive) ?: JsonNull)
			is NullableFloatField -> builder.put(key, field.get(config)?.let(::JsonPrimitive) ?: JsonNull)
			is EnumField -> {
				val v = field.get(config)
				if (!field.omitWhenDefaultOnEncode || v != field.defaultChoice) builder.put(key, v)
			}
		}
	}

	fun decodeScalars(raw: JsonObject, base: PipelineConfig): PipelineConfig {
		var result = base
		for (field in pipelineScalars) {
			result = when (field) {
				is BooleanField -> {
					val v = (raw[field.key] as? JsonPrimitive)?.booleanOrNull
						?: field.decodeFallback?.invoke(raw, base)
						?: requireNotNull(field.get)(base)
					requireNotNull(field.set)(result, v)
				}
				is IntField -> {
					val parsed = (raw[field.key] as? JsonPrimitive)?.intOrNull?.let {
						if (field.coerceOnDecode) it.coerceIn(field.range) else it
					}
					val v = parsed ?: field.decodeFallback?.invoke(raw, base) ?: requireNotNull(field.get)(base)
					requireNotNull(field.set)(result, v)
				}
				is FloatField -> {
					val v = if (field.customDecode != null) {
						field.customDecode.invoke(raw, base)
					} else {
						val parsed = (raw[field.key] as? JsonPrimitive)?.floatOrNull?.let { num ->
							if (field.coerceRange != null) {
								num.takeIf { it.isFinite() }?.coerceIn(field.coerceRange)
							} else num
						}
						parsed ?: requireNotNull(field.get)(base)
					}
					requireNotNull(field.set)(result, v)
				}
				is NullableIntField -> {
					val v = if (field.key in raw) {
						(raw[field.key] as? JsonPrimitive)?.intOrNull?.takeIf { it in field.range }
					} else {
						field.get(base)
					}
					field.set(result, v)
				}
				is NullableFloatField -> {
					val v = if (field.key in raw) {
						(raw[field.key] as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() && it > 0f }
					} else {
						field.get(base)
					}
					field.set(result, v)
				}
				is EnumField -> {
					val candidate = (raw[field.key] as? JsonPrimitive)?.contentOrNull
						?.takeIf { it in field.choices }
					val v = candidate ?: field.decodeFallback?.invoke(raw, base) ?: field.get(base)
					field.set(result, v)
				}
			}
		}
		return result
	}

	fun validateChanges(changes: JsonObject) {
		require(changes.keys.all { it in editableProjectSettingKeys }) { "Unknown project setting" }
		changes.forEach { (key, value) ->
			val scalar = scalarByKey[key]
			if (scalar != null) {
				scalar.validate(value)
			} else when (key) {
				"mouthCurve" -> require(WorkspaceSettingsCodec.decodeMouthCurve(value) != null) { "Invalid mouth curve" }
				WorkspaceSettingsCodec.ATLAS -> WorkspaceSettingsCodec.validateAtlasChanges(value)
			}
		}
	}
}
