@file:OptIn(ExperimentalStdlibApi::class)

package technology.westberg.kotlinx.cbor.cardano

import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.ByronBlockHeader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoRedeemer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraSubTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraTransaction
import technology.westberg.kotlinx.cbor.cardano.ledger.EbReferencesAnnouncement
import technology.westberg.kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import technology.westberg.kotlinx.cbor.cardano.ledger.ShelleyFamilyBlockHeader
import technology.westberg.kotlinx.cbor.cardano.ledger.ShelleyFamilyHeaderBody
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigInteger
import java.util.zip.CRC32
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardanoBoundedTagsAndUint64CoinsTest {
    private val hash32 = ByteArray(32) { 0x11 }
    private val hash28 = ByteArray(28) { 0x22 }
    private val addr29 = ByteArray(29) { idx -> if (idx == 0) 0x61 else 0x22 }
    private val twoPow32 = 0x1_0000_0000L
    private val twoPow63 = BigInteger.ONE.shiftLeft(63)
    private val twoPow64 = BigInteger.ONE.shiftLeft(64)
    private val maxUint64 = twoPow64.subtract(BigInteger.ONE)

    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes))

    @Test
    fun `Conway transaction_body proof vector preserves full uint64 coins above 2^63 across AST and streaming decoders`() {
        val txIdHex = "11".repeat(32)
        val addrPayloadHex = "22".repeat(28)
        val conwayTxBodyHex =
            "a5" +
                "00d9010281825820${txIdHex}00" +
                "0181a200581d61${addrPayloadHex}011b8000000000000001" +
                "021b8000000000000002" +
                "151b8000000000000003" +
                "161b8000000000000004"
        val conwayTxBodyBytes = conwayTxBodyHex.hexToByteArray()

        val expectedLovelace = BigInteger("9223372036854775809") // 0x8000000000000001
        val expectedFee = BigInteger("9223372036854775810") // 0x8000000000000002
        val expectedTreasury = BigInteger("9223372036854775811") // 0x8000000000000003
        val expectedDonation = BigInteger("9223372036854775812") // 0x8000000000000004

        val decodedByteArray = CardanoTxBody.decodeKeepRaw(conwayTxBodyBytes, CardanoEra.CONWAY)
        val decodedBuffer = CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(conwayTxBodyBytes), CardanoEra.CONWAY)
        val decodedFromItem = CardanoTxBody.fromDataItem(Cbor.DEFAULT.decodeFull(conwayTxBodyBytes), CardanoEra.CONWAY)

        assertContentEquals(conwayTxBodyBytes, decodedByteArray.rawBytes())
        assertEquals(decodedByteArray, decodedBuffer)
        assertEquals(decodedByteArray.value, decodedFromItem)

        for (body in listOf(decodedByteArray.value, decodedBuffer.value, decodedFromItem)) {
            val out = body.outputs.single()
            assertTrue(out.lovelace > BigInteger.ZERO)
            assertTrue(body.fee > BigInteger.ZERO)
            assertTrue(body.currentTreasuryValue!! > BigInteger.ZERO)
            assertTrue(body.treasuryDonation!! > BigInteger.ZERO)

            assertEquals(expectedLovelace, out.lovelace)
            assertEquals(expectedFee, body.fee)
            assertEquals(expectedTreasury, body.currentTreasuryValue)
            assertEquals(expectedDonation, body.treasuryDonation)

            assertEquals(0x8000_0000_0000_0001uL, out.lovelaceU64)
            assertEquals(0x8000_0000_0000_0002uL, body.feeU64)
            assertEquals(0x8000_0000_0000_0003uL, body.currentTreasuryValueU64)
            assertEquals(0x8000_0000_0000_0004uL, body.treasuryDonationU64)

            assertFailsWith<CborException> { out.lovelaceExactLong() }
            assertFailsWith<CborException> { out.exactLong() }
            assertFailsWith<CborException> { body.feeExactLong() }
            assertFailsWith<CborException> { body.currentTreasuryValueExactLong() }
            assertFailsWith<CborException> { body.treasuryDonationExactLong() }
        }

        // Also verify full transaction streaming reader on the same body
        val txBytes =
            (
                "84" +
                    conwayTxBodyHex +
                    "a0" +
                    "f5" +
                    "f6"
            ).hexToByteArray()
        val decodedTx = CardanoTransactionReader.decode(txBytes, CardanoEra.CONWAY)
        assertContentEquals(conwayTxBodyBytes, decodedTx.value.body.rawBytes())
        assertEquals(expectedLovelace, decodedTx.value.body.value.outputs.single().lovelace)
        assertEquals(expectedFee, decodedTx.value.body.value.fee)
        assertEquals(expectedTreasury, decodedTx.value.body.value.currentTreasuryValue)
        assertEquals(expectedDonation, decodedTx.value.body.value.treasuryDonation)

        // Legacy array output and Byron output with >= 2^63 lovelace
        val shelleyOutItem = CborArray(mutableListOf(cborBytes(addr29), CborInteger(expectedLovelace)))
        val shelleyOut = CardanoTxOutput.fromDataItem(shelleyOutItem, CardanoEra.SHELLEY)
        assertEquals(expectedLovelace, shelleyOut.lovelace)
        assertFailsWith<CborException> { shelleyOut.lovelaceExactLong() }

        val byronAddrInner = Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(hash28), CborMap(), CborInteger(0))))
        val byronAddrCrc = CRC32().apply { update(byronAddrInner) }.value
        val byronAddrTuple = CborArray(mutableListOf(KeepRaw.encodeTag24(byronAddrInner), CborInteger(byronAddrCrc)))
        val byronTxItem =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(0), KeepRaw.encodeTag24(Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(hash32), CborInteger(7))))))))),
                    CborArray(mutableListOf(CborArray(mutableListOf(byronAddrTuple, CborInteger(maxUint64))))),
                    CborMap(),
                ),
            )
        val byronDecoded = CardanoTxBody.decodeKeepRaw(Cbor.encodeToByteArray(byronTxItem), CardanoEra.BYRON).value
        assertEquals(maxUint64, byronDecoded.outputs.single().lovelace)
        assertEquals(ULong.MAX_VALUE, byronDecoded.outputs.single().lovelaceU64)
        assertFailsWith<CborException> { byronDecoded.outputs.single().lovelaceExactLong() }
    }

    @Test
    fun `CardanoNativeScript InvalidBefore and InvalidHereafter encode slots at or above 2^63 as POSITIVE_INTEGER`() {
        val highSlotBits = 0x8000_0000_0000_0005uL
        val highSlotBig = BigInteger("9223372036854775813")

        val beforeFromLong = CardanoNativeScript.InvalidBefore(highSlotBits.toLong())
        val beforeFromBig = CardanoNativeScript.InvalidBefore(highSlotBig)
        val beforeFromULong = CardanoNativeScript.InvalidBefore(highSlotBits)
        assertEquals(beforeFromLong, beforeFromBig)
        assertEquals(beforeFromLong, beforeFromULong)
        assertEquals(highSlotBig, beforeFromLong.slotValue)
        assertEquals(highSlotBits, beforeFromLong.slotU64)
        assertFailsWith<CborException> { beforeFromLong.slotExactLong() }

        val beforeItem = beforeFromLong.toDataItem()
        assertEquals(CborMajorType.POSITIVE_INTEGER, beforeItem[1].majorType)
        assertEquals(highSlotBig, (beforeItem[1] as CborInteger).value)
        assertEquals(beforeFromLong, CardanoNativeScript.fromDataItem(beforeItem, CardanoEra.CONWAY))

        val hereafterFromLong = CardanoNativeScript.InvalidHereafter(highSlotBits.toLong())
        val hereafterFromBig = CardanoNativeScript.InvalidHereafter(highSlotBig)
        val hereafterFromULong = CardanoNativeScript.InvalidHereafter(highSlotBits)
        assertEquals(hereafterFromLong, hereafterFromBig)
        assertEquals(hereafterFromLong, hereafterFromULong)
        assertEquals(highSlotBig, hereafterFromLong.slotValue)
        assertEquals(highSlotBits, hereafterFromLong.slotU64)
        assertFailsWith<CborException> { hereafterFromLong.slotExactLong() }

        val hereafterItem = hereafterFromLong.toDataItem()
        assertEquals(CborMajorType.POSITIVE_INTEGER, hereafterItem[1].majorType)
        assertEquals(highSlotBig, (hereafterItem[1] as CborInteger).value)
        assertEquals(hereafterFromLong, CardanoNativeScript.fromDataItem(hereafterItem, CardanoEra.CONWAY))

        val normalBefore = CardanoNativeScript.InvalidBefore(123_456L)
        assertEquals(123_456L, normalBefore.slotExactLong())
        val normalHereafter = CardanoNativeScript.InvalidHereafter(654_321L)
        assertEquals(654_321L, normalHereafter.slotExactLong())

        assertFailsWith<CborException> { CardanoNativeScript.InvalidBefore(BigInteger.valueOf(-1L)) }
        assertFailsWith<CborException> { CardanoNativeScript.InvalidBefore(twoPow64) }
        assertFailsWith<CborException> { CardanoNativeScript.InvalidHereafter(BigInteger.valueOf(-1L)) }
        assertFailsWith<CborException> { CardanoNativeScript.InvalidHereafter(twoPow64) }
    }

    @Test
    fun `32-bit truncated tags and out-of-range discriminators fail with CborException across AST and streaming codecs`() {
        // 1. CardanoCredential (0..1)
        for (badTag in listOf(twoPow32 + 0L, twoPow32 + 1L, 2L, Long.MAX_VALUE)) {
            val badCred = CborArray(mutableListOf(CborInteger(badTag), cborBytes(hash28)))
            assertFailsWith<CborException> { CardanoCredential.fromDataItem(badCred) }

            // Streaming Dijkstra txBody with guards (key 14) containing truncated credential tag
            val dijkstraBodyMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(CardanoTxInput(hash32, 0L).toDataItem()), tag = CborTag(258L)),
                        CborInteger(1) to CborArray(),
                        CborInteger(2) to CborInteger(100_000L),
                        CborInteger(14) to CborArray(mutableListOf(badCred), tag = CborTag(258L)),
                    ),
                )
            val bodyBytes = Cbor.encodeToByteArray(dijkstraBodyMap, CardanoEra.DIJKSTRA.encoderConfig)
            assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(bodyBytes, CardanoEra.DIJKSTRA) }
            assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(bodyBytes), CardanoEra.DIJKSTRA) }
        }

        // 2. CardanoNativeScript (0..6)
        for (badTag in listOf(twoPow32 + 0L, twoPow32 + 4L, twoPow32 + 6L, 7L)) {
            val badNative = CborArray(mutableListOf(CborInteger(badTag), cborBytes(hash28)))
            assertFailsWith<CborException> { CardanoNativeScript.fromDataItem(badNative, CardanoEra.DIJKSTRA) }
        }

        // 3. CardanoScript & Tag 24 script_ref (0..4)
        for (badTag in listOf(twoPow32 + 0L, twoPow32 + 1L, twoPow32 + 4L, 5L)) {
            val badScript = CborArray(mutableListOf(CborInteger(badTag), cborBytes(byteArrayOf(0x01, 0x02))))
            val badScriptTag24 = KeepRaw.encodeTag24(Cbor.encodeToByteArray(badScript))
            assertFailsWith<CborException> { CardanoScript.fromDataItem(badScript, CardanoEra.DIJKSTRA) }
            assertFailsWith<CborException> { CardanoScript.decodeScriptRefTag24(badScriptTag24, CardanoEra.DIJKSTRA) }
        }

        // 4. DatumOption (0..1)
        for (badTag in listOf(twoPow32 + 0L, twoPow32 + 1L, 2L)) {
            val badDatumOpt = CborArray(mutableListOf(CborInteger(badTag), cborBytes(hash32)))
            assertFailsWith<CborException> { DatumOption.fromDataItem(badDatumOpt, CardanoEra.CONWAY) }

            val outWithBadDatum =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to cborBytes(addr29),
                        CborInteger(1) to CborInteger(2_000_000L),
                        CborInteger(2) to badDatumOpt,
                    ),
                )
            val bodyWithBadDatum =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(CardanoTxInput(hash32, 0L).toDataItem()), tag = CborTag(258L)),
                        CborInteger(1) to CborArray(mutableListOf(outWithBadDatum)),
                        CborInteger(2) to CborInteger(100_000L),
                    ),
                )
            val wire = Cbor.encodeToByteArray(bodyWithBadDatum, CardanoEra.CONWAY.encoderConfig)
            assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(wire, CardanoEra.CONWAY) }
        }

        // 5. CardanoRedeemer map & array (0..6, with 6 forbidden before DIJKSTRA)
        val exUnitsItem = CborArray(mutableListOf(CborInteger(100L), CborInteger(200L)))
        val datumItem = CborInteger(0L)
        for (badTag in listOf(twoPow32 + 0L, twoPow32 + 6L, 7L)) {
            val badRedeemerMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborArray(mutableListOf(CborInteger(badTag), CborInteger(0L))) to
                            CborArray(mutableListOf(datumItem, exUnitsItem)),
                    ),
                )
            val badRedeemerArr =
                CborArray(
                    mutableListOf(
                        CborArray(mutableListOf(CborInteger(badTag), CborInteger(0L), datumItem, exUnitsItem)),
                    ),
                )
            assertFailsWith<CborException> { CardanoRedeemer.decodeRedeemers(badRedeemerMap, CardanoEra.DIJKSTRA) }
            assertFailsWith<CborException> { CardanoRedeemer.decodeRedeemers(badRedeemerArr, CardanoEra.DIJKSTRA) }

            val witMapWire = Cbor.encodeToByteArray(CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(5) to badRedeemerMap)))
            assertFailsWith<CborException> { CardanoWitnessSet.decode(witMapWire, CardanoEra.DIJKSTRA) }
        }
        // Tag 6 (GUARDING) must fail in Conway
        val guardingInConway =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborArray(mutableListOf(CborInteger(6L), CborInteger(0L))) to
                        CborArray(mutableListOf(datumItem, exUnitsItem)),
                ),
            )
        assertFailsWith<CborException> { CardanoRedeemer.decodeRedeemers(guardingInConway, CardanoEra.CONWAY) }

        // 6. DijkstraSubTxBody.networkId (0..1)
        for (badNetId in listOf(twoPow32 + 0L, twoPow32 + 1L, 2L)) {
            val subBodyMap =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(CardanoTxInput(hash32, 0L).toDataItem()), tag = CborTag(258L)),
                        CborInteger(1) to CborArray(),
                        CborInteger(15) to CborInteger(badNetId),
                    ),
                )
            assertFailsWith<CborException> { DijkstraSubTxBody.fromDataItem(subBodyMap) }

            val subTxTuple = CborArray(mutableListOf(subBodyMap, CborMap(), CborSimpleValue(CborSimpleValueType.NULL)))
            val dijkstraBodyWithSubTx =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(tag = CborTag(258L)),
                        CborInteger(1) to CborArray(),
                        CborInteger(2) to CborInteger(100_000L),
                        CborInteger(27) to CborArray(mutableListOf(subTxTuple)),
                    ),
                )
            val txTuple =
                CborArray(
                    mutableListOf(
                        dijkstraBodyWithSubTx,
                        CborMap(),
                        CborSimpleValue(CborSimpleValueType.NULL),
                        CborSimpleValue(true),
                    ),
                )
            val txBytes = Cbor.encodeToByteArray(txTuple, CardanoEra.DIJKSTRA.encoderConfig)
            assertFailsWith<CborException> { DijkstraTransaction.decodeBlockTransaction(txBytes) }
        }
        assertFailsWith<CborException> {
            DijkstraSubTxBody(
                inputs = CborSet.of(listOf(CardanoTxInput(hash32, 0L)), hasTag258 = true),
                outputs = emptyList(),
                networkId = 2,
            )
        }
        assertFailsWith<CborException> {
            DijkstraSubTxBody(
                inputs = CborSet.of(listOf(CardanoTxInput(hash32, 0L)), hasTag258 = true),
                outputs = emptyList(),
                networkId = -1,
            )
        }
    }

    @Test
    fun `CardanoTxInput bounds index to uint32 and MultiEraHeaderEnvelope plus header versions reject invalid values with CborException`() {
        // CardanoTxInput bounds: 0..4294967295
        val maxUint32Input = CardanoTxInput(hash32, 0xffff_ffffL)
        assertEquals(0xffff_ffffL, maxUint32Input.index)
        assertEquals(0xffff_ffffuL, maxUint32Input.indexU64)
        assertEquals(maxUint32Input, CardanoTxInput.fromDataItem(maxUint32Input.toDataItem()))

        for (badIdxBig in listOf(twoPow63, BigInteger.valueOf(twoPow32), maxUint64)) {
            val badInputItem = CborArray(mutableListOf(cborBytes(hash32), CborInteger(badIdxBig)))
            assertFailsWith<CborException> { CardanoTxInput.fromDataItem(badInputItem) }

            val bodyWithBadInput =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to CborArray(mutableListOf(badInputItem), tag = CborTag(258L)),
                        CborInteger(1) to CborArray(),
                        CborInteger(2) to CborInteger(100_000L),
                    ),
                )
            val wire = Cbor.encodeToByteArray(bodyWithBadInput, CardanoEra.CONWAY.encoderConfig)
            assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(wire, CardanoEra.CONWAY) }
            assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(wire), CardanoEra.CONWAY) }
        }
        assertFailsWith<CborException> { CardanoTxInput(hash32, -1L) }
        assertFailsWith<CborException> { CardanoTxInput(hash32, Long.MIN_VALUE) }
        assertFailsWith<CborException> { CardanoTxInput(hash32, twoPow32) }
        assertFailsWith<CborException> { CardanoTxInput(hash32, 0x1_0000_0000uL) }

        // MultiEraHeaderEnvelope unknown eraTag 99 (82186380 and 82186340) & 2^32 + 6 must throw CborException, never IllegalArgumentException
        for (badEnvHex in listOf("82186380", "82186340", "820880")) {
            val badBytes = badEnvHex.hexToByteArray()
            val badItem = Cbor.DEFAULT.decodeFull(badBytes)
            assertFailsWith<CborException> { MultiEraHeaderEnvelope.fromDataItem(badItem) }
            assertFailsWith<CborException> { MultiEraHeaderEnvelope.decode(badBytes) }
            assertFailsWith<CborException> { MultiEraHeaderEnvelope.decode(LongByteBuffer.wrap(badBytes)) }
        }
        val wrappedEraEnv =
            CborArray(
                mutableListOf(
                    CborInteger(twoPow32 + 6L),
                    KeepRaw.encodeTag24(byteArrayOf(0x80.toByte())),
                ),
            )
        val wrappedEraBytes = Cbor.encodeToByteArray(wrappedEraEnv)
        assertFailsWith<CborException> { MultiEraHeaderEnvelope.fromDataItem(wrappedEraEnv) }
        assertFailsWith<CborException> { MultiEraHeaderEnvelope.decode(wrappedEraBytes) }

        // ByronHeaderPrefix variant (0..1) must reject 2^32 + 0, 2^32 + 1, and 2
        val dummyByronTag24 = KeepRaw.encodeTag24(byteArrayOf(0x80.toByte()))
        for (badVariant in listOf(twoPow32 + 0L, twoPow32 + 1L, 2L)) {
            val badByronEnv =
                CborArray(
                    mutableListOf(
                        CborInteger(0L),
                        CborArray(
                            mutableListOf(
                                CborArray(mutableListOf(CborInteger(badVariant), CborInteger(16L))),
                                dummyByronTag24,
                            ),
                        ),
                    ),
                )
            val badByronBytes = Cbor.encodeToByteArray(badByronEnv)
            assertFailsWith<CborException> { MultiEraHeaderEnvelope.fromDataItem(badByronEnv) }
            assertFailsWith<CborException> { MultiEraHeaderEnvelope.decode(badByronBytes) }
        }

        // ShelleyFamilyHeaderBody protocol version bounds (Praos, TPraos, and Dijkstra)
        for (badVer in listOf(0x8000_0000L, twoPow32 + 1L)) {
            val badPraosBody =
                CborArray(
                    mutableListOf(
                        CborInteger(1L),
                        CborInteger(2L),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        CborArray(mutableListOf(cborBytes(ByteArray(64)), cborBytes(ByteArray(80)))),
                        CborInteger(128L),
                        cborBytes(hash32),
                        CborArray(mutableListOf(cborBytes(hash32), CborInteger(1L), CborInteger(1L), cborBytes(ByteArray(64)))),
                        CborArray(mutableListOf(CborInteger(badVer), CborInteger(0L))),
                    ),
                )
            assertFailsWith<CborException> { ShelleyFamilyHeaderBody.fromDataItem(badPraosBody, CardanoEra.CONWAY) }
            val badPraosEnvBytes =
                Cbor.encodeToByteArray(
                    CborArray(
                        mutableListOf(
                            CborInteger(6L),
                            KeepRaw.encodeTag24(
                                Cbor.encodeToByteArray(CborArray(mutableListOf(badPraosBody, cborBytes(ByteArray(448))))),
                            ),
                        ),
                    ),
                )
            assertFailsWith<CborException> { MultiEraHeaderEnvelope.decode(badPraosEnvBytes) }

            val badTpraosBody =
                CborArray(
                    mutableListOf(
                        CborInteger(1L),
                        CborInteger(2L),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        CborArray(mutableListOf(cborBytes(ByteArray(64)), cborBytes(ByteArray(80)))),
                        CborArray(mutableListOf(cborBytes(ByteArray(64)), cborBytes(ByteArray(80)))),
                        CborInteger(128L),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        CborInteger(1L),
                        CborInteger(1L),
                        cborBytes(ByteArray(64)),
                        CborInteger(badVer),
                        CborInteger(0L),
                    ),
                )
            assertFailsWith<CborException> { ShelleyFamilyHeaderBody.fromDataItem(badTpraosBody, CardanoEra.SHELLEY) }

            val badDijkstraBody =
                CborArray(
                    mutableListOf(
                        CborInteger(1L),
                        CborInteger(2L),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        cborBytes(hash32),
                        CborArray(mutableListOf(cborBytes(ByteArray(64)), cborBytes(ByteArray(80)))),
                        CborInteger(128L),
                        cborBytes(hash32),
                        CborArray(mutableListOf(cborBytes(hash32), CborInteger(1L), CborInteger(1L), cborBytes(ByteArray(64)))),
                        CborArray(mutableListOf(CborInteger(badVer), CborInteger(0L))),
                        CborSimpleValue(false),
                        EbReferencesAnnouncement(hash32, 256L).toDataItem(),
                    ),
                )
            assertFailsWith<CborException> { ShelleyFamilyHeaderBody.fromDataItem(badDijkstraBody, CardanoEra.DIJKSTRA) }
        }

        // Block auxiliaryDataSet & invalidTransactions txIndex 2^32 + 0 must not alias index 0
        val minimalBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(CardanoTxInput(hash32, 0L).toDataItem()), tag = CborTag(258L)),
                    CborInteger(1) to CborArray(mutableListOf(CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(0) to cborBytes(addr29), CborInteger(1) to CborInteger(1_000_000L))))),
                    CborInteger(2) to CborInteger(100_000L),
                ),
            )
        val validPraosHeaderBody =
            CborArray(
                mutableListOf(
                    CborInteger(1L),
                    CborInteger(2L),
                    cborBytes(hash32),
                    cborBytes(hash32),
                    cborBytes(hash32),
                    CborArray(mutableListOf(cborBytes(ByteArray(64)), cborBytes(ByteArray(80)))),
                    CborInteger(128L),
                    cborBytes(hash32),
                    CborArray(mutableListOf(cborBytes(hash32), CborInteger(1L), CborInteger(1L), cborBytes(ByteArray(64)))),
                    CborArray(mutableListOf(CborInteger(9L), CborInteger(0L))),
                ),
            )
        val conwayBlockWithWrappedIndices =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(validPraosHeaderBody, cborBytes(ByteArray(448)))),
                    CborArray(mutableListOf(minimalBody)),
                    CborArray(mutableListOf(CborMap())),
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(twoPow32 + 0L) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(0) to CborInteger(1L))),
                        ),
                    ),
                    CborArray(mutableListOf(CborInteger(twoPow32 + 0L))),
                ),
            )
        val blockBytes = Cbor.encodeToByteArray(conwayBlockWithWrappedIndices, CardanoEra.CONWAY.encoderConfig)
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromBlockDataItem(Cbor.DEFAULT.decodeFull(blockBytes), CardanoEra.CONWAY)
        }
        assertFailsWith<CborException> {
            CardanoTransactionReader.decodeBlockTransactions(blockBytes, CardanoEra.CONWAY)
        }
    }

    @Test
    fun `ByronBlockHeader ShelleyFamilyHeaderBody constructors and rawFields preserve unsigned uint64 invariants`() {
        val highEpoch = BigInteger("9223372036854775815") // 2^63 + 7
        val highSlot = BigInteger("9223372036854775816") // 2^63 + 8
        val highDiff = maxUint64

        val byronHeader =
            ByronBlockHeader(
                protocolMagic = highEpoch,
                prevBlockHash = hash32,
                epoch = highEpoch,
                relativeSlot = highSlot,
                chainDifficulty = highDiff,
                isEpochBoundary = false,
            )
        assertEquals(highEpoch, byronHeader.protocolMagicValue)
        assertEquals(highEpoch, byronHeader.epochValue)
        assertEquals(highSlot, byronHeader.relativeSlotValue)
        assertEquals(highDiff, byronHeader.chainDifficultyValue)
        assertEquals(highEpoch.multiply(BigInteger.valueOf(21_600L)).add(highSlot), byronHeader.slotOrBoundaryIndexValue)
        assertFailsWith<CborException> { byronHeader.epochExactLong() }
        assertFailsWith<CborException> { byronHeader.relativeSlotExactLong() }
        assertFailsWith<CborException> { byronHeader.chainDifficultyExactLong() }
        assertFailsWith<CborException> { ByronBlockHeader(BigInteger.valueOf(-1L), hash32, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO) }
        assertFailsWith<CborException> { ByronBlockHeader(twoPow64, hash32, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO) }

        val shelleyHeaderBody =
            ShelleyFamilyHeaderBody(
                era = CardanoEra.CONWAY,
                blockNumber = highEpoch,
                slot = highSlot,
                prevHash = hash32,
                issuerVkey = hash32,
                vrfVkey = hash32,
                blockBodySize = highDiff,
                blockBodyHash = hash32,
                protocolMajor = 9,
                protocolMinor = 0,
            )
        val shelleyHeader =
            ShelleyFamilyBlockHeader(
                CardanoEra.CONWAY,
                KeepRaw.of(shelleyHeaderBody) { CborArray() },
                ByteArray(448),
            )
        assertEquals(highEpoch, shelleyHeaderBody.blockNumberValue)
        assertEquals(highSlot, shelleyHeaderBody.slotValue)
        assertEquals(highDiff, shelleyHeaderBody.blockBodySizeValue)
        assertEquals(highSlot, shelleyHeader.slotOrBoundaryIndexValue)
        assertFailsWith<CborException> { shelleyHeaderBody.blockNumberExactLong() }
        assertFailsWith<CborException> { shelleyHeaderBody.slotExactLong() }
        assertFailsWith<CborException> { shelleyHeaderBody.blockBodySizeExactLong() }
        assertFailsWith<CborException> {
            ShelleyFamilyHeaderBody(CardanoEra.CONWAY, twoPow64, BigInteger.ONE, hash32, hash32, hash32, BigInteger.ONE, hash32, 9, 0)
        }

        // Constructor validation on CardanoTxOutput, CardanoTxBody, and DijkstraSubTxBody
        assertFailsWith<CborException> { CardanoTxOutput(addr29, -1L) }
        assertFailsWith<CborException> { CardanoTxOutput(addr29, BigInteger.valueOf(-1L)) }
        assertFailsWith<CborException> { CardanoTxOutput(addr29, twoPow64) }

        val validInputSet = CborSet.of(listOf(CardanoTxInput(hash32, 0L)), hasTag258 = true)
        assertFailsWith<CborException> { CardanoTxBody(CardanoEra.CONWAY, validInputSet, emptyList(), -1L) }
        assertFailsWith<CborException> { CardanoTxBody(CardanoEra.CONWAY, validInputSet, emptyList(), twoPow64) }
        assertFailsWith<CborException> {
            CardanoTxBody(CardanoEra.CONWAY, validInputSet, emptyList(), BigInteger.ONE, treasuryDonation = BigInteger.ZERO)
        }
        assertFailsWith<CborException> {
            CardanoTxBody(
                era = CardanoEra.DIJKSTRA,
                inputs = validInputSet,
                outputs = emptyList(),
                fee = BigInteger.ONE,
                directDeposits = mapOf("e0" + "11".repeat(28) to BigInteger.valueOf(-1L)),
            )
        }
        assertFailsWith<CborException> {
            CardanoTxBody(
                era = CardanoEra.DIJKSTRA,
                inputs = validInputSet,
                outputs = emptyList(),
                fee = BigInteger.ONE,
                directDeposits = mapOf("e0" + "11".repeat(28) to twoPow64),
            )
        }
        assertFailsWith<CborException> {
            DijkstraSubTxBody(
                inputs = validInputSet,
                outputs = emptyList(),
                treasuryDonation = BigInteger.ZERO,
            )
        }

        // Unmodeled rawFields keys > Long.MAX_VALUE (e.g. 0xffffffffffffffff) must not wrap to -1L or overwrite negative keys
        val bodyWithMaxUintKey =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to validInputSet.toDataItem { it.toDataItem() },
                    CborInteger(1) to CborArray(),
                    CborInteger(2) to CborInteger(100_000L),
                    CborInteger(-1L) to CborInteger(42L),
                    CborInteger(maxUint64) to CborInteger(99L),
                ),
            )
        val rawKeyWire = Cbor.encodeToByteArray(bodyWithMaxUintKey)
        val fromItem = CardanoTxBody.fromDataItem(Cbor.DEFAULT.decodeFull(rawKeyWire), CardanoEra.CONWAY)
        val fromStream = CardanoTxBody.decodeKeepRaw(rawKeyWire, CardanoEra.CONWAY).value
        assertEquals(CborInteger(42L), fromItem.rawFields[-1L])
        assertEquals(CborInteger(42L), fromStream.rawFields[-1L])
        assertFalse(fromItem.rawFields.values.contains(CborInteger(99L)))
        assertFalse(fromStream.rawFields.values.contains(CborInteger(99L)))
    }
}
