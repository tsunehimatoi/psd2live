import java.util.HexFormat
import java.security.MessageDigest

plugins {
    `java-library`
    kotlin("jvm")
}

group = "io.github.psd2live.algorithms"
version = "1.0.13"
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
    manifest { attributes["Main-Class"] = "io.github.psd2live.algorithms.motion.MotionWorker" }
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
            {"protocol":1,"id":"builtin.6d6f74696f6e.v1","version":"${project.version}","name":"Motion clip",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.motion.MotionPluginModule",
             "commands":{},"files":{"algorithm.jar":"$digest"},
             "algorithms":[{"type":"builtin.6d6f74696f6e.v1/clip","aliases":["motion"],"version":1,"name":"Motion clip","category":"motion",
               "targets":["mesh","deformer"],"reads":["parameter","motion","relations"],"writes":["motion","relations"],
               "creates":["parameters","motionClips"],"modifies":["relations"],
               "configSchema":{"type":"object"},"defaults":{}}]}
        """.trimIndent())
    }
}
