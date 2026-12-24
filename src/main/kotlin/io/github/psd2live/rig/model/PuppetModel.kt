package io.github.psd2live.rig.model

import io.github.psd2live.document.RuntimeTarget

data class PuppetModel(
	val parameters: List<Parameter>,
	val parts: List<Part>,
	val deformers: List<Deformer>,
	val drawables: List<Drawable>,
	val rootChildren: List<OrgChild>,
	val rootPartId: PartId?,
	val glues: List<Glue> = emptyList(),
	val renderRoot: RenderGroup = RenderGroup(null, DEFAULT_DRAW_ORDER, emptyList()),
	val parameterLinks: List<ParameterLink> = emptyList(),
	val parameterTree: List<ParameterNode> = emptyList(),
	val canvasWidth: Float = 0f,
	val canvasHeight: Float = 0f,
	val worldOriginX: Float = 0f,
	val worldOriginY: Float = 0f,
	val pixelsPerUnit: Float? = null,
	val runtimeTarget: RuntimeTarget = RuntimeTarget.Cubism50,
	val rendersFromSourceLayers: Boolean = false,
	val atlas: PuppetAtlas = PuppetAtlas.Empty,
	val sources: List<ArtSource> = emptyList(),
	val deformPaths: List<DeformPath> = emptyList(),
	val vertexGroups: List<VertexGroup> = emptyList(),
	val bones: List<Bone> = emptyList(),
	val surfaceSlices: List<SurfaceSlice> = emptyList(),
	val landmarks: io.github.psd2live.format.model.MetaRigLandmarks? = null,
) {
	val partById: Map<PartId, Part> by lazy { parts.associateBy { part -> part.id } }
	val sliceById: Map<DrawableId, SurfaceSlice> by lazy { surfaceSlices.associateBy { slice -> slice.id } }
}

const val DEFAULT_DRAW_ORDER = 500

sealed interface OrgChild {
	data class Part(val id: PartId) : OrgChild
	data class Drawable(val id: DrawableId) : OrgChild
}

data class Part(
	val id: PartId,
	val name: String,
	val children: List<OrgChild>,
	val isVisible: Boolean = true,
	val isSketch: Boolean = false,
	val isSelectable: Boolean = true,
	val groupMode: PartGroupMode = PartGroupMode.PassThrough,
	val drawOrder: Int = DEFAULT_DRAW_ORDER,
	val channelGrids: ChannelGrids = ChannelGrids.Empty,
	val composite: PartComposite = PartComposite(),
	val blendShapes: List<BlendShapeBinding<PartForm>> = emptyList(),
) {
	val isIsolated: Boolean
		get() = groupMode is PartGroupMode.Isolated

	val activeComposite: PartComposite?
		get() = composite.takeIf { isIsolated }
}

data class Drawable(
	val id: DrawableId,
	val name: String,
	val parentDeformerId: DeformerId?,
	val blendMode: BlendMode,
	val maskedBy: List<DrawableId>,
	val mesh: DrawableMesh?,
	val geometryGrid: KeyformGrid<MeshDeltaForm>?,
	val channelGrids: ChannelGrids = ChannelGrids.Empty,
	val drawOrder: Float = DEFAULT_DRAW_ORDER.toFloat(),
	val opacity: Float = 1f,
	val multiplyColor: ColorRgb = ColorRgb.MultiplyIdentity,
	val screenColor: ColorRgb = ColorRgb.ScreenIdentity,
	val invertMask: Boolean = false,
	val alphaBlendMode: AlphaBlendMode = AlphaBlendMode.Over,
	val culling: Boolean = false,
	val isVisible: Boolean = true,
	val isSelectable: Boolean = true,
	val textureSourceId: DrawableId? = null,
	val texturePage: Int = -1,
	val atlasTileId: AtlasTileId? = null,
	val blendShapes: List<BlendShapeBinding<MeshForm>> = emptyList(),
	val userData: String = "",
	val influences: List<DeformInfluence> = emptyList(),
)

fun PuppetModel.visibleDrawableIds(): Set<DrawableId> {
	val partById = parts.associateBy { it.id }
	val drawableById = drawables.associateBy { it.id }
	val sliceById = surfaceSlices.associateBy { it.id }
	val shown = HashSet<DrawableId>()

	fun walk(children: List<OrgChild>, ancestorsVisible: Boolean) {
		for (child in children) {
			when (child) {
				is OrgChild.Drawable -> {
					val visible = drawableById[child.id]?.isVisible ?: sliceById[child.id]?.isVisible ?: continue
					if (ancestorsVisible && visible) {
						shown.add(child.id)
					}
				}

				is OrgChild.Part -> {
					val part = partById[child.id] ?: continue
					walk(part.children, ancestorsVisible && part.isVisible)
				}
			}
		}
	}
	walk(rootChildren, ancestorsVisible = true)
	return shown
}

fun PuppetModel.partByDrawable(): Map<DrawableId, PartId?> {
	val partById = parts.associateBy { it.id }
	val owner = HashMap<DrawableId, PartId?>()

	fun walk(children: List<OrgChild>, parent: PartId?) {
		for (child in children) {
			when (child) {
				is OrgChild.Drawable -> owner[child.id] = parent
				is OrgChild.Part -> partById[child.id]?.let { walk(it.children, child.id) }
			}
		}
	}
	walk(rootChildren, parent = null)
	return owner
}

fun PuppetModel.firstEditableDrawableInPanelOrder(): DrawableId? {
	val partById = parts.associateBy { it.id }
	val drawableById = drawables.associateBy { it.id }

	fun walk(children: List<OrgChild>, ancestorsVisible: Boolean): DrawableId? {
		for (child in children) {
			when (child) {
				is OrgChild.Drawable -> {
					val drawable = drawableById[child.id] ?: continue
					if (ancestorsVisible && drawable.isVisible && drawable.mesh != null) {
						return child.id
					}
				}

				is OrgChild.Part -> {
					val part = partById[child.id] ?: continue
					val found = walk(part.children, ancestorsVisible && part.isVisible)
					if (found != null) {
						return found
					}
				}
			}
		}
		return null
	}

	val fromTree = walk(rootChildren, ancestorsVisible = true)
	if (fromTree != null) {
		return fromTree
	}
	if (rootChildren.isEmpty()) {
		return drawables.firstOrNull { candidate -> candidate.mesh != null && candidate.isVisible }?.id
	}
	return null
}
