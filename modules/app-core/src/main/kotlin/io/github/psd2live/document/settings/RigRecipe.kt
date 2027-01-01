/** Rig recipe model, area/base/module registry, and parameter budget helpers. */
package io.github.psd2live.document.settings

import io.github.psd2live.document.EyePartOverride
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PhysicsGroupIds
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
const val TURN_STYLE_PRESET_COUNT = 5

/** What features and handle names [RigRecipe.moves] records. */
object FeatureHandles {
	private val EYE = listOf("inner", "outer", "upper", "lower")
	private val BROW = listOf("inner", "outer", "arch")
	private val MOUTH = listOf("left", "right", "upper", "lower")
	val features: Map<String, List<String>> = mapOf("eye.L" to EYE, "eye.R" to EYE, "brow.L" to BROW, "brow.R" to BROW, "mouth" to MOUTH)
	fun known(feature: String, handle: String): Boolean = features[feature]?.contains(handle) == true
}

/**
 * One adjustable value of a [RigBase] or [RigModule]: its [id] within its owner, the [unit] the panel shows it in,
 * its [range] and [default], and whether the panel folds it under Advanced. A module's knobs are few and broad - each
 * drives a group of the values its algorithm reads - so the common ones stay on top and the rest fold away. A percent
 * is of the measure the module names (an eye's height, the mouth's width...), so the same value fits any art.
 */
class RecipeKnob(
	val id: String,
	val unit: RigTuning.Unit,
	val range: ClosedFloatingPointRange<Float>,
	val default: Float,
	val advanced: Boolean = false,
) {
	init { require(default in range) { "$id: default $default outside $range" } }
}

/**
 * A parameter a module adds to the rig: its [id] (a Cubism standard name where there is one), the message key of its
 * name, its range and default, and the parameter group ([group], a `ParamGroup…` id) it is listed in.
 */
class ModuleParameter(val id: String, val nameKey: String, val min: Float, val max: Float, val default: Float, val group: String)

/**
 * How much a module matters to the look: [CORE] modules are what a part needs to look finished, [MAJOR] ones add a
 * visible quality, [MINOR] ones a finish. The presets and the parameter budget turn the least important off first.
 */
enum class ModuleTier { CORE, MAJOR, MINOR }

/**
 * One of the mutually exclusive ways an area builds its base - the eyelids closing as the legacy U or by a fitted
 * template. Its [id] is `<area>/<name>` and never changes once a project may have stored it; [version] is the
 * algorithm's revision, and a change that alters an existing project's rig is a new version.
 */
class RigBase(val id: String, val version: Int = 1, val knobs: List<RecipeKnob> = emptyList()) {
	val area: String get() = id.substringBefore('/')
	private val knobById = knobs.associateBy { it.id }

	fun knob(id: String): RecipeKnob? = knobById[id]

	init {
		require(id.matches(Regex("[a-z]+/[a-z][a-z-]*"))) { "Bad base id: $id" }
		require(knobById.size == knobs.size) { "$id: duplicate knob" }
	}
}

/**
 * One capability of an area that adds to the rest - the eye smile, gaze moving the lids, the lids' aftershock - each
 * switched on or off on its own. Its [id] is `<area>.<name>`.
 *
 * [requires] lists modules it builds on: switching one of those off switches this one off with it. [base] is the base
 * of its area it works on (the eye modules on the fitted lids): under another base it is not built. [setting] names
 * the project setting that already switches a capability older than the registry (eye jelly, eyes through the bangs):
 * such a module's state is that setting's, in legacy projects too. [applies] says whether the art has what the module
 * works on, [defines] the parameters it adds, and [estimate] what it costs when it is off and nothing built shows it
 * ([ModuleCost.measure] reads the built rig when it is on).
 */
class RigModule(
	val id: String,
	val tier: ModuleTier,
	val version: Int = 1,
	val knobs: List<RecipeKnob> = emptyList(),
	val requires: List<String> = emptyList(),
	val base: String? = null,
	val setting: String? = null,
	val physicsGroups: List<String> = emptyList(),
	val applies: (RecipeSubject) -> Boolean = { true },
	val defines: List<ModuleParameter> = emptyList(),
	val estimate: (RecipeSubject) -> ModuleCost = { ModuleCost(defines.map { it.id }, physicsGroups = physicsGroups.size) },
) {
	/** The ids of the parameters it adds for the art [subject]. */
	val parameters: (RecipeSubject) -> List<String> = { defines.map { it.id } }

	val area: String get() = id.substringBefore('.')
	private val knobById = knobs.associateBy { it.id }

	fun knob(id: String): RecipeKnob? = knobById[id]

	init {
		require(id.matches(Regex("[a-z]+\\.[a-z][a-z-]*"))) { "Bad module id: $id" }
		require(knobById.size == knobs.size) { "$id: duplicate knob" }
	}
}

/**
 * One card of the rig: the [bases] it can build with (the first is the legacy one, what a project from before the
 * registry generates) and the [modules] it can add.
 */
class RigArea(val id: String, val bases: List<RigBase>, val modules: List<RigModule>) {
	val legacy: RigBase get() = bases.first()

	/** The base a project that chose none generates with: the newest one, the last registered. */
	val default: RigBase get() = bases.last()

	init {
		require(bases.isNotEmpty() && bases.all { it.area == id }) { "$id: bases must belong to the area" }
		require(modules.all { it.area == id }) { "$id: modules must belong to the area" }
	}
}

/** A base an area builds with, the [version] it was chosen at and the [values] of its knobs that differ from the defaults. */
data class BaseChoice(val base: String, val version: Int = 1, val values: Map<String, Float> = emptyMap())

/**
 * A module the project changed: [on] false switches it off (null keeps the default, on where it applies), [values] are
 * its knobs that differ from their defaults and [version] the module's when they were set.
 */
data class ModuleChoice(val on: Boolean? = null, val version: Int = 1, val values: Map<String, Float> = emptyMap())

/**
 * How a project builds its rig: each area's base and the modules it switched off or adjusted.
 *
 * A [modern] recipe is a project's from the registry on: an area without a choice builds with its [RigArea.default]
 * base and every module that applies is on. A legacy recipe ([Legacy]) is that of a project saved before: every area
 * builds with its legacy base and no module is on - except those standing for an older [RigModule.setting], which
 * the setting switches - so the project generates exactly what it did. A legacy project becomes modern only when
 * the user upgrades it.
 */
/** A feature handle moved on the canvas by ([dx], [dy]) pixels ([FeatureHandles]). */
data class FeatureMove(val dx: Float, val dy: Float) {
	init { require(dx.isFinite() && dy.isFinite()) { "A feature move must be finite" } }
}

data class RigRecipe(
	val modern: Boolean,
	val bases: Map<String, BaseChoice> = emptyMap(),
	val modules: Map<String, ModuleChoice> = emptyMap(),
	/** The feature handles the user moved on the canvas, by feature (`eye.L`, `mouth`...) and handle. */
	val moves: Map<String, Map<String, FeatureMove>> = emptyMap(),
	/** Structural corrections by source layer and material component. */
	val eyeParts: Map<String, Map<String, EyePartOverride>> = emptyMap(),
) {
	/** The handles of [feature] the user moved. */
	fun moves(feature: String): Map<String, FeatureMove> = if (modern) moves[feature].orEmpty() else emptyMap()

	/** The base [area] builds with. */
	fun base(area: String): RigBase {
		val known = RigModules.area(area) ?: error("Unknown rig area: $area")
		if (!modern) return known.legacy
		val chosen = bases[area]?.base ?: return known.default
		return known.bases.firstOrNull { it.id == chosen } ?: known.default
	}

	/** [knob]'s value in [area]'s base: the chosen value clamped to its range, or the default. */
	fun baseValue(area: String, knob: String): Float {
		val base = base(area)
		val descriptor = requireNotNull(base.knob(knob)) { "${base.id} has no value $knob" }
		val chosen = bases[area]?.takeIf { it.base == base.id }?.values?.get(knob)
		return chosen?.takeIf { it.isFinite() }?.coerceIn(descriptor.range) ?: descriptor.default
	}

	/**
	 * Whether the project switched [module] on, its prerequisites included; [setting] reads a [RigModule.setting]. A
	 * module that does not apply to the art is not built whatever this says.
	 */
	fun switchedOn(module: RigModule, setting: (String) -> Boolean): Boolean {
		val own = when {
			module.setting != null -> setting(module.setting)
			!modern -> false
			else -> modules[module.id]?.on ?: true
		}
		return own && module.requires.all { id -> RigModules.module(id)?.let { switchedOn(it, setting) } == true }
	}

	/** [knob]'s value in [module]: the chosen value clamped to its range, or the default. */
	fun value(module: String, knob: String): Float {
		val known = RigModules.module(module) ?: error("Unknown rig module: $module")
		val descriptor = requireNotNull(known.knob(knob)) { "$module has no value $knob" }
		val chosen = modules[module]?.values?.get(knob)
		return chosen?.takeIf { it.isFinite() }?.coerceIn(descriptor.range) ?: descriptor.default
	}

	/**
	 * This recipe without choices that change nothing or that the registry no longer knows: an area on its default
	 * base with its values at their defaults, a module on with its values at their defaults. A legacy recipe has none.
	 */
	fun normalized(): RigRecipe {
		if (!modern) return Legacy
		val baseChoices = bases.mapNotNull { (areaId, choice) ->
			val area = RigModules.area(areaId) ?: return@mapNotNull null
			val base = area.bases.firstOrNull { it.id == choice.base } ?: return@mapNotNull null
			val values = choice.values.filter { (id, value) -> base.knob(id)?.let { value.isFinite() && value != it.default } == true }
			if (base === area.default && values.isEmpty()) null else areaId to BaseChoice(base.id, base.version, values.toSortedMap())
		}.toMap().toSortedMap()
		val moduleChoices = modules.mapNotNull { (id, choice) ->
			val module = RigModules.module(id)?.takeIf { it.setting == null } ?: return@mapNotNull null
			val values = choice.values.filter { (knob, value) -> module.knob(knob)?.let { value.isFinite() && value != it.default } == true }
			val on = choice.on?.takeIf { !it }
			if (on == null && values.isEmpty()) null else id to ModuleChoice(on, module.version, values.toSortedMap())
		}.toMap().toSortedMap()
		val moved = moves.mapNotNull { (feature, handles) ->
			val kept = handles.filter { (handle, move) -> FeatureHandles.known(feature, handle) && (move.dx != 0f || move.dy != 0f) }
			if (kept.isEmpty()) null else feature to kept.toSortedMap()
		}.toMap().toSortedMap()
		return RigRecipe(true, baseChoices, moduleChoices, moved,
			eyeParts.filterValues { it.isNotEmpty() }.toSortedMap().mapValues { it.value.toSortedMap() })
	}

	companion object {
		/** The recipe of a project saved before the registry: legacy bases, no module but the settings' own. */
		val Legacy = RigRecipe(false)

		/** A new project's recipe: every area on its default base, every module that applies on. */
		val Modern = RigRecipe(true)
	}
}

/**
 * What the art gives the rig's modules to work on: each visible layer's part, side and role. A module [RigModule.applies]
 * to art that has what it moves, and adds parameters for the sides the art has.
 */
class RecipeSubject(private val pieces: List<Piece>) {
	data class Piece(val tag: SemanticTag, val side: Side, val role: PartRole?)

	/** Whether a visible layer is [tag] (with [role] when given; [anyRole] false asks for the part itself, without a role). */
	fun has(tag: SemanticTag, role: PartRole? = null, anyRole: Boolean = true): Boolean =
		pieces.any { it.tag == tag && (if (role != null) it.role == role else anyRole || it.role == null) }

	/** The sides [tag]'s layers are on; a layer without a side counts as both. */
	fun sides(tag: SemanticTag): Set<Side> = pieces.filter { it.tag == tag }.flatMapTo(LinkedHashSet()) {
		if (it.side == Side.NONE) listOf(Side.LEFT, Side.RIGHT) else listOf(it.side)
	}

	companion object {
		val Empty = RecipeSubject(emptyList())

	}
}

data class ModuleCost(
	val parameters: List<String>,
	val keyforms: Int = 0,
	val blendShapes: Int = 0,
	val physicsGroups: Int = 0,
	val estimated: Boolean = true,
) {
	companion object
}

/**
 * Every area of the generated rig with its bases and modules: the one registry the generator, the model-preset panel,
 * the settings and MCP `module_catalog` read. The design of each module - what it reads, what it makes, which merits
 * of a hand-made rig it brings - is in docs/zh/spec/RIG_PRESETS.md and the module catalogue it links.
 *
 * Areas come in the order the panel shows their cards. Each has its legacy base first, what a project saved before the
 * registry generates; a newer base is registered after it and becomes the default of new projects.
 */
object RigModules {
	private fun legacy(area: String) = RigBase("$area/legacy")

	private val eyeTags = setOf(SemanticTag.IRIDES, SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE)

	/** The eye jelly pendulum: the irides wobble after a blink. A switch older than the registry ([PipelineConfig.physicsEyeJelly]). */
	val EYE_JELLY = RigModule("eye.jelly", ModuleTier.MAJOR, setting = "physicsEyeJelly", physicsGroups = listOf(PhysicsGroupIds.EYE_JELLY_ID),
		applies = { it.has(SemanticTag.IRIDES) },
		estimate = { ModuleCost(emptyList(), physicsGroups = 1) })

	/** Every part of the eyes drawn over the bangs, half seen through ([io.github.psd2live.core.SeeThroughLayers]). */
	val EYE_SEE_THROUGH = RigModule("eye.see-through", ModuleTier.CORE, setting = "seeThroughEyes",
		applies = { subject -> subject.has(SemanticTag.FRONT_HAIR) && eyeTags.any { subject.has(it) } })

	/** The eyebrows drawn over the bangs, half seen through. */
	val BROW_SEE_THROUGH = RigModule("brow.see-through", ModuleTier.CORE, setting = "seeThroughBrows",
		applies = { it.has(SemanticTag.FRONT_HAIR) && it.has(SemanticTag.EYEBROW) })

	/** The generated lip lines that close the mouth over an open-mouth drawing ([io.github.psd2live.core.MouthLipLayers]). */
	val MOUTH_OUTLINE = RigModule("mouth.outline", ModuleTier.CORE, setting = "mouthOutlineEnabled",
		applies = { it.has(SemanticTag.MOUTH) || it.has(SemanticTag.MOUTH_OPEN) })

	private val P = RigTuning.Unit.PERCENT

	/**
	 * The eyes fitted from their drawn outline ([io.github.psd2live.algorithms.binding.EyeRig]): the lids close over a pseudo-3D
	 * eyeball, keeping their arc, the white, lashes and lid skin each following them their own way.
	 */
	val EYE_FITTED = RigBase("eye/fitted", knobs = listOf(
		RecipeKnob("lowerShare", P, 0f..50f, 5f),
		RecipeKnob("roundness", P, 40f..160f, 100f),
		RecipeKnob("lashSquash", P, 20f..100f, 60f, advanced = true),
	))

	private const val FITTED_EYE = "eye/fitted"
	private fun fittedEye(subject: RecipeSubject) = subject.has(SemanticTag.EYEWHITE) && subject.has(SemanticTag.EYELASH)
	private fun pair(name: String, min: Float, max: Float, default: Float, group: String = "ParamGroupEyes") = listOf(
		ModuleParameter("ParamEyeL$name", "model.parameter.eyeL$name", min, max, default, group),
		ModuleParameter("ParamEyeR$name", "model.parameter.eyeR$name", min, max, default, group),
	)

	/** The smile of the eyes: closing, the lids meet in an upward arch and the lower lid pushes up; open, the eye is as drawn. */
	val EYE_SMILE = RigModule("eye.smile", ModuleTier.CORE, base = FITTED_EYE, applies = ::fittedEye,
		knobs = listOf(RecipeKnob("arch", P, 0f..200f, 100f), RecipeKnob("push", P, 0f..100f, 50f)),
		defines = pair("Smile", 0f, 1f, 0f))

	/** The lids widening gently past the drawn opening (openness up to 2), independently of pupil expression. */
	val EYE_WIDE = RigModule("eye.wide", ModuleTier.MAJOR, base = FITTED_EYE, applies = ::fittedEye,
		knobs = listOf(RecipeKnob("lift", P, 0f..80f, 10f)))

	/** The lids following the gaze: looking up lifts the upper lid, looking down drops it, and its peak leans with the eye. */
	val EYE_GAZE_LID = RigModule("eye.gaze-lid", ModuleTier.MAJOR, base = FITTED_EYE, applies = ::fittedEye,
		knobs = listOf(RecipeKnob("follow", P, 0f..200f, 100f)),
		defines = listOf("LX", "LY", "RX", "RY").map {
			ModuleParameter("ParamEyeBall$it", "model.parameter.eyeBall$it", -1f, 1f, 0f, "ParamGroupEyes") })

	/** The emotions of the eye: angry (the inner lid presses down) and sad (the inner lid lifts, the outer droops), and the squint. */
	val EYE_EMOTION = RigModule("eye.emotion", ModuleTier.MAJOR, base = FITTED_EYE, applies = ::fittedEye,
		knobs = listOf(RecipeKnob("strength", P, 0f..200f, 100f)),
		defines = pair("Form", -1f, 1f, 0f) + pair("Squint", 0f, 1f, 0f))

	/** Lid lines and lid shadows sinking into the closing lid before it shuts. */
	val EYE_LID_FADE = RigModule("eye.lid-fade", ModuleTier.MAJOR, base = FITTED_EYE,
		applies = { it.has(SemanticTag.EYELASH, PartRole.LID) || it.has(SemanticTag.EYELASH, PartRole.SHADOW) })

	/** The aftershock of a blink: the lid overshoots and settles, the lashes flick, driven by a pendulum on the openness. */
	val EYE_AFTERSHOCK = RigModule("eye.aftershock", ModuleTier.MINOR, base = FITTED_EYE, applies = ::fittedEye,
		knobs = listOf(RecipeKnob("softness", P, 0f..200f, 100f)),
		defines = pair("Bounce", -1f, 1f, 0f, "ParamGroupPhysics"),
		physicsGroups = listOf(PhysicsGroupIds.EYE_L_BOUNCE_ID, PhysicsGroupIds.EYE_R_BOUNCE_ID))

	/** The highlights drifting against the turn of the head, as a light that stays put, and going out before the lid covers them. */
	val EYE_HIGHLIGHT = RigModule("eye.highlight", ModuleTier.MAJOR, base = FITTED_EYE,
		applies = { it.has(SemanticTag.IRIDES, PartRole.HIGHLIGHT) },
		knobs = listOf(RecipeKnob("parallax", P, 0f..200f, 100f)))

	/** The iris squashing toward its bottom as the lid closes over it. */
	val EYE_SQUASH = RigModule("eye.squash", ModuleTier.MINOR, base = FITTED_EYE, applies = { it.has(SemanticTag.IRIDES) && fittedEye(it) })

	/**
	 * The brows read from their stroke in the head's frame ([io.github.psd2live.core.fit.BrowRig]): raised and lowered as a
	 * whole, the base the brow modules build on.
	 */
	val BROW_FITTED = RigBase("brow/fitted", knobs = listOf(RecipeKnob("lift", P, 20f..100f, 45f)))
	private const val FITTED_BROW = "brow/fitted"
	private fun brow(name: String, min: Float, max: Float) = listOf(
		ModuleParameter("ParamBrowL$name", "model.parameter.browL$name", min, max, 0f, "ParamGroupBrows"),
		ModuleParameter("ParamBrowR$name", "model.parameter.browR$name", min, max, 0f, "ParamGroupBrows"),
	)

	/** The brow's own shapes: sideways, its angle swept along an arc (inner end down angry … up worried), and its form (arched … flat). */
	val BROW_SHAPE = RigModule("brow.shape", ModuleTier.CORE, base = FITTED_BROW, applies = { it.has(SemanticTag.EYEBROW) },
		knobs = listOf(RecipeKnob("strength", P, 0f..200f, 100f)),
		defines = brow("X", -1f, 1f) + brow("Angle", -1f, 1f) + brow("Form", -1f, 1f))

	/** The brow and the upper lid as one skin: a raised brow lifts the lid, a lowered or knitted brow presses it into a glare. */
	val BROW_LID = RigModule("brow.lid-coupling", ModuleTier.MAJOR, base = FITTED_BROW,
		applies = { it.has(SemanticTag.EYEBROW) && fittedEye(it) }, knobs = listOf(RecipeKnob("strength", P, 0f..200f, 100f)))

	/** The brow settling a little with the blink and lifting with a widened eye. */
	val BROW_BLINK = RigModule("brow.blink", ModuleTier.MAJOR, base = FITTED_BROW, applies = { it.has(SemanticTag.EYEBROW) },
		knobs = listOf(RecipeKnob("dip", P, 0f..200f, 100f)))

	/**
	 * The mouth fitted from its drawn open outline ([io.github.psd2live.algorithms.binding.MouthRig]): it opens in stages, the
	 * lower lip first into a crescent, then an oval, then the drawing, and its form runs from a pout (closed a frown, open
	 * a round "o") to a smile (corners up, open a wide D), with keys between the ends.
	 */
	val MOUTH_FITTED = RigBase("mouth/fitted", knobs = listOf(
		RecipeKnob("early", P, 20f..60f, 35f),
		RecipeKnob("form", P, 50f..150f, 100f),
		RecipeKnob("inside", P, 0f..100f, 50f),
		RecipeKnob("reach", P, 100f..200f, 100f),
		RecipeKnob("teeth", P, 0f..40f, 0f),
		RecipeKnob("narrow", P, 0f..40f, 0f),
	))
	private const val FITTED_MOUTH = "mouth/fitted"
	private fun mouthOpen(subject: RecipeSubject) = subject.has(SemanticTag.MOUTH) || subject.has(SemanticTag.MOUTH_OPEN)
	private fun mouth(id: String, name: String, min: Float, max: Float, group: String = "ParamGroupMouth") = ModuleParameter(id, "model.parameter.$name", min, max, 0f, group)

	/** The five vowels lip sync drives, each a mouth shape of its own adding to the opening and the form. */
	val MOUTH_VOWEL = RigModule("mouth.vowel", ModuleTier.MAJOR, base = FITTED_MOUTH, applies = ::mouthOpen,
		defines = listOf('A', 'I', 'U', 'E', 'O').map { mouth("Param$it", "vowel$it", 0f, 1f) })

	/** The face capture's mouth movements: sideways, pucker and widen, shrug, lips pressed or parted, the funnel, and the cheeks puffing. */
	val MOUTH_CAPTURE = RigModule("mouth.capture", ModuleTier.MAJOR, base = FITTED_MOUTH, applies = ::mouthOpen,
		defines = listOf(mouth("ParamMouthX", "mouthX", -1f, 1f), mouth("ParamMouthPuckerWiden", "mouthPuckerWiden", -1f, 1f),
			mouth("ParamMouthShrug", "mouthShrug", 0f, 1f), mouth("ParamMouthPressLipOpen", "mouthPressLipOpen", -1f, 1f),
			mouth("ParamMouthFunnel", "mouthFunnel", 0f, 1f),
			mouth("ParamMouthCornerL", "mouthCornerL", -1f, 1f), mouth("ParamMouthCornerR", "mouthCornerR", -1f, 1f),
			mouth("ParamMouthPuckerWidenL", "mouthPuckerWidenL", -1f, 1f), mouth("ParamMouthPuckerWidenR", "mouthPuckerWidenR", -1f, 1f),
			mouth("ParamCheekPuff", "cheekPuff", 0f, 1f), mouth("ParamJawOpen", "jawOpen", 0f, 1f)))

	/** The tongue put out, on art with a tongue layer: the mouth opens and the tongue slides down past the lower lip's place. */
	val MOUTH_TONGUE = RigModule("mouth.tongue", ModuleTier.MINOR, requires = listOf("mouth.capture"), base = FITTED_MOUTH,
		applies = { it.has(SemanticTag.TONGUE) }, defines = listOf(mouth("ParamTongueOut", "tongueOut", 0f, 1f)))

	/** The jaw: the chin and the lower face drop with the opening, the cheeks narrowing a little and the nose nudged. */
	val MOUTH_JAW = RigModule("mouth.jaw", ModuleTier.CORE, base = FITTED_MOUTH, applies = { mouthOpen(it) && it.has(SemanticTag.FACE) },
		knobs = listOf(RecipeKnob("share", P, 5f..30f, 15f)))

	/** The smiling mouth's cheeks pushing the lower lids up. */
	val MOUTH_CHEEK_LID = RigModule("mouth.cheek-lid", ModuleTier.MINOR, base = FITTED_MOUTH, applies = { mouthOpen(it) && fittedEye(it) },
		knobs = listOf(RecipeKnob("strength", P, 0f..200f, 100f)))

	/** The mouth's inside - teeth, tongue, the dark of the mouth - lagging behind the lips as the head turns. */
	val MOUTH_DEPTH = RigModule("mouth.interior-depth", ModuleTier.MAJOR, base = FITTED_MOUTH,
		applies = { it.has(SemanticTag.TOOTH_T) || it.has(SemanticTag.TOOTH_B) || it.has(SemanticTag.TONGUE) || it.has(SemanticTag.MOUTH_OPEN) },
		knobs = listOf(RecipeKnob("depth", P, 0f..200f, 100f)))

	/** The soft tissue settling after the mouth moves: a pendulum on the opening sways the jaw. */
	val MOUTH_SPRING = RigModule("mouth.spring", ModuleTier.MINOR, requires = listOf("mouth.jaw"), base = FITTED_MOUTH,
		applies = { mouthOpen(it) && it.has(SemanticTag.FACE) },
		defines = listOf(mouth("ParamMouthSpring", "mouthSpring", -1f, 1f, "ParamGroupPhysics")),
		physicsGroups = listOf(PhysicsGroupIds.MOUTH_SPRING_ID))

	/**
	 * The head turning in depth: the face, its parts and the hair drawn by the turn's style
	 * ([io.github.psd2live.core.fit.FaceTurn], [io.github.psd2live.core.fit.TurnStyle]); what the style does not draw moves
	 * round its own shell of the head ([io.github.psd2live.core.fit.HeadTurn]). Its knobs are the style's controls: how
	 * far it turns and looks, its artistic sliders (one spread of a style either way at 100) and the hair's ([turnStyle]).
	 */
	private val STYLE_KNOBS get() = listOf("perspective", "gazeHold", "cheekSwing", "cornerRoll", "nodDepth", "accessory")
	private val HAIR_KNOBS get() = listOf("hairFollow", "hairLead", "backParallax")

	val FACE_DEPTH_TURN = RigModule("face.depth-turn", ModuleTier.CORE, applies = { it.has(SemanticTag.FACE) },
		knobs = listOf(RecipeKnob("style", P, 0f..TURN_STYLE_PRESET_COUNT.toFloat(), 0f, advanced = true),
			RecipeKnob("turn", P, 0f..100f, 45f), RecipeKnob("look", P, 0f..200f, 100f), RecipeKnob("depth", P, 0f..200f, 100f)) +
			STYLE_KNOBS.map { RecipeKnob(it, P, -200f..200f, 0f) } + HAIR_KNOBS.map { RecipeKnob(it, P, -100f..100f, 0f) })

	/** The skin's overlays - blush, shading, the bangs' shadow on the face - clipped to the face, so a turn never carries them off it. */
	val FACE_SKIN_CLIP = RigModule("face.skin-clip", ModuleTier.MAJOR,
		applies = { it.has(SemanticTag.FACE) && (it.has(SemanticTag.FACE_DETAIL) || it.has(SemanticTag.FRONT_HAIR, PartRole.SHADOW)) })

	/**
	 * Hair in chains ([io.github.psd2live.core.fit.HairChain]): every hair layer bends in segments on pendulums of its
	 * own kind - bangs short and light, side locks longer, back hair long and slow, an ahoge springy, a ponytail a whip -
	 * a wide layer in three locks that fall out of step, and it bounces as the head nods. It replaces the one sway of the
	 * front and the back hair.
	 */
	val HAIR_CHAINS = RigBase("hair/chains", knobs = listOf(RecipeKnob("swing", P, 30f..200f, 100f), RecipeKnob("softness", P, 0f..100f, 50f)))

	/** A skirt swaying from the waist in three panels out of step, its hem flaring out and drawing in. */
	val OUTFIT_SKIRT = RigModule("outfit.skirt", ModuleTier.CORE, applies = { it.has(SemanticTag.BOTTOMWEAR, PartRole.SKIRT) ||
		it.has(SemanticTag.TOPWEAR, PartRole.SKIRT) }, knobs = listOf(RecipeKnob("swing", P, 30f..200f, 100f)))

	/** Ribbons trailing and pendants swinging from where they hang, each on its own pendulum. */
	val OUTFIT_RIBBONS = RigModule("outfit.ribbons", ModuleTier.MAJOR, applies = { subject ->
		PartRole.RIBBON.tags.any { subject.has(it, PartRole.RIBBON) } ||
			PartRole.PENDANT.tags.any { subject.has(it, PartRole.PENDANT) }
	}, knobs = listOf(RecipeKnob("swing", P, 30f..200f, 100f)))

	/**
	 * The chest rising and settling with the breath and the body's moves ([io.github.psd2live.core.fit.BustRig]), on
	 * pendulums of its own.
	 */
	val BODY_BUST = RigModule("body.bust", ModuleTier.MAJOR, applies = { it.has(SemanticTag.TOPWEAR) && it.has(SemanticTag.FACE) },
		knobs = listOf(RecipeKnob("bounce", P, 0f..200f, 100f)),
		defines = listOf(ModuleParameter("ParamBustY", "model.parameter.bustY", -1f, 1f, 0f, "ParamGroupPhysics"),
			ModuleParameter("ParamBustX", "model.parameter.bustX", -1f, 1f, 0f, "ParamGroupPhysics")),
		physicsGroups = listOf("PhysicsBustY", "PhysicsBustX"))

	/** The face flushing: blush layers deepen and the skin warms on Cheek; without a blush layer the skin's color alone changes. */
	val EXPRESSION_CHEEK = RigModule("expression.cheek", ModuleTier.MAJOR, applies = { it.has(SemanticTag.FACE) },
		knobs = listOf(RecipeKnob("strength", P, 0f..200f, 100f)),
		defines = listOf(ModuleParameter("ParamCheek", "model.parameter.cheek", 0f, 1f, 0f, "ParamGroupFace")))

	/** A gloomy face: the skin darkens and cools, the highlights go out. */
	val EXPRESSION_GLOOM = RigModule("expression.gloom", ModuleTier.MINOR, applies = { it.has(SemanticTag.FACE) },
		knobs = listOf(RecipeKnob("strength", P, 0f..200f, 100f)),
		defines = listOf(ModuleParameter("ParamGloom", "model.parameter.gloom", 0f, 1f, 0f, "ParamGroupFace")))

	/**
	 * Motions that move like a person ([io.github.psd2live.core.MotionGenerator.naturalBlinkTracks]): blinks that shut
	 * fast and open slowly at uneven gaps, now and then twice, one eye a frame behind the other; the idle's eyes
	 * glancing away and drifting back, the brows stirring with the breath. A nod and a shake ease into each
	 * extreme, the dip quicker than the rise, and the body follows the head.
	 */
	val MOTION_NATURAL = RigBase("motion/natural")

	/** The brow overshooting a little and settling as it stops, on a pendulum of its height and angle. */
	val BROW_SPRING = RigModule("brow.spring", ModuleTier.MINOR, base = FITTED_BROW, applies = { it.has(SemanticTag.EYEBROW) },
		defines = listOf(ModuleParameter("ParamBrowLSpring", "model.parameter.browLSpring", -1f, 1f, 0f, "ParamGroupPhysics"),
			ModuleParameter("ParamBrowRSpring", "model.parameter.browRSpring", -1f, 1f, 0f, "ParamGroupPhysics")),
		physicsGroups = listOf("PhysicsBrowLSpring", "PhysicsBrowRSpring"))

	/** Animal ears, tails and wings swinging in chains of their own; the ears twitch with the blink. */
	val OUTFIT_CREATURE = RigModule("outfit.creature", ModuleTier.MAJOR, applies = { subject ->
		subject.has(SemanticTag.EARS, PartRole.ANIMAL) || subject.has(SemanticTag.HEADWEAR, PartRole.ANIMAL) ||
			subject.has(SemanticTag.TAIL) || subject.has(SemanticTag.WINGS)
	}, knobs = listOf(RecipeKnob("swing", P, 30f..200f, 100f)))

	/**
	 * The neck sharing the head's tilt: its top follows the head as it leans, its base stays on the shoulders; a shadow
	 * the chin casts on the neck goes with the head and is clipped to the neck.
	 */
	val FACE_NECK = RigModule("face.neck", ModuleTier.MAJOR, applies = { it.has(SemanticTag.NECK) && it.has(SemanticTag.FACE) })

	/**
	 * The hanging arms swinging a little behind the body, from the shoulder, more at the hand than at the elbow, on a
	 * pendulum of each arm. A posed skeleton moves the arms itself.
	 */
	val BODY_ARMS = RigModule("body.arms", ModuleTier.MAJOR, applies = { it.has(SemanticTag.HANDWEAR) },
		defines = listOf(ModuleParameter("ParamArmLSwing", "model.parameter.armLSwing", -1f, 1f, 0f, "ParamGroupPhysics"),
			ModuleParameter("ParamArmRSwing", "model.parameter.armRSwing", -1f, 1f, 0f, "ParamGroupPhysics")),
		physicsGroups = listOf("PhysicsArmLSwing", "PhysicsArmRSwing"))

	/**
	 * Toggles and switches choreographed: a switch between variants fades the incoming one in before the outgoing one
	 * fades out, so the change never shows a hole or two half-seen layers, and every toggle or switch gives the hanging
	 * chains a small nudge as it flips.
	 */
	val EXPRESSION_TOGGLES = RigModule("expression.toggles", ModuleTier.MAJOR, applies = { true })

	val areas: List<RigArea> = listOf(
		RigArea("face", listOf(legacy("face")), listOf(FACE_DEPTH_TURN, FACE_SKIN_CLIP, FACE_NECK)),
		RigArea("eye", listOf(legacy("eye"), EYE_FITTED), listOf(EYE_SEE_THROUGH, EYE_SMILE, EYE_WIDE, EYE_EMOTION, EYE_GAZE_LID, EYE_LID_FADE,
			EYE_HIGHLIGHT, EYE_JELLY, EYE_AFTERSHOCK, EYE_SQUASH)),
		RigArea("brow", listOf(legacy("brow"), BROW_FITTED), listOf(BROW_SEE_THROUGH, BROW_SHAPE, BROW_LID, BROW_BLINK, BROW_SPRING)),
		RigArea("mouth", listOf(legacy("mouth"), MOUTH_FITTED), listOf(MOUTH_OUTLINE, MOUTH_VOWEL, MOUTH_CAPTURE, MOUTH_TONGUE, MOUTH_JAW, MOUTH_CHEEK_LID, MOUTH_DEPTH, MOUTH_SPRING)),
		RigArea("hair", listOf(legacy("hair"), HAIR_CHAINS), emptyList()),
		RigArea("body", listOf(legacy("body")), listOf(BODY_BUST, BODY_ARMS)),
		RigArea("outfit", listOf(legacy("outfit")), listOf(OUTFIT_SKIRT, OUTFIT_RIBBONS, OUTFIT_CREATURE)),
		RigArea("expression", listOf(legacy("expression")), listOf(EXPRESSION_CHEEK, EXPRESSION_GLOOM, EXPRESSION_TOGGLES)),
		RigArea("motion", listOf(legacy("motion"), MOTION_NATURAL), emptyList()),
	)

	private val areaById = areas.associateBy { it.id }
	val modules: List<RigModule> = areas.flatMap { it.modules }
	private val moduleById = modules.associateBy { it.id }

	init {
		require(areaById.size == areas.size && moduleById.size == modules.size) { "Duplicate area or module" }
		require(areas.flatMap { it.bases }.map { it.id }.toSet().size == areas.sumOf { it.bases.size }) { "Duplicate base" }
		require(modules.all { module -> module.requires.all { it in moduleById } }) { "A module requires an unknown module" }
	}

	/** The value of a module's older [setting] in [config]: the switch the module stands for. */
	fun setting(config: PipelineConfig, setting: String): Boolean = when (setting) {
		"physicsEyeJelly" -> config.physicsEyeJelly
		"seeThroughEyes" -> config.seeThroughEyes
		"seeThroughBrows" -> config.seeThroughBrows
		"mouthOutlineEnabled" -> config.mouthOutlineEnabled
		else -> error("Unknown module setting: $setting")
	}


	/**
	 * Whether the rig value [field] ([RigTuning.fields]) moves anything under [config] for
	 * [subject]: not while the module or base it gives way to ([RigTuning.replacedBy]) is built.
	 */
	fun tuningInEffect(field: String, config: PipelineConfig, subject: RecipeSubject): Boolean {
		val by = RigTuning.replacedBy[field] ?: return true
		module(by)?.let { return !builds(it, config, subject) }
		return config.recipe.base(by.substringBefore('/')).id != by
	}

	/** Whether [config] builds [module] for the art [subject] shows: switched on, its prerequisites too, and applying. */
	fun builds(module: RigModule, config: PipelineConfig, subject: RecipeSubject): Boolean =
		module.applies(subject) && config.recipe.switchedOn(module) { setting(config, it) } &&
			(module.base == null || config.recipe.base(module.area).id == module.base)

	/** The parameters the modules [config] builds for [subject] add, in registry order. */
	fun parameters(config: PipelineConfig, subject: RecipeSubject): List<ModuleParameter> =
		modules.filter { builds(it, config, subject) }.flatMap { it.defines }

	fun area(id: String): RigArea? = areaById[id]
	fun module(id: String): RigModule? = moduleById[id]
	fun base(id: String): RigBase? = area(id.substringBefore('/'))?.bases?.firstOrNull { it.id == id }

	/** The modules that build on [id], directly or through another: they go off with it. */
	fun dependents(id: String): List<RigModule> {
		val found = LinkedHashSet<RigModule>()
		fun visit(target: String) {
			for (module in modules) if (target in module.requires && found.add(module)) visit(module.id)
		}
		visit(id)
		return found.toList()
	}

	/**
	 * Which registry modules a preset of [tier]s keeps on: [ModuleTier.CORE] alone is the minimal model, with
	 * [ModuleTier.MAJOR] the standard one, everything the full one.
	 */
	fun presetOn(module: RigModule, tiers: Set<ModuleTier>): Boolean = module.tier in tiers

	/**
	 * The modules to switch off so the rig adds at most [budget] parameters: of the [on] modules, those that matter
	 * least ([ModuleTier]) and cost the most parameters first, until the rest fit; [cost] gives each module's.
	 */
	fun withinBudget(on: List<RigModule>, budget: Int, cost: (RigModule) -> Int): Set<String> {
		var total = on.sumOf(cost)
		val off = LinkedHashSet<String>()
		for (module in on.sortedWith(compareByDescending<RigModule> { it.tier.ordinal }.thenByDescending(cost))) {
			if (total <= budget) break
			if (module.id in off) continue
			val dropped = listOf(module) + dependents(module.id).filter { it in on && it.id !in off }
			dropped.forEach { off += it.id }
			total -= dropped.sumOf(cost)
		}
		return off
	}
}
