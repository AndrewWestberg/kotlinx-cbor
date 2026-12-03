import org.gradle.api.GradleException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VerifyPublishedArtifactsTaskTest {
    @Test
    fun `extractRequiredJavadocEntriesFromAbi includes top-level nested types and package summaries`() {
        val abi =
            """
            public final class technology/westberg/kotlinx/cbor/Cbor {
            }

            public final class technology/westberg/kotlinx/cbor/Cbor${'$'}Companion {
            }

            public abstract interface annotation class technology/westberg/kotlinx/cbor/dsl/CborDsl : java/lang/annotation/Annotation {
            }

            public abstract class technology/westberg/kotlinx/cbor/cardano/PlutusData {
            }

            public final class technology/westberg/kotlinx/cbor/cardano/PlutusData${'$'}Constr : technology/westberg/kotlinx/cbor/cardano/PlutusData {
            }

            public final class technology/westberg/kotlinx/cbor/cardano/PlutusData${'$'}DefaultImpls {
            }

            public abstract interface annotation class technology/westberg/kotlinx/cbor/cardano/dsl/CardanoCborDsl : java/lang/annotation/Annotation {
            }
            """.trimIndent()

        val entries = VerifyPublishedArtifactsTask.extractRequiredJavadocEntriesFromAbi(abi)
        assertEquals(
            setOf(
                "technology/westberg/kotlinx/cbor/Cbor.html",
                "technology/westberg/kotlinx/cbor/package-summary.html",
                "technology/westberg/kotlinx/cbor/dsl/CborDsl.html",
                "technology/westberg/kotlinx/cbor/dsl/package-summary.html",
                "technology/westberg/kotlinx/cbor/cardano/PlutusData.html",
                "technology/westberg/kotlinx/cbor/cardano/PlutusData.Constr.html",
                "technology/westberg/kotlinx/cbor/cardano/package-summary.html",
                "technology/westberg/kotlinx/cbor/cardano/dsl/CardanoCborDsl.html",
                "technology/westberg/kotlinx/cbor/cardano/dsl/package-summary.html",
            ),
            entries,
        )
    }

    @Test
    fun `verifyNonEmptyJavadocBlock rejects missing or empty blocks and accepts populated docs`() {
        VerifyPublishedArtifactsTask.verifyNonEmptyJavadocBlock(
            html = """<html><body><div class="block"><p>Core CBOR codec.</p></div></body></html>""",
            entryName = "index.html",
            label = "test javadoc JAR",
        )

        assertFailsWith<GradleException> {
            VerifyPublishedArtifactsTask.verifyNonEmptyJavadocBlock(
                html = """<html><body><div class="block">   </div></body></html>""",
                entryName = "index.html",
                label = "test javadoc JAR",
            )
        }

        assertFailsWith<GradleException> {
            VerifyPublishedArtifactsTask.verifyNonEmptyJavadocBlock(
                html = """<html><body><p>No block div</p></body></html>""",
                entryName = "package-summary.html",
                label = "test javadoc JAR",
            )
        }
    }

    @Test
    fun `findBrokenRelativeLinksInDirectory detects broken targets and allows valid links`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val sub = root.resolve("pkg").apply { mkdirs() }
        root.resolve("index.html").writeText(
            """
            <a href="pkg/page.html">valid</a>
            <a href="https://example.com/external">external</a>
            <a href="#section">anchor</a>
            <a href="pkg/missing.html">broken</a>
            """.trimIndent(),
        )
        sub.resolve("page.html").writeText("""<a href="../index.html">back</a>""")

        val broken = VerifyPublishedArtifactsTask.findBrokenRelativeLinksInDirectory(root)
        assertEquals(listOf("index.html -> pkg/missing.html"), broken)
    }

    @Test
    fun `findBrokenRelativeLinksInJar ignores dokka javadoc template links and flags real broken links`(
        @TempDir tempDir: Path,
    ) {
        val jarFile = tempDir.resolve("sample-javadoc.jar").toFile()
        writeJar(
            jarFile = jarFile,
            entries =
                mapOf(
                    "index.html" to
                        """
                        <a href="overview-tree.html">Tree</a>
                        <a href="package-summary.html">Pkg</a>
                        <a href=pkg/Type.html>Type</a>
                        <a href="pkg/Missing.html">Broken</a>
                        """.trimIndent(),
                    "index-files/index-1.html" to
                        """
                        <a href="package-summary.html">Pkg</a>
                        <a href="../pkg/Type.html">Type</a>
                        """.trimIndent(),
                    "pkg/Type.html" to
                        """
                        <a href="package-tree.html">Tree</a>
                        <a href="../index.html">Home</a>
                        """.trimIndent(),
                ),
        )

        val broken = VerifyPublishedArtifactsTask.findBrokenRelativeLinksInJar(jarFile)
        assertEquals(listOf("index.html -> pkg/Missing.html (resolved: pkg/Missing.html)"), broken)
        assertTrue(broken.none { it.contains("overview-tree.html") || it.contains("package-tree.html") })
    }

    private fun writeJar(
        jarFile: File,
        entries: Map<String, String>,
    ) {
        JarOutputStream(FileOutputStream(jarFile)).use { jos ->
            for ((name, content) in entries) {
                jos.putNextEntry(JarEntry(name))
                jos.write(content.toByteArray(Charsets.UTF_8))
                jos.closeEntry()
            }
        }
    }
}
