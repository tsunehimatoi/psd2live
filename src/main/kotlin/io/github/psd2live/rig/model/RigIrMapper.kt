package io.github.psd2live.rig.model

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.document.RuntimeTarget
import io.github.psd2live.format.model.*
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.Bone as IrBone
import io.github.psd2live.format.model.Deformer as IrDeformer
import io.github.psd2live.format.model.DeformInfluence as IrDeformInfluence
import io.github.psd2live.format.model.DeformPath as IrDeformPath
import io.github.psd2live.format.model.Glue as IrGlue
import io.github.psd2live.format.model.GluePair as IrGluePair
import io.github.psd2live.format.model.InfluenceBlendMode as IrInfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource as IrInfluenceSource
import io.github.psd2live.format.model.IntensityModulator as IrIntensityModulator
import io.github.psd2live.format.model.Parameter as IrParameter
import io.github.psd2live.format.model.ParameterLink as IrParameterLink
import io.github.psd2live.format.model.ParameterNode as IrParameterNode
import io.github.psd2live.format.model.Part as IrPart
import io.github.psd2live.format.model.RenderGroup as IrRenderGroup
import io.github.psd2live.format.model.SurfaceSlice as IrSurfaceSlice
import io.github.psd2live.format.model.VertexGroup as IrVertexGroup
import io.github.psd2live.format.model.ChannelValue as IrChannelValue

/**
 * Lossless two-way mapper between [PuppetModel] and [RigIR], preserving object identity for
 * untouched entities across `rig -> ir -> rig` round-trips.
 */
object RigIrMapper {
	private class IdentityWeakCache<K : Any, V : Any>(private val strongValues: Boolean) {
		private class WeakKey<T : Any>(value: T, queue: java.lang.ref.ReferenceQueue<T>?) :
			java.lang.ref.WeakReference<T>(value, queue) {
			val hash: Int = System.identityHashCode(value)
			override fun hashCode(): Int = hash
			override fun equals(other: Any?): Boolean {
				if (this === other) return true
				if (other !is WeakKey<*>) return false
				val a = get() ?: return false
				val b = other.get() ?: return false
				return a === b
			}
		}

		private val queue = java.lang.ref.ReferenceQueue<K>()
		private val map = HashMap<WeakKey<K>, Any>()

		private fun drain() {
			while (true) {
				@Suppress("UNCHECKED_CAST")
				val ref = queue.poll() as WeakKey<K>? ?: break
				map.remove(ref)
			}
		}

		@Suppress("UNCHECKED_CAST")
		@Synchronized
		fun get(key: K): V? {
			drain()
			val entry = map[WeakKey(key, null)] ?: return null
			return if (strongValues) entry as V else (entry as java.lang.ref.WeakReference<V>).get()
		}

		@Synchronized
		fun put(key: K, value: V) {
			drain()
			map[WeakKey(key, queue)] = if (strongValues) value else java.lang.ref.WeakReference(value)
		}
	}

	private val rigToIrCache = IdentityWeakCache<Any, Any>(strongValues = false)
	private val irToRigCache = IdentityWeakCache<Any, Any>(strongValues = true)

	@Suppress("UNCHECKED_CAST")
	private inline fun <R : Any, I : Any> cachedToIr(rig: R, build: (R) -> I): I {
		(rigToIrCache.get(rig) as I?)?.let { return it }
		val created = build(rig)
		rigToIrCache.put(rig, created)
		irToRigCache.put(created, rig)
		return created
	}

	@Suppress("UNCHECKED_CAST")
	private inline fun <I : Any, R : Any> cachedFromIr(ir: I, build: (I) -> R): R {
		(irToRigCache.get(ir) as R?)?.let { return it }
		return build(ir)
	}

	fun parameterToIr(parameter: Parameter): IrParameter =
		IrParameter(
			parameter.id.raw, parameter.name, parameter.min, parameter.max, parameter.default,
			parameter.kind == ParameterKind.BLEND_SHAPE, parameter.repeat,
			parameter.keys?.let { keys -> Floats.of(keys.toFloatArray()) },
		)

	fun parameterFromIr(parameter: IrParameter): Parameter =
		Parameter(
			ParameterId(parameter.id), parameter.name, parameter.min, parameter.max, parameter.default,
			if (parameter.blend) ParameterKind.BLEND_SHAPE else ParameterKind.NORMAL,
			parameter.repeat, parameter.keys?.shared()?.toList(),
		)

	fun parametersToIr(parameters: List<Parameter>): List<IrParameter> = parameters.map(::parameterToIr)
	fun parametersFromIr(parameters: List<IrParameter>): List<Parameter> = parameters.map(::parameterFromIr)

	fun meshBindingToIr(binding: BlendShapeBinding<MeshForm>): BlendBinding<MeshShape> =
		cachedToIr(binding) { b ->
			binding(b) { f -> MeshShape(floats(f.positionDeltas), f.drawOrder, f.opacity, rgb(f.multiplyColor), rgb(f.screenColor)) }
		}

	fun meshBindingFromIr(binding: BlendBinding<MeshShape>): BlendShapeBinding<MeshForm> =
		cachedFromIr(binding) { b ->
			binding(b) { s -> MeshForm(s.deltas.shared(), s.drawOrder, s.opacity, color(s.multiply), color(s.screen)) }
		}

	fun warpBindingToIr(binding: BlendShapeBinding<WarpForm>): BlendBinding<LatticeShape> =
		cachedToIr(binding) { b ->
			binding(b) { f -> LatticeShape(floats(f.controlPoints), f.opacity, rgb(f.multiplyColor), rgb(f.screenColor)) }
		}

	fun warpBindingFromIr(binding: BlendBinding<LatticeShape>): BlendShapeBinding<WarpForm> =
		cachedFromIr(binding) { b ->
			binding(b) { s -> WarpForm(s.points.shared(), s.opacity, color(s.multiply), color(s.screen)) }
		}

	fun rotationBindingToIr(binding: BlendShapeBinding<RotationForm>): BlendBinding<PivotShape> =
		cachedToIr(binding) { b ->
			binding(b) { f ->
				PivotShape(
					f.originX, f.originY, f.angle, f.scale, f.flipX, f.flipY,
					f.opacity, rgb(f.multiplyColor), rgb(f.screenColor),
				)
			}
		}

	fun rotationBindingFromIr(binding: BlendBinding<PivotShape>): BlendShapeBinding<RotationForm> =
		cachedFromIr(binding) { b ->
			binding(b) { s ->
				RotationForm(
					s.x, s.y, s.angle, s.scale, s.flipX, s.flipY,
					s.opacity, color(s.multiply), color(s.screen),
				)
			}
		}

	fun meshGridToIr(grid: KeyformGrid<MeshDeltaForm>): KeyGrid<MeshOffsets> =
		cachedToIr(grid) { g -> grid(g) { form -> MeshOffsets(floats(form.positionDeltas)) } }

	fun meshGridFromIr(grid: KeyGrid<MeshOffsets>): KeyformGrid<MeshDeltaForm> =
		cachedFromIr(grid) { g -> engineGrid(g) { f -> MeshDeltaForm(f.deltas.shared()) } }

	fun warpGridToIr(grid: KeyformGrid<WarpLatticeForm>): KeyGrid<LatticePoints> =
		cachedToIr(grid) { g -> grid(g) { form -> LatticePoints(floats(form.controlPoints)) } }

	fun warpGridFromIr(grid: KeyGrid<LatticePoints>): KeyformGrid<WarpLatticeForm> =
		cachedFromIr(grid) { g -> engineGrid(g) { f -> WarpLatticeForm(f.points.shared()) } }

	fun rotationGridToIr(grid: KeyformGrid<RotationPivotForm>): KeyGrid<Pivot> =
		cachedToIr(grid) { g -> grid(g) { f -> Pivot(f.originX, f.originY, f.angle, f.scale) } }

	fun rotationGridFromIr(grid: KeyGrid<Pivot>): KeyformGrid<RotationPivotForm> =
		cachedFromIr(grid) { g -> engineGrid(g) { p -> RotationPivotForm(p.x, p.y, p.angle, p.scale) } }

	fun channelGridToIr(grid: KeyformGrid<ChannelValue>): KeyGrid<IrChannelValue> =
		cachedToIr(grid) { g ->
			grid(g) { value ->
				when (value) {
					is ChannelValue.Scalar -> IrChannelValue.Scalar(value.value)
					is ChannelValue.Color -> IrChannelValue.Color(rgb(value.color))
					is ChannelValue.Flag -> IrChannelValue.Flag(value.flag)
				}
			}
		}

	fun channelGridFromIr(grid: KeyGrid<IrChannelValue>): KeyformGrid<ChannelValue> =
		cachedFromIr(grid) { g ->
			engineGrid(g) { value ->
				when (value) {
					is IrChannelValue.Scalar -> ChannelValue.Scalar(value.value)
					is IrChannelValue.Color -> ChannelValue.Color(color(value.color))
					is IrChannelValue.Flag -> ChannelValue.Flag(value.value)
				}
			}
		}

	fun channelGridsToIr(grids: ChannelGrids): Channels = channels(grids)
	fun channelGridsFromIr(channels: Channels): ChannelGrids = channelGrids(channels)

	fun drawableMeshToIr(mesh: DrawableMesh): MeshGeometry =
		cachedToIr(mesh) { m -> MeshGeometry(floats(m.positions), floats(m.uvs), Ints.wrap(m.indices)) }

	fun drawableMeshFromIr(geometry: MeshGeometry): DrawableMesh =
		cachedFromIr(geometry) { g -> DrawableMesh(g.positions.shared(), g.uvs.shared(), g.indices.shared()) }

	fun partToIr(part: Part): IrPart = cachedToIr(part) { p ->
		IrPart(
			p.id.raw, p.name, p.children.map(::child), p.isVisible, p.isSketch,
			p.isSelectable, groupMode(p.groupMode), p.drawOrder, channels(p.channelGrids), composite(p.composite),
			p.blendShapes.map { b ->
				cachedToIr(b) { binding(it) { f -> PartShape(f.drawOrder, f.opacity, rgb(f.multiplyColor), rgb(f.screenColor)) } }
			},
		)
	}

	fun partFromIr(part: IrPart): Part = cachedFromIr(part) { p ->
		Part(
			PartId(p.id), p.name, p.children.map(::orgChild), p.visible, p.sketch,
			p.selectable, partGroupMode(p.groupMode), p.drawOrder, channelGrids(p.channels), partComposite(p.composite),
			p.shapes.map { b ->
				cachedFromIr(b) { binding(it) { s -> PartForm(s.drawOrder, s.opacity, color(s.multiply), color(s.screen)) } }
			},
		)
	}

	fun glueToIr(glue: Glue): IrGlue = cachedToIr(glue) { g ->
		IrGlue(
			g.id, g.meshA.raw, g.meshB.raw,
			g.pairs.map { IrGluePair(it.indexA, it.indexB, it.weightA, it.weightB) },
			channels(g.channelGrids), g.intensity,
		)
	}

	fun glueFromIr(glue: IrGlue): Glue = cachedFromIr(glue) { g ->
		Glue(
			DrawableId(g.meshA), DrawableId(g.meshB),
			g.pairs.map { GluePair(it.a, it.b, it.weightA, it.weightB) },
			channelGrids(g.channels), g.intensity, g.id,
		)
	}

	fun poseToIr(pose: Map<ParameterId, Float>): Map<String, Float> = pose.mapKeys { it.key.raw }
	fun poseFromIr(pose: Map<String, Float>): Map<ParameterId, Float> = pose.mapKeys { ParameterId(it.key) }

	fun orgChildToIr(child: OrgChild): ChildRef = child(child)
	fun orgChildFromIr(child: ChildRef): OrgChild = orgChild(child)

	fun colorToIr(color: ColorRgb): Rgb = rgb(color)
	fun colorFromIr(rgb: Rgb): ColorRgb = color(rgb)

	fun blendModeToIr(mode: BlendMode): ColorBlend = colorBlend(mode)
	fun blendModeFromIr(mode: ColorBlend): BlendMode = blendMode(mode)

	fun alphaBlendModeToIr(mode: AlphaBlendMode): AlphaBlend = alphaBlend(mode)
	fun alphaBlendModeFromIr(mode: AlphaBlend): AlphaBlendMode = alphaBlendMode(mode)

	fun parametersToIr(model: PuppetModel): List<IrParameter> = model.parameters.map(::parameterToIr)

	fun toIr(
		model: PuppetModel,
		pages: List<TexturePage> = emptyList(),
		bindings: Map<String, Int> = emptyMap(),
		physics: Physics = Physics(),
		clips: List<Clip> = emptyList(),
		parameterRoles: List<ParameterRole> = emptyList(),
	): RigIR {
		val plain = pages.isEmpty() && bindings.isEmpty() && physics == Physics() && clips.isEmpty() && parameterRoles.isEmpty()
		val build: (PuppetModel) -> RigIR = { m ->
			RigIR(
				canvas = Canvas(m.canvasWidth, m.canvasHeight, m.worldOriginX, m.worldOriginY, m.pixelsPerUnit),
				parameters = parametersToIr(m),
				parameterLinks = m.parameterLinks.map { IrParameterLink(it.horizontal.raw, it.vertical.raw) },
				parameterTree = m.parameterTree.map(::node),
				parameterRoles = parameterRoles,
				parts = m.parts.map(::partToIr),
				rootChildren = m.rootChildren.map(::child),
				rootPart = m.rootPartId?.raw,
				deformers = m.deformers.map(::deformerToIr),
				bones = m.bones.map(::boneToIr),
				meshes = m.drawables.map(::meshToIr),
				surfaceSlices = m.surfaceSlices.map(::surfaceSliceToIr),
				glues = m.glues.map(::glueToIr),
				renderRoot = renderGroup(m.renderRoot),
				textures = Textures(
					pages = pages,
					bindings = bindings,
					tilePages = m.atlas.pages.map { PageSize(it.width, it.height) },
					tiles = m.atlas.tiles.map { tile ->
						TextureTile(
							tile.id.raw, tile.name, tile.width, tile.height,
							tile.placement?.let { TilePlacement(it.pageIndex, it.positionX, it.positionY, it.scaleX, it.scaleY, it.rotationDegrees) },
							tile.source?.let { SourceRef(it.sourceId.raw, it.layerKey, it.stableKey) },
							tile.pinned, tile.replaces?.raw,
						)
					},
					uvsAddressPages = m.atlas.storedUvsAddressPages,
					alphaThreshold = m.atlas.composition.alphaThreshold,
					extrude = m.atlas.composition.extrude,
				),
				physics = physics,
				clips = clips,
				authoring = Authoring(
					runtime = m.runtimeTarget.name,
					rendersFromSourceLayers = m.rendersFromSourceLayers,
					sources = m.sources.map { source ->
						SourceFile(
							source.id.raw, source.name, source.path, source.format,
							source.layers.map {
								SourceLayer(
									it.key, it.name, it.groupPath, it.left, it.top, it.width, it.height, it.visible,
									it.present, it.contentHash, it.empty, it.replaced, it.ignored,
								)
							},
							source.contentHash, source.lastModified,
						)
					},
					paths = m.deformPaths.map { path ->
						IrDeformPath(
							path.id, path.drawableId.raw,
							path.points.map { PathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
							path.width, path.hardness, path.closed, path.editLevel,
						)
					},
					vertexGroups = m.vertexGroups.map { g ->
						cachedToIr(g) { IrVertexGroup(it.name, it.drawableId.raw, it.kind.jsonName, Floats.wrap(it.weights)) }
					},
					landmarks = m.landmarks,
				),
			)
		}
		return if (plain) cachedToIr(model, build) else build(model)
	}

	fun fromIr(ir: RigIR): PuppetModel = cachedFromIr(ir) { r ->
		PuppetModel(
			parameters = r.parameters.map(::parameterFromIr),
			parts = r.parts.map(::partFromIr),
			deformers = r.deformers.map(::deformerFromIr),
			drawables = r.meshes.map(::meshFromIr),
			rootChildren = r.rootChildren.map(::orgChild),
			rootPartId = r.rootPart?.let(::PartId),
			glues = r.glues.map(::glueFromIr),
			renderRoot = engineRenderGroup(r.renderRoot),
			parameterLinks = r.parameterLinks.map { ParameterLink(ParameterId(it.horizontal), ParameterId(it.vertical)) },
			parameterTree = r.parameterTree.map(::engineNode),
			canvasWidth = r.canvas.width,
			canvasHeight = r.canvas.height,
			worldOriginX = r.canvas.originX,
			worldOriginY = r.canvas.originY,
			pixelsPerUnit = r.canvas.pixelsPerUnit,
			runtimeTarget = RuntimeTarget.valueOf(r.authoring.runtime),
			rendersFromSourceLayers = r.authoring.rendersFromSourceLayers,
			atlas = PuppetAtlas(
				pages = r.textures.tilePages.map { AtlasPage(it.width, it.height) },
				tiles = r.textures.tiles.map { tile ->
					AtlasTile(
						AtlasTileId(tile.id), tile.name, tile.width, tile.height,
						tile.placement?.let { AtlasPlacement(it.page, it.x, it.y, it.scaleX, it.scaleY, it.rotation) },
						tile.source?.let { SourceLayerRef(ArtSourceId(it.source), it.layer, it.stableKey) },
						tile.pinned, tile.replaces?.let(::AtlasTileId),
					)
				},
				storedUvsAddressPages = r.textures.uvsAddressPages,
				composition = AtlasComposition(r.textures.alphaThreshold, r.textures.extrude),
			),
			sources = r.authoring.sources.map { source ->
				ArtSource(
					ArtSourceId(source.id), source.name, source.path, source.format,
					source.layers.map {
						ArtSourceLayer(
							it.key, it.name, it.groupPath, it.left, it.top, it.width, it.height, it.visible,
							it.present, it.hash, it.empty, it.replaced, it.ignored,
						)
					},
					source.hash, source.lastModified,
				)
			},
			deformPaths = r.authoring.paths.map { path ->
				DeformPath(
					path.id, DrawableId(path.mesh),
					path.points.map { DeformPathPoint(it.a, it.b, it.c, it.wa, it.wb, it.wc, it.corner) },
					path.width, path.hardness, path.closed, path.editLevel,
				)
			},
			vertexGroups = r.authoring.vertexGroups.map { g ->
				cachedFromIr(g) { VertexGroup(it.name, DrawableId(it.mesh), VertexGroupKind.parse(it.kind), it.weights.shared()) }
			},
			bones = r.bones.map(::boneFromIr),
			surfaceSlices = r.surfaceSlices.map(::surfaceSliceFromIr),
			landmarks = r.authoring.landmarks,
		)
	}

	private fun rgb(color: ColorRgb) = Rgb(color.red, color.green, color.blue)
	private fun floats(values: FloatArray) = Floats.wrap(values)

	private fun node(node: ParameterNode): IrParameterNode = when (node) {
		is ParameterNode.Param -> IrParameterNode.Param(node.id.raw)
		is ParameterNode.Group -> IrParameterNode.Group(
			node.id.raw, node.name, node.initiallyOpen, node.children.map(::node),
			when (val label = node.labelColor) {
				ParameterLabelColor.None -> GroupLabel.None
				is ParameterLabelColor.Preset -> GroupLabel.Preset(label.kind.name)
				is ParameterLabelColor.Custom -> GroupLabel.Custom(label.argb)
			},
		)
	}

	private fun child(child: OrgChild): ChildRef = when (child) {
		is OrgChild.Part -> ChildRef.PartRef(child.id.raw)
		is OrgChild.Drawable -> ChildRef.MeshRef(child.id.raw)
	}

	private fun groupMode(mode: PartGroupMode) = when (mode) {
		PartGroupMode.PassThrough -> GroupMode.PASS_THROUGH
		PartGroupMode.Grouped -> GroupMode.GROUPED
		PartGroupMode.Isolated -> GroupMode.ISOLATED
	}

	private fun composite(composite: PartComposite) = Composite(
		colorBlend(composite.blendMode), alphaBlend(composite.alphaBlendMode),
		composite.maskedBy.map { it.raw }, composite.maskedByParts.map { it.raw }, composite.invertMask, composite.opacity,
		rgb(composite.multiplyColor), rgb(composite.screenColor),
	)

	private val colorBlends = mapOf(
		BlendMode.Normal to ColorBlend.NORMAL, BlendMode.AdditivePremultiplied to ColorBlend.ADD_PREMULTIPLIED,
		BlendMode.MultiplyPremultiplied to ColorBlend.MULTIPLY_PREMULTIPLIED, BlendMode.Additive to ColorBlend.ADD,
		BlendMode.AdditiveGlow to ColorBlend.ADD_GLOW, BlendMode.Darken to ColorBlend.DARKEN, BlendMode.Multiply to ColorBlend.MULTIPLY,
		BlendMode.ColorBurn to ColorBlend.COLOR_BURN, BlendMode.LinearBurn to ColorBlend.LINEAR_BURN, BlendMode.Lighten to ColorBlend.LIGHTEN,
		BlendMode.Screen to ColorBlend.SCREEN, BlendMode.ColorDodge to ColorBlend.COLOR_DODGE, BlendMode.Overlay to ColorBlend.OVERLAY,
		BlendMode.SoftLight to ColorBlend.SOFT_LIGHT, BlendMode.HardLight to ColorBlend.HARD_LIGHT, BlendMode.LinearLight to ColorBlend.LINEAR_LIGHT,
		BlendMode.Hue to ColorBlend.HUE, BlendMode.Color to ColorBlend.COLOR,
	)
	private val blendModes = colorBlends.entries.associate { (engine, ir) -> ir to engine }
	private val alphaBlends = mapOf(
		AlphaBlendMode.Over to AlphaBlend.OVER, AlphaBlendMode.Atop to AlphaBlend.ATOP, AlphaBlendMode.Out to AlphaBlend.OUT,
		AlphaBlendMode.Conjoint to AlphaBlend.CONJOINT, AlphaBlendMode.Disjoint to AlphaBlend.DISJOINT,
	)
	private val alphaBlendModes = alphaBlends.entries.associate { (engine, ir) -> ir to engine }

	init {
		check(colorBlends.size == BlendMode.entries.size && blendModes.size == ColorBlend.entries.size) { "Blend mode tables are incomplete" }
		check(alphaBlends.size == AlphaBlendMode.entries.size && alphaBlendModes.size == AlphaBlend.entries.size) { "Alpha blend tables are incomplete" }
	}

	private fun colorBlend(mode: BlendMode) = colorBlends.getValue(mode)
	private fun alphaBlend(mode: AlphaBlendMode) = alphaBlends.getValue(mode)

	private fun <F, G> grid(grid: KeyformGrid<F>, form: (F) -> G): KeyGrid<G> = KeyGrid(
		grid.axes.map { KeyAxis(it.parameterId.raw, floats(it.keys)) },
		grid.cells.map { KeyCell(Ints.wrap(it.coordinate), form(it.form)) },
	)

	private fun channels(grids: ChannelGrids): Channels {
		if (grids.gridsByChannel.isEmpty()) return emptyMap()
		return cachedToIr(grids) { g ->
			g.gridsByChannel.entries.associate { (channel, grid) ->
				Channel.valueOf(channel.name) to channelGridToIr(grid)
			}
		}
	}

	private fun <F : Any, S> binding(binding: BlendShapeBinding<F>, shape: (F) -> S) = BlendBinding(
		binding.parameterId.raw, floats(binding.keys), binding.neutralIndex, binding.forms.map { it?.let(shape) },
		binding.limits.map { limit -> BlendLimit(limit.parameterId.raw, limit.points.map { BlendLimitPoint(it.value, it.weight) }) },
	)

	fun deformerToIr(deformer: Deformer): IrDeformer = cachedToIr(deformer) { d ->
		when (d) {
			is Deformer.Warp -> IrDeformer.Warp(
				d.id.raw, d.name, d.parent?.raw, d.partId?.raw,
				d.rows, d.columns, d.isQuadTransform,
				d.geometryGrid?.let(::warpGridToIr),
				channels(d.channelGrids), d.opacity, rgb(d.multiplyColor), rgb(d.screenColor),
				d.isSelectable, d.isVisible, d.isEnabled,
				d.blendShapes.map(::warpBindingToIr),
			)
			is Deformer.Rotation -> IrDeformer.Rotation(
				d.id.raw, d.name, d.parent?.raw, d.partId?.raw,
				d.baseAngle, d.geometryGrid?.let(::rotationGridToIr),
				channels(d.channelGrids), d.opacity, rgb(d.multiplyColor), rgb(d.screenColor),
				d.flipX, d.flipY, d.isSelectable, d.isVisible, d.isEnabled,
				d.blendShapes.map(::rotationBindingToIr),
				d.handleLength,
			)
		}
	}

	fun meshToIr(drawable: Drawable): Mesh = cachedToIr(drawable) { d ->
		Mesh(
			id = d.id.raw, name = d.name, parent = d.parentDeformerId?.raw,
			blend = colorBlend(d.blendMode), alphaBlend = alphaBlend(d.alphaBlendMode),
			maskedBy = d.maskedBy.map { it.raw }, invertMask = d.invertMask,
			geometry = d.mesh?.let(::drawableMeshToIr),
			offsets = d.geometryGrid?.let(::meshGridToIr),
			channels = channels(d.channelGrids), drawOrder = d.drawOrder, opacity = d.opacity,
			multiply = rgb(d.multiplyColor), screen = rgb(d.screenColor),
			culling = d.culling, visible = d.isVisible, selectable = d.isSelectable,
			textureSource = d.textureSourceId?.raw, page = d.texturePage, tile = d.atlasTileId?.raw,
			shapes = d.blendShapes.map(::meshBindingToIr),
			userData = d.userData,
			influences = d.influences.map(::influenceToIr),
		)
	}

	fun boneToIr(bone: Bone): IrBone = cachedToIr(bone) { b ->
		IrBone(
			id = b.id.raw,
			name = b.name,
			parent = b.parent,
			part = b.partId?.raw,
			restX = b.restX,
			restY = b.restY,
			restAngle = b.restAngle,
			length = b.length,
			pivot = b.geometryGrid?.let(::rotationGridToIr),
			shapes = b.blendShapes.map(::rotationBindingToIr),
			flipX = b.flipX,
			flipY = b.flipY,
			selectable = b.isSelectable,
			visible = b.isVisible,
			enabled = b.isEnabled,
		)
	}

	fun boneFromIr(bone: IrBone): Bone = cachedFromIr(bone) { b ->
		Bone(
			id = BoneId(b.id),
			name = b.name,
			parent = b.parent,
			partId = b.part?.let(::PartId),
			restX = b.restX,
			restY = b.restY,
			restAngle = b.restAngle,
			length = b.length,
			geometryGrid = b.pivot?.let(::rotationGridFromIr),
			blendShapes = b.shapes.map(::rotationBindingFromIr),
			flipX = b.flipX,
			flipY = b.flipY,
			isSelectable = b.selectable,
			isVisible = b.visible,
			isEnabled = b.enabled,
		)
	}

	fun influenceToIr(influence: DeformInfluence): IrDeformInfluence = cachedToIr(influence) { inf ->
		IrDeformInfluence(
			source = when (val s = inf.source) {
				is InfluenceSource.Bone -> IrInfluenceSource.Bone(s.boneId.raw)
				is InfluenceSource.DeformerChain -> IrInfluenceSource.DeformerChain(s.deformerId?.raw)
			},
			weights = floats(inf.weights),
			blendMode = when (inf.blendMode) {
				InfluenceBlendMode.WEIGHTED_SUM -> IrInfluenceBlendMode.WEIGHTED_SUM
				InfluenceBlendMode.SKIN_LBS -> IrInfluenceBlendMode.SKIN_LBS
				InfluenceBlendMode.SKIN_DQS -> IrInfluenceBlendMode.SKIN_DQS
			},
			vertexIndices = if (inf.vertexIndices.isEmpty()) Ints.Empty else Ints.wrap(inf.vertexIndices),
			intensity = inf.intensity,
			intensityChannels = inf.intensityChannels.map(::channelGridToIr),
			intensityModulators = inf.intensityModulators.map { mod ->
				IrIntensityModulator(
					base = mod.base,
					track = mod.track?.let(::channelGridToIr),
					shapes = mod.shapes.map { b -> binding(b) { it } },
				)
			},
			sourceRestPositions = inf.sourceRestPositions?.let(::floats),
			localOffsets = inf.localOffsets?.let(::meshGridToIr),
			localShapes = inf.localShapes.map(::meshBindingToIr),
			id = inf.id,
			groupId = inf.groupId,
			order = inf.order,
		)
	}

	fun influenceFromIr(influence: IrDeformInfluence): DeformInfluence = cachedFromIr(influence) { inf ->
		DeformInfluence(
			source = when (val s = inf.source) {
				is IrInfluenceSource.Bone -> InfluenceSource.Bone(BoneId(s.boneId))
				is IrInfluenceSource.DeformerChain -> InfluenceSource.DeformerChain(s.deformerId?.let(::DeformerId))
			},
			weights = inf.weights.shared(),
			blendMode = when (inf.blendMode) {
				IrInfluenceBlendMode.WEIGHTED_SUM -> InfluenceBlendMode.WEIGHTED_SUM
				IrInfluenceBlendMode.SKIN_LBS -> InfluenceBlendMode.SKIN_LBS
				IrInfluenceBlendMode.SKIN_DQS -> InfluenceBlendMode.SKIN_DQS
			},
			vertexIndices = inf.vertexIndices.shared(),
			intensity = inf.intensity,
			intensityChannels = inf.intensityChannels.map(::channelGridFromIr),
			intensityModulators = inf.intensityModulators.map { mod ->
				IntensityModulator(
					base = mod.base,
					track = mod.track?.let(::channelGridFromIr),
					shapes = mod.shapes.map { b -> binding(b) { it } },
				)
			},
			sourceRestPositions = inf.sourceRestPositions?.shared(),
			localOffsets = inf.localOffsets?.let(::meshGridFromIr),
			localShapes = inf.localShapes.map(::meshBindingFromIr),
			id = inf.id,
			groupId = inf.groupId,
			order = inf.order,
		)
	}

	fun surfaceSliceToIr(slice: SurfaceSlice): IrSurfaceSlice = cachedToIr(slice) { s ->
		IrSurfaceSlice(
			id = s.id.raw,
			name = s.name,
			meshId = s.meshId.raw,
			indices = Ints.wrap(s.indices),
			uvs = s.uvs?.let(::floats),
			part = s.partId?.raw,
			blend = colorBlend(s.blendMode),
			alphaBlend = alphaBlend(s.alphaBlendMode),
			maskedBy = s.maskedBy.map { it.raw },
			invertMask = s.invertMask,
			channels = channels(s.channelGrids),
			drawOrder = s.drawOrder,
			opacity = s.opacity,
			multiply = rgb(s.multiplyColor),
			screen = rgb(s.screenColor),
			culling = s.culling,
			visible = s.isVisible,
			selectable = s.isSelectable,
			textureSource = s.textureSourceId?.raw,
			page = s.texturePage,
			tile = s.atlasTileId?.raw,
			shapes = s.blendShapes.map { b ->
				cachedToIr(b) { binding(it) { f -> PartShape(f.drawOrder, f.opacity, rgb(f.multiplyColor), rgb(f.screenColor)) } }
			},
			userData = s.userData,
		)
	}

	fun surfaceSliceFromIr(slice: IrSurfaceSlice): SurfaceSlice = cachedFromIr(slice) { s ->
		SurfaceSlice(
			id = DrawableId(s.id),
			name = s.name,
			meshId = DrawableId(s.meshId),
			indices = s.indices.shared(),
			uvs = s.uvs?.shared(),
			partId = s.part?.let(::PartId),
			blendMode = blendMode(s.blend),
			alphaBlendMode = alphaBlendMode(s.alphaBlend),
			maskedBy = s.maskedBy.map(::DrawableId),
			invertMask = s.invertMask,
			channelGrids = channelGrids(s.channels),
			drawOrder = s.drawOrder,
			opacity = s.opacity,
			multiplyColor = color(s.multiply),
			screenColor = color(s.screen),
			culling = s.culling,
			isVisible = s.visible,
			isSelectable = s.selectable,
			textureSourceId = s.textureSource?.let(::DrawableId),
			texturePage = s.page,
			atlasTileId = s.tile?.let(::AtlasTileId),
			blendShapes = s.shapes.map { b ->
				cachedFromIr(b) { binding(it) { f -> PartForm(f.drawOrder, f.opacity, color(f.multiply), color(f.screen)) } }
			},
			userData = s.userData,
		)
	}

	private fun renderGroup(group: RenderGroup): IrRenderGroup = IrRenderGroup(
		group.partId?.raw, group.drawOrder,
		group.children.map { child ->
			when (child) {
				is RenderDrawable -> RenderMesh(child.id.raw)
				is RenderGroup -> renderGroup(child)
			}
		},
		channels(group.channelGrids), group.composite?.let(::composite),
	)

	private fun color(rgb: Rgb) = ColorRgb(rgb.red, rgb.green, rgb.blue)

	private fun engineNode(node: IrParameterNode): ParameterNode = when (node) {
		is IrParameterNode.Param -> ParameterNode.Param(ParameterId(node.id))
		is IrParameterNode.Group -> ParameterNode.Group(
			ParameterGroupId(node.id), node.name, node.open, node.children.map(::engineNode),
			when (val label = node.label) {
				GroupLabel.None -> ParameterLabelColor.None
				is GroupLabel.Preset -> ParameterLabelColor.Preset(ParameterLabelColor.Preset.Kind.valueOf(label.name))
				is GroupLabel.Custom -> ParameterLabelColor.Custom(label.argb)
			},
		)
	}

	private fun orgChild(child: ChildRef): OrgChild = when (child) {
		is ChildRef.PartRef -> OrgChild.Part(PartId(child.id))
		is ChildRef.MeshRef -> OrgChild.Drawable(DrawableId(child.id))
	}

	private fun partGroupMode(mode: GroupMode) = when (mode) {
		GroupMode.PASS_THROUGH -> PartGroupMode.PassThrough
		GroupMode.GROUPED -> PartGroupMode.Grouped
		GroupMode.ISOLATED -> PartGroupMode.Isolated
	}

	private fun partComposite(composite: Composite) = PartComposite(
		blendMode(composite.blend), alphaBlendMode(composite.alphaBlend),
		composite.maskedBy.map(::DrawableId), composite.maskedByParts.map(::PartId), composite.invertMask, composite.opacity,
		color(composite.multiply), color(composite.screen),
	)

	private fun blendMode(mode: ColorBlend) = blendModes.getValue(mode)
	private fun alphaBlendMode(mode: AlphaBlend) = alphaBlendModes.getValue(mode)

	private fun <G, F> engineGrid(grid: KeyGrid<G>, form: (G) -> F): KeyformGrid<F> = KeyformGrid(
		grid.axes.map { KeyformAxis(ParameterId(it.parameter), it.keys.shared()) },
		grid.cells.map { KeyformCell(it.coordinate.shared(), form(it.form)) },
	)

	private fun channelGrids(channels: Channels): ChannelGrids {
		if (channels.isEmpty()) return ChannelGrids.Empty
		return cachedFromIr(channels) { c ->
			ChannelGrids(c.entries.associate { (channel, grid) ->
				FormChannel.valueOf(channel.name) to channelGridFromIr(grid)
			})
		}
	}

	private fun <S, F : Any> binding(binding: BlendBinding<S>, form: (S & Any) -> F) = BlendShapeBinding(
		ParameterId(binding.parameter), binding.keys.shared(), binding.neutralIndex, binding.shapes.map { it?.let(form) },
		binding.limits.map { limit -> BlendWeightLimit(ParameterId(limit.parameter), limit.points.map { BlendWeightLimitPoint(it.value, it.weight) }) },
	)

	fun rotationFromIr(rotation: IrDeformer.Rotation): Deformer.Rotation = deformerFromIr(rotation) as Deformer.Rotation

	fun deformerFromIr(deformer: IrDeformer): Deformer = cachedFromIr(deformer) { d ->
		when (d) {
			is IrDeformer.Warp -> Deformer.Warp(
				DeformerId(d.id), d.name, d.parent?.let(::DeformerId),
				d.part?.let(::PartId), d.rows, d.columns, d.bilinear,
				d.lattice?.let(::warpGridFromIr),
				channelGrids(d.channels), d.opacity, color(d.multiply), color(d.screen),
				d.selectable, d.visible, d.enabled,
				d.shapes.map(::warpBindingFromIr),
			)
			is IrDeformer.Rotation -> Deformer.Rotation(
				DeformerId(d.id), d.name, d.parent?.let(::DeformerId),
				d.part?.let(::PartId), d.baseAngle,
				d.pivot?.let(::rotationGridFromIr),
				channelGrids(d.channels), d.opacity, color(d.multiply), color(d.screen),
				d.flipX, d.flipY, d.selectable, d.visible, d.enabled,
				d.shapes.map(::rotationBindingFromIr),
				d.handleLength,
			)
		}
	}

	fun meshFromIr(mesh: Mesh): Drawable = cachedFromIr(mesh) { m ->
		Drawable(
			id = DrawableId(m.id), name = m.name, parentDeformerId = m.parent?.let(::DeformerId),
			blendMode = blendMode(m.blend), maskedBy = m.maskedBy.map(::DrawableId),
			mesh = m.geometry?.let(::drawableMeshFromIr),
			geometryGrid = m.offsets?.let(::meshGridFromIr),
			channelGrids = channelGrids(m.channels), drawOrder = m.drawOrder, opacity = m.opacity,
			multiplyColor = color(m.multiply), screenColor = color(m.screen), invertMask = m.invertMask,
			alphaBlendMode = alphaBlendMode(m.alphaBlend), culling = m.culling, isVisible = m.visible,
			isSelectable = m.selectable, textureSourceId = m.textureSource?.let(::DrawableId), texturePage = m.page,
			atlasTileId = m.tile?.let(::AtlasTileId),
			blendShapes = m.shapes.map(::meshBindingFromIr),
			userData = m.userData,
			influences = m.influences.map(::influenceFromIr),
		)
	}

	private fun engineRenderGroup(group: IrRenderGroup): RenderGroup = RenderGroup(
		group.part?.let(::PartId), group.drawOrder,
		group.children.map { child ->
			when (child) {
				is RenderMesh -> RenderDrawable(DrawableId(child.id))
				is IrRenderGroup -> engineRenderGroup(child)
			}
		},
		channelGrids(group.channels), group.composite?.let(::partComposite),
	)
}
