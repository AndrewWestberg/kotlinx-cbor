package technology.westberg.kotlinx.cbor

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

    private fun requiredProperty(name: String): String =
        requireNotNull(System.getProperty(name)) { "Missing system property: $name" }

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

    private fun subprocessTimeoutSeconds(): Long =
        System
            .getProperty(SUBPROCESS_TIMEOUT_SECONDS_PROPERTY)
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?: DEFAULT_SUBPROCESS_TIMEOUT_SECONDS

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
            ignoreErrors { Files.deleteIfExists(outputFile) }
        }
    }

    @Test
    fun `generated POM exports coroutines in compile scope and preserves coordinates and metadata`() {
        val (root, dependencies) = parsePom()
        val expectedGroup = requiredProperty("kotlinx.cbor.projectGroup")
        val expectedProjectVersion = requiredProperty("kotlinx.cbor.projectVersion")
        val expectedCoroutinesVersion = requiredProperty("kotlinx.cbor.coroutinesVersion")
        val expectedKotlinVersion = requiredProperty("kotlinx.cbor.kotlinVersion")

        assertEquals(expectedGroup, root.childText("groupId"))
        assertEquals("kotlinx-cbor", root.childText("artifactId"))
        assertEquals(expectedProjectVersion, root.childText("version"))
        assertEquals("KotlinX Cbor", root.childText("name"))
        assertEquals("Kotlin Cbor implementation", root.childText("description"))
        assertEquals("https://github.com/AndrewWestberg/kotlinx-cbor", root.childText("url"))

        val developer = root.childElement("developers").childElement("developer")
        assertEquals("AndrewWestberg", developer.childText("id"))
        assertEquals("Andrew Westberg", developer.childText("name"))
        assertEquals("andrewwestberg@gmail.com", developer.childText("email"))
        assertNull(developer.childTextOrNull("organization"))

        val expectedDependencies =
            setOf(
                PomDependency(
                    groupId = "org.jetbrains.kotlinx",
                    artifactId = "kotlinx-coroutines-core-jvm",
                    version = expectedCoroutinesVersion,
                    scope = "compile",
                ),
                PomDependency(
                    groupId = "org.jetbrains.kotlin",
                    artifactId = "kotlin-stdlib",
                    version = expectedKotlinVersion,
                    scope = "compile",
                ),
            )
        val actualDependencySet = dependencies.toSet()
        val unexpectedDependencies = actualDependencySet - expectedDependencies
        val missingDependencies = expectedDependencies - actualDependencySet
        assertEquals(
            expectedDependencies,
            actualDependencySet,
            "POM dependency set mismatch (unexpected=${unexpectedDependencies.map { "${it.coordinates} (${it.scope})" }}, " +
                "missing=${missingDependencies.map { "${it.coordinates} (${it.scope})" }}, actual=$dependencies)",
        )
        assertEquals(expectedDependencies.size, dependencies.size, "Duplicate POM dependencies found: $dependencies")
    }

    @Test
    fun `main jar is a valid archive with zero domain-extension entries`() {
        val mainJarFile = File(requiredProperty("kotlinx.cbor.mainJar"))
        assertTrue(mainJarFile.isFile, "Expected mainJar at ${mainJarFile.absolutePath}")

        val allowedCorePackageDirs =
            setOf(
                "technology/westberg/kotlinx/cbor",
                "technology/westberg/kotlinx/cbor/buffer",
                "technology/westberg/kotlinx/cbor/canonical",
                "technology/westberg/kotlinx/cbor/ktx",
                "technology/westberg/kotlinx/cbor/model",
            )
        JarFile(mainJarFile).use { jar ->
            val fileEntries =
                jar
                    .entries()
                    .asSequence()
                    .filterNot { it.isDirectory }
                    .map { it.name }
                    .toSet()
            assertTrue("technology/westberg/kotlinx/cbor/Cbor.class" in fileEntries, "Missing Cbor.class in mainJar: $fileEntries")
            val unexpected =
                fileEntries.filterNot {
                    it.startsWith("META-INF/") || it.substringBeforeLast('/', "") in allowedCorePackageDirs
                }
            assertTrue(unexpected.isEmpty(), "Unexpected non-core entries in mainJar: $unexpected")
            assertFalse(
                fileEntries.any { it.startsWith("technology/westberg/kotlinx/cbor/model/TrustedSlice") },
                "TrustedSlice must not appear in mainJar: $fileEntries",
            )
            assertFalse(
                fileEntries.any { it.contains("/samples/") },
                "Sample classes must not appear in mainJar: $fileEntries",
            )
        }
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
            import technology.westberg.kotlinx.cbor.CanonicalMode;
            import technology.westberg.kotlinx.cbor.CanonicalSortOrder;
            import technology.westberg.kotlinx.cbor.Cbor;
            import technology.westberg.kotlinx.cbor.CborBytePipe;
            import technology.westberg.kotlinx.cbor.CborChannel;
            import technology.westberg.kotlinx.cbor.CborCodec;
            import technology.westberg.kotlinx.cbor.CborDecodeResult;
            import technology.westberg.kotlinx.cbor.CborDecoderConfig;
            import technology.westberg.kotlinx.cbor.CborEncoderConfig;
            import technology.westberg.kotlinx.cbor.CborException;
            import technology.westberg.kotlinx.cbor.CborGenerator;
            import technology.westberg.kotlinx.cbor.CborParser;
            import technology.westberg.kotlinx.cbor.CborReadContext;
            import technology.westberg.kotlinx.cbor.CborTokenType;
            import technology.westberg.kotlinx.cbor.CborWriteContext;
            import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy;
            import technology.westberg.kotlinx.cbor.MapKeyTracking;
            import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer;
            import technology.westberg.kotlinx.cbor.buffer.LongCircularByteBuffer;
            import technology.westberg.kotlinx.cbor.canonical.CanonicalMap;
            import technology.westberg.kotlinx.cbor.model.*;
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

                    // Verify Int keys, boxed Number keys, unsigned 64-bit long keys, asLooseKeyMap(), *ValueOrNull(), and *OrNull getters in Java 21
                    CborInteger maxUnsignedJava = CborInteger.ofUnsigned(-1L);
                    if (!Arrays.equals(
                        new byte[] {0x1b, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff},
                        Cbor.encodeToByteArray(maxUnsignedJava)
                    )) {
                        throw new AssertionError("CborInteger.ofUnsigned(-1L) failed in Java");
                    }
                    if (maxUnsignedJava.longValueOrNull() != null || iLong.intValueOrNull() == null || iLong.intValueOrNull() != 42) {
                        throw new AssertionError("CborDiscreteNumber.*ValueOrNull() failed in Java");
                    }
                    CborMap keyHarmonyMap = new CborMap();
                    keyHarmonyMap.put(1, "cose-alg");
                    keyHarmonyMap.putUnsignedKey(-1L, "max-u64");
                    keyHarmonyMap.put("nullField", CborSimpleValue.NULL);
                    Integer boxedOne = Integer.valueOf(1);
                    Long boxedOneLong = Long.valueOf(1L);
                    Short boxedOneShort = Short.valueOf((short) 1);
                    Byte boxedOneByte = Byte.valueOf((byte) 1);
                    if (!"cose-alg".equals(keyHarmonyMap.getString(1)) ||
                        !new CborTextString("cose-alg").equals(keyHarmonyMap.get(boxedOne)) ||
                        !new CborTextString("cose-alg").equals(keyHarmonyMap.get(boxedOneLong)) ||
                        !new CborTextString("cose-alg").equals(keyHarmonyMap.get(boxedOneShort)) ||
                        !new CborTextString("cose-alg").equals(keyHarmonyMap.get(boxedOneByte)) ||
                        !new CborTextString("cose-alg").equals(keyHarmonyMap.get(BigInteger.ONE)) ||
                        !keyHarmonyMap.containsKey(boxedOne) ||
                        !keyHarmonyMap.containsKey(boxedOneLong) ||
                        !keyHarmonyMap.containsUnsignedKey(-1L) ||
                        !new CborTextString("max-u64").equals(keyHarmonyMap.getByUnsignedKey(-1L))) {
                        throw new AssertionError("Boxed Number or unsigned key lookups failed in Java");
                    }
                    java.util.Map<Object, CborDataItem> looseJavaMap = keyHarmonyMap.asLooseKeyMap();
                    Object untypedIntKey = boxedOne;
                    Object untypedBigMax = new BigInteger("18446744073709551615");
                    if (!new CborTextString("cose-alg").equals(looseJavaMap.get(untypedIntKey)) ||
                        !new CborTextString("max-u64").equals(looseJavaMap.get(untypedBigMax)) ||
                        !looseJavaMap.containsKey("nullField")) {
                        throw new AssertionError("asLooseKeyMap() untyped lookups failed in Java");
                    }
                    if (keyHarmonyMap.getIntOrNull("missingField") != null ||
                        keyHarmonyMap.getIntOrNull("nullField") != null) {
                        throw new AssertionError("Expected null from getIntOrNull on missing and NULL entries in Java");
                    }
                    try {
                        keyHarmonyMap.getIntOrNull(1);
                        throw new AssertionError("Expected checked CborException from getIntOrNull on wrong type in Java");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing CborException message");
                    }
                    if (!new CborTextString("cose-alg").equals(keyHarmonyMap.remove(boxedOne)) ||
                        !new CborTextString("max-u64").equals(keyHarmonyMap.removeUnsignedKey(-1L))) {
                        throw new AssertionError("remove(Number) or removeUnsignedKey(long) failed in Java");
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
                    byte[] lazyInput = new byte[] {(byte) 0x9f, 0x18, 0x05, (byte) 0xa2, 0x02, 0x0a, 0x01, 0x14, (byte) 0xff};
                    byte[] paddedLazy = new byte[] {(byte) 0xee, (byte) 0x9f, 0x18, 0x05, (byte) 0xa2, 0x02, 0x0a, 0x01, 0x14, (byte) 0xff, 0x00};
                    CborDataItem lazyFromArray = Cbor.decodeLazyFull(lazyInput);
                    CborDataItem lazyFromSlice = Cbor.decodeLazyFull(paddedLazy, 1, lazyInput.length, CborDecoderConfig.DEFAULT);
                    CborDataItem lazyFromLongBuf = Cbor.DEFAULT.decodeLazyFull(LongByteBuffer.wrap(lazyInput));
                    CborDataItem lazyFromNioBuf = Cbor.decodeLazyFull(ByteBuffer.wrap(lazyInput));
                    if (!Cbor.isRawSliceLocked(lazyFromArray) ||
                        !Cbor.isRawSliceLocked(lazyFromSlice) ||
                        !Cbor.isRawSliceLocked(lazyFromLongBuf) ||
                        !Cbor.isRawSliceLocked(lazyFromNioBuf) ||
                        !Arrays.equals(lazyInput, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lazyFromArray))) {
                        throw new AssertionError("Cbor.decodeLazyFull failed in Java");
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
                    CborEncoderConfig javaCoreCopied = CborEncoderConfig.DEFAULT.copy(CanonicalMode.CORE_DETERMINISTIC);
                    if (!javaCoreCopied.equals(CborEncoderConfig.CORE_DETERMINISTIC) ||
                        !javaCoreCopied.getNarrowFloats() ||
                        !javaCoreCopied.getDefiniteLengthsOnly() ||
                        !javaCoreCopied.getNormalizeBignums() ||
                        javaCoreCopied.getRetainParsedSlices()) {
                        throw new AssertionError("Java 1-arg CborEncoderConfig.DEFAULT.copy(CORE_DETERMINISTIC) failed derived defaults");
                    }
                    CborEncoderConfig javaNarrowCopied = CborEncoderConfig.DEFAULT.copy(CanonicalMode.NONE, true);
                    if (javaNarrowCopied.getRetainParsedSlices()) {
                        throw new AssertionError("Java 2-arg CborEncoderConfig.DEFAULT.copy(NONE, true) must disable retainParsedSlices");
                    }
                    CborDecoderConfig javaPrefDecoder = CborDecoderConfig.DEFAULT.copy(DuplicateMapKeyPolicy.REJECT, false, true);
                    if (!javaPrefDecoder.getRequireCanonicalNaN()) {
                        throw new AssertionError("Java 3-arg CborDecoderConfig.DEFAULT.copy(..., requirePreferredSerialization=true) must enable requireCanonicalNaN");
                    }
                    CborDecoderConfig javaOrderDecoder =
                        CborDecoderConfig.DEFAULT.copy(DuplicateMapKeyPolicy.REJECT, true, false, CanonicalSortOrder.LENGTH_FIRST);
                    if (!javaOrderDecoder.getRequireCanonicalNaN()) {
                        throw new AssertionError("Java 4-arg CborDecoderConfig.DEFAULT.copy(..., mapOrderValidation=LENGTH_FIRST) must enable requireCanonicalNaN");
                    }
                    CborDataItem lockedOverlongTwo = Cbor.lockRawSlice(Cbor.decodeFull(new byte[] {0x19, 0x00, 0x02}));
                    lenCanonical.put(lockedOverlongTwo, iLong);
                    if (!lenCanonical.containsKey(lockedOverlongTwo) || !Cbor.isRawSliceLocked(lenCanonical.lastKey())) {
                        throw new AssertionError("Java CanonicalMap failed to preserve raw-slice-locked key");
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
                    if (!"[_0 0_0, true]".equals(Cbor.formatDiagnostic(cborDiagItem)) ||
                        !"[_0 0_0, true]".equals(Cbor.DEFAULT.formatDiagnostic(cborDiagItem)) ||
                        !"[0, true]".equals(Cbor.DEFAULT.formatDiagnostic(cborDiagItem, true, false)) ||
                        !Cbor.CORE_DETERMINISTIC.parseDiagnostic("[0, true]").equals(cborDiagItem)) {
                        throw new AssertionError("Expected Cbor / CborCodec parseDiagnostic & formatDiagnostic round-trip in Java");
                    }
                    List<CborDataItem> seqStrings = List.of(new CborTextString("Hello "), new CborTextString("world"));
                    String seqDiag = CborDiagnosticNotation.formatSequence(seqStrings);
                    if (!"\"Hello \", \"world\"".equals(seqDiag) ||
                        !seqDiag.equals(Cbor.formatDiagnosticSequence(seqStrings)) ||
                        !seqDiag.equals(Cbor.DEFAULT.formatDiagnosticSequence(seqStrings)) ||
                        !CborDiagnosticNotation.parseSequence(seqDiag).equals(seqStrings)) {
                        throw new AssertionError("Expected RFC 8742 diagnostic sequence round-trip in Java");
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

                    // Narrow CborFloat parity, unpaired UTF-16 surrogates, and invalid chunk CborException checks in Java 21
                    CborFloat overflowHalf = new CborFloat(70000.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT);
                    String overflowHalfDiag = CborDiagnosticNotation.format(overflowHalf);
                    CborDataItem parsedOverflowHalf = CborDiagnosticNotation.parse(overflowHalfDiag);
                    CborDataItem decodedOverflowHalf = Cbor.decodeFull(Cbor.encodeToByteArray(overflowHalf));
                    if (!Double.isInfinite(overflowHalf.getValue()) ||
                        !"Infinity_1".equals(overflowHalfDiag) ||
                        !overflowHalf.equals(parsedOverflowHalf) ||
                        overflowHalf.hashCode() != parsedOverflowHalf.hashCode() ||
                        !overflowHalf.equals(decodedOverflowHalf) ||
                        overflowHalf.hashCode() != decodedOverflowHalf.hashCode()) {
                        throw new AssertionError("Narrow CborFloat overflow parity failed in Java 21");
                    }

                    CborFloat roundedHalfJava = new CborFloat(1.00048828125, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT);
                    CborDataItem decodedRoundedHalfJava = Cbor.decodeFull(Cbor.encodeToByteArray(roundedHalfJava));
                    if (roundedHalfJava.getValue() != 1.0 ||
                        !roundedHalfJava.equals(decodedRoundedHalfJava) ||
                        roundedHalfJava.hashCode() != decodedRoundedHalfJava.hashCode()) {
                        throw new AssertionError("Narrow CborFloat rounding parity failed in Java 21");
                    }

                    try {
                        CborDiagnosticNotation.format(new CborTextString("\uD800"));
                        throw new AssertionError("Expected CborException on unpaired UTF-16 surrogate in CborDiagnosticNotation.format");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) {
                            throw new AssertionError("Expected message on surrogate CborException");
                        }
                    }

                    List<CborByteString> badByteChunkList = new ArrayList<>();
                    badByteChunkList.add(new CborByteString(new byte[] {1}, new CborTag(24L)));
                    CborByteString badChunkedBytes = new CborByteString(null, null, true, null, badByteChunkList);
                    try {
                        CborDiagnosticNotation.format(badChunkedBytes);
                        throw new AssertionError("Expected CborException formatting tagged byte chunk");
                    } catch (CborException expected) {
                        // expected checked CborException
                    }
                    try {
                        Cbor.encodeToByteArray(badChunkedBytes);
                        throw new AssertionError("Expected CborException encoding tagged byte chunk");
                    } catch (CborException expected) {
                        // expected checked CborException
                    }
                    try {
                        badChunkedBytes.toByteArray();
                        throw new AssertionError("Expected CborException on badChunkedBytes.toByteArray()");
                    } catch (CborException expected) {
                        // expected checked CborException
                    }

                    List<CborTextString> badTextChunkList = new ArrayList<>();
                    badTextChunkList.add(new CborTextString("x", new CborTag(32L)));
                    CborTextString badChunkedText =
                        new CborTextString(null, null, true, kotlinx.coroutines.flow.FlowKt.emptyFlow(), badTextChunkList);
                    try {
                        badChunkedText.getValue();
                        throw new AssertionError("Expected CborException on badChunkedText.getValue()");
                    } catch (CborException expected) {
                        // expected checked CborException
                    }
                    try {
                        Cbor.encodeToByteArray(badChunkedText);
                        throw new AssertionError("Expected CborException encoding tagged text chunk");
                    } catch (CborException expected) {
                        // expected checked CborException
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

                    technology.westberg.kotlinx.cbor.CborStreamConstraints customConstraints = new technology.westberg.kotlinx.cbor.CborStreamConstraints(512, 32768);
                    CborDecoderConfig keepAllCfg = CborDecoderConfig.DEFAULT.copy(
                        DuplicateMapKeyPolicy.KEEP_ALL,
                        true,
                        false,
                        null,
                        false,
                        512,
                        technology.westberg.kotlinx.cbor.MapKeyTracking.FULL,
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

                    // Exercise checked CborException on unpaired UTF-16 surrogates across CborGenerator and Cbor
                    for (String badUtf16 : List.of("\uD800", "\uDC00", "ok\uD83D")) {
                        try (CborGenerator badGen = CborGenerator.forByteArray()) {
                            badGen.writeTextStringBlocking(badUtf16);
                            throw new AssertionError("Expected CborException from CborGenerator.writeTextStringBlocking");
                        } catch (CborException expected) {
                            if (expected.getMessage() == null) throw new AssertionError("Missing message");
                        }
                        try (CborGenerator badOutGen = CborGenerator.toOutputStream(new java.io.ByteArrayOutputStream())) {
                            badOutGen.writeDataItemBlocking(new CborTextString(badUtf16));
                            throw new AssertionError("Expected CborException from CborGenerator.writeDataItemBlocking");
                        } catch (CborException expected) {
                            if (expected.getMessage() == null) throw new AssertionError("Missing message");
                        }
                        try {
                            Cbor.encodeToByteArray(new CborTextString(badUtf16));
                            throw new AssertionError("Expected CborException from Cbor.encodeToByteArray");
                        } catch (CborException expected) {
                            if (expected.getMessage() == null) throw new AssertionError("Missing message");
                        }
                        try {
                            Cbor.encode(new CborTextString(badUtf16));
                            throw new AssertionError("Expected CborException from Cbor.encode");
                        } catch (CborException expected) {
                            if (expected.getMessage() == null) throw new AssertionError("Missing message");
                        }
                    }

                    // Exercise 9,010-wrapper interleaved tag/array depth cap, cached wire slice retention, and post-clear maxDocumentBytes
                    byte[] deepInterleaved = new byte[9010 * 2 + 1];
                    for (int i = 0; i < 9010; i++) {
                        deepInterleaved[i * 2] = (byte) 0xc0;
                        deepInterleaved[i * 2 + 1] = (byte) 0x81;
                    }
                    try {
                        Cbor.decodeFull(deepInterleaved);
                        throw new AssertionError("Expected CborException on 9,010 interleaved tag+array wrappers");
                    } catch (CborException expected) {
                        if (expected.getMessage() == null) throw new AssertionError("Missing message");
                    }

                    byte[] nonCanonicalTaggedText = new byte[] { (byte) 0xd8, 0x2a, 0x78, 0x02, 0x68, 0x69 };
                    try (CborParser cacheParser = CborParser.fromBytes(nonCanonicalTaggedText)) {
                        if (cacheParser.nextTokenBlocking() != CborTokenType.TAG ||
                            cacheParser.nextTokenBlocking() != CborTokenType.TEXT_STRING) {
                            throw new AssertionError("Expected TAG then TEXT_STRING");
                        }
                        if (!"hi".equals(cacheParser.readTextBlocking())) {
                            throw new AssertionError("Expected first readTextBlocking() == 'hi'");
                        }
                        CborDataItem materializedCached = cacheParser.readCurrentDataItemBlocking();
                        if (!"hi".equals(cacheParser.readTextBlocking()) ||
                            !Arrays.equals(nonCanonicalTaggedText, Cbor.rawBytesOrNull(materializedCached))) {
                            throw new AssertionError("Expected cached text and raw wire slice preserved after readCurrentDataItemBlocking");
                        }
                    }

                    technology.westberg.kotlinx.cbor.CborStreamConstraints tightConstraints =
                        technology.westberg.kotlinx.cbor.CborStreamConstraints.DEFAULT.copy(1000, 65536, 1024L, 1024L, 64L, 4L);
                    CborDecoderConfig tightDocCfg = CborDecoderConfig.DEFAULT.copy(
                        DuplicateMapKeyPolicy.REJECT,
                        true,
                        false,
                        null,
                        false,
                        1000,
                        technology.westberg.kotlinx.cbor.MapKeyTracking.FULL,
                        4096,
                        tightConstraints,
                        false
                    );
                    try (CborBytePipe budgetPipe = new CborBytePipe(64L);
                         CborParser budgetParser = new CborParser(budgetPipe, tightDocCfg)) {
                        budgetPipe.writeBlocking(new byte[16], 0, 16);
                        budgetPipe.clear();
                        budgetPipe.writeBlocking(new byte[] { (byte) 0x83, 0x01, 0x02, 0x03 }, 0, 4);
                        if (((CborArray) budgetParser.readDataItemBlocking()).size() != 3) {
                            throw new AssertionError("Expected 4-byte array to succeed after CborBytePipe.clear()");
                        }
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
            import technology.westberg.kotlinx.cbor.Cbor
            import technology.westberg.kotlinx.cbor.CborChannel
            import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
            import technology.westberg.kotlinx.cbor.canonical.coreDeterministicMapOf
            import technology.westberg.kotlinx.cbor.model.*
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
                val nestedItems = CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(7L, CborTag(1L)),
                        CborByteString(byteArrayOf(9, 8)),
                        CborFloat(1.5f),
                        CborSimpleValue.TRUE,
                    ),
                    tag = CborTag(42L),
                )
                val payload = CborMap(
                    coreDeterministicMapOf(
                        CborTextString("items") to nestedItems,
                        CborTextString("count") to CborInteger(12),
                        CborInteger(9L) to CborTextString("nine"),
                    ),
                )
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

        val negativeChecks =
            listOf(
                "ForbiddenInternalAccess.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
                    import technology.westberg.kotlinx.cbor.model.CborInteger

                    fun illegalAccess(buf: LongByteBuffer, item: CborInteger): Any? {
                        val a = buf.asSlice()
                        val b = item.cbor
                        return a to b
                    }
                    """.trimIndent(),
                "SealedSubclass.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.model.*
                    class IllegalItem : CborDataItem(CborMajorType.OTHER)
                    """.trimIndent(),
                "BareTagInContainer.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.model.CborArray
                    import technology.westberg.kotlinx.cbor.model.CborTag
                    fun bad() = CborArray(mutableListOf(CborTag(1L)))
                    """.trimIndent(),
                "RemovedKtxPackage.kt" to
                    """
                    import technology.westberg.kotlinx.cbor.ktx.cborMap
                    fun removed() = cborMap {}
                    """.trimIndent(),
            )
        val negKtDir = tempDir.resolve("neg-kt-src").also { Files.createDirectories(it) }
        val negKtOutDir = tempDir.resolve("neg-kt-classes").also { Files.createDirectories(it) }
        val negKtFiles =
            negativeChecks.map { (fileName, code) ->
                negKtDir.resolve(fileName).also { Files.writeString(it, code) }.toString()
            }
        val (negExit, negCompilerOut) =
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
                    negKtOutDir.toString(),
                ) + negKtFiles,
            )
        assertNotEquals(0, negExit, "Expected negative Kotlin snippets to be rejected by kotlinc:\n$negCompilerOut")
        for ((fileName, _) in negativeChecks) {
            assertTrue(
                fileName in negCompilerOut,
                "Expected kotlinc error diagnostic for $fileName in batched output:\n$negCompilerOut",
            )
        }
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
    fun `published core jar exposes zero non-synthetic internal slice or hyphenated signatures and declares checked CborException`() {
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
        val jarFile = File(requiredProperty("kotlinx.cbor.mainJar"))
        assertTrue(jarFile.isFile, "Missing JAR for kotlinx.cbor.mainJar: $jarFile")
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

        fun requireMethod(
            owner: String,
            name: String,
            descriptor: String,
        ): BytecodeMemberInfo {
            val cls = requireNotNull(classesByName[owner]) { "Missing class $owner in published JAR" }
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
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "decodeFull", "([B)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "decodeFull", "([BII)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "parseDiagnostic", "(Ljava/lang/String;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/Cbor",
                    "parseDiagnostic",
                    "(Ljava/lang/String;Ltechnology/westberg/kotlinx/cbor/CborDecoderConfig;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;",
                ),
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "parseDiagnosticSequence", "(Ljava/lang/String;)Ljava/util/List;"),
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "formatDiagnostic", "(Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "formatDiagnosticSequence", "(Ljava/lang/Iterable;)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/Cbor", "formatDiagnosticSequence", "(Ljava/lang/Iterable;ZZ)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/CborCodec", "decodeFull", "([B)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod("technology/westberg/kotlinx/cbor/CborCodec", "parseDiagnostic", "(Ljava/lang/String;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod("technology/westberg/kotlinx/cbor/CborCodec", "parseDiagnosticSequence", "(Ljava/lang/String;)Ljava/util/List;"),
                requireMethod("technology/westberg/kotlinx/cbor/CborCodec", "formatDiagnostic", "(Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/CborCodec", "formatDiagnosticSequence", "(Ljava/lang/Iterable;)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/CborCodec", "formatDiagnosticSequence", "(Ljava/lang/Iterable;ZZ)Ljava/lang/String;"),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/model/CborDiagnosticNotation",
                    "parse",
                    "(Ljava/lang/String;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/model/CborDiagnosticNotation",
                    "parse",
                    "(Ljava/lang/String;ILtechnology/westberg/kotlinx/cbor/DuplicateMapKeyPolicy;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;",
                ),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborDiagnosticNotation", "parseSequence", "(Ljava/lang/String;)Ljava/util/List;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborDiagnosticNotation", "formatSequence", "(Ljava/lang/Iterable;)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborDiagnosticNotation", "formatSequence", "(Ljava/lang/Iterable;ZZ)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborDiagnosticNotation", "parseToByteArray", "(Ljava/lang/String;)[B"),
                requireMethod("technology/westberg/kotlinx/cbor/buffer/LongByteBuffer", "asString", "()Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/buffer/LongByteBuffer", "asString", "(Z)Ljava/lang/String;"),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/buffer/LongByteBuffer",
                    "put",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/buffer/LongByteBuffer",
                    "put",
                    "([B)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/buffer/LongByteBuffer",
                    "put",
                    "([BII)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/CborParser",
                    "reset",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)V",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/CborParser",
                    "reset",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;Ltechnology/westberg/kotlinx/cbor/CborDecoderConfig;)V",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/CborParser",
                    "fromBuffer",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/CborParser;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/CborParser",
                    "fromBuffer",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;Ltechnology/westberg/kotlinx/cbor/CborDecoderConfig;)Ltechnology/westberg/kotlinx/cbor/CborParser;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/CborCodec",
                    "createParser",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/CborParser;",
                ),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborDataItem", "encodedSize", "()J"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborTag", "encodedSize", "()J"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborDateTime", "decodeInstant", "([B)Ljava/time/Instant;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborBignum", "decode", "([B)Ljava/math/BigInteger;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborRational", "decode", "([B)Ltechnology/westberg/kotlinx/cbor/model/CborRational;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborEmbedded", "decode", "([B)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborUri", "decode", "([B)Ljava/net/URI;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborSimpleValue", "ofUnsigned", "(I)Ltechnology/westberg/kotlinx/cbor/model/CborSimpleValue;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getBooleanOrNull", "(Ljava/lang/String;)Ljava/lang/Boolean;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getByteOrNull", "(I)Ljava/lang/Byte;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getShortOrNull", "(I)Ljava/lang/Short;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getIntOrNull", "(I)Ljava/lang/Integer;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getIntOrNull", "(Ljava/lang/String;)Ljava/lang/Integer;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getLongOrNull", "(J)Ljava/lang/Long;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getBigIntegerOrNull", "(Ljava/lang/String;)Ljava/math/BigInteger;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getFloatOrNull", "(I)Ljava/lang/Float;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getDoubleOrNull", "(I)Ljava/lang/Double;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getStringOrNull", "(I)Ljava/lang/String;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getBytesOrNull", "(I)[B"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getArrayOrNull", "(I)Ltechnology/westberg/kotlinx/cbor/model/CborArray;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getMapOrNull", "(I)Ltechnology/westberg/kotlinx/cbor/model/CborMap;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getBooleanOrNull", "(I)Ljava/lang/Boolean;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getIntOrNull", "(I)Ljava/lang/Integer;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getLongOrNull", "(J)Ljava/lang/Long;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getBigIntegerOrNull", "(I)Ljava/math/BigInteger;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getBytesOrNull", "(I)[B"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getArrayOrNull", "(I)Ltechnology/westberg/kotlinx/cbor/model/CborArray;"),
                requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "getMapOrNull", "(I)Ltechnology/westberg/kotlinx/cbor/model/CborMap;"),
            )
        for (method in checkedMethods) {
            assertTrue(
                "technology/westberg/kotlinx/cbor/CborException" in method.exceptions,
                "Expected ${method.owner}.${method.name}${method.descriptor} to declare throws CborException, got ${method.exceptions}",
            )
        }

        requireMethod("technology/westberg/kotlinx/cbor/model/CborTag", "getUlongValue", "()J")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborTag", "getTagNumber", "()J")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborSimpleValue", "getIntValue", "()I")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborSimpleValue", "getUnsignedValue", "()B")
        requireMethod("technology/westberg/kotlinx/cbor/Cbor", "lockRawSlice", "(Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;")
        requireMethod("technology/westberg/kotlinx/cbor/Cbor", "isRawSliceLocked", "(Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;)Z")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborInteger", "ofUnsigned", "(J)Ltechnology/westberg/kotlinx/cbor/model/CborInteger;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborInteger", "ofUnsigned", "(JLtechnology/westberg/kotlinx/cbor/model/CborTag;)Ltechnology/westberg/kotlinx/cbor/model/CborInteger;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborDiscreteNumber", "byteValueOrNull", "()Ljava/lang/Byte;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborDiscreteNumber", "shortValueOrNull", "()Ljava/lang/Short;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborDiscreteNumber", "intValueOrNull", "()Ljava/lang/Integer;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborDiscreteNumber", "longValueOrNull", "()Ljava/lang/Long;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "get", "(Ljava/lang/Number;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "containsKey", "(Ljava/lang/Number;)Z")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "remove", "(Ljava/lang/Number;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "asLooseKeyMap", "()Ljava/util/Map;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "getByUnsignedKey", "(J)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "containsUnsignedKey", "(J)Z")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "removeUnsignedKey", "(J)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;")

        // Verify preserved @JvmOverloads binary descriptors on CborMap and CborArray alongside new flags
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "<init>", "()V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "<init>", "(Ljava/util/Map;)V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "<init>", "(Ljava/util/Map;Ltechnology/westberg/kotlinx/cbor/model/CborTag;Z)V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborMap", "<init>", "(Ljava/util/Map;Ltechnology/westberg/kotlinx/cbor/model/CborTag;ZLkotlinx/coroutines/flow/Flow;Z)V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "<init>", "()V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "<init>", "(Ljava/util/List;)V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "<init>", "(Ljava/util/List;Ltechnology/westberg/kotlinx/cbor/model/CborTag;Z)V")
        requireMethod("technology/westberg/kotlinx/cbor/model/CborArray", "<init>", "(Ljava/util/List;Ltechnology/westberg/kotlinx/cbor/model/CborTag;ZLkotlinx/coroutines/flow/Flow;Z)V")

        // Guard JVM 64 KB method bytecode limit across CborGenerator (especially writeDataItemTreeSuspend / Sync)
        val generatorClass = requireNotNull(classesByName["technology/westberg/kotlinx/cbor/CborGenerator"])
        for (method in generatorClass.methods) {
            assertTrue(
                method.codeLength < 48_000,
                "Method ${method.name}${method.descriptor} bytecode size (${method.codeLength} bytes) approaches 64 KB JVM limit",
            )
        }

        val simpleValueClass = requireNotNull(classesByName["technology/westberg/kotlinx/cbor/model/CborSimpleValue"])
        for (constantName in listOf("FALSE", "TRUE", "NULL", "UNDEFINED", "RESERVED")) {
            val field =
                requireNotNull(simpleValueClass.fields.firstOrNull { it.name == constantName }) {
                    "Missing @JvmField $constantName on CborSimpleValue"
                }
            val expectedMask = 0x0001 or 0x0008 or 0x0010 // public static final
            assertEquals(expectedMask, field.accessFlags and expectedMask, "Expected CborSimpleValue.$constantName to be public static final")
        }

        val cborKtClass = requireNotNull(classesByName["technology/westberg/kotlinx/cbor/CborKt"]) { "Missing technology/westberg/kotlinx/cbor/CborKt in core JAR" }
        for (helperName in listOf(
            "singleBitsToDoublePreservingNaN",
            "selectShortestFloat",
            "shortestFloatByteWidth",
            "floatBitsPreservingNaN",
            "halfBitsToDouble",
            "doubleToHalfBits",
        )) {
            val matching = cborKtClass.methods.filter { it.name == helperName || it.name.startsWith("$helperName\$") }
            assertTrue(matching.isNotEmpty(), "Expected helper $helperName on technology/westberg/kotlinx/cbor/CborKt")
            assertTrue(
                matching.all { it.synthetic },
                "Expected all JVM overloads of CborKt.$helperName to be @JvmSynthetic: $matching",
            )
        }

        val cborFloatClass = requireNotNull(classesByName["technology/westberg/kotlinx/cbor/model/CborFloat"])
        val floatRawBitsMethods = cborFloatClass.methods.filter { it.name.startsWith("floatRawBits") }
        assertTrue(floatRawBitsMethods.isNotEmpty(), "Expected floatRawBits on CborFloat")
        assertTrue(floatRawBitsMethods.all { it.synthetic }, "Expected CborFloat.floatRawBits to be @JvmSynthetic: $floatRawBitsMethods")

        val longByteBufferClass = requireNotNull(classesByName["technology/westberg/kotlinx/cbor/buffer/LongByteBuffer"])
        val validateCursorMethods = longByteBufferClass.methods.filter { it.name.startsWith("validateCursorBounds") }
        assertTrue(validateCursorMethods.isNotEmpty(), "Expected validateCursorBounds on LongByteBuffer")
        assertTrue(
            validateCursorMethods.all { it.synthetic },
            "Expected LongByteBuffer.validateCursorBounds to be @JvmSynthetic: $validateCursorMethods",
        )

        for (companionName in listOf("technology/westberg/kotlinx/cbor/model/CborFloat\$Companion", "technology/westberg/kotlinx/cbor/CborGenerator\$Companion")) {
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
                    import technology.westberg.kotlinx.cbor.model.TrustedSlice;
                    public class TrustedSliceRef {
                        public Object leak() { return TrustedSlice.INSTANCE; }
                    }
                    """.trimIndent(),
                "ForgeInvalidUtf8Slice.java" to
                    """
                    import java.lang.foreign.MemorySegment;
                    import technology.westberg.kotlinx.cbor.model.CborTextString;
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
                    import technology.westberg.kotlinx.cbor.model.CborInteger;
                    public class ForgeIntegerSlice {
                        public CborInteger forge() {
                            return new CborInteger(1L, null, MemorySegment.ofArray(new byte[] { 0x1c }));
                        }
                    }
                    """.trimIndent(),
                "UncaughtCheckedCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.Cbor;
                    import technology.westberg.kotlinx.cbor.model.CborDataItem;
                    public class UncaughtCheckedCborException {
                        public CborDataItem mustFailToCompile(byte[] input) {
                            return Cbor.decodeFull(input);
                        }
                    }
                    """.trimIndent(),
                "UncaughtOrNullGetterCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.model.CborMap;
                    public class UncaughtOrNullGetterCborException {
                        public Integer mustFailToCompile(CborMap map) {
                            return map.getIntOrNull("x");
                        }
                    }
                    """.trimIndent(),
                "SyntheticCborKtFloatHelperRef.java" to
                    """
                    import technology.westberg.kotlinx.cbor.CborKt;
                    public class SyntheticCborKtFloatHelperRef {
                        public int mustFailToCompile() {
                            return CborKt.doubleToHalfBits(1.5);
                        }
                    }
                    """.trimIndent(),
                "SyntheticCborFloatRawBitsRef.java" to
                    """
                    import technology.westberg.kotlinx.cbor.model.CborFloat;
                    public class SyntheticCborFloatRawBitsRef {
                        public int mustFailToCompile() {
                            return new CborFloat(1.5f).floatRawBits();
                        }
                    }
                    """.trimIndent(),
                "SyntheticValidateCursorBoundsRef.java" to
                    """
                    import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer;
                    public class SyntheticValidateCursorBoundsRef {
                        public void mustFailToCompile(LongByteBuffer buf) {
                            buf.validateCursorBounds();
                        }
                    }
                    """.trimIndent(),
                "UncaughtBufferPutCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer;
                    public class UncaughtBufferPutCborException {
                        public LongByteBuffer mustFailToCompile(LongByteBuffer dst, LongByteBuffer src) {
                            return dst.put(src);
                        }
                    }
                    """.trimIndent(),
                "UncaughtParserFromBufferCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.CborParser;
                    import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer;
                    public class UncaughtParserFromBufferCborException {
                        public CborParser mustFailToCompile(LongByteBuffer buf) {
                            return CborParser.fromBuffer(buf);
                        }
                    }
                    """.trimIndent(),
                "UncaughtFormatDiagnosticCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.model.CborDataItem;
                    import technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation;
                    public class UncaughtFormatDiagnosticCborException {
                        public String mustFailToCompile(CborDataItem item) {
                            return CborDiagnosticNotation.format(item);
                        }
                    }
                    """.trimIndent(),
                "UncaughtTextValueCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.model.CborTextString;
                    public class UncaughtTextValueCborException {
                        public String mustFailToCompile(CborTextString text) {
                            return text.getValue();
                        }
                    }
                    """.trimIndent(),
                "UncaughtByteStringToArrayCborException.java" to
                    """
                    import technology.westberg.kotlinx.cbor.model.CborByteString;
                    public class UncaughtByteStringToArrayCborException {
                        public byte[] mustFailToCompile(CborByteString bytes) {
                            return bytes.toByteArray();
                        }
                    }
                    """.trimIndent(),
            )

        val negJavaSrcDir = tempDir.resolve("neg-java-src").also { Files.createDirectories(it) }
        val negJavaOutDir = tempDir.resolve("neg-java-classes").also { Files.createDirectories(it) }
        val negJavaFiles =
            negativeJavaSnippets.map { (fileName, sourceCode) ->
                negJavaSrcDir.resolve(fileName).also { Files.writeString(it, sourceCode) }.toString()
            }
        val (exitCode, compilerOut) =
            runProcess(
                listOf(
                    javaExecutable("javac"),
                    "--release",
                    "21",
                    "-XDshould-stop.ifError=FLOW",
                    "-Xlint:all",
                    "-Werror",
                    "-cp",
                    compileClasspath,
                    "-d",
                    negJavaOutDir.toString(),
                ) + negJavaFiles,
            )
        assertNotEquals(0, exitCode, "Expected javac --release 21 to reject negative Java snippets, but it succeeded:\n$compilerOut")
        for ((fileName, _) in negativeJavaSnippets) {
            assertTrue(
                fileName in compilerOut,
                "Expected javac error diagnostic for $fileName in batched output:\n$compilerOut",
            )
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
            ignoreErrors { descendantHandle.onExit().get(5, TimeUnit.SECONDS) }
            assertFalse(descendantHandle.isAlive, "Expected descendant process $descendantPid to be forcibly terminated")
        }
    }

    companion object {
        private const val SUBPROCESS_TIMEOUT_SECONDS_PROPERTY = "kotlinx.cbor.subprocessTimeoutSeconds"
        private const val DEFAULT_SUBPROCESS_TIMEOUT_SECONDS = 60L
    }
}
