package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * RFC 8949 section 3.4.1 (`Tag 0` standard RFC 3339 date/time string) and section 3.4.2
 * (`Tag 1` epoch-based numerical date/time) bidirectional codec.
 */
public object CborDateTime {
    public const val STANDARD_TAG: Long = CborTag.STANDARD_DATE_TIME
    public const val EPOCH_TAG: Long = CborTag.EPOCH_DATE_TIME

    private val STANDARD_TAG_ULONG: ULong = CborTag.STANDARD_DATE_TIME.toULong()
    private val EPOCH_TAG_ULONG: ULong = CborTag.EPOCH_DATE_TIME.toULong()
    private val MIN_INSTANT_EPOCH_SECOND: BigInteger = BigInteger.valueOf(Instant.MIN.epochSecond)
    private val MAX_INSTANT_EPOCH_SECOND: BigInteger = BigInteger.valueOf(Instant.MAX.epochSecond)
    private val MIN_INSTANT_DECIMAL: BigDecimal = BigDecimal.valueOf(Instant.MIN.epochSecond)
    private val MAX_INSTANT_DECIMAL: BigDecimal =
        BigDecimal.valueOf(Instant.MAX.epochSecond).add(BigDecimal.valueOf(Instant.MAX.nano.toLong(), 9))
    private val MIN_EPOCH_DOUBLE: Double =
        Instant.MIN.epochSecond.toDouble().let { d -> if (BigDecimal(d) < MIN_INSTANT_DECIMAL) Math.nextUp(d) else d }
    private val MAX_EPOCH_DOUBLE: Double =
        MAX_INSTANT_DECIMAL.toDouble().let { d -> if (BigDecimal(d) > MAX_INSTANT_DECIMAL) Math.nextDown(d) else d }

    /**
     * Encodes [instant] as a `Tag 0` RFC 3339 UTC date/time [CborTextString] (`YYYY-MM-DDTHH:MM:SS[.frac]Z`).
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeStandardDateTime(
        instant: Instant,
        enclosingTag: CborTag? = null,
    ): CborTextString = encodeStandardDateTime(instant.atOffset(ZoneOffset.UTC), enclosingTag)

    /**
     * Encodes [dateTime] as a `Tag 0` RFC 3339 date/time [CborTextString] preserving [OffsetDateTime.getOffset].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeStandardDateTime(
        dateTime: OffsetDateTime,
        enclosingTag: CborTag? = null,
    ): CborTextString {
        val formatted = formatRfc3339(dateTime)
        return CborTextString(formatted, tag = CborTag(STANDARD_TAG_ULONG, enclosingTag))
    }

    /** Encodes [instant] as `Tag 0` CBOR bytes according to [config]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeStandardDateTimeToByteArray(
        instant: Instant,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): ByteArray = Cbor.encodeToByteArray(encodeStandardDateTime(instant, enclosingTag), config)

    /** Encodes [dateTime] as `Tag 0` CBOR bytes according to [config]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeStandardDateTimeToByteArray(
        dateTime: OffsetDateTime,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): ByteArray = Cbor.encodeToByteArray(encodeStandardDateTime(dateTime, enclosingTag), config)

    /**
     * Encodes [instant] as a `Tag 1` epoch date/time item:
     * emits [CborInteger] when `instant.nano == 0` and IEEE 754 binary64 [CborFloat] otherwise.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEpochDateTime(
        instant: Instant,
        enclosingTag: CborTag? = null,
    ): CborDataItem {
        val epochTag = CborTag(EPOCH_TAG_ULONG, enclosingTag)
        if (instant.nano == 0) {
            return CborInteger(instant.epochSecond, tag = epochTag)
        }
        val secondsDouble =
            BigDecimal.valueOf(instant.epochSecond)
                .add(BigDecimal.valueOf(instant.nano.toLong(), 9))
                .toDouble()
        if (!secondsDouble.isFinite()) {
            throw CborException("Epoch timestamp $instant cannot be represented as a finite IEEE 754 float")
        }
        val clampedSeconds = secondsDouble.coerceIn(MIN_EPOCH_DOUBLE, MAX_EPOCH_DOUBLE)
        return CborFloat(clampedSeconds, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, tag = epochTag)
    }

    /** Encodes [dateTime] as a `Tag 1` epoch date/time item via [OffsetDateTime.toInstant]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEpochDateTime(
        dateTime: OffsetDateTime,
        enclosingTag: CborTag? = null,
    ): CborDataItem = encodeEpochDateTime(dateTime.toInstant(), enclosingTag)

    /** Encodes integral [epochSeconds] as a `Tag 1` [CborInteger]. */
    @JvmStatic
    @JvmOverloads
    public fun encodeEpochDateTime(
        epochSeconds: Long,
        enclosingTag: CborTag? = null,
    ): CborInteger = CborInteger(epochSeconds, tag = CborTag(EPOCH_TAG_ULONG, enclosingTag))

    /**
     * Encodes floating-point [epochSeconds] as a `Tag 1` [CborFloat], rejecting `NaN` and `Infinity`
     * with [CborException].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEpochDateTime(
        epochSeconds: Double,
        enclosingTag: CborTag? = null,
    ): CborFloat {
        if (!epochSeconds.isFinite()) {
            throw CborException("Tag 1 epoch date-time float must be finite, got $epochSeconds")
        }
        return CborFloat(
            epochSeconds,
            CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
            tag = CborTag(EPOCH_TAG_ULONG, enclosingTag),
        )
    }

    /** Encodes [instant] as `Tag 1` CBOR bytes according to [config]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEpochDateTimeToByteArray(
        instant: Instant,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): ByteArray = Cbor.encodeToByteArray(encodeEpochDateTime(instant, enclosingTag), config)

    /** Encodes [dateTime] as `Tag 1` CBOR bytes according to [config]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun encodeEpochDateTimeToByteArray(
        dateTime: OffsetDateTime,
        config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
        enclosingTag: CborTag? = null,
    ): ByteArray = Cbor.encodeToByteArray(encodeEpochDateTime(dateTime, enclosingTag), config)

    /** Returns `true` if [item] is an unenclosed `Tag 0` or `Tag 1` item representing a valid decodable [Instant]. */
    @JvmStatic
    public fun isDateTime(item: CborDataItem): Boolean = decodeInstantOrNull(item) != null

    /** Decodes a `Tag 0` RFC 3339 CBOR item into an [OffsetDateTime]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeStandardOffsetDateTime(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): OffsetDateTime {
        requireExpectedTag(item, STANDARD_TAG_ULONG, "Tag 0 standard date-time", ignoreOuterTags)
        val textItem =
            item as? CborTextString
                ?: throw CborException("Tag 0 standard date-time requires a text string payload, got ${item.majorType}")
        val text = textItem.value
        return parseRfc3339(text) { localDate, hour, minute, clampedSecond, nano, offsetSeconds ->
            val offset =
                try {
                    ZoneOffset.ofTotalSeconds(offsetSeconds)
                } catch (e: DateTimeException) {
                    throw CborException("RFC 3339 Tag 0 numeric offset exceeds supported ZoneOffset range in '$text'", e)
                }
            OffsetDateTime.of(localDate, LocalTime.of(hour, minute, clampedSecond, nano), offset)
        }
    }

    /** Decodes `Tag 0` CBOR wire [bytes] into an [OffsetDateTime]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeStandardOffsetDateTime(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
    ): OffsetDateTime = decodeStandardOffsetDateTime(Cbor.decodeFull(bytes, config), ignoreOuterTags)

    /** Decodes a `Tag 0` RFC 3339 CBOR item into an [Instant]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeStandardInstant(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): Instant {
        requireExpectedTag(item, STANDARD_TAG_ULONG, "Tag 0 standard date-time", ignoreOuterTags)
        val textItem =
            item as? CborTextString
                ?: throw CborException("Tag 0 standard date-time requires a text string payload, got ${item.majorType}")
        return parseRfc3339(textItem.value) { localDate, hour, minute, clampedSecond, nano, offsetSeconds ->
            val utcEpochSecond =
                localDate.toEpochDay() * 86_400L +
                    hour * 3_600L +
                    minute * 60L +
                    clampedSecond -
                    offsetSeconds
            Instant.ofEpochSecond(utcEpochSecond, nano.toLong())
        }
    }

    /** Decodes `Tag 0` CBOR wire [bytes] into an [Instant]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeStandardInstant(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
    ): Instant = decodeStandardInstant(Cbor.decodeFull(bytes, config), ignoreOuterTags)

    /** Decodes a `Tag 1` epoch numerical CBOR item into an [Instant]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEpochInstant(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): Instant {
        requireExpectedTag(item, EPOCH_TAG_ULONG, "Tag 1 epoch date-time", ignoreOuterTags)
        return when (item) {
            is CborInteger -> {
                val value = item.value
                if (value < MIN_INSTANT_EPOCH_SECOND || value > MAX_INSTANT_EPOCH_SECOND) {
                    throw CborException("Tag 1 epoch integer $value is outside supported Instant range")
                }
                try {
                    Instant.ofEpochSecond(value.longValueExact())
                } catch (e: DateTimeException) {
                    throw CborException("Tag 1 epoch integer $value is outside supported Instant range", e)
                }
            }
            is CborFloat -> epochDoubleToInstant(item.value)
            else -> throw CborException("Tag 1 epoch date-time requires an integer or floating-point payload, got ${item.majorType}")
        }
    }

    /** Decodes `Tag 1` CBOR wire [bytes] into an [Instant]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeEpochInstant(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
    ): Instant = decodeEpochInstant(Cbor.decodeFull(bytes, config), ignoreOuterTags)

    /**
     * Decodes either a `Tag 0` RFC 3339 text string or a `Tag 1` epoch integer/float into an [Instant].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeInstant(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): Instant {
        val innerTag =
            item.tag ?: throw CborException("Expected Tag 0 or Tag 1 date-time item, got untagged ${item.majorType}")
        return when (innerTag.ulongValue) {
            STANDARD_TAG_ULONG -> decodeStandardInstant(item, ignoreOuterTags)
            EPOCH_TAG_ULONG -> decodeEpochInstant(item, ignoreOuterTags)
            else -> throw CborException("Expected Tag 0 or Tag 1 date-time item, got tag ${innerTag.ulongValue} on ${item.majorType}")
        }
    }

    /** Decodes either `Tag 0` or `Tag 1` CBOR wire [bytes] into an [Instant]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeInstant(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
    ): Instant = decodeInstant(Cbor.decodeFull(bytes, config), ignoreOuterTags)

    /** Decodes [item] as an [Instant] if it is a valid `Tag 0` or `Tag 1` date-time, or returns `null`. */
    @JvmStatic
    @JvmOverloads
    public fun decodeInstantOrNull(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): Instant? =
        try {
            decodeInstant(item, ignoreOuterTags)
        } catch (_: CborException) {
            null
        }

    /**
     * Decodes either a `Tag 0` RFC 3339 text string (preserving its UTC offset) or a `Tag 1` epoch
     * integer/float (at [ZoneOffset.UTC]) into an [OffsetDateTime].
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeOffsetDateTime(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): OffsetDateTime {
        val innerTag =
            item.tag ?: throw CborException("Expected Tag 0 or Tag 1 date-time item, got untagged ${item.majorType}")
        return when (innerTag.ulongValue) {
            STANDARD_TAG_ULONG -> decodeStandardOffsetDateTime(item, ignoreOuterTags)
            EPOCH_TAG_ULONG -> decodeEpochInstant(item, ignoreOuterTags).atOffset(ZoneOffset.UTC)
            else -> throw CborException("Expected Tag 0 or Tag 1 date-time item, got tag ${innerTag.ulongValue} on ${item.majorType}")
        }
    }

    /** Decodes either `Tag 0` or `Tag 1` CBOR wire [bytes] into an [OffsetDateTime]. */
    @JvmStatic
    @JvmOverloads
    @Throws(CborException::class)
    public fun decodeOffsetDateTime(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ignoreOuterTags: Boolean = false,
    ): OffsetDateTime = decodeOffsetDateTime(Cbor.decodeFull(bytes, config), ignoreOuterTags)

    /** Decodes [item] as an [OffsetDateTime] if it is a valid `Tag 0` or `Tag 1` date-time, or returns `null`. */
    @JvmStatic
    @JvmOverloads
    public fun decodeOffsetDateTimeOrNull(
        item: CborDataItem,
        ignoreOuterTags: Boolean = false,
    ): OffsetDateTime? =
        try {
            decodeOffsetDateTime(item, ignoreOuterTags)
        } catch (_: CborException) {
            null
        }

    private fun requireExpectedTag(
        item: CborDataItem,
        expectedTag: ULong,
        label: String,
        ignoreOuterTags: Boolean,
    ) {
        val innerTag = item.tag ?: throw CborException("Expected $label, got untagged ${item.majorType}")
        if (innerTag.ulongValue != expectedTag) {
            throw CborException("Expected $label, got tag ${innerTag.ulongValue} on ${item.majorType}")
        }
        if (!ignoreOuterTags && innerTag.tag != null) {
            throw CborException("Unexpected outer tag ${innerTag.tag.ulongValue} enclosing $label")
        }
    }

    private fun epochDoubleToInstant(value: Double): Instant {
        if (!value.isFinite()) {
            throw CborException("Tag 1 epoch date-time float must be finite, got $value")
        }
        if (value < MIN_EPOCH_DOUBLE || value > MAX_EPOCH_DOUBLE) {
            throw CborException("Tag 1 epoch float $value is outside supported Instant range")
        }
        if (value == 0.0) return Instant.EPOCH
        try {
            val bd = BigDecimal(value)
            val floorSecondsBig = bd.setScale(0, RoundingMode.FLOOR)
            var seconds = floorSecondsBig.longValueExact()
            var nanos =
                bd.subtract(floorSecondsBig)
                    .movePointRight(9)
                    .setScale(0, RoundingMode.HALF_EVEN)
                    .longValueExact()
            if (nanos >= 1_000_000_000L) {
                seconds = Math.addExact(seconds, 1L)
                nanos -= 1_000_000_000L
            }
            return Instant.ofEpochSecond(seconds, nanos)
        } catch (e: ArithmeticException) {
            throw CborException("Tag 1 epoch float $value is outside supported Instant range", e)
        } catch (e: DateTimeException) {
            throw CborException("Tag 1 epoch float $value is outside supported Instant range", e)
        }
    }

    private fun formatRfc3339(dateTime: OffsetDateTime): String {
        val year = dateTime.year
        if (year !in 0..9999) {
            throw CborException("RFC 3339 Tag 0 year must be in 0000..9999, got $year; use Tag 1 epoch date-time instead")
        }
        val totalOffsetSeconds = dateTime.offset.totalSeconds
        if (totalOffsetSeconds % 60 != 0) {
            throw CborException("RFC 3339 Tag 0 offset must not contain sub-minute seconds: ${dateTime.offset}")
        }
        val sb = StringBuilder(35)
        appendFixedDigits(sb, year, 4)
        sb.append('-')
        appendFixedDigits(sb, dateTime.monthValue, 2)
        sb.append('-')
        appendFixedDigits(sb, dateTime.dayOfMonth, 2)
        sb.append('T')
        appendFixedDigits(sb, dateTime.hour, 2)
        sb.append(':')
        appendFixedDigits(sb, dateTime.minute, 2)
        sb.append(':')
        appendFixedDigits(sb, dateTime.second, 2)
        val nano = dateTime.nano
        if (nano != 0) {
            sb.append('.')
            val startIdx = sb.length
            appendFixedDigits(sb, nano, 9)
            var trimEnd = sb.length
            while (trimEnd > startIdx + 1 && sb[trimEnd - 1] == '0') {
                trimEnd--
            }
            sb.setLength(trimEnd)
        }
        if (totalOffsetSeconds == 0) {
            sb.append('Z')
        } else {
            val absMinutes = kotlin.math.abs(totalOffsetSeconds) / 60
            sb.append(if (totalOffsetSeconds < 0) '-' else '+')
            appendFixedDigits(sb, absMinutes / 60, 2)
            sb.append(':')
            appendFixedDigits(sb, absMinutes % 60, 2)
        }
        return sb.toString()
    }

    private fun appendFixedDigits(
        sb: StringBuilder,
        value: Int,
        width: Int,
    ) {
        val str = value.toString()
        repeat(width - str.length) { sb.append('0') }
        sb.append(str)
    }

    private inline fun <T> parseRfc3339(
        text: String,
        onParsed: (
            localDate: LocalDate,
            hour: Int,
            minute: Int,
            clampedSecond: Int,
            nano: Int,
            offsetSeconds: Int,
        ) -> T,
    ): T {
        if (text.length < 20) {
            throw CborException("Invalid RFC 3339 Tag 0 date-time string: '$text'")
        }
        val year = parseAsciiDigits(text, 0, 4)
        if (text[4] != '-') throw CborException("Invalid RFC 3339 Tag 0 date-time separator at index 4 in '$text'")
        val month = parseAsciiDigits(text, 5, 2)
        if (text[7] != '-') throw CborException("Invalid RFC 3339 Tag 0 date-time separator at index 7 in '$text'")
        val day = parseAsciiDigits(text, 8, 2)
        if (text[10] != 'T') {
            throw CborException("Invalid RFC 3339 Tag 0 date-time 'T' separator at index 10 in '$text'")
        }
        val hour = parseAsciiDigits(text, 11, 2)
        if (text[13] != ':') throw CborException("Invalid RFC 3339 Tag 0 time separator at index 13 in '$text'")
        val minute = parseAsciiDigits(text, 14, 2)
        if (text[16] != ':') throw CborException("Invalid RFC 3339 Tag 0 time separator at index 16 in '$text'")
        val second = parseAsciiDigits(text, 17, 2)

        if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) {
            throw CborException("Invalid RFC 3339 Tag 0 time field out of range in '$text'")
        }

        var idx = 19
        var nano = 0
        if (idx < text.length && text[idx] == '.') {
            idx++
            val fracStart = idx
            var scale = 100_000_000
            while (idx < text.length && text[idx] in '0'..'9') {
                val digit = text[idx] - '0'
                if (scale > 0) {
                    nano += digit * scale
                    scale /= 10
                }
                idx++
            }
            if (idx == fracStart) {
                throw CborException("RFC 3339 Tag 0 fractional seconds require at least one digit in '$text'")
            }
        }

        if (idx >= text.length) {
            throw CborException("Missing RFC 3339 Tag 0 UTC offset in '$text'")
        }

        val offsetSeconds: Int =
            when (val tzChar = text[idx]) {
                'Z' -> {
                    if (idx + 1 != text.length) {
                        throw CborException("Trailing characters after 'Z' in RFC 3339 Tag 0 date-time '$text'")
                    }
                    0
                }
                '+', '-' -> {
                    if (text.length - idx != 6 || text[idx + 3] != ':') {
                        throw CborException("Invalid RFC 3339 Tag 0 numeric offset in '$text'")
                    }
                    val offHour = parseAsciiDigits(text, idx + 1, 2)
                    val offMin = parseAsciiDigits(text, idx + 4, 2)
                    if (offHour !in 0..23 || offMin !in 0..59) {
                        throw CborException("RFC 3339 Tag 0 numeric offset out of range in '$text'")
                    }
                    val sign = if (tzChar == '-') -1 else 1
                    sign * (offHour * 3_600 + offMin * 60)
                }
                else -> throw CborException("Invalid RFC 3339 Tag 0 UTC offset in '$text'")
            }

        val localDate =
            try {
                LocalDate.of(year, month, day)
            } catch (e: DateTimeException) {
                throw CborException("Invalid RFC 3339 Tag 0 calendar date in '$text'", e)
            }

        val clampedSecond = if (second == 60) 59 else second
        if (second == 60) {
            val utcEpochSecond =
                localDate.toEpochDay() * 86_400L +
                    hour * 3_600L +
                    minute * 60L +
                    59L -
                    offsetSeconds
            if (Math.floorMod(utcEpochSecond, 86_400L) != 86_399L) {
                throw CborException("Invalid RFC 3339 Tag 0 leap second outside 23:59 UTC in '$text'")
            }
        }
        return onParsed(localDate, hour, minute, clampedSecond, nano, offsetSeconds)
    }

    private fun parseAsciiDigits(
        text: String,
        start: Int,
        count: Int,
    ): Int {
        if (start + count > text.length) {
            throw CborException("Truncated RFC 3339 Tag 0 field in '$text'")
        }
        var acc = 0
        for (i in start until start + count) {
            val ch = text[i]
            if (ch !in '0'..'9') {
                throw CborException("Expected ASCII digit at index $i in RFC 3339 Tag 0 string '$text'")
            }
            acc = acc * 10 + (ch - '0')
        }
        return acc
    }
}

/** Encodes this [Instant] as a `Tag 0` RFC 3339 UTC [CborTextString]. */
@Throws(CborException::class)
public fun Instant.toCborStandardDateTime(enclosingTag: CborTag? = null): CborTextString =
    CborDateTime.encodeStandardDateTime(this, enclosingTag)

/** Encodes this [OffsetDateTime] as a `Tag 0` RFC 3339 [CborTextString] preserving its offset. */
@Throws(CborException::class)
public fun OffsetDateTime.toCborStandardDateTime(enclosingTag: CborTag? = null): CborTextString =
    CborDateTime.encodeStandardDateTime(this, enclosingTag)

/** Encodes this [Instant] as a `Tag 1` epoch numerical [CborDataItem]. */
@Throws(CborException::class)
public fun Instant.toCborEpochDateTime(enclosingTag: CborTag? = null): CborDataItem =
    CborDateTime.encodeEpochDateTime(this, enclosingTag)

/** Encodes this [OffsetDateTime] as a `Tag 1` epoch numerical [CborDataItem]. */
@Throws(CborException::class)
public fun OffsetDateTime.toCborEpochDateTime(enclosingTag: CborTag? = null): CborDataItem =
    CborDateTime.encodeEpochDateTime(this, enclosingTag)

/** Decodes this `Tag 0` or `Tag 1` [CborDataItem] into an [Instant]. */
@Throws(CborException::class)
public fun CborDataItem.toInstant(ignoreOuterTags: Boolean = false): Instant =
    CborDateTime.decodeInstant(this, ignoreOuterTags)

/** Decodes this `Tag 0` or `Tag 1` [CborDataItem] into an [Instant], or returns `null` if invalid. */
public fun CborDataItem.toInstantOrNull(ignoreOuterTags: Boolean = false): Instant? =
    CborDateTime.decodeInstantOrNull(this, ignoreOuterTags)

/** Decodes this `Tag 0` or `Tag 1` [CborDataItem] into an [OffsetDateTime]. */
@Throws(CborException::class)
public fun CborDataItem.toOffsetDateTime(ignoreOuterTags: Boolean = false): OffsetDateTime =
    CborDateTime.decodeOffsetDateTime(this, ignoreOuterTags)

/** Decodes this `Tag 0` or `Tag 1` [CborDataItem] into an [OffsetDateTime], or returns `null` if invalid. */
public fun CborDataItem.toOffsetDateTimeOrNull(ignoreOuterTags: Boolean = false): OffsetDateTime? =
    CborDateTime.decodeOffsetDateTimeOrNull(this, ignoreOuterTags)
