package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext

/**
 * Cardano CDDL `unit_interval = #6.30([uint, uint])` representing a reduced coprime rational
 * (enforcing `denominator > 0`, `0 <= numerator <= 2^64-1`, and `numerator <= denominator` in
 * strict eras while allowing `numerator > denominator` and untagged pairs in historical eras).
 */
public class UnitInterval private constructor(
    rawNumerator: BigInteger,
    rawDenominator: BigInteger,
    enforceUpperBound: Boolean,
) : Comparable<UnitInterval> {
    public val numerator: BigInteger
    public val denominator: BigInteger

    init {
        if (rawNumerator < BigInteger.ZERO || rawNumerator > CborInteger.MAX_VALUE) {
            throw CborException("UnitInterval numerator must be in 0..2^64-1, got $rawNumerator")
        }
        if (rawDenominator <= BigInteger.ZERO || rawDenominator > CborInteger.MAX_VALUE) {
            throw CborException("UnitInterval denominator must be in 1..2^64-1, got $rawDenominator")
        }
        if (enforceUpperBound && rawNumerator > rawDenominator) {
            throw CborException("UnitInterval requires numerator <= denominator, got $rawNumerator / $rawDenominator")
        }
        val (reducedNum, reducedDen) = reduceUnsignedFraction(rawNumerator, rawDenominator)
        numerator = reducedNum
        denominator = reducedDen
    }

    @Throws(CborException::class)
    public constructor(
        numerator: BigInteger,
        denominator: BigInteger,
    ) : this(numerator, denominator, enforceUpperBound = true)

    @Throws(CborException::class)
    public constructor(
        numerator: Long,
        denominator: Long,
    ) : this(
        run {
            if (numerator < 0L) throw CborException("UnitInterval numerator must be non-negative, got $numerator")
            BigInteger.valueOf(numerator)
        },
        run {
            if (denominator <= 0L) throw CborException("UnitInterval denominator must be positive, got $denominator")
            BigInteger.valueOf(denominator)
        },
        enforceUpperBound = true,
    )

    @Throws(CborException::class)
    public fun toRational(): CborRational = CborRational(numerator, denominator)

    @JvmOverloads
    public fun toBigDecimal(mathContext: MathContext = MathContext.DECIMAL128): BigDecimal =
        rationalToBigDecimal(numerator, denominator, mathContext)

    public fun toDouble(): Double = rationalToDouble(numerator, denominator)

    override fun compareTo(other: UnitInterval): Int =
        comparePositiveFractions(numerator, denominator, other.numerator, other.denominator)

    @Throws(CborException::class)
    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(CborInteger(numerator), CborInteger(denominator)),
            tag = CborTag(CborTag.RATIONAL),
        )

    /**
     * Appends this interval encoded under [era] rules into [buffer] without flipping its cursor
     * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        era: CardanoEra = CardanoEra.CONWAY,
    ): LongByteBuffer = appendEncodedBytes(buffer, encodeToByteArray(era))

    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
        Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UnitInterval) return false
        return numerator == other.numerator && denominator == other.denominator
    }

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "UnitInterval($numerator / $denominator)"

    public companion object {
        public const val TAG: Long = CborTag.RATIONAL

        @JvmField
        public val ZERO: UnitInterval = UnitInterval(0L, 1L)

        @JvmField
        public val ONE: UnitInterval = UnitInterval(1L, 1L)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun of(
            numerator: BigInteger,
            denominator: BigInteger,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = UnitInterval(numerator, denominator, enforceUpperBound = era.enforceStrictUnitInterval)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun of(
            numerator: Long,
            denominator: Long,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval {
            if (numerator < 0L) throw CborException("UnitInterval numerator must be non-negative, got $numerator")
            if (denominator <= 0L) throw CborException("UnitInterval denominator must be positive, got $denominator")
            return UnitInterval(
                BigInteger.valueOf(numerator),
                BigInteger.valueOf(denominator),
                enforceUpperBound = era.enforceStrictUnitInterval,
            )
        }

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval {
            val (num, den) = decodeUint64RationalPair(item, era, "UnitInterval")
            if (den <= BigInteger.ZERO) {
                throw CborException("UnitInterval denominator must be > 0, got $den")
            }
            if (era.enforceStrictUnitInterval && num > den) {
                throw CborException("$era UnitInterval requires numerator <= denominator, got $num / $den")
            }
            return UnitInterval(num, den, enforceUpperBound = era.enforceStrictUnitInterval)
        }
    }
}

/**
 * Cardano CDDL `nonnegative_interval = #6.30([uint, positive_int])` representing a reduced coprime
 * non-negative rational (`0 <= numerator <= 2^64-1` and `1 <= denominator <= 2^64-1`).
 */
public class NonNegativeInterval
    @Throws(CborException::class)
    constructor(
        numerator: BigInteger,
        denominator: BigInteger,
    ) : Comparable<NonNegativeInterval> {
        public val numerator: BigInteger
        public val denominator: BigInteger

        init {
            if (numerator < BigInteger.ZERO || numerator > CborInteger.MAX_VALUE) {
                throw CborException("NonNegativeInterval numerator must be in 0..2^64-1, got $numerator")
            }
            if (denominator <= BigInteger.ZERO || denominator > CborInteger.MAX_VALUE) {
                throw CborException("NonNegativeInterval denominator must be in 1..2^64-1, got $denominator")
            }
            val (reducedNum, reducedDen) = reduceUnsignedFraction(numerator, denominator)
            this.numerator = reducedNum
            this.denominator = reducedDen
        }

        @Throws(CborException::class)
        public constructor(
            numerator: Long,
            denominator: Long,
        ) : this(
            run {
                if (numerator < 0L) throw CborException("NonNegativeInterval numerator must be non-negative, got $numerator")
                BigInteger.valueOf(numerator)
            },
            run {
                if (denominator <= 0L) throw CborException("NonNegativeInterval denominator must be positive, got $denominator")
                BigInteger.valueOf(denominator)
            },
        )

        @Throws(CborException::class)
        public fun toRational(): CborRational = CborRational(numerator, denominator)

        @JvmOverloads
        public fun toBigDecimal(mathContext: MathContext = MathContext.DECIMAL128): BigDecimal =
            rationalToBigDecimal(numerator, denominator, mathContext)

        public fun toDouble(): Double = rationalToDouble(numerator, denominator)

        override fun compareTo(other: NonNegativeInterval): Int =
            comparePositiveFractions(numerator, denominator, other.numerator, other.denominator)

        @Throws(CborException::class)
        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(CborInteger(numerator), CborInteger(denominator)),
                tag = CborTag(CborTag.RATIONAL),
            )

        /**
         * Appends this interval encoded under [era] rules into [buffer] without flipping its cursor
         * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            buffer: LongByteBuffer? = null,
            era: CardanoEra = CardanoEra.CONWAY,
        ): LongByteBuffer = appendEncodedBytes(buffer, encodeToByteArray(era))

        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
            Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NonNegativeInterval) return false
            return numerator == other.numerator && denominator == other.denominator
        }

        override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

        override fun toString(): String = "NonNegativeInterval($numerator / $denominator)"

        public companion object {
            public const val TAG: Long = CborTag.RATIONAL

            @JvmField
            public val ZERO: NonNegativeInterval = NonNegativeInterval(0L, 1L)

            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: BigInteger,
                denominator: BigInteger,
            ): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: Long,
                denominator: Long,
            ): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval {
                val (num, den) = decodeUint64RationalPair(item, era, "NonNegativeInterval")
                if (den <= BigInteger.ZERO) {
                    throw CborException("NonNegativeInterval denominator must be > 0, got $den")
                }
                return NonNegativeInterval(num, den)
            }
        }
    }

/**
 * Cardano CDDL `positive_interval = #6.30([positive_int, positive_int])` (used in Conway/Dijkstra
 * `refScript` cost multiplier and Peras healing factor) representing a reduced coprime positive rational
 * enforcing `1 <= numerator <= 2^64-1` and `1 <= denominator <= 2^64-1`.
 */
public class PositiveInterval
    @Throws(CborException::class)
    constructor(
        numerator: BigInteger,
        denominator: BigInteger,
    ) : Comparable<PositiveInterval> {
        public val numerator: BigInteger
        public val denominator: BigInteger

        init {
            if (numerator <= BigInteger.ZERO || numerator > CborInteger.MAX_VALUE) {
                throw CborException("PositiveInterval numerator must be in 1..2^64-1, got $numerator")
            }
            if (denominator <= BigInteger.ZERO || denominator > CborInteger.MAX_VALUE) {
                throw CborException("PositiveInterval denominator must be in 1..2^64-1, got $denominator")
            }
            val (reducedNum, reducedDen) = reduceUnsignedFraction(numerator, denominator)
            this.numerator = reducedNum
            this.denominator = reducedDen
        }

        @Throws(CborException::class)
        public constructor(
            numerator: Long,
            denominator: Long,
        ) : this(
            run {
                if (numerator <= 0L) throw CborException("PositiveInterval numerator must be positive (> 0), got $numerator")
                BigInteger.valueOf(numerator)
            },
            run {
                if (denominator <= 0L) throw CborException("PositiveInterval denominator must be positive (> 0), got $denominator")
                BigInteger.valueOf(denominator)
            },
        )

        @Throws(CborException::class)
        public fun toRational(): CborRational = CborRational(numerator, denominator)

        @Throws(CborException::class)
        public fun toNonNegativeInterval(): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

        @JvmOverloads
        public fun toBigDecimal(mathContext: MathContext = MathContext.DECIMAL128): BigDecimal =
            rationalToBigDecimal(numerator, denominator, mathContext)

        public fun toDouble(): Double = rationalToDouble(numerator, denominator)

        override fun compareTo(other: PositiveInterval): Int =
            comparePositiveFractions(numerator, denominator, other.numerator, other.denominator)

        @Throws(CborException::class)
        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(CborInteger(numerator), CborInteger(denominator)),
                tag = CborTag(CborTag.RATIONAL),
            )

        /**
         * Appends this interval encoded under [era] rules into [buffer] without flipping its cursor
         * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            buffer: LongByteBuffer? = null,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): LongByteBuffer = appendEncodedBytes(buffer, encodeToByteArray(era))

        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeToByteArray(era: CardanoEra = CardanoEra.DIJKSTRA): ByteArray =
            Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PositiveInterval) return false
            return numerator == other.numerator && denominator == other.denominator
        }

        override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

        override fun toString(): String = "PositiveInterval($numerator / $denominator)"

        public companion object {
            public const val TAG: Long = CborTag.RATIONAL

            @JvmField
            public val ONE: PositiveInterval = PositiveInterval(1L, 1L)

            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: BigInteger,
                denominator: BigInteger,
            ): PositiveInterval = PositiveInterval(numerator, denominator)

            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: Long,
                denominator: Long,
            ): PositiveInterval = PositiveInterval(numerator, denominator)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval {
                val (num, den) = decodeUint64RationalPair(item, era, "PositiveInterval")
                if (num <= BigInteger.ZERO) {
                    throw CborException("PositiveInterval numerator must be > 0, got $num")
                }
                if (den <= BigInteger.ZERO) {
                    throw CborException("PositiveInterval denominator must be > 0, got $den")
                }
                return PositiveInterval(num, den)
            }
        }
    }

private val RATIONAL_TAG_ULONG: ULong = CborTag.RATIONAL.toULong()

private fun reduceUnsignedFraction(
    rawNumerator: BigInteger,
    rawDenominator: BigInteger,
): Pair<BigInteger, BigInteger> {
    if (rawNumerator.signum() == 0) {
        return BigInteger.ZERO to BigInteger.ONE
    }
    val gcd = rawNumerator.gcd(rawDenominator)
    return if (gcd == BigInteger.ONE) {
        rawNumerator to rawDenominator
    } else {
        rawNumerator.divide(gcd) to rawDenominator.divide(gcd)
    }
}

private fun comparePositiveFractions(
    leftNum: BigInteger,
    leftDen: BigInteger,
    rightNum: BigInteger,
    rightDen: BigInteger,
): Int = leftNum.multiply(rightDen).compareTo(rightNum.multiply(leftDen))

private fun rationalToBigDecimal(
    numerator: BigInteger,
    denominator: BigInteger,
    mathContext: MathContext,
): BigDecimal = BigDecimal(numerator).divide(BigDecimal(denominator), mathContext)

private fun rationalToDouble(
    numerator: BigInteger,
    denominator: BigInteger,
): Double {
    if (numerator.signum() == 0) return 0.0
    if (numerator == denominator) return 1.0
    val bd = rationalToBigDecimal(numerator, denominator, MathContext.DECIMAL128)
    val d = bd.toDouble()
    if (numerator < denominator && d >= 1.0) {
        return Math.nextDown(1.0)
    }
    if (numerator > denominator && d <= 1.0) {
        return Math.nextUp(1.0)
    }
    return d
}

private fun appendEncodedBytes(
    buffer: LongByteBuffer?,
    encoded: ByteArray,
): LongByteBuffer {
    if (buffer == null) {
        return LongByteBuffer.wrap(encoded)
    }
    buffer.put(LongByteBuffer.wrap(encoded))
    return buffer
}

private fun decodeUint64RationalPair(
    item: CborDataItem,
    era: CardanoEra,
    typeName: String,
): Pair<BigInteger, BigInteger> {
    val requireTag30 = era.eraId >= CardanoEra.CONWAY.eraId
    val tag = item.tag
    if (tag != null) {
        if (tag.ulongValue != RATIONAL_TAG_ULONG || tag.tag != null) {
            throw CborException("Expected CBOR Tag 30 (#6.30) for $typeName, got tag=$tag on ${item.majorType}")
        }
    } else if (requireTag30) {
        throw CborException("$era $typeName requires CBOR Tag 30 (#6.30), got untagged ${item.majorType}")
    }
    val array =
        item as? CborArray
            ?: throw CborException("$typeName must wrap a CBOR array, got ${item.majorType}")
    if (array.chunked || array.size != 2) {
        throw CborException("$typeName requires a definite 2-element array, got size=${array.size} chunked=${array.chunked}")
    }
    val numItem = array[0]
    val denItem = array[1]
    if (numItem !is CborInteger || numItem.tag != null || numItem.majorType != CborMajorType.POSITIVE_INTEGER) {
        throw CborException("$typeName numerator must be an untagged unsigned 64-bit integer, got $numItem")
    }
    if (denItem !is CborInteger || denItem.tag != null || denItem.majorType != CborMajorType.POSITIVE_INTEGER) {
        throw CborException("$typeName denominator must be an untagged unsigned 64-bit integer, got $denItem")
    }
    return numItem.value to denItem.value
}
