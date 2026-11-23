package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublishingAndJavaApiTest {
    private data class PomDependency(
        val groupId: String,
        val artifactId: String,
        val version: String,
        val scope: String,
    ) {
        val coordinates: String get() = "$groupId:$artifactId:$version"
    }

    private fun requiredProperty(name: String): String = requireNotNull(System.getProperty(name)) { "Missing system property: $name" }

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
                        "Compile dependency ${dep.coordinates} from POM was not resolved"
                    }
                }
        val compileClasspath = (listOf(mainJar) + compileJars).joinToString(File.pathSeparator)
        val runtimeClasspath = (listOf(mainJar) + artifactMap.values.distinct()).joinToString(File.pathSeparator)
        return compileClasspath to runtimeClasspath
    }

    private fun javaExecutable(tool: String): String {
        val suffix = if (System.getProperty("os.name").lowercase().contains("win")) ".exe" else ""
        return Path.of(System.getProperty("java.home"), "bin", "$tool$suffix").toString()
    }

    private fun runProcess(command: List<String>): Pair<Int, String> {
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return exitCode to output
    }

    @Test
    fun `generated POM exports coroutines in compile scope and preserves coordinates and metadata`() {
        val (root, dependencies) = parsePom()
        assertEquals("kotlinx.cbor", root.childText("groupId"))
        assertEquals("kotlinx-cbor", root.childText("artifactId"))
        assertEquals("KotlinX Cbor", root.childText("name"))
        assertEquals("Kotlin Cbor implementation", root.childText("description"))
        assertEquals("https://github.com/AndrewWestberg/kotlinx-cbor", root.childText("url"))

        val developer = root.childElement("developers").childElement("developer")
        assertEquals("AndrewWestberg", developer.childText("id"))
        assertEquals("Andrew Westberg", developer.childText("name"))
        assertEquals("andrewwestberg@gmail.com", developer.childText("email"))
        assertNull(developer.childTextOrNull("organization"))

        val coroutinesDep = dependencies.firstOrNull { it.artifactId == "kotlinx-coroutines-core-jvm" }
        assertTrue(coroutinesDep != null, "Expected kotlinx-coroutines-core-jvm in POM dependencies: $dependencies")
        assertEquals("org.jetbrains.kotlinx", coroutinesDep.groupId)
        assertEquals("compile", coroutinesDep.scope)

        val stdlibDep = dependencies.firstOrNull { it.artifactId == "kotlin-stdlib" }
        assertTrue(stdlibDep != null, "Expected kotlin-stdlib in POM dependencies: $dependencies")
        assertEquals("compile", stdlibDep.scope)

        assertFalse(
            dependencies.any { it.artifactId.contains("kotlinx-coroutines-jdk8") },
            "Unused kotlinx-coroutines-jdk8 should not be published in POM dependencies: $dependencies"
        )
    }

    @Test
    fun `sources and javadoc jars are valid archives`() {
        val sourcesJarFile = File(requiredProperty("kotlinx.cbor.sourcesJar"))
        val javadocJarFile = File(requiredProperty("kotlinx.cbor.javadocJar"))
        assertTrue(sourcesJarFile.isFile, "Expected sourcesJar at ${sourcesJarFile.absolutePath}")
        assertTrue(javadocJarFile.isFile, "Expected javadocJar at ${javadocJarFile.absolutePath}")

        JarFile(sourcesJarFile).use { jar ->
            val entries = jar.entries().asSequence().map { it.name }.toSet()
            assertTrue("kotlinx/cbor/CborChannel.kt" in entries, "Missing CborChannel.kt in sourcesJar: $entries")
            assertTrue("kotlinx/cbor/buffer/LongByteBuffer.kt" in entries, "Missing LongByteBuffer.kt in sourcesJar")
            assertTrue("kotlinx/cbor/model/CborDataItem.kt" in entries, "Missing CborDataItem.kt in sourcesJar")
        }

        JarFile(javadocJarFile).use { jar ->
            assertTrue(jar.manifest != null, "Expected MANIFEST.MF in javadocJar")
            val entries = jar.entries().asSequence().map { it.name }.toList()
            assertTrue(entries.isNotEmpty(), "Expected non-empty archive structure in javadocJar")
        }
    }

    @Test
    fun `toByteArray and CborTag Long constructors preserve positions and unsigned 64-bit tags`() =
        runBlocking {
            val empty = LongByteBuffer.allocate(0)
            assertContentEquals(byteArrayOf(), empty.toByteArray())

            val buffer = LongByteBuffer.allocate(5)
            buffer.put(10).put(20).put(30).put(40).flip()
            assertEquals(10.toByte(), buffer.get())
            assertEquals(1L, buffer.position)
            val sliceBytes = buffer.toByteArray()
            assertContentEquals(byteArrayOf(20, 30, 40), sliceBytes)
            assertEquals(1L, buffer.position)
            assertEquals(4L, buffer.limit)
            sliceBytes[0] = 99
            assertEquals(20.toByte(), buffer.get())

            val simpleTag = CborTag(42L)
            assertEquals(CborTag(42uL), simpleTag)
            val nestedTag = CborTag(43L, simpleTag)
            assertEquals(CborTag(43uL, CborTag(42uL)), nestedTag)
            val maxUnsignedTag = CborTag(-1L)
            assertEquals(ULong.MAX_VALUE, maxUnsignedTag.ulongValue)
            assertEquals(CborTag(ULong.MAX_VALUE), maxUnsignedTag)
            assertContentEquals(
                "dbffffffffffffffff00".hexToByteArray(),
                CborInteger(0L, maxUnsignedTag).encodeCbor().toByteArray()
            )
            assertNotEquals(CborTag(1L), CborTag(2L))
        }

    @Test
    fun `javac release 21 compiles and executes consumer against POM compile dependencies without preview`(
        @TempDir tempDir: Path
    ) {
        val (compileClasspath, runtimeClasspath) = compileConsumerClasspath()
        val javaSource = tempDir.resolve("JavaConsumer.java")
        Files.writeString(
            javaSource,
            """
            import java.math.BigInteger;
            import java.nio.ByteBuffer;
            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.LinkedHashMap;
            import kotlinx.cbor.CborChannel;
            import kotlinx.cbor.buffer.LongByteBuffer;
            import kotlinx.cbor.buffer.LongCircularByteBuffer;
            import kotlinx.cbor.canonical.CanonicalMap;
            import kotlinx.cbor.model.*;
            import kotlinx.coroutines.flow.Flow;

            public class JavaConsumer {
                static abstract class CustomDataItem extends CborDataItem {
                    CustomDataItem() {
                        super(CborMajorType.OTHER);
                    }
                    CustomDataItem(CborTag tag) {
                        super(CborMajorType.OTHER, tag);
                    }
                }

                static final class CustomDiscreteNumber extends CborDiscreteNumber {
                    CustomDiscreteNumber(long value) {
                        super(value, CborMajorType.POSITIVE_INTEGER);
                    }
                    CustomDiscreteNumber(long value, CborTag tag) {
                        super(value, CborMajorType.POSITIVE_INTEGER, tag);
                    }
                }

                static final class CustomOther extends CborOther {
                    CustomOther() {
                        super(CborOtherType.BREAK);
                    }
                    CustomOther(CborTag tag) {
                        super(CborOtherType.BREAK, tag);
                    }
                }

                public static void main(String[] args) {
                    CborChannel channel = new CborChannel(1024L);
                    Flow<LongByteBuffer> byteFlow = channel.asByteBufferFlow();
                    if (byteFlow == null) throw new AssertionError("Expected non-null Flow");

                    LongByteBuffer buf = LongByteBuffer.allocate(4L);
                    buf.put((byte) 0x01).put((byte) 0x02).flip();
                    if (!Arrays.equals(new byte[] {1, 2}, buf.toByteArray()) || buf.position() != 0L) {
                        throw new AssertionError("Unexpected LongByteBuffer.toByteArray result");
                    }

                    LongByteBuffer wrapped = LongByteBuffer.wrap(new byte[] {3, 4, 5});
                    LongCircularByteBuffer ring = LongCircularByteBuffer.allocate(16L);
                    ring.put(ByteBuffer.wrap(wrapped.toByteArray()));

                    CborTag outerTag = new CborTag(1L);
                    CborTag innerTag = new CborTag(2L, outerTag);

                    CborInteger iLong = new CborInteger(42L);
                    CborInteger iLongTagged = new CborInteger(42L, innerTag);
                    CborInteger iBig = new CborInteger(BigInteger.valueOf(100L));
                    CborInteger iBigTagged = new CborInteger(BigInteger.TEN, outerTag);
                    CborInteger iStr = new CborInteger("18446744073709551615");
                    CborInteger iStrTagged = new CborInteger("-18446744073709551616", outerTag);

                    CborTextString text = new CborTextString("hello");
                    CborTextString textTagged = new CborTextString("world", outerTag);
                    CborByteString bytes = new CborByteString(wrapped);
                    CborByteString bytesTagged = new CborByteString(wrapped, outerTag);
                    CborFloat dbl = new CborFloat(3.5);
                    CborFloat half = new CborFloat(1.5, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT);
                    CborFloat single = new CborFloat(2.5, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, outerTag);
                    CborSimpleValue svByte = new CborSimpleValue((byte) 16);
                    CborSimpleValue svByteTagged = new CborSimpleValue((byte) 32, outerTag);
                    CborSimpleValue svType = new CborSimpleValue(CborSimpleValueType.TRUE);
                    CborSimpleValue svTypeTagged = new CborSimpleValue(CborSimpleValueType.NULL, outerTag);

                    CborArray array = new CborArray(new ArrayList<>());
                    array.add(iLong);
                    array.add(iLongTagged);
                    array.add(iBig);
                    array.add(iBigTagged);
                    array.add(iStr);
                    array.add(iStrTagged);
                    array.add(text);
                    array.add(textTagged);
                    array.add(bytes);
                    array.add(bytesTagged);
                    array.add(dbl);
                    array.add(half);
                    array.add(single);
                    array.add(svByte);
                    array.add(svByteTagged);
                    array.add(svType);
                    array.add(svTypeTagged);
                    array.add(new CustomDiscreteNumber(7L, outerTag));
                    array.add(new CustomOther(outerTag));

                    CborMap map = new CborMap(new LinkedHashMap<>(), outerTag);
                    map.put(text, array);

                    CanonicalMap canonical = new CanonicalMap();
                    canonical.put(new CborTextString("bb"), iLong);
                    canonical.put(new CborTextString("a"), iBig);
                    if (!canonical.firstKey().equals(new CborTextString("a"))) {
                        throw new AssertionError("CanonicalMap ordering failed");
                    }
                }
            }
            """.trimIndent()
        )

        val classesDir = tempDir.resolve("java-classes").also { Files.createDirectories(it) }
        val (javacExit, javacOutput) =
            runProcess(
                listOf(
                    javaExecutable("javac"),
                    "--release",
                    "21",
                    "-Xlint:all",
                    "-Werror",
                    "-cp",
                    compileClasspath,
                    "-d",
                    classesDir.toString(),
                    javaSource.toString(),
                )
            )
        assertEquals(0, javacExit, "javac --release 21 failed:\n$javacOutput")

        val (javaExit, javaOutput) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    "$classesDir${File.pathSeparator}$runtimeClasspath",
                    "JavaConsumer",
                )
            )
        assertEquals(0, javaExit, "JavaConsumer execution failed:\n$javaOutput")
    }

    @Test
    fun `kotlinc compiles and executes consumer against POM compile dependencies and hides MemorySegment`(
        @TempDir tempDir: Path
    ) {
        val (compileClasspath, runtimeClasspath) = compileConsumerClasspath()
        val kotlinCompilerClasspath = requiredProperty("kotlinx.cbor.kotlinCompilerClasspath")

        val ktSource = tempDir.resolve("KotlinConsumer.kt")
        Files.writeString(
            ktSource,
            """
            import kotlinx.cbor.CborChannel
            import kotlinx.cbor.buffer.LongByteBuffer
            import kotlinx.cbor.ktx.cborArray
            import kotlinx.cbor.ktx.cborMap
            import kotlinx.cbor.model.*
            import kotlinx.coroutines.flow.toList
            import kotlinx.coroutines.runBlocking

            fun main() = runBlocking {
                val payload = cborMap {
                    add(
                        CborTextString("items") to cborArray(tag = CborTag(42L)) {
                            add(CborInteger(7L, CborTag(1uL)))
                            add(CborByteString(LongByteBuffer.wrap(byteArrayOf(9, 8))))
                            add(CborFloat(1.5))
                            add(CborSimpleValue.TRUE)
                        }
                    )
                }
                val encoded = payload.encodeCbor().toByteArray()
                val channel = CborChannel(encoded.size.toLong() + 16L)
                channel.write(LongByteBuffer.wrap(encoded))
                channel.close()
                val decoded = channel.asCborDataItemFlow().toList()
                check(decoded.size == 1 && decoded[0] == payload) {
                    "Round-trip mismatch: ${'$'}decoded"
                }
            }
            """.trimIndent()
        )

        val classesDir = tempDir.resolve("kt-classes").also { Files.createDirectories(it) }
        val (kotlincExit, kotlincOutput) =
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
                    classesDir.toString(),
                    ktSource.toString(),
                )
            )
        assertEquals(0, kotlincExit, "kotlinc failed:\n$kotlincOutput")

        val (runExit, runOutput) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    "$classesDir${File.pathSeparator}$runtimeClasspath",
                    "KotlinConsumerKt",
                )
            )
        assertEquals(0, runExit, "KotlinConsumerKt execution failed:\n$runOutput")

        val forbiddenSource = tempDir.resolve("ForbiddenInternalAccess.kt")
        Files.writeString(
            forbiddenSource,
            """
            import kotlinx.cbor.buffer.LongByteBuffer
            import kotlinx.cbor.model.CborInteger

            fun illegalAccess(buf: LongByteBuffer, item: CborInteger): Any? {
                val a = buf.asSlice()
                val b = item.cbor
                return a to b
            }
            """.trimIndent()
        )
        val forbiddenDir = tempDir.resolve("forbidden-classes").also { Files.createDirectories(it) }
        val (forbiddenExit, _) =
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
                    forbiddenDir.toString(),
                    forbiddenSource.toString(),
                )
            )
        assertNotEquals(0, forbiddenExit, "Expected internal MemorySegment APIs to be inaccessible to external Kotlin callers")
    }
}
