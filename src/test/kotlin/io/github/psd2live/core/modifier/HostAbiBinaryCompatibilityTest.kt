package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.*
import kotlin.jvm.internal.DefaultConstructorMarker
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostAbiBinaryCompatibilityTest {
    private val lookup = MethodHandles.publicLookup()

    @Test
    fun rigIrLegacy19FieldConstructorAndCopyDefaultPreserveBonesAndSlices() {
        val ctorType = MethodType.methodType(
            Void.TYPE,
            Canvas::class.java,
            List::class.java, List::class.java, List::class.java, List::class.java,
            List::class.java, List::class.java, String::class.java, List::class.java,
            List::class.java, List::class.java, RenderGroup::class.java, Textures::class.java,
            Physics::class.java, List::class.java, Map::class.java, Authoring::class.java,
            AdvancedIR::class.java, List::class.java,
            Int::class.javaPrimitiveType, DefaultConstructorMarker::class.java,
        )
        val ctor = lookup.findConstructor(RigIR::class.java, ctorType)
        // Only canvas and parameters supplied; bits 2..18 set in default mask.
        val mask = ((1 shl 19) - 1) and 0b11.inv()
        val created = ctor.invokeWithArguments(
            Canvas(100f, 200f), emptyList<Parameter>(),
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            mask, null,
        ) as RigIR
        assertEquals(Canvas(100f, 200f), created.canvas)
        assertTrue(created.bones.isEmpty())
        assertTrue(created.surfaceSlices.isEmpty())

        val copyType = MethodType.methodType(
            RigIR::class.java,
            RigIR::class.java,
            Canvas::class.java,
            List::class.java, List::class.java, List::class.java, List::class.java,
            List::class.java, List::class.java, String::class.java, List::class.java,
            List::class.java, List::class.java, RenderGroup::class.java, Textures::class.java,
            Physics::class.java, List::class.java, Map::class.java, Authoring::class.java,
            AdvancedIR::class.java, List::class.java,
            Int::class.javaPrimitiveType, Any::class.java,
        )
        val copyDefault = lookup.findStatic(RigIR::class.java, "copy\$default", copyType)
        val bone = Bone(id = "bone_1", name = "Bone 1")
        val slice = SurfaceSlice(id = "slice_1", name = "Slice 1", meshId = "m1", indices = Ints.values(0, 1, 2))
        val withNewFields = created.copy(bones = listOf(bone), surfaceSlices = listOf(slice))
        // Replace only rootPart (bit 7) via legacy 19-arg copy$default.
        val copyMask = ((1 shl 19) - 1) and (1 shl 7).inv()
        val copied = copyDefault.invokeWithArguments(
            withNewFields,
            null, null, null, null, null, null, null, "part_root",
            null, null, null, null, null, null, null, null, null, null, null,
            copyMask, null,
        ) as RigIR
        assertEquals("part_root", copied.rootPart)
        assertEquals(listOf(bone), copied.bones)
        assertEquals(listOf(slice), copied.surfaceSlices)
    }

    @Test
    fun meshLegacy22FieldConstructorAndCopyDefaultPreserveInfluences() {
        val ctorType = MethodType.methodType(
            Void.TYPE,
            String::class.java, String::class.java, String::class.java,
            ColorBlend::class.java, AlphaBlend::class.java, List::class.java,
            Boolean::class.javaPrimitiveType, MeshGeometry::class.java, KeyGrid::class.java,
            Map::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Rgb::class.java, Rgb::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            String::class.java, Int::class.javaPrimitiveType, String::class.java,
            List::class.java, String::class.java,
            Int::class.javaPrimitiveType, DefaultConstructorMarker::class.java,
        )
        val ctor = lookup.findConstructor(Mesh::class.java, ctorType)
        // Supply id(0), name(1), parent(2), geometry(7), offsets(8); default all other bits.
        val mask = ((1 shl 22) - 1) and ((1 shl 0) or (1 shl 1) or (1 shl 2) or (1 shl 7) or (1 shl 8)).inv()
        val created = ctor.invokeWithArguments(
            "m1", "Mesh 1", null,
            null, null, null, false, null, null,
            null, 0f, 0f, null, null, false, false, false, null, 0, null, null, null,
            mask, null,
        ) as Mesh
        assertEquals("m1", created.id)
        assertEquals(1f, created.opacity)
        assertTrue(created.influences.isEmpty())

        val copyType = MethodType.methodType(
            Mesh::class.java,
            Mesh::class.java,
            String::class.java, String::class.java, String::class.java,
            ColorBlend::class.java, AlphaBlend::class.java, List::class.java,
            Boolean::class.javaPrimitiveType, MeshGeometry::class.java, KeyGrid::class.java,
            Map::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Rgb::class.java, Rgb::class.java,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            String::class.java, Int::class.javaPrimitiveType, String::class.java,
            List::class.java, String::class.java,
            Int::class.javaPrimitiveType, Any::class.java,
        )
        val copyDefault = lookup.findStatic(Mesh::class.java, "copy\$default", copyType)
        val influence = DeformInfluence(source = InfluenceSource.Bone("b1"), weights = Floats.values(1f))
        val withInfluence = created.copy(influences = listOf(influence))
        // Change opacity (bit 11) via legacy 22-arg copy$default.
        val copyMask = ((1 shl 22) - 1) and (1 shl 11).inv()
        val copied = copyDefault.invokeWithArguments(
            withInfluence,
            null, null, null, null, null, null, false, null, null,
            null, 0f, 0.5f, null, null, false, false, false, null, 0, null, null, null,
            copyMask, null,
        ) as Mesh
        assertEquals(0.5f, copied.opacity)
        assertEquals(listOf(influence), copied.influences)
    }

    @Test
    fun physicsDeformInfluenceAdvancedIrAndModelChangesLegacySignaturesPreserveNewFields() {
        // Physics 2-field <init> and copy$default
        val physCtor = lookup.findConstructor(
            Physics::class.java,
            MethodType.methodType(Void.TYPE, List::class.java, Float::class.javaObjectType, Int::class.javaPrimitiveType, DefaultConstructorMarker::class.java),
        )
        val phys = physCtor.invokeWithArguments(null, null, 0b11, null) as Physics
        assertEquals(-1f, phys.gravityY)

        val physCopy = lookup.findStatic(
            Physics::class.java,
            "copy\$default",
            MethodType.methodType(Physics::class.java, Physics::class.java, List::class.java, Float::class.javaObjectType, Int::class.javaPrimitiveType, Any::class.java),
        )
        val customPhys = phys.copy(gravityX = 0.25f, windX = 0.5f)
        val copiedPhys = physCopy.invokeWithArguments(customPhys, null, 60f, 0b01, null) as Physics
        assertEquals(60f, copiedPhys.fps)
        assertEquals(0.25f, copiedPhys.gravityX)
        assertEquals(0.5f, copiedPhys.windX)

        // DeformInfluence 12-field copy$default preserves intensityModulators
        val inflCopy = lookup.findStatic(
            DeformInfluence::class.java,
            "copy\$default",
            MethodType.methodType(
                DeformInfluence::class.java, DeformInfluence::class.java,
                InfluenceSource::class.java, Floats::class.java, InfluenceBlendMode::class.java,
                Ints::class.java, Float::class.javaPrimitiveType, List::class.java,
                Floats::class.java, KeyGrid::class.java, List::class.java,
                String::class.java, String::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Any::class.java,
            ),
        )
        val mod = IntensityModulator(base = 0.75f)
        val infl = DeformInfluence(
            source = InfluenceSource.Bone("b1"),
            weights = Floats.values(1f),
            intensityModulators = listOf(mod),
        )
        val inflMask = ((1 shl 12) - 1) and (1 shl 4).inv() // change intensity (bit 4)
        val copiedInfl = inflCopy.invokeWithArguments(
            infl, null, null, null, null, 0.5f, null, null, null, null, null, null, 0, inflMask, null,
        ) as DeformInfluence
        assertEquals(0.5f, copiedInfl.intensity)
        assertEquals(listOf(mod), copiedInfl.intensityModulators)

        // AdvancedIR 6-field and 10-field copy$default preserve wallColliders and touchPolicies
        val wall = WallColliderIR(id = "w1", points = Floats.values(0f, 0f, 10f, 0f))
        val adv = AdvancedIR(touchPolicies = mapOf("m1" to 1), wallColliders = listOf(wall))
        val advCopy6 = lookup.findStatic(
            AdvancedIR::class.java,
            "copy\$default",
            MethodType.methodType(
                AdvancedIR::class.java, AdvancedIR::class.java,
                List::class.java, List::class.java, List::class.java, List::class.java, List::class.java, PoseIR::class.java,
                Int::class.javaPrimitiveType, Any::class.java,
            ),
        )
        val copiedAdv6 = advCopy6.invokeWithArguments(
            adv, null, null, null, null, listOf(HitAreaIR("h1", "Head", listOf("m1"))), null,
            ((1 shl 6) - 1) and (1 shl 4).inv(), null,
        ) as AdvancedIR
        assertEquals(listOf(wall), copiedAdv6.wallColliders)
        assertEquals(mapOf("m1" to 1), copiedAdv6.touchPolicies)

        val advCopy10 = lookup.findStatic(
            AdvancedIR::class.java,
            "copy\$default",
            MethodType.methodType(
                AdvancedIR::class.java, AdvancedIR::class.java,
                List::class.java, List::class.java, List::class.java, List::class.java, List::class.java, PoseIR::class.java,
                Map::class.java, LogicGraphIR::class.java, List::class.java, List::class.java,
                Int::class.javaPrimitiveType, Any::class.java,
            ),
        )
        val copiedAdv10 = advCopy10.invokeWithArguments(
            adv, null, null, null, null, null, null, mapOf("m2" to 2), null, null, null,
            ((1 shl 10) - 1) and (1 shl 6).inv(), null,
        ) as AdvancedIR
        assertEquals(listOf(wall), copiedAdv10.wallColliders)
        assertEquals(mapOf("m2" to 2), copiedAdv10.touchPolicies)

        // ModifierModelChanges 21-field <init> and copy$default preserve bones and surfaceSlices
        val changesCtor = lookup.findConstructor(
            ModifierModelChanges::class.java,
            MethodType.methodType(
                Void.TYPE,
                ModifierObjectChanges::class.java, ModifierObjectChanges::class.java, ModifierObjectChanges::class.java,
                ModifierObjectChanges::class.java, ModifierObjectChanges::class.java, ModifierObjectChanges::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, List::class.java,
                Int::class.javaPrimitiveType, DefaultConstructorMarker::class.java,
            ),
        )
        val createdChanges = changesCtor.invokeWithArguments(
            null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            (1 shl 21) - 1, null,
        ) as ModifierModelChanges
        assertTrue(createdChanges.bones.isEmpty)
        assertTrue(createdChanges.surfaceSlices.isEmpty)

        val changesCopy = lookup.findStatic(
            ModifierModelChanges::class.java,
            "copy\$default",
            MethodType.methodType(
                ModifierModelChanges::class.java, ModifierModelChanges::class.java,
                ModifierObjectChanges::class.java, ModifierObjectChanges::class.java, ModifierObjectChanges::class.java,
                ModifierObjectChanges::class.java, ModifierObjectChanges::class.java, ModifierObjectChanges::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, ModifierFieldChange::class.java,
                ModifierFieldChange::class.java, ModifierFieldChange::class.java, List::class.java,
                Int::class.javaPrimitiveType, Any::class.java,
            ),
        )
        val bone = Bone(id = "b1", name = "Bone 1")
        val withBone = createdChanges.copy(bones = ModifierObjectChanges(added = listOf(bone)))
        val copiedChanges = changesCopy.invokeWithArguments(
            withBone,
            null, null, null, null, null, null,
            null, null, null, null, null, ModifierFieldChange<String?>(null, "root"),
            null, null, null, null, null, null, null, null, null,
            ((1 shl 21) - 1) and (1 shl 11).inv(), null,
        ) as ModifierModelChanges
        assertEquals(listOf(bone), copiedChanges.bones.added)
        assertEquals("root", copiedChanges.rootPart?.after)
    }

    @Test
    fun inProcessRuntimeWrapsLinkageErrorSoEvaluatorIsolatesFailure() {
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        val workDir = Files.createTempDirectory("abi-linkage-test-")
        val prefs = Preferences.userRoot().node("abi-linkage-test/" + UUID.randomUUID())
        val store = ModifierPluginStore(workDir.resolve("installed"), prefs)
        val runtime = InProcessPluginRuntime(shadowBaseDir = workDir.resolve("shadow"))
        try {
            val srcDir = Files.createDirectories(workDir.resolve("src/com/example/broken"))
            val classesDir = Files.createDirectories(workDir.resolve("classes"))
            val srcFile = srcDir.resolve("BrokenAbiModule.java")
            Files.writeString(
                srcFile,
                """
                package com.example.broken;

                import io.github.psd2live.core.modifier.*;
                import io.github.psd2live.format.model.RigIR;
                import kotlin.Unit;
                import kotlin.jvm.functions.Function0;

                public final class BrokenAbiModule implements InProcessModifierModule {
                    @Override
                    public ModifierAlgorithmPlugin resolve(String algorithmType, int version) {
                        if (!"com.example.broken/fail".equals(algorithmType) || version != 1) return null;
                        return new ModifierAlgorithmPlugin() {
                            @Override
                            public RigIR evaluate(RigIR input, RigModifierInstance instance, Function0<Unit> checkpoint) {
                                throw new NoSuchMethodError("simulated host ABI mismatch");
                            }
                        };
                    }
                }
                """.trimIndent(),
            )
            val errOut = java.io.ByteArrayOutputStream()
            val rc = compiler.run(
                null, null, errOut,
                "-cp", System.getProperty("java.class.path"),
                "-d", classesDir.toString(),
                srcFile.toString(),
            )
            assertEquals(0, rc, errOut.toString(Charsets.UTF_8))

            val jarPath = workDir.resolve("plugin.jar")
            JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
                val cls = classesDir.resolve("com/example/broken/BrokenAbiModule.class")
                jar.putNextEntry(JarEntry("com/example/broken/BrokenAbiModule.class"))
                jar.write(Files.readAllBytes(cls))
                jar.closeEntry()
                val anon = classesDir.resolve("com/example/broken/BrokenAbiModule\$1.class")
                jar.putNextEntry(JarEntry("com/example/broken/BrokenAbiModule\$1.class"))
                jar.write(Files.readAllBytes(anon))
                jar.closeEntry()
            }
            val jarBytes = Files.readAllBytes(jarPath)
            val jarHash = ModifierPluginStore.hash(jarBytes)
            val manifestJson = """
                {
                  "protocol": 1,
                  "id": "com.example.broken",
                  "version": "1.0.0",
                  "name": "Broken ABI Test",
                  "runtimeMode": "jvm-inprocess-v1",
                  "entrypointClass": "com.example.broken.BrokenAbiModule",
                  "commands": {},
                  "files": { "plugin.jar": "$jarHash" },
                  "algorithms": [
                    {
                      "type": "com.example.broken/fail",
                      "version": 1,
                      "name": "Fail",
                      "targets": ["mesh"],
                      "reads": ["mesh"],
                      "writes": ["mesh"],
                      "configSchema": { "type": "object" },
                      "defaults": {}
                    }
                  ]
                }
            """.trimIndent()
            val zipPath = workDir.resolve("broken.p2lplugin")
            ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
                zip.putNextEntry(ZipEntry("plugin.json"))
                zip.write(manifestJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("plugin.jar"))
                zip.write(jarBytes)
                zip.closeEntry()
            }
            val installed = store.install(zipPath.toString())
            val algorithm = installed.manifest.algorithms.single()
            val rig = RigIR(Canvas(64f, 64f), emptyList())
            val instance = RigModifierInstance(
                id = "mod-broken",
                type = algorithm.type,
                version = algorithm.version,
                targets = listOf(ModifierTarget("mesh", "m1")),
                enabled = true,
                config = JsonObject(emptyMap()),
                plugin = installed.reference,
            )

            val thrown = assertFailsWith<IllegalStateException> {
                runtime.evaluate(installed, algorithm, rig, instance, checkpoint = {}, store = store)
            }
            assertIs<NoSuchMethodError>(thrown.cause)
            assertNotNull(thrown.message)
            assertTrue(thrown.message!!.contains("com.example.broken@1.0.0"))
        } finally {
            runtime.close()
            prefs.removeNode()
            ModifierPluginStore.deleteTree(workDir)
        }
    }

    @Test
    fun canonicalAbiComponentPositionsEnumOrdinalsAndHostClassIsolation() {
        val changes = ModifierModelChanges()
        val comp21Method = ModifierModelChanges::class.java.getMethod("component21")
        assertEquals(List::class.java, comp21Method.returnType, "ModifierModelChanges.component21() must remain rasters (List)")
        assertEquals(changes.rasters, comp21Method.invoke(changes))

        val surf = DynamicSurfaceIR("s1", "m1")
        val adv = AdvancedIR(dynamicSurfaces = listOf(surf))
        assertEquals(listOf(surf), adv.component10(), "AdvancedIR.component10() must remain dynamicSurfaces")

        val infl = DeformInfluence(source = InfluenceSource.Bone("b1"), weights = Floats.values(1f), order = 7)
        assertEquals(7, infl.component12(), "DeformInfluence.component12() must remain order")

        assertEquals(0, io.github.psd2live.algorithms.physics.PhysicsSourceType.X.ordinal)
        assertEquals(1, io.github.psd2live.algorithms.physics.PhysicsSourceType.ANGLE.ordinal)
        assertEquals(2, io.github.psd2live.algorithms.physics.PhysicsSourceType.Y.ordinal)

        val shadowDir = Files.createTempDirectory("abi-isolation-test-")
        val loader = InProcessPluginRuntime.PluginClassLoader(emptyArray(), javaClass.classLoader, shadowDir)
        try {
            assertFailsWith<ClassNotFoundException> {
                loader.loadClass(InProcessPluginRuntime::class.java.name)
            }
            assertEquals(RigIR::class.java, loader.loadClass(RigIR::class.java.name))
        } finally {
            loader.close()
            ModifierPluginStore.deleteTree(shadowDir)
        }
    }
}
