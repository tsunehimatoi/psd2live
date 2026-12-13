// Shadow algorithm: uses RigIR and :format-eval; not part of the MIT format/API modules.
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    `java-library`
    kotlin("jvm")
    kotlin("plugin.serialization")
}

group = "io.github.psd2live.algorithms"
version = "1.0.0"
kotlin { jvmToolchain(25) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
    api(project(":format-eval"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}

val mainJar = tasks.named<Jar>("jar")

private data class ShadowManifestSpec(
    val slug: String,
    val alias: String,
    val name: String,
    val reads: String,
    val writes: String,
    val composableKinds: String,
)

private val shadowSpecs = listOf(
    ShadowManifestSpec(
        slug = "shadow-world",
        alias = "shadow.world",
        name = "World Light",
        reads = "",
        writes = "",
        composableKinds = "",
    ),
    ShadowManifestSpec(
        slug = "shadow-cast",
        alias = "shadow.cast",
        name = "Cast Shadow",
        reads = "\"*\"",
        writes = "\"mesh\",\"part\",\"deformer\",\"hierarchy\",\"parameter\",\"textures\",\"authoring\"",
        composableKinds = "\"mesh\",\"part\",\"deformer\",\"hierarchy\"",
    ),
    ShadowManifestSpec(
        slug = "shadow-form",
        alias = "shadow.form",
        name = "Form Shadow",
        reads = "\"*\"",
        writes = "\"mesh\",\"part\",\"deformer\",\"hierarchy\",\"parameter\",\"textures\",\"authoring\"",
        composableKinds = "\"mesh\",\"part\",\"deformer\",\"hierarchy\"",
    ),
)

tasks.register("pluginPackages") {
    val jarFile = mainJar.flatMap { it.archiveFile }
    val output = layout.buildDirectory.dir("plugin-packages")
    val templates = LinkedHashMap<String, String>().apply {
        for (spec in shadowSpecs) {
            val pkgId = "builtin." + HexFormat.of().formatHex(spec.alias.toByteArray(Charsets.UTF_8)) + ".v1"
            put(spec.slug, """
                {"protocol":1,"id":"$pkgId","version":"1.0.0","name":"${spec.name}",
                 "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.shadow.ShadowPluginModule",
                 "commands":{},"files":{"shadow-runtime.jar":"__DIGEST__"},
                 "algorithms":[{"type":"$pkgId/${spec.alias.substringAfterLast('.')}","aliases":["${spec.alias}"],"version":1,"name":"${spec.name}","category":"shadow",
                   "targets":["mesh"],"reads":[${spec.reads}],"writes":[${spec.writes}],"composableKinds":[${spec.composableKinds}],
                   "configSchema":{"type":"object"},"defaults":{}}]}
            """.trimIndent())
        }
    }
    inputs.file(jarFile)
    outputs.dir(output)
    doLast {
        val root = output.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val jar = jarFile.get().asFile
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar.readBytes()))
        for ((slug, template) in templates) {
            val dir = root.resolve(slug).apply { mkdirs() }
            dir.resolve("plugin.json").writeText(template.replace("__DIGEST__", digest))
        }
        root.resolve("index.txt").writeText(templates.keys.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }
}
