package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

/**
 * CBOR Tag `30` rational number (`#6.30([numerator, denominator])`), matching IANA Tag 30
 * ([CBOR Rational Numbers](https://peteroupc.github.io/CBOR/rational.html)).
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

        @Throws(CborException::class)
        public constructor(
            numerator: Long,
            denominator: Long,
        ) : this(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator))

        public fun toDouble(): Double {
            val num = numerator.toDouble()
            val den = denominator.toDouble()
            if (num.isFinite() && den.isFinite()) return num / den
            return BigDecimal(numerator).divide(BigDecimal(denominator), MathContext.DECIMAL128).toDouble()
        }

        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborBignum.encode(numerator, preferBasicInteger = true),
                    CborBignum.encode(denominator, preferBasicInteger = true),
                ),
                tag = CborTag(CborTag.RATIONAL),
            )

        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeToByteArray(config: CborEncoderConfig = CborEncoderConfig.DEFAULT): ByteArray =
            Cbor.encodeToByteArray(toDataItem(), config)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CborRational) return false
            return numerator == other.numerator && denominator == other.denominator
        }

        override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

        override fun toString(): String = "CborRational($numerator / $denominator)"

        public companion object {
            public const val TAG: Long = CborTag.RATIONAL
            private val TAG_ULONG: ULong = CborTag.RATIONAL.toULong()

            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: Long,
                denominator: Long,
            ): CborRational = CborRational(numerator, denominator)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
            ): CborRational = fromDataItem(Cbor.decodeFull(bytes, config))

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
