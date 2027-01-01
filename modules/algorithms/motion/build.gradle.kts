import java.util.HexFormat
import java.security.MessageDigest

plugins {
    `java-library`
    kotlin("jvm")
}

group = "io.github.psd2live.algorithms"
version = "1.0.13"
kotlin { jvmToolchain(25) }
java { withSourcesJar() }

dependencies {
    api(project(":algorithm-api"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}

val mainJar = tasks.named<Jar>("jar")

tasks.register("pluginPackage") {
    val jarFile = mainJar.flatMap { it.archiveFile }
    val pkgVersion = project.version.toString()
    val output = layout.buildDirectory.dir("plugin")
    inputs.file(jarFile)
    inputs.property("pkgVersion", pkgVersion)
    outputs.dir(output)
    doLast {
        val directory = output.get().asFile.apply { deleteRecursively(); mkdirs() }
        val jar = jarFile.get().asFile
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar.readBytes()))
        directory.resolve("plugin.json").writeText("""
            {"protocol":1,"id":"builtin.6d6f74696f6e.v1","version":"$pkgVersion","name":"Motion clip",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.motion.MotionPluginModule",
             "commands":{},"files":{"algorithm.jar":"$digest"},
             "algorithms":[{"type":"builtin.6d6f74696f6e.v1/clip","aliases":["motion"],"version":1,"name":"Motion clip","category":"motion",
               "targets":["mesh","deformer"],"reads":["parameter","motion","relations"],"writes":["motion","relations"],
               "creates":["parameters","motionClips"],"modifies":["relations"],
               "configSchema":{"type":"object"},"defaults":{}}]}
        """.trimIndent())
    }
}
