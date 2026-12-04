package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.*
import technology.westberg.kotlinx.cbor.model.*
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import kotlin.test.*

class CardanoMultiEraGoldenTest {
    private fun hash32(seed: Int): ByteArray = ByteArray(32) { ((seed * 31 + it) and 0xff).toByte() }

    private fun bytesOfLen(
        len: Int,
        seed: Int,
    ): ByteArray = ByteArray(len) { ((seed + it * 7) and 0xff).toByte() }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes))

    private fun buildByronEbbHeaderCbor(
        protocolMagic: Long = 764824073L,
        epoch: Long = 42L,
        difficulty: Long = 908_123L,
    ): ByteArray {
        // Byron EBB block_header = [protocol_magic, prev_block, body_proof, [epoch, [difficulty]], extra_data]
        val prevHash = hash32(1)
        val bodyProof = hash32(2)
        val consensusData =
            CborArray(
                mutableListOf(
                    CborInteger(epoch),
                    CborArray(mutableListOf(CborInteger(difficulty))),
                ),
            )
        // Indefinite-length empty map in extra_data (`bfff`) to exercise KeepRaw wire preservation
        val extraData = CborArray(mutableListOf(CborMap(LinkedHashMap(), chunked = true)))
        val ebbHeader =
            CborArray(
                mutableListOf(
                    CborInteger(protocolMagic),
                    cborBytes(prevHash),
                    cborBytes(bodyProof),
                    consensusData,
                    extraData,
                ),
            )
        return Cbor.encodeToByteArray(ebbHeader)
    }

    private fun buildByronMainHeaderCbor(
        protocolMagic: Long = 764824073L,
        epoch: Long = 207L,
        slotInEpoch: Long = 21599L,
        difficulty: Long = 4_490_510L,
    ): ByteArray {
        val prevHash = hash32(3)
        val bodyProof = CborArray(mutableListOf(cborBytes(hash32(4)), cborBytes(hash32(5)), cborBytes(hash32(6))))
        val slotId = CborArray(mutableListOf(CborInteger(epoch), CborInteger(slotInEpoch)))
        val issuerXPub = bytesOfLen(64, 10)
        val blockSig = CborArray(mutableListOf(CborInteger(0), cborBytes(bytesOfLen(64, 20))))
        val consensusData =
            CborArray(
                mutableListOf(
                    slotId,
                    cborBytes(issuerXPub),
                    CborArray(mutableListOf(CborInteger(difficulty))),
                    blockSig,
                ),
            )
        val extraData = CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(1), CborInteger(0), CborInteger(0))), CborMap()))
        val mainHeader =
            CborArray(
                mutableListOf(
                    CborInteger(protocolMagic),
                    cborBytes(prevHash),
                    bodyProof,
                    consensusData,
                    extraData,
                ),
            )
        return Cbor.encodeToByteArray(mainHeader)
    }

    private fun buildTPraosHeaderCbor(
        blockNo: Long,
        slot: Long,
        protoMajor: Long,
        protoMinor: Long,
    ): ByteArray {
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
                    CborInteger(protoMajor),
                    CborInteger(protoMinor),
                ),
            )
        val header = CborArray(mutableListOf(body, cborBytes(bytesOfLen(448, 60))))
        return Cbor.encodeToByteArray(header)
    }

    private fun buildPraosHeaderCbor(
        blockNo: Long,
        slot: Long,
        protoMajor: Long,
        protoMinor: Long,
        genesisPrev: Boolean = false,
    ): ByteArray {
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
        val protoVersion = CborArray(mutableListOf(CborInteger(protoMajor), CborInteger(protoMinor)))
        val prevField: CborDataItem = if (genesisPrev) CborSimpleValue.NULL else cborBytes(hash32(74))
        val body =
            CborArray(
                mutableListOf(
                    CborInteger(blockNo),
                    CborInteger(slot),
                    prevField,
                    cborBytes(hash32(75)),
                    cborBytes(hash32(76)),
                    vrfResult,
                    CborInteger(16384),
                    cborBytes(hash32(77)),
                    opCert,
                    protoVersion,
                ),
            )
        val header = CborArray(mutableListOf(body, cborBytes(bytesOfLen(448, 80))))
        return Cbor.encodeToByteArray(header)
    }

    @Test
    fun `MultiEraHeaderEnvelope decodes Byron EBB Byron Main Shelley Allegra Mary Alonzo Babbage and Conway headers with KeepRaw`() {
        val byronEbbRaw = buildByronEbbHeaderCbor()
        val byronEbbWrapped =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(CborInteger(0), CborInteger(96))),
                    KeepRaw.encodeTag24(byronEbbRaw),
                ),
            )
        val ebbEnv =
            MultiEraHeaderEnvelope.decode(
                Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(0), byronEbbWrapped))),
            )
        assertEquals(CardanoEra.BYRON, ebbEnv.era)
        val ebbHeader = assertIs<ByronBlockHeader>(ebbEnv.header.value)
        assertTrue(ebbHeader.isEpochBoundary)
        assertEquals(42L, ebbHeader.epoch)
        assertEquals(0L, ebbHeader.relativeSlot)
        assertContentEquals(byronEbbRaw, ebbEnv.header.rawBytes())

        val byronMainRaw = buildByronMainHeaderCbor()
        val byronMainWrapped =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(CborInteger(1), CborInteger(800))),
                    KeepRaw.encodeTag24(byronMainRaw),
                ),
            )
        val mainEnv =
            MultiEraHeaderEnvelope.decode(
                Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(0), byronMainWrapped))),
            )
        assertEquals(CardanoEra.BYRON, mainEnv.era)
        val mainHeader = assertIs<ByronBlockHeader>(mainEnv.header.value)
        assertFalse(mainHeader.isEpochBoundary)
        assertEquals(207L, mainHeader.epoch)
        assertEquals(21599L, mainHeader.relativeSlot)
        assertContentEquals(byronMainRaw, mainEnv.header.rawBytes())

        // TPraos eras: Shelley (tag 1, v2.0), Allegra (tag 2, v3.0), Mary (tag 3, v4.0), Alonzo (tag 4, v6.0)
        val tpraosSpecs =
            listOf(
                Triple(1, CardanoEra.SHELLEY, 2),
                Triple(2, CardanoEra.ALLEGRA, 3),
                Triple(3, CardanoEra.MARY, 4),
                Triple(4, CardanoEra.ALONZO, 6),
            )
        for ((eraTag, expectedEra, majorVer) in tpraosSpecs) {
            val headerBytes =
                buildTPraosHeaderCbor(
                    blockNo = 5_000_000L + eraTag,
                    slot = 40_000_000L + eraTag,
                    protoMajor = majorVer.toLong(),
                    protoMinor = 0L,
                )
            val envBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(eraTag.toLong()), KeepRaw.encodeTag24(headerBytes))))
            val decoded = MultiEraHeaderEnvelope.decode(envBytes)
            assertEquals(expectedEra, decoded.era)
            val shelleyHeader = assertIs<ShelleyFamilyBlockHeader>(decoded.header.value)
            assertEquals(5_000_000L + eraTag, shelleyHeader.headerBody.value.blockNumber)
            assertEquals(majorVer, shelleyHeader.headerBody.value.protocolMajor)
            assertContentEquals(headerBytes, decoded.header.rawBytes())
            assertTrue(shelleyHeader.headerBody.rawBytes().isNotEmpty())
        }

        // Praos eras: Babbage (tag 5, v8.0) and Conway (tag 6, v10.0)
        val praosSpecs =
            listOf(
                Triple(5, CardanoEra.BABBAGE, 8),
                Triple(6, CardanoEra.CONWAY, 10),
            )
        for ((eraTag, expectedEra, majorVer) in praosSpecs) {
            val headerBytes =
                buildPraosHeaderCbor(
                    blockNo = 11_000_000L + eraTag,
                    slot = 135_000_000L + eraTag,
                    protoMajor = majorVer.toLong(),
                    protoMinor = 0L,
                    genesisPrev = eraTag == 5,
                )
            val envBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(eraTag.toLong()), KeepRaw.encodeTag24(headerBytes))))
            val decoded = MultiEraHeaderEnvelope.decode(envBytes)
            assertEquals(expectedEra, decoded.era)
            val header = assertIs<ShelleyFamilyBlockHeader>(decoded.header.value)
            assertEquals(11_000_000L + eraTag, header.headerBody.value.blockNumber)
            assertEquals(majorVer, header.headerBody.value.protocolMajor)
            if (eraTag == 5) assertNull(header.headerBody.value.prevHash()) else assertNotNull(header.headerBody.value.prevHash())
            assertContentEquals(headerBytes, decoded.header.rawBytes())
        }
    }

    @Test
    fun `Byron transaction with Tag 24 embedded TxIn and Shelley through Alonzo tx bodies preserve KeepRaw hashes`() {
        // Byron Tx = [[0([0, #6.24(bstr .cbor [txId, idx])])], [[address, coin]], {}]
        val innerTxInBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(hash32(90)), CborInteger(1))))
        val byronTxIn =
            CborArray(
                mutableListOf(CborInteger(0), KeepRaw.encodeTag24(innerTxInBytes)),
                tag = CborTag(0L),
            )
        val byronAddrPayload =
            Cbor.encodeToByteArray(CborArray(mutableListOf(cborBytes(bytesOfLen(28, 91)), CborMap(), CborInteger(0))))
        val byronAddrCrc = java.util.zip.CRC32().apply { update(byronAddrPayload) }.value
        val byronAddr = CborArray(mutableListOf(KeepRaw.encodeTag24(byronAddrPayload), CborInteger(byronAddrCrc)))
        val byronOut = CborArray(mutableListOf(byronAddr, CborInteger(2_500_000L)))
        val byronTx =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(byronTxIn)),
                    CborArray(mutableListOf(byronOut)),
                    CborMap(),
                ),
            )
        val byronTxBytes = Cbor.encodeToByteArray(byronTx)
        val decodedByronTx = CardanoTxBody.decodeKeepRaw(byronTxBytes, CardanoEra.BYRON)
        assertContentEquals(byronTxBytes, decodedByronTx.rawBytes())
        assertEquals(1L, decodedByronTx.value.inputs.first().index)
        assertEquals(2_500_000L.toBigInteger(), decodedByronTx.value.outputs.single().lovelace)
        assertEquals(2_500_000L, decodedByronTx.value.outputs.single().lovelaceExactLong())

        // Historical Alonzo tx body containing:
        // - Indefinite-length inputs array (9f ... ff)
        // - Non-preferred integer width on fee key (18 02 instead of 02)
        // - Multi-asset Mary/Alonzo tuple output [address, [coin, multiasset], datum_hash]
        val txHashHex = hash32(92).toHexString()
        val addrHex = bytesOfLen(29, 93).apply { this[0] = 0x61.toByte() }.toHexString()
        val policyHex = bytesOfLen(28, 94).toHexString()
        val datumHashHex = hash32(95).toHexString()
        val scriptDataHashHex = hash32(96).toHexString()
        val alonzoNonCanonicalBodyHex =
            "a6" +
                // 0: [_ [h'<txHash>', 0]]
                "009f825820${txHashHex}00ff" +
                // 1: [[h'<addr>', [2000000, {h'<policy>': {h'4e4654': 1}}], h'<datumHash>']]
                "018183581d${addrHex}821a001e8480a1581c${policyHex}a1434e4654015820$datumHashHex" +
                // 0x18 0x02 (non-preferred key 2!): 180000
                "18021a0002bf20" +
                // 8 (validity_interval_start): 43000000 (0x029020c0)
                "081a029020c0" +
                // 11 (script_data_hash): h'<scriptDataHash>'
                "0b5820$scriptDataHashHex" +
                // 14 (required_signers untagged array in Alonzo): [h'<policy>']
                "0e81581c$policyHex"

        val alonzoRawBytes = alonzoNonCanonicalBodyHex.hexToByteArray()
        val expectedWireDigest = sha256(alonzoRawBytes)

        val alonzoTxBody = CardanoTxBody.decodeKeepRaw(alonzoRawBytes, CardanoEra.ALONZO)
        assertEquals(1, alonzoTxBody.value.inputs.size)
        assertEquals(2_000_000L.toBigInteger(), alonzoTxBody.value.outputs[0].lovelace)
        assertIs<DatumOption.Hash>(alonzoTxBody.value.outputs[0].datumOption)
        assertEquals(180_000L.toBigInteger(), alonzoTxBody.value.fee)
        assertEquals(180_000L, alonzoTxBody.value.feeExactLong())
        assertEquals(43_000_000L, alonzoTxBody.value.validityIntervalStart)
        assertNotNull(alonzoTxBody.value.scriptDataHash())
        assertEquals(1, alonzoTxBody.value.requiredSigners?.size)

        // Exact wire digest matches original non-canonical Alonzo bytes (not canonicalized CBOR!)
        assertContentEquals(expectedWireDigest, sha256(alonzoTxBody.rawBytes()))
    }

    @Test
    fun `Conway transaction body validates Tag 258 sets Babbage_Conway inline Plutus datum script_ref and treasury governance`() {
        val inlinePlutus =
            PlutusData.constrOf(
                0L,
                PlutusData.B(bytesOfLen(28, 101)),
                PlutusData.I(42_000_000L),
            )
        val inlinePlutusBytes = inlinePlutus.encodeToByteArray(indefiniteNonEmptyLists = true)
        val scriptRefBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(3), cborBytes(bytesOfLen(48, 102)))))

        // Post-Alonzo map output: {0: address, 1: coin, 2: [1, #6.24(inline_plutus)], 3: #6.24(script_ref)}
        val postAlonzoOutput =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to cborBytes(bytesOfLen(57, 103).apply { this[0] = 0x01.toByte() }),
                    CborInteger(1) to CborInteger(5_000_000L),
                    CborInteger(2) to CborArray(mutableListOf(CborInteger(1), KeepRaw.encodeTag24(inlinePlutusBytes))),
                    CborInteger(3) to KeepRaw.encodeTag24(scriptRefBytes),
                ),
            )

        val txIn1 = CardanoTxInput(hash32(104), 0L)
        val txIn2 = CardanoTxInput(hash32(105), 2L)
        val collateralIn = CardanoTxInput(hash32(106), 1L)
        val refIn = CardanoTxInput(hash32(107), 0L)
        val signerHash = bytesOfLen(28, 108)
        val threshold = UnitInterval.of(67L, 100L)

        val conwayMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborSet.of(listOf(txIn1, txIn2)).toDataItem { it.toDataItem() },
                    CborInteger(1) to CborArray(mutableListOf(postAlonzoOutput)),
                    CborInteger(2) to CborInteger(210_500L),
                    CborInteger(3) to CborInteger(140_000_000L),
                    CborInteger(11) to cborBytes(hash32(109)),
                    CborInteger(13) to CborSet.of(listOf(collateralIn)).toDataItem { it.toDataItem() },
                    CborInteger(14) to CborSet.of(listOf(signerHash)).toDataItem { cborBytes(it) },
                    CborInteger(18) to CborSet.of(listOf(refIn)).toDataItem { it.toDataItem() },
                    CborInteger(20) to
                        CborArray(
                            mutableListOf(
                                CborArray(
                                    mutableListOf(
                                        CborInteger(0),
                                        cborBytes(bytesOfLen(29, 110).apply { this[0] = 0xe1.toByte() }),
                                        CborArray(
                                            mutableListOf(
                                                CborInteger(4),
                                                CborSimpleValue.NULL,
                                                CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                                                CborMap(),
                                                threshold.toDataItem(),
                                            ),
                                        ),
                                        CborArray(mutableListOf(CborTextString("https://gov.cardano"), cborBytes(hash32(111)))),
                                    ),
                                ),
                            ),
                        ),
                    CborInteger(21) to CborInteger(1_500_000_000_000_000L),
                    CborInteger(22) to CborInteger(10_000_000L),
                ),
            )
        val conwayBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(conwayMap)

        val decodedConway = CardanoTxBody.decodeKeepRaw(conwayBytes, CardanoEra.CONWAY)
        val body = decodedConway.value
        assertEquals(CardanoEra.CONWAY, body.era)
        assertEquals(2, body.inputs.size)
        assertEquals(1, body.collateralInputs?.size)
        assertEquals(1, body.requiredSigners?.size)
        assertEquals(1, body.referenceInputs?.size)
        assertEquals(1_500_000_000_000_000L.toBigInteger(), body.currentTreasuryValue)
        assertEquals(10_000_000L.toBigInteger(), body.treasuryDonation)
        assertEquals(1_500_000_000_000_000L, body.currentTreasuryValueExactLong())
        assertEquals(10_000_000L, body.treasuryDonationExactLong())
        assertEquals(threshold, body.governanceThreshold)

        val out = body.outputs.single()
        val inlineDatum = assertIs<DatumOption.Inline>(out.datumOption)
        assertEquals(inlinePlutus, inlineDatum.data.value)
        assertContentEquals(inlinePlutusBytes, inlineDatum.data.rawBytes())
        assertContentEquals(scriptRefBytes, out.scriptRef?.rawBytes())

        // Conway accepts untagged inputs array per conway.cddl (set<a0> = #6.258([* a0]) / [* a0]),
        // whereas Shelley..Babbage forbid Tag 258 sets on decode per cardano-ledger-binary
        val untaggedConwayMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(txIn1.toDataItem())),
                    CborInteger(1) to CborArray(mutableListOf(postAlonzoOutput)),
                    CborInteger(2) to CborInteger(200_000L),
                ),
            )
        val untaggedBytes = Cbor.encodeToByteArray(untaggedConwayMap)
        assertEquals(1, CardanoTxBody.decodeKeepRaw(untaggedBytes, CardanoEra.BABBAGE).value.inputs.size)
        assertEquals(1, CardanoTxBody.decodeKeepRaw(untaggedBytes, CardanoEra.CONWAY).value.inputs.size)

        val taggedInputsMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborSet.of(listOf(txIn1)).toDataItem { it.toDataItem() },
                    CborInteger(1) to CborArray(mutableListOf(postAlonzoOutput)),
                    CborInteger(2) to CborInteger(200_000L),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(Cbor.encodeToByteArray(taggedInputsMap), CardanoEra.BABBAGE)
        }

        // Conway must reject empty Tag 258 inputs set (`d9010280`)
        val emptyInputsConwayMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to CborArray(mutableListOf(postAlonzoOutput)),
                    CborInteger(2) to CborInteger(200_000L),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(Cbor.encodeToByteArray(emptyInputsConwayMap), CardanoEra.CONWAY)
        }

        // Conway must reject duplicate elements inside Tag 258 inputs set
        val dupInputsConwayMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(txIn1.toDataItem(), txIn1.toDataItem()), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(1) to CborArray(mutableListOf(postAlonzoOutput)),
                    CborInteger(2) to CborInteger(200_000L),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(Cbor.encodeToByteArray(dupInputsConwayMap), CardanoEra.CONWAY)
        }

        // Conway must reject zero treasury_donation (`positive_coin` must be > 0)
        val zeroDonationMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborSet.of(listOf(txIn1)).toDataItem { it.toDataItem() },
                    CborInteger(1) to CborArray(mutableListOf(postAlonzoOutput)),
                    CborInteger(2) to CborInteger(200_000L),
                    CborInteger(22) to CborInteger(0L),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(Cbor.encodeToByteArray(zeroDonationMap), CardanoEra.CONWAY)
        }
    }
}
