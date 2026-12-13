import java.util.HexFormat
import java.security.MessageDigest

plugins {
    `java-library`
    kotlin("jvm")
}

group = "io.github.psd2live.algorithms"
version = "1.0.12"
kotlin { jvmToolchain(21) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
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
    manifest { attributes["Main-Class"] = "io.github.psd2live.algorithms.physics.PhysicsWorker" }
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
            {"protocol":1,"id":"builtin.70687973696373.v1","version":"1.0.12","name":"Pendulum physics",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.physics.PhysicsPluginModule",
             "commands":{},"files":{"algorithm.jar":"$digest"},
             "algorithms":[{"type":"builtin.70687973696373.v1/pendulum","aliases":["physics"],"version":1,"name":"Pendulum physics","category":"physics",
               "targets":["mesh","deformer"],"reads":["parameter","physics"],"writes":["physics"],
               "creates":["physicsGroups"],"modifies":[],
               "configSchema":{"type":"object"},"defaults":{}}]}
        """.trimIndent())
    }
}
