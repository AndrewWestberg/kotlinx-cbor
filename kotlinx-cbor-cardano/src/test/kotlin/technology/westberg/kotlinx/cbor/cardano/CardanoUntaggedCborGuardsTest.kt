package technology.westberg.kotlinx.cbor.cardano

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.*
import technology.westberg.kotlinx.cbor.model.*
import java.util.zip.CRC32
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalStdlibApi::class)
class CardanoUntaggedCborGuardsTest {
    private fun assertTxBodyRejectedEverywhere(
        hex: String,
        era: CardanoEra,
    ) {
        val bytes = hex.hexToByteArray()
        assertFailsWith<CborException>("Expected decodeKeepRaw(ByteArray) to reject $hex") {
            CardanoTxBody.decodeKeepRaw(bytes, era)
        }
        assertFailsWith<CborException>("Expected decodeKeepRaw(LongByteBuffer) to reject $hex") {
            CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(bytes.copyOf()), era)
        }
        val item = Cbor.decodeFull(bytes, era.readerDecoderConfig)
        assertFailsWith<CborException>("Expected CardanoTxBody.fromDataItem to reject $hex") {
            CardanoTxBody.fromDataItem(item, era)
        }
    }

    private fun assertWitnessSetRejectedEverywhere(
        hex: String,
        era: CardanoEra,
    ) {
        val bytes = hex.hexToByteArray()
        assertFailsWith<CborException>("Expected CardanoWitnessSet.decode(ByteArray) to reject $hex") {
            CardanoWitnessSet.decode(bytes, era)
        }
        assertFailsWith<CborException>("Expected CardanoWitnessSet.decode(LongByteBuffer) to reject $hex") {
            CardanoWitnessSet.decode(LongByteBuffer.wrap(bytes.copyOf()), era)
        }
        val item = Cbor.decodeFull(bytes, era.readerDecoderConfig)
        assertFailsWith<CborException>("Expected CardanoWitnessSet.fromDataItem to reject $hex") {
            CardanoWitnessSet.fromDataItem(item, era)
        }
    }

    private fun assertHeaderEnvelopeRejectedEverywhere(hex: String) {
        val bytes = hex.hexToByteArray()
        assertFailsWith<CborException>("Expected MultiEraHeaderEnvelope.decode(ByteArray) to reject $hex") {
            MultiEraHeaderEnvelope.decode(bytes)
        }
        assertFailsWith<CborException>("Expected MultiEraHeaderEnvelope.decode(LongByteBuffer) to reject $hex") {
            MultiEraHeaderEnvelope.decode(LongByteBuffer.wrap(bytes.copyOf()))
        }
        val item = Cbor.decodeFull(bytes, CardanoEra.BYRON.decoderConfig)
        assertFailsWith<CborException>("Expected MultiEraHeaderEnvelope.fromDataItem to reject $hex") {
            MultiEraHeaderEnvelope.fromDataItem(item)
        }
    }

    private fun buildValidConwayHeaderBodyHex(prevHashHex: String = "f6"): String =
        "8a" +
            "1864" + // 0: blockNumber = 100
            "1903e8" + // 1: slot = 1000
            prevHashHex + // 2: prevHash (null or 32-byte bstr)
            "5820" + "11".repeat(32) + // 3: issuerVkey
            "5820" + "22".repeat(32) + // 4: vrfVkey
            "825840" + "33".repeat(64) + "5850" + "44".repeat(80) + // 5: vrfResult [64B, 80B]
            "190400" + // 6: blockBodySize = 1024
            "5820" + "55".repeat(32) + // 7: blockBodyHash
            "845820" + "66".repeat(32) + "01025840" + "77".repeat(64) + // 8: operationalCert
            "820900" // 9: protocolVersion [9, 0]

    @Test
    fun `rejects reproduced Conway transaction_body tag injection vector and isolated field tags`() {
        // Exact acceptance vector 1 (#6.999 map, #6.42 input, #6.77 txHash, #6.88 outputs, #6.55 output map)
        val taggedConwayBodyHex =
            "d903e7a3" +
                "00d9010281d82a82d84d5820" + "11".repeat(32) + "00" +
                "01d85881d837a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                "021a00030d40"
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(taggedConwayBodyHex.hexToByteArray(), CardanoEra.CONWAY)
        }
        assertTxBodyRejectedEverywhere(taggedConwayBodyHex, CardanoEra.CONWAY)

        // Baseline untagged payload succeeds
        val cleanBodyHex =
            "a3" +
                "00d9010281825820" + "11".repeat(32) + "00" +
                "0181a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                "021a00030d40"
        val cleanDecoded = CardanoTxBody.decodeKeepRaw(cleanBodyHex.hexToByteArray(), CardanoEra.CONWAY)
        assertEquals(200_000L, cleanDecoded.value.feeExactLong())
        assertEquals(1, cleanDecoded.value.outputs.size)

        // Isolate each injected tag individually so no earlier failure masks a downstream gap
        val isolatedConwayVectors =
            listOf(
                // #6.999 on transaction_body map
                "d903e7" + cleanBodyHex,
                // #6.42 on CardanoTxInput tuple
                "a3" +
                    "00d9010281d82a825820" + "11".repeat(32) + "00" +
                    "0181a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                    "021a00030d40",
                // #6.77 on CardanoTxInput.txHash byte string
                "a3" +
                    "00d901028182d84d5820" + "11".repeat(32) + "00" +
                    "0181a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                    "021a00030d40",
                // #6.88 on outputs list
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "01d85881a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                    "021a00030d40",
                // #6.55 on post-Alonzo TxOutput map
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181d837a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                    "021a00030d40",
                // #6.42 on legacy TxOutput array
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181d82a82581d" + "61" + "22".repeat(28) + "1a001e8480" +
                    "021a00030d40",
                // #6.77 on TxOutput.address byte string
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181a200d84d581d" + "61" + "22".repeat(28) + "011a001e8480" +
                    "021a00030d40",
                // #6.999 on TxOutput.lovelace integer
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181a200581d" + "61" + "22".repeat(28) + "01d903e71a001e8480" +
                    "021a00030d40",
                // #6.55 on [coin, multiasset] tuple
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181a200581d" + "61" + "22".repeat(28) + "01d837821a001e8480a0" +
                    "021a00030d40",
                // #6.999 on multiasset map inside [coin, multiasset]
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181a200581d" + "61" + "22".repeat(28) + "01821a001e8480d903e7a0" +
                    "021a00030d40",
                // #6.42 on DatumOption array in post-Alonzo TxOutput key 2
                "a3" +
                    "00d9010281825820" + "11".repeat(32) + "00" +
                    "0181a300581d" + "61" + "22".repeat(28) + "011a001e848002d82a82005820" + "33".repeat(32) +
                    "021a00030d40",
            )
        for (vec in isolatedConwayVectors) {
            assertTxBodyRejectedEverywhere(vec, CardanoEra.CONWAY)
        }
    }

    @Test
    fun `rejects tagged MultiEraHeaderEnvelope ShelleyFamilyBlockHeader ShelleyFamilyHeaderBody and Byron prefix`() {
        val validHeaderBodyHex = buildValidConwayHeaderBodyHex()
        val validKesSigHex = "5840" + "88".repeat(64)
        val validBlockHeaderHex = "82" + validHeaderBodyHex + validKesSigHex
        val validEnvelopeHex = "8206" + validBlockHeaderHex

        val cleanEnv = MultiEraHeaderEnvelope.decode(validEnvelopeHex.hexToByteArray())
        assertEquals(CardanoEra.CONWAY, cleanEnv.era)

        // Acceptance vector 2: tagged MultiEraHeaderEnvelope, tagged BlockHeader, tagged HeaderBody, tagged prevHash
        val taggedEnvelopeHex = "d903e7" + validEnvelopeHex
        assertFailsWith<CborException> {
            MultiEraHeaderEnvelope.decode(taggedEnvelopeHex.hexToByteArray())
        }
        assertHeaderEnvelopeRejectedEverywhere(taggedEnvelopeHex)

        // Tagged ShelleyFamilyBlockHeader (inline)
        val taggedBlockHeaderHex = "d903e7" + validBlockHeaderHex
        assertHeaderEnvelopeRejectedEverywhere("8206" + taggedBlockHeaderHex)
        assertFailsWith<CborException> {
            ShelleyFamilyBlockHeader.fromDataItem(Cbor.decodeFull(taggedBlockHeaderHex.hexToByteArray()), CardanoEra.CONWAY)
        }

        // Tagged ShelleyFamilyHeaderBody
        val taggedHeaderBodyHex = "d903e7" + validHeaderBodyHex
        assertHeaderEnvelopeRejectedEverywhere("820682" + taggedHeaderBodyHex + validKesSigHex)
        assertFailsWith<CborException> {
            ShelleyFamilyHeaderBody.fromDataItem(Cbor.decodeFull(taggedHeaderBodyHex.hexToByteArray()), CardanoEra.CONWAY)
        }

        // Tagged HeaderBody.prevHash when null (#6.999(null)) and when byte string (#6.999(bstr))
        val taggedNullPrevHashBodyHex = buildValidConwayHeaderBodyHex(prevHashHex = "d903e7f6")
        assertHeaderEnvelopeRejectedEverywhere("820682" + taggedNullPrevHashBodyHex + validKesSigHex)

        val taggedBytesPrevHashBodyHex = buildValidConwayHeaderBodyHex(prevHashHex = "d903e75820" + "aa".repeat(32))
        assertHeaderEnvelopeRejectedEverywhere("820682" + taggedBytesPrevHashBodyHex + validKesSigHex)

        // Tagged kesSignature byte string
        assertHeaderEnvelopeRejectedEverywhere("820682" + validHeaderBodyHex + "d84d" + validKesSigHex)

        // Byron header envelope with tagged second element [0, #6.999([[0], #6.24(ebb_header)])]
        val ebbHeaderHex =
            "85" +
                "1a2d964a09" + // protocolMagic
                "5820" + "11".repeat(32) + // prevBlock
                "5820" + "22".repeat(32) + // bodyProof
                "8201810a" + // [epoch=1, [difficulty=10]]
                "81a0" // extraData
        val ebbBytes = ebbHeaderHex.hexToByteArray()
        val tag24EbbHex = Cbor.encodeToByteArray(CborByteString(LongByteBuffer.wrap(ebbBytes), tag = CborTag(24))).toHexString()
        val cleanByronEnvHex = "8200828100" + tag24EbbHex
        assertEquals(CardanoEra.BYRON, MultiEraHeaderEnvelope.decode(cleanByronEnvHex.hexToByteArray()).era)

        assertHeaderEnvelopeRejectedEverywhere("8200d903e7828100" + tag24EbbHex)
        assertHeaderEnvelopeRejectedEverywhere("820082d903e78100" + tag24EbbHex)
    }

    @Test
    fun `rejects reproduced Dijkstra witness_set tag injection vector and NativeScript tags across all decoders`() {
        // Exact acceptance vector 3 (#6.999 witness_set, #6.42 vkeywitness, #6.77 vkey, #6.88 script_n_of_k, #6.999 n)
        val taggedWitnessHex =
            "d903e7a2" +
                "00d9010281d82a82d84d5820" + "cc".repeat(32) + "5840" + "dd".repeat(64) +
                "01d9010281d8588303d903e701818200581c" + "ee".repeat(28)
        assertFailsWith<CborException> {
            CardanoWitnessSet.decode(taggedWitnessHex.hexToByteArray(), CardanoEra.DIJKSTRA)
        }
        assertWitnessSetRejectedEverywhere(taggedWitnessHex, CardanoEra.DIJKSTRA)

        // Baseline untagged payload succeeds
        val cleanWitnessHex =
            "a2" +
                "00d9010281825820" + "cc".repeat(32) + "5840" + "dd".repeat(64) +
                "01d9010281830301818200581c" + "ee".repeat(28)
        val cleanWits = CardanoWitnessSet.decode(cleanWitnessHex.hexToByteArray(), CardanoEra.DIJKSTRA)
        assertEquals(1, cleanWits.vkeyWitnessCount)
        assertEquals(1, cleanWits.nativeScripts?.size)

        // Isolated witness set tag injections in both CONWAY (pre-Dijkstra fast path) and DIJKSTRA (slice dedup path)
        val isolatedWitnessVectors =
            listOf(
                // #6.999 on outer witness_set map
                "d903e7" + cleanWitnessHex,
                // #6.42 on vkeywitness tuple
                "a100d9010281d82a825820" + "cc".repeat(32) + "5840" + "dd".repeat(64),
                // #6.77 on vkeywitness.vkey byte string
                "a100d901028182d84d5820" + "cc".repeat(32) + "5840" + "dd".repeat(64),
                // #6.77 on vkeywitness.signature byte string
                "a100d9010281825820" + "cc".repeat(32) + "d84d5840" + "dd".repeat(64),
                // #6.42 on bootstrap_witness tuple
                "a102d9010281d82a845820" + "cc".repeat(32) + "5840" + "dd".repeat(64) + "5820" + "aa".repeat(32) + "40",
                // #6.77 on bootstrap_witness.chainCode byte string
                "a102d9010281845820" + "cc".repeat(32) + "5840" + "dd".repeat(64) + "d84d5820" + "aa".repeat(32) + "40",
                // #6.77 on plutus_v1_script byte string
                "a103d9010281d84d4401020304",
            )
        for (vec in isolatedWitnessVectors) {
            assertWitnessSetRejectedEverywhere(vec, CardanoEra.CONWAY)
            assertWitnessSetRejectedEverywhere(vec, CardanoEra.DIJKSTRA)
        }

        // Isolated NativeScript tag injections across ByteArray, LongByteBuffer, fromDataItem, and suspend readFrom
        val badNativeScriptHexes =
            listOf(
                // #6.88 on outer script_n_of_k array
                "d858830301818200581c" + "ee".repeat(28),
                // #6.999 on script_n_of_k.n integer
                "8303d903e701818200581c" + "ee".repeat(28),
                // #6.88 on script_n_of_k.scripts array
                "830301d858818200581c" + "ee".repeat(28),
                // #6.88 on script_all.scripts array
                "8201d858818200581c" + "ee".repeat(28),
                // #6.77 on script_pubkey.addrKeyHash byte string
                "8200d84d581c" + "ee".repeat(28),
            )
        for (scriptHex in badNativeScriptHexes) {
            val bytes = scriptHex.hexToByteArray()
            assertFailsWith<CborException> { CardanoNativeScript.decode(bytes, CardanoEra.DIJKSTRA) }
            assertFailsWith<CborException> {
                CardanoNativeScript.decode(LongByteBuffer.wrap(bytes.copyOf()), CardanoEra.DIJKSTRA)
            }
            val ast = Cbor.decodeFull(bytes)
            assertFailsWith<CborException> { CardanoNativeScript.fromDataItem(ast, CardanoEra.DIJKSTRA) }
            runBlocking {
                val pipe = CborBytePipe()
                pipe.write(bytes)
                pipe.close()
                CborParser(pipe).use { parser ->
                    assertFailsWith<CborException> {
                        CardanoNativeScript.readFrom(parser, CardanoEra.DIJKSTRA)
                    }
                }
            }
            assertWitnessSetRejectedEverywhere("a101d9010281$scriptHex", CardanoEra.DIJKSTRA)
        }
    }

    @Test
    fun `rejects injected tags on CardanoTxOutput CardanoRedeemer DijkstraSubTxBody CardanoAuxiliaryData and TransactionReader`() {
        // 1. CardanoTxOutput.fromDataItem with #6.24 / #6.999 on array, map, lovelace, and multiasset
        val legacyOutBytes = ("82581d" + "61" + "22".repeat(28) + "1a001e8480").hexToByteArray()
        assertEquals(2_000_000L, CardanoTxOutput.fromDataItem(Cbor.decodeFull(legacyOutBytes), CardanoEra.CONWAY).lovelaceExactLong())

        val taggedLegacyOut = Cbor.decodeFull(("d818" + "82581d" + "61" + "22".repeat(28) + "1a001e8480").hexToByteArray())
        assertFailsWith<CborException> { CardanoTxOutput.fromDataItem(taggedLegacyOut, CardanoEra.CONWAY) }

        val taggedMapOut = Cbor.decodeFull(("d903e7" + "a200581d" + "61" + "22".repeat(28) + "011a001e8480").hexToByteArray())
        assertFailsWith<CborException> { CardanoTxOutput.fromDataItem(taggedMapOut, CardanoEra.CONWAY) }

        val taggedMultiAssetTupleOut =
            Cbor.decodeFull(("a200581d" + "61" + "22".repeat(28) + "01d903e7821a001e8480a0").hexToByteArray())
        assertFailsWith<CborException> { CardanoTxOutput.fromDataItem(taggedMultiAssetTupleOut, CardanoEra.CONWAY) }

        val taggedMultiAssetMapOut =
            Cbor.decodeFull(("a200581d" + "61" + "22".repeat(28) + "01821a001e8480d903e7a0").hexToByteArray())
        assertFailsWith<CborException> { CardanoTxOutput.fromDataItem(taggedMultiAssetMapOut, CardanoEra.CONWAY) }

        // 2. CardanoRedeemer.decodeRedeemers and witness key 5 with #6.24 / #6.999
        val validRedeemerMapHex = "a18200008200820a0b"
        assertEquals(1, CardanoRedeemer.decodeRedeemers(Cbor.decodeFull(validRedeemerMapHex.hexToByteArray()), CardanoEra.DIJKSTRA).size)

        for (tagPrefix in listOf("d818", "d903e7")) {
            val taggedMap = Cbor.decodeFull((tagPrefix + validRedeemerMapHex).hexToByteArray())
            assertFailsWith<CborException> { CardanoRedeemer.decodeRedeemers(taggedMap, CardanoEra.DIJKSTRA) }
            assertWitnessSetRejectedEverywhere("a105$tagPrefix$validRedeemerMapHex", CardanoEra.DIJKSTRA)

            val validRedeemerArrHex = "8184000000820a0b"
            val taggedArr = Cbor.decodeFull((tagPrefix + validRedeemerArrHex).hexToByteArray())
            assertFailsWith<CborException> { CardanoRedeemer.decodeRedeemers(taggedArr, CardanoEra.CONWAY) }
            assertWitnessSetRejectedEverywhere("a105$tagPrefix$validRedeemerArrHex", CardanoEra.CONWAY)
        }

        // 3. DijkstraSubTxBody.fromDataItem and streaming sub_transactions / Dijkstra maps with #6.24 / #6.999
        val cleanSubBodyHex =
            "a2" +
                "00d9010280" +
                "0181a200581d" + "61" + "22".repeat(28) + "011a000f4240"
        val cleanSubBody = DijkstraSubTxBody.fromDataItem(Cbor.decodeFull(cleanSubBodyHex.hexToByteArray()))
        assertEquals(1, cleanSubBody.outputs.size)

        for (tagPrefix in listOf("d818", "d903e7")) {
            val taggedSubBodyItem = Cbor.decodeFull((tagPrefix + cleanSubBodyHex).hexToByteArray())
            assertFailsWith<CborException> { DijkstraSubTxBody.fromDataItem(taggedSubBodyItem) }

            // Also inside top-level Dijkstra transaction_body key 23 (sub_transactions)
            val parentWithTaggedSubBodyHex =
                "a4" +
                    "00d9010280" +
                    "0180" +
                    "021a00030d40" +
                    "17d901028183$tagPrefix${cleanSubBodyHex}a0f6"
            assertTxBodyRejectedEverywhere(parentWithTaggedSubBodyHex, CardanoEra.DIJKSTRA)
        }

        // Tagged required_top_level_guards (24), direct_deposits (25), account_balance_intervals (26), starting (27)
        val taggedKey24Hex =
            "a400d901028001800201" +
                "1818d903e7a18200581c" + "aa".repeat(28) + "f6"
        val taggedKey25Hex =
            "a400d901028001800201" +
                "1819d903e7a1581d" + "e0" + "aa".repeat(28) + "0a"
        val taggedKey26Hex =
            "a400d901028001800201" +
                "181ad903e7a1581d" + "e0" + "aa".repeat(28) + "0a"
        val taggedKey27Hex =
            "a400d901028001800201" +
                "181bd903e7a1581d" + "e0" + "aa".repeat(28) + "0a"
        for (dijkstraMapVec in listOf(taggedKey24Hex, taggedKey25Hex, taggedKey26Hex, taggedKey27Hex)) {
            assertTxBodyRejectedEverywhere(dijkstraMapVec, CardanoEra.DIJKSTRA)
        }

        // 4. CardanoAuxiliaryData: #6.24 / #6.999 on outer map/array, #6.259 metadata map, auxiliary_data_array[0], and scripts
        val validTag259AuxHex = "d90103a100a1016474657374" // #6.259({0: {1: "test"}})
        val cleanAux = CardanoAuxiliaryData.fromDataItem(Cbor.decodeFull(validTag259AuxHex.hexToByteArray()), CardanoEra.DIJKSTRA)
        assertNotNull(cleanAux.metadata)

        val badAuxHexes =
            listOf(
                // #6.24 on outer metadata map
                "d818a1016474657374",
                // #6.999 on outer auxiliary_data_array
                "d903e782a101647465737480",
                // #6.999 on metadata map inside #6.259 auxiliary_data_map[0]
                "d90103a100d903e7a1016474657374",
                // #6.24 on metadata map inside #6.259 auxiliary_data_map[0]
                "d90103a100d818a1016474657374",
                // #6.999 on metadata map inside auxiliary_data_array[0]
                "82d903e7a101647465737480",
                // #6.88 on native_scripts array inside #6.259 auxiliary_data_map[1]
                "d90103a101d85880",
                // #6.88 on plutus_v1_scripts array inside #6.259 auxiliary_data_map[2]
                "d90103a102d85881420102",
                // #6.77 on plutus_v1_script byte string inside #6.259 auxiliary_data_map[2]
                "d90103a10281d84d420102",
            )
        val minimalConwayBodyHex =
            "a3" +
                "00d9010281825820" + "11".repeat(32) + "00" +
                "0181a200581d" + "61" + "22".repeat(28) + "011a001e8480" +
                "021a00030d40"
        for (badAuxHex in badAuxHexes) {
            val auxItem = Cbor.decodeFull(badAuxHex.hexToByteArray(), CardanoEra.DIJKSTRA.readerDecoderConfig)
            assertFailsWith<CborException>("Expected CardanoAuxiliaryData.fromDataItem to reject $badAuxHex") {
                CardanoAuxiliaryData.fromDataItem(auxItem, CardanoEra.DIJKSTRA)
            }
            val txHex = "84" + minimalConwayBodyHex + "a0f5" + badAuxHex
            val txBytes = txHex.hexToByteArray()
            assertFailsWith<CborException>("Expected CardanoTransactionReader.decode to reject $badAuxHex") {
                CardanoTransactionReader.decode(txBytes, CardanoEra.CONWAY)
            }
            assertFailsWith<CborException>("Expected CardanoTransactionReader.fromDataItem to reject $badAuxHex") {
                CardanoTransactionReader.fromDataItem(
                    Cbor.decodeFull(txBytes, CardanoEra.CONWAY.readerDecoderConfig),
                    CardanoEra.CONWAY,
                )
            }
        }

        // 5. CardanoTransactionReader: tagged HFC transaction wrapper #6.999([7, tx]) and tagged Block.auxiliaryDataSet
        val cleanConwayTxHex = "84" + minimalConwayBodyHex + "a0f5f6"
        val taggedHfcTxHex = "d903e78207" + cleanConwayTxHex
        val taggedHfcTxBytes = taggedHfcTxHex.hexToByteArray()
        assertFailsWith<CborException> { CardanoTransactionReader.decode(taggedHfcTxBytes) }
        assertFailsWith<CborException> { CardanoTransactionReader.fromDataItem(Cbor.decodeFull(taggedHfcTxBytes)) }
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromDataItem(Cbor.decodeFull(taggedHfcTxBytes), CardanoEra.CONWAY)
        }

        val validHeaderHex = "82" + buildValidConwayHeaderBodyHex() + "5840" + "88".repeat(64)
        val blockWithTaggedAuxSetHex = "85" + validHeaderHex + "8080d903e7a080"
        val blockBytes = blockWithTaggedAuxSetHex.hexToByteArray()
        assertFailsWith<CborException> { CardanoTransactionReader.decodeBlockTransactions(blockBytes, CardanoEra.CONWAY) }
        assertFailsWith<CborException> {
            CardanoTransactionReader.fromBlockDataItem(
                Cbor.decodeFull(blockBytes, CardanoEra.CONWAY.readerDecoderConfig),
                CardanoEra.CONWAY,
            )
        }
    }

    @Test
    fun `preserves ByronTxIn tag 0 Dijkstra guards tag 258 Conway witness tag 258 and Dijkstra chunked tag 24`() {
        // 1. ByronTxIn with #6.0 succeeds on ByteArray, LongByteBuffer, and fromDataItem; #6.1 and nested #6.0(#6.0) fail
        val txPtrBytes =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborByteString(LongByteBuffer.wrap(ByteArray(32) { 0x42 })),
                        CborInteger(0),
                    ),
                ),
            )
        val tag24PtrHex = Cbor.encodeToByteArray(CborByteString(LongByteBuffer.wrap(txPtrBytes), tag = CborTag(24))).toHexString()
        val byronAddrInner =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborByteString(LongByteBuffer.wrap(ByteArray(28) { 0x33 })),
                        CborMap(),
                        CborInteger(0),
                    ),
                ),
            )
        val byronAddrCrc = CRC32().apply { update(byronAddrInner) }.value
        val byronOutHex =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborArray(
                            mutableListOf(
                                CborArray(mutableListOf(KeepRaw.encodeTag24(byronAddrInner), CborInteger(byronAddrCrc))),
                                CborInteger(1_000_000L),
                            ),
                        ),
                    ),
                ),
            ).toHexString()

        val validByronTag0BodyHex = "8381c08200" + tag24PtrHex + byronOutHex + "a0"
        val byronBytes = validByronTag0BodyHex.hexToByteArray()
        val byronStream = CardanoTxBody.decodeKeepRaw(byronBytes, CardanoEra.BYRON)
        val byronBuf = CardanoTxBody.decodeKeepRaw(LongByteBuffer.wrap(byronBytes.copyOf()), CardanoEra.BYRON)
        val byronAst = CardanoTxBody.fromDataItem(Cbor.decodeFull(byronBytes, CardanoEra.BYRON.decoderConfig), CardanoEra.BYRON)
        assertEquals(1, byronStream.value.inputs.size)
        assertEquals(byronStream.value, byronBuf.value)
        assertEquals(byronStream.value, byronAst)

        // #6.1 (`c1`) on ByronTxIn is rejected
        assertTxBodyRejectedEverywhere("8381c18200" + tag24PtrHex + byronOutHex + "a0", CardanoEra.BYRON)
        // Nested #6.0(#6.0(...)) (`c0c0`) on ByronTxIn is rejected
        assertTxBodyRejectedEverywhere("8381c0c08200" + tag24PtrHex + byronOutHex + "a0", CardanoEra.BYRON)
        // Tagged discriminant inside ByronTxIn[0] (`c082d82a00...`) is rejected
        assertTxBodyRejectedEverywhere("8381c082d82a00" + tag24PtrHex + byronOutHex + "a0", CardanoEra.BYRON)

        // 2. Dijkstra guards (key 14): #6.258 outer tag succeeds, inner tagged credential or keyHash is rejected
        val cleanDijkstraGuardsHex =
            "a400d901028001800201" +
                "0ed90102818200581c" + "ab".repeat(28)
        val cleanGuardsBody = CardanoTxBody.decodeKeepRaw(cleanDijkstraGuardsHex.hexToByteArray(), CardanoEra.DIJKSTRA)
        assertTrue(cleanGuardsBody.value.guards?.hasTag258 == true)
        assertEquals(
            cleanGuardsBody.value,
            CardanoTxBody.fromDataItem(Cbor.decodeFull(cleanDijkstraGuardsHex.hexToByteArray()), CardanoEra.DIJKSTRA),
        )

        // Tagged inner credential inside #6.258 guards is rejected
        assertTxBodyRejectedEverywhere(
            "a400d901028001800201" + "0ed9010281d82a8200581c" + "ab".repeat(28),
            CardanoEra.DIJKSTRA,
        )
        // Tagged inner keyHash inside #6.258 guards is rejected
        assertTxBodyRejectedEverywhere(
            "a400d901028001800201" + "0ed9010281d84d581c" + "ab".repeat(28),
            CardanoEra.DIJKSTRA,
        )

        // 3. Conway witness nonempty_list with #6.258 succeeds (including duplicates), while #6.999 fails
        val vkeyWitElem = "825820" + "cc".repeat(32) + "5840" + "dd".repeat(64)
        val conwayTag258WitsHex = "a100d9010282" + vkeyWitElem + vkeyWitElem
        val conwayWitsStream = CardanoWitnessSet.decode(conwayTag258WitsHex.hexToByteArray(), CardanoEra.CONWAY)
        val conwayWitsAst = CardanoWitnessSet.fromDataItem(Cbor.decodeFull(conwayTag258WitsHex.hexToByteArray()), CardanoEra.CONWAY)
        assertEquals(2, conwayWitsStream.vkeyWitnessCount)
        assertEquals(2, conwayWitsAst.vkeyWitnessCount)
        assertWitnessSetRejectedEverywhere("a100d903e781$vkeyWitElem", CardanoEra.CONWAY)

        // 4. Dijkstra chunked byte string inside #6.24 remains accepted while Conway rejects it
        val innerUintBytes = Cbor.encodeToByteArray(CborInteger(99))
        val chunkHex = Cbor.encodeToByteArray(CborByteString(LongByteBuffer.wrap(innerUintBytes))).toHexString()
        val chunkedTag24Hex = "d8185f" + chunkHex + "ff"
        val dijkstraChunked =
            KeepRaw.decodeTag24(chunkedTag24Hex.hexToByteArray(), CardanoEra.DIJKSTRA) { item ->
                (item as CborInteger).longValueExact()
            }
        assertEquals(99L, dijkstraChunked.value)
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24(chunkedTag24Hex.hexToByteArray(), CardanoEra.CONWAY) { item ->
                (item as CborInteger).longValueExact()
            }
        }
    }
}
