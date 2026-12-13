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
kotlin { jvmToolchain(21) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
    api(project(":format-eval"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}

val thinJar by tasks.registering(Jar::class) {
    archiveClassifier.set("thin")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
}

val workerJar by tasks.registering(Jar::class) {
    dependsOn(configurations.runtimeClasspath)
    archiveClassifier.set("worker")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes["Main-Class"] = "io.github.psd2live.algorithms.shadow.ShadowWorker" }
    from(sourceSets.main.get().output)
    from(configurations.runtimeClasspath.map { files -> files.map { if (it.isDirectory) it else zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}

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
    dependsOn(thinJar)
    val output = layout.buildDirectory.dir("plugin-packages")
    inputs.file(thinJar.flatMap { it.archiveFile })
    outputs.dir(output)
    doLast {
        val root = output.get().asFile.apply { mkdirs() }
        val jar = thinJar.get().archiveFile.get().asFile
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar.readBytes()))
        for (spec in shadowSpecs) {
            val dir = root.resolve(spec.slug).apply { mkdirs() }
            jar.copyTo(dir.resolve("algorithm.jar"), overwrite = true)
            val pkgId = "builtin." + HexFormat.of().formatHex(spec.alias.toByteArray(Charsets.UTF_8)) + ".v1"
            dir.resolve("plugin.json").writeText(
                """
                {"protocol":1,"id":"$pkgId","version":"1.0.0","name":"${spec.name}",
                 "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.shadow.ShadowPluginModule",
                 "commands":{},"files":{"algorithm.jar":"$digest"},
                 "algorithms":[{"type":"$pkgId/${spec.alias.substringAfterLast('.')}","aliases":["${spec.alias}"],"version":1,"name":"${spec.name}","category":"shadow",
                   "targets":["mesh"],"reads":[${spec.reads}],"writes":[${spec.writes}],"composableKinds":[${spec.composableKinds}],
                   "configSchema":{"type":"object"},"defaults":{}}]}
                """.trimIndent()
            )
        }
        root.resolve("index.txt").writeText(shadowSpecs.joinToString("\n", postfix = "\n") { it.slug }, Charsets.UTF_8)
    }
}
