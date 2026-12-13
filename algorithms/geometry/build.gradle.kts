import java.util.HexFormat
import java.security.MessageDigest

plugins {
    `java-library`
    kotlin("jvm")
}

group = "io.github.psd2live.algorithms"
version = "1.0.0"
kotlin { jvmToolchain(25) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}

val mainJar = tasks.named<Jar>("jar")

tasks.register("pluginPackage") {
    dependsOn(mainJar)
    val output = layout.buildDirectory.dir("plugin")
    inputs.file(mainJar.flatMap { it.archiveFile })
    outputs.dir(output)
    doLast {
        val directory = output.get().asFile.apply { deleteRecursively(); mkdirs() }
        val jar = mainJar.get().archiveFile.get().asFile
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar.readBytes()))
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
