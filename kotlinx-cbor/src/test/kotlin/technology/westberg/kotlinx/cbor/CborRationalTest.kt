package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlinx.coroutines.flow.flowOf
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CborRationalTest {
    @Test
    fun `encodes and decodes Tag 30 spec vector and preserves unreduced pairs`() {
        // Spec vector: 1/3 -> #6.30([1, 3]) -> d81e820103
        val oneThird = CborRational.of(1L, 3L)
        val encoded = oneThird.encodeToByteArray()
        assertEquals("d81e820103", encoded.toHexString())
        assertEquals(oneThird, CborRational.decode(encoded))
        assertEquals(CborTag.RATIONAL, CborRational.TAG)

        // Preserves unreduced pairs without normalization
        val unreduced = CborRational.of(2L, 4L)
        val decodedUnreduced = CborRational.decode(unreduced.encodeToByteArray())
        assertEquals(BigInteger.valueOf(2L), decodedUnreduced.numerator)
        assertEquals(BigInteger.valueOf(4L), decodedUnreduced.denominator)
        assertEquals(unreduced, decodedUnreduced)
        assertNotEquals(CborRational.of(1L, 2L), decodedUnreduced)

        // Always emits a tagged pair even when denominator is 1
        val whole = CborRational.of(5L, 1L)
        assertEquals("d81e820501", whole.encodeToByteArray().toHexString())
        assertEquals(whole, CborRational.decode(whole.encodeToByteArray()))
    }

    @Test
    fun `round-trips signed and arbitrary-precision Tag 2 and Tag 3 bignum components`() {
        val negRational = CborRational.of(-7L, 3L)
        assertEquals(negRational, CborRational.decode(negRational.encodeToByteArray()))

        // -(2^80 + 13) / 2^81 exercises both Tag 3 (negative bignum) and Tag 2 (positive bignum)
        val bigNum = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(13)).negate()
        val bigDen = BigInteger.ONE.shiftLeft(81)
        val bigRational = CborRational(bigNum, bigDen)
        val bigWire = bigRational.encodeToByteArray()
        val decodedBig = CborRational.decode(bigWire)
        assertEquals(bigRational, decodedBig)
        assertEquals(bigNum, decodedBig.numerator)
        assertEquals(bigDen, decodedBig.denominator)
    }

    @Test
    fun `toDouble handles values larger than Double range without NaN or premature Infinity`() {
        val half = CborRational(BigInteger.ONE.shiftLeft(1100), BigInteger.ONE.shiftLeft(1101))
        assertEquals(0.5, half.toDouble())

        val largeFinite = CborRational(BigInteger.ONE.shiftLeft(1030), BigInteger.ONE.shiftLeft(10))
        val largeFiniteDouble = largeFinite.toDouble()
        assertTrue(largeFiniteDouble.isFinite(), "Expected 2^1030 / 2^10 to be finite, got $largeFiniteDouble")
        assertEquals(Math.scalb(1.0, 1020), largeFiniteDouble)

        val negativeHalf = CborRational(BigInteger.ONE.shiftLeft(1100).negate(), BigInteger.ONE.shiftLeft(1101))
        assertEquals(-0.5, negativeHalf.toDouble())
    }

    @Test
    fun `handles indefinite-length arrays according to CborDecoderConfig and flow-backed CborArray`() {
        val indefiniteWire = "d81e9f0102ff".hexToByteArray()

        // Default config allows indefinite-length arrays
        assertEquals(CborRational.of(1L, 2L), CborRational.decode(indefiniteWire))
        assertEquals(CborRational.of(1L, 2L), CborRational.decode(indefiniteWire, CborDecoderConfig.DEFAULT))

        // Core deterministic config rejects indefinite-length arrays
        assertFailsWith<CborException> {
            CborRational.decode(indefiniteWire, CborDecoderConfig.CORE_DETERMINISTIC)
        }

        // Flow-backed CborArray works via semanticItems()
        val flowArray =
            CborArray(
                tag = CborTag(CborTag.RATIONAL),
                chunked = true,
                chunkWriterFlow = flowOf(CborInteger(3L), CborInteger(5L)),
            )
        assertEquals(CborRational.of(3L, 5L), CborRational.fromDataItem(flowArray))
    }

    @Test
    fun `rejects invalid Tag 30 wire inputs and non-positive denominators`() {
        val invalidVectors =
            listOf(
                "no tag" to "820102",
                "wrong tag" to "d81f820102",
                "stacked outer tag" to "c0d81e820102",
                "non-array" to "d81e01",
                "arity 1" to "d81e8101",
                "arity 3" to "d81e83010203",
                "non-integer numerator" to "d81e82f501",
                "zero denominator" to "d81e820100",
                "negative integer denominator" to "d81e820120",
                "Tag 2 zero bignum denominator" to "d81e8201c240",
                "Tag 3 negative bignum denominator" to "d81e8201c349010000000000000000",
                "trailing byte" to "d81e82010300",
            )

        for ((label, hex) in invalidVectors) {
            assertFailsWith<CborException>("Expected CborException for $label ($hex)") {
                CborRational.decode(hex.hexToByteArray())
            }
        }

        assertFailsWith<CborException> { CborRational(1L, 0L) }
        assertFailsWith<CborException> { CborRational(1L, -2L) }
        assertFailsWith<CborException> { CborRational.of(1L, 0L) }
        assertFailsWith<CborException> { CborRational.of(1L, -1L) }
        assertFailsWith<CborException> { CborRational(BigInteger.ONE, BigInteger.ZERO) }
        assertFailsWith<CborException> { CborRational(BigInteger.ONE, BigInteger.valueOf(-5L)) }
    }
}
