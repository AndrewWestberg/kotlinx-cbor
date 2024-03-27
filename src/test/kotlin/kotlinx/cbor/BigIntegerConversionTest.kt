package kotlinx.cbor

import kotlinx.cbor.model.CborMajorType
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertEquals

class BigIntegerConversionTest {
    companion object {
        private val MINUS_ONE: BigInteger = BigInteger.valueOf(-1)
        private val UINT64_MAX_PLUS_ONE = BigInteger("18446744073709551616")
    }

    @Test
    fun testBigIntegerToMinNegativeIntegerConversion() {
        val majorType = CborMajorType.NEGATIVE_INTEGER
        val value = "-18446744073709551616".toBigInteger()
        val converted = (majorType.value shl 5).toULong() or "-1".toBigInteger().subtract(value).abs().toLong().toULong()
        assertEquals(0xffffffffffffffffuL, converted, "Expected 0xffffffffffffffffuL, got 0x${converted.toHexString()}uL")
    }

    @Test
    fun testBigIntegerToNegativeIntegerConversion() {
        val majorType = CborMajorType.NEGATIVE_INTEGER
        val value = "-18446744073709551615".toBigInteger()
        val converted = (majorType.value shl 5).toULong() or "-1".toBigInteger().subtract(value).abs().toLong().toULong()
        assertEquals(0xfffffffffffffffeuL, converted, "Expected 0xfffffffffffffffeuL, got 0x${converted.toHexString()}uL")
    }

    @Test
    fun testNegativeOne() {
        val majorType = CborMajorType.NEGATIVE_INTEGER
        val value = "-1".toBigInteger()
        val converted = (majorType.value shl 5).toULong() or "-1".toBigInteger().subtract(value).abs().toLong().toULong()
        assertEquals(0x20uL, converted, "Expected 0x20uL, got 0x${converted.toHexString()}uL")
    }
}
