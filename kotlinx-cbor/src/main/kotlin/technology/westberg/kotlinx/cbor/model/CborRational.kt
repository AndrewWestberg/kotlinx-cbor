package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

/**
 * Represents a CBOR Tag `30` rational number (`#6.30([numerator, denominator])`) matching IANA Tag 30
 * ([CBOR Rational Numbers](https://peteroupc.github.io/CBOR/rational.html)).
 *
 * @property numerator Arbitrary-precision integer numerator.
 * @property denominator Strictly positive arbitrary-precision integer denominator (`> 0`).
 * @constructor Creates a [CborRational] from arbitrary-precision `numerator` and `denominator`.
 * @throws CborException If `denominator` is less than or equal to zero.
 */
public class CborRational
    @Throws(CborException::class)
    constructor(
        public val numerator: BigInteger,
        public val denominator: BigInteger,
    ) {
        init {
            if (denominator <= BigInteger.ZERO) {
                throw CborException("CborRational denominator must be strictly positive (> 0), got $denominator")
            }
        }

        /**
         * Creates a [CborRational] from 64-bit signed `numerator` and `denominator`.
         *
         * @param numerator Signed 64-bit numerator.
         * @param denominator Strictly positive signed 64-bit denominator (`> 0`).
         * @throws CborException If `denominator` is less than or equal to zero.
         */
        @Throws(CborException::class)
        public constructor(
            numerator: Long,
            denominator: Long,
        ) : this(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator))

        /**
         * Converts this rational number to an approximate IEEE 754 [Double].
         *
         * Falls back to [BigDecimal] division with [MathContext.DECIMAL128] when either [numerator]
         * or [denominator] overflows binary64.
         *
         * @return Approximate [Double] value of `numerator / denominator`.
         */
        public fun toDouble(): Double {
            val num = numerator.toDouble()
            val den = denominator.toDouble()
            if (num.isFinite() && den.isFinite()) return num / den
            return BigDecimal(numerator).divide(BigDecimal(denominator), MathContext.DECIMAL128).toDouble()
        }

        /**
         * Converts this rational number into a `Tag 30` 2-element [CborArray].
         *
         * Uses [CborBignum.encode] with `preferBasicInteger = true` for both components.
         *
         * @return A `Tag 30` [CborArray] containing `[numerator, denominator]`.
         */
        public fun toDataItem(): CborArray =
            CborArray.owned(
                mutableListOf(
                    CborBignum.encode(numerator, preferBasicInteger = true),
                    CborBignum.encode(denominator, preferBasicInteger = true),
                ),
                tag = CborTag(CborTag.RATIONAL),
            )

        /**
         * Encodes this rational number to `Tag 30` CBOR wire bytes according to [config].
         *
         * @param config Encoder configuration.
         * @return Encoded CBOR wire bytes.
         * @throws CborException If encoding fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeToByteArray(config: CborEncoderConfig = CborEncoderConfig.DEFAULT): ByteArray =
            Cbor.encodeToByteArray(toDataItem(), config)

        /**
         * Compares this rational number with [other] by exact [numerator] and [denominator] values without reducing fractions.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [CborRational] with equal [numerator] and [denominator].
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborRational) return false
            return numerator == other.numerator && denominator == other.denominator
        }

        /**
         * Computes a hash code from [numerator] and [denominator].
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

        /**
         * Returns a human-readable string in the form `CborRational(numerator / denominator)`.
         *
         * @return String representation of this [CborRational].
         */
        override fun toString(): String = "CborRational($numerator / $denominator)"

        /** Constants and factory methods for CBOR Tag `30` rational numbers. */
        public companion object {
            /** CBOR Tag `30` for rational numbers (IANA CBOR Tags Registry). */
            public const val TAG: Long = CborTag.RATIONAL
            private val TAG_ULONG: ULong = CborTag.RATIONAL.toULong()

            /**
             * Creates a [CborRational] from 64-bit signed [numerator] and [denominator].
             *
             * @param numerator Signed 64-bit numerator.
             * @param denominator Strictly positive signed 64-bit denominator (`> 0`).
             * @return A [CborRational] instance.
             * @throws CborException If [denominator] is less than or equal to zero.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: Long,
                denominator: Long,
            ): CborRational = CborRational(numerator, denominator)

            /**
             * Decodes a `Tag 30` rational number from complete CBOR wire [bytes].
             *
             * @param bytes Complete CBOR wire bytes of a `Tag 30` rational number.
             * @param config Decoder configuration.
             * @return Decoded [CborRational].
             * @throws CborException If [bytes] are malformed CBOR or do not represent a valid `Tag 30` rational number.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborRational = fromDataItem(Cbor.decodeFull(bytes, config))

            /**
             * Decodes a [CborRational] from an unenclosed `Tag 30` 2-element [CborArray].
             *
             * @param item CBOR data item to decode.
             * @return Decoded [CborRational].
             * @throws CborException If [item] is not an unenclosed `Tag 30` 2-element array of integer/bignum
             * components with a strictly positive denominator.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(item: CborDataItem): CborRational {
                val tag = item.tag
                if (tag == null || tag.ulongValue != TAG_ULONG || tag.tag != null) {
                    throw CborException("Expected CBOR Tag 30 (#6.30) for CborRational, got tag=$tag on ${item.majorType}")
                }
                val array =
                    item as? CborArray
                        ?: throw CborException("CborRational Tag 30 must wrap a CBOR array, got ${item.majorType}")
                val elements = array.semanticItems()
                if (elements.size != 2) {
                    throw CborException("CborRational Tag 30 requires a 2-element array, got size=${elements.size}")
                }
                val num = CborBignum.decode(elements[0])
                val den = CborBignum.decode(elements[1])
                if (den <= BigInteger.ZERO) {
                    throw CborException("CborRational denominator must be strictly positive (> 0), got $den")
                }
                return CborRational(num, den)
            }
        }
    }
