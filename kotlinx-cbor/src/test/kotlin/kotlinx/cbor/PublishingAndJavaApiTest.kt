package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.runBlocking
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@Timeout(value = 5, unit = TimeUnit.MINUTES)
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

    private fun parsePom(propertyName: String = "kotlinx.cbor.pomFile"): Pair<Element, List<PomDependency>> {
        val pomFile = File(requiredProperty(propertyName))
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

    private fun resolvedArtifactMap(propertyName: String = "kotlinx.cbor.resolvedArtifacts"): Map<String, String> =
        requiredProperty(propertyName)
            .split('|')
            .filter(String::isNotBlank)
            .associate { entry ->
                val idx = entry.indexOf('=')
                entry.substring(0, idx) to entry.substring(idx + 1)
            }

    private fun compileConsumerClasspath(
        pomProp: String = "kotlinx.cbor.pomFile",
        resolvedProp: String = "kotlinx.cbor.resolvedArtifacts",
        mainJarProp: String = "kotlinx.cbor.mainJar",
    ): Pair<String, String> {
        val (_, dependencies) = parsePom(pomProp)
        val artifactMap = resolvedArtifactMap(resolvedProp)
        val mainJar = requiredProperty(mainJarProp)
        assertTrue(File(mainJar).isFile, "Expected main JAR at $mainJar")
        val compileJars =
            dependencies
                .filter { it.scope == "compile" }
                .map { dep ->
                    requireNotNull(artifactMap[dep.coordinates]) {
                        "Compile dependency ${dep.coordinates} from POM was not resolved in $artifactMap"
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

    private fun subprocessTimeoutSeconds(): Long =
        System
            .getProperty(SUBPROCESS_TIMEOUT_SECONDS_PROPERTY)
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?: DEFAULT_SUBPROCESS_TIMEOUT_SECONDS

    private fun destroyProcessTree(process: Process) {
        val initialDescendants = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
        runCatching { process.destroyForcibly() }
        val remainingDescendants = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
        val allDescendants = (initialDescendants + remainingDescendants).distinct()
        for (descendant in allDescendants) {
            runCatching { descendant.destroyForcibly() }
        }
        runCatching { process.waitFor(5, TimeUnit.SECONDS) }
        for (descendant in allDescendants) {
            runCatching { descendant.onExit().get(5, TimeUnit.SECONDS) }
        }
    }

    internal fun runProcess(
        command: List<String>,
        timeoutMillis: Long = TimeUnit.SECONDS.toMillis(subprocessTimeoutSeconds()),
    ): Pair<Int, String> {
        val outputFile = Files.createTempFile("kotlinx-cbor-process-", ".log")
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
                fail(
                    "Child process timed out after ${timeoutMillis}ms: ${command.joinToString(" ")}\n" +
                        "Captured output:\n$capturedOutput",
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
            runCatching { Files.deleteIfExists(outputFile) }
        }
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
            val entries = jar.entries().asSequence().map { it.name }.toSet()
            assertTrue("index.html" in entries, "Missing index.html in javadocJar: $entries")
            assertTrue("kotlinx/cbor/Cbor.html" in entries, "Missing kotlinx/cbor/Cbor.html in javadocJar: $entries")
            assertTrue("kotlinx/cbor/CborChannel.html" in entries, "Missing kotlinx/cbor/CborChannel.html in javadocJar: $entries")
            assertTrue(
                "kotlinx/cbor/CborEncoderConfig.html" in entries,
                "Missing kotlinx/cbor/CborEncoderConfig.html in javadocJar: $entries",
            )
            assertTrue(
                "kotlinx/cbor/CborDecoderConfig.html" in entries,
                "Missing kotlinx/cbor/CborDecoderConfig.html in javadocJar: $entries",
            )
            assertFalse(
                entries.any { it.contains("cardano", ignoreCase = true) },
                "Core kotlinx-cbor javadocJar must not contain Cardano docs: $entries",
            )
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
            import java.io.ByteArrayOutputStream;
            import java.io.IOException;
            import java.math.BigInteger;
            import java.net.URI;
            import java.nio.ByteBuffer;
            import java.time.Instant;
            import java.time.OffsetDateTime;
            import java.time.ZoneOffset;
            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.LinkedHashMap;
            import java.util.List;
            import kotlinx.cbor.CanonicalMode;
            import kotlinx.cbor.CanonicalSortOrder;
            import kotlinx.cbor.Cbor;
            import kotlinx.cbor.CborBytePipe;
            import kotlinx.cbor.CborChannel;
            import kotlinx.cbor.CborCodec;
            import kotlinx.cbor.CborDecodeResult;
            import kotlinx.cbor.CborDecoderConfig;
            import kotlinx.cbor.CborEncoderConfig;
            import kotlinx.cbor.CborException;
            import kotlinx.cbor.CborGenerator;
            import kotlinx.cbor.CborParser;
            import kotlinx.cbor.CborReadContext;
            import kotlinx.cbor.CborTokenType;
            import kotlinx.cbor.CborWriteContext;
            import kotlinx.cbor.DuplicateMapKeyPolicy;
            import kotlinx.cbor.MapKeyTracking;
            import kotlinx.cbor.buffer.LongByteBuffer;
            import kotlinx.cbor.buffer.LongCircularByteBuffer;
            import kotlinx.cbor.canonical.CanonicalMap;
            import kotlinx.cbor.model.*;
            import kotlinx.coroutines.flow.Flow;

            public class JavaConsumer {
                public static void main(String[] args) throws CborException {
                    if (!IOException.class.isAssignableFrom(CborException.class)) {
                        throw new AssertionError("CborException must extend IOException");
                    }
                    CborException oneArg = new CborException("one-arg");
                    CborException twoArg = new CborException("two-arg", new IOException("io-cause"));
                    if (!"one-arg".equals(oneArg.getMessage()) || twoArg.getCause() == null) {
                        throw new AssertionError("CborException 1-arg / 2-arg constructors failed");
                    }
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
                    CborTag maxTag = new CborTag(-1L);
                    if (outerTag.getUlongValue() != 1L ||
                        outerTag.getTagNumber() != 1L ||
                        outerTag.encodedSize() != 1L ||
                        innerTag.encodedSize() != 2L ||
                        maxTag.getUlongValue() != -1L ||
                        maxTag.getTagNumber() != -1L ||
                        maxTag.encodedSize() != 9L ||
                        !"18446744073709551615".equals(Long.toUnsignedString(maxTag.getUlongValue()))) {
                        throw new AssertionError("CborTag Java 21 getters or encodedSize failed");
                    }

                    CborInteger iByte = new CborInteger((byte) -8);
                    CborInteger iShort = new CborInteger((short) 1024);
                    CborInteger iInt = new CborInteger(42);
                    CborInteger iLong = new CborInteger(42L);
                    CborInteger iLongTagged = new CborInteger(42L, innerTag);
                    if (iByte.byteValueExact() != (byte) -8 ||
                        iShort.shortValueExact() != (short) 1024 ||
                        iInt.intValueExact() != 42 ||
                        iLong.longValueExact() != 42L ||
                        iInt.ubyteValueExact() != (byte) 42 ||
                        iInt.ushortValueExact() != (short) 42 ||
                        iInt.uintValueExact() != 42 ||
                        iInt.ulongValueExact() != 42L ||
                        iLongTagged.encodedSize() != 4L) {
                        throw new AssertionError("Exact integer extractors or encodedSize failed in Java");
                    }
                    CborInteger iBig = new CborInteger(BigInteger.valueOf(100L));
                    CborInteger iBigTagged = new CborInteger(BigInteger.TEN, outerTag);
                    CborInteger iStr = new CborInteger("18446744073709551615");
                    CborInteger iStrTagged = new CborInteger("-18446744073709551616", outerTag);
                    if (iStr.getUlongValue() != -1L ||
                        iStr.getRawWireArgument() != -1L ||
                        iStr.ulongValueExact() != -1L) {
                        throw new AssertionError("Unsigned 64-bit CborDiscreteNumber getters failed in Java");
                    }

                    CborTextString text = new CborTextString("hello");
                    CborTextString textTagged = new CborTextString("world", outerTag);
                    CborByteString bytes = new CborByteString(wrapped);
                    CborByteString bytesDirect = new CborByteString(new byte[] {9, 8});
                    CborByteString bytesTagged = new CborByteString(wrapped, outerTag);
                    CborFloat dbl = new CborFloat(3.5);
                    CborFloat flt = new CborFloat(2.25f);
                    CborFloat half = new CborFloat(1.5, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT);
                    CborFloat single = new CborFloat(2.5, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT, outerTag);
                    if (flt.getFloatValue() != 2.25f || dbl.getDoubleValue() != 3.5) {
                        throw new AssertionError("Float/Double readers failed in Java");
                    }
                    CborSimpleValue svBool = new CborSimpleValue(true);
                    CborSimpleValue svByte = new CborSimpleValue((byte) 16);
                    CborSimpleValue svByteTagged = new CborSimpleValue((byte) 32, outerTag);
                    CborSimpleValue svType = new CborSimpleValue(CborSimpleValueType.TRUE);
                    CborSimpleValue svTypeTagged = new CborSimpleValue(CborSimpleValueType.NULL, outerTag);
                    CborSimpleValue sv200 = CborSimpleValue.ofUnsigned(200);
                    if (!svBool.getBooleanValue() ||
                        svTypeTagged.getBooleanValueOrNull() != null ||
                        !CborSimpleValue.TRUE.equals(svBool) ||
                        CborSimpleValue.FALSE.getBooleanValue() ||
                        CborSimpleValue.NULL.getIntValue() != 22 ||
                        CborSimpleValue.UNDEFINED.getIntValue() != 23 ||
                        CborSimpleValue.RESERVED.getCborSimpleValueType() != CborSimpleValueType.RESERVED ||
                        sv200.getIntValue() != 200 ||
                        Byte.toUnsignedInt(sv200.getUnsignedValue()) != 200) {
                        throw new AssertionError("CborSimpleValue constants or unsigned readers failed in Java");
                    }

                    CborArray array = new CborArray(new ArrayList<>());
                    array.add(iByte);
                    array.add(iShort);
                    array.add(iInt);
                    array.add(iLong);
                    array.add(iLongTagged);
                    array.add(iBig);
                    array.add(iBigTagged);
                    array.add(iStr);
                    array.add(iStrTagged);
                    array.add(text);
                    array.add(textTagged);
                    array.add(bytes);
                    array.add(bytesDirect);
                    array.add(bytesTagged);
                    array.add(dbl);
                    array.add(flt);
                    array.add(half);
                    array.add(single);
                    array.add(svBool);
                    array.add(svByte);
                    array.add(svByteTagged);
                    array.add(svType);
                    array.add(svTypeTagged);
                    if (array.getByte(0) != (byte) -8 ||
                        array.getInt(2) != 42 ||
                        array.getUShort(1) != (short) 1024 ||
                        array.getUByte(2) != (byte) 42 ||
                        array.getUInt(2) != 42 ||
                        array.getULong(7) != -1L) {
                        throw new AssertionError("Typed CborArray getters failed in Java");
                    }

                    CborMap map = new CborMap(new LinkedHashMap<>(), outerTag);
                    map.put(text, array);
                    map.put("count", 99);
                    map.put(7L, true);
                    if (map.getInt("count") != 99 ||
                        map.getUByte("count") != (byte) 99 ||
                        map.getUShort("count") != (short) 99 ||
                        map.getUInt("count") != 99 ||
                        map.getULong("count") != 99L ||
                        !map.getBoolean(7L) ||
                        !map.containsKey("count") ||
                        !map.containsKey(7L)) {
                        throw new AssertionError("Typed CborMap operations failed in Java");
                    }

                    // Verify 1-argument and 3-argument static Cbor codecs and configured CborCodec instances
                    byte[] single42 = Cbor.encodeToByteArray(iLong);
                    byte[] padded42 = new byte[] { (byte) 0xff, single42[0], single42[1], (byte) 0xee };
                    if (!Cbor.decodeFull(single42).equals(iLong) ||
                        !Cbor.decodeFull(padded42, 1, 2).equals(iLong)) {
                        throw new AssertionError("1-arg or 3-arg static Cbor.decodeFull failed in Java");
                    }
                    CborDecodeResult first1Arg = Cbor.decodeFirst(new byte[] { 0x01, 0x02 });
                    CborDecodeResult first3Arg = Cbor.decodeFirst(new byte[] { (byte) 0xaa, 0x01, 0x02 }, 1, 2);
                    if (first1Arg.getBytesConsumed() != 1L ||
                        first3Arg.getBytesConsumed() != 1L ||
                        !first1Arg.getItem().equals(new CborInteger(1L)) ||
                        !first3Arg.getItem().equals(new CborInteger(1L))) {
                        throw new AssertionError("1-arg or 3-arg static Cbor.decodeFirst failed in Java");
                    }
                    if (Cbor.decodeSequence(new byte[] { 0x01, 0x02 }).size() != 2) {
                        throw new AssertionError("1-arg static Cbor.decodeSequence failed in Java");
                    }
                    CborCodec configuredCodec = Cbor.configured(
                        CborDecoderConfig.LENGTH_FIRST_CANONICAL,
                        CborEncoderConfig.LENGTH_FIRST_CANONICAL
                    );
                    if (!Cbor.LENGTH_FIRST_CANONICAL.decodeFull(configuredCodec.encodeToByteArray(iLong)).equals(iLong)) {
                        throw new AssertionError("Cbor.configured / LENGTH_FIRST_CANONICAL round-trip failed");
                    }

                    CanonicalMap canonical = new CanonicalMap();
                    canonical.put(new CborTextString("bb"), iLong);
                    canonical.put(new CborTextString("a"), iBig);
                    canonical.put(new CborInteger(100L), iLong);
                    canonical.put(new CborInteger(-1L), iLong);
                    canonical.put(new CborFloat(-0.0), iLong);
                    if (!canonical.firstKey().equals(new CborInteger(100L)) || canonical.get(new CborFloat(0.0)) == null) {
                        throw new AssertionError("CanonicalMap Core Deterministic ordering or -0.0 lookup failed");
                    }
                    CanonicalMap lenCanonical = new CanonicalMap(CanonicalSortOrder.LENGTH_FIRST);
                    lenCanonical.put(new CborInteger(100L), iLong);
                    lenCanonical.put(new CborInteger(-1L), iLong);
                    if (!lenCanonical.firstKey().equals(new CborInteger(-1L))) {
                        throw new AssertionError("CanonicalMap LENGTH_FIRST ordering failed");
                    }
                    CborEncoderConfig posZeroCfg = CborEncoderConfig.CORE_DETERMINISTIC.copy(
                        CanonicalMode.CORE_DETERMINISTIC, true, true, true, false, false, true
                    );
                    if (!posZeroCfg.getCanonicalizeNegativeZero()) {
                        throw new AssertionError("Expected canonicalizeNegativeZero getter in Java");
                    }
                    CborCodec posZeroCodec = Cbor.configured(CborDecoderConfig.CORE_DETERMINISTIC, posZeroCfg);
                    if (!Arrays.equals(new byte[] {(byte) 0xf9, 0x00, 0x00}, posZeroCodec.encodeToByteArray(new CborFloat(-0.0)))) {
                        throw new AssertionError("Expected CborCodec with canonicalizeNegativeZero=true to emit +0.0");
                    }
                    try (CborGenerator posZeroGen = posZeroCodec.createGenerator()) {
                        posZeroGen.writeFloat64Blocking(-0.0);
                        if (!Arrays.equals(new byte[] {(byte) 0xf9, 0x00, 0x00}, posZeroGen.toByteArray())) {
                            throw new AssertionError("Expected CborCodec.createGenerator with canonicalizeNegativeZero=true to emit +0.0");
                        }
                    }
                    LinkedHashMap<CborDataItem, CborDataItem> collidingBignumMap = new LinkedHashMap<>();
                    collidingBignumMap.put(new CborInteger(1L), new CborTextString("basic"));
                    collidingBignumMap.put(CborBignum.encode(BigInteger.ONE, null, false), new CborTextString("bignum"));
                    try {
                        new CanonicalMap(collidingBignumMap);
                        throw new AssertionError("Expected CborException from CanonicalMap(Map) on colliding keys");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) {
                            throw new AssertionError("Expected message on CanonicalMap collision CborException");
                        }
                    }

                    byte[] detBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(new CborMap(canonical));
                    CborDataItem roundTripped = Cbor.decodeFull(detBytes, CborDecoderConfig.CORE_DETERMINISTIC);
                    String formattedDiag = CborDiagnosticNotation.format(roundTripped);
                    if (formattedDiag.isEmpty()) {
                        throw new AssertionError("Expected diagnostic notation");
                    }
                    CborDataItem parsedDiag = CborDiagnosticNotation.parse(formattedDiag);
                    if (!Arrays.equals(detBytes, Cbor.CORE_DETERMINISTIC.encodeToByteArray(parsedDiag))) {
                        throw new AssertionError("Expected CborDiagnosticNotation.parse round-trip in Java");
                    }
                    byte[] directDiagBytes = CborDiagnosticNotation.parseToByteArray("24(<< \"IETF\" >>)");
                    if (!Arrays.equals(new byte[] {(byte) 0xd8, 0x18, 0x45, 0x64, 0x49, 0x45, 0x54, 0x46}, directDiagBytes)) {
                        throw new AssertionError("Expected CborDiagnosticNotation.parseToByteArray embedded CBOR match in Java");
                    }
                    List<CborDataItem> parsedSeq = CborDiagnosticNotation.parseSequence("1, 'hi', b64'AQID'");
                    if (parsedSeq.size() != 3 ||
                        !Cbor.parseDiagnosticSequence("10 20").equals(List.of(new CborInteger(10L), new CborInteger(20L))) ||
                        !Cbor.DEFAULT.parseDiagnosticSequence("30").equals(List.of(new CborInteger(30L)))) {
                        throw new AssertionError("Expected diagnostic sequence parsing in Java");
                    }
                    CborDataItem cborDiagItem = Cbor.parseDiagnostic("[_0 0_0, true]");
                    if (!"[_0 0_0, true]".equals(Cbor.formatDiagnostic(cborDiagItem, true, true)) ||
                        !"[0, true]".equals(Cbor.DEFAULT.formatDiagnostic(cborDiagItem)) ||
                        !Cbor.CORE_DETERMINISTIC.parseDiagnostic("[0, true]").equals(cborDiagItem)) {
                        throw new AssertionError("Expected Cbor / CborCodec parseDiagnostic & formatDiagnostic round-trip in Java");
                    }
                    BigInteger bigVal = BigInteger.ONE.shiftLeft(72);
                    CborDataItem bigItem = CborBignum.encode(bigVal);
                    if (!CborBignum.decode(Cbor.DEFAULT.decodeFull(Cbor.DEFAULT.encodeToByteArray(bigItem))).equals(bigVal)) {
                        throw new AssertionError("Bignum Java round-trip failed");
                    }
                    CborRational r = CborRational.of(1L, 3L);
                    if (!CborRational.decode(r.encodeToByteArray()).equals(r)) {
                        throw new AssertionError("CborRational Java round-trip failed");
                    }

                    // Exercise bounded streaming pipe, generator, and pull parser from Java 21
                    try (CborBytePipe pipe = new CborBytePipe(256L)) {
                        try (CborGenerator gen = new CborGenerator(pipe, CborEncoderConfig.DEFAULT, 64, true)) {
                            gen.writeStartMapBlocking(2L);
                            gen.writeTextStringBlocking("nums");
                            gen.writeStartArrayBlocking(2L);
                            gen.writeLongBlocking(100L);
                            gen.writeLongBlocking(-7L);
                            gen.writeEndArrayBlocking();
                            gen.writeTextStringBlocking("ok");
                            gen.writeBooleanBlocking(true);
                            gen.writeEndMapBlocking();
                            gen.flushBlocking();
                        }
                        CborDecoderConfig streamCfg =
                            new CborDecoderConfig(
                                DuplicateMapKeyPolicy.REJECT,
                                true,
                                false,
                                null,
                                true,
                                512,
                                MapKeyTracking.BOUNDED,
                                128
                            );
                        CborParser parser = new CborParser(pipe, streamCfg);
                        if (parser.nextTokenBlocking() != CborTokenType.START_MAP) {
                            throw new AssertionError("Expected START_MAP");
                        }
                        if (parser.nextTokenBlocking() != CborTokenType.TEXT_STRING || !"nums".equals(parser.readTextBlocking())) {
                            throw new AssertionError("Expected nums key");
                        }
                        if (parser.nextTokenBlocking() != CborTokenType.START_ARRAY) {
                            throw new AssertionError("Expected START_ARRAY");
                        }
                        CborDataItem subArray = parser.readCurrentDataItemBlocking();
                        if (!(subArray instanceof CborArray) || ((CborArray) subArray).size() != 2) {
                            throw new AssertionError("Subtree materialization failed in Java");
                        }
                        if (parser.nextTokenBlocking() != CborTokenType.TEXT_STRING || !"ok".equals(parser.readTextBlocking())) {
                            throw new AssertionError("Expected ok key");
                        }
                        if (parser.nextTokenBlocking() != CborTokenType.SIMPLE_VALUE || !parser.getBooleanValue()) {
                            throw new AssertionError("Expected boolean true");
                        }
                        if (parser.nextTokenBlocking() != CborTokenType.END_MAP || parser.nextTokenBlocking() != null) {
                            throw new AssertionError("Expected END_MAP then EOF");
                        }
                    }

                    Instant ts = Instant.parse("2013-03-21T20:04:00Z");
                    byte[] tag0Bytes = CborDateTime.encodeStandardDateTimeToByteArray(ts);
                    if (!CborDateTime.decodeInstant(tag0Bytes).equals(ts)) {
                        throw new AssertionError("CborDateTime Tag 0 Java round-trip failed");
                    }
                    OffsetDateTime odt = OffsetDateTime.of(2013, 3, 21, 22, 4, 0, 0, ZoneOffset.ofHours(2));
                    if (!CborDateTime.decodeOffsetDateTime(CborDateTime.encodeStandardDateTimeToByteArray(odt)).equals(odt)) {
                        throw new AssertionError("CborDateTime OffsetDateTime Java round-trip failed");
                    }
                    Instant halfSec = Instant.ofEpochSecond(1363896240L, 500_000_000L);
                    if (!CborDateTime.decodeEpochInstant(CborDateTime.encodeEpochDateTimeToByteArray(halfSec)).equals(halfSec)) {
                        throw new AssertionError("CborDateTime Tag 1 Java round-trip failed");
                    }

                    URI exampleUri = URI.create("http://www.example.com");
                    if (!CborUri.decode(CborUri.encodeToByteArray(exampleUri)).equals(exampleUri)) {
                        throw new AssertionError("CborUri Java round-trip failed");
                    }

                    CborByteString embedded = Cbor.DEFAULT.encodeEmbeddedCbor(iLong);
                    if (!Cbor.DEFAULT.decodeEmbeddedCbor(embedded).equals(iLong)) {
                        throw new AssertionError("Embedded CBOR Java round-trip failed");
                    }
                    CborByteString embeddedSeq = Cbor.encodeEmbeddedCborSequence(
                        List.of(iLong, text),
                        Cbor.DEFAULT.getEncoderConfig()
                    );
                    if (!Cbor.decodeEmbeddedCborSequence(embeddedSeq, CborDecoderConfig.DEFAULT).equals(List.of(iLong, text))) {
                        throw new AssertionError("Embedded CBOR sequence Java round-trip failed");
                    }
                    if (embedded.toByteArray().length == 0) {
                        throw new AssertionError("Expected non-empty CborByteString.toByteArray()");
                    }

                    CborDataItem selfDescBig = CborBignum.encode(bigVal, new CborTag(CborTag.SELF_DESCRIBED_CBOR));
                    if (!CborTag.hasOutermostTag(selfDescBig, CborTag.SELF_DESCRIBED_CBOR) ||
                        !CborTags.allTags(selfDescBig).equals(List.of(CborTag.SELF_DESCRIBED_CBOR, CborTag.UNSIGNED_BIGNUM))) {
                        throw new AssertionError("CborTags Java inspection failed");
                    }
                    if (!CborBignum.decode(CborTag.untag(selfDescBig)).equals(bigVal)) {
                        throw new AssertionError("CborTag.untag + CborBignum.decode failed in Java");
                    }

                    // Exercise single-threaded synchronous CborGenerator (>20KB) and AutoCloseable slice CborParser in Java 21
                    byte[] twentyKb = new byte[20_000];
                    Arrays.fill(twentyKb, (byte) 0x5a);
                    ByteArrayOutputStream syncOut = new ByteArrayOutputStream();
                    try (CborGenerator syncGen = CborGenerator.toOutputStream(syncOut, CborEncoderConfig.CORE_DETERMINISTIC)) {
                        syncGen.writeStartMapBlocking(3L);
                        syncGen.writeFieldNameBlocking("zzSkip");
                        syncGen.writeTagBlocking(258L);
                        syncGen.writeStartArrayBlocking(2L);
                        syncGen.writeIntBlocking(1);
                        syncGen.writeIntBlocking(2);
                        syncGen.writeEndArrayBlocking();

                        syncGen.writeFieldNameBlocking("blob");
                        CborWriteContext wctx = syncGen.getWriteContext();
                        if (!"blob".equals(syncGen.getCurrentName()) || !wctx.getInMap() || wctx.getExpectedLength() != 3L) {
                            throw new AssertionError("Unexpected CborWriteContext state in Java");
                        }
                        syncGen.writeByteStringBlocking(twentyKb);

                        syncGen.writeFieldIdBlocking(7L);
                        syncGen.writeTagBlocking(0L);
                        syncGen.writeTextStringBlocking("2026-01-01T00:00:00Z");
                        syncGen.writeEndMapBlocking();
                    }
                    byte[] syncEncoded = syncOut.toByteArray();
                    byte[] paddedSlice = new byte[4 + syncEncoded.length + 3];
                    System.arraycopy(syncEncoded, 0, paddedSlice, 4, syncEncoded.length);

                    try (CborParser sliceParser = CborParser.fromBytes(paddedSlice, 4, syncEncoded.length)) {
                        if (sliceParser.nextTokenBlocking() != CborTokenType.START_MAP) {
                            throw new AssertionError("Expected START_MAP from slice parser");
                        }
                        CborReadContext rctx = sliceParser.getReadContext();
                        if (!rctx.getInMap() || sliceParser.getExpectedLength() != 3L) {
                            throw new AssertionError("Unexpected CborReadContext state in Java");
                        }
                        // Deterministic order sorted keys: 7, "blob", "zzSkip"
                        if (!"7".equals(sliceParser.nextFieldNameBlocking())) {
                            throw new AssertionError("Expected canonical key 7 first");
                        }
                        if (sliceParser.nextTokenBlocking() != CborTokenType.TAG ||
                            sliceParser.nextTokenBlocking() != CborTokenType.TEXT_STRING) {
                            throw new AssertionError("Expected tagged text string for key 7");
                        }
                        if (!sliceParser.getCurrentTags().equals(List.of(0L)) || !"7".equals(sliceParser.getCurrentName())) {
                            throw new AssertionError("Expected retained tag 0 and currentName 7 in Java");
                        }
                        String ts1 = sliceParser.readTextBlocking();
                        String ts2 = sliceParser.readTextBlocking();
                        if (!"2026-01-01T00:00:00Z".equals(ts1) || !ts1.equals(ts2)) {
                            throw new AssertionError("Expected idempotent readTextBlocking in Java");
                        }

                        if (!"blob".equals(sliceParser.nextFieldNameBlocking())) {
                            throw new AssertionError("Expected canonical key blob second");
                        }
                        if (sliceParser.nextTokenBlocking() != CborTokenType.BYTE_STRING) {
                            throw new AssertionError("Expected BYTE_STRING for blob");
                        }
                        byte[] b1 = sliceParser.readBytesBlocking();
                        byte[] b2 = sliceParser.readBytesBlocking();
                        if (!Arrays.equals(twentyKb, b1) || !Arrays.equals(b1, b2)) {
                            throw new AssertionError("Expected idempotent 20KB readBytesBlocking in Java");
                        }

                        if (!"zzSkip".equals(sliceParser.nextFieldNameBlocking())) {
                            throw new AssertionError("Expected canonical key zzSkip third");
                        }
                        if (sliceParser.nextTokenBlocking() != CborTokenType.TAG) {
                            throw new AssertionError("Expected TAG 258 on zzSkip");
                        }
                        sliceParser.skipChildrenBlocking();

                        if (sliceParser.nextFieldNameBlocking() != null || sliceParser.getCurrentToken() != CborTokenType.END_MAP) {
                            throw new AssertionError("Expected END_MAP after skipping zzSkip");
                        }
                        if (sliceParser.readDataItemOrNullBlocking() != null) {
                            throw new AssertionError("Expected clean null EOF from readDataItemOrNullBlocking");
                        }
                        sliceParser.reset();
                        if (sliceParser.getStreamOffset() != 0L || sliceParser.nextTokenBlocking() != CborTokenType.START_MAP) {
                            throw new AssertionError("Expected sliceParser.reset() to rewind to offset 0");
                        }
                    }

                    kotlinx.cbor.CborStreamConstraints customConstraints = new kotlinx.cbor.CborStreamConstraints(512, 32768);
                    CborDecoderConfig keepAllCfg = CborDecoderConfig.DEFAULT.copy(
                        DuplicateMapKeyPolicy.KEEP_ALL,
                        true,
                        false,
                        null,
                        false,
                        512,
                        kotlinx.cbor.MapKeyTracking.FULL,
                        4096,
                        customConstraints,
                        false
                    );
                    CborDataItem singleFull = CborParser.fromBytes(new byte[] {(byte) 0xa2, 0x01, 0x0a, 0x01, 0x0b}, keepAllCfg)
                        .readDataItemFullBlocking();
                    if (((CborMap) singleFull).getEntryPairs().size() != 2) {
                        throw new AssertionError("Expected KEEP_ALL entryPairs size 2 in Java");
                    }

                    // Exercise LongByteBuffer.asString() strict UTF-8 default and replacement overload from Java 21
                    LongByteBuffer badUtf8 = LongByteBuffer.wrap(new byte[] {(byte) 'x', (byte) 'a', (byte) 0xff, (byte) 'z'});
                    badUtf8.position(1L);
                    badUtf8.limit(3L);
                    badUtf8.mark();
                    boolean caughtStrictDefault = false;
                    try {
                        badUtf8.asString();
                    } catch (CborException cborEx) {
                        caughtStrictDefault = cborEx.getOffendingByte() != null && cborEx.getOffendingByte() == 0xff;
                    }
                    if (!caughtStrictDefault || badUtf8.position() != 1L || badUtf8.limit() != 3L || badUtf8.getMark() != 1L) {
                        throw new AssertionError("Expected LongByteBuffer.asString() to throw CborException without mutating state");
                    }
                    boolean caughtStrictExplicit = false;
                    try {
                        badUtf8.asString(true);
                    } catch (CborException expected) {
                        caughtStrictExplicit = true;
                    }
                    if (!caughtStrictExplicit) {
                        throw new AssertionError("Expected LongByteBuffer.asString(true) to throw CborException");
                    }
                    String replaced = badUtf8.asString(false);
                    if (!"a\uFFFD".equals(replaced) || badUtf8.position() != 1L || badUtf8.limit() != 3L) {
                        throw new AssertionError("Expected LongByteBuffer.asString(false) to decode U+FFFD without mutating state");
                    }

                    // Exercise CborBytePipe and CborParser recovery methods (skipBytes, clear, reset) from Java 21
                    CborBytePipe recPipe = new CborBytePipe(64L);
                    recPipe.writeBlocking(new byte[] {0x1c, 0x01, 0x02, 0x18, 0x2a}, 0, 5);
                    CborParser recParser = new CborParser(recPipe);
                    boolean caughtHeader = false;
                    try {
                        recParser.readDataItemBlocking();
                    } catch (CborException expected) {
                        caughtHeader = true;
                    }
                    if (!caughtHeader) {
                        throw new AssertionError("Expected CborException on reserved 0x1c");
                    }
                    if (recParser.skipBytesBlocking(2L) != 2L) {
                        throw new AssertionError("Expected skipBytesBlocking(2L) to skip 2 bytes");
                    }
                    if (!new CborInteger(42L).equals(recParser.readDataItemBlocking())) {
                        throw new AssertionError("Expected 42 after cursor recovery + skipBytesBlocking");
                    }
                    recPipe.writeBlocking(new byte[] {0x1d, 0x1e, 0x1f}, 0, 3);
                    if (recPipe.skipBytes(1L) != 1L) {
                        throw new AssertionError("Expected CborBytePipe.skipBytes(1L) == 1L");
                    }
                    recPipe.clear();
                    recPipe.close();
                    recPipe.reset();
                    recParser.reset();
                    recPipe.writeBlocking(new byte[] {0x07}, 0, 1);
                    recPipe.close();
                    if (!new CborInteger(7L).equals(recParser.readDataItemBlocking())) {
                        throw new AssertionError("Expected 7 after pipe and parser reset()");
                    }

                    // Exercise CborParser unsigned token getters (getTagValue, getUlongValue, getSimpleValue)
                    try (CborParser unsignedParser = CborParser.fromBytes(new byte[] {
                        (byte) 0xd8, 0x2a, (byte) 0x18, (byte) 0xc8, (byte) 0xf8, (byte) 0xc8
                    })) {
                        if (unsignedParser.nextTokenBlocking() != CborTokenType.TAG || unsignedParser.getTagValue() != 42L) {
                            throw new AssertionError("Expected getTagValue() == 42L");
                        }
                        if (unsignedParser.nextTokenBlocking() != CborTokenType.UNSIGNED_INTEGER || unsignedParser.getUlongValue() != 200L) {
                            throw new AssertionError("Expected getUlongValue() == 200L");
                        }
                        if (unsignedParser.nextTokenBlocking() != CborTokenType.SIMPLE_VALUE ||
                            Byte.toUnsignedInt(unsignedParser.getSimpleValue()) != 200) {
                            throw new AssertionError("Expected getSimpleValue() == 200");
                        }
                    }

                    // Exercise AST fidelity controls (Cbor.lockRawSlice, preserveEntryOrder, preserveIndefiniteFraming, shifted CborByteString)
                    byte[] rawOverlong = new byte[] { 0x18, 0x05 };
                    CborDataItem lockedItem = Cbor.lockRawSlice(Cbor.decodeFull(rawOverlong));
                    if (!Cbor.isRawSliceLocked(lockedItem) ||
                        !Arrays.equals(rawOverlong, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lockedItem))) {
                        throw new AssertionError("Expected Cbor.lockRawSlice to preserve wire slice in Java");
                    }
                    LinkedHashMap<CborDataItem, CborDataItem> orderedJavaEntries = new LinkedHashMap<>();
                    orderedJavaEntries.put(new CborTextString("zz"), new CborInteger(1L));
                    orderedJavaEntries.put(new CborTextString("a"), new CborInteger(2L));
                    CborMap preservedMap = new CborMap(orderedJavaEntries, null, false, null, true);
                    if (!preservedMap.getPreserveEntryOrder() ||
                        Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(preservedMap)[1] != 0x62) {
                        throw new AssertionError("Expected CborMap preserveEntryOrder to keep 'zz' first in Java");
                    }
                    CborArray preservedIndef = new CborArray(List.of(new CborInteger(1L)), null, true, null, true);
                    byte[] preservedIndefBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(preservedIndef);
                    if (!preservedIndef.getPreserveIndefiniteFraming() ||
                        !Arrays.equals(new byte[] { (byte) 0x9f, 0x01, (byte) 0xff }, preservedIndefBytes)) {
                        throw new AssertionError("Expected CborArray preserveIndefiniteFraming in Java");
                    }
                    LongByteBuffer shiftedJavaBuf = LongByteBuffer.wrap(new byte[] { 99, 11, 22, 88 });
                    shiftedJavaBuf.position(1L);
                    shiftedJavaBuf.limit(3L);
                    CborByteString shiftedJavaBytes = new CborByteString(shiftedJavaBuf);
                    if (!Arrays.equals(new byte[] { 11, 22 }, shiftedJavaBytes.toByteArray()) || shiftedJavaBuf.position() != 1L) {
                        throw new AssertionError("Expected shifted CborByteString to read position..limit in Java");
                    }

                    // Exercise checked catch (CborException) across Cbor, CborDateTime, CborBignum, CborRational, CborEmbedded, CborUri
                    try {
                        Cbor.decodeFull(new byte[] { (byte) 0x82, 0x01, 0x1c });
                        throw new AssertionError("Expected CborException from Cbor.decodeFull");
                    } catch (CborException e) {
                        if (e.getOffset() == null || e.getOffset() != 2L ||
                            e.getOffendingByte() == null || e.getOffendingByte() != 0x1c ||
                            !"$[1]".equals(e.getContainerPath())) {
                            throw new AssertionError("Unexpected CborException diagnostics: " + e);
                        }
                    }
                    try {
                        CborDateTime.decodeInstant(new byte[] { 0x01 });
                        throw new AssertionError("Expected CborException from CborDateTime.decodeInstant");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        CborBignum.decode(new byte[] { 0x60 });
                        throw new AssertionError("Expected CborException from CborBignum.decode");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        CborRational.decode(new byte[] { 0x01 });
                        throw new AssertionError("Expected CborException from CborRational.decode");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        CborEmbedded.decode(new byte[] { 0x01 });
                        throw new AssertionError("Expected CborException from CborEmbedded.decode");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        CborUri.decode(new byte[] { 0x01 });
                        throw new AssertionError("Expected CborException from CborUri.decode");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        CborSimpleValue.ofUnsigned(24);
                        throw new AssertionError("Expected CborException for reserved simple value 24");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        CborDiagnosticNotation.parse("1(");
                        throw new AssertionError("Expected CborException from CborDiagnosticNotation.parse");
                    } catch (CborException expected) {
                        if (expected.getOffset() == null) throw new AssertionError("Expected diagnostic offset on CborException");
                    }
                    try {
                        Cbor.parseDiagnostic("invalid");
                        throw new AssertionError("Expected CborException from Cbor.parseDiagnostic");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }
                    try {
                        Cbor.CORE_DETERMINISTIC.parseDiagnostic("[_ 1]");
                        throw new AssertionError("Expected CborException from CborCodec.parseDiagnostic");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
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
            import kotlinx.cbor.Cbor
            import kotlinx.cbor.CborChannel
            import kotlinx.cbor.buffer.LongByteBuffer
            import kotlinx.cbor.ktx.cborArray
            import kotlinx.cbor.ktx.cborMap
            import kotlinx.cbor.model.*
            import kotlinx.coroutines.flow.toList
            import kotlinx.coroutines.runBlocking
            import java.net.URI
            import java.time.Instant

            fun describeExhaustively(item: CborDataItem): String =
                when (item) {
                    is CborInteger -> "int:${'$'}{item.toDiagnosticString(false)}"
                    is CborByteString -> "bytes:${'$'}{item.byteLength}"
                    is CborTextString -> "text:${'$'}{item.value}"
                    is CborArray -> "arr:${'$'}{item.size}"
                    is CborMap -> "map:${'$'}{item.size}"
                    is CborSimpleValue -> "simple:${'$'}{item.unsignedValue}"
                    is CborFloat -> "float:${'$'}{item.doubleValue}"
                }

            fun main() = runBlocking {
                val payload = cborMap {
                    add(
                        CborTextString("items") to cborArray(tag = CborTag(42L)) {
                            add(7L, CborTag(1uL))
                            add(byteArrayOf(9, 8))
                            add(1.5f)
                            add(true)
                        }
                    )
                    put("count", 12)
                    put(9L, "nine")
                }
                check(payload.getInt("count") == 12 && payload.getString(9L) == "nine")
                check(describeExhaustively(payload).startsWith("map:"))
                val encoded = payload.encodeCbor().toByteArray()
                val channel = CborChannel(encoded.size.toLong() + 16L)
                channel.write(LongByteBuffer.wrap(encoded))
                channel.close()
                val decoded = channel.asCborDataItemFlow().toList()
                check(decoded.size == 1 && decoded[0] == payload) {
                    "Round-trip mismatch: ${'$'}decoded"
                }
                val ts = Instant.parse("2013-03-21T20:04:00Z")
                check(ts.toCborStandardDateTime().toInstant() == ts)
                check(ts.toCborEpochDateTime().toInstant() == ts)
                val uri = URI("https://example.org")
                check(uri.toCborUri().toUri() == uri)
                val embedded = payload.encodeEmbeddedCbor()
                check(embedded.decodeEmbeddedCbor() == payload)
                val wrapped = Cbor.decodeFull(Cbor.encodeToByteArray(CborMap(payload, tag = CborTag(CborTag.SELF_DESCRIBED_CBOR))))
                check(wrapped.hasOutermostTag(CborTag.SELF_DESCRIBED_CBOR) && wrapped.untag() == payload)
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

        val negativeChecks =
            listOf(
                "SealedSubclass.kt" to
                    """
                    import kotlinx.cbor.model.*
                    class IllegalItem : CborDataItem(CborMajorType.OTHER)
                    """.trimIndent(),
                "BareTagInContainer.kt" to
                    """
                    import kotlinx.cbor.ktx.cborArray
                    import kotlinx.cbor.model.CborTag
                    fun bad() = cborArray { add(CborTag(1L)) }
                    """.trimIndent(),
                "DslReceiverLeak.kt" to
                    """
                    import kotlinx.cbor.ktx.cborMap
                    fun leak() = cborMap {
                        putArray("nested") {
                            put("outerLeak", 1)
                        }
                    }
                    """.trimIndent(),
            )
        for ((fileName, code) in negativeChecks) {
            val negFile = tempDir.resolve(fileName)
            Files.writeString(negFile, code)
            val negOutDir = tempDir.resolve("neg-$fileName").also { Files.createDirectories(it) }
            val (negExit, _) =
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
                        negOutDir.toString(),
                        negFile.toString(),
                    )
                )
            assertNotEquals(0, negExit, "Expected $fileName to be rejected by kotlinc")
        }
    }

    @Test
    fun `core kotlinx-cbor jars contain zero cardano domain types and cardano POM exports core in compile scope`() {
        val coreMainJar = File(requiredProperty("kotlinx.cbor.mainJar"))
        val coreSourcesJar = File(requiredProperty("kotlinx.cbor.sourcesJar"))
        JarFile(coreMainJar).use { jar ->
            val cardanoEntries = jar.entries().asSequence().map { it.name }.filter { it.contains("cardano", ignoreCase = true) }.toList()
            assertTrue(cardanoEntries.isEmpty(), "Core kotlinx-cbor JAR must not contain Cardano classes: $cardanoEntries")
        }
        JarFile(coreSourcesJar).use { jar ->
            val cardanoSources = jar.entries().asSequence().map { it.name }.filter { it.contains("cardano", ignoreCase = true) }.toList()
            assertTrue(cardanoSources.isEmpty(), "Core kotlinx-cbor sourcesJar must not contain Cardano sources: $cardanoSources")
        }

        val (cardanoRoot, cardanoDeps) = parsePom("kotlinx.cbor.cardano.pomFile")
        assertEquals("kotlinx.cbor", cardanoRoot.childText("groupId"))
        assertEquals("kotlinx-cbor-cardano", cardanoRoot.childText("artifactId"))
        assertEquals("KotlinX Cbor Cardano", cardanoRoot.childText("name"))
        assertEquals(
            "Cardano CDDL, ledger, and Plutus Data CBOR extensions for KotlinX Cbor",
            cardanoRoot.childText("description"),
        )
        assertEquals("https://github.com/AndrewWestberg/kotlinx-cbor", cardanoRoot.childText("url"))

        val coreDep = cardanoDeps.firstOrNull { it.groupId == "kotlinx.cbor" && it.artifactId == "kotlinx-cbor" }
        assertTrue(coreDep != null, "Expected kotlinx.cbor:kotlinx-cbor dependency in kotlinx-cbor-cardano POM: $cardanoDeps")
        assertEquals("compile", coreDep.scope)

        val cardanoMainJar = File(requiredProperty("kotlinx.cbor.cardano.mainJar"))
        val cardanoSourcesJar = File(requiredProperty("kotlinx.cbor.cardano.sourcesJar"))
        val cardanoJavadocJar = File(requiredProperty("kotlinx.cbor.cardano.javadocJar"))
        assertTrue(cardanoMainJar.isFile)
        assertTrue(cardanoSourcesJar.isFile)
        assertTrue(cardanoJavadocJar.isFile)

        JarFile(cardanoMainJar).use { jar ->
            val ouroborosEntries =
                jar
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .filter { it.startsWith("kotlinx/cbor/cardano/ouroboros/") }
                    .toList()
            assertTrue(ouroborosEntries.isEmpty(), "Cardano main JAR must not contain ouroboros mux classes: $ouroborosEntries")
        }

        JarFile(cardanoSourcesJar).use { jar ->
            val entries = jar.entries().asSequence().map { it.name }.toSet()
            assertTrue("kotlinx/cbor/cardano/PlutusData.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/KeepRaw.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/CborSet.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/CborOrderedMap.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/CardanoIntervals.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/CardanoEra.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/CborItemCodecs.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/ledger/CardanoLedgerModels.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/ledger/CardanoDijkstraModels.kt" in entries)
            assertFalse(entries.any { it.startsWith("kotlinx/cbor/cardano/ouroboros/") })
        }
        JarFile(cardanoJavadocJar).use { jar ->
            assertTrue(jar.manifest != null)
            val entries = jar.entries().asSequence().map { it.name }.toSet()
            assertTrue("index.html" in entries, "Missing index.html in cardanoJavadocJar: $entries")
            assertTrue("kotlinx/cbor/cardano/KeepRaw.html" in entries, "Missing KeepRaw.html in cardanoJavadocJar: $entries")
            assertTrue("kotlinx/cbor/cardano/PlutusData.html" in entries, "Missing PlutusData.html in cardanoJavadocJar: $entries")
            assertTrue(
                "kotlinx/cbor/cardano/ledger/CardanoTransactionReader.html" in entries,
                "Missing CardanoTransactionReader.html in cardanoJavadocJar: $entries",
            )
            assertFalse(entries.any { it.startsWith("kotlinx/cbor/cardano/ouroboros/") })
        }
    }

    @Test
    fun `javac release 21 and kotlinc compile and execute consumers against kotlinx-cbor-cardano POM`(
        @TempDir tempDir: Path,
    ) {
        val (compileClasspath, runtimeClasspath) =
            compileConsumerClasspath(
                pomProp = "kotlinx.cbor.cardano.pomFile",
                resolvedProp = "kotlinx.cbor.cardano.resolvedArtifacts",
                mainJarProp = "kotlinx.cbor.cardano.mainJar",
            )

        val javaSource = tempDir.resolve("CardanoJavaConsumer.java")
        Files.writeString(
            javaSource,
            """
            import java.math.BigInteger;
            import java.util.Arrays;
            import java.util.LinkedHashMap;
            import java.util.List;
            import java.util.Map;
            import kotlinx.cbor.Cbor;
            import kotlinx.cbor.CborException;
            import kotlinx.cbor.buffer.LongByteBuffer;
            import kotlinx.cbor.cardano.*;
            import kotlinx.cbor.cardano.ledger.*;
            import kotlinx.cbor.model.*;

            public class CardanoJavaConsumer {
                public static void main(String[] args) throws CborException {
                    PlutusData datum = PlutusData.constrOf(
                        0L,
                        PlutusData.I(BigInteger.ONE.shiftLeft(70)),
                        PlutusData.bytesOf(new byte[] {1, 2, 3})
                    );
                    byte[] encodedDatum = datum.encodeToByteArray();
                    PlutusData decodedDatum = CardanoCbor.CONWAY.decodePlutusData(encodedDatum);
                    if (!datum.equals(decodedDatum)) {
                        throw new AssertionError("PlutusData round-trip failed");
                    }

                    KeepRaw<PlutusData> rawDatum = KeepRaw.decodeTag24(
                        Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24(encodedDatum)),
                        CardanoEra.CONWAY,
                        item -> PlutusData.fromDataItem(item, CardanoEra.CONWAY)
                    );
                    if (!Arrays.equals(encodedDatum, rawDatum.rawBytes())) {
                        throw new AssertionError("KeepRaw slice mismatch");
                    }

                    KeepRaw<String> slice1 = KeepRaw.unsafeFromRawBytes("a", new byte[] {1, 2});
                    KeepRaw<String> slice2 = KeepRaw.unsafeFromRawBytes("b", new byte[] {5, 6, 7});
                    LongByteBuffer concatBuf = LongByteBuffer.allocate(5L);
                    slice1.encode(concatBuf);
                    slice2.encode(concatBuf);
                    concatBuf.flip();
                    if (!Arrays.equals(new byte[] {1, 2, 5, 6, 7}, concatBuf.toByteArray())) {
                        throw new AssertionError("KeepRaw.encode sequential write failed");
                    }

                    CborSet<Long> set = CborSet.of(List.of(10L, 20L));
                    byte[] setBytes = Cbor.DEFAULT.encodeToByteArray(set.toDataItem(CborInteger::new));
                    CborSet<Long> decodedSet = CardanoCbor.CONWAY.decodeNonEmptySet(
                        setBytes,
                        item -> ((CborInteger) item).getValue().longValueExact()
                    );
                    if (!decodedSet.toList().equals(List.of(10L, 20L))) {
                        throw new AssertionError("CborSet round-trip failed");
                    }

                    UnitInterval interval = UnitInterval.of(1L, 2L);
                    byte[] intervalBytes = interval.encodeToByteArray();
                    UnitInterval decodedInterval = CardanoCbor.CONWAY.decodeUnitInterval(intervalBytes);
                    if (!interval.equals(decodedInterval)) {
                        throw new AssertionError("UnitInterval round-trip failed");
                    }
                    CborRational fromInterval = interval.toRational();
                    if (!fromInterval.equals(CardanoCbor.CONWAY.decodeRational(intervalBytes))) {
                        throw new AssertionError("CardanoCbor.decodeRational mismatch");
                    }

                    PositiveInterval posInterval = PositiveInterval.of(3L, 2L);
                    if (!posInterval.equals(CardanoCbor.DIJKSTRA.decodePositiveInterval(posInterval.encodeToByteArray()))) {
                        throw new AssertionError("PositiveInterval round-trip failed");
                    }
                    if (CardanoEra.fromEraId(7) != CardanoEra.DIJKSTRA) {
                        throw new AssertionError("Expected DIJKSTRA era ID 7");
                    }
                    if (CardanoEra.fromHfcBlockTag(0) != CardanoEra.BYRON
                            || CardanoEra.fromHfcBlockTag(7) != CardanoEra.CONWAY
                            || CardanoEra.fromHfcBlockTag(8) != CardanoEra.DIJKSTRA) {
                        throw new AssertionError("CardanoEra.fromHfcBlockTag mapping mismatch");
                    }

                    BigInteger maxU64 = new BigInteger("18446744073709551615");
                    CborMap multiAsset = new CborMap(new LinkedHashMap<>(Map.of(
                        new CborByteString(LongByteBuffer.wrap(new byte[28])),
                        new CborMap(new LinkedHashMap<>(Map.of(
                            new CborByteString(LongByteBuffer.wrap(new byte[] {0x41})),
                            new CborInteger(1L)
                        )))
                    )));
                    Map<CborDataItem, CborDataItem> txBodyEntries = new LinkedHashMap<>();
                    txBodyEntries.put(
                        new CborInteger(0L),
                        new CborArray(List.of(new CardanoTxInput(new byte[32], 0L).toDataItem()), null, false)
                    );
                    txBodyEntries.put(
                        new CborInteger(1L),
                        new CborArray(List.of(
                            new CborArray(List.of(
                                new CborByteString(LongByteBuffer.wrap(new byte[29])),
                                new CborArray(List.of(new CborInteger(maxU64), multiAsset), null, false)
                            ), null, false)
                        ), null, false)
                    );
                    txBodyEntries.put(new CborInteger(2L), new CborInteger(maxU64));
                    txBodyEntries.put(new CborInteger(9L), multiAsset);
                    CborArray conwayTxTuple = new CborArray(List.of(
                        new CborMap(txBodyEntries),
                        new CborMap(),
                        new CborSimpleValue(true),
                        new CborSimpleValue(CborSimpleValueType.NULL)
                    ), null, false);
                    KeepRaw<CardanoTransaction> decodedTx = CardanoTransactionReader.decode(
                        Cbor.DEFAULT.encodeToByteArray(conwayTxTuple),
                        CardanoEra.CONWAY
                    );
                    CardanoTxBody body = decodedTx.getValue().getBody().getValue();
                    if (!"18446744073709551615".equals(Long.toUnsignedString(body.getFeeU64()))) {
                        throw new AssertionError("Expected unsigned max uint64 fee");
                    }
                    if (!multiAsset.equals(body.getOutputs().get(0).getMultiAsset())) {
                        throw new AssertionError("Expected multiAsset map to be retained");
                    }
                    if (!multiAsset.equals(body.getRawFields().get(9L))) {
                        throw new AssertionError("Expected rawFields key 9 to be retained");
                    }

                    // Exercise checked-exception method references and lambdas with CborItemDecoder / CborItemEncoder
                    CborItemDecoder<CardanoTxInput> txInDecoder = CardanoTxInput::fromDataItem;
                    CborItemEncoder<CardanoTxInput> txInEncoder = CardanoTxInput::toDataItem;
                    CardanoTxInput sampleInput = new CardanoTxInput(new byte[32], 7L);
                    CborSet<CardanoTxInput> inputSet = CborSet.of(List.of(sampleInput));
                    CborSet<CardanoTxInput> decodedInputs = CardanoCbor.CONWAY.decodeSet(
                        inputSet.encodeToByteArray(txInEncoder),
                        txInDecoder
                    );
                    if (!decodedInputs.toList().equals(List.of(sampleInput))) {
                        throw new AssertionError("CborSet checked method-reference round-trip failed");
                    }

                    CborOrderedMap<Long, PlutusData> orderedMap = CborOrderedMap.ofMap(Map.of(1L, datum), true);
                    byte[] orderedBytes = orderedMap.encodeToByteArray(CborInteger::new, PlutusData::toDataItem);
                    CborOrderedMap<Long, PlutusData> decodedOrdered = CardanoCbor.DIJKSTRA.decodeNonEmptyOrderedMap(
                        orderedBytes,
                        item -> ((CborInteger) item).longValueExact(),
                        item -> PlutusData.fromDataItem(item, CardanoEra.DIJKSTRA)
                    );
                    if (!datum.equals(decodedOrdered.get(1L))) {
                        throw new AssertionError("CborOrderedMap checked lambda round-trip failed");
                    }

                    try {
                        CardanoCbor.CONWAY.decodePlutusData(new byte[] { (byte) 0xf6 });
                        throw new AssertionError("Expected CborException from CardanoCbor.CONWAY.decodePlutusData");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) {
                            throw new AssertionError("Expected diagnostic message on CborException");
                        }
                    }

                    PlutusData dupMap = new PlutusData.Map(List.of(
                        new kotlin.Pair<>(PlutusData.I(1L), PlutusData.I(10L)),
                        new kotlin.Pair<>(PlutusData.I(1L), PlutusData.I(20L))
                    ));
                    PlutusData decodedDupMap = PlutusData.decode(
                        dupMap.encodeToByteArray(),
                        CardanoEra.CONWAY.getDecoderConfig(),
                        CardanoEra.CONWAY,
                        1024L
                    );
                    if (!dupMap.equals(decodedDupMap)) {
                        throw new AssertionError("Expected duplicate PlutusData.Map round-trip in Java");
                    }
                    CardanoCbor customCardano = new CardanoCbor(CardanoEra.CONWAY, CardanoEra.CONWAY.getDecoderConfig(), CardanoEra.CONWAY.getEncoderConfig(), 4096L);
                    if (!dupMap.equals(customCardano.decodePlutusData(dupMap.encodeToByteArray()))) {
                        throw new AssertionError("Expected custom CardanoCbor PlutusData round-trip in Java");
                    }

                    // Exercise Comparable<PlutusData> (Constr < Map < List < Int < Bytes) and detailed JSON codecs in Java 21
                    PlutusData maxAltConstr = PlutusData.constrUnsigned(
                        "18446744073709551615",
                        List.of(
                            PlutusData.mapOf(new kotlin.Pair<>(PlutusData.I(1L), PlutusData.bytesOf(new byte[] {(byte) 0xab, (byte) 0xcd}))),
                            PlutusData.listOf(PlutusData.I(BigInteger.ONE.shiftLeft(80).negate()))
                        )
                    );
                    String detailedJson = maxAltConstr.toJson();
                    String prettyJson = maxAltConstr.toJson(true);
                    if (!maxAltConstr.equals(PlutusData.fromJson(detailedJson)) || !maxAltConstr.equals(PlutusData.fromJson(prettyJson, 64))) {
                        throw new AssertionError("Expected detailed JSON round-trip in Java 21");
                    }
                    java.util.ArrayList<PlutusData> unsorted = new java.util.ArrayList<>(List.of(
                        PlutusData.bytesOf(new byte[] {(byte) 0x80}),
                        PlutusData.I(42L),
                        PlutusData.listOf(PlutusData.I(1L)),
                        PlutusData.mapOf(new kotlin.Pair<>(PlutusData.I(0L), PlutusData.I(1L))),
                        PlutusData.constrOf(0L),
                        maxAltConstr
                    ));
                    java.util.Collections.sort(unsorted);
                    List<PlutusData> expectedOrder = List.of(
                        PlutusData.constrOf(0L),
                        maxAltConstr,
                        PlutusData.mapOf(new kotlin.Pair<>(PlutusData.I(0L), PlutusData.I(1L))),
                        PlutusData.listOf(PlutusData.I(1L)),
                        PlutusData.I(42L),
                        PlutusData.bytesOf(new byte[] {(byte) 0x80})
                    );
                    if (!unsorted.equals(expectedOrder)) {
                        throw new AssertionError("Unexpected Comparable<PlutusData> order in Java 21: " + unsorted);
                    }

                    // Exercise CardanoCbor LongByteBuffer decode/decodeFirst/decodeSequence/encode helpers and Comparable intervals
                    LongByteBuffer cardanoStream = LongByteBuffer.allocate(256L);
                    cardanoStream.put((byte) 0x77);
                    CardanoCbor.DIJKSTRA.encodePlutusData(datum, cardanoStream);
                    CardanoCbor.DIJKSTRA.encodeTag24(rawDatum, cardanoStream);
                    CardanoCbor.DIJKSTRA.encodeSet(set, cardanoStream, CborInteger::new);
                    CardanoCbor.DIJKSTRA.encodeOrderedMap(orderedMap, cardanoStream, CborInteger::new, PlutusData::toDataItem);
                    CardanoCbor.DIJKSTRA.encodeUnitInterval(interval, cardanoStream);
                    cardanoStream.flip();
                    cardanoStream.position(1L);
                    if (!datum.equals(CardanoCbor.DIJKSTRA.decodeFirstPlutusData(cardanoStream))) {
                        throw new AssertionError("Expected decodeFirstPlutusData in Java");
                    }
                    KeepRaw<PlutusData> streamTag24 = KeepRaw.decodeFirstTag24(
                        cardanoStream,
                        CardanoEra.DIJKSTRA,
                        item -> PlutusData.fromDataItem(item, CardanoEra.DIJKSTRA)
                    );
                    if (!datum.equals(streamTag24.getValue())) {
                        throw new AssertionError("Expected KeepRaw.decodeFirstTag24 in Java");
                    }
                    if (!set.equals(CardanoCbor.DIJKSTRA.decodeFirstNonEmptySet(cardanoStream, item -> ((CborInteger) item).longValueExact()))) {
                        throw new AssertionError("Expected decodeFirstNonEmptySet in Java");
                    }
                    if (!orderedMap.equals(CardanoCbor.DIJKSTRA.decodeFirstNonEmptyOrderedMap(
                        cardanoStream,
                        item -> ((CborInteger) item).longValueExact(),
                        item -> PlutusData.fromDataItem(item, CardanoEra.DIJKSTRA)
                    ))) {
                        throw new AssertionError("Expected decodeFirstNonEmptyOrderedMap in Java");
                    }
                    if (!interval.equals(CardanoCbor.DIJKSTRA.decodeFirstUnitInterval(cardanoStream)) || cardanoStream.hasRemaining()) {
                        throw new AssertionError("Expected decodeFirstUnitInterval and exact EOF in Java");
                    }
                    cardanoStream.position(1L);
                    if (CardanoCbor.DIJKSTRA.decodeSequence(cardanoStream).size() != 5) {
                        throw new AssertionError("Expected decodeSequence(LongByteBuffer) size 5 in Java");
                    }
                    BigInteger twoPow64 = BigInteger.ONE.shiftLeft(64);
                    UnitInterval nearOne = UnitInterval.of(twoPow64.subtract(BigInteger.TWO), twoPow64.subtract(BigInteger.ONE));
                    if (!(nearOne.toDouble() < 1.0) || interval.compareTo(nearOne) >= 0 || nearOne.toBigDecimal() == null) {
                        throw new AssertionError("Expected UnitInterval Comparable, toBigDecimal, and < 1.0 toDouble in Java");
                    }
                }
            }
            """.trimIndent(),
        )

        val javaClasses = tempDir.resolve("cardano-java-classes").also { Files.createDirectories(it) }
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
                    javaClasses.toString(),
                    javaSource.toString(),
                ),
            )
        assertEquals(0, javacExit, "Cardano javac --release 21 failed:\n$javacOutput")

        val (javaExit, javaOutput) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    "$javaClasses${File.pathSeparator}$runtimeClasspath",
                    "CardanoJavaConsumer",
                ),
            )
        assertEquals(0, javaExit, "CardanoJavaConsumer execution failed:\n$javaOutput")

        val kotlinCompilerClasspath = requiredProperty("kotlinx.cbor.kotlinCompilerClasspath")
        val ktSource = tempDir.resolve("CardanoKotlinConsumer.kt")
        Files.writeString(
            ktSource,
            """
            import kotlinx.cbor.cardano.*
            import kotlinx.cbor.cardano.ledger.*

            fun main() {
                val p = PlutusData.constrOf(8L, PlutusData.I(99L))
                val roundTrip = PlutusData.decode(p.encodeToByteArray(), CardanoEra.DIJKSTRA)
                check(p == roundTrip)
                val omap = CborOrderedMap.ofNonEmpty(listOf("b" to 1L, "a" to 2L))
                val omapBytes = omap.encodeToByteArray({ kotlinx.cbor.model.CborTextString(it) }, { kotlinx.cbor.model.CborInteger(it) })
                val decodedOmap = CardanoCbor.DIJKSTRA.decodeNonEmptyOrderedMap(
                    omapBytes,
                    { (it as kotlinx.cbor.model.CborTextString).value },
                    { (it as kotlinx.cbor.model.CborInteger).value.longValueExact() },
                )
                check(decodedOmap.toEntryList() == listOf("b" to 1L, "a" to 2L))
                check(CardanoEra.fromHfcBlockTag(8) == CardanoEra.DIJKSTRA)
                val maxInput = CardanoTxInput(ByteArray(32), ULong.MAX_VALUE)
                check(CardanoTxInput.fromDataItem(maxInput.toDataItem()).indexU64 == ULong.MAX_VALUE)
                val rich = PlutusData.constrUnsigned(
                    "18446744073709551615",
                    listOf(
                        PlutusData.mapOf(PlutusData.I(1L) to PlutusData.bytesFromHex("deadbeef")),
                        PlutusData.listOf(PlutusData.I(java.math.BigInteger.ONE.shiftLeft(80))),
                    ),
                )
                check(PlutusData.fromJson(rich.toJson()) == rich)
                check(PlutusData.fromJson(rich.toJson(pretty = true)) == rich)
                val variants = listOf(
                    PlutusData.bytesFromHex("01"),
                    PlutusData.I(1L),
                    PlutusData.listOf(),
                    PlutusData.mapOf(),
                    PlutusData.constrOf(0L),
                )
                check(variants.sorted() == variants.reversed())
            }
            """.trimIndent(),
        )
        val ktClasses = tempDir.resolve("cardano-kt-classes").also { Files.createDirectories(it) }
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
        assertEquals(0, kotlincExit, "Cardano kotlinc failed:\n$kotlincOut")

        val (ktRunExit, ktRunOut) =
            runProcess(
                listOf(
                    javaExecutable("java"),
                    "-cp",
                    "$ktClasses${File.pathSeparator}$runtimeClasspath",
                    "CardanoKotlinConsumerKt",
                ),
            )
        assertEquals(0, ktRunExit, "CardanoKotlinConsumerKt failed:\n$ktRunOut")
    }

    private data class BytecodeMemberInfo(
        val owner: String,
        val kind: String,
        val accessFlags: Int,
        val name: String,
        val descriptor: String,
        val signature: String?,
        val synthetic: Boolean,
        val exceptions: List<String>,
        val codeLength: Int = 0,
    )

    private data class BytecodeClassInfo(
        val name: String,
        val accessFlags: Int,
        val signature: String?,
        val synthetic: Boolean,
        val fields: List<BytecodeMemberInfo>,
        val methods: List<BytecodeMemberInfo>,
    )

    private fun parseClassBytes(bytes: ByteArray): BytecodeClassInfo {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            assertEquals(0xCAFEBABE.toInt(), magic, "Invalid classfile magic")
            input.readUnsignedShort() // minor
            input.readUnsignedShort() // major
            val cpCount = input.readUnsignedShort()
            val utf8Pool = arrayOfNulls<String>(cpCount)
            val classNameIndexPool = IntArray(cpCount)
            var cpIdx = 1
            while (cpIdx < cpCount) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> utf8Pool[cpIdx] = input.readUTF()
                    3, 4, 9, 10, 11, 12, 17, 18 -> input.skipBytes(4)
                    5, 6 -> {
                        input.skipBytes(8)
                        cpIdx++
                    }
                    7 -> classNameIndexPool[cpIdx] = input.readUnsignedShort()
                    8, 16, 19, 20 -> input.skipBytes(2)
                    15 -> input.skipBytes(3)
                    else -> error("Unsupported constant pool tag $tag at index $cpIdx")
                }
                cpIdx++
            }

            fun cpUtf8(index: Int): String = utf8Pool[index] ?: ""

            fun cpClassName(index: Int): String = if (index == 0) "" else cpUtf8(classNameIndexPool[index])

            val accessFlags = input.readUnsignedShort()
            val thisClass = cpClassName(input.readUnsignedShort())
            input.readUnsignedShort() // superClass
            val interfacesCount = input.readUnsignedShort()
            input.skipBytes(interfacesCount * 2)

            fun readMembers(kind: String): List<BytecodeMemberInfo> {
                val count = input.readUnsignedShort()
                val members = ArrayList<BytecodeMemberInfo>(count)
                repeat(count) {
                    val mFlags = input.readUnsignedShort()
                    val name = cpUtf8(input.readUnsignedShort())
                    val descriptor = cpUtf8(input.readUnsignedShort())
                    val attrCount = input.readUnsignedShort()
                    var isSynthetic = (mFlags and 0x1000) != 0
                    var signature: String? = null
                    var codeLength = 0
                    val thrown = ArrayList<String>()
                    repeat(attrCount) {
                        val attrName = cpUtf8(input.readUnsignedShort())
                        val attrLen = input.readInt()
                        when (attrName) {
                            "Synthetic" -> {
                                isSynthetic = true
                                input.skipBytes(attrLen)
                            }
                            "Signature" -> signature = cpUtf8(input.readUnsignedShort())
                            "Exceptions" -> {
                                val exCount = input.readUnsignedShort()
                                repeat(exCount) {
                                    thrown.add(cpClassName(input.readUnsignedShort()))
                                }
                            }
                            "Code" -> {
                                input.readUnsignedShort() // max_stack
                                input.readUnsignedShort() // max_locals
                                codeLength = input.readInt()
                                input.skipBytes(attrLen - 8)
                            }
                            else -> input.skipBytes(attrLen)
                        }
                    }
                    members.add(
                        BytecodeMemberInfo(
                            owner = thisClass,
                            kind = kind,
                            accessFlags = mFlags,
                            name = name,
                            descriptor = descriptor,
                            signature = signature,
                            synthetic = isSynthetic,
                            exceptions = thrown,
                            codeLength = codeLength,
                        ),
                    )
                }
                return members
            }

            val fields = readMembers("field")
            val methods = readMembers("method")
            val classAttrCount = input.readUnsignedShort()
            var classSynthetic = (accessFlags and 0x1000) != 0
            var classSignature: String? = null
            repeat(classAttrCount) {
                val attrName = cpUtf8(input.readUnsignedShort())
                val attrLen = input.readInt()
                when (attrName) {
                    "Synthetic" -> {
                        classSynthetic = true
                        input.skipBytes(attrLen)
                    }
                    "Signature" -> classSignature = cpUtf8(input.readUnsignedShort())
                    else -> input.skipBytes(attrLen)
                }
            }
            return BytecodeClassInfo(
                name = thisClass,
                accessFlags = accessFlags,
                signature = classSignature,
                synthetic = classSynthetic,
                fields = fields,
                methods = methods,
            )
        }
    }

    @Test
    fun `published core and cardano jars expose zero non-synthetic internal slice or hyphenated signatures and declare checked CborException`() {
        val forbiddenTokens =
            listOf(
                "java/lang/foreign/MemorySegment",
                "MemorySegment",
                "java/lang/foreign/Arena",
                "Arena",
                "TrustedSlice",
                "\$kotlinx_cbor",
            )
        val classesByName = LinkedHashMap<String, BytecodeClassInfo>()

        for (jarProp in listOf("kotlinx.cbor.mainJar", "kotlinx.cbor.cardano.mainJar")) {
            val jarFile = File(requiredProperty(jarProp))
            assertTrue(jarFile.isFile, "Missing JAR for $jarProp: $jarFile")
            val violations = ArrayList<String>()
            JarFile(jarFile).use { jar ->
                for (entry in jar.entries()) {
                    assertFalse(
                        entry.name.contains("TrustedSlice"),
                        "TrustedSlice must not exist in published JAR ${jarFile.name}: ${entry.name}",
                    )
                    if (!entry.name.endsWith(".class") || entry.name == "module-info.class") continue
                    val cls = jar.getInputStream(entry).use { parseClassBytes(it.readBytes()) }
                    classesByName[cls.name] = cls
                    val isPublicClass = (cls.accessFlags and 0x0001) != 0 && !cls.synthetic
                    if (!isPublicClass) continue

                    val classSig = cls.signature.orEmpty()
                    for (token in forbiddenTokens) {
                        if (cls.name.contains(token) || classSig.contains(token)) {
                            violations.add("${cls.name} (class signature): contains $token in '$classSig'")
                        }
                    }

                    for (member in cls.fields + cls.methods) {
                        val isPublicOrProtected = (member.accessFlags and (0x0001 or 0x0004)) != 0
                        if (!isPublicOrProtected || member.synthetic) continue
                        val combined = "${member.name} ${member.descriptor} ${member.signature.orEmpty()}"
                        for (token in forbiddenTokens) {
                            if (combined.contains(token)) {
                                violations.add("${cls.name}.${member.name} (${member.kind}): contains '$token' in '$combined'")
                            }
                        }
                        if ('-' in member.name) {
                            violations.add("${cls.name}.${member.name}${member.descriptor} (${member.kind}): hyphen-mangled name")
                        }
                    }
                }
            }
            assertTrue(
                violations.isEmpty(),
                "ABI bytecode violations in ${jarFile.name}:\n${violations.joinToString("\n")}",
            )
        }

        fun requireMethod(
            owner: String,
            name: String,
            descriptor: String,
        ): BytecodeMemberInfo {
            val cls = requireNotNull(classesByName[owner]) { "Missing class $owner in published JARs" }
            return requireNotNull(
                cls.methods.firstOrNull { !it.synthetic && it.name == name && it.descriptor == descriptor },
            ) {
                "Missing non-synthetic method $owner.$name$descriptor; available=${
                    cls.methods.filter { !it.synthetic }.map { "${it.name}${it.descriptor}" }
                }"
            }
        }

        // Verify unmangled Java descriptors and checked CborException declarations in bytecode
        val checkedMethods =
            listOf(
                requireMethod("kotlinx/cbor/Cbor", "decodeFull", "([B)Lkotlinx/cbor/model/CborDataItem;"),
                requireMethod("kotlinx/cbor/Cbor", "decodeFull", "([BII)Lkotlinx/cbor/model/CborDataItem;"),
                requireMethod("kotlinx/cbor/Cbor", "parseDiagnostic", "(Ljava/lang/String;)Lkotlinx/cbor/model/CborDataItem;"),
                requireMethod(
                    "kotlinx/cbor/Cbor",
                    "parseDiagnostic",
                    "(Ljava/lang/String;Lkotlinx/cbor/CborDecoderConfig;)Lkotlinx/cbor/model/CborDataItem;",
                ),
                requireMethod("kotlinx/cbor/Cbor", "parseDiagnosticSequence", "(Ljava/lang/String;)Ljava/util/List;"),
                requireMethod("kotlinx/cbor/Cbor", "formatDiagnostic", "(Lkotlinx/cbor/model/CborDataItem;)Ljava/lang/String;"),
                requireMethod("kotlinx/cbor/CborCodec", "decodeFull", "([B)Lkotlinx/cbor/model/CborDataItem;"),
                requireMethod("kotlinx/cbor/CborCodec", "parseDiagnostic", "(Ljava/lang/String;)Lkotlinx/cbor/model/CborDataItem;"),
                requireMethod("kotlinx/cbor/CborCodec", "parseDiagnosticSequence", "(Ljava/lang/String;)Ljava/util/List;"),
                requireMethod("kotlinx/cbor/CborCodec", "formatDiagnostic", "(Lkotlinx/cbor/model/CborDataItem;)Ljava/lang/String;"),
                requireMethod(
                    "kotlinx/cbor/model/CborDiagnosticNotation",
                    "parse",
                    "(Ljava/lang/String;)Lkotlinx/cbor/model/CborDataItem;",
                ),
                requireMethod(
                    "kotlinx/cbor/model/CborDiagnosticNotation",
                    "parse",
                    "(Ljava/lang/String;ILkotlinx/cbor/DuplicateMapKeyPolicy;)Lkotlinx/cbor/model/CborDataItem;",
                ),
                requireMethod("kotlinx/cbor/model/CborDiagnosticNotation", "parseSequence", "(Ljava/lang/String;)Ljava/util/List;"),
                requireMethod("kotlinx/cbor/model/CborDiagnosticNotation", "parseToByteArray", "(Ljava/lang/String;)[B"),
                requireMethod("kotlinx/cbor/buffer/LongByteBuffer", "asString", "()Ljava/lang/String;"),
                requireMethod("kotlinx/cbor/buffer/LongByteBuffer", "asString", "(Z)Ljava/lang/String;"),
                requireMethod("kotlinx/cbor/model/CborDataItem", "encodedSize", "()J"),
                requireMethod("kotlinx/cbor/model/CborTag", "encodedSize", "()J"),
                requireMethod("kotlinx/cbor/model/CborDateTime", "decodeInstant", "([B)Ljava/time/Instant;"),
                requireMethod("kotlinx/cbor/model/CborBignum", "decode", "([B)Ljava/math/BigInteger;"),
                requireMethod("kotlinx/cbor/model/CborRational", "decode", "([B)Lkotlinx/cbor/model/CborRational;"),
                requireMethod("kotlinx/cbor/model/CborEmbedded", "decode", "([B)Lkotlinx/cbor/model/CborDataItem;"),
                requireMethod("kotlinx/cbor/model/CborUri", "decode", "([B)Ljava/net/URI;"),
                requireMethod("kotlinx/cbor/model/CborSimpleValue", "ofUnsigned", "(I)Lkotlinx/cbor/model/CborSimpleValue;"),
                requireMethod("kotlinx/cbor/cardano/CardanoCbor", "decodePlutusData", "([B)Lkotlinx/cbor/cardano/PlutusData;"),
                requireMethod("kotlinx/cbor/cardano/CborItemDecoder", "decode", "(Lkotlinx/cbor/model/CborDataItem;)Ljava/lang/Object;"),
                requireMethod("kotlinx/cbor/cardano/CborItemEncoder", "encode", "(Ljava/lang/Object;)Lkotlinx/cbor/model/CborDataItem;"),
            )
        for (method in checkedMethods) {
            assertTrue(
                "kotlinx/cbor/CborException" in method.exceptions,
                "Expected ${method.owner}.${method.name}${method.descriptor} to declare throws CborException, got ${method.exceptions}",
            )
        }

        requireMethod("kotlinx/cbor/model/CborTag", "getUlongValue", "()J")
        requireMethod("kotlinx/cbor/model/CborTag", "getTagNumber", "()J")
        requireMethod("kotlinx/cbor/model/CborSimpleValue", "getIntValue", "()I")
        requireMethod("kotlinx/cbor/model/CborSimpleValue", "getUnsignedValue", "()B")
        requireMethod("kotlinx/cbor/Cbor", "lockRawSlice", "(Lkotlinx/cbor/model/CborDataItem;)Lkotlinx/cbor/model/CborDataItem;")
        requireMethod("kotlinx/cbor/Cbor", "isRawSliceLocked", "(Lkotlinx/cbor/model/CborDataItem;)Z")

        // Verify preserved @JvmOverloads binary descriptors on CborMap and CborArray alongside new flags
        requireMethod("kotlinx/cbor/model/CborMap", "<init>", "()V")
        requireMethod("kotlinx/cbor/model/CborMap", "<init>", "(Ljava/util/Map;)V")
        requireMethod("kotlinx/cbor/model/CborMap", "<init>", "(Ljava/util/Map;Lkotlinx/cbor/model/CborTag;Z)V")
        requireMethod("kotlinx/cbor/model/CborMap", "<init>", "(Ljava/util/Map;Lkotlinx/cbor/model/CborTag;ZLkotlinx/coroutines/flow/Flow;Z)V")
        requireMethod("kotlinx/cbor/model/CborArray", "<init>", "()V")
        requireMethod("kotlinx/cbor/model/CborArray", "<init>", "(Ljava/util/List;)V")
        requireMethod("kotlinx/cbor/model/CborArray", "<init>", "(Ljava/util/List;Lkotlinx/cbor/model/CborTag;Z)V")
        requireMethod("kotlinx/cbor/model/CborArray", "<init>", "(Ljava/util/List;Lkotlinx/cbor/model/CborTag;ZLkotlinx/coroutines/flow/Flow;Z)V")

        // Guard JVM 64 KB method bytecode limit across CborGenerator (especially writeDataItemTreeSuspend / Sync)
        val generatorClass = requireNotNull(classesByName["kotlinx/cbor/CborGenerator"])
        for (method in generatorClass.methods) {
            assertTrue(
                method.codeLength < 48_000,
                "Method ${method.name}${method.descriptor} bytecode size (${method.codeLength} bytes) approaches 64 KB JVM limit",
            )
        }

        val simpleValueClass = requireNotNull(classesByName["kotlinx/cbor/model/CborSimpleValue"])
        for (constantName in listOf("FALSE", "TRUE", "NULL", "UNDEFINED", "RESERVED")) {
            val field =
                requireNotNull(simpleValueClass.fields.firstOrNull { it.name == constantName }) {
                    "Missing @JvmField $constantName on CborSimpleValue"
                }
            val expectedMask = 0x0001 or 0x0008 or 0x0010 // public static final
            assertEquals(expectedMask, field.accessFlags and expectedMask, "Expected CborSimpleValue.$constantName to be public static final")
        }

        val cborKtClass = requireNotNull(classesByName["kotlinx/cbor/CborKt"]) { "Missing kotlinx/cbor/CborKt in core JAR" }
        for (helperName in listOf(
            "singleBitsToDoublePreservingNaN",
            "selectShortestFloat",
            "shortestFloatByteWidth",
            "floatBitsPreservingNaN",
            "halfBitsToDouble",
            "doubleToHalfBits",
        )) {
            val matching = cborKtClass.methods.filter { it.name == helperName || it.name.startsWith("$helperName\$") }
            assertTrue(matching.isNotEmpty(), "Expected helper $helperName on kotlinx/cbor/CborKt")
            assertTrue(
                matching.all { it.synthetic },
                "Expected all JVM overloads of CborKt.$helperName to be @JvmSynthetic: $matching",
            )
        }

        val cborFloatClass = requireNotNull(classesByName["kotlinx/cbor/model/CborFloat"])
        val floatRawBitsMethods = cborFloatClass.methods.filter { it.name.startsWith("floatRawBits") }
        assertTrue(floatRawBitsMethods.isNotEmpty(), "Expected floatRawBits on CborFloat")
        assertTrue(floatRawBitsMethods.all { it.synthetic }, "Expected CborFloat.floatRawBits to be @JvmSynthetic: $floatRawBitsMethods")

        for (companionName in listOf("kotlinx/cbor/model/CborFloat\$Companion", "kotlinx/cbor/CborGenerator\$Companion")) {
            val companionCls = classesByName[companionName] ?: continue
            val duplicateFloatHelpers = companionCls.methods.filter { "floatBits" in it.name }
            assertTrue(
                duplicateFloatHelpers.isEmpty(),
                "Expected zero duplicate floatBits helpers or synthetic bridges on $companionName: $duplicateFloatHelpers",
            )
        }
    }

    @Test
    fun `javac release 21 rejects TrustedSlice and raw MemorySegment UTF-8 forgery and enforces checked CborException`(
        @TempDir tempDir: Path,
    ) {
        val (compileClasspath, _) = compileConsumerClasspath()
        val negativeJavaSnippets =
            listOf(
                "TrustedSliceRef.java" to
                    """
                    import kotlinx.cbor.model.TrustedSlice;
                    public class TrustedSliceRef {
                        public Object leak() { return TrustedSlice.INSTANCE; }
                    }
                    """.trimIndent(),
                "ForgeInvalidUtf8Slice.java" to
                    """
                    import java.lang.foreign.MemorySegment;
                    import kotlinx.cbor.model.CborTextString;
                    public class ForgeInvalidUtf8Slice {
                        public CborTextString forge() {
                            MemorySegment bad = MemorySegment.ofArray(new byte[] { 0x62, (byte) 0xff, (byte) 0xfe });
                            return new CborTextString(null, null, bad, false, null, null);
                        }
                    }
                    """.trimIndent(),
                "ForgeIntegerSlice.java" to
                    """
                    import java.lang.foreign.MemorySegment;
                    import kotlinx.cbor.model.CborInteger;
                    public class ForgeIntegerSlice {
                        public CborInteger forge() {
                            return new CborInteger(1L, null, MemorySegment.ofArray(new byte[] { 0x1c }));
                        }
                    }
                    """.trimIndent(),
                "UncaughtCheckedCborException.java" to
                    """
                    import kotlinx.cbor.Cbor;
                    import kotlinx.cbor.model.CborDataItem;
                    public class UncaughtCheckedCborException {
                        public CborDataItem mustFailToCompile(byte[] input) {
                            return Cbor.decodeFull(input);
                        }
                    }
                    """.trimIndent(),
                "SyntheticCborKtFloatHelperRef.java" to
                    """
                    import kotlinx.cbor.CborKt;
                    public class SyntheticCborKtFloatHelperRef {
                        public int mustFailToCompile() {
                            return CborKt.doubleToHalfBits(1.5);
                        }
                    }
                    """.trimIndent(),
                "SyntheticCborFloatRawBitsRef.java" to
                    """
                    import kotlinx.cbor.model.CborFloat;
                    public class SyntheticCborFloatRawBitsRef {
                        public int mustFailToCompile() {
                            return new CborFloat(1.5f).floatRawBits();
                        }
                    }
                    """.trimIndent(),
            )

        for ((fileName, sourceCode) in negativeJavaSnippets) {
            val srcFile = tempDir.resolve(fileName)
            Files.writeString(srcFile, sourceCode)
            val outDir = tempDir.resolve("neg-java-$fileName").also { Files.createDirectories(it) }
            val (exitCode, compilerOut) =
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
                        outDir.toString(),
                        srcFile.toString(),
                    ),
                )
            assertNotEquals(0, exitCode, "Expected javac --release 21 to reject $fileName, but it succeeded:\n$compilerOut")
        }

        // Confirm invalid UTF-8 62fffe is strictly rejected at runtime through the public decoder with exact diagnostics
        val invalidUtf8Bytes = byteArrayOf(0x62, 0xff.toByte(), 0xfe.toByte())
        val ex = assertFailsWith<CborException> { Cbor.decodeFull(invalidUtf8Bytes) }
        assertEquals(1L, ex.offset)
        assertEquals(0xff, ex.offendingByte)
    }

    @Test
    fun `runProcess captures large output without pipe deadlock and destroys timed-out child process trees`(
        @TempDir tempDir: Path,
    ) {
        val helperSource = tempDir.resolve("ProcessHelper.java")
        Files.writeString(
            helperSource,
            """
            import java.util.Arrays;

            public class ProcessHelper {
                public static void main(String[] args) throws Exception {
                    String mode = args[0];
                    if ("large-output".equals(mode)) {
                        char[] line = new char[1024];
                        Arrays.fill(line, 'x');
                        String chunk = new String(line);
                        for (int i = 0; i < 256; i++) {
                            System.out.println(chunk);
                        }
                        System.out.println("LARGE_OUTPUT_DONE");
                        return;
                    }
                    if ("child-sleeper".equals(mode)) {
                        Thread.sleep(60_000L);
                        return;
                    }
                    if ("hang-with-descendant".equals(mode)) {
                        Process child = new ProcessBuilder(
                            args[1],
                            "-cp",
                            args[2],
                            "ProcessHelper",
                            "child-sleeper"
                        ).start();
                        char[] padding = new char[1024];
                        Arrays.fill(padding, 'p');
                        String padLine = new String(padding);
                        for (int i = 0; i < 160; i++) {
                            System.out.println(padLine);
                        }
                        System.out.println("DESCENDANT_PID=" + child.pid());
                        System.out.flush();
                        Thread.sleep(60_000L);
                    }
                }
            }
            """.trimIndent(),
        )
        val classesDir = tempDir.resolve("helper-classes").also { Files.createDirectories(it) }
        val (compileExit, compileOut) =
            runProcess(
                listOf(
                    javaExecutable("javac"),
                    "--release",
                    "21",
                    "-d",
                    classesDir.toString(),
                    helperSource.toString(),
                ),
            )
        assertEquals(0, compileExit, "Failed to compile ProcessHelper.java:\n$compileOut")

        val javaBin = javaExecutable("java")
        val (largeExit, largeOut) =
            runProcess(
                listOf(javaBin, "-cp", classesDir.toString(), "ProcessHelper", "large-output"),
            )
        assertEquals(0, largeExit)
        assertTrue(largeOut.length > 256 * 1024, "Expected >256 KiB output, got ${largeOut.length} chars")
        assertTrue("LARGE_OUTPUT_DONE" in largeOut)

        val timeoutError =
            assertFailsWith<AssertionError> {
                runProcess(
                    command =
                        listOf(
                            javaBin,
                            "-cp",
                            classesDir.toString(),
                            "ProcessHelper",
                            "hang-with-descendant",
                            javaBin,
                            classesDir.toString(),
                        ),
                    timeoutMillis = 1_500L,
                )
            }
        val message = timeoutError.message.orEmpty()
        assertTrue("Child process timed out after 1500ms" in message, "Unexpected timeout message:\n$message")
        val pidMatch = Regex("DESCENDANT_PID=(\\d+)").find(message)
        assertTrue(pidMatch != null, "Expected captured output with DESCENDANT_PID in failure message:\n$message")
        val descendantPid = pidMatch.groupValues[1].toLong()
        val descendantHandle = ProcessHandle.of(descendantPid).orElse(null)
        if (descendantHandle != null) {
            runCatching { descendantHandle.onExit().get(5, TimeUnit.SECONDS) }
            assertFalse(descendantHandle.isAlive, "Expected descendant process $descendantPid to be forcibly terminated")
        }
    }

    companion object {
        private const val SUBPROCESS_TIMEOUT_SECONDS_PROPERTY = "kotlinx.cbor.subprocessTimeoutSeconds"
        private const val DEFAULT_SUBPROCESS_TIMEOUT_SECONDS = 60L
    }
}
