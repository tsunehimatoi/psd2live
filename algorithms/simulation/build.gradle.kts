import java.util.HexFormat
import java.security.MessageDigest

// Simulation adapter using RigIR and :format-eval.
plugins { `java-library`; kotlin("jvm") }
group = "io.github.psd2live.algorithms"
version = "1.0.14"
kotlin { jvmToolchain(21) }
java { withSourcesJar() }
dependencies {
    api(project(":algorithm-api"))
    api(project(":algorithms:physics"))
    api(project(":format-eval"))
    implementation(project(":algorithms:swing"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}
val swingThin by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    swingThin(project(":algorithms:swing"))
}

val thinJar by tasks.registering(Jar::class) {
    dependsOn(swingThin)
    archiveClassifier.set("thin")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from(swingThin.elements.map { files -> files.map { zipTree(it.asFile) } })
}

val workerJar by tasks.registering(Jar::class) {
    dependsOn(configurations.runtimeClasspath)
    archiveClassifier.set("worker")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest { attributes["Main-Class"] = "io.github.psd2live.algorithms.simulation.SimulationWorker" }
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
            {"protocol":1,"id":"builtin.73696d756c6174696f6e.v1","version":"1.0.14","name":"Baked simulation",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.simulation.SimulationPluginModule",
             "commands":{},"files":{"algorithm.jar":"$digest"},
             "algorithms":[{"type":"builtin.73696d756c6174696f6e.v1/baked","aliases":["simulation"],"version":1,"name":"Baked simulation","category":"physics",
               "targets":["mesh","deformer"],"reads":["*"],"writes":["*"],"composableKinds":["mesh","hierarchy"],
               "creates":["parameters","physicsGroups"],"modifies":["mesh.offsets","deformer.keyforms","hierarchy"],
               "configSchema":{"type":"object"},"defaults":{}}]}
        """.trimIndent())
    }
}
