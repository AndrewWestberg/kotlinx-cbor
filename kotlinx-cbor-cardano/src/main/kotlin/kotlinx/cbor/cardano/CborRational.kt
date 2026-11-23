package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborBignum
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborTag
import java.math.BigInteger

/**
 * CBOR Tag `30` rational number (`#6.30([numerator, denominator])`), matching IANA Tag 30
 * and Cardano CDDL `rational_number` / `nonnegative_interval` / `positive_interval`.
 */
class CborRational(
    val numerator: BigInteger,
    val denominator: BigInteger,
) {
    init {
        if (denominator <= BigInteger.ZERO) {
            throw CborException("CborRational denominator must be strictly positive (> 0), got $denominator")
        }
    }

    constructor(
        numerator: Long,
        denominator: Long,
    ) : this(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator))

    fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()

    fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborBignum.encode(numerator, preferBasicInteger = true),
                CborBignum.encode(denominator, preferBasicInteger = true),
            ),
            tag = CborTag(CborTag.RATIONAL),
        )

    @JvmOverloads
    fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
        Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CborRational) return false
        return numerator == other.numerator && denominator == other.denominator
    }

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "CborRational($numerator / $denominator)"

    companion object {
        const val TAG: Long = CborTag.RATIONAL
        private val TAG_ULONG: ULong = CborTag.RATIONAL.toULong()

        @JvmStatic
        fun of(
            numerator: Long,
            denominator: Long,
        ): CborRational = CborRational(numerator, denominator)

        @JvmStatic
        @JvmOverloads
        fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CborRational = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig))

        @JvmStatic
        fun fromDataItem(item: CborDataItem): CborRational {
            val tag = item.tag
            if (tag == null || tag.ulongValue != TAG_ULONG || tag.tag != null) {
                throw CborException("Expected CBOR Tag 30 (#6.30) for CborRational, got tag=$tag on ${item.majorType}")
            }
            val array =
                item as? CborArray
                    ?: throw CborException("CborRational Tag 30 must wrap a CBOR array, got ${item.majorType}")
            if (array.chunked || array.size != 2) {
                throw CborException("CborRational Tag 30 requires a definite 2-element array, got size=${array.size} chunked=${array.chunked}")
            }
            val num = CborBignum.decode(array[0])
            val den = CborBignum.decode(array[1])
            if (den <= BigInteger.ZERO) {
                throw CborException("CborRational denominator must be strictly positive (> 0), got $den")
            }
            return CborRational(num, den)
        }
    }
}

/**
 * Cardano CDDL `unit_interval = #6.30([uint, uint])` representing a bounded rational in `[0, 1]`
 * (enforcing `denominator > 0` and `0 <= numerator <= denominator`).
 */
class UnitInterval(
    val numerator: BigInteger,
    val denominator: BigInteger,
) {
    init {
        if (numerator < BigInteger.ZERO || numerator > CborInteger.MAX_VALUE) {
            throw CborException("UnitInterval numerator must be in 0..2^64-1, got $numerator")
        }
        if (denominator <= BigInteger.ZERO || denominator > CborInteger.MAX_VALUE) {
            throw CborException("UnitInterval denominator must be in 1..2^64-1, got $denominator")
        }
        if (numerator > denominator) {
            throw CborException("UnitInterval requires numerator <= denominator, got $numerator / $denominator")
        }
    }

    constructor(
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
    )

    fun toRational(): CborRational = CborRational(numerator, denominator)

    fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()

    fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(CborInteger(numerator), CborInteger(denominator)),
            tag = CborTag(CborTag.RATIONAL),
        )

    @JvmOverloads
    fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
        Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UnitInterval) return false
        return numerator == other.numerator && denominator == other.denominator
    }

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "UnitInterval($numerator / $denominator)"

    companion object {
        const val TAG: Long = CborTag.RATIONAL
        private val TAG_ULONG: ULong = CborTag.RATIONAL.toULong()

        @JvmField
        val ZERO = UnitInterval(0L, 1L)

        @JvmField
        val ONE = UnitInterval(1L, 1L)

        @JvmStatic
        fun of(
            numerator: Long,
            denominator: Long,
        ): UnitInterval = UnitInterval(numerator, denominator)

        @JvmStatic
        @JvmOverloads
        fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig), era)

        @JvmStatic
        @JvmOverloads
        fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): UnitInterval {
            val tag = item.tag
            if (tag == null || tag.ulongValue != TAG_ULONG || tag.tag != null) {
                throw CborException("Expected CBOR Tag 30 (#6.30) for UnitInterval, got tag=$tag on ${item.majorType}")
            }
            val array =
                item as? CborArray
                    ?: throw CborException("UnitInterval Tag 30 must wrap a CBOR array, got ${item.majorType}")
            if (array.chunked || array.size != 2) {
                throw CborException("UnitInterval Tag 30 requires a definite 2-element array, got size=${array.size} chunked=${array.chunked}")
            }
            val numItem = array[0]
            val denItem = array[1]
            if (numItem !is CborInteger || numItem.tag != null || numItem.majorType != CborMajorType.POSITIVE_INTEGER) {
                throw CborException("UnitInterval numerator must be an untagged unsigned 64-bit integer, got $numItem")
            }
            if (denItem !is CborInteger || denItem.tag != null || denItem.majorType != CborMajorType.POSITIVE_INTEGER) {
                throw CborException("UnitInterval denominator must be an untagged unsigned 64-bit integer, got $denItem")
            }
            val num = numItem.value
            val den = denItem.value
            if (den <= BigInteger.ZERO) {
                throw CborException("UnitInterval denominator must be > 0, got $den")
            }
            if (era.enforceStrictUnitInterval && num > den) {
                throw CborException("$era UnitInterval requires numerator <= denominator, got $num / $den")
            }
            return if (num <= den) {
                UnitInterval(num, den)
            } else {
                // Permissive pre-Conway fallback clamps only if caller explicitly requested UnitInterval;
                // use CborRational or NonNegativeInterval for general > 1 intervals (`positive_interval` / `nonnegative_interval`).
                throw CborException("UnitInterval value $num / $den exceeds 1; use CborRational or NonNegativeInterval for intervals > 1")
            }
        }
    }
}

/**
 * Cardano CDDL `nonnegative_interval = #6.30([uint, positive_int])` representing a non-negative
 * bounded-width rational (`0 <= numerator <= 2^64-1` and `1 <= denominator <= 2^64-1`).
 */
class NonNegativeInterval(
    val numerator: BigInteger,
    val denominator: BigInteger,
) {
    init {
        if (numerator < BigInteger.ZERO || numerator > CborInteger.MAX_VALUE) {
            throw CborException("NonNegativeInterval numerator must be in 0..2^64-1, got $numerator")
        }
        if (denominator <= BigInteger.ZERO || denominator > CborInteger.MAX_VALUE) {
            throw CborException("NonNegativeInterval denominator must be in 1..2^64-1, got $denominator")
        }
    }

    constructor(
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

    fun toRational(): CborRational = CborRational(numerator, denominator)

    fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()

    fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(CborInteger(numerator), CborInteger(denominator)),
            tag = CborTag(CborTag.RATIONAL),
        )

    @JvmOverloads
    fun encodeToByteArray(era: CardanoEra = CardanoEra.CONWAY): ByteArray =
        Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NonNegativeInterval) return false
        return numerator == other.numerator && denominator == other.denominator
    }

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "NonNegativeInterval($numerator / $denominator)"

    companion object {
        const val TAG: Long = CborTag.RATIONAL

        @JvmField
        val ZERO = NonNegativeInterval(0L, 1L)

        @JvmStatic
        fun of(
            numerator: Long,
            denominator: Long,
        ): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

        @JvmStatic
        @JvmOverloads
        fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): NonNegativeInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig))

        @JvmStatic
        fun fromDataItem(item: CborDataItem): NonNegativeInterval {
            val (num, den) = decodeUint64RationalPair(item, "NonNegativeInterval")
            if (den <= BigInteger.ZERO) {
                throw CborException("NonNegativeInterval denominator must be > 0, got $den")
            }
            return NonNegativeInterval(num, den)
        }
    }
}

/**
 * Cardano CDDL `positive_interval = #6.30([positive_int, positive_int])` (used in Conway/Dijkstra
 * `refScript` cost multiplier and Peras healing factor) enforcing `1 <= numerator <= 2^64-1` and
 * `1 <= denominator <= 2^64-1`.
 */
class PositiveInterval(
    val numerator: BigInteger,
    val denominator: BigInteger,
) {
    init {
        if (numerator <= BigInteger.ZERO || numerator > CborInteger.MAX_VALUE) {
            throw CborException("PositiveInterval numerator must be in 1..2^64-1, got $numerator")
        }
        if (denominator <= BigInteger.ZERO || denominator > CborInteger.MAX_VALUE) {
            throw CborException("PositiveInterval denominator must be in 1..2^64-1, got $denominator")
        }
    }

    constructor(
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

    fun toRational(): CborRational = CborRational(numerator, denominator)

    fun toNonNegativeInterval(): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

    fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()

    fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(CborInteger(numerator), CborInteger(denominator)),
            tag = CborTag(CborTag.RATIONAL),
        )

    @JvmOverloads
    fun encodeToByteArray(era: CardanoEra = CardanoEra.DIJKSTRA): ByteArray =
        Cbor.encodeToByteArray(toDataItem(), era.encoderConfig)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PositiveInterval) return false
        return numerator == other.numerator && denominator == other.denominator
    }

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "PositiveInterval($numerator / $denominator)"

    companion object {
        const val TAG: Long = CborTag.RATIONAL

        @JvmField
        val ONE = PositiveInterval(1L, 1L)

        @JvmStatic
        fun of(
            numerator: Long,
            denominator: Long,
        ): PositiveInterval = PositiveInterval(numerator, denominator)

        @JvmStatic
        @JvmOverloads
        fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): PositiveInterval = fromDataItem(Cbor.decodeFull(bytes, era.decoderConfig))

        @JvmStatic
        fun fromDataItem(item: CborDataItem): PositiveInterval {
            val (num, den) = decodeUint64RationalPair(item, "PositiveInterval")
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

private fun decodeUint64RationalPair(
    item: CborDataItem,
    typeName: String,
): Pair<BigInteger, BigInteger> {
    val tag = item.tag
    if (tag == null || tag.ulongValue != CborTag.RATIONAL.toULong() || tag.tag != null) {
        throw CborException("Expected CBOR Tag 30 (#6.30) for $typeName, got tag=$tag on ${item.majorType}")
    }
    val array =
        item as? CborArray
            ?: throw CborException("$typeName Tag 30 must wrap a CBOR array, got ${item.majorType}")
    if (array.chunked || array.size != 2) {
        throw CborException("$typeName Tag 30 requires a definite 2-element array, got size=${array.size} chunked=${array.chunked}")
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
