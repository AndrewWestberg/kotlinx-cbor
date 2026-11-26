package kotlinx.cbor.buffer

import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.nio.charset.CharacterCodingException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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
        assertEquals(buffer, buffer2, "Buffers should be equal")
    }

    @Test
    fun testOddOffsetBigEndianHeapAndNativeSegments() {
        val expectedBytes = "aa80ff80ff010280ff010203040506".hexToByteArray()

        val heap = LongByteBuffer.allocate(15)
        heap.put(0xaa.toByte())
        heap.putShort(0x80ff.toShort())
        heap.putInt(0x80ff0102.toInt())
        heap.putLong(0x80ff010203040506uL.toLong())
        heap.flip()
        assertContentEquals(expectedBytes, heap.toByteArray())
        assertEquals(0xaa.toByte(), heap.get())
        assertEquals(1L, heap.position)
        assertEquals(0x80ff.toShort(), heap.getShort())
        assertEquals(3L, heap.position)
        assertEquals(0x80ff0102.toInt(), heap.getInt())
        assertEquals(7L, heap.position)
        assertEquals(0x80ff010203040506uL.toLong(), heap.getLong())
        assertEquals(15L, heap.position)

        Arena.ofConfined().use { arena ->
            val native = arena.allocate(15).asLongByteBuffer()
            native.put(0xaa.toByte())
            native.putShort(0x80ff.toShort())
            native.putInt(0x80ff0102.toInt())
            native.putLong(0x80ff010203040506uL.toLong())
            native.flip()
            assertContentEquals(expectedBytes, native.toByteArray())
            assertEquals(0xaa.toByte(), native.get())
            assertEquals(1L, native.position)
            assertEquals(0x80ff.toShort(), native.getShort())
            assertEquals(3L, native.position)
            assertEquals(0x80ff0102.toInt(), native.getInt())
            assertEquals(7L, native.position)
            assertEquals(0x80ff010203040506uL.toLong(), native.getLong())
            assertEquals(15L, native.position)
        }
    }

    @Test
    fun testOutOfBoundsPreservesPosition() {
        val buffer = LongByteBuffer.allocate(5)
        buffer.position(4L)
        assertFailsWith<IndexOutOfBoundsException> { buffer.putShort(1) }
        assertEquals(4L, buffer.position)
        assertFailsWith<IndexOutOfBoundsException> { buffer.getShort() }
        assertEquals(4L, buffer.position)

        buffer.position(2L)
        assertFailsWith<IndexOutOfBoundsException> { buffer.putInt(1) }
        assertEquals(2L, buffer.position)
        assertFailsWith<IndexOutOfBoundsException> { buffer.getInt() }
        assertEquals(2L, buffer.position)

        buffer.position(1L)
        assertFailsWith<IndexOutOfBoundsException> { buffer.putLong(1L) }
        assertEquals(1L, buffer.position)
        assertFailsWith<IndexOutOfBoundsException> { buffer.getLong() }
        assertEquals(1L, buffer.position)
    }

    @Test
    fun testAsStringDecodesSliceWithoutMutatingPosition() {
        val prefix = "xx".encodeToByteArray()
        val middle = "héllo 🌍".encodeToByteArray()
        val suffix = "zz".encodeToByteArray()
        val full = prefix + middle + suffix

        val heap = LongByteBuffer.wrap(full)
        heap.position(prefix.size.toLong())
        heap.limit((prefix.size + middle.size).toLong())
        heap.mark()
        assertEquals("héllo 🌍", heap.asString())
        assertEquals(prefix.size.toLong(), heap.position)
        assertEquals((prefix.size + middle.size).toLong(), heap.limit)
        assertEquals(prefix.size.toLong(), heap.mark)

        heap.position(heap.limit)
        assertEquals("", heap.asString())
        assertEquals(heap.limit, heap.position)

        Arena.ofConfined().use { arena ->
            val segment = arena.allocate(full.size.toLong())
            val native = segment.asLongByteBuffer()
            for (b in full) native.put(b)
            native.position(prefix.size.toLong())
            native.limit((prefix.size + middle.size).toLong())
            assertEquals("héllo 🌍", native.asString())
            assertEquals(prefix.size.toLong(), native.position)
            assertEquals((prefix.size + middle.size).toLong(), native.limit)
        }

        val oversized = LongByteBuffer.allocate(0)
        oversized.limit(Int.MAX_VALUE.toLong() + 1L)
        assertFailsWith<IllegalArgumentException> { oversized.asString() }
    }

    @Test
    fun testAsStringStrictUtf8ByDefaultAndOptionalReplacementWithoutMutatingState() {
        // Invalid bytes outside [position, limit) must be ignored when slice itself is valid UTF-8
        val validMid = byteArrayOf(0xff.toByte()) + "valid-utf8-✓".encodeToByteArray() + byteArrayOf(0xfe.toByte())
        val validSlice = LongByteBuffer.wrap(validMid)
        validSlice.position(1L)
        validSlice.limit((validMid.size - 1).toLong())
        validSlice.mark()
        assertEquals("valid-utf8-✓", validSlice.asString())
        assertEquals("valid-utf8-✓", validSlice.asString(true))
        assertEquals("valid-utf8-✓", validSlice.asString(false))
        assertEquals(1L, validSlice.position)
        assertEquals((validMid.size - 1).toLong(), validSlice.limit)
        assertEquals(1L, validSlice.mark)

        data class BadUtf8Case(
            val name: String,
            val payload: ByteArray,
            val expectedLocalOffsetFromStart: Long,
            val expectedOffendingByte: Int,
            val expectedReplacement: String,
        )

        val cases =
            listOf(
                BadUtf8Case(
                    name = "invalid leading byte 0xff",
                    payload = byteArrayOf('a'.code.toByte(), 0xff.toByte(), 'b'.code.toByte()),
                    expectedLocalOffsetFromStart = 1L,
                    expectedOffendingByte = 0xff,
                    expectedReplacement = "a\uFFFDb",
                ),
                BadUtf8Case(
                    name = "overlong 2-byte sequence c0 80",
                    payload = byteArrayOf(0xc0.toByte(), 0x80.toByte()),
                    expectedLocalOffsetFromStart = 0L,
                    expectedOffendingByte = 0xc0,
                    expectedReplacement = "\uFFFD\uFFFD",
                ),
                BadUtf8Case(
                    name = "UTF-16 surrogate ed a0 80",
                    payload = byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
                    expectedLocalOffsetFromStart = 1L,
                    expectedOffendingByte = 0xa0,
                    expectedReplacement = "\uFFFD",
                ),
                BadUtf8Case(
                    name = "invalid continuation byte e2 82 41",
                    payload = byteArrayOf(0xe2.toByte(), 0x82.toByte(), 0x41),
                    expectedLocalOffsetFromStart = 2L,
                    expectedOffendingByte = 0x41,
                    expectedReplacement = "\uFFFDA",
                ),
                BadUtf8Case(
                    name = "truncated 3-byte sequence e2 82",
                    payload = byteArrayOf('z'.code.toByte(), 0xe2.toByte(), 0x82.toByte()),
                    expectedLocalOffsetFromStart = 1L,
                    expectedOffendingByte = 0xe2,
                    expectedReplacement = "z\uFFFD",
                ),
            )

        for (case in cases) {
            val padded = byteArrayOf(0x58, 0x59) + case.payload + byteArrayOf(0x5a)
            val start = 2L
            val end = start + case.payload.size

            // 1. Heap-backed LongByteBuffer
            val heap = LongByteBuffer.wrap(padded)
            heap.position(start)
            heap.limit(end)
            heap.mark()

            val exDefault = assertFailsWith<CborException>(case.name) { heap.asString() }
            assertEquals(start + case.expectedLocalOffsetFromStart, exDefault.offset, case.name)
            assertEquals(case.expectedOffendingByte, exDefault.offendingByte, case.name)
            assertIs<CharacterCodingException>(exDefault.cause, case.name)
            assertTrue(exDefault.message!!.contains("LongByteBuffer"), case.name)
            assertEquals(start, heap.position, case.name)
            assertEquals(end, heap.limit, case.name)
            assertEquals(start, heap.mark, case.name)

            val exExplicit = assertFailsWith<CborException>(case.name) { heap.asString(true) }
            assertEquals(start + case.expectedLocalOffsetFromStart, exExplicit.offset, case.name)
            assertEquals(case.expectedOffendingByte, exExplicit.offendingByte, case.name)

            assertEquals(case.expectedReplacement, heap.asString(false), case.name)
            assertEquals(start, heap.position, case.name)
            assertEquals(end, heap.limit, case.name)
            assertEquals(start, heap.mark, case.name)

            // 2. Native MemorySegment-backed LongByteBuffer
            Arena.ofConfined().use { arena ->
                val native = arena.allocate(padded.size.toLong()).asLongByteBuffer()
                for (b in padded) native.put(b)
                native.position(start)
                native.limit(end)
                native.mark()

                val nativeEx = assertFailsWith<CborException>(case.name) { native.asString() }
                assertEquals(start + case.expectedLocalOffsetFromStart, nativeEx.offset, case.name)
                assertEquals(case.expectedOffendingByte, nativeEx.offendingByte, case.name)
                assertEquals(case.expectedReplacement, native.asString(false), case.name)
                assertEquals(start, native.position, case.name)
                assertEquals(end, native.limit, case.name)
                assertEquals(start, native.mark, case.name)
            }
        }
    }

    @Test
    fun testToStringFormatsPositionToLimitWithoutMutatingCursor() {
        val allocated = LongByteBuffer.allocate(32)
        allocated.put(0x01).put(0x02).put(0x03).flip()
        assertEquals(
            "LongByteBuffer(position=0, limit=3, capacity=32, memorySegment=010203)",
            allocated.toString(),
        )
        assertEquals(0L, allocated.position)
        assertEquals(3L, allocated.limit)

        val raw = ByteArray(24) { (it + 1).toByte() }
        val sliced = LongByteBuffer.wrap(raw)
        sliced.position(2L)
        sliced.limit(5L)
        sliced.mark()
        assertEquals(
            "LongByteBuffer(position=2, limit=5, capacity=24, memorySegment=030405)",
            sliced.toString(),
        )
        assertEquals(2L, sliced.position)
        assertEquals(5L, sliced.limit)
        assertEquals(2L, sliced.mark)

        // Exactly 16 bytes in [2, 18) -> no ellipsis
        sliced.limit(18L)
        assertEquals(
            "LongByteBuffer(position=2, limit=18, capacity=24, memorySegment=030405060708090a0b0c0d0e0f101112)",
            sliced.toString(),
        )
        assertEquals(2L, sliced.position)

        // 17 bytes in [2, 19) -> truncated to 16 bytes with ...
        sliced.limit(19L)
        assertEquals(
            "LongByteBuffer(position=2, limit=19, capacity=24, memorySegment=030405060708090a0b0c0d0e0f101112...)",
            sliced.toString(),
        )
        assertEquals(2L, sliced.position)

        // Empty slice [5, 5)
        sliced.position(5L)
        sliced.limit(5L)
        assertEquals(
            "LongByteBuffer(position=5, limit=5, capacity=24, memorySegment=)",
            sliced.toString(),
        )
        assertEquals(5L, sliced.position)
    }
}
