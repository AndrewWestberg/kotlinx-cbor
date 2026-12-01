@file:OptIn(ExperimentalStdlibApi::class)

package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.CborStreamConstraints
import kotlinx.cbor.cardano.ledger.AccountBalanceInterval
import kotlinx.cbor.cardano.ledger.CardanoCredential
import kotlinx.cbor.cardano.ledger.CardanoNativeScript
import kotlinx.cbor.cardano.ledger.CardanoTransaction
import kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import kotlinx.cbor.cardano.ledger.CardanoTxBody
import kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import kotlinx.cbor.cardano.ledger.DatumOption
import kotlinx.cbor.cardano.ledger.DijkstraBlock
import kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import kotlinx.cbor.cardano.ledger.RedeemerTag
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborSimpleValueType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import org.junit.jupiter.api.Test
import java.lang.foreign.MemorySegment
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Modifier
import java.math.BigInteger
import java.util.IdentityHashMap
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
        Class.forName("kotlinx.cbor.model.ContainerAux").getDeclaredField("cachedParents").apply {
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
        assertEquals(170_000L, CardanoTxBody.decodeKeepRaw(validBodyBytes, CardanoEra.CONWAY).value.fee)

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
}
