package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardanoStreamingKeepRawTest {
    @Test
    fun `selective subtree materialization from 16 KiB pipe preserves historical non-canonical KeepRaw wire slices`(): Unit =
        runBlocking {
            // Construct a multi-MiB synthetic Cardano ledger era stream:
            // Outer indefinite array [_ block_0, block_1, ..., block_39 ] (> 2.5 MiB total)
            // Each block contains a header and an indefinite or Tag-258 transaction body list with
            // non-preferred historical encodings (e.g. 0x18 0x00 for key 0, indefinite maps, Tag 24 inline datum).
            val blockCount = 40
            val expectedTxWireByBlock = HashMap<Int, ByteArray>()
            val expectedInlineDatumByBlock = HashMap<Int, ByteArray>()

            val ledgerStreamBytes =
                ByteArrayOutputStream().apply {
                    write(0x9f) // [_ outer ledger container
                    for (blockIdx in 0 until blockCount) {
                        write(0x83) // [header_slot, tx_bodies, padding_witness_blob]
                        // 1. header_slot (non-preferred 4-byte uint 1a ...)
                        write(
                            byteArrayOf(
                                0x1a,
                                0x00,
                                0x01,
                                ((blockIdx ushr 8) and 0xff).toByte(),
                                (blockIdx and 0xff).toByte(),
                            ),
                        )

                        // 2. tx_body with historical non-canonical wire quirks:
                        // bf (indefinite map)
                        //   18 00 (non-preferred key 0): d9 0102 (Tag 258 set) 9f 82 58 20 <32B txId> 18 <ix> ff
                        //   18 01 (non-preferred key 1): 81 a2 00 58 1d <29B addr> 01 1a 00 0f 42 40
                        //   18 10 (key 16 inline datum Tag 24): d8 18 47 <inner non-preferred CBOR>
                        // ff
                        val innerDatumRaw = byteArrayOf(0x9f.toByte(), 0x18, (blockIdx and 0x17).toByte(), 0x19, 0x00, 0x07, 0xff.toByte())
                        expectedInlineDatumByBlock[blockIdx] = innerDatumRaw

                        val txBytes =
                            ByteArrayOutputStream().apply {
                                write(0xbf) // indefinite map
                                // key 0 (non-preferred 18 00) -> #6.258([_ [txId, non-preferred ix]])
                                write(byteArrayOf(0x18, 0x00, 0xd9.toByte(), 0x01, 0x02, 0x9f.toByte(), 0x82.toByte(), 0x58, 0x20))
                                write(ByteArray(32) { (blockIdx + it).toByte() })
                                write(byteArrayOf(0x18, (blockIdx % 16).toByte(), 0xff.toByte()))
                                // key 1 (non-preferred 18 01) -> outputs
                                write(byteArrayOf(0x18, 0x01, 0x81.toByte(), 0xa2.toByte(), 0x00, 0x58, 0x1d))
                                write(ByteArray(29) { (0x61 + (it % 20)).toByte() })
                                write(byteArrayOf(0x01, 0x1a, 0x00, 0x0f, 0x42, 0x40))
                                // key 16 -> Tag 24 embedded CBOR datum
                                write(byteArrayOf(0x18, 0x10, 0xd8.toByte(), 0x18, (0x40 or innerDatumRaw.size).toByte()))
                                write(innerDatumRaw)
                                write(0xff)
                            }.toByteArray()
                        expectedTxWireByBlock[blockIdx] = txBytes
                        write(txBytes)

                        // 3. Large ~64 KiB auxiliary block payload so every block flushes the 16 KiB pipe 4x!
                        val auxPayload = ByteArray(65_536) { ((blockIdx * 31 + it) and 0xff).toByte() }
                        write(byteArrayOf(0x5a, 0x00, 0x01, 0x00, 0x00))
                        write(auxPayload)
                    }
                    write(0xff) // end outer indefinite array
                }.toByteArray()

            assertTrue(ledgerStreamBytes.size > 2_600_000, "Expected multi-MiB synthetic ledger stream")

            val pipe = CborBytePipe(capacity = CborBytePipe.DEFAULT_CAPACITY) // 16 KiB bounded pipe
            val producer =
                launch(Dispatchers.Default) {
                    var offset = 0
                    while (offset < ledgerStreamBytes.size) {
                        val step = minOf(4_093, ledgerStreamBytes.size - offset) // prime chunk size to straddle boundaries
                        pipe.write(ledgerStreamBytes, offset, step)
                        offset += step
                    }
                    pipe.close()
                }

            val decoderCfg = CardanoEra.BABBAGE.decoderConfig.copy(mapKeyTracking = MapKeyTracking.BOUNDED, maxTrackedMapKeys = 256)
            val parser = CborParser(pipe, decoderCfg)

            assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
            assertTrue(parser.isCurrentIndefinite)

            val capturedKeepRawTxs = ArrayList<Pair<Int, KeepRaw<Int>>>()
            val capturedInlineDatums = ArrayList<Pair<Int, KeepRaw<Long>>>()

            for (blockIdx in 0 until blockCount) {
                assertEquals(CborTokenType.START_ARRAY, parser.nextToken())
                assertEquals(3L, parser.currentLength)

                // Slot scalar
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
                assertEquals((0x10000 + blockIdx).toLong(), parser.longValue)

                // Transaction body map
                assertEquals(CborTokenType.START_MAP, parser.nextToken())
                if (blockIdx % 7 == 0) {
                    // Selectively materialize target transaction while subsequent blocks overwrite the 16 KiB pipe!
                    val txItem = parser.readCurrentDataItem()
                    val keepRawTx =
                        KeepRaw.fromDataItem<Int>(txItem, CardanoEra.BABBAGE) { item ->
                            val m = item as CborMap
                            m.keys.size
                        }
                    capturedKeepRawTxs.add(blockIdx to keepRawTx)

                    val tag24Field = (txItem as CborMap)[CborInteger(16L)]!!
                    val inlineDatumKeepRaw =
                        KeepRaw.decodeEmbeddedTag24<Long>(tag24Field, CardanoEra.BABBAGE) { inner ->
                            val arr = inner as CborArray
                            (arr[0] as CborInteger).value.toLong()
                        }
                    capturedInlineDatums.add(blockIdx to inlineDatumKeepRaw)
                } else {
                    parser.skipChildren()
                }

                // Skip 64 KiB witness/aux byte string in constant memory
                assertEquals(CborTokenType.BYTE_STRING, parser.nextToken())
                parser.skipChildren()

                assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
            }

            assertEquals(CborTokenType.END_ARRAY, parser.nextToken())
            assertNull(parser.nextToken())
            producer.join()

            // Verify every captured KeepRaw slice is byte-for-byte identical to the original wire bytes
            // even after > 2.5 MiB of subsequent blocks wrapped the 16 KiB pipe > 160 times!
            assertEquals(6, capturedKeepRawTxs.size)
            for ((blockIdx, keepRawTx) in capturedKeepRawTxs) {
                assertEquals(3, keepRawTx.value)
                assertContentEquals(expectedTxWireByBlock.getValue(blockIdx), keepRawTx.rawBytes())
                assertContentEquals(
                    expectedTxWireByBlock.getValue(blockIdx),
                    Cbor.encodeToByteArray(keepRawTx.toDataItem(CardanoEra.BABBAGE)),
                )
            }
            for ((blockIdx, datumKeepRaw) in capturedInlineDatums) {
                assertEquals((blockIdx and 0x17).toLong(), datumKeepRaw.value)
                assertContentEquals(expectedInlineDatumByBlock.getValue(blockIdx), datumKeepRaw.rawBytes())
            }
        }

    @Test
    fun `KeepRaw fromDataItem preserves multi-slab tagged wire bytes from 16 KiB pipe and rejects mutated multi-slab subtrees`(): Unit =
        runBlocking {
            // >160 KiB non-canonical tagged map spanning 3 x 64 KiB slabs:
            // #6.258_2( {_ 18 00: <85 KiB Plutus script>, 18 01: <80 KiB datum>, 18 02: [1, 2] } )
            val scriptBytes = ByteArray(85_000) { ((it * 37 + 5) and 0xff).toByte() }
            val datumBytes = ByteArray(80_000) { ((it * 53 + 9) and 0xff).toByte() }
            val multiSlabWire =
                ByteArrayOutputStream().apply {
                    write(byteArrayOf(0xd9.toByte(), 0x01, 0x02, 0xbf.toByte()))
                    write(byteArrayOf(0x18, 0x00, 0x5a, 0x00, 0x01, 0x4c, 0x08))
                    write(scriptBytes)
                    write(byteArrayOf(0x18, 0x01, 0x5a, 0x00, 0x01, 0x38, 0x80.toByte()))
                    write(datumBytes)
                    write(byteArrayOf(0x18, 0x02, 0x82.toByte(), 0x01, 0x02, 0xff.toByte()))
                }.toByteArray()

            suspend fun streamDecode(): CborMap {
                val pipe = CborBytePipe(capacity = CborBytePipe.DEFAULT_CAPACITY)
                val producer =
                    launch(Dispatchers.Default) {
                        var pos = 0
                        while (pos < multiSlabWire.size) {
                            val step = minOf(3_331, multiSlabWire.size - pos)
                            pipe.write(multiSlabWire, pos, step)
                            pos += step
                        }
                        pipe.close()
                    }
                val item = CborParser(pipe, CardanoEra.BABBAGE.decoderConfig).readDataItem() as CborMap
                producer.join()
                return item
            }

            // 1. Unmutated multi-slab item coalesces lazily and preserves exact wire bytes
            val decoded = streamDecode()
            assertEquals(multiSlabWire.size.toULong(), decoded.encodedSize())
            val keepRaw =
                KeepRaw.fromDataItem(decoded, CardanoEra.BABBAGE) { item ->
                    (item as CborMap).size
                }
            assertEquals(3, keepRaw.value)
            assertContentEquals(multiSlabWire, keepRaw.rawBytes())
            val slice = keepRaw.rawSlice
            assertEquals(true, slice.isReadOnly)
            assertEquals(0L, slice.position)
            assertEquals(keepRaw.byteLength, slice.limit)
            kotlin.test.assertFailsWith<UnsupportedOperationException> { slice.put(0x00) }
            assertContentEquals(multiSlabWire, keepRaw.rawBytes())

            // 2. Mutating a child inside an uncoalesced multi-slab item invalidates its raw wire slice
            // and KeepRaw.fromDataItem re-emits updated wire bytes while streaming untouched multi-slab siblings verbatim
            val mutated = streamDecode()
            val nestedArr = mutated[CborInteger(2L)] as CborArray
            nestedArr.add(CborInteger(3L))
            assertNull(Cbor.rawSliceOrNull(mutated))
            assertNull(Cbor.rawBytesOrNull(mutated))
            val mutatedKeepRaw =
                KeepRaw.fromDataItem(mutated, CardanoEra.BABBAGE) { item ->
                    ((item as CborMap)[CborInteger(2L)] as CborArray).size
                }
            assertEquals(3, mutatedKeepRaw.value)
            assertContentEquals(
                Cbor.encodeToByteArray(mutated, CardanoEra.BABBAGE.encoderConfig),
                mutatedKeepRaw.rawBytes(),
            )
        }
}
