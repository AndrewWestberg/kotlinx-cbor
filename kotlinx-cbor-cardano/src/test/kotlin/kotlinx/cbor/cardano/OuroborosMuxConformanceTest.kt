package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import kotlinx.cbor.cardano.ouroboros.*
import kotlinx.cbor.model.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class OuroborosMuxConformanceTest {
    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes))

    @Test
    fun `OuroborosMuxHeader encodes and decodes 8-byte big-endian initiator and responder headers`() {
        val initHeader =
            OuroborosMuxHeader(
                transmissionTimeMicros = 0xfedcba98L,
                miniProtocolId = OuroborosMiniProtocol.N2N_CHAIN_SYNC,
                isResponder = false,
                payloadLength = 1024,
            )
        val encodedInit = initHeader.toByteArray()
        assertEquals(8, encodedInit.size)
        assertEquals("fedcba9800020400", encodedInit.toHexString())
        assertEquals(initHeader, OuroborosMuxHeader.decode(encodedInit))

        val respHeader =
            OuroborosMuxHeader(
                transmissionTimeMicros = 123_456L,
                miniProtocolId = OuroborosMiniProtocol.N2N_BLOCK_FETCH,
                isResponder = true,
                payloadLength = 65535,
            )
        val encodedResp = respHeader.toByteArray()
        assertEquals("0001e2408003ffff", encodedResp.toHexString())
        assertEquals(respHeader, OuroborosMuxHeader.decode(encodedResp))

        assertFailsWith<IllegalArgumentException> {
            OuroborosMuxHeader(0L, 0x8000, false, 10)
        }
        assertFailsWith<CborException> {
            OuroborosMuxHeader.decode(byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun `N2N Handshake pipelined ChainSync CBOR sequences and fragmented BlockFetch interleaved with KeepAlive demux cleanly`() {
        val demuxer = OuroborosMuxDemuxer(CardanoEra.CONWAY)

        // 1. Handshake (protocol 0): MsgProposeVersions [0, {13: [764824073, false, 0, false]}]
        val proposeVersions =
            CborArray(
                mutableListOf(
                    CborInteger(0),
                    CborMap(
                        linkedMapOf<CborDataItem, CborDataItem>(
                            CborInteger(13) to
                                CborArray(
                                    mutableListOf(
                                        CborInteger(764824073L),
                                        CborSimpleValue.FALSE,
                                        CborInteger(0),
                                        CborSimpleValue.FALSE,
                                    ),
                                ),
                        ),
                    ),
                ),
            )
        val proposeBytes = Cbor.encodeToByteArray(proposeVersions)
        val proposeFrame =
            OuroborosMuxSegment(
                OuroborosMuxHeader(1000L, OuroborosMiniProtocol.HANDSHAKE, isResponder = false, proposeBytes.size),
                proposeBytes,
            ).toWireBytes()

        // Responder MsgAcceptVersion [1, 13, [764824073, false, 0, false]]
        val acceptVersion =
            CborArray(
                mutableListOf(
                    CborInteger(1),
                    CborInteger(13),
                    CborArray(
                        mutableListOf(
                            CborInteger(764824073L),
                            CborSimpleValue.FALSE,
                            CborInteger(0),
                            CborSimpleValue.FALSE,
                        ),
                    ),
                ),
            )
        val acceptBytes = Cbor.encodeToByteArray(acceptVersion)
        val acceptFrame =
            OuroborosMuxSegment(
                OuroborosMuxHeader(1200L, OuroborosMiniProtocol.HANDSHAKE, isResponder = true, acceptBytes.size),
                acceptBytes,
            ).toWireBytes()

        val handshakeInitMsgs = demuxer.feedWireBytes(proposeFrame)
        val handshakeRespMsgs = demuxer.feedWireBytes(acceptFrame)
        assertEquals(1, handshakeInitMsgs.size)
        assertFalse(handshakeInitMsgs.single().isResponder)
        assertEquals(proposeVersions, handshakeInitMsgs.single().payload.value)
        assertEquals(1, handshakeRespMsgs.size)
        assertTrue(handshakeRespMsgs.single().isResponder)
        assertEquals(acceptVersion, handshakeRespMsgs.single().payload.value)

        // 2. ChainSync N2N (protocol 2): Coalesced pipelined CBOR sequence of 3 MsgRequestNext (`8100 8100 8100`) in ONE mux segment!
        val msgRequestNextBytes = "810081008100".hexToByteArray()
        val pipelinedChainSyncSegment =
            OuroborosMuxSegment(
                OuroborosMuxHeader(2000L, OuroborosMiniProtocol.N2N_CHAIN_SYNC, isResponder = false, msgRequestNextBytes.size),
                msgRequestNextBytes,
            )
        val requestNextMessages = demuxer.feedSegment(pipelinedChainSyncSegment)
        assertEquals(3, requestNextMessages.size)
        assertTrue(requestNextMessages.all { (it.payload.value as CborArray)[0] == CborInteger(0) })

        // Responder coalesces MsgAwaitReply `[1]` + MsgRollForward `[2, [6, #6.24(conway_header)], [point, blockNo]]`
        val vrfResult = CborArray(mutableListOf(cborBytes(ByteArray(64) { 1 }), cborBytes(ByteArray(80) { 2 })))
        val opCert = CborArray(mutableListOf(cborBytes(ByteArray(32) { 3 }), CborInteger(1), CborInteger(100), cborBytes(ByteArray(64) { 4 })))
        val conwayHeaderBytes =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborArray(
                            mutableListOf(
                                CborInteger(11_200_000L),
                                CborInteger(138_000_000L),
                                cborBytes(ByteArray(32) { 5 }),
                                cborBytes(ByteArray(32) { 6 }),
                                cborBytes(ByteArray(32) { 7 }),
                                vrfResult,
                                CborInteger(8192),
                                cborBytes(ByteArray(32) { 8 }),
                                opCert,
                                CborArray(mutableListOf(CborInteger(10), CborInteger(0))),
                            ),
                        ),
                        cborBytes(ByteArray(448) { 9 }),
                    ),
                ),
            )
        val headerEnvelopeItem = CborArray(mutableListOf(CborInteger(6), KeepRaw.encodeTag24(conwayHeaderBytes)))
        val tipItem =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(CborInteger(138_000_000L), cborBytes(ByteArray(32) { 0xaa.toByte() }))),
                    CborInteger(11_200_000L),
                ),
            )
        val msgAwaitReply = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(1))))
        val msgRollForward = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(2), headerEnvelopeItem, tipItem)))
        val coalescedRespPayload = msgAwaitReply + msgRollForward
        val chainSyncRespMsgs =
            demuxer.feedSegment(
                OuroborosMuxSegment(
                    OuroborosMuxHeader(2500L, OuroborosMiniProtocol.N2N_CHAIN_SYNC, isResponder = true, coalescedRespPayload.size),
                    coalescedRespPayload,
                ),
            )
        assertEquals(2, chainSyncRespMsgs.size)
        assertEquals(CborInteger(1), (chainSyncRespMsgs[0].payload.value as CborArray)[0])
        val rollForwardArr = chainSyncRespMsgs[1].payload.value as CborArray
        assertEquals(CborInteger(2), rollForwardArr[0])
        val parsedEnvelope = MultiEraHeaderEnvelope.fromDataItem(rollForwardArr[1])
        assertEquals(CardanoEra.CONWAY, parsedEnvelope.era)
        assertContentEquals(conwayHeaderBytes, parsedEnvelope.header.rawBytes())

        // 3. BlockFetch (protocol 3): MsgStartBatch `[2]` + large MsgBlock `[4, #6.24(block_bytes)]` + MsgBatchDone `[5]`
        // fragmented across 3 mux segments via encodeSequence AND interleaved mid-flight with KeepAlive (protocol 8)!
        val simulatedBlockBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(6), cborBytes(ByteArray(1500) { (it % 251).toByte() }))))
        val blockFetchSegments =
            OuroborosMuxDemuxer.encodeSequence(
                miniProtocolId = OuroborosMiniProtocol.N2N_BLOCK_FETCH,
                isResponder = true,
                messages =
                    listOf(
                        CborArray(mutableListOf(CborInteger(2))),
                        CborArray(mutableListOf(CborInteger(4), KeepRaw.encodeTag24(simulatedBlockBytes))),
                        CborArray(mutableListOf(CborInteger(5))),
                    ),
                era = CardanoEra.CONWAY,
                transmissionTimeMicros = 3000L,
                maxSegmentPayloadBytes = 600,
            )
        assertEquals(3, blockFetchSegments.size)

        // Feed segment 0: MsgStartBatch completes immediately, while MsgBlock remains buffered!
        val out1 = demuxer.feedSegment(blockFetchSegments[0])
        assertEquals(1, out1.size)
        assertEquals(CborInteger(2), (out1[0].payload.value as CborArray)[0])
        assertTrue(demuxer.bufferedBytes(OuroborosMiniProtocol.N2N_BLOCK_FETCH, isResponder = true) > 0)
        assertFailsWith<CborException> { demuxer.finish() }

        // Interleave KeepAlive [0, 42] while BlockFetch is half-received!
        val keepAlivePing = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(0), CborInteger(42))))
        val kaOut =
            demuxer.feedSegment(
                OuroborosMuxSegment(
                    OuroborosMuxHeader(3100L, OuroborosMiniProtocol.N2N_KEEP_ALIVE, isResponder = false, keepAlivePing.size),
                    keepAlivePing,
                ),
            )
        assertEquals(1, kaOut.size)
        assertEquals(OuroborosMiniProtocol.N2N_KEEP_ALIVE, kaOut[0].miniProtocolId)
        assertEquals(CborInteger(42), (kaOut[0].payload.value as CborArray)[1])

        // Feed segment 1: still mid-MsgBlock, so 0 complete messages emitted
        val out2 = demuxer.feedSegment(blockFetchSegments[1])
        assertTrue(out2.isEmpty())
        assertTrue(demuxer.bufferedBytes(OuroborosMiniProtocol.N2N_BLOCK_FETCH, isResponder = true) > 0)

        // Feed segment 2: completes MsgBlock AND MsgBatchDone!
        val out3 = demuxer.feedSegment(blockFetchSegments[2])
        assertEquals(2, out3.size)
        val decodedMsgBlock = out3[0].payload.value as CborArray
        assertEquals(CborInteger(4), decodedMsgBlock[0])
        val rawBlockKeepRaw = KeepRaw.decodeEmbeddedTag24(decodedMsgBlock[1], CardanoEra.CONWAY) { it as CborArray }
        assertContentEquals(simulatedBlockBytes, rawBlockKeepRaw.rawBytes())
        assertEquals(CborInteger(5), (out3[1].payload.value as CborArray)[0])
        assertEquals(0, demuxer.bufferedBytes(OuroborosMiniProtocol.N2N_BLOCK_FETCH, isResponder = true))
        demuxer.finish()
    }

    @Test
    fun `N2C LocalTxSubmission and LocalStateQuery multiplexed streams decode cleanly`() {
        val demuxer = OuroborosMuxDemuxer(CardanoEra.CONWAY)

        // N2C LocalTxSubmission (protocol 6): MsgSubmitTx [0, [6, #6.24(tx_bytes)]] -> MsgAcceptTx [1]
        val txBytes = Cbor.encodeToByteArray(CborMap(linkedMapOf<CborDataItem, CborDataItem>(CborInteger(2) to CborInteger(175_000L))))
        val submitTx =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborInteger(0),
                        CborArray(mutableListOf(CborInteger(6), KeepRaw.encodeTag24(txBytes))),
                    ),
                ),
            )
        val acceptTx = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(1))))

        // N2C LocalStateQuery (protocol 7): MsgAcquireVolatileTip [8] -> MsgAcquired [1] -> MsgQuery [3, [0, [6, [0]]]]
        val acquireVolatile = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(8))))
        val acquired = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(1))))
        val queryCurrentEpoch =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborInteger(3),
                        CborArray(mutableListOf(CborInteger(0), CborArray(mutableListOf(CborInteger(6), CborArray(mutableListOf(CborInteger(0))))))),
                    ),
                ),
            )
        val queryResult = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(4), CborInteger(515L))))

        val muxWireStream =
            OuroborosMuxSegment(OuroborosMuxHeader(10L, OuroborosMiniProtocol.N2C_LOCAL_TX_SUBMISSION, false, submitTx.size), submitTx).toWireBytes() +
                OuroborosMuxSegment(OuroborosMuxHeader(20L, OuroborosMiniProtocol.N2C_LOCAL_STATE_QUERY, false, acquireVolatile.size), acquireVolatile).toWireBytes() +
                OuroborosMuxSegment(OuroborosMuxHeader(30L, OuroborosMiniProtocol.N2C_LOCAL_TX_SUBMISSION, true, acceptTx.size), acceptTx).toWireBytes() +
                OuroborosMuxSegment(
                    OuroborosMuxHeader(40L, OuroborosMiniProtocol.N2C_LOCAL_STATE_QUERY, true, acquired.size + queryResult.size),
                    acquired + queryResult,
                ).toWireBytes() +
                OuroborosMuxSegment(OuroborosMuxHeader(50L, OuroborosMiniProtocol.N2C_LOCAL_STATE_QUERY, false, queryCurrentEpoch.size), queryCurrentEpoch).toWireBytes()

        val decodedMessages = demuxer.feedWireBytes(muxWireStream)
        assertEquals(6, decodedMessages.size)
        assertEquals(OuroborosMiniProtocol.N2C_LOCAL_TX_SUBMISSION, decodedMessages[0].miniProtocolId)
        assertEquals(OuroborosMiniProtocol.N2C_LOCAL_STATE_QUERY, decodedMessages[1].miniProtocolId)
        assertEquals(CborInteger(515L), (decodedMessages[4].payload.value as CborArray)[1])
        demuxer.finish()
    }
}
