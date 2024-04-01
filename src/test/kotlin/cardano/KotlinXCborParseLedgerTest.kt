package cardano

import com.google.common.truth.Truth.assertThat
import kotlinx.cbor.CborChannel
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

class KotlinXCborParseLedgerTest {
//    @BeforeEach
//    fun beforeEach() {
//        val root: Logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
//        root.level = Level.INFO
//    }

    @Test
    fun `test parse ledger guild`() =
        runBlocking {
            val channel = CborChannel(1_073_741_824L)
            val writerAsync =
                async {
                    RandomAccessFile(
                        "/home/westbam/Development/kotlinx-cbor/src/test/resources/guild.cbor",
                        "r"
                    ).channel.use { fileChannel ->
                        val buffer = fileChannel.map(FileChannel.MapMode.READ_ONLY, 0, fileChannel.size())
                        channel.write(buffer)
                    }
                }
            val readerAsync =
                async {
                    channel.read()
                }
            val deferreds = awaitAll(readerAsync, writerAsync)
            assertThat(deferreds.size).isEqualTo(2)
            assertThat(deferreds[0]).isInstanceOf(CborArray::class.java)
            val ledger = deferreds[0] as CborArray

//            ledger.forEach {
//                println(it)
//            }

            assertThat(ledger.size).isEqualTo(2)
            assertThat(ledger[0]).isInstanceOf(CborInteger::class.java)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(4.toBigInteger())
            assertThat(ledger[1]).isInstanceOf(CborArray::class.java)
            val internalLedgerCborByteString = (ledger[1] as CborArray)[0] as CborByteString
            assertThat(internalLedgerCborByteString.chunked).isFalse()
            assertThat(internalLedgerCborByteString.longByteBuffer.remaining()).isEqualTo(59_304_292L)

            val writer2Async =
                async {
                    println("writing internal ledger: ${internalLedgerCborByteString.longByteBuffer}")
                    channel.write(internalLedgerCborByteString.longByteBuffer)
                    println("done writing internal ledger")
                }
            val readerAsync2 =
                async {
                    val start = System.currentTimeMillis()
                    val item = channel.read()
                    println("reading internal ledger took ${System.currentTimeMillis() - start} ms")
                    item
                }
            val deferreds2 = awaitAll(readerAsync2, writer2Async)
            assertThat(deferreds2.size).isEqualTo(2)
            assertThat(deferreds2[0]).isInstanceOf(CborArray::class.java)
//            val internalLedger = deferreds2[0] as CborArray
//            internalLedger.forEach {
//                println(it)
//            }
        }

    @Test
    fun `test parse ledger preprod`() =
        runBlocking {
            val channel = CborChannel(291014596L)
            val writerAsync =
                async {
                    RandomAccessFile(
                        "/home/westbam/Development/kotlinx-cbor/src/test/resources/preprod.cbor",
                        "r"
                    ).channel.use { fileChannel ->
                        // 1mb buffer
                        val buffer = ByteBuffer.allocate(1048576)
                        println("writing file")
                        while (fileChannel.read(buffer) != -1) {
                            buffer.flip()
                            channel.write(buffer)
                            buffer.clear()
                        }
                        println("done writing file")
                    }
                }
            val readerAsync =
                async {
                    val start = System.currentTimeMillis()
                    val value = channel.read()
                    println("reading ledger took ${System.currentTimeMillis() - start} ms")
                    value
                }
            val deferreds = awaitAll(readerAsync, writerAsync)
            assertThat(deferreds.size).isEqualTo(2)
            assertThat(deferreds[0]).isInstanceOf(CborArray::class.java)
            val ledger = deferreds[0] as CborArray

            assertThat(ledger.size).isEqualTo(7)
            assertThat(ledger[0]).isInstanceOf(CborInteger::class.java)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(133.toBigInteger())
//            assertThat(ledger[1]).isInstanceOf(CborMap::class.java)
//            assertThat(ledger[2]).isInstanceOf(CborMap::class.java)
//            assertThat(ledger[3]).isInstanceOf(CborMap::class.java)
//            assertThat(ledger[4]).isInstanceOf(CborArray::class.java)
//            assertThat(ledger[5]).isInstanceOf(CborMap::class.java)
//            assertThat(ledger[6]).isInstanceOf(CborArray::class.java)
//
//            val internalLedgerCborByteString = (ledger[1] as CborArray)[0] as CborByteString
//            assertThat(internalLedgerCborByteString.chunked).isFalse()
//            assertThat(internalLedgerCborByteString.longByteBuffer.remaining()).isEqualTo(59_304_292L)
//
//            val writer2Async =
//                async {
//                    println("writing internal ledger: ${internalLedgerCborByteString.longByteBuffer}")
//                    channel.write(internalLedgerCborByteString.longByteBuffer)
//                    println("done writing internal ledger")
//                }
//            val readerAsync2 =
//                async {
//                    val start = System.currentTimeMillis()
//                    val item = channel.read()
//                    println("reading internal ledger took ${System.currentTimeMillis() - start} ms")
//                    item
//                }
//            val deferreds2 = awaitAll(readerAsync2, writer2Async)
//            assertThat(deferreds2.size).isEqualTo(2)
//            assertThat(deferreds2[0]).isInstanceOf(CborArray::class.java)
        }

    @Test
    fun `test parse ledger mainnet`() =
        runBlocking {
            // 2 ^ 32 = 4294967296
            val channel = CborChannel(4294967296L)
            val writerAsync =
                async {
                    RandomAccessFile(
                        "/home/westbam/Development/kotlinx-cbor/src/test/resources/mainnet.cbor",
                        "r"
                    ).channel.use { fileChannel ->
                        // 1mb buffer
                        val buffer = ByteBuffer.allocateDirect(1048576)
                        println("writing file")
                        while (fileChannel.read(buffer) != -1) {
                            buffer.flip()
                            channel.write(buffer)
                            buffer.clear()
                        }
                        println("done writing file")
                    }
                }
            val readerAsync =
                async {
                    channel.read()
                }
            val deferreds = awaitAll(readerAsync, writerAsync)
            assertThat(deferreds.size).isEqualTo(2)
            assertThat(deferreds[0]).isInstanceOf(CborArray::class.java)
            val ledger = deferreds[0] as CborArray

            assertThat(ledger.size).isEqualTo(2)
            assertThat(ledger[0]).isInstanceOf(CborInteger::class.java)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(4.toBigInteger())
            assertThat(ledger[1]).isInstanceOf(CborArray::class.java)
            val internalLedgerCborByteString = (ledger[1] as CborArray)[0] as CborByteString
            assertThat(internalLedgerCborByteString.chunked).isFalse()
            assertThat(internalLedgerCborByteString.longByteBuffer.remaining()).isEqualTo(59_304_292L)

            val writer2Async =
                async {
                    println("writing internal ledger: ${internalLedgerCborByteString.longByteBuffer}")
                    channel.write(internalLedgerCborByteString.longByteBuffer)
                    println("done writing internal ledger")
                }
            val readerAsync2 =
                async {
                    val start = System.currentTimeMillis()
                    val item = channel.read()
                    println("reading internal ledger took ${System.currentTimeMillis() - start} ms")
                    item
                }
            val deferreds2 = awaitAll(readerAsync2, writer2Async)
            assertThat(deferreds2.size).isEqualTo(2)
            assertThat(deferreds2[0]).isInstanceOf(CborArray::class.java)
        }
}
