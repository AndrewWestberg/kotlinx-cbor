package technology.westberg.kotlinx.cbor.buffer

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.test.assertEquals

class LongCircularByteBufferTest {
    private fun assertRingState(
        buffer: LongCircularByteBuffer,
        capacity: Long,
        currentSize: Long,
        readPos: Long,
        writePos: Long,
    ) {
        assertEquals(capacity, buffer.capacity, "Capacity should be $capacity")
        assertEquals(currentSize, buffer.currentSize, "Current size should be $currentSize")
        assertEquals(readPos, buffer.readPos, "Read position should be $readPos")
        assertEquals(writePos, buffer.writePos, "Write position should be $writePos")
    }

    private suspend fun <T> assertPrimitiveTriple(
        capacity: Long,
        values: Triple<T, T, T>,
        put: suspend LongCircularByteBuffer.(T) -> Unit,
        get: suspend LongCircularByteBuffer.() -> T,
    ) {
        val buffer = LongCircularByteBuffer.allocate(capacity)
        buffer.put(values.first)
        buffer.put(values.second)
        buffer.put(values.third)
        assertRingState(buffer, capacity = capacity, currentSize = capacity, readPos = 0L, writePos = 0L)
        assertEquals(values.first, buffer.get())
        assertEquals(values.second, buffer.get())
        assertEquals(values.third, buffer.get())
    }

    private suspend fun <T> assertPrimitiveWrapping(
        capacity: Long,
        finalCursor: Long,
        values: List<T>,
        put: suspend LongCircularByteBuffer.(T) -> Unit,
        get: suspend LongCircularByteBuffer.() -> T,
    ) {
        val buffer = LongCircularByteBuffer.allocate(capacity)
        buffer.put(values[0])
        buffer.put(values[1])
        buffer.put(values[2])
        assertEquals(values[0], buffer.get())
        buffer.put(values[3])
        val tail = listOf(buffer.get(), buffer.get(), buffer.get())
        assertRingState(buffer, capacity = capacity, currentSize = 0L, readPos = finalCursor, writePos = finalCursor)
        assertEquals(values.subList(1, 4), tail)
    }

    private suspend fun assertBulkSourcePut(putSlice: suspend (LongCircularByteBuffer) -> Unit) {
        val buffer = LongCircularByteBuffer.allocate(3)
        putSlice(buffer)
        assertRingState(buffer, capacity = 3L, currentSize = 3L, readPos = 0L, writePos = 0L)
    }

    private suspend fun assertBulkSourceWrapping(putSlice: suspend (LongCircularByteBuffer) -> Unit) {
        val buffer = LongCircularByteBuffer.allocate(5)
        putSlice(buffer)
        val first = buffer.getByte()
        putSlice(buffer)
        val rest = List(5) { buffer.getByte() }
        assertRingState(buffer, capacity = 5L, currentSize = 0L, readPos = 1L, writePos = 1L)
        assertEquals(listOf<Byte>(1, -2, 3, 1, -2, 3), listOf(first) + rest)
    }

    @Test
    fun testPutAndGet(): Unit =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(3)
            buffer.putByte(1)
            buffer.putByte(-2)
            buffer.putByte(3)
            assertRingState(buffer, capacity = 3L, currentSize = 3L, readPos = 0L, writePos = 0L)
        }

    @Test
    fun testShort(): Unit =
        runBlocking {
            assertPrimitiveTriple(
                capacity = 6L,
                values = Triple(1.toShort(), (-2).toShort(), 3.toShort()),
                put = { putShort(it) },
                get = { getShort() },
            )
        }

    @Test
    fun testShortWrapping(): Unit =
        runBlocking {
            assertPrimitiveWrapping(
                capacity = 7L,
                finalCursor = 1L,
                values = listOf(1.toShort(), (-2).toShort(), 3.toShort(), 4.toShort()),
                put = { putShort(it) },
                get = { getShort() },
            )
        }

    @Test
    fun testInt(): Unit =
        runBlocking {
            assertPrimitiveTriple(
                capacity = 12L,
                values = Triple(1, -2, 3),
                put = { putInt(it) },
                get = { getInt() },
            )
        }

    @Test
    fun testIntWrapping(): Unit =
        runBlocking {
            assertPrimitiveWrapping(
                capacity = 14L,
                finalCursor = 2L,
                values = listOf(1, -2, 3, 4),
                put = { putInt(it) },
                get = { getInt() },
            )
        }

    @Test
    fun testLong(): Unit =
        runBlocking {
            assertPrimitiveTriple(
                capacity = 24L,
                values = Triple(1L, -2L, 3L),
                put = { putLong(it) },
                get = { getLong() },
            )
        }

    @Test
    fun testLongWrapping(): Unit =
        runBlocking {
            assertPrimitiveWrapping(
                capacity = 28L,
                finalCursor = 4L,
                values = listOf(1L, -2L, 3L, 4L),
                put = { putLong(it) },
                get = { getLong() },
            )
        }

    @Test
    fun testClear(): Unit =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(3)
            buffer.putByte(1)
            buffer.putByte(-2)
            buffer.putByte(3)
            buffer.clear()
            assertRingState(buffer, capacity = 3L, currentSize = 0L, readPos = 0L, writePos = 0L)
        }

    @Test
    fun testPutByteBuffer(): Unit =
        runBlocking {
            assertBulkSourcePut { it.put(ByteBuffer.wrap(byteArrayOf(1, -2, 3))) }
        }

    @Test
    fun testPutByteBufferWrapping(): Unit =
        runBlocking {
            val srcBuffer = ByteBuffer.wrap(byteArrayOf(1, -2, 3))
            assertBulkSourceWrapping {
                srcBuffer.rewind()
                it.put(srcBuffer)
            }
        }

    @Test
    fun testPutLongByteBuffer(): Unit =
        runBlocking {
            assertBulkSourcePut { it.put(LongByteBuffer.wrap(byteArrayOf(1, -2, 3))) }
        }

    @Test
    fun testPutLongByteBufferWrapping(): Unit =
        runBlocking {
            val srcBuffer = LongByteBuffer.wrap(byteArrayOf(1, -2, 3))
            assertBulkSourceWrapping {
                srcBuffer.rewind()
                it.put(srcBuffer)
            }
        }

    @Test
    fun retainedSlicesAndWrappedUnreadDataSurviveReuse(): Unit =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(8)
            repeat(6) { buffer.putByte(it.toByte()) }
            buffer.readSkip(2)
            val published = buffer.asSlice(2, 2)
            buffer.readSkip(4)
            for (value in 6..10) buffer.putByte(value.toByte())
            for (value in 6..10) assertEquals(value.toByte(), buffer.getByte())
            assertEquals(2.toByte(), published.get(java.lang.foreign.ValueLayout.JAVA_BYTE, 0))
            assertEquals(3.toByte(), published.get(java.lang.foreign.ValueLayout.JAVA_BYTE, 1))
        }
}
