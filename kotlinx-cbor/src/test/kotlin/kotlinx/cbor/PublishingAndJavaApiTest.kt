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
            import java.io.ByteArrayOutputStream;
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
            import kotlinx.cbor.Cbor;
            import kotlinx.cbor.CborBytePipe;
            import kotlinx.cbor.CborChannel;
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

                    CborInteger iByte = new CborInteger((byte) -8);
                    CborInteger iShort = new CborInteger((short) 1024);
                    CborInteger iInt = new CborInteger(42);
                    CborInteger iLong = new CborInteger(42L);
                    CborInteger iLongTagged = new CborInteger(42L, innerTag);
                    if (iByte.byteValueExact() != (byte) -8 ||
                        iShort.shortValueExact() != (short) 1024 ||
                        iInt.intValueExact() != 42 ||
                        iLong.longValueExact() != 42L) {
                        throw new AssertionError("Exact integer extractors failed in Java");
                    }
                    CborInteger iBig = new CborInteger(BigInteger.valueOf(100L));
                    CborInteger iBigTagged = new CborInteger(BigInteger.TEN, outerTag);
                    CborInteger iStr = new CborInteger("18446744073709551615");
                    CborInteger iStrTagged = new CborInteger("-18446744073709551616", outerTag);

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
                    if (!svBool.getBooleanValue() || svTypeTagged.getBooleanValueOrNull() != null) {
                        throw new AssertionError("Boolean simple value readers failed in Java");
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
                    if (array.getByte(0) != (byte) -8 || array.getInt(2) != 42) {
                        throw new AssertionError("Typed CborArray getters failed in Java");
                    }

                    CborMap map = new CborMap(new LinkedHashMap<>(), outerTag);
                    map.put(text, array);
                    map.put("count", 99);
                    map.put(7L, true);
                    if (map.getInt("count") != 99 || !map.getBoolean(7L) || !map.containsKey("count") || !map.containsKey(7L)) {
                        throw new AssertionError("Typed CborMap operations failed in Java");
                    }

                    CanonicalMap canonical = new CanonicalMap();
                    canonical.put(new CborTextString("bb"), iLong);
                    canonical.put(new CborTextString("a"), iBig);
                    if (!canonical.firstKey().equals(new CborTextString("a"))) {
                        throw new AssertionError("CanonicalMap ordering failed");
                    }

                    byte[] detBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(new CborMap(canonical));
                    CborDataItem roundTripped = Cbor.decodeFull(detBytes, CborDecoderConfig.CORE_DETERMINISTIC);
                    if (CborDiagnosticNotation.format(roundTripped).isEmpty()) {
                        throw new AssertionError("Expected diagnostic notation");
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

                    // Exercise LongByteBuffer.asString() strict UTF-8 default and replacement overload from Java 21
                    LongByteBuffer badUtf8 = LongByteBuffer.wrap(new byte[] {(byte) 'x', (byte) 'a', (byte) 0xff, (byte) 'z'});
                    badUtf8.position(1L);
                    badUtf8.limit(3L);
                    badUtf8.mark();
                    boolean caughtStrictDefault = false;
                    try {
                        badUtf8.asString();
                    } catch (Exception expected) {
                        if (expected instanceof CborException cborEx) {
                            caughtStrictDefault = cborEx.getOffendingByte() != null && cborEx.getOffendingByte() == 0xff;
                        }
                    }
                    if (!caughtStrictDefault || badUtf8.position() != 1L || badUtf8.limit() != 3L || badUtf8.getMark() != 1L) {
                        throw new AssertionError("Expected LongByteBuffer.asString() to throw CborException without mutating state");
                    }
                    boolean caughtStrictExplicit = false;
                    try {
                        badUtf8.asString(true);
                    } catch (Exception expected) {
                        caughtStrictExplicit = expected instanceof CborException;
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
                    } catch (Exception expected) {
                        caughtHeader = expected instanceof CborException;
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
            assertTrue("kotlinx/cbor/cardano/ledger/CardanoLedgerModels.kt" in entries)
            assertTrue("kotlinx/cbor/cardano/ledger/CardanoDijkstraModels.kt" in entries)
            assertFalse(entries.any { it.startsWith("kotlinx/cbor/cardano/ouroboros/") })
        }
        JarFile(cardanoJavadocJar).use { jar ->
            assertTrue(jar.manifest != null)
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
            import kotlinx.cbor.buffer.LongByteBuffer;
            import kotlinx.cbor.cardano.*;
            import kotlinx.cbor.cardano.ledger.*;
            import kotlinx.cbor.model.*;

            public class CardanoJavaConsumer {
                public static void main(String[] args) {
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
}
