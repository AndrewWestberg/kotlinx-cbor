package technology.westberg.kotlinx.cbor.cardano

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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@Timeout(value = 5, unit = TimeUnit.MINUTES)
class CardanoPublishingAndJavaApiTest {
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
        val outputFile = Files.createTempFile("kotlinx-cbor-cardano-process-", ".log")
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
    fun `cardano POM exports core and stdlib in compile scope and main jar excludes ouroboros`() {
        val (cardanoRoot, cardanoDeps) = parsePom()
        val expectedGroup = requiredProperty("kotlinx.cbor.projectGroup")
        val expectedProjectVersion = requiredProperty("kotlinx.cbor.projectVersion")
        val expectedKotlinVersion = requiredProperty("kotlinx.cbor.kotlinVersion")

        assertEquals(expectedGroup, cardanoRoot.childText("groupId"))
        assertEquals("kotlinx-cbor-cardano", cardanoRoot.childText("artifactId"))
        assertEquals(expectedProjectVersion, cardanoRoot.childText("version"))
        assertEquals("KotlinX Cbor Cardano", cardanoRoot.childText("name"))
        assertEquals(
            "Cardano CDDL, ledger, and Plutus Data CBOR extensions for KotlinX Cbor",
            cardanoRoot.childText("description"),
        )
        assertEquals("https://github.com/AndrewWestberg/kotlinx-cbor", cardanoRoot.childText("url"))

        val developer = cardanoRoot.childElement("developers").childElement("developer")
        assertEquals("AndrewWestberg", developer.childText("id"))
        assertEquals("Andrew Westberg", developer.childText("name"))
        assertEquals("andrewwestberg@gmail.com", developer.childText("email"))
        assertNull(developer.childTextOrNull("organization"))

        val expectedCardanoDeps =
            setOf(
                PomDependency(
                    groupId = expectedGroup,
                    artifactId = "kotlinx-cbor",
                    version = expectedProjectVersion,
                    scope = "compile",
                ),
                PomDependency(
                    groupId = "org.jetbrains.kotlin",
                    artifactId = "kotlin-stdlib",
                    version = expectedKotlinVersion,
                    scope = "compile",
                ),
            )
        val actualCardanoDepSet = cardanoDeps.toSet()
        val unexpectedCardanoDeps = actualCardanoDepSet - expectedCardanoDeps
        val missingCardanoDeps = expectedCardanoDeps - actualCardanoDepSet
        assertEquals(
            expectedCardanoDeps,
            actualCardanoDepSet,
            "Cardano POM dependency set mismatch (unexpected=${unexpectedCardanoDeps.map { "${it.coordinates} (${it.scope})" }}, " +
                "missing=${missingCardanoDeps.map { "${it.coordinates} (${it.scope})" }}, actual=$cardanoDeps)",
        )
        assertEquals(expectedCardanoDeps.size, cardanoDeps.size, "Duplicate Cardano POM dependencies found: $cardanoDeps")

        val cardanoMainJar = File(requiredProperty("kotlinx.cbor.mainJar"))
        assertTrue(cardanoMainJar.isFile)

        JarFile(cardanoMainJar).use { jar ->
            val ouroborosEntries =
                jar
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .filter { it.startsWith("technology/westberg/kotlinx/cbor/cardano/ouroboros/") }
                    .toList()
            assertTrue(ouroborosEntries.isEmpty(), "Cardano main JAR must not contain ouroboros mux classes: $ouroborosEntries")
            val sampleEntries =
                jar
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .filter { it.contains("/samples/") }
                    .toList()
            assertTrue(sampleEntries.isEmpty(), "Cardano main JAR must not contain sample classes: $sampleEntries")
        }
    }

    @Test
    fun `javac release 21 and kotlinc compile and execute consumers against kotlinx-cbor-cardano POM`(
        @TempDir tempDir: Path,
    ) {
        val (compileClasspath, runtimeClasspath) = compileConsumerClasspath()

        val javaSource = tempDir.resolve("CardanoJavaConsumer.java")
        Files.writeString(
            javaSource,
            """
            import java.math.BigInteger;
            import java.util.Arrays;
            import java.util.LinkedHashMap;
            import java.util.List;
            import java.util.Map;
            import technology.westberg.kotlinx.cbor.Cbor;
            import technology.westberg.kotlinx.cbor.CborException;
            import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer;
            import technology.westberg.kotlinx.cbor.cardano.*;
            import technology.westberg.kotlinx.cbor.cardano.ledger.*;
            import technology.westberg.kotlinx.cbor.model.*;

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
                    KeepRaw<PlutusData> codecKeepRaw = PlutusData.decodeKeepRaw(encodedDatum, CardanoEra.DIJKSTRA);
                    KeepRaw<PlutusData> codecTag24 = PlutusData.decodeTag24(
                        Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24(encodedDatum)),
                        CardanoEra.DIJKSTRA
                    );
                    KeepRaw<PlutusData> viaPlutusCodec = KeepRaw.decodeFull(
                        encodedDatum,
                        PlutusData.codecFor(CardanoEra.DIJKSTRA)
                    );
                    KeepRaw<PlutusData> wrappedPlutus = KeepRaw.of(datum, CardanoEra.DIJKSTRA, PlutusData.CODEC);
                    if (!datum.equals(codecKeepRaw.getValue()) ||
                        !datum.equals(codecTag24.getValue()) ||
                        !datum.equals(viaPlutusCodec.getValue()) ||
                        !Arrays.equals(encodedDatum, wrappedPlutus.rawBytes())) {
                        throw new AssertionError("PlutusData.CODEC / decodeKeepRaw / decodeTag24 failed in Java");
                    }
                    try (technology.westberg.kotlinx.cbor.CborGenerator rawGen =
                        new technology.westberg.kotlinx.cbor.CborGenerator(CardanoEra.DIJKSTRA.getEncoderConfig())) {
                        codecKeepRaw.writeToBlocking(rawGen);
                        if (!Arrays.equals(encodedDatum, rawGen.toByteArray())) {
                            throw new AssertionError("KeepRaw.writeToBlocking failed in Java");
                        }
                    }

                    CardanoNativeScript nativeScript = new CardanoNativeScript.All(List.of(
                        new CardanoNativeScript.PubKey(new byte[28]),
                        new CardanoNativeScript.RequireGuard(new CardanoCredential.KeyHash(new byte[28]))
                    ));
                    byte[] scriptBytes = nativeScript.encodeToByteArray();
                    LongByteBuffer scriptBuf = nativeScript.encode(null);
                    CardanoNativeScript decodedScript = CardanoNativeScript.decode(scriptBytes, CardanoEra.DIJKSTRA);
                    KeepRaw<CardanoNativeScript> rawScript = CardanoNativeScript.decodeKeepRaw(scriptBytes, CardanoEra.DIJKSTRA);
                    KeepRaw<CardanoNativeScript> codecScript = KeepRaw.decodeFull(
                        scriptBytes,
                        CardanoNativeScript.codecFor(CardanoEra.DIJKSTRA)
                    );
                    KeepRaw<CardanoNativeScript> wrappedScript = KeepRaw.of(
                        nativeScript,
                        CardanoEra.DIJKSTRA,
                        CardanoNativeScript.CODEC
                    );
                    try (technology.westberg.kotlinx.cbor.CborGenerator scriptGen =
                        new technology.westberg.kotlinx.cbor.CborGenerator(CardanoEra.DIJKSTRA.getEncoderConfig())) {
                        nativeScript.writeToBlocking(scriptGen);
                        if (!Arrays.equals(scriptBytes, scriptGen.toByteArray())) {
                            throw new AssertionError("CardanoNativeScript.writeToBlocking mismatch in Java");
                        }
                    }
                    if (!nativeScript.equals(decodedScript) ||
                        !nativeScript.equals(rawScript.getValue()) ||
                        !nativeScript.equals(codecScript.getValue()) ||
                        !Arrays.equals(scriptBytes, scriptBuf.toByteArray()) ||
                        !Arrays.equals(scriptBytes, wrappedScript.rawBytes()) ||
                        !Arrays.equals(scriptBytes, CardanoCbor.DIJKSTRA.encodeToByteArray(nativeScript.toDataItem()))) {
                        throw new AssertionError("CardanoNativeScript direct codecs failed in Java");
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
                    byte[] enterpriseAddr = new byte[29];
                    enterpriseAddr[0] = (byte) 0x60;
                    txBodyEntries.put(
                        new CborInteger(1L),
                        new CborArray(List.of(
                            new CborArray(List.of(
                                new CborByteString(LongByteBuffer.wrap(enterpriseAddr)),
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
                    if (!"18446744073709551615".equals(Long.toUnsignedString(body.getFeeU64()))
                            || !maxU64.equals(body.getFee())
                            || !maxU64.equals(body.getOutputs().get(0).getLovelace())) {
                        throw new AssertionError("Expected unsigned max uint64 fee and lovelace");
                    }
                    try {
                        body.feeExactLong();
                        throw new AssertionError("Expected CborException from feeExactLong above Long.MAX_VALUE");
                    } catch (CborException expected) {
                        // expected
                    }
                    CardanoNativeScript.InvalidBefore highSlotScript = new CardanoNativeScript.InvalidBefore(0x8000000000000005L);
                    if (highSlotScript.toDataItem().get(1).getMajorType() != CborMajorType.POSITIVE_INTEGER) {
                        throw new AssertionError("Expected InvalidBefore high slot to encode as POSITIVE_INTEGER");
                    }
                    try {
                        new CardanoTxInput(new byte[32], 0x8000000000000000L);
                        throw new AssertionError("Expected CborException on negative/overflow CardanoTxInput index");
                    } catch (CborException expected) {
                        // expected
                    }
                    try {
                        MultiEraHeaderEnvelope.decode(new byte[] {(byte) 0x82, 0x18, 0x63, (byte) 0x80});
                        throw new AssertionError("Expected CborException on unknown MultiEraHeaderEnvelope eraTag 99");
                    } catch (CborException expected) {
                        // expected
                    }
                    if (!multiAsset.equals(body.getOutputs().get(0).getMultiAsset())) {
                        throw new AssertionError("Expected multiAsset map to be retained");
                    }
                    if (!multiAsset.equals(body.getRawFields().get(9L))) {
                        throw new AssertionError("Expected rawFields key 9 to be retained");
                    }
                    CardanoMultiAsset outMa = body.getOutputs().get(0).getTypedMultiAsset();
                    if (outMa == null || !BigInteger.ONE.equals(outMa.getQuantity(new byte[28], new byte[] {0x41}))) {
                        throw new AssertionError("Expected typedMultiAsset quantity 1 in Java 21");
                    }
                    CardanoMint bodyMint = body.getMint();
                    if (bodyMint == null || !Long.valueOf(1L).equals(bodyMint.getQuantity(new byte[28], new byte[] {0x41}))) {
                        throw new AssertionError("Expected typed CardanoMint quantity 1 in Java 21");
                    }

                    // Exercise 2^64 - 1 PlutusData.Constr BigInteger + withFields APIs and Tag 24 duplicate-key streaming in Java 21
                    byte[] maxConstrWire = new byte[] {
                        (byte) 0xd8, 0x66, (byte) 0x82, 0x1b,
                        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
                        (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
                        (byte) 0x80
                    };
                    PlutusData.Constr decodedMaxConstr = (PlutusData.Constr) PlutusData.decode(maxConstrWire);
                    if (!maxU64.equals(decodedMaxConstr.getBigIntegerAlternative())) {
                        throw new AssertionError("Expected 2^64 - 1 bigIntegerAlternative in Java 21");
                    }
                    PlutusData.Constr copiedMaxConstr = decodedMaxConstr.withFields(PlutusData.I(7L));
                    PlutusData.Constr constructedMaxConstr = new PlutusData.Constr(maxU64, List.of(PlutusData.I(7L)));
                    if (!copiedMaxConstr.equals(constructedMaxConstr) || !copiedMaxConstr.equals(PlutusData.constrOf(maxU64, PlutusData.I(7L)))) {
                        throw new AssertionError("Expected PlutusData.Constr BigInteger and withFields parity in Java 21");
                    }
                    byte[] dupMapWire = new byte[] {(byte) 0xa2, 0x00, 0x01, 0x00, 0x02};
                    byte[] dupTag24Wire = Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24(dupMapWire));
                    KeepRaw<PlutusData> streamedDup = CardanoCbor.CONWAY.decodeTag24PlutusData(dupTag24Wire);
                    if (((PlutusData.Map) streamedDup.getValue()).getEntries().size() != 2) {
                        throw new AssertionError("Expected 2 duplicate PlutusData.Map entries via decodeTag24PlutusData in Java 21");
                    }
                    byte[] rewardAcct = new byte[29];
                    rewardAcct[0] = (byte) 0xe1;
                    CborArray updateCommittee = new CborArray(List.of(
                        new CborInteger(4L),
                        new CborSimpleValue(CborSimpleValueType.NULL),
                        new CborArray(List.of(), null, false),
                        new CborMap(),
                        UnitInterval.of(2L, 3L).toDataItem()
                    ), null, false);
                    CardanoProposalProcedure proposal = new CardanoProposalProcedure(
                        500_000_000L,
                        rewardAcct,
                        updateCommittee,
                        "https://gov.cardano.org",
                        new byte[32]
                    );
                    if (!UnitInterval.of(2L, 3L).equals(proposal.getCommitteeThreshold())) {
                        throw new AssertionError("Expected update_committee threshold 2/3 on CardanoProposalProcedure in Java 21");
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

                    // Exercise LongByteBuffer + decodeFirst + CborDecoderConfig overloads across all 8 ledger classes
                    byte[] txWire = Cbor.DEFAULT.encodeToByteArray(conwayTxTuple);
                    byte[] bodyWire = decodedTx.getValue().getBody().rawBytes();
                    byte[] witWire = new byte[] {(byte) 0xa0};
                    LongByteBuffer txStream = LongByteBuffer.wrap(concat(txWire, txWire));
                    KeepRaw<CardanoTransaction> firstReaderTx = CardanoTransactionReader.decodeFirst(txStream, CardanoEra.CONWAY);
                    KeepRaw<CardanoTransaction> secondReaderTx = CardanoTransaction.decode(
                        txStream,
                        CardanoEra.CONWAY,
                        CardanoEra.CONWAY.getDecoderConfig()
                    );
                    if (!firstReaderTx.equals(secondReaderTx) || txStream.hasRemaining()) {
                        throw new AssertionError("Expected CardanoTransactionReader.decodeFirst + CardanoTransaction.decode(LongByteBuffer) parity");
                    }

                    LongByteBuffer mempoolStream = LongByteBuffer.wrap(concat(txWire, new byte[] {0x01}));
                    KeepRaw<CardanoTransaction> firstMempool = CardanoTransactionReader.decodeFirstMempool(
                        mempoolStream,
                        CardanoEra.CONWAY,
                        CardanoEra.CONWAY.getDecoderConfig()
                    );
                    if (!firstMempool.equals(decodedTx) || mempoolStream.getPosition() != txWire.length) {
                        throw new AssertionError("Expected decodeFirstMempool(LongByteBuffer) to consume exact tx bytes");
                    }

                    LongByteBuffer bodyStream = LongByteBuffer.wrap(concat(bodyWire, new byte[] {0x02}));
                    KeepRaw<CardanoTxBody> firstBody = CardanoTxBody.decodeFirstKeepRaw(bodyStream, CardanoEra.CONWAY);
                    if (!firstBody.getValue().equals(body) || bodyStream.getPosition() != bodyWire.length) {
                        throw new AssertionError("Expected CardanoTxBody.decodeFirstKeepRaw(LongByteBuffer)");
                    }

                    LongByteBuffer witStream = LongByteBuffer.wrap(concat(witWire, witWire));
                    CardanoWitnessSet wit1 = CardanoWitnessSet.decodeFirst(witStream, CardanoEra.CONWAY);
                    CardanoWitnessSet wit2 = CardanoWitnessSet.decode(witStream, CardanoEra.CONWAY, CardanoEra.CONWAY.getDecoderConfig());
                    if (!wit1.equals(wit2) || witStream.hasRemaining()) {
                        throw new AssertionError("Expected CardanoWitnessSet.decodeFirst/decode(LongByteBuffer)");
                    }

                    CborOrderedMap<String, Long> ebRefs = CborOrderedMap.ofNonEmpty(
                        List.of(new kotlin.Pair<>("11".repeat(32), 512L))
                    );
                    byte[] ebRefsWire = EbReferencesAnnouncement.encodeEbReferences(ebRefs);
                    LongByteBuffer ebStream = LongByteBuffer.wrap(concat(ebRefsWire, ebRefsWire));
                    CborOrderedMap<String, Long> eb1 = EbReferencesAnnouncement.decodeFirstEbReferences(ebStream);
                    CborOrderedMap<String, Long> eb2 = EbReferencesAnnouncement.decodeEbReferences(
                        ebStream,
                        CardanoEra.DIJKSTRA.getDecoderConfig()
                    );
                    if (!ebRefs.equals(eb1) || !ebRefs.equals(eb2) || ebStream.hasRemaining()) {
                        throw new AssertionError("Expected EbReferencesAnnouncement LongByteBuffer round-trip");
                    }

                    CborArray dijkstraBlockTxTuple = new CborArray(List.of(
                        new CborMap(txBodyEntries),
                        new CborMap(),
                        new CborSimpleValue(CborSimpleValueType.NULL),
                        new CborSimpleValue(true)
                    ), null, false);
                    byte[] dBlockTxWire = Cbor.DEFAULT.encodeToByteArray(dijkstraBlockTxTuple);
                    LongByteBuffer dBlockTxStream = LongByteBuffer.wrap(concat(dBlockTxWire, dBlockTxWire));
                    KeepRaw<DijkstraTransaction> dt1 = DijkstraTransaction.decodeFirstBlockTransaction(dBlockTxStream);
                    KeepRaw<DijkstraTransaction> dt2 = DijkstraTransaction.decodeBlockTransaction(
                        dBlockTxStream,
                        CardanoEra.DIJKSTRA.getDecoderConfig()
                    );
                    if (!dt1.equals(dt2) || dBlockTxStream.hasRemaining()) {
                        throw new AssertionError("Expected DijkstraTransaction.decodeFirstBlockTransaction/decodeBlockTransaction");
                    }

                    CborArray dijkstraMempoolTxTuple = new CborArray(List.of(
                        new CborMap(txBodyEntries),
                        new CborMap(),
                        new CborSimpleValue(CborSimpleValueType.NULL)
                    ), null, false);
                    byte[] dMemTxWire = Cbor.DEFAULT.encodeToByteArray(dijkstraMempoolTxTuple);
                    LongByteBuffer dMemTxStream = LongByteBuffer.wrap(concat(dMemTxWire, dMemTxWire));
                    KeepRaw<DijkstraTransaction> dm1 = DijkstraTransaction.decodeFirstMempoolTransaction(dMemTxStream);
                    KeepRaw<DijkstraTransaction> dm2 = DijkstraTransaction.decodeMempoolTransaction(
                        dMemTxStream,
                        CardanoEra.DIJKSTRA.getDecoderConfig()
                    );
                    if (!dm1.equals(dm2) || dMemTxStream.hasRemaining()) {
                        throw new AssertionError("Expected DijkstraTransaction.decodeFirstMempoolTransaction/decodeMempoolTransaction");
                    }

                    CborArray dijkstraHeaderBody = new CborArray(List.of(
                        new CborInteger(1L),
                        new CborInteger(2L),
                        new CborByteString(LongByteBuffer.wrap(new byte[32])),
                        new CborByteString(LongByteBuffer.wrap(new byte[32])),
                        new CborByteString(LongByteBuffer.wrap(new byte[32])),
                        new CborArray(List.of(
                            new CborByteString(LongByteBuffer.wrap(new byte[64])),
                            new CborByteString(LongByteBuffer.wrap(new byte[80]))
                        ), null, false),
                        new CborInteger(128L),
                        new CborByteString(LongByteBuffer.wrap(new byte[32])),
                        new CborArray(List.of(
                            new CborByteString(LongByteBuffer.wrap(new byte[32])),
                            new CborInteger(1L),
                            new CborInteger(1L),
                            new CborByteString(LongByteBuffer.wrap(new byte[64]))
                        ), null, false),
                        new CborArray(List.of(new CborInteger(12L), new CborInteger(0L)), null, false),
                        new CborSimpleValue(false),
                        new EbReferencesAnnouncement(new byte[32], 256L).toDataItem()
                    ), null, false);
                    CborArray dijkstraHeader = new CborArray(List.of(
                        dijkstraHeaderBody,
                        new CborByteString(LongByteBuffer.wrap(new byte[448]))
                    ), null, false);
                    byte[] headerEnvWire = Cbor.DEFAULT.encodeToByteArray(new CborArray(List.of(
                        new CborInteger(7L),
                        KeepRaw.encodeTag24(Cbor.DEFAULT.encodeToByteArray(dijkstraHeader))
                    ), null, false));
                    LongByteBuffer headerStream = LongByteBuffer.wrap(concat(headerEnvWire, headerEnvWire));
                    MultiEraHeaderEnvelope h1 = MultiEraHeaderEnvelope.decodeFirst(headerStream);
                    MultiEraHeaderEnvelope h2 = MultiEraHeaderEnvelope.decode(headerStream, CardanoEra.DIJKSTRA.getDecoderConfig());
                    if (!h1.equals(h2) || headerStream.hasRemaining()) {
                        throw new AssertionError("Expected MultiEraHeaderEnvelope.decodeFirst/decode(LongByteBuffer)");
                    }

                    byte[] dijkstraBlockWire = Cbor.DEFAULT.encodeToByteArray(new CborArray(List.of(
                        dijkstraHeader,
                        new CborArray(List.of(
                            new CborArray(List.of(dijkstraBlockTxTuple), null, false),
                            new CborSimpleValue(CborSimpleValueType.NULL),
                            new CborSimpleValue(CborSimpleValueType.NULL)
                        ), null, false)
                    ), null, false));
                    LongByteBuffer blockStream = LongByteBuffer.wrap(concat(dijkstraBlockWire, dijkstraBlockWire));
                    KeepRaw<DijkstraBlock> db1 = DijkstraBlock.decodeFirst(blockStream);
                    KeepRaw<DijkstraBlock> db2 = DijkstraBlock.decode(blockStream, CardanoEra.DIJKSTRA.getDecoderConfig());
                    if (!db1.equals(db2) || blockStream.hasRemaining()) {
                        throw new AssertionError("Expected DijkstraBlock.decodeFirst/decode(LongByteBuffer)");
                    }
                    LongByteBuffer readerBlockStream = LongByteBuffer.wrap(concat(dijkstraBlockWire, new byte[] {0x00}));
                    List<CardanoTransaction> rbt = CardanoTransactionReader.decodeFirstBlockTransactions(
                        readerBlockStream,
                        CardanoEra.DIJKSTRA
                    );
                    if (rbt.size() != 1 || readerBlockStream.getPosition() != dijkstraBlockWire.length) {
                        throw new AssertionError("Expected CardanoTransactionReader.decodeFirstBlockTransactions(LongByteBuffer)");
                    }
                }

                private static byte[] concat(byte[] a, byte[] b) {
                    byte[] out = Arrays.copyOf(a, a.length + b.length);
                    System.arraycopy(b, 0, out, a.length, b.length);
                    return out;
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
            import technology.westberg.kotlinx.cbor.cardano.*
            import technology.westberg.kotlinx.cbor.cardano.ledger.*

            fun main() {
                val p = PlutusData.constrOf(8L, PlutusData.I(99L))
                val roundTrip = PlutusData.decode(p.encodeToByteArray(), CardanoEra.DIJKSTRA)
                check(p == roundTrip)
                val omap = CborOrderedMap.ofNonEmpty(listOf("b" to 1L, "a" to 2L))
                val omapBytes = omap.encodeToByteArray({ technology.westberg.kotlinx.cbor.model.CborTextString(it) }, { technology.westberg.kotlinx.cbor.model.CborInteger(it) })
                val decodedOmap = CardanoCbor.DIJKSTRA.decodeNonEmptyOrderedMap(
                    omapBytes,
                    { (it as technology.westberg.kotlinx.cbor.model.CborTextString).value },
                    { (it as technology.westberg.kotlinx.cbor.model.CborInteger).value.longValueExact() },
                )
                check(decodedOmap.toEntryList() == listOf("b" to 1L, "a" to 2L))
                check(CardanoEra.fromHfcBlockTag(8) == CardanoEra.DIJKSTRA)
                val maxInput = CardanoTxInput(ByteArray(32), 0xffff_ffffuL)
                check(CardanoTxInput.fromDataItem(maxInput.toDataItem()).indexU64 == 0xffff_ffffuL)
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
                val uMaxConstr = PlutusData.constrOf(ULong.MAX_VALUE, PlutusData.I(1L))
                val bigMaxConstr = PlutusData.Constr(java.math.BigInteger("18446744073709551615"), listOf(PlutusData.I(1L)))
                check(uMaxConstr == bigMaxConstr)
                check(uMaxConstr.withFields(PlutusData.I(2L)).bigIntegerAlternative == java.math.BigInteger("18446744073709551615"))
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
        val codeByteLength: Int = 0,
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
                    val thrown = ArrayList<String>()
                    var codeLen = 0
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
                                codeLen = input.readInt()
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
                            codeByteLength = codeLen,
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
    fun `published cardano jar exposes zero non-synthetic internal slice or hyphenated signatures and declares checked CborException`() {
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

        val checkedMethods =
            listOf(
                requireMethod("technology/westberg/kotlinx/cbor/cardano/CardanoCbor", "decodePlutusData", "([B)Ltechnology/westberg/kotlinx/cbor/cardano/PlutusData;"),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/CardanoCbor",
                    "encodeKeepRaw",
                    "(Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/CardanoCbor",
                    "encodeKeepRaw",
                    "(Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/KeepRaw",
                    "encode",
                    "()Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/KeepRaw",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/CborSet",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;Ltechnology/westberg/kotlinx/cbor/cardano/CborItemEncoder;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/CborOrderedMap",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;Ltechnology/westberg/kotlinx/cbor/cardano/CborItemEncoder;Ltechnology/westberg/kotlinx/cbor/cardano/CborItemEncoder;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/UnitInterval",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/NonNegativeInterval",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/PositiveInterval",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/PlutusData",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoNativeScript",
                    "encode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;",
                ),
                requireMethod("technology/westberg/kotlinx/cbor/cardano/CborItemDecoder", "decode", "(Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;)Ljava/lang/Object;"),
                requireMethod("technology/westberg/kotlinx/cbor/cardano/CborItemEncoder", "encode", "(Ljava/lang/Object;)Ltechnology/westberg/kotlinx/cbor/model/CborDataItem;"),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTransactionReader",
                    "decode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTransactionReader",
                    "decodeFirst",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTransactionReader",
                    "decodeBlockTransactions",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ljava/util/List;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTransactionReader",
                    "decodeFirstBlockTransactions",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ljava/util/List;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoTxBody",
                    "decodeKeepRaw",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoWitnessSet",
                    "decode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/ledger/CardanoWitnessSet;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/DijkstraTransaction",
                    "decodeBlockTransaction",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/DijkstraBlock",
                    "decode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/KeepRaw;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/MultiEraHeaderEnvelope",
                    "decode",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/ledger/MultiEraHeaderEnvelope;",
                ),
                requireMethod(
                    "technology/westberg/kotlinx/cbor/cardano/ledger/EbReferencesAnnouncement",
                    "decodeEbReferences",
                    "(Ltechnology/westberg/kotlinx/cbor/buffer/LongByteBuffer;)Ltechnology/westberg/kotlinx/cbor/cardano/CborOrderedMap;",
                ),
            )
        for (method in checkedMethods) {
            assertTrue(
                "technology/westberg/kotlinx/cbor/CborException" in method.exceptions,
                "Expected ${method.owner}.${method.name}${method.descriptor} to declare throws CborException, got ${method.exceptions}",
            )
        }

        // Guard JIT inlining & JVM 64 KiB method limits on CardanoStreamDecoders and CardanoByteSource
        val streamClasses =
            classesByName.values.filter {
                it.name == "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoStreamDecoders" ||
                    it.name.startsWith("technology/westberg/kotlinx/cbor/cardano/ledger/CardanoStreamDecoders$") ||
                    it.name == "technology/westberg/kotlinx/cbor/cardano/ledger/CardanoByteSource"
            }
        assertTrue(streamClasses.isNotEmpty(), "Expected CardanoStreamDecoders classes in published JAR")
        for (cls in streamClasses) {
            for (method in cls.methods) {
                assertTrue(
                    method.codeByteLength < 48_000,
                    "Method ${cls.name}.${method.name}${method.descriptor} exceeds 48,000 B bytecode budget: ${method.codeByteLength}",
                )
            }
        }
        val byteSourceCls = requireNotNull(classesByName["technology/westberg/kotlinx/cbor/cardano/ledger/CardanoStreamDecoders\$CardanoByteSource"])
        for (method in byteSourceCls.methods) {
            assertTrue(
                method.codeByteLength < 4_000,
                "Hot CardanoByteSource method ${method.name}${method.descriptor} exceeds 4,000 B budget: ${method.codeByteLength}",
            )
        }
    }

    companion object {
        private const val SUBPROCESS_TIMEOUT_SECONDS_PROPERTY = "kotlinx.cbor.subprocessTimeoutSeconds"
        private const val DEFAULT_SUBPROCESS_TIMEOUT_SECONDS = 60L
    }
}
