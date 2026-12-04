@file:OptIn(ExperimentalStdlibApi::class)

package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.AccountBalanceInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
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
import technology.westberg.kotlinx.cbor.cardano.ledger.LeiosCertificate
import technology.westberg.kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import technology.westberg.kotlinx.cbor.cardano.ledger.ShelleyFamilyHeaderBody
import technology.westberg.kotlinx.cbor.cardano.ledger.readerDecoderConfig
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.foreign.MemorySegment
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Modifier
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CardanoBufferStreamingAndGapsTest {
    @Test
    fun `All 8 ledger byte-decoding classes stream LongByteBuffer and decodeFirst with exact cursor and error rollback`(
        @TempDir tempDir: Path,
    ) {
        val fixtures = buildLedgerFixtures()

        // Test across heap wrap (with prefix + suffix and limit < capacity), allocated buffer, and MappedLongByteBuffer
        for (mode in listOf("heap", "allocated", "mapped")) {
            fun <T> runTwoItemStream(
                firstBytes: ByteArray,
                secondBytes: ByteArray,
                decodeFirstFn: (LongByteBuffer) -> T,
                decodeFullFn: (LongByteBuffer) -> T,
                decodeBytesFirstFn: (ByteArray) -> T,
                decodeBytesFullFn: (ByteArray) -> T,
            ) {
                val expected1 = decodeBytesFullFn(firstBytes)
                val expected2 = decodeBytesFullFn(secondBytes)
                val concatBytes = firstBytes + secondBytes
                assertEquals(expected1, decodeBytesFirstFn(concatBytes))
                // decodeFull on concatenated two-item ByteArray must reject trailing bytes
                assertFailsWith<CborException> { decodeBytesFullFn(concatBytes) }

                val prefix = byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte())
                val suffix = byteArrayOf(0xca.toByte(), 0xfe.toByte())
                val fullBacking = prefix + firstBytes + secondBytes + suffix
                val startPos = prefix.size.toLong()
                val streamLim = (prefix.size + firstBytes.size + secondBytes.size).toLong()

                when (mode) {
                    "heap" -> {
                        val buf =
                            LongByteBuffer.wrap(fullBacking).apply {
                                position(startPos)
                                limit(streamLim)
                            }
                        assertStreamPairAndRollback(buf, startPos, streamLim, firstBytes.size, expected1, expected2, decodeFirstFn, decodeFullFn)
                    }
                    "allocated" -> {
                        val buf = LongByteBuffer.allocate(fullBacking.size.toLong())
                        for (b in fullBacking) buf.put(b)
                        buf.position(startPos)
                        buf.limit(streamLim)
                        assertStreamPairAndRollback(buf, startPos, streamLim, firstBytes.size, expected1, expected2, decodeFirstFn, decodeFullFn)
                    }
                    "mapped" -> {
                        val path = Files.createTempFile(tempDir, "ledger-stream-", ".cbor")
                        Files.write(path, fullBacking)
                        LongByteBuffer.mapReadOnly(path).use { mapped ->
                            val buf = mapped.buffer
                            buf.position(startPos)
                            buf.limit(streamLim)
                            assertStreamPairAndRollback(buf, startPos, streamLim, firstBytes.size, expected1, expected2, decodeFirstFn, decodeFullFn)
                        }
                    }
                }
            }

            // 1. CardanoTransactionReader (decode, decodeMempool, decodeBlockTransactions)
            runTwoItemStream(
                fixtures.conwayTx1,
                fixtures.dijkstraBlockTx,
                { CardanoTransactionReader.decodeFirst(it) },
                { CardanoTransactionReader.decode(it) },
                { CardanoTransactionReader.decodeFirst(it) },
                { CardanoTransactionReader.decode(it) },
            )
            runTwoItemStream(
                fixtures.dijkstraMempoolTx3,
                fixtures.dijkstraMempoolTx4,
                { CardanoTransactionReader.decodeFirstMempool(it, CardanoEra.DIJKSTRA) },
                { CardanoTransactionReader.decodeMempool(it, CardanoEra.DIJKSTRA) },
                { CardanoTransactionReader.decodeFirstMempool(it, CardanoEra.DIJKSTRA) },
                { CardanoTransactionReader.decodeMempool(it, CardanoEra.DIJKSTRA) },
            )
            runTwoItemStream(
                fixtures.conwayHfcBlock,
                fixtures.dijkstraHfcBlock,
                { CardanoTransactionReader.decodeFirstBlockTransactions(it) },
                { CardanoTransactionReader.decodeBlockTransactions(it) },
                { CardanoTransactionReader.decodeFirstBlockTransactions(it) },
                { CardanoTransactionReader.decodeBlockTransactions(it) },
            )

            // 2. CardanoTransaction
            runTwoItemStream(
                fixtures.conwayTx1,
                fixtures.conwayTx2,
                { CardanoTransaction.decodeFirst(it, CardanoEra.CONWAY) },
                { CardanoTransaction.decode(it, CardanoEra.CONWAY) },
                { CardanoTransaction.decodeFirst(it, CardanoEra.CONWAY) },
                { CardanoTransaction.decode(it, CardanoEra.CONWAY) },
            )

            // 3. CardanoTxBody
            runTwoItemStream(
                fixtures.conwayBodyBytes,
                fixtures.dijkstraBodyBytes,
                { CardanoTxBody.decodeFirstKeepRaw(it, CardanoEra.DIJKSTRA) },
                { CardanoTxBody.decodeKeepRaw(it, CardanoEra.DIJKSTRA) },
                { CardanoTxBody.decodeFirstKeepRaw(it, CardanoEra.DIJKSTRA) },
                { CardanoTxBody.decodeKeepRaw(it, CardanoEra.DIJKSTRA) },
            )
            runTwoItemStream(
                fixtures.byronBodyBytes,
                fixtures.byronBodyBytes,
                { CardanoTxBody.decodeFirstKeepRaw(it, CardanoEra.BYRON) },
                { CardanoTxBody.decodeKeepRaw(it, CardanoEra.BYRON) },
                { CardanoTxBody.decodeFirstKeepRaw(it, CardanoEra.BYRON) },
                { CardanoTxBody.decodeKeepRaw(it, CardanoEra.BYRON) },
            )

            // 4. CardanoWitnessSet
            runTwoItemStream(
                fixtures.conwayWitnessBytes,
                fixtures.dijkstraWitnessBytes,
                { CardanoWitnessSet.decodeFirst(it, CardanoEra.DIJKSTRA) },
                { CardanoWitnessSet.decode(it, CardanoEra.DIJKSTRA) },
                { CardanoWitnessSet.decodeFirst(it, CardanoEra.DIJKSTRA) },
                { CardanoWitnessSet.decode(it, CardanoEra.DIJKSTRA) },
            )

            // 5. DijkstraTransaction (block & mempool)
            runTwoItemStream(
                fixtures.dijkstraBlockTx,
                fixtures.dijkstraBlockTxInvalid,
                { DijkstraTransaction.decodeFirstBlockTransaction(it) },
                { DijkstraTransaction.decodeBlockTransaction(it) },
                { DijkstraTransaction.decodeFirstBlockTransaction(it) },
                { DijkstraTransaction.decodeBlockTransaction(it) },
            )
            runTwoItemStream(
                fixtures.dijkstraMempoolTx3,
                fixtures.dijkstraMempoolTx4,
                { DijkstraTransaction.decodeFirstMempoolTransaction(it) },
                { DijkstraTransaction.decodeMempoolTransaction(it) },
                { DijkstraTransaction.decodeFirstMempoolTransaction(it) },
                { DijkstraTransaction.decodeMempoolTransaction(it) },
            )

            // 6. DijkstraBlock
            runTwoItemStream(
                fixtures.dijkstraRawBlock,
                fixtures.dijkstraHfcBlock,
                { DijkstraBlock.decodeFirst(it) },
                { DijkstraBlock.decode(it) },
                { DijkstraBlock.decodeFirst(it) },
                { DijkstraBlock.decode(it) },
            )

            // 7. MultiEraHeaderEnvelope (Byron + Conway + Dijkstra with EbReferencesAnnouncement)
            runTwoItemStream(
                fixtures.byronHeaderEnvelope,
                fixtures.dijkstraHeaderEnvelope,
                { MultiEraHeaderEnvelope.decodeFirst(it) },
                { MultiEraHeaderEnvelope.decode(it) },
                { MultiEraHeaderEnvelope.decodeFirst(it) },
                { MultiEraHeaderEnvelope.decode(it) },
            )

            // 8. EbReferencesAnnouncement.decodeEbReferences / decodeFirstEbReferences
            runTwoItemStream(
                fixtures.ebReferences1,
                fixtures.ebReferences2,
                { EbReferencesAnnouncement.decodeFirstEbReferences(it) },
                { EbReferencesAnnouncement.decodeEbReferences(it) },
                { EbReferencesAnnouncement.decodeFirstEbReferences(it) },
                { EbReferencesAnnouncement.decodeEbReferences(it) },
            )
        }
    }

    @Test
    fun `Closing MappedLongByteBuffer never invalidates KeepRaw slices or lazy rawFields on decoded ledger models`(
        @TempDir tempDir: Path,
    ) {
        val fixtures = buildLedgerFixtures()
        val streamFile = tempDir.resolve("mapped-detachment.cbor")
        Files.write(
            streamFile,
            fixtures.dijkstraHfcBlock +
                fixtures.conwayHfcBlock +
                fixtures.dijkstraBodyBytes +
                fixtures.dijkstraHeaderEnvelope,
        )

        val decodedDijkstraBlock: KeepRaw<DijkstraBlock>
        val decodedConwayTxs: List<CardanoTransaction>
        val decodedDijkstraBody: KeepRaw<CardanoTxBody>
        val decodedHeaderEnv: MultiEraHeaderEnvelope

        LongByteBuffer.mapReadOnly(streamFile).use { mapped ->
            val buf = mapped.buffer
            decodedDijkstraBlock = DijkstraBlock.decodeFirst(buf)
            decodedConwayTxs = CardanoTransactionReader.decodeFirstBlockTransactions(buf)
            decodedDijkstraBody = CardanoTxBody.decodeFirstKeepRaw(buf, CardanoEra.DIJKSTRA)
            decodedHeaderEnv = MultiEraHeaderEnvelope.decode(buf)
            assertFalse(buf.hasRemaining())
        }

        // MappedLongByteBuffer is now CLOSED! Materialize every KeepRaw slice and lazy rawFields entry AFTER close().
        assertContentEquals(fixtures.dijkstraRawBlock, decodedDijkstraBlock.rawBytes())
        assertContentEquals(DijkstraBlock.decode(fixtures.dijkstraHfcBlock).rawBytes(), decodedDijkstraBlock.rawBytes())
        assertTrue(decodedDijkstraBlock.value.header.rawBytes().isNotEmpty())
        assertEquals(
            fixtures.ebAnnouncement,
            decodedDijkstraBlock.value.header.value.headerBody.value.ebReferencesAnnouncement,
        )
        for (txKr in decodedDijkstraBlock.value.blockBody.transactions) {
            assertTrue(txKr.rawBytes().isNotEmpty())
            val tx = txKr.value
            assertTrue(tx.body.rawBytes().isNotEmpty())
            for ((k, v) in tx.body.value.rawFields) {
                assertTrue(k >= 0L)
                assertTrue(Cbor.encodeToByteArray(v).isNotEmpty())
            }
            for (out in tx.body.value.outputs) {
                for ((_, v) in out.rawFields) {
                    assertTrue(Cbor.encodeToByteArray(v).isNotEmpty())
                }
                val inline = out.datumOption as? DatumOption.Inline
                if (inline != null) {
                    assertTrue(inline.data.rawBytes().isNotEmpty())
                }
                out.scriptRef?.let { assertTrue(it.rawBytes().isNotEmpty()) }
            }
            tx.body.value.subTransactions?.forEach { subKr ->
                assertTrue(subKr.rawBytes().isNotEmpty())
                for ((_, v) in subKr.value.body.value.rawFields) {
                    assertTrue(Cbor.encodeToByteArray(v).isNotEmpty())
                }
            }
        }

        for (tx in decodedConwayTxs) {
            assertTrue(tx.body.rawBytes().isNotEmpty())
            tx.auxiliaryData?.let { assertTrue(it.rawBytes().isNotEmpty()) }
            for ((_, v) in tx.body.value.rawFields) {
                assertTrue(Cbor.encodeToByteArray(v).isNotEmpty())
            }
            for (out in tx.body.value.outputs) {
                for ((_, v) in out.rawFields) {
                    assertTrue(Cbor.encodeToByteArray(v).isNotEmpty())
                }
            }
        }

        assertContentEquals(fixtures.dijkstraBodyBytes, decodedDijkstraBody.rawBytes())
        for ((_, v) in decodedDijkstraBody.value.rawFields) {
            assertTrue(Cbor.encodeToByteArray(v).isNotEmpty())
        }
        assertTrue(decodedHeaderEnv.header.rawBytes().isNotEmpty())

        // Also verify zero closed native MemorySegment instances are reachable from the decoded object graphs
        assertNoClosedSegmentReachable(decodedDijkstraBlock)
        assertNoClosedSegmentReachable(decodedConwayTxs)
        assertNoClosedSegmentReachable(decodedDijkstraBody)
        assertNoClosedSegmentReachable(decodedHeaderEnv)
    }

    @Test
    fun `Preprod depth 10772 native script succeeds out of the box across all standalone decoders and honors explicit CborDecoderConfig`() {
        // Era decoderConfig must remain 1,000 across all eras
        for (era in CardanoEra.entries) {
            assertEquals(1_000, era.decoderConfig.maxNestingDepth)
            assertEquals(1_000, era.decoderConfig.streamConstraints.maxNestingDepth)
            assertEquals(65_536, era.readerDecoderConfig.maxNestingDepth)
            assertEquals(65_536, era.readerDecoderConfig.streamConstraints.maxNestingDepth)
        }

        val hex =
            checkNotNull(javaClass.getResourceAsStream("/bad_block_preprod.cbor.hex"))
                .bufferedReader()
                .use { it.readText().trim() }
        val preprodBlockBytes = hex.hexToByteArray()

        // 1. CardanoTransactionReader.decodeBlockTransactions over LongByteBuffer succeeds out of the box
        val blockBuf = LongByteBuffer.wrap(preprodBlockBytes)
        val blockTxs = CardanoTransactionReader.decodeBlockTransactions(blockBuf)
        assertFalse(blockBuf.hasRemaining())
        assertEquals(23, blockTxs.size)

        // Locate the transaction containing the depth-10,772 native script (5,385 AST nodes * 2 CBOR arrays/node + outer containers = 10,772)
        val deepTx =
            blockTxs.first { tx ->
                tx.witnessSet.nativeScripts?.any { measureScriptDepth(it) > 5_000 } == true
            }
        val deepNativeScript = deepTx.witnessSet.nativeScripts!!.first { measureScriptDepth(it) > 5_000 }
        val deepDepth = measureScriptDepth(deepNativeScript)
        assertTrue(deepDepth > 5_000 && deepDepth * 2 > 10_000, "Expected script AST depth > 5,000 (CBOR depth > 10,000), got $deepDepth")

        // Encode standalone witness set, script_ref tx body, Conway tx, Dijkstra block/mempool tx, and DijkstraBlock
        val deepScriptWire = encodeNativeScriptWire(deepNativeScript)
        val deepWitnessWire =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(1) to
                            CborArray(
                                mutableListOf(Cbor.decodeFull(deepScriptWire, CardanoEra.DIJKSTRA.readerDecoderConfig)),
                                tag = CborTag(CborSet.SET_TAG),
                            ),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        // Build script_ref = #6.24(cbor([0, deepNativeScript])) inside transaction output key 3!
        val scriptRefPayload = ByteArray(2 + deepScriptWire.size)
        scriptRefPayload[0] = 0x82.toByte()
        scriptRefPayload[1] = 0x00
        deepScriptWire.copyInto(scriptRefPayload, destinationOffset = 2)

        val deepOutMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborByteString(ByteArray(29) { 0x61 }),
                    CborInteger(1) to CborInteger(2_000_000L),
                    CborInteger(3) to KeepRaw.encodeTag24(scriptRefPayload),
                ),
            )
        val deepBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborByteString(ByteArray(32) { 0x11 }), CborInteger(0))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(deepOutMap)),
                    CborInteger(2) to CborInteger(250_000L),
                ),
            )
        val deepBodyWire = Cbor.encodeToByteArray(deepBodyMap, CardanoEra.CONWAY.encoderConfig)
        val deepWitnessItem = Cbor.decodeFull(deepWitnessWire, CardanoEra.DIJKSTRA.readerDecoderConfig)
        val deepConwayTxWire =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        deepBodyMap,
                        deepWitnessItem,
                        CborSimpleValue(CborSimpleValueType.TRUE),
                        CborSimpleValue(CborSimpleValueType.NULL),
                    ),
                ),
                CardanoEra.CONWAY.encoderConfig,
            )
        val deepDijkstraBlockTxWire =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        deepBodyMap,
                        deepWitnessItem,
                        CborSimpleValue(CborSimpleValueType.NULL),
                        CborSimpleValue(CborSimpleValueType.TRUE),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        val deepDijkstraMempoolTxWire =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        deepBodyMap,
                        deepWitnessItem,
                        CborSimpleValue(CborSimpleValueType.NULL),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        val deepDijkstraBlockWire = buildDijkstraBlockWrappingTx(deepDijkstraBlockTxWire)

        // 2. Out-of-the-box success on both ByteArray and LongByteBuffer across ALL standalone decoders!
        assertEquals(1, CardanoWitnessSet.decode(deepWitnessWire).nativeScripts?.size)
        assertEquals(1, CardanoWitnessSet.decode(LongByteBuffer.wrap(deepWitnessWire)).nativeScripts?.size)
        assertEquals(1, CardanoTxBody.decodeKeepRaw(deepBodyWire).value.outputs.size)
        assertEquals(1, CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(deepBodyWire)).value.outputs.size)
        assertNotNull(CardanoTxOutput.fromDataItem(deepOutMap, CardanoEra.CONWAY).scriptRef)
        assertEquals(1, CardanoTransaction.decode(deepConwayTxWire, CardanoEra.CONWAY).value.witnessSet.nativeScripts?.size)
        assertEquals(
            1,
            CardanoTransaction.decode(LongByteBuffer.wrap(deepConwayTxWire), CardanoEra.CONWAY).value.witnessSet.nativeScripts?.size,
        )
        assertEquals(1, CardanoTransactionReader.decode(deepConwayTxWire).value.witnessSet.nativeScripts?.size)
        assertEquals(1, CardanoTransactionReader.decode(LongByteBuffer.wrap(deepConwayTxWire)).value.witnessSet.nativeScripts?.size)
        assertEquals(
            1,
            CardanoTransactionReader.decodeMempool(deepDijkstraMempoolTxWire, CardanoEra.DIJKSTRA).value.witnessSet.nativeScripts?.size,
        )
        assertEquals(
            1,
            DijkstraTransaction.decodeBlockTransaction(deepDijkstraBlockTxWire).value.witnessSet.nativeScripts?.size,
        )
        assertEquals(
            1,
            DijkstraTransaction.decodeBlockTransaction(LongByteBuffer.wrap(deepDijkstraBlockTxWire)).value.witnessSet.nativeScripts?.size,
        )
        assertEquals(
            1,
            DijkstraTransaction.decodeMempoolTransaction(deepDijkstraMempoolTxWire).value.witnessSet.nativeScripts?.size,
        )
        assertEquals(
            1,
            DijkstraTransaction.decodeMempoolTransaction(LongByteBuffer.wrap(deepDijkstraMempoolTxWire)).value.witnessSet.nativeScripts?.size,
        )
        assertEquals(1, DijkstraBlock.decode(deepDijkstraBlockWire).value.blockBody.transactions.size)
        assertEquals(1, DijkstraBlock.decode(LongByteBuffer.wrap(deepDijkstraBlockWire)).value.blockBody.transactions.size)

        // 3. Explicit CborDecoderConfig with maxNestingDepth = 512 rejects across all explicit-config overloads and restores cursor!
        val cap512 =
            CborDecoderConfig(
                maxNestingDepth = 512,
                streamConstraints = CborStreamConstraints(maxNestingDepth = 512),
            )
        assertBufferRollbackOnError(deepWitnessWire) { CardanoWitnessSet.decode(it, CardanoEra.DIJKSTRA, cap512) }
        assertBufferRollbackOnError(deepBodyWire) { CardanoTxBody.decodeKeepRaw(it, CardanoEra.CONWAY, cap512) }
        assertBufferRollbackOnError(deepConwayTxWire) { CardanoTransaction.decode(it, cap512) }
        assertBufferRollbackOnError(deepConwayTxWire) { CardanoTransaction.decode(it, CardanoEra.CONWAY, cap512) }
        assertBufferRollbackOnError(deepConwayTxWire) { CardanoTransactionReader.decode(it, cap512) }
        assertBufferRollbackOnError(deepDijkstraMempoolTxWire) { CardanoTransactionReader.decodeMempool(it, cap512) }
        assertBufferRollbackOnError(deepDijkstraBlockTxWire) { DijkstraTransaction.decodeBlockTransaction(it, cap512) }
        assertBufferRollbackOnError(deepDijkstraMempoolTxWire) { DijkstraTransaction.decodeMempoolTransaction(it, cap512) }
        assertBufferRollbackOnError(deepDijkstraBlockWire) { DijkstraBlock.decode(it, cap512) }
        assertBufferRollbackOnError(preprodBlockBytes) { CardanoTransactionReader.decodeBlockTransactions(it, cap512) }
    }

    @Test
    fun `PlutusData Constr Map List and Bytes cache 32-bit hash codes including zero-hash edge case and reuse child hashes`() {
        val leafBytes = PlutusData.Bytes(byteArrayOf(1, 2, 3, 4, 5))
        val leafList = PlutusData.List(listOf(PlutusData.Int(10L), leafBytes))
        val leafMap = PlutusData.Map(listOf(PlutusData.Int(1L) to leafList, PlutusData.Bytes(byteArrayOf(9)) to PlutusData.Int(-5L)))
        val rootConstr = PlutusData.Constr(7L, listOf(leafBytes, leafList, leafMap))

        val expectedRootHash = rootConstr.hashCode()
        assertEquals(expectedRootHash, rootConstr.hashCode())
        assertEquals(
            PlutusData.Constr(
                7L,
                listOf(
                    PlutusData.Bytes(byteArrayOf(1, 2, 3, 4, 5)),
                    PlutusData.List(listOf(PlutusData.Int(10L), PlutusData.Bytes(byteArrayOf(1, 2, 3, 4, 5)))),
                    PlutusData.Map(
                        listOf(
                            PlutusData.Int(1L) to PlutusData.List(listOf(PlutusData.Int(10L), PlutusData.Bytes(byteArrayOf(1, 2, 3, 4, 5)))),
                            PlutusData.Bytes(byteArrayOf(9)) to PlutusData.Int(-5L),
                        ),
                    ),
                ),
            ).hashCode(),
            expectedRootHash,
        )

        // Verify cachedHash fields are populated on root and descendants
        val constrCached = PlutusData.Constr::class.java.getDeclaredField("cachedHash").apply { isAccessible = true }
        val listCached = PlutusData.List::class.java.getDeclaredField("cachedHash").apply { isAccessible = true }
        val listZero = PlutusData.List::class.java.getDeclaredField("hashIsZero").apply { isAccessible = true }
        val mapCached = PlutusData.Map::class.java.getDeclaredField("cachedHash").apply { isAccessible = true }
        val bytesCached = PlutusData.Bytes::class.java.getDeclaredField("cachedHash").apply { isAccessible = true }

        assertEquals(expectedRootHash, constrCached.getInt(rootConstr))
        assertEquals(leafList.hashCode(), listCached.getInt(leafList))
        assertEquals(leafMap.hashCode(), mapCached.getInt(leafMap))
        assertEquals(leafBytes.hashCode(), bytesCached.getInt(leafBytes))

        // Construct PlutusData.List([Int(-31)]) whose polynomial hashCode() is EXACTLY 0 (31 * 1 + (-31) == 0)!
        val zeroHashList = PlutusData.List(listOf(PlutusData.Int(-31L)))
        assertFalse(listZero.getBoolean(zeroHashList))
        assertEquals(0, zeroHashList.hashCode(), "Expected constructed PlutusData.List to have exact hashCode() == 0")
        assertTrue(listZero.getBoolean(zeroHashList), "Expected hashIsZero = true when computed hash is 0")
        assertEquals(0, zeroHashList.hashCode())

        // Wrapping pre-hashed children into a new parent reuses child cached hashes cleanly with zero HashFrame allocations
        val parentList = PlutusData.List(listOf(rootConstr, zeroHashList))
        val threadMx = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val threadId = Thread.currentThread().threadId()
        val beforeFirstParentHash = threadMx?.getThreadAllocatedBytes(threadId) ?: 0L
        val h1 = parentList.hashCode()
        val afterFirstParentHash = threadMx?.getThreadAllocatedBytes(threadId) ?: 0L
        if (threadMx != null && threadMx.isThreadAllocatedMemoryEnabled) {
            assertEquals(
                0L,
                afterFirstParentHash - beforeFirstParentHash,
                "Expected 0 bytes (zero HashFrame instances) allocated when hashing parent of pre-hashed PlutusData children",
            )
        }
        val beforeRepeatedLookups = threadMx?.getThreadAllocatedBytes(threadId) ?: 0L
        var accCheck = 0
        repeat(1_000) {
            accCheck += parentList.hashCode() + rootConstr.hashCode() + zeroHashList.hashCode() + leafMap.hashCode() + leafBytes.hashCode()
        }
        val afterRepeatedLookups = threadMx?.getThreadAllocatedBytes(threadId) ?: 0L
        assertTrue(accCheck != 123456789)
        if (threadMx != null && threadMx.isThreadAllocatedMemoryEnabled) {
            assertEquals(
                0L,
                afterRepeatedLookups - beforeRepeatedLookups,
                "Expected 0 bytes allocated across 1,000 repeated PlutusData hash lookups",
            )
        }
        val h2 = parentList.hashCode()
        assertEquals(h1, h2)
    }

    @Test
    fun `Dijkstra body keys 14 20 and 24 to 27 stream without AST allocation and match fromDataItem on top-level and sub-tx bodies`() {
        val txId = ByteArray(32) { (it + 1).toByte() }
        val keyHash1 = ByteArray(28) { (0x10 + it).toByte() }
        val keyHash2 = ByteArray(28) { (0x30 + it).toByte() }
        val scriptHash = ByteArray(28) { (0x50 + it).toByte() }
        val stakeCred1 = ByteArray(29) { (0xe0 or (it and 0x0f)).toByte() }
        val stakeCred2 = ByteArray(29) { (0xf0 or (it and 0x0f)).toByte() }
        val stakeCred3 = ByteArray(29) { (0xe1).toByte() }
        val stakeCred4 = ByteArray(29) { (0xe2).toByte() }
        val hugeDeposit = BigInteger.ONE.shiftLeft(63).add(BigInteger.valueOf(777L)) // > Long.MAX_VALUE (`uint64`)

        val proposalProcedures =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(500_000_000L),
                            CborByteString(stakeCred1),
                            CborArray(
                                mutableListOf<CborDataItem>(
                                    CborInteger(4L),
                                    CborSimpleValue(CborSimpleValueType.NULL),
                                    CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                                    CborMap(),
                                    UnitInterval.of(3L, 5L).toDataItem(),
                                ),
                            ),
                            CborArray(mutableListOf(CborTextString("ipfs://gov"), CborByteString(ByteArray(32) { 0x77 }))),
                        ),
                    ),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(500_000_000L),
                            CborByteString(stakeCred2),
                            CborArray(mutableListOf(CborInteger(6L))), // non-rational info_action in 2nd proposal
                            CborArray(mutableListOf(CborTextString("ipfs://info"), CborByteString(ByteArray(32) { 0x88.toByte() }))),
                        ),
                    ),
                ),
                tag = CborTag(CborSet.SET_TAG),
            )

        val requiredTopLevelGuardsMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborArray(mutableListOf(CborInteger(0), CborByteString(keyHash1))) to
                        CborSimpleValue(CborSimpleValueType.NULL),
                    CborArray(mutableListOf(CborInteger(1), CborByteString(scriptHash))) to
                        PlutusData.Constr(2L, listOf(PlutusData.Int(99L), PlutusData.Bytes(byteArrayOf(0xaa.toByte())))).toDataItem(),
                ),
            )
        val directDepositsMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborByteString(stakeCred1) to CborInteger(hugeDeposit),
                    CborByteString(stakeCred2) to CborInteger(1_000_000L),
                ),
            )
        val balanceIntervalsMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborByteString(stakeCred1) to CborArray(mutableListOf(CborInteger(250L), CborInteger(1_500L))),
                    CborByteString(stakeCred2) to CborArray(mutableListOf(CborInteger(0L), CborSimpleValue(CborSimpleValueType.NULL))),
                    CborByteString(stakeCred3) to CborArray(mutableListOf(CborSimpleValue(CborSimpleValueType.NULL), CborInteger(999L))),
                    CborByteString(stakeCred4) to CborInteger(42_000L),
                ),
            )

        // Sub-transaction body with raw addr_keyhash guards (key 14 variant 2), key 20, and keys 24..26
        val subBodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborArray(mutableListOf(CborByteString(txId), CborInteger(1)))),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborMap(
                                    linkedMapOf<CborDataItem, CborDataItem>(
                                        CborInteger(0) to CborByteString(stakeCred1),
                                        CborInteger(1) to CborInteger(1_000_000L),
                                    ),
                                ),
                            ),
                        ),
                    CborInteger(14) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborByteString(keyHash1), CborByteString(keyHash2)),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(20) to proposalProcedures,
                    CborInteger(24) to requiredTopLevelGuardsMap,
                    CborInteger(25) to directDepositsMap,
                    CborInteger(26) to balanceIntervalsMap,
                ),
            )

        val subTxItem =
            CborArray(
                mutableListOf<CborDataItem>(
                    subBodyItem,
                    CborMap(),
                    CborSimpleValue(CborSimpleValueType.NULL),
                ),
            )

        // Top-level Dijkstra body with credential-tuple guards (key 14 variant 1), key 20, key 23 (subTx), and keys 24..27
        val topBodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborMap(
                                    linkedMapOf<CborDataItem, CborDataItem>(
                                        CborInteger(0) to CborByteString(stakeCred1),
                                        CborInteger(1) to CborInteger(2_000_000L),
                                    ),
                                ),
                            ),
                        ),
                    CborInteger(2) to CborInteger(300_000L),
                    CborInteger(14) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborInteger(0), CborByteString(keyHash1))),
                                CborArray(mutableListOf(CborInteger(1), CborByteString(scriptHash))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(20) to proposalProcedures,
                    CborInteger(23) to CborArray(mutableListOf<CborDataItem>(subTxItem), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(24) to requiredTopLevelGuardsMap,
                    CborInteger(25) to directDepositsMap,
                    CborInteger(26) to balanceIntervalsMap,
                    CborInteger(27) to balanceIntervalsMap,
                ),
            )

        val topBodyBytes = Cbor.encodeToByteArray(topBodyItem, CardanoEra.DIJKSTRA.encoderConfig)
        val astTopBody = CardanoTxBody.fromDataItem(Cbor.decodeFull(topBodyBytes, CardanoEra.DIJKSTRA.decoderConfig), CardanoEra.DIJKSTRA)
        val streamBytesBody = CardanoTxBody.decodeKeepRaw(topBodyBytes, CardanoEra.DIJKSTRA).value
        val streamBufferBody = CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(topBodyBytes), CardanoEra.DIJKSTRA).value

        // Verify zero CborMap/CborArray AST instances are pre-materialized inside streamBufferBody BEFORE accessing rawFields!
        assertNoPreMaterializedAstContainers(streamBufferBody)

        assertEquals(astTopBody, streamBytesBody)
        assertEquals(astTopBody, streamBufferBody)
        assertEquals(UnitInterval.of(3L, 5L), streamBufferBody.governanceThreshold)
        assertEquals(hugeDeposit, streamBufferBody.directDeposits?.get(stakeCred1.toHexString()))
        assertEquals(
            AccountBalanceInterval.BothBounds(250L, 1_500L),
            streamBufferBody.accountBalanceIntervals?.get(stakeCred1.toHexString()),
        )
        assertEquals(
            AccountBalanceInterval.LowerBound(0L),
            streamBufferBody.accountBalanceIntervals?.get(stakeCred2.toHexString()),
        )
        assertEquals(
            AccountBalanceInterval.UpperBound(999L),
            streamBufferBody.startingAccountBalanceIntervals?.get(stakeCred3.toHexString()),
        )
        assertEquals(
            AccountBalanceInterval.Exact(42_000L),
            streamBufferBody.startingAccountBalanceIntervals?.get(stakeCred4.toHexString()),
        )
        val subBodyDecoded: DijkstraSubTxBody = streamBufferBody.subTransactions!!.single().value.body.value
        assertEquals(UnitInterval.of(3L, 5L), subBodyDecoded.governanceThreshold)
        assertEquals(2, subBodyDecoded.guards?.size)

        // Validation error parity on malformed keys 14, 24, 25, 26
        val mixedGuardsBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                        CborInteger(1) to CborArray(mutableListOf()),
                        CborInteger(2) to CborInteger(1L),
                        CborInteger(14) to
                            CborArray(
                                mutableListOf<CborDataItem>(
                                    CborByteString(keyHash1),
                                    CborArray(mutableListOf(CborInteger(0), CborByteString(keyHash2))),
                                ),
                            ),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(mixedGuardsBody, CardanoEra.DIJKSTRA) }

        val negativeDirectDepositBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                        CborInteger(1) to CborArray(mutableListOf()),
                        CborInteger(2) to CborInteger(1L),
                        CborInteger(25) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborByteString(stakeCred1) to CborInteger(-1L))),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(negativeDirectDepositBody, CardanoEra.DIJKSTRA) }

        val bothNullIntervalBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                        CborInteger(1) to CborArray(mutableListOf()),
                        CborInteger(2) to CborInteger(1L),
                        CborInteger(26) to
                            CborMap(
                                linkedMapOf<CborDataItem, CborDataItem>(
                                    CborByteString(stakeCred1) to
                                        CborArray(
                                            mutableListOf(
                                                CborSimpleValue(CborSimpleValueType.NULL),
                                                CborSimpleValue(CborSimpleValueType.NULL),
                                            ),
                                        ),
                                ),
                            ),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(bothNullIntervalBody, CardanoEra.DIJKSTRA) }
    }

    // =========================================================================
    // Helpers & Fixture Builders
    // =========================================================================

    private fun <T> assertStreamPairAndRollback(
        buf: LongByteBuffer,
        startPos: Long,
        streamLim: Long,
        firstByteLen: Int,
        expected1: T,
        expected2: T,
        decodeFirstFn: (LongByteBuffer) -> T,
        decodeFullFn: (LongByteBuffer) -> T,
    ) {
        // 1. Calling decodeFull on a 2-item buffer must throw CborException and restore position & limit!
        assertFailsWith<CborException> {
            decodeFullFn(buf)
        }
        assertEquals(startPos, buf.position)
        assertEquals(streamLim, buf.limit)

        // 2. Calling decodeFirst on truncated slice (limit = startPos + firstByteLen - 1) must throw and restore position & limit!
        buf.limit(startPos + firstByteLen - 1)
        assertFailsWith<CborException> {
            decodeFirstFn(buf)
        }
        assertEquals(startPos, buf.position)
        assertEquals(startPos + firstByteLen - 1, buf.limit)
        buf.limit(streamLim)

        // 3. Sequential decodeFirst + decodeFull consumes exact bytes up to streamLim
        val actual1 = decodeFirstFn(buf)
        assertEquals(expected1, actual1)
        assertEquals(startPos + firstByteLen, buf.position)
        assertEquals(streamLim, buf.limit)

        val actual2 = decodeFullFn(buf)
        assertEquals(expected2, actual2)
        assertEquals(streamLim, buf.position)
        assertEquals(streamLim, buf.limit)
        assertFalse(buf.hasRemaining())
    }

    private fun assertBufferRollbackOnError(
        wire: ByteArray,
        op: (LongByteBuffer) -> Any?,
    ) {
        val padded = byteArrayOf(0x7a, 0x7b) + wire + byteArrayOf(0x7c)
        val buf =
            LongByteBuffer.wrap(padded).apply {
                position(2L)
                limit((2 + wire.size).toLong())
            }
        assertFailsWith<CborException> {
            op(buf)
        }
        assertEquals(2L, buf.position)
        assertEquals((2 + wire.size).toLong(), buf.limit)
    }

    private fun measureScriptDepth(root: CardanoNativeScript): Int {
        var maxDepth = 1
        val stack = ArrayDeque<Pair<CardanoNativeScript, Int>>()
        stack.addLast(root to 1)
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            if (depth > maxDepth) maxDepth = depth
            val children =
                when (node) {
                    is CardanoNativeScript.All -> node.scripts
                    is CardanoNativeScript.AnyScript -> node.scripts
                    is CardanoNativeScript.NOfK -> node.scripts
                    else -> emptyList()
                }
            for (child in children) stack.addLast(child to (depth + 1))
        }
        return maxDepth
    }

    private fun encodeNativeScriptWire(root: CardanoNativeScript): ByteArray {
        // Iterative post-order CBOR encoding so depth 10,772 never overflows JVM stack
        val out = java.io.ByteArrayOutputStream(65_536)

        fun writeUintHeader(
            major: Int,
            v: Long,
        ) {
            val prefix = major shl 5
            when {
                v < 24L -> out.write(prefix or v.toInt())
                v <= 0xffL -> {
                    out.write(prefix or 24)
                    out.write(v.toInt())
                }
                v <= 0xffffL -> {
                    out.write(prefix or 25)
                    out.write((v ushr 8).toInt() and 0xff)
                    out.write(v.toInt() and 0xff)
                }
                else -> {
                    out.write(prefix or 26)
                    out.write((v ushr 24).toInt() and 0xff)
                    out.write((v ushr 16).toInt() and 0xff)
                    out.write((v ushr 8).toInt() and 0xff)
                    out.write(v.toInt() and 0xff)
                }
            }
        }

        val stack = ArrayDeque<CardanoNativeScript>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            when (val s = stack.removeLast()) {
                is CardanoNativeScript.PubKey -> {
                    val h = s.keyHash()
                    writeUintHeader(4, 2)
                    writeUintHeader(0, 0)
                    writeUintHeader(2, h.size.toLong())
                    out.write(h)
                }
                is CardanoNativeScript.All -> {
                    writeUintHeader(4, 2)
                    writeUintHeader(0, 1)
                    writeUintHeader(4, s.scripts.size.toLong())
                    for (i in s.scripts.indices.reversed()) stack.addLast(s.scripts[i])
                }
                is CardanoNativeScript.AnyScript -> {
                    writeUintHeader(4, 2)
                    writeUintHeader(0, 2)
                    writeUintHeader(4, s.scripts.size.toLong())
                    for (i in s.scripts.indices.reversed()) stack.addLast(s.scripts[i])
                }
                is CardanoNativeScript.NOfK -> {
                    writeUintHeader(4, 3)
                    writeUintHeader(0, 3)
                    writeUintHeader(0, s.requiredCount)
                    writeUintHeader(4, s.scripts.size.toLong())
                    for (i in s.scripts.indices.reversed()) stack.addLast(s.scripts[i])
                }
                is CardanoNativeScript.InvalidBefore -> {
                    writeUintHeader(4, 2)
                    writeUintHeader(0, 4)
                    writeUintHeader(0, s.slot)
                }
                is CardanoNativeScript.InvalidHereafter -> {
                    writeUintHeader(4, 2)
                    writeUintHeader(0, 5)
                    writeUintHeader(0, s.slot)
                }
                is CardanoNativeScript.RequireGuard -> {
                    writeUintHeader(4, 2)
                    writeUintHeader(0, 6)
                    val credBytes = Cbor.encodeToByteArray(s.credential.toDataItem())
                    out.write(credBytes)
                }
            }
        }
        return out.toByteArray()
    }

    private fun buildDijkstraBlockWrappingTx(txBytes: ByteArray): ByteArray {
        val header = buildDijkstraHeaderItem(EbReferencesAnnouncement(ByteArray(32) { 0x42 }, 1024L))
        val headerBytes = Cbor.encodeToByteArray(header, CardanoEra.DIJKSTRA.encoderConfig)
        val out = java.io.ByteArrayOutputStream(headerBytes.size + txBytes.size + 16)
        out.write(0x82) // [header, block_body]
        out.write(headerBytes)
        out.write(0x83) // [transactions, leios_cert / nil, peras_cert / nil]
        out.write(0x81) // [tx]
        out.write(txBytes)
        out.write(0xf6) // null
        out.write(0xf6) // null
        return out.toByteArray()
    }

    private fun assertNoClosedSegmentReachable(root: Any) {
        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Pair<Any, String>>()
        visited[root] = true
        queue.addLast(root to "root")
        while (queue.isNotEmpty()) {
            val (cur, path) = queue.removeFirst()
            if (cur is MemorySegment) {
                assertTrue(cur.scope().isAlive, "Found closed MemorySegment at $path")
                continue
            }
            val cls = cur.javaClass
            if (cls == String::class.java || cls == BigInteger::class.java || cls.isEnum || cls == Class::class.java ||
                cls == ByteArray::class.java || cls == IntArray::class.java || cls == LongArray::class.java
            ) {
                continue
            }
            if (cls.isArray) {
                val len = ReflectArray.getLength(cur)
                for (i in 0 until len) {
                    val elem = ReflectArray.get(cur, i) ?: continue
                    if (visited.put(elem, true) == null) queue.addLast(elem to "$path[$i]")
                }
                continue
            }
            val pkg = cls.packageName
            if (pkg.startsWith("java.lang.ref") || pkg.startsWith("jdk.internal.ref") || pkg.startsWith("sun.")) continue
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                val cPkg = c.packageName
                if (!cPkg.startsWith("java.") || cPkg.startsWith("java.util") || cPkg.startsWith("java.nio")) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive || !f.trySetAccessible()) continue
                        val child = f.get(cur) ?: continue
                        if (visited.put(child, true) == null) queue.addLast(child to "$path.${f.name}")
                    }
                }
                c = c.superclass
            }
        }
    }

    private fun assertNoPreMaterializedAstContainers(body: CardanoTxBody) {
        val rawMap = body.rawFields
        var cls: Class<*>? = rawMap.javaClass
        var decodedValuesField: java.lang.reflect.Field? = null
        while (cls != null && decodedValuesField == null) {
            decodedValuesField =
                try {
                    cls.getDeclaredField("decodedValues").apply { isAccessible = true }
                } catch (_: NoSuchFieldException) {
                    null
                }
            cls = cls.superclass
        }
        val field = requireNotNull(decodedValuesField) { "Expected decodedValues field on ${rawMap.javaClass.name}" }
        val decodedArr = field.get(rawMap) as? Array<*>
        if (decodedArr != null) {
            for (i in decodedArr.indices) {
                assertEquals(null, decodedArr[i], "Expected lazy rawFields slot $i to be unmaterialized before access")
            }
        }
    }

    private class LedgerFixtures(
        val conwayBodyBytes: ByteArray,
        val dijkstraBodyBytes: ByteArray,
        val byronBodyBytes: ByteArray,
        val conwayWitnessBytes: ByteArray,
        val dijkstraWitnessBytes: ByteArray,
        val conwayTx1: ByteArray,
        val conwayTx2: ByteArray,
        val dijkstraBlockTx: ByteArray,
        val dijkstraBlockTxInvalid: ByteArray,
        val dijkstraMempoolTx3: ByteArray,
        val dijkstraMempoolTx4: ByteArray,
        val conwayHfcBlock: ByteArray,
        val dijkstraRawBlock: ByteArray,
        val dijkstraHfcBlock: ByteArray,
        val byronHeaderEnvelope: ByteArray,
        val dijkstraHeaderEnvelope: ByteArray,
        val ebAnnouncement: EbReferencesAnnouncement,
        val ebReferences1: ByteArray,
        val ebReferences2: ByteArray,
    )

    private fun buildDijkstraHeaderItem(ebAnn: EbReferencesAnnouncement): CborArray {
        val body =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(99L),
                    CborInteger(5_000L),
                    CborByteString(ByteArray(32) { 0x01 }),
                    CborByteString(ByteArray(32) { 0x02 }),
                    CborByteString(ByteArray(32) { 0x03 }),
                    CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(64)), CborByteString(ByteArray(80)))),
                    CborInteger(2048L),
                    CborByteString(ByteArray(32) { 0x04 }),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborByteString(ByteArray(32) { 0x05 }),
                            CborInteger(1L),
                            CborInteger(50L),
                            CborByteString(ByteArray(64) { 0x06 }),
                        ),
                    ),
                    CborArray(mutableListOf<CborDataItem>(CborInteger(12L), CborInteger(7L))),
                    CborSimpleValue(CborSimpleValueType.TRUE),
                    ebAnn.toDataItem(),
                ),
            )
        return CborArray(mutableListOf<CborDataItem>(body, CborByteString(ByteArray(448) { 0x07 })))
    }

    private fun buildLedgerFixtures(): LedgerFixtures {
        val txId1 = ByteArray(32) { (0x10 + it).toByte() }
        val txId2 = ByteArray(32) { (0x40 + it).toByte() }
        val addr = ByteArray(29) { 0x61 }
        val policy = ByteArray(28) { 0x22 }
        val multiAsset =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborByteString(policy) to
                        CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborByteString("A".encodeToByteArray()) to CborInteger(50L))),
                ),
            )
        val inlineDatum = PlutusData.Constr(0L, listOf(PlutusData.Int(7L))).encodeToByteArray()
        val scriptRefNative =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(0),
                        CborArray(mutableListOf<CborDataItem>(CborInteger(0), CborByteString(ByteArray(28) { 0x33 }))),
                    ),
                ),
            )
        val outMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborByteString(addr),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(CborInteger(2_000_000L), multiAsset)),
                    CborInteger(2) to CborArray(mutableListOf<CborDataItem>(CborInteger(1), KeepRaw.encodeTag24(inlineDatum))),
                    CborInteger(3) to KeepRaw.encodeTag24(scriptRefNative),
                ),
            )

        val conwayBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborArray(mutableListOf(CborByteString(txId1), CborInteger(0)))),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outMap)),
                    CborInteger(2) to CborInteger(180_000L),
                    CborInteger(9) to multiAsset,
                ),
            )
        val conwayBodyMap2 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborArray(mutableListOf(CborByteString(txId2), CborInteger(1)))),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outMap)),
                    CborInteger(2) to CborInteger(195_000L),
                ),
            )

        val subBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborArray(mutableListOf(CborByteString(txId2), CborInteger(0)))),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outMap)),
                    CborInteger(9) to multiAsset,
                ),
            )
        val dijkstraBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outMap)),
                    CborInteger(2) to CborInteger(210_000L),
                    CborInteger(14) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborInteger(0), CborByteString(ByteArray(28) { 0x44 }))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(23) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        subBodyMap,
                                        CborMap(),
                                        CborSimpleValue(CborSimpleValueType.NULL),
                                    ),
                                ),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                ),
            )

        val byronAddrPayload =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(28) { 0x09 }), CborMap(), CborInteger(0L))),
            )
        val byronAddrCrc =
            java.util.zip.CRC32().apply { update(byronAddrPayload) }.value
        val validByronAddress =
            CborArray(mutableListOf<CborDataItem>(KeepRaw.encodeTag24(byronAddrPayload), CborInteger(byronAddrCrc)))
        val byronBodyItem =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborArray(
                                mutableListOf<CborDataItem>(
                                    CborInteger(0),
                                    KeepRaw.encodeTag24(
                                        Cbor.encodeToByteArray(CborArray(mutableListOf(CborByteString(txId1), CborInteger(0)))),
                                    ),
                                ),
                            ),
                        ),
                    ),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborArray(mutableListOf<CborDataItem>(validByronAddress, CborInteger(1_000_000L))),
                        ),
                    ),
                    CborMap(),
                ),
            )

        val conwayWitMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborByteString(ByteArray(32) { 0x11 }), CborByteString(ByteArray(64) { 0x22 }))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(4) to
                        CborArray(
                            mutableListOf<CborDataItem>(PlutusData.Constr(1L, listOf(PlutusData.Int(42L))).toDataItem()),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                ),
            )
        val dijkstraWitMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborByteString(ByteArray(32) { 0x33 }), CborByteString(ByteArray(64) { 0x44 }))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(8) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborByteString(byteArrayOf(9, 8, 7))),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                ),
            )

        val auxMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(674) to CborTextString("msg"))),
                ),
                tag = CborTag(CborTag.EXPLICIT_MAP),
            )

        val conwayTx1 =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf(conwayBodyMap, conwayWitMap, CborSimpleValue(CborSimpleValueType.TRUE), auxMap)),
                CardanoEra.CONWAY.encoderConfig,
            )
        val conwayTx2 =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        conwayBodyMap2,
                        conwayWitMap,
                        CborSimpleValue(CborSimpleValueType.TRUE),
                        CborSimpleValue(CborSimpleValueType.NULL),
                    ),
                ),
                CardanoEra.CONWAY.encoderConfig,
            )
        val dijkstraBlockTxItem =
            CborArray(mutableListOf(dijkstraBodyMap, dijkstraWitMap, auxMap, CborSimpleValue(CborSimpleValueType.TRUE)))
        val dijkstraBlockTxInvalidItem =
            CborArray(
                mutableListOf(
                    dijkstraBodyMap,
                    dijkstraWitMap,
                    CborSimpleValue(CborSimpleValueType.NULL),
                    CborSimpleValue(CborSimpleValueType.FALSE),
                ),
            )
        val dijkstraMempoolTx3 =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf(dijkstraBodyMap, dijkstraWitMap, auxMap)),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        val dijkstraMempoolTx4 =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf(dijkstraBodyMap, dijkstraWitMap, CborSimpleValue(CborSimpleValueType.TRUE), auxMap)),
                CardanoEra.DIJKSTRA.encoderConfig,
            )

        val conwayHeaderBody =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(50L),
                    CborInteger(2_000L),
                    CborByteString(ByteArray(32) { 0x01 }),
                    CborByteString(ByteArray(32) { 0x02 }),
                    CborByteString(ByteArray(32) { 0x03 }),
                    CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(64)), CborByteString(ByteArray(80)))),
                    CborInteger(1024L),
                    CborByteString(ByteArray(32) { 0x04 }),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborByteString(ByteArray(32) { 0x05 }),
                            CborInteger(1L),
                            CborInteger(10L),
                            CborByteString(ByteArray(64) { 0x06 }),
                        ),
                    ),
                    CborArray(mutableListOf<CborDataItem>(CborInteger(10L), CborInteger(0L))),
                ),
            )
        val conwayHeader = CborArray(mutableListOf<CborDataItem>(conwayHeaderBody, CborByteString(ByteArray(448) { 0x08 })))
        val conwayBlockItem =
            CborArray(
                mutableListOf<CborDataItem>(
                    conwayHeader,
                    CborArray(mutableListOf<CborDataItem>(conwayBodyMap)),
                    CborArray(mutableListOf<CborDataItem>(conwayWitMap)),
                    CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(0) to auxMap)),
                    CborArray(mutableListOf()),
                ),
            )
        val conwayHfcBlock =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf<CborDataItem>(CborInteger(7L), conwayBlockItem)),
                CardanoEra.CONWAY.encoderConfig,
            )

        val ebAnn = EbReferencesAnnouncement(ByteArray(32) { (0x90 + it).toByte() }, 8_192L)
        val dijkstraHeader = buildDijkstraHeaderItem(ebAnn)
        // verify AST parity on header body too
        assertEquals(ebAnn, ShelleyFamilyHeaderBody.fromDataItem(dijkstraHeader[0], CardanoEra.DIJKSTRA).ebReferencesAnnouncement)
        val leiosCert = LeiosCertificate(byteArrayOf(0x0f, 0x70), ByteArray(48) { 0x55 })
        val dijkstraRawBlockItem =
            CborArray(
                mutableListOf<CborDataItem>(
                    dijkstraHeader,
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborArray(mutableListOf<CborDataItem>(dijkstraBlockTxItem, dijkstraBlockTxInvalidItem)),
                            leiosCert.toDataItem(),
                            CborByteString(byteArrayOf(1, 2, 3, 4)),
                        ),
                    ),
                ),
            )
        val dijkstraRawBlock = Cbor.encodeToByteArray(dijkstraRawBlockItem, CardanoEra.DIJKSTRA.encoderConfig)
        val dijkstraHfcBlock =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf<CborDataItem>(CborInteger(8L), dijkstraRawBlockItem)),
                CardanoEra.DIJKSTRA.encoderConfig,
            )

        val byronMainHeader =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(764824073L),
                    CborByteString(ByteArray(32) { 0x12 }),
                    CborSimpleValue(CborSimpleValueType.NULL),
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborArray(mutableListOf<CborDataItem>(CborInteger(10L), CborInteger(25L))),
                            CborByteString(ByteArray(64)),
                            CborArray(mutableListOf<CborDataItem>(CborInteger(1000L))),
                            CborByteString(ByteArray(64)),
                        ),
                    ),
                    CborSimpleValue(CborSimpleValueType.NULL),
                ),
            )
        val byronHeaderEnvelope =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(0L),
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf<CborDataItem>(CborInteger(1L))),
                                KeepRaw.encodeTag24(Cbor.encodeToByteArray(byronMainHeader)),
                            ),
                        ),
                    ),
                ),
            )
        val dijkstraHeaderEnvelope =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(7L),
                        KeepRaw.encodeTag24(Cbor.encodeToByteArray(dijkstraHeader, CardanoEra.DIJKSTRA.encoderConfig)),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )

        val ebReferences1 =
            EbReferencesAnnouncement.encodeEbReferences(
                CborOrderedMap.ofNonEmpty(
                    listOf(
                        "aa".repeat(32) to 1_200L,
                        "bb".repeat(32) to 3_400L,
                    ),
                ),
            )
        val ebReferences2 =
            EbReferencesAnnouncement.encodeEbReferences(
                CborOrderedMap.ofNonEmpty(
                    listOf("cc".repeat(32) to 900L),
                ),
            )

        return LedgerFixtures(
            conwayBodyBytes = Cbor.encodeToByteArray(conwayBodyMap, CardanoEra.CONWAY.encoderConfig),
            dijkstraBodyBytes = Cbor.encodeToByteArray(dijkstraBodyMap, CardanoEra.DIJKSTRA.encoderConfig),
            byronBodyBytes = Cbor.encodeToByteArray(byronBodyItem),
            conwayWitnessBytes = Cbor.encodeToByteArray(conwayWitMap, CardanoEra.CONWAY.encoderConfig),
            dijkstraWitnessBytes = Cbor.encodeToByteArray(dijkstraWitMap, CardanoEra.DIJKSTRA.encoderConfig),
            conwayTx1 = conwayTx1,
            conwayTx2 = conwayTx2,
            dijkstraBlockTx = Cbor.encodeToByteArray(dijkstraBlockTxItem, CardanoEra.DIJKSTRA.encoderConfig),
            dijkstraBlockTxInvalid = Cbor.encodeToByteArray(dijkstraBlockTxInvalidItem, CardanoEra.DIJKSTRA.encoderConfig),
            dijkstraMempoolTx3 = dijkstraMempoolTx3,
            dijkstraMempoolTx4 = dijkstraMempoolTx4,
            conwayHfcBlock = conwayHfcBlock,
            dijkstraRawBlock = dijkstraRawBlock,
            dijkstraHfcBlock = dijkstraHfcBlock,
            byronHeaderEnvelope = byronHeaderEnvelope,
            dijkstraHeaderEnvelope = dijkstraHeaderEnvelope,
            ebAnnouncement = ebAnn,
            ebReferences1 = ebReferences1,
            ebReferences2 = ebReferences2,
        )
    }
}
