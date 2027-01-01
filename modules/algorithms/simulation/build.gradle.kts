import java.util.HexFormat
import java.security.MessageDigest

// Simulation adapter using RigIR and :format-eval.
plugins { `java-library`; kotlin("jvm") }
group = "io.github.psd2live.algorithms"
version = "1.0.14"
kotlin { jvmToolchain(25) }
java { withSourcesJar() }
dependencies {
    api(project(":algorithm-api"))
    api(project(":algorithms:physics"))
    api(project(":format-eval"))
    implementation(project(":algorithms:swing"))
    implementation(project(":algorithm-worker"))
    testImplementation(kotlin("test"))
}
val swingThin = configurations.create("swingThin") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    swingThin(project(":algorithms:swing"))
}

val mainJar = tasks.named<Jar>("jar")

tasks.register("pluginPackage") {
    val jarFile = mainJar.flatMap { it.archiveFile }
    val swingFiles = swingThin.incoming.files
    val output = layout.buildDirectory.dir("plugin")
    inputs.file(jarFile)
    inputs.files(swingFiles)
    outputs.dir(output)
    doLast {
        val directory = output.get().asFile.apply { deleteRecursively(); mkdirs() }
        val simJar = jarFile.get().asFile
        val swingJar = swingFiles.singleFile
        val simDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(simJar.readBytes()))
        val swingDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(swingJar.readBytes()))
        directory.resolve("plugin.json").writeText("""
            {"protocol":1,"id":"builtin.73696d756c6174696f6e.v1","version":"1.0.14","name":"Baked simulation",
             "runtimeMode":"jvm-inprocess-v1","entrypointClass":"io.github.psd2live.algorithms.simulation.SimulationPluginModule",
             "commands":{},"files":{"algorithm.jar":"$simDigest","swing.jar":"$swingDigest"},
             "algorithms":[{"type":"builtin.73696d756c6174696f6e.v1/baked","aliases":["simulation"],"version":1,"name":"Baked simulation","category":"physics",
               "targets":["mesh","deformer"],"reads":["*"],"writes":["*"],"composableKinds":["mesh","hierarchy"],
               "creates":["parameters","physicsGroups"],"modifies":["mesh.offsets","deformer.keyforms","hierarchy"],
               "configSchema":{"type":"object"},"defaults":{}}]}
        """.trimIndent())
    }
}
