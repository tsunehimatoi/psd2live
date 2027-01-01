/** Exhaustive reason codes explaining changes, omissions, or downgrades during Cubism export. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.Channel

public sealed interface ExportNoticeReason {
	public data object DrawableHasNoMesh : ExportNoticeReason

	public data class ChannelDemotedToStatic(val channel: Channel) : ExportNoticeReason

	public data object SketchPartIsNotRuntimeContent : ExportNoticeReason
	public data object HiddenPartOmittedByExportOption : ExportNoticeReason
	public data object HiddenDrawableOmittedByExportOption : ExportNoticeReason
	public data object UnkeyedDrawableUnderDeformerHasNoParentGeometry : ExportNoticeReason

	public data class RestMeshConversionSizeMismatch(
		val convertedCoordinateCount: Int,
		val expectedCoordinateCount: Int,
	) : ExportNoticeReason

	public data object NoAtlasPageBound : ExportNoticeReason
	public data class ClippingMaskNotInExport(val maskDrawableIds: List<String>) : ExportNoticeReason
	public data object OffscreenMaskNotInExport : ExportNoticeReason
	public data object WarpDeformerHasNoLattice : ExportNoticeReason
	public data object RotationDeformerHasNoPivot : ExportNoticeReason
	public data object GlueNamesAnUnknownDrawable : ExportNoticeReason
	public data class IdTruncated(val recordByteWidth: Int, val writtenId: String) : ExportNoticeReason
	public data class IdTruncatedAndDisambiguated(
		val recordByteWidth: Int,
		val writtenId: String,
	) : ExportNoticeReason

	public data object NoMatchingSourceToReconcile : ExportNoticeReason
	public data object ParameterKindChangeNotLowered : ExportNoticeReason
	public data object DeformerKindChangeNotLowered : ExportNoticeReason
	public data object DeformerEditNeedsWarpSource : ExportNoticeReason
	public data object DeformerEditNeedsRotationSource : ExportNoticeReason
	public data object TextureSourceRebindingIsEditorOnly : ExportNoticeReason
	public data object BaseGeometryVertexCountMismatch : ExportNoticeReason
	public data object NoUvsToReconcile : ExportNoticeReason
	public data object DeformerHasNoPartToMoveTo : ExportNoticeReason
	public data object StaticDrawOrderShadowedByKeyforms : ExportNoticeReason
	public data object CompositeStaticsShadowedByKeyforms : ExportNoticeReason
	public data object PartMasksFlattenToDrawables : ExportNoticeReason

	public data object NoSourceSetToCreateInto : ExportNoticeReason
	public data object CreatedEntityHasNoSourceYet : ExportNoticeReason
	public data object CreatedGroupIsNotInTheEditedTree : ExportNoticeReason
	public data object CreatedDrawableHasNoTextureSource : ExportNoticeReason
	public data object GluedDrawableHasNoSource : ExportNoticeReason

	public data class VertexCountExceedsEdgeTable(
		val vertexCount: Int,
		val maximumVertexCount: Int,
	) : ExportNoticeReason

	public data object GluedMeshHasNoUidTable : ExportNoticeReason
	public data object GluePairIndexesPastUidTable : ExportNoticeReason

	public data class KeyformCannotBundle(val rejection: KeyformBundleRejection) : ExportNoticeReason
	public data class KeyformAxesTruncated(
		val droppedParameterIds: List<String>,
		val maxAxes: Int,
	) : ExportNoticeReason
	public data class AxisParameterHasNoSource(val parameterId: String) : ExportNoticeReason
	public data class BlendShapeParameterHasNoSource(val parameterId: String) : ExportNoticeReason
	public data class BlendShapeOnNormalParameter(val parameterId: String) : ExportNoticeReason
	public data object KeyformsWithoutBaseMesh : ExportNoticeReason
	public data object FractionalDrawOrderNotStorable : ExportNoticeReason
	public data object StaticGlueIntensityWithoutKeyforms : ExportNoticeReason

	public data object NoAuthoredWorldOrigin : ExportNoticeReason
	public data object NoRootParameterGroup : ExportNoticeReason
	public data object NoRootPart : ExportNoticeReason
	public data object NoParameterSourceSet : ExportNoticeReason
	public data class CombinedPairReordered(
		val horizontalParameterId: String,
		val verticalParameterId: String,
	) : ExportNoticeReason

	public data object NoCanvasToReconcile : ExportNoticeReason
	public data object NoTextureManagerToReconcile : ExportNoticeReason
	public data object NoTextureInputForDisplayMode : ExportNoticeReason
	public data object FractionalCanvasSizeNotStorable : ExportNoticeReason
	public data object NoAtlasEntryToReconcile : ExportNoticeReason
	public data object AtlasPageNotRecomposed : ExportNoticeReason
	public data object AtlasTileMetadataNotReconcilable : ExportNoticeReason
	public data object AtlasTileRebindingNotLowered : ExportNoticeReason
}
