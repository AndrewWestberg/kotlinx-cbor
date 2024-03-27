package kotlinx.cbor.buffer

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.foreign.Arena
import java.nio.ByteBuffer
import java.time.Duration
import kotlin.test.assertEquals

class LongCircularByteBufferTest {
    @Test
    fun testPutAndGet() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(3)
            buffer.putByte(1)
            buffer.putByte(-2)
            buffer.putByte(3)
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(3, buffer.currentSize, "Current size should be 3")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
        }

    @Test
    fun testPutAndGetTimeout() =
        runBlocking {
            val buffer = LongCircularByteBuffer(0, 0, 0, Duration.ofSeconds(1), Arena.ofAuto().allocate(3))
            buffer.putByte(1)
            buffer.putByte(-2)
            buffer.putByte(3)
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(3, buffer.currentSize, "Current size should be 3")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
            val exception =
                assertThrows<TimeoutCancellationException> {
                    buffer.putByte(4)
                }
            assertEquals("Timed out waiting for 1000 ms", exception.message)
        }

    @Test
    fun testPutAndGetNoTimeout() =
        runBlocking {
            val buffer = LongCircularByteBuffer(0, 0, 0, Duration.ofSeconds(1), Arena.ofAuto().allocate(3))
            buffer.putByte(1)
            buffer.putByte(-2)
            buffer.putByte(3)
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(3, buffer.currentSize, "Current size should be 3")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
            val asyncWriter = async { buffer.putByte(4) }
            val asyncReader =
                async {
                    delay(500)
                    buffer.getByte()
                }
            val deferreds = awaitAll(asyncWriter, asyncReader)
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(3, buffer.currentSize, "Current size should be 3")
            assertEquals(1, buffer.readPos, "Read position should be 1")
            assertEquals(1, buffer.writePos, "Write position should be 1")
            assertEquals(1.toByte(), deferreds[1], "Expected 1, got ${deferreds[1]}")
        }

    @Test
    fun testShort() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(6)
            buffer.putShort(1)
            buffer.putShort(-2)
            buffer.putShort(3)
            assertEquals(6, buffer.capacity, "Capacity should be 6")
            assertEquals(6, buffer.currentSize, "Current size should be 6")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
            val short1 = buffer.getShort()
            val short2 = buffer.getShort()
            val short3 = buffer.getShort()
            assertEquals(1.toShort(), short1, "Expected 1, got $short1")
            assertEquals((-2).toShort(), short2, "Expected -2, got $short2")
            assertEquals(3.toShort(), short3, "Expected 3, got $short3")
        }

    @Test
    fun testShortWrapping() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(7)
            buffer.putShort(1)
            buffer.putShort(-2)
            buffer.putShort(3)
            val short1 = buffer.getShort()
            buffer.putShort(4)
            val short2 = buffer.getShort()
            val short3 = buffer.getShort()
            val short4 = buffer.getShort()
            assertEquals(7, buffer.capacity, "Capacity should be 7")
            assertEquals(0, buffer.currentSize, "Current size should be 0")
            assertEquals(1, buffer.readPos, "Read position should be 1")
            assertEquals(1, buffer.writePos, "Write position should be 1")
            assertEquals(1.toShort(), short1, "Expected 1, got $short1")
            assertEquals((-2).toShort(), short2, "Expected -2, got $short2")
            assertEquals(3.toShort(), short3, "Expected 3, got $short3")
            assertEquals(4.toShort(), short4, "Expected 4, got $short4")
        }

    @Test
    fun testInt() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(12)
            buffer.putInt(1)
            buffer.putInt(-2)
            buffer.putInt(3)
            assertEquals(12, buffer.capacity, "Capacity should be 12")
            assertEquals(12, buffer.currentSize, "Current size should be 12")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
            val int1 = buffer.getInt()
            val int2 = buffer.getInt()
            val int3 = buffer.getInt()
            assertEquals(1, int1, "Expected 1, got $int1")
            assertEquals(-2, int2, "Expected -2, got $int2")
            assertEquals(3, int3, "Expected 3, got $int3")
        }

    @Test
    fun testIntWrapping() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(14)
            buffer.putInt(1)
            buffer.putInt(-2)
            buffer.putInt(3)
            val int1 = buffer.getInt()
            buffer.putInt(4)
            val int2 = buffer.getInt()
            val int3 = buffer.getInt()
            val int4 = buffer.getInt()
            assertEquals(14, buffer.capacity, "Capacity should be 14")
            assertEquals(0, buffer.currentSize, "Current size should be 0")
            assertEquals(2, buffer.readPos, "Read position should be 4")
            assertEquals(2, buffer.writePos, "Write position should be 4")
            assertEquals(1, int1, "Expected 1, got $int1")
            assertEquals(-2, int2, "Expected -2, got $int2")
            assertEquals(3, int3, "Expected 3, got $int3")
            assertEquals(4, int4, "Expected 4, got $int4")
        }

    @Test
    fun testLong() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(24)
            buffer.putLong(1)
            buffer.putLong(-2)
            buffer.putLong(3)
            assertEquals(24, buffer.capacity, "Capacity should be 24")
            assertEquals(24, buffer.currentSize, "Current size should be 24")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
            val long1 = buffer.getLong()
            val long2 = buffer.getLong()
            val long3 = buffer.getLong()
            assertEquals(1, long1, "Expected 1, got $long1")
            assertEquals(-2, long2, "Expected -2, got $long2")
            assertEquals(3, long3, "Expected 3, got $long3")
        }

    @Test
    fun testLongWrapping() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(28)
            buffer.putLong(1)
            buffer.putLong(-2)
            buffer.putLong(3)
            val long1 = buffer.getLong()
            buffer.putLong(4)
            val long2 = buffer.getLong()
            val long3 = buffer.getLong()
            val long4 = buffer.getLong()
            assertEquals(28, buffer.capacity, "Capacity should be 28")
            assertEquals(0, buffer.currentSize, "Current size should be 0")
            assertEquals(4, buffer.readPos, "Read position should be 4")
            assertEquals(4, buffer.writePos, "Write position should be 4")
            assertEquals(1, long1, "Expected 1, got $long1")
            assertEquals(-2, long2, "Expected -2, got $long2")
            assertEquals(3, long3, "Expected 3, got $long3")
            assertEquals(4, long4, "Expected 4, got $long4")
        }

    @Test
    fun testClear() =
        runBlocking {
            val buffer = LongCircularByteBuffer.allocate(3)
            buffer.putByte(1)
            buffer.putByte(-2)
            buffer.putByte(3)
            buffer.clear()
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(0, buffer.currentSize, "Current size should be 0")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
        }

    @Test
    fun testPutByteBuffer() =
        runBlocking {
            val srcBuffer = ByteBuffer.wrap(byteArrayOf(1, -2, 3))
            val buffer = LongCircularByteBuffer.allocate(3)
            buffer.put(srcBuffer)
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(3, buffer.currentSize, "Current size should be 3")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
        }

    @Test
    fun testPutByteBufferWrapping() =
        runBlocking {
            val srcBuffer = ByteBuffer.wrap(byteArrayOf(1, -2, 3))
            val buffer = LongCircularByteBuffer.allocate(5)
            buffer.put(srcBuffer)
            val byte1 = buffer.getByte()
            srcBuffer.rewind()
            buffer.put(srcBuffer)
            val byte2 = buffer.getByte()
            val byte3 = buffer.getByte()
            val byte4 = buffer.getByte()
            val byte5 = buffer.getByte()
            val byte6 = buffer.getByte()
            assertEquals(5, buffer.capacity, "Capacity should be 5")
            assertEquals(0, buffer.currentSize, "Current size should be 0")
            assertEquals(1, buffer.readPos, "Read position should be 2")
            assertEquals(1, buffer.writePos, "Write position should be 2")
            assertEquals(1.toByte(), byte1, "Expected 1, got $byte1")
            assertEquals((-2).toByte(), byte2, "Expected -2, got $byte2")
            assertEquals(3.toByte(), byte3, "Expected 3, got $byte3")
            assertEquals(1.toByte(), byte4, "Expected 1, got $byte4")
            assertEquals((-2).toByte(), byte5, "Expected -2, got $byte5")
            assertEquals(3.toByte(), byte6, "Expected 3, got $byte6")
        }

    @Test
    fun testPutLongByteBuffer() =
        runBlocking {
            val srcBuffer = LongByteBuffer.wrap(byteArrayOf(1, -2, 3))
            val buffer = LongCircularByteBuffer.allocate(3)
            buffer.put(srcBuffer)
            assertEquals(3, buffer.capacity, "Capacity should be 3")
            assertEquals(3, buffer.currentSize, "Current size should be 3")
            assertEquals(0, buffer.readPos, "Read position should be 0")
            assertEquals(0, buffer.writePos, "Write position should be 0")
        }

    @Test
    fun testPutLongByteBufferWrapping() =
        runBlocking {
            val srcBuffer = LongByteBuffer.wrap(byteArrayOf(1, -2, 3))
            val buffer = LongCircularByteBuffer.allocate(5)
            buffer.put(srcBuffer)
            val byte1 = buffer.getByte()
            srcBuffer.rewind()
            buffer.put(srcBuffer)
            val byte2 = buffer.getByte()
            val byte3 = buffer.getByte()
            val byte4 = buffer.getByte()
            val byte5 = buffer.getByte()
            val byte6 = buffer.getByte()
            assertEquals(5, buffer.capacity, "Capacity should be 5")
            assertEquals(0, buffer.currentSize, "Current size should be 0")
            assertEquals(1, buffer.readPos, "Read position should be 2")
            assertEquals(1, buffer.writePos, "Write position should be 2")
            assertEquals(1.toByte(), byte1, "Expected 1, got $byte1")
            assertEquals((-2).toByte(), byte2, "Expected -2, got $byte2")
            assertEquals(3.toByte(), byte3, "Expected 3, got $byte3")
            assertEquals(1.toByte(), byte4, "Expected 1, got $byte4")
            assertEquals((-2).toByte(), byte5, "Expected -2, got $byte5")
            assertEquals(3.toByte(), byte6, "Expected 3, got $byte6")
        }
}
