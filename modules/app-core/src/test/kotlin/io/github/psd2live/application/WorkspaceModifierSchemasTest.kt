/** Verifies strict schemas, round-trip serialization, and atomic batch/MCP contracts for registered modifiers and simulation. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.algorithms.shadow.CastShadowConfig
import io.github.psd2live.algorithms.shadow.FormShadowConfig
import io.github.psd2live.algorithms.shadow.ShadowWorldConfig
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.sim.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import java.nio.file.Path
import kotlin.test.*

class WorkspaceModifierSchemasTest {
    @TempDir lateinit var temp: Path

    @Test fun fittedVisibilityConfigurationIsAcceptedByBothPublicModifierSchemas() {
        for (type in listOf("mouth", "mouth/fitted")) {
            val config = JsonObject(configuration(type) + ("closedMouthVisibility" to
                Json.parseToJsonElement("[[0,1],[0.05,0],[1,0]]")))
            validateOperationSchema(buildJsonObject {
                put("id", "mouth"); put("type", type); put("state", "state"); put("config", config)
            }, WorkspaceModifierSchemas.request("modifier_update"))
        }
    }

    private fun configuration(type: String): JsonObject = when (type) {
        "rig.scaffold" -> JsonObject(emptyMap())
        "eye", "brow", "mouth", "face" -> buildJsonObject { put("scaffold", "structure"); put("mode", "fitted") }
        "body" -> buildJsonObject { put("scaffold", "structure") }
        "hair" -> buildJsonObject { put("scaffold", "structure"); put("mode", "chains") }
        "body/legacy" -> buildJsonObject { put("scaffold", "structure"); put("strength", 1f); putJsonObject("tuning") { put("breathLift", 2f) } }
        "motion" -> MotionClips.toJson(MotionClip("template", "Motion", curves = listOf(MotionCurve("P", listOf(MotionKey(0f, 0f), MotionKey(1f, 1f))))))
        "physics" -> RigPhysicsEdit("template", "Physics", listOf(PhysicsInput("P")), listOf(PhysicsOutput("Q"))).toJson()
        "skeleton.skin" -> buildJsonObject { put("followPhysics", true) }
        "swing" -> RigSwingEdit.single("template", "Swing", SwingKind.LATERAL, listOf("warp"), listOf("P")).toJson()
        BendAlgorithmPlugin.TYPE -> buildJsonObject { put("angleDegrees", 30) }
        "mesh.split" -> JsonObject(emptyMap())
        io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE -> JsonObject(emptyMap())
        "shadow.world" -> ShadowWorldConfig.Default.toJson()
        "shadow.cast" -> CastShadowConfig(casters = listOf("target"), receivers = listOf("receiver")).toJson()
        "shadow.form" -> FormShadowConfig(targets = listOf("target")).toJson()
        "simulation" -> RigSimEdit("template", "Simulation", SimKind.CLOTH, listOf("mesh")).copy(bake =
            SimBakeResult("fingerprint", mapOf("mesh" to 3), emptyList(), listOf(SimBakedMode(
                SimBakedAxis("P", floatArrayOf(-1f, 0f, 1f), mapOf("mesh" to List(3) { FloatArray(6) })), 1f, 1f)))).toJson()
        else -> if (RigLegacyBindings.find(type) != null) buildJsonObject { put("scaffold", "structure");
            if (RigLegacyBindings.spec(type).module?.base != null) put("base", "eye")
            if (RigLegacyBindings.spec(type).related.isNotEmpty()) put("dependencies", JsonObject(RigLegacyBindings.spec(type).related.associateWith { JsonPrimitive("eye") })) } else error(type)
    }

    private fun addition(type: String) = buildJsonObject {
        put("type", type); put("id", "chosen"); put("config", configuration(type)); put("state", "state")
        putJsonArray("targets") { addJsonObject { put("kind", if (type == "swing") "deformer" else "mesh"); put("id", "target") } }
    }

    @Test fun partSubConfigurationsRetainStrictBindingFieldsAcrossPublicUpdatesAndSerialization() {
        for ((part, flags) in ModifierPartConfig.features) {
            val config = buildJsonObject {
                put("scaffold", "structure")
                flags.forEach { (flag, _) -> put(flag, true) }
                putJsonObject("subConfigs") {
                    flags.values.forEach { child ->
                        val spec = RigLegacyBindings.spec(child)
                        val settings = buildJsonObject {
                            configuration(child).forEach { (key, value) -> put(key, value) }
                            if (spec.knobs.isNotEmpty()) putJsonObject("values") { spec.knobs.forEach { put(it.id, it.range.start) } }
                            if (spec.mouthOutline) put("color", 0x563421)
                            if (spec.hasPhysics) {
                                put("physicsEnabled", false)
                                putJsonObject("physics") {
                                    spec.module!!.physicsGroups.forEach { group ->
                                        put(group, RigPhysicsEdit("rule", "Custom", listOf(PhysicsInput("P")), listOf(PhysicsOutput("Q"))).toJson())
                                    }
                                }
                            }
                        }
                        put(child, JsonObject(settings + mapOf(
                            "targets" to Json.encodeToJsonElement(listOf(ModifierTarget("mesh", "separate-target"))),
                            "id" to JsonPrimitive("original-child"), "version" to JsonPrimitive(1),
                            "outputAliases" to buildJsonObject { put("local", "original-output") },
                        )))
                    }
                }
            }
            val request = buildJsonObject {
                put("id", "part"); put("type", part); put("state", "state"); put("config", config)
            }
            validateOperationSchema(request, WorkspaceModifierSchemas.request("modifier_update"))
            val stack = RigModifierStack().add(part, 1, listOf(ModifierTarget("mesh", "base-target")), config, id = "part")
            assertEquals(config, RigModifierStack.fromJson(Json.parseToJsonElement(stack.toJson().toString()).jsonObject).instances.single().config)
            val snapshot = buildJsonObject { putJsonObject("rigEdits") { put("modifierStack", stack.toJson()) } }
            val store = io.github.psd2live.project.InMemoryV3ObjectStore()
            val written = io.github.psd2live.project.MerkleTreeV3.writeSnapshot(snapshot, store)
            val reopened = io.github.psd2live.project.MerkleTreeV3.readSnapshot(written.rootTreeHash, store)
                .getValue("rigEdits").jsonObject.getValue("modifierStack").jsonObject
            assertEquals(config, RigModifierStack.fromJson(reopened).instances.single().config)

            val first = flags.values.first()
            val invalid = JsonObject(config + ("subConfigs" to buildJsonObject {
                put(first, buildJsonObject { put("unknown", true) })
            }))
            assertFailsWith<WorkspaceValidationException> {
                validateOperationSchema(JsonObject(request + ("config" to invalid)), WorkspaceModifierSchemas.request("modifier_update"))
            }
            assertFailsWith<WorkspaceValidationException> {
                validateOperationSchema(JsonObject(request + ("config" to JsonObject(config + ("subConfigs" to buildJsonObject {
                    put("unknown-child", JsonObject(emptyMap()))
                })))), WorkspaceModifierSchemas.request("modifier_update"))
            }
        }
    }

    @Test fun everyRegisteredAlgorithmHasAStrictConfigurationAndMutationSchema() {
        for (type in WorkspaceModifierSchemas.types) {
            val request = addition(type)
            val schema = WorkspaceModifierSchemas.request("modifier_add")
            checkOperationSchema(schema)
            validateOperationSchema(request, schema)
            assertFailsWith<WorkspaceValidationException> {
                validateOperationSchema(JsonObject(request + ("unknown" to JsonPrimitive(true))), schema)
            }
            val config = request.getValue("config").jsonObject
            RigLegacyBindings.find(type)?.module?.physicsGroups?.takeIf { it.isNotEmpty() }?.let { groups ->
                val rule = RigPhysicsEdit("template", "Pendulum", listOf(PhysicsInput("A")), listOf(PhysicsOutput("B"))).toJson()
                validateOperationSchema(JsonObject(request + ("config" to JsonObject(config + ("physics" to buildJsonObject { put(groups.first(), rule) })))), schema)
                assertFailsWith<WorkspaceValidationException> {
                    validateOperationSchema(JsonObject(request + ("config" to JsonObject(config + ("physics" to buildJsonObject { put("unknown", rule) })))), schema)
                }
            }
            assertFailsWith<WorkspaceValidationException> {
                validateOperationSchema(JsonObject(request + ("config" to JsonObject(config + ("unknown" to JsonPrimitive(true))))), schema)
            }
        }
        assertEquals(setOf("skeleton.skin", "swing", "simulation", "physics", "motion", "mesh.split", BendAlgorithmPlugin.TYPE, "shadow.world", "shadow.cast", "shadow.form", "rig.scaffold", "eye", "brow", "mouth", "face", "body", "hair", "body/legacy", "face/legacy",
            "eye/legacy", "brow/legacy", "mouth/legacy", "hair/legacy", "face/fitted", "eye/fitted", "brow/fitted", "mouth/fitted", "eye.smile", "eye.squash", "eye.wide", "eye.lid-fade", "eye.highlight", "eye.aftershock", "brow.shape", "brow.spring", "eye.emotion", "mouth.vowel", "eye.gaze-lid", "brow.blink", "brow.lid-coupling", "mouth.cheek-lid", "mouth.capture", "mouth.tongue", "mouth.jaw", "mouth.interior-depth", "mouth.spring", "mouth.outline", "expression.cheek", "expression.gloom", "expression.toggles", "face.skin-clip", "face.neck", "face.depth-turn", "eye.see-through", "brow.see-through", "hair/chains", "body.bust", "body.arms", "outfit.skirt", "outfit.ribbons", "outfit.creature", io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE), WorkspaceModifierSchemas.types.toSet())
    }

    @Test fun simulationSchemasAcceptTheDirectModeAndItsBlendLimits() {
        val axis = SimBakedAxis("P", floatArrayOf(-30f, 0f, 30f), mapOf("mesh" to List(3) { FloatArray(6) }),
            listOf(BlendLimit("Q", listOf(BlendLimitPoint(0f, 1f), BlendLimitPoint(30f, 0.6f)))),
            normalWeight = 0.7f)
        val bake = SimBakeResult("fingerprint", mapOf("mesh" to 3), emptyList(),
            listOf(SimBakedMode(axis, 15f, 1f, "compression")), method = "direct")
        val simulation = RigSimEdit("template", "Simulation", SimKind.CLOTH, listOf("mesh"), bake = bake)
        validateOperationSchema(simulation.toJson(), WorkspaceModifierSchemas.configuration("simulation"))
        validateOperationSchema(bake.summary(), WorkspaceSimulationResultSchemas.bakeSummary, "result")
    }

    @Test fun simulationFullFieldRoundTripMatchesModifierInspectionAndPutSchemas() {
        val physics = RigPhysicsEdit(
            id = "PhysicsSim_skirt",
            name = "Skirt",
            inputs = listOf(PhysicsInput("ParamBodyAngleX", weight = 140f, type = PhysicsSourceType.X, reflect = true)),
            outputs = listOf(PhysicsOutput("ParamSimSkirt_1", vertex = 1, scale = 1.5f, weight = 120f, type = PhysicsSourceType.ANGLE, reflect = true)),
            segments = List(RigPhysicsEdit.MAX_SEGMENTS + 2) { PhysicsSegment(length = 8f, mobility = 0.85f, delay = 0.9f, acceleration = 1.1f) },
            normalization = PhysicsNormalization(-15f, 0f, 15f, -20f, 0f, 20f),
        )
        val axis = SimBakedAxis("ParamSimSkirt_1", floatArrayOf(-30f, 0f, 30f), mapOf("mesh" to List(3) { FloatArray(6) }),
            listOf(BlendLimit("ParamBodyAngleY", listOf(BlendLimitPoint(0f, 1f), BlendLimitPoint(30f, 0.6f)))), normalWeight = 0.7f)
        val bake = SimBakeResult(
            fingerprint = "fp-full",
            vertexCounts = mapOf("mesh" to 3),
            statics = listOf(SimBakedAxis("ParamBodyAngleY", floatArrayOf(-10f, 10f), mapOf("mesh" to List(2) { FloatArray(6) }))),
            modes = listOf(SimBakedMode(axis, 12f, 0.85f, "sway")),
            physics = physics,
            extraPhysics = listOf(physics.copy(id = "PhysicsSim_skirt_2", segments = emptyList())),
            fit = 0.92f, maxErrorPx = 3.5f, peak = 0.8f, clipped = 0f, jerk = 1.05f,
            inputs = listOf(SimInputCheck("ParamBodyAngleX", 14.2f, rigid = false, group = SimInputCheck.SIDEWAYS, forced = true)),
            visual = listOf(SimMotionCheck("Idle", SimVisualCheck.fromJson(buildJsonObject { put("dir", 0.95f); put("sign", 1f); put("amp", 0.98f) }))),
            method = "direct",
        )
        val validTopology = "v1:${"0".repeat(64)}"
        val fullSim = RigSimEdit(
            id = "preset_skirt",
            name = "Skirt",
            kind = SimKind.CLOTH,
            targets = listOf("mesh"),
            material = SimMaterial(mass = 0.9f, stretch = 0.97f, bend = 0.25f, damping = 1.4f, goal = 0.08f, slack = 0.04f, area = 0.25f, anisotropy = 0.35f),
            groups = mapOf(VertexGroupKind.PIN to "preset_pin", VertexGroupKind.MASS to "preset_mass"),
            glueRoles = mapOf("mesh|other" to GlueRole.PIN),
            inputs = listOf(PhysicsInput("ParamBodyAngleX", weight = 120f, type = PhysicsSourceType.X, reflect = true)),
            inputRanges = mapOf("ParamBodyAngleX" to SimInputRange(-10f, 10f)),
            enabled = false,
            modes = 3,
            vertical = true,
            staticInputs = listOf("ParamBodyAngleY"),
            keys = 7,
            blendShapes = true,
            autoBake = false,
            exaggeration = 1.6f,
            outputNames = mapOf("ParamSimSkirt_1" to "Skirt Sway"),
            outputs = mapOf("ParamSimSkirt_1" to SimOutput(id = "ParamSkirtSway", range = 45f, gain = 1.8f)),
            bake = bake,
            colliders = listOf(
                SimCollider(
                    mesh = "leg", a = 0, b = 2, radius = 14f, radiusB = 10f, friction = 0.35f,
                    mode = SimColliderMode.SIDE_ENVELOPE,
                    offsetAX = 1.5f, offsetAY = -2f, offsetBX = -1f, offsetBY = 3f,
                    stiffness = 0.7f, restitution = 0.15f, normalAngle = 45f,
                    openArcStart = 120f, openArcSweep = 90f, inside = true,
                    anchorAX = 0.25f, anchorAY = 0.1f, anchorBX = 0.75f, anchorBY = 0.9f,
                ),
            ),
            forcedInputs = listOf("ParamBodyAngleX"),
            trainingClips = mapOf("Idle" to 0.5f),
            textureDirections = listOf(SimMeshTextureDirections("mesh", validTopology, listOf(SimTriangleDirection(0, 1f, 0f)))),
            collisionPaint = listOf(SimMeshCollisionPaint("mesh", listOf(
                CollisionVertexPaint(0, CollisionVertexKind.SOLID, weight = 0.6f, rx = 0.1f, ry = 0.2f),
                CollisionVertexPaint(1, CollisionVertexKind.DIRECTED, weight = 1f, dirX = -1f, dirY = 0f, rx = 0.8f, ry = 0.9f),
            ))),
            walls = listOf(SimWallCollider(
                id = "wall-1", mesh = "leg", vertex = 1,
                points = listOf(0f, 0f, 10f, 0f, 10f, 12f),
                openSegments = listOf(1), twoSided = true, flipNormal = true,
                friction = 0.4f, stiffness = 0.8f, restitution = 0.1f,
                anchorX = 0.5f, anchorY = 0.5f,
            )),
        )
        val autoWeightsWithAndWithoutRest = buildJsonArray {
            addJsonObject {
                put("op", "vertex_group_put"); put("target", "mesh:mesh"); put("name", "preset_pin")
                put("kind", "pin"); putJsonArray("weights") { add(1f); add(0.5f); add(0f) }
                putJsonArray(RigSimulationWeights.REST_POSITIONS_KEY) { add(0f); add(0f); add(0.5f); add(0.5f); add(1f); add(1f) }
            }
            addJsonObject {
                put("op", "vertex_group_put"); put("target", "mesh:mesh"); put("name", "preset_mass")
                put("kind", "mass"); putJsonArray("weights") { add(0.6f); add(0.8f); add(1f) }
            }
        }
        val fullModifierConfig = JsonObject(fullSim.toJson() + ("automatic_weights" to autoWeightsWithAndWithoutRest))
        validateOperationSchema(fullModifierConfig, WorkspaceModifierSchemas.configuration("simulation"), "config")
        validateOperationSchema(JsonObject(fullModifierConfig - "bake"), WorkspaceModifierSchemas.configuration("simulation", summary = true), "config")

        val inspected = JsonObject((fullSim.copy(bake = null).toJson() - "bake") + buildJsonObject {
            putJsonObject("texture_direction_topology") { put("mesh", validTopology) }
            put("bake", bake.summary())
            put("bake_stale", false)
        })
        validateOperationSchema(inspected, WorkspaceSimulationResultSchemas.inspectedSimulation, "result")

        // Strictness guards: unknown fields and out-of-range rest_positions must still fail.
        assertFailsWith<WorkspaceValidationException> {
            val badWeight = JsonObject(autoWeightsWithAndWithoutRest[0].jsonObject + (RigSimulationWeights.REST_POSITIONS_KEY to JsonArray(listOf(JsonPrimitive(1.5f)))))
            validateOperationSchema(JsonObject(fullModifierConfig + ("automatic_weights" to JsonArray(listOf(badWeight)))),
                WorkspaceModifierSchemas.configuration("simulation"), "config")
        }
        assertFailsWith<WorkspaceValidationException> {
            val badObstacle = JsonObject(fullSim.colliders.single().toJson() + ("unknown_collider_field" to JsonPrimitive(true)))
            validateOperationSchema(JsonObject(fullModifierConfig + ("obstacles" to JsonArray(listOf(badObstacle)))),
                WorkspaceModifierSchemas.configuration("simulation"), "config")
        }

        // Verify simulation_put request schema accepts extended obstacles, collision_paint (array and null), and walls.
        HeadlessPresentation().use { presentation -> WorkspaceHost(presentation, temp.resolve("sim-put-schema")).use { host ->
            presentation.attach(host)
            WorkspaceOperations(host).use { operations ->
                val putSchema = operations.registry.definition("simulation_put").requestSchema
                val putRequest = buildJsonObject {
                    put("project_id", "project-1"); put("request_id", "sim-put-1")
                    put("state", "state-1"); put("id", fullSim.id)
                    put("obstacles", JsonArray(fullSim.colliders.map { it.toJson() }))
                    put(SimCollisionPaint.FIELD, SimCollisionPaint.encode(fullSim.collisionPaint))
                    put("walls", JsonArray(fullSim.walls.map { it.toJson() }))
                }
                validateOperationSchema(putRequest, putSchema)
                validateOperationSchema(JsonObject(putRequest + (SimCollisionPaint.FIELD to JsonNull)), putSchema)
            }
        } }
    }

    @Test fun physicsSchemasAcceptUnclampedCubismWeightsAndArbitrarySegmentCounts() {
        val edit = RigPhysicsEdit(
            id = "PhysicsCustom",
            name = "Custom",
            inputs = listOf(PhysicsInput("ParamX", weight = 150f, type = PhysicsSourceType.X, reflect = true)),
            outputs = listOf(PhysicsOutput("ParamOut", vertex = 1, scale = 2f, weight = 125f, type = PhysicsSourceType.ANGLE)),
            segments = List(RigPhysicsEdit.MAX_SEGMENTS + 4) { PhysicsSegment() },
        )
        validateOperationSchema(edit.toJson(), WorkspaceModifierSchemas.physics, "config")
        validateOperationSchema(edit.copy(segments = emptyList()).toJson(), WorkspaceModifierSchemas.physics, "config")
        val inspectedGroup = JsonObject(edit.toJson() + buildJsonObject {
            put("origin", "custom"); put("enabled", true); put("active", true)
        })
        validateOperationSchema(inspectedGroup, WorkspacePhysicsResultTypes.group, "result")
    }

    @org.junit.jupiter.api.Tag("integration")
    @Test fun mcpModifierStackPlanAndInspectSucceedEndToEndWithClothSimulationRestPositions() = kotlinx.coroutines.runBlocking {
        val baseFigure = io.github.psd2live.scenario.Characters.figure()
        // Flare the skirt as a trapezoid widening below the waist so ClothFit classifies it as loose cloth (reproducing issue #116).
        val canvasW = baseFigure.source.widthPx
        val canvasH = baseFigure.source.heightPx
        val flaredRgba = ByteArray(canvasW * canvasH * 4)
        for (y in 235 until 355) {
            val t = (y - 235) / 120f
            val halfW = (42f + 68f * t).toInt()
            for (x in (210 - halfW) until (210 + halfW)) {
                val o = (y * canvasW + x) * 4
                flaredRgba[o] = 180.toByte(); flaredRgba[o + 1] = 120.toByte(); flaredRgba[o + 2] = 210.toByte(); flaredRgba[o + 3] = (-1).toByte()
            }
        }
        val layers = baseFigure.source.layers.map { layer ->
            if (layer.id.raw == "skirt") io.github.psd2live.document.WorkspaceSourceLayer(
                layer.id, layer.name, layer.groupPath, layer.kind, layer.visible, layer.order,
                io.github.psd2live.document.art.LayerBounds(0, 0, canvasW, canvasH), layer.opacity,
                layer.clipped, layer.blend, layer.channelMask,
                io.github.psd2live.document.art.LayerRaster(canvasW, canvasH, flaredRgba),
                null, null, false,
            ) else layer
        }
        val artwork = baseFigure.copy(source = io.github.psd2live.document.WorkspaceSourceArt(canvasW, canvasH, layers, baseFigure.source.groups)).withIngestedAssets()
        val empty = artwork.copy(rigEdits = io.github.psd2live.document.RigEditOverlay(modifierStack = RigModifierStack().toJson()))
        val (initialized, model) = WorkspacePresetInitialization.prepare(
            empty, WorkspaceRasterWork.Direct,
            choices = WorkspaceInitialPreset(clothing = true, motionBasic = false, motionSkeleton = false, skeleton = false),
        )
        val stack = RigModifierStack.fromJson(requireNotNull(initialized.rigEdits.modifierStack))
        val clothSim = stack.instances.first { it.type == "simulation" }
        val autoWeights = clothSim.config.getValue("automatic_weights").jsonArray
        assertTrue(autoWeights.any { RigSimulationWeights.REST_POSITIONS_KEY in it.jsonObject },
            "Expected clothing preset simulation to persist automatic_weights[*].rest_positions")

        // Also enrich the simulation modifier with extended obstacle, collision paint, and wall to prove E2E registry parity.
        val simEdit = RigSimEdit.fromJson(clothSim.config)
        val obstacleMesh = model.rig.puppet.drawables.first { it.id.raw !in simEdit.targets && it.mesh != null }.id.raw
        val enrichedSim = simEdit.copy(
            colliders = listOf(SimCollider(
                mesh = obstacleMesh, a = 0, b = 1, radius = 12f, radiusB = 8f, friction = 0.25f,
                mode = SimColliderMode.SIDE_ENVELOPE, offsetAX = 2f, stiffness = 0.8f,
                anchorAX = 0.3f, anchorAY = 0.2f, anchorBX = 0.7f, anchorBY = 0.8f,
            )),
            collisionPaint = listOf(SimMeshCollisionPaint(simEdit.targets.first(), listOf(
                CollisionVertexPaint(0, CollisionVertexKind.DIRECTED, weight = 0.9f, dirX = -1f, dirY = 0f, rx = 0.2f, ry = 0.4f),
            ))),
            walls = listOf(SimWallCollider(
                id = "hem-wall", mesh = obstacleMesh, vertex = 0, points = listOf(0f, 0f, 20f, 0f),
                twoSided = true, anchorX = 0.5f, anchorY = 0.5f,
            )),
        )
        val enrichedStack = stack.update(clothSim.id) { inst ->
            JsonObject(inst.config.filterKeys { it == "automatic_weights" } + enrichedSim.toJson()).let { inst.copy(config = it) }
        }
        val enrichedDoc = initialized.copy(rigEdits = initialized.rigEdits.copy(modifierStack = enrichedStack.toJson()))
        val archive = io.github.psd2live.scenario.Studio(temp.resolve("studio")).use { it.open(enrichedDoc).save() }

        HeadlessPresentation().use { presentation -> WorkspaceHost(presentation, temp.resolve("mcp-sim-e2e")).use { host ->
            presentation.attach(host)
            host.openProjectAt(archive, discardUnsaved = true)
            val reopenedModel = requireNotNull(host.captureQueries().hitAreaModel())
            WorkspaceOperations(host).use { operations ->
                val ctx = WorkspaceOperationContext(io.github.psd2live.project.MutationAuthor.AGENT)
                // 1. Exact #116 reproduction path: invoke modifier_stack through WorkspaceOperationRegistry (validates output contract).
                val stackResult = operations.registry.invoke("modifier_stack", JsonObject(emptyMap()), ctx).data
                assertTrue(stackResult.getValue("entries").jsonArray.any { it.jsonObject.getValue("id").jsonPrimitive.content == clothSim.id })

                // 2. modifier_plan for a fresh simulation preset also emits rest_positions and must pass output validation.
                val meshTargets = buildJsonArray {
                    reopenedModel.rig.puppet.drawables.filter { it.mesh != null }.forEach { d ->
                        addJsonObject { put("kind", "mesh"); put("id", d.id.raw) }
                    }
                }
                val planResult = operations.registry.invoke("modifier_plan", buildJsonObject {
                    put("type", "simulation"); put("preset", "front_hair"); put("targets", meshTargets)
                }, ctx).data
                val plannedEntries = planResult.getValue("entries").jsonArray
                assertTrue(plannedEntries.isNotEmpty())
                assertTrue(plannedEntries.first().jsonObject.getValue("config").jsonObject
                    .getValue("automatic_weights").jsonArray.any { RigSimulationWeights.REST_POSITIONS_KEY in it.jsonObject })

                // 3. workspace_inspect(scope="simulations") must accept extended obstacles, collision_paint, and walls.
                val inspectResult = operations.registry.invoke("workspace_inspect", buildJsonObject {
                    put("scope", "simulations")
                }, ctx).data
                assertTrue(inspectResult.getValue("simulations").jsonArray.isNotEmpty())
            }
        } }
    }

    @org.junit.jupiter.api.Tag("integration")
    @Test fun modifierJobsAndDiscriminatedSchemasParticipateInTheOrdinaryAtomicBatchContract() {
        HeadlessPresentation().use { presentation -> WorkspaceHost(presentation, temp.resolve("store")).use { host ->
            presentation.attach(host)
            WorkspaceOperations(host).use { operations ->
                val members = batchMemberSchemas(operations.registry)
                for (id in WorkspaceModifierEdits.supported + WorkspaceShadowEdits.supported) {
                    val definition = operations.registry.definition(id)
                    assertTrue(definition.jobBacked && definition.batchable)
                    assertNotNull(definition.jobResultSchema)
                    assertNotNull(members[id])
                }
                for (type in WorkspaceModifierSchemas.types) {
                    val request = addition(type)
                    validateOperationSchema(JsonObject(request - "state"), members.getValue("modifier_add"))
                    assertFailsWith<WorkspaceValidationException> { validateOperationSchema(request, members.getValue("modifier_add")) }
                }
                val group = buildJsonObject {
                    put("group", "recommended"); put("entries", JsonArray(listOf(JsonObject(addition("motion") - "state"))))
                }
                validateOperationSchema(group, members.getValue("modifier_add_group"))
                val catalog = buildJsonObject {
                    put("baselines", JsonArray(emptyList())); put("presets", JsonArray(emptyList())); put("groups", JsonArray(emptyList()))
                    putJsonArray("types") { RigModifierAlgorithms.registry.definitions.forEach { entry ->
                    addJsonObject { put("type", entry.type); put("version", entry.version)
                        put("provides", JsonArray(entry.provides.map(::JsonPrimitive)));
                        put("requires", JsonArray(entry.requires.map(::JsonPrimitive))); put("exclusive_family", JsonNull) }
                } } }
                validateOperationSchema(catalog, operations.registry.definition("modifier_catalog").resultSchema, "result")
                val tools = io.github.psd2live.agent.AgentToolCatalog(operations.registry, host, io.github.psd2live.agent.AgentToolProfile.CORE)
                assertNotNull(tools.tools["modifier"], "the ordinary core profile must publish the modifier family")
            }
        } }
    }
}
