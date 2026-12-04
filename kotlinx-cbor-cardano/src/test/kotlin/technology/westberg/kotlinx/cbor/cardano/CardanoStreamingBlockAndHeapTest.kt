@file:OptIn(ExperimentalStdlibApi::class)

package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.AccountBalanceInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransaction
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraBlock
import technology.westberg.kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import technology.westberg.kotlinx.cbor.cardano.ledger.RedeemerTag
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
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.lang.management.ManagementFactory
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Modifier
import java.math.BigInteger
import java.util.IdentityHashMap
import java.util.TreeMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardanoStreamingBlockAndHeapTest {
    private val arrayParentStateField =
        CborArray::class.java.getDeclaredField("parentState").apply {
            isAccessible = true
        }
    private val mapParentStateField =
        CborMap::class.java.getDeclaredField("parentState").apply {
            isAccessible = true
        }
    private val byteStringPayloadStateField =
        CborByteString::class.java.getDeclaredField("payloadState").apply {
            isAccessible = true
        }
    private val auxCachedParentsField =
        Class.forName("technology.westberg.kotlinx.cbor.model.ContainerAux").getDeclaredField("cachedParents").apply {
            isAccessible = true
        }

    private fun cachedParentsOf(item: CborDataItem): Any? {
        val state =
            when (item) {
                is CborArray -> arrayParentStateField.get(item)
                is CborMap -> mapParentStateField.get(item)
                is CborByteString -> byteStringPayloadStateField.get(item)
                else -> return null
            } ?: return null
        if (state is CborDataItem) return state
        return if (auxCachedParentsField.declaringClass.isInstance(state)) {
            auxCachedParentsField.get(state)
        } else {
            null
        }
    }

    @Test
    fun `Preprod block 5183974 at depth 10772 decodes by default and honors explicit nesting caps`() {
        // Confirm CardanoEra presets still preserve CborStreamConstraints.DEFAULT (maxNestingDepth = 1_000)
        for (era in CardanoEra.entries) {
            assertEquals(1_000, era.decoderConfig.maxNestingDepth, "Era $era maxNestingDepth changed")
            assertEquals(1_000, era.decoderConfig.streamConstraints.maxNestingDepth, "Era $era stream maxNestingDepth changed")
            assertEquals(
                CborStreamConstraints.DEFAULT.maxPreallocationBytes,
                era.decoderConfig.streamConstraints.maxPreallocationBytes,
            )
            assertEquals(
                CborStreamConstraints.DEFAULT.maxDocumentBytes,
                era.decoderConfig.streamConstraints.maxDocumentBytes,
            )
        }

        val resource =
            checkNotNull(javaClass.getResourceAsStream("/bad_block_preprod.cbor.hex")) {
                "Missing /bad_block_preprod.cbor.hex test fixture"
            }
        val hex = resource.bufferedReader().use { it.readText().trim() }
        val preprodBlockFetchTag24 = hex.hexToByteArray()
        assertEquals(44_439, preprodBlockFetchTag24.size)

        // Strip 7-byte BlockFetch `[4, #6.24(bstr .size 44432)]` prefix -> raw HFC `[7, conway_block]`
        val preprodRawHfc = preprodBlockFetchTag24.copyOfRange(7, preprodBlockFetchTag24.size)
        assertEquals(44_432, preprodRawHfc.size)

        // Default CardanoTransactionReader decodes both Tag 24 BlockFetch and raw HFC envelopes at depth 10,772
        val streamedTag24 = CardanoTransactionReader.decodeBlockTransactions(preprodBlockFetchTag24)
        val streamedRaw = CardanoTransactionReader.decodeBlockTransactions(preprodRawHfc)
        val streamedEraExplicit = CardanoTransactionReader.decodeBlockTransactions(preprodBlockFetchTag24, CardanoEra.CONWAY)
        assertEquals(23, streamedTag24.size)
        assertEquals(streamedTag24, streamedRaw)
        assertEquals(streamedTag24, streamedEraExplicit)

        // Compare against fromBlockDataItem with raised AST config for full model and KeepRaw slice parity
        val highDepthAstConfig =
            CardanoEra.CONWAY.decoderConfig.copy(
                maxNestingDepth = 65_536,
                streamConstraints = CardanoEra.CONWAY.decoderConfig.streamConstraints.copy(maxNestingDepth = 65_536),
            )
        val astFromTag24 =
            CardanoTransactionReader.fromBlockDataItem(
                Cbor.decodeFull(preprodBlockFetchTag24, highDepthAstConfig),
            )
        val astFromRaw =
            CardanoTransactionReader.fromBlockDataItem(
                Cbor.decodeFull(preprodRawHfc, highDepthAstConfig),
            )
        assertEquals(astFromTag24, streamedTag24)
        assertEquals(astFromRaw, streamedRaw)
        assertBlockTransactionsParity(astFromTag24, streamedTag24)

        // Verify deep native script inside witness sets actually exceeds depth 5,000
        val maxScriptDepth =
            streamedTag24
                .asSequence()
                .flatMap { it.witnessSet.nativeScripts?.asSequence() ?: emptySequence() }
                .maxOfOrNull { measureNativeScriptDepth(it) } ?: 0
        assertTrue(maxScriptDepth > 5_000, "Expected deeply nested native script > 5000 levels, got $maxScriptDepth")

        // Explicit caller maxNestingDepth caps must still fail as configured
        val cap1000 = CardanoEra.CONWAY.decoderConfig
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(preprodBlockFetchTag24, cap1000)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(preprodRawHfc, CardanoEra.CONWAY, cap1000)
        }

        val cap5000 =
            CardanoEra.CONWAY.decoderConfig.copy(
                maxNestingDepth = 5_000,
                streamConstraints = CardanoEra.CONWAY.decoderConfig.streamConstraints.copy(maxNestingDepth = 5_000),
            )
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(preprodBlockFetchTag24, cap5000)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(preprodRawHfc, cap5000)
        }

        val streamCapOnly5000 =
            CardanoEra.CONWAY.decoderConfig.copy(
                streamConstraints = CborStreamConstraints(maxNestingDepth = 5_000),
            )
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(preprodBlockFetchTag24, streamCapOnly5000)
        }

        // Verify heap & parent detachment on Preprod block transactions too
        assertDetachedAndParentFree(streamedTag24, preprodBlockFetchTag24)
    }

    @Test
    fun `Block Tag 24 envelopes unwrap 1-layer and 2-layer frames iteratively and reject 5000-layer nesting with CborException`() {
        val conwayHfcBytes = buildSyntheticEraBlockAndHeaderBytes(CardanoEra.CONWAY, wrapHfc = true).first
        val conwayUnwrappedBytes = buildSyntheticEraBlockAndHeaderBytes(CardanoEra.CONWAY, wrapHfc = false).first
        val expectedTxs = CardanoTransactionReader.decodeBlockTransactions(conwayHfcBytes)

        // 1-layer envelopes: #6.24(block), #6.24([7, block]), [7, #6.24(block)], [4, #6.24([7, block])]
        val oneLayerUnwrappedTag24 = Cbor.encodeToByteArray(KeepRaw.encodeTag24(conwayUnwrappedBytes), CardanoEra.CONWAY.encoderConfig)
        val oneLayerHfcTag24Outer = Cbor.encodeToByteArray(KeepRaw.encodeTag24(conwayHfcBytes), CardanoEra.CONWAY.encoderConfig)
        val oneLayerHfcTag24Inner =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf<CborDataItem>(CborInteger(7), KeepRaw.encodeTag24(conwayUnwrappedBytes))),
                CardanoEra.CONWAY.encoderConfig,
            )
        val oneLayerBlockFetch =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf<CborDataItem>(CborInteger(4), KeepRaw.encodeTag24(conwayHfcBytes))),
                CardanoEra.CONWAY.encoderConfig,
            )

        // 2-layer envelopes: #6.24([4, #6.24([7, block])]), [4, #6.24([7, #6.24(block)])], #6.24([7, #6.24(block)])
        val twoLayerTag24AroundBlockFetch =
            Cbor.encodeToByteArray(KeepRaw.encodeTag24(oneLayerBlockFetch), CardanoEra.CONWAY.encoderConfig)
        val twoLayerBlockFetchAroundHfcTag24 =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf<CborDataItem>(CborInteger(4), KeepRaw.encodeTag24(oneLayerHfcTag24Inner))),
                CardanoEra.CONWAY.encoderConfig,
            )
        val twoLayerTag24AroundHfcTag24 =
            Cbor.encodeToByteArray(KeepRaw.encodeTag24(oneLayerHfcTag24Inner), CardanoEra.CONWAY.encoderConfig)

        val validEnvelopes =
            listOf(
                "1-layer #6.24(block)" to oneLayerUnwrappedTag24,
                "1-layer #6.24([7, block])" to oneLayerHfcTag24Outer,
                "1-layer [7, #6.24(block)]" to oneLayerHfcTag24Inner,
                "1-layer [4, #6.24([7, block])]" to oneLayerBlockFetch,
                "2-layer #6.24([4, #6.24([7, block])])" to twoLayerTag24AroundBlockFetch,
                "2-layer [4, #6.24([7, #6.24(block)])]" to twoLayerBlockFetchAroundHfcTag24,
                "2-layer #6.24([7, #6.24(block)])" to twoLayerTag24AroundHfcTag24,
            )

        for ((label, envBytes) in validEnvelopes) {
            assertBlockTransactionsParity(
                expectedTxs,
                CardanoTransactionReader.decodeBlockTransactions(envBytes),
                "$label stream auto",
            )
            assertBlockTransactionsParity(
                expectedTxs,
                CardanoTransactionReader.decodeBlockTransactions(envBytes, CardanoEra.CONWAY),
                "$label stream explicit CONWAY",
            )
            val parsedAst = Cbor.decodeFull(envBytes, CardanoEra.CONWAY.decoderConfig)
            assertBlockTransactionsParity(
                expectedTxs,
                CardanoTransactionReader.fromBlockDataItem(parsedAst),
                "$label AST auto",
            )
            assertBlockTransactionsParity(
                expectedTxs,
                CardanoTransactionReader.fromBlockDataItem(parsedAst, CardanoEra.CONWAY),
                "$label AST explicit CONWAY",
            )

            // Verify decodeFirstBlockTransactions over LongByteBuffer consumes only the outer frame
            val withTrailing = envBytes + byteArrayOf(0x01, 0x02)
            val buf = LongByteBuffer.wrap(withTrailing)
            val firstDecoded = CardanoTransactionReader.decodeFirstBlockTransactions(buf)
            assertEquals(envBytes.size.toLong(), buf.position(), "$label buffer position after decodeFirstBlockTransactions")
            assertBlockTransactionsParity(expectedTxs, firstDecoded, "$label decodeFirstBlockTransactions")
        }

        // Stricter caller CborDecoderConfig depth caps must fail with CborException on valid envelopes
        val strictDepth2 =
            CardanoEra.CONWAY.decoderConfig.copy(
                maxNestingDepth = 2,
                streamConstraints = CardanoEra.CONWAY.decoderConfig.streamConstraints.copy(maxNestingDepth = 2),
            )
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(oneLayerBlockFetch, strictDepth2)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(twoLayerBlockFetchAroundHfcTag24, CardanoEra.CONWAY, strictDepth2)
        }

        // Chunked indefinite-length #6.24 byte strings must fail in Conway across all block envelope shapes
        val chunkedBlockFetchConway = wrapChunkedBlockFetchEnvelope(conwayHfcBytes)
        val chunkedTopTag24Conway = wrapChunkedTag24Bytes(conwayHfcBytes)
        for (badConwayBytes in listOf(chunkedBlockFetchConway, chunkedTopTag24Conway)) {
            assertFailsWith<CborException> {
                CardanoTransactionReader.decodeBlockTransactions(badConwayBytes)
            }
            assertFailsWith<CborException> {
                CardanoTransactionReader.decodeBlockTransactions(badConwayBytes, CardanoEra.CONWAY)
            }
            val badAst = Cbor.decodeFull(badConwayBytes, CardanoEra.CONWAY.decoderConfig)
            assertFailsWith<CborException> {
                CardanoTransactionReader.fromBlockDataItem(badAst)
            }
            assertFailsWith<CborException> {
                CardanoTransactionReader.fromBlockDataItem(badAst, CardanoEra.CONWAY)
            }
        }

        // Babbage permits chunked #6.24 byte strings in BlockFetch envelopes on both streaming and AST paths
        val babbageHfcBytes = buildSyntheticEraBlockAndHeaderBytes(CardanoEra.BABBAGE, wrapHfc = true).first
        val chunkedBlockFetchBabbage = wrapChunkedBlockFetchEnvelope(babbageHfcBytes)
        val expectedBabbageTxs = CardanoTransactionReader.decodeBlockTransactions(babbageHfcBytes)
        assertBlockTransactionsParity(
            expectedBabbageTxs,
            CardanoTransactionReader.decodeBlockTransactions(chunkedBlockFetchBabbage),
            "Babbage chunked BlockFetch stream",
        )
        assertBlockTransactionsParity(
            expectedBabbageTxs,
            CardanoTransactionReader.fromBlockDataItem(Cbor.decodeFull(chunkedBlockFetchBabbage, CardanoEra.BABBAGE.decoderConfig)),
            "Babbage chunked BlockFetch AST",
        )

        // Exceeding MAX_BLOCK_TAG24_ENVELOPES (5 layers around a valid block, and 5,000 nested [4, #6.24(bstr)] layers around [7, 0])
        val fiveLayerValidBlock = wrapNestedBlockFetchEnvelope(5, conwayHfcBytes)
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(fiveLayerValidBlock)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromBlockDataItem(Cbor.decodeFull(fiveLayerValidBlock, CardanoEra.CONWAY.decoderConfig))
        }

        val nested5000 = wrapNestedBlockFetchEnvelope(5_000)
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(nested5000)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(nested5000, CardanoEra.CONWAY)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeFirstBlockTransactions(nested5000)
        }
        val nestedBuf = LongByteBuffer.wrap(nested5000)
        nestedBuf.position(0L)
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(nestedBuf)
        }
        assertEquals(0L, nestedBuf.position(), "Buffer position must roll back to 0 on rejected nested envelope")

        val outerAst = Cbor.decodeFull(nested5000, CardanoEra.CONWAY.decoderConfig)
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromBlockDataItem(outerAst)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromBlockDataItem(outerAst, CardanoEra.CONWAY)
        }

        val nestedBareTag24 = wrapNestedBareTag24Envelope(5_000)
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(nestedBareTag24)
        }
        val bareOuterAst = Cbor.decodeFull(nestedBareTag24, CardanoEra.CONWAY.decoderConfig)
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromBlockDataItem(bareOuterAst)
        }
    }

    @Test
    fun `Multi-era streaming block and transaction decoders match AST decoders across Shelley through Dijkstra`() {
        val supportedEras =
            listOf(
                CardanoEra.SHELLEY,
                CardanoEra.ALLEGRA,
                CardanoEra.MARY,
                CardanoEra.ALONZO,
                CardanoEra.BABBAGE,
                CardanoEra.CONWAY,
                CardanoEra.DIJKSTRA,
            )

        for (era in supportedEras) {
            val (blockBytes, headerEnvBytes) = buildSyntheticEraBlockAndHeaderBytes(era, wrapHfc = true)
            val unwrappedBlockBytes = buildSyntheticEraBlockAndHeaderBytes(era, wrapHfc = false).first
            val tag24BlockBytes = Cbor.encodeToByteArray(KeepRaw.encodeTag24(blockBytes), era.encoderConfig)
            val blockFetchBytes =
                Cbor.encodeToByteArray(
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(4),
                            KeepRaw.encodeTag24(blockBytes),
                        ),
                    ),
                    era.encoderConfig,
                )

            val astHfc = CardanoTransactionReader.fromBlockDataItem(Cbor.decodeFull(blockBytes, era.decoderConfig))
            val astUnwrapped =
                CardanoTransactionReader.fromBlockDataItem(
                    Cbor.decodeFull(unwrappedBlockBytes, era.decoderConfig),
                    era,
                )
            val astTag24 = CardanoTransactionReader.fromBlockDataItem(Cbor.decodeFull(tag24BlockBytes, era.decoderConfig))
            val astBlockFetch = CardanoTransactionReader.fromBlockDataItem(Cbor.decodeFull(blockFetchBytes, era.decoderConfig))

            val streamHfc = CardanoTransactionReader.decodeBlockTransactions(blockBytes)
            val streamHfcEra = CardanoTransactionReader.decodeBlockTransactions(blockBytes, era)
            val streamUnwrapped = CardanoTransactionReader.decodeBlockTransactions(unwrappedBlockBytes, era)
            val streamTag24 = CardanoTransactionReader.decodeBlockTransactions(tag24BlockBytes)
            val streamBlockFetch = CardanoTransactionReader.decodeBlockTransactions(blockFetchBytes)

            assertBlockTransactionsParity(astHfc, streamHfc, "HFC mismatch in $era")
            assertBlockTransactionsParity(astHfc, streamHfcEra, "HFC explicit era mismatch in $era")
            assertBlockTransactionsParity(astUnwrapped, streamUnwrapped, "Unwrapped block mismatch in $era")
            assertBlockTransactionsParity(astTag24, streamTag24, "Tag24 block mismatch in $era")
            assertBlockTransactionsParity(astBlockFetch, streamBlockFetch, "BlockFetch mismatch in $era")

            // Verify MultiEraHeaderEnvelope.decode vs fromDataItem (including header KeepRaw wire bytes)
            val streamedHeaderEnv = MultiEraHeaderEnvelope.decode(headerEnvBytes)
            val astHeaderEnv = MultiEraHeaderEnvelope.fromDataItem(Cbor.decodeFull(headerEnvBytes, era.decoderConfig))
            assertEquals(astHeaderEnv, streamedHeaderEnv, "MultiEraHeaderEnvelope mismatch in $era")
            assertContentEquals(
                astHeaderEnv.header.rawBytes(),
                streamedHeaderEnv.header.rawBytes(),
                "Header KeepRaw mismatch in $era",
            )

            if (era == CardanoEra.DIJKSTRA) {
                val streamedDijkstraBlock = DijkstraBlock.decode(unwrappedBlockBytes)
                val astDijkstraBlock = DijkstraBlock.fromDataItem(Cbor.decodeFull(unwrappedBlockBytes, era.decoderConfig))
                assertEquals(astDijkstraBlock, streamedDijkstraBlock.value)
                assertContentEquals(unwrappedBlockBytes, streamedDijkstraBlock.rawBytes())
                assertContentEquals(
                    astDijkstraBlock.header.rawBytes(),
                    streamedDijkstraBlock.value.header.rawBytes(),
                )
            }

            // Also verify standalone CardanoTransactionReader.decode / decodeMempool on individual tx wire bytes
            for (txIdx in streamHfc.indices) {
                val txCandidate = streamHfc[txIdx]
                val singleTxBytes = buildStandaloneTransactionBytes(era, txCandidate)
                val decodedTx = CardanoTransactionReader.decode(singleTxBytes, era)
                val astTx = CardanoTransactionReader.fromDataItem(Cbor.decodeFull(singleTxBytes, era.decoderConfig), era)
                assertContentEquals(singleTxBytes, decodedTx.rawBytes(), "Standalone tx[$txIdx] KeepRaw mismatch in $era")
                assertTransactionParity(astTx, decodedTx.value, "Standalone tx[$txIdx] mismatch in $era")

                val hfcTag =
                    when (era) {
                        CardanoEra.SHELLEY -> 2
                        CardanoEra.ALLEGRA -> 3
                        CardanoEra.MARY -> 4
                        CardanoEra.ALONZO -> 5
                        CardanoEra.BABBAGE -> 6
                        CardanoEra.CONWAY -> 7
                        CardanoEra.DIJKSTRA -> 8
                        CardanoEra.BYRON -> error("Unsupported")
                    }
                val hfcTag24TxBytes =
                    Cbor.encodeToByteArray(
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborInteger(hfcTag.toLong()),
                                KeepRaw.encodeTag24(singleTxBytes),
                            ),
                        ),
                        era.encoderConfig,
                    )
                val hfcDecodedTx = CardanoTransactionReader.decode(hfcTag24TxBytes, era)
                val hfcAstTx = CardanoTransactionReader.fromDataItem(Cbor.decodeFull(hfcTag24TxBytes, era.decoderConfig), era)
                assertTransactionParity(hfcAstTx, hfcDecodedTx.value, "HFC Tag24 tx[$txIdx] mismatch in $era")

                if (txCandidate.isValid) {
                    val mempoolTx = CardanoTransactionReader.decodeMempool(singleTxBytes, era)
                    assertContentEquals(singleTxBytes, mempoolTx.rawBytes(), "Mempool tx[$txIdx] KeepRaw mismatch in $era")
                    assertTransactionParity(astTx, mempoolTx.value, "Mempool tx[$txIdx] mismatch in $era")
                } else {
                    assertFailsWith<CborException> {
                        CardanoTransactionReader.decodeMempool(singleTxBytes, era)
                    }
                }
            }

            // Heap & parent detachment check for both streaming and AST paths
            assertDetachedAndParentFree(streamHfc, blockBytes)
            assertDetachedAndParentFree(astHfc, blockBytes)
        }
    }

    @Test
    fun `Dijkstra sub-transactions, guards, and witness duplicate rules match between streaming and AST paths`() {
        val txId = ByteArray(32) { (it + 1).toByte() }
        val keyHashA = ByteArray(28) { (0x10 + it).toByte() }
        val keyHashB = ByteArray(28) { (0x30 + it).toByte() }
        val vkey1 = ByteArray(32) { 0x11 }
        val sig1 = ByteArray(64) { 0x22 }
        val vkey2 = ByteArray(32) { 0x33 }
        val sig2 = ByteArray(64) { 0x44 }

        // Build a Dijkstra sub_transaction with guards, direct_deposits, balance_intervals, inline datum, multiAsset
        val policyId = ByteArray(28) { (0x50 + it).toByte() }
        val assetName = "DJK".encodeToByteArray()
        val multiAssetMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborByteString(policyId) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborByteString(assetName) to CborInteger(777),
                            ),
                        ),
                ),
            )
        val inlinePlutusBytes =
            PlutusData.Constr(0L, listOf(PlutusData.Int(BigInteger.valueOf(42)))).encodeToByteArray()
        val subOutMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborByteString(ByteArray(29) { 0x61 }),
                    CborInteger(1) to CborArray(mutableListOf(CborInteger(2_000_000), multiAssetMap)),
                    CborInteger(2) to CborArray(mutableListOf(CborInteger(1), KeepRaw.encodeTag24(inlinePlutusBytes))),
                ),
            )
        val subBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborByteString(txId), CborInteger(0))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(subOutMap)),
                    CborInteger(14) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborInteger(0), CborByteString(keyHashA))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(15) to CborInteger(1),
                    CborInteger(21) to CborInteger(5_000_000),
                    CborInteger(22) to CborInteger(100_000),
                    CborInteger(24) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborArray(mutableListOf(CborInteger(0), CborByteString(keyHashB))) to
                                    CborSimpleValue(CborSimpleValueType.NULL),
                            ),
                        ),
                    CborInteger(25) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborByteString(ByteArray(29) { (0xe0 or (it and 0x0f)).toByte() }) to CborInteger(250_000),
                            ),
                        ),
                    CborInteger(26) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborByteString(ByteArray(29) { (0xe1).toByte() }) to
                                    CborArray(mutableListOf(CborInteger(100), CborInteger(500))),
                            ),
                        ),
                ),
            )
        val subWitMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf(CborByteString(vkey1), CborByteString(sig1))),
                                CborArray(mutableListOf(CborByteString(vkey2), CborByteString(sig2))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborInteger(6),
                                        CborArray(mutableListOf(CborInteger(0), CborByteString(keyHashA))),
                                    ),
                                ),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(8) to
                        CborArray(
                            mutableListOf<CborDataItem>(CborByteString(byteArrayOf(0x01, 0x02, 0x03, 0x04))),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                ),
            )
        val subTxArray =
            CborArray(
                mutableListOf<CborDataItem>(
                    subBodyMap,
                    subWitMap,
                    CborSimpleValue(CborSimpleValueType.NULL),
                ),
            )
        val mainBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(subOutMap)),
                    CborInteger(2) to CborInteger(180_000),
                    CborInteger(23) to
                        CborArray(
                            mutableListOf<CborDataItem>(subTxArray),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(27) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborByteString(ByteArray(29) { (0xe2).toByte() }) to
                                    CborArray(mutableListOf(CborInteger(50), CborSimpleValue(CborSimpleValueType.NULL))),
                            ),
                        ),
                ),
            )
        val mainTxArray =
            CborArray(
                mutableListOf<CborDataItem>(
                    mainBodyMap,
                    subWitMap,
                    CborSimpleValue(CborSimpleValueType.TRUE),
                    CborSimpleValue(CborSimpleValueType.NULL),
                ),
            )
        val dijkstraTxBytes = Cbor.encodeToByteArray(mainTxArray, CardanoEra.DIJKSTRA.encoderConfig)
        val streamedKr = CardanoTransactionReader.decode(dijkstraTxBytes, CardanoEra.DIJKSTRA)
        val streamed = streamedKr.value
        val ast =
            CardanoTransactionReader.fromDataItem(
                Cbor.decodeFull(dijkstraTxBytes, CardanoEra.DIJKSTRA.decoderConfig),
                CardanoEra.DIJKSTRA,
            )
        assertContentEquals(dijkstraTxBytes, streamedKr.rawBytes())
        assertTransactionParity(ast, streamed, "Dijkstra full tx")
        val streamedSub = streamed.body.value.subTransactions!!.single()
        val astSub = ast.body.value.subTransactions!!.single()
        assertContentEquals(astSub.rawBytes(), streamedSub.rawBytes())
        assertEquals(
            AccountBalanceInterval.LowerBound(50L),
            streamed.body.value.startingAccountBalanceIntervals?.values?.single(),
        )
        assertEquals<CardanoCredential?>(
            CardanoCredential.KeyHash(keyHashA),
            streamedSub.value.body.value.guards?.single(),
        )
        assertEquals(2, streamedSub.value.witnessSet.vkeyWitnessCount)
        assertDetachedAndParentFree(listOf(streamed), dijkstraTxBytes)
        assertDetachedAndParentFree(listOf(ast), dijkstraTxBytes)
    }

    @Test
    fun `Witness counting preserves duplicates in Shelley through Conway and rejects duplicates in Dijkstra`() {
        val vkey = ByteArray(32) { 0x5a }
        val sig = ByteArray(64) { 0x6b }
        val chainCode = ByteArray(32) { 0x7c }
        val attrs = byteArrayOf(0xa0.toByte())

        val vkeyEntry = CborArray(mutableListOf<CborDataItem>(CborByteString(vkey), CborByteString(sig)))
        val bootEntry =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborByteString(vkey),
                    CborByteString(sig),
                    CborByteString(chainCode),
                    CborByteString(attrs),
                ),
            )

        // Duplicate witnesses in Shelley..Conway (untagged and Tag 258) preserve total count = 2
        for (era in listOf(CardanoEra.SHELLEY, CardanoEra.ALLEGRA, CardanoEra.MARY, CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY)) {
            val tag = if (era == CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null
            val witMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf<CborDataItem>(vkeyEntry, vkeyEntry), tag = tag),
                        CborInteger(2) to CborArray(mutableListOf<CborDataItem>(bootEntry, bootEntry), tag = tag),
                    ),
                )
            val bytes = Cbor.encodeToByteArray(witMap, era.encoderConfig)
            val streamed = CardanoWitnessSet.decode(bytes, era)
            val ast = CardanoWitnessSet.fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)
            assertEquals(2, streamed.vkeyWitnessCount, "Expected duplicate vkey count=2 in $era")
            assertEquals(2, streamed.bootstrapWitnessCount, "Expected duplicate bootstrap count=2 in $era")
            assertEquals(ast, streamed)
        }

        // Dijkstra rejects duplicate vkeywitness and duplicate bootstrap_witness over raw witness bytes
        val dupVkeyDijkstra =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf<CborDataItem>(vkeyEntry, vkeyEntry), tag = CborTag(CborSet.SET_TAG)),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        assertFailsWith<CborException> {
            CardanoWitnessSet.decode(dupVkeyDijkstra, CardanoEra.DIJKSTRA)
        }
        assertFailsWith<CborException> {
            CardanoWitnessSet.fromDataItem(
                Cbor.decodeFull(dupVkeyDijkstra, CardanoEra.DIJKSTRA.decoderConfig),
                CardanoEra.DIJKSTRA,
            )
        }

        val dupBootDijkstra =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(2) to CborArray(mutableListOf<CborDataItem>(bootEntry, bootEntry), tag = CborTag(CborSet.SET_TAG)),
                    ),
                ),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        assertFailsWith<CborException> {
            CardanoWitnessSet.decode(dupBootDijkstra, CardanoEra.DIJKSTRA)
        }
        assertFailsWith<CborException> {
            CardanoWitnessSet.fromDataItem(
                Cbor.decodeFull(dupBootDijkstra, CardanoEra.DIJKSTRA.decoderConfig),
                CardanoEra.DIJKSTRA,
            )
        }

        // Invalid witness byte lengths must be rejected without allocating hex strings
        val badSigLen =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to
                            CborArray(
                                mutableListOf<CborDataItem>(
                                    CborArray(mutableListOf(CborByteString(vkey), CborByteString(ByteArray(63)))),
                                ),
                                tag = CborTag(CborSet.SET_TAG),
                            ),
                    ),
                ),
                CardanoEra.CONWAY.encoderConfig,
            )
        assertFailsWith<CborException> {
            CardanoWitnessSet.decode(badSigLen, CardanoEra.CONWAY)
        }
    }

    @Test
    fun `Non-canonical KeepRaw slices and Tag 24 definite-length rules are preserved without re-encoding drift`() {
        val txIdHex = "01".repeat(32)
        val addrHex = "61" + "02".repeat(28)
        // Non-canonical PlutusData: overlong uint 7 (`1807`) inside Tag 24 (`d818 42 1807`)
        val nonCanonicalPlutusHex = "1807"
        // Non-canonical native script `[0, h'03..03']` encoded with overlong array length (`9802 00 581c ...`) inside `[0, nativeScript]`
        val keyHash28Hex = "03".repeat(28)
        val nonCanonicalScriptInnerHex = "8200980200581c$keyHash28Hex"
        val outHex =
            "a4" +
                "00581d$addrHex" +
                "011a001e8480" +
                "028201d81842$nonCanonicalPlutusHex" +
                "03d81858" + (nonCanonicalScriptInnerHex.length / 2).toByte().toHexString() + nonCanonicalScriptInnerHex
        val nonCanonicalBodyHex =
            "a3" +
                "00d9010281825820${txIdHex}00" +
                "0181$outHex" +
                "18021a00030d40" // key 2 encoded as 2-byte `18 02`, fee 200_000
        val nonCanonicalAuxHex = "a100646e6f7465" // `{0: "note"}`
        val fullTxHex = "84${nonCanonicalBodyHex}a0f5$nonCanonicalAuxHex"
        val fullTxBytes = fullTxHex.hexToByteArray()

        val streamedKr = CardanoTransactionReader.decode(fullTxBytes, CardanoEra.CONWAY)
        val streamed = streamedKr.value
        val ast =
            CardanoTransactionReader.fromDataItem(
                Cbor.decodeFull(fullTxBytes, CardanoEra.CONWAY.decoderConfig),
                CardanoEra.CONWAY,
            )

        assertContentEquals(fullTxBytes, streamedKr.rawBytes())
        assertEquals(nonCanonicalBodyHex, streamed.body.rawBytes().toHexString())
        assertEquals(nonCanonicalBodyHex, ast.body.rawBytes().toHexString())
        assertEquals(nonCanonicalAuxHex, streamed.auxiliaryData!!.rawBytes().toHexString())
        assertEquals(nonCanonicalAuxHex, ast.auxiliaryData!!.rawBytes().toHexString())

        val streamedInline = streamed.body.value.outputs.single().datumOption as DatumOption.Inline
        val astInline = ast.body.value.outputs.single().datumOption as DatumOption.Inline
        assertEquals(nonCanonicalPlutusHex, streamedInline.data.rawBytes().toHexString())
        assertEquals(nonCanonicalPlutusHex, astInline.data.rawBytes().toHexString())
        assertEquals(PlutusData.Int(BigInteger.valueOf(7)), streamedInline.data.value)

        val streamedScriptRef = streamed.body.value.outputs.single().scriptRef!!
        val astScriptRef = ast.body.value.outputs.single().scriptRef!!
        assertEquals(nonCanonicalScriptInnerHex, streamedScriptRef.rawBytes().toHexString())
        assertEquals(nonCanonicalScriptInnerHex, astScriptRef.rawBytes().toHexString())

        // Indefinite-length Tag 24 byte string inside HFC `[7, #6.24(_ h'...' _)]` must fail in Conway on both streaming and AST paths
        val chunkedTag24InnerHex =
            "d8185f44" +
                fullTxHex.substring(0, 8) +
                "58" +
                ((fullTxHex.length - 8) / 2).toByte().toHexString() +
                fullTxHex.substring(8) +
                "ff"
        val chunkedConwayHfcTxBytes = ("8207$chunkedTag24InnerHex").hexToByteArray()
        assertFailsWith<CborException> {
            CardanoTransactionReader.decode(chunkedConwayHfcTxBytes, CardanoEra.CONWAY)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromDataItem(
                Cbor.decodeFull(chunkedConwayHfcTxBytes, CardanoEra.CONWAY.decoderConfig),
                CardanoEra.CONWAY,
            )
        }
        // In Babbage (`[6, #6.24(_ h'...' _)]`), chunked Tag 24 unwraps cleanly on both streaming and AST paths
        val babbageBodyHex =
            "a3" +
                "0081825820${txIdHex}00" +
                "0181$outHex" +
                "18021a00030d40"
        val babbageFullTxHex = "84${babbageBodyHex}a0f5$nonCanonicalAuxHex"
        val babbageChunkedTag24Hex =
            "d8185f44" +
                babbageFullTxHex.substring(0, 8) +
                "58" +
                ((babbageFullTxHex.length - 8) / 2).toByte().toHexString() +
                babbageFullTxHex.substring(8) +
                "ff"
        val chunkedBabbageHfcTxBytes = ("8206$babbageChunkedTag24Hex").hexToByteArray()
        val babbageStreamed = CardanoTransactionReader.decode(chunkedBabbageHfcTxBytes, CardanoEra.BABBAGE).value
        val babbageAst =
            CardanoTransactionReader.fromDataItem(
                Cbor.decodeFull(chunkedBabbageHfcTxBytes, CardanoEra.BABBAGE.decoderConfig),
                CardanoEra.BABBAGE,
            )
        assertEquals(babbageAst, babbageStreamed)
    }

    @Test
    fun `rawFields and multiAsset are unmodifiable and retain zero block ByteArray or parent AST links`() {
        val conwayBlockBytes = buildSyntheticEraBlockAndHeaderBytes(CardanoEra.CONWAY, wrapHfc = true).first
        val streamedTxs = CardanoTransactionReader.decodeBlockTransactions(conwayBlockBytes)
        val astTxs =
            CardanoTransactionReader.fromBlockDataItem(
                Cbor.decodeFull(conwayBlockBytes, CardanoEra.CONWAY.decoderConfig),
            )

        // 1. Check heap graph BEFORE touching lazy rawFields entries
        assertNoReachableBufferReference(streamedTxs, conwayBlockBytes, "streamed before materializing rawFields")
        assertNoReachableBufferReference(astTxs, conwayBlockBytes, "ast before materializing rawFields")

        // 2. Check unmodifiability and materialize every rawFields and multiAsset entry
        for ((label, txs) in listOf("streamed" to streamedTxs, "ast" to astTxs)) {
            for (tx in txs) {
                val bodyFields = tx.body.value.rawFields
                assertTrue(bodyFields.isNotEmpty(), "$label body rawFields should not be empty")
                assertUnmodifiableMap(bodyFields, -999L, CborInteger(0))
                for ((_, v) in bodyFields) {
                    assertNull(cachedParentsOf(v), "$label body rawFields value retained cachedParents")
                }

                for (out in tx.body.value.outputs) {
                    if (out.rawFields.isNotEmpty()) {
                        assertUnmodifiableMap(out.rawFields, -999L, CborInteger(0))
                        for ((_, v) in out.rawFields) {
                            assertNull(cachedParentsOf(v), "$label output rawFields value retained cachedParents")
                        }
                    }
                    val ma = out.multiAsset
                    assertNotNull(ma, "$label expected multiAsset on synthetic Conway output")
                    assertNull(cachedParentsOf(ma), "$label multiAsset map retained cachedParents")
                    assertUnmodifiableCborMap(ma)
                    for ((policyKey, assetMapItem) in ma) {
                        assertNull(cachedParentsOf(policyKey), "$label multiAsset policyKey retained cachedParents")
                        assertNull(cachedParentsOf(assetMapItem), "$label multiAsset nested map retained cachedParents")
                        val assetMap = assetMapItem as CborMap
                        assertUnmodifiableCborMap(assetMap)
                        for ((assetKey, coinVal) in assetMap) {
                            assertNull(cachedParentsOf(assetKey), "$label multiAsset assetKey retained cachedParents")
                            assertNull(cachedParentsOf(coinVal), "$label multiAsset coinVal retained cachedParents")
                        }
                    }
                }
            }
        }

        // 3. Check heap graph AFTER materializing all rawFields & multiAsset entries
        assertNoReachableBufferReference(streamedTxs, conwayBlockBytes, "streamed after materializing rawFields")
        assertNoReachableBufferReference(astTxs, conwayBlockBytes, "ast after materializing rawFields")
    }

    // =========================================================================
    // Test fixtures & reflection heap/parity helpers
    // =========================================================================

    private fun writeCborByteStringHeader(
        out: ByteArrayOutputStream,
        length: Int,
    ) {
        when {
            length < 24 -> out.write(0x40 or length)
            length <= 0xff -> {
                out.write(0x58)
                out.write(length)
            }
            length <= 0xffff -> {
                out.write(0x59)
                out.write((length ushr 8) and 0xff)
                out.write(length and 0xff)
            }
            else -> {
                out.write(0x5a)
                out.write((length ushr 24) and 0xff)
                out.write((length ushr 16) and 0xff)
                out.write((length ushr 8) and 0xff)
                out.write(length and 0xff)
            }
        }
    }

    private fun wrapNestedBlockFetchEnvelope(
        layers: Int,
        innerPayload: ByteArray = byteArrayOf(0x82.toByte(), 0x07, 0x00),
    ): ByteArray {
        var current = innerPayload
        val out = ByteArrayOutputStream()
        repeat(layers) {
            out.reset()
            out.write(0x82) // 2-element array
            out.write(0x04) // BlockFetch MsgBlock tag 4
            out.write(0xd8) // Tag 24 (#6.24)
            out.write(0x18)
            writeCborByteStringHeader(out, current.size)
            out.write(current)
            current = out.toByteArray()
        }
        return current
    }

    private fun wrapNestedBareTag24Envelope(
        layers: Int,
        innerPayload: ByteArray = byteArrayOf(0x82.toByte(), 0x07, 0x00),
    ): ByteArray {
        var current = innerPayload
        val out = ByteArrayOutputStream()
        repeat(layers) {
            out.reset()
            out.write(0xd8) // Tag 24 (#6.24)
            out.write(0x18)
            writeCborByteStringHeader(out, current.size)
            out.write(current)
            current = out.toByteArray()
        }
        return current
    }

    private fun wrapChunkedTag24Bytes(innerBytes: ByteArray): ByteArray {
        val split = minOf(8, innerBytes.size)
        return ByteArrayOutputStream(innerBytes.size + 16).apply {
            write(0xd8)
            write(0x18)
            write(0x5f) // start indefinite-length byte string
            writeCborByteStringHeader(this, split)
            write(innerBytes, 0, split)
            writeCborByteStringHeader(this, innerBytes.size - split)
            write(innerBytes, split, innerBytes.size - split)
            write(0xff) // break
        }.toByteArray()
    }

    private fun wrapChunkedBlockFetchEnvelope(innerBytes: ByteArray): ByteArray {
        val chunkedTag24 = wrapChunkedTag24Bytes(innerBytes)
        return ByteArrayOutputStream(chunkedTag24.size + 2).apply {
            write(0x82)
            write(0x04)
            write(chunkedTag24)
        }.toByteArray()
    }

    private fun measureNativeScriptDepth(root: CardanoNativeScript): Int {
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
            for (child in children) {
                stack.addLast(child to (depth + 1))
            }
        }
        return maxDepth
    }

    private fun <K, V> assertUnmodifiableMap(
        map: Map<K, V>,
        sampleKey: K,
        sampleVal: V,
    ) {
        @Suppress("UNCHECKED_CAST")
        val mutableView = map as MutableMap<K, V>
        assertFailsWith<UnsupportedOperationException> {
            mutableView.put(sampleKey, sampleVal)
        }
        assertFailsWith<UnsupportedOperationException> {
            mutableView.clear()
        }
        if (mutableView.entries.isNotEmpty()) {
            val it = mutableView.entries.iterator()
            val entry = it.next()
            assertFailsWith<UnsupportedOperationException> {
                entry.setValue(sampleVal)
            }
            assertFailsWith<UnsupportedOperationException> {
                it.remove()
            }
        }
    }

    private fun assertUnmodifiableCborMap(map: CborMap) {
        val dummyKey = CborByteString(byteArrayOf(0x00))
        val dummyVal = CborInteger(1)
        assertFailsWith<UnsupportedOperationException> {
            map[dummyKey] = dummyVal
        }
        assertFailsWith<UnsupportedOperationException> {
            map.clear()
        }
    }

    private fun assertDetachedAndParentFree(
        txs: List<CardanoTransaction>,
        outerBlockBytes: ByteArray,
    ) {
        assertNoReachableBufferReference(txs, outerBlockBytes, "pre-access")
        for (tx in txs) {
            for ((_, v) in tx.body.value.rawFields) {
                assertNull(cachedParentsOf(v), "body rawFields entry retained cachedParents")
            }
            for (out in tx.body.value.outputs) {
                for ((_, v) in out.rawFields) {
                    assertNull(cachedParentsOf(v), "output rawFields entry retained cachedParents")
                }
                val ma = out.multiAsset
                if (ma != null) {
                    assertNull(cachedParentsOf(ma), "multiAsset retained cachedParents")
                    for ((pk, av) in ma) {
                        assertNull(cachedParentsOf(pk), "policyKey retained cachedParents")
                        assertNull(cachedParentsOf(av), "assetMap retained cachedParents")
                        if (av is CborMap) {
                            for ((ak, cv) in av) {
                                assertNull(cachedParentsOf(ak), "assetKey retained cachedParents")
                                assertNull(cachedParentsOf(cv), "coinVal retained cachedParents")
                            }
                        }
                    }
                }
            }
            tx.body.value.subTransactions?.forEach { subKr ->
                for ((_, v) in subKr.value.body.value.rawFields) {
                    assertNull(cachedParentsOf(v), "subTx rawFields entry retained cachedParents")
                }
            }
        }
        assertNoReachableBufferReference(txs, outerBlockBytes, "post-access")
    }

    private fun assertNoReachableBufferReference(
        root: Any,
        forbiddenBuffer: ByteArray,
        phase: String,
    ) {
        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Pair<Any, String>>()
        visited[root] = true
        queue.addLast(root to "root")

        while (queue.isNotEmpty()) {
            val (current, path) = queue.removeFirst()
            if (current === forbiddenBuffer) {
                throw AssertionError("Retained reference to outer ByteArray at $path ($phase)")
            }
            if (current is MemorySegment) {
                val base = current.heapBase().orElse(null)
                assertFalse(
                    base === forbiddenBuffer,
                    "MemorySegment heapBase pins outer ByteArray at $path ($phase)",
                )
                continue
            }
            val cls = current.javaClass
            if (cls == String::class.java ||
                cls == BigInteger::class.java ||
                cls.isEnum ||
                cls == Class::class.java ||
                cls == IntArray::class.java ||
                cls == LongArray::class.java ||
                cls == ShortArray::class.java ||
                cls == DoubleArray::class.java ||
                cls == FloatArray::class.java ||
                cls == BooleanArray::class.java ||
                cls == CharArray::class.java ||
                cls == ByteArray::class.java
            ) {
                continue
            }
            if (cls.isArray) {
                val len = ReflectArray.getLength(current)
                for (i in 0 until len) {
                    val elem = ReflectArray.get(current, i) ?: continue
                    if (visited.put(elem, true) == null) {
                        queue.addLast(elem to "$path[$i]")
                    }
                }
                continue
            }
            val pkg = cls.packageName
            if (pkg.startsWith("java.lang.ref") || pkg.startsWith("jdk.internal.ref") || pkg.startsWith("sun.")) {
                continue
            }
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                val cPkg = c.packageName
                if (!cPkg.startsWith("java.") || cPkg.startsWith("java.util") || cPkg.startsWith("java.nio")) {
                    for (field in c.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        if (!field.trySetAccessible()) continue
                        val child = field.get(current) ?: continue
                        if (visited.put(child, true) == null) {
                            queue.addLast(child to "$path.${field.name}")
                        }
                    }
                }
                c = c.superclass
            }
        }
    }

    private fun assertBlockTransactionsParity(
        expected: List<CardanoTransaction>,
        actual: List<CardanoTransaction>,
        context: String = "block",
    ) {
        assertEquals(expected.size, actual.size, "$context tx count")
        for (i in expected.indices) {
            assertTransactionParity(expected[i], actual[i], "$context.tx[$i]")
        }
    }

    private fun assertTransactionParity(
        expected: CardanoTransaction,
        actual: CardanoTransaction,
        context: String,
    ) {
        assertEquals(expected, actual, "$context model equality")
        assertContentEquals(expected.body.rawBytes(), actual.body.rawBytes(), "$context body KeepRaw bytes")
        if (expected.auxiliaryData != null || actual.auxiliaryData != null) {
            val expectedAux = assertNotNull(expected.auxiliaryData)
            val actualAux = assertNotNull(actual.auxiliaryData)
            assertContentEquals(
                expectedAux.rawBytes(),
                actualAux.rawBytes(),
                "$context auxiliaryData KeepRaw bytes",
            )
        }
        for (j in expected.body.value.outputs.indices) {
            val eo = expected.body.value.outputs[j]
            val ao = actual.body.value.outputs[j]
            val ed = eo.datumOption
            val ad = ao.datumOption
            if (ed is DatumOption.Inline && ad is DatumOption.Inline) {
                assertContentEquals(
                    ed.data.rawBytes(),
                    ad.data.rawBytes(),
                    "$context.out[$j] inline datum KeepRaw bytes",
                )
            }
            if (eo.scriptRef != null || ao.scriptRef != null) {
                val es = assertNotNull(eo.scriptRef)
                val asRef = assertNotNull(ao.scriptRef)
                assertContentEquals(
                    es.rawBytes(),
                    asRef.rawBytes(),
                    "$context.out[$j] scriptRef KeepRaw bytes",
                )
            }
        }
    }

    private fun buildStandaloneTransactionBytes(
        era: CardanoEra,
        tx: CardanoTransaction,
    ): ByteArray {
        val bodyItem = tx.body.toDataItem()
        val witMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>().apply {
                    if (tx.witnessSet.vkeyWitnessCount > 0) {
                        val list = mutableListOf<CborDataItem>()
                        repeat(tx.witnessSet.vkeyWitnessCount) { idx ->
                            list.add(
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborByteString(ByteArray(32) { (idx + 1).toByte() }),
                                        CborByteString(ByteArray(64) { (idx + 2).toByte() }),
                                    ),
                                ),
                            )
                        }
                        val setTag = if (era >= CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null
                        put(CborInteger(0), CborArray(list, tag = setTag))
                    }
                },
            )
        val auxItem = tx.auxiliaryData?.toDataItem() ?: CborSimpleValue(CborSimpleValueType.NULL)
        val arr =
            if (era == CardanoEra.DIJKSTRA && !tx.isValid) {
                CborArray(
                    mutableListOf(
                        bodyItem,
                        witMap,
                        auxItem,
                        CborSimpleValue(CborSimpleValueType.FALSE),
                    ),
                )
            } else if (era >= CardanoEra.ALONZO) {
                CborArray(
                    mutableListOf(
                        bodyItem,
                        witMap,
                        CborSimpleValue(if (tx.isValid) CborSimpleValueType.TRUE else CborSimpleValueType.FALSE),
                        auxItem,
                    ),
                )
            } else {
                CborArray(mutableListOf(bodyItem, witMap, auxItem))
            }
        return Cbor.encodeToByteArray(arr, era.encoderConfig)
    }

    private fun buildSyntheticEraBlockAndHeaderBytes(
        era: CardanoEra,
        wrapHfc: Boolean,
    ): Pair<ByteArray, ByteArray> {
        val txId1 = ByteArray(32) { (0x10 + it).toByte() }
        val txId2 = ByteArray(32) { (0x40 + it).toByte() }
        val addr = ByteArray(29) { (0x61 + (it and 0x07)).toByte() }
        val policy = ByteArray(28) { (0x70 + it).toByte() }
        val setTag = if (era >= CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null

        val multiAsset =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborByteString(policy) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborByteString("TOK".encodeToByteArray()) to CborInteger(1_234L),
                            ),
                        ),
                ),
            )
        val amountItem: CborDataItem =
            if (era >= CardanoEra.MARY) {
                CborArray(mutableListOf<CborDataItem>(CborInteger(2_500_000L), multiAsset))
            } else {
                CborInteger(2_500_000L)
            }

        val outItem: CborDataItem =
            if (era >= CardanoEra.BABBAGE) {
                val datumBytes =
                    PlutusData.Map(
                        listOf<Pair<PlutusData, PlutusData>>(
                            PlutusData.Bytes(byteArrayOf(1, 2)) to PlutusData.Int(BigInteger.TEN),
                        ),
                    ).encodeToByteArray()
                val nativeScriptItem =
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(0),
                            CborArray(
                                mutableListOf<CborDataItem>(
                                    CborInteger(0),
                                    CborByteString(ByteArray(28) { 0x22 }),
                                ),
                            ),
                        ),
                    )
                val scriptRefBytes = Cbor.encodeToByteArray(nativeScriptItem, era.encoderConfig)
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborByteString(addr),
                        CborInteger(1) to amountItem,
                        CborInteger(2) to CborArray(mutableListOf(CborInteger(1), KeepRaw.encodeTag24(datumBytes))),
                        CborInteger(3) to KeepRaw.encodeTag24(scriptRefBytes),
                    ),
                )
            } else if (era == CardanoEra.ALONZO) {
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborByteString(addr),
                        amountItem,
                        CborByteString(ByteArray(32) { 0x33 }),
                    ),
                )
            } else {
                CborArray(mutableListOf<CborDataItem>(CborByteString(addr), amountItem))
            }

        fun makeBody(txId: ByteArray, feeVal: Long): CborMap {
            val fields = linkedMapOf<CborDataItem, CborDataItem>()
            fields[CborInteger(0)] =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                    ),
                    tag = setTag,
                )
            fields[CborInteger(1)] = CborArray(mutableListOf(outItem))
            fields[CborInteger(2)] = CborInteger(feeVal)
            fields[CborInteger(3)] = CborInteger(99_999L)
            if (era >= CardanoEra.ALLEGRA) {
                fields[CborInteger(8)] = CborInteger(10_000L)
            }
            if (era >= CardanoEra.ALONZO) {
                fields[CborInteger(11)] = CborByteString(ByteArray(32) { 0x44 })
                if (era < CardanoEra.DIJKSTRA) {
                    fields[CborInteger(14)] =
                        CborArray(
                            mutableListOf<CborDataItem>(CborByteString(ByteArray(28) { 0x55 })),
                            tag = setTag,
                        )
                } else {
                    fields[CborInteger(14)] =
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf<CborDataItem>(CborInteger(0), CborByteString(ByteArray(28) { 0x55 }))),
                            ),
                            tag = setTag,
                        )
                }
            }
            if (era >= CardanoEra.BABBAGE) {
                fields[CborInteger(18)] =
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(1))),
                        ),
                        tag = setTag,
                    )
            }
            if (era >= CardanoEra.CONWAY) {
                fields[CborInteger(21)] = CborInteger(10_000_000L)
                fields[CborInteger(22)] = CborInteger(50_000L)
            }
            return CborMap(fields)
        }

        val wit1 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>().apply {
                    put(
                        CborInteger(0),
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborByteString(ByteArray(32) { 0x11 }),
                                        CborByteString(ByteArray(64) { 0x22 }),
                                    ),
                                ),
                            ),
                            tag = setTag,
                        ),
                    )
                    put(
                        CborInteger(1),
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborInteger(1),
                                        CborArray(
                                            mutableListOf<CborDataItem>(
                                                CborArray(
                                                    mutableListOf<CborDataItem>(
                                                        CborInteger(0),
                                                        CborByteString(ByteArray(28) { 0x77 }),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                            tag = setTag,
                        ),
                    )
                    if (era >= CardanoEra.ALONZO) {
                        val redeemer =
                            if (era >= CardanoEra.CONWAY) {
                                CborMap(
                                    linkedMapOf<CborDataItem, CborDataItem>(
                                        CborArray(mutableListOf<CborDataItem>(CborInteger(RedeemerTag.SPEND.tagId.toLong()), CborInteger(0))) to
                                            CborArray(
                                                mutableListOf<CborDataItem>(
                                                    CborInteger(99),
                                                    CborArray(mutableListOf<CborDataItem>(CborInteger(1000), CborInteger(2000))),
                                                ),
                                            ),
                                    ),
                                )
                            } else {
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborArray(
                                            mutableListOf<CborDataItem>(
                                                CborInteger(RedeemerTag.SPEND.tagId.toLong()),
                                                CborInteger(0),
                                                CborInteger(99),
                                                CborArray(mutableListOf<CborDataItem>(CborInteger(1000), CborInteger(2000))),
                                            ),
                                        ),
                                    ),
                                )
                            }
                        put(CborInteger(5), redeemer)
                    }
                },
            )
        val wit2 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborByteString(ByteArray(32) { 0x33 }),
                                        CborByteString(ByteArray(64) { 0x44 }),
                                    ),
                                ),
                            ),
                            tag = setTag,
                        ),
                ),
            )

        val aux0: CborDataItem =
            if (era >= CardanoEra.ALONZO) {
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to
                            CborMap(
                                linkedMapOf<CborDataItem, CborDataItem>(
                                    CborInteger(674) to CborTextString("hello $era"),
                                ),
                            ),
                    ),
                    tag = CborTag(CborTag.EXPLICIT_MAP),
                )
            } else {
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(674) to CborTextString("hello $era"),
                    ),
                )
            }

        val headerBody =
            if (era >= CardanoEra.DIJKSTRA) {
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(42),
                        CborInteger(1_000),
                        CborByteString(ByteArray(32) { 0x01 }),
                        CborByteString(ByteArray(32) { 0x02 }),
                        CborByteString(ByteArray(32) { 0x03 }),
                        CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(64)), CborByteString(ByteArray(80)))),
                        CborInteger(4096),
                        CborByteString(ByteArray(32) { 0x04 }),
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborByteString(ByteArray(32) { 0x05 }),
                                CborInteger(1),
                                CborInteger(100),
                                CborByteString(ByteArray(64) { 0x06 }),
                            ),
                        ),
                        CborArray(mutableListOf<CborDataItem>(CborInteger(12), CborInteger(0))),
                        CborSimpleValue(CborSimpleValueType.FALSE),
                        CborSimpleValue(CborSimpleValueType.NULL),
                    ),
                )
            } else if (era >= CardanoEra.BABBAGE) {
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(42),
                        CborInteger(1_000),
                        CborByteString(ByteArray(32) { 0x01 }),
                        CborByteString(ByteArray(32) { 0x02 }),
                        CborByteString(ByteArray(32) { 0x03 }),
                        CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(64)), CborByteString(ByteArray(80)))),
                        CborInteger(4096),
                        CborByteString(ByteArray(32) { 0x04 }),
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborByteString(ByteArray(32) { 0x05 }),
                                CborInteger(1),
                                CborInteger(100),
                                CborByteString(ByteArray(64) { 0x06 }),
                            ),
                        ),
                        CborArray(mutableListOf<CborDataItem>(CborInteger(10), CborInteger(0))),
                    ),
                )
            } else {
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(42),
                        CborInteger(1_000),
                        CborByteString(ByteArray(32) { 0x01 }),
                        CborByteString(ByteArray(32) { 0x02 }),
                        CborByteString(ByteArray(32) { 0x03 }),
                        CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(64)), CborByteString(ByteArray(80)))),
                        CborArray(mutableListOf<CborDataItem>(CborByteString(ByteArray(64)), CborByteString(ByteArray(80)))),
                        CborInteger(4096),
                        CborByteString(ByteArray(32) { 0x04 }),
                        CborByteString(ByteArray(32) { 0x05 }),
                        CborInteger(1),
                        CborInteger(100),
                        CborByteString(ByteArray(64) { 0x06 }),
                        CborInteger(6),
                        CborInteger(0),
                    ),
                )
            }
        val header = CborArray(mutableListOf<CborDataItem>(headerBody, CborByteString(ByteArray(448) { 0x07 })))
        val txBodies = CborArray(mutableListOf<CborDataItem>(makeBody(txId1, 170_000L), makeBody(txId2, 185_000L)))
        val txWits = CborArray(mutableListOf<CborDataItem>(wit1, wit2))
        val auxMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(0) to aux0))

        val unwrappedBlock =
            if (era == CardanoEra.DIJKSTRA) {
                val dTx1 =
                    CborArray(
                        mutableListOf<CborDataItem>(
                            makeBody(txId1, 170_000L),
                            wit1,
                            aux0,
                            CborSimpleValue(CborSimpleValueType.TRUE),
                        ),
                    )
                val dTx2 =
                    CborArray(
                        mutableListOf<CborDataItem>(
                            makeBody(txId2, 185_000L),
                            wit2,
                            CborSimpleValue(CborSimpleValueType.NULL),
                            CborSimpleValue(CborSimpleValueType.FALSE),
                        ),
                    )
                CborArray(
                    mutableListOf<CborDataItem>(
                        header,
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf<CborDataItem>(dTx1, dTx2)),
                                CborSimpleValue(CborSimpleValueType.NULL),
                                CborSimpleValue(CborSimpleValueType.NULL),
                            ),
                        ),
                    ),
                )
            } else if (era >= CardanoEra.ALONZO) {
                CborArray(
                    mutableListOf<CborDataItem>(
                        header,
                        txBodies,
                        txWits,
                        auxMap,
                        CborArray(mutableListOf<CborDataItem>(CborInteger(1))), // tx index 1 marked invalid!
                    ),
                )
            } else {
                CborArray(mutableListOf<CborDataItem>(header, txBodies, txWits, auxMap))
            }

        val hfcTag =
            when (era) {
                CardanoEra.SHELLEY -> 2
                CardanoEra.ALLEGRA -> 3
                CardanoEra.MARY -> 4
                CardanoEra.ALONZO -> 5
                CardanoEra.BABBAGE -> 6
                CardanoEra.CONWAY -> 7
                CardanoEra.DIJKSTRA -> 8
                CardanoEra.BYRON -> error("Unsupported")
            }
        val headerChainSyncTag = hfcTag - 1
        val headerEnv =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(headerChainSyncTag.toLong()),
                    KeepRaw.encodeTag24(Cbor.encodeToByteArray(header, era.encoderConfig)),
                ),
            )
        val topItem =
            if (wrapHfc) {
                CborArray(mutableListOf<CborDataItem>(CborInteger(hfcTag.toLong()), unwrappedBlock))
            } else {
                unwrappedBlock
            }
        return Cbor.encodeToByteArray(topItem, era.encoderConfig) to
            Cbor.encodeToByteArray(headerEnv, era.encoderConfig)
    }

    @Test
    fun `Truncated transaction body, sub-transaction body, and map output fail with CborException offsets`() {
        val txIdHex = "11".repeat(32)
        val addrHex = "61" + "22".repeat(28)
        val validOutHex = "a200581d${addrHex}011a001e8480"
        val validBodyHex =
            "a3" +
                "00d9010281825820${txIdHex}00" +
                "0181$validOutHex" +
                "021a00029810"
        val validBodyBytes = validBodyHex.hexToByteArray()
        assertEquals(170_000L.toBigInteger(), CardanoTxBody.decodeKeepRaw(validBodyBytes, CardanoEra.CONWAY).value.fee)

        // 1. Truncate body map at missing entry, after untagged int key, mid-output map, and after non-int key
        val truncatedBodyCases =
            listOf(
                // Definite 3-entry map cut off right after entry 2 (missing key 3)
                validBodyHex.substring(0, validBodyHex.length - 12),
                // Cut off immediately after integer key `02` (missing fee value)
                validBodyHex.substring(0, validBodyHex.length - 10),
                // Cut off inside post-Alonzo map output right after key `01` (missing coin value)
                "a300d9010281825820${txIdHex}000181a200581d${addrHex}01",
                // Indefinite-length body map with non-integer array key `[1]` (`8101`) missing its value
                "bf8101",
                // Indefinite-length body map with non-integer boolean key `true` (`f5`) missing its value
                "bff5",
                // Indefinite-length body map with tagged integer key `#6.0(0)` (`c000`) missing its value
                "bfc000",
                // Indefinite-length map output with non-integer array key `[1]` (`8101`) missing its value
                "a300d9010281825820${txIdHex}000181bf8101",
            )
        for (hex in truncatedBodyCases) {
            val bytes = hex.hexToByteArray()
            val ex =
                assertFailsWith<CborException>("Expected CborException for truncated body hex=$hex") {
                    CardanoTxBody.decodeKeepRaw(bytes, CardanoEra.CONWAY)
                }
            assertEquals(bytes.size.toLong(), ex.offset, "Expected EOF offset for truncated body hex=$hex")
        }

        // 2. Truncated Dijkstra sub-transaction body map inside outer key 23 (`sub_transactions`)
        val truncatedSubTxHex =
            "a4" +
                "00d9010281825820${txIdHex}00" +
                "0181$validOutHex" +
                "021a00029810" +
                // key 23 (`17`) -> 1-element array -> 3-tuple `[sub_tx_body, witness_set, aux]` truncated inside sub_tx_body after key `0f`
                "178183a200d9010281825820${txIdHex}010f"
        val truncatedSubTxBytes = truncatedSubTxHex.hexToByteArray()
        val subEx =
            assertFailsWith<CborException> {
                CardanoTxBody.decodeKeepRaw(truncatedSubTxBytes, CardanoEra.DIJKSTRA)
            }
        assertEquals(truncatedSubTxBytes.size.toLong(), subEx.offset)

        // 3. Empty body reports offset 0L, and era/sub-tx key guards reject disallowed keys
        val emptyEx =
            assertFailsWith<CborException> {
                CardanoTxBody.decodeKeepRaw(byteArrayOf(), CardanoEra.CONWAY)
            }
        assertEquals(0L, emptyEx.offset)

        for (dijkstraOnlyKey in 23L..27L) {
            val keyHex = (if (dijkstraOnlyKey < 24L) "" else "18") + dijkstraOnlyKey.toByte().toHexString()
            val badConwayBytes =
                (
                    "a4" +
                        "00d9010281825820${txIdHex}00" +
                        "0181$validOutHex" +
                        "021a00029810" +
                        "${keyHex}a0"
                ).hexToByteArray()
            assertFailsWith<CborException> {
                CardanoTxBody.decodeKeepRaw(badConwayBytes, CardanoEra.CONWAY)
            }
        }

        val forbiddenSubTxFeeHex =
            "a4" +
                "00d9010281825820${txIdHex}00" +
                "0181$validOutHex" +
                "021a00029810" +
                // sub_transaction_body containing forbidden top-level key 2 (`fee`)
                "17d901028183a300d9010281825820${txIdHex}010181${validOutHex}0201a0f6"
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(forbiddenSubTxFeeHex.hexToByteArray(), CardanoEra.DIJKSTRA)
        }
    }

    @Test
    fun `Bootstrap witness chainCode length rules match era across Shelley through Dijkstra`() {
        val pubKey = ByteArray(32) { (0x10 + it).toByte() }
        val sig = ByteArray(64) { (0x30 + it).toByte() }
        val attrs = byteArrayOf(0xa0.toByte())

        fun encodeBootstrapWitnessSet(
            era: CardanoEra,
            chainCodes: List<ByteArray>,
        ): ByteArray {
            val entries =
                chainCodes.mapTo(mutableListOf<CborDataItem>()) { cc ->
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborByteString(pubKey),
                            CborByteString(sig),
                            CborByteString(cc),
                            CborByteString(attrs),
                        ),
                    )
                }
            val setTag = if (era >= CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null
            val witMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(2) to CborArray(entries, tag = setTag),
                    ),
                )
            return Cbor.encodeToByteArray(witMap, era.encoderConfig)
        }

        // Shelley..Conway accept arbitrary-length chainCode bstrs and count duplicates
        val preDijkstraEras =
            listOf(
                CardanoEra.SHELLEY,
                CardanoEra.ALLEGRA,
                CardanoEra.MARY,
                CardanoEra.ALONZO,
                CardanoEra.BABBAGE,
                CardanoEra.CONWAY,
            )
        for (era in preDijkstraEras) {
            for (ccLen in listOf(0, 16, 32, 48)) {
                val singleBytes = encodeBootstrapWitnessSet(era, listOf(ByteArray(ccLen) { 0x5a }))
                val streamed = CardanoWitnessSet.decode(singleBytes, era)
                val ast = CardanoWitnessSet.fromDataItem(Cbor.decodeFull(singleBytes, era.decoderConfig), era)
                assertEquals(1, streamed.bootstrapWitnessCount, "$era ccLen=$ccLen streamed count")
                assertEquals(ast, streamed, "$era ccLen=$ccLen parity")
            }

            val dupShortCc = ByteArray(16) { 0x7b }
            val dupBytes = encodeBootstrapWitnessSet(era, listOf(dupShortCc, dupShortCc))
            val streamedDup = CardanoWitnessSet.decode(dupBytes, era)
            val astDup = CardanoWitnessSet.fromDataItem(Cbor.decodeFull(dupBytes, era.decoderConfig), era)
            assertEquals(2, streamedDup.bootstrapWitnessCount, "$era duplicate short chainCode count")
            assertEquals(astDup, streamedDup, "$era duplicate short chainCode parity")
        }

        // Dijkstra requires exactly 32-byte chainCode on both streaming and AST paths
        val validDijkstraBytes = encodeBootstrapWitnessSet(CardanoEra.DIJKSTRA, listOf(ByteArray(32) { 0x5a }))
        val dijkstraStreamed = CardanoWitnessSet.decode(validDijkstraBytes, CardanoEra.DIJKSTRA)
        val dijkstraAst =
            CardanoWitnessSet.fromDataItem(
                Cbor.decodeFull(validDijkstraBytes, CardanoEra.DIJKSTRA.decoderConfig),
                CardanoEra.DIJKSTRA,
            )
        assertEquals(1, dijkstraStreamed.bootstrapWitnessCount)
        assertEquals(dijkstraAst, dijkstraStreamed)

        for (badLen in listOf(0, 16, 31, 33)) {
            val badDijkstraBytes = encodeBootstrapWitnessSet(CardanoEra.DIJKSTRA, listOf(ByteArray(badLen) { 0x5a }))
            assertFailsWith<CborException>("Dijkstra streaming should reject chainCode length $badLen") {
                CardanoWitnessSet.decode(badDijkstraBytes, CardanoEra.DIJKSTRA)
            }
            assertFailsWith<CborException>("Dijkstra AST should reject chainCode length $badLen") {
                CardanoWitnessSet.fromDataItem(
                    Cbor.decodeFull(badDijkstraBytes, CardanoEra.DIJKSTRA.decoderConfig),
                    CardanoEra.DIJKSTRA,
                )
            }
        }
    }

    @Test
    fun `64-bit rawFields keys outside Int range use detached lazy map with parity and zero buffer retention`() {
        val txId = ByteArray(32) { (0x20 + it).toByte() }
        val addr = ByteArray(29) { (0x61 + (it and 0x07)).toByte() }
        val highKey = Int.MAX_VALUE.toLong() + 42L
        val maxKey = Long.MAX_VALUE
        val minKey = Long.MIN_VALUE

        val outItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborByteString(addr),
                    CborInteger(1) to CborInteger(2_000_000L),
                    CborInteger(highKey) to CborTextString("out-high"),
                    CborInteger(minKey) to CborInteger(77L),
                ),
            )
        val subBodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(1))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outItem)),
                    CborInteger(15) to CborInteger(1),
                    CborInteger(maxKey) to CborTextString("sub-max"),
                ),
            )
        val subTxItem =
            CborArray(
                mutableListOf<CborDataItem>(
                    subBodyItem,
                    CborMap(linkedMapOf()),
                    CborSimpleValue(CborSimpleValueType.NULL),
                ),
            )
        val bodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf<CborDataItem>(
                                CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                            ),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outItem)),
                    CborInteger(2) to CborInteger(180_000L),
                    CborInteger(23) to CborArray(mutableListOf<CborDataItem>(subTxItem)),
                    CborInteger(maxKey) to CborTextString("body-max"),
                    CborInteger(minKey) to CborArray(mutableListOf<CborDataItem>(CborInteger(1), CborInteger(2))),
                ),
            )
        val txTuple =
            CborArray(
                mutableListOf<CborDataItem>(
                    bodyItem,
                    CborMap(linkedMapOf()),
                    CborSimpleValue(CborSimpleValueType.NULL),
                    CborSimpleValue(CborSimpleValueType.TRUE),
                ),
            )
        val txBytes = Cbor.encodeToByteArray(txTuple, CardanoEra.DIJKSTRA.encoderConfig)

        val streamedKr = CardanoTransactionReader.decode(txBytes, CardanoEra.DIJKSTRA)
        val streamed = streamedKr.value
        val ast =
            CardanoTransactionReader.fromDataItem(
                Cbor.decodeFull(txBytes, CardanoEra.DIJKSTRA.decoderConfig),
                CardanoEra.DIJKSTRA,
            )

        assertNoReachableBufferReference(streamed, txBytes, "64-bit lazy map before materialization")

        val bodyRaw = streamed.body.value.rawFields
        assertTrue(bodyRaw.containsKey(maxKey))
        assertTrue(bodyRaw.containsKey(minKey))
        assertFalse(bodyRaw.containsKey(999_999L))
        assertEquals(CborTextString("body-max"), bodyRaw[maxKey])
        assertNull(bodyRaw[999_999L])
        assertUnmodifiableMap(bodyRaw, 123_456L, CborInteger(0))

        val outRaw = streamed.body.value.outputs.single().rawFields
        assertEquals(CborTextString("out-high"), outRaw[highKey])
        assertEquals(CborInteger(77L), outRaw[minKey])
        assertUnmodifiableMap(outRaw, 123_456L, CborInteger(0))

        val subRaw = streamed.body.value.subTransactions!!.single().value.body.value.rawFields
        assertEquals(CborTextString("sub-max"), subRaw[maxKey])
        assertUnmodifiableMap(subRaw, 123_456L, CborInteger(0))

        assertEquals(ast, streamed)
        assertDetachedAndParentFree(listOf(streamed), txBytes)
    }

    // =========================================================================
    // Isolated output slices, zero-AST hashCode/equals, and indexed rawFields
    // =========================================================================

    private val abstractLazyMapClass: Class<*> =
        Class.forName("technology.westberg.kotlinx.cbor.cardano.ledger.CardanoStreamDecoders\$AbstractLazyRawFieldsMap")

    private val lazyDecodedValuesField =
        abstractLazyMapClass.getDeclaredField("decodedValues").apply {
            isAccessible = true
        }

    private val lazyBackingBytesField =
        abstractLazyMapClass.getDeclaredField("backingBytes").apply {
            isAccessible = true
        }

    private val lazyHashCachedField =
        abstractLazyMapClass.getDeclaredField("hashCached").apply {
            isAccessible = true
        }

    private val compactKeyIndexField =
        Class
            .forName("technology.westberg.kotlinx.cbor.cardano.ledger.CardanoStreamDecoders\$CompactIntLazyRawFieldsMap")
            .getDeclaredField("keyIndex")
            .apply {
                isAccessible = true
            }

    private val detachedKeyIndexField =
        Class
            .forName("technology.westberg.kotlinx.cbor.cardano.ledger.CardanoStreamDecoders\$LazyDetachedRawFieldsMap")
            .getDeclaredField("keyIndex")
            .apply {
                isAccessible = true
            }

    private fun lazyDecodedValuesOf(rawFields: Map<Long, CborDataItem>): Array<*>? {
        assertTrue(abstractLazyMapClass.isInstance(rawFields), "Expected lazy rawFields map, got ${rawFields.javaClass.name}")
        return lazyDecodedValuesField.get(rawFields) as Array<*>?
    }

    private fun lazyBackingBytesOf(rawFields: Map<Long, CborDataItem>): ByteArray? {
        assertTrue(abstractLazyMapClass.isInstance(rawFields), "Expected lazy rawFields map, got ${rawFields.javaClass.name}")
        return lazyBackingBytesField.get(rawFields) as ByteArray?
    }

    private fun isLazyHashCached(rawFields: Map<Long, CborDataItem>): Boolean {
        assertTrue(abstractLazyMapClass.isInstance(rawFields), "Expected lazy rawFields map, got ${rawFields.javaClass.name}")
        return lazyHashCachedField.getBoolean(rawFields)
    }

    private fun collectReachableByteArrays(root: Any): List<ByteArray> {
        val visited = IdentityHashMap<Any, Boolean>()
        val found = IdentityHashMap<ByteArray, Boolean>()
        val queue = ArrayDeque<Any>()
        visited[root] = true
        queue.addLast(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current is ByteArray) {
                found[current] = true
                continue
            }
            if (current is MemorySegment) {
                val base = current.heapBase().orElse(null)
                if (base is ByteArray) {
                    found[base] = true
                }
                continue
            }
            val cls = current.javaClass
            if (cls == String::class.java ||
                cls == BigInteger::class.java ||
                cls.isEnum ||
                cls == Class::class.java ||
                cls == IntArray::class.java ||
                cls == LongArray::class.java ||
                cls == ShortArray::class.java ||
                cls == DoubleArray::class.java ||
                cls == FloatArray::class.java ||
                cls == BooleanArray::class.java ||
                cls == CharArray::class.java
            ) {
                continue
            }
            if (cls.isArray) {
                val len = ReflectArray.getLength(current)
                for (i in 0 until len) {
                    val elem = ReflectArray.get(current, i) ?: continue
                    if (visited.put(elem, true) == null) {
                        queue.addLast(elem)
                    }
                }
                continue
            }
            val pkg = cls.packageName
            if (pkg.startsWith("java.lang.ref") || pkg.startsWith("jdk.internal.ref") || pkg.startsWith("sun.")) {
                continue
            }
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                val cPkg = c.packageName
                if (!cPkg.startsWith("java.") || cPkg.startsWith("java.util") || cPkg.startsWith("java.nio")) {
                    for (field in c.declaredFields) {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        if (!field.trySetAccessible()) continue
                        val child = field.get(current) ?: continue
                        if (visited.put(child, true) == null) {
                            queue.addLast(child)
                        }
                    }
                }
                c = c.superclass
            }
        }
        return found.keys.toList()
    }

    @Test
    fun `Retained post-Alonzo CardanoTxOutput isolates own wire slice and retains zero parent body bytes`() {
        assertFailsWith<ClassNotFoundException>("ByteSliceHolder must be removed") {
            Class.forName("technology.westberg.kotlinx.cbor.cardano.ledger.CardanoStreamDecoders\$ByteSliceHolder")
        }

        val txId = ByteArray(32) { (0x10 + it).toByte() }
        val addr1 = ByteArray(29) { (0x61 + (it and 0x07)).toByte() }
        val addr2 = ByteArray(29) { (0x71 + (it and 0x07)).toByte() }
        val hugeBodyPayload = ByteArray(32_768) { (it and 0xff).toByte() }
        val hugeSubBodyPayload = ByteArray(24_576) { ((it * 3) and 0xff).toByte() }

        for (era in listOf(CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            val setTag = if (era >= CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null
            val out1Item =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborByteString(addr1),
                        CborInteger(1) to CborInteger(1_500_000L),
                        CborInteger(99) to CborTextString("utxo-meta-1"),
                    ),
                )
            val out2Item =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborByteString(addr2),
                        CborInteger(1) to CborInteger(2_500_000L),
                        CborInteger(99) to CborTextString("utxo-meta-2"),
                    ),
                )
            val subOutItem =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborByteString(addr1),
                        CborInteger(1) to CborInteger(3_500_000L),
                        CborInteger(105) to CborTextString("sub-utxo-meta"),
                    ),
                )

            val bodyFields = linkedMapOf<CborDataItem, CborDataItem>()
            bodyFields[CborInteger(0)] =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                    ),
                    tag = setTag,
                )
            bodyFields[CborInteger(1)] = CborArray(mutableListOf<CborDataItem>(out1Item, out2Item))
            bodyFields[CborInteger(2)] = CborInteger(200_000L)
            bodyFields[CborInteger(777)] = CborByteString(hugeBodyPayload)

            if (era == CardanoEra.DIJKSTRA) {
                val subBodyItem =
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(0) to
                                CborArray(
                                    mutableListOf<CborDataItem>(
                                        CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(1))),
                                    ),
                                    tag = setTag,
                                ),
                            CborInteger(1) to CborArray(mutableListOf<CborDataItem>(subOutItem)),
                            CborInteger(15) to CborInteger(1),
                            CborInteger(888) to CborByteString(hugeSubBodyPayload),
                        ),
                    )
                val subTxItem =
                    CborArray(
                        mutableListOf<CborDataItem>(
                            subBodyItem,
                            CborMap(linkedMapOf()),
                            CborSimpleValue(CborSimpleValueType.NULL),
                        ),
                    )
                bodyFields[CborInteger(23)] = CborArray(mutableListOf<CborDataItem>(subTxItem))
            }

            val txTuple =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborMap(bodyFields),
                        CborMap(linkedMapOf()),
                        if (era == CardanoEra.DIJKSTRA) {
                            CborSimpleValue(CborSimpleValueType.NULL)
                        } else {
                            CborSimpleValue(CborSimpleValueType.TRUE)
                        },
                        if (era == CardanoEra.DIJKSTRA) {
                            CborSimpleValue(CborSimpleValueType.TRUE)
                        } else {
                            CborSimpleValue(CborSimpleValueType.NULL)
                        },
                    ),
                )
            val txBytes = Cbor.encodeToByteArray(txTuple, era.encoderConfig)
            val streamedTx = CardanoTransactionReader.decode(txBytes, era).value

            val parentBodyBacking = assertNotNull(lazyBackingBytesOf(streamedTx.body.value.rawFields))
            assertTrue(parentBodyBacking.size > 32_768, "$era expected large parent body backing slice")
            val bodyKeepRawBuffers = collectReachableByteArrays(streamedTx.body)

            val outputs = streamedTx.body.value.outputs
            assertEquals(2, outputs.size)
            val out0Backing = assertNotNull(lazyBackingBytesOf(outputs[0].rawFields))
            val out1Backing = assertNotNull(lazyBackingBytesOf(outputs[1].rawFields))
            assertFalse(out0Backing === out1Backing, "$era sibling outputs must not share backing ByteArray")

            for ((idx, out) in outputs.withIndex()) {
                assertNoReachableBufferReference(out, txBytes, "$era out[$idx] vs outer txBytes")
                assertNoReachableBufferReference(out, parentBodyBacking, "$era out[$idx] vs parent body rawFields bytes")
                for (buf in bodyKeepRawBuffers) {
                    if (buf !== out0Backing && buf !== out1Backing) {
                        assertNoReachableBufferReference(out, buf, "$era out[$idx] vs body KeepRaw/sub-buffers")
                    }
                }
                val otherBacking = if (idx == 0) out1Backing else out0Backing
                assertNoReachableBufferReference(out, otherBacking, "$era out[$idx] vs sibling output bytes")
                val maxReachableSize = collectReachableByteArrays(out).maxOf { it.size }
                assertTrue(
                    maxReachableSize < 256,
                    "$era out[$idx] retained unexpectedly large ByteArray ($maxReachableSize bytes)",
                )
            }

            if (era == CardanoEra.DIJKSTRA) {
                val subTxKr = streamedTx.body.value.subTransactions!!.single()
                val subBodyBacking = assertNotNull(lazyBackingBytesOf(subTxKr.value.body.value.rawFields))
                assertTrue(subBodyBacking.size > 24_576)
                val subOut: CardanoTxOutput = subTxKr.value.body.value.outputs.single()
                val subOutBacking = assertNotNull(lazyBackingBytesOf(subOut.rawFields))
                assertNoReachableBufferReference(subOut, txBytes, "Dijkstra subOut vs outer txBytes")
                assertNoReachableBufferReference(subOut, parentBodyBacking, "Dijkstra subOut vs outer body bytes")
                assertNoReachableBufferReference(subOut, subBodyBacking, "Dijkstra subOut vs subBody bytes")
                for (buf in collectReachableByteArrays(subTxKr)) {
                    if (buf !== subOutBacking) {
                        assertNoReachableBufferReference(subOut, buf, "Dijkstra subOut vs subTx buffers")
                    }
                }
                val maxSubOutBuf = collectReachableByteArrays(subOut).maxOf { it.size }
                assertTrue(maxSubOutBuf < 256, "Dijkstra subOut retained unexpectedly large ByteArray ($maxSubOutBuf bytes)")
            }
        }
    }

    @Test
    fun `Lazy rawFields hashCode and symmetric equals stream without materializing decodedValues`() {
        val txIdHex = "22".repeat(32)
        val addrHex = "61" + "33".repeat(28)

        // Canonical output and body
        val outCanonicalHex =
            "a3" +
                "00581d$addrHex" +
                "011a001e8480" +
                "1863a2016568656c6c6f02820a14"
        // Reordered keys + non-canonical integer/map/array/string widths on identical logical values
        val validOutNonCanonicalHex =
            "b803" +
                "190063bf18029f180a190014ff18017f626865636c6c6fffff" +
                "18011b00000000001e8480" +
                "1800581d$addrHex"

        val subBodyCanonicalHex =
            "a4" +
                "00d9010281825820${txIdHex}01" +
                "0181$outCanonicalHex" +
                "0f01" +
                "187fa26161016162820203"
        val subBodyNonCanonicalHex =
            "bf" +
                "19007fbf7801629f1802190003ff7801611801ff" +
                "180f1801" +
                "0181$validOutNonCanonicalHex" +
                "00d9010281825820${txIdHex}01" +
                "ff"

        val bodyCanonicalHex =
            "a5" +
                "00d9010281825820${txIdHex}00" +
                "0181$outCanonicalHex" +
                "021a00029810" +
                "178183${subBodyCanonicalHex}a0f6" +
                "1901f4a20163666f6f0282f4f5"
        val bodyNonCanonicalHex =
            "bf" +
                "1a000001f4bf18029ff4f5ff18017f6166626f6fffff" +
                "18178183${subBodyNonCanonicalHex}a0f6" +
                "18021b0000000000029810" +
                "0181$validOutNonCanonicalHex" +
                "00d9010281825820${txIdHex}00" +
                "ff"

        val canonicalBytes = bodyCanonicalHex.hexToByteArray()
        val nonCanonicalBytes = bodyNonCanonicalHex.hexToByteArray()

        val streamed1 = CardanoTxBody.decodeKeepRaw(canonicalBytes, CardanoEra.DIJKSTRA).value
        val streamed1Copy = CardanoTxBody.decodeKeepRaw(canonicalBytes, CardanoEra.DIJKSTRA).value
        val rhsStreamed = CardanoTxBody.decodeKeepRaw(canonicalBytes, CardanoEra.DIJKSTRA).value
        val streamed2 = CardanoTxBody.decodeKeepRaw(nonCanonicalBytes, CardanoEra.DIJKSTRA).value
        val ast = CardanoTxBody.fromDataItem(Cbor.decodeFull(canonicalBytes, CardanoEra.DIJKSTRA.decoderConfig), CardanoEra.DIJKSTRA)

        val lazyEntries =
            listOf(
                listOf("body", streamed1.rawFields, streamed2.rawFields, rhsStreamed.rawFields, ast.rawFields),
                listOf(
                    "output",
                    streamed1.outputs.single().rawFields,
                    streamed2.outputs.single().rawFields,
                    rhsStreamed.outputs.single().rawFields,
                    ast.outputs.single().rawFields,
                ),
                listOf(
                    "subBody",
                    streamed1.subTransactions!!.single().value.body.value.rawFields,
                    streamed2.subTransactions!!.single().value.body.value.rawFields,
                    rhsStreamed.subTransactions!!.single().value.body.value.rawFields,
                    ast.subTransactions!!.single().value.body.value.rawFields,
                ),
            )

        for (entryRow in lazyEntries) {
            val label = entryRow[0] as String

            @Suppress("UNCHECKED_CAST")
            val lazyCanon = entryRow[1] as Map<Long, CborDataItem>

            @Suppress("UNCHECKED_CAST")
            val lazyNonCanon = entryRow[2] as Map<Long, CborDataItem>

            @Suppress("UNCHECKED_CAST")
            val rhsLazy = entryRow[3] as Map<Long, CborDataItem>

            @Suppress("UNCHECKED_CAST")
            val astMap = entryRow[4] as Map<Long, CborDataItem>
            assertNull(lazyDecodedValuesOf(lazyCanon), "$label initial decodedValues must be null")
            assertNull(lazyDecodedValuesOf(lazyNonCanon), "$label non-canonical initial decodedValues must be null")
            assertFalse(isLazyHashCached(lazyCanon), "$label hashCached should start false")

            val hCanon = lazyCanon.hashCode()
            val hNonCanon = lazyNonCanon.hashCode()
            assertTrue(isLazyHashCached(lazyCanon), "$label hashCached should flip true after hashCode()")
            assertEquals(astMap.hashCode(), hCanon, "$label canonical hashCode mismatch")
            assertEquals(astMap.hashCode(), hNonCanon, "$label non-canonical hashCode mismatch")
            assertEquals(hCanon, lazyCanon.hashCode(), "$label cached hashCode repeat")
            assertNull(lazyDecodedValuesOf(lazyCanon), "$label hashCode() must not populate decodedValues")
            assertNull(lazyDecodedValuesOf(lazyNonCanon), "$label non-canonical hashCode() must not populate decodedValues")

            // Lazy-to-lazy equality (non-canonical wire tokens + reordered keys)
            assertTrue(lazyCanon == lazyNonCanon, "$label lazyCanon == lazyNonCanon")
            assertTrue(lazyNonCanon == lazyCanon, "$label lazyNonCanon == lazyCanon")
            assertNull(lazyDecodedValuesOf(lazyCanon), "$label lazy==lazy must not populate decodedValues")
            assertNull(lazyDecodedValuesOf(lazyNonCanon), "$label lazy==lazy (rhs) must not populate decodedValues")

            // Lazy-to-AST and Lazy-to-HashMap equality (lazy on LHS keeps decodedValues == null; symmetric RHS tested on rhsLazy)
            assertTrue(lazyCanon == astMap, "$label lazyCanon == astMap")
            assertTrue(lazyNonCanon == astMap, "$label lazyNonCanon == astMap")
            val plainHashMap = HashMap<Long, CborDataItem>(astMap)
            assertTrue(lazyCanon == plainHashMap, "$label lazyCanon == HashMap")
            assertNull(lazyDecodedValuesOf(lazyCanon), "$label lazy == Map must not populate decodedValues")
            assertTrue(astMap == rhsLazy, "$label symmetric astMap == rhsLazy")
            assertTrue(plainHashMap == rhsLazy, "$label symmetric HashMap == rhsLazy")

            // Edge cases on equals(other): unequal size, missing key, different value, null value, non-Long keys, SortedMap
            assertFalse(lazyCanon.equals("not-a-map"))
            assertFalse(lazyCanon.equals(null))
            assertFalse(lazyCanon == emptyMap<Long, CborDataItem>())

            val wrongValMap = HashMap<Long, CborDataItem>(astMap)
            val firstKey = astMap.keys.first()
            wrongValMap[firstKey] = CborInteger(-999_999L)
            assertFalse(lazyCanon == wrongValMap, "$label unequal value")
            assertFalse(wrongValMap == rhsLazy, "$label symmetric unequal value")

            val nullValMap = LinkedHashMap<Long, CborDataItem?>()
            nullValMap[firstKey] = null
            for (entry in astMap.entries.drop(1)) {
                nullValMap[entry.key] = entry.value
            }
            assertFalse(lazyCanon == nullValMap, "$label null value in other map")
            assertNull(lazyDecodedValuesOf(lazyCanon), "$label lazyCanon == nullValMap must keep decodedValues null")
            assertFalse(nullValMap == rhsLazy, "$label symmetric null value in other map")

            val stringKeyMap = LinkedHashMap<Any?, Any?>()
            for ((idx, entry) in astMap.entries.withIndex()) {
                stringKeyMap["k$idx"] = entry.value
            }
            assertFalse(lazyCanon == stringKeyMap, "$label String keys must return false without throwing")
            assertFalse(stringKeyMap == lazyCanon, "$label symmetric String keys must return false")

            val nullKeyMap = LinkedHashMap<Any?, Any?>()
            nullKeyMap[null] = astMap.values.first()
            for (entry in astMap.entries.drop(1)) {
                nullKeyMap[entry.key] = entry.value
            }
            assertFalse(lazyCanon == nullKeyMap, "$label null key in other map")
            assertFalse(nullKeyMap == lazyCanon, "$label symmetric null key in other map")

            // TreeMap<String, CborDataItem> throws ClassCastException if queried with Long key without guard
            val sortedStringMap = TreeMap<String, CborDataItem>()
            for ((idx, entry) in astMap.entries.withIndex()) {
                sortedStringMap["s$idx"] = entry.value
            }
            assertFalse(lazyCanon == sortedStringMap, "$label TreeMap<String, *> must not throw ClassCastException")
            assertFalse(sortedStringMap == lazyCanon, "$label symmetric TreeMap<String, *> must not throw")

            assertNull(lazyDecodedValuesOf(lazyCanon), "$label edge-case equals checks must keep decodedValues null")
        }

        // Top-level model equality (both identical-slice fast path and non-canonical streaming path) keeps decodedValues null
        assertEquals(streamed1, streamed1Copy)
        assertEquals(streamed1, ast)
        assertEquals(ast.hashCode(), streamed1.hashCode())
        assertEquals(streamed1.outputs, streamed2.outputs)
        assertEquals(
            streamed1.subTransactions.single().value.body.value,
            streamed2.subTransactions.single().value.body.value,
        )
        assertEquals(
            ast.subTransactions.single().value.body.value.hashCode(),
            streamed2.subTransactions.single().value.body.value.hashCode(),
        )
        assertNull(lazyDecodedValuesOf(streamed1.rawFields))
        assertNull(lazyDecodedValuesOf(streamed1Copy.rawFields))
        assertNull(lazyDecodedValuesOf(streamed2.rawFields))
        assertNull(lazyDecodedValuesOf(streamed1.outputs.single().rawFields))
        assertNull(lazyDecodedValuesOf(streamed2.outputs.single().rawFields))
        assertNull(lazyDecodedValuesOf(streamed1.subTransactions.single().value.body.value.rawFields))
        assertNull(lazyDecodedValuesOf(streamed2.subTransactions.single().value.body.value.rawFields))

        // Symmetric RHS equality (`astMap == lazyCopy` and `HashMap == lazyCopy`) plus partial & full materialization
        val partialCopy = CardanoTxBody.decodeKeepRaw(nonCanonicalBytes, CardanoEra.DIJKSTRA).value
        assertEquals(CborInteger(200_000L - 30_000L), partialCopy.rawFields[2L])
        val partialArr = assertNotNull(lazyDecodedValuesOf(partialCopy.rawFields))
        assertTrue(partialArr.any { it != null } && partialArr.any { it == null }, "Expected partial materialization")
        assertNotNull(lazyBackingBytesOf(partialCopy.rawFields), "Backing bytes retained while partially materialized")
        assertEquals(ast.rawFields.hashCode(), partialCopy.rawFields.hashCode())
        assertTrue(partialCopy.rawFields == streamed1.rawFields)
        assertTrue(streamed1.rawFields == partialCopy.rawFields)
        assertTrue(partialCopy.rawFields == ast.rawFields)
        assertTrue(ast.rawFields == partialCopy.rawFields)

        // Materialize remaining entries and confirm backingBytes is cleared while equals/hashCode remain intact
        for (k in partialCopy.rawFields.keys) {
            assertNotNull(partialCopy.rawFields[k])
        }
        assertNull(lazyBackingBytesOf(partialCopy.rawFields), "backingBytes must be cleared once all entries materialize")
        assertEquals(ast.rawFields.hashCode(), partialCopy.rawFields.hashCode())
        assertTrue(partialCopy.rawFields == streamed1.rawFields)
        assertTrue(streamed1.rawFields == partialCopy.rawFields)
        assertTrue(HashMap(ast.rawFields) == partialCopy.rawFields)
    }

    @Test
    fun `Lazy rawFields equals and hashCode match fromDataItem across CBOR scalars, floats, tags, UTF-8, chunks, and duplicate-key policies`() {
        val txIdHex = "44".repeat(32)
        val addrHex = "61" + "55".repeat(28)
        val basePrefixHex =
            "0081825820${txIdHex}00" +
                "0181a200581d${addrHex}011a000f4240" +
                "021a000186a0"

        fun wrapSingleExtraFieldBody(
            fieldKey: Int,
            valueHex: String,
        ): ByteArray {
            val keyHex =
                when {
                    fieldKey < 24 -> fieldKey.toByte().toHexString()
                    fieldKey < 256 -> "18" + fieldKey.toByte().toHexString()
                    else -> "19" + ((fieldKey ushr 8).toByte().toHexString()) + fieldKey.toByte().toHexString()
                }
            return ("a4$basePrefixHex$keyHex$valueHex").hexToByteArray()
        }

        fun assertParityGroup(
            groupName: String,
            equivalentHexes: List<String>,
            distinctHexes: List<String> = emptyList(),
            config: CborDecoderConfig = CardanoEra.BABBAGE.decoderConfig,
        ) {
            val decodedPairs =
                equivalentHexes.mapIndexed { idx, hex ->
                    val bodyBytes = wrapSingleExtraFieldBody(500, hex)
                    val streamed = CardanoTxBody.decodeKeepRaw(bodyBytes, config, CardanoEra.BABBAGE).value.rawFields
                    val ast =
                        CardanoTxBody
                            .fromDataItem(Cbor.decodeFull(bodyBytes, config), CardanoEra.BABBAGE)
                            .rawFields
                    Triple("$groupName[$idx]", streamed, ast)
                }

            val refAst = decodedPairs.first().third
            for ((label, streamed, ast) in decodedPairs) {
                assertEquals(ast.hashCode(), streamed.hashCode(), "$label hashCode vs own AST")
                assertEquals(refAst.hashCode(), streamed.hashCode(), "$label hashCode vs canonical group AST")
                assertTrue(streamed == ast, "$label streamed == own AST")
                assertTrue(streamed == refAst, "$label streamed == canonical group AST")
                assertNull(lazyDecodedValuesOf(streamed), "$label decodedValues must remain null")
            }
            for (i in decodedPairs.indices) {
                for (j in decodedPairs.indices) {
                    val (labelI, sI, _) = decodedPairs[i]
                    val (labelJ, sJ, _) = decodedPairs[j]
                    assertTrue(sI == sJ, "$labelI == $labelJ")
                    assertNull(lazyDecodedValuesOf(sI), "$labelI decodedValues after cross-group equals")
                    assertNull(lazyDecodedValuesOf(sJ), "$labelJ decodedValues after cross-group equals")
                }
            }

            for ((dIdx, dHex) in distinctHexes.withIndex()) {
                val dBytes = wrapSingleExtraFieldBody(500, dHex)
                val dStreamed = CardanoTxBody.decodeKeepRaw(dBytes, config, CardanoEra.BABBAGE).value.rawFields
                val dAst = CardanoTxBody.fromDataItem(Cbor.decodeFull(dBytes, config), CardanoEra.BABBAGE).rawFields
                assertEquals(dAst.hashCode(), dStreamed.hashCode(), "$groupName.distinct[$dIdx] hashCode vs AST")
                assertFalse(decodedPairs.first().second == dStreamed, "$groupName must not equal distinct[$dIdx]")
                assertFalse(dStreamed == decodedPairs.first().second, "$groupName symmetric distinct[$dIdx]")
                assertFalse(dStreamed == refAst, "$groupName distinct[$dIdx] vs refAst")
                assertNull(lazyDecodedValuesOf(dStreamed))
            }
        }

        // 1. Non-canonical unsigned & negative integers + 64-bit ULong boundaries + simple values
        assertParityGroup(
            "uint-0",
            listOf("00", "1800", "190000", "1a00000000", "1b0000000000000000"),
            distinctHexes = listOf("01", "20", "f90000"),
        )
        assertParityGroup(
            "uint-max-ulong",
            listOf("1bffffffffffffffff"),
            distinctHexes = listOf("1bfffffffffffffffe", "3bffffffffffffffff"),
        )
        assertParityGroup(
            "nint-minus-1",
            listOf("20", "3800", "390000", "3a00000000", "3b0000000000000000"),
            distinctHexes = listOf("00", "21"),
        )
        assertParityGroup(
            "nint-min-64bit-magnitude",
            listOf("3bffffffffffffffff"),
            distinctHexes = listOf("3bfffffffffffffffe", "1bffffffffffffffff"),
        )
        assertParityGroup(
            "simple-values",
            listOf("86e0f3f4f5f6f7", "9f1800ff".let { "9fe0f3f4f5f6f7ff" }),
            distinctHexes = listOf("86e0f3f4f5f6f820", "86e1f3f4f5f6f7"),
        )
        assertParityGroup(
            "simple-high-byte",
            listOf("82f820f8ff", "9ff820f8ffff"),
            distinctHexes = listOf("82f820f8fe"),
        )

        // 2. Floats: +0.0 == -0.0 across f16/f32/f64, finite values across widths, +/-Inf, and distinct NaN payloads
        assertParityGroup(
            "float-signed-zeros",
            listOf(
                "f90000",
                "f98000",
                "fa00000000",
                "fa80000000",
                "fb0000000000000000",
                "fb8000000000000000",
            ),
            distinctHexes = listOf("f93c00", "00"),
        )
        assertParityGroup(
            "float-1.5-widths",
            listOf("f93e00", "fa3fc00000", "fb3ff8000000000000"),
            distinctHexes = listOf("f9be00", "fb3ff8000000000001"),
        )
        assertParityGroup(
            "float-pos-inf",
            listOf("f97c00", "fa7f800000", "fb7ff0000000000000"),
            distinctHexes = listOf("f9fc00", "f97e00"),
        )
        assertParityGroup(
            "float-canonical-nan",
            listOf("f97e00", "fa7fc00000", "fb7ff8000000000000"),
            distinctHexes = listOf("fb7ff8000000000001", "fbfff8000000000000", "fb7ff0000000000000"),
        )
        assertParityGroup(
            "float-custom-nan-payload-1",
            listOf("fb7ff8000000000001"),
            distinctHexes = listOf("fb7ff8000000000002", "fb7ff8000000000000", "fbfff8000000000001"),
        )

        // 3. Single and multi-layer nested tags (verifying inner-to-outer headerHashCode order and tag width invariance)
        assertParityGroup(
            "nested-tags-3-deep",
            listOf(
                "d864d8c8d9012c8201626869",
                "d90064da000000c8db000000000000012c9f18017f61686169ffff",
            ),
            distinctHexes =
                listOf(
                    // Swapped outer two tags (#6.200(#6.100(#6.300(...))))
                    "d8c8d864d9012c8201626869",
                    // Missing innermost tag
                    "d864d8c88201626869",
                    // Tagged empty byte string vs untagged empty byte string
                    "c240",
                ),
        )

        // 4. Empty/large/chunked byte strings and UTF-8 text strings (including surrogate pairs across 256B read boundaries)
        assertParityGroup(
            "empty-bstr",
            listOf("40", "5800", "5fff", "5f4040ff"),
            distinctHexes = listOf("4100", "60", "c240"),
        )
        val highBytes = ByteArray(600) { ((0x80 + (it * 7)) and 0xff).toByte() }
        val defHighBstrHex = Cbor.encodeToByteArray(CborByteString(highBytes)).toHexString()
        val chunkedHighBstrHex =
            "5f" +
                Cbor.encodeToByteArray(CborByteString(highBytes.copyOfRange(0, 255))).toHexString() +
                "40" +
                Cbor.encodeToByteArray(CborByteString(highBytes.copyOfRange(255, 600))).toHexString() +
                "ff"
        assertParityGroup(
            "large-chunked-bstr",
            listOf(defHighBstrHex, chunkedHighBstrHex),
            distinctHexes = listOf(Cbor.encodeToByteArray(CborByteString(highBytes.copyOf().also { it[599] = 0 })).toHexString()),
        )

        assertParityGroup(
            "empty-tstr",
            listOf("60", "7800", "7fff", "7f6060ff"),
            distinctHexes = listOf("40", "6120"),
        )
        // Build UTF-8 string > 600 bytes where a 4-byte emoji (🚀 = f0 9f 9a 80) straddles byte 254..257
        // and a 3-byte BMP char (€ = e2 82 ac) straddles byte 510..512!
        val boundaryStr =
            buildString {
                repeat(254) { append('a') } // 254 UTF-8 bytes (0..253)
                append("\uD83D\uDE80") // 🚀 4 UTF-8 bytes at 254..257!
                repeat(252) { append('b') } // 252 UTF-8 bytes at 258..509
                append('\u20AC') // € 3 UTF-8 bytes at 510..512!
                append("éΩ漢字\uD83C\uDF1F\uD834\uDD1E") // 2-byte, 3-byte, and supplementary code points
            }
        val boundaryUtf8 = boundaryStr.encodeToByteArray()
        assertTrue(boundaryUtf8.size > 530)
        val defTextHex = Cbor.encodeToByteArray(CborTextString(boundaryStr)).toHexString()
        // Split into valid UTF-8 chunks at character boundaries (254, 258, 510, end) with an empty chunk between
        val chunk1 = boundaryStr.substring(0, 254)
        val chunk2 = boundaryStr.substring(254, 256) // surrogate pair 🚀
        val chunk3 = boundaryStr.substring(256, 508)
        val chunk4 = boundaryStr.substring(508)
        val chunkedTextHex =
            "7f" +
                Cbor.encodeToByteArray(CborTextString(chunk1)).toHexString() +
                "60" +
                Cbor.encodeToByteArray(CborTextString(chunk2)).toHexString() +
                Cbor.encodeToByteArray(CborTextString(chunk3)).toHexString() +
                Cbor.encodeToByteArray(CborTextString(chunk4)).toHexString() +
                "ff"
        val alteredBoundaryStr = boundaryStr.dropLast(2) + "\uD83D\uDE81"
        assertParityGroup(
            "utf8-surrogates-and-boundaries",
            listOf(defTextHex, chunkedTextHex),
            distinctHexes = listOf(Cbor.encodeToByteArray(CborTextString(alteredBoundaryStr)).toHexString()),
        )

        // 5. Nested containers: 0/1/24-entry maps, container keys, and 1-entry map / array wrapping multi-entry map (drainedFrames)
        val map24Forward = ByteArrayOutputStream()
        val map24Reverse = ByteArrayOutputStream()
        map24Forward.write(byteArrayOf(0xb8.toByte(), 24))
        map24Reverse.write(byteArrayOf(0xbf.toByte()))
        for (i in 0 until 24) {
            // Container key `[1, i]` so keys are non-trivial arrays
            map24Forward.write(byteArrayOf(0x82.toByte(), 0x01, 0x18, i.toByte()))
            map24Forward.write(byteArrayOf(0x18, (100 + i).toByte()))
        }
        for (i in 23 downTo 0) {
            // Non-canonical indefinite array key `[_ 0x18 01, 0x19 00 i]`
            map24Reverse.write(byteArrayOf(0x9f.toByte(), 0x18, 0x01, 0x19, 0x00, i.toByte(), 0xff.toByte()))
            map24Reverse.write(byteArrayOf(0x19, 0x00, (100 + i).toByte()))
        }
        map24Reverse.write(0xff)
        val map24FwdHex = map24Forward.toByteArray().toHexString()
        val map24RevHex = map24Reverse.toByteArray().toHexString()

        // Wrap inside `[ { 7: <24-entry map> }, 42 ]` so lockstep enters array + 1-entry map and delegates via drainedFrames!
        assertParityGroup(
            "nested-24-entry-container-key-map-inside-1-entry-map-and-array",
            listOf(
                "82a107${map24FwdHex}182a",
                "9fa11807${map24RevHex}19002aff",
            ),
            distinctHexes =
                listOf(
                    "82a107${map24FwdHex}182b",
                    "82a108${map24FwdHex}182a",
                ),
        )

        // 6. Nested duplicate-key maps under OVERWRITE_WITH_LAST, KEEP_FIRST, and KEEP_ALL (including > 16 entries & non-canonical keys)
        // Nested map with duplicate key `1` (`01` then `1801`) + 18 extra entries (`2..19`) so bucket table is exercised
        val dupNestedStream = ByteArrayOutputStream()
        dupNestedStream.write(byteArrayOf(0xb8.toByte(), 20))
        dupNestedStream.write(byteArrayOf(0x01, 0x65)) // key 1 -> "first"
        dupNestedStream.write("first".encodeToByteArray())
        for (k in 2..19) {
            dupNestedStream.write(byteArrayOf(0x18, k.toByte(), 0x18, (k + 10).toByte()))
        }
        dupNestedStream.write(byteArrayOf(0x18, 0x01, 0x66)) // duplicate key 1 (non-canonical 0x18 0x01) -> "second"
        dupNestedStream.write("second".encodeToByteArray())
        val dupNestedHex = dupNestedStream.toByteArray().toHexString()
        val dupBodyBytes = wrapSingleExtraFieldBody(500, dupNestedHex)

        val cfgLast = CardanoEra.BABBAGE.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)
        val cfgFirst = CardanoEra.BABBAGE.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_FIRST)
        val cfgAll = CardanoEra.BABBAGE.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)

        val lazyLast = CardanoTxBody.decodeKeepRaw(dupBodyBytes, cfgLast, CardanoEra.BABBAGE).value.rawFields
        val astLast = CardanoTxBody.fromDataItem(Cbor.decodeFull(dupBodyBytes, cfgLast), CardanoEra.BABBAGE).rawFields

        val lazyFirst = CardanoTxBody.decodeKeepRaw(dupBodyBytes, cfgFirst, CardanoEra.BABBAGE).value.rawFields
        val astFirst = CardanoTxBody.fromDataItem(Cbor.decodeFull(dupBodyBytes, cfgFirst), CardanoEra.BABBAGE).rawFields

        val lazyAll = CardanoTxBody.decodeKeepRaw(dupBodyBytes, cfgAll, CardanoEra.BABBAGE).value.rawFields
        val astAll = CardanoTxBody.fromDataItem(Cbor.decodeFull(dupBodyBytes, cfgAll), CardanoEra.BABBAGE).rawFields

        assertEquals(astLast.hashCode(), lazyLast.hashCode(), "OVERWRITE_WITH_LAST hashCode")
        assertEquals(astFirst.hashCode(), lazyFirst.hashCode(), "KEEP_FIRST hashCode")
        assertEquals(astAll.hashCode(), lazyAll.hashCode(), "KEEP_ALL hashCode")

        assertTrue(lazyLast == astLast, "OVERWRITE_WITH_LAST lazy == ast")
        assertTrue(lazyFirst == astFirst, "KEEP_FIRST lazy == ast")
        assertTrue(lazyAll == astAll, "KEEP_ALL lazy == ast")

        // Cross-policy comparisons on identical wire bytes MUST NOT false-positive via Arrays.equals!
        assertFalse(lazyLast == lazyFirst, "OVERWRITE_WITH_LAST != KEEP_FIRST when duplicate values differ")
        assertFalse(lazyFirst == lazyLast, "KEEP_FIRST != OVERWRITE_WITH_LAST symmetric")
        assertFalse(lazyLast == lazyAll, "OVERWRITE_WITH_LAST != KEEP_ALL")
        assertFalse(lazyAll == lazyLast, "KEEP_ALL != OVERWRITE_WITH_LAST symmetric")
        assertFalse(lazyFirst == lazyAll, "KEEP_FIRST != KEEP_ALL")
        assertFalse(lazyAll == lazyFirst, "KEEP_ALL != KEEP_FIRST symmetric")

        // Confirm decodedValues stayed null across all duplicate-policy hash and equality checks
        assertNull(lazyDecodedValuesOf(lazyLast))
        assertNull(lazyDecodedValuesOf(lazyFirst))
        assertNull(lazyDecodedValuesOf(lazyAll))

        // Also check when duplicate values are equal `{1: "same", 0x18_01: "same"}`:
        // KEEP_FIRST and OVERWRITE_WITH_LAST agree (`{1: "same"}`), whereas KEEP_ALL has 2 entries!
        val sameValDupBody = wrapSingleExtraFieldBody(500, "a2016473616d6518016473616d65")
        val sameLast = CardanoTxBody.decodeKeepRaw(sameValDupBody, cfgLast, CardanoEra.BABBAGE).value.rawFields
        val sameFirst = CardanoTxBody.decodeKeepRaw(sameValDupBody, cfgFirst, CardanoEra.BABBAGE).value.rawFields
        val sameAll = CardanoTxBody.decodeKeepRaw(sameValDupBody, cfgAll, CardanoEra.BABBAGE).value.rawFields
        assertTrue(sameLast == sameFirst, "Identical duplicate values agree between OVERWRITE_WITH_LAST and KEEP_FIRST")
        assertTrue(sameFirst == sameLast)
        assertFalse(sameLast == sameAll, "KEEP_ALL retains 2 entries vs 1 deduplicated entry")
        assertFalse(sameAll == sameLast)
        assertNull(lazyDecodedValuesOf(sameLast))
        assertNull(lazyDecodedValuesOf(sameFirst))
        assertNull(lazyDecodedValuesOf(sameAll))
    }

    @Test
    fun `Large 1024-key and 64-bit indexed rawFields maps match fromDataItem without AST materialization`() {
        val txId = ByteArray(32) { (0x30 + it).toByte() }
        val addr = ByteArray(29) { (0x61 + (it and 0x07)).toByte() }
        val setTag = CborTag(CborSet.SET_TAG)

        // 1. 1,024-key compact Int maps on CardanoTxOutput, CardanoTxBody, and DijkstraSubTxBody (forward and reverse key order)
        fun build1024IntKeyTxBytes(reverseExtraKeys: Boolean): ByteArray {
            val extraKeys = if (reverseExtraKeys) (1123 downTo 103).toList() else (103..1123).toList()
            // 3 base keys + 1021 extra keys = 1,024 total keys!
            assertEquals(1021, extraKeys.size)

            val outFields = linkedMapOf<CborDataItem, CborDataItem>()
            outFields[CborInteger(0)] = CborByteString(addr)
            outFields[CborInteger(1)] = CborInteger(5_000_000L)
            outFields[CborInteger(102)] = CborTextString("out-anchor")
            for (k in extraKeys) {
                outFields[CborInteger(k.toLong())] = CborInteger((k * 3).toLong())
            }
            assertEquals(1024, outFields.size)

            val subFields = linkedMapOf<CborDataItem, CborDataItem>()
            subFields[CborInteger(0)] =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(1))),
                    ),
                    tag = setTag,
                )
            subFields[CborInteger(1)] = CborArray(mutableListOf<CborDataItem>(CborMap(outFields)))
            subFields[CborInteger(15)] = CborInteger(1)
            for (k in extraKeys) {
                subFields[CborInteger((-k).toLong())] = CborTextString("s$k")
            }
            assertEquals(1024, subFields.size)

            val subTxItem =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborMap(subFields),
                        CborMap(linkedMapOf()),
                        CborSimpleValue(CborSimpleValueType.NULL),
                    ),
                )

            val bodyFields = linkedMapOf<CborDataItem, CborDataItem>()
            bodyFields[CborInteger(0)] =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                    ),
                    tag = setTag,
                )
            bodyFields[CborInteger(1)] = CborArray(mutableListOf<CborDataItem>(CborMap(outFields)))
            bodyFields[CborInteger(2)] = CborInteger(250_000L)
            bodyFields[CborInteger(23)] = CborArray(mutableListOf<CborDataItem>(subTxItem))
            val bodyExtraKeys = if (reverseExtraKeys) (1122 downTo 103).toList() else (103..1122).toList()
            for (k in bodyExtraKeys) {
                bodyFields[CborInteger((10_000 + k).toLong())] =
                    CborArray(mutableListOf<CborDataItem>(CborInteger(k.toLong()), CborSimpleValue(CborSimpleValueType.TRUE)))
            }
            assertEquals(1024, bodyFields.size)

            val txTuple =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborMap(bodyFields),
                        CborMap(linkedMapOf()),
                        CborSimpleValue(CborSimpleValueType.NULL),
                        CborSimpleValue(CborSimpleValueType.TRUE),
                    ),
                )
            return Cbor.encodeToByteArray(txTuple, CardanoEra.DIJKSTRA.encoderConfig)
        }

        val fwdBytes = build1024IntKeyTxBytes(reverseExtraKeys = false)
        // Encode reverse-order maps without canonical key sorting so wire key order is genuinely reversed!
        val nonSortingEncoder = CardanoEra.BYRON.encoderConfig
        val revTxItem = Cbor.decodeFull(build1024IntKeyTxBytes(reverseExtraKeys = true), CardanoEra.DIJKSTRA.decoderConfig)
        val revBytes = Cbor.encodeToByteArray(revTxItem, nonSortingEncoder)

        val streamedFwd = CardanoTransactionReader.decode(fwdBytes, CardanoEra.DIJKSTRA).value
        val streamedRev = CardanoTransactionReader.decode(revBytes, CardanoEra.DIJKSTRA).value
        val ast1024 =
            CardanoTransactionReader.fromDataItem(
                Cbor.decodeFull(fwdBytes, CardanoEra.DIJKSTRA.decoderConfig),
                CardanoEra.DIJKSTRA,
            )

        val maps1024 =
            listOf(
                Triple("body-1024", streamedFwd.body.value.rawFields, streamedRev.body.value.rawFields) to
                    ast1024.body.value.rawFields,
                Triple(
                    "out-1024",
                    streamedFwd.body.value.outputs.single().rawFields,
                    streamedRev.body.value.outputs.single().rawFields,
                ) to ast1024.body.value.outputs.single().rawFields,
                Triple(
                    "sub-1024",
                    streamedFwd.body.value.subTransactions!!.single().value.body.value.rawFields,
                    streamedRev.body.value.subTransactions!!.single().value.body.value.rawFields,
                ) to ast1024.body.value.subTransactions!!.single().value.body.value.rawFields,
            )

        for ((triple, astMap) in maps1024) {
            val (label, fwdMap, revMap) = triple
            assertEquals(1024, fwdMap.size, "$label size")
            assertNotNull(compactKeyIndexField.get(fwdMap), "$label >16 entries should populate CompactInt keyIndex")
            assertNotNull(compactKeyIndexField.get(revMap), "$label rev >16 entries should populate CompactInt keyIndex")

            for (k in astMap.keys) {
                assertTrue(fwdMap.containsKey(k), "$label containsKey($k)")
                assertTrue(revMap.containsKey(k), "$label rev containsKey($k)")
            }
            assertFalse(fwdMap.containsKey(9_999_999L))
            assertFalse(fwdMap.containsKey(Int.MAX_VALUE.toLong() + 1L))
            assertFalse(fwdMap.containsKey(Int.MIN_VALUE.toLong() - 1L))

            assertEquals(astMap.hashCode(), fwdMap.hashCode(), "$label hashCode")
            assertEquals(astMap.hashCode(), revMap.hashCode(), "$label rev hashCode")
            assertTrue(fwdMap == revMap, "$label fwd == rev")
            assertTrue(fwdMap == astMap, "$label fwd == ast")
            assertNull(lazyDecodedValuesOf(fwdMap), "$label decodedValues must stay null before get()")
            assertNull(lazyDecodedValuesOf(revMap), "$label rev decodedValues must stay null before get()")

            // Verify all 1,024 entries via O(1) indexed get(k)
            for ((k, expectedVal) in astMap) {
                assertEquals(expectedVal, fwdMap[k], "$label get($k)")
            }
            assertNull(fwdMap[9_999_999L])
            assertNull(lazyBackingBytesOf(fwdMap), "$label backingBytes released once all 1,024 entries materialize")
        }

        // 2. 64-bit integer keys outside Int range with > 16 entries (exercising LazyDetachedRawFieldsMap keyIndex)
        val boundary64Keys =
            listOf(
                Int.MAX_VALUE.toLong() + 1L,
                Int.MAX_VALUE.toLong() + 1_000_000L,
                Long.MAX_VALUE - 1L,
                Long.MAX_VALUE,
                Int.MIN_VALUE.toLong() - 1L,
                Int.MIN_VALUE.toLong() - 1_000_000L,
                Long.MIN_VALUE + 1L,
                Long.MIN_VALUE,
            ) + (1..20).map { idx -> Int.MAX_VALUE.toLong() + (idx * 65_537L) }

        val out64Fields = linkedMapOf<CborDataItem, CborDataItem>()
        out64Fields[CborInteger(0)] = CborByteString(addr)
        out64Fields[CborInteger(1)] = CborInteger(2_000_000L)
        for ((idx, k) in boundary64Keys.withIndex()) {
            out64Fields[CborInteger(k)] = CborTextString("v64-$idx")
        }
        assertTrue(out64Fields.size > 16)

        val body64Fields = linkedMapOf<CborDataItem, CborDataItem>()
        body64Fields[CborInteger(0)] =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                ),
                tag = setTag,
            )
        body64Fields[CborInteger(1)] = CborArray(mutableListOf<CborDataItem>(CborMap(out64Fields)))
        body64Fields[CborInteger(2)] = CborInteger(180_000L)
        for ((idx, k) in boundary64Keys.withIndex()) {
            body64Fields[CborInteger(k)] = CborInteger((idx * 17).toLong())
        }
        val body64Bytes = Cbor.encodeToByteArray(CborMap(body64Fields), CardanoEra.CONWAY.encoderConfig)
        val streamed64 = CardanoTxBody.decodeKeepRaw(body64Bytes, CardanoEra.CONWAY).value
        val ast64 =
            CardanoTxBody.fromDataItem(
                Cbor.decodeFull(body64Bytes, CardanoEra.CONWAY.decoderConfig),
                CardanoEra.CONWAY,
            )

        for ((label, pair) in listOf(
            "body64" to (streamed64.rawFields to ast64.rawFields),
            "out64" to (streamed64.outputs.single().rawFields to ast64.outputs.single().rawFields),
        )) {
            val (lazy64, expected64) = pair
            assertNotNull(detachedKeyIndexField.get(lazy64), "$label >16 64-bit keys must populate LazyDetached keyIndex")
            for (k in boundary64Keys) {
                assertTrue(lazy64.containsKey(k), "$label containsKey($k)")
            }
            assertFalse(lazy64.containsKey(Int.MAX_VALUE.toLong() + 2L))
            assertFalse(lazy64.containsKey(Int.MIN_VALUE.toLong() - 2L))
            assertEquals(expected64.hashCode(), lazy64.hashCode(), "$label hashCode")
            assertTrue(lazy64 == expected64, "$label equals")
            assertNull(lazyDecodedValuesOf(lazy64), "$label decodedValues must remain null before get()")
            for ((k, v) in expected64) {
                assertEquals(v, lazy64[k], "$label get($k)")
            }
        }

        // 3. Immediately decode a small <= 16-entry body on the same thread to confirm pooled RawFieldsSpanBuilder reset
        val smallBodyFields = linkedMapOf<CborDataItem, CborDataItem>()
        smallBodyFields[CborInteger(0)] =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                ),
                tag = setTag,
            )
        smallBodyFields[CborInteger(1)] =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(0) to CborByteString(addr),
                            CborInteger(1) to CborInteger(1_000_000L),
                        ),
                    ),
                ),
            )
        smallBodyFields[CborInteger(2)] = CborInteger(170_000L)
        val smallBytes = Cbor.encodeToByteArray(CborMap(smallBodyFields), CardanoEra.CONWAY.encoderConfig)
        val smallStreamed = CardanoTxBody.decodeKeepRaw(smallBytes, CardanoEra.CONWAY).value
        val smallAst =
            CardanoTxBody.fromDataItem(
                Cbor.decodeFull(smallBytes, CardanoEra.CONWAY.decoderConfig),
                CardanoEra.CONWAY,
            )
        assertNull(compactKeyIndexField.get(smallStreamed.rawFields), "<= 16 entries must not allocate keyIndex")
        assertEquals(smallAst, smallStreamed)
    }

    @Test
    fun `multi-asset outputs above 8 policies and 8 assets retain one compact ByteArray without allocation cliff`() {
        fun buildMultiAssetTxBytes(
            policies: Int,
            assetsPerPolicy: Int,
        ): ByteArray {
            val txId = ByteArray(32) { 0x42 }
            val addr = ByteArray(29) { 0x61 }
            val outerPolicies = linkedMapOf<CborDataItem, CborDataItem>()
            for (p in 0 until policies) {
                val policyId = ByteArray(28) { ((p * 17 + it) and 0xff).toByte() }
                val assets = linkedMapOf<CborDataItem, CborDataItem>()
                for (a in 0 until assetsPerPolicy) {
                    val assetName = "asset-$p-$a".encodeToByteArray()
                    assets[CborByteString(assetName)] = CborInteger((p * 1000 + a + 1).toLong())
                }
                outerPolicies[CborByteString(policyId)] = CborMap(assets)
            }
            val multiAssetMap = CborMap(outerPolicies)
            val amountTuple = CborArray(mutableListOf<CborDataItem>(CborInteger(5_000_000L), multiAssetMap))
            val outMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborByteString(addr),
                        CborInteger(1) to amountTuple,
                    ),
                )
            val bodyMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to
                            CborArray(
                                mutableListOf<CborDataItem>(
                                    CborArray(mutableListOf<CborDataItem>(CborByteString(txId), CborInteger(0))),
                                ),
                            ),
                        CborInteger(1) to CborArray(mutableListOf<CborDataItem>(outMap)),
                        CborInteger(2) to CborInteger(200_000L),
                    ),
                )
            val txTuple =
                CborArray(
                    mutableListOf<CborDataItem>(
                        bodyMap,
                        CborMap(linkedMapOf()),
                        CborSimpleValue(CborSimpleValueType.TRUE),
                        CborSimpleValue(CborSimpleValueType.NULL),
                    ),
                )
            return Cbor.encodeToByteArray(txTuple, CardanoEra.CONWAY.encoderConfig)
        }

        val tx8x8 = buildMultiAssetTxBytes(policies = 8, assetsPerPolicy = 8)
        val tx12x12 = buildMultiAssetTxBytes(policies = 12, assetsPerPolicy = 12)

        val decoded12 = CardanoTransactionReader.decode(tx12x12, CardanoEra.CONWAY).value
        assertDetachedAndParentFree(listOf(decoded12), tx12x12)
        val ma12 = decoded12.body.value.outputs.single().multiAsset
        assertNotNull(ma12)
        assertEquals(12, ma12.size)
        assertUnmodifiableCborMap(ma12)
        for ((_, inner) in ma12) {
            assertUnmodifiableCborMap(inner as CborMap)
            assertEquals(12, inner.size)
        }

        // Verify 12x12 multiAsset retains exactly 1 shared compact ByteArray
        val maArrays = collectReachableByteArrays(ma12)
        assertEquals(1, maArrays.size, "12x12 detached multiAsset must retain exactly 1 shared ByteArray")
        assertFalse(maArrays.single() === tx12x12)

        // Warmup & verify absence of the 1.54x-1.96x allocation cliff above 8 policies / 8 assets
        repeat(200) {
            CardanoTransactionReader.decode(tx8x8, CardanoEra.CONWAY)
            CardanoTransactionReader.decode(tx12x12, CardanoEra.CONWAY)
        }
        val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val tid = Thread.currentThread().threadId()
        val rounds = 200
        val b8Start = mx.getThreadAllocatedBytes(tid)
        repeat(rounds) {
            CardanoTransactionReader.decode(tx8x8, CardanoEra.CONWAY)
        }
        val b8PerAsset = (mx.getThreadAllocatedBytes(tid) - b8Start).toDouble() / (rounds * 64.0)

        val b12Start = mx.getThreadAllocatedBytes(tid)
        repeat(rounds) {
            CardanoTransactionReader.decode(tx12x12, CardanoEra.CONWAY)
        }
        val b12PerAsset = (mx.getThreadAllocatedBytes(tid) - b12Start).toDouble() / (rounds * 144.0)

        assertTrue(
            b12PerAsset < b8PerAsset * 1.45,
            "Expected smooth per-asset allocation scaling from 8x8 ($b8PerAsset B/asset) to 12x12 ($b12PerAsset B/asset)",
        )
    }
}
