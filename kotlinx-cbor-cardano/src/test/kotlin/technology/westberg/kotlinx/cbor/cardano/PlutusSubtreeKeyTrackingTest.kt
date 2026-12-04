package technology.westberg.kotlinx.cbor.cardano

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.AccountBalanceInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoAuxiliaryData
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoRedeemer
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
import technology.westberg.kotlinx.cbor.cardano.ledger.ExUnits
import technology.westberg.kotlinx.cbor.cardano.ledger.LeiosCertificate
import technology.westberg.kotlinx.cbor.cardano.ledger.RedeemerTag
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlutusSubtreeKeyTrackingTest {
    private val rawDupEncoder = Cbor(encoderConfig = CborEncoderConfig(allowDuplicateMapKeys = true))
    private val overwriteDecoderConfig = CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST)

    private fun decodeCollapsedTree(bytes: ByteArray): CborDataItem = Cbor.decodeFull(bytes, overwriteDecoderConfig)

    private fun hash32(seed: Int): ByteArray = ByteArray(32) { ((seed * 31 + it) and 0xff).toByte() }

    private fun hash28(seed: Int): ByteArray = ByteArray(28) { ((seed * 17 + it) and 0xff).toByte() }

    private fun bytesOfLen(
        len: Int,
        seed: Int,
    ): ByteArray = ByteArray(len) { ((seed + it * 7) and 0xff).toByte() }

    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes))

    private fun dupPlutusMapA(): PlutusData.Map =
        PlutusData.Map(
            listOf(
                PlutusData.I(1L) to PlutusData.I(10L),
                PlutusData.I(1L) to PlutusData.I(20L),
            ),
        )

    private fun dupPlutusMapB(): PlutusData.Map =
        PlutusData.Map(
            listOf(
                PlutusData.I(1L) to PlutusData.I(99L),
                PlutusData.I(1L) to PlutusData.I(20L),
            ),
        )

    private fun complexDupPlutusDatum(): PlutusData =
        PlutusData.constrOf(
            0L,
            dupPlutusMapA(),
            PlutusData.Map(
                listOf(
                    PlutusData.B(bytesOfLen(64, 5)) to dupPlutusMapB(),
                    PlutusData.B(bytesOfLen(64, 5)) to PlutusData.listOf(PlutusData.I(-7L), dupPlutusMapA()),
                ),
            ),
        )

    private fun buildTPraosHeaderItem(
        blockNo: Long = 6_000_000L,
        slot: Long = 45_000_000L,
    ): CborDataItem {
        val vrfCert = CborArray(mutableListOf(cborBytes(bytesOfLen(64, 30)), cborBytes(bytesOfLen(80, 40))))
        val body =
            CborArray(
                mutableListOf(
                    CborInteger(blockNo),
                    CborInteger(slot),
                    cborBytes(hash32(50)),
                    cborBytes(hash32(51)),
                    cborBytes(hash32(52)),
                    vrfCert,
                    vrfCert,
                    CborInteger(4096),
                    cborBytes(hash32(53)),
                    cborBytes(hash32(54)),
                    CborInteger(7),
                    CborInteger(120),
                    cborBytes(bytesOfLen(64, 55)),
                    CborInteger(6),
                    CborInteger(0),
                ),
            )
        return CborArray(mutableListOf(body, cborBytes(bytesOfLen(448, 60))))
    }

    private fun buildPraosHeaderItem(
        protoMajor: Long,
        blockNo: Long = 10_500_000L,
        slot: Long = 135_000_000L,
    ): CborDataItem {
        val vrfResult = CborArray(mutableListOf(cborBytes(bytesOfLen(64, 70)), cborBytes(bytesOfLen(80, 71))))
        val opCert =
            CborArray(
                mutableListOf(
                    cborBytes(hash32(72)),
                    CborInteger(12),
                    CborInteger(290),
                    cborBytes(bytesOfLen(64, 73)),
                ),
            )
        val protoVersion = CborArray(mutableListOf(CborInteger(protoMajor), CborInteger(0)))
        val body =
            CborArray(
                mutableListOf(
                    CborInteger(blockNo),
                    CborInteger(slot),
                    cborBytes(hash32(74)),
                    cborBytes(hash32(75)),
                    cborBytes(hash32(76)),
                    vrfResult,
                    CborInteger(16384),
                    cborBytes(hash32(77)),
                    opCert,
                    protoVersion,
                ),
            )
        return CborArray(mutableListOf(body, cborBytes(bytesOfLen(448, 80))))
    }

    private fun buildDijkstraHeaderItem(
        blockNo: Long = 14_000_000L,
        slot: Long = 190_000_000L,
    ): CborDataItem {
        val vrfResult = CborArray(mutableListOf(cborBytes(bytesOfLen(64, 11)), cborBytes(bytesOfLen(80, 12))))
        val opCert =
            CborArray(
                mutableListOf(
                    cborBytes(hash32(13)),
                    CborInteger(15),
                    CborInteger(420),
                    cborBytes(bytesOfLen(64, 14)),
                ),
            )
        val versionInfo = CborArray(mutableListOf(CborInteger(12L), CborInteger(0x6e6f6465L)))
        val ebField = EbReferencesAnnouncement(hash32(201), 4096L).toDataItem()
        val body =
            CborArray(
                mutableListOf(
                    CborInteger(blockNo),
                    CborInteger(slot),
                    cborBytes(hash32(15)),
                    cborBytes(hash32(16)),
                    cborBytes(hash32(17)),
                    vrfResult,
                    CborInteger(32768),
                    cborBytes(hash32(18)),
                    opCert,
                    versionInfo,
                    CborSimpleValue.TRUE,
                    ebField,
                ),
            )
        return CborArray(mutableListOf(body, cborBytes(bytesOfLen(448, 19))))
    }

    private fun buildTxBodyItemForEra(
        era: CardanoEra,
        inlineDatum: PlutusData = complexDupPlutusDatum(),
    ): CborMap {
        val txIn = CardanoTxInput(hash32(1), 0L)
        val addr = bytesOfLen(57, 2)
        val txOut: CborDataItem =
            if (era == CardanoEra.ALONZO) {
                CborArray(
                    mutableListOf(
                        cborBytes(addr),
                        CborInteger(2_000_000L),
                        cborBytes(hash32(3)),
                    ),
                )
            } else {
                val datumWire = inlineDatum.encodeToByteArray()
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to cborBytes(addr),
                        CborInteger(1) to CborInteger(2_000_000L),
                        CborInteger(2) to
                            CborArray(
                                mutableListOf(
                                    CborInteger(1),
                                    KeepRaw.encodeTag24(datumWire),
                                ),
                            ),
                    ),
                )
            }

        val entries =
            linkedMapOf<CborDataItem, CborDataItem>(
                CborInteger(0) to CborSet.of(listOf(txIn)).toDataItem(era) { it.toDataItem() },
                CborInteger(1) to CborArray(mutableListOf(txOut)),
                CborInteger(2) to CborInteger(200_000L),
            )
        if (era == CardanoEra.DIJKSTRA) {
            val guardKey = CardanoCredential.KeyHash(hash28(10))
            val guardScript = CardanoCredential.ScriptHash(hash28(11))
            val subOut =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to cborBytes(addr),
                        CborInteger(1) to CborInteger(1_000_000L),
                        CborInteger(2) to
                            CborArray(
                                mutableListOf(
                                    CborInteger(1),
                                    KeepRaw.encodeTag24(dupPlutusMapA().encodeToByteArray()),
                                ),
                            ),
                    ),
                )
            val subBody =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborSet.of(listOf(CardanoTxInput(hash32(9), 1L))).toDataItem(era) { it.toDataItem() },
                        CborInteger(1) to CborArray(mutableListOf(subOut)),
                        CborInteger(24) to
                            CborMap(
                                linkedMapOf<CborDataItem, CborDataItem>(
                                    guardKey.toDataItem() to dupPlutusMapB().toDataItem(),
                                ),
                            ),
                    ),
                )
            val subWits = buildWitnessSetItemForEra(CardanoEra.DIJKSTRA)
            val subTx = CborArray(mutableListOf(subBody, subWits, CborSimpleValue.NULL))
            entries[CborInteger(23)] = CborArray(mutableListOf(subTx), tag = CborTag(CborSet.SET_TAG))
            entries[CborInteger(24)] =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        guardKey.toDataItem() to inlineDatum.toDataItem(),
                        guardScript.toDataItem() to CborSimpleValue.NULL,
                    ),
                )
        }
        return CborMap(entries)
    }

    private fun buildWitnessSetItemForEra(era: CardanoEra): CborMap {
        val mapA = dupPlutusMapA()
        val mapB = dupPlutusMapB()
        val plutusSetItem: CborDataItem =
            if (era >= CardanoEra.CONWAY) {
                CborArray(
                    mutableListOf(mapA.toDataItem(), mapB.toDataItem()),
                    tag = CborTag(CborSet.SET_TAG),
                )
            } else {
                CborArray(mutableListOf(mapA.toDataItem(), mapB.toDataItem()))
            }
        val redeemersItem: CborDataItem =
            if (era >= CardanoEra.CONWAY) {
                val rTag = if (era >= CardanoEra.DIJKSTRA) 6L else 0L
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborArray(mutableListOf(CborInteger(rTag), CborInteger(0))) to
                            CborArray(mutableListOf(complexDupPlutusDatum().toDataItem(), ExUnits(10_000L, 25_000L).toDataItem())),
                    ),
                )
            } else {
                CborArray(
                    mutableListOf(
                        CborArray(
                            mutableListOf(
                                CborInteger(0),
                                CborInteger(0),
                                complexDupPlutusDatum().toDataItem(),
                                ExUnits(10_000L, 25_000L).toDataItem(),
                            ),
                        ),
                    ),
                )
            }
        return CborMap(
            linkedMapOf<CborDataItem, CborDataItem>(
                CborInteger(4) to plutusSetItem,
                CborInteger(5) to redeemersItem,
            ),
        )
    }

    @Test
    fun `streaming witness redeemer tx body transaction and block decoders preserve duplicate PlutusData Map keys across ALONZO to DIJKSTRA`(): Unit =
        runBlocking {
            val plutusEras = listOf(CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)
            val expectedMapA = dupPlutusMapA()
            val expectedMapB = dupPlutusMapB()
            val expectedDatum = complexDupPlutusDatum()

            // Direct PlutusData.readFrom / readFromBlocking / readCurrentFromBlocking on strict REJECT CborParser
            val datumBytes = expectedDatum.encodeToByteArray()
            for (era in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
                CborParser.fromBytes(datumBytes, era.decoderConfig).use { parser ->
                    assertEquals(expectedDatum, PlutusData.readFromBlocking(parser, era))
                }
                CborParser.fromBytes(datumBytes, era.decoderConfig).use { parser ->
                    assertNotEquals(CborTokenType.END_ARRAY, parser.nextTokenBlocking())
                    assertEquals(expectedDatum, PlutusData.readCurrentFromBlocking(parser, era))
                }
                coroutineScope {
                    val pipe = CborBytePipe(32)
                    launch {
                        pipe.write(datumBytes, 0, datumBytes.size)
                        pipe.close()
                    }
                    CborParser(pipe, era.decoderConfig).use { parser ->
                        assertEquals(expectedDatum, PlutusData.readFrom(parser, era))
                    }
                }
            }

            for (era in plutusEras) {
                val bodyItem = buildTxBodyItemForEra(era, expectedDatum)
                val witsItem = buildWitnessSetItemForEra(era)
                val bodyBytes = rawDupEncoder.encodeToByteArray(bodyItem)
                val witsBytes = rawDupEncoder.encodeToByteArray(witsItem)

                // 1. Witness set streaming (ByteArray and LongByteBuffer)
                val decodedWits = CardanoWitnessSet.decode(witsBytes, era)
                assertEquals(listOf(expectedMapA, expectedMapB), decodedWits.plutusData!!.toList(), "Witness datums mismatch in $era")
                assertEquals(expectedDatum, decodedWits.redeemers.single().data, "Redeemer data mismatch in $era")
                assertEquals(decodedWits, CardanoWitnessSet.decode(LongByteBuffer.wrap(witsBytes), era))

                // 2. TxBody streaming + KeepRaw + rawFields (lazy slice-backed and detached)
                val decodedBodyKeepRaw = CardanoTxBody.decodeKeepRaw(bodyBytes, era)
                assertContentEquals(bodyBytes, decodedBodyKeepRaw.rawBytes())
                val decodedBody = decodedBodyKeepRaw.value
                if (era >= CardanoEra.BABBAGE) {
                    val inlineOpt = assertIs<DatumOption.Inline>(decodedBody.outputs.single().datumOption)
                    assertEquals(expectedDatum, inlineOpt.data.value, "Inline datum mismatch in $era")
                }
                if (era == CardanoEra.DIJKSTRA) {
                    val guardKey = CardanoCredential.KeyHash(hash28(10))
                    val guardScript = CardanoCredential.ScriptHash(hash28(11))
                    assertEquals(expectedDatum, decodedBody.requiredTopLevelGuards?.get(guardKey))
                    assertTrue(decodedBody.requiredTopLevelGuards!!.containsKey(guardScript))
                    assertNull(decodedBody.requiredTopLevelGuards[guardScript])

                    // Lazy rawFields[24L] and rawFields[23L] preserve duplicate PlutusData.Map entries and support hashCode/equals
                    val rawGuardsMap = assertIs<CborMap>(decodedBody.rawFields[24L])
                    val rawGuardDatum = PlutusData.fromDataItem(rawGuardsMap.entryPairs.first().second, CardanoEra.DIJKSTRA)
                    assertEquals(expectedDatum, rawGuardDatum)
                    val rawSubTxs = assertIs<CborArray>(decodedBody.rawFields[23L])
                    assertEquals(1, rawSubTxs.size)

                    // Compare lazy rawFields with detached rawFields (decoded via KeepRaw + fromDataItem and collapsed tree)
                    val fromKeepRawBody =
                        CardanoCbor.DIJKSTRA.decodeKeepRaw(bodyBytes) { CardanoTxBody.fromDataItem(it, CardanoEra.DIJKSTRA) }.value
                    assertEquals(fromKeepRawBody.rawFields.hashCode(), decodedBody.rawFields.hashCode())
                    assertEquals(fromKeepRawBody.rawFields, decodedBody.rawFields)
                    val fromCollapsedBody = CardanoTxBody.fromDataItem(decodeCollapsedTree(bodyBytes), CardanoEra.DIJKSTRA)
                    assertEquals(expectedDatum, fromCollapsedBody.requiredTopLevelGuards?.get(guardKey))
                }

                // 3. Standalone Transaction + HFC-wrapped Transaction (exercises peekUnwrappedTxEra & countTopLevelArrayArity!)
                val txTuple =
                    if (era == CardanoEra.DIJKSTRA) {
                        CborArray(mutableListOf(bodyItem, witsItem, CborSimpleValue.NULL, CborSimpleValue.TRUE))
                    } else {
                        CborArray(mutableListOf(bodyItem, witsItem, CborSimpleValue.TRUE, CborSimpleValue.NULL))
                    }
                val txBytes = rawDupEncoder.encodeToByteArray(txTuple)
                val decodedTx = CardanoTransaction.decode(txBytes, era)
                assertContentEquals(txBytes, decodedTx.rawBytes())
                assertEquals(listOf(expectedMapA, expectedMapB), decodedTx.value.witnessSet.plutusData!!.toList())
                assertEquals(expectedDatum, decodedTx.value.witnessSet.redeemers.single().data)

                // Unwrapped auto-era detection on CONWAY and DIJKSTRA exercises peekUnwrappedTxEra & countTopLevelArrayArity skips!
                if (era >= CardanoEra.CONWAY) {
                    val autoDetectedTx = CardanoTransaction.decode(txBytes)
                    assertEquals(era, autoDetectedTx.value.era)
                    assertEquals(listOf(expectedMapA, expectedMapB), autoDetectedTx.value.witnessSet.plutusData!!.toList())
                }

                val hfcTag = (era.eraId + 1).toLong()
                val hfcTxBytes =
                    rawDupEncoder.encodeToByteArray(
                        CborArray(mutableListOf(CborInteger(hfcTag), txTuple)),
                    )
                val decodedHfcTx = CardanoTransaction.decode(hfcTxBytes)
                assertEquals(era, decodedHfcTx.value.era)
                assertEquals(listOf(expectedMapA, expectedMapB), decodedHfcTx.value.witnessSet.plutusData!!.toList())

                if (era == CardanoEra.DIJKSTRA) {
                    val dijkstraBlockTx = DijkstraTransaction.decodeBlockTransaction(txBytes)
                    assertEquals(listOf(expectedMapA, expectedMapB), dijkstraBlockTx.value.witnessSet.plutusData!!.toList())
                    val mempoolTuple = CborArray(mutableListOf(bodyItem, witsItem, CborSimpleValue.NULL))
                    val mempoolBytes = rawDupEncoder.encodeToByteArray(mempoolTuple)
                    val dijkstraMempoolTx = DijkstraTransaction.decodeMempoolTransaction(mempoolBytes)
                    assertEquals(listOf(expectedMapA, expectedMapB), dijkstraMempoolTx.value.witnessSet.plutusData!!.toList())
                }

                // 4. Unwrapped Block, HFC Block, and BlockFetch Tag-24 wrapped Block (exercises decodeBlockSlice & unwrapTag24SinglePass!)
                val unwrappedBlockItem: CborArray =
                    when (era) {
                        CardanoEra.ALONZO ->
                            CborArray(
                                mutableListOf(
                                    buildTPraosHeaderItem(),
                                    CborArray(mutableListOf(bodyItem)),
                                    CborArray(mutableListOf(witsItem)),
                                    CborMap(),
                                    CborArray(mutableListOf()),
                                ),
                            )
                        CardanoEra.BABBAGE ->
                            CborArray(
                                mutableListOf(
                                    buildPraosHeaderItem(protoMajor = 8L),
                                    CborArray(mutableListOf(bodyItem)),
                                    CborArray(mutableListOf(witsItem)),
                                    CborMap(),
                                    CborArray(mutableListOf()),
                                ),
                            )
                        CardanoEra.CONWAY ->
                            CborArray(
                                mutableListOf(
                                    buildPraosHeaderItem(protoMajor = 10L),
                                    CborArray(mutableListOf(bodyItem)),
                                    CborArray(mutableListOf(witsItem)),
                                    CborMap(),
                                    CborArray(mutableListOf()),
                                ),
                            )
                        CardanoEra.DIJKSTRA ->
                            CborArray(
                                mutableListOf(
                                    buildDijkstraHeaderItem(),
                                    CborArray(
                                        mutableListOf(
                                            CborArray(mutableListOf(txTuple)),
                                            LeiosCertificate(bytesOfLen(128, 70), bytesOfLen(48, 71)).toDataItem(),
                                            cborBytes(bytesOfLen(96, 72)),
                                        ),
                                    ),
                                ),
                            )
                        else -> error("Unexpected era $era")
                    }
                val unwrappedBlockBytes = rawDupEncoder.encodeToByteArray(unwrappedBlockItem)
                val hfcBlockItem = CborArray(mutableListOf(CborInteger(hfcTag), unwrappedBlockItem))
                val hfcBlockBytes = rawDupEncoder.encodeToByteArray(hfcBlockItem)
                val blockFetchWrappedBytes =
                    rawDupEncoder.encodeToByteArray(
                        CborArray(mutableListOf(CborInteger(4L), KeepRaw.encodeTag24(hfcBlockBytes))),
                    )

                val txsFromHfc = CardanoTransactionReader.decodeBlockTransactions(hfcBlockBytes)
                assertEquals(1, txsFromHfc.size)
                assertEquals(listOf(expectedMapA, expectedMapB), txsFromHfc.single().witnessSet.plutusData!!.toList())
                assertEquals(expectedDatum, txsFromHfc.single().witnessSet.redeemers.single().data)

                val txsFromBlockFetch = CardanoTransactionReader.decodeBlockTransactions(blockFetchWrappedBytes)
                assertEquals(1, txsFromBlockFetch.size)
                assertEquals(listOf(expectedMapA, expectedMapB), txsFromBlockFetch.single().witnessSet.plutusData!!.toList())

                val txsFromBlockItem = CardanoTransactionReader.fromBlockDataItem(decodeCollapsedTree(hfcBlockBytes), era)
                assertEquals(1, txsFromBlockItem.size)
                assertEquals(listOf(expectedMapA, expectedMapB), txsFromBlockItem.single().witnessSet.plutusData!!.toList())

                if (era == CardanoEra.DIJKSTRA) {
                    val dijkstraBlock = DijkstraBlock.decode(unwrappedBlockBytes)
                    assertContentEquals(unwrappedBlockBytes, dijkstraBlock.rawBytes())
                    assertEquals(
                        listOf(expectedMapA, expectedMapB),
                        dijkstraBlock.value.blockBody.transactions.single().value.witnessSet.plutusData!!.toList(),
                    )
                }
            }
        }

    @Test
    fun `KeepRaw CardanoCbor CborSet and fromDataItem recover collapsed slices and keep distinct witness datums separate`(): Unit =
        runBlocking {
            val mapA = dupPlutusMapA() // a2010a0114 -> {1: 10, 1: 20}
            val mapB = dupPlutusMapB() // a20118630114 -> {1: 99, 1: 20}
            val datum = complexDupPlutusDatum()
            val datumWire = datum.encodeToByteArray()

            // 1. PlutusData.fromDataItem recovers collapsed entries from OVERWRITE_WITH_LAST and KEEP_FIRST wire slices
            for (policy in listOf(DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST, DuplicateMapKeyPolicy.KEEP_FIRST)) {
                val collapsedItem = Cbor.decodeFull(datumWire, CborDecoderConfig(duplicateMapKeyPolicy = policy))
                for (era in listOf(CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
                    assertEquals(datum, PlutusData.fromDataItem(collapsedItem, era))
                }
            }

            // 2. PlutusData.fromDataItem slice reparse enforces CborStreamConstraints
            val collapsedForDepthCheck =
                Cbor.decodeFull(
                    datumWire,
                    CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST),
                )
            val shallowConstraintConfig =
                CardanoEra.CONWAY.decoderConfig.copy(
                    streamConstraints = CborStreamConstraints(maxNestingDepth = 1),
                )
            CborParser.fromBytes("00".hexToByteArray(), shallowConstraintConfig).close()
            assertFailsWith<CborException> {
                PlutusData.decode(datumWire, shallowConstraintConfig, CardanoEra.CONWAY)
            }
            // Also verify maxDocumentBytes constraint on slice reparse
            val tinyDocParsed =
                Cbor.decodeFull(
                    mapA.encodeToByteArray(),
                    CborDecoderConfig(
                        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
                        streamConstraints = CborStreamConstraints(maxDocumentBytes = 64L),
                    ),
                )
            assertEquals(mapA, PlutusData.fromDataItem(tinyDocParsed, CardanoEra.CONWAY))

            // 3. KeepRaw & CardanoCbor.decodeKeepRaw / decodeTag24 / decodeSet across ALONZO, BABBAGE, CONWAY, DIJKSTRA
            for (era in listOf(CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
                val codec = CardanoCbor(era)
                val customCodec =
                    CardanoCbor(
                        era = era,
                        decoderConfig = era.decoderConfig.copy(streamConstraints = CborStreamConstraints(maxNestingDepth = 128)),
                    )

                val krDatum = codec.decodeKeepRaw(datumWire) { PlutusData.fromDataItem(it, era) }
                assertEquals(datum, krDatum.value)
                assertContentEquals(datumWire, krDatum.rawBytes())

                val krDatumCustom = customCodec.decodeKeepRaw(datumWire) { PlutusData.fromDataItem(it, era) }
                assertEquals(datum, krDatumCustom.value)

                val tag24Bytes = Cbor.encodeToByteArray(KeepRaw.encodeTag24(datumWire))
                val krTag24 = codec.decodeTag24(tag24Bytes) { PlutusData.fromDataItem(it, era) }
                assertEquals(datum, krTag24.value)
                assertContentEquals(datumWire, krTag24.rawBytes())

                // CborSet containing mapA ({1:10, 1:20}) and mapB ({1:99, 1:20}):
                // Under OVERWRITE_WITH_LAST, both collapse to {1: 20}! Verify they stay separate (size == 2) across all paths!
                val setItem =
                    CborArray(
                        mutableListOf(mapA.toDataItem(), mapB.toDataItem()),
                        tag = if (era >= CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null,
                    )
                val setWire = rawDupEncoder.encodeToByteArray(setItem)

                val decodedViaCodecSet = codec.decodeSet(setWire) { PlutusData.fromDataItem(it, era) }
                assertEquals(2, decodedViaCodecSet.size, "Expected 2 distinct PlutusData elements in $era decodeSet")
                assertEquals(listOf(mapA, mapB), decodedViaCodecSet.toList())

                val decodedViaCborSet = CborSet.decode(setWire, era) { PlutusData.fromDataItem(it, era) }
                assertEquals(listOf(mapA, mapB), decodedViaCborSet.toList())

                // Pre-parsed with OVERWRITE_WITH_LAST -> CborSet.fromDataItem
                val preParsedSetTree = decodeCollapsedTree(setWire)
                val fromPreParsedSet = CborSet.fromDataItem(preParsedSetTree, era) { PlutusData.fromDataItem(it, era) }
                assertEquals(2, fromPreParsedSet.size, "Expected CborSet.fromDataItem to keep mapA and mapB separate in $era")
                assertEquals(listOf(mapA, mapB), fromPreParsedSet.toList())

                // Full Babbage/Conway/Dijkstra transaction via decodeKeepRaw and pre-parsed Cbor.decodeFull -> fromDataItem
                val txTuple =
                    if (era == CardanoEra.DIJKSTRA) {
                        CborArray(
                            mutableListOf(
                                buildTxBodyItemForEra(era, datum),
                                buildWitnessSetItemForEra(era),
                                CborSimpleValue.NULL,
                                CborSimpleValue.TRUE,
                            ),
                        )
                    } else {
                        CborArray(
                            mutableListOf(
                                buildTxBodyItemForEra(era, datum),
                                buildWitnessSetItemForEra(era),
                                CborSimpleValue.TRUE,
                                CborSimpleValue.NULL,
                            ),
                        )
                    }
                val txWire = rawDupEncoder.encodeToByteArray(txTuple)
                val keepRawTx = codec.decodeKeepRaw(txWire) { CardanoTransaction.fromDataItem(it, era) }
                assertContentEquals(txWire, keepRawTx.rawBytes())
                val keepRawPlutusSet = keepRawTx.value.witnessSet.plutusData!!
                assertEquals(2, keepRawPlutusSet.size)
                assertEquals(listOf(mapA, mapB), keepRawPlutusSet.toList())

                val preParsedTxItem = decodeCollapsedTree(txWire)
                val txFromCollapsedTree = CardanoTransaction.fromDataItem(preParsedTxItem, era)
                assertEquals(listOf(mapA, mapB), txFromCollapsedTree.witnessSet.plutusData!!.toList())

                // Verify genuine duplicate PlutusData set elements [mapA, mapA] are deduplicated in ALONZO/BABBAGE and rejected in CONWAY/DIJKSTRA
                val trueDupSetItem =
                    CborArray(
                        mutableListOf(mapA.toDataItem(), mapA.toDataItem()),
                        tag = if (era >= CardanoEra.CONWAY) CborTag(CborSet.SET_TAG) else null,
                    )
                val trueDupSetWire = rawDupEncoder.encodeToByteArray(trueDupSetItem)
                if (era.rejectDuplicateSetElements) {
                    assertFailsWith<CborException> {
                        codec.decodeSet(trueDupSetWire) { PlutusData.fromDataItem(it, era) }
                    }
                } else {
                    val deduped = codec.decodeSet(trueDupSetWire) { PlutusData.fromDataItem(it, era) }
                    assertEquals(listOf(mapA), deduped.toList())
                }
            }

            // 4. Selective subtree materialization via parser.readCurrentDataItem + KeepRaw.fromDataItem on CONWAY parser
            val bodyItem = buildTxBodyItemForEra(CardanoEra.CONWAY, datum)
            val bodyWire = rawDupEncoder.encodeToByteArray(bodyItem)
            CborParser.fromBytes(bodyWire, CardanoEra.CONWAY.decoderConfig).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                val item = parser.readCurrentDataItemBlocking()
                val kr = KeepRaw.fromDataItem(item, CardanoEra.CONWAY) { CardanoTxBody.fromDataItem(it, CardanoEra.CONWAY) }
                assertContentEquals(bodyWire, kr.rawBytes())
                val inlineOpt = assertIs<DatumOption.Inline>(kr.value.outputs.single().datumOption)
                assertEquals(datum, inlineOpt.data.value)
            }
            coroutineScope {
                val pipe = CborBytePipe(64)
                launch {
                    val gen = CborGenerator(pipe, config = CborEncoderConfig(allowDuplicateMapKeys = true), closePipeOnClose = true)
                    gen.writeDataItem(bodyItem)
                    gen.closeSuspend()
                }
                CborParser(pipe, CardanoEra.CONWAY.decoderConfig).use { parser ->
                    assertEquals(CborTokenType.START_MAP, parser.nextToken())
                    val item = parser.readCurrentDataItem()
                    val kr = KeepRaw.fromDataItem(item, CardanoEra.CONWAY) { CardanoTxBody.fromDataItem(it, CardanoEra.CONWAY) }
                    val inlineOpt = assertIs<DatumOption.Inline>(kr.value.outputs.single().datumOption)
                    assertEquals(datum, inlineOpt.data.value)
                }
            }
        }

    @Test
    fun `Conway and Dijkstra strictly reject duplicate keys in all non-Plutus ledger maps across streaming KeepRaw and fromDataItem`() {
        // 1. Era configs and CardanoCbor.decodeFull remain DuplicateMapKeyPolicy.REJECT
        assertEquals(DuplicateMapKeyPolicy.REJECT, CardanoEra.CONWAY.decoderConfig.duplicateMapKeyPolicy)
        assertEquals(DuplicateMapKeyPolicy.REJECT, CardanoEra.DIJKSTRA.decoderConfig.duplicateMapKeyPolicy)

        val dupRawMapBytes = "a2010a0114".hexToByteArray()
        for (era in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            val codec = CardanoCbor(era)
            assertFailsWith<CborException> { codec.decodeFull(dupRawMapBytes) }
            assertFailsWith<CborException> { codec.decodeFirst(dupRawMapBytes) }
            // Non-Plutus KeepRaw<CborDataItem> and CborSet<CborDataItem> still reject duplicate keys!
            assertFailsWith<CborException> { codec.decodeKeepRaw(dupRawMapBytes) { it } }
            val setOfDupRawMaps = ("d9010281" + "a2010a0114").hexToByteArray()
            assertFailsWith<CborException> { codec.decodeSet(setOfDupRawMaps) { it } }
        }

        val txIn1 = CardanoTxInput(hash32(1), 0L)
        val txIn2 = CardanoTxInput(hash32(2), 1L)
        val addr = bytesOfLen(57, 3)
        val validOut =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to cborBytes(addr),
                    CborInteger(1) to CborInteger(2_000_000L),
                ),
            )

        for (era in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            val codec = CardanoCbor(era)

            fun assertTxBodyRejectedEverywhere(
                badBodyItem: CborDataItem,
                label: String,
            ) {
                val badBytes = rawDupEncoder.encodeToByteArray(badBodyItem)
                assertFailsWith<CborException>("Streaming decodeKeepRaw should reject $label in $era") {
                    CardanoTxBody.decodeKeepRaw(badBytes, era)
                }
                assertFailsWith<CborException>("CardanoCbor.decodeKeepRaw should reject $label in $era") {
                    codec.decodeKeepRaw(badBytes) { CardanoTxBody.fromDataItem(it, era) }
                }
                assertFailsWith<CborException>("Direct fromDataItem(KEEP_ALL) should reject $label in $era") {
                    CardanoTxBody.fromDataItem(badBodyItem, era)
                }
                val collapsedItem = decodeCollapsedTree(badBytes)
                assertFailsWith<CborException>("Collapsed fromDataItem(OVERWRITE_WITH_LAST) should reject $label in $era") {
                    CardanoTxBody.fromDataItem(collapsedItem, era)
                }
            }

            // (a) Duplicate top-level tx_body key 2 (fee)
            val dupTopBody =
                CborMap.fromEntries(
                    listOf(
                        CborInteger(0) to CborSet.of(listOf(txIn1)).toDataItem(era) { it.toDataItem() },
                        CborInteger(1) to CborArray(mutableListOf(validOut)),
                        CborInteger(2) to CborInteger(150_000L),
                        CborInteger(2) to CborInteger(200_000L),
                    ),
                )
            assertTxBodyRejectedEverywhere(dupTopBody, "duplicate tx_body fee key")

            // (b) Duplicate post-Alonzo tx_output map key 1 (amount)
            val dupOutField =
                CborMap.fromEntries(
                    listOf(
                        CborInteger(0) to cborBytes(addr),
                        CborInteger(1) to CborInteger(1_000_000L),
                        CborInteger(1) to CborInteger(2_000_000L),
                    ),
                )
            val bodyWithDupOut =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborSet.of(listOf(txIn1)).toDataItem(era) { it.toDataItem() },
                        CborInteger(1) to CborArray(mutableListOf(dupOutField)),
                        CborInteger(2) to CborInteger(200_000L),
                    ),
                )
            assertTxBodyRejectedEverywhere(bodyWithDupOut, "duplicate tx_output field key")

            // (c) Duplicate multiasset inner asset-name key inside tx_output!
            val policyBytes = hash28(21)
            val assetBytes = "token".encodeToByteArray()
            val dupAssetInnerMap =
                CborMap.fromEntries(
                    listOf(
                        cborBytes(assetBytes) to CborInteger(5L),
                        cborBytes(assetBytes) to CborInteger(10L),
                    ),
                )
            val multiassetValue =
                CborArray(
                    mutableListOf(
                        CborInteger(2_000_000L),
                        CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyBytes) to dupAssetInnerMap)),
                    ),
                )
            val outWithDupAsset =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to cborBytes(addr),
                        CborInteger(1) to multiassetValue,
                    ),
                )
            val bodyWithDupMultiasset =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborSet.of(listOf(txIn1)).toDataItem(era) { it.toDataItem() },
                        CborInteger(1) to CborArray(mutableListOf(outWithDupAsset)),
                        CborInteger(2) to CborInteger(200_000L),
                    ),
                )
            assertTxBodyRejectedEverywhere(bodyWithDupMultiasset, "duplicate tx_output multiasset asset-name")

            // Also test CardanoTxOutput.fromDataItem directly on collapsed OVERWRITE_WITH_LAST tree
            val outWithDupAssetBytes = rawDupEncoder.encodeToByteArray(outWithDupAsset)
            assertFailsWith<CborException> {
                CardanoTxOutput.fromDataItem(decodeCollapsedTree(outWithDupAssetBytes), era)
            }

            // (d) Duplicate withdrawals reward_account key (key 5)
            val rewardAcct = ByteArray(29) { if (it == 0) 0xe1.toByte() else it.toByte() }
            val bodyWithDupWithdrawals =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborSet.of(listOf(txIn1, txIn2)).toDataItem(era) { it.toDataItem() },
                        CborInteger(1) to CborArray(mutableListOf(validOut)),
                        CborInteger(2) to CborInteger(200_000L),
                        CborInteger(5) to
                            CborMap.fromEntries(
                                listOf(
                                    cborBytes(rewardAcct) to CborInteger(100L),
                                    cborBytes(rewardAcct) to CborInteger(200L),
                                ),
                            ),
                    ),
                )
            assertTxBodyRejectedEverywhere(bodyWithDupWithdrawals, "duplicate withdrawals key")

            // (e) Duplicate mint inner asset-name key (key 9)
            val bodyWithDupMint =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborSet.of(listOf(txIn1)).toDataItem(era) { it.toDataItem() },
                        CborInteger(1) to CborArray(mutableListOf(validOut)),
                        CborInteger(2) to CborInteger(200_000L),
                        CborInteger(9) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyBytes) to dupAssetInnerMap)),
                    ),
                )
            assertTxBodyRejectedEverywhere(bodyWithDupMint, "duplicate mint asset-name key")

            // (f) Witness set top-level duplicate key and map-redeemers duplicate [tag, index] key
            val dupWitsTop =
                CborMap.fromEntries(
                    listOf(
                        CborInteger(4) to CborArray(mutableListOf(dupPlutusMapA().toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                        CborInteger(4) to CborArray(mutableListOf(dupPlutusMapB().toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                    ),
                )
            val dupWitsTopBytes = rawDupEncoder.encodeToByteArray(dupWitsTop)
            assertFailsWith<CborException> { CardanoWitnessSet.decode(dupWitsTopBytes, era) }
            assertFailsWith<CborException> { codec.decodeKeepRaw(dupWitsTopBytes) { CardanoWitnessSet.fromDataItem(it, era) } }
            assertFailsWith<CborException> { CardanoWitnessSet.fromDataItem(decodeCollapsedTree(dupWitsTopBytes), era) }

            val rTag = if (era >= CardanoEra.DIJKSTRA) 6L else 0L
            val rKey = CborArray(mutableListOf(CborInteger(rTag), CborInteger(0)))
            val dupRedeemersMap =
                CborMap.fromEntries(
                    listOf(
                        rKey to CborArray(mutableListOf(dupPlutusMapA().toDataItem(), ExUnits(10L, 20L).toDataItem())),
                        rKey to CborArray(mutableListOf(dupPlutusMapB().toDataItem(), ExUnits(10L, 20L).toDataItem())),
                    ),
                )
            val witsWithDupRedeemer = CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(5) to dupRedeemersMap))
            val witsWithDupRedeemerBytes = rawDupEncoder.encodeToByteArray(witsWithDupRedeemer)
            assertFailsWith<CborException> { CardanoWitnessSet.decode(witsWithDupRedeemerBytes, era) }
            assertFailsWith<CborException> { CardanoRedeemer.decodeRedeemers(decodeCollapsedTree(rawDupEncoder.encodeToByteArray(dupRedeemersMap)), era) }
            assertFailsWith<CborException> { CardanoWitnessSet.fromDataItem(decodeCollapsedTree(witsWithDupRedeemerBytes), era) }

            // (g) Auxiliary data nested transaction_metadatum duplicate map keys
            val nestedMetaDup =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to
                            CborMap(
                                linkedMapOf<CborDataItem, CborDataItem>(
                                    CborInteger(674) to
                                        CborMap.fromEntries(
                                            listOf(
                                                CborInteger(1) to CborInteger(10),
                                                CborInteger(1) to CborInteger(20),
                                            ),
                                        ),
                                ),
                            ),
                    ),
                    tag = CborTag(CborTag.EXPLICIT_MAP),
                )
            val nestedMetaDupBytes = rawDupEncoder.encodeToByteArray(nestedMetaDup)
            assertFailsWith<CborException> { codec.decodeKeepRaw(nestedMetaDupBytes) { CardanoAuxiliaryData.fromDataItem(it, era) } }
            assertFailsWith<CborException> { CardanoAuxiliaryData.fromDataItem(decodeCollapsedTree(nestedMetaDupBytes), era) }
        }

        // (h) Dijkstra-specific duplicate keys in key 24 (required_top_level_guards), key 25, key 26, and DijkstraSubTxBody
        val guardCred = CardanoCredential.KeyHash(hash28(77))
        val dupGuardsBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf()),
                    CborInteger(1) to CborArray(mutableListOf(validOut)),
                    CborInteger(2) to CborInteger(200_000L),
                    CborInteger(24) to
                        CborMap.fromEntries(
                            listOf(
                                guardCred.toDataItem() to dupPlutusMapA().toDataItem(),
                                guardCred.toDataItem() to dupPlutusMapB().toDataItem(),
                            ),
                        ),
                ),
            )
        val dupGuardsBytes = rawDupEncoder.encodeToByteArray(dupGuardsBody)
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(dupGuardsBytes, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoCbor.DIJKSTRA.decodeKeepRaw(dupGuardsBytes) { CardanoTxBody.fromDataItem(it, CardanoEra.DIJKSTRA) } }
        assertFailsWith<CborException> { CardanoTxBody.fromDataItem(decodeCollapsedTree(dupGuardsBytes), CardanoEra.DIJKSTRA) }

        val rewardAcct = ByteArray(29) { if (it == 0) 0xe1.toByte() else (it + 5).toByte() }
        val dupSubBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(txIn1.toDataItem())),
                    CborInteger(1) to CborArray(mutableListOf(validOut)),
                    CborInteger(26) to
                        CborMap.fromEntries(
                            listOf(
                                cborBytes(rewardAcct) to AccountBalanceInterval.Exact(100L).toDataItem(),
                                cborBytes(rewardAcct) to AccountBalanceInterval.Exact(200L).toDataItem(),
                            ),
                        ),
                ),
            )
        val dupSubBytes = rawDupEncoder.encodeToByteArray(dupSubBody)
        assertFailsWith<CborException> { DijkstraSubTxBody.fromDataItem(dupSubBody) }
        assertFailsWith<CborException> { DijkstraSubTxBody.fromDataItem(decodeCollapsedTree(dupSubBytes)) }

        // NativeScript decoding stays unaffected and still enforces era rules
        val guardNativeScript = CardanoNativeScript.RequireGuard(guardCred)
        assertEquals(guardNativeScript, CardanoNativeScript.decode(guardNativeScript.encodeToByteArray(), CardanoEra.DIJKSTRA))
    }
}
