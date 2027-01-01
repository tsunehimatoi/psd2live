/**
 * Verifies bundled part and non-part plugin manifests declare explicit creates/modifies
 * without wildcards and fold legacy stacks non-destructively into unified parts.
 */
package io.github.psd2live.core.modifier

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val manifestTestJson = Json { ignoreUnknownKeys = true }

class PartPluginsAndSimulationTest {
    @Test
    fun `eye and brow part plugins ship bundled manifests and fold non-destructively`() {
        val eye = assertNotNull(BundledAlgorithmArtifacts.find("eye", 1))
        val eyeAlg = eye.manifest.algorithms.single()
        assertEquals("base:eye", eyeAlg.exclusiveFamily)
        assertTrue(setOf("eye/fitted", "eye/legacy").all { it in eyeAlg.provides })
        assertTrue("*" !in eyeAlg.creates && "*" !in eyeAlg.modifies)
        assertTrue(eyeAlg.creates.containsAll(listOf("parameters", "warpDeformers", "physicsGroups")))
        assertTrue(eyeAlg.modifies.containsAll(listOf("mesh.offsets", "mesh.opacity")))

        val brow = assertNotNull(BundledAlgorithmArtifacts.find("brow", 1))
        val browAlg = brow.manifest.algorithms.single()
        assertEquals("base:brow", browAlg.exclusiveFamily)
        assertTrue(setOf("brow/fitted", "brow/legacy").all { it in browAlg.provides })
        assertTrue("*" !in browAlg.creates && "*" !in browAlg.modifies)
        assertTrue(browAlg.creates.containsAll(listOf("parameters", "warpDeformers", "physicsGroups")))
        assertTrue(browAlg.modifies.containsAll(listOf("mesh.offsets", "deformer.keyforms")))

        val targets = listOf(ModifierTarget("mesh", "mesh.eye.l"))
        val browTargets = listOf(ModifierTarget("mesh", "mesh.brow.l"))
        val instances = listOf(
            RigModifierInstance("scaffold-1", "rig.scaffold", 2, targets + browTargets),
            RigModifierInstance("eye-1", "eye/fitted", 1, targets, config = buildJsonObject { put("scaffold", "scaffold-1") }),
            RigModifierInstance("eye-wide-1", "eye.wide", 1, targets, config = buildJsonObject { put("scaffold", "scaffold-1"); put("base", "eye-1") }),
            RigModifierInstance("eye-smile-1", "eye.smile", 1, targets, config = buildJsonObject { put("scaffold", "scaffold-1"); put("base", "eye-1") }),
            RigModifierInstance("brow-1", "brow/fitted", 1, browTargets, config = buildJsonObject { put("scaffold", "scaffold-1") }),
            RigModifierInstance("brow-shape-1", "brow.shape", 1, browTargets, config = buildJsonObject { put("scaffold", "scaffold-1"); put("base", "brow-1") }),
        )
        val eyeFold = RigPartFolding.foldEye(instances).single()
        assertEquals("eye", eyeFold.folded.type)
        assertEquals("fitted", eyeFold.folded.config.getValue("mode").jsonPrimitive.content)
        assertEquals(setOf("eye-1", "eye-wide-1", "eye-smile-1"), eyeFold.sourceIds)

        val browFold = RigPartFolding.foldBrow(instances).single()
        assertEquals("brow", browFold.folded.type)
        assertEquals("fitted", browFold.folded.config.getValue("mode").jsonPrimitive.content)
        assertEquals(setOf("brow-1", "brow-shape-1"), browFold.sourceIds)

        assertEquals(listOf("rig.scaffold", "eye", "brow"), RigPartFolding.foldAll(instances).map { it.type })
    }

    @Test
    fun `face body and hair part plugins ship bundled manifests with explicit creates and modifies`() {
        val face = assertNotNull(BundledAlgorithmArtifacts.find("face", 1))
        val faceAlg = face.manifest.algorithms.single()
        assertEquals("base:face", faceAlg.exclusiveFamily)
        assertTrue(setOf("face/fitted", "face/legacy").all { it in faceAlg.provides })
        assertTrue("*" !in faceAlg.creates && "*" !in faceAlg.modifies)
        assertTrue(faceAlg.creates.containsAll(listOf("parameters", "warpDeformers", "rotationDeformers")))

        val body = assertNotNull(BundledAlgorithmArtifacts.find("body", 1))
        val bodyAlg = body.manifest.algorithms.single()
        assertEquals("base:body", bodyAlg.exclusiveFamily)
        assertTrue("body/legacy" in bodyAlg.provides)
        assertTrue("*" !in bodyAlg.creates && "*" !in bodyAlg.modifies)
        assertTrue(bodyAlg.creates.containsAll(listOf("parameters", "warpDeformers", "physicsGroups")))

        val hair = assertNotNull(BundledAlgorithmArtifacts.find("hair", 1))
        val hairAlg = hair.manifest.algorithms.single()
        assertEquals("base:hair", hairAlg.exclusiveFamily)
        assertTrue(setOf("hair/chains", "hair/legacy").all { it in hairAlg.provides })
        assertTrue("*" !in hairAlg.creates && "*" !in hairAlg.modifies)
        assertTrue(hairAlg.creates.containsAll(listOf("parameters", "warpDeformers", "physicsGroups")))
    }

    @Test
    fun `all builtin non-part plugins ship bundled manifests with explicit creates and modifies`() {
        val bundledIds = listOf(
            "rig.scaffold" to 2,
            "physics" to 1,
            "motion" to 1,
            "swing" to 1,
            "simulation" to 1,
            "outfit.skirt" to 1,
            "outfit.ribbons" to 1,
            "outfit.creature" to 1,
            "expression.cheek" to 1,
            "expression.gloom" to 1,
            "expression.toggles" to 1,
            "face.skin-clip" to 1,
            "eye.see-through" to 1,
            "brow.see-through" to 1,
            "mesh.split" to 1,
        )
        for ((id, version) in bundledIds) {
            val bundled = assertNotNull(BundledAlgorithmArtifacts.find(id, version), "Missing bundled plugin $id@$version")
            val alg = bundled.manifest.algorithms.single()
            assertTrue("*" !in alg.creates && "*" !in alg.modifies, "$id@$version must not use wildcard creates/modifies")
            assertTrue(
                alg.creates.isNotEmpty() || alg.modifies.isNotEmpty(),
                "$id@$version must declare at least one creates or modifies target",
            )
        }
    }

    @Test
    fun `native-core manifest declares explicit writes creates and modifies without wildcards`() {
        val manifestFile = java.io.File("extensions/native-core/plugin.manifest.json")
        assertTrue(manifestFile.isFile, "Expected extensions/native-core/plugin.manifest.json")
        val root = manifestTestJson.parseToJsonElement(manifestFile.readText()).jsonObject
        val algorithms = root.getValue("algorithms").jsonArray.map {
            manifestTestJson.decodeFromJsonElement<ModifierPluginAlgorithm>(it)
        }
        assertTrue(algorithms.isNotEmpty())
        for (alg in algorithms) {
            assertTrue("*" !in alg.reads, "${alg.type}@${alg.version} must not use wildcard reads")
            assertTrue("*" !in alg.writes, "${alg.type}@${alg.version} must not use wildcard writes")
            assertTrue("*" !in alg.creates && "*" !in alg.modifies, "${alg.type}@${alg.version} must not use wildcard creates/modifies")
            assertTrue(
                alg.creates.isNotEmpty() || alg.modifies.isNotEmpty(),
                "${alg.type}@${alg.version} must declare at least one creates or modifies target",
            )
        }
    }

    @Test
    fun `legacy face body and hair stacks fold non-destructively into unified part instances`() {
        val targets = listOf(ModifierTarget("mesh", "mesh.head"))
        val instances = listOf(
            RigModifierInstance("scaffold-1", "rig.scaffold", 2, targets),
            RigModifierInstance("face-1", "face/fitted", 1, targets, config = buildJsonObject { put("scaffold", "scaffold-1") }),
            RigModifierInstance("neck-1", "face.neck", 1, targets, config = buildJsonObject {
                put("scaffold", "scaffold-1")
                putJsonObject("dependencies") { put("face/legacy", "face-1") }
            }),
            RigModifierInstance("body-1", "body/legacy", 1, targets, config = buildJsonObject { put("scaffold", "scaffold-1") }),
            RigModifierInstance("bust-1", "body.bust", 1, targets, config = buildJsonObject {
                put("scaffold", "scaffold-1")
                putJsonObject("dependencies") { put("body/legacy", "body-1"); put("face/legacy", "face-1") }
            }),
            RigModifierInstance("hair-1", "hair/chains", 1, targets, config = buildJsonObject {
                put("scaffold", "scaffold-1")
                putJsonObject("dependencies") { put("body/legacy", "body-1"); put("face/legacy", "face-1") }
            }),
        )

        val face = RigPartFolding.foldFace(instances).single()
        assertEquals("face", face.folded.type)
        assertEquals("fitted", face.folded.config.getValue("mode").jsonPrimitive.content)
        assertEquals("true", face.folded.config.getValue("neck").jsonPrimitive.content)
        assertEquals(setOf("face-1", "neck-1"), face.sourceIds)

        val body = RigPartFolding.foldBody(instances).single()
        assertEquals("body", body.folded.type)
        assertEquals("legacy", body.folded.config.getValue("mode").jsonPrimitive.content)
        assertEquals("true", body.folded.config.getValue("bust").jsonPrimitive.content)
        assertEquals(setOf("body-1", "bust-1"), body.sourceIds)

        val hair = RigPartFolding.foldHair(instances).single()
        assertEquals("hair", hair.folded.type)
        assertEquals("chains", hair.folded.config.getValue("mode").jsonPrimitive.content)
        assertEquals(setOf("hair-1"), hair.sourceIds)

        val foldedAll = RigPartFolding.foldAll(instances)
        assertEquals(listOf("rig.scaffold", "face", "body", "hair"), foldedAll.map { it.type })
    }
}
