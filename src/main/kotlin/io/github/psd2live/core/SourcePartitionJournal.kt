package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.core.modifier.RigSimulationWeights
import io.github.psd2live.core.sim.*
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.MeshGeometry
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.MeshTopologyEdit
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.edit.withDrawablesDeleted
import io.github.psd2live.rig.edit.withMeshTopologyEdit
import io.github.psd2live.rig.model.*
import kotlin.math.abs
import kotlin.math.hypot

/** A partition copies bindings at its ordered journal position, never from a mutable preview. */
internal object SourcePartitionJournal {
    const val OP = "canvas_source_partition"

    fun pieces(command: JsonObject): List<JsonObject> = command.getValue("pieces").jsonArray.map { it.jsonObject }
    fun commands(overlay: RigEditOverlay) = overlay.authoringJournal.filter { it["op"]?.jsonPrimitive?.contentOrNull == OP }

    fun encode(model: PuppetModel, source: DrawableId, layers: List<String>, ids: List<String>, names: List<String>,
               plan: SourcePartitionGeometry.Plan, textureSource: String = PuppetSourceAtlas.SOURCE_ID_RAW,
               followCutVertices: Boolean = false): JsonObject {
        val drawable = model.drawables.single { it.id == source }
        require(layers.size == plan.pieces.size && ids.size == layers.size && names.size == layers.size)
        return buildJsonObject {
            put("op", OP); put("source", source.raw)
            put("texture_source_id", textureSource)
            if (followCutVertices) put("follow_cut_vertices", true)
            put("before_mesh", RasterMeshJournal.fingerprint(requireNotNull(drawable.mesh)))
            put("parent", drawable.parentDeformerId?.raw?.let(::JsonPrimitive) ?: JsonNull)
            put("owners", JsonArray(plan.ownerByVertex.map(::JsonPrimitive)))
            put("pieces", JsonArray(plan.pieces.mapIndexed { index, piece -> buildJsonObject {
                put("id", ids[index]); put("layer_id", layers[index]); put("name", names[index])
                put("visible", drawable.isVisible)
                put("points", JsonArray(piece.mesh.positions.map(::JsonPrimitive)))
                put("texture_canvas", JsonArray(piece.mesh.uvs.map(::JsonPrimitive)))
                put("triangles", JsonArray(piece.mesh.indices.map(::JsonPrimitive)))
                put("sources", encodeSources(piece.sources))
            } }))
        }
    }

    private fun encodeSources(sources: List<VertexSource>) = JsonArray(sources.map { source -> buildJsonArray {
        when (source) {
            is VertexSource.FromOld -> add(source.oldIndex)
            is VertexSource.BarycentricOf -> {
                add(source.oldA); add(source.oldB); add(source.oldC); add(source.wa); add(source.wb); add(source.wc)
            }
            else -> error("Unsupported partition vertex source")
        }
    } })

    private fun sources(piece: JsonObject) = piece.getValue("sources").jsonArray.map { value ->
        val row = value.jsonArray
        when (row.size) {
            1 -> VertexSource.FromOld(row[0].jsonPrimitive.int)
            6 -> VertexSource.BarycentricOf(row[0].jsonPrimitive.int, row[1].jsonPrimitive.int, row[2].jsonPrimitive.int,
                row[3].jsonPrimitive.float, row[4].jsonPrimitive.float, row[5].jsonPrimitive.float)
            else -> throw IllegalArgumentException("Invalid partition vertex source")
        }
    }

    fun apply(model: PuppetModel, command: JsonObject): PuppetModel {
        val source = model.drawables.single { it.id.raw == command.getValue("source").jsonPrimitive.content }
        val mesh = requireNotNull(source.mesh)
        require(RasterMeshJournal.fingerprint(mesh) == command.getValue("before_mesh").jsonPrimitive.content) {
            "Partition baseline changed: ${source.id.raw}"
        }
        require(source.parentDeformerId?.raw == command.getValue("parent").jsonPrimitive.contentOrNull) {
            "Partition parent changed: ${source.id.raw}"
        }
        return partition(model, command) { clone, canvas ->
            val tileId = requireNotNull(clone.atlasTileId)
            val tile = model.atlas.tiles.single { it.id == tileId }
            val placed = clone.copy(texturePage = requireNotNull(tile.placement).pageIndex)
            placed to RasterMeshJournal.TextureCoordinates(model, placed).toUvs(canvas)
        }.model
    }

    /** The pieces of a partition, the replacements of each Glue touching the source in order, and the cut followers. */
    class Partitioned(val model: PuppetModel, val ids: List<DrawableId>, val glueGroups: List<List<Glue>>, val followers: List<Glue>)

    /**
     * Applies [command] to [model] without checking it against a regenerated source. [uvs] gives each piece's
     * stored texture coordinates from its canvas ones; a materialized split keeps the canvas coordinates.
     */
    fun partition(model: PuppetModel, command: JsonObject, uvs: (Drawable, FloatArray) -> Pair<Drawable, FloatArray>): Partitioned {
        val source = model.drawables.single { it.id.raw == command.getValue("source").jsonPrimitive.content }
        val mesh = requireNotNull(source.mesh)
        val records = pieces(command)
        val ids = records.map { DrawableId(it.getValue("id").jsonPrimitive.content) }
        require(ids.size >= 2 && ids.distinct().size == ids.size && model.drawables.none { it.id in ids }) { "Invalid partition identities" }
        val owners = command.getValue("owners").jsonArray.map { it.jsonPrimitive.int }
        require(owners.size == mesh.vertexCount && owners.all { it in ids.indices }) { "Invalid partition vertex ownership" }
        val oldToNew = Array(ids.size) { IntArray(mesh.vertexCount) { -1 } }
        var current = model
        for ((index, record) in records.withIndex()) {
            val id = ids[index]
            val tileId = PuppetSourceAtlas.tileIdFor(record.getValue("layer_id").jsonPrimitive.content,
                command["texture_source_id"]?.jsonPrimitive?.content ?: PuppetSourceAtlas.SOURCE_ID_RAW)
            val unplaced = source.copy(id = id, name = record.getValue("name").jsonPrimitive.content,
                atlasTileId = tileId, textureSourceId = null,
                isVisible = record.getValue("visible").jsonPrimitive.boolean)
            val points = record.getValue("points").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            val canvas = record.getValue("texture_canvas").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            val (clone, textured) = uvs(unplaced, canvas)
            val replacement = DrawableMesh(points, textured,
                record.getValue("triangles").jsonArray.map { it.jsonPrimitive.int }.toIntArray())
            RasterMeshJournal.validateMesh(replacement)
            val sources = sources(record)
            require(sources.size == replacement.vertexCount) { "Invalid partition migration dimensions" }
            sources.forEachIndexed { vertex, value ->
                RasterMeshJournal.validateSource(value, mesh.vertexCount)
                if (value is VertexSource.FromOld) oldToNew[index][value.oldIndex] = vertex
            }
            current = current.copy(drawables = current.drawables + clone,
                vertexGroups = current.vertexGroups + model.vertexGroups.filter { it.drawableId == source.id }.map { it.copy(drawableId = id) })
                .withMeshTopologyEdit(id, MeshTopologyEdit(replacement, sources))
            val paths = model.deformPaths.filter { it.drawableId == source.id }.map { path ->
                DeformPathJournal.rebind(path, mesh, replacement).copy(id = "${id.raw}/${path.id}", drawableId = id)
            }
            current = current.copy(deformPaths = current.deformPaths + paths)
        }
        val glues = model.glues.map { glue ->
            if (glue.meshA != source.id && glue.meshB != source.id) listOf(glue) else {
                val groups = glueGroups(glue, source.id, owners)
                groups.mapIndexed { index, (group, pairs) ->
                    val (a, b) = group
                    glue.copy(meshA = if (a < 0) glue.meshA else ids[a], meshB = if (b < 0) glue.meshB else ids[b],
                        pairs = pairs.map { pair ->
                            val va = if (a < 0) pair.indexA else oldToNew[a][pair.indexA]
                            val vb = if (b < 0) pair.indexB else oldToNew[b][pair.indexB]
                            require(va >= 0 && vb >= 0) { "Partition lost an original Glue vertex" }
                            GluePair(va, vb, pair.weightA, pair.weightB)
                        }, id = if (index == 0 || glue.id == null) glue.id else "${glue.id}/${ids[maxOf(a, b)].raw}/$index")
                }
            }
        }
        fun children(old: List<OrgChild>) = old.flatMap { child ->
            if (child == OrgChild.Drawable(source.id)) listOf(child) + ids.map { OrgChild.Drawable(it) } else listOf(child)
        }
        val followers = if (command["follow_cut_vertices"]?.jsonPrimitive?.boolean == true)
            cutVertexFollowers(source.id, ids, records.map(::sources), owners, oldToNew) else emptyList()
        return Partitioned(current.copy(glues = glues.flatten() + followers,
            drawables = current.drawables.map { drawable -> drawable.copy(maskedBy = drawable.maskedBy.flatMap {
                if (it == source.id) ids else listOf(it)
            }) }, parts = current.parts.map { it.copy(children = children(it.children)) }, rootChildren = children(current.rootChildren))
            .withDerivedRenderRoot(), ids, glues.filterIndexed { index, _ -> model.glues[index].let { it.meshA == source.id || it.meshB == source.id } },
            followers)
    }

    /**
     * [command] as a split of whichever rig holds its source ([RigRegenerationCheckpoint.SplitParts]): each part takes
     * that rig's source vertices through its vertex sources, at rest and in every keyform, and its texture coordinates
     * through the rig's atlas when the atlas has its layer (canvas units otherwise); the source goes. Null when the rig
     * has no such source or other vertices than the command cut. The Glues that make cut vertices follow are the user's.
     */
    fun splitParts(command: JsonObject): RigRegenerationCheckpoint.SplitParts = RigRegenerationCheckpoint.SplitParts { model, user ->
        val sourceId = DrawableId(command.getValue("source").jsonPrimitive.content)
        val source = model.drawables.firstOrNull { it.id == sourceId } ?: return@SplitParts null
        val mesh = source.mesh ?: return@SplitParts null
        if (command.getValue("owners").jsonArray.size != mesh.vertexCount) return@SplitParts null
        val records = pieces(command)
        val partitioned = try {
            partition(model, command) { clone, canvas ->
                val tile = model.atlas.tiles.firstOrNull { it.id == clone.atlasTileId }
                if (tile?.placement == null) clone to canvas else {
                    val placed = clone.copy(texturePage = tile.placement!!.pageIndex)
                    placed to RasterMeshJournal.TextureCoordinates(model, placed).toUvs(canvas)
                }
            }
        } catch (failure: IllegalArgumentException) {
            return@SplitParts null
        }
        val rests = partitioned.ids.withIndex().associate { (index, id) -> id to interpolate(mesh.positions, sources(records[index])) }
        val parts = partitioned.model.copy(drawables = partitioned.model.drawables.map { drawable ->
            val rest = rests[drawable.id] ?: return@map drawable
            val part = requireNotNull(drawable.mesh)
            drawable.copy(mesh = DrawableMesh(rest, part.uvs, part.indices))
        })
        val followers = partitioned.followers.toHashSet()
        (if (user) parts else parts.copy(glues = parts.glues.filterNot { it in followers })).withDrawablesDeleted(setOf(sourceId))
    }

    /** Whether [glue] is one of the welds [cutVertexFollowers] makes, rather than a glue the user authored. */
    fun isFollower(glue: Glue): Boolean = glue.id?.contains(FOLLOWER) == true

    private const val FOLLOWER = "/partition-follow/"

    /** New cut vertices follow the already welded triangle, in exactly its rendered affine space.
     * Standard directional Glue pairs express the barycentric sum without moving any source vertex.
     * Non-owner copies of old boundary vertices likewise follow their one canonical owner. */
    private fun cutVertexFollowers(source: DrawableId, ids: List<DrawableId>, sources: List<List<VertexSource>>,
                                   owners: List<Int>, oldToNew: Array<IntArray>): List<Glue> {
        val result = ArrayList<Glue>()
        fun add(piece: Int, vertex: Int, old: Int, weight: Float, step: Int) {
            val owner = owners[old]
            val target = oldToNew[owner][old]
            require(target >= 0) { "Partition lost a cut vertex ancestor" }
            result += Glue(ids[piece], ids[owner], listOf(GluePair(vertex, target, weight, 0f)),
                id = "${source.raw}$FOLLOWER$piece/$vertex/$step")
        }
        sources.forEachIndexed { piece, vertices -> vertices.forEachIndexed { vertex, ancestry ->
            when (ancestry) {
                is VertexSource.FromOld -> if (owners[ancestry.oldIndex] != piece)
                    add(piece, vertex, ancestry.oldIndex, 1f, 0)
                is VertexSource.BarycentricOf -> {
                    val claims = listOf(ancestry.oldA to ancestry.wa, ancestry.oldB to ancestry.wb, ancestry.oldC to ancestry.wc)
                        .filter { it.second > 0f }
                    var total = 0f
                    claims.forEachIndexed { step, (old, weight) ->
                        total += weight
                        add(piece, vertex, old, weight / total, step)
                    }
                }
                else -> error("Unsupported cut vertex ancestry")
            }
        } }
        return result
    }

    /** Reassign the body and its materialized offsets, colliders, walls, collision paint and texture directions onto the pieces. */
    fun migrateSimulations(overlay: RigEditOverlay, model: PuppetModel, source: String, ids: List<String>,
                          plan: SourcePartitionGeometry.Plan): RigEditOverlay {
        if (overlay.simEdits.isEmpty()) return overlay
        require(ids.size == plan.pieces.size && ids.isNotEmpty()) { "Invalid partition simulation migration targets" }
        val roleTargets = model.glues.filter { it.meshA.raw == source || it.meshB.raw == source }.associate { glue ->
            glueKey(RigIrMapper.glueToIr(glue)) to glueGroups(glue, DrawableId(source), plan.ownerByVertex.toList()).map { (group, _) ->
                val a = if (group.first < 0) glue.meshA.raw else ids[group.first]
                val b = if (group.second < 0) glue.meshB.raw else ids[group.second]
                "$a|$b"
            }.distinct()
        }
        val sourceMesh = model.drawables.firstOrNull { it.id.raw == source }?.mesh
        val sourceWorld by lazy {
            RigDeformationEvaluator().evaluate(model, emptyMap()).worldPositions[DrawableId(source)]
        }
        val sourceCanvas by lazy {
            restMeshesToCanvasSpaceRig(model).drawables.firstOrNull { it.id.raw == source }?.mesh?.positions
        }
        val pieceWorlds = arrayOfNulls<FloatArray>(plan.pieces.size)
        fun pieceWorld(pieceIndex: Int): FloatArray? {
            pieceWorlds[pieceIndex]?.let { return it }
            val world = sourceWorld ?: return null
            if (world.size != plan.ownerByVertex.size * 2) return null
            return interpolate(world, plan.pieces[pieceIndex].sources).also { pieceWorlds[pieceIndex] = it }
        }
        val pieceNorms = arrayOfNulls<FloatArray>(plan.pieces.size)
        fun pieceNorm(pieceIndex: Int): FloatArray? {
            pieceNorms[pieceIndex]?.let { return it }
            val positions = sourceCanvas?.takeIf { it.size == plan.ownerByVertex.size * 2 }
                ?.let { interpolate(it, plan.pieces[pieceIndex].sources) }
                ?: plan.pieces[pieceIndex].mesh.positions
            if (positions.isEmpty()) return null
            return RigSimulationWeights.normalizedRestPositions(positions).also { pieceNorms[pieceIndex] = it }
        }
        fun mappedVertex(pieceIndex: Int, oldVertex: Int): Int {
            val table = plan.pieces[pieceIndex].oldToNew
            return if (oldVertex in table.indices) table[oldVertex] else -1
        }
        fun nearestVertexOnPiece(pieceIndex: Int, oldVertex: Int): Triple<Int, Float, Float> {
            val world = sourceWorld
            val targetWorld = pieceWorld(pieceIndex)
            val piecePos = plan.pieces[pieceIndex].mesh.positions
            val count = plan.pieces[pieceIndex].mesh.vertexCount
            if (count <= 0) return Triple(0, 0f, 0f)
            if (world != null && targetWorld != null && oldVertex * 2 + 1 < world.size) {
                val ox = world[oldVertex * 2]; val oy = world[oldVertex * 2 + 1]
                var best = 0; var bestD2 = Float.POSITIVE_INFINITY
                for (nv in 0 until count) {
                    val dx = targetWorld[nv * 2] - ox; val dy = targetWorld[nv * 2 + 1] - oy
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestD2) { bestD2 = d2; best = nv }
                }
                return Triple(best, ox - targetWorld[best * 2], oy - targetWorld[best * 2 + 1])
            }
            if (sourceMesh != null && oldVertex * 2 + 1 < sourceMesh.positions.size) {
                val ox = sourceMesh.positions[oldVertex * 2]; val oy = sourceMesh.positions[oldVertex * 2 + 1]
                var best = 0; var bestD2 = Float.POSITIVE_INFINITY
                for (nv in 0 until count) {
                    val dx = piecePos[nv * 2] - ox; val dy = piecePos[nv * 2 + 1] - oy
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestD2) { bestD2 = d2; best = nv }
                }
                return Triple(best, 0f, 0f)
            }
            return Triple(0, 0f, 0f)
        }
        fun retargetCollider(col: SimCollider, pieceIndex: Int, newA: Int, newB: Int,
                             dxA: Float, dyA: Float, dxB: Float, dyB: Float): SimCollider {
            val norm = pieceNorm(pieceIndex)
            val hasAnchorA = col.anchorAX != null && col.anchorAY != null && norm != null && newA * 2 + 1 < norm.size
            val hasAnchorB = col.anchorBX != null && col.anchorBY != null && norm != null && newB * 2 + 1 < norm.size
            return col.copy(
                mesh = ids[pieceIndex],
                a = newA,
                b = newB,
                offsetAX = col.offsetAX + dxA,
                offsetAY = col.offsetAY + dyA,
                offsetBX = col.offsetBX + dxB,
                offsetBY = col.offsetBY + dyB,
                anchorAX = if (hasAnchorA) norm!![newA * 2] else col.anchorAX,
                anchorAY = if (hasAnchorA) norm!![newA * 2 + 1] else col.anchorAY,
                anchorBX = if (hasAnchorB) norm!![newB * 2] else col.anchorBX,
                anchorBY = if (hasAnchorB) norm!![newB * 2 + 1] else col.anchorBY,
            )
        }
        fun migrateColliders(colliders: List<SimCollider>): List<SimCollider> {
            if (colliders.none { it.mesh == source }) return colliders
            val oldCount = plan.ownerByVertex.size
            return colliders.map { col ->
                if (col.mesh != source) return@map col
                if (col.a in 0 until oldCount) {
                    val ownerA = plan.ownerByVertex[col.a]
                    val bValid = col.b in 0 until oldCount
                    val ownerB = if (bValid) plan.ownerByVertex[col.b] else ownerA
                    val aOnA = mappedVertex(ownerA, col.a)
                    val bOnA = if (bValid) mappedVertex(ownerA, col.b) else aOnA
                    if (aOnA >= 0 && bOnA >= 0) return@map retargetCollider(col, ownerA, aOnA, bOnA, 0f, 0f, 0f, 0f)
                    val aOnB = mappedVertex(ownerB, col.a)
                    val bOnB = if (bValid) mappedVertex(ownerB, col.b) else -1
                    if (aOnB >= 0 && bOnB >= 0) return@map retargetCollider(col, ownerB, aOnB, bOnB, 0f, 0f, 0f, 0f)
                    val (newA, dxA, dyA) = if (aOnA >= 0) Triple(aOnA, 0f, 0f) else nearestVertexOnPiece(ownerA, col.a)
                    val (newB, dxB, dyB) = if (bValid) nearestVertexOnPiece(ownerA, col.b) else Triple(newA, dxA, dyA)
                    retargetCollider(col, ownerA, newA, newB, dxA, dyA, dxB, dyB)
                } else {
                    val maxV = (plan.pieces[0].mesh.vertexCount - 1).coerceAtLeast(0)
                    retargetCollider(col, 0, col.a.coerceIn(0, maxV), col.b.coerceIn(0, maxV), 0f, 0f, 0f, 0f)
                }
            }
        }
        fun migrateWalls(walls: List<SimWallCollider>): List<SimWallCollider> {
            if (walls.none { it.mesh == source }) return walls
            val oldCount = plan.ownerByVertex.size
            return walls.map { wall ->
                if (wall.mesh != source) return@map wall
                if (wall.vertex in 0 until oldCount) {
                    val owner = plan.ownerByVertex[wall.vertex]
                    val mapped = mappedVertex(owner, wall.vertex)
                    val norm = pieceNorm(owner)
                    if (mapped >= 0) {
                        val hasAnchor = wall.anchorX != null && wall.anchorY != null && norm != null && mapped * 2 + 1 < norm.size
                        wall.copy(
                            mesh = ids[owner],
                            vertex = mapped,
                            anchorX = if (hasAnchor) norm!![mapped * 2] else wall.anchorX,
                            anchorY = if (hasAnchor) norm!![mapped * 2 + 1] else wall.anchorY,
                        )
                    } else {
                        val (nv, dx, dy) = nearestVertexOnPiece(owner, wall.vertex)
                        val shifted = if (dx == 0f && dy == 0f) wall.points else List(wall.points.size) { idx ->
                            if (idx % 2 == 0) wall.points[idx] + dx else wall.points[idx] + dy
                        }
                        val hasAnchor = wall.anchorX != null && wall.anchorY != null && norm != null && nv * 2 + 1 < norm.size
                        wall.copy(
                            mesh = ids[owner],
                            vertex = nv,
                            points = shifted,
                            anchorX = if (hasAnchor) norm!![nv * 2] else wall.anchorX,
                            anchorY = if (hasAnchor) norm!![nv * 2 + 1] else wall.anchorY,
                        )
                    }
                } else {
                    val maxV = (plan.pieces[0].mesh.vertexCount - 1).coerceAtLeast(0)
                    wall.copy(mesh = ids[0], vertex = wall.vertex.coerceIn(0, maxV))
                }
            }
        }
        fun migrateCollisionPaint(entries: List<SimMeshCollisionPaint>): List<SimMeshCollisionPaint> {
            if (entries.none { it.mesh == source }) return entries
            return entries.flatMap { paint ->
                if (paint.mesh != source) return@flatMap listOf(paint)
                val byOld = paint.vertices.associateBy { it.vertex }
                plan.pieces.mapIndexed { pieceIdx, piece ->
                    val norm = pieceNorm(pieceIdx)
                    val migrated = ArrayList<CollisionVertexPaint>()
                    for (nv in 0 until piece.mesh.vertexCount) {
                        val rx = norm?.takeIf { nv * 2 + 1 < it.size }?.get(nv * 2)
                        val ry = norm?.takeIf { nv * 2 + 1 < it.size }?.get(nv * 2 + 1)
                        when (val s = piece.sources[nv]) {
                            is VertexSource.FromOld -> byOld[s.oldIndex]?.let { p ->
                                migrated += p.copy(vertex = nv, rx = rx ?: p.rx, ry = ry ?: p.ry).normalized()
                            }
                            is VertexSource.BarycentricOf -> {
                                val pa = byOld[s.oldA]; val pb = byOld[s.oldB]; val pc = byOld[s.oldC]
                                val blendedWeight = (pa?.weight ?: 0f) * s.wa + (pb?.weight ?: 0f) * s.wb + (pc?.weight ?: 0f) * s.wc
                                if (blendedWeight >= 0.2f) {
                                    val dirX = (pa?.dirX ?: 0f) * s.wa + (pb?.dirX ?: 0f) * s.wb + (pc?.dirX ?: 0f) * s.wc
                                    val dirY = (pa?.dirY ?: 0f) * s.wa + (pb?.dirY ?: 0f) * s.wb + (pc?.dirY ?: 0f) * s.wc
                                    val anyDirected = listOfNotNull(pa, pb, pc).any { it.kind == CollisionVertexKind.DIRECTED }
                                    val kind = if (anyDirected && hypot(dirX, dirY) > 1e-4f) CollisionVertexKind.DIRECTED else CollisionVertexKind.SOLID
                                    migrated += CollisionVertexPaint(
                                        vertex = nv, kind = kind, weight = blendedWeight.coerceIn(0.05f, 1f),
                                        dirX = dirX, dirY = dirY, rx = rx, ry = ry,
                                    ).normalized()
                                }
                            }
                            else -> Unit
                        }
                    }
                    SimMeshCollisionPaint(ids[pieceIdx], migrated.filter { it.kind != CollisionVertexKind.NONE && it.weight > 1e-4f })
                }
            }.sortedBy { it.mesh }
        }
        fun meshGeometryOf(mesh: DrawableMesh) =
            MeshGeometry(Floats.of(mesh.positions), Floats.of(mesh.uvs), Ints.of(mesh.indices))
        fun canonicalDirection(triangle: Int, u: Float, v: Float): SimTriangleDirection {
            val scale = maxOf(abs(u), abs(v))
            val x = u / scale; val y = v / scale
            val sign = if (x < 0f || (x == 0f && y < 0f)) -1f else 1f
            return SimTriangleDirection(triangle, if (x == 0f) 0f else sign * x, if (y == 0f) 0f else sign * y)
        }
        fun isIdentitySplit(): Boolean = ids.size == 1 && sourceMesh != null &&
            plan.pieces[0].mesh.vertexCount == sourceMesh.vertexCount &&
            plan.pieces[0].mesh.indices.contentEquals(sourceMesh.indices) &&
            plan.pieces[0].sources.withIndex().all { (i, s) -> s is VertexSource.FromOld && s.oldIndex == i }
        fun migrateTextureDirections(fields: List<SimMeshTextureDirections>): List<SimMeshTextureDirections> {
            if (fields.none { it.mesh == source }) return fields
            val kept = fields.filter { it.mesh != source }
            val migrated = ArrayList<SimMeshTextureDirections>()
            for (field in fields) {
                if (field.mesh != source) continue
                if (isIdentitySplit()) {
                    migrated += field.copy(mesh = ids[0])
                    continue
                }
                if (sourceMesh == null || field.triangles.isEmpty()) continue
                val sourceTriCount = sourceMesh.indices.size / 3
                val sourceTopology = SimTextureDirections.topology(meshGeometryOf(sourceMesh))
                if (field.topology != sourceTopology || field.triangles.any { it.triangle !in 0 until sourceTriCount }) continue
                val dirByOldTri = field.triangles.associateBy { it.triangle }
                val exactByVerts = HashMap<Triple<Int, Int, Int>, Int>(sourceTriCount)
                val trisByVertex = Array(sourceMesh.vertexCount) { ArrayList<Int>() }
                for (t in 0 until sourceTriCount) {
                    val a = sourceMesh.indices[t * 3]; val b = sourceMesh.indices[t * 3 + 1]; val c = sourceMesh.indices[t * 3 + 2]
                    val sorted = listOf(a, b, c).sorted()
                    exactByVerts.putIfAbsent(Triple(sorted[0], sorted[1], sorted[2]), t)
                    if (a in trisByVertex.indices) trisByVertex[a] += t
                    if (b in trisByVertex.indices) trisByVertex[b] += t
                    if (c in trisByVertex.indices) trisByVertex[c] += t
                }
                fun findParentOldTriangle(piece: SourcePartitionGeometry.Piece, na: Int, nb: Int, nc: Int): Int? {
                    val support = LinkedHashSet<Int>(3)
                    for (nv in intArrayOf(na, nb, nc)) {
                        when (val s = piece.sources[nv]) {
                            is VertexSource.FromOld -> support += s.oldIndex
                            is VertexSource.BarycentricOf -> {
                                if (s.wa > 1e-6f) support += s.oldA
                                if (s.wb > 1e-6f) support += s.oldB
                                if (s.wc > 1e-6f) support += s.oldC
                            }
                            else -> Unit
                        }
                    }
                    if (support.isEmpty()) return null
                    if (support.size == 3) {
                        val s = support.sorted()
                        exactByVerts[Triple(s[0], s[1], s[2])]?.let { return it }
                    }
                    var candidates: Set<Int>? = null
                    for (v in support) {
                        if (v !in trisByVertex.indices) return null
                        val incident = trisByVertex[v].toSet()
                        candidates = if (candidates == null) incident else candidates intersect incident
                        if (candidates.isEmpty()) return null
                    }
                    val list = candidates ?: return null
                    if (list.size == 1) return list.first()
                    val q = piece.mesh.positions
                    val cx = (q[na * 2] + q[nb * 2] + q[nc * 2]) / 3.0
                    val cy = (q[na * 2 + 1] + q[nb * 2 + 1] + q[nc * 2 + 1]) / 3.0
                    val p = sourceMesh.positions
                    return list.maxByOrNull { t ->
                        val oa = sourceMesh.indices[t * 3]; val ob = sourceMesh.indices[t * 3 + 1]; val oc = sourceMesh.indices[t * 3 + 2]
                        val e1x = p[ob * 2].toDouble() - p[oa * 2]; val e1y = p[ob * 2 + 1].toDouble() - p[oa * 2 + 1]
                        val e2x = p[oc * 2].toDouble() - p[oa * 2]; val e2y = p[oc * 2 + 1].toDouble() - p[oa * 2 + 1]
                        val det = e1x * e2y - e1y * e2x
                        if (abs(det) <= 1e-10) Double.NEGATIVE_INFINITY else {
                            val rx = cx - p[oa * 2]; val ry = cy - p[oa * 2 + 1]
                            val u = (rx * e2y - ry * e2x) / det
                            val v = (e1x * ry - e1y * rx) / det
                            minOf(u, v, 1.0 - u - v)
                        }
                    }
                }
                for ((pieceIdx, piece) in plan.pieces.withIndex()) {
                    val pieceTriCount = piece.mesh.indices.size / 3
                    val pieceDirs = ArrayList<SimTriangleDirection>()
                    val p = sourceMesh.positions
                    val q = piece.mesh.positions
                    for (newTri in 0 until pieceTriCount) {
                        val na = piece.mesh.indices[newTri * 3]
                        val nb = piece.mesh.indices[newTri * 3 + 1]
                        val nc = piece.mesh.indices[newTri * 3 + 2]
                        val oldTri = findParentOldTriangle(piece, na, nb, nc) ?: continue
                        val oldDir = dirByOldTri[oldTri] ?: continue
                        val oa = sourceMesh.indices[oldTri * 3]
                        val ob = sourceMesh.indices[oldTri * 3 + 1]
                        val oc = sourceMesh.indices[oldTri * 3 + 2]
                        val e1x = p[ob * 2].toDouble() - p[oa * 2]; val e1y = p[ob * 2 + 1].toDouble() - p[oa * 2 + 1]
                        val e2x = p[oc * 2].toDouble() - p[oa * 2]; val e2y = p[oc * 2 + 1].toDouble() - p[oa * 2 + 1]
                        val dx = oldDir.u * e1x + oldDir.v * e2x
                        val dy = oldDir.u * e1y + oldDir.v * e2y
                        val ne1x = q[nb * 2].toDouble() - q[na * 2]; val ne1y = q[nb * 2 + 1].toDouble() - q[na * 2 + 1]
                        val ne2x = q[nc * 2].toDouble() - q[na * 2]; val ne2y = q[nc * 2 + 1].toDouble() - q[na * 2 + 1]
                        val det = ne1x * ne2y - ne1y * ne2x
                        if (abs(det) <= 1e-10) continue
                        val nu = ((dx * ne2y - dy * ne2x) / det).toFloat()
                        val nv = ((ne1x * dy - ne1y * dx) / det).toFloat()
                        if (nu.isFinite() && nv.isFinite() && (nu != 0f || nv != 0f)) {
                            pieceDirs += canonicalDirection(newTri, nu, nv)
                        }
                    }
                    if (pieceDirs.isNotEmpty()) {
                        migrated += SimMeshTextureDirections(ids[pieceIdx], SimTextureDirections.topology(meshGeometryOf(piece.mesh)), pieceDirs)
                    }
                }
            }
            var remainingTriangles = (SimTextureDirections.MAX_TRIANGLES - kept.sumOf { it.triangles.size }).coerceAtLeast(0)
            val remainingMeshes = (SimTextureDirections.MAX_MESHES - kept.size).coerceAtLeast(0)
            val bounded = ArrayList<SimMeshTextureDirections>(kept.size + migrated.size)
            bounded.addAll(kept)
            for (entry in migrated.take(remainingMeshes)) {
                if (remainingTriangles <= 0) break
                val trimmed = if (entry.triangles.size <= remainingTriangles) entry.triangles else entry.triangles.take(remainingTriangles)
                remainingTriangles -= trimmed.size
                bounded += entry.copy(triangles = trimmed)
            }
            return bounded.sortedBy { it.mesh }
        }
        return overlay.copy(simEdits = overlay.simEdits.map { sim ->
            val roles = sim.glueRoles.flatMap { (key, role) -> (roleTargets[key] ?: listOf(key)).map { it to role } }.toMap()
            val colliders = migrateColliders(sim.colliders)
            val walls = migrateWalls(sim.walls)
            if (source !in sim.targets) sim.copy(glueRoles = roles, colliders = colliders, walls = walls) else {
                fun migrate(axis: SimBakedAxis): SimBakedAxis {
                    val previous = axis.offsets[source] ?: return axis
                    require(previous.all { it.size == plan.ownerByVertex.size * 2 }) { "Simulation bake has a stale partition topology" }
                    val offsets = ids.mapIndexed { index, id -> id to previous.map { interpolate(it, plan.pieces[index].sources) } }.toMap()
                    return axis.withMeshOffsets(axis.offsets - source + offsets)
                }
                val bake = sim.bake?.let { previous ->
                    require(previous.vertexCounts[source] == plan.ownerByVertex.size) { "Simulation bake has a stale partition topology" }
                    SimBakeResult.fromJson(previous.withGeometry(
                        previous.vertexCounts - source + ids.mapIndexed { index, id -> id to plan.pieces[index].mesh.vertexCount },
                        previous.statics.map(::migrate), previous.modes.map { it.withAxis(migrate(it.axis)) }).toJson())
                }
                sim.copy(
                    targets = sim.targets.flatMap { if (it == source) ids else listOf(it) },
                    bake = bake,
                    glueRoles = roles,
                    colliders = colliders,
                    walls = walls,
                    collisionPaint = migrateCollisionPaint(sim.collisionPaint),
                    textureDirections = migrateTextureDirections(sim.textureDirections),
                )
            }
        })
    }

    /**
     * Bones bound to [source] bind its parts [ids] instead, in its place in each bone's list, so the base skins the
     * parts of a version 2 split rather than its stub. Manual weights painted on the source stay with it.
     */
    fun migrateBones(overlay: RigEditOverlay, source: String, ids: List<String>): RigEditOverlay {
        val skeleton = overlay.skeleton ?: return overlay
        if (skeleton.bones.none { source in it.drawableIds }) return overlay
        return overlay.copy(skeleton = skeleton.copy(bones = skeleton.bones.map { bone ->
            if (source !in bone.drawableIds) bone
            else bone.copy(drawableIds = bone.drawableIds.flatMap { if (it == source) ids else listOf(it) }.distinct())
        }))
    }

    /** Preserve sequential evaluation when component owners alternate within an existing Glue. */
    private fun glueGroups(glue: Glue, source: DrawableId, owners: List<Int>): List<Pair<Pair<Int, Int>, List<GluePair>>> {
        val groups = ArrayList<Pair<Pair<Int, Int>, MutableList<GluePair>>>()
        for (pair in glue.pairs) {
            val group = (if (glue.meshA == source) owners[pair.indexA] else -1) to
                (if (glue.meshB == source) owners[pair.indexB] else -1)
            if (groups.lastOrNull()?.first == group) groups.last().second += pair
            else groups += group to mutableListOf(pair)
        }
        return groups
    }

    private fun interpolate(values: FloatArray, sources: List<VertexSource>) = FloatArray(sources.size * 2) { index ->
        val axis = index % 2
        when (val source = sources[index / 2]) {
            is VertexSource.FromOld -> values[source.oldIndex * 2 + axis]
            is VertexSource.BarycentricOf -> values[source.oldA * 2 + axis] * source.wa +
                values[source.oldB * 2 + axis] * source.wb + values[source.oldC * 2 + axis] * source.wc
            else -> error("Unsupported partition vertex source")
        }
    }
}
