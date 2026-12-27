package technology.westberg.kotlinx.cbor.cardano

import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoAuxiliaryData
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoMint
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoMultiAsset
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoProposalProcedure
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoRedeemer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraSubTransaction
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraSubTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraTransaction
import technology.westberg.kotlinx.cbor.cardano.ledger.ExUnits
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
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.zip.CRC32
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StreamPlutusAndTypedModelsConformanceTest {
    private val txHashA = ByteArray(32) { (0x10 + it).toByte() }
    private val policyA = ByteArray(28) { (0x20 + it).toByte() }
    private val policyB = ByteArray(28) { (0x40 + it).toByte() }
    private val enterpriseAddr = ByteArray(29) { if (it == 0) 0x61.toByte() else (it + 1).toByte() }
    private val baseAddr = ByteArray(57) { if (it == 0) 0x01.toByte() else (it + 2).toByte() }
    private val rewardAcct = ByteArray(29) { if (it == 0) 0xe1.toByte() else (it + 3).toByte() }

    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes.copyOf()))

    @Test
    fun `duplicate PlutusData Map a200010002 preserves both entries across Tag 24 and ledger decoders in ALONZO through DIJKSTRA`() {
        val dupPlutusWire = "a200010002".hexToByteArray()
        val expectedEntries =
            listOf(
                PlutusData.Int(0L) to PlutusData.Int(1L),
                PlutusData.Int(0L) to PlutusData.Int(2L),
            )
        val expectedPlutus = PlutusData.Map(expectedEntries)
        val tag24Wire = Cbor.encodeToByteArray(KeepRaw.encodeTag24(dupPlutusWire))

        // 1. Tag 24 helpers on PlutusData, KeepRaw, and CardanoCbor across ALONZO..DIJKSTRA
        for (era in listOf(CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            val cbor = CardanoCbor(era)

            assertEquals(expectedPlutus, PlutusData.decodeTag24(tag24Wire, era = era).value)
            val buf1 = LongByteBuffer.wrap(tag24Wire + byteArrayOf(0x01))
            assertEquals(expectedPlutus, PlutusData.decodeFirstTag24(buf1, era = era).value)
            assertEquals(tag24Wire.size.toLong(), buf1.position())

            val buf2 = LongByteBuffer.wrap(tag24Wire)
            assertEquals(expectedPlutus, PlutusData.decodeTag24(buf2, era = era).value)
            assertEquals(tag24Wire.size.toLong(), buf2.position())

            val krPlutus = KeepRaw.decodeTag24PlutusData(tag24Wire, era)
            assertEquals(expectedPlutus, krPlutus.value)
            assertContentEquals(dupPlutusWire, krPlutus.rawBytes())

            val bufKr = LongByteBuffer.wrap(tag24Wire + byteArrayOf(0x02))
            val krFirst = KeepRaw.decodeFirstTag24PlutusData(bufKr, era)
            assertEquals(expectedPlutus, krFirst.value)
            assertContentEquals(dupPlutusWire, krFirst.rawBytes())
            assertEquals(tag24Wire.size.toLong(), bufKr.position())

            val krCbor = cbor.decodeTag24PlutusData(tag24Wire)
            assertEquals(expectedPlutus, krCbor.value)
            assertContentEquals(dupPlutusWire, krCbor.rawBytes())

            val bufCbor = LongByteBuffer.wrap(tag24Wire + byteArrayOf(0x03))
            assertEquals(expectedPlutus, cbor.decodeFirstTag24PlutusData(bufCbor).value)
            assertEquals(tag24Wire.size.toLong(), bufCbor.position())

            // Default era KeepRaw.decodeTag24 / decodeEmbeddedTag24 / CardanoCbor.decodeTag24 preserve KEEP_ALL entryPairs
            val krAst = KeepRaw.decodeTag24(tag24Wire, era) { PlutusData.fromDataItem(it, era) }
            assertEquals(expectedPlutus, krAst.value)
            val rawAst = cbor.decodeTag24<Int>(tag24Wire) { item: CborDataItem -> (item as CborMap).entryPairs.size }
            assertEquals(2, rawAst.value)

            // DatumOption.fromDataItem (even if outer AST was decoded under era.decoderConfig)
            val inlineTupleBytes =
                ByteArrayOutputStream().apply {
                    write(0x82)
                    write(0x01)
                    write(tag24Wire)
                }.toByteArray()
            val parsedInlineAst = Cbor.decodeFull(inlineTupleBytes, era.decoderConfig)
            val datumOpt = assertIs<DatumOption.Inline>(DatumOption.fromDataItem(parsedInlineAst, era))
            assertEquals(expectedPlutus, datumOpt.data.value)
            assertContentEquals(dupPlutusWire, datumOpt.data.rawBytes())

            // CardanoWitnessSet key 4 (plutus_data) and key 5 (redeemers)
            val redeemerWire =
                if (era >= CardanoEra.CONWAY) {
                    // Map redeemer: { [0, 0] : [<dupPlutusWire>, [100, 200]] }
                    "a182000082a20001000282186418c8".hexToByteArray()
                } else {
                    // Legacy array redeemer: [[0, 0, <dupPlutusWire>, [100, 200]]]
                    "81840000a20001000282186418c8".hexToByteArray()
                }
            val witnessSetBytes =
                ByteArrayOutputStream().apply {
                    write(0xa2)
                    write(0x04) // plutus_data
                    write(0x81)
                    write(dupPlutusWire)
                    write(0x05) // redeemers
                    write(redeemerWire)
                }.toByteArray()

            val wsStream = CardanoWitnessSet.decode(witnessSetBytes, era)
            val wsBuffer = CardanoWitnessSet.decode(LongByteBuffer.wrap(witnessSetBytes), era)
            assertEquals(expectedPlutus, wsStream.plutusData!!.toList().single())
            assertEquals(expectedPlutus, wsStream.rawPlutusData.single().value)
            assertContentEquals(dupPlutusWire, wsStream.rawPlutusData.single().rawBytes())
            assertEquals(expectedPlutus, wsStream.redeemers.single().data)
            assertEquals(expectedPlutus, wsBuffer.redeemers.single().data)

            // Full transaction via CardanoTransactionReader across ALONZO..DIJKSTRA
            val txInBytes = Cbor.encodeToByteArray(CardanoTxInput(txHashA, 0L).toDataItem())
            val outBytes =
                if (era >= CardanoEra.BABBAGE) {
                    ByteArrayOutputStream().apply {
                        write(0xa3)
                        write(0x00)
                        write(Cbor.encodeToByteArray(cborBytes(enterpriseAddr)))
                        write(0x01)
                        write(Cbor.encodeToByteArray(CborInteger(2_000_000L)))
                        write(0x02)
                        write(0x82)
                        write(0x01)
                        write(tag24Wire)
                    }.toByteArray()
                } else {
                    Cbor.encodeToByteArray(
                        CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(2_000_000L), cborBytes(txHashA))),
                    )
                }
            val bodyBytes =
                ByteArrayOutputStream().apply {
                    write(if (era == CardanoEra.DIJKSTRA) 0xa4 else 0xa3)
                    write(0x00)
                    write(0x81)
                    write(txInBytes)
                    write(0x01)
                    write(0x81)
                    write(outBytes)
                    write(0x02)
                    write(Cbor.encodeToByteArray(CborInteger(200_000L)))
                    if (era == CardanoEra.DIJKSTRA) {
                        // key 24: required_top_level_guards { [0, policyA] : a200010002 }
                        write(0x18)
                        write(0x18)
                        write(0xa1)
                        write(Cbor.encodeToByteArray(CardanoCredential.KeyHash(policyA).toDataItem()))
                        write(dupPlutusWire)
                    }
                }.toByteArray()

            val txBytes =
                ByteArrayOutputStream().apply {
                    write(0x84)
                    write(bodyBytes)
                    write(witnessSetBytes)
                    if (era == CardanoEra.DIJKSTRA) {
                        write(0xf6) // aux = null
                        write(0xf5) // is_valid = true
                    } else {
                        write(0xf5) // is_valid = true
                        write(0xf6) // aux = null
                    }
                }.toByteArray()

            val decodedTx = CardanoTransactionReader.decode(txBytes, era).value
            assertEquals(expectedPlutus, decodedTx.witnessSet.plutusData!!.toList().single())
            assertEquals(expectedPlutus, decodedTx.witnessSet.redeemers.single().data)
            if (era >= CardanoEra.BABBAGE) {
                val inlineOut = assertIs<DatumOption.Inline>(decodedTx.body.value.outputs.single().datumOption)
                assertEquals(expectedPlutus, inlineOut.data.value)
            }
            if (era == CardanoEra.DIJKSTRA) {
                val guardData = decodedTx.body.value.requiredTopLevelGuards!!.values.single()
                assertEquals(expectedPlutus, guardData)

                val dTx = DijkstraTransaction.decodeBlockTransaction(txBytes).value
                assertEquals(expectedPlutus, dTx.body.value.requiredTopLevelGuards!!.values.single())
                assertEquals(expectedPlutus, dTx.witnessSet.plutusData!!.toList().single())
                assertEquals(expectedPlutus, dTx.witnessSet.redeemers.single().data)
            }
        }

        // Verify outer ledger maps STILL enforce REJECT in CONWAY/DIJKSTRA and OVERWRITE_WITH_LAST in BABBAGE
        val dupLedgerBodyHex =
            "a4" +
                "0081" + Cbor.encodeToByteArray(CardanoTxInput(txHashA, 0L).toDataItem()).toHexString() +
                "0181" + Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L)))).toHexString() +
                "021864" + // fee: 100
                "0218c8" // duplicate fee: 200
        val dupLedgerBytes = dupLedgerBodyHex.hexToByteArray()
        assertEquals(200L, CardanoTxBody.decodeKeepRaw(dupLedgerBytes, CardanoEra.BABBAGE).value.feeExactLong())
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(dupLedgerBytes, CardanoEra.CONWAY)
        }

        // Verify LongByteBuffer cursor rollback on malformed Tag 24 PlutusData
        val badTag24 = Cbor.encodeToByteArray(KeepRaw.encodeTag24(byteArrayOf(0xf6.toByte()))) // null is invalid in PlutusData
        val rollbackBuf = LongByteBuffer.wrap(byteArrayOf(0xaa.toByte()) + badTag24)
        rollbackBuf.position(1L)
        assertFailsWith<CborException> {
            PlutusData.decodeTag24(rollbackBuf)
        }
        assertEquals(1L, rollbackBuf.position())
    }

    @Test
    fun `PlutusData Constr supports full unsigned 64-bit alternatives up to 2 pow 64 minus 1 and withFields copying`() {
        val maxU64Hex = "d866821bffffffffffffffff80"
        val maxU64Big = BigInteger("18446744073709551615")

        val decoded = assertIs<PlutusData.Constr>(PlutusData.decode(maxU64Hex.hexToByteArray()))
        assertEquals(maxU64Big, decoded.bigIntegerAlternative)
        assertEquals(ULong.MAX_VALUE, decoded.ulongAlternative)
        assertEquals(-1L, decoded.alternative)
        assertEquals("18446744073709551615", decoded.alternativeDecimal())
        assertTrue(decoded.fields.isEmpty())

        // Copy via withFields (List and vararg)
        val copiedVararg = decoded.withFields(PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01)))
        assertEquals(maxU64Big, copiedVararg.bigIntegerAlternative)
        assertEquals(ULong.MAX_VALUE, copiedVararg.ulongAlternative)
        assertEquals(listOf(PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01))), copiedVararg.fields)

        val copiedEmpty = copiedVararg.withFields(emptyList())
        assertEquals(decoded, copiedEmpty)
        assertContentEquals(maxU64Hex.hexToByteArray(), copiedEmpty.encodeToByteArray())

        // Construct via BigInteger constructor, PlutusData.constr(BigInteger), PlutusData.constrOf(BigInteger), and ULong factories
        val viaBigCtor = PlutusData.Constr(maxU64Big, listOf(PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01))))
        val viaBigFactory = PlutusData.constr(maxU64Big, listOf(PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01))))
        val viaBigVararg = PlutusData.constrOf(maxU64Big, PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01)))
        val viaULongCtor = PlutusData.Constr(ULong.MAX_VALUE, listOf(PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01))))
        val viaULongFactory = PlutusData.constr(ULong.MAX_VALUE, listOf(PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01))))
        val viaULongVararg = PlutusData.constrOf(ULong.MAX_VALUE, PlutusData.Int(42L), PlutusData.Bytes(byteArrayOf(0x01)))

        assertEquals(copiedVararg, viaBigCtor)
        assertEquals(copiedVararg, viaBigFactory)
        assertEquals(copiedVararg, viaBigVararg)
        assertEquals(copiedVararg, viaULongCtor)
        assertEquals(copiedVararg, viaULongFactory)
        assertEquals(copiedVararg, viaULongVararg)

        // Reject negative or >= 2^64 BigInteger alternatives
        assertFailsWith<IllegalArgumentException> {
            PlutusData.Constr(BigInteger.valueOf(-1L))
        }
        assertFailsWith<IllegalArgumentException> {
            PlutusData.constr(BigInteger.ONE.shiftLeft(64))
        }
    }

    @Test
    fun `witness KeepRaw slices preserve wire-distinct datums and 25-signer indefinite CardanoNativeScript re-encodes with 0x9f`() {
        // 3 wire-distinct encodings of PlutusData.Int(1): canonical 01, non-preferred 1801, and positive bignum c24101
        val d1 = "01".hexToByteArray()
        val d2 = "1801".hexToByteArray()
        val d3 = "c24101".hexToByteArray()

        // 25-signer indefinite native script: [_ 1, [_ [0, kh0], ..., [0, kh24]]]
        val indefinite25ScriptBytes =
            ByteArrayOutputStream().apply {
                write(0x9f) // outer indefinite array
                write(0x01) // ScriptAll (tag 1)
                write(0x9f) // inner indefinite scripts array (> 23 items!)
                for (i in 0 until 25) {
                    write(0x82)
                    write(0x00)
                    write(0x58)
                    write(0x1c)
                    write(ByteArray(28) { (i + 1).toByte() })
                }
                write(0xff)
                write(0xff)
            }.toByteArray()

        // Decode 25-signer indefinite script and re-encode under LENGTH_FIRST_CANONICAL -> must retain 0x9f..0xff!
        val parsedScriptItem = Cbor.decodeFull(indefinite25ScriptBytes, CardanoEra.CONWAY.decoderConfig)
        val decodedScript = CardanoNativeScript.fromDataItem(parsedScriptItem, CardanoEra.CONWAY)
        val reencodedCanonical = Cbor.encodeToByteArray(decodedScript.toDataItem(), CborEncoderConfig.LENGTH_FIRST_CANONICAL)
        assertContentEquals(indefinite25ScriptBytes, reencodedCanonical)

        val redeemerEntryBytes = "840000180182186418c8".hexToByteArray() // [0, 0, 1801, [100, 200]]
        val witnessBytes =
            ByteArrayOutputStream().apply {
                write(0xa3)
                write(0x01) // native_scripts
                write(0x81)
                write(indefinite25ScriptBytes)
                write(0x04) // plutus_data: [01, 1801, c24101]
                write(0x83)
                write(d1)
                write(d2)
                write(d3)
                write(0x05) // redeemers
                write(0x81)
                write(redeemerEntryBytes)
            }.toByteArray()

        val ws = CardanoWitnessSet.decode(witnessBytes, CardanoEra.CONWAY)
        // Semantic plutusData CborSet deduplicates to 1 element, while rawPlutusData retains all 3 exact wire slices!
        assertEquals(1, ws.plutusData!!.size)
        val rawDatums = ws.rawPlutusData
        assertEquals(3, rawDatums.size)
        assertContentEquals(d1, rawDatums[0].rawBytes())
        assertContentEquals(d2, rawDatums[1].rawBytes())
        assertContentEquals(d3, rawDatums[2].rawBytes())
        assertTrue(rawDatums.all { it.value == PlutusData.Int(1L) })

        val rawScripts = ws.rawNativeScripts
        assertEquals(1, rawScripts.size)
        assertContentEquals(indefinite25ScriptBytes, rawScripts.single().rawBytes())

        val rawRedeemers = ws.rawRedeemers
        assertEquals(1, rawRedeemers.size)
        assertContentEquals(redeemerEntryBytes, rawRedeemers.single().rawBytes())

        // Auxiliary data #6.259 also retains exact rawNativeScripts wire slice
        val auxBytes =
            ByteArrayOutputStream().apply {
                write(byteArrayOf(0xd9.toByte(), 0x01, 0x03)) // #6.259
                write(0xa1)
                write(0x01) // native_scripts
                write(0x81)
                write(indefinite25ScriptBytes)
            }.toByteArray()
        val txWithAuxBytes =
            ByteArrayOutputStream().apply {
                write(0x84)
                write(
                    Cbor.encodeToByteArray(
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                                CborInteger(1L) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L))))),
                                CborInteger(2L) to CborInteger(150_000L),
                            ),
                        ),
                    ),
                )
                write(witnessBytes)
                write(0xf5)
                write(auxBytes)
            }.toByteArray()
        val txDecoded = CardanoTransactionReader.decode(txWithAuxBytes, CardanoEra.CONWAY).value
        val auxRawScripts = assertNotNull(txDecoded.auxiliaryData?.value?.rawNativeScripts)
        assertContentEquals(indefinite25ScriptBytes, auxRawScripts.single().rawBytes())
    }

    @Test
    fun `CardanoMultiAsset CardanoMint and CardanoProposalProcedure models and update_committee thresholds decode across Conway and Dijkstra`() {
        val maxCoin = BigInteger("18446744073709551615")
        val policyAHex = policyA.toHexString()
        val policyBHex = policyB.toHexString()
        val nftBytes = "NFT".encodeToByteArray()
        val nftHex = nftBytes.toHexString()

        val typedMa =
            CardanoMultiAsset(
                linkedMapOf(
                    policyAHex to linkedMapOf(nftHex to maxCoin, "" to BigInteger.ONE),
                ),
            )
        assertEquals(maxCoin, typedMa.getQuantity(policyA, nftBytes))
        assertEquals(BigInteger.ONE, typedMa.getQuantity(policyAHex, ""))
        assertEquals(typedMa, CardanoMultiAsset.decode(Cbor.encodeToByteArray(typedMa.toCborMap())))
        assertEquals(typedMa, CardanoMultiAsset.decode(LongByteBuffer.wrap(Cbor.encodeToByteArray(typedMa.toCborMap()))))

        val typedMint =
            CardanoMint(
                linkedMapOf(
                    policyAHex to linkedMapOf(nftHex to 500L),
                    policyBHex to linkedMapOf("4255524e" to Long.MIN_VALUE),
                ),
            )
        assertEquals(500L, typedMint.getQuantity(policyA, nftBytes))
        assertEquals(Long.MIN_VALUE, typedMint.getQuantity(policyBHex, "4255524e"))
        assertEquals(typedMint, CardanoMint.decode(Cbor.encodeToByteArray(typedMint.toCborMap())))
        assertEquals(typedMint, CardanoMint.decode(LongByteBuffer.wrap(Cbor.encodeToByteArray(typedMint.toCborMap()))))

        // update_committee proposal: [deposit, reward_account, [4, gov_action_id/null, removed_set, added_map, threshold], [url, hash32]]
        val committeeThreshold = UnitInterval.of(2L, 3L)
        val updateCommitteeAction =
            CborArray(
                mutableListOf<CborDataItem>(
                    CborInteger(4L),
                    CborArray(mutableListOf(cborBytes(txHashA), CborInteger(0L))),
                    CborSet.of(listOf(CardanoCredential.KeyHash(policyA))).toDataItem { it.toDataItem() },
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CardanoCredential.ScriptHash(policyB).toDataItem() to CborInteger(550L),
                        ),
                    ),
                    committeeThreshold.toDataItem(),
                ),
            )
        val proposal =
            CardanoProposalProcedure(
                deposit = 500_000_000L,
                rewardAccount = rewardAcct,
                govAction = updateCommitteeAction,
                anchorUrl = "https://governance.cardano.org/committee.json",
                anchorDataHash = txHashA,
            )
        assertEquals(4, proposal.govActionTag)
        assertEquals(committeeThreshold, proposal.committeeThreshold)
        assertEquals(proposal, CardanoProposalProcedure.decode(Cbor.encodeToByteArray(proposal.toDataItem())))

        // Build Dijkstra sub-transaction and top-level transaction with multiAsset output, mint, and update_committee proposal
        val outItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0L) to cborBytes(baseAddr),
                    CborInteger(1L) to CborArray(mutableListOf(CborInteger(3_000_000L), typedMa.toCborMap())),
                ),
            )
        val subThreshold = UnitInterval.of(3L, 4L)
        val subProposal =
            CardanoProposalProcedure(
                deposit = 500_000_000L,
                rewardAccount = rewardAcct,
                govAction =
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(4L),
                            CborSimpleValue.NULL,
                            CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                            CborMap(),
                            subThreshold.toDataItem(),
                        ),
                    ),
                anchorUrl = "ipfs://sub-committee",
                anchorDataHash = txHashA,
            )
        val subBodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 1L).toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1L) to CborArray(mutableListOf(outItem)),
                    CborInteger(9L) to typedMint.toCborMap(),
                    CborInteger(20L) to CborArray(mutableListOf(subProposal.toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                ),
            )
        val subTxItem = CborArray(mutableListOf(subBodyItem, CborMap(), CborSimpleValue.NULL))

        val topBodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0L) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1L) to CborArray(mutableListOf(outItem)),
                    CborInteger(2L) to CborInteger(250_000L),
                    CborInteger(9L) to typedMint.toCborMap(),
                    CborInteger(20L) to CborArray(mutableListOf(proposal.toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(23L) to CborArray(mutableListOf(subTxItem), tag = CborTag(CborSet.SET_TAG)),
                ),
            )
        val topBodyWire = Cbor.encodeToByteArray(topBodyItem, CardanoEra.DIJKSTRA.encoderConfig)

        val streamBody = CardanoTxBody.decodeKeepRaw(topBodyWire, CardanoEra.DIJKSTRA).value
        val astBody = CardanoTxBody.fromDataItem(Cbor.decodeFull(topBodyWire, CardanoEra.DIJKSTRA.decoderConfig), CardanoEra.DIJKSTRA)
        assertEquals(astBody, streamBody)

        assertEquals(committeeThreshold, streamBody.governanceThreshold)
        assertEquals(listOf(proposal), streamBody.proposalProcedures)
        assertEquals(typedMint, streamBody.mint)
        assertEquals(typedMa, streamBody.outputs.single().typedMultiAsset)
        assertEquals(typedMa.toCborMap(), streamBody.outputs.single().multiAsset)

        val decodedSub: DijkstraSubTransaction = streamBody.subTransactions!!.single().value
        assertEquals(subThreshold, decodedSub.body.value.governanceThreshold)
        assertEquals(listOf(subProposal), decodedSub.body.value.proposalProcedures)
        assertEquals(typedMint, decodedSub.body.value.mint)
    }

    @Test
    fun `decoders enforce multi-asset mint governance address reward_account Shelley era and CBOR tag rules`() {
        // 1. Pointer address (valid 3-varint vs malformed truncated/overflow/trailing) and Byron CRC32 address
        val validPointerAddr =
            ByteArray(32).apply {
                this[0] = 0x41.toByte() // Shelley pointer address (type 4, mainnet)
                this[29] = 0x01 // slot = 1
                this[30] = 0x02 // txIx = 2
                this[31] = 0x03 // certIx = 3
            }
        val validOut =
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(validPointerAddr), CborInteger(1_000_000L))),
                CardanoEra.SHELLEY,
            )
        assertContentEquals(validPointerAddr, validOut.address())

        // Truncated pointer varint (continuation bit set on final byte)
        val truncatedPointerAddr = validPointerAddr.copyOf().apply { this[31] = 0x81.toByte() }
        assertFailsWith<CborException> {
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(truncatedPointerAddr), CborInteger(1_000_000L))),
                CardanoEra.SHELLEY,
            )
        }

        // Trailing bytes after 3 pointer varints
        val trailingPointerAddr = validPointerAddr + byteArrayOf(0x00)
        assertFailsWith<CborException> {
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(trailingPointerAddr), CborInteger(1_000_000L))),
                CardanoEra.SHELLEY,
            )
        }

        // 29-byte stake address (type 14/15) is valid per pallas-addresses, while non-29-byte stake address or reserved header type 9..13 fails
        assertEquals(
            1_000_000L,
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(rewardAcct), CborInteger(1_000_000L))),
                CardanoEra.CONWAY,
            ).lovelaceExactLong(),
        )
        assertFailsWith<CborException> {
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(rewardAcct.copyOf(28)), CborInteger(1_000_000L))),
                CardanoEra.CONWAY,
            )
        }
        assertFailsWith<CborException> {
            CardanoTxOutput.fromDataItem(
                CborArray(mutableListOf(cborBytes(ByteArray(29) { if (it == 0) 0x91.toByte() else 1 }), CborInteger(1_000_000L))),
                CardanoEra.CONWAY,
            )
        }

        // Byron address inside Shelley output (type 0b1000 header inside embedded CBOR bytes) vs bad CRC32
        val byronInner = Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(policyA), CborMap(), CborInteger(0L))))
        val goodCrc = CRC32().apply { update(byronInner) }.value
        val byronAddrWire = Cbor.encodeToByteArray(CborArray(mutableListOf(KeepRaw.encodeTag24(byronInner), CborInteger(goodCrc))))
        assertEquals(
            1_000_000L,
            CardanoTxOutput.fromDataItem(CborArray(mutableListOf(cborBytes(byronAddrWire), CborInteger(1_000_000L))), CardanoEra.SHELLEY).lovelaceExactLong(),
        )
        val badCrcByronWire = Cbor.encodeToByteArray(CborArray(mutableListOf(KeepRaw.encodeTag24(byronInner), CborInteger(goodCrc xor 1L))))
        assertFailsWith<CborException> {
            CardanoTxOutput.fromDataItem(CborArray(mutableListOf(cborBytes(badCrcByronWire), CborInteger(1_000_000L))), CardanoEra.SHELLEY)
        }

        // 2. Output multiAsset rejects 0, negative, bad policy length (!= 28), bad asset length (> 32), and empty maps
        for (badQty in listOf(0L, -1L)) {
            val badMa =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        cborBytes(policyA) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(byteArrayOf(1)) to CborInteger(badQty))),
                    ),
                )
            assertFailsWith<CborException> {
                CardanoTxOutput.fromDataItem(
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(0L) to cborBytes(enterpriseAddr),
                            CborInteger(1L) to CborArray(mutableListOf(CborInteger(1_000_000L), badMa)),
                        ),
                    ),
                    CardanoEra.CONWAY,
                )
            }
        }
        // Empty outer map is rejected in DIJKSTRA, permitted in CONWAY (matching cardano-ledger-mary decodeMultiAsset)
        assertEquals(CardanoMultiAsset(emptyMap()), CardanoMultiAsset.fromDataItem(CborMap(), CardanoEra.CONWAY))
        assertFailsWith<CborException> {
            CardanoMultiAsset.fromDataItem(CborMap(), CardanoEra.DIJKSTRA)
        }
        // Empty inner map is still rejected in CONWAY and DIJKSTRA
        assertFailsWith<CborException> {
            CardanoMultiAsset.fromDataItem(
                CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyA) to CborMap())),
                CardanoEra.CONWAY,
            )
        }
        assertFailsWith<CborException> {
            CardanoMultiAsset.fromDataItem(
                CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(ByteArray(27)) to CborMap(linkedMapOf(cborBytes(byteArrayOf()) to CborInteger(1L))))),
            )
        }
        assertFailsWith<CborException> {
            CardanoMultiAsset.fromDataItem(
                CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyA) to CborMap(linkedMapOf(cborBytes(ByteArray(33)) to CborInteger(1L))))),
            )
        }

        // 3. Mint rejects 0 quantity and empty inner maps in CONWAY/DIJKSTRA; empty outer map rejected in DIJKSTRA, permitted in CONWAY
        assertFailsWith<CborException> {
            CardanoMint.fromDataItem(
                CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyA) to CborMap(linkedMapOf(cborBytes(byteArrayOf(1)) to CborInteger(0L))))),
            )
        }
        assertFailsWith<CborException> {
            CardanoMint.fromDataItem(
                CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyA) to CborMap())),
                CardanoEra.CONWAY,
            )
        }
        assertEquals(CardanoMint(emptyMap()), CardanoMint.fromDataItem(CborMap(), CardanoEra.CONWAY))
        assertFailsWith<CborException> {
            CardanoMint.fromDataItem(CborMap(), CardanoEra.DIJKSTRA)
        }

        // 4. Empty voting_procedures (key 19), empty proposal_procedures (key 20), and non-29B or non-stake reward_account (keys 5, 25)
        fun bodyWithExtra(
            era: CardanoEra,
            key: Long,
            value: CborDataItem,
        ): ByteArray =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                        CborInteger(1L) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L))))),
                        CborInteger(2L) to CborInteger(100_000L),
                        CborInteger(key) to value,
                    ),
                ),
            )

        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(bodyWithExtra(CardanoEra.CONWAY, 19L, CborMap()), CardanoEra.CONWAY)
        }
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(bodyWithExtra(CardanoEra.CONWAY, 20L, CborArray()), CardanoEra.CONWAY)
        }
        // 28-byte reward_account rejected in withdrawals (key 5) and Dijkstra direct_deposits (key 25)
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(
                bodyWithExtra(CardanoEra.CONWAY, 5L, CborMap(linkedMapOf(cborBytes(policyA) to CborInteger(100L)))),
                CardanoEra.CONWAY,
            )
        }
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(
                bodyWithExtra(CardanoEra.DIJKSTRA, 25L, CborMap(linkedMapOf(cborBytes(enterpriseAddr) to CborInteger(100L)))),
                CardanoEra.DIJKSTRA,
            )
        }

        // 5. Shelley era rules: map outputs, multi-asset outputs, 3-elem datum_hash outputs, timelock scripts, and script_n_of_k.n
        val mapOutItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0L) to cborBytes(enterpriseAddr),
                    CborInteger(1L) to CborInteger(1_000_000L),
                ),
            )
        for (preBabbage in listOf(CardanoEra.SHELLEY, CardanoEra.ALLEGRA, CardanoEra.MARY, CardanoEra.ALONZO)) {
            assertFailsWith<CborException> {
                CardanoTxOutput.fromDataItem(mapOutItem, preBabbage)
            }
            assertFailsWith<CborException> {
                CardanoTxBody.decodeKeepRaw(
                    Cbor.encodeToByteArray(
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                                CborInteger(1L) to CborArray(mutableListOf(mapOutItem)),
                                CborInteger(2L) to CborInteger(100_000L),
                            ),
                        ),
                    ),
                    preBabbage,
                )
            }
        }

        val maTupleOut =
            CborArray(
                mutableListOf(
                    cborBytes(enterpriseAddr),
                    CborArray(
                        mutableListOf(
                            CborInteger(1_000_000L),
                            CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyA) to CborMap(linkedMapOf(cborBytes(byteArrayOf(1)) to CborInteger(1L))))),
                        ),
                    ),
                ),
            )
        for (preMary in listOf(CardanoEra.SHELLEY, CardanoEra.ALLEGRA)) {
            assertFailsWith<CborException> {
                CardanoTxOutput.fromDataItem(maTupleOut, preMary)
            }
        }
        assertNotNull(CardanoTxOutput.fromDataItem(maTupleOut, CardanoEra.MARY).typedMultiAsset)

        val threeElemOut = CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L), cborBytes(txHashA)))
        for (preAlonzo in listOf(CardanoEra.SHELLEY, CardanoEra.ALLEGRA, CardanoEra.MARY)) {
            assertFailsWith<CborException> {
                CardanoTxOutput.fromDataItem(threeElemOut, preAlonzo)
            }
        }
        assertIs<DatumOption.Hash>(CardanoTxOutput.fromDataItem(threeElemOut, CardanoEra.ALONZO).datumOption)

        // SHELLEY rejects timelock native scripts (tags 4 & 5); ALLEGRA+ allows them
        val invalidBeforeItem = CborArray(mutableListOf(CborInteger(4L), CborInteger(100L)))
        val invalidHereafterItem = CborArray(mutableListOf(CborInteger(5L), CborInteger(200L)))
        assertFailsWith<CborException> {
            CardanoNativeScript.fromDataItem(invalidBeforeItem, CardanoEra.SHELLEY)
        }
        assertFailsWith<CborException> {
            CardanoNativeScript.fromDataItem(invalidHereafterItem, CardanoEra.SHELLEY)
        }
        assertIs<CardanoNativeScript.InvalidBefore>(CardanoNativeScript.fromDataItem(invalidBeforeItem, CardanoEra.ALLEGRA))
        assertIs<CardanoNativeScript.InvalidHereafter>(CardanoNativeScript.fromDataItem(invalidHereafterItem, CardanoEra.ALLEGRA))

        // Negative script_n_of_k.n rejected in SHELLEY..CONWAY, allowed in DIJKSTRA
        val negNOfK = CborArray(mutableListOf(CborInteger(3L), CborInteger(-1L), CborArray()))
        for (preDijkstra in listOf(CardanoEra.SHELLEY, CardanoEra.ALLEGRA, CardanoEra.MARY, CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY)) {
            assertFailsWith<CborException> {
                CardanoNativeScript.fromDataItem(negNOfK, preDijkstra)
            }
        }
        assertEquals(-1L, (CardanoNativeScript.fromDataItem(negNOfK, CardanoEra.DIJKSTRA) as CardanoNativeScript.NOfK).requiredCount)

        // 6. Bogus CBOR tags rejected across streaming and AST ledger decoders
        val bogusTaggedBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                        CborInteger(1L) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L))))),
                        CborInteger(2L) to CborInteger(100_000L),
                    ),
                    tag = CborTag(99L),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(bogusTaggedBody, CardanoEra.CONWAY)
        }

        val bogusTaggedFeeBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                        CborInteger(1L) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L))))),
                        CborInteger(2L) to CborInteger(BigInteger.valueOf(100_000L), CborTag(99L)),
                    ),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(bogusTaggedFeeBody, CardanoEra.CONWAY)
        }

        // Bogus tag inside a known unmodeled CDDL field (e.g. key 4 `certificates` -> [#6.99(1)]) must be rejected,
        // while unknown future extension keys (e.g. key 999 in `rawFields`) preserve valid RFC 8949 CBOR tags!
        val bogusKnownUnmodeledFieldBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                        CborInteger(1L) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L))))),
                        CborInteger(2L) to CborInteger(100_000L),
                        CborInteger(4L) to CborArray(mutableListOf(CborInteger(BigInteger.ONE, CborTag(99L)))),
                    ),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(bogusKnownUnmodeledFieldBody, CardanoEra.CONWAY)
        }
        assertFailsWith<CborException> {
            CardanoTxBody.fromDataItem(Cbor.decodeFull(bogusKnownUnmodeledFieldBody), CardanoEra.CONWAY)
        }

        val unknownExtensionFieldBody =
            Cbor.encodeToByteArray(
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                        CborInteger(1L) to CborArray(mutableListOf(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L))))),
                        CborInteger(2L) to CborInteger(100_000L),
                        CborInteger(999L) to CborInteger(BigInteger.ONE, CborTag(99L)),
                    ),
                ),
            )
        val extStreamed = CardanoTxBody.decodeKeepRaw(unknownExtensionFieldBody, CardanoEra.CONWAY).value
        val extAst = CardanoTxBody.fromDataItem(Cbor.decodeFull(unknownExtensionFieldBody), CardanoEra.CONWAY)
        assertEquals(extAst.rawFields, extStreamed.rawFields)

        // Bogus tag on map key (#6.0(2): 100000) rejected
        val bogusTaggedKeyBodyHex =
            "a3" +
                "0081" + Cbor.encodeToByteArray(CardanoTxInput(txHashA, 0L).toDataItem()).toHexString() +
                "0181" + Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L)))).toHexString() +
                "c0021a000186a0"
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(bogusTaggedKeyBodyHex.hexToByteArray(), CardanoEra.CONWAY)
        }

        // Standalone CardanoRedeemer.decodeRedeemers with duplicate PlutusData.Map round-trips
        val redItem = Cbor.decodeFull("81840000a200010002820a14".hexToByteArray(), CardanoEra.ALONZO.decoderConfig)
        val redDecoded = CardanoRedeemer.decodeRedeemers(redItem, CardanoEra.ALONZO).single()
        assertEquals(RedeemerTag.SPEND, redDecoded.tag)
        assertEquals(ExUnits(10L, 20L), redDecoded.exUnits)
        assertEquals(2, (redDecoded.data as PlutusData.Map).entries.size)
        assertTrue(CardanoWitnessSet.decode(byteArrayOf(0xa0.toByte()), CardanoEra.CONWAY).rawPlutusData.isEmpty())
        assertEquals(0, CardanoAuxiliaryData.fromDataItem(CborMap(tag = CborTag(CborTag.EXPLICIT_MAP)), CardanoEra.CONWAY).nativeScripts.size)
    }

    @Test
    fun `era-accurate MultiAsset and Mint empty maps pre-Conway pruning and mainnet block 14358531 regression`() {
        val policyAHex = policyA.toHexString()
        val asset1 = byteArrayOf(0x01)
        val asset2 = byteArrayOf(0x02)
        val asset1Hex = asset1.toHexString()
        val asset2Hex = asset2.toHexString()
        val emptyMapBytes = byteArrayOf(0xa0.toByte())

        // 1. Programmatic constructors accept empty outer maps while still rejecting empty inner maps and zero quantities
        val emptyMa = CardanoMultiAsset(emptyMap())
        assertEquals(0, emptyMa.size)
        assertTrue(emptyMa.policies.isEmpty())
        assertEquals(CborMap(), emptyMa.toCborMap())
        assertFailsWith<CborException> { CardanoMultiAsset(mapOf(policyAHex to emptyMap())) }
        assertFailsWith<CborException> { CardanoMultiAsset(mapOf(policyAHex to mapOf(asset1Hex to BigInteger.ZERO))) }

        val emptyMint = CardanoMint(emptyMap())
        assertEquals(0, emptyMint.size)
        assertTrue(emptyMint.policies.isEmpty())
        assertEquals(CborMap(), emptyMint.toCborMap())
        assertFailsWith<CborException> { CardanoMint(mapOf(policyAHex to emptyMap())) }
        assertFailsWith<CborException> { CardanoMint(mapOf(policyAHex to mapOf(asset1Hex to 0L))) }

        // 2. Era matrix for empty outer map {}, empty inner map {p: {}}, and zero quantities {p: {a: 0}}
        val emptyInnerItem = CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(policyA) to CborMap()))
        val emptyInnerBytes = Cbor.encodeToByteArray(emptyInnerItem)
        val zeroOnlyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    cborBytes(policyA) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(asset1) to CborInteger(0L))),
                ),
            )
        val zeroOnlyBytes = Cbor.encodeToByteArray(zeroOnlyItem)
        val mixedZeroItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    cborBytes(policyA) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                cborBytes(asset1) to CborInteger(0L),
                                cborBytes(asset2) to CborInteger(7L),
                            ),
                        ),
                    cborBytes(policyB) to CborMap(),
                ),
            )
        val mixedZeroBytes = Cbor.encodeToByteArray(mixedZeroItem)
        val negQtyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    cborBytes(policyA) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(asset1) to CborInteger(-1L))),
                ),
            )
        val negQtyBytes = Cbor.encodeToByteArray(negQtyItem)

        val expectedPrunedMa = CardanoMultiAsset(mapOf(policyAHex to mapOf(asset2Hex to BigInteger.valueOf(7L))))
        val expectedPrunedMint = CardanoMint(mapOf(policyAHex to mapOf(asset2Hex to 7L)))

        for (preConway in listOf(CardanoEra.MARY, CardanoEra.ALONZO, CardanoEra.BABBAGE)) {
            assertEquals(emptyMa, CardanoMultiAsset.fromDataItem(CborMap(), preConway))
            assertEquals(emptyMa, CardanoMultiAsset.decode(emptyMapBytes, preConway))
            assertEquals(emptyMa, CardanoMultiAsset.decode(LongByteBuffer.wrap(emptyMapBytes), preConway))
            assertEquals(emptyMa, CardanoMultiAsset.fromDataItem(emptyInnerItem, preConway))
            assertEquals(emptyMa, CardanoMultiAsset.decode(emptyInnerBytes, preConway))
            assertEquals(emptyMa, CardanoMultiAsset.fromDataItem(zeroOnlyItem, preConway))
            assertEquals(emptyMa, CardanoMultiAsset.decode(zeroOnlyBytes, preConway))
            assertEquals(expectedPrunedMa, CardanoMultiAsset.fromDataItem(mixedZeroItem, preConway))
            assertEquals(expectedPrunedMa, CardanoMultiAsset.decode(mixedZeroBytes, preConway))
            // Negative multi-asset quantity is still rejected in pre-Conway eras
            assertFailsWith<CborException> { CardanoMultiAsset.fromDataItem(negQtyItem, preConway) }
            assertFailsWith<CborException> { CardanoMultiAsset.decode(negQtyBytes, preConway) }

            assertEquals(emptyMint, CardanoMint.fromDataItem(CborMap(), preConway))
            assertEquals(emptyMint, CardanoMint.decode(emptyMapBytes, preConway))
            assertEquals(emptyMint, CardanoMint.decode(LongByteBuffer.wrap(emptyMapBytes), preConway))
            assertEquals(emptyMint, CardanoMint.fromDataItem(emptyInnerItem, preConway))
            assertEquals(emptyMint, CardanoMint.decode(emptyInnerBytes, preConway))
            assertEquals(emptyMint, CardanoMint.fromDataItem(zeroOnlyItem, preConway))
            assertEquals(emptyMint, CardanoMint.decode(zeroOnlyBytes, preConway))
            assertEquals(expectedPrunedMint, CardanoMint.fromDataItem(mixedZeroItem, preConway))
            assertEquals(expectedPrunedMint, CardanoMint.decode(mixedZeroBytes, preConway))
        }

        // Duplicate-key + zero-pruning interaction under MARY OVERWRITE_WITH_LAST:
        // { policyA: { asset1: 5, asset1: 0 } } -> last value is 0, pruned to empty!
        val dupAssetOverwriteZeroHex = "a1581c${policyAHex}a2410105410100"
        val dupAssetOverwriteZeroBytes = dupAssetOverwriteZeroHex.hexToByteArray()
        assertEquals(emptyMa, CardanoMultiAsset.decode(dupAssetOverwriteZeroBytes, CardanoEra.MARY))
        assertEquals(emptyMa, CardanoMultiAsset.fromDataItem(Cbor.decodeFull(dupAssetOverwriteZeroBytes, CardanoEra.MARY.decoderConfig), CardanoEra.MARY))
        assertEquals(emptyMint, CardanoMint.decode(dupAssetOverwriteZeroBytes, CardanoEra.MARY))
        assertEquals(emptyMint, CardanoMint.fromDataItem(Cbor.decodeFull(dupAssetOverwriteZeroBytes, CardanoEra.MARY.decoderConfig), CardanoEra.MARY))

        // { policyA: { asset1: 0, asset1: 5 } } -> last value is 5, kept!
        val dupAssetOverwriteNonZeroHex = "a1581c${policyAHex}a2410100410105"
        val dupAssetOverwriteNonZeroBytes = dupAssetOverwriteNonZeroHex.hexToByteArray()
        val expectedFiveMa = CardanoMultiAsset(mapOf(policyAHex to mapOf(asset1Hex to BigInteger.valueOf(5L))))
        val expectedFiveMint = CardanoMint(mapOf(policyAHex to mapOf(asset1Hex to 5L)))
        assertEquals(expectedFiveMa, CardanoMultiAsset.decode(dupAssetOverwriteNonZeroBytes, CardanoEra.MARY))
        assertEquals(expectedFiveMa, CardanoMultiAsset.fromDataItem(Cbor.decodeFull(dupAssetOverwriteNonZeroBytes, CardanoEra.MARY.decoderConfig), CardanoEra.MARY))
        assertEquals(expectedFiveMint, CardanoMint.decode(dupAssetOverwriteNonZeroBytes, CardanoEra.MARY))
        assertEquals(expectedFiveMint, CardanoMint.fromDataItem(Cbor.decodeFull(dupAssetOverwriteNonZeroBytes, CardanoEra.MARY.decoderConfig), CardanoEra.MARY))

        // { policyA: { asset1: 5 }, policyA: {} } -> last inner map is empty, policy pruned!
        val dupPolicyOverwriteEmptyHex = "a2581c${policyAHex}a1410105581c${policyAHex}a0"
        val dupPolicyOverwriteEmptyBytes = dupPolicyOverwriteEmptyHex.hexToByteArray()
        assertEquals(emptyMa, CardanoMultiAsset.decode(dupPolicyOverwriteEmptyBytes, CardanoEra.MARY))
        assertEquals(emptyMa, CardanoMultiAsset.fromDataItem(Cbor.decodeFull(dupPolicyOverwriteEmptyBytes, CardanoEra.MARY.decoderConfig), CardanoEra.MARY))
        assertEquals(emptyMint, CardanoMint.decode(dupPolicyOverwriteEmptyBytes, CardanoEra.MARY))
        assertEquals(emptyMint, CardanoMint.fromDataItem(Cbor.decodeFull(dupPolicyOverwriteEmptyBytes, CardanoEra.MARY.decoderConfig), CardanoEra.MARY))

        // Conway: empty outer {} allowed; empty inner {} and zero quantities rejected
        assertEquals(emptyMa, CardanoMultiAsset.fromDataItem(CborMap(), CardanoEra.CONWAY))
        assertEquals(emptyMa, CardanoMultiAsset.decode(emptyMapBytes, CardanoEra.CONWAY))
        assertEquals(emptyMa, CardanoMultiAsset.decode(LongByteBuffer.wrap(emptyMapBytes), CardanoEra.CONWAY))
        assertEquals(emptyMint, CardanoMint.fromDataItem(CborMap(), CardanoEra.CONWAY))
        assertEquals(emptyMint, CardanoMint.decode(emptyMapBytes, CardanoEra.CONWAY))
        assertEquals(emptyMint, CardanoMint.decode(LongByteBuffer.wrap(emptyMapBytes), CardanoEra.CONWAY))

        for (strictInnerEra in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            assertFailsWith<CborException> { CardanoMultiAsset.fromDataItem(emptyInnerItem, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMultiAsset.decode(emptyInnerBytes, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMultiAsset.fromDataItem(zeroOnlyItem, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMultiAsset.decode(zeroOnlyBytes, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMint.fromDataItem(emptyInnerItem, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMint.decode(emptyInnerBytes, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMint.fromDataItem(zeroOnlyItem, strictInnerEra) }
            assertFailsWith<CborException> { CardanoMint.decode(zeroOnlyBytes, strictInnerEra) }
        }

        // Dijkstra: empty outer {} rejected
        assertFailsWith<CborException> { CardanoMultiAsset.fromDataItem(CborMap(), CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoMultiAsset.decode(emptyMapBytes, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoMultiAsset.decode(LongByteBuffer.wrap(emptyMapBytes), CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoMint.fromDataItem(CborMap(), CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoMint.decode(emptyMapBytes, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoMint.decode(LongByteBuffer.wrap(emptyMapBytes), CardanoEra.DIJKSTRA) }

        // 3. Legacy array & Post-Alonzo map TxOut with [coin, {}], plus TxBody mint = {} across MARY..DIJKSTRA
        val legacyEmptyMaOut =
            CborArray(
                mutableListOf(
                    cborBytes(enterpriseAddr),
                    CborArray(mutableListOf(CborInteger(3_700_137_182L), CborMap())),
                ),
            )
        val postAlonzoEmptyMaOut =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0L) to cborBytes(enterpriseAddr),
                    CborInteger(1L) to CborArray(mutableListOf(CborInteger(3_700_137_182L), CborMap())),
                ),
            )

        fun buildTxBodyBytes(
            output: CborDataItem,
            mintItem: CborDataItem? = null,
        ): ByteArray {
            val fields =
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0L) to CborArray(mutableListOf(CardanoTxInput(txHashA, 0L).toDataItem())),
                    CborInteger(1L) to CborArray(mutableListOf(output)),
                    CborInteger(2L) to CborInteger(200_000L),
                )
            if (mintItem != null) {
                fields[CborInteger(9L)] = mintItem
            }
            return Cbor.encodeToByteArray(CborMap(fields))
        }

        val legacyEmptyMaBodyBytes = buildTxBodyBytes(legacyEmptyMaOut, CborMap())
        val postAlonzoEmptyMaBodyBytes = buildTxBodyBytes(postAlonzoEmptyMaOut, CborMap())

        for (era in listOf(CardanoEra.MARY, CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY)) {
            val streamedBody = CardanoTxBody.decodeKeepRaw(legacyEmptyMaBodyBytes, era)
            assertContentEquals(legacyEmptyMaBodyBytes, streamedBody.rawBytes())
            val astBody = CardanoTxBody.fromDataItem(Cbor.decodeFull(legacyEmptyMaBodyBytes, era.decoderConfig), era)
            assertEquals(astBody, streamedBody.value)
            val out0 = streamedBody.value.outputs[0]
            assertEquals(BigInteger.valueOf(3_700_137_182L), out0.lovelace)
            assertEquals(CborMap(), out0.multiAsset)
            assertEquals(emptyMa, out0.typedMultiAsset)
            assertEquals(emptyMint, streamedBody.value.mint)
            // Secondary constructor produces identical typedMultiAsset for empty CborMap
            val reconstructed = CardanoTxOutput(enterpriseAddr, 3_700_137_182L, multiAsset = CborMap())
            assertEquals(out0, reconstructed)
        }
        for (era in listOf(CardanoEra.BABBAGE, CardanoEra.CONWAY)) {
            val streamedBody = CardanoTxBody.decodeKeepRaw(postAlonzoEmptyMaBodyBytes, era)
            val astBody = CardanoTxBody.fromDataItem(Cbor.decodeFull(postAlonzoEmptyMaBodyBytes, era.decoderConfig), era)
            assertEquals(astBody, streamedBody.value)
            assertEquals(emptyMa, streamedBody.value.outputs[0].typedMultiAsset)
            assertEquals(emptyMint, streamedBody.value.mint)
        }

        // Dijkstra rejects [coin, {}] in both legacy & post-Alonzo TxOut and mint = {} in TxBody
        assertFailsWith<CborException> { CardanoTxOutput.fromDataItem(legacyEmptyMaOut, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoTxOutput.fromDataItem(postAlonzoEmptyMaOut, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(legacyEmptyMaBodyBytes, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(postAlonzoEmptyMaBodyBytes, CardanoEra.DIJKSTRA) }
        val coinOnlyOut = CborArray(mutableListOf(cborBytes(enterpriseAddr), CborInteger(1_000_000L)))
        val emptyMintOnlyBodyBytes = buildTxBodyBytes(coinOnlyOut, CborMap())
        assertFailsWith<CborException> { CardanoTxBody.decodeKeepRaw(emptyMintOnlyBodyBytes, CardanoEra.DIJKSTRA) }
        assertFailsWith<CborException> { CardanoTxBody.fromDataItem(Cbor.decodeFull(emptyMintOnlyBodyBytes), CardanoEra.DIJKSTRA) }

        // 4. Real Cardano mainnet Conway block 14358531 regression test (Tx #1, Output #0 has [3700137182, {}])
        val blockHex =
            checkNotNull(javaClass.getResourceAsStream("/mainnet_conway_block_14358531.cbor.hex")) {
                "Missing /mainnet_conway_block_14358531.cbor.hex test fixture"
            }.bufferedReader().readText().trim()
        val blockBytes = blockHex.hexToByteArray()

        val txsAuto = CardanoTransactionReader.decodeBlockTransactions(blockBytes)
        val txsConway = CardanoTransactionReader.decodeBlockTransactions(blockBytes, CardanoEra.CONWAY)
        assertEquals(2, txsAuto.size)
        assertEquals(2, txsConway.size)

        val tx1 = txsConway[1]
        val tx1Out0 = tx1.body.value.outputs[0]
        assertEquals(BigInteger.valueOf(3_700_137_182L), tx1Out0.lovelace)
        assertEquals(CborMap(), tx1Out0.multiAsset)
        assertEquals(emptyMa, tx1Out0.typedMultiAsset)
        // Verify exact wire-preserving KeepRaw bytes retain 821adc8b9cdea0 unchanged for txId hashing
        val tx1RawHex = tx1.body.rawBytes().toHexString()
        assertTrue(tx1RawHex.contains("821adc8b9cdea0"), "Expected preserved KeepRaw amount [3700137182, {}] in tx1 body")
        // AST path agrees with streaming path
        val tx1AstBody = CardanoTxBody.fromDataItem(Cbor.decodeFull(tx1.body.rawBytes(), CardanoEra.CONWAY.decoderConfig), CardanoEra.CONWAY)
        assertEquals(tx1AstBody, tx1.body.value)
    }
}
