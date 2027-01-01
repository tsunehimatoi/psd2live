/**
 * Skeletal bone, deform influence, intensity modulator, and surface slice models for rig deformation.
 */
package io.github.psd2live.rig.model

/**
 * First-class skeletal joint evaluated alongside [Deformer] nodes in the core transform hierarchy.
 * [parent] references either a [DeformerId] or another [BoneId] (stored as raw string ID so bones
 * and deformers share one unified topological transform pass).
 */
data class Bone(
	val id: BoneId,
	val name: String,
	val parent: String? = null,
	val partId: PartId? = null,
	val restX: Float = 0f,
	val restY: Float = 0f,
	val restAngle: Float = 0f,
	val length: Float = 0f,
	val geometryGrid: KeyformGrid<RotationPivotForm>? = null,
	val blendShapes: List<BlendShapeBinding<RotationForm>> = emptyList(),
	val flipX: Boolean = false,
	val flipY: Boolean = false,
	val isSelectable: Boolean = true,
	val isVisible: Boolean = true,
	val isEnabled: Boolean = true,
)

/** Transform source driving a [DeformInfluence] on a [Drawable]. */
sealed interface InfluenceSource {
	data class Bone(val boneId: BoneId) : InfluenceSource
	data class DeformerChain(val deformerId: DeformerId?) : InfluenceSource
}

/** How a [DeformInfluence] combines with the drawable's own evaluated vertex positions. */
enum class InfluenceBlendMode {
	WEIGHTED_SUM,
	SKIN_LBS,
	SKIN_DQS,
}

/**
 * A blended scalar intensity factor: evaluates base (from [track] if present, else [base])
 * plus additive blend-shape deltas from [shapes].
 */
data class IntensityModulator(
	val base: Float = 1f,
	val track: KeyformGrid<ChannelValue>? = null,
	val shapes: List<BlendShapeBinding<Float>> = emptyList(),
)

/**
 * Per-mesh independent deformation influence (bones or deformer chains), evaluated without reading
 * any other mesh's vertices.
 */
data class DeformInfluence(
	val source: InfluenceSource,
	val weights: FloatArray,
	val blendMode: InfluenceBlendMode = InfluenceBlendMode.WEIGHTED_SUM,
	val vertexIndices: IntArray = IntArray(0),
	val intensity: Float = 1f,
	val intensityChannels: List<KeyformGrid<ChannelValue>> = emptyList(),
	val intensityModulators: List<IntensityModulator> = emptyList(),
	val sourceRestPositions: FloatArray? = null,
	val localOffsets: KeyformGrid<MeshDeltaForm>? = null,
	val localShapes: List<BlendShapeBinding<MeshForm>> = emptyList(),
	val id: String? = null,
	val groupId: String? = null,
	val order: Int = 0,
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is DeformInfluence) return false
		return source == other.source &&
			weights.contentEquals(other.weights) &&
			blendMode == other.blendMode &&
			vertexIndices.contentEquals(other.vertexIndices) &&
			intensity == other.intensity &&
			intensityChannels == other.intensityChannels &&
			intensityModulators == other.intensityModulators &&
			(sourceRestPositions == null && other.sourceRestPositions == null ||
				sourceRestPositions != null && other.sourceRestPositions != null && sourceRestPositions.contentEquals(other.sourceRestPositions)) &&
			localOffsets == other.localOffsets &&
			localShapes == other.localShapes &&
			id == other.id &&
			groupId == other.groupId &&
			order == other.order
	}

	override fun hashCode(): Int {
		var result = source.hashCode()
		result = 31 * result + weights.contentHashCode()
		result = 31 * result + blendMode.hashCode()
		result = 31 * result + vertexIndices.contentHashCode()
		result = 31 * result + intensity.hashCode()
		result = 31 * result + intensityChannels.hashCode()
		result = 31 * result + intensityModulators.hashCode()
		result = 31 * result + (sourceRestPositions?.contentHashCode() ?: 0)
		result = 31 * result + (localOffsets?.hashCode() ?: 0)
		result = 31 * result + localShapes.hashCode()
		result = 31 * result + (id?.hashCode() ?: 0)
		result = 31 * result + (groupId?.hashCode() ?: 0)
		result = 31 * result + order
		return result
	}
}

/**
 * Drawable slice sharing the deformed vertex buffer of [meshId] while owning its own triangle
 * indices, optional UV override, texture binding, draw order, blend/mask state, and render channels.
 */
data class SurfaceSlice(
	val id: DrawableId,
	val name: String,
	val meshId: DrawableId,
	val indices: IntArray,
	val uvs: FloatArray? = null,
	val partId: PartId? = null,
	val blendMode: BlendMode = BlendMode.Normal,
	val alphaBlendMode: AlphaBlendMode = AlphaBlendMode.Over,
	val maskedBy: List<DrawableId> = emptyList(),
	val invertMask: Boolean = false,
	val channelGrids: ChannelGrids = ChannelGrids.Empty,
	val drawOrder: Float = DEFAULT_DRAW_ORDER.toFloat(),
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
	val culling: Boolean = false,
	val isVisible: Boolean = true,
	val isSelectable: Boolean = true,
	val textureSourceId: DrawableId? = null,
	val texturePage: Int = -1,
	val atlasTileId: AtlasTileId? = null,
	val blendShapes: List<BlendShapeBinding<PartForm>> = emptyList(),
	val userData: String = "",
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (other !is SurfaceSlice) return false
		return id == other.id &&
			name == other.name &&
			meshId == other.meshId &&
			indices.contentEquals(other.indices) &&
			(uvs == null && other.uvs == null || uvs != null && other.uvs != null && uvs.contentEquals(other.uvs)) &&
			partId == other.partId &&
			blendMode == other.blendMode &&
			alphaBlendMode == other.alphaBlendMode &&
			maskedBy == other.maskedBy &&
			invertMask == other.invertMask &&
			channelGrids == other.channelGrids &&
			drawOrder == other.drawOrder &&
			opacity == other.opacity &&
			multiplyColor == other.multiplyColor &&
			screenColor == other.screenColor &&
			culling == other.culling &&
			isVisible == other.isVisible &&
			isSelectable == other.isSelectable &&
			textureSourceId == other.textureSourceId &&
			texturePage == other.texturePage &&
			atlasTileId == other.atlasTileId &&
			blendShapes == other.blendShapes &&
			userData == other.userData
	}

	override fun hashCode(): Int {
		var result = id.hashCode()
		result = 31 * result + name.hashCode()
		result = 31 * result + meshId.hashCode()
		result = 31 * result + indices.contentHashCode()
		result = 31 * result + (uvs?.contentHashCode() ?: 0)
		result = 31 * result + (partId?.hashCode() ?: 0)
		result = 31 * result + blendMode.hashCode()
		result = 31 * result + alphaBlendMode.hashCode()
		result = 31 * result + maskedBy.hashCode()
		result = 31 * result + invertMask.hashCode()
		result = 31 * result + channelGrids.hashCode()
		result = 31 * result + drawOrder.hashCode()
		result = 31 * result + opacity.hashCode()
		result = 31 * result + multiplyColor.hashCode()
		result = 31 * result + screenColor.hashCode()
		result = 31 * result + culling.hashCode()
		result = 31 * result + isVisible.hashCode()
		result = 31 * result + isSelectable.hashCode()
		result = 31 * result + (textureSourceId?.hashCode() ?: 0)
		result = 31 * result + texturePage
		result = 31 * result + (atlasTileId?.hashCode() ?: 0)
		result = 31 * result + blendShapes.hashCode()
		result = 31 * result + userData.hashCode()
		return result
	}
}
