/** Target Cubism runtime versions and their supported feature matrix. */
package io.github.psd2live.targets.cubism

public enum class RuntimeTarget(
	public val displayName: String,
	public val cubismLevel: Int?,
) {
	NoTarget("No Target", null),
	Ayagami("Ayagami", 50),
	Cubism30("Cubism 3.0", 30),
	Cubism33("Cubism 3.3", 33),
	Cubism40("Cubism 4.0", 40),
	Cubism42("Cubism 4.2", 42),
	Cubism50("Cubism 5.0", 50),
	Cubism53("Cubism 5.3", 53),
	;

	public fun supports(feature: RuntimeFeature): Boolean {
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

	public fun cubismLevelText(): String? {
		val level = cubismLevel ?: return null
		return "${level / 10}.${level % 10}"
	}

	public fun restrictedFeatures(): List<RuntimeFeature> =
		RuntimeFeature.entries.filterNot { supports(it) }

	public companion object {
		public fun parseOrDefault(name: String, default: RuntimeTarget = Cubism50): RuntimeTarget =
			entries.firstOrNull { it.name == name } ?: default
	}
}

public enum class RuntimeFeature {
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
