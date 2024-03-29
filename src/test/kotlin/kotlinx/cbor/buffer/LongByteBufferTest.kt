package kotlinx.cbor.buffer

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LongByteBufferTest {
    @Test
    fun testPutAndGet() {
        val buffer = LongByteBuffer.allocate(3)
        buffer.put(1)
        buffer.put(-2)
        buffer.put(3)
        assertEquals(3L, buffer.position)
        assertEquals(3L, buffer.limit)
        assertEquals(3L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
        buffer.flip()
        assertEquals(0L, buffer.position)
        assertEquals(3L, buffer.limit)
        assertEquals(3L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(3L, buffer.remaining())
        assertEquals(1, buffer.get())
        assertEquals(-2, buffer.get())
        assertEquals(3, buffer.get())
        assertEquals(3L, buffer.position)
        assertEquals(3L, buffer.limit)
        assertEquals(3L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
    }

    @Test
    fun testPutAndGetShort() {
        val buffer = LongByteBuffer.allocate(6)
        buffer.putShort(1.toShort())
        buffer.putShort((-2).toShort())
        buffer.putShort(3.toShort())
        assertEquals(6L, buffer.position)
        assertEquals(6L, buffer.limit)
        assertEquals(6L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
        buffer.flip()
        assertEquals(0L, buffer.position)
        assertEquals(6L, buffer.limit)
        assertEquals(6L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(6L, buffer.remaining())
        assertEquals(1.toShort(), buffer.getShort())
        assertEquals((-2).toShort(), buffer.getShort())
        assertEquals(3.toShort(), buffer.getShort())
        assertEquals(6L, buffer.position)
        assertEquals(6L, buffer.limit)
        assertEquals(6L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
    }

    @Test
    fun testPutAndGetInt() {
        val buffer = LongByteBuffer.allocate(12)
        buffer.putInt(1)
        buffer.putInt(-2)
        buffer.putInt(3)
        assertEquals(12L, buffer.position)
        assertEquals(12L, buffer.limit)
        assertEquals(12L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
        buffer.flip()
        assertEquals(0L, buffer.position)
        assertEquals(12L, buffer.limit)
        assertEquals(12L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(12L, buffer.remaining())
        assertEquals(1, buffer.getInt())
        assertEquals(-2, buffer.getInt())
        assertEquals(3, buffer.getInt())
        assertEquals(12L, buffer.position)
        assertEquals(12L, buffer.limit)
        assertEquals(12L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
    }

    @Test
    fun testPutAndGetLong() {
        val buffer = LongByteBuffer.allocate(24)
        buffer.putLong(1)
        buffer.putLong(-2)
        buffer.putLong(3)
        assertEquals(24L, buffer.position)
        assertEquals(24L, buffer.limit)
        assertEquals(24L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
        buffer.flip()
        assertEquals(0L, buffer.position)
        assertEquals(24L, buffer.limit)
        assertEquals(24L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(24L, buffer.remaining())
        assertEquals(1, buffer.getLong())
        assertEquals(-2, buffer.getLong())
        assertEquals(3, buffer.getLong())
        assertEquals(24L, buffer.position)
        assertEquals(24L, buffer.limit)
        assertEquals(24L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
    }

    @Test
    fun testPutLongByteBuffer() {
        val buffer = LongByteBuffer.allocate(6)
        buffer.put(1)
        buffer.put(-2)
        buffer.put(3)
        val buffer2 = LongByteBuffer.allocate(6)
        buffer2.put(4)
        buffer2.put(-5)
        buffer2.put(6)
        buffer.put(buffer2.flip())
        assertEquals(6L, buffer.position)
        assertEquals(6L, buffer.limit)
        assertEquals(6L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(0L, buffer.remaining())
        buffer.flip()
        assertEquals(0L, buffer.position)
        assertEquals(6L, buffer.limit)
        assertEquals(6L, buffer.capacity)
        assertEquals(-1L, buffer.mark)
        assertEquals(6L, buffer.remaining())
        assertEquals(1, buffer.get())
        assertEquals(-2, buffer.get())
        assertEquals(3, buffer.get())
        assertEquals(4, buffer.get())
        assertEquals(-5, buffer.get())
        assertEquals(6, buffer.get())
    }

    @Test
    fun testEquality() {
        val buffer = LongByteBuffer.allocate(3)
        buffer.put(1)
        buffer.put(-2)
        buffer.put(3)
        val buffer2 = LongByteBuffer.allocate(3)
        buffer2.put(1)
        buffer2.put(-2)
        buffer2.put(3)
        assertTrue(buffer.contentEquals(buffer2), "Buffers should be equal")
    }
}
