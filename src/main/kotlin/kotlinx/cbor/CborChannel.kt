package kotlinx.cbor

import kotlinx.cbor.ktx.readByte
import kotlinx.cbor.model.AdditionalInfo
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.PositiveInteger
import kotlinx.coroutines.sync.Semaphore
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

class CborChannel(bufferSize: Long) {
//    private val buffer = Buffer()

//    private val pipe = Pipe.open()
//    private val source = pipe.source().apply { configureBlocking(false) }
//    private val sink = pipe.sink().apply { configureBlocking(false) }
//    private val pool = ByteBufferPool(5)

    private val semaphore = Semaphore(1, 1)

    private var readPos = AtomicLong(0L)
    private var writePos = AtomicLong(0L)
    private val buffer: MemorySegment by lazy { Arena.ofAuto().allocate(bufferSize) }

    suspend fun read(tag: CborTag? = null): CborDataItem {
        awaitBytes(1)
        val initialByte = buffer.readByte(readPos.getAndIncrement())
        when (val majorType = CborMajorType.fromByte(initialByte)) {
            CborMajorType.POSITIVE_INTEGER -> {
                val additionalInfo = AdditionalInfo.ofByte(initialByte)
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        return PositiveInteger(initialByte.toULong() and 0x1fuL, tag, buffer.asSlice(readPos.get() - 1, 1))
                    }
                    AdditionalInfo.ONE_BYTE -> {
                        awaitBytes(1)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.get() - 1, 2))
                    }
                    AdditionalInfo.TWO_BYTES -> {
                        awaitBytes(2)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.get() - 1, 3))
                    }
                    AdditionalInfo.FOUR_BYTES -> {
                        awaitBytes(4)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.get() - 1, 5))
                    }
                    AdditionalInfo.EIGHT_BYTES -> {
                        awaitBytes(8)
                        return PositiveInteger(null, tag, buffer.asSlice(readPos.get() - 1, 9))
                    }
                    AdditionalInfo.INDEFINITE -> {
                        throw CborException(
                            "Cbor read failure!",
                            UnsupportedOperationException("Indefinite length not supported for positive integers"),
                        )
                    }
                    AdditionalInfo.RESERVED -> {
                        throw CborException("Cbor read failure!", UnsupportedOperationException("Reserved additional information"))
                    }
                }
            }
            CborMajorType.TAG -> {
                val additionalInfo = AdditionalInfo.ofByte(initialByte)
                when (additionalInfo) {
                    AdditionalInfo.DIRECT -> {
                        val cborTag = CborTag(initialByte.toULong() and 0x1fuL, tag, buffer.asSlice(readPos.get() - 1, 1))
                        return read(cborTag)
                    }
                    AdditionalInfo.ONE_BYTE -> {
                        awaitBytes(1)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.get() - 1, 2))
                        return read(cborTag)
                    }
                    AdditionalInfo.TWO_BYTES -> {
                        awaitBytes(2)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.get() - 1, 3))
                        return read(cborTag)
                    }
                    AdditionalInfo.FOUR_BYTES -> {
                        awaitBytes(4)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.get() - 1, 5))
                        return read(cborTag)
                    }
                    AdditionalInfo.EIGHT_BYTES -> {
                        awaitBytes(8)
                        val cborTag = CborTag(null, tag, buffer.asSlice(readPos.get() - 1, 9))
                        return read(cborTag)
                    }
                    AdditionalInfo.INDEFINITE -> {
                        throw CborException(
                            "Cbor read failure!",
                            UnsupportedOperationException("Indefinite length not supported for tags"),
                        )
                    }
                    AdditionalInfo.RESERVED -> {
                        throw CborException("Cbor read failure!", UnsupportedOperationException("Reserved additional information"))
                    }
                }
            }
            else -> throw UnsupportedOperationException("Unsupported major type: $majorType")
        }
    }

//    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun awaitBytes(n: Long) {
        while (writePos.get() - readPos.get() < n) {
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

    /**
     * Writes the given CBOR data to the channel.
     */
    fun write(cbor: ByteBuffer) {
        val bytesToWrite = cbor.remaining().toLong()
        buffer.asByteBuffer().put(cbor)
        writePos.getAndAdd(bytesToWrite)
        try {
            semaphore.release()
        } catch (_: IllegalStateException) {
        }
    }

//    @Suppress("BlockingMethodInNonBlockingContext")
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun write(dataItem: CborDataItem) {
        when (dataItem) {
            is CborTag -> {
                // ...
            }
            is PositiveInteger -> {
//                buffer.writeByte(0x1a)
//                // Someone was waiting on this data to be written. Notify them.
//                println("1 Someone was waiting on this data to be written. Notify them.")
//                try {
//                    semaphore.release()
//                } catch (_: IllegalStateException) {
//                }
//                delay(1000)
//                buffer.writeByte(0x07)
//                try {
//                    semaphore.release()
//                } catch (_: IllegalStateException) {
//                }
//                delay(1000)
//                buffer.writeByte(0x5b)
//                try {
//                    semaphore.release()
//                } catch (_: IllegalStateException) {
//                }
//                delay(1000)
//                buffer.writeByte(0xcd.toByte())
//                try {
//                    semaphore.release()
//                } catch (_: IllegalStateException) {
//                }
//                delay(1000)
//                buffer.writeByte(0x15)
//                try {
//                    semaphore.release()
//                } catch (_: IllegalStateException) {
//                }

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
