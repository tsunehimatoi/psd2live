/** Per-motion preset tuning knobs, enable/delete flags, and JSON serialization. */
package io.github.psd2live.document.settings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.roundToInt
import io.github.psd2live.document.PipelineConfig

data class MotionPresetKnob(
	val id: String,
	val min: Float,
	val max: Float,
	val default: Float,
	val step: Float = 0.05f,
	val label: String = id,
	val toggle: Boolean = false,
	val integer: Boolean = false,
)

/**
 * How the user tuned one generated motion, by knob id, whether they removed it from the model and, for a
 * skeleton preset, whether it is switched off (the basic motions keep their own switches in the settings).
 */
data class MotionPresetSettings(
	val values: Map<String, Float> = emptyMap(),
	val deleted: Boolean = false,
	val disabled: Boolean = false,
	/** Whether the presets move the `motion/natural` way; from the rig recipe, never saved with the settings. */
	val natural: Boolean = false,
) {
	init {
		require(values.values.all(Float::isFinite)) { "Motion preset settings must be finite" }
	}

	fun value(knob: MotionPresetKnob): Float {
		val raw = values[knob.id]?.coerceIn(knob.min, knob.max) ?: knob.default
		return if (knob.integer || knob.toggle) raw.roundToInt().toFloat() else raw
	}

	val isDefault: Boolean get() = values.isEmpty() && !deleted && !disabled

	/** The saved settings' text, as before [natural] existed: revision identities are made from it. */
	override fun toString(): String = "MotionPresetSettings(values=$values, deleted=$deleted, disabled=$disabled)"

	companion object {
		/** [name]'s settings in [config], moving the way its recipe asks. */
		fun of(config: PipelineConfig, name: String): MotionPresetSettings =
			(config.rigEdits.motionPresets[name] ?: MotionPresetSettings()).copy(natural = natural(config))

		/** Whether [config]'s recipe moves the `motion/natural` way. */
		fun natural(config: PipelineConfig): Boolean =
			config.recipe.base("motion") === RigModules.MOTION_NATURAL

		fun toJson(settings: Map<String, MotionPresetSettings>): JsonObject = buildJsonObject {
			for ((name, value) in settings) {
				if (value.isDefault) continue
				put(name, buildJsonObject {
					for ((id, v) in value.values) put(id, v)
					if (value.deleted) put("deleted", true)
					if (value.disabled) put("disabled", true)
				})
			}
		}

		fun fromJson(o: JsonObject?): Map<String, MotionPresetSettings> = o.orEmpty().mapNotNull { (name, element) ->
			val fields = element.jsonObject
			val settings = MotionPresetSettings(
				values = fields.filterKeys { it != "deleted" && it != "disabled" }
					.mapNotNull { (id, v) -> v.jsonPrimitive.floatOrNull?.takeIf(Float::isFinite)?.let { id to it } }
					.toMap(),
				deleted = fields["deleted"]?.jsonPrimitive?.booleanOrNull ?: false,
				disabled = fields["disabled"]?.jsonPrimitive?.booleanOrNull ?: false,
			)
			if (settings.isDefault) null else name to settings
		}.toMap()
	}
}
