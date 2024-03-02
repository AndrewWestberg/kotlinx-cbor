package kotlinx.cbor

import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.PositiveInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.io.Buffer

class CborChannel {
    private val buffer = Buffer()

//    private val pipe = Pipe.open()
//    private val source = pipe.source().apply { configureBlocking(false) }
//    private val sink = pipe.sink().apply { configureBlocking(false) }
    private val semaphore = Semaphore(1, 1)
//    private val pool = ByteBufferPool(5)

    suspend fun read(): CborDataItem {
        awaitBytes(1)
        val majorType = buffer.readByte()
        require(majorType == 0x1a.toByte()) { "Expected major type 0x1a, but got $majorType" }
        awaitBytes(4)
        val additionalInfo = buffer.readByte()
        require(additionalInfo == 0x07.toByte()) { "Expected additional info 0x07, but got $additionalInfo" }
        val data1 = buffer.readByte()
        require(data1 == 0x5b.toByte()) { "Expected 0x5b, but got $data1" }
        val data2 = buffer.readByte()
        require(data2 == 0xcd.toByte()) { "Expected 0xcd, but got $data2" }
        val data3 = buffer.readByte()
        require(data3 == 0x15.toByte()) { "Expected 0x15, but got $data3" }
        return PositiveInteger(123456789uL)
    }

//    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun awaitBytes(n: Long) {
        while (!buffer.peek().request(n)) {
            // Not enough bytes available to read. Wait for more.
            println("Not enough bytes available to read ($n). Wait for more.")
            semaphore.acquire()
        }

// //        val memorySegment: MemorySegment = Arena.ofAuto().allocate(n)
// //        val buffer: ByteBuffer = memorySegment.asByteBuffer()
//        val buffer = ByteBuffer.allocate(n)
//        var bytesRead = source.read(buffer)
//        while (bytesRead < n) {
//            // Not enough bytes available to read. Wait for more.
//            semaphore.acquire()
//            bytesRead += source.read(buffer)
//        }
//        buffer.flip()
//        return buffer
    }

//    @Suppress("BlockingMethodInNonBlockingContext")
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun write(dataItem: CborDataItem) {
        when (dataItem) {
            is CborTag -> {
                // ...
            }
            is PositiveInteger -> {
                buffer.writeByte(0x1a)
                // Someone was waiting on this data to be written. Notify them.
                println("1 Someone was waiting on this data to be written. Notify them.")
                try {
                    semaphore.release()
                } catch (_: IllegalStateException) {
                }
                delay(1000)
                buffer.writeByte(0x07)
                try {
                    semaphore.release()
                } catch (_: IllegalStateException) {
                }
                delay(1000)
                buffer.writeByte(0x5b)
                try {
                    semaphore.release()
                } catch (_: IllegalStateException) {
                }
                delay(1000)
                buffer.writeByte(0xcd.toByte())
                try {
                    semaphore.release()
                } catch (_: IllegalStateException) {
                }
                delay(1000)
                buffer.writeByte(0x15)
                try {
                    semaphore.release()
                } catch (_: IllegalStateException) {
                }

// //                val memorySegment: MemorySegment = Arena.ofAuto().allocate(5)
// //                val buffer: ByteBuffer = memorySegment.asByteBuffer()
// //                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, 0, 0x1a.toByte())
// //                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, 1, 0x07.toByte())
// //                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, 2, 0x5b.toByte())
// //                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, 3, 0xcd.toByte())
// //                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, 4, 0x15.toByte())
//                val buffer = ByteBuffer.allocate(5)
//                buffer.put("1a075bcd15".hexToByteArray())
//                buffer.flip()
//                while (buffer.hasRemaining()) {
//                    sink.write(buffer)
//                }
            }
//            is NegativeInteger -> {
//                // ...
//            }
//            is ByteString -> {
//                // ...
//            }
//            is TextString -> {
//                // ...
//            }
//            is Array -> {
//                // ...
//            }
//            is Map -> {
//                // ...
//            }
//            is SimpleValue -> {
//                // ...
//            }
//            is Float32 -> {
//                // ...
//            }
//            is Float64 -> {
//                // ...
//            }
//            is Break -> {
//                // ...
//            }
        }
        if (semaphore.availablePermits == 0) {
            // Someone was waiting on this data to be written. Notify them.
            semaphore.release()
        }
    }
}
