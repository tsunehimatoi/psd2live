/** Document runtime-compatibility targets and version-gated authoring feature definitions. */
package io.github.psd2live.document

/**
 * The document's runtime-compatibility target: which runtime the rigger intends this puppet to run
 * on, selected in Properties > Document > Runtime.
 *
 * A target gates editing controls and export copies. It never gates rendering or saving the
 * native project: an over-target feature stays in the editable model. CMO3 and MOC3 exports
 * lower only the features the selected SDK cannot use, with notices naming actual losses.
 *
 * Ayagami is a third-party runtime (not an Umamo project) that is effectively Cubism 5.0
 * compatible at present per its maintainer; it has its own entry, rather than aliasing Cubism50,
 * so its capabilities can advance independently of the Cubism ladder.
 */
enum class RuntimeTarget(
	/**
	 * The verbatim product name shown in the target dropdown. Cubism entries display this
	 * directly; NoTarget's phrasing and Ayagami's equivalence parenthetical are chrome, so those
	 * two resolve through the string catalog instead - with the name "Ayagami" itself kept
	 * verbatim inside the localized string, and its level fed from [cubismLevelText] so the label
	 * can never drift from the gating level.
	 */
	val displayName: String,
	/**
	 * The Cubism feature ceiling as major * 10 + minor (30, 33, 40, 42, 50, 53), or null for no
	 * ceiling at all. [supports] compares features against this level.
	 */
	val cubismLevel: Int?,
) {
	/** No restriction - every feature is authorable. */
	NoTarget("No Target", null),

	/** The Ayagami third-party runtime - effectively Cubism 5.0 at present (see the class docblock). */
	Ayagami("Ayagami", 50),

	Cubism30("Cubism 3.0", 30),
	Cubism33("Cubism 3.3", 33),
	Cubism40("Cubism 4.0", 40),
	Cubism42("Cubism 4.2", 42),
	Cubism50("Cubism 5.0", 50),
	Cubism53("Cubism 5.3", 53),
	;

	/**
	 * Whether this target's runtime supports authoring [feature].
	 *
	 * The thresholds follow the official Cubism Editor's "Model target version selection" dialog,
	 * which is the authority for edit gating even where the MOC3 section table disagrees.
	 */
	fun supports(feature: RuntimeFeature): Boolean {
		val level = cubismLevel ?: return true
		return when (feature) {
			RuntimeFeature.ParameterRepeat -> level >= 30
			RuntimeFeature.WarpQuadTransform -> level >= 33
			RuntimeFeature.ReversedMask -> level >= 40
			RuntimeFeature.MeshWarpBlendShapes,
			RuntimeFeature.BlendShapeParameters,
			RuntimeFeature.MultiplyColor,
			RuntimeFeature.ScreenColor,
			-> level >= 42
			RuntimeFeature.ExtendedBlendShapes,
			RuntimeFeature.MotionSync,
			-> level >= 50
			RuntimeFeature.ExtendedBlendModes,
			RuntimeFeature.PartComposite,
			-> level >= 53
			RuntimeFeature.ArtPath -> false
		}
	}

	/**
	 * The Cubism ceiling as display text ("5.0"), or null for no ceiling. Derived from
	 * [cubismLevel] so UI text can never drift from the gating level.
	 */
	fun cubismLevelText(): String? {
		val level = cubismLevel ?: return null
		return "${level / 10}.${level % 10}"
	}

	/**
	 * The features this target restricts, in [RuntimeFeature] declaration (version-tier) order -
	 * the "unsupported list" the Document > Runtime section shows. Always derived from [supports],
	 * never a hardcoded per-target list.
	 */
	fun restrictedFeatures(): List<RuntimeFeature> = RuntimeFeature.entries.filterNot { feature -> supports(feature) }
}

/**
 * A version-gated authoring feature - the unit the runtime repository restricts.
 *
 * Tier source of truth: the official Cubism Editor's "Model target version selection" dialog.
 */
enum class RuntimeFeature {
	WarpQuadTransform,
	ReversedMask,
	MeshWarpBlendShapes,
	BlendShapeParameters,
	MultiplyColor,
	ScreenColor,
	ExtendedBlendShapes,
	MotionSync,
	ExtendedBlendModes,
	PartComposite,
	ParameterRepeat,
	ArtPath,
}
