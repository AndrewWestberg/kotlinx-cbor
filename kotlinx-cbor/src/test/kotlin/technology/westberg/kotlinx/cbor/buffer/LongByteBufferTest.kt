package technology.westberg.kotlinx.cbor.buffer

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.nio.charset.CharacterCodingException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LongByteBufferTest {
    private fun assertCursor(
        buffer: LongByteBuffer,
        position: Long,
        limit: Long,
        capacity: Long,
        mark: Long = -1L,
    ) {
        assertEquals(position, buffer.position)
        assertEquals(limit, buffer.limit)
        assertEquals(capacity, buffer.capacity)
        assertEquals(mark, buffer.mark)
        assertEquals(limit - position, buffer.remaining())
    }

    private fun <T> assertPutAndGetTriple(
        byteWidth: Long,
        first: T,
        second: T,
        third: T,
        writeValue: LongByteBuffer.(T) -> Unit,
        readValue: LongByteBuffer.() -> T,
    ) {
        val total = byteWidth * 3L
        val buffer = LongByteBuffer.allocate(total)
        buffer.writeValue(first)
        buffer.writeValue(second)
        buffer.writeValue(third)
        assertCursor(buffer, position = total, limit = total, capacity = total)
        buffer.flip()
        assertCursor(buffer, position = 0L, limit = total, capacity = total)
        assertEquals(first, buffer.readValue())
        assertEquals(second, buffer.readValue())
        assertEquals(third, buffer.readValue())
        assertCursor(buffer, position = total, limit = total, capacity = total)
    }

    private fun assertMixedEndianReadWrite(
        target: LongByteBuffer,
        expectedBytes: ByteArray,
    ) {
        target.put(0xaa.toByte())
        target.putShort(0x80ff.toShort())
        target.putInt(0x80ff0102.toInt())
        target.putLong(0x80ff010203040506uL.toLong())
        target.flip()
        assertContentEquals(expectedBytes, target.toByteArray())
        assertEquals(0xaa.toByte(), target.get())
        assertEquals(1L, target.position)
        assertEquals(0x80ff.toShort(), target.getShort())
        assertEquals(3L, target.position)
        assertEquals(0x80ff0102.toInt(), target.getInt())
        assertEquals(7L, target.position)
        assertEquals(0x80ff010203040506uL.toLong(), target.getLong())
        assertEquals(15L, target.position)
    }

    @Test
    fun testPutAndGet() {
        assertPutAndGetTriple(1L, 1.toByte(), (-2).toByte(), 3.toByte(), LongByteBuffer::put, LongByteBuffer::get)
    }

    @Test
    fun testPutAndGetShort() {
        assertPutAndGetTriple(2L, 1.toShort(), (-2).toShort(), 3.toShort(), LongByteBuffer::putShort, LongByteBuffer::getShort)
    }

    @Test
    fun testPutAndGetInt() {
        assertPutAndGetTriple(4L, 1, -2, 3, LongByteBuffer::putInt, LongByteBuffer::getInt)
    }

    @Test
    fun testPutAndGetLong() {
        assertPutAndGetTriple(8L, 1L, -2L, 3L, LongByteBuffer::putLong, LongByteBuffer::getLong)
    }

    @Test
    fun testPutLongByteBuffer() {
        val buffer = LongByteBuffer.allocate(6)
        buffer.put(1).put(-2).put(3)
        val buffer2 = LongByteBuffer.allocate(6)
        buffer2.put(4).put(-5).put(6)
        buffer.put(buffer2.flip())
        assertCursor(buffer, position = 6L, limit = 6L, capacity = 6L)
        buffer.flip()
        assertCursor(buffer, position = 0L, limit = 6L, capacity = 6L)
        for (expected in byteArrayOf(1, -2, 3, 4, -5, 6)) {
            assertEquals(expected, buffer.get())
        }
    }

    @Test
    fun testEquality() {
        val buffer = LongByteBuffer.allocate(3).put(1).put(-2).put(3)
        val buffer2 = LongByteBuffer.allocate(3).put(1).put(-2).put(3)
        assertEquals(buffer, buffer2, "Buffers should be equal")
    }

    @Test
    fun testOddOffsetBigEndianHeapAndNativeSegments() {
        val expectedBytes = "aa80ff80ff010280ff010203040506".hexToByteArray()
        assertMixedEndianReadWrite(LongByteBuffer.allocate(15), expectedBytes)
        Arena.ofConfined().use { arena ->
            assertMixedEndianReadWrite(arena.allocate(15).asLongByteBuffer(), expectedBytes)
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

    @Test
    fun testIndexedGetAndCopyRangeDoNotMutateCursorAcrossHeapAndNativeSegments() {
        val raw = ByteArray(32) { (0xa0 + it).toByte() }
        val heap = LongByteBuffer.wrap(raw)
        heap.position(7L)
        heap.limit(19L)
        heap.mark()

        // Indexed get reads across [0, limit) without touching position, limit, or mark
        for (i in 0 until 19) {
            assertEquals(raw[i], heap.get(i.toLong()))
        }
        assertCursor(heap, position = 7L, limit = 19L, capacity = 32L, mark = 7L)

        // copyRange copies exact slices within [0, limit) into an owned ByteArray
        val copied = heap.copyRange(3L, 10)
        assertContentEquals(raw.copyOfRange(3, 13), copied)
        copied[0] = 0x00 // mutating returned copy does not mutate buffer
        assertEquals(raw[3], heap.get(3L))
        assertContentEquals(ByteArray(0), heap.copyRange(19L, 0))
        assertContentEquals(ByteArray(0), heap.copyRange(0L, 0))
        assertCursor(heap, position = 7L, limit = 19L, capacity = 32L, mark = 7L)

        // Bounds checks against [0, limit)
        assertFailsWith<IndexOutOfBoundsException> { heap.get(-1L) }
        assertFailsWith<IndexOutOfBoundsException> { heap.get(19L) }
        assertFailsWith<IndexOutOfBoundsException> { heap.get(32L) }
        assertFailsWith<IndexOutOfBoundsException> { heap.copyRange(0L, -1) }
        assertFailsWith<IndexOutOfBoundsException> { heap.copyRange(-1L, 1) }
        assertFailsWith<IndexOutOfBoundsException> { heap.copyRange(10L, 10) }
        assertFailsWith<IndexOutOfBoundsException> { heap.copyRange(Long.MAX_VALUE - 2L, 8) }
        assertCursor(heap, position = 7L, limit = 19L, capacity = 32L, mark = 7L)

        Arena.ofConfined().use { arena ->
            val native = arena.allocate(raw.size.toLong()).asLongByteBuffer()
            for (b in raw) native.put(b)
            native.position(5L)
            native.limit(28L)
            native.mark()

            assertEquals(raw[0], native.get(0L))
            assertEquals(raw[27], native.get(27L))
            assertContentEquals(raw.copyOfRange(10, 26), native.copyRange(10L, 16))
            assertFailsWith<IndexOutOfBoundsException> { native.get(28L) }
            assertFailsWith<IndexOutOfBoundsException> { native.copyRange(25L, 4) }
            assertCursor(native, position = 5L, limit = 28L, capacity = 32L, mark = 5L)
        }
    }

    @Test
    fun testAsReadOnlyAndRawSliceOrNullEnforceReadOnly() {
        val mutable = LongByteBuffer.wrap(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        mutable.position(1L)
        mutable.limit(3L)
        mutable.mark()
        assertFalse(mutable.isReadOnly)

        val ro = mutable.asReadOnly()
        assertTrue(ro.isReadOnly)
        assertCursor(ro, position = 1L, limit = 3L, capacity = 4L, mark = 1L)
        assertEquals(0x02.toByte(), ro.get())
        assertFailsWith<UnsupportedOperationException> { ro.put(0x7f) }
        assertFailsWith<UnsupportedOperationException> { ro.putShort(0x0102) }
        assertFailsWith<UnsupportedOperationException> { ro.putInt(0x01020304) }
        assertFailsWith<UnsupportedOperationException> { ro.putLong(0x0102030405060708L) }
        assertEquals(mutable.apply { position(ro.position) }, ro)

        val untagged = Cbor.decodeFull(byteArrayOf(0x82.toByte(), 0x01, 0x02))
        val untaggedSlice = assertNotNull(Cbor.rawSliceOrNull(untagged))
        assertTrue(untaggedSlice.isReadOnly)
        assertFailsWith<UnsupportedOperationException> { untaggedSlice.put(0x00) }
        assertContentEquals(byteArrayOf(0x82.toByte(), 0x01, 0x02), Cbor.rawBytesOrNull(untagged))

        val tagged = Cbor.decodeFull(byteArrayOf(0xd8.toByte(), 0x18, 0x41, 0x01))
        val taggedSlice = assertNotNull(Cbor.rawSliceOrNull(tagged))
        assertTrue(taggedSlice.isReadOnly)
        assertFailsWith<UnsupportedOperationException> { taggedSlice.put(0x00) }
    }
}
