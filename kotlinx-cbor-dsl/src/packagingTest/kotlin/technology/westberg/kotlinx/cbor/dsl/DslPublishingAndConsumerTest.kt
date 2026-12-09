package technology.westberg.kotlinx.cbor.dsl

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

@Timeout(value = 5, unit = TimeUnit.MINUTES)
class DslPublishingAndConsumerTest {
    private data class PomDependency(
        val groupId: String,
        val artifactId: String,
        val version: String,
        val scope: String,
    ) {
        val coordinates: String get() = "$groupId:$artifactId:$version"
    }

    private fun requiredProperty(name: String): String =
        requireNotNull(System.getProperty(name)) { "Missing system property: $name" }

    private fun Element.childElement(tag: String): Element =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .first { it.tagName == tag }

    private fun Element.childText(tag: String): String = childElement(tag).textContent.trim()

    private fun Element.childTextOrNull(tag: String): String? =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .firstOrNull { it.tagName == tag }
            ?.textContent
            ?.trim()

    private fun parsePom(): Pair<Element, List<PomDependency>> {
        val pomFile = File(requiredProperty("kotlinx.cbor.pomFile"))
        assertTrue(pomFile.isFile, "Expected generated POM at ${pomFile.absolutePath}")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pomFile)
        val root = doc.documentElement
        root.normalize()
        val dependenciesElement =
            (0 until root.childNodes.length)
                .mapNotNull { root.childNodes.item(it) as? Element }
                .firstOrNull { it.tagName == "dependencies" }
        val dependencies =
            if (dependenciesElement == null) {
                emptyList()
            } else {
                (0 until dependenciesElement.childNodes.length)
                    .mapNotNull { dependenciesElement.childNodes.item(it) as? Element }
                    .filter { it.tagName == "dependency" }
                    .map { dep ->
                        PomDependency(
                            groupId = dep.childText("groupId"),
                            artifactId = dep.childText("artifactId"),
                            version = dep.childText("version"),
                            scope = dep.childTextOrNull("scope") ?: "compile",
                        )
                    }
            }
        return root to dependencies
    }

    private fun resolvedArtifactMap(): Map<String, String> =
        requiredProperty("kotlinx.cbor.resolvedArtifacts")
            .split('|')
            .filter(String::isNotBlank)
            .associate { entry ->
                val idx = entry.indexOf('=')
                entry.substring(0, idx) to entry.substring(idx + 1)
            }

    private fun compileConsumerClasspath(): Pair<String, String> {
        val (_, dependencies) = parsePom()
        val artifactMap = resolvedArtifactMap()
        val mainJar = requiredProperty("kotlinx.cbor.mainJar")
        assertTrue(File(mainJar).isFile, "Expected main JAR at $mainJar")
        val compileJars =
            dependencies
                .filter { it.scope == "compile" }
                .map { dep ->
                    requireNotNull(artifactMap[dep.coordinates]) {
                        "Compile dependency ${dep.coordinates} from POM was not resolved in $artifactMap"
                    }
                }
        val runtimeFiles =
            artifactMap.values
                .flatMap { it.split(File.pathSeparator) }
                .filter(String::isNotBlank)
                .distinct()
        val compileClasspath = (listOf(mainJar) + compileJars).joinToString(File.pathSeparator)
        val runtimeClasspath = (listOf(mainJar) + runtimeFiles).joinToString(File.pathSeparator)
        return compileClasspath to runtimeClasspath
    }

    private fun javaExecutable(tool: String): String {
        val suffix = if (System.getProperty("os.name").lowercase().contains("win")) ".exe" else ""
        return Path.of(System.getProperty("java.home"), "bin", "$tool$suffix").toString()
    }

    private fun runProcess(
        command: List<String>,
        timeoutMillis: Long = TimeUnit.SECONDS.toMillis(60L),
    ): Pair<Int, String> {
        val outputFile = Files.createTempFile("kotlinx-cbor-dsl-process-", ".log")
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
                started.destroyForcibly()
                val captured = runCatching { outputFile.toFile().readText(Charsets.UTF_8) }.getOrDefault("")
                fail("Child process timed out: ${command.joinToString(" ")}\n$captured")
            }
            return started.exitValue() to outputFile.toFile().readText(Charsets.UTF_8)
        } finally {
            process?.takeIf { it.isAlive }?.destroyForcibly()
            try {
                Files.deleteIfExists(outputFile)
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun `dsl POM exports core and stdlib in compile scope and main jar contains only cbor dsl package`() {
        val (root, deps) = parsePom()
        val expectedGroup = requiredProperty("kotlinx.cbor.projectGroup")
        val expectedVersion = requiredProperty("kotlinx.cbor.projectVersion")
        val expectedKotlinVersion = requiredProperty("kotlinx.cbor.kotlinVersion")

        assertEquals(expectedGroup, root.childText("groupId"))
        assertEquals("kotlinx-cbor-dsl", root.childText("artifactId"))
        assertEquals(expectedVersion, root.childText("version"))
        assertEquals("KotlinX Cbor DSL", root.childText("name"))
        assertEquals(
            "Kotlin DSL for constructing and streaming RFC 8949 CBOR data with kotlinx-cbor",
            root.childText("description"),
        )

        val expectedDeps =
            setOf(
                PomDependency(expectedGroup, "kotlinx-cbor", expectedVersion, "compile"),
                PomDependency("org.jetbrains.kotlin", "kotlin-stdlib", expectedKotlinVersion, "compile"),
            )
        assertEquals(expectedDeps, deps.toSet())
        assertEquals(expectedDeps.size, deps.size)

        val mainJar = File(requiredProperty("kotlinx.cbor.mainJar"))
        JarFile(mainJar).use { jar ->
            for (entry in jar.entries()) {
                assertFalse(entry.name.contains("cardano"), "DSL JAR must not contain cardano entries: ${entry.name}")
                assertFalse(entry.name.contains("TrustedSlice"), "DSL JAR must not contain TrustedSlice: ${entry.name}")
                assertFalse(entry.name.contains("/samples/"), "DSL JAR must not contain sample classes: ${entry.name}")
                if (entry.name.endsWith(".class") && entry.name != "module-info.class") {
                    assertTrue(
                        entry.name.startsWith("technology/westberg/kotlinx/cbor/dsl/"),
                        "Unexpected class package in kotlinx-cbor-dsl JAR: ${entry.name}",
                    )
                    DataInputStream(ByteArrayInputStream(jar.getInputStream(entry).readBytes())).use { dis ->
                        assertEquals(0xCAFEBABE.toInt(), dis.readInt())
                    }
                }
            }
        }
    }

    @Test
    fun `kotlinc and javac consumers compile execute and enforce CborDsl receiver isolation`(
        @TempDir tempDir: Path,
    ) {
        val (compileClasspath, runtimeClasspath) = compileConsumerClasspath()
        val kotlinCompilerClasspath = requiredProperty("kotlinx.cbor.kotlinCompilerClasspath")

        val javaSource = tempDir.resolve("DslJavaConsumer.java")
        Files.writeString(
            javaSource,
            """
            import technology.westberg.kotlinx.cbor.CborException;
            import technology.westberg.kotlinx.cbor.dsl.CborValueFactoriesKt;
            import technology.westberg.kotlinx.cbor.model.CborByteString;

            public final class DslJavaConsumer {
                public static void main(String[] args) throws CborException {
                    CborByteString decoded = CborValueFactoriesKt.hex("deadbeef");
                    if (decoded.toByteArray().length != 4) {
                        throw new AssertionError("Expected 4 decoded bytes");
                    }
                }
            }
            """.trimIndent(),
        )
        val javaClasses = tempDir.resolve("java-classes").also { Files.createDirectories(it) }
        val (javacExit, javacOut) =
            runProcess(
                listOf(
                    javaExecutable("javac"),
                    "--release",
                    "21",
                    "-Werror",
                    "-cp",
                    compileClasspath,
                    "-d",
                    javaClasses.toString(),
                    javaSource.toString(),
                ),
            )
        assertEquals(0, javacExit, "DslJavaConsumer javac failed:\n$javacOut")
        val (javaRunExit, javaRunOut) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    "$javaClasses${File.pathSeparator}$runtimeClasspath",
                    "DslJavaConsumer",
                ),
            )
        assertEquals(0, javaRunExit, "DslJavaConsumer failed:\n$javaRunOut")

        val ktSource = tempDir.resolve("DslKotlinConsumer.kt")
        Files.writeString(
            ktSource,
            """
            import technology.westberg.kotlinx.cbor.Cbor
            import technology.westberg.kotlinx.cbor.dsl.*
            import technology.westberg.kotlinx.cbor.model.CborMap

            fun main() {
                val built = cborMap {
                    put("name", "kotlinx-cbor-dsl")
                    putArray("items") {
                        text("one")
                        uint(2u)
                        item(hex("cafe"))
                    }
                    putMap("meta") {
                        put("ok", true)
                        putNull("empty")
                    }
                }
                val bytes = built.encodeToByteArray()
                val decoded = Cbor.DEFAULT.decodeFull(bytes) as CborMap
                check(decoded.getString("name") == "kotlinx-cbor-dsl")

                val streamed = cborBytes {
                    map {
                        put("name", "kotlinx-cbor-dsl")
                    }
                }
                check((Cbor.DEFAULT.decodeFull(streamed) as CborMap).getString("name") == "kotlinx-cbor-dsl")
            }
            """.trimIndent(),
        )
        val ktClasses = tempDir.resolve("kt-classes").also { Files.createDirectories(it) }
        val (kotlincExit, kotlincOut) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    kotlinCompilerClasspath,
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-jvm-target",
                    "21",
                    "-no-stdlib",
                    "-cp",
                    compileClasspath,
                    "-d",
                    ktClasses.toString(),
                    ktSource.toString(),
                ),
            )
        assertEquals(0, kotlincExit, "DslKotlinConsumer kotlinc failed:\n$kotlincOut")

        val (ktRunExit, ktRunOut) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    "$ktClasses${File.pathSeparator}$runtimeClasspath",
                    "DslKotlinConsumerKt",
                ),
            )
        assertEquals(0, ktRunExit, "DslKotlinConsumerKt execution failed:\n$ktRunOut")

        // Negative compile checks (without -Werror) verifying receiver isolation and compile-time rejection of removed traps
        val invalidSnippets =
            listOf(
                "DslScopeLeak.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.dsl.cborMap

                    fun invalidLeak() = cborMap {
                        putArray("items") {
                            put("outerMapMutationInsideArray", 1)
                        }
                    }
                    """.trimIndent(),
                "CborMapStrayTo.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.dsl.cborMap

                    fun invalidMapTo() = cborMap {
                        "a" to 1
                    }
                    """.trimIndent(),
                "StreamMapStrayTo.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.dsl.cborBytes

                    fun invalidStreamMapTo() = cborBytes {
                        map {
                            "a" to 1
                        }
                    }
                    """.trimIndent(),
                "CborArrayUnaryPlus.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.dsl.cborArray

                    fun invalidUnaryPlus() = cborArray {
                        +"one"
                    }
                    """.trimIndent(),
            )
        for ((fileName, code) in invalidSnippets) {
            val badSource = tempDir.resolve(fileName)
            Files.writeString(badSource, code)
            val badClasses = tempDir.resolve("bad-$fileName").also { Files.createDirectories(it) }
            val (badExit, _) =
                runProcess(
                    listOf(
                        javaExecutable("java"),
                        "-cp",
                        kotlinCompilerClasspath,
                        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-jvm-target",
                        "21",
                        "-no-stdlib",
                        "-cp",
                        compileClasspath,
                        "-d",
                        badClasses.toString(),
                        badSource.toString(),
                    ),
                )
            assertNotEquals(0, badExit, "Expected $fileName to fail compilation without -Werror")
        }
    }
}
