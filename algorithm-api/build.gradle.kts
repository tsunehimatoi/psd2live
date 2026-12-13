plugins {
    `java-library`
    kotlin("jvm")
    kotlin("plugin.serialization")
}

group = "io.github.psd2live"
version = "1.10.0"

kotlin { jvmToolchain(25) }
java { withSourcesJar() }

dependencies {
    api(project(":format-model"))
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test"))
}

abstract class GenerateHostAbiIndexTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classDirs: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val classNames = sortedSetOf<String>()
        for (root in classDirs.files) {
            if (!root.isDirectory) continue
            root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { file ->
                val rel = file.relativeTo(root).invariantSeparatorsPath
                classNames += rel.removeSuffix(".class").replace('/', '.')
            }
        }
        val indexFile = outputDir.file("META-INF/psd2live/algorithm-api-classes.txt").get().asFile
        indexFile.parentFile.mkdirs()
        indexFile.writeText(classNames.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }
}

val generatedHostAbiDir = layout.buildDirectory.dir("generated/host-abi")

val generateHostAbiIndex = tasks.register<GenerateHostAbiIndexTask>("generateHostAbiIndex") {
    classDirs.from(tasks.named("compileKotlin").map { it.outputs.files })
    classDirs.from(tasks.named("compileJava").map { it.outputs.files })
    outputDir.set(generatedHostAbiDir)
}

sourceSets.named("main") {
    output.dir(mapOf("builtBy" to generateHostAbiIndex), generatedHostAbiDir)
}
