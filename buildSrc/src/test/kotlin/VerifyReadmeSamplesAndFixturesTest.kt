import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class VerifyReadmeSamplesAndFixturesTest {
    @Test
    fun `extractSampleSnippet strips package header and blank lines cleanly`() {
        val ktSource =
            """
            package technology.westberg.kotlinx.cbor.samples

            import technology.westberg.kotlinx.cbor.Cbor

            fun main() {
                println(Cbor.DEFAULT)
            }
            """.trimIndent()
        assertEquals(
            """
            import technology.westberg.kotlinx.cbor.Cbor

            fun main() {
                println(Cbor.DEFAULT)
            }
            """.trimIndent(),
            VerifyReadmeSamplesTask.extractSampleSnippet(ktSource),
        )
    }

    @Test
    fun `verifyAll passes on matching Kotlin and Java snippets and flags divergences or untagged blocks`() {
        val ktSamplePath = "kotlinx-cbor/src/samples/kotlin/Sample.kt"
        val javaSamplePath = "kotlinx-cbor/src/samples/java/JavaSample.java"
        val samples =
            mapOf(
                ktSamplePath to
                    """
                    package technology.westberg.kotlinx.cbor.samples

                    fun main() {
                        check(1 + 1 == 2)
                    }
                    """.trimIndent(),
                javaSamplePath to
                    """
                    package technology.westberg.kotlinx.cbor.samples;

                    public final class JavaSample {
                        public static void main(String[] args) {
                            if (1 + 1 != 2) throw new AssertionError();
                        }
                    }
                    """.trimIndent(),
            )
        val validReadme =
            """
            # Guide
            Version: `0.2.0-SNAPSHOT`
            Run `./gradlew publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false`

            <!-- gradle-setup -->
            ```kotlin
            dependencies {
                implementation("technology.westberg:kotlinx-cbor:0.2.0-SNAPSHOT")
            }
            ```

            <!-- sample: $ktSamplePath -->
            ```kotlin
            fun main() {
                check(1 + 1 == 2)
            }
            ```

            <!-- sample: $javaSamplePath -->
            ```java
            public final class JavaSample {
                public static void main(String[] args) {
                    if (1 + 1 != 2) throw new AssertionError();
                }
            }
            ```
            """.trimIndent()

        assertEquals(
            emptyList(),
            VerifyReadmeSamplesTask.verifyAll(
                readmeTextsByPath = mapOf("README.md" to validReadme),
                sampleTextsByPath = samples,
                expectedReadmes = listOf("README.md"),
                expectedVersion = "0.2.0-SNAPSHOT",
            ),
        )

        val divergedReadme = validReadme.replace("1 + 1 == 2", "1 + 1 == 3")
        val divergedViolations =
            VerifyReadmeSamplesTask.verifyAll(
                readmeTextsByPath = mapOf("README.md" to divergedReadme),
                sampleTextsByPath = samples,
                expectedReadmes = listOf("README.md"),
                expectedVersion = "0.2.0-SNAPSHOT",
            )
        assertEquals(1, divergedViolations.size)
        assertTrue("diverges from $ktSamplePath" in divergedViolations.single())

        val untaggedReadme = "$validReadme\n\n```kotlin\nval x = 1\n```\n"
        val untaggedViolations =
            VerifyReadmeSamplesTask.verifyAll(
                readmeTextsByPath = mapOf("README.md" to untaggedReadme),
                sampleTextsByPath = samples,
                expectedReadmes = listOf("README.md"),
                expectedVersion = "0.2.0-SNAPSHOT",
            )
        assertEquals(1, untaggedViolations.size)
        assertTrue("untagged ```kotlin block" in untaggedViolations.single())
    }

    @Test
    fun `discoverMainClasses detects public static void main entrypoints and skips helper classes`(
        @TempDir tempDir: Path,
    ) {
        val srcDir = tempDir.resolve("src").also { Files.createDirectories(it) }
        val outDir = tempDir.resolve("classes").also { Files.createDirectories(it) }
        val runnableJava = srcDir.resolve("RunnableSample.java")
        val helperJava = srcDir.resolve("HelperOnly.java")
        Files.writeString(
            runnableJava,
            """
            package demo.samples;
            public final class RunnableSample {
                public static void main(String[] args) {}
            }
            """.trimIndent(),
        )
        Files.writeString(
            helperJava,
            """
            package demo.samples;
            public final class HelperOnly {
                public static int value() { return 7; }
            }
            """.trimIndent(),
        )
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        val rc =
            compiler.run(
                null,
                null,
                null,
                "--release",
                "21",
                "-d",
                outDir.toString(),
                runnableJava.toString(),
                helperJava.toString(),
            )
        assertEquals(0, rc)
        assertEquals(listOf("demo.samples.RunnableSample"), RunSamplesTask.discoverMainClasses(listOf(outDir.toFile())))
    }

    @Test
    fun `fetch-fixtures script skips cached snapshots offline and validates CLI tools and auth on cache miss`(
        @TempDir tempDir: Path,
    ) {
        val repoRoot = File(System.getProperty("user.dir")).parentFile
        val sourceScript = repoRoot.resolve("scripts/fetch-fixtures.sh")
        assertTrue(sourceScript.isFile, "Expected scripts/fetch-fixtures.sh at ${sourceScript.absolutePath}")

        val sandboxScripts = tempDir.resolve("scripts").also { Files.createDirectories(it) }
        val sandboxScript = sandboxScripts.resolve("fetch-fixtures.sh")
        Files.copy(sourceScript.toPath(), sandboxScript)
        Files.setPosixFilePermissions(sandboxScript, PosixFilePermissions.fromString("rwxr-xr-x"))

        val cachedBytes = "valid-cached-guild-fixture".toByteArray(Charsets.UTF_8)
        val sha256Hex =
            MessageDigest
                .getInstance("SHA-256")
                .digest(cachedBytes)
                .joinToString("") { "%02x".format(it) }
        Files.writeString(sandboxScripts.resolve("fixtures.sha256"), "$sha256Hex  guild.cbor\n")

        val binDir = tempDir.resolve("bin").also { Files.createDirectories(it) }
        for (tool in listOf("bash", "dirname", "mkdir", "awk", "printf", "sha256sum", "mktemp", "rm", "mv")) {
            val resolved =
                listOf("/usr/bin/$tool", "/bin/$tool")
                    .map(::File)
                    .firstOrNull(File::isFile)
            if (resolved != null) {
                Files.createSymbolicLink(binDir.resolve(tool), resolved.toPath())
            }
        }

        // 1. Offline cached fixture succeeds even without timeout, gh, zstd, or GH_TOKEN
        val fixturesOut = tempDir.resolve("build/fixtures").also { Files.createDirectories(it) }
        Files.write(fixturesOut.resolve("guild.cbor"), cachedBytes)
        val (cachedExit, cachedOut) =
            runScript(
                script = sandboxScript.toFile(),
                args = listOf("guild"),
                env = mapOf("PATH" to binDir.toString(), "GH_TOKEN" to "", "GITHUB_TOKEN" to ""),
            )
        assertEquals(0, cachedExit, "Expected cached fixture skip to succeed offline:\n$cachedOut")

        // 2. Cache miss without timeout fails clearly
        Files.delete(fixturesOut.resolve("guild.cbor"))
        val (noTimeoutExit, noTimeoutOut) =
            runScript(
                script = sandboxScript.toFile(),
                args = listOf("guild"),
                env = mapOf("PATH" to binDir.toString(), "GH_TOKEN" to "", "GITHUB_TOKEN" to ""),
            )
        assertNotEquals(0, noTimeoutExit)
        assertTrue("timeout" in noTimeoutOut, "Expected missing timeout message:\n$noTimeoutOut")

        // Add stub timeout -> next missing prerequisite is gh
        writeExecutableStub(binDir.resolve("timeout"), "#!/bin/sh\nexit 0\n")
        val (noGhExit, noGhOut) =
            runScript(
                script = sandboxScript.toFile(),
                args = listOf("guild"),
                env = mapOf("PATH" to binDir.toString(), "GH_TOKEN" to "", "GITHUB_TOKEN" to ""),
            )
        assertNotEquals(0, noGhExit)
        assertTrue("Required 'gh'" in noGhOut, "Expected missing gh message:\n$noGhOut")

        // Add unauthenticated stub gh -> next missing prerequisite is zstd
        writeExecutableStub(binDir.resolve("gh"), "#!/bin/sh\nexit 1\n")
        val (noZstdExit, noZstdOut) =
            runScript(
                script = sandboxScript.toFile(),
                args = listOf("guild"),
                env = mapOf("PATH" to binDir.toString(), "GH_TOKEN" to "", "GITHUB_TOKEN" to ""),
            )
        assertNotEquals(0, noZstdExit)
        assertTrue("Required 'zstd'" in noZstdOut, "Expected missing zstd message:\n$noZstdOut")

        // Add stub zstd -> unauthenticated gh fails before network download
        writeExecutableStub(binDir.resolve("zstd"), "#!/bin/sh\nexit 0\n")
        val (noAuthExit, noAuthOut) =
            runScript(
                script = sandboxScript.toFile(),
                args = listOf("guild"),
                env = mapOf("PATH" to binDir.toString(), "GH_TOKEN" to "", "GITHUB_TOKEN" to ""),
            )
        assertNotEquals(0, noAuthExit)
        assertTrue("not authenticated" in noAuthOut, "Expected gh authentication error:\n$noAuthOut")
    }

    private fun writeExecutableStub(
        path: Path,
        content: String,
    ) {
        Files.writeString(path, content)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private fun runScript(
        script: File,
        args: List<String>,
        env: Map<String, String>,
    ): Pair<Int, String> {
        val pb = ProcessBuilder(listOf("/usr/bin/env", "bash", script.absolutePath) + args)
        pb.redirectErrorStream(true)
        pb.environment().putAll(env)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().use { it.readText() }
        val code = proc.waitFor()
        return code to out
    }
}
