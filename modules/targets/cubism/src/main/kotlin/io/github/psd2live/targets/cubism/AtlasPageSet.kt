/** Container for encoded atlas page bytes and drawable-to-page index mappings. */
package io.github.psd2live.targets.cubism

public class AtlasPageSet(
	public val pageBytes: List<ByteArray>,
	public val atlasIndexByDrawableId: Map<String, Int>,
	public val premultipliedAlpha: Boolean = false,
) {
	public companion object {
		public val EMPTY: AtlasPageSet = AtlasPageSet(emptyList(), emptyMap())
	}
}
