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
 * Cardano CDDL `unit_interval = #6.30([uint, uint])` representing a reduced coprime rational value.
 *
 * Enforces `0 <= numerator <= 2^64 - 1` and `1 <= denominator <= 2^64 - 1`. Public constructors
 * always enforce `numerator <= denominator`; use [UnitInterval.of] with an era where
 * [CardanoEra.enforceStrictUnitInterval] is `false` (or decode under a historical era) to represent
 * historical values with `numerator > denominator`. When decoding, [CardanoEra.CONWAY] and
 * [CardanoEra.DIJKSTRA] require CBOR Tag `30` (`#6.30`), whereas [CardanoEra.BYRON] through
 * [CardanoEra.BABBAGE] accept both `#6.30([uint, uint])` and untagged definite 2-element arrays.
 */
public class UnitInterval private constructor(
    rawNumerator: BigInteger,
    rawDenominator: BigInteger,
    enforceUpperBound: Boolean,
) : Comparable<UnitInterval> {
    /**
     * Reduced non-negative numerator (`0` when this interval is zero; otherwise coprime with `denominator`).
     */
    public val numerator: BigInteger

    /**
     * Reduced positive denominator (`1` when `numerator` is zero; otherwise coprime with `numerator`).
     */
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

    /**
     * Creates a strict reduced [UnitInterval] enforcing `0 <= numerator <= denominator <= 2^64 - 1`.
     *
     * To construct historical intervals where `numerator > denominator`, use [UnitInterval.of] with a
     * historical [CardanoEra].
     *
     * @param numerator Non-negative numerator within unsigned 64-bit bounds and `<= denominator`.
     * @param denominator Positive denominator within unsigned 64-bit bounds.
     * @throws CborException If `numerator` or `denominator` is out of unsigned 64-bit bounds, `denominator` is non-positive, or `numerator > denominator`.
     */
    @Throws(CborException::class)
    public constructor(
        numerator: BigInteger,
        denominator: BigInteger,
    ) : this(numerator, denominator, enforceUpperBound = true)

    /**
     * Creates a strict reduced [UnitInterval] from signed 64-bit integers enforcing `0 <= numerator <= denominator`.
     *
     * To construct historical intervals where `numerator > denominator`, use [UnitInterval.of] with a
     * historical [CardanoEra].
     *
     * @param numerator Non-negative numerator (`<= denominator`).
     * @param denominator Positive denominator.
     * @throws CborException If `numerator` is negative, `denominator` is non-positive, or `numerator > denominator`.
     */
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

    /**
     * Converts this interval into a general [CborRational].
     *
     * @return Equivalent [CborRational] with the same reduced [numerator] and [denominator].
     * @throws CborException If constructing the [CborRational] fails.
     */
    @Throws(CborException::class)
    public fun toRational(): CborRational = CborRational(numerator, denominator)

    /**
     * Converts this interval into a [BigDecimal] using [mathContext].
     *
     * @param mathContext Precision and rounding mode for the decimal division.
     * @return Decimal approximation of `numerator / denominator`.
     */
    @JvmOverloads
    public fun toBigDecimal(mathContext: MathContext = MathContext.DECIMAL128): BigDecimal =
        rationalToBigDecimal(numerator, denominator, mathContext)

    /**
     * Converts this interval into an IEEE 754 `Double` approximation.
     *
     * Preserves strict inequality relative to `1.0` when `numerator < denominator` or `numerator > denominator`.
     *
     * @return Floating-point approximation of `numerator / denominator`.
     */
    public fun toDouble(): Double = rationalToDouble(numerator, denominator)

    /**
     * Compares this interval numerically to [other] using exact cross-multiplication.
     *
     * @param other Interval to compare against.
     * @return Negative, zero, or positive integer as this rational is less than, equal to, or greater than [other].
     */
    override fun compareTo(other: UnitInterval): Int =
        comparePositiveFractions(numerator, denominator, other.numerator, other.denominator)

    /**
     * Converts this interval into a CBOR Tag `30` (`#6.30([numerator, denominator])`) [CborArray].
     *
     * @return Definite 2-element [CborArray] tagged with [CborTag.RATIONAL].
     * @throws CborException If encoding the integer components fails.
     */
    @Throws(CborException::class)
    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(CborInteger(numerator), CborInteger(denominator)),
            tag = CborTag(CborTag.RATIONAL),
        )

    /**
     * Appends this interval encoded under [era] rules into [buffer] without flipping its cursor.
     *
     * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @param era Cardano era supplying the encoder configuration.
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws CborException If CBOR serialization fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(
        buffer: LongByteBuffer? = null,
        era: CardanoEra = CardanoEra.CONWAY,
    ): LongByteBuffer = appendEncodedBytes(buffer, encodeToByteArray(era))

    /**
     * Encodes this interval as a CBOR Tag `30` (`#6.30([uint, uint])`) byte array under [era] rules.
     *
     * @param era Cardano era supplying the encoder configuration.
     * @return Encoded CBOR byte array.
     * @throws CborException If CBOR serialization fails.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
        Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

    /**
     * Compares this interval to [other] by reduced [numerator] and [denominator] equality.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [UnitInterval] representing the same rational value, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UnitInterval) return false
        return numerator == other.numerator && denominator == other.denominator
    }

    /**
     * Computes a hash code from the reduced [numerator] and [denominator].
     *
     * @return Hash code consistent with [equals].
     */
    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    /**
     * Returns a string representation of this interval in `UnitInterval(numerator / denominator)` form.
     *
     * @return Human-readable rational representation.
     */
    override fun toString(): String = "UnitInterval($numerator / $denominator)"

    /**
     * Constants, era-aware factories, and CBOR decoders for [UnitInterval].
     */
    public companion object {
        /**
         * CBOR semantic tag number (`30`) for rational numbers (`#6.30`).
         */
        public const val TAG: Long = CborTag.RATIONAL

        /**
         * Constant representing `0 / 1`.
         */
        @JvmField
        public val ZERO: UnitInterval = UnitInterval(0L, 1L)

        /**
         * Constant representing `1 / 1`.
         */
        @JvmField
        public val ONE: UnitInterval = UnitInterval(1L, 1L)

        /**
         * Creates a reduced [UnitInterval] enforcing `numerator <= denominator` only when [era] has
         * [CardanoEra.enforceStrictUnitInterval] enabled.
         *
         * Historical eras ([CardanoEra.BYRON] through [CardanoEra.BABBAGE]) permit `numerator > denominator`,
         * whereas [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA] enforce `numerator <= denominator`.
         *
         * @param numerator Non-negative numerator in unsigned 64-bit bounds.
         * @param denominator Positive denominator in unsigned 64-bit bounds.
         * @param era Cardano era controlling whether the `numerator <= denominator` upper bound is enforced.
         * @return Reduced [UnitInterval].
         * @throws CborException If bounds are violated or `numerator > denominator` in a strict era.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun of(
            numerator: BigInteger,
            denominator: BigInteger,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = UnitInterval(numerator, denominator, enforceUpperBound = era.enforceStrictUnitInterval)

        /**
         * Creates a reduced [UnitInterval] from signed 64-bit integers enforcing `numerator <= denominator`
         * only when [era] has [CardanoEra.enforceStrictUnitInterval] enabled.
         *
         * Historical eras ([CardanoEra.BYRON] through [CardanoEra.BABBAGE]) permit `numerator > denominator`,
         * whereas [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA] enforce `numerator <= denominator`.
         *
         * @param numerator Non-negative numerator.
         * @param denominator Positive denominator.
         * @param era Cardano era controlling whether the `numerator <= denominator` upper bound is enforced.
         * @return Reduced [UnitInterval].
         * @throws CborException If [numerator] is negative, [denominator] is non-positive, or `numerator > denominator` in a strict era.
         */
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

        /**
         * Decodes a complete CBOR [UnitInterval] from [bytes] under [era] rules.
         *
         * Accepts `#6.30([uint, uint])` in all eras, and also accepts untagged definite 2-element arrays
         * in historical eras ([CardanoEra.BYRON] through [CardanoEra.BABBAGE]).
         *
         * @param bytes Complete CBOR-encoded interval payload.
         * @param era Cardano era controlling CBOR decoding, Tag `30` requirement, and strict upper-bound checks.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If [bytes] is malformed, has trailing bytes, or violates [era] interval rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

        /**
         * Decodes a complete CBOR [UnitInterval] from [buffer] under [era] rules, advancing `buffer.position()` to `buffer.limit()`.
         *
         * Accepts `#6.30([uint, uint])` in all eras, and also accepts untagged definite 2-element arrays
         * in historical eras ([CardanoEra.BYRON] through [CardanoEra.BABBAGE]).
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded interval payload.
         * @param era Cardano era controlling CBOR decoding, Tag `30` requirement, and strict upper-bound checks.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If [buffer] is malformed, has trailing bytes, or violates [era] interval rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era)

        /**
         * Decodes the first CBOR [UnitInterval] from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * Accepts `#6.30([uint, uint])` in all eras, and also accepts untagged definite 2-element arrays
         * in historical eras ([CardanoEra.BYRON] through [CardanoEra.BABBAGE]).
         *
         * @param bytes CBOR bytes starting with an interval item.
         * @param era Cardano era controlling CBOR decoding, Tag `30` requirement, and strict upper-bound checks.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If the leading item is malformed or violates [era] interval rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era)

        /**
         * Decodes the first CBOR [UnitInterval] from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
         *
         * Accepts `#6.30([uint, uint])` in all eras, and also accepts untagged definite 2-element arrays
         * in historical eras ([CardanoEra.BYRON] through [CardanoEra.BABBAGE]).
         *
         * @param buffer Readable buffer starting with an interval item.
         * @param era Cardano era controlling CBOR decoding, Tag `30` requirement, and strict upper-bound checks.
         * @return Decoded reduced [UnitInterval].
         * @throws CborException If the leading item is malformed or violates [era] interval rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era)

        /**
         * Converts a [CborDataItem] into a [UnitInterval] under [era] validation rules.
         *
         * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
         * permitting untagged definite 2-element `[uint, uint]` arrays in [CardanoEra.BYRON] through
         * [CardanoEra.BABBAGE]. Rejects chunked arrays, non-uint elements, non-positive denominators, and
         * (when [CardanoEra.enforceStrictUnitInterval] is `true`) values where `numerator > denominator`.
         *
         * @param item CBOR data item representing a tagged or historically untagged rational pair.
         * @param era Cardano era controlling Tag `30` and upper-bound enforcement.
         * @return Converted reduced [UnitInterval].
         * @throws CborException If [item] violates tag, array, integer, denominator, or upper-bound constraints.
         */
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
 * non-negative rational (`0 <= numerator <= 2^64 - 1` and `1 <= denominator <= 2^64 - 1`).
 *
 * When decoding, [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA] require CBOR Tag `30` (`#6.30`),
 * whereas [CardanoEra.BYRON] through [CardanoEra.BABBAGE] also accept untagged definite 2-element
 * `[uint, uint]` arrays.
 *
 * @constructor Creates a reduced [NonNegativeInterval] enforcing unsigned 64-bit bounds and `denominator > 0`.
 * @param numerator Non-negative numerator (`0 <= numerator <= 2^64 - 1`).
 * @param denominator Positive denominator (`1 <= denominator <= 2^64 - 1`).
 * @throws CborException If `numerator` or `denominator` is outside unsigned 64-bit bounds or `denominator` is non-positive.
 */
public class NonNegativeInterval
    @Throws(CborException::class)
    constructor(
        numerator: BigInteger,
        denominator: BigInteger,
    ) : Comparable<NonNegativeInterval> {
        /**
         * Reduced non-negative numerator (`0` when this interval is zero; otherwise coprime with `denominator`).
         */
        public val numerator: BigInteger

        /**
         * Reduced positive denominator (`1` when `numerator` is zero; otherwise coprime with `numerator`).
         */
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

        /**
         * Creates a reduced [NonNegativeInterval] from signed 64-bit integers.
         *
         * @param numerator Non-negative numerator.
         * @param denominator Positive denominator.
         * @throws CborException If `numerator` is negative or `denominator` is non-positive.
         */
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

        /**
         * Converts this interval into a general [CborRational].
         *
         * @return Equivalent [CborRational] with the same reduced [numerator] and [denominator].
         * @throws CborException If constructing the [CborRational] fails.
         */
        @Throws(CborException::class)
        public fun toRational(): CborRational = CborRational(numerator, denominator)

        /**
         * Converts this interval into a [BigDecimal] using [mathContext].
         *
         * @param mathContext Precision and rounding mode for the decimal division.
         * @return Decimal approximation of `numerator / denominator`.
         */
        @JvmOverloads
        public fun toBigDecimal(mathContext: MathContext = MathContext.DECIMAL128): BigDecimal =
            rationalToBigDecimal(numerator, denominator, mathContext)

        /**
         * Converts this interval into an IEEE 754 `Double` approximation.
         *
         * Preserves strict inequality relative to `1.0` when `numerator < denominator` or `numerator > denominator`.
         *
         * @return Floating-point approximation of `numerator / denominator`.
         */
        public fun toDouble(): Double = rationalToDouble(numerator, denominator)

        /**
         * Compares this interval numerically to [other] using exact cross-multiplication.
         *
         * @param other Interval to compare against.
         * @return Negative, zero, or positive integer as this rational is less than, equal to, or greater than [other].
         */
        override fun compareTo(other: NonNegativeInterval): Int =
            comparePositiveFractions(numerator, denominator, other.numerator, other.denominator)

        /**
         * Converts this interval into a CBOR Tag `30` (`#6.30([numerator, denominator])`) [CborArray].
         *
         * @return Definite 2-element [CborArray] tagged with [CborTag.RATIONAL].
         * @throws CborException If encoding the integer components fails.
         */
        @Throws(CborException::class)
        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(CborInteger(numerator), CborInteger(denominator)),
                tag = CborTag(CborTag.RATIONAL),
            )

        /**
         * Appends this interval encoded under [era] rules into [buffer] without flipping its cursor.
         *
         * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
         *
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @param era Cardano era supplying the encoder configuration.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            buffer: LongByteBuffer? = null,
            era: CardanoEra = CardanoEra.CONWAY,
        ): LongByteBuffer = appendEncodedBytes(buffer, encodeToByteArray(era))

        /**
         * Encodes this interval as a CBOR Tag `30` (`#6.30([uint, positive_int])`) byte array under [era] rules.
         *
         * @param era Cardano era supplying the encoder configuration.
         * @return Encoded CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
            Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

        /**
         * Compares this interval to [other] by reduced [numerator] and [denominator] equality.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [NonNegativeInterval] representing the same rational value, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NonNegativeInterval) return false
            return numerator == other.numerator && denominator == other.denominator
        }

        /**
         * Computes a hash code from the reduced [numerator] and [denominator].
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

        /**
         * Returns a string representation of this interval in `NonNegativeInterval(numerator / denominator)` form.
         *
         * @return Human-readable rational representation.
         */
        override fun toString(): String = "NonNegativeInterval($numerator / $denominator)"

        /**
         * Constants, factories, and CBOR decoders for [NonNegativeInterval].
         */
        public companion object {
            /**
             * CBOR semantic tag number (`30`) for rational numbers (`#6.30`).
             */
            public const val TAG: Long = CborTag.RATIONAL

            /**
             * Constant representing `0 / 1`.
             */
            @JvmField
            public val ZERO: NonNegativeInterval = NonNegativeInterval(0L, 1L)

            /**
             * Creates a reduced [NonNegativeInterval] from arbitrary-precision integers within unsigned 64-bit bounds.
             *
             * @param numerator Non-negative numerator (`0 <= numerator <= 2^64 - 1`).
             * @param denominator Positive denominator (`1 <= denominator <= 2^64 - 1`).
             * @return Reduced [NonNegativeInterval].
             * @throws CborException If [numerator] or [denominator] is outside unsigned 64-bit bounds or [denominator] is non-positive.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: BigInteger,
                denominator: BigInteger,
            ): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

            /**
             * Creates a reduced [NonNegativeInterval] from signed 64-bit integers.
             *
             * @param numerator Non-negative numerator.
             * @param denominator Positive denominator.
             * @return Reduced [NonNegativeInterval].
             * @throws CborException If [numerator] is negative or [denominator] is non-positive.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: Long,
                denominator: Long,
            ): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

            /**
             * Decodes a complete CBOR [NonNegativeInterval] from [bytes] under [era] rules.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param bytes Complete CBOR-encoded interval payload.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [NonNegativeInterval].
             * @throws CborException If [bytes] is malformed, has trailing bytes, or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

            /**
             * Decodes a complete CBOR [NonNegativeInterval] from [buffer] under [era] rules, advancing `buffer.position()` to `buffer.limit()`.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded interval payload.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [NonNegativeInterval].
             * @throws CborException If [buffer] is malformed, has trailing bytes, or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era)

            /**
             * Decodes the first CBOR [NonNegativeInterval] from [bytes] under [era] rules, ignoring trailing bytes.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param bytes CBOR bytes starting with an interval item.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [NonNegativeInterval].
             * @throws CborException If the leading item is malformed or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era)

            /**
             * Decodes the first CBOR [NonNegativeInterval] from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param buffer Readable buffer starting with an interval item.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [NonNegativeInterval].
             * @throws CborException If the leading item is malformed or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.CONWAY,
            ): NonNegativeInterval = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era)

            /**
             * Converts a [CborDataItem] into a [NonNegativeInterval] under [era] validation rules.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * permitting untagged definite 2-element `[uint, uint]` arrays in [CardanoEra.BYRON] through
             * [CardanoEra.BABBAGE]. Rejects chunked arrays, non-uint elements, and non-positive denominators.
             *
             * @param item CBOR data item representing a tagged or historically untagged rational pair.
             * @param era Cardano era controlling Tag `30` enforcement.
             * @return Converted reduced [NonNegativeInterval].
             * @throws CborException If [item] violates tag, array, integer, or positive-denominator constraints.
             */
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
 * Cardano CDDL `positive_interval = #6.30([positive_int, positive_int])` representing a reduced coprime
 * positive rational (`1 <= numerator <= 2^64 - 1` and `1 <= denominator <= 2^64 - 1`).
 *
 * Used in Conway and Dijkstra `refScript` cost multipliers and Peras healing factors. When decoding,
 * [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA] require CBOR Tag `30` (`#6.30`), whereas
 * [CardanoEra.BYRON] through [CardanoEra.BABBAGE] also accept untagged definite 2-element
 * `[uint, uint]` arrays.
 *
 * @constructor Creates a reduced [PositiveInterval] enforcing unsigned 64-bit bounds and positive numerator and denominator.
 * @param numerator Positive numerator (`1 <= numerator <= 2^64 - 1`).
 * @param denominator Positive denominator (`1 <= denominator <= 2^64 - 1`).
 * @throws CborException If `numerator` or `denominator` is non-positive or exceeds `2^64 - 1`.
 */
public class PositiveInterval
    @Throws(CborException::class)
    constructor(
        numerator: BigInteger,
        denominator: BigInteger,
    ) : Comparable<PositiveInterval> {
        /**
         * Reduced positive numerator (coprime with `denominator`).
         */
        public val numerator: BigInteger

        /**
         * Reduced positive denominator (coprime with `numerator`).
         */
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

        /**
         * Creates a reduced [PositiveInterval] from positive signed 64-bit integers.
         *
         * @param numerator Positive numerator (`> 0`).
         * @param denominator Positive denominator (`> 0`).
         * @throws CborException If `numerator` or `denominator` is non-positive.
         */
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

        /**
         * Converts this interval into a general [CborRational].
         *
         * @return Equivalent [CborRational] with the same reduced [numerator] and [denominator].
         * @throws CborException If constructing the [CborRational] fails.
         */
        @Throws(CborException::class)
        public fun toRational(): CborRational = CborRational(numerator, denominator)

        /**
         * Widens this strictly positive interval into a [NonNegativeInterval].
         *
         * @return Equivalent [NonNegativeInterval] with the same [numerator] and [denominator].
         * @throws CborException If constructing the [NonNegativeInterval] fails.
         */
        @Throws(CborException::class)
        public fun toNonNegativeInterval(): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

        /**
         * Converts this interval into a [BigDecimal] using [mathContext].
         *
         * @param mathContext Precision and rounding mode for the decimal division.
         * @return Decimal approximation of `numerator / denominator`.
         */
        @JvmOverloads
        public fun toBigDecimal(mathContext: MathContext = MathContext.DECIMAL128): BigDecimal =
            rationalToBigDecimal(numerator, denominator, mathContext)

        /**
         * Converts this interval into an IEEE 754 `Double` approximation.
         *
         * Preserves strict inequality relative to `1.0` when `numerator < denominator` or `numerator > denominator`.
         *
         * @return Floating-point approximation of `numerator / denominator`.
         */
        public fun toDouble(): Double = rationalToDouble(numerator, denominator)

        /**
         * Compares this interval numerically to [other] using exact cross-multiplication.
         *
         * @param other Interval to compare against.
         * @return Negative, zero, or positive integer as this rational is less than, equal to, or greater than [other].
         */
        override fun compareTo(other: PositiveInterval): Int =
            comparePositiveFractions(numerator, denominator, other.numerator, other.denominator)

        /**
         * Converts this interval into a CBOR Tag `30` (`#6.30([numerator, denominator])`) [CborArray].
         *
         * @return Definite 2-element [CborArray] tagged with [CborTag.RATIONAL].
         * @throws CborException If encoding the integer components fails.
         */
        @Throws(CborException::class)
        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(CborInteger(numerator), CborInteger(denominator)),
                tag = CborTag(CborTag.RATIONAL),
            )

        /**
         * Appends this interval encoded under [era] rules into [buffer] without flipping its cursor.
         *
         * If [buffer] is `null`, allocates and returns a new readable [LongByteBuffer] containing the encoded bytes.
         *
         * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
         * @param era Cardano era supplying the encoder configuration.
         * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encode(
            buffer: LongByteBuffer? = null,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): LongByteBuffer = appendEncodedBytes(buffer, encodeToByteArray(era))

        /**
         * Encodes this interval as a CBOR Tag `30` (`#6.30([positive_int, positive_int])`) byte array under [era] rules.
         *
         * @param era Cardano era supplying the encoder configuration.
         * @return Encoded CBOR byte array.
         * @throws CborException If CBOR serialization fails.
         */
        @JvmOverloads
        @Throws(CborException::class)
        public fun encodeToByteArray(era: CardanoEra = CardanoEra.DIJKSTRA): ByteArray =
            Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

        /**
         * Compares this interval to [other] by reduced [numerator] and [denominator] equality.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [PositiveInterval] representing the same rational value, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PositiveInterval) return false
            return numerator == other.numerator && denominator == other.denominator
        }

        /**
         * Computes a hash code from the reduced [numerator] and [denominator].
         *
         * @return Hash code consistent with [equals].
         */
        override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

        /**
         * Returns a string representation of this interval in `PositiveInterval(numerator / denominator)` form.
         *
         * @return Human-readable rational representation.
         */
        override fun toString(): String = "PositiveInterval($numerator / $denominator)"

        /**
         * Constants, factories, and CBOR decoders for [PositiveInterval].
         */
        public companion object {
            /**
             * CBOR semantic tag number (`30`) for rational numbers (`#6.30`).
             */
            public const val TAG: Long = CborTag.RATIONAL

            /**
             * Constant representing `1 / 1`.
             */
            @JvmField
            public val ONE: PositiveInterval = PositiveInterval(1L, 1L)

            /**
             * Creates a reduced [PositiveInterval] from positive arbitrary-precision integers within unsigned 64-bit bounds.
             *
             * @param numerator Positive numerator (`1 <= numerator <= 2^64 - 1`).
             * @param denominator Positive denominator (`1 <= denominator <= 2^64 - 1`).
             * @return Reduced [PositiveInterval].
             * @throws CborException If [numerator] or [denominator] is non-positive or exceeds `2^64 - 1`.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: BigInteger,
                denominator: BigInteger,
            ): PositiveInterval = PositiveInterval(numerator, denominator)

            /**
             * Creates a reduced [PositiveInterval] from positive signed 64-bit integers.
             *
             * @param numerator Positive numerator (`> 0`).
             * @param denominator Positive denominator (`> 0`).
             * @return Reduced [PositiveInterval].
             * @throws CborException If [numerator] or [denominator] is non-positive.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun of(
                numerator: Long,
                denominator: Long,
            ): PositiveInterval = PositiveInterval(numerator, denominator)

            /**
             * Decodes a complete CBOR [PositiveInterval] from [bytes] under [era] rules.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param bytes Complete CBOR-encoded interval payload.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [PositiveInterval].
             * @throws CborException If [bytes] is malformed, has trailing bytes, or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

            /**
             * Decodes a complete CBOR [PositiveInterval] from [buffer] under [era] rules, advancing `buffer.position()` to `buffer.limit()`.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded interval payload.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [PositiveInterval].
             * @throws CborException If [buffer] is malformed, has trailing bytes, or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFull(buffer, era.decoderConfig), era)

            /**
             * Decodes the first CBOR [PositiveInterval] from [bytes] under [era] rules, ignoring trailing bytes.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param bytes CBOR bytes starting with an interval item.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [PositiveInterval].
             * @throws CborException If the leading item is malformed or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFirst(bytes, era.decoderConfig).item, era)

            /**
             * Decodes the first CBOR [PositiveInterval] from [buffer] under [era] rules, advancing `buffer.position()` past the consumed item.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * accepting untagged definite 2-element arrays in [CardanoEra.BYRON] through [CardanoEra.BABBAGE].
             *
             * @param buffer Readable buffer starting with an interval item.
             * @param era Cardano era controlling CBOR decoding and Tag `30` enforcement.
             * @return Decoded reduced [PositiveInterval].
             * @throws CborException If the leading item is malformed or violates [era] interval rules.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): PositiveInterval = fromDataItem(Cbor.decodeFirst(buffer, era.decoderConfig), era)

            /**
             * Converts a [CborDataItem] into a [PositiveInterval] under [era] validation rules.
             *
             * Requires CBOR Tag `30` (`#6.30`) in [CardanoEra.CONWAY] and [CardanoEra.DIJKSTRA], while
             * permitting untagged definite 2-element `[uint, uint]` arrays in [CardanoEra.BYRON] through
             * [CardanoEra.BABBAGE]. Rejects chunked arrays, non-uint elements, and non-positive numerators
             * or denominators.
             *
             * @param item CBOR data item representing a tagged or historically untagged rational pair.
             * @param era Cardano era controlling Tag `30` enforcement.
             * @return Converted reduced [PositiveInterval].
             * @throws CborException If [item] violates tag, array, integer, or positivity constraints.
             */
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
