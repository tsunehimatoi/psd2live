import java.util.HexFormat
import java.security.MessageDigest

plugins {
    `java-library`
    kotlin("jvm")
}

group = "io.github.psd2live.algorithms"
version = "1.0.0"
kotlin { jvmToolchain(21) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}

val thinJar = tasks.register<Jar>("thinJar") {
    archiveClassifier.set("thin")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
}

val workerJar = tasks.register<Jar>("workerJar") {
    dependsOn(configurations.runtimeClasspath)
    archiveClassifier.set("worker")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes["Main-Class"] = "io.github.psd2live.algorithms.geometry.GeometryWorker" }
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
            {"protocol":1,"id":"builtin.67656f6d657472792e62656e64.v1","version":"1.0.0","name":"Bend",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.geometry.GeometryPluginModule",
             "commands":{},"files":{"algorithm.jar":"$digest"},
             "algorithms":[{"type":"builtin.67656f6d657472792e62656e64.v1/bend","aliases":["geometry.bend"],"version":1,
               "name":"Bend","category":"geometry","targets":["mesh"],"reads":["mesh"],"writes":["mesh"],
               "modifies":["mesh.geometry"],"composableKinds":["mesh"],
               "configSchema":{"type":"object","additionalProperties":false,"properties":{
                 "angleDegrees":{"type":"number","title":"Angle (degrees)","minimum":-90,"maximum":90,"default":15}
               }},"defaults":{"angleDegrees":15}}]}
        """.trimIndent())
    }
}
