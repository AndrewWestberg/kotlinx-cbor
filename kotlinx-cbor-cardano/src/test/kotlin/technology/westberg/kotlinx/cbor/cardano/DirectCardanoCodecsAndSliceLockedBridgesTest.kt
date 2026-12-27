package technology.westberg.kotlinx.cbor.cardano

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoAuxiliaryData
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoMint
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoMultiAsset
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoProposalProcedure
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoRedeemer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoStreamDecoders
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransaction
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraBlock
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraSubTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraTransaction
import technology.westberg.kotlinx.cbor.cardano.ledger.EbReferencesAnnouncement
import technology.westberg.kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DirectCardanoCodecsAndSliceLockedBridgesTest {
    private val smartContractEras =
        listOf(
            CardanoEra.ALONZO,
            CardanoEra.BABBAGE,
            CardanoEra.CONWAY,
            CardanoEra.DIJKSTRA,
        )

    @Test
    fun `PlutusData toDataItem and KeepRaw of preserve 64-byte chunks 0x9f lists map order and duplicate keys across Alonzo through Dijkstra`() {
        val bytes148 = ByteArray(148) { idx -> (idx * 7 + 3).toByte() }
        val bigPositive = BigInteger.ONE.shiftLeft(560).add(BigInteger.valueOf(42L)) // >64-byte bignum magnitude
        val bigNegative = BigInteger.ONE.shiftLeft(560).negate()

        // Non-canonical map key order (2 before 1) plus duplicate map key (1 -> 10, 1 -> 20)
        val wireDatum =
            PlutusData.constrOf(
                0L,
                PlutusData.bytesOf(bytes148),
                PlutusData.listOf(PlutusData.I(100L), PlutusData.I(-99L)),
                PlutusData.mapOf(
                    PlutusData.I(2L) to PlutusData.I(5L),
                    PlutusData.I(1L) to PlutusData.I(10L),
                    PlutusData.I(1L) to PlutusData.I(20L),
                ),
                PlutusData.I(bigPositive),
                PlutusData.I(bigNegative),
                PlutusData.constrOf(1285L),
                PlutusData.constrOf(5000L, PlutusData.listOf()),
            )

        val directIndefBytes = wireDatum.encodeToByteArray()
        val directDefBytes = wireDatum.encodeToByteArray(indefiniteNonEmptyLists = false)

        // Verify LongByteBuffer two-pass writer matches ByteArray writer (both fresh allocation and shifted cursor)
        assertContentEquals(directIndefBytes, wireDatum.encode().toByteArray())
        assertContentEquals(directDefBytes, wireDatum.encode(null, indefiniteNonEmptyLists = false).toByteArray())
        val preallocated = LongByteBuffer.allocate((directIndefBytes.size + 4).toLong())
        preallocated.put(0xaa.toByte()).put(0xbb.toByte())
        wireDatum.encode(preallocated)
        preallocated.flip()
        preallocated.position(2L)
        assertContentEquals(directIndefBytes, preallocated.toByteArray())

        // Verify 148-byte bounded_bytes is encoded as 0x5f [64B][64B][20B] 0xff and Constr fields list uses 0x9f..0xff
        assertEquals(0xd8.toByte(), directIndefBytes[0])
        assertEquals(0x79.toByte(), directIndefBytes[1])
        assertEquals(0x9f.toByte(), directIndefBytes[2])
        assertEquals(0x5f.toByte(), directIndefBytes[3])
        assertEquals(0x58.toByte(), directIndefBytes[4])
        assertEquals(0x40.toByte(), directIndefBytes[5])

        for (era in smartContractEras) {
            val eraCodec = CardanoCbor.of(era)
            val dataItem = wireDatum.toDataItem()
            assertTrue(Cbor.isRawSliceLocked(dataItem))

            val encodedViaEra = eraCodec.encodeToByteArray(dataItem)
            assertContentEquals(directIndefBytes, encodedViaEra, "Framing mismatch in $era")

            val keepRawViaCodec = KeepRaw.of(wireDatum, era, PlutusData.CODEC)
            assertContentEquals(directIndefBytes, keepRawViaCodec.rawBytes(), "KeepRaw.of(CODEC) mismatch in $era")

            val keepRawViaLambda = KeepRaw.of(wireDatum, era) { it.toDataItem() }
            assertContentEquals(directIndefBytes, keepRawViaLambda.rawBytes(), "KeepRaw.of(toDataItem) mismatch in $era")

            val definiteItem = wireDatum.toDataItem(indefiniteNonEmptyLists = false)
            assertContentEquals(directDefBytes, eraCodec.encodeToByteArray(definiteItem))

            // PlutusData.decode accepts all encoded outputs without error and preserves exact structure
            assertEquals(wireDatum, PlutusData.decode(encodedViaEra, era))
            assertEquals(wireDatum, PlutusData.decode(keepRawViaCodec.rawBytes(), era))
            assertEquals(wireDatum, PlutusData.decode(directDefBytes, era))
        }
    }

    @Test
    fun `KeepRaw decodeFull and decodeTag24 preserve duplicate Plutus map keys across Alonzo through Dijkstra for CODEC and fromDataItem`() {
        val dupPlutusHex = "d8799fa2010a0114ff"
        val dupPlutusBytes = dupPlutusHex.hexToByteArray()
        val tag24Bytes = Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24(dupPlutusBytes))
        val expectedPairs =
            listOf(
                PlutusData.I(1L) to PlutusData.I(10L),
                PlutusData.I(1L) to PlutusData.I(20L),
            )

        for (era in smartContractEras) {
            val codecForEra = PlutusData.codecFor(era)
            val cborForEra = CardanoCbor.of(era)

            // 1. KeepRaw.decodeFull & decodeFirst with PlutusData.CODEC / codecFor(era)
            val fullCodec = KeepRaw.decodeFull(dupPlutusBytes, era, PlutusData.CODEC)
            assertContentEquals(dupPlutusBytes, fullCodec.rawBytes())
            assertEquals(expectedPairs, ((fullCodec.value as PlutusData.Constr).fields[0] as PlutusData.Map).entries)

            val bufFullCodec = KeepRaw.decodeFull(LongByteBuffer.wrap(dupPlutusBytes), era, codecForEra)
            assertEquals(fullCodec.value, bufFullCodec.value)

            val streamPair = dupPlutusBytes + byteArrayOf(0x00)
            val firstBuf = LongByteBuffer.wrap(streamPair)
            val firstCodec = KeepRaw.decodeFirst(firstBuf, era, PlutusData.CODEC)
            assertEquals(dupPlutusBytes.size.toLong(), firstBuf.position())
            assertEquals(fullCodec.value, firstCodec.value)

            // 2. KeepRaw.decodeFull & decodeFirst with PlutusData::fromDataItem
            val fullAst = KeepRaw.decodeFull(dupPlutusBytes, era) { PlutusData.fromDataItem(it, era) }
            assertContentEquals(dupPlutusBytes, fullAst.rawBytes())
            assertEquals(fullCodec.value, fullAst.value)

            val bufFullAst = KeepRaw.decodeFull(LongByteBuffer.wrap(dupPlutusBytes), era) { PlutusData.fromDataItem(it, era) }
            assertEquals(fullCodec.value, bufFullAst.value)

            // 3. KeepRaw.decodeTag24 & decodeFirstTag24 & decodeEmbeddedTag24 with CODEC and fromDataItem
            val tag24Codec = KeepRaw.decodeTag24(tag24Bytes, era, PlutusData.CODEC)
            assertContentEquals(dupPlutusBytes, tag24Codec.rawBytes())
            assertEquals(fullCodec.value, tag24Codec.value)

            val tag24Ast = KeepRaw.decodeTag24(tag24Bytes, era) { PlutusData.fromDataItem(it, era) }
            assertContentEquals(dupPlutusBytes, tag24Ast.rawBytes())
            assertEquals(fullCodec.value, tag24Ast.value)

            val tag24Stream = LongByteBuffer.wrap(tag24Bytes + byteArrayOf(0x01))
            val firstTag24Codec = KeepRaw.decodeFirstTag24(tag24Stream, era, codecForEra)
            assertEquals(tag24Bytes.size.toLong(), tag24Stream.position())
            assertEquals(fullCodec.value, firstTag24Codec.value)

            val embeddedItem = Cbor.decodeFull(tag24Bytes)
            val embeddedCodec = KeepRaw.decodeEmbeddedTag24(embeddedItem, era, PlutusData.CODEC)
            val embeddedAst = KeepRaw.decodeEmbeddedTag24(embeddedItem, era) { PlutusData.fromDataItem(it, era) }
            assertEquals(fullCodec.value, embeddedCodec.value)
            assertEquals(fullCodec.value, embeddedAst.value)

            // 4. CardanoCbor.of(era) and PlutusData.decodeKeepRaw / decodeTag24 helpers
            assertEquals(fullCodec.value, cborForEra.decodeKeepRaw(dupPlutusBytes, PlutusData.CODEC).value)
            assertEquals(fullCodec.value, cborForEra.decodeKeepRaw(dupPlutusBytes) { PlutusData.fromDataItem(it, era) }.value)
            assertEquals(fullCodec.value, cborForEra.decodeTag24(tag24Bytes, PlutusData.CODEC).value)
            assertEquals(fullCodec.value, cborForEra.decodeTag24(tag24Bytes) { PlutusData.fromDataItem(it, era) }.value)

            val plutusRaw = PlutusData.decodeKeepRaw(dupPlutusBytes, era)
            val plutusTag24 = PlutusData.decodeTag24(tag24Bytes, era)
            assertContentEquals(dupPlutusBytes, plutusRaw.rawBytes())
            assertContentEquals(dupPlutusBytes, plutusTag24.rawBytes())
            assertEquals(fullCodec.value, plutusRaw.value)
            assertEquals(fullCodec.value, plutusTag24.value)
        }
    }

    @Test
    fun `non-Plutus Conway and Dijkstra decoders reject duplicate map keys while permitting nested duplicate Plutus keys`() {
        for (era in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            // Arbitrary non-Plutus map with duplicate key 1: {1: 10, 1: 20}
            val dupMapBytes = "a2010a0114".hexToByteArray()
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(dupMapBytes, era) { (it as CborMap).size }
            }
            assertFailsWith<CborException> {
                CardanoCbor.of(era).decodeKeepRaw(dupMapBytes) { it }
            }

            // Duplicate keys in Conway/Dijkstra transaction_output map must fail even via era-defaulted KeepRaw.decodeFull
            val addrHex = "00" + "11".repeat(56)
            val dupTxOutHex = "a3" + "005839$addrHex" + "011a000f4240" + "011a000f4240"
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(dupTxOutHex.hexToByteArray(), era) { CardanoTxOutput.fromDataItem(it, era) }
            }

            // Duplicate keys in Conway/Dijkstra transaction_body map must fail
            val inputHex = "825820" + "22".repeat(32) + "00"
            val txOutHex = "a2" + "005839$addrHex" + "011a000f4240"
            val dupTxBodyHex =
                "a4" +
                    "00d9010281$inputHex" +
                    "0181$txOutHex" +
                    "021a00030d40" +
                    "021a00030d41"
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(dupTxBodyHex.hexToByteArray(), era) { CardanoTxBody.fromDataItem(it, era) }
            }

            // Duplicate keys in witness_set map must fail
            val dupWitnessHex = "a200d901028000d9010280"
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(dupWitnessHex.hexToByteArray(), era) { CardanoWitnessSet.fromDataItem(it, era) }
            }

            // Duplicate keys in redeemers map must fail
            val dupRedeemersHex = "a282000082008201018200008200820101"
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(dupRedeemersHex.hexToByteArray(), era) { CardanoRedeemer.decodeRedeemers(it, era) }
            }

            // Duplicate keys in Tag 259 auxiliary_data map must fail
            val dupAuxHex = "d90103a200a000a0"
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(dupAuxHex.hexToByteArray(), era) { CardanoAuxiliaryData.fromDataItem(it, era) }
            }

            // Valid transaction_output with inline Tag 24 datum containing duplicate Plutus map keys MUST succeed!
            val inlineDupDatumTag24Hex = Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24("d8799fa2010a0114ff".hexToByteArray())).toHexString()
            val validTxOutWithDupDatumHex =
                "a3" +
                    "005839$addrHex" +
                    "011a000f4240" +
                    "028201$inlineDupDatumTag24Hex"
            val decodedOut =
                KeepRaw.decodeFull(validTxOutWithDupDatumHex.hexToByteArray(), era) {
                    CardanoTxOutput.fromDataItem(it, era)
                }
            val inlineDatum = (decodedOut.value.datumOption as DatumOption.Inline).data.value as PlutusData.Constr
            assertEquals(2, (inlineDatum.fields[0] as PlutusData.Map).entries.size)
        }

        // Duplicate keys in Dijkstra sub_transaction_body must also fail
        val dupSubBodyHex =
            "a4" +
                "00d9010281825820" + "33".repeat(32) + "00" +
                "0180" +
                "0407" +
                "0407"
        assertFailsWith<CborException> {
            KeepRaw.decodeFull(dupSubBodyHex.hexToByteArray(), CardanoEra.DIJKSTRA) {
                DijkstraSubTxBody.fromDataItem(it)
            }
        }
    }

    @Test
    fun `mutating PlutusData toDataItem unlocks only mutated ancestor path without aliasing separate callers`() {
        val rawChunkedBytes = ByteArray(100) { (it + 1).toByte() }
        val plutus =
            PlutusData.listOf(
                PlutusData.bytesOf(rawChunkedBytes),
                PlutusData.mapOf(
                    PlutusData.I(2L) to PlutusData.I(10L),
                    PlutusData.I(1L) to PlutusData.I(20L),
                ),
            )
        val originalWire = plutus.encodeToByteArray()

        val itemA = plutus.toDataItem() as CborArray
        val itemB = plutus.toDataItem() as CborArray
        assertTrue(itemA.isRawSliceLocked)
        assertTrue(itemB.isRawSliceLocked)

        // Mutate nested map at itemA[1]: unlocks itemA[1] and itemA, while itemA[0] (100-byte chunked Bytes) stays locked!
        val nestedMap = itemA[1] as CborMap
        nestedMap[CborInteger(3)] = CborInteger(30)
        assertFalse(nestedMap.isRawSliceLocked)
        assertFalse(itemA.isRawSliceLocked)
        assertTrue(itemA[0].isRawSliceLocked)

        val encodedMutated = CardanoCbor.DIJKSTRA.encodeToByteArray(itemA)
        val expectedUntouchedChunkedPrefix = PlutusData.bytesOf(rawChunkedBytes).encodeToByteArray()
        // Outer indefinite Plutus list 0x9f ... 0xff is preserved even after mutating nested child, followed immediately by untouched 64+36 chunked byte string!
        assertEquals(0x9f.toByte(), encodedMutated[0])
        assertEquals(0xff.toByte(), encodedMutated.last())
        assertContentEquals(
            expectedUntouchedChunkedPrefix,
            encodedMutated.copyOfRange(1, 1 + expectedUntouchedChunkedPrefix.size),
        )

        // Separate caller itemB is completely unaffected
        assertTrue(itemB.isRawSliceLocked)
        assertContentEquals(originalWire, CardanoCbor.DIJKSTRA.encodeToByteArray(itemB))
    }

    @Test
    fun `CardanoNativeScript direct codecs handle all variants era gating defensive copies and depth 10772 without StackOverflowError`(): Unit =
        runBlocking {
            val rawKeyHash = ByteArray(28) { (it + 10).toByte() }
            val rawCredKey = ByteArray(28) { (it + 40).toByte() }
            val rawCredScript = ByteArray(28) { (it + 70).toByte() }

            val pubKey = CardanoNativeScript.PubKey(rawKeyHash)
            val credKey = CardanoCredential.KeyHash(rawCredKey)
            val credScript = CardanoCredential.ScriptHash(rawCredScript)

            // Verify public hash accessors still return defensive copies
            pubKey.keyHash()[0] = 0x7f
            credKey.hash()[0] = 0x7f
            credScript.hash()[0] = 0x7f
            assertEquals(10.toByte(), pubKey.keyHash()[0])
            assertEquals(40.toByte(), credKey.hash()[0])
            assertEquals(70.toByte(), credScript.hash()[0])

            val allVariants =
                CardanoNativeScript.All(
                    listOf(
                        pubKey,
                        CardanoNativeScript.AnyScript(
                            listOf(
                                CardanoNativeScript.InvalidBefore(0uL),
                                CardanoNativeScript.InvalidHereafter(ULong.MAX_VALUE),
                            ),
                        ),
                        CardanoNativeScript.NOfK(
                            requiredCount = -3L,
                            scripts =
                                listOf(
                                    CardanoNativeScript.RequireGuard(credKey),
                                    CardanoNativeScript.RequireGuard(credScript),
                                ),
                        ),
                    ),
                )

            val wireBytes = allVariants.encodeToByteArray()
            assertContentEquals(wireBytes, allVariants.encode().toByteArray())

            val genBlocking = CborGenerator(CardanoEra.DIJKSTRA.encoderConfig)
            allVariants.writeToBlocking(genBlocking)
            genBlocking.close()
            assertContentEquals(wireBytes, genBlocking.toByteArray())

            val genSuspend = CborGenerator(CardanoEra.DIJKSTRA.encoderConfig)
            allVariants.writeTo(genSuspend)
            genSuspend.close()
            assertContentEquals(wireBytes, genSuspend.toByteArray())

            val dataItem = allVariants.toDataItem()
            assertTrue(Cbor.isRawSliceLocked(dataItem))
            assertContentEquals(wireBytes, CardanoCbor.DIJKSTRA.encodeToByteArray(dataItem))

            // Decode via ByteArray, LongByteBuffer, KeepRaw, CborParser (blocking & suspend), and CODEC
            assertEquals(allVariants, CardanoNativeScript.decode(wireBytes, CardanoEra.DIJKSTRA))
            assertEquals(allVariants, CardanoNativeScript.decode(LongByteBuffer.wrap(wireBytes), CardanoEra.DIJKSTRA))

            val streamBuf = LongByteBuffer.wrap(wireBytes + byteArrayOf(0x01))
            assertEquals(allVariants, CardanoNativeScript.decodeFirst(streamBuf, CardanoEra.DIJKSTRA))
            assertEquals(wireBytes.size.toLong(), streamBuf.position())

            val rawDecoded = CardanoNativeScript.decodeKeepRaw(wireBytes, CardanoEra.DIJKSTRA)
            assertContentEquals(wireBytes, rawDecoded.rawBytes())
            assertEquals(allVariants, rawDecoded.value)

            CborParser.fromBytes(wireBytes, CardanoEra.DIJKSTRA.decoderConfig).use { suspendParser ->
                assertEquals(allVariants, CardanoNativeScript.readFrom(suspendParser, CardanoEra.DIJKSTRA))
            }

            // RequireGuard (tag 6) must be rejected prior to Dijkstra
            assertFailsWith<CborException> {
                CardanoNativeScript.decode(wireBytes, CardanoEra.CONWAY)
            }
            assertFailsWith<CborException> {
                KeepRaw.decodeFull(wireBytes, CardanoEra.CONWAY, CardanoNativeScript.CODEC)
            }

            // Depth-10,772 Preprod nested native script chain (exceeds default JVM call stack if recursive)
            val deepDepth = 10_772
            var deepScript: CardanoNativeScript = CardanoNativeScript.PubKey(rawKeyHash)
            repeat(deepDepth) { idx ->
                deepScript =
                    if ((idx and 1) == 0) {
                        CardanoNativeScript.All(listOf(deepScript))
                    } else {
                        CardanoNativeScript.AnyScript(listOf(deepScript))
                    }
            }

            val deepBytes = deepScript.encodeToByteArray()
            // Each single-child All/AnyScript adds 3 bytes (82 01/02 81), plus 32 bytes for leaf PubKey
            assertEquals(deepDepth * 3 + 32, deepBytes.size)
            assertContentEquals(deepBytes, deepScript.encode().toByteArray())
            assertContentEquals(deepBytes, CardanoCbor.CONWAY.encodeToByteArray(deepScript.toDataItem()))

            val decodedDeep = CardanoNativeScript.decode(deepBytes, CardanoEra.CONWAY)
            assertEquals(deepScript, decodedDeep)

            // Explicit maxNestingDepth / streamConstraints bound must reject depth-10,772 payloads
            val boundedConfig =
                CardanoEra.CONWAY.decoderConfig.copy(
                    maxNestingDepth = 500,
                    streamConstraints = CborStreamConstraints(maxNestingDepth = 500),
                )
            assertFailsWith<CborException> {
                CardanoNativeScript.decode(deepBytes, boundedConfig, CardanoEra.CONWAY)
            }
        }

    @Test
    fun `KeepRaw writeToBlocking writeTo and equals skip child AST allocation reflection and lazy rawFields decoding`(): Unit =
        runBlocking {
            val nonCanonicalHex = "9f1805a2020a0114ff"
            val nonCanonicalBytes = nonCanonicalHex.hexToByteArray()
            val rawItem = KeepRaw.decodeFull(nonCanonicalBytes, CardanoEra.SHELLEY) { it }

            // Blocking and suspending CborGenerator emission inside a canonical parent map
            val genBlock = CborGenerator(CardanoEra.DIJKSTRA.encoderConfig)
            genBlock.writeStartMapBlocking(1)
            genBlock.writeIntBlocking(0)
            rawItem.writeToBlocking(genBlock)
            genBlock.writeEndMapBlocking()
            genBlock.close()
            assertEquals("a100$nonCanonicalHex", genBlock.toByteArray().toHexString())

            val genSusp = CborGenerator(CardanoEra.DIJKSTRA.encoderConfig)
            genSusp.writeStartMap(1)
            genSusp.writeInt(0)
            rawItem.writeTo(genSusp)
            genSusp.writeEndMap()
            genSusp.close()
            assertEquals("a100$nonCanonicalHex", genSusp.toByteArray().toHexString())

            // KeepRaw<CardanoTxBody>.equals with CompactIntLazyRawFieldsMap (ByteArray decode)
            // and LazyDetachedRawFieldsMap (AST decode from detached slice)
            val txIn = CardanoTxInput(ByteArray(32) { 0x11 }, 0uL)
            val txOutItem: CborDataItem =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborByteString(ByteArray(29) { 0x61 }),
                        CborInteger(1) to CborInteger(2_000_000L),
                    ),
                )
            val txBodyMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf<CborDataItem>(txIn.toDataItem()), tag = CborTag(258uL)),
                        CborInteger(1) to CborArray(mutableListOf(txOutItem)),
                        CborInteger(2) to CborInteger(200_000L),
                        CborInteger(7) to CborByteString(ByteArray(32) { 0x55 }),
                    ),
                )
            val txBodyBytes = CardanoCbor.CONWAY.encodeToByteArray(txBodyMap)

            val krCompact1 = CardanoTxBody.decodeKeepRaw(txBodyBytes, CardanoEra.CONWAY)
            val krCompact2 = CardanoTxBody.decodeKeepRaw(txBodyBytes.copyOf(), CardanoEra.CONWAY)
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krCompact1.value.rawFields))
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krCompact2.value.rawFields))

            assertEquals(krCompact1, krCompact2)
            assertEquals(krCompact1.hashCode(), krCompact2.hashCode())
            // Neither lazy rawFields map decoded any CborDataItem entries during KeepRaw.equals or hashCode!
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krCompact1.value.rawFields))
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krCompact2.value.rawFields))

            // Compare LazyDetachedRawFieldsMap (triggered when rawFields contains a 64-bit integer key > Int.MAX_VALUE)
            val longKey = 1L shl 40
            val txBodyLongKeyMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf<CborDataItem>(txIn.toDataItem())),
                        CborInteger(1) to CborArray(mutableListOf(txOutItem)),
                        CborInteger(2) to CborInteger(200_000L),
                        CborInteger(longKey) to CborByteString(ByteArray(32) { 0x77 }),
                    ),
                )
            val txBodyLongKeyBytes = CardanoCbor.BABBAGE.encodeToByteArray(txBodyLongKeyMap)
            val krDetached1 = CardanoTxBody.decodeKeepRaw(txBodyLongKeyBytes, CardanoEra.BABBAGE)
            val krDetached2 = CardanoTxBody.decodeKeepRaw(txBodyLongKeyBytes.copyOf(), CardanoEra.BABBAGE)

            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krDetached1.value.rawFields))
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krDetached2.value.rawFields))
            assertEquals(krDetached1, krDetached2)
            assertEquals(krDetached1.hashCode(), krDetached2.hashCode())
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krDetached1.value.rawFields))
            assertTrue(CardanoStreamDecoders.isRawFieldsUnmaterialized(krDetached2.value.rawFields))

            // Verify non-equal rawFields is detected accurately
            val txBodyMapDiff =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf<CborDataItem>(txIn.toDataItem()), tag = CborTag(258uL)),
                        CborInteger(1) to CborArray(mutableListOf(txOutItem)),
                        CborInteger(2) to CborInteger(200_000L),
                        CborInteger(7) to CborByteString(ByteArray(32) { 0x66 }),
                    ),
                )
            val krCompactDiff = CardanoTxBody.decodeKeepRaw(CardanoCbor.CONWAY.encodeToByteArray(txBodyMapDiff), CardanoEra.CONWAY)
            assertNotEquals(krCompact1, krCompactDiff)

            // Verify primitive arrays use contentEquals while custom classes use ClassValue<Boolean> custom-equals dispatch
            class IdentityBox(
                val id: Int,
            )

            class OtherIdentityBox(
                val id: Int,
            )

            data class ValueBox(
                val id: Int,
            )

            val rawBytesWrapper1 = KeepRaw.unsafeFromRawBytes(byteArrayOf(1, 2), byteArrayOf(0x42, 1, 2))
            val rawBytesWrapper2 = KeepRaw.unsafeFromRawBytes(byteArrayOf(1, 2), byteArrayOf(0x42, 1, 2))
            assertEquals(rawBytesWrapper1, rawBytesWrapper2)
            val boxA = IdentityBox(7)
            val boxB = IdentityBox(7)
            assertEquals(
                KeepRaw.unsafeFromRawBytes(boxA, byteArrayOf(0x07)),
                KeepRaw.unsafeFromRawBytes(boxB, byteArrayOf(0x07)),
            )
            assertNotEquals<Any>(
                KeepRaw.unsafeFromRawBytes(boxA, byteArrayOf(0x07)),
                KeepRaw.unsafeFromRawBytes(OtherIdentityBox(7), byteArrayOf(0x07)),
            )
            assertNotEquals(
                KeepRaw.unsafeFromRawBytes(ValueBox(1), byteArrayOf(0x07)),
                KeepRaw.unsafeFromRawBytes(ValueBox(2), byteArrayOf(0x07)),
            )
            assertEquals(
                KeepRaw.unsafeFromRawBytes(ValueBox(1), byteArrayOf(0x07)),
                KeepRaw.unsafeFromRawBytes(ValueBox(1), byteArrayOf(0x07)),
            )
        }

    @Test
    fun `CardanoNativeScript encode and ledger LongByteBuffer decoders enforce slice limits and checked CborException cursor bounds`() {
        val script =
            CardanoNativeScript.All(
                listOf(
                    CardanoNativeScript.PubKey(ByteArray(28) { 0x11 }),
                    CardanoNativeScript.RequireGuard(CardanoCredential.KeyHash(ByteArray(28) { 0x22 })),
                ),
            )
        val scriptBytes = script.encodeToByteArray()
        val sentinel = 0x5c.toByte()

        // Bounded slice fit inside [2, 2 + scriptBytes.size) on larger backing array
        val backingOk = ByteArray(2 + scriptBytes.size + 4) { sentinel }
        val bufOk =
            LongByteBuffer.wrap(backingOk).apply {
                position(2L)
                limit((2 + scriptBytes.size).toLong())
            }
        script.encode(bufOk)
        assertEquals((2 + scriptBytes.size).toLong(), bufOk.position)
        assertEquals((2 + scriptBytes.size).toLong(), bufOk.limit)
        assertContentEquals(ByteArray(2) { sentinel }, backingOk.copyOfRange(0, 2))
        assertContentEquals(scriptBytes, backingOk.copyOfRange(2, 2 + scriptBytes.size))
        assertContentEquals(ByteArray(4) { sentinel }, backingOk.copyOfRange(2 + scriptBytes.size, backingOk.size))

        // Overflow against limit (while capacity has plenty of extra bytes) throws CborException cleanly
        val backingTight = ByteArray(2 + scriptBytes.size + 4) { sentinel }
        val bufTight =
            LongByteBuffer.wrap(backingTight).apply {
                position(2L)
                limit((2 + scriptBytes.size - 1).toLong())
            }
        assertFailsWith<CborException> { script.encode(bufTight) }
        assertEquals(2L, bufTight.position)
        assertEquals((2 + scriptBytes.size - 1).toLong(), bufTight.limit)
        assertEquals(sentinel, backingTight[2 + scriptBytes.size - 1])

        assertFailsWith<UnsupportedOperationException> {
            script.encode(LongByteBuffer.allocate((scriptBytes.size + 4).toLong()).asReadOnly())
        }

        val sampleWire = byteArrayOf(0xa0.toByte(), 0x01, 0x02, 0x03)

        fun invalidStates(): List<Pair<String, LongByteBuffer>> =
            listOf(
                "position < 0" to LongByteBuffer.wrap(sampleWire.copyOf()).apply { position = -1L },
                "position > limit" to
                    LongByteBuffer.wrap(sampleWire.copyOf()).apply {
                        position = 3L
                        limit = 1L
                    },
                "limit > capacity" to LongByteBuffer.wrap(sampleWire.copyOf()).apply { limit = 5L },
                "capacity < 0" to
                    LongByteBuffer.wrap(sampleWire.copyOf()).apply {
                        capacity = -1L
                        position = 0L
                        limit = 0L
                    },
                "capacity > segmentSize" to LongByteBuffer.wrap(sampleWire.copyOf()).apply { capacity = 6L },
            )

        val ledgerOps: List<Pair<String, (LongByteBuffer) -> Any?>> =
            listOf(
                "CardanoNativeScript.encode" to { script.encode(it) },
                "CardanoMultiAsset.decode" to { CardanoMultiAsset.decode(it, CardanoEra.CONWAY) },
                "CardanoMint.decode" to { CardanoMint.decode(it, CardanoEra.CONWAY) },
                "CardanoProposalProcedure.decode" to { CardanoProposalProcedure.decode(it, CardanoEra.CONWAY) },
                "CardanoTransactionReader.decode" to { CardanoTransactionReader.decode(it, CardanoEra.CONWAY) },
                "CardanoTransactionReader.decodeFirst" to { CardanoTransactionReader.decodeFirst(it, CardanoEra.CONWAY) },
                "CardanoTransactionReader.decodeMempool" to { CardanoTransactionReader.decodeMempool(it, CardanoEra.DIJKSTRA) },
                "CardanoTransactionReader.decodeFirstMempool" to { CardanoTransactionReader.decodeFirstMempool(it, CardanoEra.DIJKSTRA) },
                "CardanoTransactionReader.decodeBlockTransactions" to { CardanoTransactionReader.decodeBlockTransactions(it, CardanoEra.CONWAY) },
                "CardanoTransactionReader.decodeFirstBlockTransactions" to { CardanoTransactionReader.decodeFirstBlockTransactions(it, CardanoEra.CONWAY) },
                "CardanoTransaction.decode" to { CardanoTransaction.decode(it, CardanoEra.CONWAY) },
                "CardanoTxBody.decodeKeepRaw" to { CardanoTxBody.decodeKeepRaw(it, CardanoEra.CONWAY) },
                "CardanoTxBody.decodeFirstKeepRaw" to { CardanoTxBody.decodeFirstKeepRaw(it, CardanoEra.CONWAY) },
                "CardanoWitnessSet.decode" to { CardanoWitnessSet.decode(it, CardanoEra.CONWAY) },
                "CardanoWitnessSet.decodeFirst" to { CardanoWitnessSet.decodeFirst(it, CardanoEra.CONWAY) },
                "DijkstraTransaction.decodeBlockTransaction" to { DijkstraTransaction.decodeBlockTransaction(it) },
                "DijkstraTransaction.decodeFirstBlockTransaction" to { DijkstraTransaction.decodeFirstBlockTransaction(it) },
                "DijkstraTransaction.decodeMempoolTransaction" to { DijkstraTransaction.decodeMempoolTransaction(it) },
                "DijkstraTransaction.decodeFirstMempoolTransaction" to { DijkstraTransaction.decodeFirstMempoolTransaction(it) },
                "DijkstraBlock.decode" to { DijkstraBlock.decode(it) },
                "DijkstraBlock.decodeFirst" to { DijkstraBlock.decodeFirst(it) },
                "MultiEraHeaderEnvelope.decode" to { MultiEraHeaderEnvelope.decode(it) },
                "MultiEraHeaderEnvelope.decodeFirst" to { MultiEraHeaderEnvelope.decodeFirst(it) },
                "EbReferencesAnnouncement.decodeEbReferences" to { EbReferencesAnnouncement.decodeEbReferences(it) },
                "EbReferencesAnnouncement.decodeFirstEbReferences" to { EbReferencesAnnouncement.decodeFirstEbReferences(it) },
            )

        for ((opName, op) in ledgerOps) {
            for ((stateName, buf) in invalidStates()) {
                val ex = assertFailsWith<CborException>("$opName [$stateName]") { op(buf) }
                assertTrue(ex.message!!.contains("LongByteBuffer"), "$opName [$stateName]: ${ex.message}")
            }
        }
    }

    @Test
    fun `CardanoMultiAsset and CardanoMint direct decode enforce Conway vs Dijkstra empty outer map rules`() {
        val emptyMapBytes = byteArrayOf(0xa0.toByte())

        val conwayMaFromBytes = CardanoMultiAsset.decode(emptyMapBytes, CardanoEra.CONWAY)
        val conwayMaBuf = LongByteBuffer.wrap(emptyMapBytes)
        val conwayMaFromBuf = CardanoMultiAsset.decode(conwayMaBuf, CardanoEra.CONWAY)
        assertEquals(emptyMap(), conwayMaFromBytes.policies)
        assertEquals(conwayMaFromBytes, conwayMaFromBuf)
        assertEquals(emptyMapBytes.size.toLong(), conwayMaBuf.position())

        val conwayMintFromBytes = CardanoMint.decode(emptyMapBytes, CardanoEra.CONWAY)
        val conwayMintBuf = LongByteBuffer.wrap(emptyMapBytes)
        val conwayMintFromBuf = CardanoMint.decode(conwayMintBuf, CardanoEra.CONWAY)
        assertEquals(emptyMap(), conwayMintFromBytes.policies)
        assertEquals(conwayMintFromBytes, conwayMintFromBuf)
        assertEquals(emptyMapBytes.size.toLong(), conwayMintBuf.position())

        assertFailsWith<CborException> { CardanoMultiAsset.decode(emptyMapBytes, CardanoEra.DIJKSTRA) }
        val dijkstraMaBuf = LongByteBuffer.wrap(emptyMapBytes)
        assertFailsWith<CborException> { CardanoMultiAsset.decode(dijkstraMaBuf, CardanoEra.DIJKSTRA) }
        assertEquals(0L, dijkstraMaBuf.position())

        assertFailsWith<CborException> { CardanoMint.decode(emptyMapBytes, CardanoEra.DIJKSTRA) }
        val dijkstraMintBuf = LongByteBuffer.wrap(emptyMapBytes)
        assertFailsWith<CborException> { CardanoMint.decode(dijkstraMintBuf, CardanoEra.DIJKSTRA) }
        assertEquals(0L, dijkstraMintBuf.position())
    }
}
