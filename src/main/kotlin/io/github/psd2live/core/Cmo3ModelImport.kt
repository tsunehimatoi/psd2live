package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.document.art.*
import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.targets.cubism.cmo3.Cmo3AtlasIngest
import io.github.psd2live.targets.cubism.cmo3.Cmo3Conversion
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.cmo3AtlasIngest
import io.github.psd2live.targets.cubism.cmo3.cmo3AtlasPages
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.*
import io.github.psd2live.targets.cubism.cmo3.format.model.type.GVector2
import io.github.psd2live.rig.model.*
import java.util.Base64
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import io.github.psd2live.core.legacy.RigMeshActivation
import io.github.psd2live.core.legacy.RigGenerationTextures

enum class Cmo3ImportMode { REPLACE, NEW }

/** The embedded baseline is shared by history, project persistence, preview rebuilds and export. */
internal object Cmo3ModelImport {
    /**
     * [config] with the generation an imported model switches off for itself switched back to the defaults: what a
     * new source - a PSD, an artwork, a Layout project - starts from when the open project is an imported model.
     */
    fun generationRestored(config: PipelineConfig): PipelineConfig {
        if (config.rigEdits.importedCmo3 == null) return config
        val defaults = PipelineConfig()
        return config.copy(mouthOutlineEnabled = defaults.mouthOutlineEnabled, generateDeformers = defaults.generateDeformers,
            seeThroughBrows = defaults.seeThroughBrows, seeThroughEyes = defaults.seeThroughEyes,
            physicsFrontHair = defaults.physicsFrontHair, physicsBackHair = defaults.physicsBackHair, physicsEyeJelly = defaults.physicsEyeJelly,
            generatePhysics = defaults.generatePhysics, motionBasic = defaults.motionBasic, motionIdle = defaults.motionIdle,
            motionBlink = defaults.motionBlink, motionNod = defaults.motionNod, motionShake = defaults.motionShake,
            motionSkeleton = defaults.motionSkeleton, runtimeTarget = defaults.runtimeTarget)
    }

    /**
     * A read model. [densityByDrawableId] is the page texels per canvas unit (x, y) each drawable's art holds,
     * from its model-image affine and its packing; drawables without one, or at most one texel per unit, are absent.
     */
    data class Document(val puppet: PuppetModel, val atlas: PackedAtlas, val pages: Map<String, Int>,
                        val physics: List<RigPhysicsEdit>, val fps: Int?,
                        val densityByDrawableId: Map<String, Pair<Float, Float>> = emptyMap())
    private class CachedDoc(
        val keyRef: java.lang.ref.WeakReference<String>,
        val length: Int,
        val headSample: Int,
        val tailSample: Int,
        val docRef: java.lang.ref.SoftReference<Document>,
    )

    private const val MAX_DECODE_CACHE = 16
    private val decodeCache = ArrayDeque<CachedDoc>()

    private fun sampleHead(s: String): Int {
        val n = minOf(s.length, 64)
        var h = 0
        for (i in 0 until n) h = 31 * h + s[i].code
        return h
    }

    private fun sampleTail(s: String): Int {
        val start = maxOf(0, s.length - 64)
        var h = 0
        for (i in start until s.length) h = 31 * h + s[i].code
        return h
    }

    private fun cacheDecoded(encoded: String, doc: Document) {
        val entry = CachedDoc(
            java.lang.ref.WeakReference(encoded),
            encoded.length,
            sampleHead(encoded),
            sampleTail(encoded),
            java.lang.ref.SoftReference(doc),
        )
        synchronized(decodeCache) {
            val it = decodeCache.iterator()
            while (it.hasNext()) {
                val cur = it.next()
                val k = cur.keyRef.get()
                if (k == null || cur.docRef.get() == null || k === encoded) it.remove()
            }
            decodeCache.addFirst(entry)
            while (decodeCache.size > MAX_DECODE_CACHE) decodeCache.removeLast()
        }
    }

    fun decode(encoded: String): Document {
        val len = encoded.length
        val hs = sampleHead(encoded)
        val ts = sampleTail(encoded)
        synchronized(decodeCache) {
            val it = decodeCache.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val k = entry.keyRef.get()
                val d = entry.docRef.get()
                if (k == null || d == null) {
                    it.remove()
                    continue
                }
                if (k === encoded || (entry.length == len && entry.headSample == hs && entry.tailSample == ts && k == encoded)) {
                    return d
                }
            }
        }
        return read(Base64.getDecoder().decode(encoded)).also { cacheDecoded(encoded, it) }
    }

    fun read(bytes: ByteArray): Document {
        val model = Cmo3.read(bytes)
        val root = model.root as? CModelSource ?: error("Invalid CMO3 model root")
        val puppet = RigIrMapper.fromIr(Cmo3Import.fromModelSource(root))
        val textures = cmo3AtlasPages(root, model::extractLayerPng)
        val pages = textures.pageBytes.map(AtlasPage::fromEncodedPng)
        val set = root.physicsSettingsSourceSet as? CPhysicsSettingsSourceSet
        val parameters = Cmo3Import.elementsOf((root.parameterSourceSet as? CParameterSourceSet)?._sources)
            .filterIsInstance<CParameterSource>().associate { Cmo3Import.uuidOf(it.guid) to Cmo3Import.idStrOf(it.id) }
        fun parameter(guid: Any?): String = parameters[Cmo3Import.uuidOf(guid)] ?: error("CMO3 physics references an unknown parameter")
        fun type(value: Any?) = when (value) {
            CPhysicsSourceType.SRC_TO_X -> PhysicsSourceType.X
            CPhysicsSourceType.SRC_TO_Y -> PhysicsSourceType.Y
            else -> PhysicsSourceType.ANGLE
        }
        val settings = Cmo3Import.elementsOf(set?._sourceCubismPhysics).filterIsInstance<CPhysicsSettingsSource>()
        val ids = uniqueIds(settings.map { Cmo3Import.idStrOf(it.id) ?: error("CMO3 physics ID missing") })
        val physics = settings.mapIndexed { index, s ->
            RigPhysicsEdit(
                ids[index], s.name.orEmpty().ifBlank { ids[index] },
                Cmo3Import.elementsOf(s.inputs).filterIsInstance<CPhysicsInput>().map { PhysicsInput(parameter(it.source), it.weight, type(it.type), it.isReverse) },
                Cmo3Import.elementsOf(s.outputs).filterIsInstance<CPhysicsOutput>().map {
                    val outType = type(it.type)
                    val scale = when (outType) {
                        PhysicsSourceType.X -> (it.translationScale as? GVector2)?.x ?: 0f
                        PhysicsSourceType.Y -> (it.translationScale as? GVector2)?.y ?: 0f
                        PhysicsSourceType.ANGLE -> it.angleScale
                    }
                    PhysicsOutput(parameter(it.destination), it.vertexIndex, scale, it.weight, outType, it.isReverse)
                },
                Cmo3Import.elementsOf(s.vertices).filterIsInstance<CPhysicsVertex>().drop(1).map {
                    PhysicsSegment(it.radius, it.mobility, it.delay, it.acceleration)
                },
                PhysicsNormalization(s.normalizedPositionValueMin, s.normalizedPositionDefaultValue, s.normalizedPositionValueMax,
                    s.normalizedAngleValueMin, s.normalizedAngleDefaultValue, s.normalizedAngleValueMax),
            )
        }
        return Document(puppet, PackedAtlas(pages, emptyMap()), textures.atlasIndexByDrawableId, physics, set?.settingFPS,
            textureDensities(cmo3AtlasIngest(root)))
    }

    /**
     * [ids] with every repeat after the first renamed `<id>_2`, `_3`, ... past each ID the file holds: Cubism Editor
     * saves settings that share an ID, and the edit overlay keys physics by ID. Read from the file alone, so every
     * read of the same file names them the same.
     */
    internal fun uniqueIds(ids: List<String>): List<String> {
        val used = ids.toHashSet()
        val seen = HashSet<String>()
        return ids.map { id ->
            if (seen.add(id)) id
            else generateSequence(2) { it + 1 }.map { "${id}_$it" }.first { it !in used }.also { used += it }
        }
    }

    /**
     * Page texels per canvas unit of each drawable's art: the packing scale (page texels per art pixel) over the
     * model-image scale (canvas units per art pixel). Art authored at canvas resolution and packed at 1 - every
     * file written before layers kept their resolution - is 1 and left out, as is art packed below it, so such
     * files import exactly as before; only denser art is listed.
     */
    private fun textureDensities(ingest: Cmo3AtlasIngest): Map<String, Pair<Float, Float>> {
        val tiles = ingest.textures.tiles.associateBy { it.id }
        return ingest.tileIdByDrawableId.mapNotNull { (drawableId, tileId) ->
            val units = ingest.canvasUnitsPerTilePixel(tileId) ?: return@mapNotNull null
            val placement = tiles[tileId]?.placement
            if (placement != null && placement.rotation != 0f) return@mapNotNull null
            val x = (placement?.scaleX ?: 1f) / units.first; val y = (placement?.scaleY ?: 1f) / units.second
            if (!x.isFinite() || !y.isFinite() || (x <= 1f + DENSITY_EPSILON && y <= 1f + DENSITY_EPSILON)) return@mapNotNull null
            drawableId to (x.coerceAtLeast(1f) to y.coerceAtLeast(1f))
        }.toMap()
    }

    private const val DENSITY_EPSILON = 1e-3f

    fun prepare(bytes: ByteArray, mode: Cmo3ImportMode, current: RigPreviewModel?, config: PipelineConfig): Pair<SourceArt, PipelineConfig> {
        val incoming = read(bytes)
        val replace = mode == Cmo3ImportMode.REPLACE && current != null
        val layerIds = if (replace) current!!.rig.layerIdByDrawableId.toMutableMap() else mutableMapOf()
        val used = layerIds.values.toMutableSet()
        for (d in incoming.puppet.drawables) if (d.id.raw !in layerIds) {
            var id = d.id.raw
            while (id in used) id += "_cmo3"
            layerIds[d.id.raw] = id
            used += id
        }
        val document = if (replace) {
            val old = current!!
            val offset = old.atlas.pages.size
            val model = merge(restMeshesToCanvasSpaceRig(old.rig.puppet), incoming.puppet)
            val pages = old.atlas.pages + incoming.atlas.pages
            val incomingIds = incoming.puppet.drawables.mapTo(HashSet()) { it.id.raw }
            val bindings = (old.rig.pageByDrawableId - incomingIds) + incoming.pages.mapValues { it.value + offset }
            val converted = Cmo3Conversion.freshCmo3(RigIrMapper.toIr(model.copy(atlas = PuppetAtlas.Empty, sources = emptyList(),
                drawables = model.drawables.map { it.copy(atlasTileId = null, texturePage = bindings[it.id.raw] ?: -1) })),
                pages.map { Cmo3Conversion.AtlasPage(it.png, it.width, it.height) }, bindings,
                "Imported model", System.currentTimeMillis(), 0)
            Cmo3.write(converted.model)
        } else bytes
        val baseline = Base64.getEncoder().encodeToString(document)
        val decoded = if (!replace) {
            cacheDecoded(baseline, incoming)
            incoming
        } else {
            decode(baseline)
        }
        val importedLayers = layers(incoming, layerIds)
        val layers = if (replace) mergeById(current!!.analysis.source.layers, importedLayers) { it.id } else importedLayers
        val source = object : SourceArt {
            override val widthPx = decoded.puppet.canvasWidth.toInt().coerceAtLeast(1)
            override val heightPx = decoded.puppet.canvasHeight.toInt().coerceAtLeast(1)
            override val layers = layers
            override val groups = if (replace) current!!.analysis.source.groups else emptyList()
        }
        val oldPhysics = when {
            !replace -> emptyList()
            current.config.rigEdits.modifierStack != null -> PhysicsCatalog.groups(current)
            else -> PhysicsCatalog.groups(current.analysis, config,
                current.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }, current.rig.puppet)
        }
        val physics = mergeById(oldPhysics.map { it.setting }, incoming.physics) { it.id }
        val overlay = RigEditOverlay(
            importedCmo3 = baseline, importedLayerIds = layerIds,
            skeleton = if (replace) config.rigEdits.skeleton else SkeletonSpec.Disabled,
            physicsEdits = physics,
            disabledPhysicsIds = oldPhysics.filter { !it.enabled }.mapTo(HashSet()) { it.id } - incoming.physics.map { it.id }.toSet(),
            physicsOrder = physics.map { it.id },
            physicsFps = incoming.fps ?: if (incoming.physics.isNotEmpty()) RigEditOverlay.UNLIMITED_FPS
                else if (replace) config.rigEdits.physicsFps else RigEditOverlay.DEFAULT_PHYSICS_FPS,
            motionClips = if (replace) config.rigEdits.motionClips else emptyList(),
            motionSources = if (replace) config.rigEdits.motionSources else emptyMap(),
            motionPresets = if (replace) config.rigEdits.motionPresets else emptyMap(),
            // Expressions and the pose name parameters and parts by ID, as the replacement keeps them. An imported model
            // has no standard expressions, so a generated rig's are kept as the document's own.
            expressions = if (!replace) null else config.rigEdits.expressions
                ?: if (config.rigEdits.importedCmo3 != null) null else ModelExpressions.standardFor(current!!.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }),
            pose = if (replace) config.rigEdits.pose else null,
            swingEdits = if (replace) config.rigEdits.swingEdits else emptyList(),
            simEdits = if (replace) config.rigEdits.simEdits else emptyList(),
            // A replacement keeps the mesh IDs, and with them the hit areas set up on them.
            hitAreas = if (replace) config.rigEdits.hitAreas else emptyList(),
            authoringJournal = if (replace) current!!.rig.puppet.vertexGroups.filter { g ->
                incoming.puppet.drawables.none { it.id == g.drawableId }
            }.map(VertexGroupJournal::encode) else emptyList(),
        )
        return source to config.copy(rigEdits = overlay, runtimeTarget = decoded.puppet.runtimeTarget,
            mouthOutlineEnabled = false, generateDeformers = false, meshOnly = false,
            seeThroughBrows = false, seeThroughEyes = false,
            physicsFrontHair = false, physicsBackHair = false, physicsEyeJelly = false,
            generatePhysics = if (replace) config.generatePhysics else true,
            motionBasic = if (replace) config.motionBasic else false,
            motionIdle = if (replace) config.motionIdle else false, motionBlink = if (replace) config.motionBlink else false,
            motionNod = if (replace) config.motionNod else false, motionShake = if (replace) config.motionShake else false,
            motionSkeleton = if (replace) config.motionSkeleton else false,
            layerOverrides = if (replace) config.layerOverrides - importedLayers.map { it.id.raw }.toSet() else emptyMap(),
            layerVisibility = if (replace) config.layerVisibility - importedLayers.map { it.id.raw }.toSet() else emptyMap(),
            deletedLayerIds = if (replace) config.deletedLayerIds - importedLayers.map { it.id.raw }.toSet() else emptySet(),
            parentOverrides = emptyMap(), drawOrderOverrides = emptyMap(),
            meshOverrides = if (replace) config.meshOverrides - importedLayers.map { it.id.raw }.toSet() else emptyMap(),
            textureOverrides = emptyMap(),
            atlasArrangement = null)
    }

    internal fun <T, K> mergeById(old: List<T>, incoming: List<T>, id: (T) -> K): List<T> {
        val replacements = incoming.associateBy(id)
        val oldIds = old.mapTo(HashSet(), id)
        return old.map { replacements[id(it)] ?: it } + incoming.filter { id(it) !in oldIds }
    }

    internal fun merge(old: PuppetModel, incoming: PuppetModel): PuppetModel {
        val incomingChildren = (incoming.rootChildren + incoming.parts.flatMap { it.children }).toSet()
        val incomingPartIds = incoming.parts.mapTo(HashSet()) { it.id }
        val oldParts = old.parts.map { p ->
            p.copy(children = p.children.filter { it !in incomingChildren })
        }
        // A replaced folder retains children absent from the import, while imported children move to their authored parent.
        val parts = mergeById(oldParts, incoming.parts.map { p ->
            p.copy(children = p.children + oldParts.firstOrNull { it.id == p.id }?.children.orEmpty())
        }) { it.id }
        val parameterIds = incoming.parameters.mapTo(HashSet()) { it.id }
        fun groups(tree: List<ParameterNode>): List<ParameterNode.Group> = tree.filterIsInstance<ParameterNode.Group>()
            .flatMap { listOf(it) + groups(it.children) }
        val oldGroups = groups(old.parameterTree).associateBy { it.id }
        val replacedGroups = groups(incoming.parameterTree).mapTo(HashSet()) { it.id }
        fun retainedNodes(tree: List<ParameterNode>): List<ParameterNode> = tree.mapNotNull { node -> when (node) {
            is ParameterNode.Param -> node.takeIf { it.id !in parameterIds }
            is ParameterNode.Group -> node.takeIf { it.id !in replacedGroups }?.copy(children = retainedNodes(node.children))
        } }
        fun importedNodes(tree: List<ParameterNode>): List<ParameterNode> = tree.map { node -> when (node) {
            is ParameterNode.Param -> node
            is ParameterNode.Group -> node.copy(children = importedNodes(node.children) + retainedNodes(oldGroups[node.id]?.children.orEmpty()))
        } }
        val oldTree = old.parameterTree.ifEmpty { old.parameters.map { ParameterNode.Param(it.id) } }
        val newTree = incoming.parameterTree.ifEmpty { incoming.parameters.map { ParameterNode.Param(it.id) } }
        return incoming.copy(
            parameters = mergeById(old.parameters, incoming.parameters) { it.id },
            parts = parts, deformers = mergeById(old.deformers, incoming.deformers) { it.id },
            drawables = mergeById(old.drawables, incoming.drawables) { it.id },
            rootChildren = incoming.rootChildren + old.rootChildren.filter { child ->
                child !in incomingChildren && !(child is OrgChild.Part && child.id in incomingPartIds)
            },
            glues = mergeById(old.glues, incoming.glues) { it.id?.let { id -> "id:$id" } ?: "pair:${it.meshA.raw}|${it.meshB.raw}" },
            parameterLinks = old.parameterLinks.filter { it.horizontal !in parameterIds && it.vertical !in parameterIds } + incoming.parameterLinks,
            parameterTree = importedNodes(newTree) + retainedNodes(oldTree),
            deformPaths = mergeById(old.deformPaths, incoming.deformPaths) { it.id },
            vertexGroups = old.vertexGroups,
        ).withDerivedRenderRoot()
    }

    fun analysis(source: SourceArt, config: PipelineConfig): PipelineAnalysis {
        val layers = source.layers.filter { it.id.raw !in config.deletedLayerIds }.map { CharacterAnalyzer.classify(it, config) }
        val box = Bounds(0f, 0f, source.widthPx.toFloat(), source.heightPx.toFloat())
        val anchors = if (layers.any { it.opaquePixels > 0 }) CharacterAnalyzer.anchorsFor(layers)
            else RigAnchors(box, box, box, box.centerX, box.centerY, box.centerX, box.bottom, box.centerY, box.bottom)
        return PipelineAnalysis.lazyPreview(source, layers, anchors, source.warnings) { PreviewRenderer.composite(source) }
    }

    /** Imported atlas coordinates address image pages, whereas source partitions address canvas art.
     * Resolve through the immutable import triangle's UVs until that drawable has a canvas art tile. */
    fun textureCanvas(preview: RigPreviewModel, drawable: Drawable, puppet: PuppetModel = preview.rig.puppet): FloatArray {
        val mesh = requireNotNull(drawable.mesh)
        val tile = drawable.atlasTileId?.let { id -> puppet.atlas.tiles.singleOrNull { it.id == id } }
        if (preview.config.rigEdits.importedCmo3 == null || tile?.source?.sourceId?.raw == PAINT_SOURCE_ID)
            return RasterMeshJournal.TextureCoordinates(puppet, drawable).toCanvas(mesh.uvs)
        val doc = decode(requireNotNull(preview.config.rigEdits.importedCmo3))
        val original = doc.puppet.drawables.firstOrNull { it.id == drawable.id }?.mesh
            ?: preview.rig.layerIdByDrawableId[drawable.id.raw]?.let { layerId ->
                preview.config.rigEdits.importedLayerIds.entries.firstOrNull { it.value == layerId }?.key
                    ?.let { origId -> doc.puppet.drawables.firstOrNull { it.id.raw == origId }?.mesh }
            }
            ?: return mesh.positions.copyOf()
        return canvasFromImportedMesh(mesh, original)
    }

    /** Projects [mesh]'s UVs onto canvas positions through the original imported [original] mesh. */
    internal fun canvasFromImportedMesh(mesh: DrawableMesh, original: DrawableMesh): FloatArray {
        if (mesh.uvs.contentEquals(original.uvs)) return original.positions.copyOf()
        if (original.indices.size < 3 || original.uvs.size < 6) return mesh.positions.copyOf()
        return FloatArray(mesh.uvs.size).also { canvas ->
            for (vertex in 0 until mesh.vertexCount) {
                val bound = DeformPathTools.bind(original.uvs, original.indices, mesh.uvs[vertex * 2], mesh.uvs[vertex * 2 + 1])
                for (axis in 0..1) canvas[vertex * 2 + axis] = original.positions[bound.a * 2 + axis] * bound.wa +
                    original.positions[bound.b * 2 + axis] * bound.wb + original.positions[bound.c * 2 + axis] * bound.wc
            }
        }
    }

    const val PAINT_SOURCE_ID = "cmo3-painted-art"

    /**
     * Layers of an imported CMO3 that participate in full atlas packing (shared by [baseRig] and `atlas_pack` so
     * arranged layouts and built atlases always agree on the exact same tile set). Active meshed drawables and any
     * layer with non-zero alpha retain `opaquePixels >= 1` so faint art is never dropped and transparent meshes do not
     * sample neighboring tiles; empty-mesh transparent placeholders stay at `opaquePixels = 0`.
     */
    internal fun packableLayers(source: SourceArt, config: PipelineConfig): List<ClassifiedLayer> {
        val doc = decode(requireNotNull(config.rigEdits.importedCmo3))
        val ids = config.rigEdits.importedLayerIds
        val baseline = (config.generationSource ?: source).layers.associateBy { it.id.raw }
        val frozenConfig = MeshGenerationBaseline.restore(config)
        val frozenLayers = MouthLipLayers.prepare(analysis(source, frozenConfig), frozenConfig).layers
        val live = MouthLipLayers.prepare(analysis(source, config), config)
        val inventory = (frozenLayers + RigGenerationTextures.layers(source, config) + live.layers)
            .associateBy { it.source.id.raw }.values.toList()
        val partitionCoverage = RigGenerationSource.partitionCoverage(config.rigEdits)
        val createdCoverage = RigGenerationSource.createdCoverage(config.rigEdits)
        val depthFronts = DepthSplit.frontLayerIds(config.rigEdits)
        val meshedLayerIds = HashSet<String>().apply {
            for (d in doc.puppet.drawables) {
                val layerId = ids[d.id.raw] ?: continue
                if (layerId in config.deletedLayerIds) continue
                val mesh = d.mesh
                if (mesh != null && mesh.indices.size >= 3) add(layerId)
            }
            addAll(partitionCoverage.keys)
            addAll(createdCoverage.keys)
            addAll(depthFronts)
        }
        return inventory.map { layer ->
            val id = layer.source.id.raw
            val coverage = baseline[id]?.bounds ?: partitionCoverage[id] ?: createdCoverage[id]
            val covered = coverage?.let { RigGenerationSource.padded(layer.source, it) } ?: layer.source
            val raster = covered.textureLayer.raster
            val keep = raster.width > 0 && raster.height > 0 &&
                (layer.opaquePixels > 0 || id in meshedLayerIds || !raster.isFullyTransparent())
            layer.copy(source = covered, opaquePixels = if (keep) layer.opaquePixels.coerceAtLeast(1) else 0)
        }
    }

    /** Canvas-space preparation is temporary; unrelated imported texture addresses stay durable. */
    fun paintingPreview(pipeline: PSD2LivePipeline, source: SourceArt, config: PipelineConfig): RigPreviewModel {
        val analysis = analysis(source, config)
        val (atlas, base) = baseRig(source, config, normalizeAllTextures = true)
        val rig = base.withRigEdits(config.rigEdits, config.layerVisibility, config.drawOrderOverrides)
        val bundle = pipeline.buildRuntimeBundle("psd2live-preview", analysis, atlas, rig, config).first
        return RigPreviewModel(analysis, atlas, rig, config, bundle, PreviewRigSources.of(base))
    }

    /**
     * The imported model's rig over a texture atlas packed from its current layers, as any project packs its own: the
     * imported model is not written back as it came, so every edit of its pixels or atlas layout reaches the atlas and
     * the exports. Without explicit atlas settings or [normalizeAllTextures], unchanged layers keep the imported pages.
     */
    fun baseRig(source: SourceArt, config: PipelineConfig, normalizeAllTextures: Boolean = false,
                previousAtlas: PackedAtlas? = null): Pair<PackedAtlas, BuiltRig> {
        val doc = decode(requireNotNull(config.rigEdits.importedCmo3))
        val ids = config.rigEdits.importedLayerIds
        val layers = source.layers.associateBy { it.id.raw }
        val puppet = doc.puppet.copy(runtimeTarget = config.runtimeTarget,
            drawables = doc.puppet.drawables.filter { ids[it.id.raw] !in config.deletedLayerIds }.map { d ->
                val visible = ids[d.id.raw]?.let { config.layerVisibility[it] ?: layers[it]?.visible }
                if (visible == null) d else d.copy(isVisible = visible)
            })
        val bounds = puppet.drawables.mapNotNull { d -> d.mesh?.positions?.takeIf { it.isNotEmpty() }?.let { d.id.raw to bounds(it) } }.toMap()
        val rig = BuiltRig(puppet, doc.pages, bounds, ids, source.widthPx / 2f, source.heightPx / 2f,
            source.widthPx / 2f, source.heightPx / 2f, emptyList())
        val repackAll = normalizeAllTextures ||
            config.atlasArrangement != null ||
            config.atlasBudget != null ||
            config.textureOverrides.isNotEmpty()
        (config.generationSource ?: source.takeIf { repackAll })?.let { original ->
            val analysisLayers = if (repackAll) {
                packableLayers(source, config)
            } else {
                val baseline = original.layers.associateBy { it.id.raw }
                val migrated = config.rigEdits.authoringJournal.mapNotNullTo(HashSet()) { record ->
                    when (record["op"]?.jsonPrimitive?.content) {
                        RasterMeshJournal.OP -> record["id"]?.jsonPrimitive?.content?.let(ids::get)
                        RigMeshActivation.OP -> record["layer_id"]?.jsonPrimitive?.content
                        else -> null
                    }
                }
                val frozenConfig = MeshGenerationBaseline.restore(config)
                val frozenLayers = MouthLipLayers.prepare(analysis(source, frozenConfig), frozenConfig).layers
                val live = MouthLipLayers.prepare(analysis(source, config), config)
                val inventory = (frozenLayers + RigGenerationTextures.layers(source, config) + live.layers)
                    .associateBy { it.source.id.raw }.values.toList()
                val partitionCoverage = RigGenerationSource.partitionCoverage(config.rigEdits)
                inventory.map { layer ->
                    val coverage = baseline[layer.source.id.raw]?.bounds ?: partitionCoverage[layer.source.id.raw]
                    val covered = coverage?.let { RigGenerationSource.padded(layer.source, it) } ?: layer.source
                    layer.copy(source = covered, opaquePixels = layer.opaquePixels.coerceAtLeast(1))
                }.filter { layer ->
                    val current = layers[layer.source.id.raw] ?: layer.source
                    val old = baseline[current.id.raw]
                    current.id.raw in migrated || old == null || current.bounds != old.bounds ||
                        current.raster.width != old.raster.width || current.raster.height != old.raster.height ||
                        !current.raster.rgba.contentEquals(old.raster.rgba)
                }
            }
            if (analysisLayers.none { it.opaquePixels > 0 && it.source.raster.width > 0 && it.source.raster.height > 0 }) {
                return doc.atlas to rig
            }
            val analysis = analysis(source, config).copy(layers = analysisLayers)
            val atlas = AtlasLayout.pack(analysis.layers, config, previous = previousAtlas.takeIf { repackAll })
            val packedLayers = analysis.layers.associateBy { it.source.id.raw }
            val offset = if (repackAll) 0 else doc.atlas.pages.size
            val pages = if (repackAll) LinkedHashMap() else doc.pages.toMutableMap()
            for ((drawableId, layerId) in ids) atlas.placementByLayerId[layerId]?.let { pages[drawableId] = it.page + offset }
            val drawables = puppet.drawables.map { drawable ->
                val id = ids[drawable.id.raw]
                val layer = id?.let(packedLayers::get)
                val placement = id?.let(atlas.placementByLayerId::get)
                if (id == null || layer == null || placement == null) {
                    return@map if (!repackAll) drawable else {
                        val fallbackPage = if (atlas.pages.isNotEmpty()) 0 else -1
                        if (fallbackPage >= 0) pages[drawable.id.raw] = fallbackPage
                        drawable.copy(texturePage = fallbackPage, atlasTileId = null)
                    }
                }
                val mesh = drawable.mesh ?: return@map drawable.copy(texturePage = placement.page + offset,
                    atlasTileId = PuppetSourceAtlas.tileIdFor(id, PAINT_SOURCE_ID)).also {
                    pages[drawable.id.raw] = placement.page + offset
                }
                val page = atlas.pages[placement.page]
                val uvs = LayerTexture.packed(LayerSpace.of(layer.source.textureLayer), placement, page.width, page.height).toUvs(mesh.positions)
                pages[drawable.id.raw] = placement.page + offset
                drawable.copy(mesh = DrawableMesh(mesh.positions, uvs, mesh.indices),
                    texturePage = placement.page + offset, atlasTileId = PuppetSourceAtlas.tileIdFor(id, PAINT_SOURCE_ID))
            }
            val (paintAtlas, paintSources) = PuppetSourceAtlas.build(analysis, atlas, sourceIdRaw = PAINT_SOURCE_ID)
            val puppetAtlas = if (repackAll) paintAtlas else puppet.atlas.copy(
                pages = puppet.atlas.pages + paintAtlas.pages,
                tiles = puppet.atlas.tiles.map { tile ->
                    if (puppet.atlas.storedUvsAddressPages) tile else tile.copy(placement = null)
                } + paintAtlas.tiles.map { tile ->
                    tile.copy(placement = tile.placement?.let { it.copy(pageIndex = it.pageIndex + puppet.atlas.pages.size) })
                }, storedUvsAddressPages = true)
            val sources = if (repackAll) paintSources else puppet.sources + paintSources
            val packed = if (repackAll) atlas else PackedAtlas(doc.atlas.pages + atlas.pages,
                atlas.placementByLayerId.mapValues { (_, placement) -> placement.copy(page = placement.page + offset) })
            return packed to rig.copy(puppet = puppet.copy(drawables = drawables, atlas = puppetAtlas, sources = sources), pageByDrawableId = pages)
        }
        return doc.atlas to rig
    }

    private fun bounds(points: FloatArray): Bounds {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < points.size) {
            val x = points[i]
            val y = points[i + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            i += 2
        }
        return Bounds(minX, minY, maxX, maxY)
    }

    internal fun layers(doc: Document, ids: Map<String, String>): List<SourceLayer> {
        val drawables = doc.puppet.drawables
        if (drawables.isEmpty()) return emptyList()
        // Group drawables by atlas page so each page is decoded at most once and released
        // immediately after its layers are rasterized (peak heap stays at 1 decoded page).
        val byPage = LinkedHashMap<Int, ArrayList<Int>>()
        for (index in drawables.indices) {
            val pageIdx = doc.pages[drawables[index].id.raw]?.takeIf { it in doc.atlas.pages.indices } ?: -1
            byPage.getOrPut(pageIdx) { ArrayList() }.add(index)
        }
        val result = arrayOfNulls<SourceLayer>(drawables.size)
        for ((pageIdx, drawableIndices) in byPage) {
            val pageEntry = if (pageIdx >= 0) doc.atlas.pages[pageIdx] else null
            val needsPixels = pageEntry != null && drawableIndices.any { idx ->
                val mesh = drawables[idx].mesh
                mesh != null && mesh.positions.isNotEmpty() && mesh.indices.size >= 3
            }
            val pageRgba = if (needsPixels) decodeAtlasPageRgba(pageEntry!!) else null
            val pageWidth = pageEntry?.width ?: 0
            val pageHeight = pageEntry?.height ?: 0
            for (index in drawableIndices) {
                val d = drawables[index]
                val canvas = d.mesh?.positions?.takeIf { it.isNotEmpty() }
                val rawBounds = canvas?.let(::bounds)
                val b = if (rawBounds != null && rawBounds.left.isFinite() && rawBounds.top.isFinite() &&
                    rawBounds.right.isFinite() && rawBounds.bottom.isFinite()
                ) rawBounds else Bounds(0f, 0f, 1f, 1f)
                val leftLong = floor(b.left.toDouble()).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong() - 1L)
                val topLong = floor(b.top.toDouble()).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong() - 1L)
                val rightLong = ceil(b.right.toDouble()).toLong().coerceIn(leftLong + 1L, Int.MAX_VALUE.toLong())
                val bottomLong = ceil(b.bottom.toDouble()).toLong().coerceIn(topLong + 1L, Int.MAX_VALUE.toLong())
                val left = leftLong.toInt()
                val top = topLong.toInt()
                val boundsWidth = (rightLong - leftLong).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                val boundsHeight = (bottomLong - topLong).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                val mesh = d.mesh
                val maxUvSpan = uvMaxTexelSpan(mesh?.uvs, pageWidth, pageHeight)
                // Art denser than the canvas keeps its texels; stretched swatches stay bounded to their atlas texels
                // and every layer stays within LayerSizeBudget.MAX_PIXELS.
                val (width, height) = rasterSize(boundsWidth, boundsHeight, doc.densityByDrawableId[d.id.raw], maxUvSpan)
                val rgba = ByteArray(width * height * 4)
                if (pageRgba != null && mesh != null && canvas != null && mesh.indices.size >= 3 && pageWidth > 0 && pageHeight > 0) {
                    // Reconstruct the rest artwork through the mesh, including rotated atlas materials.
                    // Cropping the UV bounding box would also bring neighboring packed art into the layer.
                    rasterizeMesh(
                        rgba = rgba,
                        width = width,
                        height = height,
                        boundsWidth = boundsWidth,
                        boundsHeight = boundsHeight,
                        left = left,
                        top = top,
                        xy = canvas,
                        uv = mesh.uvs,
                        indices = mesh.indices,
                        pageRgba = pageRgba,
                        pageWidth = pageWidth,
                        pageHeight = pageHeight,
                    )
                }
                result[index] = object : SourceLayer {
                    override val id = LayerId(ids.getValue(d.id.raw))
                    override val name = d.name
                    override val groupPath = ""
                    override val order = index
                    override val visible = d.isVisible
                    override val bounds = LayerBounds(left, top, boundsWidth, boundsHeight)
                    override val opacity = d.opacity
                    override val clipped = false
                    override val blend = LayerBlend.Normal
                    override val raster = LayerRaster(width, height, rgba)
                }
            }
        }
        return List(drawables.size) { result[it]!! }
    }

    /**
     * Decodes [page] directly to straight-alpha RGBA8888 without materializing or retaining a
     * `BufferedImage` on [AtlasPage]. Falls back to [PngCodec.read] for non-8-bit, interlaced,
     * palette, grayscale, or tRNS PNGs.
     */
    private fun decodeAtlasPageRgba(page: AtlasPage): ByteArray {
        if (page.hasDecodedImage) {
            val img = page.image
            val w = img.width
            val h = img.height
            val raster = img.raster
            val rawIntData = (raster.dataBuffer as? DataBufferInt)?.data
            val directArgb = img.type == java.awt.image.BufferedImage.TYPE_INT_ARGB &&
                rawIntData != null &&
                raster.dataBuffer.offset == 0 &&
                raster.sampleModelTranslateX == 0 &&
                raster.sampleModelTranslateY == 0 &&
                rawIntData.size == w * h
            val pixels = if (directArgb) {
                rawIntData!!
            } else {
                IntArray(w * h).also { img.getRGB(0, 0, w, h, it, 0, w) }
            }
            val out = ByteArray(pixels.size * 4)
            var dst = 0
            for (i in pixels.indices) {
                val c = pixels[i]
                out[dst] = (c ushr 16).toByte()
                out[dst + 1] = (c ushr 8).toByte()
                out[dst + 2] = c.toByte()
                out[dst + 3] = (c ushr 24).toByte()
                dst += 4
            }
            return out
        }
        val png = page.png
        return decodePngToRgbaFast(png, page.width, page.height) ?: PngCodec.read(png).rgba
    }

    private val PNG_SIG = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    /**
     * Streaming 8-bit non-interlaced RGB/RGBA PNG decoder that inflates and unfilters directly into
     * the destination RGBA buffer (zero intermediate full-image copies). Ignores ancillary chunks
     * other than `tRNS` to match [PngCodec.read]. Returns null to fall back to [PngCodec.read].
     */
    private fun decodePngToRgbaFast(png: ByteArray, expectedWidth: Int, expectedHeight: Int): ByteArray? {
        if (png.size < 33) return null
        for (i in 0 until 8) if (png[i] != PNG_SIG[i]) return null
        val buffer = ByteBuffer.wrap(png)
        buffer.position(8)
        var width = 0
        var height = 0
        var channels = 0
        val idatOffsets = ArrayList<Int>()
        val idatLengths = ArrayList<Int>()
        var first = true
        while (true) {
            if (buffer.remaining() < 12) return null
            val length = buffer.int
            if (length < 0 || length > buffer.remaining() - 8) return null
            val typePos = buffer.position()
            val data = typePos + 4
            buffer.position(data + length + 4)
            val b0 = png[typePos]
            val b1 = png[typePos + 1]
            val b2 = png[typePos + 2]
            val b3 = png[typePos + 3]
            if (first) {
                if (length != 13 || b0 != 'I'.code.toByte() || b1 != 'H'.code.toByte() ||
                    b2 != 'D'.code.toByte() || b3 != 'R'.code.toByte()
                ) return null
                first = false
                val header = ByteBuffer.wrap(png, data, 13)
                width = header.int
                height = header.int
                val depth = png[data + 8].toInt() and 0xFF
                val colour = png[data + 9].toInt() and 0xFF
                val compression = png[data + 10].toInt() and 0xFF
                val filter = png[data + 11].toInt() and 0xFF
                val interlace = png[data + 12].toInt() and 0xFF
                if (depth != 8 || compression != 0 || filter != 0 || interlace != 0) return null
                channels = when (colour) {
                    6 -> 4
                    2 -> 3
                    else -> return null
                }
                if (width != expectedWidth || height != expectedHeight || width <= 0 || height <= 0) return null
                if (width.toLong() * height * 4L > Int.MAX_VALUE) return null
                continue
            }
            when {
                b0 == 'I'.code.toByte() && b1 == 'D'.code.toByte() && b2 == 'A'.code.toByte() && b3 == 'T'.code.toByte() -> {
                    idatOffsets.add(data)
                    idatLengths.add(length)
                }
                b0 == 'I'.code.toByte() && b1 == 'E'.code.toByte() && b2 == 'N'.code.toByte() && b3 == 'D'.code.toByte() ->
                    break
                b0 == 't'.code.toByte() && b1 == 'R'.code.toByte() && b2 == 'N'.code.toByte() && b3 == 'S'.code.toByte() ->
                    return null
                (b0.toInt() and 0x20) != 0 -> {} // Ancillary chunk (gAMA, cHRM, iCCP, sRGB, pHYs, tEXt, etc.)
                else -> return null // Unknown critical chunk
            }
        }
        if (idatOffsets.isEmpty()) return null
        return if (channels == 4) {
            inflateRgbaInPlace(png, idatOffsets, idatLengths, width, height)
        } else {
            inflateRgbToRgba(png, idatOffsets, idatLengths, width, height)
        }
    }

    private fun inflateRgbaInPlace(
        png: ByteArray,
        idatOffsets: List<Int>,
        idatLengths: List<Int>,
        width: Int,
        height: Int,
    ): ByteArray? {
        val stride = width * 4
        val out = ByteArray(stride * height)
        val chunkBuf = ByteArray(65_536)
        var bufPos = 0
        var bufEnd = 0
        var idatIndex = 0
        val inflater = Inflater()
        try {
            fun refill(): Boolean {
                bufPos = 0
                bufEnd = 0
                while (bufEnd == 0) {
                    val n = inflater.inflate(chunkBuf, 0, chunkBuf.size)
                    if (n > 0) {
                        bufEnd = n
                        return true
                    }
                    if (inflater.finished() || inflater.needsDictionary()) return false
                    if (inflater.needsInput()) {
                        if (idatIndex == idatOffsets.size) return false
                        inflater.setInput(png, idatOffsets[idatIndex], idatLengths[idatIndex])
                        idatIndex++
                    }
                }
                return true
            }
            for (y in 0 until height) {
                if (bufPos >= bufEnd && !refill()) return null
                val filterType = chunkBuf[bufPos++].toInt() and 0xFF
                val rowStart = y * stride
                var filled = 0
                while (filled < stride) {
                    if (bufPos >= bufEnd && !refill()) return null
                    val take = minOf(stride - filled, bufEnd - bufPos)
                    System.arraycopy(chunkBuf, bufPos, out, rowStart + filled, take)
                    bufPos += take
                    filled += take
                }
                if (!unfilterInPlace(out, rowStart, stride, 4, filterType, hasPrev = y > 0)) return null
            }
            return out
        } catch (_: DataFormatException) {
            return null
        } finally {
            inflater.end()
        }
    }

    private fun inflateRgbToRgba(
        png: ByteArray,
        idatOffsets: List<Int>,
        idatLengths: List<Int>,
        width: Int,
        height: Int,
    ): ByteArray? {
        val rgbStride = width * 3
        val out = ByteArray(width * height * 4)
        var row = ByteArray(rgbStride)
        var prev = ByteArray(rgbStride)
        val chunkBuf = ByteArray(65_536)
        var bufPos = 0
        var bufEnd = 0
        var idatIndex = 0
        val inflater = Inflater()
        try {
            fun refill(): Boolean {
                bufPos = 0
                bufEnd = 0
                while (bufEnd == 0) {
                    val n = inflater.inflate(chunkBuf, 0, chunkBuf.size)
                    if (n > 0) {
                        bufEnd = n
                        return true
                    }
                    if (inflater.finished() || inflater.needsDictionary()) return false
                    if (inflater.needsInput()) {
                        if (idatIndex == idatOffsets.size) return false
                        inflater.setInput(png, idatOffsets[idatIndex], idatLengths[idatIndex])
                        idatIndex++
                    }
                }
                return true
            }
            for (y in 0 until height) {
                if (bufPos >= bufEnd && !refill()) return null
                val filterType = chunkBuf[bufPos++].toInt() and 0xFF
                var filled = 0
                while (filled < rgbStride) {
                    if (bufPos >= bufEnd && !refill()) return null
                    val take = minOf(rgbStride - filled, bufEnd - bufPos)
                    System.arraycopy(chunkBuf, bufPos, row, filled, take)
                    bufPos += take
                    filled += take
                }
                if (!unfilterRow(row, prev, rgbStride, 3, filterType, hasPrev = y > 0)) return null
                var o = y * width * 4
                var s = 0
                for (x in 0 until width) {
                    out[o] = row[s]
                    out[o + 1] = row[s + 1]
                    out[o + 2] = row[s + 2]
                    out[o + 3] = (-1).toByte()
                    o += 4
                    s += 3
                }
                val swap = prev
                prev = row
                row = swap
            }
            return out
        } catch (_: DataFormatException) {
            return null
        } finally {
            inflater.end()
        }
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val da = b - c
        val db = a - c
        val dc = da + db
        val ma = da shr 31; val pa = (da xor ma) - ma
        val mb = db shr 31; val pb = (db xor mb) - mb
        val mc = dc shr 31; val pc = (dc xor mc) - mc
        val mA = ((pa - pb - 1) and (pa - pc - 1)) shr 31
        val mB = (pb - pc - 1) shr 31
        val bc = (b and mB) or (c and mB.inv())
        return (a and mA) or (bc and mA.inv())
    }

    internal fun unfilterInPlace(
        buf: ByteArray,
        rowStart: Int,
        stride: Int,
        bpp: Int,
        filterType: Int,
        hasPrev: Boolean,
    ): Boolean {
        if (bpp == 4 && stride >= 4 && (stride and 3) == 0) {
            return unfilterRgbaInPlaceFast(buf, rowStart, stride, filterType, hasPrev)
        }
        val rowEnd = rowStart + stride
        when (filterType) {
            0 -> {}
            1 -> {
                for (i in rowStart + bpp until rowEnd) {
                    buf[i] = (buf[i] + buf[i - bpp]).toByte()
                }
            }
            2 -> {
                if (hasPrev) {
                    val prevStart = rowStart - stride
                    for (i in 0 until stride) {
                        buf[rowStart + i] = (buf[rowStart + i] + buf[prevStart + i]).toByte()
                    }
                }
            }
            3 -> {
                if (hasPrev) {
                    val prevStart = rowStart - stride
                    val firstEnd = minOf(bpp, stride)
                    for (i in 0 until firstEnd) {
                        buf[rowStart + i] = (buf[rowStart + i] + ((buf[prevStart + i].toInt() and 0xFF) ushr 1)).toByte()
                    }
                    for (i in bpp until stride) {
                        val a = buf[rowStart + i - bpp].toInt() and 0xFF
                        val b = buf[prevStart + i].toInt() and 0xFF
                        buf[rowStart + i] = (buf[rowStart + i] + ((a + b) ushr 1)).toByte()
                    }
                } else {
                    for (i in rowStart + bpp until rowEnd) {
                        buf[i] = (buf[i] + ((buf[i - bpp].toInt() and 0xFF) ushr 1)).toByte()
                    }
                }
            }
            4 -> {
                if (hasPrev) {
                    val prevStart = rowStart - stride
                    val firstEnd = minOf(bpp, stride)
                    for (i in 0 until firstEnd) {
                        buf[rowStart + i] = (buf[rowStart + i] + buf[prevStart + i]).toByte()
                    }
                    for (i in bpp until stride) {
                        val a = buf[rowStart + i - bpp].toInt() and 0xFF
                        val b = buf[prevStart + i].toInt() and 0xFF
                        val c = buf[prevStart + i - bpp].toInt() and 0xFF
                        buf[rowStart + i] = (buf[rowStart + i] + paethPredictor(a, b, c)).toByte()
                    }
                } else {
                    for (i in rowStart + bpp until rowEnd) {
                        buf[i] = (buf[i] + buf[i - bpp]).toByte()
                    }
                }
            }
            else -> return false
        }
        return true
    }

    private fun unfilterRgbaInPlaceFast(
        buf: ByteArray,
        rowStart: Int,
        stride: Int,
        filterType: Int,
        hasPrev: Boolean,
    ): Boolean {
        val rowEnd = rowStart + stride
        when (filterType) {
            0 -> {}
            1 -> {
                var a0 = buf[rowStart].toInt()
                var a1 = buf[rowStart + 1].toInt()
                var a2 = buf[rowStart + 2].toInt()
                var a3 = buf[rowStart + 3].toInt()
                var pos = rowStart + 4
                while (pos < rowEnd) {
                    a0 += buf[pos].toInt(); buf[pos] = a0.toByte()
                    a1 += buf[pos + 1].toInt(); buf[pos + 1] = a1.toByte()
                    a2 += buf[pos + 2].toInt(); buf[pos + 2] = a2.toByte()
                    a3 += buf[pos + 3].toInt(); buf[pos + 3] = a3.toByte()
                    pos += 4
                }
            }
            2 -> {
                if (hasPrev) {
                    val prevStart = rowStart - stride
                    for (i in 0 until stride) {
                        buf[rowStart + i] = (buf[rowStart + i] + buf[prevStart + i]).toByte()
                    }
                }
            }
            3 -> {
                if (hasPrev) {
                    var prev = rowStart - stride
                    var a0 = (buf[rowStart].toInt() + ((buf[prev].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart] = a0.toByte()
                    var a1 = (buf[rowStart + 1].toInt() + ((buf[prev + 1].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart + 1] = a1.toByte()
                    var a2 = (buf[rowStart + 2].toInt() + ((buf[prev + 2].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart + 2] = a2.toByte()
                    var a3 = (buf[rowStart + 3].toInt() + ((buf[prev + 3].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart + 3] = a3.toByte()
                    var pos = rowStart + 4
                    prev += 4
                    while (pos < rowEnd) {
                        a0 = (buf[pos].toInt() + ((a0 + (buf[prev].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos] = a0.toByte()
                        a1 = (buf[pos + 1].toInt() + ((a1 + (buf[prev + 1].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos + 1] = a1.toByte()
                        a2 = (buf[pos + 2].toInt() + ((a2 + (buf[prev + 2].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos + 2] = a2.toByte()
                        a3 = (buf[pos + 3].toInt() + ((a3 + (buf[prev + 3].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos + 3] = a3.toByte()
                        pos += 4
                        prev += 4
                    }
                } else {
                    var a0 = buf[rowStart].toInt() and 0xFF
                    var a1 = buf[rowStart + 1].toInt() and 0xFF
                    var a2 = buf[rowStart + 2].toInt() and 0xFF
                    var a3 = buf[rowStart + 3].toInt() and 0xFF
                    var pos = rowStart + 4
                    while (pos < rowEnd) {
                        a0 = (buf[pos].toInt() + (a0 ushr 1)) and 0xFF; buf[pos] = a0.toByte()
                        a1 = (buf[pos + 1].toInt() + (a1 ushr 1)) and 0xFF; buf[pos + 1] = a1.toByte()
                        a2 = (buf[pos + 2].toInt() + (a2 ushr 1)) and 0xFF; buf[pos + 2] = a2.toByte()
                        a3 = (buf[pos + 3].toInt() + (a3 ushr 1)) and 0xFF; buf[pos + 3] = a3.toByte()
                        pos += 4
                    }
                }
            }
            4 -> {
                if (hasPrev) {
                    var prev = rowStart - stride
                    var c0 = buf[prev].toInt() and 0xFF
                    var c1 = buf[prev + 1].toInt() and 0xFF
                    var c2 = buf[prev + 2].toInt() and 0xFF
                    var c3 = buf[prev + 3].toInt() and 0xFF
                    var a0 = (buf[rowStart].toInt() + c0) and 0xFF; buf[rowStart] = a0.toByte()
                    var a1 = (buf[rowStart + 1].toInt() + c1) and 0xFF; buf[rowStart + 1] = a1.toByte()
                    var a2 = (buf[rowStart + 2].toInt() + c2) and 0xFF; buf[rowStart + 2] = a2.toByte()
                    var a3 = (buf[rowStart + 3].toInt() + c3) and 0xFF; buf[rowStart + 3] = a3.toByte()
                    var pos = rowStart + 4
                    prev += 4
                    while (pos < rowEnd) {
                        val b0 = buf[prev].toInt() and 0xFF
                        val b1 = buf[prev + 1].toInt() and 0xFF
                        val b2 = buf[prev + 2].toInt() and 0xFF
                        val b3 = buf[prev + 3].toInt() and 0xFF
                        a0 = (buf[pos].toInt() + paethPredictor(a0, b0, c0)) and 0xFF; buf[pos] = a0.toByte(); c0 = b0
                        a1 = (buf[pos + 1].toInt() + paethPredictor(a1, b1, c1)) and 0xFF; buf[pos + 1] = a1.toByte(); c1 = b1
                        a2 = (buf[pos + 2].toInt() + paethPredictor(a2, b2, c2)) and 0xFF; buf[pos + 2] = a2.toByte(); c2 = b2
                        a3 = (buf[pos + 3].toInt() + paethPredictor(a3, b3, c3)) and 0xFF; buf[pos + 3] = a3.toByte(); c3 = b3
                        pos += 4
                        prev += 4
                    }
                } else {
                    // Row 0 Paeth (b = 0, c = 0) reduces identically to Sub.
                    var a0 = buf[rowStart].toInt()
                    var a1 = buf[rowStart + 1].toInt()
                    var a2 = buf[rowStart + 2].toInt()
                    var a3 = buf[rowStart + 3].toInt()
                    var pos = rowStart + 4
                    while (pos < rowEnd) {
                        a0 += buf[pos].toInt(); buf[pos] = a0.toByte()
                        a1 += buf[pos + 1].toInt(); buf[pos + 1] = a1.toByte()
                        a2 += buf[pos + 2].toInt(); buf[pos + 2] = a2.toByte()
                        a3 += buf[pos + 3].toInt(); buf[pos + 3] = a3.toByte()
                        pos += 4
                    }
                }
            }
            else -> return false
        }
        return true
    }

    internal fun unfilterRow(
        row: ByteArray,
        prev: ByteArray,
        stride: Int,
        bpp: Int,
        filterType: Int,
        hasPrev: Boolean,
    ): Boolean {
        if (bpp == 3 && stride >= 3 && stride % 3 == 0) {
            return unfilterRgbRowFast(row, prev, stride, filterType, hasPrev)
        }
        when (filterType) {
            0 -> {}
            1 -> for (i in bpp until stride) row[i] = (row[i] + row[i - bpp]).toByte()
            2 -> if (hasPrev) for (i in 0 until stride) row[i] = (row[i] + prev[i]).toByte()
            3 -> {
                if (hasPrev) {
                    val firstEnd = minOf(bpp, stride)
                    for (i in 0 until firstEnd) row[i] = (row[i] + ((prev[i].toInt() and 0xFF) ushr 1)).toByte()
                    for (i in bpp until stride) {
                        val a = row[i - bpp].toInt() and 0xFF
                        val b = prev[i].toInt() and 0xFF
                        row[i] = (row[i] + ((a + b) ushr 1)).toByte()
                    }
                } else {
                    for (i in bpp until stride) row[i] = (row[i] + ((row[i - bpp].toInt() and 0xFF) ushr 1)).toByte()
                }
            }
            4 -> {
                if (hasPrev) {
                    val firstEnd = minOf(bpp, stride)
                    for (i in 0 until firstEnd) row[i] = (row[i] + prev[i]).toByte()
                    for (i in bpp until stride) {
                        val a = row[i - bpp].toInt() and 0xFF
                        val b = prev[i].toInt() and 0xFF
                        val c = prev[i - bpp].toInt() and 0xFF
                        row[i] = (row[i] + paethPredictor(a, b, c)).toByte()
                    }
                } else {
                    for (i in bpp until stride) row[i] = (row[i] + row[i - bpp]).toByte()
                }
            }
            else -> return false
        }
        return true
    }

    private fun unfilterRgbRowFast(
        row: ByteArray,
        prev: ByteArray,
        stride: Int,
        filterType: Int,
        hasPrev: Boolean,
    ): Boolean {
        when (filterType) {
            0 -> {}
            1 -> {
                var a0 = row[0].toInt()
                var a1 = row[1].toInt()
                var a2 = row[2].toInt()
                var i = 3
                while (i < stride) {
                    a0 += row[i].toInt(); row[i] = a0.toByte()
                    a1 += row[i + 1].toInt(); row[i + 1] = a1.toByte()
                    a2 += row[i + 2].toInt(); row[i + 2] = a2.toByte()
                    i += 3
                }
            }
            2 -> if (hasPrev) {
                for (i in 0 until stride) row[i] = (row[i] + prev[i]).toByte()
            }
            3 -> {
                if (hasPrev) {
                    var a0 = (row[0].toInt() + ((prev[0].toInt() and 0xFF) ushr 1)) and 0xFF; row[0] = a0.toByte()
                    var a1 = (row[1].toInt() + ((prev[1].toInt() and 0xFF) ushr 1)) and 0xFF; row[1] = a1.toByte()
                    var a2 = (row[2].toInt() + ((prev[2].toInt() and 0xFF) ushr 1)) and 0xFF; row[2] = a2.toByte()
                    var i = 3
                    while (i < stride) {
                        a0 = (row[i].toInt() + ((a0 + (prev[i].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i] = a0.toByte()
                        a1 = (row[i + 1].toInt() + ((a1 + (prev[i + 1].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i + 1] = a1.toByte()
                        a2 = (row[i + 2].toInt() + ((a2 + (prev[i + 2].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i + 2] = a2.toByte()
                        i += 3
                    }
                } else {
                    var a0 = row[0].toInt() and 0xFF
                    var a1 = row[1].toInt() and 0xFF
                    var a2 = row[2].toInt() and 0xFF
                    var i = 3
                    while (i < stride) {
                        a0 = (row[i].toInt() + (a0 ushr 1)) and 0xFF; row[i] = a0.toByte()
                        a1 = (row[i + 1].toInt() + (a1 ushr 1)) and 0xFF; row[i + 1] = a1.toByte()
                        a2 = (row[i + 2].toInt() + (a2 ushr 1)) and 0xFF; row[i + 2] = a2.toByte()
                        i += 3
                    }
                }
            }
            4 -> {
                if (hasPrev) {
                    var c0 = prev[0].toInt() and 0xFF
                    var c1 = prev[1].toInt() and 0xFF
                    var c2 = prev[2].toInt() and 0xFF
                    var a0 = (row[0].toInt() + c0) and 0xFF; row[0] = a0.toByte()
                    var a1 = (row[1].toInt() + c1) and 0xFF; row[1] = a1.toByte()
                    var a2 = (row[2].toInt() + c2) and 0xFF; row[2] = a2.toByte()
                    var i = 3
                    while (i < stride) {
                        val b0 = prev[i].toInt() and 0xFF
                        val b1 = prev[i + 1].toInt() and 0xFF
                        val b2 = prev[i + 2].toInt() and 0xFF
                        a0 = (row[i].toInt() + paethPredictor(a0, b0, c0)) and 0xFF; row[i] = a0.toByte(); c0 = b0
                        a1 = (row[i + 1].toInt() + paethPredictor(a1, b1, c1)) and 0xFF; row[i + 1] = a1.toByte(); c1 = b1
                        a2 = (row[i + 2].toInt() + paethPredictor(a2, b2, c2)) and 0xFF; row[i + 2] = a2.toByte(); c2 = b2
                        i += 3
                    }
                } else {
                    var a0 = row[0].toInt()
                    var a1 = row[1].toInt()
                    var a2 = row[2].toInt()
                    var i = 3
                    while (i < stride) {
                        a0 += row[i].toInt(); row[i] = a0.toByte()
                        a1 += row[i + 1].toInt(); row[i + 1] = a1.toByte()
                        a2 += row[i + 2].toInt(); row[i + 2] = a2.toByte()
                        i += 3
                    }
                }
            }
            else -> return false
        }
        return true
    }

    /**
     * Pure-Kotlin scanline triangle rasterizer with top-left fill rule (crack-free shared edges)
     * and premultiplied-alpha bilinear texture sampling. Allocates zero temporary objects.
     */
    private fun rasterizeMesh(
        rgba: ByteArray,
        width: Int,
        height: Int,
        boundsWidth: Int,
        boundsHeight: Int,
        left: Int,
        top: Int,
        xy: FloatArray,
        uv: FloatArray,
        indices: IntArray,
        pageRgba: ByteArray,
        pageWidth: Int,
        pageHeight: Int,
    ) {
        val scaleX = width.toDouble() / boundsWidth.toDouble()
        val scaleY = height.toDouble() / boundsHeight.toDouble()
        val pageWf = pageWidth.toDouble()
        val pageHf = pageHeight.toDouble()
        val maxTexX = pageWidth - 1
        val maxTexY = pageHeight - 1
        val pageStride = pageWidth * 4
        val dstStride = width * 4
        val widthD = width.toDouble()
        val heightD = height.toDouble()
        val vertexLimit = minOf(xy.size, uv.size)
        val triEnd = indices.size - 2
        var t = 0
        while (t < triEnd) {
            val a = indices[t] * 2
            val c = indices[t + 1] * 2
            val e = indices[t + 2] * 2
            t += 3
            if (a < 0 || c < 0 || e < 0 || a + 1 >= vertexLimit || c + 1 >= vertexLimit || e + 1 >= vertexLimit) continue

            val x0 = (xy[a].toDouble() - left) * scaleX
            val y0 = (xy[a + 1].toDouble() - top) * scaleY
            var x1 = (xy[c].toDouble() - left) * scaleX
            var y1 = (xy[c + 1].toDouble() - top) * scaleY
            var x2 = (xy[e].toDouble() - left) * scaleX
            var y2 = (xy[e + 1].toDouble() - top) * scaleY

            val u0 = uv[a].toDouble() * pageWf
            val v0 = uv[a + 1].toDouble() * pageHf
            var u1 = uv[c].toDouble() * pageWf
            var v1 = uv[c + 1].toDouble() * pageHf
            var u2 = uv[e].toDouble() * pageWf
            var v2 = uv[e + 1].toDouble() * pageHf

            if (!(x0 + y0 + x1 + y1 + x2 + y2 + u0 + v0 + u1 + v1 + u2 + v2).isFinite()) continue

            var det = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)
            if (abs(det) < 1e-10) continue
            if (det < 0.0) {
                var tmp = x1; x1 = x2; x2 = tmp
                tmp = y1; y1 = y2; y2 = tmp
                tmp = u1; u1 = u2; u2 = tmp
                tmp = v1; v1 = v2; v2 = tmp
                det = -det
            }

            val yMin = minOf(y0, minOf(y1, y2))
            val yMax = maxOf(y0, maxOf(y1, y2))
            if (yMax <= 0.5 || yMin >= heightD + 0.5) continue
            val pyStart = if (yMin <= 0.5) 0 else ceil(yMin - 0.5).toInt()
            val pyEnd = if (yMax >= heightD + 0.5) height - 1 else ceil(yMax - 0.5).toInt() - 1
            if (pyStart > pyEnd) continue

            val invDet = 1.0 / det
            val dx1 = x1 - x0
            val dy1 = y1 - y0
            val dx2 = x2 - x0
            val dy2 = y2 - y0
            val du1 = u1 - u0
            val dv1 = v1 - v0
            val du2 = u2 - u0
            val dv2 = v2 - v0
            val dudx = (du1 * dy2 - du2 * dy1) * invDet
            val dudy = (du2 * dx1 - du1 * dx2) * invDet
            val dvdx = (dv1 * dy2 - dv2 * dy1) * invDet
            val dvdy = (dv2 * dx1 - dv1 * dx2) * invDet

            // Canonical upper-to-lower edge slopes so shared edges evaluate bit-identically in adjacent triangles.
            // kind: 0 = horizontal, 1 = left edge (goes up, ay > by), -1 = right edge (goes down, ay < by).
            val e0Kind: Int; val e0TopX: Double; val e0TopY: Double; val e0Slope: Double; val e0TopHoriz: Boolean
            if (abs(y0 - y1) < 1e-12) {
                e0Kind = 0; e0TopX = 0.0; e0TopY = y0; e0Slope = 0.0; e0TopHoriz = x1 > x0
            } else if (y0 > y1) {
                e0Kind = 1; e0TopX = x1; e0TopY = y1; e0Slope = (x0 - x1) / (y0 - y1); e0TopHoriz = false
            } else {
                e0Kind = -1; e0TopX = x0; e0TopY = y0; e0Slope = (x1 - x0) / (y1 - y0); e0TopHoriz = false
            }

            val e1Kind: Int; val e1TopX: Double; val e1TopY: Double; val e1Slope: Double; val e1TopHoriz: Boolean
            if (abs(y1 - y2) < 1e-12) {
                e1Kind = 0; e1TopX = 0.0; e1TopY = y1; e1Slope = 0.0; e1TopHoriz = x2 > x1
            } else if (y1 > y2) {
                e1Kind = 1; e1TopX = x2; e1TopY = y2; e1Slope = (x1 - x2) / (y1 - y2); e1TopHoriz = false
            } else {
                e1Kind = -1; e1TopX = x1; e1TopY = y1; e1Slope = (x2 - x1) / (y2 - y1); e1TopHoriz = false
            }

            val e2Kind: Int; val e2TopX: Double; val e2TopY: Double; val e2Slope: Double; val e2TopHoriz: Boolean
            if (abs(y2 - y0) < 1e-12) {
                e2Kind = 0; e2TopX = 0.0; e2TopY = y2; e2Slope = 0.0; e2TopHoriz = x0 > x2
            } else if (y2 > y0) {
                e2Kind = 1; e2TopX = x0; e2TopY = y0; e2Slope = (x2 - x0) / (y2 - y0); e2TopHoriz = false
            } else {
                e2Kind = -1; e2TopX = x2; e2TopY = y2; e2Slope = (x0 - x2) / (y0 - y2); e2TopHoriz = false
            }

            for (py in pyStart..pyEnd) {
                val y = py + 0.5
                var pxMin = 0
                var pxMax = width - 1

                when (e0Kind) {
                    0 -> if (if (e0TopHoriz) y < e0TopY else y >= e0TopY) continue
                    1 -> {
                        val xe = e0TopX + (y - e0TopY) * e0Slope
                        if (xe > widthD) continue
                        if (xe > 0.0) {
                            val v = ceil(xe - 0.5).toInt()
                            if (v > pxMin) pxMin = v
                        }
                    }
                    else -> {
                        val xe = e0TopX + (y - e0TopY) * e0Slope
                        if (xe <= 0.0) continue
                        if (xe < widthD) {
                            val v = ceil(xe - 0.5).toInt() - 1
                            if (v < pxMax) pxMax = v
                        }
                    }
                }

                when (e1Kind) {
                    0 -> if (if (e1TopHoriz) y < e1TopY else y >= e1TopY) continue
                    1 -> {
                        val xe = e1TopX + (y - e1TopY) * e1Slope
                        if (xe > widthD) continue
                        if (xe > 0.0) {
                            val v = ceil(xe - 0.5).toInt()
                            if (v > pxMin) pxMin = v
                        }
                    }
                    else -> {
                        val xe = e1TopX + (y - e1TopY) * e1Slope
                        if (xe <= 0.0) continue
                        if (xe < widthD) {
                            val v = ceil(xe - 0.5).toInt() - 1
                            if (v < pxMax) pxMax = v
                        }
                    }
                }

                when (e2Kind) {
                    0 -> if (if (e2TopHoriz) y < e2TopY else y >= e2TopY) continue
                    1 -> {
                        val xe = e2TopX + (y - e2TopY) * e2Slope
                        if (xe > widthD) continue
                        if (xe > 0.0) {
                            val v = ceil(xe - 0.5).toInt()
                            if (v > pxMin) pxMin = v
                        }
                    }
                    else -> {
                        val xe = e2TopX + (y - e2TopY) * e2Slope
                        if (xe <= 0.0) continue
                        if (xe < widthD) {
                            val v = ceil(xe - 0.5).toInt() - 1
                            if (v < pxMax) pxMax = v
                        }
                    }
                }

                if (pxMin > pxMax) continue

                val rx = (pxMin + 0.5) - x0
                val ry = y - y0
                var u = u0 + rx * dudx + ry * dudy
                var v = v0 + rx * dvdx + ry * dvdy
                var dst = py * dstStride + pxMin * 4

                for (px in pxMin..pxMax) {
                    if (u >= -1e-4 && u <= pageWf + 1e-4 && v >= -1e-4 && v <= pageHf + 1e-4) {
                        val tx = u - 0.5
                        val ty = v - 0.5
                        var ix0 = floor(tx).toInt()
                        var iy0 = floor(ty).toInt()
                        var wx = ((tx - ix0) * 256.0 + 0.5).toInt()
                        var wy = ((ty - iy0) * 256.0 + 0.5).toInt()
                        if (wx >= 256) { ix0++; wx = 0 }
                        if (wy >= 256) { iy0++; wy = 0 }

                        val sr: Int
                        val sg: Int
                        val sb: Int
                        val sa: Int
                        if (wx == 0 && wy == 0) {
                            val cx = if (ix0 < 0) 0 else if (ix0 > maxTexX) maxTexX else ix0
                            val cy = if (iy0 < 0) 0 else if (iy0 > maxTexY) maxTexY else iy0
                            val src = cy * pageStride + cx * 4
                            sa = pageRgba[src + 3].toInt() and 0xFF
                            if (sa == 0) {
                                u += dudx; v += dvdx; dst += 4
                                continue
                            }
                            sr = pageRgba[src].toInt() and 0xFF
                            sg = pageRgba[src + 1].toInt() and 0xFF
                            sb = pageRgba[src + 2].toInt() and 0xFF
                        } else {
                            val cx0 = if (ix0 < 0) 0 else if (ix0 > maxTexX) maxTexX else ix0
                            val cx1 = if (ix0 + 1 < 0) 0 else if (ix0 + 1 > maxTexX) maxTexX else ix0 + 1
                            val cy0 = if (iy0 < 0) 0 else if (iy0 > maxTexY) maxTexY else iy0
                            val cy1 = if (iy0 + 1 < 0) 0 else if (iy0 + 1 > maxTexY) maxTexY else iy0 + 1
                            val row0 = cy0 * pageStride
                            val row1 = cy1 * pageStride
                            val s00 = row0 + cx0 * 4
                            val s10 = row0 + cx1 * 4
                            val s01 = row1 + cx0 * 4
                            val s11 = row1 + cx1 * 4

                            val a00 = pageRgba[s00 + 3].toInt() and 0xFF
                            val a10 = pageRgba[s10 + 3].toInt() and 0xFF
                            val a01 = pageRgba[s01 + 3].toInt() and 0xFF
                            val a11 = pageRgba[s11 + 3].toInt() and 0xFF
                            if ((a00 or a10 or a01 or a11) == 0) {
                                u += dudx; v += dvdx; dst += 4
                                continue
                            }
                            val invWx = 256 - wx
                            val invWy = 256 - wy
                            val w00 = invWx * invWy
                            val w10 = wx * invWy
                            val w01 = invWx * wy
                            val w11 = wx * wy

                            if ((a00 and a10 and a01 and a11) == 255) {
                                sr = (w00 * (pageRgba[s00].toInt() and 0xFF) + w10 * (pageRgba[s10].toInt() and 0xFF) +
                                    w01 * (pageRgba[s01].toInt() and 0xFF) + w11 * (pageRgba[s11].toInt() and 0xFF) + 32768) ushr 16
                                sg = (w00 * (pageRgba[s00 + 1].toInt() and 0xFF) + w10 * (pageRgba[s10 + 1].toInt() and 0xFF) +
                                    w01 * (pageRgba[s01 + 1].toInt() and 0xFF) + w11 * (pageRgba[s11 + 1].toInt() and 0xFF) + 32768) ushr 16
                                sb = (w00 * (pageRgba[s00 + 2].toInt() and 0xFF) + w10 * (pageRgba[s10 + 2].toInt() and 0xFF) +
                                    w01 * (pageRgba[s01 + 2].toInt() and 0xFF) + w11 * (pageRgba[s11 + 2].toInt() and 0xFF) + 32768) ushr 16
                                sa = 255
                            } else {
                                val wa00 = w00 * a00
                                val wa10 = w10 * a10
                                val wa01 = w01 * a01
                                val wa11 = w11 * a11
                                val aSum = wa00 + wa10 + wa01 + wa11
                                sa = (aSum + 32768) ushr 16
                                if (sa == 0) {
                                    u += dudx; v += dvdx; dst += 4
                                    continue
                                }
                                val half = aSum.toLong() ushr 1
                                sr = ((wa00.toLong() * (pageRgba[s00].toInt() and 0xFF) + wa10.toLong() * (pageRgba[s10].toInt() and 0xFF) +
                                    wa01.toLong() * (pageRgba[s01].toInt() and 0xFF) + wa11.toLong() * (pageRgba[s11].toInt() and 0xFF) + half) / aSum).toInt()
                                sg = ((wa00.toLong() * (pageRgba[s00 + 1].toInt() and 0xFF) + wa10.toLong() * (pageRgba[s10 + 1].toInt() and 0xFF) +
                                    wa01.toLong() * (pageRgba[s01 + 1].toInt() and 0xFF) + wa11.toLong() * (pageRgba[s11 + 1].toInt() and 0xFF) + half) / aSum).toInt()
                                sb = ((wa00.toLong() * (pageRgba[s00 + 2].toInt() and 0xFF) + wa10.toLong() * (pageRgba[s10 + 2].toInt() and 0xFF) +
                                    wa01.toLong() * (pageRgba[s01 + 2].toInt() and 0xFF) + wa11.toLong() * (pageRgba[s11 + 2].toInt() and 0xFF) + half) / aSum).toInt()
                            }
                        }

                        val dstA = rgba[dst + 3].toInt() and 0xFF
                        if (dstA == 0 || sa == 255) {
                            rgba[dst] = sr.toByte()
                            rgba[dst + 1] = sg.toByte()
                            rgba[dst + 2] = sb.toByte()
                            rgba[dst + 3] = sa.toByte()
                        } else {
                            val invSa = 255 - sa
                            val outA = sa + ((dstA * invSa + 127) / 255)
                            if (outA > 0) {
                                val srcW = sa * 255
                                val dstW = dstA * invSa
                                val denom = srcW + dstW
                                val half = denom ushr 1
                                val dstR = rgba[dst].toInt() and 0xFF
                                val dstG = rgba[dst + 1].toInt() and 0xFF
                                val dstB = rgba[dst + 2].toInt() and 0xFF
                                rgba[dst] = ((sr * srcW + dstR * dstW + half) / denom).toByte()
                                rgba[dst + 1] = ((sg * srcW + dstG * dstW + half) / denom).toByte()
                                rgba[dst + 2] = ((sb * srcW + dstB * dstW + half) / denom).toByte()
                                rgba[dst + 3] = outA.toByte()
                            }
                        }
                    }
                    u += dudx
                    v += dvdx
                    dst += 4
                }
            }
        }
    }

    /**
     * Maximum UV bounding extent in atlas texels along either axis, or null when no finite UVs/page exist.
     * Using the maximum of U-span and V-span keeps rotated atlas tiles at full resolution while bounding
     * stretched swatches to their actual atlas pixel count.
     */
    internal fun uvMaxTexelSpan(uvs: FloatArray?, pageWidth: Int, pageHeight: Int): Int? {
        if (uvs == null || uvs.size < 2 || pageWidth <= 0 || pageHeight <= 0) return null
        var minU = Float.POSITIVE_INFINITY
        var minV = Float.POSITIVE_INFINITY
        var maxU = Float.NEGATIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        var i = 0
        while (i + 1 < uvs.size) {
            val u = uvs[i]; val v = uvs[i + 1]
            if (u.isFinite() && v.isFinite()) {
                if (u < minU) minU = u; if (u > maxU) maxU = u
                if (v < minV) minV = v; if (v > maxV) maxV = v
            }
            i += 2
        }
        if (minU > maxU || minV > maxV) return null
        val spanU = ceil(((maxU - minU).coerceIn(0f, 1f).toDouble()) * pageWidth)
        val spanV = ceil(((maxV - minV).coerceIn(0f, 1f).toDouble()) * pageHeight)
        return maxOf(spanU, spanV).toInt().coerceAtLeast(1)
    }

    /**
     * The raster of a layer over [width] x [height] canvas units at [density] texels per unit, bounded to
     * [maxUvSpan] when the mesh stretches small atlas art over a large canvas area, and reduced uniformly
     * to stay within [LayerSizeBudget.MAX_PIXELS].
     */
    internal fun rasterSize(
        width: Int,
        height: Int,
        density: Pair<Float, Float>?,
        maxUvSpan: Int? = null,
    ): Pair<Int, Int> {
        val baseW = width.coerceAtLeast(1)
        val baseH = height.coerceAtLeast(1)
        var targetW: Double
        var targetH: Double
        if (density != null) {
            var x = minOf(density.first, LayerSizeBudget.MAX_DENSITY).coerceAtLeast(1f)
            var y = minOf(density.second, LayerSizeBudget.MAX_DENSITY).coerceAtLeast(1f)
            val pixels = baseW.toDouble() * x * baseH * y
            if (pixels > LayerSizeBudget.MAX_PIXELS) {
                val shrink = kotlin.math.sqrt(LayerSizeBudget.MAX_PIXELS / pixels).toFloat()
                x = (x * shrink).coerceAtLeast(1f); y = (y * shrink).coerceAtLeast(1f)
            }
            targetW = maxOf(baseW.toDouble(), floor(baseW * x.toDouble() + 0.5))
            targetH = maxOf(baseH.toDouble(), floor(baseH * y.toDouble() + 0.5))
        } else {
            targetW = baseW.toDouble()
            targetH = baseH.toDouble()
            val maxCanvas = maxOf(baseW, baseH)
            if (maxUvSpan != null && maxUvSpan > 0 && maxUvSpan < maxCanvas) {
                val scale = maxUvSpan.toDouble() / maxCanvas.toDouble()
                targetW = floor(baseW * scale + 0.5).coerceAtLeast(1.0)
                targetH = floor(baseH * scale + 0.5).coerceAtLeast(1.0)
            }
        }
        val pixels = targetW * targetH
        if (pixels > LayerSizeBudget.MAX_PIXELS) {
            val shrink = kotlin.math.sqrt(LayerSizeBudget.MAX_PIXELS / pixels)
            targetW = floor(targetW * shrink).coerceAtLeast(1.0)
            targetH = floor(targetH * shrink).coerceAtLeast(1.0)
        }
        var w = targetW.toLong().coerceIn(1L, LayerSizeBudget.MAX_PIXELS).toInt()
        var h = targetH.toLong().coerceIn(1L, LayerSizeBudget.MAX_PIXELS).toInt()
        while (w.toLong() * h > LayerSizeBudget.MAX_PIXELS && (w > 1 || h > 1)) {
            if (w >= h) w = (w - 1).coerceAtLeast(1) else h = (h - 1).coerceAtLeast(1)
        }
        return w to h
    }
}
