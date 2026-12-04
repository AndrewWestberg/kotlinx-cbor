import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLauncher
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

@CacheableTask
abstract class RunSamplesTask : DefaultTask() {
    @get:InputFiles
    @get:Classpath
    abstract val samplesClassesDirs: ConfigurableFileCollection

    @get:InputFiles
    @get:Classpath
    abstract val runtimeClasspath: ConfigurableFileCollection

    @get:InputFiles
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sampleSources: ConfigurableFileCollection

    @get:Nested
    abstract val javaLauncher: Property<JavaLauncher>

    @get:Input
    abstract val modulePath: Property<String>

    @get:Input
    @get:Optional
    abstract val subprocessTimeoutSeconds: Property<Long>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun runSamples() {
        val module = modulePath.get()
        val sourceFiles =
            sampleSources.files
                .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
                .sortedBy(File::getAbsolutePath)
        val kotlinSamples = sourceFiles.filter { it.name.endsWith(".kt") }
        val javaSamples = sourceFiles.filter { it.name.endsWith(".java") }
        if (kotlinSamples.isEmpty() || javaSamples.isEmpty()) {
            throw GradleException(
                "Module $module must define both Kotlin (.kt) and Java 21 (.java) samples " +
                    "(found ${kotlinSamples.size} Kotlin, ${javaSamples.size} Java)",
            )
        }

        val mainClasses = discoverMainClasses(samplesClassesDirs.files)
        if (mainClasses.isEmpty()) {
            throw GradleException("No runnable public static void main(String[]) sample classes found in $module")
        }

        val missingEntrypoints = mutableListOf<String>()
        for (sourceFile in sourceFiles) {
            val baseName = sourceFile.nameWithoutExtension
            val matched =
                if (sourceFile.name.endsWith(".java")) {
                    mainClasses.any { it == baseName || it.endsWith(".$baseName") }
                } else {
                    mainClasses.any {
                        it == "${baseName}Kt" ||
                            it == baseName ||
                            it.endsWith(".${baseName}Kt") ||
                            it.endsWith(".$baseName")
                    }
                }
            if (!matched) {
                missingEntrypoints += "${sourceFile.name} (expected main() entrypoint)"
            }
        }
        if (missingEntrypoints.isNotEmpty()) {
            throw GradleException(
                "Sample source files in $module are missing public static void main(String[]) entrypoints: " +
                    missingEntrypoints.joinToString(", "),
            )
        }

        val javaExecutable =
            javaLauncher
                .get()
                .executablePath
                .asFile
                .absolutePath
        val classpathString =
            runtimeClasspath.files
                .map(File::getAbsolutePath)
                .distinct()
                .joinToString(File.pathSeparator)
        val timeoutMillis = TimeUnit.SECONDS.toMillis(subprocessTimeoutSeconds.getOrElse(DEFAULT_TIMEOUT_SECONDS))

        val executedLines = mutableListOf<String>()
        for (mainClass in mainClasses) {
            val (exitCode, output) =
                runProcess(
                    command = listOf(javaExecutable, "-cp", classpathString, mainClass),
                    timeoutMillis = timeoutMillis,
                    module = module,
                    mainClass = mainClass,
                )
            if (exitCode != 0) {
                throw GradleException(
                    "Sample $mainClass in $module exited with code $exitCode:\n$output",
                )
            }
            executedLines += "$module -> $mainClass: OK"
        }

        val out = reportFile.get().asFile
        out.parentFile?.mkdirs()
        out.writeText(executedLines.joinToString(separator = "\n", postfix = "\n"))
    }

    companion object {
        private const val CLASS_MAGIC: Int = 0xCAFEBABE.toInt()
        private const val ACC_PUBLIC: Int = 0x0001
        private const val ACC_STATIC: Int = 0x0008
        private const val DEFAULT_TIMEOUT_SECONDS: Long = 60L

        fun discoverMainClasses(classDirs: Iterable<File>): List<String> {
            val discovered = sortedSetOf<String>()
            for (dir in classDirs) {
                if (!dir.isDirectory) continue
                dir
                    .walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".class") && it.name != "module-info.class" }
                    .forEach { classFile ->
                        parseMainClassOrNull(classFile.readBytes())?.let(discovered::add)
                    }
            }
            return discovered.toList()
        }

        fun parseMainClassOrNull(classBytes: ByteArray): String? {
            DataInputStream(ByteArrayInputStream(classBytes)).use { dis ->
                if (dis.readInt() != CLASS_MAGIC) return null
                dis.readUnsignedShort() // minor_version
                dis.readUnsignedShort() // major_version
                val cpCount = dis.readUnsignedShort()
                val utf8Pool = arrayOfNulls<String>(cpCount)
                val classNameIndices = IntArray(cpCount)
                var index = 1
                while (index < cpCount) {
                    when (val tag = dis.readUnsignedByte()) {
                        1 -> {
                            val len = dis.readUnsignedShort()
                            val bytes = ByteArray(len)
                            dis.readFully(bytes)
                            utf8Pool[index] = String(bytes, Charsets.UTF_8)
                        }

                        7 -> {
                            classNameIndices[index] = dis.readUnsignedShort()
                        }

                        3, 4 -> {
                            dis.skipBytes(4)
                        }

                        5, 6 -> {
                            dis.skipBytes(8)
                            index++
                        }

                        8, 16, 19, 20 -> {
                            dis.skipBytes(2)
                        }

                        9, 10, 11, 12, 17, 18 -> {
                            dis.skipBytes(4)
                        }

                        15 -> {
                            dis.skipBytes(3)
                        }

                        else -> {
                            throw IllegalArgumentException("Unsupported constant-pool tag $tag at index $index")
                        }
                    }
                    index++
                }

                val accessFlags = dis.readUnsignedShort()
                val thisClass = dis.readUnsignedShort()
                dis.readUnsignedShort() // super_class
                val interfacesCount = dis.readUnsignedShort()
                dis.skipBytes(interfacesCount * 2)

                val fieldsCount = dis.readUnsignedShort()
                repeat(fieldsCount) {
                    dis.skipBytes(6)
                    val attrCount = dis.readUnsignedShort()
                    repeat(attrCount) {
                        dis.skipBytes(2)
                        val attrLen = dis.readInt()
                        dis.skipBytes(attrLen)
                    }
                }

                val methodsCount = dis.readUnsignedShort()
                var hasPublicStaticMain = false
                repeat(methodsCount) {
                    val mAccess = dis.readUnsignedShort()
                    val mNameIdx = dis.readUnsignedShort()
                    val mDescIdx = dis.readUnsignedShort()
                    val attrCount = dis.readUnsignedShort()
                    repeat(attrCount) {
                        dis.skipBytes(2)
                        val attrLen = dis.readInt()
                        dis.skipBytes(attrLen)
                    }
                    val isPublicStatic = (mAccess and (ACC_PUBLIC or ACC_STATIC)) == (ACC_PUBLIC or ACC_STATIC)
                    if (isPublicStatic && utf8Pool[mNameIdx] == "main" && utf8Pool[mDescIdx] == "([Ljava/lang/String;)V") {
                        hasPublicStaticMain = true
                    }
                }

                if ((accessFlags and ACC_PUBLIC) == 0 || !hasPublicStaticMain) {
                    return null
                }
                val internalName = utf8Pool[classNameIndices[thisClass]] ?: return null
                return internalName.replace('/', '.')
            }
        }

        private inline fun ignoreErrors(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
                // best-effort process cleanup
            }
        }

        private fun destroyProcessTree(process: Process) {
            val initialDescendants = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
            ignoreErrors { process.destroyForcibly() }
            val remainingDescendants = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
            val allDescendants = (initialDescendants + remainingDescendants).distinct()
            for (descendant in allDescendants) {
                ignoreErrors { descendant.destroyForcibly() }
            }
            ignoreErrors { process.waitFor(5, TimeUnit.SECONDS) }
            for (descendant in allDescendants) {
                ignoreErrors { descendant.onExit().get(5, TimeUnit.SECONDS) }
            }
        }

        private fun runProcess(
            command: List<String>,
            timeoutMillis: Long,
            module: String,
            mainClass: String,
        ): Pair<Int, String> {
            val outputFile = Files.createTempFile("kotlinx-cbor-sample-", ".log")
            var process: Process? = null
            try {
                val started =
                    ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .redirectOutput(outputFile.toFile())
                        .start()
                process = started
                val completed = started.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
                if (!completed) {
                    destroyProcessTree(started)
                    val capturedOutput = runCatching { outputFile.toFile().readText(Charsets.UTF_8) }.getOrDefault("")
                    throw GradleException(
                        "Sample $mainClass in $module timed out after ${timeoutMillis}ms\nCaptured output:\n$capturedOutput",
                    )
                }
                val output = outputFile.toFile().readText(Charsets.UTF_8)
                return started.exitValue() to output
            } catch (interrupted: InterruptedException) {
                process?.let(::destroyProcessTree)
                Thread.currentThread().interrupt()
                throw interrupted
            } finally {
                process?.takeIf { it.isAlive }?.let(::destroyProcessTree)
                ignoreErrors { Files.deleteIfExists(outputFile) }
            }
        }
    }
}
