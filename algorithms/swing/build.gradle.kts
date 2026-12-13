// Swing algorithm: uses RigIR and :format-eval; not part of the MIT format/API modules.
import java.util.HexFormat
import java.security.MessageDigest

plugins {
    `java-library`
    kotlin("jvm")
}

group = "io.github.psd2live.algorithms"
version = "1.0.11"
kotlin { jvmToolchain(21) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
    api(project(":format-eval"))
    implementation(project(":algorithms:physics"))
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
    manifest { attributes["Main-Class"] = "io.github.psd2live.algorithms.swing.SwingWorker" }
    from(sourceSets.main.get().output)
    from(configurations.runtimeClasspath.map { files -> files.map { if (it.isDirectory) it else zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}

tasks.register("pluginPackage") {
    dependsOn(thinJar)
    val output = layout.buildDirectory.dir("plugin")
    inputs.file(thinJar.flatMap { it.archiveFile })
    outputs.dir(output)
    doLast {
        val directory = output.get().asFile.apply { mkdirs() }
        val jar = thinJar.get().archiveFile.get().asFile
        val payload = directory.resolve("algorithm.jar")
        jar.copyTo(payload, overwrite = true)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.readBytes()))
        directory.resolve("plugin.json").writeText("""
            {"protocol":1,"id":"builtin.7377696e67.v1","version":"1.0.11","name":"Swing",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.swing.SwingPluginModule",
             "commands":{},"files":{"algorithm.jar":"$digest"},
             "algorithms":[{"type":"builtin.7377696e67.v1/sway","aliases":["swing"],"version":1,"name":"Swing","category":"physics",
               "targets":["mesh","deformer"],"reads":["*"],"writes":["*"],"composableKinds":["deformer","mesh","hierarchy"],
               "creates":["warpDeformers","parameters"],"modifies":["mesh.offsets","deformer.keyforms","hierarchy"],
               "derivedOutputs":[{"kind":"deformer","localName":"swing","prefix":"Warp_Swing_","numbered":true},
                 {"kind":"physics","localName":"swing","prefix":"PhysicsSwing_","suffixes":["","_X","_Y"]}],
               "configSchema":{"type":"object"},"defaults":{}}]}
        """.trimIndent())
    }
}
