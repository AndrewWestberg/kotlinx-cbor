package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.*
import technology.westberg.kotlinx.cbor.model.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.test.*

class CardanoPatchConformanceTest {
    private val hash32A = ByteArray(32) { (it + 1).toByte() }
    private val hash32B = ByteArray(32) { (it + 0x41).toByte() }
    private val hash28A = ByteArray(28) { (it + 0x11).toByte() }
    private val hash28B = ByteArray(28) { (it + 0x21).toByte() }
    private val addrBytes = ByteArray(29) { (0x61 + (it % 5)).toByte() }

    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes.copyOf()))

    private fun samplePraosHeader(
        blockNo: ULong = 100uL,
        slot: ULong = 5000uL,
        era: CardanoEra = CardanoEra.CONWAY,
        containsLeiosCert: Boolean = false,
        ebAnnouncement: EbReferencesAnnouncement? = null,
    ): CborArray {
        val vrfOutputLen = if (era >= CardanoEra.DIJKSTRA) 64 else 32
        val bodyItems =
            mutableListOf<CborDataItem>(
                CborInteger(BigInteger(1, u64BigEndian(blockNo))),
                CborInteger(BigInteger(1, u64BigEndian(slot))),
                cborBytes(hash32A),
                cborBytes(ByteArray(32) { 2 }),
                cborBytes(ByteArray(32) { 3 }),
                CborArray(mutableListOf(cborBytes(ByteArray(vrfOutputLen) { 4 }), cborBytes(ByteArray(80) { 5 }))),
                CborInteger(4096L),
                cborBytes(ByteArray(32) { 3 }),
                CborArray(
                    mutableListOf(
                        cborBytes(ByteArray(32) { 6 }),
                        CborInteger(1L),
                        CborInteger(10L),
                        cborBytes(ByteArray(64) { 7 }),
                    ),
                ),
                CborArray(mutableListOf(CborInteger(if (era >= CardanoEra.DIJKSTRA) 12L else 10L), CborInteger(0L))),
            )
        if (era >= CardanoEra.DIJKSTRA) {
            bodyItems.add(if (containsLeiosCert) CborSimpleValue.TRUE else CborSimpleValue.FALSE)
            bodyItems.add(ebAnnouncement?.toDataItem() ?: CborSimpleValue.NULL)
        }
        return CborArray(
            mutableListOf(
                CborArray(bodyItems),
                cborBytes(ByteArray(448) { 8 }),
            ),
        )
    }

    private fun sampleTxBodyMap(
        fee: ULong = 200_000uL,
        lovelace: ULong = 2_000_000uL,
        taggedInputs: Boolean = true,
        mapOutput: Boolean = true,
        extraFields: Map<Long, CborDataItem> = emptyMap(),
    ): CborMap {
        val txIn = CardanoTxInput(hash32A, 0).toDataItem()
        val inputsItem =
            if (taggedInputs) {
                CborArray(mutableListOf(txIn), tag = CborTag(CborSet.SET_TAG))
            } else {
                CborArray(mutableListOf(txIn))
            }
        val outputItem: CborDataItem =
            if (mapOutput) {
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to cborBytes(addrBytes),
                        CborInteger(1) to CborInteger(BigInteger(1, u64BigEndian(lovelace))),
                    ),
                )
            } else {
                CborArray(
                    mutableListOf<CborDataItem>(
                        cborBytes(addrBytes),
                        CborInteger(BigInteger(1, u64BigEndian(lovelace))),
                    ),
                )
            }
        val entries =
            linkedMapOf<CborDataItem, CborDataItem>(
                CborInteger(0) to inputsItem,
                CborInteger(1) to CborArray(mutableListOf(outputItem)),
                CborInteger(2) to CborInteger(BigInteger(1, u64BigEndian(fee))),
            )
        for ((k, v) in extraFields) {
            entries[CborInteger(k)] = v
        }
        return CborMap(entries)
    }

    private fun sampleVkeyWitness(seed: Int = 1): CborArray =
        CborArray(
            mutableListOf(
                cborBytes(ByteArray(32) { (seed + it).toByte() }),
                cborBytes(ByteArray(64) { (seed + it + 10).toByte() }),
            ),
        )

    private fun sampleBootstrapWitness(seed: Int = 1): CborArray =
        CborArray(
            mutableListOf(
                cborBytes(ByteArray(32) { (seed + it).toByte() }),
                cborBytes(ByteArray(64) { (seed + 1).toByte() }),
                cborBytes(ByteArray(32) { (seed + 2).toByte() }),
                cborBytes(ByteArray(4) { (seed + 3).toByte() }),
            ),
        )

    private fun u64BigEndian(value: ULong): ByteArray {
        val v = value.toLong()
        return byteArrayOf(
            (v ushr 56).toByte(),
            (v ushr 48).toByte(),
            (v ushr 40).toByte(),
            (v ushr 32).toByte(),
            (v ushr 24).toByte(),
            (v ushr 16).toByte(),
            (v ushr 8).toByte(),
            v.toByte(),
        )
    }

    @Test
    fun `CardanoEra fromHfcBlockTag maps tags 0 through 8 while preserving fromEraId 0 through 7`() {
        val expectedHfc =
            mapOf(
                0 to CardanoEra.BYRON,
                1 to CardanoEra.BYRON,
                2 to CardanoEra.SHELLEY,
                3 to CardanoEra.ALLEGRA,
                4 to CardanoEra.MARY,
                5 to CardanoEra.ALONZO,
                6 to CardanoEra.BABBAGE,
                7 to CardanoEra.CONWAY,
                8 to CardanoEra.DIJKSTRA,
            )
        for ((tag, expectedEra) in expectedHfc) {
            assertEquals(expectedEra, CardanoEra.fromHfcBlockTag(tag), "HFC tag $tag mismatch")
        }
        for (invalidTag in listOf(-1, 9, 10, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> {
                CardanoEra.fromHfcBlockTag(invalidTag)
            }
        }

        val expectedEraIds =
            listOf(
                0 to CardanoEra.BYRON,
                1 to CardanoEra.SHELLEY,
                2 to CardanoEra.ALLEGRA,
                3 to CardanoEra.MARY,
                4 to CardanoEra.ALONZO,
                5 to CardanoEra.BABBAGE,
                6 to CardanoEra.CONWAY,
                7 to CardanoEra.DIJKSTRA,
            )
        for ((eraId, expectedEra) in expectedEraIds) {
            assertEquals(expectedEra, CardanoEra.fromEraId(eraId))
        }
        assertFailsWith<IllegalArgumentException> { CardanoEra.fromEraId(-1) }
        assertFailsWith<IllegalArgumentException> { CardanoEra.fromEraId(8) }
    }

    @Test
    fun `DijkstraBlock decode unwraps all 15 HFC tag 8 block fixtures and rejects wrong HFC tags`() {
        val baseBody = sampleTxBodyMap()
        val baseWits =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(sampleVkeyWitness(1)), tag = CborTag(CborSet.SET_TAG)),
                ),
            )
        val aux259 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(674) to CborTextString("dijkstra"))),
                ),
                tag = CborTag(CborTag.EXPLICIT_MAP),
            )

        val validTx = CborArray(mutableListOf(baseBody, baseWits, CborSimpleValue.NULL, CborSimpleValue.TRUE))
        val invalidTx = CborArray(mutableListOf(baseBody, baseWits, CborSimpleValue.NULL, CborSimpleValue.FALSE))
        val auxTx = CborArray(mutableListOf(baseBody, baseWits, aux259, CborSimpleValue.TRUE))

        // Sub-transaction + guards + balance intervals tx
        val subTxBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(addrBytes), CborInteger(1_000_000L))))),
                    CborInteger(15) to CborInteger(1L),
                ),
            )
        val subTx = CborArray(mutableListOf(subTxBody, CborMap(), CborSimpleValue.NULL))
        val richDijkstraBody =
            sampleTxBodyMap(
                extraFields =
                    mapOf(
                        14L to CborArray(mutableListOf(CardanoCredential.KeyHash(hash28A).toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                        23L to CborArray(mutableListOf(subTx)),
                        25L to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(ByteArray(29) { if (it == 0) 0xe1.toByte() else 9 }) to CborInteger(500L))),
                        26L to
                            CborMap(
                                linkedMapOf<CborDataItem, CborDataItem>(
                                    cborBytes(ByteArray(29) { if (it == 0) 0xe1.toByte() else 9 }) to CborArray(mutableListOf(CborInteger(100L), CborSimpleValue.NULL)),
                                ),
                            ),
                    ),
            )
        val richTx = CborArray(mutableListOf(richDijkstraBody, baseWits, CborSimpleValue.NULL, CborSimpleValue.TRUE))

        // Plutus V4 + native script + map redeemers tx
        val plutusV4Wits =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(1) to
                        CborArray(
                            mutableListOf(CardanoNativeScript.PubKey(hash28A).toDataItem()),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(5) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborArray(mutableListOf(CborInteger(0L), CborInteger(0L))) to
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(42L),
                                            CborArray(mutableListOf(CborInteger(1000L), CborInteger(2000L))),
                                        ),
                                    ),
                            ),
                        ),
                    CborInteger(8) to CborArray(mutableListOf(cborBytes(byteArrayOf(0x01, 0x02, 0x03))), tag = CborTag(CborSet.SET_TAG)),
                ),
            )
        val plutusV4Tx = CborArray(mutableListOf(baseBody, plutusV4Wits, CborSimpleValue.NULL, CborSimpleValue.TRUE))

        // Multi-asset output tx
        val multiAssetMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    cborBytes(hash28A) to
                        CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes("TOKEN".encodeToByteArray()) to CborInteger(99L))),
                ),
            )
        val multiAssetBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(CardanoTxInput(hash32A, 1).toDataItem())),
                    CborInteger(1) to
                        CborArray(
                            mutableListOf(
                                CborArray(
                                    mutableListOf(
                                        cborBytes(addrBytes),
                                        CborArray(mutableListOf(CborInteger(2_000_000L), multiAssetMap)),
                                    ),
                                ),
                            ),
                        ),
                    CborInteger(2) to CborInteger(180_000L),
                ),
            )
        val multiAssetTx = CborArray(mutableListOf(multiAssetBody, baseWits, CborSimpleValue.NULL, CborSimpleValue.TRUE))

        // Max uint64 block header + tx
        val maxU64Body = sampleTxBodyMap(fee = ULong.MAX_VALUE, lovelace = ULong.MAX_VALUE)
        val maxU64Tx = CborArray(mutableListOf(maxU64Body, baseWits, CborSimpleValue.NULL, CborSimpleValue.TRUE))

        val leiosCert = LeiosCertificate(ByteArray(128) { 7 }, ByteArray(48) { 8 }).toDataItem()
        val perasCert = cborBytes(ByteArray(96) { 9 })

        val rawBlocks: List<CborArray> =
            listOf(
                // 1. Empty block
                CborArray(
                    mutableListOf(
                        samplePraosHeader(1uL, 10uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 2. Single valid tx
                CborArray(
                    mutableListOf(
                        samplePraosHeader(2uL, 20uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(validTx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 3. Single invalid tx (is_valid = false)
                CborArray(
                    mutableListOf(
                        samplePraosHeader(3uL, 30uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(invalidTx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 4. Multi-tx with mixed validity and #6.259 auxiliary_data
                CborArray(
                    mutableListOf(
                        samplePraosHeader(4uL, 40uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(validTx, invalidTx, auxTx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 5. Leios cert present, Peras cert null
                CborArray(
                    mutableListOf(
                        samplePraosHeader(5uL, 50uL, CardanoEra.DIJKSTRA, containsLeiosCert = true),
                        CborArray(mutableListOf(CborArray(mutableListOf(validTx)), leiosCert, CborSimpleValue.NULL)),
                    ),
                ),
                // 6. Leios cert null, Peras cert present
                CborArray(
                    mutableListOf(
                        samplePraosHeader(6uL, 60uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(validTx)), CborSimpleValue.NULL, perasCert)),
                    ),
                ),
                // 7. Both Leios & Peras certs + EB announcement
                CborArray(
                    mutableListOf(
                        samplePraosHeader(
                            7uL,
                            70uL,
                            CardanoEra.DIJKSTRA,
                            containsLeiosCert = true,
                            ebAnnouncement = EbReferencesAnnouncement(hash32B, 4096L),
                        ),
                        CborArray(mutableListOf(CborArray(mutableListOf(validTx)), leiosCert, perasCert)),
                    ),
                ),
                // 8. Sub-transactions + guards + direct_deposits + balance_intervals
                CborArray(
                    mutableListOf(
                        samplePraosHeader(8uL, 80uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(richTx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 9. Plutus V4 + native scripts + map redeemers
                CborArray(
                    mutableListOf(
                        samplePraosHeader(9uL, 90uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(plutusV4Tx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 10. Multi-asset output
                CborArray(
                    mutableListOf(
                        samplePraosHeader(10uL, 100uL, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(multiAssetTx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 11. Max uint64 header and coin values
                CborArray(
                    mutableListOf(
                        samplePraosHeader(ULong.MAX_VALUE, ULong.MAX_VALUE, CardanoEra.DIJKSTRA),
                        CborArray(mutableListOf(CborArray(mutableListOf(maxU64Tx)), CborSimpleValue.NULL, CborSimpleValue.NULL)),
                    ),
                ),
                // 12. Untagged set inputs inside Dijkstra block
                CborArray(
                    mutableListOf(
                        samplePraosHeader(12uL, 120uL, CardanoEra.DIJKSTRA),
                        CborArray(
                            mutableListOf(
                                CborArray(
                                    mutableListOf(
                                        CborArray(
                                            mutableListOf(
                                                sampleTxBodyMap(taggedInputs = false),
                                                baseWits,
                                                CborSimpleValue.NULL,
                                                CborSimpleValue.TRUE,
                                            ),
                                        ),
                                    ),
                                ),
                                CborSimpleValue.NULL,
                                CborSimpleValue.NULL,
                            ),
                        ),
                    ),
                ),
            )

        // Encode fixtures 1..12 as standard [8, block], plus 13 (Tag 24 inner), 14 (non-canonical inner slice), 15 (indefinite outer [8, block])
        val encodedHfcFixtures = mutableListOf<Pair<ByteArray, ByteArray>>()
        for (rawBlock in rawBlocks) {
            val innerBytes = Cbor.encodeToByteArray(rawBlock, CardanoEra.DIJKSTRA.encoderConfig)
            val hfcBytes =
                Cbor.encodeToByteArray(
                    CborArray(mutableListOf(CborInteger(8L), rawBlock)),
                    CardanoEra.DIJKSTRA.encoderConfig,
                )
            encodedHfcFixtures.add(hfcBytes to innerBytes)
        }

        // 13. Tag 24 embedded CBOR inside [8, #6.24(bstr .cbor block)]
        val fixture13Inner = Cbor.encodeToByteArray(rawBlocks[1], CardanoEra.DIJKSTRA.encoderConfig)
        val fixture13Hfc =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf(CborInteger(8L), KeepRaw.encodeTag24(fixture13Inner))),
                CardanoEra.DIJKSTRA.encoderConfig,
            )
        encodedHfcFixtures.add(fixture13Hfc to fixture13Inner)

        // 14. Non-canonical inner block wire bytes (indefinite outer block array 0x9f ... 0xff) preserved in KeepRaw
        val nonCanonicalInner =
            ByteArrayOutputStream().apply {
                write(0x9f) // indefinite 2-element block array
                write(Cbor.encodeToByteArray(rawBlocks[1][0], CardanoEra.DIJKSTRA.encoderConfig))
                write(Cbor.encodeToByteArray(rawBlocks[1][1], CardanoEra.DIJKSTRA.encoderConfig))
                write(0xff)
            }.toByteArray()
        val fixture14Hfc =
            ByteArrayOutputStream().apply {
                write(0x82)
                write(0x08)
                write(nonCanonicalInner)
            }.toByteArray()
        encodedHfcFixtures.add(fixture14Hfc to nonCanonicalInner)

        // 15. Indefinite outer HFC wrapper 0x9f 0x08 <inner> 0xff
        val fixture15Inner = Cbor.encodeToByteArray(rawBlocks[3], CardanoEra.DIJKSTRA.encoderConfig)
        val fixture15Hfc =
            ByteArrayOutputStream().apply {
                write(0x9f)
                write(0x08)
                write(fixture15Inner)
                write(0xff)
            }.toByteArray()
        encodedHfcFixtures.add(fixture15Hfc to fixture15Inner)

        assertEquals(15, encodedHfcFixtures.size)

        for ((idx, pair) in encodedHfcFixtures.withIndex()) {
            val (hfcBytes, expectedInnerBytes) = pair
            val decodedFromHfc = DijkstraBlock.decode(hfcBytes)
            val decodedFromRaw = DijkstraBlock.decode(expectedInnerBytes)
            assertContentEquals(
                expectedInnerBytes,
                decodedFromHfc.rawBytes(),
                "Fixture #${idx + 1} KeepRaw should retain unwrapped inner DijkstraBlock bytes",
            )
            assertEquals(decodedFromRaw.value, decodedFromHfc.value, "Fixture #${idx + 1} DijkstraBlock equality mismatch")
            assertEquals(decodedFromRaw, decodedFromHfc, "Fixture #${idx + 1} KeepRaw<DijkstraBlock> equality mismatch")

            val fromItem = DijkstraBlock.fromDataItem(Cbor.decodeFull(hfcBytes, CardanoEra.DIJKSTRA.decoderConfig))
            assertEquals(decodedFromRaw.value, fromItem)
        }

        // Verify max uint64 fixture (#11) preserved ULong.MAX_VALUE
        val maxBlock = DijkstraBlock.decode(encodedHfcFixtures[10].first).value
        assertEquals(ULong.MAX_VALUE, maxBlock.header.value.headerBody.value.blockNumberU64)
        assertEquals(ULong.MAX_VALUE, maxBlock.header.value.headerBody.value.slotU64)
        assertEquals(ULong.MAX_VALUE, maxBlock.blockBody.transactions.single().value.body.value.feeU64)
        assertEquals(ULong.MAX_VALUE, maxBlock.blockBody.transactions.single().value.body.value.outputs.single().lovelaceU64)

        // Wrong HFC era tags (0..7) and unknown tag (9) must fail with CborException
        for (wrongTag in listOf(0L, 1L, 2L, 5L, 6L, 7L, 9L)) {
            val wrongHfc = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(wrongTag), rawBlocks[0])))
            assertFailsWith<CborException>("Expected HFC tag $wrongTag to fail DijkstraBlock.decode") {
                DijkstraBlock.decode(wrongHfc)
            }
        }
    }

    @Test
    fun `CardanoTransactionReader decodes all 8 Conway transaction fixtures plus Alonzo Babbage and Dijkstra tuples`() {
        val wits =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(sampleVkeyWitness(1)), tag = CborTag(CborSet.SET_TAG)),
                ),
            )
        val bodyTagged = sampleTxBodyMap(taggedInputs = true)
        val bodyUntagged =
            sampleTxBodyMap(
                taggedInputs = false,
                mapOutput = false,
                extraFields =
                    mapOf(
                        13L to CborArray(mutableListOf(CardanoTxInput(hash32B, 2).toDataItem())),
                        14L to CborArray(mutableListOf(cborBytes(hash28A))),
                        18L to CborArray(mutableListOf(CardanoTxInput(hash32A, 3).toDataItem())),
                    ),
            )
        val aux259 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(1L) to CborTextString("conway"))),
                    CborInteger(1) to CborArray(mutableListOf(CardanoNativeScript.PubKey(hash28A).toDataItem())),
                ),
                tag = CborTag(CborTag.EXPLICIT_MAP),
            )
        val legacyAuxMap = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(721L) to CborTextString("nft")))
        val allegraAuxArray =
            CborArray(
                mutableListOf(
                    legacyAuxMap,
                    CborArray(mutableListOf(CardanoNativeScript.InvalidBefore(100L).toDataItem())),
                ),
            )

        val conwayFixtures: List<Pair<ByteArray, Boolean>> =
            listOf(
                // 1. [body(#6.258), wits, true, null]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.TRUE, CborSimpleValue.NULL))) to true,
                // 2. [body(untagged sets), wits, true, null]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyUntagged, wits, CborSimpleValue.TRUE, CborSimpleValue.NULL))) to true,
                // 3. [body, wits, false, null]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.FALSE, CborSimpleValue.NULL))) to false,
                // 4. [body, wits, true, #6.259({...})]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.TRUE, aux259))) to true,
                // 5. [body, wits, true, legacy_metadata_map]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.TRUE, legacyAuxMap))) to true,
                // 6. [body, wits, true, allegra_array_aux]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.TRUE, allegraAuxArray))) to true,
                // 7. 3-element [body, wits, null]
                Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.NULL))) to true,
                // 8. HFC-wrapped [7, [body, wits, true, #6.259({...})]]
                Cbor.encodeToByteArray(
                    CborArray(
                        mutableListOf(
                            CborInteger(7L),
                            CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.TRUE, aux259)),
                        ),
                    ),
                ) to true,
            )

        assertEquals(8, conwayFixtures.size)
        for ((idx, entry) in conwayFixtures.withIndex()) {
            val (txBytes, expectedValid) = entry
            val decoded = CardanoTransactionReader.decode(txBytes, CardanoEra.CONWAY)
            assertEquals(CardanoEra.CONWAY, decoded.value.era, "Conway tx fixture #${idx + 1} era")
            assertEquals(expectedValid, decoded.value.isValid, "Conway tx fixture #${idx + 1} isValid")
            assertEquals(1, decoded.value.body.value.inputs.size)
            assertEquals(1, decoded.value.witnessSet.vkeyWitnessCount)
            // Auto-detect overload also succeeds
            val autoDecoded = CardanoTransactionReader.decode(txBytes)
            assertEquals(decoded, autoDecoded)
        }
        assertNotNull(CardanoTransactionReader.decode(conwayFixtures[3].first).value.auxiliaryData)
        assertNotNull(CardanoTransactionReader.decode(conwayFixtures[7].first).value.auxiliaryData)

        // Alonzo (tag 5), Babbage (tag 6), and Shelley (tag 2, 3-element) transactions with untagged witness arrays
        val untaggedWits =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(sampleVkeyWitness(2))),
                ),
            )
        val alonzoTx =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborInteger(5L),
                        CborArray(mutableListOf(bodyUntagged, untaggedWits, CborSimpleValue.FALSE, CborSimpleValue.NULL)),
                    ),
                ),
            )
        val decodedAlonzo = CardanoTransactionReader.decode(alonzoTx)
        assertEquals(CardanoEra.ALONZO, decodedAlonzo.value.era)
        assertFalse(decodedAlonzo.value.isValid)

        val babbageTx =
            Cbor.encodeToByteArray(
                CborArray(mutableListOf(bodyUntagged, untaggedWits, CborSimpleValue.TRUE, CborSimpleValue.NULL)),
            )
        assertEquals(CardanoEra.BABBAGE, CardanoTransactionReader.decode(babbageTx, CardanoEra.BABBAGE).value.era)

        val shelleyTx = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyUntagged, untaggedWits, CborSimpleValue.NULL)))
        assertEquals(CardanoEra.SHELLEY, CardanoTransactionReader.decode(shelleyTx, CardanoEra.SHELLEY).value.era)

        // Dijkstra block_transaction [body, wits, aux, is_valid] & mempool_transaction [body, wits, aux] / [body, wits, true, aux]
        val dijkstraBlockTx =
            Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, aux259, CborSimpleValue.FALSE)))
        val decodedDijkstraBlockTx = CardanoTransactionReader.decode(dijkstraBlockTx)
        assertEquals(CardanoEra.DIJKSTRA, decodedDijkstraBlockTx.value.era)
        assertFalse(decodedDijkstraBlockTx.value.isValid)
        assertNotNull(decodedDijkstraBlockTx.value.auxiliaryData)

        val dijkstraMempool3 = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, aux259)))
        val dijkstraMempool4 = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.TRUE, aux259)))
        assertEquals(CardanoEra.DIJKSTRA, CardanoTransactionReader.decodeMempool(dijkstraMempool3, CardanoEra.DIJKSTRA).value.era)
        assertEquals(CardanoEra.DIJKSTRA, CardanoTransactionReader.decodeMempool(dijkstraMempool4, CardanoEra.DIJKSTRA).value.era)

        val dijkstraMempoolInvalid = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyTagged, wits, CborSimpleValue.FALSE, aux259)))
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeMempool(dijkstraMempoolInvalid, CardanoEra.DIJKSTRA)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decode(byteArrayOf(0x82.toByte(), 0x00, 0x80.toByte()))
        }
    }

    @Test
    fun `Mainnet conway-v11 Preview 4821137 and Preprod 5183974 block profiles decode cleanly`() {
        // 1. Mainnet conway-v11.block profile: HFC [7, block] with untagged sets AND duplicate #6.258 + untagged nonempty_list witnesses
        val dupVkey = sampleVkeyWitness(7)
        val dupBootstrap = sampleBootstrapWitness(9)
        val dupNative = CardanoNativeScript.PubKey(hash28A).toDataItem()
        val dupDatum = CborInteger(12345L)
        val conwayV11Wits =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(dupVkey, dupVkey), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to CborArray(mutableListOf(dupNative, dupNative), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(2) to CborArray(mutableListOf(dupBootstrap, dupBootstrap)),
                    CborInteger(4) to CborArray(mutableListOf(dupDatum, dupDatum), tag = CborTag(CborSet.SET_TAG)),
                ),
            )
        val conwayV11Body = sampleTxBodyMap(taggedInputs = false)
        val conwayV11Block =
            CborArray(
                mutableListOf(
                    CborInteger(7L),
                    CborArray(
                        mutableListOf(
                            samplePraosHeader(11_000_000uL, 135_000_000uL, CardanoEra.CONWAY),
                            CborArray(mutableListOf(conwayV11Body)),
                            CborArray(mutableListOf(conwayV11Wits)),
                            CborMap(),
                            CborArray(),
                        ),
                    ),
                ),
            )
        val conwayV11Txs =
            CardanoTransactionReader.decodeBlockTransactions(
                Cbor.encodeToByteArray(conwayV11Block, CardanoEra.CONWAY.encoderConfig),
            )
        assertEquals(1, conwayV11Txs.size)
        val v11Tx = conwayV11Txs.single()
        assertEquals(CardanoEra.CONWAY, v11Tx.era)
        assertTrue(v11Tx.isValid)
        // Duplicate nonempty_list entries in Conway preserve exact wire witness counts while deduplicating CborSet views!
        assertEquals(2, v11Tx.witnessSet.vkeyWitnessCount)
        assertEquals(2, v11Tx.witnessSet.bootstrapWitnessCount)
        assertEquals(1, v11Tx.witnessSet.nativeScripts?.size)
        assertEquals(1, v11Tx.witnessSet.plutusData?.size)

        // Verify DIJKSTRA still rejects duplicate vkeywitness entries (nonempty_set in Dijkstra)
        assertFailsWith<CborException> {
            CardanoWitnessSet.fromDataItem(conwayV11Wits, CardanoEra.DIJKSTRA)
        }

        // 2. Preview 4821137 block profile: HFC [7, block] with multiple txs, auxiliary_data_set {1: aux}, invalid_transactions [1]
        val previewAux =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(42L) to CborTextString("preview-4821137"))),
                ),
                tag = CborTag(CborTag.EXPLICIT_MAP),
            )
        val previewWits = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(0) to CborArray(mutableListOf(dupVkey))))
        val previewBlock =
            CborArray(
                mutableListOf(
                    CborInteger(7L),
                    CborArray(
                        mutableListOf(
                            samplePraosHeader(4_821_137uL, 65_000_000uL, CardanoEra.CONWAY),
                            CborArray(mutableListOf(sampleTxBodyMap(fee = 170_000uL), sampleTxBodyMap(fee = 250_000uL))),
                            CborArray(mutableListOf(previewWits, previewWits)),
                            CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(1L) to previewAux)),
                            CborArray(mutableListOf(CborInteger(1L))),
                        ),
                    ),
                ),
            )
        val previewTxs =
            CardanoTransactionReader.decodeBlockTransactions(
                Cbor.encodeToByteArray(previewBlock, CardanoEra.CONWAY.encoderConfig),
            )
        assertEquals(2, previewTxs.size)
        assertTrue(previewTxs[0].isValid)
        assertNull(previewTxs[0].auxiliaryData)
        assertFalse(previewTxs[1].isValid)
        assertNotNull(previewTxs[1].auxiliaryData)

        // 3. Preprod 5183974 block profile: HFC [7, block] with 5,383 nested ScriptAll nodes built iteratively as raw CBOR bytes
        val depth = 5_383
        val deepScriptBytes = buildNestedNativeScriptCbor(depth, tag = 1, leafKeyHash = hash28A)
        val headerBytes = Cbor.encodeToByteArray(samplePraosHeader(5_183_974uL, 71_000_000uL, CardanoEra.CONWAY))
        val txBodyBytes = Cbor.encodeToByteArray(sampleTxBodyMap())
        val preprod5183974Bytes =
            ByteArrayOutputStream(deepScriptBytes.size + 1024).apply {
                write(0x82) // [7, block]
                write(0x07)
                write(0x85) // 5-element Conway block
                write(headerBytes)
                write(0x81) // [txBody]
                write(txBodyBytes)
                write(0x81) // [witnessSet]
                write(0xa1) // { 1: [deepScript] }
                write(0x01)
                write(0x81)
                write(deepScriptBytes)
                write(0xa0) // {} auxiliary_data_set
                write(0x80) // [] invalid_transactions
            }.toByteArray()

        // Default CardanoTransactionReader nesting depth (> 10,772) decodes 5,383-deep native script directly,
        // while an explicit Conway preset cap (maxNestingDepth = 1000) still fails as configured.
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(preprod5183974Bytes, CardanoEra.CONWAY.decoderConfig)
        }
        val preprodTxs = CardanoTransactionReader.decodeBlockTransactions(preprod5183974Bytes)
        val unboundedConwayConfig =
            CardanoEra.CONWAY.decoderConfig.copy(
                streamConstraints = technology.westberg.kotlinx.cbor.CborStreamConstraints.UNBOUNDED,
            )
        assertEquals(1, preprodTxs.size)
        val decodedDeepScript = assertNotNull(preprodTxs.single().witnessSet.nativeScripts).single()
        assertIs<CardanoNativeScript.All>(decodedDeepScript)

        // Iterative toDataItem, equals, and hashCode on 5,383-deep AST without StackOverflowError
        val redecodedCopy =
            CardanoNativeScript.fromDataItem(Cbor.decodeFull(deepScriptBytes, unboundedConwayConfig))
        assertEquals(decodedDeepScript, redecodedCopy)
        assertEquals(decodedDeepScript.hashCode(), redecodedCopy.hashCode())
        assertEquals(decodedDeepScript, CardanoNativeScript.fromDataItem(decodedDeepScript.toDataItem()))

        val differentLeafScript =
            CardanoNativeScript.fromDataItem(
                Cbor.decodeFull(buildNestedNativeScriptCbor(depth, tag = 1, leafKeyHash = hash28B), unboundedConwayConfig),
            )
        assertNotEquals(decodedDeepScript, differentLeafScript)

        // Also verify 5,383-deep AnyScript (tag 2) and NOfK (tag 3) iterative round-trips
        val deepAny =
            CardanoNativeScript.fromDataItem(
                Cbor.decodeFull(buildNestedNativeScriptCbor(depth, tag = 2, leafKeyHash = hash28A), unboundedConwayConfig),
            )
        assertEquals(deepAny, CardanoNativeScript.fromDataItem(deepAny.toDataItem()))

        val deepNOfK =
            CardanoNativeScript.fromDataItem(
                Cbor.decodeFull(buildNestedNOfKNativeScriptCbor(depth, leafKeyHash = hash28A), unboundedConwayConfig),
            )
        assertEquals(deepNOfK, CardanoNativeScript.fromDataItem(deepNOfK.toDataItem()))
    }

    private fun buildNestedNativeScriptCbor(
        depth: Int,
        tag: Int,
        leafKeyHash: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(depth * 3 + 32)
        repeat(depth) {
            out.write(0x82) // [tag, [child]]
            out.write(tag)
            out.write(0x81)
        }
        out.write(0x82) // [0, h'<28 bytes>']
        out.write(0x00)
        out.write(0x58)
        out.write(28)
        out.write(leafKeyHash)
        return out.toByteArray()
    }

    private fun buildNestedNOfKNativeScriptCbor(
        depth: Int,
        leafKeyHash: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(depth * 4 + 32)
        repeat(depth) {
            out.write(0x83) // [3, 1, [child]]
            out.write(0x03)
            out.write(0x01)
            out.write(0x81)
        }
        out.write(0x82)
        out.write(0x00)
        out.write(0x58)
        out.write(28)
        out.write(leafKeyHash)
        return out.toByteArray()
    }

    @Test
    fun `KeepRaw encode appends sequentially KeepRaw equals compares wire bytes and DijkstraSubTransaction checks witnessSet`() {
        // Sequential KeepRaw.encode(buffer) concatenates 0102 and 050607 into 0102050607 without overwriting
        val first = KeepRaw.unsafeFromRawBytes("first", "0102".hexToByteArray())
        val second = KeepRaw.unsafeFromRawBytes("second", "050607".hexToByteArray())

        val buf = LongByteBuffer.allocate(5L)
        assertSame(buf, first.encode(buf))
        assertEquals(2L, buf.position())
        assertSame(buf, second.encode(buf))
        assertEquals(5L, buf.position())
        buf.flip()
        assertEquals("0102050607", buf.toByteArray().toHexString())

        // KeepRaw.encode(null) returns a readable buffer positioned at 0
        val fresh = first.encode()
        assertEquals("0102", fresh.toByteArray().toHexString())

        // KeepRaw.equals / hashCode for a class that does NOT override Object.equals
        class OpaqueBox(val label: String)
        val rawA = KeepRaw.unsafeFromRawBytes(OpaqueBox("x"), "820102".hexToByteArray())
        val rawB = KeepRaw.unsafeFromRawBytes(OpaqueBox("y"), "820102".hexToByteArray())
        val rawDifferentWire = KeepRaw.unsafeFromRawBytes(OpaqueBox("x"), "82011802".hexToByteArray())
        assertEquals(rawA, rawB)
        assertEquals(rawA.hashCode(), rawB.hashCode())
        assertNotEquals(rawA, rawDifferentWire)

        // KeepRaw.equals / hashCode for ByteArray values
        val bytesA = KeepRaw.unsafeFromRawBytes(byteArrayOf(1, 2, 3), "43010203".hexToByteArray())
        val bytesB = KeepRaw.unsafeFromRawBytes(byteArrayOf(1, 2, 3), "43010203".hexToByteArray())
        val bytesDiff = KeepRaw.unsafeFromRawBytes(byteArrayOf(1, 2, 4), "43010203".hexToByteArray())
        assertEquals(bytesA, bytesB)
        assertEquals(bytesA.hashCode(), bytesB.hashCode())
        assertNotEquals(bytesA, bytesDiff)

        // DijkstraSubTransaction.equals and hashCode must check witnessSet (e.g. witness counts)
        val subBodyBytes =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                        CborInteger(1) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(addrBytes), CborInteger(100L))))),
                    ),
                ),
            )
        val subBodyKeepRaw = KeepRaw.decodeFull(subBodyBytes, CardanoEra.DIJKSTRA) { DijkstraSubTxBody.fromDataItem(it) }
        val wits1 =
            CardanoWitnessSet.fromDataItem(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(sampleVkeyWitness(1)), tag = CborTag(CborSet.SET_TAG)),
                    ),
                ),
                CardanoEra.DIJKSTRA,
            )
        val wits2 =
            CardanoWitnessSet.fromDataItem(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to
                            CborArray(mutableListOf(sampleVkeyWitness(1), sampleVkeyWitness(2)), tag = CborTag(CborSet.SET_TAG)),
                    ),
                ),
                CardanoEra.DIJKSTRA,
            )
        val subTx1 = DijkstraSubTransaction(subBodyKeepRaw, wits1, null)
        val subTx1Copy = DijkstraSubTransaction(subBodyKeepRaw, wits1, null)
        val subTx2 = DijkstraSubTransaction(subBodyKeepRaw, wits2, null)
        assertEquals(subTx1, subTx1Copy)
        assertEquals(subTx1.hashCode(), subTx1Copy.hashCode())
        assertNotEquals(subTx1, subTx2)
    }

    @Test
    fun `CardanoTxBody rawFields CardanoTxOutput multiAsset and ULong accessors preserve full uint64`() {
        val multiAssetMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    cborBytes(hash28A) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                cborBytes("HOSKY".encodeToByteArray()) to CborInteger(BigInteger(1, u64BigEndian(ULong.MAX_VALUE))),
                            ),
                        ),
                ),
            )

        // Legacy 2-element array output and post-Alonzo map output with multi-asset map and ULong.MAX_VALUE coin
        val maxCoinItem = CborInteger(BigInteger(1, u64BigEndian(ULong.MAX_VALUE)))
        val legacyMultiAssetOut =
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(addrBytes), CborArray(mutableListOf(maxCoinItem, multiAssetMap)))),
                CardanoEra.CONWAY,
            )
        assertEquals(ULong.MAX_VALUE, legacyMultiAssetOut.lovelaceU64)
        assertEquals(multiAssetMap, legacyMultiAssetOut.multiAsset)

        val mapMultiAssetOutItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to cborBytes(addrBytes),
                    CborInteger(1) to CborArray(mutableListOf(maxCoinItem, multiAssetMap)),
                ),
            )
        val mapMultiAssetOut = CardanoTxOutput.fromDataItem(mapMultiAssetOutItem, CardanoEra.CONWAY)
        assertEquals(ULong.MAX_VALUE, mapMultiAssetOut.lovelaceU64)
        assertEquals(multiAssetMap, mapMultiAssetOut.multiAsset)
        assertEquals(2, mapMultiAssetOut.rawFields.size)

        // Non-map multiasset inside [coin, non_map] must fail
        assertFailsWith<CborException> {
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(addrBytes), CborArray(mutableListOf(CborInteger(1L), CborInteger(2L))))),
                CardanoEra.CONWAY,
            )
        }

        val mintMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    cborBytes(hash28A) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                cborBytes("HOSKY".encodeToByteArray()) to CborInteger(Long.MAX_VALUE),
                            ),
                        ),
                ),
            )

        // CardanoTxBody retaining keys 4, 5, 6, 7, 9, 15, 16, 17, 19, 20 and ULong.MAX_VALUE uint64 fields
        val unmodeledEntries =
            mapOf<Long, CborDataItem>(
                3L to maxCoinItem, // ttl = 2^64 - 1
                4L to CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(0L), CardanoCredential.KeyHash(hash28A).toDataItem())))),
                5L to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(ByteArray(29) { if (it == 0) 0xe1.toByte() else 1 }) to CborInteger(500L))),
                6L to CborArray(mutableListOf(CborMap(), CborInteger(100L))),
                7L to cborBytes(hash32A),
                8L to maxCoinItem, // validity_interval_start = 2^64 - 1
                9L to mintMap,
                15L to CborInteger(1L),
                16L to mapMultiAssetOutItem,
                17L to maxCoinItem,
                19L to
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborArray(mutableListOf(CborInteger(0L), cborBytes(hash28A))) to
                                CborMap(
                                    linkedMapOf<CborDataItem, CborDataItem>(
                                        CborArray(mutableListOf(cborBytes(hash32A), CborInteger(0L))) to
                                            CborArray(mutableListOf(CborInteger(1L), CborSimpleValue.NULL)),
                                    ),
                                ),
                        ),
                    ),
                20L to
                    CborArray(
                        mutableListOf(
                            CborArray(
                                mutableListOf(
                                    CborInteger(0L),
                                    cborBytes(ByteArray(29) { if (it == 0) 0xe1.toByte() else 2 }),
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(4L),
                                            CborSimpleValue.NULL,
                                            CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                                            CborMap(),
                                            UnitInterval.of(1L, 2L).toDataItem(),
                                        ),
                                    ),
                                    CborArray(mutableListOf(CborTextString("https://gov"), cborBytes(hash32A))),
                                ),
                            ),
                        ),
                    ),
                21L to maxCoinItem,
                22L to maxCoinItem,
            )
        val txBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to
                        CborArray(
                            mutableListOf(CardanoTxInput(hash32A, 0xffff_ffffuL).toDataItem()),
                            tag = CborTag(CborSet.SET_TAG),
                        ),
                    CborInteger(1) to CborArray(mutableListOf(mapMultiAssetOutItem)),
                    CborInteger(2) to maxCoinItem,
                ).apply {
                    for ((k, v) in unmodeledEntries) {
                        put(CborInteger(k), v)
                    }
                },
            )

        val txBodyBytes = Cbor.encodeToByteArray(txBodyMap, CardanoEra.CONWAY.encoderConfig)
        val decodedBodyKeepRaw = CardanoTxBody.decodeKeepRaw(txBodyBytes, CardanoEra.CONWAY)
        val decodedBodyCopy = CardanoTxBody.decodeKeepRaw(txBodyBytes, CardanoEra.CONWAY)
        assertEquals(decodedBodyKeepRaw, decodedBodyCopy)
        assertEquals(decodedBodyKeepRaw.hashCode(), decodedBodyCopy.hashCode())

        val body = decodedBodyKeepRaw.value
        val requiredRetainedKeys = listOf(4L, 5L, 6L, 7L, 9L, 15L, 16L, 17L, 19L, 20L)
        for (key in requiredRetainedKeys) {
            assertTrue(key in body.rawFields, "Expected CardanoTxBody.rawFields to retain key $key")
            assertEquals(unmodeledEntries.getValue(key), body.rawFields[key], "Mismatch on rawFields[$key]")
        }
        assertEquals(mintMap, body.rawFields[9L])

        // Full uint32 input index and full 2^64 - 1 ULong/BigInteger preservation across outputs, txBody, native scripts, and DijkstraSubTxBody
        assertEquals(0xffff_ffffuL, body.inputs.single().indexU64)
        assertFailsWith<CborException> { CardanoTxInput(hash32A, 0x1_0000_0000uL) }
        assertFailsWith<CborException> { CardanoTxInput(hash32A, ULong.MAX_VALUE) }
        assertEquals(maxCoinItem.value, body.outputs.single().lovelace)
        assertEquals(maxCoinItem.value, body.fee)
        assertEquals(maxCoinItem.value, body.currentTreasuryValue)
        assertEquals(maxCoinItem.value, body.treasuryDonation)
        assertEquals(ULong.MAX_VALUE, body.outputs.single().lovelaceU64)
        assertEquals(ULong.MAX_VALUE, body.feeU64)
        assertEquals(ULong.MAX_VALUE, body.ttlU64)
        assertEquals(ULong.MAX_VALUE, body.validityIntervalStartU64)
        assertEquals(ULong.MAX_VALUE, body.currentTreasuryValueU64)
        assertEquals(ULong.MAX_VALUE, body.treasuryDonationU64)

        val invalidBeforeMax =
            CardanoNativeScript.fromDataItem(CborArray(mutableListOf(CborInteger(4L), maxCoinItem))) as CardanoNativeScript.InvalidBefore
        val invalidHereafterMax =
            CardanoNativeScript.fromDataItem(CborArray(mutableListOf(CborInteger(5L), maxCoinItem))) as CardanoNativeScript.InvalidHereafter
        assertEquals(ULong.MAX_VALUE, invalidBeforeMax.slotU64)
        assertEquals(ULong.MAX_VALUE, invalidHereafterMax.slotU64)
        assertEquals(invalidBeforeMax, CardanoNativeScript.fromDataItem(invalidBeforeMax.toDataItem()))
        assertEquals(invalidHereafterMax, CardanoNativeScript.fromDataItem(invalidHereafterMax.toDataItem()))

        val subBodyMax =
            DijkstraSubTxBody.fromDataItem(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                        CborInteger(1) to CborArray(mutableListOf(mapMultiAssetOutItem)),
                        CborInteger(3) to maxCoinItem,
                        CborInteger(8) to maxCoinItem,
                        CborInteger(9) to mintMap,
                        CborInteger(21) to maxCoinItem,
                        CborInteger(22) to maxCoinItem,
                    ),
                ),
            )
        assertEquals(ULong.MAX_VALUE, subBodyMax.ttlU64)
        assertEquals(ULong.MAX_VALUE, subBodyMax.validityIntervalStartU64)
        assertEquals(ULong.MAX_VALUE, subBodyMax.currentTreasuryValueU64)
        assertEquals(ULong.MAX_VALUE, subBodyMax.treasuryDonationU64)
        assertEquals(mintMap, subBodyMax.rawFields[9L])
    }
}
