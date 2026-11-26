package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborTag
import java.util.function.Function

/**
 * Wire-slice-preserving CBOR wrapper matching `Annotated` in `cardano-ledger-binary` and `KeepRaw<T>`
 * in `amaru` / `pallas-codec`.
 *
 * Retains the exact wire CBOR bytes of [value] (including non-preferred integer widths, indefinite-length
 * containers, or non-canonical map ordering from historical eras) so callers can re-emit verbatim wire bytes
 * or compute cryptographic digests (such as `Blake2b-256`) externally over [rawBytes] / [rawSlice]
 * (cryptographic hashing itself is outside the scope of `kotlinx-cbor`).
 */
class KeepRaw<out T> private constructor(
    val value: T,
    private val retainedBytes: ByteArray,
) {
    /** Exact byte length of the retained CBOR wire slice. */
    val byteLength: Long
        get() = retainedBytes.size.toLong()

    /** Fresh read-only cursor over the retained CBOR wire bytes. */
    val rawSlice: LongByteBuffer
        get() = LongByteBuffer.wrap(retainedBytes.copyOf())

    /** Returns a defensive copy of the exact retained CBOR wire bytes. */
    fun rawBytes(): ByteArray = retainedBytes.copyOf()

    /** Returns the lowercase hexadecimal string of the retained CBOR wire bytes. */
    fun rawHex(): String = retainedBytes.toHexString()

    /** Parses the retained wire bytes back into a slice-backed [CborDataItem] that re-emits [rawBytes] verbatim. */
    @JvmOverloads
    @Throws(CborException::class)
    fun toDataItem(era: CardanoEra = CardanoEra.BYRON): CborDataItem =
        Cbor.decodeFull(retainedBytes, era.decoderConfig)

    /**
     * Wraps the exact retained CBOR bytes inside CBOR Tag 24 (`#6.24(bstr .cbor T)`), as used by
     * Byron headers/payloads and Babbage/Conway/Dijkstra inline `datum_option` and `script_ref` fields.
     */
    fun toEmbeddedCborTag24(): CborByteString =
        CborByteString(LongByteBuffer.wrap(retainedBytes.copyOf()), tag = CborTag(CborTag.ENCODED_CBOR))

    /**
     * Appends the exact retained CBOR wire bytes into [buffer] without flipping its cursor
     * (or allocates and returns a new readable [LongByteBuffer] if [buffer] is `null`).
     */
    @JvmOverloads
    fun encode(buffer: LongByteBuffer? = null): LongByteBuffer {
        if (buffer == null) {
            return LongByteBuffer.wrap(retainedBytes.copyOf())
        }
        buffer.put(LongByteBuffer.wrap(retainedBytes))
        return buffer
    }

    /** Returns the exact retained CBOR wire bytes. */
    fun encodeToByteArray(): ByteArray = retainedBytes.copyOf()

    /** Transforms the decoded [value] while retaining the exact same underlying CBOR wire slice. */
    fun <R> map(transform: Function<in T, out R>): KeepRaw<R> =
        KeepRaw(transform.apply(value), retainedBytes)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KeepRaw<*>) return false
        if (!retainedBytes.contentEquals(other.retainedBytes)) return false
        return valuesEqual(value, other.value)
    }

    override fun hashCode(): Int = retainedBytes.contentHashCode()

    override fun toString(): String = "KeepRaw(value=$value, byteLength=${retainedBytes.size}, rawHex=${rawHex()})"

    companion object {
        /**
         * Decodes a complete CBOR payload from [bytes] under [era] rules, retaining [bytes] verbatim.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeFull(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val item = Cbor.decodeFull(bytes, era.decoderConfig)
            return KeepRaw(decoder.decode(item), bytes.copyOf())
        }

        /**
         * Decodes the first CBOR item from [buffer] under [era] rules, advancing `buffer.position`
         * and retaining the exact consumed byte slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val startPos = buffer.position()
            val item = Cbor.decodeFirst(buffer, era.decoderConfig)
            val consumed = (buffer.position() - startPos).toInt()
            val endPos = buffer.position()
            val oldLimit = buffer.limit()
            buffer.position(startPos)
            buffer.limit(startPos + consumed)
            val raw = buffer.toByteArray()
            buffer.limit(oldLimit)
            buffer.position(endPos)
            return KeepRaw(decoder.decode(item), raw)
        }

        /**
         * Creates a [KeepRaw] from an already-parsed [CborDataItem], extracting its zero-loss wire slice
         * via [Cbor.rawBytesOrNull] (or encoding with [era]'s encoder config if constructed in memory).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val raw = Cbor.rawBytesOrNull(item) ?: Cbor.encodeToByteArray(item, era.encoderConfig)
            return KeepRaw(decoder.decode(item), raw)
        }

        /**
         * Wraps raw CBOR bytes in CBOR Tag 24 (`#6.24(bstr .cbor T)`).
         */
        @JvmStatic
        fun encodeTag24(rawCborBytes: ByteArray): CborByteString =
            CborByteString(LongByteBuffer.wrap(rawCborBytes.copyOf()), tag = CborTag(CborTag.ENCODED_CBOR))

        /**
         * Decodes wire bytes containing a CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeTag24(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> = decodeEmbeddedTag24(Cbor.decodeFull(bytes, era.decoderConfig), era, decoder)

        /**
         * Decodes a CBOR Tag 24 (`#6.24(bstr .cbor T)`) embedded CBOR item, retaining the exact inner
         * CBOR byte-string payload as the [KeepRaw] slice.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> decodeEmbeddedTag24(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
            decoder: CborItemDecoder<T>,
        ): KeepRaw<T> {
            val tag = item.tag
            if (tag == null || tag.ulongValue != CborTag.ENCODED_CBOR.toULong() || tag.tag != null) {
                throw CborException("Expected CBOR Tag 24 (#6.24) embedded CBOR byte string, got tag=$tag on ${item.majorType}")
            }
            val bstr =
                item as? CborByteString
                    ?: throw CborException("CBOR Tag 24 (#6.24) must wrap a byte string, got ${item.majorType}")
            if (bstr.chunked && era == CardanoEra.CONWAY) {
                throw CborException("Conway embedded CBOR (#6.24) requires a definite-length byte string")
            }
            val innerBytes = bstr.toByteArray()
            val innerItem = Cbor.decodeFull(innerBytes, era.decoderConfig)
            return KeepRaw(decoder.decode(innerItem), innerBytes)
        }

        /**
         * Constructs a [KeepRaw] from an in-memory [value] by encoding it with [era]'s [CborEncoderConfig].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        fun <T> of(
            value: T,
            era: CardanoEra = CardanoEra.CONWAY,
            encoder: CborItemEncoder<T>,
        ): KeepRaw<T> {
            val encoded = Cbor.encodeToByteArray(encoder.encode(value), era.encoderConfig)
            return KeepRaw(value, encoded)
        }

        /**
         * Wraps [value] with an explicit known [rawBytes] CBOR representation.
         */
        @JvmStatic
        fun <T> unsafeFromRawBytes(
            value: T,
            rawBytes: ByteArray,
        ): KeepRaw<T> = KeepRaw(value, rawBytes.copyOf())

        private fun valuesEqual(
            a: Any?,
            b: Any?,
        ): Boolean {
            if (a === b) return true
            if (a == null || b == null) return false
            if (a is ByteArray && b is ByteArray) return a.contentEquals(b)
            if (a is IntArray && b is IntArray) return a.contentEquals(b)
            if (a is LongArray && b is LongArray) return a.contentEquals(b)
            if (a is ShortArray && b is ShortArray) return a.contentEquals(b)
            if (a is BooleanArray && b is BooleanArray) return a.contentEquals(b)
            if (a is CharArray && b is CharArray) return a.contentEquals(b)
            if (a is FloatArray && b is FloatArray) return a.contentEquals(b)
            if (a is DoubleArray && b is DoubleArray) return a.contentEquals(b)
            if (a is Array<*> && b is Array<*>) return a.contentDeepEquals(b)
            if (hasCustomEquals(a.javaClass) || hasCustomEquals(b.javaClass)) {
                return a == b
            }
            return a.javaClass == b.javaClass
        }

        private fun hasCustomEquals(cls: Class<*>): Boolean =
            cls.getMethod("equals", Any::class.java).declaringClass != Any::class.java
    }
}
